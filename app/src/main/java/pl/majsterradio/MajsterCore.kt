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
import android.text.Html
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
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
import java.io.File
import java.io.FileOutputStream
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// ============================================================================
// MODELE DANYCH (100% kompatybilne z JoiAssistant.kt oraz nowym MajsterApp.kt)
// ============================================================================

data class RadioPreset(
    val name: String,
    val code: String,
    val badgeStyle: String,
    val badgeBgHex: String,
    val badgeFgHex: String,
    val subtitle: String,
    val subtitleHex: String,
    val searchQuery: String,
    val directUrls: List<String>,
    val keywords: List<String>,
    val logoUrl: String = "",
    val bitrateKbps: Int = 128
)

data class PodcastPreset(
    val name: String,
    val topLine: String,
    val botLine: String,
    val badgeBgStart: String,
    val badgeBgEnd: String,
    val accentHex: String,
    val subtitle: String,
    val rssUrls: List<String>,
    val itunesQuery: String,
    val keywords: List<String>,
    val artworkUrl: String = "",
    val description: String = ""
)

data class EpisodeItem(
    val title: String,
    val audioUrl: String,
    val pubDate: String,
    val pubEpochMs: Long,
    val podcastName: String,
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
    val durationMs: Long,
    val updatedAtMs: Long,
    val pubDate: String = "",
    val description: String = "",
    val imageUrl: String = ""
)

data class OnlineRadioStation(
    val id: String,
    val name: String,
    val streamUrl: String,
    val faviconUrl: String,
    val subtitle: String,
    val bitrateKbps: Int,
    val genreLabel: String
)

data class OnlinePodcastShow(
    val id: String,
    val name: String,
    val artist: String,
    val feedUrl: String,
    val artworkUrlHd: String,
    val primaryGenre: String,
    val categoryKey: String
)

data class CatalogCategoryDef(
    val id: String,
    val title: String
)

// ============================================================================
// PAKIET STARTOWY (OFFLINE FALLBACK + BAZA GŁOSOWA DLA JOI)
// ============================================================================

object Catalog {

    val radios: List<RadioPreset> = listOf(
        RadioPreset(
            name = "Radio ZET",
            code = "ZET",
            badgeStyle = "ZET",
            badgeBgHex = "#E50914",
            badgeFgHex = "#FFFFFF",
            subtitle = "Siła Muzyki",
            subtitleHex = "#FF5252",
            searchQuery = "Radio ZET",
            directUrls = listOf(
                "https://zt.cdn.eurozet.pl/zet-net.mp3",
                "https://n-22-12.dcs.redcdn.pl/sc/o2/Eurozet/live/audio.livx"
            ),
            keywords = listOf("zet", "radio zet", "zetka", "zetke")
        ),
        RadioPreset(
            name = "Radio Eska",
            code = "eska",
            badgeStyle = "ESKA",
            badgeBgHex = "#F4F6F9",
            badgeFgHex = "#0066CC",
            subtitle = "Hity na Czasie",
            subtitleHex = "#FF8C00",
            searchQuery = "Radio Eska Warszawa",
            directUrls = listOf(
                "https://ic1.smcdn.pl/2380-1.mp3",
                "https://ic2.smcdn.pl/2380-1.mp3"
            ),
            keywords = listOf("eska", "radio eska", "eske", "eski")
        ),
        RadioPreset(
            name = "Radio 357",
            code = "357",
            badgeStyle = "BOX",
            badgeBgHex = "#FF6B00",
            badgeFgHex = "#FFFFFF",
            subtitle = "Najlepsze Radio",
            subtitleHex = "#FFB74D",
            searchQuery = "Radio 357",
            directUrls = listOf(
                "https://stream.rcs.revma.com/ye5kghkgcm0uv"
            ),
            keywords = listOf("357", "radio 357", "trzysta piecdziesiat siedem")
        ),
        RadioPreset(
            name = "Radio Nowy Świat",
            code = "RNŚ",
            badgeStyle = "RNS",
            badgeBgHex = "#102038",
            badgeFgHex = "#FFFFFF",
            subtitle = "Muzyka i Publicystyka",
            subtitleHex = "#4FC3F7",
            searchQuery = "Radio Nowy Swiat",
            directUrls = listOf(
                "https://stream.rcs.revma.com/ypqt40u0x1zuv"
            ),
            keywords = listOf("nowy swiat", "rns", "radio nowy swiat")
        ),
        RadioPreset(
            name = "Radio Złote Przeboje",
            code = "ZŁOTE",
            badgeStyle = "ZLOTE",
            badgeBgHex = "#6A0DAD",
            badgeFgHex = "#FFFFFF",
            subtitle = "Przeboje Wszech Czasów",
            subtitleHex = "#CE93D8",
            searchQuery = "Radio Zlote Przeboje",
            directUrls = listOf(
                "https://radiostream.pl/tuba9-1.mp3",
                "https://radiostream.pl/tuba8920-1.mp3"
            ),
            keywords = listOf("zlote przeboje", "zlote", "zlotych przebojow")
        ),
        RadioPreset(
            name = "Radio Plus",
            code = "Plus",
            badgeStyle = "PLUS",
            badgeBgHex = "#F5ECE6",
            badgeFgHex = "#D50000",
            subtitle = "Przeboje z Nutą Nostalgii",
            subtitleHex = "#FF7043",
            searchQuery = "Radio Plus Warszawa",
            directUrls = listOf(
                "https://ic1.smcdn.pl/4000-1.mp3",
                "https://pl02.cdn.eurozet.pl/plu-waw.mp3"
            ),
            keywords = listOf("plus", "radio plus", "plus warszawa")
        ),
        RadioPreset(
            name = "VOX FM",
            code = "VOX",
            badgeStyle = "VOX",
            badgeBgHex = "#0057D9",
            badgeFgHex = "#FFFFFF",
            subtitle = "W Rytmie Hitów",
            subtitleHex = "#64B5F6",
            searchQuery = "VOX FM",
            directUrls = listOf(
                "https://ic1.smcdn.pl/3990-1.mp3",
                "https://ic2.smcdn.pl/3990-1.mp3"
            ),
            keywords = listOf("vox", "vox fm", "woks")
        ),
        RadioPreset(
            name = "Meloradio",
            code = "melo.",
            badgeStyle = "MELO",
            badgeBgHex = "#C6FF00",
            badgeFgHex = "#1A1446",
            subtitle = "Łagodne Przeboje",
            subtitleHex = "#AED581",
            searchQuery = "Meloradio",
            directUrls = listOf(
                "https://ml.cdn.eurozet.pl/mel-net.mp3"
            ),
            keywords = listOf("melo", "meloradio", "melo radio")
        ),
        RadioPreset(
            name = "Antyradio",
            code = "ANTY",
            badgeStyle = "ROCK",
            badgeBgHex = "#181818",
            badgeFgHex = "#FF1744",
            subtitle = "Najlepszy Rock na Świecie",
            subtitleHex = "#FF5252",
            searchQuery = "Antyradio",
            directUrls = listOf(
                "https://an.cdn.eurozet.pl/ant-net.mp3"
            ),
            keywords = listOf("antyradio", "anty radio", "anty")
        ),
        RadioPreset(
            name = "TOK FM",
            code = "TOK",
            badgeStyle = "TOK",
            badgeBgHex = "#00384D",
            badgeFgHex = "#FFD600",
            subtitle = "Pierwsze Radio Informacyjne",
            subtitleHex = "#4DD0E1",
            searchQuery = "TOK FM",
            directUrls = listOf(
                "https://radiostream.pl/tuba10-1.mp3"
            ),
            keywords = listOf("tok", "tok fm", "tokfm")
        ),
        RadioPreset(
            name = "Radio Kolor 103 FM",
            code = "103",
            badgeStyle = "KOLOR",
            badgeBgHex = "#00897B",
            badgeFgHex = "#FFFFFF",
            subtitle = "Barwne Brzmienie Warszawy",
            subtitleHex = "#4DB6AC",
            searchQuery = "Radio Kolor",
            directUrls = listOf(
                "https://stream.radiokolor.pl:8443/kolor128.mp3",
                "http://stream.radiokolor.pl:8000/kolor128.mp3"
            ),
            keywords = listOf("kolor", "radio kolor", "103")
        ),
        RadioPreset(
            name = "Radio FaMa",
            code = "FaMa",
            badgeStyle = "FAMA",
            badgeBgHex = "#1565C0",
            badgeFgHex = "#FFD600",
            subtitle = "Muzyka i Region",
            subtitleHex = "#90CAF9",
            searchQuery = "Radio FaMa",
            directUrls = listOf(
                "https://stream2.nadaje.com:8076/;stream.mp3",
                "http://stream2.nadaje.com:8076/"
            ),
            keywords = listOf("fama", "radio fama")
        )
    )

    val podcasts: List<PodcastPreset> = listOf(
        PodcastPreset(
            name = "Przemek Górczyk Podcast",
            topLine = "PRZEMEK",
            botLine = "GÓRCZYK",
            badgeBgStart = "#1E293B",
            badgeBgEnd = "#0F172A",
            accentHex = "#F59E0B",
            subtitle = "Rozmowy i Społeczeństwo",
            rssUrls = listOf("https://anchor.fm/s/132c9d98/podcast/rss"),
            itunesQuery = "Przemek Górczyk Podcast",
            keywords = listOf("gorczyk", "przemek gorczyk", "gorczyka")
        ),
        PodcastPreset(
            name = "Astrofaza",
            topLine = "ASTRO",
            botLine = "FAZA",
            badgeBgStart = "#0D1B3E",
            badgeBgEnd = "#050A18",
            accentHex = "#38BDF8",
            subtitle = "Nauka i Kosmos",
            rssUrls = listOf("https://anchor.fm/s/4b2e8e90/podcast/rss"),
            itunesQuery = "Astrofaza",
            keywords = listOf("astrofaza", "astro faza", "kosmos")
        ),
        PodcastPreset(
            name = "Radio Naukowe",
            topLine = "RADIO",
            botLine = "NAUKOWE",
            badgeBgStart = "#0F3D3E",
            badgeBgEnd = "#071E1F",
            accentHex = "#2DD4BF",
            subtitle = "Nauka i Kosmos",
            rssUrls = listOf("https://radionaukowe.pl/feed/podcast/"),
            itunesQuery = "Radio Naukowe",
            keywords = listOf("radio naukowe", "naukowe", "karolina glowacka")
        ),
        PodcastPreset(
            name = "Nauka. To Lubię",
            topLine = "NAUKA",
            botLine = "TO LUBIĘ",
            badgeBgStart = "#172554",
            badgeBgEnd = "#0B112B",
            accentHex = "#60A5FA",
            subtitle = "Nauka i Kosmos",
            rssUrls = emptyList(),
            itunesQuery = "Nauka To Lubię Tomasz Rożek",
            keywords = listOf("nauka to lubie", "tomasz rozek", "rozek")
        ),
        PodcastPreset(
            name = "Dział Zagraniczny",
            topLine = "DZIAŁ",
            botLine = "ZAGRANICZNY",
            badgeBgStart = "#3B1D11",
            badgeBgEnd = "#1C0D07",
            accentHex = "#FB923C",
            subtitle = "Świat i Geopolityka",
            rssUrls = listOf("https://feeds.acast.com/public/shows/dzial-zagraniczny"),
            itunesQuery = "Dział Zagraniczny",
            keywords = listOf("dzial zagraniczny", "maciej okraszewski", "zagraniczny")
        ),
        PodcastPreset(
            name = "Szewko • Na Wschód",
            topLine = "SZEWKO",
            botLine = "NA WSCHÓD",
            badgeBgStart = "#31102F",
            badgeBgEnd = "#170716",
            accentHex = "#F472B6",
            subtitle = "Świat i Geopolityka",
            rssUrls = emptyList(),
            itunesQuery = "Na Wschód od Bliskiego Wschodu Szewko",
            keywords = listOf("szewko", "wojciech szewko", "na wschod", "bliskiego wschodu")
        ),
        PodcastPreset(
            name = "Raport o stanie świata",
            topLine = "RAPORT",
            botLine = "ŚWIATA",
            badgeBgStart = "#27272A",
            badgeBgEnd = "#121215",
            accentHex = "#FBBF24",
            subtitle = "Świat i Geopolityka",
            rssUrls = emptyList(),
            itunesQuery = "Raport o stanie świata Dariusz Rosiak",
            keywords = listOf("raport o stanie swiata", "rosiak", "dariusz rosiak")
        ),
        PodcastPreset(
            name = "Podcast Wojenne Historie",
            topLine = "WOJENNE",
            botLine = "HISTORIE",
            badgeBgStart = "#292524",
            badgeBgEnd = "#141211",
            accentHex = "#A3E635",
            subtitle = "Historia",
            rssUrls = emptyList(),
            itunesQuery = "Podcast Wojenne Historie",
            keywords = listOf("wojenne historie", "historia")
        ),
        PodcastPreset(
            name = "Wojciech Cejrowski",
            topLine = "WOJCIECH",
            botLine = "CEJROWSKI",
            badgeBgStart = "#3F2E18",
            badgeBgEnd = "#1C140A",
            accentHex = "#FACC15",
            subtitle = "Rozmowy i Publicystyka",
            rssUrls = emptyList(),
            itunesQuery = "Wojciech Cejrowski Radiowy Przegląd Prasy",
            keywords = listOf("cejrowski", "wojciech cejrowski", "boso przez swiat")
        )
    )
}

// ============================================================================
// PAMIĘĆ POSTĘPÓW PODCASTÓW ORAZ ULUBIONYCH / OSTATNICH
// ============================================================================

object PodcastHistoryStore {
    private const val PREF_NAME = "majster_pod_history_v2"
    private const val KEY_ITEMS = "items_json"
    private const val MAX_ENTRIES = 60

    fun saveProgress(
        ctx: Context,
        podcastName: String,
        episodeTitle: String,
        audioUrl: String,
        positionMs: Long,
        durationMs: Long,
        pubDate: String = "",
        description: String = "",
        imageUrl: String = ""
    ) {
        if (audioUrl.isBlank() || positionMs < 3_000L) return
        synchronized(this) {
            val current = loadAllInternal(ctx).toMutableList()
            val prev = current.firstOrNull { it.audioUrl == audioUrl }
            current.removeAll { it.audioUrl == audioUrl }
            current.add(
                0,
                SavedProgress(
                    podcastName = podcastName,
                    episodeTitle = episodeTitle,
                    audioUrl = audioUrl,
                    positionMs = positionMs,
                    durationMs = max(durationMs, prev?.durationMs ?: 0L),
                    updatedAtMs = System.currentTimeMillis(),
                    pubDate = pubDate.ifBlank { prev?.pubDate ?: "" },
                    description = description.ifBlank { prev?.description ?: "" },
                    imageUrl = imageUrl.ifBlank { prev?.imageUrl ?: "" }
                )
            )
            val trimmed = if (current.size > MAX_ENTRIES) current.subList(0, MAX_ENTRIES) else current
            saveAllInternal(ctx, trimmed)
        }
    }

    fun getProgressForUrl(ctx: Context, audioUrl: String): SavedProgress? {
        if (audioUrl.isBlank()) return null
        return loadAllInternal(ctx).firstOrNull { it.audioUrl == audioUrl }
    }

    fun getLastForPodcast(ctx: Context, podcastName: String): SavedProgress? {
        val normTarget = normalizePl(podcastName)
        return loadAllInternal(ctx).firstOrNull { normalizePl(it.podcastName) == normTarget }
    }

    fun getLastGlobal(ctx: Context): SavedProgress? = loadAllInternal(ctx).firstOrNull()

