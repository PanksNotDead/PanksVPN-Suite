package com.wdtt.plus.panks

import android.util.Base64
import com.wdtt.plus.AdminSshClient
import com.wdtt.plus.SshCredentials
import com.wdtt.plus.SshRoutePolicy
import com.wdtt.plus.createSshSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Что спрашивает установщик. Пароль SSH нигде не сохраняется. */
data class InstallRequest(
    val host: String,
    val sshPort: Int,
    val sshUser: String,
    val sshPassword: String,
    val domain: String,
    val panelPort: Int,
    val subPort: Int,
    val remark: String,
    val acmeEmail: String,
    val siteHtml: String,
    /** Пользователи, которых сразу создать на новом сервере (UUID и subId уже есть). */
    val users: List<FleetUser>,
)

data class InstallResult(val server: PanksServer, val panelUser: String, val panelPassword: String, val usersAdded: Int)

object PanksInstaller {
    const val INSTALLER_URL =
        "https://raw.githubusercontent.com/PanksNotDead/PanksVPN-Suite/main/installer/install-server.sh"
    private const val INSTALL_TIMEOUT_MS = 30L * 60 * 1000

    internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    internal fun usersJson(users: List<FleetUser>): String {
        val array = JSONArray()
        users.forEach { u ->
            array.put(
                JSONObject().put("email", u.email).put("id", u.uuid).put("subId", u.subId)
                    .put("expiryTime", u.expiryTime).put("group", u.group).put("enable", u.enable)
            )
        }
        return array.toString()
    }

    /** Скрипт, который приходит на сервер через stdin (не через командную строку). */
    internal fun bootstrapScript(request: InstallRequest, peers: List<String>): String = buildString {
        appendLine("set -e")
        appendLine("umask 077")
        fun export(name: String, value: String) = appendLine("export $name=${shellQuote(value)}")
        export("PANKS_NONINTERACTIVE", "1")
        export("PANKS_DOMAIN", request.domain.trim().lowercase())
        export("PANKS_PANEL_PORT", request.panelPort.toString())
        export("PANKS_SUB_PORT", request.subPort.toString())
        export("PANKS_REMARK", request.remark.ifBlank { "PanksVPN" })
        export("PANKS_ACME_EMAIL", request.acmeEmail.trim())
        export("PANKS_USERS_JSON", usersJson(request.users))
        export("PANKS_PEERS", peers.joinToString("\n"))
        if (request.siteHtml.isNotBlank()) {
            val b64 = Base64.encodeToString(request.siteHtml.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            appendLine("printf '%s' ${shellQuote(b64)} | base64 -d > /root/panks-site.html")
            export("PANKS_SITE_HTML", "/root/panks-site.html")
        } else {
            export("PANKS_SITE_HTML", "")
        }
        appendLine("command -v curl >/dev/null || (apt-get update -qq && apt-get install -y -qq curl)")
        appendLine("curl -fsSL ${shellQuote(INSTALLER_URL)} -o /root/panks-install.sh")
        appendLine("bash /root/panks-install.sh </dev/null 2>&1")
    }

    internal fun parseResult(output: String): JSONObject {
        val line = output.lineSequence().lastOrNull { it.startsWith("PANKS_RESULT ") }
            ?: throw IllegalStateException("Установщик не вернул результат. Конец вывода:\n" + output.takeLast(1500))
        val obj = JSONObject(line.removePrefix("PANKS_RESULT ").trim())
        if (!obj.optBoolean("ok")) throw IllegalStateException(obj.optString("error").ifBlank { "Установка не удалась" })
        return obj
    }

    suspend fun install(request: InstallRequest, peers: List<String>, onLog: (String) -> Unit): InstallResult =
        withContext(Dispatchers.IO) {
            onLog("Подключаюсь к ${request.host}:${request.sshPort}…")
            val session = createSshSession(
                host = request.host.trim(),
                user = request.sshUser.trim(),
                credentials = SshCredentials(password = request.sshPassword),
                port = request.sshPort,
                routePolicy = SshRoutePolicy.SERVER_MUTATION_DIRECT_ONLY,
            )
            try {
                onLog("Установка запущена: обновление системы, nginx, панель, сертификат для ${request.domain}. Это займёт 5–15 минут…")
                val output = AdminSshClient(session, request.sshPassword)
                    .execRootWithStdin("bash -s", bootstrapScript(request, peers), INSTALL_TIMEOUT_MS)
                val obj = parseResult(output)
                onLog("Сервер установлен: ${obj.optString("panelUrl")}")
                InstallResult(
                    server = PanksServer(
                        name = request.remark.ifBlank { obj.optString("domain") },
                        domain = obj.optString("domain"),
                        panelPort = obj.optInt("panelPort"),
                        webBasePath = obj.optString("webBasePath"),
                        apiToken = obj.optString("apiToken"),
                        subPort = obj.optInt("subPort", request.subPort),
                        inboundId = obj.optInt("inboundId"),
                    ),
                    panelUser = obj.optString("username"),
                    panelPassword = obj.optString("password"),
                    usersAdded = obj.optInt("usersAdded"),
                )
            } finally {
                runCatching { session.disconnect() }
            }
        }
}
