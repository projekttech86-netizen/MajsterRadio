package pl.majsterradio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import java.util.Locale
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Pojedyncza pozycja radaru „Teraz na antenie (Live RDS)” w Android Auto.
 */
data class CarLiveRadarItem(
    val stationName: String,
    val stationSubtitle: String,
    val streamUrl: String,
    val stationArtworkUrl: String,
    val track: RdsTrackInfo,
    val isCatalogPreset: Boolean
)

/**
 * Dopasowany odcinek podcastu w zakładce „Dopasuj do trasy (15 / 30 / 60 / 60+ min)”.
 */
data class CarRoutePodcastFit(
    val preset: PodcastPreset,
    val episode: EpisodeItem,
    val remainingMinutes: Int,
    val resumeFromMinutes: Int,
    val isOffline: Boolean
)

/**
 * Silnik Co-Pilota K-2049 dla Android Auto:
 * 1. Sekwencja startowa „K-2049 Ignition” (akord Spinnera + powitanie Joi po podłączeniu auta).
 * 2. „⏭ Anty-Reklama” — skok na polską stację, gdzie gra muzyka (bez reklam) + powrót po 3,5 min.
 * 3. „Zero Ciszy w Tunelu i Lesie” — automatyczny fallback na pobrany podcast Offline i powrót online.
 * 4. Skaner „🟢 Teraz na antenie (Live RDS)” oraz filtr „⏱ Dopasuj do trasy”.
 */
object MajsterCarCoPilotEngine {

    private const val ANTI_AD_DURATION_SEC = 210 // 3,5 minuty
    private const val IGNITION_COOLDOWN_MS = 25L * 60L * 1000L
    private const val LIVE_RADAR_CACHE_TTL_MS = 35_000L

    private data class SavedStationSnapshot(
        val name: String,
        val subtitle: String,
        val streamUrl: String,
        val artworkUrl: String,
        val preset: RadioPreset?
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile var isCarSessionConnected: Boolean = false
        private set

    @Volatile var antiAdRemainingSec: Int = 0
        private set

    @Volatile var tunnelFallbackActive: Boolean = false
        private set

    var onHudStateChanged: (() -> Unit)? = null

    private var lastIgnitionRealtimeMs: Long = 0L
    private var antiAdOriginStation: SavedStationSnapshot? = null
    private var antiAdCountdownJob: Job? = null

    private var tunnelOriginStation: SavedStationSnapshot? = null
    private var tunnelMonitorJob: Job? = null
    private var attachedPlayer: Player? = null

    @Volatile private var cachedRadarItems: List<CarLiveRadarItem> = emptyList()
    @Volatile private var cachedRadarTimestampMs: Long = 0L

    private val playerWatchdogListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val ctx = RadioCommander.appContext ?: return
            if (!isCarSessionConnected && !RadioCommander.isCarUiMode(ctx)) return
            if (!RadioCommander.hasActiveInternet(ctx)) {
                triggerTunnelOfflineFallback(ctx)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val ctx = RadioCommander.appContext ?: return
            if (!isCarSessionConnected && !RadioCommander.isCarUiMode(ctx)) return
            if (playbackState == Player.STATE_BUFFERING && !RadioCommander.isPodcastMode) {
                scope.launch {
                    delay(5_500L)
                    val p = RadioCommander.player
                    if (p != null && p.playbackState == Player.STATE_BUFFERING && !RadioCommander.hasActiveInternet(ctx)) {
                        withContext(Dispatchers.Main) {
                            triggerTunnelOfflineFallback(ctx)
                        }
                    }
                }
            }
        }
    }

    /**
     * Podpina lekki strażnik błędu strumienia pod ExoPlayera dla trybu Tunel / Las.
     */
    fun attachPlayerWatchdog(player: Player) {
        if (attachedPlayer === player) return
        attachedPlayer?.removeListener(playerWatchdogListener)
        attachedPlayer = player
        player.addListener(playerWatchdogListener)
    }

    /**
     * Wywoływane w momencie podłączenia Android Auto (Gearhead / Car controller).
     * Uruchamia telemetrię GPS i (raz na trasę) filmową sekwencję „K-2049 Ignition”.
     */
    fun onCarConnected(context: Context) {
        val app = context.applicationContext
        val wasConnected = isCarSessionConnected
        isCarSessionConnected = true
        MajsterCarTelemetryAndBookmarks.startCarTelemetryIfPermitted(app)

        val nowElapsed = SystemClock.elapsedRealtime()
        if (!wasConnected && (lastIgnitionRealtimeMs == 0L || nowElapsed - lastIgnitionRealtimeMs > IGNITION_COOLDOWN_MS)) {
            lastIgnitionRealtimeMs = nowElapsed
            scope.launch {
                playSpinnerIgnitionChord()
                delay(620L)
                if (!RadioCommander.ttsMuted && !JoiAssistant.isSessionActive) {
                    val greeting = buildIgnitionGreeting(app)
                    withContext(Dispatchers.Main) {
                        JoiAssistant.speak(app, greeting)
                    }
                }
            }
        }
    }

