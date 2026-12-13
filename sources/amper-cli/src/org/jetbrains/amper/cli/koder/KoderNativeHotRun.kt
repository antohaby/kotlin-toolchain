/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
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
import org.jetbrains.amper.frontend.isDescendantOf
import kotlin.io.path.Path
import org.jetbrains.amper.jvm.getDefaultJdkInCommand
import org.jetbrains.amper.koder.KoderGlueGenerator
import org.jetbrains.amper.koder.KoderNativeDaemonManager
import org.jetbrains.amper.koder.KoderNativeModulePlan
import org.jetbrains.amper.koder.KoderNativeRunPlan
import org.jetbrains.amper.koder.KoderNativeStaticModulePlan
import org.jetbrains.amper.processes.ProcessInput
import org.jetbrains.amper.processes.output.ProcessOutputMode
import org.jetbrains.amper.tasks.AllRunSettings
import org.jetbrains.amper.tasks.DownloadCompilerPluginsTask
import org.jetbrains.amper.tasks.getTaskName
import org.jetbrains.amper.tasks.native.NativeCompileKlibTask
import org.jetbrains.amper.tasks.native.NativeTaskType
import org.jetbrains.amper.util.BuildType
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.minutes

/**
 * Runs a native (linuxX64) application module under the koder-native VM with resident hot dump
 * daemons — the native counterpart of [KoderHotRun]:
 *
 *  1. resolve the flow's artifacts: the koder-native repository (VM sources, hotdump, the koder-api
 *     publish script), the local snapshot Kotlin/Native dist (KOTLIN_NATIVE_DIST — every native
 *     compilation of this flow runs on it, the task graph included), a fresh hotdump jar, and a
 *     published koder-api klib,
 *  2. build every module's ABI klib through the normal task graph — the hot modules' compiles also
 *     DUMP their KIR (and compose-transform it, when the module composes),
 *  3. ensure a resident hotdump daemon per hot module — one warm konanc process re-dumping the
 *     module's KIR after every save, reused across `kotlin run --koder` invocations,
 *  4. generate the glue from the union of the dumps and link the VM binary — cached by the glue
 *     shape, so only ABI-breaking app edits pay the link (~1-2 min); body edits reuse it,
 *  5. run the binary with `--kir <chain> --watch`: saves go live in ~0.15 s + ~0.2 s poll.
 *
 * The daemons survive the CLI process (`kotlin koder-daemon` reports and stops them). The
 * application process is a normal child of the CLI and dies with it.
 */
internal object KoderNativeHotRun {

    const val KODER_COMPILER_PLUGIN_ID = "koder"
    private const val COMPOSE_COMPILER_PLUGIN_ID = "androidx.compose.compiler.plugins.kotlin"
    private const val PROGRESS_STUB_PLUGIN_ID = "koder.compose.progressstub"
    private val COLD_WAVE_TIMEOUT = 5.minutes
    private const val VM_ENTRY = "koder.native.main"

    internal data class FlowArtifacts(
        val koderNativeRepo: Path,
        val konanDist: Path,
        val hotprojectJar: Path,
        val javaExecutable: Path,
    )

    suspend fun run(
        cliContext: ProjectCliContext,
        model: Model,
        module: AmperModule,
        platform: Platform,
        workingDir: Path,
    ) {
        require(platform.isLeaf && platform.isDescendantOf(Platform.NATIVE)) {
            "KoDeR native mode needs a leaf native platform"
        }
        val artifacts = resolveArtifacts(cliContext)
        val plan = buildPlan(cliContext, model, module, platform, artifacts)
        ensureDaemon(plan, artifacts)
        val glue = generateGlue(plan)
        ensureBinary(plan, glue, artifacts, cliContext)

        logger.info(
            "Running '${module.userReadableName}' under koder-native on ${platform.pretty} " +
                    "(${plan.modules.size} hot module(s): ${plan.modules.joinToString { it.moduleName }}; " +
                    "static: ${plan.staticModules.joinToString { it.moduleName }})",
        )
        cliContext.processRunner.runProcess(
            workingDir = workingDir,
            command = buildList {
                add(plan.binaryPath.absolutePathString())
                for (artifact in plan.kirArtifacts) {
                    add("--kir"); add(artifact.absolutePathString())
                }
                add("--watch")
            },
            outputMode = ProcessOutputMode.Inherit, // safe because the progress widget is hidden for run tasks
            input = ProcessInput.Inherit,
        )
        // the VM process is a child of the CLI and dies with it; the daemons stay hot
    }

