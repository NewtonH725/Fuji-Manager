package com.fujimanager.updates

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun `semantic version comparison handles tags multi-digit parts and prereleases`() {
        assertTrue(SemanticVersion.isNewer("v0.2.0", "0.1.0"))
        assertTrue(SemanticVersion.isNewer("v0.10.0", "0.2.0"))
        assertTrue(SemanticVersion.isNewer("1.0", "0.9.9"))
        assertTrue(SemanticVersion.isNewer("0.2.0", "0.2.0-rc1"))

        assertFalse(SemanticVersion.isNewer("v0.1.0", "0.1.0"))
        assertFalse(SemanticVersion.isNewer("0.1.0", "v0.1.0"))
        assertFalse(SemanticVersion.isNewer("v0.1.0", "0.2.0"))
        assertFalse(SemanticVersion.isNewer("0.2.0-beta1", "0.2.0"))
    }

    @Test
    fun `json parser extracts release metadata and prefers apk asset`() {
        val sampleJson = """
            {
              "tag_name": "v0.2.0",
              "name": "FujiManager 0.2.0",
              "draft": false,
              "prerelease": false,
              "html_url": "https://github.com/NewtonH725/Fuji-Manager/releases/tag/v0.2.0",
              "body": "- Migliorato BLE\r\n- Fix \"USB-C\" OTG",
              "assets": [
                {
                  "name": "checksums.sha256",
                  "size": 128,
                  "browser_download_url": "https://github.com/NewtonH725/Fuji-Manager/releases/download/v0.2.0/checksums.sha256"
                },
                {
                  "name": "FujiManager-v0.2.0.apk",
                  "size": 31457280,
                  "browser_download_url": "https://github.com/NewtonH725/Fuji-Manager/releases/download/v0.2.0/FujiManager-v0.2.0.apk"
                }
              ]
            }
        """.trimIndent()

        val parsed = GitHubReleaseJsonParser.parseLatestRelease(sampleJson)
        assertNotNull(parsed)
        assertEquals("v0.2.0", parsed?.tagName)
        assertEquals("FujiManager 0.2.0", parsed?.name)
        assertEquals("- Migliorato BLE\r\n- Fix \"USB-C\" OTG", parsed?.body)

        val apk = GitHubReleaseJsonParser.pickPreferredApkAsset(parsed?.assets.orEmpty())
        assertEquals("FujiManager-v0.2.0.apk", apk?.name)
        assertEquals(31_457_280L, apk?.sizeBytes)
    }

    @Test
    fun `json parser ignores draft and prerelease releases`() {
        val draftJson = """
            {
              "tag_name": "v0.3.0",
              "draft": true,
              "prerelease": false,
              "html_url": "https://github.com/NewtonH725/Fuji-Manager/releases/tag/v0.3.0",
              "assets": []
            }
        """.trimIndent()
        val preJson = draftJson.replace("\"draft\": true", "\"draft\": false")
            .replace("\"prerelease\": false", "\"prerelease\": true")

        assertNull(GitHubReleaseJsonParser.parseLatestRelease(draftJson))
        assertNull(GitHubReleaseJsonParser.parseLatestRelease(preJson))
    }

    @Test
    fun `update checker returns update only when remote version is newer`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val jsonPayload = """
            {
              "tag_name": "v0.2.0",
              "name": "Release 0.2.0",
              "draft": false,
              "prerelease": false,
              "html_url": "https://github.com/NewtonH725/Fuji-Manager/releases/tag/v0.2.0",
              "body": "Changelog test",
              "assets": [
                {
                  "name": "FujiManager-v0.2.0.apk",
                  "size": 1234567,
                  "browser_download_url": "https://github.com/NewtonH725/Fuji-Manager/releases/download/v0.2.0/FujiManager-v0.2.0.apk"
                }
              ]
            }
        """.trimIndent()

        val checker = GitHubReleaseUpdateChecker(
            repoOwner = "NewtonH725",
            repoName = "Fuji-Manager",
            ioDispatcher = dispatcher,
            fetchLatestReleaseJson = { jsonPayload }
        )

        val available = checker.checkForUpdate(currentVersionName = "0.1.0")
        assertNotNull(available)
        assertEquals("0.2.0", available?.versionName)
        assertEquals("FujiManager-v0.2.0.apk", available?.apkAssetName)

        val sameVersion = checker.checkForUpdate(currentVersionName = "0.2.0")
        assertNull(sameVersion)

        val offlineChecker = GitHubReleaseUpdateChecker(
            repoOwner = "NewtonH725",
            repoName = "Fuji-Manager",
            ioDispatcher = dispatcher,
            fetchLatestReleaseJson = { error("No internet") }
        )
        assertNull(offlineChecker.checkForUpdate(currentVersionName = "0.1.0"))
    }
}
