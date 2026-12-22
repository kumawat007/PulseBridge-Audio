package com.pulsebridge.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.abs

data class ReceiverConfig(
    val pcIp: String,
    val jitterMs: Int,
    val outputMode: Int,
    val audioFocus: Boolean,
    val requireExternal: Boolean,
    val preferBluetooth: Boolean,
    val pcVolumePct: Int,
    val pcMuted: Boolean
)

class MainActivity : ComponentActivity() {
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {}

    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var deviceMonitor: AudioDeviceMonitor? = null

    private val batteryUnrestrictedState = mutableStateOf(true)
    private val pcVolumeState = mutableFloatStateOf(100f)
    private val hwVolKeyTargetState = mutableStateOf("pc")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(AudioRelayService.PREFS_NAME, Context.MODE_PRIVATE)
        pcVolumeState.floatValue = prefs.getFloat("pc_volume_pct", 100f).coerceIn(0f, 200f)
        hwVolKeyTargetState.value = prefs.getString("hw_vol_key_target", "pc") ?: "pc"
        batteryUnrestrictedState.value = isBatteryOptimizationIgnored()

        // Only notification permission on Android 13+ (NO mic permission, NO Shizuku, NO Developer Mode!)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }

        deviceMonitor = AudioDeviceMonitor(this)

        setContent {
            var extStatus by remember {
                mutableStateOf(deviceMonitor?.evaluate() ?: ExternalAudioStatus(false, null, 0))
            }

            DisposableEffect(Unit) {
                deviceMonitor?.onStatusChanged = { status ->
                    runOnUiThread { extStatus = status }
                }
                deviceMonitor?.start()
                onDispose {
                    deviceMonitor?.stop()
                }
            }

            PulseBridgeV2Screen(
                phoneIp = getLocalIpv4Address(),
                externalStatus = extStatus,
                isBatteryUnrestricted = batteryUnrestrictedState.value,
                pcVolumePct = pcVolumeState.floatValue,
                onPcVolumeChange = { next ->
                    val clamped = next.coerceIn(0f, 200f)
                    pcVolumeState.floatValue = clamped
                    NativeBridge.setVolume(clamped.toInt())
                },
                hwVolKeyTarget = hwVolKeyTargetState.value,
                onHwVolKeyTargetChange = { target ->
                    hwVolKeyTargetState.value = target
                    getSharedPreferences(AudioRelayService.PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString("hw_vol_key_target", target)
                        .apply()
                },
                onRequestUnrestrictedBattery = { requestUnrestrictedBatteryOptimization() },
                onDiscover = { onFound -> startNsdDiscovery(onFound) },
                onStartAudio = { cfg ->
                    val intent = Intent(this, AudioRelayService::class.java).apply {
                        action = AudioRelayService.ACTION_START
                        putExtra(AudioRelayService.EXTRA_PC_IP, cfg.pcIp)
                        putExtra(AudioRelayService.EXTRA_JITTER_MS, cfg.jitterMs)
                        putExtra(AudioRelayService.EXTRA_OUTPUT_MODE, cfg.outputMode)
                        putExtra(AudioRelayService.EXTRA_AUDIO_FOCUS, cfg.audioFocus)
                        putExtra(AudioRelayService.EXTRA_REQUIRE_EXTERNAL, cfg.requireExternal)
                        putExtra(AudioRelayService.EXTRA_PREFER_BT, cfg.preferBluetooth)
                        putExtra(AudioRelayService.EXTRA_PC_VOLUME_PCT, cfg.pcVolumePct)
                        putExtra(AudioRelayService.EXTRA_PC_MUTED, cfg.pcMuted)
                    }
                    startForegroundService(intent)
                },
                onStopAudio = {
                    startService(Intent(this, AudioRelayService::class.java).apply {
                        action = AudioRelayService.ACTION_STOP
                    })
                }
            )
        }
    }

