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

    fun notifyUi() {
        mainHandler.post { onStateChanged?.invoke() }
    }

    fun updateGuardState(enabled: Boolean, message: String) {
        guardEnabled = enabled
        guardStatusText = message
        notifyUi()
    }

    fun setGain(gain: Float) {
        userGain = gain.coerceIn(0f, 1f)
        mainHandler.post { controller?.volume = userGain }
        notifyUi()
    }

    fun setAudioDucked(ducked: Boolean) {
        mainHandler.post {
            controller?.volume = if (ducked) (userGain * 0.18f) else userGain
        }
    }

    fun seekRelativeMs(deltaMs: Long) {
        val c = controller ?: return
        val dur = c.duration
        val target = (c.currentPosition + deltaMs).coerceAtLeast(0L)
        c.seekTo(if (dur > 0 && dur != C.TIME_UNSET) target.coerceAtMost(dur) else target)
    }

    fun seekToFraction(fraction: Float) {
        val c = controller ?: return
        val dur = c.duration
        if (dur > 0 && dur != C.TIME_UNSET) {
            c.seekTo((dur * fraction.coerceIn(0f, 1f)).toLong())
        }
    }

    fun isCurrentPodcastPlaying(): Boolean = currentPodcastName != null

    fun speak(message: String) {
        if (ttsReady && !ttsMuted) {
            mainHandler.post {
                tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "k2049_tts")
            }
        }
    }

    fun togglePlayPause() {
        val c = controller ?: return
        if (c.isPlaying) {
            c.pause()
            statusDetail = "Transmisja wstrzymana • STANDBY"
        } else if (c.mediaItemCount > 0) {
            c.play()
            statusDetail = "Wznowiono transmisję audio"
        } else {
            playRadioPreset(Catalog.radios[0])
        }
        notifyUi()
    }

    fun norm(text: String): String = text.lowercase(Locale("pl", "PL"))
        .replace('ą', 'a').replace('ć', 'c').replace('ę', 'e')
        .replace('ł', 'l').replace('ń', 'n').replace('ó', 'o')
        .replace('ś', 's').replace('ź', 'z').replace('ż', 'z')

    fun processVoiceCommand(rawCommand: String) {
        if (controller == null) {
            pendingCommand = rawCommand
            return
        }
        val cmd = norm(rawCommand).trim()
        if (cmd.isBlank()) return
        statusDetail = "Polecenie: „$rawCommand”"
        notifyUi()

        if (cmd.contains("stop") || cmd.contains("zatrzymaj") || cmd.contains("pauza") || cmd.contains("cisza")) {
            backupStreams.clear()
            controller?.pause()
            speak("Zatrzymano")
            statusDetail = "Wstrzymano poleceniem głosowym"
            notifyUi()
            return
        }

        if (cmd == "graj" || cmd == "start" || cmd.contains("wznow") || cmd.contains("dokoncz")) {
            val ctx = appCtx
            val lastSaved = if (ctx != null) PodcastHistoryStore.getAll(ctx).firstOrNull() else null
            if (cmd.contains("dokoncz") && lastSaved != null) {
                resumeSavedPodcast(lastSaved)
            } else {
                controller?.play()
                statusDetail = "Wznowiono odtwarzanie"
                notifyUi()
            }
            return
        }

        val matchedPodcast = Catalog.podcasts.firstOrNull { p -> p.keywords.any { cmd.contains(it) } }
        if (matchedPodcast != null) {
            playPodcastLatest(matchedPodcast)
            return
        }

        val matchedRadio = Catalog.radios.firstOrNull { r -> r.keywords.any { cmd.contains(it) } }
        if (matchedRadio != null) {
            playRadioPreset(matchedRadio)
            return
        }

        if (cmd.contains("podcast") || cmd.contains("odcinek")) {
            val cleanQuery = rawCommand
                .replace(Regex("(?i)(majster|przelacz|przełącz|podcast|odcinek|nowy|wlacz|włącz)"), "")
                .trim()
            if (cleanQuery.length >= 3) {
                playPodcastLatest(
                    PodcastPreset(cleanQuery, "POD", "RSS", "WYSZUKIWANIE KANAŁU", "#00D4FF", "#0A3A5E", "#061A2E", cleanQuery, emptyList())
                )
            }
        } else {
            val cleanStation = rawCommand
                .replace(Regex("(?i)(majster|przelacz|przełącz|radio|polskie|jakies|jakieś|z muzyka|z muzyką|wlacz|włącz)"), "")
                .trim()
            if (cleanStation.length >= 2) {
                playRadioPreset(
                    RadioPreset(cleanStation, "FM", "WYSZUKIWANIE ONLINE", "#FF8A00", "BOX", "#1C2026", "#FF8A00", cleanStation, emptyList(), emptyList())
                )
            }
        }
    }

    fun playRadioPreset(preset: RadioPreset) {
        currentPodcastName = null
        currentEpisodeTitle = null
        currentEpisodeUrl = null
        activeId = "R:${preset.name}"
        channelTitle = preset.name
        frequencyTag = "LIVE FM"
        statusDetail = "Strojenie przekaźnika ${preset.name}..."
        notifyUi()
        speak("Włączam ${preset.name}")

        scope.launch {
            val apiUrls = withContext(Dispatchers.IO) { fetchRadioBrowserUrls(preset.searchQuery) }
            val allUrls = (preset.fallbackUrls + apiUrls).distinct()
            if (allUrls.isEmpty()) {
                statusDetail = "Brak aktywnego przekaźnika dla: ${preset.name}"
                notifyUi()
                speak("Nie znaleziono stacji ${preset.name}")
                return@launch
            }
            val art = CarArtGenerator.getCoverBytes("R_${preset.code}", preset.code, "FM LIVE", preset.subtitleHex)
            backupStreams.clear()
            allUrls.drop(1).forEach { backupStreams.add(Triple(preset.name, it, art)) }
            delay(650)
            startStream(preset.name, allUrls.first(), preset.subtitle, art, 0L)
        }
    }

    fun playPodcastLatest(preset: PodcastPreset) {
        activeId = "P:${preset.name}"
        channelTitle = preset.name
        frequencyTag = "RSS FEED"
        statusDetail = "Pobieranie najnowszego odcinka ${preset.name}..."
        notifyUi()
        speak("Włączam ${preset.name}")

        scope.launch {
            val episodes = fetchPodcastEpisodesList(preset)
            val latest = episodes.firstOrNull()
            if (latest == null) {
                statusDetail = "Brak odpowiedzi kanału RSS dla: ${preset.name}"
                notifyUi()
                speak("Nie znaleziono odcinka ${preset.name}")
                return@launch
            }
            playPodcastEpisode(preset, latest, autoResume = true)
        }
    }

    fun playPodcastEpisode(preset: PodcastPreset, episode: EpisodeItem, autoResume: Boolean = true) {
        val ctx = appCtx
        val saved = if (autoResume && ctx != null) PodcastHistoryStore.getForUrl(ctx, episode.audioUrl) else null
        val resumeMs = if (saved != null && (saved.durationMs == 0L || saved.positionMs < saved.durationMs - 15000L)) {
            saved.positionMs
        } else 0L

        currentPodcastName = preset.name
        currentEpisodeTitle = episode.title
        currentEpisodeUrl = episode.audioUrl
        currentPodcastAccent = preset.accentHex

        activeId = "P:${preset.name}"
        channelTitle = preset.name
        frequencyTag = "PODCAST"
        val art = CarArtGenerator.getCoverBytes("P_${preset.topLine}", preset.topLine, preset.botLine, preset.accentHex)
        backupStreams.clear()
        startStream(preset.name, episode.audioUrl, episode.title, art, resumeMs)
    }

    fun resumeSavedPodcast(saved: SavedProgress) {
        currentPodcastName = saved.podcastName
        currentEpisodeTitle = saved.episodeTitle
        currentEpisodeUrl = saved.audioUrl
        currentPodcastAccent = saved.accentHex
        activeId = "P:${saved.podcastName}"
        channelTitle = saved.podcastName
        frequencyTag = "RESUME"
        speak("Wznawiam ${saved.podcastName}")
        val art = CarArtGenerator.getCoverBytes("RES_${saved.podcastName}", "RSS", "PLAY", saved.accentHex)
        backupStreams.clear()
        startStream(saved.podcastName, saved.audioUrl, saved.episodeTitle, art, saved.positionMs)
    }

    suspend fun fetchPodcastEpisodesList(preset: PodcastPreset): List<EpisodeItem> = withContext(Dispatchers.IO) {
        episodeCache[preset.name]?.let { if (it.isNotEmpty()) return@withContext it }
        val list = fetchEpisodesFromNetwork(preset, maxCount = 20)
        if (list.isNotEmpty()) {
            episodeCache[preset.name] = list
        }
        list
    }

    private fun startStream(title: String, streamUrl: String, subtitle: String, artBytes: ByteArray?, startPosMs: Long) {
        channelTitle = title
        statusDetail = subtitle
        notifyUi()

        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(subtitle)
            .setIsPlayable(true)
            .setIsBrowsable(false)
        if (artBytes != null) {
            metaBuilder.setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        val item = MediaItem.Builder()
            .setMediaId(activeId.ifBlank { title })
            .setUri(streamUrl)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse(streamUrl)).build())
            .setMediaMetadata(metaBuilder.build())
            .build()

        controller?.apply {
            volume = userGain
            if (startPosMs > 2000L) {
                setMediaItem(item, startPosMs)
            } else {
                setMediaItem(item)
            }
            prepare()
            play()
        }
    }

    suspend fun resolveForAndroidAuto(item: MediaItem): MediaItem? = withContext(Dispatchers.IO) {
        val id = item.mediaId
        val voiceQuery = item.requestMetadata.searchQuery?.toString().orEmpty().trim()

        if (id.startsWith("AutoR:")) {
            val idx = id.substringAfter("AutoR:").toIntOrNull() ?: return@withContext null
            val preset = Catalog.radios.getOrNull(idx) ?: return@withContext null
            return@withContext resolveRadioToMediaItem(preset)
        }
        if (id.startsWith("AutoP:")) {
            val idx = id.substringAfter("AutoP:").toIntOrNull() ?: return@withContext null
            val preset = Catalog.podcasts.getOrNull(idx) ?: return@withContext null
            return@withContext resolvePodcastToMediaItem(preset)
        }
        if (voiceQuery.isNotBlank()) {
            val cmd = norm(voiceQuery)
            Catalog.podcasts.firstOrNull { p -> p.keywords.any { cmd.contains(it) } }?.let {
                return@withContext resolvePodcastToMediaItem(it)
            }
            Catalog.radios.firstOrNull { r -> r.keywords.any { cmd.contains(it) } }?.let {
                return@withContext resolveRadioToMediaItem(it)
            }
            if (cmd.contains("podcast") || cmd.contains("odcinek")) {
                val clean = voiceQuery.replace(Regex("(?i)(podcast|odcinek|nowy|wlacz|włącz)"), "").trim()
                return@withContext resolvePodcastToMediaItem(
                    PodcastPreset(clean, "POD", "RSS", "PODCAST", "#00D4FF", "#0A3A5E", "#061A2E", clean, emptyList())
                )
            } else {
                val clean = voiceQuery.replace(Regex("(?i)(radio|wlacz|włącz)"), "").trim()
                return@withContext resolveRadioToMediaItem(
                    RadioPreset(clean, "FM", "RADIO FM", "#FF8A00", "BOX", "#1C2026", "#FF8A00", clean, emptyList(), emptyList())
                )
            }
        }
        return@withContext resolveRadioToMediaItem(Catalog.radios[0])
    }

    private fun resolveRadioToMediaItem(preset: RadioPreset): MediaItem? {
        val urls = (preset.fallbackUrls + fetchRadioBrowserUrls(preset.searchQuery)).distinct()
        val bestUrl = urls.firstOrNull() ?: return null
        val art = CarArtGenerator.getCoverBytes("R_${preset.code}", preset.code, "FM LIVE", preset.subtitleHex)
        currentPodcastName = null
        currentEpisodeUrl = null
        activeId = "R:${preset.name}"
        channelTitle = preset.name
        statusDetail = preset.subtitle
        backupStreams.clear()
        urls.drop(1).forEach { backupStreams.add(Triple(preset.name, it, art)) }
        notifyUi()

        return MediaItem.Builder()
            .setMediaId("R:${preset.name}")
            .setUri(bestUrl)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse(bestUrl)).build())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(preset.name)
                    .setArtist(preset.subtitle)
                    .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .build()
            )
            .build()
    }

    private fun resolvePodcastToMediaItem(preset: PodcastPreset): MediaItem? {
        val ep = fetchEpisodesFromNetwork(preset, maxCount = 1).firstOrNull() ?: return null
        val art = CarArtGenerator.getCoverBytes("P_${preset.topLine}", preset.topLine, preset.botLine, preset.accentHex)
        currentPodcastName = preset.name
        currentEpisodeTitle = ep.title
        currentEpisodeUrl = ep.audioUrl
        currentPodcastAccent = preset.accentHex
        activeId = "P:${preset.name}"
        channelTitle = preset.name
        statusDetail = ep.title
        backupStreams.clear()
        notifyUi()

        return MediaItem.Builder()
            .setMediaId("P:${preset.name}")
            .setUri(ep.audioUrl)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse(ep.audioUrl)).build())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(preset.name)
                    .setArtist(ep.title)
                    .setSubtitle(ep.title)
                    .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .build()
            )
            .build()
    }

    fun openStreamWithRedirects(urlStr: String): InputStream {
        var currentUrl = urlStr
        for (step in 0 until 5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 12000
                readTimeout = 12000
                setRequestProperty("User-Agent", "MajsterSpinnerK2049/4.0")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location") ?: break
                currentUrl = URL(URL(currentUrl), loc).toString()
                conn.disconnect()
            } else {
                return conn.inputStream
            }
        }
        return URL(currentUrl).openStream()
    }

    fun fetchRadioBrowserUrls(query: String): List<String> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val mirrors = listOf("de1.api.radio-browser.info", "nl1.api.radio-browser.info")
        for (host in mirrors) {
            try {
                val url = "https://$host/json/stations/search?name=$encoded&countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=5"
                val jsonText = openStreamWithRedirects(url).bufferedReader().use { it.readText() }
                val arr = JSONArray(jsonText)
                val urls = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val u = arr.getJSONObject(i).optString("url_resolved").trim()
                    if (u.startsWith("http")) urls.add(u)
                }
                if (urls.isNotEmpty()) return urls
            } catch (_: Exception) {}
        }
        return emptyList()
    }

    private fun fetchEpisodesFromNetwork(preset: PodcastPreset, maxCount: Int): List<EpisodeItem> {
        val episodes = mutableListOf<EpisodeItem>()
        try {
            val itunesUrl = if (preset.appleId != null) {
                "https://itunes.apple.com/lookup?id=${preset.appleId}"
            } else {
                val encoded = URLEncoder.encode(preset.searchQuery, "UTF-8")
                "https://itunes.apple.com/search?media=podcast&country=PL&limit=3&term=$encoded"
            }
            val json = JSONObject(openStreamWithRedirects(itunesUrl).bufferedReader().use { it.readText() })
            val results = json.optJSONArray("results") ?: return emptyList()
            var feedUrl = ""
            for (i in 0 until results.length()) {
                val candidate = results.getJSONObject(i).optString("feedUrl").trim()
                if (candidate.startsWith("http")) {
                    feedUrl = candidate
                    break
                }
            }
            if (feedUrl.isBlank()) return emptyList()

            openStreamWithRedirects(feedUrl).use { rssStream ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(rssStream, null)

                var inItem = false
                var epTitle = ""
                var audioUrl = ""
                var pubDate = ""
                var duration = ""
                var event = parser.eventType

                while (event != XmlPullParser.END_DOCUMENT && episodes.size < maxCount) {
                    val tag = parser.name.orEmpty()
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            if (tag.equals("item", ignoreCase = true)) {
                                inItem = true
                                epTitle = ""
                                audioUrl = ""
                                pubDate = ""
                                duration = ""
                            } else if (inItem && tag.equals("title", ignoreCase = true)) {
                                epTitle = parser.nextText().trim()
                            } else if (inItem && tag.equals("pubDate", ignoreCase = true)) {
                                pubDate = formatRssDate(parser.nextText().trim())
                            } else if (inItem && (tag.equals("itunes:duration", ignoreCase = true) || tag.equals("duration", ignoreCase = true))) {
                                duration = formatRssDuration(parser.nextText().trim())
                            } else if (inItem && tag.equals("enclosure", ignoreCase = true)) {
                                val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                if (u.startsWith("http")) audioUrl = u
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (inItem && tag.equals("item", ignoreCase = true)) {
                                if (audioUrl.isNotBlank()) {
                                    episodes.add(
                                        EpisodeItem(
                                            title = epTitle.ifBlank { "Odcinek #${episodes.size + 1}" },
                                            audioUrl = audioUrl,
                                            pubDate = pubDate.ifBlank { "ARCHIWUM RSS" },
                                            durationLabel = duration
                                        )
                                    )
                                }
                                inItem = false
                            }
                        }
                    }
                    event = parser.next()
                }
            }
        } catch (_: Exception) {}
        return episodes
    }

    private fun formatRssDate(raw: String): String {
        val cleaned = raw.substringAfter(",", raw).trim()
        val parts = cleaned.split(" ").filter { it.isNotBlank() }
        return if (parts.size >= 3) "${parts[0]} ${parts[1].uppercase()} ${parts[2]}" else raw.take(16)
    }

    private fun formatRssDuration(raw: String): String {
        val secs = raw.toLongOrNull()
        if (secs != null && secs > 0) {
            val m = secs / 60
            return "${m} MIN"
        }
        return if (raw.contains(":")) raw else ""
    }
}

