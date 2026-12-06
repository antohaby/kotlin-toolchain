/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.koder

import org.jetbrains.amper.processes.ProcessLeak
import org.jetbrains.amper.processes.startLongLivedProcess
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Manages the pool of hot compiler daemons: one daemon per module, kept alive across CLI
 * invocations so the compiler session (resident FIR library sessions, classpath index,
 * plugin loading, warm JIT) is paid for once and reused for every later `run`, edit and
 * recompile — the whole point of hot mode.
 *
 * Daemon lifetime is deliberately decoupled from the CLI process:
 *  - the daemon is a long-lived child with no shutdown hook ([startLongLivedProcess]),
 *  - its handshake (`control.json`: control port) lives in [KoderHotRunPlan.daemonDir],
 *  - liveness is established by pinging the control API, not by trusting PID files,
 *  - a stale daemon (different sources/classpath/plugins) is stopped and restarted,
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

    fun ensureDaemon(plan: KoderHotRunPlan, module: KoderModulePlan): DaemonHandle {
        // 1. a daemon from a previous invocation may still be alive and hot
        reconnect(plan, module)?.let { return DaemonHandle(it, reused = true) }

        // 2. if a daemon exists but is stale (different sources/classpath/plugins), stop it
        readControlPort(module)?.let { port -> HotDaemonClient.exit(port) }
        Files.createDirectories(module.daemonDir)

        // 3. start a fresh daemon; the cold compile happens inside it
        spawn(plan, module)

        // 4. wait for the control handshake, then for the cold transaction
        val port = waitForControl(plan, module, timeout = 60.seconds)
            ?: error("Hot compiler daemon did not start; see ${module.daemonLogFile.absolutePathString()}")
        return DaemonHandle(port, reused = false)
    }

    /**
     * Waits until the daemon reports a finished cold transaction (GREEN or RED).
     * Returns the status document of that transaction or null on timeout.
     */
    fun awaitFirstTransaction(controlPort: Int, timeout: Duration): String? {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            val status = HotDaemonClient.status(controlPort)
            if (status != null && """"state":"GREEN"""" in status) return status
            if (status != null && """"state":"RED"""" in status) return status
            Thread.sleep(200)
        }
        return null
    }

    fun stopDaemon(module: KoderModulePlan): Boolean {
        val port = readControlPort(module) ?: return false
        val stopped = HotDaemonClient.exit(port)
        if (stopped) {
            Files.deleteIfExists(module.controlFile)
        }
        return stopped
    }

    fun daemonStatus(module: KoderModulePlan): String? {
        val port = readControlPort(module) ?: return null
        return HotDaemonClient.status(port)
    }

    /** The daemon command line: the same `kotlinc` arguments a plain build would pass, plus `--hot-*` wiring. */
    private fun daemonCommand(plan: KoderHotRunPlan, module: KoderModulePlan): List<String> {
        val classpathSeparator = if (System.getProperty("os.name").lowercase().contains("windows")) ";" else ":"
        return buildList {
            add(plan.javaExecutable.absolutePathString())
            add("-cp")
            add("${plan.kotlinCompilerJar.absolutePathString()}${classpathSeparator}${plan.hotJar.absolutePathString()}")
            add("org.jetbrains.kotlin.hot.HotCompilerMainKt")
            module.sourceRoots.forEach { add(it.absolutePathString()) }
            add("-module-name")
            add(module.moduleName)
            add("-cp")
            add(module.compileClasspath.joinToString(classpathSeparator) { it.absolutePathString() })
            module.pluginClasspath.forEach { add("-Xplugin=${it.absolutePathString()}") }
            module.pluginOptions.toSortedMap().forEach { entry ->
                add("-P")
                add("plugin:koder:${entry.key}=${entry.value}")
            }
            add("--hot-koder=${plan.appUrl}")
            add("--hot-status=${module.statusFile.absolutePathString()}")
            add("--hot-control=${module.controlFile.absolutePathString()}")
        }
    }

    private fun reconnect(plan: KoderHotRunPlan, module: KoderModulePlan): Int? {
        val port = readControlPort(module) ?: return null
        val fingerprint = module.daemonDir.resolve("launch.fingerprint")
        if (!Files.exists(fingerprint) || fingerprint.readText() != module.daemonFingerprint(plan.hotJar)) {
            return null // stale daemon: it watches different sources or compiles against a different classpath
        }
        val status = HotDaemonClient.status(port) ?: return null
        return if (""""state":"GREEN"""" in status || """"state":"RED"""" in status || """"state":"COLD"""" in status) port else null
    }

    @OptIn(ProcessLeak::class) // the daemon deliberately outlives CLI invocations — that is the point of hot sessions
    private fun spawn(plan: KoderHotRunPlan, module: KoderModulePlan) {
        Files.createDirectories(module.daemonDir)
        module.daemonDir.resolve("launch.fingerprint").toFile().writeText(module.daemonFingerprint(plan.hotJar))
        startLongLivedProcess(
            command = daemonCommand(plan, module),
            outputFileRedirect = module.daemonLogFile,
        )
    }

    private fun waitForControl(plan: KoderHotRunPlan, module: KoderModulePlan, timeout: Duration): Int? {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            readControlPort(module)?.let { port ->
                if (HotDaemonClient.status(port) != null) return port
            }
            if (!Files.exists(module.daemonLogFile)) {
                error("Hot compiler daemon produced no log; see ${module.daemonLogFile.absolutePathString()}")
            }
            Thread.sleep(200)
        }
        return null
    }

    private fun readControlPort(module: KoderModulePlan): Int? {
        val file = module.controlFile
        if (!Files.exists(file)) return null
        val text = file.readText()
        val match = Regex(""""port":\s*(\d+)""").find(text) ?: return null
        return match.groupValues[1].toIntOrNull()
    }
}
