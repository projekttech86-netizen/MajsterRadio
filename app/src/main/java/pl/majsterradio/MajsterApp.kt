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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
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
import android.view.animation.LinearInterpolator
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
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.cos
import kotlin.math.sin

data class RadioPreset(
    val name: String,
    val searchQuery: String,
    val keywords: List<String>,
    val fallbackUrls: List<String>
)

data class PodcastPreset(
    val name: String,
    val searchQuery: String,
    val keywords: List<String>,
    val appleId: String? = null
)

object Catalog {
    val radios = listOf(
        RadioPreset(
            "Plus Warszawa",
            "Radio Plus Warszawa",
            listOf("plus warszawa", "radio plus", "plusa"),
            listOf("https://pl02.cdn.eurozet.pl/plu-waw.mp3")
        ),
        RadioPreset(
            "Złote Przeboje",
            "Zlote Przeboje",
            listOf("zlote przeboje", "zlotych przebojow", "zlote"),
            emptyList()
        ),
        RadioPreset(
            "Radio Kolor",
            "Radio Kolor",
            listOf("kolor"),
            listOf(
                "https://stream.rcs.revma.com/nrfscb49xd3vv",
                "https://stream.rcs.revma.com/zbq79057xd3vv"
            )
        ),
        RadioPreset(
            "Radio Eska",
            "Eska Warszawa",
            listOf("eska", "eske", "eski"),
            listOf("https://ic1.smcdn.pl/2380-1.mp3")
        ),
        RadioPreset(
            "Radio ZET",
            "Radio ZET",
            listOf("radio zet", "zetka", "zetke"),
            listOf("https://zt01.cdn.eurozet.pl/zet-net.mp3")
        ),
        RadioPreset(
            "Radio FaMa",
            "Radio Fama",
            listOf("fama", "fame"),
            listOf("http://stream2.nadaje.com:8076/;")
        ),
        RadioPreset(
            "VOX FM",
            "VOX FM",
            listOf("vox", "woks"),
            listOf("https://ic1.smcdn.pl/3990-1.mp3")
        )
    )

    val podcasts = listOf(
        PodcastPreset("Przemek Górczyk", "Przemek Górczyk Podcast", listOf("gorczyk", "przemek")),
        PodcastPreset("Radio Naukowe", "Radio Naukowe", listOf("radio naukowe", "naukowe")),
        PodcastPreset("Nauka. To Lubię", "Nauka. To Lubię", listOf("nauka to lubie", "rozek")),
        PodcastPreset(
            "Szewko • Na Wschód",
            "Na Wschód od Bliskiego Wschodu",
            listOf("szewko", "na wschod", "bliskiego wschodu")
        ),
        PodcastPreset("Wojciech Cejrowski", "Wojciech Cejrowski", listOf("cejrowski", "dziki zachod")),
        PodcastPreset("SCE TV • Woźniak", "Tomasz Woźniak longevity", listOf("sce", "wozniak", "oszukaj czas")),
        PodcastPreset("Cyprian Majcher", "Cyprian Majcher", listOf("cyprian", "majcher"), appleId = "1347731235")
    )
}

object RadioCommander : TextToSpeech.OnInitListener {
    private var appCtx: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val backupStreams = mutableListOf<Pair<String, String>>()
    private var pendingCommand: String? = null

    var activeId: String = ""
    var channelTitle: String = "SYSTEM GOTOWY"
    var statusDetail: String = "Wybierz kafelek lub wydaj polecenie głosowe"
    var isPlaying: Boolean = false
    var guardEnabled: Boolean = false
    var guardStatusText: String = "Wyłączony • Dotknij, aby aktywować nasłuch przy zgaszonym ekranie"
    var onStateChanged: (() -> Unit)? = null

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

