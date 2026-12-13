/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.koder

import org.jetbrains.amper.processes.ProcessLeak
import org.jetbrains.amper.processes.startLongLivedProcess
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.time.Duration

/**
 * Manages the resident hotdump daemons of a koder-native run: ONE long-lived konanc process per
 * hot module, kept alive across CLI invocations so the warm compiler session (klib metadata
 * caches, plugin loading, JIT) is paid for once and reused for every later `run` and edit.
 *
 * Mirrors [HotDaemonManager]'s lifetime rules, adapted to the file-based hotdump protocol
 * (no control API in v1): liveness is established by the OS process handle, not by trusting
 * PID files; a stale daemon (different sources/klibs/plugins) is stopped and restarted; the
 * initial dump is awaited by watching the KIR artifact's mtime and the daemon log.
 */
object KoderNativeDaemonManager {

    data class DaemonHandle(
        /** True if an already-running daemon was reused (its compiler session stayed hot). */
        val reused: Boolean,
    )

    fun ensureDaemon(plan: KoderNativeRunPlan, module: KoderNativeModulePlan, hotdumpJar: Path): DaemonHandle {
        Files.createDirectories(module.daemonDir)
        val fingerprint = module.daemonFingerprint(hotdumpJar, plan.konanDist)
        if (daemonIsAlive(module) && module.fingerprintFile.readText() == fingerprint) {
            return DaemonHandle(reused = true)
        }
        stopDaemon(module) // stale or dead: make room for a fresh one
        module.fingerprintFile.toFile().writeText(fingerprint)

        spawn(plan, module)
        return DaemonHandle(reused = false)
    }

    /**
     * Waits until the module's KIR artifact is newer than [sinceMillis] (a fresh dump landed)
     * or the daemon log reports a failed initial compile. Returns the log line or null on timeout.
     */
    fun awaitInitialDump(module: KoderNativeModulePlan, sinceMillis: Long, timeout: Duration): String? {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            if (Files.exists(module.kirArtifact) && module.kirArtifact.toFile().lastModified() >= sinceMillis) {
                return "[hotdump] ${module.kirArtifact.name} fresh"
            }
            if (Files.exists(module.daemonLogFile)) {
                val failed = module.daemonLogFile.toFile().readLines().lastOrNull { it.contains("no dump produced") }
                if (failed != null) return failed
            }
            Thread.sleep(200)
        }
        return null
    }

    fun stopDaemon(module: KoderNativeModulePlan): Boolean = stopDaemonDir(module.daemonDir)

    /**
     * Stops the daemon whose state lives in [daemonDir] (a `koder-native/daemons/<module>`
     * directory with a `daemon.pid`). Returns true if a live daemon was stopped.
     */
    fun stopDaemonDir(daemonDir: Path): Boolean {
        val pid = readPid(daemonDir.resolve("daemon.pid")) ?: return false
        val stopped = ProcessHandle.of(pid).map { handle -> handle.destroy() }.orElse(false)
        Files.deleteIfExists(daemonDir.resolve("daemon.pid"))
        return stopped
    }

    fun daemonStatus(module: KoderNativeModulePlan): String {
        val alive = daemonIsAlive(module)
        val fingerprintMatches = Files.exists(module.fingerprintFile)
        return if (alive) {
            "daemon alive (pid ${readPid(module.pidFile)})" + if (fingerprintMatches) "" else ", STALE fingerprint"
        } else {
            "daemon NOT running (stale state in ${module.daemonDir.absolutePathString()})"
        }
    }

    /** All daemon state directories under the run's state dir (for `koder-daemon status/stop`). */
    fun daemonDirs(stateDir: Path): List<Path> {
        val daemons = stateDir.resolve("daemons")
        if (!Files.isDirectory(daemons)) return emptyList()
        return Files.list(daemons).use { it.filter { dir -> Files.isDirectory(dir) }.toList().sortedBy { it.name } }
    }

    /** One-line status of the daemon whose state lives in [daemonDir], for `koder-daemon status`. */
    fun daemonDirStatus(daemonDir: Path): String {
        val pid = readPid(daemonDir.resolve("daemon.pid"))
        return if (pid != null && ProcessHandle.of(pid).isPresent) {
            "daemon alive (pid $pid)"
        } else {
            "daemon NOT running (stale state in ${daemonDir.absolutePathString()})"
        }
    }

    private fun daemonIsAlive(module: KoderNativeModulePlan): Boolean {
        val pid = readPid(module.pidFile) ?: return false
        return ProcessHandle.of(pid).isPresent
    }

    @OptIn(ProcessLeak::class) // the daemons deliberately outlive CLI invocations — that is the point of hot sessions
    private fun spawn(plan: KoderNativeRunPlan, module: KoderNativeModulePlan) {
        Files.createDirectories(module.daemonDir)
        // the log accumulates across daemon generations (Redirect.appendTo), but the
        // initial-dump wait must only see THIS generation's failures — start it empty
        Files.deleteIfExists(module.daemonLogFile)
        val process = startLongLivedProcess(
            command = plan.daemonCommand(module),
            outputFileRedirect = module.daemonLogFile,
            configureEnvironment = {
                // KODER_DUMP_ABORT skips the ~20s native backend nobody uses in the hot loop
                put("KODER_DUMP_ABORT", "1")
            },
        )
        module.pidFile.toFile().writeText(process.pid.toString())
    }

    private fun readPid(pidFile: Path): Long? {
        if (!Files.exists(pidFile)) return null
        return pidFile.readText().trim().toLongOrNull()
    }
}
