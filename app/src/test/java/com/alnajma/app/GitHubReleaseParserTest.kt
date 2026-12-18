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
          {"name":"release.json","size":420,"browser_download_url":"https://github.com/Nejuz7/ALNajma/releases/download/$tag/release.json"}
        ]}
    """.trimIndent()

    private fun metadata(packageName: String = "com.alnajma.app") = """
        {"versionCode":12,"versionName":"1.2.0","packageName":"$packageName","apkFileName":"al-najma-1.2.0.apk","sha256":"$digest","signingCertificateSha256":"$certificate","releaseNotes":"Bug fixes","mandatory":false}
    """.trimIndent()

    private fun legacyMetadata() = """
        {"applicationId":"com.alnajma.app","versionCode":12,"versionName":"1.2.0","apkAssetName":"al-najma-1.2.0.apk","checksumAssetName":"al-najma-1.2.0.apk.sha256","sha256":"$digest","signingCertificateSha256":"$certificate","mandatory":false}
    """.trimIndent()

    @Test fun parsesReleaseMetadataAndApiAssetSize() {
        val parsed = GitHubReleaseParser.parse(releaseJson(), metadata())
        assertEquals("v1.2.0", parsed.tagName)
        assertEquals("Bug fixes", parsed.releaseNotes)
        assertEquals("com.alnajma.app", parsed.applicationId)
        assertEquals("al-najma-1.2.0.apk", parsed.apkAsset.name)
        assertEquals(digest, parsed.sha256)
        assertEquals(123456L, parsed.apkAsset.size)
        assertEquals("2026-12-18T00:00:00Z", parsed.publishedAt)
    }

    @Test fun continuesToParseExistingLegacyReleaseAssets() {
        val release = releaseJson().replace("release.json", "release-metadata.json")
        val parsed = GitHubReleaseParser.parse(release, legacyMetadata(), "$digest  al-najma-1.2.0.apk\n")
        assertEquals(12L, parsed.versionCode)
        assertEquals(certificate, parsed.signingCertificateSha256)
        assertEquals("Bug fixes", parsed.releaseNotes)
    }

    @Test fun comparesVersionCodesNumerically() {
        assertTrue(GitHubReleaseParser.hasUpdate(9L, 10L))
        assertFalse(GitHubReleaseParser.hasUpdate(10L, 10L))
        assertFalse(GitHubReleaseParser.hasUpdate(11L, 10L))
    }

    @Test fun rejectsChecksumOrApplicationMismatch() {
        val wrongDigest = "c".repeat(64)
        val legacyRelease = releaseJson().replace("release.json", "release-metadata.json")
        assertTrue(runCatching {
            GitHubReleaseParser.parse(legacyRelease, legacyMetadata(), "$wrongDigest  al-najma-1.2.0.apk")
        }.exceptionOrNull() is GitHubReleaseFailure)
        assertTrue(runCatching {
            GitHubReleaseParser.parse(releaseJson(), metadata("org.example.other"), "$digest  al-najma-1.2.0.apk")
        }.exceptionOrNull() is GitHubReleaseFailure)
    }
}
