/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.cli.koder

import org.jetbrains.amper.cli.context.ProjectCliContext
import org.jetbrains.amper.cli.userReadableError
import org.jetbrains.amper.cli.withBackend
import org.jetbrains.amper.compilation.SCompilerPluginConfig
import org.jetbrains.amper.compilation.compilerPluginConfigs
import org.jetbrains.amper.frontend.AmperModule
import org.jetbrains.amper.frontend.LocalModuleDependency
import org.jetbrains.amper.frontend.Model
import org.jetbrains.amper.frontend.Platform
import org.jetbrains.amper.jvm.getDefaultJdkInCommand
import org.jetbrains.amper.koder.HotDaemonClient
import org.jetbrains.amper.koder.HotDaemonManager
import org.jetbrains.amper.koder.KoderHotRunPlan
import org.jetbrains.amper.koder.KoderModulePlan
import org.jetbrains.amper.processes.ProcessInput
import org.jetbrains.amper.processes.output.ProcessOutputMode
import org.jetbrains.amper.tasks.AllRunSettings
import org.jetbrains.amper.tasks.CommonTaskType
import org.jetbrains.amper.tasks.DownloadCompilerPluginsTask
import org.jetbrains.amper.tasks.getTaskName
import org.jetbrains.amper.tasks.jvm.JvmRuntimeClasspathTask
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.time.Duration.Companion.minutes

/**
 * Runs a JVM application module under the KoDeR VM with resident hot compiler sessions:
 *
 *  1. resolve the runtime classpath and compiler plugins of EVERY hot module of the
 *     application (the target module plus its source dependencies that apply the
 *     `koder` compiler plugin) through the normal task graph,
 *  2. ensure a hot compiler daemon per module — reusing live ones when possible, so
 *     each compiler session (library FIR sessions, classpath index, warm JIT) stays
 *     hot not just within one dev loop but across `kotlin run` invocations,
 *  3. retarget every daemon's green-artifact pushes at the fresh application process,
 *  4. fork the app on the KoDeR VM (`koder.MainKt` + all KIR artifacts) and stay attached.
 *
 * The daemons survive the CLI process; `kotlin koder-daemon` reports and stops them.
 * Every save in the watched sources is recompiled by the owning daemon (~0.1–0.3 s warm)
 * and pushed straight into the running application — no restart, no cold compile.
 */
internal object KoderHotRun {

    const val KODER_COMPILER_PLUGIN_ID = "koder"
    const val DEFAULT_CONSOLE_PORT = 8090

    suspend fun run(
        cliContext: ProjectCliContext,
        model: Model,
        module: AmperModule,
        consolePort: Int,
        userJvmArgs: List<String>,
        workingDir: Path,
        programArgs: List<String>,
    ) {
        require(Platform.JVM in module.leafPlatforms) { "KoDeR mode only supports JVM modules" }
        val plan = buildKoderPlan(cliContext, model, module, consolePort)
        prepareHotSession(plan)

        logger.info(
            "Running '${module.userReadableName}' under KoDeR " +
                    "(${plan.modules.size} hot module(s): ${plan.modules.joinToString { it.moduleName }}; " +
                    "console + API on ${plan.appUrl})",
        )
        cliContext.processRunner.runProcess(
            workingDir = workingDir,
            command = appCommand(plan, userJvmArgs, programArgs),
            outputMode = ProcessOutputMode.Inherit,
            input = ProcessInput.Inherit,
        )
        // The app process is a child of the CLI and dies with it; the daemons stay hot.
    }

    /** Builds the full KoDeR run plan: one entry per hot module, in dependency order. */
    internal suspend fun buildKoderPlan(
        cliContext: ProjectCliContext,
        model: Model,
        module: AmperModule,
        consolePort: Int,
    ): KoderHotRunPlan = withBackend(cliContext, model, runSettings = AllRunSettings()) { backend ->
        val hotModules = koderModulesIn(module)
        val results = backend.runTasks(
            hotModules.mapTo(java.util.LinkedHashSet()) { hotModule ->
                CommonTaskType.RuntimeClasspath.getTaskName(hotModule, Platform.JVM).id
            },
        )

        val runtimeClasspathByModule = results.values
            .filterIsInstance<JvmRuntimeClasspathTask.Result>()
            .filter { !it.isTest }
            .associateBy { it.module }

        // the plugin jar is the same for every module that applies the plugin
        val koderPluginJar = results.values
            .filterIsInstance<DownloadCompilerPluginsTask.Result>()
            .flatMap { it.plugins }
            .firstOrNull { it.config.id == KODER_COMPILER_PLUGIN_ID }
            ?.classpath
            ?: userReadableError(
                "The modules of this run apply the '$KODER_COMPILER_PLUGIN_ID' compiler plugin, but its jar " +
                        "was not resolved by the task graph.",
            )

        val hotCompiler = resolveHotCompiler(cliContext)

        val modulePlans = hotModules.map { hotModule ->
            val config = koderPluginConfigOf(hotModule)
            val runtimeClasspath = runtimeClasspathByModule[hotModule]?.jvmRuntimeClasspath
                ?: userReadableError("No runtime classpath resolved for '${hotModule.userReadableName}'")
            modulePlan(hotModule, config, koderPluginJar, runtimeClasspath, cliContext)
        }

        val appClasspath = modulePlans.last().compileClasspath
        KoderHotRunPlan(
            appModuleName = module.userReadableName,
            modules = modulePlans,
            appClasspath = appClasspath,
            javaExecutable = getDefaultJdkInCommand(cliContext).javaExecutable,
            consolePort = consolePort,
            kotlinRepo = hotCompiler.repo,
            hotJar = hotCompiler.hotJar,
            kotlinCompilerJar = hotCompiler.kotlinCompilerJar,
        )
    }

