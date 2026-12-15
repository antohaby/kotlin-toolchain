/*
 * Copyright 2000-2026 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.kodee

import java.nio.file.Files
import java.nio.file.Path

/**
 * A minimal client for the RESIDENT hotproject daemon's loopback control API — the native
 * twin of [HotDaemonClient]: the daemon of a kodee-native run publishes an ephemeral
 * control port in `<stateDir>/control.port` and serves
 *
 *   GET /hot/status  — the current status document (the same text as status.json:
 *                      per-unit state, full RED diagnostics, warnings)
 *   POST /hot/compile — force one wave NOW (synchronous) and answer with the document
 *                      the wave produced
 *
 * The state dir is `build-from-sources/kodee-native/<konan target>/` of the project.
 * A missing/garbage port file simply means "no control surface" (a daemon generation
 * that predates the control server): callers decide how to report that.
 */
object KodeeNativeDaemonControlClient {

    /** The daemon's control port, or null when the state dir has no live-looking port file. */
    fun controlPort(stateDir: Path): Int? {
        val portFile = stateDir.resolve("control.port")
        if (!Files.exists(portFile)) return null
        return portFile.toFile().readText().trim().toIntOrNull()
    }

    /** The current status document, or null when the daemon has no (reachable) control surface. */
    fun status(stateDir: Path): String? {
        val port = controlPort(stateDir) ?: return null
        return KodeeHttpClient.request("http://127.0.0.1:$port/hot/status")
    }

    /**
     * Forces one synchronous compile wave and answers with the status document the wave
     * produced (per-unit state, diagnostics included), or null when there is no reachable
     * control surface. Mirrors [HotDaemonClient.compile] of the JVM daemon.
     */
    fun compile(stateDir: Path): String? {
        val port = controlPort(stateDir) ?: return null
        return KodeeHttpClient.request("http://127.0.0.1:$port/hot/compile", method = "POST", body = "", timeoutMs = 300_000)
    }
}
