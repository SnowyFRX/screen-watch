package com.example.screenwatch

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.MediaPlayer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.app.NotificationCompat
import org.opencv.android.OpenCVLoader
import org.opencv.core.Mat
import java.io.File
import org.opencv.core.Core
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
class ScreenCaptureService : Service() {
    companion object {
        private const val CH_ID = "screen_watch"; private const val FG_ID = 1; private const val MIN_ACTIVE_INTERVAL_MS = 200L; private const val MIN_IDLE_INTERVAL_MS = 1000L; private const val DEFAULT_ACTIVE_INTERVAL_MS = 500L; private const val DEFAULT_IDLE_INTERVAL_MS = 2000L
        // 采集宽度上限：匹配基准就是 1080，超过它纯属浪费拷贝与转换开销（平板尤其明显）
        private const val CAPTURE_MAX_WIDTH = 1080
        // 候选命中（已过阈值、还在连击确认）时的复查间隔：
        // 用短间隔把确认帧尽快取回来，显著缩短“首次识别到目标 → 报警”的延迟
        private const val VERIFY_INTERVAL_MS = 150L
        // 连续提醒的累计上限：到点静音，目标消失（或手动暂停再开始）后重新计时
        private const val ALERT_RUN_LIMIT_MS = 90_000L
        // 提醒节奏：只在"当前没在响"时续播，所以这个值决定的是
        // "提示音播完之后最多隔多久再响一次"（长铃声不受影响，短提示音约这么多秒一轮）
        private const val DEFAULT_ALERT_REPEAT_MS = 600L
        private const val MIN_ALERT_REPEAT_MS = 300L
        private const val MAX_ALERT_REPEAT_MS = 5000L
        /**
         * 命中"保鲜期"：最近一次命中在这么久以内就认为目标仍在。
         * 必须明显大于常见的帧间隔（平板实测约 1.5 秒/帧），否则单帧抖动就会掐断提醒与圈框。
         */
        private const val ALERT_KEEP_MS = 2500L
        // 沿用"命中"结论的最长时间：超过就强制真跑一次，避免旧命中一直沿用下去
        private const val HIT_REUSE_MAX_MS = 2500L
        private const val GESTURE_UNDECIDED = 0; private const val GESTURE_HORIZONTAL = 1; private const val GESTURE_VERTICAL = 2
        // 暂停时悬浮球的透明度：不展开窗口也能一眼看出监控是否还在跑
        private const val PAUSED_BALL_ALPHA = 0.45f
        private const val NOTIFY_RUNNING = "识别中 · 点“停止监控”结束"
        // 连续多少帧全黑才提示（避免正常黑屏一闪就弹提示）
        private const val BLACK_FRAMES_TO_WARN = 6
        // 纯图像模式自动阈值不得低于此值：否则阈值会跟着背景噪声一路下探，目标不在也报警
        private const val IMAGE_THRESHOLD_FLOOR = 0.55
        const val ACTION_STOP = "com.example.screenwatch.STOP"
        // 供界面判断监控是否已在运行，避免再次申请录屏把正在跑的会话顶掉
        @Volatile var isRunning = false
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var imageThread: HandlerThread; private lateinit var imageHandler: Handler
    private var projection: MediaProjection? = null; private var reader: ImageReader? = null
    // 当前采集尺寸与虚拟显示句柄：屏幕旋转后要按新尺寸重建
    // 主线程写、图像线程读（handleFrame 用它丢弃旧尺寸的在途帧）
    @Volatile private var captureWidth = 0
    @Volatile private var captureHeight = 0
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    @Volatile
    private var matcher: MultiMatcher? = null; private var lastCheck = 0L
    // 现场框选（在悬浮窗上直接拖框）与虚线提示
    private var regionPickerView: RegionPickerView? = null
    private var regionHintView: RegionHintView? = null
    // 命中目标的圈选框（跟随命中显示/隐藏）
    private var hitMarkView: RegionHintView? = null
    /**
     * 最近一次命中时间。
     * 提醒节拍与命中框都以它为准（而不是单帧的 isTargetPresent）：
     * 帧间隔本来就大（平板实测约 1.5 秒/帧），一帧没命中就停声、等下一帧命中才恢复，
     * 听起来正是"断断续续"；圈框也会跟着一闪一闪。
     */
    @Volatile private var lastHitAt = 0L
    /** 最近一次有效的命中位置（可能多处）：单帧抖动时继续沿用，框不会闪 */
    @Volatile private var lastGoodHitRects: List<android.graphics.Rect> = emptyList()
    /** 命中框当前的窗口矩形（用来判断目标是否还在窗口内，从而免去窗口操作） */
    private var hitMarkWinRect: android.graphics.Rect? = null
    /** 目标上一次在屏幕上的位置（可能多处）：窗口重建时做动画起点，避免跳变 */
    private var lastTargetScreens: List<android.graphics.RectF>? = null
    /** 更早一次的位置与时间：用来估算移动速度（位置预测暂未启用，见 predictTarget 注释） */
    private var prevTargetScreen: android.graphics.RectF? = null
    private var prevTargetAt = 0L
    private var curRawTarget: android.graphics.RectF? = null
    private var curTargetAt = 0L

    /**
     * 位置预测（**当前未启用**）。
     *
     * 之前写错了：lag 取 "now - curTargetAt"，而 curTargetAt 刚被赋成本帧时间，
     * 于是 lag 恒为 0、外推量恒为 0 —— 那段逻辑其实从未生效。
     * 真正该补偿的是"采集 + 匹配的耗时"，但那会让框超前于画面，
     * 在目标静止时可能表现为抖动，所以先撤掉，等你确认多目标"往上跳"修好后再单独调。
     */
    @Suppress("unused")
    private fun predictTarget(n: android.graphics.RectF, now: Long): android.graphics.RectF {
        val p = prevTargetScreen ?: return n
        val dt = curTargetAt - prevTargetAt
        if (dt <= 0L) return n
        val lag = (now - curTargetAt).coerceIn(0L, 350L)
        if (lag == 0L) return n
        val vx = (n.left - p.left) / dt
        val vy = (n.top - p.top) / dt
        if (kotlin.math.abs(vx) < 0.02f && kotlin.math.abs(vy) < 0.02f) return n
        return android.graphics.RectF(n.left + vx * lag, n.top + vy * lag, n.right + vx * lag, n.bottom + vy * lag)
    }
    // 本轮"连续提醒"的起始时刻（0 = 尚未开始计时）
    private var alertRunStart = 0L
    // 目标从哪一刻开始缺席（0 = 当前是命中状态）；用时间判定，帧率变化时行为不变
    // 快速通道统计：跳过匹配的帧数 / 总帧数
    private var skippedFrames = 0L
    private var totalFrames = 0L
    // 节流诊断：采样间隔内到达而被丢掉的帧数，以及"最后一次丢帧 / 最后一次处理帧"的时刻
    @Volatile private var throttledFrames = 0L
    @Volatile private var lastThrottledAt = 0L
    @Volatile private var lastProcessedFrameAt = 0L
    // 诊断读数：采样等待 / 帧间隔 / 命中到提醒的排队时间 / 起播调用耗时
    private var lastWaitMs = 0L
    private var lastFrameGapMs = 0L
    private var lastFrameAt = 0L
    @Volatile private var hitQueueMs = 0L
    @Volatile private var alertPlayMs = 0L
    // 提醒节拍器是否在跑（见 alertTicker）；间隔由主界面的"提醒间隔"预设决定
    private var alertTickerRunning = false
    private var alertRepeatMs = DEFAULT_ALERT_REPEAT_MS
    // 息屏期间是否在跳过处理（用于亮屏时重置帧差基准）
    private var screenOffSkipped = false
    // 识别区域（ROI）：比例坐标 + 是否启用。全屏时 hasRegion=false
    private var hasRegion = false
    private var roiL = 0f; private var roiT = 0f; private var roiR = 1f; private var roiB = 1f
    // 最后一次"真跑出来的命中"时刻：用来限制沿用命中的时长
    private var lastRealHitAt = 0L
    // 播放器尚未准备好时置位：准备好就立刻播（代替同步 prepare，避免阻塞主线程推迟警报）
    private var playAlertWhenReady = false
    private var windowManager: WindowManager? = null; private var floatingView: View? = null
    private var tvScore: TextView? = null; private var ivBingtang: ImageView? = null
    private var btnStop: ImageView? = null
    // 悬浮窗底色 drawable 与"当前三档色"缓存：applyFloatTint 靠它们做 220ms 平滑过渡
    private var floatBg: android.graphics.drawable.GradientDrawable? = null
    private var floatTintBg: Int? = null
    private var floatTintFg: Int? = null
    // 「立刻识别一次」：让下一帧跳过"画面未变就沿用上一帧"的快速通道
    @Volatile private var forceCheckOnce = false
    // 悬浮球/表情位图缓存（按显示尺寸采样后缓存，避免点击路径上解码原图）
    private val ballBitmaps = HashMap<Int, Bitmap>()
    private var params: WindowManager.LayoutParams? = null; private var lastScoreShown = -1.0; private var isShowingSurprised = false
    private val vibrator by lazy { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator else { @Suppress("DEPRECATION") getSystemService(VIBRATOR_SERVICE) as Vibrator } }
    private var currentMode = ImageMatcher.MODE_IMAGE; private var targetText = ""

    // 悬浮球变量
    private var miniView: View? = null
    private var miniBall: ImageView? = null
    private var isMiniMode = false

    // 自动阈值变量
    private var isAutoThresholdEnabled = false
    private val recentScores = mutableListOf<Double>()
    private var isSmartFrameRateEnabled = false
    private var isTargetPresent = false
    // 停止=暂停采集（Service 不销毁），按钮在"停止/开始"间切换
    private var isPaused = false
    private var activeIntervalMs = DEFAULT_ACTIVE_INTERVAL_MS
    private var idleIntervalMs = DEFAULT_IDLE_INTERVAL_MS
    private var currentIntervalMs = DEFAULT_ACTIVE_INTERVAL_MS
    // 提醒音播放器组：按用户配置（通道/播放设备/音量）预加载，命中时同时 start()
    private var alertPlayers = mutableListOf<MediaPlayer>()
    // 模板专属提示音：ruleId → 播放器（只有配了专属音的模板才有）
    private val rulePlayers = mutableMapOf<String, MediaPlayer>()
    // 控制中心对话框引用（切换子设置页时先关闭自身）
    /**
     * 是否有悬浮对话框正在显示。
     *
     * 对话框本身是覆盖层，**会被录屏一起采集进画面** —— 它遮住目标时分数会掉，
     * 于是目标被误判成"丢失"，提醒中断、命中框消失。
     * 所以覆盖层打开期间冻结丢失判定：显示照常实时刷新，但不会因为被自己遮挡而误判。
     */
    @Volatile private var overlayOpen = false
    /** 命中圈选开关：覆盖层会被采集，关掉可以彻底消除这层干扰 */
    private var hitMarkerEnabled = true
    /** 并行匹配线程数（1 = 关）；框选区域后重建匹配器时沿用 */
    private var parallelThreads = 1

    private var settingsDialog: AlertDialog? = null
        set(value) {
            field = value
            overlayOpen = value != null
        }
    private var alertUsageIsAlarm = true
    private var alertOutputMode = 0 // 0跟随系统 1仅手机扬声器 2仅耳机 3手机+耳机同响
    private var alertVolume = 100
    private var lastSmallGray: Mat? = null
    // 0.01 太钝：目标小面积出现时帧差达不到阈值，会一直停在空闲频率，首次识别延迟很高
    private val frameDiffThreshold = 0.002
    private val diffPixelThreshold = 20.0
    // 全黑帧计数与"已提示过隐私屏蔽"标志
    private var blackFrames = 0
    private var privacyWarned = false
    private val touchSlop by lazy { android.view.ViewConfiguration.get(this).scaledTouchSlop }
    private val longPressTimeout by lazy { android.view.ViewConfiguration.getLongPressTimeout().toLong() }

    /** 诊断：这次结束的原因（正常结束的各条路径在 stopSelf 前写上；空 = 走到 onDestroy 时原因不明） */
    private var endReason: String? = null

    /** 诊断心跳：30 秒记一次存活时刻与内存峰值，被系统杀掉后靠它判断"活到了什么时候" */
    private val diagHeartbeat = object : Runnable {
        override fun run() {
            try { Diagnostics.heartbeat(this@ScreenCaptureService) } catch (_: Exception) {}
            mainHandler.postDelayed(this, 30_000L)
        }
    }

    /** 先写下结束原因再结束服务（诊断包据此区分"正常结束"与"被系统结束"） */
    private fun stopWith(reason: String) {
        if (endReason == null) endReason = reason
        stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        Diagnostics.installCrashHandler(this)
        if (!OpenCVLoader.initLocal()) Log.e("ScreenWatch", "OpenCV 初始化失败")
        imageThread = HandlerThread("ImageProcess").also { it.start() }; imageHandler = Handler(imageThread.looper)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val ch = NotificationChannel(CH_ID, "屏幕监控", NotificationManager.IMPORTANCE_LOW); getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopWith("通知栏「停止监控」"); return START_NOT_STICKY }

        // 通知里必须给出停止入口：前台服务否则只能去系统设置里强杀，这正是“后台杀不掉”的来源
        startForeground(FG_ID, buildNotification(NOTIFY_RUNNING))

        isAutoThresholdEnabled = intent?.getBooleanExtra("auto_threshold", true) ?: true
        isSmartFrameRateEnabled = intent?.getBooleanExtra("smart_frame_rate", false) ?: false
        // 提醒节奏由主界面的"提醒间隔"预设决定，做边界保护防异常值
        alertRepeatMs = (intent?.getLongExtra("alert_repeat_ms", DEFAULT_ALERT_REPEAT_MS) ?: DEFAULT_ALERT_REPEAT_MS)
            .coerceIn(MIN_ALERT_REPEAT_MS, MAX_ALERT_REPEAT_MS)
        hitMarkerEnabled = getSharedPreferences("recognition_prefs", MODE_PRIVATE)
            .getBoolean("hit_marker", true)
        // 并行匹配（主界面开关，默认关 = 1 线程）；做边界保护，最多 4 线程
        parallelThreads = (intent?.getIntExtra("parallel_threads", 1) ?: 1).coerceIn(1, 4)

        // 用户自定义间隔，强制最小值防崩溃/高功耗，且 idle 必须 > active
        activeIntervalMs = (intent?.getLongExtra("active_interval_ms", DEFAULT_ACTIVE_INTERVAL_MS) ?: DEFAULT_ACTIVE_INTERVAL_MS)
            .coerceIn(MIN_ACTIVE_INTERVAL_MS, 10_000L)
        idleIntervalMs = (intent?.getLongExtra("idle_interval_ms", DEFAULT_IDLE_INTERVAL_MS) ?: DEFAULT_IDLE_INTERVAL_MS)
            .coerceAtLeast(maxOf(MIN_IDLE_INTERVAL_MS, activeIntervalMs + 100L))
        currentIntervalMs = activeIntervalMs

        // 先把悬浮窗挂上：任何后续步骤（提醒音、录屏授权）出问题都不该让窗口消失
        showFloatingWindow()
        // 已经有框选的话，启动时就把范围框显示出来（等采集尺寸就绪后再画）
        mainHandler.postDelayed({ syncRegionOutline() }, 700)

        try { preloadAlertSound() } catch (e: Exception) { Log.e("ScreenWatch", "预加载提醒音失败", e) }

        currentMode = intent?.getIntExtra("mode", ImageMatcher.MODE_IMAGE) ?: ImageMatcher.MODE_IMAGE
        targetText = intent?.getStringExtra("target_text") ?: ""
        val code = intent?.getIntExtra("code", 0) ?: 0; val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        // 识别区域（ROI）：框选后只在框内匹配。两处收益 ——
        // ① 开销与搜索面积成正比，面积小了直接省电（平板尤其明显）；
        // ② 省下的算力换成更密的缩放档位，中间尺寸的目标才咬得住。
        // 匹配是在框选区域上归一化到 1080 的，所以"屏幕宽"这一项要用区域的宽。
        loadRegion()
        // 多规则并行：每条规则（模板）一个匹配器 + 自己的提醒音。
        // 算力按"总预算守恒 + 主模板优先"分摊，见 MultiMatcher。
        matcher = buildMatcher()
        matcher?.setMode(currentMode, targetText)
        // 模板有质量问题时明确告知，避免用户对着一个“永远满分”或“永远 0 分”的模式白折腾
        if (currentMode != ImageMatcher.MODE_TEXT) {
            when {
                matcher?.hasUsableTemplate != true ->
                    Toast.makeText(this, "模板图无法用于匹配（太小、太细或格式不支持），请重新选择", Toast.LENGTH_LONG).show()
                matcher?.isDegenerateTemplate == true ->
                    Toast.makeText(this, "模板图几乎是纯色，匹配分数会恒为满分，建议换一张有文字/纹理的图", Toast.LENGTH_LONG).show()
            }
        }

        // 录屏令牌被系统拒绝或重复使用时 getMediaProjection 会抛异常，兜住避免闪退
        val mgr = getSystemService(MediaProjectionManager::class.java)
        val mp = try { mgr.getMediaProjection(code, data) } catch (e: Exception) {
            Log.e("ScreenWatch", "获取录屏会话失败", e); null
        }
        if (mp == null) {
            Toast.makeText(this, "录屏授权已失效，请重新开始监控", Toast.LENGTH_LONG).show()
            stopSelf(); return START_NOT_STICKY
        }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopWith("录屏被系统结束（授权撤销、锁屏策略或其他应用抢占）") }
            // API 34+：投屏内容尺寸变化（旋转、折叠、分屏）会回调这里
            override fun onCapturedContentResize(width: Int, height: Int) {
                super.onCapturedContentResize(width, height)
                val (w, h) = limitCaptureSize(width, height)
                rebuildCapture(w, h)
            }
        }, mainHandler)
        val dm = resources.displayMetrics
        val (capW, capH) = screenCaptureSize()
        captureWidth = capW; captureHeight = capH
        val r = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2); reader = r

        // 帧处理：直接使用全图，不做裁剪。
        // 回调挂上之后就不再摘除（暂停靠 handleFrame 里提前返回），
        // 免得"挂/摘状态机"在某种时序下把识别彻底掐死。
        r.setOnImageAvailableListener(ImageReader.OnImageAvailableListener { ir -> handleFrame(ir) }, imageHandler)

        virtualDisplay = mp.createVirtualDisplay(
            "screen-watch", captureWidth, captureHeight, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, mainHandler
        )
        // 旋转兜底：低版本没有 onCapturedContentResize，用显示变化监听代替
        try {
            val displayManager = getSystemService(DisplayManager::class.java)
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId != android.view.Display.DEFAULT_DISPLAY) return
                    val (w, h) = screenCaptureSize()
                    rebuildCapture(w, h)
                }
            }
            displayManager?.registerDisplayListener(listener, mainHandler)
            displayListener = listener
        } catch (e: Exception) {
            Log.e("ScreenWatch", "注册显示变化监听失败", e)
        }
        isRunning = true
        // 诊断包：开一条新会话并开始心跳
        try { Diagnostics.sessionStart(this) } catch (e: Exception) { Log.e("ScreenWatch", "诊断会话开始失败", e) }
        mainHandler.removeCallbacks(diagHeartbeat)
        mainHandler.postDelayed(diagHeartbeat, 30_000L)
        // 标记"监控中"：被系统杀掉时不会走 onDestroy，这个标志会残留，
        // 下次打开应用就能识别出"上次异常结束"并提示一键恢复。
        try {
            getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
                .putBoolean("monitoring", true).apply()
        } catch (e: Exception) {
            Log.e("ScreenWatch", "写入监控标志失败", e)
        }
        // 不用 START_STICKY：录屏令牌无法跨进程重启复用，被系统拉起只会立刻自杀并重弹一次悬浮窗
        return START_NOT_STICKY
    }

    /** 按当前的模板规则与识别区域构造匹配器（框选区域改变后会被重建） */
    private fun buildMatcher(): MultiMatcher {
        loadRegion()
        val (capW, _) = screenCaptureSize()
        val regionRatio = if (hasRegion) {
            ((roiR - roiL).coerceAtLeast(0.05f) * (roiB - roiT).coerceAtLeast(0.05f)).toDouble()
        } else 1.0
        val m = MultiMatcher(
            TemplateStore.load(this),
            screenWidthPx = if (hasRegion) (capW * (roiR - roiL)).toInt() else capW,
            regionAreaRatio = regionRatio,
            parallelThreads = parallelThreads
        )
        m.setMode(currentMode, targetText)
        return m
    }

    /**
     * 框选区域改变后重建匹配器。
     * 档位预算与"屏幕宽"基准都是在构造时定的，不重建的话框选只生效一半
     * （裁剪立刻生效，但档位密度和期望倍率还是旧的）。
     * 必须在图像线程做：它与 feed 共用同一线程，天然串行，不会和正在跑的匹配打架。
     */
    private fun applyRegionChange() {
        imageHandler.post {
            try {
                val old = matcher
                val fresh = buildMatcher()
                matcher = fresh
                old?.release()
                lastSmallGray?.release()
                lastSmallGray = null
                lastCheck = 0L
            } catch (e: Exception) {
                Log.e("ScreenWatch", "重建匹配器失败", e)
            }
        }
    }

    /** 覆盖层通用的窗口参数 */
    private fun overlayParams(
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
            android.graphics.PixelFormat.TRANSLUCENT
        )
    }

    /**
     * 现场框选：在悬浮窗菜单里点，**直接在当前界面（也就是目标所在的界面）上拖框**。
     * 之前只能在主界面框，用户还得先记住位置，很不方便。
     */
    private fun startRegionPickFromOverlay() {
        // 先清掉可能残留的旧层：如果上一次框选层没能正常结束（例如它没收到触摸），
        // 这里"已存在就直接返回"会让用户点了完全没反应 —— 那正是"弹出对话框没用"的成因之一。
        removeRegionPicker()
        settingsDialog?.dismiss()
        Toast.makeText(this, "拖动框出要识别的范围；点一下空白处取消", Toast.LENGTH_LONG).show()
        val view = RegionPickerView(this)
        view.onPicked = { r ->
            val vw = view.width.toFloat().coerceAtLeast(1f)
            val vh = view.height.toFloat().coerceAtLeast(1f)
            getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
                .putBoolean("roi_enabled", true)
                .putFloat("roi_l", r.left / vw)
                .putFloat("roi_t", r.top / vh)
                .putFloat("roi_r", r.right / vw)
                .putFloat("roi_b", r.bottom / vh)
                .apply()
            removeRegionPicker()
            applyRegionChange()          // 立刻生效，不用重启监控
            syncRegionOutline()          // 有框选就显示蓝框
        }
        view.onCancelled = { removeRegionPicker() }
        view.onRestoreFullscreen = {
            // 框选时也能一键回到全屏
            getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
                .putBoolean("roi_enabled", false).apply()
            removeRegionPicker()
            applyRegionChange()
            syncRegionOutline()
            Toast.makeText(this, "已恢复全屏识别", Toast.LENGTH_SHORT).show()
        }
        try {
            windowManager?.addView(view, overlayParams())
            regionPickerView = view
            view.post {
                Log.d("ScreenWatch", "框选层已就绪 ${view.width}x${view.height}")
            }
        } catch (e: Exception) {
            Log.e("ScreenWatch", "现场框选失败", e)
            Toast.makeText(this, "无法显示框选层，请确认悬浮窗权限", Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeRegionPicker() {
        val v = regionPickerView ?: return
        regionPickerView = null
        try { windowManager?.removeView(v) } catch (_: Exception) {}
    }

    /** 用虚线把识别范围显示出来（durationMs <= 0 表示常驻，直到手动隐藏） */
    private fun showRegionHint(durationMs: Long) {
        mainHandler.post {
            removeRegionHint()
            loadRegion()
            if (!hasRegion) return@post
            val capW = if (captureWidth > 0) captureWidth else 1
            val capH = if (captureHeight > 0) captureHeight else 1
            val region = currentRegionRect(capW, capH) ?: return@post
            val scr = realScreenSize()
            val sx = scr.x.toFloat() / capW
            val sy = scr.y.toFloat() / capH
            val v = RegionHintView(this).apply {
                label = "识别范围"
                cornersOnly = false
            }
            try {
                // 同样只占框那么大的窗口：全屏虚线框会让整屏触摸失效
                windowManager?.addView(
                    v,
                    boxParams(
                        (region.left * sx).toInt(), (region.top * sy).toInt(),
                        (region.width() * sx).toInt(), (region.height() * sy).toInt()
                    )
                )
                regionHintView = v
                v.alpha = 0f
                v.animate().alpha(1f).setDuration(180).start()
                if (durationMs > 0) mainHandler.postDelayed({ hideRegionHintAnimated() }, durationMs)
            } catch (e: Exception) {
                Log.e("ScreenWatch", "显示识别范围提示失败", e)
            }
        }
    }

    private fun hideRegionHintAnimated() {
        val v = regionHintView ?: return
        v.animate().alpha(0f).setDuration(320).withEndAction { removeRegionHint() }.start()
    }

    /** 真实屏幕尺寸（含状态栏）。比例换像素要用它：displayMetrics 不一定与覆盖层实际范围一致 */
    @Suppress("DEPRECATION")
    private fun realScreenSize(): android.graphics.Point {
        val p = android.graphics.Point()
        try { windowManager?.defaultDisplay?.getRealSize(p) } catch (_: Exception) {}
        if (p.x <= 0 || p.y <= 0) {
            val dm = resources.displayMetrics
            p.set(dm.widthPixels, dm.heightPixels)
        }
        return p
    }

    /**
     * 小提示框的窗口参数：窗口大小 = 框的大小，位置 = 框的位置。
     *
     * 之所以不再用全屏窗口：
     *   ① 全屏覆盖层会盖住屏幕其他部分，多个叠加时会让整屏触摸失效；
     *   ② 窗口小到只剩框本身，其他区域完全不受影响；
     *   ③ 三个 flag 一起上 —— NOT_TOUCHABLE（触摸透传）+ NOT_TOUCH_MODAL（不拦截窗口外）
     *      + NOT_FOCUSABLE（不抢焦点），保证它绝不吞触摸。
     */
    private fun boxParams(x: Int, y: Int, w: Int, h: Int): WindowManager.LayoutParams {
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
            android.graphics.PixelFormat.TRANSLUCENT
        )
        lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        lp.x = x
        lp.y = y
        return lp
    }

    /**
     * 把匹配器报的命中位置换成屏幕像素并圈出来。
     *
     * 用**四角标**而不是整圈边框：覆盖层会被录屏采集进画面，整条边框压在目标上会让
     * 下一帧的匹配分数下降（框盖住目标 → 掉分 → 框消失 → 又匹配上），自己干扰自己。
     * 角标只占四个角的极小面积，影响可以忽略，看起来也更简洁。
     */
    /**
     * 命中框最近一次的状态说明，直接显示在运行状态里。
     * 之前"框不见了"只能靠猜，现在每一步为什么没画出来都是明写的。
     */
    @Volatile private var hitMarkNote = "尚未触发"

    // ── 命中框的累计诊断（整个会话累加，暂停不清零）──
    // hitMarkNote 只反映"最后一次"：用户打开菜单、暂停去看状态时，最后一次往往已经是
    // "无位置"（菜单挡住了目标），于是读数说明不了问题出在哪一层。下面这些按层累计：
    //   确认命中帧 → 其中带位置的帧 → 实际显示 → 建窗 → onDraw 真的画了。
    // 哪一层的数字突然掉成 0，问题就在哪一层。
    @Volatile private var hitFrameCount = 0
    @Volatile private var hitFrameWithPos = 0
    private var markShownCount = 0
    private var markAddCount = 0
    private var markLastShownAt = 0L
    private var markLastWin: android.graphics.Rect? = null
    @Volatile private var markDrawCount = 0
    @Volatile private var markLastDrawAt = 0L

    // ── 命中留证（见 HitLog）──
    /** 本次"出现"的起始时刻（0 = 当前没有进行中的出现）：用来判定"刚出现"与计算持续时长 */
    @Volatile private var hitAppearAt = 0L
    /** 进行中那条记录的 id（在留证线程上写入、读取） */
    @Volatile private var currentHitRecordId = 0L
    /** 留证的落盘（JPEG 压缩 + 写文件）放到单独线程，不占图像线程 */
    private val evidenceExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    /**
     * 目标刚出现：记一条留证。[frame] 只在纯图像模式（同步回调、这一帧还没释放）时非空，
     * 从中裁出目标周围一小块；文字/混合模式结果是异步回来的，帧早已释放，只记文字。
     */
    private fun recordHitEvidence(score: Double, rects: List<android.graphics.Rect>, frame: Mat?) {
        var thumb: Bitmap? = null
        if (frame != null && !frame.empty() && rects.isNotEmpty()) {
            try {
                val r = rects[0]
                // 目标外扩一圈，带上一点上下文，事后才看得出它出现在哪个界面里
                val px = maxOf((r.width() * 0.6).toInt(), 60)
                val py = maxOf((r.height() * 0.6).toInt(), 60)
                val x0 = (r.left - px).coerceIn(0, frame.cols() - 1)
                val y0 = (r.top - py).coerceIn(0, frame.rows() - 1)
                val x1 = (r.right + px).coerceIn(x0 + 1, frame.cols())
                val y1 = (r.bottom + py).coerceIn(y0 + 1, frame.rows())
                val sub = frame.submat(org.opencv.core.Rect(x0, y0, x1 - x0, y1 - y0))
                try {
                    val bmp = Bitmap.createBitmap(sub.cols(), sub.rows(), Bitmap.Config.ARGB_8888)
                    org.opencv.android.Utils.matToBitmap(sub, bmp)
                    thumb = bmp
                } finally {
                    sub.release()
                }
            } catch (e: Exception) {
                Log.e("ScreenWatch", "裁剪命中小图失败", e)
            }
        }
        val rule = if (currentMode == ImageMatcher.MODE_TEXT) "文字「$targetText」"
        else matcher?.ruleName(matcher?.lastHitRuleId) ?: "模板"
        evidenceExecutor.execute {
            try {
                currentHitRecordId = HitLog.add(this, rule, score, thumb)
            } catch (e: Exception) {
                Log.e("ScreenWatch", "写入命中记录失败", e)
            } finally {
                thumb?.recycle()
            }
        }
    }

    /** 目标消失（或暂停/息屏/退出）：给进行中的那条记录补上持续时长 */
    private fun closeHitRecord() {
        val appearedAt = hitAppearAt
        if (appearedAt == 0L) return
        hitAppearAt = 0L
        val duration = (lastHitAt - appearedAt).coerceAtLeast(0L)
        evidenceExecutor.execute {
            val id = currentHitRecordId
            currentHitRecordId = 0L
            if (id != 0L) {
                try { HitLog.finish(this, id, duration) } catch (e: Exception) {
                    Log.e("ScreenWatch", "补写命中时长失败", e)
                }
            }
        }
    }

    /** 每次真的把框显示出来（建窗/挪窗/只挪角标）都记一笔 */
    private fun noteMarkShown(win: android.graphics.Rect) {
        markShownCount++
        markLastShownAt = SystemClock.elapsedRealtime()
        markLastWin = android.graphics.Rect(win)
    }

    /** "x.x 秒前"，0 表示从未发生 */
    private fun agoText(at: Long): String {
        if (at == 0L) return "从未"
        val ms = (SystemClock.elapsedRealtime() - at).coerceAtLeast(0L)
        return "${ms / 100 / 10.0} 秒前"
    }

    private fun updateHitMark(rects: List<android.graphics.Rect>?) {
        mainHandler.post {
            // 用户关掉"命中圈选"时直接不画：覆盖层会被录屏采集，
            // 关掉它就没有任何干扰（代价是看不到目标被圈出来）
            if (!hitMarkerEnabled) {
                hitMarkNote = "已关闭（⋯ → 命中圈选 可开启）"
                removeHitMark()
                return@post
            }
            if (rects.isNullOrEmpty()) {
                hitMarkNote = "无位置：本轮未判定命中，或当前模式给不出位置（看上面「命中定位」）"
                hitMarkView?.let { v ->
                    if (v.alpha > 0f) {
                        v.animate().alpha(0f).setDuration(150).withEndAction { removeHitMark() }.start()
                    }
                }
                return@post
            }
            val capW = if (captureWidth > 0) captureWidth else 1
            val capH = if (captureHeight > 0) captureHeight else 1
            val region = currentRegionRect(capW, capH)
            val scr = realScreenSize()
            val sx = scr.x.toFloat() / capW
            val sy = scr.y.toFloat() / capH
            val offX = (region?.left ?: 0).toFloat()
            val offY = (region?.top ?: 0).toFloat()
            var screens = rects.map { r ->
                android.graphics.RectF(
                    (r.left + offX) * sx, (r.top + offY) * sy,
                    (r.right + offX) * sx, (r.bottom + offY) * sy
                )
            }
            val density = resources.displayMetrics.density
            // 窗口 = 所有目标的并集 + 留白。单目标时留白给得大（减少窗口重建、更顺），
            // 多目标时并集本来就大，留白收小避免盖住太多屏幕
            var l = Float.MAX_VALUE; var t = Float.MAX_VALUE
            var rr = -Float.MAX_VALUE; var bb = -Float.MAX_VALUE
            screens.forEach {
                l = minOf(l, it.left); t = minOf(t, it.top)
                rr = maxOf(rr, it.right); bb = maxOf(bb, it.bottom)
            }
            // 数值对齐参考工程 2.0.1/2.0.2 的 150/90：留白越大，目标移动时越不容易跑出窗口，
            // 就走"只重画角标、不碰窗口"那条廉价路径；留白给小了会频繁触发
            // windowManager.updateViewLayout（系统级窗口重排），观感就是"框一顿一顿追不上"。
            val pad = if (screens.size == 1) (150 * density).toInt() else (90 * density).toInt()
            var winX = (l - pad).toInt()
            var winY = (t - pad).toInt()
            var winW = ((rr - l) + pad * 2).toInt()
            var winH = ((bb - t) + pad * 2).toInt()
            // 必须裁剪到屏幕内：留白有几百像素，目标靠边时窗口坐标会变成负数，
            // 那样窗口会被放到屏幕外，角标就完全看不见了（表现为"框只偶尔出现"）。
            if (winX < 0) { winW += winX; winX = 0 }
            if (winY < 0) { winH += winY; winY = 0 }
            if (winX + winW > scr.x) winW = scr.x - winX
            if (winY + winH > scr.y) winH = scr.y - winY
            if (winW < 1) winW = 1
            if (winH < 1) winH = 1
            // 窗口小到 1~2 像素基本等于看不见，这种情况直接说明白
            if (winW <= 2 || winH <= 2) {
                hitMarkNote = "窗口落在屏幕外：目标坐标 ${l.toInt()},${t.toInt()}（采集 ${capW}×${capH}）"
                return@post
            }
            hitMarkNote = "已显示（窗口 ${winW}×${winH}，alpha ${hitMarkView?.alpha}）"

            val v = hitMarkView
            val win = hitMarkWinRect
            val allInside = win != null && screens.all {
                win.contains(it.left.toInt(), it.top.toInt(), it.right.toInt(), it.bottom.toInt())
            }
            if (v != null && allInside) {
                // 目标都还在窗口里：完全不碰窗口，只在视图内挪角标
                v.setTargets(screens.map { s ->
                    android.graphics.RectF(
                        s.left - win!!.left, s.top - win.top,
                        s.right - win.left, s.bottom - win.top
                    )
                })
                lastTargetScreens = screens.map { android.graphics.RectF(it) }
                // 这条路径最容易被忽略：窗口没变、只更新内容，所以必须也把状态记下来，
                // 否则"框存在却看不见"时诊断行还显示上一次的结果
                hitMarkNote = "已显示（窗口 ${win!!.width()}×${win.height()}，alpha ${v.alpha}）"
                noteMarkShown(win)
                return@post
            }

            // 需要移动/重建窗口
            val toInView = screens.map { s ->
                android.graphics.RectF(s.left - winX, s.top - winY, s.right - winX, s.bottom - winY)
            }
            val prev = lastTargetScreens
            val fromInView = if (prev != null && prev.size == toInView.size) {
                prev.map { p ->
                    android.graphics.RectF(p.left - winX, p.top - winY, p.right - winX, p.bottom - winY)
                }
            } else null
            lastTargetScreens = screens.map { android.graphics.RectF(it) }
            if (v == null) {
                val nv = RegionHintView(this).apply {
                    cornersOnly = true          // 只画四角标：整圈会盖住目标，干扰后续匹配
                    warningBadge = true         // 右上角红色感叹号，命中时给一个警醒标记
                    onDrawn = {
                        markDrawCount++
                        markLastDrawAt = SystemClock.elapsedRealtime()
                    }
                }
                try {
                    windowManager?.addView(nv, boxParams(winX, winY, winW, winH))
                    hitMarkView = nv
                    nv.alpha = 1f              // 显式可见，避免继承任何残留状态
                    hitMarkWinRect = android.graphics.Rect(winX, winY, winX + winW, winY + winH)
                    nv.setTargets(toInView, animate = false)
                    hitMarkNote = "已显示（窗口 ${winW}×${winH}，alpha ${nv.alpha}）"
                    markAddCount++
                    noteMarkShown(hitMarkWinRect!!)
                } catch (e: Exception) {
                    hitMarkNote = "显示失败：${e.message}"
                    Log.e("ScreenWatch", "显示命中框失败", e)
                }
            } else {
                try {
                    windowManager?.updateViewLayout(v, boxParams(winX, winY, winW, winH))
                    hitMarkWinRect = android.graphics.Rect(winX, winY, winX + winW, winY + winH)
                    // 窗口重建后坐标系平移了：拿旧窗口里的位置当起点，框才会顺滑地滑过去
                    v.setTargets(toInView, fromOverride = fromInView)
                    noteMarkShown(hitMarkWinRect!!)
                } catch (e: Exception) {
                    hitMarkNote = "移动失败：${e.message}"
                    Log.e("ScreenWatch", "移动命中框失败", e)
                    removeHitMark()
                }
            }
        }
    }

    private fun removeHitMark() {
        hitMarkWinRect = null
        lastTargetScreens = null
        prevTargetScreen = null
        curRawTarget = null
        val v = hitMarkView ?: return
        hitMarkView = null
        try { windowManager?.removeView(v) } catch (_: Exception) {}
    }

    private fun removeRegionHint() {
        val v = regionHintView ?: return
        regionHintView = null
        try { windowManager?.removeView(v) } catch (_: Exception) {}
    }

    /**
     * 统一的卡片式对话框：与主界面同一套视觉（圆角卡片、标记条标题、分区内容与按钮），
     * 取代系统 AlertDialog 那种直角、纯文本堆叠的老样式。
     * 所有悬浮窗对话框都应该走这里，风格才不会再割裂。
     */
    private fun cardDialog(
        title: String,
        content: android.view.View,
        buttons: List<Pair<String, () -> Unit>>
    ): AlertDialog {
        val root = android.view.LayoutInflater.from(this).inflate(R.layout.dialog_card, null)
        root.findViewById<TextView>(R.id.cardTitle).text = title
        root.findViewById<android.widget.FrameLayout>(R.id.cardContent).addView(
            content,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        val row = root.findViewById<LinearLayout>(R.id.cardButtons)
        val d = AlertDialog.Builder(this).setView(root).create()
        val density = resources.displayMetrics.density
        buttons.forEach { (text, action) ->
            val b = TextView(this)
            b.text = text
            b.textSize = 14f
            b.setPadding((14 * density).toInt(), 0, (14 * density).toInt(), 0)
            b.gravity = android.view.Gravity.CENTER
            // 必须用主题资源色：写死深色会在深色模式下变成"深字配深底"，什么都看不见
            b.setTextColor(getColor(R.color.primary))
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
    private fun cardOption(text: String, selected: Boolean, onClick: () -> Unit): LinearLayout {
        val d = resources.displayMetrics.density
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, (12 * d).toInt(), 0, (12 * d).toInt())
            addView(TextView(this@ScreenCaptureService).apply {
                this.text = text
                textSize = 15f
                setTextColor(getColor(if (selected) R.color.primary else R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (selected) {
                addView(TextView(this@ScreenCaptureService).apply {
                    this.text = "✓"
                    textSize = 15f
                    setTextColor(getColor(R.color.primary))
                })
            }
            setOnClickListener { onClick() }
        }
    }

    /** 内容区统一的键值行：左键右值，值可换行 */
    private fun cardRow(key: String, value: String): LinearLayout {
        val d = resources.displayMetrics.density
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (5 * d).toInt(), 0, (5 * d).toInt())
            addView(TextView(this@ScreenCaptureService).apply {
                text = key
                textSize = 13.5f
                // 用资源色而不是写死色值：深色模式下这些资源会自动变浅
                setTextColor(getColor(R.color.text_secondary))
                layoutParams = LinearLayout.LayoutParams((92 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            addView(TextView(this@ScreenCaptureService).apply {
                text = value
                textSize = 13.5f
                setTextColor(getColor(R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
    }

    /** 把 "键　值" 形式的文本按行转成对齐的键值行（运行状态用） */
    private fun cardRowsFromText(text: String): LinearLayout {
        val density = resources.displayMetrics.density
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        text.split("\n").forEach { line ->
            if (line.isBlank()) return@forEach
            val idx = line.indexOf('\u3000')
            if (idx > 0) {
                box.addView(cardRow(line.substring(0, idx), line.substring(idx + 1)))
            } else {
                box.addView(TextView(this).apply {
                    this.text = line
                    textSize = 13.5f
                    setTextColor(getColor(R.color.text_primary))
                    setPadding(0, (5 * density).toInt(), 0, (5 * density).toInt())
                })
            }
        }
        return box
    }

    /** 「⋯」溢出菜单：只留真正需要的入口 */
    private fun showMoreMenu() {
        loadRegion()
        // 与其它悬浮窗对话框同一套卡片样式（原来是系统 AlertDialog 列表：直角、深色模式下还是一块白板）
        val entries = mutableListOf<Triple<String, Boolean, () -> Unit>>()
        entries += Triple("框选识别区域", false) { startRegionPickFromOverlay() }
        // 只有限定过区域时才需要"恢复全屏"；范围框的显示也跟着有无框选自动走，不需要开关
        if (hasRegion) entries += Triple("恢复全屏识别", false) {
            getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
                .putBoolean("roi_enabled", false).apply()
            applyRegionChange()
            syncRegionOutline()
            Toast.makeText(this, "已恢复全屏识别", Toast.LENGTH_SHORT).show()
        }
        // 开关项：打勾 = 开着
        entries += Triple("命中圈选（把目标框出来）", hitMarkerEnabled) {
            // 切换命中圈选开关（持久化，立即生效）
            hitMarkerEnabled = !hitMarkerEnabled
            getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
                .putBoolean("hit_marker", hitMarkerEnabled).apply()
            if (!hitMarkerEnabled) {
                removeHitMark()
                Toast.makeText(this, "已关闭命中圈选（可消除覆盖层对识别的干扰）", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "已开启命中圈选", Toast.LENGTH_SHORT).show()
            }
        }
        entries += Triple("命中记录", false) { showHitLogDialog() }
        entries += Triple("设置", false) { showSettingsMenuDialog() }
        entries += Triple("隐藏成悬浮球", false) { switchToMiniMode() }
        entries += Triple("退出监控", false) { confirmExit() }

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var d: AlertDialog
        entries.forEach { (label, checked, action) ->
            box.addView(cardOption(label, checked) { d.dismiss(); action() })
        }
        d = cardDialog("更多", box, listOf("取消" to {}))
        // 「⋯」菜单同样是会被录屏采集的覆盖层：它挡住目标时不能当成"目标走了"。
        // 以前只有设置类对话框冻结判定，偏偏看运行状态的路径（⋯ → 设置 → 运行状态）
        // 第一步就是它 —— 一开菜单框就被收掉，状态页读到的永远是"无位置"。
        d.setOnDismissListener { overlayOpen = settingsDialog != null }
        d.show()
        overlayOpen = true
    }

    /**
     * 识别范围的蓝框跟着"有没有框选"自动显示/隐藏。
     * 有区域就显示、全屏就不显示 —— 这是状态的直接反映，不该让用户再去开关一次。
     */
    private fun syncRegionOutline() {
        mainHandler.post {
            loadRegion()
            if (hasRegion) showRegionHint(0L) else removeRegionHint()
        }
    }

    /**
     * 读取识别区域（存的是相对采集画面的比例，所以旋转或改分辨率后依然有效）。
     */
    private fun loadRegion() {
        val p = getSharedPreferences("recognition_prefs", MODE_PRIVATE)
        hasRegion = p.getBoolean("roi_enabled", false)
        roiL = p.getFloat("roi_l", 0f).coerceIn(0f, 1f)
        roiT = p.getFloat("roi_t", 0f).coerceIn(0f, 1f)
        roiR = p.getFloat("roi_r", 1f).coerceIn(0f, 1f)
        roiB = p.getFloat("roi_b", 1f).coerceIn(0f, 1f)
        if (roiR - roiL < 0.05f || roiB - roiT < 0.05f) hasRegion = false
    }

    /** 把比例换算成采集画面上的像素矩形；未限定区域时返回 null（= 全屏） */
    private fun currentRegionRect(w: Int, h: Int): android.graphics.Rect? {
        if (!hasRegion || w <= 0 || h <= 0) return null
        val l = (roiL * w).toInt().coerceIn(0, w - 32)
        val t = (roiT * h).toInt().coerceIn(0, h - 32)
        val r = (roiR * w).toInt().coerceIn(l + 32, w)
        val b = (roiB * h).toInt().coerceIn(t + 32, h)
        return android.graphics.Rect(l, t, r, b)
    }

    /** 屏幕是否亮着（息屏时无需采集与匹配；取不到时按亮屏处理，宁可多做不可漏做） */
    private fun isScreenOn(): Boolean {
        return try {
            (getSystemService(POWER_SERVICE) as? android.os.PowerManager)?.isInteractive ?: true
        } catch (e: Exception) {
            true
        }
    }

    /**
     * 采集尺寸的统一下限策略：宽度不超过 CAPTURE_MAX_WIDTH。
     *
     * 匹配本来就在 1080 宽基准上做（calculateImageScore 里会 resize 到 BASE_WIDTH），
     * 所以把采集尺寸直接限到 1080 宽**不损失任何识别精度**（反而少一次插值）。
     * 收益是每帧的整屏拷贝与 cvtColor 开销大幅下降：
     * 手机 1220 宽约省 21%，平板 2560 宽约省 82% —— 这是平板耗电与内存峰值的大头。
     */
    /**
     * 采集尺寸：按**真实屏幕**（含状态栏、导航栏）算，再按 CAPTURE_MAX_WIDTH 限宽。
     *
     * 不能用 resources.displayMetrics：服务拿到的是去掉系统栏后的应用区域（实测 1080×2209），
     * 而录屏镜像的是整屏 1080×2400。虚拟显示比例对不上时，系统会把整屏等比缩小塞进去、两侧留黑边，
     * 匹配出来的坐标整体缩了约 8% 又平移了几十像素 —— 框就画到目标上方去了（模拟器上实测复现）。
     */
    private fun screenCaptureSize(): Pair<Int, Int> {
        val p = realScreenSize()
        return limitCaptureSize(p.x, p.y)
    }

    private fun limitCaptureSize(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return Pair(width, height)
        if (width <= CAPTURE_MAX_WIDTH) return Pair(width, height)
        val s = CAPTURE_MAX_WIDTH.toDouble() / width
        return Pair(CAPTURE_MAX_WIDTH, maxOf(1, (height * s).toInt()))
    }

    /**
     * 屏幕尺寸变化（旋转/折叠/分屏）后重建采集链路。
     * 不重建的话，ImageReader 与虚拟显示仍是旧尺寸：采集到的画面被拉伸/加黑边，
     * 而"屏幕宽"这个缩放基准也过期了，整条缩放链会偏，表现为突然完全匹配不上。
     */
    private fun rebuildCapture(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == captureWidth && height == captureHeight) return
        val vd = virtualDisplay ?: return
        captureWidth = width; captureHeight = height
        mainHandler.post {
            try {
                // 在**原来的**虚拟显示上改尺寸、换 Surface，而不是释放后再 createVirtualDisplay 一次。
                // Android 14 起同一个 MediaProjection 只允许创建一次虚拟显示，第二次直接抛
                // SecurityException —— 而旧的虚拟显示此时已经被释放，采集就此彻底断掉，分数永远停在 0。
                // 服务拿到的 displayMetrics 不含系统栏（实测 1080×2209），投屏内容却是整屏 1080×2400，
                // 所以启动后几乎必然回调一次尺寸变化 —— 也就是说 14+ 上每次开始监控都会踩中。
                // resize / setSurface 从 API 20 起就有，所有版本通用。
                val old = reader
                val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
                r.setOnImageAvailableListener(ImageReader.OnImageAvailableListener { ir -> handleFrame(ir) }, imageHandler)
                vd.resize(width, height, resources.displayMetrics.densityDpi)
                vd.surface = r.surface
                reader = r
                old?.setOnImageAvailableListener(null, null)
                // 旧的 ImageReader 在图像线程上关：那里可能正有一帧在 acquire，跨线程关会抛异常
                imageHandler.post { try { old?.close() } catch (_: Exception) {} }
                // 缩放基准同步：匹配是在"框选区域"上归一化到 1080 的，
                // 所以这里要传区域的宽，而不是整幅采集宽。
                // 档位区间与屏幕宽无关，不需要重建缓存。
                // 帧差基准不在这里动：它只允许在图像线程释放（跨线程释放会 use-after-free），
                // frameChanged 会自己发现尺寸变化并换基准。
                matcher?.updateScreenWidth(
                    if (hasRegion) (width * (roiR - roiL)).toInt() else width
                )
                Log.d("ScreenWatch", "采集尺寸已重建为 ${width}x$height")
            } catch (e: Exception) {
                Log.e("ScreenWatch", "重建采集链路失败", e)
            }
        }
    }

    // 每帧回调。抽成独立方法便于阅读；注意它被永久挂在 ImageReader 上不摘除，
    // 暂停只在方法开头提前返回。
    private fun handleFrame(ir: ImageReader) {
        val image = ir.acquireLatestImage() ?: return
        val now = SystemClock.elapsedRealtime()

        if (isPaused) { image.close(); return }
        // 尺寸刚变过（旋转、或启动后投屏内容尺寸回调）时，旧 ImageReader 里还可能有在途的帧：
        // 它们的画面是按旧比例缩放的，坐标换算不回屏幕，拿去匹配只会把框画歪，直接丢掉
        if (image.width != captureWidth || image.height != captureHeight) { image.close(); return }
        if (now - lastCheck < currentIntervalMs) {
            // 诊断：采样间隔内到达的帧会被丢掉。虚拟显示只在画面变化时出帧 ——
            // 如果变化结束的"最后一帧"恰好落在间隔内被丢，静止画面不会再来新帧，
            // 之后的判定就一直基于过渡中的旧画面（模拟器上偶发一次：目标在屏幕上 1 分钟没认出）。
            // 还没在真机上坐实，先记下来：运行状态里能看到"最后一帧是不是被丢的"。
            throttledFrames++
            lastThrottledAt = now
            image.close(); return
        }
        lastProcessedFrameAt = now
        // 息屏：屏幕上不可能出现目标，直接跳过整帧拷贝（每帧十几 MB）与匹配。
        // 注意这一步在 try 之前，所以只 close 不落进 finally。
        if (!isScreenOn()) {
            image.close()
            if (isTargetPresent || alertTickerRunning) {
                // 没画面了还继续响不合理；亮屏后会重新判定
                isTargetPresent = false
                stopAlertTicker()
                stopAlertSound()
            }
            // 这一次"出现"到此为止（亮屏后再命中算新的一次）
            closeHitRecord()
            screenOffSkipped = true
            return
        }
        if (screenOffSkipped) {
            // 刚亮屏：帧差基准与采样计时都要重置，避免拿息屏前的画面做比较
            screenOffSkipped = false
            lastSmallGray?.release()
            lastSmallGray = null
            lastCheck = 0L
        }
        // 诊断读数：采样等待与帧间隔（帧间隔明显大于采样间隔说明有帧被丢掉）
        lastWaitMs = if (lastCheck == 0L) 0L else now - lastCheck
        lastFrameGapMs = if (lastFrameAt == 0L) 0L else now - lastFrameAt
        lastFrameAt = now
        lastCheck = now

        try {
            // 每帧一张局部 Mat。曾为省分配改成共享字段，结果与旧服务实例的帧回调
            // 并发写同一块内存导致 native 崩溃；这里保持最朴素的写法。
            val fullMat = Mat()
            FrameConverter.imageToMat(image, fullMat)

            // 识别区域：框选后只把框内交给匹配，框外的画面完全不参与 ——
            // 既省开销，也避免框外内容造成误报。帧差也用框内画面判断，
            // 这样框外变化不会白白触发重匹配。
            val region = currentRegionRect(fullMat.cols(), fullMat.rows())
            val target = if (region != null) {
                fullMat.submat(region.top, region.bottom, region.left, region.right)
            } else {
                fullMat
            }

            // 先算帧差：它顺便产出 160px 灰度图，画面是否全黑就用它判断。
            // 原来对整张 4 通道画面求均值（1300 万个值，约 10~20ms/帧），
            // 而静态画面下这几乎是唯一的开销。
            totalFrames++
            val changed = frameChanged(target)
            if (isSmallFrameBlack()) {
                if (++blackFrames >= BLACK_FRAMES_TO_WARN) privacyWarned = true
            } else {
                blackFrames = 0
                privacyWarned = false
            }

            // 快速通道：画面没变就沿用上一帧的判定，省掉十几次 matchTemplate ——
            // 一帧要跑 11 粗档 + 6 精修 + 1 备用，画面 1080×2351、最大档模板铺满整屏宽，
            // 单帧耗时远超采样间隔，帧会被 ImageReader 丢掉：
            // 小目标在两次采样之间就消失，稳定命中也会变成"警报断断续续"。
            // 快速通道只允许用在"结论已定"的帧上：
            //   - 已经确认命中（目标在屏幕上）→ 沿用命中，提醒继续；
            //   - 分数离阈值还很远、也没有待确认的连击 → 沿用未命中。
            // 处在"已过阈值但还差一帧确认"的状态时必须真跑，否则连击永远凑不齐，
            // 表现就是"分数已经达标，响铃却延迟两三秒"。
            val nowMs = SystemClock.elapsedRealtime()
            val settled = isTargetPresent || (matcher?.isConfirming() != true)
            // 沿用命中也要有时限：否则画面静止（比如屏幕整片变黑）时会把旧命中一直沿用，
            // 目标早没了警报还在响。超过时限就强制真跑一次。
            val reuseHit = isTargetPresent && nowMs - lastRealHitAt < HIT_REUSE_MAX_MS
            // forceCheckOnce：「立刻识别一次」要求这一帧必须真跑，不能被快速通道挡掉
            if (!changed && settled && (!isTargetPresent || reuseHit) && !forceCheckOnce) {
                skippedFrames++
                if (target !== fullMat) target.release()
                fullMat.release()
                // 提醒不在这里触发：改由 alertTicker 定时驱动（见其定义处）
                return
            }

            // 已经走到真跑路径：消耗掉「立刻识别一次」
            forceCheckOnce = false

            // 留证要从这一帧裁小图，但只有"同步回调"时帧还活着：纯图像模式在 feed 里就回调；
            // 文字/混合模式的 OCR 是异步回来的，那时这里早已 release —— 用这个标志区分，绝不碰已释放的 Mat
            val frameAlive = java.util.concurrent.atomic.AtomicBoolean(true)
            matcher?.feed(target) { hit ->
                val score = matcher?.lastScore() ?: -1.0
                isTargetPresent = hit
                val now = SystemClock.elapsedRealtime()
                // "刚出现"：当前没有进行中的出现。一次出现只在"确实判定目标走了"
                // （超出保鲜期后的未命中帧、暂停、息屏、退出）时才结束 ——
                // 不能用"两次命中的间隔超过保鲜期"来判断：帧处理慢（模拟器上单帧可达 10 秒）时
                // 目标一直在、却会被拆成好几次"出现"（模拟器上实测一分钟记了 5 条）
                var appearing = false
                if (hit) {
                    appearing = hitAppearAt == 0L
                    lastRealHitAt = now
                    lastHitAt = now
                    if (appearing) hitAppearAt = now
                    // 目标确认在屏幕上：提醒节奏交给节拍器，不再依赖"帧什么时候来"
                    startAlertTicker()
                } else if (!overlayOpen && now - lastHitAt >= ALERT_KEEP_MS) {
                    // 用"最近一次命中"的时间做判定，且留足容差：
                    // 帧间隔本来就大，单帧没命中绝不该收声（那就是断断续续的来源）。
                    // overlayOpen 时整个判定冻结 —— 否则对话框挡住画面就会被当成"目标走了"。
                    stopAlertSound()
                    stopAlertTicker()
                    alertRunStart = 0L      // 目标确实走了，连续提醒重新计时
                    closeHitRecord()
                }
                // 命中位置也沿用"最后一次有效的"：这一帧没给出位置（列表为空）时不能直接清空，
                // 否则框会一帧有一帧无 —— 注意空列表不是 null，不能用 ?: 回退
                val fresh = matcher?.lastHitRects
                if (fresh != null && fresh.isNotEmpty()) lastGoodHitRects = fresh
                if (hit) {
                    hitFrameCount++
                    if (fresh != null && fresh.isNotEmpty()) hitFrameWithPos++
                }
                val positions = if (fresh != null && fresh.isNotEmpty()) fresh else lastGoodHitRects
                // 框与声音的判定刻意不同：
                //   声音用 2.5 秒容差（帧间隔本来就大，抖动不该断声）；
                //   框只在"这一帧确实认出目标"或"分数仍接近阈值"时保留 ——
                //   否则目标一走框会停在旧位置一动不动，看起来就是"跟不上、跟丢了"。
                val keepBox = overlayOpen || ((hit || score >= (matcher?.threshold ?: 1.0) - 0.15) &&
                    now - lastHitAt <= ALERT_KEEP_MS)
                updateHitMark(if (keepBox && positions.isNotEmpty()) positions else null)
                // 命中留证：每次"出现"记一条。只有在图像线程上同步回调时这一帧才一定还活着
                // （图像线程是单线程，回调跑在它上面就说明 handleFrame 还没返回）；
                // OCR 的结果由 ML Kit 投递到主线程，那时帧可能已释放，只记文字不裁图
                val frameUsable = Thread.currentThread() === imageThread && frameAlive.get()
                if (appearing) recordHitEvidence(score, positions, if (frameUsable) target else null)
                updateFloatingScore(score)
                // 已过阈值但还没凑够连击：立刻改用短间隔复查。
                // 只持续到本次确认结束（强命中 1 帧、弱命中数帧），不会长期高负载。
                // 采样间隔。关键：目标在屏幕上时必须保持活跃频率。
                // 之前只有"从复查间隔回落"这一条路径恢复活跃频率，而 adjustFrameRate 在目标存在时
                // 又不执行 —— 结果是在空闲频率上命中目标后，会一直以空闲频率采样，
                // 目标消失也要等一整个空闲间隔才发现（两个延迟都高的根因）。
                val th = matcher?.threshold ?: 1.0
                currentIntervalMs = when {
                    // 命中期间用更密的采样：跟随框的流畅度直接取决于这里的频率
                    hit -> minOf(activeIntervalMs, VERIFY_INTERVAL_MS)
                    isPaused -> activeIntervalMs
                    score >= th -> VERIFY_INTERVAL_MS
                    isSmartFrameRateEnabled && !isTargetPresent -> idleIntervalMs
                    else -> activeIntervalMs
                }
                if (hit) triggerAlert()
            }
            // 从这里起这一帧就要释放了：之后才回来的（OCR）回调不能再碰它
            frameAlive.set(false)
            if (target !== fullMat) target.release()
            fullMat.release()
        } catch (e: Exception) { Log.e("ScreenWatch", "帧处理异常", e) } finally { image.close() }
    }

    // 暂停/继续：只由悬浮窗的「停止/开始」按钮触发
    private fun togglePause() {
        isPaused = !isPaused
        if (isPaused) {
            closeHitRecord()
            matcher?.resetStreak()
            currentIntervalMs = activeIntervalMs
            // 只有真的在响才需要暂停并回位；无脑 seekTo 是主线程上的阻塞调用
            stopAlertTicker()
            stopAlertSound()
            // 暂停时把连续提醒的计时也清零：否则运行状态还显示"已连续提醒 N 秒"，
            // 但实际早就不响了 —— 显示在骗人
            alertRunStart = 0L
        } else {
            lastHitAt = 0L
            lastGoodHitRects = emptyList()
            alertRunStart = 0L
            matcher?.resetStreak()
            currentIntervalMs = activeIntervalMs
            lastCheck = 0L
        }
        btnStop?.setImageResource(if (isPaused) R.drawable.ic_play else R.drawable.ic_pause)
        miniView?.alpha = if (isPaused) PAUSED_BALL_ALPHA else 1f
        Toast.makeText(this, if (isPaused) "已暂停识别" else "已恢复识别", Toast.LENGTH_SHORT).show()
    }

    // 提示音收尾：铃声还在响但状态已经变了，是最"不自然"的过渡。
    // 播放器只在主线程操作，所以这里统一 post 过去。
    private fun stopAlertSound() {
        mainHandler.post {
            alertPlayers.forEach {
                try {
                    if (it.isPlaying) { it.pause(); it.seekTo(0) }
                } catch (_: Exception) {}
            }
            rulePlayers.values.forEach {
                try {
                    if (it.isPlaying) { it.pause(); it.seekTo(0) }
                } catch (_: Exception) {}
            }
        }
    }

    // 悬浮球/表情图标：按显示尺寸采样后缓存，避免每次切换都按原图解码
    private fun ballDrawable(resId: Int): android.graphics.drawable.Drawable? {
        val bmp = ballBitmaps[resId] ?: run {
            val target = (80 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeResource(resources, resId, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= target && bounds.outHeight / (sample * 2) >= target) sample *= 2
            val decoded = BitmapFactory.decodeResource(resources, resId, BitmapFactory.Options().apply { inSampleSize = sample })
            if (decoded != null) ballBitmaps[resId] = decoded
            decoded
        } ?: return null
        return android.graphics.drawable.BitmapDrawable(resources, bmp)
    }

    // 帧差法：判断画面有没有明显变化。返回值决定要不要跑完整的缩放扫描。
    // 无论智能省电开关都会算（约 1ms）—— 它是控制每帧开销的关键；
    // 只有"调到空闲频率"这件事仍然受智能省电开关控制。
    private fun frameChanged(currentMat: Mat): Boolean {
        val targetWidth = 160.0
        val scale = targetWidth / currentMat.cols()
        val smallMat = Mat()
        Imgproc.resize(currentMat, smallMat, Size(targetWidth, currentMat.rows() * scale))

        val grayMat = Mat()
        Imgproc.cvtColor(smallMat, grayMat, Imgproc.COLOR_RGBA2GRAY)
        smallMat.release()

        // 第一帧没有对比对象，或画面尺寸变了（旋转）：不能直接相减，换基准并当作"有变化"。
        // 释放必须发生在这里（图像线程），不能在主线程释放 —— 那会造成 use-after-free。
        val previous = lastSmallGray
        if (previous == null || previous.cols() != grayMat.cols() || previous.rows() != grayMat.rows()) {
            previous?.release()
            lastSmallGray = grayMat
            return true
        }

        val diffMat = Mat()
        Core.absdiff(previous, grayMat, diffMat)
        Imgproc.threshold(diffMat, diffMat, diffPixelThreshold, 255.0, Imgproc.THRESH_BINARY)

        val changedPixels = Core.countNonZero(diffMat)
        val totalPixels = diffMat.rows() * diffMat.cols()
        val changeRatio = if (totalPixels > 0) changedPixels.toDouble() / totalPixels else 1.0
        diffMat.release()
        previous.release()
        lastSmallGray = grayMat

        val changed = changeRatio > frameDiffThreshold
        // 画面明显变化 → 活跃频率；基本静止 → 空闲频率（仅在智能省电开启时生效）
        if (isSmartFrameRateEnabled) {
            val want = if (changed) activeIntervalMs else idleIntervalMs
            if (currentIntervalMs != want) currentIntervalMs = want
        }
        return changed
    }

    // 紧凑胶囊按钮：比系统 Button 小一圈，观感也更统一
    private fun chipButton(label: String, density: Float, accent: Int? = null, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(accent ?: getColor(R.color.text_primary))
            setPadding(
                (11 * density).toInt(), (6 * density).toInt(),
                (11 * density).toInt(), (6 * density).toInt()
            )
            background = chipBackground(accent)
            isClickable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = (6 * density).toInt() }
        }

    private fun chipBackground(accent: Int?): android.graphics.drawable.Drawable {
        val base = accent ?: getColor(R.color.text_primary)
        val fill = Color.argb(22, Color.red(base), Color.green(base), Color.blue(base))
        val pressed = Color.argb(56, Color.red(base), Color.green(base), Color.blue(base))
        val shape = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 100f
            setColor(fill)
        }
        // 给涟漪一个同样圆角的遮罩，否则波纹会溢出圆角（就是那个难看的浅色斑块）
        val mask = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 100f
            setColor(Color.WHITE)
        }
        return android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(pressed), shape, mask)
    }

    /** 命中记录（最近 20 条）：不用回主界面也能看一眼"刚才什么时候出现过、出现了多久" */
    private fun showHitLogDialog() {
        val d = resources.displayMetrics.density
        val records = HitLog.load(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (records.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "还没有记录。目标每出现一次记一条：时间、持续多久，以及目标附近的一小块截图。"
                textSize = 13.5f
                setLineSpacing(3 * d, 1f)
                setTextColor(getColor(R.color.text_secondary))
            })
        } else {
            records.take(20).forEach { list.addView(HitLog.rowView(this, it)) }
        }
        // 条目多时限高滚动，对话框不至于顶出屏幕
        val scroll = ScrollView(this).apply { addView(list) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val h = if (records.size > 4) (320 * d).toInt() else LinearLayout.LayoutParams.WRAP_CONTENT
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h))
        }
        val dialog = cardDialog("命中记录", box, listOf("关闭" to {}))
        dialog.setOnDismissListener { if (settingsDialog === dialog) settingsDialog = null }
        settingsDialog = dialog
        dialog.show()
    }

    // 退出放到悬浮窗最外层了。它是不可逆操作（下次要重新授权录屏），所以加一道确认
    private fun confirmExit() {
        val msg = TextView(this).apply {
            text = "将停止识别并关闭悬浮窗，下次使用需要重新授权录屏。\n只是想暂时不识别的话，点悬浮窗上的「停止」就行。"
            textSize = 14f
            setLineSpacing(3 * resources.displayMetrics.density, 1f)
            setTextColor(getColor(R.color.text_secondary))
        }
        cardDialog(
            "退出监控",
            msg,
            listOf("取消" to {}, "退出" to { mainHandler.post { stopWith("悬浮窗「退出监控」") } })
        ).show()
    }

    // 前台通知：文案可切换（识别中 / 画面被隐私保护屏蔽）
    private fun buildNotification(contentText: String): android.app.Notification {
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPi = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("屏幕监控运行中")
            .setContentText(contentText)
            .setContentIntent(openPi)
            .addAction(0, "停止监控", stopPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    // 画面是否整体全黑（系统隐私保护 / 息屏）。用帧差顺带产出的 160px 灰度图判断，
    // 比对整张 4 通道画面求均值便宜两个数量级。
    private fun isSmallFrameBlack(): Boolean {
        val g = lastSmallGray ?: return false
        return Core.mean(g).`val`[0] < 10.0
    }

    /** 图标按钮：圆形浅底 + 矢量图标（比文字符号可靠，也是 iOS 那种克制的观感） */
    private fun iconChip(iconRes: Int, d: Float, onClick: () -> Unit): ImageView {
        return ImageView(this).apply {
            setImageResource(iconRes)
            // 图标色固定用深色：悬浮窗底色刻意不跟随深浅色，浅底上深色图标始终看得清
            setColorFilter(getColor(R.color.float_text_idle))
            val size = (30 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = (6 * d).toInt() }
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = (7 * d).toInt()
            setPadding(pad, pad, pad, pad)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0x14000000)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /**
     * 按分数给悬浮窗上色，并用短动画过渡 —— 突兀跳色会显得廉价。
     * 远低于阈值 = 中性灰、接近阈值 = 琥珀、已命中 = 绿，不看数字也知道状态。
     * 只在主线程调用（updateFloatingScore 已经 post 过）。
     */
    private fun applyFloatTint(score: Double, threshold: Double) {
        val bgRes: Int
        val fgRes: Int
        when {
            score >= threshold -> { bgRes = R.color.float_bg_hit; fgRes = R.color.float_text_hit }
            score >= threshold - 0.15 -> { bgRes = R.color.float_bg_near; fgRes = R.color.float_text_near }
            else -> { bgRes = R.color.float_bg_idle; fgRes = R.color.float_text_idle }
        }
        val bgTo = getColor(bgRes)
        val fgTo = getColor(fgRes)
        if (floatTintBg == bgTo && floatTintFg == fgTo) return
        val bgFrom = floatTintBg ?: bgTo
        val fgFrom = floatTintFg ?: fgTo
        floatTintBg = bgTo
        floatTintFg = fgTo
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                floatBg?.setColor(blendColor(bgFrom, bgTo, f))
                tvScore?.setTextColor(blendColor(fgFrom, fgTo, f))
            }
            start()
        }
    }

    private fun blendColor(from: Int, to: Int, f: Float): Int {
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * f).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * f).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * f).toInt()
        return Color.rgb(r, g, b)
    }

    private fun showFloatingWindow() {
        // 悬浮球模式下不允许再叠加大窗，避免双窗口状态错乱
        if (isMiniMode) return
        if (floatingView != null) return
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "缺少悬浮窗权限，无法显示控制面板", Toast.LENGTH_LONG).show()
            return
        }
        // 重建悬浮窗后强制刷新一次分数显示
        lastScoreShown = -1.0
        // 坐标、边距、圆角一律用 dp：原来写的是像素值，换个屏幕密度悬浮条就变胖或变瘦
        val density = resources.displayMetrics.density
        // 固定「浅色半透明底 + 深色字」，刻意不跟随系统深浅色：
        // 深色底在壁纸上像一条难看的黑条，而且变色时分数会看不见。
        // 这里只建外形，实际颜色由 applyFloatTint() 在分数更新时按三档状态平滑过渡。
        val bgDrawable = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 100 * density
            setColor(getColor(R.color.float_bg_idle))
            // 覆盖层吃不到 elevation 的投影，用极淡的描边代替
            setStroke(maxOf(1, density.toInt()), 0x14000000)
        }
        floatBg = bgDrawable
        // 新窗口的底色是 idle 色，把三档缓存清掉：否则状态没变时 applyFloatTint 会直接 return，
        // 底色会一直停在灰色，要等下一次状态跳变才恢复
        floatTintBg = null
        floatTintFg = null
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = bgDrawable
            setPadding((14 * density).toInt(), (9 * density).toInt(), (14 * density).toInt(), (9 * density).toInt())
            gravity = Gravity.CENTER_VERTICAL
        }

        // 表情图标跟随当前惊讶/慵懒状态（从悬浮球恢复时保持同步）
        ivBingtang = ImageView(this).apply {
            setImageDrawable(ballDrawable(if (isShowingSurprised) R.drawable.bingtang_surprised else R.drawable.bingtang_lazy))
            // 表情收小到 30dp：分数才是这条窗首先要读的信息
            layoutParams = LinearLayout.LayoutParams((30 * density).toInt(), (30 * density).toInt()).apply {
                rightMargin = (9 * density).toInt()
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        // 分数：加粗、比表情更醒目。宽度按"100%"固定 ——
        // 否则 9% → 85% → 100% 时整条悬浮窗跟着一伸一缩，按钮位置也在跳。
        // 刻意不用 fontFeatureSettings="tnum"：实测部分 ROM（MIUI）上它会让文字整段不渲染，
        // 改用固定的最小宽度达到同样的"宽度不抖"效果
        tvScore = TextView(this).apply {
            text = "0%"; setTextColor(getColor(R.color.float_text_idle)); textSize = 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = paint.measureText("100%").toInt() + (2 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = (12 * density).toInt() }
        }
        // 图标化：表情 · 分数 · 暂停/继续 · 立刻识别一次 · 齿轮 · ⋯
        // 之前把框选/设置/隐藏/退出全摊成文字按钮，条子又长又臃肿；
        // 现在常用的三个动作做成图标，其余入口仍收在 ⋯ 菜单里
        btnStop = iconChip(if (isPaused) R.drawable.ic_play else R.drawable.ic_pause, density) { togglePause() }
        val btnRefresh = iconChip(R.drawable.ic_refresh, density) {
            // 立刻强制识别一次：静止画面下想马上确认目标在不在时用
            forceCheckOnce = true
            Toast.makeText(this, "正在识别…", Toast.LENGTH_SHORT).show()
        }
        // 齿轮直达控制中心：不用翻 ⋯ 菜单（⋯ 里也仍保留入口）
        val btnSettings = iconChip(R.drawable.ic_settings, density) { showSettingsMenuDialog() }
        val btnMore = chipButton("⋯", density) { showMoreMenu() }

        container.addView(ivBingtang); container.addView(tvScore)
        container.addView(btnStop); container.addView(btnRefresh)
        container.addView(btnSettings); container.addView(btnMore)

        // 外层横向滚动容器：内容按自然宽度测量，超出屏幕后可左右拖动查看
        val scrollView = FloatingScrollView(this).apply {
            isHorizontalScrollBarEnabled = false // 隐藏滚动条，美观
            // 去掉边缘光晕：悬浮窗上那圈浅色光斑很难看，也和整体观感不搭
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(
                container,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        // 沿用上一次的位置（可能来自悬浮球拖动），否则每次重建都跳回原点
        val keepX = params?.x ?: (50 * density).toInt()
        val keepY = params?.y ?: (100 * density).toInt()
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = keepX
            y = keepY
        }

        floatingView = scrollView

        // addView 兜底：视图已存在/窗口 token 失效等异常不致崩溃
        try {
            windowManager?.addView(scrollView, params!!)
        } catch (e: Exception) {
            Log.e("ScreenWatch", "添加悬浮窗失败", e)
            floatingView = null
            return
        }
        // Q 弹入场动画
        scrollView.alpha = 0f
        scrollView.scaleX = 0.8f
        scrollView.scaleY = 0.8f
        scrollView.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(300)
            .setInterpolator(android.view.animation.OvershootInterpolator(0.8f))
            .start()
    }

    /**
     * 悬浮窗的横向滚动容器。
     *
     * 不用 HorizontalScrollView + OnTouchListener 的原因：
     * 1) DOWN 被按钮等子控件消费时 OnTouchListener 收不到事件，横滑只能指望父类内部状态
     *    自行拦截，容易出现“第一次滑动无效、必须先在空白区域滑一次”的现象；
     * 2) 子视图按 MATCH_PARENT 测量会被视口宽度卡死，根本没有可滚动余量。
     * 这里改成自己在 onInterceptTouchEvent 判定方向、自己做 scrollBy，行为完全确定：
     * 横向拖动 = 滚动内容，纵向拖动或长按拖动 = 移动整个悬浮窗，点击仍然交给子控件。
     */
    private inner class FloatingScrollView(context: Context) : HorizontalScrollView(context) {
        private var downRawX = 0f
        private var downRawY = 0f
        private var lastRawX = 0f
        private var startWinX = 0
        private var startWinY = 0
        private var gesture = GESTURE_UNDECIDED
        private var longPressed = false
        private val lpHandler = Handler(Looper.getMainLooper())
        private val longPressRunnable = Runnable {
            longPressed = true
            gesture = GESTURE_VERTICAL
            vibrator.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE))
        }

        // 宽度不受视口限制，内容才能超出屏幕形成真正的滚动
        override fun measureChild(child: View, parentWidthMeasureSpec: Int, parentHeightMeasureSpec: Int) {
            child.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                getChildMeasureSpec(parentHeightMeasureSpec, paddingTop + paddingBottom, child.layoutParams.height)
            )
        }

        override fun measureChildWithMargins(
            child: View, parentWidthMeasureSpec: Int, widthUsed: Int,
            parentHeightMeasureSpec: Int, heightUsed: Int
        ) {
            val lp = child.layoutParams as ViewGroup.MarginLayoutParams
            child.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                getChildMeasureSpec(
                    parentHeightMeasureSpec,
                    paddingTop + paddingBottom + lp.topMargin + lp.bottomMargin + heightUsed,
                    lp.height
                )
            )
        }

        private fun updateGesture(ev: MotionEvent) {
            if (longPressed) gesture = GESTURE_VERTICAL
            if (gesture != GESTURE_UNDECIDED) return
            val dx = ev.rawX - downRawX
            val dy = ev.rawY - downRawY
            if (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) {
                lpHandler.removeCallbacks(longPressRunnable)
                gesture = if (Math.abs(dx) > Math.abs(dy)) GESTURE_HORIZONTAL else GESTURE_VERTICAL
            }
        }

        private fun moveWindowBy(ev: MotionEvent) {
            params?.x = startWinX + (ev.rawX - downRawX).toInt()
            params?.y = startWinY + (ev.rawY - downRawY).toInt()
            params?.let { lp -> windowManager?.updateViewLayout(this, lp) }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX; downRawY = ev.rawY; lastRawX = ev.rawX
                    startWinX = params?.x ?: 0; startWinY = params?.y ?: 0
                    gesture = GESTURE_UNDECIDED
                    longPressed = false
                    lpHandler.removeCallbacks(longPressRunnable)
                    lpHandler.postDelayed(longPressRunnable, longPressTimeout)
                }
                MotionEvent.ACTION_MOVE -> {
                    updateGesture(ev)
                    // 方向一旦确定就接管本次手势（子控件会收到 CANCEL）
                    if (gesture != GESTURE_UNDECIDED) return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> lpHandler.removeCallbacks(longPressRunnable)
            }
            return false
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    // 没有子控件消费 DOWN 时事件直接到这里，所以这里也要判定一次方向
                    updateGesture(ev)
                    when (gesture) {
                        GESTURE_HORIZONTAL -> {
                            if (computeHorizontalScrollRange() > width) {
                                scrollBy((lastRawX - ev.rawX).toInt(), 0)
                            } else {
                                // 没有可滚动余量（内容没超出视口）时退化成整体平移，
                                // 保证任何机型上左右拖动都能看到被裁掉的内容
                                moveWindowBy(ev)
                            }
                            lastRawX = ev.rawX
                        }
                        GESTURE_VERTICAL -> moveWindowBy(ev)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lpHandler.removeCallbacks(longPressRunnable)
                    return true
                }
            }
            return true
        }
    }

    // 注意：这里只做“推迟”，真正的窗口操作在 doSwitchToMiniMode()。
    // 在自己窗口的点击回调里直接 removeView / addView 会卡住输入分发
    //（窗口事务要等这次触摸派发结束），这是点“隐藏”严重卡顿的根因。
    private fun switchToMiniMode() {
        if (floatingView == null || isMiniMode) return
        mainHandler.post { doSwitchToMiniMode() }
    }

    private fun doSwitchToMiniMode() {
        if (floatingView == null || isMiniMode) return
        val old = floatingView
        floatingView = null
        // 大窗已销毁，清掉视图引用，避免继续更新已移除的控件
        ivBingtang = null
        tvScore = null
        btnStop = null
        settingsDialog?.dismiss()
        try {
            windowManager?.removeView(old)
        } catch (e: Exception) { Log.e("ScreenWatch", "移除悬浮窗失败", e) }

        val density = resources.displayMetrics.density
        val size = (80 * density).toInt()
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val maxX = (screenW - size).coerceAtLeast(0)
        val maxY = (screenH - size).coerceAtLeast(0)

        val mini = ImageView(this).apply {
            setImageDrawable(ballDrawable(if (isShowingSurprised) R.drawable.bingtang_surprised else R.drawable.bingtang_lazy))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

        val miniParams = WindowManager.LayoutParams(
            size, size,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (params?.x ?: 100).coerceIn(0, maxX)
            y = (params?.y ?: 200).coerceIn(0, maxY)
        }

        var downRawX = 0f
        var downRawY = 0f
        var baseX = 0
        var baseY = 0
        var dragging = false

        // 悬浮球只做两件事：轻点展开、拖动移动。
        // 之前还挂了"长按暂停"，但 500ms 的判定阈值在点球时很容易误触发，
        // 一误触就静默暂停、看起来像"隐藏/展开之后识别坏了"，所以去掉。
        mini.setOnTouchListener(object : View.OnTouchListener {
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX; downRawY = event.rawY
                        baseX = miniParams.x; baseY = miniParams.y
                        dragging = false
                        v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start()
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        // 用系统 touchSlop：原来写死 10px，高分屏上轻微抖动就被判成拖拽，点击经常失效
                        if (!dragging && Math.hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                            dragging = true
                        }
                        if (dragging) {
                            // 限制在屏幕内，免得拖出屏幕后找不回来
                            miniParams.x = (baseX + dx.toInt()).coerceIn(0, maxX)
                            miniParams.y = (baseY + dy.toInt()).coerceIn(0, maxY)
                            windowManager?.updateViewLayout(v, miniParams)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                        if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                            expandFromMini(mini, miniParams)
                        }
                        return true
                    }
                }
                return false
            }
        })

        miniView = mini
        isMiniMode = true
        // addView 兜底：失败时退回大悬浮窗
        try {
            windowManager?.addView(mini, miniParams)
        } catch (e: Exception) {
            Log.e("ScreenWatch", "添加悬浮球失败", e)
            miniView = null
            isMiniMode = false
            showFloatingWindow()
            return
        }
        // 悬浮球成为唯一表情载体：登记引用并立刻对齐当前识别状态
        miniBall = mini
        applyBingtangExpression(isShowingSurprised)
        // 出场动画（暂停时落到半透明，一眼能看出还监不监控）
        val settled = if (isPaused) PAUSED_BALL_ALPHA else 1f
        mini.alpha = 0f
        mini.scaleX = 0.5f
        mini.scaleY = 0.5f
        mini.animate()
            .alpha(settled)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(250)
            .setInterpolator(android.view.animation.OvershootInterpolator(0.8f))
            .start()
    }

    // 单击悬浮球：展开回悬浮窗，并停在球当前的位置，而不是跳回旧坐标
    private fun expandFromMini(mini: View, miniParams: WindowManager.LayoutParams) {
        params?.let { it.x = miniParams.x; it.y = miniParams.y }
        mini.animate().alpha(0f).scaleX(0.5f).scaleY(0.5f).setDuration(180).withEndAction {
            mainHandler.post {
                miniView?.let { runCatching { windowManager?.removeView(it) } }
                miniView = null
                miniBall = null
                isMiniMode = false
                showFloatingWindow()
            }
        }.start()
    }


    private fun updateFloatingScore(score: Double) {
        if (kotlin.math.abs(score - lastScoreShown) >= 0.005 || privacyWarned) {
            lastScoreShown = score
            mainHandler.post {
                val tv = tvScore ?: return@post
                if (privacyWarned) {
                    // 画面被系统隐私保护屏蔽：把分数位改成一行灰字，不弹窗不推送
                    tv.text = "屏蔽中"
                    tv.setTextColor(getColor(R.color.text_tertiary))
                } else {
                    // 以百分数呈现，便于一眼看出离阈值还有多远。
                    // 颜色不在这里定：交给 applyFloatTint 按三档状态平滑过渡
                    tv.text = "${Math.round(score * 100)}%"
                    applyFloatTint(score, matcher?.threshold ?: 0.78)
                }
            }
        }
        // 纯文字模式的分数波动只来自 OCR 幻觉，禁用自动阈值调整，
        // 只使用按文本长度分级的固定阈值
        if (isAutoThresholdEnabled && matcher?.currentMode != ImageMatcher.MODE_TEXT) {
            recentScores.add(score)
            if (recentScores.size > 10) recentScores.removeAt(0)
            if (recentScores.size >= 5) {
                val maxScore = recentScores.maxOrNull() ?: 0.0; val minScore = recentScores.minOrNull() ?: 0.0
                if (maxScore - minScore > 0.15) {
                    val newThreshold = (maxScore + minScore) / 2.0
                    // 混合模式以文字分级阈值为下限；纯图像模式给一个噪声下限——
                    // 原先允许一路下探到 0，会把背景噪声分当成命中，目标不在屏幕上也会一直报警
                    val base = when (matcher?.currentMode) {
                        ImageMatcher.MODE_MIXED -> matcher?.textThreshold ?: 0.78
                        ImageMatcher.MODE_IMAGE -> IMAGE_THRESHOLD_FLOOR
                        else -> 0.0
                    }
                    val bounded = maxOf(newThreshold, base)
                    if (kotlin.math.abs(bounded - (matcher?.threshold ?: 0.78)) > 0.01) {
                        matcher?.threshold = bounded
                        Log.d("AutoThreshold", "自动调整阈值为: $bounded")
                    }
                }
            }
        }
        val threshold = matcher?.threshold ?: 0.78
        val shouldBeSurprised = score >= threshold
        if (shouldBeSurprised != isShowingSurprised) {
            isShowingSurprised = shouldBeSurprised
            applyBingtangExpression(shouldBeSurprised)
        }
    }

    // 大悬浮窗与收起后的悬浮球可能同时存在，表情必须一起切换
    private fun applyBingtangExpression(surprised: Boolean) {
        val res = if (surprised) R.drawable.bingtang_surprised else R.drawable.bingtang_lazy
        mainHandler.post {
            ivBingtang?.setImageDrawable(ballDrawable(res))
            miniBall?.setImageDrawable(ballDrawable(res))
        }
    }

    private fun showModeDialog() {
        val modes = arrayOf("纯图像匹配", "纯文字匹配", "混合匹配(图像+文字)")
        val current = if (currentMode in modes.indices) currentMode else 0

        fun switchTo(which: Int, text: String) {
            currentMode = which
            targetText = text
            matcher?.setMode(currentMode, targetText)
            Toast.makeText(this, "已切换到: ${modes[which]}", Toast.LENGTH_SHORT).show()
            backToSettingsMenu(settingsDialog)
        }

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        modes.forEachIndexed { i, name ->
            box.addView(cardOption(name, i == current) {
                if (i == ImageMatcher.MODE_IMAGE) {
                    switchTo(i, "")
                } else {
                    // 需要目标文字：先要一段输入，确认后才真正切换
                    val input = EditText(this).apply {
                        hint = "输入要识别的文字"
                        setText(targetText)
                        setTextColor(getColor(R.color.text_primary))
                    }
                    cardDialog("输入目标文字", input, listOf(
                        "取消" to { backToSettingsMenu(settingsDialog) },
                        "确定" to { switchTo(i, input.text.toString()) }
                    )).also {
                        settingsDialog = it
                        it.show()
                    }
                }
            })
        }
        val dialog = cardDialog(
            "识别模式",
            box,
            listOf("关闭" to { backToSettingsMenu(settingsDialog) })
        )
        settingsDialog = dialog
        bindBackToMenu(dialog)
        dialog.show()
    }

    // 控制中心：极简卡片风格，菜单项错落淡入
    private fun showSettingsMenuDialog() {
        val dp = resources.displayMetrics.density

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 24 * dp
                // 用主题资源色：写死白色会在深色模式下变成"白底配浅字"，看不清楚
                setColor(getColor(R.color.card_bg))
            }
            setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), (8 * dp).toInt())
        }

        // 标题与副标题用主题色：原来写死 #1A1A1A，深色模式下深字压在深色卡片上，标题直接看不见
        root.addView(TextView(this).apply {
            text = "设置"
            textSize = 20f; setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
        })
        root.addView(TextView(this).apply {
            text = "识别与提醒"
            textSize = 12f; setTextColor(getColor(R.color.text_secondary))
            setPadding(0, (2 * dp).toInt(), 0, (10 * dp).toInt())
        })

        var lastRow: LinearLayout? = null
        fun menuRow(title: String, value: String, onClick: () -> Unit): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                // 涟漪用正文色的 8% 透明度：深色模式下黑色涟漪等于没有
                val ink = getColor(R.color.text_primary)
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(Color.argb(0x14, Color.red(ink), Color.green(ink), Color.blue(ink))),
                    null,
                    // 涟漪遮罩也用主题色：写死白色会在深色模式下一划闪出一块白斑
                    android.graphics.drawable.ColorDrawable(getColor(R.color.card_bg))
                )
                setPadding(0, (16 * dp).toInt(), 0, (16 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                isClickable = true; isFocusable = true
                setOnClickListener { onClick() }
            }
            row.addView(TextView(this).apply {
                text = title; textSize = 15f
                setTextColor(getColor(R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            row.addView(TextView(this).apply {
                text = value; textSize = 13f
                setTextColor(getColor(R.color.text_secondary))
            })
            row.addView(TextView(this).apply {
                text = "  ›"; textSize = 14f; setTextColor(getColor(R.color.text_tertiary))
            })
            lastRow?.let { prev ->
                val divider = View(this).apply {
                    background = android.graphics.drawable.ColorDrawable(getColor(R.color.divider))
                    layoutParams = LinearLayout.LayoutParams(-1, Math.max(1, (0.6 * dp).toInt()))
                }
                root.addView(divider)
            }
            root.addView(row)
            lastRow = row
            return row
        }

        val currentModeName = when (currentMode) { ImageMatcher.MODE_TEXT -> "纯文字"; ImageMatcher.MODE_MIXED -> "混合"; else -> "纯图像" }
        menuRow("识别模式", currentModeName) { settingsDialog?.dismiss(); showModeDialog() }
        menuRow("匹配阈值", String.format("%.2f", matcher?.threshold ?: 0.78)) { settingsDialog?.dismiss(); showThresholdDialog() }
        menuRow("自动阈值", if (isAutoThresholdEnabled) "开" else "关") {
            isAutoThresholdEnabled = !isAutoThresholdEnabled
            settingsDialog?.dismiss()
            showSettingsMenuDialog()
        }
        menuRow("提醒音", "通道 · 设备 · 音量") { settingsDialog?.dismiss(); showAlertSettingsDialog() }
        menuRow("运行状态", "模板 · 缩放 · 得分") { settingsDialog?.dismiss(); showStatusDialog() }

        val d = AlertDialog.Builder(this).setView(root).create()
        d.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        d.window?.setBackgroundDrawableResource(android.R.color.transparent)
        d.window?.setDimAmount(0.25f)
        // 保证对话框能拿到按键焦点，返回键才会真的生效
        d.window?.setFlags(0, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        d.show()
        d.window?.setLayout((300 * dp).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)

        // 过渡动画：卡片淡入上浮，菜单项逐个错落滑入
        val items = (0 until root.childCount).map { root.getChildAt(it) }
        items.forEach { it.alpha = 0f; it.translationY = 14 * dp }
        root.alpha = 0f; root.scaleX = 0.96f; root.scaleY = 0.96f
        val decel = android.view.animation.DecelerateInterpolator(1.6f)
        root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).setInterpolator(decel).start()
        items.forEachIndexed { i, v ->
            v.animate().alpha(1f).translationY(0f)
                .setStartDelay(60L + i * 45L).setDuration(280).setInterpolator(decel).start()
        }
        settingsDialog = d
    }
    // 子设置页的返回：回到控制中心，而不是把整叠设置都关掉
    private fun backToSettingsMenu(dialog: AlertDialog?) {
        settingsDialog = null
        try { dialog?.dismiss() } catch (_: Exception) {}
        showSettingsMenuDialog()
    }

    // 让子设置页能响应系统返回键。悬浮窗类的对话框不显式处理时，返回键经常收不到
    private fun bindBackToMenu(dialog: AlertDialog) {
        dialog.window?.setFlags(0, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                backToSettingsMenu(dialog); true
            } else false
        }
    }

    // 子设置页左上角的"‹ 返回"：不依赖返回键，点一下就能回上一级
    private fun backRow(dp: Float, onClick: () -> Unit): TextView = TextView(this).apply {
        text = "‹ 返回"
        textSize = 13f
        setTextColor(getColor(R.color.primary))
        setPadding(0, 0, 0, (10 * dp).toInt())
        isClickable = true
        setOnClickListener { onClick() }
    }

    // 运行状态：识别不正常时，把这一页截图或点"复制"发出来，比口头描述有用得多
    private fun showStatusDialog() {
        val text = buildString {
            append(matcher?.statusText() ?: "匹配器未初始化")
            append("\n──────────────\n")
            append("采样间隔　活跃 ${activeIntervalMs} / 空闲 ${idleIntervalMs} / 当前 ${currentIntervalMs} ms\n")
            append("采集状态　").append(if (isPaused) "已暂停" else "运行中")
            append("　智能省电=").append(if (isSmartFrameRateEnabled) "开" else "关")
            append("　自动阈值=").append(if (isAutoThresholdEnabled) "开" else "关").append("\n")
            // 后台不受限是三个互不相通的开关（电池优化白名单 / AppOps 后台运行权限 / 待机分桶），
            // 只查白名单会在小米这类系统上误判 —— 用户把「省电策略」改成"无限制"后仍会显示未加入。
            // AppOps 只有 MODE_IGNORED 才算被真正禁止（没单独设置过时返回 MODE_DEFAULT，实测默认放行）。
            val nativeOk = try {
                (getSystemService(POWER_SERVICE) as? android.os.PowerManager)
                    ?.isIgnoringBatteryOptimizations(packageName) ?: false
            } catch (e: Exception) { false }
            val appOpsOk = try {
                val ops = getSystemService(APP_OPS_SERVICE) as? android.app.AppOpsManager
                val uid = android.os.Process.myUid()
                fun read(op: String): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ops?.unsafeCheckOpNoThrow(op, uid, packageName) ?: android.app.AppOpsManager.MODE_DEFAULT
                } else {
                    @Suppress("DEPRECATION")
                    ops?.checkOpNoThrow(op, uid, packageName) ?: android.app.AppOpsManager.MODE_DEFAULT
                }
                val r1 = read("android:run_in_background")
                val r2 = read("android:run_any_in_background")
                r1 != android.app.AppOpsManager.MODE_IGNORED && r1 != android.app.AppOpsManager.MODE_ERRORED &&
                    r2 != android.app.AppOpsManager.MODE_IGNORED && r2 != android.app.AppOpsManager.MODE_ERRORED
            } catch (e: Exception) { false }
            append("电池优化　").append(if (nativeOk) "已加入白名单" else "未加入白名单").append("\n")
            append("省电策略　").append(if (appOpsOk) "已允许后台运行" else "未允许后台运行（可能被系统清理）").append("\n")
            append("识别区域　").append(
                if (hasRegion) {
                    "已限定 ${((roiR - roiL) * 100).toInt()}%×${((roiB - roiT) * 100).toInt()}%（档位已加密）"
                } else {
                    "全屏"
                }
            ).append("\n")
            // 命中定位：用"最近一次成功定位"而不是"这一刻"——
            // 暂停会清掉命中标记，原来那一行在暂停后永远显示"无"，看不出任何东西
            append(matcher?.locateDiagnostics(SystemClock.elapsedRealtime()) ?: "命中定位　匹配器未初始化\n")
            // 命中框分层累计：哪一层的数字是 0，问题就在哪一层
            append("命中帧　确认命中 ").append(hitFrameCount).append(" 帧，其中带位置 ")
                .append(hitFrameWithPos).append(" 帧\n")
            append("命中框　").append(hitMarkNote).append("\n")
            append("框历史　显示 ").append(markShownCount).append(" 次（最近 ").append(agoText(markLastShownAt))
            markLastWin?.let { w ->
                append("，窗口 ").append(w.width()).append("×").append(w.height())
                    .append(" @").append(w.left).append(",").append(w.top)
            }
            append("）· 建窗 ").append(markAddCount).append(" 次 · 绘制 ").append(markDrawCount)
                .append(" 次（最近 ").append(agoText(markLastDrawAt)).append("）\n")
            append("画面　").append(if (privacyWarned) "被隐私保护屏蔽（全黑）" else "正常").append("\n")
            append("快速通道　本次会话跳过匹配 ").append(skippedFrames).append(" / ").append(totalFrames)
                .append(" 帧（画面未变时沿用上一帧判定）\n")
            // 最后到达的那一帧若是被节流丢掉的，而且之后再没来过新帧，眼下的判定就是基于更早的画面
            append("节流　间隔内丢弃 ").append(throttledFrames).append(" 帧；").append(
                if (lastThrottledAt > lastProcessedFrameAt) {
                    "最后一帧被丢弃（${agoText(lastThrottledAt)}），之后没有新帧 —— 当前判定基于更早的画面"
                } else {
                    "最后一帧已处理（${agoText(lastProcessedFrameAt)}）"
                }
            ).append("\n")
            append("耗时　采样等待 ").append(lastWaitMs).append("ms　帧间隔 ").append(lastFrameGapMs)
                .append("ms　提醒排队 ").append(hitQueueMs).append("ms　起播调用 ").append(alertPlayMs).append("ms\n")
            if (currentMode != ImageMatcher.MODE_IMAGE) {
                append("耗时　OCR ").append(OcrMatcher.lastCostMs).append("ms\n")
            }
            append("提醒　").append(
                when {
                    alertRunStart == 0L -> "待触发（提醒间隔 ${alertRepeatMs}ms，上限 ${ALERT_RUN_LIMIT_MS / 1000} 秒）"
                    SystemClock.elapsedRealtime() - alertRunStart >= ALERT_RUN_LIMIT_MS ->
                        "已连续提醒 ${ALERT_RUN_LIMIT_MS / 1000} 秒并静音，目标消失后自动恢复"
                    else -> "已连续提醒 ${(SystemClock.elapsedRealtime() - alertRunStart) / 1000} 秒"
                }
            )
        }
        // 用统一的卡片式对话框，而不是系统 AlertDialog 的直角文本样式
        val dialog = cardDialog(
            "运行状态",
            cardRowsFromText(text),
            listOf(
                "复制" to {
                    try {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("ScreenWatch", text))
                        Toast.makeText(this, "已复制运行状态", Toast.LENGTH_SHORT).show()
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

    // 提醒音设置：与控制中心同风格的极简表单
    private fun showAlertSettingsDialog() {
        val dp = resources.displayMetrics.density
        val prefs = getSharedPreferences("alert_settings", MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 24 * dp
                // 用主题资源色：写死白色会在深色模式下变成"白底配浅字"，看不清楚
                setColor(getColor(R.color.card_bg))
            }
            setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), (20 * dp).toInt())
        }

        root.addView(backRow(dp) { backToSettingsMenu(settingsDialog) })
        // 这一页原来全是写死的深灰/黑：深色模式下标题、单选项文字、保存按钮全都融进了深色卡片。
        // 一律改用主题资源色。
        root.addView(TextView(this).apply {
            text = "提醒音"
            textSize = 20f; setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
        })
        root.addView(TextView(this).apply {
            text = "通道 · 设备 · 音量"
            textSize = 12f; setTextColor(getColor(R.color.text_secondary))
            setPadding(0, (2 * dp).toInt(), 0, (14 * dp).toInt())
        })

        fun sectionLabel(text: String) = root.addView(TextView(this).apply {
            this.text = text; textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, (14 * dp).toInt(), 0, (6 * dp).toInt())
        })

        // 声音通道
        sectionLabel("声音通道")
        val channelGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbAlarm = RadioButton(this).apply { text = "闹钟"; textSize = 14f; setTextColor(getColor(R.color.text_primary)) }
        val rbMedia = RadioButton(this).apply { text = "媒体"; textSize = 14f; setTextColor(getColor(R.color.text_primary)) }
        channelGroup.addView(rbAlarm); channelGroup.addView(rbMedia)
        (if (prefs.getBoolean("usage_is_alarm", true)) rbAlarm else rbMedia).isChecked = true
        root.addView(channelGroup)

        // 播放设备
        sectionLabel("播放设备")
        val outputOptions = arrayOf("跟随系统", "仅手机扬声器", "仅耳机", "手机和耳机同响")
        val outputGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val outputButtons = outputOptions.map { RadioButton(this).apply { text = it; textSize = 14f; setTextColor(getColor(R.color.text_primary)) } }
        outputButtons.forEach { outputGroup.addView(it) }
        outputButtons[prefs.getInt("output_mode", 0)].isChecked = true
        root.addView(outputGroup)
        // 服务里没有应用主题，单选圈默认是系统的青色：统一成主色（选中）/ 三级文字色（未选）
        val radioTint = android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(getColor(R.color.primary), getColor(R.color.text_tertiary))
        )
        (outputButtons + rbAlarm + rbMedia).forEach { it.buttonTintList = radioTint }

        // 音量
        sectionLabel("音量")
        val volText = TextView(this).apply {
            text = "${prefs.getInt("volume", 100)}%"; textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
            gravity = Gravity.END
        }
        val volSeek = SeekBar(this).apply {
            max = 100; progress = prefs.getInt("volume", 100)
            val accent = android.content.res.ColorStateList.valueOf(getColor(R.color.primary))
            progressTintList = accent
            thumbTintList = accent
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) { volText.text = "$progress%" }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(volSeek); root.addView(volText)

        // 保存按钮
        val btnSave = TextView(this).apply {
            text = "保存"; textSize = 15f; gravity = Gravity.CENTER
            setTypeface(null, android.graphics.Typeface.BOLD)
            // 主色实心按钮（与主界面「开始监控」同一种写法），深浅模式都清楚
            setTextColor(getColor(R.color.on_primary))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 14 * dp; setColor(getColor(R.color.primary))
            }
            layoutParams = LinearLayout.LayoutParams(-1, (46 * dp).toInt()).apply { topMargin = (20 * dp).toInt() }
            isClickable = true
            setOnClickListener {
                prefs.edit()
                    .putBoolean("usage_is_alarm", rbAlarm.isChecked)
                    .putInt("output_mode", outputButtons.indexOfFirst { it.isChecked }.coerceAtLeast(0))
                    .putInt("volume", volSeek.progress)
                    .apply()
                preloadAlertSound()
                Toast.makeText(this@ScreenCaptureService, "提醒音设置已保存", Toast.LENGTH_SHORT).show()
                backToSettingsMenu(settingsDialog)
            }
        }
        root.addView(btnSave)

        val dialog = AlertDialog.Builder(this).setView(root).create()
        settingsDialog = dialog
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.25f)
        bindBackToMenu(dialog)
        dialog.show()
        dialog.window?.setLayout((300 * dp).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)

        // 与控制中心一致的过渡动画
        val items = (0 until root.childCount).map { root.getChildAt(it) }
        items.forEach { it.alpha = 0f; it.translationY = 14 * dp }
        root.alpha = 0f; root.scaleX = 0.96f; root.scaleY = 0.96f
        val decel = android.view.animation.DecelerateInterpolator(1.6f)
        root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).setInterpolator(decel).start()
        items.forEachIndexed { i, v ->
            v.animate().alpha(1f).translationY(0f)
                .setStartDelay(50L + i * 35L).setDuration(280).setInterpolator(decel).start()
        }
    }

    private fun showThresholdDialog() {
        val current = matcher?.threshold ?: 0.78
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.toString())
            setTextColor(getColor(R.color.text_primary))
            hint = "0.1 - 1.0"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@ScreenCaptureService).apply {
                text = "数值越高越严格：只认更像目标的画面，误报更少但可能漏掉。"
                textSize = 12.5f
                setTextColor(getColor(R.color.text_secondary))
                setPadding(0, 0, 0, (10 * resources.displayMetrics.density).toInt())
            })
            addView(input)
        }
        val dialog = cardDialog(
            "匹配阈值",
            box,
            listOf(
                "取消" to { backToSettingsMenu(settingsDialog) },
                "确定" to {
                    input.text.toString().toDoubleOrNull()?.let {
                        if (it in 0.1..1.0) matcher?.threshold = it
                    }
                    backToSettingsMenu(settingsDialog)
                }
            )
        )
        settingsDialog = dialog
        bindBackToMenu(dialog)
        dialog.show()
    }

    // 预加载提示音：prepareAsync 后台准备；按用户配置创建一个或多个播放器
    private fun releaseAlertPlayers() {
        alertPlayers.forEach { try { it.release() } catch (_: Exception) {} }
        alertPlayers.clear()
        rulePlayers.values.forEach { try { it.release() } catch (_: Exception) {} }
        rulePlayers.clear()
    }

    private fun isWiredHeadsetOn(): Boolean {
        val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
        return am.isWiredHeadsetOn || am.isBluetoothA2dpOn
    }

    private fun preloadAlertSound() {
        releaseAlertPlayers()
        val prefs = getSharedPreferences("alert_settings", MODE_PRIVATE)
        alertUsageIsAlarm = prefs.getBoolean("usage_is_alarm", true)
        alertOutputMode = prefs.getInt("output_mode", 0)
        alertVolume = prefs.getInt("volume", 100)

        val mp3 = File(filesDir, "custom_alert.mp3")
        val usage = if (alertUsageIsAlarm) android.media.AudioAttributes.USAGE_ALARM else android.media.AudioAttributes.USAGE_MEDIA
        val contentType = android.media.AudioAttributes.CONTENT_TYPE_MUSIC
        val audioMgr = getSystemService(AUDIO_SERVICE) as android.media.AudioManager

        fun findHeadset(): android.media.AudioDeviceInfo? {
            val devs = audioMgr.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
            return devs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET }
                ?: devs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        }

        fun newPlayer(deviceType: Int?, source: File?): MediaPlayer {
            val p = MediaPlayer()
            p.setAudioAttributes(android.media.AudioAttributes.Builder().setContentType(contentType).setUsage(usage).build())
            when {
                // 该模板有自己的提示音就用它；否则回落到全局提示音，再没有就用系统闹铃
                source != null && source.exists() -> p.setDataSource(source.absolutePath)
                mp3.exists() -> p.setDataSource(mp3.absolutePath)
                else -> p.setDataSource(this, android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM))
            }
            p.setOnCompletionListener { it.pause(); it.seekTo(0) }
            // 还没 prepare 完就 start 会抛异常。原来在异常里同步补一次 prepare()，
            // 那是主线程阻塞调用（响铃资源可能要几百毫秒），第一声警报就慢在这里。
            // 改成"准备好就立刻播"，不阻塞任何线程。
            p.setOnPreparedListener { mp ->
                if (playAlertWhenReady) {
                    playAlertWhenReady = false
                    try { mp.seekTo(0); mp.start() } catch (e: Exception) { Log.e("ScreenWatch", "提示音起播失败", e) }
                }
            }
            p.setVolume(alertVolume / 100f, alertVolume / 100f)
            // API 28+ 支持 setPreferredDevice 指定输出设备；低版本只能跟随系统路由
            if (deviceType != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                audioMgr.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type == deviceType }?.let { p.setPreferredDevice(it) }
            }
            p.prepareAsync()
            return p
        }

        when {
            alertOutputMode == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.P -> {
                // 跟随系统：按通道类型创建单个播放器
                alertPlayers.add(newPlayer(null, null))
            }
            alertOutputMode == 1 -> {
                // 仅手机扬声器
                alertPlayers.add(newPlayer(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, null))
            }
            alertOutputMode == 2 -> {
                // 仅耳机（有线优先，蓝牙次之）
                alertPlayers.add(newPlayer(findHeadset()?.type, null))
            }
            else -> {
                // 手机+耳机同响：两个播放器各自指定设备
                alertPlayers.add(newPlayer(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, null))
                findHeadset()?.let { alertPlayers.add(newPlayer(it.type, null)) }
            }
        }

        // 每条规则如果配了自己的提示音，单独建一个播放器（它不进全局列表，
        // 否则会被当成"全局音"一起播）。命中哪个模板就播哪个，互不叠加。
        try {
            TemplateStore.load(this).forEach { rule ->
                val f = rule.soundPath?.let { File(it) }
                if (f != null && f.exists()) {
                    val dev = if (alertOutputMode == 1) android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else null
                    rulePlayers[rule.id] = newPlayer(dev, f)
                }
            }
        } catch (e: Exception) {
            Log.e("ScreenWatch", "加载模板专属提示音失败", e)
        }
    }

    /**
     * 提醒的节拍器。
     *
     * 实测：虚拟显示在画面静止时几乎不产生新帧 —— 采样间隔设 200ms，实测帧间隔却有 1462ms
     * （约 0.7 fps）。而提醒原来是"挂在帧上"的（每来一帧才有机会响一次），
     * 于是帧不来就不响：表现就是"第一次警报延迟"（等第二帧确认）与"警报断断续续"。
     * 目标确认在屏幕上后，改由这个定时器稳定重复；帧只负责判定命中与否。
     */
    private val alertTicker = object : Runnable {
        override fun run() {
            alertTickerRunning = false
            // 以"最近一次命中"为准，并留出容差：短暂的单帧抖动不该掐断提醒
            val fresh = SystemClock.elapsedRealtime() - lastHitAt <= ALERT_KEEP_MS
            if (!fresh || isPaused || !isScreenOn()) {
                if (!isScreenOn()) { isTargetPresent = false; stopAlertSound() }
                return
            }
            triggerAlert()
            if (SystemClock.elapsedRealtime() - lastHitAt <= ALERT_KEEP_MS && !isPaused && isScreenOn()) {
                alertTickerRunning = true
                mainHandler.postDelayed(this, alertRepeatMs)
            }
        }
    }

    private fun startAlertTicker() {
        if (alertTickerRunning) return
        alertTickerRunning = true
        mainHandler.post(alertTicker)                        // 立即响一次，随后按节拍重复
    }

    private fun stopAlertTicker() {
        alertTickerRunning = false
        mainHandler.removeCallbacks(alertTicker)
    }

    private fun triggerAlert() {
        val requestedAt = SystemClock.elapsedRealtime()
        mainHandler.post {
            if (isPaused) return@post
            hitQueueMs = SystemClock.elapsedRealtime() - requestedAt
            val now = SystemClock.elapsedRealtime()
            if (alertRunStart == 0L) alertRunStart = now
            // 保险：连续提醒累计到上限就停手，等目标消失（或手动恢复）后重新计时。
            // 既满足"目标持续存在时持续提醒"，又不会出现早期反馈过的"一直警报一直响"。
            if (now - alertRunStart >= ALERT_RUN_LIMIT_MS) return@post
            // 只在"当前没在响"时才续播 —— 让节奏跟随提示音自身的时长：
            // 5 秒长铃声会连着响（近乎连续），0.3 秒短提示音则变成"响一下、停约 0.6 秒"的规律警报，
            // 而不是被固定节拍打断或漏掉。
            // 复用预加载播放器，命中即播
            val playAt = SystemClock.elapsedRealtime()
            var restarted = false
            // 命中哪个模板就播哪个模板的专属提示音；没配专属音才用全局提示音。
            // 换模板时先把别的模板的音停掉，避免两个音叠在一起。
            val hitRule = matcher?.lastHitRuleId
            if (hitRule != null) {
                rulePlayers.forEach { (id, p) ->
                    if (id != hitRule) {
                        try { if (p.isPlaying) { p.pause(); p.seekTo(0) } } catch (_: Exception) {}
                    }
                }
            }
            val players = rulePlayers[hitRule]?.let { listOf(it) } ?: alertPlayers
            for (p in players) {
                try {
                    if (!p.isPlaying) { p.seekTo(0); p.start(); restarted = true }
                } catch (e: Exception) {
                    // 还没准备好：交给 setOnPreparedListener 在准备好的瞬间播，不要同步 prepare
                    playAlertWhenReady = true
                }
            }
            alertPlayMs = SystemClock.elapsedRealtime() - playAt
            // 震动只在"这一轮真的起播了"时给，否则节拍器每 0.6 秒都会震一次，太吵
            if (restarted) {
                val pattern = longArrayOf(0, 400, 200, 400)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
                else @Suppress("DEPRECATION") vibrator.vibrate(pattern, -1)
            }
        }
    }

    // 从最近任务划掉应用时彻底结束：避免“后台怎么都杀不掉”，也避免被系统反复拉起
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopWith("从最近任务划掉")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopAlertTicker()
        mainHandler.removeCallbacks(diagHeartbeat)
        // 走到这里就是"正常结束"；具体哪条路径由 stopWith 记下（被系统强杀时根本到不了这里）
        if (isRunning) {
            try { Diagnostics.sessionEnd(this, endReason ?: "服务被结束（原因未记录）") } catch (_: Exception) {}
        }
        isRunning = false
        // 进行中的那条命中记录补上时长；已排队的落盘任务做完再结束线程
        closeHitRecord()
        evidenceExecutor.shutdown()
        // 走到这里说明是"正常结束"（用户点停止、划掉最近任务、或录屏授权被撤销）；
        // 被系统强杀时不会执行 onDestroy，标志会残留，用于下次启动时提示。
        try {
            getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
                .putBoolean("monitoring", false).apply()
        } catch (e: Exception) {
            Log.e("ScreenWatch", "清除监控标志失败", e)
        }
        releaseAlertPlayers()
        try { settingsDialog?.dismiss() } catch (_: Exception) {}
        miniBall = null
        reader?.close()
        projection?.stop()
        matcher?.release()
        imageThread.quitSafely()
        floatingView?.let { windowManager?.removeView(it) }
        miniView?.let { windowManager?.removeView(it) } // 清理悬浮球
        removeRegionPicker()
        removeRegionHint()
        removeHitMark()
        // 位图交给 GC 回收即可，不主动 recycle：视图可能还在最后几帧里绘制它
        ballBitmaps.clear()
        btnStop = null
        lastSmallGray?.release()
        try {
            displayListener?.let { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(it) }
        } catch (e: Exception) {
            Log.e("ScreenWatch", "注销显示变化监听失败", e)
        }
        virtualDisplay?.release()
        super.onDestroy()
    }
    override fun onBind(intent: Intent?) = null
}