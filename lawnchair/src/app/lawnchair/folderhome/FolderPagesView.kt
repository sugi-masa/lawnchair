package app.lawnchair.folderhome

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.android.launcher3.R
import com.android.launcher3.model.data.FolderInfo
import com.android.launcher3.model.data.ItemInfo
import com.android.launcher3.model.data.ItemInfoWithIcon
import com.android.launcher3.touch.ItemClickHandler

/** Display-ready snapshot of one folder, shared by the hub cards and the folder pages. */
data class FolderEntry(
    val info: FolderInfo,
    val title: String,
    val appCount: Int,
    val previewItems: List<ItemInfoWithIcon>,
    val apps: List<ItemInfo>,
    val accentColor: Int,
)

/**
 * The lower layer of the folder home: one page per folder, paged horizontally.
 *
 * A fixed header carries a back button to the hub, the current folder's name and
 * previous/next folder buttons. Below it, a row of pill tabs jumps straight to
 * any folder and follows the current page. Each page opens with a summary card
 * in the folder's accent color, then shows the folder's apps in a four-column
 * grid that scrolls vertically, with an operation hint at the bottom. The
 * page's sections fade and rise in with a short stagger when it becomes the
 * current page. Horizontal paging and vertical
 * scrolling stay apart because the pager only intercepts gestures that are
 * mostly horizontal, leaving the rest to the page's scroll view.
 */
