package pl.majsterradio

import android.Manifest
import android.app.SearchManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.provider.MediaStore
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.util.Xml
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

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
            "Radio Plus Warszawa",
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
            "Szewko (Na Wschód od...)",
            "Na Wschód od Bliskiego Wschodu",
            listOf("szewko", "na wschod", "bliskiego wschodu")
        ),
        PodcastPreset("Wojciech Cejrowski", "Wojciech Cejrowski", listOf("cejrowski", "dziki zachod")),
        PodcastPreset("SCE TV (Tomasz Woźniak)", "Tomasz Woźniak longevity", listOf("sce", "wozniak", "oszukaj czas")),
        PodcastPreset("Cyprian Majcher", "Cyprian Majcher", listOf("cyprian", "majcher"), appleId = "1347731235")
    )
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("MajsterRadio/1.0")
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

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var workshopMode = false
    private var pendingVoiceQuery: String? = null
    private val backupStreams = mutableListOf<Pair<String, String>>()

    private lateinit var statusText: TextView
    private lateinit var workshopButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        buildUi()
        connectPlayer()
        checkVoiceIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        checkVoiceIntent(intent)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("pl", "PL")
            ttsReady = true
        }
    }

    private fun speak(message: String) {
        if (ttsReady) {
            tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "majster_tts")
        }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#121212")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 48, 36, 64)
        }

        val header = TextView(this).apply {
            text = "👷 MajsterRadio"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(header)

        statusText = TextView(this).apply {
            text = "Gotowy. Kliknij przycisk głosu lub wybierz stację / podcast."
            setTextColor(Color.parseColor("#FFD54F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, 16, 0, 28)
        }
        root.addView(statusText)

        val voiceBtn = makeButton("🎙️ WYBIERZ GŁOSEM (Mów stację lub podcast)", "#E65100") {
            startVoiceListening()
        }
        root.addView(voiceBtn)

        workshopButton = makeButton("🔓 TRYB BUDOWA (Ekran nie gaśnie): WYŁ.", "#37474F") {
            workshopMode = !workshopMode
            if (workshopMode) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                workshopButton.text = "👷 TRYB BUDOWA (Ekran aktywny): WŁ."
                workshopButton.setBackgroundColor(Color.parseColor("#2E7D32"))
                speak("Tryb budowa włączony")
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                workshopButton.text = "🔓 TRYB BUDOWA (Ekran nie gaśnie): WYŁ."
                workshopButton.setBackgroundColor(Color.parseColor("#37474F"))
            }
        }
        root.addView(workshopButton)

        val stopBtn = makeButton("⏹️ ZATRZYMAJ / PAUZA", "#B71C1C") {
            backupStreams.clear()
            controller?.pause()
            statusText.text = "Zatrzymano odtwarzanie."
        }
        root.addView(stopBtn)

        root.addView(sectionTitle("📻 Polskie Stacje Radiowe"))
        Catalog.radios.forEach { radio ->
            root.addView(makeButton("▶️ ${radio.name}", "#1565C0") {
                playRadioPreset(radio)
            })
        }

        root.addView(sectionTitle("🎧 Podcasty (Najnowszy odcinek)"))
        Catalog.podcasts.forEach { pod ->
            root.addView(makeButton("🆕 ${pod.name}", "#4A148C") {
                playPodcastPreset(pod)
            })
        }

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun sectionTitle(title: String): TextView = TextView(this).apply {
        text = title
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, 36, 0, 12)
    }

    private fun makeButton(label: String, hexColor: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setBackgroundColor(Color.parseColor(hexColor))
        gravity = Gravity.CENTER
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 10, 0, 10) }
        layoutParams = params
        setPadding(24, 34, 24, 34)
        setOnClickListener { onClick() }
    }

    private fun connectPlayer() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            controller = future.get()
            controller?.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (backupStreams.isNotEmpty()) {
                        val next = backupStreams.removeAt(0)
                        statusText.text = "Przełączam na zapasowy strumień: ${next.first}..."
                        startStream(next.first, next.second)
                    } else {
                        statusText.text = "⚠️ Nie udało się odtworzyć strumienia (${error.errorCodeName})."
                        speak("Błąd połączenia ze strumieniem")
                    }
                }
            })
            pendingVoiceQuery?.let { q ->
                pendingVoiceQuery = null
                processVoiceCommand(q)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun checkVoiceIntent(intent: Intent?) {
        if (intent?.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            val query = intent.getStringExtra(SearchManager.QUERY).orEmpty()
            if (query.isNotBlank()) {
                if (controller != null) processVoiceCommand(query) else pendingVoiceQuery = query
            } else {
                playRadioPreset(Catalog.radios[3]) // Domyślnie Radio Eska
            }
        }
    }

    private fun startVoiceListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            return
        }
        controller?.pause()
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    statusText.text = "🎙️ Słucham... Powiedz np. 'Radio Eska' lub 'Podcast Przemek Górczyk'"
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    statusText.text = "⚠️ Nie usłyszałem wyraźnie (kod $error). Spróbuj ponownie."
                }
                override fun onResults(results: Bundle?) {
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    if (spoken.isNotBlank()) {
                        processVoiceCommand(spoken)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        speechRecognizer?.startListening(recognizerIntent)
    }

    override fun onRequestPermissionsResult(reqCode: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(reqCode, perms, res)
        if (reqCode == 101 && res.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startVoiceListening()
        }
    }

    private fun norm(text: String): String = text.lowercase(Locale("pl", "PL"))
        .replace('ą', 'a').replace('ć', 'c').replace('ę', 'e')
        .replace('ł', 'l').replace('ń', 'n').replace('ó', 'o')
        .replace('ś', 's').replace('ź', 'z').replace('ż', 'z')

    private fun processVoiceCommand(rawCommand: String) {
        val cmd = norm(rawCommand)
        statusText.text = "🗣️ Rozpoznano: \"$rawCommand\""

        if (cmd.contains("stop") || cmd.contains("zatrzymaj") || cmd.contains("pauza")) {
            controller?.pause()
            speak("Zatrzymano")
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
                .replace(Regex("(?i)(podcast|odcinek|nowy|wlacz|włącz)"), "")
                .trim()
            playPodcastPreset(PodcastPreset(cleanQuery, cleanQuery, emptyList()))
        } else {
            val cleanStation = rawCommand.replace(Regex("(?i)(radio|wlacz|włącz)"), "").trim()
            playRadioPreset(RadioPreset(cleanStation, cleanStation, emptyList(), emptyList()))
        }
    }

    private fun playRadioPreset(preset: RadioPreset) {
        statusText.text = "⏳ Łączenie ze stacją: ${preset.name}..."
        speak("Włączam ${preset.name}")
        lifecycleScope.launch {
            val apiUrls = withContext(Dispatchers.IO) { fetchRadioBrowserUrls(preset.searchQuery) }
            val allUrls = (preset.fallbackUrls + apiUrls).distinct()
            if (allUrls.isEmpty()) {
                statusText.text = "❌ Nie znaleziono aktywnego strumienia dla: ${preset.name}"
                speak("Nie znaleziono stacji ${preset.name}")
                return@launch
            }
            backupStreams.clear()
            allUrls.drop(1).forEach { backupStreams.add(preset.name to it) }
            delay(900)
            startStream("📻 ${preset.name}", allUrls.first())
        }
    }

    private fun playPodcastPreset(preset: PodcastPreset) {
        statusText.text = "⏳ Szukam najnowszego odcinka: ${preset.name}..."
        speak("Szukam nowego odcinka ${preset.name}")
        lifecycleScope.launch {
            val episode = withContext(Dispatchers.IO) { fetchLatestPodcastEpisode(preset) }
            if (episode == null) {
                statusText.text = "❌ Nie udało się pobrać kanału RSS dla: ${preset.name}"
                speak("Nie znaleziono odcinka ${preset.name}")
                return@launch
            }
            backupStreams.clear()
            delay(900)
            startStream("🎧 ${preset.name}: ${episode.first}", episode.second)
        }
    }

    private fun startStream(displayTitle: String, streamUrl: String) {
        statusText.text = "🔊 Gra teraz:\n$displayTitle"
        val item = MediaItem.Builder()
            .setUri(streamUrl)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(displayTitle).build())
            .build()
        controller?.apply {
            setMediaItem(item)
            prepare()
            play()
        }
    }

    private fun openStreamWithRedirects(urlStr: String): InputStream {
        var currentUrl = urlStr
        for (step in 0 until 5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("User-Agent", "MajsterRadio/1.0")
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

    override fun onDestroy() {
        speechRecognizer?.destroy()
        tts?.shutdown()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }
}
