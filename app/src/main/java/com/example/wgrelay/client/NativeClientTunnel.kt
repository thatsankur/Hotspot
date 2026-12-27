package com.example.wgrelay.client

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal data class ClientNetwork(val address: String, val prefix: Int, val dns: List<String>, val mtu: Int)

internal class NativeClientTunnel private constructor(
    private val process: Process,
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val protocol: ClientProtocol,
    private val config: ByteArray,
) {
    private val closed = AtomicBoolean()
    private var descriptor: ParcelFileDescriptor? = null

    fun attach(tunnel: ParcelFileDescriptor) {
        descriptor = tunnel
    }

    suspend fun awaitNetwork(): ClientNetwork = withContext(Dispatchers.IO) {
        output.write(config)
        output.writeByte('\n'.code)
        output.flush()
        val response = withTimeoutOrNull(25_000L) { readAnnouncement() }
            ?: throw ClientConnectionException("${protocol.label} timed out. Check the server endpoint.")
        try {
            val data = JSONObject(response)
            val suppliedDns = data.optJSONArray("dns")
            val dns = List(suppliedDns?.length() ?: 0) { checkNotNull(suppliedDns).getString(it) }
            ClientNetwork(
                data.getString("address"), data.getInt("prefix"),
                dns.ifEmpty { listOf("1.1.1.1") }, data.getInt("mtu"),
            )
        } catch (_: Exception) {
            throw ClientConnectionException("Could not read the network configuration from ${protocol.label}.")
        }
    }

    private suspend fun readAnnouncement(): String {
        val line = ByteArrayOutputStream()
        while (line.size() < 4096) {
            if (input.available() == 0) {
                if (!process.isAlive) break
                delay(50)
                continue
            }
            val next = input.read()
            if (next == '\n'.code) return line.toString(Charsets.UTF_8.name())
            if (next == -1) break
            line.write(next)
        }
        val advice = if (protocol == ClientProtocol.OPENVPN) "Check the inline UDP profile and server."
            else "Check the proxy address, port, and protocol."
        throw ClientConnectionException("${protocol.label} could not connect. $advice")
    }

    suspend fun relay() = coroutineScope {
        val fd = checkNotNull(descriptor).fileDescriptor
        launch(Dispatchers.IO) {
            try {
                upload(fd)
            } finally {
                close()
            }
        }
        launch(Dispatchers.IO) {
            try {
                download(fd)
            } finally {
                close()
            }
        }
    }

    private suspend fun upload(fd: FileDescriptor) {
        val packet = ByteArray(65535)
        val ready = pollDescriptor(fd, OsConstants.POLLIN)
        while (currentCoroutineContext().isActive && !closed.get()) {
            if (Os.poll(arrayOf(ready), 200) == 0) continue
            val count = try {
                Os.read(fd, packet, 0, packet.size)
            } catch (failure: ErrnoException) {
                if (failure.errno == OsConstants.EAGAIN) continue
                throw failure
            }
            if (count <= 0) return
            output.writeShort(count)
            output.write(packet, 0, count)
            output.flush()
        }
    }

    private suspend fun download(fd: FileDescriptor) {
        val packet = ByteArray(65535)
        val ready = pollDescriptor(fd, OsConstants.POLLOUT)
        while (currentCoroutineContext().isActive && !closed.get()) {
            val count = input.readUnsignedShort()
            if (count == 0) throw IOException("Empty tunnel packet")
            input.readFully(packet, 0, count)
            while (currentCoroutineContext().isActive && !closed.get()) {
                try {
                    if (Os.write(fd, packet, 0, count) != count) throw IOException("Incomplete tunnel packet")
                    break
                } catch (failure: ErrnoException) {
                    if (failure.errno != OsConstants.EAGAIN) throw failure
                    Os.poll(arrayOf(ready), 200)
                }
            }
        }
    }

    private fun pollDescriptor(fd: FileDescriptor, events: Int) = StructPollfd().apply {
        this.fd = fd
        this.events = events.toShort()
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        process.destroyForcibly()
        runCatching { descriptor?.close() }
    }

    companion object {
        fun start(context: Context, request: ClientRequest, endpoint: ClientEndpoint): NativeClientTunnel {
            val executable = File(context.applicationInfo.nativeLibraryDir, "libwgrelayvpn.so")
            val process = ProcessBuilder(executable.path, "connect")
                .redirectError(File("/dev/null"))
                .start()
            try {
                val input = DataInputStream(BufferedInputStream(process.inputStream))
                val output = DataOutputStream(BufferedOutputStream(process.outputStream))
                val config = JSONObject()
                    .put("protocol", request.protocol.name.lowercase())
                    .put("host", endpoint.host)
                    .put("port", request.port)
                endpoint.source?.let { config.put("localIp", it) }
                if (request.protocol == ClientProtocol.OPENVPN) config.put("profile", request.value)
                // Write from the IO dispatcher in awaitNetwork so large profiles never block the UI.
                return NativeClientTunnel(process, input, output, request.protocol, config.toString().toByteArray())
            } catch (failure: Exception) {
                process.destroyForcibly()
                throw failure
            }
        }
    }
}
