/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.tasks.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DevicectlDeviceUdidParsingTest {

    @Test
    fun `hardware udid is read from the device details`() {
        val json = """
            {
              "info" : {
                "version" : "26.2",
                "buildVersion" : "17C52"
              },
              "result" : {
                "deviceProperties" : {
                  "bootState" : "booted",
                  "ddiServicesAvailable" : false,
                  "name" : "Some Device"
                },
                "hardwareProperties" : {
                  "cpuType" : { "type" : 16777228, "subtype" : 2 },
                  "platform" : "iOS",
                  "productType" : "iPad15,7",
                  "udid" : "00008120-001E4D863A380032"
                }
              }
            }
        """.trimIndent()

        assertEquals("00008120-001E4D863A380032", parseDevicectlDeviceUdid(json))
    }

    @Test
    fun `null when the details have no hardware properties`() {
        val json = """{"result" : {"deviceProperties" : {"name" : "Some Device"}}}"""

        assertNull(parseDevicectlDeviceUdid(json))
    }

    @Test
    fun `null when the output is not valid json`() {
        assertNull(parseDevicectlDeviceUdid("xcrun: error: unable to find device"))
    }
}
