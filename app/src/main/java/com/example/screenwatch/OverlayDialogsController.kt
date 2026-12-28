package com.example.screenwatch

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

/**
 * 悬浮窗对话框宿主回调接口：隔离对话框 UI 与 ScreenCaptureService 内部采集状态。
 */
internal interface OverlayDialogHost {
    val hasRegion: Boolean
    var hitMarkerEnabled: Boolean
    var currentMode: Int
    var targetText: String
    var isAutoThresholdEnabled: Boolean
    val currentThreshold: Double

    fun reloadRegion()
    fun startRegionPick()
    fun restoreFullscreenRegion()
    fun onHitMarkerToggled(enabled: Boolean)
    fun switchToMiniMode()
    fun requestExit(reason: String)
    fun applyMode(mode: Int, text: String)
    fun updateThreshold(value: Double)
    fun onAlertSettingsSaved()
    fun buildStatusText(): String
}

/**
 * 悬浮窗对话框控制器：集中管理「⋯ 溢出菜单」「命中记录」「控制中心」「识别模式」「阈值」「提醒音」「运行状态」「退出确认」。
 */
internal class OverlayDialogsController(
    private val context: Context,
    private val host: OverlayDialogHost
) {
    /**
     * 是否有悬浮对话框正在显示。
     * 对话框覆盖层会被录屏采集，打开期间服务据此冻结丢失判定，避免遮挡目标引发误判。
     */
    @Volatile
    var isOverlayOpen: Boolean = false
        private set

    private var settingsDialog: AlertDialog? = null
        set(value) {
            field = value
            isOverlayOpen = value != null
        }

    fun dismiss() {
        try { settingsDialog?.dismiss() } catch (_: Exception) {}
        settingsDialog = null
    }

    /** 「⋯」溢出菜单 */
    fun showMoreMenu() {
        host.reloadRegion()
        val entries = mutableListOf<Triple<String, Boolean, () -> Unit>>()
        entries += Triple("框选识别区域", false) { host.startRegionPick() }
        if (host.hasRegion) {
            entries += Triple("恢复全屏识别", false) {
                host.restoreFullscreenRegion()
                Toast.makeText(context, "已恢复全屏识别", Toast.LENGTH_SHORT).show()
            }
        }
        entries += Triple("命中圈选（把目标框出来）", host.hitMarkerEnabled) {
            val enabled = !host.hitMarkerEnabled
            host.hitMarkerEnabled = enabled
            host.onHitMarkerToggled(enabled)
            Toast.makeText(
                context,
                if (enabled) "已开启命中圈选" else "已关闭命中圈选（可消除覆盖层对识别的干扰）",
                Toast.LENGTH_SHORT
            ).show()
        }
        entries += Triple("命中记录", false) { showHitLogDialog() }
        entries += Triple("设置", false) { showSettingsMenuDialog() }
        entries += Triple("隐藏成悬浮球", false) { host.switchToMiniMode() }
        entries += Triple("退出监控", false) { confirmExit() }

        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        lateinit var d: AlertDialog
        entries.forEach { (label, checked, action) ->
            box.addView(OverlayUiKit.cardOption(context, label, checked) { d.dismiss(); action() })
        }
        d = OverlayUiKit.cardDialog(context, "更多", box, listOf("取消" to {}))
        d.setOnDismissListener { isOverlayOpen = settingsDialog != null }
        d.show()
        isOverlayOpen = true
    }

    /** 命中记录（最近 20 条） */
    fun showHitLogDialog() {
        val d = context.resources.displayMetrics.density
        val records = HitLog.load(context)
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        if (records.isEmpty()) {
            list.addView(TextView(context).apply {
                text = "还没有记录。目标每出现一次记一条：时间、持续多久，以及目标附近的一小块截图。"
                textSize = 13.5f
                setLineSpacing(3 * d, 1f)
                setTextColor(context.getColor(R.color.text_secondary))
            })
        } else {
            records.take(20).forEach { list.addView(HitLog.rowView(context, it)) }
        }
        val scroll = ScrollView(context).apply { addView(list) }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val h = if (records.size > 4) (320 * d).toInt() else LinearLayout.LayoutParams.WRAP_CONTENT
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h))
        }
        val dialog = OverlayUiKit.cardDialog(context, "命中记录", box, listOf("关闭" to {}))
        dialog.setOnDismissListener { if (settingsDialog === dialog) settingsDialog = null }
        settingsDialog = dialog
        dialog.show()
    }

    fun confirmExit() {
        val msg = TextView(context).apply {
            text = "将停止识别并关闭悬浮窗，下次使用需要重新授权录屏。\n只是想暂时不识别的话，点悬浮窗上的「停止」就行。"
            textSize = 14f
            setLineSpacing(3 * context.resources.displayMetrics.density, 1f)
            setTextColor(context.getColor(R.color.text_secondary))
        }
        OverlayUiKit.cardDialog(
            context,
            "退出监控",
            msg,
            listOf("取消" to {}, "退出" to { host.requestExit("悬浮窗「退出监控」") })
        ).show()
    }

    /** 控制中心 */
    fun showSettingsMenuDialog() {
        val dp = context.resources.displayMetrics.density
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24 * dp
                setColor(context.getColor(R.color.card_bg))
            }
            setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), (8 * dp).toInt())
        }

        root.addView(TextView(context).apply {
            text = "设置"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(context.getColor(R.color.text_primary))
        })
        root.addView(TextView(context).apply {
            text = "识别与提醒"
            textSize = 12f
            setTextColor(context.getColor(R.color.text_secondary))
            setPadding(0, (2 * dp).toInt(), 0, (10 * dp).toInt())
        })

        var lastRow: LinearLayout? = null
        fun menuRow(title: String, value: String, onClick: () -> Unit): LinearLayout {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val ink = context.getColor(R.color.text_primary)
                background = RippleDrawable(
                    ColorStateList.valueOf(Color.argb(0x14, Color.red(ink), Color.green(ink), Color.blue(ink))),
                    null,
                    ColorDrawable(context.getColor(R.color.card_bg))
                )
                setPadding(0, (16 * dp).toInt(), 0, (16 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
            row.addView(TextView(context).apply {
                text = title
                textSize = 15f
                setTextColor(context.getColor(R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            row.addView(TextView(context).apply {
                text = value
                textSize = 13f
                setTextColor(context.getColor(R.color.text_secondary))
            })
            row.addView(TextView(context).apply {
                text = "  ›"
                textSize = 14f
                setTextColor(context.getColor(R.color.text_tertiary))
            })
            if (lastRow != null) {
                val divider = View(context).apply {
                    background = ColorDrawable(context.getColor(R.color.divider))
                    layoutParams = LinearLayout.LayoutParams(-1, maxOf(1, (0.6 * dp).toInt()))
                }
                root.addView(divider)
            }
            root.addView(row)
            lastRow = row
            return row
        }

        val currentModeName = when (host.currentMode) {
            ImageMatcher.MODE_TEXT -> "纯文字"
            ImageMatcher.MODE_MIXED -> "混合"
            else -> "纯图像"
        }
        menuRow("识别模式", currentModeName) { settingsDialog?.dismiss(); showModeDialog() }
        menuRow("匹配阈值", String.format("%.2f", host.currentThreshold)) { settingsDialog?.dismiss(); showThresholdDialog() }
        menuRow("自动阈值", if (host.isAutoThresholdEnabled) "开" else "关") {
            host.isAutoThresholdEnabled = !host.isAutoThresholdEnabled
            settingsDialog?.dismiss()
            showSettingsMenuDialog()
        }
        menuRow("提醒音", "通道 · 设备 · 音量") { settingsDialog?.dismiss(); showAlertSettingsDialog() }
        menuRow("运行状态", "模板 · 缩放 · 得分") { settingsDialog?.dismiss(); showStatusDialog() }

        val d = AlertDialog.Builder(context).setView(root).create()
        d.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        d.window?.setBackgroundDrawableResource(android.R.color.transparent)
        d.window?.setDimAmount(0.25f)
        d.window?.setFlags(0, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        d.show()
        d.window?.setLayout((300 * dp).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)

        animateCardEntrance(root, dp, baseDelayMs = 60L, stepDelayMs = 45L)
        settingsDialog = d
    }

    private fun showModeDialog() {
        val modes = arrayOf("纯图像匹配", "纯文字匹配", "混合匹配(图像+文字)")
        val current = if (host.currentMode in modes.indices) host.currentMode else 0

        fun switchTo(which: Int, text: String) {
            host.applyMode(which, text)
            Toast.makeText(context, "已切换到: ${modes[which]}", Toast.LENGTH_SHORT).show()
            backToSettingsMenu(settingsDialog)
        }

        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        modes.forEachIndexed { i, name ->
            box.addView(OverlayUiKit.cardOption(context, name, i == current) {
                if (i == ImageMatcher.MODE_IMAGE) {
                    switchTo(i, "")
                } else {
                    val input = EditText(context).apply {
                        hint = "输入要识别的文字"
                        setText(host.targetText)
                        setTextColor(context.getColor(R.color.text_primary))
                    }
                    OverlayUiKit.cardDialog(context, "输入目标文字", input, listOf(
                        "取消" to { backToSettingsMenu(settingsDialog) },
                        "确定" to { switchTo(i, input.text.toString()) }
                    )).also {
                        settingsDialog = it
                        it.show()
                    }
                }
            })
        }
        val dialog = OverlayUiKit.cardDialog(
            context,
            "识别模式",
            box,
            listOf("关闭" to { backToSettingsMenu(settingsDialog) })
        )
        settingsDialog = dialog
        bindBackToMenu(dialog)
        dialog.show()
    }

    private fun showStatusDialog() {
        val text = host.buildStatusText()
        val dialog = OverlayUiKit.cardDialog(
            context,
            "运行状态",
            OverlayUiKit.cardRowsFromText(context, text),
            listOf(
                "复制" to {
                    try {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("ScreenWatch", text))
                        Toast.makeText(context, "已复制运行状态", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Log.e("ScreenWatch", "复制失败", e)
                    }
                    backToSettingsMenu(settingsDialog)
                },
                "关闭" to { backToSettingsMenu(settingsDialog) }
            )
        )
        settingsDialog = dialog
        bindBackToMenu(dialog)
        dialog.show()
    }

    private fun showAlertSettingsDialog() {
        val dp = context.resources.displayMetrics.density
        val prefs = context.getSharedPreferences("alert_settings", Context.MODE_PRIVATE)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24 * dp
                setColor(context.getColor(R.color.card_bg))
            }
            setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), (20 * dp).toInt())
        }

        root.addView(OverlayUiKit.backRow(context, dp) { backToSettingsMenu(settingsDialog) })
        root.addView(TextView(context).apply {
            text = "提醒音"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(context.getColor(R.color.text_primary))
        })
        root.addView(TextView(context).apply {
            text = "通道 · 设备 · 音量"
            textSize = 12f
            setTextColor(context.getColor(R.color.text_secondary))
            setPadding(0, (2 * dp).toInt(), 0, (14 * dp).toInt())
        })

        fun sectionLabel(text: String) = root.addView(TextView(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(context.getColor(R.color.text_secondary))
            setPadding(0, (14 * dp).toInt(), 0, (6 * dp).toInt())
        })

        sectionLabel("声音通道")
        val channelGroup = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL }
        val rbAlarm = RadioButton(context).apply {
            text = "闹钟"; textSize = 14f; setTextColor(context.getColor(R.color.text_primary))
        }
        val rbMedia = RadioButton(context).apply {
            text = "媒体"; textSize = 14f; setTextColor(context.getColor(R.color.text_primary))
        }
        channelGroup.addView(rbAlarm)
        channelGroup.addView(rbMedia)
        (if (prefs.getBoolean("usage_is_alarm", true)) rbAlarm else rbMedia).isChecked = true
        root.addView(channelGroup)

        sectionLabel("播放设备")
        val outputOptions = arrayOf("跟随系统", "仅手机扬声器", "仅耳机", "手机和耳机同响")
        val outputGroup = RadioGroup(context).apply { orientation = RadioGroup.VERTICAL }
        val outputButtons = outputOptions.map {
            RadioButton(context).apply {
                text = it; textSize = 14f; setTextColor(context.getColor(R.color.text_primary))
            }
        }
        outputButtons.forEach { outputGroup.addView(it) }
        outputButtons[prefs.getInt("output_mode", 0).coerceIn(outputButtons.indices)].isChecked = true
        root.addView(outputGroup)

        val radioTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(context.getColor(R.color.primary), context.getColor(R.color.text_tertiary))
        )
        (outputButtons + rbAlarm + rbMedia).forEach { it.buttonTintList = radioTint }

        sectionLabel("音量")
        val volText = TextView(context).apply {
            text = "${prefs.getInt("volume", 100)}%"
            textSize = 13f
            setTextColor(context.getColor(R.color.text_secondary))
            gravity = Gravity.END
        }
        val volSeek = SeekBar(context).apply {
            max = 100
            progress = prefs.getInt("volume", 100)
            val accent = ColorStateList.valueOf(context.getColor(R.color.primary))
            progressTintList = accent
            thumbTintList = accent
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    volText.text = "$progress%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(volSeek)
        root.addView(volText)

        val btnSave = TextView(context).apply {
            text = "保存"
            textSize = 15f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(context.getColor(R.color.on_primary))
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(context.getColor(R.color.primary))
            }
            layoutParams = LinearLayout.LayoutParams(-1, (46 * dp).toInt()).apply { topMargin = (20 * dp).toInt() }
            isClickable = true
            setOnClickListener {
                prefs.edit()
                    .putBoolean("usage_is_alarm", rbAlarm.isChecked)
                    .putInt("output_mode", outputButtons.indexOfFirst { it.isChecked }.coerceAtLeast(0))
                    .putInt("volume", volSeek.progress)
                    .apply()
                host.onAlertSettingsSaved()
                Toast.makeText(context, "提醒音设置已保存", Toast.LENGTH_SHORT).show()
                backToSettingsMenu(settingsDialog)
            }
        }
        root.addView(btnSave)

        val dialog = AlertDialog.Builder(context).setView(root).create()
        settingsDialog = dialog
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.25f)
        bindBackToMenu(dialog)
        dialog.show()
        dialog.window?.setLayout((300 * dp).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)

        animateCardEntrance(root, dp, baseDelayMs = 50L, stepDelayMs = 35L)
    }

    private fun showThresholdDialog() {
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(host.currentThreshold.toString())
            setTextColor(context.getColor(R.color.text_primary))
            hint = "0.1 - 1.0"
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = "数值越高越严格：只认更像目标的画面，误报更少但可能漏掉。"
                textSize = 12.5f
                setTextColor(context.getColor(R.color.text_secondary))
                setPadding(0, 0, 0, (10 * context.resources.displayMetrics.density).toInt())
            })
            addView(input)
        }
        val dialog = OverlayUiKit.cardDialog(
            context,
            "匹配阈值",
            box,
            listOf(
                "取消" to { backToSettingsMenu(settingsDialog) },
                "确定" to {
                    input.text.toString().toDoubleOrNull()?.let {
                        if (it in 0.1..1.0) host.updateThreshold(it)
                    }
                    backToSettingsMenu(settingsDialog)
                }
            )
        )
        settingsDialog = dialog
        bindBackToMenu(dialog)
        dialog.show()
    }

    private fun backToSettingsMenu(dialog: AlertDialog?) {
        settingsDialog = null
        try { dialog?.dismiss() } catch (_: Exception) {}
        showSettingsMenuDialog()
    }

    private fun bindBackToMenu(dialog: AlertDialog) {
        dialog.window?.setFlags(0, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                backToSettingsMenu(dialog)
                true
            } else {
                false
            }
        }
    }

    private fun animateCardEntrance(root: LinearLayout, dp: Float, baseDelayMs: Long, stepDelayMs: Long) {
        val items = (0 until root.childCount).map { root.getChildAt(it) }
        items.forEach { it.alpha = 0f; it.translationY = 14 * dp }
        root.alpha = 0f
        root.scaleX = 0.96f
        root.scaleY = 0.96f
        val decel = DecelerateInterpolator(1.6f)
        root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).setInterpolator(decel).start()
        items.forEachIndexed { i, v ->
            v.animate().alpha(1f).translationY(0f)
                .setStartDelay(baseDelayMs + i * stepDelayMs)
                .setDuration(280)
                .setInterpolator(decel)
                .start()
        }
    }
}
