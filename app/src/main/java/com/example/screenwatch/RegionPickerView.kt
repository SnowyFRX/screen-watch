package com.example.screenwatch

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * 框选识别区域的覆盖层。
 *
 * 遮罩用半透明黑：用户能一边看着真实界面一边框位置，所见即所得。
 * 交互只有两步：**拖出一个框 = 确定**；**点一下不动 = 取消**（不需要额外按钮，也不抢焦点）。
 *
 * 遮罩用"四块矩形围绕"的画法而不是 PorterDuff.CLEAR，后者在硬件加速层上不可靠。
 */
@SuppressLint("ViewConstructor")
class RegionPickerView(context: Context) : View(context) {

    /** 用户框好后回调（坐标为视图内像素） */
    var onPicked: ((RectF) -> Unit)? = null
    /** 点一下没拖出有效框 = 取消 */
    var onCancelled: (() -> Unit)? = null
    /** 点「恢复全屏」= 清除已有限定，回到全屏识别 */
    var onRestoreFullscreen: (() -> Unit)? = null

    private var rect: RectF? = null
    private var startX = 0f
    private var startY = 0f
    private var dragging = false
    private val minSize = 60f

    private val maskPaint = Paint().apply { color = 0x77000000.toInt() }
    private val framePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = ACCENT
        isAntiAlias = true
    }
    private val cornerPaint = Paint().apply {
        style = Paint.Style.FILL
        color = ACCENT
        isAntiAlias = true
    }
    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 30f
        isAntiAlias = true
    }
    private val subTextPaint = Paint().apply {
        color = 0xEEFFFFFF.toInt()
        textSize = 24f
        isAntiAlias = true
    }
    private val hintBgPaint = Paint().apply {
        color = 0xB3000000.toInt()
        isAntiAlias = true
    }
    private val cancelBgPaint = Paint().apply {
        color = 0xE6FFFFFF.toInt()
        isAntiAlias = true
    }
    private val cancelTextPaint = Paint().apply {
        color = 0xFF333333.toInt()
        textSize = 28f
        isAntiAlias = true
    }

    /** 「取消」按钮的位置（右上角），在 onSizeChanged 里算好 */
    private val cancelRect = RectF()
    /** 「恢复全屏」按钮的位置（取消左边） */
    private val restoreRect = RectF()
    private var lastTouchAt = 0L
    /** 长时间没操作自动取消，避免用户不知道如何退出、屏幕一直被遮罩挡住 */
    private val autoCancel = Runnable { onCancelled?.invoke() }

    init {
        // 全屏半透明遮罩在低端设备上容易掉帧，交给硬件层合成
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val bh = 66f
        val cancelW = 132f
        val restoreW = 200f
        cancelRect.set(w - cancelW - 28f, 40f, w - 28f, 40f + bh)
        restoreRect.set(w - cancelW - restoreW - 44f, 40f, w - cancelW - 44f, 40f + bh)
    }

    private fun scheduleAutoCancel() {
        lastTouchAt = System.currentTimeMillis()
        removeCallbacks(autoCancel)
        postDelayed(autoCancel, AUTO_CANCEL_MS)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scheduleAutoCancel()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(autoCancel)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()

        // 顶部提示：带底色，醒目且不挡操作
        val tips = arrayOf("拖动框出要识别的范围", "点空白处取消，或点右上角「取消」")
        val tipW = tips.maxOf { textPaint.measureText(it) }.coerceAtLeast(subTextPaint.measureText(tips[1])) + 48f
        canvas.drawRoundRect(24f, 96f, 24f + tipW, 96f + 108f, 16f, 16f, hintBgPaint)
        canvas.drawText(tips[0], 48f, 96f + 46f, textPaint)
        canvas.drawText(tips[1], 48f, 96f + 88f, subTextPaint)

        val r = rect
        if (r == null || r.width() < 1f || r.height() < 1f) {
            canvas.drawRect(0f, 0f, w, h, maskPaint)
        } else {
            // 四块遮罩围出中间透明区
            canvas.drawRect(0f, 0f, w, r.top, maskPaint)
            canvas.drawRect(0f, r.bottom, w, h, maskPaint)
            canvas.drawRect(0f, r.top, r.left, r.bottom, maskPaint)
            canvas.drawRect(r.right, r.top, w, r.bottom, maskPaint)

            canvas.drawRect(r, framePaint)
            val s = 7f
            canvas.drawCircle(r.left, r.top, s, cornerPaint)
            canvas.drawCircle(r.right, r.top, s, cornerPaint)
            canvas.drawCircle(r.left, r.bottom, s, cornerPaint)
            canvas.drawCircle(r.right, r.bottom, s, cornerPaint)
        }

        // 右上角两个按钮：有明确的退出方式，也能一键恢复全屏
        canvas.drawRoundRect(cancelRect, 33f, 33f, cancelBgPaint)
        drawCentered(canvas, "取消", cancelRect)
        canvas.drawRoundRect(restoreRect, 33f, 33f, cancelBgPaint)
        drawCentered(canvas, "恢复全屏", restoreRect)
    }

    private fun drawCentered(canvas: Canvas, text: String, box: RectF) {
        val tw = cancelTextPaint.measureText(text)
        canvas.drawText(
            text,
            box.centerX() - tw / 2f,
            box.centerY() + cancelTextPaint.textSize / 3f,
            cancelTextPaint
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scheduleAutoCancel()
                // 点在按钮上就直接处理
                if (cancelRect.contains(event.x, event.y)) {
                    onCancelled?.invoke()
                    return true
                }
                if (restoreRect.contains(event.x, event.y)) {
                    onRestoreFullscreen?.invoke()
                    return true
                }
                startX = event.x
                startY = event.y
                dragging = true
                rect = null
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    rect = RectF(
                        min(startX, event.x), min(startY, event.y),
                        max(startX, event.x), max(startY, event.y)
                    )
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                val r = rect
                if (event.actionMasked == MotionEvent.ACTION_UP && r != null &&
                    r.width() >= minSize && r.height() >= minSize
                ) {
                    onPicked?.invoke(r)
                } else {
                    onCancelled?.invoke()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        private const val ACCENT = 0xFF2F6BED.toInt()
        /** 无操作这么久就自动取消，避免用户不知道怎么退出 */
        private const val AUTO_CANCEL_MS = 12_000L
    }
}
