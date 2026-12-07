package com.example.screenwatch

import android.media.Image
import org.opencv.core.CvType
import org.opencv.core.Mat

object FrameConverter {
    // 复用同一块字节缓冲：1080p 一帧约 8MB，每帧新分配会带来明显的 GC 抖动
    private var scratch: ByteArray? = null

    /** 只允许在 ImageReader 的图像线程调用（scratch 非线程安全）。 */
    fun imageToMat(image: Image, out: Mat) {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()

        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = image.width
        val h = image.height
        val cols = rowStride / pixelStride

        // 部分设备最后一行的填充不足 rowStride，直接按 rowStride*h 读会 BufferUnderflow 崩溃，
        // 因此按 buffer 实际剩余长度截断。
        val needed = minOf(rowStride.toLong() * h, buffer.remaining().toLong()).toInt()
        var bytes = scratch
        if (bytes == null || bytes.size != needed) {
            bytes = ByteArray(needed)
            scratch = bytes
        }
        buffer.get(bytes)

        // 注意：这里必须是每次新建的局部 Mat。曾经为了省分配把它改成共享字段，
        // 结果旧服务实例的帧回调与新实例并发写同一块内存，native 层崩溃、整个进程消失。
        val full = Mat(h, cols, CvType.CV_8UC4)
        full.put(0, 0, bytes)

        val crop = full.submat(0, h, 0, minOf(w, cols))
        crop.copyTo(out)

        full.release()
        crop.release()
    }
}
