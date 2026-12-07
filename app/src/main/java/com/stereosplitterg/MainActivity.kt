package com.stereosplitterg

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.stereosplitterg.audio.CaptureAndPlaybackController
import com.stereosplitterg.audio.ChannelRole
import com.stereosplitterg.audio.OutputDeviceItem
import com.stereosplitterg.audio.SplitMode
import com.stereosplitterg.service.SplitterForegroundService
import com.stereosplitterg.sync.TempoLockController
import com.stereosplitterg.ui.SplitterScreen

class MainActivity : ComponentActivity() {

    private lateinit var audioManager: AudioManager
    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var controller: CaptureAndPlaybackController
    private val tempoLock = TempoLockController()

    private var selectedMode by mutableStateOf(SplitMode.MODE_C_MIRROR_FALLBACK)
    private var devices by mutableStateOf<List<OutputDeviceItem>>(emptyList())
    private var probeSummary by mutableStateOf("Проба маршрутизации ещё не запускалась")
    private var isCapturing by mutableStateOf(false)
    private var measuredLatencyMs by mutableStateOf(250)
    private var driftErrorMs by mutableDoubleStateOf(0.0)
    private var tempoRatio by mutableDoubleStateOf(1.0)

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, SplitterForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            val projection = projectionManager.getMediaProjection(result.resultCode, result.data!!)
            if (projection != null) {
                controller.createPlaybackCaptureRecord(projection)
                tempoLock.reset()
                isCapturing = true
                runRoutingProbeIfPossible()
                startActiveAudioLoop()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        controller = CaptureAndPlaybackController(audioManager)

        refreshDevices()

        setContent {
            SplitterScreen(
                selectedMode = selectedMode,
                devices = devices,
                probeSummary = probeSummary,
                isCapturing = isCapturing,
                measuredLatencyMs = measuredLatencyMs,
                driftErrorMs = driftErrorMs,
                tempoRatio = tempoRatio,
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                apiLevel = Build.VERSION.SDK_INT,
                onSelectMode = { mode ->
                    selectedMode = mode
                    if (mode == SplitMode.MODE_A_DUAL_LOCAL) {
                        runRoutingProbeIfPossible()
                    }
                    if (isCapturing) {
                        startActiveAudioLoop()
                    }
                },
                onRequestCapture = { requestMediaProjectionConsent() },
                onStopCapture = { stopCapture() },
                onRefreshDevices = { refreshDevices() },
                onRoleChange = { id, role ->
                    devices = devices.map { if (it.id == id) it.copy(role = role) else it }
                },
                onVolumeChange = { id, vol ->
                    devices = devices.map { if (it.id == id) it.copy(volume = vol) else it }
                },
                onDelayChange = { id, delayMs ->
                    val intDelay = delayMs.toInt()
                    measuredLatencyMs = intDelay
                    devices = devices.map { if (it.id == id) it.copy(delayMs = intDelay) else it }
                },
                onRunTestTone = {
                    controller.playTestSequenceLRL()
                }
            )
        }
    }

    private fun startActiveAudioLoop() {
        val raw = controller.supportedOutputDevices()
        val devL = raw.firstOrNull { d -> devices.any { it.id == d.id && (it.role == ChannelRole.L || it.role == ChannelRole.MIX) } }
            ?: raw.firstOrNull()
        val devR = raw.firstOrNull { d -> devices.any { it.id == d.id && it.role == ChannelRole.R } && d.id != devL?.id }

        controller.startAudioLoop(
            deviceL = devL,
            deviceR = devR,
            modeProvider = { selectedMode },
            itemsProvider = { devices },
            tempoLock = tempoLock,
            onTelemetry = { driftMs, ratio ->
                runOnUiThread {
                    driftErrorMs = driftMs
                    tempoRatio = ratio
                }
            }
        )
    }

    private fun requestMediaProjectionConsent() {
        val serviceIntent = Intent(this, SplitterForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
        projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun stopCapture() {
        isCapturing = false
        controller.releaseAll()
        startService(Intent(this, SplitterForegroundService::class.java).apply {
            action = SplitterForegroundService.ACTION_STOP
        })
    }

    private fun refreshDevices() {
        val raw = controller.supportedOutputDevices()
        val prevMap = devices.associateBy { it.id }
        devices = raw.mapIndexed { index, info ->
            val old = prevMap[info.id]
            val defaultRole = old?.role ?: when (index) {
                0 -> ChannelRole.L
                1 -> ChannelRole.R
                else -> ChannelRole.OFF
            }
            OutputDeviceItem(
                id = info.id,
                name = info.productName?.toString()?.ifBlank { "Device #${info.id}" } ?: "Device #${info.id}",
                type = info.type,
                role = defaultRole,
                volume = old?.volume ?: 1.0f,
                delayMs = old?.delayMs ?: 0,
                routedChannel = old?.routedChannel
            )
        }
    }

    private fun runRoutingProbeIfPossible() {
        val raw = controller.supportedOutputDevices()
        if (raw.size < 2) {
            probeSummary = "Недостаточно устройств вывода для режима A (найдено: ${raw.size}). Переключение в режим C."
            selectedMode = SplitMode.MODE_C_MIRROR_FALLBACK
            return
        }
        val devL = raw.firstOrNull { d -> devices.any { it.id == d.id && it.role == ChannelRole.L } } ?: raw[0]
        val devR = raw.firstOrNull { d -> devices.any { it.id == d.id && it.role == ChannelRole.R } && d.id != devL.id }
            ?: raw.firstOrNull { it.id != devL.id }

        if (devR == null) {
            probeSummary = "Второе отличное устройство не найдено. Переключение в режим C."
            selectedMode = SplitMode.MODE_C_MIRROR_FALLBACK
            return
        }

        val probe = controller.probeDualRouting(devL, devR)
        probeSummary = probe.summary
        if (!probe.distinctDevices) {
            selectedMode = SplitMode.MODE_C_MIRROR_FALLBACK
        }
        devices = devices.map { item ->
            val routeTag = when (item.id) {
                probe.leftRoutedDeviceId -> "Routed: L"
                probe.rightRoutedDeviceId -> "Routed: R"
                else -> null
            }
            item.copy(routedChannel = routeTag)
        }
    }

    override fun onDestroy() {
        controller.releaseAll()
        super.onDestroy()
    }
}