    fun getRecentList(ctx: Context, limit: Int = 25): List<SavedProgress> {
        val all = loadAllInternal(ctx)
        return if (all.size > limit) all.subList(0, limit) else all
    }

    private fun loadAllInternal(ctx: Context): List<SavedProgress> {
        val out = ArrayList<SavedProgress>()
        try {
            val raw = ctx.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ITEMS, null) ?: return out
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("audioUrl", "")
                if (url.isBlank()) continue
                out.add(
                    SavedProgress(
                        podcastName = o.optString("podcastName", ""),
                        episodeTitle = o.optString("episodeTitle", ""),
                        audioUrl = url,
                        positionMs = o.optLong("positionMs", 0L),
                        durationMs = o.optLong("durationMs", 0L),
                        updatedAtMs = o.optLong("updatedAtMs", 0L),
                        pubDate = o.optString("pubDate", ""),
                        description = o.optString("description", ""),
                        imageUrl = o.optString("imageUrl", "")
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun saveAllInternal(ctx: Context, list: List<SavedProgress>) {
        try {
            val arr = JSONArray()
            for (item in list) {
                val o = JSONObject()
                o.put("podcastName", item.podcastName)
                o.put("episodeTitle", item.episodeTitle)
                o.put("audioUrl", item.audioUrl)
                o.put("positionMs", item.positionMs)
                o.put("durationMs", item.durationMs)
                o.put("updatedAtMs", item.updatedAtMs)
                o.put("pubDate", item.pubDate)
                o.put("description", item.description)
                o.put("imageUrl", item.imageUrl)
                arr.put(o)
            }
            ctx.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ITEMS, arr.toString())
                .apply()
        } catch (_: Throwable) {
        }
    }
}

object FavoritesAndRecentsStore {
    private const val PREF_NAME = "majster_fav_recents_v2"
    private const val KEY_FAV_RADIOS = "fav_radios"
    private const val KEY_RECENT_RADIOS = "recent_radios"
    private const val KEY_FAV_PODCASTS = "fav_podcasts"
    private const val KEY_SEEDED = "seeded_defaults_v2"

    private fun ensureSeeded(ctx: Context) {
        val sp = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (sp.getBoolean(KEY_SEEDED, false)) return
        val favR = JSONArray()
        val seedNames = listOf("Radio ZET", "Radio 357", "Radio Nowy Świat", "Radio Eska", "Radio Złote Przeboje", "Radio Plus")
        for (r in Catalog.radios) {
            if (seedNames.any { it.equals(r.name, ignoreCase = true) }) {
                val u = r.directUrls.firstOrNull() ?: ""
                val o = JSONObject()
                o.put("name", r.name)
                o.put("streamUrl", u)
                o.put("faviconUrl", r.logoUrl)
                o.put("subtitle", r.subtitle)
                o.put("bitrate", r.bitrateKbps)
                favR.put(o)
            }
        }
        val favP = JSONArray()
        val seedPods = listOf("Przemek Górczyk Podcast", "Astrofaza", "Radio Naukowe", "Dział Zagraniczny")
        for (p in Catalog.podcasts) {
            if (seedPods.any { it.equals(p.name, ignoreCase = true) }) {
                val o = JSONObject()
                o.put("name", p.name)
                o.put("artist", p.subtitle)
                o.put("feedUrl", p.rssUrls.firstOrNull() ?: "")
                o.put("artworkUrl", p.artworkUrl)
                o.put("itunesQuery", p.itunesQuery)
                favP.put(o)
            }
        }
        sp.edit()
            .putString(KEY_FAV_RADIOS, favR.toString())
            .putString(KEY_FAV_PODCASTS, favP.toString())
            .putBoolean(KEY_SEEDED, true)
            .apply()
    }

    fun getFavoriteRadios(ctx: Context): List<OnlineRadioStation> {
        ensureSeeded(ctx)
        return readRadioList(ctx, KEY_FAV_RADIOS)
    }

    fun getRecentRadios(ctx: Context): List<OnlineRadioStation> {
        ensureSeeded(ctx)
        val rec = readRadioList(ctx, KEY_RECENT_RADIOS)
        if (rec.isNotEmpty()) return rec
        return getFavoriteRadios(ctx).take(6)
    }

    fun recordRecentRadio(ctx: Context, station: OnlineRadioStation) {
        ensureSeeded(ctx)
        synchronized(this) {
            val list = readRadioList(ctx, KEY_RECENT_RADIOS).toMutableList()
            val norm = normalizeRadioKey(station.name)
            list.removeAll { normalizeRadioKey(it.name) == norm }
            list.add(0, station)
            val trimmed = if (list.size > 30) list.subList(0, 30) else list
            writeRadioList(ctx, KEY_RECENT_RADIOS, trimmed)
        }
    }

    fun isFavoriteRadio(ctx: Context, name: String): Boolean {
        ensureSeeded(ctx)
        val norm = normalizeRadioKey(name)
        return readRadioList(ctx, KEY_FAV_RADIOS).any { normalizeRadioKey(it.name) == norm }
    }

    fun toggleFavoriteRadio(ctx: Context, station: OnlineRadioStation): Boolean {
        ensureSeeded(ctx)
        synchronized(this) {
            val list = readRadioList(ctx, KEY_FAV_RADIOS).toMutableList()
            val norm = normalizeRadioKey(station.name)
            val existed = list.any { normalizeRadioKey(it.name) == norm }
            if (existed) {
                list.removeAll { normalizeRadioKey(it.name) == norm }
            } else {
                list.add(0, station)
            }
            writeRadioList(ctx, KEY_FAV_RADIOS, list)
            return !existed
        }
    }

    fun getFavoritePodcasts(ctx: Context): List<OnlinePodcastShow> {
        ensureSeeded(ctx)
        return readPodcastList(ctx, KEY_FAV_PODCASTS)
    }

    fun isFavoritePodcast(ctx: Context, name: String): Boolean {
        ensureSeeded(ctx)
        val norm = normalizePl(name)
        return readPodcastList(ctx, KEY_FAV_PODCASTS).any { normalizePl(it.name) == norm }
    }

    fun toggleFavoritePodcast(ctx: Context, show: OnlinePodcastShow): Boolean {
        ensureSeeded(ctx)
        synchronized(this) {
            val list = readPodcastList(ctx, KEY_FAV_PODCASTS).toMutableList()
            val norm = normalizePl(show.name)
            val existed = list.any { normalizePl(it.name) == norm }
            if (existed) {
                list.removeAll { normalizePl(it.name) == norm }
            } else {
                list.add(0, show)
            }
            writePodcastList(ctx, KEY_FAV_PODCASTS, list)
            return !existed
        }
    }

    private fun readRadioList(ctx: Context, key: String): List<OnlineRadioStation> {
        val out = ArrayList<OnlineRadioStation>()
        try {
            val raw = ctx.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(key, null) ?: return out
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                if (name.isBlank()) continue
                out.add(
                    OnlineRadioStation(
                        id = "rad_" + normalizeRadioKey(name),
                        name = name,
                        streamUrl = o.optString("streamUrl", ""),
                        faviconUrl = o.optString("faviconUrl", ""),
                        subtitle = o.optString("subtitle", "Radio"),
                        bitrateKbps = o.optInt("bitrate", 128),
                        genreLabel = o.optString("genre", "Radio")
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun writeRadioList(ctx: Context, key: String, list: List<OnlineRadioStation>) {
        try {
            val arr = JSONArray()
            for (s in list) {
                val o = JSONObject()
                o.put("name", s.name)
                o.put("streamUrl", s.streamUrl)
                o.put("faviconUrl", s.faviconUrl)
                o.put("subtitle", s.subtitle)
                o.put("bitrate", s.bitrateKbps)
                o.put("genre", s.genreLabel)
                arr.put(o)
            }
            ctx.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(key, arr.toString())
                .apply()
        } catch (_: Throwable) {
        }
    }

    private fun readPodcastList(ctx: Context, key: String): List<OnlinePodcastShow> {
        val out = ArrayList<OnlinePodcastShow>()
        try {
            val raw = ctx.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(key, null) ?: return out
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                if (name.isBlank()) continue
                out.add(
                    OnlinePodcastShow(
                        id = "pod_" + normalizePl(name).replace(" ", "_"),
                        name = name,
                        artist = o.optString("artist", "Podcast"),
                        feedUrl = o.optString("feedUrl", ""),
                        artworkUrlHd = upgradeItunesArtworkToHd(o.optString("artworkUrl", "")),
                        primaryGenre = o.optString("artist", "Podcast"),
                        categoryKey = "fav"
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun writePodcastList(ctx: Context, key: String, list: List<OnlinePodcastShow>) {
        try {
            val arr = JSONArray()
            for (p in list) {
                val o = JSONObject()
                o.put("name", p.name)
                o.put("artist", p.artist)
                o.put("feedUrl", p.feedUrl)
                o.put("artworkUrl", p.artworkUrlHd)
                arr.put(o)
            }
            ctx.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(key, arr.toString())
                .apply()
        } catch (_: Throwable) {
        }
    }
}

// ============================================================================
// KATALOG ONLINE Z RYGORYSTYCZNYM FILTROWANIEM GATUNKÓW (ZERO BŁĘDNYCH KANAŁÓW)
// ============================================================================

object OnlineCatalogRepository {
    private const val PREF_CACHE = "majster_online_catalog_v3"
    private const val CACHE_TTL_MS = 12L * 3600L * 1000L

    private val radioMemoryCache = ConcurrentHashMap<String, List<OnlineRadioStation>>()
    private val podcastMemoryCache = ConcurrentHashMap<String, List<OnlinePodcastShow>>()

    private val radioBrowserMirrors = listOf(
        "https://de1.api.radio-browser.info",
        "https://nl1.api.radio-browser.info",
        "https://at1.api.radio-browser.info"
    )

    val radioCategories: List<CatalogCategoryDef> = listOf(
        CatalogCategoryDef("fav", "Ulubione"),
        CatalogCategoryDef("recent", "Ostatnio"),
        CatalogCategoryDef("top_pl", "Top Polska"),
        CatalogCategoryDef("rock", "Rock i Alternatywa"),
        CatalogCategoryDef("news", "Informacje i Publicystyka"),
        CatalogCategoryDef("retro", "Lata 80 / 90 / Złote Hity"),
        CatalogCategoryDef("pop_dance", "Pop i Klubowe"),
        CatalogCategoryDef("chill_jazz", "Jazz i Chillout"),
        CatalogCategoryDef("regional", "Regionalne")
    )

    val podcastCategories: List<CatalogCategoryDef> = listOf(
        CatalogCategoryDef("fav", "Ulubione"),
        CatalogCategoryDef("recent", "Ostatnio"),
        CatalogCategoryDef("top_pl", "Top Polska"),
        CatalogCategoryDef("science", "Nauka i Kosmos"),
        CatalogCategoryDef("history", "Historia"),
        CatalogCategoryDef("world", "Świat i Geopolityka"),
        CatalogCategoryDef("crime", "Kryminalne"),
        CatalogCategoryDef("society", "Rozmowy i Społeczeństwo"),
        CatalogCategoryDef("tech_biz", "Technologia i Biznes")
    )

    fun getRadiosForCategory(ctx: Context, categoryId: String): List<OnlineRadioStation> {
        if (categoryId == "fav") return FavoritesAndRecentsStore.getFavoriteRadios(ctx)
        if (categoryId == "recent") return FavoritesAndRecentsStore.getRecentRadios(ctx)

        radioMemoryCache.get(categoryId)?.let { if (it.isNotEmpty()) return it }
        val diskCached = loadCachedRadios(ctx, categoryId)
        if (diskCached != null && diskCached.isNotEmpty()) {
            radioMemoryCache.put(categoryId, diskCached)
            return diskCached
        }

        val fetched = fetchRadiosCategoryNetwork(categoryId)
        if (fetched.isNotEmpty()) {
            radioMemoryCache.put(categoryId, fetched)
            saveCachedRadios(ctx, categoryId, fetched)
            return fetched
        }
        return Catalog.radios.map { presetToOnlineStation(it) }
    }

    fun getPodcastsForCategory(ctx: Context, categoryId: String): List<OnlinePodcastShow> {
        if (categoryId == "fav") return FavoritesAndRecentsStore.getFavoritePodcasts(ctx)

        podcastMemoryCache.get(categoryId)?.let { if (it.isNotEmpty()) return it }
        val diskCached = loadCachedPodcasts(ctx, categoryId)
        if (diskCached != null && diskCached.isNotEmpty()) {
            podcastMemoryCache.put(categoryId, diskCached)
            return diskCached
        }

        val fetched = fetchPodcastsCategoryNetwork(categoryId)
        if (fetched.isNotEmpty()) {
            podcastMemoryCache.put(categoryId, fetched)
            saveCachedPodcasts(ctx, categoryId, fetched)
            return fetched
        }
        return emptyList()
    }

    fun searchRadiosOnline(query: String, limit: Int = 40): List<OnlineRadioStation> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val enc = URLEncoder.encode(q, "UTF-8")
        val path = "/json/stations/search?name=$enc&hidebroken=true&order=clickcount&reverse=true&limit=80"
        val plFirst = fetchRadioBrowserPath("/json/stations/search?name=$enc&countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=60", "Wyniki")
        val global = if (plFirst.size < 12) fetchRadioBrowserPath(path, "Wyniki") else emptyList()
        return deduplicateRadios(plFirst + global).take(limit)
    }

    fun searchPodcastsOnline(query: String, limit: Int = 35): List<OnlinePodcastShow> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val enc = URLEncoder.encode(q, "UTF-8")
        val url = "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&limit=$limit"
        val raw = httpGetText(url, 7000) ?: return emptyList()
        return parseItunesSearchJson(
            rawJson = raw,
            categoryKey = "search",
            allowedGenreIds = null,
            allowedGenreNames = null,
            blockedKeywords = emptyList()
        )
    }

    private fun fetchRadiosCategoryNetwork(categoryId: String): List<OnlineRadioStation> {
        val result = ArrayList<OnlineRadioStation>()
        when (categoryId) {
            "top_pl" -> {
                for (p in Catalog.radios) {
                    result.add(presetToOnlineStation(p))
                }
                val online = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=140",
                    genreLabel = "Top Polska"
                )
                result.addAll(online)
            }
            "rock" -> {
                val r1 = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&tag=rock&hidebroken=true&order=clickcount&reverse=true&limit=90",
                    genreLabel = "Rock i Alternatywa",
                    mustContainAnyTag = listOf("rock", "metal", "alternative", "indie", "punk", "classic rock", "hard rock"),
                    mustExcludeTags = listOf("disco", "disco polo", "dance", "club", "hiphop", "kids", "christian")
                )
                result.addAll(r1)
            }
            "news" -> {
                for (p in Catalog.radios) {
                    val n = normalizePl(p.name)
                    if (n.contains("tok") || n.contains("357") || n.contains("nowy swiat")) {
                        result.add(presetToOnlineStation(p))
                    }
                }
                val r1 = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&tag=news&hidebroken=true&order=clickcount&reverse=true&limit=70",
                    genreLabel = "Informacje i Publicystyka",
                    mustContainAnyTag = listOf("news", "talk", "information", "public", "informacje", "publicystyka"),
                    mustExcludeTags = listOf("disco", "dance", "club", "techno", "metal")
                )
                val r2 = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&tag=talk&hidebroken=true&order=clickcount&reverse=true&limit=50",
                    genreLabel = "Informacje i Publicystyka",
                    mustContainAnyTag = listOf("news", "talk", "information", "public", "culture"),
                    mustExcludeTags = listOf("disco", "dance", "club", "techno")
                )
                result.addAll(r1)
                result.addAll(r2)
            }
            "retro" -> {
                val r1 = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&tag=80s&hidebroken=true&order=clickcount&reverse=true&limit=65",
                    genreLabel = "Lata 80 / 90",
                    mustContainAnyTag = listOf("80s", "90s", "70s", "oldies", "retro", "classic hits", "gold"),
                    mustExcludeTags = listOf("techno", "rap", "hiphop", "metal")
                )
                val r2 = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&tag=oldies&hidebroken=true&order=clickcount&reverse=true&limit=55",
                    genreLabel = "Złote Hity",
                    mustContainAnyTag = listOf("80s", "90s", "70s", "oldies", "retro", "classic hits", "gold"),
                    mustExcludeTags = listOf("techno", "rap", "hiphop")
                )
                result.addAll(r1)
                result.addAll(r2)
            }
            "pop_dance" -> {
                val r1 = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&tag=pop&hidebroken=true&order=clickcount&reverse=true&limit=75",
                    genreLabel = "Pop i Hity",
                    mustContainAnyTag = listOf("pop", "hits", "top 40", "dance", "club", "electronic", "house"),
                    mustExcludeTags = listOf("talk", "religion", "catholic", "christian", "classical", "jazz")
                )
                val r2 = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&tag=dance&hidebroken=true&order=clickcount&reverse=true&limit=60",
                    genreLabel = "Klubowe",
                    mustContainAnyTag = listOf("dance", "club", "house", "electronic", "edm"),
                    mustExcludeTags = listOf("talk", "religion", "classical")
                )
                result.addAll(r1)
                result.addAll(r2)
            }
            "chill_jazz" -> {
                val r1 = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&tag=jazz&hidebroken=true&order=clickcount&reverse=true&limit=55",
                    genreLabel = "Jazz",
                    mustContainAnyTag = listOf("jazz", "smooth", "blues", "soul", "chillout", "chill", "ambient", "classical", "lounge"),
                    mustExcludeTags = listOf("disco", "metal", "punk", "hardcore")
                )
                val r2 = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&tag=chillout&hidebroken=true&order=clickcount&reverse=true&limit=55",
                    genreLabel = "Chillout",
                    mustContainAnyTag = listOf("chillout", "chill", "ambient", "lounge", "smooth", "downtempo", "classical"),
                    mustExcludeTags = listOf("disco", "metal", "hardcore")
                )
                result.addAll(r1)
                result.addAll(r2)
            }
            "regional" -> {
                val regionalQueries = listOf(
                    "Polskie Radio", "Radio Krakow", "Radio Wroclaw", "Radio Gdansk",
                    "Radio Poznan", "Radio Katowice", "Radio Szczecin", "Radio Lodz",
                    "Radio Lublin", "Radio Bialystok", "Radio Opole", "Radio Rzeszow",
                    "Radio Kielce", "Radio Olsztyn", "Radio PiK", "Radio Kolor", "Radio Kampus"
                )
                val r1 = fetchRadioBrowserPath(
                    path = "/json/stations/search?countrycode=PL&tag=local&hidebroken=true&order=clickcount&reverse=true&limit=70",
                    genreLabel = "Regionalne"
                )
                result.addAll(r1)
                for (rq in regionalQueries.take(8)) {
                    val enc = URLEncoder.encode(rq, "UTF-8")
                    val sub = fetchRadioBrowserPath(
                        path = "/json/stations/search?name=$enc&countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=4",
                        genreLabel = "Regionalne"
                    )
                    result.addAll(sub)
                }
            }
        }
        return deduplicateRadios(result).take(90)
    }

    private fun fetchRadioBrowserPath(
        path: String,
        genreLabel: String,
        mustContainAnyTag: List<String>? = null,
        mustExcludeTags: List<String>? = null
    ): List<OnlineRadioStation> {
        val out = ArrayList<OnlineRadioStation>()
        for (mirror in radioBrowserMirrors) {
            val raw = httpGetText(mirror + path, 6500) ?: continue
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optInt("lastcheckok", 1) != 1) continue
                    val stream = o.optString("url_resolved", "").ifBlank { o.optString("url", "") }.trim()
                    val rawName = o.optString("name", "").trim()
                    if (stream.isBlank() || rawName.isBlank()) continue
                    if (stream.endsWith(".m3u") || stream.endsWith(".pls")) continue

                    val tagsLower = o.optString("tags", "").lowercase(Locale.ROOT)
                    if (mustExcludeTags != null && mustExcludeTags.any { tagsLower.contains(it) }) {
                        continue
                    }
                    if (mustContainAnyTag != null && mustContainAnyTag.isNotEmpty()) {
                        val matchesTag = mustContainAnyTag.any { tagsLower.contains(it) }
                        if (!matchesTag) continue
                    }

                    val bitrate = o.optInt("bitrate", 128)
                    if (bitrate in 1..47) continue

                    val cleanTitle = cleanRadioDisplayName(rawName)
                    if (cleanTitle.length < 2) continue

                    val state = o.optString("state", "").trim()
                    val sub = buildString {
                        append(genreLabel)
                        if (state.isNotBlank() && state.length <= 20) {
                            append(" • ")
                            append(state)
                        } else if (bitrate >= 64) {
                            append(" • ")
                            append(bitrate)
                            append(" kbps")
                        }
                    }

                    out.add(
                        OnlineRadioStation(
                            id = "rb_" + o.optString("stationuuid", normalizeRadioKey(cleanTitle)),
                            name = cleanTitle,
                            streamUrl = stream,
                            faviconUrl = o.optString("favicon", "").trim(),
                            subtitle = sub,
                            bitrateKbps = if (bitrate > 0) bitrate else 128,
                            genreLabel = genreLabel
                        )
                    )
                }
                if (out.isNotEmpty()) break
            } catch (_: Throwable) {
            }
        }
        return out
    }

    private fun deduplicateRadios(items: List<OnlineRadioStation>): List<OnlineRadioStation> {
        val bestByKey = LinkedHashMap<String, OnlineRadioStation>()
        for (st in items) {
            val key = normalizeRadioKey(st.name)
            if (key.isBlank()) continue
            val existing = bestByKey.get(key)
            if (existing == null) {
                bestByKey.put(key, st)
            } else {
                val preferNew = existing.faviconUrl.isBlank() && st.faviconUrl.isNotBlank() && st.bitrateKbps >= existing.bitrateKbps
                if (preferNew) {
                    bestByKey.put(key, st)
                }
            }
        }
        return ArrayList(bestByKey.values)
    }

    private fun fetchPodcastsCategoryNetwork(categoryId: String): List<OnlinePodcastShow> {
        val collected = ArrayList<OnlinePodcastShow>()
        when (categoryId) {
            "top_pl" -> {
                val appleRss = httpGetText(
                    "https://rss.marketingtools.apple.com/api/v2/pl/podcasts/top/50/podcasts.json",
                    7000
                )
                if (!appleRss.isNullOrBlank()) {
                    try {
                        val feed = JSONObject(appleRss).optJSONObject("feed")
                        val results = feed?.optJSONArray("results")
                        if (results != null) {
                            val ids = ArrayList<String>()
                            for (i in 0 until results.length()) {
                                val r = results.optJSONObject(i) ?: continue
                                val id = r.optString("id", "")
                                if (id.isNotBlank()) ids.add(id)
                            }
                            for (chunk in ids.chunked(25)) {
                                val joined = chunk.joinToString(",")
                                val lookupRaw = httpGetText(
                                    "https://itunes.apple.com/lookup?id=$joined&country=PL&entity=podcast",
                                    7000
                                )
                                if (!lookupRaw.isNullOrBlank()) {
                                    collected.addAll(
                                        parseItunesSearchJson(
                                            rawJson = lookupRaw,
                                            categoryKey = "top_pl",
                                            allowedGenreIds = null,
                                            allowedGenreNames = null,
                                            blockedKeywords = emptyList()
                                        )
                                    )
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
                if (collected.isEmpty()) {
                    val fallbackRaw = httpGetText(
                        "https://itunes.apple.com/search?term=podcast+polska&country=PL&media=podcast&entity=podcast&limit=50",
                        7000
                    )
                    if (!fallbackRaw.isNullOrBlank()) {
                        collected.addAll(parseItunesSearchJson(fallbackRaw, "top_pl", null, null, emptyList()))
                    }
                }
            }

            "science" -> {
                // TWARDY FILTR NAUKOWY: wyłącznie oficjalne ID Apple Science/Astronomy/Physics/Nature
                // Blokada kanałów publicystyczno-podróżniczych (np. Cejrowski nigdy tu nie wejdzie!)
                val scienceGenreIds = setOf(
                    "1533", "1534", "1535", "1536", "1537", "1538", "1539", "1540", "1541"
                )
                val scienceGenreNames = setOf(
                    "science", "natural sciences", "astronomy", "physics", "earth sciences",
                    "life sciences", "chemistry", "mathematics", "nature", "nauka"
                )
                val blockedInScience = listOf(
                    "cejrowski", "boso przez", "polityk", "wyborcz", "kryminal", "morderst",
                    "kabaret", "horoskop", "astrologia", "tarot", "ezoteryk", "kazani", "religi"
                )
                val terms = listOf(
                    "Astrofaza",
                    "Radio Naukowe",
                    "Nauka To Lubię",
                    "Wszechnica",
                    "Copernicus Center",
                    "kosmos astronomia fizyka",
                    "nauka fizyka biologia"
                )
                for (t in terms) {
                    val enc = URLEncoder.encode(t, "UTF-8")
                    val url = "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&genreId=1533&limit=25"
                    val raw = httpGetText(url, 6500)
                    if (!raw.isNullOrBlank()) {
                        collected.addAll(
                            parseItunesSearchJson(
                                rawJson = raw,
                                categoryKey = "science",
                                allowedGenreIds = scienceGenreIds,
                                allowedGenreNames = scienceGenreNames,
                                blockedKeywords = blockedInScience
                            )
                        )
                    }
                }
            }

            "history" -> {
                val historyIds = setOf("1487")
                val historyNames = setOf("history", "historia")
                val blocked = listOf("cejrowski", "horoskop", "tarot", "komedia")
                val terms = listOf(
                    "historia polski",
                    "Podcast Wojenne Historie",
                    "Dudek o Historii",
                    "Historia Realna",
                    "II wojna światowa historia",
                    "starożytność średniowiecze historia"
                )
                for (t in terms) {
                    val enc = URLEncoder.encode(t, "UTF-8")
                    val raw = httpGetText(
                        "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&genreId=1487&limit=30",
                        6500
                    )
                    if (!raw.isNullOrBlank()) {
                        collected.addAll(
                            parseItunesSearchJson(raw, "history", historyIds, historyNames, blocked)
                        )
                    }
                }
            }

            "world" -> {
                val worldIds = setOf("1489", "1527", "1525", "1526")
                val worldNames = setOf("news", "politics", "daily news", "news commentary", "wiadomości", "polityka")
                val terms = listOf(
                    "Dział Zagraniczny",
                    "Raport o stanie świata",
                    "Ośrodek Studiów Wschodnich OSW",
                    "Szewko Na Wschód",
                    "Podkast amerykański",
                    "geopolityka świat polityka międzynarodowa"
                )
                for (t in terms) {
                    val enc = URLEncoder.encode(t, "UTF-8")
                    val raw = httpGetText(
                        "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&limit=20",
                        6500
                    )
                    if (!raw.isNullOrBlank()) {
                        collected.addAll(
                            parseItunesSearchJson(raw, "world", worldIds, worldNames, listOf("horoskop", "komedia"))
                        )
                    }
                }
            }

            "crime" -> {
                val crimeIds = setOf("1488")
                val crimeNames = setOf("true crime", "kryminalne")
                val terms = listOf("Kryminatorium", "kryminalne śledztwo zbrodnia", "Piąte Nie Zabijaj", "Zagadki Kryminalne")
                for (t in terms) {
                    val enc = URLEncoder.encode(t, "UTF-8")
                    val raw = httpGetText(
                        "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&genreId=1488&limit=30",
                        6500
                    )
                    if (!raw.isNullOrBlank()) {
                        collected.addAll(
                            parseItunesSearchJson(raw, "crime", crimeIds, crimeNames, emptyList())
                        )
                    }
                }
            }

            "society" -> {
                val socIds = setOf("1324", "1304", "1543", "1309")
                val socNames = setOf("society & culture", "personal journals", "education", "self-improvement", "interviews")
                val terms = listOf(
                    "Przemek Górczyk Podcast",
                    "Imponderabilia",
                    "WojewódzkiKędzierski",
                    "rozmowy wywiady społeczeństwo psychologia"
                )
                for (t in terms) {
                    val enc = URLEncoder.encode(t, "UTF-8")
                    val raw = httpGetText(
                        "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&limit=25",
                        6500
                    )
                    if (!raw.isNullOrBlank()) {
                        collected.addAll(
                            parseItunesSearchJson(raw, "society", socIds, socNames, emptyList())
                        )
                    }
                }
            }

            "tech_biz" -> {
                val techIds = setOf("1318", "1321", "1491", "1493")
                val techNames = setOf("technology", "business", "investing", "entrepreneurship", "management")
                val terms = listOf(
                    "technologia IT sztuczna inteligencja polska",
                    "biznes finanse gospodarka inwestowanie polska",
                    "Finanse Bardzo Osobiste"
                )
                for (t in terms) {
                    val enc = URLEncoder.encode(t, "UTF-8")
                    val raw = httpGetText(
                        "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&limit=25",
                        6500
                    )
                    if (!raw.isNullOrBlank()) {
                        collected.addAll(
                            parseItunesSearchJson(raw, "tech_biz", techIds, techNames, listOf("horoskop", "religia"))
                        )
                    }
                }
            }
        }

        val dedup = LinkedHashMap<String, OnlinePodcastShow>()
        for (item in collected) {
            val key = normalizePl(item.name)
            if (key.isNotBlank() && !dedup.containsKey(key)) {
                dedup.put(key, item)
            }
        }
        return ArrayList(dedup.values).take(60)
    }

    private fun parseItunesSearchJson(
        rawJson: String,
        categoryKey: String,
        allowedGenreIds: Set<String>?,
        allowedGenreNames: Set<String>?,
        blockedKeywords: List<String>
    ): List<OnlinePodcastShow> {
        val out = ArrayList<OnlinePodcastShow>()
        try {
            val root = JSONObject(rawJson)
            val results = root.optJSONArray("results") ?: return out
            for (i in 0 until results.length()) {
                val o = results.optJSONObject(i) ?: continue
                val name = o.optString("collectionName", "").ifBlank { o.optString("trackName", "") }.trim()
                val feedUrl = o.optString("feedUrl", "").trim()
                if (name.isBlank() || feedUrl.isBlank()) continue

                val artist = o.optString("artistName", "Podcast").trim()
                val primaryGenre = o.optString("primaryGenreName", "").trim()
                val combinedNorm = normalizePl("$name $artist $primaryGenre")

                if (blockedKeywords.any { combinedNorm.contains(normalizePl(it)) }) {
                    continue
                }

                if (allowedGenreIds != null || allowedGenreNames != null) {
                    var genreMatched = false
                    val gIdsArr = o.optJSONArray("genreIds")
                    if (gIdsArr != null && allowedGenreIds != null) {
                        for (g in 0 until gIdsArr.length()) {
                            val gid = gIdsArr.optString(g, "")
                            if (allowedGenreIds.contains(gid)) {
                                genreMatched = true
                                break
                            }
                        }
                    }
                    if (!genreMatched && allowedGenreNames != null) {
                        val pgLower = primaryGenre.lowercase(Locale.ROOT)
                        if (allowedGenreNames.contains(pgLower)) {
                            genreMatched = true
                        }
                    }
                    if (!genreMatched) continue
                }

                val rawArt = o.optString("artworkUrl600", "")
                    .ifBlank { o.optString("artworkUrl100", "") }
                val hdArt = upgradeItunesArtworkToHd(rawArt)
                val cid = o.optLong("collectionId", 0L)

                out.add(
                    OnlinePodcastShow(
                        id = if (cid > 0L) "it_$cid" else "it_" + normalizePl(name).replace(" ", "_"),
                        name = name,
                        artist = artist,
                        feedUrl = feedUrl,
                        artworkUrlHd = hdArt,
                        primaryGenre = translateGenreToPl(primaryGenre),
                        categoryKey = categoryKey
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun presetToOnlineStation(p: RadioPreset): OnlineRadioStation {
        return OnlineRadioStation(
            id = "preset_" + normalizeRadioKey(p.name),
            name = p.name,
            streamUrl = p.directUrls.firstOrNull() ?: "",
            faviconUrl = p.logoUrl,
            subtitle = p.subtitle,
            bitrateKbps = p.bitrateKbps,
            genreLabel = p.subtitle
        )
    }

    private fun loadCachedRadios(ctx: Context, categoryId: String): List<OnlineRadioStation>? {
        try {
            val sp = ctx.applicationContext.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
            val ts = sp.getLong("rad_ts_$categoryId", 0L)
            if (System.currentTimeMillis() - ts > CACHE_TTL_MS) return null
            val raw = sp.getString("rad_data_$categoryId", null) ?: return null
            val arr = JSONArray(raw)
            val out = ArrayList<OnlineRadioStation>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    OnlineRadioStation(
                        id = o.optString("id", ""),
                        name = o.optString("name", ""),
                        streamUrl = o.optString("streamUrl", ""),
                        faviconUrl = o.optString("faviconUrl", ""),
                        subtitle = o.optString("subtitle", ""),
                        bitrateKbps = o.optInt("bitrate", 128),
                        genreLabel = o.optString("genre", "")
                    )
                )
            }
            return out
        } catch (_: Throwable) {
            return null
        }
    }

    private fun saveCachedRadios(ctx: Context, categoryId: String, list: List<OnlineRadioStation>) {
        try {
            val arr = JSONArray()
            for (s in list) {
                val o = JSONObject()
                o.put("id", s.id)
                o.put("name", s.name)
                o.put("streamUrl", s.streamUrl)
                o.put("faviconUrl", s.faviconUrl)
                o.put("subtitle", s.subtitle)
                o.put("bitrate", s.bitrateKbps)
                o.put("genre", s.genreLabel)
                arr.put(o)
            }
            ctx.applicationContext
                .getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
                .edit()
                .putString("rad_data_$categoryId", arr.toString())
                .putLong("rad_ts_$categoryId", System.currentTimeMillis())
                .apply()
        } catch (_: Throwable) {
        }
    }

    private fun loadCachedPodcasts(ctx: Context, categoryId: String): List<OnlinePodcastShow>? {
        try {
            val sp = ctx.applicationContext.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
            val ts = sp.getLong("pod_ts_$categoryId", 0L)
            if (System.currentTimeMillis() - ts > CACHE_TTL_MS) return null
            val raw = sp.getString("pod_data_$categoryId", null) ?: return null
            val arr = JSONArray(raw)
            val out = ArrayList<OnlinePodcastShow>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    OnlinePodcastShow(
                        id = o.optString("id", ""),
                        name = o.optString("name", ""),
                        artist = o.optString("artist", ""),
                        feedUrl = o.optString("feedUrl", ""),
                        artworkUrlHd = o.optString("artworkUrlHd", ""),
                        primaryGenre = o.optString("primaryGenre", ""),
                        categoryKey = categoryId
                    )
                )
            }
            return out
        } catch (_: Throwable) {
            return null
        }
    }

    private fun saveCachedPodcasts(ctx: Context, categoryId: String, list: List<OnlinePodcastShow>) {
        try {
            val arr = JSONArray()
            for (p in list) {
                val o = JSONObject()
                o.put("id", p.id)
                o.put("name", p.name)
                o.put("artist", p.artist)
                o.put("feedUrl", p.feedUrl)
                o.put("artworkUrlHd", p.artworkUrlHd)
                o.put("primaryGenre", p.primaryGenre)
                arr.put(o)
            }
            ctx.applicationContext
                .getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
                .edit()
                .putString("pod_data_$categoryId", arr.toString())
                .putLong("pod_ts_$categoryId", System.currentTimeMillis())
                .apply()
        } catch (_: Throwable) {
        }
    }
}

// ============================================================================
// CACHE OKŁADEK DLA ANDROID AUTO I TELEFONU
// ============================================================================

object OnlineArtworkCache {
    private val memBytes = ConcurrentHashMap<String, ByteArray>()

    fun getOrDownloadCarThumbBytes(ctx: Context, imageUrl: String): ByteArray? {
        val clean = imageUrl.trim()
        if (!clean.startsWith("http")) return null
        memBytes.get(clean)?.let { return it }

        val dir = File(ctx.applicationContext.cacheDir, "majster_art_v1")
        if (!dir.exists()) dir.mkdirs()
        val fileKey = "thumb_" + clean.hashCode().toUInt().toString(16) + ".webp"
        val diskFile = File(dir, fileKey)
        if (diskFile.exists() && diskFile.length() > 100L) {
            try {
                val bytes = diskFile.readBytes()
                memBytes.put(clean, bytes)
                return bytes
            } catch (_: Throwable) {
            }
        }
        return try {
            val conn = (URL(clean).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 4500
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MajsterRadio/3.0")
            }
            val bmp = conn.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) } ?: return null
            val scaled = Bitmap.createScaledBitmap(bmp, 256, 256, true)
            val bos = ByteArrayOutputStream()
            val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            scaled.compress(fmt, 82, bos)
            val data = bos.toByteArray()
            FileOutputStream(diskFile).use { it.write(data) }
            memBytes.put(clean, data)
            data
        } catch (_: Throwable) {
            null
        }
    }
}

// ============================================================================
// GENERATOR IKON ZAKŁADEK I LOGOTYPÓW DLA ANDROID AUTO (ZERO BIAŁYCH KWADRATÓW)
// ============================================================================

object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    fun getTabIconPng(iconType: String): ByteArray {
        val key = "tab_icon_$iconType"
        cache.get(key)?.let { return it }

        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.TRANSPARENT)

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
                val cx = size / 2f
                val cy = size / 2f + 4f
                val outerR = 68f
                val innerR = 29f
                val path = Path()
                for (i in 0 until 10) {
                    val angle = Math.toRadians((i * 36.0) - 90.0)
                    val r = if (i % 2 == 0) outerR else innerR
                    val px = (cx + Math.cos(angle) * r).toFloat()
                    val py = (cy + Math.sin(angle) * r).toFloat()
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                c.drawPath(path, stroke)
            }
            "RECENT" -> {
                val rect = RectF(30f, 30f, 162f, 162f)
                c.drawArc(rect, -60f, 300f, false, stroke)
                val arrow = Path().apply {
                    moveTo(64f, 22f)
                    lineTo(58f, 56f)
                    lineTo(92f, 50f)
                }
                c.drawPath(arrow, stroke)
                c.drawLine(96f, 60f, 96f, 98f, stroke)
                c.drawLine(96f, 98f, 124f, 114f, stroke)
            }
            "RADIO" -> {
                val body = RectF(26f, 68f, 166f, 160f)
                c.drawRoundRect(body, 18f, 18f, stroke)
                c.drawLine(46f, 68f, 138f, 28f, stroke)
                c.drawCircle(70f, 114f, 20f, stroke)
                c.drawLine(112f, 98f, 146f, 98f, stroke)
                c.drawLine(112f, 128f, 146f, 128f, stroke)
            }
            "PODCAST" -> {
                val mic = RectF(74f, 28f, 118f, 106f)
                c.drawRoundRect(mic, 22f, 22f, stroke)
                val cup = RectF(52f, 56f, 140f, 130f)
                c.drawArc(cup, 0f, 180f, false, stroke)
                c.drawLine(96f, 130f, 96f, 162f, stroke)
                c.drawLine(68f, 162f, 124f, 162f, stroke)
            }
            "CATALOG" -> {
                val r = 10f
                c.drawRoundRect(RectF(30f, 30f, 86f, 86f), r, r, stroke)
                c.drawRoundRect(RectF(106f, 30f, 162f, 86f), r, r, stroke)
                c.drawRoundRect(RectF(30f, 106f, 86f, 162f), r, r, stroke)
                c.drawRoundRect(RectF(106f, 106f, 162f, 162f), r, r, stroke)
            }
            else -> {
                c.drawCircle(96f, 96f, 52f, stroke)
                c.drawCircle(96f, 96f, 16f, fill)
            }
        }

        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        val out = bos.toByteArray()
        cache.put(key, out)
        return out
    }

    fun getBrandLogoBytes(stationOrShowName: String, isPodcast: Boolean = false): ByteArray {
        val key = "brand_${isPodcast}_" + normalizePl(stationOrShowName)
        cache.get(key)?.let { return it }

        val bmp = renderBrandBitmap(stationOrShowName, isPodcast, 320)
        val bos = ByteArrayOutputStream()
        val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        bmp.compress(fmt, 86, bos)
        val bytes = bos.toByteArray()
        cache.put(key, bytes)
        return bytes
    }

    fun renderBrandBitmap(title: String, isPodcast: Boolean, sizePx: Int): Bitmap {
        val s = sizePx.toFloat()
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val norm = normalizePl(title)
        val rr = s * 0.14f
        val rect = RectF(0f, 0f, s, s)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        when {
            !isPodcast && (norm == "radio zet" || norm.startsWith("radio zet ")) -> {
                bgPaint.color = Color.parseColor("#E30613")
                c.drawRoundRect(rect, rr, rr, bgPaint)
                txtPaint.color = Color.WHITE
                txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                txtPaint.textSize = s * 0.14f
                c.drawText("radio", s * 0.56f, s * 0.34f, txtPaint)
                txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
                txtPaint.textSize = s * 0.36f
                c.drawText("ZET", s * 0.50f, s * 0.69f, txtPaint)
            }
            !isPodcast && norm.contains("eska") -> {
                val isRock = norm.contains("rock")
                bgPaint.color = if (isRock) Color.parseColor("#141414") else Color.parseColor("#F5F7FA")
                c.drawRoundRect(rect, rr, rr, bgPaint)
                txtPaint.color = if (isRock) Color.parseColor("#FF1744") else Color.parseColor("#0066CC")
                txtPaint.textSize = s * 0.30f
                c.drawText("eska", s * 0.52f, s * 0.56f, txtPaint)
                val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#FF6B00")
                    style = Paint.Style.FILL
                }
                c.drawRoundRect(RectF(s * 0.22f, s * 0.65f, s * 0.78f, s * 0.72f), s * 0.03f, s * 0.03f, accent)
                if (isRock) {
                    txtPaint.color = Color.WHITE
                    txtPaint.textSize = s * 0.14f
                    c.drawText("ROCK", s * 0.52f, s * 0.86f, txtPaint)
                }
            }
            !isPodcast && norm.contains("zlote przeboje") -> {
                bgPaint.shader = LinearGradient(
                    0f, 0f, s, s,
                    Color.parseColor("#7B1FA2"),
                    Color.parseColor("#4A0072"),
                    Shader.TileMode.CLAMP
                )
                c.drawRoundRect(rect, rr, rr, bgPaint)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = s * 0.14f
                c.drawText("RADIO ZŁOTE", s * 0.46f, s * 0.45f, txtPaint)
                txtPaint.textSize = s * 0.17f
                c.drawText("PRZEBOJE", s * 0.46f, s * 0.64f, txtPaint)
                val playP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF1744") }
                val tri = Path().apply {
                    moveTo(s * 0.78f, s * 0.40f)
                    lineTo(s * 0.91f, s * 0.52f)
                    lineTo(s * 0.78f, s * 0.64f)
                    close()
                }
                c.drawPath(tri, playP)
            }
            !isPodcast && norm.contains("plus") -> {
                bgPaint.color = Color.parseColor("#F5ECE6")
                c.drawRoundRect(rect, rr, rr, bgPaint)
                txtPaint.color = Color.parseColor("#D50000")
                txtPaint.textSize = s * 0.28f
                c.drawText("Plus", s * 0.42f, s * 0.56f, txtPaint)
                txtPaint.textSize = s * 0.12f
                c.drawText("RADIO", s * 0.74f, s * 0.54f, txtPaint)
            }
            !isPodcast && norm.contains("357") -> {
                bgPaint.color = Color.parseColor("#18181B")
                c.drawRoundRect(rect, rr, rr, bgPaint)
                val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF6B00") }
                c.drawRoundRect(RectF(s * 0.16f, s * 0.24f, s * 0.84f, s * 0.76f), s * 0.08f, s * 0.08f, box)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = s * 0.30f
                c.drawText("357", s * 0.50f, s * 0.61f, txtPaint)
            }
            !isPodcast && norm.contains("nowy swiat") -> {
                bgPaint.color = Color.parseColor("#0F172A")
                c.drawRoundRect(rect, rr, rr, bgPaint)
                val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#E11D48")
                    style = Paint.Style.STROKE
                    strokeWidth = s * 0.045f
                }
                c.drawCircle(s * 0.5f, s * 0.5f, s * 0.36f, ring)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = s * 0.25f
                c.drawText("RNŚ", s * 0.50f, s * 0.59f, txtPaint)
            }
            !isPodcast && norm.contains("rmf") -> {
                bgPaint.color = Color.parseColor("#FFD600")
                c.drawRoundRect(rect, rr, rr, bgPaint)
                txtPaint.color = Color.parseColor("#003399")
                txtPaint.textSize = s * 0.28f
                c.drawText("RMF", s * 0.50f, s * 0.54f, txtPaint)
                val sub = when {
                    norm.contains("maxx") -> "MAXX"
                    norm.contains("classic") -> "CLASSIC"
                    else -> "FM"
                }
                txtPaint.textSize = s * 0.16f
                c.drawText(sub, s * 0.50f, s * 0.74f, txtPaint)
            }
            !isPodcast && norm.contains("vox") -> {
                bgPaint.shader = LinearGradient(
                    0f, 0f, 0f, s,
                    Color.parseColor("#0072FF"),
                    Color.parseColor("#0037B3"),
                    Shader.TileMode.CLAMP
                )
                c.drawRoundRect(rect, rr, rr, bgPaint)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = s * 0.13f
                c.drawText("RADIO", s * 0.50f, s * 0.33f, txtPaint)
                txtPaint.textSize = s * 0.31f
                c.drawText("VOX", s * 0.50f, s * 0.62f, txtPaint)
                txtPaint.color = Color.parseColor("#FF4081")
                txtPaint.textSize = s * 0.13f
                c.drawText("FM", s * 0.50f, s * 0.81f, txtPaint)
            }
            !isPodcast && norm.contains("melo") -> {
                bgPaint.color = Color.parseColor("#C6FF00")
                c.drawRoundRect(rect, rr, rr, bgPaint)
                txtPaint.color = Color.parseColor("#1A1446")
                txtPaint.textSize = s * 0.28f
                c.drawText("melo.", s * 0.50f, s * 0.57f, txtPaint)
            }
            !isPodcast && norm.contains("tok") -> {
                bgPaint.color = Color.parseColor("#00384D")
                c.drawRoundRect(rect, rr, rr, bgPaint)
                txtPaint.color = Color.parseColor("#FFD600")
                txtPaint.textSize = s * 0.29f
                c.drawText("TOK", s * 0.50f, s * 0.53f, txtPaint)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = s * 0.16f
                c.drawText("FM", s * 0.50f, s * 0.74f, txtPaint)
            }
            !isPodcast && norm.contains("antyradio") -> {
                bgPaint.color = Color.parseColor("#141414")
                c.drawRoundRect(rect, rr, rr, bgPaint)
                txtPaint.color = Color.parseColor("#FF1744")
                txtPaint.textSize = s * 0.24f
                c.drawText("ANTY", s * 0.50f, s * 0.49f, txtPaint)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = s * 0.19f
                c.drawText("RADIO", s * 0.50f, s * 0.71f, txtPaint)
            }
            else -> {
                val hash = abs(norm.hashCode())
                val cTop = when (hash % 6) {
                    0 -> "#1E3A5F"
                    1 -> "#3B1D4A"
                    2 -> "#134E4A"
                    3 -> "#4A2511"
                    4 -> "#1E293B"
                    else -> "#3F1D2B"
                }
                val cBot = "#0B1017"
                val cAcc = when (hash % 4) {
                    0 -> "#FF8C00"
                    1 -> "#38BDF8"
                    2 -> "#F472B6"
                    else -> "#34D399"
                }
                bgPaint.shader = LinearGradient(
                    0f, 0f, s, s,
                    Color.parseColor(cTop),
                    Color.parseColor(cBot),
                    Shader.TileMode.CLAMP
                )
                c.drawRoundRect(rect, rr, rr, bgPaint)

                val words = title.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                val line1 = words.getOrNull(0)?.uppercase(Locale.getDefault()) ?: "AUDIO"
                val line2 = words.getOrNull(1)?.uppercase(Locale.getDefault()) ?: ""

                val barP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(cAcc) }
                c.drawRoundRect(RectF(s * 0.24f, s * 0.24f, s * 0.76f, s * 0.28f), s * 0.02f, s * 0.02f, barP)

                txtPaint.color = Color.WHITE
                if (line2.isBlank()) {
                    val clipped = if (line1.length > 7) line1.substring(0, 7) else line1
                    txtPaint.textSize = s * 0.22f
                    c.drawText(clipped, s * 0.50f, s * 0.58f, txtPaint)
                } else {
                    val l1 = if (line1.length > 9) line1.substring(0, 9) else line1
                    val l2 = if (line2.length > 9) line2.substring(0, 9) else line2
                    txtPaint.textSize = s * 0.17f
                    c.drawText(l1, s * 0.50f, s * 0.50f, txtPaint)
                    txtPaint.color = Color.parseColor(cAcc)
                    txtPaint.textSize = s * 0.16f
                    c.drawText(l2, s * 0.50f, s * 0.70f, txtPaint)
                }
            }
        }
        return bmp
    }
}

