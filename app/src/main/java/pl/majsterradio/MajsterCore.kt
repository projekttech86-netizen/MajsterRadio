package pl.majsterradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioDeviceCallback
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
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Xml
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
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
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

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
    val keywords: List<String>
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
    val keywords: List<String>
)

data class EpisodeItem(
    val title: String,
    val audioUrl: String,
    val pubDate: String = "",
    val durationLabel: String = ""
)

data class SavedProgress(
    val audioUrl: String,
    val podcastName: String,
    val episodeTitle: String,
    val positionMs: Long,
    val durationMs: Long,
    val accentHex: String,
    val updatedAt: Long
)

data class RecentRadioEntry(
    val name: String,
    val subtitle: String,
    val streamUrl: String,
    val isCatalogPreset: Boolean,
    val playedAt: Long
)

data class OnlineRadioHit(
    val name: String,
    val streamUrl: String,
    val subtitle: String
)

object Catalog {
    val radios = listOf(
        RadioPreset(
            "Radio Eska", "eska", "ESKA", "#FF5E00", "#FFFFFF",
            "eska.pl, Warszawa, PL", "#FF8A00", "Radio Eska Warszawa",
            listOf(
                "https://ic1.smcdn.pl/2380-1.mp3",
                "https://ic2.smcdn.pl/2380-1.mp3",
                "https://radio.stream.smcdn.pl/icradio-p/2380-1.aac/playlist.m3u8"
            ),
            listOf("eska", "eske", "eski", "radio eska")
        ),
        RadioPreset(
            "Radio ZET", "ZET", "ZET", "#E30613", "#FFFFFF",
            "radiozet.pl, Warszawa, PL", "#FF5252", "Radio ZET",
            listOf(
                "https://zt.cdn.eurozet.pl/zet-net.mp3",
                "https://n-15-12.dcs.redcdn.pl/sc/o2/Eurozet/live/audio.livx",
                "https://zet-net-01.cdn.eurozet.pl/zet-net.mp3"
            ),
            listOf("zet", "zetka", "zetke", "radio zet")
        ),
        RadioPreset(
            "VOX FM", "VOX", "VOX", "#FF9800", "#FFFFFF",
            "voxfm.pl, W rytmie hitów", "#00DCEB", "VOX FM",
            listOf(
                "https://ic1.smcdn.pl/3990-1.mp3",
                "https://ic2.smcdn.pl/3990-1.mp3",
                "https://radio.stream.smcdn.pl/icradio-p/3990-1.aac/playlist.m3u8"
            ),
            listOf("vox", "woks", "voks", "vox fm")
        ),
        RadioPreset(
            "Meloradio", "melo", "MELO", "#9C27B0", "#FFD54F",
            "meloradio.pl, Łagodne przeboje", "#AEEA00", "Meloradio",
            listOf(
                "https://ml.cdn.eurozet.pl/mel-net.mp3",
                "https://n-4-2.dcs.redcdn.pl/sc/o2/Eurozet/live/meloradio.livx"
            ),
            listOf("melo", "meloradio", "melo radio")
        ),
        RadioPreset(
            "Złote Przeboje", "ZŁOTE", "ZLOTE", "#FFB300", "#1A1200",
            "zloteprzeboje.pl, Warszawa, PL", "#FFD54F", "Złote Przeboje",
            listOf(
                "https://radiostream.pl/tuba9-1.mp3",
                "https://radiostream.pl/tuba8920-1.mp3",
                "https://fm.tuba.pl/play/9/2/radio-zlote-przeboje"
            ),
            listOf("zlote", "zlote przeboje", "klasyki")
        ),
        RadioPreset(
            "Radio 357", "357", "BOX", "#1D130B", "#FF8A00",
            "radio357.pl, Audycje autorskie", "#FF8A00", "Radio 357",
            listOf(
                "https://stream.rcs.revma.com/ye5kghkgcm0uv",
                "https://n17a-eu.rcs.revma.com/ye5kghkgcm0uv"
            ),
            listOf("357", "trzysta piecdziesiat", "radio 357")
        ),
        RadioPreset(
            "Radio Nowy Świat", "RNŚ", "BOX", "#0B1D26", "#00DCEB",
            "nowyswiat.online, Warszawa, PL", "#00DCEB", "Radio Nowy Świat",
            listOf(
                "https://stream.rcs.revma.com/ypqt40u0x1zuv",
                "https://n07a-eu.rcs.revma.com/ypqt40u0x1zuv"
            ),
            listOf("nowy swiat", "rns", "radio nowy swiat")
        ),
        RadioPreset(
            "TOK FM", "TOK", "BOX", "#0D3746", "#40C4FF",
            "tokfm.pl, Pierwsze Radio Informacyjne", "#00DCEB", "TOK FM",
            listOf(
                "https://radiostream.pl/tuba10-1.mp3",
                "https://fm.tuba.pl/play/10/2/radio-tok-fm"
            ),
            listOf("tok", "tok fm", "radio tok")
        ),
        RadioPreset(
            "Plus Warszawa", "Plus+", "PLUS", "#FFD600", "#0B1B3D",
            "radioplus.pl, Warszawa 96,5 FM", "#FFD740", "Radio Plus Warszawa",
            listOf(
                "https://ic1.smcdn.pl/4000-1.mp3",
                "https://ic2.smcdn.pl/4000-1.mp3",
                "https://pl02.cdn.eurozet.pl/plu-waw.mp3"
            ),
            listOf("plus", "plus warszawa", "radio plus")
        ),
        RadioPreset(
            "Radio Kolor", "103", "KOLOR", "#00ACC1", "#FFFFFF",
            "radiokolor.pl, Warszawa 103 FM", "#00E5FF", "Radio Kolor 103",
            listOf(
                "https://stream.radiokolor.pl:8000/kolor128.mp3",
                "http://stream.radiokolor.pl:8000/kolor128.mp3"
            ),
            listOf("kolor", "radio kolor", "sto trzy")
        ),
        RadioPreset(
            "Radio FaMa", "FaMa", "FAMA", "#1E88E5", "#FFEB3B",
            "radiofama.com.pl, Muzyczna energia", "#40C4FF", "Radio FaMa",
            listOf(
                "https://stream2.nadaje.com:8076/;stream.mp3",
                "http://stream2.nadaje.com:8076/;"
            ),
            listOf("fama", "radio fama")
        )
    )

    val podcasts = listOf(
        PodcastPreset(
            "Astrofaza", "ASTRO", "FAZA", "#0E293B", "#07131D", "#00DCEB",
            "Kosmos i astrofizyka • Piotr Kosek",
            listOf("https://anchor.fm/s/4b58f7dc/podcast/rss"),
            "Astrofaza",
            listOf("astrofaza", "astro faza", "kosmos")
        ),
        PodcastPreset(
            "Radio Naukowe", "NAUKA", "2049", "#2C1029", "#130712", "#FF4081",
            "Rozmowy z naukowcami • Karolina Głowacka",
            listOf("https://radionaukowe.pl/feed/podcast/"),
            "Radio Naukowe Karolina Głowacka",
            listOf("radio naukowe", "naukowe", "glowacka")
        ),
        PodcastPreset(
            "Dział Zagraniczny", "DZ", "REPORT", "#331A08", "#140903", "#FF9100",
            "Reportaże ze świata • Maciej Okraszewski",
            listOf("https://anchor.fm/s/127b1050/podcast/rss"),
            "Dział Zagraniczny",
            listOf("dzial zagraniczny", "zagraniczny", "okraszewski")
        ),
        PodcastPreset(
            "Przemek Górczyk", "PRZEMEK", "GÓRCZYK", "#2E1509", "#120804", "#FFAB40",
            "Długie rozmowy i wywiady",
            listOf("https://anchor.fm/s/12627b3c/podcast/rss"),
            "Przemek Górczyk Podcast",
            listOf("przemek", "gorczyk", "przemek gorczyk")
        ),
        PodcastPreset(
            "Nauka. To Lubię", "NAUKA", "TO LUBIĘ", "#0A223D", "#050F1C", "#40C4FF",
            "Popularyzacja nauki • dr Tomasz Rożek",
            listOf(),
            "Nauka To Lubię Tomasz Rożek",
            listOf("nauka to lubie", "rozek", "tomasz rozek")
        ),
        PodcastPreset(
            "Szewko • Na Wschód", "NA", "WSCHÓD", "#331018", "#140609", "#FF5252",
            "Geopolityka i Bliski Wschód • dr W. Szewko",
            listOf(),
            "Wojciech Szewko Na Wschód od Bliskiego Wschodu",
            listOf("szewko", "na wschod", "wojciech szewko", "bliskiego wschodu")
        ),
        PodcastPreset(
            "Wojciech Cejrowski", "WC", "STUDIO", "#2B2208", "#141003", "#FFD740",
            "Studio Dziki Zachód • Przegląd prasy",
            listOf(),
            "Wojciech Cejrowski Radiowy Przegląd Prasy",
            listOf("cejrowski", "wojciech cejrowski", "dziki zachod")
        ),
        PodcastPreset(
            "SCE TV • Woźniak", "SCE", "TV", "#122B1D", "#07140D", "#69F0AE",
            "Geopolityka i surowce • Piotr Woźniak",
            listOf(),
            "Piotr Woźniak geopolityka energia",
            listOf("sce", "sce tv", "piotr wozniak", "wozniak")
        ),
        PodcastPreset(
            "Cyprian Majcher", "CYPRIAN", "MAJCHER", "#261433", "#100817", "#EA80FC",
            "Rozmowy o technologii i świecie",
            listOf(),
            "Cyprian Majcher Podcast",
            listOf("cyprian", "majcher", "cyprian majcher")
        )
    )
}

// Magazyn Ulubionych (osobno dla Radia i Podcastow) oraz Ostatnio sluchanych stacji radiowych
object FavoritesAndRecentsStore {
    private const val PREF_NAME = "majster_auto_fav_recents"
    private const val KEY_FAV_RADIOS = "fav_radios_v1"
    private const val KEY_FAV_PODCASTS = "fav_podcasts_v1"
    private const val KEY_RECENT_RADIOS = "recent_radios_v1"

    private val defaultFavoriteRadios = listOf(
        "Plus Warszawa",
        "Radio ZET",
        "Złote Przeboje",
        "Radio Eska",
        "Radio 357",
        "Radio Nowy Świat"
    )

    private val defaultFavoritePodcasts = listOf(
        "Przemek Górczyk",
        "Astrofaza",
        "Dział Zagraniczny",
        "Szewko • Na Wschód",
        "Radio Naukowe"
    )

    fun getFavoriteRadioNames(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_FAV_RADIOS, null) ?: return defaultFavoriteRadios
        return parseStringList(raw).ifEmpty { defaultFavoriteRadios }
    }

    fun isRadioFavorite(context: Context, radioName: String): Boolean =
        getFavoriteRadioNames(context).any { it.equals(radioName, ignoreCase = true) }

    fun toggleFavoriteRadio(context: Context, radioName: String): Boolean {
        val current = getFavoriteRadioNames(context).toMutableList()
        val existingIdx = current.indexOfFirst { it.equals(radioName, ignoreCase = true) }
        val nowFav = if (existingIdx >= 0) {
            current.removeAt(existingIdx)
            false
        } else {
            current.add(0, radioName)
            true
        }
        saveStringList(context, KEY_FAV_RADIOS, current)
        return nowFav
    }

    fun getFavoritePodcastNames(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_FAV_PODCASTS, null) ?: return defaultFavoritePodcasts
        return parseStringList(raw).ifEmpty { defaultFavoritePodcasts }
    }

    fun isPodcastFavorite(context: Context, podcastName: String): Boolean =
        getFavoritePodcastsList(context).any { it.name.equals(podcastName, ignoreCase = true) }

    fun getFavoritePodcastsList(context: Context): List<PodcastPreset> {
        val names = getFavoritePodcastNames(context)
        val out = mutableListOf<PodcastPreset>()
        for (n in names) {
            Catalog.podcasts.firstOrNull { it.name.equals(n, ignoreCase = true) }?.let { out.add(it) }
        }
        return out
    }

    fun toggleFavoritePodcast(context: Context, podcastName: String): Boolean {
        val current = getFavoritePodcastNames(context).toMutableList()
        val existingIdx = current.indexOfFirst { it.equals(podcastName, ignoreCase = true) }
        val nowFav = if (existingIdx >= 0) {
            current.removeAt(existingIdx)
            false
        } else {
            current.add(0, podcastName)
            true
        }
        saveStringList(context, KEY_FAV_PODCASTS, current)
        return nowFav
    }

    fun recordRecentRadio(context: Context, name: String, subtitle: String, streamUrl: String, isCatalogPreset: Boolean) {
        if (name.isBlank()) return
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val existing = getRecentRadiosRaw(context).toMutableList()
        existing.removeAll { it.name.equals(name, ignoreCase = true) }
        existing.add(
            0,
            RecentRadioEntry(
                name = name,
                subtitle = subtitle,
                streamUrl = streamUrl,
                isCatalogPreset = isCatalogPreset,
                playedAt = System.currentTimeMillis()
            )
        )
        val arr = JSONArray()
        existing.take(20).forEach { r ->
            arr.put(JSONObject().apply {
                put("name", r.name)
                put("subtitle", r.subtitle)
                put("streamUrl", r.streamUrl)
                put("isCatalogPreset", r.isCatalogPreset)
                put("playedAt", r.playedAt)
            })
        }
        prefs.edit().putString(KEY_RECENT_RADIOS, arr.toString()).apply()
    }

    fun getRecentRadios(context: Context): List<RecentRadioEntry> {
        val saved = getRecentRadiosRaw(context)
        if (saved.isNotEmpty()) return saved
        return Catalog.radios.take(6).mapIndexed { idx, r ->
            RecentRadioEntry(
                name = r.name,
                subtitle = r.subtitle,
                streamUrl = r.directUrls.firstOrNull().orEmpty(),
                isCatalogPreset = true,
                playedAt = System.currentTimeMillis() - idx * 60_000L
            )
        }
    }

    private fun getRecentRadiosRaw(context: Context): List<RecentRadioEntry> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RECENT_RADIOS, null) ?: return emptyList()
        val out = mutableListOf<RecentRadioEntry>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("name").trim()
                if (name.isNotBlank()) {
                    out.add(
                        RecentRadioEntry(
                            name = name,
                            subtitle = o.optString("subtitle"),
                            streamUrl = o.optString("streamUrl"),
                            isCatalogPreset = o.optBoolean("isCatalogPreset", true),
                            playedAt = o.optLong("playedAt", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun parseStringList(raw: String): List<String> {
        val out = mutableListOf<String>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val s = arr.optString(i).trim()
                if (s.isNotBlank()) out.add(s)
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveStringList(context: Context, key: String, items: List<String>) {
        val arr = JSONArray()
        items.distinct().forEach { arr.put(it) }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(key, arr.toString())
            .apply()
    }
}

object PodcastHistoryStore {
    private const val PREF_NAME = "k2049_podcast_history"
    private const val KEY_JSON = "saved_episodes_v2"

    fun save(context: Context, item: SavedProgress) {
        if (item.positionMs < 4000L) return
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val existing = getAll(context).toMutableList()
        existing.removeAll { it.audioUrl == item.audioUrl || it.episodeTitle == item.episodeTitle }
        existing.add(0, item)
        val trimmed = existing.take(25)

        val arr = JSONArray()
        trimmed.forEach { s ->
            arr.put(JSONObject().apply {
                put("audioUrl", s.audioUrl)
                put("podcastName", s.podcastName)
                put("episodeTitle", s.episodeTitle)
                put("positionMs", s.positionMs)
                put("durationMs", s.durationMs)
                put("accentHex", s.accentHex)
                put("updatedAt", s.updatedAt)
            })
        }
        prefs.edit().putString(KEY_JSON, arr.toString()).apply()
    }

    fun getForUrl(context: Context, audioUrl: String): SavedProgress? =
        getAll(context).firstOrNull { it.audioUrl == audioUrl }

    fun getAll(context: Context): List<SavedProgress> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_JSON, null) ?: return emptyList()
        val out = mutableListOf<SavedProgress>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    SavedProgress(
                        audioUrl = o.optString("audioUrl"),
                        podcastName = o.optString("podcastName"),
                        episodeTitle = o.optString("episodeTitle"),
                        positionMs = o.optLong("positionMs", 0L),
                        durationMs = o.optLong("durationMs", 0L),
                        accentHex = o.optString("accentHex", "#FF8A00"),
                        updatedAt = o.optLong("updatedAt", 0L)
                    )
                )
            }
        } catch (_: Exception) {}
        return out.sortedByDescending { it.updatedAt }
    }
}

