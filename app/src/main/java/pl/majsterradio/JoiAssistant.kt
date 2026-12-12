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
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

object JoiAssistant {

    private enum class ListenMode {
        MANUAL_BUTTON,
        HEADSET_TAP,
        BACKGROUND_WAKE_CHECK,
        BACKGROUND_FOLLOW_UP
    }

    private data class CommandOutcome(
        val spokenReply: String,
        val resumeBtPlayback: Boolean = true,
        val expectFollowUpAnswer: Boolean = false
    )

    private data class SavedAliasEntry(
        val aliasKey: String,
        val displayAlias: String,
        val isPodcast: Boolean,
        val targetName: String,
        val subtitle: String,
        val url: String,
        val artworkUrl: String,
        val itunesId: String,
        val resumeLastStarted: Boolean,
        val updatedAt: Long
    )

    private data class PendingChoiceSession(
        val podcast: PodcastPreset,
        val episodes: List<EpisodeItem>,
        val createdAtRealtimeMs: Long
    )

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
    private var sleepTimerRunnable: Runnable? = null
    @Volatile private var sleepTimerTargetEpochMs: Long = 0L

    @Volatile private var manualWindowStartedAtMs: Long = 0L
    @Volatile private var manualSilentRetriesUsed: Int = 0
    @Volatile private var peakRmsInCurrentAttempt: Float = 0f
    @Volatile private var latestPartialText: String = ""
    @Volatile private var pendingChoiceSession: PendingChoiceSession? = null

    private val wakeWordVariants = listOf(
        "joi", "joy", "dzoj", "dzoi", "czoj", "czoi", "zoj", "zoi",
        "choj", "jola", "joe", "dzo", "hej joi", "hej joy", "halo joi"
    )

    private val shortClippedWakeSyllables = setOf(
        "joi", "joy", "dzoj", "dzoi", "czoj", "zoj", "zoi", "oj", "aj", "ej", "hej", "halo", "sluchaj"
    )

    private val directCommandPrefixes = listOf(
        "wlacz ", "odtworz ", "pusc ", "przelacz ", "zmien ", "ustaw ", "zapamietaj ",
        "nastepna stacja", "poprzednia stacja", "nastepne radio", "poprzednie radio",
        "zatrzymaj", "stop", "pauza", "wznow", "graj dalej", "kontynuuj",
        "glosniej", "ciszej", "daj glosniej", "daj ciszej", "scisz", "przycisz", "wycisz", "odcisz", "glosnosc ",
        "przewin ", "cofnij ", "skocz do ", "do przodu", "do tylu",
        "przyspiesz", "zwolnij", "predkosc ", "dodaj do ulubionych", "ulubione", "ramowka", "co jest grane", "co leci"
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appCtx = app
        LocalBrain512.ensureLoaded(app)
        ensureTtsInitialized(app)
    }

    private fun formatIdleGuardBanner(): String {
        return if (VoiceGuardService.guardEnabled) {
            "AKTYWNY (CZUŁOŚĆ ${VoiceGuardService.guardSensitivity}/5) • POWIEDZ „JOI”"
        } else {
            "WYŁ. • DYFUZJA 3D"
        }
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
            updateGuardBanner(formatIdleGuardBanner())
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
            updateGuardBanner(formatIdleGuardBanner())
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
            ListenMode.BACKGROUND_FOLLOW_UP -> 11_500L
        }

        val timeoutTask = Runnable {
            if (sessionTokenGen.get() != token) return@Runnable
            val fallbackPartial = latestPartialText.trim()
            destroyRecognizerOnMain()
            isListening = false
            if (fallbackPartial.isNotBlank()) {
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

                val effectiveList = when {
                    matches.isNotEmpty() -> matches
                    latestPartialText.isNotBlank() -> listOf(latestPartialText)
                    else -> emptyList()
                }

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

                if (partialFallback.isNotBlank()) {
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
            ListenMode.HEADSET_TAP, ListenMode.BACKGROUND_FOLLOW_UP -> 3200L
            ListenMode.BACKGROUND_WAKE_CHECK -> 1800L
        }
        val minLengthMs = when (mode) {
            ListenMode.MANUAL_BUTTON -> 9000L
            ListenMode.HEADSET_TAP, ListenMode.BACKGROUND_FOLLOW_UP -> 7000L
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
            val wakeDbThreshold = VoiceGuardService.getWakeRmsDbThreshold(RadioCommander.getGuardSensitivity(app))
            if (peakRmsInCurrentAttempt >= wakeDbThreshold) {
                promptWakeGreetingAndListenFollowUp(app, token)
            } else {
                finishSession(app)
            }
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
                var strippedCommandAfterWake = ""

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
                    if (strippedCommandAfterWake.length >= 2) {
                        updateGuardBanner("JOI WYKONUJE: ${strippedCommandAfterWake.uppercase(Locale.ROOT).take(22)}")
                        executeCommandAsync(
                            app = app,
                            rawCommand = strippedCommandAfterWake,
                            speakFeedback = true,
                            closeDrawerWhenDone = false,
                            sessionToken = token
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
                        sessionToken = token
                    )
                    return
                }

                finishSession(app)
            }

            ListenMode.BACKGROUND_FOLLOW_UP -> {
                val chosen = stripOptionalWakePrefix(candidates.first())
                updateTranscriptUi("Rozpoznano: „$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = false,
                    sessionToken = token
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
                    sessionToken = token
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
                    sessionToken = token
                )
            }
        }
    }

    private fun extractWakeWordCommand(normText: String): String? {
        if (normText.isBlank()) return null
        val words = normText.split(" ").filter { it.isNotBlank() }
        if (words.isEmpty()) return null

        if (words.size == 1 && words.first() in shortClippedWakeSyllables) return ""
        if (words.size == 2 && words.get(0) in setOf("hej", "halo", "ej") &&
            (words.get(1) in shortClippedWakeSyllables || wakeWordVariants.any { words.get(1).startsWith(it) })
        ) {
            return ""
        }

        for (w in wakeWordVariants) {
            if (normText == w) return ""
            if (normText.startsWith("$w ")) return normText.removePrefix("$w ").trim()
            val idx = normText.indexOf(" $w ")
            if (idx >= 0) return normText.substring(idx + w.length + 2).trim()
            if (normText.endsWith(" $w")) return normText.removeSuffix(" $w").trim()
        }

        if (words.first() in setOf("oj", "aj", "ej", "hej", "halo") && words.size >= 2) {
            return words.drop(1).joinToString(" ")
        }
        return null
    }

