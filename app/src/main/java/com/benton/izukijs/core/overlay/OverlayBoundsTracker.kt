package com.benton.izukijs.core.overlay

import android.graphics.Rect
import android.view.View
import android.view.ViewTreeObserver

/**
 * 在主线程跟踪悬浮窗根视图的屏幕范围，供脚本线程无锁读取。
 *
 * 截图 / 触摸发生在脚本线程，直接调用 `getLocationOnScreen` 不是线程安全的，
 * 也不能每次都切主线程等待（主线程忙时会拖慢截图）。因此在每帧绘制前（拖动、
 * 旋转、内容变化都会触发）刷新一次快照，读取方拿到的是最近一帧的位置。
 *
 * 只要视图仍附着在窗口上就报告范围（即使正被 [OverlayCoordinator] 临时隐藏）：
 * 多涂黑一块比漏掉一次「恢复显示」更安全。
 */
class OverlayBoundsTracker(private val view: View) {

    @Volatile
    private var snapshot: Rect? = null

    private val location = IntArray(2)

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        refresh()
        true
    }

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            v.viewTreeObserver.addOnPreDrawListener(preDraw)
            refresh()
        }

        override fun onViewDetachedFromWindow(v: View) {
            v.viewTreeObserver.removeOnPreDrawListener(preDraw)
            snapshot = null
        }
    }

    /** 在主线程调用：开始跟踪。可在 addView 之前或之后调用。 */
    fun start() {
        view.addOnAttachStateChangeListener(attachListener)
        if (view.isAttachedToWindow) attachListener.onViewAttachedToWindow(view)
    }

    /** 在主线程调用：停止跟踪并清空快照。 */
    fun stop() {
        view.removeOnAttachStateChangeListener(attachListener)
        runCatching { view.viewTreeObserver.removeOnPreDrawListener(preDraw) }
        snapshot = null
    }

    /** 最近一帧的屏幕范围；未附着或尺寸为 0 时返回空列表。任意线程可调用。 */
    fun bounds(): List<Rect> = snapshot?.let { listOf(Rect(it)) } ?: emptyList()

    private fun refresh() {
        if (!view.isAttachedToWindow || view.visibility == View.GONE ||
            view.width <= 0 || view.height <= 0
        ) {
            snapshot = null
            return
        }
        view.getLocationOnScreen(location)
        snapshot = Rect(
            location[0],
            location[1],
            location[0] + view.width,
            location[1] + view.height,
        )
    }
}
