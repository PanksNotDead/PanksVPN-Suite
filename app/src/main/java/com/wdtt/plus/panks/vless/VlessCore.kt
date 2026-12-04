package com.wdtt.plus.panks.vless

import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * PanksVPN: VLESS-подписка без главного сервера.
 *
 * Подписка 3x-ui (панель PanksVPN) отдаёт ссылки vless:// всех серверов.
 * Любой сервер может отдать подписку целиком, поэтому клиент помнит адреса
 * подписки на каждом сервере и при недоступности одного берёт её с другого.
 */
data class VlessNode(
    val remark: String,
    val uuid: String,
    val host: String,
    val port: Int,
    val params: Map<String, String>,
) {
    /** Один и тот же сервер в подписках разных серверов. */
    val key: String get() = "$uuid@$host:$port"
    val network: String get() = params["type"].orEmpty().ifBlank { "tcp" }
    val security: String get() = params["security"].orEmpty().ifBlank { "none" }
}

data class SubscriptionInfo(
    val upload: Long = 0,
    val download: Long = 0,
    val total: Long = 0,
    /** Unix-время окончания в секундах, 0 — бессрочно. */
    val expire: Long = 0,
    val title: String = "",
)

object VlessCore {
    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    fun parseLink(raw: String): VlessNode? {
        val link = raw.trim()
        if (!link.startsWith("vless://", ignoreCase = true)) return null
        var rest = link.substring("vless://".length)
        val remark = rest.substringAfter('#', "").let { decode(it) }
        rest = rest.substringBefore('#')
        val query = rest.substringAfter('?', "")
        rest = rest.substringBefore('?').trimEnd('/')
        val at = rest.lastIndexOf('@')
        if (at <= 0) return null
        val uuid = decode(rest.substring(0, at))
        val hostPort = rest.substring(at + 1)
        val host: String
        val portText: String
        if (hostPort.startsWith("[")) {
            host = hostPort.substringAfter('[').substringBefore(']')
            portText = hostPort.substringAfter("]:", "")
        } else {
            host = hostPort.substringBeforeLast(':')
            portText = hostPort.substringAfterLast(':', "")
        }
        val port = portText.toIntOrNull() ?: return null
        if (host.isBlank() || uuid.isBlank() || port !in 1..65535) return null
        val params = LinkedHashMap<String, String>()
        query.split('&').filter { it.isNotBlank() }.forEach { pair ->
            val k = decode(pair.substringBefore('=')).trim()
            if (k.isNotEmpty()) params[k] = decode(pair.substringAfter('=', ""))
        }
        return VlessNode(remark.ifBlank { host }, uuid, host, port, params)
    }

    /** Тело подписки: base64 (обычный или URL-safe) или просто ссылки построчно. */
    fun parseSubscription(body: String): List<VlessNode> {
        val text = body.trim()
        val decoded = if (text.contains("://")) text else {
            val compact = text.replace(Regex("\\s"), "")
            val normalized = compact.replace('-', '+').replace('_', '/')
            val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
            runCatching { String(Base64.getDecoder().decode(padded), Charsets.UTF_8) }.getOrDefault("")
        }
        val seen = HashSet<String>()
        return decoded.lineSequence().mapNotNull { parseLink(it) }.filter { seen.add(it.key) }.toList()
    }

    fun parseUserInfo(header: String?, titleHeader: String? = null): SubscriptionInfo {
        val values = header.orEmpty().split(';').associate { part ->
            part.substringBefore('=').trim().lowercase() to part.substringAfter('=', "").trim()
        }
        val title = titleHeader.orEmpty().trim().let { t ->
            if (t.startsWith("base64:")) runCatching {
                String(Base64.getDecoder().decode(t.removePrefix("base64:")), Charsets.UTF_8)
            }.getOrDefault("") else t
        }
        return SubscriptionInfo(
            upload = values["upload"]?.toLongOrNull() ?: 0,
            download = values["download"]?.toLongOrNull() ?: 0,
            total = values["total"]?.toLongOrNull() ?: 0,
            expire = values["expire"]?.toLongOrNull() ?: 0,
            title = title,
        )
    }

    private val ipv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /**
     * Адреса той же подписки на других серверах: тот же порт и путь, другой
     * домен. Серверы по IP пропускаются — у них нет сертификата для HTTPS.
     */
    fun mirrorUrls(primary: String, nodes: List<VlessNode>): List<String> {
        val uri = runCatching { URI(primary.trim()) }.getOrNull() ?: return emptyList()
        if (uri.scheme != "https" || uri.host.isNullOrBlank()) return emptyList()
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return nodes.map { it.host.lowercase() }
            .filter { it.contains('.') && !ipv4.matches(it) && !it.contains(':') && it != uri.host.lowercase() }
            .distinct()
            .map { "https://$it$port$path$query" }
    }

    // ---------- Конфигурация Xray ----------

