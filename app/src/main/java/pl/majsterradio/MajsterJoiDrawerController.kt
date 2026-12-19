package pl.majsterradio

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Kontroler wysuwanej szuflady asystentki głosowej Joi:
 * - obsługa wizualizatora fali Voight-Kampff oraz statusu transkrypcji na żywo,
 * - pole tekstowego wpisywania komend i przełącznik wyciszenia głosu TTS,
 * - panel Trybu Nauki („✓ Dobrze” / „✕ Źle — popraw Joi”),
 * - szybkie przyciski eksportu i podglądu logów diagnostycznych (JoiLearningLogger).
 */
class MajsterJoiDrawerController(
    private val activity: Activity,
    private val isClassicThemeProvider: () -> Boolean,
    private val onExpansionChanged: (Boolean) -> Unit,
    private val onPlayerHudSyncRequested: () -> Unit
) {

    var isExpanded: Boolean = false
        private set

    var lastCapturedUserVoicePhrase: String = ""
        private set

    var awaitingLearningFeedback: Boolean = false

    lateinit var containerView: LinearLayout
        private set

    private lateinit var waveView: K2049VoightKampffWaveView
    private lateinit var statusTv: TextView
    private lateinit var muteVoiceBtn: TextView
    private lateinit var learningBox: LinearLayout
    private lateinit var learningPromptTv: TextView
    private lateinit var learningGoodBtn: TextView
    private lateinit var learningFixBtn: TextView
    private lateinit var copyLogsQuickBtn: TextView
    private lateinit var logsMenuQuickBtn: TextView
    private lateinit var commandInput: EditText

    private fun dp(value: Int): Int = K2049ClassicPalette.dp(activity, value)

    fun buildPanel(): LinearLayout {
        val classic = isClassicThemeProvider()

        val drawer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (isExpanded) View.VISIBLE else View.GONE
            setPadding(dp(14), dp(10), dp(14), dp(12))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    activity,
                    fillHex = "#0B1320",
                    strokeHex = "#1E3A5F",
                    strokeWidthDp = 1f,
                    radiusDp = 16f
                )
            } else {
                K2049HudPalette.frame(
                    activity,
                    fillTopHex = "#0D1A2B",
                    fillBottomHex = "#08111D",
                    strokeHex = "#246B8E",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = K2049HudPalette.ACCENT_CYAN,
                    cutDp = 10f,
                    insetDp = 3f,
                    glowStrength = 0.65f
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(10)
                rightMargin = dp(10)
                bottomMargin = dp(6)
            }
        }

        // 1. Wiersz nagłówka szuflady
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        statusTv = TextView(activity).apply {
            text = "JOI GOTOWA • Powiedz „Joi” lub kliknij 1× w słuchawkę"
            setTextColor(Color.parseColor(K2049ClassicPalette.ACCENT_CYAN))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        muteVoiceBtn = TextView(activity).apply {
            text = "GŁOS WŁ."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    activity,
                    fillHex = "#132032",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 12f
                )
            } else {
                K2049HudPalette.frame(
                    activity,
                    fillTopHex = "#112236",
                    fillBottomHex = "#0B1726",
                    strokeHex = "#1B3B56",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = K2049HudPalette.ACCENT_CYAN,
                    cutDp = 6f,
                    insetDp = 2f,
                    glowStrength = 0.25f
                )
            }
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setOnClickListener {
                RadioCommander.setVoiceMuted(!RadioCommander.ttsMuted)
                onPlayerHudSyncRequested()
            }
        }

        val closeDrawerBtn = TextView(activity).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setPadding(dp(10), dp(4), dp(6), dp(4))
            setOnClickListener {
                JoiAssistant.cancelActiveSession(activity)
                setExpanded(false)
            }
        }

        headerRow.addView(statusTv)
        headerRow.addView(muteVoiceBtn)
        headerRow.addView(closeDrawerBtn)
        drawer.addView(headerRow)

        // 2. Wizualizator fali Voight-Kampff
        waveView = K2049VoightKampffWaveView(activity, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                topMargin = dp(6)
                bottomMargin = dp(8)
            }
        }
        drawer.addView(waveView)

        // 3. Panel Trybu Nauki Joi + szybki eksport logów dla AI
        learningBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = K2049ClassicPalette.roundedShape(
                activity,
                fillHex = "#19150C",
                strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                strokeWidthDp = 1f,
                radiusDp = 12f
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }

        learningPromptTv = TextView(activity).apply {
            text = "🧠 TRYB NAUKI AKTYWNY — powiedz komendę i oceń reakcję Joi"
            setTextColor(Color.parseColor("#FFB74D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        learningBox.addView(learningPromptTv)

        val learningBtnsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }

        learningGoodBtn = TextView(activity).apply {
            text = "✓ Dobrze"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = K2049ClassicPalette.roundedShape(
                activity,
                fillHex = "#0B261A",
                strokeHex = "#22C55E",
                strokeWidthDp = 1f,
                radiusDp = 10f
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
            setOnClickListener {
                MajsterJoiUiBridge.confirmPositiveLearningTurn(activity) {
                    awaitingLearningFeedback = false
                    syncLearningBar()
                }
            }
        }

        learningFixBtn = TextView(activity).apply {
            text = "✕ Źle — popraw Joi"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0B0F17"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = K2049ClassicPalette.roundedShape(
                activity,
                fillHex = K2049ClassicPalette.ACCENT_AMBER_BRIGHT,
                radiusDp = 10f
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.35f)
            setOnClickListener {
                MajsterJoiUiBridge.showJoiCorrectionDialog(activity, lastCapturedUserVoicePhrase) {
                    awaitingLearningFeedback = false
                    syncLearningBar()
                    onPlayerHudSyncRequested()
                }
            }
        }

        learningBtnsRow.addView(learningGoodBtn)
        learningBtnsRow.addView(learningFixBtn)
        learningBox.addView(learningBtnsRow)

        val logsQuickRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }

        copyLogsQuickBtn = TextView(activity).apply {
            text = "📋 Kopiuj logi dla AI"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(K2049ClassicPalette.ACCENT_CYAN))
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = K2049ClassicPalette.roundedShape(
                activity,
                fillHex = "#0B1D2E",
                strokeHex = "#1E5273",
                strokeWidthDp = 1f,
                radiusDp = 9f
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f).apply {
                rightMargin = dp(6)
            }
            setOnClickListener {
                MajsterJoiUiBridge.copyLogsForAiWithToast(activity)
            }
        }

        logsMenuQuickBtn = TextView(activity).apply {
            text = "📤 Logi / Wyczyść"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = K2049ClassicPalette.roundedShape(
                activity,
                fillHex = "#111A28",
                strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                strokeWidthDp = 1f,
                radiusDp = 9f
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                MajsterJoiUiBridge.showLogsToolsDialog(activity) {
                    syncLearningBar()
                }
            }
        }

        logsQuickRow.addView(copyLogsQuickBtn)
        logsQuickRow.addView(logsMenuQuickBtn)
        learningBox.addView(logsQuickRow)
        drawer.addView(learningBox)

        // 4. Wiersz ręcznego wpisywania komend i przycisku mikrofonu
        val inputRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        commandInput = EditText(activity).apply {
            hint = "Np. Włącz Radio 357 / Kryminatorium..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            setSingleLine(true)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    activity,
                    fillHex = "#070C14",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 12f
                )
            } else {
                K2049HudPalette.frame(
                    activity,
                    fillTopHex = "#070E18",
                    fillBottomHex = "#060B13",
                    strokeHex = "#1B3B56",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#2980A6",
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.2f
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitTypedCommand()
                    true
                } else false
            }
        }

        val speakNowBtn = TextView(activity).apply {
            text = if (classic) "🎤 MÓW" else "MÓW"
            setTextColor(Color.parseColor(if (classic) "#081018" else K2049HudPalette.ACCENT_CYAN))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(activity, K2049ClassicPalette.ACCENT_CYAN, radiusDp = 12f)
            } else {
                K2049HudPalette.frame(
                    activity,
                    fillTopHex = "#0B2536",
                    fillBottomHex = "#071824",
                    strokeHex = K2049HudPalette.ACCENT_CYAN,
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = K2049HudPalette.ACCENT_CYAN,
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.55f
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { startListeningWithPermissionCheck() }
        }

        val sendCmdBtn = TextView(activity).apply {
            text = "WYŚLIJ"
            setTextColor(Color.parseColor(if (classic) "#0B0F17" else K2049HudPalette.ACCENT_AMBER_BRIGHT))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(activity, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 12f)
            } else {
                K2049HudPalette.frame(
                    activity,
                    fillTopHex = "#291807",
                    fillBottomHex = "#170E05",
                    strokeHex = K2049HudPalette.ACCENT_AMBER,
                    glowHex = K2049HudPalette.ACCENT_AMBER,
                    bracketHex = K2049HudPalette.ACCENT_AMBER_BRIGHT,
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.6f
                )
            }
            setOnClickListener { submitTypedCommand() }
        }

        inputRow.addView(commandInput)
        inputRow.addView(speakNowBtn)
        inputRow.addView(sendCmdBtn)
        drawer.addView(inputRow)

        containerView = drawer
        syncState()
        return drawer
    }

    fun setExpanded(expanded: Boolean) {
        isExpanded = expanded
        if (::containerView.isInitialized) {
            containerView.visibility = if (expanded) View.VISIBLE else View.GONE
            if (expanded) {
                syncLearningBar()
            } else if (::commandInput.isInitialized) {
                MajsterJoiUiBridge.hideKeyboard(activity, commandInput)
            }
        }
        onExpansionChanged(expanded)
    }

    fun handleLensClick() {
        if (!isExpanded) {
            setExpanded(true)
            startListeningWithPermissionCheck()
            return
        }
        if (JoiAssistant.isListening || JoiAssistant.isSpeaking) {
            JoiAssistant.cancelActiveSession(activity)
            setExpanded(false)
        } else {
            startListeningWithPermissionCheck()
        }
    }

    fun startListeningWithPermissionCheck() {
        if (!MajsterJoiUiBridge.ensureRecordAudioPermission(activity, MajsterJoiUiBridge.REQ_AUDIO_PERM_JOI)) {
            return
        }
        val closeAfter = !MajsterJoiUiBridge.isLearningModeActive(activity)
        JoiAssistant.startManualListen(activity, closeAfter)
    }

    fun onTranscriptUpdated(rawTxt: String) {
        if (::statusTv.isInitialized) {
            statusTv.text = rawTxt
        }
        captureUserPhraseIfNeeded(rawTxt)
        syncLearningBar()
    }

    fun pushVisualizerLevel(level: Float, speaking: Boolean) {
        if (::waveView.isInitialized) {
            waveView.pushLevel(level, speaking)
        }
    }

    fun onAutoCloseRequested() {
        if (isExpanded && !MajsterJoiUiBridge.isLearningModeActive(activity)) {
            setExpanded(false)
        } else {
            syncLearningBar()
        }
    }

    fun syncState() {
        if (!::containerView.isInitialized) return
        muteVoiceBtn.text = if (RadioCommander.ttsMuted) "GŁOS WYŁ." else "GŁOS WŁ."
        muteVoiceBtn.setTextColor(
            if (RadioCommander.ttsMuted) Color.parseColor(K2049HudPalette.ACCENT_AMBER_BRIGHT)
            else Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY)
        )
        if (JoiAssistant.lastTranscript.isNotBlank()) {
            statusTv.text = JoiAssistant.lastTranscript
        } else if (VoiceGuardService.guardEnabled) {
            statusTv.text = RadioCommander.guardStatusText
        }
        syncLearningBar()
    }

    fun syncLearningBar() {
        if (!::learningBox.isInitialized) return
        val learningOn = MajsterJoiUiBridge.isLearningModeActive(activity)
        if (!learningOn) {
            learningBox.visibility = View.GONE
            return
        }
        learningBox.visibility = View.VISIBLE

        val logsCount = JoiLearningLogger.getCount(activity)
        copyLogsQuickBtn.text = if (logsCount > 0) "📋 Kopiuj logi dla AI ($logsCount)" else "📋 Kopiuj logi dla AI"

        val phrase = MajsterJoiUiBridge.readLatestHeardPhrase(lastCapturedUserVoicePhrase)
        val hasPendingTurn = awaitingLearningFeedback || JoiLearningStore.lastTurnForFeedback != null

        if (phrase.isNotBlank() && hasPendingTurn) {
            learningPromptTv.text = "🧠 Usłyszałam: „$phrase” — czy reakcja Joi jest prawidłowa?"
            learningGoodBtn.visibility = View.VISIBLE
        } else if (phrase.isNotBlank()) {
            learningPromptTv.text = "🧠 Ostatnia fraza: „$phrase”"
            learningGoodBtn.visibility = View.GONE
        } else {
            learningPromptTv.text = "🧠 TRYB NAUKI AKTYWNY — powiedz komendę lub kliknij „Popraw Joi”"
            learningGoodBtn.visibility = View.GONE
        }
    }

    private fun submitTypedCommand() {
        val raw = commandInput.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) return
        commandInput.setText("")
        MajsterJoiUiBridge.hideKeyboard(activity, commandInput)
        lastCapturedUserVoicePhrase = raw
        awaitingLearningFeedback = true
        JoiAssistant.handleTextCommand(activity, raw)
    }

    private fun captureUserPhraseIfNeeded(rawTxt: String) {
        val t = rawTxt.trim()
        when {
            t.startsWith("„") && t.endsWith("”") && t.length > 3 -> {
                val inner = t.substring(1, t.length - 1).trim()
                if (inner.length >= 2 && !JoiAssistant.isListening) {
                    lastCapturedUserVoicePhrase = inner
                    awaitingLearningFeedback = true
                }
            }
            t.startsWith("Ty: „") && t.endsWith("”") -> {
                val inner = t.removePrefix("Ty: „").removeSuffix("”").trim()
                if (inner.length >= 2) {
                    lastCapturedUserVoicePhrase = inner
                    awaitingLearningFeedback = true
                }
            }
        }
    }
}