// ============================================================================
// FORWARDING PLAYER DLA KIEROWNICY ANDROID AUTO ORAZ 1X KLIK GALAXY BUDS+
// ============================================================================

@OptIn(UnstableApi::class)
class MajsterAutoForwardingPlayer(
    private val context: Context,
    player: Player
) : ForwardingPlayer(player) {

    var sessionRef: MediaLibraryService.MediaLibrarySession? = null

    override fun getAvailableCommands(): Player.Commands {
        return super.getAvailableCommands()
            .buildUpon()
            .add(COMMAND_SEEK_TO_NEXT)
            .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(COMMAND_SEEK_TO_PREVIOUS)
            .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .add(COMMAND_SEEK_FORWARD)
            .add(COMMAND_SEEK_BACK)
            .build()
    }

    override fun isCommandAvailable(command: Int): Boolean {
        if (
            command == COMMAND_SEEK_TO_NEXT ||
            command == COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ||
            command == COMMAND_SEEK_TO_PREVIOUS ||
            command == COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        ) {
            return true
        }
        return super.isCommandAvailable(command)
    }

    override fun pause() {
        if (shouldInterceptBtPlayPauseCall()) {
            RadioCommander.notifyBtVoiceSessionStarting(context)
            JoiAssistant.triggerHeadsetTouchListen(context)
            return
        }
        super.pause()
    }

    override fun play() {
        if (shouldInterceptBtPlayPauseCall()) {
            RadioCommander.notifyBtVoiceSessionStarting(context)
            JoiAssistant.triggerHeadsetTouchListen(context)
            return
        }
        super.play()
    }

    override fun seekToNext() {
        RadioCommander.nextStationOrSkip(context)
    }

    override fun seekToNextMediaItem() {
        RadioCommander.nextStationOrSkip(context)
    }

    override fun seekToPrevious() {
        RadioCommander.prevStationOrSkip(context)
    }

    override fun seekToPreviousMediaItem() {
        RadioCommander.prevStationOrSkip(context)
    }

    private fun shouldInterceptBtPlayPauseCall(): Boolean {
        if (!JoiAssistant.shouldInterceptBtSingleTapForVoice(context)) return false
        val callerPkg = sessionRef?.controllerForCurrentRequest?.packageName ?: return false
        val p = callerPkg.lowercase(Locale.ROOT)
        if (p == context.packageName.lowercase(Locale.ROOT)) return false
        if (p.contains("systemui")) return false
        if (p.contains("gearhead") || p.contains("car")) return false
        return p.contains("bluetooth") || p.contains("legacy") || p == "android"
    }
}

