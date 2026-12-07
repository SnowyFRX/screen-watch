package com.example.screenwatch

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * 依据设备实际性能推荐「活跃/空闲识别间隔」。
 *
 * 只做一次很轻量的 CPU 基准测试（纯 Kotlin 整数/数组运算，不依赖 OpenCV，几十毫秒），
 * 结果按机型指纹缓存，之后启动直接读缓存，不重复测。
 *
 * 推荐思路：活跃间隔决定「目标出现后多久被发现」，越小越灵敏也越费电；
 * 空闲间隔只在开启智能省电、且画面没有变化时生效，越大越省电但重新发现的延迟越高。
 * 因此强机把两者都压小，弱机适当放宽，保证既不吃力也不迟钝。
 */
object DeviceTuner {

    data class Recommendation(
        val tierName: String,
        val activeIntervalMs: Long,
        val idleIntervalMs: Long,
        val smartFrameRate: Boolean,
        val cpuScoreMs: Long,
        val cores: Int,
        val ramGb: Double,
        /** 屏幕像素量（宽×高），用于分档与诊断；0 表示未取到 */
        val screenPixels: Long = 0L,
        val screenWidth: Int = 0,
        val screenHeight: Int = 0
    )

    private const val PREFS = "device_tuning"

    /** 并行匹配建议：用几个线程、是否建议开启、一句理由 */
    data class ParallelAdvice(val threads: Int, val recommended: Boolean, val reason: String)

    /**
     * 并行匹配（把一帧里的缩放档分给几个线程同时算）的建议。
     * 收益：主要是"首次发现"那一帧（要扫十几档）更快；稳态跟踪本来一档就定论，几乎不受影响。
     * 代价：同一时刻多个核满载，更耗电、更热。所以只在核多的强机上建议开，开不开仍由用户决定。
     * 线程数留出 2 个核给界面与系统，最多 4 个（再多收益很小，反而抢占前台应用）。
     */
    fun parallelAdvice(rec: Recommendation): ParallelAdvice {
        val threads = (rec.cores - 2).coerceIn(2, 4)
        val strong = rec.cores >= 6 && (rec.tierName == "旗舰" || rec.tierName == "高端")
        val reason = when {
            rec.tierName == "待检测" -> "设备性能还在检测"
            strong -> "${rec.cores} 核 · ${rec.tierName}：首次发现会明显更快，耗电略增"
            else -> "${rec.cores} 核 · ${rec.tierName}：收益有限，反而更耗电、更热"
        }
        return ParallelAdvice(threads, strong, reason)
    }

    /** 还没有测量结果时的保守兜底值 */
    fun fallback() = Recommendation(
        "待检测", 350L, 1600L, true, 0L,
        Runtime.getRuntime().availableProcessors(), 0.0
    )

