package pl.majsterradio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Czysty, typowany mostek UI dla VoiceID, Trybu Nauki Joi, uprawnień GPS Android Auto
 * oraz eksportu logów diagnostycznych (pod trening Joi 4.0).
 */
object MajsterJoiUiBridge {

    const val REQ_AUDIO_PERM_JOI = 2049
    const val REQ_AUDIO_PERM_GUARD = 2050
    const val REQ_AUDIO_PERM_VOICE_ID = 2051
    const val REQ_LOCATION_PERM_CAR_HUD = 2052

    private var voiceListener: (() -> Unit)? = null
    private var learningListener: (() -> Unit)? = null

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

    /**
     * Potwierdza prawidłową reakcję Joi („✓ Dobrze”), doucza wzorzec głosu właściciela
     * i oznacza próbkę jako [GOLD_SAMPLE] pod zbiór treningowy Joi 4.0.
     */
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
     * Pełne menu narzędzi Joi K-2049 (test filmowego głosu, aktywacja GPS dla Android Auto HUD oraz logi).
     */
    fun showLogsToolsDialog(activity: Activity, onLogsChanged: () -> Unit) {
        val appCtx = activity.applicationContext
        val count = JoiLearningLogger.getCount(appCtx)
        val loggingOn = JoiLearningLogger.isEnabled(appCtx)
        val gpsGranted = hasCarLocationPermission(appCtx)

        val options = arrayOf<CharSequence>(
            "🎙 Test filmowego głosu Joi K-2049",
            if (gpsGranted) "🛰 Telemetria GPS Android Auto: AKTYWNA (km/h • m n.p.m.)"
            else "🛰 Włącz telemetrię GPS dla Android Auto HUD (km/h • m n.p.m.)",
            "📋 Kopiuj raport dla AI do schowka ($count wpisów)",
            "📤 Udostępnij plik .txt (raport Markdown)",
            "📤 Udostępnij plik .json (dataset pod Joi 4.0)",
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
                    0 -> JoiAssistant.speak(
                        activity,
                        "Witaj na pokładzie systemu dwa tysiące czterdzieści dziewięć. Wszystkie moduły głosowe i pokładowe są gotowe."
                    )
                    1 -> {
                        if (ensureCarLocationPermission(activity)) {
                            Toast.makeText(
                                activity,
                                "🛰 Telemetria GPS (km/h + m n.p.m.) gotowa dla Android Auto!",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    2 -> copyLogsForAiWithToast(activity)
                    3 -> JoiLearningLogger.shareLogsFile(activity, asJson = false)
                    4 -> JoiLearningLogger.shareLogsFile(activity, asJson = true)
                    5 -> showAttachNoteToLastLogDialog(activity, onLogsChanged)
                    6 -> showLogsPreviewDialog(activity)
                    7 -> {
                        JoiLearningLogger.setEnabled(appCtx, !loggingOn)
                        Toast.makeText(
                            activity,
                            if (!loggingOn) "Zapisywanie logów Joi WŁĄCZONE." else "Zapisywanie logów Joi WSTRZYMANE.",
                            Toast.LENGTH_SHORT
                        ).show()
                        onLogsChanged()
                    }
                    8 -> {
                        JoiLearningLogger.clearLogs(appCtx)
                        Toast.makeText(activity, "🗑 Wyczyszczono logi diagnostyczne Joi.", Toast.LENGTH_SHORT).show()
                        onLogsChanged()
                    }
                }
            }
            .setNegativeButton("Zamknij", null)
            .show()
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
