package pl.majsterradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.UiModeManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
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
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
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
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================================
// MODELE DANYCH (PEŁNE WARTOŚCI DOMYŚLNE DLA JOIASSISTANT ORAZ MAJSTERAPP)
// ============================================================================

data class RadioPreset(
    val name: String,
    val code: String = "",
    val badgeStyle: String = "DEFAULT",
    val badgeBgHex: String = "#1A222D",
    val badgeFgHex: String = "#FFFFFF",
    val subtitle: String = "NA ŻYWO",
    val subtitleHex: String = "#FF8C00",
    val searchQuery: String = "",
    val directUrls: List<String> = emptyList(),
    val keywords: List<String> = emptyList()
)

data class PodcastPreset(
    val name: String,
    val topLine: String = "",
    val botLine: String = "",
    val badgeBgStart: String = "#16222E",
    val badgeBgEnd: String = "#0B1118",
    val accentHex: String = "#FF8C00",
    val subtitle: String = "Podcast",
    val rssUrls: List<String> = emptyList(),
    val itunesQuery: String = "",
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
    val subtitle: String = "Polska • Na żywo",
    val genreLabel: String = "Radio FM / Online",
    val bitrateKbps: Int = 128
)

data class OnlinePodcastShow(
    val id: String,
    val name: String,
    val artist: String = "",
    val feedUrl: String = "",
    val artworkUrlHd: String = "",
    val primaryGenre: String = "Podcast"
)

data class CatalogCategoryDef(
    val id: String,
    val title: String
)

// ============================================================================
// FUNKCJE POMOCNICZE (BEZ NAWIASÓW KWADRATOWYCH I BEZ KONFLIKTÓW JVM)
// ============================================================================

fun JoiAssistant.normalizePl(input: String?): String = normPlInternal(input)

internal fun normPlInternal(input: String?): String {
    if (input.isNullOrBlank()) return ""
    val sb = StringBuilder(input.length)
    var prevSpace = true
    for (rawCh in input.lowercase(Locale.ROOT)) {
        val ch = when (rawCh) {
            'ą' -> 'a'
            'ć' -> 'c'
            'ę' -> 'e'
            'ł' -> 'l'
            'ń' -> 'n'
            'ó' -> 'o'
            'ś' -> 's'
            'ź', 'ż' -> 'z'
            else -> rawCh
        }
        if (ch.isLetterOrDigit()) {
            sb.append(ch)
            prevSpace = false
        } else if (!prevSpace) {
            sb.append(' ')
            prevSpace = true
        }
    }
    return sb.toString().trim()
}

fun formatDurationPolish(totalSeconds: Long): String {
    if (totalSeconds <= 0L) return ""
    val h = totalSeconds / 3600L
    val m = (totalSeconds % 3600L) / 60L
    val s = totalSeconds % 60L
    return when {
        h > 0L && m > 0L -> h.toString() + " godz. " + m.toString() + " min"
        h > 0L -> h.toString() + " godz."
        m > 0L -> m.toString() + " min"
        else -> s.toString() + " s"
    }
}

private fun parseItunesDurationToSec(raw: String?): Long {
    if (raw.isNullOrBlank()) return 0L
    val clean = raw.trim()
    clean.toLongOrNull()?.let { return max(0L, it) }
    val parts = clean.split(":")
    return try {
        when (parts.size) {
            3 -> (parts.get(0).toLong() * 3600L) + (parts.get(1).toLong() * 60L) + parts.get(2).toLong()
            2 -> (parts.get(0).toLong() * 60L) + parts.get(1).toLong()
            else -> 0L
        }
    } catch (_: Throwable) {
        0L
    }
}

private fun stripHtmlKeepParagraphs(rawHtml: String?): String {
    if (rawHtml.isNullOrBlank()) return ""
    val step1 = rawHtml
        .replace("<br>", "\n", ignoreCase = true)
        .replace("<br/>", "\n", ignoreCase = true)
        .replace("<br />", "\n", ignoreCase = true)
        .replace("</p>", "\n\n", ignoreCase = true)
        .replace("</li>", "\n", ignoreCase = true)
        .replace("<li>", "• ", ignoreCase = true)

    val noTags = StringBuilder(step1.length)
    var inTag = false
    for (ch in step1) {
        if (ch == '<') {
            inTag = true
        } else if (ch == '>') {
            inTag = false
        } else if (!inTag) {
            noTags.append(ch)
        }
    }

    val decoded = noTags.toString()
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#8211;", "–")
        .replace("&#8212;", "—")

    val lines = decoded.lines().map { line ->
        line.trim().replace(Regex("\\s+"), " ")
    }
    val out = StringBuilder()
    var blankCount = 0
    for (ln in lines) {
        if (ln.isEmpty()) {
            blankCount++
            if (blankCount <= 1 && out.isNotEmpty()) out.append("\n\n")
        } else {
            blankCount = 0
            if (out.isNotEmpty() && !out.endsWith("\n")) out.append("\n")
            out.append(ln)
        }
    }
    return out.toString().trim()
}

private fun makeShortSnippet(cleanDescription: String, maxChars: Int = 180): String {
    if (cleanDescription.isBlank()) return ""
    val singleLine = cleanDescription.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
    return if (singleLine.length <= maxChars) {
        singleLine
    } else {
        singleLine.substring(0, maxChars).trimEnd() + "…"
    }
}

private fun parseRssPubDate(raw: String?): Pair<Long, String> {
    if (raw.isNullOrBlank()) return 0L to ""
    val patterns = listOf(
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "EEE, d MMM yyyy HH:mm:ss Z",
        "EEE, dd MMM yyyy HH:mm Z",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd HH:mm:ss"
    )
    var parsedDate: Date? = null
    for (pat in patterns) {
        try {
            parsedDate = SimpleDateFormat(pat, Locale.US).parse(raw.trim())
            if (parsedDate != null) break
        } catch (_: Throwable) {
        }
    }
    if (parsedDate == null) return 0L to raw.take(16).trim()
    val epoch = parsedDate.time
    val diffDays = (System.currentTimeMillis() - epoch) / (24L * 3600_000L)
    val plLocale = Locale("pl", "PL")
    val formatted = if (diffDays in 0..6) {
        SimpleDateFormat("EEE", plLocale).format(parsedDate)
    } else {
        val calNow = Calendar.getInstance()
        val calEp = Calendar.getInstance().apply { time = parsedDate }
        if (calNow.get(Calendar.YEAR) == calEp.get(Calendar.YEAR)) {
            SimpleDateFormat("d MMM", plLocale).format(parsedDate)
        } else {
            SimpleDateFormat("d MMM yyyy", plLocale).format(parsedDate)
        }
    }
    return epoch to formatted
}

fun isCarModeActive(ctx: Context): Boolean {
    return try {
        val uiMode = ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        uiMode?.currentModeType == Configuration.UI_MODE_TYPE_CAR
    } catch (_: Throwable) {
        false
    }
}

// ============================================================================
// PAKIET STARTOWY KATALOGU
// ============================================================================

object Catalog {

    val radios: List<RadioPreset> = listOf(
        RadioPreset(
            name = "Radio Eska",
            code = "eska",
            badgeStyle = "ESKA",
            badgeBgHex = "#F4F6F9",
            badgeFgHex = "#0066CC",
            subtitle = "Hity na czasie",
            subtitleHex = "#FF6B00",
            searchQuery = "Radio Eska Warszawa",
            directUrls = listOf(
                "https://ic1.smcdn.pl/2380-1.mp3",
                "https://radio.stream.smcdn.pl/icradio-p/2380-1.aac/playlist.m3u8"
            ),
            keywords = listOf("eska", "radio eska", "eske", "eski")
        ),
        RadioPreset(
            name = "Radio ZET",
            code = "ZET",
            badgeStyle = "ZET",
            badgeBgHex = "#E30613",
            badgeFgHex = "#FFFFFF",
            subtitle = "Siła Muzyki",
            subtitleHex = "#FF4D58",
            searchQuery = "Radio ZET",
            directUrls = listOf(
                "https://zt.cdn.eurozet.pl/zet-net.mp3",
                "https://n-4-2.dcs.redcdn.pl/sc/o2/Eurozet/live/audio.livx"
            ),
            keywords = listOf("zet", "radio zet", "zetka", "zetke")
        ),
        RadioPreset(
            name = "Radio Plus",
            code = "Plus",
            badgeStyle = "PLUS",
            badgeBgHex = "#F6ECE6",
            badgeFgHex = "#D51317",
            subtitle = "Przeboje z nutą nostalgii",
            subtitleHex = "#FF8C00",
            searchQuery = "Radio Plus Warszawa",
            directUrls = listOf("https://ic1.smcdn.pl/4000-1.mp3", "https://ic2.smcdn.pl/4000-1.mp3"),
            keywords = listOf("plus", "radio plus", "plusa")
        ),
        RadioPreset(
            name = "Radio Złote Przeboje",
            code = "ZP",
            badgeStyle = "ZP",
            badgeBgHex = "#6211A8",
            badgeFgHex = "#FFFFFF",
            subtitle = "Największe przeboje",
            subtitleHex = "#C084FC",
            searchQuery = "Zlote Przeboje",
            directUrls = listOf("https://radiostream.pl/tuba9-1.mp3"),
            keywords = listOf("zlote przeboje", "radio zlote przeboje", "zlotych przebojow")
        ),
        RadioPreset(
            name = "VOX FM",
            code = "VOX",
            badgeStyle = "VOX",
            badgeBgHex = "#005CE6",
            badgeFgHex = "#FFFFFF",
            subtitle = "W rytmie hitów",
            subtitleHex = "#38BDF8",
            searchQuery = "VOX FM",
            directUrls = listOf("https://ic1.smcdn.pl/3990-1.mp3", "https://ic2.smcdn.pl/3990-1.mp3"),
            keywords = listOf("vox", "vox fm", "woks")
        ),
        RadioPreset(
            name = "Meloradio",
            code = "melo.",
            badgeStyle = "MELO",
            badgeBgHex = "#C6FF00",
            badgeFgHex = "#1E1B4B",
            subtitle = "Łagodne przeboje",
            subtitleHex = "#A3E635",
            searchQuery = "Meloradio",
            directUrls = listOf("https://ml.cdn.eurozet.pl/mel-net.mp3"),
            keywords = listOf("melo", "meloradio", "melo radio")
        ),
        RadioPreset(
            name = "Radio 357",
            code = "357",
            badgeStyle = "R357",
            badgeBgHex = "#1C1917",
            badgeFgHex = "#FF6B00",
            subtitle = "Najlepsze polskie radio",
            subtitleHex = "#FB923C",
            searchQuery = "Radio 357",
            directUrls = listOf("https://stream.rcs.revma.com/ye5kghkgcm0uv"),
            keywords = listOf("357", "radio 357", "trzysta piecdziesiat siedem")
        ),
        RadioPreset(
            name = "Radio Nowy Świat",
            code = "RNŚ",
            badgeStyle = "RNS",
            badgeBgHex = "#111827",
            badgeFgHex = "#F43F5E",
            subtitle = "Muzyka i publicystyka",
            subtitleHex = "#FB7185",
            searchQuery = "Radio Nowy Swiat",
            directUrls = listOf("https://stream.rcs.revma.com/ypqt40u0x1zuv"),
            keywords = listOf("nowy swiat", "radio nowy swiat", "rns")
        ),
        RadioPreset(
            name = "Antyradio",
            code = "ANTY",
            badgeStyle = "ANTY",
            badgeBgHex = "#18181B",
            badgeFgHex = "#EF4444",
            subtitle = "Najlepszy rock na świecie",
            subtitleHex = "#F87171",
            searchQuery = "Antyradio",
            directUrls = listOf("https://an.cdn.eurozet.pl/ant-waw.mp3", "https://an.cdn.eurozet.pl/ant-net.mp3"),
            keywords = listOf("antyradio", "anty radio", "rock")
        ),
        RadioPreset(
            name = "TOK FM",
            code = "TOK",
            badgeStyle = "TOK",
            badgeBgHex = "#003B4F",
            badgeFgHex = "#FACC15",
            subtitle = "Pierwsze Radio Informacyjne",
            subtitleHex = "#38BDF8",
            searchQuery = "TOK FM",
            directUrls = listOf("https://radiostream.pl/tuba10-1.mp3"),
            keywords = listOf("tok", "tok fm", "radio tok")
        ),
        RadioPreset(
            name = "Radio Kolor 103 FM",
            code = "103",
            badgeStyle = "KOLOR",
            badgeBgHex = "#0F172A",
            badgeFgHex = "#EC4899",
            subtitle = "Barwne brzmienie Warszawy",
            subtitleHex = "#F472B6",
            searchQuery = "Radio Kolor",
            directUrls = listOf("https://stream.radiokolor.pl:8000/kolor128.mp3"),
            keywords = listOf("kolor", "radio kolor", "103")
        ),
        RadioPreset(
            name = "Radio FaMa",
            code = "FaMa",
            badgeStyle = "FAMA",
            badgeBgHex = "#1D4ED8",
            badgeFgHex = "#FDE047",
            subtitle = "Wesoło i przebojowo",
            subtitleHex = "#60A5FA",
            searchQuery = "Radio FaMa",
            directUrls = listOf("https://stream2.nadaje.com:8076/;stream.mp3"),
            keywords = listOf("fama", "radio fama")
        )
    )

