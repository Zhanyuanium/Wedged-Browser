package app.doubao.wedged.webview

import android.content.Context
import android.view.MotionEvent
import android.webkit.WebView
import androidx.core.view.NestedScrollingChild3
import androidx.core.view.NestedScrollingChildHelper
import androidx.core.view.ViewCompat

internal const val SCROLL_SETTLE_DELAY_MS = 120L

internal fun consumedScroll(old: Int, new: Int, max: Int): Int =
    new.coerceIn(0, max) - old.coerceIn(0, max)

/**
 * Chromium owns touch, DOM scrolling and flings. Only report actual post-consumption.
 * [onSettled] and [beforeDetach] are lightweight preview-refresh hooks and must never trigger
 * heavy native WebView state serialization.
 */
internal class NestedScrollWebView(context: Context) : WebView(context), NestedScrollingChild3 {
    val pageBackground = PageBackground { script, result -> evaluateJavascript(script, result) }
    private val child = NestedScrollingChildHelper(this)
    private val consumed = IntArray(2)
    private var touching = false
    var onSettled: (() -> Unit)? = null
    var beforeDetach: (() -> Unit)? = null
    val maxY get() = (computeVerticalScrollRange() - computeVerticalScrollExtent()).coerceAtLeast(0)
    private val settle = Runnable {
        stopNestedScroll(ViewCompat.TYPE_NON_TOUCH)
        onSettled?.invoke()
    }

    init {
        isNestedScrollingEnabled = true
        isSaveEnabled = false
        isSaveFromParentEnabled = false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) touching = true
        val handled = super.onTouchEvent(event)
        if (!handled || event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            touching = false
            stopNestedScroll(ViewCompat.TYPE_TOUCH)
        }
        return handled
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (!isAttachedToWindow) return
        val dy = consumedScroll(oldt, t, maxY)
        if (dy != 0) {
            val type = if (touching) ViewCompat.TYPE_TOUCH else ViewCompat.TYPE_NON_TOUCH
            if (startNestedScroll(ViewCompat.SCROLL_AXIS_VERTICAL, type)) {
                consumed.fill(0)
                dispatchNestedScroll(0, dy, 0, 0, null, type, consumed)
            }
        }
        if (dy != 0 || l != oldl) refreshAfterLayout()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) refreshAfterLayout()
    }

    fun refreshAfterLayout() {
        removeCallbacks(settle)
        postDelayed(settle, SCROLL_SETTLE_DELAY_MS)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(settle)
        touching = false
        stopNestedScroll(ViewCompat.TYPE_TOUCH)
        stopNestedScroll(ViewCompat.TYPE_NON_TOUCH)
        beforeDetach?.invoke()
        super.onDetachedFromWindow()
    }

    override fun setNestedScrollingEnabled(enabled: Boolean) { child.isNestedScrollingEnabled = enabled }
    override fun isNestedScrollingEnabled() = child.isNestedScrollingEnabled
    override fun startNestedScroll(axes: Int) = child.startNestedScroll(axes)
    override fun startNestedScroll(axes: Int, type: Int) = child.startNestedScroll(axes, type)
    override fun stopNestedScroll() = child.stopNestedScroll()
    override fun stopNestedScroll(type: Int) = child.stopNestedScroll(type)
    override fun hasNestedScrollingParent() = child.hasNestedScrollingParent()
    override fun hasNestedScrollingParent(type: Int) = child.hasNestedScrollingParent(type)
    override fun dispatchNestedFling(vx: Float, vy: Float, used: Boolean) =
        child.dispatchNestedFling(vx, vy, used)
    override fun dispatchNestedPreFling(vx: Float, vy: Float) = child.dispatchNestedPreFling(vx, vy)
    override fun dispatchNestedPreScroll(dx: Int, dy: Int, used: IntArray?, offset: IntArray?) =
        child.dispatchNestedPreScroll(dx, dy, used, offset)
    override fun dispatchNestedPreScroll(dx: Int, dy: Int, used: IntArray?, offset: IntArray?, type: Int) =
        child.dispatchNestedPreScroll(dx, dy, used, offset, type)
    override fun dispatchNestedScroll(dx: Int, dy: Int, x: Int, y: Int, offset: IntArray?) =
        child.dispatchNestedScroll(dx, dy, x, y, offset)
    override fun dispatchNestedScroll(dx: Int, dy: Int, x: Int, y: Int, offset: IntArray?, type: Int) =
        child.dispatchNestedScroll(dx, dy, x, y, offset, type)
    override fun dispatchNestedScroll(
        dx: Int, dy: Int, x: Int, y: Int, offset: IntArray?, type: Int, consumed: IntArray,
    ) = child.dispatchNestedScroll(dx, dy, x, y, offset, type, consumed)
}
