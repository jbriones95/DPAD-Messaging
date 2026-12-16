package com.dpad.messaging.helpers

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.dpad.messaging.BuildConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException

object UpdateManager {
    private const val RELEASES_API_URL =
        "https://api.github.com/repos/jbriones95/DPAD-Messaging/releases/latest"
    private const val EXPERIMENTAL_API_URL =
        "https://api.github.com/repos/jbriones95/DPAD-Messaging/releases/tags/experimental"
    private const val RELEASE_ASSET_NAME = "app-release.apk"
    private const val EXPERIMENTAL_ASSET_PREFIX = "app-experimental-"
    private const val RELEASE_ASSET_PREFIX =
        "https://github.com/jbriones95/DPAD-Messaging/releases/download/"

    private val json = Json { ignoreUnknownKeys = true }

    sealed interface Result {
        data object UpToDate : Result
        data class Available(
            val versionName: String,
            val releaseNotes: String,
            val apk: File
        ) : Result
        data class Error(val message: String) : Result
    }

    @Serializable
    private data class Release(
        @SerialName("tag_name") val tagName: String,
        val body: String? = null,
        @SerialName("assets_url") val assetsUrl: String? = null,
        val assets: List<Asset> = emptyList()
    )

    @Serializable
    private data class Asset(
        val name: String,
        @SerialName("browser_download_url") val downloadUrl: String
    )

