package com.example.screenwatch

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Debug
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断包：监控被结束之后，分清是"省电策略杀掉 / 内存不足回收 / 自身崩溃 / 正常结束"。
 *
 * 记什么（全部只存本机 SharedPreferences，不联网）：
 *   - 会话：开始时刻、最后一次心跳（每 30 秒）、累计运行时长、正常结束的原因；
 *   - 内存峰值：Java 堆、原生堆（OpenCV 的 Mat 都在这里）、PSS（进程实际占用）；
 *   - 自身崩溃：Java 层未捕获异常的堆栈（崩溃时同步写盘）；
 *   - 系统给的结束原因：Android 11+ 的 ApplicationExitInfo（低内存、被信号杀、原生崩溃、ANR……），
 *     这是唯一权威的来源；更低版本只能按"没有正常结束、也没有崩溃记录 ⇒ 被系统结束"推断。
 *
 * 主界面「后台常驻」卡片里展示结论，并能一键复制全文发给别人。
 */
object Diagnostics {
    private const val PREFS = "diagnostics"
    private const val MAX_CRASH_CHARS = 6000
    @Volatile private var handlerInstalled = false

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 安装崩溃记录器（重复调用无副作用）。记完交还给系统原来的处理器，崩溃行为不变 */
    fun installCrashHandler(context: Context) {
        if (handlerInstalled) return
        handlerInstalled = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val text = "线程 ${thread.name}\n" + android.util.Log.getStackTraceString(e)
                // 进程马上就没了：必须 commit() 同步写盘，apply() 来不及
                prefs(app).edit()
                    .putLong("crash_at", System.currentTimeMillis())
                    .putString("crash_text", text.take(MAX_CRASH_CHARS))
                    .commit()
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, e)
        }
    }

    /** 监控开始：开一条新会话（上一条会话的数据被覆盖前，主界面已经读过它的结论） */
    fun sessionStart(context: Context) {
        val now = System.currentTimeMillis()
        prefs(context).edit()
            .putLong("sess_start", now)
            .putLong("sess_beat", now)
            .putLong("sess_end", 0L)
            .putString("sess_end_reason", "")
            .putInt("peak_java_mb", 0)
            .putInt("peak_native_mb", 0)
            .putInt("peak_pss_mb", 0)
            .putString("device", "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}（SDK ${Build.VERSION.SDK_INT}）")
            .apply()
        heartbeat(context)
    }

    /** 心跳：刷新存活时刻与内存峰值（约 30 秒一次，Debug.getPss 有几毫秒开销，不宜更频繁） */
    fun heartbeat(context: Context) {
        val p = prefs(context)
        val rt = Runtime.getRuntime()
        val javaMb = ((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)).toInt()
        val nativeMb = (Debug.getNativeHeapAllocatedSize() / (1024 * 1024)).toInt()
        val pssMb = try { (Debug.getPss() / 1024).toInt() } catch (_: Exception) { 0 }
        p.edit()
            .putLong("sess_beat", System.currentTimeMillis())
            .putInt("peak_java_mb", maxOf(p.getInt("peak_java_mb", 0), javaMb))
            .putInt("peak_native_mb", maxOf(p.getInt("peak_native_mb", 0), nativeMb))
            .putInt("peak_pss_mb", maxOf(p.getInt("peak_pss_mb", 0), pssMb))
            .apply()
    }

    /** 正常结束（用户点退出、通知里停止、从最近任务划掉、录屏授权被撤销……） */
    fun sessionEnd(context: Context, reason: String) {
        val p = prefs(context)
        if (p.getLong("sess_start", 0L) == 0L || p.getLong("sess_end", 0L) != 0L) return
        heartbeat(context)
        // 服务结束后进程随时可能被回收，这里同步写
        p.edit().putLong("sess_end", System.currentTimeMillis()).putString("sess_end_reason", reason).commit()
    }

    private fun fmt(t: Long) = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(t))

    private fun durationText(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "$s 秒"
            s < 3600 -> "${s / 60} 分 ${s % 60} 秒"
            else -> "${s / 3600} 小时 ${(s % 3600) / 60} 分"
        }
    }

    private fun exitReasonText(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "系统内存不足，被回收"
        ApplicationExitInfo.REASON_SIGNALED -> "被系统强制结束（多为省电 / 后台管理）"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "在系统设置里被强行停止"
        ApplicationExitInfo.REASON_USER_STOPPED -> "被用户强行停止"
        ApplicationExitInfo.REASON_CRASH -> "应用自身崩溃（Java 层）"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "应用自身崩溃（原生层，OpenCV / ML Kit 等）"
        ApplicationExitInfo.REASON_ANR -> "应用无响应，被系统结束"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "资源占用过高，被系统结束"
        ApplicationExitInfo.REASON_EXIT_SELF -> "应用自行退出"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变更导致进程重启"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "依赖的进程结束"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失败"
        ApplicationExitInfo.REASON_OTHER -> "其他（系统未说明，划掉最近任务常见此项）"
        else -> "未知原因（代码 $reason）"
    }

    /** 系统记录的、发生在本次会话开始之后的进程结束原因（Android 11+），最新的在前 */
    private fun exitInfos(context: Context, since: Long): List<ApplicationExitInfo> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.getHistoricalProcessExitReasons(context.packageName, 0, 8).filter { it.timestamp >= since }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * 上一次（或当前）会话的一句话结论；从没监控过返回 null。
     * [running] 为 true 表示服务此刻正在跑（会话还没结束，不下结论）。
     */
    fun summary(context: Context, running: Boolean): String? {
        val p = prefs(context)
        val start = p.getLong("sess_start", 0L)
        if (start == 0L) return null
        val beat = p.getLong("sess_beat", start)
        val end = p.getLong("sess_end", 0L)
        val mem = "内存峰值 PSS ${p.getInt("peak_pss_mb", 0)}MB（原生 ${p.getInt("peak_native_mb", 0)} / Java ${p.getInt("peak_java_mb", 0)}）"
        if (running) return "本次监控已运行 ${durationText(System.currentTimeMillis() - start)}，$mem"
        // 被结束时没走 onDestroy：系统记录了结束时刻就用它（心跳 30 秒一次，只看心跳会少算）
        val stoppedAt = when {
            end != 0L -> end
            else -> maxOf(beat, exitInfos(context, start).firstOrNull()?.timestamp ?: 0L)
        }
        val ran = durationText(stoppedAt - start)
        val verdict = verdict(context, start, beat, end)
        return "上次监控 ${fmt(start)} 开始，运行约 $ran；$verdict。$mem"
    }

    private fun verdict(context: Context, start: Long, beat: Long, end: Long): String {
        val p = prefs(context)
        if (end != 0L) return "正常结束：${p.getString("sess_end_reason", "") ?: ""}"
        val crashAt = p.getLong("crash_at", 0L)
        if (crashAt >= start) return "应用自身崩溃（${fmt(crashAt)}，堆栈见诊断全文）"
        val info = exitInfos(context, start).firstOrNull()
        if (info != null) return "${exitReasonText(info.reason)}（${fmt(info.timestamp)}）"
        return "没有正常结束、也没有崩溃记录 —— 多半是被系统结束（最后一次存活 ${fmt(beat)}）"
    }

    /** 诊断全文：复制出去发给别人看的就是这一段 */
    fun report(context: Context, running: Boolean): String {
        val p = prefs(context)
        val sb = StringBuilder()
        sb.append("冰糖望风 诊断信息 · v").append(BuildConfig.VERSION_NAME).append('\n')
        sb.append("设备　").append(p.getString("device", null) ?: "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}").append('\n')
        sb.append("结论　").append(summary(context, running) ?: "还没有监控记录").append('\n')
        val start = p.getLong("sess_start", 0L)
        if (start != 0L) {
            sb.append("会话　开始 ").append(fmt(start))
                .append(" · 最后存活 ").append(fmt(p.getLong("sess_beat", start)))
            val end = p.getLong("sess_end", 0L)
            if (end != 0L) sb.append(" · 结束 ").append(fmt(end))
            sb.append('\n')
            exitInfos(context, start).forEach { info ->
                sb.append("系统记录　").append(fmt(info.timestamp)).append(' ')
                    .append(exitReasonText(info.reason))
                    .append("；PSS ").append(info.pss / 1024).append("MB，RSS ").append(info.rss / 1024).append("MB")
                info.description?.takeIf { it.isNotBlank() }?.let { sb.append("；").append(it) }
                sb.append('\n')
            }
        }
        val crashAt = p.getLong("crash_at", 0L)
        if (crashAt != 0L) {
            sb.append("最近一次崩溃　").append(fmt(crashAt)).append('\n')
            sb.append(p.getString("crash_text", "") ?: "").append('\n')
        }
        return sb.toString()
    }
}
