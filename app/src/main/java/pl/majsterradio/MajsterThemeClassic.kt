package pl.majsterradio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

object K2049ThemePrefs {
    private const val PREFS_NAME = "k2049_ui_prefs_v1"
    private const val KEY_UI_THEME = "selected_ui_theme"
    private const val KEY_AUTO_PLAY_NEXT_EP = "auto_play_next_podcast_ep"
    private const val KEY_HEADSET_SINGLE_TAP_JOI = "headset_single_tap_joi_enabled"
    private const val KEY_DBL_CLICK_HEADSET_ONLY = "vol_dbl_click_headset_only"
    private const val KEY_VOICE_ID_ONLY = "joi_voice_id_only_enabled"
    private const val KEY_JOI_LEARNING_MODE = "joi_learning_mode_enabled"

    fun getTheme(context: Context): K2049UiTheme {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_UI_THEME, K2049UiTheme.CRT_HUD.name)
        return if (raw == K2049UiTheme.CLASSIC.name) K2049UiTheme.CLASSIC else K2049UiTheme.CRT_HUD
    }

    fun setTheme(context: Context, theme: K2049UiTheme) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_UI_THEME, theme.name)
            .apply()
    }

    fun isAutoPlayNextEpisodeEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_PLAY_NEXT_EP, true)

    fun setAutoPlayNextEpisodeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_PLAY_NEXT_EP, enabled)
            .apply()
    }

    /**
     * Czy pojedyncze kliknięcie w słuchawkę z mikrofonem (Play/Pause) ma wywoływać Joi
     * (poza trybem Android Auto). Domyślnie WŁĄCZONE.
     */
    fun isHeadsetSingleTapJoiEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HEADSET_SINGLE_TAP_JOI, true)

    fun setHeadsetSingleTapJoiEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HEADSET_SINGLE_TAP_JOI, enabled)
            .apply()
    }

    // Aliasy zachowane dla pełnej kompatybilności wstecznej
    fun isDoubleClickHeadsetOnly(context: Context): Boolean = isHeadsetSingleTapJoiEnabled(context)

    fun setDoubleClickHeadsetOnly(context: Context, enabled: Boolean) =
        setHeadsetSingleTapJoiEnabled(context, enabled)

    fun isVoiceIdOnlyEnabled(context: Context): Boolean {
        if (JoiVoiceIdManager.hasEnrolledProfile(context)) {
            return JoiVoiceIdManager.isVoiceIdRestricted(context)
        }
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_VOICE_ID_ONLY, true)
    }

    fun setVoiceIdOnlyEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_VOICE_ID_ONLY, enabled)
            .apply()
        JoiVoiceIdManager.setVoiceIdRestricted(context, enabled)
    }

    fun isJoiLearningModeEnabled(context: Context): Boolean =
        JoiLearningStore.isLearningModeEnabled(context)

    fun setJoiLearningModeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_JOI_LEARNING_MODE, enabled)
            .apply()
        JoiLearningStore.setLearningModeEnabled(context, enabled)
        if (enabled) {
            JoiLearningLogger.setEnabled(context, true)
        }
    }
}

data class K2049AudioRouteSnapshot(
    val hasHeadsetWithMic: Boolean,
    val isBluetoothSpeakerOnly: Boolean,
    val deviceLabel: String
)

/**
 * Bezpośredni, silnie typowany mostek łączący okno ustawień z modułem VoiceID,
 * detektorem słuchawek oraz rejestratorem logów Trybu Nauki (zero refleksji Class.forName).
 */
object K2049JoiSettingsBridge {
    const val REQUIRED_VOICE_SAMPLES = 3

    var audioRouteInspector: ((Context) -> K2049AudioRouteSnapshot)? = null
    var voiceSamplesCountProvider: ((Context) -> Int)? = null
    var recordVoiceSampleHandler: ((Context, Int, (Boolean, String) -> Unit) -> Unit)? = null
    var clearVoiceProfileHandler: ((Context) -> Unit)? = null

    var learnedRulesCountProvider: ((Context) -> Int)? = null
    var clearLearnedRulesHandler: ((Context) -> Unit)? = null

    var requestRecordAudioPermissionHandler: (() -> Unit)? = null
    var onVoiceIdFilterToggled: ((Context, Boolean) -> Unit)? = null
    var onLearningModeToggled: ((Context, Boolean) -> Unit)? = null

    fun inspectAudioRoute(context: Context): K2049AudioRouteSnapshot {
        audioRouteInspector?.let { custom ->
            runCatching { return custom(context) }
        }
        if (RadioCommander.isCarUiMode(context)) {
            return K2049AudioRouteSnapshot(
                hasHeadsetWithMic = false,
                isBluetoothSpeakerOnly = false,
                deviceLabel = "Android Auto"
            )
        }

        val hasHeadsetMic = JoiHeadsetDetector.isHeadsetWithMicConnected(context)
        val isBtSpeakerNoMic = JoiHeadsetDetector.isBluetoothSpeakerWithoutMicConnected(context)
        val label = resolveConnectedAudioDeviceLabel(context, hasHeadsetMic, isBtSpeakerNoMic)

        return K2049AudioRouteSnapshot(
            hasHeadsetWithMic = hasHeadsetMic,
            isBluetoothSpeakerOnly = isBtSpeakerNoMic,
            deviceLabel = label
        )
    }

    private fun resolveConnectedAudioDeviceLabel(
        context: Context,
        hasHeadsetMic: Boolean,
        isBtSpeakerNoMic: Boolean
    ): String {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return "Głośnik wbudowany telefonu"
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

            val btDev = outputs.firstOrNull { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
            }
            if (btDev != null) {
                val name = btDev.productName?.toString()?.trim().orEmpty()
                if (name.isNotBlank()) return name
                return if (hasHeadsetMic) "Słuchawki Bluetooth" else "Głośnik Bluetooth"
            }

            val wiredDev = outputs.firstOrNull { dev ->
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
            }
            if (wiredDev != null) {
                val name = wiredDev.productName?.toString()?.trim().orEmpty()
                return name.ifBlank { "Słuchawki przewodowe" }
            }

            when {
                hasHeadsetMic -> "Zestaw słuchawkowy z mikrofonem"
                isBtSpeakerNoMic -> "Głośnik Bluetooth"
                else -> "Głośnik wbudowany telefonu"
            }
        } catch (_: Throwable) {
            "Głośnik wbudowany telefonu"
        }
    }

    fun getEnrolledSamplesCount(context: Context): Int {
        val stepsInProgress = JoiVoiceIdManager.getCollectedEnrollmentSteps()
        return when {
            stepsInProgress > 0 -> stepsInProgress.coerceIn(0, REQUIRED_VOICE_SAMPLES)
            JoiVoiceIdManager.hasEnrolledProfile(context) -> REQUIRED_VOICE_SAMPLES
            else -> 0
        }
    }

    fun isVoiceProfileReady(context: Context): Boolean =
        JoiVoiceIdManager.hasEnrolledProfile(context) && JoiVoiceIdManager.getCollectedEnrollmentSteps() == 0

    fun getLearnedRulesCount(context: Context): Int =
        JoiLearningStore.getAllRules(context).size
}

object K2049ClassicPalette {
    const val BG_MAIN = "#060A10"
    const val BG_PANEL = "#0D141F"
    const val BG_CARD = "#101824"
    const val BORDER_SUBTLE = "#1E2C3E"
    const val ACCENT_AMBER = "#FF9800"
    const val ACCENT_AMBER_BRIGHT = "#FFA726"
    const val ACCENT_CYAN = "#00DCEB"
    const val TEXT_PRIMARY = "#F8FAFC"
    const val TEXT_SECONDARY = "#94A3B8"

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()

    fun dpF(context: Context, value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics
        )

    fun roundedShape(
        context: Context,
        fillHex: String,
        strokeHex: String? = null,
        strokeWidthDp: Float = 0f,
        radiusDp: Float = 14f
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpF(context, radiusDp)
        setColor(Color.parseColor(fillHex))
        if (strokeHex != null && strokeWidthDp > 0f) {
            val sw = dpF(context, strokeWidthDp).toInt().coerceAtLeast(1)
            setStroke(sw, Color.parseColor(strokeHex))
        }
    }

    fun ovalShape(fillHex: String): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.parseColor(fillHex))
    }
}

class K2049GearButtonView(
    context: Context,
    private val classicStyle: Boolean = false
) : View(context) {
    private val density = resources.displayMetrics.density
    private val gearPath = Path()
    private val socketPath = Path()

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.2f * density
        color = Color.parseColor("#2600DCEB")
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (classicStyle) Color.parseColor("#0E1623") else Color.parseColor("#081422")
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = if (classicStyle) Color.parseColor("#1E2C3E") else Color.parseColor("#1E5D82")
    }
    private val cogGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3.2f * density
        color = Color.parseColor("#3200DCEB")
    }
    private val cogStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 1.55f * density
        color = if (classicStyle) Color.parseColor("#CBD5E1") else Color.parseColor("#7DD3FC")
    }
    private val axlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = Color.parseColor("#FFB74D")
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val cx = w * 0.5f
        val cy = h * 0.5f
        val minDim = min(w, h).toFloat()
        if (minDim <= 4f) return

        val inset = 2.5f * density
        val l = inset
        val t = inset
        val r = w - inset
        val b = h - inset
        val cut = min(6.5f * density, minDim * 0.22f)

        socketPath.reset()
        if (classicStyle) {
            socketPath.addRoundRect(RectF(l, t, r, b), 12f * density, 12f * density, Path.Direction.CW)
        } else {
            socketPath.moveTo(l + cut, t)
            socketPath.lineTo(r - cut, t)
            socketPath.lineTo(r, t + cut)
            socketPath.lineTo(r, b - cut)
            socketPath.lineTo(r - cut, b)
            socketPath.lineTo(l + cut, b)
            socketPath.lineTo(l, b - cut)
            socketPath.lineTo(l, t + cut)
            socketPath.close()
        }

        gearPath.reset()
        val rIn = minDim * 0.215f
        val rOut = minDim * 0.315f
        val teeth = 8
        val stepDeg = 360.0 / teeth.toDouble()
        for (i in 0 until teeth) {
            val baseDeg = i * stepDeg
            val a1 = Math.toRadians(baseDeg - 13.0)
            val a2 = Math.toRadians(baseDeg - 7.5)
            val a3 = Math.toRadians(baseDeg + 7.5)
            val a4 = Math.toRadians(baseDeg + 13.0)

            val x1 = cx + (rIn * cos(a1)).toFloat()
            val y1 = cy + (rIn * sin(a1)).toFloat()
            val x2 = cx + (rOut * cos(a2)).toFloat()
            val y2 = cy + (rOut * sin(a2)).toFloat()
            val x3 = cx + (rOut * cos(a3)).toFloat()
            val y3 = cy + (rOut * sin(a3)).toFloat()
            val x4 = cx + (rIn * cos(a4)).toFloat()
            val y4 = cy + (rIn * sin(a4)).toFloat()

            if (i == 0) gearPath.moveTo(x1, y1) else gearPath.lineTo(x1, y1)
            gearPath.lineTo(x2, y2)
            gearPath.lineTo(x3, y3)
            gearPath.lineTo(x4, y4)
        }
        gearPath.close()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val minDim = min(width, height).toFloat()
        if (minDim <= 4f) return

        if (!classicStyle) {
            canvas.drawPath(socketPath, haloPaint)
        }
        canvas.drawPath(socketPath, bgPaint)
        canvas.drawPath(socketPath, borderPaint)

        if (!classicStyle) {
            canvas.drawPath(gearPath, cogGlowPaint)
        }
        canvas.drawPath(gearPath, cogStrokePaint)
        canvas.drawCircle(cx, cy, minDim * 0.105f, axlePaint)
    }
}

