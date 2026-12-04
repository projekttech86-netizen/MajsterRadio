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
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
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
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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
import kotlin.math.cos
import kotlin.math.sin

data class RadioPreset(
    val name: String,
    val code: String,
    val searchQuery: String,
    val keywords: List<String>,
    val fallbackUrls: List<String>
)

data class PodcastPreset(
    val name: String,
    val code: String,
    val searchQuery: String,
    val keywords: List<String>,
    val appleId: String? = null
)

object Catalog {
    val radios = listOf(
        RadioPreset(
            "Plus Warszawa",
            "PLUS",
            "Radio Plus Warszawa",
            listOf("plus warszawa", "radio plus", "plusa"),
            listOf("https://pl02.cdn.eurozet.pl/plu-waw.mp3")
        ),
        RadioPreset(
            "Złote Przeboje",
            "ZŁOTE",
            "Zlote Przeboje",
            listOf("zlote przeboje", "zlotych przebojow", "zlote"),
            emptyList()
        ),
        RadioPreset(
            "Radio Kolor",
            "KOLOR",
            "Radio Kolor",
            listOf("kolor"),
            listOf(
                "https://stream.rcs.revma.com/nrfscb49xd3vv",
                "https://stream.rcs.revma.com/zbq79057xd3vv"
            )
        ),
        RadioPreset(
            "Radio Eska",
            "ESKA",
            "Eska Warszawa",
            listOf("eska", "eske", "eski"),
            listOf("https://ic1.smcdn.pl/2380-1.mp3")
        ),
        RadioPreset(
            "Radio ZET",
            "ZET",
            "Radio ZET",
            listOf("radio zet", "zetka", "zetke"),
            listOf("https://zt01.cdn.eurozet.pl/zet-net.mp3")
        ),
        RadioPreset(
            "Radio FaMa",
            "FAMA",
            "Radio Fama",
            listOf("fama", "fame"),
            listOf("http://stream2.nadaje.com:8076/;")
        ),
        RadioPreset(
            "VOX FM",
            "VOX",
            "VOX FM",
            listOf("vox", "woks"),
            listOf("https://ic1.smcdn.pl/3990-1.mp3")
        )
    )

    val podcasts = listOf(
        PodcastPreset("Przemek Górczyk", "PG", "Przemek Górczyk Podcast", listOf("gorczyk", "przemek")),
        PodcastPreset("Radio Naukowe", "RN", "Radio Naukowe", listOf("radio naukowe", "naukowe")),
        PodcastPreset("Nauka. To Lubię", "NTL", "Nauka. To Lubię", listOf("nauka to lubie", "rozek")),
        PodcastPreset(
            "Szewko • Na Wschód",
            "WSZ",
            "Na Wschód od Bliskiego Wschodu",
            listOf("szewko", "na wschod", "bliskiego wschodu")
        ),
        PodcastPreset("Wojciech Cejrowski", "WC", "Wojciech Cejrowski", listOf("cejrowski", "dziki zachod")),
        PodcastPreset("SCE TV • Woźniak", "SCE", "Tomasz Woźniak longevity", listOf("sce", "wozniak", "oszukaj czas")),
        PodcastPreset("Cyprian Majcher", "CM", "Cyprian Majcher", listOf("cyprian", "majcher"), appleId = "1347731235")
    )
}

