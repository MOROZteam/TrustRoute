package com.example

import com.example.update.ApkAsset
import com.example.update.AppUpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppUpdateManagerTest {

    @Test
    fun versionComparison_handlesSemverAndPrefixes() {
        assertTrue(AppUpdateManager.isNewerVersion("v1.0.1", "1.0"))
        assertTrue(AppUpdateManager.isNewerVersion("v1.1", "1.0.9"))
        assertTrue(AppUpdateManager.isNewerVersion("2.0.0", "v1.9.9"))
        assertFalse(AppUpdateManager.isNewerVersion("v1.0", "1.0.0"))
        assertFalse(AppUpdateManager.isNewerVersion("1.0.0", "1.0.1"))
        assertFalse(AppUpdateManager.isNewerVersion("v0.9.5", "1.0"))
    }

    @Test
    fun versionComparison_handlesPrereleaseTags() {
        assertTrue(AppUpdateManager.isNewerVersion("1.1.0", "1.1.0-beta.1"))
        assertFalse(AppUpdateManager.isNewerVersion("1.1.0-beta.1", "1.1.0"))
        assertTrue(AppUpdateManager.isNewerVersion("1.1.0-rc.2", "1.1.0-rc.1"))
        assertTrue(AppUpdateManager.isNewerVersion("1.1.0-rc.1", "1.1.0-beta.9"))
    }

    @Test
    fun versionComparison_rejectsInvalidVersions() {
        assertFalse(AppUpdateManager.isNewerVersion("nightly", "1.0"))
        assertFalse(AppUpdateManager.isNewerVersion("1.2", "dev"))
    }

    @Test
    fun selectPreferredApk_prefersReleaseOverDebug() {
        val debug = ApkAsset(
            name = "app-debug.apk",
            downloadUrl = "https://github.com/MOROZteam/TrustRoute/releases/download/v1.1.0/app-debug.apk",
            sizeBytes = 10_000L
        )
        val release = ApkAsset(
            name = "app-release.apk",
            downloadUrl = "https://github.com/MOROZteam/TrustRoute/releases/download/v1.1.0/app-release.apk",
            sizeBytes = 9_000L
        )
        val chosen = AppUpdateManager.selectPreferredApk(listOf(debug, release))
        assertEquals("app-release.apk", chosen?.name)
    }

    @Test
    fun allowedHttpsUrl_acceptsGitHubAndRejectsOthers() {
        assertTrue(
            AppUpdateManager.isAllowedHttpsUrl(
                "https://github.com/MOROZteam/TrustRoute/releases/download/v1.2.0/app-release.apk"
            )
        )
        assertTrue(
            AppUpdateManager.isAllowedHttpsUrl(
                "https://objects.githubusercontent.com/github-production-release-asset-2e65be/123"
            )
        )
        assertFalse(
            AppUpdateManager.isAllowedHttpsUrl(
                "http://github.com/MOROZteam/TrustRoute/releases/download/v1.2.0/app-release.apk"
            )
        )
        assertFalse(
            AppUpdateManager.isAllowedHttpsUrl("https://evil.example.com/app-release.apk")
        )
    }

    @Test
    fun parseLatestReleaseJson_extractsReleaseAndApk() {
        val json = """
            {
              "tag_name": "v1.2.0",
              "name": "TrustRoute 1.2.0",
              "body": "Bug fixes and speed improvements",
              "html_url": "https://github.com/MOROZteam/TrustRoute/releases/tag/v1.2.0",
              "published_at": "2026-12-20T12:00:00Z",
              "draft": false,
              "assets": [
                {
                  "name": "TrustRoute-v1.2.0-debug.apk",
                  "size": 12345678,
                  "browser_download_url": "https://github.com/MOROZteam/TrustRoute/releases/download/v1.2.0/TrustRoute-v1.2.0-debug.apk"
                },
                {
                  "name": "TrustRoute-v1.2.0-release.apk",
                  "size": 9876543,
                  "browser_download_url": "https://github.com/MOROZteam/TrustRoute/releases/download/v1.2.0/TrustRoute-v1.2.0-release.apk"
                },
                {
                  "name": "checksums.txt",
                  "size": 128,
                  "browser_download_url": "https://github.com/MOROZteam/TrustRoute/releases/download/v1.2.0/checksums.txt"
                }
              ]
            }
        """.trimIndent()

        val release = AppUpdateManager.parseLatestReleaseJson(json)
        assertNotNull(release)
        assertEquals("v1.2.0", release!!.tagName)
        assertEquals("1.2.0", release.versionName)
        assertEquals("TrustRoute-v1.2.0-release.apk", release.apkAsset?.name)
        assertEquals(9876543L, release.apkAsset?.sizeBytes)
    }

    @Test
    fun parseLatestReleaseJson_ignoresUntrustedAssetUrlsAndDrafts() {
        val draftJson = """{"tag_name":"v2.0.0","draft":true,"assets":[]}"""
        assertNull(AppUpdateManager.parseLatestReleaseJson(draftJson))

        val untrustedJson = """
            {
              "tag_name": "v1.3.0",
              "name": "1.3.0",
              "html_url": "https://evil.example.com/fake",
              "draft": false,
              "assets": [
                {
                  "name": "app-release.apk",
                  "size": 100,
                  "browser_download_url": "https://evil.example.com/app-release.apk"
                }
              ]
            }
        """.trimIndent()
        val parsed = AppUpdateManager.parseLatestReleaseJson(untrustedJson)
        assertNotNull(parsed)
        assertEquals(AppUpdateManager.RELEASES_PAGE_URL, parsed!!.htmlUrl)
        assertNull(parsed.apkAsset)
    }

    @Test
    fun parseReleasesArrayJson_filtersDraftsAndPreservesOrder() {
        val jsonArray = """
            [
              {
                "tag_name": "v1.2.0",
                "name": "1.2.0",
                "body": "Latest changes",
                "html_url": "https://github.com/MOROZteam/TrustRoute/releases/tag/v1.2.0",
                "published_at": "2026-12-21T10:00:00Z",
                "draft": false,
                "assets": []
              },
              {
                "tag_name": "v1.3.0-draft",
                "draft": true,
                "assets": []
              },
              {
                "tag_name": "v1.1.0",
                "name": "1.1.0",
                "body": "Previous changes",
                "html_url": "https://github.com/MOROZteam/TrustRoute/releases/tag/v1.1.0",
                "published_at": "2026-12-01T08:00:00Z",
                "draft": false,
                "assets": []
              }
            ]
        """.trimIndent()

        val releases = AppUpdateManager.parseReleasesArrayJson(jsonArray)
        assertEquals(2, releases.size)
        assertEquals("v1.2.0", releases[0].tagName)
        assertEquals("v1.1.0", releases[1].tagName)
        assertTrue(AppUpdateManager.parseReleasesArrayJson("[]").isEmpty())
    }

    @Test
    fun parseReleasesArrayJson_detectsPrereleaseByFlagAndTag() {
        val jsonArray = """
            [
              {"tag_name": "v1.4.6-dev.3", "draft": false, "prerelease": false, "published_at": "2026-12-27T10:00:00Z", "assets": []},
              {"tag_name": "v1.4.6-custom", "draft": false, "prerelease": true, "published_at": "2026-12-26T10:00:00Z", "assets": []},
              {"tag_name": "v1.4.5", "draft": false, "prerelease": false, "published_at": "2026-12-25T10:00:00Z", "assets": []}
            ]
        """.trimIndent()

        val releases = AppUpdateManager.parseReleasesArrayJson(jsonArray)
        assertEquals(3, releases.size)
        assertTrue(releases[0].isPrerelease)
        assertTrue(releases[1].isPrerelease)
        assertFalse(releases[2].isPrerelease)
    }

    @Test
    fun selectLatestReleaseForChannel_separatesStableAndDev() {
        val stable = com.example.update.GitHubReleaseInfo(
            tagName = "v1.4.5",
            versionName = "1.4.5",
            releaseName = "1.4.5",
            notes = "",
            htmlUrl = AppUpdateManager.RELEASES_PAGE_URL,
            publishedAt = "2026-12-25T10:00:00Z",
            apkAsset = null,
            isPrerelease = false
        )
        val dev1 = stable.copy(
            tagName = "v1.4.6-dev.2",
            versionName = "1.4.6-dev.2",
            releaseName = "1.4.6-dev.2",
            publishedAt = "2026-12-26T10:00:00Z",
            isPrerelease = true
        )
        val dev2 = stable.copy(
            tagName = "v1.4.6-dev.10",
            versionName = "1.4.6-dev.10",
            releaseName = "1.4.6-dev.10",
            publishedAt = "2026-12-27T10:00:00Z",
            isPrerelease = true
        )
        val all = listOf(dev1, stable, dev2)
        assertEquals("v1.4.5", AppUpdateManager.selectLatestReleaseForChannel(all, com.example.update.UpdateChannel.STABLE)?.tagName)
        assertEquals("v1.4.6-dev.10", AppUpdateManager.selectLatestReleaseForChannel(all, com.example.update.UpdateChannel.DEV)?.tagName)
        assertNull(AppUpdateManager.selectLatestReleaseForChannel(listOf(dev1, dev2), com.example.update.UpdateChannel.STABLE))
    }
}