class K2049SettingsModalView(
    context: Context,
    private var currentTheme: K2049UiTheme,
    private val onSelectTheme: (K2049UiTheme) -> Unit,
    private val onClose: () -> Unit
) : FrameLayout(context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val outerScroll: ScrollView
    private val cardHost: LinearLayout

    private var confirmClearOfflineArmed: Boolean = false
    private var confirmClearVoiceArmed: Boolean = false
    private var confirmClearLearnedArmed: Boolean = false
    private var confirmClearLogsArmed: Boolean = false
    private var voiceRecordingInProgress: Boolean = false
    private var voiceCalibrationStatusMsg: String = ""

    init {
        setBackgroundColor(Color.parseColor("#CC03060C"))
        isClickable = true
        isFocusable = true
        setOnClickListener {
            if (!voiceRecordingInProgress && !JoiVoiceIdManager.isEnrollingNow) {
                onClose()
            }
        }

        outerScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                val mh = K2049ClassicPalette.dp(context, 18)
                val mv = K2049ClassicPalette.dp(context, 22)
                leftMargin = mh
                rightMargin = mh
                topMargin = mv
                bottomMargin = mv
            }
        }

        cardHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        outerScroll.addView(cardHost)
        addView(outerScroll)
        rebuildModalContent(currentTheme)
    }

    /**
     * Pozwala automatycznie rozpocząć nagrywanie próbki głosu z poziomu MainActivity
     * natychmiast po przyznaniu uprawnienia RECORD_AUDIO w oknie systemowym.
     */
    fun triggerVoiceSampleRecording() {
        startVoiceSampleRecordingInternal()
    }

    private fun startVoiceSampleRecordingInternal() {
        if (voiceRecordingInProgress || JoiVoiceIdManager.isEnrollingNow) return

        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val permRequester = K2049JoiSettingsBridge.requestRecordAudioPermissionHandler
            if (permRequester != null) {
                voiceCalibrationStatusMsg = "Zezwól na dostęp do mikrofonu w oknie systemowym, aby nagrać próbkę głosu..."
                rebuildModalContent(currentTheme)
                permRequester.invoke()
            } else {
                voiceCalibrationStatusMsg = "Brak uprawnienia mikrofonu — zezwól aplikacji na dostęp do mikrofonu."
                rebuildModalContent(currentTheme)
            }
            return
        }

        // Gdy profil był już zapisany (3/3) i zaczynamy nową kalibrację, czyścimy bufor pośredni
        if (JoiVoiceIdManager.getCollectedEnrollmentSteps() == 0 && JoiVoiceIdManager.hasEnrolledProfile(context)) {
            JoiVoiceIdManager.resetEnrollmentSteps()
        }

        val stepIdx = JoiVoiceIdManager.getCollectedEnrollmentSteps().coerceIn(0, 2)
        val promptHint = JoiVoiceIdManager.ENROLLMENT_PROMPTS.getOrElse(stepIdx) {
            "Mów teraz wyraźnie przez ok. 2,5 sekundy..."
        }

        confirmClearVoiceArmed = false
        voiceRecordingInProgress = true
        voiceCalibrationStatusMsg = "🎙 Przygotowuję mikrofon • $promptHint"
        rebuildModalContent(currentTheme)

        JoiVoiceIdManager.recordNextEnrollmentSample(
            context = context,
            onProgressStatus = { liveStatus ->
                mainHandler.post {
                    voiceRecordingInProgress = true
                    voiceCalibrationStatusMsg = "$liveStatus\n$promptHint"
                    rebuildModalContent(currentTheme)
                }
            },
            onFinishedStep = { ok, _, message ->
                mainHandler.post {
                    voiceRecordingInProgress = false
                    voiceCalibrationStatusMsg = message
                    if (ok && JoiVoiceIdManager.hasEnrolledProfile(context) && JoiVoiceIdManager.getCollectedEnrollmentSteps() == 0) {
                        K2049ThemePrefs.setVoiceIdOnlyEnabled(context, true)
                        K2049JoiSettingsBridge.onVoiceIdFilterToggled?.invoke(context, true)
                    }
                    rebuildModalContent(currentTheme)
                }
            }
        )
    }

    fun rebuildModalContent(activeTheme: K2049UiTheme) {
        val prevScrollY = outerScroll.scrollY
        currentTheme = activeTheme
        val classic = (activeTheme == K2049UiTheme.CLASSIC)
        cardHost.removeAllViews()

        val padH = K2049ClassicPalette.dp(context, 18)
        val padV = K2049ClassicPalette.dp(context, 16)
        cardHost.setPadding(padH, padV, padH, padV)
        cardHost.background = if (classic) {
            K2049ClassicPalette.roundedShape(
                context,
                fillHex = K2049ClassicPalette.BG_PANEL,
                strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                strokeWidthDp = 1.2f,
                radiusDp = 20f
            )
        } else {
            K2049HudPalette.frame(
                context,
                fillTopHex = "#0D1A2C",
                fillBottomHex = "#07101C",
                strokeHex = "#246B8E",
                glowHex = K2049HudPalette.ACCENT_CYAN,
                bracketHex = K2049HudPalette.ACCENT_AMBER_BRIGHT,
                cutDp = 13f,
                insetDp = 3.5f,
                glowStrength = 0.85f
            )
        }

        // 1. Nagłówek okna ustawień
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = K2049ClassicPalette.dp(context, 14)
            }
        }

        val headerIcon = K2049GearButtonView(context, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(
                K2049ClassicPalette.dp(context, 34),
                K2049ClassicPalette.dp(context, 34)
            ).apply {
                rightMargin = K2049ClassicPalette.dp(context, 10)
            }
        }
        headerRow.addView(headerIcon)

        val titleTv = TextView(context).apply {
            text = if (classic) "Ustawienia aplikacji" else "USTAWIENIA // SYSTEM K-2049"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.TEXT_PRIMARY else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.create(if (classic) "sans-serif-medium" else "sans-serif-condensed", Typeface.BOLD)
            letterSpacing = if (classic) 0.01f else 0.05f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (!classic) {
                setShadowLayer(K2049ClassicPalette.dpF(context, 7f), 0f, 0f, Color.parseColor("#99FF9800"))
            }
        }
        headerRow.addView(titleTv)

        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(
                K2049ClassicPalette.dp(context, 10),
                K2049ClassicPalette.dp(context, 4),
                K2049ClassicPalette.dp(context, 6),
                K2049ClassicPalette.dp(context, 4)
            )
            setOnClickListener {
                if (!voiceRecordingInProgress && !JoiVoiceIdManager.isEnrollingNow) {
                    onClose()
                }
            }
        }
        headerRow.addView(closeBtn)
        cardHost.addView(headerRow)

        // 2. Sekcja: Motyw interfejsu
        cardHost.addView(buildSectionLabel("MOTYW INTERFEJSU", classic, topMarginDp = 0))
        cardHost.addView(
            buildThemeOptionRow(
                title = "CRT HUD",
                subtitle = "Futurystyczna siatka CRT, ścięte ramki 45°, poświaty neonowe i heksagonalny odtwarzacz",
                selected = (activeTheme == K2049UiTheme.CRT_HUD),
                classicModal = classic
            ) {
                confirmClearOfflineArmed = false
                onSelectTheme(K2049UiTheme.CRT_HUD)
            }
        )
        cardHost.addView(
            buildThemeOptionRow(
                title = "Klasyczny",
                subtitle = "Pierwotny ciemny układ z gładkimi, zaokrąglonymi kartami bez poświat",
                selected = (activeTheme == K2049UiTheme.CLASSIC),
                classicModal = classic
            ) {
                confirmClearOfflineArmed = false
                onSelectTheme(K2049UiTheme.CLASSIC)
            }
        )

        // 3. Sekcja: Słuchawki Bluetooth (1× kliknięcie -> Joi)
        cardHost.addView(buildSectionLabel("WYBUDZANIE JOI • SŁUCHAWKI (1× KLIK)", classic, topMarginDp = 8))
        cardHost.addView(buildHeadsetSingleTapPanel(classic))

        // 4. Sekcja: Konfiguracja Twojego głosu (VoiceID)
        cardHost.addView(buildSectionLabel("PROFIL TWOJEGO GŁOSU (JOI VOICE ID)", classic, topMarginDp = 12))
        cardHost.addView(buildVoiceIdEnrollmentPanel(classic))

        // 5. Sekcja: Tryb Nauki Joi + Logi diagnostyczne dla AI
        cardHost.addView(buildSectionLabel("TRYB NAUKI JOI I LOGI DIAGNOSTYCZNE", classic, topMarginDp = 12))
        cardHost.addView(buildJoiLearningAndLogsPanel(classic))

        // 6. Sekcja: Czułość nasłuchu w tle (1–5)
        cardHost.addView(buildSectionLabel("CZUŁOŚĆ NASŁUCHU W TLE (JOI)", classic, topMarginDp = 12))
        cardHost.addView(buildGuardSensitivityPanel(classicModal = classic))

        // 7. Sekcja: Odtwarzanie podcastów + pamięć Offline
        cardHost.addView(buildSectionLabel("ODTWARZANIE PODCASTÓW I PAMIĘĆ OFFLINE", classic, topMarginDp = 12))
        cardHost.addView(buildPodcastAndOfflinePanel(classic))

        outerScroll.post { outerScroll.scrollTo(0, prevScrollY) }
    }

    private fun buildSectionLabel(textStr: String, classic: Boolean, topMarginDp: Int): TextView =
        TextView(context).apply {
            text = textStr
            setTextColor(Color.parseColor(if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.07f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (topMarginDp > 0) topMargin = K2049ClassicPalette.dp(context, topMarginDp)
                bottomMargin = K2049ClassicPalette.dp(context, 9)
            }
        }

    private fun buildPanelBox(classicModal: Boolean, highlightedAmber: Boolean = false): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = K2049ClassicPalette.dp(context, 13)
            setPadding(p, p, p, p)
            background = if (classicModal) {
                K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = if (highlightedAmber) "#1A1710" else K2049ClassicPalette.BG_CARD,
                    strokeHex = if (highlightedAmber) K2049ClassicPalette.ACCENT_AMBER else K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = if (highlightedAmber) 1.3f else 1f,
                    radiusDp = 14f
                )
            } else {
                K2049HudPalette.frame(
                    context,
                    fillTopHex = if (highlightedAmber) "#221608" else "#0B1624",
                    fillBottomHex = if (highlightedAmber) "#110C06" else "#08101B",
                    strokeHex = if (highlightedAmber) "#FFA726" else "#1E5273",
                    glowHex = if (highlightedAmber) K2049HudPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_CYAN,
                    bracketHex = if (highlightedAmber) "#FFD54F" else "#38BDF8",
                    cutDp = 9f,
                    insetDp = 2.5f,
                    glowStrength = if (highlightedAmber) 0.65f else 0.4f
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

    private fun buildHeadsetSingleTapPanel(classicModal: Boolean): View {
        val singleTapEnabled = K2049ThemePrefs.isHeadsetSingleTapJoiEnabled(context)
        val route = K2049JoiSettingsBridge.inspectAudioRoute(context)
        val box = buildPanelBox(classicModal, highlightedAmber = route.hasHeadsetWithMic && singleTapEnabled)

        val routeBadgeText: String
        val routeColorHex: String
        when {
            route.hasHeadsetWithMic -> {
                routeBadgeText = "🎧 SŁUCHAWKI Z MIKROFONEM: ${route.deviceLabel}"
                routeColorHex = "#4ADE80"
            }
            route.isBluetoothSpeakerOnly -> {
                routeBadgeText = "🔊 GŁOŚNIK BT (BEZ MIKROFONU): ${route.deviceLabel}"
                routeColorHex = "#FFB74D"
            }
            else -> {
                routeBadgeText = "📱 BRAK SŁUCHAWEK (${route.deviceLabel})"
                routeColorHex = K2049ClassicPalette.TEXT_SECONDARY
            }
        }

        val routeTv = TextView(context).apply {
            text = routeBadgeText
            setTextColor(Color.parseColor(routeColorHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            letterSpacing = 0.03f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = K2049ClassicPalette.dp(context, 8)
            }
        }
        box.addView(routeTv)

        val toggleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                K2049ThemePrefs.setHeadsetSingleTapJoiEnabled(context, !singleTapEnabled)
                rebuildModalContent(currentTheme)
            }
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = K2049ClassicPalette.dp(context, 10)
            }
        }

        val titleTv = TextView(context).apply {
            text = "1× kliknięcie słuchawki wywołuje Joi"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val descTv = TextView(context).apply {
            text = "Działa wyłącznie wtedy, gdy podłączone są słuchawki z mikrofonem (poza Android Auto). Gdy Joi słucha lub mówi, 1× klik anuluje sesję. 2× klik przełącza stację / przewija podcast, a klawisze Vol+ / Vol- zawsze sterują głośnością natywnie."
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(K2049ClassicPalette.dpF(context, 1.5f), 1.04f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(context, 3)
            }
        }
        textCol.addView(titleTv)
        textCol.addView(descTv)

        val badgeTv = buildTogglePillBadge(enabled = singleTapEnabled, classicModal = classicModal)
        toggleRow.addView(textCol)
        toggleRow.addView(badgeTv)
        box.addView(toggleRow)

        return box
    }

    private fun buildVoiceIdEnrollmentPanel(classicModal: Boolean): View {
        val totalReq = K2049JoiSettingsBridge.REQUIRED_VOICE_SAMPLES
        val stepsInProgress = JoiVoiceIdManager.getCollectedEnrollmentSteps()
        val hasSavedProfile = JoiVoiceIdManager.hasEnrolledProfile(context)
        val savedProfile = JoiVoiceIdManager.getProfile(context)
        val samplesCount = when {
            stepsInProgress > 0 -> stepsInProgress.coerceIn(0, totalReq)
            hasSavedProfile -> totalReq
            else -> 0
        }
        val profileReady = hasSavedProfile && stepsInProgress == 0
        val voiceOnlyEnabled = K2049ThemePrefs.isVoiceIdOnlyEnabled(context)
        val busyNow = voiceRecordingInProgress || JoiVoiceIdManager.isEnrollingNow

        val box = buildPanelBox(classicModal, highlightedAmber = profileReady && voiceOnlyEnabled)

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val f0Tag = if (savedProfile != null) " • ~${savedProfile.f0MeanHz.toInt()} Hz" else ""
        val statusTitle = when {
            busyNow -> "🎙 Trwa nagrywanie próbki głosu (${(stepsInProgress + 1).coerceIn(1, totalReq)}/$totalReq)..."
            profileReady -> "✓ Twój głos zapisany (3/$totalReq$f0Tag)"
            stepsInProgress > 0 -> "Kalibracja w toku ($stepsInProgress/$totalReq próbki)"
            else -> "Brak zapisanego profilu głosu (0/$totalReq)"
        }

        val statusTv = TextView(context).apply {
            text = statusTitle
            setTextColor(
                Color.parseColor(
                    when {
                        busyNow -> "#FFB74D"
                        profileReady -> "#4ADE80"
                        stepsInProgress > 0 -> K2049ClassicPalette.ACCENT_CYAN
                        else -> K2049ClassicPalette.TEXT_PRIMARY
                    }
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(statusTv)
        box.addView(topRow)

        val defaultNextPrompt = JoiVoiceIdManager.ENROLLMENT_PROMPTS.getOrElse(stepsInProgress.coerceIn(0, 2)) {
            JoiVoiceIdManager.ENROLLMENT_PROMPTS.first()
        }

        val helperText = when {
            voiceCalibrationStatusMsg.isNotBlank() -> voiceCalibrationStatusMsg
            profileReady -> "Joi porównuje 8 pasm barwy głosu i wysokość krtani (F0) z Twoim profilem, odrzucając telewizor, radio i obce osoby w tle."
            stepsInProgress > 0 -> "Kolejny krok -> $defaultNextPrompt"
            else -> "Nagraj 3 krótkie próbki (~2,4 s każda), aby Tryb Tło reagował wyłącznie na Twój głos.\n$defaultNextPrompt"
        }

        val descTv = TextView(context).apply {
            text = helperText
            setTextColor(
                Color.parseColor(
                    when {
                        busyNow -> "#FFB74D"
                        voiceCalibrationStatusMsg.isNotBlank() -> K2049ClassicPalette.ACCENT_CYAN
                        else -> K2049ClassicPalette.TEXT_SECONDARY
                    }
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(K2049ClassicPalette.dpF(context, 1.5f), 1.04f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(context, 4)
                bottomMargin = K2049ClassicPalette.dp(context, 10)
            }
        }
        box.addView(descTv)

        // 3 segmenty postępu próbek głosu
        val barsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                K2049ClassicPalette.dp(context, 7)
            ).apply {
                bottomMargin = K2049ClassicPalette.dp(context, 11)
            }
        }
        for (idx in 1..totalReq) {
            val filled = idx <= samplesCount
            val seg = View(context).apply {
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = when {
                        filled && profileReady -> "#4ADE80"
                        filled -> K2049ClassicPalette.ACCENT_CYAN
                        else -> "#1B2838"
                    },
                    radiusDp = 4f
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx > 1) leftMargin = K2049ClassicPalette.dp(context, 5)
                }
            }
            barsRow.addView(seg)
        }
        box.addView(barsRow)

        // Przełącznik: Reaguj w tle tylko na mój głos
        val filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = K2049ClassicPalette.dp(context, 10)
            }
            setOnClickListener {
                val next = !voiceOnlyEnabled
                K2049ThemePrefs.setVoiceIdOnlyEnabled(context, next)
                K2049JoiSettingsBridge.onVoiceIdFilterToggled?.invoke(context, next)
                rebuildModalContent(currentTheme)
            }
        }
        val filterLabel = TextView(context).apply {
            text = if (hasSavedProfile) {
                "Reaguj w Trybie Tło tylko na mój głos"
            } else {
                "Reaguj tylko na mój głos (aktywuje się po nagraniu 3/3)"
            }
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = K2049ClassicPalette.dp(context, 8)
            }
        }
        filterRow.addView(filterLabel)
        filterRow.addView(buildTogglePillBadge(enabled = voiceOnlyEnabled, classicModal = classicModal))
        box.addView(filterRow)

        // Przyciski akcji: Nagraj próbkę / Resetuj profil
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val nextSampleIndex = (stepsInProgress + 1).coerceIn(1, totalReq)
        val recordBtnLabel = when {
            busyNow -> "🎙 SŁUCHAM PRÓBKI $nextSampleIndex/$totalReq — MÓW TERAZ..."
            profileReady -> "🎙 NAGRAJ PROFIL GŁOSU OD NOWA (1/3)"
            else -> "🎙 NAGRAJ PRÓBKĘ GŁOSU ($nextSampleIndex/$totalReq)"
        }

        val recordBtn = TextView(context).apply {
            text = recordBtnLabel
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(if (classicModal) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            setTextColor(
                Color.parseColor(
                    if (busyNow) "#0B0F17"
                    else if (classicModal) "#081018"
                    else "#E0F7FA"
                )
            )
            setPadding(
                K2049ClassicPalette.dp(context, 12),
                K2049ClassicPalette.dp(context, 10),
                K2049ClassicPalette.dp(context, 12),
                K2049ClassicPalette.dp(context, 10)
            )
            background = if (busyNow) {
                K2049ClassicPalette.roundedShape(context, K2049ClassicPalette.ACCENT_AMBER_BRIGHT, radiusDp = 12f)
            } else if (classicModal) {
                K2049ClassicPalette.roundedShape(context, K2049ClassicPalette.ACCENT_CYAN, radiusDp = 12f)
            } else {
                K2049HudPalette.frame(
                    context,
                    fillTopHex = "#0E3347",
                    fillBottomHex = "#081F2D",
                    strokeHex = "#00DCEB",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#7DD3FC",
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.6f
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                startVoiceSampleRecordingInternal()
            }
        }
        btnRow.addView(recordBtn)

        if ((samplesCount > 0 || hasSavedProfile) && !busyNow) {
            val resetVoiceBtn = TextView(context).apply {
                text = if (confirmClearVoiceArmed) "POTWIERDŹ" else "USUŃ"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                setTextColor(Color.parseColor(if (confirmClearVoiceArmed) "#FCA5A5" else K2049ClassicPalette.TEXT_SECONDARY))
                setPadding(
                    K2049ClassicPalette.dp(context, 12),
                    K2049ClassicPalette.dp(context, 10),
                    K2049ClassicPalette.dp(context, 12),
                    K2049ClassicPalette.dp(context, 10)
                )
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = if (confirmClearVoiceArmed) "#3B1016" else "#0C1420",
                    strokeHex = if (confirmClearVoiceArmed) "#EF4444" else K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 12f
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = K2049ClassicPalette.dp(context, 8)
                }
                setOnClickListener {
                    if (!confirmClearVoiceArmed) {
                        confirmClearVoiceArmed = true
                        rebuildModalContent(currentTheme)
                    } else {
                        confirmClearVoiceArmed = false
                        voiceCalibrationStatusMsg = "Profil głosu oraz próbki zostały wyczyszczone."
                        JoiVoiceIdManager.clearProfile(context)
                        K2049JoiSettingsBridge.clearVoiceProfileHandler?.invoke(context)
                        rebuildModalContent(currentTheme)
                    }
                }
            }
            btnRow.addView(resetVoiceBtn)
        }

        box.addView(btnRow)
        return box
    }

    private fun buildJoiLearningAndLogsPanel(classicModal: Boolean): View {
        val learningEnabled = K2049ThemePrefs.isJoiLearningModeEnabled(context)
        val loggingEnabled = JoiLearningLogger.isEnabled(context)
        val learnedCount = K2049JoiSettingsBridge.getLearnedRulesCount(context)
        val logsCount = JoiLearningLogger.getCount(context)

        val box = buildPanelBox(classicModal, highlightedAmber = learningEnabled)

        // 1) Przełącznik Trybu Nauki (szuflada korekty + douczanie VoiceID)
        val toggleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                val next = !learningEnabled
                K2049ThemePrefs.setJoiLearningModeEnabled(context, next)
                K2049JoiSettingsBridge.onLearningModeToggled?.invoke(context, next)
                rebuildModalContent(currentTheme)
            }
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = K2049ClassicPalette.dp(context, 10)
            }
        }

        val titleTv = TextView(context).apply {
            text = "Tryb Nauki Joi (ocena komend i notatki)"
            setTextColor(Color.parseColor(if (learningEnabled) "#FFB74D" else K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
        }

        val descTv = TextView(context).apply {
            text = "Po każdej wypowiedzi w szufladzie Joi możesz kliknąć „✓ Dobrze” lub dopisać co powinno się wydarzyć („✕ Źle — popraw Joi”). Każda uwaga trafia też prosto do logów diagnostycznych."
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(K2049ClassicPalette.dpF(context, 1.5f), 1.04f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(context, 3)
            }
        }
        textCol.addView(titleTv)
        textCol.addView(descTv)

        toggleRow.addView(textCol)
        toggleRow.addView(buildTogglePillBadge(enabled = learningEnabled, classicModal = classicModal))
        box.addView(toggleRow)

        val rulesRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(context, 9)
            }
        }

        val statsTv = TextView(context).apply {
            text = "Wyuczone korekty komend: $learnedCount"
            setTextColor(Color.parseColor(if (learnedCount > 0) K2049ClassicPalette.ACCENT_CYAN else K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        rulesRow.addView(statsTv)

        if (learnedCount > 0) {
            val clearRulesBtn = TextView(context).apply {
                text = if (confirmClearLearnedArmed) "POTWIERDŹ USUNIĘCIE" else "WYCZYŚĆ KOREKTY"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                setTextColor(Color.parseColor(if (confirmClearLearnedArmed) "#FCA5A5" else K2049ClassicPalette.TEXT_SECONDARY))
                setPadding(
                    K2049ClassicPalette.dp(context, 10),
                    K2049ClassicPalette.dp(context, 6),
                    K2049ClassicPalette.dp(context, 10),
                    K2049ClassicPalette.dp(context, 6)
                )
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = if (confirmClearLearnedArmed) "#3B1016" else "#0B1320",
                    strokeHex = if (confirmClearLearnedArmed) "#EF4444" else K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 10f
                )
                setOnClickListener {
                    if (!confirmClearLearnedArmed) {
                        confirmClearLearnedArmed = true
                        rebuildModalContent(currentTheme)
                    } else {
                        confirmClearLearnedArmed = false
                        JoiLearningStore.clearAllRules(context)
                        K2049JoiSettingsBridge.clearLearnedRulesHandler?.invoke(context)
                        rebuildModalContent(currentTheme)
                    }
                }
            }
            rulesRow.addView(clearRulesBtn)
        }
        box.addView(rulesRow)

        // Separator przed sekcją logów diagnostycznych STT/NLU
        box.addView(
            View(context).apply {
                setBackgroundColor(Color.parseColor("#1A2B3E"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    K2049ClassicPalette.dp(context, 1)
                ).apply {
                    topMargin = K2049ClassicPalette.dp(context, 11)
                    bottomMargin = K2049ClassicPalette.dp(context, 10)
                }
            }
        )

        // 2) Przełącznik nagrywania logów sesji głosowych + licznik
        val logToggleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                JoiLearningLogger.setEnabled(context, !loggingEnabled)
                rebuildModalContent(currentTheme)
            }
        }
        val logTitleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = K2049ClassicPalette.dp(context, 8)
            }
        }
        logTitleCol.addView(
            TextView(context).apply {
                text = "Logi sesji głosowych dla AI ($logsCount wpisów)"
                setTextColor(Color.parseColor(if (logsCount > 0) "#4ADE80" else K2049ClassicPalette.TEXT_PRIMARY))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
            }
        )
        logTitleCol.addView(
            TextView(context).apply {
                text = "Zapisuje warianty Google STT, trasę audio, dopasowaną intencję NLU, odpowiedź Joi oraz Twoje uwagi."
                setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = K2049ClassicPalette.dp(context, 2)
                }
            }
        )
        logToggleRow.addView(logTitleCol)
        logToggleRow.addView(buildTogglePillBadge(enabled = loggingEnabled, classicModal = classicModal))
        box.addView(logToggleRow)

        // Przycisk główny: Kopiuj logi dla AI
        val copyAiBtn = TextView(context).apply {
            text = "📋 KOPIUJ LOGI DLA AI ($logsCount)"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(if (classicModal) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            setTextColor(Color.parseColor(if (classicModal) "#081018" else "#E0F7FA"))
            setPadding(
                K2049ClassicPalette.dp(context, 12),
                K2049ClassicPalette.dp(context, 9),
                K2049ClassicPalette.dp(context, 12),
                K2049ClassicPalette.dp(context, 9)
            )
            background = if (classicModal) {
                K2049ClassicPalette.roundedShape(context, K2049ClassicPalette.ACCENT_CYAN, radiusDp = 11f)
            } else {
                K2049HudPalette.frame(
                    context,
                    fillTopHex = "#0E3347",
                    fillBottomHex = "#081F2D",
                    strokeHex = "#00DCEB",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#7DD3FC",
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.55f
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(context, 10)
            }
            setOnClickListener {
                val ok = JoiLearningLogger.copyLogsForAiToClipboard(context)
                val msg = if (ok) {
                    "✓ Skopiowano raport logów dla AI ($logsCount sesji) — możesz wkleić na czat!"
                } else {
                    "Nie udało się skopiować logów do schowka."
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }
        box.addView(copyAiBtn)

        // Wiersz udostępniania pliku (.txt / .json) oraz czyszczenia logów
        val shareClearRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(context, 7)
            }
        }

        val shareTxtBtn = TextView(context).apply {
            text = "📤 PLIK .TXT"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setTextColor(Color.parseColor("#FFB74D"))
            setPadding(
                K2049ClassicPalette.dp(context, 8),
                K2049ClassicPalette.dp(context, 8),
                K2049ClassicPalette.dp(context, 8),
                K2049ClassicPalette.dp(context, 8)
            )
            background = K2049ClassicPalette.roundedShape(
                context,
                fillHex = "#241709",
                strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                strokeWidthDp = 1f,
                radiusDp = 10f
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = K2049ClassicPalette.dp(context, 6)
            }
            setOnClickListener {
                JoiLearningLogger.shareLogsFile(context, asJson = false)
            }
        }

        val shareJsonBtn = TextView(context).apply {
            text = "📤 PLIK .JSON"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setTextColor(Color.parseColor("#7DD3FC"))
            setPadding(
                K2049ClassicPalette.dp(context, 8),
                K2049ClassicPalette.dp(context, 8),
                K2049ClassicPalette.dp(context, 8),
                K2049ClassicPalette.dp(context, 8)
            )
            background = K2049ClassicPalette.roundedShape(
                context,
                fillHex = "#0B1B2B",
                strokeHex = "#1E5273",
                strokeWidthDp = 1f,
                radiusDp = 10f
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (logsCount > 0) rightMargin = K2049ClassicPalette.dp(context, 6)
            }
            setOnClickListener {
                JoiLearningLogger.shareLogsFile(context, asJson = true)
            }
        }

        shareClearRow.addView(shareTxtBtn)
        shareClearRow.addView(shareJsonBtn)

        if (logsCount > 0) {
            val clearLogsBtn = TextView(context).apply {
                text = if (confirmClearLogsArmed) "POTWIERDŹ" else "WYCZYŚĆ LOGI"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                setTextColor(Color.parseColor(if (confirmClearLogsArmed) "#FCA5A5" else K2049ClassicPalette.TEXT_SECONDARY))
                setPadding(
                    K2049ClassicPalette.dp(context, 10),
                    K2049ClassicPalette.dp(context, 8),
                    K2049ClassicPalette.dp(context, 10),
                    K2049ClassicPalette.dp(context, 8)
                )
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = if (confirmClearLogsArmed) "#3B1016" else "#0C1420",
                    strokeHex = if (confirmClearLogsArmed) "#EF4444" else K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 10f
                )
                setOnClickListener {
                    if (!confirmClearLogsArmed) {
                        confirmClearLogsArmed = true
                        rebuildModalContent(currentTheme)
                    } else {
                        confirmClearLogsArmed = false
                        JoiLearningLogger.clearLogs(context)
                        Toast.makeText(context, "Wyczyszczono logi sesji Joi.", Toast.LENGTH_SHORT).show()
                        rebuildModalContent(currentTheme)
                    }
                }
            }
            shareClearRow.addView(clearLogsBtn)
        }

        box.addView(shareClearRow)
        return box
    }

    private fun buildPodcastAndOfflinePanel(classicModal: Boolean): View {
        val autoNext = K2049ThemePrefs.isAutoPlayNextEpisodeEnabled(context)
        val offlineEntries = MajsterOfflineStore.getAllEntries(context)
        val offlineBytes = MajsterOfflineStore.getTotalStorageBytes(context)

        val box = buildPanelBox(classicModal, highlightedAmber = false)

        val autoRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                K2049ThemePrefs.setAutoPlayNextEpisodeEnabled(context, !autoNext)
                rebuildModalContent(currentTheme)
            }
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = K2049ClassicPalette.dp(context, 10)
            }
        }
        val titleTv = TextView(context).apply {
            text = "Auto-odtwarzanie kolejnego odcinka"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val subTv = TextView(context).apply {
            text = "Po zakończeniu odcinka oznacza go jako „Ukończono ✓” i włącza następny chronologicznie (lub kolejny z listy Offline bez internetu)."
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(K2049ClassicPalette.dpF(context, 1.5f), 1.04f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(context, 3)
            }
        }
        textCol.addView(titleTv)
        textCol.addView(subTv)
        autoRow.addView(textCol)
        autoRow.addView(buildTogglePillBadge(enabled = autoNext, classicModal = classicModal))
        box.addView(autoRow)

        val divider = View(context).apply {
            setBackgroundColor(Color.parseColor("#1A2B3E"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                K2049ClassicPalette.dp(context, 1)
            ).apply {
                topMargin = K2049ClassicPalette.dp(context, 11)
                bottomMargin = K2049ClassicPalette.dp(context, 10)
            }
        }
        box.addView(divider)

        val offlineRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val offlineInfoTv = TextView(context).apply {
            text = "Pobrane Offline: ${offlineEntries.size} odc. (${MajsterOfflineStore.formatSizeMb(offlineBytes)})"
            setTextColor(Color.parseColor(if (offlineEntries.isNotEmpty()) "#38BDF8" else K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        offlineRow.addView(offlineInfoTv)

        if (offlineEntries.isNotEmpty()) {
            val clearOfflineBtn = TextView(context).apply {
                text = if (confirmClearOfflineArmed) "POTWIERDŹ USUNIĘCIE" else "WYCZYŚĆ OFFLINE"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                setTextColor(Color.parseColor(if (confirmClearOfflineArmed) "#FCA5A5" else "#CBD5E1"))
                setPadding(
                    K2049ClassicPalette.dp(context, 10),
                    K2049ClassicPalette.dp(context, 6),
                    K2049ClassicPalette.dp(context, 10),
                    K2049ClassicPalette.dp(context, 6)
                )
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = if (confirmClearOfflineArmed) "#3B1016" else "#0C1624",
                    strokeHex = if (confirmClearOfflineArmed) "#EF4444" else K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 10f
                )
                setOnClickListener {
                    if (!confirmClearOfflineArmed) {
                        confirmClearOfflineArmed = true
                        rebuildModalContent(currentTheme)
                    } else {
                        confirmClearOfflineArmed = false
                        MajsterOfflineStore.clearAllDownloads(context)
                        rebuildModalContent(currentTheme)
                    }
                }
            }
            offlineRow.addView(clearOfflineBtn)
        }

        box.addView(offlineRow)
        return box
    }

    private fun buildTogglePillBadge(enabled: Boolean, classicModal: Boolean): TextView =
        TextView(context).apply {
            text = if (enabled) "● WŁ." else "○ WYŁ."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            letterSpacing = 0.05f
            setTextColor(
                Color.parseColor(
                    when {
                        enabled && classicModal -> "#0B0F17"
                        enabled -> "#FFB74D"
                        else -> K2049ClassicPalette.TEXT_SECONDARY
                    }
                )
            )
            setPadding(
                K2049ClassicPalette.dp(context, 11),
                K2049ClassicPalette.dp(context, 6),
                K2049ClassicPalette.dp(context, 11),
                K2049ClassicPalette.dp(context, 6)
            )
            background = if (enabled) {
                if (classicModal) {
                    K2049ClassicPalette.roundedShape(context, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 14f)
                } else {
                    K2049ClassicPalette.roundedShape(context, "#281908", "#FFA726", 1.2f, 12f)
                }
            } else {
                K2049ClassicPalette.roundedShape(context, "#0B121D", K2049ClassicPalette.BORDER_SUBTLE, 1f, 12f)
            }
        }

    private fun buildGuardSensitivityPanel(classicModal: Boolean): View {
        val currentLevel = RadioCommander.getGuardSensitivity(context).coerceIn(1, 5)
        val guardRunning = VoiceGuardService.guardEnabled

        val levelTitle = when (currentLevel) {
            1 -> "Poziom 1/5 • Bardzo niska"
            2 -> "Poziom 2/5 • Niska"
            3 -> "Poziom 3/5 • Standardowa"
            4 -> "Poziom 4/5 • Wysoka"
            else -> "Poziom 5/5 • Maksymalna"
        }

        val levelDescription = when (currentLevel) {
            1 -> "Remont, warsztat i głośne auto: najwyższa odporność na hałas, stuknięcia i muzykę. Wymaga wyraźnego zawołania „Joi”."
            2 -> "Trasa i telewizor w tle: podwyższony próg odcięcia szumów otoczenia oraz rozmów z TV."
            3 -> "Zbalansowana (domyślna): uniwersalna czułość do codziennego słuchania z filtrem Twojego głosu."
            4 -> "Dom i biuro: szybkie wyłapywanie spokojnego głosu z większej odległości."
            else -> "Cichy pokój i noc: maksymalne wzmocnienie detekcji — reaguje nawet na ciche hasło „Joi”."
        }

        val box = buildPanelBox(classicModal, highlightedAmber = false)

        val topStatusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val activeTitleTv = TextView(context).apply {
            text = levelTitle
            setTextColor(Color.parseColor("#FFB74D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val guardBadgeTv = TextView(context).apply {
            text = if (guardRunning) "● TŁO AKTYWNE" else "○ TŁO WYŁ."
            setTextColor(
                Color.parseColor(
                    if (guardRunning) K2049ClassicPalette.ACCENT_CYAN else K2049ClassicPalette.TEXT_SECONDARY
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            letterSpacing = 0.05f
        }

        topStatusRow.addView(activeTitleTv)
        topStatusRow.addView(guardBadgeTv)
        box.addView(topStatusRow)

        val descTv = TextView(context).apply {
            text = levelDescription
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(K2049ClassicPalette.dpF(context, 1.5f), 1.04f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(context, 4)
                bottomMargin = K2049ClassicPalette.dp(context, 12)
            }
        }
        box.addView(descTv)

        val stepsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        for (lvl in 1..5) {
            val isExactSelected = (lvl == currentLevel)
            val isFilledBar = (lvl <= currentLevel)
            val shortTag = when (lvl) {
                1 -> "1\nAUTO"
                2 -> "2\nNISKA"
                3 -> "3\nSTD"
                4 -> "4\nWYS"
                else -> "5\nMAX"
            }

            val stepBtn = TextView(context).apply {
                text = shortTag
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.create(if (classicModal) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
                setPadding(
                    K2049ClassicPalette.dp(context, 4),
                    K2049ClassicPalette.dp(context, 9),
                    K2049ClassicPalette.dp(context, 4),
                    K2049ClassicPalette.dp(context, 9)
                )

                setTextColor(
                    Color.parseColor(
                        when {
                            isExactSelected -> "#FFB74D"
                            isFilledBar -> "#E0F7FA"
                            else -> K2049ClassicPalette.TEXT_SECONDARY
                        }
                    )
                )

                background = if (classicModal) {
                    when {
                        isExactSelected -> K2049ClassicPalette.roundedShape(
                            context,
                            fillHex = "#261909",
                            strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                            strokeWidthDp = 1.5f,
                            radiusDp = 11f
                        )
                        isFilledBar -> K2049ClassicPalette.roundedShape(
                            context,
                            fillHex = "#10293B",
                            strokeHex = "#1E5273",
                            strokeWidthDp = 1f,
                            radiusDp = 11f
                        )
                        else -> K2049ClassicPalette.roundedShape(
                            context,
                            fillHex = "#0B111B",
                            strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                            strokeWidthDp = 1f,
                            radiusDp = 11f
                        )
                    }
                } else {
                    when {
                        isExactSelected -> K2049HudPalette.frame(
                            context,
                            fillTopHex = "#281908",
                            fillBottomHex = "#140D06",
                            strokeHex = "#FFA726",
                            glowHex = K2049HudPalette.ACCENT_AMBER,
                            bracketHex = "#FFD54F",
                            cutDp = 6f,
                            insetDp = 1.5f,
                            glowStrength = 0.85f
                        )
                        isFilledBar -> K2049HudPalette.frame(
                            context,
                            fillTopHex = "#0E2D40",
                            fillBottomHex = "#091C2B",
                            strokeHex = "#00DCEB",
                            glowHex = K2049HudPalette.ACCENT_CYAN,
                            bracketHex = "#7DD3FC",
                            cutDp = 6f,
                            insetDp = 1.5f,
                            glowStrength = 0.45f
                        )
                        else -> K2049HudPalette.frame(
                            context,
                            fillTopHex = "#08111C",
                            fillBottomHex = "#060C14",
                            strokeHex = "#18364E",
                            glowHex = K2049HudPalette.ACCENT_CYAN,
                            bracketHex = "#1E4D6E",
                            cutDp = 6f,
                            insetDp = 1.5f,
                            glowStrength = 0.1f
                        )
                    }
                }

                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (lvl > 1) leftMargin = K2049ClassicPalette.dp(context, 4)
                    if (lvl < 5) rightMargin = K2049ClassicPalette.dp(context, 4)
                }

                setOnClickListener {
                    RadioCommander.setGuardSensitivity(context, lvl)
                    rebuildModalContent(currentTheme)
                }
            }
            stepsRow.addView(stepBtn)
        }

        box.addView(stepsRow)
        return box
    }

    private fun buildThemeOptionRow(
        title: String,
        subtitle: String,
        selected: Boolean,
        classicModal: Boolean,
        onClick: () -> Unit
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val p = K2049ClassicPalette.dp(context, 13)
            setPadding(p, p, p, p)
            background = if (classicModal) {
                if (selected) {
                    K2049ClassicPalette.roundedShape(
                        context,
                        fillHex = "#182232",
                        strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                        strokeWidthDp = 1.5f,
                        radiusDp = 14f
                    )
                } else {
                    K2049ClassicPalette.roundedShape(
                        context,
                        fillHex = K2049ClassicPalette.BG_CARD,
                        strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                        strokeWidthDp = 1f,
                        radiusDp = 14f
                    )
                }
            } else {
                if (selected) {
                    K2049HudPalette.frame(
                        context,
                        fillTopHex = "#241708",
                        fillBottomHex = "#120D07",
                        strokeHex = "#FFA726",
                        glowHex = K2049HudPalette.ACCENT_AMBER,
                        bracketHex = "#FFD54F",
                        cutDp = 9f,
                        insetDp = 2.5f,
                        glowStrength = 0.85f
                    )
                } else {
                    K2049HudPalette.frame(
                        context,
                        fillTopHex = "#0B1624",
                        fillBottomHex = "#08101B",
                        strokeHex = "#1B425E",
                        glowHex = K2049HudPalette.ACCENT_CYAN,
                        bracketHex = "#2989A8",
                        cutDp = 9f,
                        insetDp = 2.5f,
                        glowStrength = 0.25f
                    )
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = K2049ClassicPalette.dp(context, 10)
            }
            setOnClickListener { onClick() }
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = K2049ClassicPalette.dp(context, 10)
            }
        }

        val titleTv = TextView(context).apply {
            text = title
            setTextColor(
                Color.parseColor(
                    if (selected) "#FFB74D" else K2049ClassicPalette.TEXT_PRIMARY
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val subTv = TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(K2049ClassicPalette.dpF(context, 1.5f), 1.04f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = K2049ClassicPalette.dp(context, 3)
            }
        }
        textCol.addView(titleTv)
        textCol.addView(subTv)
        row.addView(textCol)

        val statusTv = TextView(context).apply {
            text = if (selected) "● AKTYWNY" else "WYBIERZ"
            setTextColor(
                Color.parseColor(
                    if (selected) "#FFB74D" else "#7DD3FC"
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            letterSpacing = 0.05f
        }
        row.addView(statusTv)

        return row
    }
}

class K2049HexPlayButtonView(
    context: Context,
    private val classicStyle: Boolean = false
) : View(context) {
    private val density = resources.displayMetrics.density
    private val hexPath = Path()
    private val innerHexPath = Path()
    private val iconPath = Path()

    private val classicCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FF9800")
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 6f * density
        color = Color.parseColor("#38FF9800")
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#2B1A08")
    }
    private val outerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 1.9f * density
        color = Color.parseColor("#FFB74D")
    }
    private val innerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 1.0f * density
        color = Color.parseColor("#88FFA726")
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (classicStyle) Color.parseColor("#0B0F17") else Color.parseColor("#FFB74D")
    }

    private var isPlaying: Boolean = false

    fun setPlayingState(playing: Boolean) {
        if (isPlaying != playing) {
            isPlaying = playing
            postInvalidateOnAnimation()
        }
    }

    private fun buildHexagon(target: Path, cx: Float, cy: Float, radius: Float) {
        target.reset()
        for (i in 0 until 6) {
            val angleRad = Math.toRadians((60.0 * i) - 90.0)
            val px = cx + (radius * cos(angleRad)).toFloat()
            val py = cy + (radius * sin(angleRad)).toFloat()
            if (i == 0) target.moveTo(px, py) else target.lineTo(px, py)
        }
        target.close()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!classicStyle) {
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = min(w, h) * 0.43f
            buildHexagon(hexPath, cx, cy, r)
            buildHexagon(innerHexPath, cx, cy, r * 0.82f)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val minDim = min(width, height).toFloat()
        if (minDim <= 4f) return

        if (classicStyle) {
            canvas.drawCircle(cx, cy, minDim * 0.46f, classicCirclePaint)
        } else {
            canvas.drawPath(hexPath, haloPaint)
            canvas.drawPath(hexPath, fillPaint)
            canvas.drawPath(hexPath, outerStrokePaint)
            canvas.drawPath(innerHexPath, innerStrokePaint)
        }

        iconPath.reset()
        if (isPlaying) {
            val barW = minDim * 0.085f
            val barH = minDim * 0.28f
            val gap = minDim * 0.06f
            iconPath.addRect(cx - gap - barW, cy - barH * 0.5f, cx - gap, cy + barH * 0.5f, Path.Direction.CW)
            iconPath.addRect(cx + gap, cy - barH * 0.5f, cx + gap + barW, cy + barH * 0.5f, Path.Direction.CW)
        } else {
            val triR = minDim * 0.17f
            val shiftX = minDim * 0.025f
            iconPath.moveTo(cx - triR * 0.65f + shiftX, cy - triR * 0.88f)
            iconPath.lineTo(cx + triR + shiftX, cy)
            iconPath.lineTo(cx - triR * 0.65f + shiftX, cy + triR * 0.88f)
            iconPath.close()
        }
        canvas.drawPath(iconPath, iconPaint)
    }
}

class K2049EpisodePlayButtonView(
    context: Context,
    private val classicStyle: Boolean = false
) : View(context) {
    private val density = resources.displayMetrics.density
    private val iconPath = Path()
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var isPlayingNow: Boolean = false
    private var isSelectedEp: Boolean = false

    init {
        applyPalette()
    }

    fun setPlayingEpisodeState(playing: Boolean, currentEp: Boolean) {
        if (isPlayingNow != playing || isSelectedEp != currentEp) {
            isPlayingNow = playing
            isSelectedEp = currentEp
            applyPalette()
            postInvalidateOnAnimation()
        }
    }

    private fun applyPalette() {
        if (classicStyle) {
            haloPaint.color = Color.TRANSPARENT
            fillPaint.color = if (isSelectedEp) Color.parseColor("#FFA726") else Color.parseColor("#FFFFFF")
            ringPaint.color = Color.TRANSPARENT
            iconPaint.color = Color.parseColor("#0B0F17")
            return
        }
        if (isSelectedEp) {
            haloPaint.color = Color.parseColor("#36FF9800")
            fillPaint.color = Color.parseColor("#2A1908")
            ringPaint.color = Color.parseColor("#FFB74D")
            iconPaint.color = Color.parseColor("#FFB74D")
        } else {
            haloPaint.color = Color.parseColor("#2800DCEB")
            fillPaint.color = Color.parseColor("#0D2638")
            ringPaint.color = Color.parseColor("#38BDF8")
            iconPaint.color = Color.parseColor("#7DD3FC")
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val minDim = min(width, height).toFloat()
        if (minDim <= 4f) return

        if (classicStyle) {
            canvas.drawCircle(cx, cy, minDim * 0.46f, fillPaint)
        } else {
            val r = minDim * 0.42f
            canvas.drawCircle(cx, cy, r, haloPaint)
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)
        }

        iconPath.reset()
        if (isPlayingNow) {
            val barW = minDim * 0.085f
            val barH = minDim * 0.28f
            val gap = minDim * 0.055f
            iconPath.addRect(cx - gap - barW, cy - barH * 0.5f, cx - gap, cy + barH * 0.5f, Path.Direction.CW)
            iconPath.addRect(cx + gap, cy - barH * 0.5f, cx + gap + barW, cy + barH * 0.5f, Path.Direction.CW)
        } else {
            val triR = minDim * 0.165f
            val shiftX = minDim * 0.025f
            iconPath.moveTo(cx - triR * 0.65f + shiftX, cy - triR * 0.88f)
            iconPath.lineTo(cx + triR + shiftX, cy)
            iconPath.lineTo(cx - triR * 0.65f + shiftX, cy + triR * 0.88f)
            iconPath.close()
        }
        canvas.drawPath(iconPath, iconPaint)
    }
}

class K2049ChevronCollapseView(
    context: Context,
    private val classicStyle: Boolean = false
) : View(context) {
    private val density = resources.displayMetrics.density
    private val chevronPath = Path()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 5f * density
        color = Color.parseColor("#3400DCEB")
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.2f * density
        color = if (classicStyle) Color.parseColor("#F8FAFC") else Color.parseColor("#38BDF8")
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val spanX = min(width, height) * 0.26f
        val spanY = min(width, height) * 0.14f

        chevronPath.reset()
        if (classicStyle) {
            chevronPath.moveTo(cx - spanX, cy - spanY * 0.5f)
            chevronPath.lineTo(cx, cy + spanY * 0.7f)
            chevronPath.lineTo(cx + spanX, cy - spanY * 0.5f)
            canvas.drawPath(chevronPath, linePaint)
        } else {
            chevronPath.moveTo(cx - spanX, cy - spanY * 1.15f)
            chevronPath.lineTo(cx, cy + spanY * 0.05f)
            chevronPath.lineTo(cx + spanX, cy - spanY * 1.15f)

            chevronPath.moveTo(cx - spanX * 0.72f, cy + spanY * 0.15f)
            chevronPath.lineTo(cx, cy + spanY * 1.15f)
            chevronPath.lineTo(cx + spanX * 0.72f, cy + spanY * 0.15f)

            canvas.drawPath(chevronPath, glowPaint)
            canvas.drawPath(chevronPath, linePaint)
        }
    }
}

class K2049FullMasterPlayView(
    context: Context,
    private val classicStyle: Boolean = false
) : View(context) {
    private val density = resources.displayMetrics.density
    private val iconPath = Path()
    private val lugRect = RectF()

    private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f * density
        color = Color.parseColor("#32FFB74D")
    }
    private val darkRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#3B2B1A")
    }
    private val goldRimStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        color = Color.parseColor("#B8894A")
    }
    private val lugPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        strokeWidth = 3.2f * density
        color = Color.parseColor("#D49B54")
    }
    private val whiteDiscPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F8FAFC")
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (classicStyle) Color.parseColor("#080C12") else Color.parseColor("#4A3219")
    }

    private var isPlaying: Boolean = false

    fun setPlayingState(playing: Boolean) {
        if (isPlaying != playing) {
            isPlaying = playing
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val minDim = min(width, height).toFloat()
        if (minDim <= 6f) return

        if (classicStyle) {
            canvas.drawCircle(cx, cy, minDim * 0.47f, whiteDiscPaint)
        } else {
            val rRim = minDim * 0.44f
            val rWhite = minDim * 0.365f
            val rLug = minDim * 0.455f

            canvas.drawCircle(cx, cy, rRim, outerHaloPaint)
            canvas.drawCircle(cx, cy, rRim, darkRimPaint)
            canvas.drawCircle(cx, cy, rRim, goldRimStrokePaint)

            lugRect.set(cx - rLug, cy - rLug, cx + rLug, cy + rLug)
            canvas.drawArc(lugRect, -55f, 20f, false, lugPaint)
            canvas.drawArc(lugRect, 35f, 20f, false, lugPaint)
            canvas.drawArc(lugRect, 125f, 20f, false, lugPaint)
            canvas.drawArc(lugRect, 215f, 20f, false, lugPaint)

            canvas.drawCircle(cx, cy, rWhite, whiteDiscPaint)
        }

        iconPath.reset()
        if (isPlaying) {
            val barW = minDim * 0.075f
            val barH = minDim * 0.24f
            val gap = minDim * 0.048f
            iconPath.addRoundRect(
                RectF(cx - gap - barW, cy - barH * 0.5f, cx - gap, cy + barH * 0.5f),
                2f * density,
                2f * density,
                Path.Direction.CW
            )
            iconPath.addRoundRect(
                RectF(cx + gap, cy - barH * 0.5f, cx + gap + barW, cy + barH * 0.5f),
                2f * density,
                2f * density,
                Path.Direction.CW
            )
        } else {
            val triR = minDim * 0.145f
            val shiftX = minDim * 0.022f
            iconPath.moveTo(cx - triR * 0.65f + shiftX, cy - triR * 0.88f)
            iconPath.lineTo(cx + triR + shiftX, cy)
            iconPath.lineTo(cx - triR * 0.65f + shiftX, cy + triR * 0.88f)
            iconPath.close()
        }
        canvas.drawPath(iconPath, iconPaint)
    }
}

class K2049TransportStepView(
    context: Context,
    private val isNext: Boolean,
    private val classicStyle: Boolean = false
) : View(context) {
    private val density = resources.displayMetrics.density
    private val shapePath = Path()

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#3200DCEB")
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (classicStyle) Color.parseColor("#F8FAFC") else Color.parseColor("#7DD3FC")
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15.5f, resources.displayMetrics)
    }

    private var podcastMode: Boolean = false

    fun setPodcastMode(podcast: Boolean) {
        if (podcastMode != podcast) {
            podcastMode = podcast
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val minDim = min(width, height).toFloat()
        if (minDim <= 4f) return

        if (podcastMode) {
            val label = if (isNext) "30 ↻" else "↺ 15"
            val textY = cy - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(label, cx, textY, textPaint)
            return
        }

        val h = minDim * 0.34f
        val w = minDim * 0.32f
        val barW = (2.8f * density).coerceAtLeast(2f)

        shapePath.reset()
        if (isNext) {
            shapePath.moveTo(cx - w * 0.55f, cy - h * 0.5f)
            shapePath.lineTo(cx + w * 0.28f, cy)
            shapePath.lineTo(cx - w * 0.55f, cy + h * 0.5f)
            shapePath.close()
            shapePath.addRect(
                cx + w * 0.34f,
                cy - h * 0.5f,
                cx + w * 0.34f + barW,
                cy + h * 0.5f,
                Path.Direction.CW
            )
        } else {
            shapePath.addRect(
                cx - w * 0.34f - barW,
                cy - h * 0.5f,
                cx - w * 0.34f,
                cy + h * 0.5f,
                Path.Direction.CW
            )
            shapePath.moveTo(cx + w * 0.55f, cy - h * 0.5f)
            shapePath.lineTo(cx - w * 0.28f, cy)
            shapePath.lineTo(cx + w * 0.55f, cy + h * 0.5f)
            shapePath.close()
        }

        if (!classicStyle) {
            canvas.save()
            canvas.scale(1.16f, 1.16f, cx, cy)
            canvas.drawPath(shapePath, glowPaint)
            canvas.restore()
        }
        canvas.drawPath(shapePath, iconFillPaint)
    }
}

