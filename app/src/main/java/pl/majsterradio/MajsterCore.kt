package pl.majsterradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// ============================================================================
// FUNKCJE POMOCNICZE TEKSTU I CZASU
// ============================================================================

private fun normalizePl(input: String?): String {
    if (input.isNullOrBlank()) return ""
    val lower = input.lowercase(Locale.ROOT).trim()
    val sb = StringBuilder(lower.length)
    for (ch in lower) {
        val mapped = when (ch) {
            'ą' -> 'a'
            'ć' -> 'c'
            'ę' -> 'e'
            'ł' -> 'l'
            'ń' -> 'n'
            'ó' -> 'o'
            'ś' -> 's'
            'ź', 'ż' -> 'z'
            else -> ch
        }
        if (mapped.isLetterOrDigit() || mapped == ' ') sb.append(mapped) else sb.append(' ')
    }
    return sb.toString().replace(Regex("\\s+"), " ").trim()
}

fun normPlInternal(input: String?): String = normalizePl(input)

fun formatDurationPolish(totalSec: Long): String {
    if (totalSec <= 0L) return ""
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return when {
        h > 0L && m > 0L -> "$h godz. $m min"
        h > 0L -> "$h godz."
        m > 0L -> "$m min"
        else -> "$s s"
    }
}

private fun stripHtmlAndClean(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    val out = StringBuilder(raw.length)
    var inTag = false
    val tagBuf = StringBuilder()
    for (ch in raw) {
        if (ch == '<') {
            inTag = true
            tagBuf.setLength(0)
        } else if (ch == '>' && inTag) {
            inTag = false
            val t = tagBuf.toString().lowercase(Locale.ROOT).trim()
            if (t.startsWith("br") || t.startsWith("/p") || t.startsWith("/div")) out.append("\n")
            else if (t.startsWith("li")) out.append("\n• ")
            else out.append(' ')
        } else if (inTag) {
            tagBuf.append(ch)
        } else {
            out.append(ch)
        }
    }
    return out.toString()
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#8211;", "–")
        .replace("&#8212;", "—")
        .replace("&#8230;", "…")
        .replace(Regex(" +"), " ")
        .replace(Regex("\\n\\s*\\n+"), "\n\n")
        .trim()
}

private fun makeShortSummary(fullText: String, maxChars: Int = 185): String {
    if (fullText.isBlank()) return ""
    val oneLine = fullText.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
    if (oneLine.length <= maxChars) return oneLine
    val cut = oneLine.substring(0, maxChars)
    val lastSpace = cut.lastIndexOf(' ')
    return (if (lastSpace > 80) cut.substring(0, lastSpace) else cut).trimEnd('.', ',', ';', '-', '–') + "…"
}

private fun parseDurationToSeconds(raw: String?): Long {
    if (raw.isNullOrBlank()) return 0L
    val trimmed = raw.trim()
    trimmed.toLongOrNull()?.let { return max(0L, it) }
    val parts = trimmed.split(':')
    if (parts.size == 3) {
        val h = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val m = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        val s = parts.getOrNull(2)?.substringBefore('.')?.toLongOrNull() ?: 0L
        return h * 3600L + m * 60L + s
    }
    if (parts.size == 2) {
        val m = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val s = parts.getOrNull(1)?.substringBefore('.')?.toLongOrNull() ?: 0L
        return m * 60L + s
    }
    return 0L
}

private val rfcDateFormats = listOf(
    "EEE, dd MMM yyyy HH:mm:ss Z",
    "EEE, d MMM yyyy HH:mm:ss Z",
    "EEE, dd MMM yyyy HH:mm Z",
    "yyyy-MM-dd'T'HH:mm:ss",
    "yyyy-MM-dd"
)

private fun parseRssDateEpoch(raw: String?): Long {
    if (raw.isNullOrBlank()) return 0L
    val cleaned = raw.trim()
    for (pattern in rfcDateFormats) {
        try {
            val sdf = SimpleDateFormat(pattern, Locale.US)
            val d = sdf.parse(cleaned)
            if (d != null) return d.time
        } catch (_: Throwable) {
        }
    }
    return 0L
}

private fun formatShortPolishDate(epochMs: Long, rawFallback: String): String {
    if (epochMs <= 0L) return rawFallback.take(16).trim()
    val now = System.currentTimeMillis()
    val diffDays = (now - epochMs) / 86_400_000L
    val plLocale = Locale("pl", "PL")
    return try {
        if (diffDays in 0..5) {
            SimpleDateFormat("EEE.", plLocale).format(Date(epochMs))
        } else {
            SimpleDateFormat("d MMM yyyy", plLocale).format(Date(epochMs))
        }
    } catch (_: Throwable) {
        rawFallback.take(12)
    }
}

// ============================================================================
// MODELE DANYCH (PEŁNA ZGODNOŚĆ Z JOIASSISTANT.KT ORAZ MAJSTERAPP.KT)
// ============================================================================

data class RadioPreset(
    val name: String,
    val code: String,
    val badgeStyle: String = "BOX",
    val badgeBgHex: String = "#18222D",
    val badgeFgHex: String = "#FFFFFF",
    val subtitle: String = "POLSKA • LIVE",
    val subtitleHex: String = "#FF9E2C",
    val searchQuery: String = name,
    val directUrls: List<String> = emptyList(),
    val keywords: List<String> = emptyList()
)

data class PodcastPreset(
    val name: String,
    val topLine: String = "PODCAST",
    val botLine: String = "PL",
    val badgeBgStart: String = "#14202E",
    val badgeBgEnd: String = "#0B1118",
    val accentHex: String = "#38BDF8",
    val subtitle: String = "KANAŁ RSS",
    val rssUrls: List<String> = emptyList(),
    val itunesQuery: String = name,
    val keywords: List<String> = emptyList()
)

data class EpisodeItem(
    val title: String,
    val audioUrl: String,
    val pubDate: String = "",
    val pubEpochMs: Long = 0L,
    val podcastName: String = "",
    val description: String = "",
    val shortDescription: String = "",
    val durationSec: Long = 0L,
    val durationLabel: String = "",
    val imageUrl: String = ""
)

data class SavedProgress(
    val podcastName: String,
    val episodeTitle: String,
    val audioUrl: String,
    val positionMs: Long,
    val durationMs: Long = 0L,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val pubDate: String = "",
    val description: String = "",
    val imageUrl: String = ""
)

data class OnlineRadioStation(
    val id: String,
    val name: String,
    val streamUrl: String,
    val faviconUrl: String = "",
    val subtitle: String = "Polska • Live",
    val genreLabel: String = "Radio",
    val bitrateKbps: Int = 128
)

data class OnlinePodcastShow(
    val id: String,
    val name: String,
    val artist: String = "",
    val feedUrl: String = "",
    val artworkUrlHd: String = "",
    val primaryGenre: String = "Podcast",
    val genreIds: List<Int> = emptyList()
)

data class CategoryDef(val id: String, val title: String)

// ============================================================================
// PAKIET STARTOWY CATALOG
// ============================================================================

object Catalog {
    val radios: List<RadioPreset> = listOf(
        RadioPreset("Radio ZET", "ZET", "ZET", "#E50914", "#FFFFFF", "SIŁA MUZYKI", directUrls = listOf("https://zt.cdn.eurozet.pl/zet-net.mp3", "https://n-4-2.dcs.redcdn.pl/sc/o2/Eurozet/live/audio.livx"), keywords = listOf("zet", "radio zet", "zetka")),
        RadioPreset("Radio Eska", "ESKA", "ESKA", "#F4F6F9", "#0066CC", "HITY NA CZASIE", directUrls = listOf("https://ic1.smcdn.pl/2380-1.mp3"), keywords = listOf("eska", "radio eska", "eske")),
        RadioPreset("Radio Plus", "PLUS", "PLUS", "#F5ECE6", "#D91E18", "PRZEBOJE Z NUTĄ NOSTALGII", directUrls = listOf("https://ic1.smcdn.pl/4000-1.mp3", "https://pl02.cdn.eurozet.pl/plu-waw.mp3"), keywords = listOf("plus", "radio plus", "plus warszawa")),
        RadioPreset("Radio Złote Przeboje", "ZP", "ZP", "#6A0DAD", "#FFFFFF", "ZŁOTE PRZEBOJE", directUrls = listOf("https://radiostream.pl/tuba9-1.mp3"), keywords = listOf("zlote przeboje", "radio zlote przeboje", "zlote")),
        RadioPreset("VOX FM", "VOX", "VOX", "#005BEA", "#FFFFFF", "W RYTMIE HITÓW", directUrls = listOf("https://ic1.smcdn.pl/3990-1.mp3"), keywords = listOf("vox", "vox fm", "radio vox")),
        RadioPreset("Meloradio", "MELO", "MELO", "#C6FF00", "#1A1A2E", "ŁAGODNE PRZEBOJE", directUrls = listOf("https://ml.cdn.eurozet.pl/mel-net.mp3"), keywords = listOf("melo", "meloradio", "melo radio")),
        RadioPreset("Radio 357", "357", "357", "#FF6B00", "#FFFFFF", "NAJLEPSZE RADIO", directUrls = listOf("https://stream.rcs.revma.com/ye5kghkgcm0uv"), keywords = listOf("357", "radio 357", "trzy piec siedem")),
        RadioPreset("Radio Nowy Świat", "RNŚ", "RNS", "#111827", "#F43F5E", "NOWY ŚWIAT", directUrls = listOf("https://stream.rcs.revma.com/ypqt40u0x1zuv"), keywords = listOf("nowy swiat", "radio nowy swiat", "rns")),
        RadioPreset("Antyradio", "ANTY", "ANTY", "#18181B", "#EF4444", "NAJLEPSZY ROCK NA ŚWIECIE", directUrls = listOf("https://an.cdn.eurozet.pl/ant-net.mp3"), keywords = listOf("antyradio", "anty radio", "anty")),
        RadioPreset("RMF FM", "RMF", "RMF", "#FACC15", "#003399", "NAJLEPSZA MUZYKA", directUrls = listOf("https://rs6-krk2.rmfstream.pl/RMFFM48", "https://rs9-krk2.rmfstream.pl/rmf_fm"), keywords = listOf("rmf", "rmf fm", "eremef")),
        RadioPreset("TOK FM", "TOK", "TOK", "#00384D", "#FACC15", "PIERWSZE RADIO INFORMACYJNE", directUrls = listOf("https://radiostream.pl/tuba10-1.mp3"), keywords = listOf("tok", "tok fm", "radio tok")),
        RadioPreset("Radio Kolor 103 FM", "103", "KOLOR", "#0EA5E9", "#FFFFFF", "BARWNE BRZMIENIE WARSZAWY", directUrls = listOf("https://stream.radiokolor.pl:8000/kolor128.mp3", "http://stream.radiokolor.pl:8000/kolor128.mp3"), keywords = listOf("kolor", "radio kolor", "103"))
    )

    val podcasts: List<PodcastPreset> = listOf(
        PodcastPreset("Przemek Górczyk Podcast", "PRZEMEK", "GÓRCZYK", "#1E293B", "#0F172A", "#F59E0B", "ROZMOWY I WYWIADY", itunesQuery = "Przemek Górczyk Podcast", keywords = listOf("gorczyk", "przemek gorczyk", "gorczyka")),
        PodcastPreset("Dział Zagraniczny", "DZIAŁ", "ZAGRANICZNY", "#0F2942", "#071524", "#38BDF8", "ŚWIAT I GEOPOLITYKA", rssUrls = listOf("https://feeds.buzzsprout.com/1018657.rss"), itunesQuery = "Dział Zagraniczny", keywords = listOf("dzial zagraniczny", "zagraniczny", "maciej okraszewski")),
        PodcastPreset("Astrofaza", "ASTRO", "FAZA", "#1E1B4B", "#09081A", "#818CF8", "KOSMOS I ASTROFIZYKA", itunesQuery = "Astrofaza", keywords = listOf("astrofaza", "astro faza", "kosmos")),
        PodcastPreset("Radio Naukowe", "RADIO", "NAUKOWE", "#064E3B", "#022C22", "#34D399", "NAUKA I BADANIA", rssUrls = listOf("https://radionaukowe.pl/feed/podcast/"), itunesQuery = "Radio Naukowe", keywords = listOf("radio naukowe", "naukowe", "karolina glowacka")),
        PodcastPreset("Nauka. To Lubię", "NAUKA", "TO LUBIĘ", "#0C4A6E", "#082F49", "#38BDF8", "POPULARNONAUKOWY", itunesQuery = "Nauka To Lubię Tomasz Rożek", keywords = listOf("nauka to lubie", "tomasz rozek", "rozek")),
        PodcastPreset("Szewko czyli Na Wschód od Bliskiego Wschodu", "SZEWKO", "NA WSCHÓD", "#3B1D14", "#1A0C08", "#FB923C", "GEOPOLITYKA I BLISKI WSCHÓD", itunesQuery = "Szewko Na Wschód od Bliskiego Wschodu", keywords = listOf("szewko", "wojciech szewko", "bliski wschod")),
        PodcastPreset("Raport o stanie świata", "RAPORT", "ŚWIATA", "#1F2937", "#111827", "#FBBF24", "DARIUSZ ROSIAK", itunesQuery = "Raport o stanie świata Dariusz Rosiak", keywords = listOf("raport o stanie swiata", "rosiak", "dariusz rosiak")),
        PodcastPreset("Podcast Wojenne Historie", "WOJENNE", "HISTORIE", "#292524", "#141211", "#F59E0B", "HISTORIA I MILITARIA", itunesQuery = "Podcast Wojenne Historie", keywords = listOf("wojenne historie", "historia", "wojenne")),
        PodcastPreset("Kryminatorium", "KRYMINA", "TORIUM", "#3B0712", "#180308", "#F43F5E", "SPRAWY KRYMINALNE", itunesQuery = "Kryminatorium Marcin Myszka", keywords = listOf("kryminatorium", "marcin myszka")),
        PodcastPreset("Wojciech Cejrowski • Studio Dziki Zachód", "STUDIO", "DZIKI ZACHÓD", "#422006", "#1C0D02", "#FBBF24", "PUBLICYSTYKA I ŚWIAT", itunesQuery = "Wojciech Cejrowski", keywords = listOf("cejrowski", "wojciech cejrowski", "dziki zachod"))
    )
}

