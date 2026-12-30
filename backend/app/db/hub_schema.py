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
)
# 后来增加的列，旧数据库启动时补上。
ADDED_COLUMNS = {
    # seen 只用于邮件类模块，记下提醒到了哪里：Mailpit 是时间，ClawEmail 是邮件编号。
    "hub_services": {"enabled": "INTEGER NOT NULL DEFAULT 1", "seen": "TEXT NOT NULL DEFAULT ''"},
    "notice_sources": {
        "chat_id": "TEXT NOT NULL DEFAULT ''", "menu": "INTEGER NOT NULL DEFAULT 0", "enabled": "INTEGER NOT NULL DEFAULT 1",
    },
    # mail 不为空的是新邮件，只用来提醒，不显示在通知列表里；about 说明是哪个节点或网址，level 为单独设置的提醒方式。
    "notices": {"page": "TEXT", "mail": "TEXT", "about": "TEXT", "level": "TEXT NOT NULL DEFAULT ''"},
}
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
    "DELETE FROM hub_services WHERE id = :id",
)


def prepare(connection: Connection) -> None:
    """建立缺少的表和列。"""

    for statement in TABLES:
        connection.execute(text(statement))
    for table, columns in ADDED_COLUMNS.items():
        known = {row["name"] for row in connection.execute(text(f"PRAGMA table_info({table})")).mappings()}
        for name, kind in columns.items():
            if name not in known:
                connection.execute(text(f"ALTER TABLE {table} ADD COLUMN {name} {kind}"))
    connection.execute(text("CREATE INDEX IF NOT EXISTS idx_notices_created ON notices (created_at)"))
