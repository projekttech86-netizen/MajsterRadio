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
 * Czysty, typowany mostek UI dla VoiceID, Trybu Nauki Joi, testów filmowego głosu Joi K-2049
 * oraz eksportu logów diagnostycznych pod trening hybrydy AI (Joi 4.0).
 */
object MajsterJoiUiBridge {

    const val REQ_AUDIO_PERM_JOI = 2049
    const val REQ_AUDIO_PERM_GUARD = 2050
    const val REQ_AUDIO_PERM_VOICE_ID = 2051

    private var voiceListener: (() -> Unit)? = null
    private var learningListener: (() -> Unit)? = null

    /**
     * Podpina nasłuch zmian profilu głosu właściciela (VoiceID) oraz stanu Trybu Nauki,
     * aby nagłówek HUD i szuflada Joi odświeżały się automatycznie.
     */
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

    fun isLearningModeActive(context: Context): Boolean =
        JoiLearningStore.isLearningModeEnabled(context)

    fun readLatestHeardPhrase(fallbackPhrase: String = ""): String {
        val fromStore = JoiLearningStore.lastTurnForFeedback?.heardRaw?.trim().orEmpty()
        return fromStore.ifBlank { fallbackPhrase.trim() }
    }

    /**
     * Potwierdza prawidłową reakcję Joi („✓ Dobrze”), doucza wzorzec głosu właściciela
     * i dopisuje adnotację treningową pod Joi 4.0 w logach diagnostycznych.
     */
    fun confirmPositiveLearningTurn(activity: Activity, onUiRefresh: () -> Unit) {
        val appCtx = activity.applicationContext
        JoiLearningStore.confirmLastTurnGood(appCtx)
        JoiLearningLogger.attachUserNoteToLast(appCtx, "✓ Potwierdzono dobrą reakcję Joi [GOLD_SAMPLE]")
        onUiRefresh()
        Toast.makeText(activity, "✓ Zapamiętano — dobra reakcja Joi!", Toast.LENGTH_SHORT).show()
    }

    /**
     * Zapisuje trwałą regułę korekty („kiedy mówię X -> wykonaj Y”), dopina notatkę
     * do ostatniego wpisu w JoiLearningLogger i od razu wykonuje żądaną komendę.
     */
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

    /**
     * Okno dialogowe korekty ostatniej wypowiedzi („✕ Źle — popraw Joi”).
     */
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
            hint = "Np. wrzuć trójkę / odpal kryminatorium z maja"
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
            hint = "Np. Podcast Przemek Górczyk od 1 maja do 20 maja / Przewiń do połowy"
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

    /**
     * Panel odsłuchu i diagnostyki głosu Joi K-2049 (Emanator DSP + dzwonek z Blade Runnera 2049).
     */
    fun showVoiceDiagnosticsDialog(activity: Activity) {
        val appCtx = activity.applicationContext
        JoiVoiceEngine.init(appCtx)

        val localReady = JoiVoiceEngine.isReady
        val cloudReady = JoiVoiceEngine.isCloudVoiceConfigured(appCtx)
        val muted = RadioCommander.ttsMuted

        val modeDesc = when {
            muted -> "Wyciszony (TTS Mute włączone)"
            cloudReady -> "Klon Głosu AI 1:1 (Chmura + Cache MP3) + Fallback Emanator DSP"
            localReady -> "Żeński Neural PL + Procesor Emanator DSP (Offline)"
            else -> "Inicjalizacja silnika mowy..."
        }

        val items = arrayOf<CharSequence>(
            "▶ Odsłuchaj filmowe powitanie Joi (PL)",
            "▶ Odsłuchaj dłuższą wypowiedź (test barwy i płynności)",
            "🔔 Zagraj 4-nutowy dzwonek Emanatora (Blade Runner 2049)",
            "⏹ Zatrzymaj aktualną mowę Joi"
        )

        AlertDialog.Builder(activity)
            .setTitle("Głos Joi K-2049 • $modeDesc")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        RadioCommander.ttsMuted = false
                        JoiVoiceEngine.playEmanatorChime()
                        activity.window?.decorView?.postDelayed({
                            JoiAssistant.speak(
                                appCtx,
                                "Dobry wieczór. Cieszę się, że jesteś. Czego dzisiaj posłuchamy?"
                            )
                        }, 520L)
                    }
                    1 -> {
                        RadioCommander.ttsMuted = false
                        JoiAssistant.speak(
                            appCtx,
                            "Wszystkie systemy K dwadzieścia czterdzieści dziewięć działają płynnie. Mogę wyszukać dla Ciebie odcinki z dowolnego okresu albo przewinąć podcast dokładnie tam, gdzie chcesz."
                        )
                    }
                    2 -> JoiVoiceEngine.playEmanatorChime()
                    3 -> JoiVoiceEngine.stopSpeaking()
                }
            }
            .setNegativeButton("Zamknij", null)
            .show()
    }

    /**
     * Szybkie kopiowanie raportu diagnostycznego Markdown dla AI prosto do schowka.
     */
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
     * Pełne menu narzędzi diagnostycznych logów i głosu Joi (wywoływane z szuflady Joi).
     */
    fun showLogsToolsDialog(activity: Activity, onLogsChanged: () -> Unit) {
        val appCtx = activity.applicationContext
        val count = JoiLearningLogger.getCount(appCtx)
        val loggingOn = JoiLearningLogger.isEnabled(appCtx)

        val options = arrayOf<CharSequence>(
            "🎙 Test filmowego głosu Joi i dzwonka Emanatora",
            "📋 Kopiuj raport dla AI do schowka ($count wpisów)",
            "📤 Udostępnij plik .txt (raport Markdown)",
            "📤 Udostępnij plik .json (dataset treningowy Joi 4.0)",
            "📝 Dopisz uwagę do ostatniej wypowiedzi",
            "👁 Podgląd ostatnich wpisów na ekranie",
            if (loggingOn) "⏸ Wstrzymaj zapisywanie logów" else "▶ Włącz zapisywanie logów",
            "🗑 Wyczyść wszystkie logi"
        )

        AlertDialog.Builder(activity)
            .setTitle("Narzędzia i Logi Joi 3.0 / 4.0")
            .setItems(options) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> showVoiceDiagnosticsDialog(activity)
                    1 -> copyLogsForAiWithToast(activity)
                    2 -> JoiLearningLogger.shareLogsFile(activity, asJson = false)
                    3 -> JoiLearningLogger.shareLogsFile(activity, asJson = true)
                    4 -> showAttachNoteToLastLogDialog(activity, onLogsChanged)
                    5 -> showLogsPreviewDialog(activity)
                    6 -> {
                        JoiLearningLogger.setEnabled(appCtx, !loggingOn)
                        Toast.makeText(
                            activity,
                            if (!loggingOn) "Zapisywanie logów Joi WŁĄCZONE." else "Zapisywanie logów Joi WSTRZYMANE.",
                            Toast.LENGTH_SHORT
                        ).show()
                        onLogsChanged()
                    }
                    7 -> {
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
