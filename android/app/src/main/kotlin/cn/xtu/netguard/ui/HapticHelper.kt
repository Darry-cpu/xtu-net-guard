package cn.xtu.netguard.ui

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Tiered linear-motor tactile feedback helper (zero extra permissions).
 * Automatically respects Android system touch-feedback settings and the in-app toggle.
 */
object HapticHelper {
    @Volatile
    var enabled: Boolean = true

    /** Crisp micro-detent for dock tabs, ViewPager2 page settle, nav/back buttons, and accordions. */
    fun tick(view: View?) {
        perform(view, HapticFeedbackConstants.CLOCK_TICK)
    }

    /** Clean medium-crisp tap for cards, list items, refresh, and secondary buttons. */
    fun click(view: View?) {
        perform(view, HapticFeedbackConstants.CONTEXT_CLICK)
    }

    /** Asymmetric snap for switches (uses native API 34+ TOGGLE_ON / TOGGLE_OFF when available). */
    fun toggle(view: View?, isChecked: Boolean) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (isChecked) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.TOGGLE_OFF
        } else {
            if (isChecked) HapticFeedbackConstants.CONTEXT_CLICK else HapticFeedbackConstants.CLOCK_TICK
        }
        perform(view, code)
    }

    /** Decisive tactile tap for primary CTA buttons (一键连网, 立即更新, 锁定保护, 确认). */
    fun primaryAction(view: View?) {
        perform(view, HapticFeedbackConstants.VIRTUAL_KEY)
    }

    /** Crisp positive confirmation pulse on completion (connected, saved, update ready). */
    fun confirm(view: View?) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        perform(view, code)
    }

    /** Sharp warning/error feedback on validation error, failure, or destructive kick tap. */
    fun reject(view: View?) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        perform(view, code)
    }

    private fun perform(view: View?, feedbackConstant: Int) {
        if (!enabled || view == null) return
        runCatching {
            if (!view.isHapticFeedbackEnabled) {
                view.isHapticFeedbackEnabled = true
            }
            val handled = view.performHapticFeedback(feedbackConstant)
            if (!handled && feedbackConstant != HapticFeedbackConstants.VIRTUAL_KEY) {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
        }
    }
}
