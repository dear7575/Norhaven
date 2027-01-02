package com.norhaven.app.data

import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** 通知里的一行；[name] 为空时是一段普通文字。 */
data class Fact(val name: String?, val text: String)

/** 通知里的一段，[title] 是小标题。 */
data class NoticePart(val title: String?, val facts: List<Fact>)

/** 只有文字的通知排好的样子：验证码、开头一句、各段内容，以及末尾的 SIM 卡和设备。 */
data class NoticeText(val code: String?, val lead: String?, val parts: List<NoticePart>, val foot: String?) {
    /** 只有一段普通文字，不用分成几张卡片。 */
    val simple get() = code == null && lead == null && foot == null && parts.size <= 1 && parts.all { part -> part.title == null && part.facts.all { it.name == null } }
}

/** 画树枝和项目的符号，排成一行一项后不再需要。 */
private val BRANCH = Regex("^[├└│┌┬─━┃┗┣╰╭┕┝\\s]+")
private val RULER = Regex("^[-=_*~—─━]{3,}$")
private val PAIR = Regex("^([^:：]{1,20})([:：])(\\s*)(\\S.*)$")
private val BRACKETS = Regex("^【([^】]{1,20})】$")
private val SIM = Regex("^SIM\\s?\\d", RegexOption.IGNORE_CASE)
private val PARTING = Regex("\\s*[·|｜]\\s*")
private val MOMENT = Regex("(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?")
private const val LONG_TEXT = 60
private val NEAR = Duration.ofMinutes(10)

/**
 * 把“名称：内容”、树枝和小标题这些常见写法排成卡片；认不出来的照原文显示。
 * [at] 是收到的时间，末尾重复的时间不再显示。
 */
fun readNotice(title: String, body: String, at: Instant?, zone: ZoneId = ZoneId.systemDefault()): NoticeText {
    val (lines, foot) = splitFoot(body.lines().map { it.trim() }, at, zone)
    val parts = mutableListOf<Pair<String?, MutableList<Fact>>>(null to mutableListOf())
    var gap = false
    lines.forEachIndexed { index, line ->
        val bare = line.replace(BRANCH, "").trim()
        if (bare.isEmpty() || RULER.matches(bare)) {
            gap = true
            return@forEachIndexed
        }
        val heading = if (bare != line) null else headingOf(line, lines.drop(index + 1).firstOrNull { it.isNotBlank() })
        val pair = if (heading == null) pairOf(bare) else null
        val (name, facts) = parts.last()
        when {
            heading != null -> parts += heading to mutableListOf()
            pair != null -> {
                // 开头的说明和空行前的另一组，与这一组分开放。
                val apart = facts.isNotEmpty() && (gap || name == null && facts.all { it.name == null })
                if (apart) parts += null to mutableListOf()
                parts.last().second += pair
            }
            facts.lastOrNull()?.name == null && facts.isNotEmpty() -> facts[facts.lastIndex] = Fact(null, facts.last().text + (if (gap) "\n\n" else "\n") + bare)
            gap && facts.isNotEmpty() -> parts += null to mutableListOf(Fact(null, bare))
            else -> facts += Fact(null, bare)
        }
        gap = false
    }
    val shown = parts.filter { it.first != null || it.second.isNotEmpty() }.map { (name, facts) -> NoticePart(name, facts) }
    val lead = shown.firstOrNull()?.takeIf { shown.size > 1 && it.title == null }?.facts?.singleOrNull()?.takeIf { it.name == null && it.text.length <= LONG_TEXT && '\n' !in it.text }?.text
    return NoticeText(findCode("$title\n$body"), lead, if (lead == null) shown else shown.drop(1), foot)
}

/** 后面跟着内容的短句，写成“备份信息：”“【备份信息】”“💾 备份信息”，或者下面画着树枝。 */
private fun headingOf(line: String, next: String?): String? {
    if (next == null || line.length > 24) return null
    BRACKETS.find(line)?.let { return it.groupValues[1] }
    if (pairOf(line) != null) return null
    val branches = next.first() in "├└│┌┬"
    return when {
        line.last() in ":：" -> line.dropLast(1).trim().ifEmpty { null }
        branches || splitMark(line).let { (mark, words) -> mark.isNotEmpty() && words.isNotEmpty() } && pairOf(next) != null -> line
        else -> null
    }
}

