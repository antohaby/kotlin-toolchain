/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors to the Kotlin Programming Language.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.koder

import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * Writes the multi-unit hot compiler descriptor ([KoderHotRunPlan.multiDescriptorFile])
 * from the run plan: one compilation unit per hot module, with the module's full
 * `kotlinc`-shaped argument list, the inter-unit dependency edges, and the library
 * registry (the union of the units' external classpaths — every unit's classpath is a
 * subset of it by construction, and the daemon validates and indexes each once).
 */
internal object HotProjectDescriptor {

    fun write(plan: KoderHotRunPlan): Path {
        val classpathSeparator = if (System.getProperty("os.name").lowercase().contains("windows")) ";" else ":"

        // A unit compiles against its upstream units' freshly compiled outputs (injected
        // by the daemon from the dependency edges), never against their build jars —
        // a stale own-jar on the classpath could shadow fresh sources.
        val hotModuleJars = plan.modules.map { "_${it.moduleName}_jarJvm" }
        fun unitClasspath(module: KoderModulePlan): List<Path> =
            module.compileClasspath.filter { entry -> hotModuleJars.none { entry.absolutePathString().contains(it) } }

        val libraries = plan.modules
            .flatMap { module -> unitClasspath(module) }
            .distinct()
            .map { it.absolutePathString() }

        val units = plan.modules.map { module ->
            mapOf(
                "name" to module.moduleName,
                "args" to buildList {
                    module.sourceRoots.forEach { add(it.absolutePathString()) }
                    add("-module-name")
                    add(module.moduleName)
                    add("-jvm-target")
                    add(module.jvmTarget.toString())
                    unitClasspath(module).takeIf { it.isNotEmpty() }?.let { classpath ->
                        add("-cp")
                        add(classpath.joinToString(classpathSeparator) { it.absolutePathString() })
                    }
                    module.pluginClasspath.forEach { add("-Xplugin=${it.absolutePathString()}") }
                    module.pluginOptions.sortedWith(compareBy({ it.pluginId }, { it.name })).forEach { option ->
                        add("-P")
                        add("plugin:${option.pluginId}:${option.name}=${option.value}")
                    }
                },
                "dependsOn" to module.dependsOnModules,
            )
        }

        val descriptor = mapOf(
            "libraries" to libraries,
            "units" to units,
        )
        plan.multiDescriptorFile.parent?.createDirectories()
        plan.multiDescriptorFile.writeText(Json.write(descriptor) + "\n")
        return plan.multiDescriptorFile
    }
}
