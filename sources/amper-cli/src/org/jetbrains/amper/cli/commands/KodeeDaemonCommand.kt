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
import org.jetbrains.amper.kodee.HotDaemonClient
import org.jetbrains.amper.kodee.KodeeNativeDaemonManager
import java.nio.file.Files
import kotlin.io.path.readText

/**
 * Reports on and stops the resident hot compiler daemons (`kotlin run --kodee` leaves them alive
 * on purpose — that is what keeps the compiler session hot between invocations):
 *
 *  - the multi-unit JVM hot compiler daemon (`kodee-hot/multi`, control API),
 *  - the resident native hot compiler daemon of every target that ran in kodee mode
 *    (`kodee-native/<konan target>/`).
 *
 *   kotlin kodee-daemon status       — every daemon and its last state
 *   kotlin kodee-daemon stop         — stop them all
 */
internal class KodeeDaemonCommand : AmperProjectAwareCommand(name = "kodee-daemon") {

    private enum class Action { status, stop }

    private val action by argument(help = "What to do with the hot compiler daemons: 'status' or 'stop'").enum<Action>()

    private val module by moduleOption(
        help = "Only affect the daemon state directory with this name (default: all of them)",
    )

    override fun help(context: Context): String =
        "Inspect or stop the resident hot compiler daemons started by `kotlin run --kodee`"

    override fun helpEpilog(context: Context): String = """
        **Examples:**
        ```
        # show every daemon and each unit's last hot compile
        kotlin kodee-daemon status

        # stop the daemons (JVM multi-unit daemon + native hot dump daemons)
        kotlin kodee-daemon stop
        ```
    """.trimIndent()

    override suspend fun run(cliContext: ProjectCliContext) {
        val jvmDirs = jvmDaemonDirs(cliContext)
        val nativeDirs = nativeDaemonDirs(cliContext)
        if (jvmDirs.isEmpty() && nativeDirs.isEmpty()) {
            if (action == Action.status) {
                println("No hot compiler daemons (none were started with `kotlin run --kodee`).")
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

        for (nativeDir in nativeDirs) {
            val targetName = nativeDir.fileName.toString()
            when (action) {
                Action.status -> println("native[$targetName]: ${KodeeNativeDaemonManager.daemonStatus(nativeDir)}")
                Action.stop -> {
                    val stopped = KodeeNativeDaemonManager.stopDaemon(nativeDir)
                    println(
                        if (stopped) "native[$targetName]: hot compiler daemon stopped"
                        else "native[$targetName]: hot compiler daemon was not running",
                    )
                }
            }
        }
    }

    /** The multi-unit JVM daemon state directories under `kodee-hot/`. */
    private fun jvmDaemonDirs(cliContext: ProjectCliContext): List<java.nio.file.Path> {
        val poolRoot = cliContext.buildOutputRoot.path.resolve("kodee-hot")
        if (!Files.isDirectory(poolRoot)) return emptyList()
        return Files.list(poolRoot).use { it.filter { dir -> Files.isDirectory(dir) }.toList() }
            .filter { dir -> module == null || dir.fileName.toString() == module }
    }

    /**
     * The native hot compiler daemons' state directories — one per konan target
     * (`kodee-native/<target>/`), each holding its own resident daemon. A legacy flat
     * `kodee-native/` layout (the daemon state directly in the root) is still recognized.
     */
    private fun nativeDaemonDirs(cliContext: ProjectCliContext): List<java.nio.file.Path> {
        val root = cliContext.buildOutputRoot.path.resolve("kodee-native")
        if (!Files.isDirectory(root)) return emptyList()
        val subDirs = Files.list(root).use { it.filter { dir -> Files.isDirectory(dir) }.toList() }
            .filter { dir -> module == null || dir.fileName.toString() == module }
        if (subDirs.isNotEmpty()) return subDirs
        // legacy flat layout: the daemon state lives in kodee-native/ itself
        return if (Files.exists(root.resolve("daemon.pid"))) [root] else emptyList()
    }
}
