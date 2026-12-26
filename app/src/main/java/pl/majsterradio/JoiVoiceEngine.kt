package pl.majsterradio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
 * Silnik głosu i sygnałów dźwiękowych JOI 4.0 (100% lokalny, bez zewnętrznych kluczy API):
 * 1) Ciepły polski głos żeński Neural/WaveNet + filmowy procesor Emanator DSP,
 * 2) Twardy routing Bluetooth A2DP / BLE / Wired (`setPreferredDevice` + oczekiwanie na wyjście z HFP/SCO),
 *    dzięki czemu odpowiedź Joi po komendzie ze słuchawek nigdy nie ucieka na głośnik smartfona,
 * 3) Logika sygnałów wywołania:
 *    - Słuchawki: za każdym razem syntetyczny 4-nutowy akord Emanatora,
 *    - Samochód (Android Auto): na powitanie oryginalny `res/raw/joi_startup.mp3`, potem w trasie syntetyczny akord,
 *    - Smartfon: pierwsze wywołanie po uruchomieniu aplikacji gra oryginalny `joi_startup.mp3`, a kolejne syntetyczny akord.
 */
object JoiVoiceEngine {

    private const val TAG = "JoiVoiceEngine"
    private const val PREF_VOICE_CFG = "k2049_joi_voice_engine_v1"
    private const val KEY_EMANATOR_DSP_ENABLED = "emanator_dsp_enabled"
    private const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"
    private const val RAW_STARTUP_RESOURCE_NAME = "joi_startup"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var appCtx: Context? = null
    private var tts: TextToSpeech? = null

    @Volatile var isReady: Boolean = false
        private set

    @Volatile var selectedVoiceSummary: String = "Inicjalizacja..."
        private set

    /**
     * Pilnuje, aby w trybie smartfona (bez słuchawek i poza Android Auto) oryginalny
     * plik `joi_startup.mp3` zagrał tylko przy pierwszym wywołaniu od uruchomienia aplikacji.
     */
    @Volatile private var hasPlayedPhoneOriginalStartupInProcess: Boolean = false

    /**
     * Znacznik czasu ostatniego zamknięcia profilu mikrofonu BT (SCO / MODE_IN_COMMUNICATION),
     * wykorzystywany do odczekania na pełny powrót słuchawek do profilu stereo A2DP.
     */
    @Volatile private var lastBtMicClosedElapsedMs: Long = 0L

    private var activeAudioTrack: AudioTrack? = null
    private var activePromptPlayer: MediaPlayer? = null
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

    /**
     * Rejestruje moment zamknięcia mikrofonu Bluetooth HFP/SCO przez JoiAssistant,
     * aby odpowiedź głosowa zaczekała na stabilny powrót kanału A2DP słuchawek.
     */
    fun noteBluetoothMicClosed() {
        lastBtMicClosedElapsedMs = SystemClock.elapsedRealtime()
    }

    /**
     * Zachowane dla pełnej kompatybilności sygnatur (JOI 4.0 działa w 100% lokalnie bez kluczy API).
     */
    fun isCloudVoiceConfigured(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun isEmanatorDspEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREF_VOICE_CFG, Context.MODE_PRIVATE)
            .getBoolean(KEY_EMANATOR_DSP_ENABLED, true)

