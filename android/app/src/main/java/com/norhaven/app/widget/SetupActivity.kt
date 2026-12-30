package com.norhaven.app.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import com.norhaven.app.data.Store
import com.norhaven.app.ui.ClawTheme
import com.norhaven.app.ui.EmptyState
import com.norhaven.app.ui.PageFrame
import com.norhaven.app.ui.WidgetPicker
import com.norhaven.app.ui.isDark

/** 放组件时，或在桌面上长按组件点“设置”时打开：选它显示哪个节点、订阅或按钮。 */
class SetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, result)
        // 别的应用也能打开这个页面，不是自己的组件一律不理。
        val kind = Widgets.kindOf(this, id)?.takeIf { it.choose } ?: return finish()
        val store = Store(this)
        if (store.fingerprint) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val signedIn = store.session() != null
        // 没登录、没读到或者不想选时，也照样放上去，按默认显示。
        setResult(RESULT_OK, result)
        setContent {
            ClawTheme(isDark(store.theme)) {
                val tall = LocalConfiguration.current.screenHeightDp.dp
                PageFrame(kind.label, ::finish) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(16.dp)) {
                            if (!signedIn) EmptyState("还没有登录", "登录 Norhaven 后，再长按组件来选。")
                            else WidgetPicker(kind, id, Modifier.heightIn(max = tall * 0.68f), ::finish)
                        }
                    }
                }
            }
        }
    }

    /** 安卓 11 及更早，放好后系统不会再通知更新，要自己画第一次。 */
    override fun onStop() {
        super.onStop()
        if (isFinishing) Widgets.refresh(this)
    }
}
