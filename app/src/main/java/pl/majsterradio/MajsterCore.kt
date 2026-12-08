package pl.majsterradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.UiModeManager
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
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.io.ByteArrayOutputStream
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

// ============================================================================
// MODELE DANYCH I PAKIET STARTOWY KATALOGU
// ============================================================================

data class RadioPreset(
    val name: String,
    val code: String,
    val badgeStyle: String = "STD",
    val badgeBgHex: String = "#16202A",
    val badgeFgHex: String = "#FFFFFF",
    val subtitle: String = "Polska • Na żywo",
    val subtitleHex: String = "#FF9E2C",
    val searchQuery: String = name,
    val directUrls: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val artworkUrl: String = ""
)

data class PodcastPreset(
    val name: String,
    val topLine: String = "",
    val botLine: String = "",
    val badgeBgStart: String = "#132334",
    val badgeBgEnd: String = "#0B141E",
    val accentHex: String = "#38BDF8",
    val subtitle: String = "Podcast",
    val rssUrls: List<String> = emptyList(),
    val itunesQuery: String = name,
    val keywords: List<String> = emptyList(),
    val artworkUrl: String = ""
)

data class EpisodeItem(
    val title: String,
    val audioUrl: String,
    val pubDate: String = "",
    val pubEpochMs: Long = 0L,
    val podcastName: String = "",
    val durationSec: Long = 0L,
    val durationLabel: String = "",
    val shortDescription: String = "",
    val description: String = "",
    val artworkUrl: String = "",
    val guid: String = audioUrl
)

data class SavedProgress(
    val podcastName: String = "",
    val episodeTitle: String = "",
    val audioUrl: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val updatedAt: Long = System.currentTimeMillis(),
    val episodeKey: String = audioUrl,
    val updatedAtMs: Long = updatedAt,
    val artworkUrl: String = "",
    val shortDesc: String = ""
)

object Catalog {
    val radios: List<RadioPreset> = listOf(
        RadioPreset("Radio ZET", "ZET", "ZET", "#E11D2E", "#FFFFFF", "Siła Muzyki • Polska", "#FF4D5E", "Radio ZET",
            listOf("https://zt02.cdn.eurozet.pl/zet-net.mp3", "https://n-22-12.dcs.redcdn.pl/sc/o2/Eurozet/live/audio.livx"),
            listOf("zet", "zetka", "radio zet")),
        RadioPreset("Radio Eska", "ESKA", "ESKA", "#F8FAFC", "#0066CC", "Hity na czasie", "#FF6B00", "Radio Eska",
            listOf("https://ic1.smcdn.pl/2380-1.mp3", "https://ic2.smcdn.pl/2380-1.mp3"),
            listOf("eska", "radio eska")),
        RadioPreset("Radio Złote Przeboje", "ZP", "ZP", "#6D12B8", "#FFFFFF", "Przeboje lat 80/90", "#FF3355", "Radio Zlote Przeboje",
            listOf("https://radiostream.pl/tuba9-1.mp3", "https://radiostream.pl/tuba8920-1.mp3"),
            listOf("zlote przeboje", "złote przeboje")),
        RadioPreset("Radio Plus", "PLUS", "PLUS", "#F5ECE6", "#D91E2A", "Przeboje z nutą nostalgii", "#D91E2A", "Radio Plus Warszawa",
            listOf("https://ic1.smcdn.pl/4000-1.mp3"),
            listOf("plus", "radio plus")),
        RadioPreset("VOX FM", "VOX", "VOX", "#0066FF", "#FFFFFF", "W rytmie hitów", "#FF3B9A", "VOX FM",
            listOf("https://ic1.smcdn.pl/3990-1.mp3"),
            listOf("vox", "vox fm")),
        RadioPreset("Meloradio", "MELO", "MELO", "#D4FF00", "#1E1B4B", "Łagodne przeboje", "#AEEA00", "Meloradio",
            listOf("https://ml01.cdn.eurozet.pl/MEL-net.mp3"),
            listOf("melo", "meloradio")),
        RadioPreset("Radio 357", "357", "357", "#1C1917", "#FF6B00", "Autorskie radio", "#FF6B00", "Radio 357",
            listOf("https://stream.rcs.revma.com/ye5kghkgcm0uv"),
            listOf("357", "radio 357")),
        RadioPreset("Radio Nowy Świat", "RNŚ", "RNS", "#0F172A", "#F43F5E", "Muzyka i publicystyka", "#F43F5E", "Radio Nowy Swiat",
            listOf("https://stream.rcs.revma.com/ypqt40u0x1zuv"),
            listOf("nowy swiat", "nowy świat", "rns")),
        RadioPreset("TOK FM", "TOK", "TOK", "#003B4F", "#FACC15", "Pierwsze Radio Informacyjne", "#FACC15", "TOK FM",
            listOf("https://radiostream.pl/tuba10-1.mp3"),
            listOf("tok", "tok fm")),
        RadioPreset("Antyradio", "ANTY", "ROCK", "#18181B", "#EF4444", "Najlepszy rock na świecie", "#EF4444", "Antyradio",
            listOf("https://an01.cdn.eurozet.pl/ant-waw.mp3"),
            listOf("antyradio", "anty"))
    )

    val podcasts: List<PodcastPreset> = listOf(
        PodcastPreset("Przemek Górczyk Podcast", "PRZEMEK", "GÓRCZYK", "#142416", "#0A130B", "#4ADE80",
            "Rozmowy z ekspertami", listOf("https://anchor.fm/s/1389535c/podcast/rss"), "Przemek Górczyk Podcast",
            listOf("gorczyk", "górczyk", "przemek")),
        PodcastPreset("Astrofaza", "ASTRO", "FAZA", "#0F172A", "#060B16", "#38BDF8",
            "Kosmos i astrofizyka", emptyList(), "Astrofaza", listOf("astrofaza", "kosmos")),
        PodcastPreset("Radio Naukowe", "RADIO", "NAUKOWE", "#1E1B4B", "#0F0D26", "#A78BFA",
            "Popularyzacja nauki", emptyList(), "Radio Naukowe", listOf("radio naukowe", "naukowe")),
        PodcastPreset("Nauka. To Lubię", "NAUKA", "TO LUBIĘ", "#083344", "#041B24", "#22D3EE",
            "Dr Tomasz Rożek • Nauka", emptyList(), "Nauka To Lubię", listOf("nauka to lubie", "rozek", "rożek")),
        PodcastPreset("Dział Zagraniczny", "DZIAŁ", "ZAGRANICZNY", "#27170E", "#140B07", "#FB923C",
            "Reportaże ze świata", emptyList(), "Dział Zagraniczny", listOf("dzial zagraniczny", "dział zagraniczny")),
        PodcastPreset("Raport o stanie świata", "RAPORT", "ŚWIATA", "#1F2937", "#111827", "#F59E0B",
            "Dariusz Rosiak • Świat", emptyList(), "Raport o stanie świata Dariusz Rosiak", listOf("raport", "rosiak")),
        PodcastPreset("Szewko • Na Wschód", "SZEWKO", "WSCHÓD", "#2A1215", "#14080A", "#F87171",
            "Bliski Wschód i geopolityka", emptyList(), "Wojciech Szewko", listOf("szewko", "na wschod")),
        PodcastPreset("Podcast Wojenne Historie", "WOJENNE", "HISTORIE", "#1C241B", "#0E130D", "#84CC16",
            "Historia wojskowości", emptyList(), "Podcast Wojenne Historie", listOf("wojenne historie")),
        PodcastPreset("Kryminatorium", "KRYMI", "NATORIUM", "#2B0F14", "#140709", "#EF4444",
            "Sprawy kryminalne", emptyList(), "Kryminatorium", listOf("kryminatorium"))
    )
}

// ============================================================================
// PAMIĘĆ POSTĘPU ODCINKÓW ORAZ ULUBIONE / OSTATNIO
// ============================================================================

object PodcastHistoryStore {
    private const val PREFS = "majster_pod_history_v2"

    fun save(ctx: Context?, item: SavedProgress) {
        val appCtx = ctx?.applicationContext ?: RadioCommander.appContext ?: return
        saveProgress(
            ctx = appCtx,
            key = item.episodeKey.ifBlank { item.audioUrl },
            title = item.episodeTitle,
            podcastName = item.podcastName,
            audioUrl = item.audioUrl,
            posMs = item.positionMs,
            durMs = item.durationMs,
            artworkUrl = item.artworkUrl,
            shortDesc = item.shortDesc
        )
    }

    fun save(item: SavedProgress) {
        save(RadioCommander.appContext, item)
    }

    fun save(
        ctx: Context?,
        podcastName: String,
        episodeTitle: String,
        audioUrl: String,
        positionMs: Long,
        durationMs: Long = 0L
    ) {
        val appCtx = ctx?.applicationContext ?: RadioCommander.appContext ?: return
        saveProgress(
            ctx = appCtx,
            key = audioUrl,
            title = episodeTitle,
            podcastName = podcastName,
            audioUrl = audioUrl,
            posMs = positionMs,
            durMs = durationMs
        )
    }

    fun saveProgress(
        ctx: Context,
        key: String,
        title: String,
        podcastName: String,
        audioUrl: String,
        posMs: Long,
        durMs: Long,
        artworkUrl: String = "",
        shortDesc: String = ""
    ) {
        if (posMs < 5_000L) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try { JSONArray(prefs.getString("items", "[]") ?: "[]") } catch (_: Throwable) { JSONArray() }
        val next = JSONArray()
        val obj = JSONObject().apply {
            put("k", key)
            put("t", title)
            put("p", podcastName)
            put("u", audioUrl)
            put("pos", posMs)
            put("dur", max(durMs, posMs))
            put("ts", System.currentTimeMillis())
            put("art", artworkUrl)
            put("desc", shortDesc)
        }
        next.put(obj)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("k") != key && o.optString("u") != audioUrl && next.length() < 30) {
                next.put(o)
            }
        }
        prefs.edit().putString("items", next.toString()).apply()
    }

    fun getSavedPositionMs(ctx: Context, keyOrUrl: String): Long {
        for (s in getRecentList(ctx)) {
            if (s.episodeKey == keyOrUrl || s.audioUrl == keyOrUrl) {
                if (s.durationMs > 0L && s.positionMs > s.durationMs - 25_000L) return 0L
                return s.positionMs
            }
        }
        return 0L
    }

    fun getLastSaved(ctx: Context? = RadioCommander.appContext): SavedProgress? {
        val appCtx = ctx ?: return null
        return getRecentList(appCtx).firstOrNull()
    }

    fun getRecentList(ctx: Context): List<SavedProgress> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try { JSONArray(prefs.getString("items", "[]") ?: "[]") } catch (_: Throwable) { return emptyList() }
        val out = ArrayList<SavedProgress>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ts = o.optLong("ts", 0L)
            val audio = o.optString("u")
            out.add(
                SavedProgress(
                    podcastName = o.optString("p"),
                    episodeTitle = o.optString("t"),
                    audioUrl = audio,
                    positionMs = o.optLong("pos", 0L),
                    durationMs = o.optLong("dur", 0L),
                    updatedAt = ts,
                    episodeKey = o.optString("k").ifBlank { audio },
                    updatedAtMs = ts,
                    artworkUrl = o.optString("art", ""),
                    shortDesc = o.optString("desc", "")
                )
            )
        }
        return out
    }
}

