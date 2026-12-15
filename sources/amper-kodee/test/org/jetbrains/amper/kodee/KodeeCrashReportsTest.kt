/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The crash-report scanner behind `run --kodee`'s "the app exited — it most likely crashed"
 * report: the kodee-native binary crashes into `kodee-native-<timestamp>.ips` under macOS's
 * ~/Library/Logs/DiagnosticReports, and the run must name the report written by THIS run —
 * not a stale one left over from yesterday's session.
 */
class KodeeCrashReportsTest {

    @TempDir
    lateinit var reportsDir: Path

    @Test
    fun `picks the newest kodee-native report written since the launch`() {
        report("kodee-native-2026-12-14-000000.ips", writtenAtMs = 1_000)
        report("kodee-native-2026-12-15-122357.ips", writtenAtMs = 5_000)
        val second = report("kodee-native-2026-12-15-122401.ips", writtenAtMs = 6_000)

        assertEquals(second, KodeeCrashReports.newestSince(reportsDir, sinceMs = 4_000))
        assertNull(KodeeCrashReports.newestSince(reportsDir, sinceMs = 7_000))
    }

    @Test
    fun `ignores other processes and extensions`() {
        report("kodee-native-2026-12-15-122357.ips", writtenAtMs = 5_000)
        report("some-other-app-2026-12-15-122358.ips", writtenAtMs = 5_000)
        report("kodee-native-2026-12-15-122359.ips.pending", writtenAtMs = 5_000)

        assertEquals(
            reportsDir.resolve("kodee-native-2026-12-15-122357.ips"),
            KodeeCrashReports.newestSince(reportsDir, sinceMs = 4_000),
        )
    }

    @Test
    fun `null when nothing qualifies or the directory does not exist`() {
        assertNull(KodeeCrashReports.newestSince(reportsDir.resolve("missing"), sinceMs = 0))
        val only = report("kodee-native-2026-12-14-000000.ips", writtenAtMs = 1_000)
        // the boundary is inclusive: a report written exactly at the launch time counts
        assertEquals(only, KodeeCrashReports.newestSince(reportsDir, sinceMs = 1_000))
        assertNull(KodeeCrashReports.newestSince(reportsDir, sinceMs = 1_001))
    }

    private fun report(name: String, writtenAtMs: Long): Path =
        reportsDir.resolve(name).apply {
            writeText("report")
            Files.setLastModifiedTime(this, FileTime.fromMillis(writtenAtMs))
        }
}
