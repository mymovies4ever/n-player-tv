package com.nemotv.player.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.MediaDrmCallback
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.nemotv.player.data.model.Channel
import com.nemotv.player.data.model.StreamSource
import com.nemotv.player.data.repository.ChannelRepository
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

@OptIn(UnstableApi::class)
class NemoExoPlayer(
    private val context: Context,
    private val repository: ChannelRepository? = null
) {

    var exoPlayer: ExoPlayer? = null
        private set

    var currentChannel: Channel? = null
        private set
    var currentSourceIndex: Int = 0
        private set

    private val playerScope = CoroutineScope(Dispatchers.Main)
    private var prepareJob: Job? = null
    private var isRefreshingTokens = false
    private var hasRefreshedTokenForCurrentChannel = false
    private val ottNavigatorUserAgent = ChannelRepository.OTT_NAVIGATOR_UA

    var onStateChanged: ((isPlaying: Boolean, isBuffering: Boolean, errorMsg: String?) -> Unit)? = null
    var onSourceSwitched: ((sourceIndex: Int, totalSources: Int) -> Unit)? = null

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    private inner class ClearKeyDrmCallback(
        private val keyOrUrl: String,
        private val userAgent: String = ottNavigatorUserAgent
    ) : MediaDrmCallback {
        override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): ByteArray {
            throw UnsupportedOperationException("ClearKey does not require provisioning")
        }

        override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): ByteArray {
            if (keyOrUrl.startsWith("http")) {
                val uasToTry = listOf(userAgent, ottNavigatorUserAgent).distinct()
                for (ua in uasToTry) {
                    try {
                        val req = Request.Builder()
                            .url(keyOrUrl)
                            .header("User-Agent", ua)
                            .build()
                        okHttpClient.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val body = resp.body?.bytes()
                                if (body != null && body.isNotEmpty()) {
                                    return body
                                }
                            }
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
                throw IOException("Failed to load ClearKey from $keyOrUrl")
            } else {
                val jsonBytes = buildClearKeyW3cJsonBytes(keyOrUrl)
                if (jsonBytes != null) {
                    return jsonBytes
                }
                throw IOException("Invalid ClearKey hex format: $keyOrUrl")
            }
        }
    }

    init {
        initPlayer()
    }

    fun ensurePlayerInitialized() {
        if (exoPlayer == null) {
            initPlayer()
        }
    }

    private fun initPlayer() {
        val renderersFactory = androidx.media3.exoplayer.DefaultRenderersFactory(context).apply {
            setExtensionRendererMode(androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            setEnableDecoderFallback(true)
        }
        val audioAttributes = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        // Ultra-Fast Live TV LoadControl: starts playback in 250ms instead of waiting for full chunks
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 1500,
                /* maxBufferMs = */ 10000,
                /* bufferForPlaybackMs = */ 250,
                /* bufferForPlaybackAfterRebufferMs = */ 500
            )
            .setTargetBufferBytes(12 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        exoPlayer = ExoPlayer.Builder(context, renderersFactory)
            .setAudioAttributes(audioAttributes, true)
            .setLoadControl(loadControl)
            .build().apply {
            playWhenReady = true
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    val isBuffering = state == Player.STATE_BUFFERING
                    val isPlaying = isPlaying
                    onStateChanged?.invoke(isPlaying, isBuffering, null)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    val isBuffering = exoPlayer?.playbackState == Player.STATE_BUFFERING
                    onStateChanged?.invoke(isPlaying, isBuffering, null)
                }

                override fun onPlayerError(error: PlaybackException) {
                    val cause = error.cause
                    val isAuthFailure = (cause is HttpDataSource.InvalidResponseCodeException &&
                            (cause.responseCode == 401 || cause.responseCode == 403))

                    val curCh = currentChannel
                    val curSrc = curCh?.sources?.getOrNull(currentSourceIndex)

                    if (isAuthFailure && repository != null && !isRefreshingTokens && !hasRefreshedTokenForCurrentChannel) {
                        hasRefreshedTokenForCurrentChannel = true
                        isRefreshingTokens = true
                        onStateChanged?.invoke(false, true, "Refreshing Live Stream Token...")
                        playerScope.launch {
                            val ok = repository.refreshLiveTokens()
                            isRefreshingTokens = false
                            if (ok) {
                                val ch = currentChannel
                                val updatedCh = repository.allChannels.firstOrNull { it.id == ch?.id }
                                if (updatedCh != null) {
                                    playChannel(updatedCh, 0)
                                    return@launch
                                }
                            }
                            switchNextSource("Token expired / Auth failure", isAutoFailover = true)
                        }
                        return
                    }

                    // Check for permanent dead links (404, 410, 502..504, DNS failure, corrupt manifest)
                    val isDeadLink = (cause is HttpDataSource.InvalidResponseCodeException &&
                            (cause.responseCode == 404 || cause.responseCode == 410 || cause.responseCode in 502..504)) ||
                            cause is java.net.UnknownHostException ||
                            cause is androidx.media3.common.ParserException

                    if (isDeadLink && curCh != null && curSrc != null && repository != null) {
                        repository.reportBrokenSource(curCh.id, curSrc.url)
                    }

                    val detail = when (cause) {
                        is HttpDataSource.InvalidResponseCodeException ->
                            "HTTP ${cause.responseCode} (${error.errorCodeName})"
                        else ->
                            "${error.errorCodeName}: ${cause?.localizedMessage ?: error.localizedMessage ?: "Stream error"}"
                    }
                    onStateChanged?.invoke(false, false, detail)
                    // Trigger bounded auto-failover (does not loop infinitely)
                    switchNextSource(detail, isAutoFailover = true)
                }
            })
        }
    }

    fun playChannel(channel: Channel, sourceIdx: Int = 0) {
        if (currentChannel?.id != channel.id) {
            hasRefreshedTokenForCurrentChannel = false
        }
        currentChannel = channel
        currentSourceIndex = sourceIdx
        val sources = channel.sources
        if (sources.isEmpty()) {
            onStateChanged?.invoke(false, false, "No stream sources available")
            return
        }

        val source = sources.getOrElse(sourceIdx) { sources[0] }

        // Check if token has an expired exp timestamp
        val cookie = source.headers?.get("Cookie") ?: ""
        val expMatch = Regex("exp=(\\d+)").find(cookie + " " + source.url)
        val expTime = expMatch?.groupValues?.get(1)?.toLongOrNull()
        val nowSec = System.currentTimeMillis() / 1000

        if (expTime != null && expTime < nowSec && repository != null && !isRefreshingTokens && !hasRefreshedTokenForCurrentChannel) {
            hasRefreshedTokenForCurrentChannel = true
            isRefreshingTokens = true
            // Refresh in background without stalling instant playback attempt
            playerScope.launch {
                repository.refreshLiveTokens()
                isRefreshingTokens = false
            }
        }

        playSource(source)
        onSourceSwitched?.invoke(sourceIdx, sources.size)
    }

    fun switchNextSource(reason: String = "Manual switch", isAutoFailover: Boolean = false): Boolean {
        val ch = currentChannel ?: return false
        val sources = ch.sources
        if (sources.size <= 1) {
            if (isAutoFailover) {
                onStateChanged?.invoke(false, false, "Stream unavailable: $reason")
            }
            return false
        }

        val nextIdx = currentSourceIndex + 1
        if (isAutoFailover) {
            if (nextIdx < sources.size) {
                playChannel(ch, nextIdx)
                return true
            } else {
                // Reached the end of available sources for this channel. Stop auto-failover to prevent infinite loops!
                onStateChanged?.invoke(false, false, "All ${sources.size} stream sources failed. Tap retry to restart.")
                return false
            }
        } else {
            // Manual user switch cycles through sources
            val wrapIdx = nextIdx % sources.size
            playChannel(ch, wrapIdx)
            return true
        }
    }

    private data class ResolvedStream(
        val finalUrl: String,
        val cookieHeader: String?
    )

    private fun resolveUserAgent(existingHeaders: Map<String, String>?): String {
        val customUa = existingHeaders?.entries
            ?.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
            ?.trim()
        return if (!customUa.isNullOrBlank()) customUa else ottNavigatorUserAgent
    }

    private fun resolveStreamRedirect(rawUrl: String, existingHeaders: Map<String, String>?): ResolvedStream {
        return try {
            val activeUa = resolveUserAgent(existingHeaders)
            val reqBuilder = Request.Builder()
                .url(rawUrl)
                .header("User-Agent", activeUa)
            existingHeaders?.forEach { (k, v) ->
                if (!k.equals("User-Agent", ignoreCase = true)) {
                    reqBuilder.header(k, v)
                }
            }
            val resp = okHttpClient.newCall(reqBuilder.build()).execute()
            val finalUrl = resp.request.url.toString()
            val setCookies = resp.headers("Set-Cookie")
                .mapNotNull { it.substringBefore(';').trim().takeIf { c -> c.contains('=') } }
            resp.close()

            val hdneaMatch = Regex("""__hdnea__=[^&\s]+""").find(finalUrl)
                ?: Regex("""__hdnea__=[^&\s]+""").find(rawUrl)

            val cookieParts = mutableListOf<String>()
            existingHeaders?.entries
                ?.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
                ?.value
                ?.takeIf { it.isNotBlank() }
                ?.let { cookieParts.add(it) }
            if (hdneaMatch != null && cookieParts.none { it.contains("__hdnea__=") }) {
                cookieParts.add(hdneaMatch.value)
            }
            setCookies.forEach { sc ->
                val name = sc.substringBefore('=')
                if (cookieParts.none { it.contains("$name=") }) {
                    cookieParts.add(sc)
                }
            }

            ResolvedStream(
                finalUrl = finalUrl,
                cookieHeader = cookieParts.takeIf { it.isNotEmpty() }?.joinToString("; ")
            )
        } catch (_: Exception) {
            val hdneaMatch = Regex("""__hdnea__=[^&\s]+""").find(rawUrl)
            ResolvedStream(
                finalUrl = rawUrl,
                cookieHeader = existingHeaders?.entries
                    ?.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
                    ?.value
                    ?: hdneaMatch?.value
            )
        }
    }

    private fun playSource(source: StreamSource) {
        val player = exoPlayer ?: return
        val rawUrl = source.url.trim()
        prepareJob?.cancel()
        onStateChanged?.invoke(false, true, "Connecting to Stream...")

        prepareJob = playerScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                resolveStreamRedirect(rawUrl, source.headers)
            }
            if (exoPlayer == null) return@launch

            val finalUrl = resolved.finalUrl
            val activeUa = resolveUserAgent(source.headers)
            val httpDataSourceFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(activeUa)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(6000)
                .setReadTimeoutMs(8000)

            val customHeaders = mutableMapOf<String, String>()
            source.headers?.forEach { (k, v) ->
                if (!k.equals("User-Agent", ignoreCase = true)) {
                    customHeaders[k] = v
                }
            }
            if (!resolved.cookieHeader.isNullOrBlank()) {
                customHeaders["Cookie"] = resolved.cookieHeader
            }
            if (customHeaders.isNotEmpty()) {
                httpDataSourceFactory.setDefaultRequestProperties(customHeaders)
            }

            val drmKey = source.drm?.key
            val activeDataSourceFactory: DataSource.Factory = if (!drmKey.isNullOrBlank()) {
                ClearKeyMpdDataSourceFactory(httpDataSourceFactory)
            } else {
                httpDataSourceFactory
            }

            val hlsMediaSourceFactory = androidx.media3.exoplayer.hls.HlsMediaSource.Factory(activeDataSourceFactory)
                .setAllowChunklessPreparation(true)

            val mediaSourceFactory = DefaultMediaSourceFactory(context)
                .setDataSourceFactory(activeDataSourceFactory)

            val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(finalUrl))

            val isMpd = finalUrl.contains(".mpd", ignoreCase = true) ||
                rawUrl.contains(".mpd", ignoreCase = true) ||
                source.manifestType == "mpd"
            val isHls = !isMpd && (finalUrl.contains(".m3u8", ignoreCase = true) ||
                rawUrl.contains(".m3u8", ignoreCase = true) ||
                source.manifestType == "hls")

            if (isMpd) {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
            } else if (isHls) {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
            }

            // Configure ClearKey DRM if present (supports HTTP key server or hex pair)
            if (!drmKey.isNullOrBlank()) {
                val callback = ClearKeyDrmCallback(drmKey, activeUa)
                val drmManager = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setMultiSession(true)
                    .setPlayClearSamplesWithoutKeys(true)
                    .build(callback)
                mediaSourceFactory.setDrmSessionManagerProvider { drmManager }
                hlsMediaSourceFactory.setDrmSessionManagerProvider { drmManager }

                val drmConfig = MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                    .setMultiSession(true)
                    .build()
                mediaItemBuilder.setDrmConfiguration(drmConfig)
            }

            val mediaItem = mediaItemBuilder.build()
            val mediaSource = if (isHls) {
                hlsMediaSourceFactory.createMediaSource(mediaItem)
            } else {
                mediaSourceFactory.createMediaSource(mediaItem)
            }
            player.setMediaSource(mediaSource)
            player.prepare()
            player.play()
        }
    }

    private fun buildClearKeyW3cJsonBytes(rawKey: String): ByteArray? {
        return try {
            val pairs = rawKey.split(",", "\n", " ")
                .map { it.trim() }
                .filter { it.contains(":") }

            if (pairs.isEmpty()) return null

            val encoder = Base64.getUrlEncoder().withoutPadding()
            val entries = mutableListOf<String>()

            for (pair in pairs) {
                val parts = pair.split(":")
                if (parts.size >= 2) {
                    val kidHex = parts[0].trim().replace("-", "").replace(" ", "")
                    val keyHex = parts[1].trim().replace("-", "").replace(" ", "")

                    if (kidHex.length % 2 == 0 && keyHex.length % 2 == 0 && kidHex.isNotEmpty() && keyHex.isNotEmpty()) {
                        val kidBytes = hexToBytes(kidHex)
                        val keyBytes = hexToBytes(keyHex)
                        val kidB64 = encoder.encodeToString(kidBytes)
                        val keyB64 = encoder.encodeToString(keyBytes)
                        entries.add("""{"kty":"oct","k":"$keyB64","kid":"$kidB64"}""")
                    }
                }
            }

            if (entries.isEmpty()) return null
            val json = """{"keys":[${entries.joinToString(",")}], "type":"temporary"}"""
            json.toByteArray(StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        val data = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            val high = Character.digit(hex[i], 16)
            val low = Character.digit(hex[i + 1], 16)
            data[i / 2] = ((high shl 4) + low).toByte()
            i += 2
        }
        return data
    }

    private inner class ClearKeyMpdDataSourceFactory(
        private val upstreamFactory: DataSource.Factory
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = ClearKeyMpdDataSource(upstreamFactory.createDataSource())
    }

    private inner class ClearKeyMpdDataSource(
        private val upstream: DataSource
    ) : DataSource {
        private var patchedBytes: ByteArray? = null
        private var readPos: Int = 0
        private var resolvedUri: Uri? = null

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val uriStr = dataSpec.uri.toString()
            if (!uriStr.contains(".mpd", ignoreCase = true)) {
                patchedBytes = null
                return upstream.open(dataSpec)
            }

            val xml = try {
                upstream.open(dataSpec)
                resolvedUri = upstream.uri ?: dataSpec.uri

                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = upstream.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT || n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toString(StandardCharsets.UTF_8.name())
            } finally {
                try { upstream.close() } catch (_: Exception) {}
            }
            val patchedXml = injectClearKeyContentProtection(xml)
            val bytes = patchedXml.toByteArray(StandardCharsets.UTF_8)
            patchedBytes = bytes
            readPos = 0
            return bytes.size.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val bytes = patchedBytes ?: return upstream.read(buffer, offset, length)
            if (length == 0) return 0
            val remaining = bytes.size - readPos
            if (remaining <= 0) return C.RESULT_END_OF_INPUT
            val toRead = minOf(length, remaining)
            System.arraycopy(bytes, readPos, buffer, offset, toRead)
            readPos += toRead
            return toRead
        }

        override fun getUri(): Uri? = if (patchedBytes != null) resolvedUri else upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

        override fun close() {
            if (patchedBytes != null) {
                patchedBytes = null
                readPos = 0
                resolvedUri = null
            } else {
                upstream.close()
            }
        }
    }

    private fun injectClearKeyContentProtection(mpdXml: String): String {
        if (mpdXml.contains("e2719d58-a985-b3c9-781a-b030af78d30e", ignoreCase = true)) {
            return mpdXml
        }
        val kidRegex = Regex(
            """(<ContentProtection\b[^>]*cenc:default_KID="([0-9a-fA-F-]+)"[^>]*/>)"""
        )
        var patched = kidRegex.replace(mpdXml) { match ->
            val tag = match.groupValues[1]
            val kidHex = match.groupValues[2].replace("-", "")
            if (kidHex.length != 32) return@replace tag
            val psshB64 = buildClearKeyV1PsshBase64(kidHex)
            "$tag\n      <ContentProtection schemeIdUri=\"urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e\"><cenc:pssh xmlns:cenc=\"urn:mpeg:cenc:2013\">$psshB64</cenc:pssh></ContentProtection>"
        }
        // Strip Widevine ContentProtection when ClearKey is explicitly injected so Media3 picks ClearKey cleanly
        if (patched != mpdXml) {
            patched = patched.replace(
                Regex("""<ContentProtection\b[^>]*urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed[^>]*/>""", RegexOption.IGNORE_CASE),
                ""
            )
        }
        return patched
    }

    private fun buildClearKeyV1PsshBase64(kidHex: String): String {
        val kidBytes = hexToBytes(kidHex)
        val clearKeySystemId = byteArrayOf(
            0xE2.toByte(), 0x71, 0x9D.toByte(), 0x58,
            0xA9.toByte(), 0x85.toByte(), 0xB3.toByte(), 0xC9.toByte(),
            0x78, 0x1A, 0xB0.toByte(), 0x30,
            0xAF.toByte(), 0x78, 0xD3.toByte(), 0x0E
        )
        val pssh = ByteArray(52)
        // Box size = 52
        pssh[3] = 52
        // "pssh"
        pssh[4] = 'p'.code.toByte(); pssh[5] = 's'.code.toByte(); pssh[6] = 's'.code.toByte(); pssh[7] = 'h'.code.toByte()
        // Version 1, flags 0
        pssh[8] = 1
        // SystemID (16 bytes at offset 12)
        System.arraycopy(clearKeySystemId, 0, pssh, 12, 16)
        // KID count = 1 (4 bytes at offset 28)
        pssh[31] = 1
        // KID (16 bytes at offset 32)
        System.arraycopy(kidBytes, 0, pssh, 32, 16)
        // Data size = 0 (4 bytes at offset 48..51)
        return Base64.getEncoder().encodeToString(pssh)
    }

    fun pause() {
        exoPlayer?.pause()
    }

    fun stop() {
        prepareJob?.cancel()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        exoPlayer?.clearVideoSurface()
    }

    fun releaseForBackground() {
        prepareJob?.cancel()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        exoPlayer?.clearVideoSurface()
        exoPlayer?.release()
        exoPlayer = null
    }

    fun release() {
        playerScope.cancel()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        exoPlayer?.clearVideoSurface()
        exoPlayer?.release()
        exoPlayer = null
    }
}
