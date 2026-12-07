package com.example.screenwatch

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import java.io.File

/**
 * 模板轮播（横向堆叠卡片）的适配器：一个模板一张卡片。
 *
 * 卡片上能做的事与原来的行内按钮一致：设为主模板 / 配专属提示音 / 删除。
 * 缩略图按卡片尺寸采样解码并缓存（路径 + 修改时间做键），左右滑动时不会反复解码原图。
 */
class TemplateCardAdapter(
    private val onSetPrimary: (TemplateRule) -> Unit,
    private val onPickSound: (TemplateRule) -> Unit,
    private val onDelete: (TemplateRule) -> Unit
) : RecyclerView.Adapter<TemplateCardAdapter.Holder>() {

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val card: View = v.findViewById(R.id.cardTemplate)
        val name: TextView = v.findViewById(R.id.tvCardName)
        val badge: TextView = v.findViewById(R.id.tvCardBadge)
        val thumb: ImageView = v.findViewById(R.id.ivCardThumb)
        val note: TextView = v.findViewById(R.id.tvCardNote)
        val btnPrimary: MaterialButton = v.findViewById(R.id.btnCardPrimary)
        val btnSound: MaterialButton = v.findViewById(R.id.btnCardSound)
        val btnDelete: MaterialButton = v.findViewById(R.id.btnCardDelete)
    }

    private var items: List<TemplateRule> = emptyList()
    private val thumbs = HashMap<String, Bitmap?>()

    fun submit(list: List<TemplateRule>) {
        items = list
        // 已删除的模板不再占缓存
        val alive = list.map { thumbKey(it.imagePath) }.toSet()
        thumbs.keys.retainAll(alive)
        notifyDataSetChanged()
    }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_template_card, parent, false))

    override fun onBindViewHolder(h: Holder, position: Int) {
        val rule = items[position]
        val ctx = h.itemView.context
        h.name.text = rule.name
        h.badge.visibility = if (rule.isPrimary) View.VISIBLE else View.GONE

        // 超过同时激活上限的模板不会参与识别：卡片上直接说明，免得用户以为它坏了
        val active = position < TemplateStore.MAX_PARALLEL
        h.note.text = when {
            !active -> "未参与识别：最多同时 ${TemplateStore.MAX_PARALLEL} 个模板"
            rule.soundPath != null -> "♪ 专属提示音"
            else -> "沿用全局提示音"
        }
        // 放在内层卡片上：页面根视图的 alpha 归轮播的层叠动画管
        h.card.alpha = if (active) 1f else 0.72f

        // 按钮文字保持两字以内：窄屏上"当前主模板""换提示音"这种长词会被压成竖排
        h.btnPrimary.isEnabled = !rule.isPrimary
        h.btnPrimary.text = if (rule.isPrimary) "✓" else "设主"
        h.btnSound.text = if (rule.soundPath != null) "换音" else "配音"
        h.btnPrimary.setOnClickListener { onSetPrimary(rule) }
        h.btnSound.setOnClickListener { onPickSound(rule) }
        h.btnDelete.setOnClickListener { onDelete(rule) }

        val key = thumbKey(rule.imagePath)
        val bmp = if (thumbs.containsKey(key)) thumbs[key] else decodeThumb(rule.imagePath, 480).also { thumbs[key] = it }
        h.thumb.setImageBitmap(bmp)
        h.thumb.contentDescription = ctx.getString(R.string.app_name) + " · " + rule.name
    }

    private fun thumbKey(path: String): String = path + "@" + File(path).lastModified()

    /** 只按需要的尺寸解码，避免为一张卡片把原图整张读进内存 */
    private fun decodeThumb(path: String, targetPx: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) {
                sample *= 2
            }
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (e: Exception) {
            android.util.Log.e("ScreenWatch", "缩略图解码失败", e)
            null
        }
    }
}
