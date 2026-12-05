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
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.exp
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
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var abortSpeechFlag = false

    @Volatile var isBusyListeningOrSpeaking: Boolean = false
        private set

    private val diacriticsRegex = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val wakePrefixRegex = Regex(
        "^(hej\\s+|ok\\s+|okej\\s+|halo\\s+)?(joi|dzoj|joy|majster|majstrze|asystencie|spinner)\\b[,:\\s-]*"
    )

    data class JoiDecision(
        val action: String,
        val target: String,
        val volume: Int,
        val reply: String
    )

    fun hasApiKey(ctx: Context): Boolean = true

    // Sprawdza zarowno wyciszenie w aplikacji, jak i wyciszenie dzwieku w ustawieniach telefonu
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

    // Natychmiast ucina mowe Joi, gdy uzytkownik kliknie wyciszenie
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
            RadioCommander.updateStatus("JOI SŁUCHA", "Powiedz stację, podcast, przewiń lub zatrzymaj...")
            try {
                val spoken = recognizePolishSpeechHeadless(appContext, onPartial = onTranscript)
                if (spoken.isBlank()) {
                    RadioCommander.updateStatus(
                        RadioCommander.channelTitle,
                        "Nie usłyszałam polecenia — kliknij 🎙️ MÓW."
                    )
                    return@launch
                }
                onTranscript?.invoke(spoken)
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
                    "wlacz", "pusc", "odtworz", "glosn", "ciszej", "scisz",
                    "pauza", "stop", "zatrzymaj", "wstrzymaj", "wznow", "kontynuuj",
                    "nastepn", "kolejn", "dalej", "poprzedn", "cofnij", "przewin",
                    "do przodu", "do tylu", "od poczatku"
                )
                val matchesCommand = wakes.any { norm.contains(it) } ||
                    Catalog.radios.any { r -> r.keywords.any { norm.contains(normalizePl(it)) } } ||
                    Catalog.podcasts.any { p -> p.keywords.any { norm.contains(normalizePl(it)) } }
                if (matchesCommand) {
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
        val firstTry = runSingleSpeechRecognitionAttempt(ctx, onPartial, preferOffline = true)
        if (firstTry.first.isNotBlank()) return firstTry.first

        // Jesli telefon nie ma zainstalowanego pakietu jezykowego offline pl-PL, ponawiamy bez flagi offline
        if (firstTry.second) {
            val fallbackTry = runSingleSpeechRecognitionAttempt(ctx, onPartial, preferOffline = false)
            return fallbackTry.first
        }
        return ""
    }

    private suspend fun runSingleSpeechRecognitionAttempt(
        ctx: Context,
        onPartial: ((String) -> Unit)?,
        preferOffline: Boolean
    ): Pair<String, Boolean> {
        val resultDef = CompletableDeferred<Pair<String, Boolean>>()
        val startMs = System.currentTimeMillis()
        @Volatile var lastPartial = ""
        @Volatile var speechStarted = false

        withContext(Dispatchers.Main) {
            runCatching {
                activeRecognizer?.destroy()
                activeRecognizer = null

                if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                    resultDef.complete("" to false)
                    return@runCatching
                }

                val sr = SpeechRecognizer.createSpeechRecognizer(ctx)
                activeRecognizer = sr

                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}

                    override fun onBeginningOfSpeech() {
                        speechStarted = true
                    }

                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        if (resultDef.isCompleted) return
                        val elapsed = System.currentTimeMillis() - startMs
                        val offlinePackUnavailable = preferOffline && !speechStarted && elapsed < 1200L && (
                            error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                                error == SpeechRecognizer.ERROR_CLIENT ||
                                error == 12 || // ERROR_LANGUAGE_NOT_SUPPORTED (API 31+)
                                error == 13    // ERROR_LANGUAGE_UNAVAILABLE (API 31+)
                            )
                        if (offlinePackUnavailable) {
                            resultDef.complete("" to true)
                        } else {
                            resultDef.complete(lastPartial.trim() to false)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val best = list?.firstOrNull { it.isNotBlank() }?.trim()
                            ?.ifBlank { lastPartial.trim() }
                            ?: lastPartial.trim()
                        if (!resultDef.isCompleted) {
                            resultDef.complete(best to false)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val part = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (part.isNotBlank()) {
                            lastPartial = part
                            onPartial?.invoke(part)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val recIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pl-PL")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
                    if (preferOffline) {
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    }
                }
                sr.startListening(recIntent)
            }.onFailure {
                if (!resultDef.isCompleted) resultDef.complete("" to false)
            }
        }

        val outcome = try {
            withTimeoutOrNull(8500L) { resultDef.await() } ?: (lastPartial.trim() to false)
        } finally {
            withContext(Dispatchers.Main) {
                runCatching {
                    activeRecognizer?.cancel()
                    activeRecognizer?.destroy()
                }
                activeRecognizer = null
            }
        }
        return outcome
    }

    fun handleTypedCommand(ctx: Context, rawText: String, allowVoiceReply: Boolean = true) {
        init(ctx)
        val trimmed = rawText.trim()
        if (trimmed.isBlank()) return
        scope.launch {
            executeLocalNlu(trimmed, allowVoiceReply = allowVoiceReply)
        }
    }

    private suspend fun executeLocalNlu(spoken: String, allowVoiceReply: Boolean) {
        val decision = analyzePolishIntentOffline(spoken)
        if (decision.action == "unknown") {
            RadioCommander.updateStatus(
                RadioCommander.channelTitle,
                decision.reply.ifBlank { "Nie rozpoznałam polecenia: „$spoken”" }
            )
            if (allowVoiceReply && decision.reply.isNotBlank()) {
                speakBlocking(decision.reply, withChime = false)
            }
            return
        }

        RadioCommander.applyJoiDecision(decision)
        if (decision.reply.isNotBlank() && decision.action in setOf("pause", "status_info", "mute_tts", "unmute_tts")) {
            RadioCommander.updateStatus(RadioCommander.channelTitle, decision.reply)
        }

        if (allowVoiceReply && decision.reply.isNotBlank() && decision.action != "mute_tts") {
            speakBlocking(decision.reply, withChime = false)
        }
    }

    // =========================================================================
    // LOKALNY SILNIK ROZPOZNAWANIA INTENCJI PO POLSKU (100% OFFLINE)
    // Obsluguje pauze, wznawianie, przewijanie/cofanie o dowolna liczbe sekund
    // i minut (cyframi lub slownie), zmiane stacji/odcinka, glosnosc i katalog.
    // =========================================================================
    fun analyzePolishIntentOffline(rawText: String): JoiDecision {
        val fullNorm = normalizePl(rawText)
        if (fullNorm.isBlank()) {
            return JoiDecision("unknown", "", -1, "Powiedz polecenie, na przykład zatrzymaj lub cofnij o 15 sekund.")
        }

        val norm = fullNorm.replace(wakePrefixRegex, "").trim().ifBlank { fullNorm }

        // 1. Wyciszanie / odciszanie glosu asystentki Joi
        if (containsAnyWordOrPhrase(norm, listOf("wycisz joi", "wycisz asystenta", "wycisz glos", "zamilknij", "nie mow"))) {
            return JoiDecision("mute_tts", "", -1, "Wyciszono odpowiedzi głosowe Joi.")
        }
        if (containsAnyWordOrPhrase(norm, listOf("odcisz joi", "wlacz glos joi", "wlacz mowe"))) {
            return JoiDecision("unmute_tts", "", -1, "Głos Joi ponownie aktywny.")
        }

        // 2. Zatrzymywanie / Pauza
        if (norm in setOf("stop", "pauza", "zatrzymaj", "wstrzymaj", "cisza", "koniec") ||
            containsAnyWordOrPhrase(
                norm,
                listOf(
                    "zatrzymaj odtwarzanie", "zatrzymaj radio", "zatrzymaj podcast", "zatrzymaj muzyke",
                    "wstrzymaj odtwarzanie", "zapauzuj", "przestan grac", "wylacz radio", "wylacz muzyke",
                    "wylacz granie", "pauza", "zatrzymaj"
                )
            )
        ) {
            val replies = listOf("Zatrzymuję.", "Wstrzymano odtwarzanie.")
            return JoiDecision("pause", "", -1, replies[Random.nextInt(replies.size)])
        }

        // 3. Odtwarzanie od poczatku odcinka
        if (containsAnyWordOrPhrase(norm, listOf("od poczatku", "zacznij od poczatku", "zacznij od nowa", "od zera"))) {
            return JoiDecision("restart_episode", "0", -1, "Odtwarzam od początku.")
        }

        // 4. Cofanie / przewijanie do tylu oraz do przodu o dokladna liczbe sekund lub minut
        val hasBackTrigger = containsAnyWordOrPhrase(
            norm,
            listOf("cofnij", "do tylu", "wstecz", "przewin do tylu", "przewin wstecz", "wroc o", "cofnij sie")
        )
        val hasForwardTrigger = !hasBackTrigger && containsAnyWordOrPhrase(
            norm,
            listOf("przewin", "do przodu", "naprzod", "przeskocz", "pomin", "dalej o", "przesun o")
        )

        if (hasBackTrigger || hasForwardTrigger) {
            val defaultSec = if (hasBackTrigger) 15 else 30
            val seconds = parsePolishDurationSeconds(norm, defaultSeconds = defaultSec)
            val label = formatPolishDurationSpeech(seconds)
            return if (hasBackTrigger) {
                JoiDecision("seek_backward", seconds.toString(), -1, "Cofam o $label.")
            } else {
                JoiDecision("seek_forward", seconds.toString(), -1, "Przewijam o $label.")
            }
        }

        // 5. Wznawianie odtwarzania (gdy nie podano nazwy stacji ani podcastu)
        if (norm in setOf("wznow", "kontynuuj", "graj", "start", "odtwarzaj", "odpauzuj", "wlacz", "pusc", "odtworz") ||
            norm in setOf("graj dalej", "odtwarzaj dalej", "wznow odtwarzanie", "kontynuuj odtwarzanie")
        ) {
            return JoiDecision("resume", "", -1, "Wznawiam odtwarzanie.")
        }

        // 6. Nastepny / poprzedni (stacja, podcast, odcinek lub inteligentnie wg aktualnego trybu)
        if (containsAnyWordOrPhrase(norm, listOf("nastepny podcast", "kolejny podcast", "zmien podcast", "inny podcast"))) {
            return JoiDecision("next_podcast", "", -1, "Przełączam na kolejny podcast.")
        }
        if (containsAnyWordOrPhrase(norm, listOf("nastepny odcinek", "kolejny odcinek"))) {
            return JoiDecision("next_episode", "", -1, "Włączam kolejny odcinek.")
        }
        if (containsAnyWordOrPhrase(norm, listOf("poprzedni odcinek", "wczesniejszy odcinek"))) {
            return JoiDecision("prev_episode", "", -1, "Wracam do poprzedniego odcinka.")
        }
        if (containsAnyWordOrPhrase(
                norm,
                listOf("nastepna stacja", "kolejna stacja", "nastepne radio", "kolejne radio", "zmien stacje", "inne radio")
            )
        ) {
            return JoiDecision("next_station", "", -1, "Przełączam na następną stację.")
        }
        if (containsAnyWordOrPhrase(norm, listOf("poprzednia stacja", "poprzednie radio", "wczesniejsza stacja"))) {
            return JoiDecision("prev_station", "", -1, "Wracam do poprzedniej stacji.")
        }
        if (norm in setOf("nastepny", "nastepna", "nastepne", "kolejny", "kolejna", "kolejne", "dalej", "przelacz", "zmien") ||
            containsAnyWordOrPhrase(norm, listOf("pusc nastepny", "wlacz nastepny", "wlacz kolejny"))
        ) {
            val reply = if (RadioCommander.isCurrentPodcastPlaying()) "Kolejny odcinek." else "Następna stacja."
            return JoiDecision("next_smart", "", -1, reply)
        }
        if (norm in setOf("poprzedni", "poprzednia", "poprzednie", "wroc") ||
            containsAnyWordOrPhrase(norm, listOf("wlacz poprzedni", "pusc poprzedni"))
        ) {
            val reply = if (RadioCommander.isCurrentPodcastPlaying()) "Poprzedni odcinek." else "Poprzednia stacja."
            return JoiDecision("prev_smart", "", -1, reply)
        }

        // 7. Sterowanie glosnoscia
        if (norm.contains("glosn") || norm.contains("procent") || norm.startsWith("ustaw na ")) {
            val pct = extractPercentageNumber(norm)
            if (pct != null && (norm.contains("glosn") || norm.contains("procent") || norm.contains("ustaw"))) {
                val clamped = pct.coerceIn(5, 100)
                return JoiDecision("volume_set", "", clamped, "Ustawiam głośność na $clamped procent.")
            }
        }
        if (containsAnyWordOrPhrase(
                norm,
                listOf("glosniej", "podglosnij", "zwieksz glosnosc", "daj glosniej", "mocniej")
            )
        ) {
            return JoiDecision("volume_up", "", -1, "Zwiększam głośność.")
        }
        if (containsAnyWordOrPhrase(
                norm,
                listOf("ciszej", "scisz", "przycisz", "zmniejsz glosnosc", "daj ciszej")
            )
        ) {
            return JoiDecision("volume_down", "", -1, "Ściszam.")
        }

        // 8. Pytania pomocnicze (godzina / co aktualnie gra)
        if (containsAnyWordOrPhrase(norm, listOf("ktora godzina", "jaka godzina", "podaj godzine"))) {
            val cal = Calendar.getInstance()
            val h = cal.get(Calendar.HOUR_OF_DAY)
            val m = cal.get(Calendar.MINUTE)
            val mStr = if (m < 10) "0$m" else "$m"
            return JoiDecision("status_info", "", -1, "Jest godzina $h:$mStr.")
        }
        if (containsAnyWordOrPhrase(norm, listOf("co gra", "co teraz gra", "jaka to stacja", "co leci"))) {
            return JoiDecision("status_info", "", -1, "Aktualnie: ${RadioCommander.channelTitle}.")
        }

        // 9. Dopasowanie podcastu z katalogu (sprawdzane przed stacjami ze wzgledu na "Radio Naukowe")
        val matchedPodcast = findMatchingPodcast(norm)
        if (matchedPodcast != null) {
            return JoiDecision("play_podcast", matchedPodcast.name, -1, "Włączam podcast ${matchedPodcast.name}.")
        }
        if (norm.contains("podcast")) {
            val podQuery = stripCommandPrefixes(norm).replace("podcast", "").trim()
            val targetName = podQuery.ifBlank { Catalog.podcasts.first().name }
            return JoiDecision("play_podcast", targetName, -1, "Szukam podcastu $targetName.")
        }

        // 10. Dopasowanie stacji radiowej z katalogu
        val matchedRadio = findMatchingRadio(norm)
        if (matchedRadio != null) {
            return JoiDecision("play_station", matchedRadio.name, -1, "Włączam ${matchedRadio.name}.")
        }

        // 11. Otwarte wyszukiwanie stacji po nazwie (np. "wlacz RMF FM", "pusc Antyradio")
        val hasPlayVerb = containsAnyWordOrPhrase(
            norm,
            listOf("wlacz", "pusc", "odtworz", "zagraj", "nastaw", "uruchom", "posluchaj", "radio", "stacje")
        )
        val cleanedTarget = stripCommandPrefixes(norm)
        if (hasPlayVerb) {
            if (cleanedTarget.isBlank()) {
                val defRadio = Catalog.radios.first()
                return JoiDecision("play_station", defRadio.name, -1, "Włączam ${defRadio.name}.")
            }
            return JoiDecision("play_station", cleanedTarget, -1, "Szukam stacji $cleanedTarget.")
        }

        // Jesli uzytkownik wypowiedzial sama nazwe wlasna stacji (np. "Antyradio", "RMF Classic")
        if (cleanedTarget.length in 3..32 && cleanedTarget.split(" ").size <= 4) {
            return JoiDecision("play_station", cleanedTarget, -1, "Szukam stacji $cleanedTarget.")
        }

        return JoiDecision("unknown", "", -1, "Nie rozpoznałam polecenia. Powiedz np. zatrzymaj, cofnij o 15 sekund lub włącz Radio 357.")
    }

    // =========================================================================
    // PARSER POLSKICH OKRESLEN CZASU (SEKUNDY / MINUTY / GODZINY, SLOWNIE I CYFRAMI)
    // =========================================================================
    private fun parsePolishDurationSeconds(norm: String, defaultSeconds: Int): Int {
        // Specjalne wyrazenia ulamkowe po polsku
        if (norm.contains("poltorej minuty") || norm.contains("poltora minuty")) return 90
        if (norm.contains("pol minuty")) return 30
        if (norm.contains("kwadrans")) return 900
        if (norm.contains("pol godziny")) return 1800

        val tokens = norm
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }

        var totalSeconds = 0
        var pendingNumber: Int? = null
        var matchedAnyExplicit = false

        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]

            // Sprawdz czy token to liczba cyfrowa lub slowna (w tym dwuczlonowa np. "dwadziescia piec")
            val parsedNum = parseTokenOrCompoundNumber(tokens, i)
            if (parsedNum != null) {
                pendingNumber = (pendingNumber ?: 0) + parsedNum.first
                i += parsedNum.second
                continue
            }

            when {
                isHourUnit(tok) -> {
                    val count = pendingNumber ?: 1
                    totalSeconds += count * 3600
                    pendingNumber = null
                    matchedAnyExplicit = true
                }
                isMinuteUnit(tok) -> {
                    val count = pendingNumber ?: 1
                    totalSeconds += count * 60
                    pendingNumber = null
                    matchedAnyExplicit = true
                }
                isSecondUnit(tok) -> {
                    val count = pendingNumber ?: 1
                    totalSeconds += count
                    pendingNumber = null
                    matchedAnyExplicit = true
                }
            }
            i++
        }

        // Jesli padla sama liczba bez jednostki (np. "cofnij o 15", "przewin o 30") -> traktujemy jako sekundy
        if (pendingNumber != null) {
            totalSeconds += pendingNumber
            matchedAnyExplicit = true
        }

        if (!matchedAnyExplicit || totalSeconds <= 0) {
            return defaultSeconds
        }
        return totalSeconds.coerceIn(3, 7200)
    }

    private fun parseTokenOrCompoundNumber(tokens: List<String>, index: Int): Pair<Int, Int>? {
        val t1 = tokens[index]
        t1.toIntOrNull()?.let { return it to 1 }

        // Obsluga zapisu sklejonego typu "15s", "30sek", "2min", "5m"
        val gluedMatch = Regex("^(\\d+)(s|sek|sekund|sekundy|sekunde|m|min|minut|minuty|minute)$").find(t1)
        if (gluedMatch != null) {
            val n = gluedMatch.groupValues[1].toIntOrNull() ?: return null
            val u = gluedMatch.groupValues[2]
            val sec = if (u.startsWith("m")) n * 60 else n
            return sec to 1
        }

        val w1 = wordToNumber(t1) ?: return null
        // Sprawdz zlozenie dziesiatek/setek z jednosciami (np. "dwadziescia piec", "sto dwadziescia")
        if (index + 1 < tokens.size) {
            val w2 = wordToNumber(tokens[index + 1])
            if (w2 != null) {
                if (w1 in setOf(20, 30, 40, 50, 60, 70, 80, 90) && w2 in 1..9) {
                    return (w1 + w2) to 2
                }
                if (w1 == 100 && w2 in 1..99) {
                    return (w1 + w2) to 2
                }
            }
        }
        return w1 to 1
    }

    private fun wordToNumber(word: String): Int? = when (word) {
        "jeden", "jedna", "jednej", "jedno", "raz" -> 1
        "dwa", "dwie", "dwoch", "dwoma" -> 2
        "trzy", "trzech", "trzema" -> 3
        "cztery", "czterech", "czterema" -> 4
        "piec", "pieciu" -> 5
        "szesc", "szesciu" -> 6
        "siedem", "siedmiu" -> 7
        "osiem", "osmiu" -> 8
        "dziewiec", "dziewieciu" -> 9
        "dziesiec", "dziesieciu" -> 10
        "jedenascie", "jedenastu" -> 11
        "dwanascie", "dwunastu" -> 12
        "trzynascie", "trzynastu" -> 13
        "czternascie", "czternastu" -> 14
        "pietnascie", "pietnastu" -> 15
        "szesnascie", "szesnastu" -> 16
        "siedemnascie", "siedemnastu" -> 17
        "osiemnascie", "osiemnastu" -> 18
        "dziewietnascie", "dziewietnastu" -> 19
        "dwadziescia", "dwudziestu" -> 20
        "trzydziesci", "trzydziestu" -> 30
        "czterdziesci", "czterdziestu" -> 40
        "piecdziesiat", "piecdziesieciu" -> 50
        "szescdziesiat", "szescdziesieciu" -> 60
        "siedemdziesiat" -> 70
        "osiemdziesiat" -> 80
        "dziewiecdziesiat" -> 90
        "sto", "stu" -> 100
        else -> null
    }

    private fun isSecondUnit(tok: String): Boolean =
        tok in setOf("s", "sek", "sekunda", "sekunde", "sekundy", "sekund")

    private fun isMinuteUnit(tok: String): Boolean =
        tok in setOf("m", "min", "minuta", "minute", "minuty", "minut")

    private fun isHourUnit(tok: String): Boolean =
        tok in setOf("h", "godz", "godzina", "godzine", "godziny", "godzin")

    private fun formatPolishDurationSpeech(seconds: Int): String {
        if (seconds == 30) return "30 sekund"
        if (seconds == 60) return "minutę"
        if (seconds == 90) return "półtorej minuty"
        if (seconds % 60 == 0) {
            val mins = seconds / 60
            val unit = when {
                mins == 1 -> "minutę"
                mins % 10 in 2..4 && mins % 100 !in 12..14 -> "minuty"
                else -> "minut"
            }
            return "$mins $unit"
        }
        if (seconds > 60) {
            val mins = seconds / 60
            val remSec = seconds % 60
            val mUnit = when {
                mins == 1 -> "minutę"
                mins % 10 in 2..4 && mins % 100 !in 12..14 -> "minuty"
                else -> "minut"
            }
            return "$mins $mUnit i $remSec sekund"
        }
        val sUnit = when {
            seconds == 1 -> "sekundę"
            seconds % 10 in 2..4 && seconds % 100 !in 12..14 -> "sekundy"
            else -> "sekund"
        }
        return "$seconds $sUnit"
    }

    private fun extractPercentageNumber(norm: String): Int? {
        Regex("\\b(\\d{1,3})\\b").find(norm)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            return it
        }
        val tokens = norm.split(Regex("\\s+"))
        for (i in tokens.indices) {
            val parsed = parseTokenOrCompoundNumber(tokens, i)
            if (parsed != null) return parsed.first
        }
        return null
    }

    private fun findMatchingPodcast(norm: String): PodcastPreset? {
        val extraAliases = mapOf(
            "Astrofaza" to listOf("astrofaz", "astro faz"),
            "Radio Naukowe" to listOf("radio naukowe", "radia naukowego", "glowack"),
            "Dział Zagraniczny" to listOf("dzial zagraniczny", "dzialu zagranicznego", "okraszewsk"),
            "Przemek Górczyk" to listOf("gorczyk", "przemek gorczyk", "przemka gorczyka"),
            "Nauka. To Lubię" to listOf("nauka to lubie", "rozek", "rozka", "tomasz rozek"),
            "Szewko • Na Wschód" to listOf("szewko", "na wschod", "bliskiego wschodu"),
            "Wojciech Cejrowski" to listOf("cejrowsk", "dziki zachod"),
            "SCE TV • Woźniak" to listOf("sce tv", "piotr wozniak", "wozniak"),
            "Cyprian Majcher" to listOf("cyprian", "majcher")
        )
        return Catalog.podcasts.firstOrNull { p ->
            val pNorm = normalizePl(p.name)
            norm.contains(pNorm) ||
                p.keywords.any { kw -> norm.contains(normalizePl(kw)) } ||
                extraAliases[p.name].orEmpty().any { alias -> norm.contains(alias) }
        }
    }

    private fun findMatchingRadio(norm: String): RadioPreset? {
        val extraAliases = mapOf(
            "Radio Eska" to listOf("eska", "eske", "eski"),
            "Radio ZET" to listOf("radio zet", "zetka", "zetke", "zetki"),
            "VOX FM" to listOf("vox", "woks", "voks"),
            "Meloradio" to listOf("meloradio", "melo radio", "melo"),
            "Złote Przeboje" to listOf("zlote przeboje", "zlotych przebojow"),
            "Radio 357" to listOf("357", "trzysta piecdziesiat siedem", "trzysta piecdziesiat"),
            "Radio Nowy Świat" to listOf("nowy swiat", "nowego swiata", "rns"),
            "TOK FM" to listOf("tok fm", "radio tok"),
            "Plus Warszawa" to listOf("radio plus", "plus warszawa"),
            "Radio Kolor" to listOf("radio kolor", "kolor 103", "sto trzy"),
            "Radio FaMa" to listOf("radio fama", "fame", "fama")
        )
        return Catalog.radios.firstOrNull { r ->
            val rNorm = normalizePl(r.name)
            norm.contains(rNorm) ||
                r.keywords.any { kw ->
                    val kNorm = normalizePl(kw)
                    if (kNorm.length <= 3) containsWholeWord(norm, kNorm) else norm.contains(kNorm)
                } ||
                extraAliases[r.name].orEmpty().any { alias ->
                    if (alias.length <= 3) containsWholeWord(norm, alias) else norm.contains(alias)
                }
        }
    }

    private fun stripCommandPrefixes(norm: String): String {
        return norm
            .replace(
                Regex("^(prosze\\s+)?(wlacz|pusc|odtworz|zagraj|nastaw|uruchom|posluchaj|wyszukaj|znajdz)(\\s+mi)?\\s+"),
                ""
            )
            .replace(Regex("^(stacje\\s+radiowa|stacje|radio|kanal)\\s+"), "")
            .trim()
    }

    private fun containsWholeWord(text: String, word: String): Boolean {
        return Regex("(^|\\s)${Regex.escape(word)}(\\s|$)").containsMatchIn(text)
    }

    private fun containsAnyWordOrPhrase(text: String, phrases: List<String>): Boolean {
        return phrases.any { phrase ->
            if (phrase.contains(" ")) text.contains(phrase) else containsWholeWord(text, phrase)
        }
    }

    fun sanitizeForPolishSpeech(rawText: String): String {
        return rawText
            .replace("RNŚ", "Radio Nowy Świat")
            .replace("K-2049", "K 2049")
            .replace("MHZ", "megaherców", ignoreCase = true)
            .replace(Regex("[•▶↺🎙🔇🔊⚡//|_]+"), " ")
            .replace(Regex("[^\\p{L}\\p{N}\\s.,!?:-]"), " ")
            .replace(Regex("\\s+"), " ")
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
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
