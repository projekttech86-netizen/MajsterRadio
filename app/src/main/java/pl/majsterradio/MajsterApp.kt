package pl.majsterradio

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.SearchManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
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
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.TextUtils
import android.util.TypedValue
import android.util.Xml
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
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
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt
import kotlin.math.sin

// ==================== MODELS & CATALOG ====================

data class RadioPreset(
    val name: String,
    val code: String,
    val subtitle: String,
    val subtitleHex: String,
    val badgeStyle: String,
    val badgeBgHex: String,
    val badgeFgHex: String,
    val searchQuery: String,
    val keywords: List<String>,
    val fallbackUrls: List<String>
)

data class PodcastPreset(
    val name: String,
    val topLine: String,
    val botLine: String,
    val subtitle: String,
    val accentHex: String,
    val badgeBgStart: String,
    val badgeBgEnd: String,
    val searchQuery: String,
    val keywords: List<String>,
    val appleId: String? = null
)

data class EpisodeItem(
    val title: String,
    val audioUrl: String,
    val pubDate: String,
    val durationLabel: String
)

data class SavedProgress(
    val podcastName: String,
    val episodeTitle: String,
    val audioUrl: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val accentHex: String
)

object Catalog {
    val radios = listOf(
        RadioPreset(
            "Radio Eska", "ESKA", "OBŁE KAPSUŁY • HITY", "#FF8A00",
            "ESKA", "#F4F6F9", "#0066CC",
            "Eska Warszawa", listOf("eska", "eske", "eski"),
            listOf("https://ic1.smcdn.pl/2380-1.mp3")
        ),
        RadioPreset(
            "Radio ZET", "ZET", "OSTRE CIĘCIA • POP", "#FF3D3D",
            "ZET", "#E30613", "#FFFFFF",
            "Radio ZET", listOf("radio zet", "zetka", "zetke"),
            listOf("https://zt01.cdn.eurozet.pl/zet-net.mp3")
        ),
        RadioPreset(
            "VOX FM", "VOX", "ASYMETRYCZNY DANCE", "#00E5FF",
            "VOX", "#0055FF", "#FFFFFF",
            "VOX FM", listOf("vox", "woks", "dance"),
            listOf("https://ic1.smcdn.pl/3990-1.mp3")
        ),
        RadioPreset(
            "Meloradio", "melo", "ORGANICZNY FLOW", "#B2FF00",
            "MELO", "#C6FF00", "#1A1C20",
            "Meloradio", listOf("meloradio", "melo"),
            listOf("https://ml01.cdn.eurozet.pl/mel-net.mp3")
        ),
        RadioPreset(
            "Plus Warszawa", "PLUS", "KLASYKA • WARSZAWA", "#FFB300",
            "BOX", "#0D3B66", "#FFD166",
            "Radio Plus Warszawa", listOf("plus warszawa", "radio plus", "plusa"),
            listOf("https://pl02.cdn.eurozet.pl/plu-waw.mp3")
        ),
        RadioPreset(
            "Złote Przeboje", "ZŁOTE", "RETRO PASMO • 80/90", "#FF9E00",
            "BOX", "#2B1908", "#FFB703",
            "Zlote Przeboje", listOf("zlote przeboje", "zlotych przebojow", "zlote"),
            emptyList()
        ),
        RadioPreset(
            "Radio Kolor", "KOLOR", "BARWY MIASTA 103 FM", "#00F5D4",
            "BOX", "#12262E", "#00F5D4",
            "Radio Kolor", listOf("kolor"),
            listOf(
                "https://stream.rcs.revma.com/nrfscb49xd3vv",
                "https://stream.rcs.revma.com/zbq79057xd3vv"
            )
        ),
        RadioPreset(
            "Radio FaMa", "FAMA", "LOKALNY PRZEKAŹNIK", "#FF4D8D",
            "BOX", "#2B1022", "#FF4D8D",
            "Radio Fama", listOf("fama", "fame"),
            listOf("http://stream2.nadaje.com:8076/;")
        )
    )

