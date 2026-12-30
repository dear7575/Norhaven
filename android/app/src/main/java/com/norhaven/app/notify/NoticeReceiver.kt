package com.norhaven.app.notify

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.norhaven.app.data.About
import com.norhaven.app.data.Api
import com.norhaven.app.data.Notice
import com.norhaven.app.data.Store
import com.norhaven.app.data.pauseNode
import com.norhaven.app.data.readable
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 通知上的“知道了”和“1 小时内别提醒”，不用打开 App。 */
class NoticeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending: PendingResult? = goAsync()
        handle(context.applicationContext, intent).invokeOnCompletion { pending?.finish() }
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun known(context: Context, notice: Notice) = send(context, "known", notice) {}

        fun mute(context: Context, notice: Notice, about: About) = send(context, "mute", notice) { putExtra(EXTRA_SERVICE, about.service).putExtra(EXTRA_MAIL, about.id) }

        private fun send(context: Context, act: String, notice: Notice, fill: Intent.() -> Unit): PendingIntent {
            val intent = Intent(context, NoticeReceiver::class.java).setData(Uri.parse("norhaven:$act/${notice.id}")).putExtra(EXTRA_NOTICE, notice.id).apply(fill)
            return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        internal fun handle(context: Context, intent: Intent): Job {
            val id = intent.getLongExtra(EXTRA_NOTICE, 0)
            val service = intent.getStringExtra(EXTRA_SERVICE)
            val node = intent.getStringExtra(EXTRA_MAIL)
            // “知道了”先收起，已读没有记上也不要紧。
            if (service == null) Notifier.cancelNotice(context, id)
            return scope.launch {
                val api = Store(context).session()?.let(::Api) ?: return@launch
                // 系统最多给 10 秒，留出余量。
                val said = try {
                    withTimeoutOrNull(8000) {
                        if (service != null && node != null) api.pauseNode(service, node, 3600)
                        if (id != WATCH_ID) api.readNotices(id)
                        if (service != null) "1 小时内不再提醒" else ""
                    } ?: "没有连上服务器"
                } catch (error: IOException) {
                    error.readable()
                }
                if (service == null) return@launch
                if (said.startsWith("1 小时")) Notifier.cancelNotice(context, id)
                withContext(Dispatchers.Main) { Toast.makeText(context, said, Toast.LENGTH_SHORT).show() }
            }
        }
    }
}
