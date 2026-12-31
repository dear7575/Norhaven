"""Norhaven AI 助手能用的操作清单：每个模块能做什么、要填什么，以及哪些必须由用户自己在 App 里做。"""

# 一句话说明会做什么；自我介绍也用它，所以只写用户看得懂的。
CAN = {
    "komari": "看节点的状态、流量和延迟，管理节点和监测", "docker": "查看、启动、停止、重启和更新容器，看日志", "clawemail": "查邮件、写信、回信，管理邮箱和 Duck 地址",
    "mailpit": "查看和清理 Mailpit 里的邮件", "npm": "管理反向代理的站点、端口转发和证书", "sites": "监测网址，看打不开的记录", "renewlet": "记录续费，算每个月的花费",
    "substore": "管理订阅、组合订阅和同步任务", "openlist": "找网盘里的文件，整理和存文件",
}
OWN_CAN = "处理通知，设置提醒、自动处理的规则、每日简报和脚本菜单"

_NODE = "{name 名称, group 分组, remark 备注, public_remark 公开备注, hidden 不公开, price 价格（-1 为免费）, currency, billing_cycle 天数, auto_renewal, tags 用分号隔开, expired_at 时间}"
_TASK = "{name, type: icmp|tcp|http, target 地址, interval 秒, clients:[节点真实编号], default_on 新节点自动加入}"
_PROXY = ("{domain_names:[], forward_scheme: http|https, forward_host, forward_port 数字, certificate_id 证书编号（0 没有，\"new\" 申请新的）, ssl_forced, http2_support, hsts_enabled, "
          "allow_websocket_upgrade, block_exploits, caching_enabled, access_list_id, advanced_config}")
_REDIRECT = "{domain_names:[], forward_scheme: auto|http|https, forward_domain_name, forward_http_code: 301|302|307|308, preserve_path, certificate_id, ssl_forced, block_exploits}"
_STREAM = "{incoming_port, forwarding_host, forwarding_port, tcp_forwarding, udp_forwarding}"
_SUB = "{name, displayName, source: remote|local, url 链接, content 节点内容, ua, tag:[], remark}"
_RENEW = ("{name, price 写成文字, currency, billingCycle: weekly|monthly|quarterly|semi-annual|annual|custom|one-time, customDays, customCycleUnit: day|week|month|year, startDate, nextBillingDate 日期, "
          "autoCalculateNextBillingDate, autoRenew, category, paymentMethod, website, notes, tags:[], status, pinned, reminderDays}")