class K2049SleepHudButtonView(
    context: Context,
    private val classicStyle: Boolean = false
) : View(context) {
    private val density = resources.displayMetrics.density
    private var remainingMins: Long = 0L

    private val idleHudBg = K2049HudPalette.frame(
        context,
        fillTopHex = "#0B1726",
        fillBottomHex = "#07101B",
        strokeHex = "#1E5273",
        glowHex = K2049HudPalette.ACCENT_CYAN,
        bracketHex = "#38BDF8",
        cutDp = 8f,
        insetDp = 2f,
        glowStrength = 0.4f
    )
    private val activeHudBg = K2049HudPalette.frame(
        context,
        fillTopHex = "#261708",
        fillBottomHex = "#140C05",
        strokeHex = "#FFA726",
        glowHex = K2049HudPalette.ACCENT_AMBER,
        bracketHex = "#FFD54F",
        cutDp = 8f,
        insetDp = 2f,
        glowStrength = 0.8f
    )
    private val idleClassicBg = K2049ClassicPalette.roundedShape(
        context,
        fillHex = "#0E1726",
        strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
        strokeWidthDp = 1f,
        radiusDp = 18f
    )
    private val activeClassicBg = K2049ClassicPalette.roundedShape(
        context,
        fillHex = "#241709",
        strokeHex = K2049ClassicPalette.ACCENT_AMBER,
        strokeWidthDp = 1.2f,
        radiusDp = 18f
    )

    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.5f * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
    }

    init {
        syncDrawableState()
    }

    fun setRemainingMinutes(mins: Long) {
        if (remainingMins != mins) {
            remainingMins = mins
            syncDrawableState()
            postInvalidateOnAnimation()
        }
    }

    private fun syncDrawableState() {
        val active = remainingMins > 0L
        background = if (classicStyle) {
            if (active) activeClassicBg else idleClassicBg
        } else {
            if (active) activeHudBg else idleHudBg
        }
        val color = if (active) Color.parseColor("#FFB74D") else Color.parseColor("#CBD5E1")
        val iconColor = if (active) Color.parseColor("#FFB74D") else Color.parseColor("#7DD3FC")
        labelPaint.color = color
        iconPaint.color = iconColor
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 6f || h <= 6f) return

        if (classicStyle) {
            val txt = if (remainingMins > 0L) "⏱ ${remainingMins}m" else "⏱ Sen"
            val cy = h * 0.5f - (labelPaint.descent() + labelPaint.ascent()) * 0.5f
            canvas.drawText(txt, w * 0.5f, cy, labelPaint)
            return
        }

        val cx = w * 0.5f
        val clockCy = h * 0.35f
        val r = min(w, h) * 0.16f

        canvas.drawCircle(cx, clockCy, r, iconPaint)
        canvas.drawLine(cx - r * 0.38f, clockCy - r - 2.2f * density, cx + r * 0.38f, clockCy - r - 2.2f * density, iconPaint)
        canvas.drawLine(cx, clockCy, cx, clockCy - r * 0.55f, iconPaint)
        canvas.drawLine(cx, clockCy, cx + r * 0.45f, clockCy + r * 0.2f, iconPaint)

        val label = if (remainingMins > 0L) "${remainingMins}m" else "Sen"
        val textY = h * 0.76f - (labelPaint.descent() + labelPaint.ascent()) * 0.5f
        canvas.drawText(label, cx, textY, labelPaint)
    }
}