    val podcasts: List<PodcastPreset> = listOf(
        PodcastPreset(
            name = "Przemek Górczyk Podcast",
            topLine = "PRZEMEK",
            botLine = "GÓRCZYK",
            badgeBgStart = "#1F2937",
            badgeBgEnd = "#0F172A",
            accentHex = "#FF8C00",
            subtitle = "Rozmowy i wywiady",
            rssUrls = listOf("https://anchor.fm/s/132c9058/podcast/rss"),
            itunesQuery = "Przemek Górczyk Podcast",
            keywords = listOf("gorczyk", "przemek gorczyk", "gorczyka")
        ),
        PodcastPreset(
            name = "Astrofaza",
            topLine = "ASTRO",
            botLine = "FAZA",
            badgeBgStart = "#0F172A",
            badgeBgEnd = "#020617",
            accentHex = "#38BDF8",
            subtitle = "Kosmos i astrofizyka",
            itunesQuery = "Astrofaza",
            keywords = listOf("astrofaza", "astro faza", "kosmos")
        ),
        PodcastPreset(
            name = "Radio Naukowe",
            topLine = "RADIO",
            botLine = "NAUKOWE",
            badgeBgStart = "#0E3A47",
            badgeBgEnd = "#071B24",
            accentHex = "#2DD4BF",
            subtitle = "Karolina Głowacka • Nauka",
            rssUrls = listOf("https://feeds.buzzsprout.com/1466524.rss"),
            itunesQuery = "Radio Naukowe",
            keywords = listOf("radio naukowe", "naukowe", "glowacka")
        ),
        PodcastPreset(
            name = "Dział Zagraniczny",
            topLine = "DZIAŁ",
            botLine = "ZAGRANICZNY",
            badgeBgStart = "#1E293B",
            badgeBgEnd = "#090D16",
            accentHex = "#F59E0B",
            subtitle = "Maciej Okraszewski • Świat",
            rssUrls = listOf("https://feeds.soundcloud.com/users/soundcloud:users:641825457/sounds.rss"),
            itunesQuery = "Dział Zagraniczny",
            keywords = listOf("dzial zagraniczny", "zagraniczny", "okraszewski")
        ),
        PodcastPreset(
            name = "Nauka. To Lubię",
            topLine = "NAUKA",
            botLine = "TO LUBIĘ",
            badgeBgStart = "#172554",
            badgeBgEnd = "#0B1120",
            accentHex = "#60A5FA",
            subtitle = "dr Tomasz Rożek • Nauka",
            itunesQuery = "Nauka To Lubię",
            keywords = listOf("nauka to lubie", "rozek", "tomasz rozek")
        ),
        PodcastPreset(
            name = "Szewko czyli Na Wschód",
            topLine = "SZEWKO",
            botLine = "NA WSCHÓD",
            badgeBgStart = "#291818",
            badgeBgEnd = "#120A0A",
            accentHex = "#F87171",
            subtitle = "dr Wojciech Szewko • Geopolityka",
            itunesQuery = "Szewko czyli na Wschód od Bliskiego Wschodu",
            keywords = listOf("szewko", "wojciech szewko", "na wschod")
        ),
        PodcastPreset(
            name = "Raport o stanie świata",
            topLine = "RAPORT",
            botLine = "ŚWIATA",
            badgeBgStart = "#1E1B4B",
            badgeBgEnd = "#0F0D26",
            accentHex = "#A78BFA",
            subtitle = "Dariusz Rosiak • Świat",
            itunesQuery = "Raport o stanie świata Dariusz Rosiak",
            keywords = listOf("raport o stanie swiata", "rosiak", "dariusz rosiak")
        ),
        PodcastPreset(
            name = "Podcast Wojenne Historie",
            topLine = "WOJENNE",
            botLine = "HISTORIE",
            badgeBgStart = "#262626",
            badgeBgEnd = "#121212",
            accentHex = "#FBBF24",
            subtitle = "Historia wojskowości",
            itunesQuery = "Podcast Wojenne Historie",
            keywords = listOf("wojenne historie", "historia", "wojenne")
        ),
        PodcastPreset(
            name = "Kryminatorium",
            topLine = "KRYMINA",
            botLine = "TORIUM",
            badgeBgStart = "#2A1215",
            badgeBgEnd = "#0F0708",
            accentHex = "#EF4444",
            subtitle = "Marcin Myszka • True Crime",
            itunesQuery = "Kryminatorium",
            keywords = listOf("kryminatorium", "marcin myszka", "kryminalne")
        )
    )

    fun toOnlineStation(preset: RadioPreset): OnlineRadioStation {
        return OnlineRadioStation(
            id = "preset_" + normPlInternal(preset.name).replace(" ", "_"),
            name = preset.name,
            streamUrl = preset.directUrls.firstOrNull().orEmpty(),
            faviconUrl = "",
            subtitle = preset.subtitle,
            genreLabel = preset.subtitle,
            bitrateKbps = 128
        )
    }

    fun toOnlineShow(preset: PodcastPreset): OnlinePodcastShow {
        return OnlinePodcastShow(
            id = "podpreset_" + normPlInternal(preset.name).replace(" ", "_"),
            name = preset.name,
            artist = preset.subtitle,
            feedUrl = preset.rssUrls.firstOrNull().orEmpty(),
            artworkUrlHd = "",
            primaryGenre = preset.subtitle
        )
    }
}

// ============================================================================
// PAMIĘĆ ULUBIONYCH I OSTATNIO SŁUCHANYCH STACJI ORAZ PODCASTÓW
// ============================================================================

object FavoritesAndRecentsStore {
    private const val PREF_NAME = "majster_fav_recents_v2"
    private const val KEY_FAV_RADIOS = "fav_radios_json"
    private const val KEY_REC_RADIOS = "recent_radios_json"
    private const val KEY_FAV_PODS = "fav_pods_json"

    private fun ensureSeeded(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (!sp.contains(KEY_FAV_RADIOS)) {
            val defaults = listOf("Radio Plus", "Radio ZET", "Radio Złote Przeboje", "Radio Eska", "Radio 357", "Radio Nowy Świat")
            val arr = JSONArray()
            for (dName in defaults) {
                val p = Catalog.radios.firstOrNull { it.name.equals(dName, ignoreCase = true) }
                if (p != null) arr.put(stationToJson(Catalog.toOnlineStation(p)))
            }
            sp.edit().putString(KEY_FAV_RADIOS, arr.toString()).apply()
        }
        if (!sp.contains(KEY_FAV_PODS)) {
            val arr = JSONArray()
            for (p in Catalog.podcasts.take(4)) {
                arr.put(showToJson(Catalog.toOnlineShow(p)))
            }
            sp.edit().putString(KEY_FAV_PODS, arr.toString()).apply()
        }
    }

    fun getFavoriteRadios(ctx: Context): List<OnlineRadioStation> {
        ensureSeeded(ctx)
        val sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return parseStationList(sp.getString(KEY_FAV_RADIOS, "[]").orEmpty())
    }

    fun isFavoriteRadio(ctx: Context, name: String): Boolean {
        val target = normPlInternal(name)
        return getFavoriteRadios(ctx).any { normPlInternal(it.name) == target }
    }

    fun toggleFavoriteRadio(ctx: Context, station: OnlineRadioStation): Boolean {
        val current = getFavoriteRadios(ctx).toMutableList()
        val target = normPlInternal(station.name)
        val existingIdx = current.indexOfFirst { normPlInternal(it.name) == target }
        val added = if (existingIdx >= 0) {
            current.removeAt(existingIdx)
            false
        } else {
            current.add(0, station)
            true
        }
        saveStations(ctx, KEY_FAV_RADIOS, current)
        return added
    }

    fun recordRecentRadio(ctx: Context, station: OnlineRadioStation) {
        val current = getRecentRadios(ctx, includeSeedFallback = false).toMutableList()
        val target = normPlInternal(station.name)
        current.removeAll { normPlInternal(it.name) == target }
        current.add(0, station)
        saveStations(ctx, KEY_REC_RADIOS, current.take(30))
    }

    fun getRecentRadios(ctx: Context, includeSeedFallback: Boolean = true): List<OnlineRadioStation> {
        val sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val list = parseStationList(sp.getString(KEY_REC_RADIOS, "[]").orEmpty())
        if (list.isNotEmpty() || !includeSeedFallback) return list
        return Catalog.radios.take(6).map { Catalog.toOnlineStation(it) }
    }

    fun getFavoritePodcasts(ctx: Context): List<OnlinePodcastShow> {
        ensureSeeded(ctx)
        val sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return parseShowList(sp.getString(KEY_FAV_PODS, "[]").orEmpty())
    }

    fun isFavoritePodcast(ctx: Context, name: String): Boolean {
        val target = normPlInternal(name)
        return getFavoritePodcasts(ctx).any { normPlInternal(it.name) == target }
    }

    fun toggleFavoritePodcast(ctx: Context, show: OnlinePodcastShow): Boolean {
        val current = getFavoritePodcasts(ctx).toMutableList()
        val target = normPlInternal(show.name)
        val idx = current.indexOfFirst { normPlInternal(it.name) == target }
        val added = if (idx >= 0) {
            current.removeAt(idx)
            false
        } else {
            current.add(0, show)
            true
        }
        saveShows(ctx, KEY_FAV_PODS, current)
        return added
    }

    private fun saveStations(ctx: Context, key: String, list: List<OnlineRadioStation>) {
        val arr = JSONArray()
        for (st in list) arr.put(stationToJson(st))
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }

    private fun saveShows(ctx: Context, key: String, list: List<OnlinePodcastShow>) {
        val arr = JSONArray()
        for (sh in list) arr.put(showToJson(sh))
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }

    private fun stationToJson(s: OnlineRadioStation): JSONObject {
        return JSONObject().apply {
            put("id", s.id)
            put("name", s.name)
            put("streamUrl", s.streamUrl)
            put("faviconUrl", s.faviconUrl)
            put("subtitle", s.subtitle)
            put("genreLabel", s.genreLabel)
            put("bitrateKbps", s.bitrateKbps)
        }
    }

