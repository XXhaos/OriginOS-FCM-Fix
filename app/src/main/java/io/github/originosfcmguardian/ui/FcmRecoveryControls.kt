package io.github.originosfcmguardian.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import io.github.originosfcmguardian.fcmrecovery.FcmRecoveryUiState

@Composable internal fun FcmRecoveryControls(state: FcmRecoveryUiState, hostReady: Boolean,
    onEnable: () -> Unit, onDisable: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("FCM 恢复", style = MaterialTheme.typography.titleSmall)
            Text(when { state.storageBlocked -> "记录异常 · 已暂停"; state.busy -> "正在核对";
                state.requiresConfirmation -> "等待重新确认"; state.configured -> "已开启"; else -> "尚未开启" },
                style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = state.configured,
            onCheckedChange = { if (it) onEnable() else onDisable() },
            enabled = state.configured || hostReady && !state.busy && !state.storageBlocked,
            modifier = Modifier.semantics { contentDescription = "FCM 恢复开关" })
    }
    Text(state.detail, style = MaterialTheme.typography.bodySmall)
    Text("关闭总开关或 Shizuku 不可用时暂停。服务恢复后自动核验。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (state.requiresConfirmation && hostReady && !state.busy)
        TextButton(onClick = onEnable) { Text("重新确认恢复授权") }
}

@Composable internal fun FcmRecoveryConfirmation(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("开启 FCM 恢复？") },
        text = { Text("允许 Guardian 在保护和 Shizuku 就绪、身份一致且网络可用时尝试恢复 FCM。服务缺失时尝试一次，持续断开时逐步延长重试间隔，之后每半小时最多自动尝试一次。结果不明时不重复发送。仅保存不含消息内容的状态摘要，连接恢复不保证通知送达。") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("确认开启恢复") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}