    fun onCarDisconnected() {
        isCarSessionConnected = false
        MajsterCarTelemetryAndBookmarks.stopCarTelemetry()
    }

    /**
     * Przycisk „⏭ Anty-Reklama”:
     * - Gdy nieaktywny -> zapamiętuje bieżącą stację, szuka polskiej stacji z potwierdzoną muzyką
     *   w RDS (bez bloku reklamowego) i uruchamia odliczanie 3:30 do automatycznego powrotu.
     * - Gdy odliczanie już trwa -> natychmiast wraca na stację macierzystą.
     */
    fun toggleAntiAdJump(context: Context) {
        val app = context.applicationContext
        if (antiAdRemainingSec > 0 && antiAdOriginStation != null) {
            val origin = antiAdOriginStation
            cancelAntiAdState()
            if (origin != null) {
                restoreStationSnapshot(origin)
                JoiAssistant.speak(app, "Wracam na ${origin.name}.")
            }
            return
        }

        if (RadioCommander.isPodcastMode) {
            RadioCommander.seekRelativeMs(60_000L)
            JoiAssistant.speak(app, "Pomijam minutę reklamy w podcaście.")
            return
        }

        val origin = captureCurrentRadioSnapshot(app) ?: return
        antiAdOriginStation = origin
        antiAdRemainingSec = ANTI_AD_DURATION_SEC
        notifyHudChanged()

        scope.launch {
            val musicTarget = findPlayingMusicStationExcluding(app, origin.name)
            withContext(Dispatchers.Main) {
                if (musicTarget != null) {
                    val preset = Catalog.radios.firstOrNull { it.name.equals(musicTarget.stationName, ignoreCase = true) }
                    if (preset != null) {
                        RadioCommander.playRadioPreset(preset, speakConfirm = false)
                    } else {
                        RadioCommander.playOnlineRadioDirect(
                            name = musicTarget.stationName,
                            subtitle = musicTarget.stationSubtitle,
                            streamUrl = musicTarget.streamUrl,
                            artworkUrl = musicTarget.stationArtworkUrl,
                            speakConfirm = false
                        )
                    }
                    JoiAssistant.speak(
                        app,
                        "Przeczekujemy reklamy na ${musicTarget.stationName}. Wrócę za trzy i pół minuty."
                    )
                } else {
                    RadioCommander.nextRadioPreset(speakConfirm = false)
                    JoiAssistant.speak(
                        app,
                        "Przełączam na ${RadioCommander.currentStationTitle}. Wrócę za trzy i pół minuty."
                    )
                }
            }

            startAntiAdCountdown(app)
        }
    }

    fun cancelAntiAdState() {
        antiAdCountdownJob?.cancel()
        antiAdCountdownJob = null
        antiAdOriginStation = null
        if (antiAdRemainingSec != 0) {
            antiAdRemainingSec = 0
            notifyHudChanged()
        }
    }

    private fun startAntiAdCountdown(app: Context) {
        antiAdCountdownJob?.cancel()
        antiAdCountdownJob = scope.launch {
            var rem = ANTI_AD_DURATION_SEC
            while (isActive && rem > 0) {
                antiAdRemainingSec = rem
                if (rem % 5 == 0 || rem <= 5) {
                    notifyHudChanged()
                }
                delay(1_000L)
                rem--
            }
            if (!isActive) return@launch
            val origin = antiAdOriginStation
            antiAdOriginStation = null
            antiAdRemainingSec = 0
            withContext(Dispatchers.Main) {
                notifyHudChanged()
                if (origin != null && !RadioCommander.isPodcastMode) {
                    restoreStationSnapshot(origin)
                    JoiAssistant.speak(app, "Koniec przerwy reklamowej. Wracam na ${origin.name}.")
                }
            }
        }
    }

