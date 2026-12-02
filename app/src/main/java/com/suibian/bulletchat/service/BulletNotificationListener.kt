package com.suibian.bulletchat.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import com.suibian.bulletchat.data.ContentMode
import com.suibian.bulletchat.data.HistoryEntry
import com.suibian.bulletchat.data.HistoryStore
import com.suibian.bulletchat.data.SettingsStore
import com.suibian.bulletchat.data.StatsStore
import com.suibian.bulletchat.model.DanmakuMessage
import com.suibian.bulletchat.util.AppIconLoader
import java.util.concurrent.Executors

/**
 * 监听系统通知，把微信 / QQ（以及可选的其他应用）的新消息转成弹幕。
 * 不对通知做任何回复或修改，只读取标题与正文。
 *
 * onNotificationPosted 是主线程回调：解析、取图标、写统计都放在单线程队列里，
 * 否则冷启动的第一条消息会因解码图标卡住主线程，表现为「有时要等很久才出弹幕」。
 */
class BulletNotificationListener : NotificationListenerService() {

    override fun onCreate() {
        super.onCreate()
        SettingsStore.init(this)
        StatsStore.init(this)
        HistoryStore.init(this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        SettingsStore.init(this)
        StatsStore.init(this)
        HistoryStore.init(this)
        RuntimeState.onListenerConnected()
        // 部分 ROM 在勿扰 / 省电时回收前台服务，这里用常驻的通知监听把弹幕服务拉回来
        if (SettingsStore.settings.value.enabled && !OverlayService.isRunning) {
            Log.w(TAG, "弹幕服务未运行，尝试恢复")
            OverlayService.start(this)
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        RuntimeState.onListenerDisconnected()
        // 系统会解绑（更新应用、省电策略、权限页切换）。requestRebind 不保证一次成功，
        // 这里按 2s / 6s / 15s 重试三次，避免监听彻底失联后再也收不到消息。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            REBIND_DELAYS.forEach { delay ->
                rebindHandler.postDelayed({ requestRebindQuietly() }, delay)
            }
        }
    }

    override fun onDestroy() {
        rebindHandler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        RuntimeState.onListenerDisconnected()
        super.onDestroy()
    }