    /**
     * The hot modules of the run in topological order (dependencies first): the target
     * module plus every transitive source dependency that applies the koder compiler
     * plugin. Modules without the plugin are traversed THROUGH (their dependencies are
     * considered) but stay on the JVM side of the VM.
     */
    private fun koderModulesIn(target: AmperModule): List<AmperModule> {
        // the target module must itself produce KIR (it is the one being run)
        if (koderPluginConfigOf(target) == null) {
            userReadableError(moduleDoesNotApplyPluginMessage(target))
        }
        val visited = mutableSetOf<AmperModule>()
        val order = ArrayList<AmperModule>()
        fun visit(m: AmperModule) {
            if (!visited.add(m)) return
            for (fragment in m.fragments.filter { !it.isTest }) {
                for (dep in fragment.externalDependencies.filterIsInstance<LocalModuleDependency>()) {
                    visit(dep.module)
                }
            }
            val isHot = m == target || (Platform.JVM in m.leafPlatforms && koderPluginConfigOf(m) != null)
            if (isHot) order.add(m)
        }
        visit(target)
        return order
    }

    private fun moduleDoesNotApplyPluginMessage(module: AmperModule): String =
        "Module '${module.userReadableName}' does not apply the '$KODER_COMPILER_PLUGIN_ID' compiler " +
                "plugin, so it produces no KIR artifact and cannot run under KoDeR.\n\n" +
                "Add it to the module's settings.kotlin.compilerPlugins (see the KoDeR project's " +
                "kir-app module template for an example)."

    private fun koderPluginConfigOf(module: AmperModule): SCompilerPluginConfig? =
        module.fragments
            .filter { !it.isTest }
            .flatMap { it.compilerPluginConfigs() }
            .firstOrNull { it.id == KODER_COMPILER_PLUGIN_ID }

    /** One module's piece of the plan: sources, classpath, plugin wiring, artifact, daemon dir. */
    private fun modulePlan(
        module: AmperModule,
        config: SCompilerPluginConfig?,
        pluginClasspath: List<Path>,
        runtimeClasspath: List<Path>,
        cliContext: ProjectCliContext,
    ): KoderModulePlan {
        if (config == null) userReadableError(moduleDoesNotApplyPluginMessage(module))
        // plugin options may be relative to the project root; the daemon always gets absolute paths
        val outputDirOption = config.options.firstOrNull { it.name == "output-dir" }?.value
            ?: userReadableError(
                "The '$KODER_COMPILER_PLUGIN_ID' compiler plugin of '${module.userReadableName}' has no " +
                        "'output-dir' option, so there is no KIR artifact to run.",
            )
        val kirOutputDir = cliContext.projectRoot.path.resolve(outputDirOption).normalize()
        val sanitizedModuleName = module.userReadableName.replace(Regex("[^A-Za-z00-9_+-]"), "")

        // The daemon compiles the module's sources; the app runs them as KIR — neither
        // needs this module's own jar, and a stale own-jar on the compile classpath
        // could shadow fresh sources, so it is excluded from both.
        val moduleJarDir = "_${module.userReadableName}_jarJvm"
        val dependencyClasspath = runtimeClasspath.filter { !it.absolutePathString().contains(moduleJarDir) }
        val sourceRoots = module.fragments
            .filter { !it.isTest }
            .flatMap { it.sourceRoots }
            .distinct()

        return KoderModulePlan(
            moduleName = module.userReadableName,
            sourceRoots = sourceRoots,
            compileClasspath = dependencyClasspath,
            pluginClasspath = pluginClasspath,
            pluginOptions = config.options.associate { option -> option.name to option.value },
            kirArtifact = kirOutputDir.resolve("$sanitizedModuleName.kir"),
            daemonDir = cliContext.buildOutputRoot.path.resolve("koder-hot/${module.userReadableName}"),
        )
    }

