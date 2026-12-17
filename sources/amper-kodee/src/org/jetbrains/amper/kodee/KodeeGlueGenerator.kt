/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import java.nio.file.Path
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText

/**
 * Generates kodee-native glue (`GeneratedGlue.kt`) from the `(ext ...)` declarations of app KIR dumps
 * (konanc + the kodee plugin): typed Kotlin wrappers calling the REAL library functions compiled into
 * the VM binary. Registered in ExtTable's generated tier — consulted by callExternal BEFORE the
 * hand-written tiers, and by constructExternal before its loud error (after the array/exception
 * specials).
 *
 * This is a faithful port of kodee-native/tools/kgen.py (the reference implementation, with the
 * validated glue tables); the emitted text is byte-compatible apart from the header line.
 *
 * Emission per ext (kind=fun):
 *  - member       `(recv as C).name(args...)` — receiver at slot b, params b+1..
 *  - top-level    `name(args...)` after `import pkg.name`
 *  - ext (pkg)    `(recv as R).name(args...)` after `import pkg.name`
 *  - property     `<get-x>/<set-x>` spelled as property access
 *  - suspend      a suspend function VALUE (body_N) called through the raw Function-with-Continuation
 *                 shape via ExtTable.suspendBridge — the kotlin.coroutines.intrinsics contract
 *                 KClosure relies on.
 *  - ctor         `Owner(args...)`
 *
 * Skipped (falls to hand-written tiers or a loud runtime error): kotlin.internal.ir (intrinsics tier),
 * the nativeInline closure family, hand-table quirk keys, member extensions (v0), kind=field,
 * static members, enumentry (v0), suspend with vararg (v0), and everything owned by a user KIR
 * module (its decls are resolved in the VM — a wrapper would cast receivers to the module's ABI
 * klib class and construct the wrong twin).
 */
object KodeeGlueGenerator {

    /** One `(ext ...)` declaration of a KIR dump. */
    private data class ExtDecl(
        val id: String?,
        val kind: String,
        val owner: String,
        val name: String,
        val params: List<String>,
        val varargIndex: Int?,
        val ret: String,
        val recv: String?,
        val flags: Set<String>,
        val static: Boolean,
        /** kind=class flavor marker (object=1|0 on the ext line): object-kind classes
         *  (object declarations, companions, Unit) are VALUE expressions, every other
         *  class-like declaration (plain classes, Metas, interfaces/protocols, C structs,
         *  enum classes) is a TYPE. null = marker absent = OLD DUMP: keep the v0 behavior
         *  (regGenObj for every kind=class line — a plain-class reference then fails the
         *  glue build loudly instead of a companion being silently misclassified). */
        val objectKind: Boolean? = null,
        /**
         * Default parameter expressions serialized in the ext line as indexed children
         * (`(default i <flat-expr>)` — emitted by the dumper when it can materialize the
         * declaration's default bodies; see kodee-native/docs/ARCHITECTURE.md §13). The generator
         * does not consume them yet (payloads still lazy-stub on the plugin path) — the
         * field keeps the parser forward-compatible with the enriched ext descriptor.
         */
        val defaults: Map<Int, String> = emptyMap(),
    )

    /** A hand-written default-argument table entry (see [builtinDefaults]). */
    private data class BuiltinDefaults(
        val defaults: Map<Int, String>,
        val blocking: Boolean = false,
        val driver: Boolean = false,
    )

    data class Result(
        /** The complete `GeneratedGlue.kt` text. */
        val glue: String,
        /** Number of emitted wrappers (fun + ctor). */
        val wrapperCount: Int,
        /** key -> human-readable skip reason, for review. */
        val skipped: List<Pair<String, String>>,
        /**
         * Every `ExtTable.regGen` key of the emitted glue — the external FUNCTION/CTOR
         * symbols the generated tier serves. This is the machine-readable symbol surface
         * of a VM binary built from this glue: the hot-push gate diffs fresh dumps against
         * the linked binary's set to catch externals the binary cannot resolve yet.
         */
        val regGenKeys: List<String>,
        /** Every `ExtTable.regGenObj` owner (library OBJECT references) ditto — an object
         *  reference missing from the binary fails at runtime even less loudly than a fun. */
        val regGenObjKeys: List<String>,
        /** Every `ExtTable.regGenClass` key (library CLASS references: plain classes, ObjC
         *  Metas, interfaces/protocols, C structs, enum classes) ditto — the type-test
         *  registry the VM's isExternalInstance consults for external instanceof/cast. */
        val regGenClassKeys: List<String>,
    )

    /**
     * Shape knobs of one glue generation — the cold-link wiring (companion glue):
     *  - [objectName]: the registered-glue object's name. The legacy single-file glue
     *    (build.sh, corpus, samples) and the per-project SLICE use "GeneratedGlue"; a
     *    per-klib COMPANION glue klib gets a unique name (e.g. "GlueUIKit") so several
     *    klibs' glue coexists in the one `kodee.native` package of a linked binary.
     *  - [emitEntry]: emit the binary entry `fun main` — register the glue, then
     *    `bootMain`. True for the legacy glue and the per-project slice; ALWAYS false
     *    for a companion glue klib: the slice's entry is the only one the binary has,
     *    and it inits every companion object before its own glue.
     *  - [klibGlueObjects]: companion-glue object names the entry inits BEFORE this
     *    glue (slice mode only).
     *  - [excludeKeys]: keys already served by companion glue klibs — the slice skips
     *    them (no double registration, no duplicate wrapper code); each shows up in
     *    [Result.skipped] as "companion glue (per-klib)".
     *  - [compilerGlueFirst]: the entry calls `CompilerGlue.registerAll()` FIRST, before
     *    [klibGlueObjects] and this glue — SLICE-WINS priority for the in-compiler glue
     *    rail (kodee-native/docs/ARCHITECTURE.md §5): the compiler glue registers lowest, and the
     *    companion glue and the slice register after and overwrite duplicates. False for
     *    every binary built without the compiler-glue hook (the call would not resolve).
     */
    data class GlueOptions(
        val objectName: String = "GeneratedGlue",
        val emitEntry: Boolean = true,
        val klibGlueObjects: List<String> = emptyList(),
        val excludeKeys: Set<String> = emptySet(),
        val compilerGlueFirst: Boolean = false,
    )

    // ---------------------------------------------------------------- ext parsing

    private val ATTR_KEY_RE_CACHE = HashMap<String, Regex>()

    private fun attrKeyRe(key: String): Regex = ATTR_KEY_RE_CACHE.getOrPut(key) {
        Regex("""\b$key=(?:"([^"]*)"|\[([^\]]*)\]|(\S+))""")
    }

    private fun grabAttr(body: String, key: String): String? {
        val m = attrKeyRe(key).find(body) ?: return null
        return m.groups[1]?.value ?: m.groups[2]?.value ?: m.groups[3]?.value
    }

    /** Comma-split at angle-depth 0 (`Function1<T,R>` keeps its comma). */
    private fun splitParams(raw: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        val cur = StringBuilder()
        for (ch in raw) {
            when (ch) {
                '<' -> depth++
                '>' -> depth--
            }
            if (ch == ',' && depth == 0) {
                out.add(cur.toString().trim())
                cur.setLength(0)
            } else {
                cur.append(ch)
            }
        }
        if (cur.toString().trim().isNotEmpty()) out.add(cur.toString().trim())
        return out
    }

    /** Head-line keys of a dump's own declarations (`(class|object|enum|fun|ctor) #<id> key="..."`). */
    private val DECL_KEY_RE = Regex("""^\((?:class|object|enum|fun|ctor) #\d+ key="([^"]*)""", RegexOption.MULTILINE)

    /**
     * The declaration keys a set of KIR dumps DECLARE (classes, objects, enums, functions,
     * constructors) — the complete ownership surface of those modules, robust against the
     * package not matching the module name.
     */
    private fun declaredKeysOf(dumps: List<Path>): Set<String> = buildSet {
        for (dump in dumps) {
            DECL_KEY_RE.findAll(dump.readText()).forEach { m -> add(m.groups[1]!!.value) }
        }
    }

    /**
     * Parse the ext forms of a dump. Ext lines can be MULTI-LINE: the dumper serializes a
     * declaration's default parameter expressions as indexed `(default i <flat-expr>)`
     * children (see kodee-native/docs/ARCHITECTURE.md §13), which puts the form's closing paren on
     * its own line — so the scan is paren-balanced and quote-aware, not a per-line regex.
     */
    private fun parseExts(path: Path): List<ExtDecl> {
        val text = path.readText()
        val result = ArrayList<ExtDecl>()
        var idx = 0
        while (true) {
            val start = text.indexOf("(ext ", idx)
            if (start < 0) break
            val end = matchingParen(text, start) ?: break
            val body = text.substring(start + 5, end) // after "(ext "
            val params = ArrayList(splitParams(grabAttr(body, "params") ?: ""))
            var varargIndex: Int? = null
            for (i in params.indices) {
                if (params[i].endsWith("...")) {
                    params[i] = params[i].dropLast(3)
                    varargIndex = i
                }
            }
            result.add(ExtDecl(
                id = grabAttr(body, "id"),
                kind = grabAttr(body, "kind") ?: "",
                owner = grabAttr(body, "owner") ?: grabAttr(body, "fq") ?: "",
                name = grabAttr(body, "name") ?: "",
                params = params,
                varargIndex = varargIndex,
                ret = grabAttr(body, "ret") ?: "",
                recv = grabAttr(body, "recv"),
                flags = splitParams(grabAttr(body, "flags") ?: "").toSet(),
                static = grabAttr(body, "static") == "true",
                objectKind = grabAttr(body, "object")?.let { it == "1" },
                defaults = parseExtDefaults(body),
            ))
            idx = end + 1
        }
        return result
    }

