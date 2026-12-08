package pl.majsterradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
import android.util.Xml
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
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
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

data class RadioPreset(
    val code: String,
    val name: String,
    val subtitle: String,
    val directUrls: List<String>,
    val keywords: List<String> = emptyList(),
    val artworkUrl: String = ""
)

data class PodcastPreset(
    val name: String,
    val subtitle: String = "",
    val rssUrls: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val artworkUrl: String = "",
    val appleId: String = "",
    val code: String = ""
)

data class EpisodeItem(
    val title: String,
    val audioUrl: String,
    val pubDate: String = "",
    val pubEpochMs: Long = 0L,
    val durationSec: Long = 0L,
    val description: String = "",
    val artworkUrl: String = "",
    val episodeNumber: Int? = null
)

data class SavedProgress(
    val episodeKey: String = "",
    val podcastName: String = "",
    val episodeTitle: String = "",
    val audioUrl: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val updatedAt: Long = updatedAtMs,
    val artworkUrl: String = "",
    val accentHex: String = "#00E5FF"
)

object Catalog {
    val radios: List<RadioPreset> = listOf(
        RadioPreset("357", "Radio 357", "Polskie radio autorskie", listOf("https://stream.rcs.revma.com/ye5kghkgcm0uv"), listOf("357", "trzy piec siedem")),
        RadioPreset("ns", "Radio Nowy Świat", "Muzyka i publicystyka", listOf("https://stream.rcs.revma.com/ypqt40u0x1zuv"), listOf("nowy swiat", "rns")),
        RadioPreset("tokfm", "TOK FM", "Pierwsze radio informacyjne", listOf("https://radiostream.pl/tuba10-1.mp3"), listOf("tok", "tok fm")),
        RadioPreset("rmf24", "RMF24", "Fakty i muzyka na żywo", listOf("https://rs6-krk2.rmfstream.pl/RMF24"), listOf("rmf 24", "rmf24")),
        RadioPreset("rmffm", "RMF FM", "Najlepsza muzyka", listOf("https://rs6-krk2.rmfstream.pl/RMFFM48"), listOf("rmf", "rmf fm")),
        RadioPreset("zet", "Radio ZET", "Siła muzyki", listOf("https://zt.cdn.eurozet.pl/zet-net.mp3"), listOf("zet", "radio zet")),
        RadioPreset("anty", "Antyradio", "Najlepszy rock na świecie", listOf("https://an.cdn.eurozet.pl/ant-waw.mp3"), listOf("antyradio", "rock")),
        RadioPreset("eskarock", "Eska ROCK", "Rock bez kompromisów", listOf("https://ic1.smcdn.pl/5380-1.mp3"), listOf("eska rock")),
        RadioPreset("pr1", "Polskie Radio Jedynka", "Program 1 Polskiego Radia", listOf("https://stream11.polskieradio.pl/pr1/pr1.sdp/playlist.m3u8", "http://stream3.polskieradio.pl:8900/"), listOf("jedynka", "program pierwszy")),
        RadioPreset("pr3", "Polskie Radio Trójka", "Program 3 Polskiego Radia", listOf("https://stream13.polskieradio.pl/pr3/pr3.sdp/playlist.m3u8", "http://stream3.polskieradio.pl:8904/"), listOf("trojka", "program trzeci")),
        RadioPreset("pr24", "Polskie Radio 24", "Informacje przez całą dobę", listOf("https://stream14.polskieradio.pl/pr24/pr24.sdp/playlist.m3u8", "http://stream3.polskieradio.pl:8080/"), listOf("polskie radio 24", "pr24")),
        RadioPreset("rmfclassic", "RMF Classic", "Muzyka filmowa i klasyczna", listOf("https://rs6-krk2.rmfstream.pl/RMFCLASSIC48"), listOf("classic", "rmf classic")),
        RadioPreset("chillizet", "Chillizet", "Chillout & Jazz", listOf("https://ch.cdn.eurozet.pl/chi-net.mp3"), listOf("chillizet", "chilli")),
        RadioPreset("kampus", "Radio Kampus 97,1 FM", "Alternatywna Warszawa", listOf("https://stream.radiokampus.fm/kampus"), listOf("kampus"))
    )

    val podcasts: List<PodcastPreset> = listOf(
        PodcastPreset("Przemek Górczyk Podcast", "Rozmowy z ekspertami i ciekawymi ludźmi", listOf("https://anchor.fm/s/1389535c/podcast/rss"), listOf("gorczyk", "przemek gorczyk"), appleId = "1570490820", code = "gorczyk"),
        PodcastPreset("Raport o stanie świata", "Dariusz Rosiak • Świat i geopolityka", listOf("https://feeds.megaphone.fm/raportostanieswiata", "https://raportostanieswiata.pl/feed/podcast/"), listOf("rosiak", "raport o stanie swiata"), appleId = "1501667426", code = "raport"),
        PodcastPreset("Dział Zagraniczny", "Maciej Okraszewski • Wydarzenia ze świata", listOf("https://feeds.acast.com/public/shows/dzial-zagraniczny"), listOf("dzial zagraniczny", "okraszewski"), appleId = "1482041227", code = "dzial"),
        PodcastPreset("Na Wschód od Bliskiego Wschodu", "dr Wojciech Szewko • Bliski Wschód i geopolityka", emptyList(), listOf("szewko", "wojciech szewko", "bliski wschod"), appleId = "1586506704", code = "szewko"),
        PodcastPreset("Dudek o Historii", "prof. Antoni Dudek • Historia najnowsza Polski", emptyList(), listOf("dudek", "antoni dudek", "dudek o historii"), code = "dudek"),
        PodcastPreset("Didaskalia", "Patrycjusz Wyżga • Polityka, gospodarka, świat", emptyList(), listOf("didaskalia", "wyzga"), code = "didaskalia"),
        PodcastPreset("Kryminatorium", "Marcin Myszka • Najciekawsze sprawy kryminalne", listOf("https://feeds.megaphone.fm/kryminatorium"), listOf("kryminatorium", "myszka"), appleId = "1409866702", code = "kryminatorium"),
        PodcastPreset("Nauka. To Lubię", "dr Tomasz Rożek • Nauka i kosmos", emptyList(), listOf("nauka to lubie", "tomasz rozek", "rozek"), code = "rozek"),
        PodcastPreset("Radio Naukowe", "Karolina Głowacka • Rozmowy z naukowcami", emptyList(), listOf("radio naukowe", "glowacka"), appleId = "1540328312", code = "radionaukowe"),
        PodcastPreset("Podsiadło Kotarski Podcast", "Dawid Podsiadło & Radek Kotarski", emptyList(), listOf("podsiadlo", "kotarski"), code = "podsiadlo"),
        PodcastPreset("Żurnalista – Rozmowy bez kompromisów", "Długie wywiady i biografie", emptyList(), listOf("zurnalista"), code = "zurnalista"),
        PodcastPreset("Historia Realna", "Piotr Zychowicz • Historia i geopolityka", emptyList(), listOf("historia realna", "zychowicz"), code = "zychowicz")
    )
}

object FavoritesAndRecentsStore {
    private const val PREFS = "majster_favs_recents_v3"
    private const val KEY_FAV_RADIOS = "fav_radios"
    private const val KEY_FAV_PODCASTS = "fav_podcasts"
    private const val KEY_REC_RADIOS = "rec_radios"

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isFavoriteRadio(ctx: Context, name: String): Boolean {
        val target = normalizePl(name)
        if (target.isBlank()) return false
        return getFavoriteRadios(ctx).any { normalizePl(it.name) == target }
    }

