package com.wdtt.plus.panks

import android.content.Context
import com.wdtt.plus.SecureStringStore
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * PanksVPN: серверы с панелью PanksVPN (форк 3x-ui).
 *
 * Главного сервера нет: админка хранит все серверы и выполняет каждое
 * действие (создать пользователя, продлить, приостановить, удалить) на всех
 * сразу. У пользователя одинаковые UUID и subId на всех серверах, поэтому его
 * подписка открывается с любого из них.
 */
data class PanksServer(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val domain: String,
    val panelPort: Int,
    val webBasePath: String,
    val apiToken: String,
    val subPort: Int = 2096,
    val inboundId: Int = 0,
    val panelUser: String = "",
    val panelPassword: String = "",
) {
    val apiBase: String get() = "https://$domain:$panelPort/${webBasePath.trim('/')}".trimEnd('/') + "/panel/api"
    val subBase: String get() = "https://$domain:$subPort/sub/"
    val panelUrl: String get() = "https://$domain:$panelPort/${webBasePath.trim('/')}"
}

/** Хранилище серверов. API-токены шифруются ключом Android Keystore. */
class PanksServerStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("panks_servers", Context.MODE_PRIVATE)
    private val secure = SecureStringStore(context)

    fun load(): List<PanksServer> {
        val raw = prefs.getString("servers", null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            PanksServer(
                id = o.optString("id"),
                name = o.optString("name"),
                domain = o.optString("domain"),
                panelPort = o.optInt("panelPort"),
                webBasePath = o.optString("webBasePath"),
                apiToken = secure.decrypt(o.optString("apiToken")).orEmpty(),
                subPort = o.optInt("subPort", 2096),
                inboundId = o.optInt("inboundId", 0),
                panelUser = o.optString("panelUser"),
                panelPassword = secure.decrypt(o.optString("panelPassword").ifBlank { null }).orEmpty(),
            )
        }
    }

    fun save(servers: List<PanksServer>) {
        val array = JSONArray()
        servers.forEach { s ->
            array.put(
                JSONObject()
                    .put("id", s.id).put("name", s.name).put("domain", s.domain)
                    .put("panelPort", s.panelPort).put("webBasePath", s.webBasePath)
                    .put("apiToken", secure.encrypt(s.apiToken))
                    .put("subPort", s.subPort).put("inboundId", s.inboundId)
                    .put("panelUser", s.panelUser)
                    .put("panelPassword", if (s.panelPassword.isBlank()) "" else secure.encrypt(s.panelPassword))
            )
        }
        prefs.edit().putString("servers", array.toString()).apply()
    }
}

data class ServerHealth(
    val ok: Boolean,
    val latencyMs: Long = 0,
    val xrayRunning: Boolean = false,
    val error: String = "",
)

/** Пользователь панели (одна запись 3x-ui). */
data class XuiClient(
    val email: String,
    val uuid: String,
    val subId: String,
    val expiryTime: Long,
    val enable: Boolean,
    val group: String,
    val comment: String,
)

class XuiApiException(message: String) : Exception(message)