    val podcasts = listOf(
        PodcastPreset(
            "Astrofaza", "ASTRO", "FAZA", "TERMINAL WALLACE • KOSMOS",
            "#00D4FF", "#0A3A5E", "#061A2E",
            "Astrofaza", listOf("astrofaza", "astro", "kosmos")
        ),
        PodcastPreset(
            "Radio Naukowe", "NAUKA", "2049", "TERMINAL WALLACE • NAUKA",
            "#FF2A85", "#561243", "#240920",
            "Radio Naukowe", listOf("radio naukowe", "naukowe")
        ),
        PodcastPreset(
            "Dział Zagraniczny", "DZ", "REPORT", "TERMINAL WALLACE • ŚWIAT",
            "#FF8A00", "#3B1F0B", "#1A0E06",
            "Dział Zagraniczny", listOf("dzial zagraniczny", "zagraniczny")
        ),
        PodcastPreset(
            "Przemek Górczyk", "PG", "TALK", "DŁUGIE ROZMOWY • ROZWÓJ",
            "#FFB703", "#38260A", "#171005",
            "Przemek Górczyk Podcast", listOf("gorczyk", "przemek")
        ),
        PodcastPreset(
            "Nauka. To Lubię", "NTL", "LAB", "TOMASZ ROŻEK • ODKRYCIA",
            "#00E5FF", "#0A2E3D", "#06151E",
            "Nauka. To Lubię", listOf("nauka to lubie", "rozek")
        ),
        PodcastPreset(
            "Szewko • Na Wschód", "WSZ", "GEO", "GEOPOLITYKA • BLISKI WSCHÓD",
            "#FF6D00", "#381908", "#180B04",
            "Na Wschód od Bliskiego Wschodu", listOf("szewko", "na wschod", "bliskiego wschodu")
        ),
        PodcastPreset(
            "Wojciech Cejrowski", "WC", "DZIKI", "STUDIO DZIKI ZACHÓD",
            "#FFA000", "#332208", "#160F04",
            "Wojciech Cejrowski", listOf("cejrowski", "dziki zachod")
        ),
        PodcastPreset(
            "SCE TV • Woźniak", "SCE", "BIO", "OSZUKAJ CZAS • LONGEVITY",
            "#00F5D4", "#09302B", "#051715",
            "Tomasz Woźniak longevity", listOf("sce", "wozniak", "oszukaj czas")
        ),
        PodcastPreset(
            "Cyprian Majcher", "CM", "TECH", "BIZNES • TECHNOLOGIA",
            "#E040FB", "#36124A", "#170822",
            "Cyprian Majcher", listOf("cyprian", "majcher"), appleId = "1347731235"
        )
    )
}

// ==================== PERSISTENT PODCAST RESUME STORE ====================

object PodcastHistoryStore {
    private const val PREF_NAME = "k2049_podcast_history"
    private const val KEY_ITEMS = "saved_episodes_json"

    fun saveProgress(ctx: Context, item: SavedProgress) {
        if (item.audioUrl.isBlank() || item.positionMs < 3000L) return
        val current = getAll(ctx).toMutableList()
        current.removeAll { it.audioUrl == item.audioUrl }
        // If user reached >= 97% of episode, mark nearly finished or keep updated
        current.add(0, item)
        val trimmed = current.take(25)
        val arr = JSONArray()
        for (s in trimmed) {
            arr.put(JSONObject().apply {
                put("podcastName", s.podcastName)
                put("episodeTitle", s.episodeTitle)
                put("audioUrl", s.audioUrl)
                put("positionMs", s.positionMs)
                put("durationMs", s.durationMs)
                put("updatedAt", s.updatedAt)
                put("accentHex", s.accentHex)
            })
        }
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, arr.toString())
            .apply()
    }

    fun getAll(ctx: Context): List<SavedProgress> {
        val raw = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, null) ?: return emptyList()
        val list = mutableListOf<SavedProgress>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    SavedProgress(
                        podcastName = o.optString("podcastName"),
                        episodeTitle = o.optString("episodeTitle"),
                        audioUrl = o.optString("audioUrl"),
                        positionMs = o.optLong("positionMs", 0L),
                        durationMs = o.optLong("durationMs", 0L),
                        updatedAt = o.optLong("updatedAt", 0L),
                        accentHex = o.optString("accentHex", "#FF8A00")
                    )
                )
            }
        } catch (_: Exception) {}
        return list.sortedByDescending { it.updatedAt }
    }

    fun getForUrl(ctx: Context, audioUrl: String): SavedProgress? =
        getAll(ctx).firstOrNull { it.audioUrl == audioUrl }
}

// ==================== ANDROID AUTO ARTWORK GENERATOR ====================

