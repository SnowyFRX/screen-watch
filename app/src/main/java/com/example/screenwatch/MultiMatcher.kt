package com.example.screenwatch

import android.graphics.BitmapFactory
import org.opencv.core.Mat

/** 同屏最多圈出多少个目标（多个模板合并之后的总上限，不是每个模板各算一份） */
private const val MAX_LOCATED_TOTAL = 4

/**
 * 多规则并行匹配器。
 *
 * 内部是"一个模板一个 [ImageMatcher]"，对外暴露与单模板一致的接口，
 * 所以服务层的判定、阈值、诊断逻辑一行都不用改 —— 只是从"单模板命中"变成"任一模板命中"。
 *
 * 算力策略（总预算守恒 + 主模板优先）：
 *   总预算 = 单模板默认档位数 × (1 / 识别区域面积比)，也就是"框选区域后省下来的算力"。
 *   主模板拿约一半保证准确度，其余模板平分剩下的，但每个至少 3 档
 *   （更少就失去意义，那种情况下该模板本轮不参与，由 [TemplateStore.MAX_PARALLEL] 限制数量）。
 */
class MultiMatcher(
    rules: List<TemplateRule>,
    baseThreshold: Double = 0.78,
    private val needStreak: Int = 2,
    screenWidthPx: Int = 0,
    regionAreaRatio: Double = 1.0,
    /** 并行匹配的线程数（主界面开关；1 = 关，走串行） */
    val parallelThreads: Int = 1
) {
    /**
     * 并行匹配的线程池：只在开关打开时创建，所有模板共用；release() 时关闭。
     * 必须声明在 init 之前 —— init 里建匹配器时就要把它传进去。
     */
    private val pool: java.util.concurrent.ExecutorService? =
        if (parallelThreads > 1) {
            java.util.concurrent.Executors.newFixedThreadPool(parallelThreads) { r ->
                Thread(r, "MatchWorker").apply { isDaemon = true }
            }
        } else null

    /** 每条规则运行时的匹配器与状态 */
    class Slot(val rule: TemplateRule, val matcher: ImageMatcher?) {
        /** 上一帧是否命中（用来判断"刚出现"） */
        var wasPresent = false
    }

    val slots: List<Slot>
    val primaryRuleId: String?

    /** 最近一次命中的规则 id（提醒音按它选） */
    @Volatile var lastHitRuleId: String? = null
        private set

    @Volatile var threshold: Double = baseThreshold
        set(value) {
            field = value
            // 自动阈值调整会改这个值，必须同步给每条模板的匹配器
            slots.forEach { it.matcher?.threshold = value }
        }
    var currentMode: Int = ImageMatcher.MODE_IMAGE
        private set
    var textThreshold: Double = 0.78
    var isDegenerateTemplate: Boolean = false
        private set
    var preprocessNote: String = "未处理"
        private set

    @Volatile var lastMatchCostMs = 0L
        private set
    @Volatile var lastScalesTried = 0
        private set
    @Volatile var lastRequiredFrames = 0
        private set
    @Volatile private var lastBest = -1.0

    private val primarySlot: Slot?

    /** 帧计数：跟踪期间用来给非跟踪模板降频 */
    private var frameCount = 0L

    init {
        val activeAll = rules.filter { it.enabled }.take(TemplateStore.MAX_PARALLEL)
        val primary = activeAll.firstOrNull { it.isPrimary } ?: activeAll.firstOrNull()
        primaryRuleId = primary?.id

        val budget = (ImageMatcher.DEFAULT_SCALE_STEPS / regionAreaRatio.coerceIn(0.03, 1.0))
            .toInt().coerceIn(ImageMatcher.DEFAULT_SCALE_STEPS, ImageMatcher.SCALE_STEPS_CAP)
        // 主模板**不再减半**。原来这里是 maxOf(6, budget*0.5)：4 个模板时主模板只剩 6 档，
        // 而 377x443 的模板要覆盖 0.085~2.865 的范围，6 档的相邻比是 1.79 ——
        // 41px 的头像正好落在 32px 和 65px 两档中间，两侧都差 28% 以上，分数卡在 0.35，
        // 再怎么调阈值也救不回来。减半省下的那点算力，代价是主模板彻底认不出小目标。
        // 现在档位数由"相邻档位尺寸比"反推（见 ImageMatcher 的 MAX_SCALE_GAP），
        // 这里的预算只作为下限提示，不再往上砍。
        val primarySteps = budget
        // 副模板各拿满预算，而不是把剩余预算均分。
        // 全屏时预算只有 10 档：主模板占 6，两个副模板各分 2 —— 低于 3 档还会被整批剔除，
        // 于是"加了模板却压根没跑"（症状很骗人：特意框选识别区域后反而认得出了，
        // 因为框选把预算放大到 26 档，均分之后才够 3 档）。
        // 档位太稀的副模板同样认不出目标 —— 那只是白耗电，不如让它在轮到的那一帧真正扫一遍。
        // 预算守恒改由 feed() 的轮转保证：每帧只让一个副模板满档位上场，主模板每帧照常参与。
        val active = activeAll

        slots = if (active.isEmpty()) {
            // 一个模板都没有：纯文字模式本来就不需要模板，但原来这里一个槽都不建，
            // feed() 拿不到主模板就直接判"未命中"—— 不加模板时纯文字模式永远不会提醒
            // （v1.8.26 引入多模板后就是这样，模拟器上实测：45 秒内 OCR 一次都没跑）。
            // 补一个不带模板图的匹配器：它只走 OCR；图像/混合模式下没有模板照样得 0 分，
            // 而那两种模式在主界面本来就要求先添加模板。
            listOf(
                Slot(
                    TemplateRule(id = TEXT_ONLY_ID, name = "文字", imagePath = ""),
                    ImageMatcher(
                        null,
                        threshold = threshold,
                        needStreak = needStreak,
                        screenWidthPx = screenWidthPx,
                        regionAreaRatio = regionAreaRatio
                    )
                )
            )
        } else active.map { rule ->
            val steps = if (rule.id == primary?.id) primarySteps else budget
            Slot(rule, createMatcher(rule, steps, screenWidthPx, regionAreaRatio))
        }
        primarySlot = slots.firstOrNull { it.rule.id == primary?.id } ?: slots.firstOrNull()

        // 诊断：副模板是否真的拿到了档位、有没有被整批剔除。
        // 旧逻辑在全屏（预算 10 档）且 ≥2 个副模板时会把它们全部丢掉，
        // 而界面上完全看不出异常 —— 只看得到"加了模板却没反应"。
        android.util.Log.e(
            "SWDiag",
            "多模板槽位 ${slots.size} 个（候选 ${activeAll.size} 个）　" +
                "主模板档位=$primarySteps　副模板档位=$budget　每帧轮转 1 个副模板"
        )

        // 预处理诊断文案与"是否退化模板"以主模板为准
        primarySlot?.matcher?.let {
            preprocessNote = it.preprocessNote
            isDegenerateTemplate = it.isDegenerateTemplate
            textThreshold = it.textThreshold
        }
    }

    private fun createMatcher(
        rule: TemplateRule,
        steps: Int,
        screenWidthPx: Int,
        regionAreaRatio: Double
    ): ImageMatcher? {
        return try {
            val bmp = BitmapFactory.decodeFile(rule.imagePath)
            if (bmp == null) {
                android.util.Log.e("ScreenWatch", "模板解码失败: ${rule.name}")
                null
            } else {
                ImageMatcher(
                    bmp,
                    threshold = threshold,
                    needStreak = needStreak,
                    screenWidthPx = screenWidthPx,
                    regionAreaRatio = regionAreaRatio,
                    scaleStepsOverride = steps,
                    matchPool = pool
                ).also { bmp.recycle() }
            }
        } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "创建模板匹配器失败: ${rule.name}", e)
            null
        }
    }

    /** 是否有任何一条模板可用于匹配；没有就整体不可用 */
    val hasUsableTemplate: Boolean
        get() = slots.any { it.matcher?.hasUsableTemplate == true }

    fun setMode(mode: Int, text: String) {
        currentMode = mode
        slots.forEach { it.matcher?.setMode(mode, text) }
    }

    /**
     * 跑一帧。
     * 图像模式：所有启用的模板各跑一次（顺序执行，总开销由档位预算控制）。
     * 文字/混合模式：只跑主模板 —— 多模板并行的目标是"多个图像模板各自提醒"。
     */
    fun feed(screen: Mat, onResult: (Boolean) -> Unit) {
        if (currentMode != ImageMatcher.MODE_IMAGE || slots.size <= 1) {
            val p = primarySlot
            val m = p?.matcher
            if (p == null || m == null) {
                onResult(false)
                return
            }
            m.feed(screen) { hit ->
                if (hit) lastHitRuleId = p.rule.id
                p.wasPresent = hit
                lastMatchCostMs = m.lastMatchCostMs
                lastScalesTried = m.lastScalesTried
                lastRequiredFrames = m.lastRequiredFrames
                lastBest = m.lastScore()
                onResult(hit)
            }
            return
        }

        var anyHit = false
        var newlyHit: String? = null
        var bestScore = -1.0
        var bestRule: String? = null
        var cost = 0L
        var scales = 0
        var required = 0

        frameCount++
        // 副模板满档位扫描很贵，所以每帧只轮一个上场：主模板每帧必定参与
        // （它决定提醒的响应速度），副模板依次轮流 —— 总开销与单模板时基本持平，
        // 而每个副模板轮到的那一帧都是满档位扫描，识别率不再靠"框选识别区域"来救。
        // 跳过的副模板保留上一帧的 wasPresent 与 lastHitRects，不会因此丢框。
        val secondaries = slots.filter { it.rule.id != primaryRuleId }
        val rotatedId = if (secondaries.isEmpty()) null
            else secondaries[(frameCount % secondaries.size).toInt()].rule.id
        for (slot in slots) {
            val isPrimary = slot.rule.id == primaryRuleId
            if (!isPrimary && slot.rule.id != rotatedId) continue
            val m = slot.matcher ?: continue
            var hit = false
            m.feed(screen) { h -> hit = h }
            val score = m.lastScore()
            if (score > bestScore) {
                bestScore = score
                bestRule = slot.rule.id
            }
            cost += m.lastMatchCostMs
            scales += m.lastScalesTried
            required = maxOf(required, m.lastRequiredFrames)
            // "刚出现"优先：从无到有的模板夺取提醒音
            if (hit && !slot.wasPresent) newlyHit = slot.rule.id
            if (hit) anyHit = true
            slot.wasPresent = hit
        }

        lastMatchCostMs = cost
        lastScalesTried = scales
        lastRequiredFrames = required
        lastBest = bestScore
        lastHitRuleId = newlyHit ?: if (anyHit) bestRule else null
        onResult(anyHit)
    }

    /**
     * 本帧给出了位置的模板：优先正在命中的那些，其次任何本帧定位成功的。
     *
     * 不再只认 wasPresent：连击确认帧（分数过了阈值、还差一帧）里 wasPresent 是 false，
     * 但匹配器其实已经算出了位置；而暂停会清掉 wasPresent —— 只认它就会白白丢位置。
     * "什么时候显示框"仍由服务层按最近一次确认命中的时间决定，这里只负责"位置在哪"。
     *
     * 返回的是一个列表：多个模板同时命中时，每个模板的位置都要送到覆盖层，
     * 否则警报都响了、屏幕上却只画得出一个框。
     */
    private fun locatedSlots(): List<Slot> {
        val present = slots.filter { it.wasPresent && it.matcher?.lastHitRects?.isNotEmpty() == true }
        // 本帧确实有确认命中的模板时只认它们，避免把别的模板上一帧的残留位置混进来
        return present.ifEmpty { slots.filter { it.matcher?.lastHitRects?.isNotEmpty() == true } }
    }

    /** 最近命中目标的位置（ROI 像素坐标）；本帧没有任何模板给出位置时为 null */
    val lastHitRect: android.graphics.Rect?
        get() = lastHitRects.firstOrNull()

    /** 最近命中的全部位置：同屏多个相同目标、以及多个模板同时命中，都要圈出来 */
    val lastHitRects: List<android.graphics.Rect>
        get() = locatedSlots().asSequence()
            .flatMap { it.matcher?.lastHitRects?.asSequence() ?: emptySequence() }
            // 上限跟"同屏最多圈几个目标"一致。原来是 8，比单模板的上限（4）还大，
            // 多模板一合并就能同时画出 8 个框 —— 滑动时看起来就是"框滞留、越滑越多"。
            .take(MAX_LOCATED_TOTAL)
            .toList()

    /**
     * 命中定位的累计诊断（运行状态用）：不随暂停清零，暂停后看状态也能看到真实情况。
     * 返回 "键　值" 形式的若干行。
     */
    fun locateDiagnostics(nowMs: Long): String {
        val ms = slots.mapNotNull { it.matcher }
        if (ms.isEmpty()) return "命中定位　没有可用的模板\n"
        val runs = ms.sumOf { it.locateRuns }
        val ok = ms.sumOf { it.locateOk }
        val low = ms.sumOf { it.locateLowPeak }
        val err = ms.sumOf { it.locateErrors }
        val latest = ms.maxByOrNull { it.lastLocatedAt }
        val sb = StringBuilder()
        sb.append("命中定位　")
        if (latest == null || latest.lastLocatedAt == 0L || latest.lastLocatedRects.isEmpty()) {
            sb.append("本次会话还没有定位成功过")
        } else {
            val r = latest.lastLocatedRects[0]
            val ago = (nowMs - latest.lastLocatedAt).coerceAtLeast(0L) / 100 / 10.0
            sb.append("最近 ${ago} 秒前：${r.width()}×${r.height()} @(${r.left},${r.top})")
            if (latest.lastLocatedRects.size > 1) sb.append("（共 ${latest.lastLocatedRects.size} 处）")
        }
        sb.append("\n")
        val peak = ms.maxOf { it.lastLocatePeak }
        sb.append("定位统计　尝试 $runs · 成功 $ok · 峰值不足 $low · 异常 $err")
        if (peak > -1.0) sb.append("（最近峰值 ${String.format("%.3f", peak)}）")
        sb.append("\n")
        ms.firstOrNull { it.lastLocateError != null }?.let {
            sb.append("定位异常　").append(it.lastLocateError).append("\n")
        }
        return sb.toString()
    }

    /** 规则 id → 模板名（命中留证用） */
    fun ruleName(id: String?): String? = slots.firstOrNull { it.rule.id == id }?.rule?.name

    fun updateScreenWidth(px: Int) {
        slots.forEach { it.matcher?.updateScreenWidth(px) }
    }

    fun isConfirming(): Boolean = slots.any { it.matcher?.isConfirming() == true }

    /** 展示用分数：取所有模板里最高的（"有没有东西被认出来"最直观） */
    fun lastScore(): Double {
        val best = slots.mapNotNull { it.matcher?.lastScore() }.maxOrNull() ?: -1.0
        return maxOf(best, lastBest)
    }

    fun resetStreak() {
        slots.forEach {
            it.matcher?.resetStreak()
            // 连击清空时"命中"标记也要一起清：否则暂停后会出现
            // "分数 -1.000 却标着命中"这种自相矛盾的显示
            it.wasPresent = false
        }
        lastBest = -1.0
        lastHitRuleId = null
    }

    fun release() {
        // 先等每个匹配器跑完手上这一帧（release 与 feed 互斥），再关线程池
        slots.forEach { it.matcher?.release() }
        pool?.shutdown()
    }

    /** 诊断文案：逐条列出每个模板的分数，一眼看出是哪一条在命中 */
    fun statusText(): String {
        val sb = StringBuilder()
        slots.forEach { slot ->
            val m = slot.matcher
            sb.append(if (slot.rule.isPrimary) "★ " else "　").append(slot.rule.name).append("　")
            if (m == null) {
                sb.append("模板不可用\n")
            } else {
                sb.append(String.format("%.3f", m.lastScore()))
                    .append(if (slot.wasPresent) "　命中" else "")
                    .append("\n")
            }
        }
        sb.append("匹配耗时 ").append(lastMatchCostMs).append("ms（")
            .append(slots.size).append(" 个模板，试了 ").append(lastScalesTried).append(" 档")
            .append(if (pool != null) "，并行 $parallelThreads 线程）" else "，串行）")
        // 文字/混合模式下图像匹配不参与，"试了 0 档"容易让人以为坏了，这里说清楚
        if (currentMode != ImageMatcher.MODE_IMAGE) {
            sb.append("　文字模式不走图像匹配")
        }
        return sb.toString()
    }

    companion object {
        /** 没有任何模板时那个"只做文字识别"的槽 */
        const val TEXT_ONLY_ID = "text-only"
    }
}