object FavoritesAndRecentsStore {
    private const val PREFS = "majster_fav_recents_v2"

    private fun readArr(ctx: Context, key: String): JSONArray {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null) ?: return JSONArray()
        return try { JSONArray(raw) } catch (_: Throwable) { JSONArray() }
    }

    private fun writeArr(ctx: Context, key: String, arr: JSONArray) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }

    fun ensureSeeded(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getBoolean("seeded_v2", false)) return
        val favR = JSONArray()
        for (r in Catalog.radios.take(6)) {
            favR.put(JSONObject().apply {
                put("name", r.name)
                put("sub", r.subtitle)
                put("url", r.directUrls.firstOrNull().orEmpty())
                put("art", r.artworkUrl)
            })
        }
        val favP = JSONArray()
        for (pod in Catalog.podcasts.take(4)) {
            favP.put(JSONObject().apply {
                put("name", pod.name)
                put("sub", pod.subtitle)
                put("rss", pod.rssUrls.firstOrNull().orEmpty())
                put("q", pod.itunesQuery)
                put("art", pod.artworkUrl)
            })
        }
        p.edit()
            .putString("fav_radios", favR.toString())
            .putString("fav_podcasts", favP.toString())
            .putBoolean("seeded_v2", true)
            .apply()
    }

    fun getFavoriteRadios(ctx: Context): List<RadioPreset> {
        ensureSeeded(ctx)
        return parseRadios(readArr(ctx, "fav_radios"))
    }

    fun getRecentRadios(ctx: Context): List<RadioPreset> {
        val list = parseRadios(readArr(ctx, "rec_radios"))
        return list.ifEmpty { Catalog.radios.take(5) }
    }

    fun recordRecentRadio(ctx: Context, name: String, subtitle: String, url: String, artworkUrl: String) {
        if (name.isBlank() || url.isBlank()) return
        val cur = readArr(ctx, "rec_radios")
        val next = JSONArray()
        next.put(JSONObject().apply {
            put("name", name)
            put("sub", subtitle)
            put("url", url)
            put("art", artworkUrl)
        })
        for (i in 0 until cur.length()) {
            val o = cur.optJSONObject(i) ?: continue
            if (!o.optString("name").equals(name, ignoreCase = true) && next.length() < 25) next.put(o)
        }
        writeArr(ctx, "rec_radios", next)
    }

    fun toggleFavoriteRadio(ctx: Context, name: String, subtitle: String, url: String, artworkUrl: String): Boolean {
        ensureSeeded(ctx)
        val cur = readArr(ctx, "fav_radios")
        val next = JSONArray()
        var removed = false
        for (i in 0 until cur.length()) {
            val o = cur.optJSONObject(i) ?: continue
            if (o.optString("name").equals(name, ignoreCase = true)) removed = true else next.put(o)
        }
        if (!removed) {
            val added = JSONArray()
            added.put(JSONObject().apply {
                put("name", name)
                put("sub", subtitle)
                put("url", url)
                put("art", artworkUrl)
            })
            for (i in 0 until next.length()) added.put(next.getJSONObject(i))
            writeArr(ctx, "fav_radios", added)
            return true
        }
        writeArr(ctx, "fav_radios", next)
        return false
    }

    fun getFavoritePodcasts(ctx: Context): List<PodcastPreset> {
        ensureSeeded(ctx)
        val arr = readArr(ctx, "fav_podcasts")
        val out = ArrayList<PodcastPreset>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val nm = o.optString("name")
            if (nm.isBlank()) continue
            val rss = o.optString("rss")
            out.add(
                PodcastPreset(
                    name = nm,
                    subtitle = o.optString("sub", "Podcast"),
                    rssUrls = if (rss.isNotBlank()) listOf(rss) else emptyList(),
                    itunesQuery = o.optString("q", nm),
                    artworkUrl = o.optString("art", "")
                )
            )
        }
        return out
    }

    fun toggleFavoritePodcast(ctx: Context, pod: PodcastPreset): Boolean {
        ensureSeeded(ctx)
        val cur = readArr(ctx, "fav_podcasts")
        val next = JSONArray()
        var removed = false
        for (i in 0 until cur.length()) {
            val o = cur.optJSONObject(i) ?: continue
            if (o.optString("name").equals(pod.name, ignoreCase = true)) removed = true else next.put(o)
        }
        if (!removed) {
            val added = JSONArray()
            added.put(JSONObject().apply {
                put("name", pod.name)
                put("sub", pod.subtitle)
                put("rss", pod.rssUrls.firstOrNull().orEmpty())
                put("q", pod.itunesQuery)
                put("art", pod.artworkUrl)
            })
            for (i in 0 until next.length()) added.put(next.getJSONObject(i))
            writeArr(ctx, "fav_podcasts", added)
            return true
        }
        writeArr(ctx, "fav_podcasts", next)
        return false
    }

    private fun parseRadios(arr: JSONArray): List<RadioPreset> {
        val out = ArrayList<RadioPreset>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val nm = o.optString("name")
            if (nm.isBlank()) continue
            val u = o.optString("url")
            val match = Catalog.radios.firstOrNull { it.name.equals(nm, ignoreCase = true) }
            out.add(
                RadioPreset(
                    name = nm,
                    code = match?.code ?: nm.take(4).uppercase(Locale.ROOT),
                    subtitle = o.optString("sub", match?.subtitle ?: "Polska"),
                    directUrls = if (u.isNotBlank()) listOf(u) else match?.directUrls.orEmpty(),
                    artworkUrl = o.optString("art", match?.artworkUrl.orEmpty())
                )
            )
        }
        return out
    }
}

// ============================================================================
// AUTOMATYCZNY KATALOG ONLINE + CZYSTE FILTROWANIE KATEGORII + PARSER RSS
// ============================================================================

object OnlineCatalogRepository {
    private val radioCache = ConcurrentHashMap<String, List<RadioPreset>>()
    private val podcastCache = ConcurrentHashMap<String, List<PodcastPreset>>()
    private val rssCache = ConcurrentHashMap<String, List<EpisodeItem>>()

    data class CategoryDef(val id: String, val title: String)

    val radioCategories = listOf(
        CategoryDef("RCAT_TOP", "Top Polska"),
        CategoryDef("RCAT_NEWS", "Informacje i Rozmowy"),
        CategoryDef("RCAT_ROCK", "Rock i Alternatywa"),
        CategoryDef("RCAT_RETRO", "Lata 80 / 90 / Złote Hity"),
        CategoryDef("RCAT_POP", "Pop i Dance"),
        CategoryDef("RCAT_CHILL", "Chillout i Jazz"),
        CategoryDef("RCAT_REG", "Lokalne i Regionalne")
    )

    val podcastCategories = listOf(
        CategoryDef("PCAT_TOP", "Top Polska"),
        CategoryDef("PCAT_WORLD", "Świat i Geopolityka"),
        CategoryDef("PCAT_SCIENCE", "Nauka i Kosmos"),
        CategoryDef("PCAT_HISTORY", "Historia"),
        CategoryDef("PCAT_CRIME", "Kryminalne"),
        CategoryDef("PCAT_TALKS", "Wywiady i Społeczeństwo"),
        CategoryDef("PCAT_TECH", "Technologia i Biznes")
    )

    private val rbMirrors = listOf(
        "https://de1.api.radio-browser.info",
        "https://nl1.api.radio-browser.info",
        "https://at1.api.radio-browser.info"
    )

    fun getRadiosForCategory(catId: String): List<RadioPreset> {
        radioCache.get(catId)?.let { if (it.isNotEmpty()) return it }
        val path = when (catId) {
            "RCAT_TOP" -> "/json/stations/search?countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=90"
            "RCAT_NEWS" -> "/json/stations/search?countrycode=PL&tag=news&order=clickcount&reverse=true&hidebroken=true&limit=50"
            "RCAT_ROCK" -> "/json/stations/search?countrycode=PL&tag=rock&order=clickcount&reverse=true&hidebroken=true&limit=60"
            "RCAT_RETRO" -> "/json/stations/search?countrycode=PL&tag=80s&order=clickcount&reverse=true&hidebroken=true&limit=60"
            "RCAT_POP" -> "/json/stations/search?countrycode=PL&tag=pop&order=clickcount&reverse=true&hidebroken=true&limit=60"
            "RCAT_CHILL" -> "/json/stations/search?countrycode=PL&tag=jazz&order=clickcount&reverse=true&hidebroken=true&limit=50"
            "RCAT_REG" -> "/json/stations/search?countrycode=PL&tag=local&order=clickcount&reverse=true&hidebroken=true&limit=60"
            else -> "/json/stations/search?countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=60"
        }
        val fetched = queryRadioBrowser(path)
        val merged = if (catId == "RCAT_TOP") deduplicateRadios(Catalog.radios + fetched) else deduplicateRadios(fetched)
        val finalOut = merged.ifEmpty { Catalog.radios }
        radioCache.put(catId, finalOut)
        return finalOut
    }

