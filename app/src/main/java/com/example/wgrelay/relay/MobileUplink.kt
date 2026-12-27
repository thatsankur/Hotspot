package com.example.wgrelay.relay

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException

class MobileUplink(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    fun activeNetwork(): Network? {
        val active = connectivity.activeNetwork ?: return null
        val caps = connectivity.getNetworkCapabilities(active) ?: return null
        return active.takeIf {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }

    fun connect(host: String, port: Int, ipv4Only: Boolean, newSocket: () -> Socket): Socket {
        val network = activeNetwork() ?: throw SocketException("Mobile data is unavailable")
        val literal = runCatching { InetAddresses.parseNumericAddress(host) }.getOrNull()
        val addresses = if (literal != null) listOf(literal) else network.getAllByName(host).toList()
        var failure: IOException = SocketException("No reachable address")
        val deadline = System.nanoTime() + 10_000_000_000L
        for (address in addresses) {
            if (ipv4Only && address.address.size != 4) continue
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isMulticastAddress) continue
            val timeLeftMs = (deadline - System.nanoTime()) / 1_000_000L
            if (timeLeftMs <= 0) break
            val socket = newSocket()
            try {
                network.bindSocket(socket)
                socket.connect(InetSocketAddress(address, port), timeLeftMs.coerceAtMost(4_000).toInt())
                return socket
            } catch (e: IOException) {
                socket.close()
                failure = e
            }
        }
        throw failure
    }
}