# 每个模块能用的接口；值是要填的内容和注意的地方。
GUIDE: dict[str, dict[str, str]] = {
    "komari": {
        "GET nodes": "全部节点的资料", "POST nodes": "{name}；接入命令要用户到 App 的节点页里看", "PUT nodes/order": "{ids:[真实编号]}", "PATCH nodes/{name}": _NODE, "DELETE nodes/{name}": "",
        "GET nodes/{name}/traffic": "流量设置", "PUT nodes/{name}/traffic": "{mode, reset_day, interval_days, traffic_limit 字节, traffic_limit_type}", "POST nodes/{name}/traffic/calibrate": "{target_up 字节, target_down 字节}",
        "POST nodes/{name}/traffic/reset": "", "GET tasks": "延迟监测", "POST tasks": _TASK, "PUT tasks/order": "{ids:[]}", "PUT tasks/{id}": _TASK, "DELETE tasks/{id}": "",
        "GET settings": "", "PATCH settings": "只写要改的，名称先用 GET settings 看", "GET notifications": "Komari 自己的通知设置", "PUT notifications/webhook": "{url, method, content_type, body}",
        "POST notifications/test": "", "PUT notifications/offline/{name}": "{enable, grace_period 秒}，name 是节点真实编号", "GET sessions": "登录过的设备", "DELETE sessions": "会退出全部设备", "DELETE sessions/{name}": "",
        "GET logs": "参数 page、q", "GET database": "", "POST database/vacuum": "", "DELETE records": "清掉全部监控记录",
    },
    "docker": {
        "GET containers": "机器和容器", "GET hosts/{name}/containers/{name}": "一个容器的详情", "GET hosts/{name}/containers/{name}/logs": "参数 lines，最多 500",
        "POST hosts/{name}/containers/{name}/start": "", "POST hosts/{name}/containers/{name}/stop": "", "POST hosts/{name}/containers/{name}/restart": "", "POST hosts/{name}/containers/{name}/update": "下载新镜像并换上，失败会换回旧的",
        "POST update-all": "{items:[\"机器编号/容器名\"]}", "POST check": "检查有没有新镜像", "PUT hosts/{name}": "{name}", "DELETE hosts/{name}": "App 里不再管理这台机器", "GET tasks/{name}": "",
    },
    "clawemail": {
        "GET mails": "参数 keyword、mailbox、unread=true、codes=true 只看验证码、limit、offset", "GET mails/{id}": "全文；会标成已读", "GET mails/stats": "", "GET mails/daily": "参数 days", "GET mails/mailbox-summary": "参数 connectionId、mailbox",
        "POST mails/mark-read": "参数 mailbox、keyword、connectionId 限定范围；都不带是全部", "DELETE mails/{id}": "", "DELETE mails": "参数同 mark-read；都不带会清空全部",
        "POST send": "{from 自己的邮箱, to:[], cc:[], bcc:[], subject, body, html: false}", "POST reply": "{mailId, body, toAll: false, html: false}",
        "GET mailboxes": "自己的邮箱", "POST mailboxes": "{connectionId, suffix 前缀}", "DELETE mailboxes/{name}": "", "POST mailboxes/{name}/comm-settings": "{commLevel, extReceiveType, extSendType}",
        "GET connections": "Claw 账号", "POST connections/{name}/refresh": "重新读取这个账号的邮箱", "POST connections/{name}/logout": "", "POST connections/{name}/delete": "",
        "GET listeners": "收信状态", "GET listener-settings": "", "PUT listener-settings": "先 GET，再交全部内容", "POST telegram/send": "{text}", "POST telegram/commands/install": "", "DELETE telegram/commands": "",
        "GET duck/accounts": "", "DELETE duck/accounts/{name}": "", "GET duck/addresses": "参数 keyword、limit、offset", "POST duck/accounts/{name}/addresses": "{note, forwardingMailboxEmail 可以不写}",
        "PATCH duck/addresses/{id}": "{note, forwardingMailboxEmail}", "DELETE duck/addresses/{id}": "",
    },
    "mailpit": {
        "GET home": "统计", "GET messages": "参数 keyword、address、filter=unread|code、start", "GET message/{name}": "全文；会标成已读", "POST messages/read": "{ids:[]}", "POST messages/delete": "{ids:[]}", "POST messages/clear": "{address}，不写是全部",
    },
    "npm": {
        **{f"GET nginx/{kind}": "" for kind in ("proxy-hosts", "redirection-hosts", "dead-hosts", "streams", "certificates", "access-lists")},
        **{f"GET nginx/{kind}/{{id}}": "" for kind in ("proxy-hosts", "redirection-hosts", "dead-hosts", "streams", "certificates", "access-lists")},
        **{f"{method} nginx/{kind}{end}": doc for kind, doc in (("proxy-hosts", _PROXY), ("redirection-hosts", _REDIRECT), ("dead-hosts", "{domain_names:[], certificate_id, ssl_forced}"), ("streams", _STREAM))
           for method, end in (("POST", ""), ("PUT", "/{id}"))},
        **{f"DELETE nginx/{kind}/{{id}}": "" for kind in ("proxy-hosts", "redirection-hosts", "dead-hosts", "streams", "certificates", "access-lists")},
        **{f"POST nginx/{kind}/{{id}}/{action}": "" for kind in ("proxy-hosts", "redirection-hosts", "dead-hosts", "streams") for action in ("enable", "disable")},
        "GET nginx/certificates/dns-providers": "", "POST nginx/certificates": "{provider: \"letsencrypt\", domain_names:[], meta:{dns_challenge: false}}；要用 DNS 验证的请用户在 App 里申请",
        "POST nginx/certificates/test-http": "{domains:[]}，看能不能申请证书", "POST nginx/certificates/{id}/renew": "", "POST nginx/access-lists": "{name, satisfy_any, pass_auth, clients:[{address, directive: allow|deny}]}；账号密码由用户在 App 里填",
        "PUT nginx/access-lists/{id}": "同上，只写要改的", "GET users": "", "GET users/me": "", "GET users/{id}": "", "PUT users/{id}": "{name, nickname, email, roles:[]}", "DELETE users/{id}": "", "PUT users/{id}/permissions": "",
        "GET settings/default-site": "", "PUT settings/default-site": "{value: congratulations|404|444|redirect|html, meta:{redirect, html}}", "GET audit-log": "", "GET logs/sources": "有哪些日志", "GET logs/tail": "参数按 logs/sources 里的写：type、host_type、host_id、channel、level、search、lines",
    },
    "sites": {
        "GET sites": "", "GET sites/{id}": "一个网址的详情和打不开的记录", "GET candidates": "反向代理里还没监测的域名", "POST sites": "{url, name, every: 60|300|1800 秒, keyword 页面要有的字, slow: 2000|5000|10000 毫秒, force: true 表示打不开也添加}",
        "PUT sites/{id}": "只写要改的；enabled: false 是暂停", "DELETE sites/{id}": "", "POST sites/{id}/check": "马上检查一次",
    },
    "renewlet": {
        "GET home": "全部项目、分类和货币", "POST subscriptions": _RENEW, "GET subscriptions/{name}": "", "PATCH subscriptions/{name}": f"只写要改的，再带上读到的 expectedUpdatedAt（就是它的 updatedAt）；{_RENEW}", "DELETE subscriptions/{name}": "",
        "POST subscriptions/{name}/renew": "先读这个项目，再交 {expectedNextBillingDate 原来的下次日期, expectedUpdatedAt, mode: \"continue\", price 文字, currency, nextBillingDate 新的下次日期, autoCalculateNextBillingDate}",
        "GET settings": "", "PUT settings": "先 GET，只写要改的", "GET custom-config": "分类和付款方式", "PUT custom-config": "{categories:[], paymentMethods:[]}，要交这一项的全部内容", "GET notifications/overview": "", "GET notifications/history": "参数 status、limit、offset",
        "POST notifications/test": "", "POST notifications/run": "", "POST public-status-page": "链接到 App 里看", "PATCH public-status-page": "", "DELETE public-status-page": "",
        "POST calendar-feed": "链接到 App 里看", "POST calendar-feed/rotate": "", "DELETE calendar-feed": "",
        "POST subscriptions/{name}/calendar-feed": "链接到 App 里看", "POST subscriptions/{name}/calendar-feed/rotate": "", "DELETE subscriptions/{name}/calendar-feed": "",
    },
    "substore": {
        "GET subs": "单条订阅；链接和节点内容是遮住的", "POST subs": _SUB, "GET sub/{name}": "", "PATCH sub/{name}": f"只写要改的；{_SUB}", "DELETE sub/{name}": "", "POST sort/subs": "{list:[名称]}",
        "GET collections": "组合订阅", "POST collections": "{name, displayName, subscriptions:[订阅名称], subscriptionTags:[], tag:[], remark}", "GET collection/{name}": "", "PATCH collection/{name}": "只写要改的", "DELETE collection/{name}": "", "POST sort/collections": "{list:[名称]}",
        "GET files": "", "POST files": "{name, displayName, source: local|remote, type: file, content, url}", "GET wholeFile/{name}": "文件内容", "PATCH file/{name}": "只写要改的", "DELETE file/{name}": "", "POST sort/files": "{list:[名称]}",
        "GET artifacts": "同步任务", "POST artifacts": "{name 文件名, displayName, type: subscription|collection|file, source 名称, platform, sync}", "GET artifact/{name}": "", "PATCH artifact/{name}": "只写要改的", "DELETE artifact/{name}": "", "POST sort/artifacts": "{list:[名称]}",
        "GET flows": "各订阅的流量", "GET sub/flow/{name}": "", "GET sync/artifacts": "用 do 执行", "GET sync/artifact/{name}": "用 do 执行", "GET utils/env": "", "GET utils/refresh": "用 do 执行，刷新缓存",
        "GET archives": "删掉时留下的归档", "POST archives/{name}/restore": "", "DELETE archives/{name}": "", "GET settings": "", "PATCH settings": "只写要改的", "GET logs": "参数 keyword、limit", "DELETE logs": "",
        "GET tags": "", "POST tags/rename": "{from, to}", "POST tags/delete": "{tags:[]}",
    },
    "openlist": {
        "GET list": "参数 path，从 / 开始", "GET search": "参数 keyword、path", "POST mkdir": "{path}", "POST rename": "{path, name}", "POST move": "{folder, names:[], to}", "POST copy": "{folder, names:[], to}", "POST remove": "{folder, names:[]}",
        "POST save": "把邮件的附件存进来：{mail 邮件编号如 e3, folder, names:[附件的 id]}，附件的 id 先读这封邮件",
    },
}

