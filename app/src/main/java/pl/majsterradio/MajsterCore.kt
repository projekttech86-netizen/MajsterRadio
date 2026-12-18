package pl.majsterradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.database.ContentObserver
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Xml
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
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
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Odtwarzacz przekierowujący dla Android Auto i słuchawek Bluetooth TWS:
 * - 1× klik w słuchawkę (PLAY/PAUSE): standardowe Play/Pause (lub przerwanie sesji Joi, gdy aktywna)
 * - 2× klik w słuchawkę (wysyłany przez firmware słuchawek TWS jako NEXT): wybudza Joi, gdy podłączone
 *   są słuchawki z mikrofonem poza Android Auto (w Android Auto lub na głośniku BT działa normalnie jako Następny)
 * - 3× klik w słuchawkę (PREVIOUS): poprzednia stacja / cofnięcie o 15 s
 */
@OptIn(UnstableApi::class)
class MajsterAutoForwardingPlayer(
    exoPlayer: ExoPlayer,
    private val appContext: Context,
    @Suppress("UNUSED_PARAMETER") private val sessionProvider: () -> MediaLibraryService.MediaLibrarySession?
) : ForwardingPlayer(exoPlayer) {

    @Volatile private var lastHeadsetTriggerElapsedMs: Long = 0L

    override fun play() {
        if (JoiAssistant.isSessionActive) {
            JoiAssistant.cancelActiveSession(appContext)
            return
        }
        super.play()
    }

    override fun pause() {
        if (JoiAssistant.isSessionActive) {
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
        val now = SystemClock.elapsedRealtime()
        // Gdy podłączone są słuchawki z mikrofonem (poza Android Auto), dwuklik słuchawki TWS (NEXT) wywołuje Joi
        if (!RadioCommander.isCarUiMode(appContext) && JoiHeadsetDetector.isHeadsetWithMicConnected(appContext)) {
            if (now - lastHeadsetTriggerElapsedMs > 700L) {
                lastHeadsetTriggerElapsedMs = now
                JoiAssistant.triggerHeadsetTouchListen(appContext)
            }
            return
        }

        if (RadioCommander.isCurrentPodcastPlaying()) RadioCommander.seekRelativeMs(30_000L)
        else RadioCommander.nextRadioPreset(speakConfirm = false)
    }

    private fun handlePrevAction() {
        if (RadioCommander.isCurrentPodcastPlaying()) RadioCommander.seekRelativeMs(-15_000L)
        else RadioCommander.prevRadioPreset(speakConfirm = false)
    }
}

/**
 * Globalny detektor szybkiego dwukliku klawiszy Vol+ lub Vol- działający w tle oraz
 * przy wygaszonym ekranie w kieszeni na OnePlus 15R (OxygenOS 16 / Android 16).
 * Aktywuje Joi wyłącznie wtedy, gdy podłączone są słuchawki z mikrofonem (ignoruje głośniki BT bez mikrofonu).
 */
class K2049PocketVolumeDoubleClickObserver(
    private val appContext: Context,
    private val onTriggerJoiDoubleClick: () -> Unit
) : ContentObserver(Handler(Looper.getMainLooper())) {

    companion object {
        private const val MIN_CLICK_GAP_MS = 55L
        private const val MAX_CLICK_GAP_MS = 520L
        private const val COOLDOWN_AFTER_TRIGGER_MS = 1600L
    }

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private var lastObservedVolume: Int = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
    private var firstStepDirection: Int = 0
    private var firstStepElapsedMs: Long = 0L
    private var volumeBeforeFirstStep: Int = lastObservedVolume
    private var lastTriggeredElapsedMs: Long = 0L
    private var lastRawEventElapsedMs: Long = 0L
    private var receiverRegistered: Boolean = false

    private val volumeBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != "android.media.VOLUME_CHANGED_ACTION") return
            val streamType = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
            if (streamType == -1 ||
                streamType == AudioManager.STREAM_MUSIC ||
                streamType == AudioManager.STREAM_BLUETOOTH_SCO
            ) {
                val newVol = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                val oldVol = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1)
                evaluateVolumeEvent(explicitNewVol = newVol, explicitOldVol = oldVol)
            }
        }
    }

    fun register() {
        lastObservedVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        runCatching {
            appContext.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, this)
        }
        if (!receiverRegistered) {
            runCatching {
                val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(volumeBroadcastReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    appContext.registerReceiver(volumeBroadcastReceiver, filter)
                }
                receiverRegistered = true
            }
        }
    }

    fun unregister() {
        runCatching { appContext.contentResolver.unregisterContentObserver(this) }
        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(volumeBroadcastReceiver) }
            receiverRegistered = false
        }
    }

    override fun onChange(selfChange: Boolean) {
        super.onChange(selfChange)
        evaluateVolumeEvent(explicitNewVol = -1, explicitOldVol = -1)
    }

    private fun isAllowedByHeadsetPolicy(): Boolean {
        if (RadioCommander.isCarUiMode(appContext)) return false
        val headsetOnly = appContext
            .getSharedPreferences("k2049_ui_prefs_v1", Context.MODE_PRIVATE)
            .getBoolean("double_click_headset_only", true)
        return if (headsetOnly) {
            JoiHeadsetDetector.isHeadsetWithMicConnected(appContext)
        } else {
            !JoiHeadsetDetector.isBluetoothSpeakerWithoutMicConnected(appContext)
        }
    }

    private fun evaluateVolumeEvent(explicitNewVol: Int, explicitOldVol: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRawEventElapsedMs < 35L) return

        val curVol = if (explicitNewVol >= 0) explicitNewVol else audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val prevVol = if (explicitOldVol >= 0) explicitOldVol else lastObservedVolume

        val screenInteractive = runCatching { powerManager?.isInteractive == true }.getOrDefault(true)
        // Gdy MainActivity jest aktywna na włączonym ekranie, klawisze przechwytuje bezpośrednio dispatchKeyEvent
        if (screenInteractive && RadioCommander.isMainUiInForeground) {
            lastObservedVolume = curVol
            firstStepDirection = 0
            return
        }

        if (!isAllowedByHeadsetPolicy()) {
            lastObservedVolume = curVol
            firstStepDirection = 0
            return
        }

        if (now - lastTriggeredElapsedMs < COOLDOWN_AFTER_TRIGGER_MS) {
            lastObservedVolume = curVol
            firstStepDirection = 0
            return
        }

        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val delta = curVol - prevVol
        val dir = when {
            delta > 0 -> 1
            delta < 0 -> -1
            explicitNewVol >= maxVol && prevVol >= maxVol -> 1
            explicitNewVol == 0 && prevVol == 0 -> -1
            else -> return
        }

        lastRawEventElapsedMs = now
        lastObservedVolume = curVol

        // Nie przerywamy ciągłego trzymania klawisza (gdy skok wynosi >2 stopnie naraz)
        if (abs(delta) > 2) {
            firstStepDirection = 0
            return
        }

        val gap = now - firstStepElapsedMs
        if (firstStepDirection == dir && gap in MIN_CLICK_GAP_MS..MAX_CLICK_GAP_MS) {
            lastTriggeredElapsedMs = now
            firstStepDirection = 0
            val restoreVol = volumeBeforeFirstStep.coerceIn(0, maxVol)
            runCatching {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, restoreVol, 0)
            }
            lastObservedVolume = restoreVol
            vibrateConfirmation()
            onTriggerJoiDoubleClick()
        } else {
            firstStepDirection = dir
            firstStepElapsedMs = now
            volumeBeforeFirstStep = prevVol.coerceIn(0, maxVol)
        }
    }

    private fun vibrateConfirmation() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createOneShot(60L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createOneShot(60L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v?.vibrate(60L)
                }
            }
        }
    }
}

