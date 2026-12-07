package com.example.screenwatch

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 一条识别规则 = 一个模板图 + 它自己的提醒音。
 *
 * 多规则并行就是"多个模板同时匹配，任一命中即用该模板自己的提醒音提醒"。
 * 不预设模板类型：头像、游戏图标、界面控件、视频封面、纯图标都可以。
 */
data class TemplateRule(
    val id: String,
    var name: String,
    /** 模板图路径（绝对路径，导入时已复制进应用私有目录） */
    var imagePath: String,
    /** 该模板专属提示音；为空表示沿用全局提示音 */
    var soundPath: String? = null,
    /** 主模板：分摊最多的缩放档位，优先保证它的准确度 */
    var isPrimary: Boolean = false,
    var enabled: Boolean = true
)

/**
 * 模板规则的持久化。
 *
 * - 规则表：SharedPreferences("template_rules") 中的 JSON
 * - 模板图：filesDir/templates/{id}.png（导入即复制，原图删掉也不影响）
 * - 提示音：filesDir/templates/{id}.sound（同上）
 *
 * 兼容旧版本：只有单个 template.png 的老用户会自动迁移成第一条规则并设为主模板。
 */
object TemplateStore {
    private const val PREFS = "template_rules"
    private const val KEY = "rules"

    /** 同时激活的规则上限：再多就没法给每条规则分到有意义的档位数了 */
    const val MAX_PARALLEL = 4

    fun dir(context: Context): File =
        File(context.filesDir, "templates").apply { if (!exists()) mkdirs() }

    fun load(context: Context): MutableList<TemplateRule> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        val list = mutableListOf<TemplateRule>()
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val path = o.optString("imagePath", "")
                    // 模板图被外部清理掉就丢弃这条规则，避免留下一堆永远匹配不上的条目
                    if (path.isBlank() || !File(path).exists()) continue
                    list += TemplateRule(
                        id = o.optString("id"),
                        name = o.optString("name", "模板"),
                        imagePath = path,
                        soundPath = o.optString("soundPath", "").ifBlank { null },
                        isPrimary = o.optBoolean("isPrimary", false),
                        enabled = o.optBoolean("enabled", true)
                    )
                }
            } catch (e: Exception) {
                android.util.Log.e("ScreenWatch", "解析模板规则失败", e)
            }
        }
        if (list.isEmpty()) migrateLegacy(context)?.let { list += it }
        // 必须恰有一个主模板（没有就取第一条，多了就只留第一条）
        if (list.isNotEmpty()) {
            var primaryIdx = list.indexOfFirst { it.isPrimary }
            if (primaryIdx < 0) primaryIdx = 0
            list.forEachIndexed { i, r -> r.isPrimary = (i == primaryIdx) }
        }
        return list
    }

    fun save(context: Context, rules: List<TemplateRule>) {
        val arr = JSONArray()
        rules.forEach { r ->
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("name", r.name)
                    .put("imagePath", r.imagePath)
                    .put("soundPath", r.soundPath ?: "")
                    .put("isPrimary", r.isPrimary)
                    .put("enabled", r.enabled)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, arr.toString()).apply()
    }

    /** 从相册/文件选择导入一张模板图，复制进私有目录并返回新规则 */
    fun importImage(context: Context, uri: Uri, name: String): TemplateRule? {
        return try {
            val id = "t" + System.currentTimeMillis()
            val dst = File(dir(context), "$id.png")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dst).use { output -> input.copyTo(output) }
            } ?: return null
            TemplateRule(id = id, name = name, imagePath = dst.absolutePath)
        } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "导入模板失败", e)
            null
        }
    }

    /** 给某条规则导入专属提示音 */
    fun importSound(context: Context, rule: TemplateRule, uri: Uri): Boolean {
        return try {
            val dst = File(dir(context), "${rule.id}.sound")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dst).use { output -> input.copyTo(output) }
            } ?: return false
            rule.soundPath = dst.absolutePath
            true
        } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "导入提示音失败", e)
            false
        }
    }

    /** 删除一条规则及其私有文件 */
    fun delete(context: Context, rule: TemplateRule) {
        try { File(rule.imagePath).delete() } catch (_: Exception) {}
        rule.soundPath?.let { try { File(it).delete() } catch (_: Exception) {} }
    }

    /**
     * 旧版本只有一个 template.png时的迁移：直接把它作为第一条规则（主模板），
     * 不移动文件，只用它的现有路径，避免升级后用户的模板凭空消失。
     */
    private fun migrateLegacy(context: Context): TemplateRule? {
        val legacy = File(context.filesDir, "template.png")
        if (!legacy.exists()) return null
        val rule = TemplateRule(
            id = "t1",
            name = "原模板",
            imagePath = legacy.absolutePath,
            soundPath = File(context.filesDir, "custom_alert.mp3").takeIf { it.exists() }?.absolutePath,
            isPrimary = true
        )
        save(context, listOf(rule))
        return rule
    }
}