# 会看到密码、密钥、分享链接，或者要登录、要填密钥的，只能由用户自己在 App 里做。
KEPT: dict[str, set[str]] = {
    "komari": {"GET nodes/{name}/install"},
    "docker": {"POST hosts", "POST hosts/{name}/token"},
    "clawemail": {
        "POST connections/send-code", "POST connections/verify-code", "GET system/network-settings", "PUT system/network-settings", "GET telegram/settings", "PUT telegram/settings",
        "POST duck/accounts", "PATCH duck/accounts/{name}", "GET duck/addresses/{id}/openai-password", "PATCH duck/addresses/{id}/openai-password",
    },
    "mailpit": set(),
    "npm": {"POST nginx/certificates/validate", "POST nginx/certificates/{id}/upload", "POST users", "PUT users/{id}/auth"},
    "sites": set(),
    "renewlet": {
        "GET api-tokens", "POST api-tokens", "DELETE api-tokens/{name}", "GET subscriptions/export", "GET subscriptions/calendar-feeds", "GET public-status-page", "GET calendar-feed", "GET subscriptions/{name}/calendar-feed",
    },
    "substore": {"GET tokens", "POST token", "DELETE token/{name}", "POST preview/sub", "POST preview/collection", "POST preview/file", "POST utils/node-info"},
    "openlist": {"GET link", "GET uploads/{name}"},
}

