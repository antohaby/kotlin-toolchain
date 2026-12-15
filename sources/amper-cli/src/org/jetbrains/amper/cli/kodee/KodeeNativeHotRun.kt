/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.cli.kodee

import org.jetbrains.amper.cli.context.ProjectCliContext
import org.jetbrains.amper.cli.userReadableError
import org.jetbrains.amper.cli.withBackend
import org.jetbrains.amper.compilation.SCompilerPluginConfig
import org.jetbrains.amper.compilation.compilerPluginConfigs
import org.jetbrains.amper.frontend.AmperModule
import org.jetbrains.amper.frontend.LocalModuleDependency
import org.jetbrains.amper.frontend.Model
import org.jetbrains.amper.frontend.Platform
import org.jetbrains.amper.frontend.isDescendantOf
import kotlin.io.path.Path
import org.jetbrains.amper.jvm.getDefaultJdkInCommand
import org.jetbrains.amper.kodee.KodeeGlueGenerator
import org.jetbrains.amper.kodee.KodeeNativeDaemonManager
import org.jetbrains.amper.kodee.KodeeNativeModulePlan
import org.jetbrains.amper.kodee.KodeeNativeRunPlan
import org.jetbrains.amper.kodee.KodeeNativeStaticModulePlan
import org.jetbrains.amper.kodee.klibArtifactTargetName
import org.jetbrains.amper.processes.ProcessInput
import org.jetbrains.amper.processes.output.ProcessOutputMode
import org.jetbrains.amper.tasks.AllRunSettings
import org.jetbrains.amper.tasks.DownloadCompilerPluginsTask
import org.jetbrains.amper.tasks.getTaskName
import org.jetbrains.amper.tasks.native.NativeCompileKlibTask
import org.jetbrains.amper.tasks.native.NativeTaskType
import org.jetbrains.amper.util.BuildType
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.minutes

/**
 * Runs a native application module (any leaf native target: linux, macOS, iOS...) under the
 * kodee-native VM with resident hot dump daemons — the native counterpart of [KodeeHotRun]:
 *
 *  1. resolve the flow's artifacts: the kodee-native repository (VM sources, hotdump, the kodee-api
 *     publish script), the local snapshot Kotlin/Native dist (KOTLIN_NATIVE_DIST — every native
 *     compilation of this flow runs on it, the task graph included), a fresh hotdump jar, and a
 *     published kodee-api klib,
 *  2. build every module's ABI klib through the normal task graph — the hot modules' compiles also
 *     DUMP their KIR (and compose-transform it, when the module composes),
 *  3. ensure a resident hotdump daemon per hot module — one warm konanc process re-dumping the
 *     module's KIR after every save, reused across `kotlin run --kodee` invocations,
 *  4. generate the glue from the union of the dumps and link the VM binary — cached by the glue
 *     shape, so only ABI-breaking app edits pay the link (~1-2 min); body edits reuse it,
 *  5. run the binary with `--kir <chain> --watch`: saves go live in ~0.15 s + ~0.2 s poll.
 *
 * The daemons survive the CLI process (`kotlin kodee-daemon` reports and stops them). The
 * application process is a normal child of the CLI and dies with it.
 */
internal object KodeeNativeHotRun {

    const val KODEE_COMPILER_PLUGIN_ID = "kodee"
    private const val COMPOSE_COMPILER_PLUGIN_ID = "androidx.compose.compiler.plugins.kotlin"
    private const val PROGRESS_STUB_PLUGIN_ID = "kodee.compose.progressstub"
    private val COLD_WAVE_TIMEOUT = 5.minutes
    private const val VM_ENTRY = "kodee.native.main"

    internal data class FlowArtifacts(
        val kodeeNativeRepo: Path,
        val konanDist: Path,
        val hotprojectJar: Path,
        val javaExecutable: Path,
    )

    /** The console port every kodee-native launch passes to the VM (0 would disable it). */
    internal const val DEFAULT_NATIVE_CONSOLE_PORT = 8090

