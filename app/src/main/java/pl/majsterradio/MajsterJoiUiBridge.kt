package pl.majsterradio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Czysty, typowany mostek UI dla VoiceID, Trybu Nauki Joi, uprawnień GPS Android Auto,
 * menedżera modelu lokalnego JOI 4.5 Mikro AI (ONNX 384D Offline) oraz eksportu logów.
 */
object MajsterJoiUiBridge {

    const val REQ_AUDIO_PERM_JOI = 2049
    const val REQ_AUDIO_PERM_GUARD = 2050
    const val REQ_AUDIO_PERM_VOICE_ID = 2051
    const val REQ_LOCATION_PERM_CAR_HUD = 2052

    private val mainHandler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var voiceListener: (() -> Unit)? = null
    private var learningListener: (() -> Unit)? = null
    private var activeStartupPreviewPlayer: MediaPlayer? = null
    private var activeStartupEnhancer: LoudnessEnhancer? = null

    fun attachListeners(onAnyJoiConfigChanged: () -> Unit) {
        detachListeners()
        val vListener = { onAnyJoiConfigChanged() }
        val lListener = { onAnyJoiConfigChanged() }
        voiceListener = vListener
        learningListener = lListener
        JoiVoiceIdManager.addListener(vListener)
        JoiLearningStore.addListener(lListener)
    }

    fun detachListeners() {
        voiceListener?.let { JoiVoiceIdManager.removeListener(it) }
        learningListener?.let { JoiLearningStore.removeListener(it) }
        voiceListener = null
        learningListener = null
        stopStartupSoundPreview()
    }

