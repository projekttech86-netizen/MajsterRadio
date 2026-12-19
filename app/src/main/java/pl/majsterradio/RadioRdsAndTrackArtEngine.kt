package pl.majsterradio

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject
import java.io.InputStream
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Rozpoznany i oczyszczony utwór z RDS / ICY StreamTitle wraz z okładką singla lub albumu.
 */
data class RdsTrackInfo(
    val artist: String,
    val title: String,
    val displayLine: String,
    val artworkUrl: String = "",
    val detectedAtMs: Long = System.currentTimeMillis()
)

/**
 * Wynik skanowania polskich stacji radiowych pod kątem aktualnie granego utworu/artysty (dla Joi 3.0).
 */
data class LiveStationTrackMatch(
    val stationName: String,
    val stationSubtitle: String,
    val streamUrl: String,
    val stationArtworkUrl: String,
    val track: RdsTrackInfo
)

/**
 * Silnik RDS / ICY Metadata na żywo + pobieranie okładek granych utworów (iTunes Search API)
 * + równoległy skaner polskich stacji dla zapytań typu „gdzie teraz gra Queen?”.
 */
object RadioRdsAndTrackArtEngine {

    private const val ITUNES_SONG_LOOKUP_TTL_MS = 6L * 60L * 60L * 1000L
    private const val STATION_SCAN_CACHE_TTL_MS = 50_000L
    private const val ICY_POLL_INTERVAL_MS = 22_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class CachedArtEntry(val url: String, val savedAtMs: Long)
    private data class CachedStationRds(val track: RdsTrackInfo?, val checkedAtMs: Long)

    private val trackArtworkMemCache = ConcurrentHashMap<String, CachedArtEntry>()
    private val stationScanCache = ConcurrentHashMap<String, CachedStationRds>()

    @Volatile var currentTrack: RdsTrackInfo? = null
        private set

    val trackHistory = CopyOnWriteArrayList<RdsTrackInfo>()

    private var activeStationName: String = ""
    private var activeStreamUrl: String = ""
    private var icyPollingJob: Job? = null
    private var artworkFetchJob: Job? = null

    var onRdsTrackUpdated: ((RdsTrackInfo?) -> Unit)? = null

    private val garbagePhrases = listOf(
        "reklama", "blok reklamowy", "ogloszenie", "sponsor", "autopromocja",
        "wiadomosci", "fakty", "serwis informacyjny", "informacje", "prognoza pogody",
        "najlepsza muzyka", "gramy dla ciebie", "sluchasz", "posluchaj", "zapraszamy",
        "stream online", "unknown", "brak danych", "audycja", "jingle", "dzingiel",
        "www.", "http://", "https://", ".pl", ".com", ".fm"
    )

    /**
     * Wywoływane przy zmianie stacji radiowej lub przejściu na podcast — czyści poprzedni RDS
     * i uruchamia lekki poller nagłówków ICY jako wsparcie dla ExoPlayera.
     */
    fun onStationChanged(
        context: Context?,
        stationName: String,
        streamUrl: String,
        isPlayingRadio: Boolean
    ) {
        icyPollingJob?.cancel()
        artworkFetchJob?.cancel()
        activeStationName = stationName.trim()
        activeStreamUrl = streamUrl.trim()
        currentTrack = null
        trackHistory.clear()
        notifyUpdated(null)

        if (!isPlayingRadio || context == null || !activeStreamUrl.startsWith("http")) return
        val appCtx = context.applicationContext

        icyPollingJob = scope.launch {
            delay(1_800L)
            while (isActive && activeStreamUrl.startsWith("http")) {
                if (RadioCommander.isPlaying && !RadioCommander.isPodcastMode) {
                    val rawIcy = withTimeoutOrNull(4_200L) {
                        probeIcyStreamTitleOnce(activeStreamUrl)
                    }
                    if (!rawIcy.isNullOrBlank()) {
                        processIncomingRawMetadata(appCtx, rawTitle = rawIcy, rawArtist = "", stationName = activeStationName)
                    }
                }
                delay(ICY_POLL_INTERVAL_MS)
            }
        }
    }

    fun clearAll() {
        icyPollingJob?.cancel()
        artworkFetchJob?.cancel()
        activeStationName = ""
        activeStreamUrl = ""
        if (currentTrack != null) {
            currentTrack = null
            notifyUpdated(null)
        }
        trackHistory.clear()
    }