/** Клиент API панели. Мониторинг — HTTPS-запросом к API, а не командой ping. */
object XuiApi {
    private val json = "application/json; charset=utf-8".toMediaType()
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    private fun call(server: PanksServer, method: String, path: String, body: JSONObject? = null): JSONObject {
        val builder = Request.Builder().url(server.apiBase + path)
            .header("Authorization", "Bearer ${server.apiToken}")
            .header("Accept", "application/json")
        when (method) {
            "GET" -> builder.get()
            else -> builder.post((body?.toString() ?: "{}").toRequestBody(json))
        }
        http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw XuiApiException("HTTP ${response.code}")
            val obj = runCatching { JSONObject(text) }.getOrElse { throw XuiApiException("Панель вернула не JSON") }
            if (!obj.optBoolean("success", true)) throw XuiApiException(obj.optString("msg").ifBlank { "Ошибка панели" })
            return obj
        }
    }

    fun health(server: PanksServer): ServerHealth {
        val started = System.nanoTime()
        return try {
            val obj = call(server, "GET", "/server/status").optJSONObject("obj")
            val state = obj?.optJSONObject("xray")?.optString("state").orEmpty()
            ServerHealth(
                ok = true,
                latencyMs = (System.nanoTime() - started) / 1_000_000,
                xrayRunning = state.isBlank() || state.equals("running", ignoreCase = true),
            )
        } catch (error: Exception) {
            ServerHealth(ok = false, error = error.message ?: error.javaClass.simpleName)
        }
    }

    fun listClients(server: PanksServer): List<XuiClient> {
        val array = call(server, "GET", "/clients/list").optJSONArray("obj") ?: JSONArray()
        return (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            XuiClient(
                email = o.optString("email"),
                uuid = o.optString("uuid"),
                subId = o.optString("subId"),
                expiryTime = o.optLong("expiryTime"),
                enable = o.optBoolean("enable", true),
                group = o.optString("group"),
                comment = o.optString("comment"),
            )
        }
    }

    fun addClient(server: PanksServer, client: XuiClient) {
        require(server.inboundId > 0) { "У сервера ${server.name} не задан id подключения VLESS" }
        val c = JSONObject()
            .put("id", client.uuid).put("email", client.email).put("flow", "xtls-rprx-vision")
            .put("subId", client.subId).put("expiryTime", client.expiryTime).put("enable", client.enable)
            .put("group", client.group).put("comment", client.comment)
            .put("limitIp", 0).put("totalGB", 0).put("tgId", "")
        call(server, "POST", "/clients/add", JSONObject().put("client", c).put("inboundIds", JSONArray().put(server.inboundId)))
    }

    fun updateClient(server: PanksServer, email: String, fields: JSONObject) {
        call(server, "POST", "/clients/update/" + android.net.Uri.encode(email), fields)
    }

    fun setPeers(server: PanksServer, peers: List<String>) {
        call(server, "POST", "/panks/peers", JSONObject().put("peers", JSONArray(peers)))
    }

    fun deleteClient(server: PanksServer, email: String) {
        call(server, "POST", "/clients/del/" + android.net.Uri.encode(email))
    }
}

/** Пользователь сразу на всех серверах. */
data class FleetUser(
    val email: String,
    val uuid: String,
    val subId: String,
    val expiryTime: Long,
    val enable: Boolean,
    val group: String,
    /** id серверов, где пользователь есть. */
    val serverIds: Set<String>,
)

data class FleetResult(val ok: Int, val failed: List<String>) {
    val summary: String get() = if (failed.isEmpty()) "Готово на всех серверах ($ok)" else
        "Готово на $ok, ошибки: ${failed.joinToString("; ")}"
}

/** Действия сразу на всех серверах. Недоступный сервер не мешает остальным. */
object PanksFleet {
    const val MONTH_MS = 30L * 24 * 60 * 60 * 1000

    /** Новый срок при продлении: от текущего срока, а если он прошёл или бессрочный — от сегодня. */
    fun extendedExpiry(current: Long, now: Long, months: Int = 1): Long {
        if (current == 0L) return 0L // бессрочный остаётся бессрочным
        val base = if (current > now) current else now
        return base + months * MONTH_MS
    }

    fun mergeUsers(byServer: Map<String, List<XuiClient>>): List<FleetUser> {
        val merged = LinkedHashMap<String, FleetUser>()
        byServer.forEach { (serverId, clients) ->
            clients.forEach { c ->
                val prev = merged[c.email]
                merged[c.email] = if (prev == null) {
                    FleetUser(c.email, c.uuid, c.subId, c.expiryTime, c.enable, c.group, setOf(serverId))
                } else {
                    prev.copy(
                        // На разных серверах срок мог разойтись — показываем самый поздний.
                        expiryTime = if (prev.expiryTime == 0L || c.expiryTime == 0L) 0L else maxOf(prev.expiryTime, c.expiryTime),
                        enable = prev.enable && c.enable,
                        group = prev.group.ifBlank { c.group },
                        serverIds = prev.serverIds + serverId,
                    )
                }
            }
        }
        return merged.values.sortedWith(compareBy({ it.group.lowercase() }, { it.email.lowercase() }))
    }