    suspend fun check(
        context: Context,
        onDownloadProgress: suspend (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result {
        return try {
            val experimental = Prefs.get().effectiveExperimentalUpdates()
            val release = fetchRelease(experimental)
            val asset = if (experimental) {
                release.assets
                    .filter { it.name.startsWith(EXPERIMENTAL_ASSET_PREFIX) && it.name.endsWith(".apk") }
                    .maxByOrNull { experimentalVersionCode(it.name) }
            } else {
                release.assets.firstOrNull { it.name == RELEASE_ASSET_NAME }
            }
                ?: return Result.Error("The release APK was not found")
            if (!asset.downloadUrl.startsWith(RELEASE_ASSET_PREFIX) ||
                runCatching { URL(asset.downloadUrl).protocol == "https" }.getOrDefault(false) != true
            ) {
                return Result.Error("The release APK URL is not trusted")
            }

            if (!experimental) {
                val versionName = release.tagName.removePrefix("v")
                if (!isNewer(versionName, BuildConfig.VERSION_NAME)) return Result.UpToDate
            } else if (experimentalVersionCode(asset.name) <= BuildConfig.VERSION_CODE) {
                return Result.UpToDate
            }

            val versionName = release.tagName.removePrefix("v")
            val apk = downloadApk(context, asset.downloadUrl, versionName, onDownloadProgress)
            validateApk(context, apk)
            Result.Available(versionName, release.body.orEmpty(), apk)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e.message ?: "Could not check for updates")
        }
    }

    private fun fetchRelease(experimental: Boolean): Release {
        val apiUrl = if (experimental) EXPERIMENTAL_API_URL else RELEASES_API_URL
        val connection = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "DPAD-Messaging/${BuildConfig.VERSION_NAME}")
        }
        val release = connection.useConnection { input ->
            if (input.responseCode !in 200..299) {
                throw IllegalStateException("GitHub returned HTTP ${input.responseCode}")
            }
            json.decodeFromString<Release>(input.inputStream.bufferedReader().readText())
        }
        // The release payload embeds at most 100 assets; page through the rest
        // so the newest experimental APK is always visible to the updater.
        val assetsUrl = release.assetsUrl ?: return release
        val allAssets = release.assets.toMutableList()
        var page = 1
        while (page <= 10) {
            val pageAssets = fetchAssetsPage("$assetsUrl?per_page=100&page=$page") ?: break
            if (pageAssets.isEmpty()) break
            allAssets.addAll(pageAssets)
            if (pageAssets.size < 100) break
            page++
        }
        return release.copy(assets = allAssets)
    }

    private fun fetchAssetsPage(url: String): List<Asset>? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "DPAD-Messaging/${BuildConfig.VERSION_NAME}")
        }
        return runCatching {
            connection.useConnection { input ->
                if (input.responseCode !in 200..299) return@useConnection null
                json.decodeFromString<List<Asset>>(input.inputStream.bufferedReader().readText())
            }
        }.getOrNull()
    }

    private fun experimentalVersionCode(assetName: String): Long {
        return Regex("^${EXPERIMENTAL_ASSET_PREFIX}(\\d+)\\.apk$")
            .matchEntire(assetName)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
    }

    private suspend fun downloadApk(
        context: Context,
        url: String,
        versionName: String,
        onProgress: suspend (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        val updateDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Tag-derived version names must never escape the update directory.
        val safeVersion = versionName.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', '_')
        val target = File(updateDir, "dpad-messaging-$safeVersion.apk")
        val temporary = File(updateDir, "$safeVersion.apk.part")
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "DPAD-Messaging/${BuildConfig.VERSION_NAME}")
        }

        try {
            connection.useConnection { input ->
                if (input.responseCode !in 200..299) {
                    throw IllegalStateException("Download failed with HTTP ${input.responseCode}")
                }
                @Suppress("DEPRECATION")
                val totalBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) input.contentLengthLong else input.contentLength.toLong()
                var downloadedBytes = 0L
                var lastReportedBytes = 0L
                temporary.outputStream().buffered().use { output ->
                    input.inputStream.buffered().use { stream ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            downloadedBytes += count
                            if (downloadedBytes - lastReportedBytes >= 512 * 1024 ||
                                (totalBytes > 0 && downloadedBytes >= totalBytes)
                            ) {
                                onProgress(downloadedBytes, totalBytes)
                                lastReportedBytes = downloadedBytes
                            }
                        }
                    }
                }
                onProgress(downloadedBytes, totalBytes)
            }
        } catch (e: Exception) {
            temporary.delete()
            throw e
        }
        if (target.exists()) target.delete()
        if (!temporary.renameTo(target)) throw IllegalStateException("Could not save the update")
        return target
    }

    private fun validateApk(context: Context, apk: File) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val info = context.packageManager.getPackageArchiveInfo(apk.path, flags)
            ?: throw IllegalStateException("The downloaded file is not a valid APK")
        if (info.packageName != context.packageName) {
            throw IllegalStateException("The downloaded APK belongs to another app")
        }
        val downloadedSigners = signingCertificates(info, flags)
        val installedSigners = runCatching {
            val installed = context.packageManager.getPackageInfo(context.packageName, flags)
            signingCertificates(installed, flags)
        }.getOrNull()
        if (installedSigners != null && downloadedSigners.isNotEmpty() &&
            downloadedSigners.toSet() != installedSigners.toSet()
        ) {
            throw IllegalStateException("The downloaded APK is signed by a different key")
        }
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        if (versionCode <= BuildConfig.VERSION_CODE) {
            throw IllegalStateException("The downloaded APK is not newer")
        }
        // The APK must be signed by the same certificate(s) as the installed
        // app. Android's installer enforces this too, but failing here keeps
        // a mismatched artifact from ever being presented as an update.
        val installedDigests = signingDigests(
            context.packageManager.getPackageInfo(context.packageName, flags)
        )
        val downloadedDigests = signingDigests(info)
        if (installedDigests.isEmpty() || downloadedDigests.intersect(installedDigests).isEmpty()) {
            throw IllegalStateException("The downloaded APK is signed by a different key")
        }
    }

    private fun signingDigests(info: android.content.pm.PackageInfo?): Set<String> {
        if (info == null) return emptySet()
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.toList().orEmpty()
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.toList().orEmpty()
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun signingCertificates(
        info: android.content.pm.PackageInfo,
        flags: Int
    ): List<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }?.toList()
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() }?.toList()
        } ?: return emptyList()
        return signatures.map { bytes ->
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
        }
    }

    private fun isNewer(candidate: String, current: String): Boolean {
        val candidateParts = candidate.split('.').mapNotNull { it.toIntOrNull() }
        val currentParts = current.split('.').mapNotNull { it.toIntOrNull() }
        if (candidateParts.isEmpty() || currentParts.isEmpty()) return false
        val size = maxOf(candidateParts.size, currentParts.size)
        for (index in 0 until size) {
            val candidatePart = candidateParts.getOrElse(index) { 0 }
            val currentPart = currentParts.getOrElse(index) { 0 }
            if (candidatePart != currentPart) return candidatePart > currentPart
        }
        return false
    }

    private inline fun <T> HttpURLConnection.useConnection(block: (HttpURLConnection) -> T): T {
        return try {
            block(this)
        } finally {
            disconnect()
        }
    }
}