    /** `(default i <flat-expr>)` children of an ext body -> param index -> flat expr. */
    private fun parseExtDefaults(body: String): Map<Int, String> {
        val defaults = HashMap<Int, String>()
        var idx = 0
        while (true) {
            val start = body.indexOf("(default ", idx)
            if (start < 0) break
            val end = matchingParen(body, start) ?: break
            val content = body.substring(start + 9, end) // after "(default "
            val space = content.indexOf(' ')
            if (space > 0) {
                val paramIndex = content.substring(0, space).toIntOrNull()
                if (paramIndex != null) defaults[paramIndex] = content.substring(space + 1)
            }
            idx = end + 1
        }
        return defaults
    }

    /** A flat single-line KIR form: `(tag token...)` — for default-expression rendering. */
    private data class FlatForm(val tag: String, val tokens: List<String>)

    /** Parse a flat form; the parens must balance over exactly the whole text. */
    private fun parseFlatForm(text: String): FlatForm? {
        val s = text.trim()
        if (!s.startsWith("(")) return null
        val end = matchingParen(s, 0) ?: return null
        if (end != s.length - 1) return null
        val inner = s.substring(1, s.length - 1)
        val tokens = ArrayList<String>()
        var i = 0
        while (i < inner.length) {
            when (inner[i]) {
                ' ' -> i++
                '(' -> {
                    val e = matchingParen(inner, i) ?: return null
                    tokens.add(inner.substring(i, e + 1))
                    i = e + 1
                }
                '"' -> {
                    var j = i + 1
                    while (j < inner.length) {
                        if (inner[j] == '\\') j++ else if (inner[j] == '"') break
                        j++
                    }
                    if (j >= inner.length) return null
                    tokens.add(inner.substring(i, j + 1))
                    i = j + 1
                }
                else -> {
                    var j = i
                    while (j < inner.length && inner[j] != ' ' && inner[j] != '(') j++
                    tokens.add(inner.substring(i, j))
                    i = j
                }
            }
        }
        val tag = tokens.removeAt(0)
        return FlatForm(tag, tokens)
    }

