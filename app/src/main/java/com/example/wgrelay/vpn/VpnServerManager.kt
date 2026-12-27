package com.example.wgrelay.vpn

import android.content.Context
import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyPair
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class VpnProtocol(val title: String, val defaultPort: Int, val subnet: String) {
    WIREGUARD("WireGuard", 51820, "10.74.0.0/24"),
    OPENVPN("OpenVPN", 1194, "10.75.0.0/24"),
}

data class VpnPeer(val title: String, val index: Int)

class VpnServerManager(context: Context) {
    private val prefs = context.getSharedPreferences("vpn_servers", Context.MODE_PRIVATE)
    private val executable = File(context.applicationInfo.nativeLibraryDir, "libwgrelayvpn.so")

    fun port(protocol: VpnProtocol): Int = prefs.getInt("${protocol.name}_port", protocol.defaultPort)

    fun setPort(protocol: VpnProtocol, port: Int) {
        require(port in 1..65535)
        prefs.edit().putInt("${protocol.name}_port", port).apply()
    }

    fun peers(protocol: VpnProtocol): List<VpnPeer> {
        val entries = entries(protocol)
        return List(entries.length()) { VpnPeer(entries.getJSONObject(it).getString("name"), it) }
    }

    suspend fun addPeer(protocol: VpnProtocol, name: String) = withContext(Dispatchers.IO) {
        val entries = entries(protocol)
        require(entries.length() < MAX_PEERS) { "This server supports up to $MAX_PEERS saved clients." }
        val title = name.trim()
        require(title.length in 1..40 && title.none(Char::isISOControl)) { "Enter a client name of up to 40 characters." }
        val peer = when (protocol) {
            VpnProtocol.WIREGUARD -> JSONObject()
                .put("key", KeyPair().privateKey.toBase64())
            VpnProtocol.OPENVPN -> {
                val authority = authority().getJSONObject("authority")
                command(
                    "openvpn-client",
                    JSONObject()
                        .put("ca", authority.getString("cert"))
                        .put("key", authority.getString("key"))
                        .put("client", title),
                )
            }
        }
        entries.put(peer.put("name", title))
        check(prefs.edit().putString("${protocol.name}_peers", entries.toString()).commit())
    }

    fun profile(protocol: VpnProtocol, peer: VpnPeer, address: String, listenPort: Int): String {
        val entry = entries(protocol).getJSONObject(peer.index)
        return when (protocol) {
            VpnProtocol.WIREGUARD -> """
                [Interface]
                PrivateKey = ${entry.getString("key")}
                Address = 10.74.0.${peer.index + 2}/32
                DNS = 1.1.1.1
                MTU = 1280

                [Peer]
                PublicKey = ${wireGuardKeys().publicKey.toBase64()}
                Endpoint = $address:$listenPort
                AllowedIPs = 0.0.0.0/0
                PersistentKeepalive = 25
            """.trimIndent() + "\n"
            VpnProtocol.OPENVPN -> buildString {
                val authority = storedAuthority().getJSONObject("authority")
                appendLine("client")
                appendLine("dev tun")
                appendLine("proto udp")
                appendLine("remote $address $listenPort")
                appendLine("remote-cert-tls server")
                appendLine("verify-x509-name \"Hotspot Relay\" name")
                appendLine("redirect-gateway def1")
                appendLine("data-ciphers AES-256-GCM")
                appendLine("auth-nocache")
                appendLine("<ca>\n${authority.getString("cert").trim()}\n</ca>")
                appendLine("<cert>\n${entry.getString("cert").trim()}\n</cert>")
                appendLine("<key>\n${entry.getString("key").trim()}\n</key>")
            }
        }
    }

    suspend fun start(protocol: VpnProtocol, address: String, listenPort: Int): Process =
        withContext(Dispatchers.IO) {
            val peerList = entries(protocol)
            require(peerList.length() > 0) { "Add at least one client first." }
            val config = JSONObject()
                .put("protocol", protocol.name.lowercase())
                .put("listenIp", address)
                .put("port", listenPort)
                .put("subnet", protocol.subnet)
            when (protocol) {
                VpnProtocol.WIREGUARD -> {
                    val wireGuard = buildString {
                        appendLine("private_key=${wireGuardKeys().privateKey.toHex()}")
                        appendLine("replace_peers=true")
                        for (index in 0 until peerList.length()) {
                            val key = Key.fromBase64(peerList.getJSONObject(index).getString("key"))
                            appendLine("public_key=${KeyPair(key).publicKey.toHex()}")
                            appendLine("allowed_ip=10.74.0.${index + 2}/32")
                        }
                    }
                    config.put("wireGuard", wireGuard)
                }
                VpnProtocol.OPENVPN -> {
                    val pki = authority()
                    val identity = pki.getJSONObject("server")
                    config.put("ca", pki.getJSONObject("authority").getString("cert"))
                    config.put("cert", identity.getString("cert"))
                    config.put("key", identity.getString("key"))
                }
            }

            val process = spawn("serve", config)
            try {
                val reader = process.inputStream.bufferedReader()
                repeat(80) {
                    if (reader.ready() && reader.readLine() == "READY") return@withContext process
                    if (!process.isAlive) throw IOException("Could not listen on UDP port $listenPort.")
                    delay(100)
                }
                throw IOException("VPN server startup timed out.")
            } catch (e: Exception) {
                stop(process)
                throw e
            }
        }

    fun stop(process: Process) {
        process.destroy()
        if (!process.waitFor(500, TimeUnit.MILLISECONDS)) process.destroyForcibly()
    }

    private fun command(action: String, config: JSONObject? = null): JSONObject {
        val process = spawn(action, config)
        try {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.waitFor() != 0) throw IOException("Could not generate OpenVPN credentials.")
            return JSONObject(output)
        } finally {
            if (process.isAlive) stop(process)
        }
    }

    private fun spawn(action: String, input: JSONObject?): Process {
        if (!executable.canExecute()) throw IOException("The VPN server engine is unavailable for this device.")
        return ProcessBuilder(executable.path, action).redirectErrorStream(true).start().also { process ->
            try {
                process.outputStream.use { stream ->
                    if (input != null) stream.write(input.toString().toByteArray(Charsets.UTF_8))
                }
            } catch (e: IOException) {
                stop(process)
                throw e
            }
        }
    }

    private fun entries(protocol: VpnProtocol) = JSONArray(prefs.getString("${protocol.name}_peers", "[]"))

    @Synchronized
    private fun wireGuardKeys(): KeyPair {
        val saved = prefs.getString("wg_private_key", null)
        if (saved != null) return KeyPair(Key.fromBase64(saved))
        return KeyPair().also { key ->
            check(prefs.edit().putString("wg_private_key", key.privateKey.toBase64()).commit())
        }
    }

    private fun storedAuthority(): JSONObject = JSONObject(checkNotNull(prefs.getString("openvpn_pki", null)))

    @Synchronized
    private fun authority(): JSONObject {
        if (prefs.contains("openvpn_pki")) return storedAuthority()
        val generated = command("openvpn-init")
        check(prefs.edit().putString("openvpn_pki", generated.toString()).commit())
        return generated
    }

    companion object {
        private const val MAX_PEERS = 64
    }
}