    private fun getLocalIpv4Address(): String {
        val candidates = mutableListOf<Pair<String, String>>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        candidates += iface.name.lowercase() to ip
                    }
                }
            }
        }
        return candidates.firstOrNull { (name, _) ->
            name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("eth")
        }?.second
            ?: candidates.firstOrNull()?.second
            ?: "Not on Wi-Fi"
    }

    @Suppress("DEPRECATION")
    private fun startNsdDiscovery(onFound: (String, String) -> Unit) {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock("PulseBridgeV2::Mdns").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
        nsdManager = getSystemService(Context.NSD_SERVICE) as NsdManager
        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                nsdManager?.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val ip = info.host?.hostAddress ?: return
                        runOnUiThread { onFound(info.serviceName, ip) }
                    }
                })
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        runCatching {
            nsdManager?.discoverServices("_pulsebridge._udp.", NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }
    }

    private fun isBatteryOptimizationIgnored(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun requestUnrestrictedBatteryOptimization() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        if (!runCatching { startActivity(direct); true }.getOrDefault(false)) {
            if (!runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); true }.getOrDefault(false)) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    })
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (hwVolKeyTargetState.value == "pc" &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val delta = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) 5f else -5f
                val next = (pcVolumeState.floatValue + delta).coerceIn(0f, 200f)
                pcVolumeState.floatValue = next
                NativeBridge.setVolume(next.toInt())
                getSharedPreferences(AudioRelayService.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putFloat("pc_volume_pct", next)
                    .apply()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        batteryUnrestrictedState.value = isBatteryOptimizationIgnored()
    }

    override fun onDestroy() {
        discoveryListener?.let { runCatching { nsdManager?.stopServiceDiscovery(it) } }
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        super.onDestroy()
    }
}

