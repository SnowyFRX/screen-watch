package com.example.screenwatch

import android.graphics.Bitmap
import android.util.Log
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.util.concurrent.atomic.AtomicBoolean

class ImageMatcher(
    source: Bitmap?,
    // 阈值由主线程（自动阈值调整）写、图像线程读
    @Volatile
    var threshold: Double = 0.78,
    var needStreak: Int = 2,
    // 屏幕像素宽：用来推算"模板 1:1 裁自本机截图"时应该用的缩放倍率（屏幕旋转后会更新）
    private var screenWidthPx: Int = 0,
    /**
     * 识别区域占全屏的面积比（1.0 = 全屏）。框选区域后它会小于 1，
     * 用来把省下的算力换成更密的缩放档位。必须在 buildTemplate 之前设置。
     */
    private val regionAreaRatio: Double = 1.0,
    /**
     * 直接指定档位数（多模板分摊预算时由 MultiMatcher 传入）。
     * &lt;= 0 表示按 [regionAreaRatio] 自行推算。
     */
    private val scaleStepsOverride: Int = -1,
    /** 并行匹配用的线程池（用户开关，默认关 = null 走串行）；由 MultiMatcher 创建与关闭 */
    private val matchPool: java.util.concurrent.ExecutorService? = null
) {
    companion object {
        private const val TAG = "ScreenWatch"
        private const val BASE_WIDTH = 1080.0
        private const val EDGE_WEIGHT = 0.3
        // 强命中判定：超过阈值这么多、且绝对分足够高时不再等待连击确认
        private const val STRONG_MARGIN = 0.10
        private const val STRONG_SCORE = 0.92
        // 模板灰度标准差低于此值视为“近乎纯色”：TM_CCOEFF_NORMED 在分母为 0 时
        // OpenCV 会把整张结果图填成 1.0，等于每一帧都满分、永远命中
        private const val MIN_TEMPLATE_STD = 6.0
        // 边缘像素占比低于此值时 Canny 图几乎全黑，同样会拿到恒 1.0 的假分，需让边缘项退出加权
        private const val MIN_EDGE_RATIO = 0.003
        private const val MAX_TEMPLATE_WIDTH = 480.0
        private const val MAX_SCALE_STEPS = 10
        /** 同屏最多圈出多少个相同目标（收得较紧，避免把噪声峰也圈上） */
        private const val MAX_TARGETS = 4
        /**
         * 相邻档位允许的最大尺寸比。档位太稀时，目标尺寸会整个落在两档之间的空隙里，
         * 两侧都差十几二十个百分点，分数永远够不到阈值 —— 这是"小目标偶尔命中、
         * 大部分时候不命中"的真正原因，和阈值高低无关。
         * 取 1.35 是跟 FINE_FACTORS 配套的：粗档最坏偏 16%，精修（0.82~1.22）正好盖得住。
         */
        private const val MAX_SCALE_GAP = 1.35
        /** 多峰值扫描的步长：目标远大于 1px，隔点扫描可省 3/4 的遍历 */
        private const val SCAN_STEP = 2
        // 框选识别区域后允许的最密档位数（开销与搜索面积成正比，面积小了才用得起）
        private const val MAX_SCALE_STEPS_DENSE = 26
        /** 单模板默认档位数（多模板分摊预算时以它为基准） */
        const val DEFAULT_SCALE_STEPS = MAX_SCALE_STEPS
        /** 档位数上限（多模板分摊时用） */
        const val SCALE_STEPS_CAP = MAX_SCALE_STEPS_DENSE
        // 精修倍率：粗扫最优点附近再补这几档，覆盖粗扫的 ±22% 步距。
        // 尺寸差几个百分点分数就会掉下来（实测 1.35x 处粗扫只有 0.726），
        // 所以粗扫负责"覆盖范围"，精修负责"精度"。
        private val FINE_FACTORS = doubleArrayOf(0.82, 0.90, 0.97, 1.03, 1.11, 1.22)
        // 模板至少缩到这么多像素宽；再小就没有可匹配的信息量了
        private const val MIN_TEMPLATE_PX = 32.0
        // 纯图像模式的"强命中"裕量：只要比阈值高这么多就一帧定论
        private const val IMAGE_STRONG_MARGIN = 0.12
        // 诊断用：几个会被主线程读取的测量值
            // 极高置信度：无论哪种模式都一帧定论（OCR 得分 0.95+ 已不可能是幻觉，
        // 而文字模式每次识别都要几百毫秒，多等一帧就是又一轮 OCR）
        private const val VERY_STRONG_SCORE = 0.95
        // OCR 输入的最大宽度：整张全分辨率画面喂给 ML Kit 中文识别太慢
        private const val OCR_MAX_WIDTH = 900.0
        // 二级精修倍率：小目标需要更细的档距（66px 的目标差 5% 就是 3px）
        private val MICRO_FACTORS = doubleArrayOf(0.97, 0.99, 1.01, 1.03)
        // 抠图变体选择：画面整体亮于此值就用"透明区填白"，否则用"填黑"
        private const val ALT_BRIGHT_THRESHOLD = 128.0
        // 缓存里最多额外保留几个"精修学到"的档位
        private const val LEARNING_CAP = 3
        // 分数低于"阈值 − 此值"时不再更新首选档（避免用噪声档位覆盖掉真正有用的那一档）
        private const val PREFERRED_KEEP_MARGIN = 0.10
        /**
         * 每隔这么多帧强制全屏重扫一次。
         * 命中后的局部跟踪窗口只有模板的约 3 倍（实测 129×137，约占屏幕 1%），
         * 而且它"总是命中"，于是永远不退回全屏 —— 屏幕上另一个同款目标
         * （比如同一张图在别处又出现一次）就永远发现不了。强制帧把 activeSearch 置空，
         * 并且不做提前收尾，让所有档位都跑一遍。
         */
        private const val FULL_SCAN_EVERY = 6L
        /** 定位时最多再补几个"分数够格"的档位（同一目标的不同尺寸会在各自档位上得分最高） */
        private const val MAX_LOCATE_KEYS = 3
        /**
         * 局部帧里"搜索窗口之外"的旧框还能再画几帧。
         *
         * 只对局部帧生效：全屏帧是直接替换的（滑动时留旧框必然滞留）。
         * 窗口外的框本帧没被检查过，不代表目标消失，所以要留到下一次全屏帧来裁决；
         * 两次全屏帧之间最多隔 FULL_SCAN_EVERY-1 = 5 个局部帧，所以取 6 正好够，
         * 再大就只是让"目标真的消失了"的框多留一会儿。
         */
        private const val BOX_GRACE_FRAMES = 6
        // 混合模式的两个硬性门槛
        private const val MIXED_IMAGE_GATE = 0.6
        private const val MIXED_TEXT_GATE = 0.8
        const val MODE_IMAGE = 0
        const val MODE_TEXT = 1
        const val MODE_MIXED = 2
    }

    // 当前匹配模式（公开供 Service 判断，纯文字模式下禁用自动阈值）
    var currentMode = MODE_IMAGE
    private var targetText = ""
    private val templateGray = Mat()
    // 抠图专用备用变体：透明区填白（主变体填黑），匹配时两者取较大者
    private val templateGrayAlt = Mat()
    private var hasAltVariant = false
    private val templateEdge = Mat()
    // Triple(gray, edge, grayAlt 或 null)
    private val templateScaledCache = mutableMapOf<Double, Triple<Mat, Mat, Mat?>>()
    private var scaleOrder = listOf<Double>()
    /** 帧计数：周期性强制全屏重扫用（见 FULL_SCAN_EVERY） */
    private var frameNo = 0L
    /** 跨帧保留的框与它们的年龄（连续多少帧没再扫到），见 BOX_GRACE_FRAMES */
    private val keptBoxes = ArrayList<android.graphics.Rect>()
    private val keptAge = ArrayList<Int>()
    /** 诊断用：本帧"够格"的档位及其分数（全屏帧打日志，用来判断门槛该定多严） */
    private val keyScores = LinkedHashMap<Double, Double>()
    // 精修学到的档位（受 LEARNING_CAP 限制，先进先出）
    private val learnedScales = ArrayDeque<Double>()
    private var preferredScale = -1.0
    // 按"模板 1:1 裁自本机截图"推算出的应有缩放，用于诊断与首档优先
    private var expectedScale = -1.0
    // 缓存模板的基础尺寸，精修时按它重新缩放出精确档位
    private var templateBaseWidth = 0.0
    private var templateBaseHeight = 0.0
    // 模板缓存时的缩放系数（原始宽 → 缓存宽），旋转后重算期望倍率要用
    private var templateDownScale = 1.0
    private var edgeWeight = EDGE_WEIGHT
    // 连击确认（会被 OCR 回调线程写、图像线程读，内部字段均为 @Volatile）
    private val gate = HitGate()
    @Volatile
    private var lastBest = -1.0
    // 最近一次匹配得分对应的缩放档，诊断用
    private var lastBestKey = -1.0
    // 预处理说明（是否裁掉背景），诊断用
    var preprocessNote = "未处理"
        private set
    private val ocrBusy = AtomicBoolean(false)
    // 文字模式的固定基准阈值（按文本长度分级），自动阈值不得越过它
    var textThreshold: Double = 0.78

    /** 模板近乎纯色（会恒为满分），Service 应当提示用户换图 */
    var isDegenerateTemplate = false
        private set

    /** 模板是否真的可用于匹配（过小或过细的模板会一个缩放档都建不出来） */
    val hasUsableTemplate: Boolean get() = templateScaledCache.isNotEmpty()

    init {
        if (source != null) buildTemplate(source)
    }

    private fun buildTemplate(source: Bitmap) {
        val src = Mat()
        try {
            Utils.bitmapToMat(source, src)
        } catch (e: Exception) {
            // 灰度/565/带透明等非 ARGB_8888 位图会让转换失败，直接放弃而不是让 Service 崩掉
            Log.e(TAG, "模板位图转换失败，当前配置可能不受支持", e)
            src.release()
            return
        }

        // 先处理背景：
        // 1) 只换一个纯色背景就匹配失败，是因为大面积背景也参与了归一化相关；
        // 2) 抠图的透明区必须特殊照顾 —— 见下面两个变体的说明。
        var base = src
        var transparency: Mat? = null
        try {
            stripBackground(src)?.let { (c, m) ->
                preprocessNote = if (c.cols() != src.cols() || c.rows() != src.rows())
                    "已去背景 ${src.cols()}×${src.rows()}→${c.cols()}×${c.rows()}"
                else "整幅都是内容，未裁"
                Log.d(TAG, "模板$preprocessNote")
                src.release()
                base = c
                transparency = m
            }
        } catch (e: Exception) {
            Log.e(TAG, "模板去背景失败，按原图处理", e)
        }
        if (transparency == null) {
            // 没走到裁剪（或本来就不是抠图）时，透明掩码也要单独确认一次
            try { transparency = alphaMaskOf(base) } catch (e: Exception) {
                Log.e(TAG, "透明通道分析失败", e)
            }
        }

        val srcWidth = base.cols().toDouble()
        val srcHeight = base.rows().toDouble()
        val downScale = if (srcWidth > MAX_TEMPLATE_WIDTH) MAX_TEMPLATE_WIDTH / srcWidth else 1.0
        templateDownScale = downScale
        val srcScaled = Mat()
        if (downScale < 1.0) {
            resizeSmart(base, srcScaled, Size(srcWidth * downScale, srcHeight * downScale))
        } else {
            base.copyTo(srcScaled)
        }
        base.release()

        // 透明区到底是黑是白，取决于目标当时贴在什么底色上，事先无法知道。
        // 实测（真实抠图 + 黑/灰/白三种底）：只填一种颜色时，换成相反底色会从 0.94 掉到 0.01；
        // 而准备"填黑 / 填白"两个变体、匹配时取较大者，三种底色都能到 0.91~1.00，
        // 且画面里没有目标时噪声底只有 0.18 —— 阈值能干净分开。
        val maskScaled: Mat? = transparency?.let {
            val m = Mat()
            if (downScale < 1.0) Imgproc.resize(it, m, Size(srcWidth * downScale, srcHeight * downScale), 0.0, 0.0, Imgproc.INTER_NEAREST)
            else it.copyTo(m)
            it.release()
            m
        }

        Imgproc.cvtColor(srcScaled, templateGray, Imgproc.COLOR_RGBA2GRAY)
        maskScaled?.let { templateGray.setTo(Scalar(0.0), it) }        // 主变体：透明区填黑
        if (maskScaled != null) {
            templateGray.copyTo(templateGrayAlt)
            templateGrayAlt.setTo(Scalar(255.0), maskScaled)            // 备用变体：透明区填白
            hasAltVariant = true
        }
        srcScaled.release()
        // 两个变体的边缘图完全一致（填充色不改变内容边界处的跳变），共用一份
        Imgproc.GaussianBlur(templateGray, templateGray, Size(3.0, 3.0), 0.0)
        if (hasAltVariant) Imgproc.GaussianBlur(templateGrayAlt, templateGrayAlt, Size(3.0, 3.0), 0.0)
        Imgproc.Canny(templateGray, templateEdge, 50.0, 150.0)
        maskScaled?.release()

        val mean = MatOfDouble(); val stddev = MatOfDouble()
        Core.meanStdDev(templateGray, mean, stddev)
        val std = if (stddev.total() > 0) stddev.get(0, 0)[0] else 0.0
        mean.release(); stddev.release()
        isDegenerateTemplate = std < MIN_TEMPLATE_STD
        if (isDegenerateTemplate) {
            Log.w(TAG, "模板几乎是纯色(std=$std)，归一化相关会恒为 1.0")
        }

        val edgePixels = Core.countNonZero(templateEdge).toDouble()
        edgeWeight = if (edgePixels < templateEdge.total() * MIN_EDGE_RATIO) 0.0 else EDGE_WEIGHT

        // 缩放档必须铺满"物理可用全范围"，不能对模板来源做任何假设。
        //
        // 之前以"期望倍率 = 1080/(屏幕宽×downScale)"为中心生成档位，那个公式只对
        // "模板是本机 1:1 截图裁片"成立。实测一张 1808×2048 的独立抠图：期望倍率算出 3.334，
        // 而 k 上限被 1080/480=2.25 夹住，于是剩下的档位区间（0.83~2.25）整体偏向大目标 ——
        // 屏幕上宽度小于 450px 的目标永远匹配不到（实测得分 0.28~0.41）。
        //
        // 现在改成：lo 对应"模板缩到 32px"（再小没有信息量），hi 对应"模板放大到整幅画面宽"，
        // 中间均匀铺 10 档；期望倍率只作为"更可能命中"的提示档，能放下就精确补上、优先尝试。
        val w0 = templateGray.cols().toDouble()
        val h0 = templateGray.rows().toDouble()
        templateBaseWidth = w0
        templateBaseHeight = h0
        val expected = if (screenWidthPx > 0) BASE_WIDTH / (screenWidthPx * downScale) else -1.0
        expectedScale = expected

        val lo = maxOf(MIN_TEMPLATE_PX / w0, 0.02)
        val hi = minOf(BASE_WIDTH / w0, 20.0)
        // 档位数按"识别区域占全屏的比例"来定：
        // 框选区域后单次 matchTemplate 的搜索面积变小、开销等比下降，
        // 于是可以把省下的算力换成更密的档位 —— 尺寸精度上去，中间尺寸的目标才咬得住。
        // 实测（真机头像模板）：100px 量级稀疏档 0.283 → 密集档 0.816；85px 0.685 → 0.819。
        // 未框选时保持默认档数，不额外增加开销。
        val steps = if (hi > lo) {
            // 档位密度由"相邻档位的尺寸比"反推，而不是拍一个固定档数。
            // 目标尺寸落在两档之间时分数会明显掉下来：41px 的头像夹在 32px 和 65px 两档中间
            // （相邻比 1.79），两档各自差 28% 以上，分数只能到 0.35 —— 再等多久也够不到阈值。
            // 按 MAX_SCALE_GAP 反推档数，把相邻比压进 1.35，中间尺寸才咬得住。
            val need = (Math.log(hi / lo) / Math.log(MAX_SCALE_GAP)).toInt() + 1
            maxOf(need, scaleStepsOverride, MAX_SCALE_STEPS)
                .coerceAtMost(MAX_SCALE_STEPS_DENSE)
        } else {
            MAX_SCALE_STEPS
        }
        if (hi >= lo) {
            val ratio = Math.pow(hi / lo, 1.0 / (steps - 1))
            var k = lo
            repeat(steps) {
                addScale(k, w0, h0)
                k *= ratio
            }
        }
        if (expected > 0 && expected >= lo && expected <= hi) addScale(expected, w0, h0)

        preferredScale = if (expected > 0 && templateScaledCache.containsKey(expected)) expected
        else templateScaledCache.keys.firstOrNull() ?: -1.0
        // 尝试顺序：从两端交替向内（最大 → 最小 → 次大 → 次小 …）。
        // 首次发现前没有任何线索，而目标尺寸通常落在两端（满屏图片 / 聊天里的小头像）；
        // 按从小到大扫的话，满屏目标要跑完全部档位才轮到它 —— 单帧 1~2 秒，
        // 表现就是"第一次警报明显延迟、前几次仍偏慢"，命中之后靠 preferredScale 才快起来。
        // 交替顺序下：满屏目标第 1 档命中、极小目标第 2 档命中，最差（中等尺寸）走到中段。
        scaleOrder = interleaveScales(templateScaledCache.keys.sorted())
        Log.d(
            TAG,
            "模板 ${srcWidth.toInt()}x${srcHeight.toInt()} → 缓存 ${w0.toInt()}x${h0.toInt()}，" +
                "屏幕宽 $screenWidthPx，期望缩放 ${"%.3f".format(expected)}，档位 ${templateScaledCache.size}，" +
                "退化=$isDegenerateTemplate，边缘权重=$edgeWeight"
        )
        if (templateScaledCache.isEmpty()) Log.w(TAG, "模板过小/过细，没有可用的匹配尺寸")
    }

    /** 档位尝试顺序：两端交替向内，让"很大"和"很小"的目标都能在开头几档被覆盖 */
    private fun interleaveScales(sorted: List<Double>): List<Double> {
        val out = ArrayList<Double>(sorted.size)
        var lo = 0
        var hi = sorted.size - 1
        while (lo <= hi) {
            out.add(sorted[hi--])
            if (lo <= hi) out.add(sorted[lo++])
        }
        return out
    }

    /**
     * 缩放图像时按方向选插值：**缩小用 INTER_AREA，放大用 INTER_LINEAR**。
     *
     * 这是"小目标分数上不去"的根子，跟具体是哪个模板无关，所以是普遍修复：
     * 模板动辄 400~830px，屏幕上的头像只有 40~50px，模板要缩到 10% 才能对上。
     * `Imgproc.resize` 不指定插值时是 INTER_LINEAR —— 它只对目标像素周围的 2×2 邻域
     * 做双线性插值，缩 9 倍等于把原图稀疏抽样、丢掉约 98% 的像素，细线条图案
     * （浅色卡通头像就是典型）的高频特征会被整片抹掉，匹配分数自然卡在 0.72 上下。
     * INTER_AREA 做的是区域平均（抗混叠），正是 OpenCV 推荐的缩小插值。
     * 放大时 INTER_AREA 会退化成近似最近邻，所以放大仍走 INTER_LINEAR。
     */
    private fun resizeSmart(src: Mat, dst: Mat, size: Size) {
        val shrinking = size.width < src.cols() || size.height < src.rows()
        val interp = if (shrinking) Imgproc.INTER_AREA else Imgproc.INTER_LINEAR
        Imgproc.resize(src, dst, size, 0.0, 0.0, interp)
    }

    private fun addScale(k: Double, w0: Double, h0: Double) {
        if (k <= 0.0 || templateScaledCache.containsKey(k)) return
        val tw = (w0 * k).toInt()
        val th = (h0 * k).toInt()
        if (tw < 16 || th < 16 || tw > BASE_WIDTH) return
        val size = Size(tw.toDouble(), th.toDouble())
        val tGray = Mat(); resizeSmart(templateGray, tGray, size)
        val tEdge = Mat(); resizeSmart(templateEdge, tEdge, size)
        var tAlt: Mat? = null
        if (hasAltVariant) {
            tAlt = Mat(); resizeSmart(templateGrayAlt, tAlt, size)
        }
        templateScaledCache[k] = Triple(tGray, tEdge, tAlt)
    }

    /**
     * 用某一档模板匹配。
     */
    private fun matchAtScale(
        key: Double,
        onAlt: Boolean,
        scaledGray: Mat,
        scaledEdge: Mat
    ): Double {
        val entry = templateScaledCache[key] ?: return -1.0
        val tpl = if (onAlt) entry.third ?: entry.first else entry.first
        return matchOne(scaledGray, scaledEdge, tpl, entry.second)
    }

    /**
     * 精修用：现场把模板缩到 tw×th。精修档位是"粗档位 × 系数"算出来的浮点值，
     * 缓存里查不到，只能现场缩放。
     */
    private fun matchBothInterp(
        scaledGray: Mat,
        scaledEdge: Mat,
        srcGray: Mat,
        srcEdge: Mat,
        tw: Int,
        th: Int
    ): Double {
        val size = Size(tw.toDouble(), th.toDouble())
        val g = Mat(); val e = Mat()
        resizeSmart(srcGray, g, size)
        resizeSmart(srcEdge, e, size)
        val s = matchOne(scaledGray, scaledEdge, g, e)
        g.release(); e.release()
        return s
    }

    fun setMode(mode: Int, text: String) {
        currentMode = mode; targetText = text
        if (mode == MODE_TEXT || mode == MODE_MIXED) {
            // 按目标文字长度定固定阈值：1字0.90 / 2~3字0.80 / 4字+0.65
            // （纯文字模式不参与自动调整，阈值只随此处变化）
            textThreshold = when {
                text.length <= 1 -> 0.90
                text.length <= 3 -> 0.80
                else -> 0.65
            }
            threshold = textThreshold
            // 纯文字模式需连续 4 次命中才判定目标出现，过滤 OCR 偶发幻觉；
            // 混合模式仍用 2 —— 原来这里只在"纯文字"时赋值，导致从文字模式切回混合后
            // 会继承 4 次的要求，确认帧数凭空翻倍。
            needStreak = if (mode == MODE_TEXT) 4 else 2
        } else {
            needStreak = 2
        }
    }

    // 与 release() 互斥：Service 退出时图像线程可能正拿着模板 Mat 做匹配，
    // 直接释放会造成 native 层 use-after-free 崩溃
    @Synchronized
    fun feed(screen: Mat, onResult: (Boolean) -> Unit) {
        if (screen.empty()) return onResult(false)

        // 注意：不再在这里执行 region 裁剪！由 Service 统一裁剪好再传进来。
        when (currentMode) {
            MODE_TEXT -> {
                if (!beginOcr()) return
                // OCR 输入必须缩小：整张全分辨率画面(1220×2656)喂给 ML Kit 中文识别，
                // 单次要 0.5~3 秒，而文字模式要求连续命中，第一声警报因此能拖到好几秒。
                // 缩到 900 宽后识别率几乎不变，耗时降到零头。
                val roiCopy = ocrInput(screen)
                val srcWidth = screen.cols()
                OcrMatcher.matchText(roiCopy, targetText) { score ->
                    try {
                        // 命中位置：OCR 是在缩小后的图上做的，坐标要按比例放大回 roi 坐标。
                        // 用**全部**匹配行：只取第一个的话，每帧"第一个"可能不同，框会上下乱跳。
                        val factor = srcWidth.toDouble() / roiCopy.cols()
                        val boxes = OcrMatcher.lastHitBoxes.mapNotNull { scaleBox(it, factor) }
                        lastHitRects = boxes
                        lastHitRect = boxes.firstOrNull()
                        locateRuns++
                        recordLocated(boxes)
                        roiCopy.release()
                        processFinalScore(score, onResult)
                    } finally { endOcr() }
                }
            }
            MODE_IMAGE -> {
                val score = calculateImageScore(screen)
                processFinalScore(score, onResult)
            }
            MODE_MIXED -> {
                val roiCopy = Mat(); screen.copyTo(roiCopy)
                val imageScore = calculateImageScore(roiCopy)
                // 图像分已经过不了门槛时混合分必然是 0，没必要再花一次 OCR（约 300ms）
                if (imageScore <= MIXED_IMAGE_GATE) {
                    roiCopy.release()
                    processFinalScore(0.0, onResult)
                    return
                }
                if (!beginOcr()) { roiCopy.release(); return }
                val ocrCopy = ocrInput(roiCopy)
                val srcWidth = roiCopy.cols()
                OcrMatcher.matchText(ocrCopy, targetText) { textScore ->
                    try {
                        // 文字命中优先用它自己的位置：比图像匹配的框更贴合实际文字
                        if (OcrMatcher.lastHitBoxes.isNotEmpty()) {
                            val factor = srcWidth.toDouble() / ocrCopy.cols()
                            val boxes = OcrMatcher.lastHitBoxes.mapNotNull { scaleBox(it, factor) }
                            lastHitRects = boxes
                            lastHitRect = boxes.firstOrNull()
                            recordLocated(boxes)
                        }
                        roiCopy.release(); ocrCopy.release()
                        // 混合模式硬性条件：图像>0.6 且 文字>0.8 才计算得分，防止单项分数骤变误触发
                        val score = if (imageScore > MIXED_IMAGE_GATE && textScore > MIXED_TEXT_GATE) {
                            imageScore * 0.5 + textScore * 0.5
                        } else 0.0
                        processFinalScore(score, onResult)
                    } finally { endOcr() }
                }
            }
        }
    }

    /** 把 OCR 输入坐标系下的矩形按比例放大回 roi 坐标（未命中返回 null） */
    private fun scaleBox(r: android.graphics.Rect?, factor: Double): android.graphics.Rect? {
        if (r == null) return null
        return android.graphics.Rect(
            (r.left * factor).toInt(),
            (r.top * factor).toInt(),
            (r.right * factor).toInt(),
            (r.bottom * factor).toInt()
        )
    }

    /** OCR 用的输入：超过 OCR_MAX_WIDTH 就等比缩小（识别率几乎不变，耗时大幅下降） */    private fun ocrInput(screen: Mat): Mat {
        val out = Mat()
        if (screen.cols() <= OCR_MAX_WIDTH) {
            screen.copyTo(out)
        } else {
            val s = OCR_MAX_WIDTH.toDouble() / screen.cols()
            Imgproc.resize(screen, out, Size(OCR_MAX_WIDTH.toDouble(), screen.rows() * s))
        }
        return out
    }

    /** 同一时刻只允许一次 OCR 在飞：重叠的识别会互相覆盖 streak/lastBest，还会白烧 CPU */
    private fun beginOcr(): Boolean = ocrBusy.compareAndSet(false, true)

    private fun endOcr() { ocrBusy.set(false) }

    private fun calculateImageScore(roi: Mat): Double {
        if (templateScaledCache.isEmpty() || isDegenerateTemplate) return 0.0
        val startedAt = System.nanoTime()

        val gray = Mat(); Imgproc.cvtColor(roi, gray, Imgproc.COLOR_RGBA2GRAY)
        val frameMean = Core.mean(gray).`val`[0]
        // 先缩放到匹配基准再做模糊/边缘：在 1220 宽上做这两步纯属多算 30% 的像素，
        // 缩放后做等价且更省（边缘图本来也是缩放后才用）
        val scale = BASE_WIDTH / gray.cols()
        val scaledGray = Mat(); val scaledEdge = Mat()
        resizeSmart(gray, scaledGray, Size(BASE_WIDTH, gray.rows() * scale))
        gray.release()
        Imgproc.GaussianBlur(scaledGray, scaledGray, Size(3.0, 3.0), 0.0)
        Imgproc.Canny(scaledGray, scaledEdge, 50.0, 150.0)

        // 先试上一帧命中的缩放档：稳态下第一档就能过 0.95 提前结束，
        // 省掉后面十几次 matchTemplate，图像模式才可能开短间隔
        val order = ArrayList<Double>(templateScaledCache.size)
        if (preferredScale > 0 && templateScaledCache.containsKey(preferredScale)) order.add(preferredScale)
        for (k in scaleOrder) if (k != preferredScale) order.add(k)

        // 局部跟踪：上一帧命中的位置附近扩一圈就是本帧的搜索范围。
        // 搜索面积能降好几倍，matchTemplate 耗时同倍下降 ——
        // 快速滑动时"跟不上"的根子就在这里（原来每帧都在全屏找）。
        // 邻域取得偏大（外扩 60%）是为了让快速滑动时目标仍留在范围内。
        // 每隔几帧强制全屏搜一次：局部窗口里"总是命中"，不主动退回全屏的话，
        // 屏幕上另一个同款目标（换了尺寸、换了位置）永远不会被扫到。
        frameNo++
        val forceFullScan = frameNo % FULL_SCAN_EVERY == 0L
        activeSearch = if (forceFullScan) null else trackRect?.let { t ->
            val padX = (t.width * 0.6f).toInt() + 40
            val padY = (t.height * 0.6f).toInt() + 40
            val x = (t.x - padX).coerceAtLeast(0)
            val y = (t.y - padY).coerceAtLeast(0)
            val w = (t.width + padX * 2).coerceAtMost(scaledGray.cols() - x)
            val h = (t.height + padY * 2).coerceAtMost(scaledGray.rows() - y)
            org.opencv.core.Rect(x, y, w.coerceAtLeast(1), h.coerceAtLeast(1))
        }

        // 抠图模板有两个变体（透明区填黑 / 填白）。同一帧里两个都算会把匹配开销翻倍，
        // 而开销一旦超过采样间隔，帧就会被 ImageReader 丢掉 —— 小目标最先受害
        // （它本来就依赖精修，还只在屏幕上停留很短时间）。
        // 所以按画面整体明暗只用其中一个：亮底配"填白"，暗底配"填黑"；
        // 另一个仅在没到阈值时，于最优档位补试一次。
        val primaryAlt = hasAltVariant && frameMean > ALT_BRIGHT_THRESHOLD
        var best = -1.0
        var bestKey = -1.0
        var onAlt = primaryAlt
        var tried = 0
        val pool = matchPool
        // "分数够格"的档位（最多 MAX_LOCATE_KEYS 个）：
        // 同一张图在屏幕上出现两次、尺寸不同时，两个实例会在各自最合适的档位上得分最高，
        // 定位阶段要把它们都跑一遍才圈得全（只跑最高分那一档就只圈得出一个）。
        //
        // 门槛必须**严格过阈值**：放宽到"阈值−0.10"会把噪声档位也收进来
        //（32px 那种最小档位在聊天列表上轻易打到 0.6 上下），
        // 每个档位又各自取自己的峰值，结果屏幕上到处冒框、还把真框的名额挤掉。
        val goodKeys = ArrayList<Double>(MAX_LOCATE_KEYS)
        keyScores.clear()
        if (pool == null || order.size <= 2) {
            for (key in order) {
                if (!templateScaledCache.containsKey(key)) continue
                val score = matchAtScale(key, primaryAlt, scaledGray, scaledEdge)
                tried++
                if (score > best) { best = score; bestKey = key }
                // 诊断：所有档位的分数都记下来（不只是过阈值的），
                // 否则"小目标差多少"只能靠猜 —— 之前就吃过这个亏。
                keyScores[key] = score
                if (score >= threshold &&
                    goodKeys.size < MAX_LOCATE_KEYS && !goodKeys.contains(key)
                ) {
                    goodKeys.add(key)
                }
                // 稳态：上一帧命中的档位已经给出结论就停手，不必把二十来档跑完
                // （分数过了阈值，扫描其余档位也不会改变"命中"这个结论）。
                // 这一条同时保证了"帧的处理时间 << 采样间隔"，帧才不会被丢掉。
                // 但强制全屏那一帧不做收尾：它的目的恰恰是"把别处的、别的尺寸的目标也扫出来"。
                if (!forceFullScan) {
                    if (key == preferredScale && best >= threshold) break
                    // 首次发现时也允许一次高置信度的提前收尾（>0.96 无论哪个档位都已足够定论）
                    if (best > 0.96) break
                }
            }
        } else {
            // 并行匹配（用户开关，默认关）：
            // 首选档仍然先单独跑 —— 稳态下它一档就能定论，根本用不着线程池，行为与串行完全一致；
            // 没定论时才把其余档位分给线程池同时算（主要缩短"首次发现"那一帧）。
            // 任何一档超过 0.96 就让还没开始的档位直接跳过，对应串行版的提前收尾。
            // matchOne 只读共享 Mat、不写字段；OpenCV 允许多线程同时读同一块 Mat。
            var rest: List<Double> = order
            if (preferredScale > 0 && order.firstOrNull() == preferredScale) {
                templateScaledCache[preferredScale]?.let { _ ->
                    val score = matchAtScale(preferredScale, primaryAlt, scaledGray, scaledEdge)
                    tried++
                    if (score > best) { best = score; bestKey = preferredScale }
                    keyScores[preferredScale] = score
                    if (score >= threshold &&
                        goodKeys.size < MAX_LOCATE_KEYS && !goodKeys.contains(preferredScale)
                    ) {
                        goodKeys.add(preferredScale)
                    }
                }
                rest = order.drop(1)
            }
            if (forceFullScan || (!(bestKey == preferredScale && best >= threshold) && best <= 0.96)) {
                val stop = AtomicBoolean(false)
                val futures = rest.mapNotNull { key ->
                    if (!templateScaledCache.containsKey(key)) return@mapNotNull null
                    pool.submit(java.util.concurrent.Callable<Pair<Double, Double>?> {
                        if (stop.get()) null
                        else {
                            val score = matchAtScale(key, primaryAlt, scaledGray, scaledEdge)
                            // 强制帧不提前收尾：它的目的就是扫出别的尺寸、别处的目标
                            if (!forceFullScan && score > 0.96) stop.set(true)
                            Pair(key, score)
                        }
                    })
                }
                // 必须等全部任务结束才能往下走：后面会释放 scaledGray / scaledEdge
                for (f in futures) {
                    val r = try { f.get() } catch (e: Exception) {
                        Log.e(TAG, "并行匹配某一档失败", e); null
                    } ?: continue
                    tried++
                    if (r.second > best) { best = r.second; bestKey = r.first }
                    keyScores[r.first] = r.second
                    if (r.second >= threshold &&
                        goodKeys.size < MAX_LOCATE_KEYS && !goodKeys.contains(r.first)
                    ) {
                        goodKeys.add(r.first)
                    }
                }
            }
        }

        if (hasAltVariant && best < threshold && bestKey > 0) {
            val entry = templateScaledCache[bestKey]
            val other = if (primaryAlt) entry?.first else entry?.third
            if (entry != null && other != null) {
                val score = matchOne(scaledGray, scaledEdge, other, entry.second)
                if (score > best) { best = score; onAlt = !primaryAlt }
            }
        }

        // 粗扫没能到阈值时，在最优档位附近补几档精修。
        // 目标尺寸只要差几个百分点分数就会明显掉下来（小目标尤其敏感），
        // 而粗扫为了覆盖范围必须把档位拉开，所以精度靠这一步补。
        if (best < threshold && bestKey > 0) {
            val srcGray = if (onAlt) templateGrayAlt else templateGray
            for (f in FINE_FACTORS) {
                val k = bestKey * f
                val tw = (templateBaseWidth * k).toInt()
                val th = (templateBaseHeight * k).toInt()
                if (tw < 16 || th < 16 || tw > scaledGray.cols() || th > scaledGray.rows()) continue
                val score = matchBothInterp(scaledGray, scaledEdge, srcGray, templateEdge, tw, th)
                tried++
                if (score > best) { best = score; bestKey = k }
            }
        }

        // 二级精修：一级精修的档距是 6~10%，对屏幕上只有几十像素宽的小目标仍然太粗
        // （66px 的目标差 5% 就是 3px，归一化相关会明显掉分）。
        // 在胜出档位附近再收窄一圈，把"太小但并非极小"的目标拉到稳定命中。
        if (best < threshold && bestKey > 0) {
            val srcGray = if (onAlt) templateGrayAlt else templateGray
            for (f in MICRO_FACTORS) {
                val k = bestKey * f
                val tw = (templateBaseWidth * k).toInt()
                val th = (templateBaseHeight * k).toInt()
                if (tw < 16 || th < 16 || tw > scaledGray.cols() || th > scaledGray.rows()) continue
                val score = matchBothInterp(scaledGray, scaledEdge, srcGray, templateEdge, tw, th)
                if (score > best) { best = score; bestKey = k }
            }
        }

        // 命中定位：只在结论是"命中"时补跑一次 matchTemplate 取峰值坐标
        // （必须在 scaledGray 释放之前）。等待期不受影响，命中时多花一次匹配，
        // 换来"把目标圈出来"的显示能力；这次匹配同样走局部搜索，所以很便宜。
        // 同时把峰值位置记成下一帧的局部搜索范围 —— 这是"跟手"的关键。
        // 诊断：强制全屏帧无条件打一行分数分布 —— 包括"根本没命中"的情况。
        // 只看命中帧的日志会漏掉最要紧的信息：小目标到底差多远、最优档位落在哪。
        if (forceFullScan) {
            android.util.Log.e(
                "SWDiag",
                "全屏帧分数：模板 ${templateBaseWidth.toInt()}x${templateBaseHeight.toInt()} " +
                    "档位 ${keyScores.size} 个 " +
                    keyScores.entries.joinToString(" ") { "%.3f(%.3f)".format(it.key, it.value) } +
                    " 最终 best=%.3f@%.3f 阈值=%.2f 尝试=$tried".format(best, bestKey, threshold)
            )
        }
        lastHitRect = null
        trackRect = null
        val merged = ArrayList<android.graphics.Rect>()
        var firstTrack: org.opencv.core.Rect? = null
        if (best >= threshold - 0.10 && bestKey > 0) {
            // 要定位的档位：最高分那一档，再加上其他"分数够格"的档位。
            // 同一张图在屏幕上出现两次、尺寸不同时，两个实例会分别在各自最合适的档位得分最高；
            // 只重跑最高分那一档，另一个尺寸就永远圈不出来
            //（实测：同一张娃娃图的小头像 + 大图，只圈出了小的那个）。
            val keysToLocate = ArrayList<Double>(MAX_LOCATE_KEYS)
            keysToLocate.add(bestKey)
            for (k in goodKeys) {
                if (keysToLocate.size >= MAX_LOCATE_KEYS) break
                if (!keysToLocate.contains(k)) keysToLocate.add(k)
            }
            for (key in keysToLocate) {
                val t = locateAt(key, onAlt, merged, scaledGray, scale)
                if (firstTrack == null) firstTrack = t
            }
            // 诊断：强制全屏帧打一行，看"多档位定位"到底圈出了几个框
            if (forceFullScan) {
                android.util.Log.e(
                    "SWDiag",
                    "全屏帧定位：档位 ${keysToLocate.size} 个 → 本帧 ${merged.size} 个框 " +
                        merged.joinToString(" ") { "(${it.left},${it.top},${it.width()}x${it.height()})" }
                )
            }
            // 下一帧的局部搜索以"最高分那一档"的峰值位置为中心 —— 这是"跟手"的关键
            trackRect = firstTrack
        }
        // 框的更新规则（这里踩过坑，写清楚免得再犯）：
        //
        //  - 全屏帧：本帧扫的是整块屏幕，结果就是全部真相 → **直接替换**。
        //    不能拿新框去和旧框按位置配对、配对不上就"新增"：屏幕一滑动，目标位移就超过
        //    nearBox 的判定距离（较大框的一半），旧位置的框留在表里、新位置的框又加进来，
        //    同一个目标出两个框、越滑越多（实测："稍微滑动就滞留多个出来"）。
        //    同理也不能把没配上的旧框留着"等宽限期"——滑动时它们永远不会再配上。
        //  - 局部帧：本帧只检查了搜索窗口内，所以窗口内的旧框用本帧结果替换（跟随目标），
        //    窗口外的旧框保持不动并计龄（它们本帧根本没被检查过，不代表消失）。
        val searchWin = activeSearch
        val nextBoxes = ArrayList<android.graphics.Rect>()
        val nextAges = ArrayList<Int>()
        if (searchWin == null) {
            for (b in merged) {
                if (nextBoxes.size >= MAX_TARGETS) break
                nextBoxes.add(b); nextAges.add(0)
            }
        } else {
            for (i in keptBoxes.indices) {
                val b = keptBoxes[i]
                val cx = b.centerX(); val cy = b.centerY()
                val inside = cx >= searchWin.x && cx < searchWin.x + searchWin.width &&
                    cy >= searchWin.y && cy < searchWin.y + searchWin.height
                // 窗口内的旧框：本帧查过了，没被本帧结果覆盖就说明它已经不在了
                if (inside) continue
                if (merged.any { nearBox(it, b) }) continue
                val age = keptAge[i] + 1
                if (age <= BOX_GRACE_FRAMES && nextBoxes.size < MAX_TARGETS) {
                    nextBoxes.add(b); nextAges.add(age)
                }
            }
            for (b in merged) {
                if (nextBoxes.size >= MAX_TARGETS) break
                if (nextBoxes.none { nearBox(it, b) }) { nextBoxes.add(b); nextAges.add(0) }
            }
        }
        keptBoxes.clear(); keptBoxes.addAll(nextBoxes)
        keptAge.clear(); keptAge.addAll(nextAges)
        lastHitRects = keptBoxes.map { android.graphics.Rect(it) }
        lastHitRect = lastHitRects.firstOrNull()
        recordLocated(lastHitRects)
        activeSearch = null

        scaledGray.release(); scaledEdge.release()
        // 只有"像样的分数"才更新首选档。
        // 否则每次未命中都会把首选档改写成扫出来的噪声档位，等目标再次出现时，
        // 第一档试的是那个噪声档位、接着仍要把全部档位跑一遍 ——
        // 这正是"命中 → 丢失 → 再次命中要等很久、警报断断续续"的直接来源。
        if (bestKey > 0 && best >= threshold - PREFERRED_KEEP_MARGIN) {
            preferredScale = bestKey
            // 精修命中的是"不在缓存里的档位"，下一帧就享受不到"第一档直接确认"。
            // 把它补进缓存，稳态才快得起来；同时设上限防止目标尺寸连续变化时无限增长。
            if (!templateScaledCache.containsKey(bestKey)) cacheLearnedScale(bestKey)
        }
        lastBestKey = bestKey
        lastScalesTried = tried
        lastMatchCostMs = (System.nanoTime() - startedAt) / 1_000_000
        return if (best < 0) 0.0 else best
    }

    /**
     * 在指定缩放档位上定位目标，把框并进 [merged]。
     *
     * 单独抽出来，是为了能对多个档位各跑一次：同一张图在屏幕上出现两次、尺寸不同时，
     * 两个实例会分别在各自最合适的档位得分最高 —— 只重跑最高分那一档就只圈得出一个。
     *
     * @return 该档位最高峰的基准坐标（作为下一帧的局部跟踪中心）；没有则为 null
     */
    private fun locateAt(
        key: Double,
        onAlt: Boolean,
        merged: MutableList<android.graphics.Rect>,
        scaledGray: Mat,
        scale: Double
    ): org.opencv.core.Rect? {
        var tempTpl: Mat? = null
        var track: org.opencv.core.Rect? = null
        try {
            val entry = templateScaledCache[key]
            val cached = if (onAlt) entry?.third ?: entry?.first else entry?.first
            // 关键：精修阶段的档位是"粗档位 × 系数"算出来的新浮点值，用它在缓存里查是查不到的
            //（键是粗档位的原始值）—— 那就会出现"匹配命中、声音响了，但位置拿不到、框永远不出现"。
            // 所以拿不到缓存就按基准尺寸现场缩放一份模板。
            val tpl = cached ?: run {
                val tw = (templateBaseWidth * key).toInt()
                val th = (templateBaseHeight * key).toInt()
                if (tw < 8 || th < 8) {
                    null
                } else {
                    val src = if (onAlt) templateGrayAlt ?: templateGray else templateGray
                    Mat().also {
                        resizeSmart(src, it, Size(tw.toDouble(), th.toDouble()))
                        tempTpl = it
                    }
                }
            }
            if (tpl == null) return null
            val search = activeSearch
            val usable = search != null &&
                search.width >= tpl.cols() && search.height >= tpl.rows()
            val sg = if (usable) scaledGray.submat(search!!) else scaledGray
            val offX = if (usable) search!!.x else 0
            val offY = if (usable) search!!.y else 0
            val res = Mat()
            try {
                Imgproc.matchTemplate(sg, tpl, res, Imgproc.TM_CCOEFF_NORMED)
                val mm = Core.minMaxLoc(res)
                val peak = mm.maxVal
                val inv = 1.0 / scale
                locateRuns++
                lastLocatePeak = peak
                // 峰值位置先按结果图坐标（相对搜索区）收集，最后统一换算成 roi 坐标
                var peaks: List<IntArray> = emptyList()
                if (peak >= threshold - 0.10) {
                    // 复用一个缓冲：全屏搜索时结果矩阵是百万级 float，
                    // 每帧新建几 MB 会造成 GC 抖动，直接拖慢响应（"不灵敏"的元凶之一）。
                    val need = res.cols() * res.rows()
                    if (peakBuf.size < need) peakBuf = FloatArray(need)
                    res.get(0, 0, peakBuf)
                    // 第一个位置固定取 minMaxLoc 的全局最高点，其余同屏目标再隔点扫描。
                    // 这正是"声音响、框不出现"的根因：只靠隔点扫描时最高点落在奇数行/列就会被跳过，
                    // 而峰很尖、邻点过不了 0.97 的门槛 → 列表为空。详见 PeakScan。
                    // 去重也一并改成同一坐标系（原来拿 roi 坐标和搜索区坐标比，局部跟踪时根本去不了重）。
                    peaks = PeakScan.collect(
                        peakBuf, res.cols(), res.rows(),
                        mm.maxLoc.x.toInt(), mm.maxLoc.y.toInt(),
                        cut = (peak * 0.97).toFloat(),
                        minDist = maxOf(20, (maxOf(tpl.cols(), tpl.rows()) * 0.6).toInt()),
                        step = SCAN_STEP,
                        maxTargets = MAX_TARGETS
                    )
                } else {
                    locateLowPeak++
                }
                for (p in peaks) {
                    val box = android.graphics.Rect(
                        ((p[0] + offX) * inv).toInt(), ((p[1] + offY) * inv).toInt(),
                        ((p[0] + offX + tpl.cols()) * inv).toInt(),
                        ((p[1] + offY + tpl.rows()) * inv).toInt()
                    )
                    // 不同档位会把同一个目标各圈一次，合并时按"中心距 < 两者中较大框的一半"去重。
                    val dup = merged.any { nearBox(it, box) }
                    if (!dup && merged.size < MAX_TARGETS) merged.add(box)
                }
                track = peaks.firstOrNull()?.let { p ->
                    org.opencv.core.Rect(p[0] + offX, p[1] + offY, tpl.cols(), tpl.rows())
                }
            } finally {
                res.release()
                if (usable) sg.release()
            }
        } catch (e: Exception) {
            locateErrors++
            lastLocateError = "${e.javaClass.simpleName}: ${e.message}"
            android.util.Log.e(TAG, "命中定位失败", e)
        } finally {
            tempTpl?.release()
        }
        return track
    }

    /**
     * 两个框是不是同一个目标：中心距 < 两者中较大框的一半。
     * 基准必须取较大的那个框 —— 两个框尺寸差一倍时（同一目标的不同尺寸实例），
     * 用较小的那个自己的半宽会判不出重复，表现就是"同一个目标上叠了两个框"。
     */
    private fun nearBox(a: android.graphics.Rect, b: android.graphics.Rect): Boolean {
        val dx = (a.centerX() - b.centerX()).toDouble()
        val dy = (a.centerY() - b.centerY()).toDouble()
        val lim = maxOf(a.width(), a.height(), b.width(), b.height()) / 2.0
        return kotlin.math.hypot(dx, dy) < lim
    }

    /** 把精修学到的档位并入缓存（只留最近几个）。挤掉最旧的，但绝不挤掉当前首选档 ——
     *  否则首选档被清掉，下一帧就无法在第一档确认，只能把全部档位重跑一遍，
     *  表现为"命中一会儿、掉一会儿、过十几秒又好了"。 */
    private fun cacheLearnedScale(k: Double) {
        if (templateScaledCache.containsKey(k)) return
        val victim = learnedScales.firstOrNull { it != preferredScale }
        if (learnedScales.size >= LEARNING_CAP && victim != null) {
            learnedScales.remove(victim)
            templateScaledCache.remove(victim)?.let { e ->
                e.first.release(); e.second.release(); e.third?.release()
            }
        }
        if (learnedScales.size >= LEARNING_CAP) return
        addScale(k, templateBaseWidth, templateBaseHeight)
        if (templateScaledCache.containsKey(k)) learnedScales.addLast(k)
    }

    /** 屏幕尺寸变化（旋转）后同步缩放基准。档位区间与屏幕宽无关，不需要重建缓存 */
    fun updateScreenWidth(px: Int) {
        if (px <= 0 || px == screenWidthPx) return
        screenWidthPx = px
        val e = BASE_WIDTH / (px * templateDownScale)
        expectedScale = e
        if (templateScaledCache.containsKey(e)) preferredScale = e
        Log.d(TAG, "屏幕尺寸变化：宽 $px，期望倍率更新为 ${"%.3f".format(e)}")
    }

    /** 是否有"已过阈值、还差一帧确认"的连击在等：这种帧不能被快速通道跳过 */
    fun isConfirming(): Boolean = gate.isConfirming

    /** 运行状态：设置页里展示，出问题时可以直接截图/复制反馈 */
    // 诊断：最近一次匹配耗时、实际试过的档位数、本次判定需要的确认帧数
    @Volatile var lastMatchCostMs = 0L; private set
    /** 最近一次命中目标的位置（roi 像素坐标），供悬浮窗把目标圈出来 */
    @Volatile var lastHitRect: android.graphics.Rect? = null
        private set
    /** 最近一次命中的**全部**位置：同屏有多个相同目标时把它们都圈出来 */
    @Volatile var lastHitRects: List<android.graphics.Rect> = emptyList()
        private set
    /** 局部跟踪的搜索范围（匹配基准坐标系，OpenCV 的 Rect）；为空表示全屏搜索 */
    private var activeSearch: org.opencv.core.Rect? = null
    /** 上一次命中位置（匹配基准坐标系），用来生成下一帧的局部搜索范围 */
    private var trackRect: org.opencv.core.Rect? = null
    /** 多峰值扫描复用的缓冲（只在图像线程访问） */
    private var peakBuf = FloatArray(0)

    // ── 命中定位的累计诊断（暂停/清连击都不清零）──
    // 以前运行状态只显示"当前这一刻有没有位置"，而用户为了看状态会先暂停，
    // 暂停会清掉命中标记 —— 于是读数永远是"无"，根本分不清问题出在哪一层。
    /** 定位块实际跑了几次（分数到了 阈值−0.10 才会跑） */
    @Volatile var locateRuns = 0; private set
    /** 其中给出了位置的次数 */
    @Volatile var locateOk = 0; private set
    /** 定位时峰值没到门槛的次数（灰度峰值 < 阈值−0.10） */
    @Volatile var locateLowPeak = 0; private set
    /** 定位抛异常的次数，以及最后一次异常 */
    @Volatile var locateErrors = 0; private set
    @Volatile var lastLocateError: String? = null; private set
    /** 最近一次定位的峰值 */
    @Volatile var lastLocatePeak = -1.0; private set
    /** 最近一次**成功**定位的结果与时刻（elapsedRealtime），不会被下一帧清空 */
    @Volatile var lastLocatedRects: List<android.graphics.Rect> = emptyList(); private set
    @Volatile var lastLocatedAt = 0L; private set

    private fun recordLocated(boxes: List<android.graphics.Rect>) {
        if (boxes.isEmpty()) return
        locateOk++
        lastLocatedRects = boxes
        lastLocatedAt = android.os.SystemClock.elapsedRealtime()
    }
    @Volatile var lastScalesTried = 0; private set
    @Volatile var lastRequiredFrames = 0; private set

    fun statusText(): String {
        val mode = when (currentMode) {
            MODE_TEXT -> "纯文字"
            MODE_MIXED -> "混合"
            else -> "纯图像"
        }
        val scaleInfo = if (lastBestKey > 0) "${"%.3f".format(lastBest)} @档${"%.3f".format(lastBestKey)}"
        else "%.3f".format(lastBest)
        // 最小可识别目标宽度（屏幕上多少像素）：低于它就别指望了，直接告诉用户
        val minScale = templateScaledCache.keys.minOrNull() ?: 0.0
        val minTargetPx = if (minScale > 0 && screenWidthPx > 0) {
            (minScale * templateBaseWidth * screenWidthPx / BASE_WIDTH).toInt()
        } else 0
        val scaleLine = "缩放档　${templateScaledCache.size} 档，期望 ${"%.3f".format(expectedScale)}" +
            if (minTargetPx > 0) "（屏幕上小于约 ${minTargetPx}px 的目标识别不到）" else ""
        return "匹配模式　$mode\n" +
            "屏幕宽　${screenWidthPx}px（缩放基准 ${BASE_WIDTH.toInt()}）\n" +
            "模板　${templateBaseWidth.toInt()}×${templateBaseHeight.toInt()}（$preprocessNote${if (hasAltVariant) " · 抠图双变体" else ""}）\n" +
            "$scaleLine\n" +
            "最近匹配　$scaleInfo\n" +
            "耗时　匹配 ${lastMatchCostMs}ms（试了 ${lastScalesTried} 档）　需确认 ${lastRequiredFrames} 帧\n" +
            "阈值　${"%.2f".format(threshold)}　退化模板=$isDegenerateTemplate　边缘权重=${"%.2f".format(edgeWeight)}"
    }

    /**
     * 单档匹配：灰度分 + 边缘分加权。
     *
     * [activeSearch] 是"局部跟踪"的搜索范围（匹配基准坐标系）：命中之后只在上一帧位置
     * 附近找，搜索面积能降好几倍，matchTemplate 的耗时随之下降 —— 快速滑动时最缺这个。
     * 用字段而不是参数传递，是为了不动十几处调用点。
     *
     * 本函数只读共享状态、不写任何字段：并行匹配会在多个线程上同时调用它。
     */
    private fun matchOne(
        scaledGray: Mat,
        scaledEdge: Mat,
        tplGray: Mat,
        tplEdge: Mat
    ): Double {
        if (tplGray.cols() > scaledGray.cols() || tplGray.rows() > scaledGray.rows()) return -1.0

        // 搜索区必须容得下模板，否则回退全屏（宁可慢也不能越界）
        val search = activeSearch
        val usable = search != null &&
            search.width >= tplGray.cols() && search.height >= tplGray.rows()
        val sg = if (usable) scaledGray.submat(search!!) else scaledGray

        val rGray = Mat(); Imgproc.matchTemplate(sg, tplGray, rGray, Imgproc.TM_CCOEFF_NORMED)
        val sGray = Core.minMaxLoc(rGray).maxVal
        rGray.release()
        if (usable) sg.release()

        // 灰度分低到"即使边缘分满分也够不到阈值"时，没必要再跑一次 matchTemplate：
        // 非匹配帧（也就是等待期的大多数帧）能省掉一半开销。
        // 门槛从 threshold-0.30 收到 threshold-0.15：噪声水平通常在 0.3~0.4，
        // 原来的门槛让等待期几乎每档都要多跑一次边缘匹配。
        // 真命中时灰度分远高于此（实测 0.9+），不受影响。
        var sEdge = 0.0
        if (edgeWeight > 0.0 && sGray >= threshold - 0.15) {
            // 边缘图用同一个搜索范围，否则两者坐标不一致
            val seg = if (usable && scaledEdge.cols() >= tplEdge.cols() &&
                scaledEdge.rows() >= tplEdge.rows()
            ) scaledEdge.submat(search!!) else scaledEdge
            val rEdge = Mat(); Imgproc.matchTemplate(seg, tplEdge, rEdge, Imgproc.TM_CCOEFF_NORMED)
            sEdge = Core.minMaxLoc(rEdge).maxVal; rEdge.release()
            if (seg !== scaledEdge) seg.release()
        }
        // 边缘项只作为加分项：小目标缩放后边缘图很稀疏，sEdge 抖动偏低时
        // 不应该反过来把灰度分拖下来（表现为"小目标只能偶尔命中"）
        val combined = sGray * (1.0 - edgeWeight) + sEdge * edgeWeight
        return maxOf(sGray, combined)
    }

    /** 透明掩码（255 = 透明）；没有真正的透明区时返回 null。与是否裁剪无关 */
    private fun alphaMaskOf(m: Mat): Mat? {
        val ch = ArrayList<Mat>(4)
        Core.split(m, ch)
        val alpha = ch.getOrNull(3)
        var mask: Mat? = null
        if (alpha != null) {
            val opaque = Mat()
            Imgproc.threshold(alpha, opaque, 250.0, 255.0, Imgproc.THRESH_BINARY)
            if (Core.countNonZero(opaque) < opaque.total().toInt()) {
                mask = Mat()
                Imgproc.threshold(alpha, mask, 250.0, 255.0, Imgproc.THRESH_BINARY_INV)
            }
            opaque.release()
        }
        ch.forEach { it.release() }
        return mask
    }

    /**
     * 剥掉抠图（带透明通道）四周的透明区，只保留内容；只裁四周，内容本身完全不动。
     * 透明区不填色，由调用方准备"填黑 / 填白"两个变体。
     *
     * 不透明模板**不去背景**，整幅参与匹配。
     * v1.8.1~v1.8.52 里有一段"以边框中位数为背景色裁掉纯色底"的逻辑，但它先释放了灰度图再用，
     * 每次都抛异常后按原图处理 —— 也就是说实际行为一直是"整幅匹配"。
     * 修好它之后离线实测（与本类同一流程）：同底色不变；深底模板放到浅色底上从 0.11~0.19 只升到
     * 0.27~0.44，仍远低于阈值；蓝/灰底大多持平，偶有 −0.03。几乎不能把"认不出"变成"认出"，
     * 还可能轻微拉低分数，所以按用户决定不启用，只去掉这条必然报错的路径。
     * 真要做到"换底色也认得出"，需要让背景像素完全不参与打分（带掩码的模板匹配），另行评估。
     */
    private fun stripBackground(src: Mat): Pair<Mat, Mat?>? {
        val w = src.cols(); val h = src.rows()
        if (w < 8 || h < 8) return null

        val ch = ArrayList<Mat>(4)
        Core.split(src, ch)

        val content = Mat()
        var transparent: Mat? = null
        val alpha = ch.getOrNull(3)
        if (alpha != null) {
            val opaque = Mat()
            Imgproc.threshold(alpha, opaque, 250.0, 255.0, Imgproc.THRESH_BINARY)
            if (Core.countNonZero(opaque) < opaque.total().toInt()) {
                opaque.copyTo(content)
                transparent = Mat()
                Imgproc.threshold(alpha, transparent, 250.0, 255.0, Imgproc.THRESH_BINARY_INV)
            }
            opaque.release()
        }

        ch.forEach { it.release() }
        if (content.empty()) {
            // 不透明模板：整幅参与匹配（原因见上方注释）
            content.release()
            preprocessNote = "不透明，整幅参与匹配"
            return null
        }
        return cropToContent(src, content, transparent, w, h)
    }

    /** 按内容掩码裁掉四周空白；返回（裁剪结果, 裁剪后的透明掩码）；不合理时返回 null */
    private fun cropToContent(src: Mat, content: Mat, transparent: Mat?, w: Int, h: Int): Pair<Mat, Mat?>? {
        if (content.empty()) { transparent?.release(); return null }
        val points = Mat()
        Core.findNonZero(content, points)
        content.release()
        if (points.empty()) { points.release(); transparent?.release(); return null }
        val box = Imgproc.boundingRect(points)
        points.release()

        // 保守约束：内容框太小、或本来就几乎占满整图，就不动它
        if (box.width < 12 || box.height < 12) { transparent?.release(); return null }
        if (box.width >= w - 2 && box.height >= h - 2) { transparent?.release(); return null }

        // 留 8px 边距：宁可多留一点背景，也不能把内容裁缺角
        val pad = 8
        val x0 = (box.x - pad).coerceAtLeast(0)
        val y0 = (box.y - pad).coerceAtLeast(0)
        val x1 = (box.x + box.width + pad).coerceAtMost(w)
        val y1 = (box.y + box.height + pad).coerceAtMost(h)
        val rect = Rect(x0, y0, x1 - x0, y1 - y0)
        val cropped = Mat(src, rect).clone()

        // 透明区不做任何"填色"：填什么都会在某一种底色上变成错误的内容。
        // 只把透明掩码一起裁出来，由调用方准备"填黑/填白"两个变体。
        val maskCrop = transparent?.let { t ->
            val m = Mat(t, rect).clone()
            t.release()
            m
        }
        return Pair(cropped, maskCrop)
    }

    private fun processFinalScore(score: Double, onResult: (Boolean) -> Unit) {
        lastBest = score
        // 强命中：明显超过阈值、且绝对分足够高
        // 纯图像是确定性的模板匹配，只要比阈值高出一截就一帧定论 ——
        // 原来还要求绝对分 ≥0.92，导致 0.79 这种明确命中还要再等一帧，
        // 在慢帧率下就表现为"分数已达标、响铃却延迟两三秒"。
        // 含 OCR 的模式分数来自识别文本，单帧可能抖动，仍然按原规则多帧确认。
        val strong = if (currentMode == MODE_IMAGE) {
            score >= threshold + IMAGE_STRONG_MARGIN
        } else {
            score >= maxOf(threshold + STRONG_MARGIN, STRONG_SCORE)
        }
        // 纯图像是确定性的模板匹配，强命中一帧即可定论；
        // 含 OCR 的模式分数来自识别文本，短目标单帧就可能抖动/幻觉，
        // 所以即使强命中也至少保留两帧确认，不做“一帧即报”
        val required = when {
            // 极高置信度：一帧定论（文字模式每次识别几百毫秒，多等一帧就是又一轮 OCR）
            score >= VERY_STRONG_SCORE -> 1
            !strong -> needStreak
            currentMode == MODE_IMAGE -> 1
            else -> maxOf(2, needStreak / 2)
        }
        if (required != lastRequiredFrames) lastRequiredFrames = required
        // 确认过一次之后分数仍在阈值以上就持续算命中（见 HitGate：原来确认即清零，会逐帧交替）
        onResult(gate.offer(score, threshold, required))
    }

    fun lastScore() = lastBest

    // 暂停采集时清空连击计数与确认状态，防止恢复后旧连击导致误报
    fun resetStreak() { gate.reset(); lastBest = -1.0; keptBoxes.clear(); keptAge.clear() }

    @Synchronized
    fun release() {
        templateGray.release(); templateEdge.release()
        templateScaledCache.values.forEach { it.first.release(); it.second.release() }
        templateScaledCache.clear()
        scaleOrder = emptyList()
        preferredScale = -1.0
    }
}