object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    fun getCoverBytes(key: String, badge: String, tag: String, accentHex: String): ByteArray {
        cache[key]?.let { return it }
        val size = 320
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val accent = Color.parseColor(accentHex)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                intArrayOf(Color.parseColor("#0B0C12"), Color.parseColor("#1A1118"), Color.parseColor("#07080D")),
                null,
                Shader.TileMode.CLAMP
            )
        }
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                size * 0.5f, size * 0.5f, size * 0.52f,
                intArrayOf(
                    Color.argb(95, Color.red(accent), Color.green(accent), Color.blue(accent)),
                    Color.TRANSPARENT
                ),
                null,
                Shader.TileMode.CLAMP
            )
        }
        c.drawCircle(size * 0.5f, size * 0.5f, size * 0.5f, glowPaint)

        val scanPaint = Paint().apply {
            color = Color.argb(24, 255, 255, 255)
            strokeWidth = 2f
        }
        var y = 8f
        while (y < size) {
            c.drawLine(0f, y, size.toFloat(), y, scanPaint)
            y += 10f
        }

        val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = accent
        }
        val m = 22f
        val cut = 38f
        val path = Path().apply {
            moveTo(m + cut, m)
            lineTo(size - m, m)
            lineTo(size - m, size - m - cut)
            lineTo(size - m - cut, size - m)
            lineTo(m, size - m)
            lineTo(m, m + cut)
            close()
        }
        c.drawPath(path, framePaint)

        val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            textAlign = Paint.Align.CENTER
            typeface = Typeface.MONOSPACE
            textSize = 26f
            isFakeBoldText = true
            letterSpacing = 0.18f
        }
        c.drawText(tag, size * 0.5f, 82f, tagPaint)

        val codePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = if (badge.length > 4) 56f else 72f
            letterSpacing = 0.06f
        }
        c.drawText(badge, size * 0.5f, 188f, codePaint)

        val subLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            strokeWidth = 4f
        }
        c.drawLine(size * 0.28f, 224f, size * 0.72f, 224f, subLinePaint)

        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
        bmp.recycle()
        val bytes = out.toByteArray()
        cache[key] = bytes
        return bytes
    }

    fun buildRadioBrowseItem(index: Int, preset: RadioPreset): MediaItem {
        val art = getCoverBytes("R_$index", preset.code, "LIVE FM", "#FF8C00")
        val meta = MediaMetadata.Builder()
            .setTitle(preset.name)
            .setSubtitle("Stacja radiowa na żywo")
            .setArtist("Pasmo FM • Polska")
            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .build()
        return MediaItem.Builder()
            .setMediaId("AutoR:$index")
            .setMediaMetadata(meta)
            .build()
    }

    fun buildPodcastBrowseItem(index: Int, preset: PodcastPreset): MediaItem {
        val art = getCoverBytes("P_$index", preset.code, "AUTO RSS", "#FF2A85")
        val meta = MediaMetadata.Builder()
            .setTitle(preset.name)
            .setSubtitle("Najnowszy odcinek z kanału RSS")
            .setArtist("Podcast • Automatyczny wybór")
            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .build()
        return MediaItem.Builder()
            .setMediaId("AutoP:$index")
            .setMediaMetadata(meta)
            .build()
    }
}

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

    var activeId: String = ""
    var channelTitle: String = "SPINNER // GOTOWY"
    var statusDetail: String = "Wybierz kanał lub wydaj polecenie głosowe"
    var isPlaying: Boolean = false
    var guardEnabled: Boolean = false
    var guardStatusText: String = "Nieaktywny • Dotknij, aby włączyć nasłuch przy czarnym ekranie"
    var onStateChanged: (() -> Unit)? = null
    var onChannelSwitched: (() -> Unit)? = null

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
            controller?.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                    notifyUi()
                }

                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    val t = mediaMetadata.title?.toString().orEmpty()
                    if (t.isNotBlank()) {
                        channelTitle = t.uppercase(Locale("pl", "PL"))
                        val sub = mediaMetadata.artist?.toString().orEmpty()
                        if (sub.isNotBlank()) statusDetail = sub
                        notifyUi()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (backupStreams.isNotEmpty()) {
                        val next = backupStreams.removeAt(0)
                        statusDetail = "Przełączanie na zapasowy przekaźnik..."
                        notifyUi()
                        startStream(next.first, next.second, "STRUMIEŃ ZAPASOWY • ONLINE", next.third)
                    } else {
                        statusDetail = "Utracono sygnał (${error.errorCodeName})"
                        notifyUi()
                        speak("Błąd połączenia ze strumieniem")
                    }
                }
            })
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

    private fun notifyScanBeam() {
        mainHandler.post { onChannelSwitched?.invoke() }
    }

    fun updateGuardState(enabled: Boolean, message: String) {
        guardEnabled = enabled
        guardStatusText = message
        notifyUi()
    }

    fun setAudioDucked(ducked: Boolean) {
        mainHandler.post {
            controller?.volume = if (ducked) 0.14f else 1.0f
        }
    }

    fun speak(message: String) {
        if (ttsReady) {
            mainHandler.post {
                tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "majster_blade_tts")
            }
        }
    }

    fun togglePlayPause() {
        val c = controller ?: return
        if (c.isPlaying) {
            c.pause()
            statusDetail = "Transmisja wstrzymana"
        } else if (c.mediaItemCount > 0) {
            c.play()
            statusDetail = "Transmisja aktywna"
        } else {
            playRadioPreset(Catalog.radios.get(3))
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
        statusDetail = "Rozkaz głosowy: \"$rawCommand\""
        notifyUi()

        if (cmd.contains("stop") || cmd.contains("zatrzymaj") || cmd.contains("pauza") || cmd.contains("cisza")) {
            backupStreams.clear()
            controller?.pause()
            speak("Zatrzymano")
            statusDetail = "Wstrzymano poleceniem głosowym"
            notifyUi()
            return
        }

        if (cmd == "graj" || cmd == "start" || cmd.contains("wznow")) {
            controller?.play()
            statusDetail = "Wznowiono poleceniem głosowym"
            notifyUi()
            return
        }

        val matchedPodcast = Catalog.podcasts.firstOrNull { p -> p.keywords.any { cmd.contains(it) } }
        if (matchedPodcast != null) {
            playPodcastPreset(matchedPodcast)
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
                playPodcastPreset(PodcastPreset(cleanQuery, "POD", cleanQuery, emptyList()))
            }
        } else {
            val cleanStation = rawCommand
                .replace(Regex("(?i)(majster|przelacz|przełącz|radio|wlacz|włącz)"), "")
                .trim()
            if (cleanStation.length >= 3) {
                playRadioPreset(RadioPreset(cleanStation, "FM", cleanStation, emptyList(), emptyList()))
            }
        }
    }

    fun playRadioPreset(preset: RadioPreset) {
        activeId = "R:${preset.name}"
        channelTitle = preset.name.uppercase(Locale("pl", "PL"))
        statusDetail = "Strojenie przekaźnika FM LIVE..."
        notifyUi()
        notifyScanBeam()
        speak("Włączam ${preset.name}")

        scope.launch {
            val apiUrls = withContext(Dispatchers.IO) { fetchRadioBrowserUrls(preset.searchQuery) }
            val allUrls = (preset.fallbackUrls + apiUrls).distinct()
            if (allUrls.isEmpty()) {
                statusDetail = "Brak sygnału dla ${preset.name}"
                notifyUi()
                speak("Nie znaleziono stacji ${preset.name}")
                return@launch
            }
            val art = CarArtGenerator.getCoverBytes("R_${preset.code}", preset.code, "LIVE FM", "#FF8C00")
            backupStreams.clear()
            allUrls.drop(1).forEach { backupStreams.add(Triple(preset.name, it, art)) }
            delay(800)
            startStream(preset.name, allUrls.first(), "PASMO FM • NA ŻYWO", art)
        }
    }

    fun playPodcastPreset(preset: PodcastPreset) {
        activeId = "P:${preset.name}"
        channelTitle = preset.name.uppercase(Locale("pl", "PL"))
        statusDetail = "Skanowanie najnowszego odcinka RSS..."
        notifyUi()
        notifyScanBeam()
        speak("Szukam nowego odcinka ${preset.name}")

        scope.launch {
            val episode = withContext(Dispatchers.IO) { fetchLatestPodcastEpisode(preset) }
            if (episode == null) {
                statusDetail = "Brak odpowiedzi RSS dla ${preset.name}"
                notifyUi()
                speak("Nie znaleziono odcinka ${preset.name}")
                return@launch
            }
            val art = CarArtGenerator.getCoverBytes("P_${preset.code}", preset.code, "AUTO RSS", "#FF2A85")
            backupStreams.clear()
            delay(800)
            startStream(preset.name, episode.second, episode.first, art)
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
            val matchedPod = Catalog.podcasts.firstOrNull { p -> p.keywords.any { cmd.contains(it) } }
            if (matchedPod != null) return@withContext resolvePodcastToMediaItem(matchedPod)

            val matchedRad = Catalog.radios.firstOrNull { r -> r.keywords.any { cmd.contains(it) } }
            if (matchedRad != null) return@withContext resolveRadioToMediaItem(matchedRad)

            if (cmd.contains("podcast") || cmd.contains("odcinek")) {
                val clean = voiceQuery.replace(Regex("(?i)(podcast|odcinek|nowy|wlacz|włącz)"), "").trim()
                return@withContext resolvePodcastToMediaItem(PodcastPreset(clean, "POD", clean, emptyList()))
            } else {
                val clean = voiceQuery.replace(Regex("(?i)(radio|wlacz|włącz)"), "").trim()
                return@withContext resolveRadioToMediaItem(RadioPreset(clean, "FM", clean, emptyList(), emptyList()))
            }
        }

        return@withContext resolveRadioToMediaItem(Catalog.radios.get(3))
    }

    private fun resolveRadioToMediaItem(preset: RadioPreset): MediaItem? {
        val urls = (preset.fallbackUrls + fetchRadioBrowserUrls(preset.searchQuery)).distinct()
        val bestUrl = urls.firstOrNull() ?: return null
        val art = CarArtGenerator.getCoverBytes("R_${preset.code}", preset.code, "LIVE FM", "#FF8C00")
        activeId = "R:${preset.name}"
        channelTitle = preset.name.uppercase(Locale("pl", "PL"))
        statusDetail = "ANDROID AUTO • PASMO FM"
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
                    .setArtist("Pasmo FM • Na żywo")
                    .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .build()
            )
            .build()
    }

    private fun resolvePodcastToMediaItem(preset: PodcastPreset): MediaItem? {
        val ep = fetchLatestPodcastEpisode(preset) ?: return null
        val art = CarArtGenerator.getCoverBytes("P_${preset.code}", preset.code, "AUTO RSS", "#FF2A85")
        activeId = "P:${preset.name}"
        channelTitle = preset.name.uppercase(Locale("pl", "PL"))
        statusDetail = ep.first
        backupStreams.clear()
        notifyUi()

        return MediaItem.Builder()
            .setMediaId("P:${preset.name}")
            .setUri(ep.second)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse(ep.second)).build())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(preset.name)
                    .setArtist(ep.first)
                    .setSubtitle(ep.first)
                    .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .build()
            )
            .build()
    }

    private fun startStream(title: String, streamUrl: String, subtitle: String, artBytes: ByteArray?) {
        channelTitle = title.uppercase(Locale("pl", "PL"))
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
            volume = 1.0f
            setMediaItem(item)
            prepare()
            play()
        }
    }

    fun openStreamWithRedirects(urlStr: String): InputStream {
        var currentUrl = urlStr
        for (step in 0 until 5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 12000
                readTimeout = 12000
                setRequestProperty("User-Agent", "MajsterRadio/3.0")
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

    fun fetchLatestPodcastEpisode(preset: PodcastPreset): Pair<String, String>? {
        try {
            val itunesUrl = if (preset.appleId != null) {
                "https://itunes.apple.com/lookup?id=${preset.appleId}"
            } else {
                val encoded = URLEncoder.encode(preset.searchQuery, "UTF-8")
                "https://itunes.apple.com/search?media=podcast&country=PL&limit=3&term=$encoded"
            }
            val json = JSONObject(openStreamWithRedirects(itunesUrl).bufferedReader().use { it.readText() })
            val results = json.optJSONArray("results") ?: return null
            if (results.length() == 0) return null

            var feedUrl = ""
            for (i in 0 until results.length()) {
                val candidate = results.getJSONObject(i).optString("feedUrl").trim()
                if (candidate.startsWith("http")) {
                    feedUrl = candidate
                    break
                }
            }
            if (feedUrl.isBlank()) return null

            openStreamWithRedirects(feedUrl).use { rssStream ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(rssStream, null)

                var inItem = false
                var epTitle = ""
                var audioUrl = ""
                var event = parser.eventType

                while (event != XmlPullParser.END_DOCUMENT) {
                    val tag = parser.name.orEmpty()
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            if (tag.equals("item", ignoreCase = true)) {
                                inItem = true
                                epTitle = ""
                                audioUrl = ""
                            } else if (inItem && tag.equals("title", ignoreCase = true)) {
                                epTitle = parser.nextText().trim()
                            } else if (inItem && tag.equals("enclosure", ignoreCase = true)) {
                                val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                if (u.startsWith("http")) audioUrl = u
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (inItem && tag.equals("item", ignoreCase = true)) {
                                if (audioUrl.isNotBlank()) {
                                    return Pair(epTitle.ifBlank { "Najnowszy odcinek" }, audioUrl)
                                }
                                inItem = false
                            }
                        }
                    }
                    event = parser.next()
                }
            }
        } catch (_: Exception) {}
        return null
    }
}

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
                        .setTitle("MajsterRadio 2049")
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
                    buildCategoryTab(
                        id = "TAB_RADIOS",
                        title = "Stacje Radiowe",
                        subtitle = "Polskie stacje FM na żywo",
                        playableStyle = 2,
                        badge = "FM",
                        accent = "#FF8C00"
                    ),
                    buildCategoryTab(
                        id = "TAB_PODCASTS",
                        title = "Podcasty",
                        subtitle = "Najnowsze odcinki RSS",
                        playableStyle = 1,
                        badge = "RSS",
                        accent = "#FF2A85"
                    )
                )
                "TAB_RADIOS" -> Catalog.radios.mapIndexed { i, r ->
                    CarArtGenerator.buildRadioBrowseItem(i, r)
                }
                "TAB_PODCASTS" -> Catalog.podcasts.mapIndexed { i, p ->
                    CarArtGenerator.buildPodcastBrowseItem(i, p)
                }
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

    private fun buildCategoryTab(
        id: String,
        title: String,
        subtitle: String,
        playableStyle: Int,
        badge: String,
        accent: String
    ): MediaItem {
        val extras = Bundle().apply {
            putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", playableStyle)
        }
        val art = CarArtGenerator.getCoverBytes("TAB_$id", badge, "DECK", accent)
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
            .setUserAgent("MajsterRadio/3.0")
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
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, player, libraryCallback)
            .setSessionActivity(openAppIntent)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaLibrarySession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaLibrarySession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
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
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            RadioCommander.updateGuardState(false, "Brak uprawnień do mikrofonu")
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildGuardNotification("Aktywny nasłuch w tle • Hasło: MAJSTER")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(2002, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(2002, notif)
        }

        if (!running) {
            running = true
            acquireCpuWakeLock()
            startVoskThread()
        }
        return START_STICKY
    }

    private fun acquireCpuWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajsterRadio::BackgroundVoiceLock").apply {
            setReferenceCounted(false)
            acquire(8 * 60 * 60 * 1000L)
        }
    }

    private fun buildGuardNotification(contentText: String): Notification {
        val channelId = "majster_voice_guard"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(channelId, "Tryb Budowa — Nasłuch Głosowy", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("MajsterRadio 2049 • Tryb Budowa")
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
                    RadioCommander.updateGuardState(true, "Pobieranie polskiego modelu AI offline (0%)...")
                    RadioCommander.speak("Pobieram polski pakiet głosowy. Zaczekaj chwilę.")
                    downloadAndExtractModel(modelRoot)
                    validDir = findValidModelDir(modelRoot)
                }

                if (validDir == null) {
                    RadioCommander.updateGuardState(false, "Nie udało się pobrać modelu mowy offline.")
                    running = false
                    stopSelf()
                    return@Thread
                }

                RadioCommander.updateGuardState(true, "Inicjalizacja matrycy głosowej...")
                model = Model(validDir.absolutePath)
                recognizer = Recognizer(model, 16000.0f)

                val minBuf = AudioRecord.getMinBufferSize(
                    16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufSize = maxOf(minBuf * 2, 8192)
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )

                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        AcousticEchoCanceler.create(recorder.audioSessionId)?.enabled = true
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        NoiseSuppressor.create(recorder.audioSessionId)?.enabled = true
                    }
                } catch (_: Throwable) {}

                recorder.startRecording()
                RadioCommander.updateGuardState(
                    true,
                    "AKTYWNY W TLE • Zgaś ekran i mów: „Majster, Radio Eska”"
                )
                RadioCommander.speak("Tryb budowa gotowy. Możesz wyłączyć ekran.")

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
            } catch (e: Exception) {
                RadioCommander.updateGuardState(false, "Przerwano nasłuch: ${e.localizedMessage ?: "błąd"}")
            } finally {
                RadioCommander.setAudioDucked(false)
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
                try { recognizer?.close() } catch (_: Exception) {}
                try { model?.close() } catch (_: Exception) {}
            }
        }, "MajsterVoskThread").also { it.start() }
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
                            if (pct != lastPct && pct % 3 == 0) {
                                lastPct = pct
                                RadioCommander.updateGuardState(true, "Pobieranie pakietu mowy AI offline: $pct%...")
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

        RadioCommander.updateGuardState(true, "Rozpakowywanie matrycy mowy w pamięci telefonu...")
        destDir.mkdirs()
        ZipInputStream(BufferedInputStream(tempZip.inputStream())).use { zis ->
            var entry = zis.nextEntry
            val buffer = ByteArray(16384)
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                if (outFile.canonicalPath.startsWith(destDir.canonicalPath)) {
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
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
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        RadioCommander.setAudioDucked(false)
        RadioCommander.updateGuardState(
            false,
            "Nieaktywny • Dotknij, aby włączyć nasłuch przy czarnym ekranie"
        )
        super.onDestroy()
    }
}

// --- BLADE RUNNER 2049 CHAMFERED HUD PANEL DRAWABLE ---
class BladeHudDrawable(
    private val fillTop: Int,
    private val fillBottom: Int,
    private val accentColor: Int,
    private val cutPx: Float,
    private val highlighted: Boolean = false
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = if (highlighted) 3.2f else 1.8f
        color = Color.argb(
            if (highlighted) 225 else 75,
            Color.red(accentColor),
            Color.green(accentColor),
            Color.blue(accentColor)
        )
    }
    private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = if (highlighted) 5.5f else 3.5f
        strokeCap = Paint.Cap.SQUARE
        color = accentColor
    }
    private val scanPaint = Paint().apply {
        color = Color.argb(14, 255, 255, 255)
        strokeWidth = 1.5f
    }
    private val path = Path()
    private val bracketPath = Path()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 4f || h <= 4f) return

        val pad = 2f
        val c = cutPx.coerceAtMost(minOf(w, h) * 0.32f)

        path.reset()
        path.moveTo(pad + c, pad)
        path.lineTo(w - pad, pad)
        path.lineTo(w - pad, h - pad - c)
        path.lineTo(w - pad - c, h - pad)
        path.lineTo(pad, h - pad)
        path.lineTo(pad, pad + c)
        path.close()

        fillPaint.shader = LinearGradient(
            0f, 0f, w, h,
            fillTop, fillBottom,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(path, fillPaint)

        canvas.save()
        canvas.clipPath(path)
        var sy = 6f
        while (sy < h) {
            canvas.drawLine(0f, sy, w, sy, scanPaint)
            sy += 9f
        }
        canvas.restore()

        canvas.drawPath(path, borderPaint)

        val arm = (c * 0.9f).coerceAtLeast(16f)
        bracketPath.reset()
        // Top-right L-bracket
        bracketPath.moveTo(w - pad - arm, pad)
        bracketPath.lineTo(w - pad, pad)
        bracketPath.lineTo(w - pad, pad + arm)
        // Bottom-left L-bracket
        bracketPath.moveTo(pad, h - pad - arm)
        bracketPath.lineTo(pad, h - pad)
        bracketPath.lineTo(pad + arm, h - pad)
        // Angled top-left cut accent
        bracketPath.moveTo(pad, pad + c)
        bracketPath.lineTo(pad + c, pad)
        canvas.drawPath(bracketPath, bracketPaint)
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        borderPaint.alpha = alpha
        bracketPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
        bracketPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

// --- ATMOSPHERIC LOS ANGELES 2049 RAIN & NEON SMOG BACKDROP ---
class BladeRunnerBackdropView(context: Context) : View(context) {
    private var tick = 0f
    var accentColor: Int = Color.parseColor("#FF8C00")
    private val skyPaint = Paint()
    private val hazePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.0f
        strokeCap = Paint.Cap.ROUND
    }
    private var animator: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator = ValueAnimator.ofFloat(0f, 1000f).apply {
            duration = 12000L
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
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        skyPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(
                Color.parseColor("#05060A"),
                Color.parseColor("#0B0D16"),
                Color.parseColor("#130C10")
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, skyPaint)

        hazePaint.shader = RadialGradient(
            w * 0.85f, h * 0.14f, w * 0.85f,
            intArrayOf(
                Color.argb(52, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)),
                Color.TRANSPARENT
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, hazePaint)

        hazePaint.shader = RadialGradient(
            w * 0.12f, h * 0.78f, w * 0.75f,
            intArrayOf(Color.argb(34, 0, 229, 255), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, hazePaint)

        for (i in 0 until 28) {
            val seed = (i * 137) % 100
            val speed = 1.2f + (i % 4) * 0.45f
            val progress = ((tick * speed + seed * 19f) % (h + 180f)) - 90f
            val xStart = (w * ((i * 37) % 100) / 100f)
            val len = 38f + (i % 3) * 24f
            rainPaint.color = if (i % 3 == 0) {
                Color.argb(34, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            } else {
                Color.argb(26, 0, 229, 255)
            }
            canvas.drawLine(xStart, progress, xStart - len * 0.22f, progress + len, rainPaint)
        }
    }
}

// --- VOIGHT-KAMPFF / SPINNER RETICLE SCANNER ---
class BladeRunnerEyeView(context: Context) : View(context) {
    private var phase = 0f
    var activeMode = false
    var guardMode = false
    var themeColor = Color.parseColor("#FF8C00")

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val cyanArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.parseColor("#00E5FF")
    }
    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.argb(80, 255, 255, 255)
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
        isFakeBoldText = true
        textSize = 28f
        letterSpacing = 0.18f
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
        textSize = 20f
        letterSpacing = 0.14f
    }
    private val rect = RectF()
    private var animator: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 8000L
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
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(cx, cy) * 0.92f
        if (maxR <= 12f) return

        val mainCol = if (guardMode) Color.parseColor("#00FF9C") else themeColor
        val pulse = 1f + 0.045f * sin(Math.toRadians((phase * 4f).toDouble())).toFloat()

        // Horizontal Spinner HUD guide lines
        canvas.drawLine(cx - maxR * 1.45f, cy, cx - maxR * 0.95f, cy, crosshairPaint)
        canvas.drawLine(cx + maxR * 0.95f, cy, cx + maxR * 1.45f, cy, crosshairPaint)

        glowPaint.shader = RadialGradient(
            cx, cy, maxR,
            intArrayOf(
                Color.argb(95, Color.red(mainCol), Color.green(mainCol), Color.blue(mainCol)),
                Color.argb(24, 0, 229, 255),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.18f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, maxR, glowPaint)

        outerArcPaint.color = mainCol
        outerArcPaint.pathEffect = DashPathEffect(floatArrayOf(42f, 16f, 12f, 16f), phase * 2f)
        val r1 = maxR * 0.80f
        rect.set(cx - r1, cy - r1, cx + r1, cy + r1)
        canvas.drawOval(rect, outerArcPaint)

        cyanArcPaint.pathEffect = DashPathEffect(floatArrayOf(22f, 26f), -phase * 2.8f)
        val r2 = maxR * 0.65f
        rect.set(cx - r2, cy - r2, cx + r2, cy + r2)
        canvas.drawOval(rect, cyanArcPaint)

        tickPaint.color = mainCol
        val count = 32
        for (i in 0 until count) {
            val deg = i * (360f / count)
            val rad = Math.toRadians(deg.toDouble())
            val wave = if (activeMode || guardMode) {
                0.08f * sin(Math.toRadians((phase * 9f + i * 22f).toDouble())).toFloat().coerceAtLeast(0f)
            } else 0.015f
            val rIn = maxR * 0.85f
            val rOut = maxR * (0.91f + wave)
            canvas.drawLine(
                cx + rIn * cos(rad).toFloat(),
                cy + rIn * sin(rad).toFloat(),
                cx + rOut * cos(rad).toFloat(),
                cy + rOut * sin(rad).toFloat(),
                tickPaint
            )
        }

        val irisR = maxR * 0.45f * pulse
        corePaint.shader = RadialGradient(
            cx, cy, irisR,
            intArrayOf(Color.parseColor("#241712"), Color.parseColor("#090B12")),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, irisR, corePaint)

        outerArcPaint.pathEffect = null
        outerArcPaint.strokeWidth = 3f
        canvas.drawCircle(cx, cy, irisR, outerArcPaint)
        outerArcPaint.strokeWidth = 5f

        canvas.drawText(if (guardMode) "MAJSTER" else "VOIGHT-AI", cx, cy - 3f, titlePaint)
        subPaint.color = mainCol
        canvas.drawText(if (guardMode) "CZUWANIE" else "SKANUJ GŁOS", cx, cy + 25f, subPaint)
    }
}

