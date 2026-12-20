package pl.majsterradio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CoroutineScope
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Silnik głosu Joi K-2049 („Ana de Armas PL”):
 * 1) Automatyczny dobór najcieplejszego polskiego głosu żeńskiego Neural/WaveNet w Google TTS,
 * 2) Synteza do WAV + filmowy procesor akustyczny Emanator DSP (ciepły dół, miękka góra,
 *    subtelna przestrzeń hologramu, pre-roll 110 ms pod słuchawki BT A2DP, realna fala RMS),
 * 3) Opcjonalny tryb klonu głosu AI 1:1 (ElevenLabs Flash v2.5 Multilingual PL) z trwałym cache'em MP3,
 * 4) Syntezowany 4-nutowy sygnał Emanatora z filmu Blade Runner 2049 (B4 - D5 - F#5 - E5).
 */
object JoiVoiceEngine {

    private const val TAG = "JoiVoiceEngine"
    private const val PREF_VOICE_CFG = "k2049_joi_voice_engine_v1"
    private const val KEY_ELEVEN_API_KEY = "eleven_api_key"
    private const val KEY_ELEVEN_VOICE_ID = "eleven_voice_id"
    private const val KEY_CLOUD_VOICE_ENABLED = "cloud_voice_enabled"
    private const val KEY_EMANATOR_DSP_ENABLED = "emanator_dsp_enabled"
    private const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var appCtx: Context? = null
    private var tts: TextToSpeech? = null

    @Volatile var isReady: Boolean = false
        private set

    @Volatile var selectedVoiceSummary: String = "Inicjalizacja..."
        private set

    private var activeAudioTrack: AudioTrack? = null
    private var activeMediaPlayer: MediaPlayer? = null
    private var playbackJob: Job? = null
    private val pendingSynthCallbacks = ConcurrentHashMap<String, (Boolean, File) -> Unit>()

    private val maleVoiceMarkers = listOf(
        "jmk", "bmg", "male", "meski", "męski", "krzysztof", "marek", "adam", "piotr", "tomasz"
    )
    private val preferredFemaleMarkers = listOf(
        "oda", "zof", "sfg", "f00", "female", "zenska", "żeńska", "aja", "ewa", "agnieszka", "maja"
    )

    private data class PcmWavData(
        val sampleRate: Int,
        val samples: ShortArray
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appCtx = app
        if (tts != null) return

        tts = TextToSpeech(app, { status ->
            if (status == TextToSpeech.SUCCESS) {
                configureEngine(tts)
            } else {
                tts = TextToSpeech(app) { fallbackStatus ->
                    if (fallbackStatus == TextToSpeech.SUCCESS) configureEngine(tts)
                    else isReady = false
                }
            }
        }, GOOGLE_TTS_PACKAGE)
    }

    private fun configureEngine(engine: TextToSpeech?) {
        if (engine == null) return
        val plLocale = Locale.forLanguageTag("pl-PL")
        val langRes = engine.setLanguage(plLocale)
        isReady = langRes != TextToSpeech.LANG_MISSING_DATA && langRes != TextToSpeech.LANG_NOT_SUPPORTED

        // Prozodia inspirowana filmową Joi: spokojniejsza, ciepła, blisko mikrofonu
        engine.setSpeechRate(0.93f)
        engine.setPitch(0.96f)
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )

        selectBestPolishFemaleVoice(engine)

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                val id = utteranceId ?: return
                pendingSynthCallbacks.remove(id)?.let { cb ->
                    val f = synthTempFile(id)
                    cb(f.exists() && f.length() > 128L, f)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                val id = utteranceId ?: return
                pendingSynthCallbacks.remove(id)?.invoke(false, synthTempFile(id))
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                val id = utteranceId ?: return
                pendingSynthCallbacks.remove(id)?.invoke(false, synthTempFile(id))
            }
        })
    }

    private fun selectBestPolishFemaleVoice(engine: TextToSpeech) {
        runCatching {
            val allVoices = engine.voices ?: return
            val polishVoices = allVoices.filter { v ->
                v.locale?.language?.equals("pl", ignoreCase = true) == true
            }
            if (polishVoices.isEmpty()) {
                selectedVoiceSummary = "Domyślny głos pl-PL"
                return
            }

            val best: Voice? = polishVoices.maxByOrNull { v ->
                val nameLow = v.name.lowercase(Locale.ROOT)
                var score = 0
                if (maleVoiceMarkers.any { nameLow.contains(it) }) score -= 600
                if (preferredFemaleMarkers.any { nameLow.contains(it) }) score += 160
                score += when (v.quality) {
                    Voice.QUALITY_VERY_HIGH -> 110
                    Voice.QUALITY_HIGH -> 75
                    Voice.QUALITY_NORMAL -> 30
                    else -> 0
                }
                if (!v.isNetworkConnectionRequired) score += 35
                if (v.latency <= Voice.LATENCY_LOW) score += 15
                score
            }

            if (best != null) {
                engine.voice = best
                selectedVoiceSummary = "Neural PL (${best.name.substringAfterLast('-')})"
            }
        }
    }

    // =========================================================================
    // KONFIGURACJA KLONU GŁOSU AI (ELEVENLABS FLASH v2.5 + CACHE) I EMANATOR DSP
    // =========================================================================

    fun isEmanatorDspEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREF_VOICE_CFG, Context.MODE_PRIVATE)
            .getBoolean(KEY_EMANATOR_DSP_ENABLED, true)

    fun setEmanatorDspEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREF_VOICE_CFG, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_EMANATOR_DSP_ENABLED, enabled).apply()
    }

    fun isCloudVoiceConfigured(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREF_VOICE_CFG, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_CLOUD_VOICE_ENABLED, false) &&
            prefs.getString(KEY_ELEVEN_API_KEY, "").orEmpty().length > 10 &&
            prefs.getString(KEY_ELEVEN_VOICE_ID, "").orEmpty().length > 5
    }

    fun saveCloudVoiceConfig(context: Context, apiKey: String, voiceId: String, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREF_VOICE_CFG, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ELEVEN_API_KEY, apiKey.trim())
            .putString(KEY_ELEVEN_VOICE_ID, voiceId.trim())
            .putBoolean(KEY_CLOUD_VOICE_ENABLED, enabled)
            .apply()
    }

    fun getCloudVoiceCredentials(context: Context): Triple<String, String, Boolean> {
        val p = context.applicationContext.getSharedPreferences(PREF_VOICE_CFG, Context.MODE_PRIVATE)
        return Triple(
            p.getString(KEY_ELEVEN_API_KEY, "").orEmpty(),
            p.getString(KEY_ELEVEN_VOICE_ID, "").orEmpty(),
            p.getBoolean(KEY_CLOUD_VOICE_ENABLED, false)
        )
    }

    fun clearCachedCloudAudio(context: Context): Int {
        val dir = File(context.applicationContext.filesDir, "joi_voice_cache")
        val files = dir.listFiles() ?: return 0
        var removed = 0
        files.forEach { if (it.delete()) removed++ }
        return removed
    }

    fun getCachedCloudPhrasesCount(context: Context): Int {
        val dir = File(context.applicationContext.filesDir, "joi_voice_cache")
        return dir.listFiles()?.size ?: 0
    }

    // =========================================================================
    // ODTWARZANIE GŁOSU JOI (CLOUD AI CACHE -> LOKALNY NEURAL + EMANATOR DSP)
    // =========================================================================

    fun stopSpeaking() {
        playbackJob?.cancel()
        playbackJob = null
        pendingSynthCallbacks.clear()
        runCatching { tts?.stop() }
        runCatching {
            activeAudioTrack?.pause()
            activeAudioTrack?.flush()
            activeAudioTrack?.release()
        }
        activeAudioTrack = null
        runCatching {
            activeMediaPlayer?.stop()
            activeMediaPlayer?.release()
        }
        activeMediaPlayer = null
    }

    fun speakJoi(
        context: Context,
        rawText: String,
        onStarted: () -> Unit,
        onVisualizerRms: (Float) -> Unit,
        onCompleted: () -> Unit
    ) {
        val app = context.applicationContext
        init(app)
        stopSpeaking()

        val shapedText = shapePolishIntonationForJoi(rawText)
        if (shapedText.isBlank()) {
            mainHandler.post { onCompleted() }
            return
        }

        playbackJob = ioScope.launch {
            if (isCloudVoiceConfigured(app)) {
                val mp3File = resolveOrFetchCloudVoiceMp3(app, shapedText)
                if (mp3File != null && mp3File.exists() && isActive) {
                    playCachedMp3WithEnvelope(mp3File, onStarted, onVisualizerRms, onCompleted)
                    return@launch
                }
            }

            val engine = tts
            if (engine == null || !isReady) {
                mainHandler.post { onCompleted() }
                return@launch
            }

            val uid = "joi_wav_${UUID.randomUUID().toString().take(8)}"
            val outWav = synthTempFile(uid)

            pendingSynthCallbacks[uid] = { ok, wavFile ->
                if (!ok) {
                    wavFile.delete()
                    mainHandler.post { onCompleted() }
                } else {
                    ioScope.launch {
                        playWavThroughEmanatorDsp(
                            wavFile = wavFile,
                            applyDsp = isEmanatorDspEnabled(app),
                            onStarted = onStarted,
                            onVisualizerRms = onVisualizerRms,
                            onCompleted = onCompleted
                        )
                    }
                }
            }

            val code = runCatching {
                engine.synthesizeToFile(shapedText, Bundle(), outWav, uid)
            }.getOrDefault(TextToSpeech.ERROR)

            if (code == TextToSpeech.ERROR) {
                pendingSynthCallbacks.remove(uid)
                outWav.delete()
                mainHandler.post { onCompleted() }
            }
        }
    }

    /**
     * Wygładza polską fonetykę skrótów radiowych i dodaje miękkie pauzy oddechowe w stylu Joi.
     */
    fun shapePolishIntonationForJoi(raw: String): String {
        return raw.trim()
            .replace("RMF FM", "er em ef, ef em", ignoreCase = true)
            .replace("RMF MAXX", "er em ef maks", ignoreCase = true)
            .replace("TOK FM", "tok ef em", ignoreCase = true)
            .replace("VOX FM", "woks ef em", ignoreCase = true)
            .replace("Radio 357", "Radio trzysta pięćdziesiąt siedem", ignoreCase = true)
            .replace("RNŚ", "Radio Nowy Świat")
            .replace(" — ", ", ")
            .replace(" • ", ", ")
            .replace(Regex("\\s+"), " ")
    }

    // =========================================================================
    // PROCESOR AKUSTYCZNY EMANATOR DSP + STREAMING PCM Z PRE-ROLLEM BLUETOOTH
    // =========================================================================

    private fun playWavThroughEmanatorDsp(
        wavFile: File,
        applyDsp: Boolean,
        onStarted: () -> Unit,
        onVisualizerRms: (Float) -> Unit,
        onCompleted: () -> Unit
    ) {
        val parsed = runCatching { readWavPcm16Mono(wavFile) }.getOrNull()
        wavFile.delete()
        if (parsed == null || parsed.samples.isEmpty()) {
            mainHandler.post { onCompleted() }
            return
        }

        val sr = parsed.sampleRate.coerceIn(16000, 48000)
        val processed = if (applyDsp) applyEmanatorVoiceCharacter(parsed.samples, sr) else parsed.samples

        // 110 ms ciszy rozbiegowej pod słuchawki Bluetooth A2DP, by nie ucinało początku „Tak, słucham?”
        val preRollSamples = (sr * 0.11f).toInt()
        val tailSamples = (sr * 0.06f).toInt()
        val finalPcm = ShortArray(preRollSamples + processed.size + tailSamples)
        System.arraycopy(processed, 0, finalPcm, preRollSamples, processed.size)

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
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()

        if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track?.release() }
            mainHandler.post { onCompleted() }
            return
        }

        activeAudioTrack = track
        mainHandler.post { onStarted() }

        try {
            track.play()
            val chunkSize = 1024
            var offset = 0
            while (offset < finalPcm.size && activeAudioTrack === track) {
                val count = min(chunkSize, finalPcm.size - offset)
                val written = track.write(finalPcm, offset, count)
                if (written <= 0) break

                var sumSq = 0.0
                for (i in 0 until written) {
                    val v = finalPcm[offset + i] / 32768.0
                    sumSq += v * v
                }
                val rms = (sqrt(sumSq / written).toFloat() * 3.6f).coerceIn(0.05f, 0.98f)
                mainHandler.post { onVisualizerRms(rms) }
                offset += written
            }
            runCatching { track.stop() }
        } catch (t: Throwable) {
            Log.w(TAG, "Emanator playback interrupted", t)
        } finally {
            if (activeAudioTrack === track) activeAudioTrack = null
            runCatching { track.release() }
            mainHandler.post {
                onVisualizerRms(0f)
                onCompleted()
            }
        }
    }

    /**
     * Nadaje syntetycznemu głosowi ciepłą, bliską barwę filmowego Emanatora K-2049:
     * 1) Ocieplenie niskiego środka (~240 Hz),
     * 2) Zmiękczenie cyfrowej szorstkości wysokiego pasma (one-pole de-harshing),
     * 3) Subtelne wczesne odbicie przestrzeni hologramu (~23 ms, mix 8.5%),
     * 4) Miękkie nasycenie (soft-limiter) chroniące przed przesterowaniem.
     */
    private fun applyEmanatorVoiceCharacter(input: ShortArray, sampleRate: Int): ShortArray {
        val out = ShortArray(input.size)
        val delaySamples = (sampleRate * 0.023f).toInt().coerceAtLeast(64)
        val delayLine = FloatArray(delaySamples)
        var dPos = 0

        var warmLow = 0f
        var smoothState = 0f
        val lowAlpha = (2.0 * PI * 240.0 / sampleRate).toFloat().coerceIn(0.02f, 0.18f)
        val smoothAlpha = 0.76f

        for (i in input.indices) {
            val x = input[i] / 32768f
            warmLow += lowAlpha * (x - warmLow)
            val warmed = x * 0.90f + warmLow * 0.28f
            smoothState = smoothAlpha * warmed + (1f - smoothAlpha) * smoothState

            val delayed = delayLine[dPos]
            delayLine[dPos] = smoothState + delayed * 0.14f
            dPos = (dPos + 1) % delaySamples

            val mixed = smoothState * 0.93f + delayed * 0.085f
            val softLimited = mixed / (1f + abs(mixed) * 0.22f)
            out[i] = (softLimited * 31500f).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun readWavPcm16Mono(file: File): PcmWavData? {
        val bytes = file.readBytes()
        if (bytes.size < 44) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte()) return null

        var pos = 12
        var sampleRate = 24000
        var channels = 1
        var dataOffset = -1
        var dataSize = 0

        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(pos + 4)
            val bodyStart = pos + 8
            if (chunkSize < 0 || bodyStart > bytes.size) break

            if (id == "fmt " && chunkSize >= 16 && bodyStart + 16 <= bytes.size) {
                channels = buf.getShort(bodyStart + 2).toInt().coerceAtLeast(1)
                sampleRate = buf.getInt(bodyStart + 4)
            } else if (id == "data") {
                dataOffset = bodyStart
                dataSize = min(chunkSize, bytes.size - bodyStart)
                break
            }
            pos = bodyStart + chunkSize + (chunkSize and 1)
        }

        if (dataOffset < 0 || dataSize < 4) return null
        val frameBytes = 2 * channels
        val frames = dataSize / frameBytes
        val pcm = ShortArray(frames)
        var readPtr = dataOffset
        for (f in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) {
                sum += buf.getShort(readPtr + c * 2).toInt()
            }
            pcm[f] = (sum / channels).toShort()
            readPtr += frameBytes
        }
        return PcmWavData(sampleRate = sampleRate, samples = pcm)
    }

    // =========================================================================
    // KLIENT KLONU GŁOSU AI 1:1 (ELEVENLABS FLASH v2.5 PL) + TRWAŁY CACHE MP3
    // =========================================================================

    private fun resolveOrFetchCloudVoiceMp3(context: Context, text: String): File? {
        val (apiKey, voiceId, enabled) = getCloudVoiceCredentials(context)
        if (!enabled || apiKey.isBlank() || voiceId.isBlank()) return null

        val cacheDir = File(context.applicationContext.filesDir, "joi_voice_cache").apply { mkdirs() }
        val hash = sha256Short("$voiceId|${text.lowercase(Locale("pl", "PL"))}")
        val cachedFile = File(cacheDir, "joi_$hash.mp3")
        if (cachedFile.exists() && cachedFile.length() > 256L) {
            return cachedFile
        }
        if (!RadioCommander.hasActiveInternet(context)) return null

        return try {
            val endpoint = URL("https://api.elevenlabs.io/v1/text-to-speech/$voiceId?output_format=mp3_44100_128")
            val payload = JSONObject().apply {
                put("text", text)
                put("model_id", "eleven_flash_v2_5")
                put("language_code", "pl")
                put("voice_settings", JSONObject().apply {
                    put("stability", 0.46)
                    put("similarity_boost", 0.88)
                    put("style", 0.22)
                    put("use_speaker_boost", true)
                })
            }.toString().toByteArray(Charsets.UTF_8)

            val conn = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4500
                readTimeout = 7500
                doInput = true
                doOutput = true
                setRequestProperty("xi-api-key", apiKey)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "audio/mpeg")
            }

            conn.outputStream.use { it.write(payload) }
            if (conn.responseCode in 200..299) {
                val temp = File(cacheDir, "tmp_$hash.mp3")
                conn.inputStream.use { input ->
                    temp.outputStream().use { out -> input.copyTo(out) }
                }
                if (temp.length() > 256L) {
                    temp.renameTo(cachedFile)
                    return cachedFile
                }
                temp.delete()
            }
            conn.disconnect()
            null
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun playCachedMp3WithEnvelope(
        mp3File: File,
        onStarted: () -> Unit,
        onVisualizerRms: (Float) -> Unit,
        onCompleted: () -> Unit
    ) {
        var finished = false
        val mp = MediaPlayer()
        activeMediaPlayer = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(mp3File.absolutePath)
            mp.setOnCompletionListener { finished = true }
            mp.setOnErrorListener { _, _, _ ->
                finished = true
                true
            }
            mp.prepare()
            mainHandler.post { onStarted() }
            mp.start()

            var tick = 0
            while (!finished && activeMediaPlayer === mp && mp.isPlaying) {
                val env = (0.28f + 0.44f * abs(sin(tick * 0.51)).toFloat() +
                    0.18f * abs(sin(tick * 1.19)).toFloat()).coerceIn(0.12f, 0.94f)
                mainHandler.post { onVisualizerRms(env) }
                tick++
                delay(50L)
            }
        } catch (_: Throwable) {
        } finally {
            if (activeMediaPlayer === mp) activeMediaPlayer = null
            runCatching { mp.release() }
            mainHandler.post {
                onVisualizerRms(0f)
                onCompleted()
            }
        }
    }

    // =========================================================================
    // FILMOWY DZWONEK EMANATORA K-2049 (4 NUTY: B4 - D5 - F#5 - E5)
    // =========================================================================

    fun playEmanatorChime() {
        ioScope.launch {
            runCatching {
                val sr = 24000
                val notesHz = floatArrayOf(493.88f, 587.33f, 739.99f, 659.25f)
                val noteDurSec = 0.085f
                val noteSamples = (sr * noteDurSec).toInt()
                val tailSamples = (sr * 0.14f).toInt()
                val preRoll = (sr * 0.05f).toInt()
                val total = preRoll + notesHz.size * noteSamples + tailSamples
                val pcm = ShortArray(total)

                for (nIdx in notesHz.indices) {
                    val freq = notesHz[nIdx]
                    val startIdx = preRoll + nIdx * noteSamples
                    val span = noteSamples + tailSamples
                    for (i in 0 until span) {
                        val pos = startIdx + i
                        if (pos >= total) break
                        val t = i.toFloat() / sr.toFloat()
                        val attack = (i.toFloat() / (sr * 0.008f)).coerceIn(0f, 1f)
                        val decay = exp(-t * 13.5).toFloat()
                        val sample = (sin(2.0 * PI * freq * t) * 0.75 +
                            sin(2.0 * PI * freq * 2.0 * t) * 0.25).toFloat()
                        val mixed = pcm[pos] + (sample * attack * decay * 9200f).toInt()
                        pcm[pos] = mixed.coerceIn(-32767, 32767).toShort()
                    }
                }
                playShortPcmOneShot(pcm, sr)
            }
        }
    }

    fun playSoftMicOpenPulse() {
        ioScope.launch {
            runCatching {
                val sr = 24000
                val len = (sr * 0.075f).toInt()
                val pcm = ShortArray(len)
                for (i in 0 until len) {
                    val t = i.toFloat() / sr.toFloat()
                    val env = sin(PI * i.toDouble() / len.toDouble()).toFloat()
                    pcm[i] = (sin(2.0 * PI * 880.0 * t).toFloat() * env * 5200f).toInt().toShort()
                }
                playShortPcmOneShot(pcm, sr)
            }
        }
    }

    private fun playShortPcmOneShot(pcm: ShortArray, sampleRate: Int) {
        val byteLen = pcm.size * 2
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(byteLen.coerceAtLeast(2048))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()

        track.write(pcm, 0, pcm.size)
        track.play()
        Thread.sleep((pcm.size * 1000L / sampleRate) + 70L)
        runCatching {
            track.stop()
            track.release()
        }
    }

    private fun synthTempFile(uid: String): File {
        val dir = appCtx?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        return File(dir, "$uid.wav")
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(10).joinToString("") { "%02x".format(it) }
    }
}