    /**
     * Tryb „Zero Ciszy w Tunelu i Lesie”: przełącza zerwane radio online na pobrany podcast Offline
     * i automatycznie przywraca radio po odzyskaniu stabilnego zasięgu.
     */
    private fun triggerTunnelOfflineFallback(context: Context) {
        if (tunnelFallbackActive) return
        val app = context.applicationContext
        val offlineList = MajsterOfflineStore.getAllEntries(app)
        if (offlineList.isEmpty()) return

        val pickedOffline = offlineList.firstOrNull { entry ->
            !PodcastHistoryStore.isEpisodeCompleted(app, entry.audioUrl, entry.episodeTitle)
        } ?: offlineList.first()

        if (!RadioCommander.isPodcastMode) {
            tunnelOriginStation = captureCurrentRadioSnapshot(app)
        }
        tunnelFallbackActive = true
        notifyHudChanged()

        val preset = pickedOffline.toPodcastPreset(app)
        val ep = pickedOffline.toEpisodeItem()
        RadioCommander.playPodcastEpisode(preset, ep, autoResume = true, speakConfirm = false)
        JoiAssistant.speak(app, "Brak zasięgu na trasie. Włączam pobrany odcinek ${preset.name}.")

        tunnelMonitorJob?.cancel()
        tunnelMonitorJob = scope.launch {
            var stableOnlineChecks = 0
            while (isActive && tunnelFallbackActive) {
                delay(6_000L)
                if (RadioCommander.hasActiveInternet(app)) {
                    stableOnlineChecks++
                    if (stableOnlineChecks >= 2) {
                        val origin = tunnelOriginStation
                        tunnelFallbackActive = false
                        tunnelOriginStation = null
                        withContext(Dispatchers.Main) {
                            notifyHudChanged()
                            if (origin != null && RadioCommander.isPodcastMode &&
                                RadioCommander.currentEpisodeItem?.audioUrl == ep.audioUrl
                            ) {
                                restoreStationSnapshot(origin)
                                JoiAssistant.speak(app, "Zasięg wrócił. Przywracam stację ${origin.name}.")
                            }
                        }
                        break
                    }
                } else {
                    stableOnlineChecks = 0
                }
            }
        }
    }

    /**
     * Skanuje na żywo polskie stacje (Ulubione + Katalog) i zwraca te, na których w tej chwili gra konkretny utwór.
     */
    suspend fun scanLiveStationsRadar(context: Context): List<CarLiveRadarItem> = coroutineScope {
        val now = System.currentTimeMillis()
        if (cachedRadarItems.isNotEmpty() && now - cachedRadarTimestampMs < LIVE_RADAR_CACHE_TTL_MS) {
            return@coroutineScope cachedRadarItems
        }

        data class ProbeTarget(
            val name: String,
            val sub: String,
            val url: String,
            val artUrl: String,
            val isCatalog: Boolean
        )

        val targets = ArrayList<ProbeTarget>(18)
        val seen = HashSet<String>()

        FavoritesAndRecentsStore.getFavoriteRadios(context).forEach { fav ->
            val cat = Catalog.radios.firstOrNull { it.name.equals(fav.name, ignoreCase = true) }
            val url = cat?.streamUrl ?: fav.streamUrl
            if (url.startsWith("http") && seen.add(normalizePl(fav.name))) {
                targets.add(ProbeTarget(fav.name, fav.subtitle, url, fav.artworkUrl, cat != null))
            }
        }
        Catalog.radios.forEach { r ->
            if (targets.size < 16 && r.streamUrl.startsWith("http") && seen.add(normalizePl(r.name))) {
                targets.add(ProbeTarget(r.name, r.subtitle, r.streamUrl, r.artworkUrl, true))
            }
        }

        val scanned = targets.map { t ->
            async(Dispatchers.IO) {
                val raw = withTimeoutOrNull(2_400L) {
                    RadioRdsAndTrackArtEngine.probeIcyStreamTitleOnce(t.url)
                }
                val cleanTrack = if (!raw.isNullOrBlank()) {
                    RadioRdsAndTrackArtEngine.parseAndCleanRdsTrack(raw, t.name)
                } else null

                if (cleanTrack != null) {
                    val songArt = RadioRdsAndTrackArtEngine.fetchTrackArtworkUrl(cleanTrack.artist, cleanTrack.title)
                    if (songArt.startsWith("https://")) {
                        OnlineArtworkCache.prefetchUrlsInBackground(context, listOf(songArt), 320)
                    }
                    CarLiveRadarItem(
                        stationName = t.name,
                        stationSubtitle = t.sub,
                        streamUrl = t.url,
                        stationArtworkUrl = t.artUrl,
                        track = if (songArt.isNotBlank()) cleanTrack.copy(artworkUrl = songArt) else cleanTrack,
                        isCatalogPreset = t.isCatalog
                    )
                } else null
            }
        }.awaitAll().filterNotNull()

        if (scanned.isNotEmpty()) {
            cachedRadarItems = scanned
            cachedRadarTimestampMs = System.currentTimeMillis()
        }
        scanned
    }

