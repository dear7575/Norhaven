package com.norhaven.app.ui

import androidx.compose.ui.graphics.vector.ImageVector

/** 选图标时的分组。 */
enum class SignGroup(val label: String) { USUAL("常用"), NET("设备和网络"), TALK("消息和电话"), WORK("工具和文件"), MONEY("钱和购物"), LIFE("生活和出行"), FUN("娱乐和自然") }

/** 可以给模块选的图标；[key] 存到服务器上，不能再改，[words] 是搜索时还能用的说法。 */
class Sign private constructor(val key: String, val label: String, private val words: String, val group: SignGroup, draw: () -> ImageVector) {
    val glyph by lazy(LazyThreadSafetyMode.PUBLICATION, draw)

    /** [paths] 各段用竖线隔开。 */
    constructor(key: String, label: String, words: String, group: SignGroup, paths: String) : this(key, label, words, group, { Glyph.line(*paths.split('|').toTypedArray()) })

    /** 直接用 App 里已有的。 */
    constructor(key: String, label: String, words: String, glyph: ImageVector) : this(key, label, words, SignGroup.USUAL, { glyph })

    fun fits(word: String) = label.contains(word, true) || words.contains(word, true) || key.contains(word, true)

    companion object {
        /** 4.7.0 就有的，旧版服务器只能存这些。 */
        val USUAL = listOf(
            Sign("bell", "铃铛", "通知 提醒", Glyph.Bell), Sign("server", "服务器", "主机 节点 vps", Glyph.Server), Sign("database", "数据库", "备份 存储", Glyph.Database),
            Sign("shield", "盾牌", "安全 防护", Glyph.Shield), Sign("key", "钥匙", "登录 密码 ssh", Glyph.Key), Sign("globe", "地球", "网站 域名 网址", Glyph.Globe),
            Sign("code", "代码", "脚本 程序", Glyph.Code), Sign("box", "盒子", "容器 docker", Glyph.Box), Sign("chart", "图表", "统计 流量 报告", Glyph.Chart),
            Sign("pulse", "波形", "监测 心跳", Glyph.Pulse), Sign("calendar", "日历", "日期 日程", Glyph.Calendar), Sign("phone", "手机", "电话", Glyph.Phone),
            Sign("folder", "文件夹", "文件 目录", Glyph.Folder), Sign("bolt", "闪电", "电 快速 自动", Glyph.Bolt),
        )
        val ALL by lazy { USUAL + MORE_SIGNS }
        private val known by lazy { ALL.associateBy { it.key } }

        fun of(key: String?) = known[key]

        /** 认不出来时用铃铛。 */
        fun of(glyph: ImageVector) = USUAL.firstOrNull { it.glyph === glyph } ?: ALL.firstOrNull { it.glyph === glyph } ?: USUAL.first()

        /** 名称或别的说法里有 [words] 的；几个词用空格隔开，都要有。 */
        fun search(words: String): List<Sign> = words.trim().split(' ').filter { it.isNotEmpty() }.let { parts -> if (parts.isEmpty()) ALL else ALL.filter { one -> parts.all(one::fits) } }
    }
}
