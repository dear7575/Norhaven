package com.norhaven.app

import android.Manifest
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationManagerCompat
import com.norhaven.app.notify.EXTRA_BUTTON
import com.norhaven.app.notify.EXTRA_HOME
import com.norhaven.app.notify.EXTRA_TRANSFERS
import com.norhaven.app.notify.EXTRA_KIND
import com.norhaven.app.notify.EXTRA_MAIL
import com.norhaven.app.notify.EXTRA_NOTICE
import com.norhaven.app.notify.EXTRA_SERVICE
import com.norhaven.app.notify.Hub
import com.norhaven.app.notify.MailService
import com.norhaven.app.notify.Notifier
import com.norhaven.app.notify.Push
import com.norhaven.app.ui.AppScreen
import com.norhaven.app.ui.ClawTheme
import com.norhaven.app.ui.SystemState
import com.norhaven.app.ui.isDark
import com.norhaven.app.widget.Widgets

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()
    private var theme by mutableStateOf("system")
    private var system by mutableStateOf(SystemState())
    private var shortcut by mutableStateOf<Shortcut?>(null)
    private var leftAt = 0L
    private var prompting = false

    /** 刚回到屏幕上；[toItem] 表示是从通知、桌面组件或图标菜单来看某一项的。 */
    private var opening = false
    private var toItem = false

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refreshSystem()
        if (granted) MailService.sync(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Notifier.createChannels(this)
        theme = model.store.theme
        if (AppIcon.retired(model.store.icon)) {
            model.chooseIcon(model.icon)
            model.icon.apply(this)
        }
        if (savedInstanceState == null) openFrom(intent)
        applySecure()
        setContent {
            val dark = isDark(theme)
            LaunchedEffect(dark) {
                val transparent = android.graphics.Color.TRANSPARENT
                val style = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
                enableEdgeToEdge(style, style)
            }
            // 大屏横着看；转动时页面会重建，所以按状态设置，不在离开页面时恢复。
            LaunchedEffect(model.wall) { requestedOrientation = if (model.wall) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            LaunchedEffect(model.session != null) { if (model.session != null) requestNotifications() }
            LaunchedEffect(model.session != null, model.icon, model.shortcuts) { if (model.session != null) Shortcut.publish(this@MainActivity, model.icon, model.shortcuts) else Shortcut.clear(this@MainActivity) }
            // 开了指纹解锁时，解锁后再执行。
            LaunchedEffect(shortcut, model.locked) {
                shortcut?.takeIf { !model.locked }?.let {
                    model.run(it)
                    shortcut = null
                }
            }
            ClawTheme(dark) {
                AppScreen(
                    model = model,
                    system = system,
                    theme = theme,
                    onTheme = {
                        theme = it
                        model.store.theme = it
                    },
                    onUnlock = ::unlock,
                    onFingerprint = ::setFingerprint,
                    onIcon = {
                        model.chooseIcon(it)
                        it.apply(this)
                    },
                    onAllowNotifications = ::openNotificationSettings,
                    onAllowBackground = ::openBatterySettings,
                    onAllowIsland = ::openIslandSettings,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openFrom(intent)
    }

    override fun onStart() {
        super.onStart()
        opening = true
        val away = SystemClock.elapsedRealtime() - leftAt
        if (leftAt > 0 && away > LOCK_AFTER_MS && model.session != null && model.store.fingerprint) model.locked = true
        refreshSystem()
        if (leftAt > 0) model.reload()
        // 在屏幕上时保持连接以便实时刷新，离开后断开。
        Hub.visible = true
        MailService.sync(this)
        Push.sync(this)
        if (model.locked) unlock()
    }

    override fun onResume() {
        super.onResume()
        // 要看的内容可能在 onStart 之后才送来，到这里才知道。
        if (opening) model.update.opened(plain = !toItem)
        opening = false
        toItem = false
    }

    override fun onStop() {
        leftAt = SystemClock.elapsedRealtime()
        if (!isChangingConfigurations) {
            // 不等倒数结束：离开后 App 随时可能被系统关掉，删除会落空。
            model.finishUndo()
            model.keepContent()
            Hub.visible = false
            Widgets.refresh(this)
            MailService.sync(this)
        }
        super.onStop()
    }

    private fun openFrom(intent: Intent) {
        // 从最近任务回来时系统会带上原来的内容，不重复打开。
        if (model.session == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val notice = intent.getLongExtra(EXTRA_NOTICE, 0)
        toItem = notice > 0 || intent.hasExtra(EXTRA_SERVICE) || intent.hasExtra(EXTRA_HOME) || intent.hasExtra(EXTRA_TRANSFERS) || Shortcut.of(intent) != null || Shared.given(intent) != null
        if (notice > 0) model.hub.open(notice, intent.getStringExtra(EXTRA_BUTTON))
        if (intent.hasExtra(EXTRA_HOME)) model.openHome()
        if (intent.hasExtra(EXTRA_TRANSFERS)) model.openTransfers()
        intent.getStringExtra(EXTRA_SERVICE)?.let { model.openMail(intent.getStringExtra(EXTRA_KIND).orEmpty(), it, intent.getStringExtra(EXTRA_MAIL).orEmpty()) }
        Shortcut.of(intent)?.let { shortcut = it }
        Shared.given(intent)?.let {
            model.wall = false
            model.shared = it
        }
    }

    private fun refreshSystem() {
        system = SystemState(
            notificationsAllowed = NotificationManagerCompat.from(this).areNotificationsEnabled(),
            backgroundAllowed = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
            islandSupported = Build.VERSION.SDK_INT >= 36,
            islandAllowed = Notifier.islandAllowed(this),
            canLock = getSystemService(KeyguardManager::class.java).isDeviceSecure,
        )
    }

    private fun requestNotifications() {
        if (!model.store.notify || NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun openNotificationSettings() {
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    private fun openIslandSettings() {
        try {
            startActivity(Intent("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS").putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        } catch (_: ActivityNotFoundException) {
            openNotificationSettings()
        }
    }

    private fun openBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    // ---------- 指纹解锁 ----------

    private fun unlock() = authenticate("解锁 Norhaven") { model.locked = false }

    /** 开关都要先验证，防止别人拿到手机后直接关掉。 */
    private fun setFingerprint(on: Boolean, done: () -> Unit) = authenticate(if (on) "开启指纹解锁" else "关闭指纹解锁") {
        model.store.fingerprint = on
        model.followLock()
        applySecure()
        done()
    }

    private fun authenticate(title: String, onSuccess: () -> Unit) {
        // 手机后来取消了锁屏密码时无法验证，直接放行，否则会再也打不开。
        if (!getSystemService(KeyguardManager::class.java).isDeviceSecure) {
            onSuccess()
            return
        }
        // 部分手机用单独页面输入锁屏密码，返回时不能再弹一次。
        if (prompting) return
        prompting = true
        val builder = BiometricPrompt.Builder(this).setTitle(title)
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }
        builder.build().authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                prompting = false
                onSuccess()
            }

            override fun onAuthenticationError(code: Int, message: CharSequence?) {
                prompting = false
            }
        })
    }

    /** 开启指纹解锁后，最近任务里不显示内容。 */
    private fun applySecure() {
        if (model.store.fingerprint) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private companion object {
        const val LOCK_AFTER_MS = 60_000L
    }
}
