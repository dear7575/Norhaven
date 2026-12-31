package com.norhaven.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/** 时间线上一项前面的记号；前四种用于正在进行的步骤，后四种用于已经发生的事。 */
enum class Mark(val label: String, val big: Boolean = true) {
    DONE("已完成"), NOW("正在进行"), NEXT("还没开始"), FAILED("没有成功"), PLAIN("", false), BAD("", false), GOOD("", false), OPEN("", false),
}

/** 时间线上的一项；[time] 写在标题前面，可以不写。 */
class Moment(val mark: Mark, val title: String, val note: String = "", val time: String = "")

/** 从上到下的一串经过，左边用线连起来。 */
@Composable
fun Timeline(moments: List<Moment>) = Column(Modifier.fillMaxWidth().padding(14.dp)) {
    moments.forEachIndexed { index, one ->
        val last = index == moments.lastIndex
        Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min).semantics(mergeDescendants = true) { if (one.mark.label.isNotEmpty()) stateDescription = one.mark.label },
            Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.width(20.dp).fillMaxHeight(), Alignment.TopCenter) {
                if (!last) Box(Modifier.padding(top = if (one.mark.big) 24.dp else 17.dp).width(1.5.dp).fillMaxHeight().background(palette.track))
                Box(Modifier.height(if (one.mark.big) 21.dp else 19.dp), Alignment.Center) { MarkDot(one.mark) }
            }
            if (one.time.isNotEmpty()) Label(one.time, Type.facts.digits, Modifier.width(40.dp).padding(top = 1.5.dp), palette.text3)
            Column(Modifier.weight(1f).padding(bottom = if (last) 0.dp else 16.dp), Arrangement.spacedBy(2.dp)) {
                Label(one.title, Type.row, color = if (one.mark == Mark.NEXT) palette.text3 else palette.text, lines = 2)
                if (one.note.isNotEmpty()) Label(one.note, Type.facts.digits, color = if (one.mark == Mark.FAILED) palette.danger else palette.text3, lines = 4)
            }
        }
    }
}

@Composable
private fun MarkDot(mark: Mark) = when (mark) {
    Mark.DONE -> Box(Modifier.size(20.dp).clip(CircleShape).background(palette.good), Alignment.Center) { Glyph(Glyph.Check, 13.dp, tint = Color.White) }
    Mark.FAILED -> Box(Modifier.size(20.dp).clip(CircleShape).background(palette.danger), Alignment.Center) { Glyph(Glyph.Close, 12.dp, tint = Color.White) }
    Mark.NOW -> CircularProgressIndicator(Modifier.size(18.dp), palette.switchOn, 2.dp, palette.track)
    Mark.NEXT -> Box(Modifier.size(18.dp).border(2.dp, palette.track, CircleShape))
    Mark.PLAIN -> Dot(palette.faint, 9.dp)
    Mark.BAD -> Dot(palette.danger, 9.dp)
    Mark.GOOD -> Dot(palette.good, 9.dp)
    Mark.OPEN -> Box(Modifier.size(10.dp).border(2.dp, palette.warning, CircleShape))
}
