/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.createParentDirectories
import kotlin.io.path.name
import kotlin.io.path.writeText

/**
 * The Gradle/KMP target name of a konan target: "linux_x64" -> "linuxX64",
 * "ios_simulator_arm64" -> "iosSimulatorArm64" (Gradle module/variant naming).
 */
fun gradleTargetName(konanTargetName: String): String =
    konanTargetName.split('_')
        .mapIndexed { index, part -> if (index == 0) part else part.replaceFirstChar { it.uppercase() } }
        .joinToString("")

/**
 * The lowercase target spelling of klib ARTIFACT FILE names: androidx publishes the compose
 * runtime as one klib per target module, all lowercase — `runtime-iossimulatorarm64-1.13.0.klib`.
 */
fun klibArtifactTargetName(konanTargetName: String): String = gradleTargetName(konanTargetName).lowercase()

/**
 * The version-less artifact id of a klib FILE name: the target segment is KEPT, so
 * `ui-graphics-iossimulatorarm64-1.13.0.klib` -> `ui-graphics-iossimulatorarm64`, and
 * `CoreFoundation-cinterop-CFNumber-…klib` keeps its cinterop suffix. NOTE: the
 * companion-glue cache's own ids (KodeeGlueCache.artifactId) are TARGET-LESS — the
 * cache ENTRY DIR is per-target, the id is not; match those through
 * [klibIsFallbackTarget], never by plain set membership.
 */
fun klibArtifactId(fileName: String): String =
    Regex("""^(.*)-\d+\.\d+\.\d+(-cinterop-.*)?\.klib$""").find(fileName)?.groupValues?.get(1) ?: fileName

/**
 * Does klib file [fileName] match ONE [entry] of the ':'-separated `KODEE_GLUE_TARGETS`
 * override for [konanTargetName]? Entries may be spelled three ways, most to least
 * specific: the full file name, the version-less artifact id with its target segment
 * (`ui-graphics-iossimulatorarm64`), or the bare artifact id with the target segment
 * dropped (`ui-graphics`) — the convenience spelling for link-time experiments.
 */
fun klibMatchesGlueTarget(fileName: String, entry: String, konanTargetName: String): Boolean {
    if (fileName == entry) return true
    val id = klibArtifactId(fileName)
    if (id == entry) return true
    return id.removeSuffix("-${klibArtifactTargetName(konanTargetName)}") == entry
}

/**
 * Is klib file [fileName] one of the session's COMPANION-GLUE FALLBACK klibs for
 * [konanTargetName] — the DEFAULT in-compiler glue target set? The fallback ids are
 * spelled by KodeeGlueCache.artifactId, which is TARGET-LESS ("ui-graphics" for
 * ui-graphics-iossimulatorarm64-1.13.0.klib — the cache entry dir is per-target, the
 * id is not), so the match must go through [klibMatchesGlueTarget]'s bare-id branch.
 * The first wiring compared [klibArtifactId]'s target-QUALIFIED ids against them and
 * matched NOTHING: the rail silently never engaged on default runs (only the explicit
 * KODEE_GLUE_TARGETS override worked), and a kodee-fun cold start at walk step 1 —
 * whose glue then lacked every external the later steps use — froze at step 11 with
 * the unresolvable-external crash inside a compose frame
 * (.site-data/step11-freeze-trace.txt, 2026-12-17).
 */
fun klibIsFallbackTarget(fileName: String, fallbackArtifactIds: Set<String>, konanTargetName: String): Boolean =
    fallbackArtifactIds.any { id -> klibMatchesGlueTarget(fileName, id, konanTargetName) }

/**
 * The kodee plugin args for the VM-binary LINK when the in-compiler glue engages: the
 * plugin's option parser REQUIRES `output-dir` even though the frontend no-ops under
 * `KODEE_GLUE_GEN` (the dump never runs there; the link-time hook is the only consumer),
 * so the value is a formality — the modules' KIR dump dir when known, else the state dir.
 */
fun KodeeNativeRunPlan.kodeeGlueLinkArgs(): List<String> = kodeePluginJar?.let { jar ->
    [
        "-Xplugin=${jar.absolutePathString()}",
        // `-P` and the option value are SEPARATE arguments (CommonCompilerArguments:
        // -P plugin:<id>:<optionName>=<value>); gluing them into one argv is rejected
        "-P",
        "plugin:kodee:output-dir=${(kirArtifacts.firstOrNull()?.parent ?: stateDir).absolutePathString()}",
    ]
} ?: []

