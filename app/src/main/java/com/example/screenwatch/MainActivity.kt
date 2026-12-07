package com.example.screenwatch

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.materialswitch.MaterialSwitch
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {
    // 模板轮播：横向堆叠卡片，一个模板一张
    private lateinit var vpTemplates: androidx.viewpager2.widget.ViewPager2
    private lateinit var templateAdapter: TemplateCardAdapter
    private lateinit var etText: EditText
    private lateinit var spMode: AutoCompleteTextView
    private lateinit var spAlertCadence: AutoCompleteTextView
    // 提醒节奏预设：只控制"提示音播完后隔多久再响"，实际响多久由提示音自身决定
    private val cadenceLabels = arrayOf(
        "紧凑 · 间隔 0.4 秒",
        "标准 · 间隔 0.6 秒",
        "舒缓 · 间隔 1 秒",
        "较长 · 间隔 1.6 秒"
    )
    private val cadenceValues = longArrayOf(400L, 600L, 1000L, 1600L)
    private lateinit var cbAutoThreshold: MaterialSwitch
    private lateinit var cbSmartFrameRate: MaterialSwitch
    // 并行匹配：默认关；线程数按设备建议（DeviceTuner.parallelAdvice）
    private lateinit var cbParallel: MaterialSwitch
    private var parallelThreads = 2
    private lateinit var etActiveInterval: EditText
    private lateinit var etIdleInterval: EditText
    private lateinit var tvRecommend: TextView
    private lateinit var btnDeviceDetail: TextView
    private lateinit var tvDeviceDetail: TextView
    // 设备推荐值（由 DeviceTuner 给出，用户可覆盖）
    private var recommendedActive = 350L
    private var recommendedIdle = 1600L
    private var recommendedSmart = true
    private var lastRec: DeviceTuner.Recommendation? = null
    private var detailExpanded = false
    private var detailAnimator: android.animation.ValueAnimator? = null
    // 正在为哪条模板规则选专属提示音
    private var pendingSoundRuleId: String? = null

    /** 为某条模板规则挑选专属提示音 */
    private val pickRuleSound = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val id = pendingSoundRuleId
        pendingSoundRuleId = null
        if (id == null || uri == null) return@registerForActivityResult
        val rules = TemplateStore.load(this)
        val rule = rules.firstOrNull { it.id == id } ?: return@registerForActivityResult
        if (TemplateStore.importSound(this, rule, uri)) {
            TemplateStore.save(this, rules)
            refreshTemplates()
            Toast.makeText(this, "已设置「${rule.name}」的专属提示音", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "提示音导入失败，请换一个", Toast.LENGTH_SHORT).show()
        }
    }

    private val mp3File get() = File(filesDir, "custom_alert.mp3")
    private val modes = arrayOf("纯图像匹配", "纯文字匹配", "混合匹配(图像+文字)")

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri ?: return@registerForActivityResult
        try {
            val input = contentResolver.openInputStream(uri)
            if (input == null) {
                Toast.makeText(this, "无法读取该图片，请换一张", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val bmp = input.use { BitmapFactory.decodeStream(it) }
            if (bmp == null) {
                Toast.makeText(this, "无法解析该图片，请换一张", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            if (isNearlyUniform(bmp)) {
                Toast.makeText(this, "这张图几乎是纯色，模板匹配会一直算命中，请换一张有文字或纹理的图", Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            // 多规则并行：选中的图作为"新增模板"导入，第一条自动成为主模板。
            // 识别以模板规则为准（TemplateStore），所以这里必须写进规则里 ——
            // 只写旧的 template.png 是不会生效的。
            val rule = TemplateStore.importImage(this, uri, "模板 ${TemplateStore.load(this).size + 1}")
            if (rule == null) {
                Toast.makeText(this, "模板导入失败，请换一张", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val rules = TemplateStore.load(this)
            if (rules.none { it.isPrimary }) rule.isPrimary = true
            rules.add(rule)
            TemplateStore.save(this, rules)
            android.util.Log.d("ScreenWatch", "模板已导入: ${rule.name} → ${rule.imagePath}")
            // 轮播平滑滑到新加的那张卡片，加了什么一眼可见
            refreshTemplates(focusId = rule.id)
            Toast.makeText(
                this,
                "已添加模板（${bmp.width}×${bmp.height}），共 ${rules.size} 个；重新「开始监控」后生效",
                Toast.LENGTH_LONG
            ).show()        } catch (e: Exception) {
            Toast.makeText(this, "图片读取失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 纯色/近纯色模板会让 OpenCV 的归一化相关在分母为 0 时恒等于 1.0，
     * 于是每一帧都算命中、报警停不下来。选图时先拦一道，比事后排查便宜得多。
     */
    private fun isNearlyUniform(bmp: Bitmap): Boolean {
        if (bmp.width < 8 || bmp.height < 8) return true
        val side = 64
        val small = Bitmap.createScaledBitmap(bmp, side, side, true)
        val px = IntArray(side * side)
        small.getPixels(px, 0, side, 0, 0, side, side)
        small.recycle()
        var sum = 0.0; var sum2 = 0.0
        for (p in px) {
            val lum = 0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)
            sum += lum; sum2 += lum * lum
        }
        val n = px.size.toDouble()
        val mean = sum / n
        val std = Math.sqrt((sum2 / n - mean * mean).coerceAtLeast(0.0))
        return std < 4.0
    }

    private val pickMp3 = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri ?: return@registerForActivityResult
        try {
            val input = contentResolver.openInputStream(uri)
            if (input == null) {
                Toast.makeText(this, "无法读取该音频，请换一个", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            input.use { i -> FileOutputStream(mp3File).use { output -> i.copyTo(output) } }
            Toast.makeText(this, "自定义提示音已保存", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "音频读取失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            Toast.makeText(this, "需要录屏权限", Toast.LENGTH_SHORT).show(); return@registerForActivityResult
        }
        // 由下拉框文字反推模式在 modes 中的位置
        val selectedPosition = modes.indexOf(spMode.text.toString()).coerceAtLeast(0)
        val svc = Intent(this, ScreenCaptureService::class.java)
            .putExtra("code", result.resultCode)
            .putExtra("data", result.data)
            .putExtra("mode", selectedPosition)
            .putExtra("target_text", etText.text.toString())
            .putExtra("auto_threshold", cbAutoThreshold.isChecked)
            .putExtra("smart_frame_rate", cbSmartFrameRate.isChecked)
            .putExtra("active_interval_ms", etActiveInterval.text.toString().toLongOrNull() ?: 500L)
            .putExtra("idle_interval_ms", etIdleInterval.text.toString().toLongOrNull() ?: 2000L)
            .putExtra("alert_repeat_ms", selectedCadenceMs())
            .putExtra("parallel_threads", if (cbParallel.isChecked) parallelThreads else 1)
        ContextCompat.startForegroundService(this, svc)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 主界面这边的崩溃也记下来（诊断包里一起给出）
        Diagnostics.installCrashHandler(this)
        setContentView(R.layout.activity_main)

        // 首次打开先说清楚为什么要这个权限，再跳过去（原来一打开就直接跳到系统设置页，没头没尾）
        if (!hasOverlayPermission()) {
            // Android 12 起 Toast 最多两行，话要短
            openOverlaySettings("请打开「显示在其他应用的上层」：悬浮窗和命中框要用")
        }

        // 绑定控件
        spMode = findViewById(R.id.spMode)
        etText = findViewById(R.id.etText)
        cbAutoThreshold = findViewById(R.id.cbAutoThreshold)
        cbSmartFrameRate = findViewById(R.id.cbSmartFrameRate)
        cbParallel = findViewById(R.id.cbParallel)
        // 并行匹配是用户自己的取舍：默认关，改了就记住（不跟着设备推荐自动变）
        val intervalPrefs = getSharedPreferences("interval_prefs", MODE_PRIVATE)
        cbParallel.isChecked = intervalPrefs.getBoolean("parallel", false)
        cbParallel.setOnCheckedChangeListener { _, on ->
            intervalPrefs.edit().putBoolean("parallel", on).apply()
        }
        etActiveInterval = findViewById(R.id.etActiveInterval)
        etIdleInterval = findViewById(R.id.etIdleInterval)
        tvRecommend = findViewById(R.id.tvRecommend)
        btnDeviceDetail = findViewById(R.id.btnDeviceDetail)
        tvDeviceDetail = findViewById(R.id.tvDeviceDetail)
        // 版本号由构建产物注入，改 versionName 后界面自动同步。
        // 隐私保护那句是"提前说明"：等真被屏蔽时只在悬浮窗上留一行灰字，不弹窗、不推送。
        findViewById<TextView>(R.id.tvFooter).text =
            "v${BuildConfig.VERSION_NAME} · 识别全部在本机完成，不联网、不上传\n" +
            "部分应用会触发系统屏幕隐私保护（画面全黑），此时识别为空属正常"
        cbAutoThreshold.isChecked = true
        setupIntervalRecommendation()

        val btnPickImg = findViewById<Button>(R.id.btnPickImage)
        val btnPickMp3 = findViewById<Button>(R.id.btnPickMp3)
        val btnStart = findViewById<Button>(R.id.btnStart)

        val adapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, modes)
        spMode.setAdapter(adapter)
        spMode.setText(modes[0], false)
        // 恢复上次的识别配置，免得每次都重新选模式、重新输入目标文字
        restoreRecognitionConfig()
        refreshBatteryCard()
        refreshRegionCard()
        setupTemplateCarousel()
        refreshTemplates()

        // 提醒间隔预设（默认"标准"）：选择后立即记住
        spAlertCadence = findViewById(R.id.spAlertCadence)
        spAlertCadence.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, cadenceLabels)
        )
        val savedCadence = getSharedPreferences("interval_prefs", MODE_PRIVATE)
            .getLong("cadence", cadenceValues[1])
        spAlertCadence.setText(
            cadenceLabels[cadenceValues.indexOfFirst { it == savedCadence }.coerceAtLeast(0)], false
        )
        spAlertCadence.setOnItemClickListener { _, _, position, _ ->
            getSharedPreferences("interval_prefs", MODE_PRIVATE).edit()
                .putLong("cadence", cadenceValues[position]).apply()
        }

        // 模板轮播已在 refreshTemplates() 里按模板规则表刷新

        btnPickImg.setOnClickListener { pickImage.launch("image/*") }
        btnPickMp3.setOnClickListener { pickMp3.launch("audio/*") }
        addPressAnimation(btnPickImg)
        addPressAnimation(btnPickMp3)
        addPressAnimation(btnStart)

        btnStart.setOnClickListener { startMonitoring() }

        playEntryAnimation()
        // 上次监控若是被系统杀掉（没走正常结束），提示一次并给一键恢复。
        // 延后到入场动画之后，避免两个弹窗叠在一起。
        window.decorView.postDelayed({ checkAbnormalExit() }, 600)
    }

    /** 「开始监控」的完整流程：校验 → 保存配置 → 申请录屏授权 */
    private fun startMonitoring() {
        // 已经在监控中就别再申请一次录屏：Android 14+ 会因为令牌重复使用直接抛异常，
        // 严重时会把正在跑的会话一起弄死
        if (ScreenCaptureService.isRunning) {
            Toast.makeText(this, "监控已在运行，请在通知或悬浮窗设置里先停止", Toast.LENGTH_LONG).show()
            finish(); return
        }
        val selectedPosition = modes.indexOf(spMode.text.toString()).coerceAtLeast(0)
        // 模板以规则表为准（旧版本单个 template.png 会在首次读取时自动迁移成第一条规则）
        if (TemplateStore.load(this).isEmpty() && selectedPosition != 1) {
            Toast.makeText(this, "图像/混合模式需先添加模板图", Toast.LENGTH_SHORT).show(); return
        }
        if (selectedPosition != 0 && etText.text.isBlank()) {
            Toast.makeText(this, "文字/混合模式需输入要识别的文字", Toast.LENGTH_SHORT).show(); return
        }
        // 没有悬浮窗权限时不要硬开：监控会在没有任何悬浮窗的情况下跑起来，既看不到状态也停不下来
        if (!hasOverlayPermission()) {
            openOverlaySettings("还差悬浮窗权限：打开后回来再点「开始监控」")
            return
        }
        saveIntervalChoice()
        saveRecognitionConfig()
        requestNotificationPermission()
        launchCapture()
    }

    private fun hasOverlayPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || android.provider.Settings.canDrawOverlays(this)

    /** 先用一句话说明原因，再跳到本应用的悬浮窗权限页（Toast 会浮在设置页上） */
    private fun openOverlaySettings(reason: String) {
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        try {
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "打开悬浮窗权限页失败", e)
            Toast.makeText(this, "请到系统设置 → 应用 → 冰糖望风 → 显示在其他应用的上层，手动打开", Toast.LENGTH_LONG).show()
        }
    }

    /** 真正拉起系统录屏授权弹窗（必须在 Activity 处于前台时调用） */
    private fun launchCapture() {
        val mgr = getSystemService(MediaProjectionManager::class.java)
        captureLauncher.launch(mgr.createScreenCaptureIntent())
    }

    // 入场：卡片自上而下依次淡入上浮，形成有节奏的过渡
    private fun playEntryAnimation() {
        val content = findViewById<LinearLayout>(R.id.contentRoot)
        val density = resources.displayMetrics.density
        val decel = android.view.animation.DecelerateInterpolator(1.6f)
        val children = (0 until content.childCount).map { content.getChildAt(it) }
        children.forEachIndexed { index, v ->
            v.alpha = 0f
            v.translationY = 24f * density
            v.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(60L + index * 60L)
                .setDuration(420)
                .setInterpolator(decel)
                .start()
        }
        // 等入场结束再接滚动视差，避免两套动画同时改同一个属性
        val total = 60L + children.size * 60L + 420L
        findViewById<View>(R.id.scrollRoot).postDelayed({
            if (!isFinishing && !isDestroyed) attachHeaderParallax()
        }, total)
    }

    // 向上滚动时标题缓缓淡出并轻微上移，制造层次感
    private fun attachHeaderParallax() {
        val header = findViewById<View>(R.id.headerBlock)
        val root = findViewById<View>(R.id.scrollRoot)
        val range = 90f * resources.displayMetrics.density
        root.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val p = (scrollY / range).coerceIn(0f, 1f)
            header.alpha = 1f - p * 0.9f
            header.translationY = -scrollY * 0.22f
        }
    }

    /**
     * 模板轮播：横向堆叠卡片，像手机后台的任务卡片 —— 当前卡片居中放大，两侧卡片缩小、
     * 往中间收、压在它下面露出一条边，左右滑切换。
     *
     * 卡片上可以「设为主模板」（主模板分摊最多缩放档位）、「配专属提示音」、「删除」。
     * 不预设模板类型：头像、图标、控件、封面都可以，只要不是纯色。
     */
    private fun setupTemplateCarousel() {
        vpTemplates = findViewById(R.id.vpTemplates)
        templateAdapter = TemplateCardAdapter(
            onSetPrimary = { rule ->
                val list = TemplateStore.load(this)
                list.forEach { it.isPrimary = (it.id == rule.id) }
                TemplateStore.save(this, list)
                refreshTemplates(focusId = rule.id)
                Toast.makeText(this, "已设为主模板（分摊最多档位）", Toast.LENGTH_SHORT).show()
            },
            onPickSound = { rule ->
                pendingSoundRuleId = rule.id
                Toast.makeText(this, "选择「${rule.name}」的提示音", Toast.LENGTH_SHORT).show()
                pickRuleSound.launch("audio/*")
            },
            onDelete = { rule ->
                val list = TemplateStore.load(this)
                list.removeAll { it.id == rule.id }
                TemplateStore.delete(this, rule)
                if (list.isNotEmpty() && list.none { it.isPrimary }) list[0].isPrimary = true
                TemplateStore.save(this, list)
                refreshTemplates()
                Toast.makeText(this, "已删除「${rule.name}」", Toast.LENGTH_SHORT).show()
            }
        )
        vpTemplates.adapter = templateAdapter
        // 左右各预先建好两张：两侧露边、被压住的卡片必须已经存在，滑动时才不会"现做现显示"
        vpTemplates.offscreenPageLimit = 3
        val d = resources.displayMetrics.density
        (vpTemplates.getChildAt(0) as? androidx.recyclerview.widget.RecyclerView)?.apply {
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        // 页面本身仍是 match_parent（ViewPager2 的硬性要求），两侧露边改由给 ViewPager2 本体加
        // padding 实现（见 applyCarouselSize()），这样卡片宽度才能精确等于屏幕短边的 78%
        vpTemplates.clipChildren = false
        vpTemplates.clipToPadding = false
        // 首帧还没测量出宽度，等布局完成后再按真实宽度算一次
        vpTemplates.post { applyCarouselSize() }
        vpTemplates.setPageTransformer { page, position ->
            val a = kotlin.math.abs(position).coerceAtMost(1f)
            // 离中心越远越小、越淡；同时往中间收 30% 卡片宽度，压到当前卡片下面 —— "层叠"就是从这里来的
            val scale = 0.88f + (1f - a) * 0.12f
            page.scaleX = scale
            page.scaleY = scale
            page.translationX = -position * page.width * 0.30f
            page.translationZ = (1f - a) * 12f * d
            // 两侧卡片再淡一些：它们只负责"露个边提示还有别的"，按钮文字不该抢注意力
            page.alpha = 0.45f + (1f - a) * 0.55f
        }
        vpTemplates.registerOnPageChangeCallback(object : androidx.viewpager2.widget.ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) = updateTemplateIndicator(position)
        })
        findViewById<View>(R.id.tvTemplatesEmpty).setOnClickListener { pickImage.launch("image/*") }
    }

    /**
     * 按屏幕尺寸算轮播卡片的宽高（每次刷新、以及旋转屏幕后都要重算）。
     *
     * 卡片宽度 = 屏幕短边 × 0.78：靠给 ViewPager2 本体加左右 padding 实现 ——
     * **绝不能改 page 自身的宽度**，否则 ViewPager2 抛
     * "Pages must fill the whole ViewPager2 (use match_parent)"
     * （它其实是内部的 IndexOutOfBounds 被包装出来的）。
     * padding 的基准取 vp 的实测宽度：它已经扣掉了外层内容卡片的左右留白，
     * 直接用屏幕宽度算会让卡片比 0.78 短边宽出一截。
     *
     * 高度取「短边的 80%」与「屏高的 52%」中较小者，手机和平板都不会显得过高或过扁。
     */
    private fun applyCarouselSize() {
        if (!::vpTemplates.isInitialized) return
        val dm = resources.displayMetrics
        val shortSide = minOf(dm.widthPixels, dm.heightPixels).toFloat()
        val basis = if (vpTemplates.width > 0) vpTemplates.width else dm.widthPixels
        val sidePad = ((basis - shortSide * 0.78f) / 2f).toInt().coerceAtLeast(0)
        if (vpTemplates.paddingLeft != sidePad) {
            vpTemplates.setPadding(sidePad, 0, sidePad, 0)
        }
        vpTemplates.clipToPadding = false
        vpTemplates.clipChildren = false
        val wanted = minOf(shortSide * 0.80f, dm.heightPixels * 0.52f).toInt()
        if (vpTemplates.layoutParams.height != wanted) {
            vpTemplates.layoutParams = vpTemplates.layoutParams.apply { height = wanted }
        }
        android.util.Log.e(
            "SWDiag",
            "轮播尺寸 dm=${dm.widthPixels}x${dm.heightPixels} vpW=${vpTemplates.width} " +
                "shortSide=$shortSide sidePad=$sidePad 卡片宽=${vpTemplates.width - 2 * sidePad} 目标宽=${shortSide * 0.78f} 高=$wanted"
        )
    }

    /** 刷新轮播；[focusId] 不为空时平滑滑到那张卡片（新加的、刚设为主的） */
    private fun refreshTemplates(focusId: String? = null) {
        val summary = findViewById<TextView>(R.id.tvTemplateSummary)
        val empty = findViewById<View>(R.id.tvTemplatesEmpty)
        val rules = TemplateStore.load(this)
        val keep = vpTemplates.currentItem
        applyCarouselSize()
        templateAdapter.submit(rules)

        if (rules.isEmpty()) {
            vpTemplates.visibility = View.GONE
            empty.visibility = View.VISIBLE
            summary.text = "还没有模板，点下面的按钮添加一个"
            updateTemplateIndicator(0)
            return
        }
        vpTemplates.visibility = View.VISIBLE
        empty.visibility = View.GONE

        val target = focusId?.let { id -> rules.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
            ?: keep.coerceIn(0, rules.size - 1)
        vpTemplates.setCurrentItem(target, focusId != null)
        updateTemplateIndicator(target)

        val primary = rules.firstOrNull { it.isPrimary } ?: rules.first()
        val capacityNote = if (rules.size > TemplateStore.MAX_PARALLEL) {
            "；最多同时激活 ${TemplateStore.MAX_PARALLEL} 个"
        } else ""
        summary.text = "共 ${rules.size} 个模板，主模板：${primary.name}$capacityNote\n" +
            "框选识别区域后预算变大，才能同时带更多模板"
    }

    /** 圆点指示器 + 「2 / 3」：当前那颗拉长成胶囊，切换时宽度平滑过渡 */
    private fun updateTemplateIndicator(position: Int) {
        val dots = findViewById<LinearLayout>(R.id.layoutTemplateDots)
        val index = findViewById<TextView>(R.id.tvTemplateIndex)
        val n = templateAdapter.itemCount
        index.text = if (n > 0) "${position + 1} / $n" else ""
        if (n <= 1) {
            dots.visibility = View.GONE
            return
        }
        dots.visibility = View.VISIBLE
        android.transition.TransitionManager.beginDelayedTransition(dots)
        if (dots.childCount != n) {
            dots.removeAllViews()
            repeat(n) { dots.addView(View(this)) }
        }
        val d = resources.displayMetrics.density
        for (i in 0 until n) {
            val selected = i == position
            val v = dots.getChildAt(i)
            v.layoutParams = LinearLayout.LayoutParams(((if (selected) 16 else 6) * d).toInt(), (6 * d).toInt()).apply {
                marginStart = (3 * d).toInt()
                marginEnd = (3 * d).toInt()
            }
            v.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 3 * d
                setColor(getColor(if (selected) R.color.primary else R.color.text_tertiary))
            }
            v.alpha = if (selected) 1f else 0.5f
        }
    }

    /**
     * 识别配置持久化：模式、目标文字、自动阈值。
     * 间隔/智能省电在 interval_prefs、提醒节奏在同一个 prefs 的 cadence 键里，早已持久化；
     * 这里补上剩下的三项，用户就不必每次重新选模式、重新输入文字。
     */
    private fun saveRecognitionConfig() {
        val modeIndex = modes.indexOf(spMode.text.toString()).coerceAtLeast(0)
        getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
            .putInt("mode", modeIndex)
            .putString("target_text", etText.text.toString())
            .putBoolean("auto_threshold", cbAutoThreshold.isChecked)
            .apply()
    }

    private fun restoreRecognitionConfig() {
        val prefs = getSharedPreferences("recognition_prefs", MODE_PRIVATE)
        if (!prefs.contains("mode")) return
        val modeIndex = prefs.getInt("mode", 0).coerceIn(modes.indices)
        spMode.setText(modes[modeIndex], false)
        etText.setText(prefs.getString("target_text", "") ?: "")
        cbAutoThreshold.isChecked = prefs.getBoolean("auto_threshold", true)
    }

    override fun onPause() {
        super.onPause()
        // 输入了文字但没点开始就要离开时也要留住
        try { saveRecognitionConfig() } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "保存识别配置失败", e)
        }
    }

    // 当前选中的提醒间隔（毫秒）；下拉未初始化时回落到"标准"
    private fun selectedCadenceMs(): Long {
        val idx = cadenceLabels.indexOf(spAlertCadence.text.toString())
        return if (idx in cadenceValues.indices) cadenceValues[idx] else cadenceValues[1]
    }

    // 用户改过就按用户记；与推荐值一致则视为“跟随推荐”，换设备后会自动更新
    private fun saveIntervalChoice() {
        val active = etActiveInterval.text.toString().toLongOrNull() ?: recommendedActive
        val idle = etIdleInterval.text.toString().toLongOrNull() ?: recommendedIdle
        val custom = active != recommendedActive || idle != recommendedIdle ||
            cbSmartFrameRate.isChecked != recommendedSmart
        getSharedPreferences("interval_prefs", MODE_PRIVATE).edit()
            .putBoolean("user_edited", custom)
            .putLong("active", active)
            .putLong("idle", idle)
            .putBoolean("smart", cbSmartFrameRate.isChecked)
            .apply()
    }

    // 依据设备性能给出识别间隔推荐值并默认采用；用户改过则以用户的为准
    private fun setupIntervalRecommendation() {
        val prefs = getSharedPreferences("interval_prefs", MODE_PRIVATE)
        val userEdited = prefs.getBoolean("user_edited", false)
        if (userEdited) {
            DeviceTuner.cached(this)?.let { applyRecommendation(it, false) }
            etActiveInterval.setText(prefs.getLong("active", recommendedActive).toString())
            etIdleInterval.setText(prefs.getLong("idle", recommendedIdle).toString())
            cbSmartFrameRate.isChecked = prefs.getBoolean("smart", false)
        } else {
            applyRecommendation(DeviceTuner.cached(this) ?: DeviceTuner.fallback(), true)
        }
        tvRecommend.setOnClickListener {
            etActiveInterval.setText(recommendedActive.toString())
            etIdleInterval.setText(recommendedIdle.toString())
            cbSmartFrameRate.isChecked = recommendedSmart
            Toast.makeText(this, "已填入推荐间隔", Toast.LENGTH_SHORT).show()
        }
        btnDeviceDetail.setOnClickListener { setDetailExpanded(!detailExpanded) }
        // 基准测试放后台线程，避免拖慢启动；完成后刷新提示与（未自定义时的）输入框
        Thread {
            val rec = DeviceTuner.recommend(applicationContext)
            runOnUiThread { applyRecommendation(rec, fillFields = !userEdited) }
        }.start()
    }

    private fun applyRecommendation(rec: DeviceTuner.Recommendation, fillFields: Boolean) {
        lastRec = rec
        recommendedActive = rec.activeIntervalMs
        recommendedIdle = rec.idleIntervalMs
        recommendedSmart = rec.smartFrameRate
        // 把省电的代价写清楚，而不是笼统地"建议开启"
        val cost = rec.idleIntervalMs - rec.activeIntervalMs
        val smart = if (rec.smartFrameRate) {
            "智能省电：建议开启（静止时降频省电，发现会晚约 ${cost}ms）"
        } else {
            "智能省电：建议关闭（保持最快发现；开启后静止时会晚约 ${cost}ms）"
        }
        tvRecommend.text = "设备性能：${rec.tierName}（${rec.cores}核 · ${"%.1f".format(rec.ramGb)}GB）\n" +
            "推荐 活跃 ${rec.activeIntervalMs}ms / 空闲 ${rec.idleIntervalMs}ms，点击填入\n" + smart
        // 并行匹配：只给建议，不替用户改开关
        val advice = DeviceTuner.parallelAdvice(rec)
        parallelThreads = advice.threads
        findViewById<TextView>(R.id.tvParallelHint).text =
            "${advice.threads} 个线程同时算各个缩放档，首次发现更快，但更耗电\n" +
                "本机建议：${if (advice.recommended) "开" else "关"}（${advice.reason}）"
        if (detailExpanded) tvDeviceDetail.text = deviceDetailText(rec)
        // 提示条内容变化时轻微淡入，避免文字突然替换
        tvRecommend.animate().cancel()
        tvRecommend.alpha = 0.4f
        tvRecommend.animate().alpha(1f).setDuration(240).start()
        if (fillFields) {
            etActiveInterval.setText(rec.activeIntervalMs.toString())
            etIdleInterval.setText(rec.idleIntervalMs.toString())
            cbSmartFrameRate.isChecked = rec.smartFrameRate
        }
    }

    // 设备参数明细：默认收起，点那个小按钮才展开
    private fun deviceDetailText(rec: DeviceTuner.Recommendation): String {
        val dm = resources.displayMetrics
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "-"
        return buildString {
            append("机型　${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}（$abi）\n")
            append("系统　Android ${android.os.Build.VERSION.RELEASE}（SDK ${android.os.Build.VERSION.SDK_INT}）\n")
            append("处理器　${rec.cores} 核可用\n")
            append("内存　${"%.1f".format(rec.ramGb)} GB\n")
            append("屏幕　${dm.widthPixels}×${dm.heightPixels} @ ${"%.1f".format(dm.density)}x")
            if (rec.screenPixels >= 3_000_000L) append("（大屏，采样间隔已相应放宽）")
            append("\n")
            val (nativeOk, appOpsOk) = batteryFlags()
            append("电耗　").append(
                when {
                    nativeOk && appOpsOk -> "电池优化与省电策略都已允许"
                    appOpsOk -> "省电策略已允许；电池优化未忽略"
                    nativeOk -> "电池优化已忽略；省电策略未允许"
                    else -> "两项都未允许，可能被系统清理"
                }
            ).append("\n")
            append("基准分　${rec.cpuScoreMs} ms（越小代表越快）\n")
            append("档位　${rec.tierName}　智能省电建议${if (rec.smartFrameRate) "开" else "关"}")
        }
    }

    private fun setDetailExpanded(expand: Boolean) {
        detailExpanded = expand
        lastRec?.let { tvDeviceDetail.text = deviceDetailText(it) }
        btnDeviceDetail.text = if (expand) "收起设备参数 ⌃" else "查看设备参数 ⌄"
        val gap = (8 * resources.displayMetrics.density).toInt()
        val v = tvDeviceDetail
        if (expand) {
            v.visibility = View.VISIBLE
            val lp = v.layoutParams as LinearLayout.LayoutParams
            lp.topMargin = gap
            lp.height = 0
            v.layoutParams = lp
            v.measure(
                View.MeasureSpec.makeMeasureSpec(tvRecommend.width.coerceAtLeast(1), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val target = v.measuredHeight
            v.alpha = 0f
            v.animate().alpha(1f).setDuration(220).start()
            animateDetailHeight(v, 0, target) {
                val p = v.layoutParams as LinearLayout.LayoutParams
                p.height = LinearLayout.LayoutParams.WRAP_CONTENT
                v.layoutParams = p
            }
        } else {
            animateDetailHeight(v, v.height, 0) {
                val p = v.layoutParams as LinearLayout.LayoutParams
                p.height = LinearLayout.LayoutParams.WRAP_CONTENT
                p.topMargin = 0
                v.layoutParams = p
                v.visibility = View.GONE
            }
        }
    }

    // 展开/收起时补间高度，避免下方内容"跳"一下；同时保证只有最后一次动画能写终态
    private fun animateDetailHeight(v: View, from: Int, to: Int, onEnd: () -> Unit) {
        val previous = detailAnimator
        detailAnimator = null
        previous?.cancel()
        val anim = android.animation.ValueAnimator.ofInt(from, to)
        detailAnimator = anim
        anim.duration = 220
        anim.interpolator = android.view.animation.DecelerateInterpolator()
        anim.addUpdateListener {
            val p = v.layoutParams as LinearLayout.LayoutParams
            p.height = it.animatedValue as Int
            v.layoutParams = p
        }
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (detailAnimator === animation) {
                    detailAnimator = null
                    onEnd()
                }
            }
        })
        anim.start()
    }

    private fun addPressAnimation(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(100).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(100).start()
            }
            false
        }
    }

    /**
     * 识别范围（ROI）状态卡。
     * 现状：全屏识别时开销最大；框选后开销与面积成正比下降，
     * 省下的算力换成更密的缩放档位，中间尺寸的目标才咬得住。
     *
     * 框选入口刻意放在悬浮窗、而不是主界面：主界面本身就是被监控的画面，
     * 在这里框选等于把识别范围设成"应用自己"，框出来的范围没有意义。
     */
    private fun refreshRegionCard() {
        val state = findViewById<TextView>(R.id.tvRegionState)
        val badge = findViewById<TextView>(R.id.tvRegionBadge)
        val clear = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnClearRegion)
        val pick = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPickRegion)
        val prefs = getSharedPreferences("recognition_prefs", MODE_PRIVATE)
        val enabled = prefs.getBoolean("roi_enabled", false)
        if (enabled) {
            val l = prefs.getFloat("roi_l", 0f); val t = prefs.getFloat("roi_t", 0f)
            val r = prefs.getFloat("roi_r", 1f); val b = prefs.getFloat("roi_b", 1f)
            val areaPct = ((r - l) * (b - t) * 100).toInt().coerceIn(1, 100)
            badge.text = "已限定 ${areaPct}%"
            state.text = "已限定区域　约占屏幕 ${areaPct}%　框外的画面不参与识别\n" +
                "要改范围：在悬浮窗里点 ⋯ → 框选识别区域"
            clear.visibility = View.VISIBLE
        } else {
            badge.text = "全屏"
            state.text = "全屏识别　框选范围更省电，中间尺寸的目标也更容易认出\n" +
                "框选入口在悬浮窗：点 ⋯ → 框选识别区域"
            clear.visibility = View.GONE
        }
        pick.text = "去悬浮窗框选"
        pick.setOnClickListener {
            Toast.makeText(
                this,
                "请在悬浮窗里框选：点悬浮窗的 ⋯ → 框选识别区域。\n" +
                    "主界面本身也是被监控的画面，在这里框选没有意义。",
                Toast.LENGTH_LONG
            ).show()
        }
        clear.setOnClickListener {
            prefs.edit().putBoolean("roi_enabled", false).apply()
            refreshRegionCard()
            Toast.makeText(this, "已恢复全屏识别；重新开始监控后生效", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置返回时刷新状态卡（用户可能刚允许了后台常驻）
        try { refreshBatteryCard() } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "刷新后台常驻状态失败", e)
        }
        // 监控期间新记下的命中，回到主界面就能看到
        try { refreshHitLog() } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "刷新命中记录失败", e)
        }
        // 旋转屏幕后卡片尺寸必须重算：宽度按短边、高度按屏高，否则会一直用竖屏时的旧尺寸
        try { applyCarouselSize() } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "重算模板卡片尺寸失败", e)
        }
    }

    /** 命中记录卡片：默认只摆最近 3 条，点「展开全部」才全部列出 */
    private var hitLogExpanded = false

    private fun refreshHitLog() {
        val box = findViewById<LinearLayout>(R.id.layoutHitLog)
        val badge = findViewById<TextView>(R.id.tvHitLogBadge)
        val more = findViewById<TextView>(R.id.btnHitLogMore)
        val clear = findViewById<View>(R.id.btnHitLogClear)
        val records = HitLog.load(this)
        box.removeAllViews()
        badge.text = "${records.size} 条"
        clear.visibility = if (records.isEmpty()) View.GONE else View.VISIBLE
        if (records.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "还没有记录。监控时目标每出现一次，这里就多一条。"
                textSize = 13f
                setTextColor(getColor(R.color.text_secondary))
                setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, 0)
            })
            more.visibility = View.GONE
            return
        }
        val shown = if (hitLogExpanded) records else records.take(3)
        shown.forEach { r -> box.addView(HitLog.rowView(this, r) { showHitImage(it) }) }
        if (records.size > 3) {
            more.visibility = View.VISIBLE
            more.text = if (hitLogExpanded) "收起 ⌃" else "展开全部 ${records.size} 条 ⌄"
            more.setOnClickListener {
                hitLogExpanded = !hitLogExpanded
                refreshHitLog()
            }
        } else {
            more.visibility = View.GONE
        }
        clear.setOnClickListener {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("清空命中记录")
                .setMessage("将删除全部 ${records.size} 条记录和它们的小图，无法恢复。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空") { _, _ ->
                    HitLog.clear(this)
                    hitLogExpanded = false
                    refreshHitLog()
                    Toast.makeText(this, "已清空命中记录", Toast.LENGTH_SHORT).show()
                }
                .show()
        }
    }

    /** 点一条记录：看目标附近的那张小图（放大显示） */
    private fun showHitImage(r: HitLog.Record) {
        val file = HitLog.imageFile(this, r)
        if (file == null) {
            Toast.makeText(this, "这条没有截图（文字 / 混合模式只记时间）", Toast.LENGTH_SHORT).show()
            return
        }
        val d = resources.displayMetrics.density
        val iv = android.widget.ImageView(this).apply {
            adjustViewBounds = true
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0)
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(HitLog.timeText(r.at))
            .setMessage("${r.rule} · ${String.format(java.util.Locale.US, "%.2f", r.score)} · ${HitLog.durationText(r.durationMs)}")
            .setView(iv)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ActivityCompat.requestPermissions(this, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    /**
     * 「后台不受限」其实是三个互不相通的开关：Android 电池优化白名单、AppOps 后台运行权限
     * （小米「省电策略 = 无限制」改的就是它）、待机分桶。只查第一个必然误判 ——
     * 设备上实测过：把省电策略改成"无限制"后，只看白名单的版本仍然显示"未允许"。
     * 这里分别返回两个标志，界面才能说清"还差哪一个"。
     */
    private fun batteryFlags(): Pair<Boolean, Boolean> {
        val nativeWhitelisted = try {
            val pm = getSystemService(POWER_SERVICE) as? android.os.PowerManager
            pm?.isIgnoringBatteryOptimizations(packageName) ?: false
        } catch (e: Exception) {
            false
        }
        val appOpsAllowed = try {
            val ops = getSystemService(APP_OPS_SERVICE) as? android.app.AppOpsManager
            val uid = android.os.Process.myUid()
            fun read(op: String): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ops?.unsafeCheckOpNoThrow(op, uid, packageName) ?: android.app.AppOpsManager.MODE_DEFAULT
            } else {
                @Suppress("DEPRECATION")
                ops?.checkOpNoThrow(op, uid, packageName) ?: android.app.AppOpsManager.MODE_DEFAULT
            }
            // 注意：用户没单独设置过时返回的是 MODE_DEFAULT（设备实测 "Default mode: allow"），
            // 只有 MODE_IGNORED 才是被明确禁止。只认 MODE_ALLOWED 会误判成"未允许"。
            val r1 = read("android:run_in_background")
            val r2 = read("android:run_any_in_background")
            r1 != android.app.AppOpsManager.MODE_IGNORED &&
                r1 != android.app.AppOpsManager.MODE_ERRORED &&
                r2 != android.app.AppOpsManager.MODE_IGNORED &&
                r2 != android.app.AppOpsManager.MODE_ERRORED
        } catch (e: Exception) {
            false
        }
        return nativeWhitelisted to appOpsAllowed
    }

    /** 只要有一个开关明确放行，就算不会被省电策略清掉 */
    private fun isBatteryWhitelisted(): Boolean {
        val (native, appOps) = batteryFlags()
        return native || appOps
    }

    /**
     * 刷新「后台常驻」状态卡（替代原来那个老式 AlertDialog 弹窗）。
     * 常驻可见的好处：不和系统录屏授权弹窗抢位置、随时能自查状态、一步直达系统设置。
     */
    private fun refreshBatteryCard() {
        val state = findViewById<TextView>(R.id.tvBatteryState)
        val badge = findViewById<TextView>(R.id.tvBatteryBadge)
        val note = findViewById<TextView>(R.id.tvBatteryNote)
        val action = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBatteryAction)
        val prefs = getSharedPreferences("recognition_prefs", MODE_PRIVATE)
        val (nativeWhitelisted, appOpsAllowed) = batteryFlags()
        val whitelisted = nativeWhitelisted || appOpsAllowed
        val killedBefore = prefs.getBoolean("killed_since_prompt", false)

        // 徽章只回答"会不会被清掉"；"还差哪一项"放在下面的说明里，说清楚才好操作
        if (whitelisted) {
            badge.text = "已允许"
            badge.setBackgroundResource(R.drawable.bg_badge_ok)
            badge.setTextColor(getColor(R.color.success))
        } else {
            badge.text = "未允许"
            badge.setBackgroundResource(R.drawable.bg_badge_warn)
            badge.setTextColor(getColor(R.color.warning))
        }

        when {
            nativeWhitelisted && appOpsAllowed -> {
                state.text = "已允许　两项限制都已解除，系统不会因省电策略清理监控"
                action.visibility = View.GONE
            }
            appOpsAllowed -> {
                // 这正是"改了省电策略 = 无限制"的情况。注意优先级：
                // 在小米/华为这类系统上，真正决定后台存活的是它们自己的「省电策略」（就是这个开关），
                // 而 Android 原生的电池优化白名单作用有限 —— 所以不能一上来就让人去关电池优化。
                state.text = "已允许（省电策略＝无限制）　这项在小米/华为上已经够用；若仍被系统清理，再试着关掉「电池优化」"
                action.visibility = View.VISIBLE
                action.text = "关掉电池优化"
            }
            nativeWhitelisted -> {
                state.text = "已允许（已忽略电池优化）　建议再把系统里的「省电策略」设为无限制 —— 小米/华为上决定后台存活的主要是它"
                action.visibility = View.VISIBLE
                action.text = "去设为无限制"
            }
            else -> {
                state.text = "未允许　系统省电策略可能在运行几分钟后清理监控，悬浮窗会直接消失"
                action.visibility = View.VISIBLE
                action.text = "去开启"
            }
        }

        // 国产系统大多还有一层自己的"后台管理"，只加系统白名单不够
        val vendorNote = "小米、华为、OPPO、vivo 等手机还要在「应用信息 → 耗电 / 电池」里把冰糖望风设为「无限制」或「允许后台运行」。"
        when {
            killedBefore && !whitelisted -> {
                note.visibility = View.VISIBLE
                note.text = "上次监控被系统终止过 —— 建议先开启再开始监控。$vendorNote"
            }
            !whitelisted -> {
                note.visibility = View.VISIBLE
                note.text = vendorNote
            }
            killedBefore -> {
                note.visibility = View.VISIBLE
                note.text = "上次监控曾被系统终止；现已允许后台常驻，若再发生请把诊断信息发我。"
                prefs.edit().putBoolean("killed_since_prompt", false).apply()
            }
            else -> note.visibility = View.GONE
        }

        action.setOnClickListener {
            if (!nativeWhitelisted) openBatterySettings() else openAppDetails()
        }
        refreshDiagnostics()
    }

    /** 诊断结论：上次监控怎么结束的；全文（含崩溃堆栈、系统记录的结束原因）一键复制 */
    private fun refreshDiagnostics() {
        val box = findViewById<View>(R.id.layoutDiag)
        val summary = Diagnostics.summary(this, ScreenCaptureService.isRunning)
        if (summary == null) {
            box.visibility = View.GONE
            return
        }
        box.visibility = View.VISIBLE
        findViewById<TextView>(R.id.tvDiagSummary).text = summary
        findViewById<View>(R.id.btnDiagCopy).setOnClickListener {
            try {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("冰糖望风诊断", Diagnostics.report(this, ScreenCaptureService.isRunning))
                )
                Toast.makeText(this, "诊断信息已复制，可以直接粘贴发出去", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                android.util.Log.e("ScreenWatch", "复制诊断信息失败", e)
            }
        }
    }

    /** 跳到本应用的详情页：小米/华为的「省电策略」就在那里 */
    private fun openAppDetails() {
        try {
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "打开应用详情页失败", e)
        }
    }

    /** 跳到系统的电池优化设置：优先直达本应用的授权页，个别 ROM 不认时退回到列表页 */
    private fun openBatterySettings() {
        try {
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                android.util.Log.e("ScreenWatch", "打开电池优化设置失败", e2)
                Toast.makeText(this, "请到系统设置 → 电池 → 应用耗电管理里允许后台运行", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * 上次监控是否异常结束（被系统杀掉时不会走 onDestroy，标志会残留）。
     * 不再弹窗：只把状态反映到「后台常驻」状态卡上，既说明原因又给出下一步，
     * 也避免和系统录屏授权弹窗互相遮挡。
     */
    private fun checkAbnormalExit() {
        val prefs = getSharedPreferences("recognition_prefs", MODE_PRIVATE)
        val wasMonitoring = prefs.getBoolean("monitoring", false)
        if (wasMonitoring) {
            // 被系统强杀才会留下这个标志（正常停止/划掉最近任务都会走 onDestroy 清掉）
            prefs.edit().putBoolean("monitoring", false).putBoolean("killed_since_prompt", true).apply()
        }
        refreshBatteryCard()
    }
}