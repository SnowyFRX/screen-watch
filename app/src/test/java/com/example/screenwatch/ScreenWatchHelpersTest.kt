package com.example.screenwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖从 ScreenCaptureService 抽离出的纯算法与边界计算逻辑。
 */
class ScreenWatchHelpersTest {

    @Test
    fun blendColorInterpolatesEndpointsAndMidpoint() {
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        assertEquals(black, OverlayUiKit.blendColor(black, white, 0f))
        assertEquals(white, OverlayUiKit.blendColor(black, white, 1f))
        assertEquals(0xFF7F7F7F.toInt(), OverlayUiKit.blendColor(black, white, 0.5f))
        // 越界比例会被安全夹紧
        assertEquals(black, OverlayUiKit.blendColor(black, white, -0.5f))
        assertEquals(white, OverlayUiKit.blendColor(black, white, 2.0f))
    }

    @Test
    fun formatAgoTextHandlesZeroAndElapsedTime() {
        assertEquals("从未", OverlayUiKit.formatAgoText(0L, 10_000L))
        assertEquals("0.0 秒前", OverlayUiKit.formatAgoText(5_000L, 5_000L))
        assertEquals("2.3 秒前", OverlayUiKit.formatAgoText(1_000L, 3_350L))
        assertEquals("0.0 秒前", OverlayUiKit.formatAgoText(9_000L, 5_000L))
    }

    @Test
    fun evidenceCropBoundsExpandAndClampInsideFrame() {
        // 靠左上角目标：外扩 60px 后应被夹紧在 0
        val topLeft = HitEvidenceRecorder.computeCropBounds(10, 15, 50, 55, 1080, 2400)
        assertNotNull(topLeft)
        assertEquals(0, topLeft!!.x0)
        assertEquals(0, topLeft.y0)
        assertEquals(110, topLeft.x1)
        assertEquals(115, topLeft.y1)

        // 靠右下角目标：不得超出帧宽高
        val bottomRight = HitEvidenceRecorder.computeCropBounds(1000, 2300, 1070, 2390, 1080, 2400)
        assertNotNull(bottomRight)
        assertEquals(1080, bottomRight!!.x1)
        assertEquals(2400, bottomRight.y1)
        assertTrue(bottomRight.width > 0 && bottomRight.height > 0)

        // 非法帧尺寸返回 null
        assertNull(HitEvidenceRecorder.computeCropBounds(0, 0, 10, 10, 0, 100))
    }

    @Test
    fun computeHitWindowUnionsTargetsAndClampsToScreen() {
        val multi = listOf(
            HitMarkOverlayController.TargetBox(100f, 200f, 200f, 300f),
            HitMarkOverlayController.TargetBox(400f, 500f, 500f, 600f)
        )
        val win = HitMarkOverlayController.computeHitWindow(multi, padPx = 50, screenW = 1080, screenH = 2400)
        assertNotNull(win)
        assertEquals(50, win!!.x)
        assertEquals(150, win.y)
        assertEquals(500, win.width)
        assertEquals(500, win.height)
        assertTrue(win.isVisible)

        // 目标紧贴边缘时，窗口自动裁剪到屏幕边界内
        val edge = listOf(HitMarkOverlayController.TargetBox(10f, 10f, 60f, 60f))
        val clamped = HitMarkOverlayController.computeHitWindow(edge, padPx = 150, screenW = 1080, screenH = 2400)
        assertNotNull(clamped)
        assertEquals(0, clamped!!.x)
        assertEquals(0, clamped.y)
        assertEquals(210, clamped.width)
        assertEquals(210, clamped.height)

        // 完全在屏幕外的目标应判为不可见
        val offScreen = listOf(HitMarkOverlayController.TargetBox(-500f, -500f, -400f, -400f))
        val off = HitMarkOverlayController.computeHitWindow(offScreen, padPx = 50, screenW = 1080, screenH = 2400)
        assertNotNull(off)
        assertFalse(off!!.isVisible)
    }
}
