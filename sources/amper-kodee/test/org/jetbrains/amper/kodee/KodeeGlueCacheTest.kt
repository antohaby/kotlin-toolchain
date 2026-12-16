/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The cold-link glue cache (BACKLOG "companion-glue cold-link wiring"): per-klib
 * companion glue klibs, generated once per klib content hash + target + generator
 * version, reused across projects and runs. The build steps (klib2kir's surface
 * dump, konanc's glue-klib compile) are INJECTED — these tests drive the cache's
 * own logic: the cache layout, the meta/keys protocol, hit/fallback/negative-cache
 * behavior, and the key inventories the per-project slice subtracts.
 */
class KodeeGlueCacheTest {

    private lateinit var tmp: Path

    @BeforeEach
    fun setup() {
        tmp = createTempDirectory("kodee-glue-cache-test")
    }

    private fun fakeKlib(name: String): Path = tmp.resolve("klibs/$name").also {
        it.parent.createDirectories()
        it.writeText("fake klib bytes of $name")
    }

    private val tinySurface = """
        (ext id=1 kind=fun owner="com.example.Lib" name="greet" params=[kotlin.String] ret="kotlin.Unit" flags=[])
        (ext id=2 kind=class fq="com.example.Config" object=1)
    """.trimIndent()

    /** A dump step that writes the surface file, counting invocations. */
    private fun countingDump(counter: AtomicInteger) = suspend { klib: Path, dir: Path ->
        counter.incrementAndGet()
        dir.createDirectories()
        dir.resolve("dumped.surface.kir").also { it.writeText(tinySurface) }
    }

    /** A compile step that fakes a built glue klib, counting invocations. */
    private fun countingCompile(counter: AtomicInteger, succeed: Boolean = true) =
        suspend { glueKt: Path, outKlib: Path, objectName: String, optIns: List<String> ->
            counter.incrementAndGet()
            if (succeed) {
                outKlib.writeText("fake glue klib for $objectName")
                true
            } else false
        }

    /** All tests route ensure() through runBlocking (its steps are suspend, like the CLI's). */
    private fun ensureGlue(
        klibs: List<Path>,
        target: String,
        root: Path,
        dumps: AtomicInteger,
        compiles: AtomicInteger,
        compileSucceeds: Boolean = true,
    ) = kotlinx.coroutines.runBlocking {
        KodeeGlueCache.ensure(
            klibs = klibs, target = target, root = root,
            dumpSurface = countingDump(dumps),
            compileGlueKlib = countingCompile(compiles, compileSucceeds),
        )
    }

    @Test
    fun `artifact ids strip target version and cinterop suffixes`() {
        // androidx publishes the compose runtime per-target, all lowercase:
        // runtime-iossimulatorarm64-1.13.0.klib — the cache keys by artifact id
        assertEquals("runtime", KodeeGlueCache.artifactId("runtime-iossimulatorarm64-1.13.0.klib"))
        assertEquals(
            "ktor-server-core",
            KodeeGlueCache.artifactId("ktor-server-core-iossimulatorarm64-3.6.2-cinterop-host_common.klib"),
        )
        assertEquals(
            "kotlinx-coroutines-core",
            KodeeGlueCache.artifactId("kotlinx-coroutines-core-iossimulatorarm64-1.11.0.klib"),
        )
        // a name without a version keeps its id (no silent truncation)
        assertEquals("weird.klib", KodeeGlueCache.artifactId("weird.klib"))
    }

    @Test
    fun `glue object names are pascal-case and unique per artifact`() {
        assertEquals("GlueKotlinxCoroutinesCore", KodeeGlueCache.glueObjectName("kotlinx-coroutines-core"))
        assertEquals("GlueRuntime", KodeeGlueCache.glueObjectName("runtime"))
        assertEquals("GlueKodeeApi", KodeeGlueCache.glueObjectName("kodee-api"))
    }

    @Test
    fun `compose artifacts stay slice-served in v0`() {
        // @Composable surfaces cannot compile as glue yet (the ext line carries no
        // composable-ness; decision 4 = the @Composable annotation slice). These
        // klibs fall back to the per-project slice rather than paying a doomed build.
        for (compose in listOf("runtime", "ui", "foundation", "material3", "material-ripple")) {
            assertTrue(KodeeGlueCache.composeServedBySlice(compose), "$compose must be slice-served")
        }
        assertTrue(!KodeeGlueCache.composeServedBySlice("kotlinx-coroutines-core"))
        assertTrue(!KodeeGlueCache.composeServedBySlice("kodee-api"))
    }

    @Test
    fun `cache root defaults to the workspace sibling and honors the env override`() {
        // the caller resolves the env var; the default is a NEW sibling directory of
        // the repos (agreed 2026-12-16: "a new dir at the workspace root, configurable")
        val repo = tmp.resolve("kodee-native")
        assertEquals(
            tmp.resolve("kodee-glue-cache"),
            KodeeGlueCache.cacheRoot(envDir = null, kodeeNativeRepo = repo),
        )
        assertEquals(
            tmp.resolve("from-env"),
            KodeeGlueCache.cacheRoot(envDir = tmp.resolve("from-env").toString(), kodeeNativeRepo = repo),
        )
    }

    @Test
    fun `ensure builds companion glue on miss and reuses it on hit`() {
        val klib = fakeKlib("kotlinx-coroutines-core-iossimulatorarm64-1.11.0.klib")
        val root = tmp.resolve("kodee-glue-cache")
        val dumps = AtomicInteger()
        val compiles = AtomicInteger()

        val session = ensureGlue([klib], "ios_simulator_arm64", root, dumps, compiles)

        // the companion glue served the klib's surface
        assertEquals(1, session.glueKlibs.size)
        val glue = session.glueKlibs.single()
        assertEquals("GlueKotlinxCoroutinesCore", glue.entryObject)
        assertTrue(Files.exists(glue.klib))
        // the slice's exclusion set carries EVERY served key: wrappers, objects, class tests
        assertEquals(
            setOf("com.example.Lib::greet(kotlin.String)", "com.example.Config"),
            session.excludeKeys,
        )
        assertTrue(session.fallbacks.isEmpty())
        assertEquals(1, dumps.get())
        assertEquals(1, compiles.get())

        // the cache entry layout: <root>/<target>/<artifact>-<hash>/{glue.klib,keys.txt,meta}
        val entry = root.resolve("ios_simulator_arm64")
            .resolve("kotlinx-coroutines-core-${KodeeGlueCache.fingerprint(klib, "ios_simulator_arm64").take(12)}")
        // the klib file carries the OBJECT name — every glue klib must have a unique
        // KLIB unique_name (same-named glue.klibs fail the link with duplicate unique_name)
        assertTrue(Files.exists(entry.resolve("GlueKotlinxCoroutinesCore.klib")))
        assertTrue(Files.exists(entry.resolve("keys.txt")))
        assertEquals("ok", KodeeGlueCache.statusOf(entry))

        // a second run is a pure cache hit — no rebuild
        val again = ensureGlue([klib], "ios_simulator_arm64", root, dumps, compiles)
        assertEquals(session.glueKlibs.map { it.klib }, again.glueKlibs.map { it.klib })
        assertEquals(session.excludeKeys, again.excludeKeys)
        assertEquals(1, dumps.get())
        assertEquals(1, compiles.get())
    }

    @Test
    fun `a changed klib content misses the cache`() {
        val klib = fakeKlib("atomicfu-iossimulatorarm64-0.33.0.klib")
        val root = tmp.resolve("kodee-glue-cache")
        val dumps = AtomicInteger()

        ensureGlue([klib], "macos_arm64", root, dumps, AtomicInteger())
        // same file, different target = a different entry
        ensureGlue([klib], "ios_simulator_arm64", root, dumps, AtomicInteger())
        assertEquals(2, dumps.get())
    }

    @Test
    fun `compose klibs fall back to the slice without any build attempt`() {
        val klib = fakeKlib("runtime-iossimulatorarm64-1.13.0.klib")
        val dumps = AtomicInteger()
        val compiles = AtomicInteger()

        val session = ensureGlue([klib], "ios_simulator_arm64", tmp.resolve("kodee-glue-cache"), dumps, compiles)

        assertTrue(session.glueKlibs.isEmpty())
        assertTrue(session.excludeKeys.isEmpty())
        assertEquals(1, session.fallbacks.size)
        assertEquals("runtime", session.fallbacks.single().first)
        assertEquals(0, dumps.get())
        assertEquals(0, compiles.get())

        // the fallback is REMEMBERED: no build attempt on the next run either
        ensureGlue([klib], "ios_simulator_arm64", tmp.resolve("kodee-glue-cache"), dumps, compiles)
        assertEquals(0, dumps.get())
        assertEquals(0, compiles.get())
    }

    @Test
    fun `a failed glue compile falls back and the failure is cached`() {
        val klib = fakeKlib("kodee-api-iossimulatorarm64-1.0.0.klib")
        val root = tmp.resolve("kodee-glue-cache")
        val dumps = AtomicInteger()
        val compiles = AtomicInteger()

        val session = ensureGlue([klib], "ios_simulator_arm64", root, dumps, compiles, compileSucceeds = false)

        assertTrue(session.glueKlibs.isEmpty())
        assertEquals(1, session.fallbacks.size)
        assertEquals(1, compiles.get()) // attempted once...

        // ...and not again: the negative cache short-circuits the next run
        ensureGlue([klib], "ios_simulator_arm64", root, dumps, compiles, compileSucceeds = true)
        assertEquals(1, compiles.get())
    }
}
