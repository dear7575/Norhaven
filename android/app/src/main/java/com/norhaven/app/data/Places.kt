package com.norhaven.app.data

import kotlin.math.abs
import kotlin.math.roundToInt

/** 地图上的一个地方。 */
data class Place(val name: String, val lat: Double, val lon: Double)

/**
 * 地图用的地点和陆地形状，都写在 App 里，不连地图服务。
 *
 * 陆地是手工概括的：每 5 度纬度一行，写着哪些经度是陆地，只够画点阵。
 */
object Places {
    /** 国家或地区代码、名称、机房常在的位置。 */
    private val countries: Map<String, Place> by lazy {
        COUNTRIES.split('|').associate { row -> row.split(' ').let { it[0] to Place(it[1], it[2].toDouble(), it[3].toDouble()) } }
    }

    private class City(val country: String, val place: Place, words: List<String>) {
        /** 短的缩写容易碰巧出现在别的词里，所以要求前后都不是字母。 */
        private val pattern = Regex("(?<![a-z])(" + words.joinToString("|") { Regex.escape(it) } + ")(?![a-z])")

        fun named(text: String) = place.name in text || pattern.containsMatchIn(text)
    }

    private val cities: List<City> by lazy {
        CITIES.split('|').map { row -> row.split(' ', limit = 5).let { City(it[0], Place(it[1], it[2].toDouble(), it[3].toDouble()), it[4].split(',')) } }
    }

    fun country(region: String): Place? = countries[region.uppercase()]

    /** 节点在哪：名称里写了城市就用城市，否则用 Komari 给的国家或地区；认不出时为空。 */
    fun of(node: Node): Place? {
        val region = node.region.uppercase().let { if (it == "UK") "GB" else it }
        val name = node.name.lowercase()
        return cities.firstOrNull { it.country == region && it.named(name) }?.place ?: countries[region]
    }

    /** “我在哪”可以选的：国内的城市在前，然后是各个国家和地区。 */
    val homes: List<Place> by lazy { (cities.filter { it.country == "CN" }.map { it.place } + countries.filterKeys { it !in setOf("CN", "UK", "EU") }.values).distinctBy { it.name } }

    fun home(name: String?): Place = homes.firstOrNull { it.name == name } ?: homes.first { it.name == DEFAULT_HOME }

    // ---------- 画图 ----------

    /** 太平洋放在中间：最左边是西经 25 度，往东一圈。 */
    fun x(lon: Double): Float = (((lon + 25 + 360) % 360) / 360).toFloat()

    /** 占宽度的比例，北纬 78 度为 0。 */
    fun y(lat: Double): Float = ((TOP - lat) / 360 * STRETCH).toFloat()

    /** 图的高度是宽度的几倍。 */
    const val HEIGHT = 0.417f

    /** 相邻两个点隔几度。 */
    const val STEP = 4

    /** 全部陆地点的位置，都是占宽度的比例。 */
    val dots: List<Pair<Float, Float>> by lazy {
        val rows = LAND.mapValues { (_, row) -> row.split(' ').map { span -> span.split('~').let { it[0].toInt() to it[1].toInt() } } }
        buildList {
            for (lat in TOP.toInt() downTo -56 step STEP) {
                val row = rows[(lat / 5.0).roundToInt() * 5].orEmpty()
                for (lon in -180 until 180 step STEP) if (row.any { (from, to) -> lon >= from - EDGE && lon <= to + EDGE }) add(x(lon.toDouble()) to y(lat.toDouble()))
            }
        }
    }

    /** 两个地方近到画在一起。 */
    fun near(a: Place, b: Place) = abs(a.lat - b.lat) < 1.5 && abs(a.lon - b.lon) < 1.5

    const val DEFAULT_HOME = "上海"
    private const val TOP = 78.0
    private const val STRETCH = 1.12
    private const val EDGE = 1.6

