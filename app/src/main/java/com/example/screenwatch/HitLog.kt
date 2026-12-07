package com.example.screenwatch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 命中留证：每次"目标出现"记一条（时间、模板、分数、持续多久，外加目标附近的一小块截图），
 * 供事后回看"什么时候出现过、出现了多久"。
 *
 * - 只存在应用私有目录 filesDir/hitlog/，不联网、不进相册；可一键清空。
 * - 只保留最近 [MAX_RECORDS] 条，旧的连同小图一起删掉。
 * - 小图是目标周围外扩一圈后缩到长边 [THUMB_MAX] 像素的 JPEG（几十 KB），不存整屏。
 * - 文字 / 混合模式的识别结果是异步回来的，那时这一帧已经释放了，所以这两种模式只记文字不存图。
 *
 * 写入来自图像线程（新记录）和主线程（补持续时长、清空），所有读写都串行化在这个对象上。
 */
object HitLog {
    const val MAX_RECORDS = 50
    private const val THUMB_MAX = 320
    private const val DIR = "hitlog"
    private const val INDEX = "index.json"

    data class Record(
        val id: Long,
        /** 出现时刻（毫秒时间戳） */
        val at: Long,
        val rule: String,
        val score: Double,
        /** 持续时长；-1 表示还在持续（或监控在它消失前就结束了） */
        val durationMs: Long,
        /** 小图文件名（在 hitlog 目录下）；文字模式为空 */
        val image: String?
    )

    private fun dir(context: Context) = File(context.filesDir, DIR).apply { if (!exists()) mkdirs() }

    @Synchronized
    fun load(context: Context): List<Record> {
        val f = File(dir(context), INDEX)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Record(
                    o.optLong("id"), o.optLong("at"), o.optString("rule", "模板"),
                    o.optDouble("score", 0.0), o.optLong("duration", -1L),
                    o.optString("image", "").ifBlank { null }
                )
            }
        } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "读取命中记录失败", e)
            emptyList()
        }
    }

    @Synchronized
    private fun save(context: Context, list: List<Record>) {
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(
                JSONObject().put("id", r.id).put("at", r.at).put("rule", r.rule)
                    .put("score", r.score).put("duration", r.durationMs).put("image", r.image ?: "")
            )
        }
        try {
            File(dir(context), INDEX).writeText(arr.toString())
        } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "保存命中记录失败", e)
        }
    }

    /**
     * 记一条新的"目标出现"。[thumb] 由调用方从当前帧裁好（可为空），这里负责缩放、落盘与淘汰旧记录。
     * 返回记录 id，之后用它补持续时长。
     */
    @Synchronized
    fun add(context: Context, rule: String, score: Double, thumb: Bitmap?): Long {
        val now = System.currentTimeMillis()
        val id = now
        var imageName: String? = null
        if (thumb != null) {
            try {
                val scaled = scaleDown(thumb)
                imageName = "$id.jpg"
                FileOutputStream(File(dir(context), imageName)).use { scaled.compress(Bitmap.CompressFormat.JPEG, 82, it) }
                if (scaled !== thumb) scaled.recycle()
            } catch (e: Exception) {
                android.util.Log.e("ScreenWatch", "保存命中小图失败", e)
                imageName = null
            }
        }
        val list = (listOf(Record(id, now, rule, score, -1L, imageName)) + load(context)).toMutableList()
        while (list.size > MAX_RECORDS) {
            val old = list.removeAt(list.size - 1)
            old.image?.let { File(dir(context), it).delete() }
        }
        save(context, list)
        return id
    }

    /** 目标消失时补上持续时长 */
    @Synchronized
    fun finish(context: Context, id: Long, durationMs: Long) {
        val list = load(context).map { if (it.id == id) it.copy(durationMs = durationMs.coerceAtLeast(0L)) else it }
        save(context, list)
    }

    @Synchronized
    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
    }

    fun imageFile(context: Context, r: Record): File? = r.image?.let { File(dir(context), it) }?.takeIf { it.exists() }

    private fun scaleDown(b: Bitmap): Bitmap {
        val longSide = maxOf(b.width, b.height)
        if (longSide <= THUMB_MAX) return b
        val s = THUMB_MAX.toFloat() / longSide
        return Bitmap.createScaledBitmap(b, (b.width * s).toInt().coerceAtLeast(1), (b.height * s).toInt().coerceAtLeast(1), true)
    }

    fun timeText(at: Long): String = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(at))

    fun durationText(ms: Long): String = when {
        ms < 0 -> "持续中或未记录到结束"
        ms < 1000 -> "持续不到 1 秒"
        ms < 60_000 -> "持续 ${ms / 1000} 秒"
        else -> "持续 ${ms / 60_000} 分 ${(ms % 60_000) / 1000} 秒"
    }

    /**
     * 一行记录的视图（主界面卡片与悬浮窗对话框共用）：左边小图，右边时间 / 模板与分数 / 持续时长。
     * 颜色一律取主题资源，深浅模式都能看清。
     */
    fun rowView(context: Context, r: Record, onClick: ((Record) -> Unit)? = null): View {
        val d = context.resources.displayMetrics.density
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
            if (onClick != null) {
                isClickable = true
                setOnClickListener { onClick(r) }
            }
        }
        val size = (52 * d).toInt()
        val thumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 10 * d
                setColor(context.getColor(R.color.preview_bg))
            }
            clipToOutline = true
        }
        val file = imageFile(context, r)
        if (file != null) {
            thumb.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
        } else {
            thumb.setImageDrawable(null)
        }
        row.addView(thumb, LinearLayout.LayoutParams(size, size))
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(context).apply {
            text = timeText(r.at)
            textSize = 14f
            setTextColor(context.getColor(R.color.text_primary))
        })
        texts.addView(TextView(context).apply {
            text = "${r.rule} · ${String.format(Locale.US, "%.2f", r.score)}" + if (file == null) " · 无截图" else ""
            textSize = 12f
            setTextColor(context.getColor(R.color.text_secondary))
        })
        texts.addView(TextView(context).apply {
            text = durationText(r.durationMs)
            textSize = 12f
            setTextColor(context.getColor(R.color.text_tertiary))
        })
        row.addView(
            texts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = (12 * d).toInt() }
        )
        return row
    }
}
