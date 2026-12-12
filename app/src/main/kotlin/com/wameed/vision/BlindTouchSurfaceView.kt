package com.wameed.vision

import android.content.Context
import android.annotation.SuppressLint
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.widget.LinearLayout

internal class BlindTouchSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    var gestureDetector: GestureDetector? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean =
        gestureDetector?.onTouchEvent(event) ?: super.onTouchEvent(event)

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