    /** 只读缓存，不触发基准测试；机型指纹变了（换机/换 ROM）会返回 null */
    fun cached(context: Context): Recommendation? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getString("fingerprint", null) != fingerprint(context)) return null
        return Recommendation(
            p.getString("tier", "中端") ?: "中端",
            p.getLong("active", 350L),
            p.getLong("idle", 1600L),
            p.getBoolean("smart", true),
            p.getLong("cpu", 0L),
            p.getInt("cores", 8),
            p.getFloat("ram", 6f).toDouble(),
            p.getLong("screenPixels", 0L),
            p.getInt("screenW", 0),
            p.getInt("screenH", 0)
        )
    }

    /** 缓存命中直接返回，否则跑一次基准测试并写缓存 */
    fun recommend(context: Context): Recommendation {
        cached(context)?.let { return it }
        val rec = measure(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("fingerprint", fingerprint(context))
            .putString("tier", rec.tierName)
            .putLong("active", rec.activeIntervalMs)
            .putLong("idle", rec.idleIntervalMs)
            .putBoolean("smart", rec.smartFrameRate)
            .putLong("cpu", rec.cpuScoreMs)
            .putInt("cores", rec.cores)
            .putFloat("ram", rec.ramGb.toFloat())
            .putLong("screenPixels", rec.screenPixels)
            .putInt("screenW", rec.screenWidth)
            .putInt("screenH", rec.screenHeight)
            .apply()
        return rec
    }

    private fun fingerprint(context: Context): String {
        val mem = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(mem)
        // 前缀带版本号：推荐策略变了就让旧缓存失效，重新测一次
        // v3：空闲上限 800ms
        // v4：把屏幕像素量纳入分档（平板/大屏要放宽采样间隔）
        return "v4|${Build.MANUFACTURER}|${Build.MODEL}|${Build.SUPPORTED_ABIS.firstOrNull()}|" +
            "${Runtime.getRuntime().availableProcessors()}|${mem.totalMem / (1024 * 1024)}"
    }

    private fun measure(context: Context): Recommendation {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val ramGb = mem.totalMem / 1024.0 / 1024.0 / 1024.0
        val cores = Runtime.getRuntime().availableProcessors()
        val lowRam = am?.isLowRamDevice == true
        val cpuMs = cpuBenchmarkMs()

        // 综合分：以实测 CPU 为主，核心数/内存/低内存设备作为惩罚项（分数越大越吃力）
        var score = cpuMs.toDouble()
        if (cores <= 4) score += 8
        if (cores <= 2) score += 8
        if (ramGb in 0.1..3.5) score += 6
        if (lowRam) score += 8

        // 屏幕像素量：每帧的整屏拷贝、灰度转换与缩放开销都与之成正比。
        // 平板（2.5K 约 400 万像素）明显高于手机，且投屏合成本身更费电 ——
        // 不计入的话，平板会沿用手机上最密的采样间隔，这正是"平板耗电大"的主因之一。
        val dm = context.resources.displayMetrics
        val pixels = dm.widthPixels.toLong() * dm.heightPixels.toLong()
        if (pixels >= 3_000_000L) score += 5
        if (pixels >= 5_000_000L) score += 6

        // 智能省电的取舍：它只在"目标还没出现"的等待期降频，
        // 代价是最坏会晚 (空闲-活跃) 才发现目标，收益是采样量降数倍。
        // 因此快速机型优先低延迟（默认关），慢机型优先避免处理线程饱和与发热（默认开）。
        val tier: String
        val active: Long
        var idle: Long
        val smart: Boolean
        when {
            score <= 9 -> { tier = "旗舰"; active = 200L; idle = 1200L; smart = false }
            score <= 17 -> { tier = "高端"; active = 250L; idle = 1400L; smart = false }
            score <= 28 -> { tier = "中端"; active = 350L; idle = 1600L; smart = true }
            score <= 45 -> { tier = "入门"; active = 450L; idle = 1800L; smart = true }
            else -> { tier = "低端"; active = 600L; idle = 2200L; smart = true }
        }
        // 空闲间隔等于"静止时最多晚多久才发现"，统一压到 800ms 以内：
        // 对这个工具来说，等待期的反应速度比省那点电重要；用户仍可自行改大。
        idle = idle.coerceAtMost(800L).coerceAtLeast(active + 300L)
        return Recommendation(
            tier, active, idle, smart, cpuMs, cores, ramGb,
            pixels, dm.widthPixels, dm.heightPixels
        )
    }

    /**
     * 固定工作量的整数/数组运算，预热一轮让 JIT 生效后计时，返回毫秒。
     * 数值越小代表 CPU 越强。实测值只用于分档，不追求绝对精确。
     */
    private fun cpuBenchmarkMs(): Long {
        val n = 8192
        val a = IntArray(n) { it * 1103515245 + 12345 }
        val b = IntArray(n)

        fun work() {
            for (r in 0 until 256) {
                for (i in 0 until n) {
                    b[i] = (a[i] * 31 + i) xor (a[i] shr 3)
                }
                a[(r * 131) % n] = b[(r * 17) % n] + r
            }
        }

        work()
        val t0 = System.nanoTime()
        work()
        return ((System.nanoTime() - t0) / 1_000_000).coerceAtLeast(1L)
    }
}
