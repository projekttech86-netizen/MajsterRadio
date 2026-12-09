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

object JoiAssistant {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var appCtx: Context? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady: Boolean = false
    private var speechRecognizer: SpeechRecognizer? = null

    private val sessionRunning = AtomicBoolean(false)
    @Volatile var isListening: Boolean = false
    @Volatile var isSpeaking: Boolean = false
    @Volatile var isProcessing: Boolean = false
    @Volatile var lastSessionEndedElapsedMs: Long = 0L

    val isSessionActive: Boolean
        get() = sessionRunning.get() || isListening || isSpeaking || isProcessing

    @Volatile var statusMessage: String = "JOI GOTOWA • DOTKNIJ [◎] LUB POWIEDZ KOMENDĘ"
    @Volatile var lastTranscript: String = ""

    // Wywolywane po zakonczeniu komendy glosowej, aby MajsterApp automatycznie schowal szufladke
    var onAutoCloseDrawerRequested: (() -> Unit)? = null

    @Volatile private var currentWakeOnlyMode: Boolean = false
    @Volatile private var btScoOpenedByJoi: Boolean = false
    private var pendingSpeechAfterInit: String? = null
    private var watchdogRunnable: Runnable? = null

    private val wakeTokens = listOf(
        "joi", "joy", "dzoj", "dzoi", "dzoj", "jo i", "j o i", "czoj", "choj", "zoi", "zoj", "joe"
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appCtx = app
        if (tts == null) {
            tts = TextToSpeech(app) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val pl = Locale.forLanguageTag("pl-PL")
                    val res = tts?.setLanguage(pl)
                    ttsReady = (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED)
                    tts?.setSpeechRate(1.04f)
                    tts?.setPitch(0.98f)
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            isSpeaking = true
                            notifyUi()
                        }

                        override fun onDone(utteranceId: String?) {
                            isSpeaking = false
                            mainHandler.post { handleSpeechFinished(utteranceId.orEmpty()) }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            isSpeaking = false
                            mainHandler.post { handleSpeechFinished(utteranceId.orEmpty()) }
                        }
                    })
                    pendingSpeechAfterInit?.let { queued ->
                        pendingSpeechAfterInit = null
                        speak(queued)
                    }
                }
            }
        }
    }

    private fun notifyUi() {
        mainHandler.post { RadioCommander.notifyUiState(appCtx) }
    }

    private fun playCueTone(startTone: Boolean) {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
            tg.startTone(
                if (startTone) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_ACK,
                if (startTone) 110 else 85
            )
            mainHandler.postDelayed({ runCatching { tg.release() } }, 240L)
        }
    }

    private fun openBluetoothMicIfConnected(ctx: Context) {
        if (!RadioCommander.hasBluetoothHeadsetConnected(ctx) || RadioCommander.isCarUiMode(ctx)) return
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val scoDev = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (scoDev != null) {
                    am.setCommunicationDevice(scoDev)
                    btScoOpenedByJoi = true
                }
            } else {
                @Suppress("DEPRECATION")
                if (!am.isBluetoothScoOn) {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                    btScoOpenedByJoi = true
                }
            }
        }
    }

    private fun closeBluetoothMicIfNeeded(ctx: Context?, resumeIfWasPlaying: Boolean = true) {
        val c = ctx ?: appCtx ?: return
        if (btScoOpenedByJoi) {
            btScoOpenedByJoi = false
            runCatching {
                val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am != null) {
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
                    am.mode = AudioManager.MODE_NORMAL
                }
            }
        }
        RadioCommander.scheduleBluetoothA2dpRestoreIfNeeded(c, resumeIfWasPlaying)
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }

    private fun armWatchdog(timeoutMs: Long = 9500L) {
        cancelWatchdog()
        val r = Runnable {
            if (isListening) {
                statusMessage = "BRAK KOMENDY • GOTOWA"
                finishEntireSession(resumeAudio = true, autoCloseUi = true)
            }
        }
        watchdogRunnable = r
        mainHandler.postDelayed(r, timeoutMs)
    }

    private fun destroyRecognizerOnMain() {
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
    }

    // Przelacznik dla ikony soczewki [O]: 1 klik = otwiera i slucha, 2 klik w trakcie = przerywa i chowa
    fun toggleLensSession(context: Context): Boolean {
        init(context)
        return if (isSessionActive) {
            cancelActiveSession(context)
            false
        } else {
            startManualListening(context)
            true
        }
    }

    fun startManualListening(context: Context) {
        init(context)
        sessionRunning.set(true)
        mainHandler.post {
            beginListeningInternal(context.applicationContext, wakeOnlyVerification = false, playBeep = true)
        }
    }

    fun startListening(context: Context) = startManualListening(context)

    fun triggerHeadsetTouchListen(context: Context) {
        init(context)
        if (isSessionActive) {
            cancelActiveSession(context)
            return
        }
        sessionRunning.set(true)
        RadioCommander.notifyBtVoiceSessionStarting(context)
        mainHandler.post {
            beginListeningInternal(context.applicationContext, wakeOnlyVerification = false, playBeep = true)
        }
    }

    // Wywolywane z watku tla VoiceGuardService — natychmiast blokuje sessionRunning przed zwolnieniem AudioRecord!
    fun onBackgroundWakeDetected(context: Context) {
        if (isSessionActive) return
        sessionRunning.set(true)
        init(context)
        mainHandler.post {
            // 90 ms oddechu po zamknieciu AudioRecord w VoiceGuardService gwarantuje czysty start SpeechRecognizera
            mainHandler.postDelayed({
                beginListeningInternal(context.applicationContext, wakeOnlyVerification = true, playBeep = false)
            }, 90L)
        }
    }

    fun stopListening(context: Context? = appCtx) = cancelActiveSession(context)

    fun cancelSession(context: Context? = appCtx) = cancelActiveSession(context)

    fun cancelActiveSession(context: Context? = appCtx) {
        val c = context?.applicationContext ?: appCtx
        mainHandler.post {
            cancelWatchdog()
            isListening = false
            isSpeaking = false
            isProcessing = false
            sessionRunning.set(false)
            lastSessionEndedElapsedMs = SystemClock.elapsedRealtime()
            runCatching { tts?.stop() }
            destroyRecognizerOnMain()
            RadioCommander.setAudioDucked(false)
            closeBluetoothMicIfNeeded(c, resumeIfWasPlaying = true)
            statusMessage = "JOI GOTOWA • DOTKNIJ [◎]"
            notifyUi()
        }
    }

    private fun finishEntireSession(resumeAudio: Boolean = true, autoCloseUi: Boolean = false) {
        mainHandler.post {
            cancelWatchdog()
            isListening = false
            isSpeaking = false
            isProcessing = false
            sessionRunning.set(false)
            lastSessionEndedElapsedMs = SystemClock.elapsedRealtime()
            destroyRecognizerOnMain()
            RadioCommander.setAudioDucked(false)
            closeBluetoothMicIfNeeded(appCtx, resumeIfWasPlaying = resumeAudio)
            if (autoCloseUi) {
                onAutoCloseDrawerRequested?.invoke()
            }
            notifyUi()
        }
    }

    private fun beginListeningInternal(ctx: Context, wakeOnlyVerification: Boolean, playBeep: Boolean) {
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            statusMessage = "BRAK USŁUGI ROZPOZNAWANIA MOWY W SYSTEMIE"
            finishEntireSession(resumeAudio = true, autoCloseUi = false)
            return
        }

        cancelWatchdog()
        runCatching { tts?.stop() }
        isSpeaking = false
        isProcessing = false
        currentWakeOnlyMode = wakeOnlyVerification
        sessionRunning.set(true)

        // Zawsze swieza instancja SpeechRecognizer eliminuje blad zawieszania przy kolejnych kliknieciach
        destroyRecognizerOnMain()

        RadioCommander.setAudioDucked(true)
        if (!wakeOnlyVerification && RadioCommander.hasBluetoothHeadsetConnected(ctx) && !RadioCommander.isCarUiMode(ctx)) {
            RadioCommander.notifyBtVoiceSessionStarting(ctx)
            openBluetoothMicIfConnected(ctx)
        }
        if (playBeep) playCueTone(startTone = true)

        val recognizer = SpeechRecognizer.createSpeechRecognizer(ctx)
        speechRecognizer = recognizer

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                statusMessage = if (currentWakeOnlyMode) "TRYB TŁO • WERYFIKACJA „JOI”..." else "JOI SŁUCHA... MÓW TERAZ"
                notifyUi()
            }

            override fun onBeginningOfSpeech() {
                isListening = true
                armWatchdog(8500L)
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                isListening = false
                statusMessage = "ANALIZUJĘ POLECENIE..."
                notifyUi()
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val part = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (part.isNotBlank() && !currentWakeOnlyMode) {
                    lastTranscript = part
                    notifyUi()
                }
            }

            override fun onError(error: Int) {
                cancelWatchdog()
                isListening = false
                if (currentWakeOnlyMode) {
                    statusMessage = "CZUWANIE W TLE • POWIEDZ „JOI”"
                    finishEntireSession(resumeAudio = true, autoCloseUi = false)
                    return
                }
                statusMessage = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "NIE USŁYSZAŁAM POLECENIA"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "BRAK UPRAWNIEŃ DO MIKROFONU"
                    else -> "GOTOWA • SPRÓBUJ PONOWNIE"
                }
                finishEntireSession(resumeAudio = true, autoCloseUi = false)
            }

            override fun onResults(results: Bundle?) {
                cancelWatchdog()
                isListening = false
                val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                if (candidates.isEmpty()) {
                    finishEntireSession(resumeAudio = true, autoCloseUi = !currentWakeOnlyMode)
                    return
                }
                handleRecognizedCandidates(ctx, candidates, fromBackgroundWake = currentWakeOnlyMode)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, if (wakeOnlyVerification) 1150L else 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, if (wakeOnlyVerification) 950L else 1250L)
        }

        val startDelay = if (btScoOpenedByJoi) 260L else 25L
        mainHandler.postDelayed({
            if (!sessionRunning.get()) return@postDelayed
            isListening = true
            armWatchdog(if (wakeOnlyVerification) 6500L else 9500L)
            runCatching { recognizer.startListening(intent) }.onFailure {
                statusMessage = "BŁĄD STARTU MIKROFONU"
                finishEntireSession(resumeAudio = true, autoCloseUi = false)
            }
            notifyUi()
        }, startDelay)
    }

    private fun handleRecognizedCandidates(ctx: Context, candidates: List<String>, fromBackgroundWake: Boolean) {
        val primary = candidates.first().trim()
        if (fromBackgroundWake) {
            var matchedCommandAfterWake: String? = null
            var wakeWordDetected = false

            for (cand in candidates) {
                val norm = normalizePl(cand)
                for (w in wakeTokens) {
                    if (norm == w || norm.startsWith("$w ") || norm.contains(" $w ") || norm.endsWith(" $w")) {
                        wakeWordDetected = true
                        val stripped = stripWakePrefix(norm)
                        if (stripped.length >= 2) {
                            matchedCommandAfterWake = stripped
                            break
                        }
                    }
                }
                if (matchedCommandAfterWake != null) break
            }

            if (!wakeWordDetected) {
                // Rozmowa w pokoju / hałas bez słowa "Joi" — cicho wracamy do czuwania bez przerywania audycji
                statusMessage = "CZUWANIE W TLE • POWIEDZ „JOI”"
                finishEntireSession(resumeAudio = true, autoCloseUi = false)
                return
            }

            lastTranscript = primary
            if (!matchedCommandAfterWake.isNullOrBlank()) {
                playCueTone(startTone = false)
                executeParsedCommand(ctx, matchedCommandAfterWake!!, speakReply = true, autoCloseDrawer = true)
            } else {
                // Uzytkownik powiedzial samo "Joi" -> krotkie potwierdzenie i otwarcie pelnego nasluchu komendy
                statusMessage = "SŁUCHAM POLECENIA..."
                notifyUi()
                if (!RadioCommander.ttsMuted && canSpeakOutLoud(ctx)) {
                    speakInternal("Słucham?", utteranceTag = "FOLLOWUP_LISTEN")
                } else {
                    playCueTone(startTone = true)
                    beginListeningInternal(ctx, wakeOnlyVerification = false, playBeep = false)
                }
            }
            return
        }

        lastTranscript = primary
        val cleaned = stripWakePrefix(normalizePl(primary)).ifBlank { normalizePl(primary) }
        playCueTone(startTone = false)
        executeParsedCommand(ctx, cleaned, speakReply = true, autoCloseDrawer = true)
    }

    private fun stripWakePrefix(normText: String): String {
        var s = normText.trim()
        val prefixes = listOf("hej ", "ok ", "okej ", "halo ", "ej ")
        for (p in prefixes) {
            if (s.startsWith(p)) s = s.removePrefix(p).trim()
        }
        for (w in wakeTokens) {
            if (s == w) return ""
            if (s.startsWith("$w ")) return s.removePrefix("$w ").trim()
        }
        return s
    }

    // Dokladnie 2-parametrowa sygnatura dla MajsterApp.kt (oraz przeciazenia kompatybilnosci)
    fun handleTextCommand(context: Context, rawText: String) {
        handleTextCommand(context, rawText, speakResponse = true)
    }

    fun handleTextCommand(context: Context, rawText: String, speakResponse: Boolean) {
        init(context)
        val trimmed = rawText.trim()
        if (trimmed.isBlank()) return
        sessionRunning.set(true)
        lastTranscript = trimmed
        val cleaned = stripWakePrefix(normalizePl(trimmed)).ifBlank { normalizePl(trimmed) }
        executeParsedCommand(context.applicationContext, cleaned, speakReply = speakResponse, autoCloseDrawer = true)
    }

    fun processTextCommand(context: Context, rawText: String) = handleTextCommand(context, rawText, true)

    private fun canSpeakOutLoud(ctx: Context): Boolean {
        if (RadioCommander.ttsMuted) return false
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
            am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0
        } catch (_: Throwable) { true }
    }

    fun speak(text: String) {
        val ctx = appCtx ?: return
        if (text.isBlank() || !canSpeakOutLoud(ctx)) return
        if (!ttsReady) {
            pendingSpeechAfterInit = text
            return
        }
        speakInternal(text, utteranceTag = "STANDALONE_SPEAK")
    }

    private fun speakInternal(text: String, utteranceTag: String) {
        val engine = tts
        val ctx = appCtx
        if (engine == null || !ttsReady || ctx == null || !canSpeakOutLoud(ctx)) {
            handleSpeechFinished(utteranceTag)
            return
        }
        RadioCommander.setAudioDucked(true)
        isSpeaking = true
        val uid = "${utteranceTag}_${UUID.randomUUID()}"
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
        val res = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, uid)
        if (res == TextToSpeech.ERROR) {
            isSpeaking = false
            handleSpeechFinished(utteranceTag)
        }
    }

    private fun handleSpeechFinished(utteranceId: String) {
        val ctx = appCtx
        when {
            utteranceId.startsWith("FOLLOWUP_LISTEN") && ctx != null -> {
                beginListeningInternal(ctx, wakeOnlyVerification = false, playBeep = true)
            }
            utteranceId.startsWith("CMD_DONE_PAUSE") -> {
                finishEntireSession(resumeAudio = false, autoCloseUi = true)
            }
            utteranceId.startsWith("CMD_DONE") -> {
                finishEntireSession(resumeAudio = true, autoCloseUi = true)
            }
            else -> {
                RadioCommander.setAudioDucked(false)
                if (!isListening && !isProcessing) {
                    sessionRunning.set(false)
                    lastSessionEndedElapsedMs = SystemClock.elapsedRealtime()
                }
                notifyUi()
            }
        }
    }

    private fun finishWithReply(ctx: Context, reply: String, speakReply: Boolean, keepPaused: Boolean = false, autoClose: Boolean = true) {
        statusMessage = reply.uppercase(Locale.forLanguageTag("pl-PL"))
        isProcessing = false
        notifyUi()
        if (speakReply && canSpeakOutLoud(ctx) && ttsReady) {
            speakInternal(reply, if (keepPaused) "CMD_DONE_PAUSE" else "CMD_DONE")
        } else {
            finishEntireSession(resumeAudio = !keepPaused, autoCloseUi = autoClose)
        }
    }

    private fun executeParsedCommand(ctx: Context, normCmd: String, speakReply: Boolean, autoCloseDrawer: Boolean) {
        isProcessing = true
        statusMessage = "WYKONUJĘ: ${normCmd.uppercase(Locale.ROOT)}"
        notifyUi()

        ioScope.launch {
            // 1. Zatrzymanie / Pauza
            if (normCmd in listOf("stop", "pauza", "zatrzymaj", "cisza", "wylacz", "wstrzymaj", "wylacz radio", "zatrzymaj odtwarzanie")) {
                withContext(Dispatchers.Main) {
                    RadioCommander.pause(ctx)
                    finishWithReply(ctx, "Zatrzymano odtwarzanie", speakReply = false, keepPaused = true, autoClose = autoCloseDrawer)
                }
                return@launch
            }

            // 2. Wznowienie
            if (normCmd in listOf("wznow", "graj", "kontynuuj", "start", "odtwarzaj dalej", "graj dalej")) {
                withContext(Dispatchers.Main) {
                    RadioCommander.resume(ctx)
                    finishWithReply(ctx, "Wznawiam odtwarzanie", speakReply, keepPaused = false, autoClose = autoCloseDrawer)
                }
                return@launch
            }

            // 3. Zmiana jakosci strumienia
            if (normCmd.contains("jakosc") || normCmd.contains("strumien") || normCmd.contains("bitrate") || normCmd.contains("oszczedzaj transfer")) {
                val label = withContext(Dispatchers.Main) { RadioCommander.cycleStreamQuality() }
                withContext(Dispatchers.Main) {
                    finishWithReply(ctx, "Jakość strumienia: $label", speakReply, autoClose = autoCloseDrawer)
                }
                return@launch
            }

            // 4. Ulubione
            if (normCmd.contains("ulubion")) {
                val nowFav = withContext(Dispatchers.Main) { RadioCommander.toggleCurrentItemFavorite(ctx) }
                val msg = if (nowFav) "Dodano do ulubionych" else "Usunięto z ulubionych"
                withContext(Dispatchers.Main) {
                    finishWithReply(ctx, msg, speakReply, autoClose = autoCloseDrawer)
                }
                return@launch
            }

            // 5. EPG / Co teraz leci na antenie
            if (normCmd.contains("co leci") || normCmd.contains("co jest grane") || normCmd.contains("ramowk") || normCmd.contains("jaka audycja") || normCmd.contains("jaka stacja")) {
                val msg = if (RadioCommander.isPodcastMode) {
                    val pod = RadioCommander.currentPodcastPreset?.name.orEmpty()
                    val ep = RadioCommander.currentEpisode?.title.orEmpty()
                    "Słuchasz podcastu $pod, odcinek: $ep"
                } else {
                    val st = RadioCommander.currentStationTitle
                    val epgFirstLine = RadioCommander.getCurrentRadioEpgCard().lineSequence().firstOrNull()?.replace("▶ ", "").orEmpty()
                    "$st. $epgFirstLine"
                }
                withContext(Dispatchers.Main) {
                    finishWithReply(ctx, msg, speakReply, autoClose = autoCloseDrawer)
                }
                return@launch
            }

            // 6. Nastepna / Poprzednia stacja
            if (normCmd.contains("nastepn") || normCmd == "dalej" || normCmd.contains("kolejn")) {
                withContext(Dispatchers.Main) {
                    if (RadioCommander.isPodcastMode) {
                        RadioCommander.seekRelativeMs(30_000L)
                        finishWithReply(ctx, "Przewinięto o 30 sekund", speakReply = false, autoClose = autoCloseDrawer)
                    } else {
                        RadioCommander.nextRadioPreset(speakConfirm = false)
                        finishWithReply(ctx, "Włączam ${RadioCommander.currentStationTitle}", speakReply, autoClose = autoCloseDrawer)
                    }
                }
                return@launch
            }
            if (normCmd.contains("poprzedni") || normCmd == "wstecz") {
                withContext(Dispatchers.Main) {
                    if (RadioCommander.isPodcastMode) {
                        RadioCommander.seekRelativeMs(-15_000L)
                        finishWithReply(ctx, "Cofnięto o 15 sekund", speakReply = false, autoClose = autoCloseDrawer)
                    } else {
                        RadioCommander.prevRadioPreset(speakConfirm = false)
                        finishWithReply(ctx, "Włączam ${RadioCommander.currentStationTitle}", speakReply, autoClose = autoCloseDrawer)
                    }
                }
                return@launch
            }

            // 7. Przewijanie podcastu o zadany czas (np. "przewin 5 minut", "cofnij 2 minuty")
            if (normCmd.contains("przewin") || normCmd.contains("cofnij") || normCmd.contains("do przodu") || normCmd.contains("do tylu")) {
                val num = Regex("(\\d+)").find(normCmd)?.groupValues?.get(1)?.toLongOrNull() ?: 30L
                val isMinutes = normCmd.contains("min")
                val deltaMs = (if (isMinutes) num * 60_000L else num * 1000L) * (if (normCmd.contains("cofnij") || normCmd.contains("tylu")) -1L else 1L)
                withContext(Dispatchers.Main) {
                    RadioCommander.seekRelativeMs(deltaMs)
                    finishWithReply(ctx, "Przesunięto oś czasu", speakReply = false, autoClose = autoCloseDrawer)
                }
                return@launch
            }

            // 8. Predkosc odtwarzania
            if (normCmd.contains("predkosc") || normCmd.contains("tempo") || normCmd.contains("przyspiesz") || normCmd.contains("zwolnij")) {
                val targetSpeed = when {
                    normCmd.contains("2") && !normCmd.contains("1") -> 2.0f
                    normCmd.contains("1 75") || normCmd.contains("175") -> 1.75f
                    normCmd.contains("1 5") || normCmd.contains("poltora") -> 1.5f
                    normCmd.contains("1 25") || normCmd.contains("przyspiesz") -> 1.25f
                    normCmd.contains("0 75") || normCmd.contains("zwolnij") -> 0.85f
                    else -> 1.0f
                }
                withContext(Dispatchers.Main) {
                    RadioCommander.setPlaybackSpeed(targetSpeed)
                    finishWithReply(ctx, "Tempo ${targetSpeed}x", speakReply, autoClose = autoCloseDrawer)
                }
                return@launch
            }

            // 9. Glosnosc
            if (normCmd.contains("glosniej") || normCmd.contains("ciszej") || normCmd.contains("glosnosc")) {
                val pct = Regex("(\\d+)").find(normCmd)?.groupValues?.get(1)?.toIntOrNull()
                withContext(Dispatchers.Main) {
                    when {
                        pct != null -> RadioCommander.adjustVolumePercent(pct)
                        normCmd.contains("ciszej") -> RadioCommander.adjustVolumeByStep(ctx, up = false)
                        else -> RadioCommander.adjustVolumeByStep(ctx, up = true)
                    }
                    finishWithReply(ctx, "Zmieniono głośność", speakReply = false, autoClose = autoCloseDrawer)
                }
                return@launch
            }

            // 10. Wznowienie ostatniego podcastu
            if ((normCmd.contains("ostatni") || normCmd.contains("wznow")) && normCmd.contains("podcast")) {
                val ok = withContext(Dispatchers.Main) { RadioCommander.resumeLastPodcast(ctx, speakConfirm = false) }
                withContext(Dispatchers.Main) {
                    finishWithReply(
                        ctx,
                        if (ok) "Wznawiam ostatni podcast" else "Brak zapisanego podcastu w historii",
                        speakReply,
                        autoClose = autoCloseDrawer
                    )
                }
                return@launch
            }

            // Oczyszczenie frazy docelowej ze slow rozkazujacych
            val cleanQuery = normCmd
                .replace(Regex("^(wlacz|odtworz|pusc|posluchaj|zagraj|znajdz|szukaj)\\s+"), "")
                .trim()

            val episodeNumberReq = Regex("(?:odcinek|odc|nr|numer)\\s*(\\d+)").find(cleanQuery)?.groupValues?.get(1)?.toIntOrNull()
            val queryWithoutEp = cleanQuery.replace(Regex("(?:odcinek|odc|nr|numer)\\s*\\d+"), "").replace("najnowszy", "").trim()

            val explicitlyWantsRadio = cleanQuery.startsWith("radio ") && Catalog.podcasts.none { normalizePl(it.name) == cleanQuery }
            val explicitlyWantsPodcast = cleanQuery.contains("podcast") || episodeNumberReq != null

            // 11. Sprawdzenie znanych polskich podcastow (lub wyrazenie z "podcast" / numerem odcinka)
            val podcastQuery = queryWithoutEp.replace("podcast", "").trim().ifBlank { queryWithoutEp }
            val knownPodMatch = OnlineCatalogRepository.getAllKnownPodcastsMerged(ctx).firstOrNull { p ->
                val pn = normalizePl(p.name)
                pn == podcastQuery || (podcastQuery.length >= 4 && (pn.contains(podcastQuery) || p.keywords.any { k -> podcastQuery.contains(k) }))
            }

            if (!explicitlyWantsRadio && (knownPodMatch != null || explicitlyWantsPodcast)) {
                val chosenPodcast = knownPodMatch
                    ?: RadioCommander.searchPodcastsOnline(podcastQuery, limit = 5).firstOrNull()
                if (chosenPodcast != null) {
                    val eps = RadioCommander.fetchEpisodes(chosenPodcast, maxCount = 80)
                    if (eps.isNotEmpty()) {
                        val chosenEp = if (episodeNumberReq != null) {
                            eps.firstOrNull { normalizePl(it.title).contains("$episodeNumberReq") }
                                ?: eps.getOrNull((episodeNumberReq - 1).coerceAtLeast(0))
                                ?: eps.first()
                        } else eps.first()
                        withContext(Dispatchers.Main) {
                            RadioCommander.playPodcastEpisode(ctx, chosenPodcast, chosenEp, autoResume = true, speakConfirm = false)
                            finishWithReply(ctx, "Włączam ${chosenPodcast.name}", speakReply, autoClose = autoCloseDrawer)
                        }
                        return@launch
                    }
                }
            }

            // 12. Sprawdzenie stacji w katalogu głównym (Eska, ZET, 357, RNŚ, TOK FM, VOX, Plus, Złote...)
            val radioTarget = cleanQuery.removePrefix("radio ").trim().ifBlank { cleanQuery }
            val presetRadio = Catalog.radios.firstOrNull { r ->
                val rn = normalizePl(r.name)
                rn == cleanQuery || rn == radioTarget || r.keywords.any { k -> cleanQuery == k || radioTarget == k || (k.length >= 3 && cleanQuery.contains(k)) }
            }
            if (presetRadio != null) {
                withContext(Dispatchers.Main) {
                    RadioCommander.playRadioPreset(ctx, presetRadio, speakConfirm = false)
                    finishWithReply(ctx, "Włączam ${presetRadio.name}", speakReply, autoClose = autoCloseDrawer)
                }
                return@launch
            }

            // 13. Wyszukanie w Radio-Browser PL, a jesli brak — w polskich podcastach iTunes
            val onlineRadios = RadioCommander.searchRadioBrowserStations(radioTarget, limit = 5)
            if (onlineRadios.isNotEmpty()) {
                val hit = onlineRadios.first()
                withContext(Dispatchers.Main) {
                    RadioCommander.playOnlineRadioByName(hit.name, speakConfirm = false)
                    finishWithReply(ctx, "Włączam ${hit.name}", speakReply, autoClose = autoCloseDrawer)
                }
                return@launch
            }

            val fallbackPods = RadioCommander.searchPodcastsOnline(podcastQuery, limit = 5)
            if (fallbackPods.isNotEmpty()) {
                val pod = fallbackPods.first()
                val eps = RadioCommander.fetchEpisodes(pod, maxCount = 30)
                if (eps.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        RadioCommander.playPodcastEpisode(ctx, pod, eps.first(), autoResume = true, speakConfirm = false)
                        finishWithReply(ctx, "Włączam podcast ${pod.name}", speakReply, autoClose = autoCloseDrawer)
                    }
                    return@launch
                }
            }

            withContext(Dispatchers.Main) {
                finishWithReply(ctx, "Nie znaleziono stacji ani podcastu: $cleanQuery", speakReply, autoClose = false)
            }
        }
    }
}
