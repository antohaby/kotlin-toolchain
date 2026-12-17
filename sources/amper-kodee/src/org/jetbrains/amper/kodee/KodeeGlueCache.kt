/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The compiled-glue-klib cache (kodee-native/docs/ARCHITECTURE.md §5.2):
 * per-klib COMPANION GLUE, project-independent,
 * generated once per klib content hash + target + generator version and reused by
 * every later link — so a project's cold link never recompiles unchanged glue, and
 * hot app edits that start calling a NEW library symbol find it already registered
 * (the glue covers the klib's full surface, not just what the app referenced).
 *
 * Layout: `<root>/<target>/<artifactId>-<fingerprint12>/{dumped.surface.kir, glue.kt,
 * glue.klib, keys.txt, meta}` — the `meta` file (written LAST) carries the verdict:
 * `status=ok` (with `entry=<objectName>`, usable when glue.klib + keys.txt exist) or
 * `status=slice-fallback` (a REMEMBERED verdict: this klib's glue stays on the
 * per-project slice, no build is attempted again until the klib content changes).
 * `keys.txt` lists every ExtTable key the glue registers — the per-project slice
 * subtracts them (no double registration) and the differential gate diffs them.
 *
 * The two process steps are INJECTED ([dumpSurface] = klib2kir's surface dump,
 * [compileGlueKlib] = konanc -produce library): this object owns only the cache
 * logic, and the tests drive it with fakes. Amper-cli supplies the real steps.
 */
object KodeeGlueCache {

    /**
     * Bump when ANY glue-producing tool's output semantics change — the glue generator,
     * the dumper's surface walk, klib2kir — part of every cache key. v2 = expect-decl
     * skip; v3 = the surface walk also skips protected members and enum synthetic
     * accessors, and the per-artifact -Xopt-in table rides the compiles.
     */
    const val GENERATOR_VERSION = 3

    /** One built companion glue klib: the klib file + the object the slice's entry inits. */
    data class GlueKlib(val klib: Path, val entryObject: String)

    /** Everything one cold link learned about its klib set. */
    data class SessionGlue(
        /** The usable companion glue klibs, `-l`'d into the VM link. */
        val glueKlibs: List<GlueKlib>,
        /** Every key the companion glue serves — the per-project slice subtracts these. */
        val excludeKeys: Set<String>,
        /** artifactId -> reason: klibs whose glue stays on the per-project slice (compose
         *  surfaces, failed builds) — reviewable, never silent. */
        val fallbacks: List<Pair<String, String>>,
    ) {
        /** Companion objects in the slice's entry, before the slice's own glue. */
        val entryObjects: List<String> get() = glueKlibs.map { it.entryObject }
    }

    // ------------------------------------------------------------- naming (pure)

    /**
     * `<artifact>-<target>-<version>[-cinterop-<name>].klib` -> the version-less,
     * target-less artifact id (`runtime-iossimulatorarm64-1.13.0.klib` -> `runtime`).
     * The TARGET segment must be eaten explicitly: a greedy prefix + bare version
     * leaves the target glued on, which would key the cache per-target (redundant —
     * the layout already nests under the target) and break the compose prefilter.
     * Mixed-case targets appear in real names (`components-resources-iosSimulatorArm64`),
     * and SNAPSHOT suffixes are stripped with the version. Maven-layout names
     * (`kodee-api-1.0.0-SNAPSHOT-iosSimulatorArm64.klib` — version BEFORE target) do
     * not match and pass through whole: harmless (the name stays unique), cosmetic.
     */
    fun artifactId(fileName: String): String =
        Regex("""^(.*)-[A-Za-z0-9]+-\d+\.\d+\.\d+(?:-\w+)?(-cinterop-\w+)?\.klib$""")
            .find(fileName)?.groupValues?.get(1) ?: fileName

    /** `kotlinx-coroutines-core` -> `GlueKotlinxCoroutinesCore`: a legal, collision-free object name. */
    fun glueObjectName(artifactId: String): String =
        "Glue" + artifactId.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
            .joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }

    /**
     * Compose artifacts whose glue stays on the per-project slice in v0: their surfaces
     * are full of `@Composable` declarations, and the ext descriptor line carries no
     * composable-ness yet — a naive wrapper calls a @Composable function outside
     * composition and fails the glue compile. The @Composable annotation slice
     * (the enriched ext line, ARCHITECTURE.md §13) lifts this; until then the slice serves them exactly as
     * the pre-wiring flow did. Listed explicitly (not detected) so a wrong guess is
     * impossible: an unlisted compose klib just pays one failed build, then falls back.
     */
    private val COMPOSE_ARTIFACTS = setOf(
        "runtime", "runtime-saveable",
        "ui", "ui-graphics", "ui-text", "ui-unit", "ui-geometry", "ui-util",
        "foundation", "foundation-layout",
        "material3", "material-ripple",
        "animation", "animation-core",
    )

    fun composeServedBySlice(artifactId: String): Boolean = artifactId in COMPOSE_ARTIFACTS

    /**
     * Opt-in markers a klib's surface glue needs at compile time (night-3 live errors:
     * konanc rejects opt-in-protected calls with ERROR-level "this API is experimental").
     * Per-ARTIFACT (not global): an -Xopt-in marker must resolve in the compile's
     * classpath, and only that klib's own -l set is guaranteed to carry it. The androidx
     * "likely to change" markers (collection/components-resources/graphics-shapes/
     * ui-backhandler) still need their exact FQs extracted — those klibs fall back
     * until then (ARCHITECTURE.md §13, companion-glue residue). CHANGES TO THIS TABLE DO NOT INVALIDATE CACHED VERDICTS:
     * bump [GENERATOR_VERSION] (or delete the failed entries) so a klib retries.
     */
    private val ARTIFACT_OPT_INS = mapOf(
        "atomicfu" to ["kotlinx.atomicfu.ExperimentalAtomicfu"],
        "kotlinx-serialization-core" to ["kotlinx.serialization.ExperimentalSerializationApi"],
        "kotlinx-serialization-json" to ["kotlinx.serialization.ExperimentalSerializationApi"],
        "kotlinx-coroutines-core" to [
            "kotlinx.coroutines.ExperimentalCoroutinesApi",
            "kotlinx.coroutines.ObsoleteCoroutinesApi",
            "kotlinx.coroutines.FlowPreview",
            "kotlinx.coroutines.DelicateCoroutinesApi",
        ],
        // interop-touching surfaces (skiko, ui-uikit) call cinterop-marked decls; skiko
        // also reaches its internal-API family (InteropScope.virtualInt &c.)
        "skiko" to [
            "kotlinx.cinterop.ExperimentalForeignApi",
            "kotlinx.cinterop.UnsafeNumberApi",
            "org.jetbrains.skiko.SkikoInternalAPI",
        ],
        "ui-uikit" to ["kotlinx.cinterop.ExperimentalForeignApi", "kotlinx.cinterop.UnsafeNumberApi"],
    )

    fun optInsFor(artifactId: String): List<String> = ARTIFACT_OPT_INS[artifactId].orEmpty()

    /** The cache root: env override, else the NEW sibling directory of the repos. */
    fun cacheRoot(envDir: String?, kodeeNativeRepo: Path): Path =
        envDir?.let { kotlin.io.path.Path(it) } ?: kodeeNativeRepo.parent.resolve("kodee-glue-cache")

    // ------------------------------------------------------------- keys + layout

    /** The cache key material: klib CONTENT + target + generator version (sha256, hex). */
    fun fingerprint(klib: Path, target: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("$target|v$GENERATOR_VERSION|".toByteArray())
        Files.newInputStream(klib).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    fun entryDir(root: Path, target: String, klib: Path): Path =
        root.resolve(target).resolve("${artifactId(klib.name)}-${fingerprint(klib, target).take(12)}")

    /** The meta verdict: "ok", "slice-fallback", or null (no entry / incomplete build). */
    fun statusOf(entry: Path): String? {
        val meta = entry.resolve("meta")
        if (!Files.exists(meta)) return null
        return meta.readText().lineSequence().firstOrNull { it.startsWith("status=") }?.removePrefix("status=")
    }

    private fun metaValue(entry: Path, key: String): String? =
        entry.resolve("meta").readText().lineSequence().firstOrNull { it.startsWith("$key=") }?.removePrefix("$key=")

    private fun writeMeta(entry: Path, artifact: String, entryObject: String?, status: String, reason: String? = null) {
        entry.createDirectories()
        entry.resolve("meta").writeText(
            "status=$status\n" +
                    "artifact=$artifact\n" +
                    (entryObject?.let { "entry=$it\n" } ?: "") +
                    (reason?.let { "reason=$it\n" } ?: ""),
        )
    }

    private fun isUsable(entry: Path): Boolean {
        if (statusOf(entry) != "ok") return false
        // the klib file carries the OBJECT's name: every glue klib in one binary must
        // have a unique KLIB unique_name (the linker rejects two libraries with the
        // same unique_name — learned live: same-named "glue.klib"s failed the link)
        val objectName = metaValue(entry, "entry") ?: return false
        return Files.exists(entry.resolve("$objectName.klib")) && Files.exists(entry.resolve("keys.txt"))
    }

    private fun readKeys(entry: Path): Set<String> =
        entry.resolve("keys.txt").readText().lineSequence().filter { it.isNotBlank() }.toSet()

    // ------------------------------------------------------------- orchestration

    /**
     * The per-klib companion glue for [klibs], reusing everything the cache already
     * holds. [dumpSurface] and [compileGlueKlib] are the process steps; both write
     * INTO the klib's cache entry directory (meta is the validity marker, written last).
     * A klib whose glue cannot be built falls back to the per-project slice and the
     * verdict is REMEMBERED — the next link does not pay for it again.
     */
    suspend fun ensure(
        klibs: List<Path>,
        target: String,
        root: Path,
        dumpSurface: suspend (klib: Path, workDir: Path) -> Path?,
        compileGlueKlib: suspend (glueKt: Path, outKlib: Path, objectName: String, optIns: List<String>) -> Boolean,
    ): SessionGlue {
        val glueKlibs = ArrayList<GlueKlib>()
        val excludeKeys = HashSet<String>()
        val fallbacks = ArrayList<Pair<String, String>>()

        suspend fun fallBack(entry: Path, artifact: String, reason: String) {
            writeMeta(entry, artifact, entryObject = null, status = "slice-fallback", reason = reason)
            fallbacks.add(artifact to reason)
        }

        for (klib in klibs.distinct().sortedBy { it.name }) {
            val artifact = artifactId(klib.name)
            val entry = entryDir(root, target, klib)
            when {
                isUsable(entry) -> {
                    val keys = readKeys(entry)
                    val objectName = metaValue(entry, "entry")!!
                    glueKlibs.add(GlueKlib(entry.resolve("$objectName.klib"), objectName))
                    excludeKeys.addAll(keys)
                }
                // a REMEMBERED verdict (compose surface, failed build): slice-served
                statusOf(entry) != null ->
                    fallbacks.add(artifact to (metaValue(entry, "reason") ?: "slice-served"))
                composeServedBySlice(artifact) -> fallBack(entry, artifact, "compose surface (slice-served, decision 4 pending)")
                else -> {
                    entry.createDirectories()
                    try {
                        val surface = dumpSurface(klib, entry)
                        if (surface == null) {
                            fallBack(entry, artifact, "surface dump produced nothing")
                            continue
                        }
                        val objectName = glueObjectName(artifact)
                        val result = KodeeGlueGenerator.generate(
                            listOf(surface),
                            userModules = emptySet(),
                            options = KodeeGlueGenerator.GlueOptions(objectName = objectName, emitEntry = false),
                        )
                        val glueKt = entry.resolve("glue.kt")
                        glueKt.writeText(result.glue)
                        val glueKlib = entry.resolve("$objectName.klib")
                        if (!compileGlueKlib(glueKt, glueKlib, objectName, optInsFor(artifact))) {
                            fallBack(entry, artifact, "glue compile failed (slice-served)")
                            continue
                        }
                        entry.resolve("keys.txt").writeText(
                            (result.regGenKeys + result.regGenObjKeys + result.regGenClassKeys).joinToString("\n"),
                        )
                        writeMeta(entry, artifact, objectName, status = "ok")
                        glueKlibs.add(GlueKlib(glueKlib, objectName))
                        excludeKeys.addAll(result.regGenKeys + result.regGenObjKeys + result.regGenClassKeys)
                    } catch (expected: Exception) {
                        fallBack(entry, artifact, "build failed: ${expected.message}")
                    }
                }
            }
        }
        return SessionGlue(glueKlibs, excludeKeys, fallbacks)
    }
}
