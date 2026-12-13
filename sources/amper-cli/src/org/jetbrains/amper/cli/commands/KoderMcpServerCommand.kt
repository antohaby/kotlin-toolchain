/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.amper.cli.context.ProjectCliContext
import org.jetbrains.amper.cli.koder.KoderHotRun
import org.jetbrains.amper.cli.options.moduleOption
import org.jetbrains.amper.cli.project.preparePluginsAndReadModel
import org.jetbrains.amper.cli.userReadableError
import org.jetbrains.amper.frontend.AmperModule
import org.jetbrains.amper.frontend.Platform
import org.jetbrains.amper.frontend.schema.ProductType
import org.jetbrains.amper.koder.HotDaemonClient
import org.jetbrains.amper.koder.Json
import org.jetbrains.amper.koder.KoderHttpClient
import org.jetbrains.amper.koder.KoderMcpServer
import org.jetbrains.amper.koder.KoderMcpServer.McpTool
import org.jetbrains.amper.koder.KoderMcpServer.McpToolResult
import org.jetbrains.amper.processes.ProcessInput
import org.jetbrains.amper.processes.output.ProcessOutputListener
import org.jetbrains.amper.processes.output.ProcessOutputMode
import kotlin.io.path.absolutePathString

/**
 * An MCP (Model Context Protocol) server exposing the KoDeR dev loop to AI agents:
 *
 *   - run the application under the KoDeR VM (`koder_app_start` / `koder_app_stop`),
 *   - trigger hot compiles through the resident daemon (`koder_hot_compile`) —
 *     the daemon watches the sources anyway and pushes every green edit into the
 *     running app in ~0.1–0.3 s; the tool exists for synchronous feedback,
 *   - inspect the live runtime: functions/disassembly, classes, heap objects,
 *     suspended coroutines (`koder_functions`, `koder_function`, `koder_classes`,
 *     `koder_class`, `koder_objects`, `koder_coroutines`),
 *   - evaluate KIR expressions and patch bytecode WITHOUT recompiling
 *     (`koder_eval`, `koder_patch`).
 *
 * The tool set is a thin, typed wrapper over KoDeR's self-describing REST API
 * (`/api/schema`) and the hot daemon's control API — the design is deliberately
 * backportable: a runtime with a schema-driven control surface maps 1:1 onto MCP tools.
 */
internal class KoderMcpServerCommand : AmperProjectAwareCommand(name = "koder-mcp-server") {

    private val module by moduleOption(
        help = "The module to run under KoDeR (default: the single application module with the koder compiler plugin)",
    )

    private val consolePort by option(
        "--koder-port",
        help = "The port for the KoDeR web console and REST control API of the application (default 8090)",
    ).int()

    override fun help(context: Context): String =
        "Start an MCP server for AI agent integration with KoDeR: run the app under the hot compiler, " +
                "inspect its live runtime, patch code without recompiling."

    override fun helpEpilog(context: Context): String = """
        The following mcp.json config is possible:
        ```json
        {
            "mcpServers": {
                "koder": {
                    "command": "./kotlin",
                    "args": ["koder-mcp-server", "-m", "webstore"]
                }
            }
        }
        ```
    """.trimIndent()

