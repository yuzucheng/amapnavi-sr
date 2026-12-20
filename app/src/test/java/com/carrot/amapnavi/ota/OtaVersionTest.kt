package com.carrot.amapnavi.ota

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaVersionTest {

    @Test
    fun base10CarryComparison() {
        assertTrue(OtaVersion.isNewer("1.5.07", "1.5.06"))
        assertTrue(OtaVersion.isNewer("1.5.09", "1.5.08"))
        assertTrue(OtaVersion.isNewer("1.5.10", "1.5.09"))
        assertFalse(OtaVersion.isNewer("1.5.09", "1.5.10"))
        assertTrue(OtaVersion.isNewer("1.6.00", "1.5.99"))
        assertFalse(OtaVersion.isNewer("1.5.07", "1.5.07"))
    }

    @Test
    fun normalizesFourSegmentZeroPatchAndPrefixes() {
        assertEquals(0, OtaVersion.compare("1.5.0.7", "1.5.07"))
        assertEquals(0, OtaVersion.compare("V1.5.07", "1.5.07"))
        assertEquals(0, OtaVersion.compare("v1.5.07-release", "1.5.07"))
        assertTrue(OtaVersion.isNewer("1.5.08", "1.5.0.7"))
        assertTrue(OtaVersion.isNewer("1.5.10", "1.5.0.9"))
    }

    @Test
    fun versionCodeTieBreaker() {
        assertTrue(OtaVersion.isNewer("1.5.07", "1.5.07", remoteVersionCode = 49, localVersionCode = 48))
        assertFalse(OtaVersion.isNewer("1.5.07", "1.5.07", remoteVersionCode = 48, localVersionCode = 48))
        assertFalse(OtaVersion.isNewer("1.5.06", "1.5.07", remoteVersionCode = 99, localVersionCode = 48))
    }

    @Test
    fun nextVersionFollowsBase10Carry() {
        assertEquals("1.5.08", OtaVersion.nextVersion("1.5.07"))
        assertEquals("1.5.09", OtaVersion.nextVersion("1.5.08"))
        assertEquals("1.5.10", OtaVersion.nextVersion("1.5.09"))
        assertEquals("1.5.11", OtaVersion.nextVersion("1.5.10"))
        assertEquals("1.6.00", OtaVersion.nextVersion("1.5.99"))
        assertEquals("1.5.08", OtaVersion.nextVersion("1.5.0.7"))
    }
}