// ==================== ANDROID AUTO MEDIA LIBRARY SERVICE ====================

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var mediaLibrarySession: MediaLibrarySession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val libraryCallback = object : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val rootExtras = Bundle().apply {
                putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
                putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
                putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 1)
                putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 2)
            }
            val rootParams = LibraryParams.Builder().setExtras(rootExtras).build()
            val rootItem = MediaItem.Builder()
                .setMediaId("ROOT")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("K-2049 // Audio Spinner")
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
            val children: List<MediaItem> = when (parentId) {
                "ROOT" -> listOf(
                    buildCategoryTab("TAB_RADIOS", "Stacje FM", "Polskie stacje na żywo", 2, "FM", "#FF8A00"),
                    buildCategoryTab("TAB_PODCASTS", "Podcasty", "Kanały RSS i nauka", 1, "RSS", "#00D4FF")
                )
                "TAB_RADIOS" -> Catalog.radios.mapIndexed { i, r -> CarArtGenerator.buildRadioBrowseItem(i, r) }
                "TAB_PODCASTS" -> Catalog.podcasts.mapIndexed { i, p -> CarArtGenerator.buildPodcastBrowseItem(i, p) }
                else -> emptyList()
            }
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(children), params))
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            val found = searchCatalog(query)
            session.notifySearchResultChanged(browser, query, found.size, params)
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val found = searchCatalog(query)
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(found), params))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val future = SettableFuture.create<MutableList<MediaItem>>()
            serviceScope.launch {
                val resolved = mutableListOf<MediaItem>()
                for (item in mediaItems) {
                    val directUri = item.localConfiguration?.uri ?: item.requestMetadata.mediaUri
                    if (directUri != null) {
                        resolved.add(item.buildUpon().setUri(directUri).build())
                    } else {
                        val autoItem = RadioCommander.resolveForAndroidAuto(item)
                        if (autoItem != null) resolved.add(autoItem)
                    }
                }
                future.set(resolved)
            }
            return future
        }
    }

    private fun buildCategoryTab(id: String, title: String, subtitle: String, style: Int, badge: String, accent: String): MediaItem {
        val extras = Bundle().apply { putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", style) }
        val art = CarArtGenerator.getCoverBytes("TAB_$id", badge, "K-2049", accent)
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setExtras(extras)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build()
            )
            .build()
    }

    private fun searchCatalog(rawQuery: String): List<MediaItem> {
        val q = RadioCommander.norm(rawQuery)
        val out = mutableListOf<MediaItem>()
        Catalog.radios.forEachIndexed { idx, r ->
            if (RadioCommander.norm(r.name).contains(q) || r.keywords.any { q.contains(it) || it.contains(q) }) {
                out.add(CarArtGenerator.buildRadioBrowseItem(idx, r))
            }
        }
        Catalog.podcasts.forEachIndexed { idx, p ->
            if (RadioCommander.norm(p.name).contains(q) || p.keywords.any { q.contains(it) || it.contains(q) }) {
                out.add(CarArtGenerator.buildPodcastBrowseItem(idx, p))
            }
        }
        return out
    }

    override fun onCreate() {
        super.onCreate()
        RadioCommander.init(this)
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("MajsterSpinnerK2049/4.0")
            .setConnectTimeoutMs(12000)
            .setReadTimeoutMs(12000)

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, player, libraryCallback)
            .setSessionActivity(openAppIntent)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaLibrarySession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaLibrarySession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        mediaLibrarySession?.run {
            player.release()
            release()
            mediaLibrarySession = null
        }
        super.onDestroy()
    }
}

