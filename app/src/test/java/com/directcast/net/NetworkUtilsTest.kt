package com.directcast.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkUtilsTest {
    @Test
    fun normalizesCommonIpSeparators() {
        assertEquals("192.168.1.20", NetworkUtils.normalizeIpInput("192,168,1,20"))
        assertEquals("192.168.1.20", NetworkUtils.normalizeIpInput("192 168 1 20"))
    }

    @Test
    fun trimsRepeatedSeparators() {
        assertEquals("192.168.1.20", NetworkUtils.normalizeIpInput("..192...168..1.20.."))
    }

    @Test
    fun acceptsOnlyPrivateAndLinkLocalIpv4Ranges() {
        assertTrue(NetworkUtils.isPrivateIpv4("10.0.0.5"))
        assertTrue(NetworkUtils.isPrivateIpv4("172.16.0.1"))
        assertTrue(NetworkUtils.isPrivateIpv4("172.31.255.254"))
        assertTrue(NetworkUtils.isPrivateIpv4("192.168.1.20"))
        assertTrue(NetworkUtils.isPrivateIpv4("169.254.1.2"))
        assertFalse(NetworkUtils.isPrivateIpv4("172.32.0.1"))
        assertFalse(NetworkUtils.isPrivateIpv4("8.8.8.8"))
        assertFalse(NetworkUtils.isPrivateIpv4("example.com"))
        assertFalse(NetworkUtils.isPrivateIpv4("192.168.1.999"))
        assertFalse(NetworkUtils.isPrivateIpv4("127.0.0.1"))
        assertFalse(NetworkUtils.isPrivateIpv4("192.168.001.020"))
        assertFalse(NetworkUtils.isPrivateIpv4("+192.168.1.20"))
        assertFalse(NetworkUtils.isPrivateIpv4("192.168.1.20 "))
    }
}
