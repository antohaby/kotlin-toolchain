/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.test.assertEquals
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

    private fun plan(targetName: String): KodeeNativeRunPlan = KodeeNativeRunPlan(
        appModuleName = "app",
        modules = [],
        staticModules = [],
        binaryKlibs = [],
        composeRuntimeKlib = null,
        composePluginJar = null,
        composeStubJar = null,
        kodeeNativeRepo = Path("."),
        konanDist = Path("."),
        targetName = targetName,
        stateDir = Path("build/kodee-native-test"),
    )
}