    /**
     * Przetwarza metadane dostarczone bezpośrednio przez ExoPlayer (onMediaMetadataChanged).
     */
    fun onExoMediaMetadata(context: Context?, metadata: MediaMetadata, stationName: String) {
        val rawTitle = metadata.title?.toString()?.trim().orEmpty()
        val rawArtist = metadata.artist?.toString()?.trim()
            ?.takeUnless { it.equals(stationName, ignoreCase = true) }
            .orEmpty()
        processIncomingRawMetadata(context, rawTitle, rawArtist, stationName)
    }

    /**
     * Czyści surowy napis RDS, odrzuca reklamy/dżingle i pobiera w tle okładkę utworu/albumu.
     */
    fun processIncomingRawMetadata(
        context: Context?,
        rawTitle: String,
        rawArtist: String = "",
        stationName: String = activeStationName
    ) {
        val combined = when {
            rawTitle.isBlank() -> return
            rawArtist.isNotBlank() && !rawTitle.contains(" - ") && !rawTitle.contains(" – ") ->
                "$rawArtist - $rawTitle"
            else -> rawTitle
        }

        val parsed = parseAndCleanRdsTrack(combined, stationName)
        if (parsed == null) {
            // Podczas bloku reklamowego lub dżingla wracamy automatycznie do logo stacji
            if (currentTrack != null && looksLikeAdOrStationBanner(combined, stationName)) {
                artworkFetchJob?.cancel()
                currentTrack = null
                notifyUpdated(null)
            }
            return
        }

        val existing = currentTrack
        if (existing != null && normalizePl(existing.displayLine) == normalizePl(parsed.displayLine)) {
            return
        }

        currentTrack = parsed
        pushToHistory(parsed)
        notifyUpdated(parsed)

        val appCtx = context?.applicationContext ?: return
        artworkFetchJob?.cancel()
        artworkFetchJob = scope.launch {
            val artUrl = fetchTrackArtworkUrl(parsed.artist, parsed.title)
            if (artUrl.isNotBlank()) {
                OnlineArtworkCache.fetchAndCacheBytes(appCtx, artUrl, 360)
                val latest = currentTrack
                if (latest != null && normalizePl(latest.displayLine) == normalizePl(parsed.displayLine)) {
                    val enriched = latest.copy(artworkUrl = artUrl)
                    currentTrack = enriched
                    updateHistoryHeadArtwork(enriched)
                    notifyUpdated(enriched)
                }
            }
        }
    }

    /**
     * Parsuje surowy tekst ICY/RDS do postaci (Artysta, Tytuł). Zwraca null dla śmieci, reklam i samych nazw stacji.
     */
    fun parseAndCleanRdsTrack(rawInput: String, stationName: String = ""): RdsTrackInfo? {
        var cleaned = rawInput
            .replace(Regex("\\s+"), " ")
            .replace(Regex("^Playing:\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^Teraz gra:\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^Na antenie:\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\[[^\\]]{1,24}]"), "")
            .trim(' ', '-', '–', '—', '|', '•', '*')

        if (cleaned.length < 4 || cleaned.length > 140) return null
        if (looksLikeAdOrStationBanner(cleaned, stationName)) return null

        val separators = listOf(" - ", " – ", " — ", " / ", " | ")
        var artistPart = ""
        var titlePart = cleaned

        for (sep in separators) {
            val idx = cleaned.indexOf(sep)
            if (idx in 2..(cleaned.length - sep.length - 2)) {
                artistPart = cleaned.substring(0, idx).trim()
                titlePart = cleaned.substring(idx + sep.length).trim()
                break
            }
        }

        // Odrzucamy wpisy, gdzie jedną z połówek jest sama nazwa rozgłośni, a drugą np. hasło promocyjne
        val stNorm = normalizePl(stationName)
        if (stNorm.length >= 3) {
            if (normalizePl(artistPart) == stNorm) {
                artistPart = ""
            }
            if (normalizePl(titlePart) == stNorm) return null
        }

        // Usuwamy ewentualny czas trwania na końcu typu "(03:42)"
        titlePart = titlePart.replace(Regex("\\(\\d{1,2}:\\d{2}\\)$"), "").trim()
        if (titlePart.length < 2) return null

        val normArtist = normalizeScreamingCaps(artistPart)
        val normTitle = normalizeScreamingCaps(titlePart)

        // Bez wykonawcy akceptujemy tylko sensownie wyglądające tytuły audycji/utworów, nie numery telefonów/godziny
        if (normArtist.isBlank() && normTitle.count { it.isLetter() } < 4) return null

        val display = if (normArtist.isNotBlank()) "$normArtist — $normTitle" else normTitle
        return RdsTrackInfo(
            artist = normArtist,
            title = normTitle,
            displayLine = display
        )
    }

