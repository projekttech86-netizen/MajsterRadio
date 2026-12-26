package pl.majsterradio

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Odtwarzacz przekierowujący dla Android Auto, powiadomień systemowych i słuchawek Bluetooth:
 * - Gwarantuje pewny „zimny start” dźwięku w Android Auto:
 *   1) nie blokuje wywołania play() z auta podczas powitania głosowego Joi,
 *   2) wymusza pełne wzmocnienie ExoPlayera (1.0f) i zdejmuje blokadę urządzenia BT dla projekcji auta,
 *   3) gdy odtwarzacz jest pusty po starcie systemu, sam ładuje ostatnio słuchaną stację,
 *   4) wywołuje prepare(), jeśli strumień był w stanie STATE_IDLE / STATE_ENDED.
 * - Renderuje żywą okładkę „Dynamic HUD Cover 2049” (km/h, m n.p.m., GPS, Anty-Reklama) w aucie.
 */
@OptIn(UnstableApi::class)
class MajsterAutoForwardingPlayer(
    private val rawExoPlayer: ExoPlayer,
    private val appContext: Context,
    @Suppress("UNUSED_PARAMETER") private val sessionProvider: () -> MediaLibraryService.MediaLibrarySession?
) : ForwardingPlayer(rawExoPlayer) {

    private val externalListeners = CopyOnWriteArraySet<Player.Listener>()

    override fun addListener(listener: Player.Listener) {
        externalListeners.add(listener)
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        externalListeners.remove(listener)
        super.removeListener(listener)
    }

    private fun isCarActiveNow(): Boolean =
        MajsterCarCoPilotEngine.isCarSessionConnected || RadioCommander.isCarUiMode(appContext)

    /**
     * Przygotowuje tor audio pod Android Auto (zdejmuje wymuszenie słuchawek BT i zerową głośność z telefonu).
     */
    fun ensureCarAudioReadyOnMain() {
        RadioCommander.forceNormalBluetoothAudioMode(appContext)
        if (isCarActiveNow()) {
            runCatching { rawExoPlayer.setPreferredAudioDevice(null) }
            if (!RadioCommander.audioDucked && rawExoPlayer.volume < 0.95f) {
                rawExoPlayer.volume = 1.0f
            }
        } else if (rawExoPlayer.volume <= 0.01f && RadioCommander.userGain <= 0.01f) {
            RadioCommander.setGain(0.65f)
        }
    }

    override fun getMediaMetadata(): MediaMetadata {
        val base = super.getMediaMetadata()
        val isPodcast = RadioCommander.isPodcastMode
        val carActive = isCarActiveNow()
        val antiAdSec = MajsterCarCoPilotEngine.antiAdRemainingSec
        val tunnelActive = MajsterCarCoPilotEngine.tunnelFallbackActive

        val builder = base.buildUpon()
        var cleanArtUrl = base.artworkUri?.toString().orEmpty()
        var baseArtBytes = base.artworkData

        if (!isPodcast) {
            val rds = RadioRdsAndTrackArtEngine.currentTrack
            val stationName = RadioCommander.currentStationTitle
            if (rds != null) {
                val displayTitle = rds.title.ifBlank { rds.displayLine }
                val baseSub = if (rds.artist.isNotBlank()) "${rds.artist} • $stationName" else stationName
                val finalSub = if (carActive && antiAdSec > 0) {
                    "⏭ Anty-Reklama (${antiAdSec / 60}:%02d) • $baseSub".format(antiAdSec % 60)
                } else {
                    baseSub
                }
                builder.setTitle(displayTitle)
                    .setDisplayTitle(displayTitle)
                    .setArtist(finalSub)
                    .setSubtitle(finalSub)
                    .setStation(stationName)

                if (rds.artworkUrl.startsWith("https://")) {
                    cleanArtUrl = rds.artworkUrl
                    OnlineArtworkCache.getCachedBytes(appContext, rds.artworkUrl)?.let { cached ->
                        baseArtBytes = cached
                        builder.setArtworkData(cached, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    }
                    builder.setArtworkUri(Uri.parse(rds.artworkUrl))
                }
            } else if (carActive && antiAdSec > 0) {
                val sub = "⏭ Anty-Reklama (${antiAdSec / 60}:%02d) • ${RadioCommander.currentStationTitle}"
                    .format(antiAdSec % 60)
                builder.setSubtitle(sub).setArtist(sub)
            }
        }

        if (carActive) {
            val resolvedBaseBytes = baseArtBytes
                ?: (if (cleanArtUrl.startsWith("http")) OnlineArtworkCache.getCachedBytes(appContext, cleanArtUrl) else null)
                ?: resolveFallbackLogoBytes(isPodcast)

            val durMs = RadioCommander.getDurationMs()
            val posMs = RadioCommander.getPositionMs()
            val progFrac = if (isPodcast && durMs > 0L) (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else 0f
            val remMin = if (isPodcast && durMs > posMs) ((durMs - posMs) / 60_000L).toInt() else 0
            val baseKey = if (isPodcast) {
                "POD_${RadioCommander.currentPodcastPreset?.name}_${cleanArtUrl}"
            } else {
                "RAD_${RadioCommander.currentStationTitle}_${cleanArtUrl}"
            }

            val hudBytes = MajsterCarHudCoverRenderer.renderCarHudArtwork(
                context = appContext,
                baseKey = baseKey,
                baseArtworkBytes = resolvedBaseBytes,
                isPodcast = isPodcast,
                isOfflineFile = isPodcast && RadioCommander.isCurrentEpisodeOffline(appContext),
                antiAdRemainingSec = antiAdSec,
                tunnelFallbackActive = tunnelActive,
                progressFraction = progFrac,
                remainingMinutes = remMin
            )
            if (hudBytes != null) {
                builder.setArtworkData(hudBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                builder.setArtworkUri(null)
            }
        }

        return builder.build()
    }

    private fun resolveFallbackLogoBytes(isPodcast: Boolean): ByteArray {
        return if (isPodcast) {
            RadioCommander.currentPodcastPreset?.let { CarArtGenerator.getPodcastLogoBytes(it) }
                ?: CarArtGenerator.getOnlineStationFallbackBytes(RadioCommander.channelTitle.ifBlank { "2049" })
        } else {
            val st = RadioCommander.currentStationTitle
            Catalog.radios.firstOrNull { it.name.equals(st, ignoreCase = true) }
                ?.let { CarArtGenerator.getRadioLogoBytes(it) }
                ?: CarArtGenerator.getOnlineStationFallbackBytes(st.ifBlank { "2049" })
        }
    }

    fun notifyLiveMetadataChanged() {
        val snapshot = mediaMetadata
        for (listener in externalListeners) {
            runCatching { listener.onMediaMetadataChanged(snapshot) }
        }
    }

    override fun play() {
        val carActive = isCarActiveNow()
        val joiBusy = JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking
        if (joiBusy) {
            JoiAssistant.cancelActiveSession(appContext)
            // Poza autem klik PLAY przerywa tylko sesję Joi; w Android Auto od razu uruchamiamy też strumień!
            if (!carActive) return
        }

        ensureCarAudioReadyOnMain()

        // Zimny start: jeśli ExoPlayer nie ma jeszcze żadnego elementu, ładujemy ostatnio słuchaną stację
        if (rawExoPlayer.currentMediaItem == null) {
            bootstrapLastMediaAndPlay()
            return
        }

        if (rawExoPlayer.playbackState == Player.STATE_IDLE || rawExoPlayer.playbackState == Player.STATE_ENDED) {
            rawExoPlayer.prepare()
        }
        super.play()
    }

    private fun bootstrapLastMediaAndPlay() {
        val recentRadio = FavoritesAndRecentsStore.getRecentRadios(appContext).firstOrNull()
        if (recentRadio != null) {
            val preset = Catalog.radios.firstOrNull { it.name.equals(recentRadio.name, ignoreCase = true) }
            if (preset != null) {
                RadioCommander.playRadioPreset(preset, speakConfirm = false)
                return
            } else if (recentRadio.streamUrl.startsWith("http")) {
                RadioCommander.playOnlineRadioDirect(
                    name = recentRadio.name,
                    subtitle = recentRadio.subtitle,
                    streamUrl = recentRadio.streamUrl,
                    artworkUrl = recentRadio.artworkUrl,
                    speakConfirm = false
                )
                return
            }
        }
        RadioCommander.playRadioPreset(Catalog.radios.first(), speakConfirm = false)
    }

    override fun pause() {
        if (JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking) {
            JoiAssistant.cancelActiveSession(appContext)
            if (!isCarActiveNow()) return
        }
        super.pause()
    }

    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()

    override fun isCommandAvailable(command: Int): Boolean = when (command) {
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
        else -> super.isCommandAvailable(command)
    }

    override fun hasNextMediaItem(): Boolean = true
    override fun hasPreviousMediaItem(): Boolean = true
    override fun seekToNext() = handleNextAction()
    override fun seekToNextMediaItem() = handleNextAction()
    override fun seekToPrevious() = handlePrevAction()
    override fun seekToPreviousMediaItem() = handlePrevAction()

    private fun handleNextAction() {
        if (JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking) {
            JoiAssistant.cancelActiveSession(appContext)
            if (!isCarActiveNow()) return
        }
        ensureCarAudioReadyOnMain()
        if (RadioCommander.isCurrentPodcastPlaying()) RadioCommander.seekRelativeMs(30_000L)
        else RadioCommander.nextRadioPreset(speakConfirm = false)
    }

    private fun handlePrevAction() {
        if (JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking) {
            JoiAssistant.cancelActiveSession(appContext)
            if (!isCarActiveNow()) return
        }
        ensureCarAudioReadyOnMain()
        if (RadioCommander.isCurrentPodcastPlaying()) RadioCommander.seekRelativeMs(-15_000L)
        else RadioCommander.prevRadioPreset(speakConfirm = false)
    }
}

/**
 * Usługa biblioteki multimediów 2049 (Android Auto + powiadomienie systemowe + obsługa słuchawek):
 * - Nielimitowane listy Ulubionych stacji i Ulubionych podcastów,
 * - Czytelne 10 ostatnich stacji i 10 ostatnich podcastów w zakładkach „Ostatnio”,
 * - Zimny start (pre-seed ostatniej stacji + obsługa onPlaybackResumption dla Android Auto).
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var mediaLibrarySession: MediaLibraryService.MediaLibrarySession? = null
    private lateinit var forwardingPlayer: MajsterAutoForwardingPlayer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val searchResultsCache = ConcurrentHashMap<String, List<MediaItem>>()
    private val activeCarControllers = CopyOnWriteArraySet<String>()

    @Volatile private var lastHeadsetSingleTapElapsedMs: Long = 0L

    companion object {
        private const val RECENT_ITEMS_LIMIT = 10

        private const val ACTION_TRIGGER_JOI_AUTO = "pl.majsterradio.ACTION_TRIGGER_JOI_AUTO"
        private const val ACTION_ANTI_AD_AUTO = "pl.majsterradio.ACTION_ANTI_AD_AUTO"
        private const val ACTION_SAVE_BOOKMARK_AUTO = "pl.majsterradio.ACTION_SAVE_BOOKMARK_AUTO"
        private const val ACTION_TOGGLE_FAVORITE_AUTO = "pl.majsterradio.ACTION_TOGGLE_FAVORITE"
        private const val ACTION_TOGGLE_FAVORITE_UI = "ACTION_TOGGLE_FAVORITE"
        const val ACTION_CYCLE_QUALITY = "pl.majsterradio.ACTION_CYCLE_QUALITY"
    }

    override fun onCreate() {
        super.onCreate()
        val rawPlayer = RadioCommander.ensurePlayer(this)
        MajsterCarCoPilotEngine.attachPlayerWatchdog(rawPlayer)
        forwardingPlayer = MajsterAutoForwardingPlayer(rawPlayer, applicationContext) { mediaLibrarySession }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val callback = object : MediaLibraryService.MediaLibrarySession.Callback {

            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                if (isCarControllerPkg(controller.packageName)) {
                    activeCarControllers.add(controller.packageName)
                    mainHandler.post {
                        forwardingPlayer.ensureCarAudioReadyOnMain()
                        preSeedPlayerOnColdCarStartIfEmpty(rawPlayer)
                        MajsterCarCoPilotEngine.onCarConnected(applicationContext)
                        forwardingPlayer.notifyLiveMetadataChanged()
                    }
                }

                val base = super.onConnect(session, controller)
                val sessionCommands = base.availableSessionCommands.buildUpon()
                    .add(SessionCommand(ACTION_TRIGGER_JOI_AUTO, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_ANTI_AD_AUTO, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_SAVE_BOOKMARK_AUTO, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_TOGGLE_FAVORITE_AUTO, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_TOGGLE_FAVORITE_UI, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_CYCLE_QUALITY, Bundle.EMPTY))
                    .build()

                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(base.availablePlayerCommands)
                    .setCustomLayout(buildCockpitCommandLayout())
                    .build()
            }

            override fun onDisconnected(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ) {
                if (activeCarControllers.remove(controller.packageName) &&
                    activeCarControllers.isEmpty() &&
                    !RadioCommander.isCarUiMode(this@PlaybackService)
                ) {
                    mainHandler.post {
                        MajsterCarCoPilotEngine.onCarDisconnected()
                        forwardingPlayer.notifyLiveMetadataChanged()
                    }
                }
                super.onDisconnected(session, controller)
            }

            override fun onPlaybackResumption(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                mainHandler.post {
                    forwardingPlayer.ensureCarAudioReadyOnMain()
                    val seedItem = buildColdStartRadioMediaItem()
                    future.set(MediaSession.MediaItemsWithStartPosition(mutableListOf(seedItem), 0, C.TIME_UNSET))
                }
                return future
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    ACTION_TRIGGER_JOI_AUTO -> {
                        mainHandler.post {
                            if (JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking) {
                                JoiAssistant.cancelActiveSession(applicationContext)
                            } else {
                                JoiAssistant.startManualListen(applicationContext, autoCloseOnCommand = true)
                            }
                            updateCockpitLayoutAndNotifyBrowsers()
                        }
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    ACTION_ANTI_AD_AUTO -> {
                        mainHandler.post {
                            MajsterCarCoPilotEngine.toggleAntiAdJump(applicationContext)
                            updateCockpitLayoutAndNotifyBrowsers()
                        }
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    ACTION_SAVE_BOOKMARK_AUTO -> {
                        mainHandler.post {
                            val saved = MajsterCarTelemetryAndBookmarks.saveCurrentMomentBookmark(applicationContext)
                            if (saved != null) {
                                JoiAssistant.speak(applicationContext, "Zapisano zakładkę z trasy.")
                            }
                            updateCockpitLayoutAndNotifyBrowsers()
                        }
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    ACTION_TOGGLE_FAVORITE_AUTO, ACTION_TOGGLE_FAVORITE_UI -> {
                        mainHandler.post {
                            RadioCommander.toggleCurrentItemFavorite(this@PlaybackService)
                            updateCockpitLayoutAndNotifyBrowsers()
                            RadioCommander.notifyUiState(this@PlaybackService)
                        }
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    ACTION_CYCLE_QUALITY -> {
                        mainHandler.post {
                            RadioCommander.cycleStreamQuality()
                            updateCockpitLayoutAndNotifyBrowsers()
                        }
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                }
                return super.onCustomCommand(session, controller, customCommand, args)
            }

            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                intent: Intent
            ): Boolean {
                if (isCarControllerPkg(controllerInfo.packageName) || RadioCommander.isCarUiMode(this@PlaybackService)) {
                    return super.onMediaButtonEvent(session, controllerInfo, intent)
                }

                @Suppress("DEPRECATION")
                val ke: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }
                if (ke == null) return super.onMediaButtonEvent(session, controllerInfo, intent)

                val isSingleTapKey = ke.keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                    ke.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    ke.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                    ke.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE

                val singleTapJoiAllowed = JoiHeadsetDetector.isHeadsetWithMicConnected(this@PlaybackService) &&
                    K2049ThemePrefs.isHeadsetSingleTapJoiEnabled(this@PlaybackService)

                if (isSingleTapKey && singleTapJoiAllowed) {
                    if (ke.action != KeyEvent.ACTION_DOWN || ke.repeatCount > 0) return true
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastHeadsetSingleTapElapsedMs < 350L) return true
                    lastHeadsetSingleTapElapsedMs = now

                    if (JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking) {
                        JoiAssistant.cancelActiveSession(applicationContext)
                    } else {
                        JoiAssistant.triggerHeadsetTouchListen(applicationContext)
                    }
                    return true
                }

                return super.onMediaButtonEvent(session, controllerInfo, intent)
            }

            override fun onGetLibraryRoot(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<MediaItem>> {
                val rootExtras = Bundle().apply {
                    putBoolean(MajsterAutoCatalogBuilder.EXTRA_SEARCH_SUPPORTED, true)
                    putBoolean(MajsterAutoCatalogBuilder.EXTRA_STYLE_SUPPORTED, true)
                    putInt(MajsterAutoCatalogBuilder.EXTRA_BROWSABLE_HINT, MajsterAutoCatalogBuilder.STYLE_LIST)
                    putInt(MajsterAutoCatalogBuilder.EXTRA_PLAYABLE_HINT, MajsterAutoCatalogBuilder.STYLE_GRID)
                }
                val rootItem = MediaItem.Builder()
                    .setMediaId(MajsterAutoCatalogBuilder.ROOT_ID)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle("2049")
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

                if (parentId == MajsterAutoCatalogBuilder.COCKPIT_LIVE_ON_AIR) {
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val live = MajsterAutoCatalogBuilder.scanLiveOnAirItems(this@PlaybackService)
                        val paged = MajsterAutoCatalogBuilder.paginate(live, page, pageSize)
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paged), params))
                    }
                    return future
                }

                if (parentId.startsWith("route_bucket:")) {
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val matched = MajsterAutoCatalogBuilder.buildRouteMatchedItems(this@PlaybackService, parentId)
                        val paged = MajsterAutoCatalogBuilder.paginate(matched, page, pageSize)
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paged), params))
                    }
                    return future
                }

                if (parentId.startsWith("radio_cat:")) {
                    val catId = parentId.removePrefix("radio_cat:")
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val stations = OnlineCatalogRepository.getRadiosForCategory(this@PlaybackService, catId)
                        val out = stations.take(120).map { hit ->
                            val catPreset = Catalog.radios.firstOrNull { normalizePl(it.name) == normalizePl(hit.name) }
                            if (catPreset != null) MajsterAutoCatalogBuilder.buildRadioPlayableItem(catPreset)
                            else MajsterAutoCatalogBuilder.buildOnlineRadioPlayableItem(
                                this@PlaybackService, hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl
                            )
                        }
                        val paged = MajsterAutoCatalogBuilder.paginate(out, page, pageSize)
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paged), params))
                    }
                    return future
                }

                if (parentId.startsWith("pod_cat:")) {
                    val catId = parentId.removePrefix("pod_cat:")
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val channels = OnlineCatalogRepository.getPodcastsForCategory(this@PlaybackService, catId)
                        val out = channels.take(90).map { pod ->
                            MajsterAutoCatalogBuilder.buildPodcastChannelBrowsableItem(this@PlaybackService, pod)
                        }
                        val paged = MajsterAutoCatalogBuilder.paginate(out, page, pageSize)
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paged), params))
                    }
                    return future
                }

                if (parentId.startsWith("pod_chan:")) {
                    val preset = MajsterAutoCatalogBuilder.decodePodcastChannelId(
                        this@PlaybackService,
                        parentId.removePrefix("pod_chan:")
                    )
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val eps = RadioCommander.fetchPodcastEpisodesList(preset, maxCount = 45)
                        val httpsArt = preset.artworkUrl.takeIf { it.startsWith("https://") }
                        val fallbackArt = if (httpsArt == null) CarArtGenerator.getPodcastLogoBytes(preset) else null
                        val encodedChanToken = MajsterAutoCatalogBuilder.encodePodcastChannelToken(preset)
                        val out = mutableListOf<MediaItem>()

                        eps.take(40).forEachIndexed { idx, ep ->
                            val saved = PodcastHistoryStore.getForEpisode(this@PlaybackService, ep.audioUrl, ep.title)
                            val isOff = MajsterOfflineStore.isDownloaded(this@PlaybackService, ep.audioUrl)
                            val sub = buildString {
                                if (isOff) append("⬇ Offline • ")
                                when {
                                    saved?.isCompleted == true -> append("✓ Ukończono • ")
                                    saved != null && saved.positionMs > 10000L -> append("↺ od ${saved.positionMs / 60000L} min • ")
                                }
                                append(ep.pubDate.take(16).ifBlank { "Odcinek #${idx + 1}" })
                                if (ep.durationLabel.isNotBlank()) append(" • ${ep.durationLabel}")
                            }
                            val epExtras = Bundle().apply {
                                putBoolean("is_podcast", true)
                                putString("full_description", ep.description)
                                putString("short_description", ep.description.take(220))
                            }
                            val epArtHttps = ep.artworkUrl.takeIf { it.startsWith("https://") } ?: httpsArt
                            val cachedEpBytes = if (epArtHttps != null) {
                                OnlineArtworkCache.getCachedBytes(this@PlaybackService, epArtHttps)
                            } else null
                            val epMeta = MediaMetadata.Builder()
                                .setTitle(ep.title)
                                .setArtist(preset.name)
                                .setAlbumTitle(preset.name)
                                .setSubtitle(sub)
                                .setDescription(ep.description)
                                .setExtras(epExtras)
                                .setIsBrowsable(false)
                                .setIsPlayable(true)
                            when {
                                cachedEpBytes != null -> {
                                    epMeta.setArtworkData(cachedEpBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                    if (epArtHttps != null) epMeta.setArtworkUri(Uri.parse(epArtHttps))
                                }
                                epArtHttps != null -> epMeta.setArtworkUri(Uri.parse(epArtHttps))
                                fallbackArt != null -> epMeta.setArtworkData(fallbackArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                            }
                            out.add(
                                MediaItem.Builder()
                                    .setMediaId("pod_ep:$encodedChanToken:::$idx")
                                    .setMediaMetadata(epMeta.build())
                                    .build()
                            )
                        }
                        val paged = MajsterAutoCatalogBuilder.paginate(out, page, pageSize)
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paged), params))
                    }
                    return future
                }

                val items = buildSyncFolderChildren(parentId)
                val paged = MajsterAutoCatalogBuilder.paginate(items, page, pageSize)
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(paged), params))
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                mainHandler.post { forwardingPlayer.ensureCarAudioReadyOnMain() }

                val req = mediaItems.firstOrNull()
                if (req == null) {
                    val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                    mainHandler.post {
                        val def = buildColdStartRadioMediaItem()
                        future.set(MediaSession.MediaItemsWithStartPosition(mutableListOf(def), 0, C.TIME_UNSET))
                    }
                    return future
                }
                if (req.localConfiguration?.uri != null) {
                    return Futures.immediateFuture(
                        MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex.coerceAtLeast(0), startPositionMs)
                    )
                }
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                serviceScope.launch {
                    val resolvedPair = resolveRequestedMediaItem(req)
                    mainHandler.post {
                        forwardingPlayer.ensureCarAudioReadyOnMain()
                        updateCockpitLayoutAndNotifyBrowsers()
                    }
                    val safeStartPos = if (resolvedPair.second > 3000L) resolvedPair.second else C.TIME_UNSET
                    future.set(MediaSession.MediaItemsWithStartPosition(mutableListOf(resolvedPair.first), 0, safeStartPos))
                }
                return future
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
            ): ListenableFuture<MutableList<MediaItem>> {
                mainHandler.post { forwardingPlayer.ensureCarAudioReadyOnMain() }

                val req = mediaItems.firstOrNull()
                if (req == null) {
                    val future = SettableFuture.create<MutableList<MediaItem>>()
                    mainHandler.post { future.set(mutableListOf(buildColdStartRadioMediaItem())) }
                    return future
                }
                if (req.localConfiguration?.uri != null) return Futures.immediateFuture(mediaItems)
                val future = SettableFuture.create<MutableList<MediaItem>>()
                serviceScope.launch {
                    val resolvedPair = resolveRequestedMediaItem(req)
                    mainHandler.post { updateCockpitLayoutAndNotifyBrowsers() }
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
                val future = SettableFuture.create<LibraryResult<Void>>()
                serviceScope.launch {
                    val results = MajsterAutoCatalogBuilder.performAutoLibrarySearch(this@PlaybackService, query)
                    searchResultsCache[query.trim().lowercase(Locale.ROOT)] = results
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
                searchResultsCache[key]?.let { cached ->
                    val paged = MajsterAutoCatalogBuilder.paginate(cached, page, pageSize)
                    return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(paged), params))
                }
                val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                serviceScope.launch {
                    val results = MajsterAutoCatalogBuilder.performAutoLibrarySearch(this@PlaybackService, query)
                    searchResultsCache[key] = results
                    val paged = MajsterAutoCatalogBuilder.paginate(results, page, pageSize)
                    future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paged), params))
                }
                return future
            }
        }

        mediaLibrarySession = MediaLibraryService.MediaLibrarySession.Builder(this, forwardingPlayer, callback)
            .setSessionActivity(openAppIntent)
            .build()

        RadioCommander.onAutoCatalogChanged = {
            mainHandler.post { updateCockpitLayoutAndNotifyBrowsers() }
        }
        RadioCommander.onLiveMetadataChanged = {
            mainHandler.post { forwardingPlayer.notifyLiveMetadataChanged() }
        }
        MajsterCarTelemetryAndBookmarks.onTelemetryChangedForHud = {
            mainHandler.post { forwardingPlayer.notifyLiveMetadataChanged() }
        }
        MajsterCarCoPilotEngine.onHudStateChanged = {
            mainHandler.post {
                updateCockpitLayoutAndNotifyBrowsers()
                forwardingPlayer.notifyLiveMetadataChanged()
            }
        }
    }

    /**
     * Na zimnym starcie samochodu (gdy ExoPlayer jest pusty) wstępnie ładuje ostatnio słuchaną stację
     * do slotu odtwarzacza (bez auto-odtwarzania), aby ekran Android Auto od razu pokazał okładkę
     * i natychmiast zareagował dźwiękiem na pierwsze dotknięcie PLAY.
     */
    private fun preSeedPlayerOnColdCarStartIfEmpty(rawPlayer: ExoPlayer) {
        if (rawPlayer.currentMediaItem != null) return
        runCatching {
            val seedItem = buildColdStartRadioMediaItem()
            rawPlayer.setMediaItem(seedItem)
        }
    }

    private fun buildColdStartRadioMediaItem(): MediaItem {
        val recent = FavoritesAndRecentsStore.getRecentRadios(this).firstOrNull()
        val matchedPreset = if (recent != null) {
            Catalog.radios.firstOrNull { it.name.equals(recent.name, ignoreCase = true) }
        } else null

        if (matchedPreset != null) {
            return RadioCommander.prepareRadioStateForAuto(matchedPreset)
        }
        if (recent != null && recent.streamUrl.startsWith("http")) {
            val art = OnlineArtworkCache.getCachedBytes(this, recent.artworkUrl)
                ?: CarArtGenerator.getOnlineStationFallbackBytes(recent.name)
            return RadioCommander.buildPlayableMediaItem(
                mediaId = "radio:${recent.name}",
                streamUriOrUrl = recent.streamUrl,
                title = recent.name,
                subtitle = recent.subtitle.ifBlank { "Polskie Radio Online" },
                artBytes = art,
                artUrl = recent.artworkUrl,
                description = "",
                stationOrShow = recent.name,
                isPodcast = false
            )
        }
        return RadioCommander.prepareRadioStateForAuto(Catalog.radios.first())
    }

    private fun isCarControllerPkg(pkg: String): Boolean {
        val low = pkg.lowercase(Locale.ROOT)
        return low.contains("gearhead") || low.contains("car") || low.contains("automotive")
    }

    private fun buildCockpitCommandLayout(): List<CommandButton> {
        val joiActive = JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking
        val joiBtn = CommandButton.Builder()
            .setSessionCommand(SessionCommand(ACTION_TRIGGER_JOI_AUTO, Bundle.EMPTY))
            .setDisplayName(if (joiActive) "Zatrzymaj Joi" else "Zapytaj Joi")
            .setIconResId(android.R.drawable.ic_btn_speak_now)
            .setEnabled(true)
            .build()

        val antiAdActive = MajsterCarCoPilotEngine.antiAdRemainingSec > 0
        val antiAdBtn = CommandButton.Builder()
            .setSessionCommand(ACTION_ANTI_AD_AUTO.let { SessionCommand(it, Bundle.EMPTY) })
            .setDisplayName(if (antiAdActive) "Wróć na stację" else "Anty-Reklama")
            .setIconResId(if (antiAdActive) android.R.drawable.ic_menu_revert else android.R.drawable.ic_media_ff)
            .setEnabled(true)
            .build()

        val bookmarkBtn = CommandButton.Builder()
            .setSessionCommand(SessionCommand(ACTION_SAVE_BOOKMARK_AUTO, Bundle.EMPTY))
            .setDisplayName("Zakładka z trasy")
            .setIconResId(android.R.drawable.ic_menu_myplaces)
            .setEnabled(true)
            .build()

        val isFav = RadioCommander.isCurrentItemFavorite(this)
        val starBtn = CommandButton.Builder()
            .setSessionCommand(SessionCommand(ACTION_TOGGLE_FAVORITE_AUTO, Bundle.EMPTY))
            .setDisplayName(if (isFav) "Usuń z Ulubionych" else "Dodaj do Ulubionych")
            .setIconResId(if (isFav) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off)
            .setEnabled(true)
            .build()

        return listOf(joiBtn, antiAdBtn, bookmarkBtn, starBtn)
    }

    private fun updateCockpitLayoutAndNotifyBrowsers() {
        val s = mediaLibrarySession ?: return
        runCatching {
            s.setCustomLayout(buildCockpitCommandLayout())
            s.notifyChildrenChanged(MajsterAutoCatalogBuilder.ROOT_ID, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(MajsterAutoCatalogBuilder.TAB_FAV_RADIOS, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(MajsterAutoCatalogBuilder.TAB_COCKPIT_2049, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(MajsterAutoCatalogBuilder.COCKPIT_BOOKMARKS, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(MajsterAutoCatalogBuilder.TAB_RECENT_RADIOS, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(MajsterAutoCatalogBuilder.TAB_PODCASTS_ROOT, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(MajsterAutoCatalogBuilder.POD_SUB_FAVORITES, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(MajsterAutoCatalogBuilder.POD_SUB_OFFLINE, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(MajsterAutoCatalogBuilder.POD_SUB_RECENT, Int.MAX_VALUE, null)
        }
    }

    private fun buildSyncFolderChildren(parentId: String): List<MediaItem> {
        val items = mutableListOf<MediaItem>()
        when (parentId) {
            MajsterAutoCatalogBuilder.ROOT_ID -> items.addAll(MajsterAutoCatalogBuilder.buildRootTabs(this))
            MajsterAutoCatalogBuilder.TAB_COCKPIT_2049 -> items.addAll(MajsterAutoCatalogBuilder.buildCockpit2049Subfolders(this))
            MajsterAutoCatalogBuilder.COCKPIT_ROUTE_MATCH -> items.addAll(MajsterAutoCatalogBuilder.buildRouteDurationBuckets())
            MajsterAutoCatalogBuilder.COCKPIT_BOOKMARKS -> items.addAll(MajsterAutoCatalogBuilder.buildRouteBookmarksItems(this))
            MajsterAutoCatalogBuilder.TAB_FAV_RADIOS -> {
                // Brak limitu Ulubionych stacji radiowych
                FavoritesAndRecentsStore.getFavoriteRadios(this).forEach { fav ->
                    val preset = Catalog.radios.firstOrNull { it.name.equals(fav.name, ignoreCase = true) }
                    if (preset != null) items.add(MajsterAutoCatalogBuilder.buildRadioPlayableItem(preset))
                    else if (fav.streamUrl.startsWith("http")) {
                        items.add(MajsterAutoCatalogBuilder.buildOnlineRadioPlayableItem(this, fav.name, fav.subtitle, fav.streamUrl, fav.artworkUrl))
                    }
                }
            }
            MajsterAutoCatalogBuilder.TAB_RECENT_RADIOS -> {
                // Ostatnio słuchane stacje: czytelna lista do 10 pozycji
                FavoritesAndRecentsStore.getRecentRadios(this).take(RECENT_ITEMS_LIMIT).forEach { rec ->
                    val preset = Catalog.radios.firstOrNull { it.name.equals(rec.name, ignoreCase = true) }
                    if (preset != null) items.add(MajsterAutoCatalogBuilder.buildRadioPlayableItem(preset))
                    else if (rec.streamUrl.startsWith("http")) {
                        items.add(MajsterAutoCatalogBuilder.buildOnlineRadioPlayableItem(this, rec.name, rec.subtitle, rec.streamUrl, rec.artworkUrl))
                    }
                }
            }
            MajsterAutoCatalogBuilder.TAB_ALL_RADIOS -> {
                val topIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_TOP)
                val radioIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RADIO)
                OnlineCatalogRepository.radioCategories.forEachIndexed { idx, cat ->
                    items.add(
                        MajsterAutoCatalogBuilder.browsableTabOrFolder(
                            "radio_cat:${cat.id}", cat.title, cat.subtitle,
                            MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                            MajsterAutoCatalogBuilder.STYLE_GRID, MajsterAutoCatalogBuilder.STYLE_GRID,
                            if (idx == 0) topIcon else radioIcon,
                            "Katalogi Polskich Stacji Online"
                        )
                    )
                }
                Catalog.radios.sortedBy { normalizePl(it.name.removePrefix("Radio ").trim()) }.forEach { r ->
                    items.add(MajsterAutoCatalogBuilder.buildRadioPlayableItem(r, groupTitle = "Polecane Stacje A–Z"))
                }
            }
            MajsterAutoCatalogBuilder.TAB_PODCASTS_ROOT -> {
                val favIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_STAR)
                val offlineIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_OFFLINE)
                val recentIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RECENT)
                val catalogIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_CATALOG)
                val favCount = FavoritesAndRecentsStore.getFavoritePodcastsList(this).size
                val offlineCount = MajsterOfflineStore.getAllEntries(this).size
                val savedCount = PodcastHistoryStore.getAll(this).take(RECENT_ITEMS_LIMIT).size
                items.add(MajsterAutoCatalogBuilder.browsableTabOrFolder(MajsterAutoCatalogBuilder.POD_SUB_FAVORITES, "Ulubione", "Ulubione kanały podcastów ($favCount)", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, MajsterAutoCatalogBuilder.STYLE_GRID, MajsterAutoCatalogBuilder.STYLE_LIST, favIcon))
                items.add(MajsterAutoCatalogBuilder.browsableTabOrFolder(MajsterAutoCatalogBuilder.POD_SUB_OFFLINE, "Offline", if (offlineCount > 0) "Pobrane odcinki bez sieci ($offlineCount)" else "Brak pobranych odcinków", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, MajsterAutoCatalogBuilder.STYLE_LIST, MajsterAutoCatalogBuilder.STYLE_LIST, offlineIcon))
                items.add(MajsterAutoCatalogBuilder.browsableTabOrFolder(MajsterAutoCatalogBuilder.POD_SUB_RECENT, "Ostatnio", if (savedCount > 0) "Ostatnio słuchane podcasty ($savedCount)" else "Ostatnio słuchane podcasty", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, MajsterAutoCatalogBuilder.STYLE_LIST, MajsterAutoCatalogBuilder.STYLE_LIST, recentIcon))
                items.add(MajsterAutoCatalogBuilder.browsableTabOrFolder(MajsterAutoCatalogBuilder.POD_SUB_CATALOG, "Katalog", "Polskie rankingi i kategorie tematyczne", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, MajsterAutoCatalogBuilder.STYLE_LIST, MajsterAutoCatalogBuilder.STYLE_LIST, catalogIcon))
            }
            MajsterAutoCatalogBuilder.POD_SUB_FAVORITES -> {
                // Brak limitu Ulubionych podcastów
                FavoritesAndRecentsStore.getFavoritePodcastsList(this).forEach { p ->
                    items.add(MajsterAutoCatalogBuilder.buildPodcastChannelBrowsableItem(this, p))
                }
            }
            MajsterAutoCatalogBuilder.POD_SUB_OFFLINE -> {
                MajsterOfflineStore.getAllEntries(this).forEachIndexed { idx, entry ->
                    val saved = PodcastHistoryStore.getForEpisode(this, entry.audioUrl, entry.episodeTitle)
                    val statusTag = when {
                        saved?.isCompleted == true -> "✓ Ukończono"
                        saved != null && saved.positionMs > 10_000L -> "↺ od ${(saved.positionMs / 60_000L).coerceAtLeast(1L)} min"
                        else -> MajsterOfflineStore.formatSizeMb(entry.fileSizeBytes)
                    }
                    val art = OnlineArtworkCache.getCachedBytes(this, entry.artworkUrl)
                        ?: CarArtGenerator.getPngBytes("OFF_${entry.podcastName}", entry.podcastName.take(8).uppercase(Locale.ROOT), "OFFLINE", "#1E293B", "#0F172A", entry.accentHex)
                    val meta = MediaMetadata.Builder()
                        .setTitle(entry.episodeTitle)
                        .setArtist(entry.podcastName)
                        .setSubtitle("⬇ ${entry.podcastName} • $statusTag")
                        .setDescription(entry.description)
                        .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        .setExtras(Bundle().apply { putBoolean("is_podcast", true) })
                        .setIsBrowsable(false)
                        .setIsPlayable(true)
                        .build()
                    items.add(MediaItem.Builder().setMediaId("offline_ep:$idx").setMediaMetadata(meta).build())
                }
            }
            MajsterAutoCatalogBuilder.POD_SUB_RECENT -> {
                // Ostatnio słuchane podcasty: czytelna lista do 10 pozycji
                val savedList = PodcastHistoryStore.getAll(this).take(RECENT_ITEMS_LIMIT)
                if (savedList.isNotEmpty()) {
                    savedList.forEachIndexed { idx, s ->
                        val min = (s.positionMs / 60000L).coerceAtLeast(1L)
                        val subLabel = when {
                            s.isCompleted -> "${s.podcastName} • ✓ Ukończono"
                            s.positionMs >= 10_000L -> "${s.podcastName} • ↺ od $min min"
                            else -> "${s.podcastName} • ↺ niedawno włączono"
                        }
                        val matchedPod = OnlineCatalogRepository.findPodcastByName(this, s.podcastName)
                        val httpsArt = s.artworkUrl.ifBlank { matchedPod?.artworkUrl.orEmpty() }.takeIf { it.startsWith("https://") }
                        val art = (if (httpsArt != null) OnlineArtworkCache.getCachedBytes(this, httpsArt) else null)
                            ?: matchedPod?.let { CarArtGenerator.getPodcastLogoBytes(it) }
                            ?: CarArtGenerator.getPngBytes("HIST_${s.podcastName}", s.podcastName.take(8).uppercase(Locale.ROOT), "WZNÓW", "#1E293B", "#0F172A", s.accentHex)
                        val meta = MediaMetadata.Builder()
                            .setTitle(s.episodeTitle)
                            .setArtist(s.podcastName)
                            .setSubtitle(subLabel)
                            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                            .setExtras(Bundle().apply { putBoolean("is_podcast", true) })
                            .setIsBrowsable(false)
                            .setIsPlayable(true)
                            .build()
                        items.add(MediaItem.Builder().setMediaId("saved:$idx").setMediaMetadata(meta).build())
                    }
                } else {
                    Catalog.podcasts.take(6).forEach { p -> items.add(MajsterAutoCatalogBuilder.buildPodcastChannelBrowsableItem(this, p)) }
                }
            }
            MajsterAutoCatalogBuilder.POD_SUB_CATALOG -> {
                val topIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_TOP)
                val podIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_PODCAST)
                OnlineCatalogRepository.podcastCategories.forEachIndexed { idx, cat ->
                    items.add(
                        MajsterAutoCatalogBuilder.browsableTabOrFolder(
                            "pod_cat:${cat.id}", cat.title, cat.subtitle,
                            MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                            MajsterAutoCatalogBuilder.STYLE_GRID, MajsterAutoCatalogBuilder.STYLE_LIST,
                            if (idx == 0) topIcon else podIcon,
                            "Polskie Podcasty — Kategorie"
                        )
                    )
                }
            }
        }
        return items
    }

    private suspend fun resolveRequestedMediaItem(req: MediaItem): Pair<MediaItem, Long> {
        val id = req.mediaId
        val searchQuery = req.requestMetadata.searchQuery
        return try {
            when {
                !searchQuery.isNullOrBlank() -> resolveVoiceSearchForAuto(searchQuery)
                id.startsWith("car_bm:") -> {
                    val bmId = id.removePrefix("car_bm:")
                    val bm = MajsterCarTelemetryAndBookmarks.getAllBookmarks(this).firstOrNull { it.id == bmId }
                    if (bm != null && bm.isPodcast && bm.audioUrl.isNotBlank()) {
                        val preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(this, bm.channelName, bm.artworkUrl)
                        val ep = EpisodeItem(bm.itemTitle, bm.audioUrl, bm.telemetryTag, "", bm.telemetryTag, bm.durationMs, bm.artworkUrl)
                        PodcastHistoryStore.saveProgress(this, preset.name, ep.title, ep.audioUrl, bm.resumePositionMs, bm.durationMs, bm.artworkUrl)
                        val pair = RadioCommander.preparePodcastStateForAuto(preset, ep)
                        pair.first to bm.resumePositionMs.coerceAtLeast(pair.second)
                    } else if (bm != null) {
                        val preset = Catalog.radios.firstOrNull { it.name.equals(bm.channelName, ignoreCase = true) } ?: Catalog.radios.first()
                        withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(preset) to 0L }
                    } else {
                        withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                    }
                }
                id.startsWith("route_ep:") -> {
                    val parts = id.removePrefix("route_ep:").split(":::")
                    val preset = MajsterAutoCatalogBuilder.decodePodcastChannelId(this, parts.getOrNull(0).orEmpty())
                    val audioUrl = URLDecoder.decode(parts.getOrNull(1).orEmpty(), "UTF-8")
                    val title = URLDecoder.decode(parts.getOrNull(2).orEmpty(), "UTF-8").ifBlank { "Odcinek" }
                    val durMs = parts.getOrNull(3)?.toLongOrNull() ?: 0L
                    RadioCommander.preparePodcastStateForAuto(preset, EpisodeItem(title, audioUrl, durationMs = durMs, artworkUrl = preset.artworkUrl))
                }
                id.startsWith("radio:") -> {
                    val name = id.removePrefix("radio:")
                    val preset = Catalog.radios.firstOrNull { it.name == name } ?: Catalog.radios.first()
                    withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(preset) to 0L }
                }
                id.startsWith("online_radio:") -> {
                    val parts = id.removePrefix("online_radio:").split(":::")
                    val name = URLDecoder.decode(parts.getOrNull(0).orEmpty(), "UTF-8").ifBlank { "Radio Online" }
                    val sub = if (parts.size >= 3) URLDecoder.decode(parts.getOrNull(1).orEmpty(), "UTF-8") else "Polskie Radio Online"
                    val streamUrl = URLDecoder.decode(parts.getOrNull(if (parts.size >= 3) 2 else parts.lastIndex).orEmpty(), "UTF-8")
                    val artUrl = if (parts.size >= 4) URLDecoder.decode(parts.getOrNull(3).orEmpty(), "UTF-8") else ""
                    if (streamUrl.startsWith("http")) RadioCommander.prepareOnlineRadioStateForAuto(name, sub, streamUrl, artUrl) to 0L
                    else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                id.startsWith("pod_latest:") -> {
                    val preset = MajsterAutoCatalogBuilder.decodePodcastChannelId(this, id.removePrefix("pod_latest:"))
                    val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                    if (eps.isNotEmpty()) RadioCommander.preparePodcastStateForAuto(preset, eps.first())
                    else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                id.startsWith("pod_ep:") -> {
                    val payload = id.removePrefix("pod_ep:")
                    val chanToken = payload.substringBefore(":::")
                    val epIdx = payload.substringAfter(":::", "0").toIntOrNull() ?: 0
                    val preset = MajsterAutoCatalogBuilder.decodePodcastChannelId(this, chanToken)
                    val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                    val ep = eps.getOrNull(epIdx) ?: eps.firstOrNull()
                    if (ep != null) RadioCommander.preparePodcastStateForAuto(preset, ep)
                    else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                id.startsWith("offline_ep:") -> {
                    val idx = id.removePrefix("offline_ep:").toIntOrNull() ?: 0
                    val entry = MajsterOfflineStore.getAllEntries(this).getOrNull(idx)
                    if (entry != null) {
                        val preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
                            this, entry.podcastName, entry.artworkUrl, entry.rssUrl, entry.itunesId
                        )
                        RadioCommander.preparePodcastStateForAuto(preset, entry.toEpisodeItem())
                    } else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                id.startsWith("saved:") -> {
                    val idx = id.removePrefix("saved:").toIntOrNull() ?: 0
                    val s = PodcastHistoryStore.getAll(this).getOrNull(idx)
                    if (s != null) {
                        val preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(this, s.podcastName, s.artworkUrl)
                        RadioCommander.preparePodcastStateForAuto(
                            preset, EpisodeItem(s.episodeTitle, s.audioUrl, durationMs = s.durationMs, artworkUrl = s.artworkUrl)
                        )
                    } else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                else -> withContext(Dispatchers.Main) { buildColdStartRadioMediaItem() to 0L }
            }
        } catch (_: Throwable) {
            withContext(Dispatchers.Main) { buildColdStartRadioMediaItem() to 0L }
        }
    }

    private suspend fun resolveVoiceSearchForAuto(query: String): Pair<MediaItem, Long> {
        val norm = normalizePl(query)
        val cleanTarget = norm.replace("wlacz", "").replace("odtworz", "")
            .replace("posluchaj", "").replace("podcast", "").replace("radio", "")
            .trim().ifBlank { norm }

        if (norm.contains("podcast") ||
            Catalog.podcasts.any { normalizePl(it.name).contains(cleanTarget) || it.keywords.any { k -> cleanTarget.contains(k) } }
        ) {
            val preset = OnlineCatalogRepository.getAllKnownPodcastsMerged(this).firstOrNull { p ->
                normalizePl(p.name).contains(cleanTarget) || p.keywords.any { cleanTarget.contains(it) }
            } ?: OnlineCatalogRepository.searchItunesPodcastsOnline(cleanTarget, limit = 3, strictPolishOnly = true).firstOrNull()

            if (preset != null) {
                PodcastHistoryStore.getLatestForPodcast(this, preset.name)?.let { latestSaved ->
                    return RadioCommander.preparePodcastStateForAuto(
                        preset, EpisodeItem(latestSaved.episodeTitle, latestSaved.audioUrl, durationMs = latestSaved.durationMs, artworkUrl = latestSaved.artworkUrl)
                    )
                }
                val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                if (eps.isNotEmpty()) return RadioCommander.preparePodcastStateForAuto(preset, eps.first())
            }
        }

        Catalog.radios.firstOrNull { r ->
            normalizePl(r.name).contains(cleanTarget) || r.keywords.any { cleanTarget.contains(it) }
        }?.let { matched ->
            return withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(matched) to 0L }
        }

        val hits = RadioCommander.searchRadioBrowserStations(cleanTarget, limit = 5)
        if (hits.isNotEmpty()) {
            val best = hits.first()
            return RadioCommander.prepareOnlineRadioStateForAuto(best.name, best.subtitle, best.streamUrl, best.artworkUrl) to 0L
        }

        return withContext(Dispatchers.Main) { buildColdStartRadioMediaItem() to 0L }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaLibrarySession

    override fun onDestroy() {
        RadioCommander.onAutoCatalogChanged = null
        RadioCommander.onLiveMetadataChanged = null
        MajsterCarTelemetryAndBookmarks.onTelemetryChangedForHud = null
        MajsterCarCoPilotEngine.onHudStateChanged = null
        MajsterCarCoPilotEngine.onCarDisconnected()
        mediaLibrarySession?.run {
            release()
            mediaLibrarySession = null
        }
        super.onDestroy()
    }
}
