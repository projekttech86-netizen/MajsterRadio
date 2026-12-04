package pl.majsterradio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.audiofx.PresetReverb
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object JoiAssistant {

    private const val TAG = "JoiAssistant"
    private const val PREFS_NAME = "k2049_joi_prefs"
    private const val KEY_GROQ_API = "groq_api_key"

    private const val VOICE_URL_PRIMARY =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-pl_PL-justyna_wg_glos-medium.tar.bz2"
    private const val VOICE_URL_FALLBACK =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-pl_PL-gosia-medium.tar.bz2"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private var appCtx: Context? = null
    @Volatile private var sherpaTts: OfflineTts? = null
    @Volatile private var isDownloadingVoice = false
    @Volatile var isBusyListeningOrSpeaking = false
        private set

    private var fallbackTts: TextToSpeech? = null
    private var fallbackReady = false
    private val speechHistory = ArrayDeque<Pair<String, String>>()

    @Volatile var onWaveLevel: ((Float) -> Unit)? = null

    fun init(context: Context) {
        if (appCtx != null) return
        val ctx = context.applicationContext
        appCtx = ctx

        // Usuwamy stary 50 MB model Vosk po poprzednim asystencie
        scope.launch {
            runCatching { File(ctx.filesDir, "vosk_pl_022").deleteRecursively() }
            ensureSherpaVoiceReady(ctx)
        }

        // Lekki zapasowy TTS tylko na pierwsze sekundy podczas pobierania glosu Joi
        fallbackTts = TextToSpeech(ctx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                fallbackTts?.language = Locale("pl", "PL")
                fallbackTts?.setSpeechRate(0.95f)
                fallbackReady = true
            }
        }
    }

    fun getApiKey(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val custom = prefs.getString(KEY_GROQ_API, "")?.trim().orEmpty()
        return if (custom.isNotEmpty()) custom else BuildConfig.GROQ_API_KEY.trim()
    }

    fun saveApiKey(ctx: Context, key: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GROQ_API, key.trim())
            .apply()
    }

    fun hasApiKey(ctx: Context): Boolean = getApiKey(ctx).isNotEmpty()

    private fun pushWave(level: Float) {
        val cb = onWaveLevel ?: return
        mainHandler.post { cb(level.coerceIn(0f, 1f)) }
    }

    private fun ensureSherpaVoiceReady(ctx: Context) {
        if (sherpaTts != null || isDownloadingVoice) return
        isDownloadingVoice = true
        try {
            val voiceRoot = File(ctx.filesDir, "joi_piper_pl")
            var onnxFile = findModelOnnx(voiceRoot)
            if (onnxFile == null) {
                RadioCommander.updateVoiceStatus("POBIERANIE HOLOGRAMU JOI: 0%")
                val downloaded = downloadAndExtractTarBz2(VOICE_URL_PRIMARY, voiceRoot) ||
                    downloadAndExtractTarBz2(VOICE_URL_FALLBACK, voiceRoot)
                if (!downloaded) {
                    RadioCommander.updateVoiceStatus("TRYB AWARYJNY TTS // BRAK SIECI")
                    return
                }
                onnxFile = findModelOnnx(voiceRoot)
            }

            val modelFile = onnxFile ?: return
            val parent = modelFile.parentFile ?: voiceRoot
            val tokensFile = File(parent, "tokens.txt")
            val espeakDir = File(parent, "espeak-ng-data")
            if (!tokensFile.exists() || !espeakDir.exists()) return

            val vitsCfg = OfflineTtsVitsModelConfig().apply {
                model = modelFile.absolutePath
                tokens = tokensFile.absolutePath
                dataDir = espeakDir.absolutePath
                lengthScale = 1.07f
            }
            val modelCfg = OfflineTtsModelConfig().apply {
                vits = vitsCfg
                numThreads = 2
                debug = false
                provider = "cpu"
            }
            val ttsCfg = OfflineTtsConfig().apply {
                model = modelCfg
            }
            sherpaTts = OfflineTts(assetManager = null, config = ttsCfg)
            RadioCommander.updateVoiceStatus("JOI K-2049 // HOLOGRAM AKTYWNY")
        } catch (e: Throwable) {
            Log.e(TAG, "Sherpa init error: ${e.message}", e)
            RadioCommander.updateVoiceStatus("JOI // TRYB ZAPASOWY AUDIO")
        } finally {
            isDownloadingVoice = false
        }
    }

    private fun findModelOnnx(dir: File): File? {
        if (!dir.exists()) return null
        return dir.walkTopDown().firstOrNull { it.isFile && it.extension == "onnx" }
    }

    private fun downloadAndExtractTarBz2(url: String, targetDir: File): Boolean {
        return try {
            targetDir.deleteRecursively()
            targetDir.mkdirs()
            val req = Request.Builder().url(url).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val body = resp.body ?: return false
                val total = body.contentLength().coerceAtLeast(1L)
                var bytesReadTotal = 0L
                var lastPct = -1

                val countingStream = object : BufferedInputStream(body.byteStream(), 32 * 1024) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n > 0) {
                            bytesReadTotal += n
                            val pct = ((bytesReadTotal * 100L) / total).toInt().coerceIn(0, 99)
                            if (pct / 5 != lastPct / 5) {
                                lastPct = pct
                                RadioCommander.updateVoiceStatus("POBIERANIE GŁOSU JOI: $pct%")
                            }
                        }
                        return n
                    }
                }

                BZip2CompressorInputStream(countingStream).use { bzIn ->
                    TarArchiveInputStream(bzIn).use { tarIn ->
                        var entry = tarIn.nextEntry
                        val buf = ByteArray(16 * 1024)
                        while (entry != null) {
                            val outFile = File(targetDir, entry.name)
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos ->
                                    var r: Int
                                    while (tarIn.read(buf).also { r = it } != -1) {
                                        fos.write(buf, 0, r)
                                    }
                                }
                            }
                            entry = tarIn.nextEntry
                        }
                    }
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Voice download failed: ${e.message}")
            false
        }
    }

    fun speak(text: String, withChime: Boolean = true) {
        val clean = sanitizeForPolishSpeech(text)
        if (clean.isBlank()) return
        scope.launch {
            speakBlocking(clean, withChime)
        }
    }

    suspend fun speakBlocking(rawText: String, withChime: Boolean = true) {
        val clean = sanitizeForPolishSpeech(rawText)
        if (clean.isBlank()) return

        val engine = sherpaTts
        if (engine == null) {
            appCtx?.let { ensureSherpaVoiceReady(it) }
            if (fallbackReady) {
                RadioCommander.duckAudio(true)
                fallbackTts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "joi_fb")
                kotlinx.coroutines.delay((clean.length * 65L).coerceIn(900L, 4000L))
                RadioCommander.duckAudio(false)
            }
            return
        }

        isBusyListeningOrSpeaking = true
        RadioCommander.duckAudio(true)
        try {
            val generated = engine.generate(text = clean, sid = 0, speed = 0.94f)
            if (generated.samples.isNotEmpty()) {
                playHolographicPcm(generated.samples, generated.sampleRate, withChime)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "TTS generate error: ${e.message}")
        } finally {
            pushWave(0.05f)
            RadioCommander.duckAudio(false)
            isBusyListeningOrSpeaking = false
        }
    }

    private fun playHolographicPcm(samples: FloatArray, sampleRate: Int, withChime: Boolean) {
        val processed = applyBladeRunnerDsp(samples, sampleRate, withChime)
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        val reverb = runCatching {
            PresetReverb(0, track.audioSessionId).apply {
                preset = PresetReverb.PRESET_SMALLROOM
                enabled = true
            }
        }.getOrNull()

        try {
            track.play()
            val chunk = 1024
            var idx = 0
            while (idx < processed.size) {
                val end = (idx + chunk).coerceAtMost(processed.size)
                val sliceLen = end - idx
                var sumSq = 0.0
                for (i in idx until end) {
                    val v = processed[i] / 32768.0
                    sumSq += v * v
                }
                val rms = sqrt(sumSq / sliceLen).toFloat()
                pushWave((rms * 3.8f).coerceIn(0.08f, 1f))
                track.write(processed, idx, sliceLen)
                idx = end
            }
            track.stop()
        } finally {
            runCatching { reverb?.release() }
            runCatching { track.release() }
        }
    }

    // Filtr K-2049: dwutonowy impuls emitera Joi + odciecie dolu <170 Hz + holograficzna przestrzen
    private fun applyBladeRunnerDsp(raw: FloatArray, sr: Int, withChime: Boolean): ShortArray {
        val chimeLen = if (withChime) (sr * 0.085f).toInt() else 0
        val out = ShortArray(chimeLen + raw.size)

        if (withChime) {
            for (i in 0 until chimeLen) {
                val t = i.toDouble() / sr
                val env = exp(-t * 28.0)
                val freq = if (i < chimeLen / 2) 880.0 else 1318.5
                val sig = sin(2.0 * PI * freq * t) * env * 0.22
                out[i] = (sig * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            }
        }

        val rcHp = 1.0 / (2.0 * PI * 170.0)
        val dt = 1.0 / sr
        val alphaHp = (rcHp / (rcHp + dt)).toFloat()
        val delaySamples = (sr * 0.024f).toInt().coerceAtLeast(1)
        val delayLine = FloatArray(delaySamples)
        var delayIdx = 0

        var prevIn = 0f
        var prevHp = 0f

        for (i in raw.indices) {
            val x = raw[i].coerceIn(-1f, 1f)
            val hp = alphaHp * (prevHp + x - prevIn)
            prevIn = x
            prevHp = hp

            // Podbicie krystalicznej gory (efekt projekcji hologramu) + krotkie odbicie 24 ms
            val air = hp + (hp - prevHp) * 0.35f
            val echoed = air + delayLine[delayIdx] * 0.14f
            delayLine[delayIdx] = air
            delayIdx = (delayIdx + 1) % delaySamples

            val clamped = (echoed * 1.12f).coerceIn(-1f, 1f)
            out[chimeLen + i] = (clamped * 32767f).toInt().toShort()
        }
        return out
    }

    fun triggerInteractiveListen(ctx: Context) {
        if (isBusyListeningOrSpeaking) return
        scope.launch {
            isBusyListeningOrSpeaking = true
            RadioCommander.duckAudio(true)
            RadioCommander.updateVoiceStatus("JOI SŁUCHA // MÓW POLECENIE...")
            try {
                val pcm = recordVoiceCommandPcm(maxDurationMs = 4800L)
                if (pcm == null || pcm.size < 3200) {
                    RadioCommander.updateVoiceStatus("JOI // NIE WYKRYTO GŁOSU")
                    return@launch
                }
                RadioCommander.updateVoiceStatus("JOI ANALIZUJE // ŁĄCZE K-2049...")
                handleRecordedPcm(ctx, pcm, requireWakeWord = false)
            } finally {
                pushWave(0.04f)
                RadioCommander.duckAudio(false)
                isBusyListeningOrSpeaking = false
            }
        }
    }

    suspend fun handleStandbyBurstPcm(ctx: Context, pcm: ShortArray) {
        if (isBusyListeningOrSpeaking) return
        isBusyListeningOrSpeaking = true
        try {
            handleRecordedPcm(ctx, pcm, requireWakeWord = true)
        } finally {
            pushWave(0.04f)
            RadioCommander.duckAudio(false)
            isBusyListeningOrSpeaking = false
        }
    }

    private suspend fun handleRecordedPcm(ctx: Context, pcm: ShortArray, requireWakeWord: Boolean) {
        val apiKey = getApiKey(ctx)
        if (apiKey.isEmpty()) {
            RadioCommander.updateVoiceStatus("BRAK KLUCZA GROQ // PRZYTRZYMAJ PRZYCISK MÓW")
            speakBlocking("Skonfiguruj darmowy klucz łączności, przytrzymując przycisk mikrofonu.", true)
            return
        }

        val wavFile = File(ctx.cacheDir, "joi_input.wav")
        writeWav16kMono(pcm, wavFile)

        val transcript = transcribeWithGroqWhisper(wavFile, apiKey)?.trim().orEmpty()
        if (transcript.length < 2) {
            if (!requireWakeWord) RadioCommander.updateVoiceStatus("JOI // CISZA W ETERZE")
            return
        }

        val norm = normalizePolish(transcript)
        if (requireWakeWord) {
            val wakeWords = listOf("joi", "dzoj", "joy", "majster", "majstrze", "hej joi", "halo joi")
            val matchedWake = wakeWords.any { norm.contains(it) }
            if (!matchedWake) return

            val stripped = wakeWords.fold(norm) { acc, w -> acc.replace(w, " ") }.trim()
            if (stripped.length < 3) {
                RadioCommander.updateVoiceStatus("JOI // SŁUCHAM...")
                speakBlocking("Jestem tutaj. Co włączyć?", true)
                RadioCommander.duckAudio(true)
                val followUp = recordVoiceCommandPcm(maxDurationMs = 4500L)
                if (followUp != null && followUp.size >= 3200) {
                    writeWav16kMono(followUp, wavFile)
                    val nextTranscript = transcribeWithGroqWhisper(wavFile, apiKey)?.trim().orEmpty()
                    if (nextTranscript.length >= 2) {
                        executeBrainOrFallback(ctx, nextTranscript, apiKey)
                    }
                }
                return
            }
        }

        executeBrainOrFallback(ctx, transcript, apiKey)
    }

    private suspend fun executeBrainOrFallback(ctx: Context, userText: String, apiKey: String) {
        RadioCommander.updateVoiceStatus("TY: \"${userText.take(38)}\"")
        val decision = askGroqJoiBrain(ctx, userText, apiKey)
        if (decision != null) {
            RadioCommander.applyJoiDecision(ctx, decision)
            if (decision.reply.isNotBlank()) {
                RadioCommander.updateVoiceStatus("JOI: ${decision.reply.take(44)}")
                speakBlocking(decision.reply, withChime = true)
            }
        } else {
            val fallbackReply = RadioCommander.executeLocalFallbackCommand(ctx, userText)
            speakBlocking(fallbackReply, withChime = true)
        }
    }

    private fun recordVoiceCommandPcm(maxDurationMs: Long): ShortArray? {
        val sr = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sr,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (_: SecurityException) {
            return null
        }

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }

        val ns = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
        }.getOrNull()
        val aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
        }.getOrNull()

        val out = ArrayList<Short>(sr * 5)
        val buf = ShortArray(1024)
        var speechDetected = false
        var silenceFramesAfterSpeech = 0
        val startMs = System.currentTimeMillis()

        try {
            rec.startRecording()
            while (System.currentTimeMillis() - startMs < maxDurationMs) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue

                var sumSq = 0.0
                for (i in 0 until n) {
                    out.add(buf[i])
                    val v = buf[i] / 32768.0
                    sumSq += v * v
                }
                val rms = sqrt(sumSq / n).toFloat()
                pushWave((rms * 6.5f).coerceIn(0.06f, 1f))

                if (rms > 0.022f) {
                    speechDetected = true
                    silenceFramesAfterSpeech = 0
                } else if (speechDetected) {
                    silenceFramesAfterSpeech++
                    if (silenceFramesAfterSpeech >= 11) break // ~700 ms ciszy konczy nagrywanie
                }
            }
            rec.stop()
        } finally {
            runCatching { ns?.release() }
            runCatching { aec?.release() }
            runCatching { rec.release() }
        }

        return if (speechDetected) out.toShortArray() else null
    }

    private fun transcribeWithGroqWhisper(wavFile: File, apiKey: String): String? {
        return try {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", "whisper-large-v3-turbo")
                .addFormDataPart("language", "pl")
                .addFormDataPart("response_format", "json")
                .addFormDataPart(
                    "file",
                    "joi_input.wav",
                    wavFile.asRequestBody("audio/wav".toMediaType())
                )
                .build()

            val req = Request.Builder()
                .url("https://api.groq.com/openai/v1/audio/transcriptions")
                .addHeader("Authorization", "Bearer $apiKey")
                .post(body)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = resp.body?.string().orEmpty()
                JSONObject(raw).optString("text", "").trim()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Whisper error: ${e.message}")
            null
        }
    }

    data class JoiDecision(
        val action: String,
        val target: String,
        val volume: Int,
        val reply: String
    )

    private fun askGroqJoiBrain(ctx: Context, userText: String, apiKey: String): JoiDecision? {
        val models = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3.8-27b")
        val nowPlaying = if (RadioCommander.isPodcastMode) {
            "Podcast: ${RadioCommander.currentPodcast?.name ?: "brak"} (${RadioCommander.currentPodcastEpisodeTitle})"
        } else {
            "Stacja: ${RadioCommander.currentStation.name}"
        }
        val currentVol = (RadioCommander.userGain * 100f).roundToInt()

        val systemPrompt = """
            Jesteś Joi — subtelną, ciepłą holograficzną asystentką AI z uniwersum Blade Runner 2049 w aplikacji MajsterRadio.
            Aktualnie gra: $nowPlaying. Głośność: $currentVol%.
            Dostępne stacje (id): rmf, zet, eska, zlote, antyradio, nowyswiat, 357, jedynka.
            Dostępne podcasty (id): kryminatorium, dudek, raport, nauka, brzmienie, dzialzagraniczny, rockirys, podsiadlo, zurnalista.
            Zwróć WYŁĄCZNIE obiekt JSON bez markdownu:
            {"action":"...","target":"...","volume":-1,"reply":"..."}
            Dozwolone action:
            play_station (target=id stacji), next_station, prev_station,
            play_podcast (target=id podcastu), next_podcast, next_episode, prev_episode,
            pause, resume, volume_up, volume_down, volume_set (volume=0..100), chat.
            Zasady pola reply: maksymalnie 1 krótkie, klimatyczne zdanie po polsku, wszystkie liczby zapisuj SŁOWNIE, bez gwiazdek i emotikonów.
        """.trimIndent()

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            speechHistory.forEach { (u, a) ->
                put(JSONObject().put("role", "user").put("content", u))
                put(JSONObject().put("role", "assistant").put("content", a))
            }
            put(JSONObject().put("role", "user").put("content", userText))
        }

        for (modelName in models) {
            try {
                val payload = JSONObject()
                    .put("model", modelName)
                    .put("messages", messages)
                    .put("temperature", 0.35)
                    .put("max_tokens", 180)

                val req = Request.Builder()
                    .url("https://api.groq.com/openai/v1/chat/completions")
                    .addHeader("Authorization", "Bearer $apiKey")
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                val parsed = httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val raw = resp.body?.string().orEmpty()
                    val content = JSONObject(raw)
                        .getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .optString("content", "")
                    extractDecisionJson(content)
                }

                if (parsed != null) {
                    if (speechHistory.size >= 3) speechHistory.removeFirst()
                    speechHistory.addLast(userText to parsed.reply)
                    return parsed
                }
            } catch (e: Exception) {
                Log.w(TAG, "Groq model $modelName failed: ${e.message}")
            }
        }
        return null
    }

    private fun extractDecisionJson(rawContent: String): JoiDecision? {
        val withoutThink = rawContent.replace(Regex("<think>[\\s\\S]*?</think>"), "").trim()
        val start = withoutThink.indexOf('{')
        val end = withoutThink.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            val obj = JSONObject(withoutThink.substring(start, end + 1))
            JoiDecision(
                action = obj.optString("action", "chat").trim(),
                target = obj.optString("target", "").trim(),
                volume = obj.optInt("volume", -1),
                reply = obj.optString("reply", "").trim()
            )
        }.getOrNull()
    }

    private fun writeWav16kMono(pcm: ShortArray, outFile: File) {
        val byteData = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm) byteData.putShort(s)
        val rawBytes = byteData.array()
        val totalDataLen = rawBytes.size + 36

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(16000)
            putInt(32000)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(rawBytes.size)
        }.array()

        FileOutputStream(outFile).use { fos ->
            fos.write(header)
            fos.write(rawBytes)
        }
    }

    fun normalizePolish(input: String): String {
        return input.lowercase(Locale("pl", "PL"))
            .replace('ą', 'a').replace('ć', 'c').replace('ę', 'e')
            .replace('ł', 'l').replace('ń', 'n').replace('ó', 'o')
            .replace('ś', 's').replace('ź', 'z').replace('ż', 'z')
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun sanitizeForPolishSpeech(text: String): String {
        return text
            .replace("RMF FM", "er em ef ef em", ignoreCase = true)
            .replace("RMF", "er em ef", ignoreCase = true)
            .replace("357", "trzysta pięćdziesiąt siedem")
            .replace("K-2049", "ka dwa tysiące czterdzieści dziewięć", ignoreCase = true)
            .replace("%", " procent")
            .replace(Regex("[*_#`~<>]"), "")
            .trim()
    }
}