    fun toggleFavoriteRadio(ctx: Context, name: String, subtitle: String, streamUrl: String, artworkUrl: String): Boolean {
        val current = getFavoriteRadios(ctx).toMutableList()
        val target = normalizePl(name)
        val existingIdx = current.indexOfFirst { normalizePl(it.name) == target }
        val added = if (existingIdx >= 0) {
            current.removeAt(existingIdx)
            false
        } else {
            current.add(0, RadioPreset("fav_${System.currentTimeMillis()}", name, subtitle, listOf(streamUrl), emptyList(), artworkUrl))
            true
        }
        saveRadios(ctx, KEY_FAV_RADIOS, current)
        return added
    }

    fun getFavoriteRadios(ctx: Context): List<RadioPreset> = loadRadios(ctx, KEY_FAV_RADIOS)

    fun addRecentRadio(ctx: Context, name: String, subtitle: String, streamUrl: String, artworkUrl: String) {
        if (name.isBlank() || streamUrl.isBlank()) return
        val current = loadRadios(ctx, KEY_REC_RADIOS).toMutableList()
        val target = normalizePl(name)
        current.removeAll { normalizePl(it.name) == target }
        current.add(0, RadioPreset("rec_${System.currentTimeMillis()}", name, subtitle, listOf(streamUrl), emptyList(), artworkUrl))
        saveRadios(ctx, KEY_REC_RADIOS, current.take(25))
    }

    fun getRecentRadios(ctx: Context): List<RadioPreset> = loadRadios(ctx, KEY_REC_RADIOS)

    fun isFavoritePodcast(ctx: Context, name: String): Boolean {
        val target = normalizePl(name)
        if (target.isBlank()) return false
        return getFavoritePodcasts(ctx).any { normalizePl(it.name) == target }
    }

    fun toggleFavoritePodcast(ctx: Context, preset: PodcastPreset): Boolean {
        val current = getFavoritePodcasts(ctx).toMutableList()
        val target = normalizePl(preset.name)
        val idx = current.indexOfFirst { normalizePl(it.name) == target }
        val added = if (idx >= 0) {
            current.removeAt(idx)
            false
        } else {
            current.add(0, preset)
            true
        }
        val arr = JSONArray()
        for (p in current) {
            val o = JSONObject()
            o.put("name", p.name)
            o.put("subtitle", p.subtitle)
            o.put("artworkUrl", p.artworkUrl)
            o.put("appleId", p.appleId)
            o.put("code", p.code)
            val rssArr = JSONArray()
            p.rssUrls.forEach { rssArr.put(it) }
            o.put("rssUrls", rssArr)
            arr.put(o)
        }
        prefs(ctx).edit().putString(KEY_FAV_PODCASTS, arr.toString()).apply()
        return added
    }

