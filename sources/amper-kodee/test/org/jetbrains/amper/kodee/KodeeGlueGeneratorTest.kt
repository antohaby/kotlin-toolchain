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
    fun `static shell composable roots get the composable-lambda spell`() {
        // The static infra shell takes the app's composable ROOT as a zero-arg composable lambda
        // (kotlin.Function2<Composer, Int, Unit>). That shape cannot be identified from the type
        // spell alone (plain (Composer, Int) -> Unit params exist too), so the shell's entry
        // points are allowlisted: the wrapper must cast the KIR closure to
        // `@Composable () -> Unit` — the shell's ComposableFunction0<Unit> parameter — never to
        // the raw Function2 spell, which does not even compile against that signature.
        val appDump = Path("testResources/kir/static-shell-roots/app.kir")

        val result = KodeeGlueGenerator.generate(listOf(appDump), userModules = setOf("app"))

        for (key in listOf("infra::runApp(", "infra::createRootViewController(")) {
            assertTrue("ExtTable.regGen(\"$key" in result.glue, "expected a wrapper for $key")
        }
        assertTrue("(f.slots[b + 0] as Any) as @Composable () -> Unit" in result.glue)
        assertTrue("as kotlin.Function2<androidx.compose.runtime.Composer, Int, Unit>" !in result.glue)
    }

    @Test
    fun `draw-family size default is the receiver-relative remainder, not Unspecified`() {
        // compose declares DrawScope.drawRect's `size` default as `this.size.offsetSize(topLeft)`
        // — the canvas bounds REMAINING from topLeft. The generator used to emit
        // Size.Companion.Unspecified, a NaN size that makes the draw a SILENT no-op — a fully
        // defaulted background drawRect (the hotui aurora bg) then painted nothing at all.
        val appDump = Path("testResources/kir/drawscope-size-defaults/app.kir")

        val result = KodeeGlueGenerator.generate(listOf(appDump), userModules = setOf("app"))

        assertTrue("ExtTable.regGen(\"androidx.compose.ui.graphics.drawscope.DrawScope::drawRect(" in result.glue)
        // the size default derives from the receiver's size minus topLeft
        assertTrue(").size.width - " in result.glue)
        assertTrue(").size.height - " in result.glue)
        assertTrue("androidx.compose.ui.geometry.Size.Companion.Unspecified" !in result.glue)
    }

    @Test
    fun `generic stdlib collections pin type args in casts and constructors`() {
        // The dump spells generic classes RAW — `kotlin.collections.ArrayList` carries no
        // type arguments — so a bare cast does not compile ("one type argument expected")
        // and a bare constructor cannot infer E ("cannot infer type for type parameter
        // 'E'"): the GLUE COMPILE aborts the whole kodee run. The glue must pin type args
        // explicitly — mutable collections as <Any?> (a star projection would not compile
        // against add/set), mirroring the existing MutableList entry.
        val dump = Path("testResources/kir/arraylist-generics/app.kir")

        val result = KodeeGlueGenerator.generate(listOf(dump), userModules = setOf("app"))

        val glue = result.glue
        // member wrappers (add/get/clear/size) cast the receiver with pinned type args
        assertTrue("(f.slots[b + 0] as kotlin.collections.ArrayList<Any?>)" in glue)
        // the zero-arg constructor cannot infer E from value args — pin type args explicitly
        assertTrue("return kotlin.collections.ArrayList<Any?>()" in glue)
        // a generic ctor whose value args ARE the typevars (Triple's A,B,C) stays BARE:
        // receiverSpell's star projections must never leak into a CALL's type arguments
        assertTrue("return kotlin.Triple((f.slots[b + 0] as Any?), (f.slots[b + 1] as Any?), (f.slots[b + 2] as Any?))" in glue)
        assertTrue("kotlin.Triple<*, *, *>(" !in glue)
        // no raw ArrayList spell survives anywhere in the emitted glue
        assertTrue("as kotlin.collections.ArrayList)" !in glue)
        assertTrue("kotlin.collections.ArrayList(" !in glue)
    }

    @Test
    fun `drawPath and PathParser toPath synthesize their elided default arguments`() {
        // Compose draw calls almost always elide alpha/style/colorFilter/blendMode at the
        // call site — konanc dumps the elisions as (nop)→KMissing slots. Without a table
        // entry the wrapper keeps its hasMissing guard, declines, and the resolver kills
        // the app at first draw with "cannot resolve external function". The wrapper must
        // synthesize the defaults instead (drawPath: 1.0f/Fill/null/DefaultBlendMode;
        // PathParser.toPath's defaulted target: a fresh Path()).
        val dump = Path("testResources/kir/drawpath-defaults/app.kir")

        val result = KodeeGlueGenerator.generate(listOf(dump), userModules = setOf("app"))

        val glue = result.glue
        assertTrue("ExtTable.regGen(\"androidx.compose.ui.graphics.drawscope.DrawScope::drawPath(" in glue)
        assertTrue("ExtTable.regGen(\"androidx.compose.ui.graphics.vector.PathParser::toPath(" in glue)
        // drawPath defaults (params 2..5 after path/color) substituted on KMissing/null
        assertTrue("=== null) 1.0f else f.slots[b + 1 + 2]" in glue)
        assertTrue("=== null) androidx.compose.ui.graphics.drawscope.Fill else f.slots[b + 1 + 3]" in glue)
        assertTrue("=== null) null else f.slots[b + 1 + 4]" in glue)
        assertTrue(
            "=== null) androidx.compose.ui.graphics.drawscope.DrawScope.Companion.DefaultBlendMode else f.slots[b + 1 + 5]" in glue,
        )
        // toPath's elided target: a fresh Path()
        assertTrue("=== null) androidx.compose.ui.graphics.Path() else f.slots[b + 1 + 0]" in glue)
    }

    @Test
    fun `receiver type joins the ext key so same-shape extensions on different receivers both get wrappers`() {
        // kotlin.ranges declares `infix fun Int.until(to: Byte): IntRange` AND
        // `infix fun Long.until(to: Byte): LongRange` — same owner, name and params,
        // DIFFERENT receivers. The ext key used to drop the receiver, so the seen-dedup
        // emitted ONE wrapper for whichever dumped first; at runtime BOTH resolved calls
        // routed to it through ExtTable.key and the Long call ClassCastException'd on the
        // `as Int` cast (the VM's Interop.resolutionKey already carries ` RECV:<type>` —
        // the glue-table key and the generator must agree with it).
        val dump = Path("testResources/kir/until-recv-collision/app.kir")

        val result = KodeeGlueGenerator.generate(listOf(dump), userModules = setOf("app"))

        val glue = result.glue
        // BOTH overloads get their own wrapper under distinct keys
        assertTrue("ExtTable.regGen(\"kotlin.ranges::until(kotlin.Byte) RECV:kotlin.Int\")" in glue)
        assertTrue("ExtTable.regGen(\"kotlin.ranges::until(kotlin.Byte) RECV:kotlin.Long\")" in glue)
        assertEquals(2, result.wrapperCount)
        // each wrapper casts ITS OWN receiver, not the other overload's
        assertTrue("(f.slots[b + 0] as Int).until(" in glue)
        assertTrue("(f.slots[b + 0] as Long).until(" in glue)
    }

    @Test
    fun `ext-line serialized defaults are rendered into the wrapper without a table entry`() {
        // The dumper serializes a declaration's default expressions as indexed
        // (default i <flat-expr>) children of its ext line — the ONLY channel for them
        // (no $default synthetics cross-module; call sites dump elided args as (nop) —
        // see kodee-native/docs/BACKLOG.md). The generator must render those expressions
        // into the wrapper's KMissing substitution, retiring the hand-curated
        // builtinDefaults table for everything the dumper can serialize: constants and
        // object references here (receiver-relative defaults stay hand-table by design).
        val dump = Path("testResources/kir/ext-defaults/app.kir")

        val result = KodeeGlueGenerator.generate(listOf(dump), userModules = setOf("app"))

        val glue = result.glue
        assertTrue("ExtTable.regGen(\"lib::greet(kotlin.String,kotlin.Char)\")" in glue)
        assertTrue("ExtTable.regGen(\"lib::fill(kotlin.String,androidx.compose.ui.graphics.drawscope.DrawStyle)\")" in glue)
        // greet: both constants substituted for KMissing/null slots
        assertTrue(") \"world\" else" in glue)
        assertTrue(") '!' else" in glue)
        // fill: the default style parameter resolves through the referenced object ext
        assertTrue(") androidx.compose.ui.graphics.drawscope.Fill else" in glue)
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