    /**
     * Pobiera okładkę utworu / singla / albumu z darmowego iTunes Search API (600x600 px).
     */
    fun fetchTrackArtworkUrl(artist: String, title: String): String {
        val cleanQuery = buildString {
            if (artist.isNotBlank()) {
                // Bierzemy głównego wykonawcę bez dopisków feat./ft. dla większej trafności okładki
                append(artist.replace(Regex("(?i)\\b(feat\\.?|ft\\.?|featuring)\\b.*"), "").trim())
                append(" ")
            }
            append(title.replace(Regex("(?i)\\((radio edit|official.*|remix|live.*)\\)"), "").trim())
        }.trim()

        if (cleanQuery.length < 3) return ""
        val cacheKey = normalizePl(cleanQuery)
        val now = System.currentTimeMillis()

        trackArtworkMemCache[cacheKey]?.let { cached ->
            if (now - cached.savedAtMs < ITUNES_SONG_LOOKUP_TTL_MS) {
                return cached.url
            }
        }

        val foundUrl = queryItunesSongArtwork(cleanQuery, country = "PL")
            .ifBlank { queryItunesSongArtwork(cleanQuery, country = "US") }

        trackArtworkMemCache[cacheKey] = CachedArtEntry(foundUrl, now)
        return foundUrl
    }

    /**
     * Równolegle skanuje najpopularniejsze polskie stacje radiowe pod kątem szukanego wykonawcy lub utworu.
     * Wykorzystywane przez Joi 3.0 przy pytaniach „znajdź radio gdzie gra teraz Queen / Dawid Podsiadło”.
     */
    suspend fun findStationsPlayingQuery(
        context: Context,
        artistOrSongQuery: String,
        maxStationsToScan: Int = 22
    ): List<LiveStationTrackMatch> = coroutineScope {
        val normQuery = normalizePl(artistOrSongQuery)
        if (normQuery.length < 2) return@coroutineScope emptyList()

        data class StationTarget(
            val name: String,
            val subtitle: String,
            val streamUrl: String,
            val artUrl: String
        )

        val candidates = ArrayList<StationTarget>(maxStationsToScan)
        val seenNames = HashSet<String>()

        Catalog.radios.forEach { preset ->
            val url = preset.resolvedVariants().firstOrNull()?.url ?: preset.streamUrl
            if (url.startsWith("http") && seenNames.add(normalizePl(preset.name))) {
                candidates.add(StationTarget(preset.name, preset.subtitle, url, preset.artworkUrl))
            }
        }
        if (candidates.size < maxStationsToScan) {
            OnlineCatalogRepository.getAllKnownRadiosMerged(context).forEach { hit ->
                if (candidates.size < maxStationsToScan &&
                    hit.streamUrl.startsWith("http") &&
                    seenNames.add(normalizePl(hit.name))
                ) {
                    candidates.add(StationTarget(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl))
                }
            }
        }

        val now = System.currentTimeMillis()
        val jobs = candidates.take(maxStationsToScan).map { st ->
            async(Dispatchers.IO) {
                val cached = stationScanCache[st.streamUrl]
                val track: RdsTrackInfo? = if (cached != null && (now - cached.checkedAtMs) < STATION_SCAN_CACHE_TTL_MS) {
                    cached.track
                } else {
                    val raw = withTimeoutOrNull(2_700L) { probeIcyStreamTitleOnce(st.streamUrl) }
                    val parsed = if (!raw.isNullOrBlank()) parseAndCleanRdsTrack(raw, st.name) else null
                    stationScanCache[st.streamUrl] = CachedStationRds(parsed, System.currentTimeMillis())
                    parsed
                }

                if (track != null && normalizePl(track.displayLine).contains(normQuery)) {
                    LiveStationTrackMatch(
                        stationName = st.name,
                        stationSubtitle = st.subtitle,
                        streamUrl = st.streamUrl,
                        stationArtworkUrl = st.artUrl,
                        track = track
                    )
                } else null
            }
        }

        jobs.awaitAll().filterNotNull()
    }