# 不改变内容、也不会发到外面的，不用确认。
DIRECT = {
    "clawemail": {"POST mails/mark-read", "POST connections/{name}/refresh"}, "mailpit": {"POST messages/read"}, "docker": {"POST check"}, "sites": {"POST sites/{id}/check"},
}

# 不能恢复的，单独列出来让用户自己勾。
RISKY = {
    "komari": {"DELETE records", "POST nodes/{name}/traffic/reset"}, "clawemail": {"POST connections/{name}/delete", "POST connections/{name}/logout"}, "mailpit": {"POST messages/delete", "POST messages/clear"},
    "openlist": {"POST remove"}, "substore": {"POST tags/delete"}, "renewlet": {"POST calendar-feed/rotate", "POST subscriptions/{name}/calendar-feed/rotate"},
}

# Norhaven 自己的功能，写成 app/…；值是名称、说明和类型：看、直接、确认、删除。
APP_GUIDE: dict[str, tuple[str, str, str]] = {
    "GET notices": ("通知", "参数 keyword、unread=true、source 来源编号、limit、offset", "看"),
    "POST notices/read": ("标记已读", "{notice 编号如 t3} 或 {source}，都不写是全部", "直接"),
    "DELETE notices/{name}": ("删除通知", "", "删除"),
    "GET sources": ("通知来源", "各模块和脚本的提醒方式", "看"),
    "PATCH sources/{name}": ("修改提醒方式", "{level: ring 响|silent 不响|list 只进列表, nightMute, enabled}", "确认"),
    "POST sources/{name}/test": ("发送测试通知", "", "确认"),
    "DELETE sources/{name}": ("删除通知来源", "只能删脚本的，原来的 Token 马上失效", "删除"),
    "GET sources/{name}/menu": ("脚本菜单", "打开脚本的菜单，看有哪些按钮", "看"),
    "POST sources/{name}/menu": ("按脚本菜单", "{command: \"/start\", steps:[按钮上的文字，依次按]}；带“确认”和删除类的按钮只能用户自己按", "确认"),
    "GET alerts/{name}": ("节点告警规则", "name 是模块如 m2", "看"),
    "PUT alerts/{name}": ("修改告警规则", "{rules:{offline|traffic|disk|ram|cpu:{on, limit 百分比, seconds}}, recover}，先读再改", "确认"),
    "PUT pause": ("暂停提醒", "{ref 节点编号, minutes：0 马上恢复提醒，-1 到这次异常恢复为止}", "确认"),
    "GET rules": ("自动处理", "规则、最近的运行和夜里不响", "看"),
    "GET rules/choices": ("自动处理能选的内容", "", "看"),
    "POST rules": ("新建规则", "{name, when, also:[], then:[], mode: ask 先问|auto 自动, fail: stop|go, limit 每天几次}。when：{type: node, ref, metric: offline|traffic|disk|ram|cpu, limit, seconds}、{type: container, ref, state: stopped|trouble|update, seconds}、"
                   "{type: site, ref, seconds}、{type: cert|renew, service, id, name, days}、{type: time, at: \"08:00\"}。then：{type: notify, level: ring|silent}、{type: container, ref, action: start|restart|update}、{type: cert, service, id, name}、{type: script, id, name, command, steps:[{text}]}", "确认"),
    "PUT rules/{name}": ("修改规则", "同新建，要交全部内容", "确认"),
    "PATCH rules/{name}": ("打开或停用规则", "{on}", "确认"),
    "DELETE rules/{name}": ("删除规则", "", "删除"),
    "PUT quiet": ("修改夜里不响", "{on, from: \"23:00\", to: \"07:00\"}", "确认"),
    "GET brief": ("每日简报", "", "看"),
    "PUT brief": ("修改每日简报", "{on, at: \"08:00\", skipQuiet 没事就不发}", "确认"),
    "GET saves/{name}": ("自动存附件", "name 是网盘模块", "看"),
    "POST saves/{name}": ("自动存附件", "{mail: Mailpit 模块如 m1, sender 发件地址, folder}", "确认"),
    "DELETE saves/{name}/{id}": ("不再自动存附件", "", "删除"),
    "POST files/{name}": ("存到网盘", "把用户这次发来的文件存进网盘：{file 文件名, folder}，name 是网盘模块", "确认"),
    "PATCH modules/{name}": ("启用或停用模块", "{on}", "确认"),
    "GET actions": ("操作记录", "参数 module；做过的修改", "看"),
}