    // ---------------------------------------------------------------- flow artifacts

    private suspend fun resolveArtifacts(cliContext: ProjectCliContext): FlowArtifacts {
        val projectRoot = cliContext.projectRoot.path
        val koderNativeRepo = System.getenv("KODER_NATIVE_REPO")?.let { kotlin.io.path.Path(it) }
            ?: projectRoot.parent.resolve("koder-native").let { if (Files.exists(it)) it else null }
            ?: userReadableError(
                "KoDeR native mode needs the koder-native repository (the VM sources, the hotdump " +
                        "daemon, the koder-api publish script). Set KODER_NATIVE_REPO to its path, or place " +
                        "it next to the project (found no '${projectRoot.parent.resolve("koder-native")}').",
            )
        val konanDist = System.getenv("KOTLIN_NATIVE_DIST")?.let { kotlin.io.path.Path(it) }
            ?: userReadableError(
                "KoDeR native mode needs KOTLIN_NATIVE_DIST pointing at the local snapshot Kotlin/Native " +
                        "distribution: every native compilation of the flow — the task graph's klib builds, the " +
                        "hotdump daemons and the VM binary — must run on the same compiler the koder plugin and " +
                        "the compose klibs were verified against (the ./kotlin wrapper of a koder-native project " +
                        "exports it).",
            )
        check(Files.exists(konanDist.resolve("bin/konanc"))) {
            "KOTLIN_NATIVE_DIST=$konanDist does not look like a Kotlin/Native dist (no bin/konanc inside)"
        }
        ensureHotprojectFresh(cliContext, koderNativeRepo, konanDist)
        ensureKoderApiPublished(cliContext, koderNativeRepo)
        return FlowArtifacts(
            koderNativeRepo = koderNativeRepo,
            konanDist = konanDist,
            hotprojectJar = koderNativeRepo.resolve("tools/hotproject/hotproject.jar"),
            javaExecutable = getDefaultJdkInCommand(cliContext).javaExecutable,
        )
    }

    private suspend fun ensureHotprojectFresh(cliContext: ProjectCliContext, koderNativeRepo: Path, konanDist: Path) {
        val jar = koderNativeRepo.resolve("tools/hotproject/hotproject.jar")
        val newestSource = koderNativeRepo.resolve("tools/hotproject/src").toFile()
            .walkTopDown().filter { it.isFile }.maxOfOrNull { it.lastModified() } ?: 0L
        if (Files.exists(jar) && jar.toFile().lastModified() >= newestSource) return
        logger.info("Building the hot compiler daemon in ${koderNativeRepo.absolutePathString()}")
        val result = cliContext.processRunner.runProcess(
            workingDir = koderNativeRepo,
            command = listOf(
                "sh",
                koderNativeRepo.resolve("tools/hotproject/build.sh").absolutePathString(),
            ),
            configureEnvironment = { put("KONAN_HOME", konanDist.absolutePathString()) },
            outputMode = ProcessOutputMode.Inherit,
        )
        if (result.exitCode.value != 0 || !Files.exists(jar)) {
            userReadableError("Could not build the hot compiler daemon (exit ${result.exitCode.value}) — see the output above.")
        }
    }

