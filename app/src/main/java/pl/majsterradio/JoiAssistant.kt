package pl.majsterradio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

object JoiAssistant {

    private const val TAG = "JoiAssistant"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val speechMutex = Mutex()
    private val uttCounter = AtomicInteger(1)
    private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val diacriticsRegex = Regex("\\p{InCombiningDiacriticalMarks}+")

    private var appCtx: Context? = null
    private var ttsEngine: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var activeRecognizer: SpeechRecognizer? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var abortSpeechFlag = false

    @Volatile var isBusyListeningOrSpeaking: Boolean = false
        private set

    data class JoiDecision(
        val action: String,
        val target: String,
        val volume: Int,
        val reply: String
    )

    fun hasApiKey(ctx: Context): Boolean = true

    fun canMakeSound(ctx: Context? = appCtx): Boolean {
        if (RadioCommander.ttsMuted) return false
        val c = ctx ?: return false
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            if (am.ringerMode == AudioManager.RINGER_MODE_SILENT) return false
            if (am.isStreamMute(AudioManager.STREAM_MUSIC)) return false
            val musicVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            musicVol > 0
        } catch (_: Throwable) {
            !RadioCommander.ttsMuted
        }
    }

    fun stopSpeakingNow() {
        abortSpeechFlag = true
        runCatching { ttsEngine?.stop() }
        runCatching {
            activeTrack?.pause()
            activeTrack?.flush()
            activeTrack?.stop()
        }
        pendingUtterances.values.forEach { it.complete(false) }
        pendingUtterances.clear()
        RadioCommander.setAudioDucked(false)
        setBusyState(false)
    }

    fun init(context: Context) {
        if (appCtx != null) return
        val ctx = context.applicationContext
        appCtx = ctx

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
                }
            }
        }
    }

    private fun configureBestPolishFemaleVoice() {
        val tts = ttsEngine ?: return
        runCatching {
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            tts.setLanguage(Locale("pl", "PL"))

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
                "Terminal K-2049 gotowy. Wydaj polecenie głosowe np. „Włącz Radio 357”."
            )
        }
    }

    private fun setBusyState(busy: Boolean) {
        isBusyListeningOrSpeaking = busy
        RadioCommander.notifyUiState()
    }

    fun speak(text: String, withChime: Boolean = true) {
        if (!canMakeSound() || text.isBlank()) return
        scope.launch {
            runCatching { speakBlocking(text, withChime) }
        }
    }

    suspend fun speakBlocking(rawText: String, withChime: Boolean = true) {
        val ctx = appCtx ?: return
        if (!canMakeSound(ctx)) return
        val clean = sanitizeForPolishSpeech(rawText)
        if (clean.isBlank()) return
        val tts = ttsEngine ?: return
        if (!ttsReady) return

        speechMutex.withLock {
            if (!canMakeSound(ctx)) return@withLock
            abortSpeechFlag = false
            setBusyState(true)
            RadioCommander.setAudioDucked(true)
            val wavFile = File(ctx.cacheDir, "joi_holo_tts.wav")
            try {
                wavFile.delete()
                val uttId = "joi_utt_${uttCounter.getAndIncrement()}"
                val deferred = CompletableDeferred<Boolean>()
                pendingUtterances[uttId] = deferred

                val callRes = tts.synthesizeToFile(clean, Bundle(), wavFile, uttId)
                val ok = if (callRes == TextToSpeech.SUCCESS) {
                    withTimeoutOrNull(6000L) { deferred.await() } == true
                } else {
                    pendingUtterances.remove(uttId)
                    false
                }

                if (abortSpeechFlag || !canMakeSound(ctx)) return@withLock

                val parsedWav = if (ok && wavFile.exists() && wavFile.length() > 100L) {
                    readWavFileToFloatMono(wavFile)
                } else null

                if (parsedWav != null && parsedWav.first.isNotEmpty()) {
                    playHolographicPcm(parsedWav.first, parsedWav.second, withChime)
                } else if (!abortSpeechFlag && canMakeSound(ctx)) {
                    val fallbackId = "joi_direct_${uttCounter.getAndIncrement()}"
                    val fbDef = CompletableDeferred<Boolean>()
                    pendingUtterances[fallbackId] = fbDef
                    val vol = RadioCommander.userGain.coerceIn(0.1f, 1.0f)
                    val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, vol) }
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
                mono[f] = (sum / channels).coerceIn(-1f, 1f)
            }
            mono to sampleRate
        } catch (e: Throwable) {
            Log.w(TAG, "WAV parse error: ${e.message}")
            null
        }
    }

    private fun playHolographicPcm(samples: FloatArray, sampleRate: Int, withChime: Boolean) {
        if (!canMakeSound()) return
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

        activeTrack = track
        runCatching { track.setVolume(RadioCommander.userGain.coerceIn(0.08f, 1.0f)) }

        val reverb = runCatching {
            PresetReverb(0, track.audioSessionId).apply {
                preset = PresetReverb.PRESET_SMALLROOM
                enabled = true
            }
        }.getOrNull()

        try {
            track.play()
            var idx = 0
            val chunk = 1024
            while (idx < processed.size && !abortSpeechFlag && canMakeSound()) {
                val end = (idx + chunk).coerceAtMost(processed.size)
                track.write(processed, idx, end - idx)
                idx = end
            }
            runCatching { track.stop() }
        } catch (e: Throwable) {
            Log.w(TAG, "AudioTrack play error: ${e.message}")
        } finally {
            activeTrack = null
            runCatching { reverb?.release() }
            runCatching { track.release() }
        }
    }

    fun playWakeChimeOnly() {
        if (!canMakeSound()) return
        val sr = 22050
        val empty = FloatArray(100)
        playHolographicPcm(empty, sr, withChime = true)
    }

    private fun applyBladeRunnerDsp(raw: FloatArray, sr: Int, withChime: Boolean): ShortArray {
        val chimeLen = if (withChime) (sr * 0.09f).toInt() else 0
        val out = ShortArray(chimeLen + raw.size)

        if (withChime) {
            for (i in 0 until chimeLen) {
                val t = i.toDouble() / sr
                val env = exp(-t * 26.0)
                val freq = if (i < chimeLen / 2) 880.0 else 1318.5
                val sig = sin(2.0 * PI * freq * t) * env * 0.22
                out[i] = (sig * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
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
            val x = raw[i].coerceIn(-1f, 1f)
            val hp = alphaHp * (prevHp + x - prevIn)
            prevIn = x
            val diff = hp - prevHp
            prevHp = hp

            val air = hp + diff * 0.34f
            val echoed = air + delayBuf[dIdx] * 0.15f
            delayBuf[dIdx] = air
            dIdx = (dIdx + 1) % delayLen

            val sampleShort = ((echoed * 1.15f).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            out[chimeLen + i] = sampleShort
        }
        return out
    }

    fun triggerInteractiveListen(ctx: Context, onTranscript: ((String) -> Unit)? = null) {
        if (isBusyListeningOrSpeaking) return
        val appContext = ctx.applicationContext
        scope.launch {
            setBusyState(true)
            RadioCommander.setAudioDucked(true)
            RadioCommander.updateStatus("JOI SŁUCHA", "Powiedz komendę, np. „Cofnij o 15 sekund” lub „Następny”...")
            try {
                val spoken = recognizePolishSpeechHeadless(appContext, onPartial = onTranscript)
                if (spoken.isBlank()) {
                    RadioCommander.updateStatus(RadioCommander.channelTitle, "Nie usłyszałam polecenia — kliknij 🎙️ MÓW.")
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    onTranscript?.invoke(spoken)
                }
                executeLocalNlu(spoken, allowVoiceReply = true)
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
                val wakes = listOf(
                    "joi", "dzoj", "joy", "majster", "majstrze",
                    "wlacz", "pusc", "odtworz", "zagraj",
                    "glosn", "ciszej", "scisz", "podglos",
                    "pauza", "stop", "zatrzymaj", "wstrzymaj", "wznow", "kontynuuj",
                    "nastepn", "kolejn", "poprzedn", "dalej", "wstecz",
                    "cofnij", "przewin", "przodu", "tylu", "sekund", "minut"
                )
                if (
                    wakes.any { norm.contains(it) } ||
                    Catalog.radios.any { r -> r.keywords.any { norm.contains(it) } } ||
                    Catalog.podcasts.any { p -> p.keywords.any { norm.contains(it) } }
                ) {
                    executeLocalNlu(spoken, allowVoiceReply = true)
                }
            }
        } catch (_: Throwable) {
        } finally {
            RadioCommander.setAudioDucked(false)
            setBusyState(false)
        }
    }

    suspend fun handleStandbyBurstPcm(ctx: Context, pcm: ShortArray) {
        triggerStandbyWakeSession(ctx)
    }

    private suspend fun recognizePolishSpeechHeadless(
        ctx: Context,
        onPartial: ((String) -> Unit)?
    ): String {
        val resultDef = CompletableDeferred<String>()
        val retriedStandardMode = AtomicBoolean(false)
        val receivedAnySpeech = AtomicBoolean(false)

        fun createSpeechIntent(preferOffline: Boolean): Intent {
            return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pl-PL")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1400L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
            }
        }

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
                    override fun onBeginningOfSpeech() {
                        receivedAnySpeech.set(true)
                    }
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        // Kody 12/13 oznaczaja brak pobranego pakietu offline PL na telefonie — fallback do standardowego rozpoznawania
                        val offlinePackMissing = (error == 12 || error == 13 || error == SpeechRecognizer.ERROR_CLIENT)
                        if (offlinePackMissing && !receivedAnySpeech.get() && retriedStandardMode.compareAndSet(false, true)) {
                            val restarted = runCatching {
                                sr.startListening(createSpeechIntent(preferOffline = false))
                                true
                            }.getOrDefault(false)
                            if (restarted) return
                        }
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
                        if (part.isNotBlank()) {
                            receivedAnySpeech.set(true)
                            onPartial?.invoke(part)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                sr.startListening(createSpeechIntent(preferOffline = true))
            }.onFailure {
                if (!resultDef.isCompleted) resultDef.complete("")
            }
        }

        val spoken = withTimeoutOrNull(9500L) { resultDef.await() }.orEmpty()

        withContext(Dispatchers.Main) {
            runCatching {
                activeRecognizer?.stopListening()
                activeRecognizer?.cancel()
                activeRecognizer?.destroy()
                activeRecognizer = null
            }
        }
        return spoken
    }

    fun handleTypedCommand(ctx: Context, rawText: String, allowVoiceReply: Boolean = true) {
        init(ctx)
        if (rawText.isBlank()) return
        scope.launch {
            executeLocalNlu(rawText, allowVoiceReply = allowVoiceReply)
        }
    }

    private suspend fun executeLocalNlu(spoken: String, allowVoiceReply: Boolean) {
        val decision = analyzePolishIntentOffline(spoken)
        RadioCommander.applyJoiDecision(decision)
        if (allowVoiceReply && decision.reply.isNotBlank() && decision.action != "mute") {
            speakBlocking(decision.reply, withChime = false)
        }
    }

    fun analyzePolishIntentOffline(rawText: String): JoiDecision {
        val cleanedRaw = stripWakeWords(rawText)
        val norm = normalizePl(cleanedRaw)
        if (norm.isBlank()) {
            return JoiDecision("resume", "", -1, "Wznawiam odtwarzanie")
        }

        // 1. Wyciszanie / odblokowanie glosu asystentki Joi
        if (norm.contains("wycisz glos") || norm.contains("zamknij sie") || norm.contains("badz cicho") || norm == "wycisz") {
            return JoiDecision("mute", "", -1, "")
        }
        if (norm.contains("wlacz glos") || norm.contains("odcisz")) {
            return JoiDecision("unmute", "", -1, "Głos aktywny")
        }

        // 2. Zatrzymywanie / Pauza
        if (
            norm == "stop" || norm == "pauza" || norm == "zatrzymaj" || norm == "wstrzymaj" ||
            norm.startsWith("zatrzymaj ") || norm.startsWith("wstrzymaj ") ||
            norm.contains("zrob pauze") || norm.contains("zatrzymaj odtwarzanie") ||
            norm.contains("wylacz radio") || norm.contains("wylacz muzyke") || norm.contains("wylacz granie")
        ) {
            return JoiDecision("pause", "", -1, "Zatrzymano")
        }

        // 3. Od poczatku odcinka
        if (norm.contains("od poczatku") || norm.contains("od nowa") || norm == "restart") {
            return JoiDecision("seek_start", "", -1, "Od początku odcinka")
        }

        // 4. Wznawianie odtwarzania (gdy nie podano nazwy stacji/podcastu)
        if (
            norm == "wznow" || norm == "kontynuuj" || norm == "graj" || norm == "odtwarzaj" || norm == "start" ||
            norm == "wznow odtwarzanie" || norm == "graj dalej"
        ) {
            return JoiDecision("resume", "", -1, "Wznawiam")
        }

        // 5. Cofanie i przewijanie o zadana liczbe sekund / minut (cyframi lub slownie)
        val isBackward = norm.contains("cofnij") || norm.contains("do tylu") || norm.contains("w tyl") ||
            (norm.contains("wstecz") && hasTimeIndicator(norm))
        val isForward = norm.contains("przewin") || norm.contains("do przodu") || norm.contains("w przod") ||
            norm.contains("przeskocz") || (norm.contains("dalej o ") && hasTimeIndicator(norm))

        if (isBackward || (isForward && norm.contains("do tylu"))) {
            val sec = parsePolishDurationSeconds(norm, defaultSeconds = 15L).coerceIn(1L, 7200L)
            val ms = sec * 1000L
            return JoiDecision("seek_backward", ms.toString(), -1, "Cofam o ${formatSpeechDuration(sec)}")
        }

        if (isForward) {
            val sec = parsePolishDurationSeconds(norm, defaultSeconds = 30L).coerceIn(1L, 7200L)
            val ms = sec * 1000L
            return JoiDecision("seek_forward", ms.toString(), -1, "Przewijam o ${formatSpeechDuration(sec)}")
        }

        // 6. Glosnosc (konkretny procent lub glosniej/ciszej)
        if (norm.contains("glosnosc") || norm.contains("ustaw glos") || norm.contains("procent") || norm.endsWith("%")) {
            val pct = extractFirstNumber(norm)
            if (pct != null && pct in 1..100) {
                return JoiDecision("volume_set", "", pct.coerceIn(5, 100), "Głośność $pct procent")
            }
        }
        if (norm.contains("glosniej") || norm.contains("podglos") || norm.contains("zwieksz glosnosc") || norm == "wiecej glosu") {
            return JoiDecision("volume_up", "", -1, "Głośniej")
        }
        if (norm.contains("ciszej") || norm.contains("scisz") || norm.contains("zmniejsz glosnosc") || norm.contains("przycisz")) {
            return JoiDecision("volume_down", "", -1, "Ciszej")
        }

        // 7. Przelaczanie: nastepny / poprzedni (stacja, podcast, odcinek lub kontekstowo)
        val asksNext = norm == "nastepny" || norm == "nastepna" || norm == "nastepne" ||
            norm == "kolejny" || norm == "kolejna" || norm == "dalej" || norm == "zmien" ||
            norm.startsWith("nastepn") || norm.startsWith("kolejn") || norm.contains("zmien stacje")
        if (asksNext) {
            return when {
                norm.contains("podcast") || norm.contains("kanal") ->
                    JoiDecision("next_podcast", "", -1, "Następny podcast")
                norm.contains("odcinek") || norm.contains("epizod") ->
                    JoiDecision("next_episode", "", -1, "Następny odcinek")
                norm.contains("stacj") || norm.contains("radio") ->
                    JoiDecision("next_station", "", -1, "Następna stacja")
                else ->
                    JoiDecision("next", "", -1, "Przełączam dalej")
            }
        }

        val asksPrev = norm == "poprzedni" || norm == "poprzednia" || norm == "poprzednie" ||
            norm == "wstecz" || norm == "wroc" || norm.startsWith("poprzedn")
        if (asksPrev) {
            return when {
                norm.contains("podcast") || norm.contains("kanal") ->
                    JoiDecision("prev_podcast", "", -1, "Poprzedni podcast")
                norm.contains("odcinek") || norm.contains("epizod") ->
                    JoiDecision("prev_episode", "", -1, "Poprzedni odcinek")
                norm.contains("stacj") || norm.contains("radio") ->
                    JoiDecision("prev_station", "", -1, "Poprzednia stacja")
                else ->
                    JoiDecision("prev", "", -1, "Cofam pozycję")
            }
        }

        // 8. Dopasowanie konkretnego podcastu z katalogu
        val matchedPodcast = Catalog.podcasts.firstOrNull { p ->
            val pNorm = normalizePl(p.name)
            norm.contains(pNorm) || p.keywords.any { kw -> norm.contains(normalizePl(kw)) }
        }
        if (matchedPodcast != null) {
            return JoiDecision("play_podcast", matchedPodcast.name, -1, "Włączam podcast ${matchedPodcast.name}")
        }

        // 9. Dopasowanie konkretnej stacji radiowej z katalogu
        val matchedRadio = Catalog.radios.firstOrNull { r ->
            val rNorm = normalizePl(r.name)
            norm.contains(rNorm) || r.keywords.any { kw -> norm.contains(normalizePl(kw)) }
        }
        if (matchedRadio != null) {
            return JoiDecision("play_station", matchedRadio.name, -1, "Włączam ${matchedRadio.name}")
        }

        // 10. Otwarte wyszukiwanie podcastu lub stacji online
        val strippedQuery = stripActionVerbs(cleanedRaw)
        if (norm.contains("podcast") || norm.contains("odcinek")) {
            val podTarget = strippedQuery
                .replace(Regex("(?i)\\b(podcast|odcinek|kanał|kanal)\\b"), "")
                .trim()
                .ifBlank { "Astrofaza" }
            return JoiDecision("play_podcast", podTarget, -1, "Szukam podcastu $podTarget")
        }

        val stationTarget = strippedQuery.trim()
        return if (stationTarget.isNotBlank()) {
            JoiDecision("play_station", stationTarget, -1, "Szukam stacji $stationTarget")
        } else {
            JoiDecision("play_station", Catalog.radios.first().name, -1, "Włączam ${Catalog.radios.first().name}")
        }
    }

    private fun hasTimeIndicator(norm: String): Boolean {
        return norm.contains("sek") || norm.contains("min") || norm.contains("pol ") ||
            norm.contains("poltorej") || Regex("\\d+").containsMatchIn(norm)
    }

    // Rozpoznaje np. "o 15 sekund", "pietnascie sekund", "2 minuty i 30 sekund", "pol minuty", "poltorej minuty", "minute"
    private fun parsePolishDurationSeconds(norm: String, defaultSeconds: Long): Long {
        if (norm.contains("poltorej minuty") || norm.contains("poltora minuty")) return 90L
        if (norm.contains("pol minuty")) return 30L
        if (norm.contains("kwadrans")) return 900L

        var totalSeconds = 0L
        var foundAny = false

        val minDigitMatch = Regex("(\\d+)\\s*(?:minut[aey]?|min\\b)").find(norm)
        if (minDigitMatch != null) {
            totalSeconds += (minDigitMatch.groupValues[1].toLongOrNull() ?: 0L) * 60L
            foundAny = true
        }

        val secDigitMatch = Regex("(\\d+)\\s*(?:sekund[aey]?|sek\\b|s\\b)").find(norm)
        if (secDigitMatch != null) {
            totalSeconds += (secDigitMatch.groupValues[1].toLongOrNull() ?: 0L)
            foundAny = true
        }

        if (foundAny && totalSeconds > 0L) return totalSeconds

        val bareDigit = Regex("(\\d+)").find(norm)?.groupValues?.get(1)?.toLongOrNull()
        if (bareDigit != null && bareDigit > 0L) {
            return if (norm.contains("min")) bareDigit * 60L else bareDigit
        }

        val tokens = norm.split(Regex("\\s+")).filter { it.isNotBlank() }
        var accNumber = 0L
        var hasSpokenNum = false

        for (tok in tokens) {
            val v = polishWordToNumber(tok)
            if (v != null) {
                accNumber += v
                hasSpokenNum = true
            } else if (tok.startsWith("minut") || tok == "min") {
                val mins = if (hasSpokenNum && accNumber > 0L) accNumber else 1L
                totalSeconds += mins * 60L
                accNumber = 0L
                hasSpokenNum = false
                foundAny = true
            } else if (tok.startsWith("sekund") || tok == "sek") {
                val secs = if (hasSpokenNum && accNumber > 0L) accNumber else 15L
                totalSeconds += secs
                accNumber = 0L
                hasSpokenNum = false
                foundAny = true
            }
        }

        if (hasSpokenNum && accNumber > 0L) {
            totalSeconds += if (norm.contains("min")) accNumber * 60L else accNumber
            foundAny = true
        }

        return if (foundAny && totalSeconds > 0L) totalSeconds else defaultSeconds
    }

    private fun extractFirstNumber(norm: String): Int? {
        Regex("(\\d{1,3})").find(norm)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        var sum = 0
        var any = false
        for (tok in norm.split(Regex("\\s+"))) {
            val v = polishWordToNumber(tok)
            if (v != null) {
                sum += v.toInt()
                any = true
            }
        }
        return if (any) sum else null
    }

    private fun polishWordToNumber(token: String): Long? = when (token) {
        "jeden", "jedna", "jedno" -> 1L
        "dwa", "dwie" -> 2L
        "trzy" -> 3L
        "cztery" -> 4L
        "piec" -> 5L
        "szesc" -> 6L
        "siedem" -> 7L
        "osiem" -> 8L
        "dziewiec" -> 9L
        "dziesiec" -> 10L
        "jedenascie" -> 11L
        "dwanascie" -> 12L
        "trzynascie" -> 13L
        "czternascie" -> 14L
        "pietnascie" -> 15L
        "szesnascie" -> 16L
        "siedemnascie" -> 17L
        "osiemnascie" -> 18L
        "dziewietnascie" -> 19L
        "dwadziescia" -> 20L
        "trzydziesci" -> 30L
        "czterdziesci" -> 40L
        "piecdziesiat" -> 50L
        "szescdziesiat" -> 60L
        "siedemdziesiat" -> 70L
        "osiemdziesiat" -> 80L
        "dziewiecdziesiat" -> 90L
        "sto" -> 100L
        else -> null
    }

    private fun formatSpeechDuration(sec: Long): String {
        return if (sec >= 60L && sec % 60L == 0L) {
            val m = sec / 60L
            when {
                m == 1L -> "jedną minutę"
                m in 2L..4L -> "$m minuty"
                else -> "$m minut"
            }
        } else {
            "$sec sekund"
        }
    }

    private fun stripWakeWords(raw: String): String {
        return raw.trim()
            .replace(Regex("(?i)^\\s*(hej|halo|ej|ok|okej)?\\s*(joi|dżoj|dzoj|joy|majster|majstrze)[,\\s:.-]*"), "")
            .trim()
    }

    private fun stripActionVerbs(raw: String): String {
        return raw.trim()
            .replace(Regex("(?i)^\\s*(włącz|wlacz|puść|pusc|odtwórz|odtworz|zagraj|nastaw|ustaw|szukaj|znajdź|znajdz)\\s+(mi\\s+)?"), "")
            .trim()
    }

    fun normalizePl(input: String?): String {
        if (input.isNullOrBlank()) return ""
        val lower = input.lowercase(Locale.forLanguageTag("pl-PL"))
        val sb = StringBuilder(lower.length)
        for (ch in lower) {
            when (ch) {
                'ą' -> sb.append('a')
                'ć' -> sb.append('c')
                'ę' -> sb.append('e')
                'ł' -> sb.append('l')
                'ń' -> sb.append('n')
                'ó' -> sb.append('o')
                'ś' -> sb.append('s')
                'ź', 'ż' -> sb.append('z')
                else -> sb.append(ch)
            }
        }
        return Normalizer.normalize(sb.toString(), Normalizer.Form.NFD)
            .replace(diacriticsRegex, "")
            .replace(Regex("[^a-z0-9%\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun sanitizeForPolishSpeech(raw: String): String {
        return raw
            .replace("K-2049", "K 2049")
            .replace("RNŚ", "Radio Nowy Świat")
            .replace("357", "trzysta pięćdziesiąt siedem")
            .replace(Regex("[•/|_#*]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