                override fun onPlayerError(error: PlaybackException) {
                    if (backupStreams.isNotEmpty()) {
                        val next = backupStreams.removeAt(0)
                        statusDetail = "Przełączanie na serwer zapasowy..."
                        notifyUi()
                        startStream(next.first, next.second)
                    } else {
                        statusDetail = "Błąd strumienia (${error.errorCodeName})"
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
                tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "majster_hud_tts")
            }
        }
    }

    fun togglePlayPause() {
        val c = controller ?: return
        if (c.isPlaying) {
            c.pause()
            statusDetail = "Wstrzymano odtwarzanie"
        } else if (c.mediaItemCount > 0) {
            c.play()
            statusDetail = "Wznowiono transmisję"
        } else {
            playRadioPreset(Catalog.radios[3])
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
        statusDetail = "Komenda AI: \"$rawCommand\""
        notifyUi()

        if (cmd.contains("stop") || cmd.contains("zatrzymaj") || cmd.contains("pauza") || cmd.contains("cisza")) {
            backupStreams.clear()
            controller?.pause()
            speak("Zatrzymano")
            statusDetail = "Odtwarzanie zatrzymane głosem"
            notifyUi()
            return
        }

        if (cmd == "graj" || cmd == "start" || cmd.contains("wznow")) {
            controller?.play()
            statusDetail = "Wznowiono odtwarzanie"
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
                playPodcastPreset(PodcastPreset(cleanQuery, cleanQuery, emptyList()))
            }
        } else {
            val cleanStation = rawCommand
                .replace(Regex("(?i)(majster|przelacz|przełącz|radio|wlacz|włącz)"), "")
                .trim()
            if (cleanStation.length >= 3) {
                playRadioPreset(RadioPreset(cleanStation, cleanStation, emptyList(), emptyList()))
            }
        }
    }

    fun playRadioPreset(preset: RadioPreset) {
        activeId = "R:${preset.name}"
        channelTitle = preset.name.uppercase(Locale("pl", "PL"))
        statusDetail = "Łączenie ze strumieniem FM LIVE..."
        notifyUi()
        speak("Włączam ${preset.name}")

        scope.launch {
            val apiUrls = withContext(Dispatchers.IO) { fetchRadioBrowserUrls(preset.searchQuery) }
            val allUrls = (preset.fallbackUrls + apiUrls).distinct()
            if (allUrls.isEmpty()) {
                statusDetail = "Nie znaleziono aktywnego serwera dla ${preset.name}"
                notifyUi()
                speak("Nie znaleziono stacji ${preset.name}")
                return@launch
            }
            backupStreams.clear()
            allUrls.drop(1).forEach { backupStreams.add(preset.name to it) }
            delay(850)
            startStream(preset.name, allUrls.first(), "TRANSMISJA NA ŻYWO • ONLINE")
        }
    }

    fun playPodcastPreset(preset: PodcastPreset) {
        activeId = "P:${preset.name}"
        channelTitle = preset.name.uppercase(Locale("pl", "PL"))
        statusDetail = "Pobieranie najnowszego odcinka z kanału RSS..."
        notifyUi()
        speak("Szukam nowego odcinka ${preset.name}")

        scope.launch {
            val episode = withContext(Dispatchers.IO) { fetchLatestPodcastEpisode(preset) }
            if (episode == null) {
                statusDetail = "Brak odpowiedzi kanału RSS dla ${preset.name}"
                notifyUi()
                speak("Nie znaleziono odcinka ${preset.name}")
                return@launch
            }
            backupStreams.clear()
            delay(850)
            startStream(preset.name, episode.second, episode.first)
        }
    }

    private fun startStream(title: String, streamUrl: String, subtitle: String = "AKTYWNY STRUMIEŃ") {
        channelTitle = title.uppercase(Locale("pl", "PL"))
        statusDetail = subtitle
        notifyUi()

        val item = MediaItem.Builder()
            .setUri(streamUrl)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(subtitle)
                    .build()
            )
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
                setRequestProperty("User-Agent", "MajsterRadio/2.0")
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

    private fun fetchRadioBrowserUrls(query: String): List<String> {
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

    private fun fetchLatestPodcastEpisode(preset: PodcastPreset): Pair<String, String>? {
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
class PlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("MajsterRadio/2.0")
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

        mediaSession = MediaSession.Builder(this, player).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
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
            .setContentTitle("MajsterRadio • Tryb Budowa")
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
                    RadioCommander.updateGuardState(false, "Nie udało się pobrać modelu mowy offline. Sprawdź internet.")
                    running = false
                    stopSelf()
                    return@Thread
                }

                RadioCommander.updateGuardState(true, "Ładowanie sieci neuronowej mowy...")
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
                    if (partialDuckedAtMs > 0L && now - partialDuckedAtMs > 4500L && armedUntilMs == 0L) {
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
                                    armedUntilMs = now + 6500L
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

        RadioCommander.updateGuardState(true, "Rozpakowywanie modelu AI w pamięci telefonu...")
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
            "Wyłączony • Dotknij, aby aktywować nasłuch przy zgaszonym ekranie"
        )
        super.onDestroy()
    }
}