    /** The app modules compile against koder:koder-api (the runtime reload API klib). */
    private suspend fun ensureKoderApiPublished(cliContext: ProjectCliContext, koderNativeRepo: Path) {
        val apiSource = koderNativeRepo.resolve("src/koder/runtime/HotReloadApi.kt")
        val m2 = kotlin.io.path.Path(System.getProperty("user.home"))
            .resolve(".m2/repository/koder/koder-api/1.0.0-SNAPSHOT")
        val published = m2.toFile().walkTopDown().filter { it.isFile && it.extension == "klib" }
            .maxOfOrNull { it.lastModified() } ?: 0L
        if (published >= apiSource.toFile().lastModified()) return
        logger.info("Publishing koder:koder-api to mavenLocal (source changed)")
        val result = cliContext.processRunner.runProcess(
            workingDir = koderNativeRepo,
            command = listOf(
                "sh",
                koderNativeRepo.resolve("tools/koder-api/publish.sh").absolutePathString(),
            ),
            configureEnvironment = { put("KONAN_HOME", System.getenv("KOTLIN_NATIVE_DIST") ?: "") },
            outputMode = ProcessOutputMode.Inherit,
        )
        if (result.exitCode.value != 0) userReadableError("Could not publish koder:koder-api — see the output above.")
    }

    // ---------------------------------------------------------------- plan