    fun getFavoritePodcasts(ctx: Context): List<PodcastPreset> {
        val raw = prefs(ctx).getString(KEY_FAV_PODCASTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<PodcastPreset>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val rssList = ArrayList<String>()
                val rssArr = o.optJSONArray("rssUrls")
                if (rssArr != null) {
                    for (j in 0 until rssArr.length()) {
                        val u = rssArr.optString(j)
                        if (u.isNotBlank()) rssList.add(u)
                    }
                }
                list.add(
                    PodcastPreset(
                        name = o.optString("name"),
                        subtitle = o.optString("subtitle"),
                        rssUrls = rssList,
                        artworkUrl = o.optString("artworkUrl"),
                        appleId = o.optString("appleId"),
                        code = o.optString("code")
                    )
                )
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveRadios(ctx: Context, key: String, list: List<RadioPreset>) {
        val arr = JSONArray()
        for (r in list) {
            val stream = r.directUrls.firstOrNull().orEmpty()
            if (r.name.isBlank() || stream.isBlank()) continue
            val o = JSONObject()
            o.put("code", r.code)
            o.put("name", r.name)
            o.put("subtitle", r.subtitle)
            o.put("streamUrl", stream)
            o.put("artworkUrl", r.artworkUrl)
            arr.put(o)
        }
        prefs(ctx).edit().putString(key, arr.toString()).apply()
    }

    private fun loadRadios(ctx: Context, key: String): List<RadioPreset> {
        val raw = prefs(ctx).getString(key, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<RadioPreset>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val url = o.optString("streamUrl")
                if (url.isNotBlank()) {
                    out.add(
                        RadioPreset(
                            code = o.optString("code", "r_$i"),
                            name = o.optString("name"),
                            subtitle = o.optString("subtitle"),
                            directUrls = listOf(url),
                            artworkUrl = o.optString("artworkUrl")
                        )
                    )
                }
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }
}

object PodcastHistoryStore {
    private const val PREFS = "majster_podcast_progress_v2"

    fun keyFor(podcastName: String, audioUrl: String): String =
        "${normalizePl(podcastName)}_${audioUrl.hashCode()}"

    fun saveProgress(ctx: Context, item: SavedProgress) {
        val key = item.episodeKey.ifBlank { keyFor(item.podcastName, item.audioUrl) }
        val o = JSONObject().apply {
            put("episodeKey", key)
            put("podcastName", item.podcastName)
            put("episodeTitle", item.episodeTitle)
            put("audioUrl", item.audioUrl)
            put("positionMs", item.positionMs)
            put("durationMs", item.durationMs)
            put("updatedAtMs", item.updatedAt)
            put("artworkUrl", item.artworkUrl)
            put("accentHex", item.accentHex)
        }
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("ep_$key", o.toString()).apply()
    }

    fun save(ctx: Context, item: SavedProgress) {
        saveProgress(ctx, item)
    }

    fun save(item: SavedProgress) {
        val c = RadioCommander.appContext ?: return
        saveProgress(c, item)
    }

    fun getRecentEpisodes(ctx: Context, limit: Int = 25): List<SavedProgress> {
        val all = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        val list = ArrayList<SavedProgress>()
        for ((k, v) in all) {
            if (!k.startsWith("ep_") || v !is String) continue
            try {
                val o = JSONObject(v)
                list.add(
                    SavedProgress(
                        episodeKey = o.optString("episodeKey"),
                        podcastName = o.optString("podcastName"),
                        episodeTitle = o.optString("episodeTitle"),
                        audioUrl = o.optString("audioUrl"),
                        positionMs = o.optLong("positionMs"),
                        durationMs = o.optLong("durationMs"),
                        updatedAtMs = o.optLong("updatedAtMs"),
                        artworkUrl = o.optString("artworkUrl"),
                        accentHex = o.optString("accentHex", "#00E5FF")
                    )
                )
            } catch (_: Throwable) {}
        }
        return list.sortedByDescending { it.updatedAtMs }.take(limit)
    }

    fun findSavedPositionMs(ctx: Context, podcastName: String, audioUrl: String): Long {
        val key = keyFor(podcastName, audioUrl)
        val raw = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("ep_$key", null) ?: return 0L
        return try {
            val o = JSONObject(raw)
            val pos = o.optLong("positionMs", 0L)
            val dur = o.optLong("durationMs", 0L)
            if (dur > 0L && pos > dur - 25_000L) 0L else pos
        } catch (_: Throwable) {
            0L
        }
    }
}

object OnlineCatalogRepository {
    data class CategoryDef(val id: String, val title: String, val queries: List<String>, val bannedTerms: List<String> = emptyList())

    val categories: List<CategoryDef> = listOf(
        CategoryDef("top_pl", "Top Polska", listOf("podcast polska", "rozmowy podcast")),
        CategoryDef("news", "Wiadomości i Świat", listOf("raport o stanie świata", "geopolityka podcast", "polityka polska podcast", "dział zagraniczny")),
        CategoryDef("talk", "Rozmowy i Wywiady", listOf("przemek górczyk", "rozmowy wywiady podcast", "imponderabilia", "żurnalista")),
        CategoryDef("science", "Nauka i Kosmos", listOf("nauka to lubię", "radio naukowe", "kosmos fizyka podcast", "wszechnica"), bannedTerms = listOf("cejrowski", "horoskop", "ezoteryk")),
        CategoryDef("history", "Historia", listOf("dudek o historii", "historia realna", "podcast historyczny", "historia polski")),
        CategoryDef("crime", "Kryminał", listOf("kryminatorium", "true crime polska", "zagadki kryminalne", "śledztwo podcast")),
        CategoryDef("tech", "Technologia i AI", listOf("technologia podcast", "sztuczna inteligencja podcast", "cyberbezpieczeństwo"), bannedTerms = listOf("cejrowski"))
    )

    private val radioCache = ConcurrentHashMap<String, List<RadioPreset>>()
    private val podcastCache = ConcurrentHashMap<String, List<PodcastPreset>>()
    private val rssResolvedCache = ConcurrentHashMap<String, String>()

    fun searchRadiosOnline(query: String): List<RadioPreset> {
        val q = query.trim()
        if (q.isBlank()) return Catalog.radios
        val cacheKey = "q_${normalizePl(q)}"
        radioCache.get(cacheKey)?.let { return it }

        val localMatches = Catalog.radios.filter {
            normalizePl(it.name).contains(normalizePl(q)) ||
                it.keywords.any { kw -> normalizePl(kw).contains(normalizePl(q)) }
        }

        val remote = ArrayList<RadioPreset>()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val mirrors = listOf("de1.api.radio-browser.info", "fi1.api.radio-browser.info", "nl1.api.radio-browser.info")
        for (host in mirrors) {
            try {
                val url = "https://$host/json/stations/search?name=$encoded&limit=45&hidebroken=true&order=clickcount&reverse=true"
                val body = httpGetText(url)
                if (body.isNotBlank()) {
                    val arr = JSONArray(body)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val name = o.optString("name").trim()
                        val stream = o.optString("url_resolved").ifBlank { o.optString("url") }.trim()
                        if (name.isBlank() || stream.isBlank() || !stream.startsWith("http")) continue
                        val country = o.optString("countrycode", "PL")
                        val tags = o.optString("tags").split(",").take(2).joinToString(" • ").ifBlank { "Radio internetowe ($country)" }
                        remote.add(
                            RadioPreset(
                                code = "rb_${stream.hashCode()}",
                                name = name,
                                subtitle = tags,
                                directUrls = listOf(stream),
                                artworkUrl = o.optString("favicon")
                            )
                        )
                    }
                    break
                }
            } catch (_: Throwable) {}
        }

        val combined = LinkedHashMap<String, RadioPreset>()
        for (r in localMatches + remote) {
            val k = normalizePl(r.name)
            if (k.isNotBlank() && !combined.containsKey(k)) combined.put(k, r)
        }
        val out = combined.values.toList()
        if (out.isNotEmpty()) radioCache.put(cacheKey, out)
        return out
    }

    fun getCategoryPodcasts(catId: String): List<PodcastPreset> {
        podcastCache.get("cat_$catId")?.let { return it }
        if (catId == "top_pl") {
            val top = fetchAppleTopPoland()
            if (top.isNotEmpty()) {
                podcastCache.put("cat_$catId", top)
                return top
            }
        }
        val def = categories.firstOrNull { it.id == catId } ?: categories.first()
        val merged = LinkedHashMap<String, PodcastPreset>()
        for (term in def.queries) {
            for (p in queryItunesPodcasts(term, 45)) {
                val hay = normalizePl("${p.name} ${p.subtitle}")
                if (def.bannedTerms.any { hay.contains(normalizePl(it)) }) continue
                val key = normalizePl(p.name)
                if (key.isNotBlank() && !merged.containsKey(key)) merged.put(key, p)
            }
        }
        val res = merged.values.toList().ifEmpty { Catalog.podcasts }
        podcastCache.put("cat_$catId", res)
        return res
    }

    fun searchPodcastsOnline(query: String): List<PodcastPreset> {
        val q = query.trim()
        if (q.isBlank()) return getCategoryPodcasts("top_pl")
        val norm = normalizePl(q)
        val local = Catalog.podcasts.filter {
            normalizePl(it.name).contains(norm) || it.keywords.any { k -> normalizePl(k).contains(norm) }
        }
        val online = queryItunesPodcasts(q, 55)
        val merged = LinkedHashMap<String, PodcastPreset>()
        for (p in local + online) {
            val key = normalizePl(p.name)
            if (key.isNotBlank() && !merged.containsKey(key)) {
                merged.put(key, p)
            } else if (key.isNotBlank()) {
                val prev = merged.get(key)!!
                if (prev.artworkUrl.isBlank() && p.artworkUrl.isNotBlank()) {
                    merged.put(key, prev.copy(artworkUrl = p.artworkUrl, rssUrls = if (prev.rssUrls.isEmpty()) p.rssUrls else prev.rssUrls))
                }
            }
        }
        return merged.values.toList()
    }

    private fun fetchAppleTopPoland(): List<PodcastPreset> {
        val merged = LinkedHashMap<String, PodcastPreset>()
        for (c in Catalog.podcasts) merged.put(normalizePl(c.name), c)
        try {
            val body = httpGetText("https://rss.marketingtools.apple.com/api/v2/pl/podcasts/top/60/podcasts.json")
            if (body.isNotBlank()) {
                val results = JSONObject(body).optJSONObject("feed")?.optJSONArray("results")
                if (results != null) {
                    for (i in 0 until results.length()) {
                        val o = results.getJSONObject(i)
                        val name = o.optString("name").trim()
                        if (name.isBlank()) continue
                        val key = normalizePl(name)
                        val art = o.optString("artworkUrl100").replace("100x100bb", "600x600bb")
                        val id = o.optString("id")
                        val artist = o.optString("artistName")
                        val existing = merged.get(key)
                        if (existing != null) {
                            merged.put(key, existing.copy(artworkUrl = existing.artworkUrl.ifBlank { art }, appleId = existing.appleId.ifBlank { id }))
                        } else {
                            merged.put(key, PodcastPreset(name = name, subtitle = artist, artworkUrl = art, appleId = id, code = "ap_$id"))
                        }
                    }
                }
            }
        } catch (_: Throwable) {}
        if (merged.size < 25) {
            for (p in queryItunesPodcasts("podcast polska", 60)) {
                val k = normalizePl(p.name)
                if (!merged.containsKey(k)) merged.put(k, p)
            }
        }
        return merged.values.toList()
    }

    private fun queryItunesPodcasts(term: String, limit: Int): List<PodcastPreset> {
        val out = ArrayList<PodcastPreset>()
        try {
            val enc = URLEncoder.encode(term, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&limit=$limit"
            val body = httpGetText(url)
            if (body.isBlank()) return emptyList()
            val arr = JSONObject(body).optJSONArray("results") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("collectionName").trim()
                val feed = o.optString("feedUrl").trim()
                if (name.isBlank() || feed.isBlank()) continue
                val id = o.optLong("collectionId", 0L)
                out.add(
                    PodcastPreset(
                        name = name,
                        subtitle = o.optString("artistName").ifBlank { o.optString("primaryGenreName") },
                        rssUrls = listOf(feed),
                        artworkUrl = o.optString("artworkUrl600").ifBlank { o.optString("artworkUrl100") },
                        appleId = if (id > 0L) id.toString() else "",
                        code = if (id > 0L) "it_$id" else normalizePl(name)
                    )
                )
            }
        } catch (_: Throwable) {}
        return out
    }

    fun resolveAllRssCandidates(preset: PodcastPreset): List<String> {
        val candidates = LinkedHashSet<String>()
        val cacheKey = normalizePl(preset.name)
        rssResolvedCache.get(cacheKey)?.let { candidates.add(it) }

        if (preset.appleId.isNotBlank()) {
            try {
                val body = httpGetText("https://itunes.apple.com/lookup?id=${preset.appleId}&country=PL")
                val arr = JSONObject(body).optJSONArray("results")
                if (arr != null && arr.length() > 0) {
                    val feed = arr.getJSONObject(0).optString("feedUrl").trim()
                    if (feed.startsWith("http")) {
                        rssResolvedCache.put(cacheKey, feed)
                        candidates.add(feed)
                    }
                }
            } catch (_: Throwable) {}
        }

        preset.rssUrls.filter { it.startsWith("http") }.forEach { candidates.add(it) }

        val fromSearch = queryItunesPodcasts(preset.name, 8)
        val normTarget = normalizePl(preset.name)
        val best = fromSearch.firstOrNull { normalizePl(it.name) == normTarget }
            ?: fromSearch.firstOrNull { normalizePl(it.name).contains(normTarget) || normTarget.contains(normalizePl(it.name)) }
            ?: fromSearch.firstOrNull()
        best?.rssUrls?.firstOrNull()?.let {
            rssResolvedCache.put(cacheKey, it)
            candidates.add(it)
        }
        return candidates.toList()
    }

    fun fetchEpisodes(preset: PodcastPreset, maxItems: Int = 60): List<EpisodeItem> {
        val urls = resolveAllRssCandidates(preset)
        for (rssUrl in urls) {
            val parsed = streamParseRss(rssUrl, preset.artworkUrl, maxItems)
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    private fun streamParseRss(rssUrl: String, fallbackArt: String, maxItems: Int): List<EpisodeItem> {
        val episodes = ArrayList<EpisodeItem>()
        val req = Request.Builder()
            .url(rssUrl)
            .header("User-Agent", "MajsterRadio/2.5 (Android; ExoPlayer)")
            .header("Accept", "application/rss+xml, application/xml, text/xml, */*")
            .build()
        try {
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val byteStream = resp.body?.byteStream() ?: return emptyList()
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(byteStream, null)

                var channelArt = fallbackArt
                var inItem = false
                var title = ""
                var audioUrl = ""
                var pubDate = ""
                var desc = ""
                var itemArt = ""
                var durSec = 0L
                var epNum: Int? = null

                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            val tag = parser.name.lowercase(Locale.ROOT)
                            if (tag == "item" || tag == "entry") {
                                inItem = true
                                title = ""
                                audioUrl = ""
                                pubDate = ""
                                desc = ""
                                itemArt = ""
                                durSec = 0L
                                epNum = null
                            } else if (inItem) {
                                when (tag) {
                                    "title" -> if (title.isBlank()) title = safeNextText(parser).trim()
                                    "enclosure" -> {
                                        val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                        if (u.startsWith("http")) audioUrl = u
                                    }
                                    "media:content" -> if (audioUrl.isBlank()) {
                                        val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                        if (u.startsWith("http")) audioUrl = u
                                    }
                                    "pubdate", "published" -> pubDate = safeNextText(parser).trim()
                                    "description", "itunes:summary", "content:encoded" -> {
                                        val raw = safeNextText(parser)
                                        if (raw.length > desc.length) desc = stripHtml(raw)
                                    }
                                    "itunes:image" -> {
                                        val href = parser.getAttributeValue(null, "href").orEmpty().trim()
                                        if (href.startsWith("http")) itemArt = href
                                    }
                                    "itunes:duration" -> durSec = parseDurationSec(safeNextText(parser))
                                    "itunes:episode" -> epNum = safeNextText(parser).trim().toIntOrNull()
                                }
                            } else if (tag == "itunes:image" && channelArt.isBlank()) {
                                val href = parser.getAttributeValue(null, "href").orEmpty().trim()
                                if (href.startsWith("http")) channelArt = href
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            val tag = parser.name.lowercase(Locale.ROOT)
                            if ((tag == "item" || tag == "entry") && inItem) {
                                inItem = false
                                if (title.isNotBlank() && audioUrl.isNotBlank()) {
                                    episodes.add(
                                        EpisodeItem(
                                            title = title,
                                            audioUrl = audioUrl,
                                            pubDate = pubDate,
                                            durationSec = durSec,
                                            description = desc.take(700),
                                            artworkUrl = itemArt.ifBlank { channelArt },
                                            episodeNumber = epNum
                                        )
                                    )
                                    if (episodes.size >= maxItems) break
                                }
                            }
                        }
                    }
                    event = parser.next()
                }
            }
        } catch (_: Throwable) {}
        return episodes
    }

    private fun safeNextText(parser: XmlPullParser): String = try { parser.nextText() } catch (_: Throwable) { "" }

    private fun stripHtml(html: String): String =
        html.replace(Regex("<[^>]*>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun parseDurationSec(raw: String): Long {
        val clean = raw.trim()
        if (clean.isBlank()) return 0L
        clean.toLongOrNull()?.let { return it }
        val parts = clean.split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            3 -> parts.get(0) * 3600L + parts.get(1) * 60L + parts.get(2)
            2 -> parts.get(0) * 60L + parts.get(1)
            else -> 0L
        }
    }

    private fun httpGetText(urlStr: String): String {
        val req = Request.Builder()
            .url(urlStr)
            .header("User-Agent", "MajsterRadio/2.5")
            .build()
        RadioCommander.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return ""
            return resp.body?.string().orEmpty()
        }
    }
}

