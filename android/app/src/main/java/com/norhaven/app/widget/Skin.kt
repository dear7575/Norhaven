package com.norhaven.app.widget

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import com.norhaven.app.R

/**
 * 组件的外观；[clear] 是玻璃的透明程度，百分之几。流光可以打开 [image] 用自己的图片，[photo] 是哪一张，没选过为 0；
 * [square] 和 [wide] 是方形和长条的组件各用图片的哪一块。
 */
data class Skin(
    val back: Back = Back.GLASS, val shade: Shade = Shade.SYSTEM, val clear: Int = 30, val image: Boolean = false, val photo: Long = 0,
    val square: Spot = Spot(), val wide: Spot = Spot(),
) {
    enum class Back(val label: String) { GLASS("玻璃"), FLOW("流光"), SOLID("纯色"), NONE("全透明") }

    enum class Shade { SYSTEM, LIGHT, DARK, WALLPAPER }

    /** 当前背景下可以选的颜色。用图片和全透明时没有底色可选，选的是字的深浅。 */
    val shades: List<Pair<Shade, String>>
        get() = when (back) {
            Back.FLOW -> if (image) listOf(Shade.SYSTEM to "自动", Shade.LIGHT to "深色字", Shade.DARK to "浅色字") else listOf(Shade.LIGHT to "浅色", Shade.DARK to "深色")
            Back.NONE -> listOf(Shade.SYSTEM to "跟随壁纸", Shade.LIGHT to "深色字", Shade.DARK to "浅色字")
            else -> listOfNotNull(Shade.SYSTEM to if (thin) "跟随壁纸" else "跟随系统", Shade.LIGHT to "浅色", Shade.DARK to "深色", (Shade.WALLPAPER to "壁纸取色").takeIf { Build.VERSION.SDK_INT >= 31 })
        }

    /** 正在用自己的图片。 */
    val pictured get() = back == Back.FLOW && image

    /** 换成 [next]。流光的颜色选项和别的不一样，换过去或换回来都从默认的开始。 */
    fun turn(next: Back) = copy(back = next, shade = if (next != back && (next == Back.FLOW || back == Back.FLOW)) Shade.SYSTEM else shade)

    /** 流光用不用图片；两种的颜色选项不一样，也从默认的开始。 */
    fun picture(on: Boolean) = copy(back = Back.FLOW, image = on, shade = Shade.SYSTEM)

    /** 换了手机或恢复备份后，图片可能不在这台手机上，这时当作没有用图片。 */
    fun usable(context: Context) = if (image && !Photo.has(context, photo)) copy(image = false) else this

    /** 底色淡到壁纸会影响看字，跟随系统时改为跟着壁纸选深浅。 */
    val thin get() = back == Back.NONE || back == Back.GLASS && clear > THIN

    /** 底色的不透明程度，0 到 255。 */
    val alpha get() = if (back == Back.GLASS) 255 * (100 - clear) / 100 else 255

    fun save() = "$back,$shade,$clear" + if (photo > 0) ",$photo,${if (image) 1 else 0},${square.save()},${wide.save()}" else ""

    companion object {
        /** 可以选的透明程度；再往上就是“全透明”。 */
        val CLEAR = 0..90
        private const val THIN = 40

        fun of(saved: String?): Skin {
            val part = saved.orEmpty().split(',')
            val usual = Skin()
            // 4.1.0 里图片是单独的一种背景。
            val old = part[0] == "PHOTO"
            return Skin(
                if (old) Back.FLOW else Back.entries.firstOrNull { it.name == part[0] } ?: usual.back, Shade.entries.firstOrNull { it.name == part.getOrNull(1) } ?: usual.shade,
                part.getOrNull(2)?.toIntOrNull()?.takeIf { it in CLEAR } ?: usual.clear,
                old || part.getOrNull(4) == "1", part.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 } ?: usual.photo,
                Spot.of(part.drop(5).take(3)), Spot.of(part.drop(8).take(3)),
            )
        }
    }
}

enum class Tone(@param:ColorRes val color: Int) {
    TEXT(R.color.widget_text), SOFT(R.color.widget_text3), CONTROL(R.color.widget_control), CODE(R.color.widget_code),
    WARN(R.color.widget_warn), AMBER(R.color.widget_amber), BAD(R.color.widget_bad), GOOD(R.color.widget_good), LINE(R.color.widget_line),
}

/** 按 [skin] 给组件上色。 */
class Paint(private val context: Context, wanted: Skin) {
    private val skin = wanted.usable(context)

    /** 固定为深色或浅色；为空时由桌面跟着系统选，切换深浅不用等下次更新。 */
    val dark: Boolean? = when {
        skin.pictured && skin.shade != Skin.Shade.LIGHT && skin.shade != Skin.Shade.DARK -> Photo.dark(context, skin)
        skin.back == Skin.Back.FLOW -> skin.shade == Skin.Shade.DARK
        skin.shade == Skin.Shade.LIGHT -> false
        skin.shade == Skin.Shade.DARK -> true
        skin.thin && skin.shade == Skin.Shade.SYSTEM -> darkWallpaper()
        Build.VERSION.SDK_INT >= 31 -> null
        else -> context.night
    }
    private val fixed = dark?.let { on ->
        val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or if (on) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        context.createConfigurationContext(Configuration(context.resources.configuration).apply { uiMode = mode })
    }

