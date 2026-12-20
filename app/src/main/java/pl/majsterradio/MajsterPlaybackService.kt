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
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Odtwarzacz przekierowujący dla Android Auto, powiadomień systemowych i słuchawek Bluetooth:
 * - 1× klik w słuchawkę z mikrofonem (PLAY/PAUSE/HEADSETHOOK w PlaybackService.onMediaButtonEvent):
 *   wybudza Joi (poza Android Auto), a gdy Joi słucha lub mówi — natychmiast anuluje sesję Joi.
 * - 2× klik w słuchawkę (NEXT): następna stacja radiowa / skok +30 s w podcaście.
 * - 3× klik w słuchawkę (PREVIOUS): poprzednia stacja radiowa / cofnięcie o 15 s w podcaście.
 * - Nadpisuje getMediaMetadata(), aby dynamicznie dostarczać oczyszczony tytuł utworu, wykonawcę
 *   oraz pobraną okładkę singla/albumu z RDS do powiadomienia Androida i ekranu Android Auto
 *   bez zrywania lub buforowania strumienia na żywo.
 */
@OptIn(UnstableApi::class)
class MajsterAutoForwardingPlayer(
    exoPlayer: ExoPlayer,
    private val appContext: Context,
    @Suppress("UNUSED_PARAMETER") private val sessionProvider: () -> MediaLibraryService.MediaLibrarySession?
) : ForwardingPlayer(exoPlayer) {

    private val externalListeners = CopyOnWriteArraySet<Player.Listener>()

    override fun addListener(listener: Player.Listener) {
        externalListeners.add(listener)
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        externalListeners.remove(listener)
        super.removeListener(listener)
    }

    override fun getMediaMetadata(): MediaMetadata {
        val base = super.getMediaMetadata()
        if (RadioCommander.isPodcastMode) return base

        val rds = RadioRdsAndTrackArtEngine.currentTrack ?: return base
        val stationName = RadioCommander.currentStationTitle

        val displayTitle = rds.title.ifBlank { rds.displayLine }
        val displayArtist = if (rds.artist.isNotBlank()) {
            "${rds.artist} • $stationName"
        } else {
            stationName
        }

        val builder = base.buildUpon()
            .setTitle(displayTitle)
            .setDisplayTitle(displayTitle)
            .setArtist(displayArtist)
            .setSubtitle(displayArtist)
            .setStation(stationName)

        if (rds.artworkUrl.startsWith("https://")) {
            val cachedTrackArt = OnlineArtworkCache.getCachedBytes(appContext, rds.artworkUrl)
            if (cachedTrackArt != null) {
                builder.setArtworkData(cachedTrackArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }
            builder.setArtworkUri(Uri.parse(rds.artworkUrl))
        }

        return builder.build()
    }

    /**
     * Powiadamia sesję Media3 (powiadomienie systemowe + Android Auto) o zmianie utworu RDS
     * lub dociągnięciu okładki albumu bez dotykania bufora strumienia audio.
     */
    fun notifyLiveMetadataChanged() {
        val snapshot = mediaMetadata
        for (listener in externalListeners) {
            runCatching { listener.onMediaMetadataChanged(snapshot) }
        }
    }

    override fun play() {
        if (JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking) {
            JoiAssistant.cancelActiveSession(appContext)
            return
        }
        super.play()
    }

    override fun pause() {
        if (JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking) {
            JoiAssistant.cancelActiveSession(appContext)
            return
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
            return
        }
        if (RadioCommander.isCurrentPodcastPlaying()) RadioCommander.seekRelativeMs(30_000L)
        else RadioCommander.nextRadioPreset(speakConfirm = false)
    }

    private fun handlePrevAction() {
        if (JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking) {
            JoiAssistant.cancelActiveSession(appContext)
            return
        }
        if (RadioCommander.isCurrentPodcastPlaying()) RadioCommander.seekRelativeMs(-15_000L)
        else RadioCommander.prevRadioPreset(speakConfirm = false)
    }
}

/**
 * Usługa biblioteki multimediów (Android Auto + powiadomienie systemowe + obsługa przycisków słuchawek).
 * Wydzielona z MajsterCore.kt — zachowuje pełną nazwę klasy pl.majsterradio.PlaybackService.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var mediaLibrarySession: MediaLibraryService.MediaLibrarySession? = null
    private lateinit var forwardingPlayer: MajsterAutoForwardingPlayer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val searchResultsCache = ConcurrentHashMap<String, List<MediaItem>>()

    @Volatile private var lastHeadsetSingleTapElapsedMs: Long = 0L

    companion object {
        private const val ROOT_ID = "root_majster_auto"
        private const val TAB_FAV_RADIOS = "tab_fav_radios"
        private const val TAB_RECENT_RADIOS = "tab_recent_radios"
        private const val TAB_ALL_RADIOS = "tab_all_radios"
        private const val TAB_PODCASTS_ROOT = "tab_podcasts_root"
        private const val POD_SUB_FAVORITES = "pod_sub_favorites"
        private const val POD_SUB_OFFLINE = "pod_sub_offline"
        private const val POD_SUB_RECENT = "pod_sub_recent"
        private const val POD_SUB_CATALOG = "pod_sub_catalog"

        private const val ACTION_TOGGLE_FAVORITE_AUTO = "pl.majsterradio.ACTION_TOGGLE_FAVORITE"
        private const val ACTION_TOGGLE_FAVORITE_UI = "ACTION_TOGGLE_FAVORITE"
        const val ACTION_CYCLE_QUALITY = "pl.majsterradio.ACTION_CYCLE_QUALITY"

        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val EXTRA_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val EXTRA_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val EXTRA_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val EXTRA_GROUP_TITLE_HINT = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        private const val STYLE_LIST = 1
        private const val STYLE_GRID = 2
    }

    override fun onCreate() {
        super.onCreate()
        val rawPlayer = RadioCommander.ensurePlayer(this)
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
                val base = super.onConnect(session, controller)
                val sessionCommands = base.availableSessionCommands.buildUpon()
                    .add(SessionCommand(ACTION_TOGGLE_FAVORITE_AUTO, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_TOGGLE_FAVORITE_UI, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_CYCLE_QUALITY, Bundle.EMPTY))
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(base.availablePlayerCommands)
                    .setCustomLayout(buildFavoriteCommandLayout())
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    ACTION_TOGGLE_FAVORITE_AUTO, ACTION_TOGGLE_FAVORITE_UI -> {
                        RadioCommander.toggleCurrentItemFavorite(this@PlaybackService)
                        updateFavoriteLayoutAndNotifyBrowsers()
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    ACTION_CYCLE_QUALITY -> {
                        RadioCommander.cycleStreamQuality()
                        updateFavoriteLayoutAndNotifyBrowsers()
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
                val pkg = controllerInfo.packageName.lowercase(Locale.ROOT)
                val isCarController = pkg.contains("gearhead") || pkg.contains("car") ||
                    RadioCommander.isCarUiMode(this@PlaybackService)
                if (isCarController) {
                    return super.onMediaButtonEvent(session, controllerInfo, intent)
                }

                @Suppress("DEPRECATION")
                val ke: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }

                if (ke == null) return super.onMediaButtonEvent(session, controllerInfo, intent)

                // 1× klik słuchawki (PLAY_PAUSE / HEADSETHOOK / PLAY / PAUSE) na słuchawkach z mikrofonem:
                // - gdy Joi nieaktywna -> natychmiast wywołuje Joi („Tak, słucham?”)
                // - gdy Joi aktywna (słucha lub mówi) -> natychmiast anuluje sesję Joi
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
                    putBoolean(EXTRA_SEARCH_SUPPORTED, true)
                    putBoolean(EXTRA_STYLE_SUPPORTED, true)
                    putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST)
                    putInt(EXTRA_PLAYABLE_HINT, STYLE_GRID)
                }
                val rootItem = MediaItem.Builder()
                    .setMediaId(ROOT_ID)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle("MajsterRadio")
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

                if (parentId.startsWith("radio_cat:")) {
                    val catId = parentId.removePrefix("radio_cat:")
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val stations = OnlineCatalogRepository.getRadiosForCategory(this@PlaybackService, catId)
                        val out = stations.take(100).map { hit ->
                            val catPreset = Catalog.radios.firstOrNull { normalizePl(it.name) == normalizePl(hit.name) }
                            if (catPreset != null) buildRadioPlayableItem(catPreset)
                            else buildOnlineRadioPlayableItem(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl)
                        }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(out, page, pageSize)), params))
                    }
                    return future
                }

                if (parentId.startsWith("pod_cat:")) {
                    val catId = parentId.removePrefix("pod_cat:")
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val channels = OnlineCatalogRepository.getPodcastsForCategory(this@PlaybackService, catId)
                        val out = channels.take(80).map { pod -> buildPodcastChannelBrowsableItem(pod) }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(out, page, pageSize)), params))
                    }
                    return future
                }

                if (parentId.startsWith("pod_chan:")) {
                    val preset = decodePodcastChannelId(parentId.removePrefix("pod_chan:"))
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val eps = RadioCommander.fetchPodcastEpisodesList(preset, maxCount = 45)
                        val httpsArt = preset.artworkUrl.takeIf { it.startsWith("https://") }
                        val fallbackArt = if (httpsArt == null) CarArtGenerator.getPodcastLogoBytes(preset) else null
                        val encodedChanToken = encodePodcastChannelToken(preset)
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
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(out, page, pageSize)), params))
                    }
                    return future
                }

                val items = mutableListOf<MediaItem>()
                when (parentId) {
                    ROOT_ID -> {
                        val favIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_STAR)
                        val recentIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RECENT)
                        val radioIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RADIO)
                        val podIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_PODCAST)
                        items.add(browsableTabOrFolder(TAB_FAV_RADIOS, "Ulubione", "Ulubione stacje radiowe", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS, STYLE_GRID, STYLE_GRID, favIcon))
                        items.add(browsableTabOrFolder(TAB_RECENT_RADIOS, "Ostatnio", "Ostatnio słuchane stacje", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS, STYLE_LIST, STYLE_LIST, recentIcon))
                        items.add(browsableTabOrFolder(TAB_ALL_RADIOS, "Radio", "Setki polskich stacji i kategorie", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS, STYLE_LIST, STYLE_LIST, radioIcon))
                        items.add(browsableTabOrFolder(TAB_PODCASTS_ROOT, "Podcasty", "Ulubione • Offline • Ostatnio • Katalog", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_LIST, STYLE_LIST, podIcon))
                    }
                    TAB_FAV_RADIOS -> {
                        FavoritesAndRecentsStore.getFavoriteRadios(this@PlaybackService).forEach { fav ->
                            val preset = Catalog.radios.firstOrNull { it.name.equals(fav.name, ignoreCase = true) }
                            if (preset != null) items.add(buildRadioPlayableItem(preset))
                            else if (fav.streamUrl.startsWith("http")) {
                                items.add(buildOnlineRadioPlayableItem(fav.name, fav.subtitle, fav.streamUrl, fav.artworkUrl))
                            }
                        }
                    }
                    TAB_RECENT_RADIOS -> {
                        FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService).forEach { rec ->
                            val preset = Catalog.radios.firstOrNull { it.name.equals(rec.name, ignoreCase = true) }
                            if (preset != null) items.add(buildRadioPlayableItem(preset))
                            else if (rec.streamUrl.startsWith("http")) {
                                items.add(buildOnlineRadioPlayableItem(rec.name, rec.subtitle, rec.streamUrl, rec.artworkUrl))
                            }
                        }
                    }
                    TAB_ALL_RADIOS -> {
                        val topIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_TOP)
                        val radioIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RADIO)
                        OnlineCatalogRepository.radioCategories.forEachIndexed { idx, cat ->
                            items.add(
                                browsableTabOrFolder(
                                    "radio_cat:${cat.id}",
                                    cat.title,
                                    cat.subtitle,
                                    MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                                    STYLE_GRID,
                                    STYLE_GRID,
                                    if (idx == 0) topIcon else radioIcon,
                                    "Katalogi Polskich Stacji Online"
                                )
                            )
                        }
                        Catalog.radios.sortedBy { normalizePl(it.name.removePrefix("Radio ").trim()) }.forEach { r ->
                            items.add(buildRadioPlayableItem(r, groupTitle = "Polecane Stacje A–Z"))
                        }
                    }
                    TAB_PODCASTS_ROOT -> {
                        val favIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_STAR)
                        val offlineIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_OFFLINE)
                        val recentIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RECENT)
                        val catalogIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_CATALOG)
                        val favCount = FavoritesAndRecentsStore.getFavoritePodcastsList(this@PlaybackService).size
                        val offlineCount = MajsterOfflineStore.getAllEntries(this@PlaybackService).size
                        val savedCount = PodcastHistoryStore.getAll(this@PlaybackService).size
                        items.add(browsableTabOrFolder(POD_SUB_FAVORITES, "Ulubione", "Ulubione kanały podcastów ($favCount)", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_GRID, STYLE_LIST, favIcon))
                        items.add(browsableTabOrFolder(POD_SUB_OFFLINE, "Offline", if (offlineCount > 0) "Pobrane odcinki bez sieci ($offlineCount)" else "Brak pobranych odcinków", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_LIST, STYLE_LIST, offlineIcon))
                        items.add(browsableTabOrFolder(POD_SUB_RECENT, "Ostatnio", if (savedCount > 0) "Wznów słuchane odcinki ($savedCount)" else "Ostatnio słuchane odcinki", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_LIST, STYLE_LIST, recentIcon))
                        items.add(browsableTabOrFolder(POD_SUB_CATALOG, "Katalog", "Polskie rankingi i kategorie tematyczne", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_LIST, STYLE_LIST, catalogIcon))
                    }
                    POD_SUB_FAVORITES -> FavoritesAndRecentsStore.getFavoritePodcastsList(this@PlaybackService).forEach { p ->
                        items.add(buildPodcastChannelBrowsableItem(p))
                    }
                    POD_SUB_OFFLINE -> {
                        val offlineList = MajsterOfflineStore.getAllEntries(this@PlaybackService)
                        offlineList.forEachIndexed { idx, entry ->
                            val saved = PodcastHistoryStore.getForEpisode(this@PlaybackService, entry.audioUrl, entry.episodeTitle)
                            val statusTag = when {
                                saved?.isCompleted == true -> "✓ Ukończono"
                                saved != null && saved.positionMs > 10_000L -> "↺ od ${(saved.positionMs / 60_000L).coerceAtLeast(1L)} min"
                                else -> MajsterOfflineStore.formatSizeMb(entry.fileSizeBytes)
                            }
                            val cachedArt = OnlineArtworkCache.getCachedBytes(this@PlaybackService, entry.artworkUrl)
                            val meta = MediaMetadata.Builder()
                                .setTitle(entry.episodeTitle)
                                .setArtist(entry.podcastName)
                                .setSubtitle("⬇ ${entry.podcastName} • $statusTag")
                                .setDescription(entry.description)
                                .setExtras(Bundle().apply { putBoolean("is_podcast", true) })
                                .setIsBrowsable(false)
                                .setIsPlayable(true)
                            if (cachedArt != null) {
                                meta.setArtworkData(cachedArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                            } else {
                                val fallback = CarArtGenerator.getPngBytes(
                                    "OFF_${entry.podcastName}",
                                    entry.podcastName.take(8).uppercase(Locale.ROOT),
                                    "OFFLINE",
                                    "#1E293B",
                                    "#0F172A",
                                    entry.accentHex
                                )
                                meta.setArtworkData(fallback, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                            }
                            items.add(MediaItem.Builder().setMediaId("offline_ep:$idx").setMediaMetadata(meta.build()).build())
                        }
                    }
                    POD_SUB_RECENT -> {
                        val savedList = PodcastHistoryStore.getAll(this@PlaybackService).take(25)
                        if (savedList.isNotEmpty()) {
                            savedList.forEachIndexed { idx, s ->
                                val min = (s.positionMs / 60000L).coerceAtLeast(1L)
                                val subLabel = if (s.isCompleted) "${s.podcastName} • ✓ Ukończono" else "${s.podcastName} • ↺ od $min min"
                                val matchedPod = OnlineCatalogRepository.findPodcastByName(this@PlaybackService, s.podcastName)
                                val httpsArt = s.artworkUrl.ifBlank { matchedPod?.artworkUrl.orEmpty() }.takeIf { it.startsWith("https://") }
                                val cachedSavedBytes = if (httpsArt != null) OnlineArtworkCache.getCachedBytes(this@PlaybackService, httpsArt) else null
                                val meta = MediaMetadata.Builder()
                                    .setTitle(s.episodeTitle)
                                    .setArtist(s.podcastName)
                                    .setSubtitle(subLabel)
                                    .setExtras(Bundle().apply { putBoolean("is_podcast", true) })
                                    .setIsBrowsable(false)
                                    .setIsPlayable(true)
                                when {
                                    cachedSavedBytes != null -> {
                                        meta.setArtworkData(cachedSavedBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                        if (httpsArt != null) meta.setArtworkUri(Uri.parse(httpsArt))
                                    }
                                    httpsArt != null -> meta.setArtworkUri(Uri.parse(httpsArt))
                                    else -> {
                                        val art = matchedPod?.let { CarArtGenerator.getPodcastLogoBytes(it) }
                                            ?: CarArtGenerator.getPngBytes("HIST_${s.podcastName}", s.podcastName.take(8).uppercase(Locale.ROOT), "WZNÓW", "#1E293B", "#0F172A", s.accentHex)
                                        meta.setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                    }
                                }
                                items.add(MediaItem.Builder().setMediaId("saved:$idx").setMediaMetadata(meta.build()).build())
                            }
                        } else {
                            Catalog.podcasts.take(6).forEach { p -> items.add(buildPodcastChannelBrowsableItem(p)) }
                        }
                    }
                    POD_SUB_CATALOG -> {
                        val topIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_TOP)
                        val podIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_PODCAST)
                        OnlineCatalogRepository.podcastCategories.forEachIndexed { idx, cat ->
                            items.add(
                                browsableTabOrFolder(
                                    "pod_cat:${cat.id}",
                                    cat.title,
                                    cat.subtitle,
                                    MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                                    STYLE_GRID,
                                    STYLE_LIST,
                                    if (idx == 0) topIcon else podIcon,
                                    "Polskie Podcasty — Kategorie"
                                )
                            )
                        }
                    }
                }
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(items, page, pageSize)), params))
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
                    return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(mutableListOf(def), 0, C.TIME_UNSET))
                }
                if (req.localConfiguration?.uri != null) {
                    return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex.coerceAtLeast(0), startPositionMs))
                }
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                serviceScope.launch {
                    val resolvedPair = resolveRequestedMediaItem(req)
                    mainHandler.post { updateFavoriteLayoutAndNotifyBrowsers() }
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
                val req = mediaItems.firstOrNull()
                if (req == null) {
                    return Futures.immediateFuture(mutableListOf(RadioCommander.prepareRadioStateForAuto(Catalog.radios.first())))
                }
                if (req.localConfiguration?.uri != null) return Futures.immediateFuture(mediaItems)
                val future = SettableFuture.create<MutableList<MediaItem>>()
                serviceScope.launch {
                    val resolvedPair = resolveRequestedMediaItem(req)
                    mainHandler.post { updateFavoriteLayoutAndNotifyBrowsers() }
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
                    val isCar = browser.packageName.lowercase(Locale.ROOT).let { it.contains("gearhead") || it.contains("car") }
                    val results = performAutoLibrarySearch(query, playablePodcastsForAppSearch = !isCar)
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
                    return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(cached, page, pageSize)), params))
                }
                val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                serviceScope.launch {
                    val isCar = browser.packageName.lowercase(Locale.ROOT).let { it.contains("gearhead") || it.contains("car") }
                    val results = performAutoLibrarySearch(query, playablePodcastsForAppSearch = !isCar)
                    searchResultsCache[key] = results
                    future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(results, page, pageSize)), params))
                }
                return future
            }
        }

        mediaLibrarySession = MediaLibraryService.MediaLibrarySession.Builder(this, forwardingPlayer, callback)
            .setSessionActivity(openAppIntent)
            .build()

        RadioCommander.onAutoCatalogChanged = {
            mainHandler.post { updateFavoriteLayoutAndNotifyBrowsers() }
        }
        RadioCommander.onLiveMetadataChanged = {
            mainHandler.post { forwardingPlayer.notifyLiveMetadataChanged() }
        }
    }

    private fun encodePodcastChannelToken(p: PodcastPreset): String {
        OnlineCatalogRepository.registerPodcast(p)
        return listOf(p.name, p.rssUrls.firstOrNull().orEmpty(), p.artworkUrl, p.itunesId)
            .joinToString("|") { URLEncoder.encode(it, "UTF-8") }
    }

    private fun decodePodcastChannelId(token: String): PodcastPreset {
        if (!token.contains("|")) {
            return OnlineCatalogRepository.findPodcastByName(this, token)
                ?: OnlineCatalogRepository.buildDynamicPodcastPreset(token, "Polski Podcast", "")
        }
        val parts = token.split("|")
        val name = URLDecoder.decode(parts.getOrNull(0).orEmpty(), "UTF-8").ifBlank { "Podcast" }
        val rss = URLDecoder.decode(parts.getOrNull(1).orEmpty(), "UTF-8")
        val art = URLDecoder.decode(parts.getOrNull(2).orEmpty(), "UTF-8")
        val id = URLDecoder.decode(parts.getOrNull(3).orEmpty(), "UTF-8")
        OnlineCatalogRepository.findPodcastByName(this, name)?.let { existing ->
            if (existing.rssUrls.isNotEmpty() || existing.itunesId.isNotBlank() || rss.isBlank()) return existing
        }
        return OnlineCatalogRepository.buildDynamicPodcastPreset(name, "Polski Podcast", rss, art, id).also {
            OnlineCatalogRepository.registerPodcast(it)
        }
    }

    private fun paginate(list: List<MediaItem>, page: Int, pageSize: Int): List<MediaItem> {
        if (pageSize <= 0) return list
        val from = (page.coerceAtLeast(0) * pageSize).coerceAtMost(list.size)
        val to = (from + pageSize).coerceAtMost(list.size)
        return list.subList(from, to)
    }

    private fun buildFavoriteCommandLayout(): List<CommandButton> {
        val isFav = RadioCommander.isCurrentItemFavorite(this)
        val starBtn = CommandButton.Builder()
            .setSessionCommand(SessionCommand(ACTION_TOGGLE_FAVORITE_AUTO, Bundle.EMPTY))
            .setDisplayName(if (isFav) "Usuń z Ulubionych" else "Dodaj do Ulubionych")
            .setIconResId(if (isFav) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off)
            .setEnabled(true)
            .build()
        return listOf(starBtn)
    }

    private fun updateFavoriteLayoutAndNotifyBrowsers() {
        val s = mediaLibrarySession ?: return
        runCatching {
            s.setCustomLayout(buildFavoriteCommandLayout())
            s.notifyChildrenChanged(TAB_FAV_RADIOS, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(TAB_RECENT_RADIOS, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(POD_SUB_FAVORITES, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(POD_SUB_OFFLINE, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(POD_SUB_RECENT, Int.MAX_VALUE, null)
        }
    }

    private fun performAutoLibrarySearch(
        rawQuery: String,
        @Suppress("UNUSED_PARAMETER") playablePodcastsForAppSearch: Boolean
    ): List<MediaItem> {
        val q = rawQuery.trim()
        val norm = normalizePl(q)
        if (norm.isBlank()) {
            return Catalog.radios.take(8).map { buildRadioPlayableItem(it, groupTitle = "Stacje radiowe") }
        }
        val out = mutableListOf<MediaItem>()

        Catalog.radios.filter { r ->
            normalizePl(r.name).contains(norm) || normalizePl(r.subtitle).contains(norm) ||
                r.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { out.add(buildRadioPlayableItem(it, groupTitle = "Stacje radiowe")) }

        RadioCommander.searchRadioBrowserStations(q, limit = 16).forEach { hit ->
            val exists = out.any { normalizePl(it.mediaMetadata.title?.toString()) == normalizePl(hit.name) }
            if (!exists) {
                out.add(buildOnlineRadioPlayableItem(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl, groupTitle = "Stacje radiowe"))
            }
        }

        Catalog.podcasts.filter { p ->
            normalizePl(p.name).contains(norm) || normalizePl(p.subtitle).contains(norm) ||
                p.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { p -> out.add(buildPodcastChannelBrowsableItem(p, groupTitle = "Polskie Podcasty")) }

        OnlineCatalogRepository.searchItunesPodcastsOnline(q, limit = 16, strictPolishOnly = true).forEach { pod ->
            val exists = out.any { normalizePl(it.mediaMetadata.title?.toString()) == normalizePl(pod.name) }
            if (!exists) {
                out.add(buildPodcastChannelBrowsableItem(pod, groupTitle = "Polskie Podcasty"))
            }
        }

        OnlineArtworkCache.prefetchUrlsInBackground(this, out.mapNotNull { it.mediaMetadata.artworkUri?.toString() })
        return out.take(40)
    }

    private fun buildRadioPlayableItem(r: RadioPreset, groupTitle: String? = null): MediaItem {
        val art = CarArtGenerator.getRadioLogoBytes(r)
        val extras = Bundle().apply {
            putBoolean("is_podcast", false)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(r.name)
            .setSubtitle(r.subtitle)
            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setExtras(extras)
            .setIsBrowsable(false)
            .setIsPlayable(true)
        return MediaItem.Builder().setMediaId("radio:${r.name}").setMediaMetadata(meta.build()).build()
    }

    private fun buildOnlineRadioPlayableItem(
        name: String,
        subtitle: String,
        streamUrl: String,
        artworkUrl: String = "",
        groupTitle: String? = null
    ): MediaItem {
        val encName = URLEncoder.encode(name, "UTF-8")
        val encSub = URLEncoder.encode(subtitle, "UTF-8")
        val encUrl = URLEncoder.encode(streamUrl, "UTF-8")
        val encArt = URLEncoder.encode(artworkUrl, "UTF-8")
        val extras = Bundle().apply {
            putBoolean("is_podcast", false)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(name)
            .setSubtitle(subtitle.ifBlank { "Polskie Radio Online" })
            .setExtras(extras)
            .setIsBrowsable(false)
            .setIsPlayable(true)
        val cachedBytes = OnlineArtworkCache.getCachedBytes(this, artworkUrl)
        when {
            cachedBytes != null -> {
                meta.setArtworkData(cachedBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                if (artworkUrl.startsWith("https://")) meta.setArtworkUri(Uri.parse(artworkUrl))
            }
            artworkUrl.startsWith("https://") -> meta.setArtworkUri(Uri.parse(artworkUrl))
            else -> meta.setArtworkData(CarArtGenerator.getOnlineStationFallbackBytes(name), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder().setMediaId("online_radio:$encName:::$encSub:::$encUrl:::$encArt").setMediaMetadata(meta.build()).build()
    }

    private fun buildPodcastChannelBrowsableItem(p: PodcastPreset, groupTitle: String? = null): MediaItem {
        val extras = Bundle().apply {
            putBoolean("is_podcast", true)
            putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(p.name)
            .setSubtitle(p.subtitle)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setExtras(extras)
        val cachedBytes = OnlineArtworkCache.getCachedBytes(this, p.artworkUrl)
        when {
            cachedBytes != null -> {
                meta.setArtworkData(cachedBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                if (p.artworkUrl.startsWith("https://")) meta.setArtworkUri(Uri.parse(p.artworkUrl))
            }
            p.artworkUrl.startsWith("https://") -> meta.setArtworkUri(Uri.parse(p.artworkUrl))
            else -> meta.setArtworkData(CarArtGenerator.getPodcastLogoBytes(p), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder().setMediaId("pod_chan:${encodePodcastChannelToken(p)}").setMediaMetadata(meta.build()).build()
    }

    private fun browsableTabOrFolder(
        id: String,
        title: String,
        sub: String,
        mediaType: Int,
        browsableChildStyle: Int,
        playableChildStyle: Int,
        artBytes: ByteArray,
        groupTitle: String? = null
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_BROWSABLE_HINT, browsableChildStyle)
            putInt(EXTRA_PLAYABLE_HINT, playableChildStyle)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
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

    private suspend fun resolveRequestedMediaItem(req: MediaItem): Pair<MediaItem, Long> {
        val id = req.mediaId
        val searchQuery = req.requestMetadata.searchQuery
        return try {
            when {
                !searchQuery.isNullOrBlank() -> resolveVoiceSearchForAuto(searchQuery)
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
                    val preset = decodePodcastChannelId(id.removePrefix("pod_latest:"))
                    val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                    if (eps.isNotEmpty()) RadioCommander.preparePodcastStateForAuto(preset, eps.first())
                    else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                id.startsWith("pod_ep:") -> {
                    val payload = id.removePrefix("pod_ep:")
                    val chanToken = payload.substringBefore(":::")
                    val epIdx = payload.substringAfter(":::", "0").toIntOrNull() ?: 0
                    val preset = decodePodcastChannelId(chanToken)
                    val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                    val ep = eps.getOrNull(epIdx) ?: eps.firstOrNull()
                    if (ep != null) RadioCommander.preparePodcastStateForAuto(preset, ep)
                    else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                id.startsWith("offline_ep:") -> {
                    val idx = id.removePrefix("offline_ep:").toIntOrNull() ?: 0
                    val entry = MajsterOfflineStore.getAllEntries(this@PlaybackService).getOrNull(idx)
                    if (entry != null) {
                        val preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
                            this@PlaybackService,
                            entry.podcastName,
                            entry.artworkUrl,
                            entry.rssUrl,
                            entry.itunesId
                        )
                        RadioCommander.preparePodcastStateForAuto(preset, entry.toEpisodeItem())
                    } else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                id.startsWith("saved:") -> {
                    val idx = id.removePrefix("saved:").toIntOrNull() ?: 0
                    val s = PodcastHistoryStore.getAll(this@PlaybackService).getOrNull(idx)
                    if (s != null) {
                        val preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(this@PlaybackService, s.podcastName, s.artworkUrl)
                        RadioCommander.preparePodcastStateForAuto(
                            preset,
                            EpisodeItem(s.episodeTitle, s.audioUrl, durationMs = s.durationMs, artworkUrl = s.artworkUrl)
                        )
                    } else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                else -> withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
            }
        } catch (_: Throwable) {
            withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
        }
    }

    private suspend fun resolveVoiceSearchForAuto(query: String): Pair<MediaItem, Long> {
        val norm = normalizePl(query)
        val cleanTarget = norm.replace("wlacz", "")
            .replace("odtworz", "")
            .replace("posluchaj", "")
            .replace("podcast", "")
            .replace("radio", "")
            .trim()
            .ifBlank { norm }

        if (norm.contains("podcast") ||
            Catalog.podcasts.any { normalizePl(it.name).contains(cleanTarget) || it.keywords.any { k -> cleanTarget.contains(k) } }
        ) {
            val knownPods = OnlineCatalogRepository.getAllKnownPodcastsMerged(this)
            val preset = knownPods.firstOrNull { p ->
                normalizePl(p.name).contains(cleanTarget) || p.keywords.any { cleanTarget.contains(it) }
            } ?: OnlineCatalogRepository.searchItunesPodcastsOnline(cleanTarget, limit = 3, strictPolishOnly = true).firstOrNull()

            if (preset != null) {
                val latestSaved = PodcastHistoryStore.getLatestForPodcast(this, preset.name)
                if (latestSaved != null) {
                    return RadioCommander.preparePodcastStateForAuto(
                        preset,
                        EpisodeItem(
                            title = latestSaved.episodeTitle,
                            audioUrl = latestSaved.audioUrl,
                            durationMs = latestSaved.durationMs,
                            artworkUrl = latestSaved.artworkUrl
                        )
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

        return withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaLibrarySession

    override fun onDestroy() {
        RadioCommander.onAutoCatalogChanged = null
        RadioCommander.onLiveMetadataChanged = null
        mediaLibrarySession?.run {
            release()
            mediaLibrarySession = null
        }
        super.onDestroy()
    }
}
