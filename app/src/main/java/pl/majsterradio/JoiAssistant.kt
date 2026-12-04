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
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

object JoiAssistant {

    private const val TAG = "JoiAssistant"

    private const val VOICE_URL_PRIMARY =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-pl_PL-justyna_wg_glos-medium.tar.bz2"
    private const val VOICE_URL_MIRROR =
        "https://huggingface.co/4-alokk/piper-voices/resolve/main/pl/vits-piper-pl_PL-justyna_wg_glos-medium.tar.bz2"
    private const val VOICE_URL_FALLBACK =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-pl_PL-gosia-medium.tar.bz2"

    private const val WHISPER_BASE_PRIMARY =
        "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny/resolve/main"
    private const val WHISPER_BASE_MIRROR =
        "https://huggingface.co/newbeeforever/whisper-tiny-sherpa-onnx/resolve/main"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nativeMutex = Mutex()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private var appCtx: Context? = null
    @Volatile private var sherpaTts: OfflineTts? = null
    @Volatile private var sherpaStt: OfflineRecognizer? = null
    @Volatile private var isInitializingModels = false
    @Volatile private var greetedOnce = false

    @Volatile var isBusyListeningOrSpeaking: Boolean = false
        private set

    private var fallbackTts: TextToSpeech? = null
    @Volatile private var fallbackReady = false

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