    /**
     * One prepared kodee-native run: plan + artifacts + daemon + glue + VM binary, all warm.
     * Built by [startNativeSession] — shared by the `run --kodee` flow and the MCP server
     * (`kodee-mcp-server`), so both drive the SAME machinery.
     */
    internal class NativeSession(
        val plan: KodeeNativeRunPlan,
        val artifacts: FlowArtifacts,
        val glue: KodeeGlueGenerator.Result,
        val consoleKlibs: List<Path>,
    )

    /** The whole kodee-native startup pipeline up to (but excluding) the app launch. */
    internal suspend fun startNativeSession(
        cliContext: ProjectCliContext,
        model: Model,
        module: AmperModule,
        platform: Platform,
    ): NativeSession {
        require(platform.isLeaf && platform.isDescendantOf(Platform.NATIVE)) {
            "KoDeE native mode needs a leaf native platform"
        }
        val artifacts = resolveArtifacts(cliContext)
        val plan = buildPlan(cliContext, model, module, platform, artifacts)
        ensureDaemon(plan, artifacts)
        val glue = generateGlue(plan)
        val consoleKlibs = ensureKtorKlibs(cliContext, artifacts.kodeeNativeRepo, plan.targetName)
        ensureBinary(plan, glue, artifacts, cliContext, consoleKlibs)
        return NativeSession(plan, artifacts, glue, consoleKlibs)
    }

    suspend fun run(
        cliContext: ProjectCliContext,
        model: Model,
        module: AmperModule,
        platform: Platform,
        workingDir: Path,
        consolePort: Int = DEFAULT_NATIVE_CONSOLE_PORT,
    ) {
        val session = startNativeSession(cliContext, model, module, platform)
        val plan = session.plan

        logger.info(
            "Running '${module.userReadableName}' under kodee-native on ${platform.pretty} " +
                    "(${plan.modules.size} hot module(s): ${plan.modules.joinToString { it.moduleName }}; " +
                    "static: ${plan.staticModules.joinToString { it.moduleName }})",
        )
        when (platform) {
            // an iOS simulator app is a proper UIApplication: package the VM binary as a .app,
            // install it on a simulator and stream its console while a sync loop carries fresh
            // KIR dumps into the app container
            Platform.IOS_SIMULATOR_ARM64 ->
                KodeeIosAppRunner.runOnIosSimulator(cliContext, plan, module.userReadableName, consolePort)
            // device and other Apple simulators build fine but have no launch wiring yet
            // (signing and provisioning for devices; a runner per Apple simulator family)
            Platform.IOS_ARM64, Platform.IOS_X64,
            Platform.TVOS_ARM64, Platform.TVOS_X64, Platform.TVOS_SIMULATOR_ARM64,
            Platform.WATCHOS_ARM32, Platform.WATCHOS_ARM64, Platform.WATCHOS_DEVICE_ARM64,
            Platform.WATCHOS_SIMULATOR_ARM64,
                -> userReadableError(
                    "The kodee-native VM binary for ${platform.pretty} is built, but launching it is not " +
                            "wired up yet. Run the module on a supported platform instead " +
                            "(--platform iosSimulatorArm64 for iOS).",
                )
            else -> runProcess(
                cliContext,
                plan,
                workingDir,
                consolePort,
            )
        }
        // the VM process is a child of the CLI and dies with it; the daemons stay hot
    }

    private suspend fun runProcess(
        cliContext: ProjectCliContext,
        plan: KodeeNativeRunPlan,
        workingDir: Path,
        consolePort: Int = DEFAULT_NATIVE_CONSOLE_PORT,
    ) {
        val result = cliContext.processRunner.runProcess(
            workingDir = workingDir,
            command = buildList {
                add(plan.binaryPath.absolutePathString())
                for (artifact in plan.kirArtifacts) {
                    add("--kir"); add(artifact.absolutePathString())
                }
                add("--watch")
                if (consolePort != 0) add("--console-port=$consolePort")
            },
            outputMode = ProcessOutputMode.Inherit, // safe because the progress widget is hidden for run tasks
            input = ProcessInput.Inherit,
        )
        if (result.exitCode.value != 0) {
            // the app process died on its own — a crash must not exit the run looking like success
            userReadableError(
                "The application exited with code ${result.exitCode.value} — it most likely crashed " +
                        "(the stack traces printed above are the reason).",
            )
        }
    }