# 给用户确认时，内容里各项的名称；没有列出的照原样显示。
FIELDS = {
    "name": "名称", "from": "发件人", "to": "收件人", "cc": "抄送", "bcc": "密送", "subject": "主题", "body": "正文", "toAll": "回复全部", "html": "网页格式", "url": "网址", "keyword": "关键字", "every": "多久检查（秒）", "slow": "超过多久算慢（毫秒）",
    "enabled": "启用", "on": "打开", "force": "打不开也添加", "domain_names": "域名", "forward_scheme": "协议", "forward_host": "转发到", "forward_port": "端口", "certificate_id": "证书", "ssl_forced": "强制 HTTPS", "http2_support": "HTTP/2",
    "hsts_enabled": "HSTS", "allow_websocket_upgrade": "WebSocket", "block_exploits": "拦截常见攻击", "caching_enabled": "缓存静态文件", "access_list_id": "访问限制", "advanced_config": "高级配置", "forward_domain_name": "跳转到", "forward_http_code": "状态码",
    "preserve_path": "保留路径", "incoming_port": "对外端口", "forwarding_host": "转发到", "forwarding_port": "目标端口", "tcp_forwarding": "TCP", "udp_forwarding": "UDP", "price": "价格", "currency": "货币", "billingCycle": "付款周期",
    "startDate": "开始时间", "nextBillingDate": "下次续费", "autoCalculateNextBillingDate": "自动推算日期", "autoRenew": "自动续费", "category": "分类", "paymentMethod": "付款方式", "website": "官网", "notes": "备注", "tags": "标签", "tag": "标签",
    "status": "状态", "pinned": "排在最前面", "remark": "备注", "displayName": "显示名称", "source": "来源", "content": "内容", "subscriptions": "订阅", "platform": "客户端", "sync": "定时同步", "type": "类型", "group": "分组", "public_remark": "公开备注",
    "hidden": "不公开", "billing_cycle": "几天付一次", "auto_renewal": "自动续费", "expired_at": "到期", "target": "地址", "interval": "间隔（秒）", "default_on": "新节点自动加入", "enable": "打开", "grace_period": "离线多久（秒）", "ids": "编号",
    "folder": "文件夹", "names": "文件", "path": "位置", "file": "文件", "sender": "发件人", "suffix": "前缀", "note": "备注", "forwardingMailboxEmail": "转发到", "text": "内容", "level": "提醒方式", "nightMute": "夜里不响", "minutes": "分钟", "at": "时间",
    "skipQuiet": "没事就不发", "command": "指令", "steps": "依次按", "rules": "规则", "recover": "恢复时提醒", "when": "条件", "also": "并且", "then": "就", "mode": "执行方式", "fail": "失败时", "limit": "上限", "domains": "域名", "items": "容器",
}