    private const val COUNTRIES =
        "CN 中国 34 109|HK 香港 22.3 114.2|MO 澳门 22.2 113.5|TW 台湾 25 121.5|JP 日本 35.7 139.7|KR 韩国 37.5 127|KP 朝鲜 39 125.8|SG 新加坡 1.3 103.8|MY 马来西亚 3.1 101.7|TH 泰国 13.8 100.5|" +
        "VN 越南 16 107.5|PH 菲律宾 14.6 121|ID 印度尼西亚 -6.2 106.8|IN 印度 21 78|PK 巴基斯坦 30 70|BD 孟加拉国 23.8 90.4|LK 斯里兰卡 7 80.5|NP 尼泊尔 27.7 85.3|MM 缅甸 19.7 96.1|KH 柬埔寨 11.6 104.9|" +
        "LA 老挝 18 102.6|BN 文莱 4.9 114.9|MN 蒙古 47.9 106.9|KZ 哈萨克斯坦 48 68|UZ 乌兹别克斯坦 41.3 69.2|KG 吉尔吉斯斯坦 42.9 74.6|TJ 塔吉克斯坦 38.6 68.8|TM 土库曼斯坦 38 58.4|AE 阿联酋 25.2 55.3|" +
        "SA 沙特阿拉伯 24.7 46.7|QA 卡塔尔 25.3 51.5|BH 巴林 26.2 50.6|KW 科威特 29.4 48|OM 阿曼 23.6 58.4|IR 伊朗 35.7 51.4|IQ 伊拉克 33.3 44.4|IL 以色列 32.1 34.8|TR 土耳其 41 29|JO 约旦 32 35.9|" +
        "LB 黎巴嫩 33.9 35.5|GE 格鲁吉亚 41.7 44.8|AM 亚美尼亚 40.2 44.5|AZ 阿塞拜疆 40.4 49.9|CY 塞浦路斯 35.2 33.4|MV 马尔代夫 4.2 73.5|BT 不丹 27.5 89.6|AF 阿富汗 34.5 69.2|SY 叙利亚 33.5 36.3|YE 也门 15.4 44.2|" +
        "PS 巴勒斯坦 31.9 35.2|TL 东帝汶 -8.6 125.6|DE 德国 50.1 8.7|FR 法国 48.9 2.3|GB 英国 51.5 -0.1|UK 英国 51.5 -0.1|NL 荷兰 52.4 4.9|RU 俄罗斯 55.8 37.6|SE 瑞典 59.3 18.1|NO 挪威 59.9 10.8|" +
        "FI 芬兰 60.2 24.9|DK 丹麦 55.7 12.6|IS 冰岛 64.1 -21.9|IE 爱尔兰 53.3 -6.3|BE 比利时 50.8 4.4|LU 卢森堡 49.6 6.1|CH 瑞士 47.4 8.5|AT 奥地利 48.2 16.4|IT 意大利 45.5 9.2|ES 西班牙 40.4 -3.7|" +
        "PT 葡萄牙 38.7 -9.1|PL 波兰 52.2 21|CZ 捷克 50.1 14.4|SK 斯洛伐克 48.1 17.1|HU 匈牙利 47.5 19|RO 罗马尼亚 44.4 26.1|BG 保加利亚 42.7 23.3|GR 希腊 38 23.7|HR 克罗地亚 45.8 16|SI 斯洛文尼亚 46.1 14.5|" +
        "RS 塞尔维亚 44.8 20.5|BA 波黑 43.9 18.4|MK 北马其顿 42 21.4|AL 阿尔巴尼亚 41.3 19.8|ME 黑山 42.4 19.3|MD 摩尔多瓦 47 28.8|UA 乌克兰 50.5 30.5|BY 白俄罗斯 53.9 27.6|LT 立陶宛 54.7 25.3|LV 拉脱维亚 56.9 24.1|" +
        "EE 爱沙尼亚 59.4 24.8|MT 马耳他 35.9 14.5|MC 摩纳哥 43.7 7.4|LI 列支敦士登 47.1 9.5|AD 安道尔 42.5 1.5|SM 圣马力诺 43.9 12.5|VA 梵蒂冈 41.9 12.5|XK 科索沃 42.7 21.2|EU 欧洲 50 9|US 美国 39 -98|" +
        "CA 加拿大 45.4 -75.7|MX 墨西哥 19.4 -99.1|BR 巴西 -23.6 -46.6|AR 阿根廷 -34.6 -58.4|CL 智利 -33.4 -70.7|CO 哥伦比亚 4.7 -74.1|PE 秘鲁 -12 -77|VE 委内瑞拉 10.5 -66.9|EC 厄瓜多尔 -0.2 -78.5|" +
        "BO 玻利维亚 -16.5 -68.1|PY 巴拉圭 -25.3 -57.6|UY 乌拉圭 -34.9 -56.2|CR 哥斯达黎加 9.9 -84.1|PA 巴拿马 9 -79.5|GT 危地马拉 14.6 -90.5|HN 洪都拉斯 14.1 -87.2|SV 萨尔瓦多 13.7 -89.2|NI 尼加拉瓜 12.1 -86.3|" +
        "CU 古巴 23.1 -82.4|DO 多米尼加 18.5 -69.9|PR 波多黎各 18.5 -66.1|JM 牙买加 18 -76.8|TT 特立尼达和多巴哥 10.7 -61.5|BS 巴哈马 25 -77.4|BZ 伯利兹 17.3 -88.8|GL 格陵兰 64.2 -51.7|AU 澳大利亚 -33.9 151.2|" +
        "NZ 新西兰 -36.9 174.8|FJ 斐济 -18.1 178.4|PG 巴布亚新几内亚 -9.4 147.2|GU 关岛 13.4 144.8|NC 新喀里多尼亚 -22.3 166.4|PF 法属波利尼西亚 -17.5 -149.6|WS 萨摩亚 -13.8 -171.8|TO 汤加 -21.1 -175.2|" +
        "VU 瓦努阿图 -17.7 168.3|ZA 南非 -26.2 28|EG 埃及 30 31.2|NG 尼日利亚 6.5 3.4|KE 肯尼亚 -1.3 36.8|MA 摩洛哥 33.6 -7.6|DZ 阿尔及利亚 36.8 3.1|TN 突尼斯 36.8 10.2|GH 加纳 5.6 -0.2|ET 埃塞俄比亚 9 38.7|" +
        "TZ 坦桑尼亚 -6.8 39.3|UG 乌干达 0.3 32.6|SN 塞内加尔 14.7 -17.4|CI 科特迪瓦 5.3 -4|CM 喀麦隆 3.9 11.5|AO 安哥拉 -8.8 13.2|MZ 莫桑比克 -26 32.6|ZW 津巴布韦 -17.8 31|ZM 赞比亚 -15.4 28.3|MU 毛里求斯 -20.2 57.5|" +
        "RW 卢旺达 -1.9 30.1|LY 利比亚 32.9 13.2|SD 苏丹 15.5 32.6|NA 纳米比亚 -22.6 17.1|BW 博茨瓦纳 -24.7 25.9|MG 马达加斯加 -18.9 47.5|RE 留尼汪 -20.9 55.5|SC 塞舌尔 -4.6 55.5"