class K2049TabVectorDrawable(
    private val kind: Int,
    private val density: Float
) : Drawable() {

    companion object {
        const val KIND_RADIO = 1
        const val KIND_PODCAST = 2
        const val KIND_SEARCH = 3
        const val KIND_OFFLINE = 4
    }

    private val sizePx = (16f * density).toInt().coerceAtLeast(12)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#7DD3FC")
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.4f * density
        strokeCap = Paint.Cap.ROUND
        color = Color.TRANSPARENT
    }
    private val rectF = RectF()

    fun setTintHex(hex: String, glowing: Boolean) {
        val c = Color.parseColor(hex)
        strokePaint.color = c
        glowPaint.color = if (glowing) Color.argb(70, Color.red(c), Color.green(c), Color.blue(c)) else Color.TRANSPARENT
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val l = b.left.toFloat()
        val t = b.top.toFloat()
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        fun drawWithOptionalGlow(block: (Paint) -> Unit) {
            if (glowPaint.color != Color.TRANSPARENT) block(glowPaint)
            block(strokePaint)
        }

        when (kind) {
            KIND_RADIO -> drawWithOptionalGlow { p ->
                rectF.set(l + w * 0.12f, t + h * 0.34f, l + w * 0.88f, t + h * 0.86f)
                canvas.drawRoundRect(rectF, 2f * density, 2f * density, p)
                canvas.drawLine(l + w * 0.24f, t + h * 0.34f, l + w * 0.72f, t + h * 0.14f, p)
                canvas.drawCircle(l + w * 0.36f, t + h * 0.60f, w * 0.11f, p)
                canvas.drawLine(l + w * 0.58f, t + h * 0.54f, l + w * 0.76f, t + h * 0.54f, p)
                canvas.drawLine(l + w * 0.58f, t + h * 0.68f, l + w * 0.76f, t + h * 0.68f, p)
            }
            KIND_PODCAST -> drawWithOptionalGlow { p ->
                rectF.set(l + w * 0.34f, t + h * 0.12f, l + w * 0.66f, t + h * 0.58f)
                canvas.drawRoundRect(rectF, w * 0.16f, w * 0.16f, p)
                rectF.set(l + w * 0.20f, t + h * 0.26f, l + w * 0.80f, t + h * 0.72f)
                canvas.drawArc(rectF, 0f, 180f, false, p)
                canvas.drawLine(l + w * 0.50f, t + h * 0.72f, l + w * 0.50f, t + h * 0.90f, p)
                canvas.drawLine(l + w * 0.34f, t + h * 0.90f, l + w * 0.66f, t + h * 0.90f, p)
            }
            KIND_SEARCH -> drawWithOptionalGlow { p ->
                canvas.drawCircle(l + w * 0.44f, t + h * 0.44f, w * 0.28f, p)
                canvas.drawLine(l + w * 0.65f, t + h * 0.65f, l + w * 0.88f, t + h * 0.88f, p)
            }
            KIND_OFFLINE -> drawWithOptionalGlow { p ->
                canvas.drawLine(l + w * 0.50f, t + h * 0.14f, l + w * 0.50f, t + h * 0.68f, p)
                canvas.drawLine(l + w * 0.28f, t + h * 0.48f, l + w * 0.50f, t + h * 0.70f, p)
                canvas.drawLine(l + w * 0.72f, t + h * 0.48f, l + w * 0.50f, t + h * 0.70f, p)
                canvas.drawLine(l + w * 0.20f, t + h * 0.86f, l + w * 0.80f, t + h * 0.86f, p)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        strokePaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        strokePaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class K2049JoiLensButtonView(
    context: Context,
    private val classicStyle: Boolean = false
) : View(context) {
    private val arcRect = RectF()

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#3200DCEB")
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (classicStyle) Color.parseColor("#0C1420") else Color.parseColor("#07121E")
    }
    private val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#00DCEB")
    }
    private val classicInnerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FF9800")
    }
    private val subRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#1D4E6E")
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#38BDF8")
    }
    private val amberArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        color = Color.parseColor("#FFA726")
    }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#2A6F94")
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (classicStyle) Color.parseColor("#FF9800") else Color.parseColor("#00DCEB")
    }

    private var pulseLevel: Float = 0f
    private var isActive: Boolean = false

    fun setActiveState(active: Boolean) {
        if (isActive != active) {
            isActive = active
            if (!active) pulseLevel = 0f
            postInvalidateOnAnimation()
        }
    }

    fun setActivityLevel(level: Float, active: Boolean) {
        pulseLevel = level.coerceIn(0f, 1f)
        isActive = active
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val minDim = min(width, height).toFloat()
        if (minDim <= 4f) return

        if (classicStyle) {
            val rOuter = minDim * 0.45f
            canvas.drawCircle(cx, cy, rOuter, bgPaint)

            outerPaint.strokeWidth = minDim * 0.055f
            outerPaint.color = if (isActive) Color.parseColor("#00FFEA") else Color.parseColor("#00DCEB")
            canvas.drawCircle(cx, cy, rOuter, outerPaint)

            val boost = if (isActive) pulseLevel * minDim * 0.05f else 0f
            classicInnerRingPaint.strokeWidth = minDim * 0.05f
            canvas.drawCircle(cx, cy, minDim * 0.27f + boost, classicInnerRingPaint)

            corePaint.color = Color.parseColor("#FF9800")
            canvas.drawCircle(cx, cy, minDim * 0.11f + boost * 0.4f, corePaint)
            return
        }

        val rOuter = minDim * 0.44f
        haloPaint.strokeWidth = minDim * 0.09f
        haloPaint.color = if (isActive) Color.parseColor("#5500F0FF") else Color.parseColor("#2E00DCEB")
        canvas.drawCircle(cx, cy, rOuter, haloPaint)

        canvas.drawCircle(cx, cy, rOuter, bgPaint)

        outerPaint.strokeWidth = minDim * 0.038f
        outerPaint.color = if (isActive) Color.parseColor("#00FFEA") else Color.parseColor("#00DCEB")
        canvas.drawCircle(cx, cy, rOuter, outerPaint)

        val rMid = minDim * 0.34f
        subRingPaint.strokeWidth = minDim * 0.02f
        canvas.drawCircle(cx, cy, rMid, subRingPaint)

        tickPaint.strokeWidth = minDim * 0.02f
        val rTickIn = minDim * 0.365f
        val rTickOut = minDim * 0.415f
        for (i in 0 until 24) {
            val rad = Math.toRadians(i * 15.0)
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            canvas.drawLine(cx + c * rTickIn, cy + s * rTickIn, cx + c * rTickOut, cy + s * rTickOut, tickPaint)
        }

        val boostDeg = if (isActive) pulseLevel * 28f else 0f
        val rArc = minDim * 0.355f
        arcRect.set(cx - rArc, cy - rArc, cx + rArc, cy + rArc)
        amberArcPaint.strokeWidth = minDim * 0.055f
        canvas.drawArc(arcRect, -72f - boostDeg * 0.5f, 68f + boostDeg, false, amberArcPaint)
        canvas.drawArc(arcRect, 48f - boostDeg * 0.3f, 52f + boostDeg * 0.6f, false, amberArcPaint)

        reticlePaint.strokeWidth = minDim * 0.02f
        val crossR = minDim * 0.25f
        val gapR = minDim * 0.07f
        canvas.drawLine(cx - crossR, cy, cx - gapR, cy, reticlePaint)
        canvas.drawLine(cx + gapR, cy, cx + crossR, cy, reticlePaint)
        canvas.drawLine(cx, cy - crossR, cx, cy - gapR, reticlePaint)
        canvas.drawLine(cx, cy + gapR, cx, cy + crossR, reticlePaint)

        corePaint.color = if (isActive) Color.parseColor("#FFB74D") else Color.parseColor("#38BDF8")
        val coreR = minDim * (if (isActive) (0.065f + pulseLevel * 0.045f) else 0.045f)
        canvas.drawCircle(cx, cy, coreR, corePaint)
    }
}