// Generator oryginalnych, kontrastowych logotypow stacji radiowych i podcastow oraz przezroczystych ikon zakladek dla Android Auto
object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    const val ICON_STAR = "ICON_STAR"
    const val ICON_RECENT = "ICON_RECENT"
    const val ICON_RADIO = "ICON_RADIO"
    const val ICON_PODCAST = "ICON_PODCAST"
    const val ICON_CATALOG = "ICON_CATALOG"

    // Ikony zakladek i podmenu rysowane biala linia na w 100% PRZEZROCZYSTYM tle PNG (zero bialych kwadratow w Android Auto!)
    fun getTabIconPngBytes(iconType: String): ByteArray {
        val cacheKey = "TAB_ICON_V3_$iconType"
        cache.get(cacheKey)?.let { return it }

        val size = 144
        val f = size.toFloat()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)

        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = f * 0.072f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        when (iconType) {
            ICON_STAR -> {
                // Gwiazdka (Ulubione) — identycznie jak na zdjeciu wzorcowym Android Auto
                val path = Path()
                val cx = f * 0.5f
                val cy = f * 0.52f
                val outerR = f * 0.36f
                val innerR = f * 0.155f
                for (i in 0 until 10) {
                    val angle = Math.toRadians((-90.0 + i * 36.0))
                    val r = if (i % 2 == 0) outerR else innerR
                    val x = (cx + cos(angle) * r).toFloat()
                    val y = (cy + sin(angle) * r).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                c.drawPath(path, stroke)
            }
            ICON_RECENT -> {
                // Zegar historii ze strzalka cofania (Ostatnio) — jak na zdjeciu wzorcowym
                val cx = f * 0.5f
                val cy = f * 0.52f
                val r = f * 0.33f
                val oval = RectF(cx - r, cy - r, cx + r, cy + r)
                c.drawArc(oval, -55f, 305f, false, stroke)

                // Grot strzalki na gorze z lewej
                val arrowX = (cx + cos(Math.toRadians(-110.0)) * r).toFloat()
                val arrowY = (cy + sin(Math.toRadians(-110.0)) * r).toFloat()
                c.drawLine(arrowX, arrowY, arrowX - f * 0.02f, arrowY - f * 0.13f, stroke)
                c.drawLine(arrowX, arrowY, arrowX + f * 0.13f, arrowY - f * 0.01f, stroke)

                // Wskazowki zegara
                c.drawLine(cx, cy, cx, cy - r * 0.52f, stroke)
                c.drawLine(cx, cy, cx + r * 0.42f, cy + r * 0.22f, stroke)
            }
            ICON_RADIO -> {
                // Odbiornik radiowy FM z antena
                val body = RectF(f * 0.17f, f * 0.38f, f * 0.83f, f * 0.80f)
                c.drawRoundRect(body, f * 0.08f, f * 0.08f, stroke)
                // Antena ukosna u gory
                c.drawLine(f * 0.28f, f * 0.38f, f * 0.68f, f * 0.18f, stroke)
                c.drawCircle(f * 0.70f, f * 0.17f, f * 0.038f, fill)
                // Pokretlo tunera i linie glosnika
                c.drawCircle(f * 0.65f, f * 0.59f, f * 0.09f, stroke)
                c.drawLine(f * 0.28f, f * 0.52f, f * 0.45f, f * 0.52f, stroke)
                c.drawLine(f * 0.28f, f * 0.66f, f * 0.45f, f * 0.66f, stroke)
            }
            ICON_PODCAST -> {
                // Mikrofon studyjny z falami (Podcasty)
                val capsule = RectF(f * 0.39f, f * 0.18f, f * 0.61f, f * 0.54f)
                c.drawRoundRect(capsule, f * 0.11f, f * 0.11f, stroke)
                val holder = RectF(f * 0.29f, f * 0.28f, f * 0.71f, f * 0.64f)
                c.drawArc(holder, 0f, 180f, false, stroke)
                c.drawLine(f * 0.5f, f * 0.64f, f * 0.5f, f * 0.80f, stroke)
                c.drawLine(f * 0.36f, f * 0.80f, f * 0.64f, f * 0.80f, stroke)
                // Boczne fale radiowe
                val waveL = RectF(f * 0.16f, f * 0.22f, f * 0.42f, f * 0.54f)
                c.drawArc(waveL, 135f, 90f, false, stroke)
                val waveR = RectF(f * 0.58f, f * 0.22f, f * 0.84f, f * 0.54f)
                c.drawArc(waveR, -45f, 90f, false, stroke)
            }
            else -> {
                // Katalog (siatka 2x2 kafelkow)
                val gap = f * 0.06f
                val m = f * 0.20f
                val half = f * 0.5f
                val r = f * 0.06f
                c.drawRoundRect(RectF(m, m, half - gap, half - gap), r, r, stroke)
                c.drawRoundRect(RectF(half + gap, m, f - m, half - gap), r, r, stroke)
                c.drawRoundRect(RectF(m, half + gap, half - gap, f - m), r, r, stroke)
                c.drawRoundRect(RectF(half + gap, half + gap, f - m, f - m), r, r, stroke)
            }
        }

        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        bmp.recycle()
        val bytes = bos.toByteArray()
        cache.put(cacheKey, bytes)
        return bytes
    }

    // Oryginalne, wyraziste logotypy stacji radiowych (wzorowane 1:1 na zdjeciach z auta i BrandBadgeView)
    fun getRadioLogoBytes(preset: RadioPreset): ByteArray =
        getPngBytes("BRAND_R_V3_${preset.name}", preset.code, "FM", preset.badgeBgHex, preset.badgeFgHex, preset.subtitleHex)

    fun getPodcastLogoBytes(preset: PodcastPreset): ByteArray =
        getPngBytes("BRAND_P_V3_${preset.name}", preset.topLine, preset.botLine, preset.badgeBgStart, preset.badgeBgEnd, preset.accentHex)

    fun getPngBytes(key: String, top: String, bot: String, bg1Hex: String, bg2Hex: String, accentHex: String): ByteArray {
        cache.get(key)?.let { return it }

        val size = 320
        val w = size.toFloat()
        val h = size.toFloat()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
        }
        val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val fullRect = RectF(0f, 0f, w, h)
        val radius = w * 0.14f

        val normKey = key.lowercase(Locale.ROOT)
        val normTop = top.lowercase(Locale.ROOT)

        when {
            // 1. PLUS WARSZAWA 96,5 FM — jasny kremowy kafelek z czerwonym logo Plus 96,5 FM (jak na Zdjeciu 2!)
            normKey.contains("plus") || normTop.contains("plus") -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#F8F1EC"), Color.parseColor("#EDE2DA"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                // Czerwony krzyzyk "P/+" po lewej + "lus" + "96,5 FM"
                textPaint.color = Color.parseColor("#C61A1A")
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC)
                textPaint.textAlign = Paint.Align.LEFT
                textPaint.textSize = h * 0.22f
                c.drawText("Plus", w * 0.11f, h * 0.49f, textPaint)

                subPaint.color = Color.parseColor("#D32F2F")
                subPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                subPaint.textAlign = Paint.Align.LEFT
                subPaint.textSize = h * 0.085f
                c.drawText("radio", w * 0.21f, h * 0.58f, subPaint)

                textPaint.textSize = h * 0.155f
                c.drawText("96,5", w * 0.51f, h * 0.50f, textPaint)
                subPaint.textSize = h * 0.09f
                c.drawText("FM", w * 0.81f, h * 0.50f, subPaint)

                subPaint.textAlign = Paint.Align.CENTER
                subPaint.color = Color.parseColor("#6D4C41")
                subPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                subPaint.textSize = h * 0.062f
                c.drawText("PRZEBOJE Z NUTĄ NOSTALGII", w * 0.5f, h * 0.70f, subPaint)
            }

            // 2. RADIO ZET — jasne tlo z dynamicznym czerwonym logotypem ZET i napisem "radio" u gory (jak na Zdjeciu 2!)
            normKey.contains("radio zet") || normTop == "zet" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#FAF5F5"), Color.parseColor("#EFE6E6"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                subPaint.color = Color.parseColor("#E30613")
                subPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                subPaint.textSize = h * 0.105f
                c.drawText("radio", w * 0.67f, h * 0.35f, subPaint)

                textPaint.color = Color.parseColor("#E30613")
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC)
                textPaint.textSize = h * 0.36f
                c.drawText("ZET", w * 0.49f, h * 0.66f, textPaint)

                // Charakterystyczne dynamiczne podkreslenie ZET
                shapePaint.color = Color.parseColor("#E30613")
                shapePaint.style = Paint.Style.STROKE
                shapePaint.strokeWidth = h * 0.032f
                shapePaint.strokeCap = Paint.Cap.ROUND
                c.drawLine(w * 0.16f, h * 0.73f, w * 0.84f, h * 0.68f, shapePaint)
            }

            // 3. RADIO ZLOTE PRZEBOJE — intensywny fiolet z bialym napisem i czerwonym znakiem play (jak na Zdjeciu 2 i 4!)
            normKey.contains("złote") || normKey.contains("zlote") || normTop.contains("złote") || normTop.contains("zlote") -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#7B1FA2"), Color.parseColor("#4A0072"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                subPaint.color = Color.WHITE
                subPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                subPaint.textAlign = Paint.Align.LEFT
                subPaint.textSize = h * 0.075f
                c.drawText("RADIO", w * 0.10f, h * 0.46f, subPaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textAlign = Paint.Align.LEFT
                textPaint.textSize = h * 0.145f
                c.drawText("ZŁOTE", w * 0.34f, h * 0.46f, textPaint)
                c.drawText("PRZEBOJE", w * 0.10f, h * 0.61f, textPaint)

                // Czerwony podwojny trojkat/strzalka po prawej stronie
                shapePaint.style = Paint.Style.FILL
                shapePaint.color = Color.parseColor("#FF1744")
                val p1 = Path().apply {
                    moveTo(w * 0.77f, h * 0.37f)
                    lineTo(w * 0.87f, h * 0.49f)
                    lineTo(w * 0.77f, h * 0.61f)
                    close()
                }
                val p2 = Path().apply {
                    moveTo(w * 0.85f, h * 0.37f)
                    lineTo(w * 0.95f, h * 0.49f)
                    lineTo(w * 0.85f, h * 0.61f)
                    close()
                }
                c.drawPath(p1, shapePaint)
                c.drawPath(p2, shapePaint)
            }

            // 4. RADIO ESKA — biala kapsula, pionowy napis RADIO, niebieskie "eska" i pomaranczowa kreska
            normKey.contains("eska") || normTop == "eska" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#FFFFFF"), Color.parseColor("#E8EEF5"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                shapePaint.style = Paint.Style.FILL
                shapePaint.color = Color.parseColor("#FF6D00")
                c.drawRoundRect(RectF(w * 0.30f, h * 0.63f, w * 0.84f, h * 0.68f), h * 0.025f, h * 0.025f, shapePaint)

                textPaint.color = Color.parseColor("#0066CC")
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.30f
                c.drawText("eska", w * 0.57f, h * 0.57f, textPaint)

                c.save()
                c.rotate(-90f, w * 0.19f, h * 0.50f)
                subPaint.color = Color.parseColor("#1E293B")
                subPaint.typeface = Typeface.DEFAULT_BOLD
                subPaint.textSize = h * 0.11f
                c.drawText("RADIO", w * 0.19f, h * 0.54f, subPaint)
                c.restore()
            }

            // 5. VOX FM — intensywny blekitny gradient, biale VOX i rozowy akcent DANCE / FM
            normKey.contains("vox") || normTop == "vox" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#0078FF"), Color.parseColor("#0033A8"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                subPaint.color = Color.WHITE
                subPaint.typeface = Typeface.DEFAULT_BOLD
                subPaint.textSize = h * 0.115f
                c.drawText("RADIO", w * 0.5f, h * 0.29f, subPaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.32f
                c.drawText("VOX", w * 0.5f, h * 0.59f, textPaint)

                shapePaint.style = Paint.Style.FILL
                shapePaint.color = Color.parseColor("#FF1E8A")
                c.drawRoundRect(RectF(w * 0.22f, h * 0.68f, w * 0.78f, h * 0.82f), h * 0.07f, h * 0.07f, shapePaint)
                subPaint.color = Color.WHITE
                subPaint.textSize = h * 0.095f
                c.drawText("FM • HITY", w * 0.5f, h * 0.78f, subPaint)
            }

            // 6. MELORADIO — limonkowe tlo i fioletowo-granatowy logotyp "melo."
            normKey.contains("melo") || normTop == "melo" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#DCFF00"), Color.parseColor("#AEEA00"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                textPaint.color = Color.parseColor("#3527B0")
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.29f
                c.drawText("melo.", w * 0.5f, h * 0.56f, textPaint)

                shapePaint.style = Paint.Style.FILL
                shapePaint.color = Color.parseColor("#3527B0")
                c.drawRoundRect(RectF(w * 0.20f, h * 0.64f, w * 0.80f, h * 0.685f), h * 0.02f, h * 0.02f, shapePaint)
            }

            // 7. RADIO 357 — charakterystyczna pomaranczowa kostka 357
            normKey.contains("357") || normTop == "357" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#FF6B00"), Color.parseColor("#D84315"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                subPaint.color = Color.parseColor("#FFF3E0")
                subPaint.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                subPaint.letterSpacing = 0.16f
                subPaint.textSize = h * 0.10f
                c.drawText("RADIO", w * 0.5f, h * 0.30f, subPaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.36f
                c.drawText("357", w * 0.5f, h * 0.67f, textPaint)
            }

            // 8. RADIO NOWY SWIAT — elegancka biel/granat z czerwonym znakiem RNS
            normKey.contains("nowy świat") || normKey.contains("nowy swiat") || normTop == "rnś" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#0F172A"), Color.parseColor("#1E293B"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                shapePaint.style = Paint.Style.FILL
                shapePaint.color = Color.parseColor("#E11D48")
                c.drawCircle(w * 0.5f, h * 0.43f, w * 0.26f, shapePaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.20f
                c.drawText("RNŚ", w * 0.5f, h * 0.50f, textPaint)

                subPaint.color = Color.parseColor("#F8FAFC")
                subPaint.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                subPaint.textSize = h * 0.085f
                c.drawText("NOWY ŚWIAT", w * 0.5f, h * 0.83f, subPaint)
            }

            // 9. TOK FM — granatowo-morski kafelek z zoltym kolem TOK i dopiskiem FM
            normKey.contains("tok") || normTop == "tok" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#004D66"), Color.parseColor("#002938"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                shapePaint.style = Paint.Style.FILL
                shapePaint.color = Color.parseColor("#FFD600")
                c.drawCircle(w * 0.44f, h * 0.50f, w * 0.27f, shapePaint)

                textPaint.color = Color.parseColor("#002938")
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.19f
                c.drawText("TOK", w * 0.44f, h * 0.57f, textPaint)

                textPaint.color = Color.WHITE
                textPaint.textSize = h * 0.15f
                c.drawText("FM", w * 0.81f, h * 0.56f, textPaint)
            }

            // 10. RADIO KOLOR 103 FM — turkusowo-malinowy logotyp 103 FM
            normKey.contains("kolor") || normTop == "103" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#00B8D4"), Color.parseColor("#006064"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                shapePaint.style = Paint.Style.FILL
                shapePaint.color = Color.parseColor("#FF4081")
                c.drawRoundRect(RectF(w * 0.16f, h * 0.20f, w * 0.84f, h * 0.36f), h * 0.08f, h * 0.08f, shapePaint)

                subPaint.color = Color.WHITE
                subPaint.typeface = Typeface.DEFAULT_BOLD
                subPaint.textSize = h * 0.095f
                c.drawText("RADIO KOLOR", w * 0.5f, h * 0.31f, subPaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.31f
                c.drawText("103", w * 0.5f, h * 0.65f, textPaint)

                subPaint.color = Color.parseColor("#FFEB3B")
                subPaint.textSize = h * 0.11f
                c.drawText("FM WARSZAWA", w * 0.5f, h * 0.82f, subPaint)
            }

            // 11. RADIO FAMA — intensywny niebieski z zoltym logotypem FaMa
            normKey.contains("fama") || normTop == "fama" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#1E88E5"), Color.parseColor("#0D47A1"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                subPaint.color = Color.WHITE
                subPaint.typeface = Typeface.DEFAULT_BOLD
                subPaint.textSize = h * 0.105f
                c.drawText("RADIO", w * 0.5f, h * 0.32f, subPaint)

                textPaint.color = Color.parseColor("#FFEB3B")
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC)
                textPaint.textSize = h * 0.28f
                c.drawText("FaMa", w * 0.5f, h * 0.63f, textPaint)
            }

            // 12. OKLADKI KANALOW PODCASTOWYCH — indywidualne okladki studyjne dla kazdego programu
            normKey.startsWith("brand_p_") || normKey.startsWith("p_") || normKey.startsWith("hist_") -> {
                val c1 = runCatching { Color.parseColor(bg1Hex) }.getOrDefault(Color.parseColor("#1E293B"))
                val c2 = runCatching { Color.parseColor(bg2Hex) }.getOrDefault(Color.parseColor("#0F172A"))
                val acc = runCatching { Color.parseColor(accentHex) }.getOrDefault(Color.parseColor("#FF8A00"))

                // Rozjasniamy gorny odcien, aby kafelki w aucie byly wyrazne i nasycone w dzien i w nocy
                val brightTop = Color.rgb(
                    (Color.red(c1) + (Color.red(acc) * 0.35f).toInt()).coerceAtMost(255),
                    (Color.green(c1) + (Color.green(acc) * 0.35f).toInt()).coerceAtMost(255),
                    (Color.blue(c1) + (Color.blue(acc) * 0.35f).toInt()).coerceAtMost(255)
                )
                bgPaint.shader = LinearGradient(0f, 0f, w, h, brightTop, c2, Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                // Dekoracyjny okrag studyjny w tle
                shapePaint.shader = RadialGradient(
                    w * 0.80f, h * 0.20f, w * 0.58f,
                    Color.argb(95, Color.red(acc), Color.green(acc), Color.blue(acc)),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
                c.drawRoundRect(fullRect, radius, radius, shapePaint)
                shapePaint.shader = null

                // Gorna plakietka PODCAST
                shapePaint.style = Paint.Style.FILL
                shapePaint.color = acc
                c.drawRoundRect(RectF(w * 0.12f, h * 0.12f, w * 0.56f, h * 0.24f), h * 0.06f, h * 0.06f, shapePaint)
                subPaint.color = Color.parseColor("#0B0F17")
                subPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                subPaint.textSize = h * 0.068f
                c.drawText("PODCAST", w * 0.34f, h * 0.205f, subPaint)

                // Duza, czytelna typografia tytulu kanalu wyrownana do lewej (styl Spotify / Apple Podcasts)
                textPaint.textAlign = Paint.Align.LEFT
                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = if (top.length <= 5) h * 0.21f else h * 0.155f
                c.drawText(top.take(10), w * 0.12f, h * 0.54f, textPaint)

                textPaint.color = acc
                textPaint.textSize = if (bot.length <= 6) h * 0.175f else h * 0.135f
                c.drawText(bot.take(11), w * 0.12f, h * 0.74f, textPaint)

                // Dolny pasek akcentu
                shapePaint.color = Color.argb(190, Color.red(acc), Color.green(acc), Color.blue(acc))
                c.drawRoundRect(RectF(w * 0.12f, h * 0.84f, w * 0.88f, h * 0.875f), h * 0.02f, h * 0.02f, shapePaint)
            }

            // 13. Domyslna karta stacji online (np. z wyszukiwarki Radio-Browser)
            else -> {
                val acc = runCatching { Color.parseColor(accentHex) }.getOrDefault(Color.parseColor("#00DCEB"))
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#1E293B"), Color.parseColor("#0F172A"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                shapePaint.style = Paint.Style.STROKE
                shapePaint.strokeWidth = h * 0.03f
                shapePaint.color = acc
                c.drawRoundRect(RectF(w * 0.06f, h * 0.06f, w * 0.94f, h * 0.94f), radius * 0.8f, radius * 0.8f, shapePaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = if (top.length <= 4) h * 0.28f else h * 0.19f
                c.drawText(top.take(8), w * 0.5f, h * 0.54f, textPaint)

                subPaint.color = acc
                subPaint.typeface = Typeface.DEFAULT_BOLD
                subPaint.textSize = h * 0.105f
                c.drawText(bot.ifBlank { "RADIO LIVE" }.take(12), w * 0.5f, h * 0.76f, subPaint)
            }
        }

        val bos = ByteArrayOutputStream()
        @Suppress("DEPRECATION")
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        bmp.compress(format, 86, bos)
        bmp.recycle()
        val bytes = bos.toByteArray()
        cache.put(key, bytes)
        return bytes
    }
}

