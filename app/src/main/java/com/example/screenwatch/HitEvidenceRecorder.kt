package com.example.screenwatch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import org.opencv.android.Utils
import org.opencv.core.Mat
import java.util.concurrent.Executors

/**
 * 命中留证记录器：管理"目标出现 → 裁图落盘 → 目标消失补写时长"的完整生命周期。
 * 落盘与 JPEG 压缩跑在专用单线程上，避免阻塞图像识别线程。
 */
internal class HitEvidenceRecorder(private val context: Context) {

    internal data class CropBounds(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
        val width: Int get() = x1 - x0
        val height: Int get() = y1 - y0
    }

    companion object {
        /**
         * 计算命中小图裁剪框：在目标矩形周围外扩 60%（至少 60px）保留上下文，并裁剪到帧尺寸内。
         */
        internal fun computeCropBounds(
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            frameCols: Int,
            frameRows: Int
        ): CropBounds? {
            if (frameCols <= 0 || frameRows <= 0) return null
            val w = (right - left).coerceAtLeast(0)
            val h = (bottom - top).coerceAtLeast(0)
            val px = maxOf((w * 0.6).toInt(), 60)
            val py = maxOf((h * 0.6).toInt(), 60)
            val x0 = (left - px).coerceIn(0, frameCols - 1)
            val y0 = (top - py).coerceIn(0, frameRows - 1)
            val x1 = (right + px).coerceIn(x0 + 1, frameCols)
            val y1 = (bottom + py).coerceIn(y0 + 1, frameRows)
            return CropBounds(x0, y0, x1, y1)
        }
    }

    /** 本次"出现"的起始时刻（0 = 当前没有进行中的出现） */
    @Volatile
    var hitAppearAt: Long = 0L
        private set

    /** 进行中那条记录的 id（在留证线程上写入、读取） */
    @Volatile
    private var currentHitRecordId: Long = 0L

    private val executor = Executors.newSingleThreadExecutor()

    /** 标记一次新的出现；若当前尚无进行中的出现则返回 true */
    fun markAppeared(nowMs: Long): Boolean {
        if (hitAppearAt != 0L) return false
        hitAppearAt = nowMs
        return true
    }

    /**
     * 目标刚出现：记一条留证。[frame] 只在纯图像模式（同步回调、这一帧还没释放）时非空，
     * 从中裁出目标周围一小块；文字/混合模式结果是异步回来的，帧早已释放，只记文字。
     */
    fun record(score: Double, rects: List<Rect>, frame: Mat?, ruleLabel: String) {
        var thumb: Bitmap? = null
        if (frame != null && !frame.empty() && rects.isNotEmpty()) {
            try {
                val r = rects[0]
                val crop = computeCropBounds(r.left, r.top, r.right, r.bottom, frame.cols(), frame.rows())
                if (crop != null) {
                    val sub = frame.submat(org.opencv.core.Rect(crop.x0, crop.y0, crop.width, crop.height))
                    try {
                        val bmp = Bitmap.createBitmap(sub.cols(), sub.rows(), Bitmap.Config.ARGB_8888)
                        Utils.matToBitmap(sub, bmp)
                        thumb = bmp
                    } finally {
                        sub.release()
                    }
                }
            } catch (e: Exception) {
                Log.e("ScreenWatch", "裁剪命中小图失败", e)
            }
        }
        executor.execute {
            try {
                currentHitRecordId = HitLog.add(context, ruleLabel, score, thumb)
            } catch (e: Exception) {
                Log.e("ScreenWatch", "写入命中记录失败", e)
            } finally {
                thumb?.recycle()
            }
        }
    }

    /** 目标消失（或暂停/息屏/退出）：给进行中的那条记录补上持续时长 */
    fun close(lastHitAt: Long) {
        val appearedAt = hitAppearAt
        if (appearedAt == 0L) return
        hitAppearAt = 0L
        val duration = (lastHitAt - appearedAt).coerceAtLeast(0L)
        executor.execute {
            val id = currentHitRecordId
            currentHitRecordId = 0L
            if (id != 0L) {
                try {
                    HitLog.finish(context, id, duration)
                } catch (e: Exception) {
                    Log.e("ScreenWatch", "补写命中时长失败", e)
                }
            }
        }
    }

    /** 结束进行中记录并有序关闭落盘线程 */
    fun shutdown(lastHitAt: Long) {
        close(lastHitAt)
        executor.shutdown()
    }
}
