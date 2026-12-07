package com.example.screenwatch

/**
 * 命中定位的峰值收集（纯 Kotlin，不依赖 OpenCV，便于在 JVM 单元测试里直接验证）。
 *
 * 为什么第一个点必须是 minMaxLoc 给出的全局最高点：
 * 1.8.43 起为了省遍历改成"隔点扫描"（步长 2），而 TM_CCOEFF_NORMED 的峰很尖 ——
 * 实验台实测：最高点外 1px 只剩峰值的 92%~97%。门槛是 0.97×峰值，
 * 所以只要最高点落在奇数行/列，扫描到的点就全部过不了门槛，列表为空：
 * 声音照响（分数没问题），框却拿不到位置。静止目标每帧落点相同，于是"永远不出现"。
 * 全局最高点 ≥ 0.97×峰值是必然的，先放进去就保证"峰值过了门槛 ⇒ 至少有一个位置"。
 * 其余同屏目标仍用隔点扫描找（它们只是"多圈几个"，漏一个像素无所谓）。
 */
internal object PeakScan {

    /**
     * @param buf 匹配结果（行优先，长度 ≥ cols×rows）
     * @param maxX 全局最高点的列（minMaxLoc.maxLoc.x）
     * @param maxY 全局最高点的行
     * @param cut 其余峰的门槛（通常是 0.97×峰值）
     * @param minDist 两个目标的最小间距（结果图坐标），用来抑制同一目标邻域里的一片高分
     * @return 每个元素是 [列, 行]（结果图坐标），第一个一定是全局最高点
     */
    fun collect(
        buf: FloatArray,
        cols: Int,
        rows: Int,
        maxX: Int,
        maxY: Int,
        cut: Float,
        minDist: Int,
        step: Int,
        maxTargets: Int
    ): List<IntArray> {
        val out = ArrayList<IntArray>(maxOf(1, maxTargets))
        if (cols <= 0 || rows <= 0 || maxTargets <= 0) return out
        out.add(intArrayOf(maxX.coerceIn(0, cols - 1), maxY.coerceIn(0, rows - 1)))
        if (out.size >= maxTargets) return out
        val s = step.coerceAtLeast(1)
        var row = 0
        while (row < rows) {
            val base = row * cols
            var col = 0
            while (col < cols) {
                if (buf[base + col] >= cut) {
                    val dup = out.any { p ->
                        kotlin.math.abs(p[0] - col) < minDist && kotlin.math.abs(p[1] - row) < minDist
                    }
                    if (!dup) {
                        out.add(intArrayOf(col, row))
                        if (out.size >= maxTargets) return out
                    }
                }
                col += s
            }
            row += s
        }
        return out
    }
}