class FuturisticOrbView(context: Context) : View(context) {
    private var phase = 0f
    var activeMode = false
    var guardMode = false

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringCyanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = Color.parseColor("#00F0FF")
    }
    private val ringMagentaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = Color.parseColor("#D900FF")
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        strokeCap = Paint.Cap.ROUND
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = 32f
        letterSpacing = 0.15f
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#80EAFF")
        textAlign = Paint.Align.CENTER
        textSize = 22f
        letterSpacing = 0.12f
    }
    private val arcRect = RectF()
    private var animator: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 7000L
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
        val maxR = minOf(cx, cy) * 0.90f
        if (maxR <= 10f) return

        val primaryColor = if (guardMode) Color.parseColor("#00FFA3") else Color.parseColor("#00F0FF")
        val secondaryColor = if (guardMode) Color.parseColor("#00B8FF") else Color.parseColor("#D900FF")
        val pulse = 1f + 0.05f * sin(Math.toRadians((phase * 4f).toDouble())).toFloat()

        glowPaint.shader = RadialGradient(
            cx, cy, maxR,
            intArrayOf(
                Color.argb(95, Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor)),
                Color.argb(25, Color.red(secondaryColor), Color.green(secondaryColor), Color.blue(secondaryColor)),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.15f, 0.65f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, maxR, glowPaint)

        ringCyanPaint.color = primaryColor
        ringCyanPaint.pathEffect = DashPathEffect(floatArrayOf(34f, 18f), phase * 2f)
        val r1 = maxR * 0.78f
        arcRect.set(cx - r1, cy - r1, cx + r1, cy + r1)
        canvas.drawOval(arcRect, ringCyanPaint)

        ringMagentaPaint.color = secondaryColor
        ringMagentaPaint.pathEffect = DashPathEffect(floatArrayOf(18f, 24f), -phase * 3f)
        val r2 = maxR * 0.64f
        arcRect.set(cx - r2, cy - r2, cx + r2, cy + r2)
        canvas.drawOval(arcRect, ringMagentaPaint)

        tickPaint.color = primaryColor
        val tickCount = 28
        for (i in 0 until tickCount) {
            val angleDeg = i * (360f / tickCount) + phase * 0.5f
            val rad = Math.toRadians(angleDeg.toDouble())
            val wave = if (activeMode || guardMode) {
                0.09f * sin(Math.toRadians((phase * 8f + i * 25f).toDouble())).toFloat()
            } else 0.02f
            val inner = maxR * 0.84f
            val outer = maxR * (0.90f + wave.coerceAtLeast(0f))
            canvas.drawLine(
                cx + inner * cos(rad).toFloat(),
                cy + inner * sin(rad).toFloat(),
                cx + outer * cos(rad).toFloat(),
                cy + outer * sin(rad).toFloat(),
                tickPaint
            )
        }

        val coreR = maxR * 0.46f * pulse
        corePaint.shader = RadialGradient(
            cx, cy, coreR,
            intArrayOf(Color.parseColor("#1B2B4B"), Color.parseColor("#0A1022")),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreR, corePaint)

        ringCyanPaint.pathEffect = null
        ringCyanPaint.strokeWidth = 3f
        canvas.drawCircle(cx, cy, coreR, ringCyanPaint)
        ringCyanPaint.strokeWidth = 5f

        canvas.drawText(if (guardMode) "MAJSTER" else "AI VOICE", cx, cy - 4f, textPaint)
        subPaint.color = primaryColor
        canvas.drawText(if (guardMode) "TŁO AKTYWNE" else "DOTKNIJ I MÓW", cx, cy + 28f, subPaint)
    }
}

