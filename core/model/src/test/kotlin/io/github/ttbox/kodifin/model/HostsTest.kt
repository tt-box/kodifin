package io.github.ttbox.kodifin.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostsTest {
    @Test
    fun `hosts are normalised like okhttp urls`() {
        assertEquals("tv.local", canonicalHost(" TV.local "))
        assertEquals("fe80::1", canonicalHost("[FE80:0:0:0:0:0:0:1]"))
        assertEquals("10.0.0.5", canonicalHost("10.0.0.5"))
        assertNull(canonicalHost("10.0.0.5 /x"))
        assertNull(canonicalHost(""))
    }

    @Test
    fun `an url is on a host only over http and with the same normalised host`() {
        assertTrue(isHttpUrlOnHost("http://[2001:db8::1]:1400/d.xml", "2001:db8:0:0:0:0:0:1"))
        assertTrue(isHttpUrlOnHost("HTTPS://TV.local/d.xml", "tv.local"))
        assertFalse(isHttpUrlOnHost("http://10.0.0.5@10.6.6.6/", "10.0.0.5"))
        assertFalse(isHttpUrlOnHost("ftp://10.0.0.5/", "10.0.0.5"))
        assertFalse(isHttpUrlOnHost("http://10.0.0.5/", "pas un hôte"))
        assertFalse(isHttpUrlOnHost("pas une url", "10.0.0.5"))
    }
}