class MainActivity : AppCompatActivity() {

    private var speechRecognizer: SpeechRecognizer? = null
    private var selectedDeck: Int = 0 // 0 = RADIO, 1 = PODCASTS
    private var currentAccent: Int = Color.parseColor("#FF8C00")

    private lateinit var backdropView: BladeRunnerBackdropView
    private lateinit var eyeView: BladeRunnerEyeView
    private lateinit var sectorSubText: TextView
    private lateinit var badgeView: TextView
    private lateinit var hudCard: FrameLayout
    private lateinit var scanBeamView: View
    private lateinit var hudTelemetryLabel: TextView
    private lateinit var nowTitleText: TextView
    private lateinit var nowSubText: TextView
    private lateinit var voiceActionBtn: TextView
    private lateinit var playPauseBtn: TextView
    private lateinit var guardCard: LinearLayout
    private lateinit var guardTitle: TextView
    private lateinit var guardSub: TextView

    private lateinit var radioTabBtn: TextView
    private lateinit var podcastTabBtn: TextView
    private lateinit var tabLaserIndicator: View
    private lateinit var radioDeckLayout: LinearLayout
    private lateinit var podcastDeckLayout: LinearLayout

    private val tileMap = mutableMapOf<String, LinearLayout>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#05060A")
        window.navigationBarColor = Color.parseColor("#05060A")

