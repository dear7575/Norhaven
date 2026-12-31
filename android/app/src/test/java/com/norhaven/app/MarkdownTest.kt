package com.norhaven.app

import com.norhaven.app.data.tokenText
import com.norhaven.app.data.tokensOf
import com.norhaven.app.ui.Block
import com.norhaven.app.ui.blocksOf
import com.norhaven.app.ui.piecesOf
import org.junit.Assert.assertEquals
import org.junit.Test

/** 回答里的格式：代码、表格、列表和链接。 */
class MarkdownTest {
    @Test
    fun `代码、标题、列表和引用`() {
        val text = "## 步骤\n先看：\n```bash\ndf -h\n  # 注释\n```\n1. 一\n2. 二\n   接着\n   - 里面\n\n> 引用\n> 两行\n---\n完"
        assertEquals(
            listOf(Block.Heading(2, "步骤"), Block.Words("先看："), Block.Code("bash", "df -h\n  # 注释", true), Block.Item(0, "1.", "一"), Block.Item(0, "2.", "二\n接着"), Block.Item(1, "•", "里面"), Block.Quote("引用\n两行"), Block.Line, Block.Words("完")),
            blocksOf(text),
        )
    }

    @Test
    fun `没写完的代码也当代码`() = assertEquals(listOf(Block.Code("kotlin", "val a = 1", false)), blocksOf("```kotlin\nval a = 1"))

    @Test
    fun `表格，数字靠右，竖线可以写在代码里`() {
        val table = blocksOf("| 名称 | 数 |\n|:--|--|\n| `a|b` | 1,200 |\n| c\\|d |\n后面").first() as Block.Table
        assertEquals(listOf("名称", "数"), table.head)
        assertEquals(listOf(listOf("`a|b`", "1,200"), listOf("c|d", "")), table.rows)
        assertEquals(listOf(false, true), table.right)
        assertEquals("一条竖线不算表格", listOf(Block.Words("a | b\n下一行")), blocksOf("a | b\n下一行"))
    }

    @Test
    fun `行内格式，不成对的照原样`() {
        fun shown(text: String) = piecesOf(text).joinToString("") { piece -> (if (piece.bold) "B" else "") + (if (piece.italic) "I" else "") + (if (piece.code) "C" else "") + (piece.link?.let { "<$it>" } ?: "") + "[${piece.text}]" }
        assertEquals("[用 ]B[粗]BC[ls *][，]I[斜]", shown("用 **粗`ls *`**，*斜*"))
        assertEquals("[2 * 3 * 4 和 **没写完]", shown("2 * 3 * 4 和 **没写完"))
        assertEquals("[见 ]<https://a.example.com/x_(1)>[这里][。]", shown("见 [这里](https://a.example.com/x_(1))。"))
        assertEquals("<https://a.example.com/b>[https://a.example.com/b][。]", shown("https://a.example.com/b。"))
        assertEquals("别的协议不能点", "[点我]", shown("[点我](javascript:alert)"))
        assertEquals("图片只当链接", "<https://a.example.com/p.png>[图]", shown("![图](https://a.example.com/p.png)"))
    }

    @Test
    fun `用量的写法`() {
        assertEquals(listOf("0", "999", "1 千", "6 千", "1 万", "3.4 万", "42 万", "100 万", "1.2 亿"), listOf(0L, 999, 1000, 6000, 9_999, 34_000, 420_000, 1_000_000, 120_000_000).map(::tokenText))
        assertEquals(4, tokensOf("你好abcdefg"))
    }
}
