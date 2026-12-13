/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.koder

import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.readText


import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The glue generator against the frozen KIR dumps of koder-native's compose-hybrid sample:
 * the emitted glue must stay byte-identical to the reference implementation's output
 * (koder-native/tools/kgen.py) modulo the header line — these dumps exercise every shape
 * the generator knows: suspend trampolines, composable wrappers (ComposeNode, setContent),
 * builtin defaults (runBlocking/launch/mutableStateOf), the suspend-main driver, objects,
 * constructors, properties, and the skip rules (user modules, nativeInline, quirks).
 */
class KoderGlueGeneratorTest {

    private fun resource(rel: String): Path =
        Path("testResources").resolve(rel)

    @Test
    fun `emits the reference glue for the compose-hybrid sample`() {
        val inputs = listOf("domain.kir", "shared.kir", "app.kir", "gate-app.kir").map { resource("kir/$it") }
        val userModules = setOf("domain", "shared", "app", "gate-app")

        val result = KoderGlueGenerator.generate(inputs, userModules)

        val expected = resource("glue/expected-GeneratedGlue.kt").readText()
        assertEquals(expected, result.glue)
    }

    @Test
    fun `reports the expected wrapper and skip counts`() {
        val inputs = listOf("domain.kir", "shared.kir", "app.kir", "gate-app.kir").map { resource("kir/$it") }
        val userModules = setOf("domain", "shared", "app", "gate-app")

        val result = KoderGlueGenerator.generate(inputs, userModules)

        // every emitted wrapper registers under its key
        assertEquals(result.wrapperCount, result.glue.split("ExtTable.regGen(\"").size - 1)
        // the interesting shapes are all present in the output
        for (needle in listOf(
            "ExtTable.suspendBridge(f, dst)",       // suspend trampolines
            "suspendCoroutineUninterceptedOrReturn", // raw CPS crossing
            "ComposeNode<kotlin.Any, androidx.compose.runtime.Applier<*>>", // composable wrapper
            "setContent",                            // composable lambda param
            "GlueGate.arm()",                        // gate arming
            "glueDriverMain",                         // suspend-main driver
            "structuralEqualityPolicy",               // builtin defaults
        )) {
            assertTrue(needle in result.glue, "expected '$needle' in the generated glue")
        }
        // user KIR modules must never get glue (their decls resolve in the VM)
        assertTrue(result.skipped.any { pair -> pair.second == "user KIR module (resolved in-VM)" })
        assertTrue(result.glue.split("ExtTable.regGen(\"").drop(1).none { it.startsWith("domain.") })
    }

    @Test
    fun `empty inputs emit an empty stub glue`() {
        val result = KoderGlueGenerator.generate(inputs = emptyList(), userModules = emptySet())
        assertEquals(0, result.wrapperCount)
        assertTrue("// (empty glue)" in result.glue)
        assertTrue("GlueGate.arm()" !in result.glue)
    }
}
