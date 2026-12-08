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
import java.io.InputStreamReader
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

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
    val artworkUrl: String = "",
    val appleId: String = ""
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
    val accentHex: String = "#38BDF8",
    val topLine: String = "",
    val botLine: String = "",
    val badgeBgStart: String = "#132334",
    val badgeBgEnd: String = "#0B141E",
    val updatedAt: Long = System.currentTimeMillis(),
    val episodeKey: String = audioUrl,
    val updatedAtMs: Long = updatedAt,
    val artworkUrl: String = "",
    val shortDesc: String = ""
)

object Catalog {
    val radios: List<RadioPreset> = listOf(
        RadioPreset("Radio ZET", "ZET", "ZET", "#E11D2E", "#FFFFFF", "Siła Muzyki • Polska", "#FF4D5E", "Radio ZET", listOf("https://zt02.cdn.eurozet.pl/zet-net.mp3", "https://n-22-12.dcs.redcdn.pl/sc/o2/Eurozet/live/audio.livx"), listOf("zet", "zetka", "radio zet")),
        RadioPreset("Radio Eska", "ESKA", "ESKA", "#F8FAFC", "#0066CC", "Hity na czasie", "#FF6B00", "Radio Eska", listOf("https://ic1.smcdn.pl/2380-1.mp3", "https://ic2.smcdn.pl/2380-1.mp3"), listOf("eska", "radio eska")),
        RadioPreset("Radio Złote Przeboje", "ZP", "ZP", "#6D12B8", "#FFFFFF", "Przeboje lat 80/90", "#FF3355", "Radio Zlote Przeboje", listOf("https://radiostream.pl/tuba9-1.mp3", "https://radiostream.pl/tuba8920-1.mp3"), listOf("zlote przeboje", "złote przeboje")),
        RadioPreset("Radio Plus", "PLUS", "PLUS", "#F5ECE6", "#D91E2A", "Przeboje z nutą nostalgii", "#D91E2A", "Radio Plus Warszawa", listOf("https://ic1.smcdn.pl/4000-1.mp3"), listOf("plus", "radio plus")),
        RadioPreset("VOX FM", "VOX", "VOX", "#0066FF", "#FFFFFF", "W rytmie hitów", "#FF3B9A", "VOX FM", listOf("https://ic1.smcdn.pl/3990-1.mp3"), listOf("vox", "vox fm")),
        RadioPreset("Meloradio", "MELO", "MELO", "#D4FF00", "#1E1B4B", "Łagodne przeboje", "#AEEA00", "Meloradio", listOf("https://ml01.cdn.eurozet.pl/MEL-net.mp3"), listOf("melo", "meloradio")),
        RadioPreset("Radio 357", "357", "357", "#1C1917", "#FF6B00", "Autorskie radio", "#FF6B00", "Radio 357", listOf("https://stream.rcs.revma.com/ye5kghkgcm0uv"), listOf("357", "radio 357")),
        RadioPreset("Radio Nowy Świat", "RNŚ", "RNS", "#0F172A", "#F43F5E", "Muzyka i publicystyka", "#F43F5E", "Radio Nowy Swiat", listOf("https://stream.rcs.revma.com/ypqt40u0x1zuv"), listOf("nowy swiat", "nowy świat", "rns")),
        RadioPreset("TOK FM", "TOK", "TOK", "#003B4F", "#FACC15", "Pierwsze Radio Informacyjne", "#FACC15", "TOK FM", listOf("https://radiostream.pl/tuba10-1.mp3"), listOf("tok", "tok fm")),
        RadioPreset("Antyradio", "ANTY", "ROCK", "#18181B", "#EF4444", "Najlepszy rock na świecie", "#EF4444", "Antyradio", listOf("https://an01.cdn.eurozet.pl/ant-waw.mp3"), listOf("antyradio", "anty"))
    )

    val podcasts: List<PodcastPreset> = listOf(
        PodcastPreset("Przemek Górczyk Podcast", "PRZEMEK", "GÓRCZYK", "#142416", "#0A130B", "#4ADE80", "Rozmowy z ekspertami", listOf("https://anchor.fm/s/1389535c/podcast/rss"), "Przemek Górczyk Podcast", listOf("gorczyk", "górczyk", "przemek"), appleId = "1570490820"),
        PodcastPreset("Astrofaza", "ASTRO", "FAZA", "#0F172A", "#060B16", "#38BDF8", "Kosmos i astrofizyka", emptyList(), "Astrofaza", listOf("astrofaza", "kosmos")),
        PodcastPreset("Radio Naukowe", "RADIO", "NAUKOWE", "#1E1B4B", "#0F0D26", "#A78BFA", "Popularyzacja nauki", emptyList(), "Radio Naukowe", listOf("radio naukowe", "naukowe")),
        PodcastPreset("Nauka. To Lubię", "NAUKA", "TO LUBIĘ", "#083344", "#041B24", "#22D3EE", "Dr Tomasz Rożek • Nauka", emptyList(), "Nauka To Lubię", listOf("nauka to lubie", "rozek", "rożek")),
        PodcastPreset("Dział Zagraniczny", "DZIAŁ", "ZAGRANICZNY", "#27170E", "#140B07", "#FB923C", "Reportaże ze świata", emptyList(), "Dział Zagraniczny", listOf("dzial zagraniczny", "dział zagraniczny")),
        PodcastPreset("Raport o stanie świata", "RAPORT", "ŚWIATA", "#1F2937", "#111827", "#F59E0B", "Dariusz Rosiak • Świat", emptyList(), "Raport o stanie świata Dariusz Rosiak", listOf("raport", "rosiak")),
        PodcastPreset("Na Wschód od Bliskiego Wschodu", "SZEWKO", "WSCHÓD", "#2A1215", "#14080A", "#F87171", "Dr Wojciech Szewko • Geopolityka", emptyList(), "Na wschód od Bliskiego Wschodu Szewko", listOf("szewko", "na wschod", "bliskiego wschodu")),
        PodcastPreset("Podcast Wojenne Historie", "WOJENNE", "HISTORIE", "#1C241B", "#0E130D", "#84CC16", "Historia wojskowości", emptyList(), "Podcast Wojenne Historie", listOf("wojenne historie")),
        PodcastPreset("Kryminatorium", "KRYMI", "NATORIUM", "#2B0F14", "#140709", "#EF4444", "Sprawy kryminalne", emptyList(), "Kryminatorium", listOf("kryminatorium")),
        PodcastPreset("Didaskalia", "DIDA", "SKALIA", "#172554", "#0B1120", "#60A5FA", "Patryk Słowik • Wywiady i świat", emptyList(), "Didaskalia Patryk Słowik", listOf("didaskalia")),
        PodcastPreset("Podkast amerykański", "PODKAST", "USA", "#1E1B4B", "#090D16", "#F43F5E", "Łukasz Pawłowski i Piotr Tarczyński", emptyList(), "Podkast amerykański", listOf("amerykanski", "podkast amerykanski")),
        PodcastPreset("Imponderabilia", "IMPONDE", "RABILIA", "#1E293B", "#0F172A", "#FBBF24", "Karol Paciorek • Rozmowy", emptyList(), "Imponderabilia Karol Paciorek", listOf("imponderabilia", "paciorek"))
    )
}

object PodcastHistoryStore {
    private const val PREFS = "majster_pod_history_v2"

    fun save(ctx: Context?, item: SavedProgress) {
        val appCtx = ctx?.applicationContext ?: RadioCommander.appContext ?: return
        saveProgress(appCtx, item.episodeKey.ifBlank { item.audioUrl }, item.episodeTitle, item.podcastName, item.audioUrl, item.positionMs, item.durationMs, item.artworkUrl, item.shortDesc, item.accentHex)
    }

    fun save(item: SavedProgress) = save(RadioCommander.appContext, item)

    fun save(ctx: Context?, podcastName: String, episodeTitle: String, audioUrl: String, positionMs: Long, durationMs: Long = 0L) {
        val appCtx = ctx?.applicationContext ?: RadioCommander.appContext ?: return
        saveProgress(appCtx, audioUrl, episodeTitle, podcastName, audioUrl, positionMs, durationMs)
    }

    fun saveProgress(ctx: Context, key: String, title: String, podcastName: String, audioUrl: String, posMs: Long, durMs: Long, artworkUrl: String = "", shortDesc: String = "", accentHex: String = "#38BDF8") {
        if (posMs < 5_000L) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try { JSONArray(prefs.getString("items", "[]") ?: "[]") } catch (_: Throwable) { JSONArray() }
        val next = JSONArray()
        next.put(JSONObject().apply {
            put("k", key); put("t", title); put("p", podcastName); put("u", audioUrl)
            put("pos", posMs); put("dur", max(durMs, posMs)); put("ts", System.currentTimeMillis())
            put("art", artworkUrl); put("desc", shortDesc); put("acc", accentHex)
        })
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("k") != key && o.optString("u") != audioUrl && next.length() < 35) next.put(o)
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

    fun getLastSaved(ctx: Context? = RadioCommander.appContext): SavedProgress? = ctx?.let { getRecentList(it).firstOrNull() }

