package pl.majsterradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.AudioManager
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
import android.util.Xml
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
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
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import java.util.Locale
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
            "W RYTMIE HITÓW", "#FFAB00", "VOX FM",
            listOf(
                "https://ic1.smcdn.pl/3990-1.mp3",
                "https://ic2.smcdn.pl/3990-1.mp3",
                "https://radio.stream.smcdn.pl/icradio-p/3990-1.aac/playlist.m3u8"
            ),
            listOf("vox", "woks", "voks", "vox fm")
        ),
        RadioPreset(
            "Meloradio", "melo", "MELO", "#9C27B0", "#FFD54F",
            "ŁAGODNE PRZEBOJE", "#E040FB", "Meloradio",
            listOf(
                "https://ml.cdn.eurozet.pl/mel-net.mp3",
                "https://n-4-2.dcs.redcdn.pl/sc/o2/Eurozet/live/meloradio.livx"
            ),
            listOf("melo", "meloradio", "melo radio")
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
            "Astrofaza", "ASTRO", "FAZA", "#1A103C", "#090617", "#B388FF",
            "TERMINAL WALLACE • KOSMOS",
            listOf("https://anchor.fm/s/4b58f7dc/podcast/rss"),
            "Astrofaza",
            listOf("astrofaza", "astro faza", "kosmos")
        ),
        PodcastPreset(
            "Radio Naukowe", "RADIO", "NAUKOWE", "#072B2E", "#041417", "#00E5FF",
            "TERMINAL WALLACE • NAUKA",
            listOf("https://radionaukowe.pl/feed/podcast/"),
            "Radio Naukowe Karolina Głowacka",
            listOf("radio naukowe", "naukowe", "glowacka")
        ),
        PodcastPreset(
            "Dział Zagraniczny", "DZIAŁ", "ZAGR.", "#381B08", "#170A03", "#FF9100",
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

object CarArtGenerator {
    private val cache = mutableMapOf<String, ByteArray>()

    fun getPngBytes(key: String, top: String, bot: String, bg1Hex: String, bg2Hex: String, accentHex: String): ByteArray {
        cache[key]?.let { return it }
        val size = 320
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        p.shader = LinearGradient(
            0f, 0f, size.toFloat(), size.toFloat(),
            Color.parseColor(bg1Hex), Color.parseColor(bg2Hex), Shader.TileMode.CLAMP
        )
        c.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 44f, 44f, p)
        p.shader = null

        p.style = Paint.Style.STROKE
        p.strokeWidth = 8f
        p.color = Color.parseColor(accentHex)
        c.drawRoundRect(RectF(12f, 12f, size - 12f, size - 12f), 36f, 36f, p)

        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        p.color = Color.WHITE

        if (bot.isBlank() || bot == "FM") {
            p.textSize = if (top.length <= 3) 104f else 74f
            c.drawText(top, size / 2f, size * 0.56f, p)
            p.color = Color.parseColor(accentHex)
            p.textSize = 30f
            c.drawText("K-2049 • AUDIO", size / 2f, size * 0.80f, p)
        } else {
            p.textSize = 52f
            c.drawText(top.take(8), size / 2f, size * 0.46f, p)
            p.color = Color.parseColor(accentHex)
            p.textSize = 44f
            c.drawText(bot.take(9), size / 2f, size * 0.66f, p)
        }

        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 92, bos)
        val bytes = bos.toByteArray()
        cache[key] = bytes
        return bytes
    }
}

object RadioCommander {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    var appContext: Context? = null
    var player: ExoPlayer? = null

    var channelTitle: String = "SPINNER K-2049"
    var statusDetail: String = "Hologram Joi K-2049 gotowy. Kliknij 🎙️ MÓW."
    var frequencyTag: String = "98.4 MHZ"
    var activeId: String = ""
    var isPlaying: Boolean = false
    var guardEnabled: Boolean = false
    var guardStatusText: String = "WYŁ. • ZGAŚ EKRAN"
    var ttsMuted: Boolean = false
    var userGain: Float = 0.88f

    var currentPodcastPreset: PodcastPreset? = null
    var currentEpisodeItem: EpisodeItem? = null
    private var currentStreamQueue: List<String> = emptyList()
    private var currentStreamIndex: Int = 0
    private var isDucked: Boolean = false

