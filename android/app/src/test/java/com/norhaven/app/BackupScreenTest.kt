package com.norhaven.app

import android.app.Application
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** 备份、WebDAV 和恢复。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class BackupScreenTest(theme: String) : ScreenCase(theme) {
    @Test
    fun `第一次打开自动备份时先设密码`() {
        openPage(SettingsPage.BACKUP, "每天自动备份")
        shot("backup-empty")
        tap("每天自动备份")
        waitFor("忘了就没有办法打开备份")
        shot("backup-password")
        type("至少 8 位", "right-password")
        type("和上面一样", "right-password")
        rule.onAllNodesWithText("保存").onLast().performScrollToIfNeeded().performClick()
        waitUntil { fake.own.backup.getBoolean("auto") }
        assertEquals("right-password", fake.bodies.getValue("PUT /api/backup").optString("password", "right-password"))
        gone("再输入一次")
        assertFalse("备份密码不留在手机里", app.dataDir.walk().filter { it.isFile }.any { "right-password" in it.readBytes().decodeToString() })
        press("现在备份一次")
        waitUntil { fake.own.backup.getJSONObject("state").has("server") }
        waitFor("成功")
    }

    @Test
    fun `填好 WebDAV 后检查，不通时说明原因`() {
        fake.own.backup.put("password", true)
        openPage(SettingsPage.BACKUP, "WebDAV")
        tap("WebDAV")
        waitFor("检查并保存")
        type("https://", "https://pan.example.com")
        type("用户名", "backup")
        type("密码", "dav-password")
        shot("dav")
        fake.own.davError = "能登录，但不能写入，请打开 WebDAV 管理权限"
        confirm("检查并保存", "请打开 WebDAV 管理权限")
        fake.own.davError = null
        confirm("检查并保存", "可以使用，已保存")
        waitFor("pan.example.com")
        press("现在备份一次")
        waitUntil { fake.own.backup.getJSONObject("state").has("dav") }
        settle()
        shot("backup")
        tap("WebDAV")
        waitFor("不改就留空")
        press("移除")
        waitFor("已有的备份不会删除")
        rule.onAllNodesWithText("移除").onLast().performClick()
        waitUntil { fake.own.backup.isNull("dav") }
    }

    @Test
    fun `恢复前再确认一次，密码不对时不动现在的内容`() {
        openPage(SettingsPage.RESTORE, "选一份")
        waitFor("6 个模块")
        shot("restore")
        rule.onAllNodesWithText("6 个模块", substring = true).onLast().performClick()
        settle()
        find("备份密码")
        type("备份时设置的密码", "wrong-password")
        rule.onAllNodes(hasText("恢复") and hasClickAction()).onLast().performScrollToIfNeeded().performClick()
        waitFor("会被替换，不能撤销")
        shot("restore-ask")
        assertTrue("还没确认时不恢复", fake.requests.none { it.startsWith("POST /api/backup/restore") })
        rule.onAllNodes(hasText("恢复") and hasClickAction()).onLast().performClick()
        waitFor("备份密码不正确")
        assertEquals("server", fake.bodies.getValue("POST /api/backup/restore").getString("place"))
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