    /** Index of the ')' closing the form opened at [start], quote- and escape-aware. */
    private fun matchingParen(text: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                when (c) {
                    '\\' -> i++
                    '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return null
    }

    // ---------------------------------------------------------------- type spelling

    private val prims = mapOf(
        "kotlin.Int" to "Int", "kotlin.Long" to "Long", "kotlin.Short" to "Short",
        "kotlin.Byte" to "Byte", "kotlin.Double" to "Double", "kotlin.Float" to "Float",
        "kotlin.Boolean" to "Boolean", "kotlin.Char" to "Char", "kotlin.String" to "String",
        "kotlin.Unit" to "Unit", "kotlin.Any" to "Any", "kotlin.Nothing" to "Nothing",
        "kotlin.IntArray" to "IntArray", "kotlin.LongArray" to "LongArray",
        "kotlin.ShortArray" to "ShortArray", "kotlin.ByteArray" to "ByteArray",
        "kotlin.DoubleArray" to "DoubleArray", "kotlin.FloatArray" to "FloatArray",
        "kotlin.BooleanArray" to "BooleanArray", "kotlin.CharArray" to "CharArray",
    )
    private val typevarRe = Regex("""^[A-Z][A-Za-z0-9_]*$""")
    private val genericRe = Regex("""^(.*?)<(.*)>$""", setOf(RegexOption.DOT_MATCHES_ALL))
    private val suspendFnRe = Regex("""^kotlin\.coroutines\.SuspendFunction(\d+)$""")
    private val functionRe = Regex("""^kotlin\.Function(\d+)$""")

    /** Receiver spellings for member/extension exts whose KIR owner fq carries no generic args. */
    private val receiverSpell = mapOf(
        "androidx.compose.runtime.Updater" to "androidx.compose.runtime.Updater<Any?>",
        "androidx.compose.runtime.MutableState" to "androidx.compose.runtime.MutableState<Any?>",
        "kotlin.collections.MutableList" to "kotlin.collections.MutableList<Any?>",
        // the dump spells generic CLASSES raw too (erased typeargs): pin <Any?> — a star
        // projection would not compile against add/set on the cast receiver
        "kotlin.collections.ArrayList" to "kotlin.collections.ArrayList<Any?>",
        // stdlib types the dump spells RAW (erased typevars): a bare cast does not compile
        "kotlin.collections.List" to "kotlin.collections.List<*>",
        "kotlin.collections.Collection" to "kotlin.collections.Collection<*>",
        "kotlin.collections.Iterable" to "kotlin.collections.Iterable<*>",
        "kotlin.collections.Iterator" to "kotlin.collections.Iterator<*>",
        "kotlin.collections.MutableIterator" to "kotlin.collections.MutableIterator<*>",
        "kotlin.Triple" to "kotlin.Triple<*, *, *>",
        // function types: the value params are pinned (a star projection prohibits invoking),
        // the return stays star (captured to Any?)
        "kotlin.Function0" to "kotlin.Function0<*>",
        "kotlin.Function1" to "kotlin.Function1<Any?, *>",
        "kotlin.Function2" to "kotlin.Function2<Any?, Any?, *>",
        "kotlin.Function3" to "kotlin.Function3<Any?, Any?, Any?, *>",
        "kotlin.Function4" to "kotlin.Function4<Any?, Any?, Any?, Any?, *>",
        "kotlin.Function5" to "kotlin.Function5<Any?, Any?, Any?, Any?, Any?, *>",
    )

    private const val COMPOSER = "androidx.compose.runtime.Composer"
    private val composableTail = listOf("androidx.compose.runtime.Composer?", "kotlin.Int")

    /**
     * How many trailing params of a composable ext are the plugin's own (composer, changed[,
     * default-eligibility mask]) plumbing: 3 when the callee has default arguments, 2 when not,
     * 0 for non-composables. Only compose-touched declarations spell the composer param, so the
     * match is unambiguous.
     */
    private fun composableTailLen(params: List<String>): Int = when {
        params.size >= 3 && params.takeLast(3) ==
                listOf("androidx.compose.runtime.Composer?", "kotlin.Int", "kotlin.Int") -> 3
        params.size >= 2 && params.takeLast(2) == composableTail -> 2
        else -> 0
    }

    /**
     * The source-level cast spelling of a composable-LAMBDA parameter: `kotlin.FunctionN<A0..Ak,
     * Composer, Int, Unit>` with at least ONE real parameter (scoped content like Column's
     * `ColumnScope.() -> Unit`). The zero-arg `Function2<Composer,Int,Unit>` shape stays
     * table-driven — not every such param is composable (e.g. Updater.updateScope).
     */
    private fun composableLambdaSpell(p: String): String? {
        val m = genericRe.matchEntire(p) ?: return null
        val arity = m.groups[1]!!.value.removePrefix("kotlin.Function").toIntOrNull() ?: return null
        if (arity < 3) return null
        val parts = splitParams(m.groups[2]!!.value)
        if (parts.size != arity + 1) return null
        if (parts.takeLast(3) != listOf(COMPOSER, "kotlin.Int", "kotlin.Unit")) return null
        val args = parts.dropLast(3).joinToString(", ") { spell(it) }
        return "($args) -> kotlin.Unit"
    }

    /** Composable-call wrapper EXPRESSIONS (used inside the @Composable trampoline lambda). */
    private val composableWrappers = mapOf(
        "androidx.compose.runtime::ComposeNode(kotlin.Function0<T>,kotlin.Function1<androidx.compose.runtime.Updater<T>,kotlin.Unit>,kotlin.Function2<androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>,androidx.compose.runtime.Composer?,kotlin.Int)" to
                "ComposeNode<kotlin.Any, androidx.compose.runtime.Applier<*>>(" +
                "(({S:0} as Any) as kotlin.Function0<kotlin.Any>), " +
                "(({S:1} as Any) as (androidx.compose.runtime.Updater<kotlin.Any>.() -> kotlin.Unit)), " +
                "(({S:2} as Any) as @Composable () -> Unit))",
        "androidx.compose.runtime::ComposeNode(kotlin.Function0<T>,kotlin.Function1<androidx.compose.runtime.Updater<T>,kotlin.Unit>,androidx.compose.runtime.Composer?,kotlin.Int)" to
                "ComposeNode<kotlin.Any, androidx.compose.runtime.Applier<*>>(" +
                "(({S:0} as Any) as kotlin.Function0<kotlin.Any>), " +
                "(({S:1} as Any) as (androidx.compose.runtime.Updater<kotlin.Any>.() -> kotlin.Unit)))",
    )

    /**
     * The DrawScope draw-family `size` default: compose declares it as
     * `this.size.offsetSize(topLeft)` — the canvas bounds REMAINING from topLeft. All the
     * draw* entries in the defaults table take the receiver at `b + 0` and topLeft at
     * param index 1 (`b + 1 + 1`); topLeft itself may be elided (its own Zero default).
     * Size.Unspecified would be a NaN size — a SILENT no-op, which is how a fully-defaulted
     * background drawRect turns into "no background at all".
     */
    private fun drawSizeDefault(): String {
        val topLeft = "((if (f.slots[b + 1 + 1] === kodee.vm.KMissing || f.slots[b + 1 + 1] === null) " +
                "androidx.compose.ui.geometry.Offset.Companion.Zero else f.slots[b + 1 + 1]) " +
                "as androidx.compose.ui.geometry.Offset)"
        val size = "(f.slots[b + 0] as androidx.compose.ui.graphics.drawscope.DrawScope).size"
        return "androidx.compose.ui.geometry.Size($size.width - $topLeft.x, $size.height - $topLeft.y)"
    }

    /** Which ext params (positions) are COMPOSABLE-LAMBDA values (the ComposableFunctionN marker). */
    private val composableLambdaParams = mapOf(
        "androidx.compose.runtime.Composition::setContent(kotlin.Function2<androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>)" to setOf(0),
        // a project's static shell can take a @Composable root too (plain function, no
        // composer tail of its own): the kodee entry (the KIR main drives the runloop
        // through it) and the plain entry (Swift's @main hosts the returned view controller)
        "infra::runApp(kotlin.Function2<androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>)" to setOf(0),
        "infra::createRootViewController(kotlin.Function2<androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>)" to setOf(0),
    )

    /** `kotlin.coroutines.SuspendFunctionN<...>` -> N (declared params), else null. */
    private fun suspendFnArity(t: String): Int? {
        val bare = if (t.endsWith("?")) t.dropLast(1) else t
        val m = genericRe.matchEntire(bare) ?: return null
        val sm = suspendFnRe.matchEntire(m.groups[1]!!.value) ?: return null
        return sm.groups[1]!!.value.toInt()
    }

    /**
     * KIR type key -> Kotlin cast spelling.
     *
     * star=true: typevars inside generic-CLASS args star-project (satisfies bounds:
     * `EmbeddedServer<*, *>` is a legal cast, `EmbeddedServer<Any?, Any?>` is not).
     * star=false: typevars become `Any?` — for RESULT casts, where the cast must drive generic
     * inference (`emptyList() as List<*>` constrains nothing; `List<Any?>` infers T).
     */
    private fun spell(t: String, star: Boolean = true): String = when {
        t.endsWith("?") -> spell(t.dropLast(1), star) + "?"
        prims.containsKey(t) -> primes(t)
        typevarRe.matches(t) -> "Any?" // type variable
        else -> {
            val m = genericRe.matchEntire(t)
            if (m == null) t // class fq — legal in casts as-is
            else {
                val head = m.groups[1]!!.value
                val args = m.groups[2]!!.value
                val sm = suspendFnRe.matchEntire(head)
                when {
                    sm != null -> {
                        val parts = splitParams(args)
                        val ps = parts.dropLast(1).joinToString(", ") { spell(it, star) }
                        val r = if (parts.isEmpty()) "Unit" else spell(parts.last(), star)
                        "suspend ($ps) -> $r"
                    }
                    functionRe.matchEntire(head) != null -> {
                        val arity = functionRe.matchEntire(head)!!.groups[1]!!.value.toInt()
                        // spell args EXACTLY (concrete args like Routing stay Routing: a plain
                        // Function1<Routing, Unit> is assignable where a receiver-form
                        // Routing.() -> Unit is expected; Function1<Any?, Any?> is NOT)
                        "kotlin.Function$arity<" + splitParams(args).joinToString(", ") { spell(it, star) } + ">"
                    }
                    head == "kotlin.Array" -> "Array<" + spell(args, star) + ">"
                    else -> // generic CLASS: typevar args -> star projection (or Any? for result casts)
                        "$head<" + splitParams(args).joinToString(", ") { p ->
                            if (typevarRe.matches(p)) (if (star) "*" else "Any?") else spell(p, star)
                        } + ">"
                }
            }
        }
    }

    private fun primes(t: String): String = prims[t]!!

    /**
     * A receiverSpell entry usable as a CONSTRUCTOR call spelling: star projections are legal
     * in casts but not in type arguments of calls, so only entries with explicit type args
     * qualify (`kotlin.collections.ArrayList<Any?>()` — a raw `ArrayList()` cannot infer E).
     * Starred entries (`Triple<*, *, *>`) and unknown owners stay bare and infer from the
     * constructor's own value arguments (`Triple(a, b, c)`).
     */
    private fun ctorSpell(owner: String): String {
        val pinned = receiverSpell[owner]
        return if (pinned != null && !pinned.contains('*')) pinned else spell(owner)
    }

    /** Last path segment starts uppercase => class; else package. */
    private fun isClassOwner(owner: String): Boolean =
        owner.isNotEmpty() && owner.substringAfterLast('.').take(1).firstOrNull()?.isUpperCase() == true

    // ---------------------------------------------------------------- skip rules

    private val intrinsicOwners = setOf("kotlin.internal.ir")
    private val nativeInline = setOf(
        "kotlin" to "let", "kotlin" to "run", "kotlin" to "with", "kotlin" to "also",
        "kotlin" to "apply", "kotlin" to "takeIf", "kotlin" to "takeUnless",
        "kotlin" to "repeat", "kotlin.collections" to "forEach", "kotlin.collections" to "onEach",
    )
    private val quirks = setOf(
        "kotlin.collections" to "sortedBy", "kotlin.collections" to "sortedByDescending",
        "kotlin.collections" to "withIndex", "kotlin.collections" to "joinToString",
        "AssertionsKt" to "isAssertionThrowingErrorEnabled",
        "AssertionsKt" to "isAssertionArgumentEvaluationEnabled",
    )

    /** Hand-written wrapper expressions for declarations whose generic inference cannot be derived
     * from the erased signature. Placeholders: `{S:i}` raw slot read for param i (pre-declared as
     * val sN), `{ARG:i}` the computed argument expression, `{RECV}` the receiver expression. */
    private val builtinWrappers = mapOf(
        "io.ktor.server.engine::embeddedServer(io.ktor.server.engine.ApplicationEngineFactory<TEngine,TConfiguration>,kotlin.Int,kotlin.String,kotlin.collections.List<kotlin.String>,kotlin.coroutines.SuspendFunction1<io.ktor.server.application.Application,kotlin.Unit>)" to
                // the factory param is the CIO OBJECT (kind=class ext in the same dump); casting it
                // to the concrete type makes TEngine/TConfiguration inferrable. A non-CIO engine
                // factory would CCE here — loud, extend the table then.
                "io.ktor.server.engine.embeddedServer(({S:0} as io.ktor.server.cio.CIO), {ARG:1}, {ARG:2}, {ARG:3}, {ARG:4})",
        // konanc lowers ULong bit plumbing to reads of the internal `data` Long — the public
        // equivalent is toLong() (same value, same every platform)
        "kotlin.ULong::<get-data>()" to "{RECV}.toLong()",
    )

    /**
     * Hand-written CONSTRUCTOR expressions for value classes whose IR construction is spelled
     * through an internal constructor the glue cannot call. Placeholders: `{S:i}` raw slot read.
     */
    private val builtinCtorWrappers = mapOf(
        // BasicText's default `overflow = TextOverflow.Clip` materializes in the IR as the
        // internal value-class constructor call with the constant 0 (Clip's backing int). Only
        // Clip crosses this wrapper so far — loud on anything else; extend when an app uses
        // another overflow value. (ctor exts carry no name attr — the key's name part is empty)
        "androidx.compose.ui.text.style.TextOverflow::(kotlin.Int)" to
                "if (({S:0} as Int) == 0) androidx.compose.ui.text.style.TextOverflow.Companion.Clip " +
                "else error(\"kodee glue: only TextOverflow.Clip is constructible (got {S:0})\")",
    )

    /** Default-argument expressions for declarations whose defaults konanc compiles as (nop)/KMissing
     * slots at the call site (the ext signature keeps the FULL declaration). `blocking` = the
     * library call parks the native thread waiting for other coroutines -> the wrapper must release
     * the interpreter gate around it (GlueGate.without). */
    private val builtinDefaults = mapOf(
        "kotlinx.coroutines::runBlocking(kotlin.coroutines.CoroutineContext,kotlin.coroutines.SuspendFunction1<kotlinx.coroutines.CoroutineScope,T>)" to
                BuiltinDefaults(
                    defaults = mapOf(0 to "kotlin.coroutines.EmptyCoroutineContext"),
                    blocking = true,
                    driver = true, // also install the suspend-main driver (real runBlocking)
                ),
        "kotlinx.coroutines::launch(kotlin.coroutines.CoroutineContext,kotlinx.coroutines.CoroutineStart,kotlin.coroutines.SuspendFunction1<kotlinx.coroutines.CoroutineScope,kotlin.Unit>) RECV:kotlinx.coroutines.CoroutineScope" to
                BuiltinDefaults(
                    defaults = mapOf(
                        0 to "kotlin.coroutines.EmptyCoroutineContext",
                        1 to "kotlinx.coroutines.CoroutineStart.DEFAULT",
                    ),
                ),
        // start(wait = true) parks the main thread FOR THE PROCESS LIFETIME — the wrapper must
        // release the interpreter gate around it or every request handler chain (which needs the
        // gate, on engine threads) deadlocks.
        "io.ktor.server.engine.EmbeddedServer::start(kotlin.Boolean)" to BuiltinDefaults(defaults = emptyMap(), blocking = true),
        // mutableStateOf(value) — the default SnapshotMutationPolicy param arrives as a KMissing
        // slot (konanc dumps defaults as (nop))
        "androidx.compose.runtime::mutableStateOf(T,androidx.compose.runtime.SnapshotMutationPolicy<T>)" to
                BuiltinDefaults(defaults = mapOf(1 to "androidx.compose.runtime.structuralEqualityPolicy<kotlin.Any?>()")),
        // COMPOSABLE functions with default arguments: the compose plugin widens defaulted
        // params to nullable and passes null at the call site when the default is elided —
        // the glue calls the source-level declaration, so it must fill the defaults itself.
        // (Params the source declares nullable stay nullable and need no entry.)
        "androidx.compose.foundation.layout::Column(androidx.compose.ui.Modifier?,androidx.compose.foundation.layout.Arrangement.Vertical?,androidx.compose.ui.Alignment.Horizontal?,kotlin.Function3<androidx.compose.foundation.layout.ColumnScope,androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>,androidx.compose.runtime.Composer?,kotlin.Int,kotlin.Int)" to
                BuiltinDefaults(defaults = mapOf(
                    0 to "androidx.compose.ui.Modifier",
                    1 to "androidx.compose.foundation.layout.Arrangement.Top",
                    2 to "androidx.compose.ui.Alignment.Start",
                )),
        "androidx.compose.foundation.layout::Row(androidx.compose.ui.Modifier?,androidx.compose.foundation.layout.Arrangement.Horizontal?,androidx.compose.ui.Alignment.Vertical?,kotlin.Function3<androidx.compose.foundation.layout.RowScope,androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>,androidx.compose.runtime.Composer?,kotlin.Int,kotlin.Int)" to
                BuiltinDefaults(defaults = mapOf(
                    0 to "androidx.compose.ui.Modifier",
                    1 to "androidx.compose.foundation.layout.Arrangement.Start",
                    // Row's verticalAlignment default is the companion val Alignment.Top
                    // (a Vertical) — `Alignment.Vertical.Top` does not resolve through an FQ chain
                    2 to "androidx.compose.ui.Alignment.Top",
                )),
        "androidx.compose.foundation.layout::Box(androidx.compose.ui.Modifier?,androidx.compose.ui.Alignment?,kotlin.Boolean,kotlin.Function3<androidx.compose.foundation.layout.BoxScope,androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>,androidx.compose.runtime.Composer?,kotlin.Int,kotlin.Int)" to
                BuiltinDefaults(defaults = mapOf(
                    0 to "androidx.compose.ui.Modifier",
                    1 to "androidx.compose.ui.Alignment.Center",
                )),
        "androidx.compose.foundation.text::BasicText(kotlin.String,androidx.compose.ui.Modifier?,androidx.compose.ui.text.TextStyle?,kotlin.Function1<androidx.compose.ui.text.TextLayoutResult,kotlin.Unit>?,androidx.compose.ui.text.style.TextOverflow,kotlin.Boolean,kotlin.Int,kotlin.Int,androidx.compose.ui.graphics.ColorProducer?,androidx.compose.foundation.text.TextAutoSize?,androidx.compose.runtime.Composer?,kotlin.Int,kotlin.Int)" to
                BuiltinDefaults(defaults = mapOf(
                    1 to "androidx.compose.ui.Modifier",
                    2 to "androidx.compose.ui.text.TextStyle.Companion.Default",
                    3 to "null",
                    4 to "androidx.compose.ui.text.style.TextOverflow.Companion.Clip",
                    5 to "true",
                    6 to "kotlin.Int.Companion.MAX_VALUE",
                    7 to "1",
                    8 to "null",
                    9 to "null",
                )),
        // ---- defaulted PLAIN functions: konanc dumps elided args as (nop)=KMissing slots; the
        // glue must fill the source-level default or the wrapper declines. Receiver-dependent
        // defaults reference the receiver slot (b + 0) directly.
        "androidx.compose.foundation.layout::fillMaxSize(kotlin.Float) RECV:androidx.compose.ui.Modifier" to
                BuiltinDefaults(defaults = mapOf(0 to "1.0f")),
        "androidx.compose.foundation.layout::fillMaxWidth(kotlin.Float) RECV:androidx.compose.ui.Modifier" to
                BuiltinDefaults(defaults = mapOf(0 to "1.0f")),
        "androidx.compose.foundation::background(androidx.compose.ui.graphics.Brush,androidx.compose.ui.graphics.Shape,kotlin.Float) RECV:androidx.compose.ui.Modifier" to
                BuiltinDefaults(defaults = mapOf(
                    1 to "androidx.compose.ui.graphics.RectangleShape",
                    2 to "1.0f",
                )),
        "androidx.compose.foundation::background(androidx.compose.ui.graphics.Color,androidx.compose.ui.graphics.Shape) RECV:androidx.compose.ui.Modifier" to
                BuiltinDefaults(defaults = mapOf(1 to "androidx.compose.ui.graphics.RectangleShape")),
        "androidx.compose.ui.graphics::Color(kotlin.Float,kotlin.Float,kotlin.Float,kotlin.Float,androidx.compose.ui.graphics.colorspace.ColorSpace)" to
                BuiltinDefaults(defaults = mapOf(
                    4 to "androidx.compose.ui.graphics.colorspace.ColorSpaces.Srgb",
                )),
        "androidx.compose.ui.graphics.Color::copy(kotlin.Float,kotlin.Float,kotlin.Float,kotlin.Float)" to
                BuiltinDefaults(defaults = mapOf(
                    0 to "(f.slots[b + 0] as androidx.compose.ui.graphics.Color).red",
                    1 to "(f.slots[b + 0] as androidx.compose.ui.graphics.Color).green",
                    2 to "(f.slots[b + 0] as androidx.compose.ui.graphics.Color).blue",
                    3 to "(f.slots[b + 0] as androidx.compose.ui.graphics.Color).alpha",
                )),
        "androidx.compose.ui.graphics.Brush.Companion::linearGradient(kotlin.collections.List<androidx.compose.ui.graphics.Color>,androidx.compose.ui.geometry.Offset,androidx.compose.ui.geometry.Offset,androidx.compose.ui.graphics.TileMode)" to
                BuiltinDefaults(defaults = mapOf(
                    1 to "androidx.compose.ui.geometry.Offset.Companion.Zero",
                    2 to "androidx.compose.ui.geometry.Offset.Companion.Infinite",
                    3 to "androidx.compose.ui.graphics.TileMode.Companion.Clamp",
                )),
        "androidx.compose.ui.graphics.Brush.Companion::radialGradient(kotlin.collections.List<androidx.compose.ui.graphics.Color>,androidx.compose.ui.geometry.Offset,kotlin.Float,androidx.compose.ui.graphics.TileMode)" to
                BuiltinDefaults(defaults = mapOf(
                    1 to "androidx.compose.ui.geometry.Offset.Companion.Zero",
                    2 to "kotlin.Float.Companion.POSITIVE_INFINITY",
                    3 to "androidx.compose.ui.graphics.TileMode.Companion.Clamp",
                )),
        "androidx.compose.ui.graphics.Brush.Companion::verticalGradient(kotlin.collections.List<androidx.compose.ui.graphics.Color>,kotlin.Float,kotlin.Float,androidx.compose.ui.graphics.TileMode)" to
                BuiltinDefaults(defaults = mapOf(
                    1 to "0.0f",
                    2 to "kotlin.Float.Companion.POSITIVE_INFINITY",
                    3 to "androidx.compose.ui.graphics.TileMode.Companion.Clamp",
                )),
        // DrawScope drawing functions: alpha/style/colorFilter/blendMode (and the geometry
        // defaults) are elided at almost every call site. The `size` default is compose's
        // `this.size.offsetSize(topLeft)` — the remaining canvas bounds from topLeft — NOT
        // Size.Unspecified: a NaN size is a SILENT no-op (the full-canvas background rect is
        // exactly such a call site).
        "androidx.compose.ui.graphics.drawscope.DrawScope::drawOval(androidx.compose.ui.graphics.Color,androidx.compose.ui.geometry.Offset,androidx.compose.ui.geometry.Size,kotlin.Float,androidx.compose.ui.graphics.drawscope.DrawStyle,androidx.compose.ui.graphics.ColorFilter?,androidx.compose.ui.graphics.BlendMode)" to
                BuiltinDefaults(defaults = mapOf(
                    1 to "androidx.compose.ui.geometry.Offset.Companion.Zero",
                    2 to drawSizeDefault(),
                    3 to "1.0f",
                    4 to "androidx.compose.ui.graphics.drawscope.Fill",
                    5 to "null",
                    6 to "androidx.compose.ui.graphics.drawscope.DrawScope.Companion.DefaultBlendMode",
                )),
        "androidx.compose.ui.graphics.drawscope.DrawScope::drawRect(androidx.compose.ui.graphics.Color,androidx.compose.ui.geometry.Offset,androidx.compose.ui.geometry.Size,kotlin.Float,androidx.compose.ui.graphics.drawscope.DrawStyle,androidx.compose.ui.graphics.ColorFilter?,androidx.compose.ui.graphics.BlendMode)" to
                BuiltinDefaults(defaults = mapOf(
                    1 to "androidx.compose.ui.geometry.Offset.Companion.Zero",
                    2 to drawSizeDefault(),
                    3 to "1.0f",
                    4 to "androidx.compose.ui.graphics.drawscope.Fill",
                    5 to "null",
                    6 to "androidx.compose.ui.graphics.drawscope.DrawScope.Companion.DefaultBlendMode",
                )),
        "androidx.compose.ui.graphics.drawscope.DrawScope::drawRoundRect(androidx.compose.ui.graphics.Brush,androidx.compose.ui.geometry.Offset,androidx.compose.ui.geometry.Size,androidx.compose.ui.geometry.CornerRadius,kotlin.Float,androidx.compose.ui.graphics.drawscope.DrawStyle,androidx.compose.ui.graphics.ColorFilter?,androidx.compose.ui.graphics.BlendMode)" to
                BuiltinDefaults(defaults = mapOf(
                    1 to "androidx.compose.ui.geometry.Offset.Companion.Zero",
                    2 to drawSizeDefault(),
                    3 to "androidx.compose.ui.geometry.CornerRadius.Companion.Zero",
                    4 to "1.0f",
                    5 to "androidx.compose.ui.graphics.drawscope.Fill",
                    6 to "null",
                    7 to "androidx.compose.ui.graphics.drawscope.DrawScope.Companion.DefaultBlendMode",
                )),
        "androidx.compose.ui.graphics.drawscope.DrawScope::drawRoundRect(androidx.compose.ui.graphics.Color,androidx.compose.ui.geometry.Offset,androidx.compose.ui.geometry.Size,androidx.compose.ui.geometry.CornerRadius,androidx.compose.ui.graphics.drawscope.DrawStyle,kotlin.Float,androidx.compose.ui.graphics.ColorFilter?,androidx.compose.ui.graphics.BlendMode)" to
                BuiltinDefaults(defaults = mapOf(
                    1 to "androidx.compose.ui.geometry.Offset.Companion.Zero",
                    2 to drawSizeDefault(),
                    3 to "androidx.compose.ui.geometry.CornerRadius.Companion.Zero",
                    4 to "androidx.compose.ui.graphics.drawscope.Fill",
                    5 to "1.0f",
                    6 to "null",
                    7 to "androidx.compose.ui.graphics.drawscope.DrawScope.Companion.DefaultBlendMode",
                )),
        "androidx.compose.ui.graphics.drawscope.DrawScope::drawCircle(androidx.compose.ui.graphics.Brush,kotlin.Float,androidx.compose.ui.geometry.Offset,kotlin.Float,androidx.compose.ui.graphics.drawscope.DrawStyle,androidx.compose.ui.graphics.ColorFilter?,androidx.compose.ui.graphics.BlendMode)" to
                BuiltinDefaults(defaults = mapOf(
                    1 to "(f.slots[b + 0] as androidx.compose.ui.graphics.drawscope.DrawScope).size.minDimension / 2",
                    2 to "(f.slots[b + 0] as androidx.compose.ui.graphics.drawscope.DrawScope).center",
                    3 to "1.0f",
                    4 to "androidx.compose.ui.graphics.drawscope.Fill",
                    5 to "null",
                    6 to "androidx.compose.ui.graphics.drawscope.DrawScope.Companion.DefaultBlendMode",
                )),
        // drawPath: no geometry defaults (the path carries its own), only the elided
        // alpha/style/colorFilter/blendMode tail — same values as the drawRect family
        "androidx.compose.ui.graphics.drawscope.DrawScope::drawPath(androidx.compose.ui.graphics.Path,androidx.compose.ui.graphics.Color,kotlin.Float,androidx.compose.ui.graphics.drawscope.DrawStyle,androidx.compose.ui.graphics.ColorFilter?,androidx.compose.ui.graphics.BlendMode)" to
                BuiltinDefaults(defaults = mapOf(
                    2 to "1.0f",
                    3 to "androidx.compose.ui.graphics.drawscope.Fill",
                    4 to "null",
                    5 to "androidx.compose.ui.graphics.drawscope.DrawScope.Companion.DefaultBlendMode",
                )),
        // PathParser.toPath(target: Path = Path()): the defaulted target is a FRESH Path()
        "androidx.compose.ui.graphics.vector.PathParser::toPath(androidx.compose.ui.graphics.Path)" to
                BuiltinDefaults(defaults = mapOf(0 to "androidx.compose.ui.graphics.Path()")),
        // ---- defaulted CONSTRUCTORS: the TextStyle constructor takes 24 params, 20 of them
        // defaulted; the dump spells the nullable ones nullable — casting a KMissing object to
        // a nullable type still throws, so every elided param needs an entry
        "androidx.compose.ui.text.TextStyle::(androidx.compose.ui.graphics.Color,androidx.compose.ui.unit.TextUnit,androidx.compose.ui.text.font.FontWeight?,androidx.compose.ui.text.font.FontStyle?,androidx.compose.ui.text.font.FontSynthesis?,androidx.compose.ui.text.font.FontFamily?,kotlin.String?,androidx.compose.ui.unit.TextUnit,androidx.compose.ui.text.style.BaselineShift?,androidx.compose.ui.text.style.TextGeometricTransform?,androidx.compose.ui.text.intl.LocaleList?,androidx.compose.ui.graphics.Color,androidx.compose.ui.text.style.TextDecoration?,androidx.compose.ui.graphics.Shadow?,androidx.compose.ui.graphics.drawscope.DrawStyle?,androidx.compose.ui.text.style.TextAlign,androidx.compose.ui.text.style.TextDirection,androidx.compose.ui.unit.TextUnit,androidx.compose.ui.text.style.TextIndent?,androidx.compose.ui.text.PlatformTextStyle?,androidx.compose.ui.text.style.LineHeightStyle?,androidx.compose.ui.text.style.LineBreak,androidx.compose.ui.text.style.Hyphens,androidx.compose.ui.text.style.TextMotion?)" to
                BuiltinDefaults(defaults = mapOf(
                    0 to "androidx.compose.ui.graphics.Color.Companion.Unspecified",
                    1 to "androidx.compose.ui.unit.TextUnit.Companion.Unspecified",
                    2 to "null",
                    3 to "null",
                    4 to "null",
                    5 to "null",
                    6 to "null",
                    7 to "androidx.compose.ui.unit.TextUnit.Companion.Unspecified",
                    8 to "null",
                    9 to "null",
                    10 to "null",
                    11 to "androidx.compose.ui.graphics.Color.Companion.Unspecified",
                    12 to "null",
                    13 to "null",
                    14 to "null",
                    15 to "androidx.compose.ui.text.style.TextAlign.Companion.Unspecified",
                    16 to "androidx.compose.ui.text.style.TextDirection.Companion.Unspecified",
                    17 to "androidx.compose.ui.unit.TextUnit.Companion.Unspecified",
                    18 to "null",
                    19 to "null",
                    20 to "null",
                    21 to "androidx.compose.ui.text.style.LineBreak.Companion.Unspecified",
                    22 to "androidx.compose.ui.text.style.Hyphens.Companion.Unspecified",
                    23 to "null",
                )),
    )

    private fun skipReason(e: ExtDecl, userModules: Set<String>, userOwnedKeys: Set<String>): String? {
        if (userModules.any { m -> e.owner == m || e.owner.startsWith("$m.") }) {
            return "user KIR module (resolved in-VM)"
        }
        if (e.owner in userOwnedKeys) {
            // the package does not have to match the module name (e.g. module `palette`,
            // package `ui.palette`): every declaration a user dump declares resolves in-VM
            return "user KIR decl (resolved in-VM)"
        }
        if (e.owner in intrinsicOwners) return "intrinsics tier"
        if (e.owner to e.name in nativeInline) return "nativeInline family (in-chain closures)"
        if (e.owner to e.name in quirks) return "hand-written quirk"
        if (e.kind == "field") return "kind=field (v0)"
        if (e.static) return "static member (v0)"
        if (e.kind == "enumentry") return "enumentry (v0)"
        if (e.kind == "fun" || e.kind == "ctor") {
            if (e.recv != null && isClassOwner(e.owner)) return "member extension (v0)"
            if ("suspend" in e.flags && e.varargIndex != null) return "suspend+vararg (v0)"
            return null
        }
        if (e.kind == "class") return null // object reference — emit_object
        return "kind=${e.kind} (v0)"
    }

    // ---------------------------------------------------------------- generation

    private class Gen {
        /** ext id -> declaration, for rendering default-expression references. */
        private var extById: Map<String, ExtDecl> = emptyMap()

        val wrappers = ArrayList<String>()
        val regs = ArrayList<String>()
        val regGenKeys = ArrayList<String>()
        val regGenObjKeys = ArrayList<String>()
        val regGenClassKeys = ArrayList<String>()
        val imports = HashMap<String, String>() // simple name -> package (collision-checked)
        val skipped = ArrayList<Pair<String, String>>()
        var n = 0
        var armGate = false
        var driver = false
        var needsCompose = false
        val objects = HashSet<String>()
        val classes = HashSet<String>()

        /** Register a generated wrapper under its key (and remember the key: the hot-push
         *  gate diffs these against the running binary's linked set). */
        fun regGen(key: String, fid: Int) {
            regGenKeys.add(key)
            regs.add("        ExtTable.regGen(\"$key\") { k, f, b, n, dst -> g_$fid(k, f, b, n, dst) }")
        }

        /** Register a library OBJECT reference (kind=class ext) under its owner fq. */
        fun regGenObj(owner: String) {
            regGenObjKeys.add(owner)
            regs.add("        ExtTable.regGenObj(\"$owner\") { $owner }")
        }

        /** Register a library CLASS reference (kind=class ext, object=0) under its fq: a
         *  compiled type-test lambda the VM's isExternalInstance consults for external
         *  instanceof/cast. NOT a KClass — on Kotlin/Native KClass.isInstance answers false
         *  for ObjC classes (KClassUnsupportedImpl) and throws for ObjC protocols; the
         *  compiled `is` rides konanc's own lowering (exact isKindOfClass/conformsToProtocol). */
        fun regGenClass(key: String) {
            regGenClassKeys.add(key)
            regs.add("        ExtTable.regGenClass(\"$key\") { v -> v is $key }")
        }

        /** The ext key MUST agree with kodee-native ExtTable.key: owner::name(params) plus the
         *  receiver type for top-level extensions — same name + params with different receivers
         *  are different overloads (Int.until(Byte) vs Long.until(Byte); Interop.resolutionKey
         *  carries the same ` RECV:<type>` suffix). Members carry no suffix (the class owner
         *  already disambiguates them). */
        fun key(e: ExtDecl) =
            "${e.owner}::${e.name}(${e.params.joinToString(",")})" + (e.recv?.let { " RECV:$it" } ?: "")

        fun addImport(name: String, pkg: String) {
            val existing = imports[name]
            check(existing == null || existing == pkg) {
                "kgen: import collision on '$name' ($existing vs $pkg)"
            }
            imports[name] = pkg
        }

        /**
         * Render the ext line's serialized default expressions (the (default i ...) children)
         * to Kotlin source. v1 shapes: constants, object references, package-level function
         * calls and constructor calls with recursively renderable arguments. Anything else
         * drops the entry — the param falls back to the hand tables or the wrapper's decline
         * (receiver/param-relative defaults are filtered out by the dumper by design).
         */
        private fun renderExtDefaults(e: ExtDecl): Map<Int, String> =
            e.defaults.mapNotNull { entry ->
                renderDefaultExpr(entry.value)?.let { entry.key to it }
            }.toMap()

        private fun renderDefaultExpr(flat: String): String? = renderFlatForm(parseFlatForm(flat) ?: return null)

        private fun renderFlatForm(f: FlatForm): String? = when (f.tag) {
            "const" -> {
                val kind = f.tokens.firstOrNull() ?: return null
                val lit = f.tokens.drop(1).joinToString(" ")
                when (kind) {
                    "string", "int", "long", "short", "byte", "float", "double", "boolean", "char", "null" -> lit
                    else -> null
                }
            }
            "getobject" -> {
                val ext = extByRef(f.tokens.singleOrNull() ?: return null) ?: return null
                if (ext.kind != "class") return null
                ext.owner // the object's fq — a valid Kotlin reference expression
            }
            "call" -> {
                // (call kind=... @N <args>...) — package-owner top-level calls only
                val ext = extByRef(f.tokens.getOrNull(1) ?: return null) ?: return null
                if (ext.kind != "fun" || isClassOwner(ext.owner)) return null
                addImport(ext.name, ext.owner)
                val args = f.tokens.drop(2).map { renderFlatForm(parseFlatForm(it) ?: return null) ?: return null }
                "${ext.name}(${args.joinToString(", ")})"
            }
            "new" -> {
                val ext = extByRef(f.tokens.getOrNull(0) ?: return null) ?: return null
                if (ext.kind != "ctor") return null
                val args = f.tokens.drop(1).map { renderFlatForm(parseFlatForm(it) ?: return null) ?: return null }
                "${ext.owner}(${args.joinToString(", ")})"
            }
            else -> null
        }

        private fun extByRef(refToken: String): ExtDecl? {
            if (!refToken.startsWith("@")) return null
            return extById[refToken.substring(1)]
        }

        /** Simple name for a top-level declaration (with import), or null if the owner is a class. */
        fun shortFor(e: ExtDecl): String? {
            if (isClassOwner(e.owner)) return null
            val name = e.name
            val base = if (name.startsWith("<get-") || name.startsWith("<set-")) name.substring(5, name.length - 1) else name
            addImport(base, e.owner)
            return base
        }

        fun emitFun(e: ExtDecl) {
            val k = key(e)
            val name = e.name
            val suspend = "suspend" in e.flags
            val prop: String? = if (name.startsWith("<get-") || name.startsWith("<set-")) name.substring(5, name.length - 1) else null
            var setter = false
            val builtin = if (e.kind == "fun") builtinDefaults[k] else null
            // hand table first (receiver-relative entries), then the ext line's serialized defaults
            val defaults: Map<Int, String> = builtin?.defaults ?: renderExtDefaults(e)
            if (e.owner == "kotlinx.coroutines") armGate = true

            if (suspend && defaults.isNotEmpty()) {
                skipped.add(k to "builtin defaults + suspend (v0)")
                return
            }

            n += 1
            val fid = n
            val hasRecv = e.recv != null || isClassOwner(e.owner)
            val recvType = e.recv ?: e.owner
            // receiver cast spelling: a GENERIC class owner cannot be cast raw
            // (EmbeddedServer<*, *> is legal, EmbeddedServer is not) — derive from
            // the ret when its head matches the owner
            var recvCast = spell(recvType)
            if (recvType in receiverSpell) recvCast = receiverSpell[recvType]!!
            if (e.ret.isNotEmpty()) {
                val m = genericRe.matchEntire(e.ret)
                if (m != null && m.groups[1]!!.value == recvType) recvCast = spell(e.ret)
            }
            val pbase = if (hasRecv) "b + 1" else "b"

            // composable plumbing tail (composer, changed[, defaults mask]): dropped from the
            // source-level call — the composer slot still drives the trampoline below
            val tailLen = if (prop == null && e.kind == "fun" && !suspend) composableTailLen(e.params) else 0
            val composable = tailLen > 0 ||
                    (prop == null && e.kind == "fun" && !suspend && e.owner == COMPOSER && e.name == "cache")

            // call target pieces
            var target: String
            if (hasRecv) {
                target = if (prop == null) name else prop
                val short = if (e.recv != null) shortFor(e) else name
                if (e.recv != null && prop == null) target = short ?: name
            } else {
                val short = shortFor(e)
                if (short == null) {
                    skipped.add(k to "top-level but no import")
                    return
                }
                target = short
            }

            // slot argument expressions: plain cast, vararg spread, default synthesis
            // (builtin table), or a suspend-function TRAMPOLINE
            val slotArgs = ArrayList<String>()
            val preStmts = ArrayList<String>()
            for (i in e.params.indices) {
                val p = e.params[i]
                when {
                    i == e.varargIndex -> {
                        if (p.startsWith("kotlin.Array<")) {
                            slotArgs.add("*kodee.native.ExtTable.glueVarargs(f.slots[$pbase + $i]).toTypedArray()")
                        } else {
                            skipped.add(k to "primitive vararg (v0)")
                            return
                        }
                    }
                    suspendFnArity(p) != null -> {
                        // KN CHECKS casts to suspend function types against the SuspendFunctionN
                        // marker, and a source class cannot mix the suspend marker with
                        // non-suspend supertypes (KClosure) — so the closure crosses as the RAW
                        // CPS shape (FunctionN+1 with the trailing Continuation) and the glue
                        // wraps it in a REAL suspend lambda typed EXACTLY like the declared param
                        // (return type included: Any? is not a subtype of Unit). The library
                        // drives the trampoline; the trampoline invokes the KClosure with its own
                        // continuation.
                        val arity = suspendFnArity(p)!!
                        val raw = "r$i"
                        val tr = "t$i"
                        val lps = (0 until arity).joinToString(", ") { j -> "b$j" }
                        val anyList = (0 until arity + 2).joinToString(", ") { "kotlin.Any?" }
                        preStmts.add("    val $raw = f.slots[$pbase + $i]")
                        preStmts.add(
                            "    val $tr: ${spell(p)} = { $lps ->\n" +
                                    "        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<kotlin.Any?> { c ->\n" +
                                    "            ($raw as kotlin.Function${arity + 1}<$anyList>).invoke($lps, c)\n" +
                                    "        }\n" +
                                    "    }",
                        )
                        slotArgs.add(tr)
                    }
                    defaults.containsKey(i) -> {
                        // KMissing = konanc's (nop) default marker; null = an unresolvable
                        // object ref (e.g. Dispatchers.Default with no object glue yet), and —
                        // for COMPOSABLE callees — an ELIDED default argument. The compose
                        // transform materializes elided composable params as the TYPE NEUTRAL
                        // (null for objects — while object-typed defaults like TextOverflow.Clip
                        // are materialized INLINE as their real value — 0 for Int, false for
                        // Boolean) and does NOT pass the elision mask in the dump, so the
                        // neutral IS the elision marker: substitute on it. star=false: the
                        // synthesized default must SATISFY the declared type's inference
                        // (SnapshotMutationPolicy<*> leaves T dangling; <Any?> pins it).
                        val defaultIsNull = defaults[i] == "null"
                        // the dump widens SOURCE-non-null defaulted params to nullable; a
                        // non-null default expression casts non-null, a null default keeps it
                        val defaultCast = if (tailLen > 0 && !defaultIsNull) spell(p, star = false).removeSuffix("?") else spell(p, star = false)
                        val neutralCheck = if (tailLen > 0) {
                            when {
                                p == "kotlin.Int" -> " || f.slots[$pbase + $i] == 0"
                                p == "kotlin.Boolean" -> " || f.slots[$pbase + $i] == false"
                                p == "kotlin.Float" -> " || f.slots[$pbase + $i] == 0.0f"
                                p == "kotlin.Long" -> " || f.slots[$pbase + $i] == 0L"
                                else -> ""
                            }
                        } else ""
                        slotArgs.add(
                            "((if (f.slots[$pbase + $i] === kodee.vm.KMissing || f.slots[$pbase + $i] === null$neutralCheck) ${defaults[i]} else f.slots[$pbase + $i]) as $defaultCast)",
                        )
                    }
                    p == "kotlin.Function2<androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>" &&
                            composableLambdaParams[k].orEmpty().contains(i) -> {
                        // composable lambda VALUE (setContent's content): the source-level type is
                        // the ComposableFunction0 marker, reachable only via an unchecked cast; at
                        // runtime it erases to Function2 (a KClosure IS one). NOT every
                        // Function2<Composer,Int,Unit> param is composable — updateScope takes a
                        // plain one.
                        needsCompose = true
                        slotArgs.add("((f.slots[$pbase + $i] as Any) as @Composable () -> Unit)")
                    }
                    composable && composableLambdaSpell(p) != null -> {
                        // composable CONTENT lambda with a scope receiver (Column/Row/Box ...):
                        // the KIR closure value crosses as the source-level composable-function
                        // type; compose drives it with its own composer plumbing
                        needsCompose = true
                        slotArgs.add("((f.slots[$pbase + $i] as Any) as @Composable ${composableLambdaSpell(p)!!})")
                    }
                    else -> slotArgs.add("(f.slots[$pbase + $i] as ${spell(p)})")
                }
            }

            if (suspend) {
                // body: suspend function value taking ALL call args (receiver first)
                val allTypes = (if (hasRecv) listOf(spell(recvType)) else emptyList()) +
                        e.params.map { spell(it) }
                val names = allTypes.indices.map { i -> "a$i" }
                val decl = names.indices.joinToString(", ") { i -> "${names[i]}: ${allTypes[i]}" }
                val call = when {
                    prop != null -> {
                        var c = if (hasRecv) "${names[0]}.$target" else target
                        if (name.startsWith("<set-")) c = "$c = ${names[1]}"
                        c
                    }
                    hasRecv -> "${names[0]}.$target(${names.drop(1).joinToString(", ")})"
                    else -> "$target(${names.joinToString(", ")})"
                }
                var ret = if (e.ret.isNotEmpty()) spell(e.ret) else "Any?"
                if (ret == "Nothing") ret = "Any?"
                wrappers.add(
                    "private val body_$fid: suspend ($decl) -> $ret = { ${names.joinToString(", ")} -> $call }\n",
                )
                val rawSig = allTypes + "kotlin.coroutines.Continuation<Any?>"
                val cast = "(body_$fid as (${rawSig.joinToString(", ")}) -> Any?)"
                val rawArgs = ArrayList<String>()
                if (hasRecv) rawArgs.add("(f.slots[b + 0] as $recvCast)")
                rawArgs.addAll(slotArgs)
                rawArgs.add("cont")
                wrappers.add(
                    "private fun g_$fid(k: kodee.vm.Kodee, f: kodee.vm.Frame, b: Int, n: Int, dst: Int): Any? {\n" +
                            preStmts.joinToString("") { it + "\n" } +
                            "    return kodee.native.ExtTable.suspendBridge(f, dst) { cont -> $cast(${rawArgs.joinToString(", ")}) }\n" +
                            "}\n",
                )
            } else {
                // COMPOSABLE library functions (LaunchedEffect, ComposeNode, cache, Column ...)
                // cannot be invoked from plain code — and must not add groups of their own at the
                // crossing. Trampoline (probe-validated): a @Composable lambda literal created
                // OUTSIDE composable context is transformed by the plugin, then raw-invoked with
                // (composer, 1) — the runtime's own invokeComposable convention. The literal's own
                // transform computes the callee's $changed exactly like the golden.
                if (composable) {
                    needsCompose = true
                    val callArgs: List<String>
                    val nReal: Int
                    val composerExpr: String
                    if (tailLen > 0) {
                        callArgs = slotArgs.dropLast(tailLen)
                        nReal = e.params.size - tailLen
                        composerExpr = "(f.slots[$pbase + ${e.params.size - tailLen}] as $COMPOSER)"
                    } else { // composable EXTENSION on Composer: the receiver IS the composer
                        callArgs = slotArgs
                        nReal = e.params.size
                        composerExpr = "(f.slots[b + 0] as $COMPOSER)"
                    }
                    var call: String
                    val template = composableWrappers[k]
                    if (template != null) {
                        for (i in 0 until nReal) preStmts.add("    val s$i = f.slots[$pbase + $i]")
                        call = template
                        for (i in 0 until nReal) call = call.replace("{S:$i}", "s$i")
                    } else if (hasRecv) {
                        call = "(f.slots[b + 0] as $recvCast).$target(${callArgs.joinToString(", ")})"
                    } else {
                        call = "$target(${callArgs.joinToString(", ")})"
                    }
                    // a defaults entry (Column's elided modifier/alignment, BasicText's style, ...)
                    // SYNTHESIZES the KMissing slots — the guard must not decline them
                    val guard = if (defaults.isNotEmpty()) "" else if (e.params.isNotEmpty() || hasRecv) {
                        "    if (kodee.native.ExtTable.hasMissing(f, b, n)) return kodee.native.ExtTable.GlueDeclined\n"
                    } else ""
                    // a VALUE-returning composable (rememberComposableLambda -> ComposableLambda,
                    // remember -> T, cache -> T): the trampoline must return the call's result —
                    // rememberComposableLambda is what the compose transform emits for every
                    // composable trailing lambda captured at a restartable call site, and its
                    // result IS the content the caller hands onward
                    val returnsValue = e.ret.isNotEmpty() && e.ret != "kotlin.Unit" && spell(e.ret) != "Nothing"
                    val trampoline = if (returnsValue) {
                        "    val cOuter: @Composable () -> Any? = { $call }\n" +
                                "    return (cOuter as kotlin.Function2<$COMPOSER, kotlin.Int, kotlin.Any?>).invoke($composerExpr, 1)\n"
                    } else {
                        "    val cOuter: @Composable () -> Unit = { $call }\n" +
                                "    (cOuter as kotlin.Function2<$COMPOSER, kotlin.Int, kotlin.Unit>).invoke($composerExpr, 1)\n" +
                                "    return kotlin.Unit\n"
                    }
                    wrappers.add(
                        "private fun g_$fid(k: kodee.vm.Kodee, f: kodee.vm.Frame, b: Int, n: Int, dst: Int): Any? {\n" +
                                preStmts.joinToString("") { it + "\n" } + guard + trampoline + "}\n",
                    )
                    regGen(k, fid)
                    if (builtin?.driver == true) driver = true
                    return
                }
                val template = builtinWrappers[k]
                var expr: String
                if (template != null) {
                    // hand-written wrapper expression: {S:i} raw slot vals (declared here),
                    // {ARG:i} computed args (casts + suspend trampolines), {RECV} the receiver cast.
                    // Templates supply their own typing (generic inference) — the generic-ret
                    // cast is skipped.
                    for (i in e.params.indices) preStmts.add("    val s$i = f.slots[$pbase + $i]")
                    expr = template
                    for (i in e.params.indices) {
                        expr = expr.replace("{ARG:$i}", slotArgs[i])
                        expr = expr.replace("{S:$i}", "s$i")
                    }
                    if (hasRecv) expr = expr.replace("{RECV}", "(f.slots[b + 0] as $recvCast)")
                } else if (prop != null) {
                    setter = name.startsWith("<set-")
                    expr = if (hasRecv) "(f.slots[b + 0] as $recvCast).$target" else target
                    if (setter) expr = "$expr = ${slotArgs[0]}"
                } else {
                    expr = if (hasRecv) {
                        "(f.slots[b + 0] as $recvCast).$target(${slotArgs.joinToString(", ")})"
                    } else {
                        "$target(${slotArgs.joinToString(", ")})"
                    }
                }
                if (builtin?.blocking == true) {
                    // the library call parks this thread waiting for other coroutines: release the
                    // interpreter gate around it
                    expr = "kodee.native.GlueGate.without { $expr }"
                }
                // zero-arg generic calls (emptyList<T>) cannot infer their type params from
                // nothing — supply EXPLICIT type arguments from the declared return type. (A result
                // cast does NOT drive inference, and member/extension rets carry BOUNDED typevars
                // that Any? violates — anything gnarlier goes through builtinWrappers.)
                if (template == null && e.params.isEmpty() && !hasRecv && e.ret.isNotEmpty()) {
                    val m = genericRe.matchEntire(e.ret)
                    if (m != null && isClassOwner(m.groups[1]!!.value)) {
                        val targList = splitParams(m.groups[2]!!.value)
                        if (targList.all { typevarRe.matches(it) }) {
                            expr = "$target<" + targList.joinToString(", ") { spell(it, star = false) } + ">()"
                        }
                    }
                }
                val guard = if (defaults.isNotEmpty()) "" else if (e.params.isNotEmpty() || hasRecv) {
                    "    if (kodee.native.ExtTable.hasMissing(f, b, n)) return kodee.native.ExtTable.GlueDeclined\n"
                } else ""
                if (setter) {
                    // an assignment is a STATEMENT — a `return a.b = v` won't compile
                    wrappers.add(
                        "private fun g_$fid(k: kodee.vm.Kodee, f: kodee.vm.Frame, b: Int, n: Int, dst: Int): Any? {\n" +
                                preStmts.joinToString("") { it + "\n" } + guard +
                                "    $expr\n    return kotlin.Unit\n}\n",
                    )
                } else {
                    wrappers.add(
                        "private fun g_$fid(k: kodee.vm.Kodee, f: kodee.vm.Frame, b: Int, n: Int, dst: Int): Any? {\n" +
                                preStmts.joinToString("") { it + "\n" } + guard +
                                "    return $expr\n}\n",
                    )
                }
            }

            regGen(k, fid)
            if (builtin?.driver == true) driver = true
        }

        fun emitCtor(e: ExtDecl) {
            val k = key(e)
            if (e.varargIndex != null) {
                skipped.add(k to "ctor vararg (v0)")
                return
            }
            if (e.params.any { suspendFnArity(it) != null }) {
                skipped.add(k to "ctor with suspend-fn param (v0)")
                return
            }
            n += 1
            val fid = n
            // KMissing slots for elided default args must be synthesized (builtinDefaults) —
            // casting a KMissing OBJECT to the declared type throws — so a ctor with elided
            // defaults and no table entry declines loudly at the first KMissing instead
            val defaults: Map<Int, String> = builtinDefaults[k]?.defaults ?: renderExtDefaults(e)
            val guard = if (e.params.isNotEmpty() && defaults.isEmpty()) {
                "    if (kodee.native.ExtTable.hasMissing(f, b, n)) return kodee.native.ExtTable.GlueDeclined\n"
            } else ""
            val template = builtinCtorWrappers[k]
            if (template != null) {
                var expr: String = template
                val preStmts = ArrayList<String>()
                for (i in e.params.indices) {
                    preStmts.add("    val s$i = f.slots[b + $i]")
                    expr = expr.replace("{S:$i}", "s$i")
                }
                wrappers.add(
                    "private fun g_$fid(k: kodee.vm.Kodee, f: kodee.vm.Frame, b: Int, n: Int, dst: Int): Any? {\n" +
                            preStmts.joinToString("") { it + "\n" } + guard +
                            "    return $expr\n}\n",
                )
            } else {
                val args = e.params.indices.joinToString(", ") { i ->
                    if (defaults.containsKey(i)) {
                        "((if (f.slots[b + $i] === kodee.vm.KMissing || f.slots[b + $i] === null) ${defaults[i]} else f.slots[b + $i]) as ${spell(e.params[i], star = false)})"
                    } else {
                        "(f.slots[b + $i] as ${spell(e.params[i])})"
                    }
                }
                // a generic class owner is spelled RAW by the dump: a zero-arg ctor cannot
                // infer its typevars — pin type args when a castable entry qualifies
                val ownerSpell = ctorSpell(e.owner)
                wrappers.add(
                    "private fun g_$fid(k: kodee.vm.Kodee, f: kodee.vm.Frame, b: Int, n: Int, dst: Int): Any? {\n" +
                            guard + "    return $ownerSpell($args)\n}\n",
                )
            }
            regGen(k, fid)
        }

        /** kind=class: a reference to a library CLASS-LIKE declaration. object=1 lines
         *  (object declarations, companions, Unit) are VALUE expressions — register the
         *  real instance (regGenObj; the getobject receiver that serves ObjC statics,
         *  which ride Meta MEMBER wrappers — live-probe 2026-12-16). object=0 lines are
         *  TYPES (plain classes, Metas, interfaces/protocols, C structs, enum classes) —
         *  register a compiled type-test lambda (regGenClass; NOT a KClass —
         *  KClass.isInstance answers false for ObjC classes and throws for protocols on
         *  Kotlin/Native). An ABSENT marker is an OLD DUMP: regGenObj for every kind=class
         *  line, the v0 behavior (a plain-class reference fails the glue build loudly,
         *  never a silent misclassification). */
        fun emitObject(e: ExtDecl) {
            val fq = e.owner
            if (e.objectKind == false) {
                if (!classes.add(fq)) return
                regGenClass(fq)
            } else {
                if (!objects.add(fq)) return
                regGenObj(fq)
            }
        }

        fun generate(
            exts: List<ExtDecl>,
            userModules: Set<String>,
            userOwnedKeys: Set<String>,
            excludeKeys: Set<String> = emptySet(),
        ) {
            extById = exts.associateBy { it.id ?: "" }
            val seen = HashSet<String>()
            for (e in exts) {
                val k = key(e)
                if (!seen.add(k)) continue
                if (e.kind == "class") {
                    // class lines inventory under their plain fq (regGenObj/regGenClass
                    // keys) while key(e) spells "fq::()" — exclude by the inventory form
                    if (e.owner in excludeKeys) {
                        skipped.add(e.owner to "companion glue (per-klib)")
                        continue
                    }
                } else if (k in excludeKeys) {
                    skipped.add(k to "companion glue (per-klib)")
                    continue
                }
                val r = skipReason(e, userModules, userOwnedKeys)
                if (r != null) {
                    skipped.add(k to r)
                    continue
                }
                when (e.kind) {
                    "fun" -> emitFun(e)
                    "ctor" -> emitCtor(e)
                    "class" -> emitObject(e)
                    else -> skipped.add(k to "kind=${e.kind} (v0)")
                }
            }
        }

        fun render(objectName: String, klibGlueObjects: List<String>, emitEntry: Boolean, compilerGlueFirst: Boolean): String {
            if (needsCompose) {
                // glue composes: the @Composable lambda trampolines need the annotation;
                // InternalComposeApi (e.g. Composer.shouldExecute) is @RequiresOptIn(ERROR)
                addImport("Composable", "androidx.compose.runtime")
            }
            val importsText = imports.entries
                .sortedWith(compareBy({ it.value }, { it.key }))
                .joinToString("") { entry -> "import ${entry.value}.${entry.key}\n" }
            val header = if (needsCompose) {
                "@file:OptIn(androidx.compose.runtime.InternalComposeApi::class)\n"
            } else ""
            val regsText = if (regs.isEmpty()) "        // (empty glue)" else regs.joinToString("\n")
            var extra = ""
            // arm the interpreter gate whenever ANY glue exists: a binary with a real library may
            // run interpreted chains on library threads (Ktor's engine threads, kotlinx
            // dispatchers). Arm-gate-only-on-kotlinx-refs missed the Ktor slice: its suspend calls
            // are ktor-owned exts, so no kotlinx.coroutines ext ever appears. Plain builds: empty
            // glue, no arm.
            if (armGate || regs.isNotEmpty()) extra += "        kodee.native.GlueGate.arm()\n"
            if (driver) {
                extra += "        kodee.interop.SuspendLauncher.driver = { k, c, a -> glueDriverMain(k, c, a) }\n"
                wrappers.add(
                    "/** suspend-main boot through the REAL runBlocking: the interpreted\n" +
                            " * main chain composes with native library coroutines. */\n" +
                            "private fun glueDriverMain(k: kodee.vm.Kodee, code: kodee.vm.Code, args: Array<Any?>): Any? =\n" +
                            "    kodee.native.GlueGate.without {\n" +
                            "        runBlocking<kotlin.Any?> {\n" +
                            "            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<kotlin.Any?> { cont ->\n" +
                            "                val kcont = kodee.interop.KodeeContinuation(k, cont)\n" +
                            "                val slots = arrayOfNulls<kotlin.Any?>(code.slotCount + 1)\n" +
                            "                for (i in args.indices) if (i < code.slotCount) slots[i] = args[i]\n" +
                            "                val frame = kodee.vm.Frame(code, 0, slots, null, -1, null, kcont)\n" +
                            "                val r = k.interpreter.execute(frame)\n" +
                            "                if (r === kodee.vm.KSuspended) kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED else r\n" +
                            "            }\n" +
                            "        }\n" +
                            "    }\n",
                )
            }
            // The BINARY ENTRY: the generated glue registers BEFORE the VM boots (the
            // ExtTable must serve external calls while modules load). Legacy builds
            // (build.sh, corpus, samples) get the default: just GeneratedGlue. The
            // toolchain's per-project SLICE lists its per-klib companion glue objects
            // first (klibGlueObjects) so cached glue + the slice register in one entry.
            // Per-klib companion glue klibs emit NO entry: the slice owns the only one.
            val entryText = if (emitEntry) buildString {
                append("/** The binary's entry: registers the generated glue BEFORE the VM boots (the\n")
                append(" * ExtTable must serve external calls while modules load), then hands over. */\n")
                append("fun main(args: Array<String>) {\n")
                if (compilerGlueFirst) append("    CompilerGlue.registerAll()\n")
                for (name in klibGlueObjects) append("    $name.init()\n")
                append("    $objectName.init()\n")
                append("    bootMain(args)\n")
                append("}\n")
            } else ""
            return "// GENERATED glue — DO NOT EDIT (kodee glue generator, kodee-native kgen port).\n" +
                    "// Glue for the REAL libraries compiled into this binary (kodee-native docs/ARCHITECTURE.md §5).\n" +
                    header + "package kodee.native\n\n" +
                    importsText + "\n" +
                    "object $objectName {\n" +
                    "    fun init() {\n" +
                    regsText + "\n" +
                    extra + "\n" +
                    "    }\n" +
                    "}\n\n" +
                    entryText + "\n" +
                    wrappers.joinToString("\n") + "\n"
        }
    }

    /**
     * Generates the glue text for the union of the given KIR dumps. `userModules` are hot-reloadable
     * KIR app modules: their decls are resolved in the VM, so no glue is generated for them —
     * keyed by module name AND by the declaration keys their dumps declare (the package does
     * not have to match the module name).
     *
     * [options] shapes the output for the cold-link wiring: the per-klib companion glue klibs
     * (a unique [GlueOptions.objectName], no entry) and the per-project slice (excludes
     * companion-served keys, inits the companion objects in its entry). The default options
     * are the legacy single-file glue: object GeneratedGlue + the binary entry.
     */
    fun generate(inputs: List<Path>, userModules: Set<String>, options: GlueOptions = GlueOptions()): Result {
        val gen = Gen()
        val userOwnedKeys = declaredKeysOf(inputs.filter { path -> path.nameWithoutExtension in userModules })
        val exts = inputs.flatMap { parseExts(it) }
        gen.generate(exts, userModules, userOwnedKeys, options.excludeKeys)
        return Result(
            glue = gen.render(options.objectName, options.klibGlueObjects, options.emitEntry, options.compilerGlueFirst),
            wrapperCount = gen.n,
            skipped = gen.skipped.toList(),
            regGenKeys = gen.regGenKeys.toList(),
            regGenObjKeys = gen.regGenObjKeys.toList(),
            regGenClassKeys = gen.regGenClassKeys.toList(),
        )
    }
}
