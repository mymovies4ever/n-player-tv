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
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallback
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.nemotv.player.data.model.Channel
import com.nemotv.player.data.model.StreamSource
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.io.IOException

import androidx.media3.datasource.HttpDataSource
import com.nemotv.player.data.repository.ChannelRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
    private var isRefreshingTokens = false
    private var hasRefreshedTokenForCurrentChannel = false
    private val fallbackUserAgents = listOf(
        "OTT Navigator/1.6.7.4 (Linux;Android 11) ExoPlayerLib/2.15.1",
        "Mozilla/5.0 (SmartTV; NemoTV/2.0) AppleWebKit/537.36 Chrome/120.0",
        "Dalvik/2.1.0 (Linux; U; Android 11; Android TV Build/R)",
        "VLC/3.0.18 LibVLC/3.0.18"
    )
    private var currentUserAgentIndex = 0

    var onStateChanged: ((isPlaying: Boolean, isBuffering: Boolean, errorMsg: String?) -> Unit)? = null
    var onSourceSwitched: ((sourceIndex: Int, totalSources: Int) -> Unit)? = null

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    private inner class ClearKeyDrmCallback(
        private val keyOrUrl: String
    ) : MediaDrmCallback {
        override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): ByteArray {
            throw UnsupportedOperationException("ClearKey does not require provisioning")
        }

        override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): ByteArray {
            if (keyOrUrl.startsWith("http")) {
                try {
                    val req = Request.Builder()
                        .url(keyOrUrl)
                        .header("User-Agent", "@allinone_reborn")
                        .build()
                    val resp = okHttpClient.newCall(req).execute()
                    if (resp.isSuccessful) {
                        val body = resp.body?.bytes()
                        if (body != null && body.isNotEmpty()) {
                            return body
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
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

                    if (isAuthFailure && curSrc != null &&
                        curSrc.headers?.get("User-Agent") == null &&
                        currentUserAgentIndex + 1 < fallbackUserAgents.size
                    ) {
                        currentUserAgentIndex++
                        playSource(curSrc)
                        return
                    }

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

                    onStateChanged?.invoke(false, false, error.message)
                    // Trigger bounded auto-failover (does not loop infinitely)
                    switchNextSource("Playback error: ${error.errorCodeName}", isAutoFailover = true)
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
        currentUserAgentIndex = 0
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

    private fun playSource(source: StreamSource) {
        val player = exoPlayer ?: return
        val rawUrl = source.url.trim()

        val defaultUserAgent = source.headers?.get("User-Agent")
            ?: fallbackUserAgents.getOrElse(currentUserAgentIndex) { fallbackUserAgents[0] }

        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(defaultUserAgent)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(6000)
            .setReadTimeoutMs(8000)

        source.headers?.let { headers ->
            val custom = headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
            if (custom.isNotEmpty()) {
                httpDataSourceFactory.setDefaultRequestProperties(custom)
            }
        }

        val hlsMediaSourceFactory = androidx.media3.exoplayer.hls.HlsMediaSource.Factory(httpDataSourceFactory)
            .setAllowChunklessPreparation(true)

        val mediaSourceFactory = DefaultMediaSourceFactory(context)
            .setDataSourceFactory(httpDataSourceFactory)

        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(rawUrl))

        val isHls = rawUrl.contains(".m3u8", ignoreCase = true) || source.manifestType == "hls" || !rawUrl.contains(".mpd", ignoreCase = true)
        if (rawUrl.contains(".mpd", ignoreCase = true) || source.manifestType == "mpd") {
            mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
        } else if (isHls) {
            mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }

        // Configure ClearKey DRM if present (supports HTTP key server or hex pair)
        val drmKey = source.drm?.key
        if (!drmKey.isNullOrBlank()) {
            val callback = ClearKeyDrmCallback(drmKey)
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

    fun pause() {
        exoPlayer?.pause()
    }

    fun stop() {
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        exoPlayer?.clearVideoSurface()
    }

    fun releaseForBackground() {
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
