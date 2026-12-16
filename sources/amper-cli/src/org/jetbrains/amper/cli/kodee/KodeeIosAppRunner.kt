/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.cli.kodee

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.maven.artifact.versioning.ComparableVersion
import org.jetbrains.amper.cli.context.ProjectCliContext
import org.jetbrains.amper.cli.userReadableError
import org.jetbrains.amper.kodee.KodeeCrashReports
import org.jetbrains.amper.kodee.KodeeNativeRunPlan
import org.jetbrains.amper.processes.output.ProcessOutputMode
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.absolutePathString
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.milliseconds

/**
 * Runs the kodee-native VM binary as an iPhone simulator app — the iOS counterpart of the
 * plain `run the binary with --kir` path of [KodeeNativeHotRun]:
 *
 *  1. package the freshly linked VM binary as a minimal `.app` bundle (an unsigned bundle is
 *     fine on the simulator),
 *  2. pick a booted iPhone simulator (booting one if none is), install the app,
 *  3. seed the app bundle with the current KIR dumps and keep syncing fresh dumps into the
 *     INSTALLED bundle while the app runs — the simulator's per-device storage lives on the
 *     host filesystem, so a hot reload is just a file copy the VM's `--watch` poll picks up,
 *  4. `simctl launch --console` so the app's stdout/stderr (reload reports included) stream
 *     straight into the CLI terminal.
 */
internal object KodeeIosAppRunner {

    private const val XCRUN = "/usr/bin/xcrun"
    private const val EXECUTABLE_NAME = "kodee-native"
    private const val IOS_RUNTIME_ID_PREFIX = "com.apple.CoreSimulator.SimRuntime.iOS-"
    private const val SYNC_INTERVAL_MS = 200L

    internal data class SimulatorDevice(val udid: String, val name: String, val runtimeVersion: String, val booted: Boolean)

    /**
     * One kodee-native app running on an iOS simulator — possibly across SEVERAL
     * generations: the needs-relink flow reinstalls the binary and relaunches the
     * app when a hot edit introduces externals the glue did not serve (the VM
     * refuses the reload and keeps the previous code; see [syncKirLoop]). The
     * session owns the CURRENT generation's console attach ([currentJob], whose
     * KIR lives at [currentKirDir]), the KIR sync loop and the diagnostics relay.
     * [runOnIosSimulator] blocks on [sessionEnd]; the MCP server keeps the session
     * and stops it on demand.
     */
    internal class IosAppSession internal constructor(
        private val cliContext: ProjectCliContext,
        private val device: SimulatorDevice,
        val bundleId: String,
        private val launchedAtMs: Long,
    ) {
        /**
         * Generation counter, bumped BEFORE a relaunch so the retiring attach's exit
         * does not end the session (its completion checks it is still the latest).
         */
        internal val generation = java.util.concurrent.atomic.AtomicInteger(0)

        /** completes with the CURRENT generation's attach exit code — the run ends here */
        internal val sessionEnd = kotlinx.coroutines.CompletableDeferred<Int>()

        /** the current generation's console-attach job and its KIR dir (relaunch swaps them) */
        @Volatile
        internal var currentJob: kotlinx.coroutines.Job? = null
            internal set

        @Volatile
        internal var currentKirDir: Path? = null
            internal set

        /** the sync + relay loops, cancelled by [stop] together with the attach */
        internal val helperJobs = ArrayList<kotlinx.coroutines.Job>()

        /** Terminates the app on the simulator and stops the loops. Idempotent. */
        suspend fun stop() {
            currentJob?.cancel()
            for (job in helperJobs) job.cancel()
            sessionEnd.cancel()
            try {
                cliContext.processRunner.runProcess(
                    workingDir = kotlin.io.path.Path("."),
                    command = listOf(XCRUN, "simctl", "terminate", device.udid, bundleId),
                    outputMode = ProcessOutputMode.capture(),
                )
            } catch (expected: Exception) {
                // 'found nothing to terminate' when the app already died — nothing to do
            }
        }

        /**
         * Fails the run once the console attach ended on its own (Ctrl-C cancels the command
         * scope instead, so reaching here means nobody interrupted the CLI): a self-exited
         * app means the run is over abnormally — with a hot reload, usually a crash — and
         * an agent (or script) watching the exit code must not read a clean 0 out of it.
         * `simctl launch --console` exits 0 even when the app crashes, so the attach code
         * carries no signal; the macOS crash report does, but its writer is asynchronous
         * and can land a few seconds after the attach saw the process die — poll for it.
         */
        suspend fun failIfCrashed() {
            val attachExitCode = sessionEnd.await()
            logger.debug("The console attach ended on its own (code {})", attachExitCode)
            val crashReport = awaitCrashReport(launchedAtMs)
            val report = if (crashReport != null) {
                "Crash report: $crashReport"
            } else {
                "No kodee-native crash report found in ${crashReportsDir()} — the macOS writer can lag a few " +
                        "seconds, or the app exited without crashing; check for one before assuming anything."
            }
            userReadableError(
                "The app process exited on its own — it most likely crashed (the stack traces printed above " +
                        "are the reason). $report\n" +
                        "The hot compiler daemons stay warm: fix the code and re-run.",
            )
        }
    }