@Composable
fun PulseBridgeV2Screen(
    phoneIp: String,
    externalStatus: ExternalAudioStatus,
    isBatteryUnrestricted: Boolean,
    pcVolumePct: Float,
    onPcVolumeChange: (Float) -> Unit,
    hwVolKeyTarget: String,
    onHwVolKeyTargetChange: (String) -> Unit,
    onRequestUnrestrictedBattery: () -> Unit,
    onDiscover: ((String, String) -> Unit) -> Unit,
    onStartAudio: (ReceiverConfig) -> Unit,
    onStopAudio: () -> Unit
) {
    val bgCanvas = Color(0xFFF6F8FB)
    val cardBorder = BorderStroke(1.dp, Color(0xFFE2E8F0))
    val textPrimary = Color(0xFF0F172A)
    val textSecondary = Color(0xFF475569)
    val accentBlue = Color(0xFF0284C7)
    val accentGreen = Color(0xFF059669)

    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences(AudioRelayService.PREFS_NAME, Context.MODE_PRIVATE) }
    val audioMgr = remember { ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val sysMaxVol = remember { audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }

    var pcIp by remember { mutableStateOf(prefs.getString("pc_ip", "") ?: "") }
    var jitterMs by remember { mutableIntStateOf(prefs.getInt("jitter_ms", 0)) } // 0 = Auto-Full
    var outputMode by remember { mutableIntStateOf(prefs.getInt("output_mode", 0)) }
    var audioFocus by remember { mutableStateOf(prefs.getBoolean("audio_focus", true)) }
    var requireExternal by remember { mutableStateOf(prefs.getBoolean("require_external", true)) }
    var preferBluetooth by remember { mutableStateOf(prefs.getBoolean("prefer_bt", true)) }
    var winRemoteVolume by remember { mutableFloatStateOf(prefs.getFloat("win_remote_volume_pct", 100f).coerceIn(0f, 150f)) }
    var lastSentWinVol by remember { mutableIntStateOf(winRemoteVolume.toInt()) }
    var sysMediaPct by remember {
        mutableFloatStateOf((audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / sysMaxVol).coerceIn(0f, 100f))
    }
    var draggingSysVol by remember { mutableStateOf(false) }

    var foundPcName by remember { mutableStateOf<String?>(null) }
    var foundPcIp by remember { mutableStateOf<String?>(null) }
    var isConnected by remember { mutableStateOf(NativeBridge.isRunning()) }
    var isMuted by remember { mutableStateOf(AudioRelayService.isMutedState) }
    var levelPct by remember { mutableIntStateOf(0) }
    var rxPackets by remember { mutableIntStateOf(0) }
    var lostPackets by remember { mutableIntStateOf(0) }
    var arqRecovered by remember { mutableIntStateOf(0) }
    var effectiveJitterMs by remember { mutableIntStateOf(35) }
    var reorderedPackets by remember { mutableIntStateOf(0) }
    var underrunCount by remember { mutableIntStateOf(0) }
    var codecLabel by remember { mutableStateOf("Waiting") }
    var apiLabel by remember { mutableStateOf("AAudio") }
    var formatLabel by remember { mutableStateOf("Float32") }
    var streamSr by remember { mutableIntStateOf(48000) }
    var bufferMs by remember { mutableIntStateOf(0) }
    var xRunCount by remember { mutableIntStateOf(0) }
    var routedLabel by remember { mutableStateOf(AudioRelayService.activeRoutedDeviceLabel) }
    var validationError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(pcIp, jitterMs, outputMode, audioFocus, requireExternal, preferBluetooth, pcVolumePct, winRemoteVolume) {
        prefs.edit()
            .putString("pc_ip", pcIp)
            .putInt("jitter_ms", jitterMs)
            .putInt("output_mode", outputMode)
            .putBoolean("audio_focus", audioFocus)
            .putBoolean("require_external", requireExternal)
            .putBoolean("prefer_bt", preferBluetooth)
            .putFloat("pc_volume_pct", pcVolumePct)
            .putFloat("win_remote_volume_pct", winRemoteVolume)
            .apply()
    }

    LaunchedEffect(Unit) {
        onDiscover { name, ip ->
            foundPcName = name
            foundPcIp = ip
            if (pcIp.isBlank()) pcIp = ip
        }
        while (true) {
            val running = NativeBridge.isRunning()
            isConnected = running || AudioRelayService.isServiceRunning
            if (isConnected) isMuted = AudioRelayService.isMutedState
            levelPct = if (running) NativeBridge.getLevelPercent() else 0
            rxPackets = if (running) NativeBridge.getRxPackets() else 0
            lostPackets = if (running) NativeBridge.getLostPackets() else 0
            arqRecovered = if (running) NativeBridge.getArqRecoveredPackets() else 0
            effectiveJitterMs = if (running) NativeBridge.getEffectiveJitterMs() else 35
            reorderedPackets = if (running) NativeBridge.getReorderedPackets() else 0
            underrunCount = if (running) NativeBridge.getUnderrunCount() else 0
            codecLabel = when (if (running) NativeBridge.getActiveCodecCode() else 0) {
                1 -> "Opus HD+"
                2 -> "Lossless PCM16"
                else -> "Waiting"
            }
            apiLabel = if (running && NativeBridge.getStreamApiCode() == 2) "OpenSL ES" else "AAudio"
            formatLabel = if (running && NativeBridge.getStreamFormatCode() == 2) "PCM16" else "Float32"
            streamSr = if (running) NativeBridge.getStreamSampleRate().takeIf { it > 0 } ?: 48000 else 48000
            val bufFrames = if (running) NativeBridge.getStreamBufferFrames() else 0
            bufferMs = if (bufFrames > 0 && streamSr > 0) (bufFrames * 1000) / streamSr else 0
            xRunCount = if (running) NativeBridge.getStreamXRunCount() else 0
            routedLabel = AudioRelayService.activeRoutedDeviceLabel
            if (!draggingSysVol) {
                sysMediaPct = (audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / sysMaxVol).coerceIn(0f, 100f)
            }
            delay(180)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bgCanvas)
            .padding(18.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("PulseBridge v2 HD+", fontSize = 23.sp, fontWeight = FontWeight.Bold, color = textPrimary)
                    Text(
                        text = if (isConnected) "Live · $routedLabel" else "PC Audio → Bluetooth TWS (No Shizuku · No Dev Mode)",
                        fontSize = 12.sp,
                        color = if (isConnected) accentGreen else textSecondary
                    )
                }
                Surface(
                    color = Color(0xFFECFDF5),
                    border = BorderStroke(1.dp, Color(0xFFA7F3D0)),
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Text(
                        text = "v2.2.0",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF065F46),
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                    )
                }
            }

            // Connected TWS / Bluetooth Output Card
            Surface(
                color = if (externalStatus.hasBluetooth) Color(0xFFECFDF5) else if (externalStatus.isConnected) Color(0xFFF0F9FF) else Color(0xFFFFFBEB),
                border = BorderStroke(
                    1.dp,
                    if (externalStatus.hasBluetooth) Color(0xFFA7F3D0) else if (externalStatus.isConnected) Color(0xFFBAE6FD) else Color(0xFFFDE68A)
                ),
                shape = RoundedCornerShape(13.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = when {
                            externalStatus.hasBluetooth -> "Bluetooth TWS Ready: ${externalStatus.bluetoothLabel}"
                            externalStatus.isConnected -> "Headset Ready: ${externalStatus.deviceLabel}"
                            !requireExternal -> "Speaker Guard Off · Playing on Phone Speaker"
                            else -> "Connect Bluetooth TWS or Headphones"
                        },
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = when {
                            externalStatus.hasBluetooth -> Color(0xFF065F46)
                            externalStatus.isConnected -> Color(0xFF0369A1)
                            else -> Color(0xFF92400E)
                        }
                    )
                    Text(
                        text = "Phone Wi-Fi IP: $phoneIp · Pure A2DP / LE Audio (Mic Off)",
                        fontSize = 10.5.sp,
                        color = textSecondary
                    )
                }
            }

            // PC Connection + Live Oboe Telemetry Card
            Surface(
                color = Color.White,
                border = cardBorder,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (foundPcName != null && foundPcIp != null) {
                        Text(
                            text = "Tap to use PC: $foundPcName ($foundPcIp)",
                            color = accentBlue,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clickable {
                                pcIp = foundPcIp ?: ""
                                validationError = null
                            }
                        )
                    }

                    OutlinedTextField(
                        value = pcIp,
                        onValueChange = {
                            pcIp = it
                            validationError = null
                        },
                        label = { Text("PC Wi-Fi IP (shown in Windows PulseBridge)") },
                        placeholder = { Text("e.g. 192.168.1.5") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (validationError != null) {
                        Text(text = validationError!!, color = Color(0xFFB91C1C), fontSize = 11.5.sp)
                    }

                    LinearProgressIndicator(
                        progress = { (levelPct / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(8.dp),
                        color = accentGreen,
                        trackColor = Color(0xFFE2E8F0)
                    )

                    if (isConnected) {
                        Surface(
                            color = Color(0xFFF8FAFC),
                            border = cardBorder,
                            shape = RoundedCornerShape(9.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "$apiLabel · $formatLabel · ${streamSr / 1000}kHz · $codecLabel",
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = textPrimary
                                    )
                                    Text(
                                        text = "Re-Tune",
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = accentBlue,
                                        modifier = Modifier.clickable { NativeBridge.requestLatencyReset() }
                                    )
                                }
                                Text(
                                    text = "Buf: ${bufferMs}ms · Jit: ${effectiveJitterMs}ms${if (jitterMs == 0) " (Auto)" else ""} · xRuns: $xRunCount · Underrun: $underrunCount · RX: $rxPackets · ARQ: $arqRecovered · Lost: $lostPackets",
                                    fontSize = 10.sp,
                                    color = textSecondary
                                )
                            }
                        }
                    }
                }
            }

            // Latency / Stability & Audio Output Path Card
            Surface(
                color = Color.White,
                border = cardBorder,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Jitter Buffer (Auto-Full Recommended)", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            0 to "Auto\nSmart",
                            20 to "20ms\nWired",
                            40 to "40ms\nTWS HD+",
                            65 to "65ms\nStable"
                        ).forEach { (ms, label) ->
                            val selected = jitterMs == ms
                            Surface(
                                color = if (selected) Color(0xFFECFDF5) else Color(0xFFF8FAFC),
                                border = BorderStroke(1.dp, if (selected) accentGreen else Color(0xFFE2E8F0)),
                                shape = RoundedCornerShape(9.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        jitterMs = ms
                                        NativeBridge.setJitterBufferMs(ms)
                                        NativeBridge.requestLatencyReset()
                                    }
                            ) {
                                Box(modifier = Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = label,
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) Color(0xFF065F46) else textSecondary,
                                        lineHeight = 14.sp
                                    )
                                }
                            }
                        }
                    }
                    Text("Android Audio Output (Fixes OEM Crackle / Static)", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            0 to "Auto\nBT Safe",
                            1 to "Safe\nOpenSL ES",
                            2 to "Low-Lat\nWired"
                        ).forEach { (modeId, label) ->
                            val selected = outputMode == modeId
                            Surface(
                                color = if (selected) Color(0xFFE0F2FE) else Color(0xFFF8FAFC),
                                border = BorderStroke(1.dp, if (selected) accentBlue else Color(0xFFE2E8F0)),
                                shape = RoundedCornerShape(9.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        outputMode = modeId
                                        NativeBridge.setOutputMode(modeId)
                                    }
                            ) {
                                Box(modifier = Modifier.padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = label,
                                        fontSize = 10.5.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) Color(0xFF0369A1) else textSecondary,
                                        lineHeight = 13.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Volume Controls Card
            Surface(
                color = Color.White,
                border = cardBorder,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Volume Controls", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                        Surface(
                            color = if (isMuted) Color(0xFFFEE2E2) else Color(0xFFF1F5F9),
                            border = BorderStroke(1.dp, if (isMuted) Color(0xFFFCA5A5) else Color(0xFFCBD5E1)),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.clickable {
                                isMuted = !isMuted
                                AudioRelayService.isMutedState = isMuted
                                NativeBridge.setMuted(isMuted)
                                if (pcIp.isNotBlank()) {
                                    AudioRelayService.sendRemoteControl(
                                        pcIp, 59150, AudioRelayService.CMD_WIN_BRIDGE_MUTE, if (isMuted) 1 else 0
                                    )
                                }
                            }
                        ) {
                            Text(
                                text = if (isMuted) "PC Muted (Tap Unmute)" else "Mute PC",
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isMuted) Color(0xFFB91C1C) else textPrimary,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Column {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("PC Audio Volume (Soft-Limited Boost)", fontSize = 11.5.sp, color = textPrimary)
                            Text("${pcVolumePct.toInt()}%", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = accentGreen)
                        }
                        Slider(
                            value = pcVolumePct,
                            onValueChange = { onPcVolumeChange(it) },
                            valueRange = 0f..200f,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Column {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Windows PC Bridge Vol (Remote)", fontSize = 11.5.sp, color = textPrimary)
                            Text(
                                text = if (pcIp.isNotBlank()) "${winRemoteVolume.toInt()}%" else "Enter PC IP",
                                fontSize = 11.5.sp,
                                color = textSecondary
                            )
                        }
                        Slider(
                            value = winRemoteVolume,
                            enabled = pcIp.isNotBlank(),
                            onValueChange = { next ->
                                winRemoteVolume = next
                                val v = next.toInt()
                                if (abs(v - lastSentWinVol) >= 3) {
                                    lastSentWinVol = v
                                    AudioRelayService.sendRemoteControl(pcIp, 59150, AudioRelayService.CMD_WIN_BRIDGE_VOL, v)
                                }
                            },
                            onValueChangeFinished = {
                                val v = winRemoteVolume.toInt()
                                lastSentWinVol = v
                                AudioRelayService.sendRemoteControl(pcIp, 59150, AudioRelayService.CMD_WIN_BRIDGE_VOL, v)
                            },
                            valueRange = 0f..150f,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Column {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Phone Bluetooth / Media Volume", fontSize = 11.5.sp, color = textPrimary)
                            Text("${sysMediaPct.toInt()}%", fontSize = 11.5.sp, color = textSecondary)
                        }
                        Slider(
                            value = sysMediaPct,
                            onValueChange = { next ->
                                draggingSysVol = true
                                sysMediaPct = next
                                val idx = ((next / 100f) * sysMaxVol).toInt().coerceIn(0, sysMaxVol)
                                audioMgr.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0)
                            },
                            onValueChangeFinished = { draggingSysVol = false },
                            valueRange = 0f..100f,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Vol Buttons:", fontSize = 10.5.sp, color = textSecondary)
                        listOf("pc" to "PC Audio", "phone" to "Phone Media").forEach { (key, label) ->
                            val selected = hwVolKeyTarget == key
                            Surface(
                                color = if (selected) Color(0xFFE0F2FE) else Color(0xFFF8FAFC),
                                border = BorderStroke(1.dp, if (selected) accentBlue else Color(0xFFE2E8F0)),
                                shape = RoundedCornerShape(7.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { onHwVolKeyTargetChange(key) }
                            ) {
                                Box(modifier = Modifier.padding(vertical = 5.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = label,
                                        fontSize = 10.5.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) Color(0xFF0369A1) else textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // TWS Safety Switches
            Surface(
                color = Color.White,
                border = cardBorder,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Prefer Bluetooth TWS", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                            Text("Always locks audio onto connected TWS / LE Audio", fontSize = 10.5.sp, color = textSecondary)
                        }
                        Switch(checked = preferBluetooth, onCheckedChange = { preferBluetooth = it }, enabled = !isConnected)
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Headphones / BT Only Guard", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                            Text("Mutes phone speaker if earbuds disconnect", fontSize = 10.5.sp, color = textSecondary)
                        }
                        Switch(checked = requireExternal, onCheckedChange = { requireExternal = it }, enabled = !isConnected)
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Focus PC Audio (Pause Other Apps)", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                            Text("Keeps YouTube/Reels from interrupting PC sound in TWS", fontSize = 10.5.sp, color = textSecondary)
                        }
                        Switch(checked = audioFocus, onCheckedChange = { audioFocus = it }, enabled = !isConnected)
                    }
                }
            }

            // Background Run Survival Card
            Surface(
                color = if (isBatteryUnrestricted) Color(0xFFECFDF5) else Color(0xFFFFFBEB),
                border = BorderStroke(1.dp, if (isBatteryUnrestricted) Color(0xFFA7F3D0) else Color(0xFFFDE68A)),
                shape = RoundedCornerShape(13.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = if (isBatteryUnrestricted) "Background Run: Unrestricted Battery OK" else "Background Run Restricted — Tap Below",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isBatteryUnrestricted) Color(0xFF065F46) else Color(0xFF92400E)
                    )
                    OutlinedButton(
                        onClick = { onRequestUnrestrictedBattery() },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, if (isBatteryUnrestricted) Color(0xFFA7F3D0) else Color(0xFFF59E0B))
                    ) {
                        Text(
                            text = if (isBatteryUnrestricted) "Battery Settings (Unrestricted OK)" else "Fix Background Run (Allow Unrestricted)",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isBatteryUnrestricted) Color(0xFF065F46) else Color(0xFF92400E)
                        )
                    }
                    Text(
                        text = "Tip: On Infinix/Xiaomi/Realme phones, also turn ON Auto-start for PulseBridge in Phone Master / Battery Manager.",
                        fontSize = 10.sp,
                        color = textSecondary
                    )
                }
            }

            // Honest Bluetooth Physics Note
            Surface(
                color = Color(0xFFF8FAFC),
                border = cardBorder,
                shape = RoundedCornerShape(11.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Bluetooth Latency Truth: PulseBridge Wi-Fi adds only ~15–25ms. Total delay depends on your earbuds' codec (SBC ~200ms · AAC ~150ms · aptX ~100ms · LE Audio LC3 ~40ms) — zero Developer Mode required.",
                    fontSize = 10.sp,
                    color = textSecondary,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Button(
            onClick = {
                if (!isConnected) {
                    val target = pcIp.trim()
                    if (target.isEmpty()) {
                        validationError = "Enter your PC's Wi-Fi IP shown in the Windows PulseBridge app."
                    } else {
                        validationError = null
                        onStartAudio(
                            ReceiverConfig(
                                pcIp = target,
                                jitterMs = jitterMs,
                                outputMode = outputMode,
                                audioFocus = audioFocus,
                                requireExternal = requireExternal,
                                preferBluetooth = preferBluetooth,
                                pcVolumePct = pcVolumePct.toInt(),
                                pcMuted = isMuted
                            )
                        )
                        isConnected = true
                    }
                } else {
                    onStopAudio()
                    isConnected = false
                }
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(13.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isConnected) Color(0xFFDC2626) else accentGreen
            )
        ) {
            Text(
                text = if (isConnected) "Stop Audio" else "Connect & Start",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
        }
    }
}
