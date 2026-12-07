package com.stereosplitterg.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.stereosplitterg.audio.ChannelRole
import com.stereosplitterg.audio.OutputDeviceItem
import com.stereosplitterg.audio.SplitMode

@Composable
fun SplitterScreen(
    selectedMode: SplitMode,
    devices: List<OutputDeviceItem>,
    probeSummary: String,
    isCapturing: Boolean,
    measuredLatencyMs: Int,
    driftErrorMs: Double,
    tempoRatio: Double,
    deviceModel: String,
    apiLevel: Int,
    onSelectMode: (SplitMode) -> Unit,
    onRequestCapture: () -> Unit,
    onStopCapture: () -> Unit,
    onRefreshDevices: () -> Unit,
    onRoleChange: (Int, ChannelRole) -> Unit,
    onVolumeChange: (Int, Float) -> Unit,
    onDelayChange: (Int, Float) -> Unit,
    onRunTestTone: () -> Unit
) {
    var tabIndex by remember { mutableIntStateOf(0) }
    val context = LocalContext.current

    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        TabRow(selectedTabIndex = tabIndex) {
            Tab(selected = tabIndex == 0, onClick = { tabIndex = 0 }, text = { Text("Управление") })
            Tab(selected = tabIndex == 1, onClick = { tabIndex = 1 }, text = { Text("Отчёт") })
        }
        Spacer(modifier = Modifier.height(8.dp))

        if (tabIndex == 0) {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        SplitMode.entries.forEach { mode ->
                            FilterChip(
                                selected = selectedMode == mode,
                                onClick = { onSelectMode(mode) },
                                label = { Text(if (mode.experimental) "${mode.title} [EXP]" else mode.title) }
                            )
                        }
                    }
                    Text(
                        text = "${selectedMode.title}: ${selectedMode.reason}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = if (isCapturing) onStopCapture else onRequestCapture) {
                            Text(if (isCapturing) "Остановить захват" else "Запустить захват")
                        }
                        OutlinedButton(onClick = onRefreshDevices) {
                            Text("Обновить")
                        }
                        OutlinedButton(onClick = onRunTestTone) {
                            Text("Тест L->R->L")
                        }
                    }
                }

                items(devices, key = { it.id }) { item ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = "${item.name} (type=${item.type}) ${item.routedChannel?.let { "• $it" } ?: ""}",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                ChannelRole.entries.forEach { role ->
                                    FilterChip(
                                        selected = item.role == role,
                                        onClick = { onRoleChange(item.id, role) },
                                        label = { Text(role.name) }
                                    )
                                }
                            }
                            Text("Громкость: ${(item.volume * 100).toInt()}%")
                            Slider(
                                value = item.volume,
                                onValueChange = { onVolumeChange(item.id, it) },
                                valueRange = 0f..1.5f
                            )
                            Text("Задержка канала: ${item.delayMs} мс")
                            Slider(
                                value = item.delayMs.toFloat(),
                                onValueChange = { onDelayChange(item.id, it) },
                                valueRange = 0f..300f
                            )
                        }
                    }
                }
            }
        } else {
            val reportText = buildString {
                appendLine("Модель устройства: $deviceModel")
                appendLine("Android API: $apiLevel")
                appendLine("Выбранный режим: ${selectedMode.title}")
                appendLine("Измеренная задержка: $measuredLatencyMs мс")
                appendLine("Ошибка дрейфа: ${"%.2f".format(driftErrorMs)} мс")
                appendLine("Коэффициент темпа: ${"%.5f".format(tempoRatio)}")
                appendLine("Проба маршрутизации: $probeSummary")
                appendLine("Устройства вывода:")
                devices.forEach {
                    appendLine(" - [${it.id}] ${it.name} (type=${it.type}, role=${it.role}, route=${it.routedChannel ?: "n/a"})")
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("StereoSplitterG Report", reportText))
                }) {
                    Text("Скопировать отчёт")
                }
                Text(reportText, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
