package app.lawnchair.folderhome

import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * Adds the Canvas prototype's press feedback: the view briefly scales down while
 * touched and returns on release or cancellation, with a light haptic tick on
 * press. The tick goes through [View.performHapticFeedback] without the ignore
 * flags, so the system touch-feedback setting still decides whether it fires.
 * The listener never consumes the event, so the view's normal click handling
 * still runs.
 */
internal fun View.applyPressFeedback(pressedScale: Float = 0.96f) {
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                view.animatePressScale(pressedScale)
            }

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
