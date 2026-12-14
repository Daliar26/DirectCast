package com.directcast.net

import org.junit.Assert.assertEquals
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
}