    private fun stripOptionalWakePrefix(raw: String): String {
        val trimmed = raw.trim()
        val norm = normalizePl(trimmed)
        for (w in wakeWordVariants) {
            if (norm.startsWith("$w ")) {
                return norm.removePrefix("$w ").trim().ifBlank { trimmed }
            }
        }
        return trimmed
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
            sessionToken = token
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
            val safetyMs = (clean.length * 85L + 2600L).coerceIn(3000L, 14_000L)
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
        sessionToken: Int
    ) {
        ioScope.launch {
            val outcome = runCatching {
                parseAndExecuteSmartCommand(app, rawCommand)
            }.getOrElse {
                CommandOutcome("Wystąpił błąd wykonania polecenia.", resumeBtPlayback = true)
            }

            withContext(Dispatchers.Main) {
                updateTranscriptUi(outcome.spokenReply)

                if (outcome.expectFollowUpAnswer) {
                    val reopenMicAfterQuestion = {
                        val followToken = sessionTokenGen.incrementAndGet()
                        sessionRunning.set(true)
                        mainHandler.postDelayed({
                            if (sessionTokenGen.get() == followToken) {
                                playCueTone(ToneGenerator.TONE_PROP_ACK, 75)
                                startRecognizerInternal(app, ListenMode.BACKGROUND_FOLLOW_UP, followToken)
                            }
                        }, 180L)
                    }
                    if (speakFeedback && outcome.spokenReply.isNotBlank() && canSpeakOutLoud(app)) {
                        speakInternal(outcome.spokenReply, keepSessionAlive = true) {
                            if (sessionTokenGen.get() == sessionToken) {
                                reopenMicAfterQuestion()
                            }
                        }
                    } else {
                        reopenMicAfterQuestion()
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

    // =========================================================================
    // NATYWNY SILNIK NLU K-2049 + PAMIĘĆ 512 KB ("k2049_joi_brain_v1")
    // =========================================================================

    private object LocalBrain512 {
        private const val PREFS_NAME = "k2049_joi_brain_v1"
        private const val KEY_ALIASES = "aliases_v2"
        private const val KEY_HABITS = "habits_v2"
        private const val MAX_BYTES = 512 * 1024
        private const val MAX_ALIASES = 220
        private const val MAX_HABITS = 450

        private val aliasesMap = ConcurrentHashMap<String, SavedAliasEntry>()
        private val habitsMap = ConcurrentHashMap<String, Int>()
        @Volatile private var loaded = false

        fun ensureLoaded(context: Context) {
            if (loaded) return
            synchronized(this) {
                if (loaded) return
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                runCatching {
                    val rawAliases = prefs.getString(KEY_ALIASES, null)
                    if (!rawAliases.isNullOrBlank()) {
                        val arr = JSONArray(rawAliases)
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val key = o.optString("k").trim()
                            val target = o.optString("tn").trim()
                            if (key.isNotBlank() && target.isNotBlank()) {
                                aliasesMap.put(
                                    key,
                                    SavedAliasEntry(
                                        aliasKey = key,
                                        displayAlias = o.optString("da", key),
                                        isPodcast = o.optBoolean("pod", true),
                                        targetName = target,
                                        subtitle = o.optString("sub", ""),
                                        url = o.optString("url", ""),
                                        artworkUrl = o.optString("art", ""),
                                        itunesId = o.optString("id", ""),
                                        resumeLastStarted = o.optBoolean("res", true),
                                        updatedAt = o.optLong("ts", 0L)
                                    )
                                )
                            }
                        }
                    }
                }
                runCatching {
                    val rawHabits = prefs.getString(KEY_HABITS, null)
                    if (!rawHabits.isNullOrBlank()) {
                        val obj = JSONObject(rawHabits)
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            habitsMap.put(k, obj.optInt(k, 1).coerceAtLeast(1))
                        }
                    }
                }
                loaded = true
            }
        }

        fun saveAlias(context: Context, entry: SavedAliasEntry) {
            ensureLoaded(context)
            aliasesMap.put(entry.aliasKey, entry)
            persistTrimmedTo512Kb(context)
        }

        fun removeAlias(context: Context, rawAlias: String): Boolean {
            ensureLoaded(context)
            val norm = normalizePl(rawAlias)
            val directRemoved = aliasesMap.remove(norm) != null
            if (directRemoved) {
                persistTrimmedTo512Kb(context)
                return true
            }
            val stemKey = aliasesMap.keys.firstOrNull { stemPhrase(it) == stemPhrase(norm) }
            if (stemKey != null) {
                aliasesMap.remove(stemKey)
                persistTrimmedTo512Kb(context)
                return true
            }
            return false
        }

        fun matchAliasInQuery(context: Context, normTargetQuery: String): Pair<SavedAliasEntry, String>? {
            ensureLoaded(context)
            if (normTargetQuery.isBlank() || aliasesMap.isEmpty()) return null

            val sortedAliases = aliasesMap.values.sortedByDescending { it.aliasKey.length }
            val queryWords = normTargetQuery.split(" ").filter { it.isNotBlank() }
            if (queryWords.isEmpty()) return null

            for (entry in sortedAliases) {
                val ak = entry.aliasKey
                if (normTargetQuery == ak) return entry to ""
                if (normTargetQuery.startsWith("$ak ")) {
                    return entry to normTargetQuery.removePrefix("$ak ").trim()
                }

                val aliasWords = ak.split(" ").filter { it.isNotBlank() }
                if (aliasWords.isNotEmpty() && queryWords.size >= aliasWords.size) {
                    var allMatch = true
                    for (idx in aliasWords.indices) {
                        val qw = queryWords.get(idx)
                        val aw = aliasWords.get(idx)
                        val sameOrInflected = (qw == aw) ||
                            (stemWord(qw) == stemWord(aw) && stemWord(aw).length >= 3) ||
                            (aw.length >= 5 && levenshtein(qw, aw) <= 1)
                        if (!sameOrInflected) {
                            allMatch = false
                            break
                        }
                    }
                    if (allMatch) {
                        val remainder = queryWords.drop(aliasWords.size).joinToString(" ").trim()
                        return entry to remainder
                    }
                }
            }
            return null
        }

        fun recordPlayHabit(context: Context, isPodcast: Boolean, title: String) {
            if (title.isBlank()) return
            ensureLoaded(context)
            val bucket = currentDayBucket()
            val prefix = if (isPodcast) "P" else "R"
            val key = "$bucket|$prefix|${title.trim()}"
            val nextCount = (habitsMap.get(key) ?: 0) + 1
            habitsMap.put(key, nextCount)
            persistTrimmedTo512Kb(context)
        }

        fun findTopHabit(context: Context, wantPodcast: Boolean?): Pair<Boolean, String>? {
            ensureLoaded(context)
            if (habitsMap.isEmpty()) return null
            val bucket = currentDayBucket()
            var bestKey: String? = null
            var bestScore = -1

            for ((k, count) in habitsMap.entries) {
                val parts = k.split("|")
                if (parts.size < 3) continue
                val isPod = (parts.get(1) == "P")
                if (wantPodcast != null && wantPodcast != isPod) continue
                val timeBonus = if (parts.get(0) == bucket) 3 else 1
                val score = count * timeBonus
                if (score > bestScore) {
                    bestScore = score
                    bestKey = k
                }
            }
            val chosen = bestKey ?: return null
            val p = chosen.split("|")
            return (p.get(1) == "P") to p.drop(2).joinToString("|")
        }

        private fun currentDayBucket(): String {
            val h = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).get(Calendar.HOUR_OF_DAY)
            return when (h) {
                in 5..10 -> "MORN"
                in 11..17 -> "DAY"
                else -> "EVE"
            }
        }

        private fun persistTrimmedTo512Kb(context: Context) {
            runCatching {
                var aliasList = aliasesMap.values.sortedByDescending { it.updatedAt }.take(MAX_ALIASES)
                var habitEntries = habitsMap.entries.sortedByDescending { it.value }.take(MAX_HABITS)

                var aliasesJson = serializeAliases(aliasList)
                var habitsJson = serializeHabits(habitEntries)

                while ((aliasesJson.toByteArray(Charsets.UTF_8).size + habitsJson.toByteArray(Charsets.UTF_8).size) > MAX_BYTES &&
                    (aliasList.size > 10 || habitEntries.size > 10)
                ) {
                    if (habitEntries.size > 20) {
                        habitEntries = habitEntries.take((habitEntries.size * 3) / 4)
                        habitsJson = serializeHabits(habitEntries)
                    } else if (aliasList.size > 10) {
                        aliasList = aliasList.take((aliasList.size * 3) / 4)
                        aliasesJson = serializeAliases(aliasList)
                    } else break
                }

                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_ALIASES, aliasesJson)
                    .putString(KEY_HABITS, habitsJson)
                    .apply()
            }
        }

        private fun serializeAliases(list: List<SavedAliasEntry>): String {
            val arr = JSONArray()
            for (e in list) {
                arr.put(
                    JSONObject().apply {
                        put("k", e.aliasKey)
                        put("da", e.displayAlias)
                        put("pod", e.isPodcast)
                        put("tn", e.targetName)
                        put("sub", e.subtitle)
                        put("url", e.url)
                        put("art", e.artworkUrl)
                        put("id", e.itunesId)
                        put("res", e.resumeLastStarted)
                        put("ts", e.updatedAt)
                    }
                )
            }
            return arr.toString()
        }

        private fun serializeHabits(entries: List<Map.Entry<String, Int>>): String {
            val obj = JSONObject()
            for (en in entries) obj.put(en.key, en.value)
            return obj.toString()
        }
    }

    private suspend fun parseAndExecuteSmartCommand(app: Context, rawText: String): CommandOutcome {
        val rawNorm = normalizePl(rawText)
        if (rawNorm.isBlank()) return CommandOutcome("Nie zrozumiałam polecenia.")
        val norm = convertSpokenPolishNumbers(rawNorm)

        // 0. Obsługa aktywnego wyboru odcinka z listy (np. po wyszukaniu zakresu dat: „Który wybierasz?”)
        val activeChoice = pendingChoiceSession
        if (activeChoice != null && (SystemClock.elapsedRealtime() - activeChoice.createdAtRealtimeMs) < 90_000L) {
            if (norm in setOf("anuluj", "zaden", "nic", "nie", "koniec")) {
                pendingChoiceSession = null
                return CommandOutcome("Anulowano wybór odcinka.")
            }
            val pickedEp = resolveEpisodeFromPendingChoices(norm, activeChoice.episodes)
            if (pickedEp != null) {
                pendingChoiceSession = null
                LocalBrain512.recordPlayHabit(app, isPodcast = true, title = activeChoice.podcast.name)
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastEpisode(activeChoice.podcast, pickedEp, autoResume = true, speakConfirm = false)
                }
                return CommandOutcome("Włączam odcinek: ${pickedEp.title.take(65)}.")
            }
        } else if (activeChoice != null) {
            pendingChoiceSession = null
        }

        // 1. Uczenie i usuwanie aliasów (również BEZ słowa „że” — np. „zapamiętaj Majcher to podcast Cyprian Majcher”)
        parseAliasDeleteCommand(norm)?.let { aliasToRemove ->
            val removed = LocalBrain512.removeAlias(app, aliasToRemove)
            return if (removed) CommandOutcome("Usunęłam skrót $aliasToRemove.")
            else CommandOutcome("Nie mam zapisanego skrótu $aliasToRemove.")
        }

        parseAliasSaveCommand(app, norm)?.let { return it }

        // 2. Zatrzymywanie / Pauza
        if (norm in setOf("stop", "pauza", "zatrzymaj", "cisza", "wylacz", "zatrzymaj odtwarzanie", "wstrzymaj", "wylacz radio", "wylacz podcast")) {
            withContext(Dispatchers.Main) { RadioCommander.pause(app) }
            return CommandOutcome("Zatrzymuję odtwarzanie.", resumeBtPlayback = false)
        }

        // 3. Wznawianie odtwarzania
        if (norm in setOf("graj", "wznow", "start", "kontynuuj", "graj dalej", "odtwarzaj", "wznow odtwarzanie")) {
            withContext(Dispatchers.Main) { RadioCommander.resume(app) }
            return CommandOutcome("Wznawiam odtwarzanie.", resumeBtPlayback = true)
        }

        // 4. Wyłącznik snu („ustaw tryb snu na 15 minut”, „wyłącz za pół godziny”, „anuluj tryb snu”)
        handleSleepTimerCommandIfMatched(app, norm)?.let { return it }

        // 5. Regulacja czułości Trybu Tło głosem („ustaw czułość tła na 4”, „zwiększ czułość w tle”)
        handleGuardSensitivityCommandIfMatched(app, norm)?.let { return it }

        // 6. Głośność: procenty względne („ścisz o 50%”, „o połowę”), docelowe, kroki oraz wycisz / odcisz
        handleVolumeCommandIfMatched(norm)?.let { return it }

        // 7. Przewijanie bezwzględne („przewiń do 12 minuty”) i względne („przewiń / cofnij o ...”)
        handleSeekCommandIfMatched(norm)?.let { return it }

        // 8. Prędkość odtwarzania podcastu
        if (norm.contains("przyspiesz") || norm.contains("zwolnij") || norm.contains("predkosc") || norm.contains("tempo")) {
            val speedNum = Regex("(\\d)\\s+(\\d{1,2})").find(norm)?.let { m ->
                val whole = m.groupValues.get(1).toFloatOrNull() ?: 1f
                val fracStr = m.groupValues.get(2)
                val frac = if (fracStr.length == 1) (fracStr.toFloat() / 10f) else (fracStr.toFloat() / 100f)
                (whole + frac).coerceIn(0.6f, 2.5f)
            } ?: when {
                norm.contains("2") && (norm.contains("predkosc") || norm.contains("tempo") || norm.contains("razy")) -> 2.0f
                norm.contains("poltora") -> 1.5f
                norm.contains("przyspiesz") -> (RadioCommander.playbackSpeed + 0.25f).coerceAtMost(2.0f)
                norm.contains("zwolnij") -> (RadioCommander.playbackSpeed - 0.2f).coerceAtLeast(0.8f)
                else -> 1.0f
            }
            withContext(Dispatchers.Main) { RadioCommander.setPlaybackSpeed(speedNum) }
            return CommandOutcome("Ustawiam prędkość na $speedNum.")
        }

        // 9. Następna / poprzednia stacja lub odcinek
        if (norm.contains("nastepn") || norm == "dalej" || norm == "kolejna stacja") {
            if (RadioCommander.isPodcastMode && norm.contains("odcinek")) {
                val curPod = RadioCommander.currentPodcastPreset
                val curEp = RadioCommander.currentEpisode
                if (curPod != null) {
                    val eps = RadioCommander.fetchPodcastEpisodesList(curPod, maxCount = 120)
                    val curIdx = eps.indexOfFirst { it.audioUrl == curEp?.audioUrl }
                    val nextEp = if (curIdx > 0) eps.get(curIdx - 1) else eps.getOrNull(curIdx + 1) ?: eps.firstOrNull()
                    if (nextEp != null) {
                        withContext(Dispatchers.Main) { RadioCommander.playPodcastEpisode(curPod, nextEp, autoResume = true, speakConfirm = false) }
                        return CommandOutcome("Przełączam na odcinek: ${nextEp.title.take(60)}.")
                    }
                }
            }
            withContext(Dispatchers.Main) { RadioCommander.nextRadioPreset(speakConfirm = false) }
            return CommandOutcome("Przełączam na ${RadioCommander.currentStationTitle}.")
        }
        if (norm.contains("poprzedni")) {
            if (RadioCommander.isPodcastMode && norm.contains("odcinek")) {
                val curPod = RadioCommander.currentPodcastPreset
                val curEp = RadioCommander.currentEpisode
                if (curPod != null) {
                    val eps = RadioCommander.fetchPodcastEpisodesList(curPod, maxCount = 120)
                    val curIdx = eps.indexOfFirst { it.audioUrl == curEp?.audioUrl }
                    val olderEp = if (curIdx >= 0 && curIdx + 1 < eps.size) eps.get(curIdx + 1) else eps.firstOrNull()
                    if (olderEp != null) {
                        withContext(Dispatchers.Main) { RadioCommander.playPodcastEpisode(curPod, olderEp, autoResume = true, speakConfirm = false) }
                        return CommandOutcome("Włączam wcześniejszy odcinek: ${olderEp.title.take(60)}.")
                    }
                }
            }
            withContext(Dispatchers.Main) { RadioCommander.prevRadioPreset(speakConfirm = false) }
            return CommandOutcome("Wracam do ${RadioCommander.currentStationTitle}.")
        }

        // 10. Zmiana jakości strumienia
        if (norm.contains("jakosc") || norm.contains("bitrate") || norm.contains("strumien hd")) {
            val badge = withContext(Dispatchers.Main) { RadioCommander.cycleStreamQuality() }
            return CommandOutcome("Przełączam jakość strumienia na $badge.")
        }

        // 11. Ulubione
        if (norm.contains("ulubion") && (norm.contains("dodaj") || norm.contains("usun") || norm.contains("zapisz"))) {
            val added = withContext(Dispatchers.Main) { RadioCommander.toggleCurrentItemFavorite(app) }
            return if (added) CommandOutcome("Dodano do ulubionych.") else CommandOutcome("Usunięto z ulubionych.")
        }

        // 12. Ramówka / Co jest grane
        if (norm.contains("co leci") || norm.contains("co jest grane") || norm.contains("jaka audycja") || norm.contains("ramowk") || norm.contains("co to za piosenka") || norm.contains("co to za utwor")) {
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

        // 13. Wznów ostatni podcast / „moje radio” / „to co zwykle” (nawyki z pamięci 512 KB)
        if (norm.contains("ostatni podcast") || (norm.contains("wznow") && norm.contains("podcast"))) {
            val ok = withContext(Dispatchers.Main) { RadioCommander.resumeLastPodcast(app, speakConfirm = false) }
            return if (ok) CommandOutcome("Wznawiam ostatnio słuchany podcast.")
            else CommandOutcome("Brak zapisanego podcastu w historii.")
        }

        if (norm.contains("moje radio") || norm.contains("moj podcast") || norm.contains("to co zwykle") || norm.contains("jak zwykle")) {
            val wantPod = when {
                norm.contains("podcast") -> true
                norm.contains("radio") -> false
                else -> null
            }
            val habit = LocalBrain512.findTopHabit(app, wantPod)
            if (habit != null) {
                return executePlayTargetQuery(app, if (habit.first) "podcast ${habit.second}" else "radio ${habit.second}")
            }
        }

        // 14. Główny silnik odtwarzania: Aliasy -> Zakres dat -> Odcinek po numerze / tytule -> Wznawianie zaczętego -> Radio
        return executePlayTargetQuery(app, norm)
    }

    private suspend fun parseAliasSaveCommand(app: Context, norm: String): CommandOutcome? {
        val saveRegex = Regex("^(?:zapamietaj|naucz sie|ustaw skrot|dodaj skrot|ustaw alias|dodaj alias)(?:\\s+ze|\\s+iz)?\\s+(.+?)\\s+(?:to\\s+jest|to\\s+bedzie|to|jako|znaczy|oznacza|na)\\s+(.+)$")
        val match = saveRegex.find(norm) ?: return null

        val rawLeft = match.groupValues.get(1)
            .replace(Regex("^(skrot|alias|haslo|slowo)\\s+"), "")
            .trim()
        var rawRight = match.groupValues.get(2).trim()
        if (rawLeft.isBlank() || rawRight.isBlank()) return null

        val wantsLatestOnly = rawRight.contains("najnowszy odcinek") || rawRight.contains("od nowego")
        val resumeStarted = !wantsLatestOnly

        rawRight = rawRight
            .replace("od ostatnio zaczetego odcinka", "")
            .replace("od zaczetego odcinka", "")
            .replace("od ostatniego odcinka", "")
            .replace("najnowszy odcinek", "")
            .replace("wznow odcinek", "")
            .trim()

        val explicitRadio = rawRight.startsWith("radio ") || rawRight.startsWith("stacja ") || rawRight.startsWith("stacje ")
        val explicitPodcast = rawRight.startsWith("podcast ") || rawRight.startsWith("kanal ") || rawRight.startsWith("audycja ")

        val cleanTarget = rawRight
            .replace(Regex("^(podcast|kanal|audycja|radio|stacja|stacje)\\s+"), "")
            .trim()
            .ifBlank { rawRight }

        if (!explicitRadio || explicitPodcast || cleanTarget.contains("radio naukowe")) {
            val resolvedPod = findBestPodcastChannel(app, cleanTarget, searchOnlineIfMissing = true)
            if (resolvedPod != null) {
                val entry = SavedAliasEntry(
                    aliasKey = rawLeft,
                    displayAlias = rawLeft,
                    isPodcast = true,
                    targetName = resolvedPod.name,
                    subtitle = resolvedPod.subtitle,
                    url = resolvedPod.rssUrls.firstOrNull().orEmpty(),
                    artworkUrl = resolvedPod.artworkUrl,
                    itunesId = resolvedPod.itunesId,
                    resumeLastStarted = resumeStarted,
                    updatedAt = System.currentTimeMillis()
                )
                LocalBrain512.saveAlias(app, entry)
                val modeInfo = if (resumeStarted) "ze wznawianiem zaczętego odcinka" else "od najnowszego odcinka"
                return CommandOutcome("Zapamiętałam: $rawLeft to podcast ${resolvedPod.name} ($modeInfo).")
            }
        }

        val presetRadio = findBestCatalogRadio(cleanTarget)
        if (presetRadio != null) {
            LocalBrain512.saveAlias(
                app,
                SavedAliasEntry(
                    aliasKey = rawLeft,
                    displayAlias = rawLeft,
                    isPodcast = false,
                    targetName = presetRadio.name,
                    subtitle = presetRadio.subtitle,
                    url = presetRadio.streamUrl,
                    artworkUrl = presetRadio.artworkUrl,
                    itunesId = "",
                    resumeLastStarted = false,
                    updatedAt = System.currentTimeMillis()
                )
            )
            return CommandOutcome("Zapamiętałam: $rawLeft to stacja ${presetRadio.name}.")
        }

        val onlineRadio = RadioCommander.searchRadioBrowserStations(cleanTarget, limit = 5).firstOrNull()
        if (onlineRadio != null && !explicitPodcast) {
            LocalBrain512.saveAlias(
                app,
                SavedAliasEntry(
                    aliasKey = rawLeft,
                    displayAlias = rawLeft,
                    isPodcast = false,
                    targetName = onlineRadio.name,
                    subtitle = onlineRadio.subtitle,
                    url = onlineRadio.streamUrl,
                    artworkUrl = onlineRadio.artworkUrl,
                    itunesId = "",
                    resumeLastStarted = false,
                    updatedAt = System.currentTimeMillis()
                )
            )
            return CommandOutcome("Zapamiętałam: $rawLeft to stacja ${onlineRadio.name}.")
        }

        return CommandOutcome("Nie znalazłam stacji ani podcastu $cleanTarget do zapisania pod skrótem $rawLeft.")
    }

    private fun parseAliasDeleteCommand(norm: String): String? {
        val m = Regex("^(?:usun|zapomnij|skasuj)\\s+(?:skrot|alias)\\s+(.+)$").find(norm) ?: return null
        return m.groupValues.get(1).trim().takeIf { it.isNotBlank() }
    }

    private suspend fun handleSleepTimerCommandIfMatched(app: Context, norm: String): CommandOutcome? {
        val isSleepCmd = norm.contains("tryb snu") || norm.contains("wylacznik snu") ||
            (norm.contains("zasnij") || norm.contains("uspij")) ||
            (norm.startsWith("wylacz ") && norm.contains(" za ") && (norm.contains("min") || norm.contains("godz") || norm.contains("sek")))
        if (!isSleepCmd) return null

        if (norm.contains("anuluj") || norm.contains("wylacz tryb snu") || norm.contains("wylacz wylacznik") || norm.contains("skasuj")) {
            mainHandler.post {
                sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
                sleepTimerRunnable = null
                sleepTimerTargetEpochMs = 0L
            }
            return CommandOutcome("Wyłączyłam tryb snu.")
        }

        if (norm.contains("ile zostalo") || norm.contains("sprawdz")) {
            val remMs = sleepTimerTargetEpochMs - System.currentTimeMillis()
            return if (remMs > 15_000L) {
                CommandOutcome("Do wyłączenia pozostało ${(remMs / 60_000L).coerceAtLeast(1L)} minut.")
            } else {
                CommandOutcome("Tryb snu nie jest teraz aktywny.")
            }
        }

        val durationMs = extractDurationMsFromNormalizedText(norm, defaultMinutesIfUnitMissing = 15L)
        if (durationMs <= 0L) return CommandOutcome("Na ile minut ustawić tryb snu?")

        val minsLabel = (durationMs / 60_000L).coerceAtLeast(1L)
        val appRef = app.applicationContext
        mainHandler.post {
            sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
            val task = Runnable {
                sleepTimerTargetEpochMs = 0L
                sleepTimerRunnable = null
                RadioCommander.pause(appRef)
            }
            sleepTimerRunnable = task
            sleepTimerTargetEpochMs = System.currentTimeMillis() + durationMs
            mainHandler.postDelayed(task, durationMs)
        }
        return CommandOutcome("Ustawiłam tryb snu na $minsLabel minut.")
    }

    private suspend fun handleGuardSensitivityCommandIfMatched(app: Context, norm: String): CommandOutcome? {
        if (!norm.contains("czulosc")) return null
        val cur = RadioCommander.getGuardSensitivity(app)
        val num = Regex("(\\d)").find(norm)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val target = when {
            num != null -> num.coerceIn(1, 5)
            norm.contains("maks") || norm.contains("najwyzsz") -> 5
            norm.contains("bardzo nisk") || norm.contains("minimaln") -> 1
            norm.contains("wysok") -> 4
            norm.contains("nisk") -> 2
            norm.contains("standard") || norm.contains("domysln") || norm.contains("sredni") -> 3
            norm.contains("zwieksz") || norm.contains("wiecej") || norm.contains("wyzej") -> (cur + 1).coerceAtMost(5)
            norm.contains("zmniejsz") || norm.contains("mniej") || norm.contains("nizej") -> (cur - 1).coerceAtLeast(1)
            else -> cur
        }
        val applied = withContext(Dispatchers.Main) { RadioCommander.setGuardSensitivity(app, target) }
        val label = VoiceGuardService.getSensitivityShortTitle(applied)
        return CommandOutcome("Ustawiłam czułość nasłuchu w tle na poziom $applied z 5: $label.")
    }

    private suspend fun handleVolumeCommandIfMatched(norm: String): CommandOutcome? {
        // Odciszanie
        if (norm in setOf("odcisz", "przywroc glos", "wlacz glos", "wlacz dzwiek") || norm.startsWith("odcisz ")) {
            val restored = withContext(Dispatchers.Main) { RadioCommander.unmutePlaybackAudio() }
            return CommandOutcome("Przywracam dźwięk na $restored procent.")
        }

        // Całkowite wyciszenie odtwarzacza („wycisz”, „wycisz muzykę”, „wycisz radio”)
        if ((norm == "wycisz" || norm.startsWith("wycisz ") || norm == "mute" || norm.contains("calkiem cicho")) &&
            !norm.contains("asystent") && !norm.contains("joi")
        ) {
            withContext(Dispatchers.Main) { RadioCommander.mutePlaybackAudio() }
            return CommandOutcome("Wyciszam odtwarzanie.")
        }

        val wantsDown = norm.contains("scisz") || norm.contains("ciszej") || norm.contains("przycisz") ||
            (norm.contains("zmniejsz") && norm.contains("glos")) || norm.contains("za glosno")
        val wantsUp = norm.contains("glosniej") || norm.contains("podglos") || norm.contains("podkrec") ||
            (norm.contains("zwieksz") && norm.contains("glos")) || norm.contains("za cicho") || norm.contains("na maksa")
        val mentionsVol = norm.contains("glosnosc") || norm.contains("poziom glosu")

        if (!wantsDown && !wantsUp && !mentionsVol) return null

        val fractionPct = when {
            norm.contains("o polowe") || norm.contains("o pol") || norm.contains("polowe ciszej") || norm.contains("polowe glosniej") -> 50
            norm.contains("o cwierc") || norm.contains("o jedna czwarta") || norm.contains("o 1 4") -> 25
            norm.contains("o jedna trzecia") || norm.contains("o 1 3") -> 33
            norm.contains("o trzy czwarte") || norm.contains("o 3 4") -> 75
            else -> null
        }

        val explicitRelativePct = Regex("o\\s+(\\d{1,3})\\s*(?:procent|proc|%)?").find(norm)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: fractionPct

        if (wantsDown) {
            if (explicitRelativePct != null) {
                val pct = explicitRelativePct.coerceIn(1, 100)
                val newVol = withContext(Dispatchers.Main) {
                    RadioCommander.scaleVolumeByRelativePercent(pct, decrease = true)
                }
                return CommandOutcome("Ściszam o $pct procent (teraz $newVol procent).")
            }
            val cur = RadioCommander.getCurrentVolumePercent()
            val step = when {
                norm.contains("troche") || norm.contains("lekko") || norm.contains("odrobine") || norm.contains("minimalnie") -> 8
                norm.contains("duzo") || norm.contains("mocno") || norm.contains("znacznie") || norm.contains("bardzo") -> 26
                else -> 15
            }
            val target = (cur - step).coerceAtLeast(3)
            withContext(Dispatchers.Main) { RadioCommander.adjustVolumePercent(target) }
            return CommandOutcome("Ściszam do $target procent.")
        }

        if (wantsUp) {
            if (norm.contains("na maksa") || norm.contains("maksymalnie") || norm.contains("pelna glosnosc")) {
                withContext(Dispatchers.Main) { RadioCommander.adjustVolumePercent(100) }
                return CommandOutcome("Daję głośność na sto procent.")
            }
            if (explicitRelativePct != null) {
                val pct = explicitRelativePct.coerceIn(1, 100)
                val newVol = withContext(Dispatchers.Main) {
                    RadioCommander.scaleVolumeByRelativePercent(pct, decrease = false)
                }
                return CommandOutcome("Podgłaśniam o $pct procent (teraz $newVol procent).")
            }
            val cur = RadioCommander.getCurrentVolumePercent()
            val step = when {
                norm.contains("troche") || norm.contains("lekko") || norm.contains("odrobine") -> 8
                norm.contains("duzo") || norm.contains("mocno") || norm.contains("znacznie") || norm.contains("bardzo") -> 26
                else -> 15
            }
            val target = (cur + step).coerceAtMost(100)
            withContext(Dispatchers.Main) { RadioCommander.adjustVolumePercent(target) }
            return CommandOutcome("Podgłaśniam do $target procent.")
        }

        // Ustawienie bezwzględnego poziomu głośności („ustaw głośność na 40%”, „głośność na połowę”)
        val absTarget = when {
            norm.contains("na polowe") || norm.contains("polowa") -> 50
            else -> Regex("(\\d{1,3})").find(norm)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
        if (absTarget != null) {
            val clamped = absTarget.coerceIn(0, 100)
            withContext(Dispatchers.Main) { RadioCommander.adjustVolumePercent(clamped) }
            return CommandOutcome("Ustawiam głośność na $clamped procent.")
        }
        return null
    }

    private suspend fun handleSeekCommandIfMatched(norm: String): CommandOutcome? {
        if (norm == "od poczatku" || norm == "przewin na poczatek" || norm == "zacznij od poczatku" || norm == "od zera") {
            withContext(Dispatchers.Main) { RadioCommander.seekToMs(0L) }
            return CommandOutcome("Przewijam na sam początek odcinka.")
        }

        if (norm.contains("przeskocz reklam") || norm.contains("pomin reklam") || norm.contains("pomin wstep")) {
            withContext(Dispatchers.Main) { RadioCommander.seekRelativeMs(90_000L) }
            return CommandOutcome("Przeskakuję o półtorej minuty do przodu.")
        }

        val isSeekVerb = norm.contains("przewin") || norm.contains("cofnij") || norm.contains("skocz do") ||
            norm.contains("przejdz do") || norm.contains("do przodu") || norm.contains("do tylu")
        if (!isSeekVerb) return null

        val isAbsoluteTarget = (norm.contains("przewin do ") || norm.contains("skocz do ") || norm.contains("przejdz do ") || norm.contains("ustaw na ")) &&
            !norm.contains("do przodu") && !norm.contains("do tylu")

        if (isAbsoluteTarget) {
            val targetMs = extractDurationMsFromNormalizedText(norm, defaultMinutesIfUnitMissing = 1L)
            if (targetMs >= 0L) {
                withContext(Dispatchers.Main) { RadioCommander.seekToMs(targetMs) }
                val totalSec = targetMs / 1000L
                val minPart = totalSec / 60L
                val secPart = totalSec % 60L
                val msg = if (secPart > 0L) "Przewijam do $minPart minuty i $secPart sekundy." else "Przewijam do $minPart minuty."
                return CommandOutcome(msg)
            }
        }

        val backward = norm.contains("cofnij") || norm.contains("do tylu") || norm.contains("wstecz")
        val parsedDeltaMs = extractDurationMsFromNormalizedText(norm, defaultMinutesIfUnitMissing = null)
        val deltaMs = if (parsedDeltaMs > 0L) parsedDeltaMs else if (backward) 20_000L else 30_000L
        val signed = if (backward) -deltaMs else deltaMs
        withContext(Dispatchers.Main) { RadioCommander.seekRelativeMs(signed) }
        return if (backward) CommandOutcome("Cofam nagranie.") else CommandOutcome("Przewijam do przodu.")
    }

    private suspend fun executePlayTargetQuery(app: Context, norm: String): CommandOutcome {
        val wantsLatestExplicitly = norm.contains("najnowszy") || norm.contains("ostatni odcinek") || norm.contains("nowy odcinek")
        val wantsRadioExplicitly = norm.contains("stacj") || norm.contains(" fm") || norm.startsWith("radio ") && !norm.contains("radio naukowe")
        val wantsPodcastExplicitly = norm.contains("podcast") || norm.contains("odcinek") || norm.contains("odc ")

        // Sprawdzenie zakresu dat (np. „z okresu 1 maja do 15 maja 2026 roku”)
        val dateRange = parseDateRangeFromCommand(norm)

        // Oczyszczenie początkowych czasowników sterujących („włącz”, „przełącz na”, „zmień na”, „puść”)
        var working = norm
            .replace(Regex("^(?:wlacz|odtworz|pusc|posluchaj|zagraj|przelacz na|przelacz|zmien na|zmien|znajdz|szukaj|poprosze|chce|daj)\\s+"), "")
            .replace("najnowszy odcinek", "")
            .replace("ostatni odcinek", "")
            .replace("nowy odcinek", "")
            .trim()

        if (dateRange != null) {
            working = working.replace(dateRange.matchedRawSpan, " ").replace(Regex("\\s+"), " ").trim()
        }

        val strippedTypeWorking = working
            .replace(Regex("^(?:podcast|kanal|audycje|audycja|radio|stacje|stacja)\\s+"), "")
            .trim()
            .ifBlank { working }

        // A. Samo „włącz odcinek 45” / „włącz odcinek o...” na aktualnie słuchanym podcaście
        if ((working.startsWith("odcinek ") || working.startsWith("odc ") || working.startsWith("numer ")) && RadioCommander.currentPodcastPreset != null) {
            val activePod = RadioCommander.currentPodcastPreset!!
            return playSpecificOrResumedPodcastEpisode(
                app = app,
                podcast = activePod,
                episodeRemainder = working,
                dateRange = dateRange,
                forceResumeIfNoSelector = false,
                wantsLatestExplicitly = wantsLatestExplicitly
            )
        }

        // B. Sprawdzenie własnych aliasów użytkownika z pamięci 512 KB (np. „Majcher”, „Majcher 45”, „Majcher rozmowa z...”)
        val aliasHit = LocalBrain512.matchAliasInQuery(app, strippedTypeWorking)
            ?: LocalBrain512.matchAliasInQuery(app, working)
        if (aliasHit != null) {
            val (aliasEntry, remainderAfterAlias) = aliasHit
            if (aliasEntry.isPodcast) {
                val pod = resolvePodcastFromAlias(app, aliasEntry)
                return playSpecificOrResumedPodcastEpisode(
                    app = app,
                    podcast = pod,
                    episodeRemainder = remainderAfterAlias,
                    dateRange = dateRange,
                    forceResumeIfNoSelector = aliasEntry.resumeLastStarted,
                    wantsLatestExplicitly = wantsLatestExplicitly
                )
            } else {
                val presetR = Catalog.radios.firstOrNull { it.name.equals(aliasEntry.targetName, ignoreCase = true) }
                if (presetR != null) {
                    LocalBrain512.recordPlayHabit(app, isPodcast = false, title = presetR.name)
                    withContext(Dispatchers.Main) { RadioCommander.playRadioPreset(presetR, speakConfirm = false) }
                    return CommandOutcome("Włączam ${presetR.name}.")
                }
                if (aliasEntry.url.startsWith("http")) {
                    LocalBrain512.recordPlayHabit(app, isPodcast = false, title = aliasEntry.targetName)
                    val prepared = RadioCommander.prepareOnlineRadioStateForAuto(aliasEntry.targetName, aliasEntry.subtitle, aliasEntry.url, aliasEntry.artworkUrl)
                    withContext(Dispatchers.Main) {
                        val exo = RadioCommander.ensurePlayer(app)
                        exo.setMediaItem(prepared)
                        exo.prepare()
                        exo.play()
                        RadioCommander.notifyUiState(app)
                    }
                    return CommandOutcome("Włączam stację ${aliasEntry.targetName}.")
                }
            }
        }

        // C. Rozpoznanie nastroju / gatunku („puść coś spokojnego”, „mam ochotę na rocka”, „jakieś wiadomości”)
        handleMoodDiscoveryIfMatched(app, norm)?.let { return it }

        // D. Dwustopniowe dopasowanie Podcastu: Kanał + opcjonalny selektor odcinka (numer lub tytuł!)
        if (!wantsRadioExplicitly || wantsPodcastExplicitly || strippedTypeWorking.contains("radio naukowe")) {
            val splitResult = splitPodcastChannelAndEpisodeSelector(app, strippedTypeWorking, searchOnline = true)
            if (splitResult != null) {
                val (matchedPod, epRemainder) = splitResult
                return playSpecificOrResumedPodcastEpisode(
                    app = app,
                    podcast = matchedPod,
                    episodeRemainder = epRemainder,
                    dateRange = dateRange,
                    forceResumeIfNoSelector = true,
                    wantsLatestExplicitly = wantsLatestExplicitly
                )
            }
        }

        // E. Dopasowanie stacji radiowej (Katalog + Fuzzy Matching)
        val matchedPresetRadio = findBestCatalogRadio(strippedTypeWorking) ?: findBestCatalogRadio(working)
        if (matchedPresetRadio != null && !wantsPodcastExplicitly) {
            LocalBrain512.recordPlayHabit(app, isPodcast = false, title = matchedPresetRadio.name)
            withContext(Dispatchers.Main) { RadioCommander.playRadioPreset(matchedPresetRadio, speakConfirm = false) }
            return CommandOutcome("Włączam ${matchedPresetRadio.name}.")
        }

        // F. Wyszukiwanie stacji online w Radio-Browser PL
        if (!wantsPodcastExplicitly) {
            val onlineHits = RadioCommander.searchRadioBrowserStations(strippedTypeWorking, limit = 6)
            if (onlineHits.isNotEmpty()) {
                val bestRadio = onlineHits.first()
                LocalBrain512.recordPlayHabit(app, isPodcast = false, title = bestRadio.name)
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
        }

        // G. Ostateczny fallback: sprawdzenie pełnego zapytania w iTunes Podcastach PL (np. gdy podano sam tytuł nieznanego wcześniej podcastu)
        val onlinePods = OnlineCatalogRepository.searchItunesPodcastsOnline(strippedTypeWorking, limit = 5, strictPolishOnly = true)
        if (onlinePods.isNotEmpty()) {
            val pod = onlinePods.first()
            return playSpecificOrResumedPodcastEpisode(
                app = app,
                podcast = pod,
                episodeRemainder = "",
                dateRange = dateRange,
                forceResumeIfNoSelector = true,
                wantsLatestExplicitly = wantsLatestExplicitly
            )
        }

        return CommandOutcome("Nie znalazłam stacji ani podcastu o nazwie $strippedTypeWorking.")
    }

    private suspend fun playSpecificOrResumedPodcastEpisode(
        app: Context,
        podcast: PodcastPreset,
        episodeRemainder: String,
        dateRange: ParsedDateRange?,
        forceResumeIfNoSelector: Boolean,
        wantsLatestExplicitly: Boolean
    ): CommandOutcome {
        OnlineCatalogRepository.registerPodcast(podcast)

        val cleanRem = episodeRemainder
            .replace(Regex("^(?:z|od|na|o|temat|tytul|tytulem)\\s+"), "")
            .trim()

        val requestedNumber = extractStandaloneEpisodeNumber(episodeRemainder)
        val titleQuery = episodeRemainder
            .replace(Regex("(?:odcinek|odc|numer|nr|epizod|czesc)\\s*\\d{1,4}"), "")
            .replace(Regex("^\\d{1,4}$"), "")
            .replace(Regex("^(?:odcinek|odc|pod tytulem|tytul|o|z)\\s+"), "")
            .trim()

        val hasSpecificSelector = (dateRange != null) || (requestedNumber != null) || (titleQuery.length >= 3)

        // 1. Jeśli użytkownik NIE podał numeru/tytułu/zakresu dat ani słowa „najnowszy”, wznawiamy ostatnio zaczęty odcinek tego podcastu!
        if (!hasSpecificSelector && !wantsLatestExplicitly && forceResumeIfNoSelector) {
            val saved = PodcastHistoryStore.getLatestForPodcast(app, podcast.name)
            if (saved != null) {
                LocalBrain512.recordPlayHabit(app, isPodcast = true, title = podcast.name)
                val resumeMin = (saved.positionMs / 60_000L).coerceAtLeast(1L)
                withContext(Dispatchers.Main) {
                    RadioCommander.resumeSavedPodcast(saved, speakConfirm = false)
                }
                return CommandOutcome("Wznawiam ${podcast.name} od $resumeMin minuty: ${saved.episodeTitle.take(55)}.")
            }
        }

        // Pobieramy pełną listę odcinków (do 450 pozycji dla wyszukiwania numerów/tytułów/dat)
        val maxFetch = if (hasSpecificSelector) 450 else 50
        val eps = RadioCommander.fetchPodcastEpisodesList(podcast, maxCount = maxFetch)
        if (eps.isEmpty()) {
            return CommandOutcome("Nie udało się pobrać listy odcinków podcastu ${podcast.name}.")
        }

        // 2. Filtrowanie po zakresie dat + interaktywne pytanie „Który wybierasz?”
        if (dateRange != null) {
            val matching = eps.filter { ep ->
                val epoch = parseRssPubDateEpochMs(ep.pubDate)
                epoch != null && epoch in dateRange.startEpochMs..dateRange.endEpochMs
            }
            if (matching.isEmpty()) {
                return CommandOutcome("W podanym okresie nie znalazłam żadnego odcinka podcastu ${podcast.name}.")
            }
            if (matching.size == 1) {
                val onlyEp = matching.first()
                LocalBrain512.recordPlayHabit(app, isPodcast = true, title = podcast.name)
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastEpisode(podcast, onlyEp, autoResume = true, speakConfirm = false)
                }
                return CommandOutcome("Znalazłam jeden odcinek ${podcast.name}: ${onlyEp.title.take(65)}. Już włączam.")
            }

            val topChoices = matching.take(5)
            pendingChoiceSession = PendingChoiceSession(
                podcast = podcast,
                episodes = topChoices,
                createdAtRealtimeMs = SystemClock.elapsedRealtime()
            )
            val listSpeech = topChoices.mapIndexed { idx, ep ->
                "numer ${idx + 1}: ${ep.title.take(48)}"
            }.joinToString("; ")
            val totalFound = matching.size
            val prefixCount = if (totalFound > topChoices.size) {
                "Znalazłam $totalFound odcinków ${podcast.name}, oto pierwsze ${topChoices.size}: "
            } else {
                "Znalazłam $totalFound odcinki ${podcast.name}: "
            }
            return CommandOutcome(
                spokenReply = "$prefixCount$listSpeech. Który wybierasz?",
                resumeBtPlayback = false,
                expectFollowUpAnswer = true
            )
        }

        // 3. Wyszukiwanie konkretnego odcinka po tytule / gościu (jeśli podano słowa kluczowe tytułu)
        if (titleQuery.length >= 3) {
            val bestByTitle = findBestEpisodeByTitleOrDesc(eps, titleQuery)
            if (bestByTitle != null) {
                LocalBrain512.recordPlayHabit(app, isPodcast = true, title = podcast.name)
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastEpisode(podcast, bestByTitle, autoResume = true, speakConfirm = false)
                }
                return CommandOutcome("Włączam ${podcast.name}: ${bestByTitle.title.take(65)}.")
            } else if (requestedNumber == null) {
                return CommandOutcome("Nie znalazłam w podcaście ${podcast.name} odcinka pasującego do: $cleanRem.")
            }
        }

        // 4. Wyszukiwanie konkretnego odcinka po numerze (w tytułach RSS lub chronologicznie od pierwszego odcinka)
        if (requestedNumber != null) {
            val byNum = findEpisodeByNumber(eps, requestedNumber)
            if (byNum != null) {
                LocalBrain512.recordPlayHabit(app, isPodcast = true, title = podcast.name)
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastEpisode(podcast, byNum, autoResume = true, speakConfirm = false)
                }
                return CommandOutcome("Włączam odcinek $requestedNumber podcastu ${podcast.name}: ${byNum.title.take(55)}.")
            }
            return CommandOutcome("Nie znalazłam odcinka numer $requestedNumber w podcaście ${podcast.name}.")
        }

        // 5. Domyślnie najnowszy odcinek
        val latest = eps.first()
        LocalBrain512.recordPlayHabit(app, isPodcast = true, title = podcast.name)
        withContext(Dispatchers.Main) {
            RadioCommander.playPodcastEpisode(podcast, latest, autoResume = !wantsLatestExplicitly, speakConfirm = false)
        }
        return CommandOutcome("Włączam najnowszy odcinek ${podcast.name}: ${latest.title.take(55)}.")
    }