    fun setEmanatorDspEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREF_VOICE_CFG, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_EMANATOR_DSP_ENABLED, enabled).apply()
    }

    private fun configureEngine(engine: TextToSpeech?) {
        if (engine == null) return
        val plLocale = Locale.forLanguageTag("pl-PL")
        val langRes = engine.setLanguage(plLocale)
        isReady = langRes != TextToSpeech.LANG_MISSING_DATA && langRes != TextToSpeech.LANG_NOT_SUPPORTED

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
    // ROUTING SŁUCHAWEK BLUETOOTH / PRZEWODOWYCH (NAPRAWA UCIEKANIA NA GŁOŚNIK)
    // =========================================================================

    /**
     * Zwraca aktywne wyjście słuchawkowe (Bluetooth A2DP, BLE Headset/Audio lub słuchawki przewodowe/USB),
     * z wyłączeniem trybu samochodowego Android Auto.
     */
    fun findConnectedHeadsetOutputDevice(context: Context): AudioDeviceInfo? {
        if (RadioCommander.isCarUiMode(context) || MajsterCarCoPilotEngine.isCarSessionConnected) {
            return null
        }
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
                ?: outputs.firstOrNull {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
                }
                ?: outputs.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Wymusza wyjście z trybu rozmowy SCO/HFP i czeka (maks. ~900 ms) aż słuchawki Bluetooth
     * zgłoszą gotowy profil muzyczny A2DP/BLE, po czym zwraca docelowy obiekt AudioDeviceInfo.
     */
    private fun prepareAndAwaitHeadsetOutputBlocking(context: Context): AudioDeviceInfo? {
        if (RadioCommander.isCarUiMode(context) || MajsterCarCoPilotEngine.isCarSessionConnected) {
            return null
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        var forcedCloseNow = false

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am.communicationDevice != null) {
                am.clearCommunicationDevice()
                forcedCloseNow = true
            }
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoOn) {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
                forcedCloseNow = true
            }
            if (am.mode != AudioManager.MODE_NORMAL) {
                am.mode = AudioManager.MODE_NORMAL
                forcedCloseNow = true
            }
        }
        if (forcedCloseNow) {
            lastBtMicClosedElapsedMs = SystemClock.elapsedRealtime()
        }

        val headsetExpected = JoiHeadsetDetector.isHeadsetWithMicConnected(context) ||
            findConnectedHeadsetOutputDevice(context) != null
        if (!headsetExpected) return null

        // Po zamknięciu mikrofonu BT słuchawki potrzebują ok. 620-850 ms na otwarcie strumienia A2DP
        val minSettleAfterScoMs = 680L
        val sinceScoClose = SystemClock.elapsedRealtime() - lastBtMicClosedElapsedMs
        if (sinceScoClose in 0L until minSettleAfterScoMs) {
            runCatching { Thread.sleep(minSettleAfterScoMs - sinceScoClose) }
        }

        var attempt = 0
        var outDev = findConnectedHeadsetOutputDevice(context)
        while (outDev == null && attempt < 6) {
            runCatching { Thread.sleep(65L) }
            outDev = findConnectedHeadsetOutputDevice(context)
            attempt++
        }
        return outDev
    }

    // =========================================================================
    // LOGIKA SYGNAŁÓW STARTOWYCH (ORYGINALNY MP3 vs SYNTETYCZNY AKORD EMANATORA)
    // =========================================================================

    /**
     * Odtwarza odpowiedni sygnał wywołania Joi zgodnie z kontekstem urządzenia i wywołuje [onFinished]
     * dopiero po wybrzmieniu dźwięku (aby SpeechRecognizer nie uciął ani nie nagrał dżingla):
     * - Słuchawki (`isHeadsetRoute == true`): ZAWSZE syntetyczny akord Emanatora.
     * - Samochód (`isCarRoute == true`): podczas wywołania komendy ZAWSZE syntetyczny akord Emanatora.
     * - Smartfon: PIERWSZE wywołanie po uruchomieniu aplikacji gra oryginalny `joi_startup.mp3`,
     *   a każde kolejne wywołanie gra syntetyczny akord Emanatora.
     */
    fun playActivationPrompt(
        context: Context,
        isHeadsetRoute: Boolean,
        isCarRoute: Boolean,
        onFinished: () -> Unit
    ) {
        val app = context.applicationContext
        appCtx = app
        stopPromptPlayerOnly()

        val shouldUseOriginalMp3 = !isHeadsetRoute &&
            !isCarRoute &&
            !hasPlayedPhoneOriginalStartupInProcess &&
            resolveRawStartupResId(app) != 0

        if (shouldUseOriginalMp3) {
            hasPlayedPhoneOriginalStartupInProcess = true
            playRawStartupMp3Internal(app, routeToHeadset = false, onFinished = onFinished)
        } else {
            ioScope.launch {
                playEmanatorChimeBlocking(app)
                mainHandler.post { onFinished() }
            }
        }
    }

    /**
     * Odtwarza oryginalny dźwięk powitalny `res/raw/joi_startup.mp3` przy starcie Android Auto
     * (z bezpiecznym fallbackiem do syntetycznego akordu, jeśli plik MP3 nie został jeszcze dodany do res/raw).
     */
    fun playCarWelcomeStartupSound(context: Context, onFinished: (() -> Unit)? = null) {
        val app = context.applicationContext
        appCtx = app
        stopPromptPlayerOnly()

        if (resolveRawStartupResId(app) != 0) {
            playRawStartupMp3Internal(app, routeToHeadset = false) {
                onFinished?.invoke()
            }
        } else {
            ioScope.launch {
                playEmanatorChimeBlocking(app)
                if (onFinished != null) {
                    mainHandler.post { onFinished() }
                }
            }
        }
    }

    private fun resolveRawStartupResId(context: Context): Int =
        runCatching {
            context.resources.getIdentifier(RAW_STARTUP_RESOURCE_NAME, "raw", context.packageName)
        }.getOrDefault(0)

    private fun playRawStartupMp3Internal(
        context: Context,
        routeToHeadset: Boolean,
        onFinished: () -> Unit
    ) {
        val resId = resolveRawStartupResId(context)
        if (resId == 0) {
            ioScope.launch {
                playEmanatorChimeBlocking(context)
                mainHandler.post { onFinished() }
            }
            return
        }

        ioScope.launch {
            val preferredOut = if (routeToHeadset) prepareAndAwaitHeadsetOutputBlocking(context) else null
            mainHandler.post {
                var callbackFired = false
                val finishOnce = {
                    if (!callbackFired) {
                        callbackFired = true
                        stopPromptPlayerOnly()
                        onFinished()
                    }
                }

                val afd = runCatching { context.resources.openRawResourceFd(resId) }.getOrNull()
                if (afd == null) {
                    ioScope.launch {
                        playEmanatorChimeBlocking(context)
                        mainHandler.post { finishOnce() }
                    }
                    return@post
                }

                try {
                    val mp = MediaPlayer()
                    activePromptPlayer = mp
                    mp.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    runCatching { afd.close() }
                    if (preferredOut != null) {
                        runCatching { mp.setPreferredDevice(preferredOut) }
                    }
                    mp.setOnCompletionListener { finishOnce() }
                    mp.setOnErrorListener { _, _, _ ->
                        finishOnce()
                        true
                    }
                    mp.prepare()
                    val safeMaxWaitMs = (mp.duration.coerceIn(1_200, 6_500) + 350).toLong()
                    mp.start()
                    mainHandler.postDelayed({ finishOnce() }, safeMaxWaitMs)
                } catch (_: Throwable) {
                    runCatching { afd.close() }
                    finishOnce()
                }
            }
        }
    }

    private fun stopPromptPlayerOnly() {
        val mp = activePromptPlayer
        activePromptPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
            }
            runCatching { mp.release() }
        }
    }

    // =========================================================================
    // MÓWIENIE GŁOSEM JOI (LOKALNY NEURAL PL + EMANATOR DSP + LOCK SŁUCHAWEK BT)
    // =========================================================================

    fun stopSpeaking() {
        playbackJob?.cancel()
        playbackJob = null
        pendingSynthCallbacks.clear()
        stopPromptPlayerOnly()
        runCatching { tts?.stop() }
        runCatching {
            activeAudioTrack?.pause()
            activeAudioTrack?.flush()
            activeAudioTrack?.release()
        }
        activeAudioTrack = null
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
                            context = app,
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

    private fun playWavThroughEmanatorDsp(
        context: Context,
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

        // Przed utworzeniem AudioTrack czekamy na pełne przełączenie słuchawek z HFP/SCO na A2DP
        val targetHeadsetDevice = prepareAndAwaitHeadsetOutputBlocking(context)

        val sr = parsed.sampleRate.coerceIn(16000, 48000)
        val processed = if (applyDsp) applyEmanatorVoiceCharacter(parsed.samples, sr) else parsed.samples

        // Dłuższy pre-roll ciszy (185 ms) dla słuchawek BT gwarantuje brak ucięcia pierwszej sylaby
        val preRollSec = if (targetHeadsetDevice != null) 0.185f else 0.09f
        val preRollSamples = (sr * preRollSec).toInt()
        val tailSamples = (sr * 0.07f).toInt()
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

        // Twarde przypięcie wyjścia do słuchawek — odpowiedź nigdy nie pójdzie na głośnik telefonu!
        if (targetHeadsetDevice != null) {
            runCatching { track.setPreferredDevice(targetHeadsetDevice) }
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
    // SYNTETYCZNY 4-NUTOWY AKORD EMANATORA (B4 - D5 - F#5 - E5)
    // =========================================================================

    fun playEmanatorChime() {
        val ctx = appCtx ?: RadioCommander.appContext
        ioScope.launch {
            playEmanatorChimeBlocking(ctx)
        }
    }

    private fun playEmanatorChimeBlocking(context: Context?) {
        runCatching {
            val sr = 24000
            val notesHz = floatArrayOf(493.88f, 587.33f, 739.99f, 659.25f)
            val noteDurSec = 0.085f
            val noteSamples = (sr * noteDurSec).toInt()
            val tailSamples = (sr * 0.14f).toInt()
            val preRoll = (sr * 0.06f).toInt()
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
            val headsetOut = if (context != null) findConnectedHeadsetOutputDevice(context) else null
            playShortPcmOneShot(pcm, sr, headsetOut)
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
                val ctx = appCtx ?: RadioCommander.appContext
                val headsetOut = if (ctx != null) findConnectedHeadsetOutputDevice(ctx) else null
                playShortPcmOneShot(pcm, sr, headsetOut)
            }
        }
    }

    private fun playShortPcmOneShot(
        pcm: ShortArray,
        sampleRate: Int,
        preferredDevice: AudioDeviceInfo? = null
    ) {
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

        if (preferredDevice != null) {
            runCatching { track.setPreferredDevice(preferredDevice) }
        }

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
}
