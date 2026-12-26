package pl.majsterradio

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineExceptionHandler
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
import java.util.Locale

data class CarLiveRadarItem(
    val stationName: String,
    val stationSubtitle: String,
    val streamUrl: String,
    val stationArtworkUrl: String,
    val track: RdsTrackInfo,
    val isCatalogPreset: Boolean
)

data class CarRoutePodcastFit(
    val preset: PodcastPreset,
    val episode: EpisodeItem,
    val remainingMinutes: Int,
    val resumeFromMinutes: Int,
    val isOffline: Boolean
)

/**
 * Silnik Co-Pilota K-2049 dla Android Auto (z wbudowanym Hotfixem wątku Main):
 * 1. Startup Android Auto: odtwarza wyłącznie oryginalny dźwięk `res/raw/joi_startup.mp3` (bez mówionego TTS),
 *    a kolejne wywołania Joi w trakcie jazdy grają krótki syntetyczny akord Emanatora.
 * 2. „⏭ Anty-Reklama” — przeskok na stację z muzyką w RDS + powrót po 3,5 min.
 * 3. „Zero Ciszy w Tunelu i Lesie” — bezpieczny wątkowo fallback na pobrany podcast Offline.
 * 4. Skaner „🟢 Teraz na antenie (Live RDS)” oraz filtr „⏱ Dopasuj do trasy”.
 */
object MajsterCarCoPilotEngine {

    private const val PREF_COPILOT = "k2049_car_copilot_prefs"
    private const val KEY_LAST_IGNITION_EPOCH = "last_ignition_epoch_ms"
    private const val ANTI_AD_DURATION_SEC = 210
    private const val IGNITION_COOLDOWN_MS = 25L * 60L * 1000L
    private const val LIVE_RADAR_CACHE_TTL_MS = 35_000L

    private data class SavedStationSnapshot(
        val name: String,
        val subtitle: String,
        val streamUrl: String,
        val artworkUrl: String,
        val preset: RadioPreset?
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val safeErrorHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + safeErrorHandler)

    @Volatile var isCarSessionConnected: Boolean = false
        private set

    @Volatile var antiAdRemainingSec: Int = 0
        private set

    @Volatile var tunnelFallbackActive: Boolean = false
        private set

    var onHudStateChanged: (() -> Unit)? = null

    private var bufferingCheckJob: Job? = null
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
                mainHandler.post { triggerTunnelOfflineFallback(ctx) }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val ctx = RadioCommander.appContext ?: return
            if (!isCarSessionConnected && !RadioCommander.isCarUiMode(ctx)) return

            bufferingCheckJob?.cancel()
            if (playbackState == Player.STATE_BUFFERING && !RadioCommander.isPodcastMode) {
                bufferingCheckJob = scope.launch {
                    delay(8_500L)
                    if (!RadioCommander.hasActiveInternet(ctx)) {
                        withContext(Dispatchers.Main) {
                            val p = RadioCommander.player
                            if (p != null &&
                                p.playbackState == Player.STATE_BUFFERING &&
                                !RadioCommander.isPodcastMode &&
                                !RadioCommander.hasActiveInternet(ctx)
                            ) {
                                triggerTunnelOfflineFallback(ctx)
                            }
                        }
                    }
                }
            }
        }
    }

    fun attachPlayerWatchdog(player: Player) {
        mainHandler.post {
            runCatching {
                if (attachedPlayer === player) return@post
                attachedPlayer?.removeListener(playerWatchdogListener)
                attachedPlayer = player
                player.addListener(playerWatchdogListener)
            }
        }
    }

    /**
     * Wywoływane przy podłączeniu Android Auto: uruchamia telemetrię GPS oraz (raz na trasę)
     * odtwarza oryginalny dźwięk startowy `joi_startup.mp3` bez głosowego powitania TTS.
     */
    fun onCarConnected(context: Context) {
        val app = context.applicationContext
        val wasConnected = isCarSessionConnected
        isCarSessionConnected = true
        MajsterCarTelemetryAndBookmarks.startCarTelemetryIfPermitted(app)

        val prefs = app.getSharedPreferences(PREF_COPILOT, Context.MODE_PRIVATE)
        val lastEpoch = prefs.getLong(KEY_LAST_IGNITION_EPOCH, 0L)
        val nowEpoch = System.currentTimeMillis()

        if (!wasConnected && (lastEpoch == 0L || nowEpoch - lastEpoch > IGNITION_COOLDOWN_MS)) {
            prefs.edit().putLong(KEY_LAST_IGNITION_EPOCH, nowEpoch).apply()
            JoiVoiceEngine.playCarWelcomeStartupSound(app)
        }
    }

    fun onCarDisconnected() {
        isCarSessionConnected = false
        bufferingCheckJob?.cancel()
        MajsterCarTelemetryAndBookmarks.stopCarTelemetry()
    }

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
            JoiAssistant.speak(app, "Pomijam minutę reklamy.")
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
                    JoiAssistant.speak(app, "Przeczekujemy reklamy na ${musicTarget.stationName}.")
                } else {
                    RadioCommander.nextRadioPreset(speakConfirm = false)
                    JoiAssistant.speak(app, "Przełączam na ${RadioCommander.currentStationTitle}.")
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
                if (rem % 5 == 0 || rem <= 5) notifyHudChanged()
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
                    JoiAssistant.speak(app, "Wracam na ${origin.name}.")
                }
            }
        }
    }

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
        JoiAssistant.speak(app, "Brak zasięgu. Włączam pobrany odcinek ${preset.name}.")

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
                                JoiAssistant.speak(app, "Zasięg wrócił. Przywracam ${origin.name}.")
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
                        OnlineArtworkCache.prefetchUrlsInBackground(context, listOf(songArt), 360)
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

    suspend fun findEpisodesForRouteBucket(context: Context, bucketId: String): List<CarRoutePodcastFit> {
        val rangeMin: IntRange = when (bucketId) {
            "15" -> 3..18
            "30" -> 16..35
            "60" -> 34..65
            else -> 60..420
        }

        val fits = ArrayList<CarRoutePodcastFit>()
        val seenUrls = HashSet<String>()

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

    private fun notifyHudChanged() {
        mainHandler.post {
            onHudStateChanged?.invoke()
            RadioCommander.onLiveMetadataChanged?.invoke()
        }
    }
}
