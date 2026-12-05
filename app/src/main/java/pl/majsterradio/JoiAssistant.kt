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

    // Sprawdza zarowno wyciszenie w aplikacji (🔇), jak i wyciszenie dzwieku w ustawieniach telefonu!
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
            // Wymuszamy strumien MEDIA, aby TTS nigdy nie omijal wyciszenia glosnosci w ustawieniach systemu!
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
                pendingUtterances.put(uttId, deferred)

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
                    pendingUtterances.put(fallbackId, fbDef)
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
                mono.set(f, (sum / channels).coerceIn(-1f, 1f))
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
                val wakes = listOf("joi", "dzoj", "joy", "majster", "majstrze", "wlacz", "pusc", "glosn", "ciszej", "pauza", "stop", "nastepn")
                if (wakes.any { norm.contains(it) } || Catalog.radios.any { r -> r.keywords.any { norm.contains(it) } } || Catalog.podcasts.any { p -> p.keywords.any { norm.contains(it) } }) {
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

                val recIntent = Intent(Recogniz
