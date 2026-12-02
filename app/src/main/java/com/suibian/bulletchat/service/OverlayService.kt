package com.suibian.bulletchat.service

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.suibian.bulletchat.MainActivity
import com.suibian.bulletchat.R
import com.suibian.bulletchat.data.AppSettings
import com.suibian.bulletchat.data.ChatPackages
import com.suibian.bulletchat.data.SettingsStore
import com.suibian.bulletchat.data.StatsStore
import com.suibian.bulletchat.model.DanmakuMessage
import com.suibian.bulletchat.ui.DanmakuView
import com.suibian.bulletchat.util.AppIconLoader
import com.suibian.bulletchat.util.Permissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * 前台服务：维护一条与弹幕带等高的悬浮窗。
 * 窗口更小 -> Surface 显存更低；点击仅在弹幕带内生效，带外触摸仍可穿透。
 */
class OverlayService : Service() {

    companion object {
        private const val TAG = "OverlayService"
        private const val PREFS = "bullet_chat_service"
        private const val KEY_CHANNEL = "active_channel_id"
        private const val KEY_BYPASS = "channel_bypass_dnd"
        private const val FALLBACK_CHANNEL = "bullet_chat_service_fallback"
        private const val NOTIFICATION_ID = 1001
        private const val WATCHDOG_INTERVAL_MS = 20_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        const val ACTION_START = "com.suibian.bulletchat.action.START"
        const val ACTION_STOP = "com.suibian.bulletchat.action.STOP"
        const val ACTION_TEST = "com.suibian.bulletchat.action.TEST"
        const val ACTION_REFRESH = "com.suibian.bulletchat.action.REFRESH"

        /** @return 是否成功把启动请求交给系统（Android 12+ 后台限制可能拒绝）。 */
        fun start(context: Context): Boolean {
            val intent = Intent(context, OverlayService::class.java).setAction(ACTION_START)
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "启动弹幕服务失败", t)
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }

