/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.koder

import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.name

/**
 * Everything needed to run ONE MODULE in koder-native hot mode (linuxX64), computed by the CLI
 * from the project model. Like [KoderHotRunPlan], this stays model-free: paths and arguments
 * only, so the daemon management remains reusable.
 *
 * The flow this plan describes (docs: koder-native ARCHITECTURE.md §5/§8):
 *  1. the normal task graph builds every module's ABI klib (the compile also DUMPS each hot
 *     module's KIR via the koder plugin, and for compose modules compose-transforms it),
 *  2. ONE resident hotdump daemon per hot module re-dumps its KIR after every save (konanc
 *     in-process, `KODER_DUMP_ABORT` skips the backend),
 *  3. glue is generated from the union of the dumps (typed wrappers into the REAL libraries),
 *  4. the VM binary is linked once per glue shape: koder-native VM sources + static module
 *     sources + the glue + the real library klibs,
 *  5. the app runs as that binary with `--kir <chain> --watch` — saves go live without a restart.
 */
data class KoderNativeModulePlan(
    /** Toolchain module name; also the daemon's `-module-name` and the KIR dump base name. */
    val moduleName: String,
    /** Source roots the daemon watches and compiles (main fragments only). */
    val sourceRoots: List<Path>,
    /** The daemon's `-l` klib list — exactly what the module's own klib compile compiled against. */
    val klibs: List<Path>,
    /** Plugin jars the daemon passes as `-Xplugin=` (compose + stub first when composing, then koder). */
    val pluginClasspath: List<Path>,
    /** The KIR artifact the daemon writes and the VM loads: `build/kir/<moduleName>.kir`. */
    val kirArtifact: Path,
    /** Per-module daemon state directory (pid, fingerprint, log). */
    val daemonDir: Path,
) {
    val daemonLogFile: Path get() = daemonDir.resolve("daemon.log")
    val pidFile: Path get() = daemonDir.resolve("daemon.pid")
    val fingerprintFile: Path get() = daemonDir.resolve("launch.fingerprint")

    /**
     * The exact daemon arguments (everything except the paths that legitimately change between
     * invocations). Used as a fingerprint: a reused daemon must watch the same sources and
     * compile against the same klibs and plugins.
     */
    fun daemonFingerprint(hotdumpJar: Path, konanDist: Path): String = buildString {
        append(moduleName).append('\n')
        sourceRoots.forEach { append(it.absolutePathString()).append('\n') }
        klibs.forEach { append(it.absolutePathString()).append('\n') }
        pluginClasspath.forEach { append(it.absolutePathString()).append('\n') }
        append(kirArtifact.absolutePathString()).append('\n')
        append(hotdumpJar.absolutePathString()).append('\n')
        append(konanDist.absolutePathString()).append('\n')
    }
}

/** A module compiled NATIVE into the VM binary (never hot-reloaded): its sources + ABI klib. */
data class KoderNativeStaticModulePlan(
    val moduleName: String,
    /** Source roots compiled INTO the VM binary next to the koder-native VM sources. */
    val sourceRoots: List<Path>,
    /** The module's ABI klib — hot modules' compiles (and their daemons) resolve against it. */
    val klib: Path,
)