    /** The newest kodee-native crash report written at/after [sinceMs], polling briefly for
     *  the asynchronous macOS report writer before giving up. */
    private suspend fun awaitCrashReport(sinceMs: Long, attempts: Int = 10, intervalMs: Long = 500): Path? {
        repeat(attempts) {
            KodeeCrashReports.newestSince(crashReportsDir(), sinceMs)?.let { found -> return found }
            delay(intervalMs)
        }
        return null
    }

    suspend fun runOnIosSimulator(
        cliContext: ProjectCliContext,
        plan: KodeeNativeRunPlan,
        moduleName: String,
        consolePort: Int = KodeeNativeHotRun.DEFAULT_NATIVE_CONSOLE_PORT,
        onNeedsRelink: (suspend (missingExternals: List<String>) -> Boolean)? = null,
    ) {
        val session = launchOnIosSimulator(cliContext, plan, moduleName, consolePort, outputListener = null, onNeedsRelink)
        // the session ends when the CURRENT app generation's attach exits on its own
        // (Ctrl-C cancels the command scope — the await then throws — so this only
        // runs when the app died). Report it, and fail the run when it crashed: it
        // used to exit 0 with no message at all.
        session.sessionEnd.await()
        session.failIfCrashed()
        // the app outlives the CLI process (simctl launches it into the simulator), like the
        // regular `run` on iOS; the daemons stay hot
    }

    /**
     * Packages, installs and launches the VM app on a simulator WITHOUT blocking: the
     * console attach runs as a child job whose output goes to [outputListener] when given
     * (the MCP server captures it — its stdout is the JSON-RPC protocol stream and must stay
     * clean; the foreground `run` passes null and inherits the terminal).
     *
     * [onNeedsRelink] arms the needs-relink flow: when the VM refuses a hot reload whose
     * module references externals the glue does not serve (it keeps the previous code and
     * says what is missing via a marker file the sync loop polls), the callback regenerates
     * the glue slice and relinks the binary; on true, the app is REINSTALLED and relaunched
     * with the fresh glue and the refused module applies on the next sync. Null (the MCP
     * flow currently) leaves the refusal logged but not relinked.
     */
    internal suspend fun launchOnIosSimulator(
        cliContext: ProjectCliContext,
        plan: KodeeNativeRunPlan,
        moduleName: String,
        consolePort: Int,
        outputListener: org.jetbrains.amper.processes.output.ProcessOutputListener?,
        onNeedsRelink: (suspend (missingExternals: List<String>) -> Boolean)? = null,
    ): IosAppSession {
        val bundleId = bundleIdOf(cliContext, moduleName)
        val device = selectAndBootIphoneSimulator(cliContext)
        val session = IosAppSession(cliContext, device, bundleId, System.currentTimeMillis())
        val appScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )

