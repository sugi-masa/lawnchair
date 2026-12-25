package app.lawnchair.folderhome

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.os.UserManager
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.lawnchair.launcherNullable
import com.android.launcher3.CellLayout
import com.android.launcher3.Launcher
import com.android.launcher3.LauncherAppState
import com.android.launcher3.LauncherSettings.Favorites.CONTAINER_DESKTOP
import com.android.launcher3.LauncherSettings.Favorites.CONTAINER_HOTSEAT
import com.android.launcher3.LauncherState
import com.android.launcher3.R
import com.android.launcher3.model.BgDataModel
import com.android.launcher3.model.data.AppInfo
import com.android.launcher3.model.data.FolderInfo
import com.android.launcher3.model.data.ItemInfo
import com.android.launcher3.model.data.ItemInfoWithIcon
import com.android.launcher3.model.data.WorkspaceData
import com.android.launcher3.touch.ItemClickHandler
import com.android.launcher3.util.Executors
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.function.Predicate
import kotlin.math.abs

/**
 * Full-screen layer for the Folder Home state: the space hub, and the only home
 * surface of the launcher.
 *
 * The upper zone is a three-page glass carousel (clock and battery, space
 * summary, dock summary) paging horizontally inside the zone only. The lower
 * zone shows one card per
 * folder in the model under a section header, six cards (2 columns x 3 rows)
 * per page, paging horizontally inside the zone only.
 *
 * There is no gesture out of the hub into the workspace: this view covers
 * the whole screen, so it owns the swipe-up gesture itself and opens All
 * Apps (see [onInterceptTouchEvent]); everything else returns here.
 *
 * Tapping a card cross-zooms to the folder layer ([FolderPagesView]), which
 * pages through the same folders one per page. The launcher state stays
 * FOLDER_HOME throughout; the two layers are modes of this view, switched by
 * [openFolder] and [closeFolderPage], and the system back action is routed
 * back here by a back-press handler registered by the launcher. A glass dock
 * stays fixed over both layers; its center button toggles between the hub and
 * the most recently viewed folder.
 */
