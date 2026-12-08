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
import android.graphics.BitmapFactory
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
import java.io.File
import java.io.StringReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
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
    val keywords: List<String>,
    val artworkUrl: String = ""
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
    val itunesId: String = ""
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
    val updatedAt: Long,
    val artworkUrl: String = ""
)

data class SavedRadioItem(
    val name: String,
    val subtitle: String,
    val streamUrl: String,
    val artworkUrl: String,
    val isCatalogPreset: Boolean,
    val timestamp: Long
)

data class OnlineRadioHit(
    val name: String,
    val streamUrl: String,
    val subtitle: String,
    val artworkUrl: String = ""
)

data class CatalogCategorySpec(
    val id: String,
    val title: String,
    val subtitle: String,
    val queryOrTag: String
)

// Pakiet startowy (dziala natychmiast offline jeszcze przed pobraniem katalogow online)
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

// Pamięć podręczna prawdziwych logotypów stacji i okładek podcastów z internetu (RAM + dysk)
object OnlineArtworkCache {
    private val memCache = ConcurrentHashMap<String, ByteArray>()

    fun getCachedBytes(context: Context, url: String): ByteArray? {
        if (url.isBlank()) return null
        memCache.get(url)?.let { return it }
        val file = getDiskFile(context, url)
        if (file.exists() && file.length() > 128L) {
            return runCatching {
                val bytes = file.readBytes()
                if (memCache.size < 180) memCache.put(url, bytes)
                bytes
            }.getOrNull()
        }
        return null
    }

    fun fetchAndCacheBytes(context: Context, url: String, targetSizePx: Int = 256): ByteArray? {
        if (!url.startsWith("http")) return null
        getCachedBytes(context, url)?.let { return it }
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 MajsterRadio/2.6")
                .build()
            val rawBytes = RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()
            } ?: return null
            if (rawBytes.size < 128) return null

            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
            val outBmp = Bitmap.createBitmap(targetSizePx, targetSizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(outBmp)
            // Jasne neutralne tło na wypadek przezroczystego PNG logotypu stacji
            canvas.drawColor(Color.parseColor("#F4F6F9"))

            val scale = minOf(
                targetSizePx.toFloat() / decoded.width.coerceAtLeast(1),
                targetSizePx.toFloat() / decoded.height.coerceAtLeast(1)
            )
            val dw = decoded.width * scale
            val dh = decoded.height * scale
            val left = (targetSizePx - dw) * 0.5f
            val top = (targetSizePx - dh) * 0.5f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(decoded, null, RectF(left, top, left + dw, top + dh), paint)
            decoded.recycle()

            val bos = ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.WEBP
            }
            outBmp.compress(fmt, 80, bos)
            outBmp.recycle()

            val compressed = bos.toByteArray()
            if (compressed.isNotEmpty()) {
                if (memCache.size < 180) memCache.put(url, compressed)
                runCatching { getDiskFile(context, url).writeBytes(compressed) }
                compressed
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun getDiskFile(context: Context, url: String): File {
        val dir = File(context.cacheDir, "majster_art_v1").apply { if (!exists()) mkdirs() }
        val md5 = MessageDigest.getInstance("MD5")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$md5.webp")
    }
}

// Automatyczny Katalog Online: setki polskich stacji radiowych (Radio-Browser) oraz podcastow (Apple Podcasts / iTunes PL)
object OnlineCatalogRepository {
    private const val PREF_CACHE = "majster_online_catalog_cache_v1"
    private const val CACHE_TTL_MS = 12L * 60L * 60L * 1000L // odświeżanie w tle co 12h

    private val radioMemCache = ConcurrentHashMap<String, List<OnlineRadioHit>>()
    private val podcastMemCache = ConcurrentHashMap<String, List<PodcastPreset>>()
    private val podcastRegistry = ConcurrentHashMap<String, PodcastPreset>()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val radioCategories = listOf(
        CatalogCategorySpec("r_top_pl", "Top 100 Polska", "Najpopularniejsze polskie stacje na żywo", "TOP_PL"),
        CatalogCategorySpec("r_rock", "Rock i Alternatywa", "Polski i światowy rock, gitara, alternatywa", "rock"),
        CatalogCategorySpec("r_80s90s", "Lata 80 / 90 / Złote Hity", "Klasyki, oldies, przeboje sprzed lat", "80s"),
        CatalogCategorySpec("r_pop_dance", "Pop, Dance i Klubowe", "Hity na czasie, dance, house, klubowe", "dance"),
        CatalogCategorySpec("r_news", "Informacje i Publicystyka", "Wiadomości, rozmowy, publicystyka", "news"),
        CatalogCategorySpec("r_chill_jazz", "Chillout, Jazz i Klasyka", "Muzyka filmowa, smooth jazz, relaks", "jazz"),
        CatalogCategorySpec("r_regional", "Stacje Regionalne i Miejskie", "Rozgłośnie lokalne i akademickie z całej Polski", "REGIONAL")
    )

    val podcastCategories = listOf(
        CatalogCategorySpec("p_top_pl", "Top Polska — Ranking", "Najpopularniejsze polskie podcasty", "TOP_PL"),
        CatalogCategorySpec("p_geopolitics", "Świat, Geopolityka i Polityka", "Raporty ze świata, stosunki międzynarodowe", "geopolityka świat polityka zagraniczna"),
        CatalogCategorySpec("p_science_tech", "Nauka, Kosmos i Technologia", "Astrofizyka, nauka, AI, nowe technologie", "nauka kosmos technologia fizyka"),
        CatalogCategorySpec("p_history", "Historia i Wojenne Historie", "II wojna światowa, historia Polski i świata", "historia wojenne historie"),
        CatalogCategorySpec("p_crime", "Kryminalne (True Crime)", "Polskie i światowe zagadki kryminalne", "kryminalne true crime zbrodnie"),
        CatalogCategorySpec("p_talks", "Wywiady i Długie Rozmowy", "Rozmowy z gośćmi, społeczeństwo, kultura", "wywiady rozmowy podcast"),
        CatalogCategorySpec("p_business", "Biznes, Finanse i Gospodarka", "Ekonomia, inwestowanie, nieruchomości, firmy", "biznes finanse gospodarka ekonomia"),
        CatalogCategorySpec("p_moto_sport", "Motoryzacja, Sport i Podróże", "Samochody, F1, sport, wyprawy", "motoryzacja samochody sport")
    )

    private val accentPalette = listOf(
        Triple("#1E293B", "#0F172A", "#00DCEB"),
        Triple("#2C1029", "#130712", "#FF4081"),
        Triple("#331A08", "#140903", "#FF9100"),
        Triple("#0A223D", "#050F1C", "#40C4FF"),
        Triple("#122B1D", "#07140D", "#69F0AE"),
        Triple("#261433", "#100817", "#EA80FC"),
        Triple("#331018", "#140609", "#FF5252"),
        Triple("#2B2208", "#141003", "#FFD740")
    )

    fun warmUpInBackground(context: Context) {
        val app = context.applicationContext
        Catalog.podcasts.forEach { registerPodcast(it) }
        FavoritesAndRecentsStore.getFavoritePodcastsList(app).forEach { registerPodcast(it) }
        bgScope.launch {
            runCatching { getRadiosForCategory(app, "r_top_pl") }
            runCatching { getPodcastsForCategory(app, "p_top_pl") }
        }
    }

    fun registerPodcast(preset: PodcastPreset) {
        podcastRegistry.put(preset.name.lowercase(Locale.ROOT), preset)
    }

    fun findPodcastByName(context: Context, name: String): PodcastPreset? {
        Catalog.podcasts.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it }
        podcastRegistry.get(name.lowercase(Locale.ROOT))?.let { return it }
        FavoritesAndRecentsStore.getFavoritePodcastsList(context)
            .firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?.let {
                registerPodcast(it)
                return it
            }
        return null
    }

    fun getAllKnownRadiosMerged(context: Context): List<OnlineRadioHit> {
        val out = LinkedHashMap<String, OnlineRadioHit>()
        Catalog.radios.forEach { r ->
            out.put(
                normalizePl(r.name),
                OnlineRadioHit(r.name, r.directUrls.firstOrNull().orEmpty(), r.subtitle, r.artworkUrl)
            )
        }
        val cachedTop = radioMemCache.get("r_top_pl") ?: loadRadioListFromPrefs(context, "r_top_pl")
        cachedTop.forEach { hit ->
            val key = normalizePl(hit.name)
            if (!out.containsKey(key)) out.put(key, hit)
        }
        return out.values.toList()
    }

    fun getAllKnownPodcastsMerged(context: Context): List<PodcastPreset> {
        val out = LinkedHashMap<String, PodcastPreset>()
        Catalog.podcasts.forEach { p ->
            registerPodcast(p)
            out.put(normalizePl(p.name), p)
        }
        val cachedTop = podcastMemCache.get("p_top_pl") ?: loadPodcastListFromPrefs(context, "p_top_pl")
        cachedTop.forEach { p ->
            registerPodcast(p)
            val key = normalizePl(p.name)
            if (!out.containsKey(key)) out.put(key, p)
        }
        return out.values.toList()
    }

    suspend fun getRadiosForCategory(context: Context, categoryId: String): List<OnlineRadioHit> {
        radioMemCache.get(categoryId)?.takeIf { it.isNotEmpty() }?.let { return it }

        val prefs = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
        val savedAt = prefs.getLong("ts_$categoryId", 0L)
        val cachedDisk = loadRadioListFromPrefs(context, categoryId)
        if (cachedDisk.isNotEmpty() && System.currentTimeMillis() - savedAt < CACHE_TTL_MS) {
            radioMemCache.put(categoryId, cachedDisk)
            return cachedDisk
        }

        val fetched = withContext(Dispatchers.IO) { fetchRadioCategoryFromNetwork(categoryId) }
        if (fetched.isNotEmpty()) {
            radioMemCache.put(categoryId, fetched)
            saveRadioListToPrefs(context, categoryId, fetched)
            return fetched
        }
        return cachedDisk.ifEmpty {
            Catalog.radios.map { OnlineRadioHit(it.name, it.directUrls.firstOrNull().orEmpty(), it.subtitle, it.artworkUrl) }
        }
    }

