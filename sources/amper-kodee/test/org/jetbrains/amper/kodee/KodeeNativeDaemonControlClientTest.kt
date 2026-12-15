/*
 * Copyright 2000-2026 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.kodee

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KodeeNativeDaemonControlClientTest {

    @Test
    fun `no control port file means no control surface`( @TempDir dir: Path) {
        assertNull(KodeeNativeDaemonControlClient.controlPort(dir))
        assertNull(KodeeNativeDaemonControlClient.status(dir))
        assertNull(KodeeNativeDaemonControlClient.compile(dir))
    }

    @Test
    fun `a garbage control port file is not a port`( @TempDir dir: Path) {
        dir.resolve("control.port").writeText("not-a-port")
        assertNull(KodeeNativeDaemonControlClient.controlPort(dir))
    }

    @Test
    fun `status reads the daemon's status document`( @TempDir dir: Path) {
        withFakeControlServer(dir, java.util.concurrent.atomic.AtomicBoolean(false)) { port ->
            dir.resolve("control.port").writeText(port.toString())
            assertEquals("""{"wave":1,"state":"GREEN"}""", KodeeNativeDaemonControlClient.status(dir))
        }
    }

    @Test
    fun `compile posts to the control endpoint and answers with the wave document`( @TempDir dir: Path) {
        val sawCompile = java.util.concurrent.atomic.AtomicBoolean(false)
        withFakeControlServer(dir, sawCompile) { port ->
            dir.resolve("control.port").writeText(port.toString())
            assertEquals("""{"wave":2,"state":"RED","errors":"boom"}""", KodeeNativeDaemonControlClient.compile(dir))
            assertTrue(sawCompile.get(), "compile() must POST /hot/compile")
        }
    }

    /** A minimal stand-in for the hotproject daemon's control server. */
    private fun withFakeControlServer(stateDir: Path, sawCompile: java.util.concurrent.atomic.AtomicBoolean, body: (Int) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/hot/status") { exchange ->
            val bytes = """{"wave":1,"state":"GREEN"}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.createContext("/hot/compile") { exchange ->
            sawCompile.set(true)
            exchange.requestBody.readBytes()
            val bytes = """{"wave":2,"state":"RED","errors":"boom"}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        try {
            body(server.address.port)
        } finally {
            server.stop(0)
            Files.deleteIfExists(stateDir.resolve("control.port"))
        }
    }
}
