package com.nemotv.player.data.repository

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nemotv.player.data.epg.EpgRepository
import com.nemotv.player.data.model.Channel
import com.nemotv.player.data.model.EpgProgram
import com.nemotv.player.data.model.StreamSource
import com.nemotv.player.data.model.DrmConfig
import com.nemotv.player.data.model.PlaylistEntry
import com.nemotv.player.data.model.MasterConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class ChannelRepository(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    companion object {
        const val MASTER_CONFIG_URL = "https://nemotv-config.mymovies4ever.workers.dev/"
        const val OTT_NAVIGATOR_UA = "OTT Navigator/1.6.7.4 (Linux;Android 11) ExoPlayerLib/2.15.1"
        private const val CACHE_FILE_NAME = "channels_cache_v6.json"

        val DEAD_DOMAINS = listOf(
            "bq32.short.gy",
            "vodep",
            "player.mrfooll.xyz",
            "fast1.mrfooll.xyz",
            "madflixmovies.online",
            "premiumplug.fun",
            "app.ashokadigital.net",
            "play.applelive.in",
            "live.skystream.in",
            "streamflexsmm.in",
            "example.com",
            "lovable.app",
            "m3u8playlistterminal",
            "localhost",
            "127.0.0.1"
        )
    }

    fun isDeadSource(url: String): Boolean {
        if (url.isBlank() || !url.startsWith("http")) return true
        val uLower = url.lowercase(Locale.ROOT)
        return DEAD_DOMAINS.any { uLower.contains(it) }
    }

    fun reportBrokenSource(channelId: String, brokenUrl: String) {
        val cleanUrl = brokenUrl.substringBefore('?')
        val current = allChannels.toMutableList()
        val index = current.indexOfFirst { it.id == channelId }
        if (index == -1) return

        val ch = current[index]

        // If the channel has multiple stream sources, demote the failing source to the end so working backups are tried first
        if (ch.sources.size > 1) {
            val failingSource = ch.sources.firstOrNull { it.url.substringBefore('?') == cleanUrl }
            if (failingSource != null) {
                val reordered = ch.sources.filter { it.url.substringBefore('?') != cleanUrl } + failingSource
                current[index] = ch.copy(sources = reordered)
                allChannels = current
                saveToDiskCache(current)
            }
        }
        // Note: We deliberately DO NOT delete channels on runtime playback errors!
        // Temporary server downtime, buffering, or ISP glitches will never erase channels from your guide.
    }

    fun normalizeCanonicalName(raw: String): String {
        var s = raw.trim()
        // 1. Remove bracketed tags like [1080p], [FHD], [HD], [4K], etc.
        s = s.replace(Regex("""\[[^\]]*\]"""), "")
        // 2. Remove parenthesized tags like (Backup), (FHD), (HEVC), (Tata), (Jio), (AirTel), (Live)
        s = s.replace(Regex("""\((?:backup|fhd|hevc|1080p|720p|4k|tata|jio|airtel|live|eng|hin|tam|mal|tel)[^)]*\)""", RegexOption.IGNORE_CASE), "")
        // 3. Remove trailing pipe tags e.g. " | 1080p | FHD"
        s = s.replace(Regex("""\s*\|\s*(?:fhd|1080p|720p|hevc|4k|h265|x265).*$""", RegexOption.IGNORE_CASE), "")
        // 4. Remove trailing dots, colons, dashes
        s = s.replace(Regex("""[\s\-_.:|]+$"""), "")
        // 5. Clean movie metadata if movie
        val (cleanName, _, _) = cleanMovieMetadata(s)
        // 6. Return pure alphanumeric normalized string
        return cleanName.lowercase(Locale.ROOT).replace(Regex("""[^a-z0-9]"""), "")
    }

    var allChannels by mutableStateOf<List<Channel>>(emptyList())
        private set

    var isSyncing by mutableStateOf(false)
        private set

    val categories: MutableList<String> = mutableStateListOf("All Channels")
    val languages: MutableList<String> = mutableStateListOf("All Languages")

    var onChannelsUpdated: (() -> Unit)? = null
    private var periodicSyncJob: kotlinx.coroutines.Job? = null
    private val epgRepository = EpgRepository()
    private val discoveredEpgUrls = mutableSetOf<String>()

    suspend fun initialize(): List<Channel> = withContext(Dispatchers.IO) {
        // 1. Always wipe all disk caches on reload so stale playlists never appear
        try {
            File(context.filesDir, CACHE_FILE_NAME).delete()
            File(context.filesDir, "channels_cache.json").delete()
            for (v in 2..5) {
                File(context.filesDir, "channels_cache_v$v.json").delete()
            }
        } catch (_: Exception) {}

        withContext(Dispatchers.Main) {
            allChannels = emptyList()
            isSyncing = true
        }

        // 2. Fetch fresh channels directly from Cloudflare Worker config
        try {
            refreshLiveTokens()
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            withContext(Dispatchers.Main) {
                isSyncing = false
            }
        }

        startPeriodicSync()
        allChannels
    }

    fun startPeriodicSync() {
        if (periodicSyncJob?.isActive == true) return
        periodicSyncJob = CoroutineScope(Dispatchers.IO).launch {
            while (true) {
                kotlinx.coroutines.delay(15 * 60 * 1000L) // Automatically refresh every 15 minutes
                try {
                    refreshLiveTokens()
                } catch (_: Exception) {}
            }
        }
    }

    suspend fun forceClearCacheAndSync(): Int = withContext(Dispatchers.IO) {
        withContext(Dispatchers.Main) {
            isSyncing = true
        }
        try {
            // 1. Wipe all disk caches and old in-memory channels
            try {
                File(context.filesDir, CACHE_FILE_NAME).delete()
                File(context.filesDir, "channels_cache.json").delete()
                for (v in 2..5) {
                    File(context.filesDir, "channels_cache_v$v.json").delete()
                }
            } catch (_: Exception) {}

            withContext(Dispatchers.Main) {
                allChannels = emptyList()
            }

            // 2. Refresh live tokens bypassing any HTTP caches
            val ok = refreshLiveTokens()
            if (ok) allChannels.size else 0
        } catch (e: Exception) {
            e.printStackTrace()
            0
        } finally {
            withContext(Dispatchers.Main) {
                isSyncing = false
            }
        }
    }

    fun refreshLiveTokensAsync() {
        CoroutineScope(Dispatchers.IO).launch {
            refreshLiveTokens()
        }
    }

    data class ParsedM3u(
        val channels: List<Channel>,
        val sources: Map<String, StreamSource>,
        val epgUrls: List<String> = emptyList()
    )

    suspend fun refreshLiveTokens(): Boolean = withContext(Dispatchers.IO) {
        try {
            // 1. Fetch master config from Cloudflare Worker (strictly bypassing any HTTP/CDN cache)
            val playlistsToFetch = mutableListOf<PlaylistEntry>()
            try {
                val configReq = Request.Builder()
                    .url("$MASTER_CONFIG_URL?t=${System.currentTimeMillis()}&nocache=${System.nanoTime()}")
                    .header("User-Agent", OTT_NAVIGATOR_UA)
                    .header("Cache-Control", "no-cache, no-store, must-revalidate")
                    .header("Pragma", "no-cache")
                    .build()
                val configResp = httpClient.newCall(configReq).execute()
                if (configResp.isSuccessful) {
                    val configText = configResp.body?.string()
                    if (!configText.isNullOrBlank()) {
                        val parsed = json.decodeFromString<MasterConfig>(configText)
                        playlistsToFetch.addAll(parsed.playlists.filter { it.enabled })
                    }
                }
            } catch (ce: Exception) {
                ce.printStackTrace()
            }

            if (playlistsToFetch.isEmpty()) return@withContext false

            val allLiveSources = mutableMapOf<String, StreamSource>()
            val allParsedChannels = mutableListOf<Channel>()
            val allEpgUrls = mutableSetOf<String>()

            for (pl in playlistsToFetch) {
                try {
                    val req = Request.Builder()
                        .url("${pl.url}${if (pl.url.contains("?")) "&" else "?"}t=${System.currentTimeMillis()}&nocache=${System.nanoTime()}")
                        .header("User-Agent", OTT_NAVIGATOR_UA)
                        .header("Cache-Control", "no-cache, no-store, must-revalidate")
                        .header("Pragma", "no-cache")
                        .build()
                    val resp = httpClient.newCall(req).execute()
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank() && (body.contains("#EXTM3U") || body.contains("#EXTINF"))) {
                            val parsed = parseM3u(body, pl.name)
                            allLiveSources.putAll(parsed.sources)
                            allParsedChannels.addAll(parsed.channels)
                            allEpgUrls.addAll(parsed.epgUrls)
                        }
                    }
                } catch (pe: Exception) {
                    pe.printStackTrace()
                }
            }

            if (allParsedChannels.isEmpty()) return@withContext false

            // Deduplicate and aggregate channels solely from the active playlists
            val tvgMap = mutableMapOf<String, Channel>()
            val canonicalMap = mutableMapOf<String, Channel>()
            val orderedList = mutableListOf<Channel>()

            for (ch in allParsedChannels) {
                val validSources = ch.sources.filter { !isDeadSource(it.url) }
                if (validSources.isEmpty()) continue

                val canonical = normalizeCanonicalName(ch.name)
                val tvg = ch.tvgId?.trim()

                val existing = (if (!tvg.isNullOrBlank() && tvg != "0") tvgMap[tvg] else null)
                    ?: (if (canonical.length >= 3) canonicalMap[canonical] else null)

                if (existing != null) {
                    val existingUrls = existing.sources.map { it.url.substringBefore('?') }.toSet()
                    val newSources = validSources.filter { it.url.substringBefore('?') !in existingUrls }
                    if (newSources.isNotEmpty()) {
                        val bestLogo = if (!existing.logo.isNullOrBlank()) existing.logo else ch.logo
                        val updated = existing.copy(
                            sources = existing.sources + newSources,
                            logo = bestLogo
                        )
                        val idx = orderedList.indexOf(existing)
                        if (idx != -1) {
                            orderedList[idx] = updated
                        }
                        if (!updated.tvgId.isNullOrBlank()) tvgMap[updated.tvgId] = updated
                        val uCanon = normalizeCanonicalName(updated.name)
                        if (uCanon.isNotBlank()) canonicalMap[uCanon] = updated
                    }
                } else {
                    val cleanCh = ch.copy(sources = validSources)
                    orderedList.add(cleanCh)
                    if (!tvg.isNullOrBlank() && tvg != "0") tvgMap[tvg] = cleanCh
                    if (canonical.length >= 3) canonicalMap[canonical] = cleanCh
                }
            }

            if (orderedList.isEmpty()) return@withContext false

            val sorted = sortChannels(orderedList)
            val numbered = sorted.mapIndexed { idx, ch ->
                ch.copy(channelNumber = idx + 1)
            }

            withContext(Dispatchers.Main) {
                allChannels = numbered
                extractFilters()
                onChannelsUpdated?.invoke()
            }
            saveToDiskCache(numbered)
            // Load real XMLTV EPG feeds discovered in M3U headers asynchronously (never blocks channel loading/playback)
            if (allEpgUrls.isNotEmpty()) {
                discoveredEpgUrls.clear()
                discoveredEpgUrls.addAll(allEpgUrls)
            }
            val feedsToLoad = discoveredEpgUrls.toList()
            if (feedsToLoad.isNotEmpty()) {
                val wantedIds = numbered.mapNotNull { it.tvgId?.trim() }.filter { it.isNotEmpty() && it != "0" }.toSet()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        epgRepository.loadEpgFeeds(feedsToLoad, wantedIds)
                    } catch (_: Exception) {}
                }
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    data class MovieMeta(val name: String, val year: String?, val rating: String?)

    fun cleanMovieMetadata(raw: String): MovieMeta {
        if (raw.isBlank()) return MovieMeta("", null, null)
        var clean = raw.trim()
        // 1. Remove broken image prefix fragments e.g. "0,720,1080_.jpg"
        clean = clean.replace(Regex("""^["\s\d,._]*\.jpe?g["\s,]*""", RegexOption.IGNORE_CASE), "")
        // 2. Remove group prefix e.g. VT 🎬| or #
        clean = clean.replace(Regex("""^(?:VT\s*🎬\s*\|?|#)\s*""", RegexOption.IGNORE_CASE), "")
        // 3. Extract pure movie name before (IMDb ... Director ...) or (2024 ...)
        val match = Regex("""^([^(|]+)""").find(clean)
        var name = match?.groupValues?.get(1)?.trim() ?: clean
        // Strip trailing resolution tags
        name = name.replace(Regex("""\s*(?:True\s*HD|1080p|720p|Atmos|WEB-DL|HEVC|x264|x265|HQ|HD).*$""", RegexOption.IGNORE_CASE), "").trim()

        val yearMatch = Regex("""\b(19\d{2}|20\d{2})\b""").find(clean)
        val year = yearMatch?.groupValues?.get(1)

        val ratingMatch = Regex("""(?:IMDb|𝗜𝗠𝗗𝗯)\s*([\d.]+)""", RegexOption.IGNORE_CASE).find(clean)
        val rating = ratingMatch?.groupValues?.get(1)

        return MovieMeta(if (name.isNotBlank()) name else raw, year, rating)
    }

    private val languagePriorityMap = mapOf(
        "Malayalam" to 1,
        "Tamil" to 2,
        "Telugu" to 3,
        "Kannada" to 4,
        "Hindi" to 5,
        "English" to 6,
        "Bengali" to 7,
        "Marathi" to 8,
        "Punjabi" to 9,
        "Gujarati" to 10,
        "Odia" to 11,
        "Assamese" to 12,
        "Bhojpuri" to 13,
        "Urdu" to 14,
        "General" to 99
    )

    fun sortChannels(channels: List<Channel>): List<Channel> {
        return channels.sortedWith(Comparator { a, b ->
            // 1. LIVE TV CHANNELS ALWAYS COME FIRST BEFORE VOD MOVIES!
            val movieA = if (a.isMovie) 1 else 0
            val movieB = if (b.isMovie) 1 else 0
            if (movieA != movieB) {
                return@Comparator movieA.compareTo(movieB)
            }

            // 2. Language Priority
            val langA = a.language ?: "General"
            val langB = b.language ?: "General"
            val pA = languagePriorityMap[langA] ?: 999
            val pB = languagePriorityMap[langB] ?: 999
            if (pA != pB) {
                return@Comparator pA.compareTo(pB)
            }

            // 3. Alphabetical
            a.name.compareTo(b.name, ignoreCase = true)
        })
    }

    private fun parseM3u(content: String, playlistName: String = "Live Playlist"): ParsedM3u {
        val sourcesMap = mutableMapOf<String, StreamSource>()
        val channelsList = mutableListOf<Channel>()
        val epgUrls = mutableListOf<String>()
        val lines = content.split('\n')

        var curTvgId: String? = null
        var curName: String? = null
        var curTitle: String = ""
        var curLogo: String? = null
        var curGroup: String? = null
        var curLangAttr: String? = null
        var curLicenseKey: String? = null
        var curCookie: String? = null
        var curUa: String = OTT_NAVIGATOR_UA

        val tvgIdRegex = Regex("""tvg-id="([^"]+)"""")
        val tvgNameRegex = Regex("""tvg-name="([^"]+)"""")
        val tvgLogoRegex = Regex("""tvg-logo="([^"]+)"""")
        val tvgLangRegex = Regex("""tvg-language="([^"]+)"""")
        val groupTitleRegex = Regex("""group-title="([^"]+)"""")
        val xTvgUrlRegex = Regex("""x-tvg-url="([^"]+)"""")

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#EXTM3U")) {
                val epgMatch = xTvgUrlRegex.find(line)
                epgMatch?.groupValues?.get(1)
                    ?.split(",")
                    ?.map { it.trim() }
                    ?.filter { it.startsWith("http") }
                    ?.forEach { epgUrls.add(it) }
            } else if (line.startsWith("#EXTINF:")) {
                curLicenseKey = null
                curCookie = null
                curUa = OTT_NAVIGATOR_UA

                val idMatch = tvgIdRegex.find(line)
                val nameMatch = tvgNameRegex.find(line)
                val logoMatch = tvgLogoRegex.find(line)
                val langMatch = tvgLangRegex.find(line)
                val groupMatch = groupTitleRegex.find(line)
                val commaIdx = line.lastIndexOf(',')
                val title = if (commaIdx != -1) line.substring(commaIdx + 1).trim() else ""

                curTvgId = idMatch?.groupValues?.get(1)?.trim()
                curName = (nameMatch?.groupValues?.get(1)?.trim() ?: title).lowercase(Locale.ROOT)
                curTitle = if (title.isNotBlank()) title else (nameMatch?.groupValues?.get(1)?.trim() ?: "Live Channel")
                curLogo = logoMatch?.groupValues?.get(1)?.trim()
                curGroup = groupMatch?.groupValues?.get(1)?.trim()
                curLangAttr = langMatch?.groupValues?.get(1)?.trim()
            } else if (line.startsWith("#KODIPROP:inputstream.adaptive.license_key=")) {
                curLicenseKey = line.substringAfter('=').trim()
            } else if (line.startsWith("#EXTVLCOPT:http-user-agent=")) {
                val parsedUa = line.substringAfter('=').trim()
                curUa = if (parsedUa.isNotBlank()) parsedUa else OTT_NAVIGATOR_UA
            } else if (line.startsWith("#EXTHTTP:")) {
                try {
                    val jsonPart = line.substring(9).trim()
                    val cookieMatch = Regex(""""cookie"\s*:\s*"([^"]+)"""").find(jsonPart)
                    curCookie = cookieMatch?.groupValues?.get(1)
                } catch (_: Exception) {}
            } else if (!line.startsWith("#") && line.startsWith("http")) {
                // Ignore dead or placeholder endpoints
                if (isDeadSource(line)) continue

                val headers = mutableMapOf("User-Agent" to curUa)
                if (!curCookie.isNullOrBlank()) {
                    headers["Cookie"] = curCookie
                }

                val drmConfig = if (!curLicenseKey.isNullOrBlank()) {
                    DrmConfig(type = "clearkey", key = curLicenseKey)
                } else null

                val manifestType = if (line.contains(".mpd", ignoreCase = true)) "mpd" else "hls"

                val source = StreamSource(
                    url = line,
                    manifestType = manifestType,
                    drm = drmConfig,
                    headers = headers,
                    playlistName = playlistName
                )

                if (!curTvgId.isNullOrBlank()) {
                    sourcesMap[curTvgId] = source
                }
                if (!curName.isNullOrBlank()) {
                    val norm = curName.replace(Regex("[^a-z0-9]"), "")
                    sourcesMap[norm] = source
                }

                val chId = if (!curTvgId.isNullOrBlank()) "tvg_$curTvgId" else "ch_${curName?.replace(Regex("[^a-z0-9]"), "")}"

                val gLower = (curGroup ?: "").lowercase(Locale.ROOT)
                val tLower = curTitle.lowercase(Locale.ROOT)
                val hasYear = Regex("""\((?:19|20)\d{2}\)""").containsMatchIn(tLower) || Regex("""\b(?:19|20)\d{2}\b""").containsMatchIn(tLower)
                val isVodGroup = gLower.contains("vod") || gLower.contains("vt 🎬") ||
                        gLower.contains("tamil movies") || gLower.contains("hindi movies") ||
                        gLower.contains("telugu movies") || gLower.contains("malayalam movies")
                val isMovie = isVodGroup || hasYear

                var finalTitle = curTitle
                var metaYear: String? = null
                var metaRating: String? = null
                if (isMovie) {
                    val meta = cleanMovieMetadata(curTitle)
                    finalTitle = meta.name
                    metaYear = meta.year
                    metaRating = meta.rating
                }

                val detectedCat = if (isMovie) "Movies" else detectCategory(curGroup, finalTitle)
                val detectedLang = if (!curLangAttr.isNullOrBlank()) {
                    normalizeLanguage(curLangAttr!!)
                } else {
                    detectLanguage(curGroup, finalTitle)
                }

                val ch = Channel(
                    id = chId,
                    name = finalTitle,
                    title = finalTitle,
                    tvgId = curTvgId,
                    logo = curLogo,
                    group = curGroup,
                    category = detectedCat,
                    language = detectedLang,
                    isMovie = isMovie,
                    year = metaYear,
                    rating = metaRating,
                    sources = listOf(source)
                )
                channelsList.add(ch)
            }
        }
        return ParsedM3u(channelsList, sourcesMap, epgUrls.distinct())
    }

    private fun normalizeLanguage(raw: String): String {
        val s = raw.trim().lowercase(Locale.ROOT)
        return when {
            s.contains("malayalam") || s.contains("malyalam") -> "Malayalam"
            s.contains("tamil") -> "Tamil"
            s.contains("telugu") -> "Telugu"
            s.contains("kannada") -> "Kannada"
            s.contains("hindi") -> "Hindi"
            s.contains("english") -> "English"
            s.contains("bengali") || s.contains("bangla") -> "Bengali"
            s.contains("marathi") -> "Marathi"
            s.contains("punjabi") -> "Punjabi"
            s.contains("gujarati") -> "Gujarati"
            s.contains("odia") || s.contains("oriya") -> "Odia"
            s.contains("assamese") -> "Assamese"
            s.contains("bhojpuri") -> "Bhojpuri"
            s.contains("urdu") -> "Urdu"
            s.contains("nepali") -> "Nepali"
            s.contains("french") -> "French"
            else -> raw.trim().replaceFirstChar { it.uppercaseChar() }.ifBlank { "General" }
        }
    }

    private fun detectCategory(group: String?, name: String): String {
        val g = (group ?: "").lowercase(Locale.ROOT)
        val s = "$g $name".lowercase(Locale.ROOT)
        return when {
            g.contains("zee5") -> "ZEE5"
            g.contains("sunnxt") -> "SunNxt"
            g.contains("sonyliv") || g.contains("sony liv") -> "SonyLIV"
            g.contains("local channel") -> "Local"
            g.contains("lifestyle") -> "Lifestyle"
            g.contains("educational") -> "Educational"
            g.contains("international") || g.contains("srilanka") || g.contains("pluto") || g.contains("rakuten") -> "International"
            s.contains("sport") || s.contains("cricket") || s.contains("football") -> "Sports"
            s.contains("news") || s.contains("samachar") -> "News"
            s.contains("kid") || s.contains("cartoon") || s.contains("pogo") || s.contains("nick") -> "Kids"
            s.contains("music") || s.contains("song") || s.contains("mtv") || s.contains("9x") -> "Music"
            s.contains("infotain") || s.contains("discovery") || s.contains("nat geo") || s.contains("history") -> "Infotainment"
            s.contains("devotion") || s.contains("bhakti") || s.contains("spiritual") || s.contains("prarthana") -> "Devotional"
            s.contains("movie") || s.contains("cinema") -> "Movies"
            else -> "Entertainment"
        }
    }

    private fun detectLanguage(group: String?, name: String): String {
        val s = "${group ?: ""} $name".lowercase(Locale.ROOT)
        return when {
            s.contains("malayalam") || s.contains("malyalam") || s.contains("asianet") || s.contains("surya") || s.contains("mazhavil") || s.contains("kairali") -> "Malayalam"
            s.contains("tamil") || s.contains("sun tv") || s.contains("vijay") || s.contains("kalaignar") -> "Tamil"
            s.contains("telugu") || s.contains("etv") || s.contains("gemini") || s.contains("maa tv") -> "Telugu"
            s.contains("kannada") || s.contains("udaya") -> "Kannada"
            s.contains("bengali") || s.contains("bangla") -> "Bengali"
            s.contains("marathi") -> "Marathi"
            s.contains("punjabi") -> "Punjabi"
            s.contains("gujarati") -> "Gujarati"
            s.contains("odia") || s.contains("oriya") -> "Odia"
            s.contains("assamese") -> "Assamese"
            s.contains("bhojpuri") -> "Bhojpuri"
            s.contains("urdu") -> "Urdu"
            s.contains("nepali") -> "Nepali"
            s.contains("french") -> "French"
            s.contains("hindi") -> "Hindi"
            s.contains("english") -> "English"
            else -> "General"
        }
    }

    private fun loadFromDiskCache(): List<Channel>? {
        return try {
            val file = File(context.filesDir, CACHE_FILE_NAME)
            if (!file.exists()) return null
            val text = file.readText()
            json.decodeFromString<List<Channel>>(text)
        } catch (_: Exception) {
            null
        }
    }

    private fun saveToDiskCache(channels: List<Channel>) {
        try {
            val file = File(context.filesDir, CACHE_FILE_NAME)
            file.writeText(json.encodeToString<List<Channel>>(channels))
        } catch (_: Exception) {}
    }

    private fun extractFilters() {
        val catSet = allChannels.mapNotNull { it.category }.filter { it.isNotBlank() }.toSet()
        val priorityCategories = listOf(
            "All Channels", "Entertainment", "Movies", "Sports", "News", "Kids",
            "Infotainment", "Music", "ZEE5", "SunNxt", "SonyLIV", "Local",
            "Lifestyle", "Educational", "International", "Devotional"
        )
        categories.clear()
        categories.addAll(priorityCategories.filter { it == "All Channels" || catSet.contains(it) || it == "Movies" })
        catSet.filter { !priorityCategories.contains(it) }.sorted().forEach { categories.add(it) }

        val langSet = allChannels.mapNotNull { it.language }.filter { it.isNotBlank() }.toSet()
        val priorityLanguages = listOf(
            "All Languages", "Malayalam", "Tamil", "Hindi", "Telugu",
            "Kannada", "English", "Bengali", "Marathi", "Punjabi",
            "Gujarati", "Odia", "Assamese", "Bhojpuri", "Urdu", "General"
        )
        languages.clear()
        languages.addAll(priorityLanguages.filter { it == "All Languages" || langSet.contains(it) })
        langSet.filter { !priorityLanguages.contains(it) }.sorted().forEach { languages.add(it) }
    }

    fun getFilteredChannels(
        category: String = "All Channels",
        language: String = "All Languages",
        query: String = ""
    ): List<Channel> {
        var list = allChannels

        if (category.equals("Movies", ignoreCase = true)) {
            list = list.filter { it.isMovie || it.category.equals("Movies", ignoreCase = true) }
        } else if (category != "All Channels") {
            list = list.filter { it.category.equals(category, ignoreCase = true) }
        }

        if (language != "All Languages") {
            list = list.filter { (it.language ?: "General").equals(language, ignoreCase = true) }
        }

        if (query.isNotBlank()) {
            val q = query.trim().lowercase(Locale.ROOT)
            list = list.filter {
                it.name.lowercase(Locale.ROOT).contains(q) ||
                (it.category?.lowercase(Locale.ROOT)?.contains(q) == true) ||
                (it.language?.lowercase(Locale.ROOT)?.contains(q) == true)
            }
        }

        return list
    }

    fun getEpgProgram(channel: Channel): EpgProgram {
        // 1. Prefer real XMLTV EPG schedule when available
        epgRepository.getCurrentProgram(channel.tvgId)?.let { return it }

        // 2. Graceful fallback to time-slot placeholder schedule
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val block = hour * 2 + if (minute >= 30) 1 else 0

        val hash = abs(channel.name.hashCode())
        val liveTitles = getCategoryShows(channel.category ?: "Entertainment", channel.language ?: "General")
        val currentIdx = (block + (hash % liveTitles.size)) % liveTitles.size
        val nextIdx = (currentIdx + 1) % liveTitles.size

        val startMin = if (minute >= 30) 30 else 0
        val endCal = (cal.clone() as Calendar).apply {
            set(Calendar.MINUTE, startMin)
            add(Calendar.MINUTE, 30)
        }

        val df = SimpleDateFormat("h:mm a", Locale.getDefault())
        val curCal = (cal.clone() as Calendar).apply { set(Calendar.MINUTE, startMin) }
        val timeSlot = "${df.format(curCal.time)} - ${df.format(endCal.time)}"

        val elapsed = (minute - startMin).toFloat()
        val progress = (elapsed / 30f).coerceIn(0.1f, 0.95f)

        return EpgProgram(
            currentTitle = liveTitles[currentIdx],
            timeSlot = timeSlot,
            progressPercent = progress,
            nextTitle = liveTitles[nextIdx]
        )
    }

    private fun getCategoryShows(category: String, language: String): List<String> {
        val cat = category.lowercase(Locale.ROOT)
        return when {
            cat.contains("bigg boss") -> listOf(
                "Bigg Boss 24/7 Live Stream", "Morning Wake Up Call & Task", "Nomination Room Live",
                "Luxury Budget Challenge", "Confession Room Uncut", "Late Night House Talks"
            )
            cat.contains("sport") || cat.contains("cricket") -> listOf(
                "Live Match Centre", "Pre-Match Studio Analysis", "Championship Highlights",
                "World Tour Spotlight", "Post-Match Wrap & Presser", "Super 10 Iconic Moments"
            )
            cat.contains("news") -> listOf(
                "Prime Time Live News", "Headlines at This Hour", "Special Debate & Focus",
                "Global Market & Stock Watch", "Special Ground Report", "Non-Stop 100 Express"
            )
            cat.contains("music") -> listOf(
                "Top 20 Chartbusters", "Morning Melodies", "Retro Classics 90s",
                "Non-Stop Beat Drop", "Trending Viral Hits", "Artist Spotlight & Duets"
            )
            cat.contains("movie") || cat.contains("cinema") -> listOf(
                "Matinee Blockbuster", "Prime Time Mega Movie", "Late Night Action Thriller",
                "Classic Cinema Hall", "Superhit Afternoon Double", "Golden Era Drama"
            )
            else -> listOf(
                "Special Feature Broadcast", "Popular Series Episode", "Prime Time Drama",
                "Superhit Daily Broadcast", "Mega Special Showcase", "Celebrity Talk & Highlights"
            )
        }
    }
}
