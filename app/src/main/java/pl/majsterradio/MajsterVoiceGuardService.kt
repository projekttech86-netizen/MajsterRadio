package pl.majsterradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Usługa pierwszoplanowa czuwania głosowego Joi w tle (VoiceGuardService):
 * - trójstopniowy filtr stuknięć narzędzi i hałasów warsztatowych (Crest Factor + holdoff + ZCR),
 * - bufor pierścieniowy PCM (~1,28 s) z lokalną weryfikacją barwy i wysokości głosu właściciela (VoiceID),
 * - automatyczna adaptacja progu odcięcia przy włączonym telewizorze lub radiu w tle.
 *
 * Wydzielona z MajsterCore.kt (zachowuje pełną nazwę klasy pl.majsterradio.VoiceGuardService dla AndroidManifest.xml).
 */
class VoiceGuardService : Service() {

    companion object {
        @Volatile var guardEnabled: Boolean = false
        @Volatile var guardSensitivity: Int = 3
        @Volatile private var sensitivityLoaded: Boolean = false
        @Volatile private var consecutiveRejectedWakes: Int = 0
        @Volatile private var lastRejectionElapsedMs: Long = 0L

        private const val PREF_GUARD = "majster_prefs"
        private const val KEY_GUARD_SENSITIVITY = "voice_guard_sensitivity_v1"
        private const val BROADCAST_GUARD_CHANGED = "pl.majsterradio.VOICE_GUARD_CHANGED"

        fun noteBackgroundWakeRejected() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastRejectionElapsedMs > 45_000L) {
                consecutiveRejectedWakes = 1
            } else {
                consecutiveRejectedWakes = (consecutiveRejectedWakes + 1).coerceAtMost(8)
            }
            lastRejectionElapsedMs = now
        }

        fun resetRejectedWakes() {
            consecutiveRejectedWakes = 0
        }

        fun getSensitivity(context: Context): Int {
            if (!sensitivityLoaded) {
                val saved = context.applicationContext
                    .getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE)
                    .getInt(KEY_GUARD_SENSITIVITY, 3)
                    .coerceIn(1, 5)
                guardSensitivity = saved
                sensitivityLoaded = true
            }
            return guardSensitivity
        }

        fun setSensitivity(context: Context, level: Int): Int {
            val clamped = level.coerceIn(1, 5)
            guardSensitivity = clamped
            sensitivityLoaded = true
            consecutiveRejectedWakes = 0
            val app = context.applicationContext
            app.getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_GUARD_SENSITIVITY, clamped)
                .apply()
            if (guardEnabled) {
                val voiceTag = if (JoiVoiceIdManager.isVoiceIdRestricted(app)) " • TWÓJ GŁOS" else ""
                RadioCommander.guardStatusText = "AKTYWNY (CZUŁOŚĆ $clamped/5$voiceTag)"
            }
            runCatching { app.sendBroadcast(Intent(BROADCAST_GUARD_CHANGED).setPackage(app.packageName)) }
            RadioCommander.notifyUiState(app)
            return clamped
        }

        fun getSensitivityShortTitle(level: Int = guardSensitivity): String = when (level.coerceIn(1, 5)) {
            1 -> "Bardzo niska"
            2 -> "Niska"
            3 -> "Standardowa"
            4 -> "Wysoka"
            else -> "Maksymalna"
        }

        fun getSensitivityDescription(level: Int = guardSensitivity): String = when (level.coerceIn(1, 5)) {
            1 -> "Poziom 1/5 (Bardzo niska) — Remont, warsztat, stuknięcia narzędzi i głośne auto. Maksymalny filtr uderzeń."
            2 -> "Poziom 2/5 (Niska) — Jazda miejska i telewizor w tle. Odporność na hałas otoczenia."
            3 -> "Poziom 3/5 (Standardowa) — Zbalansowany próg nasłuchu z filtrem stuknięć i weryfikacją VoiceID."
            4 -> "Poziom 4/5 (Wysoka) — Dom lub biuro. Wyłapuje spokojny głos z większej odległości."
            else -> "Poziom 5/5 (Maksymalna) — Cichy pokój lub noc. Reaguje nawet na ciche zawołanie „Joi”."
        }

        fun getWakeRmsDbThreshold(level: Int = guardSensitivity): Float = when (level.coerceIn(1, 5)) {
            1 -> 6.8f
            2 -> 5.6f
            3 -> 4.5f
            4 -> 3.3f
            else -> 2.4f
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var workerThread: Thread? = null
    @Volatile private var running = false

    override fun onCreate() {
        super.onCreate()
        RadioCommander.init(this)
        getSensitivity(this)
        val chId = "k2049_guard_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(chId, "Czuwanie Głosowe Joi K-2049", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, chId)
            .setContentTitle("K-2049 • Joi czuwa w tle")
            .setContentText("Powiedz „Joi” lub kliknij 1× w słuchawkę")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(2049, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(2049, notif)
        }

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajsterRadio::JoiGuardLock").apply {
            acquire(10 * 60 * 60 * 1000L)
        }

        running = true
        guardEnabled = true
        syncGuardPrefsAndBroadcast(true)
        val voiceBadge = if (JoiVoiceIdManager.isVoiceIdRestricted(this)) " • VOICE-ID" else ""
        updateGuardUi("AKTYWNY (CZUŁOŚĆ $guardSensitivity/5$voiceBadge) • POWIEDZ „JOI”")
        startStandbyLoop()
    }

    private fun syncGuardPrefsAndBroadcast(active: Boolean) {
        getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("voice_guard_active", active)
            .apply()
        runCatching { sendBroadcast(Intent(BROADCAST_GUARD_CHANGED).setPackage(packageName)) }
    }

    private fun updateGuardUi(txt: String) {
        Handler(Looper.getMainLooper()).post {
            RadioCommander.guardStatusText = txt
            RadioCommander.onStateChanged?.invoke()
        }
    }

    private fun startStandbyLoop() {
        workerThread = Thread {
            val sr = 16000
            val frameSamples = 512
            val minBuf = AudioRecord.getMinBufferSize(
                sr,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)
            val frame = ShortArray(frameSamples)

            val ringCapacity = 20480
            val pcmRing = ShortArray(ringCapacity)
            var ringWritePos: Int
            var ringFilled: Int
            val linearVoiceBuf = ShortArray(ringCapacity)

            var rollingFloor = 0.018f
            var activeSessionObservedSinceMs = 0L

            while (running && !Thread.currentThread().isInterrupted) {
                if (JoiVoiceIdManager.isEnrollingNow) {
                    try { Thread.sleep(220) } catch (_: InterruptedException) { break }
                    continue
                }

                if (JoiAssistant.isSessionActive) {
                    val now = SystemClock.elapsedRealtime()
                    if (activeSessionObservedSinceMs == 0L) {
                        activeSessionObservedSinceMs = now
                    } else if (now - activeSessionObservedSinceMs > 20_000L) {
                        JoiAssistant.cancelActiveSession(applicationContext)
                        activeSessionObservedSinceMs = 0L
                    }
                    try { Thread.sleep(160) } catch (_: InterruptedException) { break }
                    continue
                }
                activeSessionObservedSinceMs = 0L

                val rec: AudioRecord? = try {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sr,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2
                    ).takeIf { it.state == AudioRecord.STATE_INITIALIZED } ?: AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sr,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2
                    )
                } catch (_: Throwable) {
                    updateGuardUi("BRAK UPRAWNIEŃ MIKROFONU")
                    return@Thread
                }

                if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { rec?.release() }
                    try { Thread.sleep(650) } catch (_: InterruptedException) { break }
                    continue
                }

                val headsetActive = RadioCommander.isExternalHeadsetOutputConnected(applicationContext)
                val aec = if (!headsetActive) {
                    runCatching {
                        if (AcousticEchoCanceler.isAvailable()) {
                            AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                        } else null
                    }.getOrNull()
                } else null

                val ns = runCatching {
                    if (NoiseSuppressor.isAvailable()) {
                        NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                    } else null
                }.getOrNull()

                var triggeredWake = false
                try {
                    rec.startRecording()
                    val voiceTag = if (JoiVoiceIdManager.isVoiceIdRestricted(applicationContext)) " • TWÓJ GŁOS" else ""
                    updateGuardUi("AKTYWNY (CZUŁOŚĆ $guardSensitivity/5$voiceTag) • POWIEDZ „JOI”")
                    var speechFrames = 0
                    var impactHoldoffFrames = 0
                    var voiceMismatchCooldownFrames = 0
                    var prevRms = rollingFloor
                    ringWritePos = 0
                    ringFilled = 0

                    while (running && !Thread.currentThread().isInterrupted &&
                        !JoiAssistant.isSessionActive && !JoiVoiceIdManager.isEnrollingNow
                    ) {
                        val n = rec.read(frame, 0, frameSamples)
                        if (n <= 0) continue

                        for (i in 0 until n) {
                            pcmRing[ringWritePos] = frame[i]
                            ringWritePos = (ringWritePos + 1) % ringCapacity
                        }
                        ringFilled = min(ringCapacity, ringFilled + n)

                        var sumSq = 0.0
                        var peakAbs = 0
                        var zeroCrossings = 0
                        var prevSample = frame[0].toInt()
                        for (i in 0 until n) {
                            val s = frame[i].toInt()
                            val absS = abs(s)
                            if (absS > peakAbs) peakAbs = absS
                            if ((s >= 0 && prevSample < 0) || (s < 0 && prevSample >= 0)) zeroCrossings++
                            prevSample = s
                            val v = s / 32768.0
                            sumSq += v * v
                        }

                        val rms = sqrt(sumSq / n).toFloat()
                        val peakNorm = (peakAbs / 32768f).coerceAtLeast(0.0001f)
                        val crestFactor = peakNorm / rms.coerceAtLeast(0.0005f)
                        val zcrRatio = zeroCrossings.toFloat() / n.toFloat()

                        val sens = guardSensitivity.coerceIn(1, 5)
                        val tvPenaltyBoost = if (SystemClock.elapsedRealtime() - lastRejectionElapsedMs < 40_000L) {
                            1.0f + (consecutiveRejectedWakes * 0.20f)
                        } else 1.0f

                        val floorMult = when (sens) {
                            1 -> 4.30f
                            2 -> 3.55f
                            3 -> 2.85f
                            4 -> 2.15f
                            else -> 1.65f
                        } * tvPenaltyBoost

                        val minThresh = when (sens) {
                            1 -> 0.068f
                            2 -> 0.048f
                            3 -> 0.032f
                            4 -> 0.020f
                            else -> 0.013f
                        }
                        val maxThresh = when (sens) {
                            1 -> 0.175f
                            2 -> 0.145f
                            3 -> 0.115f
                            4 -> 0.088f
                            else -> 0.070f
                        }

                        val voiceRestricted = JoiVoiceIdManager.isVoiceIdRestricted(applicationContext)
                        val baseRequiredFrames = when (sens) {
                            1 -> 9
                            2 -> 8
                            3 -> 7
                            4 -> 6
                            else -> 5
                        }
                        val requiredFrames = if (voiceRestricted) max(baseRequiredFrames, 9) else baseRequiredFrames

                        val maxVoiceCrest = when (sens) {
                            1 -> 3.95f
                            2 -> 4.25f
                            3 -> 4.60f
                            else -> 5.10f
                        }

                        val triggerThreshold = (rollingFloor * floorMult).coerceIn(minThresh, maxThresh)

                        val suddenSpike = rms > max(triggerThreshold * 1.4f, prevRms * 4.2f) &&
                            (crestFactor > maxVoiceCrest || zcrRatio > 0.28f)
                        val sharpTransient = rms > triggerThreshold && crestFactor > (maxVoiceCrest + 0.65f)
                        if (suddenSpike || sharpTransient) {
                            impactHoldoffFrames = if (sens <= 2) 14 else 10
                            speechFrames = 0
                            prevRms = rms
                            continue
                        }

                        if (impactHoldoffFrames > 0) {
                            impactHoldoffFrames--
                            speechFrames = 0
                            prevRms = rms
                            continue
                        }

                        if (voiceMismatchCooldownFrames > 0) {
                            voiceMismatchCooldownFrames--
                            rollingFloor = (rollingFloor * 0.94f + rms * 0.06f).coerceIn(0.010f, 0.095f)
                            prevRms = rms
                            continue
                        }

                        val isPlausibleVowelBand = zcrRatio in 0.020f..0.25f && crestFactor <= maxVoiceCrest

                        if (rms > triggerThreshold && isPlausibleVowelBand) {
                            speechFrames++
                            if (speechFrames >= requiredFrames) {
                                val winLen = ringFilled
                                val startIdx = if (ringFilled == ringCapacity) ringWritePos else 0
                                for (k in 0 until winLen) {
                                    linearVoiceBuf[k] = pcmRing[(startIdx + k) % ringCapacity]
                                }

                                val ownerMatch = JoiVoiceIdManager.matchesOwnerVoice(
                                    context = applicationContext,
                                    pcmWindow = linearVoiceBuf,
                                    length = winLen,
                                    sensitivityLevel = sens
                                )

                                if (!ownerMatch) {
                                    speechFrames = 0
                                    voiceMismatchCooldownFrames = 24
                                    rollingFloor = (rollingFloor * 0.90f + rms * 0.10f).coerceIn(0.012f, 0.095f)
                                    prevRms = rms
                                    continue
                                }

                                JoiLearningStore.lastTriggeredAudioPcm = linearVoiceBuf.copyOf(winLen)
                                JoiLearningStore.lastTriggeredAudioLen = winLen
                                triggeredWake = true
                                break
                            }
                        } else {
                            speechFrames = (speechFrames - 2).coerceAtLeast(0)
                            if (rms < triggerThreshold * 1.25f) {
                                rollingFloor = (rollingFloor * 0.95f + rms * 0.05f).coerceIn(0.008f, 0.090f)
                            }
                        }
                        prevRms = rms
                    }
                    runCatching { rec.stop() }
                } catch (_: Throwable) {
                } finally {
                    runCatching { aec?.release() }
                    runCatching { ns?.release() }
                    runCatching { rec.release() }
                }

                if (triggeredWake && running && !JoiAssistant.isSessionActive && !JoiVoiceIdManager.isEnrollingNow) {
                    RadioCommander.forceNormalBluetoothAudioMode(applicationContext)
                    JoiAssistant.onBackgroundWakeDetected(applicationContext)
                    try { Thread.sleep(450) } catch (_: InterruptedException) { break }
                    while (running && JoiAssistant.isSessionActive) {
                        val now = SystemClock.elapsedRealtime()
                        if (activeSessionObservedSinceMs == 0L) activeSessionObservedSinceMs = now
                        if (now - activeSessionObservedSinceMs > 20_000L) {
                            JoiAssistant.cancelActiveSession(applicationContext)
                            activeSessionObservedSinceMs = 0L
                            break
                        }
                        try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                    }
                    activeSessionObservedSinceMs = 0L

                    val postCooldownMs = if (consecutiveRejectedWakes >= 2) {
                        (1400L + consecutiveRejectedWakes * 600L).coerceAtMost(4800L)
                    } else 420L
                    try { Thread.sleep(postCooldownMs) } catch (_: InterruptedException) { break }
                }
            }
        }.apply { start() }
    }

    override fun onDestroy() {
        running = false
        guardEnabled = false
        syncGuardPrefsAndBroadcast(false)
        RadioCommander.guardStatusText = "WYŁ. • DYFUZJA 3D"
        workerThread?.interrupt()
        RadioCommander.setAudioDucked(false)
        RadioCommander.onStateChanged?.invoke()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
