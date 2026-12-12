package pl.majsterradio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sin

object JoiAssistant {

    private enum class ListenMode {
        MANUAL_BUTTON,
        HEADSET_TAP,
        BACKGROUND_WAKE_CHECK,
        BACKGROUND_FOLLOW_UP,
        DIALOG_FOLLOW_UP
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val sessionRunning = AtomicBoolean(false)
    private val sessionTokenGen = AtomicInteger(0)

    val isSessionActive: Boolean get() = sessionRunning.get()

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

    private var appCtx: Context? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady: Boolean = false
    private var pendingUtterance: Pair<String, (() -> Unit)?>? = null

    private var listenTimeoutRunnable: Runnable? = null
    private var speechWatchdogRunnable: Runnable? = null
    private var speakingWaveRunnable: Runnable? = null

    @Volatile private var manualWindowStartedAtMs: Long = 0L
    @Volatile private var manualSilentRetriesUsed: Int = 0
    @Volatile private var peakRmsInCurrentAttempt: Float = 0f
    @Volatile private var latestPartialText: String = ""

    private val wakeWordVariants = listOf(
        "joi", "joy", "dzoj", "dzoi", "czoj", "czoi", "zoj", "zoi",
        "choj", "jola", "joe", "dzo", "hej joi", "hej joy", "halo joi"
    )

    private val shortClippedWakeSyllables = setOf(
        "joi", "joy", "dzoj", "dzoi", "czoj", "zoj", "zoi", "oj", "aj", "ej", "hej", "halo", "sluchaj"
    )

    private val directCommandPrefixes = listOf(
        "wlacz ", "odtworz ", "pusc ", "przelacz ", "zmien ", "zapamietaj ",
        "nastepna stacja", "poprzednia stacja", "nastepne radio", "poprzednie radio", "nastepny odcinek", "poprzedni odcinek",
        "zatrzymaj", "stop", "pauza", "wznow", "graj dalej", "kontynuuj",
        "glosniej", "ciszej", "daj glosniej", "troche glosniej", "duzo glosniej",
        "scisz", "przycisz", "wycisz", "odcisz", "glosnosc ",
        "przewin ", "cofnij ", "skocz do ", "do przodu", "do tylu",
        "ustaw tryb snu", "tryb snu", "wylacznik snu",
        "przyspiesz", "zwolnij", "predkosc ", "dodaj do ulubionych", "ramowka", "co jest grane", "co leci"
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appCtx = app
        JoiNluEngine.ensureLoaded(app)
        ensureTtsInitialized(app)
    }

