package com.norhaven.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.FileProvider
import com.norhaven.app.data.Api
import com.norhaven.app.data.compareVersions
import com.norhaven.app.data.serverBehind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** 检查更新、下载和安装 App 的新版本。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class UpdateTest(theme: String) : ScreenCase(theme) {
    private val folder get() = File(app.cacheDir, "update")

    /** 走服务器转发下载的次数。 */
    private val relayed get() = fake.requests.count { it.startsWith("GET /api/app/releases/") && it.endsWith("/apk") }
    private val direct get() = fake.requests.count { it.startsWith("GET /github/download/") }

    @Before
    fun fakeGitHub() {
        Api.releasePage = "${fake.url}/github"
    }

    private fun publish(vararg versions: String) {
        fake.releases = versions.map { fake.release(it, "节点列表画出最近 1 小时的延迟和网速", "可以选节点的刷新间隔") }
    }

    private fun none(text: String) = assertTrue("不该出现“$text”", rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty())

    /**
     * 文件共享会一直记着第一次用的文件夹，而每个测试的文件夹都不同，先清掉再核对共享的是现在这个。
     * 它按“/”比较路径，在 Windows 上认不出文件，那时换成只按文件名找的。
     */
    private fun freshSharing() {
        val authority = "${app.packageName}.files"
        @Suppress("UNCHECKED_CAST")
        val cache = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null) as MutableMap<String, Any>
        cache.remove(authority)
        val made = FileProvider::class.java.declaredMethods.first { it.name == "getPathStrategy" }.apply { isAccessible = true }.invoke(null, app, authority, 0)!!
        assertEquals("只共享放安装包的文件夹", mapOf("update" to folder.canonicalFile), made.javaClass.getDeclaredField("mRoots").apply { isAccessible = true }.get(made))
        if (File.separatorChar == '/') return
        val kind = Class.forName("androidx.core.content.FileProvider\$PathStrategy")
        cache[authority] = java.lang.reflect.Proxy.newProxyInstance(kind.classLoader, arrayOf(kind)) { _, method, args ->
            if (method.name == "getUriForFile") Uri.parse("content://$authority/update/${(args[0] as File).name}") else File(folder, (args[0] as Uri).lastPathSegment!!)
        }
    }

    /** 离开后再打开 App。 */
    private fun reopen(plain: Boolean = true) {
        rule.runOnIdle { model.update.opened(plain) }
        settle()
    }

    private fun about() {
        rule.runOnIdle {
            model.settings = SettingsPage.MAIN
            model.openSettings(SettingsPage.ABOUT)
        }
        waitFor("检查更新")
        settle()
    }

    @Test
    fun `版本号按数字比较`() {
        assertTrue(compareVersions("3.10.0", "3.9.9") > 0)
        assertTrue(compareVersions("3.5.0", "3.5.1") < 0)
        assertEquals(0, compareVersions("3.5", "3.5.0"))
        assertTrue(serverBehind("3.4.9", "3.5.0"))
        assertFalse("只改 App 的小版本不用更新服务器", serverBehind("3.5.0", "3.5.2"))
        assertFalse(serverBehind("3.6.0", "3.5.0"))
    }

    @Test
    fun `打开时提醒新版本，以后再说的不再提醒`() {
        publish("9.0.0", BuildConfig.VERSION_NAME)
        start()
        waitFor("以后再说")
        shot("update-ask")
        tap("以后再说")
        gone("以后再说")
        rule.runOnIdle { model.settings = SettingsPage.MAIN }
        waitFor("有新版本")
        settle()
        shot("update-settings")
        rule.runOnIdle { model.settings = null }
        settle()
        reopen()
        none("以后再说")

        publish("9.1.0", "9.0.0")
        rule.runOnIdle { model.update.check(now = true) }
        settle()
        none("以后再说")
        reopen()
        waitFor("新版本 9.1.0")
    }

    @Test
    fun `正在看别的内容、从通知进来或关掉提醒时不打扰`() {
        start()
        settle()
        publish("9.0.0")
        rule.runOnIdle { model.update.check(now = true) }
        settle()
        reopen(plain = false)
        none("以后再说")

        rule.runOnIdle { model.settings = SettingsPage.MAIN }
        settle()
        reopen()
        rule.runOnIdle { model.settings = null }
        settle()
        none("以后再说")

        rule.runOnIdle { model.update.setReminder(false) }
        reopen()
        none("以后再说")
        assertFalse(model.store.updateRemind)

        rule.runOnIdle { model.update.setReminder(true) }
        reopen()
        waitFor("以后再说")
    }

    @Test
    fun `下载新版本并交给系统安装`() {
        freshSharing()
        publish("9.0.0")
        start()
        waitFor("以后再说")
        tap("更新")
        waitFor("9.0.0 已下载好")
        settle()
        shot("update-ready")
        tap("稍后")
        gone("已下载好")
        assertEquals("用户关掉的是安装提醒，不是这个版本", null, model.store.skippedUpdate)
        assertEquals(listOf("Norhaven-9.0.0.apk"), folder.list()!!.toList())
        tap("安装")
        val intent = shadowOf(app).nextStartedActivity
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals("content", intent.data!!.scheme)
        val shared = if (File.separatorChar == '/') app.contentResolver.openInputStream(intent.data!!)!! else File(folder, intent.data!!.lastPathSegment!!).inputStream()
        assertArrayEquals(fake.apk, shared.use { it.readBytes() })

        // 下次打开时不用重新下载；换了更新的版本后，旧安装包会删掉。
        assertEquals("直接从 GitHub 下载，不经过服务器", listOf(1, 0), listOf(direct, relayed))
        assertTrue("GET /github/download/v9.0.0/Norhaven-9.0.0.apk" in fake.requests)
        assertTrue("登录信息不能带给 GitHub", fake.githubTokens.isEmpty())
        rule.runOnIdle { model.update.check(now = true) }
        settle()
        assertEquals("Norhaven-9.0.0.apk", model.update.ready?.name)
        publish("9.1.0")
        rule.runOnIdle { model.update.check(now = true) }
        settle()
        assertNull(model.update.ready)
        assertEquals(0, folder.list()!!.size)
        assertEquals(1, direct)
    }

    @Test
    fun `手机连不上 GitHub 时可以改从服务器下载`() {
        fake.githubDown = true
        publish("9.0.0")
        start()
        waitFor("以后再说")
        about()
        none("从服务器下载")
        rule.runOnIdle { model.update.start() }
        waitFor("GitHub 没有返回安装包（504）")
        assertEquals("没有用户同意，不走服务器", 0, relayed)
        settle()
        shot("update-relay")
        rule.runOnIdle { Api.releasePage = "http://127.0.0.1:1" }
        tap("重新下载")
        waitFor("手机连不上 GitHub")
        assertEquals(0, relayed)
        tap("从服务器下载")
        waitFor("9.0.0 已下载好")
        assertEquals(1, relayed)
        none("从服务器下载")
    }

    @Test
    fun `下载时显示进度，可以取消`() {
        fake.slowApk = true
        publish("9.0.0")
        start()
        waitFor("以后再说")
        rule.onNodeWithText("更新").performClick()
        waitFor("正在下载 9.0.0")
        waitUntil { (model.update.received ?: 0) > 0 }
        shot("update-loading")
        rule.onNodeWithText("取消").performClick()
        waitUntil { model.update.received == null }
        waitFor("新版本 9.0.0")
        assertNull(model.update.problem)
        assertEquals("没下完的要删掉", 0, folder.list()!!.size)
        shot("update-about")
    }

    @Test
    fun `安装包和校验码不一致时不能安装`() {
        fake.releases = listOf(fake.release("9.0.0", "新功能").put("sha256", "0".repeat(64)))
        start()
        waitFor("以后再说")
        tap("更新")
        waitFor("安装包不完整")
        assertNull(model.update.ready)
        assertEquals(0, folder.list()!!.size)
        shot("update-broken")
        publish("9.0.0")
        rule.runOnIdle { model.update.check(now = true) }
        settle()
        tap("重新下载")
        waitFor("9.0.0 已下载好")
    }

    @Test
    fun `已是最新时能看更新记录和服务器版本`() {
        publish(BuildConfig.VERSION_NAME, "3.4.0")
        start()
        settle()
        none("以后再说")
        about()
        waitFor("已是最新")
        shot("update-latest")
        none("请更新服务器镜像")
        tap("更新记录")
        waitFor("正在使用")
        settle()
        shot("update-history")
        back()
        fake.serverVersion = "3.4.0"
        tap("检查更新")
        waitFor("版本较旧，请更新服务器镜像")
        assertTrue(fake.requests.any { it == "GET /api/app/releases?fresh=true" })
    }

    @Test
    fun `服务器还是旧版或查不到时说明原因`() {
        fake.releases = null
        start()
        settle()
        about()
        waitFor("版本较旧，请更新服务器镜像")
        none(UpdateModel.OLD_SERVER)
        waitFor("3.0.0")
        shot("update-old-server")
        fake.releaseError = "服务器连不上 GitHub，可以在“网络代理”里设置代理"
        fake.releases = emptyList()
        tap("检查更新")
        waitFor("服务器连不上 GitHub")
        waitFor("没有查到")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf(arrayOf("light"), arrayOf("dark"))
    }
}
