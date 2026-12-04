package pl.majsterradio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.audiofx.PresetReverb
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

object JoiAssistant {

    private const val TAG = "JoiAssistant"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val speechMutex = Mutex()
    private val uttCounter = AtomicInteger(1)
    private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    private var appCtx: Context? = null
    private var ttsEngine: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var activeRecognizer: SpeechRecognizer? = null

    @Volatile var isBusyListeningOrSpeaking: Boolean = false
        private set

    data class JoiDecision(
        val action: String,
        val target: String,
        val volume: Int,
        val reply: String
    )

    fun hasApiKey(ctx: Context): Boolean = true

    fun init(context: Context) {
        if (appCtx != null) return
        val ctx = context.applicationContext
        appCtx = ctx

        // Automatycznie czyscimy wszystkie stare foldery modeli z pamieci telefonu (~220 MB wolnego miejsca!)
        scope.launch {
            listOf("vosk_pl_model", "vosk_pl_022", "joi_piper_pl", "joi_piper_pl_v2", "joi_whisper_pl").forEach { dirName ->
                runCatching { File(ctx.filesDir, dirName).deleteRecursively() }
            }
            runCatching { File(ctx.cacheDir, "vosk_pl_temp.zip").delete() }
        }

        runCatching {
            ttsEngine = TextToSpeech(ctx) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    configureBestPolishFemaleVoice()
                } else {
                    RadioCommander.updateStatus(RadioCommander.channelTitle, "Brak systemowego syntezatora mowy.")
                }
            }
        }
    }

    private fun configureBestPolishFemaleVoice() {
        val tts = ttsEngine ?: return
        runCatching {
            tts.setLanguage(Locale("pl", "PL"))

            // Wybieramy najlepszy kobiecy polski glos neuronowy w telefonie
            val plVoices = tts.voices?.filter { v ->
                v.locale.language.equals("pl", ignoreCase = true)
            }.orEmpty()

            val bestFemale = plVoices.sortedWith(
                compareByDescending<Voice> { v ->
                    if (!v.isNetworkConnectionRequired) 1 else 0
                }.thenByDescending { v ->
                    val n = v.name.lowercase(Locale.ROOT)
                    when {
                        n.contains("oda") || n.contains("bmg") || n.contains("sfs") || n.contains("female") -> 2
                        n.contains("jmk") || n.contains("zfg") || n.contains("male") -> 0
                        else -> 1
                    }
                }.thenByDescending { v -> v.quality }
            ).firstOrNull()

            if (bestFemale != null) {
                tts.voice = bestFemale
            }

            tts.setPitch(1.05f)
            tts.setSpeechRate(0.95f)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId != null) pendingUtterances.remove(utteranceId)?.complete(true)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId != null) pendingUtterances.remove(utteranceId)?.complete(false)
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId != null) pendingUtterances.remove(utteranceId)?.complete(false)
                }
            })

            ttsReady = true
            RadioCommander.updateStatus(
                RadioCommander.channelTitle,
                "Hologram Joi K-2049 gotowy. Kliknij 🎙️ MÓW."
            )
        }
    }

    private fun setBusyState(busy: Boolean) {
        isBusyListeningOrSpeaking = busy
        RadioCommander.notifyUiState()
    }

    fun speak(text: String, withChime: Boolean = true) {
        if (RadioCommander.ttsMuted || text.isBlank()) return
        scope.launch {
            runCatching { speakBlocking(text, withChime) }
        }
    }

    suspend fun speakBlocking(rawText: String, withChime: Boolean = true) {
        if (RadioCommander.ttsMuted) return
        val clean = sanitizeForPolishSpeech(rawText)
        if (clean.isBlank()) return
        val ctx = appCtx ?: return
        val tts = ttsEngine ?: return
        if (!ttsReady) return

        speechMutex.withLock {
            setBusyState(true)
            RadioCommander.setAudioDucked(true)
            val wavFile = File(ctx.cacheDir, "joi_holo_tts.wav")
            try {
                wavFile.delete()
                val uttId = "joi_utt_${uttCounter.getAndIncrement()}"
                val deferred = CompletableDeferred<Boolean>()
                pendingUtterances.put(uttId, deferred)

                val callRes = tts.synthesizeToFile(clean, Bundle(), wavFile, uttId)
                val ok = if (callRes == TextToSpeech.SUCCESS) {
                    withTimeoutOrNull(6000L) { deferred.await() } == true
                } else {
                    pendingUtterances.remove(uttId)
                    false
                }

                val parsedWav = if (ok && wavFile.exists() && wavFile.length() > 100L) {
                    readWavFileToFloatMono(wavFile)
                } else null

                if (parsedWav != null && parsedWav.first.isNotEmpty()) {
                    playHolographicPcm(parsedWav.first, parsedWav.second, withChime)
                } else {
                    val fallbackId = "joi_direct_${uttCounter.getAndIncrement()}"
                    val fbDef = CompletableDeferred<Boolean>()
                    pendingUtterances.put(fallbackId, fbDef)
                    val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
                    if (tts.speak(clean, TextToSpeech.QUEUE_FLUSH, params, fallbackId) == TextToSpeech.SUCCESS) {
                        withTimeoutOrNull(5000L) { fbDef.await() }
                    } else {
                        pendingUtterances.remove(fallbackId)
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "TTS speak error: ${e.message}")
            } finally {
                runCatching { wavFile.delete() }
                RadioCommander.setAudioDucked(false)
                setBusyState(false)
            }
        }
    }

    // Odczytuje naglowek RIFF/WAVE wygenerowany przez synthesizeToFile i zamienia probki 16-bit PCM na FloatArray
    private fun readWavFileToFloatMono(file: File): Pair<FloatArray, Int>? {
        return try {
            val bytes = file.readBytes()
            if (bytes.size < 44) return null
            val headerTag = String(bytes, 0, 4, Charsets.US_ASCII)
            val waveTag = String(bytes, 8, 4, Charsets.US_ASCII)
            if (headerTag != "RIFF" || waveTag != "WAVE") return null

            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var offset = 12
            var channels = 1
            var sampleRate = 22050
            var bitsPerSample = 16
            var dataOffset = -1
            var dataSize = 0

            while (offset + 8 <= bytes.size) {
                val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
                val chunkSize = buf.getInt(offset + 4)
                if (chunkSize < 0) break
                val bodyPos = offset + 8

                if (chunkId == "fmt " && bodyPos + 16 <= bytes.size) {
                    channels = buf.getShort(bodyPos + 2).toInt().coerceAtLeast(1)
                    sampleRate = buf.getInt(bodyPos + 4).coerceIn(8000, 48000)
                    bitsPerSample = buf.getShort(bodyPos + 14).toInt()
                } else if (chunkId == "data") {
                    dataOffset = bodyPos
                    dataSize = chunkSize.coerceAtMost(bytes.size - bodyPos)
                    break
                }
                offset = bodyPos + chunkSize + (chunkSize and 1)
            }

            if (dataOffset < 0 || dataSize <= 4 || bitsPerSample != 16) return null

            val totalShorts = dataSize / 2
            val frameCount = totalShorts / channels
            val mono = FloatArray(frameCount)
            var pos = dataOffset

            for (f in 0 until frameCount) {
                var sum = 0f
                for (c in 0 until channels) {
                    if (pos + 1 < bytes.size) {
                        sum += buf.getShort(pos) / 32768.0f
                        pos += 2
                    }
                }
                mono.set(f, (sum / channels).coerceIn(-1f, 1f))
            }
            mono to sampleRate
        } catch (e: Throwable) {
            Log.w(TAG, "WAV parse error: ${e.message}")
            null
        }
    }

    private fun playHolographicPcm(samples: FloatArray, sampleRate: Int, withChime: Boolean) {
        val sr = sampleRate.coerceIn(8000, 48000)
        val processed = applyBladeRunnerDsp(samples, sr, withChime)
        val minBuf = AudioTrack.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return

        val reverb = runCatching {
            PresetReverb(0, track.audioSessionId).apply {
                preset = PresetReverb.PRESET_SMALLROOM
                enabled = true
            }
        }.getOrNull()

        try {
            track.play()
            var idx = 0
            val chunk = 2048
            while (idx < processed.size) {
                val end = (idx + chunk).coerceAtMost(processed.size)
                track.write(processed, idx, end - idx)
                idx = end
            }
            runCatching { track.stop() }
        } catch (e: Throwable) {
            Log.w(TAG, "AudioTrack play error: ${e.message}")
        } finally {
            runCatching { reverb?.release() }
            runCatching { track.release() }
        }
    }

    fun playWakeChimeOnly() {
        val sr = 22050
        val empty = FloatArray(100)
        playHolographicPcm(empty, sr, withChime = true)
    }

    // Procesor dzwieku K-2049: dwutonowy impuls emitera Joi + filtr 170 Hz + krystaliczna projekcja + krotkie odbicie 24 ms
    private fun applyBladeRunnerDsp(raw: FloatArray, sr: Int, withChime: Boolean): ShortArray {
        val chimeLen = if (withChime) (sr * 0.09f).toInt() else 0
        val out = ShortArray(chimeLen + raw.size)

        if (withChime) {
            for (i in 0 until chimeLen) {
                val t = i.toDouble() / sr
                val env = exp(-t * 26.0)
                val freq = if (i < chimeLen / 2) 880.0 else 1318.5
                val sig = sin(2.0 * PI * freq * t) * env * 0.22
                out.set(i, (sig * 32767.0).toInt().coerceIn(-32768, 32767).toShort())
            }
        }

        val rcHp = 1.0 / (2.0 * PI * 170.0)
        val dt = 1.0 / sr
        val alphaHp = (rcHp / (rcHp + dt)).toFloat()
        val delayLen = (sr * 0.024f).toInt().coerceAtLeast(1)
        val delayBuf = FloatArray(delayLen)
        var dIdx = 0
        var prevIn = 0f
        var prevHp = 0f

        for (i in raw.indices) {
            val x = raw.get(i).coerceIn(-1f, 1f)
            val hp = alphaHp * (prevHp + x - prevIn)
            prevIn = x
            val diff = hp - prevHp
            prevHp = hp

            val air = hp + diff * 0.34f
            val echoed = air + delayBuf.get(dIdx) * 0.15f
            delayBuf.set(dIdx, air)
            dIdx = (dIdx + 1) % delayLen

            val sampleShort = ((echoed * 1.15f).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            out.set(chimeLen + i, sampleShort)
        }
        return out
    }

    fun triggerInteractiveListen(ctx: Context, onTranscript: ((String) -> Unit)? = null) {
        if (isBusyListeningOrSpeaking) return
        val appContext = ctx.applicationContext
        scope.launch {
            setBusyState(true)
            RadioCommander.setAudioDucked(true)
            RadioCommander.updateStatus("JOI SŁUCHA", "Powiedz stację, podcast lub głośność...")
            try {
                val spoken = recognizePolishSpeechHeadless(appContext, onPartial = onTranscript)
                if (spoken.isBlank()) {
                    RadioCommander.updateStatus(RadioCommander.channelTitle, "Nie usłyszałam polecenia — kliknij 🎙️ MÓW.")
                    return@launch
                }
                onTranscript?.invoke(spoken)
                executeLocalNlu(spoken)
            } catch (e: Throwable) {
                Log.e(TAG, "Interactive listen error: ${e.message}")
            } finally {
                RadioCommander.setAudioDucked(false)
                setBusyState(false)
            }
        }
    }

    suspend fun triggerStandbyWakeSession(ctx: Context) {
        if (isBusyListeningOrSpeaking) return
        val appContext = ctx.applicationContext
        setBusyState(true)
        RadioCommander.setAudioDucked(true)
        try {
            playWakeChimeOnly()
            RadioCommander.updateStatus("CZUWANIE JOI", "Słucham polecenia...")
            val spoken = recognizePolishSpeechHeadless(appContext, onPartial = null)
            if (spoken.length >= 2) {
                val norm = normalizePl(spoken)
                val wakes = listOf("joi", "dzoj", "joy", "majster", "majstrze", "wlacz", "pusc", "glosn", "ciszej", "pauza", "stop", "nastepn")
                if (wakes.any { norm.contains(it) } || Catalog.radios.any { r -> r.keywords.any { norm.contains(it) } } || Catalog.podcasts.any { p -> p.keywords.any { norm.contains(it) } }) {
                    executeLocalNlu(spoken)
                }
            }
        } catch (_: Throwable) {
        } finally {
            RadioCommander.setAudioDucked(false)
            setBusyState(false)
        }
    }

    // Zachowane dla zgodnosci sygnatur
    suspend fun handleStandbyBurstPcm(ctx: Context, pcm: ShortArray) {
        triggerStandbyWakeSession(ctx)
    }

    private suspend fun recognizePolishSpeechHeadless(
        ctx: Context,
        onPartial: ((String) -> Unit)?
    ): String {
        val resultDef = CompletableDeferred<String>()

        withContext(Dispatchers.Main) {
            runCatching {
                activeRecognizer?.destroy()
                activeRecognizer = null

                if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                    resultDef.complete("")
                    return@runCatching
                }

                val sr = SpeechRecognizer.createSpeechRecognizer(ctx)
                activeRecognizer = sr

                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        if (!resultDef.isCompleted) resultDef.complete("")
                    }

                    override fun onResults(results: Bundle?) {
                        val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val best = list?.firstOrNull()?.trim().orEmpty()
                        if (!resultDef.isCompleted) resultDef.complete(best)
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val part = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (part.isNotBlank()) onPartial?.invoke(part)
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val recIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                }
                sr.startListening(recIntent)
            }.onFailure {
                if (!resultDef.isCompleted) resultDef.complete("")
            }
        }

        val recognized = withTimeoutOrNull(6500L) { resultDef.await() }.orEmpty()

        withContext(Dispatchers.Main) {
            runCatching {
                activeRecognizer?.cancel()
                activeRecognizer?.destroy()
                activeRecognizer = null
            }
        }
        return recognized
    }

    fun handleTypedCommand(ctx: Context, text: String) {
        val clean = text.trim()
        if (clean.isBlank() || isBusyListeningOrSpeaking) return
        scope.launch {
            setBusyState(true)
            try {
                executeLocalNlu(clean)
            } catch (e: Throwable) {
                Log.e(TAG, "Typed command error: ${e.message}")
            } finally {
                setBusyState(false)
            }
        }
    }

    private suspend fun executeLocalNlu(userText: String) {
        val decision = analyzePolishIntentOffline(userText)
        RadioCommander.applyJoiDecision(decision)
        if (decision.reply.isNotBlank()) {
            RadioCommander.updateStatus(RadioCommander.channelTitle, "Joi: ${decision.reply}")
            delay(150L)
            speakBlocking(decision.reply, withChime = true)
        }
    }

    private fun analyzePolishIntentOffline(rawText: String): JoiDecision {
        val rawNorm = normalizePl(rawText)
        val cmd = listOf("hej joi", "halo joi", "joi", "dzoj", "joy", "majster", "majstrze", "prosze")
            .fold(rawNorm) { acc, w -> acc.replace(w, " ") }
            .replace(Regex("\\s+"), " ")
            .trim()

        extractPolishVolumePercent(rawText, cmd)?.let { pct ->
            return JoiDecision(
                action = "volume_set",
                target = "",
                volume = pct,
                reply = "Ustawiam wzmocnienie Spinnera na ${numberToPolishWords(pct)} procent."
            )
        }

        if (cmd.contains("glosniej") || cmd.contains("podglos") || cmd.contains("mocniej") || cmd.contains("daj czadu")) {
            val targetPct = ((RadioCommander.userGain * 100f).roundToInt() + 20).coerceAtMost(100)
            return JoiDecision("volume_up", "", targetPct, "Podnoszę moc sygnału do ${numberToPolishWords(targetPct)} procent.")
        }
        if (cmd.contains("ciszej") || cmd.contains("scisz") || cmd.contains("przycisz") || cmd.contains("delikatniej")) {
            val targetPct = ((RadioCommander.userGain * 100f).roundToInt() - 20).coerceAtLeast(10)
            return JoiDecision("volume_down", "", targetPct, "Ściszam kanał do ${numberToPolishWords(targetPct)} procent.")
        }

        if (cmd.contains("pauza") || cmd.contains("zatrzymaj") || cmd == "stop" || cmd.contains("wylacz granie") || cmd.contains("cisza")) {
            return JoiDecision("pause", "", -1, "Wstrzymuję transmisję. Czekam na Twój znak.")
        }
        if (cmd == "graj" || cmd.contains("wznow") || cmd == "start" || cmd.contains("kontynuuj") || cmd.contains("jedziemy")) {
            return JoiDecision("resume", "", -1, "Wznawiam odbiór na częstotliwości Spinnera.")
        }
        if (cmd.contains("przewin") || cmd.contains("do przodu") || cmd.contains("pomin")) {
            return JoiDecision("seek_forward", "", -1, "Przeskakuję o minutę do przodu.")
        }
        if (cmd.contains("cofnij") || cmd.contains("do tylu") || cmd.contains("powtorz")) {
            return JoiDecision("seek_backward", "", -1, "Cofam nagranie o trzydzieści sekund.")
        }

        if ((cmd.contains("nastepn") || cmd.contains("kolejn") || cmd.contains("inny")) && cmd.contains("podcast")) {
            return JoiDecision("next_podcast", "", -1, "Przełączam na kolejny kanał w archiwum Wallace.")
        }
        if (cmd.contains("nastepn") || cmd.contains("kolejn") || cmd.contains("zmien stacje") || cmd.contains("zmien kanal")) {
            return JoiDecision("next_station", "", -1, "Przeszukuję pasmo na następną stację.")
        }
        if (cmd.contains("poprzedn") || cmd.contains("wroc do stacji")) {
            return JoiDecision("prev_station", "", -1, "Wracam na poprzednią częstotliwość.")
        }

        val topicPodcastMap = listOf(
            listOf("astro", "kosmos", "gwiazd", "wszechswiat", "czarn") to "Astrofaza",
            listOf("radio naukowe", "glowack") to "Radio Naukowe",
            listOf("rozek", "to lubie") to "Nauka. To Lubię",
            listOf("zagraniczn", "okraszewsk", "ze swiata") to "Dział Zagraniczny",
            listOf("gorczyk", "przemek") to "Przemek Górczyk",
            listOf("szewko", "wschod", "geopolityk") to "Szewko • Na Wschód",
            listOf("cejrowsk", "dziki zachod") to "Wojciech Cejrowski",
            listOf("wozniak", "sce", "energi") to "SCE TV • Woźniak",
            listOf("majcher", "cyprian") to "Cyprian Majcher"
        )
        for ((keys, podName) in topicPodcastMap) {
            if (keys.any { cmd.contains(it) }) {
                return JoiDecision("play_podcast", podName, -1, "Łączę z terminalem Wallace. Uruchamiam $podName.")
            }
        }
        Catalog.podcasts.firstOrNull { p -> p.keywords.any { cmd.contains(it) } }?.let { pod ->
            return JoiDecision("play_podcast", pod.name, -1, "Pobieram najnowszy odcinek kanału ${pod.name}.")
        }

        Catalog.radios.firstOrNull { r -> r.keywords.any { cmd.contains(it) } }?.let { rad ->
            return JoiDecision("play_station", rad.name, -1, "Dostrajam odbiornik do stacji ${rad.name}.")
        }
        val extraPolishRadios = listOf(
            "rmf maxx" to "RMF MAXX",
            "rmf classic" to "RMF Classic",
            "rmf" to "RMF FM",
            "antyradio" to "Antyradio",
            "anty radio" to "Antyradio",
            "357" to "Radio 357",
            "trzysta piecdziesiat" to "Radio 357",
            "nowy swiat" to "Radio Nowy Świat",
            "tok fm" to "TOK FM",
            "jedynk" to "Polskie Radio Jedynka",
            "trojk" to "Polskie Radio Trójka",
            "rock radio" to "Rock Radio",
            "chilli" to "Chillizet",
            "kampus" to "Radio Kampus"
        )
        for ((kw, stationName) in extraPolishRadios) {
            if (cmd.contains(kw)) {
                return JoiDecision("play_station", stationName, -1, "Szukam w eterze nadajnika $stationName.")
            }
        }

        if (cmd.contains("podcast")) {
            val q = cmd.replace("wlacz", "").replace("pusc", "").replace("odtworz", "")
                .replace("podcast", "").trim()
            if (q.length >= 3) {
                return JoiDecision("play_podcast", q, -1, "Przeszukuję katalog podcastów dla hasła $q.")
            }
        }
        if (cmd.startsWith("wlacz ") || cmd.startsWith("pusc ") || cmd.startsWith("nastaw ")) {
            val q = cmd.replaceFirst(Regex("^(wlacz|pusc|nastaw)\\s+(radio|stacje)?\\s*"), "").trim()
            if (q.length >= 3) {
                return JoiDecision("play_station", q, -1, "Skanuję częstotliwości online dla stacji $q.")
            }
        }

        if (cmd.contains("godzin") || cmd.contains("ktora jest") || cmd.contains("jaki czas")) {
            val cal = Calendar.getInstance()
            val h = cal.get(Calendar.HOUR_OF_DAY)
            val m = cal.get(Calendar.MINUTE)
            val mood = if (h >= 21 || h < 5) "Nocna zmiana trwa spokojnie." else "Wszystkie systemy pokładowe w normie."
            val minWords = if (m == 0) "równo" else numberToPolishWords(m)
            return JoiDecision("chat", "", -1, "Jest godzina ${numberToPolishWords(h)} $minWords. $mood")
        }

        if (cmd.contains("co gra") || cmd.contains("co teraz") || cmd.contains("jaka stacja") || cmd.contains("czego slucham")) {
            return JoiDecision("chat", "", -1, "Aktualnie odbieramy kanał ${RadioCommander.channelTitle}.")
        }

        if (cmd.contains("kim jestes") || cmd.contains("przedstaw sie")) {
            return JoiDecision(
                "chat", "", -1,
                "Jestem Joi, Twoją holograficzną asystentką pokładową. Wszystkie systemy działają stabilnie."
            )
        }

        if (cmd.contains("dziek") || cmd.contains("super") || cmd.contains("brawo")) {
            return JoiDecision("chat", "", -1, "Cała przyjemność po mojej stronie. Zawsze jestem na nasłuchu.")
        }

        val bladeRunnerReplies = listOf(
            "Słyszę Cię wyraźnie. Powiedz nazwę stacji, podcastu albo poziom głośności.",
            "Systemy Spinnera czekają na rozkaz. Co mam dla Ciebie włączyć?",
            "Jestem tuż obok. Możesz poprosić o zmianę stacji, podcast o kosmosie albo ściszenie muzyki."
        )
        return JoiDecision("chat", "", -1, bladeRunnerReplies.get(Random.nextInt(bladeRunnerReplies.size)))
    }

    private fun extractPolishVolumePercent(rawText: String, normCmd: String): Int? {
        Regex("(\\d{1,3})\\s*(procent|%)?").find(rawText.lowercase(Locale.ROOT))?.let { m ->
            val n = m.groupValues.elementAtOrNull(1)?.toIntOrNull()
            if (n != null && n in 5..100 && (normCmd.contains("glosn") || normCmd.contains("wzmocn") || normCmd.contains("procent") || rawText.contains("%") || normCmd.startsWith("na ") || normCmd.startsWith("daj "))) {
                return n
            }
        }
        if (normCmd.contains("maks") || normCmd.contains("pelna moc") || normCmd.contains("sto procent")) return 100
        if (normCmd.contains("polow") || normCmd.contains("piecdziesiat")) return 50
        if (normCmd.contains("dziesiec procent") || normCmd.contains("minimum")) return 10
        if (normCmd.contains("dwadziescia")) return 20
        if (normCmd.contains("trzydziesci")) return 30
        if (normCmd.contains("czterdziesci")) return 40
        if (normCmd.contains("szescdziesiat")) return 60
        if (normCmd.contains("siedemdziesiat")) return 70
        if (normCmd.contains("osiemdziesiat")) return 80
        if (normCmd.contains("dziewiecdziesiat")) return 90
        return null
    }

    private fun numberToPolishWords(n: Int): String {
        val units = listOf("zero", "jeden", "dwa", "trzy", "cztery", "pięć", "sześć", "siedem", "osiem", "dziewięć")
        val teens = listOf("dziesięć", "jedenaście", "dwanaście", "trzynaście", "czternaście", "piętnaście", "szesnaście", "siedemnaście", "osiemnaście", "dziewiętnaście")
        val tens = listOf("", "dziesięć", "dwadzieścia", "trzydzieści", "czterdzieści", "pięćdziesiąt", "sześćdziesiąt", "siedemdziesiąt", "osiemdziesiąt", "dziewięćdziesiąt")
        return when {
            n == 100 -> "sto"
            n in 0..9 -> units.get(n)
            n in 10..19 -> teens.get(n - 10)
            n in 20..99 -> {
                val t = tens.get(n / 10)
                val u = n % 10
                if (u == 0) t else "$t ${units.get(u)}"
            }
            else -> n.toString()
        }
    }

    fun normalizePl(text: String): String = text.lowercase(Locale("pl", "PL"))
        .replace('ą', 'a').replace('ć', 'c').replace('ę', 'e')
        .replace('ł', 'l').replace('ń', 'n').replace('ó', 'o')
        .replace('ś', 's').replace('ź', 'z').replace('ż', 'z')
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun sanitizeForPolishSpeech(text: String): String {
        return text
            .replace("RMF FM", "er em ef ef em", ignoreCase = true)
            .replace("RMF", "er em ef", ignoreCase = true)
            .replace("VOX FM", "woks ef em", ignoreCase = true)
            .replace("Radio ZET", "radio zet", ignoreCase = true)
            .replace("357", "trzysta pięćdziesiąt siedem")
            .replace("K-2049", "ka dwa tysiące czterdzieści dziewięć", ignoreCase = true)
            .replace("%", " procent")
            .replace("•", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
