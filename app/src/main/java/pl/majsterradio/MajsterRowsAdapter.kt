package pl.majsterradio

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * Wyspecjalizowany adapter głównej listy 2049:
 * - obsługuje 2-kolumnową siatkę stacji radiowych i kanałów podcastów z bezpośrednią gwiazdką ★/☆
 *   na każdym kafelku (dodawanie/usuwanie z Ulubionych jednym dotknięciem z dowolnej kategorii i wyszukiwarki),
 * - renderuje karty odcinków RSS, Historii oraz pamięci Offline z paskami postępu i przyciskami akcji,
 * - odświeża widoczne karty i gwiazdki na żywo (0 ms bez gubienia pozycji przewijania ListView).
 */
class MajsterRowsAdapter(
    private val context: Context,
    private val listViewProvider: () -> ListView?,
    private val isClassicThemeProvider: () -> Boolean,
    private val isChannelCurrentlyOpened: (String) -> Boolean,
    private val onOpenPodcastChannel: (PodcastPreset) -> Unit,
    private val onClosePodcastChannel: () -> Unit,
    private val onPlayOnlineStation: (GridTileEntry.OnlineRadio) -> Unit,
    private val onEpisodeOfflineClick: (PodcastPreset, EpisodeItem) -> Unit,
    private val onToggleEpisodeCompleted: (PodcastPreset, EpisodeItem) -> Unit,
    private val onFavoriteChanged: () -> Unit,
    private val bindArtwork: (ImageView, String, String, () -> ByteArray) -> Unit
) : BaseAdapter() {

    private val rows = ArrayList<UiRow>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun dp(value: Int): Int = K2049ClassicPalette.dp(context, value)
    private fun dpF(value: Float): Float = K2049ClassicPalette.dpF(context, value)

    fun snapshotRows(): List<UiRow> = ArrayList(rows)

    fun submitRows(newRows: List<UiRow>, resetScroll: Boolean) {
        val applyUpdate = {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
            val lv = listViewProvider()
            if (lv != null) {
                if (resetScroll && rows.isNotEmpty()) {
                    lv.setSelection(0)
                }
                lv.invalidateViews()
                lv.requestLayout()
                lv.postInvalidateOnAnimation()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) applyUpdate()
        else mainHandler.post { applyUpdate() }
    }

    fun submitRowsAtPosition(newRows: List<UiRow>, scrollIndex: Int, topOffsetPx: Int) {
        val applyUpdate = {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
            val lv = listViewProvider()
            if (lv != null) {
                if (rows.isNotEmpty()) {
                    val safeIndex = scrollIndex.coerceIn(0, rows.size - 1)
                    lv.setSelectionFromTop(safeIndex, topOffsetPx)
                    lv.post {
                        if (rows.isNotEmpty()) {
                            lv.setSelectionFromTop(safeIndex.coerceIn(0, rows.size - 1), topOffsetPx)
                        }
                    }
                }
                lv.invalidateViews()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) applyUpdate()
        else mainHandler.post { applyUpdate() }
    }

    /**
     * Odświeża w 0 ms zarówno paski postępu widocznych odcinków, jak i stan gwiazdek ★/☆
     * oraz obramowań aktywnej stacji na wszystkich widocznych kafelkach.
     */
    fun refreshVisibleEpisodeCardsLive() {
        val lv = listViewProvider() ?: return
        for (i in 0 until lv.childCount) {
            val child = lv.getChildAt(i) ?: continue
            when (val tagObj = child.tag) {
                is EpisodeRowHolder -> {
                    val boundPod = tagObj.boundPodcast ?: continue
                    val boundEp = tagObj.boundEpisode ?: continue
                    updateEpisodeHolderDynamicState(tagObj, boundPod, boundEp, tagObj.boundSavedOverride)
                }
                is TwoTileHolder -> {
                    tagObj.left.boundEntry?.let { refreshSingleTileDynamicState(tagObj.left, it) }
                    tagObj.right.boundEntry?.let { refreshSingleTileDynamicState(tagObj.right, it) }
                }
            }
        }
    }

    override fun getCount(): Int = rows.size
    override fun getItem(position: Int): UiRow = rows[position]
    override fun getItemId(position: Int): Long = position.toLong()
    override fun getViewTypeCount(): Int = 4

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is UiRow.TwoColumnTiles -> 0
        is UiRow.EpisodeCard, is UiRow.SavedEpisodeCard, is UiRow.OfflineEpisodeCard -> 1
        is UiRow.SectionBanner -> 2
        is UiRow.StatusInfo -> 3
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        return when (val item = rows[position]) {
            is UiRow.TwoColumnTiles -> bindTwoColumnRow(item, convertView)
            is UiRow.EpisodeCard -> bindEpisodeRow(
                podcast = item.podcast,
                ep = item.episode,
                savedProgress = null,
                offlineEntry = null,
                showSeriesJumpBtn = false,
                convertView = convertView
            )
            is UiRow.SavedEpisodeCard -> {
                val s = item.saved
                val offEntry = MajsterOfflineStore.getEntry(context, s.audioUrl)
                val pod = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
                    context = context,
                    podcastName = s.podcastName,
                    fallbackArtworkUrl = s.artworkUrl.ifBlank { offEntry?.artworkUrl.orEmpty() },
                    fallbackRssUrl = offEntry?.rssUrl.orEmpty(),
                    fallbackItunesId = offEntry?.itunesId.orEmpty()
                )
                val ep = offEntry?.toEpisodeItem() ?: EpisodeItem(
                    title = s.episodeTitle,
                    audioUrl = s.audioUrl,
                    pubDate = "Ostatnio słuchane",
                    durationLabel = if (s.durationMs > 0L) "${s.durationMs / 60_000L} min" else "",
                    description = "",
                    durationMs = s.durationMs,
                    artworkUrl = s.artworkUrl
                )
                bindEpisodeRow(
                    podcast = pod,
                    ep = ep,
                    savedProgress = s,
                    offlineEntry = offEntry,
                    showSeriesJumpBtn = true,
                    convertView = convertView
                )
            }
            is UiRow.OfflineEpisodeCard -> {
                val e = item.entry
                val pod = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
                    context = context,
                    podcastName = e.podcastName,
                    fallbackArtworkUrl = e.artworkUrl,
                    fallbackRssUrl = e.rssUrl,
                    fallbackItunesId = e.itunesId
                )
                bindEpisodeRow(
                    podcast = pod,
                    ep = e.toEpisodeItem(),
                    savedProgress = null,
                    offlineEntry = e,
                    showSeriesJumpBtn = true,
                    convertView = convertView
                )
            }
            is UiRow.SectionBanner -> bindBannerRow(item, convertView)
            is UiRow.StatusInfo -> bindStatusRow(item, convertView)
        }
    }

    private fun isEntryCurrentlyActive(entry: GridTileEntry): Boolean = when (entry) {
        is GridTileEntry.PresetRadio -> !RadioCommander.isPodcastMode &&
            RadioCommander.currentStationTitle.equals(entry.preset.name, ignoreCase = true)
        is GridTileEntry.OnlineRadio -> !RadioCommander.isPodcastMode &&
            RadioCommander.currentStationTitle.equals(entry.name, ignoreCase = true)
        is GridTileEntry.PodcastChannel -> RadioCommander.isPodcastMode &&
            (RadioCommander.currentPodcastPreset?.name ?: RadioCommander.currentStationTitle)
                .equals(entry.preset.name, ignoreCase = true)
    }

    private fun isEntryFavorite(entry: GridTileEntry): Boolean = when (entry) {
        is GridTileEntry.PresetRadio -> FavoritesAndRecentsStore.isRadioFavorite(context, entry.preset.name)
        is GridTileEntry.OnlineRadio -> FavoritesAndRecentsStore.isRadioFavorite(context, entry.name)
        is GridTileEntry.PodcastChannel -> FavoritesAndRecentsStore.isPodcastFavorite(context, entry.preset.name)
    }

    private fun toggleEntryFavorite(entry: GridTileEntry): Boolean {
        val nowFav = when (entry) {
            is GridTileEntry.PresetRadio -> FavoritesAndRecentsStore.toggleFavoriteRadio(context, entry.preset)
            is GridTileEntry.OnlineRadio -> FavoritesAndRecentsStore.toggleFavoriteRadio(
                context = context,
                name = entry.name,
                subtitle = entry.subtitle,
                streamUrl = entry.streamUrl,
                artworkUrl = entry.artworkUrl
            )
            is GridTileEntry.PodcastChannel -> FavoritesAndRecentsStore.toggleFavoritePodcast(context, entry.preset)
        }
        RadioCommander.onAutoCatalogChanged?.invoke()
        RadioCommander.notifyUiState(context)
        refreshVisibleEpisodeCardsLive()
        onFavoriteChanged()
        return nowFav
    }

    private fun bindTwoColumnRow(row: UiRow.TwoColumnTiles, convertView: View?): View {
        val holder: TwoTileHolder
        val root: LinearLayout
        if (convertView != null && convertView.tag is TwoTileHolder) {
            root = convertView as LinearLayout
            holder = convertView.tag as TwoTileHolder
        } else {
            root = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val leftCard = createCompactTileCard()
            val rightCard = createCompactTileCard()
            leftCard.root.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(4)
            }
            rightCard.root.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(4)
            }
            root.addView(leftCard.root)
            root.addView(rightCard.root)
            holder = TwoTileHolder(leftCard, rightCard)
            root.tag = holder
        }

        populateCompactTile(holder.left, row.left)
        if (row.right != null) {
            holder.right.root.visibility = View.VISIBLE
            populateCompactTile(holder.right, row.right)
        } else {
            holder.right.boundEntry = null
            holder.right.root.visibility = View.INVISIBLE
            holder.right.root.setOnClickListener(null)
            holder.right.favStarTv.setOnClickListener(null)
        }
        return root
    }

    private fun createCompactTileCard(): SingleTileRefs {
        val classic = isClassicThemeProvider()
        val density = context.resources.displayMetrics.density

        val idleDrawable: Drawable = if (classic) {
            K2049ClassicPalette.roundedShape(
                context,
                fillHex = K2049ClassicPalette.BG_CARD,
                strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                strokeWidthDp = 1f,
                radiusDp = 16f
            )
        } else {
            K2049HudFrameDrawable(
                density = density,
                fillTopColor = Color.parseColor("#0D1A2B"),
                fillBottomColor = Color.parseColor("#08101C"),
                strokeColor = Color.parseColor("#1B4463"),
                glowColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                bracketColor = Color.parseColor("#24C4DC"),
                cutDp = 9f,
                insetDp = 2.5f,
                glowStrength = 0.45f,
                showPlusCrosshair = true
            )
        }

        val activeDrawable: Drawable = if (classic) {
            K2049ClassicPalette.roundedShape(
                context,
                fillHex = "#182130",
                strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                strokeWidthDp = 1.4f,
                radiusDp = 16f
            )
        } else {
            K2049HudFrameDrawable(
                density = density,
                fillTopColor = Color.parseColor("#21170B"),
                fillBottomColor = Color.parseColor("#0E131D"),
                strokeColor = Color.parseColor("#FFA726"),
                glowColor = Color.parseColor(K2049HudPalette.ACCENT_AMBER),
                bracketColor = Color.parseColor("#FFD54F"),
                cutDp = 9f,
                insetDp = 2.5f,
                glowStrength = 0.85f,
                showPlusCrosshair = true
            )
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(8), dp(if (classic) 10 else 9))
            background = idleDrawable
            minimumHeight = dp(if (classic) 76 else 80)
        }

        val iv: ImageView
        if (classic) {
            iv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = K2049ClassicPalette.roundedShape(context, "#1A2436", radiusDp = 12f)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply {
                    rightMargin = dp(9)
                }
            }
            card.addView(iv)
        } else {
            val artBox = FrameLayout(context).apply {
                setPadding(dp(2), dp(2), dp(2), dp(2))
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = "#122438",
                    strokeHex = "#226085",
                    strokeWidthDp = 1f,
                    radiusDp = 11f
                )
                layoutParams = LinearLayout.LayoutParams(dp(50), dp(50)).apply {
                    rightMargin = dp(8)
                }
            }
            iv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = K2049ClassicPalette.roundedShape(context, "#152234", radiusDp = 9f)
                clipToOutline = true
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            artBox.addView(iv)
            card.addView(artBox)
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val titleTv = TextView(context).apply {
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (classic) 14f else 13.2f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val favStarTv = TextView(context).apply {
            text = "☆"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            gravity = Gravity.CENTER
            setPadding(dp(6), 0, dp(2), dp(4))
        }

        headerRow.addView(titleTv)
        headerRow.addView(favStarTv)

        val subTv = TextView(context).apply {
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (classic) 11.2f else 10.6f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2)
            }
        }

        val badgeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            visibility = if (classic) View.GONE else View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(3)
            }
        }
        val signalBarsView = K2049MiniSignalBarsView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(9)).apply {
                rightMargin = dp(5)
            }
        }
        val badgeTv = TextView(context).apply {
            text = "● LIVE"
            setTextColor(Color.parseColor(K2049HudPalette.ACCENT_AMBER_BRIGHT))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            letterSpacing = 0.06f
            setSingleLine(true)
        }
        badgeRow.addView(signalBarsView)
        badgeRow.addView(badgeTv)

        textCol.addView(headerRow)
        textCol.addView(subTv)
        textCol.addView(badgeRow)
        card.addView(textCol)

        return SingleTileRefs(
            root = card,
            artIv = iv,
            titleTv = titleTv,
            favStarTv = favStarTv,
            subTv = subTv,
            signalBarsView = signalBarsView,
            badgeTv = badgeTv,
            idleBg = idleDrawable,
            activeBg = activeDrawable
        )
    }

    private fun refreshSingleTileDynamicState(refs: SingleTileRefs, entry: GridTileEntry) {
        val classic = isClassicThemeProvider()
        val isActive = isEntryCurrentlyActive(entry)
        val isFav = isEntryFavorite(entry)

        refs.root.background = if (isActive) refs.activeBg else refs.idleBg
        refs.favStarTv.text = if (isFav) "★" else "☆"
        refs.favStarTv.setTextColor(
            Color.parseColor(
                when {
                    isFav && classic -> K2049ClassicPalette.ACCENT_AMBER
                    isFav -> K2049HudPalette.ACCENT_AMBER_BRIGHT
                    else -> "#64748B"
                }
            )
        )

        if (entry is GridTileEntry.PresetRadio || entry is GridTileEntry.OnlineRadio) {
            refs.badgeTv.text = if (isActive && RadioCommander.isPlaying) "● ON AIR" else "● LIVE"
        }
    }

    private fun populateCompactTile(refs: SingleTileRefs, entry: GridTileEntry) {
        val classic = isClassicThemeProvider()
        refs.boundEntry = entry
        refreshSingleTileDynamicState(refs, entry)

        refs.favStarTv.setOnClickListener {
            toggleEntryFavorite(entry)
        }
        refs.root.setOnLongClickListener {
            toggleEntryFavorite(entry)
            true
        }

        when (entry) {
            is GridTileEntry.PresetRadio -> {
                val r = entry.preset
                refs.titleTv.text = r.name
                refs.subTv.text = r.subtitle
                refs.subTv.setTextColor(Color.parseColor(if (classic) "#64748B" else "#94A3B8"))
                refs.signalBarsView.visibility = View.GONE
                bindArtwork(refs.artIv, r.artworkUrl, "R_${r.name}") {
                    CarArtGenerator.getRadioLogoBytes(r)
                }
                refs.root.setOnClickListener {
                    RadioCommander.playRadioPreset(r, speakConfirm = false)
                }
            }
            is GridTileEntry.OnlineRadio -> {
                refs.titleTv.text = entry.name
                refs.subTv.text = entry.subtitle.ifBlank { if (classic) "Polska • Live" else "Polska • 128 KBPS" }
                refs.subTv.setTextColor(Color.parseColor(if (classic) "#64748B" else "#94A3B8"))
                refs.signalBarsView.visibility = View.GONE
                bindArtwork(refs.artIv, entry.artworkUrl, "OR_${entry.name}") {
                    CarArtGenerator.getOnlineStationFallbackBytes(entry.name)
                }
                refs.root.setOnClickListener {
                    onPlayOnlineStation(entry)
                }
            }
            is GridTileEntry.PodcastChannel -> {
                val p = entry.preset
                val offCount = MajsterOfflineStore.getEntriesForPodcast(context, p.name).size
                refs.titleTv.text = p.name
                refs.subTv.text = if (offCount > 0) "⬇ $offCount offline • ${p.subtitle}" else p.subtitle
                refs.subTv.setTextColor(
                    Color.parseColor(
                        if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                    )
                )
                refs.signalBarsView.visibility = View.VISIBLE
                refs.badgeTv.text = if (offCount > 0) "⬇ OFFLINE" else "● ODCINKI"
                bindArtwork(refs.artIv, p.artworkUrl, "P_${p.name}") {
                    CarArtGenerator.getPodcastLogoBytes(p)
                }
                refs.root.setOnClickListener {
                    onOpenPodcastChannel(p)
                }
            }
        }
    }

    private fun bindEpisodeRow(
        podcast: PodcastPreset,
        ep: EpisodeItem,
        savedProgress: SavedProgress?,
        offlineEntry: OfflineEpisodeEntry?,
        showSeriesJumpBtn: Boolean,
        convertView: View?
    ): View {
        val classic = isClassicThemeProvider()
        val density = context.resources.displayMetrics.density
        val holder: EpisodeRowHolder
        val card: LinearLayout

        if (convertView != null && convertView.tag is EpisodeRowHolder) {
            card = convertView as LinearLayout
            holder = convertView.tag as EpisodeRowHolder
        } else {
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val innerIdleBg: Drawable = if (classic) {
                K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = K2049ClassicPalette.BG_CARD,
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 18f
                )
            } else {
                K2049HudFrameDrawable(
                    density = density,
                    fillTopColor = Color.parseColor("#0C1828"),
                    fillBottomColor = Color.parseColor("#08101C"),
                    strokeColor = Color.parseColor("#1B4463"),
                    glowColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                    bracketColor = Color.parseColor("#24C4DC"),
                    cutDp = 11f,
                    insetDp = 3f,
                    glowStrength = 0.45f,
                    showPlusCrosshair = true
                )
            }
            val innerActiveBg: Drawable = if (classic) {
                K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = "#182232",
                    strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                    strokeWidthDp = 1.4f,
                    radiusDp = 18f
                )
            } else {
                K2049HudFrameDrawable(
                    density = density,
                    fillTopColor = Color.parseColor("#1F160B"),
                    fillBottomColor = Color.parseColor("#0C121D"),
                    strokeColor = Color.parseColor("#FFA726"),
                    glowColor = Color.parseColor(K2049HudPalette.ACCENT_AMBER),
                    bracketColor = Color.parseColor("#FFD54F"),
                    cutDp = 11f,
                    insetDp = 3f,
                    glowStrength = 0.8f,
                    showPlusCrosshair = true
                )
            }

            val inner = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(14), dp(14), dp(12))
                background = innerIdleBg
            }

            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }

            val artIv: ImageView
            if (classic) {
                artIv = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = K2049ClassicPalette.roundedShape(context, "#1A2536", radiusDp = 12f)
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(dp(74), dp(74)).apply {
                        rightMargin = dp(12)
                    }
                }
                topRow.addView(artIv)
            } else {
                val artSocket = FrameLayout(context).apply {
                    setPadding(dp(3), dp(3), dp(3), dp(3))
                    background = K2049HudFrameDrawable(
                        density = density,
                        fillTopColor = Color.parseColor("#0E1A2A"),
                        fillBottomColor = Color.parseColor("#09111D"),
                        strokeColor = Color.parseColor("#246B8E"),
                        glowColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                        bracketColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                        cutDp = 5f,
                        insetDp = 1.5f,
                        glowStrength = 0.35f,
                        outerBrackets = true
                    )
                    layoutParams = LinearLayout.LayoutParams(dp(74), dp(74)).apply {
                        rightMargin = dp(12)
                    }
                }
                artIv = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = K2049ClassicPalette.roundedShape(context, "#162336", radiusDp = 8f)
                    clipToOutline = true
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                artSocket.addView(artIv)
                topRow.addView(artSocket)
            }

            val titleCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val epTitleTv = TextView(context).apply {
                setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.8f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                if (!classic) setPadding(0, 0, dp(8), 0)
            }
            val showTv = TextView(context).apply {
                setTextColor(
                    Color.parseColor(
                        if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                    )
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(3)
                }
            }
            titleCol.addView(epTitleTv)
            titleCol.addView(showTv)
            topRow.addView(titleCol)
            inner.addView(topRow)

            val descTv = TextView(context).apply {
                setTextColor(Color.parseColor(if (classic) K2049ClassicPalette.TEXT_SECONDARY else "#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(dp(2).toFloat(), 1.05f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(9)
                }
            }
            inner.addView(descTv)

            val statusProgressRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(9)
                    bottomMargin = dp(8)
                }
            }
            val metaTv = TextView(context).apply {
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val progressBar = EpisodeInlineProgressView(context).apply {
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(dp(84), dp(8)).apply {
                    leftMargin = dp(9)
                }
            }
            statusProgressRow.addView(metaTv)
            statusProgressRow.addView(progressBar)
            inner.addView(statusProgressRow)

            val actionsRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val offlineBtn = EpisodeOfflineBadgeView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(30)
                ).apply {
                    rightMargin = dp(6)
                }
            }

            val markPlayedBtn = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
                gravity = Gravity.CENTER
                setSingleLine(true)
                setPadding(dp(9), dp(5), dp(9), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = dp(6)
                }
            }

            val seriesBtn = TextView(context).apply {
                text = "☰ Odcinki"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
                setTextColor(Color.parseColor(K2049HudPalette.ACCENT_AMBER_BRIGHT))
                gravity = Gravity.CENTER
                setSingleLine(true)
                setPadding(dp(9), dp(5), dp(9), dp(5))
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = "#241709",
                    strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                    strokeWidthDp = 1f,
                    radiusDp = 12f
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val spacer = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            }

            val playBtn = K2049EpisodePlayButtonView(context, classicStyle = classic).apply {
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            }

            actionsRow.addView(offlineBtn)
            actionsRow.addView(markPlayedBtn)
            actionsRow.addView(seriesBtn)
            actionsRow.addView(spacer)
            actionsRow.addView(playBtn)
            inner.addView(actionsRow)

            outer.addView(inner)
            card = outer
            holder = EpisodeRowHolder(
                innerCard = inner,
                artIv = artIv,
                showTv = showTv,
                epTitleTv = epTitleTv,
                descTv = descTv,
                metaTv = metaTv,
                progressBar = progressBar,
                offlineBtn = offlineBtn,
                markPlayedBtn = markPlayedBtn,
                seriesBtn = seriesBtn,
                playBtn = playBtn,
                idleBg = innerIdleBg,
                activeBg = innerActiveBg
            )
            outer.tag = holder
        }

        holder.boundPodcast = podcast
        holder.boundEpisode = ep
        holder.boundSavedOverride = savedProgress

        holder.showTv.text = if (showSeriesJumpBtn) "${podcast.name} ›" else podcast.name
        holder.epTitleTv.text = ep.title
        if (ep.description.isNotBlank()) {
            holder.descTv.text = ep.description
            holder.descTv.visibility = View.VISIBLE
        } else {
            holder.descTv.visibility = View.GONE
        }

        holder.seriesBtn.visibility = if (showSeriesJumpBtn) View.VISIBLE else View.GONE
        holder.seriesBtn.setOnClickListener {
            onOpenPodcastChannel(podcast)
        }
        holder.showTv.setOnClickListener {
            if (!isChannelCurrentlyOpened(podcast.name)) {
                onOpenPodcastChannel(podcast)
            }
        }

        holder.offlineBtn.setOnClickListener {
            onEpisodeOfflineClick(podcast, ep)
        }
        holder.markPlayedBtn.setOnClickListener {
            onToggleEpisodeCompleted(podcast, ep)
        }

        updateEpisodeHolderDynamicState(holder, podcast, ep, savedProgress)

        val artUrl = ep.artworkUrl.ifBlank { podcast.artworkUrl }
        bindArtwork(holder.artIv, artUrl, "EP_${podcast.name}") {
            CarArtGenerator.getPodcastLogoBytes(podcast)
        }

        val playClick = View.OnClickListener {
            val isCurrentEpNow = RadioCommander.isPodcastMode &&
                RadioCommander.currentEpisode?.audioUrl == ep.audioUrl
            when {
                isCurrentEpNow -> RadioCommander.togglePlayPause(context)
                offlineEntry != null -> RadioCommander.playPodcastEpisode(
                    podcast,
                    offlineEntry.toEpisodeItem(),
                    autoResume = true,
                    speakConfirm = false
                )
                savedProgress != null -> RadioCommander.resumeSavedPodcast(savedProgress, speakConfirm = false)
                else -> RadioCommander.playPodcastEpisode(podcast, ep, autoResume = true, speakConfirm = false)
            }
        }
        holder.playBtn.setOnClickListener(playClick)
        holder.innerCard.setOnClickListener(playClick)
        holder.innerCard.setOnLongClickListener {
            onToggleEpisodeCompleted(podcast, ep)
            true
        }

        return card
    }

    private fun updateEpisodeHolderDynamicState(
        holder: EpisodeRowHolder,
        @Suppress("UNUSED_PARAMETER") podcast: PodcastPreset,
        ep: EpisodeItem,
        savedOverride: SavedProgress?
    ) {
        val classic = isClassicThemeProvider()
        val isCurrentEp = RadioCommander.isPodcastMode &&
            RadioCommander.currentEpisode?.audioUrl == ep.audioUrl

        holder.innerCard.background = if (isCurrentEp) holder.activeBg else holder.idleBg
        holder.playBtn.setPlayingEpisodeState(isCurrentEp && RadioCommander.isPlaying, isCurrentEp)

        val livePosMs = if (isCurrentEp) RadioCommander.getPositionMs() else -1L
        val liveDurMs = if (isCurrentEp) RadioCommander.getDurationMs() else -1L

        val stored = PodcastHistoryStore.getForEpisode(context, ep.audioUrl, ep.title) ?: savedOverride
        val effPosMs = if (livePosMs > 0L) livePosMs else (stored?.positionMs ?: 0L)
        val effDurMs = when {
            liveDurMs > 0L -> liveDurMs
            (stored?.durationMs ?: 0L) > 0L -> stored!!.durationMs
            else -> ep.durationMs
        }

        val isCompleted = (stored?.isCompleted == true && !isCurrentEp) ||
            PodcastHistoryStore.isPositionConsideredCompleted(effPosMs, effDurMs)

        val progressFraction = when {
            isCompleted -> 1f
            effDurMs > 0L && effPosMs > 0L -> (effPosMs.toFloat() / effDurMs.toFloat()).coerceIn(0f, 1f)
            effPosMs > 15_000L -> 0.08f
            else -> 0f
        }

        val isDownloaded = MajsterOfflineStore.isDownloaded(context, ep.audioUrl)
        val isDownloading = MajsterOfflineStore.isDownloading(ep.audioUrl)
        val dlPct = MajsterOfflineStore.getDownloadProgress(ep.audioUrl) ?: 0
        val offlineEntry = if (isDownloaded) MajsterOfflineStore.getEntry(context, ep.audioUrl) else null

        val sb = SpannableStringBuilder()
        if (ep.pubDate.isNotBlank()) {
            sb.append(formatShortEpisodePubDate(ep.pubDate))
        }

        when {
            isCompleted -> {
                if (sb.isNotEmpty()) sb.append(" • ")
                val startDone = sb.length
                sb.append("Ukończono ✓")
                sb.setSpan(
                    ForegroundColorSpan(Color.parseColor("#4ADE80")),
                    startDone,
                    sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            effPosMs >= 5_000L -> {
                if (sb.isNotEmpty()) sb.append(" • ")
                val remMs = (effDurMs - effPosMs).coerceAtLeast(0L)
                val startRem = sb.length
                if (effDurMs > 0L && remMs > 0L) {
                    sb.append(PodcastHistoryStore.formatRemainingTimePl(remMs))
                } else {
                    sb.append("wznów od ${(effPosMs / 60_000L).coerceAtLeast(1L)} min")
                }
                sb.setSpan(
                    ForegroundColorSpan(Color.parseColor(if (classic) "#F8FAFC" else "#E2E8F0")),
                    startRem,
                    sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            ep.durationLabel.isNotBlank() -> {
                if (sb.isNotEmpty()) sb.append(" • ")
                sb.append(ep.durationLabel)
            }
        }

        if (isDownloaded && offlineEntry != null) {
            if (sb.isNotEmpty()) sb.append(" • ")
            val startOff = sb.length
            sb.append("⬇ ${MajsterOfflineStore.formatSizeMb(offlineEntry.fileSizeBytes)}")
            sb.setSpan(
                ForegroundColorSpan(Color.parseColor("#38BDF8")),
                startOff,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        if (sb.isEmpty()) sb.append("Podcast • Polska")
        holder.metaTv.text = sb

        if (!isCompleted && progressFraction > 0.005f) {
            holder.progressBar.visibility = View.VISIBLE
            holder.progressBar.setProgressFraction(
                fraction = progressFraction,
                accentColor = Color.parseColor(if (isCurrentEp) "#FFB74D" else "#F8FAFC")
            )
        } else {
            holder.progressBar.visibility = View.GONE
        }

        holder.offlineBtn.bindState(
            downloaded = isDownloaded,
            downloading = isDownloading,
            progressPct = dlPct,
            classic = classic
        )

        if (isCompleted) {
            holder.markPlayedBtn.text = "✓ Odsłuchane"
            holder.markPlayedBtn.setTextColor(Color.parseColor("#4ADE80"))
            holder.markPlayedBtn.background = K2049ClassicPalette.roundedShape(
                context,
                fillHex = "#0B261A",
                strokeHex = "#22C55E",
                strokeWidthDp = 1f,
                radiusDp = 12f
            )
        } else {
            holder.markPlayedBtn.text = "✓ Oznacz"
            holder.markPlayedBtn.setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            holder.markPlayedBtn.background = K2049ClassicPalette.roundedShape(
                context,
                fillHex = if (classic) "#0D1522" else "#0A1523",
                strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                strokeWidthDp = 1f,
                radiusDp = 12f
            )
        }
    }

    private fun bindBannerRow(banner: UiRow.SectionBanner, convertView: View?): View {
        val classic = isClassicThemeProvider()
        val box = (convertView as? LinearLayout)?.takeIf { it.tag == "BANNER_ROW" }
            ?: LinearLayout(context).apply {
                tag = "BANNER_ROW"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = if (classic) {
                    K2049ClassicPalette.roundedShape(
                        context,
                        fillHex = "#0E1726",
                        strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                        strokeWidthDp = 1f,
                        radiusDp = 14f
                    )
                } else {
                    K2049HudPalette.frame(
                        context,
                        fillTopHex = "#0D1A2B",
                        fillBottomHex = "#08111D",
                        strokeHex = "#1E4D6E",
                        glowHex = K2049HudPalette.ACCENT_CYAN,
                        bracketHex = K2049HudPalette.ACCENT_CYAN,
                        cutDp = 9f,
                        insetDp = 3f,
                        glowStrength = 0.5f
                    )
                }
            }
        box.removeAllViews()

        if (banner.showBackToCategories) {
            val backBtn = TextView(context).apply {
                text = "← Wróć"
                setTextColor(
                    Color.parseColor(
                        if (classic) "#0B0F17" else K2049HudPalette.ACCENT_AMBER_BRIGHT
                    )
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                if (!classic) {
                    setShadowLayer(dpF(6f), 0f, 0f, Color.parseColor("#99FF9800"))
                }
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = if (classic) {
                    K2049ClassicPalette.roundedShape(context, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 12f)
                } else {
                    K2049HudPalette.frame(
                        context,
                        fillTopHex = "#291807",
                        fillBottomHex = "#150D05",
                        strokeHex = "#FFA726",
                        glowHex = K2049HudPalette.ACCENT_AMBER,
                        bracketHex = "#FFD54F",
                        cutDp = 7f,
                        insetDp = 2f,
                        glowStrength = 0.7f
                    )
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = dp(10)
                }
                setOnClickListener {
                    onClosePodcastChannel()
                }
            }
            box.addView(backBtn)
        }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(context).apply {
            text = banner.title
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (banner.subtitle.isNotBlank()) {
            col.addView(TextView(context).apply {
                text = banner.subtitle
                setTextColor(
                    Color.parseColor(
                        if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                    )
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        box.addView(col)

        banner.podcastForFavToggle?.let { pod ->
            val isFav = FavoritesAndRecentsStore.isPodcastFavorite(context, pod.name)
            val favBtn = TextView(context).apply {
                text = if (isFav) "★" else "☆"
                setTextColor(
                    Color.parseColor(
                        if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                    )
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                if (!classic) {
                    setShadowLayer(dpF(8f), 0f, 0f, Color.parseColor("#B0FF9800"))
                }
                setPadding(dp(10), dp(2), dp(6), dp(2))
                setOnClickListener {
                    val nowFav = FavoritesAndRecentsStore.toggleFavoritePodcast(context, pod)
                    text = if (nowFav) "★" else "☆"
                    RadioCommander.onAutoCatalogChanged?.invoke()
                    onFavoriteChanged()
                }
            }
            box.addView(favBtn)
        }

        return box
    }

    private fun bindStatusRow(status: UiRow.StatusInfo, convertView: View?): View {
        val classic = isClassicThemeProvider()
        val tv = (convertView as? TextView)?.takeIf { it.tag == "STATUS_ROW" }
            ?: TextView(context).apply {
                tag = "STATUS_ROW"
                setTextColor(
                    Color.parseColor(
                        if (classic) K2049ClassicPalette.TEXT_SECONDARY else K2049HudPalette.ACCENT_CYAN_SOFT
                    )
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(36), dp(20), dp(36))
            }
        tv.text = status.message
        return tv
    }

    private fun formatShortEpisodePubDate(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val noDayName = trimmed.substringAfter(", ", trimmed)
        val tokens = noDayName.split(Regex("\\s+")).filter { it.isNotBlank() }
        return if (tokens.size >= 3 && tokens[0].all { it.isDigit() }) {
            "${tokens[0]} ${tokens[1]} ${tokens[2]}"
        } else {
            trimmed.take(16)
        }
    }

    private class SingleTileRefs(
        val root: LinearLayout,
        val artIv: ImageView,
        val titleTv: TextView,
        val favStarTv: TextView,
        val subTv: TextView,
        val signalBarsView: View,
        val badgeTv: TextView,
        val idleBg: Drawable,
        val activeBg: Drawable,
        var boundEntry: GridTileEntry? = null
    )

    private class TwoTileHolder(
        val left: SingleTileRefs,
        val right: SingleTileRefs
    )

    private class EpisodeRowHolder(
        val innerCard: LinearLayout,
        val artIv: ImageView,
        val showTv: TextView,
        val epTitleTv: TextView,
        val descTv: TextView,
        val metaTv: TextView,
        val progressBar: EpisodeInlineProgressView,
        val offlineBtn: EpisodeOfflineBadgeView,
        val markPlayedBtn: TextView,
        val seriesBtn: TextView,
        val playBtn: K2049EpisodePlayButtonView,
        val idleBg: Drawable,
        val activeBg: Drawable,
        var boundPodcast: PodcastPreset? = null,
        var boundEpisode: EpisodeItem? = null,
        var boundSavedOverride: SavedProgress? = null
    )
}
