/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import org.jetbrains.amper.processes.ProcessLeak
import org.jetbrains.amper.processes.startLongLivedProcess
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.absolutePathString
import kotlin.io.path.readText
import kotlin.time.Duration

/**
 * Manages the ONE resident hot compiler daemon of a kodee-native run — the klib twin of
 * [HotDaemonManager]: a single long-lived hotproject process (all klibs loaded once per
 * library tier, one watch loop, waves in topological order), kept alive across CLI
 * invocations so the library sessions and the JIT stay warm.
 *
 * Lifetime rules mirror the JVM daemon: liveness is established by the OS process handle,
 * not by trusting PID files; a stale daemon (different units/klibs/plugins) is stopped and
 * restarted; the cold wave is awaited via the daemon's status document (fresh per
 * generation — the status file is deleted at spawn, so no previous generation's state can
 * be mistaken for this one's).
 */
object KodeeNativeDaemonManager {

    data class DaemonHandle(
        /** True if an already-running daemon was reused (its sessions stayed warm). */
        val reused: Boolean,
    )

    fun ensureDaemon(plan: KodeeNativeRunPlan, hotprojectJar: Path): DaemonHandle {
        Files.createDirectories(plan.stateDir)
        val fingerprint = plan.daemonFingerprint(hotprojectJar)
        if (daemonIsAlive(plan) && plan.fingerprintFile.exists() && plan.fingerprintFile.readText() == fingerprint) {
            return DaemonHandle(reused = true)
        }
        stopDaemon(plan) // stale or dead: make room for a fresh one
        plan.writeDescriptor()
        plan.fingerprintFile.toFile().writeText(fingerprint)
        spawn(plan, hotprojectJar)
        return DaemonHandle(reused = false)
    }

    /**
     * Waits until the daemon's status document reports a finished cold wave. Returns the
     * document, or null on timeout.
     */
    fun awaitFirstWave(plan: KodeeNativeRunPlan, timeout: Duration): String? {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            val status = readStatus(plan)
            if (status != null && (""""state":"GREEN"""" in status || """"state":"RED"""" in status)) {
                return status
            }
            if (!Files.exists(plan.daemonLogFile)) {
                error("Hot compiler daemon produced no log; see ${plan.daemonLogFile.absolutePathString()}")
            }
            Thread.sleep(200)
        }
        return null
    }

    fun stopDaemon(plan: KodeeNativeRunPlan): Boolean = stopDaemon(plan.stateDir)

    /** Stops the daemon whose state lives in [stateDir]; true if a live daemon was stopped. */
    fun stopDaemon(stateDir: Path): Boolean {
        val pidFile = stateDir.resolve("daemon.pid")
        val pid = readPid(pidFile) ?: return false
        val stopped = ProcessHandle.of(pid).map { handle -> handle.destroy() }.orElse(false)
        Files.deleteIfExists(pidFile)
        return stopped
    }

    fun daemonStatus(plan: KodeeNativeRunPlan): String = daemonStatus(plan.stateDir)

    /** One-line status of the daemon whose state lives in [stateDir]. */
    fun daemonStatus(stateDir: Path): String {
        val pidFile = stateDir.resolve("daemon.pid")
        val statusFile = stateDir.resolve("status.json")
        val alive = readPid(pidFile)?.let { pid -> ProcessHandle.of(pid).isPresent } ?: false
        val status = if (statusFile.exists()) statusFile.readText() else null
        return when {
            alive -> "daemon alive" + (status?.let { ", $it" } ?: "")
            else -> "daemon NOT running (stale state in $stateDir)"
        }
    }

    private fun daemonIsAlive(plan: KodeeNativeRunPlan): Boolean {
        val pid = readPid(plan.pidFile) ?: return false
        return ProcessHandle.of(pid).isPresent
    }

    private fun readStatus(plan: KodeeNativeRunPlan): String? =
        if (plan.statusFile.exists()) plan.statusFile.readText() else null

    @OptIn(ProcessLeak::class) // the daemon deliberately outlives CLI invocations — that is the point of hot sessions
    private fun spawn(plan: KodeeNativeRunPlan, hotprojectJar: Path) {
        Files.createDirectories(plan.stateDir)
        // the status document and the log start empty per generation: the cold-wave wait and
        // the daemon's own state must never observe a previous generation's output
        Files.deleteIfExists(plan.statusFile)
        Files.deleteIfExists(plan.daemonLogFile)
        val process = startLongLivedProcess(
            command = plan.daemonCommand(hotprojectJar),
            outputFileRedirect = plan.daemonLogFile,
        )
        plan.pidFile.toFile().writeText(process.pid.toString())
    }

    private fun readPid(pidFile: Path): Long? {
        if (!Files.exists(pidFile)) return null
        return pidFile.readText().trim().toLongOrNull()
    }
}