        /** install the (possibly relinked) binary and seed the app container with current KIR */
        suspend fun installGeneration(): Path {
            val appPath = packageApp(plan, bundleId, moduleName)
            installApp(cliContext, device.udid, appPath)
            // the INSTALLED copy of the bundle, inside the simulator's on-disk device
            // storage — the container path can change across reinstalls, so the KIR
            // dir must be re-resolved per generation
            val installedApp = appContainerOf(cliContext, device.udid, bundleId)
            val kirDir = installedApp.resolve("kir")
            kirDir.createDirectories()
            seedKir(plan, kirDir)
            return kirDir
        }

        /** the console attach for one generation; its exit ends the session when no newer generation started */
        fun launchAttach(kirDir: Path): kotlinx.coroutines.Job {
            val myGen = session.generation.incrementAndGet()
            return appScope.launch {
                val code = runConsoleApp(cliContext, device.udid, bundleId, kirDir, plan, consolePort, outputListener)
                if (myGen == session.generation.get()) session.sessionEnd.complete(code)
            }
        }

        /** the needs-relink relaunch: the fresh binary goes in, the app restarts on it */
        suspend fun relaunchGeneration() {
            session.generation.incrementAndGet() // the retiring attach must not end the session
            try {
                cliContext.processRunner.runProcess(
                    workingDir = kotlin.io.path.Path("."),
                    command = listOf(XCRUN, "simctl", "terminate", device.udid, bundleId),
                    outputMode = ProcessOutputMode.capture(),
                )
            } catch (expected: Exception) {
                // 'found nothing to terminate' when the app already died — nothing to do
            }
            session.currentJob?.join() // let the retiring console attach drain
            val kirDir = installGeneration()
            logger.info("Relaunched '$bundleId' with the relinked binary (KIR synced live into $kirDir)")
            session.currentJob = launchAttach(kirDir)
            session.currentKirDir = kirDir
        }

