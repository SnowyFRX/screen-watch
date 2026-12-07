package com.example.screenwatch

import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.opencv.android.Utils
import org.opencv.core.Mat

object OcrMatcher {
    private const val TAG = "OcrMatcher"
    /** 最多圈多少行：同一屏里目标重复出现的行数通常是 1~3 */
    private const val MAX_BOXES = 6
    private val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    /** 诊断：最近一次 OCR 的端到端耗时（含等待 ML Kit 任务线程） */
    @Volatile var lastCostMs = 0L
        private set
    /**
     * 最近一次"完整命中目标串"时，**所有**包含它的行的位置（传入位图的坐标系）。
     *
     * 必须返回全部：聊天记录里目标串常常出现多次，只返回"第一个"的话，
     * 每帧 OCR 给出的第一个可能不同，框就会在那几行之间上下乱跳。
     */
    @Volatile var lastHitBoxes: List<android.graphics.Rect> = emptyList()
        private set

    /** 找出所有包含目标串的行（退而求其次找整块），按阅读顺序返回 */
    private fun findTargetBoxes(
        visionText: com.google.mlkit.vision.text.Text,
        target: String
    ): List<android.graphics.Rect> {
        val out = mutableListOf<android.graphics.Rect>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val t = line.text.replace(" ", "").replace("\n", "")
                if (t.contains(target, ignoreCase = true)) {
                    line.boundingBox?.let { out.add(it) }
                }
            }
        }
        if (out.isEmpty()) {
            for (block in visionText.textBlocks) {
                val t = block.text.replace(" ", "").replace("\n", "")
                if (t.contains(target, ignoreCase = true)) {
                    block.boundingBox?.let { out.add(it) }
                }
            }
        }
        return out.take(MAX_BOXES)
    }

    fun matchText(mat: Mat, targetText: String, callback: (Double) -> Unit) {
        if (mat.empty() || targetText.isBlank()) {
            Log.d(TAG, "跳过OCR: 图像为空或目标文字为空")
            lastHitBoxes = emptyList()
            callback(0.0)
            return
        }
        val startedAt = System.nanoTime()

        try {
            // 每次新建：曾为省分配改成共享位图，但那要求调用方绝对串行，
            // 而服务重启时新旧实例可能短暂并存 —— 这种共享状态不值得为几 MB 分配去换。
            val bitmap = Bitmap.createBitmap(mat.cols(), mat.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(mat, bitmap)
            val image = InputImage.fromBitmap(bitmap, 0)

            recognizer.process(image)
                // 一张位图约 7MB，识别结束立即回收，避免持续 GC 抖动
                .addOnCompleteListener { bitmap.recycle() }
                .addOnSuccessListener { visionText ->
                    // 源头改严：完整包含目标串才给满分；否则滑动窗口算重合率并平方重罚，
                    // 让分数两极分化，杜绝"凑齐几个字"的中间高分
                    val allText = visionText.text.replace(" ", "").replace("\n", "")
                    val target = targetText.replace(" ", "")
                    val score = if (allText.contains(target, ignoreCase = true)) {
                        1.0
                    } else if (target.isEmpty()) {
                        0.0
                    } else {
                        var bestRatio = 0.0
                        val tLen = target.length
                        // 窗口长度取目标长度±1，容忍 OCR 漏字/多字。
                        // 但下限必须是 2：否则两个字的目标会退化成 win=1，
                        // 变成“任意一个字出现在屏幕任何位置即满分”，短目标会疯狂误报。
                        val minWin = if (tLen <= 1) 1 else maxOf(2, tLen - 1)
                        for (win in minWin..(tLen + 1)) {
                            var i = 0
                            while (i + win <= allText.length) {
                                var matched = 0
                                for (j in 0 until win) {
                                    val c = allText[i + j]
                                    if (target.indexOf(c, ignoreCase = true) >= 0) matched++
                                }
                                val ratio = matched.toDouble() / win
                                if (ratio > bestRatio) bestRatio = ratio
                                if (bestRatio >= 0.999) break
                                i++
                            }
                            if (bestRatio >= 0.999) break
                        }
                        // 平方重罚：0.9 → 0.405，0.8 → 0.32，只有近乎完整命中才有高分
                        bestRatio * bestRatio
                    }
                    // 命中位置（只在完整包含目标串时给）：纯文字模式也能把命中处圈出来。
                    // 返回全部匹配的行，避免框在"每帧的第一个"之间上下乱跳。
                    lastHitBoxes = if (target.isNotEmpty() && allText.contains(target, ignoreCase = true)) {
                        findTargetBoxes(visionText, target)
                    } else emptyList()
                    Log.d(TAG, "OCR识别结果: [$allText], 目标: [$targetText], 得分: $score, 位置: ${lastHitBoxes.size} 处")
                    lastCostMs = (System.nanoTime() - startedAt) / 1_000_000
                    callback(score)
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "OCR 失败", e)
                    lastHitBoxes = emptyList()
                    lastCostMs = (System.nanoTime() - startedAt) / 1_000_000
                    callback(0.0)
                }
        } catch (e: Exception) {
            Log.e(TAG, "Bitmap 转换失败", e)
            lastHitBoxes = emptyList()
            lastCostMs = (System.nanoTime() - startedAt) / 1_000_000
            callback(0.0)
        }
    }
}