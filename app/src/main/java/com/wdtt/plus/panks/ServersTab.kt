package com.wdtt.plus.panks

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val dateFormat = SimpleDateFormat("dd.MM.yyyy", Locale("ru"))

internal fun expiryLabel(expiryTime: Long, now: Long = System.currentTimeMillis()): String = when {
    expiryTime == 0L -> "бессрочно"
    expiryTime < 0L -> "${-expiryTime / 86_400_000L} дн. после первого подключения"
    expiryTime < now -> "истёк ${dateFormat.format(Date(expiryTime))}"
    else -> "до ${dateFormat.format(Date(expiryTime))}"
}

/**
 * PanksVPN: вкладка «Серверы» админского приложения — все серверы 3x-ui
 * равноправны, каждое действие выполняется на всех сразу.
 */
@Composable
fun ServersTab(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val store = remember { PanksServerStore(context) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var servers by remember { mutableStateOf(store.load()) }
    var health by remember { mutableStateOf<Map<String, ServerHealth>>(emptyMap()) }
    var users by remember { mutableStateOf<List<FleetUser>>(emptyList()) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var showAddServer by remember { mutableStateOf(false) }
    var showInstall by remember { mutableStateOf(false) }
    var showAddUser by remember { mutableStateOf(false) }
    var editServer by remember { mutableStateOf<PanksServer?>(null) }

    fun saveServers(updated: List<PanksServer>) {
        servers = updated
        store.save(updated)
    }

    suspend fun refresh() {
        if (servers.isEmpty()) {
            users = emptyList(); health = emptyMap(); return
        }
        health = PanksFleet.health(servers)
        val (list, errors) = PanksFleet.users(servers)
        users = list
        if (errors.isNotEmpty()) status = "Не удалось получить пользователей: " + errors.joinToString("; ")
    }

    fun perform(label: String, block: suspend () -> FleetResult?) {
        if (busy) return
        busy = true
        status = "$label…"
        scope.launch {
            status = try {
                val result = block()
                refresh()
                result?.summary ?: "Готово"
            } catch (error: Exception) {
                "Ошибка: ${error.message}"
            } finally {
                busy = false
            }
        }
    }

    // Мониторинг: HTTPS-запрос к API каждого сервера раз в минуту.
    LaunchedEffect(servers) {
        while (true) {
            runCatching { refresh() }
            delay(60_000)
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Spacer(Modifier.size(12.dp))
            Text("Серверы", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                "Главного сервера нет: подписка пользователя открывается с любого сервера и содержит подключения всех.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { showInstall = true }, enabled = !busy) { Text("Установить новый") }
                OutlinedButton(onClick = { showAddServer = true }, enabled = !busy) { Text("Добавить готовый") }
            }
            if (status.isNotBlank()) {
                Spacer(Modifier.size(6.dp))
                Text(status, style = MaterialTheme.typography.bodySmall)
            }
        }

        items(servers, key = { it.id }) { server ->
            ServerCard(
                server = server,
                health = health[server.id],
                userCount = users.count { server.id in it.serverIds },
                onEdit = { editServer = server },
                onCopyPanel = { clipboard.setText(AnnotatedString(server.panelUrl)); status = "Адрес панели скопирован" },
                onRemove = {
                    val rest = servers.filter { it.id != server.id }
                    saveServers(rest)
                    perform("Обновляю список соседей") { if (rest.isEmpty()) null else PanksFleet.syncPeers(rest) }
                },
            )
        }

        if (servers.isNotEmpty()) {
            item {
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Пользователи (${users.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { perform("Обновляю") { null } }, enabled = !busy) { Text("Обновить") }
                    Button(onClick = { showAddUser = true }, enabled = !busy) { Text("Добавить") }
                }
            }
            val groups = users.groupBy { it.group }
            groups.forEach { (group, members) ->
                item(key = "group:$group") {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                        Text(
                            if (group.isBlank()) "Без группы" else "Группа «$group»",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        if (group.isNotBlank()) {
                            FilledTonalButton(
                                onClick = { perform("Продлеваю группу «$group» на месяц") { PanksFleet.extendGroup(servers, users, group) } },
                                enabled = !busy,
                            ) { Text("+1 месяц") }
                        }
                    }
                }
                items(members, key = { "user:" + it.email }) { user ->
                    UserRow(
                        user = user,
                        serverCount = servers.size,
                        busy = busy,
                        onCopySub = {
                            val base = servers.firstOrNull { it.id in user.serverIds } ?: servers.first()
                            clipboard.setText(AnnotatedString(base.subBase + user.subId))
                            status = "Ссылка подписки ${user.email} скопирована"
                        },
                        onToggle = {
                            perform(if (user.enable) "Приостанавливаю ${user.email}" else "Возобновляю ${user.email}") {
                                PanksFleet.setEnabled(servers, user, !user.enable)
                            }
                        },
                        onExtend = {
                            perform("Продлеваю ${user.email}") {
                                PanksFleet.setExpiry(servers, user, PanksFleet.extendedExpiry(user.expiryTime, System.currentTimeMillis()))
                            }
                        },
                        onCopyToAll = { perform("Добавляю ${user.email} на остальные серверы") { PanksFleet.copyUser(servers, user) } },
                        onDelete = { perform("Удаляю ${user.email}") { PanksFleet.delete(servers, user) } },
                    )
                }
            }
        }
        item { Spacer(Modifier.size(96.dp)) }
    }

    if (showAddServer || editServer != null) {
        ServerDialog(
            initial = editServer,
            onDismiss = { showAddServer = false; editServer = null },
            onSave = { server ->
                val updated = servers.filter { it.id != server.id } + server
                saveServers(updated)
                showAddServer = false
                editServer = null
                perform("Проверяю сервер и обновляю соседей") { PanksFleet.syncPeers(updated) }
            },
        )
    }

    if (showAddUser) {
        AddUserDialog(
            groups = users.map { it.group }.filter { it.isNotBlank() }.distinct(),
            onDismiss = { showAddUser = false },
            onAdd = { names, expiry, group ->
                showAddUser = false
                perform("Создаю пользователей на всех серверах") {
                    var ok = 0
                    val failed = mutableListOf<String>()
                    names.forEach { name ->
                        val r = PanksFleet.addUser(servers, name, expiry, group)
                        ok += r.ok; failed += r.failed
                    }
                    FleetResult(ok, failed)
                }
            },
        )
    }

    if (showInstall) {
        InstallDialog(
            existingUsers = users,
            busy = busy,
            onDismiss = { if (!busy) showInstall = false },
            onInstall = { request, log, done ->
                busy = true
                scope.launch {
                    try {
                        val peers = servers.map { it.subBase }
                        val result = PanksInstaller.install(request, peers) { line -> log(line) }
                        val server = result.server.copy(panelUser = result.panelUser, panelPassword = result.panelPassword)
                        val updated = servers.filter { it.domain != server.domain } + server
                        saveServers(updated)
                        log("Пользователей перенесено: ${result.usersAdded}. Обновляю соседей на всех серверах…")
                        log(PanksFleet.syncPeers(updated).summary)
                        log("Логин панели: ${result.panelUser}\nПароль панели: ${result.panelPassword}\n(сохранены в приложении)")
                        refresh()
                        done(true)
                    } catch (error: Exception) {
                        log("Ошибка: ${error.message}")
                        done(false)
                    } finally {
                        busy = false
                    }
                }
            },
        )
    }
}

@Composable
private fun ServerCard(
    server: PanksServer,
    health: ServerHealth?,
    userCount: Int,
    onEdit: () -> Unit,
    onCopyPanel: () -> Unit,
    onRemove: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth().clickable { menu = true }) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            val color = when {
                health == null -> Color.Gray
                !health.ok -> Color(0xFFE53935)
                !health.xrayRunning -> Color(0xFFFFA000)
                else -> Color(0xFF43A047)
            }
            Box(Modifier.size(12.dp).background(color, CircleShape))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(server.name, fontWeight = FontWeight.SemiBold)
                Text(server.domain, style = MaterialTheme.typography.bodySmall)
                Text(
                    when {
                        health == null -> "проверяю…"
                        !health.ok -> "недоступен: ${health.error}"
                        !health.xrayRunning -> "панель отвечает, Xray остановлен"
                        else -> "работает · ${health.latencyMs} мс · пользователей: $userCount"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Скопировать адрес панели") }, onClick = { menu = false; onCopyPanel() })
                    DropdownMenuItem(text = { Text("Изменить") }, onClick = { menu = false; onEdit() })
                    DropdownMenuItem(text = { Text("Убрать из списка") }, onClick = { menu = false; confirmRemove = true })
                }
            }
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Убрать ${server.name}?") },
            text = { Text("Сервер останется работать, но исчезнет из админки и из подписок остальных серверов.") },
            confirmButton = { TextButton(onClick = { confirmRemove = false; onRemove() }) { Text("Убрать") } },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun UserRow(
    user: FleetUser,
    serverCount: Int,
    busy: Boolean,
    onCopySub: () -> Unit,
    onToggle: () -> Unit,
    onExtend: () -> Unit,
    onCopyToAll: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) { menu = true }) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(user.email, fontWeight = FontWeight.Medium)
                Text(
                    buildString {
                        append(expiryLabel(user.expiryTime))
                        if (!user.enable) append(" · приостановлен")
                        append(" · серверов ${user.serverIds.size}/$serverCount")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (user.enable) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            }
            Box {
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Скопировать подписку") }, onClick = { menu = false; onCopySub() })
                    DropdownMenuItem(text = { Text("Продлить на месяц") }, onClick = { menu = false; onExtend() })
                    DropdownMenuItem(
                        text = { Text(if (user.enable) "Приостановить" else "Возобновить") },
                        onClick = { menu = false; onToggle() },
                    )
                    if (user.serverIds.size < serverCount) {
                        DropdownMenuItem(text = { Text("Добавить на все серверы") }, onClick = { menu = false; onCopyToAll() })
                    }
                    DropdownMenuItem(text = { Text("Удалить") }, onClick = { menu = false; confirmDelete = true })
                }
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Удалить ${user.email}?") },
            text = { Text("Пользователь будет удалён со всех серверов. Это нельзя отменить.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("Удалить") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun ServerDialog(initial: PanksServer?, onDismiss: () -> Unit, onSave: (PanksServer) -> Unit) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var domain by remember { mutableStateOf(initial?.domain.orEmpty()) }
    var panelPort by remember { mutableStateOf(initial?.panelPort?.toString().orEmpty()) }
    var basePath by remember { mutableStateOf(initial?.webBasePath.orEmpty()) }
    var subPort by remember { mutableStateOf((initial?.subPort ?: 2096).toString()) }
    var inboundId by remember { mutableStateOf(initial?.inboundId?.takeIf { it > 0 }?.toString().orEmpty()) }
    var token by remember { mutableStateOf(initial?.apiToken.orEmpty()) }
    val valid = domain.isNotBlank() && panelPort.toIntOrNull() != null && subPort.toIntOrNull() != null &&
        inboundId.toIntOrNull() != null && token.isNotBlank()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Готовый сервер 3x-ui" else "Сервер") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "На сервере должна стоять панель PanksVPN (форк 3x-ui): только она отдаёт подписки соседей. " +
                        "API-токен — в панели: Настройки → API.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true)
                OutlinedTextField(domain, { domain = it.trim() }, label = { Text("Домен") }, singleLine = true)
                OutlinedTextField(panelPort, { panelPort = it.filter(Char::isDigit) }, label = { Text("Порт панели") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(basePath, { basePath = it.trim() }, label = { Text("Путь панели (webBasePath)") }, singleLine = true)
                OutlinedTextField(subPort, { subPort = it.filter(Char::isDigit) }, label = { Text("Порт подписки") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(inboundId, { inboundId = it.filter(Char::isDigit) }, label = { Text("ID подключения VLESS") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(token, { token = it.trim() }, label = { Text("API-токен") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                val base = initial ?: PanksServer(name = "", domain = "", panelPort = 0, webBasePath = "", apiToken = "")
                onSave(
                    base.copy(
                        name = name.ifBlank { domain }, domain = domain.lowercase(), panelPort = panelPort.toInt(),
                        webBasePath = basePath.trim('/'), subPort = subPort.toInt(), inboundId = inboundId.toInt(), apiToken = token,
                    )
                )
            }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

/** Имена через запятую или с новой строки. */
internal fun parseUserNames(text: String): List<String> =
    text.split(',', '\n', ';').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

@Composable
private fun AddUserDialog(groups: List<String>, onDismiss: () -> Unit, onAdd: (List<String>, Long, String) -> Unit) {
    var names by remember { mutableStateOf("") }
    var months by remember { mutableStateOf("1") }
    var group by remember { mutableStateOf("") }
    val parsed = parseUserNames(names)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Новые пользователи") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(names, { names = it }, label = { Text("Имена (через запятую или с новой строки)") },
                    modifier = Modifier.heightIn(min = 96.dp))
                OutlinedTextField(months, { months = it.filter(Char::isDigit).take(3) }, label = { Text("Срок, месяцев (0 — бессрочно)") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(group, { group = it }, label = { Text("Группа (можно пусто)") }, singleLine = true)
                if (groups.isNotEmpty()) {
                    Text("Есть группы: " + groups.joinToString(", "), style = MaterialTheme.typography.bodySmall)
                }
                Text("Создаются сразу на всех серверах с одной подпиской.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = parsed.isNotEmpty(), onClick = {
                val m = months.toIntOrNull() ?: 0
                val expiry = if (m == 0) 0L else System.currentTimeMillis() + m * PanksFleet.MONTH_MS
                onAdd(parsed, expiry, group.trim())
            }) { Text("Создать (${parsed.size})") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@Composable
private fun InstallDialog(
    existingUsers: List<FleetUser>,
    busy: Boolean,
    onDismiss: () -> Unit,
    onInstall: (InstallRequest, log: (String) -> Unit, done: (Boolean) -> Unit) -> Unit,
) {
    var host by remember { mutableStateOf("") }
    var sshPort by remember { mutableStateOf("22") }
    var sshUser by remember { mutableStateOf("root") }
    var sshPassword by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var panelPort by remember { mutableStateOf((20000..60000).random().toString()) }
    var subPort by remember { mutableStateOf("2096") }
    var remark by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var html by remember { mutableStateOf("") }
    // Первый сервер: имена новых пользователей. Не первый: кого перенести.
    var newNames by remember { mutableStateOf("") }
    var months by remember { mutableStateOf("0") }
    val selected = remember { mutableStateListOf<String>().apply { addAll(existingUsers.map { it.email }) } }
    val log = remember { mutableStateListOf<String>() }
    var finished by remember { mutableStateOf<Boolean?>(null) }
    val first = existingUsers.isEmpty()

    val valid = host.isNotBlank() && sshPassword.isNotBlank() && domain.contains('.') &&
        (panelPort.toIntOrNull() ?: 0) in 1024..65535 && (subPort.toIntOrNull() ?: 0) in 1024..65535 && panelPort != subPort

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Установка сервера") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (log.isNotEmpty()) {
                    log.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    return@Column
                }
                Text("SSH", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(host, { host = it.trim() }, label = { Text("IP сервера") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(sshPort, { sshPort = it.filter(Char::isDigit) }, label = { Text("Порт") }, singleLine = true,
                        modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    OutlinedTextField(sshUser, { sshUser = it.trim() }, label = { Text("Логин") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                OutlinedTextField(sshPassword, { sshPassword = it }, label = { Text("Пароль SSH") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                Text("Пароль SSH используется только для установки и не сохраняется.", style = MaterialTheme.typography.bodySmall)

                Text("Панель", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(domain, { domain = it.trim().lowercase() }, label = { Text("Домен (A-запись на этот IP)") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(panelPort, { panelPort = it.filter(Char::isDigit) }, label = { Text("Порт 3x-ui") }, singleLine = true,
                        modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    OutlinedTextField(subPort, { subPort = it.filter(Char::isDigit) }, label = { Text("Порт подписки") }, singleLine = true,
                        modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                OutlinedTextField(remark, { remark = it }, label = { Text("Название (например 🇵🇱 Poland)") }, singleLine = true)
                OutlinedTextField(email, { email = it.trim() }, label = { Text("E-mail для сертификата (можно пусто)") }, singleLine = true)
                OutlinedTextField(html, { html = it }, label = { Text("HTML сайта-заглушки (можно пусто)") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp, max = 200.dp))

                if (first) {
                    Text("Пользователи", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(newNames, { newNames = it }, label = { Text("Имена через запятую") }, modifier = Modifier.heightIn(min = 72.dp))
                    OutlinedTextField(months, { months = it.filter(Char::isDigit).take(3) }, label = { Text("Срок, месяцев (0 — бессрочно)") },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                } else {
                    Text("Перенести пользователей (${selected.size}/${existingUsers.size})", fontWeight = FontWeight.SemiBold)
                    existingUsers.forEach { u ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable {
                            if (u.email in selected) selected.remove(u.email) else selected.add(u.email)
                        }) {
                            Checkbox(checked = u.email in selected, onCheckedChange = null)
                            Text(u.email + if (u.group.isNotBlank()) " · ${u.group}" else "", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                finished != null -> TextButton(onClick = onDismiss) { Text("Закрыть") }
                log.isNotEmpty() -> TextButton(onClick = {}, enabled = false) { Text("Идёт установка…") }
                else -> TextButton(enabled = valid && !busy, onClick = {
                    val m = months.toIntOrNull() ?: 0
                    val expiry = if (m == 0) 0L else System.currentTimeMillis() + m * PanksFleet.MONTH_MS
                    val users = if (first) {
                        parseUserNames(newNames).map { name ->
                            FleetUser(
                                email = name,
                                uuid = java.util.UUID.randomUUID().toString(),
                                subId = java.util.UUID.randomUUID().toString().replace("-", "").take(16),
                                expiryTime = expiry, enable = true, group = "", serverIds = emptySet(),
                            )
                        }
                    } else existingUsers.filter { it.email in selected }
                    val request = InstallRequest(
                        host = host, sshPort = sshPort.toIntOrNull() ?: 22, sshUser = sshUser.ifBlank { "root" },
                        sshPassword = sshPassword, domain = domain, panelPort = panelPort.toInt(), subPort = subPort.toInt(),
                        remark = remark, acmeEmail = email, siteHtml = html, users = users,
                    )
                    sshPassword = ""
                    log.add("Начинаю установку…")
                    onInstall(request, { line -> log.add(line) }, { ok -> finished = ok })
                }) { Text("Установить") }
            }
        },
        dismissButton = {
            if (log.isEmpty()) TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}