// ==================== SCREEN-OFF BACKGROUND VOICE SERVICE ====================

class VoiceGuardService : Service() {
    @Volatile
    private var running = false
    private var workerThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        RadioCommander.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP_GUARD") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            RadioCommander.updateGuardState(false, "BRAK MIKROFONU")
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildGuardNotification("Czuwanie głosowe aktywne • Hasło: MAJSTER")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(2002, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(2002, notif)
        }

        if (!running) {
            running = true
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajsterRadio::K2049VoiceLock").apply {
                setReferenceCounted(false)
                acquire(8 * 60 * 60 * 1000L)
            }
            startVoskThread()
        }
        return START_STICKY
    }

    private fun buildGuardNotification(contentText: String): Notification {
        val channelId = "k2049_voice_guard"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(channelId, "K-2049 Tryb Budowa", NotificationManager.IMPORTANCE_LOW))
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("K-2049 // Tryb Budowa")
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun startVoskThread() {
        workerThread = Thread({
            System.setProperty("jna.encoding", "UTF-8")
            var model: Model? = null
            var recognizer: Recognizer? = null
            var recorder: AudioRecord? = null

            try {
                val modelRoot = File(filesDir, "vosk_pl_model")
                var validDir = findValidModelDir(modelRoot)
                if (validDir == null) {
                    RadioCommander.updateGuardState(true, "POBIERANIE AI 0%")
                    RadioCommander.speak("Pobieram polski pakiet głosowy.")
                    downloadAndExtractModel(modelRoot)
                    validDir = findValidModelDir(modelRoot)
                }
                if (validDir == null) {
                    RadioCommander.updateGuardState(false, "BŁĄD MODELU AI")
                    running = false
                    stopSelf()
                    return@Thread
                }

                RadioCommander.updateGuardState(true, "KALIBRACJA...")
                model = Model(validDir.absolutePath)
                recognizer = Recognizer(model, 16000.0f)

                val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, 8192)
                )
                try {
                    if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(recorder.audioSessionId)?.enabled = true
                    if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(recorder.audioSessionId)?.enabled = true
                } catch (_: Throwable) {}

                recorder.startRecording()
                RadioCommander.updateGuardState(true, "WŁ. • ZGAŚ EKRAN")
                RadioCommander.speak("Tryb budowa gotowy.")

                val buffer = ByteArray(4096)
                var armedUntilMs = 0L
                var partialDuckedAtMs = 0L
                val wakeWords = listOf("majster", "majstrze", "majstra", "master", "przelacz")

                while (running) {
                    val nread = recorder.read(buffer, 0, buffer.size)
                    if (nread <= 0) continue

                    val now = System.currentTimeMillis()
                    if (armedUntilMs in 1 until now) {
                        armedUntilMs = 0L
                        RadioCommander.setAudioDucked(false)
                    }
                    if (partialDuckedAtMs > 0L && now - partialDuckedAtMs > 5500L && armedUntilMs == 0L) {
                        partialDuckedAtMs = 0L
                        RadioCommander.setAudioDucked(false)
                    }

                    if (recognizer.acceptWaveForm(buffer, nread)) {
                        val txt = JSONObject(recognizer.result).optString("text").trim()
                        val normTxt = RadioCommander.norm(txt)
                        if (normTxt.isNotBlank()) {
                            val usedWake = wakeWords.firstOrNull { normTxt.contains(it) }
                            if (usedWake != null) {
                                val afterWake = normTxt.substringAfter(usedWake).trim()
                                partialDuckedAtMs = 0L
                                if (afterWake.length >= 3) {
                                    armedUntilMs = 0L
                                    RadioCommander.setAudioDucked(false)
                                    RadioCommander.processVoiceCommand(afterWake)
                                } else {
                                    armedUntilMs = now + 10000L
                                    RadioCommander.setAudioDucked(true)
                                    RadioCommander.speak("Słucham")
                                }
                            } else if (armedUntilMs > now) {
                                armedUntilMs = 0L
                                partialDuckedAtMs = 0L
                                RadioCommander.setAudioDucked(false)
                                RadioCommander.processVoiceCommand(txt)
                            } else if (partialDuckedAtMs > 0L) {
                                partialDuckedAtMs = 0L
                                RadioCommander.setAudioDucked(false)
                            }
                        } else if (partialDuckedAtMs > 0L && armedUntilMs == 0L) {
                            partialDuckedAtMs = 0L
                            RadioCommander.setAudioDucked(false)
                        }
                    } else {
                        val part = JSONObject(recognizer.partialResult).optString("partial")
                        val normPart = RadioCommander.norm(part)
                        if (partialDuckedAtMs == 0L && armedUntilMs == 0L && wakeWords.any { normPart.contains(it) }) {
                            partialDuckedAtMs = now
                            RadioCommander.setAudioDucked(true)
                        }
                    }
                }
            } catch (_: Exception) {
                RadioCommander.updateGuardState(false, "PRZERWANO TŁO")
            } finally {
                RadioCommander.setAudioDucked(false)
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
                try { recognizer?.close() } catch (_: Exception) {}
                try { model?.close() } catch (_: Exception) {}
            }
        }, "K2049VoskThread").also { it.start() }
    }

    private fun findValidModelDir(root: File): File? {
        if (!root.exists()) return null
        return root.walkTopDown().firstOrNull { it.isDirectory && File(it, "conf").isDirectory }
    }

    private fun downloadAndExtractModel(destDir: File) {
        val urls = listOf(
            "https://alphacephei.com/vosk/models/vosk-model-small-pl-0.22.zip",
            "https://raw.githubusercontent.com/kercre123/vosk-models/main/vosk-model-small-pl-0.22.zip"
        )
        val tempZip = File(cacheDir, "vosk_pl_temp.zip")
        var downloaded = false
        for (u in urls) {
            try {
                val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                }
                val total = conn.contentLength.coerceAtLeast(50_000_000)
                var current = 0L
                var lastPct = -1
                BufferedInputStream(conn.inputStream).use { input ->
                    FileOutputStream(tempZip).use { output ->
                        val buf = ByteArray(16384)
                        var read = input.read(buf)
                        while (read != -1 && running) {
                            output.write(buf, 0, read)
                            current += read
                            val pct = ((current * 100L) / total).toInt().coerceIn(0, 99)
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                RadioCommander.updateGuardState(true, "POBIERANIE $pct%")
                            }
                            read = input.read(buf)
                        }
                    }
                }
                if (tempZip.length() > 10_000_000L) {
                    downloaded = true
                    break
                }
            } catch (_: Exception) {}
        }
        if (!downloaded || !running) return
        RadioCommander.updateGuardState(true, "ROZPAKOWYWANIE...")
        destDir.mkdirs()
        ZipInputStream(BufferedInputStream(tempZip.inputStream())).use { zis ->
            var entry = zis.nextEntry
            val buffer = ByteArray(16384)
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                if (outFile.canonicalPath.startsWith(destDir.canonicalPath)) {
                    if (entry.isDirectory) outFile.mkdirs() else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            var len = zis.read(buffer)
                            while (len > 0) {
                                fos.write(buffer, 0, len)
                                len = zis.read(buffer)
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        tempZip.delete()
    }

    override fun onDestroy() {
        running = false
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        RadioCommander.setAudioDucked(false)
        RadioCommander.updateGuardState(false, "WYŁ. • NASŁUCH TŁA")
        super.onDestroy()
    }
}

// ==================== CUSTOM K-2049 UI VIEWS (EXACT SCREENSHOT AESTHETIC) ====================

// 1. Atmospheric Teal/Amber Diagonal Rain Backdrop
class K2049BackdropView(context: Context) : View(context) {
    private var tick = 0f
    private val bgPaint = Paint()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scanPaint = Paint().apply {
        color = Color.argb(12, 255, 255, 255)
        strokeWidth = 1f
    }
    private val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.2f
        strokeCap = Paint.Cap.ROUND
    }
    private var anim: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        anim = ValueAnimator.ofFloat(0f, 1200f).apply {
            duration = 14000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                tick = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(
                Color.parseColor("#08090C"),
                Color.parseColor("#0B1014"),
                Color.parseColor("#0A171C"),
                Color.parseColor("#07090D")
            ),
            floatArrayOf(0f, 0.35f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // Subtle warm top-left haze & bottom-right teal haze like screenshot
        glowPaint.shader = RadialGradient(
            w * 0.2f, h * 0.16f, w * 0.75f,
            intArrayOf(Color.argb(38, 255, 115, 0), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        glowPaint.shader = RadialGradient(
            w * 0.78f, h * 0.68f, w * 0.85f,
            intArrayOf(Color.argb(46, 0, 195, 215), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        var sy = 4f
        while (sy < h) {
            canvas.drawLine(0f, sy, w, sy, scanPaint)
            sy += 8f
        }

        for (i in 0 until 26) {
            val speed = 1.0f + (i % 4) * 0.38f
            val y = ((tick * speed + i * 97f) % (h + 160f)) - 80f
            val x = (w * ((i * 41 + 13) % 100)) / 100f
            val len = 34f + (i % 3) * 22f
            rainPaint.color = if (i % 5 == 0) Color.argb(35, 255, 138, 0) else Color.argb(38, 0, 212, 235)
            canvas.drawLine(x, y, x - len * 0.16f, y + len, rainPaint)
        }
    }
}

// 2. Voight-Kampff Dual-Wave Oscilloscope Grid View (Exact match to screenshot)
class VoightKampffWaveView(context: Context) : View(context) {
    private var phase = 0f
    var activeAudio = false
    var listeningVoice = false

    private val boxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#07090C")
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#161C22")
        strokeWidth = 1.5f
        style = Paint.Style.STROKE
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#242B35")
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }
    private val cyanGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 0, 220, 235)
        strokeWidth = 9f
        style = Paint.Style.STROKE
    }
    private val cyanWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00DCEB")
        strokeWidth = 3.5f
        style = Paint.Style.STROKE
    }
    private val amberGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 255, 125, 0)
        strokeWidth = 9f
        style = Paint.Style.STROKE
    }
    private val amberWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF7A00")
        strokeWidth = 3.8f
        style = Paint.Style.STROKE
    }

    private val pathAmber = Path()
    private val pathCyan = Path()
    private val rect = RectF()
    private var anim: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        anim = ValueAnimator.ofFloat(0f, (Math.PI * 20).toFloat()).apply {
            duration = 20000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 10f || h <= 10f) return

        rect.set(2f, 2f, w - 2f, h - 2f)
        canvas.drawRoundRect(rect, 18f, 18f, boxFill)

        // Oscilloscope grid (8 vertical, 3 horizontal lines)
        val cols = 9
        for (i in 1 until cols) {
            val gx = w * i / cols
            canvas.drawLine(gx, 4f, gx, h - 4f, gridPaint)
        }
        for (j in 1..3) {
            val gy = h * j / 4f
            canvas.drawLine(4f, gy, w - 4f, gy, gridPaint)
        }

        val midY = h * 0.5f
        val amp = when {
            listeningVoice -> h * 0.30f
            activeAudio -> h * 0.19f
            else -> h * 0.065f
        }
        val speed = if (listeningVoice) 5.5f else if (activeAudio) 3.4f else 1.4f

        pathCyan.reset()
        pathAmber.reset()
        val steps = 70
        for (s in 0..steps) {
            val t = s.toFloat() / steps
            val x = 6f + t * (w - 12f)
            // Envelope tapers nicely at left & right edges just like Voight-Kampff monitor
            val envelope = sin(t * Math.PI).toFloat()

            val yCyan = midY + amp * envelope * (
                0.65f * sin(t * 8.5f - phase * speed) +
                    0.35f * sin(t * 15.0f + phase * speed * 0.7f)
                )
            val yAmber = midY + amp * envelope * (
                0.75f * sin(t * 7.2f + phase * speed * 1.15f + 0.8f) +
                    0.28f * sin(t * 13.0f - phase * speed * 0.9f)
                )

            if (s == 0) {
                pathCyan.moveTo(x, yCyan)
                pathAmber.moveTo(x, yAmber)
            } else {
                pathCyan.lineTo(x, yCyan)
                pathAmber.lineTo(x, yAmber)
            }
        }

        canvas.drawPath(pathCyan, cyanGlowPaint)
        canvas.drawPath(pathCyan, cyanWavePaint)
        canvas.drawPath(pathAmber, amberGlowPaint)
        canvas.drawPath(pathAmber, amberWavePaint)

        canvas.drawRoundRect(rect, 18f, 18f, borderPaint)
    }
}

