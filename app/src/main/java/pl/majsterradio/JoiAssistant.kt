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

object JoiAssistant {

    private enum class ListenMode {
        MANUAL_BUTTON,
        HEADSET_TAP,
        BACKGROUND_WAKE_CHECK,
        BACKGROUND_FOLLOW_UP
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
        "wlacz ", "odtworz ", "pusc ", "przelacz ", "zmien stacje", "zmien jakosc",
        "nastepna stacja", "poprzeczna stacja", "poprzednia stacja", "nastepne radio", "poprzednie radio",
        "zatrzymaj", "stop", "pauza", "wznow", "graj dalej", "kontynuuj",
        "glosniej", "ciszej", "glosnosc ", "przewin ", "cofnij ", "do przodu", "do tylu",
        "przyspiesz", "zwolnij", "predkosc ", "dodaj do ulubionych", "ulubione", "ramowka", "co jest grane", "co leci"
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appCtx = app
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
            updateTranscriptUi("Słucham polecenia (masz ~10 sekund)...")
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
        }

        val timeoutTask = Runnable {
            if (sessionTokenGen.get() != token) return@Runnable
            val fallbackPartial = latestPartialText.trim()
            destroyRecognizerOnMain()
            isListening = false
            if (fallbackPartial.length >= 2) {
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

                if (partialFallback.length >= 2) {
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
            ListenMode.HEADSET_TAP, ListenMode.BACKGROUND_FOLLOW_UP -> 3000L
            ListenMode.BACKGROUND_WAKE_CHECK -> 1800L
        }
        val minLengthMs = when (mode) {
            ListenMode.MANUAL_BUTTON -> 9000L
            ListenMode.HEADSET_TAP, ListenMode.BACKGROUND_FOLLOW_UP -> 6500L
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

    private fun handleSilenceOrNoMatch(app: Context, mode: ListenMode, token: Int) {
        if (sessionTokenGen.get() != token) return

        // 1. Przycisk ręczny Joi: podtrzymujemy nasłuch do pełnych ~9.5 sekund, jeśli użytkownik zastanawia się nad komendą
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

        // 2. Tryb Tło: jeśli użytkownik powiedział krótkie „Joi!” (słownik Google pl-PL czasem zwraca NO_MATCH dla obcego imienia „Joi”, ale mikrofon widział wyraźny głos!)
        if (mode == ListenMode.BACKGROUND_WAKE_CHECK) {
            if (peakRmsInCurrentAttempt >= 4.2f) {
                promptWakeGreetingAndListenFollowUp(app, token)
            } else {
                finishSession(app)
            }
            return
        }

        // 3. Drugi krok w Trybie Tło lub słuchawka BT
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
                // Szukamy wariantu ze słowem „Joi” lub bezpośrednią komendą po polsku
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
                            closeDrawerWhenDone = false
                        )
                    } else {
                        // Powiedziano samo „Joi!” -> Joi odpowiada na głos „Tak? Słucham.” i czeka na polecenie
                        promptWakeGreetingAndListenFollowUp(app, token)
                    }
                    return
                }

                // Sprawdzenie, czy pierwsza sylaba „Joi” została ucięta przy przełączaniu mikrofonu, ale reszta to wyraźny rozkaz (np. „włącz Radio 357”)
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
                        closeDrawerWhenDone = false
                    )
                    return
                }

                // Przypadkowa rozmowa w tle bez słowa „Joi” -> cichy powrót do odtwarzania
                finishSession(app)
            }

            ListenMode.BACKGROUND_FOLLOW_UP -> {
                val chosen = stripOptionalWakePrefix(candidates.first())
                updateTranscriptUi("Rozpoznano: „$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = false
                )
            }

            ListenMode.HEADSET_TAP -> {
                val chosen = stripOptionalWakePrefix(candidates.first())
                updateTranscriptUi("Słuchawka BT: „$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = false
                )
            }

            ListenMode.MANUAL_BUTTON -> {
                val chosen = stripOptionalWakePrefix(candidates.first())
                updateTranscriptUi("„$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = true
                )
            }
        }
    }

    private fun extractWakeWordCommand(normText: String): String? {
        if (normText.isBlank()) return null
        val words = normText.split(" ").filter { it.isNotBlank() }
        if (words.isEmpty()) return null

        // 1. Krótkie 1-słowowe zawołanie (np. „joi”, „dżoj”, lub przycięte „oj” / „hej”)
        if (words.size == 1 && words.first() in shortClippedWakeSyllables) {
            return ""
        }
        if (words.size == 2 && words.get(0) in setOf("hej", "halo", "ej") &&
            (words.get(1) in shortClippedWakeSyllables || wakeWordVariants.any { words.get(1).startsWith(it) })
        ) {
            return ""
        }

        // 2. Pełne dopasowanie wariantów „joi” na początku lub w środku zdania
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

        // 3. Przycięte „oj” / „ej” + rozkaz (np. „oj wlacz tok fm”)
        if (words.first() in setOf("oj", "aj", "ej", "hej", "halo") && words.size >= 2) {
            val rest = words.drop(1).joinToString(" ")
            return rest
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
        sessionRunning.set(true)
        RadioCommander.setAudioDucked(true)
        updateTranscriptUi("Komenda: „$cleaned”")
        executeCommandAsync(
            app = app,
            rawCommand = cleaned,
            speakFeedback = speakFeedback,
            closeDrawerWhenDone = true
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
            val safetyMs = (clean.length * 85L + 2400L).coerceIn(2800L, 9500L)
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
        closeDrawerWhenDone: Boolean
    ) {
        ioScope.launch {
            val outcome = runCatching {
                parseAndExecuteCommand(app, rawCommand)
            }.getOrElse {
                CommandOutcome("Wystąpił błąd wykonania polecenia.", resumeBtPlayback = true)
            }

            withContext(Dispatchers.Main) {
                updateTranscriptUi(outcome.spokenReply)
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

    private data class CommandOutcome(
        val spokenReply: String,
        val resumeBtPlayback: Boolean = true
    )

    private suspend fun parseAndExecuteCommand(app: Context, rawText: String): CommandOutcome {
        val norm = normalizePl(rawText)
        if (norm.isBlank()) return CommandOutcome("Nie zrozumiałam polecenia.")

        // 1. Zatrzymywanie / Pauza
        if (norm in setOf("stop", "pauza", "zatrzymaj", "cisza", "wylacz", "zatrzymaj odtwarzanie", "wstrzymaj")) {
            withContext(Dispatchers.Main) { RadioCommander.pause(app) }
            return CommandOutcome("Zatrzymuję odtwarzanie.", resumeBtPlayback = false)
        }

        // 2. Wznawianie
        if (norm in setOf("graj", "wznow", "start", "kontynuuj", "graj dalej", "odtwarzaj")) {
            withContext(Dispatchers.Main) { RadioCommander.resume(app) }
            return CommandOutcome("Wznawiam odtwarzanie.", resumeBtPlayback = true)
        }

        // 3. Następna / poprzednia stacja
        if (norm.contains("nastepn") && (norm.contains("stacj") || norm.contains("radi") || norm == "nastepna" || norm == "dalej")) {
            withContext(Dispatchers.Main) { RadioCommander.nextRadioPreset(speakConfirm = false) }
            val title = RadioCommander.currentStationTitle
            return CommandOutcome("Przełączam na $title.")
        }
        if (norm.contains("poprzedni") && (norm.contains("stacj") || norm.contains("radi") || norm == "poprzednia")) {
            withContext(Dispatchers.Main) { RadioCommander.prevRadioPreset(speakConfirm = false) }
            val title = RadioCommander.currentStationTitle
            return CommandOutcome("Wracam do $title.")
        }

        // 4. Zmiana jakości strumienia
        if (norm.contains("jakosc") || norm.contains("bitrate") || norm.contains("strumien hd")) {
            val badge = withContext(Dispatchers.Main) { RadioCommander.cycleStreamQuality() }
            return CommandOutcome("Przełączam jakość strumienia na $badge.")
        }

        // 5. Ulubione
        if (norm.contains("ulubion") && (norm.contains("dodaj") || norm.contains("usun") || norm.contains("zapisz"))) {
            val added = withContext(Dispatchers.Main) { RadioCommander.toggleCurrentItemFavorite(app) }
            return if (added) CommandOutcome("Dodano do ulubionych.") else CommandOutcome("Usunięto z ulubionych.")
        }

        // 6. Ramówka / Co jest grane / Która godzina
        if (norm.contains("co leci") || norm.contains("co jest grane") || norm.contains("jaka audycja") || norm.contains("ramowk")) {
            return if (RadioCommander.isPodcastMode) {
                val pod = RadioCommander.currentPodcastPreset?.name.orEmpty()
                val ep = RadioCommander.currentEpisode?.title.orEmpty()
                CommandOutcome("Słuchasz podcastu $pod, odcinek: ${ep.take(70)}.")
            } else {
                val st = RadioCommander.currentStationTitle
                val rds = RadioCommander.liveRdsTrack
                if (rds.isNotBlank()) CommandOutcome("Na antenie $st teraz: $rds.")
                else CommandOutcome("Słuchasz stacji $st na żywo.")
            }
        }

        // 7. Głośność
        if (norm.contains("glosniej") || norm.contains("podglos")) {
            withContext(Dispatchers.Main) { RadioCommander.adjustVolumeByStep(app, up = true) }
            return CommandOutcome("Podgłaśniam.")
        }
        if (norm.contains("ciszej") || norm.contains("przycisz") || norm.contains("scisz")) {
            withContext(Dispatchers.Main) { RadioCommander.adjustVolumeByStep(app, up = false) }
            return CommandOutcome("Ściszam.")
        }
        Regex("glosnosc.*?(\\d{1,3})").find(norm)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { pct ->
            withContext(Dispatchers.Main) { RadioCommander.adjustVolumePercent(pct) }
            return CommandOutcome("Ustawiam głośność na ${pct.coerceIn(5, 100)} procent.")
        }

        // 8. Przewijanie podcastu (np. „przewiń 5 minut”, „cofnij 30 sekund”)
        if (norm.contains("przewin") || norm.contains("cofnij") || norm.contains("do przodu") || norm.contains("do tylu")) {
            val backward = norm.contains("cofnij") || norm.contains("do tylu") || norm.contains("wstecz")
            val num = Regex("(\\d+)").find(norm)?.groupValues?.getOrNull(1)?.toLongOrNull()
            val deltaMs = when {
                num != null && norm.contains("sek") -> num * 1000L
                num != null && norm.contains("godz") -> num * 3_600_000L
                num != null -> num * 60_000L
                else -> if (backward) 15_000L else 30_000L
            }
            val signed = if (backward) -deltaMs else deltaMs
            withContext(Dispatchers.Main) { RadioCommander.seekRelativeMs(signed) }
            val label = if (backward) "Cofam nagranie." else "Przewijam do przodu."
            return CommandOutcome(label)
        }

        // 9. Prędkość odtwarzania podcastu
        if (norm.contains("przyspiesz") || norm.contains("zwolnij") || norm.contains("predkosc") || norm.contains("tempo")) {
            val targetSpeed = when {
                norm.contains("2") && norm.contains("0") -> 2.0f
                norm.contains("poltora") || norm.contains("1 5") -> 1.5f
                norm.contains("1 25") || norm.contains("przyspiesz") -> 1.25f
                norm.contains("zwolnij") || norm.contains("0 8") -> 0.85f
                else -> 1.0f
            }
            withContext(Dispatchers.Main) { RadioCommander.setPlaybackSpeed(targetSpeed) }
            return CommandOutcome("Ustawiam prędkość odtwarzania na $targetSpeed.")
        }

        // 10. Wznów ostatni podcast
        if (norm.contains("ostatni podcast") || (norm.contains("wznow") && norm.contains("podcast"))) {
            val ok = withContext(Dispatchers.Main) { RadioCommander.resumeLastPodcast(app, speakConfirm = false) }
            return if (ok) CommandOutcome("Wznawiam ostatnio słuchany podcast.")
            else CommandOutcome("Brak zapisanego podcastu w historii.")
        }

        // Oczyszczenie frazy docelowej
        val wantsPodcastExplicitly = norm.contains("podcast") || norm.contains("odcinek") || norm.contains("audycj")
        val wantsRadioExplicitly = norm.contains("radio") || norm.contains("stacj") || norm.contains("fm")
        val episodeNumberMatch = Regex("(?:odcinek|nr|numer)\\s*(\\d{1,4})").find(norm)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val cleanQuery = norm
            .replace(Regex("^(wlacz|odtworz|pusc|posluchaj|zagraj|znajdz|szukaj|poprosze|chce)\\s+"), "")
            .replace(Regex("(?:odcinek|nr|numer)\\s*\\d{1,4}"), "")
            .replace("najnowszy odcinek", "")
            .replace("ostatni odcinek", "")
            .trim()
            .ifBlank { norm }

        val targetWithoutType = cleanQuery
            .replace(Regex("^(podcast|radio|stacje|stacja|kanal)\\s+"), "")
            .trim()
            .ifBlank { cleanQuery }

        // 11. Dopasowanie podcastu (lokalne + znane z katalogu + iTunes PL)
        if (!wantsRadioExplicitly || wantsPodcastExplicitly || norm.contains("radio naukowe")) {
            val knownPods = OnlineCatalogRepository.getAllKnownPodcastsMerged(app)
            var matchedPod = knownPods.firstOrNull { p ->
                val pn = normalizePl(p.name)
                pn == targetWithoutType || pn.contains(targetWithoutType) || targetWithoutType.contains(pn) ||
                    p.keywords.any { k -> k.length >= 3 && (targetWithoutType.contains(k) || k.contains(targetWithoutType)) }
            }

            if (matchedPod == null && wantsPodcastExplicitly) {
                matchedPod = OnlineCatalogRepository.searchItunesPodcastsOnline(targetWithoutType, limit = 5, strictPolishOnly = true).firstOrNull()
            }

            if (matchedPod != null) {
                val eps = RadioCommander.fetchPodcastEpisodesList(matchedPod, maxCount = 80)
                if (eps.isNotEmpty()) {
                    val chosenEp = if (episodeNumberMatch != null) {
                        val numStr = episodeNumberMatch.toString()
                        eps.firstOrNull { it.title.contains("#$numStr") || normalizePl(it.title).contains(" $numStr ") || it.title.startsWith(numStr) }
                            ?: eps.getOrNull((episodeNumberMatch - 1).coerceAtLeast(0))
                            ?: eps.first()
                    } else {
                        eps.first()
                    }
                    withContext(Dispatchers.Main) {
                        RadioCommander.playPodcastEpisode(matchedPod, chosenEp, autoResume = true, speakConfirm = false)
                    }
                    return CommandOutcome("Włączam podcast ${matchedPod.name}.")
                }
            }
        }

        // 12. Dopasowanie stacji radiowej z katalogu głównego
        val matchedPresetRadio = Catalog.radios.firstOrNull { r ->
            val rn = normalizePl(r.name)
            rn == cleanQuery || rn == targetWithoutType || rn.contains(targetWithoutType) ||
                r.keywords.any { k -> k.length >= 3 && (cleanQuery.contains(k) || targetWithoutType == k) }
        }
        if (matchedPresetRadio != null) {
            withContext(Dispatchers.Main) {
                RadioCommander.playRadioPreset(matchedPresetRadio, speakConfirm = false)
            }
            return CommandOutcome("Włączam ${matchedPresetRadio.name}.")
        }

        // 13. Wyszukanie w polskich stacjach online (Radio-Browser)
        val onlineRadioHits = RadioCommander.searchRadioBrowserStations(targetWithoutType, limit = 6)
        if (onlineRadioHits.isNotEmpty() && !wantsPodcastExplicitly) {
            val bestRadio = onlineRadioHits.first()
            val prepared = RadioCommander.prepareOnlineRadioStateForAuto(bestRadio.name, bestRadio.subtitle, bestRadio.streamUrl, bestRadio.artworkUrl)
            withContext(Dispatchers.Main) {
                val exo = RadioCommander.ensurePlayer(app)
                exo.setMediaItem(prepared)
                exo.prepare()
                exo.play()
                RadioCommander.notifyUiState(app)
            }
            return CommandOutcome("Włączam stację ${bestRadio.name}.")
        }

        // 14. Ostateczny fallback: sprawdzenie w iTunes Podcastach PL (gdy użytkownik podał sam tytuł podcastu bez słowa „podcast”)
        val onlinePods = OnlineCatalogRepository.searchItunesPodcastsOnline(targetWithoutType, limit = 4, strictPolishOnly = true)
        if (onlinePods.isNotEmpty()) {
            val pod = onlinePods.first()
            val eps = RadioCommander.fetchPodcastEpisodesList(pod, maxCount = 30)
            if (eps.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastEpisode(pod, eps.first(), autoResume = true, speakConfirm = false)
                }
                return CommandOutcome("Włączam podcast ${pod.name}.")
            }
        }

        return CommandOutcome("Nie znalazłam stacji ani podcastu o nazwie $targetWithoutType.")
    }

    private fun startSpeakingWaveAnimation() {
        stopSpeakingWaveAnimation()
        var phase = 0
        val task = object : Runnable {
            override fun run() {
                if (!isSpeaking) return
                phase++
                val wave = 0.28f + 0.42f * kotlin.math.abs(kotlin.math.sin(phase * 0.45f))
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
