package com.farmblock.bot.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    // ------------------------------------------------------------------ isNewerVersion

    @Test
    fun newerPatchMinorMajor() {
        assertTrue(AppUpdater.isNewerVersion("v1.0.2", "1.0.1"))
        assertTrue(AppUpdater.isNewerVersion("1.1.0", "1.0.9"))
        assertTrue(AppUpdater.isNewerVersion("v2.0.0", "1.9.9"))
        assertTrue(AppUpdater.isNewerVersion("V1.0.10", "1.0.9")) // numeric, not lexicographic
    }

    @Test
    fun sameOrOlderIsNotNewer() {
        assertFalse(AppUpdater.isNewerVersion("v1.0.2", "1.0.2"))
        assertFalse(AppUpdater.isNewerVersion("1.0.2", "v1.0.2"))
        assertFalse(AppUpdater.isNewerVersion("v1.0.1", "1.0.2"))
        assertFalse(AppUpdater.isNewerVersion("v0.9.9", "1.0.0"))
    }

    @Test
    fun missingComponentsAreZero() {
        assertFalse(AppUpdater.isNewerVersion("v1.0", "1.0.0"))
        assertTrue(AppUpdater.isNewerVersion("v1.0.1", "1.0"))
        assertTrue(AppUpdater.isNewerVersion("1.1", "1.0.5"))
    }

    @Test
    fun preReleaseAndBuildMetadata() {
        assertTrue(AppUpdater.isNewerVersion("v1.0.2", "1.0.2-beta"))
        assertFalse(AppUpdater.isNewerVersion("v1.0.2-beta", "1.0.2"))
        assertTrue(AppUpdater.isNewerVersion("v1.0.3-rc.1", "1.0.2"))
        assertTrue(AppUpdater.isNewerVersion("1.0.0-beta.11", "1.0.0-beta.2"))
        assertTrue(AppUpdater.isNewerVersion("1.0.0-rc.1", "1.0.0-beta.2"))
        assertFalse(AppUpdater.isNewerVersion("v1.0.2+build.7", "1.0.2"))
    }

    @Test
    fun garbageIsNeverNewer() {
        assertFalse(AppUpdater.isNewerVersion("latest", "1.0.2"))
        assertFalse(AppUpdater.isNewerVersion("", "1.0.2"))
        assertFalse(AppUpdater.isNewerVersion("v1.x.0", "1.0.2"))
        assertFalse(AppUpdater.isNewerVersion("v9.9.9", "dev"))
    }

    // ------------------------------------------------------------------ parseLatestRelease

    private val sampleJson = """
        {
          "url": "https://api.github.com/repos/Yuhnusfuii/farmblock/releases/1",
          "html_url": "https://github.com/Yuhnusfuii/farmblock/releases/tag/v1.0.3",
          "tag_name": "v1.0.3",
          "name": "FarmBlock Bot 1.0.3",
          "body": "- Faster solver\n- Fix gates",
          "draft": false,
          "prerelease": false,
          "assets": [
            {
              "name": "checksums.txt",
              "size": 120,
              "browser_download_url": "https://github.com/Yuhnusfuii/farmblock/releases/download/v1.0.3/checksums.txt"
            },
            {
              "name": "farmblock-1.0.3.apk",
              "size": 6543210,
              "content_type": "application/vnd.android.package-archive",
              "browser_download_url": "https://github.com/Yuhnusfuii/farmblock/releases/download/v1.0.3/farmblock-1.0.3.apk"
            },
            {
              "name": "farmblock-1.0.3-debug.apk",
              "size": 1,
              "browser_download_url": "https://github.com/Yuhnusfuii/farmblock/releases/download/v1.0.3/farmblock-1.0.3-debug.apk"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parsesTagNotesAndFirstApk() {
        val r = AppUpdater.parseLatestRelease(sampleJson)
        assertNotNull(r)
        r!!
        assertEquals("v1.0.3", r.tagName)
        assertEquals("FarmBlock Bot 1.0.3", r.name)
        assertEquals("- Faster solver\n- Fix gates", r.body)
        assertEquals("https://github.com/Yuhnusfuii/farmblock/releases/tag/v1.0.3", r.htmlUrl)
        assertEquals("https://github.com/Yuhnusfuii/farmblock/releases/download/v1.0.3/farmblock-1.0.3.apk", r.apkUrl)
        assertEquals(6543210L, r.apkSize)
        assertTrue(AppUpdater.isNewerVersion(r.tagName, "1.0.2"))
    }

    @Test
    fun releaseWithoutApkOrNotes() {
        val r = AppUpdater.parseLatestRelease("""{"tag_name":"v1.1.0","name":null,"body":null,"assets":[]}""")
        assertNotNull(r)
        assertEquals("v1.1.0", r!!.tagName)
        assertEquals("v1.1.0", r.name) // falls back to tag
        assertEquals("", r.body)       // JSON null is not the string "null"
        assertNull(r.apkUrl)
        assertEquals(0L, r.apkSize)
    }

    @Test
    fun invalidJsonOrMissingTagReturnsNull() {
        assertNull(AppUpdater.parseLatestRelease("not json"))
        assertNull(AppUpdater.parseLatestRelease("""{"message":"Not Found"}"""))
        assertNull(AppUpdater.parseLatestRelease("""{"tag_name":""}"""))
    }
}
