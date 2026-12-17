/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.cli.kodee

import org.jetbrains.amper.cli.context.ProjectCliContext
import org.jetbrains.amper.cli.userReadableError
import org.jetbrains.amper.cli.withBackend
import org.jetbrains.amper.compilation.ResolvedCompilerPlugin
import org.jetbrains.amper.compilation.SCompilerPluginConfig
import org.jetbrains.amper.compilation.compilerPluginConfigs
import org.jetbrains.amper.frontend.AmperModule
import org.jetbrains.amper.frontend.LocalModuleDependency
import org.jetbrains.amper.frontend.Model
import org.jetbrains.amper.frontend.Platform
import org.jetbrains.amper.frontend.jvmSettings
import org.jetbrains.amper.jvm.getDefaultJdkInCommand
import org.jetbrains.amper.kodee.HotDaemonClient
import org.jetbrains.amper.kodee.HotDaemonManager
import org.jetbrains.amper.kodee.HotReloadEventWatcher
import org.jetbrains.amper.kodee.HotWaveState
import org.jetbrains.amper.kodee.KodeeHotRunPlan
import org.jetbrains.amper.kodee.KodeeModulePlan
import org.jetbrains.amper.kodee.KodeePluginOption
import org.jetbrains.amper.processes.ProcessInput
import org.jetbrains.amper.processes.output.ProcessOutputMode
import org.jetbrains.amper.tasks.AllRunSettings
import org.jetbrains.amper.tasks.CommonTaskType
import org.jetbrains.amper.tasks.DownloadCompilerPluginsTask
import org.jetbrains.amper.tasks.getTaskName
import org.jetbrains.amper.tasks.jvm.JvmRuntimeClasspathTask
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.time.Duration.Companion.minutes

/**
 * Runs a JVM application module under the KoDeE VM with resident hot compiler sessions:
 *
 *  1. resolve the runtime classpath and compiler plugins of EVERY hot module of the
 *     application (the target module plus its source dependencies that apply the
 *     `kodee` compiler plugin) through the normal task graph,
 *  2. ensure a hot compiler daemon per module — reusing live ones when possible, so
 *     each compiler session (library FIR sessions, classpath index, warm JIT) stays
 *     hot not just within one dev loop but across `kotlin run` invocations,
 *  3. retarget every daemon's green-artifact pushes at the fresh application process,
 *  4. fork the app on the KoDeE VM (`kodee.MainKt` + all KIR artifacts) and stay attached.
 *
 * The daemons survive the CLI process; `kotlin kodee-daemon` reports and stops them.
 * Every save in the watched sources is recompiled by the owning daemon (~0.1–0.3 s warm)
 * and pushed straight into the running application — no restart, no cold compile.
 */
internal object KodeeHotRun {

    const val KODEE_COMPILER_PLUGIN_ID = "kodee"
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
        require(Platform.JVM in module.leafPlatforms) { "KoDeE mode only supports JVM modules" }
        val plan = buildKodeePlan(cliContext, model, module, consolePort)
        val daemons = prepareHotSession(plan)

