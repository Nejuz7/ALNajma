package com.alnajma.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseParserTest {
    private val digest = "a".repeat(64)
    private val certificate = "b".repeat(64)

    private fun releaseJson(tag: String = "v1.2.0", apkSize: Long = 123456L) = """
        {"tag_name":"$tag","name":"AL NAJMA 1.2.0","body":"Bug fixes","published_at":"2026-12-18T00:00:00Z","draft":false,"prerelease":false,"assets":[
          {"name":"al-najma-1.2.0.apk","size":$apkSize,"browser_download_url":"https://github.com/Nejuz7/ALNajma/releases/download/$tag/al-najma-1.2.0.apk"},
          {"name":"al-najma-1.2.0.apk.sha256","size":91,"browser_download_url":"https://github.com/Nejuz7/ALNajma/releases/download/$tag/al-najma-1.2.0.apk.sha256"},
          {"name":"release-metadata.json","size":420,"browser_download_url":"https://github.com/Nejuz7/ALNajma/releases/download/$tag/release-metadata.json"}
        ]}
    """.trimIndent()

    private fun metadata(applicationId: String = "com.alnajma.app") = """
        {"applicationId":"$applicationId","versionCode":12,"versionName":"1.2.0","apkAssetName":"al-najma-1.2.0.apk","checksumAssetName":"al-najma-1.2.0.apk.sha256","sha256":"$digest","signingCertificateSha256":"$certificate","mandatory":false}
    """.trimIndent()

    @Test fun parsesReleaseMetadataAndApiAssetSize() {
        val parsed = GitHubReleaseParser.parse(releaseJson(), metadata(), "$digest  al-najma-1.2.0.apk\n")
        assertEquals("v1.2.0", parsed.tagName)
        assertEquals("Bug fixes", parsed.releaseNotes)
        assertEquals(123456L, parsed.apkAsset.size)
        assertEquals("2026-12-18T00:00:00Z", parsed.publishedAt)
    }

    @Test fun comparesVersionCodesNumerically() {
        assertTrue(GitHubReleaseParser.hasUpdate(9L, 10L))
        assertFalse(GitHubReleaseParser.hasUpdate(10L, 10L))
        assertFalse(GitHubReleaseParser.hasUpdate(11L, 10L))
    }

    @Test fun rejectsChecksumOrApplicationMismatch() {
        val wrongDigest = "c".repeat(64)
        assertTrue(runCatching {
            GitHubReleaseParser.parse(releaseJson(), metadata(), "$wrongDigest  al-najma-1.2.0.apk")
        }.exceptionOrNull() is GitHubReleaseFailure)
        assertTrue(runCatching {
            GitHubReleaseParser.parse(releaseJson(), metadata("org.example.other"), "$digest  al-najma-1.2.0.apk")
        }.exceptionOrNull() is GitHubReleaseFailure)
    }
}
