package pl.majsterradio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sin

/**
 * Kontroler sesji głosowych JOI 4.0 (100% lokalny, zero zewnętrznych API):
 * - Słuchawki: wywołanie odtwarza wyłącznie syntetyczny akord (bez mówionego „Tak, słucham?”),
 *   a po rozpoznaniu komendy pilnuje pełnego powrotu profilu Bluetooth A2DP, aby potwierdzenie
 *   głosowe zawsze szło do słuchawek (nigdy na głośnik telefonu).
 * - Smartfon: pierwsze wywołanie po starcie aplikacji odtwarza oryginalny dźwięk startup MP3
 *   (z res/raw/joi_startup.mp3 lub assets/), a każde kolejne — syntetyczny akord.
 * - Samochód (Android Auto): każde wywołanie w trasie odtwarza syntetyczny akord.
 */
object JoiAssistant {

    private enum class ListenMode {
        IDLE,
        WAKE_VERIFY,
        ACTIVE_COMMAND,
        DIALOG_FOLLOW_UP
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var appCtx: Context? = null
    private var recognizer: SpeechRecognizer? = null
    private var startupMp3Player: MediaPlayer? = null
    private var activeAudioFocusReq: AudioFocusRequest? = null

    @Volatile private var listenMode: ListenMode = ListenMode.IDLE
    @Volatile private var currentSessionRoute: JoiAudioRoute = JoiAudioRoute.UNKNOWN

    /**
     * Pamięta w ramach bieżącego uruchomienia aplikacji, czy na smartfonie odegrano już
     * oryginalny motyw MP3 z filmu (1. uruchomienie = MP3, każde następne = syntetyczny akord).
     */
    @Volatile private var hasPlayedSmartphoneStartupMp3: Boolean = false

    @Volatile var isSessionActive: Boolean = false
        private set

    @Volatile var isListening: Boolean = false
        private set

    @Volatile var isSpeaking: Boolean = false
        private set

    @Volatile var lastTranscript: String = ""
        private set

    var onStateChanged: (() -> Unit)? = null
    var onTranscriptChanged: ((String) -> Unit)? = null
    var onVisualizerLevel: ((Float, Boolean) -> Unit)? = null
    var onAutoCloseDrawerRequested: (() -> Unit)? = null

    @Volatile private var resumeMediaAfterSession: Boolean = false
    @Volatile private var commandStartedNewPlayback: Boolean = false
    @Volatile private var autoCloseDrawerAfterTurn: Boolean = true
    @Volatile private var sessionToken: Long = 0L
    @Volatile private var peakRmsDbInTurn: Float = -10f
    @Volatile private var wakeConfirmedInPartial: Boolean = false
    @Volatile private var btHeadsetMicRouted: Boolean = false
    @Volatile private var wasBtMicUsedInCurrentTurn: Boolean = false
    @Volatile private var lastBtScoClosedElapsedMs: Long = 0L

    private var sessionWatchdogJob: Job? = null
    private var speechFallbackJob: Job? = null
    private var startupAnimJob: Job? = null
    private var pendingAfterSpeechAction: (() -> Unit)? = null

    private val wakeTriggerStems = listOf(
        "joi", "dzoj", "dzoi", "joy", "joie", "joja", "joji",
        "dzoja", "jola", "joli", "halo joi", "hej joi", "ok joi", "okej joi"
    )

    private val directCommandPrefixes = listOf(
        "wlacz radio ", "wlacz podcast ", "wlacz stacje ",
        "pusc radio ", "odpal radio ", "nastepna stacja",
        "poprzednia stacja", "nastepny odcinek", "poprzedni odcinek", "zapamietaj "
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appCtx = app
        JoiNluRouter.init(app)
        JoiVoiceEngine.init(app)
    }

    private fun isVoiceOutputAvailable(): Boolean =
        !RadioCommander.ttsMuted && JoiVoiceEngine.isReady

    private fun notifyJoiState(ctx: Context? = appCtx) {
        mainHandler.post { onStateChanged?.invoke() }
        RadioCommander.notifyUiState(ctx)
    }

    private fun updateTranscript(text: String) {
        val clean = text.trim()
        lastTranscript = clean
        mainHandler.post {
            onTranscriptChanged?.invoke(clean)
            onStateChanged?.invoke()
        }
    }

    private fun emitVisualizer(level: Float, speaking: Boolean) {
        val clamped = level.coerceIn(0f, 1f)
        mainHandler.post { onVisualizerLevel?.invoke(clamped, speaking) }
    }

    private fun resolveAudioRouteSnapshot(ctx: Context, fromBackgroundGuard: Boolean): JoiAudioRoute {
        return when {
            MajsterCarCoPilotEngine.isCarSessionConnected || RadioCommander.isCarUiMode(ctx) ->
                JoiAudioRoute.ANDROID_AUTO
            isAnyHeadsetConnected(ctx) -> JoiAudioRoute.BT_HEADSET_MIC
            fromBackgroundGuard -> JoiAudioRoute.VOICE_GUARD_BG
            else -> JoiAudioRoute.PHONE_MIC
        }
    }

    private fun isAnyHeadsetConnected(ctx: Context): Boolean =
        JoiHeadsetDetector.isHeadsetWithMicConnected(ctx) || RadioCommander.isExternalHeadsetOutputConnected(ctx)