// ============================================================================
// GŁÓWNY SILNIK AUDIO, LINI CZASU, OPISÓW RSS I POWROTU A2DP NA SŁUCHAWKACH
// ============================================================================

@OptIn(UnstableApi::class)
object RadioCommander {
    private val ioExecutor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var player: ExoPlayer? = null
        private set

    @Volatile
    var isPodcastMode: Boolean = false
        private set

    @Volatile
    var currentTitle: String = "Wybierz stację lub podcast"
        private set

    @Volatile
    var currentSubtitle: String = "K-2049 Gotowy"
        private set

    @Volatile
    var currentArtworkUrl: String = ""
        private set

    @Volatile
    var currentDescription: String = ""
        private set

    @Volatile
    var currentLiveStreamTitle: String = ""
        private set

    @Volatile
    var currentStreamBitrateKbps: Int = 128
        private set

    @Volatile
    var currentRadioGenre: String = "Radio"
        private set

    @Volatile
    var currentEpisode: EpisodeItem? = null
        private set

    @Volatile
    var currentPodcastShow: OnlinePodcastShow? = null
        private set

    @Volatile
    var currentRadioStation: OnlineRadioStation? = null
        private set

    @Volatile
    var radioSessionStartedAtMs: Long = 0L
        private set

    @Volatile
    var statusMessage: String = "Gotowy"
        private set