    internal suspend fun buildPlan(
        cliContext: ProjectCliContext,
        model: Model,
        module: AmperModule,
        platform: Platform,
        artifacts: FlowArtifacts,
    ): KoderNativeRunPlan = withBackend(cliContext, model, runSettings = AllRunSettings()) { backend ->
        val closure = moduleClosure(module, platform)
        val hot = closure.filter { pair -> pair.second }.map { pair -> pair.first }
        val static = closure.filter { pair -> !pair.second }.map { pair -> pair.first }

        val results = backend.runTasks(
            (hot + static).mapTo(java.util.LinkedHashSet()) { m ->
                NativeTaskType.CompileKLib.getTaskName(m, platform, isTest = false, BuildType.Debug).id
            },
        )

        val klibByModule = results.values
            .filterIsInstance<NativeCompileKlibTask.Result>()
            .filter { result -> result.platform == platform && !result.fragment.isTest }
            .associateBy { result -> result.fragment.module }

        val pluginsById = results.values
            .filterIsInstance<DownloadCompilerPluginsTask.Result>()
            .flatMap { result -> result.plugins }
            .associateBy { plugin -> plugin.config.id }

        val koderPluginJar = pluginsById[KODER_COMPILER_PLUGIN_ID]?.classpath?.firstOrNull()
            ?: userReadableError(
                "The modules of this run apply the '$KODER_COMPILER_PLUGIN_ID' compiler plugin, but its jar " +
                        "was not resolved by the task graph.",
            )
        val composePluginJar = pluginsById[COMPOSE_COMPILER_PLUGIN_ID]?.classpath?.firstOrNull()
        val progressStubJar = pluginsById[PROGRESS_STUB_PLUGIN_ID]?.classpath?.firstOrNull()

        fun sourceRoots(m: AmperModule): List<Path> = m.fragments
            .filter { fragment -> !fragment.isTest }
            .flatMap { fragment -> fragment.sourceRoots }
            .distinct()
            // platform-fragment dirs that don't exist on disk carry no sources
            .filter { root -> Files.exists(root) }

        fun isCompose(m: AmperModule): Boolean = m.fragments
            .filter { fragment -> !fragment.isTest }
            .flatMap { fragment -> fragment.compilerPluginConfigs() }
            .any { config -> config.id == COMPOSE_COMPILER_PLUGIN_ID }

        val anyComposes = hot.any { m -> isCompose(m) }
        val stateDir = cliContext.buildOutputRoot.path.resolve("koder-native")
        val hotModuleKlibs = hot.mapNotNull { m -> klibByModule[m]?.compiledKlib }.toSet()

        val modulePlans = hot.map { m ->
            val result = klibByModule[m]
                ?: userReadableError("No native compilation result for '${m.userReadableName}'")
            val config = koderPluginConfigOf(m)
                ?: userReadableError(moduleDoesNotApplyPluginMessage(m))
            val outputDirOption = config.options.firstOrNull { option -> option.name == "output-dir" }?.value
                ?: userReadableError(
                    "The '$KODER_COMPILER_PLUGIN_ID' compiler plugin of '${m.userReadableName}' has no " +
                            "'output-dir' option, so there is no KIR artifact to run.",
                )
            val kirDir = cliContext.projectRoot.path.resolve(outputDirOption).normalize()
            val sanitizedModuleName = m.userReadableName.replace(Regex("[^A-Za-z0-9_+-]"), "")
            KoderNativeModulePlan(
                moduleName = m.userReadableName,
                sourceRoots = sourceRoots(m),
                klibs = result.dependencyKlibs.filter { klib -> klib !in hotModuleKlibs },
                pluginClasspath = buildList {
                    if (isCompose(m)) {
                        val compose = composePluginJar
                            ?: userReadableError(
                                "Module '${m.userReadableName}' composes but the compose compiler plugin jar " +
                                        "was not resolved (is it declared in settings.kotlin.compilerPlugins?).",
                            )
                        add(compose)
                        val stub = progressStubJar
                            ?: userReadableError(
                                "Module '${m.userReadableName}' composes but the compose ProgressManager stub " +
                                        "jar was not resolved (konanc's classpath only carries RELOCATED intellij " +
                                        "classes; the stub must ride the plugin classpath).",
                            )
                        add(stub)
                    }
                    add(koderPluginJar)
                },
                kirArtifact = kirDir.resolve("$sanitizedModuleName.kir"),
                klib = result.compiledKlib
                    ?: userReadableError("No klib compiled for '${m.userReadableName}'"),
                dependsOnModules = hot.mapNotNull { hotModule ->
                    // a direct hot dependency: a hot module's klib this unit compiled against
                    val klib = klibByModule[hotModule]?.compiledKlib
                    if (klib != null && klib in result.dependencyKlibs) hotModule.userReadableName else null
                }.distinct(),
            )
        }

        val staticPlans = static.map { m ->
            val result = klibByModule[m]
                ?: userReadableError("No native compilation result for '${m.userReadableName}'")
            KoderNativeStaticModulePlan(
                moduleName = m.userReadableName,
                sourceRoots = sourceRoots(m),
                klib = result.compiledKlib ?: userReadableError("No klib compiled for '${m.userReadableName}'"),
            )
        }

        val appResult = klibByModule[module]
            ?: userReadableError("No native compilation result for '${module.userReadableName}'")
        // the binary compiles every STATIC module's sources into itself alongside the VM and
        // the glue, so no module klib of the closure (hot or static) may be linked too
        val closureModuleKlibs = closure.mapNotNull { pair -> klibByModule[pair.first]?.compiledKlib }.toSet()
        val binaryKlibs = appResult.dependencyKlibs.filter { klib -> klib !in closureModuleKlibs }
        val composeRuntimeKlib = binaryKlibs.firstOrNull { klib -> klib.name.startsWith("runtime-linuxx64") }

        KoderNativeRunPlan(
            appModuleName = module.userReadableName,
            modules = modulePlans,
            staticModules = staticPlans,
            binaryKlibs = binaryKlibs,
            composeRuntimeKlib = composeRuntimeKlib,
            composePluginJar = if (anyComposes) composePluginJar else null,
            composeStubJar = if (anyComposes) progressStubJar else null,
            koderNativeRepo = artifacts.koderNativeRepo,
            konanDist = artifacts.konanDist,
            targetName = konanTargetName(platform),
            stateDir = stateDir,
        )
    }