    /** 国家、城市、纬度、经度，以及节点名称里常见的写法。 */
    private const val CITIES =
        "CN 北京 39.9 116.4 beijing,bj|CN 上海 31.2 121.5 shanghai,sh|CN 广州 23.1 113.3 guangzhou,gz|CN 深圳 22.5 114.1 shenzhen,sz|CN 成都 30.6 104.1 chengdu|CN 重庆 29.6 106.5 chongqing|" +
        "CN 武汉 30.6 114.3 wuhan|CN 杭州 30.3 120.2 hangzhou|CN 南京 32.1 118.8 nanjing|CN 西安 34.3 108.9 xian|CN 沈阳 41.8 123.4 shenyang|CN 济南 36.7 117 jinan|CN 郑州 34.7 113.6 zhengzhou|" +
        "CN 福州 26.1 119.3 fuzhou|CN 昆明 25 102.7 kunming|CN 乌鲁木齐 43.8 87.6 urumqi|JP 东京 35.7 139.7 tokyo,tyo,nrt,hnd|JP 大阪 34.7 135.5 osaka,osa,kix|KR 首尔 37.5 127 seoul,icn,sel|" +
        "KR 春川 37.9 127.7 chuncheon|IN 孟买 19.1 72.9 mumbai,bom|IN 德里 28.6 77.2 delhi,del|IN 班加罗尔 13 77.6 bangalore,blr|IN 海得拉巴 17.4 78.5 hyderabad|" +
        "US 洛杉矶 34 -118.2 los angeles,la,lax|US 圣何塞 37.3 -121.9 san jose,sjc|US 旧金山 37.8 -122.4 san francisco,sfo|US 弗里蒙特 37.5 -122 fremont|US 西雅图 47.6 -122.3 seattle,sea|" +
        "US 波特兰 45.5 -122.7 portland,pdx|US 拉斯维加斯 36.2 -115.1 las vegas,las|US 凤凰城 33.4 -112.1 phoenix,phx|US 盐湖城 40.8 -111.9 salt lake,slc|US 丹佛 39.7 -105 denver,den|" +
        "US 达拉斯 32.8 -96.8 dallas,dfw,dal|US 休斯敦 29.8 -95.4 houston,hou|US 堪萨斯城 39.1 -94.6 kansas city|US 芝加哥 41.9 -87.6 chicago,chi,ord|US 亚特兰大 33.7 -84.4 atlanta,atl|" +
        "US 迈阿密 25.8 -80.2 miami,mia|US 阿什本 39 -77.5 ashburn,iad|US 弗吉尼亚 39 -77.5 virginia|US 纽约 40.7 -74 new york,nyc,ny|US 新泽西 40.7 -74.2 new jersey,ewr,nj|" +
        "US 水牛城 42.9 -78.9 buffalo|US 波士顿 42.4 -71.1 boston,bos|US 檀香山 21.3 -157.9 honolulu,hnl|CA 多伦多 43.7 -79.4 toronto,yyz|CA 温哥华 49.3 -123.1 vancouver,yvr|" +
        "CA 蒙特利尔 45.5 -73.6 montreal,yul,bhs|DE 法兰克福 50.1 8.7 frankfurt,fra|DE 纽伦堡 49.5 11.1 nuremberg,nbg|DE 法尔肯施泰因 50.5 12.4 falkenstein,fsn|DE 柏林 52.5 13.4 berlin,ber|" +
        "DE 慕尼黑 48.1 11.6 munich,muc|DE 杜塞尔多夫 51.2 6.8 dusseldorf,dus|FR 巴黎 48.9 2.3 paris,par,cdg|FR 马赛 43.3 5.4 marseille|FR 格拉沃利讷 51 2.1 gravelines,gra|" +
        "FR 斯特拉斯堡 48.6 7.8 strasbourg,sbg|GB 伦敦 51.5 -0.1 london,lon,lhr|GB 曼彻斯特 53.5 -2.2 manchester|ES 马德里 40.4 -3.7 madrid,mad|IT 米兰 45.5 9.2 milan,mil|" +
        "FI 赫尔辛基 60.2 24.9 helsinki,hel|RU 莫斯科 55.8 37.6 moscow,msk|RU 圣彼得堡 59.9 30.3 petersburg,spb|RU 新西伯利亚 55 82.9 novosibirsk|RU 伯力 48.5 135.1 khabarovsk|" +
        "RU 海参崴 43.1 131.9 vladivostok|AU 悉尼 -33.9 151.2 sydney,syd|AU 墨尔本 -37.8 145 melbourne,mel|AU 珀斯 -32 115.9 perth,per|BR 圣保罗 -23.6 -46.6 sao paulo,gru|" +
        "ZA 约翰内斯堡 -26.2 28 johannesburg,jnb|ZA 开普敦 -33.9 18.4 cape town,cpt"