class ProgressTickDispatcher {
    @Volatile
    var listener: ((Long, Long) -> Unit)? = null
    operator fun invoke(posMs: Long, durMs: Long) { listener?.invoke(posMs, durMs) }
}

object RadioCommander {
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    val ioExecutor = Executors.newCachedThreadPool()
    val mainHandler = Handler(Looper.getMainLooper())

    @Volatile var appContext: Context? = null
    @Volatile var player: ExoPlayer? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null

    @Volatile var currentStationTitle: String = "Radio 357"
    @Volatile var currentStationSubtitle: String = "Gotowy do gry"
    @Volatile var currentLiveTrackTitle: String = ""
    @Volatile var currentStreamUrl: String = Catalog.radios.first().directUrls.first()
    @Volatile var currentArtworkUrl: String = ""
    @Volatile var isPodcastMode: Boolean = false
    @Volatile var currentPodcastPreset: PodcastPreset? = null
    @Volatile var currentEpisode: EpisodeItem? = null
    @Volatile var isPlaying: Boolean = false
    @Volatile var wasInterruptedByNetwork: Boolean = false
    @Volatile var statusMessage: String = "System K-2049 aktywny"
    @Volatile var ttsMuted: Boolean = false
    @Volatile var userGain: Float = 1.0f
    @Volatile var lastKnownPositionMs: Long = 0L
    @Volatile var lastKnownDurationMs: Long = 0L

    var currentEpisodeItem: EpisodeItem?
        get() = currentEpisode
        set(value) { currentEpisode = value }

    var channelTitle: String
        get() = currentStationTitle
        set(value) { currentStationTitle = value }

    var guardEnabled: Boolean
        get() = VoiceGuardService.guardEnabled
        set(value) { VoiceGuardService.guardEnabled = value }

    val onProgressTick = ProgressTickDispatcher()
    private val networkCallbackRegistered = AtomicBoolean(false)