// 3. Vector Station & Podcast Brand Icon View (Recreates Eska, ZET, VOX, Melo, Astrofaza, Nauka2049, DZ etc.)
class BrandBadgeView(
    context: Context,
    private val style: String,
    private val topText: String,
    private val botText: String,
    private val bgStartHex: String,
    private val bgEndHex: String,
    private val fgHex: String
) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private val innerRect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val pad = 3f
        rect.set(pad, pad, w - pad, h - pad)

        when (style) {
            "ESKA" -> {
                // White capsule with subtle grey rim + vertical RADIO & orange/blue eska
                innerRect.set(pad, h * 0.14f, w - pad, h * 0.86f)
                bgPaint.shader = null
                bgPaint.color = Color.parseColor("#F2F5F8")
                canvas.drawRoundRect(innerRect, h * 0.36f, h * 0.36f, bgPaint)
                borderPaint.color = Color.parseColor("#CBD5E1")
                canvas.drawRoundRect(innerRect, h * 0.36f, h * 0.36f, borderPaint)

                textPaint.color = Color.parseColor("#0066CC")
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.27f
                canvas.drawText("eska", w * 0.57f, h * 0.58f, textPaint)

                subPaint.color = Color.parseColor("#FF7A00")
                subPaint.strokeWidth = 4f
                canvas.drawLine(w * 0.35f, h * 0.65f, w * 0.80f, h * 0.65f, subPaint)

                canvas.save()
                canvas.rotate(-90f, w * 0.21f, h * 0.5f)
                subPaint.color = Color.parseColor("#1E293B")
                subPaint.typeface = Typeface.DEFAULT_BOLD
                subPaint.textSize = h * 0.13f
                canvas.drawText("RADIO", w * 0.21f, h * 0.54f, subPaint)
                canvas.restore()
            }
            "ZET" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#EF101D"), Color.parseColor("#B8000B"), Shader.TileMode.CLAMP)
                canvas.drawRoundRect(rect, h * 0.24f, h * 0.24f, bgPaint)

                subPaint.color = Color.WHITE
                subPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                subPaint.textSize = h * 0.18f
                canvas.drawText("radio", w * 0.5f, h * 0.37f, subPaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC)
                textPaint.textSize = h * 0.34f
                canvas.drawText("ZET", w * 0.5f, h * 0.72f, textPaint)
            }
            "VOX" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#0072FF"), Color.parseColor("#0037B3"), Shader.TileMode.CLAMP)
                canvas.drawRoundRect(rect, h * 0.26f, h * 0.26f, bgPaint)
                borderPaint.color = Color.parseColor("#40C4FF")
                canvas.drawRoundRect(rect, h * 0.26f, h * 0.26f, borderPaint)

                subPaint.color = Color.WHITE
                subPaint.typeface = Typeface.DEFAULT_BOLD
                subPaint.textSize = h * 0.16f
                canvas.drawText("RADIO", w * 0.5f, h * 0.31f, subPaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.30f
                canvas.drawText("VOX", w * 0.5f, h * 0.60f, textPaint)

                subPaint.color = Color.parseColor("#FF2A85")
                subPaint.textSize = h * 0.15f
                canvas.drawText("DANCE", w * 0.5f, h * 0.82f, subPaint)
            }
            "MELO" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#D4FF00"), Color.parseColor("#9EEA00"), Shader.TileMode.CLAMP)
                canvas.drawRoundRect(rect, h * 0.32f, h * 0.32f, bgPaint)

                textPaint.color = Color.parseColor("#3A2DB8")
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.28f
                canvas.drawText("melo.", w * 0.5f, h * 0.57f, textPaint)
                subPaint.color = Color.parseColor("#3A2DB8")
                subPaint.strokeWidth = 4f
                canvas.drawLine(w * 0.22f, h * 0.65f, w * 0.78f, h * 0.65f, subPaint)
            }
            else -> {
                // Futuristic K-2049 Neon Rounded Square (Astrofaza, Radio Naukowe, Dział Zagraniczny & others)
                val accent = Color.parseColor(fgHex)
                bgPaint.shader = LinearGradient(
                    0f, 0f, w, h,
                    Color.parseColor(bgStartHex),
                    Color.parseColor(bgEndHex),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(rect, h * 0.26f, h * 0.26f, bgPaint)

                borderPaint.color = Color.argb(190, Color.red(accent), Color.green(accent), Color.blue(accent))
                canvas.drawRoundRect(rect, h * 0.26f, h * 0.26f, borderPaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = if (topText.length >= 5) h * 0.21f else h * 0.27f
                canvas.drawText(topText, w * 0.5f, if (botText.isBlank()) h * 0.58f else h * 0.46f, textPaint)

                if (botText.isNotBlank()) {
                    subPaint.color = Color.parseColor("#CBD5E1")
                    subPaint.typeface = Typeface.MONOSPACE
                    subPaint.isFakeBoldText = true
                    subPaint.textSize = h * 0.17f
                    subPaint.letterSpacing = 0.08f
                    canvas.drawText(botText, w * 0.5f, h * 0.74f, subPaint)
                }
            }
        }
    }
}