    private fun resolvePodcastFromAlias(app: Context, entry: SavedAliasEntry): PodcastPreset {
        OnlineCatalogRepository.findPodcastByName(app, entry.targetName)?.let { return it }
        return OnlineCatalogRepository.buildDynamicPodcastPreset(
            name = entry.targetName,
            subtitle = entry.subtitle.ifBlank { "Ulubiony podcast" },
            rssUrl = entry.url,
            artworkUrl = entry.artworkUrl,
            itunesId = entry.itunesId
        ).also { OnlineCatalogRepository.registerPodcast(it) }
    }

    private fun splitPodcastChannelAndEpisodeSelector(
        app: Context,
        normQuery: String,
        searchOnline: Boolean
    ): Pair<PodcastPreset, String>? {
        if (normQuery.isBlank()) return null
        val knownPods = OnlineCatalogRepository.getAllKnownPodcastsMerged(app)

        // 1. Sprawdzenie, czy początek zapytania to znany kanał podcastu (z tolerancją na odmianę i literówki)
        var bestKnown: PodcastPreset? = null
        var bestRemainder = ""
        var bestScore = 0

        val qWords = normQuery.split(" ").filter { it.isNotBlank() }
        for (pod in knownPods) {
            val candidates = listOf(normalizePl(pod.name)) + pod.keywords.map { normalizePl(it) }.filter { it.length >= 4 }
            for (cand in candidates.distinct()) {
                val cWords = cand.split(" ").filter { it.isNotBlank() }
                if (cWords.isEmpty() || qWords.size < cWords.size) continue

                var matchedWords = 0
                for (i in cWords.indices) {
                    val qw = qWords.get(i)
                    val cw = cWords.get(i)
                    if (qw == cw ||
                        (stemWord(qw) == stemWord(cw) && stemWord(cw).length >= 3) ||
                        (cw.length >= 5 && levenshtein(qw, cw) <= 1)
                    ) {
                        matchedWords++
                    } else {
                        break
                    }
                }
                if (matchedWords == cWords.size) {
                    val score = cWords.size * 25 + cand.length
                    if (score > bestScore) {
                        bestScore = score
                        bestKnown = pod
                        bestRemainder = qWords.drop(cWords.size).joinToString(" ").trim()
                    }
                }
            }
        }
        if (bestKnown != null) return bestKnown to bestRemainder

        if (!searchOnline) return null

        // 2. Jeśli kanału nie ma jeszcze w pamięci lokalnej (np. „Cyprian Majcher odcinek 12” albo „Cyprian Majcher rozmowa o...”),
        // oddzielamy jawny selektor odcinka lub sprawdzamy prefiksy 2–3 wyrazowe w iTunes PL
        val explicitEpSplit = Regex("\\b(?:odcinek|odc|numer|nr|epizod|pod tytulem|tytul)\\b").find(normQuery)
        if (explicitEpSplit != null && explicitEpSplit.range.first >= 3) {
            val channelPart = normQuery.substring(0, explicitEpSplit.range.first).trim()
            val epPart = normQuery.substring(explicitEpSplit.range.first).trim()
            val onlinePod = findBestPodcastChannel(app, channelPart, searchOnlineIfMissing = true)
            if (onlinePod != null) return onlinePod to epPart
        }

        // Gdy na końcu jest numer odcinka (np. „Cyprian Majcher 15”)
        val trailingNumMatch = Regex("^(.+?)\\s+(\\d{1,4})$").find(normQuery)
        if (trailingNumMatch != null) {
            val channelPart = trailingNumMatch.groupValues.get(1).trim()
            val numPart = trailingNumMatch.groupValues.get(2).trim()
            if (findBestCatalogRadio(normQuery) == null) {
                val onlinePod = findBestPodcastChannel(app, channelPart, searchOnlineIfMissing = true)
                if (onlinePod != null) return onlinePod to "odcinek $numPart"
            }
        }

        // Próbujemy pełną frazę, a jeśli ma >= 4 słowa (np. „Cyprian Majcher jak inwestowac”), także pierwsze 2 słowa jako nazwę autora/kanału
        findBestPodcastChannel(app, normQuery, searchOnlineIfMissing = true)?.let { fullPod ->
            val podWordsCount = normalizePl(fullPod.name).split(" ").filter { it.isNotBlank() }.size
            val rem = if (qWords.size > podWordsCount) qWords.drop(podWordsCount).joinToString(" ") else ""
            return fullPod to rem
        }

        if (qWords.size >= 3) {
            val twoWordChannel = qWords.take(2).joinToString(" ")
            val onlineTwo = OnlineCatalogRepository.searchItunesPodcastsOnline(twoWordChannel, limit = 5, strictPolishOnly = true)
                .firstOrNull { p ->
                    val pn = normalizePl(p.name)
                    pn == twoWordChannel || pn.contains(twoWordChannel)
                }
            if (onlineTwo != null) {
                return onlineTwo to qWords.drop(2).joinToString(" ")
            }
        }

        return null
    }