    /**
     * Dobiera polskie odcinki podcastów (Offline + Ostatnio zaczęte + Ulubione) idealnie pod czas dojazdu.
     * @param bucketId "15", "30", "60" lub "LONG" (60+ min)
     */
    suspend fun findEpisodesForRouteBucket(context: Context, bucketId: String): List<CarRoutePodcastFit> {
        val rangeMin: IntRange = when (bucketId) {
            "15" -> 3..18
            "30" -> 16..35
            "60" -> 34..65
            else -> 60..420
        }

        val fits = ArrayList<CarRoutePodcastFit>()
        val seenUrls = HashSet<String>()

        // 1. Pobrane Offline i rozpoczęte z historii (dostępne od ręki)
        MajsterOfflineStore.getAllEntries(context).forEach { off ->
            val saved = PodcastHistoryStore.getForEpisode(context, off.audioUrl, off.episodeTitle)
            if (saved?.isCompleted == true) return@forEach
            val remMin = computeRemainingMinutes(off.toEpisodeItem(), saved)
            if (remMin in rangeMin && seenUrls.add(off.audioUrl)) {
                fits.add(
                    CarRoutePodcastFit(
                        preset = off.toPodcastPreset(context),
                        episode = off.toEpisodeItem(),
                        remainingMinutes = remMin,
                        resumeFromMinutes = ((saved?.positionMs ?: 0L) / 60_000L).toInt(),
                        isOffline = true
                    )
                )
            }
        }

        PodcastHistoryStore.getAll(context).take(25).forEach { s ->
            if (s.isCompleted || s.audioUrl.isBlank()) return@forEach
            val ep = EpisodeItem(s.episodeTitle, s.audioUrl, durationMs = s.durationMs, artworkUrl = s.artworkUrl)
            val remMin = computeRemainingMinutes(ep, s)
            if (remMin in rangeMin && seenUrls.add(s.audioUrl)) {
                val preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(context, s.podcastName, s.artworkUrl)
                fits.add(
                    CarRoutePodcastFit(
                        preset = preset,
                        episode = ep,
                        remainingMinutes = remMin,
                        resumeFromMinutes = (s.positionMs / 60_000L).toInt(),
                        isOffline = MajsterOfflineStore.isDownloaded(context, s.audioUrl)
                    )
                )
            }
        }

        // 2. Świeże odcinki z ulubionych polskich kanałów
        val favChannels = FavoritesAndRecentsStore.getFavoritePodcastsList(context).ifEmpty { Catalog.podcasts.take(5) }
        for (pod in favChannels.take(6)) {
            val eps = RadioCommander.getCachedEpisodesInstant(pod.name)
                ?: if (RadioCommander.hasActiveInternet(context)) RadioCommander.fetchPodcastEpisodesList(pod, maxCount = 18)
                else emptyList()

            for (ep in eps.take(12)) {
                if (!seenUrls.contains(ep.audioUrl)) {
                    val saved = PodcastHistoryStore.getForEpisode(context, ep.audioUrl, ep.title)
                    if (saved?.isCompleted == true) continue
                    val remMin = computeRemainingMinutes(ep, saved)
                    if (remMin in rangeMin && seenUrls.add(ep.audioUrl)) {
                        fits.add(
                            CarRoutePodcastFit(
                                preset = pod,
                                episode = ep,
                                remainingMinutes = remMin,
                                resumeFromMinutes = ((saved?.positionMs ?: 0L) / 60_000L).toInt(),
                                isOffline = MajsterOfflineStore.isDownloaded(context, ep.audioUrl)
                            )
                        )
                    }
                }
            }
            if (fits.size >= 24) break
        }

        return fits.sortedWith(
            compareByDescending<CarRoutePodcastFit> { it.isOffline }
                .thenByDescending { it.resumeFromMinutes > 0 }
                .thenBy { it.remainingMinutes }
        ).take(25)
    }

    private fun computeRemainingMinutes(ep: EpisodeItem, saved: SavedProgress?): Int {
        val totalMs = when {
            ep.durationMs > 0L -> ep.durationMs
            (saved?.durationMs ?: 0L) > 0L -> saved!!.durationMs
            else -> {
                val m = Regex("(\\d{1,3})\\s*min").find(ep.durationLabel.lowercase(Locale.ROOT))
                    ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                m * 60_000L
            }
        }
        if (totalMs <= 0L) return 0
        val posMs = (saved?.positionMs ?: 0L).coerceIn(0L, totalMs)
        return ((totalMs - posMs) / 60_000L).toInt().coerceAtLeast(1)
    }

