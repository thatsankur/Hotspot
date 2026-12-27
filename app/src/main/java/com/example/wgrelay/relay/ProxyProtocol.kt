package com.example.wgrelay.relay

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.UnknownHostException

internal data class Destination(val host: String, val port: Int, val ipv4Only: Boolean = false)

internal enum class ProxyProtocol {
    SOCKS5, HTTP_CONNECT;

    fun request(input: DataInputStream, output: OutputStream): Destination? = when (this) {
        SOCKS5 -> socksRequest(input, output)
        HTTP_CONNECT -> httpRequest(input, output)
    }

    fun connected(output: OutputStream, bound: InetSocketAddress) {
        if (this == HTTP_CONNECT) {
            httpReply(output, "200 Connection Established")
            return
        }
        val address = bound.address.address
        val type: Byte = if (address.size == 4) 1 else 4
        output.write(
            byteArrayOf(5, 0, 0, type) + address +
                byteArrayOf((bound.port shr 8).toByte(), bound.port.toByte()),
        )
    }

    fun connectFailed(output: OutputStream, error: IOException) {
        if (this == SOCKS5) {
            val status = when (error) {
                is NoRouteToHostException -> 3
                is UnknownHostException -> 4
                is ConnectException -> 5
                else -> 1
            }
            socksReply(output, status)
        } else {
            httpReply(output, "502 Bad Gateway")
        }
    }

    private fun socksRequest(input: DataInputStream, output: OutputStream): Destination? {
        if (input.readUnsignedByte() != 5) return null
        val methods = input.readUnsignedByte()
        var acceptsNoAuth = false
        repeat(methods) {
            if (input.readUnsignedByte() == 0) acceptsNoAuth = true
        }
        output.write(byteArrayOf(5, if (acceptsNoAuth) 0 else -1))
        if (!acceptsNoAuth) return null

        val version = input.readUnsignedByte()
        val command = input.readUnsignedByte()
        val reserved = input.readUnsignedByte()
        val type = input.readUnsignedByte()
        when {
            version != 5 || reserved != 0 -> return socksError(output, 1)
            command != 1 -> return socksError(output, 7)
        }
        val host = when (type) {
            1 -> List(4) { input.readUnsignedByte() }.joinToString(".")
            3 -> ByteArray(input.readUnsignedByte()).also(input::readFully).toString(Charsets.US_ASCII)
            else -> return socksError(output, 8)
        }
        val port = input.readUnsignedShort()
        if (!host.matches(hostname) || port == 0) return socksError(output, 1)
        return Destination(host, port, ipv4Only = type == 1)
    }

    private fun socksError(output: OutputStream, code: Int): Destination? {
        socksReply(output, code)
        return null
    }

    private fun socksReply(output: OutputStream, code: Int) {
        output.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
    }

    private fun httpRequest(input: DataInputStream, output: OutputStream): Destination? {
        val header = ByteArray(16 * 1024)
        var length = 0
        while (length < header.size) {
            val byte = input.read()
            if (byte == -1) throw EOFException()
            header[length++] = byte.toByte()
            if (length >= 4 && header[length - 4] == 13.toByte() &&
                header[length - 3] == 10.toByte() && header[length - 2] == 13.toByte() && byte == 10
            ) break
        }
        val text = String(header, 0, length, Charsets.ISO_8859_1)
        if (!text.endsWith("\r\n\r\n")) {
            httpReply(output, "431 Request Header Fields Too Large")
            return null
        }

        val lines = text.dropLast(4).split("\r\n")
        val request = lines.first().split(' ')
        if (
            request.size != 3 || request[2] !in listOf("HTTP/1.0", "HTTP/1.1") ||
            lines.drop(1).any { !headerName.matches(it.substringBefore(':', "")) ||
                it.substringAfter(':').any { char -> char < ' ' && char != '\t' || char == '\u007f' } }
        ) {
            httpReply(output, "400 Bad Request")
            return null
        }
        if (request[0] != "CONNECT") {
            httpReply(output, "405 Method Not Allowed", "Allow: CONNECT\r\n")
            return null
        }

        val match = authority.matchEntire(request[1])
        val port = match?.groupValues?.get(3)?.toIntOrNull()
        if (match == null || port == null || port !in 1..65535) {
            httpReply(output, "400 Bad Request")
            return null
        }
        val host = match.groupValues[1].ifEmpty { match.groupValues[2] }
        return Destination(host, port)
    }

    private fun httpReply(output: OutputStream, status: String, headers: String = "") {
        val errorHeaders = if (status.startsWith("200")) "" else "Connection: close\r\nContent-Length: 0\r\n"
        output.write("HTTP/1.1 $status\r\n$headers$errorHeaders\r\n".toByteArray(Charsets.US_ASCII))
    }

    companion object {
        private val hostname = Regex("[A-Za-z0-9_.-]{1,253}")
        private val authority = Regex("(?:([A-Za-z0-9_.-]{1,253})|\\[([0-9A-Fa-f:.]+)])[:]([0-9]{1,5})")
        private val headerName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    }
}
