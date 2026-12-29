package cn.xtu.netguard.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/**
 * ScrollView with a strict maximum height so long release notes inside WRAP_CONTENT
 * modal dialogs scroll cleanly without crushing bottom pill buttons.
 */
class MaxHeightScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ScrollView(context, attrs, defStyleAttr) {

    var maxHeightPx: Int = (156 * context.resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val boundedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, boundedSpec)
    }
}