class FolderHomeView
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {
    private val folderPager = FolderHubPager(context)
    private val emptyLabel = TextView(context)
    private val widgetPager = FolderHubPager(context)
    private val widgetDots = LinearLayout(context)
    private val widgetClock = TextView(context)
    private val widgetDate = TextView(context)
    private val widgetBatteryChip = TextView(context)
    private val widgetSpacesChip = TextView(context)
    private val widgetSpacesSummary = TextView(context)
    private val widgetDockSummary = TextView(context)
    private val hubCountBadge = TextView(context)
    private val hubDots = LinearLayout(context)
    private val newFolderButton = TextView(context)
    private val layoutButton = TextView(context)
    private val prevPageButton = TextView(context)
    private val nextPageButton = TextView(context)

    private lateinit var hubRoot: LinearLayout
    private val folderPages = FolderPagesView(context)
    private val dockRoot = LinearLayout(context)

    private var currentEntries: List<FolderEntry> = emptyList()
    private var dockEntries: List<ItemInfoWithIcon> = emptyList()
    private var totalFolders = 0
    private var refreshQueued = false
    private var refreshPending = false

    private var entriesSignature: String? = null
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var swipeUpTriggered = false
    private val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop

    private var openFolderId = NO_FOLDER_ID
    private var lastFolderId = NO_FOLDER_ID
    private var layerFraction = 0f
    private var layerAnimator: ValueAnimator? = null

    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockTicker =
        object : Runnable {
            override fun run() {
                updateClock()
                clockHandler.postDelayed(this, delayToNextMinuteMs())
            }
        }

    private val modelCallbacks =
        object : BgDataModel.Callbacks {
            override fun bindCompleteModel(
                itemIdMap: WorkspaceData,
                isBindingSync: Boolean,
            ) {
                requestRefresh()
            }

            override fun bindItemsAdded(items: List<ItemInfo>) {
                requestRefresh()
            }

            override fun bindItemsUpdated(updates: Set<ItemInfo>) {
                requestRefresh()
            }

            override fun bindWorkspaceComponentsRemoved(matcher: Predicate<ItemInfo?>) {
                requestRefresh()
            }
        }

    init {
        isClickable = true
        isFocusable = true
        setBackgroundColor(SCRIM_COLOR)
        contentDescription = context.getString(R.string.folder_home_title)

        hubRoot =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(
                    dp(HORIZONTAL_PADDING_DP),
                    dp(TOP_PADDING_DP),
                    dp(HORIZONTAL_PADDING_DP),
                    dp(DOCK_RESERVED_BOTTOM_DP),
                )
            }

        // Widget zone: a header row (label and page dots) over a three-page
        // glass carousel. The dots track the settled carousel page.
        val widgetZone =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
        val widgetHeader =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        val widgetLabel =
            TextView(context).apply {
                text = context.getString(R.string.folder_home_widgets_label)
                setTextColor(Color.WHITE)
                alpha = SECONDARY_TEXT_ALPHA
                setTextSize(TypedValue.COMPLEX_UNIT_SP, SECTION_LABEL_TEXT_SIZE_SP)
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = LABEL_LETTER_SPACING
            }
        widgetHeader.addView(widgetLabel)
        widgetHeader.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
        widgetDots.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        widgetHeader.addView(widgetDots)
        widgetZone.addView(widgetHeader)

        widgetPager.onPageChangeListener = { updateWidgetDots() }
        widgetPager.setPages(
            listOf(
                createClockWidgetPage(),
                createSummaryWidgetPage(
                    R.string.folder_home_widget_spaces_title,
                    widgetSpacesSummary,
                ),
                createSummaryWidgetPage(
                    R.string.folder_home_widget_dock_title,
                    widgetDockSummary,
                ),
            ),
            0,
        )
        updateWidgetDots()
        updateWidgetSummaries()
        // The carousel keeps the card height the single card had, so the
        // widget zone stays compact and the folder section gets the rest of
        // the screen.
        widgetZone.addView(
            widgetPager,
            LinearLayout
                .LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(WIDGET_CARD_MIN_HEIGHT_DP),
                ).apply {
                    topMargin = dp(HEADER_MARGIN_TOP_DP)
                },
        )
        hubRoot.addView(
            widgetZone,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Folder section: a header row (title, space count badge, page arrows
        // and dots) over the paging card grid.
        val folderSection =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
        val folderHeader =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        val hubTitle =
            TextView(context).apply {
                text = context.getString(R.string.folder_home_hub_title)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, HUB_TITLE_TEXT_SIZE_SP)
                typeface = Typeface.DEFAULT_BOLD
            }
        folderHeader.addView(hubTitle)
        hubCountBadge.apply {
            background = badgeBackground()
            setTextColor(withAlpha(Color.WHITE, BADGE_TEXT_ALPHA))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, BADGE_TEXT_SIZE_SP)
            val paddingH = dp(BADGE_PADDING_H_DP)
            val paddingV = dp(BADGE_PADDING_V_DP)
            setPadding(paddingH, paddingV, paddingH, paddingV)
        }
        folderHeader.addView(
            hubCountBadge,
            LinearLayout
                .LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(BADGE_MARGIN_START_DP)
                },
        )
        folderHeader.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
        configurePageButton(
            layoutButton,
            LAYOUT_GLYPH,
            R.string.folder_home_layout_menu,
        ) {
            showLayoutMenu()
        }
        folderHeader.addView(
            layoutButton,
            LinearLayout.LayoutParams(dp(PAGE_BUTTON_SIZE_DP), dp(PAGE_BUTTON_SIZE_DP)).apply {
                marginEnd = dp(DOTS_MARGIN_H_DP)
            },
        )
        configurePageButton(
            newFolderButton,
            NEW_FOLDER_GLYPH,
            R.string.folder_home_create_folder,
        ) {
            showCreateFolderDialog()
        }
        folderHeader.addView(
            newFolderButton,
            LinearLayout.LayoutParams(dp(PAGE_BUTTON_SIZE_DP), dp(PAGE_BUTTON_SIZE_DP)).apply {
                marginEnd = dp(DOTS_MARGIN_H_DP)
            },
        )
        configurePageButton(prevPageButton, PREV_PAGE_GLYPH, R.string.folder_home_prev_page) {
            folderPager.goToPage(folderPager.currentPage - 1)
        }
        folderHeader.addView(
            prevPageButton,
            LinearLayout.LayoutParams(dp(PAGE_BUTTON_SIZE_DP), dp(PAGE_BUTTON_SIZE_DP)),
        )
        hubDots.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        folderHeader.addView(
            hubDots,
            LinearLayout
                .LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(DOTS_MARGIN_H_DP)
                    marginEnd = dp(DOTS_MARGIN_H_DP)
                },
        )
        configurePageButton(nextPageButton, NEXT_PAGE_GLYPH, R.string.folder_home_next_page) {
            folderPager.goToPage(folderPager.currentPage + 1)
        }
        folderHeader.addView(
            nextPageButton,
            LinearLayout.LayoutParams(dp(PAGE_BUTTON_SIZE_DP), dp(PAGE_BUTTON_SIZE_DP)),
        )
        folderSection.addView(folderHeader)

        val folderZone = FrameLayout(context)
        folderZone.addView(
            folderPager,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        emptyLabel.apply {
            text = context.getString(R.string.folder_home_no_folders)
            setTextColor(Color.WHITE)
            alpha = SECONDARY_TEXT_ALPHA
            setTextSize(TypedValue.COMPLEX_UNIT_SP, EMPTY_TEXT_SIZE_SP)
            gravity = Gravity.CENTER
            visibility = View.GONE
            // The empty state is itself the create affordance, so a first
            // folder does not depend on finding the header "+" button.
            isClickable = true
            contentDescription = context.getString(R.string.folder_home_create_folder)
            val emptyPadding = dp(EMPTY_PADDING_DP)
            setPadding(emptyPadding, emptyPadding, emptyPadding, emptyPadding)
            applyPressFeedback()
            setOnClickListener { showCreateFolderDialog() }
        }
        folderZone.addView(
            emptyLabel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            },
        )
        folderSection.addView(
            folderZone,
            LinearLayout
                .LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(FOLDER_GRID_HEIGHT_DP),
                ).apply {
                    topMargin = dp(HEADER_MARGIN_TOP_DP)
                },
        )
        // Keep the folder cards in the lower thumb zone instead of stretching
        // them over every remaining pixel below the widget card.
        hubRoot.addView(
            View(context),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        hubRoot.addView(
            folderSection,
            LinearLayout
                .LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(ZONE_GAP_DP)
                },
        )

        folderPager.onPageChangeListener = { updateHubHeader() }
        updateHubHeader()
        updateClock()

        addView(hubRoot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // The folder layer sits on top of the hub and is only revealed by the
        // cross-zoom transition; it starts hidden at its zoomed-out scale.
        folderPages.visibility = View.GONE
        folderPages.alpha = 0f
        folderPages.scaleX = FOLDER_LAYER_START_SCALE
        folderPages.scaleY = FOLDER_LAYER_START_SCALE
        folderPages.translationY = dp(FOLDER_LAYER_START_TRANSLATION_DP).toFloat()
        folderPages.setPadding(
            dp(HORIZONTAL_PADDING_DP),
            dp(TOP_PADDING_DP),
            dp(HORIZONTAL_PADDING_DP),
            dp(DOCK_RESERVED_BOTTOM_DP),
        )
        folderPages.onBackRequested = { closeFolderPage() }
        folderPages.onAppLongPressed = { entry, item -> showAppEditMenu(entry, item) }
        addView(folderPages, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // The dock is common to both layers and stays fixed while they cross.
        dockRoot.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = dockBackground()
            val padding = dp(DOCK_PADDING_DP)
            setPadding(padding, padding, padding, padding)
            elevation = dp(DOCK_ELEVATION_DP).toFloat()
        }
        rebuildDock()
        addView(
            dockRoot,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
                marginStart = dp(DOCK_MARGIN_H_DP)
                marginEnd = dp(DOCK_MARGIN_H_DP)
                bottomMargin = dp(DOCK_MARGIN_BOTTOM_DP)
            },
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        LauncherAppState.getInstance(context).model.addCallbacks(modelCallbacks)
        requestRefresh()
        updateClock()
        clockHandler.postDelayed(clockTicker, delayToNextMinuteMs())
    }

    override fun onDetachedFromWindow() {
        clockHandler.removeCallbacks(clockTicker)
        LauncherAppState.getInstance(context).model.removeCallbacks(modelCallbacks)
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Consume everything not handled by children so touches never leak to the
        // workspace below. A swipe up that was intercepted below opens All
        // Apps once; the rest of that gesture is swallowed here.
        if (event.actionMasked == MotionEvent.ACTION_MOVE && swipeUpTriggered) {
            return true
        }
        if (
            event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            swipeUpTriggered = false
        }
        return true
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        // While the two layers cross-animate, swallow touches so nothing lands
        // on a half-faded layer.
        if (layerAnimator?.isRunning == true) {
            // Keep the swipe origin fresh so the tail of a gesture that
            // started during the transition cannot read as a swipe up.
            swipeDownX = event.x
            swipeDownY = event.y
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeDownX = event.x
                swipeDownY = event.y
                swipeUpTriggered = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (isSwipeUp(event)) {
                    swipeUpTriggered = true
                    openAllApps()
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> swipeUpTriggered = false
        }
        return false
    }

    /**
     * Whether this move is a deliberate swipe up: mostly vertical, upward,
     * and long enough not to be a tap or the start of horizontal paging
     * (the pagers lock the horizontal axis and disallow interception once
     * they start dragging). In the folder layer, a page that can still
     * scroll keeps the gesture for its own scrolling; All Apps opens only
     * once the page is scrolled to its end.
     */
    private fun isSwipeUp(event: MotionEvent): Boolean {
        if (swipeUpTriggered) return false
        val dx = event.x - swipeDownX
        val dy = event.y - swipeDownY
        if (dy > -maxOf(touchSlopPx * 2, dp(SWIPE_UP_THRESHOLD_DP))) return false
        if (abs(dy) < abs(dx) * SWIPE_UP_AXIS_RATIO) return false
        if (isInFolderMode() && folderPages.canScrollCurrentPageFurther()) return false
        return true
    }

    /** Whether the folder layer is currently open over the hub. */
    fun isInFolderMode(): Boolean = openFolderId != NO_FOLDER_ID

    /**
     * Returns from the folder layer to the hub with the zoom-out transition.
     * Called by the folder layer's back button and by the launcher's
     * back-press handler for the system back action.
     */
    fun closeFolderPage() {
        if (!isInFolderMode()) return
        // Bring the hub back on the page holding the folder last viewed, and
        // remember it so the dock center button can reopen the same folder.
        val lastIndex = folderPages.currentFolderIndex
        if (lastIndex >= 0) {
            lastFolderId = currentEntries[lastIndex].info.id
            folderPager.goToPage(lastIndex / FOLDERS_PER_PAGE)
        }
        openFolderId = NO_FOLDER_ID
        rebuildDock()
        animateLayers(opening = false)
    }

    /** Dock center button: folder layer to hub, hub back to the last folder. */
    private fun toggleDockHub() {
        if (isInFolderMode()) {
            closeFolderPage()
            return
        }
        val targetId =
            if (currentEntries.any { it.info.id == lastFolderId }) {
                lastFolderId
            } else {
                currentEntries.firstOrNull()?.info?.id ?: NO_FOLDER_ID
            }
        if (targetId != NO_FOLDER_ID) {
            openFolder(targetId)
        }
    }

    private fun animateLayers(opening: Boolean) {
        val target = if (opening) 1f else 0f
        layerAnimator?.cancel()
        layerAnimator = null
        if (layerFraction == target) {
            applyLayerFraction(target)
            settleLayers(target)
            return
        }
        hubRoot.visibility = View.VISIBLE
        folderPages.visibility = View.VISIBLE
        val animator = ValueAnimator.ofFloat(layerFraction, target)
        animator.duration =
            (LAYER_TRANSITION_DURATION_MS * abs(target - layerFraction)).toLong()
        animator.interpolator = LAYER_TRANSITION_INTERPOLATOR
        animator.addUpdateListener { applyLayerFraction(it.animatedValue as Float) }
        animator.addListener(
            object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (layerAnimator === animation) {
                        layerAnimator = null
                        settleLayers(target)
                    }
                }
            },
        )
        layerAnimator = animator
        animator.start()
    }

    private fun applyLayerFraction(fraction: Float) {
        layerFraction = fraction
        val hubScale = 1f + (HUB_LAYER_END_SCALE - 1f) * fraction
        hubRoot.scaleX = hubScale
        hubRoot.scaleY = hubScale
        hubRoot.translationY = dp(HUB_LAYER_END_TRANSLATION_DP) * fraction
        hubRoot.alpha = 1f - fraction
        applyLayerBlur(hubRoot, LAYER_BLUR_RADIUS_DP * fraction)

        val folderScale =
            FOLDER_LAYER_START_SCALE +
                (1f - FOLDER_LAYER_START_SCALE) * fraction
        folderPages.scaleX = folderScale
        folderPages.scaleY = folderScale
        folderPages.translationY =
            dp(FOLDER_LAYER_START_TRANSLATION_DP) * (1f - fraction)
        folderPages.alpha = fraction
        applyLayerBlur(folderPages, LAYER_BLUR_RADIUS_DP * (1f - fraction))
    }

    private fun applyLayerBlur(
        view: View,
        radiusDp: Float,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (radiusDp <= MIN_BLUR_RADIUS_DP) {
            view.setRenderEffect(null)
            return
        }
        val radiusPx = dp(1) * radiusDp
        view.setRenderEffect(
            RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP),
        )
    }

    private fun settleLayers(fraction: Float) {
        if (fraction >= 1f) {
            hubRoot.visibility = View.GONE
        } else if (fraction <= 0f) {
            folderPages.visibility = View.GONE
        }
        applyLayerBlur(hubRoot, if (fraction >= 1f) LAYER_BLUR_RADIUS_DP else 0f)
        applyLayerBlur(folderPages, if (fraction <= 0f) LAYER_BLUR_RADIUS_DP else 0f)
    }

    /** Drops back to the hub with no transition, e.g. when the open folder disappears. */
    private fun resetToHub() {
        layerAnimator?.cancel()
        layerAnimator = null
        openFolderId = NO_FOLDER_ID
        applyLayerFraction(0f)
        hubRoot.visibility = View.VISIBLE
        folderPages.visibility = View.GONE
        rebuildDock()
    }

    /**
     * Refreshes the hub from the model, coalescing bursts into one snapshot
     * plus at most one trailing snapshot. The trailing pass matters because
     * ModelWriter notifies callbacks before the item lands in BgDataModel
     * (that happens later on the model thread): creating a folder fires
     * add/title/member notifications in a row, and a snapshot queued by the
     * first one runs before the later model writes, so dropping the later
     * requests would leave the hub one step behind until the next event.
     */
    private fun requestRefresh() {
        if (refreshQueued) {
            refreshPending = true
            return
        }
        refreshQueued = true
        LauncherAppState.getInstance(context).model.loadAsync { dataModel ->
            if (dataModel == null) {
                Executors.MAIN_EXECUTOR.execute { finishRefresh() }
                return@loadAsync
            }
            val entries = buildFolderEntries(dataModel)
            val dock = buildDockEntries(dataModel)
            Executors.MAIN_EXECUTOR.execute {
                if (isAttachedToWindow) {
                    dockEntries = dock
                    applyFolderEntries(entries)
                }
                finishRefresh()
            }
        }
    }

    /** Clears the in-flight flag and runs the trailing refresh, if any. */
    private fun finishRefresh() {
        refreshQueued = false
        if (refreshPending) {
            refreshPending = false
            requestRefresh()
        }
    }

    /** Reads every folder in the model into a display-ready snapshot. */
    private fun buildFolderEntries(dataModel: BgDataModel): List<FolderEntry> {
        synchronized(dataModel) {
            val folders = ArrayList<FolderInfo>()
            dataModel.itemsIdMap.forEach { item ->
                if (item is FolderInfo) {
                    folders.add(item)
                }
            }
            // Workspace order is the base; a stored manual order (unit 13)
            // wins where it names a folder, and folders it does not name
            // (newly created ones) keep their base order after the rest.
            // sortedBy is stable, so equal keys preserve the base order.
            val storedOrder = storedFolderOrder()
            val ordered =
                folders.sortedWith(FOLDER_ORDER).sortedBy { info ->
                    storedOrder.indexOf(info.id).takeIf { it >= 0 } ?: Int.MAX_VALUE
                }
            return ordered.map { info ->
                val contents = info.getContents()
                FolderEntry(
                    info = info,
                    title =
                    info.title?.toString()?.takeIf { it.isNotEmpty() }
                        ?: context.getString(R.string.folder_home_unnamed_folder),
                    appCount = contents.size,
                    previewItems =
                    contents
                        .mapNotNull { it as? ItemInfoWithIcon }
                        .take(PREVIEW_ITEM_COUNT),
                    apps = contents,
                    accentColor = accentColorFor(info.id),
                )
            }
        }
    }

    /**
     * Reads the dock apps from the model's hotseat. The Canvas dock has two
     * slots on each side of the center button, so a five-item hotseat keeps
     * its outer four items and gives the middle position to the hub toggle.
     */
    private fun buildDockEntries(dataModel: BgDataModel): List<ItemInfoWithIcon> {
        synchronized(dataModel) {
            val hotseatItems = ArrayList<ItemInfoWithIcon>()
            dataModel.itemsIdMap.forEach { item ->
                if (
                    item.container == CONTAINER_HOTSEAT &&
                    item is ItemInfoWithIcon &&
                    item !is FolderInfo
                ) {
                    hotseatItems.add(item)
                }
            }
            val ordered =
                hotseatItems.sortedWith(
                    compareBy({ it.screenId }, { it.cellY }, { it.cellX }, { it.id }),
                )
            return when {
                ordered.size <= DOCK_SLOT_COUNT -> {
                    ordered
                }

                ordered.size == DOCK_SLOT_COUNT + 1 -> {
                    ordered.filterIndexed { index, _ -> index != DOCK_SLOT_COUNT / 2 }
                }

                else -> {
                    ordered.take(2) + ordered.takeLast(2)
                }
            }
        }
    }

    private fun applyFolderEntries(entries: List<FolderEntry>) {
        currentEntries = entries
        totalFolders = entries.size
        emptyLabel.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        // Model callbacks fire in bursts (and again on every return to the
        // hub). Rebuilding every card and folder page for an unchanged
        // snapshot reads as a reload flicker, so keep the shown views and
        // only refresh the cheap summaries when nothing actually changed.
        val signature = entriesSignatureOf(entries)
        if (signature == entriesSignature) {
            updateHubHeader()
            updateWidgetSummaries()
            return
        }
        entriesSignature = signature
        val pages =
            entries.chunked(FOLDERS_PER_PAGE).map { pageEntries ->
                createFolderPage(pageEntries)
            }
        folderPager.setPages(pages, folderPager.currentPage)
        folderPages.setFolders(entries)
        if (isInFolderMode()) {
            // Keep the folder layer on the same folder after a model change;
            // if that folder is gone, fall back to the hub.
            val openIndex = entries.indexOfFirst { it.info.id == openFolderId }
            if (openIndex >= 0) {
                folderPages.showFolder(openIndex)
            } else {
                resetToHub()
            }
        }
        if (entries.none { it.info.id == lastFolderId }) {
            lastFolderId = entries.firstOrNull()?.info?.id ?: NO_FOLDER_ID
        }
        rebuildDock()
        updateHubHeader()
        updateWidgetSummaries()
    }

    /** Identity of everything the hub cards and folder pages draw. */
    private fun entriesSignatureOf(entries: List<FolderEntry>): String {
        val builder = StringBuilder()
        for (entry in entries) {
            builder.append(entry.info.id).append('|').append(entry.title)
                .append('|').append(entry.accentColor)
            for (app in entry.apps) {
                builder.append('|').append(app.id).append(':')
                    .append(app.title?.toString().orEmpty())
            }
            builder.append('\n')
        }
        builder.append("dock")
        for (item in dockEntries) {
            builder.append('|').append(item.id)
        }
        return builder.toString()
    }

    private fun createFolderPage(entries: List<FolderEntry>): View {
        val grid =
            GridLayout(context).apply {
                columnCount = GRID_COLUMNS
                rowCount = GRID_ROWS
            }
        // Every cell of the 2 x 3 grid is always added, with an empty spacer
        // where the page has no folder. GridLayout only distributes its extra
        // space over rows and columns that hold a weighted child, so without
        // the spacers a lone card would stretch over the whole page.
        for (index in 0 until FOLDERS_PER_PAGE) {
            val params =
                GridLayout
                    .LayoutParams(
                        GridLayout.spec(index / GRID_COLUMNS, GridLayout.FILL, 1f),
                        GridLayout.spec(index % GRID_COLUMNS, GridLayout.FILL, 1f),
                    ).apply {
                        width = 0
                        height = 0
                        val margin = dp(CARD_MARGIN_DP)
                        setMargins(margin, margin, margin, margin)
                    }
            val cell =
                if (index < entries.size) {
                    createFolderCard(entries[index])
                } else {
                    View(context)
                }
            grid.addView(cell, params)
        }
        return grid
    }

    private fun createFolderCard(entry: FolderEntry): View {
        val card =
            FrameLayout(context).apply {
                background = cardBackground(entry.accentColor)
                val padding = dp(CARD_PADDING_DP)
                setPadding(padding, padding, padding, padding)
                isClickable = true
                isLongClickable = true
                contentDescription = entry.title
                applyPressFeedback()
                setOnClickListener { openFolder(entry.info.id) }
                setOnLongClickListener {
                    showFolderEditMenu(entry)
                    true
                }
            }
        val content =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

        // Top row: the first apps in a single horizontal row, accent dot at the end.
        val topRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        entry.previewItems.forEachIndexed { index, item ->
            val iconView =
                ImageView(context).apply {
                    setImageDrawable(FolderIconLoader.loadIcon(context, item))
                }
            val params =
                LinearLayout.LayoutParams(
                    dp(PREVIEW_ICON_SIZE_DP),
                    dp(PREVIEW_ICON_SIZE_DP),
                )
            if (index > 0) {
                params.marginStart = dp(PREVIEW_ICON_MARGIN_DP)
            }
            topRow.addView(iconView, params)
        }
        topRow.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
        val accentDot =
            View(context).apply {
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(entry.accentColor)
                    }
            }
        topRow.addView(
            accentDot,
            LinearLayout.LayoutParams(dp(ACCENT_DOT_SIZE_DP), dp(ACCENT_DOT_SIZE_DP)),
        )
        content.addView(topRow)
        content.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))

        val name =
            TextView(context).apply {
                text = entry.title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, FOLDER_NAME_TEXT_SIZE_SP)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        content.addView(name)

        // Bottom row: app count on the left, chevron on the right.
        val bottomRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        val count =
            TextView(context).apply {
                text =
                    resources.getQuantityString(
                        R.plurals.folder_home_app_count,
                        entry.appCount,
                        entry.appCount,
                    )
                setTextColor(Color.WHITE)
                alpha = SECONDARY_TEXT_ALPHA
                setTextSize(TypedValue.COMPLEX_UNIT_SP, APP_COUNT_TEXT_SIZE_SP)
            }
        bottomRow.addView(count)
        bottomRow.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
        val chevron =
            TextView(context).apply {
                text = CHEVRON_GLYPH
                setTextColor(Color.WHITE)
                alpha = SECONDARY_TEXT_ALPHA
                setTextSize(TypedValue.COMPLEX_UNIT_SP, CHEVRON_TEXT_SIZE_SP)
                gravity = Gravity.CENTER
            }
        bottomRow.addView(chevron)
        content.addView(
            bottomRow,
            LinearLayout
                .LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(CARD_TEXT_MARGIN_DP)
                },
        )
        card.addView(
            content,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        return card
    }

    /**
     * Folder editing (units 8-13, minimal): long-pressing a hub card offers
     * rename, adding apps, accent color, moving earlier/later and delete,
     * the hub header's "+" button creates a folder, and long-pressing an
     * app on a folder page removes it from that folder. Model changes go
     * through the launcher's model writer, so they persist in the same
     * database the standard folder UI uses and the model callbacks refresh
     * this view; accent color and manual order live in private preferences
     * because the model has no fields for them.
     */
    private fun showFolderEditMenu(entry: FolderEntry) {
        val index = currentEntries.indexOfFirst { it.info.id == entry.info.id }
        val actions =
            mutableListOf<Pair<Int, () -> Unit>>(
                R.string.folder_home_rename_folder to { showRenameFolderDialog(entry) },
                R.string.folder_home_add_apps to { showAddAppsDialog(entry) },
                R.string.folder_home_accent_color to { showAccentColorDialog(entry) },
            )
        if (index > 0) {
            actions.add(R.string.folder_home_move_earlier to { moveFolder(entry, -1) })
        }
        if (index >= 0 && index < currentEntries.lastIndex) {
            actions.add(R.string.folder_home_move_later to { moveFolder(entry, 1) })
        }
        actions.add(R.string.folder_home_delete_folder to { showDeleteFolderDialog(entry) })
        AlertDialog
            .Builder(context)
            .setTitle(entry.title)
            .setItems(actions.map { context.getString(it.first) }.toTypedArray()) { _, which ->
                actions[which].second()
            }.show()
    }

    /**
     * Manual folder order (unit 13). The hub order used to follow the
     * workspace position of each folder, which the user cannot change from
     * this layer. Moving a folder swaps it with its neighbour in the
     * displayed order and stores the whole id list, so the order survives
     * restarts and stale ids of deleted folders drop out on the next move.
     */
    private fun moveFolder(
        entry: FolderEntry,
        delta: Int,
    ) {
        val ids = currentEntries.map { it.info.id }.toMutableList()
        val index = ids.indexOf(entry.info.id)
        val target = index + delta
        if (index < 0 || target !in ids.indices) return
        val movedId = ids[index]
        ids[index] = ids[target]
        ids[target] = movedId
        orderPrefs()
            .edit()
            .putString(ORDER_KEY, ids.joinToString(ORDER_SEPARATOR))
            .apply()
        requestRefresh()
    }

    private fun orderPrefs() = context.getSharedPreferences(ORDER_PREFS_NAME, Context.MODE_PRIVATE)

    private fun storedFolderOrder(): List<Int> {
        val stored = orderPrefs().getString(ORDER_KEY, null) ?: return emptyList()
        return stored.split(ORDER_SEPARATOR).mapNotNull { it.toIntOrNull() }
    }

    /**
     * Accent color choice (unit 12). The launcher model has no per-folder
     * color field, so the chosen palette index is kept in a small private
     * preferences file keyed by folder id; folders without a stored choice
     * keep the id-derived default they had before. The summary card on the
     * folder layer reads the same entry color, so both layers change
     * together on the next refresh.
     */
    private fun showAccentColorDialog(entry: FolderEntry) {
        val names = ACCENT_COLOR_NAMES.map { context.getString(it) }.toTypedArray()
        val current = ACCENT_COLORS.indexOf(entry.accentColor).coerceAtLeast(0)
        AlertDialog
            .Builder(context)
            .setTitle(R.string.folder_home_accent_color)
            .setSingleChoiceItems(names, current) { dialog, which ->
                accentPrefs()
                    .edit()
                    .putInt(accentKey(entry.info.id), which)
                    .apply()
                dialog.dismiss()
                requestRefresh()
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun accentPrefs() = context.getSharedPreferences(ACCENT_PREFS_NAME, Context.MODE_PRIVATE)

    private fun accentKey(folderId: Int) = "folder_$folderId"

    /** Drops a deleted folder's accent choice and its stored-order slot. */
    private fun clearFolderPrefs(folderId: Int) {
        accentPrefs().edit().remove(accentKey(folderId)).apply()
        val remaining = storedFolderOrder().filter { it != folderId }
        orderPrefs()
            .edit()
            .putString(ORDER_KEY, remaining.joinToString(ORDER_SEPARATOR))
            .apply()
    }

    private fun accentColorFor(folderId: Int): Int {
        val stored = accentPrefs().getInt(accentKey(folderId), NO_ACCENT_CHOICE)
        return if (stored in ACCENT_COLORS.indices) {
            ACCENT_COLORS[stored]
        } else {
            ACCENT_COLORS[Math.floorMod(folderId, ACCENT_COLORS.size)]
        }
    }

    private fun showRenameFolderDialog(entry: FolderEntry) {
        val input =
            EditText(context).apply {
                setText(
                    entry.info.title
                        ?.toString()
                        .orEmpty(),
                )
                setSelection(text.length)
                setSingleLine(true)
                hint = context.getString(R.string.folder_home_unnamed_folder)
            }
        AlertDialog
            .Builder(context)
            .setTitle(R.string.folder_home_rename_folder)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val launcher = context.launcherNullable ?: return@setPositiveButton
                entry.info.setTitle(input.text.toString().trim(), launcher.modelWriter)
                requestRefresh()
            }.show()
    }

    private fun showDeleteFolderDialog(entry: FolderEntry) {
        AlertDialog
            .Builder(context)
            .setTitle(R.string.folder_home_delete_folder)
            .setMessage(
                context.getString(R.string.folder_home_delete_folder_confirm, entry.title),
            ).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.folder_home_delete_folder) { _, _ ->
                val launcher = context.launcherNullable ?: return@setPositiveButton
                // Same path as removing a folder from the workspace: the folder
                // and its shortcut rows go away, the apps stay installed and
                // remain reachable from All Apps.
                launcher.modelWriter.deleteCollectionAndContentsFromDatabase(entry.info)
                clearFolderPrefs(entry.info.id)
                requestRefresh()
            }.show()
    }

    /**
     * App edit menu (unit 14). Long-pressing an app used to jump straight
     * to the remove confirmation; it now offers the same move earlier /
     * move later the hub cards got in unit 13, so the order inside a
     * folder can be adjusted from this layer too. Removing stays one tap
     * further, behind its existing confirmation.
     */
    private fun showAppEditMenu(
        entry: FolderEntry,
        item: ItemInfo,
    ) {
        val contents = entry.info.getContents()
        val index = contents.indexOf(item)
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        if (index > 0) {
            actions.add(R.string.folder_home_move_earlier to { moveAppInFolder(entry, item, -1) })
        }
        if (index >= 0 && index < contents.lastIndex) {
            actions.add(R.string.folder_home_move_later to { moveAppInFolder(entry, item, 1) })
        }
        actions.add(R.string.folder_home_remove_app to { showRemoveAppDialog(entry, item) })
        AlertDialog
            .Builder(context)
            .setTitle(item.title?.toString().orEmpty())
            .setItems(actions.map { context.getString(it.first) }.toTypedArray()) { _, which ->
                actions[which].second()
            }.show()
    }

    /**
     * Swaps an app with its neighbour inside the folder and rewrites the
     * ranks to match the displayed order, the same rank bookkeeping the
     * remove path (unit 10) does, so the new order survives a model reload.
     */
    private fun moveAppInFolder(
        entry: FolderEntry,
        item: ItemInfo,
        delta: Int,
    ) {
        val launcher = context.launcherNullable ?: return
        val contents = entry.info.getContents()
        val index = contents.indexOf(item)
        val target = index + delta
        if (index < 0 || target !in contents.indices) return
        val neighbour = contents[target]
        contents[target] = item
        contents[index] = neighbour
        contents.forEachIndexed { rank, member ->
            if (member.rank != rank) {
                member.rank = rank
                launcher.modelWriter.updateItemInDatabase(member)
            }
        }
        launcher.modelWriter.notifyItemModified(entry.info)
        requestRefresh()
    }

    /**
     * Removes an app from a folder (unit 10), after a confirmation. The app
     * itself stays installed and reachable from All Apps; only its shortcut
     * row in this folder goes away. Removing the last app deletes the folder
     * too, since the model loader deletes empty folders when it next
     * sanitizes the database anyway.
     */
    private fun showRemoveAppDialog(
        entry: FolderEntry,
        item: ItemInfo,
    ) {
        val appTitle = item.title?.toString().orEmpty()
        val isLastApp = entry.info.getContents().size <= 1
        val message =
            if (isLastApp) {
                context.getString(
                    R.string.folder_home_remove_last_app_confirm,
                    appTitle,
                    entry.title,
                )
            } else {
                context.getString(
                    R.string.folder_home_remove_app_confirm,
                    appTitle,
                    entry.title,
                )
            }
        AlertDialog
            .Builder(context)
            .setTitle(R.string.folder_home_remove_app)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.folder_home_remove_app) { _, _ ->
                val launcher = context.launcherNullable ?: return@setPositiveButton
                if (isLastApp) {
                    launcher.modelWriter.deleteCollectionAndContentsFromDatabase(entry.info)
                    clearFolderPrefs(entry.info.id)
                } else {
                    // Same shape as Folder.removeFolderContent plus the DB
                    // row delete the standard drag-out path performs.
                    entry.info.getContents().remove(item)
                    launcher.modelWriter.notifyItemModified(entry.info)
                    launcher.modelWriter.deleteItemFromDatabase(
                        item,
                        "removed from folder via folder home",
                    )
                    // Close the rank gap so the stored order matches the
                    // order shown here (the loader re-ranks too, but only
                    // on the next model load).
                    entry.info.getContents().forEachIndexed { rank, member ->
                        if (member.rank != rank) {
                            member.rank = rank
                            launcher.modelWriter.updateItemInDatabase(member)
                        }
                    }
                }
                requestRefresh()
            }.show()
    }

    /**
     * Creates a folder (unit 9): name first, then a multi-choice app picker.
     * At least one app is required, because the model loader deletes empty
     * folders when it next sanitizes the database.
     */
    private fun showCreateFolderDialog() {
        val input =
            EditText(context).apply {
                setSingleLine(true)
                hint = context.getString(R.string.folder_home_unnamed_folder)
            }
        AlertDialog
            .Builder(context)
            .setTitle(R.string.folder_home_create_folder)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.folder_home_pick_apps) { _, _ ->
                val name = input.text.toString().trim()
                showPickAppsDialog(
                    titleRes = R.string.folder_home_pick_apps,
                    excluded = emptySet(),
                ) { picked -> createFolder(name, picked) }
            }.show()
    }

    /** Adds apps to an existing folder (unit 9), skipping ones already in it. */
    private fun showAddAppsDialog(entry: FolderEntry) {
        val excluded =
            entry.apps.mapNotNullTo(HashSet()) { item ->
                item.intent?.component?.let { component -> component to item.user }
            }
        showPickAppsDialog(
            titleRes = R.string.folder_home_add_apps,
            excluded = excluded,
        ) { picked ->
            val launcher = context.launcherNullable ?: return@showPickAppsDialog
            picked.forEach { app -> addAppToFolder(entry.info, app, launcher) }
            requestRefresh()
        }
    }

    /**
     * Multi-choice list of every app in All Apps, sorted by title. Confirming
     * with nothing checked keeps the dialog open with a hint instead of
     * silently doing nothing.
     */
    private fun showPickAppsDialog(
        titleRes: Int,
        excluded: Set<Pair<ComponentName, UserHandle>>,
        onPicked: (List<AppInfo>) -> Unit,
    ) {
        val launcher = context.launcherNullable ?: return
        val apps =
            launcher.appsView.appsStore.apps
                .filter { app -> (app.componentName to app.user) !in excluded }
                .sortedBy { app -> app.title?.toString()?.lowercase() ?: "" }
        if (apps.isEmpty()) {
            Toast
                .makeText(
                    context,
                    R.string.folder_home_no_apps_to_add,
                    Toast.LENGTH_SHORT,
                ).show()
            return
        }
        val checked = BooleanArray(apps.size)
        val dialog =
            AlertDialog
                .Builder(context)
                .setTitle(titleRes)
                .setMultiChoiceItems(
                    apps.map { app -> app.title?.toString().orEmpty() }.toTypedArray(),
                    checked,
                ) { _, which, isChecked -> checked[which] = isChecked }
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, null)
                .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val picked = apps.filterIndexed { index, _ -> checked[index] }
                if (picked.isEmpty()) {
                    Toast
                        .makeText(
                            context,
                            R.string.folder_home_pick_apps_required,
                            Toast.LENGTH_SHORT,
                        ).show()
                } else {
                    dialog.dismiss()
                    onPicked(picked)
                }
            }
        }
        dialog.show()
    }

    /**
     * Layout text export / import (unit 16). The whole arrangement --
     * folders in order with accent colors and app order, the dock, and
     * every app not in a folder -- can be taken out as JSON text, edited
     * by a person or an AI, and brought back. Importing shows what will
     * change before anything is applied, keeps the previous layout as a
     * one-step backup, and never uninstalls or deletes an app: folders
     * that disappear from the text lose only their shortcut rows.
     */
    private fun showLayoutMenu() {
        val actions =
            mutableListOf<Pair<Int, () -> Unit>>(
                R.string.folder_home_layout_auto to { previewAutoLayout() },
                R.string.folder_home_layout_export to { shareLayoutText() },
                R.string.folder_home_layout_copy to { copyLayoutText() },
                R.string.folder_home_layout_import to { showImportLayoutDialog() },
            )
        if (layoutPrefs().contains(LAYOUT_BACKUP_KEY)) {
            actions.add(R.string.folder_home_layout_restore to { restoreLayoutBackup() })
        }
        AlertDialog
            .Builder(context)
            .setTitle(R.string.folder_home_layout_menu)
            .setItems(actions.map { context.getString(it.first) }.toTypedArray()) { _, which ->
                actions[which].second()
            }.show()
    }

    private fun layoutPrefs() = context.getSharedPreferences(LAYOUT_PREFS_NAME, Context.MODE_PRIVATE)

    /** One auto-layout destination: a folder name, accent and matching rules. */
    private data class AutoCategory(
        val nameRes: Int,
        val colorKey: String,
        val packageHints: List<String>,
        val labelHints: List<String>,
        val androidCategory: String? = null,
    )

    /**
     * Auto layout (unit 17): one tap sorts every app into a small set of
     * purpose folders. Rules look at package and label hints first (the
     * Android category tag alone was too coarse to be useful) and fall
     * back to that tag, then to an "other" folder. Apps already sitting
     * in a folder the user named themselves stay where they are, the
     * dock is left untouched, and the result goes through the same
     * preview + one-step backup path as a layout-text import.
     */
    private fun previewAutoLayout() {
        val launcher = context.launcherNullable ?: return
        val categories = autoCategories()
        val categoryNames = categories.map { context.getString(it.nameRes) }.toSet()
        val otherName = context.getString(R.string.folder_home_auto_other)
        // Folders whose name is not one of the auto destinations are the
        // user's own: keep them, with their apps, exactly as they are.
        val keptFolders = currentEntries.filter { it.title !in categoryNames }
        val keptIdentities = HashSet<Pair<ComponentName, UserHandle>>()
        keptFolders.forEach { entry ->
            entry.apps.forEach { item -> appIdentity(item)?.let { keptIdentities.add(it) } }
        }
        val dockIdentities = dockEntries.mapNotNull { appIdentity(it) }.toSet()
        val allApps = launcher.appsView.appsStore.apps.toList()
        val byIdentity = HashMap<Pair<ComponentName, UserHandle>, AppInfo>()
        allApps.forEach { app ->
            app.componentName?.let { byIdentity[it to app.user] = app }
        }
        val grouped = LinkedHashMap<String, MutableList<AppInfo>>()
        val colorByName = HashMap<String, String>()
        categories.forEach { colorByName[context.getString(it.nameRes)] = it.colorKey }
        val seen = HashSet<Pair<ComponentName, UserHandle>>()
        for (app in allApps) {
            val component = app.componentName ?: continue
            val identity = component to app.user
            if (!seen.add(identity)) continue
            if (identity in keptIdentities || identity in dockIdentities) continue
            if (component.packageName == context.packageName) continue
            val category = classifyApp(app, component.packageName, categories)
            val name = category?.let { context.getString(it.nameRes) } ?: otherName
            grouped.getOrPut(name) { ArrayList() }.add(app)
        }
        val resolved = ArrayList<ResolvedFolder>()
        for (entry in keptFolders) {
            val apps = entry.apps.mapNotNull { item ->
                appIdentity(item)?.let { byIdentity[it] }
            }
            if (apps.isNotEmpty()) {
                resolved.add(
                    ResolvedFolder(
                        entry.title,
                        ACCENT_COLOR_KEYS.getOrNull(ACCENT_COLORS.indexOf(entry.accentColor)),
                        apps,
                    ),
                )
            }
        }
        val orderedNames =
            categories.map { context.getString(it.nameRes) }.filter { it in grouped } +
                listOf(otherName).filter { it in grouped }
        for (name in orderedNames) {
            val apps = grouped.getValue(name)
                .sortedBy { it.title?.toString()?.lowercase() ?: "" }
            resolved.add(ResolvedFolder(name, colorByName[name], apps))
        }
        if (resolved.isEmpty()) {
            showLayoutError(context.getString(R.string.folder_home_auto_empty))
            return
        }
        val dockApps = dockEntries.mapNotNull { item ->
            appIdentity(item)?.let { byIdentity[it] }
        }
        val message = StringBuilder()
            .append(context.getString(R.string.folder_home_auto_preview_intro))
        for (folder in resolved) {
            val names = folder.apps.take(AUTO_PREVIEW_NAME_COUNT)
                .joinToString(", ") { it.title?.toString().orEmpty() }
            message.append("\n\n").append(
                context.getString(
                    R.string.folder_home_auto_preview_line,
                    folder.name,
                    folder.apps.size,
                    names,
                ),
            )
        }
        message.append("\n\n")
            .append(context.getString(R.string.folder_home_auto_preview_note))
        AlertDialog
            .Builder(context)
            .setTitle(R.string.folder_home_layout_auto)
            .setMessage(message.toString())
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.folder_home_layout_apply) { _, _ ->
                applyLayoutImport(resolved, dockApps)
            }.show()
    }

    /** First category whose package/label hints match, else the tag fallback. */
    private fun classifyApp(
        app: AppInfo,
        packageName: String,
        categories: List<AutoCategory>,
    ): AutoCategory? {
        val label = app.title?.toString()?.lowercase() ?: ""
        val pkg = packageName.lowercase()
        for (category in categories) {
            if (category.packageHints.any { pkg.contains(it) }) return category
            if (category.labelHints.any { label.contains(it) }) return category
        }
        val tag = categoryName(packageName) ?: return null
        return categories.firstOrNull { it.androidCategory == tag }
    }

    private fun autoCategories(): List<AutoCategory> = listOf(
        AutoCategory(
            R.string.folder_home_auto_automation,
            "indigo",
            listOf("macrodroid", "sesame", "tasker", "ifttt", "muse", "shortcut"),
            listOf("マクロ", "セサミ", "自動化", "ショートカット"),
        ),
        AutoCategory(
            R.string.folder_home_auto_social,
            "blue",
            listOf(
                "naver.line", "messaging", "whatsapp", "telegram", "discord", "twitter",
                "instagram", "facebook", "messenger", "slack", "dialer", "contacts",
                "android.gm", "gmail", "outlook", ".mail",
            ),
            listOf("ライン", "メール", "電話", "連絡先", "メッセージ", "通話"),
            androidCategory = "social",
        ),
        AutoCategory(
            R.string.folder_home_auto_money,
            "green",
            listOf(
                "paypay", ".pay.", "bank", "wallet", "amazon", "rakuten", "mercari", "shopping",
                "store", "vending", "suica", "pasmo",
            ),
            listOf("ペイ", "銀行", "買い物", "ショッピング", "ストア", "財布", "ポイント"),
        ),
        AutoCategory(
            R.string.folder_home_auto_travel,
            "teal",
            listOf("maps", "navigation", "transit", "travel", "hotel", "flight", "taxi"),
            listOf("マップ", "地図", "乗換", "時刻表", "旅行", "タクシー", "ナビ"),
            androidCategory = "maps",
        ),
        AutoCategory(
            R.string.folder_home_auto_media,
            "purple",
            listOf(
                "youtube", "photos", "camera", "gallery", "video", "netflix",
                "primevideo", "tver", "abema",
            ),
            listOf("写真", "カメラ", "動画", "フォト", "ギャラリー"),
            androidCategory = "video",
        ),
        AutoCategory(
            R.string.folder_home_auto_music,
            "red",
            listOf("music", "spotify", "audio", "podcast", "radio"),
            listOf("音楽", "ミュージック", "ラジオ", "ポッドキャスト"),
            androidCategory = "audio",
        ),
        AutoCategory(
            R.string.folder_home_auto_games,
            "orange",
            listOf("game", "games"),
            listOf("ゲーム"),
            androidCategory = "game",
        ),
        AutoCategory(
            R.string.folder_home_auto_health,
            "teal",
            listOf("health", "fitness", "fit", "sleep", "medical"),
            listOf("健康", "フィットネス", "睡眠", "病院", "薬"),
        ),
        AutoCategory(
            R.string.folder_home_auto_study,
            "amber",
            listOf("kindle", "books", "reader", "dictionary", "learn", "news", "browser", "chrome"),
            listOf("本", "読書", "辞書", "学習", "ニュース", "ブラウザ"),
            androidCategory = "news",
        ),
        AutoCategory(
            R.string.folder_home_auto_work,
            "blue",
            listOf(
                "docs", "drive", "sheets", "slides", "calendar", "office", "notion",
                "evernote", "todo", "note", "files",
            ),
            listOf("カレンダー", "ドライブ", "メモ", "ファイル", "予定", "仕事"),
            androidCategory = "productivity",
        ),
        AutoCategory(
            R.string.folder_home_auto_tools,
            "indigo",
            listOf("settings", "clock", "calculator", "weather", "vpn", "tailscale", "launcher"),
            listOf("設定", "時計", "電卓", "天気", "アラーム", "ツール"),
            androidCategory = "accessibility",
        ),
    )

    private fun shareLayoutText() {
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.folder_home_layout_menu))
                putExtra(Intent.EXTRA_TEXT, buildLayoutJson())
            }
        context.startActivity(
            Intent.createChooser(intent, context.getString(R.string.folder_home_layout_export)),
        )
    }

    private fun copyLayoutText() {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(
            ClipData.newPlainText(
                context.getString(R.string.folder_home_layout_menu),
                buildLayoutJson(),
            ),
        )
        Toast.makeText(context, R.string.folder_home_layout_copied, Toast.LENGTH_SHORT).show()
    }

    private fun buildLayoutJson(): String = LayoutText.toJson(buildLayoutDocument())

    private fun buildLayoutDocument(): LayoutDocument {
        val launcher = context.launcherNullable
        val placed = HashSet<Pair<ComponentName, UserHandle>>()
        val folders =
            currentEntries.map { entry ->
                LayoutFolder(
                    name = entry.title,
                    color = ACCENT_COLOR_KEYS.getOrNull(ACCENT_COLORS.indexOf(entry.accentColor)),
                    apps =
                    entry.apps.mapNotNull { item ->
                        appIdentity(item)?.also { placed.add(it) }
                        layoutRefOf(item)
                    },
                )
            }
        val unassigned =
            launcher
                ?.appsView
                ?.appsStore
                ?.apps
                .orEmpty()
                .filter { app ->
                    val component = app.componentName
                    component != null && (component to app.user) !in placed
                }.sortedBy { app -> app.title?.toString()?.lowercase() ?: "" }
                .mapNotNull { app ->
                    val component = app.componentName ?: return@mapNotNull null
                    LayoutAppRef(
                        label = app.title?.toString().orEmpty(),
                        component = component.flattenToString(),
                        packageName = component.packageName,
                        userSerial = userSerial(app.user),
                        category = categoryName(component.packageName),
                    )
                }
        return LayoutDocument(
            dock = dockEntries.mapNotNull { layoutRefOf(it) },
            folders = folders,
            unassigned = unassigned,
        )
    }

    private fun layoutRefOf(item: ItemInfo): LayoutAppRef? {
        val component = item.intent?.component ?: return null
        return LayoutAppRef(
            label = item.title?.toString().orEmpty(),
            component = component.flattenToString(),
            packageName = component.packageName,
            userSerial = userSerial(item.user),
        )
    }

    private fun appIdentity(item: ItemInfo): Pair<ComponentName, UserHandle>? {
        val component = item.intent?.component ?: return null
        return component to item.user
    }

    private fun userSerial(user: UserHandle): Long {
        val userManager = context.getSystemService(UserManager::class.java) ?: return 0L
        return userManager.getSerialNumberForUser(user)
    }

    /** Android's coarse category tag, carried as a hint for unassigned apps. */
    private fun categoryName(packageName: String): String? {
        val category =
            try {
                context.packageManager.getApplicationInfo(packageName, 0).category
            } catch (error: Exception) {
                return null
            }
        return when (category) {
            android.content.pm.ApplicationInfo.CATEGORY_GAME -> "game"
            android.content.pm.ApplicationInfo.CATEGORY_AUDIO -> "audio"
            android.content.pm.ApplicationInfo.CATEGORY_VIDEO -> "video"
            android.content.pm.ApplicationInfo.CATEGORY_IMAGE -> "image"
            android.content.pm.ApplicationInfo.CATEGORY_SOCIAL -> "social"
            android.content.pm.ApplicationInfo.CATEGORY_NEWS -> "news"
            android.content.pm.ApplicationInfo.CATEGORY_MAPS -> "maps"
            android.content.pm.ApplicationInfo.CATEGORY_PRODUCTIVITY -> "productivity"
            android.content.pm.ApplicationInfo.CATEGORY_ACCESSIBILITY -> "accessibility"
            else -> null
        }
    }

    private fun showImportLayoutDialog() {
        val input =
            EditText(context).apply {
                hint = context.getString(R.string.folder_home_layout_import_hint)
                gravity = Gravity.TOP
                minLines = LAYOUT_IMPORT_MIN_LINES
            }
        AlertDialog
            .Builder(context)
            .setTitle(R.string.folder_home_layout_import)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.folder_home_layout_preview) { _, _ ->
                previewLayoutImport(input.text.toString())
            }.show()
    }

    private fun restoreLayoutBackup() {
        val backup = layoutPrefs().getString(LAYOUT_BACKUP_KEY, null) ?: return
        previewLayoutImport(backup)
    }

    /** One imported folder with its apps resolved against All Apps. */
    private data class ResolvedFolder(
        val name: String,
        val color: String?,
        val apps: List<AppInfo>,
    )

    private fun previewLayoutImport(text: String) {
        val launcher = context.launcherNullable ?: return
        val document =
            try {
                LayoutText.parse(text)
            } catch (error: IllegalArgumentException) {
                showLayoutError(error.message.orEmpty())
                return
            }
        val allApps = launcher.appsView.appsStore.apps.toList()
        val unknown = ArrayList<String>()
        val seenInFolders = HashSet<Pair<ComponentName, UserHandle>>()
        val resolvedFolders = ArrayList<ResolvedFolder>()
        for (folder in document.folders) {
            val resolved = ArrayList<AppInfo>()
            for (ref in folder.apps) {
                val app = resolveApp(ref, allApps)
                val component = app?.componentName
                if (app == null || component == null) {
                    unknown.add(ref.label.ifEmpty { ref.packageName.orEmpty() })
                } else if (!seenInFolders.add(component to app.user)) {
                    showLayoutError(
                        context.getString(
                            R.string.folder_home_layout_duplicate,
                            app.title?.toString().orEmpty(),
                        ),
                    )
                    return
                } else {
                    resolved.add(app)
                }
            }
            // Empty folders cannot survive the model loader, so they are
            // skipped and reported instead of silently vanishing later.
            if (resolved.isNotEmpty()) {
                resolvedFolders.add(ResolvedFolder(folder.name, folder.color, resolved))
            }
        }
        val resolvedDock = ArrayList<AppInfo>()
        val seenInDock = HashSet<Pair<ComponentName, UserHandle>>()
        for (ref in document.dock.take(DOCK_SLOT_COUNT)) {
            val app = resolveApp(ref, allApps)
            val component = app?.componentName
            if (app == null || component == null) {
                unknown.add(ref.label.ifEmpty { ref.packageName.orEmpty() })
            } else if (seenInDock.add(component to app.user)) {
                resolvedDock.add(app)
            }
        }
        val desiredNames = resolvedFolders.map { it.name }.toSet()
        val removedNames = currentEntries.map { it.title }.filter { it !in desiredNames }
        val placedCount = resolvedFolders.sumOf { it.apps.size }
        val message =
            StringBuilder()
                .append(
                    context.getString(
                        R.string.folder_home_layout_preview_summary,
                        resolvedFolders.size,
                        placedCount,
                        resolvedDock.size,
                    ),
                )
        if (removedNames.isNotEmpty()) {
            message.append("\n\n").append(
                context.getString(
                    R.string.folder_home_layout_preview_removed,
                    removedNames.joinToString(", "),
                ),
            )
        }
        if (unknown.isNotEmpty()) {
            message.append("\n\n").append(
                context.getString(
                    R.string.folder_home_layout_preview_unknown,
                    unknown.distinct().joinToString(", "),
                ),
            )
        }
        AlertDialog
            .Builder(context)
            .setTitle(R.string.folder_home_layout_import)
            .setMessage(message.toString())
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.folder_home_layout_apply) { _, _ ->
                applyLayoutImport(resolvedFolders, resolvedDock)
            }.show()
    }

    private fun showLayoutError(reason: String) {
        AlertDialog
            .Builder(context)
            .setTitle(R.string.folder_home_layout_import)
            .setMessage(context.getString(R.string.folder_home_layout_error, reason))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * Finds the installed app a layout reference names: exact component
     * and user first, then a unique component, then a unique package.
     */
    private fun resolveApp(
        ref: LayoutAppRef,
        allApps: List<AppInfo>,
    ): AppInfo? {
        val component = ref.component?.let { ComponentName.unflattenFromString(it) }
        // componentName is null for entries like the private-space
        // install button; those are not placeable apps.
        val placeable = allApps.filter { it.componentName != null }
        if (component != null) {
            val byComponent = placeable.filter { it.componentName == component }
            if (ref.userSerial != LayoutText.NO_USER_SERIAL) {
                byComponent
                    .firstOrNull { userSerial(it.user) == ref.userSerial }
                    ?.let { return it }
            }
            if (byComponent.size == 1) return byComponent[0]
        }
        val packageName = ref.packageName ?: component?.packageName ?: return null
        val byPackage = placeable.filter { it.componentName?.packageName == packageName }
        if (ref.userSerial != LayoutText.NO_USER_SERIAL) {
            val byUser = byPackage.filter { userSerial(it.user) == ref.userSerial }
            if (byUser.size == 1) return byUser[0]
        }
        return byPackage.singleOrNull()
    }

    private fun applyLayoutImport(
        folders: List<ResolvedFolder>,
        dock: List<AppInfo>,
    ) {
        // Keep the layout being replaced, so one menu tap restores it.
        layoutPrefs().edit().putString(LAYOUT_BACKUP_KEY, buildLayoutJson()).apply()
        LauncherAppState.getInstance(context).model.loadAsync { dataModel ->
            if (dataModel == null) return@loadAsync
            val entries = buildFolderEntries(dataModel)
            val hotseat = buildHotseatItems(dataModel)
            Executors.MAIN_EXECUTOR.execute {
                applyLayoutImportNow(folders, dock, entries, hotseat)
            }
        }
    }

    /** Every hotseat row, including any the four dock slots do not show. */
    private fun buildHotseatItems(dataModel: BgDataModel): List<ItemInfo> {
        synchronized(dataModel) {
            val items = ArrayList<ItemInfo>()
            dataModel.itemsIdMap.forEach { item ->
                if (item.container == CONTAINER_HOTSEAT && item !is FolderInfo) {
                    items.add(item)
                }
            }
            return items
        }
    }

    private fun applyLayoutImportNow(
        folders: List<ResolvedFolder>,
        dock: List<AppInfo>,
        existingEntries: List<FolderEntry>,
        hotseatItems: List<ItemInfo>,
    ) {
        val launcher = context.launcherNullable ?: return
        // Reuse folders matched by name so ids, accent choices and the
        // stored order survive; create the rest.
        val reusable = HashMap<String, ArrayDeque<FolderEntry>>()
        existingEntries.forEach { entry ->
            reusable.getOrPut(entry.title) { ArrayDeque() }.add(entry)
        }
        val targets = ArrayList<Pair<ResolvedFolder, FolderInfo>>()
        for (folder in folders) {
            val existing = reusable[folder.name]?.removeFirstOrNull()
            val info = existing?.info ?: createFolderInfo(folder.name, launcher)
            if (info == null) {
                Toast
                    .makeText(context, R.string.folder_home_no_space, Toast.LENGTH_SHORT)
                    .show()
                return
            }
            val colorIndex = folder.color?.let { ACCENT_COLOR_KEYS.indexOf(it) } ?: -1
            if (colorIndex >= 0) {
                accentPrefs().edit().putInt(accentKey(info.id), colorIndex).apply()
            }
            targets.add(folder to info)
        }
        val targetIds = targets.map { it.second.id }.toSet()
        // Drop shortcut rows that the new layout does not place in their
        // current folder. Apps themselves stay installed.
        for (entry in existingEntries) {
            val desiredHere =
                targets
                    .firstOrNull { it.second.id == entry.info.id }
                    ?.first
                    ?.apps
                    ?.mapNotNullTo(HashSet()) { app ->
                        app.componentName?.let { it to app.user }
                    }
                    ?: emptySet()
            val contents = entry.info.getContents()
            contents
                .filter { item ->
                    val identity = appIdentity(item)
                    identity != null && identity !in desiredHere
                }.forEach { item ->
                    contents.remove(item)
                    launcher.modelWriter.deleteItemFromDatabase(
                        item,
                        "layout import",
                    )
                }
        }
        // Place and order each folder's apps.
        for ((folder, info) in targets) {
            val contents = info.getContents()
            val existingMembers = HashMap<Pair<ComponentName, UserHandle>, ItemInfo>()
            contents.forEach { item ->
                appIdentity(item)?.let { existingMembers[it] = item }
            }
            val preserved = contents.filter { appIdentity(it) == null }
            val ordered = ArrayList<ItemInfo>()
            folder.apps.forEachIndexed { rank, app ->
                val component = app.componentName ?: return@forEachIndexed
                val identity = component to app.user
                val member =
                    existingMembers[identity] ?: app.makeWorkspaceItem(context).also {
                        it.rank = rank
                        info.add(it)
                        launcher.modelWriter.addItemToDatabase(it, info.id, -1, -1, -1)
                    }
                if (member.rank != rank) {
                    member.rank = rank
                    launcher.modelWriter.updateItemInDatabase(member)
                }
                ordered.add(member)
            }
            ordered.addAll(preserved)
            ordered.forEachIndexed { rank, member ->
                if (member.rank != rank) {
                    member.rank = rank
                    launcher.modelWriter.updateItemInDatabase(member)
                }
            }
            contents.clear()
            contents.addAll(ordered)
            launcher.modelWriter.notifyItemModified(info)
        }
        // Folders the text no longer names are deleted with their rows.
        for (entry in existingEntries) {
            if (entry.info.id !in targetIds) {
                launcher.modelWriter.deleteCollectionAndContentsFromDatabase(entry.info)
                clearFolderPrefs(entry.info.id)
            }
        }
        orderPrefs()
            .edit()
            .putString(ORDER_KEY, targets.joinToString(ORDER_SEPARATOR) { it.second.id.toString() })
            .apply()
        // Replace the dock (hotseat) rows with the imported ones.
        hotseatItems.forEach { item ->
            launcher.modelWriter.deleteItemFromDatabase(item, "layout import dock")
        }
        dock.forEachIndexed { index, app ->
            val member = app.makeWorkspaceItem(context)
            launcher.modelWriter.addItemToDatabase(
                member,
                CONTAINER_HOTSEAT,
                index,
                index,
                0,
            )
        }
        Toast.makeText(context, R.string.folder_home_layout_applied, Toast.LENGTH_SHORT).show()
        requestRefresh()
    }

    private fun createFolderInfo(
        name: String,
        launcher: Launcher,
    ): FolderInfo? {
        val folderInfo = FolderInfo()
        val cell = IntArray(2)
        val screenId = findFreeWorkspaceCell(folderInfo, cell)
        if (screenId < 0) return null
        launcher.modelWriter.addItemToDatabase(
            folderInfo,
            CONTAINER_DESKTOP,
            screenId,
            cell[0],
            cell[1],
        )
        folderInfo.setTitle(name, launcher.modelWriter)
        return folderInfo
    }

    private fun createFolder(
        name: String,
        picked: List<AppInfo>,
    ) {
        val launcher = context.launcherNullable ?: return
        val folderInfo = FolderInfo()
        // The folder still lives on the (hidden) workspace in the model, so
        // it needs a genuinely free cell: binding an item onto an occupied
        // cell removes the colliding item.
        val cell = IntArray(2)
        val screenId = findFreeWorkspaceCell(folderInfo, cell)
        if (screenId < 0) {
            Toast
                .makeText(
                    context,
                    R.string.folder_home_no_space,
                    Toast.LENGTH_SHORT,
                ).show()
            return
        }
        launcher.modelWriter.addItemToDatabase(
            folderInfo,
            CONTAINER_DESKTOP,
            screenId,
            cell[0],
            cell[1],
        )
        if (name.isNotEmpty()) {
            folderInfo.setTitle(name, launcher.modelWriter)
        }
        picked.forEach { app -> addAppToFolder(folderInfo, app, launcher) }
        requestRefresh()
    }

    private fun addAppToFolder(
        folderInfo: FolderInfo,
        app: AppInfo,
        launcher: Launcher,
    ) {
        val member = app.makeWorkspaceItem(context)
        member.rank = folderInfo.getContents().size
        folderInfo.add(member)
        // Rank is the source of truth for folder contents, so the cell
        // fields are unused; -1 matches how collection members are added
        // elsewhere (LauncherAccessibilityDelegate).
        launcher.modelWriter.addItemToDatabase(member, folderInfo.id, -1, -1, -1)
    }

    /**
     * Finds a free workspace cell for [item], mirroring
     * LauncherAccessibilityDelegate.findSpaceOnWorkspace. Returns the screen
     * id and fills [outCell], or -1 when no screen could be made available.
     */
    private fun findFreeWorkspaceCell(
        item: ItemInfo,
        outCell: IntArray,
    ): Int {
        val launcher = context.launcherNullable ?: return -1
        val workspace = launcher.workspace
        val screens = workspace.screenOrder
        for (index in 0 until screens.size()) {
            val layout = workspace.getPageAt(index) as? CellLayout ?: continue
            if (layout.findCellForSpan(outCell, item.spanX, item.spanY)) {
                return screens.get(index)
            }
        }
        workspace.addExtraEmptyScreens()
        val emptyScreenIds = workspace.commitExtraEmptyScreens()
        if (emptyScreenIds.isEmpty) {
            return -1
        }
        val screenId = emptyScreenIds.array.get(0)
        val layout = workspace.getScreenWithId(screenId)
        return if (layout.findCellForSpan(outCell, item.spanX, item.spanY)) {
            screenId
        } else {
            -1
        }
    }

    /**
     * Opens the folder layer on the folder with [folderId], cross-zooming from
     * the hub. Does nothing when there is no such folder (in particular when
     * there are no folders at all).
     */
    private fun openFolder(folderId: Int) {
        val index = currentEntries.indexOfFirst { it.info.id == folderId }
        if (index < 0) return
        openFolderId = folderId
        lastFolderId = folderId
        folderPages.showFolder(index)
        rebuildDock()
        animateLayers(opening = true)
    }

    /** Refreshes the section header: space count, page dots and arrow states. */
    private fun updateHubHeader() {
        hubCountBadge.text =
            resources.getQuantityString(
                R.plurals.folder_home_space_count,
                totalFolders,
                totalFolders,
            )
        val pageCount = folderPager.pageCount
        val current = folderPager.currentPage
        hubDots.removeAllViews()
        for (index in 0 until pageCount) {
            hubDots.addView(createPageDot(index == current))
        }
        val hasPrev = current > 0
        prevPageButton.isEnabled = hasPrev
        prevPageButton.alpha = if (hasPrev) 1f else DISABLED_BUTTON_ALPHA
        val hasNext = current < pageCount - 1
        nextPageButton.isEnabled = hasNext
        nextPageButton.alpha = if (hasNext) 1f else DISABLED_BUTTON_ALPHA
    }

    private fun configurePageButton(
        button: TextView,
        glyph: String,
        descriptionRes: Int,
        onClick: () -> Unit,
    ) {
        button.apply {
            text = glyph
            contentDescription = context.getString(descriptionRes)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, PAGE_BUTTON_TEXT_SIZE_SP)
            gravity = Gravity.CENTER
            background = circleBackground()
            isClickable = true
            applyPressFeedback()
            setOnClickListener { onClick() }
        }
    }

    /** A page dot: elongated and bright for the current page, small and dim otherwise. */
    private fun createPageDot(active: Boolean): View {
        val dot = View(context)
        val widthDp = if (active) DOT_ACTIVE_WIDTH_DP else DOT_SIZE_DP
        dot.layoutParams =
            LinearLayout.LayoutParams(dp(widthDp), dp(DOT_SIZE_DP)).apply {
                val margin = dp(DOT_MARGIN_DP)
                setMargins(margin, 0, margin, 0)
            }
        dot.background =
            GradientDrawable().apply {
                cornerRadius = dp(DOT_SIZE_DP).toFloat() / 2
                setColor(
                    if (active) {
                        Color.WHITE
                    } else {
                        withAlpha(Color.WHITE, DOT_INACTIVE_ALPHA)
                    },
                )
            }
        return dot
    }

    /** Rebuilds the common dock: two app slots, hub toggle, two app slots. */
    private fun rebuildDock() {
        dockRoot.removeAllViews()
        for (slotIndex in 0 until DOCK_SLOT_COUNT) {
            if (slotIndex == DOCK_SLOT_COUNT / 2) {
                dockRoot.addView(createDockCenterButton())
            }
            dockRoot.addView(
                createDockSlot(dockEntries.getOrNull(slotIndex)),
                LinearLayout.LayoutParams(0, dp(DOCK_SLOT_HEIGHT_DP), 1f),
            )
        }
    }

    private fun createDockSlot(item: ItemInfoWithIcon?): View {
        val slot =
            FrameLayout(context).apply {
                isClickable = true
                applyPressFeedback(DOCK_PRESS_SCALE)
                contentDescription = item?.title?.toString()
                    ?: context.getString(R.string.folder_home_open_all_apps)
                if (item != null) {
                    tag = item
                    setOnClickListener(ItemClickHandler.INSTANCE)
                } else {
                    setOnClickListener { openAllApps() }
                }
            }
        if (item != null) {
            val icon =
                ImageView(context).apply {
                    setImageDrawable(FolderIconLoader.loadIcon(context, item))
                }
            slot.addView(
                icon,
                LayoutParams(dp(DOCK_ICON_SIZE_DP), dp(DOCK_ICON_SIZE_DP)).apply {
                    gravity = Gravity.CENTER
                },
            )
        } else {
            val plus =
                TextView(context).apply {
                    text = DOCK_EMPTY_GLYPH
                    setTextColor(Color.WHITE)
                    alpha = SECONDARY_TEXT_ALPHA
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, DOCK_EMPTY_TEXT_SIZE_SP)
                    gravity = Gravity.CENTER
                    background =
                        GradientDrawable().apply {
                            setColor(withAlpha(Color.WHITE, DOCK_EMPTY_FILL_ALPHA))
                            setStroke(dp(1), withAlpha(Color.WHITE, DOCK_EMPTY_STROKE_ALPHA))
                            cornerRadius = dp(DOCK_EMPTY_CORNER_RADIUS_DP).toFloat()
                        }
                }
            slot.addView(
                plus,
                LayoutParams(dp(DOCK_ICON_SIZE_DP), dp(DOCK_ICON_SIZE_DP)).apply {
                    gravity = Gravity.CENTER
                },
            )
        }
        return slot
    }

    private fun createDockCenterButton(): View {
        val inFolderMode = isInFolderMode()
        val enabled = inFolderMode || currentEntries.isNotEmpty()
        val labelRes =
            if (inFolderMode) {
                R.string.folder_home_dock_to_spaces
            } else {
                R.string.folder_home_dock_showing_spaces
            }
        val button =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = dockCenterBackground()
                elevation = dp(DOCK_CENTER_ELEVATION_DP).toFloat()
                isClickable = true
                isEnabled = enabled
                alpha = if (enabled) 1f else DISABLED_BUTTON_ALPHA
                contentDescription = context.getString(labelRes)
                applyPressFeedback(DOCK_PRESS_SCALE)
                setOnClickListener { toggleDockHub() }
            }
        val glyph =
            TextView(context).apply {
                text = DOCK_CENTER_GLYPH
                setTextColor(DOCK_CENTER_TEXT_COLOR)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, DOCK_CENTER_GLYPH_SIZE_SP)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                includeFontPadding = false
            }
        button.addView(glyph)
        val label =
            TextView(context).apply {
                text = context.getString(labelRes)
                setTextColor(DOCK_CENTER_TEXT_COLOR)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, DOCK_CENTER_LABEL_SIZE_SP)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                includeFontPadding = false
            }
        button.addView(label)
        button.layoutParams =
            LinearLayout
                .LayoutParams(
                    dp(DOCK_CENTER_WIDTH_DP),
                    dp(DOCK_SLOT_HEIGHT_DP),
                ).apply {
                    marginStart = dp(DOCK_CENTER_MARGIN_DP)
                    marginEnd = dp(DOCK_CENTER_MARGIN_DP)
                }
        return button
    }

    /**
     * The dock center button is the one solid surface in a glass dock, so
     * it carries the depth: a vertical gradient, a gloss highlight across
     * the top half, a brighter top edge than bottom edge, and (set by the
     * caller) real elevation for its shadow.
     */
    private fun dockCenterBackground(): LayerDrawable {
        val radius = dp(DOCK_CENTER_CORNER_RADIUS_DP).toFloat()
        val base = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(DOCK_CENTER_TOP_COLOR, DOCK_CENTER_BOTTOM_COLOR),
        ).apply {
            cornerRadius = radius
            setStroke(dp(1), DOCK_CENTER_BORDER_COLOR)
        }
        val gloss = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                withAlpha(Color.WHITE, DOCK_CENTER_GLOSS_ALPHA),
                withAlpha(Color.WHITE, 0),
            ),
        ).apply {
            cornerRadius = radius
        }
        val highlight = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = radius
            setStroke(dp(1), withAlpha(Color.WHITE, DOCK_CENTER_HIGHLIGHT_ALPHA))
        }
        return LayerDrawable(arrayOf(base, gloss, highlight)).apply {
            setLayerInset(1, dp(1), dp(1), dp(1), dp(DOCK_CENTER_GLOSS_INSET_DP))
            setLayerInset(2, dp(1), dp(1), dp(1), dp(1))
        }
    }

    private fun openAllApps() {
        context.launcherNullable?.stateManager?.goToState(LauncherState.ALL_APPS)
    }

    private fun dockBackground(): GradientDrawable = GradientDrawable().apply {
        setColor(DOCK_FILL_COLOR)
        setStroke(dp(1), withAlpha(Color.WHITE, DOCK_STROKE_ALPHA))
        cornerRadius = dp(DOCK_CORNER_RADIUS_DP).toFloat()
    }

    /** First carousel page: live clock and date over battery/space chips. */
    private fun createClockWidgetPage(): View {
        val card = createWidgetCard()
        widgetClock.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, CLOCK_TEXT_SIZE_SP)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }
        card.addView(widgetClock)
        widgetDate.apply {
            setTextColor(Color.WHITE)
            alpha = DATE_TEXT_ALPHA
            setTextSize(TypedValue.COMPLEX_UNIT_SP, DATE_TEXT_SIZE_SP)
        }
        card.addView(
            widgetDate,
            LinearLayout
                .LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(DATE_MARGIN_TOP_DP)
                },
        )
        val chips =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
        configureWidgetChip(widgetBatteryChip)
        chips.addView(widgetBatteryChip)
        configureWidgetChip(widgetSpacesChip)
        chips.addView(
            widgetSpacesChip,
            LinearLayout
                .LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(WIDGET_CHIP_MARGIN_START_DP)
                },
        )
        card.addView(
            chips,
            LinearLayout
                .LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(WIDGET_CHIP_ROW_MARGIN_TOP_DP)
                },
        )
        return card
    }

    /** A carousel page with a small title over a summary body text. */
    private fun createSummaryWidgetPage(
        titleRes: Int,
        body: TextView,
    ): View {
        val card = createWidgetCard()
        val title =
            TextView(context).apply {
                text = context.getString(titleRes)
                setTextColor(Color.WHITE)
                alpha = SECONDARY_TEXT_ALPHA
                setTextSize(TypedValue.COMPLEX_UNIT_SP, SECTION_LABEL_TEXT_SIZE_SP)
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = LABEL_LETTER_SPACING
            }
        card.addView(title)
        body.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, WIDGET_SUMMARY_TEXT_SIZE_SP)
            setLineSpacing(0f, WIDGET_SUMMARY_LINE_SPACING)
        }
        card.addView(
            body,
            LinearLayout
                .LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(WIDGET_SUMMARY_MARGIN_TOP_DP)
                },
        )
        return card
    }

    private fun createWidgetCard(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        background = glassBackground(WIDGET_CARD_CORNER_RADIUS_DP)
        val paddingH = dp(WIDGET_CARD_PADDING_H_DP)
        val paddingV = dp(WIDGET_CARD_PADDING_V_DP)
        setPadding(paddingH, paddingV, paddingH, paddingV)
    }

    private fun configureWidgetChip(chip: TextView) {
        chip.apply {
            background = badgeBackground()
            setTextColor(withAlpha(Color.WHITE, BADGE_TEXT_ALPHA))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, WIDGET_CHIP_TEXT_SIZE_SP)
            val paddingH = dp(WIDGET_CHIP_PADDING_H_DP)
            val paddingV = dp(WIDGET_CHIP_PADDING_V_DP)
            setPadding(paddingH, paddingV, paddingH, paddingV)
        }
    }

    /** Refreshes the carousel dots to match the settled widget page. */
    private fun updateWidgetDots() {
        widgetDots.removeAllViews()
        for (index in 0 until widgetPager.pageCount) {
            widgetDots.addView(createPageDot(index == widgetPager.currentPage))
        }
    }

    /** Refreshes the space/dock summary pages and the spaces chip. */
    private fun updateWidgetSummaries() {
        widgetSpacesChip.text =
            resources.getQuantityString(
                R.plurals.folder_home_space_count,
                totalFolders,
                totalFolders,
            )
        val totalApps = currentEntries.sumOf { it.appCount }
        val largest = currentEntries.maxByOrNull { it.appCount }
        widgetSpacesSummary.text =
            if (largest == null) {
                context.getString(R.string.folder_home_widget_spaces_empty)
            } else {
                // Compose from plural-aware pieces so every count agrees
                // ("1 space", "1 app") instead of only the first one.
                context.getString(
                    R.string.folder_home_widget_spaces_summary,
                    resources.getQuantityString(
                        R.plurals.folder_home_spaces_count,
                        totalFolders,
                        totalFolders,
                    ),
                    resources.getQuantityString(
                        R.plurals.folder_home_app_count,
                        totalApps,
                        totalApps,
                    ),
                    context.getString(
                        R.string.folder_home_widget_largest,
                        largest.title,
                        resources.getQuantityString(
                            R.plurals.folder_home_app_count,
                            largest.appCount,
                            largest.appCount,
                        ),
                    ),
                )
            }
        val dockNames =
            dockEntries
                .mapNotNull { it.title?.toString() }
                .filter { it.isNotEmpty() }
        widgetDockSummary.text =
            if (dockNames.isEmpty()) {
                context.getString(R.string.folder_home_widget_dock_empty)
            } else {
                context.getString(
                    R.string.folder_home_widget_dock_summary,
                    dockNames.joinToString(WIDGET_DOCK_NAME_SEPARATOR),
                )
            }
    }

    private fun updateClock() {
        val now = Date()
        val locale = Locale.getDefault()
        widgetClock.text = SimpleDateFormat(CLOCK_PATTERN, locale).format(now)
        val datePattern =
            if (locale.language == Locale.JAPANESE.language) {
                DATE_PATTERN_JA
            } else {
                DATE_PATTERN_DEFAULT
            }
        widgetDate.text = SimpleDateFormat(datePattern, locale).format(now)
        updateBatteryChip()
    }

    /** Reads the sticky battery intent; refreshed on the minute clock tick. */
    private fun updateBatteryChip() {
        val battery =
            context.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            )
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level < 0 || scale <= 0) {
            widgetBatteryChip.visibility = View.GONE
            return
        }
        widgetBatteryChip.visibility = View.VISIBLE
        val percent = level * BATTERY_PERCENT_SCALE / scale
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging =
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        widgetBatteryChip.text =
            context.getString(
                if (charging) {
                    R.string.folder_home_widget_battery_charging
                } else {
                    R.string.folder_home_widget_battery
                },
                percent,
            )
    }

    private fun delayToNextMinuteMs(): Long {
        val calendar = Calendar.getInstance()
        val millisIntoMinute =
            calendar.get(Calendar.SECOND) * MILLIS_IN_SECOND + calendar.get(Calendar.MILLISECOND)
        return (MILLIS_IN_MINUTE - millisIntoMinute).toLong()
    }

    private fun cardBackground(accentColor: Int): GradientDrawable = GradientDrawable().apply {
        setColor(withAlpha(accentColor, CARD_FILL_ALPHA))
        setStroke(dp(1), withAlpha(Color.WHITE, CARD_STROKE_ALPHA))
        cornerRadius = dp(CARD_CORNER_RADIUS_DP).toFloat()
    }

    private fun glassBackground(cornerRadiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(withAlpha(Color.WHITE, GLASS_FILL_ALPHA))
        setStroke(dp(1), withAlpha(Color.WHITE, GLASS_STROKE_ALPHA))
        cornerRadius = dp(cornerRadiusDp).toFloat()
    }

    private fun badgeBackground(): GradientDrawable = GradientDrawable().apply {
        setColor(withAlpha(Color.WHITE, BADGE_FILL_ALPHA))
        cornerRadius = dp(BADGE_CORNER_RADIUS_DP).toFloat()
    }

    private fun circleBackground(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(withAlpha(Color.WHITE, PAGE_BUTTON_FILL_ALPHA))
    }

    private fun withAlpha(
        color: Int,
        alpha: Int,
    ): Int = (color and 0x00FFFFFF) or (alpha shl 24)

    private fun dp(value: Int): Int = TypedValue
        .applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()

    companion object {
        private const val SCRIM_COLOR = 0xA620202A.toInt()

        private const val NO_FOLDER_ID = -1
        private const val LAYER_TRANSITION_DURATION_MS = 620L
        private const val HUB_LAYER_END_SCALE = 0.94f
        private const val HUB_LAYER_END_TRANSLATION_DP = -18
        private const val FOLDER_LAYER_START_SCALE = 1.06f
        private const val FOLDER_LAYER_START_TRANSLATION_DP = 26
        private const val LAYER_BLUR_RADIUS_DP = 14f
        private const val MIN_BLUR_RADIUS_DP = 0.1f

        // cubic-bezier(0.22, 1, 0.36, 1), the prototype's layer easing.
        private val LAYER_TRANSITION_INTERPOLATOR = PathInterpolator(0.22f, 1f, 0.36f, 1f)

        private const val HORIZONTAL_PADDING_DP = 20
        private const val TOP_PADDING_DP = 28
        private const val DOCK_RESERVED_BOTTOM_DP = 104
        private const val ZONE_GAP_DP = 16
        private const val FOLDER_GRID_HEIGHT_DP = 306

        private const val GRID_COLUMNS = 2
        private const val GRID_ROWS = 3
        private const val FOLDERS_PER_PAGE = GRID_COLUMNS * GRID_ROWS
        private const val CARD_MARGIN_DP = 6
        private const val CARD_PADDING_DP = 12
        private const val CARD_TEXT_MARGIN_DP = 4
        private const val CARD_CORNER_RADIUS_DP = 22
        private const val CARD_FILL_ALPHA = 0x40
        private const val CARD_STROKE_ALPHA = 0x33

        private const val PREVIEW_ITEM_COUNT = 4
        private const val PREVIEW_ICON_SIZE_DP = 28
        private const val PREVIEW_ICON_MARGIN_DP = 6
        private const val ACCENT_DOT_SIZE_DP = 10
        private const val CHEVRON_TEXT_SIZE_SP = 18f
        private const val CHEVRON_GLYPH = "›"

        private const val HEADER_MARGIN_TOP_DP = 10
        private const val SECTION_LABEL_TEXT_SIZE_SP = 11f
        private const val LABEL_LETTER_SPACING = 0.12f
        private const val WIDGET_CARD_CORNER_RADIUS_DP = 26
        private const val WIDGET_CARD_MIN_HEIGHT_DP = 160
        private const val WIDGET_CARD_PADDING_H_DP = 20
        private const val WIDGET_CARD_PADDING_V_DP = 16
        private const val WIDGET_CHIP_TEXT_SIZE_SP = 11f
        private const val WIDGET_CHIP_PADDING_H_DP = 10
        private const val WIDGET_CHIP_PADDING_V_DP = 4
        private const val WIDGET_CHIP_MARGIN_START_DP = 8
        private const val WIDGET_CHIP_ROW_MARGIN_TOP_DP = 12
        private const val WIDGET_SUMMARY_TEXT_SIZE_SP = 15f
        private const val WIDGET_SUMMARY_LINE_SPACING = 1.35f
        private const val WIDGET_SUMMARY_MARGIN_TOP_DP = 10
        private const val WIDGET_DOCK_NAME_SEPARATOR = " · "
        private const val BATTERY_PERCENT_SCALE = 100
        private const val GLASS_FILL_ALPHA = 0x2E
        private const val GLASS_STROKE_ALPHA = 0x47
        private const val CLOCK_TEXT_SIZE_SP = 40f
        private const val CLOCK_PATTERN = "HH:mm"
        private const val DATE_TEXT_SIZE_SP = 13f
        private const val DATE_TEXT_ALPHA = 0.75f
        private const val DATE_MARGIN_TOP_DP = 2
        private const val DATE_PATTERN_JA = "M月d日 (E)"
        private const val DATE_PATTERN_DEFAULT = "EEE, MMM d"
        private const val MILLIS_IN_MINUTE = 60_000
        private const val MILLIS_IN_SECOND = 1_000

        private const val HUB_TITLE_TEXT_SIZE_SP = 16f
        private const val BADGE_TEXT_SIZE_SP = 10f
        private const val BADGE_TEXT_ALPHA = 0xD9
        private const val BADGE_FILL_ALPHA = 0x26
        private const val BADGE_CORNER_RADIUS_DP = 10
        private const val BADGE_PADDING_H_DP = 8
        private const val BADGE_PADDING_V_DP = 2
        private const val BADGE_MARGIN_START_DP = 8
        private const val PAGE_BUTTON_SIZE_DP = 28
        private const val PAGE_BUTTON_TEXT_SIZE_SP = 20f
        private const val PAGE_BUTTON_FILL_ALPHA = 0x1A
        private const val DISABLED_BUTTON_ALPHA = 0.35f
        private const val NEW_FOLDER_GLYPH = "+"
        private const val LAYOUT_GLYPH = "⇅"
        private const val LAYOUT_PREFS_NAME = "folder_home_layout"
        private const val LAYOUT_BACKUP_KEY = "layout_backup"
        private const val LAYOUT_IMPORT_MIN_LINES = 8
        private const val PREV_PAGE_GLYPH = "‹"
        private const val NEXT_PAGE_GLYPH = "›"
        private const val DOT_SIZE_DP = 6
        private const val DOT_ACTIVE_WIDTH_DP = 16
        private const val DOT_MARGIN_DP = 2
        private const val DOT_INACTIVE_ALPHA = 0x59
        private const val DOTS_MARGIN_H_DP = 4

        private const val DOCK_SLOT_COUNT = 4
        private const val DOCK_MARGIN_H_DP = 16
        private const val DOCK_MARGIN_BOTTOM_DP = 12
        private const val DOCK_PADDING_DP = 8
        private const val DOCK_ELEVATION_DP = 10
        private const val DOCK_CORNER_RADIUS_DP = 28
        private const val DOCK_FILL_COLOR = 0x940F172A.toInt()
        private const val DOCK_STROKE_ALPHA = 0x33
        private const val DOCK_SLOT_HEIGHT_DP = 54
        private const val DOCK_ICON_SIZE_DP = 48
        private const val DOCK_PRESS_SCALE = 0.92f
        private const val DOCK_EMPTY_GLYPH = "+"
        private const val DOCK_EMPTY_TEXT_SIZE_SP = 20f
        private const val DOCK_EMPTY_FILL_ALPHA = 0x14
        private const val DOCK_EMPTY_STROKE_ALPHA = 0x29
        private const val DOCK_EMPTY_CORNER_RADIUS_DP = 16
        private const val DOCK_CENTER_WIDTH_DP = 68
        private const val DOCK_CENTER_MARGIN_DP = 4
        private const val DOCK_CENTER_CORNER_RADIUS_DP = 18
        private const val DOCK_CENTER_BORDER_COLOR = 0xFF6366F1.toInt()
        private const val DOCK_CENTER_TEXT_COLOR = 0xFF1E1B4B.toInt()
        private const val DOCK_CENTER_GLYPH = "▦"
        private const val DOCK_CENTER_GLYPH_SIZE_SP = 20f
        private const val DOCK_CENTER_TOP_COLOR = 0xFFFFFFFF.toInt()
        private const val DOCK_CENTER_BOTTOM_COLOR = 0xFFC7D2FE.toInt()
        private const val DOCK_CENTER_ELEVATION_DP = 6
        private const val DOCK_CENTER_GLOSS_ALPHA = 0x8C
        private const val DOCK_CENTER_GLOSS_INSET_DP = 26
        private const val DOCK_CENTER_HIGHLIGHT_ALPHA = 0xB3
        private const val SWIPE_UP_THRESHOLD_DP = 56
        private const val SWIPE_UP_AXIS_RATIO = 1.5f
        private const val AUTO_PREVIEW_NAME_COUNT = 4
        private const val DOCK_CENTER_LABEL_SIZE_SP = 9f

        private const val EMPTY_TEXT_SIZE_SP = 15f
        private const val EMPTY_PADDING_DP = 24
        private const val ACCENT_PREFS_NAME = "folder_home_accent_colors"
        private const val NO_ACCENT_CHOICE = -1
        private const val ORDER_PREFS_NAME = "folder_home_order"
        private const val ORDER_KEY = "folder_order"
        private const val ORDER_SEPARATOR = ","
        private const val FOLDER_NAME_TEXT_SIZE_SP = 13f
        private const val APP_COUNT_TEXT_SIZE_SP = 11f
        private const val SECONDARY_TEXT_ALPHA = 0.7f

        private val ACCENT_COLOR_NAMES =
            intArrayOf(
                R.string.folder_home_accent_red,
                R.string.folder_home_accent_purple,
                R.string.folder_home_accent_indigo,
                R.string.folder_home_accent_blue,
                R.string.folder_home_accent_teal,
                R.string.folder_home_accent_green,
                R.string.folder_home_accent_amber,
                R.string.folder_home_accent_orange,
            )

        private val ACCENT_COLOR_KEYS =
            arrayOf(
                "red",
                "purple",
                "indigo",
                "blue",
                "teal",
                "green",
                "amber",
                "orange",
            )

        private val ACCENT_COLORS =
            intArrayOf(
                0xFFEF5350.toInt(),
                0xFFAB47BC.toInt(),
                0xFF5C6BC0.toInt(),
                0xFF29B6F6.toInt(),
                0xFF26A69A.toInt(),
                0xFF9CCC65.toInt(),
                0xFFFFCA28.toInt(),
                0xFFFF7043.toInt(),
            )

        /** Workspace position order (screen, then row, then column), then title. */
        private val FOLDER_ORDER: Comparator<FolderInfo> =
            compareBy(
                { info: FolderInfo -> containerRank(info.container) },
                { info: FolderInfo -> info.screenId },
                { info: FolderInfo -> info.cellY },
                { info: FolderInfo -> info.cellX },
                { info: FolderInfo -> info.title?.toString()?.lowercase() ?: "" },
                { info: FolderInfo -> info.id },
            )

        private fun containerRank(container: Int): Int = when (container) {
            CONTAINER_DESKTOP -> 0
            CONTAINER_HOTSEAT -> 1
            else -> 2
        }
    }
}