    private fun findBestPodcastChannel(app: Context, cleanTarget: String, searchOnlineIfMissing: Boolean): PodcastPreset? {
        val norm = normalizePl(cleanTarget)
        if (norm.isBlank()) return null
        val known = OnlineCatalogRepository.getAllKnownPodcastsMerged(app)

        known.firstOrNull { normalizePl(it.name) == norm }?.let { return it }
        known.firstOrNull { p ->
            val pn = normalizePl(p.name)
            pn.contains(norm) || norm.contains(pn) ||
                stemPhrase(pn) == stemPhrase(norm) ||
                (pn.length >= 6 && norm.length >= 5 && levenshtein(pn, norm) <= 2)
        }?.let { return it }

        if (!searchOnlineIfMissing) return null
        val online = OnlineCatalogRepository.searchItunesPodcastsOnline(norm, limit = 8, strictPolishOnly = true)
        return online.firstOrNull { p ->
            val pn = normalizePl(p.name)
            pn == norm || pn.contains(norm) || norm.contains(pn) || stemPhrase(pn).contains(stemPhrase(norm))
        } ?: online.firstOrNull()
    }

    private fun findBestCatalogRadio(query: String): RadioPreset? {
        val norm = normalizePl(query)
        if (norm.isBlank()) return null
        Catalog.radios.firstOrNull { normalizePl(it.name) == norm }?.let { return it }
        Catalog.radios.firstOrNull { r ->
            val rn = normalizePl(r.name)
            rn.contains(norm) || r.keywords.any { k -> k.length >= 3 && (norm == k || norm.contains(k)) }
        }?.let { return it }
        return Catalog.radios.firstOrNull { r ->
            val rn = normalizePl(r.name)
            rn.length >= 5 && norm.length >= 5 && levenshtein(rn, norm) <= 2
        }
    }

