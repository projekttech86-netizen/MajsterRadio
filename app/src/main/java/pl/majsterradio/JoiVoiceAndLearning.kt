package pl.majsterradio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Rozpoznawanie podłączonych słuchawek z mikrofonem vs głośnika Bluetooth bez mikrofonu.
 * Dwuklik Vol+/Vol- wywołujący Joi jest aktywny wyłącznie wtedy, gdy podłączony jest zestaw
 * słuchawkowy posiadający wejście mikrofonowe (BT Hands-Free/BLE Headset/przewodowe/USB).
 */
object JoiHeadsetDetector {

    fun isHeadsetWithMicConnected(context: Context?): Boolean {
        val ctx = context ?: return false
        if (RadioCommander.isCarUiMode(ctx)) return false

        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)

            // 1. Słuchawki przewodowe z mikrofonem lub słuchawki USB z mikrofonem
            val hasWiredOrUsbOut = outputs.any { dev ->
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            val hasWiredOrUsbMic = inputs.any { dev ->
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            if (hasWiredOrUsbOut && hasWiredOrUsbMic) return true

            // 2. Słuchawki Bluetooth: muszą mieć profil wyjścia audio ORAZ wejście mikrofonowe BT
            // (zwykłe głośniki Bluetooth mają samo wyjście A2DP / BLE_SPEAKER bez mikrofonu SCO/BLE_HEADSET)
            val hasBtSpeakerOnly = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                outputs.any { it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER } &&
                outputs.none { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }

            if (hasBtSpeakerOnly) return false

            val hasBtAudioOut = outputs.any { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
            val hasBtHeadsetMic = inputs.any { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }

            hasBtAudioOut && hasBtHeadsetMic
        } catch (_: Throwable) {
            false
        }
    }

    fun isBluetoothSpeakerWithoutMicConnected(context: Context?): Boolean {
        val ctx = context ?: return false
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val hasAnyBtOut = outputs.any { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER || dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET))
            }
            hasAnyBtOut && !isHeadsetWithMicConnected(ctx)
        } catch (_: Throwable) {
            false
        }
    }

    fun describeCurrentAudioRoute(context: Context?): String {
        val ctx = context ?: return "Głośnik telefonu (dwuklik Vol wył.)"
        return when {
            RadioCommander.isCarUiMode(ctx) -> "Android Auto (dwuklik Vol wył.)"
            isHeadsetWithMicConnected(ctx) -> "Słuchawki z mikrofonem • Dwuklik Vol AKTYWNY"
            isBluetoothSpeakerWithoutMicConnected(ctx) -> "Głośnik Bluetooth bez mikrofonu • Dwuklik Vol WYŁ."
            else -> "Głośnik telefonu • Dwuklik Vol WYŁ."
        }
    }
}

/**
 * Odcisk akustyczny głosu właściciela (VoiceID) liczony w 100% lokalnie na urządzeniu:
 * - Częstotliwość podstawowa krtani (F0 w Hz) z autokorelacji pasma 75..340 Hz
 * - 8-pasmowy znormalizowany wektor barwy głosu (formanty 140..3600 Hz metodą Goertzela)
 * - Średni współczynnik przejść przez zero (ZCR)
 */
data class JoiVoicePrint(
    val f0MeanHz: Float,
    val f0StdHz: Float,
    val bandVector: FloatArray,
    val zcrMean: Float,
    val sampleCount: Int,
    val updatedAt: Long
)

object JoiVoiceIdManager {
    private const val PREF_VOICE = "k2049_joi_voice_id_v1"
    private const val KEY_VOICE_ENABLED = "voice_id_only_owner"
    private const val KEY_PROFILE_JSON = "owner_voiceprint_json"
    private const val SAMPLE_RATE = 16000

    // 8 pasm formantowych ludzkiego głosu (Hz)
    private val FORMANT_CENTER_HZ = floatArrayOf(
        180f, 320f, 520f, 820f, 1250f, 1850f, 2600f, 3400f
    )