/** 拆开“名称：内容”。时间、地址和整句话里的冒号不算。 */
private fun pairOf(line: String): Fact? {
    val (name, colon, space, text) = PAIR.find(line)?.destructured ?: return null
    val label = splitMark(name.trim().removePrefix("•").removePrefix("-").trim()).second.ifEmpty { return null }
    if (label.none { it.isLetter() } || label.any { it in "，。,.!！?？；;【】「」/\\" } || label.length == 1 && label[0].code < 128) return null
    if (text.startsWith("//") || text.length > LONG_TEXT || text.any { it in "。！？；" }) return null
    // “今天 13:41 重启”“aa:bb:cc”里的冒号不是分隔。
    if (colon == ":" && space.isEmpty() && (label.last().isDigit() && text[0].isDigit() || line.all { it in "0123456789abcdefABCDEF:." })) return null
    return Fact(label, text)
}

/** 分出末尾的 SIM 卡、设备名和时间；和收到的时间差不多的时间去掉。 */
private fun splitFoot(lines: List<String>, at: Instant?, zone: ZoneId): Pair<List<String>, String?> {
    val last = lines.indexOfLast { it.isNotEmpty() }
    if (last <= 0) return lines to null
    val sim = lines.indexOfLast(SIM::containsMatchIn)
    val from = when {
        sim > 0 && last - sim <= 3 && lines.subList(sim, last + 1).all { it.length <= LONG_TEXT } -> sim
        MOMENT.matches(lines[last]) -> last
        MOMENT.containsMatchIn(lines[last]) && lines[last].split(PARTING).size > 1 && pairOf(lines[last]) == null -> last
        else -> return lines to null
    }
    val rest = lines.take(from)
    if (rest.all { it.isEmpty() }) return lines to null
    val known = rest.flatMap { MOMENT.findAll(it).mapNotNull { found -> momentOf(found, zone) } } + listOfNotNull(at)
    val kept = lines.subList(from, last + 1).flatMap { it.split(PARTING) }.map { it.trim() }.filter { it.isNotEmpty() }.filterNot { one ->
        MOMENT.matchEntire(one)?.let { momentOf(it, zone) }?.let { time -> known.any { Duration.between(it, time).abs() <= NEAR } } == true
    }
    return rest to kept.joinToString(" · ").ifEmpty { null }
}

private fun momentOf(found: MatchResult, zone: ZoneId): Instant? = runCatching {
    val (year, month, day, hour, minute) = found.groupValues.drop(1).map { it.toIntOrNull() ?: 0 }
    LocalDateTime.of(year, month, day, hour, minute, found.groupValues[6].toIntOrNull() ?: 0).atZone(zone).toInstant()
}.getOrNull()

/** 只含字母、数字和符号的长内容，以及电话号码，值得单独复制。 */
fun copyable(text: String) = !MOMENT.matches(text) && !DAY.matches(text) && (TOKEN.matches(text) || Regex("\\+?\\d[\\d -]{6,}").matches(text))

private val DAY = Regex("\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}")
private val TOKEN = Regex("[\\x21-\\x7E]{10,}")

/** 这些名称去掉以后，内容自己也看得懂。 */
private val PLAIN_NAME = Regex("(名|名称|姓名|类型|状态|结果|原因|内容|说明|详情)$")

/** 列表里的一行重点：验证码，或者去掉时间和长编号以后的各项内容。 */
val NoticeText.brief: String
    get() {
        if (code != null) return "验证码 $code"
        val facts = listOfNotNull(lead?.let { Fact(null, it) }) + parts.flatMap { it.facts }
        val shown = facts.mapNotNull { (name, text) ->
            val words = splitMark(text).second.ifEmpty { text }
            when {
                name == null -> words.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("，")
                MOMENT.matches(text) || text.length >= 16 && TOKEN.matches(text) -> null
                PLAIN_NAME.containsMatchIn(name) -> words
                else -> "$name $words"
            }
        }
        return shown.ifEmpty { facts.map { it.text } }.joinToString(" · ")
    }