    fun getRecentList(ctx: Context): List<SavedProgress> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try { JSONArray(prefs.getString("items", "[]") ?: "[]") } catch (_: Throwable) { return emptyList() }
        val out = ArrayList<SavedProgress>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ts = o.optLong("ts", 0L); val audio = o.optString("u")
            out.add(SavedProgress(
                podcastName = o.optString("p"), episodeTitle = o.optString("t"), audioUrl = audio,
                positionMs = o.optLong("pos", 0L), durationMs = o.optLong("dur", 0L),
                accentHex = o.optString("acc", "#38BDF8"), updatedAt = ts,
                episodeKey = o.optString("k").ifBlank { audio }, updatedAtMs = ts,
                artworkUrl = o.optString("art", ""), shortDesc = o.optString("desc", "")
            ))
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
        for (r in Catalog.radios.take(6)) favR.put(JSONObject().apply { put("name", r.name); put("sub", r.subtitle); put("url", r.directUrls.firstOrNull().orEmpty()); put("art", r.artworkUrl) })
        val favP = JSONArray()
        for (pod in Catalog.podcasts.take(4)) favP.put(JSONObject().apply { put("name", pod.name); put("sub", pod.subtitle); put("rss", pod.rssUrls.firstOrNull().orEmpty()); put("q", pod.itunesQuery); put("art", pod.artworkUrl); put("aid", pod.appleId) })
        p.edit().putString("fav_radios", favR.toString()).putString("fav_podcasts", favP.toString()).putBoolean("seeded_v2", true).apply()
    }

    fun isFavoriteRadio(ctx: Context, name: String): Boolean {
        if (name.isBlank()) return false
        ensureSeeded(ctx)
        val arr = readArr(ctx, "fav_radios")
        for (i in 0 until arr.length()) if (arr.optJSONObject(i)?.optString("name").equals(name, true)) return true
        return false
    }

    fun isFavoritePodcast(ctx: Context, name: String): Boolean {
        if (name.isBlank()) return false
        ensureSeeded(ctx)
        val arr = readArr(ctx, "fav_podcasts")
        for (i in 0 until arr.length()) if (arr.optJSONObject(i)?.optString("name").equals(name, true)) return true
        return false
    }

    fun getFavoriteRadios(ctx: Context): List<RadioPreset> { ensureSeeded(ctx); return parseRadios(readArr(ctx, "fav_radios")) }
    fun getRecentRadios(ctx: Context): List<RadioPreset> = parseRadios(readArr(ctx, "rec_radios")).ifEmpty { Catalog.radios.take(5) }

    fun recordRecentRadio(ctx: Context, name: String, subtitle: String, url: String, artworkUrl: String) {
        if (name.isBlank() || url.isBlank()) return
        val cur = readArr(ctx, "rec_radios"); val next = JSONArray()
        next.put(JSONObject().apply { put("name", name); put("sub", subtitle); put("url", url); put("art", artworkUrl) })
        for (i in 0 until cur.length()) {
            val o = cur.optJSONObject(i) ?: continue
            if (!o.optString("name").equals(name, true) && next.length() < 25) next.put(o)
        }
        writeArr(ctx, "rec_radios", next)
    }

    fun toggleFavoriteRadio(ctx: Context, name: String, subtitle: String, url: String, artworkUrl: String): Boolean {
        ensureSeeded(ctx)
        val cur = readArr(ctx, "fav_radios"); val next = JSONArray(); var removed = false
        for (i in 0 until cur.length()) {
            val o = cur.optJSONObject(i) ?: continue
            if (o.optString("name").equals(name, true)) removed = true else next.put(o)
        }
        if (!removed) {
            val added = JSONArray()
            added.put(JSONObject().apply { put("name", name); put("sub", subtitle); put("url", url); put("art", artworkUrl) })
            for (i in 0 until next.length()) added.put(next.getJSONObject(i))
            writeArr(ctx, "fav_radios", added); return true
        }
        writeArr(ctx, "fav_radios", next); return false
    }

    fun getFavoritePodcasts(ctx: Context): List<PodcastPreset> {
        ensureSeeded(ctx)
        val arr = readArr(ctx, "fav_podcasts"); val out = ArrayList<PodcastPreset>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val nm = o.optString("name"); if (nm.isBlank()) continue
            val rss = o.optString("rss")
            val m = Catalog.podcasts.firstOrNull { it.name.equals(nm, true) }
            out.add(PodcastPreset(name = nm, subtitle = o.optString("sub", m?.subtitle ?: "Podcast"), rssUrls = if (rss.isNotBlank()) listOf(rss) else m?.rssUrls.orEmpty(), itunesQuery = o.optString("q", m?.itunesQuery ?: nm), artworkUrl = o.optString("art", m?.artworkUrl.orEmpty()), appleId = o.optString("aid", m?.appleId.orEmpty())))
        }
        return out
    }

    fun toggleFavoritePodcast(ctx: Context, pod: PodcastPreset): Boolean {
        ensureSeeded(ctx)
        val cur = readArr(ctx, "fav_podcasts"); val next = JSONArray(); var removed = false
        for (i in 0 until cur.length()) {
            val o = cur.optJSONObject(i) ?: continue
            if (o.optString("name").equals(pod.name, true)) removed = true else next.put(o)
        }
        if (!removed) {
            val added = JSONArray()
            added.put(JSONObject().apply { put("name", pod.name); put("sub", pod.subtitle); put("rss", pod.rssUrls.firstOrNull().orEmpty()); put("q", pod.itunesQuery); put("art", pod.artworkUrl); put("aid", pod.appleId) })
            for (i in 0 until next.length()) added.put(next.getJSONObject(i))
            writeArr(ctx, "fav_podcasts", added); return true
        }
        writeArr(ctx, "fav_podcasts", next); return false
    }

    private fun parseRadios(arr: JSONArray): List<RadioPreset> {
        val out = ArrayList<RadioPreset>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val nm = o.optString("name"); if (nm.isBlank()) continue
            val u = o.optString("url")
            val m = Catalog.radios.firstOrNull { it.name.equals(nm, true) }
            out.add(RadioPreset(name = nm, code = m?.code ?: nm.take(4).uppercase(Locale.ROOT), subtitle = o.optString("sub", m?.subtitle ?: "Polska"), directUrls = if (u.isNotBlank()) listOf(u) else m?.directUrls.orEmpty(), artworkUrl = o.optString("art", m?.artworkUrl.orEmpty())))
        }
        return out
    }
}

object OnlineCatalogRepository {
    private val radioCache = ConcurrentHashMap<String, List<RadioPreset>>()
    private val podcastCache = ConcurrentHashMap<String, List<PodcastPreset>>()
    private val rssCache = ConcurrentHashMap<String, List<EpisodeItem>>()
    private val resolvedFeedUrlCache = ConcurrentHashMap<String, String>()

    data class CategoryDef(val id: String, val title: String)

    val radioCategories = listOf(
        CategoryDef("RCAT_TOP", "Top Polska"), CategoryDef("RCAT_NEWS", "Informacje i Rozmowy"),
        CategoryDef("RCAT_ROCK", "Rock i Alternatywa"), CategoryDef("RCAT_RETRO", "Lata 80 / 90 / Złote Hity"),
        CategoryDef("RCAT_POP", "Pop i Dance"), CategoryDef("RCAT_CHILL", "Chillout i Jazz"),
        CategoryDef("RCAT_REG", "Lokalne i Regionalne")
    )

    val podcastCategories = listOf(
        CategoryDef("PCAT_TOP", "Top Polska"), CategoryDef("PCAT_WORLD", "Świat i Geopolityka"),
        CategoryDef("PCAT_SCIENCE", "Nauka i Kosmos"), CategoryDef("PCAT_HISTORY", "Historia"),
        CategoryDef("PCAT_CRIME", "Kryminalne"), CategoryDef("PCAT_TALKS", "Wywiady i Społeczeństwo"),
        CategoryDef("PCAT_TECH", "Technologia i Biznes")
    )

    private val rbMirrors = listOf("https://de1.api.radio-browser.info", "https://nl1.api.radio-browser.info", "https://at1.api.radio-browser.info")

    fun getRadiosForCategory(catId: String): List<RadioPreset> {
        radioCache.get(catId)?.let { if (it.isNotEmpty()) return it }
        val path = when (catId) {
            "RCAT_TOP" -> "/json/stations/search?countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=120"
            "RCAT_NEWS" -> "/json/stations/search?countrycode=PL&tag=news&order=clickcount&reverse=true&hidebroken=true&limit=70"
            "RCAT_ROCK" -> "/json/stations/search?countrycode=PL&tag=rock&order=clickcount&reverse=true&hidebroken=true&limit=80"
            "RCAT_RETRO" -> "/json/stations/search?countrycode=PL&tag=80s&order=clickcount&reverse=true&hidebroken=true&limit=80"
            "RCAT_POP" -> "/json/stations/search?countrycode=PL&tag=pop&order=clickcount&reverse=true&hidebroken=true&limit=80"
            "RCAT_CHILL" -> "/json/stations/search?countrycode=PL&tag=jazz&order=clickcount&reverse=true&hidebroken=true&limit=70"
            "RCAT_REG" -> "/json/stations/search?countrycode=PL&tag=local&order=clickcount&reverse=true&hidebroken=true&limit=80"
            else -> "/json/stations/search?countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=80"
        }
        val fetched = queryRadioBrowser(path)
        val merged = if (catId == "RCAT_TOP") deduplicateRadios(Catalog.radios + fetched) else deduplicateRadios(fetched)
        val finalOut = merged.ifEmpty { Catalog.radios }
        if (fetched.isNotEmpty()) radioCache.put(catId, finalOut)
        return finalOut
    }

    fun searchRadiosOnline(query: String): List<RadioPreset> {
        val norm = normalizePl(query)
        val local = Catalog.radios.filter { r -> normalizePl(r.name).contains(norm) || r.keywords.any { normalizePl(it).contains(norm) } }
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val pl = queryRadioBrowser("/json/stations/search?name=$q&countrycode=PL&order=clickcount&reverse=true&hidebroken=true&limit=50")
        val global = if (pl.size < 10) queryRadioBrowser("/json/stations/search?name=$q&order=clickcount&reverse=true&hidebroken=true&limit=25") else emptyList()
        return deduplicateRadios(local + pl + global)
    }

