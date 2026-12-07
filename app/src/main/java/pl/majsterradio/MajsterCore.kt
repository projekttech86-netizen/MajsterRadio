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
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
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
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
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

object Catalog {
    val radios = listOf(
        RadioPreset(
            "Radio Eska", "eska", "ESKA", "#FF5E00", "#FFFFFF",
            "HITY NA CZASIE", "#FF8A00", "Radio Eska Warszawa",
            listOf(
                "https://ic1.smcdn.pl/2380-1.mp3",
                "https://ic2.smcdn.pl/2380-1.mp3",
                "https://radio.stream.smcdn.pl/icradio-p/2380-1.aac/playlist.m3u8"
            ),
            listOf("eska", "eske", "eski", "radio eska")
        ),
        RadioPreset(
            "Radio ZET", "ZET", "ZET", "#E30613", "#FFFFFF",
            "SIŁA MUZYKI", "#FF5252", "Radio ZET",
            listOf(
                "https://zt.cdn.eurozet.pl/zet-net.mp3",
                "https://n-15-12.dcs.redcdn.pl/sc/o2/Eurozet/live/audio.livx",
                "https://zet-net-01.cdn.eurozet.pl/zet-net.mp3"
            ),
            listOf("zet", "zetka", "zetke", "radio zet")
        ),
        RadioPreset(
            "VOX FM", "VOX", "VOX", "#FF9800", "#FFFFFF",
            "W RYTMIE HITÓW", "#00DCEB", "VOX FM",
            listOf(
                "https://ic1.smcdn.pl/3990-1.mp3",
                "https://ic2.smcdn.pl/3990-1.mp3",
                "https://radio.stream.smcdn.pl/icradio-p/3990-1.aac/playlist.m3u8"
            ),
            listOf("vox", "woks", "voks", "vox fm")
        ),
        RadioPreset(
            "Meloradio", "melo", "MELO", "#9C27B0", "#FFD54F",
            "ŁAGODNE PRZEBOJE", "#AEEA00", "Meloradio",
            listOf(
                "https://ml.cdn.eurozet.pl/mel-net.mp3",
                "https://n-4-2.dcs.redcdn.pl/sc/o2/Eurozet/live/meloradio.livx"
            ),
            listOf("melo", "meloradio", "melo radio")
        ),
        RadioPreset(
            "Złote Przeboje", "ZŁOTE", "ZLOTE", "#FFB300", "#1A1200",
            "NAJWIĘKSZE KLASYKI", "#FFD54F", "Złote Przeboje",
            listOf(
                "https://radiostream.pl/tuba9-1.mp3",
                "https://radiostream.pl/tuba8920-1.mp3",
                "https://fm.tuba.pl/play/9/2/radio-zlote-przeboje"
            ),
            listOf("zlote", "zlote przeboje", "klasyki")
        ),
        RadioPreset(
            "Radio 357", "357", "BOX", "#1D130B", "#FF8A00",
            "TERMINAL WALLACE • AUTORSKIE", "#FF8A00", "Radio 357",
            listOf(
                "https://stream.rcs.revma.com/ye5kghkgcm0uv",
                "https://n17a-eu.rcs.revma.com/ye5kghkgcm0uv"
            ),
            listOf("357", "trzysta piecdziesiat", "radio 357")
        ),
        RadioPreset(
            "Radio Nowy Świat", "RNŚ", "BOX", "#0B1D26", "#00DCEB",
            "TERMINAL WALLACE • LIVE", "#00DCEB", "Radio Nowy Świat",
            listOf(
                "https://stream.rcs.revma.com/ypqt40u0x1zuv",
                "https://n07a-eu.rcs.revma.com/ypqt40u0x1zuv"
            ),
            listOf("nowy swiat", "rns", "radio nowy swiat")
        ),
        RadioPreset(
            "TOK FM", "TOK", "BOX", "#0D3746", "#40C4FF",
            "PIERWSZE RADIO INFORMACYJNE", "#00DCEB", "TOK FM",
            listOf(
                "https://radiostream.pl/tuba10-1.mp3",
                "https://fm.tuba.pl/play/10/2/radio-tok-fm"
            ),
            listOf("tok", "tok fm", "radio tok")
        ),
        RadioPreset(
            "Plus Warszawa", "Plus+", "PLUS", "#FFD600", "#0B1B3D",
            "PRZEBOJE ZAWSZE MŁODE", "#FFD740", "Radio Plus Warszawa",
            listOf(
                "https://ic1.smcdn.pl/4000-1.mp3",
                "https://ic2.smcdn.pl/4000-1.mp3",
                "https://pl02.cdn.eurozet.pl/plu-waw.mp3"
            ),
            listOf("plus", "plus warszawa", "radio plus")
        ),
        RadioPreset(
            "Radio Kolor", "103", "KOLOR", "#00ACC1", "#FFFFFF",
            "BARWNE BRZMIENIE 103 FM", "#00E5FF", "Radio Kolor 103",
            listOf(
                "https://stream.radiokolor.pl:8000/kolor128.mp3",
                "http://stream.radiokolor.pl:8000/kolor128.mp3"
            ),
            listOf("kolor", "radio kolor", "sto trzy")
        ),
        RadioPreset(
            "Radio FaMa", "FaMa", "FAMA", "#1E88E5", "#FFEB3B",
            "MUZYCZNA ENERGIA", "#40C4FF", "Radio FaMa",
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
            "TERMINAL WALLACE • KOSMOS",
            listOf("https://anchor.fm/s/4b58f7dc/podcast/rss"),
            "Astrofaza",
            listOf("astrofaza", "astro faza", "kosmos")
        ),
        PodcastPreset(
            "Radio Naukowe", "NAUKA", "2049", "#2C1029", "#130712", "#FF4081",
            "TERMINAL WALLACE • NAUKA",
            listOf("https://radionaukowe.pl/feed/podcast/"),
            "Radio Naukowe Karolina Głowacka",
            listOf("radio naukowe", "naukowe", "glowacka")
        ),
        PodcastPreset(
            "Dział Zagraniczny", "DZ", "REPORT", "#331A08", "#140903", "#FF9100",
            "TERMINAL WALLACE • ŚWIAT",
            listOf("https://anchor.fm/s/127b1050/podcast/rss"),
            "Dział Zagraniczny",
            listOf("dzial zagraniczny", "zagraniczny", "okraszewski")
        ),
        PodcastPreset(
            "Przemek Górczyk", "PRZEMEK", "GÓRCZYK", "#2E1509", "#120804", "#FFAB40",
            "TERMINAL WALLACE • ROZMOWY",
            listOf("https://anchor.fm/s/12627b3c/podcast/rss"),
            "Przemek Górczyk Podcast",
            listOf("przemek", "gorczyk", "przemek gorczyk")
        ),
        PodcastPreset(
            "Nauka. To Lubię", "NAUKA", "TO LUBIĘ", "#0A223D", "#050F1C", "#40C4FF",
            "TERMINAL WALLACE • ROŻEK",
            listOf(),
            "Nauka To Lubię Tomasz Rożek",
            listOf("nauka to lubie", "rozek", "tomasz rozek")
        ),
        PodcastPreset(
            "Szewko • Na Wschód", "NA", "WSCHÓD", "#331018", "#140609", "#FF5252",
            "TERMINAL WALLACE • GEOPOLITYKA",
            listOf(),
            "Wojciech Szewko Na Wschód od Bliskiego Wschodu",
            listOf("szewko", "na wschod", "wojciech szewko", "bliskiego wschodu")
        ),
        PodcastPreset(
            "Wojciech Cejrowski", "WC", "STUDIO", "#2B2208", "#141003", "#FFD740",
            "TERMINAL WALLACE • DZIKI ZACHÓD",
            listOf(),
            "Wojciech Cejrowski Radiowy Przegląd Prasy",
            listOf("cejrowski", "wojciech cejrowski", "dziki zachod")
        ),
        PodcastPreset(
            "SCE TV • Woźniak", "SCE", "TV", "#122B1D", "#07140D", "#69F0AE",
            "TERMINAL WALLACE • ENERGIA",
            listOf(),
            "Piotr Woźniak geopolityka energia",
            listOf("sce", "sce tv", "piotr wozniak", "wozniak")
        ),
        PodcastPreset(
            "Cyprian Majcher", "CYPRIAN", "MAJCHER", "#261433", "#100817", "#EA80FC",
            "TERMINAL WALLACE • WYWIADY",
            listOf(),
            "Cyprian Majcher Podcast",
            listOf("cyprian", "majcher", "cyprian majcher")
        )
    )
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

// Generator grafik Blade Runner K-2049 dla Android Auto (lekka kompresja WebP chroniaca limit 1 MB Bindera)
object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    fun getPngBytes(key: String, top: String, bot: String, bg1Hex: String, bg2Hex: String, accentHex: String): ByteArray {
        cache.get(key)?.let { return it }
        val size = 384
        val fSize = size.toFloat()
        val s = fSize / 480f
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val accentColor = runCatching { Color.parseColor(accentHex) }.getOrDefault(Color.parseColor("#FF8A00"))
        val bgTopColor = runCatching { Color.parseColor(bg1Hex) }.getOrDefault(Color.parseColor("#18100A"))