    fun searchRadiosOnline(query: String): List<RadioPreset> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val pl = queryRadioBrowser("/json/stations/search?name=$q&countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=35")
        val global = if (pl.size < 8) queryRadioBrowser("/json/stations/search?name=$q&order=clickcount&reverse=true&hidebroken=true&limit=20") else emptyList()
        return deduplicateRadios(pl + global)
    }

    private fun queryRadioBrowser(relPath: String): List<RadioPreset> {
        for (host in rbMirrors) {
            try {
                val body = httpGet("$host$relPath", 5500)
                if (body.isBlank()) continue
                val arr = JSONArray(body)
                val out = ArrayList<RadioPreset>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rawName = o.optString("name").trim()
                    val stream = o.optString("url_resolved").ifBlank { o.optString("url") }.trim()
                    if (rawName.length < 2 || !stream.startsWith("http", ignoreCase = true)) continue
                    val tags = o.optString("tags", "")
                    val state = o.optString("state", "")
                    val bitrate = o.optInt("bitrate", 0)
                    val subParts = ArrayList<String>()
                    if (state.isNotBlank()) subParts.add(state)
                    val firstTag = tags.split(",").firstOrNull { it.trim().length in 3..18 }?.trim().orEmpty()
                    if (firstTag.isNotBlank()) subParts.add(firstTag)
                    if (bitrate > 0) subParts.add("${bitrate}kbps")
                    out.add(
                        RadioPreset(
                            name = cleanStationName(rawName),
                            code = rawName.take(4).uppercase(Locale.ROOT),
                            subtitle = subParts.joinToString(" • ").ifBlank { "Polska • Na żywo" },
                            directUrls = listOf(stream),
                            artworkUrl = o.optString("favicon", "").trim()
                        )
                    )
                }
                if (out.isNotEmpty()) return out
            } catch (_: Throwable) {}
        }
        return emptyList()
    }

    private fun cleanStationName(raw: String): String =
        raw.replace(Regex("^\\s*[-•|_]+\\s*"), "").replace(Regex("\\s+"), " ").trim()

    private fun deduplicateRadios(list: List<RadioPreset>): List<RadioPreset> {
        val seen = HashSet<String>()
        val out = ArrayList<RadioPreset>()
        for (r in list) {
            val key = normalizePl(r.name).replace("radio", "").replace(Regex("[^a-z0-9]"), "")
            if (key.isBlank() || !seen.add(key)) continue
            out.add(r)
        }
        return out
    }

    fun getPodcastsForCategory(catId: String): List<PodcastPreset> {
        podcastCache.get(catId)?.let { if (it.isNotEmpty()) return it }
        val result = when (catId) {
            "PCAT_TOP" -> fetchAppleTopPoland().ifEmpty { Catalog.podcasts }
            "PCAT_SCIENCE" -> fetchItunesFiltered(
                terms = listOf("astronomia kosmos fizyka", "nauka popularnonaukowy", "astrofaza radio naukowe"),
                allowedGenreIds = setOf("1533", "1534", "1535", "1537", "1538", "1540", "1315"),
                bannedWords = listOf("cejrowski", "polityk", "kryminal", "religia", "kazanie", "horoskop", "ezoteryk")
            )
            "PCAT_WORLD" -> fetchItunesFiltered(
                terms = listOf("geopolityka świat zagraniczny", "stosunki międzynarodowe raport"),
                allowedGenreIds = emptySet(),
                bannedWords = listOf("cejrowski", "bajki", "horoskop")
            )
            "PCAT_HISTORY" -> fetchItunesFiltered(
                terms = listOf("historia polski wojenne historie", "historia starożytność II wojna"),
                allowedGenreIds = setOf("1487", "1462"),
                bannedWords = listOf("horoskop", "fikcja")
            )
            "PCAT_CRIME" -> fetchItunesFiltered(
                terms = listOf("kryminalne true crime śledztwo", "kryminatorium zbrodnia"),
                allowedGenreIds = setOf("1488"),
                bannedWords = emptyList()
            )
            "PCAT_TALKS" -> fetchItunesFiltered(
                terms = listOf("rozmowy wywiady podcast polska", "społeczeństwo psychologia"),
                allowedGenreIds = emptySet(),
                bannedWords = emptyList()
            )
            "PCAT_TECH" -> fetchItunesFiltered(
                terms = listOf("technologia sztuczna inteligencja biznes", "finanse gospodarka it"),
                allowedGenreIds = setOf("1318", "1321", "1493"),
                bannedWords = emptyList()
            )
            else -> Catalog.podcasts
        }
        val clean = result.ifEmpty { Catalog.podcasts }
        podcastCache.put(catId, clean)
        return clean
    }

    fun searchPodcastsOnline(query: String): List<PodcastPreset> {
        return fetchItunesFiltered(listOf(query), emptySet(), emptyList())
    }

    private fun fetchAppleTopPoland(): List<PodcastPreset> {
        val out = ArrayList<PodcastPreset>()
        try {
            val body = httpGet("https://rss.applemarketingtools.com/api/v2/pl/podcasts/top/50/podcasts.json", 6000)
            val res = JSONObject(body).optJSONObject("feed")?.optJSONArray("results") ?: return emptyList()
            for (i in 0 until res.length()) {
                val o = res.optJSONObject(i) ?: continue
                val nm = o.optString("name").trim()
                if (nm.isBlank()) continue
                val artist = o.optString("artistName").trim()
                val art = o.optString("artworkUrl100").replace("100x100bb", "600x600bb")
                out.add(
                    PodcastPreset(
                        name = nm,
                        subtitle = artist.ifBlank { "Top Polska" },
                        itunesQuery = nm,
                        artworkUrl = art
                    )
                )
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun fetchItunesFiltered(
        terms: List<String>,
        allowedGenreIds: Set<String>,
        bannedWords: List<String>
    ): List<PodcastPreset> {
        val seen = HashSet<String>()
        val out = ArrayList<PodcastPreset>()
        for (term in terms) {
            try {
                val q = URLEncoder.encode(term, "UTF-8")
                val body = httpGet("https://itunes.apple.com/search?term=$q&country=pl&media=podcast&limit=35", 5500)
                val arr = JSONObject(body).optJSONArray("results") ?: continue
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("collectionName").trim()
                    val artist = o.optString("artistName").trim()
                    val feed = o.optString("feedUrl").trim()
                    if (name.isBlank() || feed.isBlank()) continue

                    val combinedLow = normalizePl("$name $artist")
                    if (bannedWords.any { combinedLow.contains(normalizePl(it)) }) continue

                    if (allowedGenreIds.isNotEmpty()) {
                        val gArr = o.optJSONArray("genreIds")
                        var genreOk = false
                        if (gArr != null) {
                            for (g in 0 until gArr.length()) {
                                if (allowedGenreIds.contains(gArr.optString(g))) {
                                    genreOk = true
                                    break
                                }
                            }
                        }
                        if (!genreOk) continue
                    }

                    val key = normalizePl(name)
                    if (!seen.add(key)) continue
                    val art = o.optString("artworkUrl600").ifBlank { o.optString("artworkUrl100") }
                        .replace("100x100bb", "600x600bb")
                    val primaryGenre = o.optString("primaryGenreName", "")
                    val sub = listOf(artist, primaryGenre).filter { it.isNotBlank() }.joinToString(" • ")
                    out.add(
                        PodcastPreset(
                            name = name,
                            subtitle = sub.ifBlank { "Podcast" },
                            rssUrls = listOf(feed),
                            itunesQuery = name,
                            artworkUrl = art
                        )
                    )
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    fun resolveRssFeedUrl(pod: PodcastPreset): String? {
        pod.rssUrls.firstOrNull { it.startsWith("http", ignoreCase = true) }?.let { return it }
        return try {
            val q = URLEncoder.encode(pod.itunesQuery.ifBlank { pod.name }, "UTF-8")
            val body = httpGet("https://itunes.apple.com/search?term=$q&country=pl&media=podcast&limit=5", 5500)
            val arr = JSONObject(body).optJSONArray("results") ?: return null
            var fallback: String? = null
            val targetNorm = normalizePl(pod.name)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val feed = o.optString("feedUrl").trim()
                if (feed.isBlank()) continue
                if (fallback == null) fallback = feed
                if (normalizePl(o.optString("collectionName")).contains(targetNorm)) return feed
            }
            fallback
        } catch (_: Throwable) {
            null
        }
    }

    fun fetchEpisodes(pod: PodcastPreset, maxItems: Int = 60): List<EpisodeItem> {
        val feedUrl = resolveRssFeedUrl(pod) ?: return emptyList()
        return fetchEpisodesFromUrl(feedUrl, pod.name, pod.artworkUrl, maxItems)
    }

    fun fetchEpisodesFromUrl(
        feedUrl: String,
        podcastName: String = "",
        channelArt: String = "",
        maxItems: Int = 60
    ): List<EpisodeItem> {
        rssCache.get(feedUrl)?.let { if (it.isNotEmpty()) return it.take(maxItems) }
        val out = ArrayList<EpisodeItem>()
        try {
            val xml = httpGet(feedUrl, 7500)
            if (xml.isBlank()) return emptyList()
            val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }.newPullParser()
            parser.setInput(StringReader(xml))

            var inItem = false
            var title = ""
            var audioUrl = ""
            var pubRaw = ""
            var durRaw = ""
            var descRaw = ""
            var sumRaw = ""
            var epArt = ""
            var guid = ""
            var feedImage = channelArt

            var ev = parser.eventType
            while (ev != XmlPullParser.END_DOCUMENT && out.size < maxItems) {
                val tag = parser.name?.lowercase(Locale.ROOT).orEmpty()
                if (ev == XmlPullParser.START_TAG) {
                    if (tag == "item") {
                        inItem = true
                        title = ""; audioUrl = ""; pubRaw = ""; durRaw = ""
                        descRaw = ""; sumRaw = ""; epArt = ""; guid = ""
                    } else if (!inItem && (tag == "itunes:image" || tag == "image")) {
                        val href = parser.getAttributeValue(null, "href").orEmpty()
                        if (href.startsWith("http") && feedImage.isBlank()) feedImage = href
                    } else if (inItem) {
                        when (tag) {
                            "title" -> title = safeNextText(parser).trim()
                            "enclosure" -> {
                                val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                if (u.startsWith("http")) audioUrl = u
                            }
                            "pubdate", "published" -> pubRaw = safeNextText(parser).trim()
                            "itunes:duration", "duration" -> durRaw = safeNextText(parser).trim()
                            "description" -> descRaw = safeNextText(parser)
                            "content:encoded", "itunes:summary" -> sumRaw = safeNextText(parser)
                            "itunes:image" -> {
                                val href = parser.getAttributeValue(null, "href").orEmpty().trim()
                                if (href.startsWith("http")) epArt = href
                            }
                            "guid" -> guid = safeNextText(parser).trim()
                        }
                    }
                } else if (ev == XmlPullParser.END_TAG && tag == "item" && inItem) {
                    inItem = false
                    if (title.isNotBlank() && audioUrl.isNotBlank()) {
                        val bestHtml = if (sumRaw.length > descRaw.length) sumRaw else descRaw
                        val fullClean = stripHtmlPreserveParagraphs(bestHtml)
                        val shortClean = fullClean.replace("\n", " ").replace(Regex("\\s+"), " ").trim().take(210)
                        val durSec = parseDurationSeconds(durRaw)
                        val epoch = parseRssDateMs(pubRaw)
                        out.add(
                            EpisodeItem(
                                title = title,
                                audioUrl = audioUrl,
                                pubDate = formatShortPlDate(epoch, pubRaw),
                                pubEpochMs = epoch,
                                podcastName = podcastName,
                                durationSec = durSec,
                                durationLabel = formatDurationHuman(durSec),
                                shortDescription = shortClean,
                                description = fullClean,
                                artworkUrl = epArt.ifBlank { feedImage },
                                guid = guid.ifBlank { audioUrl }
                            )
                        )
                    }
                }
                ev = parser.next()
            }
            if (out.isNotEmpty()) rssCache.put(feedUrl, out)
        } catch (_: Throwable) {}
        return out
    }

    private fun safeNextText(p: XmlPullParser): String = try { p.nextText() ?: "" } catch (_: Throwable) { "" }

    private fun stripHtmlPreserveParagraphs(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</p>"), "\n\n")
            .replace(Regex("(?i)<li[^>]*>"), "\n• ")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&ndash;", "–")
            .replace("&mdash;", "—")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n\\s*\\n+"), "\n\n")
            .trim()
    }

    private fun parseDurationSeconds(raw: String): Long {
        if (raw.isBlank()) return 0L
        val clean = raw.trim()
        clean.toLongOrNull()?.let { return max(0L, it) }
        val parts = clean.split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            3 -> parts.get(0) * 3600L + parts.get(1) * 60L + parts.get(2)
            2 -> parts.get(0) * 60L + parts.get(1)
            else -> 0L
        }
    }

    fun formatDurationHuman(sec: Long): String {
        if (sec <= 0L) return ""
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        return when {
            h > 0L && m > 0L -> "$h godz. $m min"
            h > 0L -> "$h godz."
            else -> "${max(1L, m)} min"
        }
    }

    private fun parseRssDateMs(raw: String): Long {
        if (raw.isBlank()) return 0L
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, d MMM yyyy HH:mm:ss Z",
            "dd MMM yyyy HH:mm:ss Z",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ssXXX"
        )
        for (fmt in formats) {
            try {
                SimpleDateFormat(fmt, Locale.US).parse(raw)?.let { return it.time }
            } catch (_: Throwable) {}
        }
        return 0L
    }

    private fun formatShortPlDate(epochMs: Long, fallback: String): String {
        if (epochMs <= 0L) return fallback.take(16)
        val diffDays = (System.currentTimeMillis() - epochMs) / 86_400_000L
        if (diffDays in 0..5) {
            val cal = Calendar.getInstance().apply { timeInMillis = epochMs }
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
        return SimpleDateFormat("d MMM", Locale("pl", "PL")).format(Date(epochMs))
    }

    private fun httpGet(url: String, timeoutMs: Int): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MajsterRadio/2.4 (Android)")
        }
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}

// ============================================================================
// GRAFIKA DLA ANDROID AUTO (IKONY ALFA PNG + LOGOTYPY STACJI)
// ============================================================================

object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    fun getTabIconPng(kind: String): ByteArray {
        val key = "tab_$kind"
        cache.get(key)?.let { return it }
        val s = 128
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 8.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val cx = s / 2f
        val cy = s / 2f
        when (kind) {
            "FAV" -> {
                val path = Path()
                for (i in 0 until 10) {
                    val r = if (i % 2 == 0) 44f else 19f
                    val ang = Math.toRadians((i * 36.0) - 90.0)
                    val x = cx + (r * kotlin.math.cos(ang)).toFloat()
                    val y = cy + (r * kotlin.math.sin(ang)).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                c.drawPath(path, p)
            }
            "REC" -> {
                c.drawArc(RectF(22f, 22f, 106f, 106f), -60f, 300f, false, p)
                c.drawLine(cx, cy, cx, 38f, p)
                c.drawLine(cx, cy, 82f, cy + 12f, p)
            }
            "RADIO" -> {
                c.drawRoundRect(RectF(20f, 44f, 108f, 102f), 12f, 12f, p)
                c.drawLine(34f, 44f, 88f, 20f, p)
                c.drawCircle(46f, 73f, 12f, p)
                c.drawLine(72f, 64f, 94f, 64f, p)
                c.drawLine(72f, 82f, 94f, 82f, p)
            }
            "POD" -> {
                c.drawRoundRect(RectF(48f, 22f, 80f, 72f), 16f, 16f, p)
                c.drawArc(RectF(34f, 42f, 94f, 88f), 0f, 180f, false, p)
                c.drawLine(cx, 88f, cx, 108f, p)
                c.drawLine(44f, 108f, 84f, 108f, p)
            }
            else -> {
                c.drawRoundRect(RectF(24f, 24f, 58f, 58f), 8f, 8f, p)
                c.drawRoundRect(RectF(70f, 24f, 104f, 58f), 8f, 8f, p)
                c.drawRoundRect(RectF(24f, 70f, 58f, 104f), 8f, 8f, p)
                c.drawRoundRect(RectF(70f, 70f, 104f, 104f), 8f, 8f, p)
            }
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        val bytes = out.toByteArray()
        cache.put(key, bytes)
        return bytes
    }

    fun getBrandCoverBytes(title: String, isPodcast: Boolean): ByteArray {
        val key = "brand_${isPodcast}_${title.lowercase(Locale.ROOT)}"
        cache.get(key)?.let { return it }
        val s = 224
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val fs = s.toFloat()
        val low = title.lowercase(Locale.ROOT)
        val topHex: String
        val botHex: String
        val fgHex: String
        when {
            low.contains("zet") && !low.contains("chilli") -> { topHex = "#F7F4F4"; botHex = "#EAE2E2"; fgHex = "#E11D2E" }
            low.contains("eska") -> { topHex = "#F8FAFC"; botHex = "#E2E8F0"; fgHex = "#0066CC" }
            low.contains("złote") || low.contains("zlote") -> { topHex = "#6D12B8"; botHex = "#4A0882"; fgHex = "#FFFFFF" }
            low.contains("plus") -> { topHex = "#F5ECE6"; botHex = "#E8DDD5"; fgHex = "#D91E2A" }
            low.contains("vox") -> { topHex = "#0066FF"; botHex = "#00359E"; fgHex = "#FFFFFF" }
            low.contains("melo") -> { topHex = "#D4FF00"; botHex = "#AEEA00"; fgHex = "#1E1B4B" }
            low.contains("357") -> { topHex = "#1C1917"; botHex = "#0C0A09"; fgHex = "#FF6B00" }
            low.contains("rmf") -> { topHex = "#FFD600"; botHex = "#F5B800"; fgHex = "#003399" }
            isPodcast -> { topHex = "#132334"; botHex = "#0B141E"; fgHex = "#38BDF8" }
            else -> { topHex = "#1A2430"; botHex = "#0E151E"; fgHex = "#FF9E2C" }
        }
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, fs, fs, Color.parseColor(topHex), Color.parseColor(botHex), Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(RectF(0f, 0f, fs, fs), 32f, 32f, bg)

        val label = when {
            low.contains("zet") && !low.contains("chilli") -> "ZET"
            low.contains("eska") -> "eska"
            low.contains("złote") || low.contains("zlote") -> "ZŁOTE"
            low.contains("plus") -> "Plus"
            low.contains("vox") -> "VOX"
            low.contains("melo") -> "melo."
            low.contains("357") -> "357"
            low.contains("rmf") -> "RMF"
            else -> title.trim().split(Regex("\\s+")).take(2).joinToString(" ") { it.take(5).uppercase(Locale.ROOT) }
        }
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(fgHex)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            textSize = if (label.length <= 5) fs * 0.31f else fs * 0.19f
        }
        val y = fs * 0.54f - (tp.descent() + tp.ascent()) / 2f
        c.drawText(label, fs * 0.5f, y, tp)

        val out = ByteArrayOutputStream()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, out)
        } else {
            @Suppress("DEPRECATION")
            bmp.compress(Bitmap.CompressFormat.WEBP, 80, out)
        }
        val bytes = out.toByteArray()
        cache.put(key, bytes)
        return bytes
    }
}