    /**
     * Ensures every hot module's daemon is alive, has a fresh green KIR artifact, and
     * pushes to the application URL from the plan. Returns module name -> control port.
     */
    internal suspend fun prepareHotSession(plan: KoderHotRunPlan): Map<String, Int> {
        val ports = LinkedHashMap<String, Int>()
        for (module in plan.modules) {
            val daemon = HotDaemonManager.ensureDaemon(plan, module)
            val port = requireNotNull(daemon.controlPort) { "daemon started without a control surface" }
            if (daemon.reused) {
                logger.info("Reusing the hot compiler daemon for '${module.moduleName}' (session stays warm)")
                // The task graph may have rewritten the KIR artifact with a cold compile in the
                // meantime; one warm daemon transaction (~0.1–0.3 s) puts the daemon's own
                // artifact back, so the app and all future pushes come from one compiler state.
                val result = HotDaemonClient.compile(port)
                    ?: userReadableError(
                        "Hot compiler daemon for '${module.moduleName}' stopped responding; " +
                                "see ${module.daemonLogFile.absolutePathString()}",
                    )
                if (""""state":"GREEN"""" !in result) {
                    userReadableError(
                        "The hot compiler reported compile errors in '${module.moduleName}':\n" +
                                daemonDiagnostics(module),
                    )
                }
            } else {
                logger.info("Started a hot compiler daemon for '${module.moduleName}'")
                val cold = HotDaemonManager.awaitFirstTransaction(port, timeout = 3.minutes)
                    ?: userReadableError(
                        "Hot compiler daemon for '${module.moduleName}' did not finish its cold compile; " +
                                "see ${module.daemonLogFile.absolutePathString()}",
                    )
                if (""""state":"GREEN"""" !in cold) {
                    userReadableError("Module '${module.moduleName}' does not compile:\n" + daemonDiagnostics(module))
                }
            }

            if (!HotDaemonClient.setTarget(port, plan.appUrl)) {
                userReadableError("Could not point the hot daemon at the application (${plan.appUrl})")
            }
            ports[module.moduleName] = port
        }
        return ports
    }

    /** The command that forks the application under the KoDeR VM. */
    internal fun appCommand(plan: KoderHotRunPlan, userJvmArgs: List<String>, programArgs: List<String>): List<String> {
        val classpathSeparator = if (System.getProperty("os.name").lowercase().contains("windows")) ";" else ":"
        return buildList {
            add(plan.javaExecutable.absolutePathString())
            addAll(userJvmArgs)
            add("-cp")
            add(plan.appClasspath.joinToString(classpathSeparator) { it.absolutePathString() })
            add("koder.MainKt")
            for (artifact in plan.kirArtifacts) {
                add("--kir")
                add(artifact.absolutePathString())
            }
            add("--port")
            add(plan.consolePort.toString())
            add("--keep")
            addAll(programArgs)
        }
    }

    private data class HotCompilerArtifacts(val repo: Path, val hotJar: Path, val kotlinCompilerJar: Path)

    /** Locates the hot compiler daemon jar and its matching kotlin-compiler dist. */
    private fun resolveHotCompiler(cliContext: ProjectCliContext): HotCompilerArtifacts {
        val projectRoot = cliContext.projectRoot.path
        val repo = System.getenv("KOTLIN_REPO")?.let { Path(it) }
            ?: projectRoot.parent.resolve("kotlin").let { if (Files.exists(it)) it else null }
            ?: userReadableError(
                "KoDeR hot mode needs the Kotlin compiler repository with the compiler/hot module " +
                        "(a resident hot compiler session). Set KOTLIN_REPO to its path, or place it " +
                        "next to the project (found no '${projectRoot.parent.resolve("kotlin")}'.",
            )
        val libsDir = repo.resolve("compiler/hot/build/libs")
        val hotJar = if (Files.isDirectory(libsDir)) {
            libsDir.listDirectoryEntries("hot-*.jar")
                .filter { !it.name.endsWith("-sources.jar") }
                .maxByOrNull { Files.getLastModifiedTime(it).toMillis() }
        } else {
            null
        } ?: userReadableError(
            "No hot compiler jar in $libsDir.\nBuild it first: (cd ${repo.absolutePathString()} && ./gradlew :compiler:hot:assemble)",
        )
        val compilerJar = repo.resolve("dist/kotlinc/lib/kotlin-compiler.jar")
        if (!Files.exists(compilerJar)) {
            userReadableError(
                "No kotlin-compiler.jar at ${compilerJar.absolutePathString()}.\n" +
                        "Build the dist in ${repo.absolutePathString()} first.",
            )
        }
        return HotCompilerArtifacts(repo, hotJar, compilerJar)
    }

    private fun daemonDiagnostics(module: KoderModulePlan): String {
        val log = module.daemonLogFile
        return if (Files.exists(log)) {
            log.toFile().readLines().takeLast(40).joinToString("\n")
        } else {
            "<no daemon log at $log>"
        }
    }
}

private val logger = LoggerFactory.getLogger("koder")