    var uiListener: (() -> Unit)? = null

    private val recentRadioSongs = ArrayList<String>()
    private var mediaControllerBound = false
    private var networkCallbackRegistered = false
    private val waitingForNetworkReconnect = AtomicBoolean(false)
    private val wasPlayingBeforeBtVoice = AtomicBoolean(false)
    private var playbackSpeed: Float = 1.0f
    private var sleepTimerDeadlineMs: Long = 0L

    private val progressSaveRunnable = object : Runnable {
        override fun run() {
            try {
                val p = player
                val ep = currentEpisode
                val ctx = appContextRef
                if (ctx != null && p != null && isPodcastMode && ep != null && p.isPlaying) {
                    val pos = p.currentPosition
                    val dur = if (p.duration > 0L) p.duration else ep.durationSec * 1000L
                    PodcastHistoryStore.saveProgress(
                        ctx = ctx,
                        podcastName = ep.podcastName,
                        episodeTitle = ep.title,
                        audioUrl = ep.audioUrl,
                        positionMs = pos,
                        durationMs = dur,
                        pubDate = ep.pubDate,
                        description = ep.shortDescription.ifBlank { ep.description },
                        imageUrl = ep.imageUrl.ifBlank { currentArtworkUrl }
                    )
                }
                if (sleepTimerDeadlineMs > 0L && System.currentTimeMillis() >= sleepTimerDeadlineMs) {
                    sleepTimerDeadlineMs = 0L
                    player?.pause()
                    statusMessage = "Wyłącznik czasowy zatrzymał odtwarzanie"
                    notifyUi()
                }
            } catch (_: Throwable) {
            }
            mainHandler.postDelayed(this, 4000L)
        }
    }

    @Volatile
    private var appContextRef: Context? = null

    val isPlaying: Boolean
        get() = player?.isPlaying == true

    fun getRecentRadioTracks(): List<String> = synchronized(recentRadioSongs) {
        ArrayList(recentRadioSongs)
    }