data class KoderNativeRunPlan(
    /** The application module being run (the last module of the [modules] chain). */
    val appModuleName: String,
    /** Every HOT module in topological order, dependencies first — the daemon + KIR chain order. */
    val modules: List<KoderNativeModulePlan>,
    /** Static modules in the hot modules' dependency closure (compiled into the VM binary). */
    val staticModules: List<KoderNativeStaticModulePlan>,
    /** External klibs the VM binary links against (compose, coroutines, koder-api — no user klibs). */
    val binaryKlibs: List<Path>,
    /** The compose runtime klib (friend-module of the glue) or null when no module composes. */
    val composeRuntimeKlib: Path?,
    /** The compose compiler plugin jar (the glue itself composes) or null when no module composes. */
    val composePluginJar: Path?,
    /** The compose plugin's ProgressManager stub jar — rides the plugin classpath whenever [composePluginJar] does. */
    val composeStubJar: Path?,
    /** The koder-native repository: VM sources, hotdump, koder-api publish script. */
    val koderNativeRepo: Path,
    /** The Kotlin/Native distribution every compilation of this flow uses (KOTLIN_NATIVE_DIST). */
    val konanDist: Path,
    /** The resident hotdump runner script inside [koderNativeRepo]. */
    val hotdump: Path,
    /** State directory: daemons/, bin/, glue/. */
    val stateDir: Path,
) {
    val appModulePlan: KoderNativeModulePlan get() = modules.first { it.moduleName == appModuleName }

    /** All KIR artifacts to load into the VM, in dependency order. */
    val kirArtifacts: List<Path> get() = modules.map { it.kirArtifact }

    val glueFile: Path get() = stateDir.resolve("glue/GeneratedGlue.kt")

    /** The VM binary — one per glue shape (rebuilt only when the glue or VM sources change). */
    val binaryPath: Path get() = stateDir.resolve("bin/koder-native.kexe")

    private val binaryFingerprintFile: Path get() = stateDir.resolve("bin/koder-native.fingerprint")

    /**
     * The VM binary's fingerprint: the glue text, the VM sources, the static module sources,
     * the linked klibs and the compile plugins. A reused binary must have been built from the
     * very same shape — glue content is what changes on ABI-breaking app edits.
     */
    fun binaryFingerprint(glueText: String, vmSources: List<Path>, staticSources: List<Path>): String = buildString {
        append(glueText.length).append(':').append(glueText.hashCode()).append('\n')
        vmSources.forEach { append(it.absolutePathString()).append('\n') }
        staticSources.forEach { append(it.absolutePathString()).append('\n') }
        binaryKlibs.forEach { append(it.absolutePathString()).append('\n') }
        composePluginJar?.let { append(it.absolutePathString()).append('\n') }
        composeStubJar?.let { append(it.absolutePathString()).append('\n') }
        composeRuntimeKlib?.let { append(it.absolutePathString()).append('\n') }
    }

    /** True when the on-disk binary matches [fingerprint] (and exists). */
    fun binaryIsCurrent(fingerprint: String): Boolean =
        java.nio.file.Files.exists(binaryPath) &&
                java.nio.file.Files.exists(binaryFingerprintFile) &&
                binaryFingerprintFile.toFile().readText() == fingerprint

    fun storeBinaryFingerprint(fingerprint: String) {
        binaryFingerprintFile.toFile().writeText(fingerprint)
    }

    /** The daemon command line for one module's resident hotdump (konanc in-process). */
    fun daemonCommand(module: KoderNativeModulePlan): List<String> = buildList {
        add(javaExecutable())
        add("-Xmx3g")
        add("-XX:TieredStopAtLevel=1")
        add("-ea")
        add("-Dfile.encoding=UTF-8")
        add("-cp")
        add("${konanDist.resolve("konan/lib/kotlin-native-compiler-embeddable.jar").absolutePathString()}" +
                ":${koderNativeRepo.resolve("tools/hotdump/hotdump.jar").absolutePathString()}")
        add("hotdump.MainKt")
        for (source in module.sourceRoots) {
            add("--source"); add(source.absolutePathString())
        }
        add("--out"); add(module.kirArtifact.absolutePathString())
        for (plugin in module.pluginClasspath) {
            add("--plugin"); add(plugin.absolutePathString())
        }
        add("--module"); add(module.moduleName)
        module.klibs.forEach { klib ->
            add("-l"); add(klib.absolutePathString())
        }
    }

    /** The koder-native VM sources compiled into every binary. */
    fun vmSources(): List<Path> =
        koderNativeRepo.resolve("src").toFile()
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.toPath() }
            .sortedBy { it.name }
            .toList()

    private fun javaExecutable(): String =
        ProcessHandle.current().info().command().orElse("java")
}
