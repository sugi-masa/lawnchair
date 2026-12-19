package app.lawnchair.folderhome

import android.view.MotionEvent
import android.view.View

/**
 * Adds the Canvas prototype's press feedback: the view briefly scales down while
 * touched and returns on release or cancellation. The listener never consumes
 * the event, so the view's normal click handling still runs.
 */
internal fun View.applyPressFeedback(pressedScale: Float = 0.96f) {
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> view.animatePressScale(pressedScale)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.animatePressScale(1f)
        }
        false
    }
}

private fun View.animatePressScale(scale: Float) {
    animate().cancel()
    animate()
        .scaleX(scale)
        .scaleY(scale)
        .setDuration(PRESS_FEEDBACK_DURATION_MS)
        .start()
}

private const val PRESS_FEEDBACK_DURATION_MS = 150L
