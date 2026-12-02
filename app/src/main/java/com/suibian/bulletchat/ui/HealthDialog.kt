package com.suibian.bulletchat.ui

import android.app.Activity
import android.app.AlertDialog
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.suibian.bulletchat.service.OverlayService
import com.suibian.bulletchat.service.RuntimeState
import com.suibian.bulletchat.util.Permissions

/**
 * 运行自检：把「通知 → 监听 → 服务 → 悬浮层」这条链路的每一环摊开，
 * 哪一环断了就点哪一环去修。
 *
 * 弹幕偶发不显示时，绝大多数情况是其中某一环被系统悄悄改了状态
 * （权限被回收、监听被解绑、服务被冻结、悬浮窗被移除），
 * 这个面板让用户不必靠猜。
 */
class HealthDialog(
    private val activity: Activity,
    private val onFix: (Int) -> Unit,
) {

    private data class Item(
        val title: String,
        val subtitle: String,
        val ok: Boolean,
        val okText: String,
        val badText: String,
    )

    fun show() {
        val items = collect()
        val okCount = items.count { it.ok }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(6), activity.dp(20), activity.dp(6))
        }

        root.addView(
            activity.textView(
                "$okCount / ${items.size} 项正常",
                13f,
                if (okCount == items.size) Palette.SUCCESS else Palette.WARN,
                true,
            ),
        )
        root.addView(
            activity.textView(
                "按「通知 → 监听 → 服务 → 悬浮层」的顺序检查，异常项可直接点击修复。",
                11f,
                Palette.MUTED,
            ).apply {
                setPadding(0, activity.dp(6), 0, activity.dp(10))
                setLineSpacing(0f, 1.3f)
            },
        )

        items.forEachIndexed { index, item ->
            if (index > 0) {
                root.addView(
                    activity.divider(),
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, activity.dp(1)),
                )
            }
            root.addView(row(item, index))
        }

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        }

        AlertDialog.Builder(activity)
            .setTitle("运行自检")
            .setView(scroll)
            .setPositiveButton("完成", null)
            .show()
    }

    private fun collect(): List<Item> {
        val hasNotification = Permissions.hasNotificationAccess(activity)
        val hasOverlay = Permissions.canDrawOverlays(activity)
        val serviceRunning = OverlayService.isRunning
        val overlayReady = RuntimeState.overlayReady
        val issue = RuntimeState.lastIssue

        return listOf(
            Item(
                "通知使用权",
                if (hasNotification) "已授权读取通知" else "未授权，读不到任何新消息",
                hasNotification,
                "已授权",
                "未授权",
            ),
            Item(
                "悬浮窗权限",
                if (hasOverlay) "可在其他应用上绘制" else "未授权，弹幕无处显示",
                hasOverlay,
                "已授权",
                "未授权",
            ),
            Item(
                "弹幕服务",
                if (serviceRunning) "前台服务运行中" else "未运行，消息不会转发",
                serviceRunning,
                "运行中",
                "已停止",
            ),
            Item(
                "悬浮层",
                when {
                    overlayReady -> "已挂载，可正常显示弹幕"
                    issue.isNotBlank() -> issue
                    else -> "尚未挂载到窗口"
                },
                overlayReady,
                "已就绪",
                "未就绪",
            ),
            Item(
                "通知监听连接",
                if (RuntimeState.listenerConnected) "系统已绑定监听服务" else "监听已断开，需要重新绑定",
                RuntimeState.listenerConnected,
                "已连接",
                "已断开",
            ),
            Item(
                "免打扰权限",
                if (Permissions.hasDndAccess(activity)) "勿扰模式下仍可显示" else "勿扰开启后可能被一起拦截",
                Permissions.hasDndAccess(activity),
                "已授权",
                "未授权",
            ),
            Item(
                "后台运行",
                if (Permissions.isIgnoringBattery(activity)) "已忽略电池优化" else "可能被系统冻结，建议加入白名单",
                Permissions.isIgnoringBattery(activity),
                "已优化",
                "受限制",
            ),
        )
    }

    private fun row(item: Item, index: Int): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, activity.dp(12), 0, activity.dp(12))
            isClickable = true
            isFocusable = true
        }
        val left = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        left.addView(activity.textView(item.title, 14f, Palette.TEXT, true))
        left.addView(
            activity.textView(item.subtitle, 11f, Palette.MUTED).apply {
                setPadding(0, activity.dp(4), 0, 0)
                setLineSpacing(0f, 1.25f)
            },
        )
        row.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val status = activity.textView(
            if (item.ok) item.okText else item.badText,
            12f,
            if (item.ok) Palette.SUCCESS else Palette.DANGER,
            true,
        )
        row.addView(status)

        if (!item.ok) {
            row.addView(
                activity.textView("修复", 12f, Palette.ACCENT, true).apply {
                    setPadding(activity.dp(10), 0, 0, 0)
                },
            )
        }
        row.setOnClickListener {
            if (!item.ok) onFix(index)
        }
        return row
    }
}
