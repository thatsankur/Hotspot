package com.example.wgrelay.hotspot

class HotspotCredentials private constructor(val ssid: String, val passphrase: String) {
    companion object {
        fun validSsid(ssid: String): Boolean =
            ssid.isNotBlank() &&
                ssid.none(Char::isISOControl) &&
                Charsets.UTF_8.newEncoder().canEncode(ssid) &&
                ssid.toByteArray(Charsets.UTF_8).size <= 32

        fun validPassphrase(passphrase: String): Boolean =
            passphrase.length in 8..63 && passphrase.all { it in ' '..'~' }

        fun from(ssid: String, passphrase: String): HotspotCredentials? =
            if (validSsid(ssid) && validPassphrase(passphrase)) {
                HotspotCredentials(ssid, passphrase)
            } else {
                null
            }
    }
}
