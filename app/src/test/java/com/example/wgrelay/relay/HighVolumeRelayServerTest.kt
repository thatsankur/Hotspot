package com.example.wgrelay.relay

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HighVolumeRelayServerTest {
    private val localhost = InetAddress.getByName("127.0.0.1")

    @Test(timeout = 30_000)
    fun socksTransfers64MiBAfterClientHalfCloses() = withRelay { relay, upstream ->
        val chunk = ByteArray(64 * 1024) { (it % 251).toByte() }
        val chunks = 512
        val expectedBytes = chunk.size.toLong() * chunks
        val expectedChecksum = CRC32().apply { repeat(chunks) { update(chunk) } }.value

        withPeer(upstream, handle = { peer ->
            assertEquals(expectedBytes to expectedChecksum, checksumUntilEof(peer.getInputStream()))
            repeat(chunks) { peer.getOutputStream().write(chunk) }
            peer.shutdownOutput()
        }) {
            client(relay.ports!!.first).use { socket ->
                openSocks(socket, upstream.localPort, domain = true)
                repeat(chunks) { socket.getOutputStream().write(chunk) }
                socket.shutdownOutput()
                assertEquals(expectedBytes to expectedChecksum, checksumUntilEof(socket.getInputStream()))
            }
        }
        await { relay.state.value.bytesDown == expectedBytes && relay.state.value.activeStreams == 0L }
        assertEquals(expectedBytes, relay.state.value.bytesUp)
    }

    @Test(timeout = 15_000)
    fun httpPreservesPipelinedBytesAndAcceptsDataAfterUpstreamHalfCloses() = withRelay { relay, upstream ->
        withPeer(upstream, handle = { peer ->
            val input = DataInputStream(peer.getInputStream())
            assertEquals("early", String(input.readNBytes(5), Charsets.US_ASCII))
            peer.getOutputStream().write("reply".toByteArray())
            peer.shutdownOutput()
            assertEquals("late", String(input.readBytes(), Charsets.US_ASCII))
        }) {
            client(relay.ports!!.second).use { socket ->
                val request = "CONNECT 127.0.0.1:${upstream.localPort} HTTP/1.1\r\nHost: test\r\n\r\nearly"
                socket.getOutputStream().write(request.toByteArray())
                val input = DataInputStream(socket.getInputStream())
                assertEquals("HTTP/1.1 200 Connection Established\r\n\r\n", readHeader(input))
                assertEquals("reply", String(input.readBytes(), Charsets.US_ASCII))
                socket.getOutputStream().write("late".toByteArray())
                socket.shutdownOutput()
            }
        }
        await { relay.state.value.bytesUp == 9L && relay.state.value.activeStreams == 0L }
        assertEquals(5L, relay.state.value.bytesDown)
    }

    @Test(timeout = 15_000)
    fun overloadDropsNewClientsAndStopClosesAnActiveStream() = withRelay(maxStreams = 1) { relay, upstream ->
        withPeer(upstream, handle = { peer ->
            assertEquals(-1, peer.getInputStream().read())
        }) {
            val (socksPort, httpPort) = relay.ports!!
            client(socksPort).use { admitted ->
                openSocks(admitted, upstream.localPort, domain = false)
                client(httpPort).use { dropped ->
                    assertEquals(-1, dropped.getInputStream().read())
                }
                await { relay.state.value.droppedConnections == 1L }
                relay.stop()
                assertEquals(-1, admitted.getInputStream().read())
                assertEquals(0L, relay.state.value.activeStreams)
            }

            relay.start(localhost) { it.isLoopbackAddress }
            assertEquals(0L, relay.state.value.droppedConnections)
        }
    }

    @Test(timeout = 15_000)
    fun invalidRequestsAreRejectedWithoutOpeningUpstream() = withRelay { relay, _ ->
        val (socksPort, httpPort) = relay.ports!!
        client(socksPort).use { socket ->
            socket.getOutputStream().write(byteArrayOf(5, 1, 2))
            assertTrue(DataInputStream(socket.getInputStream()).readNBytes(2).contentEquals(byteArrayOf(5, -1)))
        }
        client(httpPort).use { socket ->
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray())
            assertTrue(readHeader(DataInputStream(socket.getInputStream())).startsWith("HTTP/1.1 405"))
        }
        client(httpPort).use { socket ->
            socket.getOutputStream().write("CONNECT test:443 HTTP/1.1\r\nX-Test: ".toByteArray())
            socket.getOutputStream().write(ByteArray(16 * 1024) { 'a'.code.toByte() })
            assertTrue(readHeader(DataInputStream(socket.getInputStream())).startsWith("HTTP/1.1 431"))
        }
    }

    private fun withRelay(maxStreams: Int = 4, block: (HighVolumeRelayServer, ServerSocket) -> Unit) {
        ServerSocket(0, 4, localhost).use { upstream ->
            upstream.soTimeout = 6_000
            val relay = HighVolumeRelayServer(maxStreams, socksPort = 0, httpPort = 0) { host, port, _, socket ->
                if (port != upstream.localPort) throw SocketException("Unexpected destination")
                socket().apply { connect(InetSocketAddress(host, port), 3_000) }
            }
            relay.start(localhost) { it.isLoopbackAddress }
            try {
                block(relay, upstream)
            } finally {
                relay.stop()
            }
        }
    }

    private fun withPeer(server: ServerSocket, handle: (Socket) -> Unit, client: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val peer = executor.submit {
                server.accept().use {
                    it.soTimeout = 6_000
                    handle(it)
                }
            }
            client()
            peer.get(8, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun client(port: Int): Socket = Socket(localhost, port).apply { soTimeout = 6_000 }

    private fun openSocks(socket: Socket, port: Int, domain: Boolean) {
        val output = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())
        output.write(byteArrayOf(5, 1, 0))
        assertEquals(5, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
        if (domain) {
            val name = "localhost".toByteArray(Charsets.US_ASCII)
            output.write(byteArrayOf(5, 1, 0, 3, name.size.toByte()))
            output.write(name)
        } else {
            output.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1))
        }
        output.write(byteArrayOf((port shr 8).toByte(), port.toByte()))
        val response = ByteArray(10).also(input::readFully)
        assertEquals(5, response[0].toInt())
        assertEquals(0, response[1].toInt())
    }

    private fun readHeader(input: DataInputStream): String {
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0) throw EOFException()
            header.append(byte.toChar())
        }
        return header.toString()
    }

    private fun checksumUntilEof(input: InputStream): Pair<Long, Long> {
        val buffer = ByteArray(64 * 1024)
        val checksum = CRC32()
        var bytes = 0L
        while (true) {
            val count = input.read(buffer)
            if (count == -1) return bytes to checksum.value
            bytes += count
            checksum.update(buffer, 0, count)
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(condition())
    }
}
