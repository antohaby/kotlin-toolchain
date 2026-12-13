/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.koder

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.createParentDirectories
import kotlin.io.path.name
import kotlin.io.path.writeText

/**
 * Everything needed to run ONE MODULE SET in koder-native hot mode (linuxX64), computed by the
 * CLI from the project model. Like [KoderHotRunPlan], this stays model-free: paths and
 * arguments only, so the daemon management remains reusable.
 *
 * The flow this plan describes (koder-native tools/hotproject + ARCHITECTURE.md):
 *  1. the normal task graph builds every module's ABI klib (the compile also DUMPS each hot
 *     module's KIR via the koder plugin, and for compose modules compose-transforms it),
 *  2. ONE resident hot compiler daemon loads all klibs once (per library tier) and re-dumps
 *     any hot module's KIR after a save — waves run in topological order, and ABI changes
 *     cascade: the daemon produces the changed unit's klib in a separate konanc process and
 *     re-dumps the dependents in the same wave,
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
    /** The unit's EXTERNAL klibs (its compile classpath minus the hot modules' own klibs —
     *  upstream hot klibs arrive via [dependsOnModules], and the daemon produces fresh ones). */
    val klibs: List<Path>,
    /** Plugin jars the daemon passes per unit, IN ORDER: compose + stub first when composing,
     *  then the koder plugin (IrGenerationExtensions run in plugin-classpath order). */
    val pluginClasspath: List<Path>,
    /** The KIR artifact the daemon writes and the VM loads: `build/kir/<moduleName>.kir`. */
    val kirArtifact: Path,
    /** The task-graph klib of this unit — the initial ABI dependents compile against until
     *  the daemon produces its own on the unit's first ABI change. */
    val klib: Path,
    /** Hot units this one consumes the klib of — the descriptor's dependency edges. */
    val dependsOnModules: List<String> = emptyList(),
)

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
    /** Every HOT module in topological order, dependencies first — the daemon units. */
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
    /** The koder-native repository: VM sources, the hotproject daemon, publish scripts. */
    val koderNativeRepo: Path,
    /** The Kotlin/Native distribution every compilation of this flow uses (KOTLIN_NATIVE_DIST). */
    val konanDist: Path,
    /** The konanc target name of the run (e.g. "linux_x64"). */
    val targetName: String,
    /** State directory: the daemon's, glue/, bin/, klibs/. */
    val stateDir: Path,
) {
    val appModulePlan: KoderNativeModulePlan get() = modules.first { it.moduleName == appModuleName }

    /** All KIR artifacts to load into the VM, in dependency order. */
    val kirArtifacts: List<Path> get() = modules.map { it.kirArtifact }

    // ---------------------------------------------------------------- the ONE daemon

    val descriptorFile: Path get() = stateDir.resolve("project.json")
    val statusFile: Path get() = stateDir.resolve("status.json")
    val daemonLogFile: Path get() = stateDir.resolve("daemon.log")
    val pidFile: Path get() = stateDir.resolve("daemon.pid")
    val fingerprintFile: Path get() = stateDir.resolve("launch.fingerprint")

    val glueFile: Path get() = stateDir.resolve("glue/GeneratedGlue.kt")

    /** The VM binary — one per glue shape (rebuilt only when the glue or VM sources change). */
    val binaryPath: Path get() = stateDir.resolve("bin/koder-native.kexe")

    private val binaryFingerprintFile: Path get() = stateDir.resolve("bin/koder-native.fingerprint")

    /**
     * Writes the daemon's project descriptor: every unit's sources, external klibs, plugin
     * jars (in order), dump output, task-graph klib and dependency edges.
     */
    fun writeDescriptor() {
        val descriptor = mapOf(
            "konanHome" to konanDist.absolutePathString(),
            "stateDir" to stateDir.absolutePathString(),
            "target" to targetName,
            "watchIntervalMs" to 200L,
            "units" to modules.map { unit ->
                mapOf(
                    "name" to unit.moduleName,
                    "sources" to unit.sourceRoots.map { it.absolutePathString() },
                    "klibs" to unit.klibs.map { it.absolutePathString() },
                    "plugins" to unit.pluginClasspath.map { it.absolutePathString() },
                    "dumpOut" to unit.kirArtifact.absolutePathString(),
                    "klib" to unit.klib.absolutePathString(),
                    "dependsOn" to unit.dependsOnModules,
                )
            },
        )
        descriptorFile.createParentDirectories()
        descriptorFile.writeText(Json.write(descriptor) + "\n")
    }

    /**
     * The daemon's fingerprint: every unit's everything, the descriptor path, the daemon jar
     * and the dist. A reused daemon must have been started from the very same project shape.
     */
    fun daemonFingerprint(hotprojectJar: Path): String = buildString {
        modules.forEach { unit ->
            append(unit.moduleName).append('\n')
            unit.sourceRoots.forEach { append(it.absolutePathString()).append('\n') }
            unit.klibs.forEach { append(it.absolutePathString()).append('\n') }
            unit.pluginClasspath.forEach { append(it.absolutePathString()).append('\n') }
            append(unit.kirArtifact.absolutePathString()).append('\n')
            append(unit.klib.absolutePathString()).append('\n')
            append(unit.dependsOnModules.joinToString(",")).append('\n')
        }
        append(targetName).append('\n')
        append(hotprojectJar.absolutePathString()).append('\n')
        append(konanDist.absolutePathString()).append('\n')
    }

    /** The daemon command line: ONE process, the hotproject runner on the konan embeddable. */
    fun daemonCommand(hotprojectJar: Path): List<String> {
        val classpathSeparator = if (System.getProperty("os.name").lowercase().contains("windows")) ";" else ":"
        return buildList {
            add(javaExecutable())
            add("-Xmx4g")
            add("-XX:TieredStopAtLevel=1")
            add("-ea")
            add("-Dfile.encoding=UTF-8")
            add("-cp")
            add(
                konanDist.resolve("konan/lib/kotlin-native-compiler-embeddable.jar").absolutePathString() +
                        classpathSeparator + hotprojectJar.absolutePathString(),
            )
            add("hotproject.MainKt")
            add("--project")
            add(descriptorFile.absolutePathString())
        }
    }

    // ---------------------------------------------------------------- the VM binary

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
        Files.exists(binaryPath) &&
                Files.exists(binaryFingerprintFile) &&
                binaryFingerprintFile.toFile().readText() == fingerprint

    fun storeBinaryFingerprint(fingerprint: String) {
        binaryFingerprintFile.toFile().writeText(fingerprint)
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
