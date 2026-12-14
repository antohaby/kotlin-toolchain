/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.readText


import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The glue generator against the frozen KIR dumps of kodee-native's compose-hybrid sample:
 * the emitted glue must stay byte-identical to the reference implementation's output
 * (kodee-native/tools/kgen.py) modulo the header line — these dumps exercise every shape
 * the generator knows: suspend trampolines, composable wrappers (ComposeNode, setContent),
 * builtin defaults (runBlocking/launch/mutableStateOf), the suspend-main driver, objects,
 * constructors, properties, and the skip rules (user modules, nativeInline, quirks).
 */
class KodeeGlueGeneratorTest {

    private fun resource(rel: String): Path =
        Path("testResources").resolve(rel)

    @Test
    fun `emits the reference glue for the compose-hybrid sample`() {
        val inputs = listOf("domain.kir", "shared.kir", "app.kir", "gate-app.kir").map { resource("kir/$it") }
        val userModules = setOf("domain", "shared", "app", "gate-app")

        val result = KodeeGlueGenerator.generate(inputs, userModules)

        val expected = resource("glue/expected-GeneratedGlue.kt").readText()
        assertEquals(expected, result.glue)
    }

    @Test
    fun `reports the expected wrapper and skip counts`() {
        val inputs = listOf("domain.kir", "shared.kir", "app.kir", "gate-app.kir").map { resource("kir/$it") }
        val userModules = setOf("domain", "shared", "app", "gate-app")

        val result = KodeeGlueGenerator.generate(inputs, userModules)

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
        val result = KodeeGlueGenerator.generate(inputs = emptyList(), userModules = emptySet())
        assertEquals(0, result.wrapperCount)
        assertTrue("// (empty glue)" in result.glue)
        assertTrue("GlueGate.arm()" !in result.glue)
    }

    @Test
    fun `user module decls are skipped when the package does not match the module name`() {
        // module `palette` declares its class under package `ui.palette`; a dependent's dump
        // references the class members by the DECLARED KEY, not by any module-name prefix
        val paletteDump = Path("testResources/kir/user-module-package-mismatch/palette.kir")
        val appDump = Path("testResources/kir/user-module-package-mismatch/app.kir")

        val result = KodeeGlueGenerator.generate(listOf(paletteDump, appDump), userModules = setOf("palette", "app"))

        // the user class member and the class itself must never get glue
        assertTrue(result.skipped.any { pair -> pair.second == "user KIR decl (resolved in-VM)" })
        assertTrue("ui.palette.Palette" !in result.glue)
        // library exts still get their wrappers
        assertTrue(result.wrapperCount > 0)
        assertTrue(result.glue.split("ExtTable.regGen(\"").drop(1).none { it.startsWith("ui.palette.") })
    }
}
