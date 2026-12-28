package com.example.screenwatch

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 悬浮窗通用 UI 与窗口参数构建工具。
 * 从 ScreenCaptureService 抽离纯界面构建与纯计算逻辑，降低服务类复杂度。
 */
internal object OverlayUiKit {

    /** 覆盖层通用的窗口参数 */
    fun overlayParams(
        width: Int = WindowManager.LayoutParams.MATCH_PARENT,
        height: Int = WindowManager.LayoutParams.MATCH_PARENT,
        touchable: Boolean = true
    ): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(
            width, height,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            flags,
            PixelFormat.TRANSLUCENT
        )
    }

    /**
     * 小提示框的窗口参数：窗口大小 = 框的大小，位置 = 框的位置。
     * 三个 flag 一起上（NOT_TOUCHABLE + NOT_TOUCH_MODAL + NOT_FOCUSABLE），保证绝不吞触摸。
     */
    fun boxParams(x: Int, y: Int, w: Int, h: Int): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            maxOf(1, w), maxOf(1, h),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = x
        lp.y = y
        return lp
    }

    /**
     * 统一的卡片式对话框：与主界面同一套视觉（圆角卡片、标记条标题、分区内容与按钮）。
     */
    fun cardDialog(
        context: Context,
        title: String,
        content: View,
        buttons: List<Pair<String, () -> Unit>>
    ): AlertDialog {
        val root = LayoutInflater.from(context).inflate(R.layout.dialog_card, null)
        root.findViewById<TextView>(R.id.cardTitle).text = title
        root.findViewById<FrameLayout>(R.id.cardContent).addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        val row = root.findViewById<LinearLayout>(R.id.cardButtons)
        val d = AlertDialog.Builder(context).setView(root).create()
        val density = context.resources.displayMetrics.density
        buttons.forEach { (text, action) ->
            val b = TextView(context)
            b.text = text
            b.textSize = 14f
            b.setPadding((14 * density).toInt(), 0, (14 * density).toInt(), 0)
            b.gravity = Gravity.CENTER
            b.setTextColor(context.getColor(R.color.primary))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (42 * density).toInt()
            )
            lp.marginStart = (8 * density).toInt()
            b.layoutParams = lp
            b.setOnClickListener { d.dismiss(); action() }
            row.addView(b)
        }
        d.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        d.window?.setBackgroundDrawableResource(android.R.color.transparent)
        d.window?.setDimAmount(0.25f)
        return d
    }

    /** 内容区的可选项行：选中项用主色 + 对勾，点一下触发 */
    fun cardOption(context: Context, text: String, selected: Boolean, onClick: () -> Unit): LinearLayout {
        val d = context.resources.displayMetrics.density
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (12 * d).toInt(), 0, (12 * d).toInt())
            addView(TextView(context).apply {
                this.text = text
                textSize = 15f
                setTextColor(context.getColor(if (selected) R.color.primary else R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (selected) {
                addView(TextView(context).apply {
                    this.text = "✓"
                    textSize = 15f
                    setTextColor(context.getColor(R.color.primary))
                })
            }
            setOnClickListener { onClick() }
        }
    }

    /** 内容区统一的键值行：左键右值，值可换行 */
    fun cardRow(context: Context, key: String, value: String): LinearLayout {
        val d = context.resources.displayMetrics.density
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (5 * d).toInt(), 0, (5 * d).toInt())
            addView(TextView(context).apply {
                text = key
                textSize = 13.5f
                setTextColor(context.getColor(R.color.text_secondary))
                layoutParams = LinearLayout.LayoutParams((92 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            addView(TextView(context).apply {
                text = value
                textSize = 13.5f
                setTextColor(context.getColor(R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
    }

    /** 把 "键　值" 形式的文本按行转成对齐的键值行（运行状态用） */
    fun cardRowsFromText(context: Context, text: String): LinearLayout {
        val density = context.resources.displayMetrics.density
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        text.split("\n").forEach { line ->
            if (line.isBlank()) return@forEach
            val idx = line.indexOf('\u3000')
            if (idx > 0) {
                box.addView(cardRow(context, line.substring(0, idx), line.substring(idx + 1)))
            } else {
                box.addView(TextView(context).apply {
                    this.text = line
                    textSize = 13.5f
                    setTextColor(context.getColor(R.color.text_primary))
                    setPadding(0, (5 * density).toInt(), 0, (5 * density).toInt())
                })
            }
        }
        return box
    }

    /** 紧凑胶囊按钮 */
    fun chipButton(
        context: Context,
        label: String,
        density: Float,
        accent: Int? = null,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(accent ?: context.getColor(R.color.text_primary))
        setPadding(
            (11 * density).toInt(), (6 * density).toInt(),
            (11 * density).toInt(), (6 * density).toInt()
        )
        background = chipBackground(context, accent)
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = (6 * density).toInt() }
    }

    fun chipBackground(context: Context, accent: Int?): Drawable {
        val base = accent ?: context.getColor(R.color.text_primary)
        val fill = Color.argb(22, Color.red(base), Color.green(base), Color.blue(base))
        val pressed = Color.argb(56, Color.red(base), Color.green(base), Color.blue(base))
        val shape = GradientDrawable().apply {
            cornerRadius = 100f
            setColor(fill)
        }
        val mask = GradientDrawable().apply {
            cornerRadius = 100f
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(pressed), shape, mask)
    }

    /** 图标按钮：圆形浅底 + 矢量图标 */
    fun iconChip(context: Context, iconRes: Int, d: Float, onClick: () -> Unit): ImageView {
        return ImageView(context).apply {
            setImageResource(iconRes)
            setColorFilter(context.getColor(R.color.float_text_idle))
            val size = (30 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = (6 * d).toInt() }
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = (7 * d).toInt()
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x14000000)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /** 子设置页左上角的 "‹ 返回" */
    fun backRow(context: Context, dp: Float, onClick: () -> Unit): TextView = TextView(context).apply {
        text = "‹ 返回"
        textSize = 13f
        setTextColor(context.getColor(R.color.primary))
        setPadding(0, 0, 0, (10 * dp).toInt())
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** RGB 线性插值（纯计算，可用于动画颜色过渡与单元测试） */
    fun blendColor(from: Int, to: Int, f: Float): Int {
        val t = f.coerceIn(0f, 1f)
        val fr = (from shr 16) and 0xFF
        val fg = (from shr 8) and 0xFF
        val fb = from and 0xFF
        val tr = (to shr 16) and 0xFF
        val tg = (to shr 8) and 0xFF
        val tb = to and 0xFF
        val r = (fr + (tr - fr) * t).toInt().coerceIn(0, 255)
        val g = (fg + (tg - fg) * t).toInt().coerceIn(0, 255)
        val b = (fb + (tb - fb) * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** "x.x 秒前"，at <= 0 表示从未发生 */
    fun formatAgoText(atMs: Long, nowMs: Long): String {
        if (atMs <= 0L) return "从未"
        val ms = (nowMs - atMs).coerceAtLeast(0L)
        return "${ms / 100 / 10.0} 秒前"
    }
}