    private fun extractStandaloneEpisodeNumber(rem: String): Int? {
        if (rem.isBlank()) return null
        Regex("(?:odcinek|odc|numer|nr|epizod|czesc)\\s*(\\d{1,4})").find(rem)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        Regex("^(\\d{1,4})$").find(rem.trim())
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return null
    }

    private fun findEpisodeByNumber(eps: List<EpisodeItem>, number: Int): EpisodeItem? {
        if (number <= 0 || eps.isEmpty()) return null
        val exactHashRegex = Regex("(?i)(?:#|odc\\.?\\s*|odcinek\\s+|ep\\.?\\s*|nr\\.?\\s*)0*$number(?!\\d)")
        eps.firstOrNull { exactHashRegex.containsMatchIn(it.title) }?.let { return it }

        val standaloneNumRegex = Regex("(?<!\\d)0*$number(?!\\d)")
        eps.firstOrNull { ep ->
            standaloneNumRegex.containsMatchIn(ep.title)
        }?.let { return it }

        // Dla podcastów bez numeracji w tytułach: liczymy odcinki chronologicznie od najstarszego (#1 = najstarszy)
        if (number <= eps.size) {
            return eps.getOrNull(eps.size - number)
        }
        return null
    }

    private fun findBestEpisodeByTitleOrDesc(eps: List<EpisodeItem>, rawTitleQuery: String): EpisodeItem? {
        val qNorm = normalizePl(rawTitleQuery)
        if (qNorm.isBlank()) return null
        val stopWords = setOf("odcinek", "odc", "podcast", "rozmowa", "wywiad", "temat", "tytul", "czesc", "oraz", "albo", "jak", "czy")
        val qTokens = qNorm.split(" ").filter { it.length >= 3 && it !in stopWords }
        if (qTokens.isEmpty()) return null
        val qStems = qTokens.map { stemWord(it) }

        var bestEp: EpisodeItem? = null
        var bestScore = 0

        for (ep in eps) {
            val tNorm = normalizePl(ep.title)
            val dNorm = normalizePl(ep.description.take(500))
            var score = 0

            if (tNorm.contains(qNorm)) score += 120

            val tWords = tNorm.split(" ").filter { it.length >= 3 }
            val tStems = tWords.map { stemWord(it) }

            for (idx in qTokens.indices) {
                val tok = qTokens.get(idx)
                val stm = qStems.get(idx)
                val inTitleExact = tWords.any { it == tok || it.contains(tok) }
                val inTitleStem = stm.length >= 3 && tStems.any { it == stm || (stm.length >= 4 && it.startsWith(stm)) || (it.length >= 4 && stm.startsWith(it)) }
                val inTitleFuzzy = tok.length >= 5 && tWords.any { abs(it.length - tok.length) <= 1 && levenshtein(it, tok) <= 1 }

                when {
                    inTitleExact -> score += 38
                    inTitleStem -> score += 30
                    inTitleFuzzy -> score += 24
                    stm.length >= 4 && dNorm.contains(stm) -> score += 10
                }
            }

            if (score > bestScore) {
                bestScore = score
                bestEp = ep
            }
        }

        val minRequired = if (qTokens.size == 1) 24 else 38
        return if (bestScore >= minRequired) bestEp else null
    }

