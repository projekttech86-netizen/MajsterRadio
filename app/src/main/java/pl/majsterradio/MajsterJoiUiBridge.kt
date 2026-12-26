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
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Czysty, typowany mostek UI dla VoiceID, Trybu Nauki Joi, menedżera modelu JOI 4.5 Mikro AI (ONNX),
 * uprawnień GPS Android Auto oraz eksportu logów diagnostycznych.
 */
object MajsterJoiUiBridge {

    const val REQ_AUDIO_PERM_JOI = 2049
    const val REQ_AUDIO_PERM_GUARD = 2050
    const val REQ_AUDIO_PERM_VOICE_ID = 2051
    const val REQ_LOCATION_PERM_CAR_HUD = 2052

    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var voiceListener: (() -> Unit)? = null
    private var learningListener: (() -> Unit)? = null
    private var testStartupPlayer: MediaPlayer? = null
    private var testLoudnessEnhancer: LoudnessEnhancer? = null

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

    fun confirmPositiveLearningTurn(activity: Activity, onUiRefresh: () -> Unit) {
        val appCtx = activity.applicationContext
        JoiLearningStore.confirmLastTurnGood(appCtx)
        JoiLearningLogger.attachUserNoteToLast(appCtx, "[GOLD_SAMPLE] ✓ Potwierdzono dobrą reakcję Joi")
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
                "🧠 Joi nauczyła się: „$cleanHeard” ➔ „$cleanTarget”",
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
            .setTitle("Naucz Joi właściwej reakcji")
            .setView(container)
            .setPositiveButton("Zapisz i wykonaj") { d, _ ->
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
     * Pełne menu narzędzi 2049 & Joi (wraz z menedżerem modelu JOI 4.5 Mikro AI, testerem komend i startup MP3).
     */
    fun showLogsToolsDialog(activity: Activity, onLogsChanged: () -> Unit) {
        val appCtx = activity.applicationContext
        val count = JoiLearningLogger.getCount(appCtx)
        val loggingOn = JoiLearningLogger.isEnabled(appCtx)
        val gpsGranted = hasCarLocationPermission(appCtx)
        val modelReady = JoiSemanticModelManager.isModelDownloaded(appCtx)
        val aiEnabled = JoiSemanticModelManager.isSemanticAiEnabled(appCtx)

        val aiMenuLabel = when {
            JoiSemanticModelManager.isDownloading ->
                "🧠 JOI 4.5 Mikro AI: POBIERANIE (${JoiSemanticModelManager.lastProgressPercent}%)"
            modelReady && aiEnabled ->
                "🧠 JOI 4.5 Mikro AI: AKTYWNA (${JoiSemanticModelManager.getDownloadedSizeMb(appCtx)})"
            modelReady ->
                "🧠 JOI 4.5 Mikro AI: POBRANA (WYŁĄCZONA)"
            else ->
                "🧠 Pobierz JOI 4.5 Mikro AI Offline (~135 MB)"
        }

        val options = arrayOf<CharSequence>(
            aiMenuLabel,
            "🧪 Tester rozumienia komend JOI na żywo",
            "🔊 Test dźwięku powitalnego joi_startup.mp3 (+8 dB)",
            "🎙 Test filmowego głosu Joi K-2049",
            if (gpsGranted) "🛰 Telemetria GPS Android Auto: AKTYWNA (km/h • m n.p.m.)"
            else "🛰 Włącz telemetrię GPS dla Android Auto HUD (km/h • m n.p.m.)",
            "📋 Kopiuj raport dla AI do schowka ($count wpisów)",
            "📤 Udostępnij plik .txt (raport Markdown)",
            "📤 Udostępnij plik .json (dataset pod Joi)",
            "📝 Dopisz uwagę do ostatniej wypowiedzi",
            "👁 Podgląd ostatnich wpisów na ekranie",
            if (loggingOn) "⏸ Wstrzymaj zapisywanie logów" else "▶ Włącz zapisywanie logów",
            "🗑 Wyczyść wszystkie logi"
        )

        AlertDialog.Builder(activity)
            .setTitle("Narzędzia systemowe 2049 & Joi")
            .setItems(options) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> showMicroAiManagerDialog(activity, onLogsChanged)
                    1 -> showMicroAiLiveTestDialog(activity)
                    2 -> playBoostedStartupTest(activity)
                    3 -> JoiAssistant.speak(
                        activity,
                        "Witaj na pokładzie systemu dwa tysiące czterdzieści dziewięć. Wszystkie moduły głosowe i pokładowe są gotowe."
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
     * Okno zarządzania modelem wektorowym JOI 4.5 Mikro AI (pobieranie ONNX + tokenizer, włącznik, kasowanie).
     */
    fun showMicroAiManagerDialog(activity: Activity, onChanged: () -> Unit = {}) {
        val appCtx = activity.applicationContext
        val pad = K2049ClassicPalette.dp(activity, 18)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, K2049ClassicPalette.dp(activity, 14), pad, K2049ClassicPalette.dp(activity, 10))
        }

        val infoTv = TextView(activity).apply {
            text = "Lokalny silnik semantyczny 384D ONNX (multilingual-e5-small int8). " +
                "Działa w 100% offline na telefonie, bez kluczy API, ze Strażnikiem Negacji i Bramką Pewności."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        root.addView(infoTv)

        val statusTv = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(activity, 12)
            }
        }
        root.addView(statusTv)

        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = JoiSemanticModelManager.lastProgressPercent
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(activity, 8)
            }
        }
        root.addView(progressBar)