class MainActivity : AppCompatActivity() {

    private var speechRecognizer: SpeechRecognizer? = null
    private lateinit var orbView: FuturisticOrbView
    private lateinit var badgeView: TextView
    private lateinit var nowTitleText: TextView
    private lateinit var nowSubText: TextView
    private lateinit var playPauseBtn: TextView
    private lateinit var guardCard: LinearLayout
    private lateinit var guardTitle: TextView
    private lateinit var guardSub: TextView
    private val tileMap = mutableMapOf<String, Pair<LinearLayout, Int>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#050814")
        window.navigationBarColor = Color.parseColor("#050814")

        RadioCommander.init(this)
        buildFuturisticUi()
        RadioCommander.onStateChanged = { refreshHud() }
        refreshHud()
        checkVoiceIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        checkVoiceIntent(intent)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun glassBg(
        fillStart: String,
        fillEnd: String,
        strokeHex: String,
        radiusDp: Int = 20,
        strokeDp: Float = 1.2f
    ): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Color.parseColor(fillStart), Color.parseColor(fillEnd))
    ).apply {
        cornerRadius = dp(radiusDp).toFloat()
        setStroke((strokeDp * resources.displayMetrics.density).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
    }

    private fun rippleGlass(
        fillStart: String,
        fillEnd: String,
        strokeHex: String,
        rippleHex: String = "#3300F0FF",
        radiusDp: Int = 20,
        strokeDp: Float = 1.2f
    ): RippleDrawable = RippleDrawable(
        ColorStateList.valueOf(Color.parseColor(rippleHex)),
        glassBg(fillStart, fillEnd, strokeHex, radiusDp, strokeDp),
        null
    )

    private fun buildFuturisticUi() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.parseColor("#050814"),
                    Color.parseColor("#0B132B"),
                    Color.parseColor("#100A26")
                )
            )
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(40))
        }

        // 1. TOP CYBER HEADER
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "MAJSTER // AUDIO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.12f
        })
        titleCol.addView(TextView(this).apply {
            text = "FUTURISTIC VOICE COCKPIT v2.0"
            setTextColor(Color.parseColor("#00F0FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.18f
        })
        topRow.addView(titleCol)

        badgeView = TextView(this).apply {
            text = "● ONLINE"
            setTextColor(Color.parseColor("#00F0FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = glassBg("#1400F0FF", "#0A00F0FF", "#5500F0FF", radiusDp = 50)
        }
        topRow.addView(badgeView)
        root.addView(topRow)

        // 2. ANIMATED SCI-FI ORB
        orbView = FuturisticOrbView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(185)
            ).apply { setMargins(0, dp(10), 0, dp(8)) }
            setOnClickListener { startQuickVoiceCommand() }
        }
        root.addView(orbView)

        // 3. HUD NOW PLAYING CARD
        val hudCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(18))
            background = glassBg("#1A2442", "#0F162B", "#6600F0FF", radiusDp = 24, strokeDp = 1.5f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(14)) }
        }
        hudCard.addView(TextView(this).apply {
            text = "AKTYWNY KANAŁ // TELEMETRIA"
            setTextColor(Color.parseColor("#00F0FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            letterSpacing = 0.2f
            typeface = Typeface.DEFAULT_BOLD
        })
        nowTitleText = TextView(this).apply {
            text = "SYSTEM GOTOWY"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(2))
        }
        hudCard.addView(nowTitleText)

        nowSubText = TextView(this).apply {
            text = "Wybierz stację lub dotknij rdzenia AI"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(14))
        }
        hudCard.addView(nowSubText)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }
        val voiceActionBtn = TextView(this).apply {
            text = "🎙️ MÓW TERAZ"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#04101E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setPadding(dp(10), dp(13), dp(10), dp(13))
            background = rippleGlass("#00F0FF", "#0099FF", "#88FFFFFF", "#44FFFFFF", radiusDp = 14)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(6), 0)
            }
            setOnClickListener { startQuickVoiceCommand() }
        }
        playPauseBtn = TextView(this).apply {
            text = "▶️ START / PAUZA"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setPadding(dp(10), dp(13), dp(10), dp(13))
            background = rippleGlass("#241B46", "#161130", "#88D900FF", "#33D900FF", radiusDp = 14)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(6), 0, 0, 0)
            }
            setOnClickListener { RadioCommander.togglePlayPause() }
        }
        actionRow.addView(voiceActionBtn)
        actionRow.addView(playPauseBtn)
        hudCard.addView(actionRow)
        root.addView(hudCard)

        // 4. TRYB BUDOWA (SCREEN-OFF BACKGROUND LISTENER CARD)
        guardCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(15), dp(18), dp(15))
            background = rippleGlass("#13262F", "#0D1824", "#5500FFA3", "#3300FFA3", radiusDp = 22)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(18)) }
            setOnClickListener { toggleBackgroundGuard() }
        }
        guardTitle = TextView(this).apply {
            text = "🛡️ TRYB BUDOWA (WYGASZONY EKRAN): WYŁ."
            setTextColor(Color.parseColor("#00FFA3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
        }
        guardSub = TextView(this).apply {
            text = RadioCommander.guardStatusText
            setTextColor(Color.parseColor("#B0BEC5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, 0)
        }
        guardCard.addView(guardTitle)
        guardCard.addView(guardSub)
        root.addView(guardCard)

        // 5. RADIO BENTO GRID (2 COLUMNS)
        root.addView(makeSectionHeader("STACJE RADIOWE // FM STREAM", "#00F0FF"))
        Catalog.radios.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 2f
            }
            pair.forEachIndexed { idx, radio ->
                val tileId = "R:${radio.name}"
                val card = makeMediaTile(
                    microTag = "● LIVE FM",
                    title = radio.name,
                    accentHex = "#00F0FF",
                    isLeft = idx == 0,
                    fullWidth = pair.size == 1
                ) {
                    RadioCommander.playRadioPreset(radio)
                }
                tileMap[tileId] = card to Color.parseColor("#00F0FF")
                row.addView(card)
            }
            root.addView(row)
        }

        // 6. PODCAST BENTO GRID (2 COLUMNS)
        root.addView(makeSectionHeader("PODCASTY // NAJNOWSZY ODCINEK RSS", "#E040FB"))
        Catalog.podcasts.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 2f
            }
            pair.forEachIndexed { idx, pod ->
                val tileId = "P:${pod.name}"
                val card = makeMediaTile(
                    microTag = "◆ AUTO RSS",
                    title = pod.name,
                    accentHex = "#E040FB",
                    isLeft = idx == 0,
                    fullWidth = pair.size == 1
                ) {
                    RadioCommander.playPodcastPreset(pod)
                }
                tileMap[tileId] = card to Color.parseColor("#E040FB")
                row.addView(card)
            }
            root.addView(row)
        }

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun makeSectionHeader(label: String, colorHex: String): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor(colorHex))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.16f
        setPadding(dp(4), dp(14), dp(4), dp(8))
    }

    private fun makeMediaTile(
        microTag: String,
        title: String,
        accentHex: String,
        isLeft: Boolean,
        fullWidth: Boolean,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(14), dp(14), dp(15))
        background = rippleGlass("#151F38", "#0D1326", "#33FFFFFF", "#3300F0FF", radiusDp = 18)
        layoutParams = LinearLayout.LayoutParams(
            0,
            LinearLayout.LayoutParams.MATCH_PARENT,
            if (fullWidth) 2f else 1f
        ).apply {
            val leftM = if (isLeft || fullWidth) 0 else dp(5)
            val rightM = if (!isLeft || fullWidth) 0 else dp(5)
            setMargins(leftM, dp(5), rightM, dp(5))
        }

        addView(TextView(context).apply {
            text = microTag
            setTextColor(Color.parseColor(accentHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.14f
        })

        addView(TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(5), 0, 0)
        })

        setOnClickListener { onClick() }
    }

    private fun refreshHud() {
        nowTitleText.text = RadioCommander.channelTitle
        nowSubText.text = RadioCommander.statusDetail
        orbView.activeMode = RadioCommander.isPlaying
        orbView.guardMode = RadioCommander.guardEnabled

        playPauseBtn.text = if (RadioCommander.isPlaying) "⏸️ PAUZA" else "▶️ GRAJ"

        if (RadioCommander.guardEnabled) {
            badgeView.text = "● NASŁUCH TŁA"
            badgeView.setTextColor(Color.parseColor("#00FFA3"))
            badgeView.background = glassBg("#1F00FFA3", "#0D00FFA3", "#AA00FFA3", radiusDp = 50)
            guardTitle.text = "🛡️ TRYB BUDOWA: AKTYWNY (MOŻESZ ZGASIĆ EKRAN)"
            guardTitle.setTextColor(Color.parseColor("#00FFA3"))
            guardCard.background = rippleGlass("#16382E", "#0D221E", "#CC00FFA3", "#3300FFA3", radiusDp = 22, strokeDp = 1.8f)
        } else {
            badgeView.text = "● ONLINE"
            badgeView.setTextColor(Color.parseColor("#00F0FF"))
            badgeView.background = glassBg("#1400F0FF", "#0A00F0FF", "#5500F0FF", radiusDp = 50)
            guardTitle.text = "🛡️ TRYB BUDOWA (WYGASZONY EKRAN): WYŁ."
            guardTitle.setTextColor(Color.parseColor("#80CBC4"))
            guardCard.background = rippleGlass("#132030", "#0C1422", "#4400FFA3", "#3300FFA3", radiusDp = 22)
        }
        guardSub.text = RadioCommander.guardStatusText

        tileMap.forEach { (id, pair) ->
            val card = pair.first
            val isSelected = id == RadioCommander.activeId
            val strokeHex = if (id.startsWith("R:")) {
                if (isSelected) "#FF00F0FF" else "#2800F0FF"
            } else {
                if (isSelected) "#FFE040FB" else "#28E040FB"
            }
            val fillA = if (isSelected) "#23335A" else "#151F38"
            val fillB = if (isSelected) "#162040" else "#0D1326"
            card.background = rippleGlass(fillA, fillB, strokeHex, radiusDp = 18, strokeDp = if (isSelected) 2.0f else 1.0f)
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
                    RadioCommander.statusDetail = "🎙️ Nasłuchuję... Podaj nazwę stacji lub podcastu"
                    RadioCommander.notifyUi()
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    RadioCommander.setAudioDucked(false)
                    RadioCommander.statusDetail = "Nie usłyszałem komendy (kod $error)"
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
                RadioCommander.playRadioPreset(Catalog.radios[3])
            }
        }
    }

    override fun onDestroy() {
        if (RadioCommander.onStateChanged != null) RadioCommander.onStateChanged = null
        speechRecognizer?.destroy()
        super.onDestroy()
    }
}