    private fun streamSettings(node: VlessNode, address: String): JSONObject {
        val p = node.params
        val network = when (node.network) {
            "raw" -> "tcp"
            "http", "h2" -> "xhttp"
            else -> node.network
        }
        val stream = JSONObject().put("network", network)
        val sni = p["sni"].orEmpty().ifBlank { p["host"].orEmpty() }.ifBlank { node.host }
        val fp = p["fp"].orEmpty().ifBlank { "chrome" }
        when (node.security) {
            "tls" -> {
                val tls = JSONObject().put("serverName", sni).put("fingerprint", fp)
                p["alpn"]?.takeIf { it.isNotBlank() }?.let { tls.put("alpn", JSONArray(it.split(',').map(String::trim))) }
                stream.put("security", "tls").put("tlsSettings", tls)
            }
            "reality" -> {
                val reality = JSONObject()
                    .put("serverName", sni).put("fingerprint", fp)
                    .put("publicKey", p["pbk"].orEmpty())
                    .put("shortId", p["sid"].orEmpty())
                    .put("spiderX", p["spx"].orEmpty())
                p["pqv"]?.takeIf { it.isNotBlank() }?.let { reality.put("mldsa65Verify", it) }
                stream.put("security", "reality").put("realitySettings", reality)
            }
            else -> stream.put("security", "none")
        }
        val host = p["host"].orEmpty()
        val path = p["path"].orEmpty().ifBlank { "/" }
        when (network) {
            "ws" -> stream.put("wsSettings", JSONObject().put("path", path).put("host", host))
            "httpupgrade" -> stream.put("httpupgradeSettings", JSONObject().put("path", path).put("host", host))
            "grpc" -> stream.put(
                "grpcSettings",
                JSONObject().put("serviceName", p["serviceName"].orEmpty()).put("multiMode", p["mode"] == "multi"),
            )
            "xhttp" -> stream.put(
                "xhttpSettings",
                JSONObject().put("path", path).put("host", host).put("mode", p["mode"].orEmpty().ifBlank { "auto" }),
            )
            "tcp" -> if (p["headerType"] == "http") {
                stream.put(
                    "tcpSettings",
                    JSONObject().put(
                        "header",
                        JSONObject().put("type", "http").put(
                            "request",
                            JSONObject().put("path", JSONArray().put(path))
                                .put("headers", JSONObject().put("Host", JSONArray().put(host.ifBlank { address }))),
                        ),
                    ),
                )
            }
        }
        return stream
    }

    private fun outbound(tag: String, node: VlessNode, address: String): JSONObject {
        val user = JSONObject().put("id", node.uuid).put("encryption", node.params["encryption"].orEmpty().ifBlank { "none" })
        node.params["flow"]?.takeIf { it.isNotBlank() }?.let { user.put("flow", it) }
        return JSONObject()
            .put("tag", tag)
            .put("protocol", "vless")
            .put(
                "settings",
                JSONObject().put(
                    "vnext",
                    JSONArray().put(JSONObject().put("address", address).put("port", node.port).put("users", JSONArray().put(user))),
                ),
            )
            .put("streamSettings", streamSettings(node, address))
    }

    val PRIVATE_CIDRS = listOf(
        "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10",
        "127.0.0.0/8", "169.254.0.0/16", "224.0.0.0/4", "255.255.255.255/32",
    )

    /**
     * nodes — серверы; selectedKey == null — «Авто»: Xray сам проверяет все
     * серверы (observatory) и ведёт трафик через самый быстрый из живых.
     * resolved — заранее найденные IP серверов (домен -> IP), SNI остаётся доменом.
     */
    fun buildConfig(
        nodes: List<VlessNode>,
        selectedKey: String?,
        resolved: Map<String, String> = emptyMap(),
    ): String {
        require(nodes.isNotEmpty()) { "В подписке нет серверов VLESS" }
        val selected = selectedKey?.let { key -> nodes.firstOrNull { it.key == key } }
        val used = if (selected != null) listOf(selected) else nodes

        val outbounds = JSONArray()
        used.forEachIndexed { i, node -> outbounds.put(outbound("proxy-$i", node, resolved[node.host] ?: node.host)) }
        outbounds.put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
        outbounds.put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
        outbounds.put(JSONObject().put("tag", "dns-out").put("protocol", "dns"))

        val rules = JSONArray()
            .put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("tun")).put("port", "53").put("outboundTag", "dns-out"))
            .put(JSONObject().put("type", "field").put("ip", JSONArray(PRIVATE_CIDRS)).put("outboundTag", "direct"))
            // IPv6 через туннель не идёт: приложения сразу переходят на IPv4.
            .put(JSONObject().put("type", "field").put("ip", JSONArray().put("::/0")).put("outboundTag", "block"))
        val auto = used.size > 1
        rules.put(
            JSONObject().put("type", "field").put("network", "tcp,udp").apply {
                if (auto) put("balancerTag", "auto") else put("outboundTag", "proxy-0")
            },
        )
        val routing = JSONObject().put("domainStrategy", "AsIs").put("rules", rules)

        val config = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put(
                "dns",
                JSONObject().put("servers", JSONArray().put("1.1.1.1").put("8.8.8.8")).put("queryStrategy", "UseIPv4"),
            )
            .put(
                "inbounds",
                JSONArray().put(
                    JSONObject().put("tag", "tun").put("protocol", "tun")
                        .put("settings", JSONObject().put("name", "xray0").put("mtu", 1500))
                        .put(
                            "sniffing",
                            JSONObject().put("enabled", true).put("routeOnly", true)
                                .put("destOverride", JSONArray().put("http").put("tls").put("quic")),
                        ),
                ),
            )
            .put("outbounds", outbounds)
            .put("routing", routing)
        if (auto) {
            routing.put(
                "balancers",
                JSONArray().put(
                    JSONObject().put("tag", "auto").put("selector", JSONArray().put("proxy-"))
                        .put("strategy", JSONObject().put("type", "leastPing"))
                        .put("fallbackTag", "proxy-0"),
                ),
            )
            config.put(
                "observatory",
                JSONObject().put("subjectSelector", JSONArray().put("proxy-"))
                    .put("probeURL", "https://www.gstatic.com/generate_204")
                    .put("probeInterval", "1m")
                    .put("enableConcurrency", true),
            )
        }
        return config.toString()
    }
}
