package pl.majsterradio

import android.content.Context
import android.util.Xml
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Wyspecjalizowany moduł sieciowy i dyskowy dla:
 * - pobierania oraz parsowania kanałów RSS podcastów (z cache'em RAM + SharedPreferences v3),
 * - odpornego parsowania dat publikacji RSS/Atom (RFC-2822, ISO-8601, polskie/angielskie formaty),
 * - wyszukiwania kanałów RSS w katalogu iTunes,
 * - wyszukiwania polskich stacji radiowych w serwerach RadioBrowser.
 *
 * Wydzielony z MajsterCore.kt w celu odchudzenia RadioCommander.
 */
object MajsterStreamAndRssFetcher {

    // v3 wymusza odświeżenie dawnego cache'u, w którym .take(28) ucinało strefę czasową w pubDate
    private const val PREF_RSS_EPISODES = "k2049_rss_episodes_cache_v3"

    private val episodesMemoryCache = ConcurrentHashMap<String, List<EpisodeItem>>()
    private val episodesFullyLoadedSet = ConcurrentHashMap.newKeySet<String>()

    private val radioBrowserMirrors = listOf(
        "de1.api.radio-browser.info",
        "fi1.api.radio-browser.info",
        "at1.api.radio-browser.info"
    )

    private val rssDatePatterns = listOf(
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "EEE, d MMM yyyy HH:mm:ss Z",
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        "EEE, d MMM yyyy HH:mm:ss zzz",
        "EEE, dd MMM yyyy HH:mm Z",
        "EEE, d MMM yyyy HH:mm Z",
        "EEE, dd MMM yyyy HH:mm zzz",
        "EEE, d MMM yyyy HH:mm zzz",
        "dd MMM yyyy HH:mm:ss Z",
        "d MMM yyyy HH:mm:ss Z",
        "dd MMM yyyy HH:mm Z",
        "EEE, dd MMM yyyy HH:mm:ss",
        "EEE, d MMM yyyy HH:mm:ss",
        "yyyy-MM-dd'T'HH:mm:ss.SSSX",
        "yyyy-MM-dd'T'HH:mm:ssX",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd HH:mm:ss",
        "yyyy-MM-dd",
        "dd.MM.yyyy",
        "dd MMM yyyy",
        "d MMM yyyy"
    )

    fun getCachedEpisodesInstant(podcastName: String): List<EpisodeItem>? =
        episodesMemoryCache[podcastName]?.takeIf { it.isNotEmpty() }

    /**
     * Uniwersalny, odporny parser dat publikacji odcinków z RSS/Atom (Spotify/Anchor, Spreaker,
     * Buzzsprout, Podbean, Libsyn, WordPress). Radzi sobie ze strefami +0200, Z, GMT, CET/CEST
     * oraz z ewentualnie przyciętymi końcówkami czasu.
     */
    fun parseAnyRssDateMs(rawPubDate: String): Long? {
        val cleaned = rawPubDate.trim()
            .replace(Regex("\\s+"), " ")
        if (cleaned.length < 6) return null

        val candidates = ArrayList<String>(3)
        candidates.add(cleaned)

        // Naprawa ewentualnie uciętej strefy czasowej (np. "... 06:00:00 +0" -> "... 06:00:00")
        val strippedBrokenTz = cleaned.replace(Regex("\\s+[+-]\\d{0,3}$"), "").trim()
        if (strippedBrokenTz != cleaned) {
            candidates.add(strippedBrokenTz)
        }

        // Usunięcie niestandardowego dnia tygodnia z przodu, jeśli przeszkadza
        val afterComma = cleaned.substringAfter(", ", "")
        if (afterComma.isNotBlank()) {
            candidates.add(afterComma.replace(Regex("\\s+[+-]\\d{0,3}$"), "").trim())
        }

        for (cand in candidates) {
            for (pattern in rssDatePatterns) {
                try {
                    val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                        isLenient = true
                        timeZone = TimeZone.getDefault()
                    }
                    val parsed = sdf.parse(cand)
                    if (parsed != null && parsed.time > 946_684_800_000L) { // po roku 2000
                        return parsed.time
                    }
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    /**
     * Pobiera listę odcinków podcastu z pamięci RAM, pamięci dyskowej lub bezpośrednio z kanału RSS
     * (z bezpiecznym fallbackiem do pobranych plików Offline, gdy nie ma zasięgu).
     */
    fun fetchPodcastEpisodesList(
        context: Context?,
        httpClient: OkHttpClient,
        preset: PodcastPreset,
        maxCount: Int = 45
    ): List<EpisodeItem> {
        OnlineCatalogRepository.registerPodcast(preset)
        val isFullyLoaded = episodesFullyLoadedSet.contains(preset.name)
        val cached = episodesMemoryCache[preset.name]

        if (cached != null && cached.isNotEmpty() && (isFullyLoaded || cached.size >= maxCount)) {
            if (context != null && RadioCommander.hasActiveInternet(context)) {
                OnlineArtworkCache.prefetchUrlsInBackground(
                    context,
                    cached.take(28).map { it.artworkUrl.ifBlank { preset.artworkUrl } }
                )
            }
            return cached.take(maxCount)
        }

        if (context != null && maxCount <= 260) {
            val (diskEps, diskFull) = loadEpisodesFromDiskCache(
                context,
                preset.name,
                ttlMs = 3L * 60L * 60L * 1000L
            )
            if (diskEps.isNotEmpty() && (diskFull || diskEps.size >= maxCount)) {
                episodesMemoryCache[preset.name] = diskEps
                if (diskFull) episodesFullyLoadedSet.add(preset.name)
                if (RadioCommander.hasActiveInternet(context)) {
                    OnlineArtworkCache.prefetchUrlsInBackground(
                        context,
                        diskEps.take(28).map { it.artworkUrl.ifBlank { preset.artworkUrl } }
                    )
                }
                return diskEps.take(maxCount)
            }
        }

        if (context == null || RadioCommander.hasActiveInternet(context)) {
            val feeds = LinkedHashSet<String>()
            if (preset.itunesId.isNotBlank()) {
                OnlineCatalogRepository.lookupFeedUrlByItunesId(preset.itunesId)?.let { feeds.add(it) }
            }
            preset.rssUrls.filter { it.startsWith("http") }.forEach { feeds.add(it) }
            findFeedViaItunes(httpClient, preset.itunesQuery.ifBlank { preset.name })?.let { feeds.add(it) }

            val targetLimit = maxCount.coerceAtLeast(80)
            for (feed in feeds) {
                val (parsed, reachedEnd) = parseAllEpisodesFromRssWithFlag(httpClient, feed, maxCount = targetLimit)
                if (parsed.isNotEmpty()) {
                    val existing = episodesMemoryCache[preset.name]
                    if (existing == null || parsed.size >= existing.size) {
                        episodesMemoryCache[preset.name] = parsed
                    }
                    if (reachedEnd) episodesFullyLoadedSet.add(preset.name)
                    if (context != null) {
                        saveEpisodesToDiskCache(context, preset.name, parsed, reachedEnd)
                        OnlineArtworkCache.prefetchUrlsInBackground(
                            context,
                            parsed.take(30).map { it.artworkUrl.ifBlank { preset.artworkUrl } }
                        )
                    }
                    return parsed.take(maxCount)
                }
            }
        }

        if (context != null) {
            val (staleDisk, _) = loadEpisodesFromDiskCache(
                context,
                preset.name,
                ttlMs = 30L * 24L * 60L * 60L * 1000L
            )
            if (staleDisk.isNotEmpty()) return staleDisk.take(maxCount)

            val offlineFallback = MajsterOfflineStore.getEntriesForPodcast(context, preset.name)
                .map { it.toEpisodeItem() }
            if (offlineFallback.isNotEmpty()) return offlineFallback.take(maxCount)
        }

        return emptyList()
    }

    /**
     * Wyszukuje stacje radiowe w katalogu RadioBrowser (domyślnie polskie stacje wg popularności).
     */
    fun searchRadioBrowserStations(
        httpClient: OkHttpClient,
        query: String,
        limit: Int = 14,
        countryCode: String = "PL"
    ): List<OnlineRadioHit> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        val countryParam = if (countryCode.isNotBlank()) "&countrycode=$countryCode" else ""
        for (host in radioBrowserMirrors) {
            try {
                val url = "https://$host/json/stations/search?name=$enc$countryParam&hidebroken=true&order=clickcount&reverse=true&limit=${limit * 2}"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "MajsterRadio/3.0")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val parsed = OnlineCatalogRepository.parseRadioBrowserArray(resp.body?.string().orEmpty())
                        if (parsed.isNotEmpty()) return parsed.take(limit)
                    }
                }
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    private fun findFeedViaItunes(httpClient: OkHttpClient, query: String): String? {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&media=podcast&country=PL&limit=6"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "MajsterRadio/3.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val results = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
                for (i in 0 until results.length()) {
                    val feed = results.getJSONObject(i).optString("feedUrl").trim()
                    if (feed.startsWith("http")) return feed
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseAllEpisodesFromRssWithFlag(
        httpClient: OkHttpClient,
        rssUrl: String,
        maxCount: Int = 80
    ): Pair<List<EpisodeItem>, Boolean> {
        val list = mutableListOf<EpisodeItem>()
        try {
            val req = Request.Builder()
                .url(rssUrl)
                .header("User-Agent", "Mozilla/5.0 MajsterRadio/3.0")
                .header("Accept", "application/rss+xml, application/xml, text/xml, */*")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList<EpisodeItem>() to false
                val bodyStream = resp.body?.byteStream() ?: return emptyList<EpisodeItem>() to false
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(bodyStream, null)

                var inItem = false
                var epTitle = ""
                var epAudio = ""
                var epDate = ""
                var epDur = ""
                var epDesc = ""
                var epArt = ""
                var channelArt = ""
                var event = parser.eventType

                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            val tag = parser.name.lowercase(Locale.ROOT)
                            if (tag == "item" || tag == "entry") {
                                inItem = true
                                epTitle = ""
                                epAudio = ""
                                epDate = ""
                                epDur = ""
                                epDesc = ""
                                epArt = ""
                            } else if (!inItem && tag == "itunes:image" && channelArt.isBlank()) {
                                channelArt = parser.getAttributeValue(null, "href")?.trim().orEmpty()
                            } else if (inItem) {
                                when (tag) {
                                    "title" -> if (epTitle.isBlank()) {
                                        epTitle = runCatching { parser.nextText().trim() }.getOrDefault("")
                                    }
                                    "pubdate", "published", "updated", "dc:date" -> if (epDate.isBlank()) {
                                        // Zachowujemy pełną datę ze strefą czasową (np. 31 znaków RFC-2822)
                                        epDate = runCatching { parser.nextText().trim().take(64) }.getOrDefault("")
                                    }
                                    "itunes:duration", "duration" -> if (epDur.isBlank()) {
                                        epDur = runCatching { parser.nextText().trim() }.getOrDefault("")
                                    }
                                    "description", "itunes:summary", "content:encoded", "summary" -> {
                                        val txt = cleanHtmlDesc(runCatching { parser.nextText() }.getOrDefault(""))
                                        if (txt.length > epDesc.length) epDesc = txt.take(3500)
                                    }
                                    "enclosure" -> if (epAudio.isBlank()) {
                                        val u = parser.getAttributeValue(null, "url")?.trim().orEmpty()
                                        if (u.startsWith("http")) epAudio = u
                                    }
                                    "itunes:image", "media:thumbnail" -> if (epArt.isBlank()) {
                                        epArt = (parser.getAttributeValue(null, "href")
                                            ?: parser.getAttributeValue(null, "url"))?.trim().orEmpty()
                                    }
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            val tag = parser.name.lowercase(Locale.ROOT)
                            if (inItem && (tag == "item" || tag == "entry")) {
                                if (epAudio.isNotBlank()) {
                                    list.add(
                                        EpisodeItem(
                                            title = cleanHtmlDesc(epTitle).ifBlank { "Odcinek #${list.size + 1}" },
                                            audioUrl = epAudio,
                                            pubDate = epDate,
                                            durationLabel = formatDurationLabel(epDur),
                                            description = epDesc,
                                            durationMs = parseDurationMs(epDur),
                                            artworkUrl = epArt.ifBlank { channelArt }.replace("http://", "https://")
                                        )
                                    )
                                    if (list.size >= maxCount) return list to false
                                }
                                inItem = false
                            }
                        }
                    }
                    event = parser.next()
                }
                return list to true
            }
        } catch (_: Exception) {
        }
        return list to false
    }

    private fun saveEpisodesToDiskCache(
        ctx: Context,
        podcastName: String,
        list: List<EpisodeItem>,
        reachedEnd: Boolean
    ) {
        runCatching {
            val arr = JSONArray()
            list.take(260).forEachIndexed { idx, ep ->
                val descLimit = if (idx < 60) 1200 else 320
                arr.put(
                    JSONObject().apply {
                        put("t", ep.title)
                        put("u", ep.audioUrl)
                        put("p", ep.pubDate)
                        put("dl", ep.durationLabel)
                        put("desc", ep.description.take(descLimit))
                        put("dm", ep.durationMs)
                        put("art", ep.artworkUrl)
                    }
                )
            }
            val key = normalizePl(podcastName)
            ctx.getSharedPreferences(PREF_RSS_EPISODES, Context.MODE_PRIVATE)
                .edit()
                .putString("eps_$key", arr.toString())
                .putBoolean("full_$key", reachedEnd)
                .putLong("ts_$key", System.currentTimeMillis())
                .apply()
        }
    }

    private fun loadEpisodesFromDiskCache(
        ctx: Context,
        podcastName: String,
        ttlMs: Long
    ): Pair<List<EpisodeItem>, Boolean> {
        return try {
            val key = normalizePl(podcastName)
            val prefs = ctx.getSharedPreferences(PREF_RSS_EPISODES, Context.MODE_PRIVATE)
            val ts = prefs.getLong("ts_$key", 0L)
            if (System.currentTimeMillis() - ts > ttlMs) return emptyList<EpisodeItem>() to false
            val raw = prefs.getString("eps_$key", null) ?: return emptyList<EpisodeItem>() to false
            val full = prefs.getBoolean("full_$key", false)
            val arr = JSONArray(raw)
            val out = mutableListOf<EpisodeItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val u = o.optString("u")
                if (u.startsWith("http")) {
                    out.add(
                        EpisodeItem(
                            title = o.optString("t", "Odcinek #${i + 1}"),
                            audioUrl = u,
                            pubDate = o.optString("p"),
                            durationLabel = o.optString("dl"),
                            description = o.optString("desc"),
                            durationMs = o.optLong("dm", 0L),
                            artworkUrl = o.optString("art")
                        )
                    )
                }
            }
            out to full
        } catch (_: Throwable) {
            emptyList<EpisodeItem>() to false
        }
    }

    private fun parseDurationMs(raw: String): Long {
        if (raw.isBlank()) return 0L
        raw.toLongOrNull()?.let { return it * 1000L }
        val parts = raw.split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            3 -> ((parts[0] * 3600L) + (parts[1] * 60L) + parts[2]) * 1000L
            2 -> ((parts[0] * 60L) + parts[1]) * 1000L
            else -> 0L
        }
    }

    private fun formatDurationLabel(raw: String): String {
        val ms = parseDurationMs(raw)
        return if (ms > 0L) "${(ms / 60000L).coerceAtLeast(1L)} min" else raw.take(12)
    }
}
