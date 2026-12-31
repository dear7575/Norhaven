import json
from typing import Any

from sqlalchemy import text
from sqlalchemy.engine import Engine


class AlertRepository:
    """保存告警规则、正在发生的告警和检查进度。表由 HubRepository 建立。"""

    def __init__(self, engine: Engine) -> None:
        """使用模块所在的数据库。"""

        self.engine = engine

    def _all(self, statement: str, **values: Any) -> list[dict[str, Any]]:
        with self.engine.connect() as connection:
            return [dict(row) for row in connection.execute(text(statement), values).mappings().all()]

    def _run(self, statement: str, **values: Any) -> None:
        with self.engine.begin() as connection:
            connection.execute(text(statement), values)

    # ---------- 规则 ----------

    def rules(self, service_id: str) -> dict[str, dict[str, Any]]:
        """读取模块和各节点的规则，键为节点编号，空字符串是整个模块的。"""

        rows = self._all("SELECT * FROM alert_rules WHERE service_id = :id", id=service_id)
        return {row["node_id"]: {**json.loads(row["body"]), "paused": row["paused"]} for row in rows}

    def save_rules(self, service_id: str, node_id: str, body: dict[str, Any]) -> None:
        """保存规则，暂停状态不变。"""

        self._run("INSERT INTO alert_rules (service_id, node_id, body) VALUES (:service, :node, :body) "
                  "ON CONFLICT(service_id, node_id) DO UPDATE SET body = excluded.body",
                  service=service_id, node=node_id, body=json.dumps(body, ensure_ascii=False))

    def pause(self, service_id: str, node_id: str, until: int) -> None:
        """暂停提醒到某个时间；0 为不暂停，-1 为到恢复前。"""

        self._run("INSERT INTO alert_rules (service_id, node_id, paused) VALUES (:service, :node, :until) "
                  "ON CONFLICT(service_id, node_id) DO UPDATE SET paused = excluded.paused", service=service_id, node=node_id, until=until)

    # ---------- 告警 ----------

    def states(self, service_id: str) -> dict[tuple[str, str], dict[str, Any]]:
        """读取超过规则的情况，包括还没到持续时间的。"""

        return {(row["node_id"], row["metric"]): row for row in self._all("SELECT * FROM alert_states WHERE service_id = :id", id=service_id)}

    def firing(self) -> list[dict[str, Any]]:
        """正在发生的全部告警，先发生的在前。"""

        return self._all("SELECT * FROM alert_states WHERE firing = 1 ORDER BY since, name")

    def incidents(self) -> list[dict[str, Any]]:
        """正在离线的服务器各自的合并记录，App 从节点打开。"""

        rows = self._all("SELECT * FROM incidents WHERE ended IS NULL AND closed = 0")
        return [{"id": row["id"], "service": row["service_id"], "node": row["node_id"]} for row in rows]

    def replace_states(self, service_id: str, states: dict[tuple[str, str], dict[str, Any]]) -> None:
        """换成这次检查后的情况。"""

        with self.engine.begin() as connection:
            connection.execute(text("DELETE FROM alert_states WHERE service_id = :id"), {"id": service_id})
            for (node_id, metric), row in states.items():
                connection.execute(text(
                    "INSERT INTO alert_states (service_id, node_id, metric, name, since, last, firing, told, value) "
                    "VALUES (:service, :node, :metric, :name, :since, :last, :firing, :told, :value)"
                ), {**row, "service": service_id, "node": node_id, "metric": metric})

    # ---------- 检查进度 ----------

    def watch(self, service_id: str) -> dict[str, Any] | None:
        """读取检查进度；还没检查过时返回 None。"""

        rows = self._all("SELECT * FROM hub_watch WHERE service_id = :id", id=service_id)
        return {**rows[0], "nodes": set(json.loads(rows[0]["nodes"])) if rows[0]["nodes"] else None, "down": bool(rows[0]["down"])} if rows else None

    def start_watch(self, service_id: str, url: str) -> None:
        """从头开始记录，换了地址或重新启用时使用。"""

        with self.engine.begin() as connection:
            connection.execute(text("DELETE FROM alert_states WHERE service_id = :id"), {"id": service_id})
            connection.execute(text("INSERT OR REPLACE INTO hub_watch (service_id, url) VALUES (:id, :url)"), {"id": service_id, "url": url})

    def set_nodes(self, service_id: str, nodes: set[str]) -> None:
        """记下见过的节点。"""

        self._run("UPDATE hub_watch SET nodes = :nodes WHERE service_id = :id", id=service_id, nodes=json.dumps(sorted(nodes)))

    def set_down(self, service_id: str, down: bool) -> None:
        """记下服务是否连不上。"""

        self._run("UPDATE hub_watch SET down = :down WHERE service_id = :id", id=service_id, down=int(down))

    def forget(self, service_id: str) -> None:
        """停用后清除进度，重新启用时从头记录。"""

        with self.engine.begin() as connection:
            connection.execute(text("DELETE FROM alert_states WHERE service_id = :id"), {"id": service_id})
            connection.execute(text("DELETE FROM hub_watch WHERE service_id = :id"), {"id": service_id})