        RadioCommander.init(this)
        buildBladeRunnerUi()
        RadioCommander.onStateChanged = { refreshHud() }
        RadioCommander.onChannelSwitched = { triggerHudScanBeam() }
        refreshHud()
        checkVoiceIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        checkVoiceIntent(intent)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun bladePanel(
        topHex: String,
        botHex: String,
        accentColor: Int,
        cutDp: Int = 14,
        highlighted: Boolean = false
    ): BladeHudDrawable = BladeHudDrawable(
        Color.parseColor(topHex),
        Color.parseColor(botHex),
        accentColor,
        dp(cutDp).toFloat(),
        highlighted
    )

    private fun bladeRipple(
        topHex: String,
        botHex: String,
        accentColor: Int,
        cutDp: Int = 14,
        highlighted: Boolean = false
    ): RippleDrawable {
        val rippleCol = Color.argb(70, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        return RippleDrawable(
            ColorStateList.valueOf(rippleCol),
            bladePanel(topHex, botHex, accentColor, cutDp, highlighted),
            null
        )
    }

    private fun buildBladeRunnerUi() {
        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#05060A"))
        }

        backdropView = BladeRunnerBackdropView(this)
        rootFrame.addView(
            backdropView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val scroll = ScrollView(this).apply {
            isFillViewport = true
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(42))
        }

        // 1. BLADE RUNNER LAPD SPINNER HEADER
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val headerLeft = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerLeft.addView(TextView(this).apply {
            text = "MAJSTER // 2049"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.14f
        })
        sectorSubText = TextView(this).apply {
            text = "L.A. SPINNER DECK • ANDROID AUTO READY"
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.14f
        }
        headerLeft.addView(sectorSubText)
        headerRow.addView(headerLeft)

        badgeView = TextView(this).apply {
            text = "SYS // ON"
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = bladePanel("#1A120B", "#0E0A08", Color.parseColor("#FF8C00"), cutDp = 8)
        }
        headerRow.addView(badgeView)
        content.addView(headerRow)

        // 2. VOIGHT-KAMPFF EYE SCANNER
        eyeView = BladeRunnerEyeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(168)
            ).apply { setMargins(0, dp(8), 0, dp(8)) }
            setOnClickListener { startQuickVoiceCommand() }
        }
        content.addView(eyeView)

        // 3. SPINNER TELEMETRY NOW PLAYING HUD (WITH HOLOGRAM SCAN BEAM)
        hudCard = FrameLayout(this).apply {
            background = bladePanel("#191418", "#0D0E15", currentAccent, cutDp = 18, highlighted = true)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(12)) }
        }

        val hudInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        hudTelemetryLabel = TextView(this).apply {
            text = "KANAŁ AKTYWNY // CZĘSTOTLIWOŚĆ"
            setTextColor(Color.parseColor("#00E5FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.18f
        }
        hudInner.addView(hudTelemetryLabel)

        nowTitleText = TextView(this).apply {
            text = "SPINNER // GOTOWY"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(2))
        }
        hudInner.addView(nowTitleText)

        nowSubText = TextView(this).apply {
            text = "Wybierz kanał poniżej lub dotknij oka skanera"
            setTextColor(Color.parseColor("#B0BEC5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(14))
        }
        hudInner.addView(nowSubText)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }
        voiceActionBtn = TextView(this).apply {
            text = "🎙️ WYDAJ ROZKAZ"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(13), dp(10), dp(13))
            background = bladeRipple("#331A06", "#1C0E05", Color.parseColor("#FF8C00"), cutDp = 10, highlighted = true)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(6), 0)
            }
            setOnClickListener { startQuickVoiceCommand() }
        }
        playPauseBtn = TextView(this).apply {
            text = "▶️ TRANSMISJA"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#00E5FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(13), dp(10), dp(13))
            background = bladeRipple("#0E1E28", "#09121A", Color.parseColor("#00E5FF"), cutDp = 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(6), 0, 0, 0)
            }
            setOnClickListener { RadioCommander.togglePlayPause() }
        }
        btnRow.addView(voiceActionBtn)
        btnRow.addView(playPauseBtn)
        hudInner.addView(btnRow)
        hudCard.addView(hudInner)

        scanBeamView = View(this).apply {
            setBackgroundColor(Color.argb(95, 0, 229, 255))
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(dp(42), FrameLayout.LayoutParams.MATCH_PARENT)
        }
        hudCard.addView(scanBeamView)
        content.addView(hudCard)

        // 4. TRYB BUDOWA (BLACK-SCREEN GUARD MODULE)
        guardCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = bladeRipple("#0E201B", "#091311", Color.parseColor("#00FF9C"), cutDp = 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(16)) }
            setOnClickListener { toggleBackgroundGuard() }
        }
        guardTitle = TextView(this).apply {
            text = "🛡️ TRYB BUDOWA // CZARNY EKRAN: WYŁ."
            setTextColor(Color.parseColor("#00FF9C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        guardSub = TextView(this).apply {
            text = RadioCommander.guardStatusText
            setTextColor(Color.parseColor("#90A4AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(4), 0, 0)
        }
        guardCard.addView(guardTitle)
        guardCard.addView(guardSub)
        content.addView(guardCard)

        // 5. ANIMATED DUAL-DECK MODE SWITCHER (RADIO <--> PODCASTS)
        val switcherWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bladePanel("#14151F", "#0B0C12", Color.parseColor("#00E5FF"), cutDp = 12)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(14)) }
        }

        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }
        radioTabBtn = TextView(this).apply {
            text = "📻 PASMO RADIOWE"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(8), dp(12), dp(8), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { switchDeckAnimated(0) }
        }
        podcastTabBtn = TextView(this).apply {
            text = "🎧 PODCASTY RSS"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#78909C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(8), dp(12), dp(8), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { switchDeckAnimated(1) }
        }
        tabsRow.addView(radioTabBtn)
        tabsRow.addView(podcastTabBtn)
        switcherWrap.addView(tabsRow)

        val laserTrack = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3))
            setBackgroundColor(Color.parseColor("#1FFFFFFF"))
        }
        tabLaserIndicator = View(this).apply {
            setBackgroundColor(Color.parseColor("#FF8C00"))
            layoutParams = FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        laserTrack.post {
            val halfW = laserTrack.width / 2
            tabLaserIndicator.layoutParams = FrameLayout.LayoutParams(halfW, FrameLayout.LayoutParams.MATCH_PARENT)
            tabLaserIndicator.translationX = if (selectedDeck == 0) 0f else halfW.toFloat()
        }
        laserTrack.addView(tabLaserIndicator)
        switcherWrap.addView(laserTrack)
        content.addView(switcherWrap)

        // 6. ANIMATED DECK CONTAINER
        val deckHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        radioDeckLayout = buildRadioDeck()
        podcastDeckLayout = buildPodcastDeck().apply { visibility = View.GONE }

        deckHost.addView(radioDeckLayout)
        deckHost.addView(podcastDeckLayout)
        content.addView(deckHost)

        scroll.addView(content)
        rootFrame.addView(scroll)
        setContentView(rootFrame)
    }

    private fun buildRadioDeck(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val amber = Color.parseColor("#FF8C00")
        Catalog.radios.chunked(2).forEach { pair ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 2f
            }
            pair.forEachIndexed { idx, radio ->
                val id = "R:${radio.name}"
                val tile = makeBladeTile(
                    code = radio.code,
                    tag = "FM // LIVE",
                    title = radio.name,
                    accentColor = amber,
                    isLeft = idx == 0,
                    fullWidth = pair.size == 1
                ) { view ->
                    pulseTileTap(view)
                    RadioCommander.playRadioPreset(radio)
                }
                tileMap[id] = tile
                row.addView(tile)
            }
            addView(row)
        }
    }

    private fun buildPodcastDeck(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val joiPink = Color.parseColor("#FF2A85")
        Catalog.podcasts.chunked(2).forEach { pair ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 2f
            }
            pair.forEachIndexed { idx, pod ->
                val id = "P:${pod.name}"
                val tile = makeBladeTile(
                    code = pod.code,
                    tag = "RSS // NOWY",
                    title = pod.name,
                    accentColor = joiPink,
                    isLeft = idx == 0,
                    fullWidth = pair.size == 1
                ) { view ->
                    pulseTileTap(view)
                    RadioCommander.playPodcastPreset(pod)
                }
                tileMap[id] = tile
                row.addView(tile)
            }
            addView(row)
        }
    }

    private fun makeBladeTile(
        code: String,
        tag: String,
        title: String,
        accentColor: Int,
        isLeft: Boolean,
        fullWidth: Boolean,
        onClick: (View) -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(13), dp(14), dp(15))
        background = bladeRipple("#161520", "#0C0D14", accentColor, cutDp = 13, highlighted = false)
        layoutParams = LinearLayout.LayoutParams(
            0,
            LinearLayout.LayoutParams.MATCH_PARENT,
            if (fullWidth) 2f else 1f
        ).apply {
            val l = if (isLeft || fullWidth) 0 else dp(5)
            val r = if (!isLeft || fullWidth) 0 else dp(5)
            setMargins(l, dp(5), r, dp(5))
        }

        val topMeta = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topMeta.addView(TextView(context).apply {
            text = tag
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        topMeta.addView(TextView(context).apply {
            text = code
            setTextColor(Color.parseColor("#64FFDA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
        })
        addView(topMeta)

        addView(TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        })

        setOnClickListener { onClick(this) }
    }

    private fun pulseTileTap(v: View) {
        v.animate()
            .scaleX(0.95f)
            .scaleY(0.95f)
            .setDuration(85)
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

    private fun switchDeckAnimated(targetDeck: Int) {
        if (targetDeck == selectedDeck) return
        val goingRight = targetDeck > selectedDeck
        selectedDeck = targetDeck

        val targetColor = if (targetDeck == 0) Color.parseColor("#FF8C00") else Color.parseColor("#FF2A85")
        val oldColor = currentAccent
        currentAccent = targetColor

        // Smoothly morph cockpit theme colors (Amber <-> Joi Magenta)
        ValueAnimator.ofArgb(oldColor, targetColor).apply {
            duration = 360L
            addUpdateListener { anim ->
                val c = anim.animatedValue as Int
                backdropView.accentColor = c
                eyeView.themeColor = c
                sectorSubText.setTextColor(c)
                tabLaserIndicator.setBackgroundColor(c)
                hudCard.background = bladePanel("#191418", "#0D0E15", c, cutDp = 18, highlighted = true)
            }
            start()
        }

        val halfWidth = (tabLaserIndicator.parent as View).width / 2f
        tabLaserIndicator.animate()
            .translationX(if (targetDeck == 0) 0f else halfWidth)
            .setInterpolator(OvershootInterpolator(1.1f))
            .setDuration(300L)
            .start()

        radioTabBtn.setTextColor(if (targetDeck == 0) Color.parseColor("#FF8C00") else Color.parseColor("#78909C"))
        podcastTabBtn.setTextColor(if (targetDeck == 1) Color.parseColor("#FF2A85") else Color.parseColor("#78909C"))

        val outgoing = if (targetDeck == 0) podcastDeckLayout else radioDeckLayout
        val incoming = if (targetDeck == 0) radioDeckLayout else podcastDeckLayout
        val slideOffset = dp(44).toFloat() * (if (goingRight) 1f else -1f)

        outgoing.animate()
            .alpha(0f)
            .translationX(-slideOffset)
            .setDuration(170L)
            .withEndAction {
                outgoing.visibility = View.GONE
                outgoing.translationX = 0f
                outgoing.alpha = 1f

                incoming.visibility = View.VISIBLE
                incoming.alpha = 1f
                incoming.translationX = 0f

                // Staggered Blade Runner row cascade animation
                for (i in 0 until incoming.childCount) {
                    val row = incoming.getChildAt(i)
                    row.alpha = 0f
                    row.translationX = slideOffset
                    row.translationY = dp(18).toFloat()
                    row.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .translationY(0f)
                        .setStartDelay(i * 55L)
                        .setInterpolator(DecelerateInterpolator(1.6f))
                        .setDuration(260L)
                        .start()
                }
            }
            .start()

        triggerHudScanBeam()
    }

    private fun triggerHudScanBeam() {
        val w = hudCard.width.toFloat()
        if (w <= 0f) return
        scanBeamView.translationX = -dp(50).toFloat()
        scanBeamView.alpha = 0.85f
        scanBeamView.animate()
            .translationX(w + dp(50).toFloat())
            .alpha(0f)
            .setDuration(520L)
            .start()

        nowTitleText.alpha = 0.3f
        nowTitleText.translationY = dp(6).toFloat()
        nowTitleText.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(260L)
            .start()
    }

    private fun refreshHud() {
        nowTitleText.text = RadioCommander.channelTitle
        nowSubText.text = RadioCommander.statusDetail
        eyeView.activeMode = RadioCommander.isPlaying
        eyeView.guardMode = RadioCommander.guardEnabled

        playPauseBtn.text = if (RadioCommander.isPlaying) "⏸️ WSTRZYMAJ" else "▶️ TRANSMISJA"

        if (RadioCommander.guardEnabled) {
            badgeView.text = "GUARD // ON"
            badgeView.setTextColor(Color.parseColor("#00FF9C"))
            badgeView.background = bladePanel("#0D261D", "#081611", Color.parseColor("#00FF9C"), cutDp = 8, highlighted = true)
            guardTitle.text = "🛡️ TRYB BUDOWA: AKTYWNY (ZGAŚ EKRAN)"
            guardTitle.setTextColor(Color.parseColor("#00FF9C"))
            guardCard.background = bladeRipple("#133025", "#0B1B15", Color.parseColor("#00FF9C"), cutDp = 14, highlighted = true)
        } else {
            badgeView.text = "SYS // 2049"
            badgeView.setTextColor(currentAccent)
            badgeView.background = bladePanel("#1A120B", "#0E0A08", currentAccent, cutDp = 8)
            guardTitle.text = "🛡️ TRYB BUDOWA // CZARNY EKRAN: WYŁ."
            guardTitle.setTextColor(Color.parseColor("#80CBC4"))
            guardCard.background = bladeRipple("#0E1A1A", "#081012", Color.parseColor("#00FF9C"), cutDp = 14)
        }
        guardSub.text = RadioCommander.guardStatusText

        tileMap.forEach { (id, card) ->
            val selected = id == RadioCommander.activeId
            val col = if (id.startsWith("R:")) Color.parseColor("#FF8C00") else Color.parseColor("#FF2A85")
            val fillTop = if (selected) "#2B1D24" else "#161520"
            val fillBot = if (selected) "#17111A" else "#0C0D14"
            card.background = bladeRipple(fillTop, fillBot, col, cutDp = 13, highlighted = selected)
        }
    }

    private fun toggleBackgroundGuard() {
        if (RadioCommander.guardEnabled) {
            stopService(Intent(this, VoiceGuardService::class.java))
            return
        }
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            needed.add("android.permission.POST_NOTIFICATIONS")
        }
        val missing = needed.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 202)
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, VoiceGuardService::class.java))
    }

    private fun startQuickVoiceCommand() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            return
        }
        RadioCommander.setAudioDucked(true)
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    RadioCommander.statusDetail = "🎙️ Skanowanie głosu... Podaj stację lub podcast"
                    RadioCommander.notifyUi()
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    RadioCommander.setAudioDucked(false)
                    RadioCommander.statusDetail = "Nie rozpoznano sygnału mowy (kod $error)"
                    RadioCommander.notifyUi()
                }
                override fun onResults(results: Bundle?) {
                    RadioCommander.setAudioDucked(false)
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    if (spoken.isNotBlank()) {
                        RadioCommander.processVoiceCommand(spoken)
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
        val audioOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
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
                RadioCommander.playRadioPreset(Catalog.radios.get(3))
            }
        }
    }

    override fun onDestroy() {
        if (RadioCommander.onStateChanged != null) RadioCommander.onStateChanged = null
        if (RadioCommander.onChannelSwitched != null) RadioCommander.onChannelSwitched = null
        speechRecognizer?.destroy()
        super.onDestroy()
    }
}