    // ---------------------------------------------------------------- flow artifacts

    private suspend fun resolveArtifacts(cliContext: ProjectCliContext): FlowArtifacts {
        val projectRoot = cliContext.projectRoot.path
        val kodeeNativeRepo = System.getenv("KODEE_NATIVE_REPO")?.let { kotlin.io.path.Path(it) }
            ?: projectRoot.parent.resolve("kodee-native").let { if (Files.exists(it)) it else null }
            ?: userReadableError(
                "KoDeE native mode needs the kodee-native repository (the VM sources, the hotdump " +
                        "daemon, the kodee-api publish script). Set KODEE_NATIVE_REPO to its path, or place " +
                        "it next to the project (found no '${projectRoot.parent.resolve("kodee-native")}').",
            )
        val konanDist = System.getenv("KOTLIN_NATIVE_DIST")?.let { kotlin.io.path.Path(it) }
            ?: userReadableError(
                "KoDeE native mode needs KOTLIN_NATIVE_DIST pointing at the local snapshot Kotlin/Native " +
                        "distribution: every native compilation of the flow — the task graph's klib builds, the " +
                        "hotdump daemons and the VM binary — must run on the same compiler the kodee plugin and " +
                        "the compose klibs were verified against (the ./kotlin wrapper of a kodee-native project " +
                        "exports it).",
            )
        check(Files.exists(konanDist.resolve("bin/konanc"))) {
            "KOTLIN_NATIVE_DIST=$konanDist does not look like a Kotlin/Native dist (no bin/konanc inside)"
        }
        ensureHotprojectFresh(cliContext, kodeeNativeRepo, konanDist)
        ensureKodeeApiPublished(cliContext, kodeeNativeRepo)
        return FlowArtifacts(
            kodeeNativeRepo = kodeeNativeRepo,
            konanDist = konanDist,
            hotprojectJar = kodeeNativeRepo.resolve("tools/hotproject/hotproject.jar"),
            javaExecutable = getDefaultJdkInCommand(cliContext).javaExecutable,
        )
    }

    private suspend fun ensureHotprojectFresh(cliContext: ProjectCliContext, kodeeNativeRepo: Path, konanDist: Path) {
        val jar = kodeeNativeRepo.resolve("tools/hotproject/hotproject.jar")
        val newestSource = kodeeNativeRepo.resolve("tools/hotproject/src").toFile()
            .walkTopDown().filter { it.isFile }.maxOfOrNull { it.lastModified() } ?: 0L
        if (Files.exists(jar) && jar.toFile().lastModified() >= newestSource) return
        logger.info("Building the hot compiler daemon in ${kodeeNativeRepo.absolutePathString()}")
        val result = cliContext.processRunner.runProcess(
            workingDir = kodeeNativeRepo,
            command = listOf(
                "sh",
                kodeeNativeRepo.resolve("tools/hotproject/build.sh").absolutePathString(),
            ),
            configureEnvironment = { put("KONAN_HOME", konanDist.absolutePathString()) },
            outputMode = ProcessOutputMode.Inherit,
        )
        if (result.exitCode.value != 0 || !Files.exists(jar)) {
            userReadableError("Could not build the hot compiler daemon (exit ${result.exitCode.value}) — see the output above.")
        }
    }