    suspend fun getPodcastsForCategory(context: Context, categoryId: String): List<PodcastPreset> {
        podcastMemCache.get(categoryId)?.takeIf { it.isNotEmpty() }?.let { return it }

        val prefs = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
        val savedAt = prefs.getLong("ts_$categoryId", 0L)
        val cachedDisk = loadPodcastListFromPrefs(context, categoryId)
        if (cachedDisk.isNotEmpty() && System.currentTimeMillis() - savedAt < CACHE_TTL_MS) {
            cachedDisk.forEach { registerPodcast(it) }
            podcastMemCache.put(categoryId, cachedDisk)
            return cachedDisk
        }

        val spec = podcastCategories.firstOrNull { it.id == categoryId }
        val fetched = withContext(Dispatchers.IO) {
            if (categoryId == "p_top_pl" || spec == null) {
                fetchAppleTopPolishPodcasts(limit = 60)
            } else {
                searchItunesPodcastsOnline(spec.queryOrTag, limit = 45)
            }
        }
        if (fetched.isNotEmpty()) {
            fetched.forEach { registerPodcast(it) }
            podcastMemCache.put(categoryId, fetched)
            savePodcastListToPrefs(context, categoryId, fetched)
            return fetched
        }
        return cachedDisk.ifEmpty { Catalog.podcasts }
    }

    fun searchItunesPodcastsOnline(query: String, limit: Int = 25): List<PodcastPreset> {
        if (query.isBlank()) return emptyList()
        val out = mutableListOf<PodcastPreset>()
        val seen = HashSet<String>()
        try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&limit=$limit"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.6").build()
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return emptyList()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val title = o.optString("collectionName").trim()
                    val feed = o.optString("feedUrl").trim()
                    val artist = o.optString("artistName").trim()
                    val genre = o.optString("primaryGenreName").trim()
                    val idStr = o.optLong("collectionId", 0L).takeIf { it > 0L }?.toString().orEmpty()
                    val rawArt = o.optString("artworkUrl600").ifBlank { o.optString("artworkUrl100") }.trim()
                    val art300 = rawArt.replace("600x600bb", "300x300bb").replace("http://", "https://")

