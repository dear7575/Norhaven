package com.norhaven.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.norhaven.app.data.splitLinks

/** 回答里的一段。图片不会加载，只当作链接。 */
internal sealed interface Block {
    data class Words(val text: String) : Block
    data class Heading(val level: Int, val text: String) : Block

    /** [closed] 为假时还没有写完。 */
    data class Code(val language: String, val text: String, val closed: Boolean) : Block
    data class Table(val head: List<String>, val rows: List<List<String>>, val right: List<Boolean>) : Block
    data class Item(val depth: Int, val mark: String, val text: String) : Block
    data class Quote(val text: String) : Block
    data object Line : Block
}

private val FENCE = Regex("^\\s*(`{3,}|~{3,})\\s*([^`\\s]*).*$")
private val HEADING = Regex("^\\s{0,3}(#{1,6})\\s+(.+?)\\s*#*\\s*$")
private val ITEM = Regex("^(\\s*)([-*+•]|\\d{1,3}[.)、])\\s+(.*)$")
private val RULE = Regex("^\\s{0,3}([-*_])(\\s*\\1){2,}\\s*$")
private val BARS = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$")

/** 把 Markdown 拆成一段一段；认不出来的照原样留着。 */
internal fun blocksOf(source: String): List<Block> {
    val lines = source.replace("\r\n", "\n").lines()
    val found = mutableListOf<Block>()
    val words = mutableListOf<String>()
    fun flush() {
        if (words.isNotEmpty()) found += Block.Words(words.joinToString("\n"))
        words.clear()
    }
    var at = 0
    while (at < lines.size) {
        val line = lines[at]
        val fence = FENCE.find(line)
        if (fence != null) {
            flush()
            val mark = fence.groupValues[1]
            val indent = line.length - line.trimStart().length
            val end = (at + 1 until lines.size).firstOrNull { next -> lines[next].trim().let { it.length >= mark.length && it.all { one -> one == mark[0] } } }
            val inside = lines.subList(at + 1, end ?: lines.size).map { it.drop(minOf(indent, it.length - it.trimStart().length)) }
            found += Block.Code(fence.groupValues[2], inside.joinToString("\n").trimEnd('\n'), end != null)
            at = (end ?: lines.size) + 1
            continue
        }
        val next = lines.getOrNull(at + 1).orEmpty()
        if ('|' in line && '-' in next && ('|' in next) && BARS.matches(next)) {
            flush()
            val head = cells(line)
            val right = cells(next).map { it.endsWith(':') && !it.startsWith(':') }
            var row = at + 2
            val rows = mutableListOf<List<String>>()
            while (row < lines.size && '|' in lines[row] && lines[row].isNotBlank()) rows += cells(lines[row++]).let { list -> List(head.size) { list.getOrElse(it) { "" } } }
            // 没有写明对齐时，整列都是数字的靠右。
            found += Block.Table(head, rows, List(head.size) { index -> right.getOrElse(index) { false } || index > 0 && rows.isNotEmpty() && rows.all { looksNumber(it[index]) } })
            at = row
            continue
        }
        val heading = HEADING.find(line)
        val item = ITEM.find(line)
        when {
            line.isBlank() -> flush()
            RULE.matches(line) -> {
                flush()
                found += Block.Line
            }
            heading != null -> {
                flush()
                found += Block.Heading(heading.groupValues[1].length, heading.groupValues[2])
            }
            line.trimStart().startsWith(">") -> {
                flush()
                val text = line.trimStart().removePrefix(">").trim()
                val last = found.lastOrNull()
                if (last is Block.Quote && at > 0 && lines[at - 1].trimStart().startsWith(">")) found[found.lastIndex] = Block.Quote(last.text + "\n" + text) else found += Block.Quote(text)
            }
            item != null -> {
                flush()
                val (space, mark, text) = item.destructured
                found += Block.Item((space.replace("\t", "    ").length / 2).coerceAtMost(4), if (mark[0].isDigit()) mark.trimEnd('.', ')', '、') + "." else "•", text)
            }
            // 缩进的是上一条没写完的。
            words.isEmpty() && line.startsWith("  ") && found.lastOrNull() is Block.Item && lines[at - 1].isNotBlank() -> found[found.lastIndex] = (found.last() as Block.Item).let { it.copy(text = it.text + "\n" + line.trim()) }
            else -> words += line.trim()
        }
        at++
    }
    flush()
    return found
}

