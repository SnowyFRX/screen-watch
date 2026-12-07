package com.example.screenwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 命中定位峰值收集的回归测试（纯 JVM，不需要真机）。
 *
 * 核心用例复现的是 1.8.43~1.8.49 "提醒音在响、命中框不出现"的根因：
 * 最高点落在奇数行/列 + 峰很尖（邻点 < 0.97×峰值）时，隔点扫描一个点都收不到。
 */
class PeakScanTest {

    /** 造一张结果图：在 (cx, cy) 放一个尖峰，邻点按 falloff 递减 */
    private fun sharpPeak(cols: Int, rows: Int, cx: Int, cy: Int, peak: Float, falloff: Float): FloatArray {
        val buf = FloatArray(cols * rows) { 0.2f }
        for (y in 0 until rows) for (x in 0 until cols) {
            val d = maxOf(kotlin.math.abs(x - cx), kotlin.math.abs(y - cy))
            if (d <= 3) buf[y * cols + x] = maxOf(buf[y * cols + x], peak * Math.pow(falloff.toDouble(), d.toDouble()).toFloat())
        }
        return buf
    }

    /** 1.8.43 的旧算法：只做隔点扫描 */
    private fun legacyStepScan(buf: FloatArray, cols: Int, rows: Int, cut: Float, step: Int): Int {
        var n = 0
        for (row in 0 until rows step step) for (col in 0 until cols step step) {
            if (buf[row * cols + col] >= cut) n++
        }
        return n
    }

    @Test
    fun oddPositionSharpPeak_legacyScanFindsNothing_newScanFindsMax() {
        val cols = 101; val rows = 77
        val cx = 41; val cy = 33                       // 奇数行、奇数列
        val peak = 0.90f
        val buf = sharpPeak(cols, rows, cx, cy, peak, falloff = 0.94f)   // 实验台测得的典型邻点比
        val cut = peak * 0.97f

        assertEquals("旧算法在这种落点下一个位置都拿不到（就是框不出现的原因）",
            0, legacyStepScan(buf, cols, rows, cut, 2))

        val peaks = PeakScan.collect(buf, cols, rows, cx, cy, cut, minDist = 20, step = 2, maxTargets = 4)
        assertEquals(1, peaks.size)
        assertEquals(cx, peaks[0][0])
        assertEquals(cy, peaks[0][1])
    }

    @Test
    fun everyParity_alwaysReturnsGlobalMaxFirst() {
        val cols = 64; val rows = 48
        for (cx in 20..23) for (cy in 20..23) {
            val buf = sharpPeak(cols, rows, cx, cy, 0.85f, falloff = 0.90f)
            val peaks = PeakScan.collect(buf, cols, rows, cx, cy, 0.85f * 0.97f, 20, 2, 4)
            assertTrue("($cx,$cy) 没有给出位置", peaks.isNotEmpty())
            assertEquals(cx, peaks[0][0]); assertEquals(cy, peaks[0][1])
        }
    }

    @Test
    fun secondTargetFarAway_isAlsoFound_neighboursAreDeduplicated() {
        val cols = 200; val rows = 120
        val buf = sharpPeak(cols, rows, 31, 41, 0.92f, falloff = 0.995f)   // 平缓峰：邻域一片高分
        val other = sharpPeak(cols, rows, 150, 80, 0.91f, falloff = 0.995f)
        for (i in buf.indices) buf[i] = maxOf(buf[i], other[i])
        val peaks = PeakScan.collect(buf, cols, rows, 31, 41, 0.92f * 0.97f, minDist = 20, step = 2, maxTargets = 4)
        assertEquals("同一目标邻域里的高分必须被去重，只剩两个目标", 2, peaks.size)
        assertEquals(31, peaks[0][0]); assertEquals(41, peaks[0][1])
        assertTrue(kotlin.math.abs(peaks[1][0] - 150) <= 3 && kotlin.math.abs(peaks[1][1] - 80) <= 3)
    }

    @Test
    fun capAndDegenerateInputs() {
        val cols = 300; val rows = 30
        val buf = FloatArray(cols * rows) { 0.9f }                         // 处处都是高分
        assertEquals(4, PeakScan.collect(buf, cols, rows, 0, 0, 0.8f, 20, 2, 4).size)
        assertEquals(1, PeakScan.collect(buf, cols, rows, 0, 0, 0.8f, 20, 2, 1).size)
        assertTrue(PeakScan.collect(FloatArray(0), 0, 0, 0, 0, 0.5f, 20, 2, 4).isEmpty())
        // 越界的最高点坐标被夹回结果图内，不会让调用方算出离谱的框
        val p = PeakScan.collect(buf, cols, rows, 999, -5, 0.95f, 20, 2, 4)
        assertEquals(cols - 1, p[0][0]); assertEquals(0, p[0][1])
    }
}
