package com.nemotv.player.data.epg

import android.util.Xml
import com.nemotv.player.data.model.EpgProgram
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

data class EpgEntry(
    val title: String,
    val startMs: Long,
    val stopMs: Long
)

class EpgRepository {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    // tvgId -> sorted list of programmes within our window
    private val scheduleMap = ConcurrentHashMap<String, List<EpgEntry>>()
    @Volatile
    private var lastFetchMs: Long = 0L

    val hasData: Boolean
        get() = scheduleMap.isNotEmpty()

    suspend fun loadEpgFeeds(urls: List<String>, wantedTvgIds: Set<String>) = withContext(Dispatchers.IO) {
        if (urls.isEmpty() || wantedTvgIds.isEmpty()) return@withContext
        val now = System.currentTimeMillis()
        // Avoid hammering EPG servers more than once every 30 minutes
        if (lastFetchMs > 0 && now - lastFetchMs < 30 * 60 * 1000L && scheduleMap.isNotEmpty()) {
            return@withContext
        }

        val normalizedWanted = wantedTvgIds
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() && it != "0" }
            .toSet()
        if (normalizedWanted.isEmpty()) return@withContext

        val windowStart = now - 2 * 60 * 60 * 1000L
        val windowEnd = now + 8 * 60 * 60 * 1000L
        val collected = HashMap<String, MutableList<EpgEntry>>()

        for (rawUrl in urls.distinct()) {
            val url = rawUrl.trim()
            if (!url.startsWith("http")) continue
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "NemoTV-AndroidTV/2.3")
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body ?: return@use
                    val buffered = BufferedInputStream(body.byteStream())
                    buffered.mark(2)
                    val b1 = buffered.read()
                    val b2 = buffered.read()
                    buffered.reset()
                    val isGzip = (b1 == 0x1f && b2 == 0x8b) || url.endsWith(".gz", ignoreCase = true)
                    val stream = if (isGzip) GZIPInputStream(buffered) else buffered

                    stream.use { input ->
                        parseXmltvStream(input, normalizedWanted, windowStart, windowEnd, collected)
                    }
                }
            } catch (_: Exception) {
                // Skip unreachable/malformed feed and continue with remaining feeds
            }
        }

        if (collected.isNotEmpty()) {
            collected.forEach { (id, list) ->
                if (!scheduleMap.containsKey(id) || list.size > (scheduleMap[id]?.size ?: 0)) {
                    scheduleMap[id] = list.sortedBy { it.startMs }
                }
            }
            lastFetchMs = System.currentTimeMillis()
        }
    }

    private fun parseXmltvStream(
        input: java.io.InputStream,
        wantedIds: Set<String>,
        windowStart: Long,
        windowEnd: Long,
        out: MutableMap<String, MutableList<EpgEntry>>
    ) {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, "UTF-8")

        val dateFormat = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
        var inWantedProgramme = false
        var curChannelId = ""
        var curStartMs = 0L
        var curStopMs = 0L
        var curTitle = ""
        var inTitle = false

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "programme" -> {
                            val ch = parser.getAttributeValue(null, "channel")?.trim()?.lowercase(Locale.ROOT) ?: ""
                            if (ch in wantedIds) {
                                val startStr = parser.getAttributeValue(null, "start")
                                val stopStr = parser.getAttributeValue(null, "stop")
                                val start = parseXmltvTime(startStr, dateFormat)
                                val stop = parseXmltvTime(stopStr, dateFormat)
                                if (start > 0 && stop > start && stop >= windowStart && start <= windowEnd) {
                                    inWantedProgramme = true
                                    curChannelId = ch
                                    curStartMs = start
                                    curStopMs = stop
                                    curTitle = ""
                                } else {
                                    inWantedProgramme = false
                                }
                            } else {
                                inWantedProgramme = false
                            }
                        }
                        "title" -> if (inWantedProgramme) inTitle = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inWantedProgramme && inTitle) {
                        curTitle += parser.text
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "title" -> inTitle = false
                        "programme" -> {
                            if (inWantedProgramme && curTitle.isNotBlank()) {
                                val list = out.getOrPut(curChannelId) { mutableListOf() }
                                list.add(
                                    EpgEntry(
                                        title = curTitle.trim(),
                                        startMs = curStartMs,
                                        stopMs = curStopMs
                                    )
                                )
                            }
                            inWantedProgramme = false
                            inTitle = false
                        }
                    }
                }
            }
            eventType = parser.next()
        }
    }

    private fun parseXmltvTime(raw: String?, fmt: SimpleDateFormat): Long {
        if (raw.isNullOrBlank()) return 0L
        return try {
            val cleaned = raw.trim()
            val normalized = if (cleaned.length >= 20 && (cleaned[15] == '+' || cleaned[15] == '-')) {
                cleaned
            } else if (cleaned.length >= 14) {
                cleaned.substring(0, 14) + " +0000"
            } else {
                return 0L
            }
            fmt.parse(normalized)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun getCurrentProgram(tvgId: String?): EpgProgram? {
        if (tvgId.isNullOrBlank()) return null
        val key = tvgId.trim().lowercase(Locale.ROOT)
        val entries = scheduleMap[key] ?: return null
        if (entries.isEmpty()) return null

        val now = System.currentTimeMillis()
        val currentIdx = entries.indexOfFirst { now in it.startMs..it.stopMs }
        if (currentIdx == -1) return null

        val current = entries[currentIdx]
        val next = entries.getOrNull(currentIdx + 1)
        val duration = (current.stopMs - current.startMs).coerceAtLeast(1L)
        val progress = ((now - current.startMs).toFloat() / duration.toFloat()).coerceIn(0.05f, 0.98f)
        val df = SimpleDateFormat("h:mm a", Locale.getDefault())
        val slot = "${df.format(Date(current.startMs))} - ${df.format(Date(current.stopMs))}"

        return EpgProgram(
            currentTitle = current.title,
            timeSlot = slot,
            progressPercent = progress,
            nextTitle = next?.title ?: "Up Next"
        )
    }
}