    override suspend fun run(cliContext: ProjectCliContext) = coroutineScope {
        // The protocol stream is the one true stdout; everything else the CLI might print
        // (build progress, compile warnings, logs) is diverted to a session log file.
        val jsonOut = System.out
        val sessionLog = cliContext.projectTempRoot.path.resolve("koder-mcp-session.log").toFile()
        System.setOut(java.io.PrintStream(sessionLog, "UTF-8"))
        System.err.println("KoDeR MCP session log: ${sessionLog.absolutePath}")

        val model = cliContext.preparePluginsAndReadModel()
        val targetModule = module
            ?.let { name -> model.modules.firstOrNull { it.userReadableName == name } }
            ?: model.modules.singleOrNull { it.isKoderCandidate() }
            ?: userReadableError(
                "Specify the module to run under KoDeR with -m, or have exactly one application module " +
                        "that applies the 'koder' compiler plugin.",
            )
        if (Platform.JVM !in targetModule.leafPlatforms) {
            userReadableError("Module '${targetModule.userReadableName}' does not target the JVM; KoDeR needs JVM")
        }
        val port = consolePort ?: KoderHotRun.DEFAULT_CONSOLE_PORT

        // Session state, shared by the tools
        var plan: org.jetbrains.amper.koder.KoderHotRunPlan? = null
        var daemonPorts: Map<String, Int> = emptyMap()
        var appJob: Job? = null

        suspend fun ensureSession(): org.jetbrains.amper.koder.KoderHotRunPlan {
            plan?.let { return it }
            val built = KoderHotRun.buildKoderPlan(cliContext, model, targetModule, port)
            daemonPorts = KoderHotRun.prepareHotSession(built)
            plan = built
            return built
        }

        suspend fun appUrl(): String = ensureSession().appUrl

        fun get(url: String): String? = KoderHttpClient.request(url)
        suspend fun post(url: String, body: String): String? = KoderHttpClient.request(url, method = "POST", body = body)

        val tools = listOf(
            McpTool(
                name = "koder_app_start",
                description = "Run the module's application under the KoDeR VM with the resident hot compiler " +
                        "daemon attached: every saved source change is recompiled (~0.1-0.3 s) and pushed into " +
                        "the running app without a restart. Returns the console URL once the app is up. " +
                        "Idempotent: returns the URL of the already-running app.",
                inputSchema = """{"type":"object","properties":{},"required":[]}""",
                handler = { _ ->
                    ensureSession()
                    if (appJob == null || appJob!!.isCompleted) {
                        val p = plan!!
                        appJob = launch {
                            cliContext.processRunner.runProcess(
                                workingDir = cliContext.projectRoot.path,
                                command = KoderHotRun.appCommand(p, emptyList(), emptyList()),
                                outputMode = ProcessOutputMode.listen(
                                    // the app's own stdout stays in the CLI process log; MCP responses must stay clean JSON
                                    object : ProcessOutputListener {
                                        override fun onStdoutLine(line: String, pid: Long) {
                                            logger.debug("[koder-app] $line")
                                        }

                                        override fun onStderrLine(line: String, pid: Long) {
                                            logger.debug("[koder-app] $line")
                                        }
                                    },
                                ),
                                input = ProcessInput.Inherit,
                            )
                        }
                        // wait for the app's console to come up
                        var tries = 0
                        while (get("${p.appUrl}/api/schema") == null && tries < 100) {
                            delay(200)
                            tries++
                        }
                        if (get("${p.appUrl}/api/schema") == null) {
                            McpToolResult("Application did not come up on ${p.appUrl} within 20 s", isError = true)
                        } else {
                            McpToolResult("Application running under KoDeR: console and REST API on ${p.appUrl} (web console at ${p.appUrl}/, schema at ${p.appUrl}/api/schema)")
                        }
                    } else {
                        McpToolResult("Application already running on ${plan!!.appUrl}")
                    }
                },
            ),
            McpTool(
                name = "koder_app_stop",
                description = "Stop the running KoDeR application process (the hot compiler daemon stays alive, " +
                        "keeping the compiler session warm for the next start).",
                inputSchema = """{"type":"object","properties":{},"required":[]}""",
                handler = { _ ->
                    if (appJob == null || appJob!!.isCompleted) {
                        McpToolResult("Application is not running")
                    } else {
                        appJob!!.cancel()
                        McpToolResult(
                            "Application stopped; the multi-unit hot compiler daemon stays warm " +
                                    "(${daemonPorts.size} unit(s): ${daemonPorts.keys.joinToString()})",
                        )
                    }
                },
            ),
            McpTool(
                name = "koder_hot_compile",
                description = "Run one hot compile wave right now through the resident multi-unit daemon " +
                        "(synchronous). Green results are pushed into the running application automatically. Use " +
                        "after editing source files when you need immediate compile feedback; the daemon also " +
                        "compiles on every change it detects by itself. One wave recompiles every dirty unit of " +
                        "the project (dependents follow changed upstream outputs automatically).",
                inputSchema = """{"type":"object","properties":{"module":{"type":"string","description":"only compile this module (default: every hot module)"}},"required":[]}""",
                handler = { args ->
                    ensureSession()
                    val requested = args["module"] as? String
                    // All units are served by one multi-unit daemon: one forced wave recompiles
                    // every module (the daemon's own wave logic decides the minimal set).
                    val target = if (requested == null) {
                        daemonPorts.values.distinct().singleOrNull()
                            ?: return@McpTool McpToolResult("No hot compiler daemon is running", isError = true)
                    } else {
                        daemonPorts[requested]
                            ?: return@McpTool McpToolResult(
                                "No hot module '$requested' (hot modules: ${daemonPorts.keys.joinToString()})",
                                isError = true,
                            )
                    }
                    val result = HotDaemonClient.compile(target)
                    val parts = if (result != null) listOf(result) else emptyList()
                    if (parts.isEmpty()) {
                        McpToolResult("Hot compiler daemon not reachable", isError = true)
                    } else {
                        McpToolResult(parts.single())
                    }
                },
            ),
            McpTool(
                name = "koder_app_status",
                description = "Live state of the KoDeR application: loaded modules, functions, classes, live " +
                        "objects, running coroutines, uptime. Fails if the application is not running.",
                inputSchema = """{"type":"object","properties":{},"required":[]}""",
                handler = { _ ->
                    val url = appUrl()
                    get("$url/api/state")?.let { McpToolResult(it) }
                        ?: McpToolResult("Application is not running on $url (use koder_app_start)", isError = true)
                },
            ),
            McpTool(
                name = "koder_functions",
                description = "List all functions loaded in the KoDeR VM (id, key, suspend flag, slot count).",
                inputSchema = """{"type":"object","properties":{},"required":[]}""",
                handler = { _ ->
                    val url = appUrl()
                    get("$url/api/functions")?.let { McpToolResult(it) }
                        ?: McpToolResult("Application is not running", isError = true)
                },
            ),
            McpTool(
                name = "koder_function",
                description = "Show one function in the KoDeR VM: KIR source, bytecode disassembly and raw ops.",
                inputSchema = """{"type":"object","properties":{"key":{"type":"string","description":"function key, e.g. store.Cart.totalCents()"}},"required":["key"]}""",
                handler = { args ->
                    val url = appUrl()
                    val key = args["key"] as? String
                        ?: return@McpTool McpToolResult("missing 'key'", isError = true)
                    get("$url/api/function/${KoderHttpClient.encodeSegment(key)}")?.let { McpToolResult(it) }
                        ?: McpToolResult("No function '$key' (or application not running)", isError = true)
                },
            ),
            McpTool(
                name = "koder_classes",
                description = "List all classes loaded in the KoDeR VM with their fields and instance counts.",
                inputSchema = """{"type":"object","properties":{},"required":[]}""",
                handler = { _ ->
                    val url = appUrl()
                    get("$url/api/classes")?.let { McpToolResult(it) }
                        ?: McpToolResult("Application is not running", isError = true)
                },
            ),
            McpTool(
                name = "koder_class",
                description = "Show one class in the KoDeR VM: fields, member functions and live instances.",
                inputSchema = """{"type":"object","properties":{"key":{"type":"string","description":"class key, e.g. store.Cart"}},"required":["key"]}""",
                handler = { args ->
                    val url = appUrl()
                    val key = args["key"] as? String
                        ?: return@McpTool McpToolResult("missing 'key'", isError = true)
                    get("$url/api/class/${KoderHttpClient.encodeSegment(key)}")?.let { McpToolResult(it) }
                        ?: McpToolResult("No class '$key' (or application not running)", isError = true)
                },
            ),
            McpTool(
                name = "koder_objects",
                description = "Heap inspector: live instances of a class (or of all classes) with their field slots.",
                inputSchema = """{"type":"object","properties":{"class":{"type":"string","description":"optional class key filter"}},"required":[]}""",
                handler = { args ->
                    val url = appUrl()
                    val filter = (args["class"] as? String)?.let { "?class=${KoderHttpClient.encodeSegment(it)}" } ?: ""
                    get("$url/api/objects$filter")?.let { McpToolResult(it) }
                        ?: McpToolResult("Application is not running", isError = true)
                },
            ),
            McpTool(
                name = "koder_coroutines",
                description = "Inspect coroutines in the KoDeR VM: which are running or suspended, with their " +
                        "frame chains, current instruction pointers and locals.",
                inputSchema = """{"type":"object","properties":{},"required":[]}""",
                handler = { _ ->
                    val url = appUrl()
                    get("$url/api/coroutines")?.let { McpToolResult(it) }
                        ?: McpToolResult("Application is not running", isError = true)
                },
            ),
            McpTool(
                name = "koder_reload",
                description = "Push a KIR artifact into the running application (hot reload: function bodies are " +
                        "swapped, class shapes are reshaped and live instances migrated). By default pushes the " +
                        "artifact of the application module (or of the given 'module') as produced by its hot daemon.",
                inputSchema = """{"type":"object","properties":{
                    "module":{"type":"string","description":"which hot module's artifact to push (default: the app module)"},
                    "path":{"type":"string","description":"optional path to a .kir file (defaults to the module's artifact)"}
                },"required":[]}""",
                handler = { args ->
                    val url = appUrl()
                    val p = ensureSession()
                    val requested = args["module"] as? String
                    val module = if (requested == null) {
                        p.appModulePlan
                    } else {
                        p.modules.firstOrNull { it.moduleName == requested }
                            ?: return@McpTool McpToolResult(
                                "No hot module '$requested' (hot modules: ${p.modules.joinToString { it.moduleName }})",
                                isError = true,
                            )
                    }
                    val path = (args["path"] as? String) ?: module.kirArtifact.absolutePathString()
                    post("$url/api/reload", """{"path":"$path"}""")?.let { McpToolResult(it) }
                        ?: McpToolResult("Reload failed (application not running?)", isError = true)
                },
            ),
            McpTool(
                name = "koder_eval",
                description = "Evaluate a KIR expression in the running application, e.g. " +
                        "(call kind=static #12 (const string \"hi\")) — see KoDeR docs/KIR.md for the expression forms.",
                inputSchema = """{"type":"object","properties":{"code":{"type":"string","description":"a KIR s-expression"}},"required":["code"]}""",
                handler = { args ->
                    val url = appUrl()
                    val code = args["code"] as? String
                        ?: return@McpTool McpToolResult("missing 'code'", isError = true)
                    val body = Json.write(mapOf("code" to code))
                    post("$url/api/eval", body)?.let { McpToolResult(it) }
                        ?: McpToolResult("Eval failed (application not running?)", isError = true)
                },
            ),
            McpTool(
                name = "koder_patch",
                description = "Patch a function's bytecode in the RUNNING application without recompiling. " +
                        "Three forms, pass exactly one: (a) replace one instruction: 'ip' (byte offset, a multiple " +
                        "of 5) + 'ops' (five ints: opcode, a, b, c, d); (b) replace string constants: " +
                        "'replaceConst' {from, to}; (c) replace the whole body: 'kir' (a full (fun ...) form). " +
                        "Patches behave like a reload and survive subsequent hot reloads unless the patched " +
                        "function's source changes.",
                inputSchema = """{"type":"object","properties":{
                    "key":{"type":"string","description":"function key, e.g. store.Cart.totalCents()"},
                    "ip":{"type":"integer","description":"byte offset of the instruction to replace (ip % 5 == 0)"},
                    "ops":{"type":"array","items":{"type":"integer"},"description":"replacement instruction: exactly 5 ints"},
                    "replaceConst":{"type":"object","properties":{"from":{"type":"string"},"to":{"type":"string"}},"description":"substring-replace matching string constants"},
                    "kir":{"type":"string","description":"a full (fun ...) KIR form replacing the body"}
                },"required":["key"]}""",
                handler = { args ->
                    val url = appUrl()
                    val key = args["key"] as? String
                        ?: return@McpTool McpToolResult("missing 'key'", isError = true)
                    val body: Map<String, Any?> = when {
                        args.containsKey("ip") -> {
                            val ops = (args["ops"] as? List<*>)?.map { (it as Number).toInt() }
                                ?: return@McpTool McpToolResult("'ip' form requires 'ops' (5 ints)", isError = true)
                            mapOf("ip" to args["ip"], "ops" to ops)
                        }
                        args["replaceConst"] is Map<*, *> -> mapOf("replaceConst" to args["replaceConst"])
                        args["kir"] is String -> mapOf("kir" to args["kir"])
                        else -> return@McpTool McpToolResult(
                            "Pass exactly one of: ip+ops, replaceConst, kir",
                            isError = true,
                        )
                    }
                    post("$url/api/function/${KoderHttpClient.encodeSegment(key)}/patch", Json.write(body))
                        ?.let { McpToolResult(it) }
                        ?: McpToolResult("Patch failed (application not running?)", isError = true)
                },
            ),
            McpTool(
                name = "koder_daemon_status",
                description = "Status of the resident hot compiler daemons: per module, the last transaction " +
                        "(state, generation, duration), whether it is watching, and the current push target. " +
                        "The daemons stay warm across CLI invocations — these are the sessions that make edits " +
                        "compile in ~0.15 s. A multi-module project has one daemon per hot module.",
                inputSchema = """{"type":"object","properties":{},"required":[]}""",
                handler = { _ ->
                    val p = ensureSession()
                    val parts = p.modules.mapNotNull { module ->
                        val status = daemonPorts[module.moduleName]?.let { HotDaemonClient.status(it) }
                        if (status != null) {
                            "\"${module.moduleName}\":$status"
                        } else {
                            "\"${module.moduleName}\":{\"error\":\"daemon not reachable\"}"
                        }
                    }
                    McpToolResult(
                        "{${parts.joinToString(",")}}\ndaemon dirs: " +
                                p.modules.joinToString { it.daemonDir.absolutePathString() },
                    )
                },
            ),
        )

        System.err.println("KoDeR MCP server serving ${tools.size} tools for module '${targetModule.userReadableName}'")
        KoderMcpServer(
            serverName = "koder",
            serverVersion = "0.1",
            tools = tools,
            output = jsonOut,
        ).run()
        // leaving coroutineScope cancels the app job if it is still running; the daemon survives by design
    }

    private fun AmperModule.isKoderCandidate(): Boolean =
        type == ProductType.JVM_APP && Platform.JVM in leafPlatforms
}

private val logger = org.slf4j.LoggerFactory.getLogger("koder-mcp")