    private val progressLoop = object : Runnable {
        override fun run() {
            val ctx = appContext
            val p = player
            if (ctx != null && p != null) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.let { if (it > 0L) it else 0L }
                lastKnownPositionMs = pos
                lastKnownDurationMs = dur
                if (p.isPlaying && isPodcastMode) {
                    val ep = currentEpisode
                    val pod = currentPodcastPreset
                    if (ep != null && pod != null && pos > 3_000L) {
                        PodcastHistoryStore.saveProgress(
                            ctx,
                            SavedProgress(
                                podcastName = pod.name,
                                episodeTitle = ep.title,
                                audioUrl = ep.audioUrl,
                                positionMs = pos,
                                durationMs = dur,
                                artworkUrl = ep.artworkUrl.ifBlank { pod.artworkUrl }
                            )
                        )
                    }
                    onProgressTick.invoke(pos, dur)
                }
            }
            mainHandler.postDelayed(this, 2_000L)
        }
    }

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app
        if (player == null) {
            mainHandler.post { ensurePlayerOnMain(app) }
        }
        registerNetworkResilience(app)
    }

    fun getPositionMs(): Long {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val pos = try { player?.currentPosition ?: 0L } catch (_: Throwable) { 0L }
            lastKnownPositionMs = pos.coerceAtLeast(0L)
        }
        return lastKnownPositionMs
    }

    fun getDurationMs(): Long {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val dur = try {
                val d = player?.duration ?: 0L
                if (d > 0L) d else 0L
            } catch (_: Throwable) { 0L }
            lastKnownDurationMs = dur
        }
        return lastKnownDurationMs
    }

    @UnstableApi
    fun ensurePlayerOnMain(ctx: Context): ExoPlayer {
        player?.let { return it }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 180_000, 2_500, 5_000)
            .build()

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("MajsterRadio/2.5 (Android; Media3)")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(20_000)

        val exo = ExoPlayer.Builder(ctx.applicationContext)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(ctx.applicationContext).setDataSourceFactory(httpFactory))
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
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) wasInterruptedByNetwork = false
                broadcastUi(ctx)
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                val icy = mediaMetadata.title?.toString()?.trim().orEmpty()
                if (!isPodcastMode && icy.isNotBlank() && !icy.equals(currentStationTitle, ignoreCase = true)) {
                    currentLiveTrackTitle = icy
                    broadcastUi(ctx)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                wasInterruptedByNetwork = true
                updateStatus("Buforowanie / ponawiam połączenie...")
            }
        })

        player = exo
        mainHandler.removeCallbacks(progressLoop)
        mainHandler.postDelayed(progressLoop, 2_000L)
        bindMediaService(ctx.applicationContext)
        return exo
    }

    private fun bindMediaService(app: Context) {
        if (controllerFuture != null) return
        try {
            val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
            controllerFuture = MediaController.Builder(app, token).buildAsync()
        } catch (_: Throwable) {}
    }

    private fun registerNetworkResilience(app: Context) {
        if (!networkCallbackRegistered.compareAndSet(false, true)) return
        try {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (wasInterruptedByNetwork) {
                        mainHandler.postDelayed({
                            player?.let { p ->
                                if (!p.isPlaying && currentStreamUrl.isNotBlank()) {
                                    p.prepare()
                                    p.play()
                                }
                            }
                        }, 1_200L)
                    }
                }
            })
        } catch (_: Throwable) {}
    }

    fun updateStatus(msg: String) {
        statusMessage = msg
        appContext?.let { broadcastStatus(it, msg) }
    }

    fun notifyUiState(reason: String = "") {
        if (reason.isNotBlank()) statusMessage = reason
        appContext?.let { broadcastUi(it) }
    }

    private fun broadcastStatus(ctx: Context, msg: String) {
        try {
            ctx.sendBroadcast(Intent("pl.majsterradio.STATUS").setPackage(ctx.packageName).putExtra("msg", msg))
        } catch (_: Throwable) {}
    }

    private fun broadcastUi(ctx: Context) {
        try {
            ctx.sendBroadcast(Intent("pl.majsterradio.UI_STATE").setPackage(ctx.packageName))
        } catch (_: Throwable) {}
    }

    fun setDucking(duck: Boolean) {
        mainHandler.post {
            val base = userGain.coerceIn(0.1f, 1.0f)
            player?.volume = if (duck) (base * 0.16f) else base
        }
    }

    fun refreshBluetoothA2dpAfterSco() {
        mainHandler.post {
            val p = player ?: return@post
            val base = userGain.coerceIn(0.1f, 1.0f)
            p.volume = base
            if (isPlaying) {
                p.pause()
                mainHandler.postDelayed({ p.play() }, 180L)
            }
        }
    }

    fun playRadioPreset(ctx: Context, preset: RadioPreset, speakConfirm: Boolean = false) {
        appContext = ctx.applicationContext
        val stream = preset.directUrls.firstOrNull() ?: return
        isPodcastMode = false
        currentPodcastPreset = null
        currentEpisode = null
        currentStationTitle = preset.name
        currentStationSubtitle = preset.subtitle
        currentLiveTrackTitle = ""
        currentStreamUrl = stream
        currentArtworkUrl = preset.artworkUrl
        lastKnownPositionMs = 0L
        lastKnownDurationMs = 0L
        FavoritesAndRecentsStore.addRecentRadio(ctx, preset.name, preset.subtitle, stream, preset.artworkUrl)
        updateStatus("Radio: ${preset.name}")

        mainHandler.post {
            val exo = ensurePlayerOnMain(ctx)
            val meta = MediaMetadata.Builder()
                .setTitle(preset.name)
                .setSubtitle(preset.subtitle)
                .setArtist(preset.subtitle)
                .setStation(preset.name)
                .apply { if (preset.artworkUrl.isNotBlank()) setArtworkUri(Uri.parse(preset.artworkUrl)) }
                .build()
            val item = MediaItem.Builder()
                .setMediaId("radio:${preset.code}")
                .setUri(stream)
                .setMediaMetadata(meta)
                .build()
            exo.setPlaybackParameters(PlaybackParameters(1.0f))
            exo.setMediaItem(item)
            exo.prepare()
            exo.play()
            if (speakConfirm) JoiAssistant.speak(ctx, "Włączam ${preset.name}")
        }
    }

    fun playRadioPreset(preset: RadioPreset, speakConfirm: Boolean = false) {
        val c = appContext ?: return
        playRadioPreset(c, preset, speakConfirm)
    }

    fun playPodcastEpisode(ctx: Context, preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        appContext = ctx.applicationContext
        isPodcastMode = true
        currentPodcastPreset = preset
        currentEpisode = ep
        currentStationTitle = preset.name
        currentStationSubtitle = ep.title
        currentLiveTrackTitle = ep.title
        currentStreamUrl = ep.audioUrl
        currentArtworkUrl = ep.artworkUrl.ifBlank { preset.artworkUrl }
        val resumeMs = if (autoResume) PodcastHistoryStore.findSavedPositionMs(ctx, preset.name, ep.audioUrl) else 0L
        lastKnownPositionMs = resumeMs
        updateStatus("${preset.name}: ${ep.title}")

        mainHandler.post {
            val exo = ensurePlayerOnMain(ctx)
            val art = ep.artworkUrl.ifBlank { preset.artworkUrl }
            val meta = MediaMetadata.Builder()
                .setTitle(ep.title)
                .setArtist(preset.name)
                .setSubtitle(preset.name)
                .setDescription(ep.description)
                .apply { if (art.isNotBlank()) setArtworkUri(Uri.parse(art)) }
                .build()
            val item = MediaItem.Builder()
                .setMediaId("ep:${ep.audioUrl}")
                .setUri(ep.audioUrl)
                .setMediaMetadata(meta)
                .build()
            exo.setMediaItem(item, resumeMs)
            exo.prepare()
            exo.play()
            if (speakConfirm) JoiAssistant.speak(ctx, "Odtwarzam ${preset.name}: ${ep.title}")
        }
    }

    fun playPodcastEpisode(preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        val c = appContext ?: return
        playPodcastEpisode(c, preset, ep, autoResume, speakConfirm)
    }

    fun playPodcastLatest(ctx: Context, preset: PodcastPreset, speakConfirm: Boolean = false) {
        appContext = ctx.applicationContext
        updateStatus("Pobieram odcinki: ${preset.name}...")
        ioExecutor.execute {
            val eps = OnlineCatalogRepository.fetchEpisodes(preset, 25)
            val latest = eps.firstOrNull()
            if (latest != null) {
                playPodcastEpisode(ctx, preset, latest, autoResume = true, speakConfirm = speakConfirm)
            } else {
                updateStatus("Brak odcinków dla ${preset.name}")
                if (speakConfirm) JoiAssistant.speak(ctx, "Nie udało się pobrać odcinków ${preset.name}")
            }
        }
    }

    fun playPodcastLatest(preset: PodcastPreset, speakConfirm: Boolean = false) {
        val c = appContext ?: return
        playPodcastLatest(c, preset, speakConfirm)
    }

    fun playPodcast(ctx: Context, preset: PodcastPreset, speakConfirm: Boolean = false) {
        playPodcastLatest(ctx, preset, speakConfirm)
    }

    fun playPodcast(preset: PodcastPreset, speakConfirm: Boolean = false) {
        playPodcastLatest(preset, speakConfirm)
    }

    fun fetchPodcastEpisodesList(preset: PodcastPreset, maxItems: Int = 60): List<EpisodeItem> =
        OnlineCatalogRepository.fetchEpisodes(preset, maxItems)

    fun searchAndPlayOnlineRadio(ctx: Context, query: String, speakConfirm: Boolean = true) {
        ioExecutor.execute {
            val found = OnlineCatalogRepository.searchRadiosOnline(query).firstOrNull()
            if (found != null) {
                playRadioPreset(ctx, found, speakConfirm)
            } else if (speakConfirm) {
                JoiAssistant.speak(ctx, "Nie znalazłam stacji $query")
            }
        }
    }

    fun searchAndPlayOnlineRadio(query: String, speakConfirm: Boolean = true) {
        val c = appContext ?: return
        searchAndPlayOnlineRadio(c, query, speakConfirm)
    }

    fun applyJoiDecision(ctx: Context, rawText: String) {
        JoiAssistant.handleSpokenCommand(ctx, rawText)
    }

    fun applyJoiDecision(rawText: String) {
        val c = appContext ?: return
        JoiAssistant.handleSpokenCommand(c, rawText)
    }

    fun togglePlayPause(ctx: Context) {
        init(ctx)
        mainHandler.post {
            val p = ensurePlayerOnMain(ctx)
            if (p.isPlaying) {
                p.pause()
            } else if (p.mediaItemCount > 0) {
                p.play()
            } else {
                playRadioPreset(ctx, Catalog.radios.first(), false)
            }
        }
    }

    fun pause(ctx: Context) {
        mainHandler.post { player?.pause() }
    }

    fun pause() {
        mainHandler.post { player?.pause() }
    }

    fun resume(ctx: Context, speakConfirm: Boolean = false) {
        mainHandler.post {
            player?.play()
            if (speakConfirm) JoiAssistant.speak(ctx, "Wznawiam odtwarzanie")
        }
    }

    fun resume(speakConfirm: Boolean = false) {
        val c = appContext ?: return
        resume(c, speakConfirm)
    }

    fun seekToMs(ctx: Context, posMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            val target = posMs.coerceAtLeast(0L)
            p.seekTo(target)
            lastKnownPositionMs = target
        }
    }

    fun seekRelativeMs(ctx: Context, deltaMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            val next = (p.currentPosition + deltaMs).coerceAtLeast(0L)
            p.seekTo(next)
            lastKnownPositionMs = next
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.75f, 2.0f)
        mainHandler.post {
            player?.setPlaybackParameters(PlaybackParameters(clamped))
            updateStatus("Prędkość: ${clamped}x")
        }
    }

    fun nextStation(ctx: Context, speakConfirm: Boolean = false) {
        if (isPodcastMode) {
            seekRelativeMs(ctx, 30_000L)
            return
        }
        val list = FavoritesAndRecentsStore.getFavoriteRadios(ctx).ifEmpty { Catalog.radios }
        val idx = list.indexOfFirst { normalizePl(it.name) == normalizePl(currentStationTitle) }
        val next = list.get((idx + 1).mod(list.size))
        playRadioPreset(ctx, next, speakConfirm)
    }

    fun nextStation(speakConfirm: Boolean = false) {
        val c = appContext ?: return
        nextStation(c, speakConfirm)
    }

    fun prevStation(ctx: Context, speakConfirm: Boolean = false) {
        if (isPodcastMode) {
            seekRelativeMs(ctx, -15_000L)
            return
        }
        val list = FavoritesAndRecentsStore.getFavoriteRadios(ctx).ifEmpty { Catalog.radios }
        val idx = list.indexOfFirst { normalizePl(it.name) == normalizePl(currentStationTitle) }
        val prevIdx = if (idx <= 0) list.size - 1 else idx - 1
        playRadioPreset(ctx, list.get(prevIdx), speakConfirm)
    }

    fun prevStation(speakConfirm: Boolean = false) {
        val c = appContext ?: return
        prevStation(c, speakConfirm)
    }
}