    private fun queryRadioBrowser(relPath: String): List<RadioPreset> {
        for (host in rbMirrors) {
            try {
                val body = httpGetString("$host$relPath")
                if (body.isBlank()) continue
                val arr = JSONArray(body); val out = ArrayList<RadioPreset>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rawName = o.optString("name").trim()
                    val stream = o.optString("url_resolved").ifBlank { o.optString("url") }.trim()
                    if (rawName.length < 2 || !stream.startsWith("http", true)) continue
                    val state = o.optString("state", "")
                    val firstTag = o.optString("tags", "").split(",").firstOrNull { it.trim().length in 3..18 }?.trim().orEmpty()
                    val bitrate = o.optInt("bitrate", 0)
                    val sub = listOfNotNull(state.takeIf { it.isNotBlank() }, firstTag.takeIf { it.isNotBlank() }, if (bitrate > 0) "${bitrate}kbps" else null).joinToString(" • ").ifBlank { "Polska • Na żywo" }
                    out.add(RadioPreset(name = rawName.replace(Regex("^\\s*[-•|_]+\\s*"), "").replace(Regex("\\s+"), " ").trim(), code = rawName.take(4).uppercase(Locale.ROOT), subtitle = sub, directUrls = listOf(stream), artworkUrl = o.optString("favicon", "").trim()))
                }
                if (out.isNotEmpty()) return out
            } catch (_: Throwable) {}
        }
        return emptyList()
    }

    private fun deduplicateRadios(list: List<RadioPreset>): List<RadioPreset> {
        val seen = HashSet<String>()
        return list.filter { r -> val key = normalizePl(r.name).replace("radio", "").replace(Regex("[^a-z0-9]"), ""); key.isNotBlank() && seen.add(key) }
    }

    fun getPodcastsForCategory(catId: String): List<PodcastPreset> {
        podcastCache.get(catId)?.let { if (it.size >= 15) return it }
        val result: List<PodcastPreset> = when (catId) {
            "PCAT_TOP" -> deduplicatePodcasts(Catalog.podcasts + fetchAppleTopPoland() + fetchItunesFiltered(listOf("podcast polska", "rozmowy wywiady", "historia nauka świat"), emptyList(), 60))
            "PCAT_SCIENCE" -> fetchItunesFiltered(listOf("nauka kosmos astronomia", "fizyka biologia medycyna nauka", "popularnonaukowy astrofaza radio naukowe", "psychologia mózg nauka"), listOf("cejrowski", "kryminal", "zbrodni", "religia", "kazani", "horoskop", "ezoteryk", "tarot", "modlitw"), 60)
            "PCAT_WORLD" -> fetchItunesFiltered(listOf("geopolityka świat zagraniczny", "stosunki międzynarodowe polityka zagraniczna", "raport o stanie świata chiny usa rosja", "bliski wschód azja europa"), listOf("bajki", "horoskop", "tarot"), 60)
            "PCAT_HISTORY" -> fetchItunesFiltered(listOf("historia polski", "wojenne historie ii wojna", "historia świata starożytność średniowiecze", "ciekawostki historyczne"), listOf("horoskop", "tarot"), 60)
            "PCAT_CRIME" -> fetchItunesFiltered(listOf("kryminalne polska", "true crime śledztwo zbrodnia", "kryminatorium zagadki kryminalne", "sprawy kryminalne archiwum"), emptyList(), 60)
            "PCAT_TALKS" -> fetchItunesFiltered(listOf("wywiady rozmowy podcast", "przemek górczyk imponderabilia", "społeczeństwo kultura publicystyka", "psychologia rozwój rozmowy"), emptyList(), 65)
            "PCAT_TECH" -> fetchItunesFiltered(listOf("technologia sztuczna inteligencja it", "biznes finanse gospodarka ekonomia", "inwestowanie giełda nieruchomości", "motoryzacja nowe technologie"), emptyList(), 60)
            else -> Catalog.podcasts
        }
        val clean = result.ifEmpty { Catalog.podcasts }
        if (result.size >= 10) podcastCache.put(catId, clean)
        return clean
    }

    fun searchPodcastsOnline(query: String): List<PodcastPreset> {
        val norm = normalizePl(query)
        val local = Catalog.podcasts.filter { p -> normalizePl(p.name).contains(norm) || p.keywords.any { normalizePl(it).contains(norm) } }
        return deduplicatePodcasts(local + fetchItunesFiltered(listOf(query.trim()), emptyList(), 65))
    }

    private fun deduplicatePodcasts(list: List<PodcastPreset>): List<PodcastPreset> {
        val seen = HashSet<String>()
        return list.filter { p -> val key = normalizePl(p.name).replace(Regex("[^a-z0-9]"), ""); key.isNotBlank() && seen.add(key) }
    }

    private fun fetchAppleTopPoland(): List<PodcastPreset> {
        val urls = listOf("https://rss.marketingtools.apple.com/api/v2/pl/podcasts/top/100/podcasts.json", "https://itunes.apple.com/pl/rss/toppodcasts/limit=100/json")
        for (u in urls) {
            try {
                val body = httpGetString(u); if (body.isBlank()) continue
                val root = JSONObject(body).optJSONObject("feed") ?: continue
                val results = root.optJSONArray("results")
                if (results != null && results.length() > 0) {
                    val out = ArrayList<PodcastPreset>()
                    for (i in 0 until results.length()) {
                        val o = results.optJSONObject(i) ?: continue
                        val nm = o.optString("name").trim(); if (nm.isBlank()) continue
                        out.add(PodcastPreset(name = nm, subtitle = o.optString("artistName").trim().ifBlank { "Top Polska" }, itunesQuery = nm, artworkUrl = o.optString("artworkUrl100").replace("100x100bb", "600x600bb"), appleId = o.optString("id").trim()))
                    }
                    if (out.isNotEmpty()) return out
                }
                val entries = root.optJSONArray("entry")
                if (entries != null && entries.length() > 0) {
                    val out = ArrayList<PodcastPreset>()
                    for (i in 0 until entries.length()) {
                        val e = entries.optJSONObject(i) ?: continue
                        val nm = e.optJSONObject("im:name")?.optString("label")?.trim().orEmpty(); if (nm.isBlank()) continue
                        val imgs = e.optJSONArray("im:image")
                        val rawImg = if (imgs != null && imgs.length() > 0) imgs.optJSONObject(imgs.length() - 1)?.optString("label").orEmpty() else ""
                        out.add(PodcastPreset(name = nm, subtitle = e.optJSONObject("im:artist")?.optString("label")?.trim().orEmpty().ifBlank { "Top Polska" }, itunesQuery = nm, artworkUrl = rawImg.replace("170x170bb", "600x600bb").replace("100x100bb", "600x600bb"), appleId = e.optJSONObject("id")?.optJSONObject("attributes")?.optString("im:id")?.trim().orEmpty()))
                    }
                    if (out.isNotEmpty()) return out
                }
            } catch (_: Throwable) {}
        }
        return emptyList()
    }

    private fun fetchItunesFiltered(terms: List<String>, bannedWords: List<String>, limitPerTerm: Int = 60): List<PodcastPreset> {
        val seen = HashSet<String>(); val out = ArrayList<PodcastPreset>()
        for (term in terms) {
            try {
                val q = URLEncoder.encode(term, "UTF-8")
                val body = httpGetString("https://itunes.apple.com/search?term=$q&country=pl&media=podcast&limit=$limitPerTerm")
                if (body.isBlank()) continue
                val arr = JSONObject(body).optJSONArray("results") ?: continue
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("collectionName").trim(); val artist = o.optString("artistName").trim(); val feed = o.optString("feedUrl").trim()
                    if (name.isBlank() || feed.isBlank()) continue
                    val combinedLow = normalizePl("$name $artist")
                    if (bannedWords.any { combinedLow.contains(normalizePl(it)) }) continue
                    val key = combinedLow.replace(Regex("[^a-z0-9]"), "")
                    if (key.isBlank() || !seen.add(key)) continue
                    val art = o.optString("artworkUrl600").ifBlank { o.optString("artworkUrl100") }.replace("100x100bb", "600x600bb")
                    val sub = listOf(artist, o.optString("primaryGenreName", "")).filter { it.isNotBlank() }.joinToString(" • ")
                    val cid = o.optLong("collectionId", 0L).let { if (it > 0L) it.toString() else "" }
                    out.add(PodcastPreset(name = name, subtitle = sub.ifBlank { "Podcast" }, rssUrls = listOf(feed), itunesQuery = name, artworkUrl = art, appleId = cid))
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    fun resolveCandidateRssUrls(pod: PodcastPreset): List<String> {
        val c = ArrayList<String>()
        resolvedFeedUrlCache.get(normalizePl(pod.name))?.let { c.add(it) }
        if (pod.appleId.isNotBlank()) lookupFeedByAppleId(pod.appleId)?.let { if (!c.contains(it)) c.add(it) }
        lookupFeedBySearch(pod.itunesQuery.ifBlank { pod.name }, pod.name)?.let { if (!c.contains(it)) c.add(it) }
        for (u in pod.rssUrls) if (u.startsWith("http", true) && !c.contains(u)) c.add(u)
        return c
    }

    private fun lookupFeedByAppleId(appleId: String): String? = try {
        val body = httpGetString("https://itunes.apple.com/lookup?id=${URLEncoder.encode(appleId, "UTF-8")}&country=pl")
        val arr = JSONObject(body).optJSONArray("results")
        if (arr != null && arr.length() > 0) arr.optJSONObject(0)?.optString("feedUrl")?.trim()?.takeIf { it.startsWith("http") } else null
    } catch (_: Throwable) { null }

    private fun lookupFeedBySearch(query: String, targetName: String): String? = try {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val body = httpGetString("https://itunes.apple.com/search?term=$q&country=pl&media=podcast&limit=8")
        val arr = JSONObject(body).optJSONArray("results") ?: return null
        var fallback: String? = null; val targetNorm = normalizePl(targetName)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val feed = o.optString("feedUrl").trim()
            if (!feed.startsWith("http", true)) continue
            if (fallback == null) fallback = feed
            val colNorm = normalizePl(o.optString("collectionName"))
            if (colNorm == targetNorm || colNorm.contains(targetNorm) || targetNorm.contains(colNorm)) return feed
        }
        fallback
    } catch (_: Throwable) { null }

    fun fetchEpisodes(pod: PodcastPreset, maxItems: Int = 65): List<EpisodeItem> {
        for (feedUrl in resolveCandidateRssUrls(pod)) {
            val eps = fetchEpisodesFromUrl(feedUrl, pod.name, pod.artworkUrl, maxItems)
            if (eps.isNotEmpty()) { resolvedFeedUrlCache.put(normalizePl(pod.name), feedUrl); return eps }
        }
        return emptyList()
    }

    fun fetchEpisodesFromUrl(feedUrl: String, podcastName: String = "", channelArt: String = "", maxItems: Int = 65): List<EpisodeItem> {
        rssCache.get(feedUrl)?.let { if (it.isNotEmpty()) return it.take(maxItems) }
        val out = ArrayList<EpisodeItem>()
        val req = Request.Builder().url(feedUrl).header("User-Agent", "MajsterRadio/2.5 (Android)").build()
        try {
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val stream = resp.body?.byteStream() ?: return emptyList()
                val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }.newPullParser()
                parser.setInput(InputStreamReader(stream, Charsets.UTF_8))
                var inItem = false; var title = ""; var audioUrl = ""; var pubRaw = ""; var durRaw = ""
                var descRaw = ""; var sumRaw = ""; var epArt = ""; var guid = ""; var feedImage = channelArt
                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT && out.size < maxItems) {
                    val tag = parser.name?.lowercase(Locale.ROOT).orEmpty()
                    if (ev == XmlPullParser.START_TAG) {
                        if (tag == "item" || tag == "entry") {
                            inItem = true; title = ""; audioUrl = ""; pubRaw = ""; durRaw = ""; descRaw = ""; sumRaw = ""; epArt = ""; guid = ""
                        } else if (!inItem && (tag == "itunes:image" || tag == "image")) {
                            val href = parser.getAttributeValue(null, "href").orEmpty().trim()
                            if (href.startsWith("http") && feedImage.isBlank()) feedImage = href
                        } else if (inItem) {
                            when (tag) {
                                "title" -> if (title.isBlank()) title = safeNextText(parser).trim()
                                "enclosure" -> parser.getAttributeValue(null, "url").orEmpty().trim().let { if (it.startsWith("http")) audioUrl = it }
                                "media:content" -> parser.getAttributeValue(null, "url").orEmpty().trim().let { if (audioUrl.isBlank() && it.startsWith("http")) audioUrl = it }
                                "pubdate", "published", "updated" -> if (pubRaw.isBlank()) pubRaw = safeNextText(parser).trim()
                                "itunes:duration", "duration" -> durRaw = safeNextText(parser).trim()
                                "description", "summary" -> descRaw = safeNextText(parser)
                                "content:encoded", "itunes:summary" -> sumRaw = safeNextText(parser)
                                "itunes:image", "media:thumbnail" -> (parser.getAttributeValue(null, "href") ?: parser.getAttributeValue(null, "url") ?: "").trim().let { if (it.startsWith("http")) epArt = it }
                                "guid", "id" -> if (guid.isBlank()) guid = safeNextText(parser).trim()
                            }
                        }
                    } else if (ev == XmlPullParser.END_TAG && (tag == "item" || tag == "entry") && inItem) {
                        inItem = false
                        if (title.isNotBlank() && audioUrl.isNotBlank()) {
                            val fullClean = stripHtmlPreserveParagraphs(if (sumRaw.length > descRaw.length) sumRaw else descRaw).take(4000)
                            val shortClean = fullClean.replace("\n", " ").replace(Regex("\\s+"), " ").trim().take(210)
                            val durSec = parseDurationSeconds(durRaw); val epoch = parseRssDateMs(pubRaw)
                            out.add(EpisodeItem(title = title, audioUrl = audioUrl, pubDate = formatShortPlDate(epoch, pubRaw), pubEpochMs = epoch, podcastName = podcastName, durationSec = durSec, durationLabel = formatDurationHuman(durSec), shortDescription = shortClean, description = fullClean, artworkUrl = epArt.ifBlank { feedImage }, guid = guid.ifBlank { audioUrl }))
                        }
                    }
                    ev = parser.next()
                }
            }
            if (out.isNotEmpty()) rssCache.put(feedUrl, out)
        } catch (_: Throwable) {}
        return out
    }

    private fun safeNextText(p: XmlPullParser): String = try { p.nextText() ?: "" } catch (_: Throwable) { "" }

    private fun stripHtmlPreserveParagraphs(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.replace(Regex("(?i)<br\\s*/?>"), "\n").replace(Regex("(?i)</p>"), "\n\n")
            .replace(Regex("(?i)<li[^>]*>"), "\n• ").replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&ndash;", "–").replace("&mdash;", "—")
            .replace(Regex("[ \\t]+"), " ").replace(Regex("\\n\\s*\\n+"), "\n\n").trim()
    }

    private fun parseDurationSeconds(raw: String): Long {
        if (raw.isBlank()) return 0L
        raw.trim().toLongOrNull()?.let { return max(0L, it) }
        val parts = raw.trim().split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) { 3 -> parts.get(0) * 3600L + parts.get(1) * 60L + parts.get(2); 2 -> parts.get(0) * 60L + parts.get(1); else -> 0L }
    }

    fun formatDurationHuman(sec: Long): String {
        if (sec <= 0L) return ""
        val h = sec / 3600L; val m = (sec % 3600L) / 60L
        return when { h > 0L && m > 0L -> "$h godz. $m min"; h > 0L -> "$h godz."; else -> "${max(1L, m)} min" }
    }

    private fun parseRssDateMs(raw: String): Long {
        if (raw.isBlank()) return 0L
        for (fmt in listOf("EEE, dd MMM yyyy HH:mm:ss Z", "EEE, d MMM yyyy HH:mm:ss Z", "EEE, dd MMM yyyy HH:mm Z", "dd MMM yyyy HH:mm:ss Z", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ssXXX")) {
            try { SimpleDateFormat(fmt, Locale.US).parse(raw)?.let { return it.time } } catch (_: Throwable) {}
        }
        return 0L
    }

    private fun formatShortPlDate(epochMs: Long, fallback: String): String {
        if (epochMs <= 0L) return fallback.take(16)
        val diffDays = (System.currentTimeMillis() - epochMs) / 86_400_000L
        if (diffDays in 0..5) {
            return when (Calendar.getInstance().apply { timeInMillis = epochMs }.get(Calendar.DAY_OF_WEEK)) {
                Calendar.MONDAY -> "pon."; Calendar.TUESDAY -> "wt."; Calendar.WEDNESDAY -> "śr."
                Calendar.THURSDAY -> "czw."; Calendar.FRIDAY -> "pt."; Calendar.SATURDAY -> "sob."; else -> "niedz."
            }
        }
        return SimpleDateFormat("d MMM", Locale("pl", "PL")).format(Date(epochMs))
    }

    private fun httpGetString(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.5 (Android)").build()
        RadioCommander.httpClient.newCall(req).execute().use { resp -> return if (resp.isSuccessful) resp.body?.string().orEmpty() else "" }
    }
}