    /** The app modules compile against kodee:kodee-api (the runtime reload API klib). */
    private suspend fun ensureKodeeApiPublished(cliContext: ProjectCliContext, kodeeNativeRepo: Path) {
        val apiSource = kodeeNativeRepo.resolve("src/kodee/runtime/HotReloadApi.kt")
        val m2 = kotlin.io.path.Path(System.getProperty("user.home"))
            .resolve(".m2/repository/kodee/kodee-api/1.0.0-SNAPSHOT")
        val published = m2.toFile().walkTopDown().filter { it.isFile && it.extension == "klib" }
            .maxOfOrNull { it.lastModified() } ?: 0L
        if (published >= apiSource.toFile().lastModified()) return
        logger.info("Publishing kodee:kodee-api to mavenLocal (source changed)")
        val result = cliContext.processRunner.runProcess(
            workingDir = kodeeNativeRepo,
            command = listOf(
                "sh",
                kodeeNativeRepo.resolve("tools/kodee-api/publish.sh").absolutePathString(),
            ),
            configureEnvironment = { put("KONAN_HOME", System.getenv("KOTLIN_NATIVE_DIST") ?: "") },
            outputMode = ProcessOutputMode.Inherit,
        )
        if (result.exitCode.value != 0) userReadableError("Could not publish kodee:kodee-api — see the output above.")
    }

    // ---------------------------------------------------------------- plan