    /**
     * Every module of the run in topological order (dependencies first), paired with isHot:
     * the target plus every transitive source dependency on [platform] that applies the koder
     * compiler plugin. Modules on the platform WITHOUT the plugin are the STATIC side — their
     * sources compile into the VM binary (like a library), never hot-reloaded. Modules not on
     * [platform] are traversed through but not part of the native run.
     */
    private fun moduleClosure(target: AmperModule, platform: Platform): List<Pair<AmperModule, Boolean>> {
        if (koderPluginConfigOf(target) == null) userReadableError(moduleDoesNotApplyPluginMessage(target))
        val visited = mutableSetOf<AmperModule>()
        val order = ArrayList<Pair<AmperModule, Boolean>>()
        fun visit(m: AmperModule) {
            if (!visited.add(m)) return
            for (fragment in m.fragments.filter { fragment -> !fragment.isTest }) {
                for (dep in fragment.externalDependencies.filterIsInstance<LocalModuleDependency>()) {
                    visit(dep.module)
                }
            }
            if (platform !in m.leafPlatforms) return // traversed through, but not part of this native run
            val isHot = m == target || koderPluginConfigOf(m) != null
            order.add(m to isHot)
        }
        visit(target)
        return order
    }

    private fun konanTargetName(platform: Platform): String = when (platform) {
        Platform.LINUX_X64 -> "linux_x64"
        else -> userReadableError("KoDeR native mode supports linuxX64 for now, but the target is '${platform.pretty}'")
    }

    private fun moduleDoesNotApplyPluginMessage(module: AmperModule): String =
        "Module '${module.userReadableName}' does not apply the '$KODER_COMPILER_PLUGIN_ID' compiler " +
                "plugin, so it produces no KIR artifact and cannot run under KoDeR.\n\n" +
                "Add it to the module's settings.kotlin.compilerPlugins (see the KoDeR project's " +
                "module templates for an example)."

    private fun koderPluginConfigOf(module: AmperModule): SCompilerPluginConfig? = module.fragments
        .filter { fragment -> !fragment.isTest }
        .flatMap { fragment -> fragment.compilerPluginConfigs() }
        .firstOrNull { config -> config.id == KODER_COMPILER_PLUGIN_ID }

    // ---------------------------------------------------------------- session

    private fun ensureDaemon(plan: KoderNativeRunPlan, artifacts: FlowArtifacts) {
        val handle = KoderNativeDaemonManager.ensureDaemon(plan, artifacts.hotprojectJar)
        if (handle.reused) {
            logger.info(
                "Reusing the hot compiler daemon (${plan.modules.size} unit(s): " +
                        "${plan.modules.joinToString { it.moduleName }}; sessions stay warm)",
            )
            return
        }
        logger.info("Started the hot compiler daemon (${plan.modules.size} unit(s): ${plan.modules.joinToString { it.moduleName }})")
        val cold = KoderNativeDaemonManager.awaitFirstWave(plan, timeout = COLD_WAVE_TIMEOUT)
            ?: userReadableError(
                "The hot compiler daemon did not finish its cold wave in ${COLD_WAVE_TIMEOUT.inWholeMinutes} " +
                        "minutes; see ${plan.daemonLogFile.absolutePathString()}",
            )
        if (""""state":"RED"""" in cold) {
            userReadableError("The project does not compile:\n" + renderUnitErrors(cold))
        }
    }