        val enableSwitch = Switch(activity).apply {
            text = "Używaj warstwy Mikro AI (ONNX 384D)"
            isChecked = JoiSemanticModelManager.isSemanticAiEnabled(appCtx)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(activity, 12)
            }
            setOnCheckedChangeListener { _, checked ->
                JoiSemanticModelManager.setSemanticAiEnabled(appCtx, checked)
                onChanged()
            }
        }
        root.addView(enableSwitch)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(activity, 14)
            }
        }

        val actionBtn = Button(activity)
        val deleteBtn = Button(activity).apply {
            text = "Usuń pliki"
        }
        btnRow.addView(deleteBtn)
        btnRow.addView(actionBtn)
        root.addView(btnRow)

        fun refreshControls(snap: ModelDownloadSnapshot? = null) {
            val downloading = snap?.isDownloading ?: JoiSemanticModelManager.isDownloading
            val ready = snap?.isReady ?: JoiSemanticModelManager.isModelDownloaded(appCtx)
            val pct = snap?.progressPercent ?: if (ready) 100 else JoiSemanticModelManager.lastProgressPercent
            val msg = snap?.statusMessage ?: JoiSemanticModelManager.lastStatusMessage

            progressBar.visibility = if (downloading) View.VISIBLE else View.GONE
            progressBar.progress = pct

            statusTv.text = when {
                downloading -> "⬇ $msg ($pct%)"
                ready -> "✓ Model gotowy offline (${JoiSemanticModelManager.getDownloadedSizeMb(appCtx)})"
                else -> "Stan: niepobrany (~135 MB jednorazowo przez Wi-Fi/LTE)"
            }
            statusTv.setTextColor(
                when {
                    downloading -> Color.parseColor("#D97706")
                    ready -> Color.parseColor("#16A34A")
                    else -> Color.parseColor("#475569")
                }
            )

            enableSwitch.isEnabled = ready && !downloading
            deleteBtn.visibility = if (ready && !downloading) View.VISIBLE else View.GONE

            when {
                downloading -> {
                    actionBtn.isEnabled = true
                    actionBtn.text = "Anuluj"
                }
                ready -> {
                    actionBtn.isEnabled = true
                    actionBtn.text = "🧪 Przetestuj zdanie"
                }
                else -> {
                    actionBtn.isEnabled = true
                    actionBtn.text = "⬇ Pobierz (~135 MB)"
                }
            }
        }

        actionBtn.setOnClickListener {
            when {
                JoiSemanticModelManager.isDownloading -> {
                    JoiSemanticModelManager.cancelDownload()
                    refreshControls()
                    onChanged()
                }
                JoiSemanticModelManager.isModelDownloaded(appCtx) -> {
                    showMicroAiLiveTestDialog(activity)
                }
                else -> {
                    JoiSemanticModelManager.startDownload(
                        context = appCtx,
                        onProgress = { _, _ -> },
                        onComplete = { ok, message ->
                            Toast.makeText(
                                activity,
                                if (ok) "✓ JOI 4.5 Mikro AI pobrana i gotowa!" else "Błąd: $message",
                                Toast.LENGTH_SHORT
                            ).show()
                            refreshControls()
                            onChanged()
                        }
                    )
                    refreshControls()
                }
            }
        }

        deleteBtn.setOnClickListener {
            JoiSemanticModelManager.deleteModel(appCtx)
            Toast.makeText(activity, "Usunięto wagi modelu ONNX z pamięci.", Toast.LENGTH_SHORT).show()
            refreshControls()
            onChanged()
        }

        val listener: (ModelDownloadSnapshot) -> Unit = { snap ->
            if (!activity.isFinishing && !activity.isDestroyed) {
                refreshControls(snap)
            }
        }
        JoiSemanticModelManager.addListener(listener)
        refreshControls()

        AlertDialog.Builder(activity)
            .setTitle("🧠 JOI 4.5 Mikro AI (Offline)")
            .setView(root)
            .setNegativeButton("Zamknij", null)
            .setOnDismissListener {
                JoiSemanticModelManager.removeListener(listener)
            }
            .show()
    }

    /**
     * Interaktywny tester pełnej kaskady NLU + Mikro AI na dowolnym zdaniu wpisanym ręcznie.
     */
    private fun showMicroAiLiveTestDialog(activity: Activity) {
        val appCtx = activity.applicationContext
        val pad = K2049ClassicPalette.dp(activity, 18)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, K2049ClassicPalette.dp(activity, 12), pad, K2049ClassicPalette.dp(activity, 8))
        }

        val input = EditText(activity).apply {
            hint = "Np. nie ściszaj / jest za głośno / stację radiową RMF na święta"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        val runBtn = Button(activity).apply {
            text = "Sprawdź i wykonaj"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(activity, 8)
            }
        }
        val outputTv = TextView(activity).apply {
            text = "Wpisz dowolne sformułowanie powyżej, aby zobaczyć dopasowaną intencję i diagnostykę."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(activity, 10)
            }
        }

        box.addView(input)
        box.addView(runBtn)
        box.addView(outputTv)

        runBtn.setOnClickListener {
            val q = input.text?.toString()?.trim().orEmpty()
            if (q.isBlank()) return@setOnClickListener
            hideKeyboard(activity, input)
            outputTv.text = "Analizuję: „$q”..."
            bridgeScope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    JoiNluRouter.parseAndExecute(appCtx, q, allowLearnedLookup = true)
                }
                val formattedReport: String = buildString {
                    appendLine("Wejście: „$q”")
                    appendLine("Intencja: ${outcome.matchedIntent.name}")
                    appendLine("Akcja: ${outcome.executedActionSummary}")
                    appendLine("Odpowiedź Joi: ${outcome.spokenReply}")
                    if (outcome.nluDiagnosticJson.isNotBlank()) {
                        appendLine("Diagnostyka: ${outcome.nluDiagnosticJson}")
                    }
                }
                outputTv.text = formattedReport
            }
        }

        AlertDialog.Builder(activity)
            .setTitle("🧪 Tester komend JOI 4.5")
            .setView(box)
            .setNegativeButton("Zamknij", null)
            .show()
    }

    private fun playBoostedStartupTest(activity: Activity) {
        val appCtx = activity.applicationContext
        runCatching {
            testLoudnessEnhancer?.release()
            testStartupPlayer?.release()
        }
        testLoudnessEnhancer = null
        testStartupPlayer = null

        val resId = appCtx.resources.getIdentifier("joi_startup", "raw", appCtx.packageName)
        if (resId == 0) {
            Toast.makeText(
                activity,
                "Brak pliku app/src/main/res/raw/joi_startup.mp3 w tej kompilacji.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        runCatching {
            val afd = appCtx.resources.openRawResourceFd(resId) ?: return
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            afd.close()
            mp.setVolume(1.0f, 1.0f)
            mp.prepare()

            val enhancer = runCatching {
                LoudnessEnhancer(mp.audioSessionId).apply {
                    setTargetGain(800) // +8.0 dB
                    enabled = true
                }
            }.getOrNull()

            testStartupPlayer = mp
            testLoudnessEnhancer = enhancer

            mp.setOnCompletionListener { player ->
                runCatching { enhancer?.release() }
                runCatching { player.release() }
                if (testStartupPlayer === player) {
                    testStartupPlayer = null
                    testLoudnessEnhancer = null
                }
            }
            mp.start()
            Toast.makeText(activity, "🔊 Odtwarzam joi_startup.mp3 (+8 dB)", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(activity, "Błąd odtwarzania MP3: ${err.message}", Toast.LENGTH_SHORT).show()
        }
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
