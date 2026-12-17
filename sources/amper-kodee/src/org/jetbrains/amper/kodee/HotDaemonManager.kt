/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors to the Kotlin Programming Language.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.kodee

import org.jetbrains.amper.processes.ProcessLeak
import org.jetbrains.amper.processes.startLongLivedProcess
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Manages the multi-unit hot compiler daemon: ONE long-lived daemon process for the
 * whole hot project (every hot module is one compilation unit of its descriptor),
 * kept alive across CLI invocations so the compiler state — resident library tiers
 * parsed once, classpath indexes, plugin loading, warm JIT — is paid for once and
 * reused for every later `run`, edit, recompile and push.
 *
 * Daemon lifetime is deliberately decoupled from the CLI process:
 *  - the daemon is a long-lived child with no shutdown hook ([startLongLivedProcess]),
 *  - its handshake (`control.json`: control port) lives in the plan's daemon directory,
 *  - liveness is established by pinging the control API, not by trusting PID files,
 *  - a stale daemon (different sources/classpath/plugins/dependency edges) is stopped
 *    and restarted,
 *  - `kodee-daemon stop` (or the control API) shuts it down explicitly.
 *
 * The application process, by contrast, is a normal child of the CLI and dies with it.
 */
/** What a multi-unit daemon status document says about the wave it reports. */
enum class HotWaveState {
    /** The wave is still running: some unit has no compile result yet (reported as "COLD"). */
    RUNNING,
    /** The wave finished and every unit's latest compile is green. */
    GREEN,
    /** The wave finished with at least one red unit. */
    RED,
}

object HotDaemonManager {

    data class DaemonHandle(
        /** The daemon's control API port; null if the daemon has no control surface (should not happen). */
        val controlPort: Int?,
        /** True if an already-running daemon was reused (its compiler session stayed hot). */
        val reused: Boolean,
    )

    fun ensureDaemon(plan: KodeeHotRunPlan): DaemonHandle {
        // 1. a daemon from a previous invocation may still be alive and hot
        reconnect(plan)?.let { return DaemonHandle(it, reused = true) }

        // 2. if a daemon exists but is stale (different sources/classpath/plugins), stop it
        readControlPort(plan.multiControlFile)?.let { port -> HotDaemonClient.exit(port) }
        Files.createDirectories(plan.multiDaemonDir)

        // 3. start a fresh daemon; the cold wave happens inside it
        spawn(plan)

        // 4. wait for the control handshake, then for the cold wave
        val port = waitForControl(plan, timeout = 90.seconds)
            ?: error("Hot compiler daemon did not start; see ${plan.multiDaemonLogFile.absolutePathString()}")
        return DaemonHandle(port, reused = false)
    }

    /**
     * The wave verdict of a multi-unit daemon status document: the wave is finished only
     * when EVERY compilation unit carries a compile result (a unit still waiting for its
     * compile in the running wave reports "COLD"), and green only when every unit is green.
     *
     * The daemon serves this document live while a wave is running: units compile in
     * topological order (the application module is usually the last), so a green unit in
     * the document does NOT mean the wave is over. Callers that gate an application boot
     * on a wave must wait for [HotWaveState.GREEN]: the app starts from the KIR artifacts
     * on disk, and those can be PARTIAL fragments left by incremental compiles (the task
     * graph's plain compiles dump only the recompiled files) — only a complete green wave
     * re-dumps every unit in full.
     *
     * An unreadable or unit-less document is [HotWaveState.RUNNING]: a daemon that cannot
     * be understood is one to keep waiting for, never one to boot an application from.
     */
    fun waveState(statusDocument: String): HotWaveState {
        val units = try {
            val document = Json.parse(statusDocument) as? Map<*, *>
            document?.get("units") as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return HotWaveState.RUNNING
        if (units.isEmpty()) return HotWaveState.RUNNING
        val states = units.mapNotNull { unit -> (unit as? Map<*, *>)?.get("state") as? String }
        if (states.size != units.size) return HotWaveState.RUNNING
        if ("COLD" in states) return HotWaveState.RUNNING
        return if (states.all { it == "GREEN" }) HotWaveState.GREEN else HotWaveState.RED
    }

    /**
     * Waits until the daemon reports a FINISHED wave ([HotWaveState.GREEN] or
     * [HotWaveState.RED] — every unit has a compile result).
     * Returns the status document of that wave or null on timeout.
     */
    fun awaitFirstWave(controlPort: Int, timeout: Duration): String? {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            val status = HotDaemonClient.status(controlPort)
            if (status != null && waveState(status) != HotWaveState.RUNNING) return status
            Thread.sleep(200)
        }
        return null
    }