/** 表格一行里的各格；`\|` 和代码里的竖线不算分隔。 */
private fun cells(line: String): List<String> {
    val found = mutableListOf(StringBuilder())
    var code = false
    val text = line.trim().removePrefix("|").let { if (it.endsWith("|") && !it.endsWith("\\|")) it.dropLast(1) else it }
    text.forEachIndexed { index, one ->
        when {
            one == '`' -> {
                code = !code
                found.last().append(one)
            }
            one == '|' && index > 0 && text[index - 1] == '\\' -> found.last().setCharAt(found.last().length - 1, '|')
            one == '|' && !code -> found += StringBuilder()
            else -> found.last().append(one)
        }
    }
    return found.map { it.toString().trim().replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n") }
}

private fun looksNumber(text: String) = text.replace("*", "").trim().let { word -> word.isEmpty() || word.length <= 14 && word.any(Char::isDigit) && Regex("^[^\\p{L}\\d]{0,3}\\d[\\d,.:]*\\s*[%A-Za-z万亿元]{0,5}$").matches(word) }

/** 行内的一小段；[link] 不为空时能点。 */
internal data class Piece(val text: String, val bold: Boolean = false, val italic: Boolean = false, val gone: Boolean = false, val code: Boolean = false, val link: String? = null)

private val INLINE = Regex(
    "(`+)(.+?)\\1(?!`)|!?\\[([^\\]\\n]*)]\\(\\s*<?([^\\s()<>]+(?:\\([^\\s()]*\\)[^\\s()<>]*)*)>?(?:\\s+\"[^\"]*\")?\\s*\\)|(https?://[^\\s<>\"'`，。；：、！？（）【】《》]+)|" +
        "\\*\\*(?=\\S)(.+?)(?<=\\S)\\*\\*|~~(?=\\S)(.+?)(?<=\\S)~~|(?<![*\\w])\\*(?=[^\\s*])([^*\\n]+?)(?<=[^\\s*])\\*(?![*\\w])|\\\\([\\\\`*_{}\\[\\]()#+.!|>~-])",
)

/** 拆开粗体、代码和链接；没有成对的符号照原样显示。 */
internal fun piecesOf(text: String, base: Piece = Piece("")): List<Piece> {
    val found = mutableListOf<Piece>()
    var at = 0
    for (match in INLINE.findAll(text)) {
        if (match.range.first > at) found += base.copy(text = text.substring(at, match.range.first))
        at = match.range.last + 1
        val group = match.groups
        when {
            group[2] != null -> found += base.copy(text = group[2]!!.value.let { if (it.length > 2 && it.startsWith(' ') && it.endsWith(' ')) it.drop(1).dropLast(1) else it }, code = true)
            group[4] != null -> {
                val address = group[4]!!.value
                val name = group[3]!!.value.ifEmpty { address }
                found += if (safe(address)) piecesOf(name.replace("http://", "").replace("https://", ""), base.copy(link = address)) else listOf(base.copy(text = name))
            }
            group[5] != null -> {
                val address = group[5]!!.value.trimEnd('.', ',', ';', ':', '!', '?', '*', ')').let { if (it.count { one -> one == '(' } > it.count { one -> one == ')' }) "$it)" else it }
                found += base.copy(text = address, link = base.link ?: address)
                at = match.range.first + address.length
                if (at <= match.range.last) found += base.copy(text = text.substring(at, match.range.last + 1))
                at = match.range.last + 1
            }
            group[6] != null -> found += piecesOf(group[6]!!.value, base.copy(bold = true))
            group[7] != null -> found += piecesOf(group[7]!!.value, base.copy(gone = true))
            group[8] != null -> found += piecesOf(group[8]!!.value, base.copy(italic = true))
            group[9] != null -> found += base.copy(text = group[9]!!.value)
        }
    }
    if (at < text.length) found += base.copy(text = text.substring(at))
    return found
}

/** 只打开网页和邮箱，其他的不当作链接。 */
private fun safe(address: String) = Regex("^(https?://|mailto:)", RegexOption.IGNORE_CASE).containsMatchIn(address)

@Composable
private fun inline(text: String, onLink: (String) -> Unit): AnnotatedString {
    val colors = palette
    return remember(text, colors) {
        buildAnnotatedString {
            piecesOf(text).forEach { piece ->
                val style = SpanStyle(
                    fontWeight = if (piece.bold) FontWeight.SemiBold else null, fontStyle = if (piece.italic) FontStyle.Italic else null,
                    fontFamily = if (piece.code) FontFamily.Monospace else null, fontSize = if (piece.code) 0.9.em else androidx.compose.ui.unit.TextUnit.Unspecified,
                    background = if (piece.code) colors.text.copy(alpha = 0.07f) else Color.Unspecified, textDecoration = if (piece.gone) TextDecoration.LineThrough else null,
                )
                if (piece.link == null) withStyle(style) { append(piece.text) }
                else withLink(LinkAnnotation.Clickable(piece.link, TextLinkStyles(SpanStyle(color = colors.control))) { onLink(piece.link) }) { withStyle(style) { append(piece.text) } }
            }
        }
    }
}

/** 普通文字，里面的网址能点；链接先给看完整地址，再决定要不要打开。 */
@Composable
internal fun LinkedText(model: com.norhaven.app.AppModel, text: String, modifier: Modifier = Modifier) {
    val colors = palette
    var link by remember { mutableStateOf<String?>(null) }
    val shown = remember(text, colors) {
        buildAnnotatedString {
            splitLinks(text).forEach { (words, address) ->
                if (address == null) append(words) else withLink(LinkAnnotation.Clickable(address, TextLinkStyles(SpanStyle(color = colors.control))) { link = address }) { append(words) }
            }
        }
    }
    SelectionContainer(modifier) { Text(shown, Modifier.fillMaxWidth(), colors.text, style = Type.body) }
    link?.let { LinkSheet(it, { address -> model.copy(address, "已复制") }) { link = null } }
}

/** 显示一段 Markdown。链接先给看完整地址，再决定要不要打开。 */
@Composable
internal fun Markdown(text: String, onCopy: (String) -> Unit, modifier: Modifier = Modifier) {
    val blocks = remember(text) { blocksOf(text) }
    var link by remember { mutableStateOf<String?>(null) }
    val open = remember { { address: String -> link = address } }
    SelectionContainer(modifier) {
        Column(Modifier.fillMaxWidth()) {
            blocks.forEachIndexed { index, block ->
                val before = blocks.getOrNull(index - 1)
                Box(Modifier.padding(top = if (before == null) 0.dp else if (block is Block.Item && before is Block.Item) 6.dp else if (block is Block.Heading) 18.dp else 12.dp)) { BlockView(block, open, onCopy) }
            }
        }
    }
    link?.let { LinkSheet(it, onCopy) { link = null } }
}

@Composable
private fun BlockView(block: Block, onLink: (String) -> Unit, onCopy: (String) -> Unit) {
    val body = Type.body.copy(lineHeight = 25.sp)
    when (block) {
        is Block.Words -> Text(inline(block.text, onLink), color = palette.text, style = body)
        is Block.Heading -> Text(inline(block.text, onLink), Modifier.semantics { heading() }, palette.text, style = Type.title.copy(fontSize = if (block.level <= 1) 19.sp else if (block.level == 2) 17.5.sp else 16.sp, lineHeight = 26.sp))
        is Block.Item -> Row(Modifier.padding(start = (block.depth * 16).dp), Arrangement.spacedBy(8.dp)) {
            Text(block.mark, Modifier.widthIn(min = 14.dp), palette.text3, style = body.digits)
            Text(inline(block.text, onLink), Modifier.weight(1f), palette.text, style = body)
        }
        is Block.Quote -> Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(11.dp)) {
            Box(Modifier.width(3.dp).fillMaxHeight().clip(CircleShape).background(palette.line))
            Text(inline(block.text, onLink), Modifier.weight(1f), palette.text2, style = body)
        }
        is Block.Code -> CodeView(block, onCopy)
        is Block.Table -> TableView(block, onLink)
        Block.Line -> Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(0.5.dp).background(palette.line))
    }
}