    /** Human-readable RED-unit diagnostics out of the daemon's status document. */
    private fun renderUnitErrors(status: String): String =
        Regex(""""name":"([^"]*)","state":"RED","ms":\d+,"errors":"((?:[^"\\]|\\.)*)"""")
            .findAll(status)
            .joinToString("\n") { match ->
                val name = match.groupValues[1]
                val errors = match.groupValues[2]
                    .replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\")
                "$name: $errors"
            }
            .ifEmpty { "see the daemon log for details" }

    private fun binaryKlibsOf(plan: KoderNativeRunPlan, cliContext: ProjectCliContext): List<String> =
        plan.binaryKlibs.map { it.name }

    private fun generateGlue(plan: KoderNativeRunPlan): KoderGlueGenerator.Result {
        val userModules = plan.modules.map { module -> module.moduleName }.toSet()
        val result = KoderGlueGenerator.generate(plan.kirArtifacts, userModules)
        plan.glueFile.createParentDirectories()
        plan.glueFile.writeText(result.glue)
        logger.info(
            "Glue: ${result.wrapperCount} wrapper(s), ${result.skipped.size} skipped " +
                    "-> ${plan.glueFile.fileName}",
        )
        result.skipped.forEach { pair -> logger.debug("kgen: skipped {} — {}", pair.first, pair.second) }
        return result
    }

    private suspend fun ensureBinary(
        plan: KoderNativeRunPlan,
        glue: KoderGlueGenerator.Result,
        artifacts: FlowArtifacts,
        cliContext: ProjectCliContext,
    ) {
        val vmSources = plan.vmSources()
        val staticSources = plan.staticModules
            .flatMap { module -> module.sourceRoots }
            .flatMap { root -> root.toFile().walkTopDown().filter { it.isFile && it.extension == "kt" }.map { it.toPath() } }
            .sortedBy { path -> path.name }
        val fingerprint = plan.binaryFingerprint(glue.glue, vmSources, staticSources)
        if (plan.binaryIsCurrent(fingerprint)) {
            logger.info("VM binary is up to date (${plan.binaryPath.fileName})")
            return
        }
        Files.createDirectories(plan.binaryPath.toAbsolutePath().parent)
        // delete the old binary first: a failed link must not leave a stale kexe masquerading
        // as a fresh one (the koder-native samples learned this twice)
        Files.deleteIfExists(plan.binaryPath)
        logger.info("Linking the koder-native VM binary (glue shape changed)...")

        logger.info("Binary klibs: {}", binaryKlibsOf(plan, cliContext))
        val args = buildList {
            add("konanc")
            vmSources.forEach { path -> add(path.absolutePathString()) }
            staticSources.forEach { path -> add(path.absolutePathString()) }
            add(plan.glueFile.absolutePathString())
            plan.binaryKlibs.forEach { klib -> add("-l"); add(klib.absolutePathString()) }
            plan.composePluginJar?.let { jar -> add("-Xplugin=${jar.absolutePathString()}") }
            plan.composeStubJar?.let { jar -> add("-Xplugin=${jar.absolutePathString()}") }
            plan.composeRuntimeKlib?.let { klib -> add("-friend-modules=${klib.absolutePathString()}") }
            add("-e"); add(VM_ENTRY)
            add("-opt")
            add("-o"); add(plan.binaryPath.absolutePathString())
        }
        val result = cliContext.processRunner.runProcess(
            workingDir = cliContext.projectRoot.path,
            command = buildList {
                add(artifacts.javaExecutable.absolutePathString())
                add("-Xmx3G")
                add("-ea")
                add("-XX:TieredStopAtLevel=1")
                add("-Dfile.encoding=UTF-8")
                add("-Dkonan.home=${plan.konanDist.absolutePathString()}")
                add("--enable-native-access=ALL-UNNAMED")
                add("-cp")
                add(plan.konanDist.resolve("konan/lib/kotlin-native-compiler-embeddable.jar").absolutePathString())
                add("org.jetbrains.kotlin.cli.utilities.MainKt")
                addAll(args)
            },
            outputMode = ProcessOutputMode.Inherit,
        )
        if (result.exitCode.value != 0 || !Files.exists(plan.binaryPath)) {
            userReadableError(
                "Could not link the koder-native VM binary (exit ${result.exitCode.value}); see the output above.",
            )
        }
        plan.storeBinaryFingerprint(fingerprint)
    }
}

private val logger = LoggerFactory.getLogger("koder")
