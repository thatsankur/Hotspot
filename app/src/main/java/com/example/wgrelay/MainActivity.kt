package com.example.wgrelay

import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
import com.example.wgrelay.client.ClientDashboard
import com.example.wgrelay.client.ClientDraft
import com.example.wgrelay.client.ClientVpnService
import com.example.wgrelay.admin.DeviceOwnerHelper
import com.example.wgrelay.hotspot.ConfiguredHotspotApi
import com.example.wgrelay.hotspot.HotspotCredentials
import com.example.wgrelay.service.RelayForegroundService
import com.example.wgrelay.service.RelayPhase
import com.example.wgrelay.service.RelaySettings
import com.example.wgrelay.service.ServiceSnapshot
import com.example.wgrelay.vpn.VpnPeer
import com.example.wgrelay.vpn.VpnProtocol
import com.example.wgrelay.vpn.VpnServerManager
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AppMode { HOME, SERVER, CLIENT }

private enum class TabTarget(val label: String, val protocol: VpnProtocol? = null) {
    HOTSPOT("Hotspot"),
    PROXY("SOCKS5"),
    WIREGUARD("WireGuard", VpnProtocol.WIREGUARD),
    OPENVPN("OpenVPN", VpnProtocol.OPENVPN),
}

class MainActivity : ComponentActivity() {
    private lateinit var settings: RelaySettings
    private lateinit var deviceOwner: DeviceOwnerHelper
    private lateinit var vpn: VpnServerManager
    private var isOwner by mutableStateOf(false)
    private var uninstallBlocked by mutableStateOf(false)
    private var pendingTarget by mutableStateOf<TabTarget?>(null)
    private var message by mutableStateOf<String?>(null)

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) dispatch()
        else fail("Approve Android’s VPN request to use the WireGuard uplink.")
    }

    private val hotspotConsent = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (DeviceOwnerHelper.canStartHotspot(this)) requestNotificationPermission()
        else fail("Grant hotspot permission in Android Settings.")
    }

    private val notificationConsent = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestVpnConsent()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        settings = RelaySettings(this)
        deviceOwner = DeviceOwnerHelper(this)
        vpn = VpnServerManager(this)
        pendingTarget = savedInstanceState?.getString("pending")?.let(TabTarget::valueOf)
        val clientDraft = ViewModelProvider(this)[ClientDraft::class.java]
        setContent {
            var mode by rememberSaveable { mutableStateOf(AppMode.HOME) }
            val client by ClientVpnService.status.collectAsStateWithLifecycle()
            val snapshot by RelayForegroundService.snapshot.collectAsStateWithLifecycle()
            val colors = if (isSystemInDarkTheme()) {
                darkColorScheme(primary = Color(0xFF8ED9BE), secondaryContainer = Color(0xFF243F35))
            } else {
                lightColorScheme(
                    primary = Color(0xFF17654F),
                    secondaryContainer = Color(0xFFD7EFE5),
                    background = Color(0xFFF5F8F6),
                    surface = Color(0xFFF5F8F6),
                )
            }
            MaterialTheme(colorScheme = colors) {
                val back = { mode = AppMode.HOME }
                BackHandler(mode != AppMode.HOME, onBack = back)
                when (mode) {
                    AppMode.HOME -> Scaffold { padding ->
                        Column(
                            modifier = Modifier.fillMaxSize().padding(padding)
                                .verticalScroll(rememberScrollState()).padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Text("HotShare", style = MaterialTheme.typography.headlineLarge)
                            Text("Choose how to use this device.")
                            Button(onClick = { mode = AppMode.SERVER }, modifier = Modifier.fillMaxWidth()) {
                                Text("Server")
                            }
                            Text(
                                if (snapshot.phase != RelayPhase.IDLE) "Server is running"
                                else "Share a hotspot, proxy, or VPN with other devices.",
                            )
                            Button(onClick = { mode = AppMode.CLIENT }, modifier = Modifier.fillMaxWidth()) {
                                Text("Client")
                            }
                            Text(
                                client.protocol?.let {
                                    if (client.connected) "${it.label} connected" else "${it.label} starting"
                                } ?: "Join Wi-Fi or connect to a proxy or VPN.",
                            )
                        }
                    }
                    AppMode.SERVER -> Dashboard(snapshot, back)
                    AppMode.CLIENT -> ClientDashboard(clientDraft, snapshot.phase != RelayPhase.IDLE, back)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isOwner = deviceOwner.isDeviceOwner
        uninstallBlocked = deviceOwner.isUninstallBlocked
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pending", pendingTarget?.name)
        super.onSaveInstanceState(outState)
    }

    @Composable
    private fun Dashboard(snapshot: ServiceSnapshot, back: () -> Unit) {
        var tab by rememberSaveable { mutableStateOf(TabTarget.HOTSPOT) }
        var qr by remember { mutableStateOf<ConnectionShare?>(null) }
        Scaffold { padding ->
            Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
                TextButton(onClick = back) { Text("Back to modes") }
                Text(
                    "HotShare Server",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(start = 20.dp, top = 18.dp, bottom = 12.dp),
                )
                TabRow(selectedTabIndex = tab.ordinal) {
                    for (target in TabTarget.entries) {
                        Tab(
                            selected = tab == target,
                            onClick = {
                                tab = target
                                message = null
                            },
                            modifier = Modifier.height(48.dp),
                        ) {
                            Text(target.label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        }
                    }
                }
                Column(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    listOfNotNull(message, snapshot.error).distinct().forEach {
                        Text(it, color = MaterialTheme.colorScheme.error)
                    }
                    when (tab) {
                        TabTarget.HOTSPOT -> HotspotTab(snapshot) { qr = it }
                        TabTarget.PROXY -> ProxyTab(snapshot) { qr = it }
                        TabTarget.WIREGUARD, TabTarget.OPENVPN -> VpnTab(
                            tab, checkNotNull(tab.protocol), snapshot,
                        ) { qr = it }
                    }
                }
            }
        }
        qr?.let { share ->
            QrDialog(share, dismiss = { qr = null }) { bitmap ->
                lifecycleScope.launch {
                    try {
                        shareQr(this@MainActivity, share.title, bitmap)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        qr = null
                        message = "Could not share the QR image."
                    }
                }
            }
        }
    }

    @Composable
    private fun HotspotTab(snapshot: ServiceSnapshot, showQr: (ConnectionShare) -> Unit) {
        var autoStart by remember { mutableStateOf(settings.autoStart) }
        var saved by remember { mutableStateOf(settings.hotspotCredentials) }
        val supportsCustom = ConfiguredHotspotApi.available
        var manual by remember { mutableStateOf(supportsCustom && saved != null) }
        var ssid by remember { mutableStateOf(saved?.ssid.orEmpty()) }
        var passphrase by remember { mutableStateOf(saved?.passphrase.orEmpty()) }
        val running = snapshot.phase != RelayPhase.IDLE
        val custom = if (manual) HotspotCredentials.from(ssid, passphrase) else null
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.secondaryContainer,
        ) {
            Text(
                if (isOwner) "Device Owner active" else "Device Owner inactive",
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelLarge,
            )
        }
        ServerButton(
            running = running,
            enabled = pendingTarget == null && snapshot.phase != RelayPhase.STOPPING &&
                (running || !manual || custom != null),
            label = "hotspot",
            onStart = {
                if (supportsCustom) {
                    settings.hotspotCredentials = custom
                    saved = custom
                }
                start(TabTarget.HOTSPOT)
            },
            onStop = { RelayForegroundService.requestStop(this) },
        )
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Detail("Status", when (snapshot.phase) {
                    RelayPhase.IDLE -> "Stopped"
                    RelayPhase.STARTING -> "Starting"
                    RelayPhase.RUNNING -> "Active"
                    RelayPhase.RECOVERING -> "Reconnecting"
                    RelayPhase.STOPPING -> "Stopping"
                })
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        snapshot.hotspot.ssid?.let { Detail("Wi-Fi network", it) }
                        snapshot.hotspot.passphrase?.let { Detail("Passphrase", it) }
                        snapshot.hotspot.address?.let { Detail("Hotspot address", it) }
                    }
                }
                snapshot.hotspot.ssid?.let { ssid ->
                    ShareButtons(wifiConnection(ssid, snapshot.hotspot.passphrase), showQr)
                }
            }
        }
        if (supportsCustom) {
            Toggle("Set Wi-Fi name and password", manual, enabled = !running && pendingTarget == null) {
                manual = it
                if (!it) {
                    settings.hotspotCredentials = null
                    saved = null
                }
            }
            if (manual) {
                val editable = !running && pendingTarget == null
                OutlinedTextField(
                    value = ssid,
                    onValueChange = { ssid = it },
                    label = { Text("Wi-Fi name") },
                    supportingText = { Text("Up to 32 UTF-8 bytes.") },
                    isError = ssid.isNotEmpty() && !HotspotCredentials.validSsid(ssid),
                    enabled = editable,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("Wi-Fi password") },
                    supportingText = { Text("Use 8 to 63 printable ASCII characters.") },
                    isError = passphrase.isNotEmpty() && !HotspotCredentials.validPassphrase(passphrase),
                    enabled = editable,
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                val alreadySaved = custom != null && ssid == saved?.ssid && passphrase == saved?.passphrase
                OutlinedButton(
                    enabled = editable && custom != null && !alreadySaved,
                    onClick = {
                        settings.hotspotCredentials = custom
                        saved = custom
                        message = null
                    },
                ) { Text(if (alreadySaved) "Wi-Fi details saved" else "Save Wi-Fi details") }
            }
        } else {
            Text(
                "This Android version generates the Wi-Fi name and password. Custom details require API 36.1 or later.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Toggle("Auto-start on boot", autoStart) {
            autoStart = it
            settings.autoStart = it
        }
        if (isOwner) {
            Toggle("Block uninstall", uninstallBlocked) { blocked ->
                if (deviceOwner.setUninstallBlocked(blocked)) uninstallBlocked = blocked
                else message = "Android did not change the uninstall policy."
            }
        }
    }

    @Composable
    private fun ProxyTab(snapshot: ServiceSnapshot, showQr: (ConnectionShare) -> Unit) {
        var socks by remember { mutableStateOf(settings.socksPort.toString()) }
        var http by remember { mutableStateOf(settings.httpPort.toString()) }
        var viaVpn by remember { mutableStateOf(settings.proxyViaWireGuard) }
        var config by remember { mutableStateOf(settings.config) }
        val running = snapshot.servers.socksPort != null
        val socksPort = validPort(socks)
        val httpPort = validPort(http)
        PortField("SOCKS5 TCP port", socks, !running) {
            socks = it
            validPort(it)?.let { port -> settings.socksPort = port }
        }
        PortField("HTTP CONNECT TCP port", http, !running) {
            http = it
            validPort(it)?.let { port -> settings.httpPort = port }
        }
        if (socksPort != null && socksPort == httpPort) {
            Text("Use different ports for the two proxies.", color = MaterialTheme.colorScheme.error)
        }
        Toggle("Use an upstream WireGuard tunnel", viaVpn, enabled = !running) {
            viaVpn = it
            settings.proxyViaWireGuard = it
        }
        if (viaVpn) {
            OutlinedTextField(
                value = config,
                onValueChange = {
                    config = it
                    settings.config = it
                },
                label = { Text("WireGuard uplink configuration") },
                enabled = !running,
                modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                minLines = 4,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                ),
            )
            Detail("WireGuard uplink", if (snapshot.wireGuard.connected) "Up" else "Down")
        }
        ServerButton(
            running = running,
            enabled = pendingTarget == null && (running ||
                socksPort != null && httpPort != null && socksPort != httpPort && (!viaVpn || config.isNotBlank())),
            label = "proxies",
            onStart = {
                settings.socksPort = checkNotNull(socksPort)
                settings.httpPort = checkNotNull(httpPort)
                start(TabTarget.PROXY)
            },
            onStop = { RelayForegroundService.requestProxy(this, false) },
        )
        val address = snapshot.hotspot.address
        val activePort = snapshot.servers.socksPort
        if (address != null && activePort != null) {
            val socksUri = "socks5://$address:$activePort"
            val share = ConnectionShare(
                "SOCKS5 connection",
                "$socksUri\nHTTP CONNECT: $address:${snapshot.servers.httpPort}",
                socksUri,
            )
            SelectionContainer { Text(share.text) }
            ShareButtons(share, showQr)
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val stats = snapshot.servers.relay
                Detail("Active streams", stats.activeStreams.toString())
                Detail("Uploaded", formatBytes(stats.bytesUp))
                Detail("Downloaded", formatBytes(stats.bytesDown))
                Detail("Dropped connections", stats.droppedConnections.toString())
            }
        }
    }

    @Composable
    private fun VpnTab(
        target: TabTarget,
        protocol: VpnProtocol,
        snapshot: ServiceSnapshot,
        showQr: (ConnectionShare) -> Unit,
    ) {
        var portText by remember(protocol) { mutableStateOf(vpn.port(protocol).toString()) }
        var name by remember(protocol) { mutableStateOf("") }
        var peers by remember(protocol) { mutableStateOf(vpn.peers(protocol)) }
        var generating by remember(protocol) { mutableStateOf(false) }
        val runningPort = snapshot.servers.vpnPorts[protocol]
        val running = runningPort != null
        val parsedPort = validPort(portText)
        PortField("${protocol.title} UDP port", portText, !running) {
            portText = it
            validPort(it)?.let { port -> vpn.setPort(protocol, port) }
        }

        ServerButton(
            running = running,
            enabled = pendingTarget == null && (running || parsedPort != null && peers.isNotEmpty() && !generating),
            label = "${protocol.title} server",
            onStart = {
                vpn.setPort(protocol, checkNotNull(parsedPort))
                start(target)
            },
            onStop = { RelayForegroundService.requestVpn(this, protocol, false) },
        )
        Detail("Status", if (running) "Listening on UDP $runningPort" else "Stopped")

        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(40) },
            label = { Text("Client name") },
            singleLine = true,
            enabled = !running && !generating,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = !running && !generating && name.isNotBlank(),
            onClick = {
                generating = true
                message = null
                val title = name
                lifecycleScope.launch {
                    try {
                        vpn.addPeer(protocol, title)
                        peers = vpn.peers(protocol)
                        name = ""
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        message = e.message ?: "Could not create a client profile."
                    } finally {
                        generating = false
                    }
                }
            },
        ) { Text(if (generating) "Creating profile…" else "Add client") }

        for (peer in peers) {
            val address = snapshot.hotspot.address
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(peer.title, style = MaterialTheme.typography.titleSmall)
                    if (address != null && parsedPort != null) {
                        PeerShare(protocol, peer, address, parsedPort, showQr)
                    } else {
                        Text("Start the hotspot to export this profile.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }

    @Composable
    private fun PeerShare(
        protocol: VpnProtocol,
        peer: VpnPeer,
        address: String,
        port: Int,
        showQr: (ConnectionShare) -> Unit,
    ) {
        val createShare = {
            ConnectionShare("${protocol.title} · ${peer.title}", vpn.profile(protocol, peer, address, port))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { shareText(this@MainActivity, createShare()) }) { Text("Share profile") }
            OutlinedButton(onClick = { showQr(createShare()) }) { Text("QR code") }
        }
    }

    @Composable
    private fun ShareButtons(share: ConnectionShare, showQr: (ConnectionShare) -> Unit) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { shareText(this@MainActivity, share) }) { Text("Share text") }
            OutlinedButton(onClick = { showQr(share) }) { Text("QR code") }
        }
    }

    private fun start(target: TabTarget) {
        if (pendingTarget != null) return
        if (ClientVpnService.status.value.protocol != null) {
            fail("Disconnect the HotShare client before starting the server.")
            return
        }
        pendingTarget = target
        message = null
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { deviceOwner.grantRuntimePermissions(settings.autoStart) }
            if (DeviceOwnerHelper.canStartHotspot(this@MainActivity)) requestNotificationPermission()
            else hotspotConsent.launch(DeviceOwnerHelper.hotspotPermissions.toTypedArray())
        }
    }

    private fun fail(error: String) {
        pendingTarget = null
        message = error
    }

    private fun requestNotificationPermission() {
        val permission = DeviceOwnerHelper.notificationPermissions.singleOrNull()
        if (permission != null && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            notificationConsent.launch(permission)
        } else {
            requestVpnConsent()
        }
    }

    private fun requestVpnConsent() {
        if (pendingTarget == TabTarget.PROXY && settings.proxyViaWireGuard) {
            val intent = VpnService.prepare(this)
            if (intent != null) {
                vpnConsent.launch(intent)
                return
            }
        }
        dispatch()
    }

    private fun dispatch() {
        val target = pendingTarget ?: return
        pendingTarget = null
        when (target) {
            TabTarget.HOTSPOT -> RelayForegroundService.requestStart(this)
            TabTarget.PROXY -> RelayForegroundService.requestProxy(this, true)
            TabTarget.WIREGUARD, TabTarget.OPENVPN -> {
                RelayForegroundService.requestVpn(this, checkNotNull(target.protocol), true)
            }
        }
    }
}

private fun validPort(value: String): Int? = value.toIntOrNull()?.takeIf { it in 1024..65535 }

@Composable
private fun PortField(title: String, value: String, enabled: Boolean, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValueChange(it.filter(Char::isDigit).take(5)) },
        label = { Text(title) },
        enabled = enabled,
        isError = value.isNotEmpty() && validPort(value) == null,
        supportingText = { if (validPort(value) == null) Text("Use a port from 1024 to 65535.") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ServerButton(
    running: Boolean,
    enabled: Boolean,
    label: String,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    if (running) OutlinedButton(onClick = onStop, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text("Stop $label")
    } else Button(onClick = onStart, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text("Start $label")
    }
}

@Composable
private fun Detail(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(value, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, enabled: Boolean = true, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

private fun formatBytes(bytes: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB")
    var amount = bytes.toDouble()
    var unit = 0
    while (amount >= 1024 && unit < units.lastIndex) {
        amount /= 1024
        unit++
    }
    return if (unit == 0) "$bytes B"
    else String.format(Locale.getDefault(), "%.1f %s", amount, units[unit])
}
