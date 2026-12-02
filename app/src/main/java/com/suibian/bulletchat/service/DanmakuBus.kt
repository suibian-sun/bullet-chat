package com.suibian.bulletchat.service

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.suibian.bulletchat.model.DanmakuMessage
import com.suibian.bulletchat.ui.DanmakuView
import java.lang.ref.WeakReference

/**
 * 通知监听与悬浮层之间的直投通道。
 *
 * 不使用缓冲队列：悬浮层挂载后直接持有视图引用，消息到达即调用 push。
 * 但窗口刚 addView 的头几帧里 width 仍为 0，此时直接丢弃会让「刚启动就来的消息」
 * 偶发消失，因此这里保留一个很短的重试窗口（最多约 1 秒）。
 * 超出窗口的过期消息仍然丢弃，不延迟补播。
 */
object DanmakuBus {

    private const val TAG = "DanmakuBus"
    private const val MAX_RETRY = 8
    private const val RETRY_INTERVAL_MS = 120L

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var target: WeakReference<DanmakuView>? = null

    fun attach(view: DanmakuView) {
        target = WeakReference(view)
        view.onReadyChanged = { ready -> RuntimeState.setOverlayReady(ready) }
        if (view.isRenderable()) RuntimeState.setOverlayReady(true)
    }

    fun detach(view: DanmakuView) {
        if (target?.get() === view) {
            target = null
            RuntimeState.setOverlayReady(false)
        }
    }

    /**
     * 投递一条弹幕。
     *
     * @return true 表示已被悬浮层接收（或已进入极短的重试窗口）；false 表示当前没有任何可用悬浮层。
     */
    fun emit(message: DanmakuMessage): Boolean {
        if (target?.get() == null) return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return deliver(message, 0)
        }
        mainHandler.post { deliver(message, 0) }
        return true
    }

    /** 是否已挂载可直接投递的悬浮层。 */
    fun hasTarget(): Boolean = target?.get() != null

    private fun deliver(message: DanmakuMessage, attempt: Int): Boolean {
        // 每次都取当前视图：重试期间可能刚好完成一次 detach / attach
        val view = target?.get() ?: return false
        if (view.push(message)) {
            RuntimeState.onDelivered()
            return true
        }
        if (attempt >= MAX_RETRY) {
            Log.w(TAG, "悬浮层持续未就绪，丢弃本条：${message.title}")
            RuntimeState.note("悬浮层未就绪，已丢弃 1 条消息")
            return false
        }
        mainHandler.postDelayed({ deliver(message, attempt + 1) }, RETRY_INTERVAL_MS)
        return true
    }
}