object RadioCommander {
    const val ACTION_UI_UPDATE = "pl.majsterradio.ACTION_UI_UPDATE"
    const val EXTRA_STATUS_TEXT = "extra_status_text"
    private const val CORE_PREFS = "k2049_core_prefs"
    private const val PREF_RSS_EPISODES = "k2049_rss_episodes_cache_v2"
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
    private var globalVolumeObserver: K2049PocketVolumeDoubleClickObserver? = null

    @Volatile var isMainUiInForeground: Boolean = false

    var channelTitle: String = "Terminal K-2049"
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
    val currentStationTitle: String get() = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
    val currentStationSubtitle: String get() = currentOnlineRadioHit?.subtitle ?: lastActiveRadioPreset?.subtitle ?: statusDetail
    val currentStreamUrl: String get() = currentStreamVariants.getOrNull(currentStreamIndex)?.url.orEmpty()
    val currentArtworkUrl: String get() = currentArtUrl
    val currentLiveTrackTitle: String get() = liveRdsTrack.ifBlank { statusDetail }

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

    private val episodesMemoryCache = ConcurrentHashMap<String, List<EpisodeItem>>()
    private val episodesFullyLoadedSet = ConcurrentHashMap.newKeySet<String>()

    var onStateChanged: (() -> Unit)? = null
    var onProgressTick: ((Long, Long) -> Unit)? = null
    var onAutoCatalogChanged: (() -> Unit)? = null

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
            VoiceGuardService.getSensitivity(app)
            registerAudioOutputRouteWatcher(app)
            registerForestNetworkRecoveryWatcher(app)
            OnlineCatalogRepository.warmUpInBackground(app)
            JoiAssistant.init(app)

            if (globalVolumeObserver == null) {
                globalVolumeObserver = K2049PocketVolumeDoubleClickObserver(app) {
                    JoiAssistant.triggerHeadsetTouchListen(app)
                }.also { it.register() }
            }

