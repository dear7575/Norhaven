package com.norhaven.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

class FilterOption(val id: String, val text: String, val count: Int? = null)

/** 筛选面板里的一组，第一项表示不筛选；[sort] 是排序，不算筛选。 */
class FilterGroup(
    val title: String, val options: List<FilterOption>, val picked: String, val sort: Boolean = false, val icon: ImageVector = Glyph.Layers, val onPick: (String) -> Unit,
) {
    val active get() = !sort && picked != options.first().id
    /** 文字太长，一行放不下三个。 */
    val long get() = options.any { option -> option.text.sumOf { if (it.code > 0x2E7F) 2.0 else 1.1 } > 14 }
}

/** 最常用的一项筛选，留在外面，点一下打开或关掉。 */
class QuickFilter(val text: String, val count: Int?, val on: Boolean, val onChange: (Boolean) -> Unit)

/**
 * 列表上方的标题和筛选：平时只有一个按钮，写着现在的范围，点开后从面板里选。
 *
 * [all] 是没有筛选时按钮上的字。选项再多也不会超出一行。
 */
@Composable
fun FilterBar(title: String, groups: List<FilterGroup>, all: String = "全部", count: Int? = null, quick: QuickFilter? = null, top: Dp = 6.dp) {
    var open by rememberSaveable { mutableStateOf(false) }
    // 只有“全部”可选时没有必要出现；选中的那项后来被删掉时，仍要能恢复全部。
    val useful = groups.filter { it.options.size > 1 || it.active }
    val active = useful.filter { it.active }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 30.dp).padding(start = 20.dp, end = 16.dp, top = top, bottom = 8.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
    ) {
        Label(title, Type.group, Modifier.weight(1f).semantics { heading() }, palette.text2)
        if (quick != null) Pill(quick.on, "${quick.text}${quick.count?.let { " $it" }.orEmpty()}", Role.Checkbox, onClick = { quick.onChange(!quick.on) }) { Label(it, Type.pill.digits, color = pillText(quick.on)) }
        if (useful.isNotEmpty()) {
            val on = active.isNotEmpty()
            val picked = active.map { group -> group.options.firstOrNull { it.id == group.picked } ?: FilterOption(group.picked, "已筛选") }
            val text = if (picked.size == 1) picked[0].text + picked[0].count?.let { " $it" }.orEmpty() else if (on) picked.joinToString(" · ") { it.text } else if (useful.all { it.sort }) "排序" else all + count?.let { " $it" }.orEmpty()
            Pill(on, "筛选，现在是$text", Role.DropdownList, if (on) ({ active.forEach { it.onPick(it.options.first().id) } }) else null, { open = true }) {
                Label(text, Type.pill.digits, Modifier.weight(1f, fill = false), pillText(on))
                if (!on) Glyph(Glyph.Down, 12.dp, tint = palette.text3)
            }
        }
    }
    if (open) FilterSheet(useful) { open = false }
}

@Composable
private fun pillText(on: Boolean) = if (on) palette.primaryText else palette.text2

/** [onClear] 不为空时右边有一个叉。 */
@Composable
private fun Pill(on: Boolean, description: String, role: Role, onClear: (() -> Unit)? = null, onClick: () -> Unit, content: @Composable RowScope.(String) -> Unit) {
    val press = rememberPress(0.95f)
    val back by animateColorAsState(if (on) palette.primary else palette.card, tween(140), label = "pill")
    Row(press.shrink.height(30.dp).widthIn(max = 190.dp).clip(CircleShape).background(back), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f, fill = false).height(30.dp).tap(press, Feel.TICK, role = role, onClick = onClick).semantics(mergeDescendants = true) { contentDescription = description; selected = on }
                .padding(start = 12.dp, end = if (onClear != null) 2.dp else 11.dp),
            Arrangement.spacedBy(4.dp), Alignment.CenterVertically,
        ) { content(description) }
        if (onClear != null) Box(Modifier.width(30.dp).height(30.dp).tap(feel = Feel.TICK, onClick = onClear), Alignment.Center) { Glyph(Glyph.Close, 12.dp, "清除筛选", palette.primaryText) }
    }
}

/** 选中一项就关上；放得下的排成一样大的格子，长的每行一个。 */
@Composable
private fun FilterSheet(groups: List<FilterGroup>, onDismiss: () -> Unit) {
    val sorts = groups.count { it.sort }
    Sheet(if (sorts == groups.size) "排序" else if (sorts > 0) "筛选和排序" else "筛选", onDismiss) {
        val words = remember { mutableStateMapOf<String, String>() }
        fun pick(group: FilterGroup, option: FilterOption) {
            if (option.id != group.picked) group.onPick(option.id)
            onDismiss()
        }
        LazyColumn(Modifier.heightIn(max = 520.dp)) {
            groups.forEachIndexed { index, group ->
                if (groups.size > 1) item(key = "title-${group.title}") {
                    Label(group.title, Type.section, Modifier.padding(start = 6.dp, end = 6.dp, top = if (index == 0) 0.dp else 16.dp, bottom = 7.dp).semantics { heading() }, palette.text3)
                }
                if (!group.long) items(group) { pick(group, it) } else {
                    val word = words[group.title].orEmpty().trim()
                    if (group.options.size > 9) item(key = "search-${group.title}") {
                        Box(Modifier.padding(bottom = 8.dp)) { Field(words[group.title].orEmpty(), { words[group.title] = it }, "搜索", minHeight = 42.dp, leading = Glyph.Search, clearable = true) }
                    }
                    val shown = group.options.filter { word.isEmpty() || it.text.contains(word, true) }
                    itemsIndexed(shown, key = { _, it -> "${group.title}/${it.id}" }) { at, option ->
                        val first = if (at == 0) 16.dp else 0.dp
                        val last = if (at == shown.lastIndex) 16.dp else 0.dp
                        Column(Modifier.clip(RoundedCornerShape(first, first, last, last)).background(palette.card)) {
                            if (at > 0) Divider(47.dp)
                            ChoiceRow(option.text, option.count?.let { "$it" }, if (option === group.options.first()) Glyph.Layers else group.icon, option.id == group.picked) { pick(group, option) }
                        }
                    }
                    if (shown.isEmpty()) item(key = "none-${group.title}") { EmptyState("没有找到") }
                }
            }
        }
    }
}

private const val COLUMNS = 3

private fun LazyListScope.items(group: FilterGroup, onPick: (FilterOption) -> Unit) {
    val rows = group.options.chunked(COLUMNS)
    val counted = group.options.any { it.count != null }
    itemsIndexed(rows, key = { index, _ -> "${group.title}-row-$index" }) { index, row ->
        Row(Modifier.fillMaxWidth().padding(top = if (index == 0) 0.dp else 8.dp), Arrangement.spacedBy(8.dp)) {
            row.forEach { option ->
                val on = option.id == group.picked
                Column(
                    Modifier.weight(1f).height(if (counted) 54.dp else 44.dp).clip(RoundedCornerShape(13.dp)).background(if (on) palette.primary else palette.card)
                        .tap(feel = Feel.TICK, role = Role.RadioButton) { onPick(option) }.semantics(mergeDescendants = true) { selected = on }.padding(horizontal = 6.dp),
                    Arrangement.spacedBy(1.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
                ) {
                    Label(option.text, Type.buttonSmall, color = if (on) palette.primaryText else palette.text)
                    if (option.count != null) Label("${option.count}", Type.tag.digits, color = if (on) palette.primaryText else palette.text3)
                }
            }
            repeat(COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}
