package pl.majsterradio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Centralny sterownik odtwarzania 2049:
 * - zarządza instancją ExoPlayer (strumienie HTTP/ICY oraz pliki lokalne Offline),
 * - obsługuje Cold-Start Audio dla Android Auto (automatyczny rozruch strumienia,
 *   ochrona przed wyciszeniem userGain=0 z telefonu i czysty routing audio projekcji),
 * - natychmiast rejestruje stacje i podcasty w „Ostatnio słuchanych” oraz odświeża „Ulubione”.
 */
object RadioCommander {
    const val ACTION_UI_UPDATE = "pl.majsterradio.ACTION_UI_UPDATE"
    const val EXTRA_STATUS_TEXT = "extra_status_text"
    private const val CORE_PREFS = "k2049_core_prefs"
    private const val KEY_TTS_MUTED = "tts_muted"
    private const val KEY_USER_GAIN = "user_gain"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    var appContext: Context? = null
    var player: ExoPlayer? = null
    private var sessionControllerFuture: ListenableFuture<MediaController>? = null

    @Volatile var isMainUiInForeground: Boolean = false

    var channelTitle: String = "Terminal 2049"
    var statusDetail: String = "Gotowy do odbioru HD"
    var frequencyTag: String = "98.4 MHZ"
    var activeId: String = ""
    var isPlaying: Boolean = false

    var guardEnabled: Boolean
        get() = VoiceGuardService.guardEnabled
        set(value) { VoiceGuardService.guardEnabled = value }

    var guardStatusText: String = "WYŁ. • DYFUZJA 3D"
    @Volatile var ttsMuted: Boolean = false
    @Volatile var userGain: Float = 0.85f
    @Volatile var gainBeforeMute: Float = 0.70f
    @Volatile var pausedForActiveJoi: Boolean = false
    private var playbackSpeedState: Float = 1.0f
    val playbackSpeed: Float get() = playbackSpeedState

    var currentPodcastPreset: PodcastPreset? = null
    var currentEpisodeItem: EpisodeItem? = null
    val currentEpisode: EpisodeItem? get() = currentEpisodeItem
    val isPodcastMode: Boolean get() = currentPodcastPreset != null

    val currentStationTitle: String
        get() = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle

    val currentStationSubtitle: String
        get() = currentOnlineRadioHit?.subtitle ?: lastActiveRadioPreset?.subtitle ?: statusDetail

    val currentStreamUrl: String
        get() = currentStreamVariants.getOrNull(currentStreamIndex)?.url.orEmpty()

    val currentStationArtworkUrl: String
        get() = currentArtUrl

    val currentArtworkUrl: String
        get() {
            if (currentPodcastPreset == null) {
                val trackArt = RadioRdsAndTrackArtEngine.currentTrack?.artworkUrl.orEmpty()
                if (trackArt.startsWith("http")) return trackArt
            }
            return currentArtUrl
        }

    val currentLiveTrackTitle: String
        get() = liveRdsTrack.ifBlank { statusDetail }

    var liveRdsTrack: String = ""
        private set

    val liveTrackHistory = CopyOnWriteArrayList<String>()

    var currentStreamVariants: List<StreamVariant> = emptyList()
        private set

    var currentStreamIndex: Int = 0
        private set

    private var currentArtBytes: ByteArray? = null
    private var currentArtUrl: String = ""
    private var currentOnlineRadioHit: OnlineRadioHit? = null
    private var audioDuckedState: Boolean = false
    val audioDucked: Boolean get() = audioDuckedState

    @Volatile private var btVoiceSessionInProgress: Boolean = false
    @Volatile private var resumePlaybackAfterBtVoice: Boolean = false
    @Volatile private var explicitPauseDuringBtVoice: Boolean = false
    private var btRestoreJob: Job? = null
    private var audioDeviceCallbackRegistered: Boolean = false

    @Volatile private var waitingForNetworkRecovery: Boolean = false
    @Volatile private var lastActiveRadioPreset: RadioPreset? = null
    @Volatile private var lastCustomRadioQuery: String? = null
    private var networkCallbackRegistered: Boolean = false
    @Volatile private var autoAdvancingEpisode: Boolean = false

    var onStateChanged: (() -> Unit)? = null
    var onProgressTick: ((Long, Long) -> Unit)? = null
    var onAutoCatalogChanged: (() -> Unit)? = null
    var onLiveMetadataChanged: (() -> Unit)? = null
    var onFavoritesOrRecentsChanged: (() -> Unit)? = null

