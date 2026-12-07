package com.example.screenwatch

/**
 * 连击确认闸门（纯 Kotlin，便于在 JVM 单元测试里直接验证）。
 *
 * 规则：分数连续 required 帧 ≥ 阈值才算"目标出现"；**确认之后**只要分数还在阈值以上，
 * 每帧都算命中；掉到阈值以下才重新要求连击。
 *
 * 1.8.50 及以前的写法是"凑够连击就清零"：分数落在 阈值 ~ 阈值+0.12（非强命中）时，
 * 确认后的下一帧又从 1 开始数，于是命中/未命中逐帧交替 ——
 * 声音靠 2.5 秒保鲜期没断，但"目标是否在屏幕上"的状态每帧翻转：
 * 快速通道不敢沿用、多模板每帧都算"刚出现"去抢提醒音、跟踪状态也跟着抖。
 */
internal class HitGate {
    // 会被 OCR 回调线程（ML Kit 任务线程）写、图像线程读
    @Volatile var streak = 0
        private set
    @Volatile var confirmed = false
        private set

    /** 喂一帧分数，返回本帧是否判定为命中 */
    fun offer(score: Double, threshold: Double, required: Int): Boolean {
        if (score < threshold) {
            streak = 0
            confirmed = false
            return false
        }
        if (confirmed) return true
        if (++streak >= required) {
            streak = 0
            confirmed = true
            return true
        }
        return false
    }

    /** 暂停/切换时清空：防止恢复后沿用旧的确认状态误报 */
    fun reset() {
        streak = 0
        confirmed = false
    }

    /** 是否有"已过阈值、还差几帧确认"的连击在等（这种帧不能被快速通道跳过） */
    val isConfirming: Boolean get() = streak > 0
}