/** 一段代码：上面是语言和复制，太宽时横着滑。 */
@Composable
private fun CodeView(code: Block.Code, onCopy: (String) -> Unit) = Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(if (palette.dark) palette.field else palette.text.copy(alpha = 0.045f))) {
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 5.dp, top = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Label(code.language.ifEmpty { "代码" }, Type.facts, Modifier.weight(1f), palette.text3)
        Box(Modifier.size(36.dp).clip(CircleShape).tap { onCopy(code.text) }, Alignment.Center) { Glyph(Glyph.Copy, 15.dp, "复制代码", palette.text3) }
    }
    Text(code.text, Modifier.horizontalScroll(rememberScrollState()).padding(start = 14.dp, end = 14.dp, bottom = 13.dp), palette.text, softWrap = false, style = Type.facts.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp))
}

/** 表格：列少时平分宽度，列多时横着滑。 */
@Composable
private fun TableView(table: Block.Table, onLink: (String) -> Unit) = Card(radius = 14.dp) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // 每列按里面最长的字估宽度，放得下就把多出来的分掉。
        val wish = remember(table) { List(table.head.size) { at -> (listOf(table.head[at]) + table.rows.map { it[at] }).maxOf { width(it) }.coerceIn(44, 210) } }
        val room = maxWidth.value - 28f - 14f * (wish.size - 1)
        val most = wish.sum().toFloat()
        val widths = if (most <= room) wish.map { it + (room - most) * it / most } else if (wish.size <= 3 && most <= room * 1.6f) wish.map { it * room / most } else wish.map { it.toFloat() }
        Column(Modifier.then(if (widths.sum() > room + 1) Modifier.horizontalScroll(rememberScrollState()) else Modifier).padding(horizontal = 14.dp)) {
            (listOf(table.head) + table.rows).forEachIndexed { index, row ->
                if (index > 0) Box(Modifier.width((widths.sum() + 14f * (widths.size - 1)).dp).height(0.5.dp).background(palette.hairline))
                Row(Modifier.padding(vertical = 10.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                    row.forEachIndexed { at, cell ->
                        Text(
                            inline(cell, onLink), Modifier.width(widths[at].dp), if (index == 0) palette.text3 else palette.text, textAlign = if (table.right[at]) TextAlign.End else TextAlign.Start,
                            style = (if (index == 0) Type.facts else Type.value.copy(lineHeight = 20.sp)).digits,
                        )
                    }
                }
            }
        }
    }
}

/** 大约多宽，单位 dp。 */
private fun width(text: String) = text.lines().maxOf { line -> piecesOf(line).sumOf { piece -> piece.text.sumOf { if (it.code >= 0x2E80) 15 else 8 } } } + 2

/** 模型写的文字和真正的地址可能不一样，打开前先看清楚。 */
@Composable
private fun LinkSheet(address: String, onCopy: (String) -> Unit, onDismiss: () -> Unit) = Sheet("打开链接", onDismiss) {
    val handler = androidx.compose.ui.platform.LocalUriHandler.current
    Card(radius = 16.dp) { Label(address, Type.value, Modifier.padding(14.dp), lines = 12) }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AppButton("复制", Modifier.weight(1f), ButtonKind.PLAIN) {
            onCopy(address)
            onDismiss()
        }
        AppButton("打开", Modifier.weight(1f), ButtonKind.SOLID) {
            runCatching { handler.openUri(address) }
            onDismiss()
        }
    }
}