    private fun resolveEpisodeFromPendingChoices(normReply: String, choices: List<EpisodeItem>): EpisodeItem? {
        if (choices.isEmpty()) return null
        val idxZeroBased = when {
            normReply.contains("pierwsz") || normReply == "1" || normReply.contains("numer 1") || normReply.contains("jeden") -> 0
            normReply.contains("drug") || normReply == "2" || normReply.contains("numer 2") || normReply.contains("dwa") -> 1
            normReply.contains("trzec") || normReply == "3" || normReply.contains("numer 3") || normReply.contains("trzy") -> 2
            normReply.contains("czwart") || normReply == "4" || normReply.contains("numer 4") || normReply.contains("cztery") -> 3
            normReply.contains("piat") || normReply == "5" || normReply.contains("numer 5") || normReply.contains("piec") -> 4
            normReply.contains("ostatni") -> choices.lastIndex
            else -> Regex("(\\d)").find(normReply)?.groupValues?.getOrNull(1)?.toIntOrNull()?.minus(1)
        }
        if (idxZeroBased != null && idxZeroBased in choices.indices) {
            return choices.get(idxZeroBased)
        }
        return findBestEpisodeByTitleOrDesc(choices, normReply)
    }

    private suspend fun handleMoodDiscoveryIfMatched(app: Context, norm: String): CommandOutcome? {
        val radioCat = when {
            norm.contains("cos spokojnego") || norm.contains("do snu") || norm.contains("chill") || norm.contains("jazz") || norm.contains("relaks") -> "r_chill_jazz"
            norm.contains("ochote na rock") || norm.contains("cos rockowego") || norm.contains("pusc rock") -> "r_rock"
            norm.contains("wiadomosci") || norm.contains("informacj") || norm.contains("publicystyk") -> "r_news"
            norm.contains("cos tanecznego") || norm.contains("do jazdy") || norm.contains("energetyczn") -> "r_pop_dance"
            norm.contains("lata 80") || norm.contains("lata 90") || norm.contains("klasyki") -> "r_80s90s"
            else -> null
        }
        if (radioCat != null && !norm.contains("podcast")) {
            val stations = OnlineCatalogRepository.getRadiosForCategory(app, radioCat)
            val chosen = stations.shuffled().firstOrNull()
            if (chosen != null) {
                val prepared = RadioCommander.prepareOnlineRadioStateForAuto(chosen.name, chosen.subtitle, chosen.streamUrl, chosen.artworkUrl)
                withContext(Dispatchers.Main) {
                    val exo = RadioCommander.ensurePlayer(app)
                    exo.setMediaItem(prepared)
                    exo.prepare()
                    exo.play()
                    RadioCommander.notifyUiState(app)
                }
                return CommandOutcome("Proponuję stację ${chosen.name}.")
            }
        }

        val podCat = when {
            norm.contains("cos naukowego") || norm.contains("podcast naukowy") || norm.contains("o kosmosie") -> "p_science_tech"
            norm.contains("cos kryminalnego") || norm.contains("podcast kryminalny") -> "p_crime"
            norm.contains("cos historycznego") || norm.contains("podcast o historii") -> "p_history"
            norm.contains("cos o swiecie") || norm.contains("geopolityk") -> "p_geopolitics"
            else -> null
        }
        if (podCat != null) {
            val pods = OnlineCatalogRepository.getPodcastsForCategory(app, podCat)
            val chosenPod = pods.shuffled().firstOrNull()
            if (chosenPod != null) {
                return playSpecificOrResumedPodcastEpisode(app, chosenPod, "", null, forceResumeIfNoSelector = true, wantsLatestExplicitly = false)
            }
        }
        return null
    }