    fun getPlaybackSpeed(): Float = playbackSpeed

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.75f, 2.25f)
        playbackSpeed = clamped
        mainHandler.post {
            player?.playbackParameters = PlaybackParameters(clamped)
            notifyUi()
        }
    }

    fun setSleepTimerMinutes(minutes: Int) {
        sleepTimerDeadlineMs = if (minutes <= 0) {
            0L
        } else {
            System.currentTimeMillis() + minutes * 60_000L
        }
        notifyUi()
    }

    fun getSleepTimerRemainingSec(): Long {
        if (sleepTimerDeadlineMs <= 0L) return 0L
        return max(0L, (sleepTimerDeadlineMs - System.currentTimeMillis()) / 1000L)
    }

    fun init(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        if (player != null) {
            ensureServiceBound(appCtx)
            return
        }
        mainHandler.post {
            if (player == null) {
                val loadControl = DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        15_000,
                        180_000,
                        1_500,
                        3_500
                    )
                    .build()

                val httpFactory = DefaultHttpDataSource.Factory()
                    .setUserAgent("MajsterRadio/3.0 (Android; K-2049)")
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(10_000)
                    .setReadTimeoutMs(15_000)

                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build()

                val exo = ExoPlayer.Builder(appCtx)
                    .setLoadControl(loadControl)
                    .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
                    .setAudioAttributes(audioAttrs, true)
                    .setHandleAudioBecomingNoisy(true)
                    .build()

                exo.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) {
                            waitingForNetworkReconnect.set(false)
                        }
                        notifyUi()
                    }

                    override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                        if (!isPodcastMode) {
                            val rawTitle = mediaMetadata.title?.toString()?.trim().orEmpty()
                            val stationName = currentRadioStation?.name ?: currentTitle
                            if (
                                rawTitle.isNotBlank() &&
                                !rawTitle.equals(stationName, ignoreCase = true) &&
                                rawTitle.length > 2
                            ) {
                                currentLiveStreamTitle = rawTitle
                                synchronized(recentRadioSongs) {
                                    if (recentRadioSongs.firstOrNull() != rawTitle) {
                                        recentRadioSongs.add(0, rawTitle)
                                        if (recentRadioSongs.size > 10) {
                                            recentRadioSongs.removeAt(recentRadioSongs.size - 1)
                                        }
                                    }
                                }
                                notifyUi()
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val ctx = appContextRef ?: return
                        if (!isNetworkConnected(ctx)) {
                            waitingForNetworkReconnect.set(true)
                            statusMessage = "Brak zasięgu — wznowię automatycznie po powrocie sieci..."
                            notifyUi()
                        } else {
                            statusMessage = "Ponawiam strumień..."
                            notifyUi()
                        }
                    }
                })

                player = exo
                mainHandler.removeCallbacks(progressSaveRunnable)
                mainHandler.postDelayed(progressSaveRunnable, 4000L)
                registerConnectivityRecovery(appCtx)
                ensureServiceBound(appCtx)
            }
        }
    }

    private fun ensureServiceBound(appCtx: Context) {
        if (mediaControllerBound) return
        mediaControllerBound = true
        try {
            val token = SessionToken(appCtx, ComponentName(appCtx, PlaybackService::class.java))
            val future = MediaController.Builder(appCtx, token).buildAsync()
            future.addListener({}, ContextCompat.getMainExecutor(appCtx))
        } catch (_: Throwable) {
            mediaControllerBound = false
        }
    }

    private fun registerConnectivityRecovery(appCtx: Context) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (waitingForNetworkReconnect.compareAndSet(true, false)) {
                        mainHandler.postDelayed({
                            val p = player ?: return@postDelayed
                            statusMessage = "Zasięg odzyskany — wznawiam..."
                            p.prepare()
                            p.play()
                            notifyUi()
                        }, 900L)
                    }
                }
            })
        } catch (_: Throwable) {
        }
    }

    private fun isNetworkConnected(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }

    // ------------------------------------------------------------------------
    // SYNCHRONIZACJA BLUETOOTH A2DP <-> SCO DLA SŁUCHAWEK GALAXY BUDS+
    // ------------------------------------------------------------------------

    fun notifyBtVoiceSessionStarting(ctx: Context) {
        mainHandler.post {
            val p = player ?: return@post
            if (hasBluetoothA2dpConnected(ctx)) {
                if (p.isPlaying) {
                    wasPlayingBeforeBtVoice.set(true)
                    p.pause()
                }
            }
        }
    }

    fun setAudioDucked(ducked: Boolean) {
        val ctx = appContextRef
        mainHandler.post {
            val p = player ?: return@post
            if (ducked) {
                if (ctx != null && hasBluetoothA2dpConnected(ctx)) {
                    if (p.isPlaying) {
                        wasPlayingBeforeBtVoice.set(true)
                        p.pause()
                    }
                } else {
                    p.volume = 0.14f
                }
            } else {
                p.volume = 1.0f
                if (ctx != null && hasBluetoothA2dpConnected(ctx)) {
                    val shouldResume = wasPlayingBeforeBtVoice.getAndSet(false)
                    scheduleBluetoothA2dpRestoreIfNeeded(ctx, shouldResume)
                }
            }
        }
    }

    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context, shouldResumePlayback: Boolean = true) {
        val appCtx = ctx.applicationContext
        ioExecutor.execute {
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            var waited = 0
            while (waited < 900 && am.isBluetoothScoOn) {
                try {
                    Thread.sleep(75L)
                } catch (_: Throwable) {
                }
                waited += 75
            }
            try {
                Thread.sleep(320L)
            } catch (_: Throwable) {
            }
            mainHandler.post {
                val p = player ?: return@post
                val a2dpDevice = findBluetoothA2dpOutputDevice(appCtx)
                if (a2dpDevice != null) {
                    try {
                        p.setPreferredAudioDevice(a2dpDevice)
                    } catch (_: Throwable) {
                    }
                }
                if (shouldResumePlayback || p.isPlaying) {
                    p.pause()
                    mainHandler.postDelayed({
                        val p2 = player ?: return@postDelayed
                        if (a2dpDevice != null) {
                            try {
                                p2.setPreferredAudioDevice(a2dpDevice)
                            } catch (_: Throwable) {
                            }
                        }
                        p2.play()
                        notifyUi()
                    }, 120L)
                }
            }
        }
    }

    private fun hasBluetoothA2dpConnected(ctx: Context): Boolean =
        findBluetoothA2dpOutputDevice(ctx) != null

    private fun findBluetoothA2dpOutputDevice(ctx: Context): AudioDeviceInfo? {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------------
    // ODTWARZANIE RADIA
    // ------------------------------------------------------------------------

    fun playRadioPreset(ctx: Context, preset: RadioPreset) {
        val online = OnlineCatalogRepository.presetToOnlineStation(preset)
        if (preset.directUrls.isNotEmpty()) {
            playOnlineStation(ctx, online, fallbackUrls = preset.directUrls.drop(1))
        } else {
            playOnlineRadioByQuery(ctx, preset.searchQuery)
        }
    }

    fun playCustomRadioStream(
        ctx: Context,
        name: String,
        streamUrl: String,
        subtitle: String = "Radio Online",
        logoUrl: String = "",
        bitrateKbps: Int = 128
    ) {
        playOnlineStation(
            ctx,
            OnlineRadioStation(
                id = "rad_" + normalizeRadioKey(name),
                name = name,
                streamUrl = streamUrl,
                faviconUrl = logoUrl,
                subtitle = subtitle,
                bitrateKbps = bitrateKbps,
                genreLabel = subtitle
            )
        )
    }

    fun playOnlineStation(
        ctx: Context,
        station: OnlineRadioStation,
        fallbackUrls: List<String> = emptyList()
    ) {
        init(ctx)
        if (station.streamUrl.isBlank()) {
            playOnlineRadioByQuery(ctx, station.name)
            return
        }
        FavoritesAndRecentsStore.recordRecentRadio(ctx, station)
        ioExecutor.execute {
            val carArt = OnlineArtworkCache.getOrDownloadCarThumbBytes(ctx, station.faviconUrl)
                ?: CarArtGenerator.getBrandLogoBytes(station.name, isPodcast = false)

            mainHandler.post {
                val p = player ?: return@post
                saveCurrentPodcastPositionIfNeeded(ctx)

                isPodcastMode = false
                currentEpisode = null
                currentPodcastShow = null
                currentRadioStation = station
                currentTitle = station.name
                currentSubtitle = station.subtitle.ifBlank { "Radio na żywo" }
                currentArtworkUrl = station.faviconUrl
                currentLiveStreamTitle = ""
                currentStreamBitrateKbps = station.bitrateKbps
                currentRadioGenre = station.genreLabel.ifBlank { station.subtitle }
                currentDescription = buildString {
                    append(station.name)
                    append(" — transmisja na żywo")
                    if (station.subtitle.isNotBlank()) {
                        append("\nKategoria: ")
                        append(station.subtitle)
                    }
                    if (station.bitrateKbps > 0) {
                        append("\nJakość strumienia: ")
                        append(station.bitrateKbps)
                        append(" kbps")
                    }
                }
                radioSessionStartedAtMs = System.currentTimeMillis()
                synchronized(recentRadioSongs) { recentRadioSongs.clear() }
                playbackSpeed = 1.0f
                p.playbackParameters = PlaybackParameters(1.0f)

                val extras = Bundle().apply {
                    putString("ext_desc", currentDescription)
                    putString("ext_hd_art", station.faviconUrl)
                    putInt("ext_bitrate", station.bitrateKbps)
                    putString("ext_genre", currentRadioGenre)
                }
                val meta = MediaMetadata.Builder()
                    .setTitle(station.name)
                    .setArtist(station.subtitle.ifBlank { "Radio na żywo" })
                    .setSubtitle(station.subtitle.ifBlank { "Radio na żywo" })
                    .setArtworkData(carArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .apply {
                        if (station.faviconUrl.startsWith("http")) {
                            setArtworkUri(Uri.parse(station.faviconUrl))
                        }
                    }
                    .setExtras(extras)
                    .build()

                val mediaItem = MediaItem.Builder()
                    .setMediaId("play_radio:" + station.name + "|" + station.streamUrl)
                    .setUri(station.streamUrl)
                    .setMediaMetadata(meta)
                    .build()

                statusMessage = "Łączenie: ${station.name}"
                p.setMediaItem(mediaItem)
                p.prepare()
                p.play()
                notifyUi()
            }
        }
    }

    fun playOnlineRadioByQuery(
        ctx: Context,
        query: String,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        init(ctx)
        ioExecutor.execute {
            val found = OnlineCatalogRepository.searchRadiosOnline(query, limit = 8)
            val best = found.firstOrNull()
            if (best != null) {
                playOnlineStation(ctx, best)
                onResult?.invoke(true, best.name)
            } else {
                mainHandler.post {
                    statusMessage = "Nie znaleziono stacji: $query"
                    notifyUi()
                }
                onResult?.invoke(false, query)
            }
        }
    }

    fun jumpToRadioLiveEdge() {
        mainHandler.post {
            val p = player ?: return@post
            if (!isPodcastMode) {
                if (p.isCurrentMediaItemLive && p.duration > 0L) {
                    p.seekToDefaultPosition()
                } else if (p.bufferedPosition > p.currentPosition + 1500L) {
                    p.seekTo(p.bufferedPosition)
                }
                p.play()
                notifyUi()
            }
        }
    }

    // ------------------------------------------------------------------------
    // ODTWARZANIE I PARSOWANIE PODCASTÓW (Z OPISAMI, CZASEM I OKŁADKĄ ODCINKA)
    // ------------------------------------------------------------------------

    fun fetchPodcastEpisodes(preset: PodcastPreset): List<EpisodeItem> {
        return fetchPodcastEpisodesByFeed(
            podcastName = preset.name,
            rssUrls = preset.rssUrls,
            itunesQuery = preset.itunesQuery.ifBlank { preset.name },
            fallbackArtworkUrl = preset.artworkUrl
        )
    }

    fun fetchPodcastEpisodesByFeed(
        podcastName: String,
        rssUrls: List<String>,
        itunesQuery: String = "",
        fallbackArtworkUrl: String = ""
    ): List<EpisodeItem> {
        val candidateFeeds = ArrayList<String>()
        candidateFeeds.addAll(rssUrls.filter { it.isNotBlank() })
        if (candidateFeeds.isEmpty()) {
            val q = itunesQuery.ifBlank { podcastName }
            val resolved = findFeedViaItunes(q)
            if (!resolved.first.isNullOrBlank()) {
                candidateFeeds.add(resolved.first!!)
            }
        }
        for (feed in candidateFeeds) {
            val xml = httpGetText(feed, 9000) ?: continue
            val parsed = parseRssFeed(xml, podcastName, fallbackArtworkUrl)
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    private fun findFeedViaItunes(query: String): Pair<String?, String?> {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val raw = httpGetText(
                "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&limit=5",
                6500
            ) ?: return Pair(null, null)
            val arr = JSONObject(raw).optJSONArray("results") ?: return Pair(null, null)
            val first = arr.optJSONObject(0) ?: return Pair(null, null)
            val feed = first.optString("feedUrl", "").ifBlank { null }
            val art = upgradeItunesArtworkToHd(first.optString("artworkUrl600", ""))
            Pair(feed, art)
        } catch (_: Throwable) {
            Pair(null, null)
        }
    }

    private fun parseRssFeed(
        xmlContent: String,
        defaultPodcastName: String,
        fallbackArtworkUrl: String
    ): List<EpisodeItem> {
        val episodes = ArrayList<EpisodeItem>()
        try {
            val factory = XmlPullParserFactory.newInstance().apply {
                isNamespaceAware = false
            }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xmlContent))

            var channelImage = fallbackArtworkUrl
            var insideItem = false
            var currentTag = ""

            var epTitle = ""
            var epAudioUrl = ""
            var epPubRaw = ""
            var epDesc = ""
            var epSummary = ""
            var epDurationRaw = ""
            var epImage = ""

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val rawName = parser.name ?: ""
                        currentTag = rawName.lowercase(Locale.ROOT)
                        if (currentTag == "item" || currentTag == "entry") {
                            insideItem = true
                            epTitle = ""
                            epAudioUrl = ""
                            epPubRaw = ""
                            epDesc = ""
                            epSummary = ""
                            epDurationRaw = ""
                            epImage = ""
                        } else if (!insideItem && (currentTag == "itunes:image" || currentTag.endsWith(":image"))) {
                            val href = parser.getAttributeValue(null, "href").orEmpty()
                            if (href.startsWith("http") && channelImage.isBlank()) {
                                channelImage = upgradeItunesArtworkToHd(href)
                            }
                        } else if (insideItem) {
                            when {
                                currentTag == "enclosure" -> {
                                    val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                    if (u.startsWith("http")) epAudioUrl = u
                                }
                                currentTag == "media:content" && epAudioUrl.isBlank() -> {
                                    val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                    val type = parser.getAttributeValue(null, "type").orEmpty()
                                    if (u.startsWith("http") && (type.contains("audio") || u.contains(".mp3") || u.contains(".m4a"))) {
                                        epAudioUrl = u
                                    }
                                }
                                currentTag == "itunes:image" || currentTag == "media:thumbnail" -> {
                                    val href = (parser.getAttributeValue(null, "href")
                                        ?: parser.getAttributeValue(null, "url")).orEmpty().trim()
                                    if (href.startsWith("http")) {
                                        epImage = upgradeItunesArtworkToHd(href)
                                    }
                                }
                            }
                        }
                    }

                    XmlPullParser.TEXT -> {
                        val text = parser.text ?: ""
                        if (insideItem && text.isNotBlank()) {
                            when (currentTag) {
                                "title" -> if (epTitle.isBlank()) epTitle = text.trim()
                                "pubdate", "published", "dc:date" -> if (epPubRaw.isBlank()) epPubRaw = text.trim()
                                "description", "content:encoded" -> {
                                    if (text.length > epDesc.length) epDesc = text
                                }
                                "itunes:summary", "itunes:subtitle" -> {
                                    if (text.length > epSummary.length) epSummary = text
                                }
                                "itunes:duration" -> if (epDurationRaw.isBlank()) epDurationRaw = text.trim()
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        val endName = (parser.name ?: "").lowercase(Locale.ROOT)
                        if (endName == "item" || endName == "entry") {
                            insideItem = false
                            if (epTitle.isNotBlank() && epAudioUrl.isNotBlank()) {
                                val epoch = parseRssDateEpoch(epPubRaw)
                                val niceDate = formatPolishEpisodeDate(epoch, epPubRaw)
                                val durSec = parseItunesDurationSec(epDurationRaw)
                                val durLabel = formatDurationPolish(durSec)
                                val rawBody = if (epDesc.length >= epSummary.length) epDesc else epSummary
                                val fullClean = cleanHtmlToReadableText(rawBody, preserveLineBreaks = true)
                                val shortClean = makeShortEpisodeSnippet(fullClean)
                                val bestImg = epImage.ifBlank { channelImage }

                                episodes.add(
                                    EpisodeItem(
                                        title = cleanHtmlToReadableText(epTitle, preserveLineBreaks = false),
                                        audioUrl = epAudioUrl,
                                        pubDate = niceDate,
                                        pubEpochMs = epoch,
                                        podcastName = defaultPodcastName,
                                        description = fullClean,
                                        shortDescription = shortClean,
                                        durationSec = durSec,
                                        durationLabel = durLabel,
                                        imageUrl = bestImg
                                    )
                                )
                            }
                            if (episodes.size >= 80) break
                        }
                        currentTag = ""
                    }
                }
                event = parser.next()
            }
        } catch (_: Throwable) {
        }
        return episodes
    }

    fun playPodcastEpisode(
        ctx: Context,
        preset: PodcastPreset?,
        episode: EpisodeItem,
        startPositionMs: Long = -1L,
        podcastShow: OnlinePodcastShow? = null
    ) {
        init(ctx)
        ioExecutor.execute {
            val saved = PodcastHistoryStore.getProgressForUrl(ctx, episode.audioUrl)
            val resumeMs = when {
                startPositionMs >= 0L -> startPositionMs
                saved != null && saved.positionMs > 5_000L -> {
                    if (saved.durationMs > 0L && saved.positionMs > saved.durationMs - 20_000L) 0L
                    else saved.positionMs
                }
                else -> 0L
            }

            val hdArt = episode.imageUrl
                .ifBlank { podcastShow?.artworkUrlHd ?: preset?.artworkUrl ?: "" }
            val carArt = OnlineArtworkCache.getOrDownloadCarThumbBytes(ctx, hdArt)
                ?: CarArtGenerator.getBrandLogoBytes(episode.podcastName, isPodcast = true)

            mainHandler.post {
                val p = player ?: return@post
                saveCurrentPodcastPositionIfNeeded(ctx)

                isPodcastMode = true
                currentRadioStation = null
                currentEpisode = episode
                currentPodcastShow = podcastShow ?: OnlinePodcastShow(
                    id = "pod_" + normalizePl(episode.podcastName),
                    name = episode.podcastName,
                    artist = preset?.subtitle ?: episode.podcastName,
                    feedUrl = preset?.rssUrls?.firstOrNull() ?: "",
                    artworkUrlHd = hdArt,
                    primaryGenre = preset?.subtitle ?: "Podcast",
                    categoryKey = "pod"
                )
                currentTitle = episode.title
                currentSubtitle = episode.podcastName
                currentArtworkUrl = hdArt
                currentDescription = episode.description.ifBlank { episode.shortDescription }
                currentLiveStreamTitle = ""

                val extras = Bundle().apply {
                    putString("ext_desc", currentDescription)
                    putString("ext_short_desc", episode.shortDescription)
                    putLong("ext_dur_sec", episode.durationSec)
                    putString("ext_dur_label", episode.durationLabel)
                    putString("ext_pub_date", episode.pubDate)
                    putString("ext_hd_art", hdArt)
                    putString("ext_podcast_name", episode.podcastName)
                }

                val meta = MediaMetadata.Builder()
                    .setTitle(episode.title)
                    .setArtist(episode.podcastName)
                    .setSubtitle(episode.podcastName)
                    .setArtworkData(carArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .apply {
                        if (hdArt.startsWith("http")) {
                            setArtworkUri(Uri.parse(hdArt))
                        }
                    }
                    .setExtras(extras)
                    .build()

                val item = MediaItem.Builder()
                    .setMediaId("play_ep:" + episode.audioUrl)
                    .setUri(episode.audioUrl)
                    .setMediaMetadata(meta)
                    .build()

                p.playbackParameters = PlaybackParameters(playbackSpeed)
                if (resumeMs > 0L) {
                    p.setMediaItem(item, resumeMs)
                    statusMessage = "Wznowiono od ${formatDurationPolish(resumeMs / 1000L)}"
                } else {
                    p.setMediaItem(item)
                    statusMessage = "Odtwarzam: ${episode.podcastName}"
                }
                p.prepare()
                p.play()
                notifyUi()
            }
        }
    }

    fun resumeLastPodcast(ctx: Context, preset: PodcastPreset? = null): Boolean {
        val saved = if (preset != null) {
            PodcastHistoryStore.getLastForPodcast(ctx, preset.name)
        } else {
            PodcastHistoryStore.getLastGlobal(ctx)
        } ?: return false

        val ep = EpisodeItem(
            title = saved.episodeTitle,
            audioUrl = saved.audioUrl,
            pubDate = saved.pubDate,
            pubEpochMs = saved.updatedAtMs,
            podcastName = saved.podcastName,
            description = saved.description,
            shortDescription = makeShortEpisodeSnippet(saved.description),
            durationSec = saved.durationMs / 1000L,
            durationLabel = formatDurationPolish(saved.durationMs / 1000L),
            imageUrl = saved.imageUrl
        )
        playPodcastEpisode(ctx, preset, ep, startPositionMs = saved.positionMs)
        return true
    }

    // ------------------------------------------------------------------------
    // WSPÓLNE STEROWANIE (PLAY, PAUSE, SEEK, PRZEŁĄCZANIE STACJI)
    // ------------------------------------------------------------------------

    fun togglePlayPause(ctx: Context) {
        init(ctx)
        mainHandler.post {
            val p = player ?: return@post
            if (p.isPlaying) {
                saveCurrentPodcastPositionIfNeeded(ctx)
                p.pause()
            } else {
                if (p.mediaItemCount == 0) {
                    val firstFav = FavoritesAndRecentsStore.getFavoriteRadios(ctx).firstOrNull()
                    if (firstFav != null) {
                        playOnlineStation(ctx, firstFav)
                    } else {
                        Catalog.radios.firstOrNull()?.let { playRadioPreset(ctx, it) }
                    }
                } else {
                    p.play()
                }
            }
            notifyUi()
        }
    }

    fun pause() {
        mainHandler.post {
            appContextRef?.let { saveCurrentPodcastPositionIfNeeded(it) }
            player?.pause()
            notifyUi()
        }
    }

    fun play(ctx: Context) {
        init(ctx)
        mainHandler.post {
            player?.play()
            notifyUi()
        }
    }

    fun stop() {
        mainHandler.post {
            appContextRef?.let { saveCurrentPodcastPositionIfNeeded(it) }
            player?.stop()
            notifyUi()
        }
    }

    fun seekRelativeMs(deltaMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            val dur = p.duration
            val target = (p.currentPosition + deltaMs).coerceAtLeast(0L)
            val bounded = if (dur > 0L) min(target, dur) else target
            p.seekTo(bounded)
            appContextRef?.let { saveCurrentPodcastPositionIfNeeded(it) }
            notifyUi()
        }
    }

    fun seekToMs(targetMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            val clamped = targetMs.coerceAtLeast(0L)
            p.seekTo(clamped)
            appContextRef?.let { saveCurrentPodcastPositionIfNeeded(it) }
            notifyUi()
        }
    }

    fun nextStationOrSkip(ctx: Context) {
        if (isPodcastMode) {
            seekRelativeMs(30_000L)
            return
        }
        val pool = FavoritesAndRecentsStore.getFavoriteRadios(ctx)
            .ifEmpty { Catalog.radios.map { OnlineCatalogRepository.presetToOnlineStation(it) } }
        if (pool.isEmpty()) return
        val curKey = normalizeRadioKey(currentTitle)
        val idx = pool.indexOfFirst { normalizeRadioKey(it.name) == curKey }
        val nextIdx = if (idx < 0) 0 else (idx + 1) % pool.size
        pool.getOrNull(nextIdx)?.let { playOnlineStation(ctx, it) }
    }

    fun prevStationOrSkip(ctx: Context) {
        if (isPodcastMode) {
            seekRelativeMs(-15_000L)
            return
        }
        val pool = FavoritesAndRecentsStore.getFavoriteRadios(ctx)
            .ifEmpty { Catalog.radios.map { OnlineCatalogRepository.presetToOnlineStation(it) } }
        if (pool.isEmpty()) return
        val curKey = normalizeRadioKey(currentTitle)
        val idx = pool.indexOfFirst { normalizeRadioKey(it.name) == curKey }
        val prevIdx = if (idx <= 0) pool.size - 1 else idx - 1
        pool.getOrNull(prevIdx)?.let { playOnlineStation(ctx, it) }
    }

    fun toggleCurrentFavorite(ctx: Context): Boolean {
        return if (isPodcastMode) {
            val show = currentPodcastShow ?: OnlinePodcastShow(
                id = "pod_" + normalizePl(currentSubtitle),
                name = currentSubtitle,
                artist = "Podcast",
                feedUrl = "",
                artworkUrlHd = currentArtworkUrl,
                primaryGenre = "Podcast",
                categoryKey = "fav"
            )
            val nowFav = FavoritesAndRecentsStore.toggleFavoritePodcast(ctx, show)
            notifyUi()
            nowFav
        } else {
            val st = currentRadioStation ?: OnlineRadioStation(
                id = "rad_" + normalizeRadioKey(currentTitle),
                name = currentTitle,
                streamUrl = "",
                faviconUrl = currentArtworkUrl,
                subtitle = currentSubtitle,
                bitrateKbps = currentStreamBitrateKbps,
                genreLabel = currentRadioGenre
            )
            val nowFav = FavoritesAndRecentsStore.toggleFavoriteRadio(ctx, st)
            notifyUi()
            nowFav
        }
    }

    fun isCurrentFavorite(ctx: Context): Boolean {
        return if (isPodcastMode) {
            FavoritesAndRecentsStore.isFavoritePodcast(ctx, currentSubtitle)
        } else {
            FavoritesAndRecentsStore.isFavoriteRadio(ctx, currentTitle)
        }
    }

    private fun saveCurrentPodcastPositionIfNeeded(ctx: Context) {
        val p = player ?: return
        val ep = currentEpisode ?: return
        if (!isPodcastMode) return
        val pos = p.currentPosition
        if (pos > 3_000L) {
            val dur = if (p.duration > 0L) p.duration else ep.durationSec * 1000L
            PodcastHistoryStore.saveProgress(
                ctx = ctx,
                podcastName = ep.podcastName,
                episodeTitle = ep.title,
                audioUrl = ep.audioUrl,
                positionMs = pos,
                durationMs = dur,
                pubDate = ep.pubDate,
                description = ep.shortDescription.ifBlank { ep.description },
                imageUrl = ep.imageUrl.ifBlank { currentArtworkUrl }
            )
        }
    }

    private fun notifyUi() {
        mainHandler.post {
            uiListener?.invoke()
        }
    }
}