object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    fun getTabIconPng(kind: String): ByteArray {
        cache.get("tab_$kind")?.let { return it }
        val s = 128; val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp); val cx = s / 2f; val cy = s / 2f
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 8.5f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        when (kind) {
            "FAV" -> {
                val path = Path()
                for (i in 0 until 10) {
                    val r = if (i % 2 == 0) 44f else 19f; val ang = Math.toRadians((i * 36.0) - 90.0)
                    val x = cx + (r * cos(ang)).toFloat(); val y = cy + (r * sin(ang)).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close(); c.drawPath(path, p)
            }
            "REC" -> { c.drawArc(RectF(22f, 22f, 106f, 106f), -60f, 300f, false, p); c.drawLine(cx, cy, cx, 38f, p); c.drawLine(cx, cy, 82f, cy + 12f, p) }
            "RADIO" -> { c.drawRoundRect(RectF(20f, 44f, 108f, 102f), 12f, 12f, p); c.drawLine(34f, 44f, 88f, 20f, p); c.drawCircle(46f, 73f, 12f, p); c.drawLine(72f, 64f, 94f, 64f, p); c.drawLine(72f, 82f, 94f, 82f, p) }
            "POD" -> { c.drawRoundRect(RectF(48f, 22f, 80f, 72f), 16f, 16f, p); c.drawArc(RectF(34f, 42f, 94f, 88f), 0f, 180f, false, p); c.drawLine(cx, 88f, cx, 108f, p); c.drawLine(44f, 108f, 84f, 108f, p) }
            else -> { c.drawRoundRect(RectF(24f, 24f, 58f, 58f), 8f, 8f, p); c.drawRoundRect(RectF(70f, 24f, 104f, 58f), 8f, 8f, p); c.drawRoundRect(RectF(24f, 70f, 58f, 104f), 8f, 8f, p); c.drawRoundRect(RectF(70f, 70f, 104f, 104f), 8f, 8f, p) }
        }
        val out = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray().also { cache.put("tab_$kind", it) }
    }

    fun getBrandCoverBytes(title: String, isPodcast: Boolean): ByteArray {
        val key = "brand_${isPodcast}_${title.lowercase(Locale.ROOT)}"
        cache.get(key)?.let { return it }
        val s = 224; val fs = s.toFloat(); val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888); val c = Canvas(bmp)
        val low = title.lowercase(Locale.ROOT)
        val (topHex, botHex, fgHex) = when {
            low.contains("zet") && !low.contains("chilli") -> Triple("#F7F4F4", "#EAE2E2", "#E11D2E")
            low.contains("eska") -> Triple("#F8FAFC", "#E2E8F0", "#0066CC")
            low.contains("złote") || low.contains("zlote") -> Triple("#6D12B8", "#4A0882", "#FFFFFF")
            low.contains("plus") -> Triple("#F5ECE6", "#E8DDD5", "#D91E2A")
            low.contains("vox") -> Triple("#0066FF", "#00359E", "#FFFFFF")
            low.contains("melo") -> Triple("#D4FF00", "#AEEA00", "#1E1B4B")
            low.contains("357") -> Triple("#1C1917", "#0C0A09", "#FF6B00")
            low.contains("rmf") -> Triple("#FFD600", "#F5B800", "#003399")
            isPodcast -> Triple("#132334", "#0B141E", "#38BDF8")
            else -> Triple("#1A2430", "#0E151E", "#FF9E2C")
        }
        c.drawRoundRect(RectF(0f, 0f, fs, fs), 32f, 32f, Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, 0f, fs, fs, Color.parseColor(topHex), Color.parseColor(botHex), Shader.TileMode.CLAMP) })
        val label = when {
            low.contains("zet") && !low.contains("chilli") -> "ZET"; low.contains("eska") -> "eska"
            low.contains("złote") || low.contains("zlote") -> "ZŁOTE"; low.contains("plus") -> "Plus"
            low.contains("vox") -> "VOX"; low.contains("melo") -> "melo."; low.contains("357") -> "357"; low.contains("rmf") -> "RMF"
            else -> title.trim().split(Regex("\\s+")).take(2).joinToString(" ") { it.take(5).uppercase(Locale.ROOT) }
        }
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(fgHex); typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); textAlign = Paint.Align.CENTER; textSize = if (label.length <= 5) fs * 0.31f else fs * 0.19f }
        c.drawText(label, fs * 0.5f, fs * 0.54f - (tp.descent() + tp.ascent()) / 2f, tp)
        val out = ByteArrayOutputStream()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, out)
        else @Suppress("DEPRECATION") bmp.compress(Bitmap.CompressFormat.WEBP, 80, out)
        return out.toByteArray().also { cache.put(key, it) }
    }
}

@OptIn(UnstableApi::class)
class MajsterAutoForwardingPlayer(
    private val ctx: Context,
    delegate: ExoPlayer,
    private val sessionProvider: () -> MediaLibraryService.MediaLibrarySession?
) : ForwardingPlayer(delegate) {
    override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
        .add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM).build()

    override fun isCommandAvailable(command: Int): Boolean {
        if (command == Player.COMMAND_SEEK_TO_NEXT || command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ||
            command == Player.COMMAND_SEEK_TO_PREVIOUS || command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) return true
        return super.isCommandAvailable(command)
    }

    override fun play() { if (shouldInterceptBtTap()) { JoiAssistant.triggerHeadsetTouchListen(ctx); return }; super.play() }
    override fun pause() { if (shouldInterceptBtTap()) { JoiAssistant.triggerHeadsetTouchListen(ctx); return }; super.pause() }
    override fun seekToNext() { if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(ctx, 30_000L) else RadioCommander.nextStation(ctx) }
    override fun seekToNextMediaItem() = seekToNext()
    override fun seekToPrevious() { if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(ctx, -15_000L) else RadioCommander.prevStation(ctx) }
    override fun seekToPreviousMediaItem() = seekToPrevious()

    private fun shouldInterceptBtTap(): Boolean {
        if (isCarUiMode(ctx)) return false
        val callerPkg = sessionProvider()?.controllerForCurrentRequest?.packageName.orEmpty()
        if (callerPkg == ctx.packageName || callerPkg.contains("systemui", true) || callerPkg.contains("gearhead", true) || callerPkg.contains("car", true)) return false
        return callerPkg.contains("bluetooth", true) && hasBluetoothHeadsetConnected(ctx)
    }
}

class ProgressTickDispatcher {
    var listener: ((Long, Long) -> Unit)? = null
    operator fun invoke() { val p = RadioCommander.player ?: return; listener?.invoke(p.currentPosition, max(0L, p.duration)) }
    operator fun invoke(posMs: Long) { listener?.invoke(posMs, max(0L, RadioCommander.player?.duration ?: 0L)) }
    operator fun invoke(posMs: Long, durMs: Long) { listener?.invoke(posMs, durMs) }
}

object RadioCommander {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgPool = Executors.newFixedThreadPool(4)

    @Volatile var appContext: Context? = null
    val httpClient: OkHttpClient = OkHttpClient.Builder().connectTimeout(9, TimeUnit.SECONDS).readTimeout(16, TimeUnit.SECONDS).followRedirects(true).followSslRedirects(true).build()
    var player: ExoPlayer? = null; private set

    @Volatile var ttsMuted: Boolean = false
    @Volatile var userGain: Float = 1.0f
    var guardEnabled: Boolean get() = VoiceGuardService.guardEnabled; set(value) { VoiceGuardService.guardEnabled = value }

