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
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

object JoiAssistant {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newSingleThreadExecutor()

    private var appCtx: Context? = null
    private var tts: TextToSpeech? = null
    private val ttsReady = AtomicBoolean(false)
    private var pendingSpeech: Pair<String, (() -> Unit)?>? = null

    private var recognizer: SpeechRecognizer? = null
    private val listeningNow = AtomicBoolean(false)
    private val speakingNow = AtomicBoolean(false)
    private val btSessionActive = AtomicBoolean(false)

    private var followUpContextPodcast: PodcastPreset? = null
    private var followUpEpisodes: List<EpisodeItem> = emptyList()
    private var awaitingFollowUp: Boolean = false
    private var currentSessionFromBackground: Boolean = false
    private var shouldResumeAudioAfterSession: Boolean = false
    private var activeFocusRequest: AudioFocusRequest? = null
    private var safetyFinishRunnable: Runnable? = null

    var stateChangeListener: ((Boolean, Float, String) -> Unit)? = null

    val isSessionActive: Boolean
        get() = listeningNow.get() || speakingNow.get()

    fun init(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        ensureTts(c)
    }

    private fun ensureTts(ctx: Context) {
        if (tts != null) return
        val c = ctx.applicationContext
        appCtx = c
        tts = TextToSpeech(c) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts ?: return@TextToSpeech
                val pl = Locale("pl", "PL")
                val res = engine.setLanguage(pl)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.setLanguage(Locale.getDefault())
                }
                engine.setPitch(1.02f)
                engine.setSpeechRate(1.04f)
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        speakingNow.set(true)
                        notifyOverlay(true, 0.55f, "Joi mówi...")
                    }

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post { finishSpeechAndRestore(utteranceId) }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post { finishSpeechAndRestore(utteranceId) }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        mainHandler.post { finishSpeechAndRestore(utteranceId) }
                    }
                })
                ttsReady.set(true)
                pendingSpeech?.let { (txt, after) ->
                    pendingSpeech = null
                    mainHandler.post { speak(txt, after) }
                }
            }
        }
    }

    fun toggleManualSession(ctx: Context): Boolean {
        init(ctx)
        return if (isSessionActive) {
            stopSession(ctx, announce = false)
            false
        } else {
            startSessionInternal(ctx, fromBtTap = hasBluetoothHeadsetConnected(ctx), fromBackgroundWake = false, isFollowUp = false)
            true
        }
    }

    fun startManualListen(ctx: Context) {
        init(ctx)
        startSessionInternal(ctx, fromBtTap = hasBluetoothHeadsetConnected(ctx), fromBackgroundWake = false, isFollowUp = false)
    }

    fun triggerHeadsetTouchListen(ctx: Context) {
        init(ctx)
        mainHandler.post {
            if (isSessionActive) {
                stopSession(ctx, announce = false)
            } else {
                startSessionInternal(ctx, fromBtTap = true, fromBackgroundWake = false, isFollowUp = false)
            }
        }
    }

    fun onBackgroundWakeDetected(ctx: Context) {
        init(ctx)
        mainHandler.post {
            if (isSessionActive || !VoiceGuardService.guardEnabled) {
                VoiceGuardService.pausedForActiveJoi = false
                return@post
            }
            startSessionInternal(ctx, fromBtTap = hasBluetoothHeadsetConnected(ctx), fromBackgroundWake = true, isFollowUp = false)
        }
    }

    fun stopSession(ctx: Context? = appCtx, announce: Boolean = false) {
        mainHandler.post {
            cancelSafetyTimer()
            awaitingFollowUp = false
            listeningNow.set(false)
            speakingNow.set(false)
            try { recognizer?.cancel() } catch (_: Throwable) {}
            try { recognizer?.destroy() } catch (_: Throwable) {}
            recognizer = null
            try { tts?.stop() } catch (_: Throwable) {}
            val c = ctx?.applicationContext ?: appCtx
            if (c != null) {
                closeBluetoothSco(c)
                abandonTransientFocus(c)
                if (btSessionActive.getAndSet(false)) {
                    RadioCommander.scheduleBluetoothA2dpRestoreIfNeeded(c, shouldResumeAudioAfterSession)
                } else {
                    RadioCommander.setAudioDucked(false)
                    if (shouldResumeAudioAfterSession) RadioCommander.resume(c)
                }
            }
            shouldResumeAudioAfterSession = false
            mainHandler.postDelayed({ VoiceGuardService.pausedForActiveJoi = false }, 550L)
            if (announce) RadioCommander.updateStatus("Joi wyłączona")
            notifyOverlay(false, 0f, "Joi gotowa")
        }
    }

    private fun startSessionInternal(ctx: Context, fromBtTap: Boolean, fromBackgroundWake: Boolean, isFollowUp: Boolean) {
        val c = ctx.applicationContext
        appCtx = c
        ensureTts(c)
        mainHandler.post {
            cancelSafetyTimer()
            VoiceGuardService.pausedForActiveJoi = true
            currentSessionFromBackground = fromBackgroundWake
            try { tts?.stop() } catch (_: Throwable) {}
            speakingNow.set(false)

            if (!isFollowUp) {
                shouldResumeAudioAfterSession = RadioCommander.isPlaying
            }

            if (fromBtTap || hasBluetoothHeadsetConnected(c)) {
                btSessionActive.set(true)
                RadioCommander.notifyBtVoiceSessionStarting(c)
                openBluetoothSco(c)
            } else {
                btSessionActive.set(false)
                RadioCommander.setAudioDucked(true)
            }

            if (!fromBackgroundWake) playPromptBeep()

            val promptLabel = if (isFollowUp) "Joi słucha odpowiedzi..." else if (fromBackgroundWake) "Tryb Tło • słucham..." else "Joi słucha..."
            RadioCommander.updateStatus(promptLabel)
            notifyOverlay(true, 0.28f, promptLabel)

            val startDelay = if (btSessionActive.get()) 340L else 90L
            mainHandler.postDelayed({ launchSpeechRecognizer(c) }, startDelay)
        }
    }

    private fun launchSpeechRecognizer(ctx: Context) {
        try { recognizer?.destroy() } catch (_: Throwable) {}
        recognizer = null

        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            listeningNow.set(false)
            speak("Rozpoznawanie mowy jest niedostępne w tym urządzeniu.")
            return
        }

        val sr = SpeechRecognizer.createSpeechRecognizer(ctx)
        recognizer = sr
        listeningNow.set(true)

        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                notifyOverlay(true, 0.32f, if (awaitingFollowUp) "Powiedz numer lub tytuł..." else "Słucham polecenia...")
            }

            override fun onBeginningOfSpeech() {
                notifyOverlay(true, 0.55f, "Rozpoznaję mowę...")
            }

            override fun onRmsChanged(rmsdB: Float) {
                val norm = ((rmsdB + 2f) / 12f).coerceIn(0.08f, 1.0f)
                notifyOverlay(true, norm, if (awaitingFollowUp) "Słucham wyboru..." else "Słucham...")
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                listeningNow.set(false)
                closeBluetoothSco(ctx)
            }

            override fun onError(error: Int) {
                listeningNow.set(false)
                closeBluetoothSco(ctx)
                try { sr.destroy() } catch (_: Throwable) {}
                recognizer = null

                if (currentSessionFromBackground && !awaitingFollowUp) {
                    cleanupSilentExit(ctx)
                    return
                }
                awaitingFollowUp = false
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    speak("Nie usłyszałam polecenia.")
                } else {
                    cleanupSilentExit(ctx)
                }
            }

            override fun onResults(results: Bundle?) {
                listeningNow.set(false)
                closeBluetoothSco(ctx)
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                try { sr.destroy() } catch (_: Throwable) {}
                recognizer = null
                val best = matches.firstOrNull()?.trim().orEmpty()
                if (best.isBlank()) {
                    cleanupSilentExit(ctx)
                    return
                }
                handleSpokenText(ctx, best)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val part = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (part.isNotBlank()) notifyOverlay(true, 0.65f, "„$part”")
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
        }

        try {
            sr.startListening(intent)
            scheduleSafetyTimeout(ctx, 9_500L)
        } catch (_: Throwable) {
            listeningNow.set(false)
            cleanupSilentExit(ctx)
        }
    }

    private fun handleSpokenText(ctx: Context, rawSpeech: String) {
        cancelSafetyTimer()
        val normFull = normalizePl(rawSpeech)

        if (awaitingFollowUp && followUpEpisodes.isNotEmpty()) {
            awaitingFollowUp = false
            handleEpisodeFollowUp(ctx, rawSpeech, normFull)
            return
        }

        val wakeWords = listOf("joi", "dzoj", "joy", "dzoi", "hej joi", "ok joi", "halo joi")
        val hasWakeWord = wakeWords.any { normFull.contains(it) }
        val actionVerbs = listOf(
            "wlacz", "pusc", "odtworz", "zagraj", "pauza", "zatrzymaj", "stop", "wznow", "graj",
            "nastepn", "kolejn", "poprzedn", "przewin", "cofnij", "glosniej", "ciszej",
            "dodaj do ulubionych", "ulubion", "przyspiesz", "zwolnij", "predkosc", "ktora godzina", "co teraz gra"
        )
        val hasDirectAction = actionVerbs.any { normFull.contains(it) }

        if (currentSessionFromBackground && !hasWakeWord && !hasDirectAction) {
            cleanupSilentExit(ctx)
            return
        }

        var cleaned = rawSpeech.trim()
        for (w in listOf("hej joi", "ok joi", "halo joi", "joi", "dżoj", "joy")) {
            cleaned = cleaned.replace(Regex("(?i)^\\s*$w[\\s,.:!-]*"), "").trim()
        }
        val norm = normalizePl(cleaned)

        if (norm.isBlank() || norm == "sluchasz" || norm == "jestes") {
            awaitingFollowUp = false
            speak("Słucham, w czym pomóc?") {
                startSessionInternal(ctx, fromBtTap = hasBluetoothHeadsetConnected(ctx), fromBackgroundWake = false, isFollowUp = true)
            }
            return
        }

        RadioCommander.updateStatus("Joi: „$cleaned”")
        executePolishCommand(ctx, cleaned, norm)
    }

    private fun handleEpisodeFollowUp(ctx: Context, raw: String, norm: String) {
        val pod = followUpContextPodcast
        val eps = followUpEpisodes
        if (pod == null || eps.isEmpty()) {
            executePolishCommand(ctx, raw, norm)
            return
        }
        if (norm.contains("anuluj") || norm.contains("nic") || norm.contains("zamknij")) {
            speak("Dobrze, anuluję.")
            return
        }
        val idx = extractOrdinalIndex(norm)
        if (idx != null && idx in eps.indices) {
            val chosen = eps.get(idx)
            shouldResumeAudioAfterSession = false
            RadioCommander.playPodcastEpisode(ctx, pod, chosen, true, false)
            speak("Włączam odcinek: ${chosen.title.take(55)}.")
            return
        }
        val byKeyword = eps.firstOrNull { normalizePl(it.title).contains(norm) }
        if (byKeyword != null) {
            shouldResumeAudioAfterSession = false
            RadioCommander.playPodcastEpisode(ctx, pod, byKeyword, true, false)
            speak("Włączam: ${byKeyword.title.take(55)}.")
            return
        }
        executePolishCommand(ctx, raw, norm)
    }

    private fun executePolishCommand(ctx: Context, raw: String, norm: String) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        if (norm == "pauza" || norm.contains("zatrzymaj") || norm == "stop" || norm.contains("wycisz radio")) {
            shouldResumeAudioAfterSession = false
            RadioCommander.pause(ctx)
            speak("Zatrzymano odtwarzanie.")
            return
        }

        if (norm == "wznow" || norm == "graj" || norm == "start" || norm.contains("wznow odtwarzanie")) {
            shouldResumeAudioAfterSession = true
            RadioCommander.resume(ctx)
            speak("Wznawiam.")
            return
        }

        if (norm.contains("ostatni podcast") || norm.contains("kontynuuj podcast") || norm.contains("wznow podcast")) {
            shouldResumeAudioAfterSession = false
            val ok = RadioCommander.resumeLastPodcast(ctx, false)
            speak(if (ok) "Wznawiam ostatnio słuchany podcast." else "Nie mam jeszcze zapisanego podcastu w historii.")
            return
        }

        if (norm.contains("dodaj do ulubionych") || norm.contains("zapisz w ulubionych")) {
            val added = if (RadioCommander.isPodcastMode) {
                val p = RadioCommander.currentPodcastPreset ?: PodcastPreset(name = RadioCommander.currentStationTitle, artworkUrl = RadioCommander.currentArtworkUrl)
                FavoritesAndRecentsStore.toggleFavoritePodcast(ctx, p)
            } else {
                FavoritesAndRecentsStore.toggleFavoriteRadio(ctx, RadioCommander.currentStationTitle, RadioCommander.currentStationSubtitle, RadioCommander.currentStreamUrl, RadioCommander.currentArtworkUrl)
            }
            RadioCommander.notifyUiState("FAV")
            speak(if (added) "Dodano do ulubionych." else "Usunięto z ulubionych.")
            return
        }

        if (norm.contains("glosniej") || norm.contains("podglos")) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            speak("Podgłaśniam.")
            return
        }

        if (norm.contains("ciszej") || norm.contains("przycisz")) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            speak("Ściszam.")
            return
        }

        if (norm.contains("ktora godzina") || norm.contains("jaka jest godzina")) {
            val cal = Calendar.getInstance()
            val h = cal.get(Calendar.HOUR_OF_DAY)
            val m = cal.get(Calendar.MINUTE)
            val mTxt = if (m < 10) "zero $m" else "$m"
            speak("Jest godzina $h $mTxt.")
            return
        }

        if (norm.contains("co teraz gra") || norm.contains("co jest grane") || norm.contains("jaka to stacja")) {
            val st = RadioCommander.currentStationTitle.ifBlank { "nic teraz nie gra" }
            val tr = RadioCommander.currentLiveTrackTitle
            val ep = RadioCommander.currentEpisode?.title.orEmpty()
            val msg = when {
                RadioCommander.isPodcastMode && ep.isNotBlank() -> "Słuchasz podcastu $st, odcinek: $ep."
                tr.isNotBlank() -> "Słuchasz stacji $st. Teraz gra: $tr."
                else -> "Aktualnie wybrana pozycja to $st."
            }
            speak(msg)
            return
        }

        if (norm.contains("przyspiesz") || norm.contains("zwolnij") || norm.contains("predkosc")) {
            val spd = when {
                norm.contains("dwa") || norm.contains("2") -> 2.0f
                norm.contains("poltora") || norm.contains("1.5") || norm.contains("1,5") -> 1.5f
                norm.contains("1.25") || norm.contains("1,25") || norm.contains("troche szybciej") || norm.contains("przyspiesz") -> 1.25f
                norm.contains("zwolnij") || norm.contains("0.75") -> 0.85f
                else -> 1.0f
            }
            RadioCommander.setPlaybackSpeed(spd)
            speak("Ustawiam prędkość ${String.format(Locale("pl", "PL"), "%.2f", spd)} raza.")
            return
        }

        if (norm.contains("przewin") || norm.contains("cofnij") || norm.contains("do przodu") || norm.contains("do tylu")) {
            val backward = norm.contains("cofnij") || norm.contains("do tylu") || norm.contains("wstecz")
            val num = Regex("(\\d+)").find(norm)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 1L
            val unitMs = if (norm.contains("sek")) 1_000L else 60_000L
            val delta = num * unitMs * (if (backward) -1L else 1L)
            RadioCommander.seekRelativeMs(ctx, delta)
            val dirTxt = if (backward) "Cofam" else "Przewijam"
            val unitTxt = if (unitMs == 1_000L) "$num sekund" else "$num minut"
            speak("$dirTxt o $unitTxt.")
            return
        }

        if (norm.contains("nastepn") || norm.contains("kolejn")) {
            if (RadioCommander.isPodcastMode) {
                RadioCommander.seekRelativeMs(ctx, 30_000L)
                speak("Przewijam o trzydzieści sekund.")
            } else {
                shouldResumeAudioAfterSession = false
                RadioCommander.nextStation(ctx, false)
                speak("Przełączam na następną stację: ${RadioCommander.currentStationTitle}.")
            }
            return
        }

        if (norm.contains("poprzedn")) {
            if (RadioCommander.isPodcastMode) {
                RadioCommander.seekRelativeMs(ctx, -15_000L)
                speak("Cofam o piętnaście sekund.")
            } else {
                shouldResumeAudioAfterSession = false
                RadioCommander.prevStation(ctx, false)
                speak("Przełączam na poprzednią stację: ${RadioCommander.currentStationTitle}.")
            }
            return
        }

        val matchedPodcast = Catalog.podcasts.firstOrNull { p ->
            norm.contains(normalizePl(p.name)) || p.keywords.any { kw -> norm.contains(normalizePl(kw)) }
        }
        val mentionsPodcast = matchedPodcast != null || norm.contains("podcast") || norm.contains("odcinek") || norm.contains("odcinki") || norm.contains("co nowego")

        if (mentionsPodcast) {
            val askListOnly = norm.contains("co nowego") || norm.contains("jakie odcinki") || norm.contains("lista odcinkow")
            val requestedIdx = extractOrdinalIndex(norm) ?: 0
            val cleanQuery = raw.replace(Regex("(?i)włącz|puść|odtwórz|zagraj|podcast|odcinek|odcinki|co nowego u|co nowego w|najnowszy"), "").trim()

            RadioCommander.updateStatus("Szukam odcinków podcastu...")
            ioPool.execute {
                val pod = matchedPodcast ?: OnlineCatalogRepository.searchPodcastsOnline(cleanQuery.ifBlank { raw }).firstOrNull()
                if (pod == null) {
                    mainHandler.post { speak("Nie znalazłam takiego podcastu.") }
                    return@execute
                }
                val eps = OnlineCatalogRepository.fetchEpisodes(pod, 30)
                if (eps.isEmpty()) {
                    mainHandler.post { speak("Znalazłam kanał ${pod.name}, ale nie udało się pobrać listy odcinków.") }
                    return@execute
                }
                mainHandler.post {
                    if (askListOnly) {
                        followUpContextPodcast = pod
                        followUpEpisodes = eps.take(5)
                        awaitingFollowUp = true
                        val summary = followUpEpisodes.take(3).mapIndexed { i, ep -> "numer ${i + 1}: ${ep.title.take(45)}" }.joinToString(", ")
                        speak("Najnowsze odcinki ${pod.name} to: $summary. Który włączyć?") {
                            startSessionInternal(ctx, fromBtTap = hasBluetoothHeadsetConnected(ctx), fromBackgroundWake = false, isFollowUp = true)
                        }
                    } else {
                        val chosen = eps.getOrNull(requestedIdx.coerceIn(0, eps.lastIndex)) ?: eps.get(0)
                        shouldResumeAudioAfterSession = false
                        RadioCommander.playPodcastEpisode(ctx, pod, chosen, true, false)
                        speak("Włączam ${pod.name}: ${chosen.title.take(52)}.")
                    }
                }
            }
            return
        }

        val matchedRadio = Catalog.radios.firstOrNull { r ->
            norm.contains(normalizePl(r.name)) || r.keywords.any { kw -> norm.contains(normalizePl(kw)) }
        }
        if (matchedRadio != null) {
            shouldResumeAudioAfterSession = false
            RadioCommander.playRadioPreset(ctx, matchedRadio, false)
            speak("Włączam ${matchedRadio.name}.")
            return
        }

        val stationQuery = raw.replace(Regex("(?i)włącz|puść|odtwórz|zagraj|stację|stacje|radio"), "").trim().ifBlank { raw }
        ioPool.execute {
            val foundRadio = OnlineCatalogRepository.searchRadiosOnline(stationQuery).firstOrNull()
            if (foundRadio != null && foundRadio.directUrls.isNotEmpty()) {
                mainHandler.post {
                    shouldResumeAudioAfterSession = false
                    RadioCommander.playRadioPreset(ctx, foundRadio, false)
                    speak("Włączam stację ${foundRadio.name}.")
                }
                return@execute
            }
            val foundPod = OnlineCatalogRepository.searchPodcastsOnline(stationQuery).firstOrNull()
            if (foundPod != null) {
                val ep = OnlineCatalogRepository.fetchEpisodes(foundPod, 10).firstOrNull()
                if (ep != null) {
                    mainHandler.post {
                        shouldResumeAudioAfterSession = false
                        RadioCommander.playPodcastEpisode(ctx, foundPod, ep, true, false)
                        speak("Włączam podcast ${foundPod.name}.")
                    }
                    return@execute
                }
            }
            mainHandler.post { speak("Nie znalazłam stacji ani podcastu dla zapytania: $stationQuery.") }
        }
    }

    private fun extractOrdinalIndex(norm: String): Int? {
        when {
            norm.contains("pierwsz") || norm.contains("najnowsz") -> return 0
            norm.contains("drugi") || norm.contains("przedostatni") -> return 1
            norm.contains("trzeci") -> return 2
            norm.contains("czwart") -> return 3
            norm.contains("piat") -> return 4
        }
        val numMatch = Regex("(?:numer|odcinek)\\s*(\\d{1,2})").find(norm)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (numMatch != null && numMatch in 1..30) return numMatch - 1
        val bareNum = norm.trim().toIntOrNull()
        if (bareNum != null && bareNum in 1..10) return bareNum - 1
        return null
    }

    fun speak(text: String, onFinished: (() -> Unit)? = null) {
        val c = appCtx ?: RadioCommander.appContext ?: return
        ensureTts(c)
        mainHandler.post {
            closeBluetoothSco(c)
            RadioCommander.updateStatus("Joi: $text")
            if (!canSpeakAudibly(c)) {
                finishAfterNoSpeech(c, onFinished)
                return@post
            }
            if (!ttsReady.get()) {
                pendingSpeech = text to onFinished
                scheduleSafetyTimeout(c, 5_000L)
                return@post
            }

            requestTransientDuckFocus(c)
            RadioCommander.setAudioDucked(true)
            speakingNow.set(true)
            notifyOverlay(true, 0.58f, text)

            val uttId = if (onFinished != null) {
                pendingFollowUpCallback = onFinished
                "JOI_FOLLOW_${System.currentTimeMillis()}"
            } else {
                pendingFollowUpCallback = null
                "JOI_STD_${System.currentTimeMillis()}"
            }

            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            val code = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId) ?: TextToSpeech.ERROR
            if (code == TextToSpeech.ERROR) {
                speakingNow.set(false)
                finishAfterNoSpeech(c, onFinished)
            } else {
                val estMs = max(3_500L, min(14_000L, text.length * 95L + 2_200L))
                scheduleSafetyTimeout(c, estMs)
            }
        }
    }

    private var pendingFollowUpCallback: (() -> Unit)? = null

    private fun finishSpeechAndRestore(utteranceId: String?) {
        cancelSafetyTimer()
        speakingNow.set(false)
        val c = appCtx ?: RadioCommander.appContext
        val cb = pendingFollowUpCallback
        pendingFollowUpCallback = null

        if (cb != null && utteranceId?.startsWith("JOI_FOLLOW_") == true) {
            cb.invoke()
            return
        }
        if (c != null) cleanupSilentExit(c) else notifyOverlay(false, 0f, "Joi gotowa")
    }

    private fun finishAfterNoSpeech(ctx: Context, onFinished: (() -> Unit)?) {
        if (onFinished != null) {
            onFinished.invoke()
        } else {
            cleanupSilentExit(ctx)
        }
    }

    private fun cleanupSilentExit(ctx: Context) {
        cancelSafetyTimer()
        listeningNow.set(false)
        speakingNow.set(false)
        closeBluetoothSco(ctx)
        abandonTransientFocus(ctx)
        if (btSessionActive.getAndSet(false)) {
            RadioCommander.scheduleBluetoothA2dpRestoreIfNeeded(ctx, shouldResumeAudioAfterSession)
        } else {
            RadioCommander.setAudioDucked(false)
            if (shouldResumeAudioAfterSession && !RadioCommander.isPlaying) {
                RadioCommander.resume(ctx)
            }
        }
        shouldResumeAudioAfterSession = false
        notifyOverlay(false, 0f, "Joi gotowa")
        mainHandler.postDelayed({ VoiceGuardService.pausedForActiveJoi = false }, 650L)
    }

    private fun canSpeakAudibly(ctx: Context): Boolean {
        if (RadioCommander.ttsMuted) return false
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mediaVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return mediaVol > 0
    }

    private fun requestTransientDuckFocus(ctx: Context) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                ).build()
            activeFocusRequest = req
            try { am.requestAudioFocus(req) } catch (_: Throwable) {}
        }
    }

    private fun abandonTransientFocus(ctx: Context) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activeFocusRequest?.let { try { am.abandonAudioFocusRequest(it) } catch (_: Throwable) {} }
            activeFocusRequest = null
        }
    }

    private fun openBluetoothSco(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (!hasBluetoothHeadsetConnected(ctx)) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btDev = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (btDev != null) {
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    am.setCommunicationDevice(btDev)
                    return
                }
            }
            @Suppress("DEPRECATION")
            run {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
            }
        } catch (_: Throwable) {}
    }

    private fun closeBluetoothSco(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            }
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoOn) {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
            }
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {}
    }

    private fun playPromptBeep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 55)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 110)
            mainHandler.postDelayed({ try { tg.release() } catch (_: Throwable) {} }, 250L)
        } catch (_: Throwable) {}
    }

    private fun scheduleSafetyTimeout(ctx: Context, delayMs: Long) {
        cancelSafetyTimer()
        val r = Runnable { cleanupSilentExit(ctx) }
        safetyFinishRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelSafetyTimer() {
        safetyFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        safetyFinishRunnable = null
    }

    private fun notifyOverlay(active: Boolean, amp: Float, text: String) {
        mainHandler.post { stateChangeListener?.invoke(active, amp, text) }
    }
}