        fun sendTest(context: Context) {
            val intent = Intent(context, OverlayService::class.java).setAction(ACTION_TEST)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                Log.w(TAG, "发送测试弹幕失败", t)
            }
        }

        /**
         * 让服务把悬浮层重新挂一遍；服务未运行时会拉起服务。
         * 用于权限变化、屏幕解锁、界面回到前台等需要自愈的时机。
         */
        fun requestOverlayCheck(context: Context) {
            if (!isRunning) {
                start(context)
                return
            }
            val intent = Intent(context, OverlayService::class.java).setAction(ACTION_START)
            try {
                context.startService(intent)
            } catch (_: Throwable) {
                // 后台启动服务被限制时忽略，交给看门狗重试
            }
        }

        /** 权限变化后重建渠道；服务未运行时不做任何事，避免把服务拉起来。 */
        fun refreshChannel(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, OverlayService::class.java).setAction(ACTION_REFRESH)
            try {
                context.startService(intent)
            } catch (_: Throwable) {
                // ignore
            }
        }
    }

    private lateinit var windowManager: WindowManager
    private var danmakuView: DanmakuView? = null
    private val handler = Handler(Looper.getMainLooper())
    private val applyLayout = Runnable { updateOverlay() }
    private var settings: AppSettings = AppSettings()
    private var lastOverlayKey: String = ""
    private var receiverRegistered = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val density: Float by lazy { resources.displayMetrics.density }
    private val spToPx: Float by lazy {
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, resources.displayMetrics)
    }

    /** 挂载失败后的退避时长；成功挂载后清零。 */
    private var attachBackoffMs = 0L
    private var lastAttachAttemptAt = 0L
    private var lastNotifiedReady: Boolean? = null
    private val maxAttachBackoffMs = 20_000L

    /**
     * 看门狗：每 20 秒核对一次实际运行情况。
     *
     * 系统的前台服务在国产 ROM 上仍可能被「悄悄」摘掉悬浮窗（切换分辨率、
     * 字体大小、多窗口、权限被临时撤销再恢复等），而服务进程还活着。
     * 没有这个循环时，服务会一直显示「已开启」却再也不出弹幕。
     */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!SettingsStore.settings.value.enabled) {
                handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
                return
            }
            try {
                checkHealth()
            } catch (t: Throwable) {
                Log.w(TAG, "看门狗检查异常", t)
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> danmakuView?.pauseRendering()
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT,
                Intent.ACTION_DREAMING_STOPPED,
                -> {
                    danmakuView?.ensureRendering()
                    ensureOverlay()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        SettingsStore.init(this)
        StatsStore.init(this)
        // 只有真正开启弹幕时才记一次运行会话，避免被误启动时污染统计
        if (SettingsStore.settings.value.enabled) StatsStore.sessionStart()
        isRunning = true
        settings = SettingsStore.settings.value
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        createNotificationChannel()
        startAsForeground()
        registerScreenReceiver()
        observeSettings()

        if (settings.enabled && isOrientationAllowed(settings)) {
            attachOverlay()
        }
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 总开关已关闭时被拉起（例如系统重试、外部误调用）：直接退出，不留僵尸前台服务
        if (intent?.action != ACTION_STOP && !SettingsStore.settings.value.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        settings = SettingsStore.settings.value
        when (intent?.action) {
            ACTION_STOP -> {
                SettingsStore.update({ it.copy(enabled = false) })
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> ensureOverlay()
            ACTION_TEST -> sendTestDanmaku()
            ACTION_REFRESH -> {
                createNotificationChannel()
                startAsForeground()
            }
        }
        return START_STICKY
    }

    /**
     * 系统在最近任务里把应用划掉时，部分 ROM 会顺带停掉服务。
     * 用户并没有关闭弹幕，这里主动拉回来。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!SettingsStore.settings.value.enabled) return
        Log.w(TAG, "任务被移除，尝试保持弹幕服务")
        handler.postDelayed({ if (!isRunning) start(this) }, 800L)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        settings = SettingsStore.settings.value
        if (!settings.enabled) return

        // 注意：这里必须用 newConfig 的方向，resources.configuration 可能仍是旧值
        if (!settings.displayOrientation.matches(newConfig.orientation)) {
            detachOverlay()
            return
        }

        if (danmakuView == null) {
            attachOverlay(newConfig.orientation)
        } else {
            // 保留视图，只更新窗口尺寸/位置；DanmakuView 会按新尺寸重排已有弹幕
            updateOverlay()
            // 个别 ROM 在回调时刻仍返回旧度量，稍后再校正一次
            handler.postDelayed({ updateOverlay() }, 150L)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            // 只清缓存，不动正在显示的弹幕：清空会让用户看到消息凭空消失
            AppIconLoader.clear()
            Log.d(TAG, "内存偏低，清理图标缓存")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun isOrientationAllowed(value: AppSettings): Boolean =
        value.displayOrientation.matches(resources.configuration.orientation)

    private fun screenHeight(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.height()
        } else {
            resources.displayMetrics.heightPixels
        }

    /**
     * 单条弹幕的完整高度：文字行高 + 上下内边距（6dp×2）+ 轨道间隙（6dp）。
     * 必须与 DanmakuView 里胶囊的实际高度一致，否则气泡会超出轨道、被窗口裁切或互相重叠。
     */
    private fun lanePx(): Float {
        val textHeight = settings.fontSp * spToPx * 1.25f
        return textHeight + dp(12).toFloat() + dp(6).toFloat()
    }

    /** 弹幕带最多占屏幕 62%；屏幕矮（横屏）时自动减少有效轨道。 */
    private fun effectiveLanes(): Int {
        val maxBand = (screenHeight() * 0.62f).coerceAtLeast(dp(40).toFloat())
        val maxLanes = (maxBand / lanePx()).toInt().coerceIn(1, 8)
        return settings.laneCount.coerceIn(1, 8).coerceAtMost(maxLanes)
    }

    private fun bandHeight(): Int =
        (lanePx() * effectiveLanes()).toInt().coerceAtLeast(dp(40))

    private fun dp(value: Int): Int = (value * density).toInt()

    /** Android 8.0 起使用 TYPE_APPLICATION_OVERLAY，更低版本回落到 TYPE_PHONE。 */
    @Suppress("DEPRECATION")
    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun pendingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val screen = screenHeight()
        val height = bandHeight().coerceAtMost(screen)
        val y = (screen * settings.positionPercent.coerceIn(0, 70) / 100f)
            .toInt()
            .coerceIn(0, max(0, screen - height))

        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        flags = flags or if (settings.clickToOpen) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            height,
            overlayType(),
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.y = y
        }
    }

    private fun attachOverlay(orientationOverride: Int? = null) {
        if (danmakuView != null) return
        settings = SettingsStore.settings.value
        if (!settings.enabled) return
        if (!Permissions.canDrawOverlays(this)) {
            Log.w(TAG, "没有悬浮窗权限")
            RuntimeState.setOverlayReady(false)
            RuntimeState.note("缺少悬浮窗权限，弹幕无法显示")
            return
        }
        val orientation = orientationOverride ?: resources.configuration.orientation
        if (!settings.displayOrientation.matches(orientation)) return

        // 失败退避：ROM 短暂拒绝 addView 时不要每 20 秒硬撞，逐步放宽重试间隔
        val now = SystemClock.elapsedRealtime()
        if (attachBackoffMs > 0L && now - lastAttachAttemptAt < attachBackoffMs) return
        lastAttachAttemptAt = now

        val view = DanmakuView(this).apply {
            config = settings.toConfig()
            onDanmakuClick = { message -> openMessage(message) }
            onDanmakuLongClick = { message -> copyMessage(message) }
        }
        try {
            windowManager.addView(view, buildLayoutParams())
            danmakuView = view
            attachBackoffMs = 0L
            DanmakuBus.attach(view)
            RuntimeState.note("")
            refreshForegroundNotification()
        } catch (t: Throwable) {
            Log.e(TAG, "添加悬浮层失败", t)
            attachBackoffMs = if (attachBackoffMs == 0L) {
                1_000L
            } else {
                (attachBackoffMs * 2).coerceAtMost(maxAttachBackoffMs)
            }
            RuntimeState.setOverlayReady(false)
            RuntimeState.note("悬浮层挂载失败，${attachBackoffMs / 1000} 秒后重试")
            runCatching { windowManager.removeViewImmediate(view) }
        }
    }

    private fun detachOverlay() {
        val view = danmakuView ?: return
        DanmakuBus.detach(view)
        view.onReadyChanged = null
        view.pauseRendering()
        try {
            windowManager.removeView(view)
        } catch (_: Throwable) {
            // ignore
        }
        danmakuView = null
        RuntimeState.setOverlayReady(false)
    }

    /**
     * 自愈：权限、方向、窗口挂载状态全部核对一遍，能修的直接修。
     * 由解锁广播、界面回到前台与看门狗共同调用。
     */
    fun ensureOverlay() {
        settings = SettingsStore.settings.value
        if (!settings.enabled) return
        if (!Permissions.canDrawOverlays(this)) {
            if (danmakuView != null) detachOverlay()
            RuntimeState.note("缺少悬浮窗权限，弹幕无法显示")
            return
        }
        if (!isOrientationAllowed(settings)) {
            if (danmakuView != null) detachOverlay()
            return
        }
        val view = danmakuView
        if (view == null) {
            attachOverlay()
            return
        }
        if (!view.isAttachedToWindow) {
            Log.w(TAG, "悬浮层不在窗口上，重建")
            detachOverlay()
            attachBackoffMs = 0L
            attachOverlay()
            return
        }
        view.ensureRendering()
        if (view.isRenderable()) RuntimeState.setOverlayReady(true)
    }

    /** 看门狗主体：处理「服务还活着但悬浮层/渲染已经不正常」的情况。 */
    private fun checkHealth() {
        settings = SettingsStore.settings.value
        if (!settings.enabled) {
            if (danmakuView != null) detachOverlay()
            return
        }
        if (!Permissions.canDrawOverlays(this)) {
            if (danmakuView != null) detachOverlay()
            RuntimeState.note("悬浮窗权限已被关闭")
            return
        }
        if (!isOrientationAllowed(settings)) {
            if (danmakuView != null) detachOverlay()
            return
        }

        val view = danmakuView
        if (view == null) {
            attachOverlay()
            return
        }
        if (!view.isAttachedToWindow) {
            Log.w(TAG, "悬浮层被系统移除，自动重建")
            detachOverlay()
            attachBackoffMs = 0L
            attachOverlay()
            return
        }
        // 窗口在、但长时间量不出尺寸：同样重建一次
        if ((view.width <= 0 || view.height <= 0) &&
            SystemClock.elapsedRealtime() - lastAttachAttemptAt > 8_000L
        ) {
            Log.w(TAG, "悬浮层尺寸异常，重建")
            detachOverlay()
            attachBackoffMs = 0L
            attachOverlay()
            return
        }
        view.ensureRendering()
        if (view.isRenderable() && !RuntimeState.overlayReady) {
            RuntimeState.setOverlayReady(true)
            refreshForegroundNotification()
        }
    }

    private fun updateOverlay() {
        val view = danmakuView ?: return
        view.config = settings.toConfig()
        try {
            windowManager.updateViewLayout(view, buildLayoutParams())
        } catch (t: Throwable) {
            Log.w(TAG, "更新悬浮层失败，重建窗口", t)
            detachOverlay()
            attachBackoffMs = 0L
            attachOverlay()
        }
    }

    private fun observeSettings() {
        scope.launch {
            SettingsStore.settings.collect { value ->
                settings = value
                if (!value.enabled) {
                    detachOverlay()
                    return@collect
                }
                if (!isOrientationAllowed(value)) {
                    detachOverlay()
                    return@collect
                }
                if (danmakuView == null) {
                    attachOverlay()
                    lastOverlayKey = overlayKey(value)
                    return@collect
                }
                // 只有真正影响悬浮层的字段变化才重建窗口：
                // 打字改关键词、开关安静时段等都会触发设置流，但没必要每敲一下都重排窗口
                val key = overlayKey(value)
                if (key == lastOverlayKey) return@collect
                lastOverlayKey = key
                handler.removeCallbacks(applyLayout)
                handler.postDelayed(applyLayout, 60L)
            }
        }
    }

    /** 影响悬浮层几何 / 绘制的字段签名。 */
    private fun overlayKey(value: AppSettings): String = buildString {
        append(value.fontSp).append('|')
        append(value.laneCount).append('|')
        append(value.positionPercent).append('|')
        append(value.alphaPercent).append('|')
        append(value.cardAlphaPercent).append('|')
        append(value.cardStyle).append('|')
        append(value.cardTheme).append('|')
        append(value.showAppIcon).append('|')
        append(value.clickToOpen).append('|')
        append(value.displayOrientation)
    }

    private fun startAsForeground() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground 失败，尝试无类型启动", t)
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), 0)
            } catch (t2: Throwable) {
                Log.e(TAG, "startForeground 仍然失败", t2)
            }
        }
    }

    private fun buildNotification(): android.app.Notification {
        val ready = RuntimeState.overlayReady
        val text = when {
            !SettingsStore.settings.value.enabled -> "已停止"
            ready -> "所选应用的新消息将以弹幕显示"
            else -> "正在挂载悬浮层，若长时间无弹幕请在应用内运行自检"
        }
        return NotificationCompat.Builder(this, currentChannelId())
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("弹幕通知运行中")
            .setContentText(text)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    11,
                    Intent(this, MainActivity::class.java),
                    pendingFlags(),
                ),
            )
            .addAction(
                0,
                "停止",
                PendingIntent.getService(
                    this,
                    12,
                    Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
                    pendingFlags(),
                ),
            )
            .build()
    }

    /** 挂载状态变化时刷新前台通知，避免界面显示「运行中」但实际没挂上。 */
    private fun refreshForegroundNotification() {
        val ready = RuntimeState.overlayReady
        if (lastNotifiedReady == ready) return
        lastNotifiedReady = ready
        // Android 13+ 未授予通知权限时 notify 会被系统忽略，先做一次显式检查
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Throwable) {
            // 通知渠道被用户删除等场景，忽略即可
        }
    }

    private fun currentChannelId(): String =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            FALLBACK_CHANNEL
        } else {
            getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_CHANNEL, FALLBACK_CHANNEL)
                ?: FALLBACK_CHANNEL
        }

    /**
     * 免打扰状态下，前台通知必须能绕过勿扰，否则部分 ROM 会把服务当作不可见后台服务限制。
     *
     * 注意：Android 的渠道重要性 / bypassDnd 一旦创建就不可修改，且「删除后用同名 ID 重建」
     * 会继承旧渠道的设置。因此这里按「是否已授权免打扰」生成一个全新的渠道 ID，
     * 授权状态变化时创建新渠道并删除旧的，确保 bypassDnd 真正生效。
     */
    private fun createNotificationChannel(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return FALLBACK_CHANNEL

        val manager = getSystemService(NotificationManager::class.java)
            ?: return FALLBACK_CHANNEL
        val bypassDnd = Permissions.hasDndAccess(this)
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val savedId = prefs.getString(KEY_CHANNEL, null)

        // 以「上次创建渠道时的授权状态」为准。
        // 不能用 canBypassDnd() 判断：部分 ROM 即使 setBypassDnd(true) 成功也返回 false，
        // 那样每次刷新都会重建渠道。
        val savedBypass = prefs.getBoolean(KEY_BYPASS, false)
        if (savedId != null && savedBypass == bypassDnd) {
            if (manager.getNotificationChannel(savedId) != null) return savedId
        }

        val newId = (if (bypassDnd) "bullet_chat_dnd_" else "bullet_chat_std_") +
            System.currentTimeMillis()
        val channel = NotificationChannel(
            newId,
            getString(R.string.channel_name),
            // DEFAULT：勿扰下更容易被系统放行；无声音、无振动、不弹横幅
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = getString(R.string.channel_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            if (bypassDnd) {
                runCatching { setBypassDnd(true) }
            }
        }
        manager.createNotificationChannel(channel)
        prefs.edit()
            .putString(KEY_CHANNEL, newId)
            .putBoolean(KEY_BYPASS, bypassDnd)
            .apply()

        if (savedId != null && savedId != newId) {
            runCatching { manager.deleteNotificationChannel(savedId) }
        }
        Log.d(TAG, "通知渠道已就绪：$newId（bypassDnd=$bypassDnd）")
        return newId
    }

    private fun registerScreenReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            // 解锁与「屏保结束」也当作恢复信号：部分 ROM 只发其中一个
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_DREAMING_STOPPED)
        }
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
    }

    private fun sendTestDanmaku() {
        settings = SettingsStore.settings.value
        if (!settings.enabled) {
            Toast.makeText(this, "弹幕已关闭，请先开启", Toast.LENGTH_SHORT).show()
            return
        }
        if (danmakuView == null) attachOverlay()
        val view = danmakuView
        if (view == null) {
            Toast.makeText(this, "悬浮层未就绪，请检查悬浮窗权限", Toast.LENGTH_SHORT).show()
            return
        }
        view.ensureRendering()
        val samples = listOf(
            Triple(ChatPackages.WECHAT, "小林", "今晚一起吃饭吗？"),
            Triple(ChatPackages.QQ, "产品群", "新版本已经发到群里了，大家看下"),
            Triple(
                ChatPackages.WECHAT,
                "妈妈",
                "这是一条很长的测试消息，用来确认弹幕会以单行滚动的方式完整展示，不换行也不截断；位置、透明度、字号和速度都可以在设置里调整。",
            ),
        )
        view.whenReady {
            scope.launch {
                samples.forEachIndexed { index, (pkg, title, text) ->
                    if (index > 0) delay(420)
                    val label = when (pkg) {
                        ChatPackages.WECHAT -> "微信"
                        ChatPackages.QQ -> "QQ"
                        else -> pkg
                    }
                    view.push(
                        DanmakuMessage(
                            packageName = pkg,
                            appLabel = label,
                            title = title,
                            text = text,
                            icon = AppIconLoader.load(this@OverlayService, pkg, 36),
                        ),
                    )
                }
            }
        }
    }

    /**
     * 优先使用通知原始 contentIntent，可直接跳到对应会话；
     * 再尝试以自由窗口（小窗）方式启动，失败则普通打开。
     */
    private fun openMessage(message: DanmakuMessage) {
        val options = if (settings.tryFloatingWindow) floatingOptions() else null
        val pending = message.contentIntent

        if (pending != null) {
            try {
                if (options != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    pending.send(this, 0, null, null, null, null, options.toBundle())
                } else {
                    pending.send()
                }
                return
            } catch (t: Throwable) {
                Log.w(TAG, "contentIntent 打开失败", t)
            }
        }

        val launch = packageManager.getLaunchIntentForPackage(message.packageName) ?: return
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (options != null) startActivity(launch, options.toBundle()) else startActivity(launch)
        } catch (_: Throwable) {
            try {
                startActivity(launch)
            } catch (_: Throwable) {
                // ignore
            }
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun floatingOptions(): ActivityOptions? {
        // 自由窗口 / setLaunchBounds 只在 Android 7.0+ 有意义
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            val options = ActivityOptions.makeBasic()
            var applied = false
            try {
                val method = ActivityOptions::class.java
                    .getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
                method.invoke(options, 5) // WINDOWING_MODE_FREEFORM
                applied = true
            } catch (_: Throwable) {
                // 隐藏 API 不可用
            }
            if (!applied && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val dm = resources.displayMetrics
                options.setLaunchBounds(
                    Rect(
                        dp(8),
                        dp(64),
                        (dm.widthPixels * 0.78f).toInt(),
                        (dm.heightPixels * 0.56f).toInt(),
                    ),
                )
            }
            options
        } catch (_: Throwable) {
            null
        }
    }

    override fun onDestroy() {
        // 用户主动停止时会先把 enabled 置 false；仍为 true 说明是系统回收，需要自动拉起
        val shouldRestart = SettingsStore.settings.value.enabled
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        if (receiverRegistered) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (_: Throwable) {
                // ignore
            }
            receiverRegistered = false
        }
        detachOverlay()
        RuntimeState.setOverlayReady(false)
        AppIconLoader.clear()
        StatsStore.sessionEnd()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()

        if (shouldRestart) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (SettingsStore.settings.value.enabled && !isRunning) {
                    Log.w(TAG, "服务被系统回收，尝试自动恢复")
                    start(this)
                }
            }, 1500L)
        }
    }

    private fun AppSettings.toConfig() = DanmakuView.Config(
        laneCount = effectiveLanes(),
        alphaPercent = alphaPercent,
        fontSp = fontSp,
        speedPercent = speedPercent,
        showAppIcon = showAppIcon,
        clickable = clickToOpen,
        cardStyle = cardStyle,
        cardAlphaPercent = cardAlphaPercent,
        cardDark = resolveDark(resources.configuration.uiMode),
    )

    /** 长按弹幕：把完整内容复制到剪贴板，方便回到应用里粘贴查看。 */
    private fun copyMessage(message: DanmakuMessage) {
        val content = message.displayText
        if (content.isBlank()) return
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("弹幕内容", content))
            Toast.makeText(this, "已复制弹幕内容", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Log.w(TAG, "复制弹幕失败", t)
        }
    }
}
