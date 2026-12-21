package app.lawnchair.folderhome

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Horizontal pager for the folder hub's folder zone. Each child is one full page of
 * folder cards. Only this zone pages horizontally, so it never fights with the
 * vertical gestures owned by the launcher's own touch controllers.
 *
 * Gesture behaviour follows the Canvas prototype: the page follows the finger, a
 * drag past [PAGE_THRESHOLD_DP] (or a fling) turns exactly one page, anything
 * shorter snaps back, a vertically dominant start is handed to vertical scrolling
 * for the rest of the gesture, and dragging past either end meets resistance
 * instead of a hard stop. [onPageChangeListener] fires only once the settle
 * animation has finished, so dots, pills and headings never run ahead of the
 * page actually on screen.
 */
class FolderHubPager @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    private val scroller = OverScroller(context, PathInterpolator(0.22f, 1f, 0.36f, 1f))
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity
    private val pageThresholdPx = PAGE_THRESHOLD_DP * resources.displayMetrics.density

    private var velocityTracker: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var verticalAxisLocked = false

    // Drag state captured when horizontal dragging starts, so the displayed
    // scroll can be derived from the total finger travel (edge resistance
    // included) instead of accumulating per-move deltas.
    private var dragStartFingerX = 0f
    private var dragStartScrollX = 0
    private var dragStartPage = 0

    // Page whose change still has to be announced once settling finishes.
    private var pendingNotifyPage: Int? = null

    var currentPage = 0
        private set

    /** Settle duration for a full one-page turn; shorter turns scale down. */
    var settleDurationMs = HUB_SETTLE_DURATION_MS

    /** Number of pages currently held by the pager. */
    val pageCount: Int
        get() = childCount

    /** Called with the new page index once the settled page has changed. */
    var onPageChangeListener: ((Int) -> Unit)? = null

    /** Replaces all pages, keeping the visible page as close as possible to [page]. */
    fun setPages(pages: List<View>, page: Int) {
        removeAllViews()
        pages.forEach { addView(it) }
        pendingNotifyPage = null
        setCurrentPage(page.coerceIn(0, maxOf(0, pages.size - 1)), notify = true)
        if (width > 0) {
            scroller.forceFinished(true)
            scrollTo(currentPage * width, 0)
        }
        requestLayout()
    }

    /** Moves to [page] with the usual settle animation, if that page exists. */
    fun goToPage(page: Int) {
        val target = page.coerceIn(0, maxOf(0, childCount - 1))
        if (width == 0) {
            setCurrentPage(target, notify = true)
            return
        }
        snapToPage(target)
    }

    /** Moves to [page] instantly, without the settle animation. */
    fun jumpToPage(page: Int) {
        val target = page.coerceIn(0, maxOf(0, childCount - 1))
        pendingNotifyPage = null
        setCurrentPage(target, notify = true)
        if (width > 0) {
            scroller.forceFinished(true)
            scrollTo(target * width, 0)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val childWidth = MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY)
        val childHeight = MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            getChildAt(i).measure(childWidth, childHeight)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val pageWidth = r - l
        val pageHeight = b - t
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.layout(i * pageWidth, 0, (i + 1) * pageWidth, pageHeight)
        }
        if (changed && !dragging && scroller.isFinished) {
            scrollTo(currentPage * pageWidth, 0)
        }
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                obtainVelocityTracker(event)
                downX = event.x
                downY = event.y
                dragging = false
                verticalAxisLocked = false
                if (!scroller.isFinished) {
                    // A touch while the pager is settling grabs the gesture to stop it.
                    scroller.abortAnimation()
                    pendingNotifyPage = null
                    beginDrag(event.x)
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                obtainVelocityTracker(event)
                if (!verticalAxisLocked && shouldStartDragging(event)) {
                    beginDrag(event.x)
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                verticalAxisLocked = false
                releaseVelocityTracker()
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        obtainVelocityTracker(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                verticalAxisLocked = false
                if (!scroller.isFinished) {
                    scroller.abortAnimation()
                    pendingNotifyPage = null
                    beginDrag(event.x)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (!dragging && !verticalAxisLocked && shouldStartDragging(event)) {
                    beginDrag(event.x)
                }
                if (dragging) {
                    val rawScrollX = dragStartScrollX + (dragStartFingerX - event.x)
                    scrollTo(resistEdges(rawScrollX).roundToInt(), 0)
                }
            }

            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    settleOnRelease(event.x)
                }
                dragging = false
                verticalAxisLocked = false
                releaseVelocityTracker()
            }

            MotionEvent.ACTION_CANCEL -> {
                if (dragging && width > 0) {
                    snapToPage(dragStartPage)
                }
                dragging = false
                verticalAxisLocked = false
                releaseVelocityTracker()
            }
        }
        return true
    }

    override fun scrollTo(x: Int, y: Int) {
        // Overscroll room on both ends so edge resistance has somewhere to go;
        // settling always lands back inside the page range.
        val maxScroll = maxOf(0, (childCount - 1) * width)
        val overscroll = width / 3
        super.scrollTo(x.coerceIn(-overscroll, maxScroll + overscroll), 0)
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollTo(scroller.currX, scroller.currY)
            postInvalidateOnAnimation()
        } else {
            pendingNotifyPage?.let { page ->
                pendingNotifyPage = null
                onPageChangeListener?.invoke(page)
            }
        }
    }

    /**
     * Decides from the travel so far whether this gesture is horizontal paging.
     * A vertically dominant start locks the axis for the rest of the gesture, so
     * a vertical scroll is never stolen halfway through.
     */
    private fun shouldStartDragging(event: MotionEvent): Boolean {
        val dx = event.x - downX
        val dy = event.y - downY
        if (abs(dy) > touchSlop && abs(dy) >= abs(dx)) {
            verticalAxisLocked = true
            return false
        }
        return abs(dx) > touchSlop && abs(dx) > abs(dy)
    }

    private fun beginDrag(fingerX: Float) {
        dragging = true
        dragStartFingerX = fingerX
        dragStartScrollX = scrollX
        dragStartPage = if (width > 0) {
            (scrollX.toFloat() / width).roundToInt()
                .coerceIn(0, maxOf(0, childCount - 1))
        } else {
            currentPage
        }
        // The launcher's own vertical controllers must not take this gesture over.
        parent?.requestDisallowInterceptTouchEvent(true)
    }

    /** Softens travel past the first/last page instead of stopping dead. */
    private fun resistEdges(rawScrollX: Float): Float {
        val maxScroll = maxOf(0, (childCount - 1) * width).toFloat()
        return when {
            rawScrollX < 0f -> rawScrollX * EDGE_RESISTANCE
            rawScrollX > maxScroll -> maxScroll + (rawScrollX - maxScroll) * EDGE_RESISTANCE
            else -> rawScrollX
        }
    }

    private fun settleOnRelease(releaseX: Float) {
        if (width == 0) return
        velocityTracker?.computeCurrentVelocity(VELOCITY_UNITS, maxFlingVelocity.toFloat())
        val velocityX = velocityTracker?.xVelocity ?: 0f
        val totalDx = releaseX - downX
        val target = when {
            velocityX < -minFlingVelocity -> dragStartPage + 1
            velocityX > minFlingVelocity -> dragStartPage - 1
            totalDx < -pageThresholdPx -> dragStartPage + 1
            totalDx > pageThresholdPx -> dragStartPage - 1
            else -> dragStartPage
        }
        snapToPage(target)
    }

    private fun snapToPage(page: Int) {
        val pageWidth = width
        if (pageWidth == 0) return
        val target = page.coerceIn(0, maxOf(0, childCount - 1))
        // currentPage moves now so relative navigation (prev/next buttons,
        // repeated taps) builds on the target, but listeners hear about it
        // only once the page has actually settled.
        setCurrentPage(target, notify = false)
        val targetX = target * pageWidth
        if (scrollX != targetX) {
            val fraction = abs(targetX - scrollX).toFloat() / pageWidth
            val duration = (settleDurationMs * fraction).roundToInt()
                .coerceAtLeast(MIN_SETTLE_DURATION_MS)
            pendingNotifyPage = target
            scroller.startScroll(scrollX, 0, targetX - scrollX, 0, duration)
            postInvalidateOnAnimation()
        } else {
            pendingNotifyPage = null
            onPageChangeListener?.invoke(target)
        }
    }

    private fun setCurrentPage(page: Int, notify: Boolean) {
        if (currentPage == page) return
        currentPage = page
        if (notify) {
            onPageChangeListener?.invoke(page)
        }
    }

    private fun obtainVelocityTracker(event: MotionEvent) {
        if (velocityTracker == null) {
            velocityTracker = VelocityTracker.obtain()
        }
        velocityTracker?.addMovement(event)
    }

    private fun releaseVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    companion object {
        private const val VELOCITY_UNITS = 1000

        /** Drag distance that turns one page, from the Canvas prototype. */
        private const val PAGE_THRESHOLD_DP = 45f

        /** Fraction of finger travel shown when dragging past either end. */
        private const val EDGE_RESISTANCE = 0.35f

        /** Full-page settle durations from the Canvas prototype. */
        const val HUB_SETTLE_DURATION_MS = 550
        const val FOLDER_SETTLE_DURATION_MS = 600
        private const val MIN_SETTLE_DURATION_MS = 180
    }
}
