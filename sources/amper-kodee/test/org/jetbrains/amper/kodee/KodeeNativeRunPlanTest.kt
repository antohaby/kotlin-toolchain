/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class KodeeNativeRunPlanTest {

    @Test
    fun `konan target names map to their Gradle counterparts`() {
        assertEquals("linuxX64", gradleTargetName("linux_x64"))
        assertEquals("linuxArm64", gradleTargetName("linux_arm64"))
        assertEquals("macosArm64", gradleTargetName("macos_arm64"))
        assertEquals("macosX64", gradleTargetName("macos_x64"))
        assertEquals("iosArm64", gradleTargetName("ios_arm64"))
        assertEquals("iosX64", gradleTargetName("ios_x64"))
        assertEquals("iosSimulatorArm64", gradleTargetName("ios_simulator_arm64"))
        assertEquals("tvosSimulatorArm64", gradleTargetName("tvos_simulator_arm64"))
        assertEquals("watchosDeviceArm64", gradleTargetName("watchos_device_arm64"))
        assertEquals("androidNativeArm64", gradleTargetName("android_native_arm64"))
        assertEquals("mingwX64", gradleTargetName("mingw_x64"))
    }

    @Test
    fun `the binary fingerprint pins the target`() {
        val glue = "// glue"
        val vmLib = Path("build/vm-lib/kodee-vm.klib")
        val staticSources = [Path("infra/src/Root.kt")]
        val iosDevice = plan(targetName = "ios_arm64")
        val iosSimulator = plan(targetName = "ios_simulator_arm64")

        val deviceFingerprint = iosDevice.binaryFingerprint(glue, vmLib, staticSources = staticSources)
        val simulatorFingerprint = iosSimulator.binaryFingerprint(glue, vmLib, staticSources = staticSources)

        assertNotEquals(deviceFingerprint, simulatorFingerprint)
        assertEquals(deviceFingerprint, iosDevice.binaryFingerprint(glue, vmLib, staticSources = staticSources))
    }

    @Test
    fun `the binary fingerprint pins the companion glue klibs and the console klibs`() {
        val glue = "// glue"
        val vmLib = Path("build/vm-lib/kodee-vm.klib")
        val plan = plan(targetName = "ios_simulator_arm64")

        val plain = plan.binaryFingerprint(glue, vmLib)
        val withCompanionAndConsole = plan.binaryFingerprint(
            glue, vmLib,
            glueKlibs = [Path("kodee-glue-cache/ios_simulator_arm64/kotlinx-coroutines-core/GlueKotlinxCoroutinesCore.klib")],
            consoleKlibs = [Path("build/klibs/ktor-server-cio.klib")],
        )

        assertNotEquals(plain, withCompanionAndConsole)
        assertEquals(withCompanionAndConsole, plan.binaryFingerprint(
            glue, vmLib,
            glueKlibs = [Path("kodee-glue-cache/ios_simulator_arm64/kotlinx-coroutines-core/GlueKotlinxCoroutinesCore.klib")],
            consoleKlibs = [Path("build/klibs/ktor-server-cio.klib")],
        ))
    }

    @Test
    fun `compose runtime klib file names match by lowercase artifact target name`() {
        // androidx publishes one klib per target module, the file names all lowercase
        assertTrue("runtime-iossimulatorarm64-1.13.0.klib".contains(klibArtifactTargetName("ios_simulator_arm64")))
        assertTrue("runtime-linuxx64-1.13.0.klib".contains(klibArtifactTargetName("linux_x64")))
    }

    @Test
    fun `the kodee plugin link args always carry the required output-dir option`() {
        // the plugin's option parser REQUIRES output-dir even when the frontend no-ops
        // under KODEE_GLUE_GEN — the value is a formality, but a missing one kills the link
        val withPlugin = plan(targetName = "ios_simulator_arm64", kodeePluginJar = Path("kodee/compiler-plugin.jar"))
        val args = withPlugin.kodeeGlueLinkArgs()
        assertEquals(3, args.size)
        assertTrue(args[0].startsWith("-Xplugin="))
        assertTrue(args[0].endsWith("compiler-plugin.jar"))
        assertEquals("-P", args[1])
        assertTrue(args[2].startsWith("plugin:kodee:output-dir="))
        assertTrue(args[2].endsWith("kodee-native-test"))
        // no plugin jar -> no args at all
        assertTrue(plan(targetName = "ios_simulator_arm64").kodeeGlueLinkArgs().isEmpty())
    }

    @Test
    fun `fallback targets match the cache's target-less artifact ids`() {
        // The companion-glue FALLBACK list is spelled by KodeeGlueCache.artifactId —
        // TARGET-LESS ("ui-graphics"; the cache entry DIR is per-target, the id is
        // not). The first default-set wiring compared klibArtifactId's
        // target-QUALIFIED ids against them, matched NOTHING, and the in-compiler
        // rail silently never engaged on default runs (only the explicit
        // KODEE_GLUE_TARGETS override worked) — a kodee-fun cold start at walk
        // step 1, whose glue then lacked later steps' externals, froze at step 11
        // (.site-data/step11-freeze-trace.txt, 2026-12-17).
        val fallbackIds = setOf("ui-graphics", "foundation-layout", "skiko")
        val file = "ui-graphics-iossimulatorarm64-1.13.0.klib"
        assertTrue(klibIsFallbackTarget(file, fallbackIds, "ios_simulator_arm64"))
        // the target-qualified spelling also matches (defensive)
        assertTrue(klibIsFallbackTarget(file, setOf("ui-graphics-iossimulatorarm64"), "ios_simulator_arm64"))
        // a klib whose artifact is not a fallback does not match
        assertFalse(klibIsFallbackTarget("annotation-iossimulatorarm64-1.9.1.klib", fallbackIds, "ios_simulator_arm64"))
        // cinterop suffixes ride along in both spellings
        assertTrue(klibIsFallbackTarget(
            "skiko-iossimulatorarm64-0.156.1-cinterop-uikit.klib", setOf("skiko"), "ios_simulator_arm64"))
    }

    @Test
    fun `glue target entries match by file name, target-qualified artifact id, or bare artifact id`() {
        val file = "ui-graphics-iossimulatorarm64-1.13.0.klib"
        // the exact file name
        assertTrue(klibMatchesGlueTarget(file, file, "ios_simulator_arm64"))
        // the version-less artifact id (target segment kept)
        assertTrue(klibMatchesGlueTarget(file, "ui-graphics-iossimulatorarm64", "ios_simulator_arm64"))
        // the bare artifact id (target segment dropped) — the experiment spelling
        assertTrue(klibMatchesGlueTarget(file, "ui-graphics", "ios_simulator_arm64"))
        // a different artifact never matches, by bare or qualified id
        assertFalse(klibMatchesGlueTarget(file, "foundation-layout", "ios_simulator_arm64"))
        assertFalse(klibMatchesGlueTarget(file, "foundation-layout-iossimulatorarm64", "ios_simulator_arm64"))
        // cinterop klibs keep their suffix in the artifact id
        assertTrue(klibMatchesGlueTarget("CoreFoundation-cinterop-CFNumber-iossimulatorarm64-1.13.0.klib",
            "CoreFoundation-cinterop-CFNumber", "ios_simulator_arm64"))
    }

    private fun plan(
        targetName: String,
        kodeePluginJar: Path? = null,
    ): KodeeNativeRunPlan = KodeeNativeRunPlan(
        appModuleName = "app",
        modules = [],
        staticModules = [],
        binaryKlibs = [],
        composeRuntimeKlib = null,
        composePluginJar = null,
        composeStubJar = null,
        kodeePluginJar = kodeePluginJar,
        kodeeNativeRepo = Path("."),
        konanDist = Path("."),
        targetName = targetName,
        stateDir = Path("build/kodee-native-test"),
    )
}
