package com.wdtt.plus.panks.vless

import android.content.Context
import com.wdtt.plus.BuildConfig
import com.wdtt.plus.SecureStringStore
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

data class VlessState(
    val subscriptionUrl: String = "",
    val mirrors: List<String> = emptyList(),
    val nodes: List<VlessNode> = emptyList(),
    val info: SubscriptionInfo = SubscriptionInfo(),
    /** null — «Авто». */
    val selectedKey: String? = null,
    val updatedAt: Long = 0,
    val source: String = "",
)

/** Хранилище подписки. Ссылка и список серверов зашифрованы ключом Android Keystore. */
class VlessStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("panks_vless", Context.MODE_PRIVATE)
    private val secure = SecureStringStore(context)

    fun load(): VlessState {
        val url = secure.decrypt(prefs.getString("url", null)).orEmpty()
        val body = secure.decrypt(prefs.getString("links", null)).orEmpty()
        val mirrors = runCatching { JSONArray(prefs.getString("mirrors", "[]")) }.getOrNull()
            ?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
        return VlessState(
            subscriptionUrl = url,
            mirrors = mirrors,
            nodes = VlessCore.parseSubscription(body),
            info = SubscriptionInfo(
                upload = prefs.getLong("upload", 0), download = prefs.getLong("download", 0),
                total = prefs.getLong("total", 0), expire = prefs.getLong("expire", 0),
                title = prefs.getString("title", "").orEmpty(),
            ),
            selectedKey = prefs.getString("selected", null),
            updatedAt = prefs.getLong("updatedAt", 0),
            source = prefs.getString("source", "").orEmpty(),
        )
    }

    fun saveUrl(url: String) {
        prefs.edit().putString("url", secure.encrypt(url.trim()))
            .remove("links").remove("mirrors").remove("selected").putLong("updatedAt", 0).apply()
    }

    fun saveSelected(key: String?) {
        prefs.edit().apply { if (key == null) remove("selected") else putString("selected", key) }.apply()
    }

    fun saveFetched(links: String, info: SubscriptionInfo, mirrors: List<String>, source: String) {
        prefs.edit()
            .putString("links", secure.encrypt(links))
            .putString("mirrors", JSONArray(mirrors).toString())
            .putLong("upload", info.upload).putLong("download", info.download)
            .putLong("total", info.total).putLong("expire", info.expire)
            .putString("title", info.title)
            .putLong("updatedAt", System.currentTimeMillis())
            .putString("source", source)
            .apply()
    }
}

class SubscriptionException(message: String) : Exception(message)

object VlessSubscription {
    private val http = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun fetchOne(url: String): Triple<String, SubscriptionInfo, List<VlessNode>> {
        val request = Request.Builder().url(url)
            .header("User-Agent", "PanksVPN/${BuildConfig.VERSION_NAME}")
            .header("Accept", "text/plain, */*")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw SubscriptionException("HTTP ${response.code}")
            val body = response.body?.string().orEmpty()
            if (body.length > 2_000_000) throw SubscriptionException("слишком большой ответ")
            val nodes = VlessCore.parseSubscription(body)
            if (nodes.isEmpty()) throw SubscriptionException("нет серверов VLESS (подписка выключена или истекла)")
            val info = VlessCore.parseUserInfo(response.header("subscription-userinfo"), response.header("profile-title"))
            val links = nodes.joinToString("\n") { n -> rebuild(n) }
            return Triple(links, info, nodes)
        }
    }

    /** Ссылки храним в виде, который снова разбирает parseLink. */
    internal fun rebuild(n: VlessNode): String {
        fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
        val query = n.params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        val host = if (n.host.contains(':')) "[${n.host}]" else n.host
        return "vless://${enc(n.uuid)}@$host:${n.port}?$query#${enc(n.remark)}"
    }

    /**
     * Обновление с переключением между серверами: сначала основной адрес,
     * затем зеркала (тот же subId на других серверах). Ошибки собираются,
     * но если ответил хоть один сервер — подписка обновлена.
     */
    suspend fun refresh(store: VlessStore): VlessState = withContext(Dispatchers.IO) {
        val state = store.load()
        val primary = state.subscriptionUrl
        if (primary.isBlank()) throw SubscriptionException("Добавьте ссылку подписки")
        val candidates = (listOf(primary) + state.mirrors).distinct()
        val errors = mutableListOf<String>()
        for (url in candidates) {
            try {
                val (links, info, nodes) = fetchOne(url)
                val mirrors = (VlessCore.mirrorUrls(primary, nodes) + state.mirrors).distinct().filter { it != primary }
                store.saveFetched(links, info, mirrors, runCatching { java.net.URI(url).host }.getOrNull().orEmpty())
                return@withContext store.load()
            } catch (error: Exception) {
                errors += "${runCatching { java.net.URI(url).host }.getOrNull() ?: url}: ${error.message}"
            }
        }
        throw SubscriptionException("Ни один сервер не отдал подписку. " + errors.joinToString("; "))
    }

    /** Задержка до сервера — время TCP-подключения (не ping). null — недоступен. */
    suspend fun latencies(nodes: List<VlessNode>): Map<String, Long?> = withContext(Dispatchers.IO) {
        coroutineScope {
            nodes.map { node ->
                async {
                    node.key to runCatching {
                        val started = System.nanoTime()
                        Socket().use { it.connect(InetSocketAddress(node.host, node.port), 3000) }
                        (System.nanoTime() - started) / 1_000_000
                    }.getOrNull()
                }
            }.awaitAll().toMap()
        }
    }

    /** IP серверов до включения VPN, чтобы Xray не зависел от системного DNS. */
    fun resolve(nodes: List<VlessNode>): Map<String, String> =
        nodes.map { it.host }.distinct().mapNotNull { host ->
            runCatching {
                val address = InetAddress.getAllByName(host).firstOrNull { it.address.size == 4 } ?: return@runCatching null
                host to address.hostAddress
            }.getOrNull()
        }.filterNotNull().toMap()
}

/** Состояние VPN-службы VLESS: пишется службой (процесс :vless), читается интерфейсом. */
object VlessStatus {
    const val STOPPED = "stopped"
    const val CONNECTING = "connecting"
    const val CONNECTED = "connected"
    const val ERROR = "error"

    data class Snapshot(val state: String, val message: String, val since: Long, val server: String)

    private fun file(context: Context) = File(File(context.filesDir, "vless").apply { mkdirs() }, "status.json")
    fun configFile(context: Context) = File(File(context.filesDir, "vless").apply { mkdirs() }, "config.json")

    fun write(context: Context, state: String, message: String = "", server: String = "") {
        val f = file(context)
        val tmp = File(f.parentFile, "status.tmp")
        tmp.writeText(
            JSONObject().put("state", state).put("message", message)
                .put("since", System.currentTimeMillis()).put("server", server).toString(),
        )
        tmp.renameTo(f)
    }

    fun read(context: Context): Snapshot {
        val o = runCatching { JSONObject(file(context).readText()) }.getOrNull()
            ?: return Snapshot(STOPPED, "", 0, "")
        return Snapshot(o.optString("state", STOPPED), o.optString("message"), o.optLong("since"), o.optString("server"))
    }
}