    // =========================================================================
    // NARZĘDZIA JĘZYKOWE PL: LICZEBNIKI, RDZENIOWANIE, LEVENSHTEIN, DATY RSS
    // =========================================================================

    private data class ParsedDateRange(
        val startEpochMs: Long,
        val endEpochMs: Long,
        val matchedRawSpan: String
    )

    private val polishMonthsMap = mapOf(
        "stycznia" to 0, "styczen" to 0, "styczniu" to 0,
        "lutego" to 1, "luty" to 1, "lutym" to 1,
        "marca" to 2, "marzec" to 2, "marcu" to 2,
        "kwietnia" to 3, "kwiecien" to 3, "kwietniu" to 3,
        "maja" to 4, "maj" to 4, "maju" to 4,
        "czerwca" to 5, "czerwiec" to 5, "czerwcu" to 5,
        "lipca" to 6, "lipiec" to 6, "lipcu" to 6,
        "sierpnia" to 7, "sierpien" to 7, "sierpniu" to 7,
        "wrzesnia" to 8, "wrzesien" to 8, "wrzesniu" to 8,
        "pazdziernika" to 9, "pazdziernik" to 9, "pazdzierniku" to 9,
        "listopada" to 10, "listopad" to 10, "listopadzie" to 10,
        "grudnia" to 11, "grudzien" to 11, "grudniu" to 11
    )

