package com.example.screenwatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCaptureService : Service() {
    companion object {
        private const val CH_ID = "screen_watch"
        private const val FG_ID = 1
        private const val MIN_ACTIVE_INTERVAL_MS = 200L
        private const val MIN_IDLE_INTERVAL_MS = 1000L
        private const val DEFAULT_ACTIVE_INTERVAL_MS = 500L
        private const val DEFAULT_IDLE_INTERVAL_MS = 2000L

        // 采集宽度上限：匹配基准就是 1080，超过它纯属浪费拷贝与转换开销（平板尤其明显）
        private const val CAPTURE_MAX_WIDTH = 1080

        // 候选命中（已过阈值、还在连击确认）时的复查间隔
        private const val VERIFY_INTERVAL_MS = 150L

        // 沿用"命中"结论的最长时间：超过就强制真跑一次，避免旧命中一直沿用下去
        private const val HIT_REUSE_MAX_MS = 2500L

        private const val GESTURE_UNDECIDED = 0
        private const val GESTURE_HORIZONTAL = 1
        private const val GESTURE_VERTICAL = 2

        // 暂停时悬浮球的透明度：不展开窗口也能一眼看出监控是否还在跑
        private const val PAUSED_BALL_ALPHA = 0.45f
        private const val NOTIFY_RUNNING = "识别中 · 点“停止监控”结束"

        // 连续多少帧全黑才提示（避免正常黑屏一闪就弹提示）
        private const val BLACK_FRAMES_TO_WARN = 6

        // 纯图像模式自动阈值不得低于此值：否则阈值会跟着背景噪声一路下探
        private const val IMAGE_THRESHOLD_FLOOR = 0.55

        const val ACTION_STOP = "com.example.screenwatch.STOP"

        // 供界面判断监控是否已在运行，避免再次申请录屏把正在跑的会话顶掉
        @Volatile
        var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var imageThread: HandlerThread
    private lateinit var imageHandler: Handler
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null

    // 当前采集尺寸与虚拟显示句柄：主线程写、图像线程读（handleFrame 用它丢弃旧尺寸的在途帧）
    @Volatile private var captureWidth = 0
    @Volatile private var captureHeight = 0
    private var virtualDisplay: VirtualDisplay? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    @Volatile private var matcher: MultiMatcher? = null
    private var lastCheck = 0L

    // 拆解后的职责协作者（留证、提醒音、命中与区域覆盖层、悬浮对话框）
    private lateinit var evidenceRecorder: HitEvidenceRecorder
    private lateinit var alertController: AlertAudioController
    private lateinit var hitOverlay: HitMarkOverlayController
    private lateinit var dialogs: OverlayDialogsController

    @Volatile private var lastHitAt = 0L
    @Volatile private var lastGoodHitRects: List<Rect> = emptyList()
    @Volatile private var hitFrameCount = 0
    @Volatile private var hitFrameWithPos = 0

    // 快速通道与节流诊断统计
    private var skippedFrames = 0L
    private var totalFrames = 0L
    @Volatile private var throttledFrames = 0L
    @Volatile private var lastThrottledAt = 0L
    @Volatile private var lastProcessedFrameAt = 0L
    private var lastWaitMs = 0L
    private var lastFrameGapMs = 0L
    private var lastFrameAt = 0L

    private var screenOffSkipped = false

    // 识别区域（ROI）：比例坐标 + 是否启用。全屏时 hasRegion=false
    private var hasRegion = false
    private var roiL = 0f
    private var roiT = 0f
    private var roiR = 1f
    private var roiB = 1f

    private var lastRealHitAt = 0L

    // 悬浮控制条与悬浮球视图状态
    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var tvScore: TextView? = null
    private var ivBingtang: ImageView? = null
    private var btnStop: ImageView? = null
    private var floatBg: GradientDrawable? = null
    private var floatTintBg: Int? = null
    private var floatTintFg: Int? = null
    @Volatile private var forceCheckOnce = false
    private val ballBitmaps = HashMap<Int, Bitmap>()
    private var params: WindowManager.LayoutParams? = null
    private var lastScoreShown = -1.0
    private var isShowingSurprised = false

    private val vibrator by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as Vibrator
        }
    }

    private var currentMode = ImageMatcher.MODE_IMAGE
    private var targetText = ""

    private var miniView: View? = null
    private var miniBall: ImageView? = null
    private var isMiniMode = false

    private var isAutoThresholdEnabled = false
    private val recentScores = mutableListOf<Double>()
    private var isSmartFrameRateEnabled = false
    private var isTargetPresent = false
    private var isPaused = false
    private var activeIntervalMs = DEFAULT_ACTIVE_INTERVAL_MS
    private var idleIntervalMs = DEFAULT_IDLE_INTERVAL_MS
    private var currentIntervalMs = DEFAULT_ACTIVE_INTERVAL_MS

    private var hitMarkerEnabled = true
    private var parallelThreads = 1

    private var lastSmallGray: Mat? = null
    private val frameDiffThreshold = 0.002
    private val diffPixelThreshold = 20.0
    private var blackFrames = 0
    private var privacyWarned = false

    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }
    private val longPressTimeout by lazy { ViewConfiguration.getLongPressTimeout().toLong() }

    private var endReason: String? = null

    private val diagHeartbeat = object : Runnable {
        override fun run() {
            try { Diagnostics.heartbeat(this@ScreenCaptureService) } catch (_: Exception) {}
            mainHandler.postDelayed(this, 30_000L)
        }
    }

    private fun stopWith(reason: String) {
        if (endReason == null) endReason = reason
        stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        Diagnostics.installCrashHandler(this)
        if (!OpenCVLoader.initLocal()) Log.e("ScreenWatch", "OpenCV 初始化失败")
        imageThread = HandlerThread("ImageProcess").also { it.start() }
        imageHandler = Handler(imageThread.looper)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        evidenceRecorder = HitEvidenceRecorder(this)
        alertController = AlertAudioController(
            context = this,
            mainHandler = mainHandler,
            vibrator = vibrator,
            isPausedProvider = { isPaused },
            isScreenOnProvider = { isScreenOn() },
            lastHitAtProvider = { lastHitAt },
            lastHitRuleIdProvider = { matcher?.lastHitRuleId },
            onScreenOffStop = { isTargetPresent = false }
        )
        hitOverlay = HitMarkOverlayController(
            context = this,
            mainHandler = mainHandler,
            windowManagerProvider = { windowManager },
            realScreenSizeProvider = { realScreenSize() },
            captureSizeProvider = { Pair(captureWidth, captureHeight) },
            currentRegionRectProvider = { w, h -> currentRegionRect(w, h) },
            isHitMarkerEnabled = { hitMarkerEnabled },
            onRegionUpdated = {
                applyRegionChange()
                syncRegionOutline()
            },
            onBeforeRegionPick = { dialogs.dismiss() }
        )
        dialogs = OverlayDialogsController(this, createDialogHost())

        val ch = NotificationChannel(CH_ID, "屏幕监控", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun createDialogHost(): OverlayDialogHost = object : OverlayDialogHost {
        override val hasRegion: Boolean get() = this@ScreenCaptureService.hasRegion
        override var hitMarkerEnabled: Boolean
            get() = this@ScreenCaptureService.hitMarkerEnabled
            set(value) { this@ScreenCaptureService.hitMarkerEnabled = value }
        override var currentMode: Int
            get() = this@ScreenCaptureService.currentMode
            set(value) { this@ScreenCaptureService.currentMode = value }
        override var targetText: String
            get() = this@ScreenCaptureService.targetText
            set(value) { this@ScreenCaptureService.targetText = value }
        override var isAutoThresholdEnabled: Boolean
            get() = this@ScreenCaptureService.isAutoThresholdEnabled
            set(value) { this@ScreenCaptureService.isAutoThresholdEnabled = value }
        override val currentThreshold: Double
            get() = matcher?.threshold ?: 0.78

        override fun reloadRegion() = loadRegion()
        override fun startRegionPick() = hitOverlay.startRegionPick()
        override fun restoreFullscreenRegion() {
            getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
                .putBoolean("roi_enabled", false).apply()
            applyRegionChange()
            syncRegionOutline()
        }
        override fun onHitMarkerToggled(enabled: Boolean) {
            getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
                .putBoolean("hit_marker", enabled).apply()
            if (!enabled) hitOverlay.removeHitMark()
        }
        override fun switchToMiniMode() = this@ScreenCaptureService.switchToMiniMode()
        override fun requestExit(reason: String) {
            mainHandler.post { stopWith(reason) }
        }
        override fun applyMode(mode: Int, text: String) {
            this@ScreenCaptureService.currentMode = mode
            this@ScreenCaptureService.targetText = text
            matcher?.setMode(mode, text)
        }
        override fun updateThreshold(value: Double) {
            matcher?.threshold = value
        }
        override fun onAlertSettingsSaved() {
            alertController.preload()
        }
        override fun buildStatusText(): String = buildRuntimeStatusText()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopWith("通知栏「停止监控」")
            return START_NOT_STICKY
        }

        startForeground(FG_ID, buildNotification(NOTIFY_RUNNING))

        isAutoThresholdEnabled = intent?.getBooleanExtra("auto_threshold", true) ?: true
        isSmartFrameRateEnabled = intent?.getBooleanExtra("smart_frame_rate", false) ?: false
        alertController.alertRepeatMs = (
            intent?.getLongExtra("alert_repeat_ms", AlertAudioController.DEFAULT_ALERT_REPEAT_MS)
                ?: AlertAudioController.DEFAULT_ALERT_REPEAT_MS
            ).coerceIn(AlertAudioController.MIN_ALERT_REPEAT_MS, AlertAudioController.MAX_ALERT_REPEAT_MS)
        hitMarkerEnabled = getSharedPreferences("recognition_prefs", MODE_PRIVATE)
            .getBoolean("hit_marker", true)
        parallelThreads = (intent?.getIntExtra("parallel_threads", 1) ?: 1).coerceIn(1, 4)

        activeIntervalMs = (intent?.getLongExtra("active_interval_ms", DEFAULT_ACTIVE_INTERVAL_MS) ?: DEFAULT_ACTIVE_INTERVAL_MS)
            .coerceIn(MIN_ACTIVE_INTERVAL_MS, 10_000L)
        idleIntervalMs = (intent?.getLongExtra("idle_interval_ms", DEFAULT_IDLE_INTERVAL_MS) ?: DEFAULT_IDLE_INTERVAL_MS)
            .coerceAtLeast(maxOf(MIN_IDLE_INTERVAL_MS, activeIntervalMs + 100L))
        currentIntervalMs = activeIntervalMs

        showFloatingWindow()
        mainHandler.postDelayed({ syncRegionOutline() }, 700)

        try { alertController.preload() } catch (e: Exception) { Log.e("ScreenWatch", "预加载提醒音失败", e) }

        currentMode = intent?.getIntExtra("mode", ImageMatcher.MODE_IMAGE) ?: ImageMatcher.MODE_IMAGE
        targetText = intent?.getStringExtra("target_text") ?: ""
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        loadRegion()
        matcher = buildMatcher()
        matcher?.setMode(currentMode, targetText)
        if (currentMode != ImageMatcher.MODE_TEXT) {
            when {
                matcher?.hasUsableTemplate != true ->
                    Toast.makeText(this, "模板图无法用于匹配（太小、太细或格式不支持），请重新选择", Toast.LENGTH_LONG).show()
                matcher?.isDegenerateTemplate == true ->
                    Toast.makeText(this, "模板图几乎是纯色，匹配分数会恒为满分，建议换一张有文字/纹理的图", Toast.LENGTH_LONG).show()
            }
        }

        val mgr = getSystemService(MediaProjectionManager::class.java)
        val mp = try {
            mgr.getMediaProjection(code, data)
        } catch (e: Exception) {
            Log.e("ScreenWatch", "获取录屏会话失败", e)
            null
        }
        if (mp == null) {
            Toast.makeText(this, "录屏授权已失效，请重新开始监控", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopWith("录屏被系统结束（授权撤销、锁屏策略或其他应用抢占）")
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                super.onCapturedContentResize(width, height)
                val (w, h) = limitCaptureSize(width, height)
                rebuildCapture(w, h)
            }
        }, mainHandler)

        val dm = resources.displayMetrics
        val (capW, capH) = screenCaptureSize()
        captureWidth = capW
        captureHeight = capH
        val r = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        reader = r
        r.setOnImageAvailableListener({ ir -> handleFrame(ir) }, imageHandler)

        virtualDisplay = mp.createVirtualDisplay(
            "screen-watch", captureWidth, captureHeight, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, mainHandler
        )

        try {
            val displayManager = getSystemService(DisplayManager::class.java)
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId != Display.DEFAULT_DISPLAY) return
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
        try { Diagnostics.sessionStart(this) } catch (e: Exception) { Log.e("ScreenWatch", "诊断会话开始失败", e) }
        mainHandler.removeCallbacks(diagHeartbeat)
        mainHandler.postDelayed(diagHeartbeat, 30_000L)
        try {
            getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
                .putBoolean("monitoring", true).apply()
        } catch (e: Exception) {
            Log.e("ScreenWatch", "写入监控标志失败", e)
        }
        return START_NOT_STICKY
    }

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

    private fun syncRegionOutline() {
        mainHandler.post {
            loadRegion()
            if (hasRegion) hitOverlay.showRegionHint(0L) else hitOverlay.removeRegionHint()
        }
    }

    private fun loadRegion() {
        val p = getSharedPreferences("recognition_prefs", MODE_PRIVATE)
        hasRegion = p.getBoolean("roi_enabled", false)
        roiL = p.getFloat("roi_l", 0f).coerceIn(0f, 1f)
        roiT = p.getFloat("roi_t", 0f).coerceIn(0f, 1f)
        roiR = p.getFloat("roi_r", 1f).coerceIn(0f, 1f)
        roiB = p.getFloat("roi_b", 1f).coerceIn(0f, 1f)
        if (roiR - roiL < 0.05f || roiB - roiT < 0.05f) hasRegion = false
    }

    private fun currentRegionRect(w: Int, h: Int): Rect? {
        if (!hasRegion || w <= 0 || h <= 0) return null
        val l = (roiL * w).toInt().coerceIn(0, w - 32)
        val t = (roiT * h).toInt().coerceIn(0, h - 32)
        val r = (roiR * w).toInt().coerceIn(l + 32, w)
        val b = (roiB * h).toInt().coerceIn(t + 32, h)
        return Rect(l, t, r, b)
    }

    @Suppress("DEPRECATION")
    private fun realScreenSize(): Point {
        val p = Point()
        try { windowManager?.defaultDisplay?.getRealSize(p) } catch (_: Exception) {}
        if (p.x <= 0 || p.y <= 0) {
            val dm = resources.displayMetrics
            p.set(dm.widthPixels, dm.heightPixels)
        }
        return p
    }

    private fun isScreenOn(): Boolean {
        return try {
            (getSystemService(POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
        } catch (_: Exception) {
            true
        }
    }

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

    private fun rebuildCapture(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == captureWidth && height == captureHeight) return
        val vd = virtualDisplay ?: return
        captureWidth = width
        captureHeight = height
        mainHandler.post {
            try {
                val old = reader
                val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
                r.setOnImageAvailableListener({ ir -> handleFrame(ir) }, imageHandler)
                vd.resize(width, height, resources.displayMetrics.densityDpi)
                vd.surface = r.surface
                reader = r
                old?.setOnImageAvailableListener(null, null)
                imageHandler.post { try { old?.close() } catch (_: Exception) {} }
                matcher?.updateScreenWidth(
                    if (hasRegion) (width * (roiR - roiL)).toInt() else width
                )
                Log.d("ScreenWatch", "采集尺寸已重建为 ${width}x$height")
            } catch (e: Exception) {
                Log.e("ScreenWatch", "重建采集链路失败", e)
            }
        }
    }

    private fun handleFrame(ir: ImageReader) {
        val image = ir.acquireLatestImage() ?: return
        val now = SystemClock.elapsedRealtime()

        if (isPaused) { image.close(); return }
        if (image.width != captureWidth || image.height != captureHeight) { image.close(); return }
        if (now - lastCheck < currentIntervalMs) {
            throttledFrames++
            lastThrottledAt = now
            image.close()
            return
        }
        lastProcessedFrameAt = now
        if (!isScreenOn()) {
            image.close()
            if (isTargetPresent || alertController.isTickerRunning) {
                isTargetPresent = false
                alertController.stopTicker()
                alertController.stopSound()
            }
            evidenceRecorder.close(lastHitAt)
            screenOffSkipped = true
            return
        }
        if (screenOffSkipped) {
            screenOffSkipped = false
            lastSmallGray?.release()
            lastSmallGray = null
            lastCheck = 0L
        }
        lastWaitMs = if (lastCheck == 0L) 0L else now - lastCheck
        lastFrameGapMs = if (lastFrameAt == 0L) 0L else now - lastFrameAt
        lastFrameAt = now
        lastCheck = now

        try {
            val fullMat = Mat()
            FrameConverter.imageToMat(image, fullMat)

            val region = currentRegionRect(fullMat.cols(), fullMat.rows())
            val target = if (region != null) {
                fullMat.submat(region.top, region.bottom, region.left, region.right)
            } else {
                fullMat
            }

            totalFrames++
            val changed = frameChanged(target)
            if (isSmallFrameBlack()) {
                if (++blackFrames >= BLACK_FRAMES_TO_WARN) privacyWarned = true
            } else {
                blackFrames = 0
                privacyWarned = false
            }

            val nowMs = SystemClock.elapsedRealtime()
            val settled = isTargetPresent || (matcher?.isConfirming() != true)
            val reuseHit = isTargetPresent && nowMs - lastRealHitAt < HIT_REUSE_MAX_MS
            if (!changed && settled && (!isTargetPresent || reuseHit) && !forceCheckOnce) {
                skippedFrames++
                if (target !== fullMat) target.release()
                fullMat.release()
                return
            }

            forceCheckOnce = false

            val frameAlive = AtomicBoolean(true)
            matcher?.feed(target) { hit ->
                val score = matcher?.lastScore() ?: -1.0
                isTargetPresent = hit
                val cbNow = SystemClock.elapsedRealtime()
                val overlayOpen = dialogs.isOverlayOpen
                var appearing = false
                if (hit) {
                    appearing = evidenceRecorder.markAppeared(cbNow)
                    lastRealHitAt = cbNow
                    lastHitAt = cbNow
                    alertController.startTicker()
                } else if (!overlayOpen && cbNow - lastHitAt >= AlertAudioController.ALERT_KEEP_MS) {
                    alertController.stopSound()
                    alertController.stopTicker()
                    alertController.resetRunTimer()
                    evidenceRecorder.close(lastHitAt)
                }

                val fresh = matcher?.lastHitRects
                if (fresh != null && fresh.isNotEmpty()) lastGoodHitRects = fresh
                if (hit) {
                    hitFrameCount++
                    if (fresh != null && fresh.isNotEmpty()) hitFrameWithPos++
                }
                val positions = if (fresh != null && fresh.isNotEmpty()) fresh else lastGoodHitRects
                val keepBox = overlayOpen || (
                    (hit || score >= (matcher?.threshold ?: 1.0) - 0.15) &&
                        cbNow - lastHitAt <= AlertAudioController.ALERT_KEEP_MS
                    )
                hitOverlay.updateHitMark(if (keepBox && positions.isNotEmpty()) positions else null)

                val frameUsable = Thread.currentThread() === imageThread && frameAlive.get()
                if (appearing) {
                    val ruleLabel = if (currentMode == ImageMatcher.MODE_TEXT) {
                        "文字「$targetText」"
                    } else {
                        matcher?.ruleName(matcher?.lastHitRuleId) ?: "模板"
                    }
                    evidenceRecorder.record(score, positions, if (frameUsable) target else null, ruleLabel)
                }
                updateFloatingScore(score)

                val th = matcher?.threshold ?: 1.0
                currentIntervalMs = when {
                    hit -> minOf(activeIntervalMs, VERIFY_INTERVAL_MS)
                    isPaused -> activeIntervalMs
                    score >= th -> VERIFY_INTERVAL_MS
                    isSmartFrameRateEnabled && !isTargetPresent -> idleIntervalMs
                    else -> activeIntervalMs
                }
                if (hit) alertController.trigger()
            }
            frameAlive.set(false)
            if (target !== fullMat) target.release()
            fullMat.release()
        } catch (e: Exception) {
            Log.e("ScreenWatch", "帧处理异常", e)
        } finally {
            image.close()
        }
    }

    private fun togglePause() {
        isPaused = !isPaused
        if (isPaused) {
            evidenceRecorder.close(lastHitAt)
            matcher?.resetStreak()
            currentIntervalMs = activeIntervalMs
            alertController.stopTicker()
            alertController.stopSound()
            alertController.resetRunTimer()
        } else {
            lastHitAt = 0L
            lastGoodHitRects = emptyList()
            alertController.resetRunTimer()
            matcher?.resetStreak()
            currentIntervalMs = activeIntervalMs
            lastCheck = 0L
        }
        btnStop?.setImageResource(if (isPaused) R.drawable.ic_play else R.drawable.ic_pause)
        miniView?.alpha = if (isPaused) PAUSED_BALL_ALPHA else 1f
        Toast.makeText(this, if (isPaused) "已暂停识别" else "已恢复识别", Toast.LENGTH_SHORT).show()
    }

    private fun ballDrawable(resId: Int): Drawable? {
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
        return BitmapDrawable(resources, bmp)
    }

    private fun frameChanged(currentMat: Mat): Boolean {
        val targetWidth = 160.0
        val scale = targetWidth / currentMat.cols()
        val smallMat = Mat()
        Imgproc.resize(currentMat, smallMat, Size(targetWidth, currentMat.rows() * scale))

        val grayMat = Mat()
        Imgproc.cvtColor(smallMat, grayMat, Imgproc.COLOR_RGBA2GRAY)
        smallMat.release()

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
        if (isSmartFrameRateEnabled) {
            val want = if (changed) activeIntervalMs else idleIntervalMs
            if (currentIntervalMs != want) currentIntervalMs = want
        }
        return changed
    }

    private fun buildNotification(contentText: String): Notification {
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

    private fun isSmallFrameBlack(): Boolean {
        val g = lastSmallGray ?: return false
        return Core.mean(g).`val`[0] < 10.0
    }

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
                floatBg?.setColor(OverlayUiKit.blendColor(bgFrom, bgTo, f))
                tvScore?.setTextColor(OverlayUiKit.blendColor(fgFrom, fgTo, f))
            }
            start()
        }
    }

    private fun showFloatingWindow() {
        if (isMiniMode) return
        if (floatingView != null) return
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "缺少悬浮窗权限，无法显示控制面板", Toast.LENGTH_LONG).show()
            return
        }
        lastScoreShown = -1.0
        val density = resources.displayMetrics.density
        val bgDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 100 * density
            setColor(getColor(R.color.float_bg_idle))
            setStroke(maxOf(1, density.toInt()), 0x14000000)
        }
        floatBg = bgDrawable
        floatTintBg = null
        floatTintFg = null
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = bgDrawable
            setPadding((14 * density).toInt(), (9 * density).toInt(), (14 * density).toInt(), (9 * density).toInt())
            gravity = Gravity.CENTER_VERTICAL
        }

        ivBingtang = ImageView(this).apply {
            setImageDrawable(ballDrawable(if (isShowingSurprised) R.drawable.bingtang_surprised else R.drawable.bingtang_lazy))
            layoutParams = LinearLayout.LayoutParams((30 * density).toInt(), (30 * density).toInt()).apply {
                rightMargin = (9 * density).toInt()
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        tvScore = TextView(this).apply {
            text = "0%"
            setTextColor(getColor(R.color.float_text_idle))
            textSize = 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = paint.measureText("100%").toInt() + (2 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = (12 * density).toInt() }
        }
        btnStop = OverlayUiKit.iconChip(this, if (isPaused) R.drawable.ic_play else R.drawable.ic_pause, density) { togglePause() }
        val btnRefresh = OverlayUiKit.iconChip(this, R.drawable.ic_refresh, density) {
            forceCheckOnce = true
            Toast.makeText(this, "正在识别…", Toast.LENGTH_SHORT).show()
        }
        val btnSettings = OverlayUiKit.iconChip(this, R.drawable.ic_settings, density) { dialogs.showSettingsMenuDialog() }
        val btnMore = OverlayUiKit.chipButton(this, "⋯", density) { dialogs.showMoreMenu() }

        container.addView(ivBingtang)
        container.addView(tvScore)
        container.addView(btnStop)
        container.addView(btnRefresh)
        container.addView(btnSettings)
        container.addView(btnMore)

        val scrollView = FloatingScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(
                container,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        val keepX = params?.x ?: (50 * density).toInt()
        val keepY = params?.y ?: (100 * density).toInt()
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = keepX
            y = keepY
        }

        floatingView = scrollView
        try {
            windowManager?.addView(scrollView, params!!)
        } catch (e: Exception) {
            Log.e("ScreenWatch", "添加悬浮窗失败", e)
            floatingView = null
            return
        }
        scrollView.alpha = 0f
        scrollView.scaleX = 0.8f
        scrollView.scaleY = 0.8f
        scrollView.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(300)
            .setInterpolator(OvershootInterpolator(0.8f))
            .start()
    }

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
                    if (gesture != GESTURE_UNDECIDED) return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> lpHandler.removeCallbacks(longPressRunnable)
            }
            return false
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    updateGesture(ev)
                    when (gesture) {
                        GESTURE_HORIZONTAL -> {
                            if (computeHorizontalScrollRange() > width) {
                                scrollBy((lastRawX - ev.rawX).toInt(), 0)
                            } else {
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

    private fun switchToMiniMode() {
        if (floatingView == null || isMiniMode) return
        mainHandler.post { doSwitchToMiniMode() }
    }

    private fun doSwitchToMiniMode() {
        if (floatingView == null || isMiniMode) return
        val old = floatingView
        floatingView = null
        ivBingtang = null
        tvScore = null
        btnStop = null
        dialogs.dismiss()
        try { windowManager?.removeView(old) } catch (e: Exception) { Log.e("ScreenWatch", "移除悬浮窗失败", e) }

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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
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

        mini.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX; downRawY = event.rawY
                    baseX = miniParams.x; baseY = miniParams.y
                    dragging = false
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && Math.hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        miniParams.x = (baseX + dx.toInt()).coerceIn(0, maxX)
                        miniParams.y = (baseY + dy.toInt()).coerceIn(0, maxY)
                        windowManager?.updateViewLayout(v, miniParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                        expandFromMini(mini, miniParams)
                    }
                    true
                }
                else -> false
            }
        }

        miniView = mini
        isMiniMode = true
        try {
            windowManager?.addView(mini, miniParams)
        } catch (e: Exception) {
            Log.e("ScreenWatch", "添加悬浮球失败", e)
            miniView = null
            isMiniMode = false
            showFloatingWindow()
            return
        }
        miniBall = mini
        applyBingtangExpression(isShowingSurprised)
        val settled = if (isPaused) PAUSED_BALL_ALPHA else 1f
        mini.alpha = 0f
        mini.scaleX = 0.5f
        mini.scaleY = 0.5f
        mini.animate()
            .alpha(settled).scaleX(1f).scaleY(1f)
            .setDuration(250)
            .setInterpolator(OvershootInterpolator(0.8f))
            .start()
    }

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
                    tv.text = "屏蔽中"
                    tv.setTextColor(getColor(R.color.text_tertiary))
                } else {
                    tv.text = "${Math.round(score * 100)}%"
                    applyFloatTint(score, matcher?.threshold ?: 0.78)
                }
            }
        }
        if (isAutoThresholdEnabled && matcher?.currentMode != ImageMatcher.MODE_TEXT) {
            recentScores.add(score)
            if (recentScores.size > 10) recentScores.removeAt(0)
            if (recentScores.size >= 5) {
                val maxScore = recentScores.maxOrNull() ?: 0.0
                val minScore = recentScores.minOrNull() ?: 0.0
                if (maxScore - minScore > 0.15) {
                    val newThreshold = (maxScore + minScore) / 2.0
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

    private fun applyBingtangExpression(surprised: Boolean) {
        val res = if (surprised) R.drawable.bingtang_surprised else R.drawable.bingtang_lazy
        mainHandler.post {
            ivBingtang?.setImageDrawable(ballDrawable(res))
            miniBall?.setImageDrawable(ballDrawable(res))
        }
    }

    private fun buildRuntimeStatusText(): String {
        val now = SystemClock.elapsedRealtime()
        fun ago(at: Long): String = OverlayUiKit.formatAgoText(at, now)
        return buildString {
            append(matcher?.statusText() ?: "匹配器未初始化")
            append("\n──────────────\n")
            append("采样间隔　活跃 ${activeIntervalMs} / 空闲 ${idleIntervalMs} / 当前 ${currentIntervalMs} ms\n")
            append("采集状态　").append(if (isPaused) "已暂停" else "运行中")
            append("　智能省电=").append(if (isSmartFrameRateEnabled) "开" else "关")
            append("　自动阈值=").append(if (isAutoThresholdEnabled) "开" else "关").append("\n")

            val nativeOk = try {
                (getSystemService(POWER_SERVICE) as? PowerManager)
                    ?.isIgnoringBatteryOptimizations(packageName) ?: false
            } catch (_: Exception) { false }
            val appOpsOk = try {
                val ops = getSystemService(APP_OPS_SERVICE) as? android.app.AppOpsManager
                val uid = android.os.Process.myUid()
                fun read(op: String): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    ops?.unsafeCheckOpNoThrow(op, uid, packageName) ?: android.app.AppOpsManager.MODE_DEFAULT
                } else {
                    @Suppress("DEPRECATION")
                    ops?.checkOpNoThrow(op, uid, packageName) ?: android.app.AppOpsManager.MODE_DEFAULT
                }
                val r1 = read("android:run_in_background")
                val r2 = read("android:run_any_in_background")
                r1 != android.app.AppOpsManager.MODE_IGNORED && r1 != android.app.AppOpsManager.MODE_ERRORED &&
                    r2 != android.app.AppOpsManager.MODE_IGNORED && r2 != android.app.AppOpsManager.MODE_ERRORED
            } catch (_: Exception) { false }
            append("电池优化　").append(if (nativeOk) "已加入白名单" else "未加入白名单").append("\n")
            append("省电策略　").append(if (appOpsOk) "已允许后台运行" else "未允许后台运行（可能被系统清理）").append("\n")
            append("识别区域　").append(
                if (hasRegion) {
                    "已限定 ${((roiR - roiL) * 100).toInt()}%×${((roiB - roiT) * 100).toInt()}%（档位已加密）"
                } else {
                    "全屏"
                }
            ).append("\n")
            append(matcher?.locateDiagnostics(now) ?: "命中定位　匹配器未初始化\n")
            append("命中帧　确认命中 ").append(hitFrameCount).append(" 帧，其中带位置 ")
                .append(hitFrameWithPos).append(" 帧\n")
            append("命中框　").append(hitOverlay.hitMarkNote).append("\n")
            append("框历史　显示 ").append(hitOverlay.markShownCount).append(" 次（最近 ").append(ago(hitOverlay.markLastShownAt))
            hitOverlay.markLastWin?.let { w ->
                append("，窗口 ").append(w.width()).append("×").append(w.height())
                    .append(" @").append(w.left).append(",").append(w.top)
            }
            append("）· 建窗 ").append(hitOverlay.markAddCount).append(" 次 · 绘制 ").append(hitOverlay.markDrawCount)
                .append(" 次（最近 ").append(ago(hitOverlay.markLastDrawAt)).append("）\n")
            append("画面　").append(if (privacyWarned) "被隐私保护屏蔽（全黑）" else "正常").append("\n")
            append("快速通道　本次会话跳过匹配 ").append(skippedFrames).append(" / ").append(totalFrames)
                .append(" 帧（画面未变时沿用上一帧判定）\n")
            append("节流　间隔内丢弃 ").append(throttledFrames).append(" 帧；").append(
                if (lastThrottledAt > lastProcessedFrameAt) {
                    "最后一帧被丢弃（${ago(lastThrottledAt)}），之后没有新帧 —— 当前判定基于更早的画面"
                } else {
                    "最后一帧已处理（${ago(lastProcessedFrameAt)}）"
                }
            ).append("\n")
            append("耗时　采样等待 ").append(lastWaitMs).append("ms　帧间隔 ").append(lastFrameGapMs)
                .append("ms　提醒排队 ").append(alertController.hitQueueMs).append("ms　起播调用 ").append(alertController.alertPlayMs).append("ms\n")
            if (currentMode != ImageMatcher.MODE_IMAGE) {
                append("耗时　OCR ").append(OcrMatcher.lastCostMs).append("ms\n")
            }
            append("提醒　").append(alertController.statusDescription(now))
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopWith("从最近任务划掉")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        alertController.stopTicker()
        mainHandler.removeCallbacks(diagHeartbeat)
        if (isRunning) {
            try { Diagnostics.sessionEnd(this, endReason ?: "服务被结束（原因未记录）") } catch (_: Exception) {}
        }
        isRunning = false
        evidenceRecorder.shutdown(lastHitAt)
        try {
            getSharedPreferences("recognition_prefs", MODE_PRIVATE).edit()
                .putBoolean("monitoring", false).apply()
        } catch (e: Exception) {
            Log.e("ScreenWatch", "清除监控标志失败", e)
        }
        alertController.release()
        dialogs.dismiss()
        miniBall = null
        reader?.close()
        projection?.stop()
        matcher?.release()
        imageThread.quitSafely()
        floatingView?.let { windowManager?.removeView(it) }
        miniView?.let { windowManager?.removeView(it) }
        hitOverlay.removeAll()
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