    private fun ensureTtsInitialized(context: Context) {
        if (tts != null && ttsReady) return
        if (tts != null) return
        val app = context.applicationContext
        mainHandler.post {
            if (tts != null) return@post
            runCatching {
                tts = TextToSpeech(app) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val engine = tts ?: return@TextToSpeech
                        val plLocale = Locale.forLanguageTag("pl-PL")
                        val langRes = engine.setLanguage(plLocale)
                        if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            engine.setLanguage(Locale.getDefault())
                        }
                        engine.setSpeechRate(1.03f)
                        engine.setPitch(0.98f)
                        engine.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        ttsReady = true
                        pendingUtterance?.let { (txt, cb) ->
                            pendingUtterance = null
                            speak(txt, cb)
                        }
                    } else {
                        ttsReady = false
                        tts = null
                    }
                }
            }
        }
    }

    private fun canSpeakOutLoud(ctx: Context?): Boolean {
        if (RadioCommander.ttsMuted) return false
        val c = ctx ?: appCtx ?: return true
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
            am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0
        } catch (_: Throwable) {
            true
        }
    }

    private fun playCueTone(toneType: Int = ToneGenerator.TONE_PROP_BEEP, durationMs: Int = 95) {
        if (RadioCommander.ttsMuted) return
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
            tg.startTone(toneType, durationMs)
            mainHandler.postDelayed({ runCatching { tg.release() } }, (durationMs + 140).toLong())
        }
    }

    private fun prepareBluetoothScoIfNeeded(ctx: Context) {
        if (!RadioCommander.hasBluetoothHeadsetConnected(ctx) || RadioCommander.isCarUiMode(ctx)) return
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val scoDev = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (scoDev != null) {
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    am.setCommunicationDevice(scoDev)
                }
            } else {
                @Suppress("DEPRECATION")
                if (!am.isBluetoothScoOn) {
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                }
            }
        }
    }

    fun startManualListen(context: Context) {
        startManualListen(context, playStartTone = true)
    }

    fun startManualListen(context: Context, playStartTone: Boolean) {
        val app = context.applicationContext
        init(app)
        RadioCommander.init(app)

        val token = sessionTokenGen.incrementAndGet()
        sessionRunning.set(true)
        manualWindowStartedAtMs = SystemClock.elapsedRealtime()
        manualSilentRetriesUsed = 0

        mainHandler.post {
            cancelTimersAndWave()
            runCatching { tts?.stop() }
            isSpeaking = false
            destroyRecognizerOnMain()

            RadioCommander.setAudioDucked(true)
            if (RadioCommander.hasBluetoothHeadsetConnected(app) && !RadioCommander.isCarUiMode(app)) {
                RadioCommander.notifyBtVoiceSessionStarting(app)
                prepareBluetoothScoIfNeeded(app)
            }

            if (playStartTone) playCueTone(ToneGenerator.TONE_PROP_BEEP, 90)
            val promptMsg = if (JoiNluEngine.hasPendingFollowUpQuestion()) {
                "Słucham wyboru odcinka (np. pierwszy, numer dwa)..."
            } else {
                "Słucham polecenia (masz ~10 sekund)..."
            }
            updateTranscriptUi(promptMsg)

            val delayMs = if (RadioCommander.hasBluetoothHeadsetConnected(app) && !RadioCommander.isCarUiMode(app)) 240L else 70L
            mainHandler.postDelayed({
                if (sessionTokenGen.get() == token) {
                    startRecognizerInternal(app, ListenMode.MANUAL_BUTTON, token)
                }
            }, delayMs)
        }
    }

    fun triggerHeadsetTouchListen(context: Context) {
        val app = context.applicationContext
        init(app)
        RadioCommander.init(app)

        if (isSessionActive && (isListening || isSpeaking)) {
            cancelActiveSession(app)
            return
        }

        val token = sessionTokenGen.incrementAndGet()
        sessionRunning.set(true)
        manualWindowStartedAtMs = SystemClock.elapsedRealtime()
        manualSilentRetriesUsed = 0

        mainHandler.post {
            cancelTimersAndWave()
            runCatching { tts?.stop() }
            isSpeaking = false
            destroyRecognizerOnMain()

            RadioCommander.setAudioDucked(true)
            prepareBluetoothScoIfNeeded(app)
            playCueTone(ToneGenerator.TONE_PROP_BEEP, 100)
            updateTranscriptUi("Słuchawka BT • Słucham polecenia...")

            mainHandler.postDelayed({
                if (sessionTokenGen.get() == token) {
                    startRecognizerInternal(app, ListenMode.HEADSET_TAP, token)
                }
            }, 300L)
        }
    }

    fun onBackgroundWakeDetected(context: Context) {
        val app = context.applicationContext
        init(app)
        RadioCommander.init(app)

        if (!sessionRunning.compareAndSet(false, true)) return
        val token = sessionTokenGen.incrementAndGet()

        mainHandler.post {
            cancelTimersAndWave()
            destroyRecognizerOnMain()
            RadioCommander.setAudioDucked(true)
            if (RadioCommander.hasBluetoothHeadsetConnected(app) && !RadioCommander.isCarUiMode(app)) {
                prepareBluetoothScoIfNeeded(app)
            }
            updateGuardBanner("NASŁUCH HASŁA „JOI”...")
            startRecognizerInternal(app, ListenMode.BACKGROUND_WAKE_CHECK, token)
        }
    }

    fun stopListening(context: Context? = null) {
        cancelActiveSession(context)
    }

    fun cancelActiveSession(context: Context? = null) {
        val c = context?.applicationContext ?: appCtx
        sessionTokenGen.incrementAndGet()
        JoiNluEngine.clearPendingFollowUp()
        mainHandler.post {
            cancelTimersAndWave()
            runCatching { tts?.stop() }
            destroyRecognizerOnMain()
            isListening = false
            isSpeaking = false
            sessionRunning.set(false)
            onVisualizerLevel?.invoke(0.02f, false)
            RadioCommander.setAudioDucked(false)
            if (c != null && RadioCommander.hasBluetoothHeadsetConnected(c)) {
                RadioCommander.scheduleBluetoothA2dpRestoreIfNeeded(c, resumeIfWasPlaying = true)
            }
            updateGuardBanner(if (VoiceGuardService.guardEnabled) "AKTYWNY • POWIEDZ „JOI”" else "WYŁ. • DYFUZJA 3D")
            onStateChanged?.invoke()
        }
    }

    private fun finishSession(
        context: Context?,
        resumeBtIfWasPlaying: Boolean = true,
        closeDrawer: Boolean = false
    ) {
        val c = context?.applicationContext ?: appCtx
        sessionTokenGen.incrementAndGet()
        mainHandler.post {
            cancelTimersAndWave()
            destroyRecognizerOnMain()
            isListening = false
            isSpeaking = false
            sessionRunning.set(false)
            onVisualizerLevel?.invoke(0.02f, false)
            RadioCommander.setAudioDucked(false)
            if (c != null && RadioCommander.hasBluetoothHeadsetConnected(c)) {
                RadioCommander.scheduleBluetoothA2dpRestoreIfNeeded(c, resumeBtIfWasPlaying)
            }
            updateGuardBanner(if (VoiceGuardService.guardEnabled) "AKTYWNY • POWIEDZ „JOI”" else "WYŁ. • DYFUZJA 3D")
            if (closeDrawer) {
                onAutoCloseDrawerRequested?.invoke()
            }
            onStateChanged?.invoke()
        }
    }

    private fun startRecognizerInternal(app: Context, mode: ListenMode, token: Int) {
        if (!SpeechRecognizer.isRecognitionAvailable(app)) {
            updateTranscriptUi("Brak systemowej usługi rozpoznawania mowy Google.")
            finishSession(app)
            return
        }

        destroyRecognizerOnMain()
        peakRmsInCurrentAttempt = 0f
        latestPartialText = ""

        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(app)
        } catch (_: Throwable) {
            finishSession(app)
            return
        }
        speechRecognizer = recognizer
        isListening = true
        onStateChanged?.invoke()

        val maxListenMs = when (mode) {
            ListenMode.MANUAL_BUTTON -> 14_500L
            ListenMode.HEADSET_TAP -> 11_000L
            ListenMode.BACKGROUND_WAKE_CHECK -> 5_800L
            ListenMode.BACKGROUND_FOLLOW_UP -> 10_500L
            ListenMode.DIALOG_FOLLOW_UP -> 11_500L
        }

        val timeoutTask = Runnable {
            if (sessionTokenGen.get() != token) return@Runnable
            val fallbackPartial = latestPartialText.trim()
            destroyRecognizerOnMain()
            isListening = false
            if (fallbackPartial.isNotEmpty()) {
                routeRecognizedCandidates(app, listOf(fallbackPartial), mode, token)
            } else {
                handleSilenceOrNoMatch(app, mode, token)
            }
        }
        listenTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, maxListenMs)

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (sessionTokenGen.get() != token) return
                isListening = true
                onStateChanged?.invoke()
            }

            override fun onBeginningOfSpeech() {
                if (sessionTokenGen.get() != token) return
                peakRmsInCurrentAttempt = peakRmsInCurrentAttempt.coerceAtLeast(4.5f)
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (sessionTokenGen.get() != token) return
                if (rmsdB > peakRmsInCurrentAttempt) peakRmsInCurrentAttempt = rmsdB
                val normLevel = ((rmsdB + 2f) / 12f).coerceIn(0.04f, 1.0f)
                onVisualizerLevel?.invoke(normLevel, false)
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                if (sessionTokenGen.get() != token) return
                onVisualizerLevel?.invoke(0.05f, false)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (sessionTokenGen.get() != token) return
                val part = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (part.isNotBlank()) {
                    latestPartialText = part
                    if (mode != ListenMode.BACKGROUND_WAKE_CHECK) {
                        updateTranscriptUi("„$part...”")
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                if (sessionTokenGen.get() != token) return
                listenTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                val matches = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                destroyRecognizerOnMain()
                isListening = false
                onStateChanged?.invoke()

                val effectiveList = if (matches.isNotEmpty()) matches
                else if (latestPartialText.isNotBlank()) listOf(latestPartialText)
                else emptyList()

                if (effectiveList.isEmpty()) {
                    handleSilenceOrNoMatch(app, mode, token)
                } else {
                    routeRecognizedCandidates(app, effectiveList, mode, token)
                }
            }

            override fun onError(error: Int) {
                if (sessionTokenGen.get() != token) return
                listenTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                val partialFallback = latestPartialText.trim()
                destroyRecognizerOnMain()
                isListening = false
                onStateChanged?.invoke()

                if (partialFallback.isNotEmpty()) {
                    routeRecognizedCandidates(app, listOf(partialFallback), mode, token)
                    return
                }

                val isSilenceError = (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                if (isSilenceError) {
                    handleSilenceOrNoMatch(app, mode, token)
                } else if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY && manualSilentRetriesUsed == 0) {
                    manualSilentRetriesUsed++
                    mainHandler.postDelayed({
                        if (sessionTokenGen.get() == token) startRecognizerInternal(app, mode, token)
                    }, 280L)
                } else {
                    finishSession(app)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val silenceCompleteMs = when (mode) {
            ListenMode.MANUAL_BUTTON -> 3800L
            ListenMode.HEADSET_TAP, ListenMode.BACKGROUND_FOLLOW_UP, ListenMode.DIALOG_FOLLOW_UP -> 3000L
            ListenMode.BACKGROUND_WAKE_CHECK -> 1800L
        }
        val minLengthMs = when (mode) {
            ListenMode.MANUAL_BUTTON -> 9000L
            ListenMode.HEADSET_TAP, ListenMode.BACKGROUND_FOLLOW_UP, ListenMode.DIALOG_FOLLOW_UP -> 6500L
            ListenMode.BACKGROUND_WAKE_CHECK -> 2500L
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, minLengthMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceCompleteMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, (silenceCompleteMs - 700L).coerceAtLeast(1500L))
        }

        try {
            recognizer.startListening(intent)
        } catch (_: Throwable) {
            finishSession(app)
        }
    }

    private fun requiredWakeRmsForCurrentSensitivity(app: Context): Float {
        return when (RadioCommander.getGuardSensitivity(app)) {
            1 -> 6.2f // Bardzo niska (głośne auto)
            2 -> 5.1f // Niska
            3 -> 4.2f // Standardowa
            4 -> 3.1f // Wysoka
            5 -> 2.2f // Maksymalna (cichy pokój)
            else -> 4.2f
        }
    }

    private fun handleSilenceOrNoMatch(app: Context, mode: ListenMode, token: Int) {
        if (sessionTokenGen.get() != token) return

        if (mode == ListenMode.MANUAL_BUTTON) {
            val elapsed = SystemClock.elapsedRealtime() - manualWindowStartedAtMs
            if (elapsed < 8_500L && manualSilentRetriesUsed < 2) {
                manualSilentRetriesUsed++
                updateTranscriptUi("Nadal słucham... powiedz komendę")
                mainHandler.postDelayed({
                    if (sessionTokenGen.get() == token) {
                        startRecognizerInternal(app, ListenMode.MANUAL_BUTTON, token)
                    }
                }, 120L)
                return
            }
            updateTranscriptUi("Nie usłyszałam polecenia.")
            finishSession(app, closeDrawer = false)
            return
        }

        if (mode == ListenMode.BACKGROUND_WAKE_CHECK) {
            val minWakeRms = requiredWakeRmsForCurrentSensitivity(app)
            if (peakRmsInCurrentAttempt >= minWakeRms) {
                promptWakeGreetingAndListenFollowUp(app, token)
            } else {
                finishSession(app)
            }
            return
        }

        if (mode == ListenMode.DIALOG_FOLLOW_UP) {
            updateTranscriptUi("Nie usłyszałam numeru odcinka.")
            finishSession(app, closeDrawer = false)
            return
        }

        if (mode == ListenMode.BACKGROUND_FOLLOW_UP) {
            speak("Do usług.", onDone = { finishSession(app) })
            return
        }

        finishSession(app)
    }

    private fun promptWakeGreetingAndListenFollowUp(app: Context, token: Int) {
        if (sessionTokenGen.get() != token) return
        updateGuardBanner("JOI SŁUCHA ROZKAZU...")
        updateTranscriptUi("Joi: „Tak? Słucham.”")
        playCueTone(ToneGenerator.TONE_PROP_ACK, 80)

        if (canSpeakOutLoud(app)) {
            speakInternal("Tak? Słucham.", keepSessionAlive = true) {
                if (sessionTokenGen.get() != token) return@speakInternal
                mainHandler.postDelayed({
                    if (sessionTokenGen.get() == token) {
                        startRecognizerInternal(app, ListenMode.BACKGROUND_FOLLOW_UP, token)
                    }
                }, 140L)
            }
        } else {
            mainHandler.postDelayed({
                if (sessionTokenGen.get() == token) {
                    startRecognizerInternal(app, ListenMode.BACKGROUND_FOLLOW_UP, token)
                }
            }, 180L)
        }
    }

    private fun routeRecognizedCandidates(app: Context, candidates: List<String>, mode: ListenMode, token: Int) {
        if (sessionTokenGen.get() != token) return

        when (mode) {
            ListenMode.BACKGROUND_WAKE_CHECK -> {
                var matchedWakeCandidate: String? = null
                var strippedCommandAfterWake: String = ""

                for (cand in candidates) {
                    val norm = normalizePl(cand)
                    val wakeCheck = extractWakeWordCommand(norm)
                    if (wakeCheck != null) {
                        matchedWakeCandidate = cand
                        strippedCommandAfterWake = wakeCheck
                        break
                    }
                }

                if (matchedWakeCandidate != null) {
                    if (strippedCommandAfterWake.length >= 3) {
                        updateGuardBanner("JOI WYKONUJE: ${strippedCommandAfterWake.uppercase(Locale.ROOT).take(22)}")
                        executeCommandAsync(
                            app = app,
                            rawCommand = strippedCommandAfterWake,
                            speakFeedback = true,
                            closeDrawerWhenDone = false,
                            wasVoiceInput = true,
                            token = token
                        )
                    } else {
                        promptWakeGreetingAndListenFollowUp(app, token)
                    }
                    return
                }

                val directCmd = candidates.firstOrNull { cand ->
                    val n = normalizePl(cand)
                    directCommandPrefixes.any { pref -> n.startsWith(pref) || n == pref.trim() }
                }
                if (directCmd != null) {
                    updateGuardBanner("JOI WYKONUJE POLECENIE...")
                    executeCommandAsync(
                        app = app,
                        rawCommand = directCmd,
                        speakFeedback = true,
                        closeDrawerWhenDone = false,
                        wasVoiceInput = true,
                        token = token
                    )
                    return
                }

                finishSession(app)
            }

            ListenMode.BACKGROUND_FOLLOW_UP, ListenMode.DIALOG_FOLLOW_UP -> {
                val chosen = stripOptionalWakePrefix(candidates.first())
                updateTranscriptUi("Rozpoznano: „$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = (mode == ListenMode.DIALOG_FOLLOW_UP),
                    wasVoiceInput = true,
                    token = token
                )
            }

            ListenMode.HEADSET_TAP -> {
                val chosen = stripOptionalWakePrefix(candidates.first())
                updateTranscriptUi("Słuchawka BT: „$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = false,
                    wasVoiceInput = true,
                    token = token
                )
            }

            ListenMode.MANUAL_BUTTON -> {
                val chosen = stripOptionalWakePrefix(candidates.first())
                updateTranscriptUi("„$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = true,
                    wasVoiceInput = true,
                    token = token
                )
            }
        }
    }

    private fun extractWakeWordCommand(normText: String): String? {
        if (normText.isBlank()) return null
        val words = normText.split(" ").filter { it.isNotBlank() }
        if (words.isEmpty()) return null

        if (words.size == 1 && words.first() in shortClippedWakeSyllables) {
            return ""
        }
        if (words.size == 2 && words.get(0) in setOf("hej", "halo", "ej") &&
            (words.get(1) in shortClippedWakeSyllables || wakeWordVariants.any { words.get(1).startsWith(it) })
        ) {
            return ""
        }

        for (w in wakeWordVariants) {
            if (normText == w) return ""
            if (normText.startsWith("$w ")) {
                return normText.removePrefix("$w ").trim()
            }
            val idx = normText.indexOf(" $w ")
            if (idx >= 0) {
                return normText.substring(idx + w.length + 2).trim()
            }
            if (normText.endsWith(" $w")) {
                return normText.removeSuffix(" $w").trim()
            }
        }

        if (words.first() in setOf("oj", "aj", "ej", "hej", "halo") && words.size >= 2) {
            return words.drop(1).joinToString(" ")
        }

        return null
    }

    private fun stripOptionalWakePrefix(raw: String): String {
        val norm = normalizePl(raw)
        for (w in wakeWordVariants) {
            if (norm.startsWith("$w ")) {
                return norm.removePrefix("$w ").trim().ifBlank { raw.trim() }
            }
        }
        return raw.trim()
    }

    fun handleTextCommand(context: Context, rawText: String): Boolean =
        handleTextCommand(context, rawText, speakFeedback = true)

    fun handleTextCommand(context: Context, rawText: String, speakFeedback: Boolean): Boolean {
        val cleaned = stripOptionalWakePrefix(rawText)
        if (cleaned.isBlank()) return false
        val app = context.applicationContext
        init(app)
        RadioCommander.init(app)
        val token = sessionTokenGen.incrementAndGet()
        sessionRunning.set(true)
        RadioCommander.setAudioDucked(true)
        updateTranscriptUi("Komenda: „$cleaned”")
        executeCommandAsync(
            app = app,
            rawCommand = cleaned,
            speakFeedback = speakFeedback,
            closeDrawerWhenDone = true,
            wasVoiceInput = false,
            token = token
        )
        return true
    }

    fun speak(text: String) {
        speak(text, null)
    }

    fun speak(text: String, onDone: (() -> Unit)?) {
        val clean = text.trim()
        if (clean.isBlank()) {
            onDone?.invoke()
            return
        }
        val ctx = appCtx
        if (!canSpeakOutLoud(ctx)) {
            onDone?.invoke()
            return
        }
        speakInternal(clean, keepSessionAlive = isSessionActive, onDone = onDone)
    }

    private fun speakInternal(text: String, keepSessionAlive: Boolean, onDone: (() -> Unit)?) {
        val clean = text.trim()
        if (clean.isBlank()) {
            onDone?.invoke()
            return
        }
        val ctx = appCtx
        if (!canSpeakOutLoud(ctx)) {
            onDone?.invoke()
            return
        }

        val completedOnce = AtomicBoolean(false)
        val safeComplete: () -> Unit = {
            if (completedOnce.compareAndSet(false, true)) {
                mainHandler.post {
                    speechWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                    speechWatchdogRunnable = null
                    stopSpeakingWaveAnimation()
                    isSpeaking = false
                    if (!keepSessionAlive) {
                        RadioCommander.setAudioDucked(false)
                    }
                    onStateChanged?.invoke()
                    onDone?.invoke()
                }
            }
        }

        mainHandler.post {
            speechWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
            val safetyMs = (clean.length * 85L + 2400L).coerceIn(2800L, 18_500L)
            val watchdog = Runnable { safeComplete() }
            speechWatchdogRunnable = watchdog
            mainHandler.postDelayed(watchdog, safetyMs)

            if (ctx != null && (!ttsReady || tts == null)) {
                pendingUtterance = clean to safeComplete
                ensureTtsInitialized(ctx)
                return@post
            }

            val engine = tts
            if (engine == null) {
                safeComplete()
                return@post
            }

            RadioCommander.setAudioDucked(true)
            isSpeaking = true
            startSpeakingWaveAnimation()
            onStateChanged?.invoke()

            val uttId = "JOI_${UUID.randomUUID()}"
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == uttId) safeComplete()
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == uttId) safeComplete()
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId == uttId) safeComplete()
                }
            })

            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            val speakResult = runCatching {
                engine.speak(clean, TextToSpeech.QUEUE_FLUSH, params, uttId)
            }.getOrDefault(TextToSpeech.ERROR)

            if (speakResult == TextToSpeech.ERROR) {
                safeComplete()
            }
        }
    }

    private fun executeCommandAsync(
        app: Context,
        rawCommand: String,
        speakFeedback: Boolean,
        closeDrawerWhenDone: Boolean,
        wasVoiceInput: Boolean,
        token: Int
    ) {
        ioScope.launch {
            val outcome = runCatching {
                JoiNluEngine.execute(app, rawCommand)
            }.getOrElse {
                JoiNluEngine.NluOutcome("Wystąpił błąd wykonania polecenia.", resumeBtPlayback = true)
            }

            withContext(Dispatchers.Main) {
                if (sessionTokenGen.get() != token) return@withContext
                updateTranscriptUi(outcome.spokenReply)

                // Jeśli Joi zadała pytanie uzupełniające („Który wybierasz?”), po wypowiedzeniu listy otwiera mikrofon!
                if (outcome.expectFollowUpAnswer) {
                    if (speakFeedback && outcome.spokenReply.isNotBlank() && canSpeakOutLoud(app)) {
                        speakInternal(outcome.spokenReply, keepSessionAlive = true) {
                            if (sessionTokenGen.get() != token) return@speakInternal
                            playCueTone(ToneGenerator.TONE_PROP_ACK, 80)
                            mainHandler.postDelayed({
                                if (sessionTokenGen.get() == token) {
                                    startRecognizerInternal(app, ListenMode.DIALOG_FOLLOW_UP, token)
                                }
                            }, 160L)
                        }
                    } else if (wasVoiceInput) {
                        playCueTone(ToneGenerator.TONE_PROP_ACK, 80)
                        mainHandler.postDelayed({
                            if (sessionTokenGen.get() == token) {
                                startRecognizerInternal(app, ListenMode.DIALOG_FOLLOW_UP, token)
                            }
                        }, 220L)
                    } else {
                        // Przy wpisaniu tekstu z wyciszonym głosem zostawiamy otwartą szufladkę, aby użytkownik wpisał numer wyboru
                        finishSession(
                            context = app,
                            resumeBtIfWasPlaying = outcome.resumeBtPlayback,
                            closeDrawer = false
                        )
                    }
                    return@withContext
                }

                if (speakFeedback && outcome.spokenReply.isNotBlank() && canSpeakOutLoud(app)) {
                    speakInternal(outcome.spokenReply, keepSessionAlive = true) {
                        finishSession(
                            context = app,
                            resumeBtIfWasPlaying = outcome.resumeBtPlayback,
                            closeDrawer = closeDrawerWhenDone
                        )
                    }
                } else {
                    finishSession(
                        context = app,
                        resumeBtIfWasPlaying = outcome.resumeBtPlayback,
                        closeDrawer = closeDrawerWhenDone
                    )
                }
            }
        }
    }

    private fun startSpeakingWaveAnimation() {
        stopSpeakingWaveAnimation()
        var phase = 0
        val task = object : Runnable {
            override fun run() {
                if (!isSpeaking) return
                phase++
                val wave = 0.28f + 0.42f * abs(sin(phase * 0.45f))
                onVisualizerLevel?.invoke(wave.coerceIn(0.15f, 0.92f), true)
                mainHandler.postDelayed(this, 65L)
            }
        }
        speakingWaveRunnable = task
        mainHandler.post(task)
    }

    private fun stopSpeakingWaveAnimation() {
        speakingWaveRunnable?.let { mainHandler.removeCallbacks(it) }
        speakingWaveRunnable = null
    }

    private fun cancelTimersAndWave() {
        listenTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        listenTimeoutRunnable = null
        speechWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        speechWatchdogRunnable = null
        stopSpeakingWaveAnimation()
    }

    private fun destroyRecognizerOnMain() {
        val r = speechRecognizer ?: return
        speechRecognizer = null
        runCatching { r.setRecognitionListener(null) }
        runCatching { r.cancel() }
        runCatching { r.destroy() }
    }

    private fun updateTranscriptUi(txt: String) {
        lastTranscript = txt
        mainHandler.post {
            onTranscriptChanged?.invoke(txt)
            onStateChanged?.invoke()
        }
    }

    private fun updateGuardBanner(txt: String) {
        mainHandler.post {
            RadioCommander.guardStatusText = txt
            RadioCommander.onStateChanged?.invoke()
        }
    }
}
