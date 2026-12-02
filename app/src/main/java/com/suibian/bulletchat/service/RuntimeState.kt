package com.suibian.bulletchat.service

import android.os.SystemClock

/**
 * 运行期健康状态，供界面展示与自检使用。
 *
 * 全部是进程内共享的瞬时状态（不落盘）：进程被杀后自然归零，
 * 界面据此判断「显示已开启但实际没在跑」这类不一致。
 */
object RuntimeState {

    /** 通知监听当前是否已连上系统（仅表示绑定成功，不等于已授权）。 */
    @Volatile
    var listenerConnected: Boolean = false
        private set

    /** 最近一次收到通知的时刻（elapsedRealtime）。 */
    @Volatile
    var lastNotificationAt: Long = 0L
        private set

    /** 最近一次成功把弹幕交给悬浮层的时刻。 */
    @Volatile
    var lastDeliveredAt: Long = 0L
        private set

    /** 悬浮层是否已挂载并完成布局。 */
    @Volatile
    var overlayReady: Boolean = false
        private set

    /** 最近一次自愈动作的说明，便于自检面板显示。 */
    @Volatile
    var lastIssue: String = ""
        private set

    fun onListenerConnected() {
        listenerConnected = true
        lastIssue = ""
    }

    fun onListenerDisconnected() {
        listenerConnected = false
        overlayReady = false
    }

    fun onNotificationSeen() {
        lastNotificationAt = SystemClock.elapsedRealtime()
    }

    fun onDelivered() {
        lastDeliveredAt = SystemClock.elapsedRealtime()
    }

    fun setOverlayReady(ready: Boolean) {
        overlayReady = ready
    }

    fun note(issue: String) {
        lastIssue = issue
    }

    fun reset() {
        listenerConnected = false
        lastNotificationAt = 0L
        lastDeliveredAt = 0L
        overlayReady = false
        lastIssue = ""
    }

    /** 自检用：最近 N 秒内是否有过投递。 */
    fun deliveredWithin(millis: Long): Boolean =
        lastDeliveredAt > 0L && SystemClock.elapsedRealtime() - lastDeliveredAt <= millis
}
