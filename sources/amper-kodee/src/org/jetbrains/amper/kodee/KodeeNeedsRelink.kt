/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

/**
 * The needs-relink protocol between the native VM's reload gate and the toolchain's
 * KIR sync loop (the fix for "first hot use of a glue-missing external kills the
 * app"): when a hot module references externals the VM cannot resolve, the reload
 * is REFUSED — the app keeps the previous code — and the VM leaves [MARKER_NAME]
 * next to the KIR files it watches, carrying the missing externals in the exact
 * spelling of the runtime's "cannot resolve" message. The sync loop reads it,
 * regenerates the glue slice + relinks the binary, and relaunches the app; the
 * refused module then applies with the fresh glue serving the externals.
 */
object KodeeNeedsRelink {

    /** written by KnMain's watch worker into the kir dir; must match its spelling */
    const val MARKER_NAME = "needs-relink.json"

    /**
     * The missing externals from a marker's JSON: {"missing":["...", ...]}. Hand-built
     * by the VM (no JSON library on Kotlin/Native); reads best-effort — an empty or
     * malformed marker is "nothing missing" (the sync loop logs and ignores it).
     * Only the VALUES inside the missing array match — the "missing" key itself is a
     * quoted string too, so the array's [ , ] bounds are located first.
     */
    fun parseMarker(text: String): List<String> {
        val key = text.indexOf("\"missing\"")
        if (key < 0) return emptyList()
        val open = text.indexOf('[', key)
        val close = if (open < 0) -1 else text.indexOf(']', open)
        if (open < 0 || close < 0) return emptyList()
        return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")
            .findAll(text.substring(open + 1, close))
            .map { it.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\") }
            .toList()
    }
}
