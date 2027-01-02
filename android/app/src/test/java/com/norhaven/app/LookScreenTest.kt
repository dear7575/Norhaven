package com.norhaven.app

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.robolectric.Shadows.shadowOf
import com.norhaven.app.ui.Face
import com.norhaven.app.ui.OwnColor
import com.norhaven.app.ui.Sign
import com.norhaven.app.ui.lastEmoji
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import com.norhaven.app.data.Look
import com.norhaven.app.ui.Glyph
import com.norhaven.app.ui.Hue
import com.norhaven.app.ui.look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** 给脚本和模块选图标和颜色。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class LookScreenTest(theme: String) : ScreenCase(theme) {
    private fun saved(id: String) = fake.hub.sources.first { it.getString("id") == id }.let { it.getString("icon") to it.getString("hue") }

    private fun module(name: String) = model.modules.first { it.name == name }

    private fun openSettings(name: String) {
        waitUntil { model.hub.services != null && model.hub.sources != null }
        settle()
        rule.runOnIdle { model.configure(module(name)) }
        settle()
    }

    private fun choose(vararg labels: String) {
        press("图标和颜色")
        waitFor("恢复自动")
        labels.forEach { rule.onNodeWithContentDescription(it).performClick().assertIsSelected() }
    }

    @Test
    fun `脚本可以自己选图标和颜色，也能恢复自动`() {
        fake.hub.add("backup", "路由器重启完成", "用时 48 秒", 2)
        start()
        openSettings("备份脚本")
        assertEquals("没选时用服务器分的颜色", Face(Glyph.Database, Hue.AMBER), module("备份脚本").look)
        shot("look-script")
        press("图标和颜色")
        waitFor("恢复自动")
        rule.onNodeWithContentDescription("琥珀色").assertIsSelected()
        rule.onNodeWithContentDescription("数据库").assertIsSelected()
        waitFor("路由器重启完成")
        rule.onNodeWithContentDescription("粉色").performClick().assertIsSelected()
        rule.onNodeWithContentDescription("地球").performClick().assertIsSelected()
        shot("look-pick")
        tap("保存")
        gone("恢复自动")
        assertEquals("globe" to "pink", saved("backup"))
        assertEquals(Face(Glyph.Globe, Hue.PINK), module("备份脚本").look)
        rule.runOnIdle { model.settings = null }
        rule.runOnIdle { model.enter(Module.notices) }
        settle()
        shot("look-notices")
        openSettings("备份脚本")
        press("图标和颜色")
        waitFor("恢复自动")
        tap("恢复自动")
        gone("恢复自动")
        assertEquals("" to "", saved("backup"))
        assertEquals(Face(Glyph.Database, Hue.AMBER), module("备份脚本").look)
    }

    /** 蓝底白圆的方形图标，[clear] 时四角透明。 */
    private fun logo(side: Int, clear: Boolean = false): ByteArray {
        val image = createBitmap(side, side)
        val pen = Paint(Paint.ANTI_ALIAS_FLAG)
        Canvas(image).run {
            if (clear) drawCircle(side / 2f, side / 2f, side / 2f, pen.apply { color = 0xFF1F6FEB.toInt() }) else drawColor(0xFF1F6FEB.toInt())
            drawCircle(side / 2f, side * 0.6f, side * 0.2f, pen.apply { color = Color.WHITE })
        }
        return ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun tab(name: String) {
        rule.onAllNodesWithText(name).onLast().performClick()
        settle()
    }

    private fun save() {
        tap("保存")
        gone("恢复自动")
        settle()
    }

    @Test
    fun `更多图标可以搜，颜色可以自己调`() {
        fake.hub.add("backup", "车位已续费", "停车场，到 3 月底", 2)
        start()
        openSettings("备份脚本")
        press("图标和颜色")
        waitFor("恢复自动")
        rule.onNodeWithTag("looks").performScrollToNode(hasText("娱乐和自然"))
        rule.onNodeWithTag("looks").performScrollToNode(hasContentDescription("搜图标，例如 快递、汽车"))
        type("搜图标，例如 快递、汽车", "火星")
        waitFor("没有找到")
        rule.onNodeWithContentDescription("清空").performClick()
        type("搜图标，例如 快递、汽车", "汽车")
        waitFor("搜到 6 个")
        rule.onNodeWithContentDescription("汽车").performClick().assertIsSelected()
        rule.onNodeWithTag("looks").performScrollToNode(hasContentDescription("自己调颜色"))
        rule.onNodeWithContentDescription("自己调颜色").performClick().assertIsSelected()
        settle()
        rule.onNodeWithContentDescription("颜色").performSemanticsAction(SemanticsActions.SetProgress) { it(176f) }
        rule.onNodeWithContentDescription("鲜艳程度").performSemanticsAction(SemanticsActions.SetProgress) { it(90f) }
        settle()
        shot("look-own")
        save()
        val (icon, hue) = saved("backup")
        assertEquals("car", icon)
        assertEquals(OwnColor.of(176, 90), hue)
        assertEquals(hue, module("备份脚本").look.own)
        // 再打开时滑块停在原来的位置。
        press("图标和颜色")
        waitFor("恢复自动")
        rule.onNodeWithContentDescription("自己调颜色").assertIsSelected()
        rule.onNodeWithContentDescription("紫色").performClick().assertIsSelected()
        save()
        assertEquals("car" to "purple", saved("backup"))
    }

    @Test
    fun `输入的表情当图标，别的文字不要`() {
        fake.hub.add("backup", "容器已更新", "家里的 NAS，3 个", 2)
        start()
        openSettings("备份脚本")
        press("图标和颜色")
        waitFor("恢复自动")
        tab("表情")
        rule.onNodeWithContentDescription("🚀").performClick().assertIsSelected()
        rule.onNodeWithContentDescription("用键盘输入任意一个表情").performTextReplacement("🚀abc")
        rule.onNodeWithContentDescription("🚀").assertIsSelected()
        rule.onNodeWithContentDescription("用键盘输入任意一个表情").performTextReplacement("🚀🐳")
        rule.onNodeWithContentDescription("🐳").assertIsSelected()
        rule.onNodeWithContentDescription("蓝色").performClick()
        settle()
        shot("look-emoji")
        save()
        assertEquals("emoji:🐳" to "blue", saved("backup"))
        rule.runOnIdle { model.settings = null }
        rule.runOnIdle { model.enter(Module.notices) }
        settle()
        shot("look-emoji-list")
    }

    @Test
    fun `取网站的图标`() {
        fake.hub.siteIcons[""] = logo(64, clear = true)
        start()
        waitUntil { model.hub.services != null && model.hub.sources != null }
        settle()
        rule.runOnIdle { model.enter(module("Komari")) }
        settle()
        dock(Tab.KOMARI_SET)
        settle()
        press("图标和颜色")
        waitFor("恢复自动")
        tab("图片")
        type("填网址，取它的图标", "nothing.example.com")
        rule.onAllNodesWithText("取下来").onLast().performClick()
        waitFor("没有能用的图标")
        rule.onAllNodesWithText("取下来").onFirst().performClick()
        gone("没有能用的图标")
        settle()
        shot("look-site")
        save()
        val digest = Look.pictureOf(saved("svc-k1").first)!!
        waitUntil { Pictures.of(digest) != null }
        assertEquals(128, Pictures.of(digest)!!.width)
        assertEquals("四角还是透明的", 0, Color.alpha(Pictures.of(digest)!!.getPixel(1, 1)))
        rule.runOnIdle { model.settings = null }
        rule.runOnIdle { model.enter(Module.notices) }
        settle()
        shot("look-site-list")
        // 用着图片时只换颜色，图片不变。
        openSettings("Komari")
        press("图标和颜色")
        waitFor("恢复自动")
        tab("图标")
        rule.onNodeWithContentDescription("粉色").performClick().assertIsSelected()
        save()
        assertEquals("image:$digest" to "pink", saved("svc-k1"))
        // 换回图标后，手机里的也删掉。
        rule.runOnIdle { CoroutineScope(Dispatchers.Main).launch { model.hub.restyle(model.hub.source("svc-k1")!!, "car", "") } }
        waitUntil { Pictures.of(digest) == null && !File(app.filesDir, "faces/$digest.png").exists() }
    }

    @Test
    fun `从相册选一张，选用哪一块`() {
        start()
        openSettings("备份脚本")
        press("图标和颜色")
        waitFor("恢复自动")
        tab("图片")
        val file = File(app.cacheDir, "album.png").apply { writeBytes(logo(600)) }
        press("从相册选")
        val asked = shadowOf(rule.activity).nextStartedActivityForResult
        rule.runOnUiThread { shadowOf(rule.activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(file))) }
        waitFor("拖动图片，双指缩放。")
        rule.onNodeWithContentDescription("图片，框里是要用的部分").performTouchInput { pinch(center - Offset(40f, 0f), center - Offset(160f, 0f), center + Offset(40f, 0f), center + Offset(160f, 0f)) }
        settle()
        shot("look-album")
        save()
        assertTrue(Look.pictureOf(saved("backup").first) != null && fake.hub.pictures.getValue("backup").size < 90 * 1024)
    }

    @Test
    fun `自己调的颜色深浅都看得清，也认得回来`() {
        for (turn in OwnColor.TURNS step 5) for (depth in listOf(0, 30, 75, 100)) {
            val own = OwnColor.of(turn, depth)
            for (dark in listOf(false, true)) OwnColor.tint(own, dark).let { (back, front) -> assertTrue("$own $dark", ColorUtils.calculateContrast(front, back) >= 4.5) }
            val (back, again) = OwnColor.read(own)!!
            if (depth >= 30) assertTrue("$own $turn $back $depth $again", kotlin.math.abs(back - turn) <= 2 && kotlin.math.abs(again - depth) <= 3)
        }
        assertEquals(null, OwnColor.read("pink"))
    }

    @Test
    fun `关于页能看到图标的许可`() {
        openPage(SettingsPage.ABOUT, "项目主页")
        press("开源许可")
        waitFor("部分图标来自 Lucide")
        assertTrue("两份许可都在", listOf("ISC License", "The MIT License").all { rule.onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isNotEmpty() })
        shot("licence")
    }

    @Test
    fun `只认表情`() {
        mapOf("a🐳" to "🐳", "🐳🚀" to "🚀", "👨‍👩‍👧‍👦" to "👨‍👩‍👧‍👦", "🇨🇳" to "🇨🇳", "☎️" to "☎️", "🐳b" to "🐳", "12#" to null, "中文" to null, "©" to null, "" to null).forEach { (text, found) -> assertEquals(text, found, lastEmoji(text)) }
    }

    @Test
    fun `图标的名称不重复，都画得出来`() {
        assertTrue(Sign.ALL.size > 240)
        assertEquals(Sign.ALL.size, Sign.ALL.map { it.key }.toSet().size)
        assertEquals("读屏时要分得清", Sign.ALL.size, Sign.ALL.map { it.label }.toSet().size)
        Sign.ALL.forEach { assertTrue(it.key, Regex("[a-z][a-z0-9-]{0,29}").matches(it.key) && it.label.isNotEmpty() && it.glyph.root.size > 0) }
        assertEquals(listOf("package", "package-check", "truck"), Sign.search("快递").map { it.key })
    }

    @Test
    fun `4_7 的服务器只能选原来的那些`() {
        fake.hub.sources.forEach { it.remove("pictures") }
        start()
        openSettings("备份脚本")
        choose("粉色", "地球")
        listOf("表情", "图片", "设备和网络").forEach { assertTrue(it, rule.onAllNodesWithText(it).fetchSemanticsNodes().isEmpty()) }
        assertTrue(rule.onAllNodesWithContentDescription("自己调颜色").fetchSemanticsNodes().isEmpty())
        save()
        assertEquals("globe" to "pink", saved("backup"))
    }

    @Test
    fun `Komari 也能选，原来的图标排在最前`() {
        start()
        waitUntil { model.hub.services != null && model.hub.sources != null }
        settle()
        rule.runOnIdle { model.enter(module("Komari")) }
        settle()
        dock(Tab.KOMARI_SET)
        settle()
        find("图标和颜色")
        choose("靛蓝")
        rule.onNodeWithContentDescription("原来的图标").assertIsSelected()
        shot("look-komari")
        tap("保存")
        gone("恢复自动")
        assertEquals("只换颜色，图标不变", "" to "indigo", saved("svc-k1"))
        assertEquals(Face(Glyph.Server, Hue.INDIGO), module("Komari").look)
    }

    @Test
    fun `旧版服务器不能存，就不显示这一行`() {
        fake.hub.sources.forEach { one -> listOf("icon", "hue", "autoHue").forEach(one::remove) }
        start()
        openSettings("备份脚本")
        waitFor("修改名称")
        assertTrue(rule.onAllNodesWithText("图标和颜色").fetchSemanticsNodes().isEmpty())
        assertEquals("和以前一样按名称配", Face(Glyph.Database, Hue.GREEN), module("备份脚本").look)
        assertEquals(null, model.hub.source("backup")?.look)
    }

    @Test
    fun `几个 Komari 合成一项时，用第一个选过的`() {
        start()
        waitUntil { model.hub.services != null && model.hub.sources != null }
        settle()
        val one = model.hub.services!!.first { it.isKomari }
        val two = one.copy(id = "k9", name = "备用")
        val source = model.hub.source("svc-k1")!!
        val picked = Look("bolt", "lime")
        fun merged(first: Look, second: Look) = Module.all(listOf(one, two), listOf(source.copy(look = first), source.copy(id = "svc-k9", look = second))).single().look
        assertEquals(Face(Glyph.Bolt, Hue.LIME), merged(Look(rich = true), picked))
        assertEquals(Face(Glyph.Server, Hue.GREEN), merged(Look(), Look()))
        assertEquals("不认识的当作没选，例如别的手机上的 App 更新", Face(Glyph.Server, Hue.GREEN), merged(Look("future", "red"), Look()))
        assertEquals("图片的编号只能是一串字母和数字", Face(Glyph.Server, Hue.GREEN), merged(Look("image:../kept"), Look()))
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