// ============================================================================
// FORWARDING PLAYER DLA KIEROWNICY ANDROID AUTO ORAZ 1x KLIK GALAXY BUDS+
// ============================================================================

@OptIn(UnstableApi::class)
class MajsterAutoForwardingPlayer(
    private val ctx: Context,
    delegate: ExoPlayer,
    private val sessionProvider: () -> MediaLibraryService.MediaLibrarySession?
) : ForwardingPlayer(delegate) {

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

    override fun play() {
        if (shouldInterceptBtTap()) {
            JoiAssistant.triggerHeadsetTouchListen(ctx)
            return
        }
        super.play()
    }

    override fun pause() {
        if (shouldInterceptBtTap()) {
            JoiAssistant.triggerHeadsetTouchListen(ctx)
            return
        }
        super.pause()
    }

    override fun seekToNext() {
        if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(ctx, 30_000L)
        else RadioCommander.nextStation(ctx)
    }

    override fun seekToNextMediaItem() = seekToNext()

    override fun seekToPrevious() {
        if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(ctx, -15_000L)
        else RadioCommander.prevStation(ctx)
    }

    override fun seekToPreviousMediaItem() = seekToPrevious()

    private fun shouldInterceptBtTap(): Boolean {
        if (isCarUiMode(ctx)) return false
        val callerPkg = sessionProvider()?.controllerForCurrentRequest?.packageName.orEmpty()
        if (callerPkg == ctx.packageName ||
            callerPkg.contains("systemui", ignoreCase = true) ||
            callerPkg.contains("gearhead", ignoreCase = true) ||
            callerPkg.contains("car", ignoreCase = true)
        ) return false
        if (!callerPkg.contains("bluetooth", ignoreCase = true)) return false
        return hasBluetoothHeadsetConnected(ctx)
    }
}

// ============================================================================
// RADIO COMMANDER (Z PEŁNYM MOSTKIEM DLA JOIASSISTANT I MEDIA3)
// ============================================================================

class ProgressTickDispatcher {
    var listener: ((Long, Long) -> Unit)? = null

    operator fun invoke() {
        val p = RadioCommander.player ?: return
        listener?.invoke(p.currentPosition, max(0L, p.duration))
    }

    operator fun invoke(posMs: Long) {
        val dur = max(0L, RadioCommander.player?.duration ?: 0L)
        listener?.invoke(posMs, dur)
    }

    operator fun invoke(posMs: Long, durMs: Long) {
        listener?.invoke(posMs, durMs)
    }
}

object RadioCommander {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgPool = Executors.newFixedThreadPool(3)

    @Volatile
    var appContext: Context? = null

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    var player: ExoPlayer? = null
        private set

