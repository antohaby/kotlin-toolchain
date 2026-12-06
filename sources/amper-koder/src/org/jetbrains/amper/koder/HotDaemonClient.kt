/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.koder

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * A minimal client for the hot compiler daemon's HTTP control API (loopback only).
 * All calls are short (sub-second connect/read timeouts): the daemon is local, and a
 * hung call means the daemon is gone, which callers treat as "not running".
 *
 * @see HotDaemonManager
 */
object HotDaemonClient {

    /** The daemon status document, or null if the daemon is not reachable. */
    fun status(controlPort: Int): String? = get(controlPort, "/hot/status")

    /** Runs one hot compile transaction synchronously; returns the result document, or null if unreachable. */
    fun compile(controlPort: Int): String? = post(controlPort, "/hot/compile", body = "")

    /** Points the daemon's green-artifact pushes at the given KoDeR application URL. */
    fun setTarget(controlPort: Int, url: String): Boolean =
        post(controlPort, "/hot/target", body = """{"url":"$url"}""") != null

    /** Asks the daemon to stop watching and exit. */
    fun exit(controlPort: Int): Boolean = post(controlPort, "/hot/exit", body = "") != null

    private fun get(port: Int, path: String): String? = request("GET", port, path, null)

    private fun post(port: Int, path: String, body: String): String? = request("POST", port, path, body)

    private fun request(method: String, port: Int, path: String, body: String?): String? {
        return try {
            val connection = URI("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection
            connection.requestMethod = method
            connection.connectTimeout = 1000
            connection.readTimeout = 10_000 // /hot/compile runs a whole compile transaction
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val response = connection.inputStream.bufferedReader().readText()
            connection.disconnect()
            response
        } catch (t: Throwable) {
            null
        }
    }
}