    /**
     * Lekki odczyt pojedynczego bloku ICY StreamTitle prosto ze strumienia Shoutcast/Icecast.
     * Pobiera wyłącznie pierwsze `icy-metaint` bajtów (zwykle 8–16 KB) i natychmiast zamyka gniazdo.
     */
    fun probeIcyStreamTitleOnce(streamUrl: String): String? {
        return try {
            val req = Request.Builder()
                .url(streamUrl)
                .header("Icy-MetaData", "1")
                .header("User-Agent", "Mozilla/5.0 MajsterRadio/3.0")
                .build()

            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val metaInt = resp.header("icy-metaint")?.trim()?.toIntOrNull() ?: return null
                if (metaInt !in 512..65536) return null

                val bodyStream = resp.body?.byteStream() ?: return null
                if (!skipExactly(bodyStream, metaInt)) return null

                val lengthByte = bodyStream.read()
                if (lengthByte <= 0) return null
                val metaLength = lengthByte * 16
                if (metaLength > 4096) return null

                val metaBytes = ByteArray(metaLength)
                var readTotal = 0
                while (readTotal < metaLength) {
                    val n = bodyStream.read(metaBytes, readTotal, metaLength - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                if (readTotal <= 0) return null

                val rawMeta = decodeIcyBytesSmart(metaBytes, readTotal)
                val match = Regex("StreamTitle='([^']*)'", RegexOption.IGNORE_CASE).find(rawMeta)
                match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun skipExactly(stream: InputStream, bytesToSkip: Int): Boolean {
        val scratch = ByteArray(2048)
        var remaining = bytesToSkip
        while (remaining > 0) {
            val toRead = minOf(scratch.size, remaining)
            val r = stream.read(scratch, 0, toRead)
            if (r <= 0) return false
            remaining -= r
        }
        return true
    }

    private fun decodeIcyBytesSmart(bytes: ByteArray, length: Int): String {
        val utf8 = String(bytes, 0, length, Charsets.UTF_8).trimEnd('\u0000')
        return if (utf8.contains('\uFFFD')) {
            runCatching {
                String(bytes, 0, length, Charset.forName("windows-1250")).trimEnd('\u0000')
            }.getOrDefault(utf8)
        } else {
            utf8
        }
    }

    private fun queryItunesSongArtwork(query: String, country: String): String {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&entity=song&country=$country&limit=3"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "MajsterRadio/3.0")
                .build()

            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return ""
                val results = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return ""
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val rawArt = item.optString("artworkUrl100").trim()
                    if (rawArt.startsWith("http")) {
                        return rawArt
                            .replace("100x100bb", "600x600bb")
                            .replace("http://", "https://")
                    }
                }
                ""
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun looksLikeAdOrStationBanner(raw: String, stationName: String): Boolean {
        val norm = normalizePl(raw)
        if (norm.isBlank()) return true
        val stNorm = normalizePl(stationName)
        if (stNorm.isNotBlank() && norm == stNorm) return true
        if (garbagePhrases.any { norm.contains(it) }) return true
        if (Regex("^\\d{1,3}[.,]\\d\\s*(fm|mhz)?$").matches(norm)) return true
        return false
    }

    private fun normalizeScreamingCaps(text: String): String {
        val trimmed = text.trim()
        if (trimmed.length < 4) return trimmed
        val letters = trimmed.filter { it.isLetter() }
        if (letters.length < 4) return trimmed
        val upperRatio = letters.count { it.isUpperCase() }.toFloat() / letters.length.toFloat()
        if (upperRatio < 0.85f) return trimmed

        return trimmed.lowercase(Locale("pl", "PL"))
            .split(" ")
            .joinToString(" ") { word ->
                if (word.length <= 2 && word in listOf("w", "i", "z", "na", "do", "od", "po")) {
                    word
                } else {
                    word.replaceFirstChar { ch ->
                        if (ch.isLowerCase()) ch.titlecase(Locale("pl", "PL")) else ch.toString()
                    }
                }
            }
    }

    private fun pushToHistory(track: RdsTrackInfo) {
        val normNew = normalizePl(track.displayLine)
        trackHistory.removeAll { normalizePl(it.displayLine) == normNew }
        trackHistory.add(0, track)
        while (trackHistory.size > 12) {
            trackHistory.removeAt(trackHistory.lastIndex)
        }
    }

    private fun updateHistoryHeadArtwork(updated: RdsTrackInfo) {
        if (trackHistory.isNotEmpty() &&
            normalizePl(trackHistory[0].displayLine) == normalizePl(updated.displayLine)
        ) {
            trackHistory[0] = updated
        }
    }

    private fun notifyUpdated(track: RdsTrackInfo?) {
        mainHandler.post {
            onRdsTrackUpdated?.invoke(track)
        }
    }
}
