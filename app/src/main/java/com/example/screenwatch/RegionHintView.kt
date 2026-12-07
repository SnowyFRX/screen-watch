package com.example.screenwatch

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * 屏幕上的小提示框（窗口大小 = 要标注的范围）。
 *
 * 几个关键点：
 *   - [cornersOnly]：只画四个角标。覆盖层会被录屏采集进画面，整圈边框压在目标上
 *     会干扰后续匹配（框盖住目标 → 掉分 → 框消失 → 又匹配上）。
 *   - 支持**多个目标**：同屏有多个相同目标时把它们都圈出来，而不是只圈分数最高的那个。
 *   - 单个目标带插值动画（位置每秒才更新几次，直接跳会一顿一顿）；
 *     多目标直接落位 —— 那种情况通常静止，逐矩形插值既复杂又没必要。
 *   - 标签画在框**外**上方：画在框内会盖住识别区域，画在窗口外会被裁掉。
 */
@SuppressLint("ViewConstructor")
class RegionHintView(context: Context) : View(context) {

    /** 描边颜色（识别范围用蓝） */
    var accentColor: Int = 0xFF3B82F6.toInt()
        set(value) {
            field = value
            strokePaint.color = value
            invalidate()
        }

    /** 标签（为空则不画），画在第一个框的上方 */
    var label: String = ""
        set(value) {
            field = value
            invalidate()
        }

    /** true：只画四个角标（命中框）；false：画整圈虚线（识别范围） */
    var cornersOnly: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /**
     * 每个命中框的右上角都画一个红色感叹号（尺寸随框自适应）。
     *
     * 早先只画在第一个框上（`isFirst`），结果同屏多目标时看起来像"只有那个框算命中"，
     * 其余框的主次被压了一头。命中状态本来就该一视同仁，所以改成每个框都画。
     */
    var warningBadge: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val gap = 14f * density
    private val cornerLen = 14f * density
    private val thin = 1.6f * density
    private val thick = 3.2f * density

    /**
     * 每画完一次回调一次（诊断用）：窗口建了、alpha 也是 1，却从来没画过 ——
     * 那就是覆盖层窗口本身的问题，而不是坐标或逻辑，排查方向完全不同。
     */
    var onDrawn: (() -> Unit)? = null

    /** 当前渲染的所有目标矩形（本视图坐标） */
    private val renderRects = mutableListOf<RectF>()
    private var animator: ValueAnimator? = null

    private val dash = DashPathEffect(floatArrayOf(14f, 10f), 0f)

