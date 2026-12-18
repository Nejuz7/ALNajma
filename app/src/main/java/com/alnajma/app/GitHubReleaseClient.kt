package com.alnajma.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

internal data class GitHubReleaseAsset(
    val name: String,
    val size: Long,
    val browserDownloadUrl: String
)

internal data class GitHubRelease(
    val tagName: String,
    val name: String,
    val releaseNotes: String,
    val publishedAt: String,
    val versionCode: Long,
    val versionName: String,
    val applicationId: String,
    val apkAsset: GitHubReleaseAsset,
    val sha256: String,
    val signingCertificateSha256: String?,
    val mandatory: Boolean
)

internal class GitHubReleaseFailure(
    val kind: Kind,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause) {
    enum class Kind { NO_RELEASE, SERVICE_UNAVAILABLE, INVALID_RELEASE }
}

/** Reads release.json from the public latest-release endpoint (and legacy metadata when needed). */
internal class GitHubReleaseClient {
    fun fetchLatest(): GitHubRelease {
        val releaseJson = requestText(LATEST_RELEASE_URL, MAX_RELEASE_JSON_BYTES, isApi = true)
        try {
            val root = JSONObject(releaseJson)
            val assets = root.getJSONArray("assets")
            val metadataAsset = uniqueAsset(assets, RELEASE_JSON_ASSET)
                ?: uniqueAsset(assets, LEGACY_METADATA_ASSET)
                ?: invalid("Release must include release.json")
            if (metadataAsset.size !in 1..MAX_METADATA_BYTES) invalid("Release metadata asset has an invalid size")
            val metadataJson = requestText(metadataAsset.browserDownloadUrl, MAX_METADATA_BYTES, isApi = false)
            val metadata = JSONObject(metadataJson)
            val isLegacy = metadataAsset.name == LEGACY_METADATA_ASSET
            val checksumName = metadata.optString("checksumAssetName").takeIf { isLegacy }
            val checksumText = checksumName?.let { name ->
                val checksumAsset = uniqueAsset(assets, name) ?: invalid("Legacy release checksum asset is missing")
                if (checksumAsset.size !in 1..MAX_CHECKSUM_BYTES) invalid("Release checksum asset has an invalid size")
                requestText(checksumAsset.browserDownloadUrl, MAX_CHECKSUM_BYTES, isApi = false)
            }
            return GitHubReleaseParser.parse(releaseJson, metadataJson, checksumText)
        } catch (failure: GitHubReleaseFailure) {
            throw failure
        } catch (failure: Exception) {
            throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "The latest GitHub release is incomplete", failure)
        }
    }

    private fun requestText(urlText: String, maxBytes: Int, isApi: Boolean): String {
        val requested = try { URL(urlText) } catch (e: Exception) {
            throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "Release contains an invalid asset URL", e)
        }
        val expectedHost = if (isApi) "api.github.com" else "github.com"
        if (requested.protocol != "https" || !requested.host.equals(expectedHost, ignoreCase = true)) {
            throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "Release URL is not a trusted HTTPS GitHub URL")
        }
        val connection = (requested.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "AL-NAJMA-Android-Updater")
            setRequestProperty("Accept", if (isApi) "application/vnd.github+json" else "application/octet-stream")
            if (isApi) setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val code = connection.responseCode
            if (code == 404 && isApi) {
                throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.NO_RELEASE, "No public release has been published yet")
            }
            if (code == 403 && isApi) {
                throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.SERVICE_UNAVAILABLE, "GitHub rate limit reached")
            }
            if (code !in 200..299) {
                throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.SERVICE_UNAVAILABLE, "GitHub request failed (HTTP $code)")
            }
            val finalUrl = connection.url
            if (finalUrl.protocol != "https") invalid("GitHub redirected to an insecure URL")
            val stream = connection.inputStream
            val output = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
            stream.use { input ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > maxBytes) invalid("GitHub response exceeded the allowed size")
                    output.write(buffer, 0, count)
                }
            }
            return output.toString(Charsets.UTF_8.name())
        } catch (failure: GitHubReleaseFailure) {
            throw failure
        } catch (failure: Exception) {
            throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.SERVICE_UNAVAILABLE, "GitHub is unavailable", failure)
        } finally {
            connection.disconnect()
        }
    }

    private fun uniqueAsset(assets: JSONArray, name: String): GitHubReleaseAsset? {
        val matches = mutableListOf<GitHubReleaseAsset>()
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            if (asset.optString("name") == name) {
                matches += GitHubReleaseAsset(
                    name = asset.getString("name"),
                    size = asset.getLong("size"),
                    browserDownloadUrl = asset.getString("browser_download_url")
                )
            }
        }
        if (matches.size > 1) invalid("Release must contain only one asset named $name")
        if (matches.isEmpty()) return null
        val match = matches.single()
        val url = runCatching { URL(match.browserDownloadUrl) }.getOrNull()
        if (url?.protocol != "https" || !url.host.equals("github.com", ignoreCase = true) ||
            !url.path.startsWith("/Nejuz7/ALNajma/releases/download/")) {
            invalid("Release asset URL does not belong to Nejuz7/ALNajma")
        }
        return match
    }

    companion object {
        const val LATEST_RELEASE_URL = "https://api.github.com/repos/Nejuz7/ALNajma/releases/latest"
        const val RELEASE_JSON_ASSET = "release.json"
        const val LEGACY_METADATA_ASSET = "release-metadata.json"
        const val MAX_APK_SIZE_BYTES = 150L * 1024L * 1024L
        private const val MAX_RELEASE_JSON_BYTES = 2 * 1024 * 1024
        private const val MAX_METADATA_BYTES = 64 * 1024
        private const val MAX_CHECKSUM_BYTES = 4 * 1024
    }
}

