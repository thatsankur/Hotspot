package com.example.wgrelay.hotspot

import java.net.Inet4Address
import java.net.InetAddress

class Ipv4Prefix private constructor(address: Int, val length: Int) {
    constructor(address: Inet4Address, length: Int) : this(address.bits(), length)

    init {
        require(length in 0..32)
    }

    private val network = address and mask(length)

    fun contains(address: InetAddress): Boolean =
        address is Inet4Address && (address.bits() and mask(length)) == network

    fun excluding(excluded: Ipv4Prefix): List<Ipv4Prefix> {
        if (excluded.includes(this)) return emptyList()
        if (!includes(excluded)) return listOf(this)

        val childLength = length + 1
        val left = Ipv4Prefix(network, childLength)
        val right = Ipv4Prefix(network or (1 shl (32 - childLength)), childLength)
        return left.excluding(excluded) + right.excluding(excluded)
    }

    override fun toString(): String = (3 downTo 0)
        .joinToString(".") { ((network ushr (it * 8)) and 0xff).toString() } + "/$length"

    private fun includes(other: Ipv4Prefix): Boolean =
        length <= other.length && (other.network and mask(length)) == network

    companion object {
        private fun mask(length: Int): Int = if (length == 0) 0 else -1 shl (32 - length)

        private fun Inet4Address.bits(): Int = address.fold(0) { result, byte ->
            (result shl 8) or (byte.toInt() and 0xff)
        }
    }
}