    fun stopDaemon(plan: KodeeHotRunPlan): Boolean {
        val port = readControlPort(plan.multiControlFile) ?: return false
        val stopped = HotDaemonClient.exit(port)
        if (stopped) {
            Files.deleteIfExists(plan.multiControlFile)
        }
        return stopped
    }

    fun daemonStatus(plan: KodeeHotRunPlan): String? {
        val port = readControlPort(plan.multiControlFile) ?: return null
        return HotDaemonClient.status(port)
    }

    /** The daemon command line: the project descriptor plus the daemon's own wiring. */
    private fun daemonCommand(plan: KodeeHotRunPlan): List<String> {
        val classpathSeparator = if (System.getProperty("os.name").lowercase().contains("windows")) ";" else ":"
        return buildList {
            add(plan.javaExecutable.absolutePathString())
            add("-cp")
            add("${plan.kotlinCompilerJar.absolutePathString()}${classpathSeparator}${plan.hotJar.absolutePathString()}")
            add("org.jetbrains.kotlin.hot.HotProjectMainKt")
            add("--hot-project=${HotProjectDescriptor.write(plan).absolutePathString()}")
            add("--hot-kodee=${plan.appUrl}")
            add("--hot-status=${plan.multiStatusFile.absolutePathString()}")
            add("--hot-control=${plan.multiControlFile.absolutePathString()}")
            add("--hot-work=${plan.multiDaemonDir.resolve("work").absolutePathString()}")
        }
    }

    private fun reconnect(plan: KodeeHotRunPlan): Int? {
        val port = readControlPort(plan.multiControlFile) ?: return null
        val fingerprint = plan.multiDaemonDir.resolve("launch.fingerprint")
        if (!Files.exists(fingerprint) || fingerprint.readText() != plan.multiDaemonFingerprint()) {
            return null // stale daemon: it compiles a different project shape
        }
        val status = HotDaemonClient.status(port) ?: return null
        return if (""""state":"GREEN"""" in status || """"state":"RED"""" in status || """"state":"COLD"""" in status) port else null
    }

    @OptIn(ProcessLeak::class) // the daemon deliberately outlives CLI invocations — that is the point of hot sessions
    private fun spawn(plan: KodeeHotRunPlan) {
        Files.createDirectories(plan.multiDaemonDir)
        plan.multiDaemonDir.resolve("launch.fingerprint").toFile().writeText(plan.multiDaemonFingerprint())
        // start the log CLEAN: an appended log would carry the previous generation's
        // failures, and diagnostics printed from its tail would report stale errors
        Files.deleteIfExists(plan.multiDaemonLogFile)
        // the descriptor is written as part of building the daemon command
        startLongLivedProcess(
            command = daemonCommand(plan),
            outputFileRedirect = plan.multiDaemonLogFile,
        )
    }

    private fun waitForControl(plan: KodeeHotRunPlan, timeout: Duration): Int? {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            readControlPort(plan.multiControlFile)?.let { port ->
                if (HotDaemonClient.status(port) != null) return port
            }
            if (!Files.exists(plan.multiDaemonLogFile)) {
                error("Hot compiler daemon produced no log; see ${plan.multiDaemonLogFile.absolutePathString()}")
            }
            Thread.sleep(200)
        }
        return null
    }

    private fun readControlPort(controlFile: Path): Int? {
        if (!Files.exists(controlFile)) return null
        val match = Regex(""""port":\s*(\d+)""").find(controlFile.readText()) ?: return null
        return match.groupValues[1].toIntOrNull()
    }
}