// 4. Tactile Glowing Amber GAIN Fader (Exact match to screenshot bottom bar)
class GainSliderView(context: Context) : View(context) {
    var progress: Float = 0.78f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }
    var onGainChanged: ((Float) -> Unit)? = null

    private val trackBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#222831")
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }
    private val trackActive = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B85D00")
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF8A00")
    }
    private val knobLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFE0B2")
        strokeWidth = 2f
    }
    private val knobRect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 20f || h <= 10f) return

        val padX = 28f
        val cy = h * 0.5f
        val usable = w - padX * 2f
        val kx = padX + usable * progress

        canvas.drawLine(padX, cy, w - padX, cy, trackBg)
        canvas.drawLine(padX, cy, kx, cy, trackActive)

        glowPaint.shader = RadialGradient(
            kx, cy, h * 0.55f,
            intArrayOf(Color.argb(135, 255, 138, 0), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(kx, cy, h * 0.55f, glowPaint)

        val kw = 16f
        val kh = h * 0.36f
        knobRect.set(kx - kw, cy - kh, kx + kw, cy + kh)
        canvas.drawRoundRect(knobRect, 6f, 6f, knobPaint)
        canvas.drawLine(kx, cy - kh + 5f, kx, cy + kh - 5f, knobLine)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val padX = 28f
                val frac = ((event.x - padX) / (width - padX * 2f)).coerceIn(0f, 1f)
                progress = frac
                onGainChanged?.invoke(frac)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

// 5. Mechanical Noir Toggle Switch (Top-right module)
class NoirSwitchPillView(context: Context) : View(context) {
    var checked: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ridgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2f
    }
    private val r = RectF()
    private val tr = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        r.set(2f, 2f, w - 2f, h - 2f)
        trackPaint.color = if (checked) Color.parseColor("#2D1908") else Color.parseColor("#181C22")
        borderPaint.color = if (checked) Color.parseColor("#FF8A00") else Color.parseColor("#38414E")
        canvas.drawRoundRect(r, 12f, 12f, trackPaint)
        canvas.drawRoundRect(r, 12f, 12f, borderPaint)

        val tw = w * 0.52f
        val left = if (checked) w - tw - 5f else 5f
        tr.set(left, 5f, left + tw, h - 5f)
        thumbPaint.color = if (checked) Color.parseColor("#FF8A00") else Color.parseColor("#94A3B8")
        canvas.drawRoundRect(tr, 8f, 8f, thumbPaint)

        ridgePaint.color = if (checked) Color.parseColor("#4A2500") else Color.parseColor("#334155")
        val cx = tr.centerX()
        for (dy in listOf(-6f, 0f, 6f)) {
            canvas.drawLine(cx - 8f, tr.centerY() + dy, cx + 8f, tr.centerY() + dy, ridgePaint)
        }
    }
}

// ==================== MAIN ACTIVITY: K-2049 // AUDIO SPINNER ====================

class MainActivity : AppCompatActivity() {

    private var speechRecognizer: SpeechRecognizer? = null
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Modes: 0 = HUB (Terminal + Stations + Podcasts), 1 = STACJE FM, 2 = PODCASTY
    private var activeBottomTab = 1
    private var isListeningQuick = false
    private var openChannelPodcast: PodcastPreset? = null

    private lateinit var mainContentScroll: ScrollView
    private lateinit var mainDeckContainer: LinearLayout
    private lateinit var channelOverlayHost: FrameLayout

    private lateinit var headerFreqText: TextView
    private lateinit var speakerMuteBtn: TextView
    private lateinit var noirStatusSub: TextView
    private lateinit var noirSwitchView: NoirSwitchPillView

    private lateinit var terminalSectionWrap: LinearLayout
    private lateinit var vkStateLabel: TextView
    private lateinit var waveView: VoightKampffWaveView
    private lateinit var terminalPromptText: TextView
    private lateinit var commandEdit: EditText

    private lateinit var continueSectionWrap: LinearLayout
    private lateinit var radiosSectionWrap: LinearLayout
    private lateinit var podcastsSectionWrap: LinearLayout

    private lateinit var playBarBtn: TextView
    private lateinit var gainSlider: GainSliderView
    private lateinit var gainPctText: TextView

    private lateinit var navBtnTerminal: TextView
    private lateinit var navBtnRadios: TextView
    private lateinit var navBtnPodcasts: TextView

    // Active Podcast Channel Overlay references
    private var overlayScrubProgress: View? = null
    private var overlayTimeLabel: TextView? = null

    private val cardMap = mutableMapOf<String, LinearLayout>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#08090C")
        window.navigationBarColor = Color.parseColor("#08090C")