            ensurePlaybackServiceRunning()
            mainHandler.postDelayed(progressSaveRunnable, 2000L)
        }
    }

    private fun readSystemMusicFraction(ctx: Context): Float? = try {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
            (cur.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        } else null
    } catch (_: Throwable) { null }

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
        episodesMemoryCache[podcastName]?.takeIf { it.isNotEmpty() }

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
        return if (currentStreamVariants.size > 1) "${v.label} (${currentStreamIndex + 1}/${currentStreamVariants.size})" else v.label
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
    } catch (_: Throwable) { false }

    fun findConnectedBluetoothAudioOutput(ctx: Context? = appContext): AudioDeviceInfo? {
        val c = ctx ?: return null
        if (isCarUiMode(c)) return null
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
            }
        } catch (_: Throwable) { null }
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
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Throwable) { false }
    }

    @OptIn(UnstableApi::class)
    private fun syncPreferredBluetoothDeviceOnPlayer() {
        val ctx = appContext ?: return
        val exo = player ?: return
        val btOut = if (isCarUiMode(ctx)) null else findConnectedBluetoothAudioOutput(ctx)
        runCatching { exo.setPreferredAudioDevice(btOut) }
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
                        if (waitingForNetworkRecovery && hasActiveInternet(ctx)) resumeAfterForestSignalReturn()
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
        } catch (_: Throwable) { true }
    }

    private fun resumeAfterForestSignalReturn() {
        waitingForNetworkRecovery = false
        val pod = currentPodcastPreset
        val ep = currentEpisodeItem
        if (pod != null && ep != null) { playPodcastEpisode(pod, ep, autoResume = true, speakConfirm = false); return }
        val onlineHit = currentOnlineRadioHit
        if (onlineHit != null && onlineHit.streamUrl.startsWith("http")) {
            val chosen = currentStreamVariants.getOrNull(currentStreamIndex)?.url ?: onlineHit.streamUrl
            playUrlInternal(chosen, chosen, onlineHit.name, onlineHit.subtitle, currentArtBytes, 0L, onlineHit.artworkUrl, "", onlineHit.name, false)
            return
        }
        val radio = lastActiveRadioPreset ?: Catalog.radios.firstOrNull { "R:${it.name}" == activeId }
        if (radio != null) { playRadioPreset(radio, speakConfirm = false); return }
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { am.clearCommunicationDevice() }
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoOn) runCatching { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
            if (am.mode != AudioManager.MODE_NORMAL) am.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun currentExoGainForState(): Float = when {
        userGain <= 0.001f -> 0f
        audioDuckedState -> 0.14f
        else -> 1.0f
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
        val radioName = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
        return FavoritesAndRecentsStore.isRadioFavorite(c, radioName)
    }

    fun toggleCurrentItemFavorite(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        val pod = currentPodcastPreset
        val nowFav = if (pod != null) {
            FavoritesAndRecentsStore.toggleFavoritePodcast(c, pod)
        } else {
            val online = currentOnlineRadioHit
            if (online != null) FavoritesAndRecentsStore.toggleFavoriteRadio(c, online.name, online.subtitle, online.streamUrl, online.artworkUrl)
            else {
                val r = lastActiveRadioPreset ?: Catalog.radios.first()
                FavoritesAndRecentsStore.toggleFavoriteRadio(c, r.name, r.subtitle, r.streamUrl, r.artworkUrl)
            }
        }
        onAutoCatalogChanged?.invoke()
        notifyUiState(c)
        return nowFav
    }

    fun toggleCurrentFavorite(ctx: Context? = appContext): Boolean = toggleCurrentItemFavorite(ctx)

    fun setVoiceMuted(muted: Boolean) {
        ttsMuted = muted
        appContext?.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)?.edit()?.putBoolean(KEY_TTS_MUTED, muted)?.apply()
        if (muted) JoiAssistant.cancelActiveSession(appContext)
        notifyUiState()
    }

    fun notifyUiState(ctx: Context? = appContext) {
        mainHandler.post {
            onStateChanged?.invoke()
            val c = ctx ?: appContext
            if (c != null) {
                runCatching {
                    c.sendBroadcast(Intent(ACTION_UI_UPDATE).setPackage(c.packageName).putExtra(EXTRA_STATUS_TEXT, statusDetail))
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
            .setUserAgent("Mozilla/5.0 (Linux; Android 14) MajsterRadio/2.9")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12000)
            .setReadTimeoutMs(18000)

        // Obsługa zarówno strumieni HTTP/HTTPS, jak i pobranych plików Offline (file:///...)
        val compositeDataSourceFactory = DefaultDataSource.Factory(app, httpFactory)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 180_000, 2_000, 4_500)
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
        findConnectedBluetoothAudioOutput(app)?.let { btOut ->
            runCatching { exo.setPreferredAudioDevice(btOut) }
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
                    val liveTrack = mediaMetadata.title?.toString()?.trim().orEmpty()
                    if (liveTrack.length > 2 && !liveTrack.equals(channelTitle, ignoreCase = true) && !liveTrack.startsWith("http", ignoreCase = true)) {
                        liveRdsTrack = liveTrack
                        if (liveTrackHistory.firstOrNull() != liveTrack) {
                            liveTrackHistory.remove(liveTrack)
                            liveTrackHistory.add(0, liveTrack)
                            while (liveTrackHistory.size > 8) liveTrackHistory.removeAt(liveTrackHistory.lastIndex)
                        }
                        statusDetail = "NA ŻYWO: $liveTrack"
                        notifyUiState()
                    }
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

    /**
     * Po zakończeniu odcinka podcastu oznacza go jako „✓ Ukończono” (100%) oraz — jeśli włączona
     * jest opcja w ustawieniach — automatycznie uruchamia kolejny odcinek chronologicznie.
     */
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
        onAutoCatalogChanged?.invoke()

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
                episodesMemoryCache[preset.name]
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
        ctx?.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)?.edit()?.putFloat(KEY_USER_GAIN, userGain)?.apply()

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
            val safePos = posMs.coerceAtLeast(0L)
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
        syncPreferredBluetoothDeviceOnPlayer()

        if (!isPodcast) {
            playbackSpeedState = 1.0f
            exo.playbackParameters = PlaybackParameters(1.0f)
        } else {
            exo.playbackParameters = PlaybackParameters(playbackSpeedState)
        }

        val item = buildPlayableMediaItem(logicalId, playableUriOrUrl, title, sub, currentArtBytes, artUrl, description, stationOrShow, isPodcast)
        if (seekMs > 3000L) {
            exo.setMediaItem(item, seekMs)
        } else {
            exo.setMediaItem(item)
        }
        exo.prepare()
        exo.volume = currentExoGainForState()

        if (btVoiceSessionInProgress && JoiAssistant.isSessionActive) {
            explicitPauseDuringBtVoice = false
            resumePlaybackAfterBtVoice = true
        } else {
            pausedForActiveJoi = false
            exo.play()
        }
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
        mainHandler.post {
            val exo = ensurePlayer(c)
            forceNormalBluetoothAudioMode(c)
            syncPreferredBluetoothDeviceOnPlayer()
            if (exo.currentMediaItem != null) exo.play()
            else playRadioPreset(Catalog.radios.first(), speakConfirm = false)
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
            FavoritesAndRecentsStore.recordRecentRadio(ctx, preset.name, preset.subtitle, preset.streamUrl, preset.artworkUrl, true)
            onAutoCatalogChanged?.invoke()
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
                FavoritesAndRecentsStore.recordRecentRadio(c, name, subtitle.ifBlank { "Polskie Radio Online" }, streamUrl, artworkUrl, false)
                onAutoCatalogChanged?.invoke()
            }
            currentArtBytes = instantArtBytes
            currentArtUrl = artworkUrl
            enrichStreamVariantsInBackground(name)
            notifyUiState()
            buildPlayableMediaItem(
                mediaId = "online_radio:${URLEncoder.encode(name, "UTF-8")}:::${URLEncoder.encode(streamUrl, "UTF-8")}",
                streamUriOrUrl = vars.first().url, title = name, subtitle = subtitle.ifBlank { "Polskie Radio Online" },
                artBytes = instantArtBytes, artUrl = artworkUrl, description = "", stationOrShow = name, isPodcast = false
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
            currentArtBytes = instantArtBytes
            currentArtUrl = artUrl
            notifyUiState()
            val item = buildPlayableMediaItem(
                mediaId = "pod_url:${ep.audioUrl}", streamUriOrUrl = playableUri, title = ep.title, subtitle = preset.name,
                artBytes = instantArtBytes, artUrl = artUrl, description = ep.description, stationOrShow = preset.name, isPodcast = true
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
            onAutoCatalogChanged?.invoke()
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

    fun playOnlineRadioByName(query: String, speakConfirm: Boolean = false) {
        val norm = normalizePl(query)
        val matchedPreset = Catalog.radios.firstOrNull { r ->
            normalizePl(r.name).contains(norm) || r.keywords.any { norm.contains(it) }
        }
        if (matchedPreset != null) { playRadioPreset(matchedPreset, speakConfirm = speakConfirm); return }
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
            val hits = withContext(Dispatchers.IO) { searchRadioBrowserStations(query, limit = 8) }
            if (hits.isNotEmpty()) {
                val best = hits.first()
                currentOnlineRadioHit = best
                currentStreamVariants = best.variants
                currentStreamIndex = 0
                statusDetail = "${best.subtitle} • ${best.variants.first().label}"
                val ctx = appContext
                val art = (if (ctx != null) OnlineArtworkCache.getCachedBytes(ctx, best.artworkUrl) else null)
                    ?: CarArtGenerator.getOnlineStationFallbackBytes(best.name)
                if (ctx != null && best.artworkUrl.startsWith("http")) OnlineArtworkCache.prefetchUrlsInBackground(ctx, listOf(best.artworkUrl))
                currentArtBytes = art
                currentArtUrl = best.artworkUrl
                ctx?.let { c ->
                    FavoritesAndRecentsStore.recordRecentRadio(c, best.name, best.subtitle, best.streamUrl, best.artworkUrl, false)
                    onAutoCatalogChanged?.invoke()
                }
                if (speakConfirm) speak("Włączam ${best.name}")
                notifyUiState()
                playUrlInternal(best.streamUrl, best.streamUrl, best.name, best.subtitle, art, 0L, best.artworkUrl, "", best.name, false)
            } else {
                updateStatus("BRAK SYGNAŁU", "Nie znaleziono stacji: $query")
            }
        }
    }

    fun searchAndPlayOnlineRadio(ctx: Context?, query: String, speakConfirm: Boolean = false) {
        ctx?.let { if (appContext == null) init(it) }
        playOnlineRadioByName(query, speakConfirm)
    }

    fun searchAndPlayOnlineRadio(query: String, speakConfirm: Boolean = false) = playOnlineRadioByName(query, speakConfirm)

    fun nextRadioPreset(speakConfirm: Boolean = false) {
        val ctx = appContext
        val favs = if (ctx != null) FavoritesAndRecentsStore.getFavoriteRadios(ctx) else emptyList()
        if (favs.size >= 2) {
            val curName = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
            val idx = favs.indexOfFirst { it.name.equals(curName, ignoreCase = true) }
            val nextFav = favs[(idx + 1) % favs.size]
            val catMatch = Catalog.radios.firstOrNull { it.name.equals(nextFav.name, ignoreCase = true) }
            if (catMatch != null) { playRadioPreset(catMatch, speakConfirm); return }
            else if (nextFav.streamUrl.startsWith("http")) {
                resetRadioRdsState()
                currentPodcastPreset = null; currentEpisodeItem = null
                val vars = listOf(StreamVariant("128k MP3", nextFav.streamUrl, 128, "MP3"))
                currentOnlineRadioHit = OnlineRadioHit(nextFav.name, nextFav.streamUrl, nextFav.subtitle, nextFav.artworkUrl, vars)
                currentStreamVariants = vars; currentStreamIndex = 0
                val art = CarArtGenerator.getOnlineStationFallbackBytes(nextFav.name)
                playUrlInternal(nextFav.streamUrl, nextFav.streamUrl, nextFav.name, nextFav.subtitle, art, 0L, nextFav.artworkUrl, "", nextFav.name, false)
                enrichStreamVariantsInBackground(nextFav.name)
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
            if (catMatch != null) { playRadioPreset(catMatch, speakConfirm); return }
            else if (prevFav.streamUrl.startsWith("http")) {
                resetRadioRdsState()
                currentPodcastPreset = null; currentEpisodeItem = null
                val vars = listOf(StreamVariant("128k MP3", prevFav.streamUrl, 128, "MP3"))
                currentOnlineRadioHit = OnlineRadioHit(prevFav.name, prevFav.streamUrl, prevFav.subtitle, prevFav.artworkUrl, vars)
                currentStreamVariants = vars; currentStreamIndex = 0
                val art = CarArtGenerator.getOnlineStationFallbackBytes(prevFav.name)
                playUrlInternal(prevFav.streamUrl, prevFav.streamUrl, prevFav.name, prevFav.subtitle, art, 0L, prevFav.artworkUrl, "", prevFav.name, false)
                enrichStreamVariantsInBackground(prevFav.name)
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

    fun fetchPodcastEpisodesList(preset: PodcastPreset, maxCount: Int = 45): List<EpisodeItem> {
        OnlineCatalogRepository.registerPodcast(preset)
        val ctx = appContext
        val isFullyLoaded = episodesFullyLoadedSet.contains(preset.name)
        val cached = episodesMemoryCache[preset.name]
        if (cached != null && cached.isNotEmpty() && (isFullyLoaded || maxCount <= 45 || cached.size >= maxCount)) {
            if (ctx != null && hasActiveInternet(ctx)) {
                OnlineArtworkCache.prefetchUrlsInBackground(ctx, cached.take(28).map { it.artworkUrl.ifBlank { preset.artworkUrl } })
            }
            return cached.take(maxCount)
        }

        if (ctx != null && maxCount <= 100) {
            val diskEps = loadEpisodesFromDiskCache(ctx, preset.name, ttlMs = 3L * 60L * 60L * 1000L)
            if (diskEps.isNotEmpty() && (maxCount <= 45 || diskEps.size >= maxCount)) {
                episodesMemoryCache[preset.name] = diskEps
                if (hasActiveInternet(ctx)) {
                    OnlineArtworkCache.prefetchUrlsInBackground(ctx, diskEps.take(28).map { it.artworkUrl.ifBlank { preset.artworkUrl } })
                }
                return diskEps.take(maxCount)
            }
        }

        if (ctx == null || hasActiveInternet(ctx)) {
            val feeds = LinkedHashSet<String>()
            if (preset.itunesId.isNotBlank()) OnlineCatalogRepository.lookupFeedUrlByItunesId(preset.itunesId)?.let { feeds.add(it) }
            preset.rssUrls.filter { it.startsWith("http") }.forEach { feeds.add(it) }
            findFeedViaItunes(preset.itunesQuery.ifBlank { preset.name })?.let { feeds.add(it) }

            val targetLimit = maxCount.coerceAtLeast(60)
            for (feed in feeds) {
                val (parsed, reachedEnd) = parseAllEpisodesFromRssWithFlag(feed, maxCount = targetLimit)
                if (parsed.isNotEmpty()) {
                    episodesMemoryCache[preset.name] = parsed
                    if (reachedEnd) episodesFullyLoadedSet.add(preset.name)
                    if (ctx != null) {
                        saveEpisodesToDiskCache(ctx, preset.name, parsed)
                        OnlineArtworkCache.prefetchUrlsInBackground(ctx, parsed.take(30).map { it.artworkUrl.ifBlank { preset.artworkUrl } })
                    }
                    return parsed.take(maxCount)
                }
            }
        }

        if (ctx != null) {
            val staleDisk = loadEpisodesFromDiskCache(ctx, preset.name, ttlMs = 30L * 24L * 60L * 60L * 1000L)
            if (staleDisk.isNotEmpty()) return staleDisk.take(maxCount)

            val offlineFallback = MajsterOfflineStore.getEntriesForPodcast(ctx, preset.name).map { it.toEpisodeItem() }
            if (offlineFallback.isNotEmpty()) return offlineFallback.take(maxCount)
        }
        return emptyList()
    }

    private fun saveEpisodesToDiskCache(ctx: Context, podcastName: String, list: List<EpisodeItem>) {
        runCatching {
            val arr = JSONArray()
            list.take(100).forEach { ep ->
                arr.put(JSONObject().apply {
                    put("t", ep.title); put("u", ep.audioUrl); put("p", ep.pubDate)
                    put("dl", ep.durationLabel); put("desc", ep.description.take(1500))
                    put("dm", ep.durationMs); put("art", ep.artworkUrl)
                })
            }
            val key = normalizePl(podcastName)
            ctx.getSharedPreferences(PREF_RSS_EPISODES, Context.MODE_PRIVATE).edit()
                .putString("eps_$key", arr.toString()).putLong("ts_$key", System.currentTimeMillis()).apply()
        }
    }

    private fun loadEpisodesFromDiskCache(ctx: Context, podcastName: String, ttlMs: Long): List<EpisodeItem> {
        return try {
            val key = normalizePl(podcastName)
            val prefs = ctx.getSharedPreferences(PREF_RSS_EPISODES, Context.MODE_PRIVATE)
            val ts = prefs.getLong("ts_$key", 0L)
            if (System.currentTimeMillis() - ts > ttlMs) return emptyList()
            val raw = prefs.getString("eps_$key", null) ?: return emptyList()
            val arr = JSONArray(raw)
            val out = mutableListOf<EpisodeItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val u = o.optString("u")
                if (u.startsWith("http")) {
                    out.add(EpisodeItem(
                        title = o.optString("t", "Odcinek #${i + 1}"), audioUrl = u,
                        pubDate = o.optString("p"), durationLabel = o.optString("dl"),
                        description = o.optString("desc"), durationMs = o.optLong("dm", 0L),
                        artworkUrl = o.optString("art")
                    ))
                }
            }
            out
        } catch (_: Throwable) { emptyList() }
    }

    fun playPodcastEpisode(preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        saveSnapshotNow()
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
        val cachedFullEp = episodesMemoryCache[preset.name]?.firstOrNull { it.audioUrl == saved.audioUrl }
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

    fun searchRadioBrowserStations(query: String, limit: Int = 14): List<OnlineRadioHit> {
        val mirrors = listOf("de1.api.radio-browser.info", "fi1.api.radio-browser.info", "at1.api.radio-browser.info")
        val enc = URLEncoder.encode(query, "UTF-8")
        for (host in mirrors) {
            try {
                val url = "https://$host/json/stations/search?name=$enc&countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=${limit * 2}"
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.9").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val parsed = OnlineCatalogRepository.parseRadioBrowserArray(resp.body?.string().orEmpty())
                        if (parsed.isNotEmpty()) return parsed.take(limit)
                    }
                }
            } catch (_: Exception) {}
        }
        return emptyList()
    }

    private fun findFeedViaItunes(query: String): String? {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&media=podcast&country=PL&limit=6"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.9").build()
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

    private fun parseAllEpisodesFromRssWithFlag(rssUrl: String, maxCount: Int = 45): Pair<List<EpisodeItem>, Boolean> {
        val list = mutableListOf<EpisodeItem>()
        try {
            val req = Request.Builder()
                .url(rssUrl)
                .header("User-Agent", "Mozilla/5.0 MajsterRadio/2.9")
                .header("Accept", "application/rss+xml, application/xml, text/xml, */*")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList<EpisodeItem>() to false
                val bodyStream = resp.body?.byteStream() ?: return emptyList<EpisodeItem>() to false
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(bodyStream, null)

                var inItem = false
                var epTitle = ""; var epAudio = ""; var epDate = ""; var epDur = ""; var epDesc = ""; var epArt = ""
                var channelArt = ""
                var event = parser.eventType

                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            val tag = parser.name.lowercase(Locale.ROOT)
                            if (tag == "item" || tag == "entry") {
                                inItem = true
                                epTitle = ""; epAudio = ""; epDate = ""; epDur = ""; epDesc = ""; epArt = ""
                            } else if (!inItem && tag == "itunes:image" && channelArt.isBlank()) {
                                channelArt = parser.getAttributeValue(null, "href")?.trim().orEmpty()
                            } else if (inItem) {
                                when (tag) {
                                    "title" -> if (epTitle.isBlank()) epTitle = runCatching { parser.nextText().trim() }.getOrDefault("")
                                    "pubdate", "published" -> if (epDate.isBlank()) epDate = runCatching { parser.nextText().trim().take(28) }.getOrDefault("")
                                    "itunes:duration", "duration" -> if (epDur.isBlank()) epDur = runCatching { parser.nextText().trim() }.getOrDefault("")
                                    "description", "itunes:summary", "content:encoded", "summary" -> {
                                        val txt = cleanHtmlDesc(runCatching { parser.nextText() }.getOrDefault(""))
                                        if (txt.length > epDesc.length) epDesc = txt.take(3500)
                                    }
                                    "enclosure" -> if (epAudio.isBlank()) {
                                        val u = parser.getAttributeValue(null, "url")?.trim().orEmpty()
                                        if (u.startsWith("http")) epAudio = u
                                    }
                                    "itunes:image", "media:thumbnail" -> if (epArt.isBlank()) {
                                        epArt = (parser.getAttributeValue(null, "href") ?: parser.getAttributeValue(null, "url"))?.trim().orEmpty()
                                    }
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            val tag = parser.name.lowercase(Locale.ROOT)
                            if (inItem && (tag == "item" || tag == "entry")) {
                                if (epAudio.isNotBlank()) {
                                    list.add(EpisodeItem(
                                        title = cleanHtmlDesc(epTitle).ifBlank { "Odcinek #${list.size + 1}" },
                                        audioUrl = epAudio, pubDate = epDate,
                                        durationLabel = formatDurationLabel(epDur), description = epDesc,
                                        durationMs = parseDurationMs(epDur),
                                        artworkUrl = epArt.ifBlank { channelArt }.replace("http://", "https://")
                                    ))
                                    if (list.size >= maxCount) return list to false
                                }
                                inItem = false
                            }
                        }
                    }
                    event = parser.next()
                }
                return list to true
            }
        } catch (_: Exception) {}
        return list to false
    }

    private fun parseDurationMs(raw: String): Long {
        if (raw.isBlank()) return 0L
        raw.toLongOrNull()?.let { return it * 1000L }
        val parts = raw.split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            3 -> ((parts[0] * 3600L) + (parts[1] * 60L) + parts[2]) * 1000L
            2 -> ((parts[0] * 60L) + parts[1]) * 1000L
            else -> 0L
        }
    }

    private fun formatDurationLabel(raw: String): String {
        val ms = parseDurationMs(raw)
        return if (ms > 0L) "${(ms / 60000L).coerceAtLeast(1L)} min" else raw.take(12)
    }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var mediaLibrarySession: MediaLibraryService.MediaLibrarySession? = null
    private lateinit var forwardingPlayer: MajsterAutoForwardingPlayer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val searchResultsCache = ConcurrentHashMap<String, List<MediaItem>>()

    private var pendingHeadsetSingleTapRunnable: Runnable? = null
    private var lastHeadsetPlayTapElapsedMs: Long = 0L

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
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val callback = object : MediaLibraryService.MediaLibrarySession.Callback {

            override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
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

                // 1. Słuchawki TWS wysyłające przy 2× dotknięciu komendę KEYCODE_MEDIA_NEXT -> wywołaj Joi!
                if (ke.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT && JoiHeadsetDetector.isHeadsetWithMicConnected(this@PlaybackService)) {
                    if (ke.action == KeyEvent.ACTION_DOWN && ke.repeatCount == 0) {
                        JoiAssistant.triggerHeadsetTouchListen(applicationContext)
                    }
                    return true
                }

                // 2. Słuchawki przewodowe / jednoprzyciskowe wysyłające 1× lub 2× KEYCODE_HEADSETHOOK / PLAY_PAUSE
                val isTapKey = ke.keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                    ke.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    ke.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                    ke.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE

                if (isTapKey && JoiHeadsetDetector.isHeadsetWithMicConnected(this@PlaybackService)) {
                    if (ke.action != KeyEvent.ACTION_DOWN || ke.repeatCount > 0) return true

                    if (JoiAssistant.isSessionActive) {
                        pendingHeadsetSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
                        pendingHeadsetSingleTapRunnable = null
                        JoiAssistant.cancelActiveSession(applicationContext)
                        return true
                    }

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastHeadsetPlayTapElapsedMs <= 390L) {
                        lastHeadsetPlayTapElapsedMs = 0L
                        pendingHeadsetSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
                        pendingHeadsetSingleTapRunnable = null
                        JoiAssistant.triggerHeadsetTouchListen(applicationContext)
                    } else {
                        lastHeadsetPlayTapElapsedMs = now
                        pendingHeadsetSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
                        val singleAction = Runnable {
                            pendingHeadsetSingleTapRunnable = null
                            RadioCommander.togglePlayPause(applicationContext)
                        }
                        pendingHeadsetSingleTapRunnable = singleAction
                        mainHandler.postDelayed(singleAction, 395L)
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
                    .setMediaMetadata(MediaMetadata.Builder().setTitle("MajsterRadio").setIsBrowsable(true).setIsPlayable(false).setExtras(rootExtras).build())
                    .build()
                return Futures.immediateFuture(LibraryResult.ofItem(rootItem, LibraryParams.Builder().setExtras(rootExtras).build()))
            }

            override fun onGetItem(session: MediaLibraryService.MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
                val item = MediaItem.Builder()
                    .setMediaId(mediaId)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(mediaId.substringAfter(':')).setIsPlayable(true).setIsBrowsable(false).build())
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
                            val cachedEpBytes = if (epArtHttps != null) OnlineArtworkCache.getCachedBytes(this@PlaybackService, epArtHttps) else null
                            val epMeta = MediaMetadata.Builder()
                                .setTitle(ep.title).setArtist(preset.name).setAlbumTitle(preset.name)
                                .setSubtitle(sub).setDescription(ep.description).setExtras(epExtras)
                                .setIsBrowsable(false).setIsPlayable(true)
                            when {
                                cachedEpBytes != null -> {
                                    epMeta.setArtworkData(cachedEpBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                    if (epArtHttps != null) epMeta.setArtworkUri(Uri.parse(epArtHttps))
                                }
                                epArtHttps != null -> epMeta.setArtworkUri(Uri.parse(epArtHttps))
                                fallbackArt != null -> epMeta.setArtworkData(fallbackArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                            }
                            out.add(MediaItem.Builder().setMediaId("pod_ep:$encodedChanToken:::$idx").setMediaMetadata(epMeta.build()).build())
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
                            else if (fav.streamUrl.startsWith("http")) items.add(buildOnlineRadioPlayableItem(fav.name, fav.subtitle, fav.streamUrl, fav.artworkUrl))
                        }
                    }
                    TAB_RECENT_RADIOS -> {
                        FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService).forEach { rec ->
                            val preset = Catalog.radios.firstOrNull { it.name.equals(rec.name, ignoreCase = true) }
                            if (preset != null) items.add(buildRadioPlayableItem(preset))
                            else if (rec.streamUrl.startsWith("http")) items.add(buildOnlineRadioPlayableItem(rec.name, rec.subtitle, rec.streamUrl, rec.artworkUrl))
                        }
                    }
                    TAB_ALL_RADIOS -> {
                        val topIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_TOP)
                        val radioIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RADIO)
                        OnlineCatalogRepository.radioCategories.forEachIndexed { idx, cat ->
                            items.add(browsableTabOrFolder("radio_cat:${cat.id}", cat.title, cat.subtitle, MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS, STYLE_GRID, STYLE_GRID, if (idx == 0) topIcon else radioIcon, "Katalogi Polskich Stacji Online"))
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
                    POD_SUB_FAVORITES -> FavoritesAndRecentsStore.getFavoritePodcastsList(this@PlaybackService).forEach { p -> items.add(buildPodcastChannelBrowsableItem(p)) }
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
                                    .setTitle(s.episodeTitle).setArtist(s.podcastName).setSubtitle(subLabel)
                                    .setExtras(Bundle().apply { putBoolean("is_podcast", true) })
                                    .setIsBrowsable(false).setIsPlayable(true)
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
                            items.add(browsableTabOrFolder("pod_cat:${cat.id}", cat.title, cat.subtitle, MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_GRID, STYLE_LIST, if (idx == 0) topIcon else podIcon, "Polskie Podcasty — Kategorie"))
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
                if (req == null) return Futures.immediateFuture(mutableListOf(RadioCommander.prepareRadioStateForAuto(Catalog.radios.first())))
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

        RadioCommander.onAutoCatalogChanged = { mainHandler.post { updateFavoriteLayoutAndNotifyBrowsers() } }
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

    private fun performAutoLibrarySearch(rawQuery: String, @Suppress("UNUSED_PARAMETER") playablePodcastsForAppSearch: Boolean): List<MediaItem> {
        val q = rawQuery.trim()
        val norm = normalizePl(q)
        if (norm.isBlank()) return Catalog.radios.take(8).map { buildRadioPlayableItem(it, groupTitle = "Stacje radiowe") }
        val out = mutableListOf<MediaItem>()

        Catalog.radios.filter { r ->
            normalizePl(r.name).contains(norm) || normalizePl(r.subtitle).contains(norm) || r.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { out.add(buildRadioPlayableItem(it, groupTitle = "Stacje radiowe")) }

        RadioCommander.searchRadioBrowserStations(q, limit = 16).forEach { hit ->
            val exists = out.any { normalizePl(it.mediaMetadata.title?.toString()) == normalizePl(hit.name) }
            if (!exists) out.add(buildOnlineRadioPlayableItem(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl, groupTitle = "Stacje radiowe"))
        }

        Catalog.podcasts.filter { p ->
            normalizePl(p.name).contains(norm) || normalizePl(p.subtitle).contains(norm) || p.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { p -> out.add(buildPodcastChannelBrowsableItem(p, groupTitle = "Polskie Podcasty")) }

        OnlineCatalogRepository.searchItunesPodcastsOnline(q, limit = 16, strictPolishOnly = true).forEach { pod ->
            val exists = out.any { normalizePl(it.mediaMetadata.title?.toString()) == normalizePl(pod.name) }
            if (!exists) out.add(buildPodcastChannelBrowsableItem(pod, groupTitle = "Polskie Podcasty"))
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
            .setTitle(r.name).setSubtitle(r.subtitle)
            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setExtras(extras).setIsBrowsable(false).setIsPlayable(true)
        return MediaItem.Builder().setMediaId("radio:${r.name}").setMediaMetadata(meta.build()).build()
    }

    private fun buildOnlineRadioPlayableItem(name: String, subtitle: String, streamUrl: String, artworkUrl: String = "", groupTitle: String? = null): MediaItem {
        val encName = URLEncoder.encode(name, "UTF-8")
        val encSub = URLEncoder.encode(subtitle, "UTF-8")
        val encUrl = URLEncoder.encode(streamUrl, "UTF-8")
        val encArt = URLEncoder.encode(artworkUrl, "UTF-8")
        val extras = Bundle().apply {
            putBoolean("is_podcast", false)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(name).setSubtitle(subtitle.ifBlank { "Polskie Radio Online" })
            .setExtras(extras).setIsBrowsable(false).setIsPlayable(true)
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
            .setTitle(p.name).setSubtitle(p.subtitle)
            .setIsBrowsable(true).setIsPlayable(false).setExtras(extras)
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

    private fun browsableTabOrFolder(id: String, title: String, sub: String, mediaType: Int, browsableChildStyle: Int, playableChildStyle: Int, artBytes: ByteArray, groupTitle: String? = null): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_BROWSABLE_HINT, browsableChildStyle)
            putInt(EXTRA_PLAYABLE_HINT, playableChildStyle)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(title).setSubtitle(sub).setMediaType(mediaType)
                    .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setIsBrowsable(true).setIsPlayable(false).setExtras(extras).build()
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
                        RadioCommander.preparePodcastStateForAuto(preset, EpisodeItem(s.episodeTitle, s.audioUrl, durationMs = s.durationMs, artworkUrl = s.artworkUrl))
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
        val cleanTarget = norm.replace("wlacz", "").replace("odtworz", "").replace("posluchaj", "").replace("podcast", "").replace("radio", "").trim().ifBlank { norm }

        if (norm.contains("podcast") || Catalog.podcasts.any { normalizePl(it.name).contains(cleanTarget) || it.keywords.any { k -> cleanTarget.contains(k) } }) {
            val knownPods = OnlineCatalogRepository.getAllKnownPodcastsMerged(this)
            val preset = knownPods.firstOrNull { p -> normalizePl(p.name).contains(cleanTarget) || p.keywords.any { cleanTarget.contains(it) } }
                ?: OnlineCatalogRepository.searchItunesPodcastsOnline(cleanTarget, limit = 3, strictPolishOnly = true).firstOrNull()
            if (preset != null) {
                val latestSaved = PodcastHistoryStore.getLatestForPodcast(this, preset.name)
                if (latestSaved != null) {
                    return RadioCommander.preparePodcastStateForAuto(
                        preset,
                        EpisodeItem(title = latestSaved.episodeTitle, audioUrl = latestSaved.audioUrl, durationMs = latestSaved.durationMs, artworkUrl = latestSaved.artworkUrl)
                    )
                }
                val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                if (eps.isNotEmpty()) return RadioCommander.preparePodcastStateForAuto(preset, eps.first())
            }
        }

        Catalog.radios.firstOrNull { r -> normalizePl(r.name).contains(cleanTarget) || r.keywords.any { cleanTarget.contains(it) } }?.let { matched ->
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
        pendingHeadsetSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHeadsetSingleTapRunnable = null
        RadioCommander.onAutoCatalogChanged = null
        mediaLibrarySession?.run { release(); mediaLibrarySession = null }
        super.onDestroy()
    }
}

class VoiceGuardService : Service() {
    companion object {
        @Volatile var guardEnabled: Boolean = false
        @Volatile var guardSensitivity: Int = 3
        @Volatile private var sensitivityLoaded: Boolean = false
        @Volatile private var consecutiveRejectedWakes: Int = 0
        @Volatile private var lastRejectionElapsedMs: Long = 0L

        private const val PREF_GUARD = "majster_prefs"
        private const val KEY_GUARD_SENSITIVITY = "voice_guard_sensitivity_v1"
        private const val BROADCAST_GUARD_CHANGED = "pl.majsterradio.VOICE_GUARD_CHANGED"

        fun noteBackgroundWakeRejected() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastRejectionElapsedMs > 45_000L) {
                consecutiveRejectedWakes = 1
            } else {
                consecutiveRejectedWakes = (consecutiveRejectedWakes + 1).coerceAtMost(8)
            }
            lastRejectionElapsedMs = now
        }

        fun resetRejectedWakes() {
            consecutiveRejectedWakes = 0
        }

        fun getSensitivity(context: Context): Int {
            if (!sensitivityLoaded) {
                val saved = context.applicationContext
                    .getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE)
                    .getInt(KEY_GUARD_SENSITIVITY, 3)
                    .coerceIn(1, 5)
                guardSensitivity = saved
                sensitivityLoaded = true
            }
            return guardSensitivity
        }

        fun setSensitivity(context: Context, level: Int): Int {
            val clamped = level.coerceIn(1, 5)
            guardSensitivity = clamped
            sensitivityLoaded = true
            consecutiveRejectedWakes = 0
            val app = context.applicationContext
            app.getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_GUARD_SENSITIVITY, clamped)
                .apply()
            if (guardEnabled) {
                val voiceTag = if (JoiVoiceIdManager.isVoiceIdRestricted(app)) " • TWÓJ GŁOS" else ""
                RadioCommander.guardStatusText = "AKTYWNY (CZUŁOŚĆ $clamped/5$voiceTag)"
            }
            runCatching { app.sendBroadcast(Intent(BROADCAST_GUARD_CHANGED).setPackage(app.packageName)) }
            RadioCommander.notifyUiState(app)
            return clamped
        }

        fun getSensitivityShortTitle(level: Int = guardSensitivity): String = when (level.coerceIn(1, 5)) {
            1 -> "Bardzo niska"
            2 -> "Niska"
            3 -> "Standardowa"
            4 -> "Wysoka"
            else -> "Maksymalna"
        }

        fun getSensitivityDescription(level: Int = guardSensitivity): String = when (level.coerceIn(1, 5)) {
            1 -> "Poziom 1/5 (Bardzo niska) — Remont, warsztat, stuknięcia narzędzi i głośne auto. Maksymalny filtr uderzeń."
            2 -> "Poziom 2/5 (Niska) — Jazda miejska i telewizor w tle. Odporność na hałas otoczenia."
            3 -> "Poziom 3/5 (Standardowa) — Zbalansowany próg nasłuchu z filtrem stuknięć i weryfikacją VoiceID."
            4 -> "Poziom 4/5 (Wysoka) — Dom lub biuro. Wyłapuje spokojny głos z większej odległości."
            else -> "Poziom 5/5 (Maksymalna) — Cichy pokój lub noc. Reaguje nawet na ciche zawołanie „Joi”."
        }

        fun getWakeRmsDbThreshold(level: Int = guardSensitivity): Float = when (level.coerceIn(1, 5)) {
            1 -> 6.8f
            2 -> 5.6f
            3 -> 4.5f
            4 -> 3.3f
            else -> 2.4f
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var workerThread: Thread? = null
    @Volatile private var running = false

    override fun onCreate() {
        super.onCreate()
        RadioCommander.init(this)
        getSensitivity(this)
        val chId = "k2049_guard_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(chId, "Czuwanie Głosowe Joi K-2049", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notif: Notification = NotificationCompat.Builder(this, chId)
            .setContentTitle("K-2049 • Joi czuwa w tle")
            .setContentText("Powiedz „Joi” lub kliknij 2× w słuchawkę / Vol±")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(2049, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(2049, notif)
        }

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajsterRadio::JoiGuardLock").apply {
            acquire(10 * 60 * 60 * 1000L)
        }

        running = true
        guardEnabled = true
        syncGuardPrefsAndBroadcast(true)
        val voiceBadge = if (JoiVoiceIdManager.isVoiceIdRestricted(this)) " • VOICE-ID" else ""
        updateGuardUi("AKTYWNY (CZUŁOŚĆ $guardSensitivity/5$voiceBadge) • POWIEDZ „JOI”")
        startStandbyLoop()
    }

    private fun syncGuardPrefsAndBroadcast(active: Boolean) {
        getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE).edit().putBoolean("voice_guard_active", active).apply()
        runCatching { sendBroadcast(Intent(BROADCAST_GUARD_CHANGED).setPackage(packageName)) }
    }

    private fun updateGuardUi(txt: String) {
        Handler(Looper.getMainLooper()).post {
            RadioCommander.guardStatusText = txt
            RadioCommander.onStateChanged?.invoke()
        }
    }

    /**
     * Pętla czuwania z:
     * 1) Trójstopniowym filtrem stuknięć narzędzi (Crest Factor + holdoff echa + ZCR),
     * 2) Buforem pierścieniowym PCM (1,2 s) i natychmiastową weryfikacją profilu głosu właściciela
     *    (`JoiVoiceIdManager.matchesOwnerVoice`) przed dotknięciem SpeechRecognizera,
     * 3) Samoczynną adaptacją progu do telewizora w tle.
     */
    private fun startStandbyLoop() {
        workerThread = Thread {
            val sr = 16000
            val frameSamples = 512
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
            val frame = ShortArray(frameSamples)

            // Bufor kołowy ostatnich ~1,28 s audio (20 480 próbek) pod weryfikację barwy i wysokości głosu właściciela
            val ringCapacity = 20480
            val pcmRing = ShortArray(ringCapacity)
            var ringWritePos = 0
            var ringFilled = 0
            val linearVoiceBuf = ShortArray(ringCapacity)

            var rollingFloor = 0.018f
            var activeSessionObservedSinceMs = 0L

            while (running && !Thread.currentThread().isInterrupted) {
                if (JoiVoiceIdManager.isEnrollingNow) {
                    try { Thread.sleep(220) } catch (_: InterruptedException) { break }
                    continue
                }

                if (JoiAssistant.isSessionActive) {
                    val now = SystemClock.elapsedRealtime()
                    if (activeSessionObservedSinceMs == 0L) {
                        activeSessionObservedSinceMs = now
                    } else if (now - activeSessionObservedSinceMs > 20_000L) {
                        JoiAssistant.cancelActiveSession(applicationContext)
                        activeSessionObservedSinceMs = 0L
                    }
                    try { Thread.sleep(160) } catch (_: InterruptedException) { break }
                    continue
                }
                activeSessionObservedSinceMs = 0L

                val rec: AudioRecord? = try {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sr,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2
                    ).takeIf { it.state == AudioRecord.STATE_INITIALIZED } ?: AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sr,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2
                    )
                } catch (_: Throwable) {
                    updateGuardUi("BRAK UPRAWNIEŃ MIKROFONU")
                    return@Thread
                }

                if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { rec?.release() }
                    try { Thread.sleep(650) } catch (_: InterruptedException) { break }
                    continue
                }

                val headsetActive = RadioCommander.isExternalHeadsetOutputConnected(applicationContext)
                val aec = if (!headsetActive) {
                    runCatching { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
                } else null
                val ns = runCatching { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null }.getOrNull()

                var triggeredWake = false
                try {
                    rec.startRecording()
                    val voiceTag = if (JoiVoiceIdManager.isVoiceIdRestricted(applicationContext)) " • TWÓJ GŁOS" else ""
                    updateGuardUi("AKTYWNY (CZUŁOŚĆ $guardSensitivity/5$voiceTag) • POWIEDZ „JOI”")
                    var speechFrames = 0
                    var impactHoldoffFrames = 0
                    var voiceMismatchCooldownFrames = 0
                    var prevRms = rollingFloor
                    ringWritePos = 0
                    ringFilled = 0

                    while (running && !Thread.currentThread().isInterrupted && !JoiAssistant.isSessionActive && !JoiVoiceIdManager.isEnrollingNow) {
                        val n = rec.read(frame, 0, frameSamples)
                        if (n <= 0) continue

                        // Zapis do bufora pierścieniowego pod analizę VoiceID
                        for (i in 0 until n) {
                            pcmRing[ringWritePos] = frame[i]
                            ringWritePos = (ringWritePos + 1) % ringCapacity
                        }
                        ringFilled = min(ringCapacity, ringFilled + n)

                        var sumSq = 0.0
                        var peakAbs = 0
                        var zeroCrossings = 0
                        var prevSample = frame[0].toInt()
                        for (i in 0 until n) {
                            val s = frame[i].toInt()
                            val absS = abs(s)
                            if (absS > peakAbs) peakAbs = absS
                            if ((s >= 0 && prevSample < 0) || (s < 0 && prevSample >= 0)) zeroCrossings++
                            prevSample = s
                            val v = s / 32768.0
                            sumSq += v * v
                        }

                        val rms = sqrt(sumSq / n).toFloat()
                        val peakNorm = (peakAbs / 32768f).coerceAtLeast(0.0001f)
                        val crestFactor = peakNorm / rms.coerceAtLeast(0.0005f)
                        val zcrRatio = zeroCrossings.toFloat() / n.toFloat()

                        val sens = guardSensitivity.coerceIn(1, 5)
                        val tvPenaltyBoost = if (SystemClock.elapsedRealtime() - lastRejectionElapsedMs < 40_000L) {
                            1.0f + (consecutiveRejectedWakes * 0.20f)
                        } else 1.0f

                        val floorMult = when (sens) {
                            1 -> 4.30f; 2 -> 3.55f; 3 -> 2.85f; 4 -> 2.15f; else -> 1.65f
                        } * tvPenaltyBoost

                        val minThresh = when (sens) {
                            1 -> 0.068f; 2 -> 0.048f; 3 -> 0.032f; 4 -> 0.020f; else -> 0.013f
                        }
                        val maxThresh = when (sens) {
                            1 -> 0.175f; 2 -> 0.145f; 3 -> 0.115f; 4 -> 0.088f; else -> 0.070f
                        }

                        // Zbieramy nieco dłuższe okno (~0,35-0,48 s), by złapać pełną samogłoskę pod VoiceID
                        val voiceRestricted = JoiVoiceIdManager.isVoiceIdRestricted(applicationContext)
                        val baseRequiredFrames = when (sens) {
                            1 -> 9; 2 -> 8; 3 -> 7; 4 -> 6; else -> 5
                        }
                        val requiredFrames = if (voiceRestricted) max(baseRequiredFrames, 9) else baseRequiredFrames

                        val maxVoiceCrest = when (sens) {
                            1 -> 3.95f; 2 -> 4.25f; 3 -> 4.60f; else -> 5.10f
                        }

                        val triggerThreshold = (rollingFloor * floorMult).coerceIn(minThresh, maxThresh)

                        // Filtr 1: Odrzucanie stuknięć narzędzi i ich pogłosu
                        val suddenSpike = rms > max(triggerThreshold * 1.4f, prevRms * 4.2f) && (crestFactor > maxVoiceCrest || zcrRatio > 0.28f)
                        val sharpTransient = rms > triggerThreshold && crestFactor > (maxVoiceCrest + 0.65f)
                        if (suddenSpike || sharpTransient) {
                            impactHoldoffFrames = if (sens <= 2) 14 else 10
                            speechFrames = 0
                            prevRms = rms
                            continue
                        }

                        if (impactHoldoffFrames > 0) {
                            impactHoldoffFrames--
                            speechFrames = 0
                            prevRms = rms
                            continue
                        }

                        if (voiceMismatchCooldownFrames > 0) {
                            voiceMismatchCooldownFrames--
                            rollingFloor = (rollingFloor * 0.94f + rms * 0.06f).coerceIn(0.010f, 0.095f)
                            prevRms = rms
                            continue
                        }

                        // Filtr 2: Pasmo samogłoskowe + weryfikacja VoiceID właściciela
                        val isPlausibleVowelBand = zcrRatio in 0.020f..0.25f && crestFactor <= maxVoiceCrest

                        if (rms > triggerThreshold && isPlausibleVowelBand) {
                            speechFrames++
                            if (speechFrames >= requiredFrames) {
                                // Rozwijamy bufor kołowy do liniowej tablicy PCM
                                val winLen = ringFilled
                                val startIdx = if (ringFilled == ringCapacity) ringWritePos else 0
                                for (k in 0 until winLen) {
                                    linearVoiceBuf[k] = pcmRing[(startIdx + k) % ringCapacity]
                                }

                                val ownerMatch = JoiVoiceIdManager.matchesOwnerVoice(
                                    context = applicationContext,
                                    pcmWindow = linearVoiceBuf,
                                    length = winLen,
                                    sensitivityLevel = sens
                                )

                                if (!ownerMatch) {
                                    // Obcy głos (np. telewizor / radio w tle) — odrzucamy na miejscu bez przyciszania muzyki!
                                    speechFrames = 0
                                    voiceMismatchCooldownFrames = 24 // ~760 ms wyciszenia dla tego zdania z TV
                                    rollingFloor = (rollingFloor * 0.90f + rms * 0.10f).coerceIn(0.012f, 0.095f)
                                    prevRms = rms
                                    continue
                                }

                                // Zapisujemy próbkę do ewentualnego douczenia profilu w Trybie Nauki
                                JoiLearningStore.lastTriggeredAudioPcm = linearVoiceBuf.copyOf(winLen)
                                JoiLearningStore.lastTriggeredAudioLen = winLen
                                triggeredWake = true
                                break
                            }
                        } else {
                            speechFrames = (speechFrames - 2).coerceAtLeast(0)
                            if (rms < triggerThreshold * 1.25f) {
                                rollingFloor = (rollingFloor * 0.95f + rms * 0.05f).coerceIn(0.008f, 0.090f)
                            }
                        }
                        prevRms = rms
                    }
                    runCatching { rec.stop() }
                } catch (_: Throwable) {
                } finally {
                    runCatching { aec?.release() }
                    runCatching { ns?.release() }
                    runCatching { rec.release() }
                }

                if (triggeredWake && running && !JoiAssistant.isSessionActive && !JoiVoiceIdManager.isEnrollingNow) {
                    RadioCommander.forceNormalBluetoothAudioMode(applicationContext)
                    JoiAssistant.onBackgroundWakeDetected(applicationContext)
                    try { Thread.sleep(450) } catch (_: InterruptedException) { break }
                    while (running && JoiAssistant.isSessionActive) {
                        val now = SystemClock.elapsedRealtime()
                        if (activeSessionObservedSinceMs == 0L) activeSessionObservedSinceMs = now
                        if (now - activeSessionObservedSinceMs > 20_000L) {
                            JoiAssistant.cancelActiveSession(applicationContext)
                            activeSessionObservedSinceMs = 0L
                            break
                        }
                        try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                    }
                    activeSessionObservedSinceMs = 0L

                    val postCooldownMs = if (consecutiveRejectedWakes >= 2) {
                        (1400L + consecutiveRejectedWakes * 600L).coerceAtMost(4800L)
                    } else 420L
                    try { Thread.sleep(postCooldownMs) } catch (_: InterruptedException) { break }
                }
            }
        }.apply { start() }
    }

    override fun onDestroy() {
        running = false
        guardEnabled = false
        syncGuardPrefsAndBroadcast(false)
        RadioCommander.guardStatusText = "WYŁ. • DYFUZJA 3D"
        workerThread?.interrupt()
        RadioCommander.setAudioDucked(false)
        RadioCommander.onStateChanged?.invoke()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