    private fun parseDateRangeFromCommand(norm: String): ParsedDateRange? {
        val monthAlternation = polishMonthsMap.keys.joinToString("|")
        val nowCal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw"))
        val defaultYear = nowCal.get(Calendar.YEAR)

        // Wzorzec 1: „z okresu (od) 1 maja do 15 maja 2026 (roku)” lub „od 1 do 15 maja 2026”
        val rangeRegex = Regex("(?:z okresu\\s+)?(?:od\\s+)?(\\d{1,2})(?:\\s+($monthAlternation))?\\s+do\\s+(\\d{1,2})\\s+($monthAlternation)(?:\\s+(\\d{4}))?(?:\\s+roku)?")
        val m1 = rangeRegex.find(norm)
        if (m1 != null) {
            val d1 = m1.groupValues.get(1).toIntOrNull() ?: 1
            val mon2Name = m1.groupValues.get(4)
            val mon1Name = m1.groupValues.get(2).ifBlank { mon2Name }
            val d2 = m1.groupValues.get(3).toIntOrNull() ?: 28
            val year = m1.groupValues.get(5).toIntOrNull() ?: defaultYear
            val mon1 = polishMonthsMap.get(mon1Name) ?: return null
            val mon2 = polishMonthsMap.get(mon2Name) ?: mon1

            val startCal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).apply {
                set(year, mon1, d1.coerceIn(1, 31), 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val endCal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).apply {
                set(year, mon2, d2.coerceIn(1, 31), 23, 59, 59)
                set(Calendar.MILLISECOND, 999)
            }
            return ParsedDateRange(startCal.timeInMillis, endCal.timeInMillis, m1.value)
        }

        // Wzorzec 2: cały miesiąc np. „z maja 2026 roku”
        val singleMonthRegex = Regex("(?:z|w)\\s+($monthAlternation)(?:\\s+(\\d{4}))?(?:\\s+roku)?")
        val m2 = singleMonthRegex.find(norm)
        if (m2 != null) {
            val mon = polishMonthsMap.get(m2.groupValues.get(1)) ?: return null
            val year = m2.groupValues.get(2).toIntOrNull() ?: defaultYear
            val startCal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).apply {
                set(year, mon, 1, 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val endCal = (startCal.clone() as Calendar).apply {
                set(Calendar.DAY_OF_MONTH, getActualMaximum(Calendar.DAY_OF_MONTH))
                set(Calendar.HOUR_OF_DAY, 23)
                set(Calendar.MINUTE, 59)
                set(Calendar.SECOND, 59)
            }
            return ParsedDateRange(startCal.timeInMillis, endCal.timeInMillis, m2.value)
        }

        return null
    }

    private fun parseRssPubDateEpochMs(rawDate: String): Long? {
        val trimmed = rawDate.trim()
        if (trimmed.isBlank()) return null
        val formats = arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, d MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm Z",
            "dd MMM yyyy HH:mm:ss Z",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd"
        )
        for (fmt in formats) {
            runCatching {
                val sdf = SimpleDateFormat(fmt, Locale.ENGLISH)
                sdf.parse(trimmed)?.time
            }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun extractDurationMsFromNormalizedText(norm: String, defaultMinutesIfUnitMissing: Long?): Long {
        if (norm.contains("poltorej godziny") || norm.contains("poltora godziny")) return 90L * 60_000L
        if (norm.contains("pol godziny")) return 30L * 60_000L
        if (norm.contains("kwadrans")) return 15L * 60_000L
        if (norm.contains("poltorej minuty")) return 90_000L
        if (norm.contains("pol minuty")) return 30_000L

        var totalMs = 0L
        var foundAnyUnit = false

        Regex("(\\d{1,3})\\s*godz").find(norm)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { h ->
            totalMs += h * 3_600_000L
            foundAnyUnit = true
        }
        Regex("(\\d{1,4})\\s*min").find(norm)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { m ->
            totalMs += m * 60_000L
            foundAnyUnit = true
        }
        Regex("(\\d{1,4})\\s*sek").find(norm)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { s ->
            totalMs += s * 1_000L
            foundAnyUnit = true
        }

        if (foundAnyUnit) return totalMs

        if (defaultMinutesIfUnitMissing != null) {
            val standalone = Regex("(\\d{1,4})").find(norm)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (standalone != null) return standalone * 60_000L * defaultMinutesIfUnitMissing
        }
        return 0L
    }

    private fun convertSpokenPolishNumbers(normText: String): String {
        val units = mapOf(
            "zero" to 0, "jeden" to 1, "jedna" to 1, "jednego" to 1, "pierwszy" to 1, "pierwszego" to 1, "pierwszej" to 1,
            "dwa" to 2, "dwie" to 2, "dwoch" to 2, "drugi" to 2, "drugiego" to 2, "drugiej" to 2,
            "trzy" to 3, "trzech" to 3, "trzeci" to 3, "trzeciego" to 3, "trzeciej" to 3,
            "cztery" to 4, "czterech" to 4, "czwarty" to 4, "czwartego" to 4, "czwartej" to 4,
            "piec" to 5, "pieciu" to 5, "piaty" to 5, "piatego" to 5, "piatej" to 5,
            "szesc" to 6, "szesciu" to 6, "szosty" to 6, "szostego" to 6,
            "siedem" to 7, "siedmiu" to 7, "siodmy" to 7, "siodmego" to 7,
            "osiem" to 8, "osmiu" to 8, "osmy" to 8, "osmego" to 8,
            "dziewiec" to 9, "dziewieciu" to 9, "dziewiaty" to 9, "dziewiatego" to 9
        )
        val teens = mapOf(
            "dziesiec" to 10, "dziesieciu" to 10, "dziesiaty" to 10, "dziesiatego" to 10,
            "jedenascie" to 11, "jedenastu" to 11, "jedenasty" to 11,
            "dwanascie" to 12, "dwunastu" to 12, "dwunasty" to 12, "dwunastego" to 12,
            "trzynascie" to 13, "trzynasty" to 13,
            "czternascie" to 14, "czternasty" to 14,
            "pietnascie" to 15, "pietnastu" to 15, "pietnasty" to 15, "pietnastego" to 15,
            "szesnascie" to 16, "szesnasty" to 16,
            "siedemnascie" to 17, "siedemnasty" to 17,
            "osiemnascie" to 18, "osiemnasty" to 18,
            "dziewietnascie" to 19, "dziewietnasty" to 19
        )
        val tens = mapOf(
            "dwadziescia" to 20, "dwudziestu" to 20, "dwudziesty" to 20, "dwudziestego" to 20,
            "trzydziesci" to 30, "trzydziestu" to 30, "trzydziesty" to 30, "trzydziestego" to 30,
            "czterdziesci" to 40, "czterdziestu" to 40, "czterdziesty" to 40,
            "piecdziesiat" to 50, "piecdziesieciu" to 50,
            "szescdziesiat" to 60, "siedemdziesiat" to 70, "osiemdziesiat" to 80, "dziewiecdziesiat" to 90
        )
        val hundreds = mapOf(
            "sto" to 100, "stu" to 100, "dwiescie" to 200, "trzysta" to 300, "czterysta" to 400,
            "piecset" to 500, "szescset" to 600, "siedemset" to 700, "osiemset" to 800, "dziewiecset" to 900
        )

        val words = normText.split(" ").filter { it.isNotBlank() }
        if (words.isEmpty()) return normText

        val out = ArrayList<String>(words.size)
        var i = 0
        while (i < words.size) {
            val w = words.get(i)
            val hVal = hundreds.get(w)
            val tVal = tens.get(w)
            val teenVal = teens.get(w)
            val uVal = units.get(w)

            if (hVal != null) {
                var sum = hVal
                var consumed = 1
                val next1 = words.getOrNull(i + 1)
                if (next1 != null && teens.containsKey(next1)) {
                    sum += teens.get(next1)!!
                    consumed = 2
                } else if (next1 != null && tens.containsKey(next1)) {
                    sum += tens.get(next1)!!
                    consumed = 2
                    val next2 = words.getOrNull(i + 2)
                    if (next2 != null && units.containsKey(next2)) {
                        sum += units.get(next2)!!
                        consumed = 3
                    }
                } else if (next1 != null && units.containsKey(next1)) {
                    sum += units.get(next1)!!
                    consumed = 2
                }
                out.add(sum.toString())
                i += consumed
            } else if (tVal != null) {
                var sum = tVal
                var consumed = 1
                val next1 = words.getOrNull(i + 1)
                if (next1 != null && units.containsKey(next1)) {
                    sum += units.get(next1)!!
                    consumed = 2
                }
                out.add(sum.toString())
                i += consumed
            } else if (teenVal != null) {
                out.add(teenVal.toString())
                i++
            } else if (uVal != null) {
                // Zachowujemy „jeden” jeśli to część „o jedna czwarta” / „o jedna trzecia”
                val next1 = words.getOrNull(i + 1)
                if (w == "jedna" && (next1 == "czwarta" || next1 == "trzecia")) {
                    out.add(w)
                } else {
                    out.add(uVal.toString())
                }
                i++
            } else {
                out.add(w)
                i++
            }
        }
        return out.joinToString(" ")
    }

    private fun stemPhrase(normPhrase: String): String =
        normPhrase.split(" ").filter { it.isNotBlank() }.joinToString(" ") { stemWord(it) }

    private fun stemWord(word: String): String {
        if (word.length <= 4) return word
        val suffixes = arrayOf(
            "ami", "ach", "owi", "iem", "ego", "emu", "iej", "ych", "imi",
            "em", "ie", "ow", "om", "ej", "ym", "im", "ka", "ki", "ce", "ku",
            "a", "u", "y", "i", "e", "o"
        )
        for (suf in suffixes) {
            if (word.length - suf.length >= 3 && word.endsWith(suf)) {
                return word.substring(0, word.length - suf.length)
            }
        }
        return word
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr.set(0, i + 1)
            val ca = a.get(i)
            for (j in b.indices) {
                val cost = if (ca == b.get(j)) 0 else 1
                val ins = curr.get(j) + 1
                val del = prev.get(j + 1) + 1
                val sub = prev.get(j) + cost
                curr.set(j + 1, min(min(ins, del), sub))
            }
            for (j in 0..b.length) prev.set(j, curr.get(j))
        }
        return prev.get(b.length)
    }

    // =========================================================================
    // ANIMACJA FALI GŁOSOWEJ I SPRZĄTANIE ZASOBÓW
    // =========================================================================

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
