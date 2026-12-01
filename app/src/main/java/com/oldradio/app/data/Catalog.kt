package com.oldradio.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * One episode in a channel's fixed daily schedule.
 * Field names match what scripts/build_catalog.py writes to catalog.json.
 */
data class Episode(
    val index: Int,
    val series: String,
    val title: String,
    val identifier: String,
    val filename: String,
    /** Catalog duration in seconds (may differ slightly from the real stream). */
    val durationSeconds: Double,
    val airDate: String,
    val server: String
) {
    /** Streamed directly from archive.org — nothing is re-hosted. */
    fun streamUrl(): String =
        "https://$server/download/$identifier/$filename"
}

/** A virtual radio station with a deterministic master playlist. */
data class Channel(
    val id: String,
    val name: String,
    val tagline: String,
    /** "#RRGGBB" accent colour from the catalog; 0xFFB300 if missing/invalid. */
    val accentRgb: Long,
    val seed: Int,
    val epochUtcMs: Long,
    val episodes: List<Episode>
) {
    val totalDurationMs: Long =
        episodes.sumOf { (it.durationSeconds * 1000.0).toLong() }

    /**
     * Where this channel is "on air" right now:
     * (now - epoch) mod total playlist length. Same moment on every phone.
     */
    fun playheadAt(nowUtcMs: Long): Playhead {
        if (episodes.isEmpty() || totalDurationMs <= 0L) {
            return Playhead(0, 0L)
        }
        var elapsed = (nowUtcMs - epochUtcMs) % totalDurationMs
        if (elapsed < 0) elapsed += totalDurationMs
        var acc = 0L
        for (i in episodes.indices) {
            val dur = (episodes[i].durationSeconds * 1000.0).toLong()
            if (elapsed < acc + dur) return Playhead(i, elapsed - acc)
            acc += dur
        }
        return Playhead(episodes.size - 1, 0L)
    }
}

/** Index of the episode on air, plus milliseconds already into it. */
data class Playhead(val episodeIndex: Int, val offsetMs: Long)

private const val DEFAULT_EPOCH_UTC = "2026-01-01T00:00:00Z"

private fun parseAccent(text: String?): Long {
    if (text.isNullOrBlank()) return 0xFFB300
    val cleaned = text.removePrefix("#")
    val hex = when (cleaned.length) {
        6 -> "FF$cleaned"
        8 -> cleaned
        else -> return 0xFFB300
    }
    return hex.toLongOrNull(16) ?: 0xFFB300
}

private fun parseIsoUtcMs(text: String?): Long {
    if (text.isNullOrBlank()) return 0L
    // Format written by build_catalog.py: "YYYY-MM-DDTHH:MM:SSZ"
    val iso = if (text.endsWith("Z")) text.dropLast(1) + "+00:00" else text
    return try {
        java.time.Instant.parse(iso).toEpochMilli()
    } catch (_: Exception) {
        try {
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
                .parse(iso)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }
}

object CatalogRepository {

    /**
     * Single place to change if you rename the file or move the repo.
     * NOTE: this only works on a PUBLIC GitHub repository. A private repo
     * returns 404 here, and the app silently keeps using the bundled copy.
     */
    const val CATALOG_URL =
        "https://raw.githubusercontent.com/YOUR_GITHUB_USERNAME/YOUR_REPO/main/catalog.json"

    private const val ASSET_NAME = "catalog.json"
    private const val CACHE_NAME = "catalog_cache.json"
    private const val MAX_CACHE_AGE_MS = 24L * 60L * 60L * 1000L // one day

    /** Blocking read — call from a background thread/coroutine dispatcher. */
    fun load(context: Context): LoadResult {
        // 1) fresh cached copy (downloaded on an earlier launch), if any
        val cacheFile = java.io.File(context.filesDir, CACHE_NAME)
        if (cacheFile.exists() &&
            System.currentTimeMillis() - cacheFile.lastModified() < MAX_CACHE_AGE_MS
        ) {
            parse(readText(cacheFile.reader()))?.let { return it }
        }

        // 2) network refresh from the repository (best effort)
        try {
            val json = fetchHttps(CATALOG_URL)
            parse(json)?.let {
                runCatching { cacheFile.writeText(json) }
                return it
            }
        } catch (_: Exception) {
            // offline, private repo, or placeholder URL left in place — fall through
        }

        // 3) bundled asset fallback — the app must work with only this
        return parse(readAsset(context)) ?: LoadResult(emptyList(), null, false)
    }

    private fun readText(reader: java.io.Reader): String =
        reader.use { it.readText() }

    private fun readAsset(context: Context): String =
        context.assets.open(ASSET_NAME).bufferedReader().use { it.readText() }

    private fun fetchHttps(url: String): String {
        val conn = java.net.URL(url).openConnection() as javax.net.ssl.HttpsURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 15000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty(
            "User-Agent",
            "OldTimeRadioAndroidApp/1.0 (streams directly from archive.org)"
        )
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun parse(jsonText: String?): LoadResult? {
        if (jsonText.isNullOrBlank()) return null
        return try {
            val root = JSONObject(jsonText)
            val topEpochMs = root.optLong("epoch_utc_ms", 0L)
            val fallbackEpochMs =
                if (topEpochMs > 0L) topEpochMs
                else parseIsoUtcMs(root.optString("epoch_utc", DEFAULT_EPOCH_UTC))
            val generated = root.optString("generated_at_utc", "").ifBlank { null }
            val arr = root.optJSONArray("channels") ?: JSONArray()
            val channels = (0 until arr.length()).map { ci ->
                val c = arr.getJSONObject(ci)
                val epArr = c.optJSONArray("episodes") ?: JSONArray()
                val episodes = (0 until epArr.length()).map { ei ->
                    val e = epArr.getJSONObject(ei)
                    Episode(
                        index = ei,
                        series = e.optString("series", "Unknown series"),
                        title = e.optString("title", ""),
                        identifier = e.optString("identifier", ""),
                        filename = e.optString("filename", ""),
                        durationSeconds = e.optDouble("duration", 0.0),
                        airDate = e.optString("air_date", ""),
                        server = e.optString("server", "ia801507.us.archive.org")
                    )
                }
                Channel(
                    id = c.optString("id", "ch$ci"),
                    name = c.optString("name", c.optString("id", "Channel")),
                    tagline = c.optString("tagline", ""),
                    accentRgb = parseAccent(c.optString("accent", "")),
                    seed = c.optInt("seed", ci),
                    epochUtcMs = c.optLong("epoch_utc_ms", fallbackEpochMs),
                    episodes = episodes
                )
            }
            LoadResult(channels, generated, true)
        } catch (_: Exception) {
            null
        }
    }

    data class LoadResult(
        val channels: List<Channel>,
        val generatedAtUtc: String?,
        val usable: Boolean
    )
}
