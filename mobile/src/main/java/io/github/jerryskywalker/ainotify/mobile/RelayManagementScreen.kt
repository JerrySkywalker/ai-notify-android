package io.github.jerryskywalker.ainotify.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.jerryskywalker.ainotify.core.BodyMode
import io.github.jerryskywalker.ainotify.core.CleanupImpact
import io.github.jerryskywalker.ainotify.core.EnrolledDevice
import io.github.jerryskywalker.ainotify.core.ManagementStatus
import io.github.jerryskywalker.ainotify.core.PolicyUpdate
import io.github.jerryskywalker.ainotify.core.Relay
import io.github.jerryskywalker.ainotify.core.RelayPolicy
import io.github.jerryskywalker.ainotify.core.Settings
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class Draft(
    val body: BodyMode,
    val fields: List<String>,
) {
    fun policy(): RelayPolicy {
        val values = fields.map { if (it.isBlank()) null else it.toLong() }
        return RelayPolicy(body, values[0], values[1], values[2], values[3], values[4])
    }

    companion object {
        fun from(policy: RelayPolicy) = Draft(policy.bodyMode, listOf(
            policy.maxBodyBytes, policy.keepDays, policy.maxEvents, policy.maxEventBytes, policy.deliveryDays,
        ).map { it?.toString().orEmpty() })
    }
}

@Composable
internal fun RelayManagementScreen(settings: Settings, back: () -> Unit) {
    val chinese = LocalConfiguration.current.locales[0].language == "zh"
    fun label(en: String, zh: String) = if (chinese) zh else en
    fun size(bytes: Long?) = bytes?.let { String.format(Locale.ROOT, "%.2f MiB", it / 1048576.0) } ?: "—"
    val relay = remember(settings) { Relay(settings, BuildConfig.DEBUG) }
    val scope = rememberCoroutineScope()
    var admin by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<ManagementStatus?>(null) }
    var draft by remember { mutableStateOf<Draft?>(null) }
    var impact by remember { mutableStateOf<CleanupImpact?>(null) }
    var devices by remember { mutableStateOf<List<EnrolledDevice>?>(null) }
    var revoke by remember { mutableStateOf<EnrolledDevice?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    fun <T> perform(work: () -> T, assign: (T) -> Unit) {
        if (busy || admin.isBlank()) return
        busy = true
        message = ""
        scope.launch {
            try {
                assign(withContext(Dispatchers.IO) { work() })
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                message = when ((failure as? Relay.HttpError)?.code) {
                    409 -> label("Settings changed. Reload before applying.", "服务器设置已变化，请重新读取。")
                    428 -> label("Cleanup must be previewed again.", "请重新预览清理。")
                    401 -> label("Management token rejected.", "管理令牌无效或已过期。")
                    else -> label("Relay management request failed.", "连接 Relay 或验证设置失败。")
                }
            } finally {
                busy = false
            }
        }
    }

    fun apply(preview: Boolean) {
        val current = status ?: return
        val selected = draft ?: return
        val proposed = runCatching { selected.policy() }.getOrElse {
            message = label("Enter valid whole numbers.", "请输入有效整数。")
            return
        }
        val request = PolicyUpdate(current.revision, proposed, confirmCleanup = !preview)
        val token = admin
        if (preview) {
            impact = null
            perform({ relay.previewPolicy(token, request) }, { impact = it })
        } else {
            perform({ relay.savePolicy(token, request) }) {
                status = current.copy(revision = it.revision, policy = it.policy)
                draft = Draft.from(it.policy)
                impact = null
                message = label("Policy saved.", "留存策略已保存。")
            }
        }
    }

    Scaffold(topBar = { PhoneTopBar(label("Manage Relay", "Relay 管理"), back) }) { insets ->
        Column(Modifier.padding(insets).verticalScroll(rememberScrollState()).padding(PhoneGutter),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(settings.relay)
            OutlinedTextField(
                admin,
                { admin = it; status = null; draft = null; impact = null; devices = null },
                Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                label = { Text(label("Management token", "管理令牌")) },
                visualTransformation = PasswordVisualTransformation(),
            )
            Button(onClick = {
                val token = admin
                perform({ relay.management(token) }) { status = it; draft = Draft.from(it.policy); impact = null }
            }, enabled = !busy && admin.isNotBlank()) { Text(label("Read Relay settings", "读取服务器设置")) }

            val current = status
            val selected = draft
            if (current != null && selected != null) {
                Text(label("Revision", "配置版本") + " " + current.revision + " · SQLite " + size(current.databaseBytes) +
                    " · WAL " + size(current.walBytes))
                Text(label("Pending / failed push", "推送待发／失败") + " " + current.pendingDeliveries + " / " + current.failedDeliveries)
                val bodyNames = listOf(label("Full reply", "全文"), label("Summary", "摘要"), label("Metadata", "仅元数据"))
                TextButton(onClick = {
                    draft = selected.copy(body = BodyMode.entries[(selected.body.ordinal + 1) % BodyMode.entries.size])
                    impact = null
                }, enabled = !busy) {
                    Text(label("Reply storage", "正文保存") + " · " + bodyNames[selected.body.ordinal])
                }
                val fieldLabels = listOf(
                    label("Maximum reply bytes", "单条正文最大字节"), label("Event retention days", "事件保留天数"),
                    label("Maximum events", "事件最大条数"), label("Event payload budget in bytes", "事件数据预算（字节）"),
                    label("Completed push retention days", "已结束推送记录保留天数"),
                )
                fieldLabels.forEachIndexed { index, title ->
                    OutlinedTextField(selected.fields[index], { value ->
                        draft = selected.copy(fields = selected.fields.toMutableList().apply { set(index, value) })
                        impact = null
                    }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                        label = { Text(title) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                TextButton(onClick = { apply(true) }, enabled = !busy) { Text(label("Preview cleanup", "预览清理")) }
                impact?.let { preview ->
                    Text(label("Events / push records selected for deletion", "将清理的事件／推送记录") +
                        " " + preview.events + " / " + preview.deliveries + " · " + size(preview.eventBytes))
                    Button(onClick = { apply(false) }, enabled = !busy) {
                        Text(label("Apply policy and authorize cleanup", "应用策略并确认清理"))
                    }
                }
            }

            TextButton(onClick = {
                val token = admin
                perform({ relay.enrolledDevices(token) }) { devices = it }
            }, enabled = !busy && admin.isNotBlank()) { Text(label("List enrolled devices", "查看已接入设备")) }
            devices?.forEach { device ->
                Text(device.name + " · " + device.role + " · " + DateFormat.getDateInstance().format(Date(device.expiresAtMs)))
                TextButton(onClick = { revoke = device }, enabled = !busy) { Text(label("Revoke device", "撤销设备")) }
            }
            if (message.isNotBlank()) Text(message)
        }
    }
    revoke?.let { device ->
        AlertDialog(onDismissRequest = { revoke = null }, title = { Text(device.name) },
            text = { Text(label("Revoke access for this device?", "撤销此设备的访问权限？")) },
            confirmButton = { Button(onClick = {
                val token = admin
                revoke = null
                perform({ relay.revokeDevice(token, device.id) }) { devices = devices?.filterNot { it.id == device.id } }
            }) { Text(label("Confirm revoke", "确认撤销")) } },
            dismissButton = { TextButton(onClick = { revoke = null }) { Text(label("Cancel", "取消")) } })
    }
}
