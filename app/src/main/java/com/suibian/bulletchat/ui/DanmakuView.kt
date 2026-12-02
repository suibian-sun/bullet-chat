package com.suibian.bulletchat.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.suibian.bulletchat.data.CardStyle
import com.suibian.bulletchat.model.DanmakuMessage
import kotlin.math.max
import kotlin.math.min

/**
 * 轻量弹幕视图（单行模式）：
 * - 每条消息只占一行，不换行；文本超过屏幕宽度时按完整宽度绘制，靠滚动逐字露出
 * - 三种卡片外观：圆角轮廓 / 强调条 / 极简文字，卡片底色始终透明
 * - 轮廓透明度与文字透明度分开控制
 * - 长消息与短消息使用同一像素速度，长度只影响占用轨道的时长
 * - 尺寸变化（横竖屏切换）时保留在屏弹幕并按比例重排，不丢消息也不闪屏
 * - 空闲自动停帧；长按可复制弹幕内容
 */
class DanmakuView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    data class Config(
        val laneCount: Int = 5,
        val alphaPercent: Int = 100,
        val fontSp: Int = 16,
        val speedPercent: Int = 100,
        val showAppIcon: Boolean = true,
        val clickable: Boolean = false,
        val cardStyle: CardStyle = CardStyle.BUBBLE,
        /** 轮廓透明度：仅影响描边与强调条，底色恒为透明。 */
        val cardAlphaPercent: Int = 0,
        /** true 使用深色卡片（深色描边 + 浅色文字），适配深色应用与视频。 */
        val cardDark: Boolean = false,
    )

    private class Item(
        val message: DanmakuMessage,
        val icon: Bitmap?,
        val text: String,
        val width: Float,
        val height: Float,
        var speed: Float,
        val baselineOffset: Float,
        val iconSize: Float,
        val iconGap: Float,
    ) {
        var lane: Int = 0
        var x: Float = 0f
        var top: Float = 0f
        var pressed: Boolean = false

        /** 0→1 进场淡入，避免整条突然出现 */
        var appear: Float = 0f

        /** 入队时刻，用于丢弃排队过久、已经过时的消息 */
        val bornAt: Long = SystemClock.elapsedRealtime()
    }

    var config: Config = Config()
        set(value) {
            val fontChanged = field.fontSp != value.fontSp || field.showAppIcon != value.showAppIcon
            val laneChanged = field.laneCount != value.laneCount
            field = value
            isClickable = value.clickable
            applyPaints()
            when {
                fontChanged -> clearAll()
                laneChanged -> relayout()
            }
            invalidate()
        }

    var onDanmakuClick: ((DanmakuMessage) -> Unit)? = null
    var onDanmakuLongClick: ((DanmakuMessage) -> Unit)? = null

    /** 视图是否已经可以承载弹幕（挂载 + 完成布局）变化时回调，用于对外暴露运行状态。 */
    var onReadyChanged: ((Boolean) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val spToPx = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        1f,
        resources.displayMetrics,
    )

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accentBarPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        color = 0xFF101B2D.toInt()
        isSubpixelText = true
    }
    private val haloPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }

    private val items = ArrayList<Item>(16)
    private val waiting = ArrayList<Item>(8)
    private val laneLast = HashMap<Int, Item>()
    private val rect = RectF()
    private val innerRect = RectF()
    private val iconRect = RectF()

    private var laneHeight = 1f
    private var alpha = 255
    private var cardAlpha = 0
    private var attached = false
    private var paused = false
    private var running = false
    private var lastFrameNs = 0L
    private var pressedItem: Item? = null
    private var longPressFired = false
    private var readyAction: (() -> Unit)? = null
    private val handler = Handler(Looper.getMainLooper())
    private val longPressAction = Runnable {
        val target = pressedItem ?: return@Runnable
        longPressFired = true
        target.pressed = false
        pressedItem = null
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        onDanmakuLongClick?.invoke(target.message)
        invalidate()
    }

    init {
        applyPaints()
    }

    private fun applyPaints() {
        alpha = (config.alphaPercent.coerceIn(5, 100) / 100f * 255f).toInt()
        cardAlpha = (config.cardAlphaPercent.coerceIn(0, 100) / 100f * 255f).toInt()
        val textSize = config.fontSp * spToPx
        textPaint.textSize = textSize
        // 先定颜色再定 alpha：设置 color 会把 alpha 重置为 255
        textPaint.color = if (config.cardDark) 0xFFF2F6FF.toInt() else 0xFF101B2D.toInt()
        textPaint.alpha = alpha
        haloPaint.textSize = textSize
        haloPaint.strokeWidth = (textSize * 0.20f).coerceIn(2f, 5f * density)
        haloPaint.color = if (config.cardDark) 0xFF10131A.toInt() else Color.WHITE
        haloPaint.alpha = alpha
        iconPaint.alpha = alpha
        pressedPaint.color = if (config.cardDark) {
            Color.argb((alpha * 0.95f).toInt(), 138, 180, 255)
        } else {
            Color.argb((alpha * 0.9f).toInt(), 37, 99, 235)
        }
    }

    /** 视图当前是否可承载弹幕：已挂载且已测量出尺寸。 */
    fun isRenderable(): Boolean = isAttachedToWindow && width > 0 && height > 0

    /**
     * 立即渲染一条弹幕。
     * 视图尚未完成布局时返回 false，由投递方在极短窗口内重试；
     * 若此前因息屏被暂停、而系统此刻已可交互，则顺带恢复渲染。
     */
    fun push(message: DanmakuMessage): Boolean {
        if (width <= 0 || height <= 0) return false
        if (paused && isInteractive()) resumeRendering()
        enqueue(buildItem(message))
        return true
    }

    /** 系统是否处于可交互状态（亮屏且未休眠）。 */
    private fun isInteractive(): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return power?.isInteractive ?: true
    }

    /**
     * 自愈入口：亮屏后若仍停在暂停态，直接恢复渲染。
     * 部分 ROM 不投递 ACTION_SCREEN_ON，只靠广播会让弹幕永久停住。
     */
    fun ensureRendering() {
        if (!isAttachedToWindow) return
        if (paused && isInteractive()) paused = false
        if (!paused && !running && (items.isNotEmpty() || waiting.isNotEmpty())) startLoop()
    }

    /** 视图可绘制后再执行一次动作（用于测试弹幕，不缓存任何消息）。 */
    fun whenReady(action: () -> Unit) {
        if (width > 0 && height > 0) {
            action()
            return
        }
        readyAction = action
        // 兜底：个别 ROM 不会给悬浮窗派发布局，1.5 秒后仍尝试执行一次，避免测试按钮毫无反应
        handler.removeCallbacks(readyFallback)
        handler.postDelayed(readyFallback, 1_500L)
    }

    private val readyFallback = Runnable {
        val action = readyAction ?: return@Runnable
        readyAction = null
        action()
    }

    fun clearAll() {
        items.clear()
        waiting.clear()
        laneLast.clear()
        pressedItem = null
        handler.removeCallbacks(longPressAction)
        handler.removeCallbacks(readyFallback)
        readyAction = null
        invalidate()
    }

    private fun buildItem(message: DanmakuMessage): Item {
        val icon = if (config.showAppIcon) message.icon else null
        val padH = 12f * density
        val padV = 6f * density
        val iconSize = if (icon != null) config.fontSp * spToPx * 1.05f else 0f
        val iconGap = if (icon != null) 7f * density else 0f

        // 单行文本：宽度按实际像素测量，不换行，也不截断
        val text = message.displayText.replace('\n', ' ')
        val textWidth = textPaint.measureText(text)
        val metrics = textPaint.fontMetrics
        val textHeight = metrics.descent - metrics.ascent

        val itemHeight = max(textHeight, iconSize) + padV * 2
        val itemWidth = padH * 2 + iconSize + iconGap + textWidth

        // 统一像素速度：长消息与短消息以完全相同的速度穿过屏幕。
        // 旧实现按「通过时间固定」换算，文字越长速度越快，长消息会像被快进一样刷过去；
        // 现在改为固定 px/s，长度只影响占用轨道的时间，不影响滚动速度。
        // 极端长文本（超过一百多字）额外允许加速，避免一条消息霸屏好几分钟。
        val screenWidth = width.coerceAtLeast(1).toFloat()
        val speed = speedFor(itemWidth, screenWidth)

        return Item(
            message = message,
            icon = icon,
            text = text,
            width = itemWidth,
            height = itemHeight,
            speed = speed,
            baselineOffset = padV - metrics.ascent,
            iconSize = iconSize,
            iconGap = iconGap,
        )
    }

    private fun enqueue(item: Item) {
        // 长期息屏或极端刷屏时限制在屏条数，避免列表无上限增长
        while (items.size >= MAX_ON_SCREEN) {
            val oldest = items.firstOrNull() ?: break
            removeItem(oldest)
        }
        if (assignLane(item)) {
            items.add(item)
        } else {
            if (waiting.size >= MAX_WAITING) waiting.removeAt(0)
            waiting.add(item)
        }
        startLoop()
        invalidate()
    }

    /** 固定像素速度：与文本长度无关，长消息与短消息走完全一样快。 */
    private fun speedFor(itemWidth: Float, screenWidth: Float): Float {
        val factor = config.speedPercent.coerceIn(30, 300) / 100f
        val base = screenWidth / BASE_PASS_SECONDS * factor
        val slowestAllowed = (screenWidth + itemWidth) / MAX_PASS_SECONDS * factor
        return max(base, slowestAllowed)
    }

    private fun laneCount(): Int = config.laneCount.coerceIn(1, 8)

    private fun assignLane(item: Item): Boolean {
        if (width <= 0) return false
        val gap = 26f * density
        val total = laneCount()

        for (lane in 0 until total) {
            val last = laneLast[lane]
            if (last != null && last.x + last.width + gap >= width) continue
            item.lane = lane
            item.x = width.toFloat()
            item.top = lane * laneHeight + (laneHeight - item.height) / 2f
            // 同轨道后发弹幕不得快于前一条，否则会在滚动途中追尾重叠
            if (last != null) item.speed = min(item.speed, last.speed)
            laneLast[lane] = item
            return true
        }
        return false
    }

    /** 仅在轨道数变化时重排，不丢弃已显示的弹幕。 */
    private fun relayout() {
        val total = laneCount()
        val newLane = (height.toFloat() / total).coerceAtLeast(1f)
        laneHeight = newLane
        laneLast.clear()
        items.forEach { item ->
            item.lane = item.lane.coerceIn(0, total - 1)
            item.top = item.lane * newLane + (newLane - item.height) / 2f
            laneLast[item.lane] = item
        }
        invalidate()
    }

    private fun removeItem(item: Item) {
        items.remove(item)
        if (pressedItem === item) pressedItem = null
        if (laneLast[item.lane] === item) laneLast.remove(item.lane)
    }

    private fun step(dt: Float) {
        val iterator = items.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            item.x -= item.speed * dt
            if (item.appear < 1f) item.appear = (item.appear + dt * 6f).coerceAtMost(1f)
            if (item.x + item.width < -8f * density) {
                iterator.remove()
                if (laneLast[item.lane] === item) laneLast.remove(item.lane)
            }
        }

        // 排队超过 20 秒仍未上轨的消息已过时，直接丢弃，不延后补发。
        // 旧值是 6 秒：一条长消息占住轨道时，后面的短消息会被成批丢掉，
        // 表现为「发了消息但什么都没看到」，这里放宽到 20 秒。
        val now = SystemClock.elapsedRealtime()
        waiting.removeAll { now - it.bornAt > 20_000L }

        var moved = 0
        while (waiting.isNotEmpty() && moved < 3) {
            val candidate = waiting.first()
            if (!assignLane(candidate)) break
            waiting.removeAt(0)
            items.add(candidate)
            moved++
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val total = laneCount()
        val newLane = (h.toFloat() / total).coerceAtLeast(1f)

        if (oldw > 0 && oldh > 0 && items.isNotEmpty()) {
            // 横竖屏切换：按新宽度缩放横向进度，保留正在显示的弹幕
            val ratio = w.toFloat() / oldw
            laneLast.clear()
            items.forEach { item ->
                item.x = (item.x * ratio).coerceAtLeast(-item.width)
                item.lane = item.lane.coerceIn(0, total - 1)
                item.top = item.lane * newLane + (newLane - item.height) / 2f
                // 速度按新屏宽重算，否则横屏下会明显变慢 / 竖屏下变快
                item.speed = speedFor(item.width, w.toFloat().coerceAtLeast(1f))
                laneLast[item.lane] = item
            }
        }

        laneHeight = newLane
        readyAction?.let {
            readyAction = null
            handler.removeCallbacks(readyFallback)
            it()
        }
        onReadyChanged?.invoke(w > 0 && h > 0)
        if (items.isNotEmpty()) startLoop()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (items.isEmpty()) return

        val style = config.cardStyle
        for (item in items) {
            val itemAlpha = (alpha * item.appear).toInt().coerceIn(0, 255)
            if (itemAlpha <= 0) continue

            rect.set(item.x, item.top, item.x + item.width, item.top + item.height)
            val radius = when (style) {
                CardStyle.BUBBLE -> item.height / 2f
                CardStyle.CARD -> 11f * density
                CardStyle.MINIMAL -> 0f
            }

            // 所有样式的卡片底色一律不绘制：弹幕始终是透明背景，
            // 只保留可选描边 / 强调条，避免白色卡片挡住下层应用的内容。
            val outlineAlpha = (cardAlpha * item.appear).toInt().coerceIn(0, 255)
            if (style != CardStyle.MINIMAL && outlineAlpha > 0) {
                borderPaint.color = if (config.cardDark) {
                    Color.argb((outlineAlpha * 0.30f).toInt(), 255, 255, 255)
                } else {
                    Color.argb((outlineAlpha * 0.30f).toInt(), 30, 64, 120)
                }
                canvas.drawRoundRect(rect, radius, radius, borderPaint)

                if (style == CardStyle.CARD) {
                    // 左侧强调条，接近系统通知的视觉语言
                    accentBarPaint.color = if (config.cardDark) {
                        Color.argb(outlineAlpha, 96, 150, 255)
                    } else {
                        Color.argb(outlineAlpha, 37, 99, 235)
                    }
                    val inset = 6f * density
                    innerRect.set(
                        rect.left + inset,
                        rect.top + inset,
                        rect.left + inset + 3.5f * density,
                        rect.bottom - inset,
                    )
                    canvas.drawRoundRect(innerRect, 2f * density, 2f * density, accentBarPaint)
                }
            }

            if (item.pressed) {
                canvas.drawRoundRect(
                    rect,
                    if (style == CardStyle.MINIMAL) 10f * density else radius,
                    if (style == CardStyle.MINIMAL) 10f * density else radius,
                    pressedPaint,
                )
            }

            var contentX = item.x + 12f * density
            val icon = item.icon
            if (icon != null) {
                val iconTop = item.top + (item.height - item.iconSize) / 2f
                iconRect.set(contentX, iconTop, contentX + item.iconSize, iconTop + item.iconSize)
                // 没有卡片底色，给图标垫一层淡底，避免图标与下方画面混在一起
                bgPaint.color = if (config.cardDark) {
                    Color.argb((itemAlpha * 0.55f).toInt(), 0, 0, 0)
                } else {
                    Color.argb((itemAlpha * 0.88f).toInt(), 255, 255, 255)
                }
                canvas.drawRoundRect(iconRect, 5f * density, 5f * density, bgPaint)
                iconPaint.alpha = itemAlpha
                canvas.drawBitmap(icon, null, iconRect, iconPaint)
                contentX += item.iconSize + item.iconGap
            }

            val baseline = item.top + item.baselineOffset
            textPaint.alpha = itemAlpha
            // 透明背景下文字必须自带对比度：所有样式都先画一层描边
            haloPaint.alpha = itemAlpha
            drawSegmented(canvas, item.text, contentX, baseline, haloPaint)
            drawSegmented(canvas, item.text, contentX, baseline, textPaint)
        }
    }

    /**
     * 分段绘制文本。
     *
     * 硬件加速下单次 drawText 的长字符串会被转成一张纹理，超过 GPU 纹理上限
     * （常见 4096px）时会被整段截断——这正是「超长消息不显示」的根因。
     * 按固定字符数切段后逐段绘制，既不会触发上限，也不会丢掉任何文字。
     */
    private fun drawSegmented(canvas: Canvas, text: String, x: Float, baseline: Float, paint: Paint) {
        if (text.isEmpty()) return
        var start = 0
        var cursor = x
        while (start < text.length) {
            var end = min(start + SEGMENT_CHARS, text.length)
            // 不要从代理对中间切开，否则后半句会变成乱码
            if (end < text.length && Character.isLowSurrogate(text[end])) end--
            if (end <= start) end = min(start + 1, text.length)
            canvas.drawText(text, start, end, cursor, baseline, paint)
            cursor += paint.measureText(text, start, end)
            start = end
        }
    }

    private fun findItemAt(x: Float, y: Float): Item? {
        for (index in items.indices.reversed()) {
            val item = items[index]
            if (x >= item.x && x <= item.x + item.width &&
                y >= item.top && y <= item.top + item.height
            ) {
                return item
            }
        }
        return null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!config.clickable) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = findItemAt(event.x, event.y)
                if (hit == null) {
                    pressedItem?.pressed = false
                    pressedItem = null
                    return false
                }
                pressedItem?.pressed = false
                pressedItem = hit
                longPressFired = false
                hit.pressed = true
                handler.removeCallbacks(longPressAction)
                handler.postDelayed(longPressAction, 480L)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val hit = findItemAt(event.x, event.y)
                if (hit !== pressedItem) {
                    pressedItem?.pressed = false
                    pressedItem = null
                    handler.removeCallbacks(longPressAction)
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressAction)
                val hit = findItemAt(event.x, event.y)
                val target = pressedItem
                pressedItem?.pressed = false
                pressedItem = null
                if (!longPressFired && target != null && target === hit) {
                    removeItem(target)
                    performClick()
                    onDanmakuClick?.invoke(target.message)
                }
                longPressFired = false
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressAction)
                pressedItem?.pressed = false
                pressedItem = null
                longPressFired = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dt = if (lastFrameNs == 0L) 0f else (frameTimeNanos - lastFrameNs) / 1_000_000_000f
            lastFrameNs = frameTimeNanos
            step(dt.coerceIn(0f, 0.06f))
            invalidate()

            if (items.isEmpty() && waiting.isEmpty()) {
                running = false
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    private fun startLoop() {
        if (running || paused || !attached) return
        if (items.isEmpty() && waiting.isEmpty()) return
        running = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopLoop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    fun pauseRendering() {
        paused = true
        stopLoop()
    }

    fun resumeRendering() {
        paused = false
        startLoop()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        startLoop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // 窗口重新可见（解锁、切换任务）时补一次渲染，避免停在暂停态
        if (visibility == View.VISIBLE) ensureRendering()
    }

    override fun onDetachedFromWindow() {
        attached = false
        stopLoop()
        handler.removeCallbacks(longPressAction)
        onReadyChanged?.invoke(false)
        super.onDetachedFromWindow()
    }

    private companion object {
        /** 100% 速度下走完一屏的基准秒数（短消息与长消息共用同一速度）。 */
        const val BASE_PASS_SECONDS = 6.4f

        /** 单条消息最长通过时间；只有极端长文本才会超过这个时长并被适度加速。 */
        const val MAX_PASS_SECONDS = 28f

        /** 在屏弹幕上限，防止极端刷屏 / 长时间息屏导致列表无上限增长。 */
        const val MAX_ON_SCREEN = 80

        /** 等待上轨的队列上限。 */
        const val MAX_WAITING = 48

        /** 单次 drawText 的字符数，避免超长文本触发 GPU 纹理上限被截断。 */
        const val SEGMENT_CHARS = 24
    }
}
