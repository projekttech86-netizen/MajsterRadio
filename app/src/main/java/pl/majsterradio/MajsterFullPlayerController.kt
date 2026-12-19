package pl.majsterradio

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/**
 * Kontroler pełnoekranowego odtwarzacza MajsterRadio (K-2049):
 * - buduje widok Overlay dla motywu CRT HUD oraz Klasycznego,
 * - prezentuje na żywo dane RDS (Tytuł utworu, Artystę, nazwę stacji, okładkę singla/albumu
 *   oraz historię ostatnio granych utworów),
 * - obsługuje oś czasu (SeekBar), wyłącznik snu (Sleep Timer), wybór jakości / prędkości,
 * - wyświetla kartę ramówki EPG dla radia lub pełny opis i szybkie akcje Offline dla podcastu.
 */
class MajsterFullPlayerController(
    private val context: Context,
    private val uiScope: CoroutineScope,
    private val isClassicThemeProvider: () -> Boolean,
    private val onVisibilityChanged: (Boolean) -> Unit,
    private val onOpenCurrentPodcastSeries: () -> Unit,
    private val onEpisodeOfflineAction: (PodcastPreset, EpisodeItem) -> Unit,
    private val onJoiLensClickedFromFull: () -> Unit,
    private val onFavoriteToggled: () -> Unit,
    private val bindArtwork: (ImageView, String, String, () -> ByteArray) -> Unit
) {

    var isVisible: Boolean = false
        private set

    private var userDraggingSeekBar: Boolean = false
    private var sleepTimerJob: Job? = null
    private var sleepTimerEndRealtimeMs: Long = 0L

    lateinit var overlayView: FrameLayout
        private set

    private var fullBackdropDrawable: K2049FullPlayerBackdropDrawable? = null
    private var fullArtReticleDrawable: K2049FullArtReticleDrawable? = null
    private lateinit var fullHeaderTypeTv: TextView
    private lateinit var fullHeaderStationTv: TextView
    private lateinit var fullJoiLensBtn: K2049JoiLensButtonView
    private lateinit var fullStarBtn: TextView
    private lateinit var fullArtIv: ImageView
    private lateinit var fullTitleTv: TextView
    private lateinit var fullSubtitleTv: TextView
    private lateinit var fullRdsHistoryTv: TextView
    private lateinit var fullPodcastQuickBar: LinearLayout
    private lateinit var fullOpenSeriesBtn: TextView
    private lateinit var fullOfflineToggleBtn: TextView
    private lateinit var fullSeekBar: SeekBar
    private lateinit var fullElapsedTv: TextView
    private lateinit var fullModeBadgeTv: TextView
    private lateinit var fullDurationTv: TextView
    private lateinit var fullQualityOrSpeedBtn: TextView
    private lateinit var fullPrevBtn: K2049TransportStepView
    private lateinit var fullPlayPauseBtn: K2049FullMasterPlayView
    private lateinit var fullNextBtn: K2049TransportStepView
    private lateinit var fullSleepBtn: K2049SleepHudButtonView
    private lateinit var fullDescHeaderTv: TextView
    private lateinit var fullDescBodyTv: TextView

    private fun dp(value: Int): Int = K2049ClassicPalette.dp(context, value)
    private fun dpF(value: Float): Float = K2049ClassicPalette.dpF(context, value)

    fun buildOverlay(): FrameLayout {
        val classic = isClassicThemeProvider()
        val density = context.resources.displayMetrics.density

        val overlay = FrameLayout(context).apply {
            if (classic) {
                fullBackdropDrawable = null
                setBackgroundColor(Color.parseColor(K2049ClassicPalette.BG_MAIN))
            } else {
                val bd = K2049FullPlayerBackdropDrawable(density, classicStyle = false)
                fullBackdropDrawable = bd
                background = bd
            }
            isClickable = true
            isFocusable = true
            visibility = if (isVisible) View.VISIBLE else View.GONE
        }

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(18), dp(12), dp(18), dp(26))
        }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(if (classic) 18 else 14)
            }
        }

        val collapseBtn = K2049ChevronCollapseView(context, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            setOnClickListener { setVisible(false) }
        }

        val headerCenter = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(6)
                rightMargin = dp(6)
            }
            setOnClickListener {
                if (RadioCommander.isPodcastMode) {
                    onOpenCurrentPodcastSeries()
                }
            }
        }

        fullHeaderTypeTv = TextView(context).apply {
            text = "STACJA RADIOWA NA ŻYWO"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.07f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        fullHeaderStationTv = TextView(context).apply {
            text = "Radio"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        headerCenter.addView(fullHeaderTypeTv)
        headerCenter.addView(fullHeaderStationTv)

        fullJoiLensBtn = K2049JoiLensButtonView(context, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                rightMargin = dp(6)
            }
            setOnClickListener {
                setVisible(false)
                onJoiLensClickedFromFull()
            }
        }

        fullStarBtn = TextView(context).apply {
            text = "☆"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            if (!classic) {
                setShadowLayer(dpF(9f), 0f, 0f, Color.parseColor("#B5FF9800"))
            }
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener {
                RadioCommander.toggleCurrentItemFavorite(context)
                onFavoriteToggled()
            }
        }

        topBar.addView(collapseBtn)
        topBar.addView(headerCenter)
        topBar.addView(fullJoiLensBtn)
        topBar.addView(fullStarBtn)
        col.addView(topBar)

        val artSize = (context.resources.displayMetrics.widthPixels * 0.72f).toInt().coerceIn(dp(210), dp(296))
        if (classic) {
            fullArtReticleDrawable = null
            fullArtIv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = "#131D2B",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 24f
                )
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(artSize, artSize).apply {
                    bottomMargin = dp(20)
                }
            }
            col.addView(fullArtIv)
        } else {
            val reticle = K2049FullArtReticleDrawable(density, classicStyle = false)
            fullArtReticleDrawable = reticle
            val framePad = dp(11)
            val artReticleBox = FrameLayout(context).apply {
                setPadding(framePad, framePad, framePad, framePad)
                background = reticle
                layoutParams = LinearLayout.LayoutParams(artSize + framePad * 2, artSize + framePad * 2).apply {
                    bottomMargin = dp(16)
                }
            }
            fullArtIv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = K2049ClassicPalette.roundedShape(context, "#111C2B", radiusDp = 18f)
                clipToOutline = true
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            artReticleBox.addView(fullArtIv)
            col.addView(artReticleBox)
        }

        fullTitleTv = TextView(context).apply {
            text = "Terminal K-2049"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(4)
            }
            setOnLongClickListener {
                copyCurrentTrackToClipboardIfAvailable()
                true
            }
        }
        fullSubtitleTv = TextView(context).apply {
            text = "Polska • Na żywo"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(6)
            }
            setOnClickListener {
                if (RadioCommander.isPodcastMode) {
                    onOpenCurrentPodcastSeries()
                } else {
                    copyCurrentTrackToClipboardIfAvailable()
                }
            }
        }

        fullRdsHistoryTv = TextView(context).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
        }

        col.addView(fullTitleTv)
        col.addView(fullSubtitleTv)
        col.addView(fullRdsHistoryTv)

        fullPodcastQuickBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
        }

        fullOpenSeriesBtn = TextView(context).apply {
            text = "☰ SPIS ODCINKÓW SERII"
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            setTextColor(Color.parseColor(if (classic) "#0B0F17" else K2049HudPalette.ACCENT_AMBER_BRIGHT))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(context, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 14f)
            } else {
                K2049HudPalette.frame(
                    context,
                    fillTopHex = "#261708",
                    fillBottomHex = "#140C05",
                    strokeHex = "#FFA726",
                    glowHex = K2049HudPalette.ACCENT_AMBER,
                    bracketHex = "#FFD54F",
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.65f
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { onOpenCurrentPodcastSeries() }
        }

        fullOfflineToggleBtn = TextView(context).apply {
            text = "⬇ POBIERZ OFFLINE"
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            setTextColor(Color.parseColor(K2049ClassicPalette.ACCENT_CYAN))
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(context, "#0E1A2A", K2049ClassicPalette.BORDER_SUBTLE, 1f, 14f)
            } else {
                K2049HudPalette.frame(
                    context,
                    fillTopHex = "#0B1D2E",
                    fillBottomHex = "#07121E",
                    strokeHex = "#1E5273",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#38BDF8",
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.45f
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val pod = RadioCommander.currentPodcastPreset ?: return@setOnClickListener
                val ep = RadioCommander.currentEpisode ?: return@setOnClickListener
                onEpisodeOfflineAction(pod, ep)
            }
        }

        fullPodcastQuickBar.addView(fullOpenSeriesBtn)
        fullPodcastQuickBar.addView(fullOfflineToggleBtn)
        col.addView(fullPodcastQuickBar)

        if (!classic) {
            col.addView(
                K2049TimelinePulseDecorView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)).apply {
                        bottomMargin = dp(2)
                    }
                }
            )
        }

        fullSeekBar = SeekBar(context).apply {
            max = 1000
            progress = 1000
            if (!classic) {
                MajsterHudSeekBarStyler.applyHudSeekBarStyling(context, this)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && RadioCommander.isPodcastMode) {
                        val dur = RadioCommander.getDurationMs()
                        if (dur > 0L) {
                            val pos = (dur * progress) / 1000L
                            fullElapsedTv.text = MajsterUiUtils.formatClockMs(pos)
                        }
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    userDraggingSeekBar = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    userDraggingSeekBar = false
                    if (RadioCommander.isPodcastMode && seekBar != null) {
                        val dur = RadioCommander.getDurationMs()
                        if (dur > 0L) {
                            RadioCommander.seekToMs((dur * seekBar.progress) / 1000L)
                        }
                    }
                }
            })
        }
        col.addView(fullSeekBar)

        val timelineLabelsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(20)
            }
        }
        fullElapsedTv = TextView(context).apply {
            text = "0:00"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fullModeBadgeTv = TextView(context).apply {
            text = "● NA ŻYWO"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            if (!classic) {
                setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#99FF9800"))
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.7f)
        }
        fullDurationTv = TextView(context).apply {
            text = "LIVE"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        timelineLabelsRow.addView(fullElapsedTv)
        timelineLabelsRow.addView(fullModeBadgeTv)
        timelineLabelsRow.addView(fullDurationTv)
        col.addView(timelineLabelsRow)

        val controlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(24)
            }
        }

        fullQualityOrSpeedBtn = TextView(context).apply {
            text = "128k MP3"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = "#0E1726",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 18f
                )
            } else {
                K2049HudPalette.frame(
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
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f)
            setOnClickListener { handleQualityOrSpeedClick() }
        }

        fullPrevBtn = K2049TransportStepView(context, isNext = false, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener {
                if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(-15_000L)
                else RadioCommander.prevRadioPreset(speakConfirm = false)
            }
        }

        val masterSize = dp(if (classic) 72 else 78)
        fullPlayPauseBtn = K2049FullMasterPlayView(context, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(masterSize, masterSize).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener { RadioCommander.togglePlayPause(context) }
        }

        fullNextBtn = K2049TransportStepView(context, isNext = true, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener {
                if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(30_000L)
                else RadioCommander.nextRadioPreset(speakConfirm = false)
            }
        }

        fullSleepBtn = K2049SleepHudButtonView(context, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                dp(if (classic) 40 else 50),
                0.95f
            )
            setOnClickListener { showSleepTimerDialog() }
        }

        controlsRow.addView(fullQualityOrSpeedBtn)
        controlsRow.addView(fullPrevBtn)
        controlsRow.addView(fullPlayPauseBtn)
        controlsRow.addView(fullNextBtn)
        controlsRow.addView(fullSleepBtn)
        col.addView(controlsRow)

        val infoCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = "#0D1420",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 18f
                )
            } else {
                K2049DualCornerEpgDrawable(density)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        fullDescHeaderTv = TextView(context).apply {
            text = if (classic) "RAMÓWKA STACJI (EPG) // NA ANTENIE" else "[ RAMÓWKA STACJI (EPG) // NA ANTENIE ]"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            letterSpacing = 0.04f
            if (!classic) {
                setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#99FF9800"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }
        fullDescBodyTv = TextView(context).apply {
            text = "Wybierz stację, aby zobaczyć aktualną audycję i ramówkę."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setLineSpacing(dp(3).toFloat(), 1.08f)
        }
        infoCard.addView(fullDescHeaderTv)
        infoCard.addView(fullDescBodyTv)
        col.addView(infoCard)

        scroll.addView(col)
        overlay.addView(scroll)
        overlayView = overlay
        updateSleepButtonLabel()
        return overlay
    }

    fun setVisible(visible: Boolean) {
        isVisible = visible
        if (::overlayView.isInitialized) {
            overlayView.visibility = if (visible) View.VISIBLE else View.GONE
        }
        if (visible) {
            syncPlayerState()
        }
        onVisibilityChanged(visible)
    }

    fun setJoiActivityLevel(level: Float, active: Boolean) {
        if (::fullJoiLensBtn.isInitialized) {
            fullJoiLensBtn.setActivityLevel(level, active)
        }
    }

    fun setJoiActiveState(active: Boolean) {
        if (::fullJoiLensBtn.isInitialized) {
            fullJoiLensBtn.setActiveState(active)
        }
    }

    fun refreshArtworkIfMatching(readyUrl: String, bmp: Bitmap) {
        if (::fullArtIv.isInitialized && fullArtIv.tag == readyUrl && !bmp.isRecycled) {
            fullArtIv.setImageBitmap(bmp)
        }
    }

    fun syncPodcastQuickActions() {
        if (!::fullPodcastQuickBar.isInitialized) return
        if (!RadioCommander.isPodcastMode) {
            fullPodcastQuickBar.visibility = View.GONE
            return
        }
        fullPodcastQuickBar.visibility = View.VISIBLE
        val ep = RadioCommander.currentEpisode
        val url = ep?.audioUrl.orEmpty()
        val downloaded = url.isNotBlank() && MajsterOfflineStore.isDownloaded(context, url)
        val downloading = url.isNotBlank() && MajsterOfflineStore.isDownloading(url)
        val pct = MajsterOfflineStore.getDownloadProgress(url) ?: 0

        when {
            downloading -> {
                fullOfflineToggleBtn.text = "⬇ POBIERANIE $pct%"
                fullOfflineToggleBtn.setTextColor(Color.parseColor("#FFB74D"))
            }
            downloaded -> {
                fullOfflineToggleBtn.text = "✓ W PAMIĘCI OFFLINE"
                fullOfflineToggleBtn.setTextColor(Color.parseColor("#4ADE80"))
            }
            else -> {
                fullOfflineToggleBtn.text = "⬇ POBIERZ OFFLINE"
                fullOfflineToggleBtn.setTextColor(Color.parseColor(K2049ClassicPalette.ACCENT_CYAN))
            }
        }
    }

    fun syncPlayerState() {
        if (!::overlayView.isInitialized) return
        val classic = isClassicThemeProvider()
        val isPlaying = RadioCommander.isPlaying
        val isFav = RadioCommander.isCurrentItemFavorite(context)
        val podcastMode = RadioCommander.isPodcastMode
        val artUrl = RadioCommander.currentArtworkUrl

        fullPlayPauseBtn.setPlayingState(isPlaying)
        fullStarBtn.text = if (isFav) "★" else "☆"

        fullBackdropDrawable?.setPodcastMode(podcastMode)
        fullArtReticleDrawable?.setPodcastMode(podcastMode)
        fullPrevBtn.setPodcastMode(podcastMode)
        fullNextBtn.setPodcastMode(podcastMode)
        syncPodcastQuickActions()

        if (podcastMode) {
            val pod = RadioCommander.currentPodcastPreset
            val ep = RadioCommander.currentEpisode
            val podName = pod?.name ?: RadioCommander.currentStationTitle
            val epTitle = ep?.title ?: RadioCommander.statusDetail
            val isOfflineNow = MajsterUiUtils.isCurrentEpisodeOffline(context)
            val autoNextOn = K2049ThemePrefs.isAutoPlayNextEpisodeEnabled(context)

            fullHeaderTypeTv.text = if (isOfflineNow) {
                "ODTWARZANIE OFFLINE • KLIKNIJ PO ODCINKI"
            } else {
                "PODCAST • KLIKNIJ PO SPIS ODCINKÓW"
            }
            fullHeaderStationTv.text = "$podName ›"
            fullTitleTv.text = epTitle
            fullSubtitleTv.text = "$podName ›"
            fullRdsHistoryTv.visibility = View.GONE

            fullSeekBar.isEnabled = true
            fullModeBadgeTv.text = buildString {
                append(if (isOfflineNow) "⬇ OFFLINE" else "ODCINEK")
                if (autoNextOn) append(" • AUTO-KOLEJNY")
            }

            val spd = String.format(Locale.US, "%.2fx", RadioCommander.playbackSpeed)
                .replace(".00x", ".0×")
                .replace("25x", "25×")
                .replace("50x", "5×")
                .replace("75x", "75×")
                .replace(".0x", ".0×")
            fullQualityOrSpeedBtn.text = spd

            fullDescHeaderTv.text = "OPIS ODCINKA"
            fullDescBodyTv.text = ep?.description?.takeIf { it.isNotBlank() }
                ?: "Brak dodatkowego opisu tekstowego w kanale RSS dla tego odcinka."

            val fallbackKey = "POD_PLAYER_$podName"
            bindArtwork(fullArtIv, artUrl, fallbackKey) {
                if (pod != null) CarArtGenerator.getPodcastLogoBytes(pod)
                else CarArtGenerator.getOnlineStationFallbackBytes(podName)
            }
        } else {
            val stTitle = RadioCommander.currentStationTitle
            val stSub = RadioCommander.currentStationSubtitle
            val rawRds = RadioCommander.liveRdsTrack.trim()
            val parsedSong = splitRdsArtistAndTitle(rawRds, stTitle)

            fullHeaderStationTv.text = stTitle

            if (parsedSong != null) {
                val (artist, songTitle) = parsedSong
                fullHeaderTypeTv.text = "STACJA NA ŻYWO • TERAZ GRA"
                fullTitleTv.text = songTitle
                fullSubtitleTv.text = "$artist  •  $stTitle"
                fullModeBadgeTv.text = "♪ NA ANTENIE"
            } else if (rawRds.length > 2 && !rawRds.equals(stTitle, ignoreCase = true)) {
                fullHeaderTypeTv.text = "STACJA RADIOWA NA ŻYWO"
                fullTitleTv.text = rawRds
                fullSubtitleTv.text = "$stTitle • $stSub"
                fullModeBadgeTv.text = "● NA ŻYWO"
            } else {
                fullHeaderTypeTv.text = "STACJA RADIOWA NA ŻYWO"
                fullTitleTv.text = stTitle
                fullSubtitleTv.text = stSub
                fullModeBadgeTv.text = "● NA ŻYWO"
            }

            val prevTracks = RadioCommander.liveTrackHistory
                .filter { it.isNotBlank() && !it.equals(rawRds, ignoreCase = true) }
                .take(2)
            if (prevTracks.isNotEmpty()) {
                fullRdsHistoryTv.text = "Przed chwilą: ${prevTracks.joinToString("  •  ")}"
                fullRdsHistoryTv.visibility = View.VISIBLE
            } else {
                fullRdsHistoryTv.visibility = View.GONE
            }

            fullSeekBar.isEnabled = false
            fullSeekBar.progress = if (classic) 1000 else 0

            val qCount = RadioCommander.getAvailableQualitiesForCurrentRadio().size
            val qLabel = RadioCommander.getActiveStreamQualityLabel()
            fullQualityOrSpeedBtn.text = if (qCount > 1) "$qLabel ▾" else qLabel

            fullDescHeaderTv.text = if (classic) {
                "RAMÓWKA STACJI (EPG) // NA ANTENIE"
            } else {
                "[ RAMÓWKA STACJI (EPG) // NA ANTENIE ]"
            }
            fullDescBodyTv.text = RadioCommander.getCurrentRadioEpgCard()

            val presetMatch = Catalog.radios.firstOrNull { it.name.equals(stTitle, ignoreCase = true) }
            val fallbackKey = "RAD_PLAYER_$stTitle"
            bindArtwork(fullArtIv, artUrl, fallbackKey) {
                if (presetMatch != null) CarArtGenerator.getRadioLogoBytes(presetMatch)
                else CarArtGenerator.getOnlineStationFallbackBytes(stTitle)
            }
        }

        updateSleepButtonLabel()
        updateTimeline()
    }

    fun updateTimeline() {
        if (!::overlayView.isInitialized) return
        if (RadioCommander.isPodcastMode) {
            val pos = RadioCommander.getPositionMs()
            val dur = RadioCommander.getDurationMs()
            fullElapsedTv.text = MajsterUiUtils.formatClockMs(pos)
            fullDurationTv.text = if (dur > 0L) MajsterUiUtils.formatClockMs(dur) else "--:--"

            val pct = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
            if (!userDraggingSeekBar) {
                fullSeekBar.progress = pct
            }
        } else {
            val posSec = (RadioCommander.getPositionMs() / 1000L).coerceAtLeast(0L)
            fullElapsedTv.text = String.format(Locale.US, "%d:%02d", posSec / 60L, posSec % 60L)
            fullDurationTv.text = if (isClassicThemeProvider()) "LIVE" else ""
        }
    }

    /**
     * Rozdziela ciąg RDS („Artysta - Tytuł” / „Artysta — Tytuł”) na parę (Artysta, Tytuł utworu).
     */
    private fun splitRdsArtistAndTitle(rawRds: String, stationName: String): Pair<String, String>? {
        val clean = rawRds.trim()
        if (clean.length < 4 || clean.equals(stationName, ignoreCase = true)) return null
        val separators = listOf(" — ", " – ", " - ", " / ", " | ")
        for (sep in separators) {
            val idx = clean.indexOf(sep)
            if (idx in 2..(clean.length - sep.length - 2)) {
                val left = clean.substring(0, idx).trim()
                val right = clean.substring(idx + sep.length).trim()
                if (left.isNotBlank() && right.isNotBlank() &&
                    !left.equals(stationName, ignoreCase = true)
                ) {
                    return left to right
                }
            }
        }
        return null
    }

    private fun copyCurrentTrackToClipboardIfAvailable() {
        if (RadioCommander.isPodcastMode) return
        val rds = RadioCommander.liveRdsTrack.trim()
        if (rds.length < 3) return
        runCatching {
            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cb.setPrimaryClip(ClipData.newPlainText("Utwór z radia", rds))
            Toast.makeText(context, "♪ Skopiowano tytuł: $rds", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleQualityOrSpeedClick() {
        if (RadioCommander.isPodcastMode) {
            val speeds = floatArrayOf(0.8f, 1.0f, 1.15f, 1.25f, 1.5f, 1.75f, 2.0f)
            val labels: Array<CharSequence> = Array(speeds.size) { idx ->
                val s = speeds[idx]
                val mark = if (abs(RadioCommander.playbackSpeed - s) < 0.04f) "✓ " else "   "
                "${mark}${s}×"
            }
            AlertDialog.Builder(context)
                .setTitle("Prędkość odtwarzania podcastu")
                .setItems(labels) { dialog: DialogInterface, which: Int ->
                    RadioCommander.setPlaybackSpeed(speeds[which])
                    syncPlayerState()
                    dialog.dismiss()
                }
                .show()
        } else {
            val variants = RadioCommander.getAvailableQualitiesForCurrentRadio()
            if (variants.size <= 1) {
                val badge = RadioCommander.cycleStreamQuality()
                Toast.makeText(context, "Strumień: $badge (sprawdzam alternatywne jakości...)", Toast.LENGTH_SHORT).show()
                return
            }
            val activeLabel = RadioCommander.getActiveStreamQualityLabel()
            val labels: Array<CharSequence> = Array(variants.size) { idx ->
                val v = variants[idx]
                val mark = if (v.label == activeLabel) "✓ " else "   "
                "${mark}${v.label}"
            }
            AlertDialog.Builder(context)
                .setTitle("Wybierz jakość strumienia (${RadioCommander.currentStationTitle})")
                .setItems(labels) { dialog: DialogInterface, which: Int ->
                    val chosen = RadioCommander.selectStreamQuality(which)
                    Toast.makeText(context, "Jakość: $chosen", Toast.LENGTH_SHORT).show()
                    syncPlayerState()
                    dialog.dismiss()
                }
                .show()
        }
    }

    private fun showSleepTimerDialog() {
        val minutesOptions = intArrayOf(0, 15, 30, 45, 60, 90)
        val labels: Array<CharSequence> = arrayOf(
            "Wyłącz wyłącznik snu",
            "Za 15 minut",
            "Za 30 minut",
            "Za 45 minut",
            "Za 60 minut",
            "Za 90 minut"
        )
        AlertDialog.Builder(context)
            .setTitle("Wyłącznik snu")
            .setItems(labels) { dialog: DialogInterface, which: Int ->
                val mins = minutesOptions[which]
                sleepTimerJob?.cancel()
                if (mins <= 0) {
                    sleepTimerEndRealtimeMs = 0L
                    updateSleepButtonLabel()
                } else {
                    sleepTimerEndRealtimeMs = System.currentTimeMillis() + mins * 60_000L
                    updateSleepButtonLabel()
                    sleepTimerJob = uiScope.launch {
                        while (System.currentTimeMillis() < sleepTimerEndRealtimeMs) {
                            updateSleepButtonLabel()
                            delay(15_000L)
                        }
                        sleepTimerEndRealtimeMs = 0L
                        RadioCommander.pause(context)
                        updateSleepButtonLabel()
                    }
                }
                dialog.dismiss()
            }
            .show()
    }

    private fun updateSleepButtonLabel() {
        if (!::fullSleepBtn.isInitialized) return
        val remMs = sleepTimerEndRealtimeMs - System.currentTimeMillis()
        val mins = if (remMs > 30_000L) (remMs / 60_000L).coerceAtLeast(1L) else 0L
        fullSleepBtn.setRemainingMinutes(mins)
    }
}
