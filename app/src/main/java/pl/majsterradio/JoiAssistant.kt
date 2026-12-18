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
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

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
        "nastepna stacja", "poprzednia stacja", "zapamietaj "
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appCtx = app
        JoiEmbeddedNlu.init(app)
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
            routed
        } catch (_: Throwable) {
            btHeadsetMicRouted = false
            false
        }
    }

    /**
     * Zamyka kanał mikrofonu Bluetooth HFP/SCO i przywraca czysty profil muzyczny A2DP (MODE_NORMAL).
     * Zapamiętuje znacznik czasu zamknięcia SCO, aby syntezator mowy TTS odczekał ~700 ms
     * na powrót słuchawek do trybu A2DP i nie uciął odpowiedzi głosowej Joi.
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
     * Wywołanie Joi ze słuchawek Bluetooth (2x klik = NEXT) lub z dwukliku klawiszy Vol+/Vol-:
     * 1. Najpierw na aktywnym kanale A2DP (stereo) gra wyraźny podwójny sygnał + „Tak, słucham?”
     * 2. Dopiero po wybrzmieniu „Tak, słucham?” przełącza wejście na mikrofon słuchawek BT.
     */
    fun startVolumeHoldListen(context: Context) {
        val app = context.applicationContext
        init(app)
        mainHandler.post {
            if (isSessionActive) {
                vibrateShort(app, 35L)
                cancelActiveSession(app)
                return@post
            }
            autoCloseDrawerAfterTurn = !JoiLearningStore.isLearningModeEnabled(app)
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
     * Cicha weryfikacja w tle z VoiceGuardService (po przejściu filtra VoiceID):
     * Nie przycisza i nie pauzuje muzyki z góry. Reaguje dopiero po wykryciu słowa „Joi”.
     */
    fun onBackgroundWakeDetected(context: Context) {
        val app = context.applicationContext
        init(app)
        mainHandler.post {
            if (isSessionActive || !VoiceGuardService.guardEnabled) return@post
            autoCloseDrawerAfterTurn = false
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
            val outcome = JoiEmbeddedNlu.parseAndExecute(app, trimmed, allowLearnedLookup = true)
            if (outcome.startedNewMedia) commandStartedNewPlayback = true
            JoiLearningStore.recordTurnForFeedback(
                context = app,
                heardRaw = trimmed,
                executedCommand = outcome.executedActionSummary,
                joiReply = outcome.spokenReply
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
     * Zapisuje regułę korekty na stałe w JoiLearningStore i natychmiast wykonuje poprawną komendę.
     */
    fun applyUserCorrectionAndExecute(context: Context, heardRaw: String, correctCommandRaw: String) {
        val app = context.applicationContext
        init(app)
        val cleanTarget = correctCommandRaw.trim()
        if (cleanTarget.isBlank()) return

        JoiLearningStore.saveCorrectionRule(app, heardRaw, cleanTarget)
        updateTranscript("Nauczono: „$heardRaw” ➔ „$cleanTarget”")

        scope.launch {
            ensureNormalMediaAudioMode(app)
            val outcome = JoiEmbeddedNlu.parseAndExecute(app, cleanTarget, allowLearnedLookup = false)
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

        // Najpierw pauzujemy audio na aktywnym A2DP, żeby sygnał i „Tak, słucham?” poszły czysto w słuchawkach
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

        launchCommandRecognizerWithOptionalBtMic(ctx, mode, myToken, baseDelayMs = if (playPromptTone) 200L else 60L)
    }

    /**
     * Uruchamia rozpoznawanie mowy z automatycznym przełączeniem na mikrofon słuchawek Bluetooth
     * (jeśli słuchawki z mikrofonem są podłączone) i krótkim buforem stabilizacji łącza SCO/BLE.
     */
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
                updateTranscript("Brak usługi rozpoznawania mowy Google")
                RadioCommander.updateStatus("Brak usługi rozpoznawania mowy Google")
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
                handleRecognitionError(ctx, mode, token)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
            if (mode == ListenMode.WAKE_VERIFY) {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 780L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 580L)
            } else {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1550L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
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
        val rawBest = candidates.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (rawBest.isBlank()) {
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
            val matchedCandidate = candidates.firstOrNull { cand ->
                val norm = cand.normalizePl()
                matchesWakeWord(norm) || directCommandPrefixes.any { norm.startsWith(it) }
            }

            if (matchedCandidate == null) {
                if (wakeConfirmedInPartial) {
                    promptWakeAcknowledgementAndListen(ctx, token)
                } else {
                    finishAndRestoreMedia(ctx, forceNoResume = false)
                }
                return
            }

            if (peakRmsDbInTurn > -9f && peakRmsDbInTurn < minWakeRms && sens <= 2 && !wakeConfirmedInPartial) {
                finishAndRestoreMedia(ctx, forceNoResume = false)
                return
            }

            val stripped = stripWakePrefix(matchedCandidate)
            if (stripped.length < 3) {
                promptWakeAcknowledgementAndListen(ctx, token)
                return
            }

            pauseMediaSafelyForJoi()
            executeRecognizedCommand(ctx, stripped, token)
            return
        }

        val cleaned = stripWakePrefix(rawBest).ifBlank { rawBest }
        executeRecognizedCommand(ctx, cleaned, token)
    }

    private fun executeRecognizedCommand(ctx: Context, commandText: String, token: Long) {
        armWatchdog(ctx, token, 24_000L)
        updateTranscript("„$commandText”")
        RadioCommander.updateStatus("Joi: „$commandText”")

        scope.launch {
            ensureNormalMediaAudioMode(ctx)
            delay(90L)
            val outcome = JoiEmbeddedNlu.parseAndExecute(ctx, commandText, allowLearnedLookup = true)
            if (sessionToken != token) return@launch

            if (outcome.startedNewMedia) commandStartedNewPlayback = true
            if (outcome.explicitStopOrPause) {
                resumeMediaAfterSession = false
                RadioCommander.pausedForActiveJoi = false
            }

            if (!outcome.expectFollowUpAnswer) {
                JoiLearningStore.recordTurnForFeedback(
                    context = ctx,
                    heardRaw = commandText,
                    executedCommand = outcome.executedActionSummary,
                    joiReply = outcome.spokenReply
                )
            }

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

    private fun handleRecognitionError(ctx: Context, mode: ListenMode, token: Long) {
        if (mode == ListenMode.WAKE_VERIFY) {
            if (wakeConfirmedInPartial) {
                promptWakeAcknowledgementAndListen(ctx, token)
            } else {
                finishAndRestoreMedia(ctx, forceNoResume = false)
            }
            return
        }
        if (mode == ListenMode.DIALOG_FOLLOW_UP) {
            JoiEmbeddedNlu.clearFollowUp()
        }
        val errReply = "Nie usłyszałam komendy."
        updateTranscript(errReply)
        if (isBluetoothHeadsetWithMicActive(ctx) && !RadioCommander.ttsMuted && ttsReady) {
            speakInternal(ctx, errReply, openFollowUpMicAfter = false)
        } else {
            finishAndRestoreMedia(ctx, forceNoResume = false)
        }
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
                    else "Słucham odpowiedzi..."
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

        // Jeśli przed chwilą zamknięto mikrofon słuchawek BT (SCO -> A2DP), czekamy ~700 ms na powrót A2DP
        val a2dpSettleMs = computeRequiredA2dpSettleDelayMs(ctx)
        val safetyTimeoutMs = (if (openFollowUpMicAfter || text.length > 90) 19_000L else 10_000L) + a2dpSettleMs
        if (isSessionActive) armWatchdog(ctx, myToken, safetyTimeoutMs)

        val uid = "joi_${UUID.randomUUID()}"
        isSpeaking = true
        startSpeakingVisualizerLoop()
        notifyJoiState(ctx)

        val estSpeakDurationMs = (1_400L + a2dpSettleMs + text.length * 78L).coerceIn(2_000L, 14_000L)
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

private object JoiEmbeddedNlu {
    private const val PREF_BRAIN = "k2049_joi_brain_v1"
    private const val KEY_ALIASES = "aliases_json"
    private const val MAX_BRAIN_BYTES = 512 * 1024

    data class Outcome(
        val spokenReply: String,
        val executedActionSummary: String = spokenReply,
        val expectFollowUpAnswer: Boolean = false,
        val startedNewMedia: Boolean = false,
        val explicitStopOrPause: Boolean = false
    )

    private data class PendingChoiceState(
        val preset: PodcastPreset,
        val episodes: List<EpisodeItem>,
        val createdAtMs: Long = SystemClock.elapsedRealtime()
    )

    @Volatile private var pendingChoice: PendingChoiceState? = null
    private var sleepTimerJob: Job? = null
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val numberWords = mapOf(
        "jeden" to 1, "pierwszy" to 1, "pierwszego" to 1, "jedynke" to 1,
        "dwa" to 2, "drugi" to 2, "drugiego" to 2, "dwojke" to 2,
        "trzy" to 3, "trzeci" to 3, "trzeciego" to 3, "trojke" to 3,
        "cztery" to 4, "czwarty" to 4, "czworke" to 4,
        "piec" to 5, "piaty" to 5, "piatke" to 5,
        "szesc" to 6, "szosty" to 6,
        "siedem" to 7, "siodmy" to 7,
        "osiem" to 8, "osmy" to 8,
        "dziewiec" to 9, "dziewiaty" to 9,
        "dziesiec" to 10, "dziesiaty" to 10,
        "jedenascie" to 11, "dwanascie" to 12, "trzynascie" to 13, "czternascie" to 14,
        "pietnascie" to 15, "szesnascie" to 16, "siedemnascie" to 17, "osiemnascie" to 18,
        "dziewietnascie" to 19, "dwadziescia" to 20, "trzydziesci" to 30,
        "czterdziesci" to 40, "piecdziesiat" to 50, "szescdziesiat" to 60,
        "siedemdziesiat" to 70, "osiemdziesiat" to 80, "dziewiecdziesiat" to 90, "sto" to 100
    )

    private val monthStems = mapOf(
        "stycz" to 0, "lut" to 1, "marz" to 2, "marc" to 2, "kwiet" to 3, "kwiec" to 3,
        "maj" to 4, "czerw" to 5, "lip" to 6, "sierp" to 7, "wrzes" to 8,
        "pazdzier" to 9, "listop" to 10, "grudz" to 11
    )

    fun init(context: Context) {
        trimBrainIfNeeded(context)
    }

    fun clearFollowUp() {
        pendingChoice = null
    }

    suspend fun parseAndExecute(
        ctx: Context,
        rawInput: String,
        allowLearnedLookup: Boolean = true
    ): Outcome {
        val norm = rawInput.normalizePl()
        if (norm.isBlank()) return Outcome("")

        pendingChoice?.let { state ->
            if (SystemClock.elapsedRealtime() - state.createdAtMs < 45_000L) {
                handleFollowUpSelection(ctx, norm, state)?.let { return it }
            } else {
                pendingChoice = null
            }
        }

        // 1. Sprawdzenie wyuczonych korekt użytkownika z Trybu Nauki Joi
        if (allowLearnedLookup) {
            val matchedRule = JoiLearningStore.findMatchingRule(ctx, rawInput)
            if (matchedRule != null) {
                val delegated = parseAndExecute(ctx, matchedRule.targetCommandRaw, allowLearnedLookup = false)
                return delegated.copy(
                    executedActionSummary = "Reguła nauki: „${matchedRule.targetCommandRaw}”"
                )
            }
        }

        if (norm.startsWith("zapamietaj ") || norm.startsWith("naucz sie ")) {
            return handleTeachAlias(ctx, rawInput, norm)
        }

        handleVolumeCommand(ctx, norm)?.let { return it }

        if (norm in listOf("stop", "pauza", "zatrzymaj", "wstrzymaj", "wylacz radio", "wylacz granie", "cisza")) {
            RadioCommander.pause(ctx)
            return Outcome("Zatrzymałam odtwarzanie.", executedActionSummary = "Pauza", explicitStopOrPause = true)
        }
        if (norm in listOf("graj", "wznow", "kontynuuj", "odtwarzaj dalej", "wlacz z powrotem")) {
            RadioCommander.resume(ctx)
            return Outcome("Wznawiam.", executedActionSummary = "Wznowienie", startedNewMedia = true)
        }

        if (norm.contains("nastepna stac") || norm.contains("kolejna stac") || norm == "nastepne radio") {
            RadioCommander.nextRadioPreset(speakConfirm = false)
            return Outcome(
                spokenReply = "Przełączam na ${RadioCommander.currentStationTitle}.",
                executedActionSummary = "Następna stacja: ${RadioCommander.currentStationTitle}",
                startedNewMedia = true
            )
        }
        if (norm.contains("poprzednia stac") || norm == "poprzednie radio") {
            RadioCommander.prevRadioPreset(speakConfirm = false)
            return Outcome(
                spokenReply = "Wracam do ${RadioCommander.currentStationTitle}.",
                executedActionSummary = "Poprzednia stacja: ${RadioCommander.currentStationTitle}",
                startedNewMedia = true
            )
        }

        if (norm.contains("przewin") || norm.contains("do przodu") || norm.contains("cofnij") || norm.contains("do tylu")) {
            val backward = norm.contains("cofnij") || norm.contains("do tylu") || norm.contains("wstecz")
            val mins = Regex("(\\d+)\\s*min").find(norm)?.groupValues?.get(1)?.toLongOrNull()
            val secs = Regex("(\\d+)\\s*sek").find(norm)?.groupValues?.get(1)?.toLongOrNull()
            val deltaMs = when {
                mins != null -> mins * 60_000L
                secs != null -> secs * 1_000L
                else -> parseSpokenNumber(norm)?.let { it * 60_000L } ?: if (backward) 15_000L else 30_000L
            }
            RadioCommander.seekRelativeMs(if (backward) -deltaMs else deltaMs)
            val label = if (deltaMs >= 60_000L) "${deltaMs / 60_000L} min" else "${deltaMs / 1000L} s"
            return Outcome(if (backward) "Cofam o $label." else "Przewijam o $label.")
        }

        if (norm.contains("czulosc") && (norm.contains("tla") || norm.contains("tlo") || norm.contains("nasluch"))) {
            val lvl = Regex("[1-5]").find(norm)?.value?.toIntOrNull() ?: parseSpokenNumber(norm)?.coerceIn(1, 5)
            if (lvl != null) {
                val applied = RadioCommander.setGuardSensitivity(ctx, lvl)
                return Outcome("Ustawiłam czułość nasłuchu w tle na poziom $applied z pięciu.")
            }
        }

        if ((norm.contains("wylacz za ") || norm.contains("uspij za ") || norm.contains("timer ")) && norm.contains("min")) {
            val mins = Regex("(\\d+)").find(norm)?.value?.toIntOrNull() ?: parseSpokenNumber(norm) ?: 30
            sleepTimerJob?.cancel()
            sleepTimerJob = timerScope.launch {
                delay(mins.coerceAtLeast(1) * 60_000L)
                RadioCommander.pause(ctx)
            }
            return Outcome("Dobrze, wyłączę odtwarzanie za $mins minut.")
        }

        if (norm.contains("co teraz gra") || norm.contains("jaka to stacja") || norm.contains("co jest grane")) {
            val info = if (RadioCommander.isPodcastMode) {
                val ep = RadioCommander.currentEpisodeItem?.title ?: ""
                "Słuchasz podcastu ${RadioCommander.channelTitle}. Odcinek: $ep."
            } else {
                "Gra stacja ${RadioCommander.currentStationTitle}. ${RadioCommander.currentLiveTrackTitle}"
            }
            return Outcome(info)
        }

        if (norm.contains("dodaj do ulubion") || norm.contains("usun z ulubion")) {
            val nowFav = RadioCommander.toggleCurrentItemFavorite(ctx)
            return Outcome(if (nowFav) "Dodałam do ulubionych." else "Usunęłam z ulubionych.")
        }

        val expandedNorm = applySavedAliases(ctx, norm)
        return handlePlayMediaIntent(ctx, expandedNorm)
    }

    private fun handleVolumeCommand(ctx: Context, norm: String): Outcome? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null

        if (norm == "wycisz" || norm == "mute" || norm.contains("wycisz dzwiek")) {
            RadioCommander.mutePlaybackAudio()
            return Outcome("Wyciszono.")
        }
        if (norm == "odcisz" || norm.contains("przywroc glos") || norm.contains("wlacz dzwiek")) {
            val pct = RadioCommander.unmutePlaybackAudio()
            return Outcome("Przywracam głośność na $pct procent.")
        }

        val isDown = norm.contains("scisz") || norm.contains("ciszej") || norm.contains("zmniejsz glos")
        val isUp = norm.contains("podglos") || norm.contains("glosniej") || norm.contains("zwieksz glos") || norm.contains("poglos")
        val isAbsolute = norm.contains("glosnosc na ") || norm.contains("ustaw glosnosc ")

        if (!isDown && !isUp && !isAbsolute) return null

        if (norm.contains("na maksa") || norm.contains("maksymaln") || norm.contains("pelna glosnosc")) {
            RadioCommander.adjustVolumePercent(100)
            return Outcome("Głośność na sto procent.")
        }

        val pctNumber = Regex("(\\d{1,3})\\s*(%|procent)?").find(norm)?.groupValues?.get(1)?.toIntOrNull()
            ?: parseSpokenNumber(norm)

        val fractionPct = when {
            norm.contains("o polowe") || norm.contains("na polowe") || norm.contains("polowe") -> 50
            norm.contains("o cwierc") || norm.contains("jedna czwarta") -> 25
            norm.contains("jedna trzecia") -> 33
            else -> null
        }

        if (isAbsolute && (pctNumber != null || fractionPct != null)) {
            val target = (pctNumber ?: fractionPct ?: 50).coerceIn(5, 100)
            RadioCommander.adjustVolumePercent(target)
            return Outcome("Głośność ustawiona na $target procent.")
        }

        val relPct = fractionPct ?: if (norm.contains("procent") || norm.contains("%") || norm.contains(" o ")) pctNumber else null
        if (relPct != null) {
            val curPct = getSystemVolumePct(am)
            val newPct = if (isDown) {
                ((curPct * (100 - relPct.coerceIn(5, 95))) / 100.0).roundToInt().coerceIn(5, 100)
            } else {
                val base = curPct.coerceAtLeast(12)
                ((base * (100 + relPct.coerceIn(5, 100))) / 100.0).roundToInt().coerceIn(5, 100)
            }
            RadioCommander.adjustVolumePercent(newPct)
            return Outcome("Głośność $newPct procent.")
        }

        if (pctNumber != null && !isDown && !isUp) {
            val target = pctNumber.coerceIn(5, 100)
            RadioCommander.adjustVolumePercent(target)
            return Outcome("Głośność $target procent.")
        }

        val curPct = getSystemVolumePct(am)
        val stepped = if (isUp) (curPct + 18).coerceAtMost(100) else (curPct - 18).coerceAtLeast(6)
        RadioCommander.adjustVolumePercent(stepped)
        return Outcome("Głośność $stepped procent.")
    }

    private fun getSystemVolumePct(am: AudioManager): Int {
        val maxV = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curV = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return ((curV.toFloat() / maxV.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
    }

    private suspend fun handleTeachAlias(ctx: Context, @Suppress("UNUSED_PARAMETER") rawInput: String, norm: String): Outcome {
        val body = norm
            .removePrefix("zapamietaj ze ")
            .removePrefix("zapamietaj ")
            .removePrefix("naucz sie ze ")
            .removePrefix("naucz sie ")
            .trim()

        val separators = listOf(" oznacza ", " znaczy ", " to jest ", " to podcast ", " to radio ", " to ")
        var aliasKey = ""
        var targetVal = ""
        for (sep in separators) {
            val idx = body.indexOf(sep)
            if (idx > 0) {
                aliasKey = body.substring(0, idx).trim()
                targetVal = body.substring(idx + sep.length).trim()
                if (sep == " to podcast ") targetVal = "podcast $targetVal"
                if (sep == " to radio ") targetVal = "radio $targetVal"
                break
            }
        }

        if (aliasKey.length < 2 || targetVal.length < 2) {
            return Outcome("Powiedz na przykład: zapamiętaj Majcher to podcast Cyprian Majcher.")
        }

        val resolvedTarget = withContext(Dispatchers.IO) {
            val podClean = targetVal.removePrefix("podcast ").trim()
            val foundPod = OnlineCatalogRepository.getAllKnownPodcastsMerged(ctx).firstOrNull {
                it.name.normalizePl().contains(podClean)
            } ?: OnlineCatalogRepository.searchItunesPodcastsOnline(podClean, limit = 3, strictPolishOnly = false).firstOrNull()
            if (foundPod != null) {
                OnlineCatalogRepository.registerPodcast(foundPod)
                "podcast ${foundPod.name}"
            } else {
                targetVal
            }
        }

        saveAlias(ctx, aliasKey, resolvedTarget)
        val cleanSpoken = resolvedTarget.removePrefix("podcast ").removePrefix("radio ")
        return Outcome("Zapamiętałam: $aliasKey to $cleanSpoken. Z czego wyszukać dla Ciebie odcinek w $cleanSpoken?")
    }

    private suspend fun handlePlayMediaIntent(ctx: Context, norm: String): Outcome {
        val clean = norm
            .removePrefix("wlacz ")
            .removePrefix("odtworz ")
            .removePrefix("pusc ")
            .removePrefix("uruchom ")
            .removePrefix("posluchajmy ")
            .removePrefix("znajdz ")
            .trim()

        if (clean.isBlank()) return Outcome("Powiedz nazwę stacji radiowej lub podcastu.")

        if (clean == "ostatni podcast" || clean == "podcast") {
            if (RadioCommander.resumeLastPodcast(ctx, speakConfirm = false)) {
                return Outcome("Wznawiam podcast ${RadioCommander.channelTitle}.", startedNewMedia = true)
            }
        }

        val explicitRadio = clean.startsWith("radio ") && !clean.startsWith("radio naukowe")
        if (explicitRadio) {
            val stationQuery = clean.removePrefix("radio ").trim()
            return playBestRadioMatch(ctx, stationQuery)
        }

        val dateRange = extractDateRangeMs(clean)
        val episodeNum = extractRequestedEpisodeNumber(clean)
        val topicHint = extractTopicQuery(clean)
        val wantsLatestExplicit = clean.contains("najnowsz") || clean.contains("ostatni odcinek")

        val channelCandidate = stripEpisodeModifiers(clean)
        val matchedPodcast = withContext(Dispatchers.IO) { resolvePodcastChannel(ctx, channelCandidate) }

        if (matchedPodcast != null) {
            if (dateRange != null) {
                val eps = withContext(Dispatchers.IO) { RadioCommander.fetchPodcastEpisodesList(matchedPodcast, maxCount = 250) }
                val inRange = eps.filter { ep ->
                    val ts = parseRssDateMs(ep.pubDate) ?: return@filter false
                    ts in dateRange.first..dateRange.second
                }
                if (inRange.isEmpty()) {
                    return Outcome("W podanym zakresie dat nie znalazłam odcinków w ${matchedPodcast.name}.")
                }
                if (inRange.size == 1) {
                    RadioCommander.playPodcastEpisode(matchedPodcast, inRange.first(), autoResume = true, speakConfirm = false)
                    return Outcome("Włączam odcinek ${inRange.first().title}.", startedNewMedia = true)
                }
                val topChoices = inRange.take(4)
                pendingChoice = PendingChoiceState(matchedPodcast, topChoices)
                val listed = topChoices.mapIndexed { i, ep -> "numer ${i + 1}: ${ep.title.take(55)}" }.joinToString(", ")
                return Outcome("Znalazłam ${inRange.size} odcinki w ${matchedPodcast.name}: $listed. Który wybierasz?", expectFollowUpAnswer = true)
            }

            if (episodeNum != null) {
                val eps = withContext(Dispatchers.IO) { RadioCommander.fetchPodcastEpisodesList(matchedPodcast, maxCount = 450) }
                val byNum = findEpisodeByNumber(eps, episodeNum)
                if (byNum != null) {
                    RadioCommander.playPodcastEpisode(matchedPodcast, byNum, autoResume = true, speakConfirm = false)
                    return Outcome("Włączam ${matchedPodcast.name}: ${byNum.title}.", startedNewMedia = true)
                }
                return Outcome("Nie znalazłam odcinka numer $episodeNum w kanale ${matchedPodcast.name}.")
            }

            if (topicHint.length >= 3) {
                val eps = withContext(Dispatchers.IO) { RadioCommander.fetchPodcastEpisodesList(matchedPodcast, maxCount = 350) }
                val byTopic = findEpisodeByTopic(eps, topicHint)
                if (byTopic != null) {
                    RadioCommander.playPodcastEpisode(matchedPodcast, byTopic, autoResume = true, speakConfirm = false)
                    return Outcome("Włączam odcinek: ${byTopic.title}.", startedNewMedia = true)
                }
            }

            if (!wantsLatestExplicit) {
                val saved = PodcastHistoryStore.getLatestForPodcast(ctx, matchedPodcast.name)
                if (saved != null) {
                    RadioCommander.resumeSavedPodcast(saved, speakConfirm = false)
                    val min = (saved.positionMs / 60_000L).coerceAtLeast(1L)
                    return Outcome("Wznawiam ${matchedPodcast.name} od $min minuty.", startedNewMedia = true)
                }
            }

            val eps = withContext(Dispatchers.IO) { RadioCommander.fetchPodcastEpisodesList(matchedPodcast, maxCount = 30) }
            if (eps.isNotEmpty()) {
                RadioCommander.playPodcastEpisode(matchedPodcast, eps.first(), autoResume = true, speakConfirm = false)
                return Outcome("Włączam najnowszy odcinek ${matchedPodcast.name}: ${eps.first().title}.", startedNewMedia = true)
            }
        }

        return playBestRadioMatch(ctx, clean)
    }

    private fun handleFollowUpSelection(ctx: Context, norm: String, state: PendingChoiceState): Outcome? {
        if (norm.contains("anuluj") || norm.contains("zaden") || norm.contains("nic")) {
            pendingChoice = null
            return Outcome("Dobrze, anulowałam wybór.")
        }
        val num = Regex("\\b([1-5])\\b").find(norm)?.groupValues?.get(1)?.toIntOrNull()
            ?: parseSpokenNumber(norm)?.takeIf { it in 1..state.episodes.size }

        val chosen = if (num != null && num in 1..state.episodes.size) {
            state.episodes[num - 1]
        } else {
            findEpisodeByTopic(state.episodes, norm)
        } ?: return null

        pendingChoice = null
        RadioCommander.playPodcastEpisode(state.preset, chosen, autoResume = true, speakConfirm = false)
        return Outcome("Już włączam: ${chosen.title}.", startedNewMedia = true)
    }

    private suspend fun playBestRadioMatch(ctx: Context, query: String): Outcome {
        val qNorm = query.normalizePl()
        val preset = Catalog.radios.firstOrNull { r ->
            r.name.normalizePl() == qNorm || r.name.normalizePl().contains(qNorm) || r.keywords.any { qNorm.contains(it) }
        }
        if (preset != null) {
            RadioCommander.playRadioPreset(preset, speakConfirm = false)
            return Outcome("Włączam ${preset.name}.", startedNewMedia = true)
        }

        val knownOnline = OnlineCatalogRepository.getAllKnownRadiosMerged(ctx).firstOrNull {
            it.name.normalizePl().contains(qNorm)
        }
        if (knownOnline != null) {
            RadioCommander.playOnlineRadioByName(knownOnline.name, speakConfirm = false)
            return Outcome("Włączam ${knownOnline.name}.", startedNewMedia = true)
        }

        val podFallback = withContext(Dispatchers.IO) { resolvePodcastChannel(ctx, query) }
        if (podFallback != null) {
            val saved = PodcastHistoryStore.getLatestForPodcast(ctx, podFallback.name)
            if (saved != null) {
                RadioCommander.resumeSavedPodcast(saved, speakConfirm = false)
                return Outcome("Wznawiam ${podFallback.name}.", startedNewMedia = true)
            }
            RadioCommander.playPodcastLatest(podFallback, speakConfirm = false)
            return Outcome("Włączam podcast ${podFallback.name}.", startedNewMedia = true)
        }

        RadioCommander.playOnlineRadioByName(query, speakConfirm = false)
        return Outcome("Szukam i włączam stację $query.", startedNewMedia = true)
    }

    private fun resolvePodcastChannel(ctx: Context, rawCandidate: String): PodcastPreset? {
        val cand = rawCandidate.removePrefix("podcast ").removePrefix("kanal ").trim().normalizePl()
        if (cand.length < 2) return null

        val knownRadioExact = Catalog.radios.any { it.name.normalizePl() == cand || it.keywords.any { k -> k == cand } }
        if (knownRadioExact && !rawCandidate.contains("podcast")) return null

        val allKnown = OnlineCatalogRepository.getAllKnownPodcastsMerged(ctx)
        allKnown.firstOrNull { p ->
            val pn = p.name.normalizePl()
            pn == cand || pn.contains(cand) || cand.contains(pn) || p.keywords.any { k -> cand.contains(k) && k.length >= 4 }
        }?.let { return it }

        val candStems = cand.split(" ").filter { it.length >= 4 }.map { stemPl(it) }
        if (candStems.isNotEmpty()) {
            allKnown.firstOrNull { p ->
                val pWords = p.name.normalizePl().split(" ")
                candStems.all { st -> pWords.any { pw -> pw.startsWith(st) } }
            }?.let { return it }
        }

        return OnlineCatalogRepository.searchItunesPodcastsOnline(cand, limit = 5, strictPolishOnly = false).firstOrNull { p ->
            val pn = p.name.normalizePl()
            candStems.any { st -> pn.contains(st) }
        }?.also { OnlineCatalogRepository.registerPodcast(it) }
    }

    private fun findEpisodeByNumber(episodes: List<EpisodeItem>, number: Int): EpisodeItem? {
        if (episodes.isEmpty() || number <= 0) return null
        val patterns = listOf(
            Regex("(?:#|odc\\.?|odcinek|ep\\.?|nr\\.?|\\b)0*$number\\b", RegexOption.IGNORE_CASE)
        )
        episodes.firstOrNull { ep -> patterns.any { it.containsMatchIn(ep.title) } }?.let { return it }
        val chronological = episodes.asReversed()
        return chronological.getOrNull(number - 1)
    }

    private fun findEpisodeByTopic(episodes: List<EpisodeItem>, rawTopic: String): EpisodeItem? {
        val stems = rawTopic.normalizePl()
            .split(" ")
            .filter { it.length >= 3 && it !in listOf("odcinek", "odcinka", "temat", "rozmowa", "gosc", "podcast") }
            .map { stemPl(it) }
        if (stems.isEmpty()) return null

        return episodes.map { ep ->
            val titleNorm = ep.title.normalizePl()
            val descNorm = ep.description.take(300).normalizePl()
            var score = 0
            for (st in stems) {
                if (titleNorm.contains(st)) score += 4
                else if (descNorm.contains(st)) score += 1
            }
            ep to score
        }.filter { it.second > 0 }.maxByOrNull { it.second }?.first
    }

    private fun extractRequestedEpisodeNumber(norm: String): Int? {
        Regex("(?:odcinek|odc|numer|nr|#)\\s*(\\d{1,4})").find(norm)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        if (norm.contains("odcinek")) {
            val after = norm.substringAfter("odcinek").trim()
            parseSpokenNumber(after)?.let { return it }
        }
        return null
    }

    private fun extractTopicQuery(norm: String): String {
        val markers = listOf(" odcinek o ", " odcinek z ", " rozmowa z ", " o temacie ", " odcinek ")
        for (m in markers) {
            if (norm.contains(m)) {
                val tail = norm.substringAfter(m).trim()
                if (tail.none { it.isDigit() } && parseSpokenNumber(tail) == null) return tail
            }
        }
        return ""
    }

    private fun stripEpisodeModifiers(norm: String): String {
        var s = norm
        val cutMarkers = listOf(
            " odcinek ", " odc ", " numer ", " z okresu ", " miedzy ", " od ", " najnowszy", " ostatni"
        )
        for (m in cutMarkers) {
            val idx = s.indexOf(m)
            if (idx >= 3) s = s.substring(0, idx).trim()
        }
        return s.trim()
    }

    private fun extractDateRangeMs(norm: String): Pair<Long, Long>? {
        val words = norm.split(" ")
        val foundDates = mutableListOf<Long>()
        val nowYear = Calendar.getInstance().get(Calendar.YEAR)

        for (i in words.indices) {
            val day = words[i].toIntOrNull() ?: numberWords[words[i]]
            if (day != null && day in 1..31 && i + 1 < words.size) {
                val mWord = words[i + 1]
                val monthIdx = monthStems.entries.firstOrNull { mWord.startsWith(it.key) }?.value
                if (monthIdx != null) {
                    val maybeYear = words.getOrNull(i + 2)?.toIntOrNull()?.takeIf { it in 2015..2035 } ?: nowYear
                    val cal = Calendar.getInstance().apply {
                        set(maybeYear, monthIdx, day, 0, 0, 0)
                        set(Calendar.MILLISECOND, 0)
                    }
                    foundDates.add(cal.timeInMillis)
                }
            }
        }
        if (foundDates.size >= 2) {
            val start = minOf(foundDates[0], foundDates[1])
            val end = maxOf(foundDates[0], foundDates[1]) + 86_399_000L
            return start to end
        }
        return null
    }

    private fun parseRssDateMs(pubDate: String): Long? {
        if (pubDate.isBlank()) return null
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, d MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm Z",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd"
        )
        for (fmt in formats) {
            runCatching {
                SimpleDateFormat(fmt, Locale.US).parse(pubDate.trim())?.time
            }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun parseSpokenNumber(norm: String): Int? {
        val tokens = norm.split(" ")
        var sum = 0
        var matched = false
        for (t in tokens) {
            val v = numberWords[t]
            if (v != null) {
                sum += v
                matched = true
            }
        }
        return if (matched && sum > 0) sum else null
    }

    private fun stemPl(word: String): String {
        if (word.length <= 4) return word
        val suffixes = listOf("skiego", "skiemu", "owie", "ami", "ach", "ego", "emu", "iem", "em", "ow", "om", "ie", "ze", "u", "a", "y", "i")
        for (suf in suffixes) {
            if (word.length - suf.length >= 4 && word.endsWith(suf)) {
                return word.dropLast(suf.length)
            }
        }
        return word
    }

    private fun saveAlias(ctx: Context, keyNorm: String, targetVal: String) {
        val prefs = ctx.getSharedPreferences(PREF_BRAIN, Context.MODE_PRIVATE)
        val obj = runCatching { JSONObject(prefs.getString(KEY_ALIASES, "{}").orEmpty()) }.getOrDefault(JSONObject())
        obj.put(keyNorm.normalizePl(), targetVal.trim())
        prefs.edit().putString(KEY_ALIASES, obj.toString()).apply()
        trimBrainIfNeeded(ctx)
    }

    private fun applySavedAliases(ctx: Context, normInput: String): String {
        val raw = ctx.getSharedPreferences(PREF_BRAIN, Context.MODE_PRIVATE).getString(KEY_ALIASES, null) ?: return normInput
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return normInput
        var result = " $normInput "
        val keys = obj.keys().asSequence().toList().sortedByDescending { it.length }
        for (k in keys) {
            val target = obj.optString(k).normalizePl()
            if (k.isNotBlank() && target.isNotBlank() && result.contains(" $k ")) {
                result = result.replaceFirst(" $k ", " $target ")
            }
        }
        return result.trim()
    }

    private fun trimBrainIfNeeded(ctx: Context) {
        runCatching {
            val prefs = ctx.getSharedPreferences(PREF_BRAIN, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_ALIASES, null) ?: return
            if (raw.toByteArray(Charsets.UTF_8).size <= MAX_BRAIN_BYTES) return
            val obj = JSONObject(raw)
            val keys = obj.keys().asSequence().toList()
            for (k in keys.take(keys.size / 3)) obj.remove(k)
            prefs.edit().putString(KEY_ALIASES, obj.toString()).apply()
        }
    }
}