        val firstKirDir = installGeneration()
        logger.info("Launching '$bundleId' on '${device.name}' (KIR synced live into $firstKirDir, console on http://localhost:$consolePort)")
        session.currentKirDir = firstKirDir
        session.currentJob = launchAttach(firstKirDir)
        session.helperJobs += appScope.launch { syncKirLoop(plan, session, onNeedsRelink) { relaunchGeneration() } }
        session.helperJobs += appScope.launch { diagnosticsRelayLoop(plan) }
        // the session ends with the last attach: take the helper loops down with it
        session.sessionEnd.invokeOnCompletion {
            session.currentJob?.cancel()
            for (job in session.helperJobs) job.cancel()
        }
        return session
    }

    // ---------------------------------------------------------------- bundle

    private fun bundleIdOf(cliContext: ProjectCliContext, moduleName: String): String {
        val project = cliContext.projectRoot.path.fileName.toString()
        val raw = "kodee.$project.$moduleName"
        val sanitized = raw.map { c -> if (c.isLetterOrDigit() || c == '.') c else '-' }
            .joinToString("")
            .trim('.', '-')
        return if (sanitized.isEmpty()) "kodee.app" else sanitized
    }

    private suspend fun packageApp(plan: KodeeNativeRunPlan, bundleId: String, moduleName: String): Path {
        val appDir = plan.stateDir.resolve("ios/${sanitizeFileName(moduleName)}.app")
        appDir.createDirectories()
        appDir.resolve(EXECUTABLE_NAME).deleteIfExists()
        plan.binaryPath.copyTo(appDir.resolve(EXECUTABLE_NAME))
        appDir.resolve("Info.plist").writeText(infoPlist(bundleId, moduleName))
        return appDir
    }

    private fun infoPlist(bundleId: String, moduleName: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        <plist version="1.0">
        <dict>
            <key>CFBundleDevelopmentRegion</key><string>en</string>
            <key>CFBundleExecutable</key><string>$EXECUTABLE_NAME</string>
            <key>CFBundleIdentifier</key><string>$bundleId</string>
            <key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
            <key>CFBundleName</key><string>$moduleName</string>
            <key>CFBundlePackageType</key><string>APPL</string>
            <key>CFBundleShortVersionString</key><string>1.0</string>
            <key>CFBundleVersion</key><string>1</string>
            <key>CFBundleSupportedPlatforms</key><array><string>iPhoneSimulator</string></array>
            <key>MinimumOSVersion</key><string>15.0</string>
            <key>UILaunchScreen</key><dict/>
            <key>CADisableMinimumFrameDurationOnPhone</key><true/>
            <key>UIApplicationSupportsIndirectInputEvents</key><true/>
        </dict>
        </plist>
    """.trimIndent()

    private fun sanitizeFileName(name: String): String =
        name.map { c -> if (c.isLetterOrDigit() || c in "-_+") c else '-' }.joinToString("")

    // ---------------------------------------------------------------- simulator

    private suspend fun selectAndBootIphoneSimulator(cliContext: ProjectCliContext): SimulatorDevice {
        val candidates = listIphoneSimulators(cliContext)
        val booted = candidates.firstOrNull { device -> device.booted }
        if (booted != null) return booted
        val device = candidates.maxByOrNull { device -> ComparableVersion(device.runtimeVersion) }
            ?: userReadableError(
                "No available iPhone simulator found. Create one (Xcode > Settings > Platforms, or " +
                        "`xcrun simctl create \"iPhone\" com.apple.CoreSimulator.SimDeviceType.iPhone-17 <runtime>`), " +
                        "then re-run.",
            )
        simctl(cliContext, "boot", device.udid, checkExitCode = false)
        simctl(cliContext, "bootstatus", device.udid, "-b")
        openSimulatorWindow(cliContext)
        return device
    }

    private suspend fun openSimulatorWindow(cliContext: ProjectCliContext) {
        // best effort: showing the window is a convenience, a headless boot runs the app too
        try {
            cliContext.processRunner.runProcess(
                workingDir = kotlin.io.path.Path("."),
                command = ["open", "-a", "Simulator"],
                outputMode = ProcessOutputMode.Discard,
            )
        } catch (expected: Exception) {
            logger.debug("Could not show the Simulator window: {}", expected.toString())
        }
    }

    private suspend fun listIphoneSimulators(cliContext: ProjectCliContext): List<SimulatorDevice> {
        val output = simctlCapture(cliContext, "list", "devices", "--json", "available")
        val devicesByRuntime = Json.parseToJsonElement(output).jsonObject["devices"]?.jsonObject
            ?: userReadableError("Unexpected 'simctl list devices' output: no 'devices' object")
        val candidates = ArrayList<SimulatorDevice>()
        for (runtimeEntry in devicesByRuntime) {
            val runtimeId = runtimeEntry.key
            if (!runtimeId.startsWith(IOS_RUNTIME_ID_PREFIX)) continue
            val runtimeVersion = runtimeId.removePrefix(IOS_RUNTIME_ID_PREFIX).replace('-', '.')
            for (device in runtimeEntry.value.jsonArray) {
                val fields = device.jsonObject
                val name = fields["name"]?.jsonPrimitive?.content ?: continue
                if (!name.contains("iPhone")) continue
                val udid = fields["udid"]?.jsonPrimitive?.content ?: continue
                val state = fields["state"]?.jsonPrimitive?.content ?: ""
                candidates += SimulatorDevice(
                    udid = udid,
                    name = name,
                    runtimeVersion = runtimeVersion,
                    booted = state.equals("booted", ignoreCase = true),
                )
            }
        }
        return candidates
    }

    private suspend fun installApp(cliContext: ProjectCliContext, deviceId: String, appPath: Path) =
        simctl(cliContext, "install", deviceId, appPath.absolutePathString())

    private suspend fun appContainerOf(cliContext: ProjectCliContext, deviceId: String, bundleId: String): Path {
        val output = simctlCapture(cliContext, "get_app_container", deviceId, bundleId, "app")
        val container = kotlin.io.path.Path(output.trim())
        if (!container.exists()) {
            userReadableError("The app $bundleId does not appear to be installed on simulator $deviceId.")
        }
        return container
    }

    // ---------------------------------------------------------------- KIR sync

    private fun seedKir(plan: KodeeNativeRunPlan, kirDir: Path) {
        for (artifact in plan.kirArtifacts) {
            artifact.copyTo(kirDir.resolve(artifact.name), overwrite = true)
        }
    }

    /**
     * Carries fresh KIR dumps into the installed app bundle while the app runs: the resident
     * daemon rewrites `build/kir/<module>.kir` after every save, and the VM's `--watch` poll
     * inside the simulator picks the copy up. Moves are atomic so the VM never reads a
     * half-written dump.
     */
    /**
     * The KIR sync loop: carries fresh daemon dumps into the running app's container
     * and drives the needs-relink flow — when the VM refuses a reload (its module
     * references externals the glue does not serve; the app keeps the previous code
     * instead of crashing), the VM leaves the marker (KodeeNeedsRelink.MARKER_NAME)
     * in the KIR dir; the loop reads the missing externals, asks [onNeedsRelink] to
     * regenerate the slice + relink, and hands the app its next generation via
     * [relaunch]. The refused module needs no re-sync: its dump is already in the
     * container, and the fresh app cold-loads it with the new glue serving the
     * externals.
     */
    private suspend fun syncKirLoop(
        plan: KodeeNativeRunPlan,
        session: IosAppSession,
        onNeedsRelink: (suspend (missingExternals: List<String>) -> Boolean)?,
        relaunch: suspend () -> Unit,
    ) {
        val lastStamp = HashMap<Path, Pair<Long, Long>>()
        while (currentCoroutineContext().isActive) {
            val kirDir = session.currentKirDir ?: break
            for (artifact in plan.kirArtifacts) {
                val stamp = stampOf(artifact) ?: continue
                if (lastStamp[artifact] == stamp) continue
                lastStamp[artifact] = stamp
                val target = kirDir.resolve(artifact.name)
                val temp = kirDir.resolve(artifact.name + ".tmp")
                artifact.copyTo(temp, overwrite = true)
                temp.moveTo(target, REPLACE_EXISTING, ATOMIC_MOVE)
                logger.info("Synced ${artifact.name} into the app bundle")
            }
            val marker = kirDir.resolve(org.jetbrains.amper.kodee.KodeeNeedsRelink.MARKER_NAME)
            if (java.nio.file.Files.exists(marker)) {
                val missing = try {
                    org.jetbrains.amper.kodee.KodeeNeedsRelink.parseMarker(marker.readText())
                } catch (expected: Exception) {
                    emptyList()
                }
                java.nio.file.Files.deleteIfExists(marker)
                if (missing.isEmpty()) {
                    logger.warn("The app left an unreadable needs-relink marker — ignoring it")
                } else {
                    logger.warn("The app refused a hot reload — externals missing from the native glue:")
                    for (m in missing) logger.warn("    $m")
                    if (onNeedsRelink == null) {
                        logger.error(
                            "Relink is not wired for this session — the app keeps the previous code. " +
                                    "Re-run to pick the externals up.",
                        )
                    } else if (onNeedsRelink.invoke(missing)) {
                        logger.info("The relink succeeded — restarting the app with the new glue")
                        relaunch()
                    } else {
                        logger.error(
                            "The relink failed — the app keeps the previous code. " +
                                    "Fix the errors above and re-run; the refused edit is still on disk.",
                        )
                    }
                }
            }
            delay(SYNC_INTERVAL_MS.milliseconds)
        }
    }

    private fun stampOf(path: Path): Pair<Long, Long>? {
        val attributes = try {
            Files.readAttributes(path, BasicFileAttributes::class.java)
        } catch (expected: java.io.IOException) {
            return null
        }
        return attributes.lastModifiedTime().toMillis() to attributes.size()
    }

    // ---------------------------------------------------------------- launch

    private suspend fun runConsoleApp(
        cliContext: ProjectCliContext,
        deviceId: String,
        bundleId: String,
        kirDir: Path,
        plan: KodeeNativeRunPlan,
        consolePort: Int,
        outputListener: org.jetbrains.amper.processes.output.ProcessOutputListener?,
    ): Int {
        val result = cliContext.processRunner.runProcess(
            workingDir = kotlin.io.path.Path("."),
            command = buildList {
                add(XCRUN); add("simctl"); add("launch")
                add("--console"); add("--terminate-running-process")
                add(deviceId); add(bundleId)
                for (artifact in plan.kirArtifacts) {
                    add("--kir"); add(kirDir.resolve(artifact.name).absolutePathString())
                }
                add("--watch")
                if (consolePort != 0) add("--console-port=$consolePort")
            },
            // the foreground run inherits the terminal; the MCP server captures into its
            // session log — its stdout is the JSON-RPC protocol stream and must stay clean
            outputMode = if (outputListener != null) ProcessOutputMode.listen(outputListener) else ProcessOutputMode.Inherit,
        )
        return result.exitCode.value
    }

    /**
     * The compile-diagnostics relay: the hot compiler daemon is a separate host process
     * whose waves land in the state dir's status.json — this loop surfaces them in the run
     * terminal the moment they happen (RED unit diagnostics in full, warnings verbatim), so
     * a human watching the run (or an agent tailing the log) sees mistakes without opening
     * the file. The app's own console only shows what the VM prints.
     */
    private suspend fun diagnosticsRelayLoop(plan: KodeeNativeRunPlan) {
        var lastStamp = -1L
        while (currentCoroutineContext().isActive) {
            val status = plan.statusFile
            val stamp = if (Files.exists(status)) {
                val attributes = Files.readAttributes(status, BasicFileAttributes::class.java)
                attributes.lastModifiedTime().toMillis() + attributes.size()
            } else {
                0L
            }
            if (stamp != lastStamp && Files.exists(status)) {
                lastStamp = stamp
                relayDiagnostics(status.readText())
            }
            delay(SYNC_INTERVAL_MS.milliseconds)
        }
    }

    private fun relayDiagnostics(statusDoc: String) {
        for (unit in unitRegex.findAll(statusDoc)) {
            val name = unit.groupValues[1]
            val errors = unescapeJson(unit.groupValues[2])
            if (errors.isNotEmpty()) {
                logger.warn("[kodee] $name does not compile (the app keeps the last green code):\n$errors")
            }
            val warnings = unescapeJson(unit.groupValues[3])
            if (warnings.isNotEmpty()) {
                logger.warn("[kodee] $name warnings:\n$warnings")
            }
        }
    }

    // {"name":"app","state":"RED","ms":N,"errors":<json>,"warnings":<json>} — errors/warnings
    // are a JSON string or null; the state itself is not interesting here (RED units carry
    // errors, GREEN units may carry warnings)
    private val unitRegex =
        Regex(""""name":"([^"]*)","state":"\w*","ms":\d+,"errors":(null|"(?:[^"\\]|\\.)*"),"warnings":(null|"(?:[^"\\]|\\.)*")"""")

    private fun unescapeJson(s: String): String =
        if (s == "null") "" else s.replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\")

    // ---------------------------------------------------------------- simctl

    private suspend fun simctlCapture(cliContext: ProjectCliContext, vararg args: String): String {
        val result = cliContext.processRunner.runProcess(
            workingDir = kotlin.io.path.Path("."),
            command = [XCRUN, "simctl"] + args.toList(),
            outputMode = ProcessOutputMode.capture(),
        )
        if (result.exitCode.value != 0) {
            userReadableError("`xcrun simctl ${args.joinToString(" ")}` failed with exit code ${result.exitCode.value}")
        }
        return result.stdout
    }

    private suspend fun simctl(cliContext: ProjectCliContext, vararg args: String, checkExitCode: Boolean = true) {
        val result = cliContext.processRunner.runProcess(
            workingDir = kotlin.io.path.Path("."),
            command = [XCRUN, "simctl"] + args.toList(),
            outputMode = ProcessOutputMode.capture(),
        )
        if (checkExitCode && result.exitCode.value != 0) {
            userReadableError("`xcrun simctl ${args.joinToString(" ")}` failed with exit code ${result.exitCode.value}")
        }
    }
}

private val logger = org.slf4j.LoggerFactory.getLogger("kodee-ios")

/** macOS writes the kodee-native app's crash reports here (`kodee-native-<ts>.ips`). */
private fun crashReportsDir(): Path =
    kotlin.io.path.Path(System.getProperty("user.home"), "Library/Logs/DiagnosticReports")
