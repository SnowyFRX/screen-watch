package com.example.screenwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 连击确认闸门：确认后不能再逐帧交替（1.8.50 及以前的行为） */
class HitGateTest {

    private fun run(gate: HitGate, scores: List<Double>, threshold: Double = 0.78, required: Int = 2) =
        scores.map { gate.offer(it, threshold, required) }

    @Test
    fun weakButSteadyTarget_staysHitAfterConfirmation() {
        // 0.82：过了阈值，但不到强命中（阈值+0.12），每帧都需要连击
        val r = run(HitGate(), List(8) { 0.82 })
        assertEquals(listOf(false, true, true, true, true, true, true, true), r)
    }

    @Test
    fun legacyBehaviourWouldAlternate() {
        // 旧逻辑的等价实现：凑够即清零 —— 留着做对照，证明这个测试抓得住原问题
        var streak = 0
        val legacy = List(6) { if (++streak >= 2) { streak = 0; true } else false }
        assertEquals(listOf(false, true, false, true, false, true), legacy)
    }

    @Test
    fun dropBelowThreshold_requiresConfirmationAgain() {
        val r = run(HitGate(), listOf(0.82, 0.82, 0.60, 0.82, 0.82, 0.82))
        assertEquals(listOf(false, true, false, false, true, true), r)
    }

    @Test
    fun strongHit_isImmediate_andConfirmingFlagTracksPendingStreak() {
        val g = HitGate()
        assertTrue(g.offer(0.97, 0.78, 1))
        assertFalse(g.isConfirming)
        g.reset()
        assertFalse(g.offer(0.80, 0.78, 3))
        assertTrue("差帧确认期间快速通道必须真跑", g.isConfirming)
        assertFalse(g.offer(0.80, 0.78, 3))
        assertTrue(g.offer(0.80, 0.78, 3))
        assertFalse(g.isConfirming)
    }

    @Test
    fun reset_clearsConfirmation() {
        val g = HitGate()
        run(g, listOf(0.82, 0.82))
        assertTrue(g.confirmed)
        g.reset()
        assertFalse("暂停恢复后不能沿用旧的确认", g.offer(0.82, 0.78, 2))
    }
}