    internal suspend fun buildPlan(
        cliContext: ProjectCliContext,
        model: Model,
        module: AmperModule,
        platform: Platform,
        artifacts: FlowArtifacts,
    ): KodeeNativeRunPlan = withBackend(cliContext, model, runSettings = AllRunSettings()) { backend ->
        val closure = moduleClosure(module, platform)
        val hot = closure.filter { pair -> pair.second }.map { pair -> pair.first }
        val static = closure.filter { pair -> !pair.second }.map { pair -> pair.first }

        val results = backend.runTasks(
            (hot + static).mapTo(java.util.LinkedHashSet()) { m ->
                NativeTaskType.CompileKLib.getTaskName(m, platform, isTest = false, BuildType.Debug).id
            },
        )

        val klibByModule = results.values
            .filterIsInstance<NativeCompileKlibTask.Result>()
            .filter { result -> result.platform == platform && !result.fragment.isTest }
            .associateBy { result -> result.fragment.module }

        val pluginsById = results.values
            .filterIsInstance<DownloadCompilerPluginsTask.Result>()
            .flatMap { result -> result.plugins }
            .associateBy { plugin -> plugin.config.id }

        val kodeePluginJar = pluginsById[KODEE_COMPILER_PLUGIN_ID]?.classpath?.firstOrNull()
            ?: userReadableError(
                "The modules of this run apply the '$KODEE_COMPILER_PLUGIN_ID' compiler plugin, but its jar " +
                        "was not resolved by the task graph.",
            )
        val composePluginJar = pluginsById[COMPOSE_COMPILER_PLUGIN_ID]?.classpath?.firstOrNull()
        val progressStubJar = pluginsById[PROGRESS_STUB_PLUGIN_ID]?.classpath?.firstOrNull()

        fun sourceRoots(m: AmperModule): List<Path> = m.fragments
            .filter { fragment -> !fragment.isTest }
            .flatMap { fragment -> fragment.sourceRoots }
            .distinct()
            // platform-fragment dirs that don't exist on disk carry no sources
            .filter { root -> Files.exists(root) }

        fun isCompose(m: AmperModule): Boolean = m.fragments
            .filter { fragment -> !fragment.isTest }
            .flatMap { fragment -> fragment.compilerPluginConfigs() }
            .any { config -> config.id == COMPOSE_COMPILER_PLUGIN_ID }

        val anyComposes = hot.any { m -> isCompose(m) }
        val targetName = konanTargetName(platform)
        // one state dir per konan target: the daemon's sessions and the VM binary are
        // target-specific, and concurrent runs against different targets must not evict
        // each other's warm state
        val stateDir = cliContext.buildOutputRoot.path.resolve("kodee-native/$targetName")
        val hotModuleKlibs = hot.mapNotNull { m -> klibByModule[m]?.compiledKlib }.toSet()

        val modulePlans = hot.map { m ->
            val result = klibByModule[m]
                ?: userReadableError("No native compilation result for '${m.userReadableName}'")
            val config = kodeePluginConfigOf(m)
                ?: userReadableError(moduleDoesNotApplyPluginMessage(m))
            val outputDirOption = config.options.firstOrNull { option -> option.name == "output-dir" }?.value
                ?: userReadableError(
                    "The '$KODEE_COMPILER_PLUGIN_ID' compiler plugin of '${m.userReadableName}' has no " +
                            "'output-dir' option, so there is no KIR artifact to run.",
                )
            val kirDir = cliContext.projectRoot.path.resolve(outputDirOption).normalize()
            val sanitizedModuleName = m.userReadableName.replace(Regex("[^A-Za-z0-9_+-]"), "")
            KodeeNativeModulePlan(
                moduleName = m.userReadableName,
                sourceRoots = sourceRoots(m),
                klibs = result.dependencyKlibs.filter { klib -> klib !in hotModuleKlibs },
                pluginClasspath = buildList {
                    if (isCompose(m)) {
                        val compose = composePluginJar
                            ?: userReadableError(
                                "Module '${m.userReadableName}' composes but the compose compiler plugin jar " +
                                        "was not resolved (is it declared in settings.kotlin.compilerPlugins?).",
                            )
                        add(compose)
                        val stub = progressStubJar
                            ?: userReadableError(
                                "Module '${m.userReadableName}' composes but the compose ProgressManager stub " +
                                        "jar was not resolved (konanc's classpath only carries RELOCATED intellij " +
                                        "classes; the stub must ride the plugin classpath).",
                            )
                        add(stub)
                    }
                    add(kodeePluginJar)
                },
                kirArtifact = kirDir.resolve("$sanitizedModuleName.kir"),
                klib = result.compiledKlib
                    ?: userReadableError("No klib compiled for '${m.userReadableName}'"),
                dependsOnModules = hot.mapNotNull { hotModule ->
                    // a direct hot dependency: a hot module's klib this unit compiled against
                    val klib = klibByModule[hotModule]?.compiledKlib
                    if (klib != null && klib in result.dependencyKlibs) hotModule.userReadableName else null
                }.distinct(),
            )
        }

        val staticPlans = static.map { m ->
            val result = klibByModule[m]
                ?: userReadableError("No native compilation result for '${m.userReadableName}'")
            KodeeNativeStaticModulePlan(
                moduleName = m.userReadableName,
                sourceRoots = sourceRoots(m),
                klib = result.compiledKlib ?: userReadableError("No klib compiled for '${m.userReadableName}'"),
            )
        }

        val appResult = klibByModule[module]
            ?: userReadableError("No native compilation result for '${module.userReadableName}'")
        // the binary compiles every STATIC module's sources into itself alongside the VM and
        // the glue, so no module klib of the closure (hot or static) may be linked too
        val closureModuleKlibs = closure.mapNotNull { pair -> klibByModule[pair.first]?.compiledKlib }.toSet()
        val binaryKlibs = appResult.dependencyKlibs.filter { klib -> klib !in closureModuleKlibs }
        // androidx publishes the compose runtime as one klib per target module, the file
        // names all lowercase (`runtime-iossimulatorarm64-1.13.0.klib`)
        val klibTarget = klibArtifactTargetName(targetName)
        val composeRuntimeKlib = binaryKlibs.firstOrNull { klib ->
            klib.name.startsWith("runtime-") && klib.name.contains(klibTarget)
        }

        KodeeNativeRunPlan(
            appModuleName = module.userReadableName,
            modules = modulePlans,
            staticModules = staticPlans,
            binaryKlibs = binaryKlibs,
            composeRuntimeKlib = composeRuntimeKlib,
            composePluginJar = if (anyComposes) composePluginJar else null,
            composeStubJar = if (anyComposes) progressStubJar else null,
            kodeeNativeRepo = artifacts.kodeeNativeRepo,
            konanDist = artifacts.konanDist,
            targetName = targetName,
            stateDir = stateDir,
        )
    }