internal object GitHubReleaseParser {
    fun parse(releaseJson: String, metadataJson: String, checksumText: String? = null): GitHubRelease {
        try {
            val release = JSONObject(releaseJson)
            if (release.optBoolean("draft", false) || release.optBoolean("prerelease", false)) {
                invalid("Draft and pre-release builds are not eligible for updates")
            }
            val tag = release.getString("tag_name")
            val versionMetadata = JSONObject(metadataJson)
            val legacy = versionMetadata.has("applicationId")
            val applicationId = if (legacy) versionMetadata.getString("applicationId") else versionMetadata.getString("packageName")
            val versionCode = versionMetadata.getLong("versionCode")
            val versionName = versionMetadata.getString("versionName")
            val apkName = if (legacy) versionMetadata.getString("apkAssetName") else versionMetadata.getString("apkFileName")
            val sha256 = versionMetadata.getString("sha256").normalizedDigest()
            val certSha256 = versionMetadata.optString("signingCertificateSha256").takeIf { it.isNotBlank() }?.normalizedDigest()
            val mandatory = versionMetadata.optBoolean("mandatory", false)

            if (applicationId != "com.alnajma.app" || versionCode <= 0 || versionName.isBlank() ||
                tag != "v$versionName" || sha256.length != 64 || !sha256.matches(HEX_256) ||
                (certSha256 != null && (certSha256.length != 64 || !certSha256.matches(HEX_256))) ||
                apkName.isBlank() || '/' in apkName || '\\' in apkName || !apkName.endsWith(".apk", ignoreCase = true)) {
                invalid("Release metadata does not match the AL NAJMA release format")
            }
            val assets = release.getJSONArray("assets")
            val apk = findUniqueAsset(assets, apkName)
            if (legacy) {
                val checksumName = versionMetadata.getString("checksumAssetName")
                if (checksumName != "$apkName.sha256") invalid("Release checksum filename does not match the APK")
                findUniqueAsset(assets, checksumName)
            } else findUniqueAsset(assets, GitHubReleaseClient.RELEASE_JSON_ASSET)
            if (apk.size !in 1..GitHubReleaseClient.MAX_APK_SIZE_BYTES) invalid("APK asset size is invalid")
            if (legacy) {
                val checksum = parseChecksum(checksumText ?: invalid("Legacy release checksum is missing"), apkName)
                if (checksum != sha256) invalid("Published checksum does not match release metadata")
            }
            val publishedAt = release.getString("published_at")
            val notes = if (legacy) release.optString("body", "") else versionMetadata.optString("releaseNotes", "")
            if (!legacy && notes.isBlank()) invalid("Release notes are missing from release.json")
            val releaseName = release.optString("name").ifBlank { tag }
            return GitHubRelease(
                tagName = tag,
                name = releaseName,
                releaseNotes = notes,
                publishedAt = publishedAt,
                versionCode = versionCode,
                versionName = versionName,
                applicationId = applicationId,
                apkAsset = apk,
                sha256 = sha256,
                signingCertificateSha256 = certSha256,
                mandatory = mandatory
            )
        } catch (failure: GitHubReleaseFailure) {
            throw failure
        } catch (failure: Exception) {
            throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "Release metadata could not be parsed", failure)
        }
    }

    fun hasUpdate(installedVersionCode: Long, latestVersionCode: Long): Boolean =
        latestVersionCode > installedVersionCode

    private fun findUniqueAsset(assets: JSONArray, name: String): GitHubReleaseAsset {
        val matches = mutableListOf<GitHubReleaseAsset>()
        for (i in 0 until assets.length()) {
            val item = assets.optJSONObject(i) ?: continue
            if (item.optString("name") == name) {
                val asset = GitHubReleaseAsset(
                    item.getString("name"), item.getLong("size"), item.getString("browser_download_url")
                )
                val url = runCatching { URL(asset.browserDownloadUrl) }.getOrNull()
                if (url?.protocol != "https" || !url.host.equals("github.com", ignoreCase = true) ||
                    !url.path.startsWith("/Nejuz7/ALNajma/releases/download/")) {
                    invalid("Release asset URL does not belong to Nejuz7/ALNajma")
                }
                matches += asset
            }
        }
        if (matches.size != 1) invalid("Release must contain exactly one asset named $name")
        return matches.single()
    }

    private fun parseChecksum(text: String, apkName: String): String {
        val parts = text.trim().split(Regex("\\s+"), limit = 2)
        if (parts.isEmpty() || !parts[0].matches(HEX_256)) invalid("SHA-256 asset is malformed")
        if (parts.size == 2 && parts[1].removePrefix("*").substringAfterLast('/') != apkName) {
            invalid("SHA-256 asset refers to a different APK")
        }
        return parts[0].lowercase()
    }

    private fun String.normalizedDigest() = replace(":", "").replace(" ", "").lowercase()

    private val HEX_256 = Regex("^[0-9a-fA-F]{64}$")
}

private fun invalid(message: String): Nothing =
    throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, message)