    private val strokePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = ACCENT
        isAntiAlias = true
        pathEffect = dash
    }
    private val cornerOuterPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = thick * 1.5f
        color = 0x66000000
        isAntiAlias = true
        strokeCap = Paint.Cap.ROUND
    }
    private val cornerInnerPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = thin
        color = 0xF2FFFFFF.toInt()
        isAntiAlias = true
        strokeCap = Paint.Cap.ROUND
    }
    private val labelBgPaint = Paint().apply {
        color = 0xCC1D4ED8.toInt()
        isAntiAlias = true
    }
    private val labelPaint = Paint().apply {
        color = Color.WHITE
        textSize = 11f * density
        isAntiAlias = true
    }
    private val badgeCirclePaint = Paint().apply {
        style = Paint.Style.FILL
        color = 0xFFE53935.toInt()
        isAntiAlias = true
    }
    private val badgeMarkPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.WHITE
        isAntiAlias = true
    }

    /**
     * 保证可见。
     *
     * 这是一个真实踩过的坑：淡出动画把 alpha 打到 0 后，若"移除"那一步被新的更新打断，
     * View 会留在 alpha=0 的状态；而后续更新走的是"窗口没变、只更新内容"的分支，
     * 那条路径从不恢复 alpha —— 结果就是 View 存在、窗口正常、却什么都不显示。
     * 所以每个更新入口都必须先把它拉回可见。
     */
    private fun ensureVisible() {
        if (alpha < 1f) animate().alpha(1f).setDuration(120).start()
    }

    /**
     * 统一入口：设置当前要标注的全部目标。
     *
     * 多个框**一起**平滑过渡 —— 逐框就近配对，每个框从自己上一帧的位置滑向新位置。
     * 早先多框是直接落位、只有单框才插值，那正是"多框不跟手"的来源：
     * 同屏两个目标时位置每秒更新几次，每次都是硬跳。
     *
     * @param fromOverride 显式起点。窗口被重建时坐标系整体平移了，必须用旧窗口里的
     *                     位置当起点，否则框会从错误的地方飞过来。
     * @param animate false = 直接落位（目标首次出现时用）
     */
    fun setTargets(
        targets: List<RectF>,
        fromOverride: List<RectF>? = null,
        animate: Boolean = true
    ) {
        ensureVisible()
        val to = targets.map { RectF(it) }
        if (to.isEmpty()) {
            animator?.cancel()
            renderRects.clear()
            invalidate()
            return
        }

        val from = when {
            fromOverride != null && fromOverride.size == to.size -> fromOverride.map { RectF(it) }
            renderRects.size == to.size -> renderRects.map { RectF(it) }
            else -> null
        }
        if (!animate || from == null) {
            animator?.cancel()
            renderRects.clear()
            renderRects.addAll(to)
            invalidate()
            return
        }

        // 就近配对：每个目标认领一个尚未被占用的旧框，从它滑过去。
        // 配不上的（新出现的目标）就地出现，不从别的框那儿飞过来 —— 那会看着像错位。
        val used = BooleanArray(from.size)
        val starts = ArrayList<RectF>(to.size)
        for (t in to) {
            var bestIdx = -1
            var bestDist = Float.MAX_VALUE
            for (i in from.indices) {
                if (used[i]) continue
                val d = dist2(from[i], t)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            if (bestIdx >= 0) {
                used[bestIdx] = true
                starts.add(from[bestIdx])
            } else {
                starts.add(RectF(t))
            }
        }

        animator?.cancel()
        // 必须存独立副本：下面每帧会就地改写 renderRects，直接引用 starts 会把起点也改掉
        renderRects.clear()
        starts.forEach { renderRects.add(RectF(it)) }
        val duration = starts.indices.maxOf { followDuration(starts[it], to[it]) }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val f = a.animatedFraction
                for (i in renderRects.indices) {
                    val s = starts[i]
                    val t = to[i]
                    renderRects[i].set(
                        s.left + (t.left - s.left) * f,
                        s.top + (t.top - s.top) * f,
                        s.right + (t.right - s.right) * f,
                        s.bottom + (t.bottom - s.bottom) * f
                    )
                }
                invalidate()
            }
            start()
        }
    }

    /** 两个矩形中心的距离平方（只用来比较远近，不必开方） */
    private fun dist2(a: RectF, b: RectF): Float {
        val dx = a.centerX() - b.centerX()
        val dy = a.centerY() - b.centerY()
        return dx * dx + dy * dy
    }

    /**
     * 距离越远过渡稍长，但整体压得极短 —— 这是"跟手"的关键。
     *
     * 数值直接对齐参考工程 2.0.1/2.0.2。那边的注释记着这个坑：
     * 原来是 45~160ms、位移权重 3f，大位移要 160ms 才到位，而两帧之间就有 250ms，
     * 观感就是"框慢半拍追不上"。压到 20~70ms 之后小位移几乎瞬时贴上。
     *
     * 合并时这里一度写成 40~120ms（比 2.0.1 慢一倍），用户反馈"还不如 2.0.1 跟手"，
     * 所以不要凭感觉调大这两个数。
     */
    private fun followDuration(from: RectF, to: RectF): Long {
        val dist = maxOf(
            kotlin.math.abs(to.left - from.left),
            kotlin.math.abs(to.top - from.top)
        )
        return (20f + dist / density * 1.6f).toInt().coerceIn(20, 70).toLong()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (renderRects.isEmpty()) {
            // 没有明确目标时（例如范围框）按整个窗口绘制
            drawOne(canvas, RectF(0f, 0f, width.toFloat(), height.toFloat()), isFirst = true)
        } else {
            renderRects.forEachIndexed { i, r -> drawOne(canvas, r, isFirst = i == 0) }
        }
        onDrawn?.invoke()
    }

    private fun drawOne(canvas: Canvas, base: RectF, isFirst: Boolean) {
        if (base.width() <= 0f || base.height() <= 0f) return
        // 角标往外留一圈（不压目标边缘）；范围框不外扩 —— 它表示真实边界，外扩会误导
        val r = RectF(base)
        if (cornersOnly) r.inset(-gap, -gap)

        if (cornersOnly) {
            val len = minOf(cornerLen, r.width() / 3f, r.height() / 3f)
            drawCorners(canvas, r, len, cornerOuterPaint)
            drawCorners(canvas, r, len, cornerInnerPaint)
        } else {
            canvas.drawRect(r, strokePaint)
        }

        if (isFirst && label.isNotEmpty()) {
            val tw = labelPaint.measureText(label)
            val th = labelPaint.textSize + 8f * density
            val top = (r.top - th - 4f * density).coerceAtLeast(1f)
            canvas.drawRoundRect(
                r.left, top, r.left + tw + 14f * density, top + th,
                6f * density, 6f * density, labelBgPaint
            )
            canvas.drawText(label, r.left + 7f * density, top + th - 6f * density, labelPaint)
        }

        if (warningBadge) {
            // 尺寸随框自适应：微信列表头像在屏幕侧只有一百多像素宽，用固定 9.5dp 的徽章
            // 会显得糊在目标上；而且覆盖层会被录屏采集进画面，徽章太大会啃掉目标的匹配分数。
            val radius = minOf(9.5f * density, minOf(base.width(), base.height()) * 0.12f)
                .coerceAtLeast(4f * density)
            val cx = (r.right + radius * 0.7f).coerceIn(radius + 2f, width - radius - 2f)
            val cy = (r.top - radius * 0.7f).coerceIn(radius + 2f, height - radius - 2f)
            canvas.drawCircle(cx, cy, radius, badgeCirclePaint)
            canvas.drawRoundRect(
                cx - 1.4f * density, cy - radius * 0.52f,
                cx + 1.4f * density, cy + radius * 0.12f,
                1.4f * density, 1.4f * density, badgeMarkPaint
            )
            canvas.drawCircle(cx, cy + radius * 0.45f, 1.5f * density, badgeMarkPaint)
        }
    }

    private fun drawCorners(canvas: Canvas, r: RectF, len: Float, paint: Paint) {
        canvas.drawLine(r.left, r.top, r.left + len, r.top, paint)
        canvas.drawLine(r.left, r.top, r.left, r.top + len, paint)
        canvas.drawLine(r.right, r.top, r.right - len, r.top, paint)
        canvas.drawLine(r.right, r.top, r.right, r.top + len, paint)
        canvas.drawLine(r.left, r.bottom, r.left + len, r.bottom, paint)
        canvas.drawLine(r.left, r.bottom, r.left, r.bottom - len, paint)
        canvas.drawLine(r.right, r.bottom, r.right - len, r.bottom, paint)
        canvas.drawLine(r.right, r.bottom, r.right, r.bottom - len, paint)
    }

    companion object {
        private const val ACCENT = 0xFF3B82F6.toInt()
    }
}