    var isPodcastMode: Boolean = false
    var currentPresetIndex: Int = 0
    var currentPodcastPreset: PodcastPreset? = null
    var currentEpisode: EpisodeItem? = null
    var currentEpisodeItem: EpisodeItem? get() = currentEpisode; set(value) { currentEpisode = value }
    val currentRadioPreset: RadioPreset? get() = Catalog.radios.getOrNull(currentPresetIndex)

    var currentStationTitle: String = ""
    var currentStationSubtitle: String = ""
    var currentStreamUrl: String = ""
    var currentArtworkUrl: String = ""
    var currentLiveTrackTitle: String = ""
    var channelTitle: String get() = currentStationTitle; set(value) { currentStationTitle = value }

    var currentStatusMessage: String = ""
    var statusListener: ((String) -> Unit)? = null
    var uiStateListener: (() -> Unit)? = null
    val onProgressTick: ProgressTickDispatcher = ProgressTickDispatcher()

    private var wasPlayingBeforeBtVoice: Boolean = false
    private var waitingForNetworkRecovery: Boolean = false
    private var networkCallbackRegistered: Boolean = false
    val isPlaying: Boolean get() = player?.isPlaying == true

    fun notifyUiState(state: String = "") {
        mainHandler.post {
            uiStateListener?.invoke()
            appContext?.let { ctx -> try { ctx.sendBroadcast(Intent("pl.majsterradio.UI_STATE_CHANGED").setPackage(ctx.packageName).putExtra("state", state)) } catch (_: Throwable) {} }
        }
    }

    fun notifyUiState(active: Boolean) = notifyUiState(if (active) "ACTIVE" else "IDLE")

    fun updateStatus(message: String) {
        currentStatusMessage = message
        mainHandler.post {
            statusListener?.invoke(message)
            appContext?.let { ctx -> try { ctx.sendBroadcast(Intent("pl.majsterradio.JOI_STATUS").setPackage(ctx.packageName).putExtra("text", message)) } catch (_: Throwable) {} }
        }
    }

    fun updateStatus(message: String, detail: String) = updateStatus(if (detail.isBlank()) message else "$message • $detail")
    fun updateStatus(message: String, isError: Boolean) = updateStatus(message)
    fun init(ctx: Context) { appContext = ctx.applicationContext; ensurePlayer(ctx) }

