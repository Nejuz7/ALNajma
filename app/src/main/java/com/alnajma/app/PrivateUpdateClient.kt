package com.alnajma.app

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal data class UpdateTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMillis: Long
)

internal data class PrivateRelease(
    val applicationId: String,
    val versionCode: Long,
    val versionName: String,
    val releaseNotes: String,
    val apkFilename: String,
    val apkStoragePath: String,
    val sha256: String,
    val signingCertificateSha256: String,
    val releaseDate: String,
    val mandatory: Boolean,
    val signedDownloadUrl: String
)

internal class UpdateServiceFailure(
    val kind: Kind,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause) {
    enum class Kind { AUTHENTICATION, ACCESS_DENIED, UNAVAILABLE, INVALID_RESPONSE, DOWNLOAD }
}

/** Minimal HTTPS client for Supabase Auth and the private AL NAJMA release Edge Function. */
internal class PrivateUpdateClient(
    private val projectUrl: String,
    private val anonKey: String
) {
    private val base = projectUrl.trimEnd('/')

    val configured: Boolean
        get() = runCatching {
            val u = URL(base)
            u.protocol == "https" && u.host.isNotBlank() && anonKey.isNotBlank()
        }.getOrDefault(false)

    fun signIn(email: String, password: String): UpdateTokens {
        val response = request(
            "POST", "$base/auth/v1/token?grant_type=password", null,
            JSONObject().put("email", email).put("password", password), authenticationRequest = true
        )
        return tokens(response)
    }

    fun refresh(refreshToken: String): UpdateTokens {
        val response = request(
            "POST", "$base/auth/v1/token?grant_type=refresh_token", null,
            JSONObject().put("refresh_token", refreshToken), authenticationRequest = true
        )
        return tokens(response)
    }

    fun latest(accessToken: String): PrivateRelease? {
        val result = request("GET", "$base/functions/v1/alnajma-release", accessToken, null)
        if (!result.has("release") || result.isNull("release")) return null
        val value = result.getJSONObject("release")
        val signedUrl = value.getString("signedDownloadUrl")
        val checkedUrl = URL(signedUrl)
        val baseUrl = URL(base)
        if (!sameSecureOrigin(checkedUrl, baseUrl)) {
            throw UpdateServiceFailure(UpdateServiceFailure.Kind.INVALID_RESPONSE, "Download host did not match the release service")
        }
        val release = PrivateRelease(
            applicationId = value.getString("applicationId"),
            versionCode = value.getLong("versionCode"),
            versionName = value.getString("versionName"),
            releaseNotes = value.optString("releaseNotes"),
            apkFilename = value.getString("apkFilename"),
            apkStoragePath = value.getString("apkStoragePath"),
            sha256 = value.getString("sha256").normalizedDigest(),
            signingCertificateSha256 = value.getString("signingCertificateSha256").normalizedDigest(),
            releaseDate = value.getString("releaseDate"),
            mandatory = value.optBoolean("mandatory", false),
            signedDownloadUrl = signedUrl
        )
        if (release.applicationId != "com.alnajma.app" || release.versionCode <= 0 || release.versionName.isBlank() || release.sha256.length != 64 ||
            release.signingCertificateSha256.length != 64 || release.apkFilename.isBlank() ||
            release.apkStoragePath.isBlank() || release.signedDownloadUrl.isBlank()
        ) throw UpdateServiceFailure(UpdateServiceFailure.Kind.INVALID_RESPONSE, "Release metadata is incomplete")
        return release
    }

    fun download(release: PrivateRelease, destination: File, onProgress: (Int) -> Unit): File {
        val connection = open("GET", release.signedDownloadUrl, null)
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw UpdateServiceFailure(UpdateServiceFailure.Kind.DOWNLOAD, "APK download failed (HTTP $code)")
            }
            val length = connection.contentLength.toLong()
            if (length > MAX_APK_BYTES) throw UpdateServiceFailure(UpdateServiceFailure.Kind.DOWNLOAD, "APK exceeds allowed size")
            destination.parentFile?.mkdirs()
            FileOutputStream(destination).use { output ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var copied = 0L
                    var lastProgress = -1
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > MAX_APK_BYTES) throw UpdateServiceFailure(UpdateServiceFailure.Kind.DOWNLOAD, "APK exceeds allowed size")
                        output.write(buffer, 0, count)
                        if (length > 0) {
                            val value = ((copied * 100) / length).toInt().coerceIn(0, 100)
                            if (value != lastProgress) { lastProgress = value; onProgress(value) }
                        }
                    }
                }
            }
            if (!destination.isFile || destination.length() == 0L) {
                throw UpdateServiceFailure(UpdateServiceFailure.Kind.DOWNLOAD, "Downloaded APK is empty")
            }
            if (!destination.sha256().equals(release.sha256, ignoreCase = true)) {
                destination.delete()
                throw UpdateServiceFailure(UpdateServiceFailure.Kind.INVALID_RESPONSE, "APK checksum verification failed")
            }
            return destination
        } catch (e: UpdateServiceFailure) {
            throw e
        } catch (e: Exception) {
            destination.delete()
            throw UpdateServiceFailure(UpdateServiceFailure.Kind.DOWNLOAD, "APK download failed", e)
        } finally {
            connection.disconnect()
        }
    }

    private fun tokens(json: JSONObject): UpdateTokens {
        val access = json.optString("access_token")
        val refresh = json.optString("refresh_token")
        if (access.isBlank() || refresh.isBlank()) {
            throw UpdateServiceFailure(UpdateServiceFailure.Kind.AUTHENTICATION, "Authentication response was incomplete")
        }
        val expires = json.optLong("expires_in", 3600).coerceAtLeast(60)
        return UpdateTokens(access, refresh, System.currentTimeMillis() + expires * 1000)
    }

    private fun request(
        method: String,
        endpoint: String,
        bearer: String?,
        body: JSONObject?,
        authenticationRequest: Boolean = false
    ): JSONObject {
        val connection = open(method, endpoint, bearer)
        try {
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val failure = failureFor(code, "Release service request failed")
                if (authenticationRequest && code in 400..499 && code != 403) {
                    throw UpdateServiceFailure(UpdateServiceFailure.Kind.AUTHENTICATION, "Authentication failed")
                }
                throw failure
            }
            return JSONObject(response)
        } catch (e: UpdateServiceFailure) {
            throw e
        } catch (e: Exception) {
            throw UpdateServiceFailure(UpdateServiceFailure.Kind.UNAVAILABLE, "Release service is unavailable", e)
        } finally {
            connection.disconnect()
        }
    }

    private fun open(method: String, endpoint: String, bearer: String?): HttpURLConnection {
        try {
            val url = URL(endpoint)
            if (!sameSecureOrigin(url, URL(base))) {
                throw UpdateServiceFailure(UpdateServiceFailure.Kind.INVALID_RESPONSE, "Insecure or unexpected release service URL")
            }
            return (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("apikey", anonKey)
                setRequestProperty("Accept", "application/json")
                if (!bearer.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $bearer")
            }
        } catch (e: UpdateServiceFailure) {
            throw e
        } catch (e: Exception) {
            throw UpdateServiceFailure(UpdateServiceFailure.Kind.UNAVAILABLE, "Release service is unavailable", e)
        }
    }

    private fun failureFor(code: Int, message: String): UpdateServiceFailure = when (code) {
        401 -> UpdateServiceFailure(UpdateServiceFailure.Kind.AUTHENTICATION, message)
        403 -> UpdateServiceFailure(UpdateServiceFailure.Kind.ACCESS_DENIED, message)
        else -> UpdateServiceFailure(UpdateServiceFailure.Kind.UNAVAILABLE, message)
    }

    private fun sameSecureOrigin(candidate: URL, expected: URL): Boolean =
        candidate.protocol == "https" && expected.protocol == "https" &&
            candidate.host.equals(expected.host, ignoreCase = true) &&
            (if (candidate.port == -1) 443 else candidate.port) ==
            (if (expected.port == -1) 443 else expected.port)

    private fun String.normalizedDigest(): String = replace(":", "").replace(" ", "").lowercase()

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object { private const val MAX_APK_BYTES = 150L * 1024L * 1024L }
}