                    val normTitle = normalizePl(title)
                    if (title.isNotBlank() && (feed.startsWith("http") || idStr.isNotBlank()) && seen.add(normTitle)) {
                        val preset = buildDynamicPodcastPreset(
                            name = title,
                            subtitle = buildString {
                                if (artist.isNotBlank() && !artist.equals(title, ignoreCase = true)) append(artist)
                                if (genre.isNotBlank()) {
                                    if (isNotEmpty()) append(" • ")
                                    append(genre)
                                }
                            }.ifBlank { "Podcast • Polska" },
                            rssUrl = feed,
                            artworkUrl = art300,
                            itunesId = idStr,
                            colorSeed = i
                        )
                        registerPodcast(preset)
                        out.add(preset)
                    }
                }
            }
        } catch (_: Exception) {}
        return out
    }

    fun lookupFeedUrlByItunesId(itunesId: String): String? {
        if (itunesId.isBlank()) return null
        return try {
            val url = "https://itunes.apple.com/lookup?id=${URLEncoder.encode(itunesId, "UTF-8")}&entity=podcast"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.6").build()
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
                for (i in 0 until arr.length()) {
                    val feed = arr.getJSONObject(i).optString("feedUrl").trim()
                    if (feed.startsWith("http")) return feed
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchAppleTopPolishPodcasts(limit: Int = 60): List<PodcastPreset> {
        val out = mutableListOf<PodcastPreset>()
        val seen = HashSet<String>()

        // 1. Oficjalny ranking Apple Podcasts Top Shows Poland (JSON bez klucza API)
        try {
            val chartUrl = "https://rss.applemarketingtools.com/api/v2/pl/podcasts/top/${limit.coerceIn(10, 100)}/podcasts.json"
            val req = Request.Builder().url(chartUrl).header("User-Agent", "MajsterRadio/2.6").build()
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val results = JSONObject(resp.body?.string().orEmpty())
                        .optJSONObject("feed")
                        ?.optJSONArray("results")
                    if (results != null) {
                        for (i in 0 until results.length()) {
                            val o = results.getJSONObject(i)
                            val idStr = o.optString("id").trim()
                            val name = o.optString("name").trim()
                            val artist = o.optString("artistName").trim()
                            val rawArt = o.optString("artworkUrl100").trim()
                                .replace("100x100bb", "300x300bb")
                                .replace("200x200bb", "300x300bb")
                                .replace("http://", "https://")
                            val norm = normalizePl(name)
                            if (name.isNotBlank() && idStr.isNotBlank() && seen.add(norm)) {
                                val preset = buildDynamicPodcastPreset(
                                    name = name,
                                    subtitle = if (artist.isNotBlank()) "#${i + 1} w Polsce • $artist" else "#${i + 1} Top Polska",
                                    rssUrl = "",
                                    artworkUrl = rawArt,
                                    itunesId = idStr,
                                    colorSeed = i
                                )
                                out.add(preset)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        // 2. Fallback / uzupelnienie przez iTunes Search API Poland
        if (out.size < 15) {
            searchItunesPodcastsOnline("podcast polska", limit = limit).forEach { p ->
                if (seen.add(normalizePl(p.name))) out.add(p)
            }
        }
        return out
    }

    private fun fetchRadioCategoryFromNetwork(categoryId: String): List<OnlineRadioHit> {
        val mirrors = listOf("de1.api.radio-browser.info", "fi1.api.radio-browser.info", "at1.api.radio-browser.info")
        val path = when (categoryId) {
            "r_top_pl" -> "/json/stations/search?countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=110"
            "r_rock" -> "/json/stations/search?countrycode=PL&tag=rock&hidebroken=true&order=clickcount&reverse=true&limit=70"
            "r_80s90s" -> "/json/stations/search?countrycode=PL&tag=80s&hidebroken=true&order=clickcount&reverse=true&limit=65"
            "r_pop_dance" -> "/json/stations/search?countrycode=PL&tag=dance&hidebroken=true&order=clickcount&reverse=true&limit=70"
            "r_news" -> "/json/stations/search?countrycode=PL&tag=news&hidebroken=true&order=clickcount&reverse=true&limit=55"
            "r_chill_jazz" -> "/json/stations/search?countrycode=PL&tag=jazz&hidebroken=true&order=clickcount&reverse=true&limit=55"
            "r_regional" -> "/json/stations/search?countrycode=PL&hidebroken=true&order=votes&reverse=true&limit=90"
            else -> "/json/stations/search?countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=80"
        }

        for (host in mirrors) {
            try {
                val req = Request.Builder()
                    .url("https://$host$path")
                    .header("User-Agent", "MajsterRadio/2.6")
                    .build()
                RadioCommander.httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val parsed = parseRadioBrowserArray(resp.body?.string().orEmpty())
                        if (parsed.isNotEmpty()) return parsed
                    }
                }
            } catch (_: Exception) {}
        }
        return emptyList()
    }

    fun parseRadioBrowserArray(jsonStr: String): List<OnlineRadioHit> {
        if (jsonStr.isBlank()) return emptyList()
        val out = mutableListOf<OnlineRadioHit>()
        val seenNames = HashSet<String>()
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val stream = obj.optString("url_resolved").trim().ifBlank { obj.optString("url").trim() }
                val rawName = obj.optString("name").trim()
                    .replace(Regex("\\s+"), " ")
                    .removePrefix("_")
                    .trim()
                if (!stream.startsWith("http") || rawName.length < 2) continue

                val dedupKey = normalizePl(rawName)
                if (!seenNames.add(dedupKey)) continue

                val state = obj.optString("state").trim()
                val tags = obj.optString("tags").split(",")
                    .map { it.trim() }
                    .filter { it.length in 3..18 }
                    .take(2)
                    .joinToString(" • ")
                val homepage = obj.optString("homepage").trim()
                    .removePrefix("https://")
                    .removePrefix("http://")
                    .removePrefix("www.")
                    .substringBefore("/")
                val favicon = obj.optString("favicon").trim()

                val subtitle = buildString {
                    if (homepage.isNotBlank() && homepage.contains(".")) append(homepage)
                    else if (tags.isNotBlank()) append(tags)
                    if (state.isNotBlank()) {
                        if (isNotEmpty()) append(", ")
                        append(state)
                    }
                    if (isEmpty()) append("Polska, PL")
                }
                out.add(OnlineRadioHit(rawName, stream, subtitle, favicon))
            }
        } catch (_: Exception) {}
        return out
    }

    fun buildDynamicPodcastPreset(
        name: String,
        subtitle: String,
        rssUrl: String,
        artworkUrl: String = "",
        itunesId: String = "",
        colorSeed: Int = name.hashCode()
    ): PodcastPreset {
        val words = name.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val top = words.getOrNull(0)?.uppercase(Locale.forLanguageTag("pl-PL"))?.take(10) ?: "PODCAST"
        val bot = if (words.size >= 2) {
            words.drop(1).joinToString(" ").uppercase(Locale.forLanguageTag("pl-PL")).take(11)
        } else {
            "POLSKA"
        }
        val palette = accentPalette.get((colorSeed and Int.MAX_VALUE) % accentPalette.size)
        return PodcastPreset(
            name = name,
            topLine = top,
            botLine = bot,
            badgeBgStart = palette.first,
            badgeBgEnd = palette.second,
            accentHex = palette.third,
            subtitle = subtitle,
            rssUrls = if (rssUrl.startsWith("http")) listOf(rssUrl) else emptyList(),
            itunesQuery = name,
            keywords = listOf(normalizePl(name)),
            artworkUrl = artworkUrl,
            itunesId = itunesId
        )
    }

    private fun saveRadioListToPrefs(context: Context, key: String, list: List<OnlineRadioHit>) {
        val arr = JSONArray()
        list.take(110).forEach { r ->
            arr.put(JSONObject().apply {
                put("n", r.name)
                put("u", r.streamUrl)
                put("s", r.subtitle)
                put("a", r.artworkUrl)
            })
        }
        context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
            .edit()
            .putString("data_$key", arr.toString())
            .putLong("ts_$key", System.currentTimeMillis())
            .apply()
    }

    private fun loadRadioListFromPrefs(context: Context, key: String): List<OnlineRadioHit> {
        val raw = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE).getString("data_$key", null)
            ?: return emptyList()
        val out = mutableListOf<OnlineRadioHit>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val n = o.optString("n")
                val u = o.optString("u")
                if (n.isNotBlank() && u.startsWith("http")) {
                    out.add(OnlineRadioHit(n, u, o.optString("s"), o.optString("a")))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun savePodcastListToPrefs(context: Context, key: String, list: List<PodcastPreset>) {
        val arr = JSONArray()
        list.take(70).forEach { p ->
            arr.put(JSONObject().apply {
                put("n", p.name)
                put("s", p.subtitle)
                put("rss", p.rssUrls.firstOrNull().orEmpty())
                put("art", p.artworkUrl)
                put("id", p.itunesId)
            })
        }
        context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
            .edit()
            .putString("data_$key", arr.toString())
            .putLong("ts_$key", System.currentTimeMillis())
            .apply()
    }

    private fun loadPodcastListFromPrefs(context: Context, key: String): List<PodcastPreset> {
        val raw = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE).getString("data_$key", null)
            ?: return emptyList()
        val out = mutableListOf<PodcastPreset>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val n = o.optString("n")
                if (n.isNotBlank()) {
                    out.add(
                        buildDynamicPodcastPreset(
                            name = n,
                            subtitle = o.optString("s"),
                            rssUrl = o.optString("rss"),
                            artworkUrl = o.optString("art"),
                            itunesId = o.optString("id"),
                            colorSeed = i
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return out
    }
}

// Magazyn Ulubionych i Ostatnio — obsługuje zarówno pozycje startowe, jak i dowolne stacje/podcasty z katalogów online!
object FavoritesAndRecentsStore {
    private const val PREF_NAME = "majster_auto_fav_recents"
    private const val KEY_FAV_RADIOS_V2 = "fav_radios_v2"
    private const val KEY_FAV_PODCASTS_V2 = "fav_podcasts_v2"
    private const val KEY_RECENT_RADIOS_V2 = "recent_radios_v2"

    private val defaultFavoriteRadioNames = listOf(
        "Plus Warszawa",
        "Radio ZET",
        "Złote Przeboje",
        "Radio Eska",
        "Radio 357",
        "Radio Nowy Świat"
    )

    private val defaultFavoritePodcastNames = listOf(
        "Przemek Górczyk",
        "Astrofaza",
        "Dział Zagraniczny",
        "Szewko • Na Wschód",
        "Radio Naukowe"
    )

    fun getFavoriteRadios(context: Context): List<SavedRadioItem> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_FAV_RADIOS_V2, null)
        if (raw != null) {
            val parsed = parseRadioItems(raw)
            if (parsed.isNotEmpty()) return parsed
        }
        return defaultFavoriteRadioNames.mapNotNull { defName ->
            Catalog.radios.firstOrNull { it.name.equals(defName, ignoreCase = true) }?.let { r ->
                SavedRadioItem(
                    name = r.name,
                    subtitle = r.subtitle,
                    streamUrl = r.directUrls.firstOrNull().orEmpty(),
                    artworkUrl = r.artworkUrl,
                    isCatalogPreset = true,
                    timestamp = System.currentTimeMillis()
                )
            }
        }
    }

    fun isRadioFavorite(context: Context, radioName: String): Boolean =
        getFavoriteRadios(context).any { it.name.equals(radioName, ignoreCase = true) }

    fun toggleFavoriteRadio(
        context: Context,
        name: String,
        subtitle: String = "",
        streamUrl: String = "",
        artworkUrl: String = ""
    ): Boolean {
        val current = getFavoriteRadios(context).toMutableList()
        val idx = current.indexOfFirst { it.name.equals(name, ignoreCase = true) }
        val nowFav = if (idx >= 0) {
            current.removeAt(idx)
            false
        } else {
            val preset = Catalog.radios.firstOrNull { it.name.equals(name, ignoreCase = true) }
            current.add(
                0,
                SavedRadioItem(
                    name = preset?.name ?: name,
                    subtitle = subtitle.ifBlank { preset?.subtitle ?: "Polskie Radio Online" },
                    streamUrl = streamUrl.ifBlank { preset?.directUrls?.firstOrNull().orEmpty() },
                    artworkUrl = artworkUrl.ifBlank { preset?.artworkUrl.orEmpty() },
                    isCatalogPreset = preset != null,
                    timestamp = System.currentTimeMillis()
                )
            )
            true
        }
        saveRadioItems(context, KEY_FAV_RADIOS_V2, current.take(50))
        return nowFav
    }

    fun getFavoritePodcastsList(context: Context): List<PodcastPreset> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_FAV_PODCASTS_V2, null)
        if (raw != null) {
            val out = mutableListOf<PodcastPreset>()
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val name = o.optString("name").trim()
                    if (name.isBlank()) continue
                    val catMatch = Catalog.podcasts.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    if (catMatch != null) {
                        out.add(catMatch)
                    } else {
                        out.add(
                            OnlineCatalogRepository.buildDynamicPodcastPreset(
                                name = name,
                                subtitle = o.optString("subtitle").ifBlank { "Ulubiony podcast" },
                                rssUrl = o.optString("rssUrl"),
                                artworkUrl = o.optString("artworkUrl"),
                                itunesId = o.optString("itunesId"),
                                colorSeed = i
                            )
                        )
                    }
                }
            } catch (_: Exception) {}
            if (out.isNotEmpty()) return out
        }
        return defaultFavoritePodcastNames.mapNotNull { defName ->
            Catalog.podcasts.firstOrNull { it.name.equals(defName, ignoreCase = true) }
        }
    }

    fun isPodcastFavorite(context: Context, podcastName: String): Boolean =
        getFavoritePodcastsList(context).any { it.name.equals(podcastName, ignoreCase = true) }

    fun toggleFavoritePodcast(context: Context, preset: PodcastPreset): Boolean {
        val current = getFavoritePodcastsList(context).toMutableList()
        val idx = current.indexOfFirst { it.name.equals(preset.name, ignoreCase = true) }
        val nowFav = if (idx >= 0) {
            current.removeAt(idx)
            false
        } else {
            current.add(0, preset)
            true
        }
        val arr = JSONArray()
        current.take(50).forEach { p ->
            arr.put(JSONObject().apply {
                put("name", p.name)
                put("subtitle", p.subtitle)
                put("rssUrl", p.rssUrls.firstOrNull().orEmpty())
                put("artworkUrl", p.artworkUrl)
                put("itunesId", p.itunesId)
            })
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FAV_PODCASTS_V2, arr.toString())
            .apply()
        return nowFav
    }

    fun recordRecentRadio(
        context: Context,
        name: String,
        subtitle: String,
        streamUrl: String,
        artworkUrl: String = "",
        isCatalogPreset: Boolean = false
    ) {
        if (name.isBlank()) return
        val current = getRecentRadiosRaw(context).toMutableList()
        current.removeAll { it.name.equals(name, ignoreCase = true) }
        current.add(
            0,
            SavedRadioItem(
                name = name,
                subtitle = subtitle,
                streamUrl = streamUrl,
                artworkUrl = artworkUrl,
                isCatalogPreset = isCatalogPreset,
                timestamp = System.currentTimeMillis()
            )
        )
        saveRadioItems(context, KEY_RECENT_RADIOS_V2, current.take(30))
    }

    fun getRecentRadios(context: Context): List<SavedRadioItem> {
        val saved = getRecentRadiosRaw(context)
        if (saved.isNotEmpty()) return saved
        return Catalog.radios.take(6).mapIndexed { idx, r ->
            SavedRadioItem(
                name = r.name,
                subtitle = r.subtitle,
                streamUrl = r.directUrls.firstOrNull().orEmpty(),
                artworkUrl = r.artworkUrl,
                isCatalogPreset = true,
                timestamp = System.currentTimeMillis() - idx * 60_000L
            )
        }
    }

    private fun getRecentRadiosRaw(context: Context): List<SavedRadioItem> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RECENT_RADIOS_V2, null) ?: return emptyList()
        return parseRadioItems(raw)
    }

    private fun parseRadioItems(raw: String): List<SavedRadioItem> {
        val out = mutableListOf<SavedRadioItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("name").trim()
                if (name.isNotBlank()) {
                    out.add(
                        SavedRadioItem(
                            name = name,
                            subtitle = o.optString("subtitle"),
                            streamUrl = o.optString("streamUrl"),
                            artworkUrl = o.optString("artworkUrl"),
                            isCatalogPreset = o.optBoolean("isCatalogPreset", false),
                            timestamp = o.optLong("timestamp", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveRadioItems(context: Context, key: String, items: List<SavedRadioItem>) {
        val arr = JSONArray()
        items.forEach { r ->
            arr.put(JSONObject().apply {
                put("name", r.name)
                put("subtitle", r.subtitle)
                put("streamUrl", r.streamUrl)
                put("artworkUrl", r.artworkUrl)
                put("isCatalogPreset", r.isCatalogPreset)
                put("timestamp", r.timestamp)
            })
        }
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
        val trimmed = existing.take(30)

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
                put("artworkUrl", s.artworkUrl)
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
                        updatedAt = o.optLong("updatedAt", 0L),
                        artworkUrl = o.optString("artworkUrl", "")
                    )
                )
            }
        } catch (_: Exception) {}
        return out.sortedByDescending { it.updatedAt }
    }
}