    fun hasRecordAudioPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun ensureRecordAudioPermission(activity: Activity, requestCode: Int = REQ_AUDIO_PERM_JOI): Boolean {
        if (hasRecordAudioPermission(activity)) return true
        activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), requestCode)
        return false
    }

    fun hasCarLocationPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun ensureCarLocationPermission(activity: Activity): Boolean {
        if (hasCarLocationPermission(activity)) {
            if (MajsterCarCoPilotEngine.isCarSessionConnected) {
                MajsterCarTelemetryAndBookmarks.startCarTelemetryIfPermitted(activity.applicationContext)
            }
            return true
        }
        activity.requestPermissions(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ),
            REQ_LOCATION_PERM_CAR_HUD
        )
        return false
    }

    fun isLearningModeActive(context: Context): Boolean =
        JoiLearningStore.isLearningModeEnabled(context)

    fun readLatestHeardPhrase(fallbackPhrase: String = ""): String {
        val fromStore = JoiLearningStore.lastTurnForFeedback?.heardRaw?.trim().orEmpty()
        return fromStore.ifBlank { fallbackPhrase.trim() }
    }

    /**
     * Potwierdza prawidłową reakcję Joi („✓ Dobrze”), doucza wzorzec głosu właściciela
     * i oznacza próbkę jako [GOLD_SAMPLE] pod zbiór treningowy Joi 4.5.
     */
    fun confirmPositiveLearningTurn(activity: Activity, onUiRefresh: () -> Unit) {
        val appCtx = activity.applicationContext
        val lastHeard = JoiLearningStore.lastTurnForFeedback?.heardRaw?.trim().orEmpty()
        val lastExec = JoiLearningStore.lastTurnForFeedback?.executedCommand?.trim().orEmpty()

        JoiLearningStore.confirmLastTurnGood(appCtx)
        JoiLearningLogger.attachUserNoteToLast(appCtx, "[GOLD_SAMPLE] ✓ Potwierdzono dobrą reakcję Joi")

        if (lastHeard.length >= 3 && lastExec.isNotBlank() && JoiSemanticModelManager.isModelDownloaded(appCtx)) {
            uiScope.launch(Dispatchers.IO) {
                runCatching { JoiSemanticEngine.reinforcePositiveTurn(appCtx, lastHeard, lastExec) }
            }
        }

        onUiRefresh()
        Toast.makeText(activity, "✓ Zapamiętano — dobra reakcja Joi!", Toast.LENGTH_SHORT).show()
    }

    fun saveAndExecuteUserCorrection(
        activity: Activity,
        heardPhrase: String,
        desiredCommand: String,
        onUiRefresh: () -> Unit
    ) {
        val cleanHeard = heardPhrase.trim()
        val cleanTarget = desiredCommand.trim()
        if (cleanTarget.isBlank()) return

        val appCtx = activity.applicationContext
        JoiLearningLogger.attachUserNoteToLast(
            appCtx,
            "Korekta użytkownika: usłyszano „$cleanHeard” -> powinno wykonać: „$cleanTarget”"
        )

        if (cleanHeard.length >= 2) {
            JoiAssistant.applyUserCorrectionAndExecute(appCtx, cleanHeard, cleanTarget)
            Toast.makeText(
                activity,
                "🧠 Joi 4.5 nauczyła się: „$cleanHeard” ➔ „$cleanTarget”",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            JoiAssistant.handleTextCommand(appCtx, cleanTarget)
        }
        onUiRefresh()
    }

    fun showJoiCorrectionDialog(
        activity: Activity,
        fallbackHeardPhrase: String,
        onSaved: () -> Unit
    ) {
        val initialHeard = readLatestHeardPhrase(fallbackHeardPhrase)
        val padH = K2049ClassicPalette.dp(activity, 18)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, K2049ClassicPalette.dp(activity, 12), padH, K2049ClassicPalette.dp(activity, 6))
        }

        val heardLabel = TextView(activity).apply {
            text = "1. Co powiedziano do mikrofonu (możesz poprawić):"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val heardInput = EditText(activity).apply {
            setText(initialHeard)
            hint = "Np. wrzuć trójkę / odpal kryminatorium"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            if (initialHeard.isNotEmpty()) setSelection(initialHeard.length)
        }

        val targetLabel = TextView(activity).apply {
            text = "2. Co dokładnie powinna zrobić Joi:"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(activity, 12)
            }
        }
        val targetInput = EditText(activity).apply {
            hint = "Np. Włącz Radio 357 / Przewiń do połowy / Głośność na 40%"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }

        container.addView(heardLabel)
        container.addView(heardInput)
        container.addView(targetLabel)
        container.addView(targetInput)

        AlertDialog.Builder(activity)
            .setTitle("Naucz Joi 4.5 właściwej reakcji")
            .setView(container)
            .setPositiveButton("Zapisz wektor i wykonaj") { d, _ ->
                val h = heardInput.text?.toString()?.trim().orEmpty()
                val t = targetInput.text?.toString()?.trim().orEmpty()
                hideKeyboard(activity, targetInput)
                if (t.isNotBlank()) {
                    saveAndExecuteUserCorrection(activity, h, t, onSaved)
                }
                d.dismiss()
            }
            .setNeutralButton("Tylko dopisz uwagę do logu") { d, _ ->
                val note = targetInput.text?.toString()?.trim().orEmpty()
                hideKeyboard(activity, targetInput)
                if (note.isNotBlank()) {
                    val ok = JoiLearningLogger.attachUserNoteToLast(activity.applicationContext, note)
                    Toast.makeText(
                        activity,
                        if (ok) "📝 Dopisano uwagę do ostatniego logu." else "Brak wpisów w logach.",
                        Toast.LENGTH_SHORT
                    ).show()
                    onSaved()
                }
                d.dismiss()
            }
            .setNegativeButton("Anuluj", null)
            .show()
    }

    fun copyLogsForAiWithToast(context: Context) {
        val count = JoiLearningLogger.getCount(context)
        if (count == 0) {
            Toast.makeText(context, "Brak zapisanych sesji w logach Joi.", Toast.LENGTH_SHORT).show()
            return
        }
        val ok = JoiLearningLogger.copyLogsForAiToClipboard(context)
        Toast.makeText(
            context,
            if (ok) "📋 Skopiowano $count sesji Joi — możesz wkleić je od razu na czat!"
            else "Nie udało się skopiować logów do schowka.",
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Pełne menu narzędzi Joi K-2049 + Menedżer JOI 4.5 Mikro AI (ONNX 384D Offline).
     */
    fun showLogsToolsDialog(activity: Activity, onLogsChanged: () -> Unit) {
        val appCtx = activity.applicationContext
        val count = JoiLearningLogger.getCount(appCtx)
        val loggingOn = JoiLearningLogger.isEnabled(appCtx)
        val gpsGranted = hasCarLocationPermission(appCtx)
        val modelReady = JoiSemanticModelManager.isModelDownloaded(appCtx)
        val aiEnabled = JoiSemanticModelManager.isSemanticAiEnabled(appCtx)

        val aiMenuLabel = when {
            JoiSemanticModelManager.isDownloading -> "🧠 JOI 4.5 Mikro AI: TRWA POBIERANIE..."
            modelReady && aiEnabled -> "🧠 JOI 4.5 Mikro AI (ONNX 384D): AKTYWNA ✓"
            modelReady -> "🧠 JOI 4.5 Mikro AI: POBRANA (WYŁĄCZONA)"
            else -> "⬇ Pobierz JOI 4.5 Mikro AI Offline (~135 MB)"
        }

        val options = arrayOf<CharSequence>(
            aiMenuLabel,
            "🧪 Tester semantyczny Mikro AI (sprawdź rozumienie zdania)",
            "🔊 Test dźwięku startowego joi_startup.mp3 (+8 dB)",
            "🎙 Test filmowego głosu Joi K-2049",
            if (gpsGranted) "🛰 Telemetria GPS Android Auto: AKTYWNA (km/h • m n.p.m.)"
            else "🛰 Włącz telemetrię GPS dla Android Auto HUD (km/h • m n.p.m.)",
            "📋 Kopiuj raport dla AI do schowka ($count wpisów)",
            "📤 Udostępnij plik .txt (raport Markdown)",
            "📤 Udostępnij plik .json (dataset treningowy)",
            "📝 Dopisz uwagę do ostatniej wypowiedzi",
            "👁 Podgląd ostatnich wpisów na ekranie",
            if (loggingOn) "⏸ Wstrzymaj zapisywanie logów" else "▶ Włącz zapisywanie logów",
            "🗑 Wyczyść wszystkie logi"
        )

        AlertDialog.Builder(activity)
            .setTitle("Narzędzia systemowe 2049 & Joi 4.5")
            .setItems(options) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> showMicroAiManagerDialog(activity, onLogsChanged)
                    1 -> showMicroAiLiveTestDialog(activity)
                    2 -> playStartupSoundPreview(activity)
                    3 -> JoiAssistant.speak(
                        activity,
                        "Witaj na pokładzie systemu dwa tysiące czterdzieści dziewięć. Lokalny silnik Mikro A I jest gotowy do pracy."
                    )
                    4 -> {
                        if (ensureCarLocationPermission(activity)) {
                            Toast.makeText(
                                activity,
                                "🛰 Telemetria GPS (km/h + m n.p.m.) gotowa dla Android Auto!",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    5 -> copyLogsForAiWithToast(activity)
                    6 -> JoiLearningLogger.shareLogsFile(activity, asJson = false)
                    7 -> JoiLearningLogger.shareLogsFile(activity, asJson = true)
                    8 -> showAttachNoteToLastLogDialog(activity, onLogsChanged)
                    9 -> showLogsPreviewDialog(activity)
                    10 -> {
                        JoiLearningLogger.setEnabled(appCtx, !loggingOn)
                        Toast.makeText(
                            activity,
                            if (!loggingOn) "Zapisywanie logów Joi WŁĄCZONE." else "Zapisywanie logów Joi WSTRZYMANE.",
                            Toast.LENGTH_SHORT
                        ).show()
                        onLogsChanged()
                    }
                    11 -> {
                        JoiLearningLogger.clearLogs(appCtx)
                        Toast.makeText(activity, "🗑 Wyczyszczono logi diagnostyczne Joi.", Toast.LENGTH_SHORT).show()
                        onLogsChanged()
                    }
                }
            }
            .setNegativeButton("Zamknij", null)
            .show()
    }

    /**
     * Dedykowane okno zarządzania modelem lokalnym JOI 4.5 Mikro AI (pobieranie z paskiem %,
     * włączanie/wyłączanie warstwy ONNX 384D oraz zwalnianie miejsca na dysku).
     */
    fun showMicroAiManagerDialog(activity: Activity, onStateChanged: () -> Unit = {}) {
        val appCtx = activity.applicationContext
        val pad = K2049ClassicPalette.dp(activity, 18)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, K2049ClassicPalette.dp(activity, 14), pad, K2049ClassicPalette.dp(activity, 8))
        }

        val statusTv = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#38BDF8"))
        }

        val detailsTv = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, K2049ClassicPalette.dp(activity, 6), 0, K2049ClassicPalette.dp(activity, 10))
            text = "Lokalny model wektorowy ONNX int8 (multilingual-e5-small, 384D). " +
                "Działa w 100% offline bez kluczy API, rozumie swobodną mowę potoczną i uczy się wektorowo z Twoich poprawek."
        }

        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = K2049ClassicPalette.dp(activity, 6)
            }
        }

        val progressInfoTv = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }

        fun refreshLabels() {
            val downloaded = JoiSemanticModelManager.isModelDownloaded(appCtx)
            val enabled = JoiSemanticModelManager.isSemanticAiEnabled(appCtx)
            val sizeStr = JoiSemanticModelManager.getDownloadedSizeMb(appCtx)
            statusTv.text = when {
                JoiSemanticModelManager.isDownloading -> "Status: Trwa pobieranie pakietu ONNX..."
                downloaded && enabled -> "Status: AKTYWNA ✓ ($sizeStr w pamięci aplikacji)"
                downloaded && !enabled -> "Status: Pobrana ($sizeStr), tymczasowo wyłączona"
                else -> "Status: Nie pobrano (wymagane ok. 135 MB Wi-Fi / LTE)"
            }
        }
        refreshLabels()

        root.addView(statusTv)
        root.addView(detailsTv)
        root.addView(progressBar)
        root.addView(progressInfoTv)

        val downloadedNow = JoiSemanticModelManager.isModelDownloaded(appCtx)
        val enabledNow = JoiSemanticModelManager.isSemanticAiEnabled(appCtx)

        val builder = AlertDialog.Builder(activity)
            .setTitle("🧠 JOI 4.5 Mikro AI (Offline)")
            .setView(root)
            .setNegativeButton("Zamknij", null)

        if (!downloadedNow) {
            builder.setPositiveButton("⬇ Pobierz model (~135 MB)", null)
            if (JoiSemanticModelManager.isDownloading) {
                builder.setNeutralButton("Anuluj pobieranie") { d, _ ->
                    JoiSemanticModelManager.cancelDownload()
                    Toast.makeText(activity, "Anulowano pobieranie Mikro AI.", Toast.LENGTH_SHORT).show()
                    onStateChanged()
                    d.dismiss()
                }
            }
        } else {
            builder.setPositiveButton(
                if (enabledNow) "⏸ Wyłącz Mikro AI" else "▶ Włącz Mikro AI"
            ) { d, _ ->
                val newState = !enabledNow
                JoiSemanticModelManager.setSemanticAiEnabled(appCtx, newState)
                if (newState) {
                    JoiSemanticEngine.reloadOrWarmupAsync(appCtx)
                } else {
                    JoiSemanticEngine.releaseEngine()
                }
                Toast.makeText(
                    activity,
                    if (newState) "🧠 Warstwa JOI 4.5 Mikro AI WŁĄCZONA." else "Warstwa Mikro AI wstrzymana (działają szybkie reguły 4.0).",
                    Toast.LENGTH_SHORT
                ).show()
                onStateChanged()
                d.dismiss()
            }
            builder.setNeutralButton("🗑 Usuń pliki modelu") { d, _ ->
                JoiSemanticEngine.releaseEngine()
                JoiSemanticModelManager.deleteModel(appCtx)
                Toast.makeText(activity, "🗑 Usunięto pliki modelu ONNX z pamięci.", Toast.LENGTH_SHORT).show()
                onStateChanged()
                d.dismiss()
            }
        }

        val dialog = builder.create()
        dialog.show()

        if (!downloadedNow) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { btn ->
                if (JoiSemanticModelManager.isDownloading) return@setOnClickListener
                btn.isEnabled = false
                progressBar.visibility = View.VISIBLE
                progressInfoTv.visibility = View.VISIBLE
                progressInfoTv.text = "Łączenie z repozytorium modelu ONNX..."

                JoiSemanticModelManager.startDownload(
                    context = appCtx,
                    onProgress = { pct, stepMsg ->
                        mainHandler.post {
                            if (!activity.isFinishing) {
                                progressBar.progress = pct.coerceIn(0, 100)
                                progressInfoTv.text = "$pct% • $stepMsg"
                                refreshLabels()
                            }
                        }
                    },
                    onComplete = { ok, summary ->
                        mainHandler.post {
                            if (!activity.isFinishing) {
                                if (ok) {
                                    JoiSemanticModelManager.setSemanticAiEnabled(appCtx, true)
                                    JoiSemanticEngine.reloadOrWarmupAsync(appCtx)
                                    Toast.makeText(
                                        activity,
                                        "✓ Pobrano i aktywowano JOI 4.5 Mikro AI!",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    onStateChanged()
                                    dialog.dismiss()
                                } else {
                                    btn.isEnabled = true
                                    progressInfoTv.text = "Błąd: $summary"
                                    Toast.makeText(activity, "Nie udało się pobrać: $summary", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                )
            }
        }
    }

    /**
     * Interaktywny tester zdań dla JOI 4.5 Mikro AI — pokazuje wynik Strażnika Negacji,
     * top-3 dopasowane intencje wektorowe, cosinus pewności oraz margines top1 - top2.
     */
    fun showMicroAiLiveTestDialog(activity: Activity) {
        val appCtx = activity.applicationContext
        if (!JoiSemanticModelManager.isModelDownloaded(appCtx)) {
            Toast.makeText(activity, "Najpierw pobierz pakiet JOI 4.5 Mikro AI (~135 MB).", Toast.LENGTH_SHORT).show()
            showMicroAiManagerDialog(activity)
            return
        }

        val pad = K2049ClassicPalette.dp(activity, 18)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, K2049ClassicPalette.dp(activity, 12), pad, K2049ClassicPalette.dp(activity, 8))
        }

        val input = EditText(activity).apply {
            hint = "Wpisz dowolne zdanie, np. „nie ściszaj” lub „ale tu głośno”"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }

        val resultTv = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(0, K2049ClassicPalette.dp(activity, 12), 0, 0)
            text = "Wpisz frazę i kliknij „Sprawdź wektor 384D”."
            setTextIsSelectable(true)
        }

        box.addView(input)
        box.addView(resultTv)

        val dlg = AlertDialog.Builder(activity)
            .setTitle("🧪 Tester JOI 4.5 Mikro AI")
            .setView(box)
            .setPositiveButton("Sprawdź wektor 384D", null)
            .setNeutralButton("Wykonaj komendę") { d, _ ->
                val q = input.text?.toString()?.trim().orEmpty()
                hideKeyboard(activity, input)
                if (q.isNotBlank()) JoiAssistant.handleTextCommand(appCtx, q)
                d.dismiss()
            }
            .setNegativeButton("Zamknij", null)
            .create()

        dlg.show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val q = input.text?.toString()?.trim().orEmpty()
            if (q.isBlank()) return@setOnClickListener
            resultTv.text = "Obliczanie embeddingu 384D ONNX..."
            uiScope.launch {
                val diag = withContext(Dispatchers.IO) {
                    JoiSemanticEngine.runDiagnosticProbe(appCtx, q)
                }
                resultTv.text = diag
            }
        }
    }

    /**
     * Testuje plik res/raw/joi_startup.mp3 z podbiciem LoudnessEnhancer (+800 mB = +8 dB),
     * niezależnie od otwierania mikrofonu SpeechRecognizer.
     */
    private fun playStartupSoundPreview(activity: Activity) {
        stopStartupSoundPreview()
        val appCtx = activity.applicationContext
        val rawId = appCtx.resources.getIdentifier("joi_startup", "raw", appCtx.packageName)
        if (rawId == 0) {
            Toast.makeText(
                activity,
                "Brak pliku app/src/main/res/raw/joi_startup.mp3 w tej kompilacji APK.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        runCatching {
            val mp = MediaPlayer()
            activeStartupPreviewPlayer = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            appCtx.resources.openRawResourceFd(rawId)?.use { afd ->
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            mp.setVolume(1.0f, 1.0f)
            mp.setOnCompletionListener { stopStartupSoundPreview() }
            mp.setOnErrorListener { _, _, _ ->
                stopStartupSoundPreview()
                true
            }
            mp.prepare()
            runCatching {
                activeStartupEnhancer = LoudnessEnhancer(mp.audioSessionId).apply {
                    setTargetGain(800)
                    enabled = true
                }
            }
            mp.start()
            Toast.makeText(activity, "🔊 Odtwarzam joi_startup.mp3 (+8 dB)...", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            stopStartupSoundPreview()
            Toast.makeText(activity, "Błąd odtwarzania MP3: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopStartupSoundPreview() {
        runCatching { activeStartupEnhancer?.release() }
        activeStartupEnhancer = null
        runCatching {
            activeStartupPreviewPlayer?.stop()
            activeStartupPreviewPlayer?.release()
        }
        activeStartupPreviewPlayer = null
    }

    private fun showAttachNoteToLastLogDialog(activity: Activity, onSaved: () -> Unit) {
        val pad = K2049ClassicPalette.dp(activity, 18)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, K2049ClassicPalette.dp(activity, 12), pad, K2049ClassicPalette.dp(activity, 4))
        }
        val input = EditText(activity).apply {
            hint = "Co powinno się wydarzyć po tej komendzie?"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(false)
            maxLines = 3
        }
        box.addView(input)

        AlertDialog.Builder(activity)
            .setTitle("Dopisz uwagę do ostatniej sesji")
            .setView(box)
            .setPositiveButton("Zapisz uwagę") { d, _ ->
                val note = input.text?.toString()?.trim().orEmpty()
                hideKeyboard(activity, input)
                if (note.isNotBlank()) {
                    val ok = JoiLearningLogger.attachUserNoteToLast(activity.applicationContext, note)
                    Toast.makeText(
                        activity,
                        if (ok) "📝 Zapisano uwagę w ostatnim wpisie logu." else "Brak wpisów w logach.",
                        Toast.LENGTH_SHORT
                    ).show()
                    onSaved()
                }
                d.dismiss()
            }
            .setNegativeButton("Anuluj", null)
            .show()
    }

    private fun showLogsPreviewDialog(activity: Activity) {
        val report = JoiLearningLogger.buildAiDiagnosticReport(activity.applicationContext, maxEntries = 25)
        val pad = K2049ClassicPalette.dp(activity, 16)
        val scroll = ScrollView(activity).apply {
            setPadding(pad, K2049ClassicPalette.dp(activity, 10), pad, K2049ClassicPalette.dp(activity, 10))
        }
        val tv = TextView(activity).apply {
            text = report
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        scroll.addView(tv)

        AlertDialog.Builder(activity)
            .setTitle("Ostatnie sesje Joi (podgląd)")
            .setView(scroll)
            .setPositiveButton("📋 Kopiuj wszystko") { d, _ ->
                copyLogsForAiWithToast(activity)
                d.dismiss()
            }
            .setNegativeButton("Zamknij", null)
            .show()
    }

    fun hideKeyboard(context: Context, view: View) {
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }
}