    /**
     * Sprawdza, czy podłączone są bezprzewodowe słuchawki Bluetooth posiadające mikrofon.
     */
    private fun isBluetoothHeadsetWithMicActive(ctx: Context): Boolean {
        if (MajsterCarCoPilotEngine.isCarSessionConnected || RadioCommander.isCarUiMode(ctx)) return false
        if (!JoiHeadsetDetector.isHeadsetWithMicConnected(ctx)) return false
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).any { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Sprawdza, czy profil wyjściowy Bluetooth stereo (A2DP / BLE) jest już z powrotem widoczny i gotowy.
     */
    private fun isBluetoothMediaOutputReady(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
            @Suppress("DEPRECATION")
            if (am.mode != AudioManager.MODE_NORMAL || am.isBluetoothScoOn) return false
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
            }
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * Aktywuje mikrofon w słuchawkach Bluetooth (HFP/SCO lub BLE) wyłącznie na czas słuchania komendy.
     */
    private fun activateBluetoothHeadsetMicForCommand(ctx: Context): Boolean {
        if (!isBluetoothHeadsetWithMicActive(ctx)) return false
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            var routed = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btCommDev = am.availableCommunicationDevices.firstOrNull { dev ->
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }
                if (btCommDev != null) {
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    routed = runCatching { am.setCommunicationDevice(btCommDev) }.getOrDefault(false)
                }
            }
            if (!routed) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                runCatching {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                    routed = true
                }
            }
            btHeadsetMicRouted = routed
            if (routed) {
                wasBtMicUsedInCurrentTurn = true
                currentSessionRoute = JoiAudioRoute.BT_HEADSET_MIC
            }
            routed
        } catch (_: Throwable) {
            btHeadsetMicRouted = false
            false
        }
    }

    /**
     * Zamyka kanał mikrofonu Bluetooth HFP/SCO i wymusza powrót na profil muzyczny A2DP (MODE_NORMAL).
     */
    private fun ensureNormalMediaAudioMode(ctx: Context) {
        val wasBtMicActive = btHeadsetMicRouted
        btHeadsetMicRouted = false
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val hadScoOrComm = am.mode != AudioManager.MODE_NORMAL ||
                @Suppress("DEPRECATION") am.isBluetoothScoOn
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
            if (am.mode != AudioManager.MODE_NORMAL) {
                am.mode = AudioManager.MODE_NORMAL
            }
            if (wasBtMicActive || hadScoOrComm) {
                lastBtScoClosedElapsedMs = SystemClock.elapsedRealtime()
            }
        }
        RadioCommander.forceNormalBluetoothAudioMode(ctx)
    }

    /**
     * Czeka na pełne przełączenie słuchawek Bluetooth z trybu rozmowy (SCO) na stereo A2DP,
     * aby zmiana głośności oraz odpowiedź głosowa Joi NIGDY nie uciekły na głośnik telefonu.
     */
    private suspend fun awaitBluetoothA2dpReadyIfNeeded(ctx: Context) {
        ensureNormalMediaAudioMode(ctx)
        val btConnected = isBluetoothHeadsetWithMicActive(ctx) ||
            RadioCommander.findConnectedBluetoothAudioOutput(ctx) != null
        if (!wasBtMicUsedInCurrentTurn && !btConnected) {
            delay(80L)
            return
        }

        val sinceClose = SystemClock.elapsedRealtime() - lastBtScoClosedElapsedMs
        val minSettleMs = 760L
        if (sinceClose in 0L until minSettleMs) {
            delay((minSettleMs - sinceClose).coerceIn(180L, 760L))
        }

        var waitedExtra = 0L
        while (!isBluetoothMediaOutputReady(ctx) && waitedExtra < 560L) {
            ensureNormalMediaAudioMode(ctx)
            delay(80L)
            waitedExtra += 80L
        }
    }

    private fun computeRequiredA2dpSettleDelayMs(ctx: Context): Long {
        val sinceScoClose = SystemClock.elapsedRealtime() - lastBtScoClosedElapsedMs
        val btPresent = wasBtMicUsedInCurrentTurn || isBluetoothHeadsetWithMicActive(ctx) ||
            RadioCommander.findConnectedBluetoothAudioOutput(ctx) != null
        return if (btPresent && sinceScoClose in 0L..920L) {
            (860L - sinceScoClose).coerceIn(220L, 840L)
        } else {
            90L
        }
    }

    // =========================================================================
    // DŹWIĘK STARTOWY MP3 (1x SMARTFON) vs SYNTETYCZNY AKORD (SŁUCHAWKI / KOLEJNE)
    // =========================================================================

    private fun stopStartupMp3IfPlaying() {
        startupAnimJob?.cancel()
        startupAnimJob = null
        val mp = startupMp3Player ?: return
        startupMp3Player = null
        runCatching {
            if (mp.isPlaying) mp.stop()
            mp.release()
        }
    }

    /**
     * Odtwarza właściwy sygnał otwarcia Joi zgodnie z trasą audio:
     * - Słuchawki lub Android Auto w trasie -> zawsze syntetyczny akord Emanatora.
     * - Smartfon -> za pierwszym razem po włączeniu aplikacji oryginalny plik MP3
     *   (szuka w res/raw/joi_startup oraz w assets/), a za każdym kolejnym razem syntetyczny akord.
     */
    private fun playPromptForCurrentSessionAndContinue(
        ctx: Context,
        token: Long,
        onPromptFinished: () -> Unit
    ) {
        val inCar = MajsterCarCoPilotEngine.isCarSessionConnected || RadioCommander.isCarUiMode(ctx)
        val onHeadset = isAnyHeadsetConnected(ctx)

        if (!inCar && !onHeadset && !hasPlayedSmartphoneStartupMp3) {
            hasPlayedSmartphoneStartupMp3 = true
            val startedMp3 = tryPlayOriginalStartupMp3(ctx, token, onPromptFinished)
            if (startedMp3) return
        }

        JoiVoiceEngine.playEmanatorChime()
        mainHandler.postDelayed({
            if (sessionToken == token && isSessionActive) {
                onPromptFinished()
            }
        }, 460L)
    }

    /**
     * Szuka oryginalnego pliku MP3 w `res/raw/joi_startup` albo w `assets/`
     * (obsługuje też oryginalną nazwę `joi-notification-sound-100674.mp3` bez konieczności zmiany nazwy!).
     */
    private fun tryPlayOriginalStartupMp3(
        ctx: Context,
        token: Long,
        onDone: () -> Unit
    ): Boolean {
        stopStartupMp3IfPlaying()
        return try {
            val app = ctx.applicationContext
            val rawId = app.resources.getIdentifier("joi_startup", "raw", app.packageName)

            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )

            var loaded = false
            if (rawId != 0) {
                app.resources.openRawResourceFd(rawId)?.use { afd ->
                    mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    loaded = true
                }
            }

            if (!loaded) {
                val assetCandidates = buildList {
                    add("joi-notification-sound-100674.mp3")
                    add("joi_startup.mp3")
                    runCatching {
                        app.assets.list("")?.filter {
                            it.endsWith(".mp3", ignoreCase = true) && it.contains("joi", ignoreCase = true)
                        }?.let { addAll(it) }
                    }
                }.distinct()

                for (assetName in assetCandidates) {
                    val opened = runCatching {
                        app.assets.openFd(assetName).use { afd ->
                            mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                            true
                        }
                    }.getOrDefault(false)
                    if (opened) {
                        loaded = true
                        break
                    }
                }
            }

            if (!loaded) {
                mp.release()
                return false
            }

            startupMp3Player = mp
            armWatchdog(app, token, 17_000L)

            val finishOnce = {
                if (startupMp3Player === mp) {
                    startupMp3Player = null
                    startupAnimJob?.cancel()
                    runCatching { mp.release() }
                    mainHandler.post {
                        if (sessionToken == token && isSessionActive) onDone()
                    }
                }
            }

            mp.setOnCompletionListener { finishOnce() }
            mp.setOnErrorListener { _, _, _ ->
                finishOnce()
                true
            }
            mp.prepare()
            mp.start()

            startupAnimJob = scope.launch {
                var tick = 0
                while (startupMp3Player === mp && isSessionActive && sessionToken == token) {
                    val lvl = (0.24f + 0.45f * abs(sin(tick * 0.42)).toFloat()).coerceIn(0.15f, 0.85f)
                    emitVisualizer(lvl, true)
                    tick++
                    delay(60L)
                }
            }
            true
        } catch (_: Throwable) {
            stopStartupMp3IfPlaying()
            false
        }
    }

    private fun requestTransientTtsAudioFocus(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                val req = activeAudioFocusReq ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener {}
                    .build()
                    .also { activeAudioFocusReq = it }
                am.requestAudioFocus(req)
            }
        }
    }

    private fun abandonTransientTtsAudioFocus(ctx: Context?) {
        if (ctx == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = activeAudioFocusReq ?: return
            runCatching {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.abandonAudioFocusRequest(req)
            }
        }
    }

    // =========================================================================
    // PUNKTY WEJŚCIA (SMARTFON / 1× KLIK SŁUCHAWKI / ANDROID AUTO / TŁO)
    // =========================================================================

    fun startManualListen() {
        val ctx = appCtx ?: RadioCommander.appContext ?: return
        startManualListen(ctx, true)
    }

    fun startManualListen(autoCloseOnCommand: Boolean) {
        val ctx = appCtx ?: RadioCommander.appContext ?: return
        startManualListen(ctx, autoCloseOnCommand)
    }

    fun startManualListen(context: Context) {
        startManualListen(context, true)
    }

    fun startManualListen(context: Context, autoCloseOnCommand: Boolean) {
        val app = context.applicationContext
        init(app)
        mainHandler.post {
            if (isSessionActive && (listenMode == ListenMode.ACTIVE_COMMAND || listenMode == ListenMode.DIALOG_FOLLOW_UP || isSpeaking)) {
                cancelActiveSession(app)
                return@post
            }
            autoCloseDrawerAfterTurn = autoCloseOnCommand && !JoiLearningStore.isLearningModeEnabled(app)
            currentSessionRoute = resolveAudioRouteSnapshot(app, fromBackgroundGuard = false)
            beginSessionInternal(
                ctx = app,
                mode = ListenMode.ACTIVE_COMMAND,
                playPromptTone = true,
                vibrateFeedback = false
            )
        }
    }

    fun startActiveListen(context: Context) {
        startManualListen(context, true)
    }

    /**
     * Wywołanie Joi przez 1× klik słuchawki z mikrofonem:
     * - Odtwarza WYŁĄCZNIE krótki syntetyczny akord (bez mówionego „Tak, słucham?”),
     * - Otwiera mikrofon słuchawek, a po wykonaniu komendy potwierdza głosem w słuchawkach.
     * Ponowny 1× klik w trakcie sesji natychmiast ją anuluje.
     */
    fun startVolumeHoldListen(context: Context) {
        val app = context.applicationContext
        init(app)
        mainHandler.post {
            if (isSessionActive || isListening || isSpeaking) {
                vibrateShort(app, 35L)
                cancelActiveSession(app)
                return@post
            }
            autoCloseDrawerAfterTurn = !JoiLearningStore.isLearningModeEnabled(app)
            currentSessionRoute = resolveAudioRouteSnapshot(app, fromBackgroundGuard = false)
            beginSessionInternal(
                ctx = app,
                mode = ListenMode.ACTIVE_COMMAND,
                playPromptTone = true,
                vibrateFeedback = true
            )
        }
    }

    fun triggerHeadsetTouchListen(context: Context) {
        startVolumeHoldListen(context.applicationContext)
    }

    fun onBackgroundWakeDetected(context: Context) {
        val app = context.applicationContext
        init(app)
        mainHandler.post {
            if (isSessionActive || !VoiceGuardService.guardEnabled) return@post
            autoCloseDrawerAfterTurn = false
            currentSessionRoute = JoiAudioRoute.VOICE_GUARD_BG
            beginSessionInternal(
                ctx = app,
                mode = ListenMode.WAKE_VERIFY,
                playPromptTone = false,
                vibrateFeedback = false
            )
        }
    }

    fun handleTextCommand(context: Context, rawText: String) {
        val app = context.applicationContext
        init(app)
        val trimmed = rawText.trim()
        if (trimmed.isBlank()) return
        updateTranscript("Ty: „$trimmed”")
        scope.launch {
            ensureNormalMediaAudioMode(app)
            commandStartedNewPlayback = false
            val outcome = JoiNluRouter.parseAndExecute(app, trimmed, allowLearnedLookup = true)
            if (outcome.startedNewMedia) commandStartedNewPlayback = true

            JoiLearningStore.recordTurnForFeedback(
                context = app,
                heardRaw = trimmed,
                executedCommand = outcome.executedActionSummary,
                joiReply = outcome.spokenReply
            )
            JoiLearningLogger.logSession(
                context = app,
                allSttCandidates = listOf(trimmed),
                audioRoute = JoiAudioRoute.PHONE_MIC,
                playerContext = outcome.stateSnapshotBeforeJson,
                matchedIntent = outcome.matchedIntent.name,
                nluDiagnostic = outcome.nluDiagnosticJson,
                joiReply = outcome.spokenReply,
                executedAction = outcome.executedActionSummary
            )

            if (outcome.spokenReply.isNotBlank()) {
                updateTranscript(outcome.spokenReply)
                RadioCommander.updateStatus(outcome.spokenReply)
            }
            if (outcome.spokenReply.isNotBlank() && isVoiceOutputAvailable()) {
                speakInternal(app, outcome.spokenReply, openFollowUpMicAfter = outcome.expectFollowUpAnswer)
            } else if (outcome.startedNewMedia && !outcome.expectFollowUpAnswer && !JoiLearningStore.isLearningModeEnabled(app)) {
                mainHandler.post { onAutoCloseDrawerRequested?.invoke() }
            }
        }
    }

    fun applyUserCorrectionAndExecute(context: Context, heardRaw: String, correctCommandRaw: String) {
        val app = context.applicationContext
        init(app)
        val cleanTarget = correctCommandRaw.trim()
        if (cleanTarget.isBlank()) return

        JoiLearningStore.saveCorrectionRule(app, heardRaw, cleanTarget)
        JoiLearningLogger.attachUserNoteToLast(
            app,
            "Korekta użytkownika: usłyszano „$heardRaw” -> powinno wykonać: „$cleanTarget”"
        )
        updateTranscript("Nauczono: „$heardRaw” ➔ „$cleanTarget”")

        scope.launch {
            ensureNormalMediaAudioMode(app)
            val outcome = JoiNluRouter.parseAndExecute(app, cleanTarget, allowLearnedLookup = false)
            val fullReply = if (outcome.spokenReply.isNotBlank()) {
                "Zapamiętałam na przyszłość. ${outcome.spokenReply}"
            } else {
                "Zapamiętałam tę komendę na przyszłość."
            }
            updateTranscript(fullReply)
            RadioCommander.updateStatus(fullReply)
            if (isVoiceOutputAvailable()) {
                speakInternal(app, fullReply, openFollowUpMicAfter = outcome.expectFollowUpAnswer)
            }
        }
    }

    fun speak(text: String) {
        val ctx = appCtx ?: RadioCommander.appContext ?: return
        if (!isVoiceOutputAvailable() || text.isBlank()) return
        mainHandler.post {
            updateTranscript(text)
            speakInternal(ctx, text, openFollowUpMicAfter = false)
        }
    }

    fun speak(context: Context?, text: String) {
        if (context != null && appCtx == null) init(context)
        speak(text)
    }

    fun cancelActiveSession(context: Context? = appCtx) {
        val ctx = context?.applicationContext ?: appCtx ?: RadioCommander.appContext
        mainHandler.post {
            sessionToken = SystemClock.elapsedRealtimeNanos()
            sessionWatchdogJob?.cancel()
            speechFallbackJob?.cancel()
            stopStartupMp3IfPlaying()
            pendingAfterSpeechAction = null
            isListening = false
            isSpeaking = false
            emitVisualizer(0f, false)
            JoiVoiceEngine.stopSpeaking()
            destroyRecognizerOnMain()
            if (ctx != null) ensureNormalMediaAudioMode(ctx)
            finishAndRestoreMedia(ctx, forceNoResume = false)
        }
    }

    private fun pauseMediaSafelyForJoi() {
        if (RadioCommander.isPlaying) {
            RadioCommander.pausedForActiveJoi = true
            RadioCommander.player?.pause()
        }
        RadioCommander.setAudioDucked(true)
    }

    private fun beginSessionInternal(
        ctx: Context,
        mode: ListenMode,
        playPromptTone: Boolean,
        vibrateFeedback: Boolean
    ) {
        sessionToken = SystemClock.elapsedRealtimeNanos()
        val myToken = sessionToken
        sessionWatchdogJob?.cancel()
        speechFallbackJob?.cancel()
        stopStartupMp3IfPlaying()
        pendingAfterSpeechAction = null

        JoiVoiceEngine.init(ctx)
        JoiVoiceEngine.stopSpeaking()
        isSpeaking = false
        emitVisualizer(0f, false)
        commandStartedNewPlayback = false
        wakeConfirmedInPartial = false
        wasBtMicUsedInCurrentTurn = false

        val wasPlaying = RadioCommander.isPlaying || RadioCommander.pausedForActiveJoi
        if (!isSessionActive) {
            resumeMediaAfterSession = wasPlaying
        }
        isSessionActive = true
        listenMode = mode
        isListening = false
        peakRmsDbInTurn = -10f

        ensureNormalMediaAudioMode(ctx)

        if (mode == ListenMode.WAKE_VERIFY) {
            mainHandler.postDelayed({
                if (sessionToken != myToken || !isSessionActive) return@postDelayed
                startSpeechRecognizerOnMain(ctx, ListenMode.WAKE_VERIFY, myToken)
            }, 45L)
            armWatchdog(ctx, myToken, 5_600L)
            return
        }

        pauseMediaSafelyForJoi()
        updateTranscript("Słucham — powiedz komendę...")
        RadioCommander.updateStatus("Joi słucha...")
        emitVisualizer(0.14f, false)
        notifyJoiState(ctx)

        if (vibrateFeedback) vibrateShort(ctx, 50L)

        if (playPromptTone) {
            playPromptForCurrentSessionAndContinue(ctx, myToken) {
                launchCommandRecognizerWithOptionalBtMic(
                    ctx = ctx,
                    mode = mode,
                    token = myToken,
                    baseDelayMs = 60L
                )
            }
        } else {
            launchCommandRecognizerWithOptionalBtMic(
                ctx = ctx,
                mode = mode,
                token = myToken,
                baseDelayMs = 60L
            )
        }
    }

    private fun launchCommandRecognizerWithOptionalBtMic(
        ctx: Context,
        mode: ListenMode,
        token: Long,
        baseDelayMs: Long = 120L
    ) {
        val btSwitched = if (mode != ListenMode.WAKE_VERIFY) {
            activateBluetoothHeadsetMicForCommand(ctx)
        } else false

        val settleDelay = if (btSwitched) 440L else baseDelayMs
        armWatchdog(ctx, token, 12_500L)

        mainHandler.postDelayed({
            if (sessionToken != token || !isSessionActive) return@postDelayed
            if (btSwitched) JoiVoiceEngine.playSoftMicOpenPulse()
            startSpeechRecognizerOnMain(ctx, mode, token)
        }, settleDelay)
    }

    private fun startSpeechRecognizerOnMain(ctx: Context, mode: ListenMode, token: Long) {
        destroyRecognizerOnMain()
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            isListening = false
            ensureNormalMediaAudioMode(ctx)
            if (mode != ListenMode.WAKE_VERIFY) {
                val msg = "Brak usługi rozpoznawania mowy Google"
                updateTranscript(msg)
                RadioCommander.updateStatus(msg)
                JoiLearningLogger.logSttError(
                    context = ctx,
                    audioRoute = currentSessionRoute,
                    errorDescription = msg,
                    playerContext = JoiContextSearchEngine.buildJoi4StateSnapshotJson(ctx)
                )
            }
            finishAndRestoreMedia(ctx, forceNoResume = false)
            return
        }

        val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(ctx) }.getOrNull()
        if (sr == null) {
            isListening = false
            ensureNormalMediaAudioMode(ctx)
            finishAndRestoreMedia(ctx, forceNoResume = false)
            return
        }
        recognizer = sr
        isListening = (mode != ListenMode.WAKE_VERIFY)
        if (mode != ListenMode.WAKE_VERIFY) {
            notifyJoiState(ctx)
        }

        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                peakRmsDbInTurn = -10f
                if (mode != ListenMode.WAKE_VERIFY) {
                    isListening = true
                    emitVisualizer(0.12f, false)
                    notifyJoiState(ctx)
                }
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
                if (rmsdB > peakRmsDbInTurn) peakRmsDbInTurn = rmsdB
                if ((mode != ListenMode.WAKE_VERIFY || wakeConfirmedInPartial) && isListening) {
                    val normLvl = ((rmsdB + 2f) / 10f).coerceIn(0.05f, 1.0f)
                    emitVisualizer(normLvl, false)
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                isListening = false
                emitVisualizer(0f, false)
                if (mode != ListenMode.WAKE_VERIFY || wakeConfirmedInPartial) {
                    notifyJoiState(ctx)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (sessionToken != token) return
                val partialList = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val rawPart = partialList.firstOrNull()?.trim().orEmpty()
                if (rawPart.isBlank()) return

                if (mode == ListenMode.WAKE_VERIFY) {
                    val anyWakeMatch = partialList.any { cand ->
                        val n = cand.normalizePl()
                        matchesWakeWord(n) || directCommandPrefixes.any { n.startsWith(it) }
                    }
                    if (anyWakeMatch) {
                        if (!wakeConfirmedInPartial) {
                            wakeConfirmedInPartial = true
                            isListening = true
                            pauseMediaSafelyForJoi()
                            updateTranscript("Słucham...")
                            RadioCommander.updateStatus("Joi słucha...")
                            notifyJoiState(ctx)
                        }
                    } else if (!wakeConfirmedInPartial) {
                        val wordCount = rawPart.normalizePl().split(" ").count { it.length >= 2 }
                        if (wordCount >= 4) {
                            VoiceGuardService.noteBackgroundWakeRejected()
                            destroyRecognizerOnMain()
                            finishAndRestoreMedia(ctx, forceNoResume = false)
                        }
                    }
                } else {
                    updateTranscript("„$rawPart”")
                }
            }

            override fun onResults(results: Bundle?) {
                if (sessionToken != token) return
                isListening = false
                emitVisualizer(0f, false)
                destroyRecognizerOnMain()
                ensureNormalMediaAudioMode(ctx)
                val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                handleRecognitionCandidates(ctx, mode, candidates, token)
            }

            override fun onError(error: Int) {
                if (sessionToken != token) return
                isListening = false
                emitVisualizer(0f, false)
                destroyRecognizerOnMain()
                ensureNormalMediaAudioMode(ctx)
                handleRecognitionError(ctx, mode, error, token)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 6)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
            if (mode == ListenMode.WAKE_VERIFY) {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 780L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 580L)
            } else {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1250L)
            }
        }

        runCatching { sr.startListening(intent) }.onFailure {
            isListening = false
            destroyRecognizerOnMain()
            ensureNormalMediaAudioMode(ctx)
            finishAndRestoreMedia(ctx, forceNoResume = false)
        }
    }

    private fun promptWakeAcknowledgementAndListen(ctx: Context, token: Long) {
        pauseMediaSafelyForJoi()
        listenMode = ListenMode.ACTIVE_COMMAND
        updateTranscript("Słucham...")
        RadioCommander.updateStatus("Joi słucha...")
        vibrateShort(ctx, 45L)
        JoiVoiceEngine.playEmanatorChime()

        val delayMs = computeRequiredA2dpSettleDelayMs(ctx).coerceAtLeast(480L)
        mainHandler.postDelayed({
            if (sessionToken != token || !isSessionActive) return@postDelayed
            ensureNormalMediaAudioMode(ctx)
            launchCommandRecognizerWithOptionalBtMic(ctx, ListenMode.ACTIVE_COMMAND, token, baseDelayMs = 80L)
        }, delayMs)
    }

    private fun handleRecognitionCandidates(
        ctx: Context,
        mode: ListenMode,
        candidates: List<String>,
        token: Long
    ) {
        val nonBlank = candidates.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (nonBlank.isEmpty()) {
            if (mode == ListenMode.WAKE_VERIFY && wakeConfirmedInPartial) {
                promptWakeAcknowledgementAndListen(ctx, token)
            } else {
                finishAndRestoreMedia(ctx, forceNoResume = false)
            }
            return
        }

        if (mode == ListenMode.WAKE_VERIFY) {
            val sens = RadioCommander.getGuardSensitivity(ctx)
            val minWakeRms = VoiceGuardService.getWakeRmsDbThreshold(sens) - 1.2f
            val wakeMatchedList = nonBlank.filter { cand ->
                val norm = cand.normalizePl()
                matchesWakeWord(norm) || directCommandPrefixes.any { norm.startsWith(it) }
            }

            if (wakeMatchedList.isEmpty()) {
                if (wakeConfirmedInPartial) {
                    VoiceGuardService.resetRejectedWakes()
                    promptWakeAcknowledgementAndListen(ctx, token)
                } else {
                    VoiceGuardService.noteBackgroundWakeRejected()
                    finishAndRestoreMedia(ctx, forceNoResume = false)
                }
                return
            }

            if (peakRmsDbInTurn > -9f && peakRmsDbInTurn < minWakeRms && sens <= 2 && !wakeConfirmedInPartial) {
                VoiceGuardService.noteBackgroundWakeRejected()
                finishAndRestoreMedia(ctx, forceNoResume = false)
                return
            }

            VoiceGuardService.resetRejectedWakes()
            val strippedBest = stripWakePrefix(wakeMatchedList.first())
            if (strippedBest.length < 3) {
                promptWakeAcknowledgementAndListen(ctx, token)
                return
            }

            pauseMediaSafelyForJoi()
            executeRecognizedCandidates(ctx, wakeMatchedList + nonBlank, token)
            return
        }

        executeRecognizedCandidates(ctx, nonBlank, token)
    }

    /**
     * Czeka na pełne odzyskanie kanału stereo A2DP (na słuchawkach BT), przekazuje wszystkie
     * hipotezy STT do JoiNluRouter i potwierdza wykonanie komendy głosem w słuchawkach.
     */
    private fun executeRecognizedCandidates(
        ctx: Context,
        rawCandidates: List<String>,
        token: Long
    ) {
        val distinctCandidates = rawCandidates.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val displayPrimary = stripWakePrefix(distinctCandidates.first()).ifBlank { distinctCandidates.first() }

        armWatchdog(ctx, token, 26_000L)
        updateTranscript("„$displayPrimary”")
        RadioCommander.updateStatus("Joi: „$displayPrimary”")

        scope.launch {
            // Kluczowe dla słuchawek BT: najpierw zamykamy SCO i czekamy na stabilne A2DP,
            // dzięki czemu zarówno zmiana głośności jak i głos potwierdzenia trafiają do słuchawek!
            awaitBluetoothA2dpReadyIfNeeded(ctx)
            if (sessionToken != token) return@launch

            val outcome = JoiNluRouter.routeMultiCandidateAndExecute(
                ctx = ctx,
                sttCandidates = distinctCandidates,
                allowLearnedLookup = true
            )
            if (sessionToken != token) return@launch

            if (outcome.startedNewMedia) commandStartedNewPlayback = true
            if (outcome.explicitStopOrPause) {
                resumeMediaAfterSession = false
                RadioCommander.pausedForActiveJoi = false
            }

            if (!outcome.expectFollowUpAnswer) {
                JoiLearningStore.recordTurnForFeedback(
                    context = ctx,
                    heardRaw = displayPrimary,
                    executedCommand = outcome.executedActionSummary,
                    joiReply = outcome.spokenReply
                )
            }

            JoiLearningLogger.logSession(
                context = ctx,
                allSttCandidates = distinctCandidates,
                audioRoute = currentSessionRoute,
                playerContext = outcome.stateSnapshotBeforeJson,
                matchedIntent = outcome.matchedIntent.name,
                nluDiagnostic = outcome.nluDiagnosticJson,
                joiReply = outcome.spokenReply,
                executedAction = outcome.executedActionSummary
            )

            val reply = outcome.spokenReply.trim()
            if (reply.isNotBlank()) {
                updateTranscript(reply)
                RadioCommander.updateStatus(reply)
            }

            if (reply.isNotBlank() && isVoiceOutputAvailable()) {
                if (RadioCommander.isPlaying && outcome.expectFollowUpAnswer) {
                    pauseMediaSafelyForJoi()
                }
                speakInternal(
                    ctx = ctx,
                    text = reply,
                    openFollowUpMicAfter = outcome.expectFollowUpAnswer,
                    followUpMode = ListenMode.DIALOG_FOLLOW_UP
                )
            } else {
                if (outcome.expectFollowUpAnswer) {
                    listenMode = ListenMode.DIALOG_FOLLOW_UP
                    JoiVoiceEngine.playEmanatorChime()
                    launchCommandRecognizerWithOptionalBtMic(ctx, ListenMode.DIALOG_FOLLOW_UP, token, baseDelayMs = 480L)
                } else {
                    if (outcome.startedNewMedia && autoCloseDrawerAfterTurn && !JoiLearningStore.isLearningModeEnabled(ctx)) {
                        mainHandler.post { onAutoCloseDrawerRequested?.invoke() }
                    }
                    finishAndRestoreMedia(ctx, forceNoResume = outcome.explicitStopOrPause)
                }
            }
        }
    }

    private fun handleRecognitionError(ctx: Context, mode: ListenMode, errorCode: Int, token: Long) {
        if (mode == ListenMode.WAKE_VERIFY) {
            if (wakeConfirmedInPartial) {
                promptWakeAcknowledgementAndListen(ctx, token)
            } else {
                finishAndRestoreMedia(ctx, forceNoResume = false)
            }
            return
        }

        if (mode == ListenMode.DIALOG_FOLLOW_UP) {
            JoiNluRouter.clearDialogContext()
        }

        val errName = describeSpeechError(errorCode)
        JoiLearningLogger.logSttError(
            context = ctx,
            audioRoute = currentSessionRoute,
            errorDescription = "$errName (mode=${mode.name}, peakRmsDb=${String.format(Locale.US, "%.1f", peakRmsDbInTurn)})",
            playerContext = JoiContextSearchEngine.buildJoi4StateSnapshotJson(ctx)
        )

        val errReply = "Nie usłyszałam komendy."
        updateTranscript(errReply)
        if (isBluetoothHeadsetWithMicActive(ctx) && isVoiceOutputAvailable()) {
            scope.launch {
                awaitBluetoothA2dpReadyIfNeeded(ctx)
                if (sessionToken == token) {
                    speakInternal(ctx, errReply, openFollowUpMicAfter = false)
                }
            }
        } else {
            finishAndRestoreMedia(ctx, forceNoResume = false)
        }
    }

    private fun describeSpeechError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO (problem z wejściem mikrofonu / BT SCO)"
        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS (brak RECORD_AUDIO)"
        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK (problem z siecią STT)"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH (nie rozpoznano słów)"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT (cisza po otwarciu mikrofonu)"
        else -> "ERROR_CODE_$code"
    }

    private fun speakInternal(
        ctx: Context,
        text: String,
        openFollowUpMicAfter: Boolean,
        followUpMode: ListenMode = ListenMode.DIALOG_FOLLOW_UP
    ) {
        JoiVoiceEngine.init(ctx)
        ensureNormalMediaAudioMode(ctx)
        speechFallbackJob?.cancel()

        val myToken = sessionToken
        if (!isVoiceOutputAvailable()) {
            if (openFollowUpMicAfter && isSessionActive && sessionToken == myToken) {
                listenMode = followUpMode
                JoiVoiceEngine.playEmanatorChime()
                launchCommandRecognizerWithOptionalBtMic(ctx, followUpMode, myToken, baseDelayMs = 460L)
            } else if (isSessionActive) {
                if (commandStartedNewPlayback && autoCloseDrawerAfterTurn && !JoiLearningStore.isLearningModeEnabled(ctx)) {
                    mainHandler.post { onAutoCloseDrawerRequested?.invoke() }
                }
                finishAndRestoreMedia(ctx, forceNoResume = false)
            }
            return
        }

        if (RadioCommander.player?.isPlaying == true) {
            RadioCommander.setAudioDucked(true)
        }
        requestTransientTtsAudioFocus(ctx)

        pendingAfterSpeechAction = {
            abandonTransientTtsAudioFocus(ctx)
            if (openFollowUpMicAfter && isSessionActive && sessionToken == myToken) {
                listenMode = followUpMode
                updateTranscript(
                    if (followUpMode == ListenMode.ACTIVE_COMMAND) "Słucham komendy..."
                    else "Słucham wyboru..."
                )
                launchCommandRecognizerWithOptionalBtMic(ctx, followUpMode, myToken, baseDelayMs = 180L)
            } else if (isSessionActive) {
                if (commandStartedNewPlayback && autoCloseDrawerAfterTurn && !JoiLearningStore.isLearningModeEnabled(ctx)) {
                    mainHandler.post { onAutoCloseDrawerRequested?.invoke() }
                }
                finishAndRestoreMedia(ctx, forceNoResume = false)
            } else {
                RadioCommander.setAudioDucked(false)
                notifyJoiState(ctx)
            }
        }

        val a2dpSettleMs = computeRequiredA2dpSettleDelayMs(ctx)
        val safetyTimeoutMs = (if (openFollowUpMicAfter || text.length > 90) 22_000L else 12_000L) + a2dpSettleMs
        if (isSessionActive) armWatchdog(ctx, myToken, safetyTimeoutMs)

        isSpeaking = true
        emitVisualizer(0.18f, true)
        notifyJoiState(ctx)

        val estSpeakDurationMs = (2_400L + a2dpSettleMs + text.length * 88L).coerceIn(3_200L, 20_000L)
        speechFallbackJob = scope.launch {
            delay(estSpeakDurationMs)
            if (isSpeaking && pendingAfterSpeechAction != null && sessionToken == myToken) {
                JoiVoiceEngine.stopSpeaking()
                onSpeechFinished()
            }
        }

        mainHandler.postDelayed({
            if (sessionToken != myToken && isSessionActive) return@postDelayed
            ensureNormalMediaAudioMode(ctx)
            JoiVoiceEngine.speakJoi(
                context = ctx,
                rawText = text,
                onStarted = {
                    if (sessionToken == myToken || !isSessionActive) {
                        isSpeaking = true
                        notifyJoiState(ctx)
                    }
                },
                onVisualizerRms = { rms ->
                    if (isSpeaking) {
                        emitVisualizer(rms.coerceIn(0.08f, 0.98f), true)
                    }
                },
                onCompleted = {
                    if (sessionToken == myToken || !isSessionActive) {
                        onSpeechFinished()
                    }
                }
            )
        }, a2dpSettleMs)
    }

    private fun onSpeechFinished() {
        speechFallbackJob?.cancel()
        speechFallbackJob = null
        isSpeaking = false
        emitVisualizer(0f, false)
        val action = pendingAfterSpeechAction
        pendingAfterSpeechAction = null
        if (action != null) {
            action.invoke()
        } else {
            abandonTransientTtsAudioFocus(appCtx)
            RadioCommander.setAudioDucked(false)
            notifyJoiState(appCtx)
        }
    }

    private fun finishAndRestoreMedia(ctx: Context?, forceNoResume: Boolean) {
        sessionWatchdogJob?.cancel()
        speechFallbackJob?.cancel()
        stopStartupMp3IfPlaying()
        pendingAfterSpeechAction = null
        val prevMode = listenMode
        val wasWakeConfirmed = wakeConfirmedInPartial
        wakeConfirmedInPartial = false
        wasBtMicUsedInCurrentTurn = false
        isListening = false
        isSpeaking = false
        emitVisualizer(0f, false)
        listenMode = ListenMode.IDLE
        val wasActive = isSessionActive
        isSessionActive = false

        destroyRecognizerOnMain()
        abandonTransientTtsAudioFocus(ctx)
        if (ctx != null) ensureNormalMediaAudioMode(ctx)

        if (RadioCommander.audioDucked) {
            RadioCommander.setAudioDucked(false)
        }

        val silentTvReject = (prevMode == ListenMode.WAKE_VERIFY && !wasWakeConfirmed && !RadioCommander.pausedForActiveJoi)
        if (silentTvReject) {
            resumeMediaAfterSession = false
            commandStartedNewPlayback = false
            return
        }

        val shouldResume = !forceNoResume && !commandStartedNewPlayback &&
            (resumeMediaAfterSession || RadioCommander.pausedForActiveJoi)
        resumeMediaAfterSession = false
        commandStartedNewPlayback = false
        RadioCommander.pausedForActiveJoi = false

        if (shouldResume) {
            val resumeDelay = if (ctx != null) computeRequiredA2dpSettleDelayMs(ctx).coerceAtLeast(220L) else 220L
            mainHandler.postDelayed({
                if (!isSessionActive) {
                    val exo = RadioCommander.player
                    if (exo != null && exo.currentMediaItem != null && !exo.isPlaying) {
                        exo.play()
                    }
                    notifyJoiState(ctx)
                }
            }, resumeDelay)
        } else if (wasActive) {
            notifyJoiState(ctx)
        }
    }

    private fun armWatchdog(ctx: Context, token: Long, timeoutMs: Long) {
        sessionWatchdogJob?.cancel()
        sessionWatchdogJob = scope.launch {
            delay(timeoutMs)
            if (sessionToken == token && isSessionActive) {
                cancelActiveSession(ctx)
            }
        }
    }

    private fun destroyRecognizerOnMain() {
        val sr = recognizer ?: return
        recognizer = null
        runCatching { sr.cancel() }
        runCatching { sr.destroy() }
    }

    private fun matchesWakeWord(normText: String): Boolean {
        if (normText.isBlank()) return false
        val padded = " $normText "
        return wakeTriggerStems.any { w -> padded.contains(" $w ") || normText.startsWith("$w ") || normText == w }
    }

    private fun stripWakePrefix(raw: String): String {
        var working = raw.trim()
        val prefixes = listOf(
            "hej joi", "halo joi", "sluchaj joi", "ok joi", "okej joi",
            "joi", "dzoj", "dzoi", "joy", "joie", "joja", "joji", "jola", "joli"
        )
        val norm = working.normalizePl()
        for (p in prefixes) {
            if (norm == p) return ""
            if (norm.startsWith("$p ")) {
                val dropWords = p.split(" ").size
                val origWords = working.split(Regex("\\s+"))
                if (origWords.size > dropWords) {
                    working = origWords.drop(dropWords).joinToString(" ").trim(',', '.', '!', '?', ' ', '-')
                } else {
                    return ""
                }
                break
            }
        }
        return working.trim()
    }

    private fun vibrateShort(ctx: Context, durationMs: Long) {
        runCatching {
            val vib: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(durationMs)
            }
        }
    }
}