    fun tone(views: RemoteViews, id: Int, tone: Tone, method: String = "setTextColor") {
        if (fixed != null) views.setInt(id, method, fixed.getColor(tone.color)) else if (Build.VERSION.SDK_INT >= 31) views.setColor(id, method, tone.color)
    }

    fun pair(views: RemoteViews, id: Int, method: String, light: Int, dark: Int) {
        if (this.dark != null) views.setInt(id, method, if (this.dark) dark else light) else if (Build.VERSION.SDK_INT >= 31) views.setColorInt(id, method, light, dark)
    }

    private fun pick(auto: Int, light: Int, dark: Int) = when (this.dark) {
        null -> auto
        true -> dark
        false -> light
    }

    /** 背景和各处的字色，[size] 是组件的大小。桌面会在原来的内容上接着改，所以每次都要全部写一遍。 */
    fun cover(views: RemoteViews, size: SizeF) {
        val glass = skin.back == Skin.Back.GLASS
        val drawn = if (skin.back == Skin.Back.FLOW) Glass.backdrop(context, skin, dark == true, size.width, size.height) else null
        views.setViewVisibility(R.id.fill, if (skin.back == Skin.Back.NONE) View.GONE else View.VISIBLE)
        views.setViewVisibility(R.id.edge, if (glass) View.VISIBLE else View.GONE)
        if (drawn != null) views.setImageViewBitmap(R.id.fill, drawn)
        else views.setImageViewResource(R.id.fill, if (skin.shade == Skin.Shade.WALLPAPER) R.drawable.widget_card_tint else pick(R.drawable.widget_card, R.drawable.widget_card_light, R.drawable.widget_card_dark))
        views.setInt(R.id.fill, "setImageAlpha", skin.alpha)
        if (glass) views.setImageViewBitmap(R.id.edge, Glass.edge(context, size.width, size.height))
        TEXT.forEach { tone(views, it, Tone.TEXT) }
        SOFT.forEach { tone(views, it, Tone.SOFT) }
        LINES.forEach { tone(views, it, Tone.LINE, "setBackgroundColor") }
        TRACKS.forEach { tone(views, it, Tone.TEXT, "setColorFilter") }
        tone(views, R.id.sync, Tone.SOFT, "setColorFilter")
        PILLS.forEach { pill(views, it) }
        UNREAD.forEach { tone(views, it, Tone.CONTROL, "setColorFilter") }
    }

    fun pill(views: RemoteViews, id: Int) {
        tone(views, id, Tone.CODE)
        views.setInt(id, "setBackgroundResource", pick(R.drawable.widget_pill, R.drawable.widget_pill_light, R.drawable.widget_pill_dark))
    }

    /** 壁纸偏暗时用浅色字；读不到壁纸颜色时按暗的算，多数壁纸配浅色字更清楚。 */
    private fun darkWallpaper(): Boolean {
        val colors = runCatching { WallpaperManager.getInstance(context).getWallpaperColors(WallpaperManager.FLAG_SYSTEM) }.getOrNull() ?: return true
        return if (Build.VERSION.SDK_INT >= 31) colors.colorHints and WallpaperColors.HINT_SUPPORTS_DARK_TEXT == 0 else Color.luminance(colors.primaryColor.toArgb()) < 0.5f
    }

    private companion object {
        val Context.night get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

        val TEXT = intArrayOf(
            R.id.title, R.id.big, R.id.info, R.id.hint, R.id.issue1, R.id.issue2, R.id.value1, R.id.value2, R.id.value3, R.id.value4, R.id.sender1, R.id.sender2,
            R.id.share1, R.id.share2, R.id.share3, R.id.act1, R.id.act2, R.id.act3, R.id.act4, R.id.act5,
        )
        val SOFT = intArrayOf(
            R.id.state, R.id.unit, R.id.sub, R.id.wait, R.id.note, R.id.note1, R.id.note2, R.id.unit1, R.id.unit2, R.id.unit3, R.id.unit4, R.id.label1, R.id.label2, R.id.label3, R.id.label4,
            R.id.subject1, R.id.subject2, R.id.time1, R.id.time2, R.id.part1, R.id.part2, R.id.part3,
        )
        val LINES = intArrayOf(R.id.line1, R.id.line2)
        val TRACKS = intArrayOf(R.id.track1, R.id.track2, R.id.track3, R.id.round1, R.id.round2, R.id.round3, R.id.round4, R.id.round5)
        val PILLS = intArrayOf(R.id.code1, R.id.code2, R.id.pill)
        val UNREAD = intArrayOf(R.id.unread1, R.id.unread2)
    }
}