        logger.info(
            "Running '${module.userReadableName}' under KoDeE " +
                    "(${plan.modules.size} hot module(s): ${plan.modules.joinToString { it.moduleName }}; " +
                    "console + API on ${plan.appUrl})",
        )
        coroutineScope {
            // While the app runs, turn every daemon transaction into info-log events:
            // hot compile time, the reload the VM reports, and the total round trip.
            val watcher = launch {
                HotReloadEventWatcher.watch(daemons) { event -> logger.info(event) }
            }
            try {
                cliContext.processRunner.runProcess(
                    workingDir = workingDir,
                    command = appCommand(plan, userJvmArgs, programArgs),
                    outputMode = ProcessOutputMode.Inherit,
                    input = ProcessInput.Inherit,
                )
            } finally {
                watcher.cancel()
            }
        }
        // The app process is a child of the CLI and dies with it; the daemons stay hot.
    }

    /** Builds the full KoDeE run plan: one entry per hot module, in dependency order. */
    internal suspend fun buildKodeePlan(
        cliContext: ProjectCliContext,
        model: Model,
        module: AmperModule,
        consolePort: Int,
    ): KodeeHotRunPlan = withBackend(cliContext, model, runSettings = AllRunSettings()) { backend ->
        val hotModules = kodeeModulesIn(module)
        val results = backend.runTasks(
            hotModules.mapTo(java.util.LinkedHashSet()) { hotModule ->
                CommonTaskType.RuntimeClasspath.getTaskName(hotModule, Platform.JVM).id
            },
        )

        val runtimeClasspathByModule = results.values
            .filterIsInstance<JvmRuntimeClasspathTask.Result>()
            .filter { !it.isTest }
            .associateBy { it.module }

        // every compiler plugin the hot modules apply, as resolved by the task graph. The
        // daemon recompiles units with the module's FULL plugin set — not just the kodee
        // dumper — because other plugins change the IR first: with Compose enabled, the
        // compose transform must run before the kodee plugin dumps the module, or the
        // KIR artifact carries untransformed composables the runtime cannot invoke.
        val resolvedPlugins = results.values
            .filterIsInstance<DownloadCompilerPluginsTask.Result>()
            .flatMap { it.plugins }

        val hotCompiler = resolveHotCompiler(cliContext)
        val hotModuleNames = hotModules.mapTo(hashSetOf()) { it.userReadableName }

        val modulePlans = hotModules.map { hotModule ->
            val runtimeClasspath = runtimeClasspathByModule[hotModule]?.jvmRuntimeClasspath
                ?: userReadableError("No runtime classpath resolved for '${hotModule.userReadableName}'")
            val dependsOn = hotModule.fragments
                .filter { !it.isTest }
                .flatMap { fragment -> fragment.externalDependencies.filterIsInstance<LocalModuleDependency>() }
                .map { it.module.userReadableName }
                .filter { it in hotModuleNames }
                .distinct()
            modulePlan(hotModule, resolvedPlugins, runtimeClasspath, cliContext, dependsOn)
        }

        val appClasspath = modulePlans.last().compileClasspath
        KodeeHotRunPlan(
            appModuleName = module.userReadableName,
            modules = modulePlans,
            appClasspath = appClasspath,
            javaExecutable = getDefaultJdkInCommand(cliContext).javaExecutable,
            consolePort = consolePort,
            kotlinRepo = hotCompiler.repo,
            hotJar = hotCompiler.hotJar,
            kotlinCompilerJar = hotCompiler.kotlinCompilerJar,
            multiDaemonDir = cliContext.buildOutputRoot.path.resolve("kodee-hot/multi"),
        )
    }

    /**
     * The hot modules of the run in topological order (dependencies first): the target
     * module plus every transitive source dependency that applies the kodee compiler
     * plugin. Modules without the plugin are traversed THROUGH (their dependencies are
     * considered) but stay on the JVM side of the VM.
     */
    private fun kodeeModulesIn(target: AmperModule): List<AmperModule> {
        // the target module must itself produce KIR (it is the one being run)
        if (kodeePluginConfigOf(target) == null) {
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
            val isHot = m == target || (Platform.JVM in m.leafPlatforms && kodeePluginConfigOf(m) != null)
            if (isHot) order.add(m)
        }
        visit(target)
        return order
    }

    private fun moduleDoesNotApplyPluginMessage(module: AmperModule): String =
        "Module '${module.userReadableName}' does not apply the '$KODEE_COMPILER_PLUGIN_ID' compiler " +
                "plugin, so it produces no KIR artifact and cannot run under KoDeE.\n\n" +
                "Add it to the module's settings.kotlin.compilerPlugins (see the KoDeE project's " +
                "kir-app module template for an example)."

    private fun kodeePluginConfigOf(module: AmperModule): SCompilerPluginConfig? =
        module.fragments
            .filter { !it.isTest }
            .flatMap { it.compilerPluginConfigs() }
            .firstOrNull { it.id == KODEE_COMPILER_PLUGIN_ID }

    /** One module's piece of the plan: sources, classpath, plugin wiring, artifact, daemon dir. */
    private fun modulePlan(
        module: AmperModule,
        resolvedPlugins: List<ResolvedCompilerPlugin>,
        runtimeClasspath: List<Path>,
        cliContext: ProjectCliContext,
        dependsOn: List<String>,
    ): KodeeModulePlan {
        // The module's plugins in its config order — the same order the cold compile
        // passes them as -Xplugin (settings-driven plugins like Compose come first,
        // user-declared plugins after), so the kodee dumper sees post-transform IR.
        val configs = module.fragments
            .filter { !it.isTest }
            .flatMap { it.compilerPluginConfigs() }
        val config = configs.firstOrNull { it.id == KODEE_COMPILER_PLUGIN_ID }
            ?: userReadableError(moduleDoesNotApplyPluginMessage(module))
        // plugin options may be relative to the project root; the daemon always gets absolute paths
        val outputDirOption = config.options.firstOrNull { it.name == "output-dir" }?.value
            ?: userReadableError(
                "The '$KODEE_COMPILER_PLUGIN_ID' compiler plugin of '${module.userReadableName}' has no " +
                        "'output-dir' option, so there is no KIR artifact to run.",
            )
        val kirOutputDir = cliContext.projectRoot.path.resolve(outputDirOption).normalize()
        val sanitizedModuleName = module.userReadableName.replace(Regex("[^A-Za-z00-9_+-]"), "")

        // Every plugin jar rides the daemon's unit plugin classpath, exactly like in
        // the cold compile; a plugin with no resolved jar is a hard error (a silently
        // missing IR transform changes what the KIR artifact means).
        val pluginClasspath = configs.flatMap { moduleConfig ->
            val resolved = resolvedPlugins.firstOrNull { it.config.id == moduleConfig.id }
                ?: userReadableError(
                    "The compiler plugin '${moduleConfig.id}' of '${module.userReadableName}' was not " +
                            "resolved by the task graph.",
                )
            resolved.classpath
        }.distinct()

        // The daemon compiles the module's sources; the app runs them as KIR — neither
        // needs this module's own jar, and a stale own-jar on the compile classpath
        // could shadow fresh sources, so it is excluded from both.
        val moduleJarDir = "_${module.userReadableName}_jarJvm"
        val dependencyClasspath = runtimeClasspath.filter { !it.absolutePathString().contains(moduleJarDir) }
        val sourceRoots = module.fragments
            .filter { !it.isTest }
            .flatMap { it.sourceRoots }
            .distinct()

        return KodeeModulePlan(
            moduleName = module.userReadableName,
            sourceRoots = sourceRoots,
            compileClasspath = dependencyClasspath,
            pluginClasspath = pluginClasspath,
            pluginOptions = configs.flatMap { moduleConfig ->
                moduleConfig.options.map { KodeePluginOption(moduleConfig.id, it.name, it.value) }
            },
            kirArtifact = kirOutputDir.resolve("$sanitizedModuleName.kir"),
            daemonDir = cliContext.buildOutputRoot.path.resolve("kodee-hot/${module.userReadableName}"),
            dependsOnModules = dependsOn,
            // the daemon's units must compile at the module's JVM release: compose-style
            // libraries are full of inline functions, and inlining bytecode built with a
            // newer JVM target into a lower-target unit fails the compile
            jvmTarget = module.jvmSettings.let { it.release ?: it.jdk.version },
        )
    }

    /**
     * Ensures the multi-unit hot compiler daemon is alive, has finished a COMPLETE green
     * wave, and pushes to the application URL from the plan. Returns unit name ->
     * control port (every unit is served by the one daemon).
     *
     * The wave must be complete before the application starts: the app boots from the
     * KIR artifacts on disk, and those can be PARTIAL fragments — the task graph's
     * incremental plain compiles dump only the recompiled files into the artifact,
     * replacing a complete dump with a fragment missing declarations (the app then dies
     * on unresolved same-module externals). A wave in which EVERY unit compiled green
     * re-dumps each artifact in full, so only such a wave is safe to boot from.
     */
    internal suspend fun prepareHotSession(plan: KodeeHotRunPlan): Map<String, Int> {
        val daemon = HotDaemonManager.ensureDaemon(plan)
        val port = requireNotNull(daemon.controlPort) { "daemon started without a control surface" }
        if (daemon.reused) {
            logger.info(
                "Reusing the multi-unit hot compiler daemon (${plan.modules.size} unit(s): " +
                        "${plan.modules.joinToString { it.moduleName }}; session stays warm)",
            )
            // The task graph may have rewritten the KIR artifacts with plain compiles in
            // the meantime — and its INCREMENTAL compiles dump only the recompiled files,
            // leaving a partial artifact behind. One forced wave re-dumps every unit in
            // full, so the app boots from complete artifacts and all future pushes come
            // from one compiler state.
            val result = HotDaemonClient.compile(port)
                ?: userReadableError(
                    "Hot compiler daemon stopped responding; see ${plan.multiDaemonLogFile.absolutePathString()}",
                )
            if (HotDaemonManager.waveState(result) != HotWaveState.GREEN) {
                userReadableError("The hot compiler reported compile errors:\n" + daemonDiagnostics(plan))
            }
        } else {
            logger.info("Started the multi-unit hot compiler daemon (${plan.modules.size} compilation unit(s))")
            // The cold wave compiles the units one by one (topological order, the app
            // module last), and /hot/status serves each unit's result as it lands — so
            // waiting for the FIRST green unit would boot the app while its own module
            // is still compiling, from the stale partial artifact on disk. The wave
            // verdict only turns non-RUNNING once every unit has a result.
            val cold = HotDaemonManager.awaitFirstWave(port, timeout = 3.minutes)
                ?: userReadableError(
                    "Hot compiler daemon did not finish its cold wave; " +
                            "see ${plan.multiDaemonLogFile.absolutePathString()}",
                )
            if (HotDaemonManager.waveState(cold) != HotWaveState.GREEN) {
                userReadableError("The project does not compile:\n" + daemonDiagnostics(plan))
            }
        }

        if (!HotDaemonClient.setTarget(port, plan.appUrl)) {
            userReadableError("Could not point the hot daemon at the application (${plan.appUrl})")
        }
        return plan.modules.associate { module -> module.moduleName to port }
    }

    /** The command that forks the application under the KoDeE VM. */
    internal fun appCommand(plan: KodeeHotRunPlan, userJvmArgs: List<String>, programArgs: List<String>): List<String> {
        val classpathSeparator = if (System.getProperty("os.name").lowercase().contains("windows")) ";" else ":"
        return buildList {
            add(plan.javaExecutable.absolutePathString())
            addAll(userJvmArgs)
            add("-cp")
            add(plan.appClasspath.joinToString(classpathSeparator) { it.absolutePathString() })
            add("kodee.MainKt")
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
                "KoDeE hot mode needs the Kotlin compiler repository with the compiler/hot module " +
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

    private fun daemonDiagnostics(plan: KodeeHotRunPlan): String {
        val log = plan.multiDaemonLogFile
        return if (Files.exists(log)) {
            log.toFile().readLines().takeLast(60).joinToString("\n")
        } else {
            "<no daemon log at $log>"
        }
    }
}

private val logger = LoggerFactory.getLogger("kodee")