// ============================================================================
// USŁUGA MEDIA3 (ANDROID AUTO + TELEFON + SŁUCHAWKI GALAXY BUDS+)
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

        const val CMD_TOGGLE_FAVORITE = "ACTION_TOGGLE_FAVORITE"
        const val CMD_SET_SPEED = "ACTION_SET_SPEED"
        const val CMD_SLEEP_TIMER = "ACTION_SLEEP_TIMER"
        const val CMD_JUMP_LIVE = "ACTION_JUMP_LIVE"

        private const val EXTRA_CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val EXTRA_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val EXTRA_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val EXTRA_GROUP_TITLE = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val STYLE_LIST = 1
        private const val STYLE_GRID = 2
    }

    private var mediaLibrarySession: MediaLibrarySession? = null
    private val serviceExecutor = Executors.newCachedThreadPool()
    private val playableStationsById = ConcurrentHashMap<String, OnlineRadioStation>()
    private val browsablePodcastsById = ConcurrentHashMap<String, OnlinePodcastShow>()
    private val playableEpisodesById = ConcurrentHashMap<String, EpisodeItem>()
    private val cachedSearchResults = ConcurrentHashMap<String, List<MediaItem>>()

    override fun onCreate() {
        super.onCreate()
        RadioCommander.init(this)
        val exo = RadioCommander.player ?: return
        val forwarding = MajsterAutoForwardingPlayer(this, exo)

        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val sessionActivityPi = if (launchIntent != null) {
            PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else null

        val sessionBuilder = MediaLibrarySession.Builder(this, forwarding, LibraryCallback())
        if (sessionActivityPi != null) {
            sessionBuilder.setSessionActivity(sessionActivityPi)
        }
        val builtSession = sessionBuilder.build()
        forwarding.sessionRef = builtSession
        mediaLibrarySession = builtSession
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onDestroy() {
        mediaLibrarySession?.release()
        mediaLibrarySession = null
        super.onDestroy()
    }

    private fun buildFavoriteCommandButton(): CommandButton {
        val fav = RadioCommander.isCurrentFavorite(this)
        val iconRes = if (fav) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off
        val label = if (fav) "Usuń z Ulubionych" else "Dodaj do Ulubionych"
        return CommandButton.Builder()
            .setDisplayName(label)
            .setIconResId(iconRes)
            .setSessionCommand(SessionCommand(CMD_TOGGLE_FAVORITE, Bundle.EMPTY))
            .build()
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val base = super.onConnect(session, controller)
            val sessionCommands = base.availableSessionCommands.buildUpon()
                .add(SessionCommand(CMD_TOGGLE_FAVORITE, Bundle.EMPTY))
                .add(SessionCommand(CMD_SET_SPEED, Bundle.EMPTY))
                .add(SessionCommand(CMD_SLEEP_TIMER, Bundle.EMPTY))
                .add(SessionCommand(CMD_JUMP_LIVE, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setAvailablePlayerCommands(base.availablePlayerCommands)
                .setCustomLayout(ImmutableList.of(buildFavoriteCommandButton()))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_TOGGLE_FAVORITE -> {
                    RadioCommander.toggleCurrentFavorite(this@PlaybackService)
                    session.setCustomLayout(ImmutableList.of(buildFavoriteCommandButton()))
                    mediaLibrarySession?.notifyChildrenChanged(TAB_FAV_RADIOS, 50, null)
                    mediaLibrarySession?.notifyChildrenChanged(POD_FAVORITES, 50, null)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                CMD_SET_SPEED -> {
                    val spd = args.getFloat("speed", 1.0f)
                    RadioCommander.setPlaybackSpeed(spd)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                CMD_SLEEP_TIMER -> {
                    val mins = args.getInt("minutes", 0)
                    RadioCommander.setSleepTimerMinutes(mins)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                CMD_JUMP_LIVE -> {
                    RadioCommander.jumpToRadioLiveEdge()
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
            if (keyEvent != null) {
                val code = keyEvent.keyCode
                val isSingleTapCode = code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    code == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                    code == KeyEvent.KEYCODE_MEDIA_PLAY ||
                    code == KeyEvent.KEYCODE_HEADSETHOOK

                val pkg = controllerInfo.packageName.lowercase(Locale.ROOT)
                val fromCarOrUi = pkg.contains("gearhead") || pkg.contains("systemui") || isCarUiMode(this@PlaybackService)

                if (isSingleTapCode && !fromCarOrUi && JoiAssistant.shouldInterceptBtSingleTapForVoice(this@PlaybackService)) {
                    if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                        RadioCommander.notifyBtVoiceSessionStarting(this@PlaybackService)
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
            val rootExtras = Bundle().apply {
                putBoolean(EXTRA_CONTENT_STYLE_SUPPORTED, true)
                putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST)
                putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
                putBoolean(EXTRA_SEARCH_SUPPORTED, true)
            }
            val rootItem = MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("MajsterRadio")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setExtras(rootExtras)
                        .build()
                )
                .build()
            return Futures.immediateFuture(
                LibraryResult.ofItem(rootItem, LibraryParams.Builder().setExtras(rootExtras).build())
            )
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
            serviceExecutor.execute {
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
            serviceExecutor.execute {
                val results = executeFullSearch(query)
                cachedSearchResults.put(query.trim().lowercase(Locale.ROOT), results)
                session.notifySearchResultChanged(browser, query, results.size, params)
            }
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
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
            serviceExecutor.execute {
                val key = query.trim().lowercase(Locale.ROOT)
                val list = cachedSearchResults.get(key) ?: executeFullSearch(query).also {
                    cachedSearchResults.put(key, it)
                }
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
            val first = mediaItems.firstOrNull()
            if (first != null) {
                handlePlayMediaId(first.mediaId)
            }
            return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
        }

        private fun handlePlayMediaId(mediaId: String) {
            when {
                playableStationsById.containsKey(mediaId) -> {
                    val st = playableStationsById.get(mediaId) ?: return
                    RadioCommander.playOnlineStation(this@PlaybackService, st)
                }
                playableEpisodesById.containsKey(mediaId) -> {
                    val ep = playableEpisodesById.get(mediaId) ?: return
                    RadioCommander.playPodcastEpisode(this@PlaybackService, null, ep)
                }
                mediaId.startsWith("preset_radio:") -> {
                    val name = mediaId.removePrefix("preset_radio:")
                    val p = Catalog.radios.firstOrNull { it.name == name }
                    if (p != null) RadioCommander.playRadioPreset(this@PlaybackService, p)
                }
            }
            mainHandlerPostUpdateStar()
        }

        private fun mainHandlerPostUpdateStar() {
            Handler(Looper.getMainLooper()).postDelayed({
                mediaLibrarySession?.setCustomLayout(ImmutableList.of(buildFavoriteCommandButton()))
            }, 350L)
        }
    }

    private fun buildChildrenForParent(parentId: String): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        when (parentId) {
            ROOT_ID -> {
                out.add(makeTabFolder(TAB_FAV_RADIOS, "Ulubione", "FAV", playableHint = STYLE_GRID))
                out.add(makeTabFolder(TAB_RECENT_RADIOS, "Ostatnio", "RECENT", playableHint = STYLE_LIST))
                out.add(makeTabFolder(TAB_ALL_RADIOS, "Radio", "RADIO", browsableHint = STYLE_LIST, playableHint = STYLE_LIST))
                out.add(makeTabFolder(TAB_PODCASTS_ROOT, "Podcasty", "PODCAST", browsableHint = STYLE_LIST, playableHint = STYLE_LIST))
            }

            TAB_FAV_RADIOS -> {
                for (st in FavoritesAndRecentsStore.getFavoriteRadios(this)) {
                    out.add(makeRadioMediaItem(st))
                }
            }

            TAB_RECENT_RADIOS -> {
                for (st in FavoritesAndRecentsStore.getRecentRadios(this)) {
                    out.add(makeRadioMediaItem(st))
                }
            }

            TAB_ALL_RADIOS -> {
                for (cat in OnlineCatalogRepository.radioCategories) {
                    if (cat.id == "fav" || cat.id == "recent") continue
                    out.add(
                        makeSubFolder(
                            id = "rad_cat:" + cat.id,
                            title = cat.title,
                            subtitle = "Katalog stacji",
                            iconType = "RADIO",
                            playableHint = STYLE_LIST
                        )
                    )
                }
            }

            TAB_PODCASTS_ROOT -> {
                out.add(makeSubFolder(POD_FAVORITES, "Ulubione", "Twoje obserwowane podcasty", "FAV", browsableHint = STYLE_GRID))
                out.add(makeSubFolder(POD_RECENT, "Ostatnio", "Wznów słuchane odcinki", "RECENT", playableHint = STYLE_LIST))
                out.add(makeSubFolder(POD_CATALOG, "Katalog", "Top Polska i kategorie tematyczne", "CATALOG", browsableHint = STYLE_LIST))
            }

            POD_FAVORITES -> {
                for (show in FavoritesAndRecentsStore.getFavoritePodcasts(this)) {
                    out.add(makePodcastShowMediaItem(show))
                }
            }

            POD_RECENT -> {
                for (prog in PodcastHistoryStore.getRecentList(this, 25)) {
                    val ep = EpisodeItem(
                        title = prog.episodeTitle,
                        audioUrl = prog.audioUrl,
                        pubDate = prog.pubDate,
                        pubEpochMs = prog.updatedAtMs,
                        podcastName = prog.podcastName,
                        description = prog.description,
                        shortDescription = makeShortEpisodeSnippet(prog.description),
                        durationSec = prog.durationMs / 1000L,
                        durationLabel = "↺ od " + formatDurationPolish(prog.positionMs / 1000L),
                        imageUrl = prog.imageUrl
                    )
                    out.add(makeEpisodeMediaItem(ep))
                }
            }

            POD_CATALOG -> {
                for (cat in OnlineCatalogRepository.podcastCategories) {
                    if (cat.id == "fav" || cat.id == "recent") continue
                    out.add(
                        makeSubFolder(
                            id = "pod_cat:" + cat.id,
                            title = cat.title,
                            subtitle = "Katalog podcastów",
                            iconType = "PODCAST",
                            browsableHint = STYLE_GRID
                        )
                    )
                }
            }

            else -> {
                when {
                    parentId.startsWith("rad_cat:") -> {
                        val cid = parentId.removePrefix("rad_cat:")
                        val list = OnlineCatalogRepository.getRadiosForCategory(this, cid)
                        for (st in list) {
                            out.add(makeRadioMediaItem(st))
                        }
                    }
                    parentId.startsWith("pod_cat:") -> {
                        val cid = parentId.removePrefix("pod_cat:")
                        val shows = OnlineCatalogRepository.getPodcastsForCategory(this, cid)
                        for (show in shows) {
                            out.add(makePodcastShowMediaItem(show))
                        }
                    }
                    browsablePodcastsById.containsKey(parentId) -> {
                        val show = browsablePodcastsById.get(parentId)
                        if (show != null) {
                            val episodes = RadioCommander.fetchPodcastEpisodesByFeed(
                                podcastName = show.name,
                                rssUrls = if (show.feedUrl.isNotBlank()) listOf(show.feedUrl) else emptyList(),
                                itunesQuery = show.name,
                                fallbackArtworkUrl = show.artworkUrlHd
                            )
                            for (ep in episodes) {
                                out.add(makeEpisodeMediaItem(ep))
                            }
                        }
                    }
                }
            }
        }
        return out
    }

    private fun executeFullSearch(query: String): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        val q = query.trim()
        if (q.isBlank()) return out

        val radios = OnlineCatalogRepository.searchRadiosOnline(q, limit = 18)
        for (st in radios) {
            out.add(makeRadioMediaItem(st, groupTitle = "Stacje radiowe"))
        }
        val podcasts = OnlineCatalogRepository.searchPodcastsOnline(q, limit = 18)
        for (show in podcasts) {
            out.add(makePodcastShowMediaItem(show, groupTitle = "Podcasty"))
        }
        return out
    }

    private fun makeTabFolder(
        id: String,
        title: String,
        iconType: String,
        browsableHint: Int = STYLE_LIST,
        playableHint: Int = STYLE_LIST
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_BROWSABLE_HINT, browsableHint)
            putInt(EXTRA_PLAYABLE_HINT, playableHint)
        }
        val png = CarArtGenerator.getTabIconPng(iconType)
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setArtworkData(png, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    private fun makeSubFolder(
        id: String,
        title: String,
        subtitle: String,
        iconType: String,
        browsableHint: Int = STYLE_LIST,
        playableHint: Int = STYLE_LIST
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_BROWSABLE_HINT, browsableHint)
            putInt(EXTRA_PLAYABLE_HINT, playableHint)
        }
        val png = CarArtGenerator.getTabIconPng(iconType)
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setArtworkData(png, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    private fun makeRadioMediaItem(st: OnlineRadioStation, groupTitle: String? = null): MediaItem {
        val mediaId = "st:" + normalizeRadioKey(st.name) + ":" + st.streamUrl.hashCode()
        playableStationsById.put(mediaId, st)

        val artBytes = OnlineArtworkCache.getOrDownloadCarThumbBytes(this, st.faviconUrl)
            ?: CarArtGenerator.getBrandLogoBytes(st.name, isPodcast = false)

        val extras = Bundle().apply {
            putString("ext_hd_art", st.faviconUrl)
            putInt("ext_bitrate", st.bitrateKbps)
            putString("ext_genre", st.genreLabel)
            putBoolean("ext_is_fav", FavoritesAndRecentsStore.isFavoriteRadio(this@PlaybackService, st.name))
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE, groupTitle)
        }

        val meta = MediaMetadata.Builder()
            .setTitle(st.name)
            .setSubtitle(st.subtitle)
            .setArtist(st.subtitle)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .apply {
                if (st.faviconUrl.startsWith("http")) setArtworkUri(Uri.parse(st.faviconUrl))
            }
            .setExtras(extras)
            .build()

        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(meta)
            .build()
    }

    private fun makePodcastShowMediaItem(show: OnlinePodcastShow, groupTitle: String? = null): MediaItem {
        val mediaId = "show:" + show.id
        browsablePodcastsById.put(mediaId, show)

        val artBytes = OnlineArtworkCache.getOrDownloadCarThumbBytes(this, show.artworkUrlHd)
            ?: CarArtGenerator.getBrandLogoBytes(show.name, isPodcast = true)

        val extras = Bundle().apply {
            putString("ext_hd_art", show.artworkUrlHd)
            putString("ext_artist", show.artist)
            putString("ext_genre", show.primaryGenre)
            putString("ext_feed_url", show.feedUrl)
            putBoolean("ext_is_fav", FavoritesAndRecentsStore.isFavoritePodcast(this@PlaybackService, show.name))
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE, groupTitle)
        }

        val meta = MediaMetadata.Builder()
            .setTitle(show.name)
            .setSubtitle(show.artist)
            .setArtist(show.artist)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .apply {
                if (show.artworkUrlHd.startsWith("http")) setArtworkUri(Uri.parse(show.artworkUrlHd))
            }
            .setExtras(extras)
            .build()

        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(meta)
            .build()
    }

    private fun makeEpisodeMediaItem(ep: EpisodeItem): MediaItem {
        val mediaId = "ep:" + ep.audioUrl.hashCode()
        playableEpisodesById.put(mediaId, ep)

        val artBytes = OnlineArtworkCache.getOrDownloadCarThumbBytes(this, ep.imageUrl)
            ?: CarArtGenerator.getBrandLogoBytes(ep.podcastName, isPodcast = true)

        val saved = PodcastHistoryStore.getProgressForUrl(this, ep.audioUrl)
        val subLine = buildString {
            if (ep.pubDate.isNotBlank()) append(ep.pubDate)
            if (ep.durationLabel.isNotBlank()) {
                if (isNotEmpty()) append(" • ")
                append(ep.durationLabel)
            }
            if (saved != null && saved.positionMs > 5_000L && !ep.durationLabel.startsWith("↺")) {
                append(" • ↺ ")
                append(formatDurationPolish(saved.positionMs / 1000L))
            }
        }

        val extras = Bundle().apply {
            putString("ext_desc", ep.description)
            putString("ext_short_desc", ep.shortDescription)
            putLong("ext_dur_sec", ep.durationSec)
            putString("ext_dur_label", ep.durationLabel)
            putString("ext_pub_date", ep.pubDate)
            putString("ext_hd_art", ep.imageUrl)
            putString("ext_podcast_name", ep.podcastName)
            putString("ext_audio_url", ep.audioUrl)
            if (saved != null) {
                putLong("ext_saved_pos_ms", saved.positionMs)
                putLong("ext_saved_dur_ms", saved.durationMs)
            }
        }

        val meta = MediaMetadata.Builder()
            .setTitle(ep.title)
            .setSubtitle(subLine.ifBlank { ep.podcastName })
            .setArtist(ep.podcastName)
            .setDescription(ep.shortDescription)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .apply {
                if (ep.imageUrl.startsWith("http")) setArtworkUri(Uri.parse(ep.imageUrl))
            }
            .setExtras(extras)
            .build()

        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(meta)
            .build()
    }
}

// ============================================================================
// USŁUGA NASŁUCHU TŁA (VOICE GUARD — BEZ PRZEŁĄCZANIA SŁUCHAWEK NA GŁOŚNIK)
// ============================================================================

class VoiceGuardService : Service() {

    companion object {
        private const val CHANNEL_ID = "majster_voice_guard_ch"
        private const val NOTIF_ID = 2049

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, VoiceGuardService::class.java)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, VoiceGuardService::class.java))
        }
    }

    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotifChannel()
        startForeground(NOTIF_ID, buildNotification())
        isRunning = true
        running.set(true)
        acquirePartialWakeLock()
        startStandbyLoop()
        sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(packageName))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP_GUARD") {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
        releaseWakeLock()
        sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(packageName))
        super.onDestroy()
    }

    private fun startStandbyLoop() {
        workerThread = Thread {
            val sr = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sr,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return@Thread

            val headsetActive = hasExternalHeadsetConnected(this)
            val audioSource = if (headsetActive) {
                MediaRecorder.AudioSource.MIC
            } else {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            }

            var rec: AudioRecord? = null
            var ns: NoiseSuppressor? = null
            var aec: AcousticEchoCanceler? = null
            try {
                rec = AudioRecord(
                    audioSource,
                    sr,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) return@Thread
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(rec.audioSessionId)
                }
                if (!headsetActive && AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(rec.audioSessionId)
                }
                rec.startRecording()

                val buf = ShortArray(1024)
                var lastTriggerMs = 0L
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val read = rec.read(buf, 0, buf.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val sample = buf.get(i).toDouble()
                            sumSq += sample * sample
                        }
                        val rms = sqrt(sumSq / read)
                        val now = System.currentTimeMillis()
                        if (rms > 3600.0 && now - lastTriggerMs > 6500L) {
                            lastTriggerMs = now
                            try {
                                rec.stop()
                            } catch (_: Throwable) {
                            }
                            JoiAssistant.triggerHeadsetTouchListen(this@VoiceGuardService)
                            Thread.sleep(5200L)
                            if (running.get()) {
                                try {
                                    rec.startRecording()
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    } else {
                        Thread.sleep(60L)
                    }
                }
            } catch (_: SecurityException) {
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

    private fun hasExternalHeadsetConnected(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun acquirePartialWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajsterRadio::VoiceGuardLock").apply {
                setReferenceCounted(false)
                acquire(4 * 3600 * 1000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun createNotifChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Joi — czuwanie w tle",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, VoiceGuardService::class.java).apply { action = "STOP_GUARD" }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Joi aktywna w tle")
            .setContentText("Czuwanie głosowe bez wygaszania słuchawek")
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Wyłącz", stopPi)
            .setOngoing(true)
            .build()
    }
}

// ============================================================================
// FUNKCJE POMOCNICZE (HTML, DATY, CZAS TRWANIA, NORMALIZACJA)
// ============================================================================

private fun httpGetText(urlStr: String, timeoutMs: Int): String? {
    var conn: HttpURLConnection? = null
    return try {
        conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MajsterRadio/3.0 (Android; PL)")
            setRequestProperty("Accept", "application/json, application/xml, text/xml, */*")
        }
        conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: Throwable) {
        null
    } finally {
        try {
            conn?.disconnect()
        } catch (_: Throwable) {
        }
    }
}

private fun upgradeItunesArtworkToHd(url: String): String {
    val trimmed = url.trim()
    if (trimmed.isBlank()) return ""
    return trimmed
        .replace("100x100bb", "600x600bb")
        .replace("200x200bb", "600x600bb")
        .replace("170x170bb", "600x600bb")
        .replace("60x60bb", "600x600bb")
}

private fun cleanRadioDisplayName(raw: String): String {
    return raw
        .replace(Regex("\\s*[-–|]\\s*\\d+\\s*k?bps.*", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s*\\(\\d+\\s*k?bps\\)", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s*\\b(mp3|aac\\+?|ogg|stream\\s*\\d*)\\b", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s{2,}"), " ")
        .trim()
}

private fun normalizeRadioKey(name: String): String {
    return normalizePl(cleanRadioDisplayName(name))
        .replace("radio ", "")
        .replace(".pl", "")
        .replace(" fm", "")
        .replace(Regex("[^a-z0-9]"), "")
}

private fun cleanHtmlToReadableText(raw: String, preserveLineBreaks: Boolean): String {
    if (raw.isBlank()) return ""
    return try {
        val prepped = if (preserveLineBreaks) {
            raw.replace(Regex("(?i)<br\\s*/?>"), "\n")
                .replace(Regex("(?i)</p>"), "\n\n")
                .replace(Regex("(?i)</li>"), "\n")
        } else {
            raw
        }
        val spanned = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Html.fromHtml(prepped, Html.FROM_HTML_MODE_LEGACY)
        } else {
            @Suppress("DEPRECATION")
            Html.fromHtml(prepped)
        }
        val plain = spanned.toString()
            .replace('\u00A0', ' ')
        val cleaned = if (preserveLineBreaks) {
            plain.lines()
                .joinToString("\n") { it.trim() }
                .replace(Regex("\n{3,}"), "\n\n")
                .trim()
        } else {
            plain.replace(Regex("\\s+"), " ").trim()
        }
        if (cleaned.length > 4000) cleaned.substring(0, 4000) else cleaned
    } catch (_: Throwable) {
        raw.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim()
    }
}

private fun makeShortEpisodeSnippet(fullCleanText: String): String {
    if (fullCleanText.isBlank()) return ""
    val oneLine = fullCleanText.replace(Regex("\\s+"), " ").trim()
    return if (oneLine.length <= 185) oneLine else oneLine.substring(0, 182).trimEnd() + "…"
}

private fun parseItunesDurationSec(raw: String): Long {
    val t = raw.trim()
    if (t.isBlank()) return 0L
    if (t.all { it.isDigit() }) {
        return t.toLongOrNull() ?: 0L
    }
    val parts = t.split(":").mapNotNull { it.trim().toLongOrNull() }
    return when (parts.size) {
        3 -> parts.get(0) * 3600L + parts.get(1) * 60L + parts.get(2)
        2 -> parts.get(0) * 60L + parts.get(1)
        1 -> parts.get(0)
        else -> 0L
    }
}

fun formatDurationPolish(totalSec: Long): String {
    if (totalSec <= 0L) return ""
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return when {
        hours > 0L && mins > 0L -> "${hours} godz. ${mins} min"
        hours > 0L -> "${hours} godz."
        mins > 0L -> "${mins} min"
        else -> "${secs} s"
    }
}

private fun parseRssDateEpoch(raw: String): Long {
    if (raw.isBlank()) return 0L
    val patterns = listOf(
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "EEE, d MMM yyyy HH:mm:ss Z",
        "EEE, dd MMM yyyy HH:mm Z",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd HH:mm:ss"
    )
    for (pat in patterns) {
        try {
            val sdf = SimpleDateFormat(pat, Locale.US)
            val d = sdf.parse(raw.trim())
            if (d != null) return d.time
        } catch (_: Throwable) {
        }
    }
    return 0L
}

private fun formatPolishEpisodeDate(epochMs: Long, fallbackRaw: String): String {
    if (epochMs <= 0L) {
        return fallbackRaw.take(16)
    }
    val now = System.currentTimeMillis()
    val diffDays = (now - epochMs) / (24L * 3600_000L)
    val cal = Calendar.getInstance().apply { time = Date(epochMs) }
    val nowCal = Calendar.getInstance()
    if (diffDays in 0..6) {
        return when (cal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "pon."
            Calendar.TUESDAY -> "wt."
            Calendar.WEDNESDAY -> "śr."
            Calendar.THURSDAY -> "czw."
            Calendar.FRIDAY -> "pt."
            Calendar.SATURDAY -> "sob."
            else -> "niedz."
        }
    }
    val months = listOf("sty", "lut", "mar", "kwi", "maj", "cze", "lip", "sie", "wrz", "paź", "lis", "gru")
    val day = cal.get(Calendar.DAY_OF_MONTH)
    val m = months.getOrNull(cal.get(Calendar.MONTH)) ?: ""
    val year = cal.get(Calendar.YEAR)
    return if (year == nowCal.get(Calendar.YEAR)) {
        "$day $m"
    } else {
        "$day $m $year"
    }
}

private fun translateGenreToPl(raw: String): String {
    return when (raw.lowercase(Locale.ROOT)) {
        "science", "natural sciences" -> "Nauka"
        "astronomy" -> "Astronomia"
        "physics" -> "Fizyka"
        "history" -> "Historia"
        "true crime" -> "Kryminalne"
        "news", "daily news", "news commentary" -> "Informacje i Świat"
        "politics" -> "Geopolityka"
        "society & culture" -> "Społeczeństwo"
        "technology" -> "Technologia"
        "business" -> "Biznes"
        else -> raw.ifBlank { "Podcast" }
    }
}

private fun isCarUiMode(ctx: Context): Boolean {
    return try {
        val um = ctx.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        um.currentModeType == Configuration.UI_MODE_TYPE_CAR
    } catch (_: Throwable) {
        false
    }
}

private fun normalizePl(input: String?): String {
    if (input.isNullOrBlank()) return ""
    val replaced = input.lowercase(Locale.ROOT)
        .replace('ł', 'l')
        .replace('ą', 'a')
        .replace('ć', 'c')
        .replace('ę', 'e')
        .replace('ń', 'n')
        .replace('ó', 'o')
        .replace('ś', 's')
        .replace('ź', 'z')
        .replace('ż', 'z')
    val decomposed = Normalizer.normalize(replaced, Normalizer.Form.NFD)
    return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").trim()
}
