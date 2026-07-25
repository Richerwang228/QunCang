package com.wangzexiang.quncang.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.wangzexiang.quncang.jobs.model.NetworkPolicy

@Composable
internal fun ArchiveDownloadConditionsSettings() {
    val context = LocalContext.current
    val store = remember(context) { ArchiveDownloadPreferenceStore(context) }
    var value by remember(store) { mutableStateOf(store.read()) }
    ArchiveDownloadConditionsSection(value) { updated ->
        if (store.write(updated)) value = updated
    }
}

@Composable
internal fun ArchiveDownloadConditionsSection(
    value: ArchiveDownloadPreferences,
    onValueChange: (ArchiveDownloadPreferences) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text("保存群聊时的下载条件", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text("只影响之后新建的群聊保存任务。快速保存会立即进行；正在运行和已暂停的任务不会改变。")
        Spacer(Modifier.height(8.dp))
        DownloadConditionRow(
            label = "只在 Wi-Fi 下下载（推荐）",
            description = "避免保存大量群聊内容时消耗手机流量。",
            checked = value.networkPolicy == NetworkPolicy.UNMETERED,
            onCheckedChange = { enabled ->
                onValueChange(value.copy(
                    networkPolicy = if (enabled) NetworkPolicy.UNMETERED else NetworkPolicy.ANY,
                ))
            },
        )
        DownloadConditionRow(
            label = "只在充电时下载（推荐）",
            description = "减少长时间保存对电量的影响。",
            checked = value.requiresCharging,
            onCheckedChange = { onValueChange(value.copy(requiresCharging = it)) },
        )
    }
}

@Composable
private fun DownloadConditionRow(
    label: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(checked, role = Role.Switch, onValueChange = onCheckedChange)
            .semantics(mergeDescendants = true) {
                stateDescription = if (checked) "已开启" else "已关闭"
            }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}