    var isPodcastMode: Boolean = false
    var currentPresetIndex: Int = 0
    var currentPodcastPreset: PodcastPreset? = null
    var currentEpisode: EpisodeItem? = null

    var currentEpisodeItem: EpisodeItem?
        get() = currentEpisode
        set(value) {
            currentEpisode = value
        }

    val currentRadioPreset: RadioPreset?
        get() = Catalog.radios.getOrNull(currentPresetIndex)

    var currentStationTitle: String = ""
    var currentStationSubtitle: String = ""
    var currentStreamUrl: String = ""
    var currentArtworkUrl: String = ""

    var channelTitle: String
        get() = currentStationTitle
        set(value) {
            currentStationTitle = value
        }

    var currentStatusMessage: String = ""
    var statusListener: ((String) -> Unit)? = null
    val onProgressTick: ProgressTickDispatcher = ProgressTickDispatcher()

    private var wasPlayingBeforeBtVoice: Boolean = false
    private var waitingForNetworkRecovery: Boolean = false
    private var networkCallbackRegistered: Boolean = false

    val isPlaying: Boolean
        get() = player?.isPlaying == true

    fun updateStatus(message: String) {
        currentStatusMessage = message
        mainHandler.post {
            statusListener?.invoke(message)
            appContext?.let { ctx ->
                try {
                    ctx.sendBroadcast(
                        Intent("pl.majsterradio.JOI_STATUS")
                            .setPackage(ctx.packageName)
                            .putExtra("text", message)
                    )
                } catch (_: Throwable) {}
            }
        }
    }

    fun updateStatus(message: String, detail: String) {
        updateStatus(if (detail.isBlank()) message else "$message • $detail")
    }