// Opakowanie ExoPlayera dla Android Auto i sluchawek Bluetooth (Galaxy Buds+):
// - 1x klik na sluchawkach Bluetooth uruchamia nasluch glosowy Joi (z automatycznym powrotem na A2DP)
// - 2x klik / Next na kierownicy -> nastepna stacja lub +30s w podcascie
// - 3x klik / Prev na kierownicy -> poprzednia stacja lub -15s w podcascie
@OptIn(UnstableApi::class)
class MajsterAutoForwardingPlayer(
    exoPlayer: ExoPlayer,
    private val appContext: Context,
    private val sessionProvider: () -> MediaLibraryService.MediaLibrarySession?
) : ForwardingPlayer(exoPlayer) {

    @Volatile var lastHeadsetTriggerElapsedMs: Long = 0L

    private fun isLikelyBluetoothHeadsetTapCaller(): Boolean {
        if (!JoiAssistant.shouldInterceptBtSingleTapForVoice(appContext)) return false
        val callerPkg = sessionProvider()?.controllerForCurrentRequest?.packageName?.lowercase(Locale.ROOT).orEmpty()
        if (callerPkg.contains("systemui") || callerPkg.contains("gearhead") || callerPkg.contains("car")) {
            return false
        }
        return callerPkg.isBlank() || callerPkg.contains("bluetooth") || callerPkg.contains("android.media")
    }

    private fun interceptSingleTapIfFromHeadset(): Boolean {
        if (!isLikelyBluetoothHeadsetTapCaller()) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastHeadsetTriggerElapsedMs < 450L) return true
        lastHeadsetTriggerElapsedMs = now
        RadioCommander.notifyBtVoiceSessionStarting()
        JoiAssistant.triggerHeadsetTouchListen(appContext)
        return true
    }

    override fun play() {
        if (interceptSingleTapIfFromHeadset()) return
        super.play()
    }

    override fun pause() {
        if (interceptSingleTapIfFromHeadset()) return
        super.pause()
    }

    override fun getAvailableCommands(): Player.Commands {
        return super.getAvailableCommands()
            .buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()
    }

    override fun isCommandAvailable(command: Int): Boolean {
        return when (command) {
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
            else -> super.isCommandAvailable(command)
        }
    }

    override fun hasNextMediaItem(): Boolean = true

    override fun hasPreviousMediaItem(): Boolean = true

    override fun seekToNext() {
        handleNextAction()
    }

    override fun seekToNextMediaItem() {
        handleNextAction()
    }

    override fun seekToPrevious() {
        handlePrevAction()
    }

    override fun seekToPreviousMediaItem() {
        handlePrevAction()
    }

    private fun handleNextAction() {
        if (RadioCommander.isCurrentPodcastPlaying()) {
            RadioCommander.seekRelativeMs(30_000L)
        } else {
            RadioCommander.nextRadioPreset(speakConfirm = false)
        }
    }

    private fun handlePrevAction() {
        if (RadioCommander.isCurrentPodcastPlaying()) {
            RadioCommander.seekRelativeMs(-15_000L)
        } else {
            RadioCommander.prevRadioPreset(speakConfirm = false)
        }
    }
}

object RadioCommander {
    private const val CORE_PREFS = "k2049_core_prefs"
    private const val KEY_TTS_MUTED = "tts_muted"
    private const val KEY_USER_GAIN = "user_gain"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    var appContext: Context? = null
    var player: ExoPlayer? = null
    private var sessionControllerFuture: ListenableFuture<MediaController>? = null

    var channelTitle: String = "Terminal K-2049"
    var statusDetail: String = "Wydaj polecenie głosowe np. „Włącz Radio 357”."
    var frequencyTag: String = "98.4 MHZ"
    var activeId: String = ""
    var isPlaying: Boolean = false
    var guardEnabled: Boolean = false
    var guardStatusText: String = "WYŁ. • DYFUZJA 3D"
    @Volatile var ttsMuted: Boolean = false
    @Volatile var userGain: Float = 0.78f

    var currentPodcastPreset: PodcastPreset? = null
    var currentEpisodeItem: EpisodeItem? = null
    private var currentStreamQueue: List<String> = emptyList()
    private var currentStreamIndex: Int = 0
    private var currentArtBytes: ByteArray? = null
    private var isDucked: Boolean = false

    @Volatile private var btVoiceSessionInProgress: Boolean = false
    @Volatile private var resumePlaybackAfterBtVoice: Boolean = false
    @Volatile private var explicitPauseDuringBtVoice: Boolean = false
    private var btRestoreJob: Job? = null
    private var audioDeviceCallbackRegistered: Boolean = false

    @Volatile private var waitingForNetworkRecovery: Boolean = false
    @Volatile private var lastActiveRadioPreset: RadioPreset? = null
    @Volatile private var lastCustomRadioQuery: String? = null
    private var networkCallbackRegistered: Boolean = false

    private val episodesMemoryCache = ConcurrentHashMap<String, List<EpisodeItem>>()

    var onStateChanged: (() -> Unit)? = null
    var onProgressTick: ((Long, Long) -> Unit)? = null
    var onAutoCatalogChanged: (() -> Unit)? = null

