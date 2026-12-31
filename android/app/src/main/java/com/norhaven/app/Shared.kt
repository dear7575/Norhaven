package com.norhaven.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import com.norhaven.app.data.HubService
import java.io.File
import java.net.URI

/** 分享过来的内容能拿来做什么；[kind] 是要用到的模块。 */
enum class ShareTo(val kind: String) { SITE("sites"), RENEW("renewlet"), SUB("substore"), MAIL(HubService.MAIL), BOOKMARK("openlist"), DRIVE("openlist"),

    /** 不是模块，打开了 AI 助手才有。 */
    AI("ai"),
}

/** 从别的 App 分享过来的内容：链接、文字，或者几个文件。 */
data class Shared(val text: String = "", val title: String = "", val files: List<Uri> = emptyList()) {
    val link: String? = if (files.isEmpty()) LINK.find(text)?.value?.trimEnd('.', ',', '。', '，', ')', '）') else null

    /** 一段节点链接，例如 vless:// 开头的。 */
    val nodes get() = files.isEmpty() && link == null && NODE.containsMatchIn(text)
    val empty get() = files.isEmpty() && text.isBlank()
    val host get() = link?.let { runCatching { URI(it).host }.getOrNull() ?: it.substringAfter("://").substringBefore('/') }.orEmpty().removePrefix("www.")

    /** 填进表单的名称：优先用网页标题。 */
    val name: String
        get() {
            val said = title.ifBlank { link?.let { text.replace(it, "") }.orEmpty() }.lines().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            return said.take(40).ifEmpty { host }
        }

    /** 看起来像订阅链接。 */
    private val subscription get() = link?.let { SUBSCRIPTION.containsMatchIn(it.substringAfter("://").substringAfter('/', "")) } == true

    /** 能做的事，只列添加了的模块；最可能要做的排在前面。 */
    fun choices(kinds: Set<String>): List<ShareTo> = when {
        files.isNotEmpty() -> listOf(ShareTo.AI, ShareTo.DRIVE)
        link != null -> listOf(ShareTo.SITE, ShareTo.RENEW, ShareTo.MAIL, ShareTo.BOOKMARK).let { if (subscription) listOf(ShareTo.SUB) + it else it + ShareTo.SUB } + ShareTo.AI
        nodes -> listOf(ShareTo.SUB, ShareTo.MAIL, ShareTo.AI)
        else -> listOf(ShareTo.AI, ShareTo.MAIL)
    }.filter { it.kind in kinds }

    /** 交给主界面接着做；文件的读取权限一起带过去。 */
    fun intent(context: Context, to: ShareTo): Intent = Intent(context, MainActivity::class.java).setAction(ACTION).putExtra(TO, to.name).putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, title)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        .apply { files.firstOrNull()?.let { first -> clipData = ClipData.newRawUri("", first).apply { files.drop(1).forEach { addItem(ClipData.Item(it)) } } } }

    /** 存进网盘的书签：一个打开就跳到网址的网页，手机和电脑都能用。 */
    fun bookmark(context: Context): Uri {
        val target = link.orEmpty().escaped()
        val name = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").trim().trimStart('.').ifEmpty { "书签" }
        val file = File(File(context.cacheDir, "share").apply { mkdirs() }, "$name.html")
        file.writeText("<!doctype html><meta charset=\"utf-8\"><title>${name.escaped()}</title><meta http-equiv=\"refresh\" content=\"0;url=$target\"><a href=\"$target\">$target</a>\n")
        return Uri.fromFile(file)
    }

    companion object {
        private const val ACTION = "com.norhaven.app.SHARED"
        private const val TO = "to"

        /** 太长的文字不是用来分享的，还会让界面卡住。 */
        private const val MAX_TEXT = 100_000
        private const val MAX_FILES = 100
        private val LINK = Regex("https?://[^\\s<>\"'，。）】]+", RegexOption.IGNORE_CASE)
        private val NODE = Regex("(?m)^\\s*(vmess|vless|trojan|ss|ssr|hysteria2?|hy2|tuic|anytls|wireguard)://", RegexOption.IGNORE_CASE)
        private val SUBSCRIPTION = Regex("\\bsub|subscri|token=|clash|/client/|/download/", RegexOption.IGNORE_CASE)

        private fun String.escaped() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        /** 读取别的 App 分享来的；只收 content 地址，并且不能是自己的文件，免得被人借来读 App 里的东西。 */
        fun of(context: Context, intent: Intent): Shared? {
            val uris = when (intent.action) {
                Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
                Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                else -> return null
            }
            val files = uris.filterNotNull().filter { it.scheme == "content" && it.authority?.substringAfterLast('@')?.startsWith(context.packageName) == false }.take(MAX_FILES)
            return Shared(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty().trim().take(MAX_TEXT), intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty().trim().take(200), files).takeIf { !it.empty }
        }

        /** 读取 [intent] 交过来的。 */
        fun given(intent: Intent): Pair<ShareTo, Shared>? {
            if (intent.action != ACTION) return null
            val to = ShareTo.entries.firstOrNull { it.name == intent.getStringExtra(TO) } ?: return null
            val clip = intent.clipData
            return to to Shared(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty(), intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty(), if (clip == null) emptyList() else List(clip.itemCount) { clip.getItemAt(it).uri }.filterNotNull())
        }
    }
}
