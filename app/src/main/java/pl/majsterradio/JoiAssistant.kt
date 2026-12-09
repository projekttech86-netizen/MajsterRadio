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

    data class JoiDecision(
        val action: String,
        val target: String = "",
        val volume: Int = -1
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var appCtx: Context? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady: Boolean = false
    private var pendingSpeech: Pair<String, (() -> Unit)?>? = null
    private var speechDoneCallback: (() -> Unit)? = null

    private var recognizer: SpeechRecognizer? = null
    private val sessionActiveFlag = AtomicBoolean(false)
    private var sessionTimeoutRunnable: Runnable? = null

    val isSessionActive: Boolean
        get() = sessionActiveFlag.get()

    val isBusyListeningOrSpeaking: Boolean
        get() = sessionActiveFlag.get()

    private var pendingPodcastCandidates: List<PodcastPreset> = emptyList()
    private var pendingEpisodePreset: PodcastPreset? = null
    private var pendingEpisodesList: List<EpisodeItem> = emptyList()

    private val wakeTokens = listOf(
        "joi", "dzoj", "dzoi", "joy", "joe", "jola", "choj", "hoj", "czoj", "hej joi", "halo joi"
    )

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (tts != null) return
        mainHandler.post {
            try {
                tts = TextToSpeech(app) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val engine = tts ?: return@TextToSpeech
                        val pl = Locale.forLanguageTag("pl-PL")
                        val res = engine.setLanguage(pl)
                        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                            engine.language = Locale.getDefault()
                        }
                        engine.setSpeechRate(1.03f)
                        engine.setPitch(1.04f)
                        engine.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}
                            override fun onDone(utteranceId: String?) {
                                mainHandler.post {
                                    val cb = speechDoneCallback
                                    speechDoneCallback = null
                                    if (cb != null) cb.invoke() else finishSession(resumeMusic = true)
                                }
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                mainHandler.post {
                                    speechDoneCallback = null
                                    finishSession(resumeMusic = true)
                                }
                            }
                        })
                        ttsReady = true
                        pendingSpeech?.let { (txt, cb) ->
                            pendingSpeech = null
                            speak(txt, cb)
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    fun canMakeSound(ctx: Context? = appCtx): Boolean {
        if (RadioCommander.ttsMuted) return false
        val c = ctx ?: appCtx ?: return true
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
            am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0
        } catch (_: Throwable) {
            true
        }
    }

    fun shouldInterceptBtSingleTapForVoice(ctx: Context): Boolean =
        RadioCommander.hasBluetoothHeadsetConnected(ctx) && !RadioCommander.isCarUiMode(ctx)

    fun stopSpeakingNow() {
        mainHandler.post {
            speechDoneCallback = null
            runCatching { tts?.stop() }
        }
    }

    // Wywoływane przez soczewkę Joi w MajsterApp.kt (dokładnie 1 parametr Context)
    fun triggerManualListen(ctx: Context) {
        init(ctx)
        if (sessionActiveFlag.get()) {
            cancelActiveSession(ctx)
            return
        }
        startListeningInternal(ctx.applicationContext, requireWakeWord = false, playStartBeep = true)
    }

    fun triggerHeadsetTouchListen(ctx: Context) {
        init(ctx)
        if (sessionActiveFlag.get()) {
            cancelActiveSession(ctx)
            return
        }
        startListeningInternal(ctx.applicationContext, requireWakeWord = false, playStartBeep = true)
    }

    // Wywoływane przez VoiceGuardService w Trybie Tło — najpierw cicho sprawdza, czy padło słowo „Joi”
    fun onBackgroundWakeDetected(ctx: Context) {
        init(ctx)
        if (!VoiceGuardService.guardEnabled || sessionActiveFlag.get()) return
        startListeningInternal(ctx.applicationContext, requireWakeWord = true, playStartBeep = false)
    }

    fun triggerStandbyWakeSession(ctx: Context) = onBackgroundWakeDetected(ctx)

    // Wywoływane przez okienko wpisywania w MajsterApp.kt (dokładnie 2 parametry: Context, String!)
    fun handleTextCommand(ctx: Context, rawText: String) {
        init(ctx)
        val clean = rawText.trim()
        if (clean.isBlank()) return
        sessionActiveFlag.set(true)
        executePolishCommand(ctx.applicationContext, clean, allowFollowUpMic = false)
    }

    fun cancelActiveSession(ctx: Context? = appCtx) {
        val c = ctx ?: appCtx
        mainHandler.post {
            clearSessionTimeout()
            speechDoneCallback = null
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { tts?.stop() }
            if (c != null) closeBluetoothScoIfNeeded(c)
            sessionActiveFlag.set(false)
            RadioCommander.setAudioDucked(false)
            RadioCommander.scheduleBluetoothA2dpRestoreIfNeeded(c, 220L)
            RadioCommander.updateStatus(RadioCommander.channelTitle, "Gotowy")
        }
    }

    fun speak(text: String, withChime: Boolean) {
        if (withChime) playBeep(ToneGenerator.TONE_PROP_BEEP, 90)
        speak(text, null)
    }

    fun speak(text: String, onDone: (() -> Unit)? = null) {
        val c = appCtx
        if (text.isBlank() || !canMakeSound(c)) {
            mainHandler.post {
                if (onDone != null) onDone.invoke() else finishSession(resumeMusic = true)
            }
            return
        }
        mainHandler.post {
            if (!ttsReady || tts == null) {
                pendingSpeech = text to onDone
                if (c != null) init(c)
                mainHandler.postDelayed({
                    if (!ttsReady) {
                        pendingSpeech = null
                        if (onDone != null) onDone.invoke() else finishSession(resumeMusic = true)
                    }
                }, 1500L)
                return@post
            }
            sessionActiveFlag.set(true)
            if (c != null) closeBluetoothScoIfNeeded(c)
            RadioCommander.setAudioDucked(true)
            speechDoneCallback = onDone
            val id = "joi_${UUID.randomUUID()}"
            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            val res = runCatching { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, id) }
                .getOrDefault(TextToSpeech.ERROR)
            if (res == TextToSpeech.ERROR) {
                speechDoneCallback = null
                if (onDone != null) onDone.invoke() else finishSession(resumeMusic = true)
            }
        }
    }

    private fun startListeningInternal(ctx: Context, requireWakeWord: Boolean, playStartBeep: Boolean) {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                sessionActiveFlag.set(false)
                if (!requireWakeWord) speak("Rozpoznawanie mowy jest niedostępne.")
                return@post
            }

            sessionActiveFlag.set(true)
            clearSessionTimeout()

            // W trybie tła NIE ściszamy radia ani nie pikamy, dopóki użytkownik faktycznie nie powie „Joi”
            if (!requireWakeWord) {
                if (RadioCommander.hasBluetoothHeadsetConnected(ctx)) {
                    RadioCommander.notifyBtVoiceSessionStarting(ctx)
                    openBluetoothScoIfNeeded(ctx)
                } else {
                    RadioCommander.setAudioDucked(true)
                }
                if (playStartBeep) playBeep(ToneGenerator.TONE_PROP_BEEP, 110)
                RadioCommander.updateStatus("JOI • SŁUCHAM", "Powiedz komendę, stację lub podcast…")
            }

            val timeoutMs = if (requireWakeWord) 5500L else 8500L
            val timeoutRun = Runnable {
                if (sessionActiveFlag.get()) {
                    runCatching { recognizer?.stopListening() }
                    runCatching { recognizer?.destroy() }
                    recognizer = null
                    finishSession(resumeMusic = true)
                }
            }
            sessionTimeoutRunnable = timeoutRun
            mainHandler.postDelayed(timeoutRun, timeoutMs)

            runCatching { recognizer?.destroy() }
            val sr = SpeechRecognizer.createSpeechRecognizer(ctx)
            recognizer = sr

            var handledWakeEarly = false

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onError(error: Int) {
                    if (handledWakeEarly) return
                    clearSessionTimeout()
                    runCatching { sr.destroy() }
                    if (recognizer === sr) recognizer = null
                    finishSession(resumeMusic = true)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!requireWakeWord || handledWakeEarly) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotBlank()) {
                        val norm = normalizePl(partial)
                        if (containsWakeWord(norm)) {
                            // Gdy słychać „Joi”, od razu lekko ściszamy muzykę, żeby czysto złapać resztę zdania
                            RadioCommander.setAudioDucked(true)
                        }
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (handledWakeEarly) return
                    clearSessionTimeout()
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    runCatching { sr.destroy() }
                    if (recognizer === sr) recognizer = null
                    closeBluetoothScoIfNeeded(ctx)

                    val best = matches.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                    if (best.isBlank()) {
                        finishSession(resumeMusic = true)
                        return
                    }

                    if (requireWakeWord) {
                        val stripped = extractAfterWakeWord(best)
                        if (stripped == null) {
                            // Rozmowa w tle bez słowa „Joi” — ignorujemy po cichu
                            finishSession(resumeMusic = true)
                            return
                        }
                        if (stripped.length < 2) {
                            // Użytkownik powiedział samo „Hej Joi” -> odpowiadamy „Słucham?” i otwieramy mikrofon na polecenie
                            RadioCommander.setAudioDucked(true)
                            speak("Słucham?") {
                                startListeningInternal(ctx, requireWakeWord = false, playStartBeep = true)
                            }
                            return
                        }
                        RadioCommander.setAudioDucked(true)
                        executePolishCommand(ctx, stripped, allowFollowUpMic = true)
                    } else {
                        val cleaned = extractAfterWakeWord(best) ?: best
                        executePolishCommand(ctx, cleaned, allowFollowUpMic = true)
                    }
                }
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, if (requireWakeWord) 1100L else 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, if (requireWakeWord) 900L else 1200L)
            }

            val startDelay = if (!requireWakeWord && RadioCommander.hasBluetoothHeadsetConnected(ctx)) 260L else 20L
            mainHandler.postDelayed({
                runCatching { sr.startListening(intent) }.onFailure {
                    clearSessionTimeout()
                    finishSession(resumeMusic = true)
                }
            }, startDelay)
        }
    }

    private fun containsWakeWord(norm: String): Boolean {
        val padded = " $norm "
        return wakeTokens.any { tok -> padded.contains(" $tok ") || norm.startsWith("$tok ") || norm == tok }
    }

    private fun extractAfterWakeWord(raw: String): String? {
        val norm = normalizePl(raw)
        if (!containsWakeWord(norm)) return null
        var rest = norm
        for (tok in wakeTokens.sortedByDescending { it.length }) {
            val idx = rest.indexOf(tok)
            if (idx >= 0) {
                rest = rest.substring(idx + tok.length).trim()
                break
            }
        }
        rest = rest.removePrefix("prosze").removePrefix("teraz").trim()
        return rest
    }

    fun analyzePolishIntentOffline(raw: String): JoiDecision {
        val n = normalizePl(raw)
        if (n.contains("pauz") || n.contains("zatrzymaj") || n == "stop" || n.contains("wylacz granie")) {
            return JoiDecision("pause")
        }
        if (n == "wznow" || n == "graj" || n.contains("kontynuuj")) {
            return JoiDecision("resume")
        }
        if (n.contains("glosniej") || n.contains("podglos")) return JoiDecision("volume_up", volume = 15)
        if (n.contains("ciszej") || n.contains("przycisz")) return JoiDecision("volume_down", volume = 15)
        if (n.contains("nastepn") || n.contains("kolejn")) return JoiDecision("next")
        if (n.contains("poprzedn") || n.contains("cofnij stacj")) return JoiDecision("prev")

        val cleanTarget = cleanMediaQuery(n)
        val looksLikePodcast = n.contains("podcast") || n.contains("odcinek") ||
            Catalog.podcasts.any { p -> normalizePl(p.name).contains(cleanTarget) || p.keywords.any { cleanTarget.contains(it) } }
        return if (looksLikePodcast) {
            JoiDecision("play_podcast", target = cleanTarget)
        } else {
            JoiDecision("play_station", target = cleanTarget)
        }
    }

    private fun executePolishCommand(ctx: Context, rawText: String, allowFollowUpMic: Boolean) {
        val norm = normalizePl(rawText)
        if (norm.isBlank()) {
            finishSession(resumeMusic = true)
            return
        }

        // 1. Wybór numeru z wcześniejszej listy wyników Joi („numer 2”, „drugi”, „2”)
        val chosenIdx = parseChoiceNumber(norm)
        if (chosenIdx != null) {
            if (pendingPodcastCandidates.isNotEmpty() && chosenIdx in 1..pendingPodcastCandidates.size) {
                val chosen = pendingPodcastCandidates.get(chosenIdx - 1)
                pendingPodcastCandidates = emptyList()
                RadioCommander.playPodcastLatest(ctx, chosen, speakConfirm = false)
                speak("Włączam ${chosen.name}.")
                return
            }
            val epPreset = pendingEpisodePreset
            if (epPreset != null && pendingEpisodesList.isNotEmpty() && chosenIdx in 1..pendingEpisodesList.size) {
                val ep = pendingEpisodesList.get(chosenIdx - 1)
                pendingEpisodePreset = null
                pendingEpisodesList = emptyList()
                RadioCommander.playPodcastEpisode(ctx, epPreset, ep, autoResume = true, speakConfirm = false)
                speak("Odtwarzam ${ep.title}.")
                return
            }
        }

        // 2. Pauza / Stop
        if (norm == "stop" || norm.contains("pauz") || norm.contains("zatrzymaj") || norm.contains("wstrzymaj")) {
            RadioCommander.pause(ctx)
            speak("Zatrzymano.") { finishSession(resumeMusic = false) }
            return
        }

        // 3. Wznów
        if (norm == "graj" || norm == "wznow" || norm.contains("wznow odtwarzanie") || norm.contains("kontynuuj")) {
            RadioCommander.resume(ctx)
            speak("Wznawiam.")
            return
        }

        // 4. Ulubione
        if (norm.contains("ulubion")) {
            val added = RadioCommander.toggleCurrentItemFavorite(ctx)
            speak(if (added) "Dodano do ulubionych." else "Usunięto z ulubionych.")
            return
        }

        // 5. Głośność
        if (norm.contains("glosniej") || norm.contains("podglos")) {
            RadioCommander.adjustVolumeByStep(ctx, up = true)
            speak("Głośniej.")
            return
        }
        if (norm.contains("ciszej") || norm.contains("scisz") || norm.contains("przycisz")) {
            RadioCommander.adjustVolumeByStep(ctx, up = false)
            speak("Ciszej.")
            return
        }
        Regex("(\\d{1,3})\\s*(procent|%)").find(norm)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { pct ->
            RadioCommander.setVolumePercent(ctx, pct)
            speak("Głośność $pct procent.")
            return
        }

        // 6. Przewijanie podcastu i zmiana stacji
        if (norm.contains("przewin") || norm.contains("cofnij o ") || norm.contains("do przodu")) {
            val mins = Regex("(\\d+)\\s*min").find(norm)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val secs = Regex("(\\d+)\\s*sek").find(norm)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val deltaMs = when {
                mins > 0L -> mins * 60_000L
                secs > 0L -> secs * 1000L
                else -> 30_000L
            }
            val back = norm.contains("cofnij") || norm.contains("tyl") || norm.contains("wstecz")
            RadioCommander.seekRelativeMs(ctx, if (back) -deltaMs else deltaMs)
            speak(if (back) "Cofam." else "Przewijam.")
            return
        }

        if (norm.contains("nastepn") || norm.contains("kolejn")) {
            RadioCommander.nextStation(ctx, speakConfirm = false)
            speak("Następna stacja.")
            return
        }
        if (norm.contains("poprzedn")) {
            RadioCommander.prevStation(ctx, speakConfirm = false)
            speak("Poprzednia stacja.")
            return
        }

        // 7. Co teraz gra?
        if (norm.contains("co gra") || norm.contains("co leci") || norm.contains("jaka stacja") || norm.contains("jaki podcast")) {
            val info = if (RadioCommander.isPodcastMode) {
                "Słuchasz podcastu ${RadioCommander.channelTitle}, odcinek ${RadioCommander.currentEpisode?.title.orEmpty()}."
            } else {
                "Gra stacja ${RadioCommander.currentStationTitle}."
            }
            speak(info)
            return
        }

        // 8. Rozpoznanie żądania konkretnego numeru odcinka (np. „Górczyk odcinek 315”)
        val requestedEpNumber = Regex("odcinek\\s*(?:numer\\s*|nr\\s*)?(\\d{1,4})").find(norm)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()

        val queryClean = cleanMediaQuery(norm)
        val explicitRadio = norm.contains("radio ") || norm.startsWith("radio") || norm.contains("stacj") || norm.contains(" fm")
        val explicitPodcast = norm.contains("podcast") || norm.contains("odcinek") || norm.contains("audycj")

        if (queryClean.isBlank()) {
            if (explicitPodcast) {
                if (!RadioCommander.resumeLastPodcast(ctx, speakConfirm = false)) {
                    RadioCommander.playPodcastLatest(ctx, Catalog.podcasts.first(), speakConfirm = false)
                }
                speak("Włączam podcast.")
            } else {
                RadioCommander.resume(ctx)
                speak("Włączam radio.")
            }
            return
        }

        // 9. Najpierw szybkie dopasowanie do wbudowanych stacji i podcastów, a potem wyszukiwanie online
        ioScope.launch {
            val localRadio = if (!explicitPodcast || norm.contains("radio naukowe")) {
                Catalog.radios.firstOrNull { r ->
                    val rn = normalizePl(r.name)
                    rn == queryClean || rn.contains(queryClean) || queryClean.contains(rn) ||
                        r.keywords.any { k -> queryClean == k || queryClean.contains(k) }
                }
            } else null

            val knownPodcasts = OnlineCatalogRepository.getAllKnownPodcastsMerged(ctx)
            val localPodcast = if (!explicitRadio || norm.contains("radio naukowe")) {
                knownPodcasts.firstOrNull { p ->
                    val pn = normalizePl(p.name)
                    pn == queryClean || pn.contains(queryClean) || queryClean.contains(pn) ||
                        p.keywords.any { k -> queryClean == k || queryClean.contains(k) }
                }
            } else null

            if (localPodcast != null && (explicitPodcast || requestedEpNumber != null || localRadio == null)) {
                playPodcastWithOptionalEpisode(ctx, localPodcast, requestedEpNumber)
                return@launch
            }

            if (localRadio != null) {
                withContext(Dispatchers.Main) {
                    RadioCommander.playRadioPreset(ctx, localRadio, speakConfirm = false)
                    speak("Włączam ${localRadio.name}.")
                }
                return@launch
            }

            // Jeśli użytkownik pyta o podcast (lub nie podał słowa „radio”, a pasuje polski podcast w iTunes)
            if (!explicitRadio) {
                val onlinePods = OnlineCatalogRepository.searchPolishPodcasts(queryClean, limit = 6)
                val strongPod = onlinePods.firstOrNull { p ->
                    val pn = normalizePl(p.name)
                    explicitPodcast || pn == queryClean || pn.contains(queryClean) || queryClean.contains(pn)
                }
                if (strongPod != null) {
                    if (norm.contains("szukaj") && onlinePods.size > 1 && allowFollowUpMic) {
                        pendingPodcastCandidates = onlinePods.take(4)
                        val names = pendingPodcastCandidates.mapIndexed { i, p -> "${i + 1}: ${p.name}" }.joinToString(", ")
                        withContext(Dispatchers.Main) {
                            speak("Znalazłam: $names. Który numer włączyć?") {
                                startListeningInternal(ctx, requireWakeWord = false, playStartBeep = true)
                            }
                        }
                    } else {
                        playPodcastWithOptionalEpisode(ctx, strongPod, requestedEpNumber)
                    }
                    return@launch
                }
            }

            // Wyszukiwanie stacji radiowej w polskiej bazie Radio-Browser (1000+ stacji)
            val onlineRadios = RadioCommander.searchRadioBrowserStations(queryClean, limit = 5)
            if (onlineRadios.isNotEmpty()) {
                val bestRadio = onlineRadios.first()
                withContext(Dispatchers.Main) {
                    RadioCommander.searchAndPlayOnlineRadio(ctx, bestRadio.name, speakConfirm = false)
                    speak("Włączam ${bestRadio.name}.")
                }
                return@launch
            }

            // Ostateczny fallback w polskich podcastach
            val fallbackPods = OnlineCatalogRepository.searchPolishPodcasts(queryClean, limit = 3)
            if (fallbackPods.isNotEmpty()) {
                playPodcastWithOptionalEpisode(ctx, fallbackPods.first(), requestedEpNumber)
                return@launch
            }

            withContext(Dispatchers.Main) {
                speak("Nie znalazłam polskiej stacji ani podcastu o nazwie $queryClean.")
            }
        }
    }

    private suspend fun playPodcastWithOptionalEpisode(ctx: Context, preset: PodcastPreset, requestedEpNumber: Int?) {
        val eps = RadioCommander.fetchPodcastEpisodesList(preset, maxCount = 60)
        withContext(Dispatchers.Main) {
            if (eps.isEmpty()) {
                RadioCommander.playPodcastLatest(ctx, preset, speakConfirm = false)
                speak("Włączam ${preset.name}.")
                return@withContext
            }
            val matchedEp = if (requestedEpNumber != null) {
                val numRegex = Regex("(?:#|\\b)0*${requestedEpNumber}\\b")
                eps.firstOrNull { numRegex.containsMatchIn(normalizePl(it.title)) }
                    ?: eps.getOrNull((requestedEpNumber - 1).coerceAtLeast(0))
                    ?: eps.first()
            } else {
                eps.first()
            }
            RadioCommander.playPodcastEpisode(ctx, preset, matchedEp, autoResume = true, speakConfirm = false)
            speak("Odtwarzam ${preset.name}: ${matchedEp.title}.")
        }
    }

    private fun cleanMediaQuery(norm: String): String {
        var q = " $norm "
        q = q.replace(Regex("odcinek\\s*(?:numer\\s*|nr\\s*)?\\d{1,4}"), " ")
        val stripPhrases = listOf(
            "hej joi", "halo joi", "joi", "prosze", "poprosze", "wlacz mi", "wlacz", "odpal",
            "odtworz", "uruchom", "pusc mi", "pusc", "znajdz", "wyszukaj", "szukaj",
            "posluchajmy", "chce posluchac", "najnowszy odcinek", "ostatni odcinek",
            "podcastu", "podcast", "audycje", "stacje radiowa", "stacje"
        )
        for (p in stripPhrases) {
            q = q.replace(" $p ", " ")
        }
        val trimmed = q.replace(Regex("\\s+"), " ").trim()
        // Zachowujemy „radio naukowe”, „radio 357”, „radio zet”, „radio kolor”, ale zdejmujemy samotne słowo „radio” przed nazwą własną jeśli trzeba
        return trimmed
    }

    private fun parseChoiceNumber(norm: String): Int? = when {
        norm == "1" || norm == "numer 1" || norm == "jeden" || norm == "pierwszy" -> 1
        norm == "2" || norm == "numer 2" || norm == "dwa" || norm == "drugi" -> 2
        norm == "3" || norm == "numer 3" || norm == "trzy" || norm == "trzeci" -> 3
        norm == "4" || norm == "numer 4" || norm == "cztery" || norm == "czwarty" -> 4
        norm == "5" || norm == "numer 5" || norm == "piec" || norm == "piaty" -> 5
        else -> null
    }

    private fun finishSession(resumeMusic: Boolean) {
        val c = appCtx
        clearSessionTimeout()
        if (c != null) closeBluetoothScoIfNeeded(c)
        sessionActiveFlag.set(false)
        RadioCommander.setAudioDucked(false)
        if (c != null) {
            RadioCommander.scheduleBluetoothA2dpRestoreIfNeeded(c, resumeMusic)
        }
    }

    private fun clearSessionTimeout() {
        sessionTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        sessionTimeoutRunnable = null
    }

    private fun openBluetoothScoIfNeeded(ctx: Context) {
        if (!RadioCommander.hasBluetoothHeadsetConnected(ctx) || RadioCommander.isCarUiMode(ctx)) return
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val scoDev = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (scoDev != null) am.setCommunicationDevice(scoDev)
            } else {
                @Suppress("DEPRECATION")
                am.startBluetoothSco()
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = true
            }
        }
    }

    private fun closeBluetoothScoIfNeeded(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am.clearCommunicationDevice() }
            }
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoOn) {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
            }
            if (am.mode != AudioManager.MODE_NORMAL) {
                am.mode = AudioManager.MODE_NORMAL
            }
        }
    }

    private fun playBeep(tone: Int, durationMs: Int) {
        if (RadioCommander.ttsMuted) return
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
            tg.startTone(tone, durationMs)
            mainHandler.postDelayed({ runCatching { tg.release() } }, (durationMs + 80).toLong())
        }
    }
}
