package com.nemotv.player.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.nemotv.player.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val version: String,
    val tagName: String,
    val title: String,
    val notes: String,
    val apkUrl: String,
    val apkSizeBytes: Long
)

class OtaUpdateManager(private val context: Context) {

    companion object {
        const val LATEST_RELEASE_API = "https://api.github.com/repos/mymovies4ever/n-player-tv/releases/latest"
        private const val UPDATE_DIR = "updates"
        private const val UPDATE_APK_NAME = "nemotv-update.apk"
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    val currentVersion: String
        get() = BuildConfig.VERSION_NAME

    suspend fun checkForUpdate(): ReleaseInfo? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("$LATEST_RELEASE_API?t=${System.currentTimeMillis()}")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "NemoTV-AndroidTV/${BuildConfig.VERSION_NAME}")
                .header("Cache-Control", "no-cache")
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body?.string() ?: return@withContext null
                val obj = json.parseToJsonElement(body).jsonObject

                val tagName = obj["tag_name"]?.jsonPrimitive?.content ?: return@withContext null
                val remoteVersion = tagName.trim().removePrefix("v").removePrefix("V")
                if (!isNewerVersion(remoteVersion, BuildConfig.VERSION_NAME)) {
                    return@withContext null
                }

                val assets = obj["assets"]?.jsonArray ?: return@withContext null
                var apkUrl: String? = null
                var apkSize = 0L
                for (assetEl in assets) {
                    val asset = assetEl.jsonObject
                    val name = asset["name"]?.jsonPrimitive?.content ?: ""
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset["browser_download_url"]?.jsonPrimitive?.content
                        apkSize = asset["size"]?.jsonPrimitive?.longOrNull ?: 0L
                        break
                    }
                }
                if (apkUrl.isNullOrBlank()) return@withContext null

                val title = obj["name"]?.jsonPrimitive?.content ?: "NemoTV v$remoteVersion"
                val notes = obj["body"]?.jsonPrimitive?.content ?: ""

                ReleaseInfo(
                    version = remoteVersion,
                    tagName = tagName,
                    title = title,
                    notes = notes,
                    apkUrl = apkUrl,
                    apkSizeBytes = apkSize
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    suspend fun downloadApk(
        release: ReleaseInfo,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        try {
            val dir = File(context.cacheDir, UPDATE_DIR)
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, UPDATE_APK_NAME)
            if (outFile.exists()) outFile.delete()

            val req = Request.Builder()
                .url(release.apkUrl)
                .header("User-Agent", "NemoTV-AndroidTV/${BuildConfig.VERSION_NAME}")
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body ?: return@withContext null
                val totalBytes = if (body.contentLength() > 0) body.contentLength() else release.apkSizeBytes

                body.byteStream().use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var bytesRead: Int
                        var downloaded = 0L
                        var lastPercent = -1

                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                            downloaded += bytesRead
                            if (totalBytes > 0) {
                                val percent = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    withContext(Dispatchers.Main) {
                                        onProgress(percent, downloaded, totalBytes)
                                    }
                                }
                            }
                        }
                        output.flush()
                    }
                }
            }
            outFile
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun canInstallPackages(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun installApk(apkFile: File): Boolean {
        return try {
            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        val rParts = remote.split(".", "-", "+").mapNotNull { it.toIntOrNull() }
        val cParts = current.split(".", "-", "+").mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }
}