    suspend fun health(servers: List<PanksServer>): Map<String, ServerHealth> = withContext(Dispatchers.IO) {
        coroutineScope {
            servers.map { s -> async { s.id to XuiApi.health(s) } }.awaitAll().toMap()
        }
    }

    suspend fun users(servers: List<PanksServer>): Pair<List<FleetUser>, List<String>> = withContext(Dispatchers.IO) {
        val errors = mutableListOf<String>()
        val byServer = coroutineScope {
            servers.map { s ->
                async { s.id to runCatching { XuiApi.listClients(s) }.onFailure { errors += "${s.name}: ${it.message}" }.getOrNull() }
            }.awaitAll()
        }.filter { it.second != null }.associate { it.first to it.second!! }
        mergeUsers(byServer) to errors
    }

    private suspend fun onAll(servers: List<PanksServer>, action: (PanksServer) -> Unit): FleetResult =
        withContext(Dispatchers.IO) {
            val results = coroutineScope {
                servers.map { s -> async { s.name to runCatching { action(s) }.exceptionOrNull() } }.awaitAll()
            }
            FleetResult(results.count { it.second == null }, results.filter { it.second != null }.map { "${it.first}: ${it.second?.message}" })
        }

    suspend fun addUser(servers: List<PanksServer>, email: String, expiryTime: Long, group: String): FleetResult {
        val client = XuiClient(
            email = email.trim(),
            uuid = UUID.randomUUID().toString(),
            subId = UUID.randomUUID().toString().replace("-", "").take(16),
            expiryTime = expiryTime,
            enable = true,
            group = group.trim(),
            comment = "",
        )
        return onAll(servers) { XuiApi.addClient(it, client) }
    }

    /** Переносит пользователя на серверы, где его нет (тот же UUID и subId). */
    suspend fun copyUser(servers: List<PanksServer>, user: FleetUser): FleetResult {
        val missing = servers.filter { it.id !in user.serverIds }
        val client = XuiClient(user.email, user.uuid, user.subId, user.expiryTime, user.enable, user.group, "")
        return onAll(missing) { XuiApi.addClient(it, client) }
    }

    suspend fun setEnabled(servers: List<PanksServer>, user: FleetUser, enable: Boolean): FleetResult =
        onAll(servers.filter { it.id in user.serverIds }) {
            XuiApi.updateClient(it, user.email, JSONObject().put("enable", enable))
        }

    suspend fun delete(servers: List<PanksServer>, user: FleetUser): FleetResult =
        onAll(servers.filter { it.id in user.serverIds }) { XuiApi.deleteClient(it, user.email) }

    suspend fun setExpiry(servers: List<PanksServer>, user: FleetUser, expiryTime: Long): FleetResult =
        onAll(servers.filter { it.id in user.serverIds }) {
            XuiApi.updateClient(it, user.email, JSONObject().put("expiryTime", expiryTime))
        }

    /** Каждому серверу — подписки всех остальных: главного сервера нет. */
    internal fun peersFor(server: PanksServer, servers: List<PanksServer>): List<String> =
        servers.filter { it.id != server.id && it.domain != server.domain }.map { it.subBase }.distinct()

    suspend fun syncPeers(servers: List<PanksServer>): FleetResult =
        onAll(servers) { XuiApi.setPeers(it, peersFor(it, servers)) }

    /** «Группа продлила подписку»: +months всем пользователям группы на всех серверах. */
    suspend fun extendGroup(servers: List<PanksServer>, users: List<FleetUser>, group: String, months: Int = 1): FleetResult {
        val now = System.currentTimeMillis()
        val members = users.filter { it.group == group }
        var ok = 0
        val failed = mutableListOf<String>()
        members.forEach { user ->
            val result = setExpiry(servers, user, extendedExpiry(user.expiryTime, now, months))
            ok += result.ok
            failed += result.failed
        }
        return FleetResult(ok, failed)
    }
}
