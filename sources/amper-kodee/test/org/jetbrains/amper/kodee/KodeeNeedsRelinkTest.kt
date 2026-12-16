/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package org.jetbrains.amper.kodee

import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The needs-relink marker protocol (the fix for "first hot use of a glue-missing
 * external kills the app"): the native VM's reload gate refuses a module whose
 * externals the glue cannot resolve — the app keeps the previous code instead of
 * dying on the first call — and leaves this marker in the KIR dir it watches; the
 * toolchain's sync loop reads the missing externals, relinks, and relaunches the
 * app. The VM writes it with hand-built JSON (KnMain); this is the reader.
 */
class KodeeNeedsRelinkTest {

    @org.junit.jupiter.api.Test
    fun `parses the missing external list`() {
        val marker = ("{\"missing\":[\"external function 'androidx.compose.ui.graphics.drawscope::translate' (4 args)\", "
                + "\"external ctor 'kotlin.collections.ArrayList'\"]}")
        assertEquals(
            listOf(
                "external function 'androidx.compose.ui.graphics.drawscope::translate' (4 args)",
                "external ctor 'kotlin.collections.ArrayList'",
            ),
            KodeeNeedsRelink.parseMarker(marker),
        )
    }

    @org.junit.jupiter.api.Test
    fun `an empty or malformed marker reads as no missing externals`() {
        assertTrue(KodeeNeedsRelink.parseMarker("{\"missing\":[]}").isEmpty())
        assertTrue(KodeeNeedsRelink.parseMarker("").isEmpty())
        assertTrue(KodeeNeedsRelink.parseMarker("not json at all").isEmpty())
    }

    @org.junit.jupiter.api.Test
    fun `escaped quotes inside an external description survive the parse`() {
        val marker = "{\"missing\":[\"external function 'o\\\"wn::n' (1 args)\"]}"
        assertEquals(
            listOf("external function 'o\"wn::n' (1 args)"),
            KodeeNeedsRelink.parseMarker(marker),
        )
    }
}
