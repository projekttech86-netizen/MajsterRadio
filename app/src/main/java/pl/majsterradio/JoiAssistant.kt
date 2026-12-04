package pl.majsterradio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.audiofx.PresetReverb
import android.speech.tts.TextToSpeech
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.PI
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

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private var appCtx: Context? = null
    @Volatile private var sherpaTts: OfflineTts? = null
    @Volatile private var isDownloadingVoice = false

    @Volatile var isBusyListeningOrSpeaking: Boolean = false
        private set

    private var fallbackTts: TextToSpeech? = null
    private var fallbackReady = false
    private val chatHistory = ArrayDeque<Pair<String, String>>()

    data class JoiDecision(
        val action: String,
        val target: String,
        val volume: Int,
        val reply: String
    )

    fun init(context: Context) {
        if (appCtx != null) return
        val ctx = context.applicationContext
        appCtx = ctx

        scope.launch {
            // Kasowanie starego modelu Vosk z pamieci telefonu (~50 MB)
            runCatching { File(ctx.filesDir, "vosk_pl_model").deleteRecursively() }
            runCatching { File(ctx.filesDir, "vosk_pl_022").deleteRecursively() }
            runCatching { File(ctx.cacheDir, "vosk_pl_temp.zip").delete() }
            ensureSherpaVoiceReady(ctx)
        }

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
        val saved = prefs.getString(KEY_GROQ_API, "")?.trim().orEmpty()
        return if (saved.isNotEmpty()) saved else BuildConfig.GROQ_API_KEY.trim()
    }

    fun saveApiKey(ctx: Context, key: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GROQ_API, key.trim())
            .apply()
    }

    fun hasApiKey(ctx: Context): Boolean = getApiKey(ctx).isNotEmpty()

    private fun setBusyState(busy: Boolean) {
        isBusyListeningOrSpeaking = busy
        RadioCommander.notifyUiState()
    }

    private fun ensureSherpaVoiceReady(ctx: Context) {
        if (sherpaTts != null || isDownloadingVoice) return
        isDownloadingVoice = true
        try {
            val voiceRoot = File(ctx.filesDir, "joi_piper_pl")
            var onnxFile = findModelOnnx(voiceRoot)
            if (onnxFile == null) {
                RadioCommander.updateStatus("JOI K-2049", "Pobieranie hologramu głosu Joi: 0%...")
                val ok = downloadAndExtractTarBz2(VOICE_URL_PRIMARY, voiceRoot) ||
                    downloadAndExtractTarBz2(VOICE_URL_FALLBACK, voiceRoot)
                if (!ok) {
                    RadioCommander.updateStatus("JOI K-2049", "Tryb zapasowy TTS (brak sieci do pobrania głosu)")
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
            RadioCommander.updateStatus(
                RadioCommander.channelTitle,
                "Hologram Joi K-2049 gotowy. Kliknij 🎙️ MÓW."
            )
        } catch (e: Throwable) {
            Log.e(TAG, "Sherpa init error: ${e.message}", e)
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
                var readTotal = 0L
                var lastStep = -1

                val progressIn = object : BufferedInputStream(body.byteStream(), 32 * 1024) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n > 0) {
                            readTotal += n
                            val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 99)
                            if (pct / 5 != lastStep) {
                                lastStep = pct / 5
                                RadioCommander.updateStatus("INSTALACJA JOI", "Pobieranie głosu offline: $pct%")
                            }
                        }
                        return n
                    }
                }

                BZip2CompressorInputStream(progressIn).use { bzIn ->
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
        if (RadioCommander.ttsMuted || text.isBlank()) return
        scope.launch {
            speakBlocking(text, withChime)
        }
    }

    suspend fun speakBlocking(rawText: String, withChime: Boolean = true) {
        if (RadioCommander.ttsMuted) return
        val clean = sanitizeForPolishSpeech(rawText)
        if (clean.isBlank()) return

        val engine = sherpaTts
        if (engine == null) {
            appCtx?.let { scope.launch { ensureSherpaVoiceReady(it) } }
            if (fallbackReady) {
                RadioCommander.setAudioDucked(true)
                fallbackTts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "joi_fb")
                delay((clean.length * 65L).coerceIn(900L, 4000L))
                RadioCommander.setAudioDucked(false)
            }
            return
        }

        setBusyState(true)
        RadioCommander.setAudioDucked(true)
        try {
            val generated = engine.generate(text = clean, sid = 0, speed = 0.94f)
            if (generated.samples.isNotEmpty()) {
                playHolographicPcm(generated.samples, generated.sampleRate, withChime)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Sherpa generate error: ${e.message}")
        } finally {
            RadioCommander.setAudioDucked(false)
            setBusyState(false)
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
            var idx = 0
            val chunk = 2048
            while (idx < processed.size) {
                val end = (idx + chunk).coerceAtMost(processed.size)
                track.write(processed, idx, end - idx)
                idx = end
            }
            track.stop()
        } finally {
            runCatching { reverb?.release() }
            runCatching { track.release() }
        }
    }

    private fun applyBladeRunnerDsp(raw: FloatArray, sr: Int, withChime: Boolean): ShortArray {
        val chimeLen = if (withChime) (sr * 0.085f).toInt() else 0
        val out = ShortArray(chimeLen + raw.size)

        if (withChime) {
            for (i in 0 until chimeLen) {
                val t = i.toDouble() / sr
                val env = exp(-t * 28.0)
                val freq = if (i < chimeLen / 2) 880.0 else 1318.5
                val sig = sin(2.0 * PI * freq * t) * env * 0.20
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
            prevHp = hp

            val air = hp + (hp - prevHp) * 0.34f
            val echoed = air + delayBuf[dIdx] * 0.14f
            delayBuf[dIdx] = air
            dIdx = (dIdx + 1) % delayLen

            out[chimeLen + i] = ((echoed * 1.12f).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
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
                val pcm = recordVoiceCommandPcm(maxDurationMs = 4800L)
                if (pcm == null || pcm.size < 3200) {
                    RadioCommander.updateStatus(RadioCommander.channelTitle, "Nie wykryto głosu — spróbuj ponownie.")
                    return@launch
                }
                RadioCommander.updateStatus("JOI ANALIZUJE", "Łącze satelitarne K-2049...")
                processCapturedPcm(appContext, pcm, requireWakeWord = false, onTranscript = onTranscript)
            } finally {
                RadioCommander.setAudioDucked(false)
                setBusyState(false)
            }
        }
    }

    fun handleTypedCommand(ctx: Context, text: String) {
        val clean = text.trim()
        if (clean.isBlank() || isBusyListeningOrSpeaking) return
        val appContext = ctx.applicationContext
        scope.launch {
            setBusyState(true)
            try {
                executeWithGroqOrFallback(appContext, clean, getApiKey(appContext))
            } finally {
                setBusyState(false)
            }
        }
    }

    suspend fun handleStandbyBurstPcm(ctx: Context, pcm: ShortArray) {
        if (isBusyListeningOrSpeaking) return
        val appContext = ctx.applicationContext
        setBusyState(true)
        try {
            processCapturedPcm(appContext, pcm, requireWakeWord = true, onTranscript = null)
        } finally {
            RadioCommander.setAudioDucked(false)
            setBusyState(false)
        }
    }

    private suspend fun processCapturedPcm(
        ctx: Context,
        pcm: ShortArray,
        requireWakeWord: Boolean,
        onTranscript: ((String) -> Unit)?
    ) {
        val apiKey = getApiKey(ctx)
        if (apiKey.isEmpty()) {
            RadioCommander.updateStatus("BRAK KLUCZA GROQ", "Kliknij ikonę 🔑 na górze ekranu.")
            return
        }

        val wavFile = File(ctx.cacheDir, "joi_cmd.wav")
        writeWav16kMono(pcm, wavFile)

        val transcript = transcribeWithGroqWhisper(wavFile, apiKey)?.trim().orEmpty()
        if (transcript.length < 2) {
            if (!requireWakeWord) {
                RadioCommander.updateStatus(RadioCommander.channelTitle, "Cisza na kanale głosowym.")
            }
            return
        }

        val norm = normalizePl(transcript)
        if (requireWakeWord) {
            val wakes = listOf("joi", "dzoj", "joy", "majster", "majstrze", "hej joi", "halo joi")
            if (wakes.none { norm.contains(it) }) return

            val stripped = wakes.fold(norm) { acc, w -> acc.replace(w, " ") }.trim()
            if (stripped.length < 3) {
                RadioCommander.updateStatus("JOI SŁUCHA", "Podaj polecenie głosowe...")
                speakBlocking("Jestem tutaj. Co włączyć?", withChime = true)
                RadioCommander.setAudioDucked(true)
                val followPcm = recordVoiceCommandPcm(maxDurationMs = 4600L)
                if (followPcm != null && followPcm.size >= 3200) {
                    writeWav16kMono(followPcm, wavFile)
                    val nextText = transcribeWithGroqWhisper(wavFile, apiKey)?.trim().orEmpty()
                    if (nextText.length >= 2) {
                        onTranscript?.invoke(nextText)
                        executeWithGroqOrFallback(ctx, nextText, apiKey)
                    }