class K2049VoightKampffWaveView(
    context: Context,
    private val classicStyle: Boolean = false
) : View(context) {
    private val wavePath = Path()
    private val bgRect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (classicStyle) Color.parseColor("#070C14") else Color.parseColor("#060D17")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#183954")
        strokeWidth = 1.5f
        style = Paint.Style.STROKE
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (classicStyle) Color.parseColor("#142234") else Color.parseColor("#142B42")
        strokeWidth = 1.5f
    }
    private val glowWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7.5f
        color = Color.parseColor("#3600DCEB")
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = if (classicStyle) 3.5f else 3.2f
        color = Color.parseColor("#00DCEB")
    }

    private var currentAmp: Float = 0.04f
    private var phaseRad: Double = 0.0
    private var isSpeakingMode: Boolean = false

    fun pushLevel(level: Float, speaking: Boolean) {
        currentAmp = (currentAmp * 0.45f + level.coerceIn(0.03f, 1.0f) * 0.55f)
        isSpeakingMode = speaking
        phaseRad += 0.55
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            linePaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                intArrayOf(
                    Color.parseColor("#00DCEB"),
                    Color.parseColor(if (classicStyle) "#FF9800" else "#FFB74D"),
                    Color.parseColor("#00DCEB")
                ),
                null,
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        bgRect.set(1f, 1f, w - 1f, h - 1f)
        val r = h * (if (classicStyle) 0.28f else 0.25f)
        canvas.drawRoundRect(bgRect, r, r, bgPaint)
        if (!classicStyle) {
            canvas.drawRoundRect(bgRect, r, r, borderPaint)
        }

        val midY = h * 0.5f
        canvas.drawLine(0f, midY, w, midY, gridPaint)

        wavePath.reset()
        val steps = 48
        val maxAmpPx = h * 0.40f * currentAmp
        val freq = if (isSpeakingMode) 3.4 else 2.4

        for (i in 0..steps) {
            val t = i.toFloat() / steps.toFloat()
            val x = t * w
            val envelope = sin(t * PI).toFloat()
            val y = midY + (sin(t * PI * 2.0 * freq + phaseRad).toFloat() * maxAmpPx * envelope)
            if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
        }
        if (!classicStyle) {
            canvas.drawPath(wavePath, glowWavePaint)
        }
        canvas.drawPath(wavePath, linePaint)
    }
}
