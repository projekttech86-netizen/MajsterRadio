package pl.majsterradio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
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
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sin

/**
 * Silnik sesji głosowych, routingu Bluetooth (A2DP ⇄ HFP/BLE Mic) oraz syntezatora TTS dla Joi 3.0.
 *
 * Cała analiza intencji i kontekstu została wydzielona do JoiNluRouter, a każda tura
 * (wraz z do 6 hipotezami Google STT, trasą audio i snapshotem stanu odtwarzacza)
 * zapisuje się automatycznie w JoiLearningLogger pod diagnostykę i przyszły trening Joi 4.0.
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
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady: Boolean = false
    private var activeAudioFocusReq: AudioFocusRequest? = null

    @Volatile private var listenMode: ListenMode = ListenMode.IDLE
    @Volatile private var currentSessionRoute: JoiAudioRoute = JoiAudioRoute.UNKNOWN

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
    @Volatile private var lastBtScoClosedElapsedMs: Long = 0L

    private var sessionWatchdogJob: Job? = null
    private var speechFallbackJob: Job? = null
    private var visualizerPulseJob: Job? = null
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
        ensureTtsInitialized(app)
    }

    private fun notifyJoiState(ctx: Context? = appCtx) {
        mainHandler.post {
            onStateChanged?.invoke()
        }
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
        mainHandler.post {
            onVisualizerLevel?.invoke(clamped, speaking)
        }
    }

    private fun startSpeakingVisualizerLoop() {
        visualizerPulseJob?.cancel()
        visualizerPulseJob = scope.launch {
            var tick = 0
            while (isSpeaking) {
                val wave = 0.30f + 0.42f * abs(sin(tick * 0.47)).toFloat() +
                    0.18f * abs(sin(tick * 1.13)).toFloat()
                emitVisualizer(wave.coerceIn(0.15f, 0.95f), true)
                tick++
                delay(55L)
            }
            if (!isListening) emitVisualizer(0f, false)
        }
    }

    private fun stopSpeakingVisualizerLoop() {
        visualizerPulseJob?.cancel()
        visualizerPulseJob = null
        if (!isListening) emitVisualizer(0f, false)
    }

    private fun resolveAudioRouteSnapshot(ctx: Context, fromBackgroundGuard: Boolean): JoiAudioRoute {
        return when {
            RadioCommander.isCarUiMode(ctx) -> JoiAudioRoute.ANDROID_AUTO
            isBluetoothHeadsetWithMicActive(ctx) || JoiHeadsetDetector.isHeadsetWithMicConnected(ctx) ->
                JoiAudioRoute.BT_HEADSET_MIC
            fromBackgroundGuard -> JoiAudioRoute.VOICE_GUARD_BG
            else -> JoiAudioRoute.PHONE_MIC
        }
    }

    /**
     * Sprawdza, czy podłączone są bezprzewodowe słuchawki Bluetooth posiadające mikrofon
     * (z wyłączeniem głośników Bluetooth bez mikrofonu oraz trybu Android Auto).
     */
    private fun isBluetoothHeadsetWithMicActive(ctx: Context): Boolean {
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
     * Aktywuje mikrofon w słuchawkach Bluetooth (HFP/SCO lub BLE Headset) wyłącznie na czas
     * właściwego zbierania komendy głosowej, dzięki czemu telefon może leżeć w kieszeni.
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
            if (routed) currentSessionRoute = JoiAudioRoute.BT_HEADSET_MIC
            routed
        } catch (_: Throwable) {
            btHeadsetMicRouted = false
            false
        }
    }

    /**
     * Zamyka kanał mikrofonu Bluetooth HFP/SCO i przywraca czysty profil muzyczny A2DP (MODE_NORMAL).
     * Zapamiętuje czas zamknięcia SCO, aby syntezator TTS odczekał ~700 ms na powrót A2DP.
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

    private fun computeRequiredA2dpSettleDelayMs(ctx: Context): Long {
        val sinceScoClose = SystemClock.elapsedRealtime() - lastBtScoClosedElapsedMs
        return if (sinceScoClose in 0L..780L && isBluetoothHeadsetWithMicActive(ctx)) {
            (780L - sinceScoClose).coerceIn(220L, 760L)
        } else {
            160L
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

    private fun ensureTtsInitialized(context: Context) {
        if (tts != null) return
        val app = context.applicationContext
        tts = TextToSpeech(app) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts ?: return@TextToSpeech
                val plLocale = Locale.forLanguageTag("pl-PL")
                val res = engine.setLanguage(plLocale)
                ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
                engine.setSpeechRate(1.03f)
                engine.setPitch(1.0f)
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isSpeaking = true
                        mainHandler.post {
                            startSpeakingVisualizerLoop()
                            notifyJoiState(appCtx)
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post { onSpeechFinished() }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post { onSpeechFinished() }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        mainHandler.post { onSpeechFinished() }
                    }
                })
            } else {
                ttsReady = false
            }
        }
    }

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
            val btHeadset = isBluetoothHeadsetWithMicActive(app)
            val speakPrompt = btHeadset && !RadioCommander.ttsMuted && ttsReady
            beginSessionInternal(
                ctx = app,
                mode = ListenMode.ACTIVE_COMMAND,
                playPromptTone = true,
                vibrateFeedback = false,
                speakGreetingFirst = speakPrompt
            )
        }
    }

    fun startActiveListen(context: Context) {
        startManualListen(context, true)
    }

    /**
     * Wywołanie Joi przez 1× klik słuchawki z mikrofonem:
     * 1. Na aktywnym kanale A2DP (stereo) gra sygnał + wyraźne „Tak, słucham?”
     * 2. Po wybrzmieniu powitania przełącza wejście na mikrofon słuchawek BT (SCO/BLE).
     * Gdy Joi już słucha lub mówi, ponowny 1× klik natychmiast anuluje sesję.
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
            val shouldSpeakPrompt = !RadioCommander.ttsMuted && ttsReady
            beginSessionInternal(
                ctx = app,
                mode = ListenMode.ACTIVE_COMMAND,
                playPromptTone = true,
                vibrateFeedback = true,
                speakGreetingFirst = shouldSpeakPrompt
            )
        }
    }

    fun triggerHeadsetTouchListen(context: Context) {
        startVolumeHoldListen(context.applicationContext)
    }

    /**
     * Cicha weryfikacja w tle z VoiceGuardService (po przejściu filtra VoiceID).
     */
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
                vibrateFeedback = false,
                speakGreetingFirst = false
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
            if (outcome.spokenReply.isNotBlank() && !RadioCommander.ttsMuted) {
                speakInternal(app, outcome.spokenReply, openFollowUpMicAfter = outcome.expectFollowUpAnswer)
            } else if (outcome.startedNewMedia && !outcome.expectFollowUpAnswer && !JoiLearningStore.isLearningModeEnabled(app)) {
                mainHandler.post { onAutoCloseDrawerRequested?.invoke() }
            }
        }
    }

    /**
     * Wywoływane z UI Trybu Nauki („✕ Źle — popraw Joi”):
     * Zapisuje regułę korekty na stałe w JoiLearningStore, dopina notatkę w logach i wykonuje komendę.
     */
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
            if (!RadioCommander.ttsMuted && ttsReady) {
                speakInternal(app, fullReply, openFollowUpMicAfter = outcome.expectFollowUpAnswer)
            }
        }
    }

    fun speak(text: String) {
        val ctx = appCtx ?: RadioCommander.appContext ?: return
        if (RadioCommander.ttsMuted || text.isBlank()) return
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
            pendingAfterSpeechAction = null
            isListening = false
            isSpeaking = false
            stopSpeakingVisualizerLoop()
            runCatching { tts?.stop() }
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
        vibrateFeedback: Boolean,
        speakGreetingFirst: Boolean
    ) {
        sessionToken = SystemClock.elapsedRealtimeNanos()
        val myToken = sessionToken
        sessionWatchdogJob?.cancel()
        speechFallbackJob?.cancel()
        pendingAfterSpeechAction = null

        ensureTtsInitialized(ctx)
        runCatching { tts?.stop() }
        isSpeaking = false
        stopSpeakingVisualizerLoop()
        commandStartedNewPlayback = false
        wakeConfirmedInPartial = false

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
        updateTranscript("Tak, słucham — powiedz komendę...")
        RadioCommander.updateStatus("Joi słucha — powiedz komendę...")
        emitVisualizer(0.12f, false)
        notifyJoiState(ctx)

        if (vibrateFeedback) vibrateShort(ctx, 55L)
        if (playPromptTone) playDoubleReadyBeep()

        if (speakGreetingFirst && !RadioCommander.ttsMuted && ttsReady) {
            mainHandler.postDelayed({
                if (sessionToken != myToken || !isSessionActive) return@postDelayed
                speakInternal(
                    ctx = ctx,
                    text = "Tak, słucham?",
                    openFollowUpMicAfter = true,
                    followUpMode = ListenMode.ACTIVE_COMMAND
                )
            }, 140L)
            return
        }

        launchCommandRecognizerWithOptionalBtMic(
            ctx = ctx,
            mode = mode,
            token = myToken,
            baseDelayMs = if (playPromptTone) 200L else 60L
        )
    }

    private fun launchCommandRecognizerWithOptionalBtMic(
        ctx: Context,
        mode: ListenMode,
        token: Long,
        baseDelayMs: Long = 160L
    ) {
        val btSwitched = if (mode != ListenMode.WAKE_VERIFY) {
            activateBluetoothHeadsetMicForCommand(ctx)
        } else false

        val settleDelay = if (btSwitched) 440L else baseDelayMs
        armWatchdog(ctx, token, 12_500L)

        mainHandler.postDelayed({
            if (sessionToken != token || !isSessionActive) return@postDelayed
            if (btSwitched) playSoftMicOpenTick()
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
        updateTranscript("Tak, słucham?")
        RadioCommander.updateStatus("Joi: Tak, słucham?")
        vibrateShort(ctx, 45L)
        playDoubleReadyBeep()

        val delayMs = computeRequiredA2dpSettleDelayMs(ctx).coerceAtLeast(200L)
        mainHandler.postDelayed({
            if (sessionToken != token || !isSessionActive) return@postDelayed
            ensureNormalMediaAudioMode(ctx)
            if (!RadioCommander.ttsMuted && ttsReady) {
                speakInternal(
                    ctx = ctx,
                    text = "Tak, słucham?",
                    openFollowUpMicAfter = true,
                    followUpMode = ListenMode.ACTIVE_COMMAND
                )
            } else {
                launchCommandRecognizerWithOptionalBtMic(ctx, ListenMode.ACTIVE_COMMAND, token, baseDelayMs = 150L)
            }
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
     * Przekazuje wszystkie alternatywne hipotezy Google STT do JoiNluRouter,
     * rejestruje kompletny wpis diagnostyczny (pod Joi 4.0) i odtwarza odpowiedź TTS.
     */
    private fun executeRecognizedCandidates(
        ctx: Context,
        rawCandidates: List<String>,
        token: Long
    ) {
        val distinctCandidates = rawCandidates.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val displayPrimary = stripWakePrefix(distinctCandidates.first()).ifBlank { distinctCandidates.first() }

        armWatchdog(ctx, token, 24_000L)
        updateTranscript("„$displayPrimary”")
        RadioCommander.updateStatus("Joi: „$displayPrimary”")

        scope.launch {
            ensureNormalMediaAudioMode(ctx)
            delay(90L)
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

            // Pełne logowanie sesji STT + snapshot stanu odtwarzacza + JSON intencji pod trening Joi 4.0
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

            if (reply.isNotBlank() && !RadioCommander.ttsMuted && ttsReady) {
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
                    playDoubleReadyBeep()
                    launchCommandRecognizerWithOptionalBtMic(ctx, ListenMode.DIALOG_FOLLOW_UP, token, baseDelayMs = 200L)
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
        if (isBluetoothHeadsetWithMicActive(ctx) && !RadioCommander.ttsMuted && ttsReady) {
            speakInternal(ctx, errReply, openFollowUpMicAfter = false)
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
        ensureTtsInitialized(ctx)
        ensureNormalMediaAudioMode(ctx)
        speechFallbackJob?.cancel()

        val myToken = sessionToken
        val engine = tts
        if (engine == null || !ttsReady || RadioCommander.ttsMuted) {
            if (openFollowUpMicAfter && isSessionActive && sessionToken == myToken) {
                listenMode = followUpMode
                playDoubleReadyBeep()
                launchCommandRecognizerWithOptionalBtMic(ctx, followUpMode, myToken, baseDelayMs = 180L)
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
        val safetyTimeoutMs = (if (openFollowUpMicAfter || text.length > 90) 20_000L else 10_000L) + a2dpSettleMs
        if (isSessionActive) armWatchdog(ctx, myToken, safetyTimeoutMs)

        val uid = "joi_${UUID.randomUUID()}"
        isSpeaking = true
        startSpeakingVisualizerLoop()
        notifyJoiState(ctx)

        val estSpeakDurationMs = (1_400L + a2dpSettleMs + text.length * 78L).coerceIn(2_000L, 15_000L)
        speechFallbackJob = scope.launch {
            delay(estSpeakDurationMs)
            if (isSpeaking && pendingAfterSpeechAction != null && sessionToken == myToken) {
                onSpeechFinished()
            }
        }

        mainHandler.postDelayed({
            if (sessionToken != myToken && isSessionActive) return@postDelayed
            ensureNormalMediaAudioMode(ctx)
            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            val code = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, uid)
            if (code == TextToSpeech.ERROR) {
                onSpeechFinished()
            }
        }, a2dpSettleMs)
    }

    private fun onSpeechFinished() {
        speechFallbackJob?.cancel()
        speechFallbackJob = null
        isSpeaking = false
        stopSpeakingVisualizerLoop()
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
        pendingAfterSpeechAction = null
        val prevMode = listenMode
        val wasWakeConfirmed = wakeConfirmedInPartial
        wakeConfirmedInPartial = false
        isListening = false
        isSpeaking = false
        stopSpeakingVisualizerLoop()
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
            val resumeDelay = if (ctx != null) computeRequiredA2dpSettleDelayMs(ctx).coerceAtLeast(200L) else 200L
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

    private fun playDoubleReadyBeep() {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 82)
            tg.startTone(ToneGenerator.TONE_PROP_ACK, 150)
            mainHandler.postDelayed({ runCatching { tg.release() } }, 300L)
        }
    }

    private fun playSoftMicOpenTick() {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 65)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 80)
            mainHandler.postDelayed({ runCatching { tg.release() } }, 180L)
        }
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