    /**
     * Every module of the run in topological order (dependencies first), paired with isHot:
     * the target plus every transitive source dependency on [platform] that applies the kodee
     * compiler plugin. Modules on the platform WITHOUT the plugin are the STATIC side — their
     * sources compile into the VM binary (like a library), never hot-reloaded. Modules not on
     * [platform] are traversed through but not part of the native run.
     */
    private fun moduleClosure(target: AmperModule, platform: Platform): List<Pair<AmperModule, Boolean>> {
        if (kodeePluginConfigOf(target) == null) userReadableError(moduleDoesNotApplyPluginMessage(target))
        val visited = mutableSetOf<AmperModule>()
        val order = ArrayList<Pair<AmperModule, Boolean>>()
        fun visit(m: AmperModule) {
            if (!visited.add(m)) return
            for (fragment in m.fragments.filter { fragment -> !fragment.isTest }) {
                for (dep in fragment.externalDependencies.filterIsInstance<LocalModuleDependency>()) {
                    visit(dep.module)
                }
            }
            if (platform !in m.leafPlatforms) return // traversed through, but not part of this native run
            val isHot = m == target || kodeePluginConfigOf(m) != null
            order.add(m to isHot)
        }
        visit(target)
        return order
    }

    private fun konanTargetName(platform: Platform): String = when (platform) {
        Platform.LINUX_X64 -> "linux_x64"
        Platform.LINUX_ARM64 -> "linux_arm64"
        Platform.MACOS_X64 -> "macos_x64"
        Platform.MACOS_ARM64 -> "macos_arm64"
        Platform.IOS_ARM64 -> "ios_arm64"
        Platform.IOS_X64 -> "ios_x64"
        Platform.IOS_SIMULATOR_ARM64 -> "ios_simulator_arm64"
        Platform.TVOS_ARM64 -> "tvos_arm64"
        Platform.TVOS_X64 -> "tvos_x64"
        Platform.TVOS_SIMULATOR_ARM64 -> "tvos_simulator_arm64"
        Platform.WATCHOS_ARM32 -> "watchos_arm32"
        Platform.WATCHOS_ARM64 -> "watchos_arm64"
        Platform.WATCHOS_DEVICE_ARM64 -> "watchos_device_arm64"
        Platform.WATCHOS_SIMULATOR_ARM64 -> "watchos_simulator_arm64"
        Platform.MINGW_X64 -> "mingw_x64"
        Platform.ANDROID_NATIVE_ARM32 -> "android_arm32"
        Platform.ANDROID_NATIVE_ARM64 -> "android_arm64"
        Platform.ANDROID_NATIVE_X64 -> "android_x64"
        Platform.ANDROID_NATIVE_X86 -> "android_x86"
        else -> userReadableError(
            "KoDeE native mode supports the leaf native targets, but the target is '${platform.pretty}'",
        )
    }

    private fun moduleDoesNotApplyPluginMessage(module: AmperModule): String =
        "Module '${module.userReadableName}' does not apply the '$KODEE_COMPILER_PLUGIN_ID' compiler " +
                "plugin, so it produces no KIR artifact and cannot run under KoDeE.\n\n" +
                "Add it to the module's settings.kotlin.compilerPlugins (see the KoDeE project's " +
                "module templates for an example)."

    private fun kodeePluginConfigOf(module: AmperModule): SCompilerPluginConfig? = module.fragments
        .filter { fragment -> !fragment.isTest }
        .flatMap { fragment -> fragment.compilerPluginConfigs() }
        .firstOrNull { config -> config.id == KODEE_COMPILER_PLUGIN_ID }

    // ---------------------------------------------------------------- session

