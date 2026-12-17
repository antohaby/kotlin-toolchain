/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.tasks.ios

import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceSigningUpdateArgsTest {

    @Test
    fun `device build with a development team lets xcodebuild update the signing assets`() {
        assertEquals(
            ["-allowProvisioningUpdates", "-allowProvisioningDeviceRegistration"],
            deviceSigningUpdateArgs(hasDevelopmentTeam = true, signingDisabled = false),
        )
    }

    @Test
    fun `device build without a development team stays unsigned`() {
        assertEquals<List<String>>(
            [],
            deviceSigningUpdateArgs(hasDevelopmentTeam = false, signingDisabled = false),
        )
    }

    @Test
    fun `device build with disabled signing requests no updates`() {
        assertEquals<List<String>>(
            [],
            deviceSigningUpdateArgs(hasDevelopmentTeam = true, signingDisabled = true),
        )
    }
}