    private fun requestRebindQuietly() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        runCatching {
            requestRebind(ComponentName(this, BulletNotificationListener::class.java))
        }
    }

    /** 单线程队列：保证消息处理与投递顺序一致，且不占用主线程。 */
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "bullet-notify").apply { isDaemon = true }
    }

    private val rebindHandler = Handler(Looper.getMainLooper())

    private val recent = LinkedHashMap<String, Long>()
    private val labelCache = HashMap<String, String>()

    /** 最近一分钟内的投递时刻，用于「频率限制」。 */
    private val deliveries = ArrayDeque<Long>()

    override fun onNotificationPosted(sbn: StatusBarNotification?, rankingMap: RankingMap?) {
        val notification = sbn?.notification ?: return
        RuntimeState.onNotificationSeen()
        worker.execute {
            try {
                handle(sbn, notification)
            } catch (t: Throwable) {
                Log.w(TAG, "处理通知失败", t)
            }
        }
    }

    private fun handle(sbn: StatusBarNotification, notification: Notification) {
        val settings = SettingsStore.settings.value
        if (!settings.enabled) return

        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return
        if (pkg == "android" || pkg == "com.android.systemui") return

        // 安静时段：整段时间内不打扰，消息也不计入统计
        if (settings.inQuietHours(currentMinuteOfDay())) {
            Log.d(TAG, "安静时段，跳过：$pkg")
            return
        }

        // 来源应用 + 白/黑名单
        if (!settings.accepts(pkg)) return

        // 常驻通知（音乐、下载、充电等）不是聊天消息
        if (sbn.isOngoing) return
        if (notification.flags and Notification.FLAG_ONGOING_EVENT != 0) return

        if (settings.onlyWhenScreenOn) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (powerManager != null && !powerManager.isInteractive) return
        }

        val (title, text) = extractContent(notification)
        if (title.isBlank() && text.isBlank()) return

        // 群聊汇总：系统 flag + 文案特征双判定（微信/QQ 的「N 条新消息」不带系统 flag）
        if (settings.skipGroupSummary && isGroupSummary(notification, title, text)) {
            Log.d(TAG, "跳过群聊汇总：$title / $text")
            return
        }

        if (settings.keywordBlocks(title, text)) {
            Log.d(TAG, "关键词过滤：$title / $text")
            return
        }
        if (isDuplicate(sbn, title, text)) return

        // 频率限制放在最后：被限流的消息既不上屏，也不计数
        if (!allowRate(settings.throttlePerMinute)) {
            Log.d(TAG, "超过频率限制，跳过：$title")
            return
        }

        val appLabel = resolveAppLabel(pkg)
        val icon = if (settings.showAppIcon) AppIconLoader.load(this, pkg, 36) else null
        // 按内容模式裁剪标题与正文，保证弹幕只展示用户想看的部分
        val (shownTitle, shownText) = when (settings.contentMode) {
            ContentMode.TITLE_AND_TEXT -> title to text
            ContentMode.TEXT_ONLY -> "" to text.ifBlank { title }
            ContentMode.TITLE_ONLY -> title to ""
        }
        val message = DanmakuMessage(
            packageName = pkg,
            appLabel = appLabel,
            title = shownTitle,
            text = shownText,
            icon = icon,
            contentIntent = notification.contentIntent,
        )

        // 服务被回收时先拉起，本条消息立即投递（DanmakuBus 内部会短暂重试等待窗口就绪）
        val delivered = DanmakuBus.emit(message)
        if (delivered) {
            // 只有真正交给悬浮层才计数，避免服务未就绪时把统计刷高
            StatsStore.recordForwarded(appLabel, shownTitle, shownText)
            HistoryStore.record(
                HistoryEntry(
                    packageName = pkg,
                    appLabel = appLabel,
                    title = shownTitle,
                    text = shownText,
                    time = System.currentTimeMillis(),
                ),
            )
        } else {
            // 没有可用悬浮层：拉起服务（已运行时会尝试补挂），本条不补发
            Log.d(TAG, "悬浮层未就绪，本条消息未投递：$title")
            RuntimeState.note("收到消息时悬浮层未就绪，正在恢复")
            if (!OverlayService.start(this)) {
                Log.w(TAG, "后台拉起弹幕服务失败，等待看门狗重试")
            }
        }
    }

    /**
     * 群聊汇总判定。
     * FLAG_GROUP_SUMMARY 只覆盖系统折叠出的 summary；微信 / QQ 自己发的
     * 「3 条新消息」「你收到 5 条新消息」并不带这个 flag，所以还要按文案识别。
     *
     * 为避免误伤正常消息，文案规则以「整句匹配」为主，只对极短文本做有限放宽。
     */
    private fun isGroupSummary(notification: Notification, title: String, text: String): Boolean {
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return true

        val content = (if (text.isNotBlank()) text else title).trim()
        if (content.isEmpty() || content.length > 32) return false
        return SUMMARY_PATTERNS.any { it.matches(content) }
    }

    /**
     * 提取标题与正文。
     * 关键点：微信 / QQ 的长消息会把截断版本放在 EXTRA_TEXT，全文放在 EXTRA_BIG_TEXT，
     * 因此不能用「第一个非空」策略，而要取更完整（更长）的那一份，保证弹幕不丢内容。
     */
    private fun extractContent(notification: Notification): Pair<String, String> {
        val extras = notification.extras ?: return "" to ""

        val title = sequenceOf(
            Notification.EXTRA_CONVERSATION_TITLE,
            Notification.EXTRA_TITLE,
            Notification.EXTRA_TITLE_BIG,
        ).mapNotNull { key ->
            extras.getCharSequence(key)?.toString()?.cleanWhitespace()?.takeIf { it.isNotBlank() }
        }.firstOrNull().orEmpty()

        val shortText = sequenceOf(
            Notification.EXTRA_TEXT,
            Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_SUMMARY_TEXT,
        ).mapNotNull { key ->
            extras.getCharSequence(key)?.toString()?.cleanWhitespace()?.takeIf { it.isNotBlank() }
        }.firstOrNull().orEmpty()

        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?.toString()
            ?.cleanWhitespace()
            ?.takeIf { it.isNotBlank() }
            .orEmpty()

        // InboxStyle（多条消息折叠成多行）常见于群聊；最后一行通常是最新一条，
        // 且有时比 EXTRA_TEXT 更完整（EXTRA_TEXT 会被系统截到约 1024 字符）
        val inboxLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.cleanWhitespace()?.takeIf { line -> line.isNotBlank() } }
            .orEmpty()

        var text = if (bigText.length > shortText.length) bigText else shortText
        inboxLines.lastOrNull()?.let { if (it.length > text.length) text = it }

        val lastMessage = runCatching {
            NotificationCompat.MessagingStyle
                .extractMessagingStyleFromNotification(notification)
                ?.messages
                ?.lastOrNull()
                ?.text
                ?.toString()
                ?.cleanWhitespace()
                ?.takeIf { it.isNotBlank() }
        }.getOrNull().orEmpty()

        // 多条消息的通知（如 QQ 会话累计）时长文本更完整，优先使用
        if (lastMessage.length > text.length) text = lastMessage

        return title to text
    }

    /** 合并多余空格，但保留换行，长消息在弹幕里仍按原段落换行显示。 */
    private fun String.cleanWhitespace(): String = replace(Regex("[\\t\\u00A0\\u3000 ]+"), " ")
        .replace(Regex("\\s*\\n\\s*"), "\n")
        .trim()

    private fun currentMinuteOfDay(): Int {
        val calendar = java.util.Calendar.getInstance()
        return calendar.get(java.util.Calendar.HOUR_OF_DAY) * 60 +
            calendar.get(java.util.Calendar.MINUTE)
    }

    /**
     * 去重：只挡「同一条通知被系统重复回调」。
     *
     * 早期版本按 `key + postTime` 做 5 秒去重，但微信 / QQ 在同一个会话里
     * 连续来消息时会复用同一条通知（key 与 postTime 都不变），
     * 结果 5 秒内的后续消息被整段吞掉——表现为「有时只弹第一条」。
     * 现在只保留很短的内容级窗口，宁可偶尔重复一次，也不漏消息。
     */
    private fun isDuplicate(sbn: StatusBarNotification, title: String, text: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        val notificationKey = "n|${sbn.key}|${sbn.postTime}"
        val contentKey = "c|${sbn.packageName}|$title|$text"

        // 同一条通知在 800ms 内被重复回调（系统重发 / 应用刷新），忽略
        val lastSameNotification = recent[notificationKey]
        if (lastSameNotification != null && now - lastSameNotification < 800L) return true
        // 完全相同的内容 600ms 内再次出现，视为重复回调
        val lastSameContent = recent[contentKey]
        if (lastSameContent != null && now - lastSameContent < 600L) return true

        recent[notificationKey] = now
        recent[contentKey] = now
        if (recent.size > 60) {
            val iterator = recent.entries.iterator()
            while (iterator.hasNext()) {
                if (now - iterator.next().value > 15_000L) iterator.remove()
            }
            if (recent.size > 120) recent.clear()
        }
        return false
    }

    /** 一分钟滑动窗口限流；perMinute <= 0 表示不限制。 */
    private fun allowRate(perMinute: Int): Boolean {
        if (perMinute <= 0) return true
        val now = SystemClock.elapsedRealtime()
        while (deliveries.isNotEmpty() && now - deliveries.first() > 60_000L) {
            deliveries.removeFirst()
        }
        if (deliveries.size >= perMinute) return false
        deliveries.addLast(now)
        return true
    }

    private fun resolveAppLabel(pkg: String): String {
        labelCache[pkg]?.let { return it }
        val label = try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Throwable) {
            pkg
        }
        if (labelCache.size >= 64) labelCache.clear()
        labelCache[pkg] = label
        return label
    }

    companion object {
        private const val TAG = "BulletListener"

        /** 监听被系统解绑后的重连时机（毫秒）。 */
        private val REBIND_DELAYS = longArrayOf(2_000L, 6_000L, 15_000L)

        @Volatile
        private var lastRebindRequestAt = 0L

        /**
         * 主动请求系统重新绑定通知监听。
         * 用于「已授权但监听实际断开」的场景，10 秒内最多请求一次。
         */
        fun requestRebindNow(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
            if (RuntimeState.listenerConnected) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastRebindRequestAt < 10_000L) return
            lastRebindRequestAt = now
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(context, BulletNotificationListener::class.java),
                )
            }
        }

        /** 各类 ROM / 应用常见的「汇总」文案；均为整句匹配，避免误杀正常消息。 */
        private val SUMMARY_PATTERNS = listOf(
            Regex("^(?:[^:：]{1,10}[:：]\\s*)?\\d+\\s*条(?:新)?消息$"),
            Regex("^(?:[^:：]{1,10}[:：]\\s*)?\\d+\\s*条未读(?:消息)?$"),
            Regex("^(?:你(?:收到|有)\\s*)?\\d+\\s*条(?:新)?消息$"),
            Regex("^\\[\\s*\\d+\\s*条\\s*\\]$"),
            Regex("^(?:[^:：]{1,10}[:：]\\s*)?\\d+\\s*new messages?$", RegexOption.IGNORE_CASE),
            Regex("^\\d+\\s*条$"),
            // 「3条新消息，点击查看」这类带固定后缀的汇总
            Regex("^.{0,4}\\d+\\s*条新消息(?:\\s*[，,。]?\\s*点击查看)?$"),
        )
    }
}