    private suspend fun findPlayingMusicStationExcluding(context: Context, excludedName: String): CarLiveRadarItem? {
        val radar = scanLiveStationsRadar(context)
        val normEx = normalizePl(excludedName)
        return radar.firstOrNull { normalizePl(it.stationName) != normEx }
    }

    private fun captureCurrentRadioSnapshot(context: Context): SavedStationSnapshot? {
        val curName = RadioCommander.currentStationTitle.trim()
        if (curName.isBlank()) return null
        val preset = Catalog.radios.firstOrNull { it.name.equals(curName, ignoreCase = true) }
        if (preset != null) {
            return SavedStationSnapshot(preset.name, preset.subtitle, preset.streamUrl, preset.artworkUrl, preset)
        }
        val rec = FavoritesAndRecentsStore.getRecentRadios(context).firstOrNull {
            it.name.equals(curName, ignoreCase = true)
        }
        val url = rec?.streamUrl.orEmpty()
        return if (url.startsWith("http")) {
            SavedStationSnapshot(curName, rec?.subtitle.orEmpty(), url, rec?.artworkUrl.orEmpty(), null)
        } else {
            val fallback = Catalog.radios.first()
            SavedStationSnapshot(fallback.name, fallback.subtitle, fallback.streamUrl, fallback.artworkUrl, fallback)
        }
    }

    private fun restoreStationSnapshot(snap: SavedStationSnapshot) {
        if (snap.preset != null) {
            RadioCommander.playRadioPreset(snap.preset, speakConfirm = false)
        } else if (snap.streamUrl.startsWith("http")) {
            RadioCommander.playOnlineRadioDirect(
                name = snap.name,
                subtitle = snap.subtitle,
                streamUrl = snap.streamUrl,
                artworkUrl = snap.artworkUrl,
                speakConfirm = false
            )
        }
    }

    private fun buildIgnitionGreeting(context: Context): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val hello = when (hour) {
            in 5..11 -> "Dzień dobry."
            in 12..17 -> "Witaj na pokładzie."
            else -> "Dobry wieczór."
        }
        val offlineCount = MajsterOfflineStore.getAllEntries(context).size
        val unfinished = PodcastHistoryStore.getAll(context).firstOrNull { !it.isCompleted && it.positionMs >= 30_000L }

        return buildString {
            append("$hello System dwa tysiące czterdzieści dziewięć gotowy. ")
            if (unfinished != null && unfinished.remainingMs >= 120_000L) {
                val remMin = (unfinished.remainingMs / 60_000L).coerceAtLeast(2L)
                append("W pamięci czeka ${unfinished.podcastName}, zostało $remMin minut. ")
            } else if (offlineCount > 0) {
                append("W schowku offline mamy $offlineCount odcinków. ")
            }
            append("Szerokiej drogi.")
        }
    }

    /**
     * Syntezuje ciepły, analogowo-futurystyczny akord startowy Spinnera K-2049 (B3 + F#4 + A4 + D5).
     */
    private fun playSpinnerIgnitionChord() {
        runCatching {
            val sr = 24_000
            val durSec = 1.05
            val totalSamples = (sr * durSec).toInt()
            val pcm = ShortArray(totalSamples)
            val notes = doubleArrayOf(246.94, 369.99, 440.00, 587.33)

            for (i in 0 until totalSamples) {
                val t = i.toDouble() / sr
                val attack = (t / 0.14).coerceIn(0.0, 1.0)
                val decay = exp(-2.3 * (t - 0.10).coerceAtLeast(0.0))
                var v = 0.0
                for ((idx, freq) in notes.withIndex()) {
                    val entryDelay = idx * 0.075
                    if (t >= entryDelay) {
                        val localT = t - entryDelay
                        val localEnv = ((localT / 0.08).coerceIn(0.0, 1.0)) * exp(-2.5 * localT)
                        v += sin(2.0 * PI * freq * localT) * localEnv * 0.24
                    }
                }
                val sample = (v * attack * (0.45 + 0.55 * decay) * Short.MAX_VALUE * 0.72)
                    .toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                pcm[i] = sample.toShort()
            }

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            track.write(pcm, 0, pcm.size)
            track.play()
            mainHandler.postDelayed({ runCatching { track.release() } }, 1_300L)
        }
    }

    private fun notifyHudChanged() {
        mainHandler.post {
            onHudStateChanged?.invoke()
            RadioCommander.onLiveMetadataChanged?.invoke()
        }
    }
}