class FolderPagesView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    private val folderNameLabel = TextView(context)
    private val folderCountBadge = TextView(context)
    private val prevFolderButton = TextView(context)
    private val nextFolderButton = TextView(context)
    private val tabsScroll = HorizontalScrollView(context)
    private val tabsRow = LinearLayout(context)
    private val pager = FolderHubPager(context)

    private var entries: List<FolderEntry> = emptyList()
    private var tabViews: List<TextView> = emptyList()
    private var pageViews: List<View> = emptyList()
    private var lastAnimatedIndex = -1

    /** Called when the header back button is tapped. */
    var onBackRequested: (() -> Unit)? = null

    /** Called when an app cell is long-pressed (unit 14: move / remove menu). */
    var onAppLongPressed: ((FolderEntry, ItemInfo) -> Unit)? = null

    /** Index of the folder currently shown, or -1 when there are no folders. */
    val currentFolderIndex: Int
        get() = if (entries.isEmpty()) -1 else pager.currentPage

    init {
        orientation = VERTICAL
        setPadding(
            dp(HORIZONTAL_PADDING_DP),
            dp(TOP_PADDING_DP),
            dp(HORIZONTAL_PADDING_DP),
            dp(BOTTOM_PADDING_DP),
        )

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backButton = TextView(context).apply {
            text = context.getString(R.string.folder_home_back_to_spaces)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, BACK_TEXT_SIZE_SP)
            gravity = Gravity.CENTER
            background = pillBackground(withAlpha(Color.WHITE, BACK_FILL_ALPHA))
            val paddingH = dp(BACK_PADDING_H_DP)
            val paddingV = dp(BACK_PADDING_V_DP)
            setPadding(paddingH, paddingV, paddingH, paddingV)
            isClickable = true
            applyPressFeedback()
            setOnClickListener { onBackRequested?.invoke() }
        }
        header.addView(backButton)
        folderNameLabel.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, FOLDER_NAME_TEXT_SIZE_SP)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(
            folderNameLabel,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(NAME_MARGIN_START_DP)
                marginEnd = dp(NAME_MARGIN_END_DP)
            },
        )
        folderCountBadge.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, COUNT_BADGE_TEXT_SIZE_SP)
            gravity = Gravity.CENTER
            background = pillBackground(withAlpha(Color.WHITE, COUNT_BADGE_FILL_ALPHA))
            val paddingH = dp(COUNT_BADGE_PADDING_H_DP)
            val paddingV = dp(COUNT_BADGE_PADDING_V_DP)
            setPadding(paddingH, paddingV, paddingH, paddingV)
        }
        header.addView(
            folderCountBadge,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(COUNT_BADGE_MARGIN_END_DP)
            },
        )
        configureNavButton(prevFolderButton, PREV_GLYPH, R.string.folder_home_prev_folder) {
            pager.goToPage(pager.currentPage - 1)
        }
        header.addView(
            prevFolderButton,
            LayoutParams(dp(NAV_BUTTON_SIZE_DP), dp(NAV_BUTTON_SIZE_DP)),
        )
        configureNavButton(nextFolderButton, NEXT_GLYPH, R.string.folder_home_next_folder) {
            pager.goToPage(pager.currentPage + 1)
        }
        header.addView(
            nextFolderButton,
            LayoutParams(dp(NAV_BUTTON_SIZE_DP), dp(NAV_BUTTON_SIZE_DP)).apply {
                marginStart = dp(NAV_BUTTON_MARGIN_DP)
            },
        )
        addView(header)

        tabsScroll.apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        tabsRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabsScroll.addView(
            tabsRow,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        addView(
            tabsScroll,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(TABS_MARGIN_TOP_DP)
            },
        )

        // Folder-to-folder turns settle a touch slower than hub paging (Canvas).
        pager.settleDurationMs = FolderHubPager.FOLDER_SETTLE_DURATION_MS
        pager.onPageChangeListener = { updateHeaderAndTabs() }
        addView(
            pager,
            LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(PAGER_MARGIN_TOP_DP)
            },
        )
    }

    /** Rebuilds pages and tabs from [newEntries], keeping the shown folder when possible. */
    fun setFolders(newEntries: List<FolderEntry>) {
        entries = newEntries
        // Tabs first: the pager's page-change listener syncs against them, so
        // they must already match the new entries when the pages are swapped.
        rebuildTabs()
        pageViews = entries.map { createAppPage(it) }
        lastAnimatedIndex = -1
        pager.setPages(pageViews, pager.currentPage)
        updateHeaderAndTabs()
    }

    /** Shows the folder at [index] immediately, without the pager settle animation. */
    fun showFolder(index: Int) {
        if (entries.isEmpty()) return
        pager.jumpToPage(index)
        // Re-entering the lower layer replays the stagger even for the same folder.
        lastAnimatedIndex = -1
        updateHeaderAndTabs()
    }

    private fun rebuildTabs() {
        tabsRow.removeAllViews()
        tabViews = entries.mapIndexed { index, entry ->
            val tab = TextView(context).apply {
                text = entry.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, TAB_TEXT_SIZE_SP)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                val paddingH = dp(TAB_PADDING_H_DP)
                val paddingV = dp(TAB_PADDING_V_DP)
                setPadding(paddingH, paddingV, paddingH, paddingV)
                isClickable = true
                applyPressFeedback()
                setOnClickListener { pager.goToPage(index) }
            }
            tabsRow.addView(
                tab,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) {
                        marginStart = dp(TAB_MARGIN_DP)
                    }
                },
            )
            tab
        }
    }

    /** Syncs the folder name, nav button states and tab highlight with the current page. */
    private fun updateHeaderAndTabs() {
        val index = currentFolderIndex
        val currentEntry = entries.getOrNull(index)
        folderNameLabel.text = currentEntry?.title ?: ""
        folderCountBadge.text = currentEntry?.let {
            resources.getQuantityString(
                R.plurals.folder_home_app_count,
                it.appCount,
                it.appCount,
            )
        } ?: ""
        folderCountBadge.visibility = if (currentEntry == null) View.GONE else View.VISIBLE
        val hasPrev = index > 0
        prevFolderButton.isEnabled = hasPrev
        prevFolderButton.alpha = if (hasPrev) 1f else DISABLED_BUTTON_ALPHA
        val hasNext = index >= 0 && index < entries.size - 1
        nextFolderButton.isEnabled = hasNext
        nextFolderButton.alpha = if (hasNext) 1f else DISABLED_BUTTON_ALPHA
        tabViews.forEachIndexed { tabIndex, tab ->
            val entry = entries.getOrNull(tabIndex) ?: return@forEachIndexed
            val active = tabIndex == index
            tab.background = pillBackground(
                if (active) Color.WHITE else withAlpha(Color.WHITE, TAB_INACTIVE_FILL_ALPHA),
            )
            tab.setTextColor(if (active) ACTIVE_TAB_TEXT_COLOR else Color.WHITE)
            tab.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tab.alpha = if (active) 1f else INACTIVE_TAB_TEXT_ALPHA
        }
        if (index >= 0 && index != lastAnimatedIndex) {
            lastAnimatedIndex = index
            pageViews.getOrNull(index)?.let { animatePageSections(it) }
        }
        val activeTab = tabViews.getOrNull(index) ?: return
        tabsScroll.post {
            val target = activeTab.left - (tabsScroll.width - activeTab.width) / 2
            tabsScroll.smoothScrollTo(maxOf(0, target), 0)
        }
    }

    private fun createAppPage(entry: FolderEntry): View {
        val scroll = ScrollView(context)
        val list = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        list.addView(
            createSummaryCard(entry),
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(SUMMARY_MARGIN_BOTTOM_DP)
            },
        )
        entry.apps.chunked(APPS_PER_ROW).forEach { rowApps ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
            }
            for (column in 0 until APPS_PER_ROW) {
                val cell = if (column < rowApps.size) {
                    createAppCell(entry, rowApps[column])
                } else {
                    View(context)
                }
                row.addView(cell, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
            list.addView(
                row,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
        }
        val hint = TextView(context).apply {
            text = context.getString(R.string.folder_home_page_hint)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, PAGE_HINT_TEXT_SIZE_SP)
            gravity = Gravity.CENTER
            alpha = PAGE_HINT_TEXT_ALPHA
        }
        list.addView(
            hint,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(PAGE_HINT_MARGIN_TOP_DP)
                bottomMargin = dp(PAGE_HINT_MARGIN_BOTTOM_DP)
            },
        )
        scroll.addView(
            list,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        return scroll
    }

    /**
     * The folder's summary card: an accent-color gradient carrying the app
     * count and the first few app names, so the page reads at a glance before
     * the grid below it.
     */
    private fun createSummaryCard(entry: FolderEntry): View {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    withAlpha(entry.accentColor, SUMMARY_GRADIENT_START_ALPHA),
                    withAlpha(entry.accentColor, SUMMARY_GRADIENT_END_ALPHA),
                ),
            ).apply {
                cornerRadius = dp(SUMMARY_CORNER_RADIUS_DP).toFloat()
                setStroke(dp(1), withAlpha(Color.WHITE, SUMMARY_STROKE_ALPHA))
            }
            val padding = dp(SUMMARY_PADDING_DP)
            setPadding(padding, padding, padding, padding)
        }
        val title = TextView(context).apply {
            text = resources.getQuantityString(
                R.plurals.folder_home_app_count,
                entry.appCount,
                entry.appCount,
            )
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, SUMMARY_TITLE_TEXT_SIZE_SP)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(title)
        val firstApps = entry.apps
            .take(SUMMARY_PREVIEW_COUNT)
            .mapNotNull { it.title?.toString()?.takeIf { name -> name.isNotEmpty() } }
        val supplement = TextView(context).apply {
            text = if (firstApps.isEmpty()) {
                context.getString(R.string.folder_home_summary_empty)
            } else {
                context.getString(
                    R.string.folder_home_summary_apps,
                    firstApps.joinToString(SUMMARY_NAME_SEPARATOR),
                )
            }
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, SUMMARY_SUPPLEMENT_TEXT_SIZE_SP)
            alpha = SUMMARY_SUPPLEMENT_TEXT_ALPHA
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(
            supplement,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(SUMMARY_SUPPLEMENT_MARGIN_TOP_DP)
            },
        )
        return card
    }

    /**
     * Fades and rises the page's sections (summary card, app rows, hint) in
     * sequence, following the Canvas prototype's stagger. The delay is capped
     * so long folders do not keep the last rows hidden.
     */
    private fun animatePageSections(page: View) {
        val list = (page as? ScrollView)?.getChildAt(0) as? LinearLayout ?: return
        for (i in 0 until list.childCount) {
            val section = list.getChildAt(i)
            section.animate().cancel()
            section.alpha = 0f
            section.translationY = dp(STAGGER_RISE_DP).toFloat()
            section.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(minOf(i, STAGGER_MAX_STEPS) * STAGGER_STEP_MS)
                .setDuration(STAGGER_DURATION_MS)
                .start()
        }
    }

    private fun createAppCell(entry: FolderEntry, item: ItemInfo): View {
        val cell = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val paddingV = dp(CELL_PADDING_V_DP)
            setPadding(dp(CELL_PADDING_H_DP), paddingV, dp(CELL_PADDING_H_DP), paddingV)
            isClickable = true
            isLongClickable = true
            tag = item
            contentDescription = item.title?.toString()
            applyPressFeedback()
            setOnClickListener(ItemClickHandler.INSTANCE)
            setOnLongClickListener {
                onAppLongPressed?.invoke(entry, item)
                true
            }
        }
        val icon = ImageView(context).apply {
            (item as? ItemInfoWithIcon)?.let { setImageDrawable(it.newIcon(context)) }
        }
        cell.addView(
            icon,
            LayoutParams(dp(APP_ICON_SIZE_DP), dp(APP_ICON_SIZE_DP)),
        )
        val label = TextView(context).apply {
            text = item.title?.toString() ?: ""
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, APP_LABEL_TEXT_SIZE_SP)
            gravity = Gravity.CENTER
            maxLines = APP_LABEL_MAX_LINES
            ellipsize = TextUtils.TruncateAt.END
        }
        cell.addView(
            label,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(LABEL_MARGIN_TOP_DP)
            },
        )
        return cell
    }

    private fun configureNavButton(
        button: TextView,
        glyph: String,
        descriptionRes: Int,
        onClick: () -> Unit,
    ) {
        button.apply {
            text = glyph
            contentDescription = context.getString(descriptionRes)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, NAV_BUTTON_TEXT_SIZE_SP)
            gravity = Gravity.CENTER
            background = circleBackground()
            isClickable = true
            applyPressFeedback()
            setOnClickListener { onClick() }
        }
    }

    private fun pillBackground(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(PILL_CORNER_RADIUS_DP).toFloat()
        }
    }

    private fun circleBackground(): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(withAlpha(Color.WHITE, NAV_BUTTON_FILL_ALPHA))
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return (color and 0x00FFFFFF) or (alpha shl 24)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
    }

    companion object {
        private const val HORIZONTAL_PADDING_DP = 20
        private const val TOP_PADDING_DP = 28
        private const val BOTTOM_PADDING_DP = 20

        private const val BACK_TEXT_SIZE_SP = 13f
        private const val BACK_FILL_ALPHA = 0x26
        private const val BACK_PADDING_H_DP = 12
        private const val BACK_PADDING_V_DP = 6
        private const val FOLDER_NAME_TEXT_SIZE_SP = 20f
        private const val NAME_MARGIN_START_DP = 12
        private const val NAME_MARGIN_END_DP = 8
        private const val NAV_BUTTON_SIZE_DP = 32
        private const val NAV_BUTTON_TEXT_SIZE_SP = 20f
        private const val NAV_BUTTON_FILL_ALPHA = 0x1A
        private const val NAV_BUTTON_MARGIN_DP = 6
        private const val DISABLED_BUTTON_ALPHA = 0.35f
        private const val PREV_GLYPH = "‹"
        private const val NEXT_GLYPH = "›"

        private const val PILL_CORNER_RADIUS_DP = 16
        private const val TABS_MARGIN_TOP_DP = 12
        private const val TAB_TEXT_SIZE_SP = 12f
        private const val TAB_PADDING_H_DP = 12
        private const val TAB_PADDING_V_DP = 6
        private const val TAB_MARGIN_DP = 6
        private const val TAB_INACTIVE_FILL_ALPHA = 0x1A
        private const val INACTIVE_TAB_TEXT_ALPHA = 0.7f

        private const val COUNT_BADGE_TEXT_SIZE_SP = 11f
        private const val COUNT_BADGE_FILL_ALPHA = 0x26
        private const val COUNT_BADGE_PADDING_H_DP = 8
        private const val COUNT_BADGE_PADDING_V_DP = 3
        private const val COUNT_BADGE_MARGIN_END_DP = 8
        private const val ACTIVE_TAB_TEXT_COLOR = 0xFF1A2340.toInt()

        private const val PAGER_MARGIN_TOP_DP = 12
        private const val APPS_PER_ROW = 4
        private const val APP_ICON_SIZE_DP = 56
        private const val APP_LABEL_TEXT_SIZE_SP = 11f
        private const val APP_LABEL_MAX_LINES = 2
        private const val CELL_PADDING_H_DP = 4
        private const val CELL_PADDING_V_DP = 9
        private const val LABEL_MARGIN_TOP_DP = 6

        private const val SUMMARY_CORNER_RADIUS_DP = 22
        private const val SUMMARY_PADDING_DP = 16
        private const val SUMMARY_MARGIN_BOTTOM_DP = 14
        private const val SUMMARY_GRADIENT_START_ALPHA = 0xCC
        private const val SUMMARY_GRADIENT_END_ALPHA = 0x59
        private const val SUMMARY_STROKE_ALPHA = 0x47
        private const val SUMMARY_TITLE_TEXT_SIZE_SP = 15f
        private const val SUMMARY_SUPPLEMENT_TEXT_SIZE_SP = 11f
        private const val SUMMARY_SUPPLEMENT_TEXT_ALPHA = 0.85f
        private const val SUMMARY_SUPPLEMENT_MARGIN_TOP_DP = 4
        private const val SUMMARY_PREVIEW_COUNT = 3
        private const val SUMMARY_NAME_SEPARATOR = " · "

        private const val PAGE_HINT_TEXT_SIZE_SP = 11f
        private const val PAGE_HINT_TEXT_ALPHA = 0.6f
        private const val PAGE_HINT_MARGIN_TOP_DP = 16
        private const val PAGE_HINT_MARGIN_BOTTOM_DP = 8

        private const val STAGGER_RISE_DP = 14
        private const val STAGGER_STEP_MS = 70L
        private const val STAGGER_MAX_STEPS = 7
        private const val STAGGER_DURATION_MS = 450L
    }
}
