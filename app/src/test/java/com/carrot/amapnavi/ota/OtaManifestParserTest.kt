package com.carrot.amapnavi.ota

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class OtaManifestParserTest {

    @Test
    fun parsesValidManifestJson() {
        val json = """
            {
              "versionName": "V1.5.10",
              "versionCode": 51,
              "apkUrl": "https://carkeyai.cn/srv/amapnavi/AmapNavi-SR-V1.5.10.apk",
              "sha256": "ABCDEF0123456789",
              "sizeBytes": 136896433,
              "changelog": "测试 OTA 升级",
              "force": false,
              "publishedAt": "2026-12-20T05:00:00Z"
            }
        """.trimIndent()
        val m = OtaManifestParser.parse(json)
        assertNotNull(m)
        assertEquals("1.5.10", m!!.versionName)
        assertEquals(51, m.versionCode)
        assertEquals("abcdef0123456789", m.sha256)
        assertEquals(136896433L, m.sizeBytes)
        assertEquals("测试 OTA 升级", m.changelog)
    }

    @Test
    fun rejectsMissingRequiredFields() {
        assertNull(OtaManifestParser.parse("{}"))
        assertNull(OtaManifestParser.parse("""{"versionName":"1.5.10"}"""))
        assertNull(OtaManifestParser.parse("not-json"))
    }

    @Test
    fun computesFileSha256Accurately() {
        val tmp = File.createTempFile("ota-sha-test", ".bin")
        try {
            tmp.writeText("hello")
            val sha = OtaManifestParser.sha256OfFile(tmp)
            assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", sha)
        } finally {
            tmp.delete()
        }
    }
}
