package com.norhaven.app

import com.norhaven.app.data.Fact
import com.norhaven.app.data.NoticePart
import com.norhaven.app.data.brief
import com.norhaven.app.data.copyable
import com.norhaven.app.data.findCode
import com.norhaven.app.data.headline
import com.norhaven.app.data.readNotice
import com.norhaven.app.data.splitLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** 纯文字通知的排版规则。 */
class NoticeTextTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val at = LocalDateTime.of(2027, 1, 1, 13, 41, 50).atZone(zone).toInstant()
    private fun read(body: String, title: String = "标题") = readNotice(title, body, at, zone)
    private fun part(title: String?, vararg facts: Pair<String?, String>) = NoticePart(title, facts.map { Fact(it.first, it.second) })

    @Test
    fun `来电一行一项，重复的时间去掉`() {
        val text = read("通讯录名：未知号码\n通话时间：2027-01-01 13:41:32\n通话类型：未接来电\nSIM1_示例卡 · iPhone · 2027-01-01 13:41:35", "☎ +44 7700 900123")
        assertEquals(listOf(part(null, "通讯录名" to "未知号码", "通话时间" to "2027-01-01 13:41:32", "通话类型" to "未接来电")), text.parts)
        assertEquals("SIM1_示例卡 · iPhone", text.foot)
        assertEquals("未知号码 · 未接来电", text.brief)
        assertNull("电话号码不是验证码", text.code)
        // 分几行写的也一样；离得远的时间留着。
        assertEquals("SIM2_示例卡 · 2027-01-01 08:00:00 · iPhone", read("通话类型：未接来电\nSIM2_示例卡\n2027-01-01 08:00:00\niPhone").foot)
        assertNull(read("测试\n2027-01-01 13:41:35").foot)
    }

    @Test
    fun `短信的验证码单独放`() {
        val body = "【示例商店】您的验证码是582936，5分钟内有效，请勿告诉他人。详情见 shop.example.com/help\nSIM2_示例卡"
        val text = read(body, "📩 10010")
        assertEquals("582936", text.code)
        assertEquals(listOf(part(null, null to body.lines()[0])), text.parts)
        assertEquals("SIM2_示例卡", text.foot)
        assertEquals("验证码 582936", text.brief)
        for ((words, code) in listOf("Your code is 123-456" to "123456", "G-582910 is your Google verification code." to "G-582910", "【示例】123456（登录验证码）" to "123456")) assertEquals(code, findCode(words))
        for (words in listOf("订单号 20251225 已发货", "exit code 1370", "您的验证码已过期 © 2025 示例公司", "截至1月1日欠费 1250 元", "请在5分钟内输入验证码")) assertNull(words, findCode(words))
    }

    @Test
    fun `报告按小标题分段，去掉树枝`() {
        val text = read("异地备份已同步到 阿里云\n\n💾 备份信息\n├ 来源：示例 VPS\n├ 文件：backup-0102.tar.gz\n└ 大小：1.2 GB\n\n保留情况：\n本地：7 份\n异地：30 份\n\n【说明】\n第一段\n第二段\n\n第三段")
        assertEquals("异地备份已同步到 阿里云", text.lead)
        assertEquals(
            listOf(
                part("💾 备份信息", "来源" to "示例 VPS", "文件" to "backup-0102.tar.gz", "大小" to "1.2 GB"), part("保留情况", "本地" to "7 份", "异地" to "30 份"),
                part("说明", null to "第一段\n第二段\n\n第三段"),
            ),
            text.parts,
        )
        assertTrue(text.brief.startsWith("异地备份已同步到 阿里云 · 来源 示例 VPS · 大小 1.2 GB · 本地 7 份"))
        assertEquals(listOf(part(null, "CPU" to "93%"), part(null, "内存" to "40%")), read("CPU: 93%\n------\n内存: 40%").parts)
    }

    @Test
    fun `普通的话不拆开，也不丢内容`() {
        for (body in listOf("最后在线 21:03", "1.2 GB，用时 48 秒", "今天 13:41 重启", "今天13:41重启", "尊敬的用户：您好，截至1月1日您已欠费。请尽快充值", "打开 https://example.com/a 查看", "aa:bb:cc:dd:ee:ff", "第一行\n第二行\n\n另一段", "")) {
            val text = read(body)
            assertTrue(body, text.simple)
            assertEquals(body, text.parts.joinToString("") { part -> part.facts.joinToString("") { it.text } })
        }
        assertEquals("第一行，第二行，另一段", read("第一行\n第二行\n\n另一段").brief)
        val long = (1..40).joinToString("\n") { if (it % 3 == 0) "项目 $it：内容 $it" else if (it % 7 == 0) "" else "├ 说明 $it" }
        val shown = read(long).let { text -> listOfNotNull(text.lead, text.foot) + text.parts.flatMap { part -> listOfNotNull(part.title) + part.facts.flatMap { listOfNotNull(it.name, it.text) } } }.joinToString("\n")
        for (number in 1..40) if (number % 3 == 0) assertTrue("内容 $number" in shown && "项目 $number" in shown) else if (number % 7 != 0) assertTrue("说明 $number" in shown)
    }

    @Test
    fun `标题、复制和网址`() {
        assertEquals(listOf("10010", "异地备份完成", "🔴 登录成功", "⚠️ 快满了", "✅"), listOf("📩 10010", "✅ 异地备份完成", "🔴 登录成功", "⚠️ 快满了", "✅").map(::headline))
        for (one in listOf("backup-0102.tar.gz", "203.0.113.8", "+44 7700 900123")) assertTrue(one, copyable(one))
        for (one in listOf("2027-01-01", "2027-01-01 13:41:32", "1.2 GB", "未知号码", "93%")) assertFalse(one, copyable(one))
        assertEquals(listOf("看 " to null, "t.example.cn/a1" to "https://t.example.cn/a1", "，或 " to null, "https://example.com/b?c=1" to "https://example.com/b?c=1", "。" to null), splitLinks("看 t.example.cn/a1，或 https://example.com/b?c=1。"))
        assertEquals(listOf("文件 backup.tar.gz，邮箱 a@example.com" to null), splitLinks("文件 backup.tar.gz，邮箱 a@example.com"))
    }
}