    private fun ensureDaemon(plan: KodeeNativeRunPlan, artifacts: FlowArtifacts) {
        val handle = KodeeNativeDaemonManager.ensureDaemon(plan, artifacts.hotprojectJar)
        if (handle.reused) {
            logger.info(
                "Reusing the hot compiler daemon (${plan.modules.size} unit(s): " +
                        "${plan.modules.joinToString { it.moduleName }}; sessions stay warm)",
            )
            return
        }
        logger.info("Started the hot compiler daemon (${plan.modules.size} unit(s): ${plan.modules.joinToString { it.moduleName }})")
        val cold = KodeeNativeDaemonManager.awaitFirstWave(plan, timeout = COLD_WAVE_TIMEOUT)
            ?: userReadableError(
                "The hot compiler daemon did not finish its cold wave in ${COLD_WAVE_TIMEOUT.inWholeMinutes} " +
                        "minutes; see ${plan.daemonLogFile.absolutePathString()}",
            )
        if (""""state":"RED"""" in cold) {
            userReadableError("The project does not compile:\n" + renderUnitErrors(cold))
        }
    }

    /** Human-readable RED-unit diagnostics out of the daemon's status document. */
    private fun renderUnitErrors(status: String): String =
        Regex(""""name":"([^"]*)","state":"RED","ms":\d+,"errors":"((?:[^"\\]|\\.)*)"""")
            .findAll(status)
            .joinToString("\n") { match ->
                val name = match.groupValues[1]
                val errors = match.groupValues[2]
                    .replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\")
                "$name: $errors"
            }
            .ifEmpty { "see the daemon log for details" }

    private fun binaryKlibsOf(plan: KodeeNativeRunPlan, cliContext: ProjectCliContext): List<String> =
        plan.binaryKlibs.map { it.name }

    /** `<artifact>-<target>-<version>[-cinterop-<name>].klib` -> the version-less artifact id. */
    private fun klibArtifactId(fileName: String): String =
        Regex("""^(.*)-\d+\.\d+\.\d+(-cinterop-.*)?\.klib$""").find(fileName)?.groupValues?.get(1) ?: fileName

    private fun generateGlue(plan: KodeeNativeRunPlan): KodeeGlueGenerator.Result {
        val userModules = plan.modules.map { module -> module.moduleName }.toSet()
        val result = KodeeGlueGenerator.generate(plan.kirArtifacts, userModules)
        plan.glueFile.createParentDirectories()
        plan.glueFile.writeText(result.glue)
        logger.info(
            "Glue: ${result.wrapperCount} wrapper(s), ${result.skipped.size} skipped " +
                    "-> ${plan.glueFile.fileName}",
        )
        result.skipped.forEach { pair -> logger.debug("kgen: skipped {} — {}", pair.first, pair.second) }
        return result
    }

    /**
     * The ktor CIO klib tree the VM console (src-console) links against, fetched on first
     * need into kodee-native's build/klibs cache by tools/fetch-ktor-klibs.sh. Returns the
     * -l paths; empty only when the fetch fails (the error aborts the flow).
     */
    internal suspend fun ensureKtorKlibs(
        cliContext: ProjectCliContext,
        kodeeNativeRepo: Path,
        targetName: String,
    ): List<Path> {
        val fetch = kodeeNativeRepo.resolve("tools/fetch-ktor-klibs.sh")
        if (!Files.exists(fetch)) {
            userReadableError("The kodee-native checkout has no $fetch — the VM console needs it (update the repo).")
        }
        val result = cliContext.processRunner.runProcess(
            workingDir = kodeeNativeRepo,
            command = listOf("sh", fetch.absolutePathString(), targetName),
            outputMode = ProcessOutputMode.capture(),
        )
        if (result.exitCode.value != 0) {
            userReadableError("Could not fetch the ktor klibs for the VM console (exit ${result.exitCode.value}) — see the output above.")
        }
        val listFile = Path(result.stdout.trim().lineSequence().last { it.isNotBlank() })
        if (!Files.exists(listFile)) {
            userReadableError("fetch-ktor-klibs.sh printed no klib list for '$targetName' (got: ${result.stdout}).")
        }
        return listFile.toFile().readLines().filter { it.isNotBlank() }.map { Path(it.trim()) }
    }

    private suspend fun ensureBinary(
        plan: KodeeNativeRunPlan,
        glue: KodeeGlueGenerator.Result,
        artifacts: FlowArtifacts,
        cliContext: ProjectCliContext,
        consoleKlibs: List<Path> = emptyList(),
    ) {
        val vmSources = plan.vmSources(plan.targetName)
        val staticSources = plan.staticModules
            .flatMap { module -> module.sourceRoots }
            .flatMap { root -> root.toFile().walkTopDown().filter { it.isFile && it.extension == "kt" }.map { it.toPath() } }
            .sortedBy { path -> path.name }
        val consoleSources = plan.consoleSources()
        // ktor's klib tree overlaps the app's dependency closure (atomicfu, coroutines,
        // serialization — resolved at different versions): the app's klibs are what its
        // modules compiled against, so they win and the console tree contributes only
        // what the closure does not already provide (KLIB unique_name would reject both)
        val effectiveConsoleKlibs = consoleKlibs.filter { klib -> klibArtifactId(klib.name) !in plan.binaryKlibs.map { klibArtifactId(it.name) }.toSet() }
        val fingerprint = plan.binaryFingerprint(glue.glue, vmSources, staticSources, consoleSources, effectiveConsoleKlibs)
        if (plan.binaryIsCurrent(fingerprint)) {
            logger.info("VM binary is up to date (${plan.binaryPath.fileName})")
            return
        }
        Files.createDirectories(plan.binaryPath.toAbsolutePath().parent)
        // delete the old binary first: a failed link must not leave a stale kexe masquerading
        // as a fresh one (the kodee-native samples learned this twice)
        Files.deleteIfExists(plan.binaryPath)
        logger.info("Linking the kodee-native VM binary (glue shape changed)...")

        logger.info("Binary klibs: {}", binaryKlibsOf(plan, cliContext))
        val args = buildList {
            add("konanc")
            vmSources.forEach { path -> add(path.absolutePathString()) }
            staticSources.forEach { path -> add(path.absolutePathString()) }
            consoleSources.forEach { path -> add(path.absolutePathString()) }
            add(plan.glueFile.absolutePathString())
            plan.binaryKlibs.forEach { klib -> add("-l"); add(klib.absolutePathString()) }
            effectiveConsoleKlibs.forEach { klib -> add("-l"); add(klib.absolutePathString()) }
            plan.composePluginJar?.let { jar -> add("-Xplugin=${jar.absolutePathString()}") }
            plan.composeStubJar?.let { jar -> add("-Xplugin=${jar.absolutePathString()}") }
            plan.composeRuntimeKlib?.let { klib -> add("-friend-modules=${klib.absolutePathString()}") }
            add("-target"); add(plan.targetName)
            add("-e"); add(VM_ENTRY)
            add("-opt")
            add("-o"); add(plan.binaryPath.absolutePathString())
        }
        val result = cliContext.processRunner.runProcess(
            workingDir = cliContext.projectRoot.path,
            command = buildList {
                add(artifacts.javaExecutable.absolutePathString())
                add("-Xmx3G")
                add("-ea")
                add("-XX:TieredStopAtLevel=1")
                add("-Dfile.encoding=UTF-8")
                add("-Dkonan.home=${plan.konanDist.absolutePathString()}")
                add("--enable-native-access=ALL-UNNAMED")
                add("-cp")
                add(plan.konanDist.resolve("konan/lib/kotlin-native-compiler-embeddable.jar").absolutePathString())
                add("org.jetbrains.kotlin.cli.utilities.MainKt")
                addAll(args)
            },
            outputMode = ProcessOutputMode.Inherit,
        )
        if (result.exitCode.value != 0 || !Files.exists(plan.binaryPath)) {
            userReadableError(
                "Could not link the kodee-native VM binary (exit ${result.exitCode.value}); see the output above.",
            )
        }
        plan.storeBinaryFingerprint(fingerprint)
    }
}

private val logger = LoggerFactory.getLogger("kodee")