// Generator logotypow stacji oraz przezroczystych ikon zakladek dla Android Auto
object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    const val ICON_STAR = "ICON_STAR"
    const val ICON_RECENT = "ICON_RECENT"
    const val ICON_RADIO = "ICON_RADIO"
    const val ICON_PODCAST = "ICON_PODCAST"
    const val ICON_CATALOG = "ICON_CATALOG"
    const val ICON_TOP = "ICON_TOP"

    fun getTabIconPngBytes(iconType: String): ByteArray {
        val cacheKey = "TAB_ICON_V4_$iconType"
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
                val cx = f * 0.5f
                val cy = f * 0.52f
                val r = f * 0.33f
                val oval = RectF(cx - r, cy - r, cx + r, cy + r)
                c.drawArc(oval, -55f, 305f, false, stroke)
                val arrowX = (cx + cos(Math.toRadians(-110.0)) * r).toFloat()
                val arrowY = (cy + sin(Math.toRadians(-110.0)) * r).toFloat()
                c.drawLine(arrowX, arrowY, arrowX - f * 0.02f, arrowY - f * 0.13f, stroke)
                c.drawLine(arrowX, arrowY, arrowX + f * 0.13f, arrowY - f * 0.01f, stroke)
                c.drawLine(cx, cy, cx, cy - r * 0.52f, stroke)
                c.drawLine(cx, cy, cx + r * 0.42f, cy + r * 0.22f, stroke)
            }
            ICON_RADIO -> {
                val body = RectF(f * 0.17f, f * 0.38f, f * 0.83f, f * 0.80f)
                c.drawRoundRect(body, f * 0.08f, f * 0.08f, stroke)
                c.drawLine(f * 0.28f, f * 0.38f, f * 0.68f, f * 0.18f, stroke)
                c.drawCircle(f * 0.70f, f * 0.17f, f * 0.038f, fill)
                c.drawCircle(f * 0.65f, f * 0.59f, f * 0.09f, stroke)
                c.drawLine(f * 0.28f, f * 0.52f, f * 0.45f, f * 0.52f, stroke)
                c.drawLine(f * 0.28f, f * 0.66f, f * 0.45f, f * 0.66f, stroke)
            }
            ICON_PODCAST -> {
                val capsule = RectF(f * 0.39f, f * 0.18f, f * 0.61f, f * 0.54f)
                c.drawRoundRect(capsule, f * 0.11f, f * 0.11f, stroke)
                val holder = RectF(f * 0.29f, f * 0.28f, f * 0.71f, f * 0.64f)
                c.drawArc(holder, 0f, 180f, false, stroke)
                c.drawLine(f * 0.5f, f * 0.64f, f * 0.5f, f * 0.80f, stroke)
                c.drawLine(f * 0.36f, f * 0.80f, f * 0.64f, f * 0.80f, stroke)
                val waveL = RectF(f * 0.16f, f * 0.22f, f * 0.42f, f * 0.54f)
                c.drawArc(waveL, 135f, 90f, false, stroke)
                val waveR = RectF(f * 0.58f, f * 0.22f, f * 0.84f, f * 0.54f)
                c.drawArc(waveR, -45f, 90f, false, stroke)
            }
            ICON_TOP -> {
                // Wykres slupkowy Top / Ranking na przezroczystym tle
                c.drawLine(f * 0.24f, f * 0.78f, f * 0.24f, f * 0.48f, stroke)
                c.drawLine(f * 0.42f, f * 0.78f, f * 0.42f, f * 0.24f, stroke)
                c.drawLine(f * 0.60f, f * 0.78f, f * 0.60f, f * 0.38f, stroke)
                c.drawLine(f * 0.78f, f * 0.78f, f * 0.78f, f * 0.56f, stroke)
            }
            else -> {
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

    fun getRadioLogoBytes(preset: RadioPreset): ByteArray =
        getPngBytes("BRAND_R_V4_${preset.name}", preset.code, "FM", preset.badgeBgHex, preset.badgeFgHex, preset.subtitleHex)

    fun getPodcastLogoBytes(preset: PodcastPreset): ByteArray =
        getPngBytes("BRAND_P_V4_${preset.name}", preset.topLine, preset.botLine, preset.badgeBgStart, preset.badgeBgEnd, preset.accentHex)

    fun getOnlineStationFallbackBytes(name: String): ByteArray {
        // Jesli nazwa pasuje do jednej z naszych znanych stacji, uzywamy jej oryginalnego logotypu!
        val norm = normalizePl(name)
        Catalog.radios.firstOrNull { normalizePl(it.name) == norm || it.keywords.any { k -> norm == k } }?.let {
            return getRadioLogoBytes(it)
        }
        val clean = name.removePrefix("Radio ").removePrefix("Polskie Radio ").trim()
        val words = clean.split(Regex("\\s+")).filter { it.isNotBlank() }
        val top = words.firstOrNull()?.uppercase(Locale.forLanguageTag("pl-PL"))?.take(7) ?: "RADIO"
        val bot = words.getOrNull(1)?.uppercase(Locale.forLanguageTag("pl-PL"))?.take(9) ?: "POLSKA"
        val accents = listOf("#00DCEB", "#FF6D00", "#FF4081", "#69F0AE", "#FFD740", "#EA80FC")
        val acc = accents.get((name.hashCode() and Int.MAX_VALUE) % accents.size)
        return getPngBytes("ONLINE_R_V4_$name", top, bot, "#1E293B", "#0F172A", acc)
    }

    fun getPngBytes(key: String, top: String, bot: String, bg1Hex: String, bg2Hex: String, accentHex: String): ByteArray {
        cache.get(key)?.let { return it }

        val size = 240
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
            normKey.contains("plus") || normTop.contains("plus") -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#F8F1EC"), Color.parseColor("#EDE2DA"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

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

                shapePaint.color = Color.parseColor("#E30613")
                shapePaint.style = Paint.Style.STROKE
                shapePaint.strokeWidth = h * 0.032f
                shapePaint.strokeCap = Paint.Cap.ROUND
                c.drawLine(w * 0.16f, h * 0.73f, w * 0.84f, h * 0.68f, shapePaint)
            }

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

                shapePaint.style = Paint.Style.FILL
                shapePaint.color = Color.parseColor("#FF1744")
                val p1 = Path().apply {
                    moveTo(w * 0.77f, h * 0.37f); lineTo(w * 0.87f, h * 0.49f); lineTo(w * 0.77f, h * 0.61f); close()
                }
                val p2 = Path().apply {
                    moveTo(w * 0.85f, h * 0.37f); lineTo(w * 0.95f, h * 0.49f); lineTo(w * 0.85f, h * 0.61f); close()
                }
                c.drawPath(p1, shapePaint)
                c.drawPath(p2, shapePaint)
            }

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

            normKey.startsWith("brand_p_") || normKey.startsWith("p_") || normKey.startsWith("hist_") -> {
                val c1 = runCatching { Color.parseColor(bg1Hex) }.getOrDefault(Color.parseColor("#1E293B"))
                val c2 = runCatching { Color.parseColor(bg2Hex) }.getOrDefault(Color.parseColor("#0F172A"))
                val acc = runCatching { Color.parseColor(accentHex) }.getOrDefault(Color.parseColor("#FF8A00"))

                val brightTop = Color.rgb(
                    (Color.red(c1) + (Color.red(acc) * 0.35f).toInt()).coerceAtMost(255),
                    (Color.green(c1) + (Color.green(acc) * 0.35f).toInt()).coerceAtMost(255),
                    (Color.blue(c1) + (Color.blue(acc) * 0.35f).toInt()).coerceAtMost(255)
                )
                bgPaint.shader = LinearGradient(0f, 0f, w, h, brightTop, c2, Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)

                shapePaint.shader = RadialGradient(
                    w * 0.80f, h * 0.20f, w * 0.58f,
                    Color.argb(95, Color.red(acc), Color.green(acc), Color.blue(acc)),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
                c.drawRoundRect(fullRect, radius, radius, shapePaint)
                shapePaint.shader = null

                shapePaint.style = Paint.Style.FILL
                shapePaint.color = acc
                c.drawRoundRect(RectF(w * 0.12f, h * 0.12f, w * 0.56f, h * 0.24f), h * 0.06f, h * 0.06f, shapePaint)
                subPaint.color = Color.parseColor("#0B0F17")
                subPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                subPaint.textSize = h * 0.068f
                c.drawText("PODCAST", w * 0.34f, h * 0.205f, subPaint)

                textPaint.textAlign = Paint.Align.LEFT
                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = if (top.length <= 5) h * 0.21f else h * 0.155f
                c.drawText(top.take(10), w * 0.12f, h * 0.54f, textPaint)

                textPaint.color = acc
                textPaint.textSize = if (bot.length <= 6) h * 0.175f else h * 0.135f
                c.drawText(bot.take(11), w * 0.12f, h * 0.74f, textPaint)

                shapePaint.color = Color.argb(190, Color.red(acc), Color.green(acc), Color.blue(acc))
                c.drawRoundRect(RectF(w * 0.12f, h * 0.84f, w * 0.88f, h * 0.875f), h * 0.02f, h * 0.02f, shapePaint)
            }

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
                textPaint.textSize = if (top.length <= 4) h * 0.27f else h * 0.185f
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
        bmp.compress(format, 80, bos)
        bmp.recycle()
        val bytes = bos.toByteArray()
        cache.put(key, bytes)
        return bytes
    }
}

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
    private var currentArtUrl: String = ""
    private var currentOnlineRadioHit: OnlineRadioHit? = null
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
                            updatedAt = System.currentTimeMillis(),
                            artworkUrl = pod.artworkUrl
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
            OnlineCatalogRepository.warmUpInBackground(app)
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
        val onlineHit = currentOnlineRadioHit
        if (onlineHit != null && onlineHit.streamUrl.startsWith("http")) {
            statusDetail = "Odzyskano zasięg — wznawiam ${onlineHit.name}..."
            notifyUiState()
            playUrlInternal(onlineHit.streamUrl, onlineHit.name, onlineHit.subtitle, currentArtBytes, 0L, onlineHit.artworkUrl)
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
        val radioName = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
        return FavoritesAndRecentsStore.isRadioFavorite(c, radioName)
    }

    fun toggleCurrentItemFavorite(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        val pod = currentPodcastPreset
        val nowFav = if (pod != null) {
            FavoritesAndRecentsStore.toggleFavoritePodcast(c, pod)
        } else {
            val online = currentOnlineRadioHit
            if (online != null) {
                FavoritesAndRecentsStore.toggleFavoriteRadio(
                    c,
                    name = online.name,
                    subtitle = online.subtitle,
                    streamUrl = online.streamUrl,
                    artworkUrl = online.artworkUrl
                )
            } else {
                val r = lastActiveRadioPreset ?: Catalog.radios.first()
                FavoritesAndRecentsStore.toggleFavoriteRadio(
                    c,
                    name = r.name,
                    subtitle = r.subtitle,
                    streamUrl = r.directUrls.firstOrNull().orEmpty(),
                    artworkUrl = r.artworkUrl
                )
            }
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
            .setUserAgent("Mozilla/5.0 (Linux; Android 14) MajsterRadio/2.6")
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
                        seekMs = 0L,
                        artUrl = currentArtUrl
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
                    updatedAt = System.currentTimeMillis(),
                    artworkUrl = pod.artworkUrl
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
        artBytes: ByteArray?,
        artUrl: String = ""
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
        if (artUrl.startsWith("https://")) {
            metaBuilder.setArtworkUri(Uri.parse(artUrl))
        }
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(Uri.parse(streamUrl))
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    @OptIn(UnstableApi::class)
    private fun playUrlInternal(
        url: String,
        title: String,
        sub: String,
        artBytes: ByteArray?,
        seekMs: Long,
        artUrl: String = ""
    ) {
        val ctx = appContext ?: return
        waitingForNetworkRecovery = false
        ensurePlaybackServiceRunning()
        val exo = ensurePlayer(ctx)
        if (artBytes != null) currentArtBytes = artBytes
        currentArtUrl = artUrl

        syncPreferredBluetoothDeviceOnPlayer()

        val item = buildPlayableMediaItem(url, url, title, sub, currentArtBytes, artUrl)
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
        currentOnlineRadioHit = null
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
                artworkUrl = preset.artworkUrl,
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
        currentArtUrl = preset.artworkUrl
        notifyUiState()
        return buildPlayableMediaItem(
            mediaId = "radio:${preset.name}",
            streamUrl = preset.directUrls.first(),
            title = preset.name,
            subtitle = preset.subtitle,
            artBytes = art,
            artUrl = preset.artworkUrl
        )
    }

    suspend fun prepareOnlineRadioStateForAuto(name: String, subtitle: String, streamUrl: String, artworkUrl: String = ""): MediaItem {
        val ctx = appContext
        val resolvedArtBytes = if (ctx != null && artworkUrl.startsWith("http")) {
            withContext(Dispatchers.IO) {
                OnlineArtworkCache.fetchAndCacheBytes(ctx, artworkUrl, 256)
            } ?: CarArtGenerator.getOnlineStationFallbackBytes(name)
        } else {
            CarArtGenerator.getOnlineStationFallbackBytes(name)
        }

        return withContext(Dispatchers.Main) {
            saveSnapshotNow()
            waitingForNetworkRecovery = false
            currentPodcastPreset = null
            currentEpisodeItem = null
            lastActiveRadioPreset = null
            lastCustomRadioQuery = name
            currentOnlineRadioHit = OnlineRadioHit(name, streamUrl, subtitle, artworkUrl)
            activeId = ""
            frequencyTag = "ONLINE • LIVE"
            channelTitle = name
            statusDetail = subtitle.ifBlank { "Polskie Radio Online" }
            currentStreamQueue = listOf(streamUrl)
            currentStreamIndex = 0

            ctx?.let { c ->
                FavoritesAndRecentsStore.recordRecentRadio(
                    c,
                    name = name,
                    subtitle = subtitle.ifBlank { "Polskie Radio Online" },
                    streamUrl = streamUrl,
                    artworkUrl = artworkUrl,
                    isCatalogPreset = false
                )
                onAutoCatalogChanged?.invoke()
            }

            currentArtBytes = resolvedArtBytes
            currentArtUrl = artworkUrl
            notifyUiState()
            buildPlayableMediaItem(
                mediaId = "online_radio:${URLEncoder.encode(name, "UTF-8")}:::${URLEncoder.encode(streamUrl, "UTF-8")}",
                streamUrl = streamUrl,
                title = name,
                subtitle = subtitle.ifBlank { "Polskie Radio Online" },
                artBytes = resolvedArtBytes,
                artUrl = artworkUrl
            )
        }
    }

    suspend fun preparePodcastStateForAuto(preset: PodcastPreset, ep: EpisodeItem): Pair<MediaItem, Long> {
        val ctx = appContext
        OnlineCatalogRepository.registerPodcast(preset)
        val resolvedArtBytes = if (ctx != null && preset.artworkUrl.startsWith("http")) {
            withContext(Dispatchers.IO) {
                OnlineArtworkCache.fetchAndCacheBytes(ctx, preset.artworkUrl, 256)
            } ?: CarArtGenerator.getPodcastLogoBytes(preset)
        } else {
            CarArtGenerator.getPodcastLogoBytes(preset)
        }

        return withContext(Dispatchers.Main) {
            saveSnapshotNow()
            waitingForNetworkRecovery = false
            currentPodcastPreset = preset
            currentEpisodeItem = ep
            currentOnlineRadioHit = null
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

            currentArtBytes = resolvedArtBytes
            currentArtUrl = preset.artworkUrl
            notifyUiState()
            val item = buildPlayableMediaItem(
                mediaId = "pod_url:${ep.audioUrl}",
                streamUrl = ep.audioUrl,
                title = ep.title,
                subtitle = preset.name,
                artBytes = resolvedArtBytes,
                artUrl = preset.artworkUrl
            )
            item to resumeMs
        }
    }

    fun playRadioPreset(preset: RadioPreset, speakConfirm: Boolean = true) {
        saveSnapshotNow()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        currentOnlineRadioHit = null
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
                artworkUrl = preset.artworkUrl,
                isCatalogPreset = true
            )
            onAutoCatalogChanged?.invoke()
        }

        val art = CarArtGenerator.getRadioLogoBytes(preset)
        currentArtBytes = art
        currentArtUrl = preset.artworkUrl

        if (preset.directUrls.isNotEmpty()) {
            currentStreamQueue = preset.directUrls
            currentStreamIndex = 0
            statusDetail = "${preset.subtitle} • TRANSMISJA LIVE"
            notifyUiState()
            playUrlInternal(preset.directUrls.first(), preset.name, preset.subtitle, art, 0L, preset.artworkUrl)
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
                    playUrlInternal(dynamic.first(), preset.name, preset.subtitle, art, 0L, preset.artworkUrl)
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

        scope.launch {
            val hits = withContext(Dispatchers.IO) { searchRadioBrowserStations(query, limit = 6) }
            if (hits.isNotEmpty()) {
                val best = hits.first()
                currentOnlineRadioHit = best
                currentStreamQueue = hits.map { it.streamUrl }
                currentStreamIndex = 0
                statusDetail = "${best.subtitle} • NA ŻYWO"
                val ctx = appContext
                val art = if (ctx != null && best.artworkUrl.startsWith("http")) {
                    withContext(Dispatchers.IO) { OnlineArtworkCache.fetchAndCacheBytes(ctx, best.artworkUrl, 256) }
                        ?: CarArtGenerator.getOnlineStationFallbackBytes(best.name)
                } else {
                    CarArtGenerator.getOnlineStationFallbackBytes(best.name)
                }
                currentArtBytes = art
                currentArtUrl = best.artworkUrl
                ctx?.let { c ->
                    FavoritesAndRecentsStore.recordRecentRadio(
                        c,
                        name = best.name,
                        subtitle = best.subtitle,
                        streamUrl = best.streamUrl,
                        artworkUrl = best.artworkUrl,
                        isCatalogPreset = false
                    )
                    onAutoCatalogChanged?.invoke()
                }
                notifyUiState()
                playUrlInternal(best.streamUrl, best.name, best.subtitle, art, 0L, best.artworkUrl)
            } else {
                updateStatus("BRAK SYGNAŁU", "Nie znaleziono stacji: $query")
            }
        }
    }

    fun nextRadioPreset(speakConfirm: Boolean = false) {
        val ctx = appContext
        val favs = if (ctx != null) FavoritesAndRecentsStore.getFavoriteRadios(ctx) else emptyList()
        if (favs.size >= 2) {
            val curName = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
            val idx = favs.indexOfFirst { it.name.equals(curName, ignoreCase = true) }
            val nextFav = favs.get((idx + 1) % favs.size)
            val catMatch = Catalog.radios.firstOrNull { it.name.equals(nextFav.name, ignoreCase = true) }
            if (catMatch != null) {
                playRadioPreset(catMatch, speakConfirm = speakConfirm)
                return
            } else if (nextFav.streamUrl.startsWith("http")) {
                currentOnlineRadioHit = OnlineRadioHit(nextFav.name, nextFav.streamUrl, nextFav.subtitle, nextFav.artworkUrl)
                val art = CarArtGenerator.getOnlineStationFallbackBytes(nextFav.name)
                playUrlInternal(nextFav.streamUrl, nextFav.name, nextFav.subtitle, art, 0L, nextFav.artworkUrl)
                return
            }
        }
        val curIdx = Catalog.radios.indexOfFirst { "R:${it.name}" == activeId }
        val next = Catalog.radios.get((curIdx + 1) % Catalog.radios.size)
        playRadioPreset(next, speakConfirm = speakConfirm)
    }

    fun prevRadioPreset(speakConfirm: Boolean = false) {
        val ctx = appContext
        val favs = if (ctx != null) FavoritesAndRecentsStore.getFavoriteRadios(ctx) else emptyList()
        if (favs.size >= 2) {
            val curName = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
            val idx = favs.indexOfFirst { it.name.equals(curName, ignoreCase = true) }.let { if (it < 0) 0 else it }
            val prevFav = favs.get((idx - 1 + favs.size) % favs.size)
            val catMatch = Catalog.radios.firstOrNull { it.name.equals(prevFav.name, ignoreCase = true) }
            if (catMatch != null) {
                playRadioPreset(catMatch, speakConfirm = speakConfirm)
                return
            } else if (prevFav.streamUrl.startsWith("http")) {
                currentOnlineRadioHit = OnlineRadioHit(prevFav.name, prevFav.streamUrl, prevFav.subtitle, prevFav.artworkUrl)
                val art = CarArtGenerator.getOnlineStationFallbackBytes(prevFav.name)
                playUrlInternal(prevFav.streamUrl, prevFav.name, prevFav.subtitle, art, 0L, prevFav.artworkUrl)
                return
            }
        }
        val curIdx = Catalog.radios.indexOfFirst { "R:${it.name}" == activeId }.let { if (it < 0) 0 else it }
        val prev = Catalog.radios.get((curIdx - 1 + Catalog.radios.size) % Catalog.radios.size)
        playRadioPreset(prev, speakConfirm = speakConfirm)
    }

    suspend fun fetchPodcastEpisodesList(preset: PodcastPreset, maxCount: Int = 35): List<EpisodeItem> {
        OnlineCatalogRepository.registerPodcast(preset)
        val cached = episodesMemoryCache.get(preset.name)
        if (cached != null && cached.isNotEmpty() && (maxCount <= 35 || cached.size >= maxCount)) {
            return cached.take(maxCount)
        }
        val list = withContext(Dispatchers.IO) {
            val feeds = mutableListOf<String>()
            feeds.addAll(preset.rssUrls.filter { it.startsWith("http") })
            if (feeds.isEmpty() && preset.itunesId.isNotBlank()) {
                OnlineCatalogRepository.lookupFeedUrlByItunesId(preset.itunesId)?.let { feeds.add(it) }
            }
            if (feeds.isEmpty()) {
                findFeedViaItunes(preset.itunesQuery.ifBlank { preset.name })?.let { feeds.add(it) }
            } else {
                findFeedViaItunes(preset.itunesQuery.ifBlank { preset.name })?.let {
                    if (!feeds.contains(it)) feeds.add(it)
                }
            }
            for (feed in feeds) {
                val parsed = parseAllEpisodesFromRss(feed, maxCount = maxCount.coerceAtLeast(35))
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
        OnlineCatalogRepository.registerPodcast(preset)
        currentPodcastPreset = preset
        currentEpisodeItem = ep
        currentOnlineRadioHit = null
        activeId = "P:${preset.name}"
        frequencyTag = "PODCAST • RSS"

        val saved = if (autoResume) PodcastHistoryStore.getForUrl(ctx, ep.audioUrl) else null
        val resumeMs = if (saved != null && (saved.durationMs == 0L || saved.positionMs < saved.durationMs - 15000L)) {
            saved.positionMs
        } else 0L

        currentStreamQueue = listOf(ep.audioUrl)
        currentStreamIndex = 0

        val art = OnlineArtworkCache.getCachedBytes(ctx, preset.artworkUrl)
            ?: CarArtGenerator.getPodcastLogoBytes(preset)
        currentArtBytes = art
        currentArtUrl = preset.artworkUrl

        val resumeTag = if (resumeMs > 10000L) " (od ${resumeMs / 60000L} min)" else ""
        updateStatus(preset.name, "ODCINEK$resumeTag: ${ep.title}")
        if (speakConfirm) speak("Odtwarzam ${preset.name}")
        playUrlInternal(ep.audioUrl, ep.title, preset.name, art, resumeMs, preset.artworkUrl)

        if (preset.artworkUrl.startsWith("http")) {
            scope.launch(Dispatchers.IO) {
                OnlineArtworkCache.fetchAndCacheBytes(ctx, preset.artworkUrl, 256)
            }
        }
    }

    fun resumeSavedPodcast(saved: SavedProgress) {
        val ctx = appContext
        val preset = (if (ctx != null) OnlineCatalogRepository.findPodcastByName(ctx, saved.podcastName) else null)
            ?: OnlineCatalogRepository.buildDynamicPodcastPreset(
                name = saved.podcastName,
                subtitle = "Kontynuacja odcinka",
                rssUrl = "",
                artworkUrl = saved.artworkUrl
            )
        val ep = EpisodeItem(title = saved.episodeTitle, audioUrl = saved.audioUrl)
        playPodcastEpisode(preset, ep, autoResume = true)
    }

    fun playPodcastLatest(preset: PodcastPreset, speakConfirm: Boolean = true) {
        OnlineCatalogRepository.registerPodcast(preset)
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
        val list = appContext?.let { OnlineCatalogRepository.getAllKnownPodcastsMerged(it) } ?: Catalog.podcasts
        val idx = list.indexOfFirst { it.name == curName }
        val next = list.get((idx + 1) % list.size)
        playPodcastLatest(next, speakConfirm = false)
    }

    fun prevPodcastPreset() {
        val curName = currentPodcastPreset?.name
        val list = appContext?.let { OnlineCatalogRepository.getAllKnownPodcastsMerged(it) } ?: Catalog.podcasts
        val idx = list.indexOfFirst { it.name == curName }.let { if (it < 0) 0 else it }
        val prev = list.get((idx - 1 + list.size) % list.size)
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
                    val ctx = appContext
                    val knownList = if (ctx != null) OnlineCatalogRepository.getAllKnownPodcastsMerged(ctx) else Catalog.podcasts
                    val pod = knownList.firstOrNull { p ->
                        normalizePl(p.name).contains(normTarget) ||
                            p.keywords.any { normTarget.contains(it) }
                    } ?: OnlineCatalogRepository.buildDynamicPodcastPreset(
                        name = d.target.ifBlank { "Astrofaza" },
                        subtitle = "Wyszukiwanie głosowe",
                        rssUrl = ""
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

    fun searchRadioBrowserStations(query: String, limit: Int = 10): List<OnlineRadioHit> {
        val mirrors = listOf("de1.api.radio-browser.info", "fi1.api.radio-browser.info", "at1.api.radio-browser.info")
        val enc = URLEncoder.encode(query, "UTF-8")
        for (host in mirrors) {
            try {
                val url = "https://$host/json/stations/search?name=$enc&countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=$limit"
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.6").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val parsed = OnlineCatalogRepository.parseRadioBrowserArray(resp.body?.string().orEmpty())
                        if (parsed.isNotEmpty()) return parsed
                    }
                }
            } catch (_: Exception) {}
        }
        return emptyList()
    }

    private fun findFeedViaItunes(query: String): String? {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&media=podcast&country=PL&limit=5"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.6").build()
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

    private fun parseAllEpisodesFromRss(rssUrl: String, maxCount: Int = 35): List<EpisodeItem> {
        val list = mutableListOf<EpisodeItem>()
        try {
            val req = Request.Builder()
                .url(rssUrl)
                .header("User-Agent", "Mozilla/5.0 MajsterRadio/2.6")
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

        // 4 GŁÓWNE ZAKŁADKI W ANDROID AUTO: Ulubione / Ostatnio / Radio / Podcasty
        private const val TAB_FAV_RADIOS = "tab_fav_radios"
        private const val TAB_RECENT_RADIOS = "tab_recent_radios"
        private const val TAB_ALL_RADIOS = "tab_all_radios"
        private const val TAB_PODCASTS_ROOT = "tab_podcasts_root"

        // PODMENU PODCASTÓW: Ulubione / Ostatnio / Katalog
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

                // 1. Dynamiczna kategoria stacji radiowych z Radio-Browser (np. Top 100 Polska, Rock, Lata 80/90...)
                if (parentId.startsWith("radio_cat:")) {
                    val catId = parentId.removePrefix("radio_cat:")
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val stations = OnlineCatalogRepository.getRadiosForCategory(this@PlaybackService, catId)
                        val out = stations.take(75).map { hit ->
                            buildOnlineRadioPlayableItem(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl)
                        }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(out, page, pageSize)), params))
                    }
                    return future
                }

                // 2. Dynamiczna kategoria podcastow z Apple Podcasts / iTunes PL (np. Top Polska, Kryminalne, Historia...)
                if (parentId.startsWith("pod_cat:")) {
                    val catId = parentId.removePrefix("pod_cat:")
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val channels = OnlineCatalogRepository.getPodcastsForCategory(this@PlaybackService, catId)
                        val out = channels.take(55).map { pod ->
                            buildPodcastChannelBrowsableItem(pod)
                        }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(out, page, pageSize)), params))
                    }
                    return future
                }

                // 3. Lista odcinkow wybranego kanalu podcastowego (dziala zarowno dla wbudowanych, jak i online z Apple Podcasts!)
                if (parentId.startsWith("pod_chan:")) {
                    val preset = decodePodcastChannelId(parentId.removePrefix("pod_chan:"))
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val eps = RadioCommander.fetchPodcastEpisodesList(preset, maxCount = 30)
                        val httpsArt = preset.artworkUrl.takeIf { it.startsWith("https://") }
                        val fallbackArt = if (httpsArt == null) CarArtGenerator.getPodcastLogoBytes(preset) else null

                        val out = mutableListOf<MediaItem>()
                        val latestMeta = MediaMetadata.Builder()
                            .setTitle("▶ Najnowszy odcinek • ${preset.name}")
                            .setSubtitle(preset.subtitle)
                            .setIsBrowsable(false)
                            .setIsPlayable(true)
                        if (httpsArt != null) latestMeta.setArtworkUri(Uri.parse(httpsArt))
                        else if (fallbackArt != null) latestMeta.setArtworkData(fallbackArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)

                        val encodedChanToken = encodePodcastChannelToken(preset)
                        out.add(
                            MediaItem.Builder()
                                .setMediaId("pod_latest:$encodedChanToken")
                                .setMediaMetadata(latestMeta.build())
                                .build()
                        )

                        eps.take(25).forEachIndexed { idx, ep ->
                            val saved = PodcastHistoryStore.getForUrl(this@PlaybackService, ep.audioUrl)
                            val sub = buildString {
                                if (saved != null && saved.positionMs > 10000L) {
                                    append("↺ od ${saved.positionMs / 60000L} min • ")
                                }
                                append(ep.pubDate.take(16).ifBlank { "Odcinek #${idx + 1}" })
                                if (ep.durationLabel.isNotBlank()) append(" (${ep.durationLabel})")
                            }
                            val epMeta = MediaMetadata.Builder()
                                .setTitle(ep.title)
                                .setSubtitle(sub)
                                .setIsBrowsable(false)
                                .setIsPlayable(true)
                            if (httpsArt != null) epMeta.setArtworkUri(Uri.parse(httpsArt))
                            else if (fallbackArt != null) epMeta.setArtworkData(fallbackArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)

                            out.add(
                                MediaItem.Builder()
                                    .setMediaId("pod_ep:$encodedChanToken:::$idx")
                                    .setMediaMetadata(epMeta.build())
                                    .build()
                            )
                        }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(out, page, pageSize)), params))
                    }
                    return future
                }

                val items = mutableListOf<MediaItem>()
                when (parentId) {
                    ROOT_ID -> {
                        val favIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_STAR)
                        val recentIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RECENT)
                        val radioIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RADIO)
                        val podIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_PODCAST)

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
                        items.add(
                            browsableTabOrFolder(
                                id = TAB_ALL_RADIOS,
                                title = "Radio",
                                sub = "Setki polskich stacji i kategorie",
                                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                                browsableChildStyle = STYLE_LIST,
                                playableChildStyle = STYLE_LIST,
                                artBytes = radioIcon
                            )
                        )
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

                    // ZAKŁADKA 1: ULUBIONE (wyłącznie RADIA — duże kafelki z oryginalnymi logotypami)
                    TAB_FAV_RADIOS -> {
                        FavoritesAndRecentsStore.getFavoriteRadios(this@PlaybackService).forEach { fav ->
                            val preset = Catalog.radios.firstOrNull { it.name.equals(fav.name, ignoreCase = true) }
                            if (preset != null) {
                                items.add(buildRadioPlayableItem(preset))
                            } else if (fav.streamUrl.startsWith("http")) {
                                items.add(buildOnlineRadioPlayableItem(fav.name, fav.subtitle, fav.streamUrl, fav.artworkUrl))
                            }
                        }
                    }

                    // ZAKŁADKA 2: OSTATNIO (wyłącznie RADIA — chronologiczna lista)
                    TAB_RECENT_RADIOS -> {
                        FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService).forEach { rec ->
                            val preset = Catalog.radios.firstOrNull { it.name.equals(rec.name, ignoreCase = true) }
                            if (preset != null) {
                                items.add(buildRadioPlayableItem(preset))
                            } else if (rec.streamUrl.startsWith("http")) {
                                items.add(buildOnlineRadioPlayableItem(rec.name, rec.subtitle, rec.streamUrl, rec.artworkUrl))
                            }
                        }
                    }

                    // ZAKŁADKA 3: RADIO (automatyczne katalogi online + stacje główne A–Z)
                    TAB_ALL_RADIOS -> {
                        val topIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_TOP)
                        val radioIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RADIO)

                        // Katalogi online z setkami polskich stacji z Radio-Browser
                        OnlineCatalogRepository.radioCategories.forEachIndexed { idx, cat ->
                            items.add(
                                browsableTabOrFolder(
                                    id = "radio_cat:${cat.id}",
                                    title = cat.title,
                                    sub = cat.subtitle,
                                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                                    browsableChildStyle = STYLE_LIST,
                                    playableChildStyle = STYLE_LIST,
                                    artBytes = if (idx == 0) topIcon else radioIcon,
                                    groupTitle = "Katalogi Polskich Stacji Online"
                                )
                            )
                        }

                        // Szybki dostep A–Z pod katalogami
                        Catalog.radios
                            .sortedBy { normalizePl(it.name.removePrefix("Radio ").trim()) }
                            .forEach { r ->
                                items.add(buildRadioPlayableItem(r, groupTitle = "Polecane Stacje A–Z"))
                            }
                    }

                    // ZAKŁADKA 4: PODCASTY -> Ulubione / Ostatnio / Katalog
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
                                sub = "Top Polska i kategorie tematyczne online",
                                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                                browsableChildStyle = STYLE_LIST,
                                playableChildStyle = STYLE_LIST,
                                artBytes = catalogIcon
                            )
                        )
                    }

                    // PODCASTY -> ULUBIONE
                    POD_SUB_FAVORITES -> {
                        FavoritesAndRecentsStore.getFavoritePodcastsList(this@PlaybackService).forEach { p ->
                            items.add(buildPodcastChannelBrowsableItem(p))
                        }
                    }

                    // PODCASTY -> OSTATNIO
                    POD_SUB_RECENT -> {
                        val savedList = PodcastHistoryStore.getAll(this@PlaybackService).take(25)
                        if (savedList.isNotEmpty()) {
                            savedList.forEachIndexed { idx, s ->
                                val min = (s.positionMs / 60000L).coerceAtLeast(1L)
                                val matchedPod = OnlineCatalogRepository.findPodcastByName(this@PlaybackService, s.podcastName)
                                val httpsArt = s.artworkUrl.ifBlank { matchedPod?.artworkUrl.orEmpty() }.takeIf { it.startsWith("https://") }
                                val meta = MediaMetadata.Builder()
                                    .setTitle(s.episodeTitle)
                                    .setSubtitle("${s.podcastName} • ↺ od ${min} min")
                                    .setIsBrowsable(false)
                                    .setIsPlayable(true)
                                if (httpsArt != null) {
                                    meta.setArtworkUri(Uri.parse(httpsArt))
                                } else {
                                    val art = if (matchedPod != null) {
                                        CarArtGenerator.getPodcastLogoBytes(matchedPod)
                                    } else {
                                        CarArtGenerator.getPngBytes(
                                            "HIST_${s.podcastName}",
                                            s.podcastName.take(8).uppercase(Locale.ROOT),
                                            "WZNÓW",
                                            "#1E293B", "#0F172A", s.accentHex
                                        )
                                    }
                                    meta.setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                }
                                items.add(
                                    MediaItem.Builder()
                                        .setMediaId("saved:$idx")
                                        .setMediaMetadata(meta.build())
                                        .build()
                                )
                            }
                        } else {
                            Catalog.podcasts.take(6).forEach { p ->
                                items.add(buildPodcastChannelBrowsableItem(p))
                            }
                        }
                    }

                    // PODCASTY -> KATALOG (automatyczne rankingi i kategorie z Apple Podcasts PL + sprawdzone kanały)
                    POD_SUB_CATALOG -> {
                        val topIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_TOP)
                        val podIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_PODCAST)

                        OnlineCatalogRepository.podcastCategories.forEachIndexed { idx, cat ->
                            items.add(
                                browsableTabOrFolder(
                                    id = "pod_cat:${cat.id}",
                                    title = cat.title,
                                    sub = cat.subtitle,
                                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                                    browsableChildStyle = STYLE_GRID,
                                    playableChildStyle = STYLE_LIST,
                                    artBytes = if (idx == 0) topIcon else podIcon,
                                    groupTitle = "Kategorie Online (Apple Podcasts Polska)"
                                )
                            )
                        }

                        Catalog.podcasts.forEach { p ->
                            items.add(buildPodcastChannelBrowsableItem(p, groupTitle = "Wybrane Kanały Startowe"))
                        }
                    }
                }
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(items, page, pageSize)), params))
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

            // Lupka wyszukiwania (🔍) przeszukuje jednoczesnie: wbudowane stacje, setki polskich stacji online w Radio-Browser oraz tysiace polskich podcastow w Apple Podcasts!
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

    private fun encodePodcastChannelToken(p: PodcastPreset): String {
        OnlineCatalogRepository.registerPodcast(p)
        val n = URLEncoder.encode(p.name, "UTF-8")
        val rss = URLEncoder.encode(p.rssUrls.firstOrNull().orEmpty(), "UTF-8")
        val art = URLEncoder.encode(p.artworkUrl, "UTF-8")
        val id = URLEncoder.encode(p.itunesId, "UTF-8")
        return "$n|$rss|$art|$id"
    }

    private fun decodePodcastChannelId(token: String): PodcastPreset {
        if (!token.contains("|")) {
            return OnlineCatalogRepository.findPodcastByName(this, token)
                ?: OnlineCatalogRepository.buildDynamicPodcastPreset(token, "Podcast", "")
        }
        val parts = token.split("|")
        val name = URLDecoder.decode(parts.getOrNull(0).orEmpty(), "UTF-8").ifBlank { "Podcast" }
        val rss = URLDecoder.decode(parts.getOrNull(1).orEmpty(), "UTF-8")
        val art = URLDecoder.decode(parts.getOrNull(2).orEmpty(), "UTF-8")
        val id = URLDecoder.decode(parts.getOrNull(3).orEmpty(), "UTF-8")
        OnlineCatalogRepository.findPodcastByName(this, name)?.let { existing ->
            if (existing.rssUrls.isNotEmpty() || rss.isBlank()) return existing
        }
        return OnlineCatalogRepository.buildDynamicPodcastPreset(
            name = name,
            subtitle = "Podcast • Polska",
            rssUrl = rss,
            artworkUrl = art,
            itunesId = id
        ).also { OnlineCatalogRepository.registerPodcast(it) }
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
            return Catalog.radios.take(8).map { buildRadioPlayableItem(it, groupTitle = "Stacje radiowe") }
        }

        val out = mutableListOf<MediaItem>()

        // 1. Wbudowane stacje radiowe
        Catalog.radios.filter { r ->
            normalizePl(r.name).contains(norm) ||
                normalizePl(r.subtitle).contains(norm) ||
                r.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { r ->
            out.add(buildRadioPlayableItem(r, groupTitle = "Stacje radiowe"))
        }

        // 2. Polskie stacje radiowe na zywo z bazy Radio-Browser (1000+ stacji)
        val onlineRadios = RadioCommander.searchRadioBrowserStations(q, limit = 10)
        onlineRadios.forEach { hit ->
            val exists = out.any { normalizePl(it.mediaMetadata.title?.toString()) == normalizePl(hit.name) }
            if (!exists) {
                out.add(buildOnlineRadioPlayableItem(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl, groupTitle = "Stacje radiowe"))
            }
        }

        // 3. Kanaly podcastow — wbudowane + wyszukiwarka Apple Podcasts Polska na zywo!
        Catalog.podcasts.filter { p ->
            normalizePl(p.name).contains(norm) ||
                normalizePl(p.subtitle).contains(norm) ||
                p.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { p ->
            out.add(buildPodcastChannelBrowsableItem(p, groupTitle = "Podcasty"))
        }

        val onlinePodcasts = OnlineCatalogRepository.searchItunesPodcastsOnline(q, limit = 10)
        onlinePodcasts.forEach { pod ->
            val exists = out.any { normalizePl(it.mediaMetadata.title?.toString()) == normalizePl(pod.name) }
            if (!exists) {
                out.add(buildPodcastChannelBrowsableItem(pod, groupTitle = "Podcasty"))
            }
        }

        // 4. Odcinki w historii
        PodcastHistoryStore.getAll(this).forEachIndexed { idx, s ->
            if (normalizePl(s.episodeTitle).contains(norm) || normalizePl(s.podcastName).contains(norm)) {
                val min = (s.positionMs / 60000L).coerceAtLeast(1L)
                val grpExtras = Bundle().apply { putString(EXTRA_GROUP_TITLE_HINT, "Odcinki w historii") }
                val meta = MediaMetadata.Builder()
                    .setTitle(s.episodeTitle)
                    .setSubtitle("${s.podcastName} • ↺ od ${min} min")
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setExtras(grpExtras)
                if (s.artworkUrl.startsWith("https://")) {
                    meta.setArtworkUri(Uri.parse(s.artworkUrl))
                } else {
                    val art = CarArtGenerator.getPngBytes("HIST_${s.podcastName}", s.podcastName.take(7), "PODCAST", "#1E293B", "#0F172A", s.accentHex)
                    meta.setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
                out.add(
                    MediaItem.Builder()
                        .setMediaId("saved:$idx")
                        .setMediaMetadata(meta.build())
                        .build()
                )
            }
        }

        return out.take(30)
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

    private fun buildOnlineRadioPlayableItem(
        name: String,
        subtitle: String,
        streamUrl: String,
        artworkUrl: String = "",
        groupTitle: String? = null
    ): MediaItem {
        val encName = URLEncoder.encode(name, "UTF-8")
        val encSub = URLEncoder.encode(subtitle, "UTF-8")
        val encUrl = URLEncoder.encode(streamUrl, "UTF-8")
        val encArt = URLEncoder.encode(artworkUrl, "UTF-8")

        val meta = MediaMetadata.Builder()
            .setTitle(name)
            .setSubtitle(subtitle.ifBlank { "Polskie Radio Online" })
            .setIsBrowsable(false)
            .setIsPlayable(true)

        // Jesli stacja ma oficjalne logo HTTPS z Radio-Browser, przekazujemy lekkie URI (0 obciazenia pamieci Binder!),
        // a jesli nie — uzywamy czystego kafelka zastępczego lub lokalnego logotypu marki.
        val cachedBytes = OnlineArtworkCache.getCachedBytes(this, artworkUrl)
        when {
            cachedBytes != null -> meta.setArtworkData(cachedBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            artworkUrl.startsWith("https://") -> meta.setArtworkUri(Uri.parse(artworkUrl))
            else -> meta.setArtworkData(CarArtGenerator.getOnlineStationFallbackBytes(name), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        if (!groupTitle.isNullOrBlank()) {
            meta.setExtras(Bundle().apply { putString(EXTRA_GROUP_TITLE_HINT, groupTitle) })
        }
        return MediaItem.Builder()
            .setMediaId("online_radio:$encName:::$encSub:::$encUrl:::$encArt")
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun buildPodcastChannelBrowsableItem(p: PodcastPreset, groupTitle: String? = null): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
            if (!groupTitle.isNullOrBlank()) {
                putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
            }
        }
        val meta = MediaMetadata.Builder()
            .setTitle(p.name)
            .setSubtitle(p.subtitle)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setExtras(extras)

        val cachedBytes = OnlineArtworkCache.getCachedBytes(this, p.artworkUrl)
        when {
            cachedBytes != null -> meta.setArtworkData(cachedBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            p.artworkUrl.startsWith("https://") -> meta.setArtworkUri(Uri.parse(p.artworkUrl))
            else -> meta.setArtworkData(CarArtGenerator.getPodcastLogoBytes(p), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        return MediaItem.Builder()
            .setMediaId("pod_chan:${encodePodcastChannelToken(p)}")
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun browsableTabOrFolder(
        id: String,
        title: String,
        sub: String,
        mediaType: Int,
        browsableChildStyle: Int,
        playableChildStyle: Int,
        artBytes: ByteArray,
        groupTitle: String? = null
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_BROWSABLE_HINT, browsableChildStyle)
            putInt(EXTRA_PLAYABLE_HINT, playableChildStyle)
            if (!groupTitle.isNullOrBlank()) {
                putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
            }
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
                    val name = URLDecoder.decode(parts.getOrNull(0).orEmpty(), "UTF-8").ifBlank { "Radio Online" }
                    val sub = if (parts.size >= 3) URLDecoder.decode(parts.getOrNull(1).orEmpty(), "UTF-8") else "Polskie Radio Online"
                    val streamUrl = URLDecoder.decode(parts.getOrNull(if (parts.size >= 3) 2 else parts.lastIndex).orEmpty(), "UTF-8")
                    val artUrl = if (parts.size >= 4) URLDecoder.decode(parts.getOrNull(3).orEmpty(), "UTF-8") else ""
                    if (streamUrl.startsWith("http")) {
                        RadioCommander.prepareOnlineRadioStateForAuto(name, sub, streamUrl, artUrl) to 0L
                    } else {
                        withContext(Dispatchers.Main) {
                            RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L
                        }
                    }
                }
                id.startsWith("pod_latest:") -> {
                    val preset = decodePodcastChannelId(id.removePrefix("pod_latest:"))
                    val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                    if (eps.isNotEmpty()) {
                        RadioCommander.preparePodcastStateForAuto(preset, eps.first())
                    } else {
                        withContext(Dispatchers.Main) {
                            RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L
                        }
                    }
                }
                id.startsWith("pod_ep:") -> {
                    val payload = id.removePrefix("pod_ep:")
                    val chanToken = payload.substringBefore(":::")
                    val epIdx = payload.substringAfter(":::", "0").toIntOrNull() ?: 0
                    val preset = decodePodcastChannelId(chanToken)
                    val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                    val ep = eps.getOrNull(epIdx) ?: eps.firstOrNull()
                    if (ep != null) {
                        RadioCommander.preparePodcastStateForAuto(preset, ep)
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
                        val preset = OnlineCatalogRepository.findPodcastByName(this@PlaybackService, s.podcastName)
                            ?: OnlineCatalogRepository.buildDynamicPodcastPreset(
                                name = s.podcastName,
                                subtitle = "Kontynuacja",
                                rssUrl = "",
                                artworkUrl = s.artworkUrl
                            )
                        val ep = EpisodeItem(s.episodeTitle, s.audioUrl)
                        RadioCommander.preparePodcastStateForAuto(preset, ep)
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
            val knownPods = OnlineCatalogRepository.getAllKnownPodcastsMerged(this)
            val preset = knownPods.firstOrNull { p ->
                normalizePl(p.name).contains(normTarget) || p.keywords.any { normTarget.contains(it) }
            } ?: OnlineCatalogRepository.searchItunesPodcastsOnline(decision.target.ifBlank { query }, limit = 3).firstOrNull()
                ?: OnlineCatalogRepository.buildDynamicPodcastPreset(decision.target.ifBlank { "Astrofaza" }, "Podcast", "")
            val eps = RadioCommander.fetchPodcastEpisodesList(preset)
            if (eps.isNotEmpty()) {
                return RadioCommander.preparePodcastStateForAuto(preset, eps.first())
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
            return RadioCommander.prepareOnlineRadioStateForAuto(best.name, best.subtitle, best.streamUrl, best.artworkUrl) to 0L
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