        runCatching {
            fallbackTts = TextToSpeech(ctx) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    runCatching {
                        val res = fallbackTts?.setLanguage(Locale("pl", "PL"))
                        if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                            fallbackTts?.setSpeechRate(0.95f)
                            fallbackReady = true
                        }
                    }
                }
            }
        }

        scope.launch {
            runCatching { File(ctx.filesDir, "vosk_pl_model").deleteRecursively() }
            runCatching { File(ctx.filesDir, "vosk_pl_022").deleteRecursively() }
            runCatching { File(ctx.cacheDir, "vosk_pl_temp.zip").delete() }
            runCatching { File(ctx.filesDir, "joi_piper_pl").deleteRecursively() }
            ensureOfflineModelsReady(ctx)
        }
    }

    private fun setBusyState(busy: Boolean) {
        isBusyListeningOrSpeaking = busy
        RadioCommander.notifyUiState()
    }

    private fun isNativeHandleValid(instance: Any): Boolean {
        return try {
            val field = instance.javaClass.getDeclaredField("ptr")
            field.isAccessible = true
            field.getLong(instance) != 0L
        } catch (t: Throwable) {
            Log.e(TAG, "Ptr check failed: ${t.message}")
            false
        }
    }

    private suspend fun ensureOfflineModelsReady(ctx: Context) {
        if (isInitializingModels) return
        var shouldGreetNow = false

        nativeMutex.withLock {
            if (sherpaTts != null && sherpaStt != null) return
            isInitializingModels = true
            try {
                if (sherpaTts == null) {
                    initLocalVoice(ctx)
                    if (sherpaTts != null && !greetedOnce) {
                        greetedOnce = true
                        shouldGreetNow = true
                    }
                }
                if (sherpaStt == null) {
                    initLocalWhisper(ctx)
                }

                when {
                    sherpaTts != null && sherpaStt != null -> {
                        RadioCommander.updateStatus(
                            RadioCommander.channelTitle,
                            "Hologram Joi K-2049 aktywny. Kliknij 🎙️ MÓW."
                        )
                    }
                    sherpaTts != null -> {
                        RadioCommander.updateStatus(
                            RadioCommander.channelTitle,
                            "Głos Joi aktywny (sprawdź Wi-Fi, by dokończyć słuch Whisper)."
                        )
                    }
                    else -> {
                        RadioCommander.updateStatus(
                            RadioCommander.channelTitle,
                            "Tryb zapasowy audio — sprawdź połączenie z internetem."
                        )
                    }
                }
            } finally {
                isInitializingModels = false
            }
        }

        if (shouldGreetNow) {
            runCatching { speakBlocking("Systemy pokładowe Joi aktywne.", withChime = true) }
        }
    }

    private fun initLocalVoice(ctx: Context) {
        val voiceRoot = File(ctx.filesDir, "joi_piper_pl_v2")
        try {
            var onnxFile = findValidVoiceOnnx(voiceRoot)
            if (onnxFile == null) {
                RadioCommander.updateStatus("INSTALACJA JOI (1/2)", "Pobieranie pełnego głosu Justyna (64 MB): 0%...")
                val ok = downloadAndExtractTarBz2(VOICE_URL_PRIMARY, voiceRoot) ||
                    downloadAndExtractTarBz2(VOICE_URL_MIRROR, voiceRoot) ||
                    downloadAndExtractTarBz2(VOICE_URL_FALLBACK, voiceRoot)
                if (!ok) return
                onnxFile = findValidVoiceOnnx(voiceRoot)
            }

            val modelFile = onnxFile ?: run {
                voiceRoot.deleteRecursively()
                return
            }
            val parent = modelFile.parentFile ?: voiceRoot
            val tokensFile = File(parent, "tokens.txt")
            val espeakDir = File(parent, "espeak-ng-data")
            val phontabFile = File(espeakDir, "phontab")

            if (!tokensFile.exists() || tokensFile.length() < 100L || !phontabFile.exists()) {
                Log.e(TAG, "Incomplete voice package, cleaning up")
                voiceRoot.deleteRecursively()
                return
            }

            val vitsCfg = OfflineTtsVitsModelConfig().apply {
                model = modelFile.absolutePath
                tokens = tokensFile.absolutePath
                dataDir = espeakDir.absolutePath
                lengthScale = 1.06f
            }
            val modelCfg = OfflineTtsModelConfig().apply {
                vits = vitsCfg
                numThreads = 2
                debug = false
                provider = "cpu"
            }
            val ttsCfg = OfflineTtsConfig().apply {
                model = modelCfg
                maxNumSentences = 1
            }

            val candidate = OfflineTts(assetManager = null, config = ttsCfg)
            if (isNativeHandleValid(candidate) && candidate.sampleRate() > 0) {
                sherpaTts = candidate
            } else {
                Log.e(TAG, "OfflineTts returned null native ptr (0L), deleting corrupted model")
                voiceRoot.deleteRecursively()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Voice init error: ${e.message}", e)
            runCatching { voiceRoot.deleteRecursively() }
        }
    }

    private fun findValidVoiceOnnx(dir: File): File? {
        if (!dir.exists()) return null
        return dir.walkTopDown().firstOrNull {
            it.isFile && it.extension == "onnx" && it.length() > 20_000_000L
        }
    }

    private fun initLocalWhisper(ctx: Context) {
        val sttDir = File(ctx.filesDir, "joi_whisper_pl").apply { mkdirs() }
        try {
            val encFile = File(sttDir, "tiny-encoder.int8.onnx")
            val decFile = File(sttDir, "tiny-decoder.int8.onnx")
            val tokFile = File(sttDir, "tiny-tokens.txt")

            if (!encFile.exists() || encFile.length() < 8_000_000L) {
                val ok = downloadSingleFileAtomic(
                    "$WHISPER_BASE_PRIMARY/tiny-encoder.int8.onnx",
                    "$WHISPER_BASE_MIRROR/tiny-encoder.int8.onnx",
                    encFile,
                    "Słuch Whisper (enkoder)"
                )
                if (!ok) return
            }

            if (!decFile.exists() || decFile.length() < 60_000_000L) {
                val ok = downloadSingleFileAtomic(
                    "$WHISPER_BASE_PRIMARY/tiny-decoder.int8.onnx",
                    "$WHISPER_BASE_MIRROR/tiny-decoder.int8.onnx",
                    decFile,
                    "Słuch Whisper (dekoder PL)"
                )
                if (!ok) return
            }

            if (!tokFile.exists() || tokFile.length() < 200_000L) {
                val ok = downloadSingleFileAtomic(
                    "$WHISPER_BASE_PRIMARY/tiny-tokens.txt",
                    "$WHISPER_BASE_MIRROR/tiny-tokens.txt",
                    tokFile,
                    "Słownik Whisper"
                )
                if (!ok) return
            }

            val whisperCfg = OfflineWhisperModelConfig().apply {
                encoder = encFile.absolutePath
                decoder = decFile.absolutePath
                language = "pl"
                task = "transcribe"
                tailPaddings = 800
            }
            val modelCfg = OfflineModelConfig().apply {
                whisper = whisperCfg
                tokens = tokFile.absolutePath
                numThreads = 2
                debug = false
                provider = "cpu"
                modelType = "whisper"
            }
            val featCfg = FeatureConfig().apply {
                sampleRate = 16000
                featureDim = 80
            }
            val recCfg = OfflineRecognizerConfig().apply {
                featConfig = featCfg
                modelConfig = modelCfg
                decodingMethod = "greedy_search"
            }

            val candidate = OfflineRecognizer(assetManager = null, config = recCfg)
            if (isNativeHandleValid(candidate)) {
                sherpaStt = candidate
            } else {
                Log.e(TAG, "OfflineRecognizer returned null native ptr (0L), resetting files")
                sttDir.deleteRecursively()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Whisper init error: ${e.message}", e)
        }
    }

    private fun downloadSingleFileAtomic(
        primaryUrl: String,
        mirrorUrl: String,
        destFile: File,
        label: String
    ): Boolean {
        for (url in listOf(primaryUrl, mirrorUrl)) {
            val partFile = File(destFile.parentFile, "${destFile.name}.part")
            try {
                partFile.delete()
                val req = Request.Builder().url(url).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body ?: return@use
                    val total = body.contentLength().coerceAtLeast(1L)
                    var readBytes = 0L
                    var lastStep = -1
                    val buf = ByteArray(32 * 1024)

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { fos ->
                            var r: Int
                            while (input.read(buf).also { r = it } != -1) {
                                fos.write(buf, 0, r)
                                readBytes += r
                                val pct = ((readBytes * 100L) / total).toInt().coerceIn(0, 99)
                                if (pct / 5 != lastStep) {
                                    lastStep = pct / 5
                                    RadioCommander.updateStatus("INSTALACJA JOI (2/2)", "$label: $pct%")
                                }
                            }
                        }
                    }
                    if (partFile.length() > 100_000L) {
                        destFile.delete()
                        if (partFile.renameTo(destFile)) return true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Download failed ($url): ${e.message}")
                partFile.delete()
            }
        }
        return false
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

                val progressIn = object : BufferedInputStream(body.byteStream(), 64 * 1024) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n > 0) {
                            readTotal += n
                            val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 99)
                            if (pct / 4 != lastStep) {
                                lastStep = pct / 4
                                RadioCommander.updateStatus("INSTALACJA JOI (1/2)", "Pobieranie głosu Justyna: $pct%")
                            }
                        }
                        return n
                    }
                }

                BZip2CompressorInputStream(progressIn, true).use { bzIn ->
                    TarArchiveInputStream(bzIn).use { tarIn ->
                        var entry = tarIn.nextEntry
                        val buf = ByteArray(32 * 1024)
                        while (entry != null) {
                            if (!entry.isSymbolicLink) {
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
                            }
                            entry = tarIn.nextEntry
                        }
                    }
                }
            }
            findValidVoiceOnnx(targetDir) != null
        } catch (e: Exception) {
            Log.e(TAG, "Voice download failed ($url): ${e.message}")
            targetDir.deleteRecursively()
            false
        }
    }

    private suspend fun transcribeOfflineWhisper(pcm: ShortArray): String {
        val recognizer = sherpaStt ?: return ""
        if (!isNativeHandleValid(recognizer)) return ""
        val samples = FloatArray(pcm.size) { i -> (pcm[i] / 32768.0f).coerceIn(-1f, 1f) }
        return nativeMutex.withLock {
            val stream = runCatching { recognizer.createStream() }.getOrNull() ?: return@withLock ""
            try {
                if (!isNativeHandleValid(stream)) return@withLock ""
                stream.acceptWaveform(samples, 16000)
                recognizer.decode(stream)
                recognizer.getResult(stream).text.trim()
            } catch (e: Throwable) {
                Log.e(TAG, "Offline Whisper decode error: ${e.message}")
                ""
            } finally {
                runCatching { stream.release() }
            }
        }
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

        val engine = sherpaTts
        if (engine == null || !isNativeHandleValid(engine)) {
            if (fallbackReady) {
                RadioCommander.setAudioDucked(true)
                val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
                runCatching { fallbackTts?.speak(clean, TextToSpeech.QUEUE_FLUSH, params, "joi_fb") }
                delay((clean.length * 65L).coerceIn(900L, 4000L))
                RadioCommander.setAudioDucked(false)
            }
            return
        }

        setBusyState(true)
        RadioCommander.setAudioDucked(true)
        try {
            val generated = nativeMutex.withLock {
                runCatching { engine.generate(text = clean, sid = 0, speed = 0.94f) }.getOrNull()
            }
            if (generated != null && generated.samples.isNotEmpty() && generated.sampleRate > 0) {
                playHolographicPcm(generated.samples, generated.sampleRate, withChime)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Sherpa TTS error: ${e.message}")
        } finally {
            RadioCommander.setAudioDucked(false)
            setBusyState(false)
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
            val echoed = air + delayBuf[dIdx] * 0.14f
            delayBuf[dIdx] = air
            dIdx = (dIdx + 1) % delayLen

            out[chimeLen + i] = ((echoed * 1.15f).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        return out
    }

    fun triggerInteractiveListen(ctx: Context, onTranscript: ((String) -> Unit)? = null) {
        if (isBusyListeningOrSpeaking) return
        val appContext = ctx.applicationContext
        scope.launch {
            if (sherpaStt == null) {
                RadioCommander.updateStatus("INICJALIZACJA JOI", "Pobieranie modeli offline w toku — poczekaj na 100%...")
                ensureOfflineModelsReady(appContext)
                if (sherpaStt == null) return@launch
            }

            setBusyState(true)
            RadioCommander.setAudioDucked(true)
            RadioCommander.updateStatus("JOI SŁUCHA (OFFLINE)", "Powiedz stację, podcast lub głośność...")
            try {
                val pcm = recordVoiceCommandPcm(maxDurationMs = 4600L)
                if (pcm == null || pcm.size < 3200) {
                    RadioCommander.updateStatus(RadioCommander.channelTitle, "Nie wykryto głosu — spróbuj ponownie.")
                    return@launch
                }
                RadioCommander.updateStatus("JOI ANALIZUJE", "Przetwarzanie lokalne K-2049...")
                processCapturedPcmOffline(pcm, requireWakeWord = false, onTranscript = onTranscript)
            } catch (e: Throwable) {
                Log.e(TAG, "Listen error: ${e.message}")
            } finally {
                RadioCommander.setAudioDucked(false)
                setBusyState(false)
            }
        }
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

    suspend fun handleStandbyBurstPcm(ctx: Context, pcm: ShortArray) {
        if (isBusyListeningOrSpeaking || sherpaStt == null) return
        setBusyState(true)
        try {
            processCapturedPcmOffline(pcm, requireWakeWord = true, onTranscript = null)
        } catch (_: Throwable) {
        } finally {
            RadioCommander.setAudioDucked(false)
            setBusyState(false)
        }
    }

    private suspend fun processCapturedPcmOffline(
        pcm: ShortArray,
        requireWakeWord: Boolean,
        onTranscript: ((String) -> Unit)?
    ) {
        val transcript = transcribeOfflineWhisper(pcm)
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
                val followPcm = recordVoiceCommandPcm(maxDurationMs = 4500L)
                if (followPcm != null && followPcm.size >= 3200) {
                    val nextText = transcribeOfflineWhisper(followPcm)
                    if (nextText.length >= 2) {
                        onTranscript?.invoke(nextText)
                        executeLocalNlu(nextText)
                    }
                }
                return
            }
        }

        onTranscript?.invoke(transcript)
        executeLocalNlu(transcript)
    }

    private suspend fun executeLocalNlu(userText: String) {
        val decision = analyzePolishIntentOffline(userText)
        RadioCommander.applyJoiDecision(decision)
        if (decision.reply.isNotBlank()) {
            RadioCommander.updateStatus(RadioCommander.channelTitle, "Joi: ${decision.reply}")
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
                "Jestem Joi, Twoją lokalną holograficzną asystentką pokładową. Działam bezpiecznie w pamięci telefonu."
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
        return JoiDecision("chat", "", -1, bladeRunnerReplies[Random.nextInt(bladeRunnerReplies.size)])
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
        val units = arrayOf("zero", "jeden", "dwa", "trzy", "cztery", "pięć", "sześć", "siedem", "osiem", "dziewięć")
        val teens = arrayOf("dziesięć", "jedenaście", "dwanaście", "trzynaście", "czternaście", "piętnaście", "szesnaście", "siedemnaście", "osiemnaście", "dziewiętnaście")
        val tens = arrayOf("", "dziesięć", "dwadzieścia", "trzydzieści", "czterdzieści", "pięćdziesiąt", "sześćdziesiąt", "siedemdziesiąt", "osiemdziesiąt", "dziewięćdziesiąt")
        return when {
            n == 100 -> "sto"
            n in 0..9 -> units[n]
            n in 10..19 -> teens[n - 10]
            n in 20..99 -> {
                val t = tens[n / 10]
                val u = n % 10
                if (u == 0) t else "$t ${units[u]}"
            }
            else -> n.toString()
        }
    }

    private fun recordVoiceCommandPcm(maxDurationMs: Long): ShortArray? {
        val sr = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sr,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (_: Throwable) {
            return null
        }

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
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
        var speechStarted = false
        var quietFrames = 0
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

                if (rms > 0.022f) {
                    speechStarted = true
                    quietFrames = 0
                } else if (speechStarted) {
                    quietFrames++
                    if (quietFrames >= 11) break
                }
            }
            runCatching { rec.stop() }
        } catch (_: Throwable) {
        } finally {
            runCatching { ns?.release() }
            runCatching { aec?.release() }
            runCatching { rec.release() }
        }
        return if (speechStarted) out.toShortArray() else null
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
            .replace(Regex("[^a-zA-ZąćęłńóśźżĄĆĘŁŃÓŚŹŻ0-9 .,?!-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