/** 标题去掉开头的表情，左边已经有图标；表示出错和注意的留着。 */
fun headline(title: String): String {
    val (mark, words) = splitMark(title)
    return if (words.isEmpty() || toneOf(mark) in listOf(Tone.BAD, Tone.WARN)) title else words
}

/** 提示后面跟着验证码的词，与服务器上识别邮件用的相同。 */
private val KEYWORD = Regex(
    "验证码|校验码|动态码|确认码|认证码|激活码|安全码|动态密码|一次性密码|驗證碼|確認碼|認證碼|認証コード|確認コード|인증\\s?코드|인증번호" +
        "|(?<![A-Za-z0-9_])(?:one[- ]time (?:pass)?(?:code|word)|passcode|OTP|code)(?![A-Za-z0-9_])",
    RegexOption.IGNORE_CASE,
)
private val OTHER_CODE = Regex(
    "(?<![A-Za-z0-9_])(?:zip|postal|post|area|country|promo|discount|coupon|gift|voucher|referral|invite|status|error|source|exit|qr|bar|product|order)[ -]?$", RegexOption.IGNORE_CASE,
)
private val CANDIDATE = Regex(
    "(?<![A-Za-z0-9_.@#/:¥$€£+-])(?:[0-9]{4}[ -][0-9]{4}|[0-9]{4,8}|[0-9]{3}[ -][0-9]{3}|[0-9](?: [0-9]){3,7}|[A-Z]-[0-9]{5,8}" +
        "|(?=[A-Z0-9]*[0-9])(?=[A-Z0-9]*[A-Z])[A-Z0-9]{5,8}|[A-Z0-9]{3,4}-[A-Z0-9]{3,4})" +
        "(?![A-Za-z0-9_@/:%]|[.,-][0-9]|\\s?(?:元|年|月|日|号|分钟|小时|px|USD|CNY))",
)
private val YEAR = Regex("(?:19|20)[0-9]{2}")

/** 从短信里找出验证码；没有明确的提示词就不算，免得把订单号当成验证码。 */
fun findCode(text: String): String? {
    val content = text.replace(Regex("[\\s\\u200b\\u200c\\u200d\\ufeff]+"), " ")
    val found = CANDIDATE.findAll(content).mapNotNull { match ->
        val digits = match.value.replace(Regex("[ -]"), "")
        (if (digits.all(Char::isDigit)) digits else match.value).takeIf { it.any(Char::isDigit) }?.let { it to match.range }
    }.toList()
    if (found.isEmpty()) return null
    return KEYWORD.findAll(content).filterNot { it.value.equals("code", ignoreCase = true) && OTHER_CODE.containsMatchIn(content.substring(maxOf(0, it.range.first - 12), it.range.first)) }.flatMap { word ->
        found.mapNotNull { (code, range) ->
            val after = range.first - word.range.last - 1
            val before = word.range.first - range.last - 1
            // 验证码多半写在提示词后面，写在前面的要更近才算。
            val distance = if (after in 0..90) after else if (before in 0..40) before * 2 + 20 else return@mapNotNull null
            if (YEAR.matches(code) && distance > 4) null else code to distance
        }
    }.minByOrNull { it.second }?.first
}

/** 短信里的网址；没写 https 的要带着路径才算，免得把文件名当成网址。 */
private val ADDRESS = Regex("https?://[\\x21-\\x7E&&[^\"'<>`]]+|(?<![A-Za-z0-9_@./-])(?:[A-Za-z0-9-]+\\.)+[A-Za-z]{2,}/[\\x21-\\x7E&&[^\"'<>`]]*")

/** 把文字拆成普通文字和网址，网址带上能打开的完整地址。 */
fun splitLinks(text: String): List<Pair<String, String?>> = buildList {
    var at = 0
    for (match in ADDRESS.findAll(text)) {
        val shown = match.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']')
        if (match.range.first > at) add(text.substring(at, match.range.first) to null)
        add(shown to if ("://" in shown) shown else "https://$shown")
        at = match.range.first + shown.length
    }
    if (at < text.length) add(text.substring(at) to null)
}