    private val progressSaveRunnable = object : Runnable {
        override fun run() {
            val ctx = appContext
            val p = player
            val pod = currentPodcastPreset
            val ep = currentEpisodeItem
            if (ctx != null && p != null && pod != null && ep != null) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.takeIf { it > 0L } ?: ep.durationMs.coerceAtLeast(0L)
                if (p.isPlaying && pos > 4000L) {
                    val doneNow = PodcastHistoryStore.isPositionConsideredCompleted(pos, dur)
                    PodcastHistoryStore.save(
                        ctx,
                        SavedProgress(
                            audioUrl = ep.audioUrl,
                            podcastName = pod.name,
                            episodeTitle = ep.title,
                            positionMs = pos,
                            durationMs = dur,
                            accentHex = pod.accentHex,
                            updatedAt = System.currentTimeMillis(),
                            artworkUrl = ep.artworkUrl.ifBlank { pod.artworkUrl },
                            isCompleted = doneNow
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
            val prefs = app.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)
            ttsMuted = prefs.getBoolean(KEY_TTS_MUTED, false)
            val sysFraction = readSystemMusicFraction(app)
            userGain = sysFraction ?: prefs.getFloat(KEY_USER_GAIN, 0.85f).coerceIn(0.0f, 1.0f)
            if (userGain > 0.05f) gainBeforeMute = userGain

            RadioRdsAndTrackArtEngine.onRdsTrackUpdated = { track ->
                handleEngineRdsUpdate(track)
            }

            VoiceGuardService.getSensitivity(app)
            registerAudioOutputRouteWatcher(app)
            registerForestNetworkRecoveryWatcher(app)
            OnlineCatalogRepository.warmUpInBackground(app)
            JoiAssistant.init(app)
            ensurePlaybackServiceRunning()
            mainHandler.postDelayed(progressSaveRunnable, 2000L)
        }
    }

    fun notifyFavoritesOrRecentsChanged(ctx: Context? = appContext) {
        mainHandler.post {
            onFavoritesOrRecentsChanged?.invoke()
            onAutoCatalogChanged?.invoke()
            onStateChanged?.invoke()
            val c = ctx ?: appContext
            if (c != null) {
                runCatching {
                    c.sendBroadcast(
                        Intent(ACTION_UI_UPDATE)
                            .setPackage(c.packageName)
                            .putExtra(EXTRA_STATUS_TEXT, statusDetail)
                    )
                }
            }
        }
    }

    private fun handleEngineRdsUpdate(track: RdsTrackInfo?) {
        if (currentPodcastPreset != null) return

        liveTrackHistory.clear()
        RadioRdsAndTrackArtEngine.trackHistory.forEach { item ->
            liveTrackHistory.add(item.displayLine)
        }

        if (track != null && track.displayLine.isNotBlank()) {
            liveRdsTrack = track.displayLine
            statusDetail = "♪ ${track.displayLine}"
        } else {
            liveRdsTrack = ""
            if (isPlaying) {
                statusDetail = "$currentStationSubtitle • NA ŻYWO"
            }
        }
        onLiveMetadataChanged?.invoke()
        onAutoCatalogChanged?.invoke()
        notifyUiState(appContext)
    }

    private fun readSystemMusicFraction(ctx: Context): Float? = try {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
            (cur.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        } else null
    } catch (_: Throwable) {
        null
    }

    fun getGuardSensitivity(ctx: Context? = appContext): Int {
        val c = ctx ?: appContext
        return if (c != null) VoiceGuardService.getSensitivity(c) else VoiceGuardService.guardSensitivity
    }

    fun setGuardSensitivity(ctx: Context? = appContext, level: Int): Int {
        val c = ctx ?: appContext ?: return level.coerceIn(1, 5)
        return VoiceGuardService.setSensitivity(c, level)
    }

    fun isCurrentEpisodeOffline(ctx: Context? = appContext): Boolean {
        val c = ctx ?: appContext ?: return false
        val ep = currentEpisodeItem ?: return false
        return MajsterOfflineStore.isDownloaded(c, ep.audioUrl)
    }

    fun getCachedEpisodesInstant(podcastName: String): List<EpisodeItem>? =
        MajsterStreamAndRssFetcher.getCachedEpisodesInstant(podcastName)

    private fun resetRadioRdsState() {
        liveRdsTrack = ""
        liveTrackHistory.clear()
    }

    fun getCurrentStreamQualityLabel(): String {
        val ctx = appContext
        if (currentPodcastPreset != null) {
            return if (ctx != null && isCurrentEpisodeOffline(ctx)) "Podcast • Offline" else "Podcast RSS"
        }
        val v = currentStreamVariants.getOrNull(currentStreamIndex) ?: return "128k LIVE"
        return if (currentStreamVariants.size > 1) {
            "${v.label} (${currentStreamIndex + 1}/${currentStreamVariants.size})"
        } else {
            v.label
        }
    }

    fun getCurrentStreamShortBadge(): String {
        val ctx = appContext
        if (currentPodcastPreset != null) {
            return if (ctx != null && isCurrentEpisodeOffline(ctx)) "OFFLINE" else "RSS"
        }
        return currentStreamVariants.getOrNull(currentStreamIndex)?.label ?: "128k MP3"
    }

    fun getAvailableStreamVariants(): List<StreamVariant> = currentStreamVariants
    fun getAvailableQualitiesForCurrentRadio(): List<StreamVariant> = currentStreamVariants
    fun getActiveStreamQualityLabel(): String = getCurrentStreamShortBadge()

    fun selectStreamQualityIndex(index: Int): String {
        if (currentPodcastPreset != null || currentStreamVariants.isEmpty()) return getCurrentStreamShortBadge()
        val safeIdx = index.coerceIn(0, currentStreamVariants.size - 1)
        currentStreamIndex = safeIdx
        val chosen = currentStreamVariants[safeIdx]
        val stName = currentStationTitle
        val stSub = currentStationSubtitle
        frequencyTag = "STREAM • ${chosen.label}"
        statusDetail = "$stSub • ${chosen.label}"
        playUrlInternal(chosen.url, chosen.url, stName, stSub, currentArtBytes, 0L, currentArtUrl, "", stName, false)
        notifyUiState()
        return getCurrentStreamShortBadge()
    }

    fun selectStreamQuality(index: Int): String = selectStreamQualityIndex(index)
    fun selectStreamVariant(index: Int): String = selectStreamQualityIndex(index)

    fun cycleStreamQuality(): String {
        if (currentPodcastPreset != null) return getCurrentStreamShortBadge()
        if (currentStreamVariants.size <= 1) {
            val stName = currentStationTitle
            scope.launch(Dispatchers.IO) {
                val hits = searchRadioBrowserStations(stName, limit = 8)
                val extra = hits.flatMap { it.variants }
                if (extra.size > 1) {
                    withContext(Dispatchers.Main) {
                        val merged = (currentStreamVariants + extra).distinctBy { it.label }
                        if (merged.size > 1) {
                            currentStreamVariants = merged
                            selectStreamQualityIndex(1 % merged.size)
                        }
                    }
                }
            }
            return getCurrentStreamShortBadge()
        }
        return selectStreamQualityIndex((currentStreamIndex + 1) % currentStreamVariants.size)
    }

    fun getCurrentRadioEpgCard(): String = RadioEpgEngine.buildEpgCard(
        stationName = currentStationTitle,
        stationSubtitle = currentStationSubtitle,
        currentRdsTrack = liveRdsTrack,
        trackHistory = liveTrackHistory.toList(),
        streamQualityBadge = getCurrentStreamQualityLabel()
    )

    fun isCarUiMode(ctx: Context): Boolean = try {
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_CAR
    } catch (_: Throwable) {
        false
    }

    fun isCarSessionOrUiActive(ctx: Context? = appContext): Boolean {
        if (MajsterCarCoPilotEngine.isCarSessionConnected) return true
        return ctx != null && isCarUiMode(ctx)
    }

    /**
     * Gdy podłączone jest Android Auto, NIGDY nie wymuszamy ręcznie urządzenia Bluetooth A2DP
     * na ExoPlayerze — inaczej dźwięk ucieka z kanału projekcji Android Auto!
     */
    fun findConnectedBluetoothAudioOutput(ctx: Context? = appContext): AudioDeviceInfo? {
        val c = ctx ?: return null
        if (isCarSessionOrUiActive(c)) return null
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun hasBluetoothHeadsetConnected(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        return JoiHeadsetDetector.isHeadsetWithMicConnected(c)
    }

    fun isExternalHeadsetOutputConnected(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Throwable) {
            false
        }
    }

    @OptIn(UnstableApi::class)
    private fun syncPreferredBluetoothDeviceOnPlayer() {
        val ctx = appContext ?: return
        val exo = player ?: return
        val btOut = if (isCarSessionOrUiActive(ctx)) null else findConnectedBluetoothAudioOutput(ctx)
        runCatching { exo.setPreferredAudioDevice(btOut) }
    }

    /**
     * Wywoływane przy podłączeniu i odłączeniu Android Auto:
     * zwalnia blokadę Bluetooth A2DP na rzecz projekcji samochodowej i odblokowuje głośność,
     * jeśli telefon miał wcześniej wyciszone multimedia (STREAM_MUSIC = 0) w kieszeni.
     */
    fun refreshAudioRoutingForCarConnection(ctx: Context? = appContext) {
        val c = ctx ?: appContext ?: return
        if (appContext == null) init(c)
        mainHandler.post {
            forceNormalBluetoothAudioMode(c)
            if (isCarSessionOrUiActive(c)) {
                ensureAudibleVolumeForCarIfNeeded(c)
                audioDuckedState = false
            }
            syncPreferredBluetoothDeviceOnPlayer()
            player?.volume = currentExoGainForState()
        }
    }

    private fun ensureAudibleVolumeForCarIfNeeded(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val maxSteps = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val curStep = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            }
            if (curStep <= 0) {
                val safeCarStep = (maxSteps * 0.55f).roundToInt().coerceIn(1, maxSteps)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, safeCarStep, 0)
                userGain = (safeCarStep.toFloat() / maxSteps.toFloat()).coerceIn(0.35f, 1.0f)
            } else if (userGain <= 0.05f) {
                userGain = (curStep.toFloat() / maxSteps.toFloat()).coerceAtLeast(0.5f)
            }
        }
    }

    /**
     * Zimny start odtwarzania dla Android Auto:
     * Gdy samochód wyśle komendę Play do pustego odtwarzacza (bez wcześniejszego otwierania aplikacji
     * na telefonie), automatycznie ładuje ostatnio słuchaną stację lub domyślny preset i uruchamia dźwięk.
     */
    fun playOrBootstrapForAuto(ctx: Context) {
        val app = ctx.applicationContext
        if (appContext == null) init(app)
        mainHandler.post {
            waitingForNetworkRecovery = false
            explicitPauseDuringBtVoice = false
            pausedForActiveJoi = false
            audioDuckedState = false
            ensureAudibleVolumeForCarIfNeeded(app)
            forceNormalBluetoothAudioMode(app)

            val exo = ensurePlayer(app)
            syncPreferredBluetoothDeviceOnPlayer()
            exo.volume = currentExoGainForState()

            if (exo.currentMediaItem != null) {
                if (exo.playbackState == Player.STATE_IDLE || exo.playbackState == Player.STATE_ENDED) {
                    exo.prepare()
                }
                exo.play()
                notifyUiState(app)
                return@post
            }

            // Zimny start: ExoPlayer jest pusty -> odpalamy ostatnio słuchaną stację (lub pierwszą z katalogu)
            val recentRadio = FavoritesAndRecentsStore.getRecentRadios(app).firstOrNull()
            if (recentRadio != null) {
                val presetMatch = Catalog.radios.firstOrNull {
                    it.name.equals(recentRadio.name, ignoreCase = true)
                }
                if (presetMatch != null) {
                    playRadioPreset(presetMatch, speakConfirm = false)
                    return@post
                } else if (recentRadio.streamUrl.startsWith("http")) {
                    playOnlineRadioDirect(
                        name = recentRadio.name,
                        subtitle = recentRadio.subtitle,
                        streamUrl = recentRadio.streamUrl,
                        artworkUrl = recentRadio.artworkUrl,
                        speakConfirm = false
                    )
                    return@post
                }
            }
            playRadioPreset(Catalog.radios.first(), speakConfirm = false)
        }
    }

    private fun registerAudioOutputRouteWatcher(ctx: Context) {
        if (audioDeviceCallbackRegistered) return
        audioDeviceCallbackRegistered = true
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    mainHandler.post {
                        syncPreferredBluetoothDeviceOnPlayer()
                        notifyUiState(ctx)
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    mainHandler.post {
                        syncPreferredBluetoothDeviceOnPlayer()
                        notifyUiState(ctx)
                    }
                }
            }, mainHandler)
        }
    }

    private fun registerForestNetworkRecoveryWatcher(ctx: Context) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!waitingForNetworkRecovery) return
                    mainHandler.postDelayed({
                        if (waitingForNetworkRecovery && hasActiveInternet(ctx)) {
                            resumeAfterForestSignalReturn()
                        }
                    }, 900L)
                }
            })
        }
    }

    fun hasActiveInternet(ctx: Context? = appContext): Boolean {
        val c = ctx ?: appContext ?: return true
        return try {
            val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val caps = if (net != null) cm.getNetworkCapabilities(net) else null
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } catch (_: Throwable) {
            true
        }
    }

    private fun resumeAfterForestSignalReturn() {
        waitingForNetworkRecovery = false
        val pod = currentPodcastPreset
        val ep = currentEpisodeItem
        if (pod != null && ep != null) {
            playPodcastEpisode(pod, ep, autoResume = true, speakConfirm = false)
            return
        }
        val onlineHit = currentOnlineRadioHit
        if (onlineHit != null && onlineHit.streamUrl.startsWith("http")) {
            val chosen = currentStreamVariants.getOrNull(currentStreamIndex)?.url ?: onlineHit.streamUrl
            playUrlInternal(chosen, chosen, onlineHit.name, onlineHit.subtitle, currentArtBytes, 0L, onlineHit.artworkUrl, "", onlineHit.name, false)
            return
        }
        val radio = lastActiveRadioPreset ?: Catalog.radios.firstOrNull { "R:${it.name}" == activeId }
        if (radio != null) {
            playRadioPreset(radio, speakConfirm = false)
            return
        }
        val customQ = lastCustomRadioQuery
        if (!customQ.isNullOrBlank()) playOnlineRadioByName(customQ, speakConfirm = false)
    }

    fun notifyBtVoiceSessionStarting(ctx: Context? = appContext) {
        val c = ctx ?: appContext ?: return
        if (appContext == null) init(c)
        btRestoreJob?.cancel()
        mainHandler.post {
            val exo = player
            if (!btVoiceSessionInProgress) {
                btVoiceSessionInProgress = true
                explicitPauseDuringBtVoice = false
                resumePlaybackAfterBtVoice = (exo?.isPlaying == true) ||
                    (exo?.playWhenReady == true && exo.currentMediaItem != null) ||
                    pausedForActiveJoi
            }
            if (exo?.isPlaying == true) {
                pausedForActiveJoi = true
                saveSnapshotNow()
                exo.pause()
            }
        }
    }

    fun forceNormalBluetoothAudioMode(ctx: Context? = appContext) {
        val c = ctx ?: appContext ?: return
        runCatching {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am.clearCommunicationDevice() }
            }
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoOn) {
                runCatching {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                }
            }
            if (am.mode != AudioManager.MODE_NORMAL) am.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun currentExoGainForState(): Float {
        val carActive = isCarSessionOrUiActive(appContext)
        return when {
            !carActive && userGain <= 0.001f -> 0f
            audioDuckedState -> 0.16f
            else -> 1.0f
        }
    }

    @OptIn(UnstableApi::class)
    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context? = appContext, delayMs: Long = 260L) {
        val c = ctx ?: appContext ?: return
        btRestoreJob?.cancel()
        btRestoreJob = scope.launch {
            delay(delayMs.coerceAtLeast(120L))
            if (JoiAssistant.isSessionActive) return@launch
            forceNormalBluetoothAudioMode(c)
            delay(200L)
            if (JoiAssistant.isSessionActive) return@launch
            val exo = player
            val btOut = findConnectedBluetoothAudioOutput(c)
            val shouldResume = (resumePlaybackAfterBtVoice || pausedForActiveJoi) && !explicitPauseDuringBtVoice
            btVoiceSessionInProgress = false
            resumePlaybackAfterBtVoice = false
            pausedForActiveJoi = false
            if (exo != null) {
                runCatching { exo.setPreferredAudioDevice(btOut) }
                exo.volume = currentExoGainForState()
                if (shouldResume && exo.currentMediaItem != null && !exo.isPlaying) exo.play()
                notifyUiState(c)
            }
        }
    }

    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context?, resumeIfWasPlaying: Boolean) {
        if (!resumeIfWasPlaying) {
            explicitPauseDuringBtVoice = true
            resumePlaybackAfterBtVoice = false
            pausedForActiveJoi = false
        }
        scheduleBluetoothA2dpRestoreIfNeeded(ctx, 260L)
    }

    fun isCurrentItemFavorite(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        val pod = currentPodcastPreset
        if (pod != null) return FavoritesAndRecentsStore.isPodcastFavorite(c, pod.name)
        val radioName = resolveActiveRadioNameForFavorite()
        return FavoritesAndRecentsStore.isRadioFavorite(c, radioName)
    }

    fun toggleCurrentItemFavorite(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        val pod = currentPodcastPreset
        val nowFav = if (pod != null) {
            FavoritesAndRecentsStore.toggleFavoritePodcast(c, pod)
        } else {
            val online = currentOnlineRadioHit
            val presetMatch = lastActiveRadioPreset
                ?: Catalog.radios.firstOrNull { it.name.equals(currentStationTitle, ignoreCase = true) }

            when {
                online != null -> FavoritesAndRecentsStore.toggleFavoriteRadio(
                    c,
                    online.name,
                    online.subtitle,
                    online.streamUrl.ifBlank { currentStreamUrl },
                    online.artworkUrl.ifBlank { currentArtUrl }
                )
                presetMatch != null -> FavoritesAndRecentsStore.toggleFavoriteRadio(
                    c,
                    presetMatch.name,
                    presetMatch.subtitle,
                    presetMatch.streamUrl,
                    presetMatch.artworkUrl
                )
                currentStationTitle.isNotBlank() && !currentStationTitle.startsWith("Terminal", ignoreCase = true) ->
                    FavoritesAndRecentsStore.toggleFavoriteRadio(
                        c,
                        currentStationTitle,
                        currentStationSubtitle,
                        currentStreamUrl,
                        currentArtUrl
                    )
                else -> {
                    val def = Catalog.radios.first()
                    FavoritesAndRecentsStore.toggleFavoriteRadio(c, def.name, def.subtitle, def.streamUrl, def.artworkUrl)
                }
            }
        }
        notifyFavoritesOrRecentsChanged(c)
        return nowFav
    }

    private fun resolveActiveRadioNameForFavorite(): String {
        currentOnlineRadioHit?.name?.takeIf { it.isNotBlank() }?.let { return it }
        lastActiveRadioPreset?.name?.takeIf { it.isNotBlank() }?.let { return it }
        if (channelTitle.isNotBlank() && !channelTitle.startsWith("Terminal", ignoreCase = true)) {
            return channelTitle
        }
        return Catalog.radios.first().name
    }

    fun toggleCurrentFavorite(ctx: Context? = appContext): Boolean = toggleCurrentItemFavorite(ctx)

    fun setVoiceMuted(muted: Boolean) {
        ttsMuted = muted
        appContext?.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(KEY_TTS_MUTED, muted)
            ?.apply()
        if (muted) JoiAssistant.cancelActiveSession(appContext)
        notifyUiState()
    }

    fun notifyUiState(ctx: Context? = appContext) {
        mainHandler.post {
            onStateChanged?.invoke()
            onLiveMetadataChanged?.invoke()
            val c = ctx ?: appContext
            if (c != null) {
                runCatching {
                    c.sendBroadcast(
                        Intent(ACTION_UI_UPDATE)
                            .setPackage(c.packageName)
                            .putExtra(EXTRA_STATUS_TEXT, statusDetail)
                    )
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    fun ensurePlayer(context: Context): ExoPlayer {
        init(context)
        player?.let { return it }

        val app = context.applicationContext
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0 (Linux; Android 16) MajsterRadio/3.0")
            .setDefaultRequestProperties(mapOf("Icy-MetaData" to "1"))
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12000)
            .setReadTimeoutMs(18000)

        val compositeDataSourceFactory = DefaultDataSource.Factory(app, httpFactory)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(18_000, 180_000, 1_500, 3_500)
            .build()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val exo = ExoPlayer.Builder(app)
            .setMediaSourceFactory(DefaultMediaSourceFactory(app).setDataSourceFactory(compositeDataSourceFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.volume = currentExoGainForState()
        if (!isCarSessionOrUiActive(app)) {
            findConnectedBluetoothAudioOutput(app)?.let { btOut ->
                runCatching { exo.setPreferredAudioDevice(btOut) }
            }
        }

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) {
                    waitingForNetworkRecovery = false
                } else {
                    saveSnapshotNow()
                    onAutoCatalogChanged?.invoke()
                }
                notifyUiState()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && currentPodcastPreset != null && currentEpisodeItem != null) {
                    handlePodcastEpisodeEnded()
                }
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                if (currentPodcastPreset == null) {
                    RadioRdsAndTrackArtEngine.onExoMediaMetadata(
                        context = appContext,
                        metadata = mediaMetadata,
                        stationName = currentStationTitle
                    )
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                saveSnapshotNow()
                val ctx = appContext
                val pod = currentPodcastPreset
                val ep = currentEpisodeItem
                if (ctx != null && pod != null && ep != null) {
                    val currentUriStr = exo.currentMediaItem?.localConfiguration?.uri?.toString().orEmpty()
                    val localFile = MajsterOfflineStore.getLocalFile(ctx, ep.audioUrl)
                    if (currentUriStr.startsWith("file:") && ep.audioUrl.startsWith("http") && hasActiveInternet(ctx)) {
                        val resumePos = exo.currentPosition.coerceAtLeast(0L)
                        frequencyTag = "PODCAST • RSS"
                        playUrlInternal(ep.audioUrl, ep.audioUrl, ep.title, pod.name, currentArtBytes, resumePos, currentArtUrl, ep.description, pod.name, true)
                        return
                    }
                    if (localFile != null && !currentUriStr.startsWith("file:")) {
                        val localUri = Uri.fromFile(localFile).toString()
                        playUrlInternal(ep.audioUrl, localUri, ep.title, pod.name, currentArtBytes, exo.currentPosition.coerceAtLeast(0L), currentArtUrl, ep.description, pod.name, true)
                        return
                    }
                }

                if (currentStreamIndex + 1 < currentStreamVariants.size) {
                    currentStreamIndex++
                    val fallback = currentStreamVariants[currentStreamIndex]
                    playUrlInternal(fallback.url, fallback.url, channelTitle, frequencyTag, currentArtBytes, 0L, currentArtUrl, "", channelTitle, currentPodcastPreset != null)
                } else {
                    isPlaying = false
                    waitingForNetworkRecovery = true
                    statusDetail = "Brak zasięgu — wznowię automatycznie po powrocie sieci..."
                    notifyUiState()
                }
            }
        })
        player = exo
        return exo
    }

    private fun handlePodcastEpisodeEnded() {
        val ctx = appContext ?: return
        val pod = currentPodcastPreset ?: return
        val finishedEp = currentEpisodeItem ?: return
        if (autoAdvancingEpisode) return

        val dur = player?.duration?.takeIf { it > 0L } ?: finishedEp.durationMs
        PodcastHistoryStore.markEpisodeCompleted(
            context = ctx,
            podcastName = pod.name,
            ep = finishedEp.copy(durationMs = max(dur, finishedEp.durationMs)),
            accentHex = pod.accentHex,
            fallbackArtworkUrl = pod.artworkUrl
        )
        onProgressTick?.invoke(dur, dur)
        notifyFavoritesOrRecentsChanged(ctx)

        if (!K2049ThemePrefs.isAutoPlayNextEpisodeEnabled(ctx)) {
            isPlaying = false
            statusDetail = "✓ Ukończono: ${finishedEp.title}"
            notifyUiState(ctx)
            return
        }

        autoAdvancingEpisode = true
        statusDetail = "✓ Ukończono • Uruchamiam kolejny odcinek..."
        notifyUiState(ctx)

        scope.launch {
            try {
                playNextChronologicalPodcastEpisode(ctx, pod, finishedEp)
            } finally {
                autoAdvancingEpisode = false
            }
        }
    }

    private suspend fun playNextChronologicalPodcastEpisode(
        ctx: Context,
        preset: PodcastPreset,
        finishedEp: EpisodeItem
    ) {
        val onlineAvailable = hasActiveInternet(ctx)

        val candidateList: List<EpisodeItem> = withContext(Dispatchers.IO) {
            if (onlineAvailable) {
                fetchPodcastEpisodesList(preset, maxCount = 80)
            } else {
                getCachedEpisodesInstant(preset.name)
                    ?.filter { MajsterOfflineStore.isDownloaded(ctx, it.audioUrl) }
                    ?.takeIf { it.isNotEmpty() }
                    ?: MajsterOfflineStore.getEntriesForPodcast(ctx, preset.name).map { it.toEpisodeItem() }
            }
        }

        if (candidateList.isNotEmpty()) {
            val curIdx = candidateList.indexOfFirst {
                it.audioUrl == finishedEp.audioUrl || it.title.equals(finishedEp.title, ignoreCase = true)
            }

            var nextEp: EpisodeItem? = null
            if (curIdx > 0) {
                for (idx in (curIdx - 1) downTo 0) {
                    val cand = candidateList[idx]
                    val playableNow = onlineAvailable || MajsterOfflineStore.isDownloaded(ctx, cand.audioUrl)
                    if (playableNow && !PodcastHistoryStore.isEpisodeCompleted(ctx, cand.audioUrl, cand.title)) {
                        nextEp = cand
                        break
                    }
                }
                if (nextEp == null) {
                    val immediateNewer = candidateList[curIdx - 1]
                    if (onlineAvailable || MajsterOfflineStore.isDownloaded(ctx, immediateNewer.audioUrl)) {
                        nextEp = immediateNewer
                    }
                }
            }

            if (nextEp == null) {
                for (idx in candidateList.indices) {
                    if (idx == curIdx) continue
                    val cand = candidateList[idx]
                    val playableNow = onlineAvailable || MajsterOfflineStore.isDownloaded(ctx, cand.audioUrl)
                    if (playableNow && !PodcastHistoryStore.isEpisodeCompleted(ctx, cand.audioUrl, cand.title)) {
                        nextEp = cand
                        break
                    }
                }
            }

            if (nextEp != null) {
                playPodcastEpisode(preset, nextEp, autoResume = true, speakConfirm = false)
                return
            }
        }

        if (!onlineAvailable) {
            val otherOffline = MajsterOfflineStore.getAllEntries(ctx).firstOrNull { entry ->
                entry.audioUrl != finishedEp.audioUrl &&
                    !PodcastHistoryStore.isEpisodeCompleted(ctx, entry.audioUrl, entry.episodeTitle)
            }
            if (otherOffline != null) {
                val nextPod = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
                    ctx,
                    otherOffline.podcastName,
                    otherOffline.artworkUrl,
                    otherOffline.rssUrl,
                    otherOffline.itunesId
                )
                playPodcastEpisode(nextPod, otherOffline.toEpisodeItem(), autoResume = true, speakConfirm = false)
                return
            }
        }

        isPlaying = false
        statusDetail = "✓ Ukończono wszystkie dostępne odcinki (${preset.name})"
        notifyUiState(ctx)
    }

    private fun saveSnapshotNow() {
        val ctx = appContext ?: return
        val p = player ?: return
        val pod = currentPodcastPreset ?: return
        val ep = currentEpisodeItem ?: return
        val pos = p.currentPosition
        val dur = p.duration.takeIf { it > 0L } ?: ep.durationMs.coerceAtLeast(0L)
        if (pos > 4000L) {
            PodcastHistoryStore.save(
                ctx,
                SavedProgress(
                    audioUrl = ep.audioUrl,
                    podcastName = pod.name,
                    episodeTitle = ep.title,
                    positionMs = pos,
                    durationMs = dur,
                    accentHex = pod.accentHex,
                    updatedAt = System.currentTimeMillis(),
                    artworkUrl = ep.artworkUrl.ifBlank { pod.artworkUrl },
                    isCompleted = PodcastHistoryStore.isPositionConsideredCompleted(pos, dur)
                )
            )
        }
    }

    /**
     * Natychmiast dopisuje uruchamiany odcinek podcastu na 1. miejsce „Ostatnio słuchanych”,
     * nie czekając na upływ pierwszych sekund odtwarzania.
     */
    private fun recordEpisodeStartedImmediately(
        ctx: Context,
        preset: PodcastPreset,
        ep: EpisodeItem,
        initialPosMs: Long
    ) {
        val safePos = if (initialPosMs > 4_000L) initialPosMs else 4_001L
        PodcastHistoryStore.save(
            ctx,
            SavedProgress(
                audioUrl = ep.audioUrl,
                podcastName = preset.name,
                episodeTitle = ep.title,
                positionMs = safePos,
                durationMs = ep.durationMs,
                accentHex = preset.accentHex,
                updatedAt = System.currentTimeMillis(),
                artworkUrl = ep.artworkUrl.ifBlank { preset.artworkUrl },
                isCompleted = false
            )
        )
        notifyFavoritesOrRecentsChanged(ctx)
    }

    private fun ensurePlaybackServiceRunning() {
        val ctx = appContext ?: return
        val existing = sessionControllerFuture
        if (existing != null && (!existing.isDone || runCatching { existing.get().isConnected }.getOrDefault(false))) return
        runCatching {
            val token = SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))
            val future = MediaController.Builder(ctx, token).buildAsync()
            sessionControllerFuture = future
            future.addListener({}, MoreExecutors.directExecutor())
        }.onFailure {
            runCatching { ctx.startService(Intent(ctx, PlaybackService::class.java)) }
        }
    }

    fun getCurrentVolumePercent(): Int {
        val ctx = appContext
        if (ctx != null) {
            readSystemMusicFraction(ctx)?.let { sys ->
                userGain = sys
                return (sys * 100f).roundToInt().coerceIn(0, 100)
            }
        }
        return (userGain * 100f).roundToInt().coerceIn(0, 100)
    }

    private fun applyHardwareMusicVolume(targetFraction: Float, showSystemUi: Boolean, minStepDeltaSign: Int = 0): Int {
        val clamped = targetFraction.coerceIn(0.0f, 1.0f)
        val ctx = appContext
        var finalFraction = clamped

        if (ctx != null) {
            forceNormalBluetoothAudioMode(ctx)
            runCatching {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val maxSteps = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val curStep = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxSteps)
                var targetStep = (clamped * maxSteps.toFloat()).roundToInt().coerceIn(0, maxSteps)

                if (clamped > 0.005f && targetStep == 0) targetStep = 1
                if (minStepDeltaSign != 0 && targetStep == curStep) {
                    targetStep = (curStep + minStepDeltaSign).coerceIn(0, maxSteps)
                }

                if (targetStep > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                }

                val flags = if (showSystemUi) AudioManager.FLAG_SHOW_UI else 0
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetStep, flags)
                finalFraction = (targetStep.toFloat() / maxSteps.toFloat()).coerceIn(0f, 1f)
            }
        }

        if (finalFraction > 0.04f) gainBeforeMute = finalFraction
        userGain = finalFraction
        ctx?.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putFloat(KEY_USER_GAIN, userGain)
            ?.apply()

        mainHandler.post {
            player?.volume = currentExoGainForState()
        }
        notifyUiState()
        return (finalFraction * 100f).roundToInt().coerceIn(0, 100)
    }

    fun setGain(gain: Float) {
        applyHardwareMusicVolume(gain, showSystemUi = false, minStepDeltaSign = 0)
    }

    fun adjustVolumePercent(targetPct: Int) {
        val clamped = targetPct.coerceIn(0, 100)
        val cur = getCurrentVolumePercent()
        val sign = when {
            clamped > cur -> 1
            clamped < cur -> -1
            else -> 0
        }
        applyHardwareMusicVolume(clamped / 100f, showSystemUi = true, minStepDeltaSign = sign)
    }

    fun scaleVolumeByRelativePercent(deltaPercentOfCurrent: Int, decrease: Boolean): Int {
        val cur = getCurrentVolumePercent()
        val pct = deltaPercentOfCurrent.coerceIn(1, 100)
        val newPct = if (decrease) {
            if (pct >= 100) 0 else ((cur * (100 - pct)) / 100.0).roundToInt().coerceIn(1, 100)
        } else {
            val base = if (cur < 10) 15 else cur
            ((base * (100 + pct)) / 100.0).roundToInt().coerceIn(1, 100)
        }
        val sign = if (decrease) -1 else 1
        return applyHardwareMusicVolume(newPct / 100f, showSystemUi = true, minStepDeltaSign = sign)
    }

    fun mutePlaybackAudio(): Int {
        val cur = getCurrentVolumePercent()
        if (cur > 4) gainBeforeMute = (cur / 100f).coerceIn(0.15f, 1.0f)
        applyHardwareMusicVolume(0f, showSystemUi = true, minStepDeltaSign = 0)
        return 0
    }

    fun unmutePlaybackAudio(): Int {
        val restored = (gainBeforeMute * 100f).roundToInt().coerceIn(20, 100)
        return applyHardwareMusicVolume(restored / 100f, showSystemUi = true, minStepDeltaSign = 1)
    }

    fun adjustVolumeByStep(ctx: Context? = appContext, up: Boolean) {
        val c = ctx ?: appContext
        if (c != null && appContext == null) init(c)
        val cur = getCurrentVolumePercent()
        val target = if (up) (cur + 14).coerceAtMost(100) else (cur - 14).coerceAtLeast(0)
        applyHardwareMusicVolume(target / 100f, showSystemUi = true, minStepDeltaSign = if (up) 1 else -1)
    }

    fun setVolumePercent(ctx: Context? = appContext, pct: Int) {
        ctx?.let { if (appContext == null) init(it) }
        adjustVolumePercent(pct)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.6f, 2.5f)
        playbackSpeedState = clamped
        mainHandler.post { player?.playbackParameters = PlaybackParameters(clamped) }
        notifyUiState()
    }

    fun setPlaybackSpeed(ctx: Context?, speed: Float) = setPlaybackSpeed(speed)

    fun setAudioDucked(ducked: Boolean) {
        audioDuckedState = ducked
        mainHandler.post {
            player?.volume = currentExoGainForState()
        }
    }

    fun setAudioDucked(ctx: Context?, ducked: Boolean) = setAudioDucked(ducked)

    fun isCurrentPodcastPlaying(): Boolean = currentPodcastPreset != null && player != null
    fun getPositionMs(): Long = try { player?.currentPosition?.coerceAtLeast(0L) ?: 0L } catch (_: Throwable) { 0L }
    fun getDurationMs(): Long = try {
        player?.duration?.takeIf { it > 0L } ?: currentEpisodeItem?.durationMs?.takeIf { it > 0L } ?: 0L
    } catch (_: Throwable) { 0L }

    fun seekToMs(posMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            val dur = p.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
            val safePos = posMs.coerceIn(0L, dur)
            p.seekTo(safePos)
            saveSnapshotNow()
            onProgressTick?.invoke(safePos, p.duration.coerceAtLeast(0L))
        }
    }

    fun seekToMs(ctx: Context?, posMs: Long) = seekToMs(posMs)

    fun seekRelativeMs(deltaMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            if (currentPodcastPreset == null && p.duration <= 0L) return@post
            val dur = p.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
            val target = (p.currentPosition + deltaMs).coerceIn(0L, dur)
            p.seekTo(target)
            saveSnapshotNow()
            onProgressTick?.invoke(target, p.duration.coerceAtLeast(0L))
        }
    }

    fun seekRelativeMs(ctx: Context?, deltaMs: Long) = seekRelativeMs(deltaMs)

    fun speak(text: String) {
        if (!ttsMuted && text.isNotBlank()) {
            forceNormalBluetoothAudioMode(appContext)
            JoiAssistant.speak(text)
        }
    }

    fun updateStatus(detail: String) {
        statusDetail = detail
        notifyUiState()
    }

    fun updateStatus(title: String, detail: String) {
        channelTitle = title
        statusDetail = detail
        notifyUiState()
    }

    fun buildPlayableMediaItem(
        mediaId: String,
        streamUriOrUrl: String,
        title: String,
        subtitle: String,
        artBytes: ByteArray?,
        artUrl: String = "",
        description: String = "",
        stationOrShow: String = "",
        isPodcast: Boolean = false
    ): MediaItem {
        val cleanDesc = if (isPodcast) description else ""
        val extras = Bundle().apply {
            putBoolean("is_podcast", isPodcast)
            putString("stream_quality", getCurrentStreamShortBadge())
            if (isPodcast && cleanDesc.isNotBlank()) {
                putString("full_description", cleanDesc)
                putString("short_description", cleanDesc.take(220))
            } else {
                putString("full_description", "")
                putString("short_description", "")
            }
        }
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(stationOrShow.ifBlank { subtitle })
            .setStation(if (!isPodcast) stationOrShow.ifBlank { title } else "")
            .setDisplayTitle(title)
            .setSubtitle(subtitle)
            .setDescription(cleanDesc)
            .setExtras(extras)
            .setIsPlayable(true)
            .setIsBrowsable(false)
        if (artBytes != null) metaBuilder.setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        if (artUrl.startsWith("https://")) metaBuilder.setArtworkUri(Uri.parse(artUrl))
        val parsedUri = if (streamUriOrUrl.startsWith("/")) Uri.fromFile(File(streamUriOrUrl)) else Uri.parse(streamUriOrUrl)
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(parsedUri)
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    @OptIn(UnstableApi::class)
    private fun playUrlInternal(
        logicalId: String,
        playableUriOrUrl: String,
        title: String,
        sub: String,
        artBytes: ByteArray?,
        seekMs: Long,
        artUrl: String = "",
        description: String = "",
        stationOrShow: String = "",
        isPodcast: Boolean = false
    ) {
        val ctx = appContext ?: return
        waitingForNetworkRecovery = false
        ensurePlaybackServiceRunning()
        val exo = ensurePlayer(ctx)
        if (artBytes != null) currentArtBytes = artBytes
        currentArtUrl = artUrl
        if (isCarSessionOrUiActive(ctx)) {
            ensureAudibleVolumeForCarIfNeeded(ctx)
        }
        syncPreferredBluetoothDeviceOnPlayer()

        if (!isPodcast) {
            playbackSpeedState = 1.0f
            exo.playbackParameters = PlaybackParameters(1.0f)
            RadioRdsAndTrackArtEngine.onStationChanged(
                context = ctx,
                stationName = stationOrShow.ifBlank { title },
                streamUrl = playableUriOrUrl,
                isPlayingRadio = true
            )
        } else {
            exo.playbackParameters = PlaybackParameters(playbackSpeedState)
            RadioRdsAndTrackArtEngine.clearAll()
        }

        val item = buildPlayableMediaItem(logicalId, playableUriOrUrl, title, sub, currentArtBytes, artUrl, description, stationOrShow, isPodcast)
        if (seekMs > 3000L) {
            exo.setMediaItem(item, seekMs)
        } else {
            exo.setMediaItem(item)
        }
        exo.prepare()
        exo.volume = currentExoGainForState()

        if (btVoiceSessionInProgress && JoiAssistant.isSessionActive && !isCarSessionOrUiActive(ctx)) {
            explicitPauseDuringBtVoice = false
            resumePlaybackAfterBtVoice = true
        } else {
            audioDuckedState = false
            pausedForActiveJoi = false
            exo.volume = currentExoGainForState()
            exo.play()
        }
        onLiveMetadataChanged?.invoke()
    }

    fun pause(ctx: Context? = appContext) {
        ctx?.let { if (appContext == null) init(it) }
        waitingForNetworkRecovery = false
        explicitPauseDuringBtVoice = true
        resumePlaybackAfterBtVoice = false
        pausedForActiveJoi = false
        mainHandler.post {
            saveSnapshotNow()
            player?.pause()
            statusDetail = "Wstrzymano transmisję"
            notifyUiState()
        }
    }

    fun resume(ctx: Context? = appContext) {
        val c = ctx ?: appContext ?: return
        waitingForNetworkRecovery = false
        explicitPauseDuringBtVoice = false
        pausedForActiveJoi = false
        audioDuckedState = false
        mainHandler.post {
            val exo = ensurePlayer(c)
            forceNormalBluetoothAudioMode(c)
            if (isCarSessionOrUiActive(c)) {
                ensureAudibleVolumeForCarIfNeeded(c)
            }
            syncPreferredBluetoothDeviceOnPlayer()
            exo.volume = currentExoGainForState()
            if (exo.currentMediaItem != null) {
                if (exo.playbackState == Player.STATE_IDLE || exo.playbackState == Player.STATE_ENDED) {
                    exo.prepare()
                }
                exo.play()
            } else {
                playOrBootstrapForAuto(c)
                return@post
            }
            notifyUiState(c)
        }
    }

    fun togglePlayPause(ctx: Context? = appContext) {
        val c = ctx ?: appContext ?: return
        val exo = ensurePlayer(c)
        if (exo.isPlaying) pause(c) else resume(c)
    }

    fun resumeLastPodcast(ctx: Context? = appContext, speakConfirm: Boolean = false): Boolean {
        val c = ctx ?: appContext ?: return false
        val history = PodcastHistoryStore.getAll(c)
        val last = history.firstOrNull { !it.isCompleted } ?: history.firstOrNull() ?: return false
        resumeSavedPodcast(last, speakConfirm)
        return true
    }

    fun resumeLastPodcast(query: String, speakConfirm: Boolean = false): Boolean =
        resumeLastPodcast(appContext, query, speakConfirm)

    fun resumeLastPodcast(ctx: Context?, query: String, speakConfirm: Boolean = false): Boolean {
        val c = ctx ?: appContext ?: return false
        val norm = normalizePl(query)
        val filtered = PodcastHistoryStore.getAll(c).filter {
            norm.isBlank() || normalizePl(it.podcastName).contains(norm) || normalizePl(it.episodeTitle).contains(norm)
        }
        val match = filtered.firstOrNull { !it.isCompleted } ?: filtered.firstOrNull() ?: return false
        resumeSavedPodcast(match, speakConfirm)
        return true
    }

    fun prepareRadioStateForAuto(preset: RadioPreset): MediaItem {
        saveSnapshotNow()
        resetRadioRdsState()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        currentOnlineRadioHit = null
        lastActiveRadioPreset = preset
        lastCustomRadioQuery = null
        activeId = "R:${preset.name}"
        val vars = preset.resolvedVariants()
        currentStreamVariants = vars
        currentStreamIndex = 0
        frequencyTag = "FM • ${preset.code.uppercase(Locale.ROOT)}"
        channelTitle = preset.name
        statusDetail = "${preset.subtitle} • NA ŻYWO"
        appContext?.let { ctx ->
            ensureAudibleVolumeForCarIfNeeded(ctx)
            syncPreferredBluetoothDeviceOnPlayer()
            player?.volume = currentExoGainForState()
            FavoritesAndRecentsStore.recordRecentRadio(ctx, preset.name, preset.subtitle, preset.streamUrl, preset.artworkUrl, true)
            RadioRdsAndTrackArtEngine.onStationChanged(ctx, preset.name, vars.first().url, isPlayingRadio = true)
            notifyFavoritesOrRecentsChanged(ctx)
        }
        val art = CarArtGenerator.getRadioLogoBytes(preset)
        currentArtBytes = art
        currentArtUrl = preset.artworkUrl
        enrichStreamVariantsInBackground(preset.name)
        notifyUiState()
        return buildPlayableMediaItem("radio:${preset.name}", vars.first().url, preset.name, preset.subtitle, art, preset.artworkUrl, "", preset.name, false)
    }

    suspend fun prepareOnlineRadioStateForAuto(name: String, subtitle: String, streamUrl: String, artworkUrl: String = ""): MediaItem {
        val ctx = appContext
        val instantArtBytes = (if (ctx != null) OnlineArtworkCache.getCachedBytes(ctx, artworkUrl) else null)
            ?: CarArtGenerator.getOnlineStationFallbackBytes(name)
        if (ctx != null && artworkUrl.startsWith("http")) OnlineArtworkCache.prefetchUrlsInBackground(ctx, listOf(artworkUrl))

        return withContext(Dispatchers.Main) {
            saveSnapshotNow()
            resetRadioRdsState()
            waitingForNetworkRecovery = false
            currentPodcastPreset = null
            currentEpisodeItem = null
            lastActiveRadioPreset = null
            lastCustomRadioQuery = name
            val knownHit = ctx?.let { c ->
                OnlineCatalogRepository.getAllKnownRadiosMerged(c).firstOrNull { normalizePl(it.name) == normalizePl(name) }
            }
            val vars = knownHit?.variants?.takeIf { it.isNotEmpty() } ?: listOf(StreamVariant("128k MP3", streamUrl, 128, "MP3"))
            currentOnlineRadioHit = OnlineRadioHit(name, streamUrl, subtitle, artworkUrl, vars)
            currentStreamVariants = vars
            currentStreamIndex = 0
            activeId = ""
            frequencyTag = "ONLINE • ${vars.first().label}"
            channelTitle = name
            statusDetail = subtitle.ifBlank { "Polskie Radio Online" }
            ctx?.let { c ->
                ensureAudibleVolumeForCarIfNeeded(c)
                syncPreferredBluetoothDeviceOnPlayer()
                player?.volume = currentExoGainForState()
                FavoritesAndRecentsStore.recordRecentRadio(c, name, subtitle.ifBlank { "Polskie Radio Online" }, streamUrl, artworkUrl, false)
                RadioRdsAndTrackArtEngine.onStationChanged(c, name, vars.first().url, isPlayingRadio = true)
                notifyFavoritesOrRecentsChanged(c)
            }
            currentArtBytes = instantArtBytes
            currentArtUrl = artworkUrl
            enrichStreamVariantsInBackground(name)
            notifyUiState()
            buildPlayableMediaItem(
                mediaId = "online_radio:${URLEncoder.encode(name, "UTF-8")}:::${URLEncoder.encode(streamUrl, "UTF-8")}",
                streamUriOrUrl = vars.first().url,
                title = name,
                subtitle = subtitle.ifBlank { "Polskie Radio Online" },
                artBytes = instantArtBytes,
                artUrl = artworkUrl,
                description = "",
                stationOrShow = name,
                isPodcast = false
            )
        }
    }

    private fun enrichStreamVariantsInBackground(stationName: String) {
        if (currentStreamVariants.size >= 3) return
        scope.launch(Dispatchers.IO) {
            val hits = searchRadioBrowserStations(stationName, limit = 8)
            val matched = hits.firstOrNull { normalizePl(it.name) == normalizePl(stationName) } ?: hits.firstOrNull()
            val discovered = matched?.variants.orEmpty()
            if (discovered.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    if (currentPodcastPreset == null && normalizePl(currentStationTitle) == normalizePl(stationName)) {
                        val merged = (currentStreamVariants + discovered).distinctBy { it.url }.take(5)
                        if (merged.size > currentStreamVariants.size) {
                            currentStreamVariants = merged
                            notifyUiState()
                        }
                    }
                }
            }
        }
    }

    suspend fun preparePodcastStateForAuto(preset: PodcastPreset, ep: EpisodeItem): Pair<MediaItem, Long> {
        val ctx = appContext
        OnlineCatalogRepository.registerPodcast(preset)
        val artUrl = ep.artworkUrl.ifBlank { preset.artworkUrl }
        val instantArtBytes = (if (ctx != null) OnlineArtworkCache.getCachedBytes(ctx, artUrl) else null)
            ?: CarArtGenerator.getPodcastLogoBytes(preset)
        if (ctx != null && artUrl.startsWith("http") && hasActiveInternet(ctx)) {
            OnlineArtworkCache.prefetchUrlsInBackground(ctx, listOf(artUrl))
        }

        return withContext(Dispatchers.Main) {
            saveSnapshotNow()
            resetRadioRdsState()
            RadioRdsAndTrackArtEngine.clearAll()
            waitingForNetworkRecovery = false
            currentPodcastPreset = preset
            currentEpisodeItem = ep
            currentOnlineRadioHit = null
            activeId = "P:${preset.name}"

            val isLocalOffline = ctx != null && MajsterOfflineStore.isDownloaded(ctx, ep.audioUrl)
            val playableUri = if (ctx != null) MajsterOfflineStore.resolvePlayableUriOrUrl(ctx, ep.audioUrl) else ep.audioUrl

            frequencyTag = if (isLocalOffline) "PODCAST • OFFLINE" else "PODCAST • RSS"
            channelTitle = preset.name
            statusDetail = (if (isLocalOffline) "OFFLINE: " else "ODCINEK: ") + ep.title
            currentStreamVariants = listOf(StreamVariant(if (isLocalOffline) "Pamięć Offline" else "Podcast Audio", ep.audioUrl, 128, "MP3"))
            currentStreamIndex = 0
            val saved = if (ctx != null) PodcastHistoryStore.getForEpisode(ctx, ep.audioUrl, ep.title) else null
            val resumeMs = if (saved != null && !saved.isCompleted && (saved.durationMs == 0L || saved.positionMs < saved.durationMs - 15000L)) {
                saved.positionMs
            } else 0L

            if (ctx != null) {
                ensureAudibleVolumeForCarIfNeeded(ctx)
                syncPreferredBluetoothDeviceOnPlayer()
                player?.volume = currentExoGainForState()
                recordEpisodeStartedImmediately(ctx, preset, ep, resumeMs)
            }

            currentArtBytes = instantArtBytes
            currentArtUrl = artUrl
            notifyUiState()
            val item = buildPlayableMediaItem(
                mediaId = "pod_url:${ep.audioUrl}",
                streamUriOrUrl = playableUri,
                title = ep.title,
                subtitle = preset.name,
                artBytes = instantArtBytes,
                artUrl = artUrl,
                description = ep.description,
                stationOrShow = preset.name,
                isPodcast = true
            )
            item to resumeMs
        }
    }

    fun playRadioPreset(preset: RadioPreset, speakConfirm: Boolean = false) {
        saveSnapshotNow()
        resetRadioRdsState()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        currentOnlineRadioHit = null
        lastActiveRadioPreset = preset
        lastCustomRadioQuery = null
        activeId = "R:${preset.name}"
        val vars = preset.resolvedVariants()
        currentStreamVariants = vars
        currentStreamIndex = 0
        frequencyTag = "FM • ${preset.code.uppercase(Locale.ROOT)}"
        updateStatus(preset.name, "${preset.subtitle} • TRANSMISJA LIVE")
        if (speakConfirm) speak("Włączam ${preset.name}")

        appContext?.let { ctx ->
            FavoritesAndRecentsStore.recordRecentRadio(ctx, preset.name, preset.subtitle, preset.streamUrl, preset.artworkUrl, true)
            notifyFavoritesOrRecentsChanged(ctx)
        }
        val art = CarArtGenerator.getRadioLogoBytes(preset)
        currentArtBytes = art
        currentArtUrl = preset.artworkUrl
        if (vars.isNotEmpty()) {
            playUrlInternal(vars.first().url, vars.first().url, preset.name, preset.subtitle, art, 0L, preset.artworkUrl, "", preset.name, false)
            enrichStreamVariantsInBackground(preset.name)
        } else {
            playOnlineRadioByName(preset.name, speakConfirm = false)
        }
    }

    fun playRadioPreset(ctx: Context?, preset: RadioPreset, speakConfirm: Boolean = false) {
        ctx?.let { if (appContext == null) init(it) }
        playRadioPreset(preset, speakConfirm)
    }

    fun playOnlineRadioDirect(
        name: String,
        subtitle: String,
        streamUrl: String,
        artworkUrl: String = "",
        variants: List<StreamVariant> = emptyList(),
        speakConfirm: Boolean = false
    ) {
        if (!streamUrl.startsWith("http")) {
            playOnlineRadioByName(name, speakConfirm)
            return
        }
        val presetMatch = Catalog.radios.firstOrNull { normalizePl(it.name) == normalizePl(name) }
        if (presetMatch != null) {
            playRadioPreset(presetMatch, speakConfirm)
            return
        }
        saveSnapshotNow()
        resetRadioRdsState()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        lastActiveRadioPreset = null
        lastCustomRadioQuery = name
        activeId = ""

        val vars = variants.takeIf { it.isNotEmpty() } ?: listOf(StreamVariant("128k MP3", streamUrl, 128, "MP3"))
        currentOnlineRadioHit = OnlineRadioHit(name, streamUrl, subtitle, artworkUrl, vars)
        currentStreamVariants = vars
        currentStreamIndex = 0
        frequencyTag = "ONLINE • ${vars.first().label}"
        channelTitle = name
        statusDetail = subtitle.ifBlank { "Radio Online • NA ŻYWO" }

        val ctx = appContext
        val art = (if (ctx != null) OnlineArtworkCache.getCachedBytes(ctx, artworkUrl) else null)
            ?: CarArtGenerator.getOnlineStationFallbackBytes(name)
        if (ctx != null && artworkUrl.startsWith("http")) {
            OnlineArtworkCache.prefetchUrlsInBackground(ctx, listOf(artworkUrl))
        }
        currentArtBytes = art
        currentArtUrl = artworkUrl

        ctx?.let { c ->
            FavoritesAndRecentsStore.recordRecentRadio(c, name, subtitle.ifBlank { "Radio Online" }, vars.first().url, artworkUrl, false)
            notifyFavoritesOrRecentsChanged(c)
        }
        if (speakConfirm) speak("Włączam $name")
        notifyUiState()
        playUrlInternal(vars.first().url, vars.first().url, name, subtitle.ifBlank { "Radio Online" }, art, 0L, artworkUrl, "", name, false)
        enrichStreamVariantsInBackground(name)
    }

    fun playOnlineRadioByName(query: String, speakConfirm: Boolean = false, countryCode: String = "PL") {
        val norm = normalizePl(query)
        if (countryCode.equals("PL", ignoreCase = true)) {
            val matchedPreset = Catalog.radios.firstOrNull { r ->
                normalizePl(r.name).contains(norm) || r.keywords.any { norm.contains(it) }
            }
            if (matchedPreset != null) {
                playRadioPreset(matchedPreset, speakConfirm = speakConfirm)
                return
            }
        }
        saveSnapshotNow()
        resetRadioRdsState()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        lastActiveRadioPreset = null
        lastCustomRadioQuery = query
        activeId = ""
        frequencyTag = "ONLINE • SCAN"
        val displayTitle = query.trim().ifBlank { "Radio" }
        updateStatus(displayTitle, "Wyszukiwanie stacji $displayTitle...")
        scope.launch {
            val hits = withContext(Dispatchers.IO) {
                searchRadioBrowserStations(query, limit = 8, countryCode = countryCode)
            }
            if (hits.isNotEmpty()) {
                val best = hits.first()
                playOnlineRadioDirect(
                    name = best.name,
                    subtitle = best.subtitle,
                    streamUrl = best.streamUrl,
                    artworkUrl = best.artworkUrl,
                    variants = best.variants,
                    speakConfirm = speakConfirm
                )
            } else {
                updateStatus("BRAK SYGNAŁU", "Nie znaleziono stacji: $query")
            }
        }
    }

    fun searchAndPlayOnlineRadio(ctx: Context?, query: String, speakConfirm: Boolean = false) {
        ctx?.let { if (appContext == null) init(it) }
        playOnlineRadioByName(query, speakConfirm)
    }

    fun searchAndPlayOnlineRadio(query: String, speakConfirm: Boolean = false) =
        playOnlineRadioByName(query, speakConfirm)

    fun nextRadioPreset(speakConfirm: Boolean = false) {
        val ctx = appContext
        val favs = if (ctx != null) FavoritesAndRecentsStore.getFavoriteRadios(ctx) else emptyList()
        if (favs.size >= 2) {
            val curName = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
            val idx = favs.indexOfFirst { it.name.equals(curName, ignoreCase = true) }
            val nextFav = favs[(idx + 1) % favs.size]
            val catMatch = Catalog.radios.firstOrNull { it.name.equals(nextFav.name, ignoreCase = true) }
            if (catMatch != null) {
                playRadioPreset(catMatch, speakConfirm)
                return
            } else if (nextFav.streamUrl.startsWith("http")) {
                playOnlineRadioDirect(nextFav.name, nextFav.subtitle, nextFav.streamUrl, nextFav.artworkUrl, speakConfirm = speakConfirm)
                return
            }
        }
        val curIdx = Catalog.radios.indexOfFirst { "R:${it.name}" == activeId }
        playRadioPreset(Catalog.radios[(curIdx + 1) % Catalog.radios.size], speakConfirm)
    }

    fun prevRadioPreset(speakConfirm: Boolean = false) {
        val ctx = appContext
        val favs = if (ctx != null) FavoritesAndRecentsStore.getFavoriteRadios(ctx) else emptyList()
        if (favs.size >= 2) {
            val curName = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
            val idx = favs.indexOfFirst { it.name.equals(curName, ignoreCase = true) }.let { if (it < 0) 0 else it }
            val prevFav = favs[(idx - 1 + favs.size) % favs.size]
            val catMatch = Catalog.radios.firstOrNull { it.name.equals(prevFav.name, ignoreCase = true) }
            if (catMatch != null) {
                playRadioPreset(catMatch, speakConfirm)
                return
            } else if (prevFav.streamUrl.startsWith("http")) {
                playOnlineRadioDirect(prevFav.name, prevFav.subtitle, prevFav.streamUrl, prevFav.artworkUrl, speakConfirm = speakConfirm)
                return
            }
        }
        val curIdx = Catalog.radios.indexOfFirst { "R:${it.name}" == activeId }.let { if (it < 0) 0 else it }
        playRadioPreset(Catalog.radios[(curIdx - 1 + Catalog.radios.size) % Catalog.radios.size], speakConfirm)
    }

    fun nextStation(ctx: Context? = appContext, speakConfirm: Boolean = false) = nextRadioPreset(speakConfirm)
    fun prevStation(ctx: Context? = appContext, speakConfirm: Boolean = false) = prevRadioPreset(speakConfirm)

    fun searchPodcastsOnline(query: String, limit: Int = 15): List<PodcastPreset> =
        OnlineCatalogRepository.searchPolishPodcasts(query, limit)

    fun fetchEpisodes(preset: PodcastPreset, maxCount: Int = 45): List<EpisodeItem> =
        fetchPodcastEpisodesList(preset, maxCount)

    fun fetchPodcastEpisodesList(preset: PodcastPreset, maxCount: Int = 45): List<EpisodeItem> =
        MajsterStreamAndRssFetcher.fetchPodcastEpisodesList(appContext, httpClient, preset, maxCount)

    fun playPodcastEpisode(preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        saveSnapshotNow()
        resetRadioRdsState()
        RadioRdsAndTrackArtEngine.clearAll()
        waitingForNetworkRecovery = false
        val ctx = appContext ?: return
        OnlineCatalogRepository.registerPodcast(preset)
        currentPodcastPreset = preset
        currentEpisodeItem = ep
        currentOnlineRadioHit = null
        activeId = "P:${preset.name}"

        val isLocalOffline = MajsterOfflineStore.isDownloaded(ctx, ep.audioUrl)
        val playableUri = MajsterOfflineStore.resolvePlayableUriOrUrl(ctx, ep.audioUrl)
        frequencyTag = if (isLocalOffline) "PODCAST • OFFLINE" else "PODCAST • RSS"

        val saved = if (autoResume) PodcastHistoryStore.getForEpisode(ctx, ep.audioUrl, ep.title) else null
        val resumeMs = if (saved != null && !saved.isCompleted && (saved.durationMs == 0L || saved.positionMs < saved.durationMs - 15000L)) {
            saved.positionMs
        } else 0L

        if (saved?.isCompleted == true) {
            PodcastHistoryStore.markEpisodeUnplayed(ctx, ep.audioUrl, ep.title)
        }

        recordEpisodeStartedImmediately(ctx, preset, ep, resumeMs)

        currentStreamVariants = listOf(StreamVariant(if (isLocalOffline) "Pamięć Offline" else "Podcast Audio", ep.audioUrl, 128, "MP3"))
        currentStreamIndex = 0
        val artUrl = ep.artworkUrl.ifBlank { preset.artworkUrl }
        val art = OnlineArtworkCache.getCachedBytes(ctx, artUrl) ?: CarArtGenerator.getPodcastLogoBytes(preset)
        currentArtBytes = art
        currentArtUrl = artUrl

        val resumeTag = if (resumeMs > 10000L) " (od ${resumeMs / 60000L} min)" else ""
        val modePrefix = if (isLocalOffline) "OFFLINE" else "ODCINEK"
        updateStatus(preset.name, "$modePrefix$resumeTag: ${ep.title}")
        if (speakConfirm) speak("Odtwarzam ${preset.name}")
        playUrlInternal(ep.audioUrl, playableUri, ep.title, preset.name, art, resumeMs, artUrl, ep.description, preset.name, true)

        if (artUrl.startsWith("http") && hasActiveInternet(ctx)) {
            OnlineArtworkCache.prefetchUrlsInBackground(ctx, listOf(artUrl))
        }
    }

    fun playPodcastEpisode(ctx: Context?, preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        ctx?.let { if (appContext == null) init(it) }
        playPodcastEpisode(preset, ep, autoResume, speakConfirm)
    }

    fun playOfflineEntry(entry: OfflineEpisodeEntry, speakConfirm: Boolean = false) {
        val ctx = appContext ?: return
        val preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
            ctx,
            entry.podcastName,
            entry.artworkUrl,
            entry.rssUrl,
            entry.itunesId
        )
        playPodcastEpisode(preset, entry.toEpisodeItem(), autoResume = true, speakConfirm = speakConfirm)
    }

    fun resumeSavedPodcast(saved: SavedProgress, speakConfirm: Boolean = false) {
        val ctx = appContext
        val offlineMatch = if (ctx != null) MajsterOfflineStore.getEntry(ctx, saved.audioUrl) else null
        val preset = if (ctx != null) {
            OnlineCatalogRepository.resolveOrBuildPodcastPreset(
                ctx,
                saved.podcastName,
                saved.artworkUrl.ifBlank { offlineMatch?.artworkUrl.orEmpty() },
                offlineMatch?.rssUrl.orEmpty(),
                offlineMatch?.itunesId.orEmpty()
            )
        } else {
            OnlineCatalogRepository.buildDynamicPodcastPreset(saved.podcastName, "Kontynuacja odcinka", "", saved.artworkUrl)
        }
        val cachedFullEp = getCachedEpisodesInstant(preset.name)?.firstOrNull { it.audioUrl == saved.audioUrl }
            ?: offlineMatch?.toEpisodeItem()
        val epToPlay = cachedFullEp ?: EpisodeItem(
            title = saved.episodeTitle,
            audioUrl = saved.audioUrl,
            durationMs = saved.durationMs,
            artworkUrl = saved.artworkUrl
        )
        playPodcastEpisode(preset, epToPlay, autoResume = !saved.isCompleted, speakConfirm = speakConfirm)
    }

    fun playPodcastLatest(preset: PodcastPreset, speakConfirm: Boolean = false) {
        OnlineCatalogRepository.registerPodcast(preset)
        activeId = "P:${preset.name}"
        frequencyTag = "PODCAST • RSS"
        updateStatus(preset.name, "Pobieranie odcinków ${preset.name}...")
        if (speakConfirm) speak("Włączam najnowszy odcinek ${preset.name}")
        scope.launch {
            val eps = withContext(Dispatchers.IO) { fetchPodcastEpisodesList(preset, maxCount = 45) }
            if (eps.isNotEmpty()) playPodcastEpisode(preset, eps.first(), autoResume = true, speakConfirm = false)
            else updateStatus(preset.name, "Nie udało się pobrać kanału RSS (${preset.name}).")
        }
    }

    fun playPodcastLatest(ctx: Context?, preset: PodcastPreset, speakConfirm: Boolean = false) {
        ctx?.let { if (appContext == null) init(it) }
        playPodcastLatest(preset, speakConfirm)
    }

    fun playPodcast(preset: PodcastPreset, speakConfirm: Boolean = false) = playPodcastLatest(preset, speakConfirm)
    fun playPodcast(ctx: Context?, preset: PodcastPreset, speakConfirm: Boolean = false) = playPodcastLatest(ctx, preset, speakConfirm)

    fun processVoiceCommand(rawText: String) {
        val ctx = appContext ?: return
        JoiAssistant.handleTextCommand(ctx, rawText)
    }

    fun searchRadioBrowserStations(query: String, limit: Int = 14, countryCode: String = "PL"): List<OnlineRadioHit> =
        MajsterStreamAndRssFetcher.searchRadioBrowserStations(httpClient, query, limit, countryCode)
}