        RadioCommander.init(this)
        buildSpinner2049Screen()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (openChannelPodcast != null) {
                    closePodcastChannelAnimated()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        RadioCommander.onStateChanged = { refreshSpinnerUi() }
        RadioCommander.onProgressTick = { posMs, durMs -> updateLiveProgressUi(posMs, durMs) }
        refreshSpinnerUi()
        checkVoiceIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        checkVoiceIntent(intent)
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun roundedPanel(
        fillTop: String,
        fillBot: String,
        strokeHex: String,
        radiusDp: Int = 18,
        strokeDp: Float = 1.1f
    ): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Color.parseColor(fillTop), Color.parseColor(fillBot))
    ).apply {
        cornerRadius = dp(radiusDp).toFloat()
        setStroke((strokeDp * resources.displayMetrics.density).roundToInt().coerceAtLeast(1), Color.parseColor(strokeHex))
    }

    private fun ripplePanel(
        fillTop: String,
        fillBot: String,
        strokeHex: String,
        rippleHex: String = "#33FF8A00",
        radiusDp: Int = 18,
        strokeDp: Float = 1.1f
    ): RippleDrawable = RippleDrawable(
        ColorStateList.valueOf(Color.parseColor(rippleHex)),
        roundedPanel(fillTop, fillBot, strokeHex, radiusDp, strokeDp),
        null
    )

    private fun buildSpinner2049Screen() {
        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#08090C"))
        }

        // Background animated atmospheric rain + scanlines
        rootFrame.addView(
            K2049BackdropView(this),
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val screenVertical = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // ---------- 1. TOP COCKPIT HEADER (K-2049 // AUDIO SPINNER) ----------
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }

        val leftBrandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // Glowing orange LED pill
        val ledDot = View(this).apply {
            background = roundedPanel("#FF9E00", "#FF6D00", "#FFB74D", radiusDp = 8)
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(13)).apply { setMargins(0, 0, dp(8), 0) }
        }
        titleLine.addView(ledDot)

        titleLine.addView(TextView(this).apply {
            text = "K-2049 "
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.06f
        })
        titleLine.addView(TextView(this).apply {
            text = "// "
            setTextColor(Color.parseColor("#FF7A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        })
        titleLine.addView(TextView(this).apply {
            text = "AUDIO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        })
        leftBrandCol.addView(titleLine)

        leftBrandCol.addView(TextView(this).apply {
            text = "SPINNER"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(15), 0, 0, dp(4))
        })

        headerFreqText = TextView(this).apply {
            text = "OFF-WORLD LINK // LIVE  •  98.4 MHZ"
            setTextColor(Color.parseColor("#00DCEB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.10f
            setPadding(dp(2), 0, 0, 0)
        }
        leftBrandCol.addView(headerFreqText)
        topBar.addView(leftBrandCol)

        // Speaker TTS toggle icon button (middle-right just like screenshot)
        speakerMuteBtn = TextView(this).apply {
            text = "🔊"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = ripplePanel("#151920", "#0E1117", "#66FF8A00", radiusDp = 16)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(46)).apply { setMargins(dp(6), 0, dp(8), 0) }
            setOnClickListener {
                RadioCommander.ttsMuted = !RadioCommander.ttsMuted
                refreshSpinnerUi()
            }
        }
        topBar.addView(speakerMuteBtn)

        // Right-hand TRYB NOIR / BUDOWA switch module
        val noirBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(8), dp(10), dp(8))
            background = ripplePanel("#15181F", "#0D1015", "#77B85D00", radiusDp = 14)
            setOnClickListener { toggleBackgroundGuard() }
        }
        val noirTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(8), 0)
        }
        noirTextCol.addView(TextView(this).apply {
            text = "TRYB BUDOWA\n/ NOIR TŁO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            letterSpacing = 0.05f
        })
        noirStatusSub = TextView(this).apply {
            text = "WYŁ. • ZGAŚ EKRAN"
            setTextColor(Color.parseColor("#8A99AD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(2), 0, 0)
        }
        noirTextCol.addView(noirStatusSub)
        noirBox.addView(noirTextCol)

        noirSwitchView = NoirSwitchPillView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(24))
        }
        noirBox.addView(noirSwitchView)
        topBar.addView(noirBox)

        screenVertical.addView(topBar)

        // Thin divider line under header
        screenVertical.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#1D242E"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        })

        // ---------- 2. MIDDLE WORKSPACE (SCROLLABLE DECK + CHANNEL OVERLAY) ----------
        val middleFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        mainContentScroll = ScrollView(this).apply {
            isFillViewport = true
        }
        mainDeckContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(22))
        }

        // 2A. VOIGHT-KAMPFF // ANALIZATOR GŁOSU CARD
        terminalSectionWrap = buildVoightKampffCard()
        mainDeckContainer.addView(terminalSectionWrap)

        // 2B. CONTINUE LISTENING (RECENT PODCASTS WITH PROGRESS BAR)
        continueSectionWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        mainDeckContainer.addView(continueSectionWrap)

        // 2C. RADIO STATIONS 2-COLUMN GRID
        radiosSectionWrap = buildRadiosGridSection()
        mainDeckContainer.addView(radiosSectionWrap)

        // 2D. PODCAST CHANNELS 2-COLUMN GRID
        podcastsSectionWrap = buildPodcastsGridSection()
        mainDeckContainer.addView(podcastsSectionWrap)

        mainContentScroll.addView(mainDeckContainer)
        middleFrame.addView(mainContentScroll)

        // Animated Channel Drill-Down Overlay Host (for Astrofaza & all podcasts!)
        channelOverlayHost = FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        middleFrame.addView(channelOverlayHost)

        screenVertical.addView(middleFrame)

        // ---------- 3. STICKY BOTTOM CONTROL CONSOLE + 3 MODE TABS ----------
        screenVertical.addView(buildBottomDock())

        rootFrame.addView(screenVertical)
        setContentView(rootFrame)
    }

    private fun buildVoightKampffCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(15), dp(16), dp(16))
        background = roundedPanel("#14171E", "#0D1016", "#55B85D00", radiusDp = 18, strokeDp = 1.2f)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, 0, dp(16)) }

        val topHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topHeader.addView(TextView(context).apply {
            text = "VOIGHT-KAMPFF // ANALIZATOR GŁOSU"
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        vkStateLabel = TextView(context).apply {
            text = "STANDBY"
            setTextColor(Color.parseColor("#788596"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.08f
        }
        topHeader.addView(vkStateLabel)
        addView(topHeader)

        waveView = VoightKampffWaveView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(88)
            ).apply { setMargins(0, dp(12), 0, dp(12)) }
            setOnClickListener { startQuickVoiceCommand() }
        }
        addView(waveView)

        terminalPromptText = TextView(context).apply {
            text = "Terminal K-2049 gotowy. Wydaj polecenie głosowe np. „Włącz Radio Eska” lub „Astrofaza”."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(0f, 1.18f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(14))
        }
        addView(terminalPromptText)

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val mowBtn = TextView(context).apply {
            text = "🎙️  MÓW"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = ripplePanel("#29180B", "#1A1008", "#CCFF8A00", radiusDp = 12, strokeDp = 1.3f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, dp(10), 0) }
            setOnClickListener { startQuickVoiceCommand() }
        }
        inputRow.addView(mowBtn)

        commandEdit = EditText(context).apply {
            hint = "„Włącz polskie radio lub podcast...”"
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(14), dp(11), dp(12), dp(11))
            background = roundedPanel("#0A0D12", "#080A0E", "#77CBD5E1", radiusDp = 12, strokeDp = 1.0f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { v, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    val typed = v.text.toString().trim()
                    if (typed.isNotBlank()) {
                        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                        imm.hideSoftInputFromWindow(v.windowToken, 0)
                        RadioCommander.processVoiceCommand(typed)
                    }
                    true
                } else false
            }
        }
        inputRow.addView(commandEdit)
        addView(inputRow)
    }

    private fun buildRadiosGridSection(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(makeSpinnerSectionTitle("WSZYSTKIE STACJE FM // POLSKA"))

        Catalog.radios.chunked(2).forEach { pair ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 2f
            }
            pair.forEachIndexed { idx, radio ->
                val id = "R:${radio.name}"
                val card = makeMediaCard(
                    badgeView = BrandBadgeView(
                        context, radio.badgeStyle, radio.code, "FM",
                        radio.badgeBgHex, radio.badgeBgHex, radio.badgeFgHex
                    ),
                    title = radio.name,
                    sub = radio.subtitle,
                    subColorHex = radio.subtitleHex,
                    isLeft = idx == 0,
                    fullWidth = pair.size == 1
                ) { v ->
                    animateCardPress(v)
                    RadioCommander.playRadioPreset(radio)
                }
                cardMap[id] = card
                row.addView(card)
            }
            addView(row)
        }
    }

    private fun buildPodcastsGridSection(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(8), 0, 0)
        addView(makeSpinnerSectionTitle("PODCASTY // KOSMOS, NAUKA & ŚWIAT"))

        Catalog.podcasts.chunked(2).forEach { pair ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 2f
            }
            pair.forEachIndexed { idx, pod ->
                val id = "P:${pod.name}"
                val card = makeMediaCard(
                    badgeView = BrandBadgeView(
                        context, "BOX", pod.topLine, pod.botLine,
                        pod.badgeBgStart, pod.badgeBgEnd, pod.accentHex
                    ),
                    title = pod.name,
                    sub = pod.subtitle,
                    subColorHex = pod.accentHex,
                    isLeft = idx == 0,
                    fullWidth = pair.size == 1
                ) { v ->
                    animateCardPress(v)
                    openPodcastChannelAnimated(pod)
                }
                cardMap[id] = card
                row.addView(card)
            }
            addView(row)
        }
    }

    private fun rebuildContinueListeningSection() {
        continueSectionWrap.removeAllViews()
        val history = PodcastHistoryStore.getAll(this).take(3)
        if (history.isEmpty() || activeBottomTab == 1) {
            continueSectionWrap.visibility = View.GONE
            return
        }
        continueSectionWrap.visibility = View.VISIBLE
        continueSectionWrap.addView(makeSpinnerSectionTitle("OSTATNIO SŁUCHANE // DOKOŃCZ ODCINEK"))

        history.forEach { saved ->
            val pct = if (saved.durationMs > 0L) {
                ((saved.positionMs.toDouble() / saved.durationMs.toDouble()) * 100.0).roundToInt().coerceIn(2, 100)
            } else 18

            val minPos = (saved.positionMs / 60000L).coerceAtLeast(1L)
            val minDur = if (saved.durationMs > 0L) " / ${saved.durationMs / 60000L} MIN" else ""

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = ripplePanel("#141922", "#0D1118", "#55FF8A00", radiusDp = 16)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(4), 0, dp(6)) }
                setOnClickListener {
                    animateCardPress(this)
                    RadioCommander.resumeSavedPodcast(saved)
                }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this).apply {
                text = "▶ WZNÓW • ${saved.podcastName.uppercase(Locale("pl", "PL"))}"
                setTextColor(Color.parseColor(saved.accentHex))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                letterSpacing = 0.08f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            topRow.addView(TextView(this).apply {
                text = "${minPos} MIN$minDur ($pct%)"
                setTextColor(Color.parseColor("#FF8A00"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
            })
            card.addView(topRow)

            card.addView(TextView(this).apply {
                text = saved.episodeTitle
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, dp(8))
            })

            // Glowing progress bar
            val barTrack = FrameLayout(this).apply {
                background = roundedPanel("#202733", "#1A202B", "#00000000", radiusDp = 6)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6))
            }
            val barFill = View(this).apply {
                background = roundedPanel("#FF9E00", "#FF6D00", "#00000000", radiusDp = 6)
                layoutParams = FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT)
            }
            barTrack.post {
                val targetW = (barTrack.width * (pct / 100f)).roundToInt().coerceAtLeast(dp(8))
                barFill.layoutParams = FrameLayout.LayoutParams(targetW, FrameLayout.LayoutParams.MATCH_PARENT)
            }
            barTrack.addView(barFill)
            card.addView(barTrack)

            continueSectionWrap.addView(card)
        }
    }

    private fun makeSpinnerSectionTitle(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(2), dp(6), dp(4), dp(8))

        addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.16f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(View(context).apply {
            background = roundedPanel("#B85D00", "#804000", "#00000000", radiusDp = 6)
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7))
        })
    }

    private fun makeMediaCard(
        badgeView: View,
        title: String,
        sub: String,
        subColorHex: String,
        isLeft: Boolean,
        fullWidth: Boolean,
        onClick: (View) -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(11), dp(11), dp(11), dp(11))
        background = ripplePanel("#131820", "#0E1218", "#26303D", radiusDp = 18, strokeDp = 1.1f)
        layoutParams = LinearLayout.LayoutParams(
            0,
            dp(80),
            if (fullWidth) 2f else 1f
        ).apply {
            val l = if (isLeft || fullWidth) 0 else dp(5)
            val r = if (!isLeft || fullWidth) 0 else dp(5)
            setMargins(l, dp(5), r, dp(5))
        }

        badgeView.layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply {
            setMargins(0, 0, dp(11), 0)
        }
        addView(badgeView)

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        textCol.addView(TextView(context).apply {
            text = sub
            setTextColor(Color.parseColor(subColorHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.05f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        })
        addView(textCol)

        setOnClickListener { onClick(this) }
    }

    // ---------- ANIMATED PODCAST CHANNEL DRILL-DOWN (E.G. ASTROFAZA) ----------

    private fun openPodcastChannelAnimated(preset: PodcastPreset) {
        openChannelPodcast = preset
        channelOverlayHost.removeAllViews()
        channelOverlayHost.visibility = View.VISIBLE

        // Dim & zoom-back main deck for cinematic depth
        mainContentScroll.animate()
            .scaleX(0.93f)
            .scaleY(0.93f)
            .alpha(0.18f)
            .setDuration(260)
            .setInterpolator(DecelerateInterpolator())
            .start()

        val accent = Color.parseColor(preset.accentHex)

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = roundedPanel("#121720", "#0A0D13", preset.accentHex, radiusDp = 22, strokeDp = 1.4f)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply { setMargins(dp(10), dp(8), dp(10), dp(8)) }
            translationY = dp(90).toFloat()
            alpha = 0f
            scaleX = 0.96f
            scaleY = 0.96f
        }

        // Top bar inside channel view
        val topNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val backBtn = TextView(this).apply {
            text = "← WRÓĆ"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = ripplePanel("#1B222E", "#121720", "#455A64", radiusDp = 12)
            setOnClickListener { closePodcastChannelAnimated() }
        }
        topNav.addView(backBtn)

        topNav.addView(TextView(this).apply {
            text = "TERMINAL KANAŁU // RSS ARCHIVE"
            gravity = Gravity.END
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.10f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        sheet.addView(topNav)

        // Hero Channel Header
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedPanel("#171E2A", "#10151E", "#2E3A4B", radiusDp = 16)
        }
        heroRow.addView(
            BrandBadgeView(this, "BOX", preset.topLine, preset.botLine, preset.badgeBgStart, preset.badgeBgEnd, preset.accentHex).apply {
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { setMargins(0, 0, dp(14), 0) }
            }
        )
        val heroMeta = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        heroMeta.addView(TextView(this).apply {
            text = preset.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        })
        heroMeta.addView(TextView(this).apply {
            text = preset.subtitle
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(3), 0, dp(8))
        })

        val playLatestChip = TextView(this).apply {
            text = "▶ ODTWÓRZ NAJNOWSZY"
            setTextColor(Color.parseColor("#08090C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = ripplePanel(preset.accentHex, preset.accentHex, "#FFFFFF", radiusDp = 10)
            setOnClickListener { RadioCommander.playPodcastLatest(preset) }
        }
        heroMeta.addView(playLatestChip)
        heroRow.addView(heroMeta)
        sheet.addView(heroRow)

        // Podcast Transport Scrubber (-30s / Progress / +30s)
        val scrubBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedPanel("#10141C", "#0B0E14", "#263140", radiusDp = 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, dp(10)) }
        }
        val scrubTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val rewBtn = TextView(this).apply {
            text = "⏪ -30s"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = ripplePanel("#1B222E", "#131822", "#374151", radiusDp = 8)
            setOnClickListener { RadioCommander.seekRelativeMs(-30000L) }
        }
        scrubTop.addView(rewBtn)

        overlayTimeLabel = TextView(this).apply {
            text = "SUWAK ODCINKA • DOTKNIJ PASKA ABY PRZEWINĄĆ"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        scrubTop.addView(overlayTimeLabel)

        val ffBtn = TextView(this).apply {
            text = "+30s ⏩"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = ripplePanel("#1B222E", "#131822", "#374151", radiusDp = 8)
            setOnClickListener { RadioCommander.seekRelativeMs(30000L) }
        }
        scrubTop.addView(ffBtn)
        scrubBox.addView(scrubTop)

        val scrubTrack = FrameLayout(this).apply {
            background = roundedPanel("#222936", "#1A202C", "#00000000", radiusDp = 6)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)).apply {
                setMargins(0, dp(8), 0, 0)
            }
            @SuppressLint("ClickableViewAccessibility")
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_DOWN || ev.action == MotionEvent.ACTION_MOVE) {
                    val f = (ev.x / v.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    RadioCommander.seekToFraction(f)
                    true
                } else false
            }
        }
        overlayScrubProgress = View(this).apply {
            background = roundedPanel("#FF9E00", "#FF6D00", "#00000000", radiusDp = 6)
            layoutParams = FrameLayout.LayoutParams(dp(4), FrameLayout.LayoutParams.MATCH_PARENT)
        }
        scrubTrack.addView(overlayScrubProgress)
        scrubBox.addView(scrubTrack)
        sheet.addView(scrubBox)

        // Episodes Scroll List
        val epScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val epList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val loadingLabel = TextView(this).apply {
            text = "⏳ Skanowanie satelitarnego kanału RSS (${preset.name})..."
            setTextColor(Color.parseColor("#00DCEB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(24), dp(8), dp(24))
        }
        epList.addView(loadingLabel)
        epScroll.addView(epList)
        sheet.addView(epScroll)

        channelOverlayHost.addView(sheet)

        // Animate channel portal entry
        sheet.animate()
            .translationY(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(300)
            .setInterpolator(DecelerateInterpolator())
            .start()

        // Load episodes & cascade-animate each episode row
        uiScope.launch {
            val episodes = RadioCommander.fetchPodcastEpisodesList(preset)
            if (openChannelPodcast != preset) return@launch
            epList.removeAllViews()

            if (episodes.isEmpty()) {
                epList.addView(TextView(this@MainActivity).apply {
                    text = "⚠️ Nie udało się pobrać listy odcinków RSS. Sprawdź połączenie z siecią."
                    setTextColor(Color.parseColor("#FF6D00"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(dp(10), dp(20), dp(10), dp(20))
                })
                return@launch
            }

            episodes.forEachIndexed { index, ep ->
                val saved = PodcastHistoryStore.getForUrl(this@MainActivity, ep.audioUrl)
                val row = buildEpisodeRow(preset, index, ep, saved)
                row.alpha = 0f
                row.translationX = dp(36).toFloat()
                epList.addView(row)
                row.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setStartDelay((index.coerceAtMost(10) * 38).toLong())
                    .setDuration(240)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }
    }

    private fun buildEpisodeRow(
        preset: PodcastPreset,
        index: Int,
        ep: EpisodeItem,
        saved: SavedProgress?
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(13), dp(12), dp(13), dp(12))
        val hasProgress = saved != null && saved.positionMs > 5000L
        val borderCol = if (hasProgress) "#88FF8A00" else "#242E3D"
        background = ripplePanel("#151B26", "#0F131C", borderCol, radiusDp = 15)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(4), 0, dp(5)) }

        val metaLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val epBadge = if (index == 0) "● PREMIERA // #01" else "ODCINEK // #${(index + 1).toString().padStart(2, '0')}"
        metaLine.addView(TextView(context).apply {
            text = epBadge
            setTextColor(Color.parseColor(if (index == 0) "#FF8A00" else preset.accentHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        val rightInfo = buildString {
            append(ep.pubDate)
            if (ep.durationLabel.isNotBlank()) append(" • ${ep.durationLabel}")
        }
        metaLine.addView(TextView(context).apply {
            text = rightInfo
            setTextColor(Color.parseColor("#788596"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
        })
        addView(metaLine)

        addView(TextView(context).apply {
            text = ep.title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(5), 0, if (hasProgress) dp(8) else 0)
        })

        if (hasProgress && saved != null) {
            val pct = if (saved.durationMs > 0L) {
                ((saved.positionMs.toDouble() / saved.durationMs.toDouble()) * 100.0).roundToInt().coerceIn(3, 100)
            } else 25
            val minSaved = (saved.positionMs / 60000L).coerceAtLeast(1L)

            addView(TextView(context).apply {
                text = "↺ DOKOŃCZ OD ${minSaved} MIN ($pct%)"
                setTextColor(Color.parseColor("#FF8A00"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setPadding(0, 0, 0, dp(5))
            })

            val pTrack = FrameLayout(context).apply {
                background = roundedPanel("#222A38", "#1B222E", "#00000000", radiusDp = 4)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(5))
            }
            val pFill = View(context).apply {
                background = roundedPanel("#FF9E00", "#FF6D00", "#00000000", radiusDp = 4)
                layoutParams = FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT)
            }
            pTrack.post {
                val w = (pTrack.width * (pct / 100f)).roundToInt().coerceAtLeast(dp(8))
                pFill.layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.MATCH_PARENT)
            }
            pTrack.addView(pFill)
            addView(pTrack)
        }

        setOnClickListener {
            animateCardPress(this)
            RadioCommander.playPodcastEpisode(preset, ep, autoResume = true)
        }
    }

    private fun closePodcastChannelAnimated() {
        val child = channelOverlayHost.getChildAt(0)
        openChannelPodcast = null
        overlayScrubProgress = null
        overlayTimeLabel = null

        mainContentScroll.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(240)
            .start()

        rebuildContinueListeningSection()

        if (child != null) {
            child.animate()
                .translationY(dp(90).toFloat())
                .alpha(0f)
                .scaleX(0.95f)
                .scaleY(0.95f)
                .setDuration(220)
                .withEndAction {
                    channelOverlayHost.removeAllViews()
                    channelOverlayHost.visibility = View.GONE
                }
                .start()
        } else {
            channelOverlayHost.visibility = View.GONE
        }
    }

    // ---------- STICKY BOTTOM PLAYER BAR + 3 MODE TABS (EXACT SCREENSHOT MATCH) ----------

    private fun buildBottomDock(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(8), dp(14), dp(14))
        setBackgroundColor(Color.parseColor("#0A0C10"))

        // Upper Control Console: [ ► PLAY ]   GAIN ——|—— 78%   [ ⌂ HUB ]
        val playerConsole = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = roundedPanel("#15181F", "#0E1117", "#66B85D00", radiusDp = 16, strokeDp = 1.1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(10)) }
        }

        playBarBtn = TextView(context).apply {
            text = "▶  PLAY"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = ripplePanel("#3A200C", "#241307", "#DDFF8A00", radiusDp = 11, strokeDp = 1.3f)
            setOnClickListener { RadioCommander.togglePlayPause() }
        }
        playerConsole.addView(playBarBtn)

        playerConsole.addView(TextView(context).apply {
            text = "GAIN"
            setTextColor(Color.parseColor("#788596"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), 0, dp(2), 0)
        })

        gainSlider = GainSliderView(context).apply {
            progress = RadioCommander.userGain
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
            onGainChanged = { g ->
                RadioCommander.setGain(g)
                gainPctText.text = "${(g * 100).roundToInt()}%"
            }
        }
        playerConsole.addView(gainSlider)

        gainPctText = TextView(context).apply {
            text = "${(RadioCommander.userGain * 100).roundToInt()}%"
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(2), 0, dp(8), 0)
        }
        playerConsole.addView(gainPctText)

        val hubBtn = TextView(context).apply {
            text = "⌂ HUB"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = ripplePanel("#1B2029", "#12161D", "#3B4656", radiusDp = 10)
            setOnClickListener {
                if (openChannelPodcast != null) closePodcastChannelAnimated()
                switchBottomModeAnimated(0, showAllHub = true)
            }
        }
        playerConsole.addView(hubBtn)
        addView(playerConsole)

        // Lower 3-Pill Mode Navigation: [ TERMINAL AI ]  [ STACJE FM ]  [ PODCASTY ]
        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }

        navBtnTerminal = makeBottomNavPill("TERMINAL AI", 0) {
            if (openChannelPodcast != null) closePodcastChannelAnimated()
            switchBottomModeAnimated(0, showAllHub = false)
        }
        navBtnRadios = makeBottomNavPill("STACJE FM", 1) {
            if (openChannelPodcast != null) closePodcastChannelAnimated()
            switchBottomModeAnimated(1, showAllHub = false)
        }
        navBtnPodcasts = makeBottomNavPill("PODCASTY", 2) {
            if (openChannelPodcast != null) closePodcastChannelAnimated()
            switchBottomModeAnimated(2, showAllHub = false)
        }

        navRow.addView(navBtnTerminal)
        navRow.addView(navBtnRadios)
        navRow.addView(navBtnPodcasts)
        addView(navRow)
    }

    private fun makeBottomNavPill(title: String, pos: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = title
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        letterSpacing = 0.06f
        setPadding(dp(6), dp(12), dp(6), dp(12))
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            val l = if (pos == 0) 0 else dp(4)
            val r = if (pos == 2) 0 else dp(4)
            setMargins(l, 0, r, 0)
        }
        setOnClickListener { onClick() }
    }

    private fun switchBottomModeAnimated(tabIndex: Int, showAllHub: Boolean) {
        activeBottomTab = tabIndex
        mainDeckContainer.animate()
            .alpha(0f)
            .translationY(dp(16).toFloat())
            .setDuration(130)
            .withEndAction {
                if (showAllHub) {
                    terminalSectionWrap.visibility = View.VISIBLE
                    radiosSectionWrap.visibility = View.VISIBLE
                    podcastsSectionWrap.visibility = View.VISIBLE
                } else {
                    when (tabIndex) {
                        0 -> {
                            terminalSectionWrap.visibility = View.VISIBLE
                            radiosSectionWrap.visibility = View.VISIBLE
                            podcastsSectionWrap.visibility = View.VISIBLE
                        }
                        1 -> {
                            terminalSectionWrap.visibility = View.VISIBLE
                            radiosSectionWrap.visibility = View.VISIBLE
                            podcastsSectionWrap.visibility = View.GONE
                        }
                        2 -> {
                            terminalSectionWrap.visibility = View.VISIBLE
                            radiosSectionWrap.visibility = View.GONE
                            podcastsSectionWrap.visibility = View.VISIBLE
                        }
                    }
                }
                rebuildContinueListeningSection()
                refreshBottomNavPills()
                mainContentScroll.smoothScrollTo(0, 0)

                mainDeckContainer.translationY = dp(-14).toFloat()
                mainDeckContainer.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(240)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
            .start()
    }

    private fun refreshBottomNavPills() {
        val pills = listOf(navBtnTerminal, navBtnRadios, navBtnPodcasts)
        pills.forEachIndexed { idx, tv ->
            val selected = idx == activeBottomTab
            if (selected) {
                tv.setTextColor(Color.WHITE)
                tv.background = ripplePanel("#2C190A", "#1C1007", "#EEFF8A00", radiusDp = 12, strokeDp = 1.4f)
            } else {
                tv.setTextColor(Color.parseColor("#8A99AD"))
                tv.background = ripplePanel("#12161D", "#0D1016", "#252E3A", radiusDp = 12, strokeDp = 1.0f)
            }
        }
    }

    private fun animateCardPress(v: View) {
        v.animate()
            .scaleX(0.95f)
            .scaleY(0.95f)
            .setDuration(80)
            .withEndAction {
                v.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setInterpolator(OvershootInterpolator(2.0f))
                    .setDuration(180)
                    .start()
            }
            .start()
    }

    private fun updateLiveProgressUi(posMs: Long, durMs: Long) {
        val bar = overlayScrubProgress
        val lbl = overlayTimeLabel
        if (bar != null && lbl != null && RadioCommander.isCurrentPodcastPlaying() && durMs > 0L) {
            val parentW = (bar.parent as? View)?.width ?: 0
            if (parentW > 0) {
                val frac = (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f)
                bar.layoutParams = FrameLayout.LayoutParams(
                    (parentW * frac).roundToInt().coerceAtLeast(dp(6)),
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val pMin = posMs / 60000L
            val pSec = (posMs / 1000L) % 60L
            val dMin = durMs / 60000L
            lbl.text = String.format(Locale.US, "CZAS ODCINKA: %02d:%02d / %d MIN", pMin, pSec, dMin)
        }
    }

    private fun refreshSpinnerUi() {
        headerFreqText.text = "OFF-WORLD LINK // LIVE  •  ${RadioCommander.frequencyTag}"
        speakerMuteBtn.text = if (RadioCommander.ttsMuted) "🔇" else "🔊"

        noirSwitchView.checked = RadioCommander.guardEnabled
        noirStatusSub.text = RadioCommander.guardStatusText
        noirStatusSub.setTextColor(
            Color.parseColor(if (RadioCommander.guardEnabled) "#FF8A00" else "#8A99AD")
        )

        waveView.activeAudio = RadioCommander.isPlaying
        waveView.listeningVoice = isListeningQuick || RadioCommander.guardEnabled

        vkStateLabel.text = when {
            isListeningQuick -> "NASŁUCH..."
            RadioCommander.isPlaying -> "TRANSMISJA"
            RadioCommander.guardEnabled -> "NOIR CZUWA"
            else -> "STANDBY"
        }
        vkStateLabel.setTextColor(
            Color.parseColor(if (RadioCommander.isPlaying || isListeningQuick) "#00DCEB" else "#788596")
        )

        terminalPromptText.text = "${RadioCommander.channelTitle} — ${RadioCommander.statusDetail}"
        playBarBtn.text = if (RadioCommander.isPlaying) "⏸  PAUZA" else "▶  PLAY"

        // Highlight currently active station / podcast card
        cardMap.forEach { (id, card) ->
            val selected = id == RadioCommander.activeId
            card.background = if (selected) {
                ripplePanel("#1D2330", "#131722", "#EEFF8A00", radiusDp = 18, strokeDp = 1.6f)
            } else {
                ripplePanel("#131820", "#0E1218", "#26303D", radiusDp = 18, strokeDp = 1.1f)
            }
        }

        rebuildContinueListeningSection()
        refreshBottomNavPills()
    }

    // ---------- VOICE PERMISSIONS & COMMAND TRIGGERS ----------

    private fun toggleBackgroundGuard() {
        if (RadioCommander.guardEnabled) {
            stopService(Intent(this, VoiceGuardService::class.java))
            return
        }
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed.add("android.permission.POST_NOTIFICATIONS")
        val missing = needed.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 202)
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, VoiceGuardService::class.java))
    }

    private fun startQuickVoiceCommand() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            return
        }
        isListeningQuick = true
        RadioCommander.setAudioDucked(true)
        refreshSpinnerUi()

        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    RadioCommander.statusDetail = "🎙️ Mów teraz (np. „Astrofaza”, „Radio Eska”, „Dokończ”)..."
                    RadioCommander.notifyUi()
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    isListeningQuick = false
                    RadioCommander.setAudioDucked(false)
                    RadioCommander.statusDetail = "Brak rozpoznania mowy (kod $error). Powtórz lub wpisz w polu."
                    RadioCommander.notifyUi()
                }
                override fun onResults(results: Bundle?) {
                    isListeningQuick = false
                    RadioCommander.setAudioDucked(false)
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (spoken.isNotBlank()) {
                        commandEdit.setText("„$spoken”")
                        RadioCommander.processVoiceCommand(spoken)
                    } else {
                        RadioCommander.notifyUi()
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val recIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        speechRecognizer?.startListening(recIntent)
    }

    override fun onRequestPermissionsResult(reqCode: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(reqCode, perms, res)
        val audioOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (reqCode == 101 && audioOk) startQuickVoiceCommand()
        if (reqCode == 202 && audioOk) {
            ContextCompat.startForegroundService(this, Intent(this, VoiceGuardService::class.java))
        }
    }

    private fun checkVoiceIntent(intent: Intent?) {
        if (intent?.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            val query = intent.getStringExtra(SearchManager.QUERY).orEmpty()
            if (query.isNotBlank()) {
                RadioCommander.processVoiceCommand(query)
            } else {
                RadioCommander.playRadioPreset(Catalog.radios[0])
            }
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        if (RadioCommander.onStateChanged != null) RadioCommander.onStateChanged = null
        if (RadioCommander.onProgressTick != null) RadioCommander.onProgressTick = null
        speechRecognizer?.destroy()
        super.onDestroy()
    }
}
