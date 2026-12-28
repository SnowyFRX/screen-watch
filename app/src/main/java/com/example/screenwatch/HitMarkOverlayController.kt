package com.example.screenwatch

import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.Toast

/**
 * 识别区域框选层、范围提示蓝框与命中四角标覆盖层控制器。
 * 统一管理覆盖层窗口生命周期与命中框分层诊断统计。
 */
internal class HitMarkOverlayController(
    private val context: Context,
    private val mainHandler: Handler,
    private val windowManagerProvider: () -> WindowManager?,
    private val realScreenSizeProvider: () -> Point,
    private val captureSizeProvider: () -> Pair<Int, Int>,
    private val currentRegionRectProvider: (Int, Int) -> Rect?,
    private val isHitMarkerEnabled: () -> Boolean,
    private val onRegionUpdated: () -> Unit,
    private val onBeforeRegionPick: () -> Unit
) {
    internal data class WindowBounds(val x: Int, val y: Int, val width: Int, val height: Int) {
        val isVisible: Boolean get() = width > 2 && height > 2
    }

    internal data class TargetBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

    companion object {
        /**
         * 计算包裹所有目标矩形的覆盖层窗口边界（带留白并裁剪到屏幕内）。
         * 纯计算方法，便于在 JVM 单元测试中直接验证边界与裁剪行为。
         */
        internal fun computeHitWindow(
            targets: List<TargetBox>,
            padPx: Int,
            screenW: Int,
            screenH: Int
        ): WindowBounds? {
            if (targets.isEmpty() || screenW <= 0 || screenH <= 0) return null
            var l = Float.MAX_VALUE
            var t = Float.MAX_VALUE
            var rr = -Float.MAX_VALUE
            var bb = -Float.MAX_VALUE
            for (box in targets) {
                l = minOf(l, box.left)
                t = minOf(t, box.top)
                rr = maxOf(rr, box.right)
                bb = maxOf(bb, box.bottom)
            }
            var winX = (l - padPx).toInt()
            var winY = (t - padPx).toInt()
            var winW = ((rr - l) + padPx * 2).toInt()
            var winH = ((bb - t) + padPx * 2).toInt()
            if (winX < 0) {
                winW += winX
                winX = 0
            }
            if (winY < 0) {
                winH += winY
                winY = 0
            }
            if (winX + winW > screenW) winW = screenW - winX
            if (winY + winH > screenH) winH = screenH - winY
            if (winW < 1) winW = 1
            if (winH < 1) winH = 1
            return WindowBounds(winX, winY, winW, winH)
        }
    }

    private var regionPickerView: RegionPickerView? = null
    private var regionHintView: RegionHintView? = null
    private var hitMarkView: RegionHintView? = null
    private var hitMarkWinRect: Rect? = null
    private var lastTargetScreens: List<RectF>? = null

    @Volatile
    var hitMarkNote: String = "尚未触发"
        private set

    var markShownCount: Int = 0
        private set
    var markAddCount: Int = 0
        private set
    var markLastShownAt: Long = 0L
        private set
    var markLastWin: Rect? = null
        private set

    @Volatile
    var markDrawCount: Int = 0
        private set

    @Volatile
    var markLastDrawAt: Long = 0L
        private set

    private fun noteMarkShown(win: Rect) {
        markShownCount++
        markLastShownAt = SystemClock.elapsedRealtime()
        markLastWin = Rect(win)
    }

    /** 现场框选：直接在当前界面上拖框设定识别区域 */
    fun startRegionPick() {
        removeRegionPicker()
        onBeforeRegionPick()
        Toast.makeText(context, "拖动框出要识别的范围；点一下空白处取消", Toast.LENGTH_LONG).show()
        val view = RegionPickerView(context)
        view.onPicked = { r ->
            val vw = view.width.toFloat().coerceAtLeast(1f)
            val vh = view.height.toFloat().coerceAtLeast(1f)
            context.getSharedPreferences("recognition_prefs", Context.MODE_PRIVATE).edit()
                .putBoolean("roi_enabled", true)
                .putFloat("roi_l", r.left / vw)
                .putFloat("roi_t", r.top / vh)
                .putFloat("roi_r", r.right / vw)
                .putFloat("roi_b", r.bottom / vh)
                .apply()
            removeRegionPicker()
            onRegionUpdated()
        }
        view.onCancelled = { removeRegionPicker() }
        view.onRestoreFullscreen = {
            context.getSharedPreferences("recognition_prefs", Context.MODE_PRIVATE).edit()
                .putBoolean("roi_enabled", false).apply()
            removeRegionPicker()
            onRegionUpdated()
            Toast.makeText(context, "已恢复全屏识别", Toast.LENGTH_SHORT).show()
        }
        try {
            windowManagerProvider()?.addView(view, OverlayUiKit.overlayParams())
            regionPickerView = view
            view.post {
                Log.d("ScreenWatch", "框选层已就绪 ${view.width}x${view.height}")
            }
        } catch (e: Exception) {
            Log.e("ScreenWatch", "现场框选失败", e)
            Toast.makeText(context, "无法显示框选层，请确认悬浮窗权限", Toast.LENGTH_SHORT).show()
        }
    }

    fun removeRegionPicker() {
        val v = regionPickerView ?: return
        regionPickerView = null
        try { windowManagerProvider()?.removeView(v) } catch (_: Exception) {}
    }

    /** 用虚线把识别范围显示出来（durationMs <= 0 表示常驻，直到手动隐藏） */
    fun showRegionHint(durationMs: Long) {
        mainHandler.post {
            removeRegionHint()
            val (rawW, rawH) = captureSizeProvider()
            val capW = if (rawW > 0) rawW else 1
            val capH = if (rawH > 0) rawH else 1
            val region = currentRegionRectProvider(capW, capH) ?: return@post
            val scr = realScreenSizeProvider()
            val sx = scr.x.toFloat() / capW
            val sy = scr.y.toFloat() / capH
            val v = RegionHintView(context).apply {
                label = "识别范围"
                cornersOnly = false
            }
            try {
                windowManagerProvider()?.addView(
                    v,
                    OverlayUiKit.boxParams(
                        (region.left * sx).toInt(), (region.top * sy).toInt(),
                        (region.width() * sx).toInt(), (region.height() * sy).toInt()
                    )
                )
                regionHintView = v
                v.alpha = 0f
                v.animate().alpha(1f).setDuration(180).start()
                if (durationMs > 0) mainHandler.postDelayed({ hideRegionHintAnimated() }, durationMs)
            } catch (e: Exception) {
                Log.e("ScreenWatch", "显示识别范围提示失败", e)
            }
        }
    }

    private fun hideRegionHintAnimated() {
        val v = regionHintView ?: return
        v.animate().alpha(0f).setDuration(320).withEndAction { removeRegionHint() }.start()
    }

    fun removeRegionHint() {
        val v = regionHintView ?: return
        regionHintView = null
        try { windowManagerProvider()?.removeView(v) } catch (_: Exception) {}
    }

    /** 将匹配器报出的命中坐标换算为屏幕坐标并用四角标圈出 */
    fun updateHitMark(rects: List<Rect>?) {
        mainHandler.post {
            if (!isHitMarkerEnabled()) {
                hitMarkNote = "已关闭（⋯ → 命中圈选 可开启）"
                removeHitMark()
                return@post
            }
            if (rects.isNullOrEmpty()) {
                hitMarkNote = "无位置：本轮未判定命中，或当前模式给不出位置（看上面「命中定位」）"
                hitMarkView?.let { v ->
                    if (v.alpha > 0f) {
                        v.animate().alpha(0f).setDuration(150).withEndAction { removeHitMark() }.start()
                    }
                }
                return@post
            }
            val (rawW, rawH) = captureSizeProvider()
            val capW = if (rawW > 0) rawW else 1
            val capH = if (rawH > 0) rawH else 1
            val region = currentRegionRectProvider(capW, capH)
            val scr = realScreenSizeProvider()
            val sx = scr.x.toFloat() / capW
            val sy = scr.y.toFloat() / capH
            val offX = (region?.left ?: 0).toFloat()
            val offY = (region?.top ?: 0).toFloat()
            val screens = rects.map { r ->
                RectF(
                    (r.left + offX) * sx, (r.top + offY) * sy,
                    (r.right + offX) * sx, (r.bottom + offY) * sy
                )
            }
            val density = context.resources.displayMetrics.density
            val pad = if (screens.size == 1) (150 * density).toInt() else (90 * density).toInt()
            val targetBoxes = screens.map { TargetBox(it.left, it.top, it.right, it.bottom) }
            val bounds = computeHitWindow(targetBoxes, pad, scr.x, scr.y) ?: return@post
            if (!bounds.isVisible) {
                val minL = screens.minOf { it.left }.toInt()
                val minT = screens.minOf { it.top }.toInt()
                hitMarkNote = "窗口落在屏幕外：目标坐标 $minL,$minT（采集 ${capW}×${capH}）"
                return@post
            }
            val winX = bounds.x
            val winY = bounds.y
            val winW = bounds.width
            val winH = bounds.height
            hitMarkNote = "已显示（窗口 ${winW}×${winH}，alpha ${hitMarkView?.alpha}）"

            val v = hitMarkView
            val win = hitMarkWinRect
            val allInside = win != null && screens.all {
                win.contains(it.left.toInt(), it.top.toInt(), it.right.toInt(), it.bottom.toInt())
            }
            if (v != null && allInside) {
                v.setTargets(screens.map { s ->
                    RectF(
                        s.left - win!!.left, s.top - win.top,
                        s.right - win.left, s.bottom - win.top
                    )
                })
                lastTargetScreens = screens.map { RectF(it) }
                hitMarkNote = "已显示（窗口 ${win!!.width()}×${win.height()}，alpha ${v.alpha}）"
                noteMarkShown(win)
                return@post
            }

            val toInView = screens.map { s ->
                RectF(s.left - winX, s.top - winY, s.right - winX, s.bottom - winY)
            }
            val prev = lastTargetScreens
            val fromInView = if (prev != null && prev.size == toInView.size) {
                prev.map { p ->
                    RectF(p.left - winX, p.top - winY, p.right - winX, p.bottom - winY)
                }
            } else null
            lastTargetScreens = screens.map { RectF(it) }
            if (v == null) {
                val nv = RegionHintView(context).apply {
                    cornersOnly = true
                    warningBadge = true
                    onDrawn = {
                        markDrawCount++
                        markLastDrawAt = SystemClock.elapsedRealtime()
                    }
                }
                try {
                    windowManagerProvider()?.addView(nv, OverlayUiKit.boxParams(winX, winY, winW, winH))
                    hitMarkView = nv
                    nv.alpha = 1f
                    hitMarkWinRect = Rect(winX, winY, winX + winW, winY + winH)
                    nv.setTargets(toInView, animate = false)
                    hitMarkNote = "已显示（窗口 ${winW}×${winH}，alpha ${nv.alpha}）"
                    markAddCount++
                    noteMarkShown(hitMarkWinRect!!)
                } catch (e: Exception) {
                    hitMarkNote = "显示失败：${e.message}"
                    Log.e("ScreenWatch", "显示命中框失败", e)
                }
            } else {
                try {
                    windowManagerProvider()?.updateViewLayout(v, OverlayUiKit.boxParams(winX, winY, winW, winH))
                    hitMarkWinRect = Rect(winX, winY, winX + winW, winY + winH)
                    v.setTargets(toInView, fromOverride = fromInView)
                    noteMarkShown(hitMarkWinRect!!)
                } catch (e: Exception) {
                    hitMarkNote = "移动失败：${e.message}"
                    Log.e("ScreenWatch", "移动命中框失败", e)
                    removeHitMark()
                }
            }
        }
    }

    fun removeHitMark() {
        hitMarkWinRect = null
        lastTargetScreens = null
        val v = hitMarkView ?: return
        hitMarkView = null
        try { windowManagerProvider()?.removeView(v) } catch (_: Exception) {}
    }

    fun removeAll() {
        removeRegionPicker()
        removeRegionHint()
        removeHitMark()
    }
}
