package com.norhaven.app.data

import android.content.Context
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** 和 AI 助手的对话，一个对话一个文件，加密保存在这台手机里，不参与备份。 */
class Talks(context: Context, private val store: Store) {
    private val folder = File(context.noBackupFilesDir, "talks")
    private val index = File(folder, "index")

    /** 列表里要显示的内容，新的在前。 */
    suspend fun heads(): List<TalkHead> = onDisk {
        import()
        runCatching { JSONArray(open(index) ?: return@runCatching emptyList()).objects().map { it.toTalkHead() } }.getOrDefault(emptyList())
    }

    suspend fun read(id: String): Talk? = onDisk { open(file(id))?.let(::readTalk) }

    /** 保存一个对话；[heads] 是保存以后的整个列表。 */
    suspend fun save(talk: Talk, heads: List<TalkHead>) = onDisk {
        write(file(talk.id), talk.saved())
        write(index, list(heads))
    }

    suspend fun remove(id: String, heads: List<TalkHead>) = onDisk {
        file(id).delete()
        write(index, list(heads))
    }

    /** 哪些对话里有 [word]。 */
    suspend fun find(word: String, heads: List<TalkHead>): Set<String> = onDisk {
        heads.filter { head -> head.title.contains(word, true) || open(file(head.id))?.let(::readTalk)?.turns.orEmpty().any { it.question.contains(word, true) || it.reply?.answer.orEmpty().contains(word, true) } }.map { it.id }.toSet()
    }

    /** 全部删掉；排在前面的保存之后，免得删了又写回来。 */
    suspend fun clear() = onDisk { folder.deleteRecursively() }

    /** 4.5 的对话存在别处，挪过来接着用。 */
    private fun import() {
        val old = store.chat ?: return
        val turns = readOldTurns(old)
        if (turns.isNotEmpty() && !index.exists()) {
            val talk = Talk("old", ChatMode.NORHAVEN, titleOf(turns.first().question), java.time.Instant.now(), turns)
            write(file(talk.id), talk.saved())
            write(index, list(listOf(talk.head)))
        }
        store.chat = null
    }

    private fun list(heads: List<TalkHead>) = JSONArray(heads.map { it.toJson() }).toString()

    private fun file(id: String) = File(folder, "talk-${id.filter { it.isLetterOrDigit() || it == '-' }}")

    /** 解不开时当作没有。 */
    private fun open(file: File): String? = if (file.exists()) runCatching { store.decrypt(file.readText()) }.getOrNull() else null

    /** 先写到旁边再换过去，写到一半退出时原来的还在。 */
    private fun write(file: File, text: String) {
        folder.mkdirs()
        val part = File(folder, "${file.name}.part")
        part.writeText(store.encrypt(text))
        part.renameTo(file) || file.delete() && part.renameTo(file)
    }

    private suspend fun <T> onDisk(block: () -> T): T = withContext(disk) { block() }

    companion object {
        /** 一个一个来，后保存的不会被先保存的盖掉。 */
        private val disk = Executors.newSingleThreadExecutor { Thread(it, "talks").apply { isDaemon = true } }.asCoroutineDispatcher()

        /** 对话的名称就是第一个问题。 */
        fun titleOf(question: String): String = question.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty().let { if (it.length > 40) it.take(40) + "…" else it }
    }
}