    val ENROLLMENT_PROMPTS = listOf(
        "Próbka 1/3 • Powiedz normalnym głosem: „Hej Joi, słuchaj mojego głosu”",
        "Próbka 2/3 • Powiedz tak jak na co dzień: „Joi, włącz moje ulubione radio”",
        "Próbka 3/3 • Powiedz z lekkiego oddalenia: „Joi, ścisz trochę muzykę”"
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = ConcurrentHashMap.newKeySet<() -> Unit>()

    @Volatile private var cachedProfile: JoiVoicePrint? = null
    @Volatile private var profileLoaded: Boolean = false
    @Volatile var isEnrollingNow: Boolean = false
        private set

    private var enrollmentJob: Job? = null
    private val collectedSamples = ArrayList<JoiVoicePrint>(3)

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        mainHandler.post {
            for (l in listeners) runCatching { l.invoke() }
        }
    }

    fun hasEnrolledProfile(context: Context): Boolean = getProfile(context) != null

    fun isVoiceIdRestricted(context: Context): Boolean {
        if (!hasEnrolledProfile(context)) return false
        return context.applicationContext
            .getSharedPreferences(PREF_VOICE, Context.MODE_PRIVATE)
            .getBoolean(KEY_VOICE_ENABLED, true)
    }

    fun setVoiceIdRestricted(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_VOICE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_VOICE_ENABLED, enabled)
            .apply()
        notifyChanged()
    }

    fun getProfile(context: Context): JoiVoicePrint? {
        if (profileLoaded) return cachedProfile
        val raw = context.applicationContext
            .getSharedPreferences(PREF_VOICE, Context.MODE_PRIVATE)
            .getString(KEY_PROFILE_JSON, null)
        cachedProfile = if (raw.isNullOrBlank()) null else parseProfileJson(raw)
        profileLoaded = true
        return cachedProfile
    }

    fun clearProfile(context: Context) {
        cancelEnrollment()
        collectedSamples.clear()
        cachedProfile = null
        profileLoaded = true
        context.applicationContext
            .getSharedPreferences(PREF_VOICE, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PROFILE_JSON)
            .putBoolean(KEY_VOICE_ENABLED, false)
            .apply()
        notifyChanged()
    }

    fun getCollectedEnrollmentSteps(): Int = synchronized(collectedSamples) { collectedSamples.size }

    fun resetEnrollmentSteps() {
        cancelEnrollment()
        synchronized(collectedSamples) { collectedSamples.clear() }
        notifyChanged()
    }

    fun cancelEnrollment() {
        enrollmentJob?.cancel()
        enrollmentJob = null
        isEnrollingNow = false
        notifyChanged()
    }

    /**
     * Nagrywa pojedynczą próbkę głosu (~2,4 s) do konfiguracji profilu właściciela w Ustawieniach.
     * Po zebraniu 3 próbek automatycznie uśrednia i zapisuje profil VoiceID.
     */
    fun recordNextEnrollmentSample(
        context: Context,
        onProgressStatus: (String) -> Unit,
        onFinishedStep: (Boolean, Int, String) -> Unit
    ) {
        val app = context.applicationContext
        if (isEnrollingNow) return
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onFinishedStep(false, getCollectedEnrollmentSteps(), "Brak uprawnienia do mikrofonu.")
            return
        }

        isEnrollingNow = true
        notifyChanged()

        val wasMediaPlaying = RadioCommander.isPlaying
        if (wasMediaPlaying) {
            RadioCommander.player?.pause()
        }
        JoiAssistant.cancelActiveSession(app)

        enrollmentJob = scope.launch {
            val totalSamplesToRead = (SAMPLE_RATE * 2.4f).toInt()
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val buffer = ShortArray(totalSamplesToRead)
            var offset = 0
            var recordOk = false

            // Chwila ciszy, by VoiceGuardService zwolnił mikrofon, jeśli pracuje w tle
            try { Thread.sleep(240L) } catch (_: InterruptedException) {}

            val rec: AudioRecord? = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            } catch (_: Throwable) { null }

            if (rec == null) {
                isEnrollingNow = false
                mainHandler.post {
                    if (wasMediaPlaying) RadioCommander.player?.play()
                    onFinishedStep(false, getCollectedEnrollmentSteps(), "Mikrofon jest chwilowo zajęty — spróbuj ponownie.")
                    notifyChanged()
                }
                return@launch
            }

            try {
                rec.startRecording()
                val stepNum = (getCollectedEnrollmentSteps() + 1).coerceIn(1, 3)
                mainHandler.post {
                    onProgressStatus("🎙 Nagrywam próbkę $stepNum/3 — mów teraz wyraźnie...")
                }
                while (isActive && offset < totalSamplesToRead) {
                    val toRead = min(1024, totalSamplesToRead - offset)
                    val read = rec.read(buffer, offset, toRead)
                    if (read <= 0) break
                    offset += read
                }
                recordOk = offset >= SAMPLE_RATE
                runCatching { rec.stop() }
            } catch (_: Throwable) {
            } finally {
                runCatching { rec.release() }
            }

            val extracted = if (recordOk) extractVoicePrintFromPcm(buffer, offset) else null
            isEnrollingNow = false

            mainHandler.post {
                if (wasMediaPlaying) {
                    mainHandler.postDelayed({
                        if (!isEnrollingNow && !JoiAssistant.isSessionActive) {
                            RadioCommander.player?.play()
                        }
                    }, 250L)
                }

                if (extracted == null) {
                    onFinishedStep(
                        false,
                        getCollectedEnrollmentSteps(),
                        "Głos był zbyt cichy lub za krótki. Powtórz tę próbkę."
                    )
                    notifyChanged()
                    return@post
                }

                val countNow: Int
                var completedProfile: JoiVoicePrint? = null
                synchronized(collectedSamples) {
                    collectedSamples.add(extracted)
                    countNow = collectedSamples.size
                    if (countNow >= 3) {
                        completedProfile = mergeEnrollmentPrints(collectedSamples.toList())
                        collectedSamples.clear()
                    }
                }

                val ready = completedProfile
                if (ready != null) {
                    saveProfile(app, ready, enableRestriction = true)
                    onFinishedStep(
                        true,
                        3,
                        "✓ Zapisano Twój profil głosu (~${ready.f0MeanHz.toInt()} Hz)! Joi w Trybie Tło reaguje teraz na Twój głos."
                    )
                } else {
                    onFinishedStep(
                        true,
                        countNow,
                        "✓ Zapisano próbkę $countNow/3. Kliknij ponownie, aby nagrać próbkę ${countNow + 1}/3."
                    )
                }
                notifyChanged()
            }
        }
    }

    /**
     * Szybka weryfikacja próbki PCM 16 kHz w VoiceGuardService (~1,5 ms czasu CPU).
     * Zwraca wynik dopasowania 0.0..1.0 względem zapisanego głosu właściciela.
     */
    fun computeMatchSimilarity(context: Context, pcmWindow: ShortArray, length: Int): Float {
        val owner = getProfile(context) ?: return 1.0f
        val candidate = extractVoicePrintFromPcm(pcmWindow, length) ?: return 0.0f

        // 1. Podobieństwo kosinusowe 8-pasmowej barwy głosu (formantów)
        var dot = 0f
        var normA = 0f
        var normB = 0f
        val bands = min(owner.bandVector.size, candidate.bandVector.size)
        for (i in 0 until bands) {
            val a = owner.bandVector[i]
            val b = candidate.bandVector[i]
            dot += a * b
            normA += a * a
            normB += b * b
        }
        val cosineSim = if (normA > 1e-6f && normB > 1e-6f) {
            (dot / (sqrt(normA) * sqrt(normB))).coerceIn(0f, 1f)
        } else 0f

        // 2. Zgodność wysokości głosu F0 (odrzuca głosy o innej skali, np. lektorów TV)
        val pitchDiffHz = abs(owner.f0MeanHz - candidate.f0MeanHz)
        val toleranceHz = max(28f, owner.f0StdHz * 2.2f)
        val pitchSim = (1f - (pitchDiffHz / (toleranceHz * 2.4f))).coerceIn(0f, 1f)

        // 3. Zgodność artykulacji ZCR
        val zcrDiff = abs(owner.zcrMean - candidate.zcrMean)
        val zcrSim = (1f - (zcrDiff / 0.14f)).coerceIn(0f, 1f)

        return (cosineSim * 0.56f + pitchSim * 0.32f + zcrSim * 0.12f).coerceIn(0f, 1f)
    }

    fun matchesOwnerVoice(
        context: Context,
        pcmWindow: ShortArray,
        length: Int,
        sensitivityLevel: Int
    ): Boolean {
        if (!isVoiceIdRestricted(context)) return true
        val sim = computeMatchSimilarity(context, pcmWindow, length)
        val requiredSim = when (sensitivityLevel.coerceIn(1, 5)) {
            1 -> 0.80f
            2 -> 0.77f
            3 -> 0.74f
            4 -> 0.70f
            else -> 0.66f
        }
        return sim >= requiredSim
    }

    /**
     * W Trybie Nauki delikatnie doucza profil głosu właściciela po udanej komendzie głosowej.
     */
    fun adaptProfileFromConfirmedTurn(context: Context, pcmWindow: ShortArray, length: Int) {
        if (!JoiLearningStore.isLearningModeEnabled(context)) return
        val existing = getProfile(context) ?: return
        val sample = extractVoicePrintFromPcm(pcmWindow, length) ?: return
        val sim = computeMatchSimilarity(context, pcmWindow, length)
        if (sim < 0.62f) return

        val alpha = 0.08f
        val newBands = FloatArray(existing.bandVector.size) { idx ->
            existing.bandVector[idx] * (1f - alpha) + sample.bandVector.getOrElse(idx) { 0f } * alpha
        }
        normalizeL2InPlace(newBands)
        val newF0 = existing.f0MeanHz * (1f - alpha) + sample.f0MeanHz * alpha
        val newStd = (existing.f0StdHz * 0.92f + abs(sample.f0MeanHz - newF0) * 0.08f).coerceIn(12f, 48f)
        val newZcr = existing.zcrMean * (1f - alpha) + sample.zcrMean * alpha

        val updated = JoiVoicePrint(
            f0MeanHz = newF0,
            f0StdHz = newStd,
            bandVector = newBands,
            zcrMean = newZcr,
            sampleCount = (existing.sampleCount + 1).coerceAtMost(999),
            updatedAt = System.currentTimeMillis()
        )
        saveProfile(context, updated, enableRestriction = isVoiceIdRestricted(context))
    }

    fun extractVoicePrintFromPcm(pcm: ShortArray, length: Int): JoiVoicePrint? {
        val safeLen = min(length, pcm.size)
        if (safeLen < 2048) return null

        val frameSize = 512
        val hop = 256
        val bandSums = FloatArray(FORMANT_CENTER_HZ.size)
        val f0Values = ArrayList<Float>(32)
        var zcrSum = 0f
        var voicedFrames = 0

        var start = 0
        while (start + frameSize <= safeLen) {
            var sq = 0.0
            var zc = 0
            var prev = pcm[start].toInt()
            for (i in 0 until frameSize) {
                val s = pcm[start + i].toInt()
                if ((s >= 0 && prev < 0) || (s < 0 && prev >= 0)) zc++
                prev = s
                val v = s / 32768.0
                sq += v * v
            }
            val rms = sqrt(sq / frameSize).toFloat()
            val zcr = zc.toFloat() / frameSize.toFloat()

            // Bierzemy pod uwagę wyłącznie dźwięczne ramki mowy (odrzucamy ciszę i szumy syczące)
            if (rms >= 0.014f && zcr in 0.018f..0.26f) {
                val f0 = estimatePitchHzAutocorr(pcm, start, frameSize)
                if (f0 in 72f..345f) {
                    f0Values.add(f0)
                }
                for (b in FORMANT_CENTER_HZ.indices) {
                    val power = goertzelPower(pcm, start, frameSize, FORMANT_CENTER_HZ[b])
                    bandSums[b] += ln(1f + power * 120f)
                }
                zcrSum += zcr
                voicedFrames++
            }
            start += hop
        }

        if (voicedFrames < 4 || f0Values.isEmpty()) return null

        for (b in bandSums.indices) {
            bandSums[b] /= voicedFrames.toFloat()
        }
        normalizeL2InPlace(bandSums)

        f0Values.sort()
        val trim = (f0Values.size * 0.15f).toInt()
        val trimmedF0 = if (f0Values.size >= 5) {
            f0Values.subList(trim, (f0Values.size - trim).coerceAtLeast(trim + 1))
        } else f0Values

        val meanF0 = trimmedF0.average().toFloat()
        var varF0 = 0f
        for (v in trimmedF0) {
            val d = v - meanF0
            varF0 += d * d
        }
        val stdF0 = sqrt(varF0 / trimmedF0.size.coerceAtLeast(1)).coerceIn(12f, 45f)

        return JoiVoicePrint(
            f0MeanHz = meanF0,
            f0StdHz = stdF0,
            bandVector = bandSums,
            zcrMean = zcrSum / voicedFrames.toFloat(),
            sampleCount = 1,
            updatedAt = System.currentTimeMillis()
        )
    }

    private fun estimatePitchHzAutocorr(pcm: ShortArray, offset: Int, len: Int): Float {
        val minLag = SAMPLE_RATE / 345 // ~46 próbek
        val maxLag = SAMPLE_RATE / 72  // ~222 próbki
        if (len <= maxLag + 16) return 0f

        var zeroLagEnergy = 0.0
        for (i in 0 until len) {
            val v = pcm[offset + i] / 32768.0
            zeroLagEnergy += v * v
        }
        if (zeroLagEnergy < 1e-5) return 0f

        var bestCorr = 0.0
        var bestLag = 0
        for (lag in minLag..maxLag) {
            var corr = 0.0
            val count = len - lag
            for (i in 0 until count step 2) {
                val a = pcm[offset + i] / 32768.0
                val b = pcm[offset + i + lag] / 32768.0
                corr += a * b
            }
            corr *= 2.0
            if (corr > bestCorr) {
                bestCorr = corr
                bestLag = lag
            }
        }
        val normCorr = bestCorr / zeroLagEnergy
        return if (bestLag > 0 && normCorr >= 0.26) (SAMPLE_RATE.toFloat() / bestLag.toFloat()) else 0f
    }

    private fun goertzelPower(pcm: ShortArray, offset: Int, len: Int, targetHz: Float): Float {
        val k = ((len * targetHz) / SAMPLE_RATE).toInt().coerceAtLeast(1)
        val omega = (2.0 * PI * k) / len.toDouble()
        val coeff = (2.0 * cos(omega)).toFloat()
        var s0: Float
        var s1 = 0f
        var s2 = 0f
        for (i in 0 until len) {
            val sample = (pcm[offset + i] / 32768f)
            s0 = sample + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        val power = s2 * s2 + s1 * s1 - coeff * s1 * s2
        return max(0f, power / (len * len).toFloat())
    }

    private fun mergeEnrollmentPrints(prints: List<JoiVoicePrint>): JoiVoicePrint {
        val count = prints.size.coerceAtLeast(1)
        val bands = FloatArray(FORMANT_CENTER_HZ.size)
        var f0Sum = 0f
        var zcrSum = 0f
        for (p in prints) {
            f0Sum += p.f0MeanHz
            zcrSum += p.zcrMean
            for (i in bands.indices) {
                bands[i] += p.bandVector.getOrElse(i) { 0f }
            }
        }
        for (i in bands.indices) bands[i] /= count.toFloat()
        normalizeL2InPlace(bands)

        val meanF0 = f0Sum / count.toFloat()
        var f0Spread = 0f
        for (p in prints) {
            val d = p.f0MeanHz - meanF0
            f0Spread += d * d
        }
        val stdF0 = max(16f, sqrt(f0Spread / count.toFloat()) + 10f).coerceAtMost(48f)

        return JoiVoicePrint(
            f0MeanHz = meanF0,
            f0StdHz = stdF0,
            bandVector = bands,
            zcrMean = zcrSum / count.toFloat(),
            sampleCount = count,
            updatedAt = System.currentTimeMillis()
        )
    }

    private fun normalizeL2InPlace(vec: FloatArray) {
        var sq = 0f
        for (v in vec) sq += v * v
        val norm = sqrt(sq)
        if (norm > 1e-6f) {
            for (i in vec.indices) vec[i] /= norm
        }
    }

    private fun saveProfile(context: Context, profile: JoiVoicePrint, enableRestriction: Boolean) {
        cachedProfile = profile
        profileLoaded = true
        val bandArr = JSONArray()
        profile.bandVector.forEach { bandArr.put(it.toDouble()) }
        val json = JSONObject().apply {
            put("f0MeanHz", profile.f0MeanHz.toDouble())
            put("f0StdHz", profile.f0StdHz.toDouble())
            put("bands", bandArr)
            put("zcrMean", profile.zcrMean.toDouble())
            put("sampleCount", profile.sampleCount)
            put("updatedAt", profile.updatedAt)
        }
        context.applicationContext
            .getSharedPreferences(PREF_VOICE, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PROFILE_JSON, json.toString())
            .putBoolean(KEY_VOICE_ENABLED, enableRestriction)
            .apply()
    }

    private fun parseProfileJson(raw: String): JoiVoicePrint? {
        return try {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("bands") ?: return null
            val vec = FloatArray(arr.length()) { idx -> arr.optDouble(idx, 0.0).toFloat() }
            if (vec.isEmpty()) return null
            JoiVoicePrint(
                f0MeanHz = o.optDouble("f0MeanHz", 135.0).toFloat(),
                f0StdHz = o.optDouble("f0StdHz", 24.0).toFloat(),
                bandVector = vec,
                zcrMean = o.optDouble("zcrMean", 0.08).toFloat(),
                sampleCount = o.optInt("sampleCount", 3),
                updatedAt = o.optLong("updatedAt", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Pamięć Trybu Nauki Joi:
 * Przechowuje korekty użytkownika („kiedy mówię X, wykonaj Y”) z dopasowaniem dokładnym
 * oraz przybliżonym (odpornym na drobne przekręcenia rozpoznawania mowy STT).
 */
data class LearnedCommandRule(
    val heardPhraseRaw: String,
    val heardNorm: String,
    val targetCommandRaw: String,
    val hitsCount: Int = 1,
    val updatedAt: Long = System.currentTimeMillis()
)

data class JoiTurnFeedbackState(
    val heardRaw: String,
    val heardNorm: String,
    val executedCommand: String,
    val joiReply: String,
    val createdAtElapsedMs: Long = SystemClock.elapsedRealtime()
)

object JoiLearningStore {
    private const val PREF_LEARN = "k2049_joi_learning_v1"
    private const val KEY_LEARNING_MODE = "learning_mode_active"
    private const val KEY_RULES_JSON = "learned_rules_json"
    private const val MAX_RULES_BYTES = 384 * 1024

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = ConcurrentHashMap.newKeySet<() -> Unit>()

    @Volatile var lastTurnForFeedback: JoiTurnFeedbackState? = null
        private set

    @Volatile var lastTriggeredAudioPcm: ShortArray? = null
    @Volatile var lastTriggeredAudioLen: Int = 0

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        mainHandler.post {
            for (l in listeners) runCatching { l.invoke() }
        }
    }

    fun isLearningModeEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREF_LEARN, Context.MODE_PRIVATE)
            .getBoolean(KEY_LEARNING_MODE, false)

    fun setLearningModeEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_LEARN, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LEARNING_MODE, enabled)
            .apply()
        if (!enabled) {
            lastTurnForFeedback = null
        }
        notifyChanged()
    }

    fun recordTurnForFeedback(
        context: Context,
        heardRaw: String,
        executedCommand: String,
        joiReply: String
    ) {
        val cleanRaw = heardRaw.trim()
        val norm = cleanWakeWords(cleanRaw.normalizePl())
        if (norm.isBlank()) return
        if (!isLearningModeEnabled(context)) {
            lastTurnForFeedback = null
            return
        }
        lastTurnForFeedback = JoiTurnFeedbackState(
            heardRaw = cleanRaw,
            heardNorm = norm,
            executedCommand = executedCommand.trim(),
            joiReply = joiReply.trim()
        )
        notifyChanged()
    }

    fun confirmLastTurnGood(context: Context) {
        val turn = lastTurnForFeedback
        lastTurnForFeedback = null

        val pcm = lastTriggeredAudioPcm
        val pcmLen = lastTriggeredAudioLen
        if (pcm != null && pcmLen >= 2048) {
            JoiVoiceIdManager.adaptProfileFromConfirmedTurn(context, pcm, pcmLen)
        }

        if (turn != null) {
            val rules = getAllRules(context).toMutableList()
            val idx = rules.indexOfFirst { it.heardNorm == turn.heardNorm }
            if (idx >= 0) {
                val old = rules[idx]
                rules[idx] = old.copy(hitsCount = old.hitsCount + 1, updatedAt = System.currentTimeMillis())
                saveRulesInternal(context, rules)
            }
        }
        notifyChanged()
    }

    fun dismissTurnFeedback() {
        lastTurnForFeedback = null
        notifyChanged()
    }

    fun saveCorrectionRule(
        context: Context,
        heardRaw: String,
        shouldDoCommandRaw: String
    ): LearnedCommandRule? {
        val cleanHeard = heardRaw.trim()
        val normHeard = cleanWakeWords(cleanHeard.normalizePl())
        val cleanTarget = shouldDoCommandRaw.trim()
        if (normHeard.length < 2 || cleanTarget.length < 2) return null

        val current = getAllRules(context).toMutableList()
        val existingIdx = current.indexOfFirst { it.heardNorm == normHeard }
        val prevHits = if (existingIdx >= 0) current[existingIdx].hitsCount else 0
        if (existingIdx >= 0) current.removeAt(existingIdx)

        val newRule = LearnedCommandRule(
            heardPhraseRaw = cleanHeard,
            heardNorm = normHeard,
            targetCommandRaw = cleanTarget,
            hitsCount = prevHits + 1,
            updatedAt = System.currentTimeMillis()
        )
        current.add(0, newRule)
        saveRulesInternal(context, current)
        lastTurnForFeedback = null

        val pcm = lastTriggeredAudioPcm
        val pcmLen = lastTriggeredAudioLen
        if (pcm != null && pcmLen >= 2048) {
            JoiVoiceIdManager.adaptProfileFromConfirmedTurn(context, pcm, pcmLen)
        }

        notifyChanged()
        return newRule
    }

    fun deleteRule(context: Context, heardNorm: String) {
        val updated = getAllRules(context).filterNot { it.heardNorm == heardNorm }
        saveRulesInternal(context, updated)
        notifyChanged()
    }

    fun clearAllRules(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREF_LEARN, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_RULES_JSON)
            .apply()
        notifyChanged()
    }

    fun getAllRules(context: Context): List<LearnedCommandRule> {
        val raw = context.applicationContext
            .getSharedPreferences(PREF_LEARN, Context.MODE_PRIVATE)
            .getString(KEY_RULES_JSON, null) ?: return emptyList()
        val out = ArrayList<LearnedCommandRule>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val hn = o.optString("hn").trim()
                val tc = o.optString("tc").trim()
                if (hn.isNotBlank() && tc.isNotBlank()) {
                    out.add(
                        LearnedCommandRule(
                            heardPhraseRaw = o.optString("hr", hn),
                            heardNorm = hn,
                            targetCommandRaw = tc,
                            hitsCount = o.optInt("hc", 1),
                            updatedAt = o.optLong("ts", 0L)
                        )
                    )
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    /**
     * Sprawdza, czy wypowiedziana komenda pasuje do nauczonej przez użytkownika reguły
     * (dokładnie lub z drobną odchyłką fonetyczną STT).
     */
    fun findMatchingRule(context: Context, rawOrNormInput: String): LearnedCommandRule? {
        val inputNorm = cleanWakeWords(rawOrNormInput.normalizePl())
        if (inputNorm.length < 2) return null

        val rules = getAllRules(context)
        if (rules.isEmpty()) return null

        // 1. Dokładne dopasowanie znormalizowane
        rules.firstOrNull { it.heardNorm == inputNorm }?.let { return it }

        // 2. Dopasowanie przybliżone (odporne na literówki rozpoznawania mowy Google)
        var bestRule: LearnedCommandRule? = null
        var bestScore = 0f

        for (rule in rules) {
            val sim = phraseSimilarity(inputNorm, rule.heardNorm)
            if (sim > bestScore) {
                bestScore = sim
                bestRule = rule
            }
        }

        return if (bestScore >= 0.80f) bestRule else null
    }

    private fun phraseSimilarity(a: String, b: String): Float {
        if (a == b) return 1.0f
        val maxLen = max(a.length, b.length)
        if (maxLen < 4) return 0f

        val dist = levenshteinDistance(a, b)
        val charSim = 1f - (dist.toFloat() / maxLen.toFloat())

        val wordsA = a.split(" ").filter { it.length >= 2 }.toSet()
        val wordsB = b.split(" ").filter { it.length >= 2 }.toSet()
        val tokenSim = if (wordsA.isNotEmpty() && wordsB.isNotEmpty()) {
            val inter = wordsA.intersect(wordsB).size.toFloat()
            val union = wordsA.union(wordsB).size.toFloat()
            inter / union
        } else 0f

        return max(charSim, tokenSim * 0.96f)
    }

    private fun levenshteinDistance(s1: String, s2: String): Int {
        if (abs(s1.length - s2.length) > 8) return max(s1.length, s2.length)
        val prev = IntArray(s2.length + 1) { it }
        val curr = IntArray(s2.length + 1)
        for (i in s1.indices) {
            curr[0] = i + 1
            for (j in s2.indices) {
                val cost = if (s1[i] == s2[j]) 0 else 1
                curr[j + 1] = min(min(curr[j] + 1, prev[j + 1] + 1), prev[j] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, prev.size)
        }
        return prev[s2.length]
    }

    private fun cleanWakeWords(norm: String): String {
        var s = norm.trim()
        val prefixes = listOf("hej joi ", "halo joi ", "ok joi ", "joi ", "dzoj ", "dzoi ", "joy ", "jola ")
        for (p in prefixes) {
            if (s.startsWith(p)) {
                s = s.removePrefix(p).trim()
                break
            }
        }
        return s
    }

    private fun saveRulesInternal(context: Context, list: List<LearnedCommandRule>) {
        val working = list.take(200).toMutableList()
        var jsonStr: String
        while (true) {
            val arr = JSONArray()
            for (r in working) {
                arr.put(
                    JSONObject().apply {
                        put("hr", r.heardPhraseRaw)
                        put("hn", r.heardNorm)
                        put("tc", r.targetCommandRaw)
                        put("hc", r.hitsCount)
                        put("ts", r.updatedAt)
                    }
                )
            }
            jsonStr = arr.toString()
            if (jsonStr.toByteArray(Charsets.UTF_8).size <= MAX_RULES_BYTES || working.size <= 5) break
            working.removeAt(working.lastIndex)
        }

        context.applicationContext
            .getSharedPreferences(PREF_LEARN, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RULES_JSON, jsonStr)
            .apply()
    }
}
