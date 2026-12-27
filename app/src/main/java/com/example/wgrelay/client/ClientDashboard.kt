package com.example.wgrelay.client

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class ClientTab(val label: String, val protocol: ClientProtocol? = null) {
    WIFI("Wi-Fi"),
    WIREGUARD("WireGuard", ClientProtocol.WIREGUARD),
    OPENVPN("OpenVPN", ClientProtocol.OPENVPN),
    SOCKS5("SOCKS5", ClientProtocol.SOCKS5),
    HTTP("HTTP", ClientProtocol.HTTP),
}

internal class ClientDraft : ViewModel() {
    val values = mutableStateMapOf<ClientProtocol, String>()
    val ports = mutableStateMapOf<ClientProtocol, String>()
    var ssid by mutableStateOf("")
    var passphrase by mutableStateOf("")
    var pending: ClientRequest? by mutableStateOf(null)
}

@Composable
internal fun ClientDashboard(draft: ClientDraft, serverActive: Boolean, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by ClientVpnService.status.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(ClientTab.WIFI) }
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    var importProtocol by rememberSaveable { mutableStateOf<ClientProtocol?>(null) }

    val approveVpn = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = draft.pending
        draft.pending = null
        if (request != null && result.resultCode == Activity.RESULT_OK) ClientVpnService.connect(context, request)
        else notice = "Approve Android’s VPN request to connect."
    }
    val importProfile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selected = importProtocol
        importProtocol = null
        if (uri != null && selected != null) scope.launch {
            try {
                draft.values[selected] = readProfile(context, uri)
                notice = null
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                notice = "Could not read the profile. Choose a text file smaller than 64 KB."
            }
        }
    }
    val addWifi = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val networkResult = result.data?.getIntegerArrayListExtra(Settings.EXTRA_WIFI_NETWORK_RESULT_LIST)?.firstOrNull()
        notice = when {
            result.resultCode != Activity.RESULT_OK -> "The Wi-Fi setup was canceled."
            networkResult == Settings.ADD_WIFI_RESULT_ADD_OR_UPDATE_FAILED -> "Android could not save this Wi-Fi network."
            networkResult == Settings.ADD_WIFI_RESULT_ALREADY_EXISTS -> "This network is already saved in Android’s Wi-Fi settings."
            else -> "Open Android’s Wi-Fi settings to select the network if it does not join automatically."
        }
    }
    val active = status.protocol != null
    val protocol = tab.protocol
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            TextButton(onClick = back) { Text("Back to modes") }
            Text("HotShare Client", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(20.dp))
            ScrollableTabRow(selectedTabIndex = tab.ordinal, edgePadding = 8.dp) {
                for (option in ClientTab.entries) {
                    Tab(
                        selected = tab == option,
                        onClick = { tab = option; notice = null },
                        text = { Text(option.label, maxLines = 1) },
                    )
                }
            }
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                status.protocol?.let {
                    Text(when {
                        status.stopping -> "Disconnecting ${it.label}…"
                        status.connected && it == ClientProtocol.WIREGUARD -> "WireGuard tunnel active"
                        status.connected -> "${it.label} connected"
                        else -> "Connecting to ${it.label}…"
                    })
                    OutlinedButton(
                        enabled = !status.stopping,
                        onClick = { ClientVpnService.disconnect(context) },
                    ) { Text("Disconnect") }
                }
                status.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                notice?.let { Text(it) }
                if (protocol == null) {
                    WifiForm(
                        draft, context, add = { addWifi.launch(it) },
                        report = { notice = it },
                    )
                } else {
                    if (serverActive) Text("Stop the HotShare server before connecting a VPN or proxy client.")
                    val editable = !active && draft.pending == null
                    val value = draft.values[protocol].orEmpty()
                    val port = draft.ports[protocol] ?: protocol.defaultPort?.toString().orEmpty()
                    if (protocol.defaultPort == null) {
                        Text(if (protocol == ClientProtocol.WIREGUARD) {
                            "Import or paste a WireGuard configuration from your server."
                        } else {
                            "Import or paste a UDP OpenVPN profile with inline CA, certificate, and private key."
                        })
                        OutlinedButton(
                            enabled = editable,
                            onClick = {
                                importProtocol = protocol
                                importProfile.launch(arrayOf("*/*"))
                            },
                        ) { Text("Import profile") }
                        OutlinedTextField(
                            value = value,
                            onValueChange = { if (it.length <= ClientRequest.MAX_PROFILE_BYTES) draft.values[protocol] = it },
                            label = { Text("VPN profile") },
                            enabled = editable,
                            minLines = 4,
                            maxLines = 8,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text(if (protocol == ClientProtocol.SOCKS5) {
                            "Connect through a SOCKS5 proxy that accepts connections without authentication."
                        } else {
                            "Connect through an HTTP CONNECT proxy that accepts connections without authentication."
                        })
                        OutlinedTextField(
                            value = value,
                            onValueChange = { if (it.length <= 253) draft.values[protocol] = it },
                            enabled = editable,
                            label = { Text("Server address") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = port,
                            onValueChange = {
                                if (it.length <= 5 && it.all(Char::isDigit)) draft.ports[protocol] = it
                            },
                            enabled = editable,
                            label = { Text("Port") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    val portNumber = port.toIntOrNull()
                    Button(
                        enabled = editable && !serverActive && value.isNotBlank() &&
                            (protocol.defaultPort == null || portNumber in 1..65535),
                        onClick = {
                            val request = ClientRequest(protocol, value.trim(), portNumber ?: 0)
                            if (request.value.toByteArray().size > ClientRequest.MAX_PROFILE_BYTES) {
                                notice = "Choose a profile smaller than 64 KB."
                            } else {
                                notice = null
                                val permission = VpnService.prepare(context)
                                if (permission == null) {
                                    ClientVpnService.connect(context, request)
                                } else {
                                    draft.pending = request
                                    approveVpn.launch(permission)
                                }
                            }
                        },
                    ) { Text("Connect") }
                }
            }
        }
    }
}

@Composable
private fun WifiForm(
    draft: ClientDraft,
    context: Context,
    add: (Intent) -> Unit,
    report: (String) -> Unit,
) {
    if (Build.VERSION.SDK_INT >= 30) {
        Text("Enter the hotspot details to add the network in Android.")
        OutlinedTextField(
            value = draft.ssid,
            onValueChange = { if (it.toByteArray().size <= 32) draft.ssid = it },
            label = { Text("Wi-Fi network name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = draft.passphrase,
            onValueChange = { if (it.length <= 63) draft.passphrase = it },
            label = { Text("Password") },
            supportingText = { Text("Leave blank for an open network.") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            enabled = draft.ssid.isNotBlank() && (draft.passphrase.isEmpty() || draft.passphrase.length >= 8),
            onClick = {
                try {
                    val network = WifiNetworkSuggestion.Builder().setSsid(draft.ssid).apply {
                        if (draft.passphrase.isNotEmpty()) setWpa2Passphrase(draft.passphrase)
                    }.build()
                    add(Intent(Settings.ACTION_WIFI_ADD_NETWORKS).apply {
                        putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(network))
                    })
                } catch (_: RuntimeException) {
                    report("Android could not add this Wi-Fi network. Check its name and password.")
                }
            },
        ) { Text("Add Wi-Fi network") }
    } else {
        Text("Open Android’s Wi-Fi settings to join your hotspot.")
    }
    OutlinedButton(onClick = { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }) {
        Text("Open Wi-Fi settings")
    }
}

private suspend fun readProfile(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            check(output.size() + count <= ClientRequest.MAX_PROFILE_BYTES)
            output.write(buffer, 0, count)
        }
        output.toString(Charsets.UTF_8.name()).removePrefix("\uFEFF")
    }
}