    private fun parseStationList(raw: String): List<OnlineRadioStation> {
        val out = mutableListOf<OnlineRadioStation>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name").trim()
                if (name.isBlank()) continue
                out.add(
                    OnlineRadioStation(
                        id = o.optString("id", "st_" + i),
                        name = name,
                        streamUrl = o.optString("streamUrl"),
                        faviconUrl = o.optString("faviconUrl"),
                        subtitle = o.optString("subtitle", "Polska • Na żywo"),
                        genreLabel = o.optString("genreLabel", "Radio"),
                        bitrateKbps = o.optInt("bitrateKbps", 128)
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun showToJson(s: OnlinePodcastShow): JSONObject {
        return JSONObject().apply {
            put("id", s.id)
            put("name", s.name)
            put("artist", s.artist)
            put("feedUrl", s.feedUrl)
            put("artworkUrlHd", s.artworkUrlHd)
            put("primaryGenre", s.primaryGenre)
        }
    }

    private fun parseShowList(raw: String): List<OnlinePodcastShow> {
        val out = mutableListOf<OnlinePodcastShow>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name").trim()
                if (name.isBlank()) continue
                out.add(
                    OnlinePodcastShow(
                        id = o.optString("id", "pod_" + i),
                        name = name,
                        artist = o.optString("artist"),
                        feedUrl = o.optString("feedUrl"),
                        artworkUrlHd = o.optString("artworkUrlHd"),
                        primaryGenre = o.optString("primaryGenre", "Podcast")
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }
}

// ============================================================================
// PAMIĘĆ POSTĘPU ODCINKÓW PODCASTÓW
// ============================================================================

object PodcastHistoryStore {
    private const val PREF_NAME = "majster_pod_history_v3"
    private const val KEY_ITEMS = "saved_episodes_json"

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
        val existing = getRecentList(ctx, limit = 60).toMutableList()
        val prev = existing.firstOrNull { it.audioUrl == audioUrl }
        existing.removeAll { it.audioUrl == audioUrl }

        val entry = SavedProgress(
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
        existing.add(0, entry)

        val arr = JSONArray()
        for (item in existing.take(50)) {
            arr.put(
                JSONObject().apply {
                    put("podcastName", item.podcastName)
                    put("episodeTitle", item.episodeTitle)
                    put("audioUrl", item.audioUrl)
                    put("positionMs", item.positionMs)
                    put("durationMs", item.durationMs)
                    put("updatedAtMs", item.updatedAtMs)
                    put("pubDate", item.pubDate)
                    put("description", item.description)
                    put("imageUrl", item.imageUrl)
                }
            )
        }
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, arr.toString())
            .apply()
    }

    fun getRecentList(ctx: Context, limit: Int = 25): List<SavedProgress> {
        val raw = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, "[]")
            .orEmpty()
        val out = mutableListOf<SavedProgress>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("audioUrl").trim()
                if (url.isBlank()) continue
                out.add(
                    SavedProgress(
                        podcastName = o.optString("podcastName"),
                        episodeTitle = o.optString("episodeTitle"),
                        audioUrl = url,
                        positionMs = o.optLong("positionMs", 0L),
                        durationMs = o.optLong("durationMs", 0L),
                        updatedAtMs = o.optLong("updatedAtMs", 0L),
                        pubDate = o.optString("pubDate"),
                        description = o.optString("description"),
                        imageUrl = o.optString("imageUrl")
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out.sortedByDescending { it.updatedAtMs }.take(limit)
    }

    fun getProgressForUrl(ctx: Context, audioUrl: String): SavedProgress? {
        if (audioUrl.isBlank()) return null
        return getRecentList(ctx, limit = 60).firstOrNull { it.audioUrl == audioUrl }
    }

    fun getLastPlayed(ctx: Context): SavedProgress? = getRecentList(ctx, limit = 1).firstOrNull()

    fun getLatestForPodcast(ctx: Context, podcastName: String): SavedProgress? {
        val norm = normPlInternal(podcastName)
        return getRecentList(ctx, limit = 60).firstOrNull {
            normPlInternal(it.podcastName).contains(norm) || norm.contains(normPlInternal(it.podcastName))
        }
    }
}

// ============================================================================
// SILNIK KATALOGÓW ONLINE (TWARDE FILTROWANIE GENRE ID + DEDUPLIKACJA)
// ============================================================================

object OnlineCatalogRepository {

    private const val CACHE_PREF = "majster_online_catalog_v3"
    private const val TTL_MS = 10L * 3600_000L

    private val ramRadioCats = ConcurrentHashMap<String, List<OnlineRadioStation>>()
    private val ramPodcastCats = ConcurrentHashMap<String, List<OnlinePodcastShow>>()
    private val stationById = ConcurrentHashMap<String, OnlineRadioStation>()
    private val showById = ConcurrentHashMap<String, OnlinePodcastShow>()

    private val radioBrowserMirrors = listOf(
        "https://de1.api.radio-browser.info",
        "https://at1.api.radio-browser.info",
        "https://nl1.api.radio-browser.info"
    )

    val radioCategories: List<CatalogCategoryDef> = listOf(
        CatalogCategoryDef("fav", "Ulubione"),
        CatalogCategoryDef("recent", "Ostatnio"),
        CatalogCategoryDef("top_pl", "Top Polska"),
        CatalogCategoryDef("pop_hits", "Pop i Hity"),
        CatalogCategoryDef("rock", "Rock"),
        CatalogCategoryDef("80s90s", "Lata 80/90"),
        CatalogCategoryDef("news", "Informacje"),
        CatalogCategoryDef("chill_jazz", "Chill i Jazz"),
        CatalogCategoryDef("regional", "Lokalne")
    )

    val podcastCategories: List<CatalogCategoryDef> = listOf(
        CatalogCategoryDef("fav", "Ulubione"),
        CatalogCategoryDef("recent", "Wznów"),
        CatalogCategoryDef("top_pl", "Top Polska"),
        CatalogCategoryDef("interviews", "Rozmowy i Społeczeństwo"),
        CatalogCategoryDef("science_space", "Nauka i Kosmos"),
        CatalogCategoryDef("geopolitics", "Świat i Geopolityka"),
        CatalogCategoryDef("history", "Historia"),
        CatalogCategoryDef("crime", "Kryminalne"),
        CatalogCategoryDef("tech_biz", "Technologia i Biznes")
    )

    fun registerStation(st: OnlineRadioStation) {
        stationById.put(st.id, st)
    }

    fun registerShow(sh: OnlinePodcastShow) {
        showById.put(sh.id, sh)
    }

    fun findStationById(ctx: Context, id: String): OnlineRadioStation? {
        stationById.get(id)?.let { return it }
        for (s in FavoritesAndRecentsStore.getFavoriteRadios(ctx)) {
            registerStation(s)
            if (s.id == id) return s
        }
        for (s in FavoritesAndRecentsStore.getRecentRadios(ctx)) {
            registerStation(s)
            if (s.id == id) return s
        }
        for (p in Catalog.radios) {
            val st = Catalog.toOnlineStation(p)
            registerStation(st)
            if (st.id == id) return st
        }
        return null
    }

    fun findShowById(ctx: Context, id: String): OnlinePodcastShow? {
        showById.get(id)?.let { return it }
        for (sh in FavoritesAndRecentsStore.getFavoritePodcasts(ctx)) {
            registerShow(sh)
            if (sh.id == id) return sh
        }
        for (p in Catalog.podcasts) {
            val sh = Catalog.toOnlineShow(p)
            registerShow(sh)
            if (sh.id == id) return sh
        }
        return null
    }

    fun getRadiosForCategory(ctx: Context, catId: String): List<OnlineRadioStation> {
        when (catId) {
            "fav" -> return FavoritesAndRecentsStore.getFavoriteRadios(ctx).also { it.forEach(::registerStation) }
            "recent" -> return FavoritesAndRecentsStore.getRecentRadios(ctx).also { it.forEach(::registerStation) }
        }
        ramRadioCats.get(catId)?.takeIf { it.isNotEmpty() }?.let { return it }

        val sp = ctx.getSharedPreferences(CACHE_PREF, Context.MODE_PRIVATE)
        val cachedTime = sp.getLong("ts_radio_" + catId, 0L)
        val cachedRaw = sp.getString("data_radio_" + catId, null)
        if (!cachedRaw.isNullOrBlank() && (System.currentTimeMillis() - cachedTime) < TTL_MS) {
            val decoded = decodeCachedStations(cachedRaw)
            if (decoded.isNotEmpty()) {
                decoded.forEach(::registerStation)
                ramRadioCats.put(catId, decoded)
                return decoded
            }
        }

        val fetched = fetchRadiosCategoryFromNetwork(catId)
        val finalResult = if (fetched.isNotEmpty()) {
            sp.edit()
                .putLong("ts_radio_" + catId, System.currentTimeMillis())
                .putString("data_radio_" + catId, encodeStations(fetched))
                .apply()
            fetched
        } else if (!cachedRaw.isNullOrBlank()) {
            decodeCachedStations(cachedRaw)
        } else {
            Catalog.radios.map { Catalog.toOnlineStation(it) }
        }
        finalResult.forEach(::registerStation)
        ramRadioCats.put(catId, finalResult)
        return finalResult
    }

    fun getPodcastsForCategory(ctx: Context, catId: String): List<OnlinePodcastShow> {
        if (catId == "fav") {
            return FavoritesAndRecentsStore.getFavoritePodcasts(ctx).also { it.forEach(::registerShow) }
        }
        ramPodcastCats.get(catId)?.takeIf { it.isNotEmpty() }?.let { return it }

        val sp = ctx.getSharedPreferences(CACHE_PREF, Context.MODE_PRIVATE)
        val cachedTime = sp.getLong("ts_pod_" + catId, 0L)
        val cachedRaw = sp.getString("data_pod_" + catId, null)
        if (!cachedRaw.isNullOrBlank() && (System.currentTimeMillis() - cachedTime) < TTL_MS) {
            val decoded = decodeCachedShows(cachedRaw)
            if (decoded.isNotEmpty()) {
                decoded.forEach(::registerShow)
                ramPodcastCats.put(catId, decoded)
                return decoded
            }
        }

        val fetched = fetchPodcastsCategoryFromNetwork(catId)
        val finalResult = if (fetched.isNotEmpty()) {
            sp.edit()
                .putLong("ts_pod_" + catId, System.currentTimeMillis())
                .putString("data_pod_" + catId, encodeShows(fetched))
                .apply()
            fetched
        } else if (!cachedRaw.isNullOrBlank()) {
            decodeCachedShows(cachedRaw)
        } else {
            Catalog.podcasts.map { Catalog.toOnlineShow(it) }
        }
        finalResult.forEach(::registerShow)
        ramPodcastCats.put(catId, finalResult)
        return finalResult
    }

    private fun fetchRadiosCategoryFromNetwork(catId: String): List<OnlineRadioStation> {
        val rawPath = when (catId) {
            "top_pl" -> "/json/stations/search?countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=95"
            "pop_hits" -> "/json/stations/search?countrycode=PL&tag=pop&order=clickcount&reverse=true&hidebroken=true&limit=65"
            "rock" -> "/json/stations/search?countrycode=PL&tag=rock&order=clickcount&reverse=true&hidebroken=true&limit=65"
            "80s90s" -> "/json/stations/search?countrycode=PL&tag=80s&order=clickcount&reverse=true&hidebroken=true&limit=60"
            "news" -> "/json/stations/search?countrycode=PL&tag=news&order=clickcount&reverse=true&hidebroken=true&limit=55"
            "chill_jazz" -> "/json/stations/search?countrycode=PL&tag=jazz&order=clickcount&reverse=true&hidebroken=true&limit=55"
            "regional" -> "/json/stations/search?countrycode=PL&tag=local&order=clickcount&reverse=true&hidebroken=true&limit=65"
            else -> "/json/stations/search?countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=70"
        }
        val combined = mutableListOf<OnlineRadioStation>()
        if (catId == "top_pl") {
            combined.addAll(Catalog.radios.map { Catalog.toOnlineStation(it) })
        }
        combined.addAll(queryRadioBrowserStations(rawPath, categoryFilter = catId))
        if (catId == "80s90s") {
            combined.addAll(queryRadioBrowserStations("/json/stations/search?countrycode=PL&tag=oldies&order=clickcount&reverse=true&hidebroken=true&limit=40", catId))
        } else if (catId == "chill_jazz") {
            combined.addAll(queryRadioBrowserStations("/json/stations/search?countrycode=PL&tag=chillout&order=clickcount&reverse=true&hidebroken=true&limit=40", catId))
        }
        return deduplicateStations(combined)
    }

    fun searchRadiosOnline(query: String, limit: Int = 20): List<OnlineRadioStation> {
        val qNorm = normPlInternal(query)
        val localMatches = Catalog.radios.filter {
            normPlInternal(it.name).contains(qNorm) || it.keywords.any { k -> normPlInternal(k).contains(qNorm) }
        }.map { Catalog.toOnlineStation(it) }

        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        val pathPl = "/json/stations/search?name=" + enc + "&countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=" + limit
        val remotePl = queryRadioBrowserStations(pathPl, categoryFilter = null)
        val remoteGlobal = if (remotePl.size < 6) {
            val pathGlobal = "/json/stations/search?name=" + enc + "&order=clickcount&reverse=true&hidebroken=true&limit=" + limit
            queryRadioBrowserStations(pathGlobal, categoryFilter = null)
        } else {
            emptyList()
        }
        val merged = deduplicateStations(localMatches + remotePl + remoteGlobal).take(limit)
        merged.forEach(::registerStation)
        return merged
    }

    private fun queryRadioBrowserStations(pathAndQuery: String, categoryFilter: String?): List<OnlineRadioStation> {
        for (mirror in radioBrowserMirrors) {
            val jsonTxt = httpGetText(mirror + pathAndQuery, timeoutMs = 5500) ?: continue
            try {
                val arr = JSONArray(jsonTxt)
                val out = mutableListOf<OnlineRadioStation>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rawName = o.optString("name").trim().replace(Regex("\\s+"), " ")
                    val streamUrl = o.optString("url_resolved").ifBlank { o.optString("url") }.trim()
                    if (rawName.length < 2 || !streamUrl.startsWith("http")) continue

                    val tags = o.optString("tags").lowercase(Locale.ROOT)
                    if (!passesRadioCategoryExclusion(categoryFilter, rawName, tags)) continue

                    val uuid = o.optString("stationuuid").ifBlank { "rb_" + streamUrl.hashCode() }
                    val favicon = o.optString("favicon").trim()
                    val state = o.optString("state").trim()
                    val bitrate = o.optInt("bitrate", 128).let { if (it in 32..512) it else 128 }
                    val cleanTag = extractCleanRadioGenreLabel(tags, state)
                    val sub = if (state.isNotBlank()) state + " • " + bitrate + " kbps" else "Polska • " + bitrate + " kbps"

                    out.add(
                        OnlineRadioStation(
                            id = "rb_" + uuid,
                            name = cleanStationDisplayName(rawName),
                            streamUrl = streamUrl,
                            faviconUrl = favicon,
                            subtitle = sub,
                            genreLabel = cleanTag,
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

    private fun passesRadioCategoryExclusion(catId: String?, name: String, tags: String): Boolean {
        if (catId == null) return true
        val norm = normPlInternal(name + " " + tags)
        return when (catId) {
            "rock" -> !norm.contains("disco polo") && !norm.contains("dance") && !norm.contains("hip hop")
            "news" -> !norm.contains("disco polo") && !norm.contains("techno") && !norm.contains("club")
            "chill_jazz" -> !norm.contains("disco polo") && !norm.contains("hard rock") && !norm.contains("metal")
            else -> true
        }
    }

    private fun cleanStationDisplayName(raw: String): String {
        return raw
            .removePrefix("- ")
            .removePrefix("_")
            .replace("(MP3)", "", ignoreCase = true)
            .replace("128kbps", "", ignoreCase = true)
            .replace("192kbps", "", ignoreCase = true)
            .replace("320kbps", "", ignoreCase = true)
            .trim()
    }

    private fun extractCleanRadioGenreLabel(tags: String, state: String): String {
        val parts = tags.split(",").map { it.trim() }
            .filter { it.length in 3..18 && it != "poland" && it != "polish" && it != "polska" }
        val first = parts.firstOrNull()?.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString()
        }
        return when {
            !first.isNullOrBlank() && state.isNotBlank() -> first + " • " + state
            !first.isNullOrBlank() -> first
            state.isNotBlank() -> state
            else -> "Na żywo"
        }
    }

    private fun deduplicateStations(list: List<OnlineRadioStation>): List<OnlineRadioStation> {
        val seenNames = HashSet<String>()
        val seenUrls = HashSet<String>()
        val result = mutableListOf<OnlineRadioStation>()
        for (st in list) {
            val normName = normPlInternal(st.name)
                .replace("polska", "")
                .replace("warszawa", "")
                .replace("hd", "")
                .replace("mp3", "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (normName.isBlank()) continue
            val urlKey = st.streamUrl.substringBefore("?").lowercase(Locale.ROOT)
            if (seenUrls.contains(urlKey) || seenNames.contains(normName)) continue
            seenUrls.add(urlKey)
            seenNames.add(normName)
            result.add(st)
        }
        return result
    }

    private fun fetchPodcastsCategoryFromNetwork(catId: String): List<OnlinePodcastShow> {
        if (catId == "top_pl") {
            val chartList = fetchAppleTopPolandChart(limit = 50)
            if (chartList.isNotEmpty()) return deduplicatePodcasts(chartList)
        }

        data class QuerySpec(
            val queries: List<String>,
            val allowedGenreIds: Set<String>?,
            val bannedTokens: List<String>
        )

        val spec = when (catId) {
            "science_space" -> QuerySpec(
                queries = listOf(
                    "Astrofaza",
                    "Radio Naukowe",
                    "Nauka To Lubię",
                    "Wszechnica FWW nauka",
                    "Puls Kosmosu",
                    "Copernicus Center",
                    "Fizyka astronomia podcast",
                    "Bunkier Nauki"
                ),
                allowedGenreIds = setOf("1533", "1534", "1535", "1537", "1538", "1539", "1540", "1541", "1318"),
                bannedTokens = listOf("cejrowski", "kryminatorium", "horoskop", "tarot", "ezoteryk", "komedia", "kabaret", "stand up")
            )
            "geopolitics" -> QuerySpec(
                queries = listOf(
                    "Dział Zagraniczny",
                    "Raport o stanie świata",
                    "Szewko czyli na Wschód",
                    "Ośrodek Studiów Wschodnich OSW",
                    "Podkast amerykański",
                    "Układ Otwarty Igor Janke",
                    "Klub Jagielloński",
                    "Polityka Insight"
                ),
                allowedGenreIds = null,
                bannedTokens = listOf("bajki", "horoskop", "medytacja")
            )
            "history" -> QuerySpec(
                queries = listOf(
                    "Podcast Wojenne Historie",
                    "Podcast Historyczny",
                    "Historia bez cenzury",
                    "Muzeum Historii Polski",
                    "Dudek o Historii",
                    "Historia Realna Piotr Zychowicz",
                    "Ciekawe Historie"
                ),
                allowedGenreIds = setOf("1487", "1304", "1324"),
                bannedTokens = listOf("horoskop", "astrologia")
            )
            "crime" -> QuerySpec(
                queries = listOf(
                    "Kryminatorium",
                    "Piąte Nie Zabijaj",
                    "ZŁO Zbrodnia Łowca Ofiara",
                    "Olga Herring True Crime",
                    "Śledztwo Pisma",
                    "Zagadki Kryminalne"
                ),
                allowedGenreIds = setOf("1488", "1324"),
                bannedTokens = emptyList()
            )
            "interviews" -> QuerySpec(
                queries = listOf(
                    "Przemek Górczyk Podcast",
                    "Imponderabilia Karol Paciorek",
                    "Żurnalista",
                    "WojewódzkiKędzierski",
                    "Didaskalia Patryk Słowik",
                    "Wojciech Cejrowski Studio Dziki Zachód"
                ),
                allowedGenreIds = null,
                bannedTokens = emptyList()
            )
            "tech_biz" -> QuerySpec(
                queries = listOf(
                    "Finanse Bardzo Osobiste Marcin Iwuć",
                    "Strefa Inwestorów",
                    "Technologicznie",
                    "99 Twarzy AI",
                    "Biznes Klasa",
                    "Zaprojektuj Swoje Życie"
                ),
                allowedGenreIds = setOf("1318", "1321", "1491", "1493", "1304"),
                bannedTokens = listOf("cejrowski", "horoskop")
            )
            else -> QuerySpec(
                queries = listOf("Przemek Górczyk", "Radio Naukowe", "Kryminatorium", "Raport o stanie świata"),
                allowedGenreIds = null,
                bannedTokens = emptyList()
            )
        }

        val collected = mutableListOf<OnlinePodcastShow>()
        for (q in spec.queries) {
            collected.addAll(queryItunesPodcasts(q, 6, spec.allowedGenreIds, spec.bannedTokens))
        }
        return deduplicatePodcasts(collected)
    }

    fun searchPodcastsOnline(query: String, limit: Int = 20): List<OnlinePodcastShow> {
        val results = deduplicatePodcasts(queryItunesPodcasts(query, limit, null, emptyList()))
        results.forEach(::registerShow)
        return results
    }

    private fun fetchAppleTopPolandChart(limit: Int): List<OnlinePodcastShow> {
        val url = "https://rss.applemarketingtools.com/api/v2/pl/podcasts/top/" + limit + "/podcasts.json"
        val raw = httpGetText(url, timeoutMs = 6000) ?: return emptyList()
        val out = mutableListOf<OnlinePodcastShow>()
        try {
            val feed = JSONObject(raw).optJSONObject("feed") ?: return emptyList()
            val arr = feed.optJSONArray("results") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val name = o.optString("name").trim()
                val artist = o.optString("artistName").trim()
                val artHd = o.optString("artworkUrl100").trim()
                    .replace("100x100bb", "600x600bb")
                    .replace("200x200bb", "600x600bb")
                var genreLabel = "Top Polska"
                val genres = o.optJSONArray("genres")
                if (genres != null && genres.length() > 0) {
                    genreLabel = genres.optJSONObject(0)?.optString("name").orEmpty().ifBlank { "Podcast" }
                }
                if (name.isNotBlank()) {
                    out.add(
                        OnlinePodcastShow(
                            id = "itunes_" + id.ifBlank { name.hashCode().toString() },
                            name = name,
                            artist = artist,
                            feedUrl = "",
                            artworkUrlHd = artHd,
                            primaryGenre = genreLabel
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun queryItunesPodcasts(
        term: String,
        limit: Int,
        allowedGenreIds: Set<String>?,
        bannedTokens: List<String>
    ): List<OnlinePodcastShow> {
        val enc = URLEncoder.encode(term.trim(), "UTF-8")
        val url = "https://itunes.apple.com/search?term=" + enc + "&country=PL&media=podcast&entity=podcast&limit=" + limit
        val raw = httpGetText(url, timeoutMs = 5500) ?: return emptyList()
        val out = mutableListOf<OnlinePodcastShow>()
        try {
            val arr = JSONObject(raw).optJSONArray("results") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("collectionName").trim()
                val artist = o.optString("artistName").trim()
                val feedUrl = o.optString("feedUrl").trim()
                if (name.isBlank() || feedUrl.isBlank()) continue

                val combinedNorm = normPlInternal(name + " " + artist)
                if (bannedTokens.any { combinedNorm.contains(normPlInternal(it)) }) continue

                if (allowedGenreIds != null) {
                    val primaryId = o.optInt("primaryGenreId", -1).toString()
                    val genreIdsArr = o.optJSONArray("genreIds")
                    var genreMatched = allowedGenreIds.contains(primaryId)
                    if (!genreMatched && genreIdsArr != null) {
                        for (gIdx in 0 until genreIdsArr.length()) {
                            if (allowedGenreIds.contains(genreIdsArr.optString(gIdx))) {
                                genreMatched = true
                                break
                            }
                        }
                    }
                    if (!genreMatched) continue
                }

                val colId = o.optLong("collectionId", 0L)
                val artHd = o.optString("artworkUrl600").ifBlank {
                    o.optString("artworkUrl100").replace("100x100bb", "600x600bb")
                }
                val primaryGenre = o.optString("primaryGenreName", "Podcast")

                out.add(
                    OnlinePodcastShow(
                        id = "itunes_" + (if (colId > 0L) colId.toString() else feedUrl.hashCode().toString()),
                        name = name,
                        artist = artist,
                        feedUrl = feedUrl,
                        artworkUrlHd = artHd,
                        primaryGenre = translateItunesGenreToPolish(primaryGenre)
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun translateItunesGenreToPolish(en: String): String {
        val low = en.lowercase(Locale.ROOT)
        return when {
            low.contains("astronomy") -> "Astronomia i Kosmos"
            low.contains("physics") -> "Fizyka"
            low.contains("natural") || low.contains("science") -> "Nauka"
            low.contains("history") -> "Historia"
            low.contains("true crime") -> "Kryminalne"
            low.contains("news") || low.contains("politics") || low.contains("government") -> "Świat i Polityka"
            low.contains("society") || low.contains("culture") -> "Społeczeństwo i Rozmowy"
            low.contains("technology") -> "Technologia"
            low.contains("business") || low.contains("investing") -> "Biznes i Finanse"
            else -> en
        }
    }

    private fun deduplicatePodcasts(list: List<OnlinePodcastShow>): List<OnlinePodcastShow> {
        val seen = HashSet<String>()
        val out = mutableListOf<OnlinePodcastShow>()
        for (sh in list) {
            val key = normPlInternal(sh.name)
            if (key.isBlank() || seen.contains(key)) continue
            seen.add(key)
            out.add(sh)
        }
        return out
    }

    private fun encodeStations(list: List<OnlineRadioStation>): String {
        val arr = JSONArray()
        for (s in list) {
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("name", s.name)
                    put("streamUrl", s.streamUrl)
                    put("faviconUrl", s.faviconUrl)
                    put("subtitle", s.subtitle)
                    put("genreLabel", s.genreLabel)
                    put("bitrateKbps", s.bitrateKbps)
                }
            )
        }
        return arr.toString()
    }

    private fun decodeCachedStations(raw: String): List<OnlineRadioStation> {
        val out = mutableListOf<OnlineRadioStation>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    OnlineRadioStation(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        streamUrl = o.optString("streamUrl"),
                        faviconUrl = o.optString("faviconUrl"),
                        subtitle = o.optString("subtitle"),
                        genreLabel = o.optString("genreLabel"),
                        bitrateKbps = o.optInt("bitrateKbps", 128)
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun encodeShows(list: List<OnlinePodcastShow>): String {
        val arr = JSONArray()
        for (s in list) {
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("name", s.name)
                    put("artist", s.artist)
                    put("feedUrl", s.feedUrl)
                    put("artworkUrlHd", s.artworkUrlHd)
                    put("primaryGenre", s.primaryGenre)
                }
            )
        }
        return arr.toString()
    }

    private fun decodeCachedShows(raw: String): List<OnlinePodcastShow> {
        val out = mutableListOf<OnlinePodcastShow>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    OnlinePodcastShow(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        artist = o.optString("artist"),
                        feedUrl = o.optString("feedUrl"),
                        artworkUrlHd = o.optString("artworkUrlHd"),
                        primaryGenre = o.optString("primaryGenre")
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    internal fun httpGetText(urlStr: String, timeoutMs: Int = 6000): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MajsterRadio/3.2 (Android; PL)")
                setRequestProperty("Accept", "application/json, application/rss+xml, application/xml, text/xml, */*")
            }
            if (conn.responseCode !in 200..299) return null
            InputStreamReader(conn.inputStream, Charsets.UTF_8).buffered().use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }
}

// ============================================================================
// GENERATOR WEKTOROWYCH LOGOTYPÓW MAREK ORAZ PRZEZROCZYSTYCH IKON ANDROID AUTO
// ============================================================================

object CarArtGenerator {
    private val tabIconCache = ConcurrentHashMap<String, ByteArray>()
    private val brandWebpCache = ConcurrentHashMap<String, ByteArray>()

    private data class BrandColors(val topHex: String, val botHex: String, val accentHex: String)

    fun getTabIconPngBytes(iconType: String): ByteArray {
        tabIconCache.get(iconType)?.let { return it }
        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 13f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        when (iconType) {
            "FAV" -> {
                val path = Path()
                val cx = size * 0.5f
                val cy = size * 0.52f
                val outerR = size * 0.36f
                val innerR = size * 0.16f
                for (i in 0 until 10) {
                    val r = if (i % 2 == 0) outerR else innerR
                    val angle = Math.toRadians((i * 36.0) - 90.0)
                    val px = (cx + r * cos(angle)).toFloat()
                    val py = (cy + r * sin(angle)).toFloat()
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                c.drawPath(path, stroke)
            }
            "RECENT" -> {
                c.drawArc(RectF(size * 0.18f, size * 0.18f, size * 0.82f, size * 0.82f), -60f, 300f, false, stroke)
                c.drawLine(size * 0.50f, size * 0.32f, size * 0.50f, size * 0.52f, stroke)
                c.drawLine(size * 0.50f, size * 0.52f, size * 0.65f, size * 0.60f, stroke)
            }
            "RADIO" -> {
                c.drawRoundRect(RectF(size * 0.16f, size * 0.38f, size * 0.84f, size * 0.82f), 20f, 20f, stroke)
                c.drawLine(size * 0.28f, size * 0.38f, size * 0.70f, size * 0.18f, stroke)
                c.drawCircle(size * 0.64f, size * 0.60f, size * 0.10f, fill)
                c.drawLine(size * 0.26f, size * 0.54f, size * 0.44f, size * 0.54f, stroke)
                c.drawLine(size * 0.26f, size * 0.66f, size * 0.44f, size * 0.66f, stroke)
            }
            "PODCAST" -> {
                c.drawRoundRect(RectF(size * 0.38f, size * 0.18f, size * 0.62f, size * 0.56f), 24f, 24f, stroke)
                c.drawArc(RectF(size * 0.26f, size * 0.26f, size * 0.74f, size * 0.68f), 0f, 180f, false, stroke)
                c.drawLine(size * 0.50f, size * 0.68f, size * 0.50f, size * 0.84f, stroke)
                c.drawLine(size * 0.35f, size * 0.84f, size * 0.65f, size * 0.84f, stroke)
            }
            else -> {
                c.drawRoundRect(RectF(size * 0.18f, size * 0.18f, size * 0.45f, size * 0.45f), 10f, 10f, stroke)
                c.drawRoundRect(RectF(size * 0.55f, size * 0.18f, size * 0.82f, size * 0.45f), 10f, 10f, stroke)
                c.drawRoundRect(RectF(size * 0.18f, size * 0.55f, size * 0.45f, size * 0.82f), 10f, 10f, stroke)
                c.drawRoundRect(RectF(size * 0.55f, size * 0.55f, size * 0.82f, size * 0.82f), 10f, 10f, stroke)
            }
        }

        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        val bytes = bos.toByteArray()
        tabIconCache.put(iconType, bytes)
        return bytes
    }

    fun getStationOrPodcastWebpBytes(title: String, isPodcast: Boolean): ByteArray {
        val key = isPodcast.toString() + "_" + normPlInternal(title)
        brandWebpCache.get(key)?.let { return it }
        val bmp = renderBrandBitmap(title, isPodcast, sizePx = 256)
        val bos = ByteArrayOutputStream()
        val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        bmp.compress(fmt, 82, bos)
        val bytes = bos.toByteArray()
        brandWebpCache.put(key, bytes)
        return bytes
    }

    fun renderBrandBitmap(title: String, isPodcast: Boolean, sizePx: Int = 256): Bitmap {
        val s = max(96, sizePx)
        val f = s.toFloat()
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val norm = normPlInternal(title)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textAlign = Paint.Align.CENTER
        }

        if (!isPodcast) {
            when {
                norm.contains("zet") && !norm.contains("chill") -> {
                    bgPaint.color = Color.parseColor("#E30613")
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    txtPaint.color = Color.WHITE
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                    txtPaint.textSize = f * 0.15f
                    c.drawText("radio", f * 0.56f, f * 0.36f, txtPaint)
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
                    txtPaint.textSize = f * 0.36f
                    c.drawText("ZET", f * 0.50f, f * 0.72f, txtPaint)
                    return bmp
                }
                norm.contains("eska") -> {
                    bgPaint.color = Color.parseColor("#F5F7FA")
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    txtPaint.color = Color.parseColor("#0066CC")
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    txtPaint.textSize = f * 0.29f
                    c.drawText("eska", f * 0.53f, f * 0.58f, txtPaint)
                    val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF6B00") }
                    c.drawRoundRect(RectF(f * 0.20f, f * 0.67f, f * 0.84f, f * 0.74f), f * 0.04f, f * 0.04f, accent)
                    return bmp
                }
                norm.contains("zlote przeboje") -> {
                    bgPaint.shader = LinearGradient(0f, 0f, f, f, Color.parseColor("#7E22CE"), Color.parseColor("#4C1D95"), Shader.TileMode.CLAMP)
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    txtPaint.color = Color.WHITE
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    txtPaint.textSize = f * 0.14f
                    c.drawText("RADIO ZŁOTE", f * 0.50f, f * 0.45f, txtPaint)
                    txtPaint.textSize = f * 0.16f
                    c.drawText("PRZEBOJE", f * 0.50f, f * 0.65f, txtPaint)
                    return bmp
                }
                norm.contains("plus") -> {
                    bgPaint.color = Color.parseColor("#F6ECE6")
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    txtPaint.color = Color.parseColor("#D51317")
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
                    txtPaint.textSize = f * 0.28f
                    c.drawText("Plus", f * 0.50f, f * 0.55f, txtPaint)
                    txtPaint.textSize = f * 0.11f
                    c.drawText("96,5 FM", f * 0.50f, f * 0.74f, txtPaint)
                    return bmp
                }
                norm.contains("vox") -> {
                    bgPaint.shader = LinearGradient(0f, 0f, 0f, f, Color.parseColor("#0072FF"), Color.parseColor("#0037B3"), Shader.TileMode.CLAMP)
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    txtPaint.color = Color.WHITE
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    txtPaint.textSize = f * 0.13f
                    c.drawText("RADIO", f * 0.50f, f * 0.34f, txtPaint)
                    txtPaint.textSize = f * 0.31f
                    c.drawText("VOX", f * 0.50f, f * 0.65f, txtPaint)
                    return bmp
                }
                norm.contains("melo") -> {
                    bgPaint.color = Color.parseColor("#C8FF00")
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    txtPaint.color = Color.parseColor("#1E1B4B")
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    txtPaint.textSize = f * 0.26f
                    c.drawText("melo.", f * 0.50f, f * 0.58f, txtPaint)
                    return bmp
                }
                norm.contains("rmf") -> {
                    bgPaint.color = Color.parseColor("#FFD100")
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    txtPaint.color = Color.parseColor("#003399")
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
                    txtPaint.textSize = f * 0.28f
                    c.drawText("RMF", f * 0.50f, f * 0.56f, txtPaint)
                    txtPaint.textSize = f * 0.13f
                    val sub = if (norm.contains("maxx")) "MAXX" else if (norm.contains("classic")) "CLASSIC" else "FM"
                    c.drawText(sub, f * 0.50f, f * 0.76f, txtPaint)
                    return bmp
                }
                norm.contains("357") -> {
                    bgPaint.color = Color.parseColor("#1C1917")
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF6B00") }
                    c.drawRoundRect(RectF(f * 0.18f, f * 0.26f, f * 0.82f, f * 0.74f), f * 0.08f, f * 0.08f, box)
                    txtPaint.color = Color.WHITE
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    txtPaint.textSize = f * 0.28f
                    c.drawText("357", f * 0.50f, f * 0.60f, txtPaint)
                    return bmp
                }
                norm.contains("nowy swiat") || norm == "rns" -> {
                    bgPaint.color = Color.parseColor("#111827")
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    txtPaint.color = Color.parseColor("#F43F5E")
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    txtPaint.textSize = f * 0.29f
                    c.drawText("RNŚ", f * 0.50f, f * 0.58f, txtPaint)
                    return bmp
                }
                norm.contains("antyradio") -> {
                    bgPaint.color = Color.parseColor("#141417")
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    txtPaint.color = Color.parseColor("#EF4444")
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    txtPaint.textSize = f * 0.20f
                    c.drawText("ANTY", f * 0.50f, f * 0.48f, txtPaint)
                    txtPaint.color = Color.WHITE
                    txtPaint.textSize = f * 0.18f
                    c.drawText("RADIO", f * 0.50f, f * 0.70f, txtPaint)
                    return bmp
                }
                norm.contains("tok") -> {
                    bgPaint.color = Color.parseColor("#00384D")
                    c.drawRect(0f, 0f, f, f, bgPaint)
                    txtPaint.color = Color.parseColor("#FACC15")
                    txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    txtPaint.textSize = f * 0.26f
                    c.drawText("TOK", f * 0.50f, f * 0.52f, txtPaint)
                    txtPaint.color = Color.WHITE
                    txtPaint.textSize = f * 0.16f
                    c.drawText("FM", f * 0.50f, f * 0.74f, txtPaint)
                    return bmp
                }
            }
        }

        val palettes = listOf(
            BrandColors("#1E293B", "#0F172A", "#FF8C00"),
            BrandColors("#172554", "#0B1120", "#38BDF8"),
            BrandColors("#3B0764", "#1E1B4B", "#C084FC"),
            BrandColors("#064E3B", "#022C22", "#34D399"),
            BrandColors("#450A0A", "#1C0606", "#F87171"),
            BrandColors("#27272A", "#09090B", "#FBBF24")
        )
        val chosen = palettes.get(abs(norm.hashCode()) % palettes.size)
        bgPaint.shader = LinearGradient(0f, 0f, f, f, Color.parseColor(chosen.topHex), Color.parseColor(chosen.botHex), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, f, f, bgPaint)

        val words = title.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val line1 = words.getOrNull(0)?.take(10)?.uppercase(Locale.getDefault()).orEmpty()
        val line2 = words.getOrNull(1)?.take(11)?.uppercase(Locale.getDefault()).orEmpty()

        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(chosen.accentHex) }
        c.drawRoundRect(RectF(f * 0.18f, f * 0.20f, f * 0.46f, f * 0.25f), f * 0.03f, f * 0.03f, barPaint)

        txtPaint.color = Color.WHITE
        txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        if (line2.isNotBlank()) {
            txtPaint.textSize = f * 0.16f
            c.drawText(line1, f * 0.50f, f * 0.50f, txtPaint)
            txtPaint.color = Color.parseColor(chosen.accentHex)
            txtPaint.textSize = f * 0.15f
            c.drawText(line2, f * 0.50f, f * 0.70f, txtPaint)
        } else {
            txtPaint.textSize = f * 0.20f
            c.drawText(line1.ifBlank { "AUDIO" }, f * 0.50f, f * 0.58f, txtPaint)
        }
        return bmp
    }
}

// ============================================================================
// WRAPPER MEDIA3 (KIEROWNICA ANDROID AUTO + 1x KLIK SŁUCHAWKI GALAXY BUDS+)
// ============================================================================

@OptIn(UnstableApi::class)
class MajsterAutoForwardingPlayer(
    private val serviceContext: Context,
    delegate: Player,
    private val sessionProvider: () -> MediaLibraryService.MediaLibrarySession?
) : ForwardingPlayer(delegate) {

    override fun getAvailableCommands(): Player.Commands {
        return super.getAvailableCommands()
            .buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .add(Player.COMMAND_PLAY_PAUSE)
            .build()
    }

    override fun isCommandAvailable(command: Int): Boolean {
        return when (command) {
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_PLAY_PAUSE -> true
            else -> super.isCommandAvailable(command)
        }
    }

    override fun seekToNext() = RadioCommander.nextStationOrSkip(serviceContext)
    override fun seekToNextMediaItem() = RadioCommander.nextStationOrSkip(serviceContext)
    override fun seekToPrevious() = RadioCommander.prevStationOrSkip(serviceContext)
    override fun seekToPreviousMediaItem() = RadioCommander.prevStationOrSkip(serviceContext)

    override fun play() {
        if (isBluetoothAvrcpSingleClick()) {
            RadioCommander.notifyBtVoiceSessionStarting()
            JoiAssistant.triggerHeadsetTouchListen(serviceContext)
            return
        }
        super.play()
    }

    override fun pause() {
        if (isBluetoothAvrcpSingleClick()) {
            RadioCommander.notifyBtVoiceSessionStarting()
            JoiAssistant.triggerHeadsetTouchListen(serviceContext)
            return
        }
        super.pause()
    }

    private fun isBluetoothAvrcpSingleClick(): Boolean {
        if (isCarModeActive(serviceContext)) return false
        val callerPkg = sessionProvider()?.controllerForCurrentRequest?.packageName.orEmpty().lowercase(Locale.ROOT)
        if (callerPkg.isBlank()) return false
        if (callerPkg.contains("systemui") || callerPkg.contains("majsterradio") || callerPkg.contains("gearhead") || callerPkg.contains("car")) {
            return false
        }
        val isBtCaller = callerPkg.contains("bluetooth") || callerPkg.contains("android.media.session")
        return isBtCaller && RadioCommander.hasConnectedBluetoothHeadset(serviceContext)
    }
}

// ============================================================================
// GŁÓWNY KONTROLER AUDIO, RSS, METADANYCH ICY, SIECI LTE I ROUTINGU A2DP BUDS+
// ============================================================================

@OptIn(UnstableApi::class)
object RadioCommander {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newFixedThreadPool(4)

    var player: ExoPlayer? = null
        private set

    private var appContext: Context? = null
    private var mediaControllerBound = false

    var uiListener: (() -> Unit)? = null

    var isPodcastMode: Boolean = false
    var currentPresetIndex: Int = 0
    var currentTitle: String = Catalog.radios.first().name
    var currentSubtitle: String = Catalog.radios.first().subtitle
    var currentLiveStreamTitle: String = ""
    var currentDescription: String = "Transmisja radiowa na żywo."
    var currentRadioGenre: String = "Polska • Na żywo"
    var currentStreamBitrateKbps: Int = 128
    var currentArtworkUrl: String = ""
    var statusMessage: String = "Gotowy."

    var currentEpisode: EpisodeItem? = null
    var currentPodcastPreset: PodcastPreset? = null
    var currentOnlineStation: OnlineRadioStation? = null
    var currentOnlinePodcastShow: OnlinePodcastShow? = null
    var lastFetchedEpisodes: List<EpisodeItem> = emptyList()
    var radioSessionStartedAtMs: Long = 0L

    private val recentRadioTracks = ArrayDeque<String>()
    private var playbackSpeed: Float = 1.0f
    private var sleepTimerDeadlineMs: Long = 0L
    private var normalVolume: Float = 1.0f
    private var isDucked: Boolean = false
    private var wasPlayingBeforeBtVoice: Boolean = false
    private var pausedDueToNetworkLoss: Boolean = false
    private var networkCallbackRegistered: Boolean = false

    val isPlaying: Boolean
        get() = player?.isPlaying == true

    private val progressSaveTicker = object : Runnable {
        override fun run() {
            val ctx = appContext
            val p = player
            if (sleepTimerDeadlineMs > 0L && System.currentTimeMillis() >= sleepTimerDeadlineMs) {
                sleepTimerDeadlineMs = 0L
                p?.pause()
                statusMessage = "Wyłącznik czasowy zatrzymał odtwarzanie."
                notifyUiChanged()
            }
            if (ctx != null && p != null && isPodcastMode && p.isPlaying) {
                val ep = currentEpisode
                if (ep != null && p.currentPosition > 2000L) {
                    PodcastHistoryStore.saveProgress(
                        ctx = ctx,
                        podcastName = currentSubtitle,
                        episodeTitle = ep.title,
                        audioUrl = ep.audioUrl,
                        positionMs = p.currentPosition,
                        durationMs = if (p.duration > 0L) p.duration else ep.durationSec * 1000L,
                        pubDate = ep.pubDate,
                        description = ep.shortDescription.ifBlank { ep.description },
                        imageUrl = ep.imageUrl.ifBlank { currentArtworkUrl }
                    )
                }
            }
            mainHandler.postDelayed(this, 5000L)
        }
    }

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (player != null) return

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 180_000, 2_000, 4_500)
            .build()

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("MajsterRadio/3.2 (Android; ExoPlayer)")
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(12_000)
            .setAllowCrossProtocolRedirects(true)

        val exo = ExoPlayer.Builder(app)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(app).setDataSourceFactory(httpFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) pausedDueToNetworkLoss = false
                notifyUiChanged()
            }

            override fun onMetadata(metadata: Metadata) {
                for (i in 0 until metadata.length()) {
                    val entry = metadata.get(i)
                    if (entry is IcyInfo) {
                        val rawTrack = entry.title?.trim().orEmpty()
                        if (rawTrack.length >= 3 && !rawTrack.equals(currentTitle, ignoreCase = true)) {
                            currentLiveStreamTitle = rawTrack
                            if (recentRadioTracks.firstOrNull() != rawTrack) {
                                recentRadioTracks.addFirst(rawTrack)
                                while (recentRadioTracks.size > 6) recentRadioTracks.removeLast()
                            }
                            notifyUiChanged()
                        }
                    }
                }
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                val streamTitle = mediaMetadata.title?.toString()?.trim().orEmpty()
                if (!isPodcastMode && streamTitle.length >= 3 && !streamTitle.equals(currentTitle, ignoreCase = true)) {
                    currentLiveStreamTitle = streamTitle
                    notifyUiChanged()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val ctx = appContext ?: return
                if (!hasActiveInternet(ctx)) {
                    pausedDueToNetworkLoss = true
                    statusMessage = "Brak zasięgu — wznowię automatycznie po powrocie sieci..."
                } else {
                    statusMessage = "Ponawiam połączenie ze strumieniem..."
                }
                notifyUiChanged()
            }
        })

        player = exo
        registerConnectivityWatcher(app)
        bindForegroundMediaController(app)

        mainHandler.removeCallbacks(progressSaveTicker)
        mainHandler.postDelayed(progressSaveTicker, 5000L)
    }

    private fun bindForegroundMediaController(ctx: Context) {
        if (mediaControllerBound) return
        mediaControllerBound = true
        try {
            val token = SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))
            MediaController.Builder(ctx, token).buildAsync()
        } catch (_: Throwable) {
            mediaControllerBound = false
        }
    }

    private fun registerConnectivityWatcher(ctx: Context) {
        if (networkCallbackRegistered) return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    mainHandler.postDelayed({
                        if (pausedDueToNetworkLoss) {
                            pausedDueToNetworkLoss = false
                            statusMessage = "Zasięg odzyskany — wznawiam odtwarzanie..."
                            val p = player
                            if (p != null) {
                                if (isPodcastMode && currentEpisode != null) {
                                    val saved = PodcastHistoryStore.getProgressForUrl(ctx, currentEpisode!!.audioUrl)
                                    val pos = saved?.positionMs ?: p.currentPosition
                                    p.seekTo(max(0L, pos))
                                }
                                p.prepare()
                                p.play()
                            }
                            notifyUiChanged()
                        }
                    }, 900L)
                }

                override fun onLost(network: Network) {
                    mainHandler.post {
                        if (!hasActiveInternet(ctx) && player?.isPlaying == true) {
                            pausedDueToNetworkLoss = true
                        }
                    }
                }
            })
            networkCallbackRegistered = true
        } catch (_: Throwable) {
        }
    }

    private fun hasActiveInternet(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }

    fun notifyUiChanged() {
        mainHandler.post { uiListener?.invoke() }
    }

    fun getRecentRadioTracks(): List<String> = recentRadioTracks.toList()

    fun setAudioDucked(ducked: Boolean) {
        mainHandler.post {
            val p = player ?: return@post
            if (ducked && !isDucked) {
                normalVolume = p.volume.coerceIn(0.2f, 1.0f)
                isDucked = true
                p.volume = 0.14f
            } else if (!ducked && isDucked) {
                isDucked = false
                p.volume = normalVolume
            }
        }
    }

    fun setVolumePercent(percent: Int) {
        mainHandler.post {
            val v = (percent.coerceIn(0, 100) / 100f)
            normalVolume = v
            if (!isDucked) player?.volume = v
            notifyUiChanged()
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.75f, 2.25f)
        playbackSpeed = clamped
        mainHandler.post {
            player?.playbackParameters = PlaybackParameters(clamped)
            notifyUiChanged()
        }
    }

    fun getPlaybackSpeed(): Float = playbackSpeed

    fun setSleepTimerMinutes(minutes: Int) {
        sleepTimerDeadlineMs = if (minutes <= 0) 0L else System.currentTimeMillis() + (minutes * 60_000L)
        statusMessage = if (minutes <= 0) "Wyłącznik czasowy wyłączony." else "Wyłącznik czasowy: " + minutes + " min."
        notifyUiChanged()
    }

    fun getRemainingSleepMinutes(): Int {
        if (sleepTimerDeadlineMs <= 0L) return 0
        val diff = sleepTimerDeadlineMs - System.currentTimeMillis()
        return if (diff <= 0L) 0 else ((diff + 59_999L) / 60_000L).toInt()
    }

    // ------------------------------------------------------------------------
    // OBSŁUGA POWROTU DŹWIĘKU STEREO A2DP NA SŁUCHAWKI BLUETOOTH PO KOMENDZIE JOI
    // ------------------------------------------------------------------------

    fun hasConnectedBluetoothHeadset(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun notifyBtVoiceSessionStarting() {
        mainHandler.post {
            val p = player ?: return@post
            wasPlayingBeforeBtVoice = p.isPlaying
            if (p.isPlaying) {
                p.pause()
            }
        }
    }

    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context, shouldResumePlayback: Boolean = true) {
        val app = ctx.applicationContext
        mainHandler.postDelayed({
            val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            try {
                if (am != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        am.clearCommunicationDevice()
                    }
                    @Suppress("DEPRECATION")
                    if (am.isBluetoothScoOn) {
                        am.stopBluetoothSco()
                        am.isBluetoothScoOn = false
                    }
                    am.mode = AudioManager.MODE_NORMAL
                }
            } catch (_: Throwable) {
            }

            val a2dpDevice = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }

            val p = player
            if (p != null) {
                if (a2dpDevice != null) {
                    try {
                        p.setPreferredAudioDevice(a2dpDevice)
                    } catch (_: Throwable) {
                    }
                }
                isDucked = false
                p.volume = normalVolume.coerceIn(0.25f, 1.0f)
                if (shouldResumePlayback && (wasPlayingBeforeBtVoice || p.isPlaying)) {
                    p.pause()
                    mainHandler.postDelayed({
                        p.play()
                        wasPlayingBeforeBtVoice = false
                        notifyUiChanged()
                    }, 180L)
                } else {
                    wasPlayingBeforeBtVoice = false
                }
            }
        }, 520L)
    }

    // ------------------------------------------------------------------------
    // ODTWARZANIE RADIA I PODCASTÓW
    // ------------------------------------------------------------------------

    private fun ensureServiceStarted(ctx: Context) {
        try {
            val intent = Intent(ctx.applicationContext, PlaybackService::class.java)
            ctx.applicationContext.startService(intent)
        } catch (_: Throwable) {
        }
    }

    fun togglePlayPause(ctx: Context? = appContext) {
        if (ctx != null) init(ctx)
        mainHandler.post {
            val p = player ?: return@post
            if (p.isPlaying) {
                p.pause()
            } else {
                if (p.mediaItemCount == 0 && ctx != null) {
                    playRadioPreset(ctx, currentPresetIndex)
                } else {
                    p.prepare()
                    p.play()
                }
            }
            notifyUiChanged()
        }
    }

    fun pause() {
        wasPlayingBeforeBtVoice = false
        mainHandler.post {
            player?.pause()
            notifyUiChanged()
        }
    }

    fun play() {
        mainHandler.post {
            player?.prepare()
            player?.play()
            notifyUiChanged()
        }
    }

    fun playRadioPreset(ctx: Context, index: Int) {
        init(ctx)
        val presets = Catalog.radios
        if (presets.isEmpty()) return
        val safeIdx = ((index % presets.size) + presets.size) % presets.size
        val preset = presets.get(safeIdx)
        currentPresetIndex = safeIdx
        val online = Catalog.toOnlineStation(preset)
        if (online.streamUrl.isNotBlank()) {
            playOnlineStation(ctx, online)
        } else {
            playAndSearchOnlineRadio(ctx, preset.searchQuery.ifBlank { preset.name })
        }
    }

    fun playPreset(ctx: Context, preset: RadioPreset) {
        val idx = Catalog.radios.indexOfFirst { it.name.equals(preset.name, ignoreCase = true) }
        if (idx >= 0) {
            playRadioPreset(ctx, idx)
        } else {
            playOnlineStation(ctx, Catalog.toOnlineStation(preset))
        }
    }

    fun playOnlineStation(ctx: Context, station: OnlineRadioStation) {
        init(ctx)
        ensureServiceStarted(ctx)
        OnlineCatalogRepository.registerStation(station)
        FavoritesAndRecentsStore.recordRecentRadio(ctx, station)

        isPodcastMode = false
        currentOnlineStation = station
        currentEpisode = null
        currentTitle = station.name
        currentSubtitle = station.subtitle.ifBlank { "Polska • Na żywo" }
        currentRadioGenre = station.genreLabel
        currentStreamBitrateKbps = station.bitrateKbps
        currentArtworkUrl = station.faviconUrl
        currentLiveStreamTitle = ""
        currentDescription = "Transmisja na żywo • " + station.genreLabel + " (" + station.bitrateKbps + " kbps)"
        radioSessionStartedAtMs = System.currentTimeMillis()
        recentRadioTracks.clear()
        statusMessage = "Łączenie ze stacją: " + station.name

        if (station.streamUrl.isBlank()) {
            playAndSearchOnlineRadio(ctx, station.name)
            return
        }

        mainHandler.post {
            val p = player ?: return@post
            setPlaybackSpeed(1.0f)
            val item = buildPlayableMediaItem(
                mediaId = "online_radio:" + station.id,
                uri = station.streamUrl,
                title = station.name,
                subtitle = currentSubtitle,
                artworkUrl = station.faviconUrl,
                isPodcast = false,
                ctx = ctx
            )
            p.setMediaItem(item)
            p.prepare()
            p.play()
            wasPlayingBeforeBtVoice = true
            notifyUiChanged()
        }
    }

    fun playStreamUrl(
        ctx: Context,
        title: String,
        subtitle: String,
        url: String,
        isPodcast: Boolean = false
    ) {
        if (!isPodcast) {
            playOnlineStation(
                ctx,
                OnlineRadioStation(
                    id = "direct_" + url.hashCode(),
                    name = title,
                    streamUrl = url,
                    subtitle = subtitle
                )
            )
        } else {
            playPodcastEpisode(
                ctx = ctx,
                podcastName = subtitle,
                episode = EpisodeItem(title = title, audioUrl = url, podcastName = subtitle)
            )
        }
    }

    fun jumpToRadioLiveEdge(ctx: Context? = appContext) {
        val c = ctx ?: return
        val st = currentOnlineStation
        if (!isPodcastMode && st != null) {
            playOnlineStation(c, st)
        } else {
            mainHandler.post {
                player?.seekToDefaultPosition()
                player?.play()
            }
        }
    }

    fun playAndSearchOnlineRadio(
        ctx: Context,
        query: String,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        init(ctx)
        statusMessage = "Szukam stacji: " + query
        notifyUiChanged()
        ioExecutor.execute {
            val found = OnlineCatalogRepository.searchRadiosOnline(query, limit = 8)
            val best = found.firstOrNull { it.streamUrl.isNotBlank() }
            mainHandler.post {
                if (best != null) {
                    playOnlineStation(ctx, best)
                    onResult?.invoke(true, best.name)
                } else {
                    statusMessage = "Nie znaleziono stacji: " + query
                    notifyUiChanged()
                    onResult?.invoke(false, query)
                }
            }
        }
    }

    fun playPodcastEpisode(
        ctx: Context,
        podcastName: String,
        episode: EpisodeItem,
        startPositionMs: Long = -1L
    ) {
        init(ctx)
        ensureServiceStarted(ctx)

        isPodcastMode = true
        val resolvedPodcastName = podcastName.ifBlank { episode.podcastName.ifBlank { "Podcast" } }
        val enrichedEp = episode.copy(podcastName = resolvedPodcastName)
        currentEpisode = enrichedEp
        currentTitle = enrichedEp.title
        currentSubtitle = resolvedPodcastName
        currentDescription = enrichedEp.description.ifBlank { enrichedEp.shortDescription.ifBlank { resolvedPodcastName } }
        currentArtworkUrl = enrichedEp.imageUrl.ifBlank { currentOnlinePodcastShow?.artworkUrlHd.orEmpty() }
        currentLiveStreamTitle = ""
        statusMessage = "Odtwarzam odcinek: " + enrichedEp.title

        val resumeMs = if (startPositionMs >= 0L) {
            startPositionMs
        } else {
            PodcastHistoryStore.getProgressForUrl(ctx, enrichedEp.audioUrl)?.positionMs ?: 0L
        }

        mainHandler.post {
            val p = player ?: return@post
            val item = buildPlayableMediaItem(
                mediaId = "pod_ep_url:" + enrichedEp.audioUrl,
                uri = enrichedEp.audioUrl,
                title = enrichedEp.title,
                subtitle = resolvedPodcastName,
                artworkUrl = currentArtworkUrl,
                isPodcast = true,
                ctx = ctx,
                episode = enrichedEp
            )
            if (resumeMs > 3000L) {
                p.setMediaItem(item, resumeMs)
            } else {
                p.setMediaItem(item)
            }
            p.playbackParameters = PlaybackParameters(playbackSpeed)
            p.prepare()
            p.play()
            wasPlayingBeforeBtVoice = true
            notifyUiChanged()
        }
    }

    fun playPodcastChannelLatest(
        ctx: Context,
        preset: PodcastPreset,
        onDone: ((Boolean, String) -> Unit)? = null
    ) {
        init(ctx)
        currentPodcastPreset = preset
        statusMessage = "Pobieram odcinki: " + preset.name
        notifyUiChanged()
        ioExecutor.execute {
            val episodes = fetchPodcastEpisodes(preset)
            lastFetchedEpisodes = episodes
            val first = episodes.firstOrNull()
            mainHandler.post {
                if (first != null) {
                    playPodcastEpisode(ctx, preset.name, first)
                    onDone?.invoke(true, first.title)
                } else {
                    statusMessage = "Nie udało się pobrać odcinków: " + preset.name
                    notifyUiChanged()
                    onDone?.invoke(false, preset.name)
                }
            }
        }
    }

    fun resumeLastPodcast(ctx: Context): Boolean {
        val last = PodcastHistoryStore.getLastPlayed(ctx) ?: return false
        val ep = EpisodeItem(
            title = last.episodeTitle,
            audioUrl = last.audioUrl,
            pubDate = last.pubDate,
            podcastName = last.podcastName,
            description = last.description,
            shortDescription = makeShortSnippet(last.description),
            durationSec = last.durationMs / 1000L,
            durationLabel = formatDurationPolish(last.durationMs / 1000L),
            imageUrl = last.imageUrl
        )
        playPodcastEpisode(ctx, last.podcastName, ep, startPositionMs = last.positionMs)
        return true
    }

    fun seekRelativeMs(deltaMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            val dur = p.duration
            val target = (p.currentPosition + deltaMs).let { raw ->
                if (dur > 0L) raw.coerceIn(0L, dur) else max(0L, raw)
            }
            p.seekTo(target)
            notifyUiChanged()
        }
    }

    fun seekToMs(posMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            p.seekTo(max(0L, posMs))
            notifyUiChanged()
        }
    }

    fun nextStationOrSkip(ctx: Context) {
        if (isPodcastMode) {
            seekRelativeMs(30_000L)
        } else {
            val favs = FavoritesAndRecentsStore.getFavoriteRadios(ctx)
            if (favs.size >= 2) {
                val curNorm = normPlInternal(currentTitle)
                val idx = favs.indexOfFirst { normPlInternal(it.name) == curNorm }
                val nextIdx = if (idx >= 0) (idx + 1) % favs.size else 0
                playOnlineStation(ctx, favs.get(nextIdx))
            } else {
                playRadioPreset(ctx, currentPresetIndex + 1)
            }
        }
    }

    fun prevStationOrSkip(ctx: Context) {
        if (isPodcastMode) {
            seekRelativeMs(-15_000L)
        } else {
            val favs = FavoritesAndRecentsStore.getFavoriteRadios(ctx)
            if (favs.size >= 2) {
                val curNorm = normPlInternal(currentTitle)
                val idx = favs.indexOfFirst { normPlInternal(it.name) == curNorm }
                val prevIdx = if (idx > 0) idx - 1 else favs.size - 1
                playOnlineStation(ctx, favs.get(prevIdx))
            } else {
                playRadioPreset(ctx, currentPresetIndex - 1)
            }
        }
    }

    // ------------------------------------------------------------------------
    // PARSER KANAŁÓW RSS Z PEŁNYMI OPISAMI, CZASEM TRWANIA I OKŁADKAMI HD
    // ------------------------------------------------------------------------

    fun fetchPodcastEpisodes(preset: PodcastPreset): List<EpisodeItem> {
        for (rss in preset.rssUrls) {
            val list = fetchEpisodesFromFeedUrl(rss, preset.name)
            if (list.isNotEmpty()) return list
        }
        val feed = findFeedViaItunes(preset.itunesQuery.ifBlank { preset.name })
        if (!feed.isNullOrBlank()) {
            return fetchEpisodesFromFeedUrl(feed, preset.name)
        }
        return emptyList()
    }

    fun fetchEpisodesForOnlineShow(show: OnlinePodcastShow): List<EpisodeItem> {
        var feed = show.feedUrl
        if (feed.isBlank()) {
            feed = findFeedViaItunes(show.name + " " + show.artist).orEmpty()
        }
        if (feed.isBlank()) return emptyList()
        val parsed = fetchEpisodesFromFeedUrl(feed, show.name, fallbackChannelImage = show.artworkUrlHd)
        lastFetchedEpisodes = parsed
        currentOnlinePodcastShow = show.copy(feedUrl = feed)
        return parsed
    }

    fun findFeedViaItunes(query: String): String? {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "https://itunes.apple.com/search?term=" + enc + "&country=PL&media=podcast&entity=podcast&limit=5"
        val txt = OnlineCatalogRepository.httpGetText(url, timeoutMs = 5500) ?: return null
        return try {
            val arr = JSONObject(txt).optJSONArray("results") ?: return null
            if (arr.length() == 0) return null
            arr.optJSONObject(0)?.optString("feedUrl")?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    fun fetchEpisodesFromFeedUrl(
        feedUrl: String,
        podcastName: String,
        fallbackChannelImage: String = ""
    ): List<EpisodeItem> {
        val xml = OnlineCatalogRepository.httpGetText(feedUrl, timeoutMs = 8000) ?: return emptyList()
        return parseRssFeed(xml, podcastName, fallbackChannelImage)
    }

    fun parseRssFeed(
        xml: String,
        podcastName: String = "",
        fallbackChannelImage: String = ""
    ): List<EpisodeItem> {
        val episodes = mutableListOf<EpisodeItem>()
        try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))

            var channelImage = fallbackChannelImage
            var inItem = false
            var inChannelImageTag = false
            var title = ""
            var audioUrl = ""
            var pubDateRaw = ""
            var descriptionRaw = ""
            var contentEncodedRaw = ""
            var itunesSummaryRaw = ""
            var durationRaw = ""
            var itemImage = ""

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.lowercase(Locale.ROOT)
                        if (tag == "item" || tag == "entry") {
                            inItem = true
                            title = ""
                            audioUrl = ""
                            pubDateRaw = ""
                            descriptionRaw = ""
                            contentEncodedRaw = ""
                            itunesSummaryRaw = ""
                            durationRaw = ""
                            itemImage = ""
                        } else if (!inItem && tag == "image") {
                            inChannelImageTag = true
                        } else if (!inItem && (tag == "itunes:image" || tag.endsWith(":image"))) {
                            val href = parser.getAttributeValue(null, "href").orEmpty()
                            if (href.startsWith("http")) channelImage = href
                        } else if (!inItem && inChannelImageTag && tag == "url") {
                            val u = safeNextText(parser).trim()
                            if (u.startsWith("http") && channelImage.isBlank()) channelImage = u
                        } else if (inItem) {
                            when {
                                tag == "title" -> title = safeNextText(parser).trim()
                                tag == "enclosure" -> {
                                    val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                    if (u.startsWith("http")) audioUrl = u
                                }
                                tag == "link" && audioUrl.isBlank() -> {
                                    val href = parser.getAttributeValue(null, "href").orEmpty().trim()
                                    val rel = parser.getAttributeValue(null, "rel").orEmpty()
                                    if (href.startsWith("http") && (rel == "enclosure" || href.contains(".mp3") || href.contains(".m4a"))) {
                                        audioUrl = href
                                    }
                                }
                                tag == "pubdate" || tag == "published" -> pubDateRaw = safeNextText(parser).trim()
                                tag == "description" -> descriptionRaw = safeNextText(parser)
                                tag == "content:encoded" || tag.endsWith(":encoded") -> contentEncodedRaw = safeNextText(parser)
                                tag == "itunes:summary" || tag.endsWith(":summary") -> itunesSummaryRaw = safeNextText(parser)
                                tag == "itunes:duration" || tag.endsWith(":duration") -> durationRaw = safeNextText(parser).trim()
                                tag == "itunes:image" || tag == "media:thumbnail" || tag.endsWith(":image") -> {
                                    val href = (parser.getAttributeValue(null, "href") ?: parser.getAttributeValue(null, "url")).orEmpty().trim()
                                    if (href.startsWith("http")) itemImage = href
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val tag = parser.name.lowercase(Locale.ROOT)
                        if (tag == "image" && !inItem) {
                            inChannelImageTag = false
                        } else if ((tag == "item" || tag == "entry") && inItem) {
                            inItem = false
                            if (title.isNotBlank() && audioUrl.isNotBlank()) {
                                val richestRaw = when {
                                    contentEncodedRaw.length > descriptionRaw.length -> contentEncodedRaw
                                    descriptionRaw.isNotBlank() -> descriptionRaw
                                    else -> itunesSummaryRaw
                                }
                                val cleanFull = stripHtmlKeepParagraphs(richestRaw)
                                val shortDesc = makeShortSnippet(cleanFull)
                                val (epochMs, prettyDate) = parseRssPubDate(pubDateRaw)
                                val durSec = parseItunesDurationToSec(durationRaw)
                                val durLabel = formatDurationPolish(durSec)
                                val img = itemImage.ifBlank { channelImage }

                                episodes.add(
                                    EpisodeItem(
                                        title = stripHtmlKeepParagraphs(title).replace("\n", " "),
                                        audioUrl = audioUrl,
                                        pubDate = prettyDate,
                                        pubEpochMs = epochMs,
                                        podcastName = podcastName,
                                        description = cleanFull,
                                        shortDescription = shortDesc,
                                        durationSec = durSec,
                                        durationLabel = durLabel,
                                        imageUrl = img
                                    )
                                )
                                if (episodes.size >= 85) break
                            }
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Throwable) {
        }
        return episodes
    }

    private fun safeNextText(parser: XmlPullParser): String {
        return try {
            parser.nextText() ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    internal fun buildPlayableMediaItem(
        mediaId: String,
        uri: String,
        title: String,
        subtitle: String,
        artworkUrl: String,
        isPodcast: Boolean,
        ctx: Context,
        episode: EpisodeItem? = null
    ): MediaItem {
        val extras = Bundle().apply {
            putBoolean("extra_is_podcast", isPodcast)
            putString("extra_stream_url", uri)
            putString("extra_artwork_hd", artworkUrl)
            putString("extra_genre", if (isPodcast) subtitle else currentRadioGenre)
            putInt("extra_bitrate", currentStreamBitrateKbps)
            val isFav = if (isPodcast) {
                FavoritesAndRecentsStore.isFavoritePodcast(ctx, subtitle)
            } else {
                FavoritesAndRecentsStore.isFavoriteRadio(ctx, title)
            }
            putBoolean("extra_is_fav", isFav)
            if (episode != null) {
                putString("extra_full_desc", episode.description)
                putString("extra_short_desc", episode.shortDescription)
                putString("extra_duration_label", episode.durationLabel)
                putString("extra_pub_date", episode.pubDate)
                putLong("extra_duration_sec", episode.durationSec)
            } else {
                putString("extra_full_desc", currentDescription)
            }
        }

        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setArtist(subtitle)
            .setStation(if (!isPodcast) title else null)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setExtras(extras)

        if (artworkUrl.startsWith("http")) {
            metaBuilder.setArtworkUri(Uri.parse(artworkUrl))
        } else {
            val webp = CarArtGenerator.getStationOrPodcastWebpBytes(title, isPodcast)
            metaBuilder.setArtworkData(webp, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(uri)
            .setRequestMetadata(
                MediaItem.RequestMetadata.Builder()
                    .setMediaUri(Uri.parse(uri))
                    .build()
            )
            .setMediaMetadata(metaBuilder.build())
            .build()
    }
}

// ============================================================================
// USŁUGA MEDIÓW ANDROID AUTO + TELEFON (MEDIA3 MEDIALIBRARYSERVICE)
// ============================================================================

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {

    companion object {
        const val ROOT_ID = "MAJSTER_ROOT"
        const val TAB_FAV_RADIOS = "TAB_FAV_RADIOS"
        const val TAB_RECENT_RADIOS = "TAB_RECENT_RADIOS"
        const val TAB_ALL_RADIOS = "TAB_ALL_RADIOS"
        const val TAB_PODCASTS_ROOT = "TAB_PODCASTS_ROOT"

        const val POD_FAVORITES = "POD_FAVORITES"
        const val POD_RECENT = "POD_RECENT"
        const val POD_CATALOG = "POD_CATALOG"

        const val CMD_TOGGLE_FAV = "ACTION_TOGGLE_FAVORITE"
        const val CMD_SET_SPEED = "ACTION_SET_SPEED"
        const val CMD_SET_SLEEP = "ACTION_SET_SLEEP_TIMER"
        const val CMD_JUMP_LIVE = "ACTION_JUMP_LIVE"

        private const val EXTRA_CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val EXTRA_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val EXTRA_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val EXTRA_GROUP_TITLE = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val STYLE_LIST = 1
        private const val STYLE_GRID = 2
    }

    private var librarySession: MediaLibrarySession? = null
    private val browseExecutor = Executors.newFixedThreadPool(4)
    private val searchCache = ConcurrentHashMap<String, List<MediaItem>>()
    private val episodeCacheByAudioUrl = ConcurrentHashMap<String, EpisodeItem>()

    override fun onCreate() {
        super.onCreate()
        RadioCommander.init(this)
        val basePlayer = RadioCommander.player ?: return
        val forwardingPlayer = MajsterAutoForwardingPlayer(this, basePlayer) { librarySession }

        val sessionActivityPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        librarySession = MediaLibrarySession.Builder(this, forwardingPlayer, LibraryCallback())
            .setSessionActivity(sessionActivityPi)
            .build()

        updateCustomFavoriteLayout()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return librarySession
    }

    override fun onDestroy() {
        librarySession?.release()
        librarySession = null
        super.onDestroy()
    }

    private fun updateCustomFavoriteLayout() {
        val session = librarySession ?: return
        val isFav = if (RadioCommander.isPodcastMode) {
            FavoritesAndRecentsStore.isFavoritePodcast(this, RadioCommander.currentSubtitle)
        } else {
            FavoritesAndRecentsStore.isFavoriteRadio(this, RadioCommander.currentTitle)
        }
        val iconRes = if (isFav) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off
        val label = if (isFav) "Usuń z Ulubionych" else "Dodaj do Ulubionych"
        val btn = CommandButton.Builder()
            .setDisplayName(label)
            .setIconResId(iconRes)
            .setSessionCommand(SessionCommand(CMD_TOGGLE_FAV, Bundle.EMPTY))
            .build()
        session.setCustomLayout(ImmutableList.of(btn))
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val base = super.onConnect(session, controller)
            val sessionCmds = base.availableSessionCommands.buildUpon()
                .add(SessionCommand(CMD_TOGGLE_FAV, Bundle.EMPTY))
                .add(SessionCommand(CMD_SET_SPEED, Bundle.EMPTY))
                .add(SessionCommand(CMD_SET_SLEEP, Bundle.EMPTY))
                .add(SessionCommand(CMD_JUMP_LIVE, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCmds)
                .setAvailablePlayerCommands(base.availablePlayerCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_TOGGLE_FAV -> {
                    val targetStationId = args.getString("station_id").orEmpty()
                    val targetShowId = args.getString("show_id").orEmpty()
                    when {
                        targetStationId.isNotBlank() -> {
                            OnlineCatalogRepository.findStationById(this@PlaybackService, targetStationId)?.let {
                                FavoritesAndRecentsStore.toggleFavoriteRadio(this@PlaybackService, it)
                            }
                        }
                        targetShowId.isNotBlank() -> {
                            OnlineCatalogRepository.findShowById(this@PlaybackService, targetShowId)?.let {
                                FavoritesAndRecentsStore.toggleFavoritePodcast(this@PlaybackService, it)
                            }
                        }
                        RadioCommander.isPodcastMode -> {
                            val show = RadioCommander.currentOnlinePodcastShow ?: OnlinePodcastShow(
                                id = "pod_" + normPlInternal(RadioCommander.currentSubtitle),
                                name = RadioCommander.currentSubtitle,
                                artist = RadioCommander.currentSubtitle,
                                artworkUrlHd = RadioCommander.currentArtworkUrl
                            )
                            FavoritesAndRecentsStore.toggleFavoritePodcast(this@PlaybackService, show)
                        }
                        else -> {
                            val st = RadioCommander.currentOnlineStation ?: OnlineRadioStation(
                                id = "st_" + normPlInternal(RadioCommander.currentTitle),
                                name = RadioCommander.currentTitle,
                                streamUrl = "",
                                faviconUrl = RadioCommander.currentArtworkUrl,
                                subtitle = RadioCommander.currentSubtitle
                            )
                            FavoritesAndRecentsStore.toggleFavoriteRadio(this@PlaybackService, st)
                        }
                    }
                    updateCustomFavoriteLayout()
                    session.notifyChildrenChanged(TAB_FAV_RADIOS, 50, null)
                    session.notifyChildrenChanged(POD_FAVORITES, 50, null)
                    RadioCommander.notifyUiChanged()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                CMD_SET_SPEED -> {
                    val spd = args.getFloat("speed", 1.0f)
                    RadioCommander.setPlaybackSpeed(spd)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                CMD_SET_SLEEP -> {
                    val mins = args.getInt("minutes", 0)
                    RadioCommander.setSleepTimerMinutes(mins)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                CMD_JUMP_LIVE -> {
                    RadioCommander.jumpToRadioLiveEdge(this@PlaybackService)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent
        ): Boolean {
            val keyEvent: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
            }
            if (keyEvent != null && !isCarModeActive(this@PlaybackService)) {
                val pkg = controllerInfo.packageName.lowercase(Locale.ROOT)
                val isSystemUiOrCar = pkg.contains("systemui") || pkg.contains("gearhead") || pkg.contains("car")
                val isSingleTapCode = keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                    keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                    keyEvent.keyCode == KeyEvent.KEYCODE_HEADSETHOOK

                if (!isSystemUiOrCar && isSingleTapCode && RadioCommander.hasConnectedBluetoothHeadset(this@PlaybackService)) {
                    if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                        RadioCommander.notifyBtVoiceSessionStarting()
                        JoiAssistant.triggerHeadsetTouchListen(this@PlaybackService)
                    }
                    return true
                }
            }
            return super.onMediaButtonEvent(session, controllerInfo, intent)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val extras = Bundle().apply {
                putBoolean(EXTRA_CONTENT_STYLE_SUPPORTED, true)
                putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST)
                putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
                putBoolean(EXTRA_SEARCH_SUPPORTED, true)
            }
            val rootParams = LibraryParams.Builder().setExtras(extras).build()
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
            browseExecutor.execute {
                try {
                    val items = buildChildrenForParent(parentId)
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
            browseExecutor.execute {
                val results = performUnifiedSearch(query)
                searchCache.put(query, results)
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
            browseExecutor.execute {
                val list = searchCache.get(query) ?: performUnifiedSearch(query).also { searchCache.put(query, it) }
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(list), params))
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
            browseExecutor.execute {
                val first = mediaItems.firstOrNull()
                if (first == null) {
                    future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                    return@execute
                }
                val resolved = resolveMediaItemForPlayback(first, startPositionMs)
                future.set(resolved)
            }
            return future
        }
    }

    private fun buildChildrenForParent(parentId: String): List<MediaItem> {
        return when {
            parentId == ROOT_ID -> listOf(
                buildFolderTabItem(TAB_FAV_RADIOS, "Ulubione", "FAV", playableHint = STYLE_GRID),
                buildFolderTabItem(TAB_RECENT_RADIOS, "Ostatnio", "RECENT", playableHint = STYLE_LIST),
                buildFolderTabItem(TAB_ALL_RADIOS, "Radio", "RADIO", playableHint = STYLE_LIST),
                buildFolderTabItem(TAB_PODCASTS_ROOT, "Podcasty", "PODCAST", playableHint = STYLE_LIST)
            )
            parentId == TAB_FAV_RADIOS -> {
                FavoritesAndRecentsStore.getFavoriteRadios(this).map { stationToMediaItem(it) }
            }
            parentId == TAB_RECENT_RADIOS -> {
                FavoritesAndRecentsStore.getRecentRadios(this).map { stationToMediaItem(it) }
            }
            parentId == TAB_ALL_RADIOS -> {
                val cats = OnlineCatalogRepository.radioCategories.filter { it.id != "fav" && it.id != "recent" }
                val folders = cats.map {
                    buildSubCategoryItem("cat_radio:" + it.id, it.title, "RADIO", groupTitle = "Kategorie Radia")
                }
                val topStations = OnlineCatalogRepository.getRadiosForCategory(this, "top_pl")
                    .sortedBy { it.name.lowercase(Locale.getDefault()) }
                    .map { stationToMediaItem(it, groupTitle = "Polskie Stacje A–Z") }
                folders + topStations
            }
            parentId.startsWith("cat_radio:") -> {
                val catId = parentId.removePrefix("cat_radio:")
                OnlineCatalogRepository.getRadiosForCategory(this, catId).map { stationToMediaItem(it) }
            }
            parentId == TAB_PODCASTS_ROOT -> listOf(
                buildFolderTabItem(POD_FAVORITES, "Ulubione", "FAV", playableHint = STYLE_GRID),
                buildFolderTabItem(POD_RECENT, "Ostatnio", "RECENT", playableHint = STYLE_LIST),
                buildFolderTabItem(POD_CATALOG, "Katalog", "CATALOG", playableHint = STYLE_GRID)
            )
            parentId == POD_FAVORITES -> {
                FavoritesAndRecentsStore.getFavoritePodcasts(this).map { showToBrowsableItem(it) }
            }
            parentId == POD_RECENT -> {
                PodcastHistoryStore.getRecentList(this, limit = 30).map { savedProgressToMediaItem(it) }
            }
            parentId == POD_CATALOG -> {
                val cats = OnlineCatalogRepository.podcastCategories.filter { it.id != "fav" && it.id != "recent" }
                cats.map {
                    buildSubCategoryItem("cat_pod:" + it.id, it.title, "PODCAST")
                }
            }
            parentId.startsWith("cat_pod:") -> {
                val catId = parentId.removePrefix("cat_pod:")
                if (catId == "recent") {
                    PodcastHistoryStore.getRecentList(this, limit = 30).map { savedProgressToMediaItem(it) }
                } else {
                    OnlineCatalogRepository.getPodcastsForCategory(this, catId).map { showToBrowsableItem(it) }
                }
            }
            parentId.startsWith("pod_show:") -> {
                val showId = parentId.removePrefix("pod_show:")
                val show = OnlineCatalogRepository.findShowById(this, showId) ?: return emptyList()
                val episodes = RadioCommander.fetchEpisodesForOnlineShow(show)
                episodes.map { ep ->
                    episodeCacheByAudioUrl.put(ep.audioUrl, ep)
                    episodeToMediaItem(ep, show)
                }
            }
            else -> emptyList()
        }
    }

    private fun performUnifiedSearch(query: String): List<MediaItem> {
        if (query.isBlank()) return emptyList()
        val radios = OnlineCatalogRepository.searchRadiosOnline(query, limit = 14)
            .map { stationToMediaItem(it, groupTitle = "Stacje Radiowe") }
        val shows = OnlineCatalogRepository.searchPodcastsOnline(query, limit = 14)
            .map { showToBrowsableItem(it, groupTitle = "Podcasty") }
        return radios + shows
    }

    private fun resolveMediaItemForPlayback(
        requested: MediaItem,
        requestedStartPosMs: Long
    ): MediaSession.MediaItemsWithStartPosition {
        val id = requested.mediaId
        var startMs = max(0L, requestedStartPosMs)

        when {
            id.startsWith("online_radio:") -> {
                val stId = id.removePrefix("online_radio:")
                val st = OnlineCatalogRepository.findStationById(this, stId)
                if (st != null) {
                    val resolvedUrl = if (st.streamUrl.isNotBlank()) {
                        st.streamUrl
                    } else {
                        OnlineCatalogRepository.searchRadiosOnline(st.name, limit = 3).firstOrNull()?.streamUrl.orEmpty()
                    }
                    val fullStation = st.copy(streamUrl = resolvedUrl)
                    FavoritesAndRecentsStore.recordRecentRadio(this, fullStation)
                    RadioCommander.isPodcastMode = false
                    RadioCommander.currentOnlineStation = fullStation
                    RadioCommander.currentTitle = fullStation.name
                    RadioCommander.currentSubtitle = fullStation.subtitle
                    RadioCommander.currentRadioGenre = fullStation.genreLabel
                    RadioCommander.currentStreamBitrateKbps = fullStation.bitrateKbps
                    RadioCommander.currentArtworkUrl = fullStation.faviconUrl
                    RadioCommander.currentLiveStreamTitle = ""
                    RadioCommander.radioSessionStartedAtMs = System.currentTimeMillis()
                    RadioCommander.notifyUiChanged()
                    Handler(Looper.getMainLooper()).post { updateCustomFavoriteLayout() }

                    val playable = RadioCommander.buildPlayableMediaItem(
                        mediaId = id,
                        uri = resolvedUrl,
                        title = fullStation.name,
                        subtitle = fullStation.subtitle,
                        artworkUrl = fullStation.faviconUrl,
                        isPodcast = false,
                        ctx = this
                    )
                    return MediaSession.MediaItemsWithStartPosition(listOf(playable), 0, 0L)
                }
            }
            id.startsWith("pod_ep_url:") -> {
                val audioUrl = id.removePrefix("pod_ep_url:")
                val cachedEp = episodeCacheByAudioUrl.get(audioUrl)
                val saved = PodcastHistoryStore.getProgressForUrl(this, audioUrl)
                val podName = cachedEp?.podcastName?.ifBlank { null }
                    ?: saved?.podcastName?.ifBlank { null }
                    ?: requested.mediaMetadata.subtitle?.toString().orEmpty()
                val title = cachedEp?.title ?: saved?.episodeTitle ?: requested.mediaMetadata.title?.toString().orEmpty()
                val ep = cachedEp ?: EpisodeItem(
                    title = title,
                    audioUrl = audioUrl,
                    pubDate = saved?.pubDate.orEmpty(),
                    podcastName = podName,
                    description = saved?.description.orEmpty(),
                    shortDescription = makeShortSnippet(saved?.description.orEmpty()),
                    imageUrl = saved?.imageUrl.orEmpty()
                )
                if (startMs <= 0L && saved != null && saved.positionMs > 3000L) {
                    startMs = saved.positionMs
                }
                RadioCommander.isPodcastMode = true
                RadioCommander.currentEpisode = ep
                RadioCommander.currentTitle = ep.title
                RadioCommander.currentSubtitle = podName
                RadioCommander.currentDescription = ep.description.ifBlank { ep.shortDescription }
                RadioCommander.currentArtworkUrl = ep.imageUrl
                RadioCommander.currentLiveStreamTitle = ""
                RadioCommander.notifyUiChanged()
                Handler(Looper.getMainLooper()).post { updateCustomFavoriteLayout() }

                val playable = RadioCommander.buildPlayableMediaItem(
                    mediaId = id,
                    uri = audioUrl,
                    title = ep.title,
                    subtitle = podName,
                    artworkUrl = ep.imageUrl,
                    isPodcast = true,
                    ctx = this,
                    episode = ep
                )
                return MediaSession.MediaItemsWithStartPosition(listOf(playable), 0, startMs)
            }
        }

        val fallbackUri = requested.requestMetadata.mediaUri?.toString().orEmpty()
        val playable = requested.buildUpon().setUri(fallbackUri).build()
        return MediaSession.MediaItemsWithStartPosition(listOf(playable), 0, startMs)
    }

    private fun buildFolderTabItem(id: String, title: String, iconType: String, playableHint: Int): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_PLAYABLE_HINT, playableHint)
            putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setArtworkData(CarArtGenerator.getTabIconPngBytes(iconType), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    private fun buildSubCategoryItem(id: String, title: String, iconType: String, groupTitle: String? = null): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE, groupTitle)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setArtworkData(CarArtGenerator.getTabIconPngBytes(iconType), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    private fun stationToMediaItem(st: OnlineRadioStation, groupTitle: String? = null): MediaItem {
        OnlineCatalogRepository.registerStation(st)
        val isFav = FavoritesAndRecentsStore.isFavoriteRadio(this, st.name)
        val extras = Bundle().apply {
            putString("extra_station_id", st.id)
            putString("extra_stream_url", st.streamUrl)
            putString("extra_artwork_hd", st.faviconUrl)
            putString("extra_genre", st.genreLabel)
            putInt("extra_bitrate", st.bitrateKbps)
            putBoolean("extra_is_podcast", false)
            putBoolean("extra_is_fav", isFav)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(st.name)
            .setSubtitle(st.subtitle)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setExtras(extras)

        if (st.faviconUrl.startsWith("http") && Catalog.radios.none { normPlInternal(it.name) == normPlInternal(st.name) }) {
            meta.setArtworkUri(Uri.parse(st.faviconUrl))
        } else {
            meta.setArtworkData(CarArtGenerator.getStationOrPodcastWebpBytes(st.name, false), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        return MediaItem.Builder()
            .setMediaId("online_radio:" + st.id)
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun showToBrowsableItem(show: OnlinePodcastShow, groupTitle: String? = null): MediaItem {
        OnlineCatalogRepository.registerShow(show)
        val isFav = FavoritesAndRecentsStore.isFavoritePodcast(this, show.name)
        val extras = Bundle().apply {
            putString("extra_show_id", show.id)
            putString("extra_artwork_hd", show.artworkUrlHd)
            putString("extra_genre", show.primaryGenre)
            putBoolean("extra_is_podcast", true)
            putBoolean("extra_is_fav", isFav)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(show.name)
            .setSubtitle(show.artist.ifBlank { show.primaryGenre })
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setExtras(extras)

        if (show.artworkUrlHd.startsWith("http")) {
            meta.setArtworkUri(Uri.parse(show.artworkUrlHd))
        } else {
            meta.setArtworkData(CarArtGenerator.getStationOrPodcastWebpBytes(show.name, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        return MediaItem.Builder()
            .setMediaId("pod_show:" + show.id)
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun episodeToMediaItem(ep: EpisodeItem, show: OnlinePodcastShow): MediaItem {
        val saved = PodcastHistoryStore.getProgressForUrl(this, ep.audioUrl)
        val resumeNote = if (saved != null && saved.positionMs > 15_000L) {
            "↺ od " + (saved.positionMs / 60_000L) + " min"
        } else {
            ""
        }
        val metaLine = listOf(ep.pubDate, ep.durationLabel, resumeNote).filter { it.isNotBlank() }.joinToString(" • ")
        val artHd = ep.imageUrl.ifBlank { show.artworkUrlHd }

        val extras = Bundle().apply {
            putBoolean("extra_is_podcast", true)
            putString("extra_show_id", show.id)
            putString("extra_podcast_name", show.name)
            putString("extra_artwork_hd", artHd)
            putString("extra_short_desc", ep.shortDescription)
            putString("extra_full_desc", ep.description)
            putString("extra_pub_date", ep.pubDate)
            putString("extra_duration_label", ep.durationLabel)
            putLong("extra_duration_sec", ep.durationSec)
            putLong("extra_saved_pos_ms", saved?.positionMs ?: 0L)
            putLong("extra_saved_dur_ms", saved?.durationMs ?: (ep.durationSec * 1000L))
        }

        val meta = MediaMetadata.Builder()
            .setTitle(ep.title)
            .setSubtitle(metaLine.ifBlank { show.name })
            .setDescription(ep.shortDescription)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setExtras(extras)

        if (artHd.startsWith("http")) {
            meta.setArtworkUri(Uri.parse(artHd))
        } else {
            meta.setArtworkData(CarArtGenerator.getStationOrPodcastWebpBytes(show.name, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        return MediaItem.Builder()
            .setMediaId("pod_ep_url:" + ep.audioUrl)
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun savedProgressToMediaItem(saved: SavedProgress): MediaItem {
        val mins = max(1L, saved.positionMs / 60_000L)
        val sub = saved.podcastName + " • ↺ od " + mins + " min"
        val shortDesc = makeShortSnippet(saved.description)
        val extras = Bundle().apply {
            putBoolean("extra_is_podcast", true)
            putString("extra_podcast_name", saved.podcastName)
            putString("extra_artwork_hd", saved.imageUrl)
            putString("extra_short_desc", shortDesc)
            putString("extra_full_desc", saved.description)
            putString("extra_pub_date", saved.pubDate)
            putString("extra_duration_label", formatDurationPolish(saved.durationMs / 1000L))
            putLong("extra_saved_pos_ms", saved.positionMs)
            putLong("extra_saved_dur_ms", saved.durationMs)
        }

        val meta = MediaMetadata.Builder()
            .setTitle(saved.episodeTitle)
            .setSubtitle(sub)
            .setDescription(shortDesc)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setExtras(extras)

        if (saved.imageUrl.startsWith("http")) {
            meta.setArtworkUri(Uri.parse(saved.imageUrl))
        } else {
            meta.setArtworkData(CarArtGenerator.getStationOrPodcastWebpBytes(saved.podcastName, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        return MediaItem.Builder()
            .setMediaId("pod_ep_url:" + saved.audioUrl)
            .setMediaMetadata(meta.build())
            .build()
    }
}

// ============================================================================
// USŁUGA TŁA "TRYB NOIR / JOI TŁO" (BEZ PRZEŁĄCZANIA SŁUCHAWEK BLUETOOTH NA TELEFON)
// ============================================================================

class VoiceGuardService : Service() {

    companion object {
        const val CHANNEL_ID = "majster_voice_guard_ch"
        const val NOTIF_ID = 2049
        const val ACTION_STOP = "pl.majsterradio.STOP_VOICE_GUARD"
        const val ACTION_CHANGED = "pl.majsterradio.VOICE_GUARD_CHANGED"

        private val runningFlag = AtomicBoolean(false)

        val isRunning: Boolean
            get() = runningFlag.get()

        fun start(ctx: Context) {
            val app = ctx.applicationContext
            app.getSharedPreferences("majster_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("noir_bg_enabled", true)
                .apply()
            ContextCompat.startForegroundService(app, Intent(app, VoiceGuardService::class.java))
        }

        fun stop(ctx: Context) {
            val app = ctx.applicationContext
            app.getSharedPreferences("majster_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("noir_bg_enabled", false)
                .apply()
            runningFlag.set(false)
            app.stopService(Intent(app, VoiceGuardService::class.java))
            app.sendBroadcast(Intent(ACTION_CHANGED).setPackage(app.packageName))
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var workerThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotifChannel()
        startForeground(NOTIF_ID, buildNotification())
        acquirePartialWakeLock()
        runningFlag.set(true)
        sendBroadcast(Intent(ACTION_CHANGED).setPackage(packageName))
        startStandbyLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stop(this)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runningFlag.set(false)
        workerThread?.interrupt()
        workerThread = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        sendBroadcast(Intent(ACTION_CHANGED).setPackage(packageName))
        super.onDestroy()
    }

    private fun startStandbyLoop() {
        workerThread?.interrupt()
        workerThread = Thread {
            val sr = 16000
            val minBuf = max(AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 3200)
            var rec: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null

            try {
                val externalAudioConnected = hasExternalHeadsetConnected()
                // Gdy podłączone są słuchawki Bluetooth lub przewodowe, używamy neutralnego źródła MIC,
                // aby Android AudioPolicyManager NIE przełączał dźwięku A2DP ze słuchawek na głośnik telefonu!
                val audioSrc = if (externalAudioConnected) {
                    MediaRecorder.AudioSource.MIC
                } else {
                    MediaRecorder.AudioSource.VOICE_RECOGNITION
                }

                rec = AudioRecord(audioSrc, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    return@Thread
                }

                if (!externalAudioConnected) {
                    try {
                        if (AcousticEchoCanceler.isAvailable()) {
                            aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                        }
                        if (NoiseSuppressor.isAvailable()) {
                            ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                        }
                    } catch (_: Throwable) {
                    }
                }

                val buf = ShortArray(1600)
                rec.startRecording()
                var lastWakeTriggerMs = 0L

                while (runningFlag.get() && !Thread.currentThread().isInterrupted) {
                    val read = rec.read(buf, 0, buf.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val v = buf.get(i).toDouble()
                            sumSq += v * v
                        }
                        val rms = sqrt(sumSq / read.toDouble())
                        val now = System.currentTimeMillis()
                        if (rms > 4200.0 && (now - lastWakeTriggerMs) > 6500L && !hasExternalHeadsetConnected()) {
                            lastWakeTriggerMs = now
                        }
                    } else {
                        Thread.sleep(80L)
                    }
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {
            } finally {
                try {
                    ns?.release()
                } catch (_: Throwable) {
                }
                try {
                    aec?.release()
                } catch (_: Throwable) {
                }
                try {
                    rec?.stop()
                } catch (_: Throwable) {
                }
                try {
                    rec?.release()
                } catch (_: Throwable) {
                }
            }
        }.apply {
            name = "MajsterVoiceGuard"
            isDaemon = true
            start()
        }
    }

    private fun hasExternalHeadsetConnected(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun acquirePartialWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajsterRadio::VoiceGuardLock").apply {
                setReferenceCounted(false)
                acquire(6L * 3600_000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun createNotifChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val ch = NotificationChannel(CHANNEL_ID, "MajsterRadio • Tryb Tła", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openPi = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this,
            2,
            Intent(this, VoiceGuardService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("K-2049 // JOI TŁO AKTYWNE")
            .setContentText("Czuwanie w tle włączone • Kliknij 1x słuchawkę, aby mówić")
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Wyłącz", stopPi).build())
            .setOngoing(true)
            .build()
    }
}