    private val episodesMemoryCache = mutableMapOf<String, List<EpisodeItem>>()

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
            JoiAssistant.init(app)
            mainHandler.postDelayed(progressSaveRunnable, 2000L)
        }
    }

    fun notifyUiState() {
        mainHandler.post { onStateChanged?.invoke() }
    }

    @OptIn(UnstableApi::class)
    fun ensurePlayer(context: Context): ExoPlayer {
        init(context)
        player?.let { return it }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0 (Linux; Android 14) MajsterRadio/2.2")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12000)
            .setReadTimeoutMs(15000)

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val exo = ExoPlayer.Builder(context.applicationContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context.applicationContext).setDataSourceFactory(httpFactory))
            .setAudioAttributes(audioAttrs, false)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.volume = userGain
        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (!playing) saveSnapshotNow()
                onStateChanged?.invoke()
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                if (currentPodcastPreset == null) {
                    val liveTrack = mediaMetadata.title?.toString()?.trim().orEmpty()
                    if (liveTrack.length > 2 && !liveTrack.equals(channelTitle, ignoreCase = true)) {
                        statusDetail = "NA ŻYWO: $liveTrack"
                        onStateChanged?.invoke()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (currentStreamIndex + 1 < currentStreamQueue.size) {
                    currentStreamIndex++
                    statusDetail = "Przełączanie na zapasowy nadajnik (#${currentStreamIndex + 1})..."
                    onStateChanged?.invoke()
                    playUrlInternal(
                        url = currentStreamQueue[currentStreamIndex],
                        title = channelTitle,
                        sub = frequencyTag,
                        artBytes = null,
                        seekMs = 0L
                    )
                } else {
                    isPlaying = false
                    statusDetail = "Błąd strumienia — wybierz inną stację lub sprawdź zasięg."
                    onStateChanged?.invoke()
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
        try {
            androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, PlaybackService::class.java))
        } catch (_: Throwable) {}
    }

    fun setGain(gain: Float) {
        userGain = gain.coerceIn(0.05f, 1.0f)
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
        mainHandler.post {
            player?.volume = if (ducked) (userGain * 0.16f).coerceAtLeast(0.04f) else userGain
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
        if (!ttsMuted && text.isNotBlank()) {
            JoiAssistant.speak(text, withChime = false)
        }
    }

    fun updateStatus(title: String, detail: String) {
        channelTitle = title
        statusDetail = detail
        notifyUiState()
    }

    private fun playUrlInternal(url: String, title: String, sub: String, artBytes: ByteArray?, seekMs: Long) {
        val ctx = appContext ?: return
        ensurePlaybackServiceRunning()
        val exo = ensurePlayer(ctx)

        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(sub)
            .setDisplayTitle(title)
            .setSubtitle(sub)

        if (artBytes != null) {
            metaBuilder.setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        val item = MediaItem.Builder()
            .setMediaId(url)
            .setUri(Uri.parse(url))
            .setMediaMetadata(metaBuilder.build())
            .build()

        exo.setMediaItem(item)
        exo.prepare()
        exo.volume = if (isDucked) (userGain * 0.16f).coerceAtLeast(0.04f) else userGain
        if (seekMs > 3000L) exo.seekTo(seekMs)
        exo.play()
    }

    fun togglePlayPause() {
        val ctx = appContext ?: return
        val exo = ensurePlayer(ctx)
        if (exo.isPlaying) {
            saveSnapshotNow()
            exo.pause()
            statusDetail = "Wstrzymano transmisję (pozycja zapisana)"
        } else {
            if (exo.currentMediaItem != null) {
                exo.play()
                statusDetail = "Wznowiono odbiór"
            } else {
                playRadioPreset(Catalog.radios[0])
            }
        }
        onStateChanged?.invoke()
    }

    fun playRadioPreset(preset: RadioPreset, speakConfirm: Boolean = true) {
        saveSnapshotNow()
        currentPodcastPreset = null
        currentEpisodeItem = null
        activeId = "R:${preset.name}"
        frequencyTag = "FM • ${preset.code.uppercase(Locale.ROOT)}"
        updateStatus(preset.name, "Łączenie z nadajnikiem ${preset.name}...")
        if (speakConfirm) speak("Włączam ${preset.name}")

        val art = CarArtGenerator.getPngBytes(
            "R_${preset.name}", preset.code, "FM", preset.badgeBgHex, "#10141D", preset.subtitleHex
        )

        scope.launch {
            val dynamic = withContext(Dispatchers.IO) { fetchRadioBrowserUrls(preset.searchQuery) }
            val allUrls = (preset.directUrls + dynamic).distinct()
            currentStreamQueue = allUrls
            currentStreamIndex = 0
            statusDetail = "${preset.subtitle} • TRANSMISJA LIVE"
            onStateChanged?.invoke()
            playUrlInternal(allUrls.first(), preset.name, preset.subtitle, art, 0L)
        }
    }

    fun playOnlineRadioByName(query: String, speakConfirm: Boolean = false) {
        val norm = JoiAssistant.normalizePl(query)
        val matchedPreset = Catalog.radios.firstOrNull { r ->
            JoiAssistant.normalizePl(r.name).contains(norm) || r.keywords.any { norm.contains(it) }
        }
        if (matchedPreset != null) {
            playRadioPreset(matchedPreset, speakConfirm = speakConfirm)
            return
        }

        saveSnapshotNow()
        currentPodcastPreset = null
        currentEpisodeItem = null
        activeId = ""
        frequencyTag = "ONLINE • SCAN"
        updateStatus(query.uppercase(Locale("pl", "PL")), "Wyszukiwanie stacji $query...")

        scope.launch {
            val urls = withContext(Dispatchers.IO) { fetchRadioBrowserUrls(query) }
            if (urls.isNotEmpty()) {
                currentStreamQueue = urls
                currentStreamIndex = 0
                statusDetail = "STACJA ONLINE • NA ŻYWO"
                onStateChanged?.invoke()
                playUrlInternal(urls.first(), query.uppercase(Locale("pl", "PL")), "Polskie Radio Online", null, 0L)
            } else {
                updateStatus("BRAK SYGNAŁU", "Nie znaleziono stacji: $query")
            }
        }
    }

    fun nextRadioPreset(speakConfirm: Boolean = false) {
        val curIdx = Catalog.radios.indexOfFirst { "R:${it.name}" == activeId }
        val next = Catalog.radios[(curIdx + 1) % Catalog.radios.size]
        playRadioPreset(next, speakConfirm = speakConfirm)
    }

    fun prevRadioPreset(speakConfirm: Boolean = false) {
        val curIdx = Catalog.radios.indexOfFirst { "R:${it.name}" == activeId }.let { if (it < 0) 0 else it }
        val prev = Catalog.radios[(curIdx - 1 + Catalog.radios.size) % Catalog.radios.size]
        playRadioPreset(prev, speakConfirm = speakConfirm)
    }

    suspend fun fetchPodcastEpisodesList(preset: PodcastPreset): List<EpisodeItem> {
        episodesMemoryCache[preset.name]?.takeIf { it.isNotEmpty() }?.let { return it }
        val list = withContext(Dispatchers.IO) {
            val feeds = mutableListOf<String>()
            feeds.addAll(preset.rssUrls)
            findFeedViaItunes(preset.itunesQuery)?.let { if (!feeds.contains(it)) feeds.add(0, it) }
            for (feed in feeds) {
                val parsed = parseAllEpisodesFromRss(feed, maxCount = 28)
                if (parsed.isNotEmpty()) return@withContext parsed
            }
            emptyList()
        }
        if (list.isNotEmpty()) episodesMemoryCache[preset.name] = list
        return list
    }

    fun playPodcastEpisode(preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = true) {
        saveSnapshotNow()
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
        val next = Catalog.podcasts[(idx + 1) % Catalog.podcasts.size]
        playPodcastLatest(next, speakConfirm = false)
    }

    fun applyJoiDecision(d: JoiAssistant.JoiDecision) {
        val normTarget = JoiAssistant.normalizePl(d.target)
        mainHandler.post {
            when (d.action) {
                "play_station" -> {
                    if (d.target.isBlank()) playRadioPreset(Catalog.radios.first(), speakConfirm = false)
                    else playOnlineRadioByName(d.target, speakConfirm = false)
                }
                "next_station" -> nextRadioPreset(speakConfirm = false)
                "prev_station" -> prevRadioPreset(speakConfirm = false)
                "play_podcast" -> {
                    val pod = Catalog.podcasts.firstOrNull { p ->
                        JoiAssistant.normalizePl(p.name).contains(normTarget) ||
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
                "next_podcast" -> nextPodcastPreset()
                "pause" -> {
                    saveSnapshotNow()
                    player?.pause()
                    onStateChanged?.invoke()
                }
                "resume" -> {
                    val ctx = appContext ?: return@post
                    val exo = ensurePlayer(ctx)
                    if (exo.currentMediaItem != null) exo.play() else playRadioPreset(Catalog.radios.first(), false)
                    onStateChanged?.invoke()
                }
                "seek_forward" -> seekRelativeMs(60_000L)
                "seek_backward" -> seekRelativeMs(-30_000L)
                "volume_up" -> adjustVolumePercent((userGain * 100f).roundToInt() + 20)
                "volume_down" -> adjustVolumePercent((userGain * 100f).roundToInt() - 20)
                "volume_set" -> if (d.volume in 5..100) adjustVolumePercent(d.volume)
            }
        }
    }

    fun processVoiceCommand(rawText: String) {
        val norm = JoiAssistant.normalizePl(rawText)
        if (norm.isBlank()) return

        if (norm.contains("glosniej") || norm.contains("podglos")) {
            val nextPct = ((userGain * 100f).roundToInt() + 20).coerceAtMost(100)
            adjustVolumePercent(nextPct)
            speak("Podnoszę głośność do $nextPct procent")
            return
        }
        if (norm.contains("ciszej") || norm.contains("scisz")) {
            val nextPct = ((userGain * 100f).roundToInt() - 20).coerceAtLeast(10)
            adjustVolumePercent(nextPct)
            speak("Ściszam do $nextPct procent")
            return
        }
        Regex("(\\d{1,3})\\s*(procent|%)").find(rawText.lowercase(Locale.ROOT))?.let { m ->
            val pct = m.groupValues[1].toIntOrNull()
            if (pct != null && pct in 5..100) {
                adjustVolumePercent(pct)
                speak("Ustawiam głośność na $pct procent")
                return
            }
        }

        if (norm.contains("stop") || norm.contains("pauza") || norm.contains("zatrzymaj")) {
            saveSnapshotNow()
            player?.pause()
            updateStatus(channelTitle, "Zatrzymano głosowo")
            speak("Zatrzymuję")
            return
        }
        if (norm == "graj" || norm == "wznow" || norm == "start") {
            player?.play()
            speak("Wznawiam")
            return
        }
        if (norm.contains("przewin") || norm.contains("dalej")) {
            seekRelativeMs(60000L)
            speak("Przewijam o minutę do przodu")
            return
        }
        if (norm.contains("cofnij")) {
            seekRelativeMs(-30000L)
            speak("Cofam o trzydzieści sekund")
            return
        }

        for (pod in Catalog.podcasts) {
            if (pod.keywords.any { norm.contains(it) }) {
                playPodcastLatest(pod)
                return
            }
        }
        for (rad in Catalog.radios) {
            if (rad.keywords.any { norm.contains(it) }) {
                playRadioPreset(rad)
                return
            }
        }

        val cleaned = norm
            .replace("majster", "").replace("joi", "").replace("wlacz", "")
            .replace("pusc", "").replace("odtworz", "").replace("nastaw", "").trim()

        if (cleaned.contains("podcast")) {
            val q = cleaned.replace("podcast", "").trim().ifBlank { "Astrofaza" }
            playPodcastLatest(
                PodcastPreset(q, q.take(6).uppercase(Locale.ROOT), "PODCAST", "#1B1F2B", "#0B0E14", "#FF8A00", "WYSZUKIWANIE GŁOSOWE", emptyList(), q, emptyList())
            )
            return
        }
        if (cleaned.length >= 3) {
            playOnlineRadioByName(cleaned, speakConfirm = true)
        }
    }

    private fun fetchRadioBrowserUrls(query: String): List<String> {
        val mirrors = listOf("de1.api.radio-browser.info", "fi1.api.radio-browser.info", "at1.api.radio-browser.info")
        val enc = URLEncoder.encode(query, "UTF-8")
        val found = mutableListOf<String>()
        for (host in mirrors) {
            try {
                val url = "https://$host/json/stations/search?name=$enc&countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=5"
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.2").build()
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
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.2").build()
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
                .header("User-Agent", "Mozilla/5.0 MajsterRadio/2.2")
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
                            epDate = parser.nextText().trim().take(16)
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

    companion object {
        private const val ROOT_ID = "root_k2049"
        private const val TAB_RADIOS = "tab_radios"
        private const val TAB_PODCASTS = "tab_podcasts"
        private const val TAB_HISTORY = "tab_history"
    }

    override fun onCreate() {
        super.onCreate()
        val player = RadioCommander.ensurePlayer(this)

        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val callback = object : MediaLibraryService.MediaLibrarySession.Callback {
            override fun onGetLibraryRoot(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<MediaItem>> {
                val rootExtras = Bundle().apply {
                    putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 1)
                    putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 2)
                }
                val rootItem = MediaItem.Builder()
                    .setMediaId(ROOT_ID)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle("MajsterRadio K-2049")
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setExtras(rootExtras)
                            .build()
                    )
                    .build()
                return Futures.immediateFuture(LibraryResult.ofItem(rootItem, LibraryParams.Builder().setExtras(rootExtras).build()))
            }

            override fun onGetChildren(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                val items = mutableListOf<MediaItem>()
                when (parentId) {
                    ROOT_ID -> {
                        items.add(browsableFolder(TAB_RADIOS, "Stacje Radiowe FM", "Polskie stacje na żywo", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS))
                        items.add(browsableFolder(TAB_PODCASTS, "Kanały Podcastowe", "Wybierz kanał i odcinek", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS))
                        items.add(browsableFolder(TAB_HISTORY, "Ostatnio Słuchane", "Wznów przerwany odcinek", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED))
                    }
                    TAB_RADIOS -> {
                        Catalog.radios.forEach { r ->
                            val art = CarArtGenerator.getPngBytes("R_${r.name}", r.code, "FM", r.badgeBgHex, "#10141D", r.subtitleHex)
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
                            items.add(
                                MediaItem.Builder()
                                    .setMediaId("pod_latest:${p.name}")
                                    .setMediaMetadata(
                                        MediaMetadata.Builder()
                                            .setTitle(p.name)
                                            .setSubtitle("Odtwórz najnowszy • ${p.subtitle}")
                                            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                            .setIsBrowsable(false)
                                            .setIsPlayable(true)
                                            .build()
                                    )
                                    .build()
                            )
                        }
                    }
                    TAB_HISTORY -> {
                        PodcastHistoryStore.getAll(this@PlaybackService).take(12).forEachIndexed { idx, s ->
                            val min = (s.positionMs / 60000L).coerceAtLeast(1L)
                            items.add(
                                MediaItem.Builder()
                                    .setMediaId("saved:$idx")
                                    .setMediaMetadata(
                                        MediaMetadata.Builder()
                                            .setTitle(s.episodeTitle)
                                            .setSubtitle("${s.podcastName} • od ${min} min")
                                            .setIsBrowsable(false)
                                            .setIsPlayable(true)
                                            .build()
                                    )
                                    .build()
                            )
                        }
                    }
                }
                return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
            ): ListenableFuture<MutableList<MediaItem>> {
                val req = mediaItems.firstOrNull()
                val id = req?.mediaId.orEmpty()
                val searchQuery = req?.requestMetadata?.searchQuery

                Handler(Looper.getMainLooper()).post {
                    when {
                        !searchQuery.isNullOrBlank() -> {
                            if (JoiAssistant.hasApiKey(this@PlaybackService)) {
                                JoiAssistant.handleTypedCommand(this@PlaybackService, searchQuery)
                            } else {
                                RadioCommander.processVoiceCommand(searchQuery)
                            }
                        }
                        id.startsWith("radio:") -> {
                            val name = id.removePrefix("radio:")
                            Catalog.radios.firstOrNull { it.name == name }?.let {
                                RadioCommander.playRadioPreset(it, speakConfirm = false)
                            }
                        }
                        id.startsWith("pod_latest:") -> {
                            val name = id.removePrefix("pod_latest:")
                            Catalog.podcasts.firstOrNull { it.name == name }?.let {
                                RadioCommander.playPodcastLatest(it, speakConfirm = false)
                            }
                        }
                        id.startsWith("saved:") -> {
                            val idx = id.removePrefix("saved:").toIntOrNull() ?: 0
                            PodcastHistoryStore.getAll(this@PlaybackService).getOrNull(idx)?.let {
                                RadioCommander.resumeSavedPodcast(it)
                            }
                        }
                    }
                }
                return Futures.immediateFuture(mutableListOf())
            }

            override fun onSearch(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                Handler(Looper.getMainLooper()).post {
                    if (JoiAssistant.hasApiKey(this@PlaybackService)) {
                        JoiAssistant.handleTypedCommand(this@PlaybackService, query)
                    } else {
                        RadioCommander.processVoiceCommand(query)
                    }
                }
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }
        }

        mediaLibrarySession = MediaLibraryService.MediaLibrarySession.Builder(this, player, callback)
            .setSessionActivity(openAppIntent)
            .build()
    }

    private fun browsableFolder(id: String, title: String, sub: String, mediaType: Int): MediaItem =
        MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(sub)
                    .setMediaType(mediaType)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build()
            )
            .build()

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
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
            .setContentText("Zawołaj z daleka: „Hej Joi, włącz Eska” lub „Joi, głośniej”")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        startForeground(2049, notif)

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

            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sr,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            } catch (_: SecurityException) {
                updateGuardUi("BRAK UPRAWNIEŃ MIKROFONU")
                return@Thread
            }

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                updateGuardUi("MIKROFON ZAJĘTY")
                return@Thread
            }

            val aec = runCatching {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
            }.getOrNull()
            val ns = runCatching {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
            }.getOrNull()

            val frame = ShortArray(1024)
            val preRoll = ArrayDeque<ShortArray>(8)
            val burstSamples = ArrayList<Short>(sr * 5)
            var rollingFloor = 0.012f
            var inBurst = false
            var quietFrames = 0
            var lastTriggerMs = 0L

            try {
                rec.startRecording()
                while (running && !Thread.currentThread().isInterrupted) {
                    if (JoiAssistant.isBusyListeningOrSpeaking) {
                        Thread.sleep(120)
                        continue
                    }

                    val n = rec.read(frame, 0, frame.size)
                    if (n <= 0) continue

                    var sumSq = 0.0
                    for (i in 0 until n) {
                        val v = frame[i] / 32768.0
                        sumSq += v * v
                    }
                    val rms = sqrt(sumSq / n).toFloat()

                    if (!inBurst) {
                        rollingFloor = (rollingFloor * 0.96f + rms * 0.04f).coerceIn(0.008f, 0.08f)
                        if (preRoll.size >= 6) preRoll.removeFirst()
                        preRoll.addLast(frame.copyOf(n))

                        val now = System.currentTimeMillis()
                        if (rms > (rollingFloor * 2.6f).coerceAtLeast(0.028f) && now - lastTriggerMs > 4000L) {
                            inBurst = true
                            quietFrames = 0
                            burstSamples.clear()
                            preRoll.forEach { chunk -> for (s in chunk) burstSamples.add(s) }
                        }
                    } else {
                        for (i in 0 until n) burstSamples.add(frame[i])
                        if (rms < (rollingFloor * 1.6f).coerceAtLeast(0.018f)) {
                            quietFrames++
                        } else {
                            quietFrames = 0
                        }

                        if (quietFrames >= 10 || burstSamples.size >= sr * 4) {
                            inBurst = false
                            val captured = burstSamples.toShortArray()
                            burstSamples.clear()
                            if (captured.size in (sr / 2)..(sr * 5)) {
                                lastTriggerMs = System.currentTimeMillis()
                                serviceScope.launch {
                                    JoiAssistant.handleStandbyBurstPcm(applicationContext, captured)
                                }
                            }
                        }
                    }
                }
            } catch (_: InterruptedException) {
            } finally {
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { rec.stop(); rec.release() }
            }
        }.apply { start() }
    }

    override fun onDestroy() {
        running = false
        workerThread?.interrupt()
        RadioCommander.guardEnabled = false
        RadioCommander.guardStatusText = "WYŁ. • ZGAŚ EKRAN"
        RadioCommander.setAudioDucked(false)
        RadioCommander.onStateChanged?.invoke()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
