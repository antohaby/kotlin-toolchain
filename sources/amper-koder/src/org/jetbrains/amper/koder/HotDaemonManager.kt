/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors to the Kotlin Programming Language.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.koder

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
 *  - `koder-daemon stop` (or the control API) shuts it down explicitly.
 *
 * The application process, by contrast, is a normal child of the CLI and dies with it.
 */
object HotDaemonManager {

    data class DaemonHandle(
        /** The daemon's control API port; null if the daemon has no control surface (should not happen). */
        val controlPort: Int?,
        /** True if an already-running daemon was reused (its compiler session stayed hot). */
        val reused: Boolean,
    )

    fun ensureDaemon(plan: KoderHotRunPlan): DaemonHandle {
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
     * Waits until the daemon reports a finished cold wave (any unit state).
     * Returns the status document of that wave or null on timeout.
     */
    fun awaitFirstWave(controlPort: Int, timeout: Duration): String? {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            val status = HotDaemonClient.status(controlPort)
            if (status != null && """"state":"GREEN"""" in status) return status
            if (status != null && """"state":"RED"""" in status) return status
            Thread.sleep(200)
        }
        return null
    }

    fun stopDaemon(plan: KoderHotRunPlan): Boolean {
        val port = readControlPort(plan.multiControlFile) ?: return false
        val stopped = HotDaemonClient.exit(port)
        if (stopped) {
            Files.deleteIfExists(plan.multiControlFile)
        }
        return stopped
    }

    fun daemonStatus(plan: KoderHotRunPlan): String? {
        val port = readControlPort(plan.multiControlFile) ?: return null
        return HotDaemonClient.status(port)
    }

    /** The daemon command line: the project descriptor plus the daemon's own wiring. */
    private fun daemonCommand(plan: KoderHotRunPlan): List<String> {
        val classpathSeparator = if (System.getProperty("os.name").lowercase().contains("windows")) ";" else ":"
        return buildList {
            add(plan.javaExecutable.absolutePathString())
            add("-cp")
            add("${plan.kotlinCompilerJar.absolutePathString()}${classpathSeparator}${plan.hotJar.absolutePathString()}")
            add("org.jetbrains.kotlin.hot.HotProjectMainKt")
            add("--hot-project=${HotProjectDescriptor.write(plan).absolutePathString()}")
            add("--hot-koder=${plan.appUrl}")
            add("--hot-status=${plan.multiStatusFile.absolutePathString()}")
            add("--hot-control=${plan.multiControlFile.absolutePathString()}")
            add("--hot-work=${plan.multiDaemonDir.resolve("work").absolutePathString()}")
        }
    }

    private fun reconnect(plan: KoderHotRunPlan): Int? {
        val port = readControlPort(plan.multiControlFile) ?: return null
        val fingerprint = plan.multiDaemonDir.resolve("launch.fingerprint")
        if (!Files.exists(fingerprint) || fingerprint.readText() != plan.multiDaemonFingerprint()) {
            return null // stale daemon: it compiles a different project shape
        }
        val status = HotDaemonClient.status(port) ?: return null
        return if (""""state":"GREEN"""" in status || """"state":"RED"""" in status || """"state":"COLD"""" in status) port else null
    }

    @OptIn(ProcessLeak::class) // the daemon deliberately outlives CLI invocations — that is the point of hot sessions
    private fun spawn(plan: KoderHotRunPlan) {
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

    private fun waitForControl(plan: KoderHotRunPlan, timeout: Duration): Int? {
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
