// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-app update logic (0.3.1): version.json parse + comparison. */
class AppUpdateTest {

    @Test
    fun parsesCiVersionJsonWithChecksum() {
        val sha = "a".repeat(64)
        val remote = AppUpdateLogic.parseVersionJson(
            """{"versionCode": 7, "versionName": "0.3.1", "sha256": "$sha", "apkSize": 13571831}"""
        )
        assertEquals(7L, remote!!.versionCode)
        assertEquals("0.3.1", remote.versionName)
        assertEquals(sha, remote.sha256)
        assertEquals(13571831L, remote.apkSize)
    }

    @Test
    fun parsesOlderVersionJsonWithoutChecksum() {
        val remote = AppUpdateLogic.parseVersionJson(
            """{"versionCode": 6, "versionName": "0.3.0"}"""
        )
        assertEquals(6L, remote!!.versionCode)
        assertNull(remote.sha256)
        assertNull(remote.apkSize)
    }

    @Test
    fun malformedVersionJsonIsNullNotUpToDate() {
        assertNull(AppUpdateLogic.parseVersionJson(""))
        assertNull(AppUpdateLogic.parseVersionJson("not json"))
        assertNull(AppUpdateLogic.parseVersionJson("""{"versionName": "0.3.1"}"""))
        assertNull(AppUpdateLogic.parseVersionJson("""{"versionCode": 7}"""))
        assertNull(
            AppUpdateLogic.parseVersionJson(
                """{"versionCode": 0, "versionName": "0.0.0"}"""
            )
        )
    }

    @Test
    fun updateOnlyWhenRemoteCodeIsNewer() {
        val remote = RemoteVersion(7L, "0.3.1", null, null)
        assertTrue(AppUpdateLogic.isUpdateAvailable(remote, installedVersionCode = 6L))
        assertFalse(AppUpdateLogic.isUpdateAvailable(remote, installedVersionCode = 7L))
        assertFalse(AppUpdateLogic.isUpdateAvailable(remote, installedVersionCode = 8L))
    }

    @Test
    fun autoCheckThrottledToSixHours() {
        val hour = 60L * 60L * 1000L
        val now = 1_000_000_000_000L
        // Never checked -> check. Checked a minute ago (the 0.3.1
        // log had four checks in a minute) -> throttled.
        assertTrue(AppUpdateLogic.shouldAutoCheck(0L, now))
        assertFalse(AppUpdateLogic.shouldAutoCheck(now - 60_000L, now))
        assertFalse(AppUpdateLogic.shouldAutoCheck(now - 5 * hour, now))
        assertTrue(AppUpdateLogic.shouldAutoCheck(now - 6 * hour, now))
        assertTrue(AppUpdateLogic.shouldAutoCheck(now - 24 * hour, now))
    }

    @Test
    fun officialReleaseUrlsOnly() {
        assertTrue(AppUpdateLogic.VERSION_URL.startsWith(
            "https://github.com/armin7270/sedatype-heliboard/releases/download/latest/"))
        assertTrue(AppUpdateLogic.APK_URL.endsWith("/latest/app-debug.apk"))
    }
}
