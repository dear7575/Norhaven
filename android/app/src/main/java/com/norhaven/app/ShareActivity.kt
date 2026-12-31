package com.norhaven.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.norhaven.app.data.Store
import com.norhaven.app.ui.ClawTheme
import com.norhaven.app.ui.ShareSheet
import com.norhaven.app.ui.isDark

/** 从别的 App 分享过来时打开：显示分享的内容和能做的事，点了才交给主界面去做。 */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val shared = Shared.of(this, intent) ?: return finish()
        val store = Store(this)
        setContent {
            ClawTheme(isDark(store.theme)) {
                ShareSheet(shared, store.session() != null, if (store.assistant) store.kinds + ShareTo.AI.kind else store.kinds, ::finish) {
                    startActivity(shared.intent(this, it))
                    finish()
                }
            }
        }
    }
}