    @OptIn(UnstableApi::class)
    fun ensurePlayer(ctx: Context): ExoPlayer {
        val appCtx = ctx.applicationContext; appContext = appCtx
        player?.let { return it }
        val loadControl = DefaultLoadControl.Builder().setBufferDurationsMs(20_000, 180_000, 2_000, 4_500).build()
        val httpFactory = DefaultHttpDataSource.Factory().setUserAgent("MajsterRadio/2.5").setAllowCrossProtocolRedirects(true).setConnectTimeoutMs(9_000).setReadTimeoutMs(14_000)
        val exo = ExoPlayer.Builder(appCtx)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(appCtx).setDataSourceFactory(httpFactory))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true).build()

        exo.addListener(object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                if (!isPodcastMode) {
                    val streamSong = mediaMetadata.title?.toString()?.trim().orEmpty()
                    if (streamSong.isNotBlank() && !streamSong.equals(currentStationTitle, true)) { currentLiveTrackTitle = streamSong; notifyUiState("TRACK") }
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (!hasActiveNetwork(appCtx)) { saveCurrentPodcastBookmark(appCtx); waitingForNetworkRecovery = true; updateStatus("Brak zasięgu — wznowię automatycznie po powrocie sieci...") }
            }
        })
        registerForestNetworkRecovery(appCtx); startPodcastProgressAutosave(appCtx); player = exo; return exo
    }

    private fun registerForestNetworkRecovery(appCtx: Context) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!waitingForNetworkRecovery) return
                    waitingForNetworkRecovery = false
                    mainHandler.postDelayed({
                        val p = player ?: return@postDelayed
                        if (isPodcastMode && currentEpisode != null) {
                            val ep = currentEpisode!!
                            playDirectStream(appCtx, ep.title, currentStationTitle, ep.audioUrl, currentArtworkUrl, true, PodcastHistoryStore.getSavedPositionMs(appCtx, ep.guid), ep.guid, ep.description)
                        } else if (currentStreamUrl.isNotBlank()) {
                            playDirectStream(appCtx, currentStationTitle, currentStationSubtitle, currentStreamUrl, currentArtworkUrl, false)
                        } else { p.prepare(); p.play() }
                    }, 900L)
                }
            })
        } catch (_: Throwable) {}
    }

    private fun startPodcastProgressAutosave(appCtx: Context) {
        mainHandler.postDelayed(object : Runnable {
            override fun run() {
                val p = player
                if (isPodcastMode && p?.isPlaying == true) { saveCurrentPodcastBookmark(appCtx); onProgressTick(p.currentPosition, max(0L, p.duration)) }
                mainHandler.postDelayed(this, 6_000L)
            }
        }, 6_000L)
    }

    fun saveCurrentPodcastBookmark(ctx: Context? = appContext) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        val p = player ?: return; val ep = currentEpisode ?: return
        if (!isPodcastMode) return
        PodcastHistoryStore.saveProgress(appCtx, ep.guid.ifBlank { ep.audioUrl }, ep.title, currentPodcastPreset?.name ?: currentStationTitle, ep.audioUrl, p.currentPosition, max(0L, p.duration), ep.artworkUrl.ifBlank { currentArtworkUrl }, ep.shortDescription, currentPodcastPreset?.accentHex ?: "#38BDF8")
    }

    fun setAudioDucked(ducked: Boolean) { mainHandler.post { val base = userGain.coerceIn(0.05f, 1.0f); player?.volume = if (ducked) min(0.14f, base * 0.2f) else base } }
    fun duckAudio(ducked: Boolean) = setAudioDucked(ducked)

    fun notifyBtVoiceSessionStarting(ctx: Context? = appContext) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        VoiceGuardService.pausedForActiveJoi = true
        mainHandler.post {
            val p = ensurePlayer(appCtx); wasPlayingBeforeBtVoice = p.isPlaying
            if (p.isPlaying) { saveCurrentPodcastBookmark(appCtx); p.pause() }
        }
    }

    @OptIn(UnstableApi::class)
    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context? = appContext, shouldResumePlayback: Boolean = true) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        VoiceGuardService.pausedForActiveJoi = false
        mainHandler.postDelayed({
            val p = player ?: return@postDelayed
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            try { am.mode = AudioManager.MODE_NORMAL } catch (_: Throwable) {}
            val a2dp = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            try { p.setPreferredAudioDevice(a2dp) } catch (_: Throwable) {}
            p.volume = userGain.coerceIn(0.05f, 1.0f)
            if (shouldResumePlayback && (wasPlayingBeforeBtVoice || p.isPlaying)) { p.pause(); mainHandler.postDelayed({ p.play() }, 120L) }
            wasPlayingBeforeBtVoice = false
        }, 520L)
    }

    @OptIn(UnstableApi::class)
    fun playDirectStream(ctx: Context, title: String, subtitle: String, url: String, artworkUrl: String = "", isPodcast: Boolean = false, startPosMs: Long = 0L, episodeGuid: String = "", fullDesc: String = "") {
        val appCtx = ctx.applicationContext; appContext = appCtx
        mainHandler.post {
            try { appCtx.startService(Intent(appCtx, PlaybackService::class.java)) } catch (_: Throwable) {}
            val p = ensurePlayer(appCtx)
            isPodcastMode = isPodcast; currentStationTitle = if (isPodcast) subtitle.ifBlank { title } else title
            currentStationSubtitle = subtitle; currentStreamUrl = url; currentArtworkUrl = artworkUrl; currentLiveTrackTitle = ""
            if (!isPodcast) { p.playbackParameters = PlaybackParameters(1.0f); FavoritesAndRecentsStore.recordRecentRadio(appCtx, title, subtitle, url, artworkUrl) }
            val favNow = if (isPodcast) FavoritesAndRecentsStore.isFavoritePodcast(appCtx, currentStationTitle) else FavoritesAndRecentsStore.isFavoriteRadio(appCtx, currentStationTitle)
            val extras = Bundle().apply {
                if (fullDesc.isNotBlank()) putString("full_description", fullDesc)
                putBoolean("is_favorite", favNow); putBoolean("is_podcast", isPodcast); putString("fav_key_name", currentStationTitle)
            }
            val md = MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setArtist(subtitle).setStation(if (isPodcast) subtitle else title)
                .setDescription(fullDesc.take(400)).setExtras(extras)
                .setArtworkData(CarArtGenerator.getBrandCoverBytes(if (isPodcast) subtitle.ifBlank { title } else title, isPodcast), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .apply { if (artworkUrl.startsWith("http", true)) setArtworkUri(Uri.parse(artworkUrl)) }.build()
            val item = MediaItem.Builder().setMediaId(if (isPodcast) "pod_ep:${episodeGuid.ifBlank { url }}" else "radio_url:$url").setUri(url).setMediaMetadata(md).build()
            if (isPodcast && startPosMs > 3_000L) p.setMediaItem(item, startPosMs) else p.setMediaItem(item)
            p.prepare(); p.play(); notifyUiState()
        }
    }

    fun playRadioPreset(ctx: Context, preset: RadioPreset, speakConfirm: Boolean = false) {
        appContext = ctx.applicationContext
        val idx = Catalog.radios.indexOfFirst { it.name.equals(preset.name, true) }; if (idx >= 0) currentPresetIndex = idx
        val direct = preset.directUrls.firstOrNull()
        if (!direct.isNullOrBlank()) playDirectStream(ctx, preset.name, preset.subtitle, direct, preset.artworkUrl, false)
        else bgPool.execute { searchAndPlayOnlineRadio(ctx, preset.searchQuery.ifBlank { preset.name }, speakConfirm) }
    }

    fun playRadioPreset(preset: RadioPreset, speakConfirm: Boolean = false) { appContext?.let { playRadioPreset(it, preset, speakConfirm) } }
    fun playPreset(ctx: Context, index: Int, speakConfirm: Boolean = false) { Catalog.radios.getOrNull(index.coerceIn(0, Catalog.radios.lastIndex))?.let { playRadioPreset(ctx, it, speakConfirm) } }
    fun playPreset(index: Int, speakConfirm: Boolean = false) { appContext?.let { playPreset(it, index, speakConfirm) } }

    fun searchAndPlayOnlineRadio(ctx: Context, query: String, speakConfirm: Boolean = false): Boolean {
        appContext = ctx.applicationContext
        val best = OnlineCatalogRepository.searchRadiosOnline(query).firstOrNull() ?: return false
        val u = best.directUrls.firstOrNull() ?: return false
        playDirectStream(ctx, best.name, best.subtitle, u, best.artworkUrl, false); return true
    }

    fun searchAndPlayOnlineRadio(query: String, speakConfirm: Boolean = false): Boolean = appContext?.let { searchAndPlayOnlineRadio(it, query, speakConfirm) } ?: false

    fun fetchPodcastEpisodesList(preset: PodcastPreset, maxItems: Int = 80): List<EpisodeItem> = OnlineCatalogRepository.fetchEpisodes(preset, maxItems)
    fun fetchPodcastEpisodesList(ctx: Context, preset: PodcastPreset, maxItems: Int = 80): List<EpisodeItem> { appContext = ctx.applicationContext; return OnlineCatalogRepository.fetchEpisodes(preset, maxItems) }
    fun fetchPodcastEpisodesList(rssUrl: String, podcastName: String = "", maxItems: Int = 80): List<EpisodeItem> = OnlineCatalogRepository.fetchEpisodesFromUrl(rssUrl, podcastName, "", maxItems)

    fun playPodcastLatest(ctx: Context, preset: PodcastPreset, autoResume: Boolean = true, speakConfirm: Boolean = false) = playPodcast(ctx, preset, 0, autoResume, speakConfirm)
    fun playPodcastLatest(preset: PodcastPreset, autoResume: Boolean = true, speakConfirm: Boolean = false) { appContext?.let { playPodcast(it, preset, 0, autoResume, speakConfirm) } }

    fun playPodcast(ctx: Context, preset: PodcastPreset, episodeIndex: Int = 0, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        val appCtx = ctx.applicationContext; appContext = appCtx
        bgPool.execute {
            val eps = OnlineCatalogRepository.fetchEpisodes(preset, 45)
            val chosen = eps.getOrNull(episodeIndex.coerceAtLeast(0)) ?: eps.firstOrNull() ?: return@execute
            playPodcastEpisode(appCtx, preset, chosen, autoResume, speakConfirm)
        }
    }

    fun playPodcast(preset: PodcastPreset, episodeIndex: Int = 0, autoResume: Boolean = true, speakConfirm: Boolean = false) { appContext?.let { playPodcast(it, preset, episodeIndex, autoResume, speakConfirm) } }

    fun playPodcastEpisode(ctx: Context, preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        val appCtx = ctx.applicationContext; appContext = appCtx
        currentPodcastPreset = preset; currentEpisode = ep
        val savedPos = if (autoResume) PodcastHistoryStore.getSavedPositionMs(appCtx, ep.guid.ifBlank { ep.audioUrl }) else 0L
        playDirectStream(appCtx, ep.title, preset.name, ep.audioUrl, ep.artworkUrl.ifBlank { preset.artworkUrl }, true, savedPos, ep.guid, ep.description.ifBlank { ep.shortDescription })
    }

    fun playPodcastEpisode(preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) { appContext?.let { playPodcastEpisode(it, preset, ep, autoResume, speakConfirm) } }
    fun playPodcastEpisode(ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        val appCtx = appContext ?: return
        val preset = currentPodcastPreset ?: Catalog.podcasts.firstOrNull { it.name.equals(ep.podcastName, true) } ?: PodcastPreset(name = ep.podcastName.ifBlank { "Podcast" }, artworkUrl = ep.artworkUrl)
        playPodcastEpisode(appCtx, preset, ep, autoResume, speakConfirm)
    }

    fun resumeLastPodcast(ctx: Context? = appContext, speakConfirm: Boolean = false): Boolean {
        val appCtx = ctx?.applicationContext ?: appContext ?: return false
        val last = PodcastHistoryStore.getLastSaved(appCtx) ?: return false
        val preset = PodcastPreset(name = last.podcastName, accentHex = last.accentHex, artworkUrl = last.artworkUrl)
        val ep = EpisodeItem(title = last.episodeTitle, audioUrl = last.audioUrl, podcastName = last.podcastName, shortDescription = last.shortDesc, description = last.shortDesc, artworkUrl = last.artworkUrl, guid = last.episodeKey)
        playPodcastEpisode(appCtx, preset, ep, true, speakConfirm); return true
    }

    fun applyJoiDecision(ctx: Context, decision: Any?, speakConfirm: Boolean = false): Boolean {
        if (decision == null) return false
        val appCtx = ctx.applicationContext; appContext = appCtx
        if (decision is String) return applyRawTextCommand(appCtx, decision, speakConfirm)
        return try {
            val cls = decision.javaClass
            fun strField(vararg names: String): String {
                for (n in names) {
                    val v = cls.methods.firstOrNull { it.name.equals("get$n", true) && it.parameterCount == 0 }?.invoke(decision)?.toString().orEmpty()
                    if (v.isNotBlank()) return v
                }
                return ""
            }
            fun longField(vararg names: String): Long {
                for (n in names) {
                    val v = cls.methods.firstOrNull { it.name.equals("get$n", true) && it.parameterCount == 0 }?.invoke(decision)
                    if (v is Number) return v.toLong()
                }
                return 0L
            }
            val kind = strField("Action", "Type", "Intent", "Kind").uppercase(Locale.ROOT)
            val query = strField("Query", "Target", "Station", "Podcast", "Text")
            val deltaMs = longField("DeltaMs", "SeekDeltaMs", "OffsetMs"); val posMs = longField("PositionMs", "SeekToMs", "TargetMs")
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
        } catch (_: Throwable) { false }
    }

    fun applyJoiDecision(decision: Any?, speakConfirm: Boolean = false): Boolean = appContext?.let { applyJoiDecision(it, decision, speakConfirm) } ?: false

    private fun applyRawTextCommand(ctx: Context, raw: String, speakConfirm: Boolean): Boolean {
        val norm = normalizePl(raw); if (norm.isBlank()) return false
        when {
            norm.contains("pauza") || norm.contains("zatrzymaj") || norm == "stop" -> { pause(ctx); return true }
            norm.contains("wznow") || (norm.contains("graj") && norm.length <= 6) -> { resume(ctx); return true }
            norm.contains("nastepn") || norm.contains("kolejn") -> { nextStation(ctx); return true }
            norm.contains("poprzedn") -> { prevStation(ctx); return true }
        }
        val podMatch = Catalog.podcasts.firstOrNull { p -> norm.contains(normalizePl(p.name)) || p.keywords.any { norm.contains(normalizePl(it)) } }
        if (podMatch != null || norm.contains("podcast") || norm.contains("odcinek")) {
            if (podMatch != null) { playPodcast(ctx, podMatch, 0, true, speakConfirm); return true }
            val cleanQ = raw.replace(Regex("(?i)podcast|odcinek|włącz|puść"), "").trim()
            if (cleanQ.length >= 2) { bgPool.execute { OnlineCatalogRepository.searchPodcastsOnline(cleanQ).firstOrNull()?.let { playPodcast(ctx, it, 0, true, speakConfirm) } }; return true }
        }
        Catalog.radios.firstOrNull { r -> norm.contains(normalizePl(r.name)) || r.keywords.any { norm.contains(normalizePl(it)) } }?.let { playRadioPreset(ctx, it, speakConfirm); return true }
        bgPool.execute { searchAndPlayOnlineRadio(ctx, raw, speakConfirm) }
        return true
    }

    fun togglePlayPause(ctx: Context? = appContext) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        mainHandler.post {
            val p = ensurePlayer(appCtx)
            if (p.isPlaying) { saveCurrentPodcastBookmark(appCtx); p.pause() }
            else if (p.mediaItemCount > 0) p.play() else playPreset(appCtx, currentPresetIndex)
            notifyUiState()
        }
    }

    fun pause(ctx: Context? = appContext) { mainHandler.post { saveCurrentPodcastBookmark(ctx); player?.pause(); notifyUiState() } }
    fun resume(ctx: Context? = appContext) { val appCtx = ctx?.applicationContext ?: appContext ?: return; mainHandler.post { val p = ensurePlayer(appCtx); if (p.mediaItemCount > 0) p.play() else playPreset(appCtx, currentPresetIndex); notifyUiState() } }
    fun stop(ctx: Context? = appContext) = pause(ctx)
    fun seekRelativeMs(ctx: Context? = appContext, deltaMs: Long) { mainHandler.post { val p = player ?: return@post; val dur = p.duration; val t = max(0L, p.currentPosition + deltaMs); p.seekTo(if (dur > 0L) min(dur, t) else t); saveCurrentPodcastBookmark(ctx) } }
    fun seekRelativeMs(deltaMs: Long) = seekRelativeMs(appContext, deltaMs)
    fun seekToMs(ctx: Context? = appContext, posMs: Long) { mainHandler.post { player?.seekTo(max(0L, posMs)); saveCurrentPodcastBookmark(ctx) } }
    fun seekToMs(posMs: Long) = seekToMs(appContext, posMs)

    fun nextStation(ctx: Context? = appContext, speakConfirm: Boolean = false) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        val favs = FavoritesAndRecentsStore.getFavoriteRadios(appCtx).ifEmpty { Catalog.radios }
        val idx = (favs.indexOfFirst { it.name.equals(currentStationTitle, true) } + 1) % favs.size
        playRadioPreset(appCtx, favs.get(idx), speakConfirm)
    }

    fun prevStation(ctx: Context? = appContext, speakConfirm: Boolean = false) {
        val appCtx = ctx?.applicationContext ?: appContext ?: return
        val favs = FavoritesAndRecentsStore.getFavoriteRadios(appCtx).ifEmpty { Catalog.radios }
        val cur = favs.indexOfFirst { it.name.equals(currentStationTitle, true) }
        playRadioPreset(appCtx, favs.get(if (cur <= 0) favs.lastIndex else cur - 1), speakConfirm)
    }

    fun setPlaybackSpeed(speed: Float) { mainHandler.post { player?.playbackParameters = PlaybackParameters(speed.coerceIn(0.75f, 2.0f)); notifyUiState() } }
    fun jumpToRadioLiveEdge() { mainHandler.post { val p = player ?: return@post; if (!isPodcastMode) { p.seekToDefaultPosition(); p.play(); notifyUiState() } } }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var mediaLibrarySession: MediaLibrarySession? = null
    private val ioPool = Executors.newFixedThreadPool(4)
    private val itemRegistry = ConcurrentHashMap<String, MediaItem>()
    private val podcastLookup = ConcurrentHashMap<String, PodcastPreset>()
    private val episodeLookup = ConcurrentHashMap<String, Pair<PodcastPreset, EpisodeItem>>()
    private val radioLookup = ConcurrentHashMap<String, RadioPreset>()
    private val searchCache = ConcurrentHashMap<String, List<MediaItem>>()

    companion object {
        const val ROOT_ID = "ROOT"
        const val TAB_FAV_RADIOS = "TAB_FAV_RADIOS"
        const val TAB_RECENT_RADIOS = "TAB_RECENT_RADIOS"
        const val TAB_ALL_RADIOS = "TAB_ALL_RADIOS"
        const val TAB_PODCASTS_ROOT = "TAB_PODCASTS_ROOT"
        const val POD_FAVORITES = "POD_FAVORITES"
        const val POD_RECENT = "POD_RECENT"
        const val POD_CATALOG = "POD_CATALOG"
        const val ACTION_TOGGLE_FAVORITE = "ACTION_TOGGLE_FAVORITE"

        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val EXTRA_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val EXTRA_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val EXTRA_GROUP_TITLE = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        private const val STYLE_LIST = 1
        private const val STYLE_GRID = 2
    }

    override fun onCreate() {
        super.onCreate()
        FavoritesAndRecentsStore.ensureSeeded(this)
        val exo = RadioCommander.ensurePlayer(this)
        val forwarding = MajsterAutoForwardingPlayer(this, exo) { mediaLibrarySession }
        val pi = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val favCmd = SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY)
        val favBtn = CommandButton.Builder().setDisplayName("Ulubione").setSessionCommand(favCmd).setIconResId(android.R.drawable.btn_star_big_on).build()

        mediaLibrarySession = MediaLibrarySession.Builder(this, forwarding, LibraryCallback())
            .apply { if (pi != null) setSessionActivity(pi) }
            .setCustomLayout(ImmutableList.of(favBtn)).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaLibrarySession

    override fun onDestroy() {
        RadioCommander.saveCurrentPodcastBookmark(this)
        mediaLibrarySession?.release(); mediaLibrarySession = null; super.onDestroy()
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val base = super.onConnect(session, controller)
            val cmds = base.availableSessionCommands.buildUpon().add(SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY)).build()
            return MediaSession.ConnectionResult.accept(cmds, base.availablePlayerCommands)
        }

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            if (customCommand.customAction == ACTION_TOGGLE_FAVORITE) {
                val targetId = args.getString("media_id").orEmpty()
                val added: Boolean
                if (targetId.startsWith("pod_ch:")) {
                    val pod = podcastLookup.get(targetId)
                    added = if (pod != null) FavoritesAndRecentsStore.toggleFavoritePodcast(this@PlaybackService, pod) else false
                    mediaLibrarySession?.notifyChildrenChanged(POD_FAVORITES, 50, null)
                } else if (targetId.startsWith("radio_item:")) {
                    val r = radioLookup.get(targetId)
                    added = if (r != null) FavoritesAndRecentsStore.toggleFavoriteRadio(this@PlaybackService, r.name, r.subtitle, r.directUrls.firstOrNull().orEmpty(), r.artworkUrl) else false
                    mediaLibrarySession?.notifyChildrenChanged(TAB_FAV_RADIOS, 50, null)
                } else if (RadioCommander.isPodcastMode) {
                    val pod = RadioCommander.currentPodcastPreset ?: PodcastPreset(name = RadioCommander.currentStationTitle, artworkUrl = RadioCommander.currentArtworkUrl)
                    added = FavoritesAndRecentsStore.toggleFavoritePodcast(this@PlaybackService, pod)
                    mediaLibrarySession?.notifyChildrenChanged(POD_FAVORITES, 50, null)
                } else {
                    added = FavoritesAndRecentsStore.toggleFavoriteRadio(this@PlaybackService, RadioCommander.currentStationTitle, RadioCommander.currentStationSubtitle, RadioCommander.currentStreamUrl, RadioCommander.currentArtworkUrl)
                    mediaLibrarySession?.notifyChildrenChanged(TAB_FAV_RADIOS, 50, null)
                }
                val msg = if (added) "Dodano do ulubionych" else "Usunięto z ulubionych"
                RadioCommander.updateStatus(msg)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, Bundle().apply { putBoolean("added", added); putString("message", msg) }))
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
            val ev: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
            if (ev != null) {
                val code = ev.keyCode
                val isSingleTapKey = code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_MEDIA_PLAY || code == KeyEvent.KEYCODE_MEDIA_PAUSE || code == KeyEvent.KEYCODE_HEADSETHOOK
                val pkg = controllerInfo.packageName
                val fromSystemOrCar = isCarUiMode(this@PlaybackService) || pkg == packageName || pkg.contains("systemui", true) || pkg.contains("gearhead", true) || pkg.contains("car", true)
                if (isSingleTapKey && !fromSystemOrCar && hasBluetoothHeadsetConnected(this@PlaybackService)) {
                    if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) JoiAssistant.triggerHeadsetTouchListen(this@PlaybackService)
                    return true
                }
            }
            return super.onMediaButtonEvent(session, controllerInfo, intent)
        }

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> {
            val extras = Bundle().apply { putBoolean(EXTRA_SEARCH_SUPPORTED, true); putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST); putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST) }
            val root = MediaItem.Builder().setMediaId(ROOT_ID).setMediaMetadata(MediaMetadata.Builder().setTitle("MajsterRadio").setIsBrowsable(true).setIsPlayable(false).build()).build()
            return Futures.immediateFuture(LibraryResult.ofItem(root, LibraryParams.Builder().setExtras(extras).build()))
        }

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            ioPool.execute {
                try {
                    val items: List<MediaItem> = when (parentId) {
                        ROOT_ID -> listOf(
                            buildFolder(TAB_FAV_RADIOS, "Ulubione", "Ulubione stacje", "FAV", STYLE_GRID),
                            buildFolder(TAB_RECENT_RADIOS, "Ostatnio", "Ostatnio słuchane", "REC", STYLE_LIST),
                            buildFolder(TAB_ALL_RADIOS, "Radio", "Katalog polskich stacji", "RADIO", STYLE_LIST),
                            buildFolder(TAB_PODCASTS_ROOT, "Podcasty", "Ulubione, ostatnio i katalog", "POD", STYLE_LIST)
                        )
                        TAB_FAV_RADIOS -> FavoritesAndRecentsStore.getFavoriteRadios(this@PlaybackService).map { buildRadioItem(it) }
                        TAB_RECENT_RADIOS -> FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService).map { buildRadioItem(it) }
                        TAB_ALL_RADIOS -> OnlineCatalogRepository.radioCategories.map { buildFolder(it.id, it.title, "Polskie stacje online", "RADIO", STYLE_LIST, "Kategorie Radia") } + Catalog.radios.sortedBy { it.name }.map { buildRadioItem(it, "Szybki wybór A–Z") }
                        TAB_PODCASTS_ROOT -> listOf(
                            buildFolder(POD_FAVORITES, "Ulubione", "Twoje kanały podcastowe", "FAV", STYLE_GRID),
                            buildFolder(POD_RECENT, "Ostatnio", "Wznów od zapisanej minuty", "REC", STYLE_LIST),
                            buildFolder(POD_CATALOG, "Katalog", "Top Polska i kategorie tematyczne", "CAT", STYLE_LIST)
                        )
                        POD_FAVORITES -> FavoritesAndRecentsStore.getFavoritePodcasts(this@PlaybackService).map { buildPodcastFolder(it) }
                        POD_RECENT -> PodcastHistoryStore.getRecentList(this@PlaybackService).map { buildSavedProgressItem(it) }
                        POD_CATALOG -> OnlineCatalogRepository.podcastCategories.map { buildFolder(it.id, it.title, "Kanały HD", "POD", STYLE_GRID, "Kategorie Podcastów") }
                        else -> when {
                            parentId.startsWith("RCAT_") -> OnlineCatalogRepository.getRadiosForCategory(parentId).map { buildRadioItem(it) }
                            parentId.startsWith("PCAT_") -> OnlineCatalogRepository.getPodcastsForCategory(parentId).map { buildPodcastFolder(it) }
                            parentId.startsWith("pod_ch:") -> {
                                val pod = podcastLookup.get(parentId)
                                if (pod != null) OnlineCatalogRepository.fetchEpisodes(pod, 65).map { buildEpisodeItem(pod, it) } else emptyList()
                            }
                            else -> emptyList()
                        }
                    }
                    future.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                } catch (_: Throwable) { future.set(LibraryResult.ofItemList(ImmutableList.of(), params)) }
            }
            return future
        }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
            ioPool.execute {
                val raw = query.trim()
                val radioOnly = raw.startsWith("RADIO::")
                val podcastOnly = raw.startsWith("PODCAST::")
                val q = raw.removePrefix("RADIO::").removePrefix("PODCAST::").trim()
                val radios = if (podcastOnly || q.isBlank()) emptyList() else OnlineCatalogRepository.searchRadiosOnline(q).take(40).map { buildRadioItem(it, "Stacje radiowe") }
                val pods = if (radioOnly || q.isBlank()) emptyList() else OnlineCatalogRepository.searchPodcastsOnline(q).take(40).map { buildPodcastFolder(it, "Podcasty") }
                val all = radios + pods
                searchCache.put(raw, all)
                session.notifySearchResultChanged(browser, query, all.size, params)
            }
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(searchCache.get(query.trim()).orEmpty()), params))
        }

        override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val first = mediaItems.firstOrNull()
            if (first != null) {
                val id = first.mediaId
                when {
                    id.startsWith("radio_item:") -> radioLookup.get(id)?.let { r -> RadioCommander.playRadioPreset(this@PlaybackService, r, false) }
                    id.startsWith("ep_item:") -> episodeLookup.get(id)?.let { (pod, ep) ->
                        RadioCommander.playPodcastEpisode(this@PlaybackService, pod, ep, true, false)
                        val resumeMs = PodcastHistoryStore.getSavedPositionMs(this@PlaybackService, ep.guid.ifBlank { ep.audioUrl })
                        val resolved = itemRegistry.get(id) ?: first
                        return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(listOf(resolved), 0, if (resumeMs > 3_000L) resumeMs else C.TIME_UNSET))
                    }
                    id.startsWith("saved_ep:") -> {
                        val saved = PodcastHistoryStore.getRecentList(this@PlaybackService).firstOrNull { "saved_ep:${it.episodeKey}" == id }
                        if (saved != null) {
                            val pod = PodcastPreset(name = saved.podcastName, artworkUrl = saved.artworkUrl, accentHex = saved.accentHex)
                            val ep = EpisodeItem(title = saved.episodeTitle, audioUrl = saved.audioUrl, podcastName = saved.podcastName, shortDescription = saved.shortDesc, description = saved.shortDesc, artworkUrl = saved.artworkUrl, guid = saved.episodeKey)
                            RadioCommander.playPodcastEpisode(this@PlaybackService, pod, ep, true, false)
                        }
                    }
                }
            }
            val resolvedList = mediaItems.map { itemRegistry.get(it.mediaId) ?: it }
            return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(resolvedList, max(0, startIndex), startPositionMs))
        }

        override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> {
            return Futures.immediateFuture(mediaItems.map { itemRegistry.get(it.mediaId) ?: it }.toMutableList())
        }

        private fun buildFolder(id: String, title: String, subtitle: String, iconKind: String, playableStyle: Int, group: String = ""): MediaItem {
            val ex = Bundle().apply { putInt(EXTRA_PLAYABLE_HINT, playableStyle); putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST); if (group.isNotBlank()) putString(EXTRA_GROUP_TITLE, group) }
            val md = MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setIsBrowsable(true).setIsPlayable(false)
                .setArtworkData(CarArtGenerator.getTabIconPng(iconKind), MediaMetadata.PICTURE_TYPE_FRONT_COVER).setExtras(ex).build()
            return MediaItem.Builder().setMediaId(id).setMediaMetadata(md).build()
        }

        private fun buildRadioItem(r: RadioPreset, group: String = ""): MediaItem {
            val id = "radio_item:${normalizePl(r.name)}_${r.directUrls.firstOrNull().hashCode()}"
            radioLookup.put(id, r)
            val isFav = FavoritesAndRecentsStore.isFavoriteRadio(this@PlaybackService, r.name)
            val ex = Bundle().apply { if (group.isNotBlank()) putString(EXTRA_GROUP_TITLE, group); putBoolean("is_favorite", isFav); putBoolean("is_podcast", false); putString("fav_key_name", r.name) }
            val md = MediaMetadata.Builder().setTitle(r.name).setSubtitle(r.subtitle).setIsBrowsable(false).setIsPlayable(true)
                .setArtworkData(CarArtGenerator.getBrandCoverBytes(r.name, false), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .apply { if (r.artworkUrl.startsWith("http", true)) setArtworkUri(Uri.parse(r.artworkUrl)) }.setExtras(ex).build()
            val item = MediaItem.Builder().setMediaId(id).setUri(r.directUrls.firstOrNull().orEmpty()).setMediaMetadata(md).build()
            itemRegistry.put(id, item); return item
        }

        private fun buildPodcastFolder(pod: PodcastPreset, group: String = ""): MediaItem {
            val id = "pod_ch:${normalizePl(pod.name)}_${pod.rssUrls.firstOrNull().orEmpty().hashCode()}"
            podcastLookup.put(id, pod)
            val isFav = FavoritesAndRecentsStore.isFavoritePodcast(this@PlaybackService, pod.name)
            val ex = Bundle().apply { putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST); if (group.isNotBlank()) putString(EXTRA_GROUP_TITLE, group); putBoolean("is_favorite", isFav); putBoolean("is_podcast", true); putString("fav_key_name", pod.name) }
            val md = MediaMetadata.Builder().setTitle(pod.name).setSubtitle(pod.subtitle).setIsBrowsable(true).setIsPlayable(false)
                .setArtworkData(CarArtGenerator.getBrandCoverBytes(pod.name, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .apply { if (pod.artworkUrl.startsWith("http", true)) setArtworkUri(Uri.parse(pod.artworkUrl)) }.setExtras(ex).build()
            return MediaItem.Builder().setMediaId(id).setMediaMetadata(md).build()
        }

        private fun buildEpisodeItem(pod: PodcastPreset, ep: EpisodeItem): MediaItem {
            val id = "ep_item:${ep.guid.hashCode()}_${ep.audioUrl.hashCode()}"
            episodeLookup.put(id, pod to ep)
            val savedMs = PodcastHistoryStore.getSavedPositionMs(this@PlaybackService, ep.guid.ifBlank { ep.audioUrl })
            val metaLine = listOfNotNull(ep.pubDate.takeIf { it.isNotBlank() }, ep.durationLabel.takeIf { it.isNotBlank() }, if (savedMs > 15_000L) "↺ od ${savedMs / 60_000L} min" else null).joinToString(" • ")
            val isFav = FavoritesAndRecentsStore.isFavoritePodcast(this@PlaybackService, pod.name)
            val ex = Bundle().apply {
                putString("short_desc", ep.shortDescription); putString("full_description", ep.description)
                putString("meta_line", metaLine); putLong("duration_sec", ep.durationSec)
                putLong("saved_pos_ms", savedMs); putString("podcast_name", pod.name)
                putBoolean("is_favorite", isFav); putBoolean("is_podcast", true); putString("fav_key_name", pod.name)
            }
            val art = ep.artworkUrl.ifBlank { pod.artworkUrl }
            val md = MediaMetadata.Builder().setTitle(ep.title).setSubtitle(metaLine.ifBlank { pod.name }).setDescription(ep.shortDescription)
                .setIsBrowsable(false).setIsPlayable(true)
                .setArtworkData(CarArtGenerator.getBrandCoverBytes(pod.name, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .apply { if (art.startsWith("http", true)) setArtworkUri(Uri.parse(art)) }.setExtras(ex).build()
            val item = MediaItem.Builder().setMediaId(id).setUri(ep.audioUrl).setMediaMetadata(md).build()
            itemRegistry.put(id, item); return item
        }

        private fun buildSavedProgressItem(s: SavedProgress): MediaItem {
            val id = "saved_ep:${s.episodeKey}"
            val meta = "${s.podcastName} • ↺ od ${max(1L, s.positionMs / 60_000L)} min"
            val isFav = FavoritesAndRecentsStore.isFavoritePodcast(this@PlaybackService, s.podcastName)
            val ex = Bundle().apply { putString("short_desc", s.shortDesc); putString("meta_line", meta); putLong("saved_pos_ms", s.positionMs); putBoolean("is_favorite", isFav); putBoolean("is_podcast", true); putString("fav_key_name", s.podcastName) }
            val md = MediaMetadata.Builder().setTitle(s.episodeTitle).setSubtitle(meta).setDescription(s.shortDesc).setIsBrowsable(false).setIsPlayable(true)
                .setArtworkData(CarArtGenerator.getBrandCoverBytes(s.podcastName, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .apply { if (s.artworkUrl.startsWith("http", true)) setArtworkUri(Uri.parse(s.artworkUrl)) }.setExtras(ex).build()
            val item = MediaItem.Builder().setMediaId(id).setUri(s.audioUrl).setMediaMetadata(md).build()
            itemRegistry.put(id, item); return item
        }
    }
}

class VoiceGuardService : Service() {
    companion object {
        private const val CH_ID = "majster_voice_guard_ch"
        private val running = AtomicBoolean(false)
        @Volatile var guardEnabled: Boolean = false
        @Volatile var pausedForActiveJoi: Boolean = false
        val isActive: Boolean get() = running.get()

        fun start(ctx: Context) {
            guardEnabled = true
            val appCtx = ctx.applicationContext
            appCtx.getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("guard_on", true).apply()
            ContextCompat.startForegroundService(appCtx, Intent(appCtx, VoiceGuardService::class.java))
            appCtx.sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(appCtx.packageName))
        }

        fun stop(ctx: Context) {
            guardEnabled = false; running.set(false)
            val appCtx = ctx.applicationContext
            appCtx.getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("guard_on", false).apply()
            appCtx.stopService(Intent(appCtx, VoiceGuardService::class.java))
            appCtx.sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(appCtx.packageName))
        }
    }

    private var worker: Thread? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        startForeground(4049, buildNotification())
        guardEnabled = true
        if (running.compareAndSet(false, true)) worker = Thread({ standbyLoop() }, "VoiceGuardLoop").apply { isDaemon = true; start() }
        return START_STICKY
    }

    override fun onDestroy() { guardEnabled = false; running.set(false); worker?.interrupt(); worker = null; super.onDestroy() }

    private fun standbyLoop() {
        val sr = 16_000
        val minBuf = max(AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 3200)
        val buf = ShortArray(minBuf / 2)
        var lastWakeMs = 0L

        while (running.get() && !Thread.currentThread().isInterrupted) {
            if (pausedForActiveJoi) { try { Thread.sleep(350L) } catch (_: InterruptedException) { break }; continue }
            var rec: AudioRecord? = null; var aec: AcousticEchoCanceler? = null
            try {
                val btOrWired = hasExternalAudioOutput(this)
                val src = if (btOrWired) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_RECOGNITION
                rec = AudioRecord(src, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
                if (rec.state != AudioRecord.STATE_INITIALIZED) { Thread.sleep(1500L); continue }
                if (!btOrWired && AcousticEchoCanceler.isAvailable()) aec = try { AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } } catch (_: Throwable) { null }
                rec.startRecording()
                var triggered = false
                while (running.get() && !pausedForActiveJoi && !triggered && !Thread.currentThread().isInterrupted) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        var sum = 0.0
                        for (i in 0 until n) { val v = buf.get(i).toDouble(); sum += v * v }
                        val rms = sqrt(sum / n)
                        val now = System.currentTimeMillis()
                        val threshold = if (RadioCommander.isPlaying && !btOrWired) 7200.0 else 4600.0
                        if (rms > threshold && now - lastWakeMs > 4_000L) {
                            lastWakeMs = now
                            triggered = true
                        }
                    }
                }
                try { aec?.release() } catch (_: Throwable) {}; aec = null
                try { rec.stop() } catch (_: Throwable) {}
                try { rec.release() } catch (_: Throwable) {}; rec = null

                if (triggered && running.get()) {
                    pausedForActiveJoi = true
                    Handler(Looper.getMainLooper()).post { triggerJoiWakeFromBackground(this@VoiceGuardService) }
                    Thread.sleep(5_800L)
                    pausedForActiveJoi = false
                }
            } catch (_: InterruptedException) { break }
            catch (_: Throwable) { try { Thread.sleep(1000L) } catch (_: InterruptedException) { break } }
            finally {
                try { aec?.release() } catch (_: Throwable) {}
                try { rec?.stop() } catch (_: Throwable) {}
                try { rec?.release() } catch (_: Throwable) {}
            }
        }
    }

    private fun triggerJoiWakeFromBackground(ctx: Context) {
        try {
            val cls = JoiAssistant::class.java
            val names = listOf("onBackgroundWakeDetected", "triggerBackgroundListen", "triggerHeadsetTouchListen", "startListening", "triggerManualListen")
            for (nm in names) {
                val m = cls.methods.firstOrNull { it.name.equals(nm, true) && it.parameterCount == 1 && Context::class.java.isAssignableFrom(it.parameterTypes.get(0)) }
                if (m != null) { m.invoke(JoiAssistant, ctx); return }
            }
            JoiAssistant.triggerHeadsetTouchListen(ctx)
        } catch (_: Throwable) {}
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CH_ID, "Joi Tryb Tło", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun buildNotification(): Notification = NotificationCompat.Builder(this, CH_ID)
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentTitle("MajsterRadio • Tryb Tło aktywny")
        .setContentText("Powiedz komendę dla Joi (wyłącz pigułką TŁO)")
        .setOngoing(true).build()
}

fun isCarUiMode(ctx: Context): Boolean {
    val um = ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager ?: return false
    return um.currentModeType == Configuration.UI_MODE_TYPE_CAR
}

fun hasBluetoothHeadsetConnected(ctx: Context): Boolean {
    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    return am.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
    }
}

private fun hasExternalAudioOutput(ctx: Context): Boolean {
    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }
}

private fun hasActiveNetwork(ctx: Context): Boolean = try {
    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val net = cm.activeNetwork
    val caps = if (net != null) cm.getNetworkCapabilities(net) else null
    caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
} catch (_: Throwable) { true }

fun JoiAssistant.normalizePl(input: String?): String = pl.majsterradio.normalizePl(input)

private fun normalizePl(input: String?): String {
    if (input.isNullOrBlank()) return ""
    val sb = StringBuilder(input.length)
    for (ch in input.lowercase(Locale.ROOT)) {
        sb.append(when (ch) {
            'ą' -> 'a'; 'ć' -> 'c'; 'ę' -> 'e'; 'ł' -> 'l'; 'ń' -> 'n'
            'ó' -> 'o'; 'ś' -> 's'; 'ź', 'ż' -> 'z'; else -> ch
        })
    }
    return sb.toString().trim()
}
