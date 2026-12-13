/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.types.enum
import org.jetbrains.amper.cli.options.moduleOption
import org.jetbrains.amper.cli.context.ProjectCliContext
import org.jetbrains.amper.cli.userReadableError
import org.jetbrains.amper.koder.HotDaemonClient
import java.nio.file.Files
import kotlin.io.path.readText

/**
 * Reports on and stops the hot compiler daemon (`kotlin run --koder` leaves it alive on
 * purpose — that is what keeps the compiler session hot between invocations).
 *
 *   kotlin koder-daemon status       — the daemon's last wave, per compilation unit
 *   kotlin koder-daemon stop         — stop the daemon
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
        # show the daemon and every unit's last hot compile
        kotlin koder-daemon status

        # stop the daemon
        kotlin koder-daemon stop
        ```
    """.trimIndent()

    override suspend fun run(cliContext: ProjectCliContext) {
        val poolRoot = cliContext.buildOutputRoot.path.resolve("koder-hot")
        if (!Files.isDirectory(poolRoot)) {
            if (action == Action.status) {
                println("No hot compiler daemons (none were started with `kotlin run --koder`).")
                return
            }
            userReadableError("No hot compiler daemons to stop.")
        }
        val daemonDirs = Files.list(poolRoot).use { it.filter { Files.isDirectory(it) }.toList() }
            .filter { module == null || it.fileName.toString() == module }
        if (daemonDirs.isEmpty()) {
            if (action == Action.status) {
                println("No hot compiler daemon for module '$module'.")
                return
            }
            userReadableError("No hot compiler daemon for module '$module'.")
        }

        for (dir in daemonDirs) {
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
    }
}