/**
 * Everything needed to run ONE MODULE SET in kodee-native hot mode (a leaf native target),
 * computed by the CLI from the project model. Like [KodeeHotRunPlan], this stays model-free:
 * paths and arguments only, so the daemon management remains reusable.
 *
 * The flow this plan describes (kodee-native tools/hotproject + ARCHITECTURE.md):
 *  1. the normal task graph builds every module's ABI klib (the compile also DUMPS each hot
 *     module's KIR via the kodee plugin, and for compose modules compose-transforms it),
 *  2. ONE resident hot compiler daemon loads all klibs once (per library tier) and re-dumps
 *     any hot module's KIR after a save — waves run in topological order, and ABI changes
 *     cascade: the daemon produces the changed unit's klib in a separate konanc process and
 *     re-dumps the dependents in the same wave,
 *  3. glue is generated from the union of the dumps (typed wrappers into the REAL libraries),
 *  4. the VM binary is linked once per glue shape: kodee-native VM sources + static module
 *     sources + the glue + the real library klibs,
 *  5. the app runs as that binary with `--kir <chain> --watch` — saves go live without a restart.
 */
data class KodeeNativeModulePlan(
    /** Toolchain module name; also the daemon's `-module-name` and the KIR dump base name. */
    val moduleName: String,
    /** Source roots the daemon watches and compiles (main fragments only). */
    val sourceRoots: List<Path>,
    /** The unit's EXTERNAL klibs (its compile classpath minus the hot modules' own klibs —
     *  upstream hot klibs arrive via [dependsOnModules], and the daemon produces fresh ones). */
    val klibs: List<Path>,
    /** Plugin jars the daemon passes per unit, IN ORDER: compose + stub first when composing,
     *  then the kodee plugin (IrGenerationExtensions run in plugin-classpath order). */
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
data class KodeeNativeStaticModulePlan(
    val moduleName: String,
    /** Source roots compiled INTO the VM binary next to the kodee-native VM sources. */
    val sourceRoots: List<Path>,
    /** The module's ABI klib — hot modules' compiles (and their daemons) resolve against it. */
    val klib: Path,
)

data class KodeeNativeRunPlan(
    /** The application module being run (the last module of the [modules] chain). */
    val appModuleName: String,
    /** Every HOT module in topological order, dependencies first — the daemon units. */
    val modules: List<KodeeNativeModulePlan>,
    /** Static modules in the hot modules' dependency closure (compiled into the VM binary). */
    val staticModules: List<KodeeNativeStaticModulePlan>,
    /** External klibs the VM binary links against (compose, coroutines, kodee-api — no user klibs). */
    val binaryKlibs: List<Path>,
    /** The compose runtime klib (friend-module of the glue) or null when no module composes. */
    val composeRuntimeKlib: Path?,
    /** The compose compiler plugin jar (the glue itself composes) or null when no module composes. */
    val composePluginJar: Path?,
    /** The compose plugin's ProgressManager stub jar — rides the plugin classpath whenever [composePluginJar] does. */
    val composeStubJar: Path?,
    /** The kodee compiler plugin jar — the link passes it (with the KODEE_GLUE_* env) when
     *  the in-compiler glue runs; the plugin no-ops its frontend invocation then. */
    val kodeePluginJar: Path?,
    /** The kodee-native repository: VM sources, the hotproject daemon, publish scripts. */
    val kodeeNativeRepo: Path,
    /** The Kotlin/Native distribution every compilation of this flow uses (KOTLIN_NATIVE_DIST). */
    val konanDist: Path,
    /** The konanc target name of the run (e.g. "linux_x64"). */
    val targetName: String,
    /** State directory: the daemon's, glue/, bin/, klibs/. */
    val stateDir: Path,
) {
    val appModulePlan: KodeeNativeModulePlan get() = modules.first { it.moduleName == appModuleName }

    /** All KIR artifacts to load into the VM, in dependency order. */
    val kirArtifacts: List<Path> get() = modules.map { it.kirArtifact }

    // ---------------------------------------------------------------- the ONE daemon

    val descriptorFile: Path get() = stateDir.resolve("project.json")
    val statusFile: Path get() = stateDir.resolve("status.json")
    val daemonLogFile: Path get() = stateDir.resolve("daemon.log")
    val pidFile: Path get() = stateDir.resolve("daemon.pid")
    val fingerprintFile: Path get() = stateDir.resolve("launch.fingerprint")

    val glueFile: Path get() = stateDir.resolve("glue/GeneratedGlue.kt")

    /**
     * The VM LIBRARY klib (kodee-native `tools/build-vm-lib.sh` output): the per-klib
     * companion glue klibs compile against it (ExtTable, Kodee, Frame, GlueGate), and
     * the project's binary links it instead of recompiling the VM sources — the cold
     * link's frontend cost is only the small per-project slice.
     */
    val vmLibPath: Path get() = kodeeNativeRepo.resolve("build/vm-lib/kodee-vm-$targetName.klib")

    /** The VM binary — one per glue shape (rebuilt only when the glue or VM sources change). */
    val binaryPath: Path get() = stateDir.resolve("bin/kodee-native.kexe")

    private val binaryFingerprintFile: Path get() = stateDir.resolve("bin/kodee-native.fingerprint")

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
        // the jar is stamped, not just named: a rebuilt daemon must replace the running one
        // (the JVM daemon pool learned this the hard way — jars fingerprinted by path only)
        append(sourceStamp(hotprojectJar)).append('\n')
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
     * The VM binary's fingerprint: the SLICE glue text, the vm-lib (the VM+console code
     * now arrives as a klib — its stamp replaces the VM/console source stamps), the
     * companion glue klibs, the static module sources, the linked klibs and the compile
     * plugins. A reused binary must have been built from the very same shape — glue
     * content is what changes on ABI-breaking app edits (and the slice is what changes
     * when app edits start calling library symbols no companion glue serves), and a
     * rebuilt vm-lib or a changed glue-klib set must still pay the link.
     */
    fun binaryFingerprint(
        glueText: String,
        vmLib: Path,
        glueKlibs: List<Path> = emptyList(),
        staticSources: List<Path> = emptyList(),
        consoleKlibs: List<Path> = emptyList(),
        compilerGlueTargets: List<Path> = emptyList(),
    ): String = buildString {
        append(glueText.length).append(':').append(glueText.hashCode()).append('\n')
        append(targetName).append('\n')
        append(sourceStamp(vmLib)).append('\n')
        glueKlibs.forEach { append(sourceStamp(it)).append('\n') }
        staticSources.forEach { append(sourceStamp(it)).append('\n') }
        binaryKlibs.forEach { append(it.absolutePathString()).append('\n') }
        consoleKlibs.forEach { append(it.absolutePathString()).append('\n') }
        composePluginJar?.let { append(it.absolutePathString()).append('\n') }
        composeStubJar?.let { append(it.absolutePathString()).append('\n') }
        composeRuntimeKlib?.let { append(it.absolutePathString()).append('\n') }
        // the in-compiler glue inputs: the plugin jar (its classes generate the glue),
        // the glue-target klib list (a changed target set changes the generated glue —
        // the binaryKlibs lines above do not say WHICH of them the compiler glue covered),
        // and the compiler's own embeddable jar (it carries the K/N glue hook).
        kodeePluginJar?.let { append(sourceStamp(it)).append('\n') }
        compilerGlueTargets.forEach { append(sourceStamp(it)).append('\n') }
        append(sourceStamp(konanDist.resolve("konan/lib/kotlin-native-compiler-embeddable.jar"))).append('\n')
    }

    private fun sourceStamp(path: Path): String {
        val attributes = try {
            Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
        } catch (expected: java.io.IOException) {
            return "${path.absolutePathString()} (missing)"
        }
        return "${path.absolutePathString()}@${attributes.size()}:${attributes.lastModifiedTime().toInstant()}"
    }

    /** True when the on-disk binary matches [fingerprint] (and exists). */
    fun binaryIsCurrent(fingerprint: String): Boolean =
        Files.exists(binaryPath) &&
                Files.exists(binaryFingerprintFile) &&
                binaryFingerprintFile.toFile().readText() == fingerprint

    fun storeBinaryFingerprint(fingerprint: String) {
        binaryFingerprintFile.toFile().writeText(fingerprint)
    }

    /**
     * The kodee-native VM sources compiled into every binary: the common tree plus the
     * target's KMP platform source sets (the `src@<family>` dir of the expect/actual
     * split, the `src@<target>` leaf dir when present).
     */
    fun vmSources(targetName: String): List<Path> = platformSourceRoots(targetName)
        .flatMap { root -> root.toFile().walkTopDown().filter { it.isFile && it.extension == "kt" }.map { it.toPath() } }
        .sortedBy { it.name }
        .toList()

    /**
     * The REST console sources (`src-console/`, the ktor-based JVM-console twin): compiled
     * into every VM binary the toolchain links — they are part of [binaryFingerprint] and of
     * the konanc source list. Kept OUTSIDE `src/` (a separate source root, not a module
     * split) so the common `src` tree stays console-free; kodee-native's build.sh compiles
     * them too (the corpus VM never STARTS the console, but KnMain's import must resolve —
     * see kodee-native/tools/fetch-ktor-klibs.sh for the shared klib cache).
     */
    fun consoleSources(): List<Path> = kodeeNativeRepo.resolve("src-console")
        .toFile().walkTopDown().filter { it.isFile && it.extension == "kt" }.map { it.toPath() }
        .sortedBy { it.name }
        .toList()

    private fun platformSourceRoots(targetName: String): List<Path> = buildList {
        add(kodeeNativeRepo.resolve("src"))
        when {
            targetName.startsWith("linux_") -> add(kodeeNativeRepo.resolve("src@linux"))
            targetName.substringBefore('_') in APPLE_FAMILIES -> add(kodeeNativeRepo.resolve("src@apple"))
        }
        add(kodeeNativeRepo.resolve("src@${gradleTargetName(targetName)}"))
    }.filter { Files.isDirectory(it) }.distinct()

    private fun javaExecutable(): String =
        ProcessHandle.current().info().command().orElse("java")

    private companion object {
        val APPLE_FAMILIES = setOf("macos", "ios", "tvos", "watchos")
    }
}