    fun updateStatus(message: String, isError: Boolean) {
        updateStatus(message)
    }

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
        ensurePlayer(ctx)
    }

    @OptIn(UnstableApi::class)
    fun ensurePlayer(ctx: Context): ExoPlayer {
        val appCtx = ctx.applicationContext
        appContext = appCtx
        player?.let { return it }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 180_000, 2_000, 4_500)
            .build()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("MajsterRadio/2.4")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(10_000)

        val exo = ExoPlayer.Builder(appCtx)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(appCtx).setDataSourceFactory(httpFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (!hasActiveNetwork(appCtx)) {
                    saveCurrentPodcastBookmark(appCtx)
                    waitingForNetworkRecovery = true
                    updateStatus("Brak zasięgu — wznowię automatycznie po powrocie sieci...")
                }
            }
        })

        registerForestNetworkRecovery(appCtx)
        startPodcastProgressAutosave(appCtx)
        player = exo
        return exo
    }

    private fun registerForestNetworkRecovery(appCtx: Context) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!waitingForNetworkRecovery) return
                    waitingForNetworkRecovery = false
                    mainHandler.postDelayed({
                        val p = player ?: return@postDelayed
                        if (isPodcastMode) {
                            val ep = currentEpisode
                            if (ep != null) {
                                val pos = PodcastHistoryStore.getSavedPositionMs(appCtx, ep.guid)
                                playDirectStream(appCtx, ep.title, currentStationTitle, ep.audioUrl, currentArtworkUrl, true, pos, ep.guid, ep.description)
                            }
                        } else if (currentStreamUrl.isNotBlank()) {
                            playDirectStream(appCtx, currentStationTitle, currentStationSubtitle, currentStreamUrl, currentArtworkUrl, false)
                        } else {
                            p.prepare()
                            p.play()
                        }
                    }, 900L)
                }
            })
        } catch (_: Throwable) {}
    }

    private fun startPodcastProgressAutosave(appCtx: Context) {
        val tick = object : Runnable {
            override fun run() {
                val p = player
                if (isPodcastMode && p?.isPlaying == true) {
                    saveCurrentPodcastBookmark(appCtx)
                    onProgressTick(p.currentPosition, max(0L, p.duration))
                }
                mainHandler.postDelayed(this, 6_000L)
            }
        }
        mainHandler.postDelayed(tick, 6_000L)
    }

    fun saveCurrentPodcastBookmark(ctx: Context? = appContext) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        val p = player ?: return
        val ep = currentEpisode ?: return
        if (!isPodcastMode) return
        PodcastHistoryStore.saveProgress(
            ctx = appCtx,
            key = ep.guid.ifBlank { ep.audioUrl },
            title = ep.title,
            podcastName = currentPodcastPreset?.name ?: currentStationTitle,
            audioUrl = ep.audioUrl,
            posMs = p.currentPosition,
            durMs = max(0L, p.duration),
            artworkUrl = ep.artworkUrl.ifBlank { currentArtworkUrl },
            shortDesc = ep.shortDescription
        )
    }

    fun setAudioDucked(ducked: Boolean) {
        mainHandler.post { player?.volume = if (ducked) 0.14f else 1.0f }
    }

    fun duckAudio(ducked: Boolean) = setAudioDucked(ducked)

    fun notifyBtVoiceSessionStarting(ctx: Context? = appContext) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        mainHandler.post {
            val p = ensurePlayer(appCtx)
            wasPlayingBeforeBtVoice = p.isPlaying
            if (p.isPlaying) {
                saveCurrentPodcastBookmark(appCtx)
                p.pause()
            }
        }
    }

    @OptIn(UnstableApi::class)
    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context? = appContext, shouldResumePlayback: Boolean = true) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        mainHandler.postDelayed({
            val p = player ?: return@postDelayed
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            try { am.mode = AudioManager.MODE_NORMAL } catch (_: Throwable) {}
            val a2dp = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            if (a2dp != null) {
                try { p.setPreferredAudioDevice(a2dp) } catch (_: Throwable) {}
            } else {
                try { p.setPreferredAudioDevice(null) } catch (_: Throwable) {}
            }
            p.volume = 1.0f
            if (shouldResumePlayback && (wasPlayingBeforeBtVoice || p.isPlaying)) {
                p.pause()
                mainHandler.postDelayed({ p.play() }, 120L)
            }
            wasPlayingBeforeBtVoice = false
        }, 520L)
    }

    @OptIn(UnstableApi::class)
    fun playDirectStream(
        ctx: Context,
        title: String,
        subtitle: String,
        url: String,
        artworkUrl: String = "",
        isPodcast: Boolean = false,
        startPosMs: Long = 0L,
        episodeGuid: String = "",
        fullDesc: String = ""
    ) {
        val appCtx = ctx.applicationContext
        appContext = appCtx
        mainHandler.post {
            try { appCtx.startService(Intent(appCtx, PlaybackService::class.java)) } catch (_: Throwable) {}
            val p = ensurePlayer(appCtx)
            isPodcastMode = isPodcast
            currentStationTitle = if (isPodcast) subtitle.ifBlank { title } else title
            currentStationSubtitle = subtitle
            currentStreamUrl = url
            currentArtworkUrl = artworkUrl

            if (!isPodcast) {
                p.playbackParameters = PlaybackParameters(1.0f)
                FavoritesAndRecentsStore.recordRecentRadio(appCtx, title, subtitle, url, artworkUrl)
            }

            val extras = Bundle().apply {
                if (fullDesc.isNotBlank()) putString("full_description", fullDesc)
            }
            val mdBuilder = MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setArtist(subtitle)
                .setStation(if (isPodcast) subtitle else title)
                .setDescription(fullDesc.take(400))
                .setExtras(extras)
                .setArtworkData(CarArtGenerator.getBrandCoverBytes(if (isPodcast) subtitle.ifBlank { title } else title, isPodcast), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            if (artworkUrl.startsWith("http", ignoreCase = true)) {
                mdBuilder.setArtworkUri(Uri.parse(artworkUrl))
            }

            val item = MediaItem.Builder()
                .setMediaId(if (isPodcast) "pod_ep:${episodeGuid.ifBlank { url }}" else "radio_url:$url")
                .setUri(url)
                .setMediaMetadata(mdBuilder.build())
                .build()

            if (isPodcast && startPosMs > 3_000L) p.setMediaItem(item, startPosMs)
            else p.setMediaItem(item)
            p.prepare()
            p.play()
        }
    }

    fun playRadioPreset(ctx: Context, preset: RadioPreset, speakConfirm: Boolean = false) {
        appContext = ctx.applicationContext
        val idx = Catalog.radios.indexOfFirst { it.name.equals(preset.name, ignoreCase = true) }
        if (idx >= 0) currentPresetIndex = idx
        val direct = preset.directUrls.firstOrNull()
        if (!direct.isNullOrBlank()) {
            playDirectStream(ctx, preset.name, preset.subtitle, direct, preset.artworkUrl, false)
        } else {
            bgPool.execute { searchAndPlayOnlineRadio(ctx, preset.searchQuery.ifBlank { preset.name }, speakConfirm) }
        }
    }

    fun playRadioPreset(preset: RadioPreset, speakConfirm: Boolean = false) {
        val appCtx = appContext ?: return
        playRadioPreset(appCtx, preset, speakConfirm)
    }

    fun playPreset(ctx: Context, index: Int, speakConfirm: Boolean = false) {
        val r = Catalog.radios.getOrNull(index.coerceIn(0, Catalog.radios.lastIndex)) ?: return
        playRadioPreset(ctx, r, speakConfirm)
    }

    fun playPreset(index: Int, speakConfirm: Boolean = false) {
        val appCtx = appContext ?: return
        playPreset(appCtx, index, speakConfirm)
    }

    fun searchAndPlayOnlineRadio(ctx: Context, query: String, speakConfirm: Boolean = false): Boolean {
        appContext = ctx.applicationContext
        val results = OnlineCatalogRepository.searchRadiosOnline(query)
        val best = results.firstOrNull() ?: return false
        val u = best.directUrls.firstOrNull() ?: return false
        playDirectStream(ctx, best.name, best.subtitle, u, best.artworkUrl, false)
        return true
    }

    fun searchAndPlayOnlineRadio(query: String, speakConfirm: Boolean = false): Boolean {
        val appCtx = appContext ?: return false
        return searchAndPlayOnlineRadio(appCtx, query, speakConfirm)
    }

    fun fetchPodcastEpisodesList(preset: PodcastPreset, maxItems: Int = 80): List<EpisodeItem> {
        return OnlineCatalogRepository.fetchEpisodes(preset, maxItems)
    }

    fun fetchPodcastEpisodesList(ctx: Context, preset: PodcastPreset, maxItems: Int = 80): List<EpisodeItem> {
        appContext = ctx.applicationContext
        return OnlineCatalogRepository.fetchEpisodes(preset, maxItems)
    }

    fun fetchPodcastEpisodesList(rssUrl: String, podcastName: String = "", maxItems: Int = 80): List<EpisodeItem> {
        return OnlineCatalogRepository.fetchEpisodesFromUrl(rssUrl, podcastName, "", maxItems)
    }

    fun playPodcastLatest(
        ctx: Context,
        preset: PodcastPreset,
        autoResume: Boolean = true,
        speakConfirm: Boolean = false
    ) {
        playPodcast(ctx, preset, 0, autoResume = autoResume, speakConfirm = speakConfirm)
    }

    fun playPodcastLatest(
        preset: PodcastPreset,
        autoResume: Boolean = true,
        speakConfirm: Boolean = false
    ) {
        val appCtx = appContext ?: return
        playPodcast(appCtx, preset, 0, autoResume = autoResume, speakConfirm = speakConfirm)
    }

    fun playPodcast(
        ctx: Context,
        preset: PodcastPreset,
        episodeIndex: Int = 0,
        autoResume: Boolean = true,
        speakConfirm: Boolean = false
    ) {
        val appCtx = ctx.applicationContext
        appContext = appCtx
        bgPool.execute {
            val eps = OnlineCatalogRepository.fetchEpisodes(preset, 40)
            val chosen = eps.getOrNull(episodeIndex.coerceAtLeast(0)) ?: eps.firstOrNull() ?: return@execute
            playPodcastEpisode(appCtx, preset, chosen, autoResume = autoResume, speakConfirm = speakConfirm)
        }
    }

    fun playPodcast(
        preset: PodcastPreset,
        episodeIndex: Int = 0,
        autoResume: Boolean = true,
        speakConfirm: Boolean = false
    ) {
        val appCtx = appContext ?: return
        playPodcast(appCtx, preset, episodeIndex, autoResume = autoResume, speakConfirm = speakConfirm)
    }

    fun playPodcastEpisode(
        ctx: Context,
        preset: PodcastPreset,
        ep: EpisodeItem,
        autoResume: Boolean = true,
        speakConfirm: Boolean = false
    ) {
        val appCtx = ctx.applicationContext
        appContext = appCtx
        currentPodcastPreset = preset
        currentEpisode = ep
        val savedPos = if (autoResume) PodcastHistoryStore.getSavedPositionMs(appCtx, ep.guid.ifBlank { ep.audioUrl }) else 0L
        playDirectStream(
            ctx = appCtx,
            title = ep.title,
            subtitle = preset.name,
            url = ep.audioUrl,
            artworkUrl = ep.artworkUrl.ifBlank { preset.artworkUrl },
            isPodcast = true,
            startPosMs = savedPos,
            episodeGuid = ep.guid,
            fullDesc = ep.description.ifBlank { ep.shortDescription }
        )
    }

    fun playPodcastEpisode(
        preset: PodcastPreset,
        ep: EpisodeItem,
        autoResume: Boolean = true,
        speakConfirm: Boolean = false
    ) {
        val appCtx = appContext ?: return
        playPodcastEpisode(appCtx, preset, ep, autoResume = autoResume, speakConfirm = speakConfirm)
    }

    fun playPodcastEpisode(
        ep: EpisodeItem,
        autoResume: Boolean = true,
        speakConfirm: Boolean = false
    ) {
        val appCtx = appContext ?: return
        val preset = currentPodcastPreset ?: Catalog.podcasts.firstOrNull {
            it.name.equals(ep.podcastName, ignoreCase = true)
        } ?: PodcastPreset(name = ep.podcastName.ifBlank { "Podcast" }, artworkUrl = ep.artworkUrl)
        playPodcastEpisode(appCtx, preset, ep, autoResume = autoResume, speakConfirm = speakConfirm)
    }

    fun resumeLastPodcast(ctx: Context? = appContext, speakConfirm: Boolean = false): Boolean {
        val appCtx = ctx?.applicationContext ?: appContext ?: return false
        val last = PodcastHistoryStore.getLastSaved(appCtx) ?: return false
        val preset = PodcastPreset(name = last.podcastName, artworkUrl = last.artworkUrl)
        val ep = EpisodeItem(
            title = last.episodeTitle,
            audioUrl = last.audioUrl,
            podcastName = last.podcastName,
            shortDescription = last.shortDesc,
            description = last.shortDesc,
            artworkUrl = last.artworkUrl,
            guid = last.episodeKey
        )
        playPodcastEpisode(appCtx, preset, ep, autoResume = true, speakConfirm = speakConfirm)
        return true
    }

    fun applyJoiDecision(ctx: Context, decision: Any?, speakConfirm: Boolean = false): Boolean {
        if (decision == null) return false
        val appCtx = ctx.applicationContext
        appContext = appCtx
        if (decision is String) {
            return applyRawTextCommand(appCtx, decision, speakConfirm)
        }
        return try {
            val cls = decision.javaClass
            fun strField(vararg names: String): String {
                for (n in names) {
                    val m = cls.methods.firstOrNull { it.name.equals("get$n", ignoreCase = true) && it.parameterCount == 0 }
                    val v = m?.invoke(decision)?.toString().orEmpty()
                    if (v.isNotBlank()) return v
                }
                return ""
            }
            fun longField(vararg names: String): Long {
                for (n in names) {
                    val m = cls.methods.firstOrNull { it.name.equals("get$n", ignoreCase = true) && it.parameterCount == 0 }
                    val v = m?.invoke(decision)
                    if (v is Number) return v.toLong()
                }
                return 0L
            }
            val kind = strField("Action", "Type", "Intent", "Kind").uppercase(Locale.ROOT)
            val query = strField("Query", "Target", "Station", "Podcast", "Text")
            val deltaMs = longField("DeltaMs", "SeekDeltaMs", "OffsetMs")
            val posMs = longField("PositionMs", "SeekToMs", "TargetMs")

            when {
                kind.contains("PAUSE") || kind.contains("STOP") -> { pause(appCtx); true }
                kind.contains("RESUME") || (kind.contains("PLAY") && query.isBlank()) -> { resume(appCtx); true }
                kind.contains("NEXT") -> { nextStation(appCtx); true }
                kind.contains("PREV") -> { prevStation(appCtx); true }
                kind.contains("SEEK_REL") || deltaMs != 0L -> { seekRelativeMs(appCtx, deltaMs); true }
                kind.contains("SEEK") && posMs > 0L -> { seekToMs(appCtx, posMs); true }
                query.isNotBlank() -> applyRawTextCommand(appCtx, query, speakConfirm)
                else -> applyRawTextCommand(appCtx, decision.toString(), speakConfirm)
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun applyJoiDecision(decision: Any?, speakConfirm: Boolean = false): Boolean {
        val appCtx = appContext ?: return false
        return applyJoiDecision(appCtx, decision, speakConfirm)
    }

    private fun applyRawTextCommand(ctx: Context, raw: String, speakConfirm: Boolean): Boolean {
        val norm = normalizePl(raw)
        if (norm.isBlank()) return false
        when {
            norm.contains("pauza") || norm.contains("zatrzymaj") || norm == "stop" -> { pause(ctx); return true }
            norm.contains("wznow") || (norm.contains("graj") && norm.length <= 6) -> { resume(ctx); return true }
            norm.contains("nastepn") || norm.contains("kolejn") -> { nextStation(ctx); return true }
            norm.contains("poprzedn") -> { prevStation(ctx); return true }
        }
        val podMatch = Catalog.podcasts.firstOrNull { p ->
            norm.contains(normalizePl(p.name)) || p.keywords.any { norm.contains(normalizePl(it)) }
        }
        if (podMatch != null || norm.contains("podcast") || norm.contains("odcinek")) {
            if (podMatch != null) {
                playPodcast(ctx, podMatch, 0, autoResume = true, speakConfirm = speakConfirm)
                return true
            }
            val cleanQ = raw.replace(Regex("(?i)podcast|odcinek|włącz|puść"), "").trim()
            if (cleanQ.length >= 2) {
                bgPool.execute {
                    val found = OnlineCatalogRepository.searchPodcastsOnline(cleanQ).firstOrNull()
                    if (found != null) playPodcast(ctx, found, 0, autoResume = true, speakConfirm = speakConfirm)
                }
                return true
            }
        }
        val radioMatch = Catalog.radios.firstOrNull { r ->
            norm.contains(normalizePl(r.name)) || r.keywords.any { norm.contains(normalizePl(it)) }
        }
        if (radioMatch != null) {
            playRadioPreset(ctx, radioMatch, speakConfirm = speakConfirm)
            return true
        }
        bgPool.execute { searchAndPlayOnlineRadio(ctx, raw, speakConfirm) }
        return true
    }

    fun togglePlayPause(ctx: Context? = appContext) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        mainHandler.post {
            val p = ensurePlayer(appCtx)
            if (p.isPlaying) {
                saveCurrentPodcastBookmark(appCtx)
                p.pause()
            } else {
                if (p.playbackState == Player.STATE_IDLE && p.mediaItemCount == 0) {
                    playRadioPreset(appCtx, Catalog.radios.get(0))
                } else {
                    p.prepare()
                    p.play()
                }
            }
        }
    }

    fun pause(ctx: Context? = appContext) {
        mainHandler.post {
            if (ctx != null) saveCurrentPodcastBookmark(ctx)
            player?.pause()
        }
    }

    fun resume(ctx: Context? = appContext) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        mainHandler.post {
            val p = ensurePlayer(appCtx)
            if (p.mediaItemCount == 0) playRadioPreset(appCtx, Catalog.radios.get(0))
            else {
                if (p.playbackState == Player.STATE_IDLE) p.prepare()
                p.play()
            }
        }
    }

    fun play(ctx: Context? = appContext) = resume(ctx)

    fun stop(ctx: Context? = appContext) = pause(ctx)

    fun nextStation(ctx: Context? = appContext) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        val list = FavoritesAndRecentsStore.getFavoriteRadios(appCtx).ifEmpty { Catalog.radios }
        currentPresetIndex = (currentPresetIndex + 1) % list.size
        playRadioPreset(appCtx, list.get(currentPresetIndex))
    }

    fun prevStation(ctx: Context? = appContext) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        val list = FavoritesAndRecentsStore.getFavoriteRadios(appCtx).ifEmpty { Catalog.radios }
        currentPresetIndex = if (currentPresetIndex - 1 < 0) list.size - 1 else currentPresetIndex - 1
        playRadioPreset(appCtx, list.get(currentPresetIndex))
    }

    fun seekRelativeMs(ctx: Context? = appContext, deltaMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            val dur = p.duration
            val target = (p.currentPosition + deltaMs).coerceAtLeast(0L)
            p.seekTo(if (dur > 0L) min(dur, target) else target)
            if (ctx != null) saveCurrentPodcastBookmark(ctx)
            onProgressTick(p.currentPosition, max(0L, dur))
        }
    }

    fun seekRelativeMs(deltaMs: Long) = seekRelativeMs(appContext, deltaMs)

    fun seekToMs(ctx: Context? = appContext, posMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            p.seekTo(max(0L, posMs))
            if (ctx != null) saveCurrentPodcastBookmark(ctx)
            onProgressTick(p.currentPosition, max(0L, p.duration))
        }
    }

    fun seekToMs(posMs: Long) = seekToMs(appContext, posMs)

    fun setPlaybackSpeed(speed: Float) {
        mainHandler.post { player?.playbackParameters = PlaybackParameters(speed.coerceIn(0.6f, 2.5f)) }
    }

    fun setVolumePercent(percent: Int, ctx: Context? = appContext) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = ((percent.coerceIn(0, 100) / 100.0) * maxVol).toInt().coerceIn(0, maxVol)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
    }

    private fun hasActiveNetwork(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }
}

