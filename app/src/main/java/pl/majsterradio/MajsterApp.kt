package pl.majsterradio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : Activity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var contentLoadJob: Job? = null
    private var searchDebounceJob: Job? = null

    private var currentUiTheme: K2049UiTheme = K2049UiTheme.CRT_HUD
    private val isClassicTheme: Boolean
        get() = (currentUiTheme == K2049UiTheme.CLASSIC)

    private var activeTab: MainTab = MainTab.RADIO
    private var selectedRadioChipId: String = "r_top_pl"
    private var selectedPodcastChipId: String = "p_top_pl"
    private var openedPodcastChannel: PodcastPreset? = null
    private var currentSearchQuery: String = ""

    // Pamięć dokładnej pozycji przewijania wyłącznie dla statycznych katalogów sieciowych
    private val catalogScrollMemory = HashMap<String, SavedScrollState>()
    private var lastKnownOfflineCount: Int = -1

    private var settingsModalVisible: Boolean = false
    private var lastSyncedActiveSignature: String = ""

    // Wydzielone kontrolery modułowe UI
    private lateinit var joiDrawerController: MajsterJoiDrawerController
    private lateinit var fullPlayerController: MajsterFullPlayerController
    private lateinit var rowsAdapter: MajsterRowsAdapter

    // Widoki głównego ekranu 2049
    private lateinit var guardToggleBtn: TextView
    private lateinit var topJoiLensBtn: K2049JoiLensButtonView
    private lateinit var settingsGearBtn: K2049GearButtonView

    private lateinit var chipsScrollView: HorizontalScrollView
    private lateinit var chipsRowLayout: LinearLayout
    private lateinit var searchBarContainer: LinearLayout
    private lateinit var searchInputEt: EditText
    private lateinit var contentListView: ListView

    // Dolny mini-player i zakładki
    private lateinit var miniPlayerCard: LinearLayout
    private lateinit var miniArtIv: ImageView
    private lateinit var miniTitleTv: TextView
    private lateinit var miniSubTv: TextView
    private var miniSpectrumView: K2049MiniSpectrumView? = null
    private lateinit var miniEpisodesBtn: TextView
    private lateinit var miniStarBtn: TextView
    private lateinit var miniPlayPauseBtn: K2049HexPlayButtonView
    private lateinit var miniProgressFill: View
    private lateinit var miniProgressRest: View

    private lateinit var tabRadioBtn: TextView
    private lateinit var tabPodcastsBtn: TextView
    private lateinit var tabSearchBtn: TextView
    private var tabRadioIcon: K2049TabVectorDrawable? = null
    private var tabPodcastsIcon: K2049TabVectorDrawable? = null
    private var tabSearchIcon: K2049TabVectorDrawable? = null

    // Modal ustawień (Motyw + Słuchawki 1× klik + VoiceID + Tryb Nauki + Logi + Offline)
    private lateinit var settingsModalView: K2049SettingsModalView

    private var backInvokedCallbackObj: Any? = null
    private var backCallbackRegistered: Boolean = false

    private val offlineStoreListener: () -> Unit = {
        val nowCount = MajsterOfflineStore.getAllEntries(applicationContext).size
        val countChanged = (nowCount != lastKnownOfflineCount)
        lastKnownOfflineCount = nowCount

        if (activeTab == MainTab.PODCASTS && countChanged) {
            rebuildCategoryChips()
        }
        if (activeTab == MainTab.PODCASTS && openedPodcastChannel == null && selectedPodcastChipId == "offline" && countChanged) {
            loadPodcastCategoryContent(resetScroll = false)
        } else if (::rowsAdapter.isInitialized) {
            rowsAdapter.refreshVisibleEpisodeCardsLive()
        }
        if (::fullPlayerController.isInitialized && fullPlayerController.isVisible && RadioCommander.isPodcastMode) {
            fullPlayerController.syncPodcastQuickActions()
        }
    }

    private val uiBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncAllPlayerAndHudViews()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        currentUiTheme = K2049ThemePrefs.getTheme(this)
        applySystemBarColors()

        RadioCommander.init(applicationContext)
        JoiAssistant.init(applicationContext)
        lastKnownOfflineCount = MajsterOfflineStore.getAllEntries(applicationContext).size

        initModularControllers()
        MajsterJoiUiBridge.attachListeners {
            if (::joiDrawerController.isInitialized) {
                joiDrawerController.syncLearningBar()
            }
            syncAllPlayerAndHudViews()
        }

        setContentView(buildRootLayout())
        setupSystemBackNavigation()
        wireCoreAndJoiCallbacks()
        registerUiBroadcasts()
        MajsterOfflineStore.addListener(offlineStoreListener)

        rebuildCategoryChips()
        updateBottomTabStyles()
        syncAllPlayerAndHudViews()
        loadCurrentTabContent(resetScroll = true)
    }

    override fun onResume() {
        super.onResume()
        RadioCommander.isMainUiInForeground = true
        invalidateDynamicListsMemory()
        syncAllPlayerAndHudViews()
        if (isCurrentlyViewingDynamicSubtab()) {
            loadCurrentTabContent(resetScroll = false)
        } else if (::rowsAdapter.isInitialized) {
            rowsAdapter.refreshVisibleEpisodeCardsLive()
            rowsAdapter.notifyDataSetChanged()
        }
        syncSystemBackCallbackState()
    }

    override fun onPause() {
        RadioCommander.isMainUiInForeground = false
        super.onPause()
    }

    override fun onDestroy() {
        RadioCommander.isMainUiInForeground = false
        MajsterJoiUiBridge.detachListeners()
        MajsterOfflineStore.removeListener(offlineStoreListener)
        unregisterSystemBackNavigation()
        runCatching { unregisterReceiver(uiBroadcastReceiver) }
        if (OnlineArtworkCache.onArtworkCached != null) {
            OnlineArtworkCache.onArtworkCached = null
        }
        uiScope.cancel()
        super.onDestroy()
    }

    private fun initModularControllers() {
        joiDrawerController = MajsterJoiDrawerController(
            activity = this,
            isClassicThemeProvider = { isClassicTheme },
            onExpansionChanged = { syncSystemBackCallbackState() },
            onPlayerHudSyncRequested = { syncAllPlayerAndHudViews() }
        )

        fullPlayerController = MajsterFullPlayerController(
            context = this,
            uiScope = uiScope,
            isClassicThemeProvider = { isClassicTheme },
            onVisibilityChanged = { visible ->
                miniSpectrumView?.setPlaybackActive(RadioCommander.isPlaying && !visible)
                syncSystemBackCallbackState()
            },
            onOpenCurrentPodcastSeries = { openCurrentPlayingPodcastEpisodeList() },
            onEpisodeOfflineAction = { pod, ep -> handleEpisodeOfflineActionClick(pod, ep) },
            onJoiLensClickedFromFull = { joiDrawerController.handleLensClick() },
            onFavoriteToggled = { onAnyFavoriteChangedInUi() },
            bindArtwork = { iv, url, key, provider ->
                MajsterArtworkBinder.bindArtworkFast(this, uiScope, iv, url, key, provider)
            }
        )
    }

    /**
     * Wspólna reakcja na zmianę Ulubionych z dowolnego miejsca (kafelek, baner serii, mini-player, pełny odtwarzacz).
     * Czyści zamrożony cache zakładek Ulubione i odświeża ikony ★ na widocznych kafelkach.
     */
    private fun onAnyFavoriteChangedInUi() {
        invalidateDynamicListsMemory()
        val viewingFavTab = (activeTab == MainTab.RADIO && selectedRadioChipId == "fav") ||
            (activeTab == MainTab.PODCASTS && selectedPodcastChipId == "fav" && openedPodcastChannel == null)

        if (viewingFavTab) {
            loadCurrentTabContent(resetScroll = false)
        } else if (::rowsAdapter.isInitialized) {
            rowsAdapter.refreshVisibleEpisodeCardsLive()
            rowsAdapter.notifyDataSetChanged()
        }
        syncAllPlayerAndHudViews()
    }

    // =========================================================================
    // ZAPAMIĘTYWANIE I PRZYWRACANIE DOKŁADNEJ POZYCJI PRZEWIJANIA LISTY
    // =========================================================================

    /**
     * Zakładki dynamiczne (Ulubione, Ostatnio, Offline) zarówno w Radiu, jak i w Podcastach
     * nigdy nie mogą być zamrażane w catalogScrollMemory — zawsze pobierają świeży stan z pamięci.
     */
    private fun isDynamicUnbufferedChip(tab: MainTab, chipId: String): Boolean = when (tab) {
        MainTab.RADIO -> chipId == "fav" || chipId == "recent"
        MainTab.PODCASTS -> chipId == "fav" || chipId == "recent" || chipId == "offline"
        MainTab.SEARCH -> false
    }

    private fun isCurrentlyViewingDynamicSubtab(): Boolean {
        if (openedPodcastChannel != null) return false
        return when (activeTab) {
            MainTab.RADIO -> isDynamicUnbufferedChip(MainTab.RADIO, selectedRadioChipId)
            MainTab.PODCASTS -> isDynamicUnbufferedChip(MainTab.PODCASTS, selectedPodcastChipId)
            MainTab.SEARCH -> false
        }
    }

    private fun invalidateDynamicListsMemory() {
        catalogScrollMemory.remove("RADIO:fav")
        catalogScrollMemory.remove("RADIO:recent")
        catalogScrollMemory.remove("PODCASTS:fav")
        catalogScrollMemory.remove("PODCASTS:recent")
        catalogScrollMemory.remove("PODCASTS:offline")
    }

    private fun buildCurrentScrollMemoryKey(): String = when (activeTab) {
        MainTab.RADIO -> "RADIO:$selectedRadioChipId"
        MainTab.PODCASTS -> "PODCASTS:$selectedPodcastChipId"
        MainTab.SEARCH -> "SEARCH:${normalizePl(currentSearchQuery)}"
    }

    private fun captureCurrentCatalogScrollState() {
        if (!::contentListView.isInitialized || !::rowsAdapter.isInitialized) return
        if (openedPodcastChannel != null || rowsAdapter.count == 0) return
        if (isCurrentlyViewingDynamicSubtab()) return

        val firstPos = contentListView.firstVisiblePosition
        val firstChild = contentListView.getChildAt(0)
        val topOffset = if (firstChild != null) (firstChild.top - contentListView.paddingTop) else 0
        val snapshot = rowsAdapter.snapshotRows()
        if (snapshot.isNotEmpty() && snapshot.firstOrNull() !is UiRow.StatusInfo) {
            catalogScrollMemory[buildCurrentScrollMemoryKey()] = SavedScrollState(
                firstVisiblePos = firstPos,
                topOffsetPx = topOffset,
                cachedRows = snapshot
            )
        }
    }

    private fun closeOpenedPodcastChannelAndRestoreList() {
        if (openedPodcastChannel == null) return
        contentLoadJob?.cancel()
        openedPodcastChannel = null
        syncSystemBackCallbackState()

        val key = buildCurrentScrollMemoryKey()
        val savedState = catalogScrollMemory[key]

        if (savedState != null && savedState.cachedRows.isNotEmpty() && !isCurrentlyViewingDynamicSubtab()) {
            rowsAdapter.submitRowsAtPosition(
                newRows = savedState.cachedRows,
                scrollIndex = savedState.firstVisiblePos,
                topOffsetPx = savedState.topOffsetPx
            )
            return
        }

        loadCurrentTabContent(resetScroll = false)
        if (savedState != null) {
            contentListView.post {
                val safeIdx = savedState.firstVisiblePos.coerceIn(0, (rowsAdapter.count - 1).coerceAtLeast(0))
                if (rowsAdapter.count > 0) {
                    contentListView.setSelectionFromTop(safeIdx, savedState.topOffsetPx)
                }
            }
        }
    }

    private fun navigateToPodcastEpisodeList(preset: PodcastPreset) {
        OnlineCatalogRepository.registerPodcast(preset)
        if (settingsModalVisible) setSettingsModalVisible(false)
        if (fullPlayerController.isVisible) fullPlayerController.setVisible(false)
        if (joiDrawerController.isExpanded) joiDrawerController.setExpanded(false)

        if (openedPodcastChannel?.name?.equals(preset.name, ignoreCase = true) == true) {
            return
        }

        if (openedPodcastChannel == null) {
            captureCurrentCatalogScrollState()
        }

        if (activeTab == MainTab.RADIO) {
            activeTab = MainTab.PODCASTS
            searchBarContainer.visibility = View.GONE
            chipsScrollView.visibility = View.VISIBLE
            rebuildCategoryChips()
            updateBottomTabStyles()
        }

        openedPodcastChannel = preset
        syncSystemBackCallbackState()
        loadPodcastChannelEpisodes(preset, resetScroll = true)
    }

    private fun openCurrentPlayingPodcastEpisodeList() {
        val pod = RadioCommander.currentPodcastPreset ?: return
        val resolved = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
            context = this,
            podcastName = pod.name,
            fallbackArtworkUrl = pod.artworkUrl.ifBlank { RadioCommander.currentArtworkUrl },
            fallbackRssUrl = pod.feedUrl,
            fallbackItunesId = pod.itunesId
        )
        navigateToPodcastEpisodeList(resolved)
    }

    // =========================================================================
    // MOTYWY UI ORAZ NAWIGACJA WSTECZ (ANDROID 8..16 + PREDICTIVE BACK)
    // =========================================================================

    private fun applySystemBarColors() {
        val barHex = if (isClassicTheme) K2049ClassicPalette.BG_MAIN else "#050911"
        @Suppress("DEPRECATION")
        window.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            statusBarColor = Color.parseColor(barHex)
            navigationBarColor = Color.parseColor(barHex)
        }
    }

    private fun switchUiThemeLive(newTheme: K2049UiTheme) {
        if (currentUiTheme == newTheme) {
            settingsModalView.rebuildModalContent(newTheme)
            return
        }
        K2049ThemePrefs.setTheme(this, newTheme)
        currentUiTheme = newTheme
        lastSyncedActiveSignature = ""

        val savedRows = rowsAdapter.snapshotRows()
        val savedScrollIndex = if (::contentListView.isInitialized) contentListView.firstVisiblePosition else 0
        val firstChild = if (::contentListView.isInitialized) contentListView.getChildAt(0) else null
        val savedTopOffset = if (firstChild != null) (firstChild.top - contentListView.paddingTop) else 0
        val wasJoiOpen = joiDrawerController.isExpanded
        val wasFullOpen = fullPlayerController.isVisible
        val wasSettingsOpen = settingsModalVisible
        val savedQuery = currentSearchQuery

        applySystemBarColors()
        setContentView(buildRootLayout())

        if (activeTab == MainTab.SEARCH) {
            chipsScrollView.visibility = View.GONE
            searchBarContainer.visibility = View.VISIBLE
            if (savedQuery.isNotEmpty()) {
                searchInputEt.setText(savedQuery)
                searchInputEt.setSelection(savedQuery.length)
            }
        } else {
            searchBarContainer.visibility = View.GONE
            chipsScrollView.visibility = View.VISIBLE
            rebuildCategoryChips()
        }

        updateBottomTabStyles()
        joiDrawerController.setExpanded(wasJoiOpen)
        fullPlayerController.setVisible(wasFullOpen)
        setSettingsModalVisible(wasSettingsOpen)

        if (savedRows.isNotEmpty() && !isCurrentlyViewingDynamicSubtab()) {
            rowsAdapter.submitRowsAtPosition(savedRows, savedScrollIndex, savedTopOffset)
        } else {
            loadCurrentTabContent(resetScroll = true)
        }

        syncAllPlayerAndHudViews()
        syncSystemBackCallbackState()
    }

    private fun canHandleInternalBack(): Boolean {
        if (settingsModalVisible) return true
        if (::fullPlayerController.isInitialized && fullPlayerController.isVisible) return true
        if (::joiDrawerController.isInitialized && joiDrawerController.isExpanded) return true
        if (openedPodcastChannel != null) return true
        if (activeTab != MainTab.RADIO) return true
        return false
    }

    private fun handleInternalBackNavigation(): Boolean {
        if (settingsModalVisible) {
            setSettingsModalVisible(false)
            return true
        }
        if (fullPlayerController.isVisible) {
            fullPlayerController.setVisible(false)
            return true
        }
        if (joiDrawerController.isExpanded) {
            JoiAssistant.cancelActiveSession(this)
            joiDrawerController.setExpanded(false)
            return true
        }
        if (openedPodcastChannel != null) {
            closeOpenedPodcastChannelAndRestoreList()
            return true
        }
        if (activeTab != MainTab.RADIO) {
            switchMainTab(MainTab.RADIO)
            return true
        }
        return false
    }

    private fun setupSystemBackNavigation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback {
                if (!handleInternalBackNavigation()) {
                    unregisterSystemBackNavigation()
                    @Suppress("DEPRECATION")
                    super.onBackPressed()
                }
            }
            backInvokedCallbackObj = cb
            syncSystemBackCallbackState()
        }
    }

    private fun syncSystemBackCallbackState() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = backInvokedCallbackObj as? OnBackInvokedCallback ?: return
            val shouldIntercept = canHandleInternalBack()
            if (shouldIntercept && !backCallbackRegistered) {
                runCatching {
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        cb
                    )
                    backCallbackRegistered = true
                }
            } else if (!shouldIntercept && backCallbackRegistered) {
                runCatching {
                    onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
                    backCallbackRegistered = false
                }
            }
        }
    }

    private fun unregisterSystemBackNavigation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallbackRegistered) {
            val cb = backInvokedCallbackObj as? OnBackInvokedCallback ?: return
            runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) }
            backCallbackRegistered = false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (handleInternalBackNavigation()) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event?.repeatCount == 0) {
            if (handleInternalBackNavigation()) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // =========================================================================
    // BUDOWA GŁÓWNEGO UKŁADU EKRANU
    // =========================================================================

    private fun buildRootLayout(): View {
        val density = resources.displayMetrics.density
        val classic = isClassicTheme

        val rootFrame = FrameLayout(this).apply {
            background = if (classic) {
                ColorDrawable(Color.parseColor(K2049ClassicPalette.BG_MAIN))
            } else {
                K2049BackdropDrawable(density)
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        mainColumn.addView(buildTopHudHeader())
        mainColumn.addView(joiDrawerController.buildPanel())

        chipsScrollView = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(dp(10), dp(4), dp(10), dp(6))
        }
        chipsRowLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = true
        }
        chipsScrollView.addView(chipsRowLayout)
        mainColumn.addView(
            chipsScrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        searchBarContainer = buildSearchBarPanel()
        mainColumn.addView(searchBarContainer)

        val listViewport = FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
            outlineProvider = ViewOutlineProvider.BOUNDS
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        rowsAdapter = MajsterRowsAdapter(
            context = this,
            listViewProvider = { if (::contentListView.isInitialized) contentListView else null },
            isClassicThemeProvider = { isClassicTheme },
            isChannelCurrentlyOpened = { name -> openedPodcastChannel?.name?.equals(name, ignoreCase = true) == true },
            onOpenPodcastChannel = { preset -> navigateToPodcastEpisodeList(preset) },
            onClosePodcastChannel = { closeOpenedPodcastChannelAndRestoreList() },
            onPlayOnlineStation = { entry -> playOnlineStationDirectly(entry) },
            onEpisodeOfflineClick = { pod, ep -> handleEpisodeOfflineActionClick(pod, ep) },
            onToggleEpisodeCompleted = { pod, ep -> toggleEpisodeCompletedManual(pod, ep) },
            onFavoriteChanged = { onAnyFavoriteChangedInUi() },
            bindArtwork = { iv, url, key, provider ->
                MajsterArtworkBinder.bindArtworkFast(this, uiScope, iv, url, key, provider)
            }
        )

        contentListView = ListView(this).apply {
            adapter = rowsAdapter
            divider = null
            dividerHeight = 0
            selector = ColorDrawable(Color.TRANSPARENT)
            cacheColorHint = Color.TRANSPARENT
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            outlineProvider = ViewOutlineProvider.BOUNDS
            clipToOutline = true
            setPadding(dp(10), dp(4), dp(10), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        listViewport.addView(contentListView)
        mainColumn.addView(listViewport)

        miniPlayerCard = buildMiniPlayerBar()
        mainColumn.addView(miniPlayerCard)

        if (!classic) {
            mainColumn.addView(
                K2049BottomHorizonView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(9)).apply {
                        leftMargin = dp(8)
                        rightMargin = dp(8)
                    }
                }
            )
        }
        mainColumn.addView(buildBottomTabsBar())
        rootFrame.addView(mainColumn)

        rootFrame.addView(fullPlayerController.buildOverlay())

        settingsModalView = K2049SettingsModalView(
            context = this,
            currentTheme = currentUiTheme,
            onSelectTheme = { chosen -> switchUiThemeLive(chosen) },
            onClose = { setSettingsModalVisible(false) }
        ).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootFrame.addView(settingsModalView)

        return rootFrame
    }

    private fun buildTopHudHeader(): View {
        val classic = isClassicTheme
        val bar: LinearLayout = if (classic) {
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(8))
            }
        } else {
            K2049TopHeaderFrame(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(11), dp(10), dp(9))
            }
        }

        val accentBar = View(this).apply {
            background = if (classic) {
                K2049ClassicPalette.roundedShape(this@MainActivity, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 4f)
            } else {
                GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        Color.parseColor("#FFD54F"),
                        Color.parseColor(K2049HudPalette.ACCENT_AMBER),
                        Color.parseColor("#E65100")
                    )
                ).apply { cornerRadius = dpF(3f) }
            }
            layoutParams = LinearLayout.LayoutParams(dp(4), dp(30)).apply {
                rightMargin = dp(8)
            }
        }
        bar.addView(accentBar)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
        }
        val mainTitle = TextView(this).apply {
            text = "2049 // AUDIO"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.TEXT_PRIMARY else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (classic) 18f else 18.5f)
            typeface = Typeface.create(if (classic) "sans-serif-medium" else "sans-serif-condensed", Typeface.BOLD)
            letterSpacing = if (classic) 0.02f else 0.04f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            if (!classic) {
                setShadowLayer(dpF(8f), 0f, 0f, Color.parseColor("#B0FF9800"))
            }
        }
        val subTitle = TextView(this).apply {
            text = "CRT HUD • HD STREAM"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            letterSpacing = 0.06f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(mainTitle)
        titleCol.addView(subTitle)
        bar.addView(titleCol)

        topJoiLensBtn = K2049JoiLensButtonView(this, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { joiDrawerController.handleLensClick() }
        }
        bar.addView(topJoiLensBtn)

        guardToggleBtn = TextView(this).apply {
            text = if (classic) "○ TŁO" else "TŁO"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            letterSpacing = if (classic) 0.01f else 0.05f
            gravity = Gravity.CENTER
            setSingleLine(true)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { toggleBackgroundVoiceGuard() }
        }
        bar.addView(guardToggleBtn)

        settingsGearBtn = K2049GearButtonView(this, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener { setSettingsModalVisible(true) }
        }
        bar.addView(settingsGearBtn)

        return bar
    }

    private fun buildSearchBarPanel(): LinearLayout {
        val classic = isClassicTheme
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(4), dp(10), dp(6))
        }
        searchInputEt = EditText(this).apply {
            hint = "Szukaj stacji lub polskiego podcastu..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#0D1522",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 14f
                )
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#0B1624",
                    fillBottomHex = "#07101B",
                    strokeHex = "#235475",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = K2049HudPalette.ACCENT_CYAN,
                    cutDp = 8f,
                    insetDp = 2.5f,
                    glowStrength = 0.4f
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString()?.trim().orEmpty()
                    currentSearchQuery = q
                    if (activeTab == MainTab.SEARCH) {
                        openedPodcastChannel = null
                        searchDebounceJob?.cancel()
                        searchDebounceJob = uiScope.launch {
                            delay(280L)
                            loadSearchContent(q, resetScroll = true)
                        }
                    }
                }
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    MajsterUiUtils.hideKeyboard(this@MainActivity, this)
                    openedPodcastChannel = null
                    searchDebounceJob?.cancel()
                    loadSearchContent(text?.toString()?.trim().orEmpty(), resetScroll = true)
                    true
                } else false
            }
        }
        val clearOrSearchBtn = TextView(this).apply {
            text = "SZUKAJ"
            setTextColor(Color.parseColor(if (classic) "#0B0F17" else K2049HudPalette.ACCENT_AMBER_BRIGHT))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            letterSpacing = if (classic) 0.01f else 0.06f
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(this@MainActivity, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 14f)
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#281808",
                    fillBottomHex = "#160D05",
                    strokeHex = K2049HudPalette.ACCENT_AMBER,
                    glowHex = K2049HudPalette.ACCENT_AMBER,
                    bracketHex = K2049HudPalette.ACCENT_AMBER_BRIGHT,
                    cutDp = 8f,
                    insetDp = 2.5f,
                    glowStrength = 0.75f
                )
            }
            if (!classic) {
                setShadowLayer(dpF(6f), 0f, 0f, Color.parseColor("#99FF9800"))
            }
            setOnClickListener {
                MajsterUiUtils.hideKeyboard(this@MainActivity, searchInputEt)
                openedPodcastChannel = null
                searchDebounceJob?.cancel()
                loadSearchContent(searchInputEt.text?.toString()?.trim().orEmpty(), resetScroll = true)
            }
        }
        box.addView(searchInputEt)
        box.addView(clearOrSearchBtn)
        return box
    }

    private fun buildMiniPlayerBar(): LinearLayout {
        val classic = isClassicTheme
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#0E1520",
                    strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                    strokeWidthDp = 1.2f,
                    radiusDp = 18f
                )
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#1B150E",
                    fillBottomHex = "#0D131D",
                    strokeHex = "#FFA726",
                    glowHex = K2049HudPalette.ACCENT_AMBER,
                    bracketHex = "#FFD54F",
                    cutDp = 12f,
                    insetDp = 4f,
                    glowStrength = 1.0f
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(if (classic) 12 else 8)
                rightMargin = dp(if (classic) 12 else 8)
                topMargin = dp(if (classic) 4 else 2)
                bottomMargin = dp(if (classic) 8 else 2)
            }
            setOnClickListener { fullPlayerController.setVisible(true) }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(9), dp(10), dp(7))
        }

        if (classic) {
            miniArtIv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = K2049ClassicPalette.roundedShape(this@MainActivity, "#1B2638", radiusDp = 10f)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                    rightMargin = dp(11)
                }
            }
            row.addView(miniArtIv)
        } else {
            val artSocket = FrameLayout(this).apply {
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = K2049HudFrameDrawable(
                    density = resources.displayMetrics.density,
                    fillTopColor = Color.parseColor("#0D1826"),
                    fillBottomColor = Color.parseColor("#08101A"),
                    strokeColor = Color.parseColor("#1D4E6B"),
                    glowColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                    bracketColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                    cutDp = 4f,
                    insetDp = 1.5f,
                    glowStrength = 0.55f,
                    outerBrackets = true
                )
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply {
                    rightMargin = dp(10)
                }
            }
            miniArtIv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = K2049ClassicPalette.roundedShape(this@MainActivity, "#162233", radiusDp = 6f)
                clipToOutline = true
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            artSocket.addView(miniArtIv)
            row.addView(artSocket)
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
        }
        miniTitleTv = TextView(this).apply {
            text = "Wybierz stację lub podcast"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (classic) 15f else 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        miniSubTv = TextView(this).apply {
            text = "Gotowy do odbioru HD"
            setTextColor(Color.parseColor(if (classic) K2049ClassicPalette.TEXT_SECONDARY else "#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (classic) 12.5f else 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(miniTitleTv)
        textCol.addView(miniSubTv)

        if (classic) {
            miniSpectrumView = null
        } else {
            val spec = K2049MiniSpectrumView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16)).apply {
                    topMargin = dp(4)
                }
            }
            miniSpectrumView = spec
            textCol.addView(spec)
        }
        row.addView(textCol)

        miniEpisodesBtn = TextView(this).apply {
            text = "☰"
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT))
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(this@MainActivity, "#142234", K2049ClassicPalette.BORDER_SUBTLE, 1f, 10f)
            } else {
                K2049ClassicPalette.roundedShape(this@MainActivity, "#0E2336", "#1E5273", 1f, 8f)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(4)
            }
            setOnClickListener { openCurrentPlayingPodcastEpisodeList() }
        }
        row.addView(miniEpisodesBtn)

        miniStarBtn = TextView(this).apply {
            text = "☆"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            gravity = Gravity.CENTER
            if (!classic) {
                setShadowLayer(dpF(8f), 0f, 0f, Color.parseColor("#B5FF9800"))
            }
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener {
                val nowFav = RadioCommander.toggleCurrentItemFavorite(this@MainActivity)
                Toast.makeText(
                    this@MainActivity,
                    if (nowFav) "★ Dodano do Ulubionych" else "Usunięto z Ulubionych",
                    Toast.LENGTH_SHORT
                ).show()
                onAnyFavoriteChangedInUi()
            }
        }

        miniPlayPauseBtn = K2049HexPlayButtonView(this, classicStyle = classic).apply {
            val dim = dp(if (classic) 44 else 48)
            layoutParams = LinearLayout.LayoutParams(dim, dim)
            setOnClickListener {
                RadioCommander.togglePlayPause(this@MainActivity)
            }
        }

        if (classic) {
            row.addView(miniStarBtn)
            row.addView(miniPlayPauseBtn)
        } else {
            row.addView(miniPlayPauseBtn)
            row.addView(miniStarBtn)
        }
        wrapper.addView(row)

        val progressTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor(if (classic) "#1D283A" else "#1A2638"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(if (classic) 3 else 2)
            ).apply {
                leftMargin = dp(if (classic) 12 else 16)
                rightMargin = dp(if (classic) 12 else 16)
                bottomMargin = dp(if (classic) 2 else 6)
            }
        }
        miniProgressFill = View(this).apply {
            setBackgroundColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f)
        }
        miniProgressRest = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 100f)
        }
        progressTrack.addView(miniProgressFill)
        progressTrack.addView(miniProgressRest)
        wrapper.addView(progressTrack)

        return wrapper
    }

    private fun buildBottomTabsBar(): View {
        val classic = isClassicTheme
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(if (classic) 12 else 8), dp(2), dp(if (classic) 12 else 8), dp(10))
        }

        if (classic) {
            tabRadioIcon = null
            tabPodcastsIcon = null
            tabSearchIcon = null

            fun createClassicTab(label: String, tab: MainTab): TextView = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setSingleLine(true)
                setPadding(dp(8), dp(11), dp(8), dp(11))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(4)
                }
                setOnClickListener { switchMainTab(tab) }
            }

            tabRadioBtn = createClassicTab("RADIO", MainTab.RADIO)
            tabPodcastsBtn = createClassicTab("PODCASTY", MainTab.PODCASTS)
            tabSearchBtn = createClassicTab("🔍 SZUKAJ", MainTab.SEARCH)
        } else {
            val density = resources.displayMetrics.density
            val rIcon = K2049TabVectorDrawable(K2049TabVectorDrawable.KIND_RADIO, density)
            val pIcon = K2049TabVectorDrawable(K2049TabVectorDrawable.KIND_PODCAST, density)
            val sIcon = K2049TabVectorDrawable(K2049TabVectorDrawable.KIND_SEARCH, density)
            tabRadioIcon = rIcon
            tabPodcastsIcon = pIcon
            tabSearchIcon = sIcon

            fun createHudTab(label: String, icon: K2049TabVectorDrawable, tab: MainTab): TextView = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                letterSpacing = 0.06f
                gravity = Gravity.CENTER
                setSingleLine(true)
                compoundDrawablePadding = dp(6)
                setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
                setPadding(dp(10), dp(11), dp(10), dp(11))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(3)
                    rightMargin = dp(3)
                }
                setOnClickListener { switchMainTab(tab) }
            }

            tabRadioBtn = createHudTab("RADIO", rIcon, MainTab.RADIO)
            tabPodcastsBtn = createHudTab("PODCASTY", pIcon, MainTab.PODCASTS)
            tabSearchBtn = createHudTab("SZUKAJ", sIcon, MainTab.SEARCH)
        }

        bar.addView(tabRadioBtn)
        bar.addView(tabPodcastsBtn)
        bar.addView(tabSearchBtn)
        return bar
    }

    // =========================================================================
    // PRZEŁĄCZANIE ZAKŁADEK, KATEGORII I ŁADOWANIE KATALOGU
    // =========================================================================

    private fun switchMainTab(newTab: MainTab) {
        if (activeTab == newTab) {
            if (openedPodcastChannel != null) {
                closeOpenedPodcastChannelAndRestoreList()
            } else {
                loadCurrentTabContent(resetScroll = true)
            }
            return
        }

        if (openedPodcastChannel == null) {
            captureCurrentCatalogScrollState()
        } else {
            openedPodcastChannel = null
        }

        activeTab = newTab

        if (newTab == MainTab.SEARCH) {
            chipsScrollView.visibility = View.GONE
            searchBarContainer.visibility = View.VISIBLE
        } else {
            searchBarContainer.visibility = View.GONE
            chipsScrollView.visibility = View.VISIBLE
            MajsterUiUtils.hideKeyboard(this, searchInputEt)
            rebuildCategoryChips()
        }

        updateBottomTabStyles()
        syncSystemBackCallbackState()

        val savedState = catalogScrollMemory[buildCurrentScrollMemoryKey()]
        if (savedState != null && savedState.cachedRows.isNotEmpty() && !isCurrentlyViewingDynamicSubtab()) {
            rowsAdapter.submitRowsAtPosition(
                newRows = savedState.cachedRows,
                scrollIndex = savedState.firstVisiblePos,
                topOffsetPx = savedState.topOffsetPx
            )
            rowsAdapter.notifyDataSetChanged()
        } else {
            loadCurrentTabContent(resetScroll = true)
        }
    }

    private fun updateBottomTabStyles() {
        val classic = isClassicTheme
        if (classic) {
            fun styleClassic(btn: TextView, selected: Boolean) {
                if (selected) {
                    btn.background = K2049ClassicPalette.roundedShape(
                        this,
                        fillHex = "#121A26",
                        strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                        strokeWidthDp = 1.4f,
                        radiusDp = 14f
                    )
                    btn.setTextColor(Color.parseColor(K2049ClassicPalette.ACCENT_AMBER_BRIGHT))
                } else {
                    btn.background = K2049ClassicPalette.roundedShape(
                        this,
                        fillHex = "#0B111B",
                        strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                        strokeWidthDp = 1f,
                        radiusDp = 14f
                    )
                    btn.setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
                }
            }
            styleClassic(tabRadioBtn, activeTab == MainTab.RADIO)
            styleClassic(tabPodcastsBtn, activeTab == MainTab.PODCASTS)
            styleClassic(tabSearchBtn, activeTab == MainTab.SEARCH)
            return
        }

        val density = resources.displayMetrics.density
        fun styleHud(btn: TextView, icon: K2049TabVectorDrawable?, selected: Boolean) {
            if (selected) {
                btn.background = K2049HudFrameDrawable(
                    density = density,
                    fillTopColor = Color.parseColor("#241608"),
                    fillBottomColor = Color.parseColor("#130D06"),
                    strokeColor = Color.parseColor("#FFA726"),
                    glowColor = Color.parseColor(K2049HudPalette.ACCENT_AMBER),
                    bracketColor = Color.parseColor("#FFD54F"),
                    cutDp = 8f,
                    insetDp = 3f,
                    glowStrength = 0.9f,
                    showSideSparks = true
                )
                btn.setTextColor(Color.parseColor(K2049HudPalette.ACCENT_AMBER_BRIGHT))
                btn.setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#AAFF9800"))
                icon?.setTintHex(K2049HudPalette.ACCENT_AMBER_BRIGHT, glowing = true)
            } else {
                btn.background = K2049HudPalette.frame(
                    this,
                    fillTopHex = "#0A1522",
                    fillBottomHex = "#070E18",
                    strokeHex = "#1A4563",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#28A8C4",
                    cutDp = 8f,
                    insetDp = 3f,
                    glowStrength = 0.3f
                )
                btn.setTextColor(Color.parseColor(K2049HudPalette.ACCENT_CYAN_SOFT))
                btn.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                icon?.setTintHex(K2049HudPalette.ACCENT_CYAN_SOFT, glowing = false)
            }
        }
        styleHud(tabRadioBtn, tabRadioIcon, activeTab == MainTab.RADIO)
        styleHud(tabPodcastsBtn, tabPodcastsIcon, activeTab == MainTab.PODCASTS)
        styleHud(tabSearchBtn, tabSearchIcon, activeTab == MainTab.SEARCH)
    }

    private fun rebuildCategoryChips() {
        val classic = isClassicTheme
        val density = resources.displayMetrics.density
        chipsRowLayout.removeAllViews()

        data class ChipSpec(val id: String, val label: String)

        val specs = mutableListOf<ChipSpec>()
        val selectedId = if (activeTab == MainTab.RADIO) {
            specs.add(ChipSpec("fav", if (classic) "★ Ulubione" else "★ ULUBIONE"))
            specs.add(ChipSpec("recent", if (classic) "↺ Ostatnio" else "↺ OSTATNIE"))
            OnlineCatalogRepository.radioCategories.forEach { cat ->
                val title = if (classic) cat.title else cat.title.uppercase(Locale.forLanguageTag("pl-PL"))
                specs.add(ChipSpec(cat.id, title))
            }
            selectedRadioChipId
        } else {
            val offlineCount = MajsterOfflineStore.getAllEntries(this).size
            val offlineLabel = if (offlineCount > 0) {
                if (classic) "⬇ Offline ($offlineCount)" else "⬇ OFFLINE ($offlineCount)"
            } else {
                if (classic) "⬇ Offline" else "⬇ OFFLINE"
            }
            specs.add(ChipSpec("fav", if (classic) "★ Ulubione" else "★ ULUBIONE"))
            specs.add(ChipSpec("offline", offlineLabel))
            specs.add(ChipSpec("recent", if (classic) "↺ Ostatnio" else "↺ OSTATNIE"))
            OnlineCatalogRepository.podcastCategories.forEach { cat ->
                val title = if (classic) cat.title else cat.title.uppercase(Locale.forLanguageTag("pl-PL"))
                specs.add(ChipSpec(cat.id, title))
            }
            selectedPodcastChipId
        }

        var activeChipView: View? = null

        for (spec in specs) {
            val isSelected = (spec.id == selectedId)
            val chipTv = TextView(this).apply {
                text = spec.label
                setSingleLine(true)
                if (classic) {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setPadding(dp(16), dp(9), dp(16), dp(9))
                    if (isSelected) {
                        setTextColor(Color.parseColor("#0B0F17"))
                        background = K2049ClassicPalette.roundedShape(
                            this@MainActivity,
                            fillHex = K2049ClassicPalette.ACCENT_AMBER,
                            radiusDp = 20f
                        )
                    } else {
                        setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
                        background = K2049ClassicPalette.roundedShape(
                            this@MainActivity,
                            fillHex = "#0D1420",
                            strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                            strokeWidthDp = 1f,
                            radiusDp = 20f
                        )
                    }
                } else {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.create("sans-serif-condensed", if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                    letterSpacing = 0.05f
                    setPadding(dp(14), dp(9), dp(14), dp(9))
                    if (isSelected) {
                        setTextColor(Color.parseColor(K2049HudPalette.ACCENT_AMBER_BRIGHT))
                        setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#B0FF9800"))
                        background = K2049HudFrameDrawable(
                            density = density,
                            fillTopColor = Color.parseColor("#251708"),
                            fillBottomColor = Color.parseColor("#140D05"),
                            strokeColor = Color.parseColor("#FFA726"),
                            glowColor = Color.parseColor(K2049HudPalette.ACCENT_AMBER),
                            bracketColor = Color.parseColor("#FFD54F"),
                            cutDp = 6f,
                            insetDp = 3f,
                            glowStrength = 0.85f,
                            outerBrackets = true
                        )
                    } else {
                        setTextColor(Color.parseColor("#CBD5E1"))
                        background = K2049HudPalette.frame(
                            this@MainActivity,
                            fillTopHex = "#0A1421",
                            fillBottomHex = "#070E18",
                            strokeHex = "#1B3B56",
                            glowHex = K2049HudPalette.ACCENT_CYAN,
                            bracketHex = "#246B8E",
                            cutDp = 6f,
                            insetDp = 3f,
                            glowStrength = 0.2f
                        )
                    }
                }

                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = dp(if (classic) 8 else 6)
                }
                setOnClickListener {
                    if (openedPodcastChannel == null) {
                        captureCurrentCatalogScrollState()
                    }
                    if (activeTab == MainTab.RADIO) {
                        selectedRadioChipId = spec.id
                    } else {
                        selectedPodcastChipId = spec.id
                        openedPodcastChannel = null
                    }
                    rebuildCategoryChips()
                    syncSystemBackCallbackState()

                    val targetMemKey = buildCurrentScrollMemoryKey()
                    val mem = catalogScrollMemory[targetMemKey]
                    val isDynamic = isDynamicUnbufferedChip(activeTab, spec.id)
                    if (mem != null && mem.cachedRows.isNotEmpty() && !isDynamic) {
                        rowsAdapter.submitRowsAtPosition(mem.cachedRows, mem.firstVisiblePos, mem.topOffsetPx)
                        rowsAdapter.notifyDataSetChanged()
                    } else {
                        loadCurrentTabContent(resetScroll = true)
                    }
                }
            }
            if (isSelected) activeChipView = chipTv
            chipsRowLayout.addView(chipTv)
        }

        chipsRowLayout.requestLayout()
        activeChipView?.let { target ->
            chipsScrollView.post {
                val scrollX = (target.left - (chipsScrollView.width / 3)).coerceAtLeast(0)
                chipsScrollView.smoothScrollTo(scrollX, 0)
            }
        }
    }

    private fun loadCurrentTabContent(resetScroll: Boolean) {
        contentLoadJob?.cancel()
        when (activeTab) {
            MainTab.RADIO -> loadRadioTabContent(resetScroll)
            MainTab.PODCASTS -> {
                val channel = openedPodcastChannel
                if (channel != null) {
                    loadPodcastChannelEpisodes(channel, resetScroll)
                } else {
                    loadPodcastCategoryContent(resetScroll)
                }
            }
            MainTab.SEARCH -> loadSearchContent(currentSearchQuery, resetScroll)
        }
    }

    private fun loadRadioTabContent(resetScroll: Boolean) {
        val chipId = selectedRadioChipId
        if (chipId == "fav") {
            // Ulubione stacje — całkowicie bez limitu ilości!
            val favs = FavoritesAndRecentsStore.getFavoriteRadios(this)
            val entries = favs.map { item ->
                val catPreset = Catalog.radios.firstOrNull { it.name.equals(item.name, ignoreCase = true) }
                if (catPreset != null) GridTileEntry.PresetRadio(catPreset)
                else GridTileEntry.OnlineRadio(item.name, item.subtitle, item.streamUrl, item.artworkUrl)
            }
            OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, favs.map { it.artworkUrl })
            submitGridTileEntries(
                entries,
                emptyMessage = "Brak ulubionych stacji. Kliknij ☆ na dowolnym kafelku stacji lub odtwarzaczu.",
                resetScroll = resetScroll
            )
            return
        }

        if (chipId == "recent") {
            // Ostatnio słuchane stacje — czytelne 10 najnowszych pozycji
            val recents = FavoritesAndRecentsStore.getRecentRadios(this).take(10)
            val entries = recents.map { item ->
                val catPreset = Catalog.radios.firstOrNull { it.name.equals(item.name, ignoreCase = true) }
                if (catPreset != null) GridTileEntry.PresetRadio(catPreset)
                else GridTileEntry.OnlineRadio(item.name, item.subtitle, item.streamUrl, item.artworkUrl)
            }
            OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, recents.map { it.artworkUrl })
            submitGridTileEntries(entries, emptyMessage = "Brak ostatnio słuchanych stacji.", resetScroll = resetScroll)
            return
        }

        rowsAdapter.submitRows(listOf(UiRow.StatusInfo("Ładowanie polskich stacji radiowych...")), resetScroll = true)

        contentLoadJob = uiScope.launch {
            val stations = OnlineCatalogRepository.getRadiosForCategory(applicationContext, chipId)
            val entries = stations.map { hit ->
                val catPreset = Catalog.radios.firstOrNull { normalizePl(it.name) == normalizePl(hit.name) }
                if (catPreset != null) {
                    GridTileEntry.PresetRadio(catPreset)
                } else {
                    GridTileEntry.OnlineRadio(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl, hit.variants)
                }
            }
            OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, stations.map { it.artworkUrl })
            submitGridTileEntries(entries, emptyMessage = "Nie udało się pobrać stacji w tej kategorii.", resetScroll = resetScroll)
        }
    }

    private fun loadPodcastCategoryContent(resetScroll: Boolean) {
        val chipId = selectedPodcastChipId
        if (chipId == "fav") {
            // Ulubione podcasty — całkowicie bez limitu ilości!
            val favs = FavoritesAndRecentsStore.getFavoritePodcastsList(this)
            OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, favs.map { it.artworkUrl })
            val entries = favs.map { GridTileEntry.PodcastChannel(it) }
            submitGridTileEntries(
                entries,
                emptyMessage = "Brak ulubionych podcastów. Kliknij ☆ na kafelku kanału lub w odtwarzaczu.",
                resetScroll = resetScroll
            )
            return
        }

        if (chipId == "offline") {
            val offlineList = MajsterOfflineStore.getAllEntries(this)
            if (offlineList.isEmpty()) {
                rowsAdapter.submitRows(
                    listOf(
                        UiRow.SectionBanner(
                            title = "Tryb Offline • Bez internetu",
                            subtitle = "Pobierz wybrane odcinki przyciskiem „+ Offline” na liście odcinków"
                        ),
                        UiRow.StatusInfo("Brak pobranych odcinków na dysku. Wejdź w dowolny podcast i kliknij „+ Offline” przy odcinku, aby słuchać bez zasięgu.")
                    ),
                    resetScroll = resetScroll
                )
            } else {
                val totalBytes = MajsterOfflineStore.getTotalStorageBytes(this)
                val rows = ArrayList<UiRow>(offlineList.size + 1)
                rows.add(
                    UiRow.SectionBanner(
                        title = "Dostępne Offline (${offlineList.size})",
                        subtitle = "Zajęte miejsce: ${MajsterOfflineStore.formatSizeMb(totalBytes)} • Działa bez zasięgu sieci"
                    )
                )
                offlineList.forEach { entry -> rows.add(UiRow.OfflineEpisodeCard(entry)) }
                rowsAdapter.submitRows(rows, resetScroll = resetScroll)
            }
            return
        }

        if (chipId == "recent") {
            // Ostatnio słuchane podcasty — 10 najnowszych pozycji (pełna historia postępu zostaje w tle)
            val savedList = PodcastHistoryStore.getAll(this).take(10)
            if (savedList.isEmpty()) {
                rowsAdapter.submitRows(
                    listOf(UiRow.StatusInfo("Brak rozpoczętych odcinków. Wybierz kategorię powyżej, aby posłuchać podcastu.")),
                    resetScroll = resetScroll
                )
            } else {
                OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, savedList.map { it.artworkUrl })
                val rows = ArrayList<UiRow>(savedList.size + 1)
                rows.add(
                    UiRow.SectionBanner(
                        title = "Ostatnio słuchane (${savedList.size})",
                        subtitle = "Kliknij „☰ Odcinki” przy pozycji, aby wejść w pełny spis podcastu"
                    )
                )
                savedList.forEach { rows.add(UiRow.SavedEpisodeCard(it)) }
                rowsAdapter.submitRows(rows, resetScroll = resetScroll)
            }
            return
        }

        rowsAdapter.submitRows(listOf(UiRow.StatusInfo("Ładowanie polskich podcastów z kategorii...")), resetScroll = true)

        contentLoadJob = uiScope.launch {
            val channels = OnlineCatalogRepository.getPodcastsForCategory(applicationContext, chipId)
            OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, channels.map { it.artworkUrl })
            val entries = channels.map { GridTileEntry.PodcastChannel(it) }
            submitGridTileEntries(entries, emptyMessage = "Brak podcastów w tej kategorii.", resetScroll = resetScroll)
        }
    }

    private fun loadPodcastChannelEpisodes(preset: PodcastPreset, resetScroll: Boolean) {
        val offlineForPod = MajsterOfflineStore.getEntriesForPodcast(this, preset.name).size
        val subWithOffline = if (offlineForPod > 0) {
            "⬇ $offlineForPod offline • ${preset.subtitle}"
        } else {
            preset.subtitle
        }

        val banner = UiRow.SectionBanner(
            title = preset.name,
            subtitle = subWithOffline,
            showBackToCategories = true,
            podcastForFavToggle = preset
        )

        val cachedEps = MajsterEpisodeUiCache.getInstantCachedEpisodes(this, preset)
        if (cachedEps.isNotEmpty()) {
            val instantRows = ArrayList<UiRow>(cachedEps.size + 1)
            instantRows.add(banner)
            cachedEps.forEachIndexed { idx, ep ->
                instantRows.add(UiRow.EpisodeCard(preset, ep, idx))
            }
            rowsAdapter.submitRows(instantRows, resetScroll = resetScroll)
            if (MajsterUiUtils.hasActiveInternet(this)) {
                OnlineArtworkCache.prefetchUrlsInBackground(
                    applicationContext,
                    listOf(preset.artworkUrl) + cachedEps.take(35).map { it.artworkUrl }
                )
            }
        } else {
            rowsAdapter.submitRows(
                listOf(banner, UiRow.StatusInfo("Pobieranie listy odcinków ${preset.name}...")),
                resetScroll = true
            )
        }

        contentLoadJob = uiScope.launch {
            val freshEps = withContext(Dispatchers.IO) {
                RadioCommander.fetchPodcastEpisodesList(preset, maxCount = 65)
            }
            if (openedPodcastChannel?.name != preset.name) return@launch

            if (freshEps.isNotEmpty()) {
                MajsterEpisodeUiCache.saveInstantCachedEpisodes(this@MainActivity, preset, freshEps)
                if (MajsterUiUtils.hasActiveInternet(this@MainActivity)) {
                    OnlineArtworkCache.prefetchUrlsInBackground(
                        applicationContext,
                        listOf(preset.artworkUrl) + freshEps.take(40).map { it.artworkUrl }
                    )
                }
                if (cachedEps.isEmpty() || freshEps.first().audioUrl != cachedEps.first().audioUrl || freshEps.size != cachedEps.size) {
                    val nowOffline = MajsterOfflineStore.getEntriesForPodcast(this@MainActivity, preset.name).size
                    val countSub = buildString {
                        append("${freshEps.size} odcinków")
                        if (nowOffline > 0) append(" • ⬇ $nowOffline offline")
                        if (preset.subtitle.isNotBlank()) append(" • ${preset.subtitle}")
                    }
                    val updatedRows = ArrayList<UiRow>(freshEps.size + 1)
                    updatedRows.add(
                        UiRow.SectionBanner(
                            title = preset.name,
                            subtitle = countSub,
                            showBackToCategories = true,
                            podcastForFavToggle = preset
                        )
                    )
                    freshEps.forEachIndexed { idx, ep ->
                        updatedRows.add(UiRow.EpisodeCard(preset, ep, idx))
                    }
                    rowsAdapter.submitRows(updatedRows, resetScroll = cachedEps.isEmpty())
                }
            } else if (cachedEps.isEmpty()) {
                rowsAdapter.submitRows(
                    listOf(banner, UiRow.StatusInfo("Brak połączenia z siecią i brak zapisanych odcinków Offline dla „${preset.name}”.")),
                    resetScroll = false
                )
            }
        }
    }

    private fun loadSearchContent(rawQuery: String, resetScroll: Boolean) {
        val opened = openedPodcastChannel
        if (opened != null) {
            loadPodcastChannelEpisodes(opened, resetScroll)
            return
        }

        val q = rawQuery.trim()
        if (q.length < 2) {
            val starterEntries = Catalog.radios.take(6).map { GridTileEntry.PresetRadio(it) } +
                Catalog.podcasts.take(6).map { GridTileEntry.PodcastChannel(it) }
            val rows = mutableListOf<UiRow>(
                UiRow.SectionBanner("Wyszukiwarka 2049", "Wpisz nazwę polskiej stacji lub podcastu powyżej")
            )
            rows.addAll(MajsterUiUtils.pairIntoTwoColumns(starterEntries))
            rowsAdapter.submitRows(rows, resetScroll = resetScroll)
            return
        }

        rowsAdapter.submitRows(listOf(UiRow.StatusInfo("Szukam „$q” w polskich stacjach i podcastach...")), resetScroll = true)

        contentLoadJob = uiScope.launch {
            val norm = normalizePl(q)

            val localRadios = Catalog.radios.filter { r ->
                normalizePl(r.name).contains(norm) || r.keywords.any { it.contains(norm) }
            }
            val onlineRadios = withContext(Dispatchers.IO) {
                RadioCommander.searchRadioBrowserStations(q, limit = 14)
            }
            val localPods = Catalog.podcasts.filter { p ->
                normalizePl(p.name).contains(norm) || p.keywords.any { it.contains(norm) }
            }
            val onlinePods = withContext(Dispatchers.IO) {
                OnlineCatalogRepository.searchItunesPodcastsOnline(q, limit = 16, strictPolishOnly = true)
            }

            val radioEntries = mutableListOf<GridTileEntry>()
            val seenR = HashSet<String>()
            localRadios.forEach { r ->
                if (seenR.add(normalizePl(r.name))) radioEntries.add(GridTileEntry.PresetRadio(r))
            }
            onlineRadios.forEach { h ->
                if (seenR.add(normalizePl(h.name))) {
                    radioEntries.add(GridTileEntry.OnlineRadio(h.name, h.subtitle, h.streamUrl, h.artworkUrl, h.variants))
                }
            }

            val podEntries = mutableListOf<GridTileEntry>()
            val seenP = HashSet<String>()
            localPods.forEach { p ->
                if (seenP.add(normalizePl(p.name))) podEntries.add(GridTileEntry.PodcastChannel(p))
            }
            onlinePods.forEach { p ->
                if (seenP.add(normalizePl(p.name))) podEntries.add(GridTileEntry.PodcastChannel(p))
            }

            OnlineArtworkCache.prefetchUrlsInBackground(
                applicationContext,
                onlineRadios.map { it.artworkUrl } + onlinePods.map { it.artworkUrl }
            )

            val outRows = mutableListOf<UiRow>()
            if (radioEntries.isNotEmpty()) {
                outRows.add(UiRow.SectionBanner("Stacje Radiowe (${radioEntries.size})", "Kliknij kafelek, aby uruchomić • ☆ dodaje do Ulubionych"))
                outRows.addAll(MajsterUiUtils.pairIntoTwoColumns(radioEntries))
            }
            if (podEntries.isNotEmpty()) {
                outRows.add(UiRow.SectionBanner("Polskie Podcasty (${podEntries.size})", "Kliknij kafelek, aby zobaczyć spis odcinków"))
                outRows.addAll(MajsterUiUtils.pairIntoTwoColumns(podEntries))
            }
            if (outRows.isEmpty()) {
                outRows.add(UiRow.StatusInfo("Brak wyników dla zapytania „$q”."))
            }
            rowsAdapter.submitRows(outRows, resetScroll = resetScroll)
        }
    }

    private fun submitGridTileEntries(entries: List<GridTileEntry>, emptyMessage: String, resetScroll: Boolean) {
        if (entries.isEmpty()) {
            rowsAdapter.submitRows(listOf(UiRow.StatusInfo(emptyMessage)), resetScroll = resetScroll)
        } else {
            rowsAdapter.submitRows(MajsterUiUtils.pairIntoTwoColumns(entries), resetScroll = resetScroll)
        }
    }

    private fun playOnlineStationDirectly(entry: GridTileEntry.OnlineRadio) {
        RadioCommander.playOnlineRadioDirect(
            name = entry.name,
            subtitle = entry.subtitle,
            streamUrl = entry.streamUrl,
            artworkUrl = entry.artworkUrl,
            speakConfirm = false
        )
        invalidateDynamicListsMemory()
        if (activeTab == MainTab.RADIO && selectedRadioChipId == "recent") {
            loadRadioTabContent(resetScroll = false)
        }
    }

    // =========================================================================
    // AKCJE OFFLINE I OZNACZANIA ODCINKA JAKO UKOŃCZONY (✓)
    // =========================================================================

    private fun handleEpisodeOfflineActionClick(podcast: PodcastPreset, ep: EpisodeItem) {
        val url = ep.audioUrl.trim()
        if (url.isBlank()) return

        when {
            MajsterOfflineStore.isDownloading(url) -> {
                MajsterOfflineStore.cancelDownload(this, url)
                Toast.makeText(this, "Anulowano pobieranie odcinka.", Toast.LENGTH_SHORT).show()
                rowsAdapter.refreshVisibleEpisodeCardsLive()
            }
            MajsterOfflineStore.isDownloaded(this, url) -> {
                val entry = MajsterOfflineStore.getEntry(this, url)
                val sizeStr = if (entry != null) " (${MajsterOfflineStore.formatSizeMb(entry.fileSizeBytes)})" else ""
                AlertDialog.Builder(this)
                    .setTitle("Odcinek dostępny Offline$sizeStr")
                    .setMessage("Czy chcesz usunąć pobrany plik z pamięci telefonu?\n\n„${ep.title}”")
                    .setPositiveButton("Usuń z Offline") { d, _ ->
                        MajsterOfflineStore.deleteEpisode(this, url)
                        Toast.makeText(this, "Usunięto plik Offline.", Toast.LENGTH_SHORT).show()
                        d.dismiss()
                    }
                    .setNegativeButton("Zostaw", null)
                    .show()
            }
            else -> {
                OnlineCatalogRepository.registerPodcast(podcast)
                val epWithArt = if (ep.artworkUrl.isNotBlank()) ep else ep.copy(artworkUrl = podcast.artworkUrl)
                MajsterOfflineStore.startDownload(
                    this,
                    podcast.name,
                    epWithArt,
                    podcast.artworkUrl,
                    podcast.accentHex
                )
                Toast.makeText(this, "Pobieram do pamięci Offline: ${ep.title.take(42)}...", Toast.LENGTH_SHORT).show()
                rowsAdapter.refreshVisibleEpisodeCardsLive()
            }
        }
    }

    private fun toggleEpisodeCompletedManual(podcast: PodcastPreset, ep: EpisodeItem) {
        val currentlyDone = PodcastHistoryStore.isEpisodeCompleted(this, ep.audioUrl, ep.title)
        if (currentlyDone) {
            PodcastHistoryStore.markEpisodeUnplayed(this, ep.audioUrl, ep.title)
            Toast.makeText(this, "Oznaczono jako nieodsłuchany", Toast.LENGTH_SHORT).show()
        } else {
            PodcastHistoryStore.markEpisodeCompleted(
                context = this,
                podcastName = podcast.name,
                ep = ep,
                accentHex = podcast.accentHex,
                fallbackArtworkUrl = podcast.artworkUrl
            )
            Toast.makeText(this, "Oznaczono jako ukończony ✓", Toast.LENGTH_SHORT).show()
        }

        invalidateDynamicListsMemory()
        if (activeTab == MainTab.PODCASTS && openedPodcastChannel == null && selectedPodcastChipId == "recent") {
            loadPodcastCategoryContent(resetScroll = false)
        } else {
            rowsAdapter.refreshVisibleEpisodeCardsLive()
        }
    }

    // =========================================================================
    // SYNCHRONIZACJA HUD, MINI-ODTWARZACZA, JOI ORAZ UPRAWNIEŃ
    // =========================================================================

    private fun wireCoreAndJoiCallbacks() {
        RadioCommander.onStateChanged = {
            syncAllPlayerAndHudViews()
        }
        RadioCommander.onProgressTick = { _, _ ->
            updateTimelineOnly()
            if (::rowsAdapter.isInitialized) {
                rowsAdapter.refreshVisibleEpisodeCardsLive()
            }
        }
        OnlineArtworkCache.onArtworkCached = { readyUrl ->
            val refreshAction = {
                MajsterArtworkBinder.refreshVisibleArtworkForUrl(
                    context = this,
                    readyUrl = readyUrl,
                    miniArtIv = if (::miniArtIv.isInitialized) miniArtIv else null,
                    fullArtIv = null,
                    listView = if (::contentListView.isInitialized) contentListView else null
                )
                OnlineArtworkCache.getInstantBitmap(applicationContext, readyUrl)?.let { bmp ->
                    fullPlayerController.refreshArtworkIfMatching(readyUrl, bmp)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) refreshAction()
            else mainHandler.post { refreshAction() }
        }

        JoiAssistant.onStateChanged = {
            syncJoiHudState()
        }
        JoiAssistant.onTranscriptChanged = { txt ->
            joiDrawerController.onTranscriptUpdated(txt)
        }
        JoiAssistant.onVisualizerLevel = { level, speaking ->
            val active = JoiAssistant.isListening || speaking
            joiDrawerController.pushVisualizerLevel(level, speaking)
            if (::topJoiLensBtn.isInitialized) {
                topJoiLensBtn.setActivityLevel(level, active)
            }
            fullPlayerController.setJoiActivityLevel(level, active)
        }
        JoiAssistant.onAutoCloseDrawerRequested = {
            joiDrawerController.onAutoCloseRequested()
        }
    }

    private fun registerUiBroadcasts() {
        val filter = IntentFilter().apply {
            addAction(RadioCommander.ACTION_UI_UPDATE)
            addAction("pl.majsterradio.VOICE_GUARD_CHANGED")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(uiBroadcastReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(uiBroadcastReceiver, filter)
        }
    }

    private fun syncAllPlayerAndHudViews() {
        if (!::guardToggleBtn.isInitialized || !::miniPlayPauseBtn.isInitialized) return

        val classic = isClassicTheme
        syncJoiHudState()

        val guardActive = VoiceGuardService.guardEnabled
        if (classic) {
            if (guardActive) {
                guardToggleBtn.text = "● TŁO"
                guardToggleBtn.setTextColor(Color.parseColor("#081018"))
                guardToggleBtn.background = K2049ClassicPalette.roundedShape(
                    this,
                    fillHex = K2049ClassicPalette.ACCENT_CYAN,
                    radiusDp = 20f
                )
            } else {
                guardToggleBtn.text = "○ TŁO"
                guardToggleBtn.setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
                guardToggleBtn.background = K2049ClassicPalette.roundedShape(
                    this,
                    fillHex = "#0E1623",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 20f
                )
            }
        } else {
            if (guardActive) {
                guardToggleBtn.text = "● TŁO"
                guardToggleBtn.setTextColor(Color.parseColor("#E0F7FA"))
                guardToggleBtn.setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#B500DCEB"))
                guardToggleBtn.background = K2049HudPalette.frame(
                    this,
                    fillTopHex = "#0E364A",
                    fillBottomHex = "#082130",
                    strokeHex = "#00F0FF",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#A5F3FC",
                    cutDp = 7f,
                    insetDp = 2.5f,
                    glowStrength = 0.9f
                )
            } else {
                guardToggleBtn.text = "TŁO"
                guardToggleBtn.setTextColor(Color.parseColor(K2049HudPalette.ACCENT_CYAN_SOFT))
                guardToggleBtn.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                guardToggleBtn.background = K2049HudPalette.frame(
                    this,
                    fillTopHex = "#0A1826",
                    fillBottomHex = "#07111C",
                    strokeHex = "#1E6082",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = K2049HudPalette.ACCENT_CYAN,
                    cutDp = 7f,
                    insetDp = 2.5f,
                    glowStrength = 0.45f
                )
            }
        }

        val isPlaying = RadioCommander.isPlaying
        miniPlayPauseBtn.setPlayingState(isPlaying)
        miniSpectrumView?.setPlaybackActive(isPlaying && !fullPlayerController.isVisible)

        val isFav = RadioCommander.isCurrentItemFavorite(this)
        miniStarBtn.text = if (isFav) "★" else "☆"

        val podcastMode = RadioCommander.isPodcastMode
        miniEpisodesBtn.visibility = if (podcastMode) View.VISIBLE else View.GONE
        val artUrl = RadioCommander.currentArtworkUrl

        if (podcastMode) {
            val pod = RadioCommander.currentPodcastPreset
            val ep = RadioCommander.currentEpisode
            val podName = pod?.name ?: RadioCommander.currentStationTitle
            val epTitle = ep?.title ?: RadioCommander.statusDetail
            val isOfflineNow = MajsterUiUtils.isCurrentEpisodeOffline(this)

            miniTitleTv.text = epTitle
            val remMs = (RadioCommander.getDurationMs() - RadioCommander.getPositionMs()).coerceAtLeast(0L)
            miniSubTv.text = buildString {
                if (isOfflineNow) append("⬇ ")
                append(podName)
                if (remMs >= 60_000L) append(" • ${PodcastHistoryStore.formatRemainingTimePl(remMs)}")
            }

            MajsterArtworkBinder.bindArtworkFast(this, uiScope, miniArtIv, artUrl, "POD_PLAYER_$podName") {
                if (pod != null) CarArtGenerator.getPodcastLogoBytes(pod)
                else CarArtGenerator.getOnlineStationFallbackBytes(podName)
            }
        } else {
            val stTitle = RadioCommander.currentStationTitle
            val stSub = RadioCommander.currentStationSubtitle

            miniTitleTv.text = stTitle
            miniSubTv.text = RadioCommander.liveRdsTrack.ifBlank { stSub }

            val presetMatch = Catalog.radios.firstOrNull { it.name.equals(stTitle, ignoreCase = true) }
            MajsterArtworkBinder.bindArtworkFast(this, uiScope, miniArtIv, artUrl, "RAD_PLAYER_$stTitle") {
                if (presetMatch != null) CarArtGenerator.getRadioLogoBytes(presetMatch)
                else CarArtGenerator.getOnlineStationFallbackBytes(stTitle)
            }
        }

        fullPlayerController.syncPlayerState()

        val activeSig = "${RadioCommander.isPodcastMode}|${RadioCommander.isPlaying}|${RadioCommander.currentStationTitle}|${RadioCommander.currentEpisode?.audioUrl.orEmpty()}"
        if (activeSig != lastSyncedActiveSignature) {
            lastSyncedActiveSignature = activeSig
            invalidateDynamicListsMemory()

            val viewingRecentNow = openedPodcastChannel == null && (
                (activeTab == MainTab.RADIO && selectedRadioChipId == "recent") ||
                    (activeTab == MainTab.PODCASTS && selectedPodcastChipId == "recent")
                )
            if (viewingRecentNow) {
                loadCurrentTabContent(resetScroll = false)
            } else if (::rowsAdapter.isInitialized && rowsAdapter.count > 0) {
                rowsAdapter.notifyDataSetChanged()
            }
        }

        updateTimelineOnly()
    }

    private fun updateTimelineOnly() {
        if (!::miniProgressFill.isInitialized || !::miniProgressRest.isInitialized) return

        if (RadioCommander.isPodcastMode) {
            val pos = RadioCommander.getPositionMs()
            val dur = RadioCommander.getDurationMs()
            val pct = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
            val fillWeight = (pct / 10f).coerceIn(0f, 100f)

            (miniProgressFill.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.weight = fillWeight
                miniProgressFill.layoutParams = lp
            }
            (miniProgressRest.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.weight = (100f - fillWeight).coerceAtLeast(0f)
                miniProgressRest.layoutParams = lp
            }

            val podName = RadioCommander.currentPodcastPreset?.name ?: RadioCommander.currentStationTitle
            val remMs = (dur - pos).coerceAtLeast(0L)
            val offPrefix = if (MajsterUiUtils.isCurrentEpisodeOffline(this)) "⬇ " else ""
            miniSubTv.text = if (dur > 0L && remMs >= 60_000L) {
                "$offPrefix$podName • ${PodcastHistoryStore.formatRemainingTimePl(remMs)}"
            } else {
                "$offPrefix$podName"
            }
        } else {
            (miniProgressFill.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.weight = if (RadioCommander.isPlaying) 100f else 0f
                miniProgressFill.layoutParams = lp
            }
            (miniProgressRest.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.weight = if (RadioCommander.isPlaying) 0f else 100f
                miniProgressRest.layoutParams = lp
            }
        }

        fullPlayerController.updateTimeline()
    }

    private fun syncJoiHudState() {
        val active = JoiAssistant.isListening || JoiAssistant.isSpeaking
        if (::topJoiLensBtn.isInitialized) {
            topJoiLensBtn.setActiveState(active)
        }
        fullPlayerController.setJoiActiveState(active)
        joiDrawerController.syncState()
    }

    private fun setSettingsModalVisible(visible: Boolean) {
        settingsModalVisible = visible
        if (visible) {
            settingsModalView.rebuildModalContent(currentUiTheme)
            settingsModalView.visibility = View.VISIBLE
        } else {
            settingsModalView.visibility = View.GONE
            joiDrawerController.syncLearningBar()
            syncAllPlayerAndHudViews()
        }
        syncSystemBackCallbackState()
    }

    private fun toggleBackgroundVoiceGuard() {
        if (VoiceGuardService.guardEnabled) {
            stopService(Intent(this, VoiceGuardService::class.java))
            VoiceGuardService.guardEnabled = false
            syncAllPlayerAndHudViews()
            return
        }

        val needed = mutableListOf<String>()
        if (!MajsterJoiUiBridge.hasRecordAudioPermission(this)) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), MajsterJoiUiBridge.REQ_AUDIO_PERM_GUARD)
            return
        }
        startGuardForegroundServiceCompat()
    }

    private fun startGuardForegroundServiceCompat() {
        val intent = Intent(this, VoiceGuardService::class.java)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
        }
        mainHandler.postDelayed({ syncAllPlayerAndHudViews() }, 250L)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        // Obsługa zgody na telemetrię GPS dla ekranu Android Auto HUD (km/h + m n.p.m.)
        if (requestCode == 2052) {
            if (MajsterCarTelemetryAndBookmarks.hasLocationPermission(this)) {
                if (MajsterCarCoPilotEngine.isCarSessionConnected || RadioCommander.isCarUiMode(this)) {
                    MajsterCarTelemetryAndBookmarks.startCarTelemetryIfPermitted(this)
                }
                Toast.makeText(
                    this,
                    "🛰 Telemetria GPS dla Android Auto HUD włączona!",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    this,
                    "Brak zgody GPS — okładka HUD w aucie nie pokaże prędkości i wysokości n.p.m.",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        val audioGranted = MajsterJoiUiBridge.hasRecordAudioPermission(this)
        if (!audioGranted) {
            Toast.makeText(this, "Wymagane uprawnienie mikrofonu dla asystentki Joi.", Toast.LENGTH_SHORT).show()
            return
        }
        when (requestCode) {
            MajsterJoiUiBridge.REQ_AUDIO_PERM_JOI -> {
                val closeAfter = !MajsterJoiUiBridge.isLearningModeActive(this)
                JoiAssistant.startManualListen(this, closeAfter)
            }
            MajsterJoiUiBridge.REQ_AUDIO_PERM_GUARD -> {
                startGuardForegroundServiceCompat()
            }
            MajsterJoiUiBridge.REQ_AUDIO_PERM_VOICE_ID -> {
                if (settingsModalVisible) {
                    settingsModalView.rebuildModalContent(currentUiTheme)
                }
                Toast.makeText(this, "Uprawnienie mikrofonu przyznane — kliknij nagrywanie próbki.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun dp(value: Int): Int = MajsterUiUtils.dp(this, value)
    private fun dpF(value: Float): Float = MajsterUiUtils.dpF(this, value)
}
