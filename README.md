# WireGuard Hotspot Relay

A Kotlin and Material 3 Android app for Android 10 or later. Choose **Server** to share a hotspot, proxy, or VPN, or **Client** to join Wi-Fi or connect to a proxy or VPN.

## Build and install

Open this directory in Android Studio with Android SDK 35 and JDK 17, or run:

```sh
./gradlew assembleDebug testDebugUnitTest
adb install app/build/outputs/apk/debug/app-debug.apk
```

To provision an eligible, unmanaged device as Device Owner, install the app, enable USB debugging, and run:

```sh
adb shell dpm set-device-owner com.example.wgrelay/.admin.RelayDeviceAdminReceiver
```

Device Owner grants the hotspot permissions for the Android version and enables the **Block uninstall** control. The servers also run when the app is installed normally with the required runtime permissions.

## Signed GitHub releases

The release workflow runs when a `v*` tag is pushed. It tests and builds the unsigned APK, signs it in a separate job, verifies its signature, and publishes `wgrelay-release.apk` to the GitHub Release for that tag.

In the GitHub repository, open **Settings → Secrets and variables → Actions → Repository secrets** and add:

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | The release keystore encoded as a single line of Base64 |
| `ANDROID_KEYSTORE_PASSWORD` | The keystore password |
| `ANDROID_KEY_ALIAS` | The release key alias |
| `ANDROID_KEY_PASSWORD` | The password for the release key |

For the keystore secret, stream the encoded file directly to the GitHub CLI from the connected checkout. This keeps the value out of terminal output and shell history.

```sh
base64 < /path/to/release.jks | tr -d '\r\n' | gh secret set ANDROID_KEYSTORE_BASE64
```

GitHub encrypts the repository secrets. Keep the original keystore and its passwords in a secure backup outside the repository, and reuse the release key for updates to existing installations. [GitHub Actions secrets](https://docs.github.com/en/actions/how-tos/write-workflows/choose-what-workflows-do/use-secrets)

Commit and push the workflow before creating a tag. Update `versionCode` and `versionName` in `app/build.gradle.kts` for subsequent Android releases.

```sh
git tag v1.0.0
git push origin v1.0.0
```

## Server mode

1. Enable mobile data, turn off Android’s Internet tethering, and disconnect the phone from upstream Wi-Fi or Ethernet. On Android 10–12, enable Location.
2. Choose **Server**. In **Hotspot**, tap **Start hotspot**. Share its credentials as text or a Wi-Fi QR code. Clients may need to choose **Stay connected** when Android reports that the Wi-Fi network has no internet connection. The phone and Wi-Fi chipset determine how many devices can join at once.
3. Start the servers you need. Each tab accepts an editable port from 1024 through 65535.

On Android API 36.1 or later, turn on **Set Wi-Fi name and password** in the Hotspot tab. Save a name of up to 32 UTF-8 bytes and a WPA2 password of 8–63 printable ASCII characters. Saved details apply the next time the hotspot starts, including on boot. Stop an active hotspot before editing its details. Earlier Android versions generate the credentials. [Android hotspot configuration API](https://developer.android.com/reference/android/net/wifi/SoftApConfiguration.Builder)

| Tab | Defaults | Client setup |
| --- | --- | --- |
| SOCKS5 | TCP 1080 and HTTP CONNECT TCP 8080 | Set the hotspot address as the proxy host. Use SOCKS5 with remote DNS or an HTTP CONNECT proxy. |
| WireGuard | UDP 51820 | Add a named client, start the server, then scan its QR code in WireGuard or import the shared text as a `.conf` file. Use a separate profile per client. |
| OpenVPN | UDP 1194 | Add a named client, start the server, then save the shared profile text or the decoded QR payload as an `.ovpn` file and import it in an OpenVPN client. Use a separate profile per client. |

VPN profiles contain private credentials. Share each profile only with its intended recipient. If the hotspot address changes, export the profile again to refresh its endpoint. WireGuard and OpenVPN forward IPv4 TCP and UDP to the hotspot network and the phone’s mobile uplink. The userspace routing supports up to 128 active flows per VPN server, with up to 64 saved client profiles per protocol. The proxy admits up to 32 concurrent streams.

The SOCKS5 tab can optionally use a separately configured upstream WireGuard tunnel. VPN server mode and this optional upstream mode run separately. For direct mobile egress, the SOCKS5 proxy and both VPN servers can run together. Basic proxy checks:

```sh
curl --proxy "socks5h://HOTSPOT_IP:1080" https://example.com/
curl --proxy "http://HOTSPOT_IP:8080" https://example.com/
```

**Auto-start on boot** restores the hotspot and a previously enabled proxy after Android delivers `BOOT_COMPLETED` following user unlock. On Android 10–12, boot startup needs background location for the hotspot API. Device Owner attempts to grant it when auto-start is enabled.

## Client mode

Choose **Client** on the landing screen and select a connection type.

| Tab | Setup |
| --- | --- |
| Wi-Fi | Enter the network name and WPA2 password, then approve Android’s request to add the network. Open Android’s Wi-Fi settings to select the saved network if it does not join automatically. On Android 10, join from Wi-Fi settings. |
| WireGuard | Import a `.conf` file or paste its contents. The tunnel uses the routes and DNS in the profile. |
| OpenVPN | Import an `.ovpn` file or paste its contents. Use a UDP profile with an inline CA, client certificate, and key, such as one exported by HotShare. The client routes IPv4 traffic through the VPN. |
| SOCKS5 | Enter the server address and port. The default is 1080. Use a proxy that supports SOCKS5 CONNECT without authentication. |
| HTTP | Enter the server address and port. The default is 8080. Use a proxy that supports HTTP CONNECT without authentication. |

Approve the Android VPN prompt when connecting WireGuard, OpenVPN, SOCKS5, or HTTP. One client tunnel can run at a time. Stop a running HotShare server before connecting a client tunnel. OpenVPN and proxy modes keep HotShare’s own network traffic outside the tunnel so the app can reach the server. SOCKS5 and HTTP tunnel IPv4 TCP and carry DNS over TCP. Use WireGuard or OpenVPN for applications that need general UDP traffic.

## Native VPN and proxy engines

The APK includes native executables for arm64-v8a, armeabi-v7a, x86_64, and x86. WireGuard uses wireguard-go. OpenVPN uses Veepin with a small adapter that supplies a userspace IP packet device. Both use gVisor to open normal Android TCP and UDP sockets without root. Source, dependency pins, and the OpenVPN adapter patches are in `native-vpn/`. Rebuild the executables with Go 1.27.5 using `./native-vpn/build-android.sh`. Bundled dependency licenses are included under `app/src/main/assets/licenses/`.

The WireGuard client, including the optional server uplink, uses the requested `1.0.20230706` dependency, whose native libraries are 4 KB-aligned. Use a 4 KB-page device unless you have verified this dependency on your OS. [Android 16 KB page size guidance](https://developer.android.com/guide/practices/page-sizes)
