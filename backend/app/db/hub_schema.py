"""模块、通知和检查用到的表。"""

from sqlalchemy import text
from sqlalchemy.engine import Connection


TABLES = (
    """
    CREATE TABLE IF NOT EXISTS hub_services (
      id TEXT PRIMARY KEY,
      kind TEXT NOT NULL,
      name TEXT NOT NULL,
      base_url TEXT NOT NULL,
      secret TEXT NOT NULL DEFAULT '',
      created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS notice_sources (
      id TEXT PRIMARY KEY,
      kind TEXT NOT NULL,
      name TEXT NOT NULL,
      level TEXT NOT NULL DEFAULT 'ring',
      forward_telegram INTEGER NOT NULL DEFAULT 0,
      night_mute INTEGER NOT NULL DEFAULT 0,
      token TEXT NOT NULL DEFAULT '',
      token_digest TEXT UNIQUE,
      last_at TEXT,
      created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS source_pictures (
      source_id TEXT PRIMARY KEY,
      digest TEXT NOT NULL,
      data TEXT NOT NULL
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS notices (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      source_id TEXT NOT NULL,
      source_name TEXT NOT NULL,
      title TEXT NOT NULL,
      body TEXT NOT NULL DEFAULT '',
      alert INTEGER NOT NULL DEFAULT 0,
      silent INTEGER NOT NULL DEFAULT 0,
      read_at TEXT,
      created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS hub_actions (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      service_id TEXT NOT NULL,
      action TEXT NOT NULL,
      target TEXT NOT NULL DEFAULT '',
      error TEXT NOT NULL DEFAULT '',
      created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS hub_alerts (
      service_id TEXT NOT NULL,
      key TEXT NOT NULL,
      created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
      PRIMARY KEY (service_id, key)
    )
    """,
    # 检查到哪里了：地址、见过的节点和是否连不上，重启后接着判断。
    """
    CREATE TABLE IF NOT EXISTS hub_watch (
      service_id TEXT PRIMARY KEY,
      url TEXT NOT NULL,
      nodes TEXT NOT NULL DEFAULT '',
      down INTEGER NOT NULL DEFAULT 0
    )
    """,
    # node_id 为空的是整个模块的规则，其他的是单个节点改过的部分；paused 为 -1 表示到恢复前都不提醒。
    """
    CREATE TABLE IF NOT EXISTS alert_rules (
      service_id TEXT NOT NULL,
      node_id TEXT NOT NULL DEFAULT '',
      body TEXT NOT NULL DEFAULT '{}',
      paused INTEGER NOT NULL DEFAULT 0,
      PRIMARY KEY (service_id, node_id)
    )
    """,
    # 时间都是秒数；told 表示已经提醒过。
    """
    CREATE TABLE IF NOT EXISTS alert_states (
      service_id TEXT NOT NULL,
      node_id TEXT NOT NULL,
      metric TEXT NOT NULL,
      name TEXT NOT NULL,
      since INTEGER NOT NULL,
      last INTEGER NOT NULL,
      firing INTEGER NOT NULL DEFAULT 0,
      told INTEGER NOT NULL DEFAULT 0,
      value REAL,
      PRIMARY KEY (service_id, node_id, metric)
    )
    """,
    # node 为空表示用户说过不关联，不再推荐。
    """
    CREATE TABLE IF NOT EXISTS hub_links (
      object TEXT PRIMARY KEY,
      node TEXT NOT NULL
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS watchers (
      id TEXT PRIMARY KEY,
      name TEXT NOT NULL,
      token_digest TEXT NOT NULL UNIQUE,
      last_at INTEGER NOT NULL DEFAULT 0,
      quiet INTEGER NOT NULL DEFAULT 0,
      testing INTEGER NOT NULL DEFAULT 0,
      created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS sites (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      service_id TEXT NOT NULL,
      name TEXT NOT NULL,
      url TEXT NOT NULL,
      every INTEGER NOT NULL DEFAULT 60,
      keyword TEXT NOT NULL DEFAULT '',
      slow_ms INTEGER NOT NULL DEFAULT 5000,
      enabled INTEGER NOT NULL DEFAULT 1,
      state TEXT NOT NULL DEFAULT '',
      since INTEGER NOT NULL DEFAULT 0,
      last_at INTEGER NOT NULL DEFAULT 0,
      last_ms INTEGER,
      error TEXT NOT NULL DEFAULT '',
      cert_until INTEGER
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS site_hours (
      site_id INTEGER NOT NULL,
      hour INTEGER NOT NULL,
      good INTEGER NOT NULL DEFAULT 0,
      bad INTEGER NOT NULL DEFAULT 0,
      ms INTEGER NOT NULL DEFAULT 0,
      PRIMARY KEY (site_id, hour)
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS site_breaks (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      site_id INTEGER NOT NULL,
      started INTEGER NOT NULL,
      ended INTEGER,
      error TEXT NOT NULL DEFAULT ''
    )
    """,
    # next_digest 是重新生成的 Token，第一次使用后替换原来的；removed 是移除的时间，用来告诉小程序可以卸载。
    """
    CREATE TABLE IF NOT EXISTS docker_hosts (
      id TEXT PRIMARY KEY,
      service_id TEXT NOT NULL,
      name TEXT NOT NULL,
      token_digest TEXT NOT NULL UNIQUE,
      next_digest TEXT UNIQUE,
      allow TEXT NOT NULL DEFAULT '',
      version TEXT NOT NULL DEFAULT '',
      last_at INTEGER NOT NULL DEFAULT 0,
      reported INTEGER NOT NULL DEFAULT 0,
      down INTEGER NOT NULL DEFAULT 0,
      removed INTEGER NOT NULL DEFAULT 0,
      created_at INTEGER NOT NULL DEFAULT 0
    )
    """,
    # body 是最近一次上报的内容；restarts 和 restarts_at 用来数一段时间里重启了几次。
    """
    CREATE TABLE IF NOT EXISTS docker_containers (
      host_id TEXT NOT NULL,
      name TEXT NOT NULL,
      body TEXT NOT NULL,
      trouble TEXT NOT NULL DEFAULT '',
      note TEXT NOT NULL DEFAULT '',
      since INTEGER NOT NULL DEFAULT 0,
      told INTEGER NOT NULL DEFAULT 0,
      restarts INTEGER NOT NULL DEFAULT 0,
      restarts_at INTEGER NOT NULL DEFAULT 0,
      PRIMARY KEY (host_id, name)
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS docker_hours (
      host_id TEXT NOT NULL,
      name TEXT NOT NULL,
      hour INTEGER NOT NULL,
      memory INTEGER NOT NULL DEFAULT 0,
      PRIMARY KEY (host_id, name, hour)
    )
    """,
    # state 依次为 waiting（等前一个做完）、queued、running、done 或 failed；expired 表示是等不到结果才算失败的。
    """
    CREATE TABLE IF NOT EXISTS docker_tasks (
      id TEXT PRIMARY KEY,
      service_id TEXT NOT NULL,
      host_id TEXT NOT NULL,
      container TEXT NOT NULL DEFAULT '',
      action TEXT NOT NULL,
      state TEXT NOT NULL,
      steps TEXT NOT NULL DEFAULT '[]',
      error TEXT NOT NULL DEFAULT '',
      note TEXT NOT NULL DEFAULT '',
      expired INTEGER NOT NULL DEFAULT 0,
      batch TEXT NOT NULL DEFAULT '',
      old_version TEXT NOT NULL DEFAULT '',
      new_version TEXT NOT NULL DEFAULT '',
      created_at INTEGER NOT NULL,
      updated_at INTEGER NOT NULL
    )
    """,
    # 一台服务器离线和它影响到的内容；ended 是恢复在线的时间，closed 表示已经处理完。
    """
    CREATE TABLE IF NOT EXISTS incidents (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      service_id TEXT NOT NULL,
      node_id TEXT NOT NULL,
      name TEXT NOT NULL,
      started INTEGER NOT NULL,
      told INTEGER NOT NULL,
      ended INTEGER,
      closed INTEGER NOT NULL DEFAULT 0
    )
    """,
    # state 为 waiting（先等等看是不是服务器离线）、joined（并进了一条）、sent（单独提醒过）或 over（恢复了）。
    """
    CREATE TABLE IF NOT EXISTS incident_items (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      incident_id INTEGER,
      node TEXT NOT NULL,
      kind TEXT NOT NULL,
      object TEXT NOT NULL,
      name TEXT NOT NULL,
      title TEXT NOT NULL,
      note TEXT NOT NULL DEFAULT '',
      about TEXT,
      state TEXT NOT NULL,
      started INTEGER NOT NULL,
      next_at INTEGER NOT NULL DEFAULT 0,
      ended INTEGER
    )
    """,
    # 某个发件人的附件自动存进网盘的哪个文件夹。
    """
    CREATE TABLE IF NOT EXISTS mail_saves (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      mail_id TEXT NOT NULL,
      sender TEXT NOT NULL,
      target_id TEXT NOT NULL,
      folder TEXT NOT NULL,
      UNIQUE (mail_id, sender)
    )
    """,
    # 自动处理的规则。state 记着哪些已经满足、从什么时候开始、有没有触发过；为空表示还没有判断过。note 是自动停用的原因。
    """
    CREATE TABLE IF NOT EXISTS rules (
      id TEXT PRIMARY KEY,
      body TEXT NOT NULL,
      enabled INTEGER NOT NULL DEFAULT 1,
      state TEXT NOT NULL DEFAULT '',
      note TEXT NOT NULL DEFAULT '',
      created_at INTEGER NOT NULL DEFAULT 0
    )
    """,
    # state 为 asking（等用户点执行）、queued、running、confirm（脚本等用户确认）、done、failed、skipped、expired 或 gone（已经恢复，不用做了）。
    """
    CREATE TABLE IF NOT EXISTS rule_runs (
      id TEXT PRIMARY KEY,
      rule_id TEXT NOT NULL,
      name TEXT NOT NULL,
      object TEXT NOT NULL,
      reason TEXT NOT NULL,
      state TEXT NOT NULL,
      steps TEXT NOT NULL,
      error TEXT NOT NULL DEFAULT '',
      fail TEXT NOT NULL DEFAULT 'stop',
      created_at INTEGER NOT NULL,
      updated_at INTEGER NOT NULL
    )
    """,
    # AI 助手每次发出去的全部内容，只保留 30 天。
    """
    CREATE TABLE IF NOT EXISTS assistant_log (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      at INTEGER NOT NULL,
      kind TEXT NOT NULL,
      title TEXT NOT NULL,
      model TEXT NOT NULL,
      host TEXT NOT NULL,
      sent TEXT NOT NULL,
      answer TEXT NOT NULL DEFAULT '',
      error TEXT NOT NULL DEFAULT ''
    )
    """,
    # AI 助手每天用了多少 token，按用途和模型分开；guessed 表示接口没有给数字，有一部分是估算的。
    """
    CREATE TABLE IF NOT EXISTS assistant_usage (
      day TEXT NOT NULL,
      kind TEXT NOT NULL,
      model TEXT NOT NULL,
      tokens_in INTEGER NOT NULL DEFAULT 0,
      tokens_out INTEGER NOT NULL DEFAULT 0,
      times INTEGER NOT NULL DEFAULT 0,
      guessed INTEGER NOT NULL DEFAULT 0,
      PRIMARY KEY (day, kind, model)
    )
    """,
)
# 后来增加的列，旧数据库启动时补上。
ADDED_COLUMNS = {
    # seen 只用于邮件类模块，记下提醒到了哪里：Mailpit 是时间，ClawEmail 是邮件编号。
    "hub_services": {"enabled": "INTEGER NOT NULL DEFAULT 1", "seen": "TEXT NOT NULL DEFAULT ''"},
    "notice_sources": {
        "chat_id": "TEXT NOT NULL DEFAULT ''", "menu": "INTEGER NOT NULL DEFAULT 0", "enabled": "INTEGER NOT NULL DEFAULT 1",
        # icon 和 hue 是自己选的图标和颜色，没选为空；用图片的 icon 是“image:编号”，图片在 source_pictures 里。
        # auto_hue 是没选颜色时脚本用的，分好后不再变。
        "icon": "TEXT NOT NULL DEFAULT ''", "hue": "TEXT NOT NULL DEFAULT ''", "auto_hue": "TEXT NOT NULL DEFAULT ''",
    },
    # mail 不为空的是新邮件，只用来提醒，不显示在通知列表里；about 说明是哪个节点或网址，level 为单独设置的提醒方式。
    "notices": {"page": "TEXT", "mail": "TEXT", "about": "TEXT", "level": "TEXT NOT NULL DEFAULT ''"},
}
# 分给脚本的颜色，名称与 App 里的一致，排在前面的彼此更容易分清；红色留给告警。
HUES = ("teal", "amber", "purple", "green", "pink", "blue", "lime", "indigo", "sky", "brown", "plum", "gray")
# 移除模块时一起删除的内容。
OWNED = (
    "DELETE FROM hub_alerts WHERE service_id = :id",
    "DELETE FROM hub_watch WHERE service_id = :id",
    "DELETE FROM alert_rules WHERE service_id = :id",
    "DELETE FROM alert_states WHERE service_id = :id",
    "DELETE FROM hub_links WHERE object LIKE :id || '/%' OR node LIKE :id || '/%'",
    "DELETE FROM site_hours WHERE site_id IN (SELECT id FROM sites WHERE service_id = :id)",
    "DELETE FROM site_breaks WHERE site_id IN (SELECT id FROM sites WHERE service_id = :id)",
    "DELETE FROM sites WHERE service_id = :id",
    "DELETE FROM docker_containers WHERE host_id IN (SELECT id FROM docker_hosts WHERE service_id = :id)",
    "DELETE FROM docker_hours WHERE host_id IN (SELECT id FROM docker_hosts WHERE service_id = :id)",
    "DELETE FROM docker_tasks WHERE service_id = :id",
    # 留着记录，机器上的小程序来时才知道可以卸载了。
    "UPDATE docker_hosts SET removed = CAST(strftime('%s', 'now') AS INTEGER) WHERE service_id = :id AND removed = 0",
    "DELETE FROM incident_items WHERE object LIKE :id || '/%' OR node LIKE :id || '/%'",
    "DELETE FROM incidents WHERE service_id = :id",
    "DELETE FROM mail_saves WHERE mail_id = :id OR target_id = :id",
    "DELETE FROM source_pictures WHERE source_id = 'svc-' || :id",
    "DELETE FROM hub_services WHERE id = :id",
)


def paint_scripts(connection: Connection) -> None:
    """给还没有颜色的脚本各分一种，用得最少的优先，脚本之间尽量不重复。"""

    rows = connection.execute(text(
        "SELECT id, hue, auto_hue FROM notice_sources WHERE kind = 'script' ORDER BY created_at, rowid"
    )).mappings().all()
    used = [row["hue"] or row["auto_hue"] for row in rows]
    for row in rows:
        if not row["auto_hue"]:
            used.append(min(HUES, key=used.count))
            connection.execute(text("UPDATE notice_sources SET auto_hue = :hue WHERE id = :id"), {"id": row["id"], "hue": used[-1]})


def prepare(connection: Connection) -> None:
    """建立缺少的表和列。"""

    for statement in TABLES:
        connection.execute(text(statement))
    for table, columns in ADDED_COLUMNS.items():
        known = {row["name"] for row in connection.execute(text(f"PRAGMA table_info({table})")).mappings()}
        for name, kind in columns.items():
            if name not in known:
                connection.execute(text(f"ALTER TABLE {table} ADD COLUMN {name} {kind}"))
    paint_scripts(connection)
    connection.execute(text("CREATE INDEX IF NOT EXISTS idx_notices_created ON notices (created_at)"))
