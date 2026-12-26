package com.example.wgrelay.hotspot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HotspotCredentialsTest {
    @Test
    fun validatesSsidInUtf8Bytes() {
        val longestSsid = "é".repeat(16)
        assertEquals(longestSsid, HotspotCredentials.from(longestSsid, "testpass")?.ssid)
        assertFalse(HotspotCredentials.validSsid(longestSsid + "a"))
        assertFalse(HotspotCredentials.validSsid("   "))
        assertFalse(HotspotCredentials.validSsid("name\n"))
    }

    @Test
    fun requiresPrintableWpa2PassphrasesAndPreservesSpaces() {
        val passphrase = " testpass "
        assertEquals(passphrase, HotspotCredentials.from("Network", passphrase)?.passphrase)
        assertNotNull(HotspotCredentials.from("Network", "x".repeat(63)))
        assertNull(HotspotCredentials.from("Network", "short"))
        assertNull(HotspotCredentials.from("Network", "x".repeat(64)))
        assertNull(HotspotCredentials.from("Network", "nonASCIIé"))
    }
}
