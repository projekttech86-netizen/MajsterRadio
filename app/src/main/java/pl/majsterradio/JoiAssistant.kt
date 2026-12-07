```kotlin
package pl.majsterradio

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.PresetReverb
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import android.util.Xml
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.StringReader
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

object JoiAssistant {

    private const val TAG = "JoiAssistant"
    private const val SELECTION_TTL_MS = 180_000L
    private const val FEED_CACHE_TTL_MS = 600_000L
    private const val MAX_PODCAST_TIME_SEC = 36_000L // do 10 godzin odcinka

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val speechMutex = Mutex()
    private val uttCounter = AtomicInteger(1)
    private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val diacriticsRegex = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val warsawZone: ZoneId = ZoneId.of("Europe/Warsaw")

    private var appCtx: Context? = null
    private var ttsEngine: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var activeRecognizer: SpeechRecognizer? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var abortSpeechFlag = false

    private val voiceSessionActive = AtomicBoolean(false)
    @Volatile private var btScoRoutingActive = false

    @Volatile var isBusyListeningOrSpeaking: Boolean = false
        private set

    data class JoiDecision(
        val action: String,
        val target: String,
        val volume: Int,
        val reply: String
    )

    private data class DatedEpisode(
        val episode: EpisodeItem,
        val pubLocalDate: LocalDate?,
        val feedOrderIndex: Int
    )

    private data class CachedDatedFeed(
        val fetchedAtMs: Long,
        val items: List<DatedEpisode>
    )

    private data class DateRangeFilter(
        val startDate: LocalDate,
        val endDate: LocalDate,
        val spokenRangeLabel: String
    )

    private data class PendingEpisodeSelection(
        val preset: PodcastPreset,
        val choices: List<DatedEpisode>,
        val createdAtMs: Long,
        var retryUsed: Boolean = false
    )

    private data class PendingChannelSelection(
        val createdAtMs: Long,
        var retryUsed: Boolean = false
    )

    private data class TurnOutcome(
        val shouldListenFollowUp: Boolean = false,
        val followUpPromptBanner: String = ""
    )

    private val datedFeedCache = ConcurrentHashMap<String, CachedDatedFeed>()
    @Volatile private var pendingEpisodeSelection: PendingEpisodeSelection? = null
    @Volatile private var pendingChannelSelection: PendingChannelSelection? = null

    private val rfcDateFormatters: List<DateTimeFormatter> = listOf(
        DateTimeFormatter.RFC_1123_DATE_TIME,
        DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss Z", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss zzz", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm:ss Z", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("d MMM yyyy HH:mm:ss Z", Locale.ENGLISH)
    )

    private val shortRfcDateFormatters: List<DateTimeFormatter> = listOf(
        DateTimeFormatter.ofPattern("EEE, dd MMM yyyy", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("EEE, d MMM yyyy", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
    )

    private val podcastInflectedStems: Map<String, List<String>> = mapOf(
        "Astrofaza" to listOf("astrofaz", "kosmos"),
        "Radio Naukowe" to listOf("radio naukow", "radia naukow", "glowack"),
        "Dział Zagraniczny" to listOf("dzial zagraniczn", "dzialu zagraniczn", "zagraniczn", "okraszewsk"),
        "Przemek Górczyk" to listOf("gorczyk", "przemek gorczyk", "przemka gorczyk"),
        "Nauka. To Lubię" to listOf("nauka to lubi", "rozek", "rozka", "rozkowi", "tomasz rozek", "tomasza rozk"),
        "Szewko • Na Wschód" to listOf("szewk", "na wschod", "bliskiego wschodu"),
        "Wojciech Cejrowski" to listOf("cejrowsk", "dziki zachod", "dzikiego zachodu"),
        "SCE TV • Woźniak" to listOf("sce tv", "piotr wozniak", "piotra wozniak", "wozniak"),
        "Cyprian Majcher" to listOf("cyprian", "majcher", "majchr")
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
        if (!voiceSessionActive.get()) {
            RadioCommander.setAudioDucked(false)
            setBusyState(false)
        }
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

        startBluetoothHandsFreeSupervisor(ctx)
    }

    // ========================================================================
    // BEZPIECZNY MOSTEK BLUETOOTH HANDS-FREE (AKTYWNY TYLKO W TRYBIE NOIR)
    // Nie rusza Android Auto ani zwyklego stereo A2DP, gdy TRYB NOIR jest wylaczony!
    // ========================================================================

    private fun startBluetoothHandsFreeSupervisor(ctx: Context) {
        val mainHandler = Handler(Looper.getMainLooper())
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.registerAudioDeviceCallback(object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    syncBluetoothHandsFreeRouting(ctx)
                }
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    syncBluetoothHandsFreeRouting(ctx)
                }
            }, mainHandler)
        }

        scope.launch {
            while (isActive) {
                syncBluetoothHandsFreeRouting(ctx)
                delay(1800L)
            }
        }
    }

    private fun isCarUiModeActive(ctx: Context): Boolean {
        return runCatching {
            val uiMask = ctx.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
            uiMask == Configuration.UI_MODE_TYPE_CAR
        }.getOrDefault(false)
    }

    private fun findBluetoothMicDevice(am: AudioManager): AudioDeviceInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.availableCommunicationDevices.firstOrNull { dev ->
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
            } else {
                am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { dev ->
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun syncBluetoothHandsFreeRouting(ctx: Context) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val shouldRouteBt = RadioCommander.guardEnabled && !isCarUiModeActive(ctx)

        if (!shouldRouteBt) {
            if (btScoRoutingActive) {
                btScoRoutingActive = false
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        am.clearCommunicationDevice()
                    } else {
                        am.isBluetoothScoOn = false
                        am.stopBluetoothSco()
                    }
                    if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                        am.mode = AudioManager.MODE_NORMAL
                    }
                }
            }
            return
        }

        val btDev = findBluetoothMicDevice(am)
        if (btDev == null) {
            if (btScoRoutingActive) {
                btScoRoutingActive = false
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
                    else {
                        am.isBluetoothScoOn = false
                        am.stopBluetoothSco()
                    }
                    am.mode = AudioManager.MODE_NORMAL
                }
                updateNoirGuardBanner("AKTYWNY • POWIEDZ „JOI”")
            }
            return
        }

        if (!btScoRoutingActive) {
            val activated = runCatching {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    am.setCommunicationDevice(btDev)
                } else {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                    true
                }
            }.getOrDefault(false)

            if (activated) {
                btScoRoutingActive = true
                updateNoirGuardBanner("BT HANDS-FREE • MÓW „JOI”")
            }
        }
    }

    private fun updateNoirGuardBanner(label: String) {
        if (!RadioCommander.guardEnabled || RadioCommander.guardStatusText == label) return
        Handler(Looper.getMainLooper()).post {
            if (RadioCommander.guardEnabled) {
                RadioCommander.guardStatusText = label
                RadioCommander.onStateChanged?.invoke()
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
            tts.setSpeechRate(0.96f)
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
                "Terminal K-2049 gotowy. Powiedz np. „Przewiń do 1 godziny 20 minut” lub „Podcast 4”."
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
            val managedExternally = voiceSessionActive.get()
            if (!managedExternally) {
                setBusyState(true)
                RadioCommander.setAudioDucked(true)
            }
            val wavFile = File(ctx.cacheDir, "joi_holo_tts.wav")
            try {
                wavFile.delete()
                val uttId = "joi_utt_${uttCounter.getAndIncrement()}"
                val deferred = CompletableDeferred<Boolean>()
                pendingUtterances[uttId] = deferred

                val synthTimeoutMs = (8000L + clean.length * 65L).coerceAtMost(40_000L)
                val callRes = tts.synthesizeToFile(clean, Bundle(), wavFile, uttId)
                val ok = if (callRes == TextToSpeech.SUCCESS) {
                    withTimeoutOrNull(synthTimeoutMs) { deferred.await() } == true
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
                    val directTimeoutMs = (8000L + clean.length * 130L).coerceAtMost(65_000L)
                    if (tts.speak(clean, TextToSpeech.QUEUE_FLUSH, params, fallbackId) == TextToSpeech.SUCCESS) {
                        withTimeoutOrNull(directTimeoutMs) { fbDef.await() }
                    } else {
                        pendingUtterances.remove(fallbackId)
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "TTS speak error: ${e.message}")
            } finally {
                runCatching { wavFile.delete() }
                if (!voiceSessionActive.get()) {
                    RadioCommander.setAudioDucked(false)
                    setBusyState(false)
                }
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

        val usageAttr = if (btScoRoutingActive) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usageAttr)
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
        init(appContext)
        scope.launch {
            if (!voiceSessionActive.compareAndSet(false, true)) return@launch
            setBusyState(true)
            RadioCommander.setAudioDucked(true)
            if (RadioCommander.guardEnabled) {
                delay(90L) // Czas na zwolnienie AudioRecord przez VoiceGuardService
            }

            val hasActiveSelection = hasValidPendingSelection()
            val promptHint = if (hasActiveSelection) {
                "Podaj numer odcinka (np. 1, 2) albo fragment tytułu..."
            } else {
                "Powiedz np. „Przewiń do 45 minuty” lub „Górczyk od 1 do 12 maja”..."
            }
            RadioCommander.updateStatus("JOI SŁUCHA", promptHint)

            try {
                val spoken = recognizePolishSpeechHeadless(appContext, onPartial = onTranscript)
                if (spoken.isBlank()) {
                    RadioCommander.updateStatus(RadioCommander.channelTitle, "Nie usłyszałam polecenia — kliknij 🎙️ MÓW.")
                    return@launch
                }
                withContext(Dispatchers.Main) { onTranscript?.invoke(spoken) }
                val outcome = executeConversationalTurn(spoken, allowVoiceReply = true)
                if (outcome.shouldListenFollowUp) {
                    runFollowUpSelectionLoop(appContext, outcome.followUpPromptBanner, onTranscript)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Interactive listen error: ${e.message}")
            } finally {
                voiceSessionActive.set(false)
                RadioCommander.setAudioDucked(false)
                setBusyState(false)
            }
        }
    }

    suspend fun triggerStandbyWakeSession(ctx: Context) {
        if (isBusyListeningOrSpeaking) return
        val appContext = ctx.applicationContext
        init(appContext)
        if (!voiceSessionActive.compareAndSet(false, true)) return
        setBusyState(true)
        RadioCommander.setAudioDucked(true)
        try {
            playWakeChimeOnly()
            RadioCommander.updateStatus("CZUWANIE JOI", "Słucham polecenia...")
            val spoken = recognizePolishSpeechHeadless(appContext, onPartial = null)
            if (spoken.length >= 2) {
                val norm = normalizePl(spoken)

                // Jesli uzytkownik zawolal samo "Joi" / "Hej Joi", potwierdzamy i otwieramy wlasciwe okno komendy
                if (isPureWakeGreeting(norm)) {
                    RadioCommander.updateStatus("JOI SŁUCHA", "Podaj polecenie głosowe...")
                    playWakeChimeOnly()
                    val cmdAfterWake = recognizePolishSpeechHeadless(appContext, onPartial = null)
                    if (cmdAfterWake.isNotBlank()) {
                        val outcome = executeConversationalTurn(cmdAfterWake, allowVoiceReply = true)
                        if (outcome.shouldListenFollowUp) {
                            runFollowUpSelectionLoop(appContext, outcome.followUpPromptBanner, onTranscript = null)
                        }
                    }
                    return
                }

                val wakes = listOf(
                    "joi", "dzoj", "joy", "majster", "majstrze",
                    "wlacz", "pusc", "odtworz", "zagraj", "zmien", "ustaw", "przejdz", "skocz",
                    "glosn", "ciszej", "scisz", "podglos",
                    "pauza", "stop", "zatrzymaj", "wstrzymaj", "wznow", "kontynuuj",
                    "nastepn", "kolejn", "poprzedn", "dalej", "wstecz", "wroc",
                    "cofnij", "przewin", "przodu", "tylu", "sekund", "minut", "godzin", "kwadrans",
                    "podcast", "odcinek", "odcinki", "numer"
                )
                if (
                    hasValidPendingSelection() ||
                    hasColonTimestamp(spoken) ||
                    wakes.any { norm.contains(it) } ||
                    matchPodcastInText(norm) != null ||
                    Catalog.radios.any { r -> r.keywords.any { norm.contains(normalizePl(it)) } }
                ) {
                    val outcome = executeConversationalTurn(spoken, allowVoiceReply = true)
                    if (outcome.shouldListenFollowUp) {
                        runFollowUpSelectionLoop(appContext, outcome.followUpPromptBanner, onTranscript = null)
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            voiceSessionActive.set(false)
            RadioCommander.setAudioDucked(false)
            setBusyState(false)
        }
    }

    private fun isPureWakeGreeting(norm: String): Boolean {
        val stripped = norm
            .replace(Regex("\\b(hej|halo|ej|ok|okej|czesc|sluchaj)\\b"), " ")
            .replace(Regex("\\b(joi|dzoj|joy|majster|majstrze)\\b"), " ")
            .trim()
        return stripped.isEmpty() && norm.isNotBlank()
    }

    private suspend fun runFollowUpSelectionLoop(
        appContext: Context,
        banner: String,
        onTranscript: ((String) -> Unit)?
    ) {
        var rounds = 0
        var activeBanner = banner
        while (rounds < 2 && !abortSpeechFlag && hasValidPendingSelection()) {
            rounds++
            delay(320L)
            playWakeChimeOnly()
            if (activeBanner.isNotBlank()) {
                RadioCommander.updateStatus("JOI CZEKA NA WYBÓR", activeBanner)
            }
            val answer = recognizePolishSpeechHeadless(appContext, onPartial = onTranscript)
            if (answer.isBlank()) {
                RadioCommander.updateStatus(
                    RadioCommander.channelTitle,
                    "Lista oczekuje — kliknij 🎙️ MÓW i podaj numer odcinka lub fragment tytułu."
                )
                return
            }
            withContext(Dispatchers.Main) { onTranscript?.invoke(answer) }
            val nextOutcome = executeConversationalTurn(answer, allowVoiceReply = true)
            if (!nextOutcome.shouldListenFollowUp) {
                return
            }
            activeBanner = nextOutcome.followUpPromptBanner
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

        // Na Androidzie 13+ przy aktywnych sluchawkach BT w Trybie Noir podajemy strumien prosto z mikrofonu sluchawek
        val useBtPipe = btScoRoutingActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        var btPipeReadEnd: ParcelFileDescriptor? = null
        var btPipeJob: Job? = null

        if (useBtPipe) {
            runCatching {
                val pipe = ParcelFileDescriptor.createPipe()
                btPipeReadEnd = pipe[0]
                val writeEnd = pipe
                btPipeJob = startBluetoothMicPipePump(writeEnd)
            }.onFailure {
                btPipeReadEnd = null
            }
        }

        fun createSpeechIntent(preferOffline: Boolean, audioPipe: ParcelFileDescriptor?): Intent {
            return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pl-PL")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1150L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && audioPipe != null) {
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audioPipe)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                }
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
                    override fun onEndOfSpeech() {
                        btPipeJob?.cancel()
                    }

                    override fun onError(error: Int) {
                        val recoverable = (error == 12 || error == 13 || error == SpeechRecognizer.ERROR_CLIENT)
                        if (recoverable && !receivedAnySpeech.get() && retriedStandardMode.compareAndSet(false, true)) {
                            btPipeJob?.cancel()
                            runCatching { btPipeReadEnd?.close() }
                            btPipeReadEnd = null
                            val restarted = runCatching {
                                sr.startListening(createSpeechIntent(preferOffline = false, audioPipe = null))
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

                sr.startListening(createSpeechIntent(preferOffline = true, audioPipe = btPipeReadEnd))
            }.onFailure {
                if (!resultDef.isCompleted) resultDef.complete("")
            }
        }

        val spoken = withTimeoutOrNull(10_500L) { resultDef.await() }.orEmpty()

        btPipeJob?.cancel()
        runCatching { btPipeReadEnd?.close() }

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

    private fun startBluetoothMicPipePump(writeEnd: ParcelFileDescriptor): Job {
        return scope.launch(Dispatchers.IO) {
            val sr = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)

            var rec: AudioRecord? = null
            val outStream = ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)
            try {
                rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sr,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) return@launch

                rec.startRecording()
                val shortBuf = ShortArray(1024)
                val byteBuf = ByteArray(2048)
                val startedAt = System.currentTimeMillis()
                var heardVoice = false
                var lastVoiceAt = startedAt

                while (isActive && System.currentTimeMillis() - startedAt < 8800L) {
                    val readCount = rec.read(shortBuf, 0, shortBuf.size)
                    if (readCount <= 0) continue

                    var sumSq = 0.0
                    var bIdx = 0
                    for (i in 0 until readCount) {
                        val s = shortBuf[i].toInt()
                        byteBuf[bIdx++] = (s and 0xFF).toByte()
                        byteBuf[bIdx++] = ((s shr 8) and 0xFF).toByte()
                        val v = s / 32768.0
                        sumSq += v * v
                    }
                    outStream.write(byteBuf, 0, readCount * 2)

                    val rms = sqrt(sumSq / readCount).toFloat()
                    val now = System.currentTimeMillis()
                    if (rms > 0.022f) {
                        heardVoice = true
                        lastVoiceAt = now
                    } else if (heardVoice && now - lastVoiceAt > 1300L) {
                        break
                    } else if (!heardVoice && now - startedAt > 5200L) {
                        break
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                runCatching { outStream.close() }
            }
        }
    }

    fun handleTypedCommand(ctx: Context, rawText: String, allowVoiceReply: Boolean = true) {
        init(ctx)
        if (rawText.isBlank()) return
        scope.launch {
            executeConversationalTurn(rawText, allowVoiceReply = allowVoiceReply)
        }
    }

    // ========================================================================
    // SILNIK KONWERSACYJNY JOI: WYBÓR Z LISTY, ZAKRESY DAT, NUMERACJA I CZAS
    // ========================================================================

    private fun hasValidPendingSelection(): Boolean {
        val now = System.currentTimeMillis()
        pendingEpisodeSelection?.let {
            if (now - it.createdAtMs <= SELECTION_TTL_MS) return true
            pendingEpisodeSelection = null
        }
        pendingChannelSelection?.let {
            if (now - it.createdAtMs <= SELECTION_TTL_MS) return true
            pendingChannelSelection = null
        }
        return false
    }

    private suspend fun executeConversationalTurn(
        rawSpoken: String,
        allowVoiceReply: Boolean
    ): TurnOutcome {
        val cleaned = stripWakeWords(rawSpoken)
        val norm = normalizePl(cleaned)
        if (norm.isBlank()) return TurnOutcome()

        // 1. Jesli Joi przed chwila przeczytala liste odcinkow i czeka na numer lub tytul:
        val activeEpSel = pendingEpisodeSelection?.takeIf {
            System.currentTimeMillis() - it.createdAtMs <= SELECTION_TTL_MS
        }
        if (activeEpSel != null) {
            val selOutcome = tryResolvePendingEpisodeSelection(activeEpSel, cleaned, norm, allowVoiceReply)
            if (selOutcome != null) return selOutcome
            pendingEpisodeSelection = null
        }

        // 2. Jesli Joi przeczytala ponumerowana liste kanalow podcastow (1..9):
        val activeChanSel = pendingChannelSelection?.takeIf {
            System.currentTimeMillis() - it.createdAtMs <= SELECTION_TTL_MS
        }
        if (activeChanSel != null) {
            val chanOutcome = tryResolvePendingChannelSelection(activeChanSel, norm, allowVoiceReply)
            if (chanOutcome != null) return chanOutcome
            pendingChannelSelection = null
        }

        // 3. Pytanie o liste wszystkich podcastow z ich numeracja
        if (isPodcastCatalogListQuery(norm)) {
            pendingChannelSelection = PendingChannelSelection(createdAtMs = System.currentTimeMillis())
            val summary = Catalog.podcasts.mapIndexed { idx, p -> "${idx + 1}. ${p.name}" }.joinToString(" • ")
            RadioCommander.updateStatus("KATALOG PODCASTÓW (1–${Catalog.podcasts.size})", summary)
            val speech = buildString {
                append("Dostępne podcasty: ")
                Catalog.podcasts.forEachIndexed { idx, p ->
                    append("Numer ${idx + 1}: ${p.name}. ")
                }
                append("Który podcast włączyć?")
            }
            if (allowVoiceReply) speakBlocking(speech, withChime = false)
            return TurnOutcome(
                shouldListenFollowUp = allowVoiceReply,
                followUpPromptBanner = summary
            )
        }

        // 4. Zapytanie o odcinki z zakresu dat (np. "Górczyk odcinki od 1 maja do 12 maja 2026 roku")
        val dateRange = parsePolishDateRange(cleaned)
        if (dateRange != null) {
            val preset = matchPodcastInText(norm)
                ?: RadioCommander.currentPodcastPreset
                ?: Catalog.podcasts.first()
            return handleDateRangeEpisodesRequest(preset, dateRange, allowVoiceReply)
        }

        // 5. Prosba o przeczytanie najnowszych odcinkow danego podcastu
        if (isEpisodeListRequestWithoutDate(norm)) {
            val preset = matchPodcastInText(norm)
                ?: RadioCommander.currentPodcastPreset
                ?: Catalog.podcasts.first()
            return handleLatestEpisodesListRequest(preset, allowVoiceReply)
        }

        // 6. Zmiana podcastu lub odcinka po numerze / tytule:
        val numberedActionHandled = tryHandleDirectNumberedOrTitledPodcastCommand(cleaned, norm, allowVoiceReply)
        if (numberedActionHandled) return TurnOutcome()

        // 7. Komendy sterowania odtwarzaczem (w tym skok do dokladnej godziny/minuty/sekundy oraz przewijanie o czas)
        val decision = analyzePolishIntentOffline(rawSpoken)
        val customReply = applyExtendedDecisionWithSpeechFeedback(decision, cleaned, norm)
        val finalReply = customReply ?: decision.reply
        if (allowVoiceReply && finalReply.isNotBlank() && decision.action != "mute") {
            speakBlocking(finalReply, withChime = false)
        }
        return TurnOutcome()
    }

    private suspend fun handleDateRangeEpisodesRequest(
        preset: PodcastPreset,
        range: DateRangeFilter,
        allowVoiceReply: Boolean
    ): TurnOutcome {
        RadioCommander.updateStatus(preset.name, "Szukam odcinków (${range.spokenRangeLabel})...")
        val allDated = fetchDatedEpisodesForPodcast(preset)
        if (allDated.isEmpty()) {
            val msg = "Nie udało się pobrać listy odcinków podcastu ${preset.name}."
            RadioCommander.updateStatus(preset.name, msg)
            if (allowVoiceReply) speakBlocking(msg, withChime = false)
            return TurnOutcome()
        }

        val matched = allDated.filter { item ->
            val d = item.pubLocalDate ?: return@filter false
            !d.isBefore(range.startDate) && !d.isAfter(range.endDate)
        }.sortedWith(compareBy<DatedEpisode> { it.pubLocalDate }.thenByDescending { it.feedOrderIndex })

        if (matched.isEmpty()) {
            val fallbackChoices = allDated.take(3)
            pendingEpisodeSelection = PendingEpisodeSelection(
                preset = preset,
                choices = fallbackChoices,
                createdAtMs = System.currentTimeMillis()
            )
            val uiList = fallbackChoices.mapIndexed { i, d ->
                val dateTag = d.pubLocalDate?.let { formatShortPolishDate(it) + " — " }.orEmpty()
                "${i + 1}. $dateTag${d.episode.title}"
            }.joinToString("  •  ")
            RadioCommander.updateStatus("${preset.name} • Brak z ${range.spokenRangeLabel}", uiList)

            val speech = buildString {
                append("W podcaście ${preset.name} nie znalazłam odcinków ${range.spokenRangeLabel}. ")
                append("Najnowsze dostępne odcinki to: ")
                fallbackChoices.forEachIndexed { idx, d ->
                    val datePart = d.pubLocalDate?.let { " z ${formatSpokenPolishDate(it)}" }.orEmpty()
                    append("Numer ${idx + 1}$datePart: ${shortenTitleForSpeech(d.episode.title)}. ")
                }
                append("Który odcinek włączyć?")
            }
            if (allowVoiceReply) speakBlocking(speech, withChime = false)
            return TurnOutcome(
                shouldListenFollowUp = allowVoiceReply,
                followUpPromptBanner = uiList
            )
        }

        val selectable = matched.take(12)
        val spokenSubset = selectable.take(6)
        pendingEpisodeSelection = PendingEpisodeSelection(
            preset = preset,
            choices = selectable,
            createdAtMs = System.currentTimeMillis()
        )

        val uiSummary = selectable.take(5).mapIndexed { i, d ->
            val dateTag = d.pubLocalDate?.let { formatShortPolishDate(it) + ": " }.orEmpty()
            "${i + 1}. $dateTag${d.episode.title}"
        }.joinToString("  •  ")
        RadioCommander.updateStatus("${preset.name} (${selectable.size} odc.)", uiSummary)

        val speech = buildString {
            val countWord = when (selectable.size) {
                1 -> "jeden odcinek"
                in 2..4 -> "${selectable.size} odcinki"
                else -> "${selectable.size} odcinków"
            }
            append("W podcaście ${preset.name} ${range.spokenRangeLabel} znalazłam $countWord. ")
            spokenSubset.forEachIndexed { idx, d ->
                val datePart = d.pubLocalDate?.let { " z ${formatSpokenPolishDate(it)}" }.orEmpty()
                append("Numer ${idx + 1}$datePart: ${shortenTitleForSpeech(d.episode.title)}. ")
            }
            if (selectable.size > spokenSubset.size) {
                append("Oraz ${selectable.size - spokenSubset.size} kolejne na ekranie. ")
            }
            append(if (selectable.size == 1) "Czy mam go włączyć?" else "Który odcinek włączyć?")
        }

        if (allowVoiceReply) speakBlocking(speech, withChime = false)
        return TurnOutcome(
            shouldListenFollowUp = allowVoiceReply,
            followUpPromptBanner = uiSummary
        )
    }

    private suspend fun handleLatestEpisodesListRequest(
        preset: PodcastPreset,
        allowVoiceReply: Boolean
    ): TurnOutcome {
        RadioCommander.updateStatus(preset.name, "Pobieram ostatnie odcinki ${preset.name}...")
        val allDated = fetchDatedEpisodesForPodcast(preset)
        if (allDated.isEmpty()) {
            val msg = "Nie udało się pobrać odcinków ${preset.name}."
            RadioCommander.updateStatus(preset.name, msg)
            if (allowVoiceReply) speakBlocking(msg, withChime = false)
            return TurnOutcome()
        }

        val choices = allDated.take(5)
        pendingEpisodeSelection = PendingEpisodeSelection(
            preset = preset,
            choices = choices,
            createdAtMs = System.currentTimeMillis()
        )
        val uiSummary = choices.mapIndexed { i, d -> "${i + 1}. ${d.episode.title}" }.joinToString("  •  ")
        RadioCommander.updateStatus("${preset.name} • Ostatnie odcinki", uiSummary)

        val speech = buildString {
            append("Ostatnie odcinki podcastu ${preset.name}: ")
            choices.forEachIndexed { idx, d ->
                append("Numer ${idx + 1}: ${shortenTitleForSpeech(d.episode.title)}. ")
            }
            append("Który odcinek włączyć?")
        }
        if (allowVoiceReply) speakBlocking(speech, withChime = false)
        return TurnOutcome(
            shouldListenFollowUp = allowVoiceReply,
            followUpPromptBanner = uiSummary
        )
    }

    private suspend fun tryResolvePendingEpisodeSelection(
        sel: PendingEpisodeSelection,
        rawAnswer: String,
        normAnswer: String,
        allowVoiceReply: Boolean
    ): TurnOutcome? {
        if (
            normAnswer == "anuluj" || normAnswer == "zaden" || normAnswer == "nic" ||
            normAnswer == "nie" || normAnswer == "wroc" || normAnswer == "rezygnuje"
        ) {
            pendingEpisodeSelection = null
            RadioCommander.updateStatus(sel.preset.name, "Anulowano wybór odcinka.")
            if (allowVoiceReply) speakBlocking("Anulowano wybór.", withChime = false)
            return TurnOutcome()
        }

        if (sel.choices.size == 1 && (normAnswer == "tak" || normAnswer == "wlacz" || normAnswer == "ok" || normAnswer == "okej" || normAnswer == "dawaj" || normAnswer == "pusc")) {
            val chosen = sel.choices.first()
            pendingEpisodeSelection = null
            withContext(Dispatchers.Main) {
                RadioCommander.playPodcastEpisode(sel.preset, chosen.episode, autoResume = true, speakConfirm = false)
            }
            if (allowVoiceReply) {
                speakBlocking("Włączam: ${shortenTitleForSpeech(chosen.episode.title)}", withChime = false)
            }
            return TurnOutcome()
        }

        if (parsePolishDateRange(rawAnswer) != null) {
            if (RadioCommander.currentPodcastPreset == null) {
                RadioCommander.currentPodcastPreset = sel.preset
            }
            return null
        }

        if (isExplicitGlobalOverrideCommand(rawAnswer, normAnswer)) {
            return null
        }

        val pickedIndexByNumber: Int? = when {
            normAnswer.contains("ostatni") -> sel.choices.lastIndex
            normAnswer.contains("najnowsz") -> {
                sel.choices.indices.maxByOrNull { idx ->
                    sel.choices[idx].pubLocalDate?.toEpochDay() ?: (-sel.choices[idx].feedOrderIndex.toLong())
                }
            }
            else -> {
                val n = extractSelectionNumber(normAnswer)
                when {
                    n != null && n in 1..sel.choices.size -> n - 1
                    n != null -> {
                        sel.choices.indexOfFirst { d ->
                            Regex("\\b$n\\b").containsMatchIn(normalizePl(d.episode.title))
                        }.takeIf { it >= 0 }
                    }
                    else -> null
                }
            }
        }

        if (pickedIndexByNumber != null && pickedIndexByNumber in sel.choices.indices) {
            val chosen = sel.choices[pickedIndexByNumber]
            val humanNum = pickedIndexByNumber + 1
            pendingEpisodeSelection = null
            withContext(Dispatchers.Main) {
                RadioCommander.playPodcastEpisode(sel.preset, chosen.episode, autoResume = true, speakConfirm = false)
            }
            if (allowVoiceReply) {
                speakBlocking("Włączam odcinek numer $humanNum: ${shortenTitleForSpeech(chosen.episode.title)}", withChime = false)
            }
            return TurnOutcome()
        }

        val matchedByTitleIdx = findBestTitleMatchIndex(normAnswer, sel.choices.map { it.episode.title })
        if (matchedByTitleIdx != null) {
            val chosen = sel.choices[matchedByTitleIdx]
            val humanNum = matchedByTitleIdx + 1
            pendingEpisodeSelection = null
            withContext(Dispatchers.Main) {
                RadioCommander.playPodcastEpisode(sel.preset, chosen.episode, autoResume = true, speakConfirm = false)
            }
            if (allowVoiceReply) {
                speakBlocking("Włączam odcinek numer $humanNum: ${shortenTitleForSpeech(chosen.episode.title)}", withChime = false)
            }
            return TurnOutcome()
        }

        if (!sel.retryUsed) {
            sel.retryUsed = true
            val retryMsg = "Nie rozpoznałam odcinka. Podaj numer od 1 do ${sel.choices.size} albo słowa z tytułu."
            RadioCommander.updateStatus("POWTÓRZ WYBÓR (1–${sel.choices.size})", retryMsg)
            if (allowVoiceReply) speakBlocking(retryMsg, withChime = false)
            return TurnOutcome(
                shouldListenFollowUp = allowVoiceReply,
                followUpPromptBanner = "Podaj numer 1–${sel.choices.size} lub tytuł"
            )
        }

        pendingEpisodeSelection = null
        return null
    }

    private suspend fun tryResolvePendingChannelSelection(
        sel: PendingChannelSelection,
        normAnswer: String,
        allowVoiceReply: Boolean
    ): TurnOutcome? {
        if (normAnswer == "anuluj" || normAnswer == "zaden" || normAnswer == "wroc" || normAnswer == "nie") {
            pendingChannelSelection = null
            if (allowVoiceReply) speakBlocking("Anulowano.", withChime = false)
            return TurnOutcome()
        }
        if (isExplicitGlobalOverrideCommand(normAnswer, normAnswer)) return null

        val num = extractSelectionNumber(normAnswer)
        val chosenPreset: PodcastPreset? = when {
            num != null && num in 1..Catalog.podcasts.size -> Catalog.podcasts[num - 1]
            else -> matchPodcastInText(normAnswer)
        }

        if (chosenPreset != null) {
            val idx = Catalog.podcasts.indexOf(chosenPreset) + 1
            pendingChannelSelection = null
            withContext(Dispatchers.Main) {
                RadioCommander.playPodcastLatest(chosenPreset, speakConfirm = false)
            }
            if (allowVoiceReply) {
                speakBlocking("Włączam podcast numer $idx: ${chosenPreset.name}", withChime = false)
            }
            return TurnOutcome()
        }

        if (!sel.retryUsed) {
            sel.retryUsed = true
            val msg = "Podaj numer podcastu od 1 do ${Catalog.podcasts.size} lub jego nazwę."
            if (allowVoiceReply) speakBlocking(msg, withChime = false)
            return TurnOutcome(shouldListenFollowUp = allowVoiceReply, followUpPromptBanner = msg)
        }
        pendingChannelSelection = null
        return null
    }

    private suspend fun tryHandleDirectNumberedOrTitledPodcastCommand(
        cleanedRaw: String,
        norm: String,
        allowVoiceReply: Boolean
    ): Boolean {
        // Nie przechwytuj komend przewijania / skoku do godzin, minut, sekund ani glosnosci!
        if (
            norm.contains("sekund") || norm.contains("minut") || norm.contains("godzin") ||
            norm.contains("kwadrans") || norm.contains("poltorej") || norm.contains("pol godziny") ||
            norm.contains("cofnij") || norm.contains("przewin") || norm.contains("przejdz") ||
            norm.contains("skocz") || hasColonTimestamp(cleanedRaw) ||
            extractAbsoluteTargetSeconds(cleanedRaw, norm) != null ||
            norm.contains("glosn") || norm.contains("procent") || norm.endsWith("%")
        ) {
            return false
        }

        val matchedPodcast = matchPodcastInText(norm)
        val mentionsEpisode = norm.contains("odcinek") || norm.contains("odcinka") || norm.contains("epizod")
        val mentionsPodcastChannel = (norm.contains("podcast") || norm.contains("kanal")) && !mentionsEpisode
        val mentionsRadioStation = (norm.contains("stacj") || norm.contains("radio")) && matchedPodcast == null && !mentionsEpisode

        // A. Zmiana kanalu podcastu wedlug jego numeru w katalogu (1..9)
        if (mentionsPodcastChannel && matchedPodcast == null) {
            val num = extractSelectionNumber(norm)
            if (num != null && num in 1..Catalog.podcasts.size) {
                val preset = Catalog.podcasts[num - 1]
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastLatest(preset, speakConfirm = false)
                }
                if (allowVoiceReply) {
                    speakBlocking("Włączam podcast numer $num: ${preset.name}", withChime = false)
                }
                return true
            }
        }

        // B. Zmiana stacji radiowej wedlug numeru w katalogu (1..11)
        if (mentionsRadioStation && Catalog.radios.none { norm.contains(normalizePl(it.name)) }) {
            val num = extractSelectionNumber(norm)
            if (num != null && num in 1..Catalog.radios.size && num <= 11) {
                val station = Catalog.radios[num - 1]
                withContext(Dispatchers.Main) {
                    RadioCommander.playRadioPreset(station, speakConfirm = false)
                }
                if (allowVoiceReply) {
                    speakBlocking("Włączam stację numer $num: ${station.name}", withChime = false)
                }
                return true
            }
        }

        // C. Wybor konkretnego odcinka po numerze
        val bareNumberCommand = !mentionsPodcastChannel && !mentionsRadioStation &&
            (norm.startsWith("numer ") || isPureOrdinalOrNumber(norm))
        if (mentionsEpisode || (matchedPodcast != null && extractSelectionNumber(stripPodcastNameFromNorm(norm, matchedPodcast)) != null) || bareNumberCommand) {
            val targetPodcast = matchedPodcast ?: RadioCommander.currentPodcastPreset
            if (targetPodcast != null) {
                val remainderNorm = if (matchedPodcast != null) stripPodcastNameFromNorm(norm, matchedPodcast) else norm
                val epNum = extractSelectionNumber(remainderNorm)
                if (epNum != null && epNum > 0) {
                    val allEps = fetchDatedEpisodesForPodcast(targetPodcast)
                    if (allEps.isNotEmpty()) {
                        val byTitleNumber = if (epNum > 20 || epNum > allEps.size) {
                            allEps.firstOrNull { d ->
                                Regex("(?:#|nr\\s*|odc\\.?\\s*|odcinek\\s*)$epNum\\b|\\b$epNum\\b")
                                    .containsMatchIn(normalizePl(d.episode.title))
                            }
                        } else null

                        val chosenDated = byTitleNumber ?: allEps.getOrNull(epNum - 1) ?: allEps.firstOrNull { d ->
                            Regex("\\b$epNum\\b").containsMatchIn(normalizePl(d.episode.title))
                        }

                        if (chosenDated != null) {
                            val posLabel = if (byTitleNumber != null) "$epNum" else "${allEps.indexOf(chosenDated) + 1}"
                            withContext(Dispatchers.Main) {
                                RadioCommander.playPodcastEpisode(targetPodcast, chosenDated.episode, autoResume = true, speakConfirm = false)
                            }
                            if (allowVoiceReply) {
                                speakBlocking(
                                    "Włączam ${targetPodcast.name}, odcinek $posLabel: ${shortenTitleForSpeech(chosenDated.episode.title)}",
                                    withChime = false
                                )
                            }
                            return true
                        }
                    }
                }
            } else if (bareNumberCommand) {
                val stNum = extractSelectionNumber(norm)
                if (stNum != null && stNum in 1..Catalog.radios.size) {
                    val station = Catalog.radios[stNum - 1]
                    withContext(Dispatchers.Main) {
                        RadioCommander.playRadioPreset(station, speakConfirm = false)
                    }
                    if (allowVoiceReply) {
                        speakBlocking("Stacja numer $stNum: ${station.name}", withChime = false)
                    }
                    return true
                }
            }
        }

        // D. Wyszukanie odcinka danego podcastu po slowach z tytulu
        if (matchedPodcast != null) {
            val topicNorm = extractTopicRemainderForPodcast(cleanedRaw, matchedPodcast)
            if (topicNorm.length >= 4) {
                val allEps = fetchDatedEpisodesForPodcast(matchedPodcast)
                val matchIdx = findBestTitleMatchIndex(topicNorm, allEps.map { it.episode.title })
                if (matchIdx != null) {
                    val chosen = allEps[matchIdx]
                    withContext(Dispatchers.Main) {
                        RadioCommander.playPodcastEpisode(matchedPodcast, chosen.episode, autoResume = true, speakConfirm = false)
                    }
                    if (allowVoiceReply) {
                        speakBlocking(
                            "Włączam ${matchedPodcast.name}, odcinek ${matchIdx + 1}: ${shortenTitleForSpeech(chosen.episode.title)}",
                            withChime = false
                        )
                    }
                    return true
                }
            }
        }

        return false
    }

    private suspend fun applyExtendedDecisionWithSpeechFeedback(
        decision: JoiDecision,
        cleanedRaw: String,
        norm: String
    ): String? {
        when (decision.action) {
            "seek_to" -> {
                val targetMs = decision.target.toLongOrNull() ?: return "Nie rozpoznałam czasu odcinka"
                val requestedPodcast = matchPodcastInText(norm)

                // Jesli uzytkownik podal od razu nazwe podcastu i czas (np. "Włącz Górczyka od 1 godziny 15 minut"):
                if (requestedPodcast != null && RadioCommander.currentPodcastPreset?.name != requestedPodcast.name) {
                    val eps = fetchDatedEpisodesForPodcast(requestedPodcast)
                    val ep = eps.firstOrNull()?.episode
                    if (ep != null) {
                        withContext(Dispatchers.Main) {
                            RadioCommander.playPodcastEpisode(requestedPodcast, ep, autoResume = false, speakConfirm = false)
                        }
                        delay(450L)
                    }
                }

                return withContext(Dispatchers.Main) {
                    val ctx = RadioCommander.appContext
                    val pod = RadioCommander.currentPodcastPreset
                    val ep = RadioCommander.currentEpisodeItem
                    val p = if (ctx != null) RadioCommander.ensurePlayer(ctx) else RadioCommander.player

                    if (p == null || pod == null) {
                        RadioCommander.updateStatus(
                            RadioCommander.channelTitle,
                            "Przewijanie do wskazanego czasu działa podczas słuchania podcastu."
                        )
                        "Najpierw włącz wybrany podcast, abym mogła ustawić czas odcinka"
                    } else {
                        val knownDur = p.duration.takeIf { it > 0L }
                        val clampedMs = if (knownDur != null) {
                            targetMs.coerceIn(0L, (knownDur - 1000L).coerceAtLeast(0L))
                        } else {
                            targetMs.coerceAtLeast(0L)
                        }
                        p.seekTo(clampedMs)
                        if (!p.isPlaying && p.currentMediaItem != null) {
                            p.play()
                        }

                        if (ctx != null && ep != null && clampedMs > 4000L) {
                            PodcastHistoryStore.save(
                                ctx,
                                SavedProgress(
                                    audioUrl = ep.audioUrl,
                                    podcastName = pod.name,
                                    episodeTitle = ep.title,
                                    positionMs = clampedMs,
                                    durationMs = knownDur ?: 0L,
                                    accentHex = pod.accentHex,
                                    updatedAt = System.currentTimeMillis()
                                )
                            )
                        }

                        val sec = clampedMs / 1000L
                        val clockLabel = formatClockPosition(sec)
                        RadioCommander.onProgressTick?.invoke(clampedMs, knownDur ?: 0L)
                        RadioCommander.updateStatus(pod.name, "CZAS [$clockLabel] • ${ep?.title.orEmpty()}")

                        if (knownDur != null && targetMs > knownDur) {
                            "Odcinek jest krótszy — ustawiam na ${formatSpeechDuration(sec)}"
                        } else {
                            "Ustawiam na ${formatSpeechDuration(sec)}"
                        }
                    }
                }
            }
            "next_podcast", "prev_podcast" -> {
                val curName = RadioCommander.currentPodcastPreset?.name
                val curIdx = Catalog.podcasts.indexOfFirst { it.name == curName }
                val nextIdx = if (decision.action == "next_podcast") {
                    (curIdx + 1) % Catalog.podcasts.size
                } else {
                    val base = if (curIdx < 0) 0 else curIdx
                    (base - 1 + Catalog.podcasts.size) % Catalog.podcasts.size
                }
                val target = Catalog.podcasts[nextIdx]
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastLatest(target, speakConfirm = false)
                }
                return "Podcast numer ${nextIdx + 1}: ${target.name}"
            }
            "next_episode", "prev_episode" -> {
                val pod = RadioCommander.currentPodcastPreset
                if (pod != null) {
                    val eps = fetchDatedEpisodesForPodcast(pod)
                    if (eps.isNotEmpty()) {
                        val curUrl = RadioCommander.currentEpisodeItem?.audioUrl
                        val curIdx = eps.indexOfFirst { it.episode.audioUrl == curUrl }.let { if (it < 0) 0 else it }
                        val targetIdx = if (decision.action == "next_episode") {
                            (curIdx + 1) % eps.size
                        } else {
                            (curIdx - 1 + eps.size) % eps.size
                        }
                        val chosen = eps[targetIdx]
                        withContext(Dispatchers.Main) {
                            RadioCommander.playPodcastEpisode(pod, chosen.episode, autoResume = true, speakConfirm = false)
                        }
                        return "Odcinek numer ${targetIdx + 1}: ${shortenTitleForSpeech(chosen.episode.title)}"
                    }
                }
            }
        }
        RadioCommander.applyJoiDecision(decision)
        return null
    }

    // ========================================================================
    // LOKALNY ANALIZATOR KOMEND OGÓLNYCH (KOMPATYBILNY Z ANDROID AUTO)
    // ========================================================================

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

        // 3. Od poczatku odcinka (00:00)
        if (
            norm.contains("od poczatku") || norm.contains("na poczatek") ||
            norm.contains("do poczatku") || norm.contains("od nowa") || norm == "restart"
        ) {
            return JoiDecision("seek_start", "", -1, "Od początku odcinka")
        }

        // 4. Wznawianie odtwarzania
        if (
            norm == "wznow" || norm == "kontynuuj" || norm == "graj" || norm == "odtwarzaj" || norm == "start" ||
            norm == "wznow odtwarzanie" || norm == "graj dalej"
        ) {
            return JoiDecision("resume", "", -1, "Wznawiam")
        }

        // 5A. SKOK DO KONKRETNEJ GODZINY, MINUTY I SEKUNDY ODCINKA (np. "przewiń do 1 godziny 20 minut",
        // "ustaw na 45 minutę", "skocz do 35 sekundy", "cofnij do 15 minuty", "przejdź do 1:25:30")
        val absoluteTargetSec = extractAbsoluteTargetSeconds(cleanedRaw, norm)
        if (absoluteTargetSec != null) {
            val clampedSec = absoluteTargetSec.coerceIn(0L, MAX_PODCAST_TIME_SEC)
            val ms = clampedSec * 1000L
            return JoiDecision("seek_to", ms.toString(), -1, "Ustawiam na ${formatSpeechDuration(clampedSec)}")
        }

        // 5B. RELATYWNE COFANIE I PRZEWIJANIE O PODANĄ LICZBĘ GODZIN, MINUT I SEKUND
        val isBackward = norm.contains("cofnij") || norm.contains("do tylu") || norm.contains("w tyl") ||
            (norm.contains("wstecz") && hasTimeIndicator(norm)) ||
            (norm.contains("wroc o ") && hasTimeIndicator(norm))
        val isForward = norm.contains("przewin") || norm.contains("do przodu") || norm.contains("w przod") ||
            norm.contains("przeskocz") || (norm.contains("dalej o ") && hasTimeIndicator(norm))

        if (isBackward || (isForward && norm.contains("do tylu"))) {
            val sec = parsePolishDurationSeconds(cleanedRaw, norm, defaultSeconds = 15L)
                .coerceIn(1L, MAX_PODCAST_TIME_SEC)
            val ms = sec * 1000L
            return JoiDecision("seek_backward", ms.toString(), -1, "Cofam o ${formatSpeechDuration(sec)}")
        }

        if (isForward) {
            val sec = parsePolishDurationSeconds(cleanedRaw, norm, defaultSeconds = 30L)
                .coerceIn(1L, MAX_PODCAST_TIME_SEC)
            val ms = sec * 1000L
            return JoiDecision("seek_forward", ms.toString(), -1, "Przewijam o ${formatSpeechDuration(sec)}")
        }

        // 6. Glosnosc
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

        // 7. Przelaczanie: nastepny / poprzedni
        val asksNext = norm == "nastepny" || norm == "nastepna" || norm == "nastepne" ||
            norm == "kolejny" || norm == "kolejna" || norm == "dalej" || norm == "zmien" ||
            norm.startsWith("nastepn") || norm.startsWith("kolejn") || norm.contains("zmien stacje") || norm.contains("zmien podcast")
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

        // 8. Podcast po numerze w katalogu
        if ((norm.contains("podcast") || norm.contains("kanal")) && !norm.contains("odcinek")) {
            val num = extractSelectionNumber(norm)
            if (num != null && num in 1..Catalog.podcasts.size) {
                val p = Catalog.podcasts[num - 1]
                return JoiDecision("play_podcast", p.name, -1, "Włączam podcast numer $num: ${p.name}")
            }
        }

        // 9. Dopasowanie konkretnego podcastu z katalogu
        val matchedPodcast = matchPodcastInText(norm)
        if (matchedPodcast != null) {
            val idx = Catalog.podcasts.indexOf(matchedPodcast) + 1
            return JoiDecision("play_podcast", matchedPodcast.name, -1, "Włączam podcast numer $idx: ${matchedPodcast.name}")
        }

        // 10. Dopasowanie konkretnej stacji radiowej z katalogu
        val matchedRadio = Catalog.radios.firstOrNull { r ->
            val rNorm = normalizePl(r.name)
            norm.contains(rNorm) || r.keywords.any { kw -> norm.contains(normalizePl(kw)) }
        }
        if (matchedRadio != null) {
            return JoiDecision("play_station", matchedRadio.name, -1, "Włączam ${matchedRadio.name}")
        }

        // 11. Otwarte wyszukiwanie podcastu lub stacji online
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

    // ========================================================================
    // POBIERANIE PEŁNEGO RSS Z DATAMI PUBLIKACJI (DO 200 ODCINKÓW)
    // ========================================================================

    private suspend fun fetchDatedEpisodesForPodcast(preset: PodcastPreset): List<DatedEpisode> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        datedFeedCache[preset.name]?.let { cached ->
            if (now - cached.fetchedAtMs <= FEED_CACHE_TTL_MS && cached.items.isNotEmpty()) {
                return@withContext cached.items
            }
        }

        val feeds = mutableListOf<String>()
        feeds.addAll(preset.rssUrls)
        findFeedUrlViaItunes(preset.itunesQuery)?.let { url ->
            if (!feeds.contains(url)) feeds.add(0, url)
        }

        for (feedUrl in feeds) {
            val parsed = parseDeepRssWithDates(feedUrl, maxCount = 200)
            if (parsed.isNotEmpty()) {
                datedFeedCache[preset.name] = CachedDatedFeed(now, parsed)
                return@withContext parsed
            }
        }

        val fallbackEps = RadioCommander.fetchPodcastEpisodesList(preset)
        val mapped = fallbackEps.mapIndexed { idx, ep ->
            DatedEpisode(
                episode = ep,
                pubLocalDate = parseRssDateToLocalDate(ep.pubDate),
                feedOrderIndex = idx
            )
        }
        if (mapped.isNotEmpty()) {
            datedFeedCache[preset.name] = CachedDatedFeed(now, mapped)
        }
        mapped
    }

    private fun findFeedUrlViaItunes(query: String): String? {
        if (query.isBlank()) return null
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&media=podcast&country=PL&limit=5"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.5").build()
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val results = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
                for (i in 0 until results.length()) {
                    val feed = results.getJSONObject(i).optString("feedUrl").trim()
                    if (feed.startsWith("http")) return feed
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseDeepRssWithDates(rssUrl: String, maxCount: Int): List<DatedEpisode> {
        val out = mutableListOf<DatedEpisode>()
        try {
            val req = Request.Builder()
                .url(rssUrl)
                .header("User-Agent", "Mozilla/5.0 MajsterRadio/2.5")
                .build()
            val xml = RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string().orEmpty()
            }
            if (xml.isBlank()) return emptyList()

            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(xml))

            var inItem = false
            var epTitle = ""
            var epAudio = ""
            var epRawDate = ""
            var epDur = ""
            var event = parser.eventType

            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.lowercase(Locale.ROOT)
                        if (tag == "item" || tag == "entry") {
                            inItem = true
                            epTitle = ""
                            epAudio = ""
                            epRawDate = ""
                            epDur = ""
                        } else if (inItem && tag == "title" && epTitle.isBlank()) {
                            epTitle = parser.nextText().trim()
                        } else if (inItem && (tag == "pubdate" || tag == "published" || tag == "updated" || tag == "dc:date") && epRawDate.isBlank()) {
                            epRawDate = parser.nextText().trim()
                        } else if (inItem && (tag == "itunes:duration" || tag == "duration") && epDur.isBlank()) {
                            epDur = parser.nextText().trim()
                        } else if (inItem && tag == "enclosure" && epAudio.isBlank()) {
                            val candidate = parser.getAttributeValue(null, "url")?.trim().orEmpty()
                            if (candidate.startsWith("http")) epAudio = candidate
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val tag = parser.name.lowercase(Locale.ROOT)
                        if (inItem && (tag == "item" || tag == "entry")) {
                            if (epAudio.isNotBlank()) {
                                val parsedDate = parseRssDateToLocalDate(epRawDate)
                                val idx = out.size
                                val displayDate = parsedDate?.let { formatShortPolishDate(it) } ?: epRawDate.take(16)
                                out.add(
                                    DatedEpisode(
                                        episode = EpisodeItem(
                                            title = epTitle.ifBlank { "Odcinek #${idx + 1}" },
                                            audioUrl = epAudio,
                                            pubDate = displayDate,
                                            durationLabel = formatDurationLabel(epDur)
                                        ),
                                        pubLocalDate = parsedDate,
                                        feedOrderIndex = idx
                                    )
                                )
                                if (out.size >= maxCount) return out
                            }
                            inItem = false
                        }
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun parseRssDateToLocalDate(raw: String): LocalDate? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null

        for (fmt in rfcDateFormatters) {
            runCatching {
                return ZonedDateTime.parse(trimmed, fmt).withZoneSameInstant(warsawZone).toLocalDate()
            }
        }
        runCatching {
            return OffsetDateTime.parse(trimmed).atZoneSameInstant(warsawZone).toLocalDate()
        }
        if (trimmed.length >= 10 && Regex("\\d{4}-\\d{2}-\\d{2}").matches(trimmed.substring(0, 10))) {
            runCatching { return LocalDate.parse(trimmed.substring(0, 10)) }
        }
        for (fmt in shortRfcDateFormatters) {
            runCatching { return LocalDate.parse(trimmed, fmt) }
        }
        return null
    }

    private fun formatDurationLabel(raw: String): String {
        if (raw.isBlank()) return ""
        val asSec = raw.toLongOrNull()
        return if (asSec != null && asSec > 0) "${(asSec / 60L).coerceAtLeast(1L)} min" else raw
    }

    // ========================================================================
    // PARSER POLSKICH DAT I ZAKRESÓW DAT (NP. "OD 1 MAJA DO 12 MAJA 2026 ROKU")
    // ========================================================================

    private data class PartialDateSpec(
        val day: Int?,
        val month: Int?,
        val year: Int?
    )

    private fun parsePolishDateRange(rawText: String): DateRangeFilter? {
        val preCleaned = rawText.lowercase(Locale.forLanguageTag("pl-PL"))
            .replace(Regex("\\bmają\\b"), "posiadaja")
        val ascii = stripPolishCharsKeepPunct(preCleaned)
        val currentYear = LocalDate.now(warsawZone).year

        val numericRangeRegex = Regex(
            "(?:od|miedzy|pomiedzy)?\\s*(\\d{1,2})[./-](\\d{1,2})(?:[./-](\\d{2,4}))?\\s*(?:do|a|-)\\s*(\\d{1,2})[./-](\\d{1,2})(?:[./-](\\d{2,4}))?"
        )
        numericRangeRegex.find(ascii)?.let { m ->
            val d1 = m.groupValues.toIntOrNull()
            val m1 = m.groupValues.toIntOrNull()
            val y1Raw = m.groupValues.toIntOrNull()
            val d2 = m.groupValues.toIntOrNull()
            val m2 = m.groupValues.toIntOrNull()
            val y2Raw = m.groupValues.toIntOrNull()
            val y2 = normalizeYear(y2Raw) ?: normalizeYear(y1Raw) ?: currentYear
            val y1 = normalizeYear(y1Raw) ?: if (m1 != null && m2 != null && m1 > m2) y2 - 1 else y2
            val start = safeLocalDate(y1, m1, d1)
            val end = safeLocalDate(y2, m2, d2)
            if (start != null && end != null) {
                val (s, e) = if (start.isAfter(end)) end to start else start to end
                return DateRangeFilter(s, e, "od ${formatSpokenPolishDate(s)} do ${formatSpokenPolishDate(e)} ${e.year} roku")
            }
        }

        if (findAllMonthsInTokens(tokenizeForDates(ascii)).isEmpty()) {
            val singleNum = Regex("\\b(\\d{1,2})[./-](\\d{1,2})[./-](\\d{4})\\b").find(ascii)
            if (singleNum != null) {
                val d = safeLocalDate(
                    singleNum.groupValues.toIntOrNull(),
                    singleNum.groupValues.toIntOrNull(),
                    singleNum.groupValues.toIntOrNull()
                )
                if (d != null) {
                    return DateRangeFilter(d, d, "z dnia ${formatSpokenPolishDate(d)} ${d.year} roku")
                }
            }
            return null
        }

        val rangeSplit = Regex("\\b(?:od|miedzy|pomiedzy)\\b\\s+(.+?)\\s+\\b(?:do|a)\\b\\s+(.+)").find(ascii)
        if (rangeSplit != null) {
            val leftPart = rangeSplit.groupValues
            val rightPart = rangeSplit.groupValues
            val leftSpec = extractPartialDate(leftPart)
            val rightSpec = extractPartialDate(rightPart)

            val endMonth = rightSpec.month ?: leftSpec.month
            val startMonth = leftSpec.month ?: endMonth
            val endYear = rightSpec.year ?: leftSpec.year ?: currentYear
            val startYear = leftSpec.year ?: if (startMonth != null && endMonth != null && startMonth > endMonth) {
                endYear - 1
            } else {
                endYear
            }

            if (startMonth != null && endMonth != null) {
                val startDay = leftSpec.day ?: 1
                val maxEndDay = runCatching { YearMonth.of(endYear, endMonth).lengthOfMonth() }.getOrDefault(31)
                val endDay = (rightSpec.day ?: maxEndDay).coerceAtMost(maxEndDay)
                val startDate = safeLocalDate(startYear, startMonth, startDay)
                val endDate = safeLocalDate(endYear, endMonth, endDay)
                if (startDate != null && endDate != null) {
                    val (s, e) = if (startDate.isAfter(endDate)) endDate to startDate else startDate to endDate
                    return DateRangeFilter(
                        startDate = s,
                        endDate = e,
                        spokenRangeLabel = "od ${formatSpokenPolishDate(s)} do ${formatSpokenPolishDate(e)} ${e.year} roku"
                    )
                }
            }
        }

        val singleSpec = extractPartialDate(ascii)
        val month = singleSpec.month ?: return null
        val year = singleSpec.year ?: currentYear
        return if (singleSpec.day != null) {
            val d = safeLocalDate(year, month, singleSpec.day) ?: return null
            DateRangeFilter(d, d, "z ${formatSpokenPolishDate(d)} $year roku")
        } else {
            val ym = runCatching { YearMonth.of(year, month) }.getOrNull() ?: return null
            DateRangeFilter(
                startDate = ym.atDay(1),
                endDate = ym.atEndOfMonth(),
                spokenRangeLabel = "z ${polishMonthGenitive(month)} $year roku"
            )
        }
    }

    private fun extractPartialDate(fragment: String): PartialDateSpec {
        val tokens = tokenizeForDates(fragment)
        var monthIdx = -1
        var monthVal: Int? = null
        for (i in tokens.indices) {
            val m = polishMonthToInt(tokens[i])
            if (m != null) {
                monthIdx = i
                monthVal = m
                break
            }
        }

        val yearVal = extractYearFromTokens(tokens)
        val daySearchTokens = if (monthIdx > 0) {
            tokens.subList((monthIdx - 3).coerceAtLeast(0), monthIdx)
        } else if (monthIdx < 0) {
            tokens
        } else {
            emptyList()
        }
        val dayVal = extractDayFromTokens(daySearchTokens)

        return PartialDateSpec(day = dayVal, month = monthVal, year = yearVal)
    }

    private fun extractDayFromTokens(tokens: List<String>): Int? {
        if (tokens.isEmpty()) return null
        for (t in tokens) {
            val d = t.toIntOrNull()
            if (d != null && d in 1..31) return d
        }
        var sum = 0
        var matched = false
        for (t in tokens) {
            val v = polishDayOrOrdinalWordToInt(t)
            if (v != null && v in 1..31) {
                if (sum in listOf(20, 30) && v in 1..9) {
                    sum += v
                } else {
                    sum = v
                }
                matched = true
            } else if (matched) {
                break
            }
        }
        return sum.takeIf { matched && it in 1..31 }
    }

    private fun extractYearFromTokens(tokens: List<String>): Int? {
        for (t in tokens) {
            val y = t.toIntOrNull()
            if (y != null && y in 2010..2099) return y
        }
        val tisIdx = tokens.indexOfFirst { it.startsWith("tysiac") }
        if (tisIdx >= 0) {
            val thousands = 2000
            var rem = 0
            for (i in (tisIdx + 1) until min(tokens.size, tisIdx + 4)) {
                val w = polishAnyNumberWordToLong(tokens[i])?.toInt()
                if (w != null && w in 1..99) rem += w
            }
            val candidate = thousands + rem
            if (candidate in 2010..2099) return candidate
        }
        return null
    }

    private fun normalizeYear(raw: Int?): Int? {
        if (raw == null) return null
        return when {
            raw in 2010..2099 -> raw
            raw in 10..99 -> 2000 + raw
            else -> null
        }
    }

    private fun safeLocalDate(year: Int?, month: Int?, day: Int?): LocalDate? {
        if (year == null || month == null || day == null) return null
        return runCatching { LocalDate.of(year, month, day) }.getOrNull()
    }

    private fun tokenizeForDates(ascii: String): List<String> {
        return ascii.replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
    }

    private fun findAllMonthsInTokens(tokens: List<String>): List<Int> =
        tokens.mapNotNull { polishMonthToInt(it) }

    private fun polishMonthToInt(token: String): Int? = when (token) {
        "styczen", "stycznia", "styczniu", "styczniem" -> 1
        "luty", "lutego", "lutym" -> 2
        "marzec", "marca", "marcu", "marcem" -> 3
        "kwiecien", "kwietnia", "kwietniu", "kwietniem" -> 4
        "maj", "maja", "maju", "majem" -> 5
        "czerwiec", "czerwca", "czerwcu", "czerwcem" -> 6
        "lipiec", "lipca", "lipcu", "lipcem" -> 7
        "sierpien", "sierpnia", "sierpniu", "sierpniem" -> 8
        "wrzesien", "wrzesnia", "wrzesniu", "wrzesniem" -> 9
        "pazdziernik", "pazdziernika", "pazdzierniku", "pazdziernikiem" -> 10
        "listopad", "listopada", "listopadzie", "listopadem" -> 11
        "grudzien", "grudnia", "grudniu", "grudniem" -> 12
        else -> null
    }

    private fun polishMonthGenitive(month: Int): String = when (month) {
        1 -> "stycznia"
        2 -> "lutego"
        3 -> "marca"
        4 -> "kwietnia"
        5 -> "maja"
        6 -> "czerwca"
        7 -> "lipca"
        8 -> "sierpnia"
        9 -> "września"
        10 -> "października"
        11 -> "listopada"
        12 -> "grudnia"
        else -> ""
    }

    private fun formatShortPolishDate(d: LocalDate): String =
        "${d.dayOfMonth} ${polishMonthGenitive(d.monthValue)} ${d.year}"

    private fun formatSpokenPolishDate(d: LocalDate): String =
        "${d.dayOfMonth} ${polishMonthGenitive(d.monthValue)}"

    // ========================================================================
    // DOPASOWYWANIE PODCASTÓW, NUMERÓW WYBORU I TYTUŁÓW ODCINKÓW
    // ========================================================================

    private fun matchPodcastInText(norm: String): PodcastPreset? {
        for (p in Catalog.podcasts) {
            val pNorm = normalizePl(p.name)
            if (norm.contains(pNorm)) return p
            if (p.keywords.any { kw -> norm.contains(normalizePl(kw)) }) return p
            val stems = podcastInflectedStems[p.name].orEmpty()
            if (stems.any { stem -> norm.contains(stem) }) return p
        }
        return null
    }

    private fun stripPodcastNameFromNorm(norm: String, preset: PodcastPreset): String {
        var res = norm.replace(normalizePl(preset.name), " ")
        preset.keywords.forEach { kw -> res = res.replace(normalizePl(kw), " ") }
        podcastInflectedStems[preset.name].orEmpty().forEach { stem ->
            res = Regex("\\b${Regex.escape(stem)}[a-z]*\\b").replace(res, " ")
        }
        return res.replace(Regex("\\s+"), " ").trim()
    }

    private fun extractTopicRemainderForPodcast(cleanedRaw: String, preset: PodcastPreset): String {
        val norm = stripPodcastNameFromNorm(normalizePl(stripActionVerbs(cleanedRaw)), preset)
        val stopWords = setOf(
            "podcast", "odcinek", "odcinki", "kanal", "wlacz", "pusc", "odtworz", "zagraj",
            "najnowszy", "ostatni", "o", "z", "na", "temat", "pod", "tytulem", "tytul"
        )
        return norm.split(Regex("\\s+"))
            .filter { it.isNotBlank() && it !in stopWords }
            .joinToString(" ")
            .trim()
    }

    private fun findBestTitleMatchIndex(spokenNorm: String, candidateTitles: List<String>): Int? {
        if (candidateTitles.isEmpty()) return null
        val stopWords = setOf(
            "wlacz", "pusc", "odtworz", "zagraj", "poprosze", "wybieram", "chce",
            "odcinek", "epizod", "podcast", "numer", "tytul", "ten", "ta", "to",
            "o", "z", "ze", "na", "w", "we", "i", "a", "do", "od", "po", "dla"
        )
        val queryWords = spokenNorm.split(Regex("\\s+"))
            .filter { it.length >= 3 && it !in stopWords }

        if (queryWords.isEmpty()) return null
        val joinedQuery = queryWords.joinToString(" ")

        var bestIdx = -1
        var bestScore = 0

        candidateTitles.forEachIndexed { idx, rawTitle ->
            val titleNorm = normalizePl(rawTitle)
            if (joinedQuery.length >= 5 && titleNorm.contains(joinedQuery)) {
                val exactBonus = 100 + joinedQuery.length
                if (exactBonus > bestScore) {
                    bestScore = exactBonus
                    bestIdx = idx
                }
                return@forEachIndexed
            }

            val titleWords = titleNorm.split(Regex("\\s+")).filter { it.length >= 3 }
            var score = 0
            for (qw in queryWords) {
                val exact = titleWords.any { it == qw }
                if (exact) {
                    score += 12
                } else {
                    val stemLen = min(qw.length, 5)
                    if (stemLen >= 4) {
                        val prefix = qw.substring(0, stemLen)
                        if (titleWords.any { tw -> tw.length >= stemLen && tw.startsWith(prefix) }) {
                            score += 8
                        }
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score
                bestIdx = idx
            }
        }

        return if (bestIdx >= 0 && bestScore >= 8) bestIdx else null
    }

    private fun extractSelectionNumber(norm: String): Int? {
        Regex("\\b(\\d{1,4})\\b").find(norm)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        val tokens = norm.split(Regex("\\s+")).filter { it.isNotBlank() }
        var acc = 0
        var any = false
        for (tok in tokens) {
            val v = polishAnyNumberWordToLong(tok)?.toInt()
            if (v != null && v > 0) {
                acc += v
                any = true
            } else if (any) {
                break
            }
        }
        return if (any && acc > 0) acc else null
    }

    private fun isPureOrdinalOrNumber(norm: String): Boolean {
        val tokens = norm.split(Regex("\\s+")).filter {
            it.isNotBlank() && it !in setOf("wlacz", "pusc", "wybieram", "poprosze", "odtworz", "numer", "nr")
        }
        if (tokens.isEmpty() || tokens.size > 2) return false
        return tokens.all { tok ->
            tok.toIntOrNull() != null || polishAnyNumberWordToLong(tok) != null
        }
    }

    private fun isPodcastCatalogListQuery(norm: String): Boolean {
        return (norm.contains("jakie sa podcast") || norm.contains("lista podcast") ||
            norm.contains("wymien podcast") || norm.contains("pokaz podcast") ||
            norm.contains("podaj podcast")) && matchPodcastInText(norm) == null
    }

    private fun isEpisodeListRequestWithoutDate(norm: String): Boolean {
        return norm.contains("jakie sa odcinki") || norm.contains("lista odcinkow") ||
            norm.contains("wymien odcinki") || norm.contains("ostatnie odcinki") ||
            norm.contains("najnowsze odcinki") || norm.endsWith(" odcinki")
    }

    private fun isExplicitGlobalOverrideCommand(raw: String, norm: String): Boolean {
        if (norm == "stop" || norm == "pauza" || norm == "zatrzymaj" || norm == "wstrzymaj") return true
        if (norm.contains("glosniej") || norm.contains("ciszej") || norm.contains("wycisz")) return true
        if (extractAbsoluteTargetSeconds(raw, norm) != null) return true
        if ((norm.contains("wlacz radio") || norm.contains("stacj")) && Catalog.radios.any { norm.contains(normalizePl(it.name)) }) {
            return true
        }
        return false
    }

    private fun shortenTitleForSpeech(title: String): String {
        val cleaned = title.replace(Regex("\\s*\\|\\s*.*$"), "").trim()
        return if (cleaned.length <= 78) cleaned else cleaned.take(75).substringBeforeLast(' ')
    }

    // ========================================================================
    // PARSERY CZASU ODCINKA (GODZINY, MINUTY, SEKUNDY: SKOK DO MIEJSCA I O CZAS)
    // ========================================================================

    private fun hasColonTimestamp(rawText: String): Boolean {
        return Regex("\\b\\d{1,3}:\\d{2}(?::\\d{2})?\\b").containsMatchIn(rawText)
    }

    private fun parseColonTimestampSeconds(rawText: String): Long? {
        Regex("\\b(\\d{1,2}):(\\d{2}):(\\d{2})\\b").find(rawText)?.let { m ->
            val h = m.groupValues.toLongOrNull() ?: return null
            val min = m.groupValues.toLongOrNull() ?: return null
            val s = m.groupValues.toLongOrNull() ?: return null
            if (min < 60L && s < 60L) return h * 3600L + min * 60L + s
        }
        Regex("\\b(\\d{1,3}):(\\d{2})\\b").find(rawText)?.let { m ->
            val min = m.groupValues.toLongOrNull() ?: return null
            val s = m.groupValues.toLongOrNull() ?: return null
            if (s < 60L) return min * 60L + s
        }
        return null
    }

    private fun hasTimeIndicator(norm: String): Boolean {
        return norm.contains("sek") || norm.contains("min") || norm.contains("godz") ||
            norm.contains("kwadrans") || norm.contains("pol ") || norm.contains("poltorej") ||
            Regex("\\d+").containsMatchIn(norm)
    }

    private fun hasExplicitTimeUnitWords(norm: String): Boolean {
        return Regex("\\b(godzin[aeyou]?|godz|minut[aeyou]?|min|sekund[aeyou]?|sek|kwadrans[aeu]?|poltorej|poltora)\\b")
            .containsMatchIn(norm)
    }

    /**
     * Rozpoznaje komendy skoku do konkretnego miejsca na osi czasu odcinka
     * (np. "przewiń do 1 godziny 20 minut", "ustaw na 45 minutę", "skocz do 30 sekundy",
     * "cofnij do 15 minuty", "włącz od 20 minuty", "przejdź do 1:15:30").
     * Zwraca docelowa pozycje w sekundach lub null, gdy komenda jest relatywna ("o 15 sekund").
     */
    private fun extractAbsoluteTargetSeconds(cleanedRaw: String, norm: String): Long? {
        // Wykluczamy glosnosc (np. "ustaw glosnosc na 50 procent")
        if (norm.contains("glosn") || norm.contains("procent") || norm.endsWith("%")) return null

        // Jawne "o <czas>" (np. "przewin o 2 minuty", "cofnij o godzine", "do przodu o 30 sekund") = zawsze skok relatywny!
        val hasRelativePrepositionO = Regex("\\b(?:przewin|cofnij|przeskocz|skocz|dalej|wstecz|przodu|tylu)\\s+o\\s+").containsMatchIn(norm) ||
            norm.startsWith("o ")
        if (hasRelativePrepositionO) return null

        // 1. Format zegarowy z dwukropkiem (np. "przewiń do 1:25:30", "ustaw 42:15", "o 1:20:00" po wykluczeniu powyzszego)
        val colonSec = parseColonTimestampSeconds(cleanedRaw)
        if (colonSec != null) {
            val hasRelativeDirectionOnly = (norm.contains("do przodu") || norm.contains("do tylu") || norm.contains("cofnij ")) &&
                !Regex("\\b(?:do|na|od|ustaw|przejdz)\\s+\\d{1,3}\\b").containsMatchIn(norm)
            if (!hasRelativeDirectionOnly) return colonSec
        }

        // Usuwamy zwroty kierunkowe "do przodu" / "do tylu", aby nie pomylic ich z przyimkiem "do <czasu>"
        val strippedDirections = norm
            .replace("do przodu", " ")
            .replace("do tylu", " ")
            .replace("w przod", " ")
            .replace("w tyl", " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (!hasExplicitTimeUnitWords(strippedDirections)) return null

        // Sprawdzamy wzorce wskazujace na konkretny punkt w odcinku:
        // - przyimki miejsca na osi czasu: "do <czas>", "na <czas>", "od <czas>", "w <czas>"
        // - czasowniki ustawiania pozycji: "ustaw <czas>", "przejdz <czas>", "skocz <czas>"
        val absTailMatch = Regex(
            "\\b(?:do|na|od|w)\\s+(?!poczatk|konc|nowa)(.+)$"
        ).find(strippedDirections)

        val directSetVerbMatch = if (absTailMatch == null) {
            Regex("\\b(?:ustaw|nastaw|przejdz|skocz)\\s+(?:czas\\s+)?(.+)$").find(strippedDirections)
        } else null

        val timePhrase = absTailMatch?.groupValues?.get(1)
            ?: directSetVerbMatch?.groupValues?.get(1)
            ?: return null

        if (!hasExplicitTimeUnitWords(timePhrase)) return null

        return parsePolishTimeExpressionSeconds(timePhrase, allowBareNumberWithoutUnit = false)
    }

    private fun parsePolishDurationSeconds(cleanedRaw: String, norm: String, defaultSeconds: Long): Long {
        parseColonTimestampSeconds(cleanedRaw)?.let { if (it > 0L) return it }
        val parsed = parsePolishTimeExpressionSeconds(norm, allowBareNumberWithoutUnit = true)
        return if (parsed != null && parsed > 0L) parsed else defaultSeconds
    }

    /**
     * Uniwersalny parser polskiego czasu obsługujący godziny, minuty i sekundy
     * zapisane cyframi oraz słownie (liczebniki główne i porządkowe we wszystkich przypadkach),
     * a także zwroty potoczne ("półtorej godziny", "pół godziny", "kwadrans", "półtorej minuty", "pół minuty").
     */
    private fun parsePolishTimeExpressionSeconds(
        normFragment: String,
        allowBareNumberWithoutUnit: Boolean
    ): Long? {
        val expanded = " $normFragment "
            .replace(Regex("\\bpoltorej\\s+godzin[aeyou]?\\b"), " 90 minut ")
            .replace(Regex("\\bpoltora\\s+godzin[aeyou]?\\b"), " 90 minut ")
            .replace(Regex("\\bpol\\s+godzin[aeyou]?\\b"), " 30 minut ")
            .replace(Regex("\\btrzy\\s+kwadrans[aeu]?\\b"), " 45 minut ")
            .replace(Regex("\\bpol\\s+kwadrans[aeu]?\\b"), " 450 sekund ")
            .replace(Regex("\\bkwadrans[aeu]?\\b"), " 15 minut ")
            .replace(Regex("\\bpoltorej\\s+minut[aeyou]?\\b"), " 90 sekund ")
            .replace(Regex("\\bpoltora\\s+minut[aeyou]?\\b"), " 90 sekund ")
            .replace(Regex("\\bpol\\s+minut[aeyou]?\\b"), " 30 sekund ")
            .trim()

        val tokens = expanded.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return null

        var totalSeconds = 0L
        var accNum = 0L
        var hasNum = false
        var matchedAnyUnit = false
        var lastUnit = ""

        for (tok in tokens) {
            if (tok == "i" || tok == "oraz" || tok == "z" || tok == "ze") continue

            // Obsluga sklejonych zapisow typu "1h", "45m", "30s", "20min", "15sek"
            val inlineUnit = Regex("^(\\d+)(godz|h|min|m|sek|s)$").find(tok)
            if (inlineUnit != null) {
                val v = inlineUnit.groupValues.toLongOrNull() ?: 0L
                when (inlineUnit.groupValues) {
                    "godz", "h" -> {
                        totalSeconds += v * 3600L
                        lastUnit = "h"
                    }
                    "min", "m" -> {
                        totalSeconds += v * 60L
                        lastUnit = "m"
                    }
                    else -> {
                        totalSeconds += v
                        lastUnit = "s"
                    }
                }
                accNum = 0L
                hasNum = false
                matchedAnyUnit = true
                continue
            }

            val numVal = tok.toLongOrNull() ?: polishAnyNumberWordToLong(tok)
            if (numVal != null) {
                accNum += numVal
                hasNum = true
                continue
            }

            when {
                tok.startsWith("godzin") || tok == "godz" || tok == "h" -> {
                    val h = if (hasNum) accNum else 1L
                    totalSeconds += h * 3600L
                    accNum = 0L
                    hasNum = false
                    matchedAnyUnit = true
                    lastUnit = "h"
                }
                tok.startsWith("minut") || tok == "min" || tok == "m" -> {
                    val m = if (hasNum) accNum else 1L
                    totalSeconds += m * 60L
                    accNum = 0L
                    hasNum = false
                    matchedAnyUnit = true
                    lastUnit = "m"
                }
                tok.startsWith("sekund") || tok == "sek" || tok == "s" -> {
                    val s = if (hasNum) accNum else if (matchedAnyUnit) 0L else 1L
                    totalSeconds += s
                    accNum = 0L
                    hasNum = false
                    matchedAnyUnit = true
                    lastUnit = "s"
                }
            }
        }

        // Dopelnienie skrotowej mowy potocznej np. "do 1 godziny 20" (= 1h 20m) lub "do 15 minuty 30" (= 15m 30s)
        if (hasNum) {
            when {
                matchedAnyUnit && lastUnit == "h" -> totalSeconds += accNum * 60L
                matchedAnyUnit && lastUnit == "m" -> totalSeconds += accNum
                !matchedAnyUnit && allowBareNumberWithoutUnit -> {
                    totalSeconds += accNum
                    matchedAnyUnit = true
                }
            }
        }

        return if (matchedAnyUnit) totalSeconds else null
    }

    private fun extractFirstNumber(norm: String): Int? {
        Regex("(\\d{1,3})").find(norm)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        var sum = 0
        var any = false
        for (tok in norm.split(Regex("\\s+"))) {
            val v = polishAnyNumberWordToLong(tok)
            if (v != null) {
                sum += v.toInt()
                any = true
            }
        }
        return if (any) sum else null
    }

    private fun polishDayOrOrdinalWordToInt(token: String): Int? = when (token) {
        "jeden", "jedna", "jedno", "jedynka", "jedynke",
        "pierwszy", "pierwsza", "pierwsze", "pierwszego", "pierwszej" -> 1
        "dwa", "dwie", "dwojka", "dwojke",
        "drugi", "druga", "drugie", "drugiego", "drugiej" -> 2
        "trzy", "trojka", "trojke",
        "trzeci", "trzecia", "trzecie", "trzeciego", "trzeciej" -> 3
        "cztery", "czworka", "czworke",
        "czwarty", "czwarta", "czwarte", "czwartego", "czwartej" -> 4
        "piec", "piatka", "piatke",
        "piaty", "piata", "piate", "piatego", "piatej" -> 5
        "szesc", "szostka", "szostke",
        "szosty", "szosta", "szoste", "szostego", "szostej" -> 6
        "siedem", "siodemka", "siodemke",
        "siodmy", "siodma", "siodme", "siodmego", "siodmej" -> 7
        "osiem", "osemka", "osemke",
        "osmy", "osma", "osme", "osmego", "osmej" -> 8
        "dziewiec", "dziewiatka", "dziewiatke",
        "dziewiaty", "dziewiata", "dziewiate", "dziewiatego", "dziewiatej" -> 9
        "dziesiec", "dziesiatka", "dziesiatke",
        "dziesiaty", "dziesiata", "dziesiate", "dziesiatego", "dziesiatej" -> 10
        "jedenascie", "jedenasty", "jedenasta", "jedenastego", "jedenastej" -> 11
        "dwanascie", "dwunasty", "dwunasta", "dwunastego", "dwunastej" -> 12
        "trzynascie", "trzynasty", "trzynasta", "trzynastego", "trzynastej" -> 13
        "czternascie", "czternasty", "czternasta", "czternastego", "czternastej" -> 14
        "pietnascie", "pietnasty", "pietnasta", "pietnastego", "pietnastej" -> 15
        "szesnascie", "szesnasty", "szesnasta", "szesnastego", "szesnastej" -> 16
        "siedemnascie", "siedemnasty", "siedemnasta", "siedemnastego", "siedemnastej" -> 17
        "osiemnascie", "osiemnasty", "osiemnasta", "osiemnastego", "osiemnastej" -> 18
        "dziewietnascie", "dziewietnasty", "dziewietnasta", "dziewietnastego", "dziewietnastej" -> 19
        "dwadziescia", "dwudziesty", "dwudziesta", "dwudziestego", "dwudziestej" -> 20
        "trzydziesci", "trzydziesty", "trzydziesta", "trzydziestego", "trzydziestej" -> 30
        else -> null
    }

    private fun polishAnyNumberWordToLong(token: String): Long? = when (token) {
        "zero", "zerowy", "zerowa", "zerowej" -> 0L
        "jeden", "jedna", "jedno", "jednej", "jednego", "jedynka", "jedynke",
        "pierwszy", "pierwsza", "pierwsze", "pierwszego", "pierwszej" -> 1L
        "dwa", "dwie", "dwoch", "dwom", "dwojka", "dwojke",
        "drugi", "druga", "drugie", "drugiego", "drugiej" -> 2L
        "trzy", "trzech", "trojka", "trojke",
        "trzeci", "trzecia", "trzecie", "trzeciego", "trzeciej" -> 3L
        "cztery", "czterech", "czworka", "czworke",
        "czwarty", "czwarta", "czwarte", "czwartego", "czwartej" -> 4L
        "piec", "pieciu", "piatka", "piatke",
        "piaty", "piata", "piate", "piatego", "piatej" -> 5L
        "szesc", "szesciu", "szostka", "szostke",
        "szosty", "szosta", "szoste", "szostego", "szostej" -> 6L
        "siedem", "siedmiu", "siodemka", "siodemke",
        "siodmy", "siodma", "siodme", "siodmego", "siodmej" -> 7L
        "osiem", "osmiu", "osemka", "osemke",
        "osmy", "osma", "osme", "osmego", "osmej" -> 8L
        "dziewiec", "dziewieciu", "dziewiatka", "dziewiatke",
        "dziewiaty", "dziewiata", "dziewiate", "dziewiatego", "dziewiatej" -> 9L
        "dziesiec", "dziesieciu", "dziesiatka", "dziesiatke",
        "dziesiaty", "dziesiata", "dziesiate", "dziesiatego", "dziesiatej" -> 10L
        "jedenascie", "jedenastu", "jedenasty", "jedenasta", "jedenastego", "jedenastej" -> 11L
        "dwanascie", "dwunastu", "dwunasty", "dwunasta", "dwunastego", "dwunastej" -> 12L
        "trzynascie", "trzynastu", "trzynasty", "trzynasta", "trzynastego", "trzynastej" -> 13L
        "czternascie", "czternastu", "czternasty", "czternasta", "czternastego", "czternastej" -> 14L
        "pietnascie", "pietnastu", "pietnasty", "pietnasta", "pietnastego", "pietnastej" -> 15L
        "szesnascie", "szesnastu", "szesnasty", "szesnasta", "szesnastego", "szesnastej" -> 16L
        "siedemnascie", "siedemnastu", "siedemnasty", "siedemnasta", "siedemnastego", "siedemnastej" -> 17L
        "osiemnascie", "osiemnastu", "osiemnasty", "osiemnasta", "osiemnastego", "osiemnastej" -> 18L
        "dziewietnascie", "dziewietnastu", "dziewietnasty", "dziewietnasta", "dziewietnastego", "dziewietnastej" -> 19L
        "dwadziescia", "dwudziestu", "dwudziesty", "dwudziesta", "dwudziestego", "dwudziestej" -> 20L
        "trzydziesci", "trzydziestu", "trzydziesty", "trzydziesta", "trzydziestego", "trzydziestej" -> 30L
        "czterdziesci", "czterdziestu", "czterdziesty", "czterdziesta", "czterdziestego", "czterdziestej" -> 40L
        "piecdziesiat", "piecdziesieciu", "piecdziesiaty", "piecdziesiata", "piecdziesiatego", "piecdziesiatej" -> 50L
        "szescdziesiat", "szescdziesieciu", "szescdziesiaty", "szescdziesiata", "szescdziesiatego", "szescdziesiatej" -> 60L
        "siedemdziesiat", "siedemdziesieciu", "siedemdziesiaty", "siedemdziesiata" -> 70L
        "osiemdziesiat", "osiemdziesieciu", "osiemdziesiaty", "osiemdziesiata" -> 80L
        "dziewiecdziesiat", "dziewiecdziesieciu", "dziewiecdziesiaty", "dziewiecdziesiata" -> 90L
        "sto", "stu", "setny", "setna", "setnej" -> 100L
        "dwiescie", "dwustu" -> 200L
        "trzysta", "trzystu" -> 300L
        "czterysta", "czterystu" -> 400L
        "piecset", "pieciuset" -> 500L
        else -> null
    }

    private fun formatClockPosition(totalSeconds: Long): String {
        val h = totalSeconds / 3600L
        val m = (totalSeconds % 3600L) / 60L
        val s = totalSeconds % 60L
        return if (h > 0L) {
            String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.ROOT, "%02d:%02d", m, s)
        }
    }

    private fun formatSpeechDuration(totalSec: Long): String {
        if (totalSec <= 0L) return "początek odcinka"
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L

        val parts = mutableListOf<String>()
        if (h > 0L) {
            parts.add(
                when {
                    h == 1L -> "1 godzinę"
                    h in 2L..4L -> "$h godziny"
                    else -> "$h godzin"
                }
            )
        }
        if (m > 0L) {
            parts.add(
                when {
                    m == 1L -> "1 minutę"
                    m in 2L..4L && (m < 10L || m > 20L) -> "$m minuty"
                    m > 20L && (m % 10L) in 2L..4L -> "$m minuty"
                    else -> "$m minut"
                }
            )
        }
        if (s > 0L) {
            parts.add(
                when {
                    s == 1L -> "1 sekundę"
                    s in 2L..4L && (s < 10L || s > 20L) -> "$s sekundy"
                    s > 20L && (s % 10L) in 2L..4L -> "$s sekundy"
                    else -> "$s sekund"
                }
            )
        }
        return parts.joinToString(" ")
    }

    private fun stripWakeWords(raw: String): String {
        return raw.trim()
            .replace(Regex("(?i)^\\s*(hej|halo|ej|ok|okej)?\\s*(joi|dżoj|dzoj|joy|majster|majstrze)[,\\s:.-]*"), "")
            .trim()
    }

    private fun stripActionVerbs(raw: String): String {
        return raw.trim()
            .replace(Regex("(?i)^\\s*(włącz|wlacz|puść|pusc|odtwórz|odtworz|zagraj|nastaw|ustaw|szukaj|znajdź|znajdz|zmień\\s+na|zmien\\s+na)\\s+(mi\\s+)?"), "")
            .trim()
    }

    private fun stripPolishCharsKeepPunct(lower: String): String {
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

    fun normalizePl(input: String?): String {
        if (input.isNullOrBlank()) return ""
        val lower = input.lowercase(Locale.forLanguageTag("pl-PL"))
        return stripPolishCharsKeepPunct(lower)
            .replace(Regex("[^a-z0-9%\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun sanitizeForPolishSpeech(raw: String): String {
        return raw
            .replace("K-2049", "K 2049")
            .replace("RNŚ", "Radio Nowy Świat")
            .replace(Regex("\\b357\\b"), "trzysta pięćdziesiąt siedem")
            .replace(Regex("[•/|_#*]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
```
