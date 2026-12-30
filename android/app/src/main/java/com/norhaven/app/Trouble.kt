package com.norhaven.app

import com.norhaven.app.data.AlertKind
import com.norhaven.app.data.Firing
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Issue
import com.norhaven.app.data.Node

/** 需要处理的事项。[key] 随问题变化：解决后再次出现，或变得更严重时，与原来的不同。 */
sealed interface Trouble {
    val key: String
    val title: String

    data class Down(val service: HubService) : Trouble {
        override val key get() = "down:${service.id}:${if (service.needsLogin) "login" else "lost"}"
        override val title get() = service.name + (if ((service.name.lastOrNull()?.code ?: 0) in 1..127) " " else "") + if (service.needsLogin) "需要重新登录" else "连不上"
    }

    data class Attention(val issue: Issue, val service: HubService) : Trouble {
        override val key get() = "issue:${service.id}:${issue.key}"
        override val title get() = issue.title
    }

    data class Offline(val node: Node, val service: String) : Trouble {
        override val key get() = "node:${node.serviceId}:${node.id}:${node.lastSeen?.epochSecond}"
        override val title get() = "${node.name} 离线"
    }

    /** 按告警规则，节点的硬盘、流量、内存或 CPU 超过了限额；离线的在 [Offline] 里。 */
    data class Alarm(val firing: Firing, val node: Node?) : Trouble {
        override val key get() = "alert:${firing.service}:${firing.node}:${firing.kind.metric}"
        override val title get() = firing.title
    }

    companion object {
        /** 服务连不上、节点离线、站点出错或证书快到期、Claw 账号断开，以及 [alerts] 里正在发生的告警。 */
        fun of(services: List<HubService>, alerts: List<Firing> = emptyList()): List<Trouble> =
            services.filter { it.error != null }.map { Down(it) } +
                services.flatMap { service -> service.issues.map { Attention(it, service) } } +
                services.flatMap { service -> service.nodes.orEmpty().filter { !it.online }.map { Offline(it, service.name) } } +
                alerts.filter { one -> one.kind != AlertKind.OFFLINE && services.any { it.id == one.service && it.error == null } }
                    .map { one -> Alarm(one, services.first { it.id == one.service }.nodes?.firstOrNull { it.id == one.node }) }

        /** 去掉已经解决的，再次出现时才会重新提示；停用了或暂时读不到的服务，不知道解决没有，先留着。 */
        fun stillThere(ignored: Set<String>, services: List<HubService>, alerts: List<Firing> = emptyList()): Set<String> {
            val now = of(services, alerts).mapTo(HashSet()) { it.key }
            return ignored.filterTo(HashSet()) { key ->
                val service = services.firstOrNull { it.id == key.split(':')[1] }
                key in now || service != null && (!service.enabled || service.error != null && !key.startsWith("down:") || service.error == null && service.nodes == null)
            }
        }
    }
}