// ============================================================================
// PAMIĘĆ POSTĘPU ODCINKÓW ORAZ ULUBIONYCH / OSTATNICH
// ============================================================================

object PodcastHistoryStore {
    private const val PREFS_NAME = "majster_pod_history_v3"
    private const val KEY_ITEMS = "items_json"

    fun saveProgress(
        ctx: Context,
        podcastName: String,
        episodeTitle: String,
        audioUrl: String,
        positionMs: Long,
        durationMs: Long = 0L,
        pubDate: String = "",
        description: String = "",
        imageUrl: String = ""
    ) {
        if (audioUrl.isBlank()) return
        synchronized(this) {
            val existing = loadAllInternal(ctx).toMutableList()
            val prev = existing.firstOrNull { it.audioUrl == audioUrl }
            existing.removeAll { it.audioUrl == audioUrl }
            existing.add(
                0,
                SavedProgress(
                    podcastName = podcastName.ifBlank { prev?.podcastName.orEmpty() },
                    episodeTitle = episodeTitle.ifBlank { prev?.episodeTitle.orEmpty() },
                    audioUrl = audioUrl,
                    positionMs = max(0L, positionMs),
                    durationMs = if (durationMs > 0L) durationMs else (prev?.durationMs ?: 0L),
                    updatedAtMs = System.currentTimeMillis(),
                    pubDate = pubDate.ifBlank { prev?.pubDate.orEmpty() },
                    description = description.ifBlank { prev?.description.orEmpty() },
                    imageUrl = imageUrl.ifBlank { prev?.imageUrl.orEmpty() }
                )
            )
            saveAllInternal(ctx, existing.take(60))
        }
    }

    fun getLastPlayed(ctx: Context): SavedProgress? = loadAllInternal(ctx).firstOrNull()
    fun getRecentList(ctx: Context, limit: Int = 25): List<SavedProgress> = loadAllInternal(ctx).take(limit)
    fun getProgressForUrl(ctx: Context, audioUrl: String): SavedProgress? = loadAllInternal(ctx).firstOrNull { it.audioUrl == audioUrl }
    fun getLastForPodcast(ctx: Context, podcastName: String): SavedProgress? {
        val target = normalizePl(podcastName)
        return loadAllInternal(ctx).firstOrNull { normalizePl(it.podcastName).contains(target) }
    }

    private fun loadAllInternal(ctx: Context): List<SavedProgress> {
        return try {
            val raw = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_ITEMS, null) ?: return emptyList()
            val arr = JSONArray(raw)
            val list = ArrayList<SavedProgress>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                list.add(
                    SavedProgress(
                        podcastName = o.optString("podcastName"),
                        episodeTitle = o.optString("episodeTitle"),
                        audioUrl = o.optString("audioUrl"),
                        positionMs = o.optLong("positionMs", 0L),
                        durationMs = o.optLong("durationMs", 0L),
                        updatedAtMs = o.optLong("updatedAtMs", 0L),
                        pubDate = o.optString("pubDate"),
                        description = o.optString("description"),
                        imageUrl = o.optString("imageUrl")
                    )
                )
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveAllInternal(ctx: Context, list: List<SavedProgress>) {
        try {
            val arr = JSONArray()
            for (item in list) {
                arr.put(
                    JSONObject()
                        .put("podcastName", item.podcastName)
                        .put("episodeTitle", item.episodeTitle)
                        .put("audioUrl", item.audioUrl)
                        .put("positionMs", item.positionMs)
                        .put("durationMs", item.durationMs)
                        .put("updatedAtMs", item.updatedAtMs)
                        .put("pubDate", item.pubDate)
                        .put("description", item.description)
                        .put("imageUrl", item.imageUrl)
                )
            }
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_ITEMS, arr.toString()).apply()
        } catch (_: Throwable) {
        }
    }
}

object FavoritesAndRecentsStore {
    private const val PREFS = "majster_fav_recents_v2"
    private const val KEY_FAV_RADIOS = "fav_radios"
    private const val KEY_RECENT_RADIOS = "recent_radios"
    private const val KEY_FAV_PODCASTS = "fav_podcasts"
    private const val KEY_SEEDED = "seeded_defaults_v2"

