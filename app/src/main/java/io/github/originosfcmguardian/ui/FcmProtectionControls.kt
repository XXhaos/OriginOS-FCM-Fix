package io.github.originosfcmguardian.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.originosfcmguardian.fcmprotection.*

internal fun fcmProtectionObservationText(state: FcmProtectionUiState, now: Long): String {
    return fcmConnectionStatus(state.latestObservation, now).text
}
internal fun fcmProtectionHeadline(state: FcmProtectionUiState) = when {
    state.storageBlocked -> "记录异常 · 已暂停"
    state.busy -> "处理中…"
    state.configured && (state.requiresConfirmation || state.maintenance == FcmMaintenanceState.RECONFIRM ||
        state.confirmationFailure != null) -> fcmProtectionIssueTitle(state)
    !state.configured -> "尚未开启"
    state.maintenance == FcmMaintenanceState.ACTIVE -> "已开启"
    state.maintenance == FcmMaintenanceState.WAITING_HOST || state.maintenance == FcmMaintenanceState.STOP_PENDING -> "等待启动"
    else -> "等待连接"
}
@Composable internal fun FcmProtectionControls(state: FcmProtectionUiState, hostReady: Boolean,
    onEnable: () -> Unit, onDisable: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("FCM 保护", style = MaterialTheme.typography.titleSmall)
            Text(fcmProtectionHeadline(state), style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = state.configured,
            onCheckedChange = { if (it) onEnable() else onDisable() },
            enabled = state.configured || hostReady && !state.busy && !state.storageBlocked,
            modifier = Modifier.semantics { contentDescription = "FCM 保护开关" })
    }
    val guidance = fcmProtectionGuidance(state)
    if (guidance.isNotEmpty()) Text(guidance, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}
internal fun fcmProtectionIssueTitle(state: FcmProtectionUiState): String = when {
    state.storageBlocked || state.issue == FcmProtectionIssue.STORAGE -> "无法读取保护记录"
    state.issue == FcmProtectionIssue.GOOGLE_IDENTITY -> "等待核验 Google Play 服务"
    state.issue == FcmProtectionIssue.MAINTENANCE_PENDING -> "等待核对上次心跳"
    state.issue == FcmProtectionIssue.MAINTENANCE_BLOCKED -> "心跳维护已暂停"
    state.issue == FcmProtectionIssue.SETUP_INCOMPLETE -> "FCM 授权尚未完成"
    state.confirmationFailure != null -> "FCM 核验未通过"
    else -> "FCM 授权待核验"
}

internal fun fcmProtectionGuidance(state: FcmProtectionUiState): String = when {
    state.storageBlocked -> FcmProtectionIssue.STORAGE.detail
    state.issue != null -> state.issue.detail
    state.confirmationFailure != null -> when (state.confirmationFailure) {
        FcmProtectionConfirmationFailure.HOST_UNAVAILABLE -> "请开启自动保护，并启动 Shizuku。"
        FcmProtectionConfirmationFailure.BUSY,
        FcmProtectionConfirmationFailure.STOP_PENDING -> "请稍后重试。"
        FcmProtectionConfirmationFailure.READ_UNAVAILABLE -> "无法读取连接状态，请稍后重试。"
        FcmProtectionConfirmationFailure.NOT_QUALIFIED -> "无法确认 Google Play 服务状态，请稍后重试。"
        FcmProtectionConfirmationFailure.SHELL_UNAVAILABLE -> "请启动 Shizuku 并授权。"
        FcmProtectionConfirmationFailure.NETWORK_UNAVAILABLE -> "请检查网络后重试。"
        FcmProtectionConfirmationFailure.HOST_CHANGED -> "开启未完成，请重试。"
    }
    state.configured && (state.requiresConfirmation || state.maintenance == FcmMaintenanceState.RECONFIRM) ->
        "正在核验 FCM 授权。"
    state.maintenance == FcmMaintenanceState.WAITING_HOST -> "请开启自动保护，并启动 Shizuku。"
    else -> ""
}
@Composable internal fun FcmProtectionConfirmation(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("开启 FCM 推送保护？") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("自动恢复已选应用的后台唤醒，并维护 FCM 连接。")
            Text("若持续断开，Guardian 会自动间隔重连。")
            Text("请保持 Shizuku 已启动并授权。")
            Text("保存运行记录，不读取消息内容。")
        } },
        confirmButton = { TextButton(onClick = onConfirm) { Text("确认开启") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}
