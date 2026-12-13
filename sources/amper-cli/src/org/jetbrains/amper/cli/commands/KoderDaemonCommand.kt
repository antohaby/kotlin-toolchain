/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.types.enum
import org.jetbrains.amper.cli.options.moduleOption
import org.jetbrains.amper.cli.context.ProjectCliContext
import org.jetbrains.amper.cli.userReadableError
import org.jetbrains.amper.koder.HotDaemonClient
import org.jetbrains.amper.koder.KoderNativeDaemonManager
import java.nio.file.Files
import kotlin.io.path.readText

/**
 * Reports on and stops the resident hot compiler daemons (`kotlin run --koder` leaves them alive
 * on purpose — that is what keeps the compiler session hot between invocations):
 *
 *  - the multi-unit JVM hot compiler daemon (`koder-hot/multi`, control API),
 *  - the native hot dump daemons, one per hot module (`koder-native/daemons/<module>`).
 *
 *   kotlin koder-daemon status       — every daemon and its last state
 *   kotlin koder-daemon stop         — stop them all
 */
internal class KoderDaemonCommand : AmperProjectAwareCommand(name = "koder-daemon") {

    private enum class Action { status, stop }

    private val action by argument(help = "What to do with the hot compiler daemons: 'status' or 'stop'").enum<Action>()

    private val module by moduleOption(
        help = "Only affect the daemon state directory with this name (default: all of them)",
    )

    override fun help(context: Context): String =
        "Inspect or stop the resident hot compiler daemons started by `kotlin run --koder`"

    override fun helpEpilog(context: Context): String = """
        **Examples:**
        ```
        # show every daemon and each unit's last hot compile
        kotlin koder-daemon status

        # stop the daemons (JVM multi-unit daemon + native hot dump daemons)
        kotlin koder-daemon stop
        ```
    """.trimIndent()

    override suspend fun run(cliContext: ProjectCliContext) {
        val jvmDirs = jvmDaemonDirs(cliContext)
        val nativeDir = nativeDaemonDir(cliContext)
        if (jvmDirs.isEmpty() && !java.nio.file.Files.isDirectory(nativeDir)) {
            if (action == Action.status) {
                println("No hot compiler daemons (none were started with `kotlin run --koder`).")
                return
            }
            userReadableError("No hot compiler daemons to stop.")
        }

        for (dir in jvmDirs) {
            val controlFile = dir.resolve("control.json")
            val port = if (Files.exists(controlFile)) {
                Regex(""""port":\s*(\d+)""").find(controlFile.readText())?.groupValues?.get(1)?.toIntOrNull()
            } else {
                null
            }
            val moduleName = dir.fileName.toString()
            when (action) {
                Action.status -> {
                    val status = port?.let { HotDaemonClient.status(it) }
                    if (status == null) {
                        println("$moduleName: daemon NOT running (stale state in $dir)")
                    } else {
                        println("$moduleName: daemon alive on control port $port, $status")
                    }
                }
                Action.stop -> {
                    val stopped = port?.let { HotDaemonClient.exit(it) } == true
                    if (stopped) {
                        Files.deleteIfExists(controlFile)
                        println("$moduleName: daemon stopped")
                    } else {
                        println("$moduleName: daemon was not running")
                    }
                }
            }
        }

        if (java.nio.file.Files.isDirectory(nativeDir)) {
            when (action) {
                Action.status -> println("native: ${KoderNativeDaemonManager.daemonStatus(nativeDir)}")
                Action.stop -> {
                    val stopped = KoderNativeDaemonManager.stopDaemon(nativeDir)
                    println(
                        if (stopped) "native: hot compiler daemon stopped"
                        else "native: hot compiler daemon was not running",
                    )
                }
            }
        }
    }

    /** The multi-unit JVM daemon state directories under `koder-hot/`. */
    private fun jvmDaemonDirs(cliContext: ProjectCliContext): List<java.nio.file.Path> {
        val poolRoot = cliContext.buildOutputRoot.path.resolve("koder-hot")
        if (!Files.isDirectory(poolRoot)) return emptyList()
        return Files.list(poolRoot).use { it.filter { dir -> Files.isDirectory(dir) }.toList() }
            .filter { dir -> module == null || dir.fileName.toString() == module }
    }

    /** The single native hot compiler daemon's state directory (`koder-native/`). */
    private fun nativeDaemonDir(cliContext: ProjectCliContext): java.nio.file.Path =
        cliContext.buildOutputRoot.path.resolve("koder-native")
}
