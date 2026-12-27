package com.example.wgrelay.relay

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class RelayStats(
    val activeStreams: Long = 0,
    val bytesUp: Long = 0,
    val bytesDown: Long = 0,
    val droppedConnections: Long = 0,
)

class HighVolumeRelayServer(
    private val maxStreams: Int = 32,
    private val socksPort: Int = 1080,
    private val httpPort: Int = 8080,
    private val connectUpstream: (String, Int, Boolean, () -> Socket) -> Socket,
) {
    init {
        require(maxStreams > 0)
    }

    private val stats = MutableStateFlow(RelayStats())
    val state = stats.asStateFlow()
    private val failure = MutableStateFlow<String?>(null)
    val error = failure.asStateFlow()

    private var current: Run? = null
    val ports: Pair<Int, Int>?
        @Synchronized get() = current?.let { it.socks.localPort to it.http.localPort }

    @Synchronized
    fun start(address: InetAddress, acceptsClient: (InetAddress) -> Boolean) {
        check(current == null)
        require(!address.isAnyLocalAddress)
        val socks = listen(address, socksPort)
        val http = try {
            listen(address, httpPort)
        } catch (e: IOException) {
            closeQuietly(socks)
            throw e
        }
        val run = Run(socks, http, acceptsClient)
        stats.value = RelayStats()
        failure.value = null
        current = run
        run.start()
    }

    @Synchronized
    fun stop() {
        val run = current ?: return
        current = null
        run.close()
        stats.value = run.snapshot().copy(activeStreams = 0)
    }

    private fun listen(address: InetAddress, port: Int): ServerSocket {
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(address, port), 64)
            return server
        } catch (e: Exception) {
            closeQuietly(server)
            throw e
        }
    }

    private inner class Run(
        val socks: ServerSocket,
        val http: ServerSocket,
        val acceptsClient: (InetAddress) -> Boolean,
    ) : Closeable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val permits = Semaphore(maxStreams)
        private val buffers = ArrayBlockingQueue<ByteArray>(maxStreams * 2)
        private val requests = executor("relay-request", maxStreams)
        private val replies = executor("relay-reply", maxStreams)
        private val sessions = ConcurrentHashMap.newKeySet<Session>()
        private val activeStreams = AtomicLong()
        private val bytesUp = AtomicLong()
        private val bytesDown = AtomicLong()
        private val dropped = AtomicLong()

        fun start() {
            scope.launch { accept(socks, ProxyProtocol.SOCKS5) }
            scope.launch { accept(http, ProxyProtocol.HTTP_CONNECT) }
            scope.launch {
                while (isActive) {
                    val now = System.nanoTime()
                    for (session in sessions) {
                        if (now - session.activity.get() >= IDLE_NANOS) session.close()
                    }
                    synchronized(this@HighVolumeRelayServer) {
                        if (current === this@Run) stats.value = snapshot()
                    }
                    delay(500)
                }
            }
        }

        fun snapshot() = RelayStats(activeStreams.get(), bytesUp.get(), bytesDown.get(), dropped.get())

        private fun accept(server: ServerSocket, protocol: ProxyProtocol) {
            try {
                while (scope.isActive) {
                    val client = server.accept()
                    if (!acceptsClient(client.inetAddress) || !permits.tryAcquire()) {
                        dropped.incrementAndGet()
                        closeQuietly(client)
                        continue
                    }
                    val session = Session(client)
                    sessions.add(session)
                    try {
                        requests.execute {
                            try {
                                serve(session, protocol)
                            } finally {
                                release(session)
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        dropped.incrementAndGet()
                        release(session)
                    }
                }
            } catch (_: IOException) {
                synchronized(this@HighVolumeRelayServer) {
                    if (current === this) failure.value = "${protocol.name} listener stopped unexpectedly."
                }
            }
        }

        private fun release(session: Session) {
            session.close()
            if (sessions.remove(session)) permits.release()
        }

        private fun serve(session: Session, protocol: ProxyProtocol) {
            val client = session.client
            try {
                tune(client)
                val input = DataInputStream(BufferedInputStream(client.getInputStream()))
                val output = client.getOutputStream()
                val destination = protocol.request(input, output) ?: return
                val upstream = try {
                    connectUpstream(destination.host, destination.port, destination.ipv4Only, session::newUpstream)
                } catch (e: IOException) {
                    protocol.connectFailed(output, e)
                    return
                }
                protocol.connected(output, InetSocketAddress(upstream.localAddress, upstream.localPort))
                activeStreams.incrementAndGet()
                try {
                    // A dedicated pool always has room for the reverse half of every admitted stream.
                    val upstreamInput = upstream.getInputStream()
                    val download = replies.submit { copy(upstreamInput, client, session, bytesDown) }
                    try {
                        copy(input, upstream, session, bytesUp)
                        download.get()
                    } catch (_: ExecutionException) {
                        session.close()
                    } catch (_: InterruptedException) {
                        session.close()
                        Thread.currentThread().interrupt()
                    }
                } finally {
                    activeStreams.decrementAndGet()
                }
            } catch (_: IOException) {
                // Closing the session also unblocks the opposite direction.
            } catch (_: RejectedExecutionException) {
                // Shutdown may race with reverse-direction submission.
            }
        }

        private fun copy(input: InputStream, destination: Socket, session: Session, counter: AtomicLong) {
            val buffer = buffers.poll() ?: ByteArray(BUFFER_SIZE)
            try {
                val output = destination.getOutputStream()
                while (!destination.isClosed) {
                    val count = try {
                        input.read(buffer)
                    } catch (_: SocketTimeoutException) {
                        // The shared idle timer allows active one-way transfers to continue.
                        continue
                    }
                    if (count < 0) {
                        destination.shutdownOutput()
                        return
                    }
                    output.write(buffer, 0, count)
                    session.activity.set(System.nanoTime())
                    counter.addAndGet(count.toLong())
                }
            } catch (_: IOException) {
                session.close()
            } finally {
                buffers.offer(buffer)
            }
        }

        override fun close() {
            scope.cancel()
            closeQuietly(socks)
            closeQuietly(http)
            requests.shutdownNow()
            replies.shutdownNow()
            for (session in sessions) release(session)
        }
    }

    private class Session(val client: Socket) : Closeable {
        val activity = AtomicLong(System.nanoTime())
        private var upstream: Socket? = null
        private var closed = false

        @Synchronized
        fun newUpstream(): Socket {
            if (closed) throw SocketException("Client session closed")
            closeQuietly(upstream)
            val socket = Socket()
            upstream = socket
            tune(socket)
            return socket
        }

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            closeQuietly(client)
            closeQuietly(upstream)
        }
    }

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
        private const val SOCKET_BUFFER_SIZE = 256 * 1024
        private const val IDLE_MS = 60_000
        private val IDLE_NANOS = TimeUnit.MILLISECONDS.toNanos(IDLE_MS.toLong())

        private fun executor(name: String, threads: Int) = ThreadPoolExecutor(
            threads,
            threads,
            30,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(threads),
            { task -> Thread(task, name).apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }

        private fun tune(socket: Socket) {
            socket.tcpNoDelay = true
            socket.sendBufferSize = SOCKET_BUFFER_SIZE
            socket.receiveBufferSize = SOCKET_BUFFER_SIZE
            socket.soTimeout = IDLE_MS
        }

        private fun closeQuietly(closeable: Closeable?) {
            try {
                closeable?.close()
            } catch (_: IOException) {
                // The socket is already being discarded.
            }
        }
    }
}