        p.shader = LinearGradient(
            0f, 0f, 0f, fSize,
            intArrayOf(
                Color.parseColor("#1D1108"),
                Color.parseColor("#080B10"),
                Color.parseColor("#072D36")
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRoundRect(RectF(0f, 0f, fSize, fSize), 52f * s, 52f * s, p)
        p.shader = null

        p.shader = RadialGradient(
            fSize * 0.5f, fSize * 0.45f, fSize * 0.52f,
            Color.argb(85, Color.red(bgTopColor), Color.green(bgTopColor), Color.blue(bgTopColor)),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, fSize, fSize, p)
        p.shader = null

        val rnd = Random(key.hashCode().toLong())
        p.style = Paint.Style.FILL
        for (i in 0 until 14) {
            val bx = rnd.nextFloat() * fSize
            val by = rnd.nextFloat() * fSize
            val br = (8f + rnd.nextFloat() * 22f) * s
            val isAmber = i % 2 == 0
            p.color = if (isAmber) Color.argb(36, 255, 138, 0) else Color.argb(34, 0, 220, 235)
            c.drawCircle(bx, by, br, p)
        }

        p.style = Paint.Style.STROKE
        for (i in 0 until 38) {
            val rx = rnd.nextFloat() * (fSize + 80f * s) - 40f * s
            val ry = rnd.nextFloat() * fSize
            val len = (34f + rnd.nextFloat() * 68f) * s
            p.strokeWidth = (if (i % 4 == 0) 2.6f else 1.6f) * s
            p.color = if (i % 5 == 0) Color.argb(85, 255, 145, 0) else Color.argb(95, 0, 220, 235)
            c.drawLine(rx, ry, rx - len * 0.23f, ry + len, p)
        }

        val cardMargin = 34f * s
        val cardRect = RectF(cardMargin, cardMargin, fSize - cardMargin, fSize - cardMargin)
        p.style = Paint.Style.FILL
        p.color = Color.argb(155, 10, 14, 20)
        c.drawRoundRect(cardRect, 40f * s, 40f * s, p)

        p.style = Paint.Style.STROKE
        p.strokeWidth = 4.5f * s
        p.color = Color.argb(190, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        c.drawRoundRect(cardRect, 40f * s, 40f * s, p)

        p.strokeWidth = 6f * s
        p.color = Color.parseColor("#FF8A00")
        val cl = 32f * s
        val m = 20f * s
        c.drawLine(m, m, m + cl, m, p)
        c.drawLine(m, m, m, m + cl, p)
        c.drawLine(fSize - m - cl, m, fSize - m, m, p)
        c.drawLine(fSize - m, m, fSize - m, m + cl, p)
        c.drawLine(m, fSize - m, m + cl, fSize - m, p)
        c.drawLine(m, fSize - m - cl, m, fSize - m, p)
        c.drawLine(fSize - m - cl, fSize - m, fSize - m, fSize - m, p)
        c.drawLine(fSize - m, fSize - m - cl, fSize - m, fSize - m, p)

        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        p.color = Color.parseColor("#00DCEB")
        p.textSize = 22f * s
        c.drawText("K-2049 // SPINNER", fSize / 2f, 92f * s, p)

        p.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        p.color = Color.WHITE
        if (bot.isBlank() || bot == "FM") {
            p.textSize = (when {
                top.length <= 3 -> 136f
                top.length <= 5 -> 98f
                else -> 72f
            }) * s
            c.drawText(top.take(8), fSize / 2f, fSize * 0.56f, p)
            p.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            p.color = accentColor
            p.textSize = 32f * s
            c.drawText("OFF-WORLD • LIVE", fSize / 2f, fSize * 0.78f, p)
        } else {
            p.textSize = (if (top.length <= 5) 82f else 62f) * s
            c.drawText(top.take(9), fSize / 2f, fSize * 0.48f, p)
            p.color = accentColor
            p.textSize = 58f * s
            c.drawText(bot.take(9), fSize / 2f, fSize * 0.67f, p)
            p.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            p.color = Color.parseColor("#94A3B8")
            p.textSize = 24f * s
            c.drawText("TERMINAL WALLACE", fSize / 2f, fSize * 0.82f, p)
        }

        p.style = Paint.Style.FILL
        var sy = 0f
        val step = 6f * s
        while (sy < fSize) {
            p.color = Color.argb(82, 0, 0, 0)
            c.drawRect(0f, sy, fSize, sy + 2.2f * s, p)
            p.color = Color.argb(14, 0, 220, 235)
            c.drawRect(0f, sy + 2.2f * s, fSize, sy + 3.2f * s, p)
            sy += step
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

    // Stan automatycznego powrotu dzwieku na sluchawki Bluetooth A2DP po komendzie glosowej Joi
    @Volatile private var btVoiceSessionInProgress: Boolean = false
    @Volatile private var resumePlaybackAfterBtVoice: Boolean = false
    @Volatile private var explicitPauseDuringBtVoice: Boolean = false
    private var btRestoreJob: Job? = null
    private var audioDeviceCallbackRegistered: Boolean = false

    // Stan automatycznego wznawiania po powrocie zasiegu w lesie
    @Volatile private var waitingForNetworkRecovery: Boolean = false
    @Volatile private var lastActiveRadioPreset: RadioPreset? = null
    @Volatile private var lastCustomRadioQuery: String? = null
    private var networkCallbackRegistered: Boolean = false

    private val episodesMemoryCache = ConcurrentHashMap<String, List<EpisodeItem>>()

    var onStateChanged: (() -> Unit)? = null
    var onProgressTick: ((Long, Long) -> Unit)? = null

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

    // Zwraca aktywne wyjscie sluchawek Bluetooth stereo (A2DP / BLE), jesli sa podlaczone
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

    // Wywolywane przed otwarciem mikrofonu sluchawek Bluetooth (SCO), aby ExoPlayer
    // nie utrwalil sciezki glosnika telefonu w trakcie zawieszenia profilu A2DP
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

    // Automatyczny cykl przywracania strumienia na sluchawki Bluetooth A2DP (odpowiednik recznej Pauzy i Startu)
    @OptIn(UnstableApi::class)
    private fun scheduleBluetoothA2dpRestoreIfNeeded() {
        if (!btVoiceSessionInProgress) return
        val ctx = appContext ?: return
        btRestoreJob?.cancel()
        btRestoreJob = scope.launch {
            // Czekamy chwile, aby blok finally w JoiAssistant zdazyl zamknac gniazdo SCO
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

            // Dodatkowy czas na pelne zestawienie kodeka A2DP w sluchawkach Samsung Galaxy Buds+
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

        // Powiekszony bufor RAM (do 3 minut) chroniacy podcasty i radio podczas przejazdu przez las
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
            // Jesli trwa jeszcze sesja SCO sluchawek, zapamietujemy start i puszczamy dopiero po powrocie na A2DP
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
        statusDetail = "${preset.subtitle} • ANDROID AUTO LIVE"
        currentStreamQueue = preset.directUrls
        currentStreamIndex = 0

        scope.launch(Dispatchers.IO) {
            val dynamic = fetchRadioBrowserUrls(preset.searchQuery)
            if (dynamic.isNotEmpty()) {
                val merged = (preset.directUrls + dynamic).distinct()
                withContext(Dispatchers.Main) {
                    if (activeId == "R:${preset.name}") currentStreamQueue = merged
                }
            }
        }

        val art = CarArtGenerator.getPngBytes(
            "R_${preset.name}", preset.code, "FM", preset.badgeBgHex, "#10141D", preset.subtitleHex
        )
        currentArtBytes = art
        notifyUiState()
        return buildPlayableMediaItem(
            mediaId = "radio:${preset.name}",
            streamUrl = preset.directUrls.first(),
            title = preset.name,
            subtitle = "${preset.subtitle} • K-2049",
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

        val art = CarArtGenerator.getPngBytes(
            "P_${preset.name}", preset.topLine, preset.botLine, preset.badgeBgStart, preset.badgeBgEnd, preset.accentHex
        )
        currentArtBytes = art
        notifyUiState()
        val item = buildPlayableMediaItem(
            mediaId = "pod_url:${ep.audioUrl}",
            streamUrl = ep.audioUrl,
            title = ep.title,
            subtitle = "${preset.name} • K-2049",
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

        val art = CarArtGenerator.getPngBytes(
            "R_${preset.name}", preset.code, "FM", preset.badgeBgHex, "#10141D", preset.subtitleHex
        )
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
        updateStatus(query.uppercase(Locale("pl", "PL")), "Wyszukiwanie stacji $query...")

        val art = CarArtGenerator.getPngBytes(
            "SCAN_$query", query.take(5).uppercase(Locale.ROOT), "FM", "#1A222D", "#0B0E14", "#00DCEB"
        )
        currentArtBytes = art

        scope.launch {
            val urls = withContext(Dispatchers.IO) { fetchRadioBrowserUrls(query) }
            if (urls.isNotEmpty()) {
                currentStreamQueue = urls
                currentStreamIndex = 0
                statusDetail = "STACJA ONLINE • NA ŻYWO"
                notifyUiState()
                playUrlInternal(urls.first(), query.uppercase(Locale("pl", "PL")), "Polskie Radio Online", art, 0L)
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

        val art = CarArtGenerator.getPngBytes(
            "P_${preset.name}", preset.topLine, preset.botLine, preset.badgeBgStart, preset.badgeBgEnd, preset.accentHex
        )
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

    fun fetchRadioBrowserUrls(query: String): List<String> {
        val mirrors = listOf("de1.api.radio-browser.info", "fi1.api.radio-browser.info", "at1.api.radio-browser.info")
        val enc = URLEncoder.encode(query, "UTF-8")
        val found = mutableListOf<String>()
        for (host in mirrors) {
            try {
                val url = "https://$host/json/stations/search?name=$enc&countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=5"
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.5").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(resp.body?.string().orEmpty())
                        for (i in 0 until arr.length()) {
                            val u = arr.getJSONObject(i).optString("url_resolved").trim()
                            if (u.startsWith("http")) found.add(u)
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

    companion object {
        private const val ROOT_ID = "root_k2049"
        private const val TAB_RADIOS = "tab_radios"
        private const val TAB_PODCASTS = "tab_podcasts"
        private const val TAB_HISTORY = "tab_history"

        private const val EXTRA_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val EXTRA_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val EXTRA_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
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

        val callback = object : MediaLibraryService.MediaLibrarySession.Callback {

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
                    putBoolean(EXTRA_STYLE_SUPPORTED, true)
                    putInt(EXTRA_BROWSABLE_HINT, STYLE_GRID)
                    putInt(EXTRA_PLAYABLE_HINT, STYLE_GRID)
                }
                val rootItem = MediaItem.Builder()
                    .setMediaId(ROOT_ID)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle("K-2049 // Audio Spinner")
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
                if (parentId.startsWith("pod_chan:")) {
                    val podName = parentId.removePrefix("pod_chan:")
                    val preset = Catalog.podcasts.firstOrNull { it.name == podName } ?: Catalog.podcasts.first()
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                        val art = CarArtGenerator.getPngBytes(
                            "P_${preset.name}", preset.topLine, preset.botLine, preset.badgeBgStart, preset.badgeBgEnd, preset.accentHex
                        )
                        val out = mutableListOf<MediaItem>()
                        out.add(
                            MediaItem.Builder()
                                .setMediaId("pod_latest:${preset.name}")
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle("▶ ODTWÓRZ NAJNOWSZY • ${preset.name}")
                                        .setSubtitle(preset.subtitle)
                                        .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                        .setIsBrowsable(false)
                                        .setIsPlayable(true)
                                        .build()
                                )
                                .build()
                        )
                        eps.take(18).forEachIndexed { idx, ep ->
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
                    ROOT_ID -> {
                        val fmArt = CarArtGenerator.getPngBytes("TAB_FM", "FM", "2049", "#241408", "#081820", "#FF8A00")
                        val podArt = CarArtGenerator.getPngBytes("TAB_POD", "RSS", "WALLACE", "#0A2230", "#061018", "#00DCEB")
                        val histArt = CarArtGenerator.getPngBytes("TAB_HIST", "WZNÓW", "AUDIO", "#1F152E", "#090814", "#B388FF")

                        items.add(browsableFolder(TAB_RADIOS, "Stacje FM", "Spinner K-2049 Live", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS, STYLE_GRID, fmArt))
                        items.add(browsableFolder(TAB_PODCASTS, "Podcasty", "Archiwum Wallace RSS", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_GRID, podArt))
                        items.add(browsableFolder(TAB_HISTORY, "Wznów", "Ostatnio słuchane odcinki", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, STYLE_LIST, histArt))
                    }
                    TAB_RADIOS -> {
                        Catalog.radios.forEach { r ->
                            val botLbl = when (r.code) {
                                "357" -> "357"
                                "RNŚ" -> "LIVE"
                                else -> "FM"
                            }
                            val topLbl = if (r.code == "357") "RADIO" else r.code
                            val art = CarArtGenerator.getPngBytes("R_${r.name}", topLbl, botLbl, r.badgeBgHex, "#10141D", r.subtitleHex)
                            items.add(
                                MediaItem.Builder()
                                    .setMediaId("radio:${r.name}")
                                    .setMediaMetadata(
                                        MediaMetadata.Builder()
                                            .setTitle(r.name)
                                            .setSubtitle(r.subtitle)
                                            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                            .setIsBrowsable(false)
                                            .setIsPlayable(true)
                                            .build()
                                    )
                                    .build()
                            )
                        }
                    }
                    TAB_PODCASTS -> {
                        Catalog.podcasts.forEach { p ->
                            val art = CarArtGenerator.getPngBytes("P_${p.name}", p.topLine, p.botLine, p.badgeBgStart, p.badgeBgEnd, p.accentHex)
                            val chExtras = Bundle().apply { putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST) }
                            items.add(
                                MediaItem.Builder()
                                    .setMediaId("pod_chan:${p.name}")
                                    .setMediaMetadata(
                                        MediaMetadata.Builder()
                                            .setTitle(p.name)
                                            .setSubtitle(p.subtitle)
                                            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                            .setIsBrowsable(true)
                                            .setIsPlayable(false)
                                            .setExtras(chExtras)
                                            .build()
                                    )
                                    .build()
                            )
                        }
                    }
                    TAB_HISTORY -> {
                        PodcastHistoryStore.getAll(this@PlaybackService).take(15).forEachIndexed { idx, s ->
                            val min = (s.positionMs / 60000L).coerceAtLeast(1L)
                            val art = CarArtGenerator.getPngBytes(
                                "HIST_${s.podcastName}", s.podcastName.take(6).uppercase(Locale.ROOT), "WZNÓW", "#1F140A", "#091820", s.accentHex
                            )
                            items.add(
                                MediaItem.Builder()
                                    .setMediaId("saved:$idx")
                                    .setMediaMetadata(
                                        MediaMetadata.Builder()
                                            .setTitle(s.episodeTitle)
                                            .setSubtitle("${s.podcastName} • od ${min} min")
                                            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                            .setIsBrowsable(false)
                                            .setIsPlayable(true)
                                            .build()
                                    )
                                    .build()
                            )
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
                    future.set(mutableListOf(resolvedPair.first))
                }
                return future
            }

            override fun onSearch(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                mainHandler.post {
                    JoiAssistant.handleTypedCommand(this@PlaybackService, query, allowVoiceReply = false)
                }
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }
        }

        mediaLibrarySession = MediaLibraryService.MediaLibrarySession.Builder(this, forwardingPlayer, callback)
            .setSessionActivity(openAppIntent)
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

        val dynamicUrls = RadioCommander.fetchRadioBrowserUrls(decision.target.ifBlank { query })
        if (dynamicUrls.isNotEmpty()) {
            val title = decision.target.ifBlank { query }.uppercase(Locale("pl", "PL"))
            val art = CarArtGenerator.getPngBytes("AUTO_$title", title.take(5), "FM", "#1F140A", "#07222B", "#00DCEB")
            return withContext(Dispatchers.Main) {
                RadioCommander.updateStatus(title, "ANDROID AUTO • LIVE")
                RadioCommander.buildPlayableMediaItem("auto:$title", dynamicUrls.first(), title, "K-2049 • LIVE", art) to 0L
            }
        }

        return withContext(Dispatchers.Main) {
            RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L
        }
    }

    private fun browsableFolder(id: String, title: String, sub: String, mediaType: Int, childPlayableStyle: Int, artBytes: ByteArray): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_BROWSABLE_HINT, childPlayableStyle)
            putInt(EXTRA_PLAYABLE_HINT, childPlayableStyle)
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

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaLibrarySession

    override fun onDestroy() {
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

                // KLUCZOWA POPRAWKA: Gdy podlaczone sa sluchawki (np. Galaxy Buds+ A2DP),
                // NIE uzywamy VOICE_COMMUNICATION ani AcousticEchoCanceler, bo system Android
                // traktowal to jako polaczenie glosnomowiace i przelaczal dzwiek ze sluchawek na telefon!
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

private fun String.normalizePl(): String = normalizePl(input = this)