    private val LAND = mapOf(
        80 to "-95~-70 -60~-25 50~60 95~105",
        75 to "-125~-110 -100~-80 -58~-20 55~60 90~112 140~148",
        70 to "-165~-141 -128~-68 -54~-24 18~30 52~60 68~180",
        65 to "-168~-88 -75~-64 -52~-40 -23~-14 12~30 32~180",
        60 to "-165~-95 -78~-65 -46~-43 6~12 13~18 22~163",
        55 to "-162~-158 -130~-82 -78~-60 -8~-2 9~14 21~137 156~162",
        50 to "-127~-57 -5~1 2~143 156~158",
        45 to "-124~-64 -1~13 15~29 33~38 42~50 54~142",
        40 to "-124~-74 -9~0 15~18 20~26 27~49 53~124 126~128 140~141",
        35 to "-120~-76 -6~10 33~119 127~129 133~140",
        30 to "-115~-81 -9~32 35~48 50~121 130~131",
        25 to "-112~-98 -81~-80 -15~35 37~50 52~57 61~119 121~121",
        20 to "-105~-97 -90~-87 -78~-75 -72~-69 -16~37 40~57 73~86 93~106 109~110",
        15 to "-95~-84 -17~39 43~51 74~80 95~98 99~109 120~122",
        10 to "-85~-83 -75~-62 -14~50 76~79 99~99 104~107 123~125",
        5 to "-77~-52 -9~48 80~81 101~103 115~118",
        0 to "-80~-50 9~43 99~104 109~117 120~122 131~135",
        -5 to "-81~-36 12~39 103~106 119~121 133~146",
        -10 to "-78~-36 13~40 107~116 141~149",
        -15 to "-76~-39 12~40 47~50 125~136 142~145",
        -20 to "-70~-40 13~35 44~48 119~148",
        -25 to "-70~-48 15~33 44~47 114~152",
        -30 to "-71~-50 17~31 115~153",
        -35 to "-72~-54 18~25 116~118 136~150 173~174",
        -40 to "-73~-63 145~147 173~177",
        -45 to "-74~-67 168~171",
        -50 to "-75~-69",
        -55 to "-71~-67",
    )
}