object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    fun iconBytes(kind: String, accentHex: String = "#00E5FF"): ByteArray {
        val key = "$kind:$accentHex"
        cache.get(key)?.let { return it }
        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val accent = Color.parseColor(accentHex)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            style = Paint.Style.STROKE
            strokeWidth = 10f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            style = Paint.Style.FILL
        }
        when (kind) {
            "STAR_FILL" -> drawStar(c, size / 2f, size / 2f, 68f, fill, p)
            "STAR_OUTLINE" -> drawStar(c, size / 2f, size / 2f, 68f, null, p)
            "JOI" -> {
                c.drawCircle(size / 2f, size / 2f, 64f, p)
                c.drawCircle(size / 2f, size / 2f, 24f, fill)
            }
            "RADIO" -> {
                c.drawRoundRect(RectF(32f, 64f, 160f, 154f), 18f, 18f, p)
                c.drawLine(48f, 64f, 132f, 30f, p)
                c.drawCircle(76f, 109f, 20f, p)
            }
            else -> {
                c.drawRoundRect(RectF(72f, 34f, 120f, 110f), 24f, 24f, p)
                c.drawArc(RectF(50f, 62f, 142f, 136f), 0f, 180f, false, p)
                c.drawLine(96f, 136f, 96f, 164f, p)
            }
        }
        val out = ByteArrayOutputStream()
        @Suppress("DEPRECATION")
        bmp.compress(Bitmap.CompressFormat.WEBP, 85, out)
        val bytes = out.toByteArray()
        cache.put(key, bytes)
        return bytes
    }

    fun tileBytes(label: String, accentHex: String = "#00E5FF"): ByteArray {
        val key = "tile:${label.take(18)}:$accentHex"
        cache.get(key)?.let { return it }
        val size = 240
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), Color.parseColor("#0B111A"), Color.parseColor("#162336"), Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 28f, 28f, bg)
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(accentHex)
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        c.drawRoundRect(RectF(6f, 6f, size - 6f, size - 6f), 24f, 24f, border)
        val initials = label.split(" ").filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1).uppercase(Locale.ROOT) }.ifBlank { "MR" }
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 76f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        c.drawText(initials, size / 2f, size / 2f + 26f, tp)
        val out = ByteArrayOutputStream()
        @Suppress("DEPRECATION")
        bmp.compress(Bitmap.CompressFormat.WEBP, 78, out)
        val bytes = out.toByteArray()
        cache.put(key, bytes)
        return bytes
    }

    private fun drawStar(c: Canvas, cx: Float, cy: Float, r: Float, fill: Paint?, stroke: Paint) {
        val path = Path()
        val inner = r * 0.44f
        for (i in 0 until 10) {
            val rad = Math.toRadians((i * 36 - 90).toDouble())
            val d = if (i % 2 == 0) r else inner
            val x = (cx + d * kotlin.math.cos(rad)).toFloat()
            val y = (cy + d * kotlin.math.sin(rad)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        if (fill != null) c.drawPath(path, fill)
        c.drawPath(path, stroke)
    }
}

@UnstableApi
class MajsterAutoForwardingPlayer(delegate: Player, private val ctx: Context) : ForwardingPlayer(delegate) {
    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()

    override fun isCommandAvailable(command: Int): Boolean {
        if (command == Player.COMMAND_SEEK_TO_NEXT || command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ||
            command == Player.COMMAND_SEEK_TO_PREVIOUS || command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        ) return true
        return super.isCommandAvailable(command)
    }

    override fun seekToNext() { RadioCommander.nextStation(ctx) }
    override fun seekToNextMediaItem() { RadioCommander.nextStation(ctx) }
    override fun seekToPrevious() { RadioCommander.prevStation(ctx) }
    override fun seekToPreviousMediaItem() { RadioCommander.prevStation(ctx) }
}

@UnstableApi
class PlaybackService : MediaLibraryService() {
    companion object {
        const val CMD_TOGGLE_FAV = "pl.majsterradio.CMD_TOGGLE_FAV"
        const val CMD_TRIGGER_JOI = "pl.majsterradio.CMD_TRIGGER_JOI"
        const val ROOT_ID = "root"
        const val TAB_FAV = "tab_fav"
        const val TAB_RECENT = "tab_recent"
        const val TAB_RADIO = "tab_radio"
        const val TAB_PODCASTS = "tab_podcasts"
    }

    private var librarySession: MediaLibrarySession? = null
    private val discoveredPodcasts = ConcurrentHashMap<String, PodcastPreset>()
    private val discoveredEpisodes = ConcurrentHashMap<String, Pair<PodcastPreset, EpisodeItem>>()

    override fun onCreate() {
        super.onCreate()
        RadioCommander.init(this)
        val exo = RadioCommander.ensurePlayerOnMain(this)
        val forwarding = MajsterAutoForwardingPlayer(exo, this)
        val sessionActivity = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        librarySession = MediaLibrarySession.Builder(this, forwarding, LibraryCallback())
            .setSessionActivity(sessionActivity)
            .setCustomLayout(buildCustomButtons())
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = librarySession

    override fun onDestroy() {
        librarySession?.release()
        librarySession = null
        super.onDestroy()
    }

    private fun buildCustomButtons(): ImmutableList<CommandButton> {
        val isFav = if (RadioCommander.isPodcastMode) {
            FavoritesAndRecentsStore.isFavoritePodcast(this, RadioCommander.currentStationTitle)
        } else {
            FavoritesAndRecentsStore.isFavoriteRadio(this, RadioCommander.currentStationTitle)
        }
        val favBtn = CommandButton.Builder()
            .setDisplayName(if (isFav) "W ulubionych" else "Dodaj do ulubionych")
            .setIconResId(if (isFav) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off)
            .setSessionCommand(SessionCommand(CMD_TOGGLE_FAV, Bundle.EMPTY))
            .build()

        val joiBtn = CommandButton.Builder()
            .setDisplayName("Joi")
            .setIconResId(android.R.drawable.ic_btn_speak_now)
            .setSessionCommand(SessionCommand(CMD_TRIGGER_JOI, Bundle.EMPTY))
            .build()

        return ImmutableList.of(favBtn, joiBtn)
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val base = super.onConnect(session, controller)
            val cmds = base.availableSessionCommands.buildUpon()
                .add(SessionCommand(CMD_TOGGLE_FAV, Bundle.EMPTY))
                .add(SessionCommand(CMD_TRIGGER_JOI, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(cmds)
                .setAvailablePlayerCommands(base.availablePlayerCommands)
                .setCustomLayout(buildCustomButtons())
                .build()
        }

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_TOGGLE_FAV -> {
                    val added = if (RadioCommander.isPodcastMode) {
                        val p = RadioCommander.currentPodcastPreset ?: PodcastPreset(name = RadioCommander.currentStationTitle)
                        FavoritesAndRecentsStore.toggleFavoritePodcast(this@PlaybackService, p)
                    } else {
                        FavoritesAndRecentsStore.toggleFavoriteRadio(
                            this@PlaybackService,
                            RadioCommander.currentStationTitle,
                            RadioCommander.currentStationSubtitle,
                            RadioCommander.currentStreamUrl,
                            RadioCommander.currentArtworkUrl
                        )
                    }
                    RadioCommander.updateStatus(if (added) "Dodano do ulubionych" else "Usunięto z ulubionych")
                    librarySession?.setCustomLayout(buildCustomButtons())
                    librarySession?.notifyChildrenChanged(TAB_FAV, 20, null)
                }
                CMD_TRIGGER_JOI -> JoiAssistant.toggleManualSession(this@PlaybackService)
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
            val ev = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
            }
            if (ev != null && ev.action == KeyEvent.ACTION_DOWN) {
                val isCar = controllerInfo.packageName.contains("projection") || controllerInfo.packageName.contains("gearhead")
                if (!isCar && (ev.keyCode == KeyEvent.KEYCODE_HEADSETHOOK || ev.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || ev.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || ev.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE)) {
                    if (JoiAssistant.isBluetoothHeadsetConnected(this@PlaybackService)) {
                        JoiAssistant.toggleManualSession(this@PlaybackService)
                        return true
                    }
                }
            }
            return super.onMediaButtonEvent(session, controllerInfo, intent)
        }

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> {
            val root = MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(MediaMetadata.Builder().setIsBrowsable(true).setIsPlayable(false).setTitle("MajsterRadio").build())
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(root, params))
        }

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            RadioCommander.ioExecutor.execute {
                val items = ArrayList<MediaItem>()
                when {
                    parentId == ROOT_ID -> {
                        items.add(folderItem(TAB_FAV, "Ulubione", "STAR_FILL", "#FFD54F"))
                        items.add(folderItem(TAB_RECENT, "Ostatnio", "RADIO", "#00E5FF"))
                        items.add(folderItem(TAB_RADIO, "Radio", "RADIO", "#00E5FF"))
                        items.add(folderItem(TAB_PODCASTS, "Podcasty", "POD", "#FF9E40"))
                    }
                    parentId == TAB_FAV -> {
                        FavoritesAndRecentsStore.getFavoriteRadios(this@PlaybackService).forEach { items.add(radioItem(it)) }
                        FavoritesAndRecentsStore.getFavoritePodcasts(this@PlaybackService).forEach { items.add(podcastFolderItem(it)) }
                    }
                    parentId == TAB_RECENT -> {
                        FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService).forEach { items.add(radioItem(it)) }
                    }
                    parentId == TAB_RADIO -> {
                        Catalog.radios.sortedBy { it.name }.forEach { items.add(radioItem(it)) }
                    }
                    parentId == TAB_PODCASTS -> {
                        OnlineCatalogRepository.categories.forEach { cat ->
                            items.add(folderItem("podcat:${cat.id}", cat.title, "POD", "#FF9E40"))
                        }
                    }
                    parentId.startsWith("podcat:") -> {
                        val catId = parentId.removePrefix("podcat:")
                        OnlineCatalogRepository.getCategoryPodcasts(catId).forEach { items.add(podcastFolderItem(it)) }
                    }
                    parentId.startsWith("podshow:") -> {
                        val p = discoveredPodcasts.get(parentId)
                        if (p != null) {
                            OnlineCatalogRepository.fetchEpisodes(p, 40).forEach { ep ->
                                val id = "podep:${ep.audioUrl.hashCode()}"
                                discoveredEpisodes.put(id, p to ep)
                                items.add(episodeMediaItem(id, p, ep))
                            }
                        }
                    }
                }
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
            }
            return future
        }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
            RadioCommander.ioExecutor.execute {
                val count = buildSearchResults(query).size
                session.notifySearchResultChanged(browser, query, count, params)
            }
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            RadioCommander.ioExecutor.execute {
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(buildSearchResults(query)), params))
            }
            return future
        }

        override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val chosen = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
            if (chosen != null) {
                val id = chosen.mediaId
                when {
                    id.startsWith("radio_url:") -> {
                        val parts = id.removePrefix("radio_url:").split("|")
                        val name = parts.getOrNull(0) ?: "Radio"
                        val url = parts.getOrNull(1) ?: ""
                        val art = parts.getOrNull(2) ?: ""
                        if (url.isNotBlank()) RadioCommander.playRadioPreset(this@PlaybackService, RadioPreset("aa", name, "Na żywo", listOf(url), artworkUrl = art))
                    }
                    id.startsWith("podep:") -> {
                        val pair = discoveredEpisodes.get(id)
                        if (pair != null) RadioCommander.playPodcastEpisode(this@PlaybackService, pair.first, pair.second)
                    }
                }
            }
            return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
        }
    }

    private fun buildSearchResults(rawQuery: String): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        when {
            rawQuery.startsWith("RADIO::") -> {
                val q = rawQuery.removePrefix("RADIO::")
                OnlineCatalogRepository.searchRadiosOnline(q).forEach { out.add(radioItem(it)) }
            }
            rawQuery.startsWith("PODCAST::") -> {
                val q = rawQuery.removePrefix("PODCAST::")
                OnlineCatalogRepository.searchPodcastsOnline(q).forEach { out.add(podcastFolderItem(it)) }
            }
            else -> {
                OnlineCatalogRepository.searchRadiosOnline(rawQuery).take(12).forEach { out.add(radioItem(it)) }
                OnlineCatalogRepository.searchPodcastsOnline(rawQuery).take(12).forEach { out.add(podcastFolderItem(it)) }
            }
        }
        return out
    }

    private fun folderItem(id: String, title: String, iconKind: String, hex: String): MediaItem {
        val bytes = CarArtGenerator.iconBytes(iconKind, hex)
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .build()
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(meta).build()
    }

    private fun radioItem(r: RadioPreset): MediaItem {
        val url = r.directUrls.firstOrNull().orEmpty()
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(r.name)
            .setSubtitle(r.subtitle)
            .setIsBrowsable(false)
            .setIsPlayable(true)
        if (r.artworkUrl.startsWith("http")) {
            metaBuilder.setArtworkUri(Uri.parse(r.artworkUrl))
        } else {
            metaBuilder.setArtworkData(CarArtGenerator.tileBytes(r.name, "#00E5FF"), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder()
            .setMediaId("radio_url:${r.name}|$url|${r.artworkUrl}")
            .setUri(url)
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    private fun podcastFolderItem(p: PodcastPreset): MediaItem {
        val id = "podshow:${normalizePl(p.name)}"
        discoveredPodcasts.put(id, p)
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(p.name)
            .setSubtitle(p.subtitle)
            .setIsBrowsable(true)
            .setIsPlayable(false)
        if (p.artworkUrl.startsWith("http")) {
            metaBuilder.setArtworkUri(Uri.parse(p.artworkUrl))
        } else {
            metaBuilder.setArtworkData(CarArtGenerator.tileBytes(p.name, "#FF9E40"), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(metaBuilder.build()).build()
    }

    private fun episodeMediaItem(id: String, p: PodcastPreset, ep: EpisodeItem): MediaItem {
        val art = ep.artworkUrl.ifBlank { p.artworkUrl }
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(ep.title)
            .setSubtitle(ep.description.ifBlank { p.name })
            .setArtist(p.name)
            .setIsBrowsable(false)
            .setIsPlayable(true)
        if (art.startsWith("http")) metaBuilder.setArtworkUri(Uri.parse(art))
        return MediaItem.Builder().setMediaId(id).setUri(ep.audioUrl).setMediaMetadata(metaBuilder.build()).build()
    }
}

class VoiceGuardService : Service() {
    companion object {
        private const val CH_ID = "joi_bg_guard_v2"
        @Volatile var guardEnabled: Boolean = false
        @Volatile var pausedForCommand: Boolean = false

        fun start(ctx: Context) {
            guardEnabled = true
            val i = Intent(ctx.applicationContext, VoiceGuardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.applicationContext.startForegroundService(i)
            } else {
                ctx.applicationContext.startService(i)
            }
            RadioCommander.notifyUiState("Tryb Tło aktywny")
        }

        fun stop(ctx: Context) {
            guardEnabled = false
            ctx.applicationContext.stopService(Intent(ctx.applicationContext, VoiceGuardService::class.java))
            RadioCommander.notifyUiState("Tryb Tło wyłączony")
        }
    }

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(2049, buildGuardNotification())
        guardEnabled = true
        if (running.compareAndSet(false, true)) {
            worker = Thread({ standbyLoop() }, "JoiBgGuard").apply { start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        guardEnabled = false
        worker?.interrupt()
        super.onDestroy()
    }

    private fun standbyLoop() {
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
        val buffer = ShortArray(1600)
        var lastWakeMs = 0L

        while (running.get() && guardEnabled) {
            if (pausedForCommand || JoiAssistant.isSessionActive()) {
                try { Thread.sleep(300L) } catch (_: InterruptedException) { break }
                continue
            }

            var rec: AudioRecord? = null
            try {
                rec = AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    Thread.sleep(1_500L)
                    continue
                }
                rec.startRecording()
                var noiseFloor = 900.0
                var speechFrames = 0

                while (running.get() && guardEnabled && !pausedForCommand && !JoiAssistant.isSessionActive()) {
                    val read = rec.read(buffer, 0, buffer.size)
                    if (read <= 0) continue
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = buffer.get(i).toDouble()
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read.toDouble())
                    noiseFloor = noiseFloor * 0.94 + rms * 0.06
                    val dynamicThreshold = (noiseFloor * 2.7).coerceIn(1900.0, 6500.0)

                    if (rms > dynamicThreshold) {
                        speechFrames++
                    } else {
                        speechFrames = (speechFrames - 1).coerceAtLeast(0)
                    }

                    val now = System.currentTimeMillis()
                    if (speechFrames >= 2 && now - lastWakeMs > 4_000L) {
                        lastWakeMs = now
                        speechFrames = 0
                        pausedForCommand = true
                        try { rec.stop() } catch (_: Throwable) {}
                        try { rec.release() } catch (_: Throwable) {}
                        rec = null
                        JoiAssistant.onBackgroundWakeDetected(applicationContext)
                        break
                    }
                }
            } catch (_: Throwable) {
                try { Thread.sleep(1_000L) } catch (_: InterruptedException) { break }
            } finally {
                try { rec?.stop() } catch (_: Throwable) {}
                try { rec?.release() } catch (_: Throwable) {}
            }
        }
    }

    private fun buildGuardNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CH_ID, "Joi Tryb Tło", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CH_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Joi • Tryb Tło aktywny")
            .setContentText("Powiedz „Joi” i polecenie (np. Joi włącz Przemka Górczyka)")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}

fun normalizePl(text: String): String {
    if (text.isBlank()) return ""
    val manual = text.lowercase(Locale.ROOT)
        .replace('ł', 'l')
        .replace('ą', 'a')
        .replace('ć', 'c')
        .replace('ę', 'e')
        .replace('ń', 'n')
        .replace('ó', 'o')
        .replace('ś', 's')
        .replace('ź', 'z')
        .replace('ż', 'z')
    val norm = Normalizer.normalize(manual, Normalizer.Form.NFD)
    return norm.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}
