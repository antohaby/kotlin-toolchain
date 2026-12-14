/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.koder

import java.nio.file.Path
import kotlin.io.path.absolutePathString

/**
 * Everything needed to run ONE MODULE in KoDeR hot mode, computed by the CLI from the
 * project model. This module (amper-koder) is deliberately model-free: it only needs
 * paths, ports and arguments, which keeps the daemon management reusable (and eventually
 * backportable) independent of the frontend schema.
 *
 * A [KoderHotRunPlan] holds one [KoderModulePlan] per hot module of the application —
 * every module is one compilation unit of the single multi-unit hot compiler daemon,
 * all pushing into the same running application.
 */
data class KoderModulePlan(
    /** Toolchain module name; also the `-module-name` of the daemon and the KIR artifact base name. */
    val moduleName: String,
    /** Source roots the daemon watches and compiles (main fragments only). */
    val sourceRoots: List<Path>,
    /** Classpath for the daemon's compiles — must mirror a plain `./kotlin build` compile classpath. */
    val compileClasspath: List<Path>,
    /**
     * Compiler plugin jars to pass as `-Xplugin=`, in the module's config order. The
     * KoDeR KIR dumper must come last: IrGenerationExtensions run in plugin-classpath
     * order, and with e.g. Compose the compose plugin has to transform the module
     * before the koder plugin dumps it, or the KIR artifact is pre-transform.
     */
    val pluginClasspath: List<Path>,
    /** Plugin options passed as `-P plugin:<pluginId>:<name>=<value>`, for every configured plugin. */
    val pluginOptions: List<KoderPluginOption>,
    /** The KIR artifact the KoDeR VM loads: `<output-dir>/<moduleName>.kir`. */
    val kirArtifact: Path,
    /** Per-module daemon state directory (control handshake, status, log). */
    val daemonDir: Path,
    /** Names of the hot modules this module depends on — the multi-unit descriptor's edges. */
    val dependsOnModules: List<String> = emptyList(),
    /** The module's JVM release, passed to the daemon as `-jvm-target` (inline calls into newer bytecode fail otherwise). */
    val jvmTarget: Int,
) {
    val controlFile: Path get() = daemonDir.resolve("control.json")
    val statusFile: Path get() = daemonDir.resolve("status.json")
    val daemonLogFile: Path get() = daemonDir.resolve("daemon.log")

    /**
     * The exact `kotlinc`-shaped arguments of the daemon (everything except ports/files
     * that legitimately change between invocations). Used as a fingerprint: if a reused
     * daemon was started with different sources, classpath or plugins, it is restarted.
     */
    fun daemonFingerprint(hotJar: Path): String = buildString {
        append(moduleName).append('\n')
        sourceRoots.forEach { append(it.absolutePathString()).append('\n') }
        compileClasspath.forEach { append(it.absolutePathString()).append('\n') }
        pluginClasspath.forEach { append(it.absolutePathString()).append('\n') }
        pluginOptions.sortedWith(compareBy({ it.pluginId }, { it.name })).forEach {
            append(it.pluginId).append(':').append(it.name).append('=').append(it.value).append('\n')
        }
        append("jvm-target=").append(jvmTarget).append('\n')
        append(hotJar.absolutePathString()).append('\n')
    }
}

data class KoderHotRunPlan(
    /** The application module being run (its console/API port is [consolePort]). */
    val appModuleName: String,
    /**
     * Every hot module of the run in topological order — dependencies first, the
     * application module last — so the VM loads KIR artifacts in a well-defined order
     * and each module is one compilation unit of the multi-unit hot compiler daemon.
     */
    val modules: List<KoderModulePlan>,
    /** Classpath to fork `koder.MainKt` with — includes the KoDeR runtime jar and all app dependencies. */
    val appClasspath: List<Path>,
    /** Java executable used both for the daemons and the application process. */
    val javaExecutable: Path,
    /** Port of the KoDeR web console + REST control API in the application process. */
    val consolePort: Int,
    /** Where the Kotlin compiler repo lives (hot compiler module + dist); env `KOTLIN_REPO` or a sibling repo. */
    val kotlinRepo: Path,
    /** The hot compiler daemon jar inside [kotlinRepo]. */
    val hotJar: Path,
    /** The kotlin-compiler.jar the daemon runs against, inside [kotlinRepo]. */
    val kotlinCompilerJar: Path,
    /** State directory of the ONE multi-unit hot compiler daemon serving every module. */
    val multiDaemonDir: Path,
) {
    /** The module plan of the application being run. */
    val appModulePlan: KoderModulePlan
        get() = modules.first { it.moduleName == appModuleName }

    /** All KIR artifacts to load into the VM, in dependency order. */
    val kirArtifacts: List<Path> get() = modules.map { it.kirArtifact }

    /**
     * The push URL green KIR artifacts are sent to: the KoDeR console of the app process
     * currently being launched. Re-retargeting the daemon via the control API is
     * what keeps its compiler session hot across CLI invocations.
     */
    val appUrl: String get() = "http://localhost:$consolePort"

    val multiControlFile: Path get() = multiDaemonDir.resolve("control.json")
    val multiStatusFile: Path get() = multiDaemonDir.resolve("status.json")
    val multiDaemonLogFile: Path get() = multiDaemonDir.resolve("daemon.log")
    val multiDescriptorFile: Path get() = multiDaemonDir.resolve("project.json")

    /**
     * The fingerprint of the whole multi-unit daemon: every module's sources, classpath
     * and plugins, the dependency edges and the hot compiler jar. A reused daemon must
     * have been started from the very same project shape.
     */
    fun multiDaemonFingerprint(): String = buildString {
        modules.forEach { module ->
            append(module.daemonFingerprint(hotJar))
            append("dependsOn=").append(module.dependsOnModules.joinToString(",")).append('\n')
        }
    }
}

/**
 * One option of one compiler plugin of a hot module, as the daemon must receive it:
 * `-P plugin:<pluginId>:<name>=<value>`. The plugin id disambiguates when a module
 * applies several plugins (e.g. Compose plus the KoDeR dumper).
 */
data class KoderPluginOption(
    val pluginId: String,
    val name: String,
    val value: String,
)
