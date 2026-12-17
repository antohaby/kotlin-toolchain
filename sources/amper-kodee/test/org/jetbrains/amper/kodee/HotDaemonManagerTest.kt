/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.kodee

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The wave verdict of the multi-unit daemon's status document
 * ([HotDaemonManager.waveState]) — the boot gate of `run --kodee`.
 *
 * The application starts from the KIR artifacts on disk, and those can be PARTIAL:
 * the task graph's incremental plain compiles (and the daemon's own incremental
 * waves) dump only the recompiled files into `build/kir/<module>.kir`, replacing a
 * complete artifact with a fragment. A complete GREEN wave re-dumps every unit in
 * full, so booting after it — and only after it — is safe.
 *
 * The daemon serves the status document LIVE while a wave is running: units compile
 * in topological order (the application module is usually the LAST), so a mid-wave
 * document already carries `"state":"GREEN"` for the finished units next to units
 * that are still `"COLD"`. A verdict based on that first green substring boots the
 * app while its own module is still compiling — from the stale partial artifact. The
 * fixtures below are faithful to the daemon's compact JSON (hot/HotJson.write).
 */
class HotDaemonManagerTest {

    @Test
    fun `a mid-wave document with one green unit is still running`() {
        // the exact shape that fooled the substring check: the aggregate already says
        // RED (not every unit is green), the palette unit is green, the app unit — the
        // one the application boots from — has not compiled yet
        val midWave = ("{\"generation\":1,\"state\":\"RED\",\"ms\":210,\"errors\":0,\"units\":["
                + "{\"name\":\"palette\",\"state\":\"GREEN\",\"generation\":1,\"ms\":210,\"errors\":0,"
                + "\"skipped\":false,\"artifact\":\"/p/build/kir/palette.kir\",\"pushed\":false},"
                + "{\"name\":\"app\",\"state\":\"COLD\",\"generation\":0,\"ms\":0,\"errors\":0,"
                + "\"skipped\":false,\"artifact\":null,\"pushed\":false}]}")
        assertEquals(HotWaveState.RUNNING, HotDaemonManager.waveState(midWave))
    }

    @Test
    fun `a daemon that has not finished a single unit yet is still running`() {
        val justStarted = ("{\"generation\":0,\"state\":\"COLD\",\"ms\":0,\"errors\":0,\"units\":["
                + "{\"name\":\"palette\",\"state\":\"COLD\",\"generation\":0,\"ms\":0,\"errors\":0,"
                + "\"skipped\":false,\"artifact\":null,\"pushed\":false},"
                + "{\"name\":\"app\",\"state\":\"COLD\",\"generation\":0,\"ms\":0,\"errors\":0,"
                + "\"skipped\":false,\"artifact\":null,\"pushed\":false}]}")
        assertEquals(HotWaveState.RUNNING, HotDaemonManager.waveState(justStarted))
    }

    @Test
    fun `a finished wave with every unit green is green`() {
        val green = ("{\"generation\":1,\"state\":\"GREEN\",\"ms\":421,\"errors\":0,\"units\":["
                + "{\"name\":\"palette\",\"state\":\"GREEN\",\"generation\":1,\"ms\":210,\"errors\":0,"
                + "\"skipped\":false,\"artifact\":\"/p/build/kir/palette.kir\",\"pushed\":true,"
                + "\"pushMs\":12,\"reloadMs\":4,\"swapped\":9,\"reshaped\":0,\"migrated\":0,\"roundTripMs\":222},"
                + "{\"name\":\"app\",\"state\":\"GREEN\",\"generation\":1,\"ms\":211,\"errors\":0,"
                + "\"skipped\":false,\"artifact\":\"/p/build/kir/app.kir\",\"pushed\":true,"
                + "\"pushMs\":10,\"reloadMs\":5,\"swapped\":12,\"reshaped\":0,\"migrated\":0,\"roundTripMs\":221}]}")
        assertEquals(HotWaveState.GREEN, HotDaemonManager.waveState(green))
    }

    @Test
    fun `a finished wave with a red unit is red even when another unit is green`() {
        // the second half of the substring bug: a red wave that contains ANY green
        // unit passed the `"state":"GREEN" in document` check, and the app booted from
        // the red unit's stale artifact
        val red = ("{\"generation\":2,\"state\":\"RED\",\"ms\":180,\"errors\":3,\"units\":["
                + "{\"name\":\"palette\",\"state\":\"GREEN\",\"generation\":2,\"ms\":95,\"errors\":0,"
                + "\"skipped\":false,\"artifact\":\"/p/build/kir/palette.kir\",\"pushed\":false},"
                + "{\"name\":\"app\",\"state\":\"RED\",\"generation\":2,\"ms\":85,\"errors\":3,"
                + "\"skipped\":false,\"artifact\":null,\"pushed\":false}]}")
        assertEquals(HotWaveState.RED, HotDaemonManager.waveState(red))
    }

    @Test
    fun `a skipped unit keeps its last result and does not make the wave running`() {
        // "skipped" means the wave left this unit alone — its last green compile (and
        // its complete artifact) stand; it is not the same as "COLD", which means the
        // unit has no compile result at all
        val skippedGreen = ("{\"generation\":5,\"state\":\"GREEN\",\"ms\":140,\"errors\":0,\"units\":["
                + "{\"name\":\"palette\",\"state\":\"GREEN\",\"generation\":3,\"ms\":210,\"errors\":0,"
                + "\"skipped\":true,\"artifact\":\"/p/build/kir/palette.kir\",\"pushed\":false},"
                + "{\"name\":\"app\",\"state\":\"GREEN\",\"generation\":5,\"ms\":140,\"errors\":0,"
                + "\"skipped\":false,\"artifact\":\"/p/build/kir/app.kir\",\"pushed\":true}]}")
        assertEquals(HotWaveState.GREEN, HotDaemonManager.waveState(skippedGreen))
    }

    @Test
    fun `an unreadable document never reads as a finished wave`() {
        // the gate must stay closed on garbage: a daemon that cannot be understood is
        // one the caller keeps waiting for (until its own timeout), never one to boot from
        assertEquals(HotWaveState.RUNNING, HotDaemonManager.waveState(""))
        assertEquals(HotWaveState.RUNNING, HotDaemonManager.waveState("not a status document"))
        assertEquals(HotWaveState.RUNNING, HotDaemonManager.waveState("{\"generation\":1,\"state\":\"GREEN\"}"))
    }
}
