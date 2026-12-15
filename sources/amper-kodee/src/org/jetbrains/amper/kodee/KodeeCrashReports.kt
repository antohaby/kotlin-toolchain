/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * macOS crash reports of the kodee-native app: the app binary is `kodee-native`, so a crash
 * lands as `kodee-native-<timestamp>.ips` under ~/Library/Logs/DiagnosticReports. The report
 * writer is asynchronous — a report can appear a moment AFTER the console attach already saw
 * the process die, so callers should re-check briefly before concluding "no report".
 */
object KodeeCrashReports {

    private const val REPORT_PREFIX = "kodee-native-"
    private const val REPORT_EXTENSION = "ips"

    /** The newest kodee-native crash report written at/after [sinceMs], or null when none qualifies. */
    fun newestSince(reportsDir: Path, sinceMs: Long): Path? {
        if (!Files.isDirectory(reportsDir)) return null
        return reportsDir.listDirectoryEntries()
            .filter { path -> path.name.startsWith(REPORT_PREFIX) && path.extension == REPORT_EXTENSION }
            .filter { path -> lastModifiedMs(path) >= sinceMs }
            .maxByOrNull(::lastModifiedMs)
    }

    private fun lastModifiedMs(path: Path): Long = try {
        Files.getLastModifiedTime(path).toMillis()
    } catch (expected: java.io.IOException) {
        0L
    }
}