// ============================================================================
// USŁUGA ANDROID AUTO I MEDIA3 (ULUBIONE / OSTATNIO / RADIO / PODCASTY + LUPKA)
// ============================================================================

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {

    private var mediaLibrarySession: MediaLibrarySession? = null
    private val servicePool = Executors.newFixedThreadPool(4)
    private val itemRegistry = ConcurrentHashMap<String, PlayTarget>()
    private val podRegistry = ConcurrentHashMap<String, PodcastPreset>()
    private val searchResultsCache = ConcurrentHashMap<String, List<MediaItem>>()

    private data class PlayTarget(
        val title: String,
        val subtitle: String,
        val streamUrl: String,
        val artworkUrl: String,
        val isPodcast: Boolean,
        val guid: String = "",
        val fullDesc: String = ""
    )

    companion object {
        private const val ROOT_ID = "ROOT"
        private const val TAB_FAV_RADIOS = "TAB_FAV_RADIOS"
        private const val TAB_REC_RADIOS = "TAB_REC_RADIOS"
        private const val TAB_ALL_RADIOS = "TAB_ALL_RADIOS"
        private const val TAB_PODCASTS = "TAB_PODCASTS"

        private const val POD_FAV = "POD_FAV"
        private const val POD_REC = "POD_REC"
        private const val POD_CAT = "POD_CAT"

        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val EXTRA_BROWSE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val EXTRA_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val EXTRA_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val STYLE_LIST = 1
        private const val STYLE_GRID = 2
    }

    override fun onCreate() {
        super.onCreate()
        RadioCommander.appContext = applicationContext
        FavoritesAndRecentsStore.ensureSeeded(this)
        val exo = RadioCommander.ensurePlayer(this)
        val forwarding = MajsterAutoForwardingPlayer(this, exo) { mediaLibrarySession }
        val openAppPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val favButton = CommandButton.Builder()
            .setDisplayName("Ulubione")
            .setIconResId(android.R.drawable.btn_star_big_on)
            .setSessionCommand(SessionCommand("ACTION_TOGGLE_FAVORITE", Bundle.EMPTY))
            .build()

        mediaLibrarySession = MediaLibrarySession.Builder(this, forwarding, LibraryCallback())
            .setSessionActivity(openAppPi)
            .setCustomLayout(ImmutableList.of(favButton))
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaLibrarySession

    override fun onDestroy() {
        mediaLibrarySession?.release()
        mediaLibrarySession = null
        super.onDestroy()
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val base = super.onConnect(session, controller)
            val cmds = base.availableSessionCommands.buildUpon()
                .add(SessionCommand("ACTION_TOGGLE_FAVORITE", Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(cmds)
                .setAvailablePlayerCommands(base.availablePlayerCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == "ACTION_TOGGLE_FAVORITE") {
                if (RadioCommander.isPodcastMode) {
                    val pod = RadioCommander.currentPodcastPreset ?: PodcastPreset(
                        name = RadioCommander.currentStationTitle.ifBlank { "Podcast" },
                        subtitle = RadioCommander.currentStationSubtitle,
                        artworkUrl = RadioCommander.currentArtworkUrl
                    )
                    FavoritesAndRecentsStore.toggleFavoritePodcast(this@PlaybackService, pod)
                    mediaLibrarySession?.notifyChildrenChanged(POD_FAV, 50, null)
                } else if (RadioCommander.currentStationTitle.isNotBlank()) {
                    FavoritesAndRecentsStore.toggleFavoriteRadio(
                        this@PlaybackService,
                        RadioCommander.currentStationTitle,
                        RadioCommander.currentStationSubtitle,
                        RadioCommander.currentStreamUrl,
                        RadioCommander.currentArtworkUrl
                    )
                    mediaLibrarySession?.notifyChildrenChanged(TAB_FAV_RADIOS, 50, null)
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent
        ): Boolean {
            val ev: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
            }
            if (ev != null && !isCarUiMode(this@PlaybackService) && hasBluetoothHeadsetConnected(this@PlaybackService)) {
                val code = ev.keyCode
                if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    code == KeyEvent.KEYCODE_MEDIA_PLAY ||
                    code == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                    code == KeyEvent.KEYCODE_HEADSETHOOK
                ) {
                    if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) {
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
                putBoolean(EXTRA_SEARCH_SUPPORTED, true)
                putBoolean(EXTRA_BROWSE_SUPPORTED, true)
                putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST)
                putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
            }
            val root = MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("MajsterRadio")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .build()
                )
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(root, LibraryParams.Builder().setExtras(extras).build()))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val fut = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            servicePool.execute {
                try {
                    val items: List<MediaItem> = when (parentId) {
                        ROOT_ID -> listOf(
                            buildFolderItem(TAB_FAV_RADIOS, "Ulubione", "Ulubione radia", "FAV", STYLE_GRID),
                            buildFolderItem(TAB_REC_RADIOS, "Ostatnio", "Ostatnio słuchane radia", "REC", STYLE_LIST),
                            buildFolderItem(TAB_ALL_RADIOS, "Radio", "Katalog polskich stacji", "RADIO", STYLE_LIST),
                            buildFolderItem(TAB_PODCASTS, "Podcasty", "Ulubione, Ostatnio i Katalog", "POD", STYLE_LIST)
                        )
                        TAB_FAV_RADIOS -> FavoritesAndRecentsStore.getFavoriteRadios(this@PlaybackService).map { buildRadioItem(it) }
                        TAB_REC_RADIOS -> FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService).map { buildRadioItem(it) }
                        TAB_ALL_RADIOS -> OnlineCatalogRepository.radioCategories.map {
                            buildFolderItem(it.id, it.title, "Stacje radiowe HD", "RADIO", STYLE_LIST)
                        }
                        TAB_PODCASTS -> listOf(
                            buildFolderItem(POD_FAV, "Ulubione", "Ulubione podcasty", "FAV", STYLE_GRID),
                            buildFolderItem(POD_REC, "Ostatnio", "Wznów słuchane odcinki", "REC", STYLE_LIST),
                            buildFolderItem(POD_CAT, "Katalog", "Top Polska i kategorie", "CAT", STYLE_LIST)
                        )
                        POD_FAV -> FavoritesAndRecentsStore.getFavoritePodcasts(this@PlaybackService).map { buildPodcastFolder(it) }
                        POD_REC -> PodcastHistoryStore.getRecentList(this@PlaybackService).map { buildSavedEpisodeItem(it) }
                        POD_CAT -> OnlineCatalogRepository.podcastCategories.map {
                            buildFolderItem(it.id, it.title, "Polskie podcasty", "POD", STYLE_GRID)
                        }
                        else -> when {
                            parentId.startsWith("RCAT_") -> OnlineCatalogRepository.getRadiosForCategory(parentId).map { buildRadioItem(it) }
                            parentId.startsWith("PCAT_") -> OnlineCatalogRepository.getPodcastsForCategory(parentId).map { buildPodcastFolder(it) }
                            parentId.startsWith("PODSHOW:") -> {
                                val pod = podRegistry.get(parentId)
                                if (pod != null) OnlineCatalogRepository.fetchEpisodes(pod, 50).map { buildEpisodeItem(pod, it) }
                                else emptyList()
                            }
                            else -> emptyList()
                        }
                    }
                    fut.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                } catch (_: Throwable) {
                    fut.set(LibraryResult.ofItemList(ImmutableList.of(), params))
                }
            }
            return fut
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            val fut = SettableFuture.create<LibraryResult<Void>>()
            servicePool.execute {
                val q = query.trim()
                val found = ArrayList<MediaItem>()
                if (q.length >= 2) {
                    val norm = normalizePl(q)
                    Catalog.radios.filter { normalizePl(it.name).contains(norm) }.forEach { found.add(buildRadioItem(it)) }
                    OnlineCatalogRepository.searchRadiosOnline(q).take(18).forEach { found.add(buildRadioItem(it)) }
                    OnlineCatalogRepository.searchPodcastsOnline(q).take(18).forEach { found.add(buildPodcastFolder(it)) }
                }
                searchResultsCache.put(q, found)
                session.notifySearchResultChanged(browser, q, found.size, params)
                fut.set(LibraryResult.ofVoid(params))
            }
            return fut
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val list = searchResultsCache.get(query.trim()).orEmpty()
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(list), params))
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val fut = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            servicePool.execute {
                val resolved = ArrayList<MediaItem>()
                var resumePos = max(0L, startPositionMs)
                for (raw in mediaItems) {
                    val target = itemRegistry.get(raw.mediaId)
                    if (target != null) {
                        RadioCommander.isPodcastMode = target.isPodcast
                        RadioCommander.currentStationTitle = if (target.isPodcast) target.subtitle else target.title
                        RadioCommander.currentStationSubtitle = target.subtitle
                        RadioCommander.currentStreamUrl = target.streamUrl
                        RadioCommander.currentArtworkUrl = target.artworkUrl
                        if (target.isPodcast) {
                            RadioCommander.currentEpisode = EpisodeItem(
                                title = target.title,
                                audioUrl = target.streamUrl,
                                podcastName = target.subtitle,
                                description = target.fullDesc,
                                shortDescription = target.fullDesc.take(200),
                                artworkUrl = target.artworkUrl,
                                guid = target.guid
                            )
                            val saved = PodcastHistoryStore.getSavedPositionMs(this@PlaybackService, target.guid)
                            if (resumePos <= 0L && saved > 3_000L) resumePos = saved
                        } else {
                            FavoritesAndRecentsStore.recordRecentRadio(
                                this@PlaybackService, target.title, target.subtitle, target.streamUrl, target.artworkUrl
                            )
                        }
                        val extras = Bundle().apply {
                            if (target.fullDesc.isNotBlank()) putString("full_description", target.fullDesc)
                        }
                        val md = MediaMetadata.Builder()
                            .setTitle(target.title)
                            .setSubtitle(target.subtitle)
                            .setArtist(target.subtitle)
                            .setStation(if (target.isPodcast) target.subtitle else target.title)
                            .setDescription(target.fullDesc.take(400))
                            .setExtras(extras)
                            .setArtworkData(
                                CarArtGenerator.getBrandCoverBytes(if (target.isPodcast) target.subtitle else target.title, target.isPodcast),
                                MediaMetadata.PICTURE_TYPE_FRONT_COVER
                            )
                            .apply {
                                if (target.artworkUrl.startsWith("http", ignoreCase = true)) {
                                    setArtworkUri(Uri.parse(target.artworkUrl))
                                }
                            }
                            .build()
                        resolved.add(
                            MediaItem.Builder()
                                .setMediaId(raw.mediaId)
                                .setUri(target.streamUrl)
                                .setMediaMetadata(md)
                                .build()
                        )
                    } else if (raw.requestMetadata.mediaUri != null) {
                        resolved.add(raw.buildUpon().setUri(raw.requestMetadata.mediaUri).build())
                    }
                }
                if (resolved.isEmpty()) {
                    val def = Catalog.radios.get(0)
                    resolved.add(MediaItem.fromUri(def.directUrls.get(0)))
                }
                fut.set(MediaSession.MediaItemsWithStartPosition(resolved, 0, resumePos))
            }
            return fut
        }

        private fun buildFolderItem(id: String, title: String, subtitle: String, iconKind: String, playableStyle: Int): MediaItem {
            val ex = Bundle().apply {
                putInt(EXTRA_PLAYABLE_HINT, playableStyle)
                putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST)
            }
            val md = MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setArtworkData(CarArtGenerator.getTabIconPng(iconKind), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .setExtras(ex)
                .build()
            return MediaItem.Builder().setMediaId(id).setMediaMetadata(md).build()
        }

        private fun buildRadioItem(r: RadioPreset): MediaItem {
            val stream = r.directUrls.firstOrNull().orEmpty()
            val id = "RADIO_ITEM:${abs((r.name + stream).hashCode())}"
            if (stream.isNotBlank()) {
                itemRegistry.put(id, PlayTarget(r.name, r.subtitle, stream, r.artworkUrl, false))
            }
            val md = MediaMetadata.Builder()
                .setTitle(r.name)
                .setSubtitle(r.subtitle)
                .setArtist(r.subtitle)
                .setStation(r.name)
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setArtworkData(CarArtGenerator.getBrandCoverBytes(r.name, false), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .apply {
                    if (r.artworkUrl.startsWith("http", ignoreCase = true)) setArtworkUri(Uri.parse(r.artworkUrl))
                }
                .build()
            return MediaItem.Builder().setMediaId(id).setMediaMetadata(md).build()
        }

        private fun buildPodcastFolder(pod: PodcastPreset): MediaItem {
            val id = "PODSHOW:${abs(pod.name.hashCode())}"
            podRegistry.put(id, pod)
            val md = MediaMetadata.Builder()
                .setTitle(pod.name)
                .setSubtitle(pod.subtitle)
                .setArtist(pod.subtitle)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setArtworkData(CarArtGenerator.getBrandCoverBytes(pod.name, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .apply {
                    if (pod.artworkUrl.startsWith("http", ignoreCase = true)) setArtworkUri(Uri.parse(pod.artworkUrl))
                }
                .build()
            return MediaItem.Builder().setMediaId(id).setMediaMetadata(md).build()
        }

        private fun buildEpisodeItem(pod: PodcastPreset, ep: EpisodeItem): MediaItem {
            val id = "PODEP:${abs(ep.guid.hashCode())}"
            val art = ep.artworkUrl.ifBlank { pod.artworkUrl }
            val savedMs = PodcastHistoryStore.getSavedPositionMs(this@PlaybackService, ep.guid)
            val metaParts = ArrayList<String>()
            if (ep.pubDate.isNotBlank()) metaParts.add(ep.pubDate)
            if (ep.durationLabel.isNotBlank()) metaParts.add(ep.durationLabel)
            if (savedMs >= 15_000L) metaParts.add("↺ od ${savedMs / 60_000L} min")
            val metaLine = metaParts.joinToString(" • ").ifBlank { pod.name }

            itemRegistry.put(
                id,
                PlayTarget(ep.title, pod.name, ep.audioUrl, art, true, ep.guid, ep.description.ifBlank { ep.shortDescription })
            )
            val ex = Bundle().apply {
                putString("short_description", ep.shortDescription)
                putString("full_description", ep.description.ifBlank { ep.shortDescription })
            }
            val md = MediaMetadata.Builder()
                .setTitle(ep.title)
                .setSubtitle(metaLine)
                .setArtist(pod.name)
                .setAlbumTitle(pod.name)
                .setDescription(ep.shortDescription)
                .setExtras(ex)
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setArtworkData(CarArtGenerator.getBrandCoverBytes(pod.name, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .apply {
                    if (art.startsWith("http", ignoreCase = true)) setArtworkUri(Uri.parse(art))
                }
                .build()
            return MediaItem.Builder().setMediaId(id).setMediaMetadata(md).build()
        }

        private fun buildSavedEpisodeItem(s: SavedProgress): MediaItem {
            val id = "SAVEDEP:${abs(s.episodeKey.hashCode())}"
            val minAt = max(1L, s.positionMs / 60_000L)
            val sub = "${s.podcastName} • ↺ od $minAt min"
            itemRegistry.put(id, PlayTarget(s.episodeTitle, s.podcastName, s.audioUrl, s.artworkUrl, true, s.episodeKey, s.shortDesc))
            val ex = Bundle().apply {
                putString("short_description", s.shortDesc)
                putString("full_description", s.shortDesc)
            }
            val md = MediaMetadata.Builder()
                .setTitle(s.episodeTitle)
                .setSubtitle(sub)
                .setArtist(s.podcastName)
                .setDescription(s.shortDesc)
                .setExtras(ex)
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setArtworkData(CarArtGenerator.getBrandCoverBytes(s.podcastName, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .apply {
                    if (s.artworkUrl.startsWith("http", ignoreCase = true)) setArtworkUri(Uri.parse(s.artworkUrl))
                }
                .build()
            return MediaItem.Builder().setMediaId(id).setMediaMetadata(md).build()
        }
    }
}

// ============================================================================
// VOICE GUARD SERVICE — TŁO BEZ ZRYWANIA A2DP ZE SŁUCHAWEK BLUETOOTH
// ============================================================================

class VoiceGuardService : Service() {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    companion object {
        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var guardEnabled: Boolean = false

        fun start(ctx: Context) {
            guardEnabled = true
            ContextCompat.startForegroundService(ctx.applicationContext, Intent(ctx.applicationContext, VoiceGuardService::class.java))
        }

        fun stop(ctx: Context) {
            guardEnabled = false
            ctx.applicationContext.stopService(Intent(ctx.applicationContext, VoiceGuardService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        RadioCommander.appContext = applicationContext
        if (intent?.action == "STOP_VOICE_GUARD") {
            stopGuardCleanly()
            return START_NOT_STICKY
        }
        isRunning = true
        guardEnabled = true
        startForeground(2049, buildGuardNotification())
        getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("voice_guard_active", true).apply()
        sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(packageName))
        if (running.compareAndSet(false, true)) {
            worker = Thread { standbyLoop() }.apply { isDaemon = true; start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        guardEnabled = false
        running.set(false)
        worker?.interrupt()
        getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("voice_guard_active", false).apply()
        sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(packageName))
        super.onDestroy()
    }

    private fun stopGuardCleanly() {
        isRunning = false
        guardEnabled = false
        running.set(false)
        worker?.interrupt()
        getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("voice_guard_active", false).apply()
        sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(packageName))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun standbyLoop() {
        val sr = 16_000
        val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return
        val externalAudio = hasExternalHeadphonesConnected(this)
        val source = if (externalAudio) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_RECOGNITION
        var rec: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        try {
            rec = AudioRecord(source, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
            if (rec.state != AudioRecord.STATE_INITIALIZED) return
            if (!externalAudio && AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            }
            val buf = ShortArray(1024)
            rec.startRecording()
            var lastWakeMs = 0L
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    var sum = 0.0
                    for (i in 0 until n) {
                        val v = buf.get(i).toDouble()
                        sum += v * v
                    }
                    val rms = sqrt(sum / n)
                    val now = System.currentTimeMillis()
                    if (rms > 6200.0 && now - lastWakeMs > 6500L && !hasBluetoothHeadsetConnected(this)) {
                        lastWakeMs = now
                    }
                }
                Thread.sleep(45L)
            }
        } catch (_: Throwable) {
        } finally {
            try { aec?.release() } catch (_: Throwable) {}
            try { rec?.stop() } catch (_: Throwable) {}
            try { rec?.release() } catch (_: Throwable) {}
        }
    }

    private fun buildGuardNotification(): Notification {
        val chId = "majster_guard_ch"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(chId, "Joi Tło", NotificationManager.IMPORTANCE_LOW))
        }
        val stopPi = PendingIntent.getService(
            this, 9, Intent(this, VoiceGuardService::class.java).setAction("STOP_VOICE_GUARD"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, chId)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("MajsterRadio • Tryb Tła Aktywny")
            .setContentText("Czuwanie głosowe bez przerywania Bluetooth A2DP")
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Wyłącz", stopPi)
            .setOngoing(true)
            .build()
    }
}

// ============================================================================
// FUNKCJE POMOCNICZE (BEZ KONFLIKTÓW SYGNATUR JVM)
// ============================================================================

internal fun isCarUiMode(ctx: Context): Boolean {
    val um = ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager ?: return false
    return um.currentModeType == Configuration.UI_MODE_TYPE_CAR
}

internal fun hasBluetoothHeadsetConnected(ctx: Context): Boolean {
    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
    return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }
}

internal fun hasExternalHeadphonesConnected(ctx: Context): Boolean {
    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
    return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET
    }
}

internal fun normalizePl(input: String?): String {
    if (input.isNullOrBlank()) return ""
    val sb = StringBuilder(input.length)
    for (ch in input.lowercase(Locale.ROOT)) {
        sb.append(
            when (ch) {
                'ą' -> 'a'; 'ć' -> 'c'; 'ę' -> 'e'; 'ł' -> 'l'; 'ń' -> 'n'
                'ó' -> 'o'; 'ś' -> 's'; 'ź', 'ż' -> 'z'
                else -> ch
            }
        )
    }
    return sb.toString().trim()
}