    private val progressSaveRunnable = object : Runnable {
        override fun run() {
            val ctx = appContext
            val p = player
            val pod = currentPodcastPreset
            val ep = currentEpisodeItem
            if (ctx != null && p != null && pod != null && ep != null) {
                val pos = p.currentPosition
                val dur = p.duration.coerceAtLeast(0L)
                if (p.isPlaying && pos > 4000L) {
                    PodcastHistoryStore.save(
                        ctx,
                        SavedProgress(
                            audioUrl = ep.audioUrl,
                            podcastName = pod.name,
                            episodeTitle = ep.title,
                            positionMs = pos,
                            durationMs = dur,
                            accentHex = pod.accentHex,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
                onProgressTick?.invoke(pos, dur)
            }
            mainHandler.postDelayed(this, 2000L)
        }
    }

    fun init(context: Context) {
        if (appContext == null) {
            val app = context.applicationContext
            appContext = app
            val prefs = app.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)
            ttsMuted = prefs.getBoolean(KEY_TTS_MUTED, false)
            userGain = prefs.getFloat(KEY_USER_GAIN, 0.78f).coerceIn(0.05f, 1.0f)
            registerAudioOutputRouteWatcher(app)
            registerForestNetworkRecoveryWatcher(app)
            JoiAssistant.init(app)
            mainHandler.postDelayed(progressSaveRunnable, 2000L)
        }
    }

    fun isCarUiMode(ctx: Context): Boolean {
        return try {
            val mode = ctx.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
            mode == Configuration.UI_MODE_TYPE_CAR
        } catch (_: Throwable) {
            false
        }
    }

    fun findConnectedBluetoothAudioOutput(ctx: Context? = appContext): AudioDeviceInfo? {
        val c = ctx ?: return null
        if (isCarUiMode(c)) return null
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.firstOrNull { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun isExternalHeadsetOutputConnected(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Throwable) {
            false
        }
    }

    @OptIn(UnstableApi::class)
    private fun syncPreferredBluetoothDeviceOnPlayer() {
        val ctx = appContext ?: return
        val exo = player ?: return
        val btOut = if (isCarUiMode(ctx)) null else findConnectedBluetoothAudioOutput(ctx)
        runCatching { exo.setPreferredAudioDevice(btOut) }
    }

    private fun registerAudioOutputRouteWatcher(ctx: Context) {
        if (audioDeviceCallbackRegistered) return
        audioDeviceCallbackRegistered = true
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    mainHandler.post { syncPreferredBluetoothDeviceOnPlayer() }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    mainHandler.post { syncPreferredBluetoothDeviceOnPlayer() }
                }
            }, mainHandler)
        }
    }

    private fun registerForestNetworkRecoveryWatcher(ctx: Context) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!waitingForNetworkRecovery) return
                    mainHandler.postDelayed({
                        if (waitingForNetworkRecovery && hasActiveInternet(ctx)) {
                            resumeAfterForestSignalReturn()
                        }
                    }, 900L)
                }
            })
        }
    }

    private fun hasActiveInternet(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }

    private fun resumeAfterForestSignalReturn() {
        waitingForNetworkRecovery = false
        val pod = currentPodcastPreset
        val ep = currentEpisodeItem
        if (pod != null && ep != null) {
            statusDetail = "Odzyskano zasięg — wznawiam odcinek..."
            notifyUiState()
            playPodcastEpisode(pod, ep, autoResume = true, speakConfirm = false)
            return
        }
        val radio = lastActiveRadioPreset ?: Catalog.radios.firstOrNull { "R:${it.name}" == activeId }
        if (radio != null) {
            statusDetail = "Odzyskano zasięg — wznawiam ${radio.name}..."
            notifyUiState()
            playRadioPreset(radio, speakConfirm = false)
            return
        }
        val customQ = lastCustomRadioQuery
        if (!customQ.isNullOrBlank()) {
            playOnlineRadioByName(customQ, speakConfirm = false)
        }
    }

    fun notifyBtVoiceSessionStarting() {
        val ctx = appContext ?: return
        if (findConnectedBluetoothAudioOutput(ctx) == null) return
        btRestoreJob?.cancel()
        mainHandler.post {
            val exo = player
            if (!btVoiceSessionInProgress) {
                btVoiceSessionInProgress = true
                explicitPauseDuringBtVoice = false
                resumePlaybackAfterBtVoice = (exo?.isPlaying == true) || (exo?.playWhenReady == true && exo.currentMediaItem != null)
            }
            if (exo?.isPlaying == true) {
                saveSnapshotNow()
                exo.pause()
            }
        }
    }

    private fun forceNormalBluetoothAudioMode(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am.clearCommunicationDevice() }
            }
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoOn) {
                runCatching {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                }
            }
            if (am.mode != AudioManager.MODE_NORMAL) {
                am.mode = AudioManager.MODE_NORMAL
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun scheduleBluetoothA2dpRestoreIfNeeded() {
        if (!btVoiceSessionInProgress) return
        val ctx = appContext ?: return
        btRestoreJob?.cancel()
        btRestoreJob = scope.launch {
            delay(180L)
            if (JoiAssistant.isBusyListeningOrSpeaking) return@launch

            forceNormalBluetoothAudioMode(ctx)

            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            var waitedMs = 0L
            while (waitedMs < 1400L) {
                if (JoiAssistant.isBusyListeningOrSpeaking) return@launch
                @Suppress("DEPRECATION")
                val scoOff = am?.isBluetoothScoOn != true && am?.mode == AudioManager.MODE_NORMAL
                val a2dpOut = findConnectedBluetoothAudioOutput(ctx)
                if (scoOff && a2dpOut != null) break
                forceNormalBluetoothAudioMode(ctx)
                delay(120L)
                waitedMs += 120L
            }

            delay(380L)
            if (JoiAssistant.isBusyListeningOrSpeaking) return@launch

            val exo = player
            val btOut = findConnectedBluetoothAudioOutput(ctx)
            val shouldResume = resumePlaybackAfterBtVoice && !explicitPauseDuringBtVoice
            btVoiceSessionInProgress = false
            resumePlaybackAfterBtVoice = false

            if (exo != null) {
                runCatching { exo.setPreferredAudioDevice(btOut) }
                val wasAlreadyPlayingOnWrongSink = exo.isPlaying
                if (wasAlreadyPlayingOnWrongSink) {
                    exo.pause()
                    delay(140L)
                    runCatching { exo.setPreferredAudioDevice(btOut) }
                }
                exo.volume = userGain
                if ((shouldResume || wasAlreadyPlayingOnWrongSink) && !explicitPauseDuringBtVoice && exo.currentMediaItem != null) {
                    exo.play()
                }
                notifyUiState()
            }
        }
    }

    fun isCurrentItemFavorite(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        val pod = currentPodcastPreset
        if (pod != null) {
            return FavoritesAndRecentsStore.isPodcastFavorite(c, pod.name)
        }
        val radioName = lastActiveRadioPreset?.name ?: channelTitle
        return FavoritesAndRecentsStore.isRadioFavorite(c, radioName)
    }

    fun toggleCurrentItemFavorite(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        val pod = currentPodcastPreset
        val nowFav = if (pod != null) {
            FavoritesAndRecentsStore.toggleFavoritePodcast(c, pod.name)
        } else {
            val rName = lastActiveRadioPreset?.name ?: channelTitle.takeIf { it.isNotBlank() && it != "Terminal K-2049" } ?: Catalog.radios.first().name
            FavoritesAndRecentsStore.toggleFavoriteRadio(c, rName)
        }
        onAutoCatalogChanged?.invoke()
        notifyUiState()
        return nowFav
    }

    fun setVoiceMuted(muted: Boolean) {
        ttsMuted = muted
        appContext?.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(KEY_TTS_MUTED, muted)
            ?.apply()
        if (muted) {
            JoiAssistant.stopSpeakingNow()
        }
        notifyUiState()
    }

    fun notifyUiState() {
        mainHandler.post {
            onStateChanged?.invoke()
            if (btVoiceSessionInProgress && !JoiAssistant.isBusyListeningOrSpeaking) {
                scheduleBluetoothA2dpRestoreIfNeeded()
            }
        }
    }

    @OptIn(UnstableApi::class)
    fun ensurePlayer(context: Context): ExoPlayer {
        init(context)
        player?.let { return it }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0 (Linux; Android 14) MajsterRadio/2.5")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12000)
            .setReadTimeoutMs(18000)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                20_000,
                180_000,
                2_000,
                4_500
            )
            .build()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val exo = ExoPlayer.Builder(context.applicationContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context.applicationContext).setDataSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.volume = userGain
        findConnectedBluetoothAudioOutput(context.applicationContext)?.let { btOut ->
            runCatching { exo.setPreferredAudioDevice(btOut) }
        }

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) {
                    waitingForNetworkRecovery = false
                } else {
                    saveSnapshotNow()
                    onAutoCatalogChanged?.invoke()
                }
                notifyUiState()
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                if (currentPodcastPreset == null) {
                    val liveTrack = mediaMetadata.title?.toString()?.trim().orEmpty()
                    if (liveTrack.length > 2 && !liveTrack.equals(channelTitle, ignoreCase = true)) {
                        statusDetail = "NA ŻYWO: $liveTrack"
                        notifyUiState()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                saveSnapshotNow()
                if (currentStreamIndex + 1 < currentStreamQueue.size) {
                    currentStreamIndex++
                    statusDetail = "Przełączanie na zapasowy nadajnik (#${currentStreamIndex + 1})..."
                    notifyUiState()
                    playUrlInternal(
                        url = currentStreamQueue.get(currentStreamIndex),
                        title = channelTitle,
                        sub = frequencyTag,
                        artBytes = currentArtBytes,
                        seekMs = 0L
                    )
                } else {
                    isPlaying = false
                    waitingForNetworkRecovery = true
                    statusDetail = "Brak zasięgu — wznowię automatycznie po powrocie sieci..."
                    notifyUiState()
                }
            }
        })

        player = exo
        return exo
    }

    private fun saveSnapshotNow() {
        val ctx = appContext ?: return
        val p = player ?: return
        val pod = currentPodcastPreset ?: return
        val ep = currentEpisodeItem ?: return
        val pos = p.currentPosition
        if (pos > 4000L) {
            PodcastHistoryStore.save(
                ctx,
                SavedProgress(
                    audioUrl = ep.audioUrl,
                    podcastName = pod.name,
                    episodeTitle = ep.title,
                    positionMs = pos,
                    durationMs = p.duration.coerceAtLeast(0L),
                    accentHex = pod.accentHex,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    private fun ensurePlaybackServiceRunning() {
        val ctx = appContext ?: return
        val existing = sessionControllerFuture
        if (existing != null && (!existing.isDone || runCatching { existing.get().isConnected }.getOrDefault(false))) {
            return
        }
        runCatching {
            val token = SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))
            val future = MediaController.Builder(ctx, token).buildAsync()
            sessionControllerFuture = future
            future.addListener({}, MoreExecutors.directExecutor())
        }.onFailure {
            runCatching { ctx.startService(Intent(ctx, PlaybackService::class.java)) }
        }
    }

    fun setGain(gain: Float) {
        userGain = gain.coerceIn(0.05f, 1.0f)
        appContext?.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putFloat(KEY_USER_GAIN, userGain)
            ?.apply()
        if (!isDucked) {
            mainHandler.post { player?.volume = userGain }
        }
        notifyUiState()
    }

    fun adjustVolumePercent(targetPct: Int) {
        val clamped = targetPct.coerceIn(5, 100)
        setGain(clamped / 100f)
        val ctx = appContext ?: return
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val newVol = ((clamped / 100f) * maxVol).roundToInt().coerceIn(1, maxVol)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0)
        }
    }

    fun setAudioDucked(ducked: Boolean) {
        isDucked = ducked
        if (ducked && JoiAssistant.isBusyListeningOrSpeaking) {
            notifyBtVoiceSessionStarting()
        }
        mainHandler.post {
            player?.volume = if (ducked) (userGain * 0.16f).coerceAtLeast(0.04f) else userGain
            if (!ducked && btVoiceSessionInProgress && !JoiAssistant.isBusyListeningOrSpeaking) {
                scheduleBluetoothA2dpRestoreIfNeeded()
            }
        }
    }

    fun isCurrentPodcastPlaying(): Boolean = currentPodcastPreset != null && player != null

    fun seekRelativeMs(deltaMs: Long) {
        val p = player ?: return
        if (currentPodcastPreset == null) return
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = (p.currentPosition + deltaMs).coerceIn(0L, dur)
        p.seekTo(target)
        saveSnapshotNow()
        onProgressTick?.invoke(target, p.duration.coerceAtLeast(0L))
    }

    fun seekToFraction(fraction: Float) {
        val p = player ?: return
        val dur = p.duration
        if (currentPodcastPreset == null || dur <= 0L) return
        val target = (dur * fraction.coerceIn(0f, 1f)).toLong()
        p.seekTo(target)
        saveSnapshotNow()
        onProgressTick?.invoke(target, dur)
    }

    fun speak(text: String) {
        if (JoiAssistant.canMakeSound(appContext) && text.isNotBlank()) {
            JoiAssistant.speak(text, withChime = false)
        }
    }

    fun updateStatus(title: String, detail: String) {
        channelTitle = title
        statusDetail = detail
        notifyUiState()
    }

    fun buildPlayableMediaItem(
        mediaId: String,
        streamUrl: String,
        title: String,
        subtitle: String,
        artBytes: ByteArray?
    ): MediaItem {
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(subtitle)
            .setDisplayTitle(title)
            .setSubtitle(subtitle)
            .setIsPlayable(true)
            .setIsBrowsable(false)
        if (artBytes != null) {
            metaBuilder.setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(Uri.parse(streamUrl))
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    @OptIn(UnstableApi::class)
    private fun playUrlInternal(url: String, title: String, sub: String, artBytes: ByteArray?, seekMs: Long) {
        val ctx = appContext ?: return
        waitingForNetworkRecovery = false
        ensurePlaybackServiceRunning()
        val exo = ensurePlayer(ctx)
        if (artBytes != null) currentArtBytes = artBytes

        syncPreferredBluetoothDeviceOnPlayer()

        val item = buildPlayableMediaItem(url, url, title, sub, currentArtBytes)
        exo.setMediaItem(item)
        exo.prepare()
        exo.volume = if (isDucked) (userGain * 0.16f).coerceAtLeast(0.04f) else userGain
        if (seekMs > 3000L) exo.seekTo(seekMs)

        if (btVoiceSessionInProgress && JoiAssistant.isBusyListeningOrSpeaking) {
            explicitPauseDuringBtVoice = false
            resumePlaybackAfterBtVoice = true
        } else {
            exo.play()
        }
    }

    fun togglePlayPause() {
        val ctx = appContext ?: return
        waitingForNetworkRecovery = false
        val exo = ensurePlayer(ctx)
        syncPreferredBluetoothDeviceOnPlayer()
        if (exo.isPlaying) {
            saveSnapshotNow()
            exo.pause()
            statusDetail = "Wstrzymano transmisję (pozycja zapisana)"
        } else {
            if (exo.currentMediaItem != null) {
                exo.play()
                statusDetail = "Wznowiono odbiór"
            } else {
                playRadioPreset(Catalog.radios.get(0))
            }
        }
        notifyUiState()
    }

    fun prepareRadioStateForAuto(preset: RadioPreset): MediaItem {
        saveSnapshotNow()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        lastActiveRadioPreset = preset
        lastCustomRadioQuery = null
        activeId = "R:${preset.name}"
        frequencyTag = "FM • ${preset.code.uppercase(Locale.ROOT)}"
        channelTitle = preset.name
        statusDetail = "${preset.subtitle} • NA ŻYWO"
        currentStreamQueue = preset.directUrls
        currentStreamIndex = 0

        appContext?.let { ctx ->
            FavoritesAndRecentsStore.recordRecentRadio(
                ctx,
                name = preset.name,
                subtitle = preset.subtitle,
                streamUrl = preset.directUrls.firstOrNull().orEmpty(),
                isCatalogPreset = true
            )
            onAutoCatalogChanged?.invoke()
        }

        scope.launch(Dispatchers.IO) {
            val dynamic = fetchRadioBrowserUrls(preset.searchQuery)
            if (dynamic.isNotEmpty()) {
                val merged = (preset.directUrls + dynamic).distinct()
                withContext(Dispatchers.Main) {
                    if (activeId == "R:${preset.name}") currentStreamQueue = merged
                }
            }
        }

        val art = CarArtGenerator.getRadioLogoBytes(preset)
        currentArtBytes = art
        notifyUiState()
        return buildPlayableMediaItem(
            mediaId = "radio:${preset.name}",
            streamUrl = preset.directUrls.first(),
            title = preset.name,
            subtitle = preset.subtitle,
            artBytes = art
        )
    }

    fun prepareOnlineRadioStateForAuto(name: String, subtitle: String, streamUrl: String): MediaItem {
        saveSnapshotNow()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        lastActiveRadioPreset = null
        lastCustomRadioQuery = name
        activeId = ""
        frequencyTag = "ONLINE • LIVE"
        channelTitle = name
        statusDetail = subtitle.ifBlank { "Polskie Radio Online" }
        currentStreamQueue = listOf(streamUrl)
        currentStreamIndex = 0

        appContext?.let { ctx ->
            FavoritesAndRecentsStore.recordRecentRadio(
                ctx,
                name = name,
                subtitle = subtitle.ifBlank { "Polskie Radio Online" },
                streamUrl = streamUrl,
                isCatalogPreset = false
            )
            onAutoCatalogChanged?.invoke()
        }

        val art = CarArtGenerator.getPngBytes("ONLINE_$name", name.take(6).uppercase(Locale.ROOT), "FM", "#1E293B", "#0F172A", "#00DCEB")
        currentArtBytes = art
        notifyUiState()
        return buildPlayableMediaItem(
            mediaId = "online_radio:${URLEncoder.encode(name, "UTF-8")}:::${URLEncoder.encode(streamUrl, "UTF-8")}",
            streamUrl = streamUrl,
            title = name,
            subtitle = subtitle.ifBlank { "Polskie Radio Online" },
            artBytes = art
        )
    }

    fun preparePodcastStateForAuto(preset: PodcastPreset, ep: EpisodeItem): Pair<MediaItem, Long> {
        saveSnapshotNow()
        waitingForNetworkRecovery = false
        val ctx = appContext
        currentPodcastPreset = preset
        currentEpisodeItem = ep
        activeId = "P:${preset.name}"
        frequencyTag = "PODCAST • RSS"
        channelTitle = preset.name
        statusDetail = "ODCINEK: ${ep.title}"
        currentStreamQueue = listOf(ep.audioUrl)
        currentStreamIndex = 0

        val saved = if (ctx != null) PodcastHistoryStore.getForUrl(ctx, ep.audioUrl) else null
        val resumeMs = if (saved != null && (saved.durationMs == 0L || saved.positionMs < saved.durationMs - 15000L)) {
            saved.positionMs
        } else 0L

        val art = CarArtGenerator.getPodcastLogoBytes(preset)
        currentArtBytes = art
        notifyUiState()
        val item = buildPlayableMediaItem(
            mediaId = "pod_url:${ep.audioUrl}",
            streamUrl = ep.audioUrl,
            title = ep.title,
            subtitle = preset.name,
            artBytes = art
        )
        return item to resumeMs
    }

    fun playRadioPreset(preset: RadioPreset, speakConfirm: Boolean = true) {
        saveSnapshotNow()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        lastActiveRadioPreset = preset
        lastCustomRadioQuery = null
        activeId = "R:${preset.name}"
        frequencyTag = "FM • ${preset.code.uppercase(Locale.ROOT)}"
        updateStatus(preset.name, "Łączenie z nadajnikiem ${preset.name}...")
        if (speakConfirm) speak("Włączam ${preset.name}")

        appContext?.let { ctx ->
            FavoritesAndRecentsStore.recordRecentRadio(
                ctx,
                name = preset.name,
                subtitle = preset.subtitle,
                streamUrl = preset.directUrls.firstOrNull().orEmpty(),
                isCatalogPreset = true
            )
            onAutoCatalogChanged?.invoke()
        }

        val art = CarArtGenerator.getRadioLogoBytes(preset)
        currentArtBytes = art

        if (preset.directUrls.isNotEmpty()) {
            currentStreamQueue = preset.directUrls
            currentStreamIndex = 0
            statusDetail = "${preset.subtitle} • TRANSMISJA LIVE"
            notifyUiState()
            playUrlInternal(preset.directUrls.first(), preset.name, preset.subtitle, art, 0L)
            scope.launch(Dispatchers.IO) {
                val dynamic = fetchRadioBrowserUrls(preset.searchQuery)
                if (dynamic.isNotEmpty()) {
                    val merged = (preset.directUrls + dynamic).distinct()
                    withContext(Dispatchers.Main) {
                        if (activeId == "R:${preset.name}") currentStreamQueue = merged
                    }
                }
            }
        } else {
            scope.launch {
                val dynamic = withContext(Dispatchers.IO) { fetchRadioBrowserUrls(preset.searchQuery) }
                if (dynamic.isNotEmpty()) {
                    currentStreamQueue = dynamic
                    currentStreamIndex = 0
                    statusDetail = "${preset.subtitle} • TRANSMISJA LIVE"
                    notifyUiState()
                    playUrlInternal(dynamic.first(), preset.name, preset.subtitle, art, 0L)
                }
            }
        }
    }

    fun playOnlineRadioByName(query: String, speakConfirm: Boolean = false) {
        val norm = normalizePl(query)
        val matchedPreset = Catalog.radios.firstOrNull { r ->
            normalizePl(r.name).contains(norm) || r.keywords.any { norm.contains(it) }
        }
        if (matchedPreset != null) {
            playRadioPreset(matchedPreset, speakConfirm = speakConfirm)
            return
        }

        saveSnapshotNow()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        lastActiveRadioPreset = null
        lastCustomRadioQuery = query
        activeId = ""
        frequencyTag = "ONLINE • SCAN"
        val displayTitle = query.trim().replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale("pl", "PL")) else it.toString() }
        updateStatus(displayTitle, "Wyszukiwanie stacji $displayTitle...")

        val art = CarArtGenerator.getPngBytes(
            "SCAN_$query", displayTitle.take(6).uppercase(Locale.ROOT), "FM", "#1E293B", "#0F172A", "#00DCEB"
        )
        currentArtBytes = art

        scope.launch {
            val hits = withContext(Dispatchers.IO) { searchRadioBrowserStations(query, limit = 5) }
            if (hits.isNotEmpty()) {
                val best = hits.first()
                currentStreamQueue = hits.map { it.streamUrl }
                currentStreamIndex = 0
                statusDetail = "${best.subtitle} • NA ŻYWO"
                appContext?.let { ctx ->
                    FavoritesAndRecentsStore.recordRecentRadio(
                        ctx,
                        name = best.name,
                        subtitle = best.subtitle,
                        streamUrl = best.streamUrl,
                        isCatalogPreset = false
                    )
                    onAutoCatalogChanged?.invoke()
                }
                notifyUiState()
                playUrlInternal(best.streamUrl, best.name, best.subtitle, art, 0L)
            } else {
                updateStatus("BRAK SYGNAŁU", "Nie znaleziono stacji: $query")
            }
        }
    }

    fun nextRadioPreset(speakConfirm: Boolean = false) {
        val curIdx = Catalog.radios.indexOfFirst { "R:${it.name}" == activeId }
        val next = Catalog.radios.get((curIdx + 1) % Catalog.radios.size)
        playRadioPreset(next, speakConfirm = speakConfirm)
    }

    fun prevRadioPreset(speakConfirm: Boolean = false) {
        val curIdx = Catalog.radios.indexOfFirst { "R:${it.name}" == activeId }.let { if (it < 0) 0 else it }
        val prev = Catalog.radios.get((curIdx - 1 + Catalog.radios.size) % Catalog.radios.size)
        playRadioPreset(prev, speakConfirm = speakConfirm)
    }

    suspend fun fetchPodcastEpisodesList(preset: PodcastPreset, maxCount: Int = 28): List<EpisodeItem> {
        val cached = episodesMemoryCache.get(preset.name)
        if (cached != null && cached.isNotEmpty() && (maxCount <= 28 || cached.size >= maxCount)) {
            return cached.take(maxCount)
        }
        val list = withContext(Dispatchers.IO) {
            val feeds = mutableListOf<String>()
            feeds.addAll(preset.rssUrls)
            findFeedViaItunes(preset.itunesQuery)?.let { if (!feeds.contains(it)) feeds.add(0, it) }
            for (feed in feeds) {
                val parsed = parseAllEpisodesFromRss(feed, maxCount = maxCount.coerceAtLeast(28))
                if (parsed.isNotEmpty()) return@withContext parsed
            }
            emptyList()
        }
        if (list.isNotEmpty()) episodesMemoryCache.put(preset.name, list)
        return list.take(maxCount)
    }

    fun playPodcastEpisode(preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = true) {
        saveSnapshotNow()
        waitingForNetworkRecovery = false
        val ctx = appContext ?: return
        currentPodcastPreset = preset
        currentEpisodeItem = ep
        activeId = "P:${preset.name}"
        frequencyTag = "PODCAST • RSS"

        val saved = if (autoResume) PodcastHistoryStore.getForUrl(ctx, ep.audioUrl) else null
        val resumeMs = if (saved != null && (saved.durationMs == 0L || saved.positionMs < saved.durationMs - 15000L)) {
            saved.positionMs
        } else 0L

        currentStreamQueue = listOf(ep.audioUrl)
        currentStreamIndex = 0

        val art = CarArtGenerator.getPodcastLogoBytes(preset)
        currentArtBytes = art

        val resumeTag = if (resumeMs > 10000L) " (od ${resumeMs / 60000L} min)" else ""
        updateStatus(preset.name, "ODCINEK$resumeTag: ${ep.title}")
        if (speakConfirm) speak("Odtwarzam ${preset.name}")
        playUrlInternal(ep.audioUrl, ep.title, preset.name, art, resumeMs)
    }

    fun resumeSavedPodcast(saved: SavedProgress) {
        val preset = Catalog.podcasts.firstOrNull { it.name == saved.podcastName }
            ?: PodcastPreset(
                saved.podcastName,
                saved.podcastName.take(6).uppercase(Locale.ROOT),
                "PODCAST",
                "#1B1F2B", "#0B0E14", saved.accentHex,
                "KONTYNUACJA", emptyList(), saved.podcastName, emptyList()
            )
        val ep = EpisodeItem(title = saved.episodeTitle, audioUrl = saved.audioUrl)
        playPodcastEpisode(preset, ep, autoResume = true)
    }

    fun playPodcastLatest(preset: PodcastPreset, speakConfirm: Boolean = true) {
        activeId = "P:${preset.name}"
        frequencyTag = "PODCAST • RSS"
        updateStatus(preset.name, "Pobieranie katalogu odcinków ${preset.name}...")
        if (speakConfirm) speak("Szukam najnowszego odcinka ${preset.name}")

        scope.launch {
            val eps = fetchPodcastEpisodesList(preset)
            if (eps.isNotEmpty()) {
                playPodcastEpisode(preset, eps.first(), autoResume = true, speakConfirm = false)
            } else {
                updateStatus(preset.name, "Nie udało się pobrać kanału RSS (${preset.name}).")
            }
        }
    }

    fun nextPodcastPreset() {
        val curName = currentPodcastPreset?.name
        val idx = Catalog.podcasts.indexOfFirst { it.name == curName }
        val next = Catalog.podcasts.get((idx + 1) % Catalog.podcasts.size)
        playPodcastLatest(next, speakConfirm = false)
    }

    fun prevPodcastPreset() {
        val curName = currentPodcastPreset?.name
        val idx = Catalog.podcasts.indexOfFirst { it.name == curName }.let { if (it < 0) 0 else it }
        val prev = Catalog.podcasts.get((idx - 1 + Catalog.podcasts.size) % Catalog.podcasts.size)
        playPodcastLatest(prev, speakConfirm = false)
    }

    fun nextPodcastEpisodeOrChannel() {
        val pod = currentPodcastPreset ?: run {
            nextPodcastPreset()
            return
        }
        val curEp = currentEpisodeItem
        scope.launch {
            val eps = fetchPodcastEpisodesList(pod)
            val idx = if (curEp != null) eps.indexOfFirst { it.audioUrl == curEp.audioUrl } else -1
            if (idx in 0 until eps.lastIndex) {
                playPodcastEpisode(pod, eps.get(idx + 1), autoResume = true, speakConfirm = false)
            } else {
                nextPodcastPreset()
            }
        }
    }

    fun prevPodcastEpisodeOrRewind() {
        val pod = currentPodcastPreset ?: run {
            prevPodcastPreset()
            return
        }
        val p = player
        if (p != null && p.currentPosition > 20_000L) {
            p.seekTo(0L)
            saveSnapshotNow()
            onProgressTick?.invoke(0L, p.duration.coerceAtLeast(0L))
            return
        }
        val curEp = currentEpisodeItem
        scope.launch {
            val eps = fetchPodcastEpisodesList(pod)
            val idx = if (curEp != null) eps.indexOfFirst { it.audioUrl == curEp.audioUrl } else -1
            if (idx > 0) {
                playPodcastEpisode(pod, eps.get(idx - 1), autoResume = true, speakConfirm = false)
            } else {
                prevPodcastPreset()
            }
        }
    }

    fun applyJoiDecision(d: JoiAssistant.JoiDecision) {
        val normTarget = normalizePl(d.target)
        mainHandler.post {
            when (d.action) {
                "play_station" -> {
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    if (d.target.isBlank()) playRadioPreset(Catalog.radios.first(), speakConfirm = false)
                    else playOnlineRadioByName(d.target, speakConfirm = false)
                }
                "next_station" -> {
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    nextRadioPreset(speakConfirm = false)
                }
                "prev_station" -> {
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    prevRadioPreset(speakConfirm = false)
                }
                "play_podcast" -> {
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    val pod = Catalog.podcasts.firstOrNull { p ->
                        normalizePl(p.name).contains(normTarget) ||
                            p.keywords.any { normTarget.contains(it) }
                    } ?: PodcastPreset(
                        d.target.ifBlank { "Astrofaza" },
                        d.target.take(6).uppercase(Locale.ROOT),
                        "PODCAST",
                        "#1B1F2B", "#0B0E14", "#FF8A00",
                        "WYSZUKIWANIE GŁOSOWE", emptyList(), d.target.ifBlank { "Astrofaza" }, emptyList()
                    )
                    playPodcastLatest(pod, speakConfirm = false)
                }
                "next_podcast" -> {
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    nextPodcastPreset()
                }
                "prev_podcast" -> {
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    prevPodcastPreset()
                }
                "next_episode" -> {
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    nextPodcastEpisodeOrChannel()
                }
                "prev_episode" -> {
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    prevPodcastEpisodeOrRewind()
                }
                "next" -> {
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    if (isCurrentPodcastPlaying()) nextPodcastEpisodeOrChannel()
                    else nextRadioPreset(speakConfirm = false)
                }
                "prev" -> {
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    if (isCurrentPodcastPlaying()) prevPodcastEpisodeOrRewind()
                    else prevRadioPreset(speakConfirm = false)
                }
                "pause" -> {
                    waitingForNetworkRecovery = false
                    explicitPauseDuringBtVoice = true
                    resumePlaybackAfterBtVoice = false
                    saveSnapshotNow()
                    player?.pause()
                    statusDetail = "Wstrzymano transmisję (pozycja zapisana)"
                    notifyUiState()
                }
                "resume" -> {
                    waitingForNetworkRecovery = false
                    explicitPauseDuringBtVoice = false
                    resumePlaybackAfterBtVoice = true
                    val ctx = appContext ?: return@post
                    val exo = ensurePlayer(ctx)
                    syncPreferredBluetoothDeviceOnPlayer()
                    if (!btVoiceSessionInProgress) {
                        if (exo.currentMediaItem != null) exo.play() else playRadioPreset(Catalog.radios.first(), false)
                    } else if (exo.currentMediaItem == null) {
                        playRadioPreset(Catalog.radios.first(), false)
                    }
                    statusDetail = "Wznowiono odbiór"
                    notifyUiState()
                }
                "seek_start" -> {
                    if (isCurrentPodcastPlaying()) {
                        player?.seekTo(0L)
                        saveSnapshotNow()
                        onProgressTick?.invoke(0L, player?.duration?.coerceAtLeast(0L) ?: 0L)
                        statusDetail = "Przewinięto na początek odcinka"
                        notifyUiState()
                    }
                }
                "seek_forward" -> {
                    val sec = d.target.toLongOrNull()?.takeIf { it > 0L } ?: 30L
                    seekRelativeMs(sec * 1000L)
                }
                "seek_backward" -> {
                    val sec = d.target.toLongOrNull()?.takeIf { it > 0L } ?: 15L
                    seekRelativeMs(-sec * 1000L)
                }
                "volume_up" -> {
                    val step = d.volume.takeIf { it in 5..50 } ?: 15
                    adjustVolumePercent((userGain * 100f).roundToInt() + step)
                }
                "volume_down" -> {
                    val step = d.volume.takeIf { it in 5..50 } ?: 15
                    adjustVolumePercent((userGain * 100f).roundToInt() - step)
                }
                "volume_set" -> if (d.volume in 5..100) adjustVolumePercent(d.volume)
                "mute" -> setVoiceMuted(true)
                "unmute" -> setVoiceMuted(false)
            }
        }
    }

    fun processVoiceCommand(rawText: String) {
        val ctx = appContext ?: return
        JoiAssistant.handleTypedCommand(ctx, rawText, allowVoiceReply = true)
    }

    fun fetchRadioBrowserUrls(query: String): List<String> =
        searchRadioBrowserStations(query, limit = 5).map { it.streamUrl }

    fun searchRadioBrowserStations(query: String, limit: Int = 8): List<OnlineRadioHit> {
        val mirrors = listOf("de1.api.radio-browser.info", "fi1.api.radio-browser.info", "at1.api.radio-browser.info")
        val enc = URLEncoder.encode(query, "UTF-8")
        val found = mutableListOf<OnlineRadioHit>()
        for (host in mirrors) {
            try {
                val url = "https://$host/json/stations/search?name=$enc&countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=$limit"
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.5").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(resp.body?.string().orEmpty())
                        for (i in 0 until arr.length()) {
                            val obj = arr.getJSONObject(i)
                            val u = obj.optString("url_resolved").trim()
                            val stationName = obj.optString("name").trim()
                            val state = obj.optString("state").trim()
                            val homepage = obj.optString("homepage").trim()
                                .removePrefix("https://")
                                .removePrefix("http://")
                                .removePrefix("www.")
                                .substringBefore("/")
                            if (u.startsWith("http") && stationName.isNotBlank()) {
                                val sub = buildString {
                                    if (homepage.isNotBlank()) append(homepage)
                                    if (state.isNotBlank()) {
                                        if (isNotEmpty()) append(", ")
                                        append(state)
                                    }
                                    if (isNotEmpty()) append(", PL") else append("Polska, PL")
                                }
                                found.add(OnlineRadioHit(stationName, u, sub))
                            }
                        }
                        if (found.isNotEmpty()) return found
                    }
                }
            } catch (_: Exception) {}
        }
        return found
    }

    private fun findFeedViaItunes(query: String): String? {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&media=podcast&country=PL&limit=5"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.5").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val results = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
                for (i in 0 until results.length()) {
                    val feed = results.getJSONObject(i).optString("feedUrl").trim()
                    if (feed.startsWith("http")) return feed
                }
                null
            }
        } catch (_: Exception) { null }
    }

    private fun parseAllEpisodesFromRss(rssUrl: String, maxCount: Int = 25): List<EpisodeItem> {
        val list = mutableListOf<EpisodeItem>()
        try {
            val req = Request.Builder()
                .url(rssUrl)
                .header("User-Agent", "Mozilla/5.0 MajsterRadio/2.5")
                .build()
            val xml = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string().orEmpty()
            }
            if (xml.isBlank()) return emptyList()

            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(xml))

            var inItem = false
            var epTitle = ""
            var epAudio = ""
            var epDate = ""
            var epDur = ""
            var event = parser.eventType

            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.lowercase(Locale.ROOT)
                        if (tag == "item" || tag == "entry") {
                            inItem = true
                            epTitle = ""; epAudio = ""; epDate = ""; epDur = ""
                        } else if (inItem && tag == "title" && epTitle.isBlank()) {
                            epTitle = parser.nextText().trim()
                        } else if (inItem && tag == "pubdate" && epDate.isBlank()) {
                            epDate = parser.nextText().trim().take(25)
                        } else if (inItem && (tag == "itunes:duration" || tag == "duration") && epDur.isBlank()) {
                            epDur = parser.nextText().trim()
                        } else if (inItem && tag == "enclosure" && epAudio.isBlank()) {
                            val candidate = parser.getAttributeValue(null, "url")?.trim().orEmpty()
                            if (candidate.startsWith("http")) epAudio = candidate
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val tag = parser.name.lowercase(Locale.ROOT)
                        if (inItem && (tag == "item" || tag == "entry")) {
                            if (epAudio.isNotBlank()) {
                                list.add(
                                    EpisodeItem(
                                        title = epTitle.ifBlank { "Odcinek #${list.size + 1}" },
                                        audioUrl = epAudio,
                                        pubDate = epDate,
                                        durationLabel = formatDurationLabel(epDur)
                                    )
                                )
                                if (list.size >= maxCount) return list
                            }
                            inItem = false
                        }
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {}
        return list
    }

    private fun formatDurationLabel(raw: String): String {
        if (raw.isBlank()) return ""
        val asSec = raw.toLongOrNull()
        return if (asSec != null && asSec > 0) "${(asSec / 60L).coerceAtLeast(1L)} min" else raw
    }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var mediaLibrarySession: MediaLibraryService.MediaLibrarySession? = null
    private lateinit var forwardingPlayer: MajsterAutoForwardingPlayer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val searchResultsCache = ConcurrentHashMap<String, List<MediaItem>>()

    companion object {
        private const val ROOT_ID = "root_majster_auto"

        // 4 glowne zakladki w Android Auto: Ulubione / Ostatnio / Radio / Podcasty
        // (w pierwszych trzech na menu glownym znajduja sie WYŁACZNIE RADIA!)
        private const val TAB_FAV_RADIOS = "tab_fav_radios"
        private const val TAB_RECENT_RADIOS = "tab_recent_radios"
        private const val TAB_ALL_RADIOS = "tab_all_radios"
        private const val TAB_PODCASTS_ROOT = "tab_podcasts_root"

        // Podmenu otwierane po kliknieciu w Podcasty: Ulubione / Ostatnio / Katalog
        private const val POD_SUB_FAVORITES = "pod_sub_favorites"
        private const val POD_SUB_RECENT = "pod_sub_recent"
        private const val POD_SUB_CATALOG = "pod_sub_catalog"

        private const val ACTION_TOGGLE_FAVORITE = "pl.majsterradio.ACTION_TOGGLE_FAVORITE"

        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val EXTRA_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val EXTRA_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val EXTRA_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val EXTRA_GROUP_TITLE_HINT = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        private const val STYLE_LIST = 1
        private const val STYLE_GRID = 2
    }

    override fun onCreate() {
        super.onCreate()
        val rawPlayer = RadioCommander.ensurePlayer(this)
        forwardingPlayer = MajsterAutoForwardingPlayer(rawPlayer, applicationContext) { mediaLibrarySession }

        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val toggleFavCommand = SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY)

        val callback = object : MediaLibraryService.MediaLibrarySession.Callback {

            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                val base = super.onConnect(session, controller)
                val sessionCommands = base.availableSessionCommands
                    .buildUpon()
                    .add(toggleFavCommand)
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(base.availablePlayerCommands)
                    .setCustomLayout(buildFavoriteCommandLayout())
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                if (customCommand.customAction == ACTION_TOGGLE_FAVORITE) {
                    RadioCommander.toggleCurrentItemFavorite(this@PlaybackService)
                    updateFavoriteLayoutAndNotifyBrowsers()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                return super.onCustomCommand(session, controller, customCommand, args)
            }

            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                intent: Intent
            ): Boolean {
                val pkg = controllerInfo.packageName.lowercase(Locale.ROOT)
                val isCarOrSystemUi = pkg.contains("gearhead") || pkg.contains("car") || pkg.contains("systemui")
                if (!isCarOrSystemUi && JoiAssistant.shouldInterceptBtSingleTapForVoice(this@PlaybackService)) {
                    val keyEvent: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (keyEvent != null) {
                        val isSingleTapKey = keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                            keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                            keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                            keyEvent.keyCode == KeyEvent.KEYCODE_HEADSETHOOK
                        if (isSingleTapKey) {
                            if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                                val now = SystemClock.elapsedRealtime()
                                if (now - forwardingPlayer.lastHeadsetTriggerElapsedMs >= 450L) {
                                    forwardingPlayer.lastHeadsetTriggerElapsedMs = now
                                    RadioCommander.notifyBtVoiceSessionStarting()
                                    JoiAssistant.triggerHeadsetTouchListen(this@PlaybackService)
                                }
                            }
                            return true
                        }
                    }
                }
                return super.onMediaButtonEvent(session, controllerInfo, intent)
            }

            override fun onGetLibraryRoot(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<MediaItem>> {
                // Wlaczamy natywna lupke wyszukiwania (SEARCH_SUPPORTED) na kazdym ekranie Android Auto!
                val rootExtras = Bundle().apply {
                    putBoolean(EXTRA_SEARCH_SUPPORTED, true)
                    putBoolean(EXTRA_STYLE_SUPPORTED, true)
                    putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST)
                    putInt(EXTRA_PLAYABLE_HINT, STYLE_GRID)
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

            override fun onGetItem(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String
            ): ListenableFuture<LibraryResult<MediaItem>> {
                val item = MediaItem.Builder()
                    .setMediaId(mediaId)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(mediaId.substringAfter(':'))
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .build()
                    )
                    .build()
                return Futures.immediateFuture(LibraryResult.ofItem(item, null))
            }

            override fun onGetChildren(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                // Lista odcinkow wybranego kanalu podcastowego
                if (parentId.startsWith("pod_chan:")) {
                    val podName = parentId.removePrefix("pod_chan:")
                    val preset = Catalog.podcasts.firstOrNull { it.name == podName } ?: Catalog.podcasts.first()
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                        val art = CarArtGenerator.getPodcastLogoBytes(preset)
                        val out = mutableListOf<MediaItem>()
                        out.add(
                            MediaItem.Builder()
                                .setMediaId("pod_latest:${preset.name}")
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle("▶ Najnowszy odcinek • ${preset.name}")
                                        .setSubtitle(preset.subtitle)
                                        .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                        .setIsBrowsable(false)
                                        .setIsPlayable(true)
                                        .build()
                                )
                                .build()
                        )
                        eps.take(20).forEachIndexed { idx, ep ->
                            val saved = PodcastHistoryStore.getForUrl(this@PlaybackService, ep.audioUrl)
                            val sub = buildString {
                                if (saved != null && saved.positionMs > 10000L) {
                                    append("↺ od ${saved.positionMs / 60000L} min • ")
                                }
                                append(ep.pubDate.take(16).ifBlank { "Odcinek #${idx + 1}" })
                                if (ep.durationLabel.isNotBlank()) append(" (${ep.durationLabel})")
                            }
                            out.add(
                                MediaItem.Builder()
                                    .setMediaId("pod_ep:${preset.name}:::$idx")
                                    .setMediaMetadata(
                                        MediaMetadata.Builder()
                                            .setTitle(ep.title)
                                            .setSubtitle(sub)
                                            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                            .setIsBrowsable(false)
                                            .setIsPlayable(true)
                                            .build()
                                    )
                                    .build()
                            )
                        }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(out), params))
                    }
                    return future
                }

                val items = mutableListOf<MediaItem>()
                when (parentId) {
                    // 4 GŁÓWNE ZAKŁADKI ANDROID AUTO: Ulubione / Ostatnio / Radio / Podcasty
                    ROOT_ID -> {
                        val favIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_STAR)
                        val recentIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RECENT)
                        val radioIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RADIO)
                        val podIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_PODCAST)

                        // Ulubione -> duże kafelki stacji (STYLE_GRID jak na Zdjeciu 2)
                        items.add(
                            browsableTabOrFolder(
                                id = TAB_FAV_RADIOS,
                                title = "Ulubione",
                                sub = "Ulubione stacje radiowe",
                                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                                browsableChildStyle = STYLE_GRID,
                                playableChildStyle = STYLE_GRID,
                                artBytes = favIcon
                            )
                        )
                        // Ostatnio -> lista ostatnio słuchanych stacji z logotypami (STYLE_LIST jak na Zdjeciu 3)
                        items.add(
                            browsableTabOrFolder(
                                id = TAB_RECENT_RADIOS,
                                title = "Ostatnio",
                                sub = "Ostatnio słuchane stacje",
                                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                                browsableChildStyle = STYLE_LIST,
                                playableChildStyle = STYLE_LIST,
                                artBytes = recentIcon
                            )
                        )
                        // Radio -> pełny katalog stacji z paskiem A-Z (STYLE_LIST jak na Zdjeciu 4)
                        items.add(
                            browsableTabOrFolder(
                                id = TAB_ALL_RADIOS,
                                title = "Radio",
                                sub = "Wszystkie stacje radiowe",
                                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                                browsableChildStyle = STYLE_LIST,
                                playableChildStyle = STYLE_LIST,
                                artBytes = radioIcon
                            )
                        )
                        // Podcasty -> otwiera menu Podcastów: Ulubione / Ostatnio / Katalog
                        items.add(
                            browsableTabOrFolder(
                                id = TAB_PODCASTS_ROOT,
                                title = "Podcasty",
                                sub = "Ulubione • Ostatnio • Katalog",
                                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                                browsableChildStyle = STYLE_LIST,
                                playableChildStyle = STYLE_LIST,
                                artBytes = podIcon
                            )
                        )
                    }

                    // ZAKŁADKA 1: ULUBIONE (wyłącznie RADIA, duże kafelki z oryginalnymi logotypami)
                    TAB_FAV_RADIOS -> {
                        val favNames = FavoritesAndRecentsStore.getFavoriteRadioNames(this@PlaybackService)
                        val favPresets = favNames.mapNotNull { favName ->
                            Catalog.radios.firstOrNull { it.name.equals(favName, ignoreCase = true) }
                        }
                        val recentOnlineMap = FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService)
                            .associateBy { it.name.lowercase(Locale.ROOT) }

                        favNames.forEach { favName ->
                            val preset = favPresets.firstOrNull { it.name.equals(favName, ignoreCase = true) }
                            if (preset != null) {
                                items.add(buildRadioPlayableItem(preset))
                            } else {
                                val online = recentOnlineMap.get(favName.lowercase(Locale.ROOT))
                                if (online != null && online.streamUrl.isNotBlank()) {
                                    items.add(buildOnlineRadioPlayableItem(online.name, online.subtitle, online.streamUrl))
                                }
                            }
                        }
                    }

                    // ZAKŁADKA 2: OSTATNIO (wyłącznie RADIA — chronologiczna historia stacji)
                    TAB_RECENT_RADIOS -> {
                        FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService).forEach { rec ->
                            val preset = Catalog.radios.firstOrNull { it.name.equals(rec.name, ignoreCase = true) }
                            if (preset != null) {
                                items.add(buildRadioPlayableItem(preset))
                            } else if (rec.streamUrl.isNotBlank()) {
                                items.add(buildOnlineRadioPlayableItem(rec.name, rec.subtitle, rec.streamUrl))
                            }
                        }
                    }

                    // ZAKŁADKA 3: RADIO (pełna lista stacji radiowych posortowana A–Z jak w aplikacji wzorcowej)
                    TAB_ALL_RADIOS -> {
                        Catalog.radios
                            .sortedBy { normalizePl(it.name.removePrefix("Radio ").trim()) }
                            .forEach { r ->
                                items.add(buildRadioPlayableItem(r))
                            }
                    }

                    // ZAKŁADKA 4: PODCASTY -> otwiera podmenu: Ulubione / Ostatnio / Katalog
                    TAB_PODCASTS_ROOT -> {
                        val favIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_STAR)
                        val recentIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RECENT)
                        val catalogIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_CATALOG)

                        val favCount = FavoritesAndRecentsStore.getFavoritePodcastsList(this@PlaybackService).size
                        val savedCount = PodcastHistoryStore.getAll(this@PlaybackService).size

                        items.add(
                            browsableTabOrFolder(
                                id = POD_SUB_FAVORITES,
                                title = "Ulubione",
                                sub = "Ulubione kanały podcastów ($favCount)",
                                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                                browsableChildStyle = STYLE_GRID,
                                playableChildStyle = STYLE_LIST,
                                artBytes = favIcon
                            )
                        )
                        items.add(
                            browsableTabOrFolder(
                                id = POD_SUB_RECENT,
                                title = "Ostatnio",
                                sub = if (savedCount > 0) "Wznów słuchane odcinki ($savedCount)" else "Ostatnio słuchane odcinki",
                                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                                browsableChildStyle = STYLE_LIST,
                                playableChildStyle = STYLE_LIST,
                                artBytes = recentIcon
                            )
                        )
                        items.add(
                            browsableTabOrFolder(
                                id = POD_SUB_CATALOG,
                                title = "Katalog",
                                sub = "Wszystkie kanały podcastowe (${Catalog.podcasts.size})",
                                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                                browsableChildStyle = STYLE_GRID,
                                playableChildStyle = STYLE_LIST,
                                artBytes = catalogIcon
                            )
                        )
                    }

                    // PODCASTY -> ULUBIONE (siatka ulubionych kanałów podcastowych)
                    POD_SUB_FAVORITES -> {
                        FavoritesAndRecentsStore.getFavoritePodcastsList(this@PlaybackService).forEach { p ->
                            items.add(buildPodcastChannelBrowsableItem(p))
                        }
                    }

                    // PODCASTY -> OSTATNIO (lista ostatnio słuchanych odcinków z dokładną minutą wznowienia)
                    POD_SUB_RECENT -> {
                        val savedList = PodcastHistoryStore.getAll(this@PlaybackService).take(20)
                        if (savedList.isNotEmpty()) {
                            savedList.forEachIndexed { idx, s ->
                                val min = (s.positionMs / 60000L).coerceAtLeast(1L)
                                val matchedPod = Catalog.podcasts.firstOrNull { it.name == s.podcastName }
                                val art = if (matchedPod != null) {
                                    CarArtGenerator.getPodcastLogoBytes(matchedPod)
                                } else {
                                    CarArtGenerator.getPngBytes(
                                        "HIST_${s.podcastName}",
                                        s.podcastName.take(8).uppercase(Locale.ROOT),
                                        "WZNÓW",
                                        "#1E293B",
                                        "#0F172A",
                                        s.accentHex
                                    )
                                }
                                items.add(
                                    MediaItem.Builder()
                                        .setMediaId("saved:$idx")
                                        .setMediaMetadata(
                                            MediaMetadata.Builder()
                                                .setTitle(s.episodeTitle)
                                                .setSubtitle("${s.podcastName} • ↺ od ${min} min")
                                                .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                                .setIsBrowsable(false)
                                                .setIsPlayable(true)
                                                .build()
                                        )
                                        .build()
                                )
                            }
                        } else {
                            // Jesli historia jest jeszcze pusta, pokazujemy szybki start z najpopularniejszymi kanalami
                            Catalog.podcasts.take(5).forEach { p ->
                                items.add(buildPodcastChannelBrowsableItem(p))
                            }
                        }
                    }

                    // PODCASTY -> KATALOG (wszystkie kanały podcastów w siatce)
                    POD_SUB_CATALOG -> {
                        Catalog.podcasts.forEach { p ->
                            items.add(buildPodcastChannelBrowsableItem(p))
                        }
                    }
                }
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val req = mediaItems.firstOrNull()
                if (req == null) {
                    val def = RadioCommander.prepareRadioStateForAuto(Catalog.radios.first())
                    return Futures.immediateFuture(
                        MediaSession.MediaItemsWithStartPosition(mutableListOf(def), 0, C.TIME_UNSET)
                    )
                }

                if (req.localConfiguration?.uri != null) {
                    return Futures.immediateFuture(
                        MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex.coerceAtLeast(0), startPositionMs)
                    )
                }

                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                serviceScope.launch {
                    val resolvedPair = resolveRequestedMediaItem(req)
                    mainHandler.post { updateFavoriteLayoutAndNotifyBrowsers() }
                    val safeStartPos = if (resolvedPair.second > 3000L) resolvedPair.second else C.TIME_UNSET
                    future.set(
                        MediaSession.MediaItemsWithStartPosition(
                            mutableListOf(resolvedPair.first),
                            0,
                            safeStartPos
                        )
                    )
                }
                return future
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
            ): ListenableFuture<MutableList<MediaItem>> {
                val req = mediaItems.firstOrNull()
                if (req == null) {
                    val def = RadioCommander.prepareRadioStateForAuto(Catalog.radios.first())
                    return Futures.immediateFuture(mutableListOf(def))
                }
                if (req.localConfiguration?.uri != null) {
                    return Futures.immediateFuture(mediaItems)
                }

                val future = SettableFuture.create<MutableList<MediaItem>>()
                serviceScope.launch {
                    val resolvedPair = resolveRequestedMediaItem(req)
                    mainHandler.post { updateFavoriteLayoutAndNotifyBrowsers() }
                    future.set(mutableListOf(resolvedPair.first))
                }
                return future
            }

            // Pelna obsluga lupki wyszukiwania (🔍) w Android Auto — zwraca zarowno stacje z katalogu, podcasty, jak i stacje online!
            override fun onSearch(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                val future = SettableFuture.create<LibraryResult<Void>>()
                serviceScope.launch {
                    val results = performAutoLibrarySearch(query)
                    searchResultsCache.put(query.trim().lowercase(Locale.ROOT), results)
                    session.notifySearchResultChanged(browser, query, results.size, params)
                    future.set(LibraryResult.ofVoid(params))
                }
                return future
            }

            override fun onGetSearchResult(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                val key = query.trim().lowercase(Locale.ROOT)
                val cached = searchResultsCache.get(key)
                if (cached != null) {
                    return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(cached, page, pageSize)), params))
                }
                val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                serviceScope.launch {
                    val results = performAutoLibrarySearch(query)
                    searchResultsCache.put(key, results)
                    future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(results, page, pageSize)), params))
                }
                return future
            }
        }

        mediaLibrarySession = MediaLibraryService.MediaLibrarySession.Builder(this, forwardingPlayer, callback)
            .setSessionActivity(openAppIntent)
            .build()

        RadioCommander.onAutoCatalogChanged = {
            mainHandler.post { updateFavoriteLayoutAndNotifyBrowsers() }
        }
    }

    private fun paginate(list: List<MediaItem>, page: Int, pageSize: Int): List<MediaItem> {
        if (pageSize <= 0) return list
        val from = (page.coerceAtLeast(0) * pageSize).coerceAtMost(list.size)
        val to = (from + pageSize).coerceAtMost(list.size)
        return list.subList(from, to)
    }

    private fun buildFavoriteCommandLayout(): List<CommandButton> {
        val isFav = RadioCommander.isCurrentItemFavorite(this)
        val starBtn = CommandButton.Builder()
            .setSessionCommand(SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY))
            .setDisplayName(if (isFav) "Usuń z Ulubionych" else "Dodaj do Ulubionych")
            .setIconResId(if (isFav) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off)
            .setEnabled(true)
            .build()
        return listOf(starBtn)
    }

    private fun updateFavoriteLayoutAndNotifyBrowsers() {
        val s = mediaLibrarySession ?: return
        runCatching {
            s.setCustomLayout(buildFavoriteCommandLayout())
            s.notifyChildrenChanged(TAB_FAV_RADIOS, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(TAB_RECENT_RADIOS, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(POD_SUB_FAVORITES, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(POD_SUB_RECENT, Int.MAX_VALUE, null)
        }
    }

    private suspend fun performAutoLibrarySearch(rawQuery: String): List<MediaItem> {
        val q = rawQuery.trim()
        val norm = normalizePl(q)
        if (norm.isBlank()) {
            return Catalog.radios.take(6).map { buildRadioPlayableItem(it, groupTitle = "Stacje radiowe") }
        }

        val out = mutableListOf<MediaItem>()

        // 1. Dopasowane stacje radiowe z wbudowanego katalogu
        Catalog.radios.filter { r ->
            normalizePl(r.name).contains(norm) ||
                normalizePl(r.subtitle).contains(norm) ||
                r.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { r ->
            out.add(buildRadioPlayableItem(r, groupTitle = "Stacje radiowe"))
        }

        // 2. Dopasowane kanały podcastów
        Catalog.podcasts.filter { p ->
            normalizePl(p.name).contains(norm) ||
                normalizePl(p.subtitle).contains(norm) ||
                p.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { p ->
            out.add(buildPodcastChannelBrowsableItem(p, groupTitle = "Podcasty"))
        }

        // 3. Dopasowane zapisane odcinki z historii
        PodcastHistoryStore.getAll(this).forEachIndexed { idx, s ->
            if (normalizePl(s.episodeTitle).contains(norm) || normalizePl(s.podcastName).contains(norm)) {
                val min = (s.positionMs / 60000L).coerceAtLeast(1L)
                val matchedPod = Catalog.podcasts.firstOrNull { it.name == s.podcastName }
                val art = if (matchedPod != null) {
                    CarArtGenerator.getPodcastLogoBytes(matchedPod)
                } else {
                    CarArtGenerator.getPngBytes("HIST_${s.podcastName}", s.podcastName.take(7), "PODCAST", "#1E293B", "#0F172A", s.accentHex)
                }
                val grpExtras = Bundle().apply { putString(EXTRA_GROUP_TITLE_HINT, "Odcinki w historii") }
                out.add(
                    MediaItem.Builder()
                        .setMediaId("saved:$idx")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(s.episodeTitle)
                                .setSubtitle("${s.podcastName} • ↺ od ${min} min")
                                .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                .setIsBrowsable(false)
                                .setIsPlayable(true)
                                .setExtras(grpExtras)
                                .build()
                        )
                        .build()
                )
            }
        }

        // 4. Stacje internetowe na zywo z katalogu Radio-Browser (np. RMF, Antyradio, Radio Party)
        val onlineHits = RadioCommander.searchRadioBrowserStations(q, limit = 8)
        onlineHits.forEach { hit ->
            val alreadyInList = out.any { normalizePl(it.mediaMetadata.title?.toString()).equals(normalizePl(hit.name), ignoreCase = true) }
            if (!alreadyInList) {
                out.add(buildOnlineRadioPlayableItem(hit.name, hit.subtitle, hit.streamUrl, groupTitle = "Stacje online"))
            }
        }

        return out.take(24)
    }

    private fun buildRadioPlayableItem(r: RadioPreset, groupTitle: String? = null): MediaItem {
        val art = CarArtGenerator.getRadioLogoBytes(r)
        val meta = MediaMetadata.Builder()
            .setTitle(r.name)
            .setSubtitle(r.subtitle)
            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setIsBrowsable(false)
            .setIsPlayable(true)
        if (!groupTitle.isNullOrBlank()) {
            meta.setExtras(Bundle().apply { putString(EXTRA_GROUP_TITLE_HINT, groupTitle) })
        }
        return MediaItem.Builder()
            .setMediaId("radio:${r.name}")
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun buildOnlineRadioPlayableItem(name: String, subtitle: String, streamUrl: String, groupTitle: String? = null): MediaItem {
        val art = CarArtGenerator.getPngBytes("ONLINE_$name", name.take(6).uppercase(Locale.ROOT), "FM", "#1E293B", "#0F172A", "#00DCEB")
        val encName = URLEncoder.encode(name, "UTF-8")
        val encSub = URLEncoder.encode(subtitle, "UTF-8")
        val encUrl = URLEncoder.encode(streamUrl, "UTF-8")
        val meta = MediaMetadata.Builder()
            .setTitle(name)
            .setSubtitle(subtitle.ifBlank { "Polskie Radio Online" })
            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setIsBrowsable(false)
            .setIsPlayable(true)
        if (!groupTitle.isNullOrBlank()) {
            meta.setExtras(Bundle().apply { putString(EXTRA_GROUP_TITLE_HINT, groupTitle) })
        }
        return MediaItem.Builder()
            .setMediaId("online_radio:$encName:::$encSub:::$encUrl")
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun buildPodcastChannelBrowsableItem(p: PodcastPreset, groupTitle: String? = null): MediaItem {
        val art = CarArtGenerator.getPodcastLogoBytes(p)
        val extras = Bundle().apply {
            putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
            if (!groupTitle.isNullOrBlank()) {
                putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
            }
        }
        return MediaItem.Builder()
            .setMediaId("pod_chan:${p.name}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(p.name)
                    .setSubtitle(p.subtitle)
                    .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    private fun browsableTabOrFolder(
        id: String,
        title: String,
        sub: String,
        mediaType: Int,
        browsableChildStyle: Int,
        playableChildStyle: Int,
        artBytes: ByteArray
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_BROWSABLE_HINT, browsableChildStyle)
            putInt(EXTRA_PLAYABLE_HINT, playableChildStyle)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(sub)
                    .setMediaType(mediaType)
                    .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    private suspend fun resolveRequestedMediaItem(req: MediaItem): Pair<MediaItem, Long> {
        val id = req.mediaId
        val searchQuery = req.requestMetadata.searchQuery
        return try {
            when {
                !searchQuery.isNullOrBlank() -> resolveVoiceSearchForAuto(searchQuery)
                id.startsWith("radio:") -> {
                    val name = id.removePrefix("radio:")
                    val preset = Catalog.radios.firstOrNull { it.name == name } ?: Catalog.radios.first()
                    withContext(Dispatchers.Main) {
                        RadioCommander.prepareRadioStateForAuto(preset) to 0L
                    }
                }
                id.startsWith("online_radio:") -> {
                    val parts = id.removePrefix("online_radio:").split(":::")
                    val name = java.net.URLDecoder.decode(parts.getOrNull(0).orEmpty(), "UTF-8").ifBlank { "Radio Online" }
                    val sub = if (parts.size >= 3) java.net.URLDecoder.decode(parts.getOrNull(1).orEmpty(), "UTF-8") else "Polskie Radio Online"
                    val streamUrl = java.net.URLDecoder.decode(parts.lastOrNull().orEmpty(), "UTF-8")
                    if (streamUrl.startsWith("http")) {
                        withContext(Dispatchers.Main) {
                            RadioCommander.prepareOnlineRadioStateForAuto(name, sub, streamUrl) to 0L
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L
                        }
                    }
                }
                id.startsWith("pod_latest:") -> {
                    val name = id.removePrefix("pod_latest:")
                    val preset = Catalog.podcasts.firstOrNull { it.name == name } ?: Catalog.podcasts.first()
                    val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                    if (eps.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            RadioCommander.preparePodcastStateForAuto(preset, eps.first())
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L
                        }
                    }
                }
                id.startsWith("pod_ep:") -> {
                    val payload = id.removePrefix("pod_ep:")
                    val podName = payload.substringBefore(":::")
                    val epIdx = payload.substringAfter(":::", "0").toIntOrNull() ?: 0
                    val preset = Catalog.podcasts.firstOrNull { it.name == podName } ?: Catalog.podcasts.first()
                    val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                    val ep = eps.getOrNull(epIdx) ?: eps.firstOrNull()
                    if (ep != null) {
                        withContext(Dispatchers.Main) {
                            RadioCommander.preparePodcastStateForAuto(preset, ep)
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L
                        }
                    }
                }
                id.startsWith("saved:") -> {
                    val idx = id.removePrefix("saved:").toIntOrNull() ?: 0
                    val s = PodcastHistoryStore.getAll(this@PlaybackService).getOrNull(idx)
                    if (s != null) {
                        val preset = Catalog.podcasts.firstOrNull { it.name == s.podcastName }
                            ?: PodcastPreset(s.podcastName, s.podcastName.take(6).uppercase(Locale.ROOT), "PODCAST", "#1B1F2B", "#0B0E14", s.accentHex, "KONTYNUACJA", emptyList(), s.podcastName, emptyList())
                        val ep = EpisodeItem(s.episodeTitle, s.audioUrl)
                        withContext(Dispatchers.Main) {
                            RadioCommander.preparePodcastStateForAuto(preset, ep)
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L
                        }
                    }
                }
                else -> {
                    withContext(Dispatchers.Main) {
                        RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L
                    }
                }
            }
        } catch (_: Throwable) {
            withContext(Dispatchers.Main) {
                RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L
            }
        }
    }

    private suspend fun resolveVoiceSearchForAuto(query: String): Pair<MediaItem, Long> {
        val decision = JoiAssistant.analyzePolishIntentOffline(query)
        val normTarget = normalizePl(decision.target.ifBlank { query })

        if (decision.action == "play_podcast") {
            val preset = Catalog.podcasts.firstOrNull { p ->
                normalizePl(p.name).contains(normTarget) || p.keywords.any { normTarget.contains(it) }
            } ?: PodcastPreset(decision.target.ifBlank { "Astrofaza" }, decision.target.take(6).uppercase(Locale.ROOT), "PODCAST", "#1B1F2B", "#0B0E14", "#00DCEB", "PODCAST", emptyList(), decision.target.ifBlank { "Astrofaza" }, emptyList())
            val eps = RadioCommander.fetchPodcastEpisodesList(preset)
            if (eps.isNotEmpty()) {
                return withContext(Dispatchers.Main) {
                    RadioCommander.preparePodcastStateForAuto(preset, eps.first())
                }
            }
        }

        val matchedRadio = Catalog.radios.firstOrNull { r ->
            normalizePl(r.name).contains(normTarget) || r.keywords.any { normTarget.contains(it) }
        }
        if (matchedRadio != null) {
            return withContext(Dispatchers.Main) {
                RadioCommander.prepareRadioStateForAuto(matchedRadio) to 0L
            }
        }

        val hits = RadioCommander.searchRadioBrowserStations(decision.target.ifBlank { query }, limit = 5)
        if (hits.isNotEmpty()) {
            val best = hits.first()
            return withContext(Dispatchers.Main) {
                RadioCommander.prepareOnlineRadioStateForAuto(best.name, best.subtitle, best.streamUrl) to 0L
            }
        }

        return withContext(Dispatchers.Main) {
            RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaLibrarySession

    override fun onDestroy() {
        RadioCommander.onAutoCatalogChanged = null
        mediaLibrarySession?.run {
            release()
            mediaLibrarySession = null
        }
        super.onDestroy()
    }
}

class VoiceGuardService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var workerThread: Thread? = null
    @Volatile private var running = false

    override fun onCreate() {
        super.onCreate()
        RadioCommander.init(this)
        val chId = "k2049_guard_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(chId, "Czuwanie Głosowe Joi K-2049", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, chId)
            .setContentTitle("K-2049 • Joi czuwa na zgaszonym ekranie")
            .setContentText("Zawołaj z daleka: „Hej Joi, włącz Eska” lub dotknij 1x słuchawkę")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(2049, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(2049, notif)
        }

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajsterRadio::JoiGuardLock").apply {
            acquire(10 * 60 * 60 * 1000L)
        }

        running = true
        RadioCommander.guardEnabled = true
        updateGuardUi("AKTYWNY • POWIEDZ „JOI”")
        startStandbyLoop()
    }

    private fun updateGuardUi(txt: String) {
        Handler(Looper.getMainLooper()).post {
            RadioCommander.guardStatusText = txt
            RadioCommander.onStateChanged?.invoke()
        }
    }

    private fun startStandbyLoop() {
        workerThread = Thread {
            val sr = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)

            val frame = ShortArray(1024)
            var rollingFloor = 0.014f

            while (running && !Thread.currentThread().isInterrupted) {
                if (JoiAssistant.isBusyListeningOrSpeaking) {
                    try {
                        Thread.sleep(250)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                val headsetActive = RadioCommander.isExternalHeadsetOutputConnected(applicationContext)
                val audioSource = if (headsetActive) {
                    MediaRecorder.AudioSource.MIC
                } else {
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION
                }

                val rec = try {
                    AudioRecord(
                        audioSource,
                        sr,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2
                    )
                } catch (_: Throwable) {
                    updateGuardUi("BRAK UPRAWNIEŃ MIKROFONU")
                    return@Thread
                }

                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { rec.release() }
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                val aec = if (!headsetActive) {
                    runCatching {
                        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
                    }.getOrNull()
                } else null

                val ns = runCatching {
                    if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
                }.getOrNull()

                var triggeredWake = false
                try {
                    rec.startRecording()
                    var loudFrames = 0
                    while (running && !Thread.currentThread().isInterrupted && !JoiAssistant.isBusyListeningOrSpeaking) {
                        val n = rec.read(frame, 0, frame.size)
                        if (n <= 0) continue

                        var sumSq = 0.0
                        for (i in 0 until n) {
                            val v = frame.get(i) / 32768.0
                            sumSq += v * v
                        }
                        val rms = sqrt(sumSq / n).toFloat()

                        if (rms > (rollingFloor * 2.8f).coerceAtLeast(0.032f)) {
                            loudFrames++
                            if (loudFrames >= 4) {
                                triggeredWake = true
                                break
                            }
                        } else {
                            loudFrames = 0
                            rollingFloor = (rollingFloor * 0.96f + rms * 0.04f).coerceIn(0.008f, 0.08f)
                        }
                    }
                    runCatching { rec.stop() }
                } catch (_: Throwable) {
                } finally {
                    runCatching { aec?.release() }
                    runCatching { ns?.release() }
                    runCatching { rec.release() }
                }

                if (triggeredWake && running) {
                    kotlinx.coroutines.runBlocking {
                        JoiAssistant.triggerStandbyWakeSession(applicationContext)
                    }
                    try {
                        Thread.sleep(1200)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }.apply { start() }
    }

    override fun onDestroy() {
        running = false
        RadioCommander.guardEnabled = false
        RadioCommander.guardStatusText = "WYŁ. • DYFUZJA 3D"
        workerThread?.interrupt()
        JoiAssistant.stopSpeakingNow()
        RadioCommander.setAudioDucked(false)
        RadioCommander.onStateChanged?.invoke()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

private val MAJSTER_DIACRITICS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")

private fun normalizePl(input: String?): String {
    if (input.isNullOrBlank()) return ""
    val lower = input.lowercase(Locale.forLanguageTag("pl-PL"))
    val sb = StringBuilder(lower.length)
    for (ch in lower) {
        when (ch) {
            'ą' -> sb.append('a')
            'ć' -> sb.append('c')
            'ę' -> sb.append('e')
            'ł' -> sb.append('l')
            'ń' -> sb.append('n')
            'ó' -> sb.append('o')
            'ś' -> sb.append('s')
            'ź', 'ż' -> sb.append('z')
            else -> sb.append(ch)
        }
    }
    return Normalizer.normalize(sb.toString(), Normalizer.Form.NFD)
        .replace(MAJSTER_DIACRITICS_REGEX, "")
        .trim()
}