    private fun ensureSeeded(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.getBoolean(KEY_SEEDED, false)) return
        synchronized(this) {
            if (sp.getBoolean(KEY_SEEDED, false)) return
            val defaultRadios = Catalog.radios.take(6).map { presetToOnlineStation(it) }
            val defaultPods = Catalog.podcasts.take(4).map { presetToOnlineShow(it) }
            saveRadiosList(ctx, KEY_FAV_RADIOS, defaultRadios)
            saveRadiosList(ctx, KEY_RECENT_RADIOS, defaultRadios.take(4))
            savePodcastsList(ctx, KEY_FAV_PODCASTS, defaultPods)
            sp.edit().putBoolean(KEY_SEEDED, true).apply()
        }
    }

    fun getFavoriteRadios(ctx: Context): List<OnlineRadioStation> {
        ensureSeeded(ctx)
        return loadRadiosList(ctx, KEY_FAV_RADIOS)
    }

    fun getRecentRadios(ctx: Context): List<OnlineRadioStation> {
        ensureSeeded(ctx)
        return loadRadiosList(ctx, KEY_RECENT_RADIOS)
    }

    fun getFavoritePodcasts(ctx: Context): List<OnlinePodcastShow> {
        ensureSeeded(ctx)
        return loadPodcastsList(ctx, KEY_FAV_PODCASTS)
    }

    fun isFavoriteRadio(ctx: Context, stationName: String): Boolean {
        val key = normalizePl(stationName)
        return key.isNotBlank() && getFavoriteRadios(ctx).any { normalizePl(it.name) == key }
    }

    fun isFavoritePodcast(ctx: Context, podcastName: String): Boolean {
        val key = normalizePl(podcastName)
        return key.isNotBlank() && getFavoritePodcasts(ctx).any { normalizePl(it.name) == key }
    }

    fun toggleFavoriteRadio(ctx: Context, station: OnlineRadioStation): Boolean {
        ensureSeeded(ctx)
        val key = normalizePl(station.name)
        val list = loadRadiosList(ctx, KEY_FAV_RADIOS).toMutableList()
        val existed = list.any { normalizePl(it.name) == key }
        if (existed) {
            list.removeAll { normalizePl(it.name) == key }
        } else {
            val resolved = if (station.streamUrl.isBlank()) {
                Catalog.radios.firstOrNull { normalizePl(it.name) == key }?.let { presetToOnlineStation(it) } ?: station
            } else station
            list.add(0, resolved)
        }
        saveRadiosList(ctx, KEY_FAV_RADIOS, list.take(50))
        return !existed
    }

    fun recordRecentRadio(ctx: Context, station: OnlineRadioStation) {
        ensureSeeded(ctx)
        val key = normalizePl(station.name)
        if (key.isBlank()) return
        val list = loadRadiosList(ctx, KEY_RECENT_RADIOS).toMutableList()
        list.removeAll { normalizePl(it.name) == key }
        list.add(0, station)
        saveRadiosList(ctx, KEY_RECENT_RADIOS, list.take(30))
    }

    fun toggleFavoritePodcast(ctx: Context, show: OnlinePodcastShow): Boolean {
        ensureSeeded(ctx)
        val key = normalizePl(show.name)
        val list = loadPodcastsList(ctx, KEY_FAV_PODCASTS).toMutableList()
        val existed = list.any { normalizePl(it.name) == key }
        if (existed) list.removeAll { normalizePl(it.name) == key } else list.add(0, show)
        savePodcastsList(ctx, KEY_FAV_PODCASTS, list.take(50))
        return !existed
    }

    fun presetToOnlineStation(p: RadioPreset): OnlineRadioStation = OnlineRadioStation(
        id = "preset_" + normalizePl(p.name).replace(' ', '_'),
        name = p.name,
        streamUrl = p.directUrls.firstOrNull().orEmpty(),
        faviconUrl = "",
        subtitle = p.subtitle,
        genreLabel = p.subtitle,
        bitrateKbps = 128
    )

    fun presetToOnlineShow(p: PodcastPreset): OnlinePodcastShow = OnlinePodcastShow(
        id = "podpreset_" + normalizePl(p.name).replace(' ', '_'),
        name = p.name,
        artist = p.subtitle,
        feedUrl = p.rssUrls.firstOrNull().orEmpty(),
        artworkUrlHd = "",
        primaryGenre = p.subtitle
    )

    private fun loadRadiosList(ctx: Context, prefKey: String): List<OnlineRadioStation> {
        return try {
            val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(prefKey, null) ?: return emptyList()
            val arr = JSONArray(raw)
            val out = ArrayList<OnlineRadioStation>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    OnlineRadioStation(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        streamUrl = o.optString("streamUrl"),
                        faviconUrl = o.optString("faviconUrl"),
                        subtitle = o.optString("subtitle", "Polska • Live"),
                        genreLabel = o.optString("genreLabel", "Radio"),
                        bitrateKbps = o.optInt("bitrateKbps", 128)
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveRadiosList(ctx: Context, prefKey: String, list: List<OnlineRadioStation>) {
        try {
            val arr = JSONArray()
            for (st in list) {
                arr.put(
                    JSONObject()
                        .put("id", st.id)
                        .put("name", st.name)
                        .put("streamUrl", st.streamUrl)
                        .put("faviconUrl", st.faviconUrl)
                        .put("subtitle", st.subtitle)
                        .put("genreLabel", st.genreLabel)
                        .put("bitrateKbps", st.bitrateKbps)
                )
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(prefKey, arr.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    private fun loadPodcastsList(ctx: Context, prefKey: String): List<OnlinePodcastShow> {
        return try {
            val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(prefKey, null) ?: return emptyList()
            val arr = JSONArray(raw)
            val out = ArrayList<OnlinePodcastShow>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    OnlinePodcastShow(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        artist = o.optString("artist"),
                        feedUrl = o.optString("feedUrl"),
                        artworkUrlHd = o.optString("artworkUrlHd"),
                        primaryGenre = o.optString("primaryGenre", "Podcast")
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun savePodcastsList(ctx: Context, prefKey: String, list: List<OnlinePodcastShow>) {
        try {
            val arr = JSONArray()
            for (sh in list) {
                arr.put(
                    JSONObject()
                        .put("id", sh.id)
                        .put("name", sh.name)
                        .put("artist", sh.artist)
                        .put("feedUrl", sh.feedUrl)
                        .put("artworkUrlHd", sh.artworkUrlHd)
                        .put("primaryGenre", sh.primaryGenre)
                )
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(prefKey, arr.toString()).apply()
        } catch (_: Throwable) {
        }
    }
}

// ============================================================================
// PAMIĘĆ OKŁADEK ONLINE ORAZ GENERATOR IKON I LOGOTYPÓW DLA ANDROID AUTO
// ============================================================================

object OnlineArtworkCache {
    private val memBytes = ConcurrentHashMap<String, ByteArray>()

    fun upgradeItunesArtworkUrl(url: String?): String {
        if (url.isNullOrBlank()) return ""
        return url
            .replace("100x100bb", "600x600bb")
            .replace("200x200bb", "600x600bb")
            .replace("170x170bb", "600x600bb")
            .replace("http://", "https://")
    }

    fun getCompactCoverBytes(ctx: Context, url: String?): ByteArray? {
        val clean = url?.trim().orEmpty()
        if (!clean.startsWith("http")) return null
        memBytes.get(clean)?.let { return it }
        val dir = File(ctx.cacheDir, "majster_art_v1").apply { mkdirs() }
        val file = File(dir, "art_" + clean.hashCode().toUInt().toString(16) + ".webp")
        if (file.exists() && file.length() > 128L) {
            return try {
                val b = file.readBytes()
                memBytes.put(clean, b)
                b
            } catch (_: Throwable) {
                null
            }
        }
        return try {
            val conn = (URL(clean).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", "MajsterRadio/2.0")
            }
            val raw = conn.inputStream.use { it.readBytes() }
            val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
            if (decoded.width < 64 || decoded.height < 64) return null
            val scaled = Bitmap.createScaledBitmap(decoded, 220, 220, true)
            val bos = ByteArrayOutputStream()
            val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
            scaled.compress(fmt, 78, bos)
            val out = bos.toByteArray()
            file.writeBytes(out)
            memBytes.put(clean, out)
            out
        } catch (_: Throwable) {
            null
        }
    }
}

object CarArtGenerator {
    private val iconCache = ConcurrentHashMap<String, ByteArray>()
    private val logoCache = ConcurrentHashMap<String, ByteArray>()

    fun getTabIconPng(kind: String): ByteArray {
        iconCache.get(kind)?.let { return it }
        val size = 160
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 11f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val cx = size / 2f
        val cy = size / 2f
        when (kind) {
            "FAV" -> {
                val path = Path()
                val outerR = 56f
                val innerR = 24f
                for (i in 0 until 10) {
                    val angle = Math.toRadians((i * 36.0) - 90.0)
                    val r = if (i % 2 == 0) outerR else innerR
                    val x = (cx + r * kotlin.math.cos(angle)).toFloat()
                    val y = (cy + r * kotlin.math.sin(angle)).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                c.drawPath(path, p)
            }
            "RECENT" -> {
                c.drawArc(RectF(cx - 50f, cy - 50f, cx + 50f, cy + 50f), -55f, 300f, false, p)
                c.drawLine(cx, cy - 26f, cx, cy + 4f, p)
                c.drawLine(cx, cy + 4f, cx + 22f, cy + 16f, p)
                val arrow = Path().apply {
                    moveTo(cx + 12f, cy - 58f)
                    lineTo(cx + 36f, cy - 46f)
                    lineTo(cx + 16f, cy - 30f)
                    close()
                }
                c.drawPath(arrow, fillP)
            }
            "RADIO" -> {
                c.drawRoundRect(RectF(28f, 58f, 132f, 130f), 16f, 16f, p)
                c.drawLine(44f, 58f, 112f, 26f, p)
                c.drawCircle(98f, 94f, 16f, p)
                c.drawLine(44f, 84f, 68f, 84f, p)
                c.drawLine(44f, 104f, 68f, 104f, p)
            }
            "PODCAST" -> {
                c.drawRoundRect(RectF(cx - 20f, 30f, cx + 20f, 94f), 20f, 20f, p)
                c.drawArc(RectF(cx - 38f, 50f, cx + 38f, 114f), 0f, 180f, false, p)
                c.drawLine(cx, 114f, cx, 136f, p)
                c.drawLine(cx - 24f, 136f, cx + 24f, 136f, p)
            }
            else -> {
                val gap = 10f
                c.drawRoundRect(RectF(30f, 30f, cx - gap / 2f, cy - gap / 2f), 10f, 10f, p)
                c.drawRoundRect(RectF(cx + gap / 2f, 30f, 130f, cy - gap / 2f), 10f, 10f, p)
                c.drawRoundRect(RectF(30f, cy + gap / 2f, cx - gap / 2f, 130f), 10f, 10f, p)
                c.drawRoundRect(RectF(cx + gap / 2f, cy + gap / 2f, 130f, 130f), 10f, 10f, p)
            }
        }
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        val out = bos.toByteArray()
        iconCache.put(kind, out)
        return out
    }

    fun getBrandLogoBytes(title: String, isPodcast: Boolean = false): ByteArray {
        val norm = normalizePl(title)
        val cacheKey = (if (isPodcast) "P:" else "R:") + norm
        logoCache.get(cacheKey)?.let { return it }
        val s = 240
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        when {
            !isPodcast && norm.contains("zet") && !norm.contains("chill") -> {
                bgPaint.color = Color.parseColor("#F7F3F3")
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                txtPaint.color = Color.parseColor("#E30613")
                txtPaint.textSize = 28f
                c.drawText("radio", s * 0.62f, s * 0.34f, txtPaint)
                txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
                txtPaint.textSize = 86f
                c.drawText("ZET", s * 0.5f, s * 0.68f, txtPaint)
            }
            !isPodcast && norm.contains("zlote przeboje") -> {
                bgPaint.shader = LinearGradient(0f, 0f, s.toFloat(), s.toFloat(), Color.parseColor("#7B1FA2"), Color.parseColor("#4A0072"), Shader.TileMode.CLAMP)
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = 26f
                c.drawText("RADIO ZŁOTE", s * 0.44f, s * 0.45f, txtPaint)
                txtPaint.textSize = 32f
                c.drawText("PRZEBOJE", s * 0.44f, s * 0.62f, txtPaint)
                val playP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF1744"); style = Paint.Style.FILL }
                val tri = Path().apply { moveTo(182f, 96f); lineTo(216f, 120f); lineTo(182f, 144f); close() }
                c.drawPath(tri, playP)
            }
            !isPodcast && norm.contains("plus") -> {
                bgPaint.color = Color.parseColor("#F5ECE4")
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                txtPaint.color = Color.parseColor("#D50000")
                txtPaint.textSize = 54f
                c.drawText("Plus", s * 0.36f, s * 0.54f, txtPaint)
                txtPaint.textSize = 30f
                c.drawText("96,5 FM", s * 0.72f, s * 0.54f, txtPaint)
            }
            !isPodcast && norm.contains("eska") -> {
                bgPaint.color = Color.parseColor("#F4F6F9")
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                txtPaint.color = Color.parseColor("#0062CC")
                txtPaint.textSize = 68f
                c.drawText("eska", s * 0.52f, s * 0.57f, txtPaint)
                val barP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF6D00") }
                c.drawRoundRect(RectF(52f, 152f, 188f, 166f), 7f, 7f, barP)
            }
            !isPodcast && norm.contains("rmf") -> {
                bgPaint.color = Color.parseColor("#FFD600")
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                txtPaint.color = Color.parseColor("#003399")
                txtPaint.textSize = 64f
                c.drawText("RMF", s * 0.5f, s * 0.54f, txtPaint)
                txtPaint.textSize = 30f
                c.drawText(if (norm.contains("maxx")) "MAXX" else if (norm.contains("classic")) "CLASSIC" else "FM", s * 0.5f, s * 0.74f, txtPaint)
            }
            !isPodcast && norm.contains("vox") -> {
                bgPaint.shader = LinearGradient(0f, 0f, 0f, s.toFloat(), Color.parseColor("#0072FF"), Color.parseColor("#0037B3"), Shader.TileMode.CLAMP)
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = 68f
                c.drawText("VOX", s * 0.5f, s * 0.58f, txtPaint)
                txtPaint.color = Color.parseColor("#FF4081")
                txtPaint.textSize = 24f
                c.drawText("FM • HITY", s * 0.5f, s * 0.76f, txtPaint)
            }
            !isPodcast && norm.contains("melo") -> {
                bgPaint.color = Color.parseColor("#C6FF00")
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                txtPaint.color = Color.parseColor("#1A1A2E")
                txtPaint.textSize = 64f
                c.drawText("melo.", s * 0.5f, s * 0.58f, txtPaint)
            }
            !isPodcast && norm.contains("357") -> {
                bgPaint.color = Color.parseColor("#1C1917")
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                val boxP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF6B00") }
                c.drawRoundRect(RectF(36f, 64f, 204f, 176f), 20f, 20f, boxP)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = 68f
                c.drawText("357", s * 0.5f, s * 0.59f, txtPaint)
            }
            !isPodcast && norm.contains("anty") -> {
                bgPaint.color = Color.parseColor("#141417")
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                txtPaint.color = Color.parseColor("#EF4444")
                txtPaint.textSize = 48f
                c.drawText("ANTY", s * 0.5f, s * 0.48f, txtPaint)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = 36f
                c.drawText("RADIO", s * 0.5f, s * 0.68f, txtPaint)
            }
            !isPodcast && norm.contains("tok") -> {
                bgPaint.color = Color.parseColor("#00384D")
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                txtPaint.color = Color.parseColor("#FACC15")
                txtPaint.textSize = 62f
                c.drawText("TOK", s * 0.5f, s * 0.54f, txtPaint)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = 28f
                c.drawText("FM", s * 0.5f, s * 0.74f, txtPaint)
            }
            else -> {
                val hash = (norm.hashCode() and 0x7FFFFFFF)
                val hue = (hash % 360).toFloat()
                val topCol = Color.HSVToColor(floatArrayOf(hue, 0.65f, 0.45f))
                val botCol = Color.HSVToColor(floatArrayOf((hue + 28f) % 360f, 0.75f, 0.20f))
                bgPaint.shader = LinearGradient(0f, 0f, s.toFloat(), s.toFloat(), topCol, botCol, Shader.TileMode.CLAMP)
                c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), 34f, 34f, bgPaint)
                val words = title.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                txtPaint.color = Color.WHITE
                if (words.size >= 2) {
                    txtPaint.textSize = 34f
                    c.drawText(words.get(0).take(9).uppercase(Locale.ROOT), s * 0.5f, s * 0.47f, txtPaint)
                    txtPaint.color = Color.parseColor("#FFB74D")
                    txtPaint.textSize = 28f
                    c.drawText(words.get(1).take(10).uppercase(Locale.ROOT), s * 0.5f, s * 0.64f, txtPaint)
                } else {
                    txtPaint.textSize = 42f
                    c.drawText(title.take(7).uppercase(Locale.ROOT), s * 0.5f, s * 0.55f, txtPaint)
                }
            }
        }
        val bos = ByteArrayOutputStream()
        val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
        bmp.compress(fmt, 80, bos)
        val out = bos.toByteArray()
        logoCache.put(cacheKey, out)
        return out
    }
}

// ============================================================================
// KATALOG ONLINE (RADIO-BROWSER + APPLE PODCASTS PL Z FILTREM GENREIDS)
// ============================================================================

object OnlineCatalogRepository {
    val radioCategories: List<CategoryDef> = listOf(
        CategoryDef("top_pl", "Top Polska"),
        CategoryDef("rock", "Rock i Alternatywa"),
        CategoryDef("retro", "Lata 80 / 90 / Złote Hity"),
        CategoryDef("pop_dance", "Pop i Dance"),
        CategoryDef("news", "Informacje i Publicystyka"),
        CategoryDef("chill_jazz", "Chillout i Jazz"),
        CategoryDef("local", "Regionalne i Miejskie")
    )

    val podcastCategories: List<CategoryDef> = listOf(
        CategoryDef("top_pl", "Top Polska"),
        CategoryDef("science", "Nauka i Kosmos"),
        CategoryDef("geopolitics", "Świat i Geopolityka"),
        CategoryDef("history", "Historia"),
        CategoryDef("crime", "Kryminalne"),
        CategoryDef("talks", "Rozmowy i Wywiady"),
        CategoryDef("tech_biz", "Technologia i Biznes")
    )

    private val radioMemCache = ConcurrentHashMap<String, List<OnlineRadioStation>>()
    private val podcastMemCache = ConcurrentHashMap<String, List<OnlinePodcastShow>>()
    private val rssMemCache = ConcurrentHashMap<String, List<EpisodeItem>>()

    private val radioMirrors = listOf(
        "https://de1.api.radio-browser.info",
        "https://nl1.api.radio-browser.info",
        "https://at1.api.radio-browser.info"
    )

    fun getRadiosByCategory(ctx: Context, categoryId: String): List<OnlineRadioStation> {
        radioMemCache.get(categoryId)?.let { if (it.isNotEmpty()) return it }
        val prefs = ctx.getSharedPreferences("majster_online_cat_v2", Context.MODE_PRIVATE)
        val cacheKey = "rad_$categoryId"
        val tsKey = "ts_rad_$categoryId"
        val now = System.currentTimeMillis()
        val cachedJson = prefs.getString(cacheKey, null)
        if (!cachedJson.isNullOrBlank() && now - prefs.getLong(tsKey, 0L) < 43_200_000L) {
            val parsed = parseCachedRadios(cachedJson)
            if (parsed.isNotEmpty()) {
                radioMemCache.put(categoryId, parsed)
                return parsed
            }
        }
        val path = when (categoryId) {
            "rock" -> "/json/stations/search?countrycode=PL&tag=rock&order=clickcount&reverse=true&hidebroken=true&limit=90"
            "retro" -> "/json/stations/search?countrycode=PL&tag=80s&order=clickcount&reverse=true&hidebroken=true&limit=80"
            "pop_dance" -> "/json/stations/search?countrycode=PL&tag=pop&order=clickcount&reverse=true&hidebroken=true&limit=90"
            "news" -> "/json/stations/search?countrycode=PL&tag=news&order=clickcount&reverse=true&hidebroken=true&limit=70"
            "chill_jazz" -> "/json/stations/search?countrycode=PL&tag=jazz&order=clickcount&reverse=true&hidebroken=true&limit=70"
            "local" -> "/json/stations/search?countrycode=PL&order=votes&reverse=true&hidebroken=true&limit=110"
            else -> "/json/stations/search?countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=120"
        }
        val fetched = fetchRadioBrowserList(path, categoryId)
        if (fetched.isNotEmpty()) {
            radioMemCache.put(categoryId, fetched)
            prefs.edit().putString(cacheKey, serializeRadios(fetched)).putLong(tsKey, now).apply()
            return fetched
        }
        val fallback = Catalog.radios.map { FavoritesAndRecentsStore.presetToOnlineStation(it) }
        return fallback
    }

    fun searchOnlineRadios(query: String, limit: Int = 40): List<OnlineRadioStation> {
        if (query.isBlank()) return emptyList()
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        val pl = fetchRadioBrowserList("/json/stations/search?name=$enc&countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=$limit", "search")
        if (pl.size >= 5) return pl
        val global = fetchRadioBrowserList("/json/stations/search?name=$enc&order=clickcount&reverse=true&hidebroken=true&limit=$limit", "search")
        return (pl + global).distinctBy { normalizePl(it.name) }.take(limit)
    }

    private fun fetchRadioBrowserList(path: String, categoryId: String): List<OnlineRadioStation> {
        for (mirror in radioMirrors) {
            try {
                val raw = httpGetText(mirror + path, 6500) ?: continue
                val arr = JSONArray(raw)
                val seen = HashSet<String>()
                val out = ArrayList<OnlineRadioStation>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rawName = o.optString("name").trim()
                    val urlResolved = o.optString("url_resolved").ifBlank { o.optString("url") }.trim()
                    if (rawName.length < 2 || !urlResolved.startsWith("http")) continue
                    val tagsNorm = normalizePl(o.optString("tags"))
                    if (categoryId == "rock" && (tagsNorm.contains("disco polo") || tagsNorm.contains("dance"))) continue
                    if (categoryId == "news" && tagsNorm.contains("disco polo")) continue
                    val cleanName = rawName.replace(Regex("^[-_•.\\s]+"), "").trim()
                    val dedupKey = normalizePl(cleanName)
                        .replace("polska", "")
                        .replace("online", "")
                        .replace("stream", "")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    if (dedupKey.isBlank() || !seen.add(dedupKey)) continue
                    val bitrate = o.optInt("bitrate", 128)
                    val state = o.optString("state").trim()
                    val firstTag = o.optString("tags").split(',').firstOrNull()?.trim().orEmpty()
                    val sub = buildString {
                        if (state.isNotBlank()) append(state) else append("Polska")
                        if (firstTag.isNotBlank()) append(" • ").append(firstTag.take(18))
                        else if (bitrate > 0) append(" • ").append(bitrate).append(" kbps")
                    }
                    out.add(
                        OnlineRadioStation(
                            id = o.optString("stationuuid").ifBlank { "rb_" + dedupKey.hashCode() },
                            name = cleanName,
                            streamUrl = urlResolved,
                            faviconUrl = o.optString("favicon").trim(),
                            subtitle = sub,
                            genreLabel = firstTag.ifBlank { "Radio" },
                            bitrateKbps = bitrate
                        )
                    )
                }
                if (out.isNotEmpty()) return out
            } catch (_: Throwable) {
            }
        }
        return emptyList()
    }

    fun getPodcastsByCategory(ctx: Context, categoryId: String): List<OnlinePodcastShow> {
        podcastMemCache.get(categoryId)?.let { if (it.isNotEmpty()) return it }
        val prefs = ctx.getSharedPreferences("majster_online_cat_v2", Context.MODE_PRIVATE)
        val cacheKey = "pod_clean_$categoryId"
        val tsKey = "ts_pod_clean_$categoryId"
        val now = System.currentTimeMillis()
        val cachedJson = prefs.getString(cacheKey, null)
        if (!cachedJson.isNullOrBlank() && now - prefs.getLong(tsKey, 0L) < 43_200_000L) {
            val parsed = parseCachedPodcasts(cachedJson)
            if (parsed.isNotEmpty()) {
                podcastMemCache.put(categoryId, parsed)
                return parsed
            }
        }
        val fetched = when (categoryId) {
            "top_pl" -> fetchTopPolandPodcasts()
            "science" -> fetchCuratedItunesCategory(
                queries = listOf("nauka fizyka kosmos", "astronomia astrofaza", "radio naukowe nauka to lubie", "biologia medycyna nauka"),
                allowedGenreIds = setOf(1533, 1534, 1535, 1537, 1538, 1539, 1540, 1541, 1304, 1318),
                blockedNames = setOf("cejrowski", "dziki zachod", "kryminatorium", "żurnalista", "zurnalista")
            )
            "geopolitics" -> fetchCuratedItunesCategory(
                queries = listOf("geopolityka świat polityka zagraniczna", "dział zagraniczny raport o stanie świata", "bliski wschód stosunki międzynarodowe"),
                allowedGenreIds = emptySet(),
                blockedNames = setOf("astrofaza")
            )
            "history" -> fetchCuratedItunesCategory(
                queries = listOf("historia wojenne historie", "historia polski II wojna", "podcast historyczny starożytność"),
                allowedGenreIds = setOf(1487, 1324, 1489),
                blockedNames = setOf("cejrowski")
            )
            "crime" -> fetchCuratedItunesCategory(
                queries = listOf("kryminalne true crime polska", "kryminatorium zbrodnia śledztwo", "sprawy kryminalne zaginięcia"),
                allowedGenreIds = setOf(1488, 1324),
                blockedNames = setOf("cejrowski", "astrofaza")
            )
            "talks" -> fetchCuratedItunesCategory(
                queries = listOf("przemek górczyk wywiady rozmowy", "imponderabilia rozmowy podcast", "wywiad społeczeństwo kultura"),
                allowedGenreIds = emptySet(),
                blockedNames = emptySet()
            )
            "tech_biz" -> fetchCuratedItunesCategory(
                queries = listOf("technologia sztuczna inteligencja it", "biznes finanse gospodarka ekonomia"),
                allowedGenreIds = setOf(1318, 1321, 1491, 1493),
                blockedNames = setOf("cejrowski")
            )
            else -> fetchTopPolandPodcasts()
        }
        if (fetched.isNotEmpty()) {
            podcastMemCache.put(categoryId, fetched)
            prefs.edit().putString(cacheKey, serializePodcasts(fetched)).putLong(tsKey, now).apply()
            return fetched
        }
        return Catalog.podcasts.map { FavoritesAndRecentsStore.presetToOnlineShow(it) }
    }

    fun searchOnlinePodcasts(query: String, limit: Int = 30): List<OnlinePodcastShow> {
        if (query.isBlank()) return emptyList()
        return searchItunesPodcastsRaw(query, limit)
    }

    private fun fetchTopPolandPodcasts(): List<OnlinePodcastShow> {
        val out = ArrayList<OnlinePodcastShow>()
        val seen = HashSet<String>()
        try {
            val raw = httpGetText("https://itunes.apple.com/pl/rss/toppodcasts/limit=45/json", 6500)
            if (!raw.isNullOrBlank()) {
                val entries = JSONObject(raw).optJSONObject("feed")?.optJSONArray("entry")
                if (entries != null) {
                    for (i in 0 until entries.length()) {
                        val e = entries.optJSONObject(i) ?: continue
                        val name = e.optJSONObject("im:name")?.optString("label").orEmpty().trim()
                        val artist = e.optJSONObject("im:artist")?.optString("label").orEmpty().trim()
                        val id = e.optJSONObject("id")?.optJSONObject("attributes")?.optString("im:id").orEmpty()
                        val imgs = e.optJSONArray("im:image")
                        val lastImg = if (imgs != null && imgs.length() > 0) imgs.optJSONObject(imgs.length() - 1)?.optString("label").orEmpty() else ""
                        val catLabel = e.optJSONObject("category")?.optJSONObject("attributes")?.optString("label").orEmpty()
                        val key = normalizePl(name)
                        if (name.isNotBlank() && seen.add(key)) {
                            out.add(
                                OnlinePodcastShow(
                                    id = id.ifBlank { "top_" + key.hashCode() },
                                    name = name,
                                    artist = artist,
                                    feedUrl = "",
                                    artworkUrlHd = OnlineArtworkCache.upgradeItunesArtworkUrl(lastImg),
                                    primaryGenre = catLabel.ifBlank { "Top Polska" }
                                )
                            )
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        if (out.isEmpty()) {
            return searchItunesPodcastsRaw("podcast polska", 40)
        }
        return out
    }

    private fun fetchCuratedItunesCategory(
        queries: List<String>,
        allowedGenreIds: Set<Int>,
        blockedNames: Set<String>
    ): List<OnlinePodcastShow> {
        val combined = ArrayList<OnlinePodcastShow>()
        val seen = HashSet<String>()
        for (q in queries) {
            val batch = searchItunesPodcastsRaw(q, 25)
            for (show in batch) {
                val normName = normalizePl(show.name + " " + show.artist)
                if (blockedNames.any { normName.contains(it) }) continue
                if (allowedGenreIds.isNotEmpty() && show.genreIds.isNotEmpty()) {
                    val matchesGenre = show.genreIds.any { allowedGenreIds.contains(it) }
                    if (!matchesGenre) continue
                }
                val key = normalizePl(show.name)
                if (key.isNotBlank() && seen.add(key)) {
                    combined.add(show)
                }
            }
        }
        return combined.take(45)
    }

    private fun searchItunesPodcastsRaw(query: String, limit: Int): List<OnlinePodcastShow> {
        return try {
            val enc = URLEncoder.encode(query.trim(), "UTF-8")
            val raw = httpGetText("https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&limit=$limit", 6500)
                ?: return emptyList()
            val results = JSONObject(raw).optJSONArray("results") ?: return emptyList()
            val out = ArrayList<OnlinePodcastShow>(results.length())
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                val name = r.optString("collectionName").trim()
                val feed = r.optString("feedUrl").trim()
                if (name.isBlank()) continue
                val gArr = r.optJSONArray("genreIds")
                val gList = ArrayList<Int>()
                if (gArr != null) {
                    for (gIdx in 0 until gArr.length()) {
                        gArr.optString(gIdx)?.toIntOrNull()?.let { gList.add(it) }
                    }
                }
                val art = r.optString("artworkUrl600").ifBlank { r.optString("artworkUrl100") }
                out.add(
                    OnlinePodcastShow(
                        id = r.optLong("collectionId", 0L).toString(),
                        name = name,
                        artist = r.optString("artistName").trim(),
                        feedUrl = feed,
                        artworkUrlHd = OnlineArtworkCache.upgradeItunesArtworkUrl(art),
                        primaryGenre = r.optString("primaryGenreName", "Podcast"),
                        genreIds = gList
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun resolveFeedUrlIfMissing(showName: String, itunesId: String = ""): Pair<String, String> {
        if (itunesId.isNotBlank() && itunesId.all { it.isDigit() }) {
            try {
                val raw = httpGetText("https://itunes.apple.com/lookup?id=$itunesId&country=PL", 5500)
                if (!raw.isNullOrBlank()) {
                    val res = JSONObject(raw).optJSONArray("results")?.optJSONObject(0)
                    if (res != null) {
                        val feed = res.optString("feedUrl").trim()
                        val art = OnlineArtworkCache.upgradeItunesArtworkUrl(res.optString("artworkUrl600").ifBlank { res.optString("artworkUrl100") })
                        if (feed.startsWith("http")) return Pair(feed, art)
                    }
                }
            } catch (_: Throwable) {
            }
        }
        val hits = searchItunesPodcastsRaw(showName, 5)
        val best = hits.firstOrNull { it.feedUrl.startsWith("http") }
        return if (best != null) Pair(best.feedUrl, best.artworkUrlHd) else Pair("", "")
    }

    fun fetchEpisodesFromRss(feedUrl: String, podcastName: String, fallbackShowArt: String = ""): List<EpisodeItem> {
        if (!feedUrl.startsWith("http")) return emptyList()
        rssMemCache.get(feedUrl)?.let { if (it.isNotEmpty()) return it }
        return try {
            val xml = httpGetText(feedUrl, 9000) ?: return emptyList()
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))

            val episodes = ArrayList<EpisodeItem>()
            var inItem = false
            var channelImage = fallbackShowArt
            var title = ""
            var audioUrl = ""
            var rawPubDate = ""
            var description = ""
            var contentEncoded = ""
            var itunesSummary = ""
            var durationRaw = ""
            var itemImage = ""

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT && episodes.size < 80) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.lowercase(Locale.ROOT)
                        if (tag == "item" || tag == "entry") {
                            inItem = true
                            title = ""; audioUrl = ""; rawPubDate = ""; description = ""
                            contentEncoded = ""; itunesSummary = ""; durationRaw = ""; itemImage = ""
                        } else if (!inItem && (tag == "itunes:image" || tag == "image")) {
                            val href = parser.getAttributeValue(null, "href")
                            if (!href.isNullOrBlank() && channelImage.isBlank()) channelImage = href.trim()
                        } else if (inItem) {
                            when (tag) {
                                "title" -> title = safeNextText(parser).trim()
                                "enclosure" -> {
                                    val u = parser.getAttributeValue(null, "url")?.trim().orEmpty()
                                    if (u.startsWith("http")) audioUrl = u
                                }
                                "link" -> {
                                    val href = parser.getAttributeValue(null, "href")?.trim().orEmpty()
                                    val rel = parser.getAttributeValue(null, "rel")?.trim().orEmpty()
                                    if (audioUrl.isBlank() && href.startsWith("http") && (rel == "enclosure" || href.contains(".mp3") || href.contains(".m4a"))) {
                                        audioUrl = href
                                    }
                                }
                                "pubdate", "published", "dc:date" -> rawPubDate = safeNextText(parser).trim()
                                "description" -> description = safeNextText(parser)
                                "content:encoded", "content" -> contentEncoded = safeNextText(parser)
                                "itunes:summary", "itunes:subtitle" -> {
                                    val txt = safeNextText(parser)
                                    if (txt.length > itunesSummary.length) itunesSummary = txt
                                }
                                "itunes:duration" -> durationRaw = safeNextText(parser).trim()
                                "itunes:image", "media:thumbnail" -> {
                                    val href = parser.getAttributeValue(null, "href") ?: parser.getAttributeValue(null, "url")
                                    if (!href.isNullOrBlank()) itemImage = href.trim()
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val tag = parser.name.lowercase(Locale.ROOT)
                        if ((tag == "item" || tag == "entry") && inItem) {
                            inItem = false
                            if (title.isNotBlank() && audioUrl.startsWith("http")) {
                                val richestHtml = when {
                                    contentEncoded.length > description.length -> contentEncoded
                                    description.isNotBlank() -> description
                                    else -> itunesSummary
                                }
                                val cleanFull = stripHtmlAndClean(richestHtml)
                                val shortDesc = makeShortSummary(cleanFull)
                                val durSec = parseDurationToSeconds(durationRaw)
                                val epoch = parseRssDateEpoch(rawPubDate)
                                val shortDate = formatShortPolishDate(epoch, rawPubDate)
                                val bestImg = OnlineArtworkCache.upgradeItunesArtworkUrl(itemImage.ifBlank { channelImage })
                                episodes.add(
                                    EpisodeItem(
                                        title = stripHtmlAndClean(title),
                                        audioUrl = audioUrl,
                                        pubDate = shortDate,
                                        pubEpochMs = epoch,
                                        podcastName = podcastName,
                                        description = cleanFull,
                                        shortDescription = shortDesc,
                                        durationSec = durSec,
                                        durationLabel = formatDurationPolish(durSec),
                                        imageUrl = bestImg
                                    )
                                )
                            }
                        }
                    }
                }
                event = parser.next()
            }
            if (episodes.isNotEmpty()) rssMemCache.put(feedUrl, episodes)
            episodes
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun safeNextText(parser: XmlPullParser): String {
        return try {
            parser.nextText() ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun httpGetText(urlStr: String, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MajsterRadio/2.0 (Android; PL)")
                setRequestProperty("Accept", "application/json, application/xml, text/xml, */*")
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun serializeRadios(list: List<OnlineRadioStation>): String {
        val arr = JSONArray()
        for (s in list) {
            arr.put(JSONObject().put("id", s.id).put("name", s.name).put("streamUrl", s.streamUrl).put("faviconUrl", s.faviconUrl).put("subtitle", s.subtitle).put("genreLabel", s.genreLabel).put("bitrateKbps", s.bitrateKbps))
        }
        return arr.toString()
    }

    private fun parseCachedRadios(raw: String): List<OnlineRadioStation> {
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<OnlineRadioStation>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(OnlineRadioStation(o.optString("id"), o.optString("name"), o.optString("streamUrl"), o.optString("faviconUrl"), o.optString("subtitle"), o.optString("genreLabel"), o.optInt("bitrateKbps", 128)))
            }
            out
        } catch (_: Throwable) { emptyList() }
    }

    private fun serializePodcasts(list: List<OnlinePodcastShow>): String {
        val arr = JSONArray()
        for (p in list) {
            arr.put(JSONObject().put("id", p.id).put("name", p.name).put("artist", p.artist).put("feedUrl", p.feedUrl).put("artworkUrlHd", p.artworkUrlHd).put("primaryGenre", p.primaryGenre))
        }
        return arr.toString()
    }

    private fun parseCachedPodcasts(raw: String): List<OnlinePodcastShow> {
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<OnlinePodcastShow>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(OnlinePodcastShow(o.optString("id"), o.optString("name"), o.optString("artist"), o.optString("feedUrl"), o.optString("artworkUrlHd"), o.optString("primaryGenre")))
            }
            out
        } catch (_: Throwable) { emptyList() }
    }
}

// ============================================================================
// FORWARDING PLAYER DLA KIEROWNICY ANDROID AUTO ORAZ 1X KLIK GALAXY BUDS+
// ============================================================================

@OptIn(UnstableApi::class)
class MajsterAutoForwardingPlayer(
    private val context: Context,
    exoPlayer: ExoPlayer,
    private val sessionProvider: () -> MediaLibraryService.MediaLibrarySession?
) : ForwardingPlayer(exoPlayer) {

    override fun getAvailableCommands(): Player.Commands {
        return super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()
    }

    override fun isCommandAvailable(command: Int): Boolean {
        if (command == Player.COMMAND_SEEK_TO_NEXT ||
            command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ||
            command == Player.COMMAND_SEEK_TO_PREVIOUS ||
            command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        ) return true
        return super.isCommandAvailable(command)
    }

    private fun interceptBtClickIfApplicable(): Boolean {
        if (RadioCommander.isCarModeActive(context)) return false
        val callerPkg = sessionProvider()?.controllerForCurrentRequest?.packageName.orEmpty()
        if (callerPkg == context.packageName ||
            callerPkg.contains("systemui", ignoreCase = true) ||
            callerPkg.contains("gearhead", ignoreCase = true) ||
            callerPkg.contains("car", ignoreCase = true)
        ) {
            return false
        }
        if (callerPkg.contains("bluetooth", ignoreCase = true) && RadioCommander.hasBluetoothHeadsetConnected(context)) {
            RadioCommander.notifyBtVoiceSessionStarting(context)
            JoiAssistant.triggerHeadsetTouchListen(context)
            return true
        }
        return false
    }

    override fun play() {
        if (interceptBtClickIfApplicable()) return
        super.play()
    }

    override fun pause() {
        if (interceptBtClickIfApplicable()) return
        super.pause()
    }

    override fun seekToNext() {
        RadioCommander.next(context)
    }

    override fun seekToNextMediaItem() {
        RadioCommander.next(context)
    }

    override fun seekToPrevious() {
        RadioCommander.previous(context)
    }

    override fun seekToPreviousMediaItem() {
        RadioCommander.previous(context)
    }
}

// ============================================================================
// RADIOCOMMANDER — CENTRALNY SILNIK AUDIO, BLUETOOTH A2DP, BUFOR LEŚNY, ICY
// ============================================================================

@OptIn(UnstableApi::class)
object RadioCommander {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newCachedThreadPool()

    @Volatile var player: ExoPlayer? = null
        private set

    @Volatile var currentTitle: String = "Gotowy do odbioru"
        private set
    @Volatile var currentSubtitle: String = "Wybierz stację lub podcast"
        private set
    @Volatile var currentStationOrPodcast: String = ""
        private set
    @Volatile var currentDescription: String = ""
        private set
    @Volatile var currentArtworkUrl: String = ""
        private set
    @Volatile var currentAudioUrl: String = ""
        private set
    @Volatile var currentLiveTrack: String = ""
        private set
    @Volatile var isPodcastMode: Boolean = false
        private set

    val recentLiveTracks = CopyOnWriteArrayList<String>()

    private var wasPlayingBeforeBtVoice = false
    private var waitingForNetworkRecovery = AtomicBoolean(false)
    private var networkCallbackRegistered = false
    private var playbackSpeed: Float = 1.0f
    private var sleepTimerDeadlineMs: Long = 0L

    private val progressSaveRunnable = object : Runnable {
        override fun run() {
            saveCurrentPodcastPositionIfNeeded()
            checkSleepTimerTick()
            mainHandler.postDelayed(this, 5000L)
        }
    }

    val isPlaying: Boolean
        get() = player?.isPlaying == true

    fun init(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (player != null) return
        mainHandler.post {
            if (player == null) buildPlayerOnMain(appCtx)
        }
    }

    fun ensurePlayerSync(ctx: Context): ExoPlayer {
        player?.let { return it }
        return buildPlayerOnMain(ctx.applicationContext)
    }

    private fun buildPlayerOnMain(appCtx: Context): ExoPlayer {
        player?.let { return it }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("MajsterRadio/2.0 (Android; ExoPlayer)")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 180_000, 2_000, 4_500)
            .setBackBuffer(90_000, true)
            .build()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.CONTENT_TYPE_MUSIC)
            .build()

        val exo = ExoPlayer.Builder(appCtx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .build().apply {
                setAudioAttributes(java.lang.Object().let {
                    androidx.media3.common.AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build()
                }, true)
                setHandleAudioBecomingNoisy(true)
                addListener(object : Player.Listener {
                    override fun onMetadata(metadata: Metadata) {
                        for (i in 0 until metadata.length()) {
                            val entry = metadata.get(i)
                            if (entry is IcyInfo) {
                                val rawTitle = entry.title?.trim().orEmpty()
                                if (rawTitle.isNotBlank() && !isPodcastMode && rawTitle != currentLiveTrack) {
                                    currentLiveTrack = rawTitle
                                    val stamp = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()) + "  " + rawTitle
                                    recentLiveTracks.add(0, stamp)
                                    while (recentLiveTracks.size > 12) recentLiveTracks.removeAt(recentLiveTracks.size - 1)
                                    refreshActiveMediaItemMetadata(appCtx)
                                }
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (!hasActiveInternet(appCtx)) {
                            waitingForNetworkRecovery.set(true)
                            currentSubtitle = "Brak zasięgu — wznowię po powrocie sieci..."
                        }
                    }
                })
            }
        player = exo
        registerForestNetworkRecovery(appCtx)
        mainHandler.removeCallbacks(progressSaveRunnable)
        mainHandler.postDelayed(progressSaveRunnable, 5000L)
        promotePlaybackService(appCtx)
        return exo
    }

    private fun promotePlaybackService(ctx: Context) {
        try {
            val intent = Intent(ctx, PlaybackService::class.java)
            ctx.startService(intent)
        } catch (_: Throwable) {
        }
    }

    private fun registerForestNetworkRecovery(appCtx: Context) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (waitingForNetworkRecovery.getAndSet(false)) {
                        mainHandler.postDelayed({
                            val exo = player ?: return@postDelayed
                            if (isPodcastMode && currentAudioUrl.isNotBlank()) {
                                val pos = PodcastHistoryStore.getProgressForUrl(appCtx, currentAudioUrl)?.positionMs ?: exo.currentPosition
                                exo.seekTo(max(0L, pos))
                            }
                            exo.prepare()
                            exo.play()
                        }, 900L)
                    }
                }
            })
        } catch (_: Throwable) {
        }
    }

    private fun hasActiveInternet(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }

    fun isCarModeActive(ctx: Context): Boolean {
        return try {
            val uiMode = ctx.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
            uiMode.currentModeType == Configuration.UI_MODE_TYPE_CAR
        } catch (_: Throwable) {
            false
        }
    }

    fun hasBluetoothHeadsetConnected(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun hasAnyHeadphonesConnected(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun setAudioDucked(ducked: Boolean) {
        mainHandler.post {
            player?.volume = if (ducked) 0.14f else 1.0f
        }
    }

    fun notifyBtVoiceSessionStarting(ctx: Context) {
        init(ctx)
        mainHandler.post {
            val exo = player ?: return@post
            wasPlayingBeforeBtVoice = exo.isPlaying || exo.playWhenReady
            saveCurrentPodcastPositionIfNeeded(ctx)
            exo.pause()
        }
    }

    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context, shouldResume: Boolean = true) {
        val appCtx = ctx.applicationContext
        ioPool.execute {
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoOn) {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                }
                am.mode = AudioManager.MODE_NORMAL
            } catch (_: Throwable) {
            }
            var waited = 0L
            var a2dpDev: AudioDeviceInfo? = null
            while (waited < 900L) {
                a2dpDev = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }
                @Suppress("DEPRECATION")
                if (a2dpDev != null && !am.isBluetoothScoOn) break
                try { Thread.sleep(90L) } catch (_: Throwable) {}
                waited += 90L
            }
            val targetDevice = a2dpDev
            mainHandler.post {
                val exo = player ?: return@post
                exo.volume = 1.0f
                if (targetDevice != null) {
                    exo.setPreferredAudioDevice(targetDevice)
                }
                if (shouldResume && wasPlayingBeforeBtVoice) {
                    exo.pause()
                    mainHandler.postDelayed({
                        if (targetDevice != null) exo.setPreferredAudioDevice(targetDevice)
                        exo.play()
                    }, 120L)
                }
                wasPlayingBeforeBtVoice = false
            }
        }
    }

    fun buildPlayableMediaItem(
        ctx: Context,
        mediaId: String,
        streamUrl: String,
        title: String,
        subtitle: String,
        stationOrPodcast: String,
        isPodcast: Boolean,
        artworkUrl: String = "",
        description: String = "",
        shortDesc: String = "",
        pubDate: String = "",
        durationMs: Long = 0L
    ): MediaItem {
        val isFav = if (isPodcast) FavoritesAndRecentsStore.isFavoritePodcast(ctx, stationOrPodcast)
        else FavoritesAndRecentsStore.isFavoriteRadio(ctx, stationOrPodcast)

        val extras = Bundle().apply {
            putString("ep_desc", description)
            putString("ep_short_desc", shortDesc.ifBlank { makeShortSummary(description) })
            putString("ep_date", pubDate)
            putString("ep_dur_label", formatDurationPolish(durationMs / 1000L))
            putLong("ep_dur_ms", durationMs)
            putString("artwork_hd_url", artworkUrl)
            putBoolean("is_favorite", isFav)
            putBoolean("is_podcast", isPodcast)
            putString("live_icy_title", if (isPodcast) "" else currentLiveTrack)
            putString("live_icy_history", if (isPodcast) "" else recentLiveTracks.joinToString("\n"))
            putString("stream_url_direct", streamUrl)
            putString("station_or_podcast", stationOrPodcast)
        }
        val artBytes = OnlineArtworkCache.getCompactCoverBytes(ctx, artworkUrl)
            ?: CarArtGenerator.getBrandLogoBytes(stationOrPodcast.ifBlank { title }, isPodcast)

        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(stationOrPodcast)
            .setSubtitle(subtitle)
            .setStation(stationOrPodcast)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setExtras(extras)

        if (artworkUrl.startsWith("http")) {
            metaBuilder.setArtworkUri(Uri.parse(artworkUrl))
        }

        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(streamUrl)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse(streamUrl)).build())
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    private fun refreshActiveMediaItemMetadata(ctx: Context) {
        mainHandler.post {
            val exo = player ?: return@post
            val cur = exo.currentMediaItem ?: return@post
            val newExtras = Bundle(cur.mediaMetadata.extras ?: Bundle()).apply {
                putString("live_icy_title", currentLiveTrack)
                putString("live_icy_history", recentLiveTracks.joinToString("\n"))
            }
            val updatedMeta = cur.mediaMetadata.buildUpon()
                .setSubtitle(currentLiveTrack.ifBlank { currentSubtitle })
                .setExtras(newExtras)
                .build()
            exo.replaceMediaItem(exo.currentMediaItemIndex, cur.buildUpon().setMediaMetadata(updatedMeta).build())
        }
    }

    fun playRadioPreset(ctx: Context, preset: RadioPreset) {
        playOnlineStation(ctx, FavoritesAndRecentsStore.presetToOnlineStation(preset))
    }

    fun playOnlineStation(ctx: Context, station: OnlineRadioStation) {
        val appCtx = ctx.applicationContext
        init(appCtx)
        ioPool.execute {
            var url = station.streamUrl
            var fav = station.faviconUrl
            if (url.isBlank()) {
                val found = OnlineCatalogRepository.searchOnlineRadios(station.name, 5).firstOrNull()
                if (found != null) {
                    url = found.streamUrl
                    if (fav.isBlank()) fav = found.faviconUrl
                }
            }
            if (url.isBlank()) return@execute
            val resolvedStation = station.copy(streamUrl = url, faviconUrl = fav)
            FavoritesAndRecentsStore.recordRecentRadio(appCtx, resolvedStation)

            isPodcastMode = false
            currentTitle = resolvedStation.name
            currentSubtitle = resolvedStation.subtitle.ifBlank { "Polska • Na żywo" }
            currentStationOrPodcast = resolvedStation.name
            currentDescription = "Transmisja na żywo • ${resolvedStation.subtitle}"
            currentArtworkUrl = resolvedStation.faviconUrl
            currentAudioUrl = url
            currentLiveTrack = ""
            recentLiveTracks.clear()

            val mediaItem = buildPlayableMediaItem(
                ctx = appCtx,
                mediaId = "online_radio:" + encodePipe(resolvedStation.name, url, fav, resolvedStation.subtitle),
                streamUrl = url,
                title = resolvedStation.name,
                subtitle = currentSubtitle,
                stationOrPodcast = resolvedStation.name,
                isPodcast = false,
                artworkUrl = fav,
                description = currentDescription
            )
            mainHandler.post {
                val exo = ensurePlayerSync(appCtx)
                exo.playbackParameters = PlaybackParameters(1.0f)
                exo.setMediaItem(mediaItem)
                exo.prepare()
                exo.play()
                promotePlaybackService(appCtx)
            }
        }
    }

    fun searchAndPlayOnlineRadio(ctx: Context, query: String, onResult: ((Boolean, String) -> Unit)? = null) {
        val appCtx = ctx.applicationContext
        val normQ = normalizePl(query)
        val localMatch = Catalog.radios.firstOrNull { p ->
            normalizePl(p.name) == normQ || p.keywords.any { normalizePl(it) == normQ }
        }
        if (localMatch != null) {
            playRadioPreset(appCtx, localMatch)
            onResult?.invoke(true, localMatch.name)
            return
        }
        ioPool.execute {
            val hit = OnlineCatalogRepository.searchOnlineRadios(query, 10).firstOrNull()
            if (hit != null) {
                playOnlineStation(appCtx, hit)
                onResult?.invoke(true, hit.name)
            } else {
                onResult?.invoke(false, "")
            }
        }
    }

    fun fetchPodcastEpisodes(ctx: Context, preset: PodcastPreset): List<EpisodeItem> {
        for (rss in preset.rssUrls) {
            val eps = OnlineCatalogRepository.fetchEpisodesFromRss(rss, preset.name)
            if (eps.isNotEmpty()) return eps
        }
        val (resolvedFeed, artHd) = OnlineCatalogRepository.resolveFeedUrlIfMissing(preset.itunesQuery.ifBlank { preset.name })
        if (resolvedFeed.isNotBlank()) {
            return OnlineCatalogRepository.fetchEpisodesFromRss(resolvedFeed, preset.name, artHd)
        }
        return emptyList()
    }

    fun fetchEpisodesByFeedOrQuery(ctx: Context, showName: String, feedUrl: String, itunesId: String = "", artUrl: String = ""): List<EpisodeItem> {
        if (feedUrl.startsWith("http")) {
            val eps = OnlineCatalogRepository.fetchEpisodesFromRss(feedUrl, showName, artUrl)
            if (eps.isNotEmpty()) return eps
        }
        val (resolvedFeed, resolvedArt) = OnlineCatalogRepository.resolveFeedUrlIfMissing(showName, itunesId)
        if (resolvedFeed.isNotBlank()) {
            return OnlineCatalogRepository.fetchEpisodesFromRss(resolvedFeed, showName, resolvedArt.ifBlank { artUrl })
        }
        return emptyList()
    }

    fun playPodcastEpisode(ctx: Context, podcastName: String, ep: EpisodeItem, startPositionMs: Long = -1L) {
        val appCtx = ctx.applicationContext
        init(appCtx)
        ioPool.execute {
            val resumeMs = if (startPositionMs >= 0L) startPositionMs
            else (PodcastHistoryStore.getProgressForUrl(appCtx, ep.audioUrl)?.positionMs ?: 0L)

            isPodcastMode = true
            currentTitle = ep.title
            currentSubtitle = podcastName
            currentStationOrPodcast = podcastName
            currentDescription = ep.description.ifBlank { ep.shortDescription }
            currentArtworkUrl = ep.imageUrl
            currentAudioUrl = ep.audioUrl
            currentLiveTrack = ""

            val durMs = ep.durationSec * 1000L
            PodcastHistoryStore.saveProgress(
                ctx = appCtx,
                podcastName = podcastName,
                episodeTitle = ep.title,
                audioUrl = ep.audioUrl,
                positionMs = resumeMs,
                durationMs = durMs,
                pubDate = ep.pubDate,
                description = currentDescription,
                imageUrl = ep.imageUrl
            )

            val mediaItem = buildPlayableMediaItem(
                ctx = appCtx,
                mediaId = "pod_ep:" + encodePipe(podcastName, ep.title, ep.audioUrl, ep.imageUrl),
                streamUrl = ep.audioUrl,
                title = ep.title,
                subtitle = podcastName,
                stationOrPodcast = podcastName,
                isPodcast = true,
                artworkUrl = ep.imageUrl,
                description = currentDescription,
                shortDesc = ep.shortDescription,
                pubDate = ep.pubDate,
                durationMs = durMs
            )

            mainHandler.post {
                val exo = ensurePlayerSync(appCtx)
                exo.playbackParameters = PlaybackParameters(playbackSpeed)
                exo.setMediaItem(mediaItem, max(0L, resumeMs))
                exo.prepare()
                exo.play()
                promotePlaybackService(appCtx)
            }
        }
    }

    fun resumeLastPodcast(ctx: Context): Boolean {
        val saved = PodcastHistoryStore.getLastPlayed(ctx) ?: return false
        playPodcastEpisode(
            ctx = ctx,
            podcastName = saved.podcastName,
            ep = EpisodeItem(
                title = saved.episodeTitle,
                audioUrl = saved.audioUrl,
                pubDate = saved.pubDate,
                podcastName = saved.podcastName,
                description = saved.description,
                shortDescription = makeShortSummary(saved.description),
                durationSec = saved.durationMs / 1000L,
                durationLabel = formatDurationPolish(saved.durationMs / 1000L),
                imageUrl = saved.imageUrl
            ),
            startPositionMs = saved.positionMs
        )
        return true
    }

    fun togglePlayPause(ctx: Context) {
        init(ctx)
        mainHandler.post {
            val exo = ensurePlayerSync(ctx)
            if (exo.isPlaying) {
                saveCurrentPodcastPositionIfNeeded(ctx)
                exo.pause()
            } else {
                if (exo.mediaItemCount == 0) {
                    if (!resumeLastPodcast(ctx)) playRadioPreset(ctx, Catalog.radios.first())
                } else {
                    exo.play()
                }
            }
        }
    }

    fun pause(ctx: Context) {
        mainHandler.post {
            saveCurrentPodcastPositionIfNeeded(ctx)
            player?.pause()
        }
    }

    fun resume(ctx: Context) {
        mainHandler.post {
            val exo = ensurePlayerSync(ctx)
            if (exo.mediaItemCount == 0) {
                if (!resumeLastPodcast(ctx)) playRadioPreset(ctx, Catalog.radios.first())
            } else {
                exo.play()
            }
        }
    }

    fun stop(ctx: Context) {
        mainHandler.post {
            saveCurrentPodcastPositionIfNeeded(ctx)
            player?.stop()
        }
    }

    fun seekRelativeMs(deltaMs: Long) {
        mainHandler.post {
            val exo = player ?: return@post
            val dur = exo.duration
            val target = max(0L, exo.currentPosition + deltaMs)
            exo.seekTo(if (dur > 0L && dur != C.TIME_UNSET) min(dur, target) else target)
        }
    }

    fun seekToMs(posMs: Long) {
        mainHandler.post {
            player?.seekTo(max(0L, posMs))
        }
    }

    fun jumpToRadioLiveEdge() {
        mainHandler.post {
            val exo = player ?: return@post
            if (!isPodcastMode) {
                if (exo.isCurrentMediaItemLive) exo.seekToDefaultPosition()
                else {
                    val d = exo.duration
                    if (d > 0L && d != C.TIME_UNSET) exo.seekTo(d)
                }
                exo.play()
            }
        }
    }

    fun next(ctx: Context) {
        if (isPodcastMode) {
            seekRelativeMs(30_000L)
        } else {
            val favs = FavoritesAndRecentsStore.getFavoriteRadios(ctx)
            val pool = if (favs.isNotEmpty()) favs else Catalog.radios.map { FavoritesAndRecentsStore.presetToOnlineStation(it) }
            val curNorm = normalizePl(currentStationOrPodcast)
            val idx = pool.indexOfFirst { normalizePl(it.name) == curNorm }
            val nextStation = pool.get((idx + 1).mod(pool.size))
            playOnlineStation(ctx, nextStation)
        }
    }

    fun previous(ctx: Context) {
        if (isPodcastMode) {
            seekRelativeMs(-15_000L)
        } else {
            val favs = FavoritesAndRecentsStore.getFavoriteRadios(ctx)
            val pool = if (favs.isNotEmpty()) favs else Catalog.radios.map { FavoritesAndRecentsStore.presetToOnlineStation(it) }
            val curNorm = normalizePl(currentStationOrPodcast)
            val idx = pool.indexOfFirst { normalizePl(it.name) == curNorm }
            val prevIdx = if (idx <= 0) pool.size - 1 else idx - 1
            playOnlineStation(ctx, pool.get(prevIdx))
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.75f, 2.25f)
        playbackSpeed = clamped
        mainHandler.post {
            if (isPodcastMode) player?.playbackParameters = PlaybackParameters(clamped)
        }
    }

    fun getPlaybackSpeed(): Float = playbackSpeed

    fun setSleepTimerMinutes(minutes: Int) {
        sleepTimerDeadlineMs = if (minutes <= 0) 0L else System.currentTimeMillis() + minutes * 60_000L
    }

    fun getSleepTimerRemainingMinutes(): Int {
        if (sleepTimerDeadlineMs <= 0L) return 0
        val rem = sleepTimerDeadlineMs - System.currentTimeMillis()
        return if (rem <= 0L) 0 else ((rem + 59_999L) / 60_000L).toInt()
    }

    private fun checkSleepTimerTick() {
        if (sleepTimerDeadlineMs > 0L && System.currentTimeMillis() >= sleepTimerDeadlineMs) {
            sleepTimerDeadlineMs = 0L
            player?.pause()
        }
    }

    fun adjustVolumeStep(ctx: Context, deltaSteps: Int) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val dir = if (deltaSteps >= 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        repeat(kotlin.math.abs(deltaSteps).coerceAtMost(6)) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
        }
    }

    fun setVolumePercent(ctx: Context, percent: Int) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = ((percent.coerceIn(0, 100) / 100f) * maxVol).toInt()
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
    }

    private fun saveCurrentPodcastPositionIfNeeded(ctx: Context? = null) {
        val exo = player ?: return
        if (!isPodcastMode || currentAudioUrl.isBlank()) return
        val pos = exo.currentPosition
        val dur = if (exo.duration > 0L && exo.duration != C.TIME_UNSET) exo.duration else 0L
        val appCtx = ctx?.applicationContext ?: return
        if (pos > 2000L) {
            PodcastHistoryStore.saveProgress(
                ctx = appCtx,
                podcastName = currentStationOrPodcast,
                episodeTitle = currentTitle,
                audioUrl = currentAudioUrl,
                positionMs = pos,
                durationMs = dur,
                description = currentDescription,
                imageUrl = currentArtworkUrl
            )
        }
    }

    fun encodePipe(vararg parts: String): String =
        parts.joinToString("|") { URLEncoder.encode(it, "UTF-8") }

    fun decodePipe(encoded: String): List<String> =
        encoded.split('|').map {
            try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Throwable) { it }
        }
}

// ============================================================================
// PLAYBACKSERVICE — ANDROID AUTO + MEDIALIBRARYSERVICE + LUPKA + ULUBIONE
// ============================================================================

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {

    companion object {
        const val ROOT_ID = "ROOT"
        const val TAB_FAV_RADIOS = "TAB_FAV_RADIOS"
        const val TAB_RECENT_RADIOS = "TAB_RECENT_RADIOS"
        const val TAB_ALL_RADIOS = "TAB_ALL_RADIOS"
        const val TAB_PODCASTS_ROOT = "TAB_PODCASTS_ROOT"

        const val POD_FAVORITES = "POD_FAVORITES"
        const val POD_RECENT = "POD_RECENT"
        const val POD_CATALOG = "POD_CATALOG"

        const val CMD_TOGGLE_FAVORITE = "ACTION_TOGGLE_FAVORITE"
        const val CMD_SET_SPEED = "ACTION_SET_SPEED"
        const val CMD_SET_SLEEP_TIMER = "ACTION_SET_SLEEP_TIMER"
        const val CMD_JUMP_LIVE = "ACTION_JUMP_LIVE"

        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val EXTRA_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val EXTRA_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val EXTRA_GROUP_TITLE = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        private const val STYLE_LIST = 1
        private const val STYLE_GRID = 2
    }

    private var mediaLibrarySession: MediaLibrarySession? = null
    private val bgExecutor = Executors.newCachedThreadPool()
    private val searchCache = ConcurrentHashMap<String, List<MediaItem>>()
    private var lastBtMediaKeyDownMs = 0L

    override fun onCreate() {
        super.onCreate()
        val exo = RadioCommander.ensurePlayerSync(this)
        val forwarding = MajsterAutoForwardingPlayer(this, exo) { mediaLibrarySession }
        val sessionActivityPi = packageManager?.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        val sessionBuilder = MediaLibrarySession.Builder(this, forwarding, LibraryCallback())
        if (sessionActivityPi != null) sessionBuilder.setSessionActivity(sessionActivityPi)
        mediaLibrarySession = sessionBuilder.build()
        updateFavoriteCustomLayout()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaLibrarySession

    override fun onDestroy() {
        mediaLibrarySession?.release()
        mediaLibrarySession = null
        super.onDestroy()
    }

    private fun updateFavoriteCustomLayout() {
        val session = mediaLibrarySession ?: return
        val name = RadioCommander.currentStationOrPodcast
        val isFav = if (RadioCommander.isPodcastMode) FavoritesAndRecentsStore.isFavoritePodcast(this, name)
        else FavoritesAndRecentsStore.isFavoriteRadio(this, name)

        val starBtn = CommandButton.Builder()
            .setDisplayName(if (isFav) "Usuń z Ulubionych" else "Dodaj do Ulubionych")
            .setIconResId(if (isFav) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off)
            .setSessionCommand(SessionCommand(CMD_TOGGLE_FAVORITE, Bundle.EMPTY))
            .build()
        session.setCustomLayout(ImmutableList.of(starBtn))
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val base = super.onConnect(session, controller)
            val sessionCmds = base.availableSessionCommands.buildUpon()
                .add(SessionCommand(CMD_TOGGLE_FAVORITE, Bundle.EMPTY))
                .add(SessionCommand(CMD_SET_SPEED, Bundle.EMPTY))
                .add(SessionCommand(CMD_SET_SLEEP_TIMER, Bundle.EMPTY))
                .add(SessionCommand(CMD_JUMP_LIVE, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCmds)
                .setAvailablePlayerCommands(base.availablePlayerCommands)
                .build()
        }

        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent
        ): Boolean {
            val ke: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
            }
            if (ke != null &&
                !RadioCommander.isCarModeActive(this@PlaybackService) &&
                RadioCommander.hasBluetoothHeadsetConnected(this@PlaybackService)
            ) {
                val code = ke.keyCode
                if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    code == KeyEvent.KEYCODE_MEDIA_PLAY ||
                    code == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                    code == KeyEvent.KEYCODE_HEADSETHOOK
                ) {
                    if (ke.action == KeyEvent.ACTION_DOWN && ke.repeatCount == 0) {
                        val now = System.currentTimeMillis()
                        if (now - lastBtMediaKeyDownMs > 450L) {
                            lastBtMediaKeyDownMs = now
                            RadioCommander.notifyBtVoiceSessionStarting(this@PlaybackService)
                            JoiAssistant.triggerHeadsetTouchListen(this@PlaybackService)
                        }
                    }
                    return true
                }
            }
            return super.onMediaButtonEvent(session, controllerInfo, intent)
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_TOGGLE_FAVORITE -> {
                    val targetType = args.getString("target_type").orEmpty()
                    val targetName = args.getString("target_name").orEmpty()
                    if (targetType == "radio" && targetName.isNotBlank()) {
                        FavoritesAndRecentsStore.toggleFavoriteRadio(
                            this@PlaybackService,
                            OnlineRadioStation(
                                id = "fav_" + targetName.hashCode(),
                                name = targetName,
                                streamUrl = args.getString("stream_url").orEmpty(),
                                faviconUrl = args.getString("artwork_url").orEmpty(),
                                subtitle = args.getString("subtitle", "Polska • Live")
                            )
                        )
                    } else if (targetType == "podcast" && targetName.isNotBlank()) {
                        FavoritesAndRecentsStore.toggleFavoritePodcast(
                            this@PlaybackService,
                            OnlinePodcastShow(
                                id = args.getString("itunes_id").orEmpty().ifBlank { "favp_" + targetName.hashCode() },
                                name = targetName,
                                artist = args.getString("subtitle").orEmpty(),
                                feedUrl = args.getString("feed_url").orEmpty(),
                                artworkUrlHd = args.getString("artwork_url").orEmpty()
                            )
                        )
                    } else if (RadioCommander.currentStationOrPodcast.isNotBlank()) {
                        if (RadioCommander.isPodcastMode) {
                            FavoritesAndRecentsStore.toggleFavoritePodcast(
                                this@PlaybackService,
                                OnlinePodcastShow(
                                    id = "cur_" + RadioCommander.currentStationOrPodcast.hashCode(),
                                    name = RadioCommander.currentStationOrPodcast,
                                    artist = "Podcast",
                                    feedUrl = "",
                                    artworkUrlHd = RadioCommander.currentArtworkUrl
                                )
                            )
                        } else {
                            FavoritesAndRecentsStore.toggleFavoriteRadio(
                                this@PlaybackService,
                                OnlineRadioStation(
                                    id = "cur_" + RadioCommander.currentStationOrPodcast.hashCode(),
                                    name = RadioCommander.currentStationOrPodcast,
                                    streamUrl = RadioCommander.currentAudioUrl,
                                    faviconUrl = RadioCommander.currentArtworkUrl,
                                    subtitle = RadioCommander.currentSubtitle
                                )
                            )
                        }
                    }
                    updateFavoriteCustomLayout()
                    mediaLibrarySession?.notifyChildrenChanged(TAB_FAV_RADIOS, Int.MAX_VALUE, null)
                    mediaLibrarySession?.notifyChildrenChanged(POD_FAVORITES, Int.MAX_VALUE, null)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                CMD_SET_SPEED -> {
                    RadioCommander.setPlaybackSpeed(args.getFloat("speed", 1.0f))
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                CMD_SET_SLEEP_TIMER -> {
                    RadioCommander.setSleepTimerMinutes(args.getInt("minutes", 0))
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                CMD_JUMP_LIVE -> {
                    RadioCommander.jumpToRadioLiveEdge()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val rootExtras = Bundle().apply {
                putBoolean(EXTRA_SEARCH_SUPPORTED, true)
                putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST)
                putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
            }
            val rootParams = LibraryParams.Builder().setExtras(rootExtras).build()
            val rootItem = MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("MajsterRadio")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .build()
                )
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(rootItem, rootParams))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            bgExecutor.execute {
                try {
                    val items = buildChildrenSync(parentId)
                    future.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                } catch (_: Throwable) {
                    future.set(LibraryResult.ofItemList(ImmutableList.of(), params))
                }
            }
            return future
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            val future = SettableFuture.create<LibraryResult<Void>>()
            bgExecutor.execute {
                val results = runCombinedSearchSync(query)
                searchCache.put(query.trim().lowercase(Locale.ROOT), results)
                session.notifySearchResultChanged(browser, query, results.size, params)
                future.set(LibraryResult.ofVoid(params))
            }
            return future
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            bgExecutor.execute {
                val key = query.trim().lowercase(Locale.ROOT)
                val cached = searchCache.get(key) ?: runCombinedSearchSync(query).also { searchCache.put(key, it) }
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(cached), params))
            }
            return future
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            bgExecutor.execute {
                val first = mediaItems.firstOrNull()
                if (first == null) {
                    future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                    return@execute
                }
                val resolvedPair = resolveMediaItemForPlayback(first, startPositionMs)
                updateFavoriteCustomLayout()
                future.set(MediaSession.MediaItemsWithStartPosition(listOf(resolvedPair.first), 0, resolvedPair.second))
            }
            return future
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val future = SettableFuture.create<MutableList<MediaItem>>()
            bgExecutor.execute {
                val out = mediaItems.map { resolveMediaItemForPlayback(it, 0L).first }.toMutableList()
                future.set(out)
            }
            return future
        }
    }

    private fun buildChildrenSync(parentId: String): List<MediaItem> {
        return when {
            parentId == ROOT_ID -> listOf(
                makeFolderItem(TAB_FAV_RADIOS, "Ulubione", "Ulubione stacje", "FAV", STYLE_GRID, STYLE_GRID),
                makeFolderItem(TAB_RECENT_RADIOS, "Ostatnio", "Ostatnio słuchane radia", "RECENT", STYLE_LIST, STYLE_LIST),
                makeFolderItem(TAB_ALL_RADIOS, "Radio", "Katalog polskich stacji", "RADIO", STYLE_LIST, STYLE_LIST),
                makeFolderItem(TAB_PODCASTS_ROOT, "Podcasty", "Ulubione, Ostatnio i Katalog", "PODCAST", STYLE_LIST, STYLE_LIST)
            )
            parentId == TAB_FAV_RADIOS -> FavoritesAndRecentsStore.getFavoriteRadios(this).map { toRadioMediaItem(it) }
            parentId == TAB_RECENT_RADIOS -> FavoritesAndRecentsStore.getRecentRadios(this).map { toRadioMediaItem(it) }
            parentId == TAB_ALL_RADIOS -> {
                val folders = OnlineCatalogRepository.radioCategories.map { cat ->
                    makeFolderItem("rad_cat:" + cat.id, cat.title, "Kategoria stacji", "RADIO", STYLE_LIST, STYLE_LIST, "Kategorie Radia")
                }
                val starter = Catalog.radios.sortedBy { it.name }.map {
                    toRadioMediaItem(FavoritesAndRecentsStore.presetToOnlineStation(it), "Szybki wybór A–Z")
                }
                folders + starter
            }
            parentId.startsWith("rad_cat:") -> {
                val catId = parentId.removePrefix("rad_cat:")
                OnlineCatalogRepository.getRadiosByCategory(this, catId).map { toRadioMediaItem(it) }
            }
            parentId == TAB_PODCASTS_ROOT -> listOf(
                makeFolderItem(POD_FAVORITES, "Ulubione", "Twoje ulubione podcasty", "FAV", STYLE_GRID, STYLE_LIST),
                makeFolderItem(POD_RECENT, "Ostatnio", "Wznów słuchane odcinki", "RECENT", STYLE_LIST, STYLE_LIST),
                makeFolderItem(POD_CATALOG, "Katalog", "Top Polska i kategorie tematyczne", "CATALOG", STYLE_LIST, STYLE_LIST)
            )
            parentId == POD_FAVORITES -> FavoritesAndRecentsStore.getFavoritePodcasts(this).map { toPodcastShowItem(it) }
            parentId == POD_RECENT -> PodcastHistoryStore.getRecentList(this, 25).map { saved ->
                val minResume = saved.positionMs / 60_000L
                val sub = "${saved.podcastName} • ↺ od $minResume min"
                val item = RadioCommander.buildPlayableMediaItem(
                    ctx = this,
                    mediaId = "pod_ep:" + RadioCommander.encodePipe(saved.podcastName, saved.episodeTitle, saved.audioUrl, saved.imageUrl),
                    streamUrl = saved.audioUrl,
                    title = saved.episodeTitle,
                    subtitle = sub,
                    stationOrPodcast = saved.podcastName,
                    isPodcast = true,
                    artworkUrl = saved.imageUrl,
                    description = saved.description,
                    pubDate = saved.pubDate,
                    durationMs = saved.durationMs
                )
                val extras = Bundle(item.mediaMetadata.extras ?: Bundle()).apply { putLong("ep_resume_ms", saved.positionMs) }
                item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
            }
            parentId == POD_CATALOG -> {
                OnlineCatalogRepository.podcastCategories.map { cat ->
                    makeFolderItem("pod_cat:" + cat.id, cat.title, "Kategoria podcastów", "PODCAST", STYLE_GRID, STYLE_LIST, "Kategorie Podcastów")
                }
            }
            parentId.startsWith("pod_cat:") -> {
                val catId = parentId.removePrefix("pod_cat:")
                OnlineCatalogRepository.getPodcastsByCategory(this, catId).map { toPodcastShowItem(it) }
            }
            parentId.startsWith("pod_show:") -> {
                val parts = RadioCommander.decodePipe(parentId.removePrefix("pod_show:"))
                val name = parts.getOrNull(0).orEmpty()
                val feed = parts.getOrNull(1).orEmpty()
                val id = parts.getOrNull(2).orEmpty()
                val art = parts.getOrNull(3).orEmpty()
                val eps = RadioCommander.fetchEpisodesByFeedOrQuery(this, name, feed, id, art)
                eps.map { ep ->
                    val savedPos = PodcastHistoryStore.getProgressForUrl(this, ep.audioUrl)?.positionMs ?: 0L
                    val metaSub = buildString {
                        if (ep.pubDate.isNotBlank()) append(ep.pubDate)
                        if (ep.durationLabel.isNotBlank()) {
                            if (isNotEmpty()) append(" • ")
                            append(ep.durationLabel)
                        }
                        if (savedPos > 30_000L) append(" • ↺ od ${savedPos / 60_000L} min")
                    }
                    val base = RadioCommander.buildPlayableMediaItem(
                        ctx = this,
                        mediaId = "pod_ep:" + RadioCommander.encodePipe(name, ep.title, ep.audioUrl, ep.imageUrl.ifBlank { art }, ep.pubDate, ep.durationSec.toString()),
                        streamUrl = ep.audioUrl,
                        title = ep.title,
                        subtitle = metaSub.ifBlank { name },
                        stationOrPodcast = name,
                        isPodcast = true,
                        artworkUrl = ep.imageUrl.ifBlank { art },
                        description = ep.description,
                        shortDesc = ep.shortDescription,
                        pubDate = ep.pubDate,
                        durationMs = ep.durationSec * 1000L
                    )
                    val extras = Bundle(base.mediaMetadata.extras ?: Bundle()).apply { putLong("ep_resume_ms", savedPos) }
                    base.buildUpon().setMediaMetadata(base.mediaMetadata.buildUpon().setExtras(extras).build()).build()
                }
            }
            else -> emptyList()
        }
    }

    private fun runCombinedSearchSync(query: String): List<MediaItem> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val radios = OnlineCatalogRepository.searchOnlineRadios(q, 18).map { toRadioMediaItem(it, "Stacje radiowe") }
        val pods = OnlineCatalogRepository.searchOnlinePodcasts(q, 18).map { toPodcastShowItem(it, "Podcasty") }
        return radios + pods
    }

    private fun resolveMediaItemForPlayback(item: MediaItem, requestedStartMs: Long): Pair<MediaItem, Long> {
        val id = item.mediaId
        if (id.startsWith("online_radio:")) {
            val parts = RadioCommander.decodePipe(id.removePrefix("online_radio:"))
            val name = parts.getOrNull(0).orEmpty()
            var url = parts.getOrNull(1).orEmpty()
            val fav = parts.getOrNull(2).orEmpty()
            val sub = parts.getOrNull(3).orEmpty()
            if (url.isBlank()) {
                url = OnlineCatalogRepository.searchOnlineRadios(name, 3).firstOrNull()?.streamUrl.orEmpty()
            }
            val station = OnlineRadioStation("play_" + name.hashCode(), name, url, fav, sub.ifBlank { "Polska • Live" })
            FavoritesAndRecentsStore.recordRecentRadio(this, station)
            RadioCommander.playOnlineStation(this, station)
            return Pair(RadioCommander.buildPlayableMediaItem(this, id, url, name, station.subtitle, name, false, fav), 0L)
        }
        if (id.startsWith("pod_ep:")) {
            val parts = RadioCommander.decodePipe(id.removePrefix("pod_ep:"))
            val podName = parts.getOrNull(0).orEmpty()
            val epTitle = parts.getOrNull(1).orEmpty()
            val audioUrl = parts.getOrNull(2).orEmpty()
            val artUrl = parts.getOrNull(3).orEmpty()
            val pubDate = parts.getOrNull(4).orEmpty()
            val durSec = parts.getOrNull(5)?.toLongOrNull() ?: 0L
            val saved = PodcastHistoryStore.getProgressForUrl(this, audioUrl)
            val resumeMs = if (requestedStartMs > 0L) requestedStartMs else (saved?.positionMs ?: 0L)
            val ep = EpisodeItem(
                title = epTitle,
                audioUrl = audioUrl,
                pubDate = pubDate.ifBlank { saved?.pubDate.orEmpty() },
                podcastName = podName,
                description = saved?.description.orEmpty(),
                shortDescription = makeShortSummary(saved?.description.orEmpty()),
                durationSec = if (durSec > 0L) durSec else (saved?.durationMs ?: 0L) / 1000L,
                durationLabel = formatDurationPolish(if (durSec > 0L) durSec else (saved?.durationMs ?: 0L) / 1000L),
                imageUrl = artUrl.ifBlank { saved?.imageUrl.orEmpty() }
            )
            RadioCommander.playPodcastEpisode(this, podName, ep, resumeMs)
            val built = RadioCommander.buildPlayableMediaItem(this, id, audioUrl, epTitle, podName, podName, true, ep.imageUrl, ep.description, ep.shortDescription, ep.pubDate, ep.durationSec * 1000L)
            return Pair(built, resumeMs)
        }
        val directUri = item.localConfiguration?.uri?.toString()
            ?: item.requestMetadata.mediaUri?.toString()
            ?: item.mediaMetadata.extras?.getString("stream_url_direct").orEmpty()
        if (directUri.startsWith("http")) {
            val built = item.buildUpon().setUri(directUri).build()
            return Pair(built, max(0L, requestedStartMs))
        }
        val fallback = Catalog.radios.first()
        val fallbackStation = FavoritesAndRecentsStore.presetToOnlineStation(fallback)
        return Pair(RadioCommander.buildPlayableMediaItem(this, "online_radio:" + fallback.code, fallbackStation.streamUrl, fallback.name, fallback.subtitle, fallback.name, false), 0L)
    }

    private fun makeFolderItem(
        id: String,
        title: String,
        subtitle: String,
        iconKind: String,
        browsableStyle: Int,
        playableStyle: Int,
        groupTitle: String = ""
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_BROWSABLE_HINT, browsableStyle)
            putInt(EXTRA_PLAYABLE_HINT, playableStyle)
            if (groupTitle.isNotBlank()) putString(EXTRA_GROUP_TITLE, groupTitle)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setArtworkData(CarArtGenerator.getTabIconPng(iconKind), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    private fun toRadioMediaItem(st: OnlineRadioStation, groupTitle: String = ""): MediaItem {
        val id = "online_radio:" + RadioCommander.encodePipe(st.name, st.streamUrl, st.faviconUrl, st.subtitle)
        val item = RadioCommander.buildPlayableMediaItem(
            ctx = this,
            mediaId = id,
            streamUrl = st.streamUrl.ifBlank { "https://zt.cdn.eurozet.pl/zet-net.mp3" },
            title = st.name,
            subtitle = st.subtitle,
            stationOrPodcast = st.name,
            isPodcast = false,
            artworkUrl = st.faviconUrl,
            description = "Stacja radiowa na żywo • ${st.subtitle}"
        )
        if (groupTitle.isBlank()) return item
        val extras = Bundle(item.mediaMetadata.extras ?: Bundle()).apply { putString(EXTRA_GROUP_TITLE, groupTitle) }
        return item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
    }

    private fun toPodcastShowItem(show: OnlinePodcastShow, groupTitle: String = ""): MediaItem {
        val id = "pod_show:" + RadioCommander.encodePipe(show.name, show.feedUrl, show.id, show.artworkUrlHd)
        val isFav = FavoritesAndRecentsStore.isFavoritePodcast(this, show.name)
        val artBytes = OnlineArtworkCache.getCompactCoverBytes(this, show.artworkUrlHd)
            ?: CarArtGenerator.getBrandLogoBytes(show.name, true)
        val extras = Bundle().apply {
            putString("artwork_hd_url", show.artworkUrlHd)
            putString("feed_url", show.feedUrl)
            putString("itunes_id", show.id)
            putBoolean("is_favorite", isFav)
            putBoolean("is_podcast", true)
            putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
            if (groupTitle.isNotBlank()) putString(EXTRA_GROUP_TITLE, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(show.name)
            .setSubtitle(show.artist.ifBlank { show.primaryGenre })
            .setArtist(show.artist)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setExtras(extras)
            .apply { if (show.artworkUrlHd.startsWith("http")) setArtworkUri(Uri.parse(show.artworkUrlHd)) }
            .build()
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(meta).build()
    }
}

// ============================================================================
// VOICEGUARDSERVICE — NASŁUCH TŁA TRYBU NOIR (BEZ ZRYWANIA SŁUCHAWEK A2DP)
// ============================================================================

class VoiceGuardService : Service() {

    companion object {
        const val ACTION_STOP_GUARD = "pl.majsterradio.STOP_VOICE_GUARD"
        const val ACTION_GUARD_CHANGED = "pl.majsterradio.VOICE_GUARD_CHANGED"
        private const val CHANNEL_ID = "majster_voice_guard_ch"
        private const val NOTIF_ID = 42049

        @Volatile var isRunningFlag: Boolean = false
            private set

        fun start(ctx: Context) {
            ctx.getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("voice_guard_on", true).apply()
            val i = Intent(ctx, VoiceGuardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("voice_guard_on", false).apply()
            isRunningFlag = false
            ctx.stopService(Intent(ctx, VoiceGuardService::class.java))
            ctx.sendBroadcast(Intent(ACTION_GUARD_CHANGED).setPackage(ctx.packageName))
        }
    }

    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_GUARD) {
            stop(this)
            stopSelf()
            return START_NOT_STICKY
        }
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            try {
                startForeground(NOTIF_ID, notif, fgType)
            } catch (_: Throwable) {
                startForeground(NOTIF_ID, notif)
            }
        } else {
            startForeground(NOTIF_ID, notif)
        }
        if (running.compareAndSet(false, true)) {
            isRunningFlag = true
            acquirePartialWake()
            sendBroadcast(Intent(ACTION_GUARD_CHANGED).setPackage(packageName))
            startStandbyLoop()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        isRunningFlag = false
        workerThread?.interrupt()
        workerThread = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        sendBroadcast(Intent(ACTION_GUARD_CHANGED).setPackage(packageName))
        super.onDestroy()
    }

    private fun acquirePartialWake() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajsterRadio:VoiceGuard").apply {
                setReferenceCounted(false)
                acquire(4 * 3600_000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun startStandbyLoop() {
        workerThread = Thread({
            val sr = 16000
            val minBuf = max(AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 3200)
            var rec: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            var lastHeadsetMode: Boolean? = null
            val pcm = ShortArray(1600)
            var lastTriggerMs = 0L

            while (running.get() && !Thread.currentThread().isInterrupted) {
                try {
                    val headphonesOn = RadioCommander.hasAnyHeadphonesConnected(this@VoiceGuardService)
                    if (rec == null || lastHeadsetMode != headphonesOn) {
                        try { aec?.release() } catch (_: Throwable) {}
                        try { ns?.release() } catch (_: Throwable) {}
                        try { rec?.stop(); rec?.release() } catch (_: Throwable) {}
                        aec = null; ns = null

                        val audioSource = if (headphonesOn) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_RECOGNITION
                        rec = AudioRecord(audioSource, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
                        if (rec.state == AudioRecord.STATE_INITIALIZED) {
                            if (!headphonesOn && AcousticEchoCanceler.isAvailable()) {
                                aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                            }
                            if (NoiseSuppressor.isAvailable()) {
                                ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                            }
                            rec.startRecording()
                            lastHeadsetMode = headphonesOn
                        } else {
                            rec.release()
                            rec = null
                            Thread.sleep(1200L)
                            continue
                        }
                    }

                    val read = rec.read(pcm, 0, pcm.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val v = pcm.get(i).toDouble()
                            sumSq += v * v
                        }
                        val rms = sqrt(sumSq / read)
                        val now = System.currentTimeMillis()
                        if (rms > 3600.0 && now - lastTriggerMs > 6500L) {
                            lastTriggerMs = now
                            try { rec.stop(); rec.release() } catch (_: Throwable) {}
                            rec = null
                            Thread.sleep(250L)
                            JoiAssistant.triggerHeadsetTouchListen(this@VoiceGuardService)
                            Thread.sleep(5800L)
                        }
                    } else {
                        Thread.sleep(150L)
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                    try { Thread.sleep(800L) } catch (_: Throwable) { break }
                }
            }
            try { aec?.release() } catch (_: Throwable) {}
            try { ns?.release() } catch (_: Throwable) {}
            try { rec?.stop(); rec?.release() } catch (_: Throwable) {}
        }, "MajsterVoiceGuard").apply { isDaemon = true; start() }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "MajsterRadio Tryb Tła", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val stopPi = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceGuardService::class.java).setAction(ACTION_STOP_GUARD),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPi = packageManager?.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 2, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("K-2049 • Tryb Tła Aktywny")
            .setContentText("Czuwanie głosowe Joi działa przy wygaszonym ekranie")
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Wyłącz", stopPi)
            .build()
    }
}
