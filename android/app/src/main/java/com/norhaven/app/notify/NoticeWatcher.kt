package com.norhaven.app.notify

import android.content.Context
import com.norhaven.app.data.Api
import com.norhaven.app.data.Notice
import com.norhaven.app.data.Session
import com.norhaven.app.data.Store
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant

/** 找出上次检查之后到达的通知并提醒，新邮件也是其中一种。每次连上服务器都会执行，断线期间的不会漏掉。 */
object NoticeWatcher {
    private const val MAX_SHOWN = 5

    /** 服务器恢复后发来的通知，原来的“连不上”不用再留着。 */
    private const val BACK = "Norhaven 已恢复"
    private val mutex = Mutex()

    suspend fun check(context: Context, session: Session) {
        val store = Store(context)
        val api = Api(session)
        val last = store.lastNoticeId
        // 联网查询不占用锁，否则网络慢时会拖住刚推送来的提醒。首次只记下最新编号，不提醒已有的通知。
        val items = if (last < 0) api.notices(limit = 1, mails = true).items else api.notices(limit = 50, after = last, mails = true).items
        val shown = Notifier.activeNotices(context)
        val waiting = if (shown.isEmpty()) emptySet() else api.notices(limit = 200, unread = true, mails = true).items.mapTo(HashSet()) { it.id }
        mutex.withLock {
            store.lastNoticeId = maxOf(store.lastNoticeId, last, items.maxOfOrNull { it.id } ?: 0)
            // 在网页或别的手机上读过的，这里也一起收起。
            (shown - waiting - WATCH_ID).forEach { Notifier.cancelNotice(context, it) }
            show(context, store, selectNew(items, last, Instant.now()))
        }
    }

    /** 系统推送送来的通知；与查询共用提醒记录，同一条只提醒一次。 */
    suspend fun pushed(context: Context, notice: Notice) {
        val store = Store(context)
        val fresh = mutex.withLock { show(context, store, listOf(notice)) }
        val result = when {
            !Notifier.noticesAllowed(context, notice) -> "收到，但系统不允许通知"
            !fresh -> "收到，之前已提醒过"
            else -> {
                // 系统登记通知需要一点时间。
                delay(400)
                if (notice.id in Notifier.activeNotices(context)) "已显示" else "收到，但系统没有显示"
            }
        }
        store.logPush(notice.id, result)
    }

    private fun show(context: Context, store: Store, notices: List<Notice>): Boolean {
        if (!store.notify) return false
        val known = store.notifiedNotices
        // 失联检查的提醒都用同一个编号，每次都显示。
        val fresh = notices.filter { it.id !in known || it.id == WATCH_ID }
        if (fresh.isEmpty()) return false
        store.notifiedNotices = known + fresh.map { it.id }.filter { it != WATCH_ID }
        if (fresh.any { it.kind == OWN && it.title == BACK }) Notifier.cancelNotice(context, WATCH_ID)
        Notifier.showNotices(context, fresh)
        if (store.autoCopy) fresh.lastOrNull { it.mail?.code != null }?.mail?.code?.let { copyText(context, it, secret = true) }
        return true
    }

    /** 按到达先后返回，最多 [MAX_SHOWN] 条；设为“只进列表”的不提醒。 */
    fun selectNew(items: List<Notice>, lastId: Long, now: Instant): List<Notice> {
        if (lastId < 0) return emptyList()
        val since = now.minus(Duration.ofDays(1))
        return items.filter { it.id > lastId && it.unread && it.remind && (it.at == null || it.at.isAfter(since)) }.sortedBy { it.id }.takeLast(MAX_SHOWN)
    }
}
