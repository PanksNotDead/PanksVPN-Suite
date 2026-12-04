package com.wdtt.plus.panks.vless

import android.app.Activity
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wdtt.plus.TunnelManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val REFRESH_AFTER_MS = 60L * 60 * 1000

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 40 -> String.format(Locale.US, "%.1f ТБ", bytes / (1L shl 40).toDouble())
    bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f ГБ", bytes / (1L shl 30).toDouble())
    else -> String.format(Locale.US, "%.0f МБ", bytes / (1L shl 20).toDouble())
}

/**
 * PanksVPN: вкладка VLESS — подписка 3x-ui со всех серверов, как в Happ:
 * ссылка подписки, список серверов, «Авто» (самый быстрый живой сервер).
 */
@Composable
fun VlessTab(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val store = remember { VlessStore(context) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(store.load()) }
    var urlInput by remember { mutableStateOf(state.subscriptionUrl) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf(VlessStatus.read(context)) }
    var running by remember { mutableStateOf(false) }
    var latency by remember { mutableStateOf<Map<String, Long?>>(emptyMap()) }

    suspend fun refreshSubscription(): Boolean = try {
        state = VlessSubscription.refresh(store)
        message = "Подписка обновлена (${state.nodes.size} серв.), ответил ${state.source}"
        true
    } catch (error: Exception) {
        message = error.message ?: "Не удалось обновить подписку"
        false
    }

    fun startVpn() {
        scope.launch {
            busy = true
            try {
                if (state.updatedAt == 0L || System.currentTimeMillis() - state.updatedAt > REFRESH_AFTER_MS) {
                    // Нет свежей подписки — берём с любого сервера; если все молчат, работаем по кэшу.
                    refreshSubscription()
                }
                if (state.nodes.isEmpty()) {
                    message = "Нет серверов: добавьте ссылку подписки"
                    return@launch
                }
                if (TunnelManager.running.value) TunnelManager.stop()
                val label = state.nodes.firstOrNull { it.key == state.selectedKey }?.remark ?: "Авто"
                withContext(Dispatchers.IO) {
                    val resolved = VlessSubscription.resolve(state.nodes)
                    VlessStatus.configFile(context)
                        .writeText(VlessCore.buildConfig(state.nodes, state.selectedKey, resolved))
                }
                PanksXrayVpnService.start(context, label)
                message = ""
            } catch (error: Exception) {
                message = "Ошибка: ${error.message}"
            } finally {
                busy = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) startVpn() else message = "Без разрешения на VPN подключиться нельзя"
    }

    fun connect() {
        val intent = VpnService.prepare(context)
        if (intent != null) permission.launch(intent) else startVpn()
    }

    LaunchedEffect(Unit) {
        while (true) {
            status = VlessStatus.read(context)
            running = PanksXrayVpnService.isRunning(context)
            delay(1000)
        }
    }
    LaunchedEffect(Unit) {
        if (state.subscriptionUrl.isNotBlank() && System.currentTimeMillis() - state.updatedAt > REFRESH_AFTER_MS) {
            refreshSubscription()
        }
    }

    val connected = running && status.state == VlessStatus.CONNECTED
    val connecting = running && status.state == VlessStatus.CONNECTING
    val dateFormat = remember { SimpleDateFormat("dd.MM.yyyy", Locale("ru")) }

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Spacer(Modifier.height(12.dp))
            Text("VLESS", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                "Подписка открывается с любого сервера: если один недоступен, приложение берёт её с другого.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        when {
                            connected -> "Подключено · ${status.server}"
                            connecting -> "Подключение…"
                            status.state == VlessStatus.ERROR -> "Ошибка: ${status.message}"
                            status.message.isNotBlank() -> status.message
                            else -> "Отключено"
                        },
                        fontWeight = FontWeight.SemiBold,
                        color = when {
                            connected -> MaterialTheme.colorScheme.primary
                            status.state == VlessStatus.ERROR -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                    )
                    if (running) {
                        Button(
                            onClick = { PanksXrayVpnService.stop(context) },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        ) { Text("Отключить") }
                    } else {
                        Button(
                            onClick = { connect() },
                            enabled = !busy && (state.nodes.isNotEmpty() || state.subscriptionUrl.isNotBlank()),
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(if (busy) "Подготовка…" else "Подключить") }
                    }
                }
            }
        }

        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Подписка", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it.trim() },
                        label = { Text("https://…/sub/…") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !busy && urlInput.startsWith("https://"),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    if (urlInput != state.subscriptionUrl) {
                                        store.saveUrl(urlInput)
                                        state = store.load()
                                    }
                                    refreshSubscription()
                                    busy = false
                                }
                            },
                        ) { Text(if (urlInput != state.subscriptionUrl) "Сохранить" else "Обновить") }
                        OutlinedButton(
                            enabled = !busy && state.nodes.isNotEmpty(),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    latency = VlessSubscription.latencies(state.nodes)
                                    busy = false
                                }
                            },
                        ) { Text("Задержка") }
                    }
                    val info = state.info
                    if (info.title.isNotBlank()) Text(info.title, style = MaterialTheme.typography.bodyMedium)
                    if (state.updatedAt > 0) {
                        val now = System.currentTimeMillis()
                        val expireMs = info.expire * 1000
                        Text(
                            when {
                                info.expire == 0L -> "Срок: бессрочно"
                                expireMs < now -> "Подписка истекла ${dateFormat.format(Date(expireMs))}"
                                else -> "Действует до ${dateFormat.format(Date(expireMs))}"
                            },
                            color = if (info.expire != 0L && expireMs - now < 3L * 86_400_000) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                        if (info.total > 0 || info.download + info.upload > 0) {
                            Text(
                                "Трафик: ${formatBytes(info.download + info.upload)}" +
                                    if (info.total > 0) " из ${formatBytes(info.total)}" else "",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text(
                            "Обновлено ${SimpleDateFormat("dd.MM HH:mm", Locale("ru")).format(Date(state.updatedAt))}" +
                                " · запасных адресов подписки: ${state.mirrors.size}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        if (state.nodes.isNotEmpty()) {
            item { Text("Серверы", style = MaterialTheme.typography.titleMedium) }
            item {
                ServerRow(
                    title = "Авто",
                    subtitle = "самый быстрый из доступных, при сбое — переключение",
                    selected = state.selectedKey == null,
                    onClick = {
                        store.saveSelected(null)
                        state = state.copy(selectedKey = null)
                    },
                )
            }
            items(state.nodes, key = { it.key }) { node ->
                val ms = latency[node.key]
                ServerRow(
                    title = node.remark,
                    subtitle = buildString {
                        append(node.host)
                        append(" · ").append(node.network).append('/').append(node.security)
                        if (latency.containsKey(node.key)) append(if (ms == null) " · недоступен" else " · $ms мс")
                    },
                    selected = state.selectedKey == node.key,
                    onClick = {
                        store.saveSelected(node.key)
                        state = state.copy(selectedKey = node.key)
                    },
                )
            }
            if (running) {
                item {
                    TextButton(onClick = { connect() }) { Text("Переподключить с выбранным сервером") }
                }
            }
        }
        item { Spacer(Modifier.size(96.dp)) }
    }
}

@Composable
private fun ServerRow(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = if (selected) {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
        } else {
            CardDefaults.cardColors()
        },
    ) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = selected, onClick = onClick)
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Medium)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