object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    fun getCoverBytes(key: String, topText: String, subText: String, accentHex: String): ByteArray {
        cache[key]?.let { return it }
        val size = 320
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val accent = Color.parseColor(accentHex)

        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                intArrayOf(Color.parseColor("#0D1017"), Color.parseColor("#18131A"), Color.parseColor("#07090E")),
                null, Shader.TileMode.CLAMP
            )
        }
        c.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 42f, 42f, bg)

        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                size * 0.5f, size * 0.5f, size * 0.52f,
                intArrayOf(Color.argb(95, Color.red(accent), Color.green(accent), Color.blue(accent)), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
        }
        c.drawCircle(size * 0.5f, size * 0.5f, size * 0.5f, glow)

        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = accent
        }
        c.drawRoundRect(RectF(18f, 18f, size - 18f, size - 18f), 36f, 36f, border)

        val pTop = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = if (topText.length > 4) 50f else 66f
        }
        c.drawText(topText, size * 0.5f, 170f, pTop)

        val pSub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            textAlign = Paint.Align.CENTER
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
            textSize = 26f
            letterSpacing = 0.16f
        }
        c.drawText(subText, size * 0.5f, 232f, pSub)

        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
        bmp.recycle()
        val bytes = out.toByteArray()
        cache[key] = bytes
        return bytes
    }

    fun buildRadioBrowseItem(index: Int, preset: RadioPreset): MediaItem {
        val art = getCoverBytes("R_$index", preset.code, "FM LIVE", preset.subtitleHex)
        val meta = MediaMetadata.Builder()
            .setTitle(preset.name)
            .setSubtitle(preset.subtitle)
            .setArtist("K-2049 • Pasmo FM")
            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .build()
        return MediaItem.Builder().setMediaId("AutoR:$index").setMediaMetadata(meta).build()
    }

    fun buildPodcastBrowseItem(index: Int, preset: PodcastPreset): MediaItem {
        val art = getCoverBytes("P_$index", preset.topLine, preset.botLine, preset.accentHex)
        val meta = MediaMetadata.Builder()
            .setTitle(preset.name)
            .setSubtitle("Najnowszy odcinek RSS")
            .setArtist(preset.subtitle)
            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .build()
        return MediaItem.Builder().setMediaId("AutoP:$index").setMediaMetadata(meta).build()
    }
}

// ==================== CORE AUDIO & RSS COMMANDER ====================

object RadioCommander : TextToSpeech.OnInitListener {
    private var appCtx: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val backupStreams = mutableListOf<Triple<String, String, ByteArray?>>()
    private var pendingCommand: String? = null
    private val episodeCache = ConcurrentHashMap<String, List<EpisodeItem>>()

    var activeId: String = ""
    var channelTitle: String = "Terminal K-2049 gotowy."
    var statusDetail: String = "Wydaj polecenie głosowe np. „Włącz Radio Eska” lub kliknij kanał."
    var frequencyTag: String = "98.4 MHZ"
    var isPlaying: Boolean = false
    var ttsMuted: Boolean = false
    var userGain: Float = 0.78f
    var guardEnabled: Boolean = false
    var guardStatusText: String = "WYŁ. • NASŁUCH TŁA"

    // Current podcast tracking for resume progress
    private var currentPodcastName: String? = null
    private var currentEpisodeTitle: String? = null
    private var currentEpisodeUrl: String? = null
    private var currentPodcastAccent: String = "#FF8A00"

    var onStateChanged: (() -> Unit)? = null
    var onProgressTick: ((Long, Long) -> Unit)? = null

    private val progressTicker = object : Runnable {
        override fun run() {
            val c = controller
            val ctx = appCtx
            if (c != null && ctx != null) {
                val pos = c.currentPosition.coerceAtLeast(0L)
                val dur = c.duration.let { if (it == C.TIME_UNSET || it < 0L) 0L else it }
                onProgressTick?.invoke(pos, dur)
                val pName = currentPodcastName
                val eTitle = currentEpisodeTitle
                val eUrl = currentEpisodeUrl
                if (c.isPlaying && pName != null && eTitle != null && eUrl != null && pos > 4000L) {
                    PodcastHistoryStore.saveProgress(
                        ctx,
                        SavedProgress(
                            podcastName = pName,
                            episodeTitle = eTitle,
                            audioUrl = eUrl,
                            positionMs = pos,
                            durationMs = dur,
                            updatedAt = System.currentTimeMillis(),
                            accentHex = currentPodcastAccent
                        )
                    )
                }
            }
            mainHandler.postDelayed(this, 2500L)
        }
    }

    fun init(context: Context) {
        if (appCtx != null) return
        val ctx = context.applicationContext
        appCtx = ctx
        tts = TextToSpeech(ctx, this)

        val token = SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))
        val future = MediaController.Builder(ctx, token).buildAsync()
        controllerFuture = future
        future.addListener({
            controller = future.get()
            controller?.volume = userGain
            controller?.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                    notifyUi()
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (backupStreams.isNotEmpty()) {
                        val next = backupStreams.removeAt(0)
                        statusDetail = "Przełączanie na zapasowy przekaźnik..."
                        notifyUi()
                        startStream(next.first, next.second, "PRZEKAŹNIK ZAPASOWY • LIVE", next.third, 0L)
                    } else {
                        statusDetail = "Utracono połączenie ze strumieniem (${error.errorCodeName})"
                        notifyUi()
                        speak("Błąd połączenia ze strumieniem")
                    }
                }
            })
            mainHandler.post(progressTicker)
            pendingCommand?.let { cmd ->
                pendingCommand = null
                processVoiceCommand(cmd)
            }
        }, ContextCompat.getMainExecutor(ctx))
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("pl", "PL")
            ttsReady = true
        }
    }

    fun notify
