package com.pulsebridge.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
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
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.PI
import kotlin.math.sin

data class BridgeLaunchConfig(
    val mode: String,
    val pcIp: String,
    val engine: String,
    val jitterMs: Int,
    val audioFocus: Boolean,
    val requireExternalOutput: Boolean,
    val lockExternalOutput: Boolean,
    val shizukuIsolate: Boolean,
    val shizukuForceSpeaker: Boolean,
    val outputTarget: String,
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
    private val hwVolKeyTargetState = mutableStateOf("phone")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val startupPrefs = getSharedPreferences("pulsebridge_prefs", Context.MODE_PRIVATE)
        pcVolumeState.floatValue = startupPrefs.getFloat("pc_volume_pct", 100f).coerceIn(0f, 200f)
        hwVolKeyTargetState.value = startupPrefs.getString("hw_vol_key_target", "phone") ?: "phone"
        batteryUnrestrictedState.value = isBatteryOptimizationIgnored()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("L") }
        }

        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }

        deviceMonitor = AudioDeviceMonitor(this)

        setContent {
            var extStatus by remember {
                mutableStateOf(deviceMonitor?.evaluate() ?: ExternalAudioStatus(false, null, 0))
            }
            var shizukuState by remember {
                mutableStateOf(ShizukuAudioRouter.refreshStatus())
            }

            DisposableEffect(Unit) {
                deviceMonitor?.onStatusChanged = { status ->
                    runOnUiThread { extStatus = status }
                }
                deviceMonitor?.start()
                ShizukuAudioRouter.setStateListener(this@MainActivity) { next ->
                    runOnUiThread { shizukuState = next }
                }
                onDispose {
                    ShizukuAudioRouter.setStateListener(null, null)
                    deviceMonitor?.stop()
                }
            }

            PulseBridgeSimpleScreen(
                phoneIp = getLocalIpv4Address(),
                externalStatus = extStatus,
                shizukuState = shizukuState,
                isBatteryUnrestricted = batteryUnrestrictedState.value,
                pcVolumePct = pcVolumeState.floatValue,
                onPcVolumeChange = { nextVol ->
                    val clamped = nextVol.coerceIn(0f, 200f)
                    pcVolumeState.floatValue = clamped
                    NativeBridge.setVolume(clamped.toInt())
                },
                hwVolKeyTarget = hwVolKeyTargetState.value,
                onHwVolKeyTargetChange = { nextTarget ->
                    hwVolKeyTargetState.value = nextTarget
                    getSharedPreferences("pulsebridge_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putString("hw_vol_key_target", nextTarget)
                        .apply()
                },
                onSetOtherAppsVolume = { pct ->
                    ShizukuAudioRouter.setOtherAppsVolume(this@MainActivity, pct)
                },
                onRequestUnrestrictedBattery = { requestUnrestrictedBatteryOptimization() },
                onRefreshShizuku = {
                    val s = ShizukuAudioRouter.refreshStatus()
                    if (s.shizukuRunning && !s.permissionGranted) {
                        ShizukuAudioRouter.requestPermission()
                    }
                    ShizukuAudioRouter.refreshStatus()
                },
                onTestShizukuIsolation = { forceMtk ->
                    ShizukuAudioRouter.applySpeakerIsolation(this@MainActivity, forceMediaSpeaker = forceMtk)
                },
                onClearShizukuLocks = {
                    ShizukuAudioRouter.clearSpeakerIsolation(this@MainActivity)
                    ShizukuAudioRouter.clearOtherAppsVolume(this@MainActivity)
                },
                onTestMediaProbeTone = { onDone ->
                    playSystemMediaProbeTone(onDone)
                },
                onDiscover = { onFound -> startNsdDiscovery(onFound) },
                onStartAudio = { cfg ->
                    val intent = Intent(this, AudioRelayService::class.java).apply {
                        action = AudioRelayService.ACTION_START
                        putExtra(AudioRelayService.EXTRA_MODE, cfg.mode)
                        putExtra(AudioRelayService.EXTRA_PC_IP, cfg.pcIp)
                        putExtra(AudioRelayService.EXTRA_ENGINE, cfg.engine)
                        putExtra(AudioRelayService.EXTRA_JITTER_MS, cfg.jitterMs)
                        putExtra(AudioRelayService.EXTRA_AUDIO_FOCUS, cfg.audioFocus)
                        putExtra(AudioRelayService.EXTRA_REQUIRE_EXTERNAL, cfg.requireExternalOutput)
                        putExtra(AudioRelayService.EXTRA_LOCK_EXTERNAL_OUTPUT, cfg.lockExternalOutput)
                        putExtra(AudioRelayService.EXTRA_SHIZUKU_ISOLATE, cfg.shizukuIsolate)
                        putExtra(AudioRelayService.EXTRA_SHIZUKU_FORCE_SPEAKER, cfg.shizukuForceSpeaker)
                        putExtra(AudioRelayService.EXTRA_OUTPUT_TARGET, cfg.outputTarget)
                        putExtra(AudioRelayService.EXTRA_PC_VOLUME_PCT, cfg.pcVolumePct)
                        putExtra(AudioRelayService.EXTRA_PC_MUTED, cfg.pcMuted)
                    }
                    startForegroundService(intent)
                },
                onStopAudio = {
                    val intent = Intent(this, AudioRelayService::class.java).apply {
                        action = AudioRelayService.ACTION_STOP
                    }
                    startService(intent)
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
                multicastLock = wm.createMulticastLock("PulseBridge::MdnsDiscovery").apply {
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

    private fun playSystemMediaProbeTone(onResult: (String) -> Unit) {
        Thread {
            val res = runCatching {
                val sr = 48000
                val frames = sr / 3 // ~0.33s tone on OS default media route (same path YouTube uses)
                val samples = ShortArray(frames * 2)
                for (i in 0 until frames) {
                    val env = if (i < 600) i / 600f else if (i > frames - 1200) (frames - i) / 1200f else 1f
                    val v = (sin(2.0 * PI * 528.0 * i / sr) * 7000.0 * env).toInt().toShort()
                    samples[i * 2] = v
                    samples[i * 2 + 1] = v
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sr)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(samples.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(samples, 0, samples.size)
                track.play()
                Thread.sleep(380)
                val dev = track.routedDevice
                val label = when {
                    dev == null -> "Unknown output"
                    dev.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone Speaker (Speaker Works)"
                    else -> "${dev.productName ?: "External"} (Type #${dev.type})"
                }
                track.stop()
                track.release()
                "Beep played on: $label"
            }.getOrElse { "Beep error: ${it.message}" }
            runOnUiThread { onResult(res) }
        }.start()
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
        val started = runCatching {
            startActivity(direct)
            true
        }.getOrDefault(false)
        if (!started) {
            val fallback = runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                true
            }.getOrDefault(false)
            if (!fallback) {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        batteryUnrestrictedState.value = isBatteryOptimizationIgnored()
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
                getSharedPreferences("pulsebridge_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putFloat("pc_volume_pct", next)
                    .apply()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        discoveryListener?.let { runCatching { nsdManager?.stopServiceDiscovery(it) } }
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        if (!AudioRelayService.isServiceRunning) {
            ShizukuAudioRouter.unbindIfNeeded()
        }
        super.onDestroy()
    }
}

@Composable
fun PulseBridgeSimpleScreen(
    phoneIp: String,
    externalStatus: ExternalAudioStatus,
    shizukuState: ShizukuUiState,
    isBatteryUnrestricted: Boolean,
    pcVolumePct: Float,
    onPcVolumeChange: (Float) -> Unit,
    hwVolKeyTarget: String,
    onHwVolKeyTargetChange: (String) -> Unit,
    onSetOtherAppsVolume: (Int) -> Unit,
    onRequestUnrestrictedBattery: () -> Unit,
    onRefreshShizuku: () -> ShizukuUiState,
    onTestShizukuIsolation: (Boolean) -> Unit,
    onClearShizukuLocks: () -> Unit,
    onTestMediaProbeTone: ((String) -> Unit) -> Unit,
    onDiscover: ((String, String) -> Unit) -> Unit,
    onStartAudio: (BridgeLaunchConfig) -> Unit,
    onStopAudio: () -> Unit
) {
    val bgCanvas = Color(0xFFF6F8FB)
    val cardBorder = BorderStroke(1.dp, Color(0xFFE2E8F0))
    val textPrimary = Color(0xFF0F172A)
    val textSecondary = Color(0xFF475569)
    val accentBlue = Color(0xFF0284C7)
    val accentGreen = Color(0xFF059669)

    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("pulsebridge_prefs", Context.MODE_PRIVATE) }

    var mode by remember { mutableStateOf(prefs.getString("mode", "speaker") ?: "speaker") }
    var engine by remember { mutableStateOf(prefs.getString("engine", "audiotrack") ?: "audiotrack") }
    var jitterMs by remember { mutableIntStateOf(prefs.getInt("jitter_ms", 30)) }
    var audioFocus by remember { mutableStateOf(prefs.getBoolean("audio_focus", false)) }
    var requireExternal by remember { mutableStateOf(prefs.getBoolean("require_external", true)) }
    var lockExternalOutput by remember { mutableStateOf(prefs.getBoolean("lock_external_output", true)) }
    var outputTarget by remember { mutableStateOf(prefs.getString("output_target", "auto") ?: "auto") }
    var userTouchedShizuku by remember { mutableStateOf(prefs.getBoolean("user_touched_shizuku", false)) }
    var shizukuIsolate by remember {
        mutableStateOf(
            if (prefs.contains("shizuku_isolate")) {
                prefs.getBoolean("shizuku_isolate", false) && outputTarget != "aux"
            } else {
                shizukuState.shizukuRunning && externalStatus.hasBluetooth && outputTarget != "aux"
            }
        )
    }
    var shizukuForceSpeaker by remember { mutableStateOf(prefs.getBoolean("shizuku_force_speaker", false)) }
    var beepResult by remember { mutableStateOf<String?>(null) }
    var routedLabel by remember { mutableStateOf(AudioRelayService.activeRoutedDeviceLabel) }

    LaunchedEffect(shizukuState.shizukuRunning, shizukuState.permissionGranted, externalStatus.hasBluetooth, outputTarget) {
        if (!userTouchedShizuku) {
            shizukuIsolate = shizukuState.shizukuRunning && externalStatus.hasBluetooth && outputTarget != "aux"
        }
    }

    var pcIp by remember { mutableStateOf(prefs.getString("pc_ip", "") ?: "") }
    val audioMgr = remember { ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val sysMaxVol = remember { audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var sysMediaPct by remember {
        mutableFloatStateOf((audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / sysMaxVol).coerceIn(0f, 100f))
    }
    var draggingSysVol by remember { mutableStateOf(false) }
    var phoneAppsVolume by remember { mutableFloatStateOf(shizukuState.otherAppsVolumePct.toFloat()) }
    var lastSentAppsVol by remember { mutableIntStateOf(phoneAppsVolume.toInt()) }
    var winRemoteVolume by remember { mutableFloatStateOf(prefs.getFloat("win_remote_volume_pct", 100f).coerceIn(0f, 150f)) }
    var lastSentWinVol by remember { mutableIntStateOf(winRemoteVolume.toInt()) }

    LaunchedEffect(
        mode, engine, jitterMs, audioFocus, requireExternal,
        lockExternalOutput, outputTarget, shizukuIsolate, userTouchedShizuku,
        shizukuForceSpeaker, pcIp, pcVolumePct, winRemoteVolume
    ) {
        prefs.edit()
            .putString("mode", mode)
            .putString("engine", engine)
            .putInt("jitter_ms", jitterMs)
            .putBoolean("audio_focus", audioFocus)
            .putBoolean("require_external", requireExternal)
            .putBoolean("lock_external_output", lockExternalOutput)
            .putString("output_target", outputTarget)
            .putBoolean("shizuku_isolate", shizukuIsolate)
            .putBoolean("user_touched_shizuku", userTouchedShizuku)
            .putBoolean("shizuku_force_speaker", shizukuForceSpeaker)
            .putString("pc_ip", pcIp)
            .putFloat("pc_volume_pct", pcVolumePct)
            .putFloat("win_remote_volume_pct", winRemoteVolume)
            .apply()
    }
    var foundPcName by remember { mutableStateOf<String?>(null) }
    var foundPcIp by remember { mutableStateOf<String?>(null) }
    var isConnected by remember { mutableStateOf(NativeBridge.isRunning()) }
    var isMuted by remember { mutableStateOf(false) }
    var levelPct by remember { mutableIntStateOf(0) }
    var rxPackets by remember { mutableIntStateOf(0) }
    var txPackets by remember { mutableIntStateOf(0) }
    var validationError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        onDiscover { name, ip ->
            foundPcName = name
            foundPcIp = ip
            if (pcIp.isBlank()) pcIp = ip
        }
        while (true) {
            val running = NativeBridge.isRunning()
            isConnected = running || AudioRelayService.isServiceRunning
            if (isConnected) {
                isMuted = AudioRelayService.isMutedState
            }
            levelPct = if (running) NativeBridge.getLevelPercent() else 0
            rxPackets = if (running) NativeBridge.getRxPackets() else 0
            txPackets = if (running) NativeBridge.getTxPackets() else 0
            routedLabel = AudioRelayService.activeRoutedDeviceLabel
            if (!draggingSysVol) {
                sysMediaPct = (audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / sysMaxVol).coerceIn(0f, 100f)
            }
            delay(150)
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
            Text("PulseBridge HD+", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = textPrimary)
            Text(
                text = when {
                    isConnected -> "Connected · Streaming HD+ Audio"
                    !externalStatus.isConnected && requireExternal -> "Connect Headphones / TWS / AUX to hear PC audio"
                    else -> "PC Audio → Headphones / TWS / Bluetooth"
                },
                fontSize = 13.sp,
                color = when {
                    isConnected -> accentGreen
                    !externalStatus.isConnected && requireExternal -> Color(0xFFB45309)
                    else -> textSecondary
                }
            )

            // Mode Picker (PC->Headphones HD+ prevents Bluetooth A2DP from dropping to mono SCO!)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    "speaker" to "PC Audio (HD+)",
                    "both" to "Two-Way",
                    "mic" to "Mic Only"
                ).forEach { (key, label) ->
                    val selected = mode == key
                    Surface(
                        color = if (selected) Color(0xFF0F172A) else Color.White,
                        border = cardBorder,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .clickable(enabled = !isConnected) { mode = key }
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (selected) Color.White else textSecondary
                            )
                        }
                    }
                }
            }

            Surface(
                color = Color(0xFFF0F9FF),
                border = BorderStroke(1.dp, Color(0xFFBAE6FD)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(11.dp)) {
                    Text(
                        text = "Phone Wi-Fi IP: $phoneIp",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF0369A1)
                    )
                    Text(
                        text = "Auto-paired to Windows PC when you tap Connect & Start",
                        fontSize = 11.sp,
                        color = textSecondary
                    )
                }
            }

            Surface(
                color = if (externalStatus.isConnected || !requireExternal) Color(0xFFECFDF5) else Color(0xFFFFFBEB),
                border = BorderStroke(
                    1.dp,
                    if (externalStatus.isConnected || !requireExternal) Color(0xFFA7F3D0) else Color(0xFFFDE68A)
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = when {
                            externalStatus.isConnected -> "Headset Ready: ${externalStatus.deviceLabel}"
                            !requireExternal -> "Speaker Guard Off · Playing on current system/Shizuku output"
                            else -> "Phone speaker muted · Plug in 3.5mm AUX or connect Bluetooth/TWS"
                        },
                        color = if (externalStatus.isConnected || !requireExternal) Color(0xFF065F46) else Color(0xFF92400E),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "3.5mm AUX: ${externalStatus.wiredAuxLabel ?: "Not connected"} · BT/TWS: ${externalStatus.bluetoothLabel ?: "Not connected"}",
                        color = textSecondary,
                        fontSize = 10.5.sp
                    )
                }
            }

            // Explicit Output Device Selector: Auto / 3.5mm AUX / Bluetooth TWS / Dual AUX+BT
            Surface(
                color = Color.White,
                border = cardBorder,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("PC Output Destination (On Phone)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        listOf(
                            "auto" to "Auto",
                            "aux" to "3.5mm AUX",
                            "bt" to "BT / TWS",
                            "dual" to "Dual AUX+BT"
                        ).forEach { (key, label) ->
                            val selected = outputTarget == key
                            Surface(
                                color = if (selected) Color(0xFFE0F2FE) else Color(0xFFF8FAFC),
                                border = BorderStroke(1.dp, if (selected) accentBlue else Color(0xFFE2E8F0)),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable(enabled = !isConnected) {
                                        outputTarget = key
                                        if (key != "auto") lockExternalOutput = true
                                        if (key == "aux") {
                                            shizukuIsolate = false
                                            shizukuForceSpeaker = false
                                            onClearShizukuLocks()
                                        }
                                    }
                            ) {
                                Box(modifier = Modifier.padding(vertical = 7.dp, horizontal = 2.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = label,
                                        fontSize = 10.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) Color(0xFF0369A1) else textSecondary
                                    )
                                }
                            }
                        }
                    }
                    if (outputTarget == "dual") {
                        Text(
                            text = "Dual tries BT + 3.5mm AUX together via Shizuku combined routing & dual AudioTracks (depends on phone HAL support).",
                            fontSize = 10.sp,
                            color = textSecondary
                        )
                    }
                }
            }

            Surface(
                color = Color.White,
                border = cardBorder,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    if (foundPcName != null && foundPcIp != null) {
                        Text(
                            text = "Tap to use PC: $foundPcName ($foundPcIp)",
                            color = accentBlue,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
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
                        Text(text = validationError!!, color = Color(0xFFB91C1C), fontSize = 12.sp)
                    }

                    LinearProgressIndicator(
                        progress = { (levelPct / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(8.dp),
                        color = accentGreen,
                        trackColor = Color(0xFFE2E8F0)
                    )

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("PC audio rx: $rxPackets pkts", fontSize = 11.sp, color = textSecondary)
                        Text("Mic tx: $txPackets pkts", fontSize = 11.sp, color = textSecondary)
                    }
                }
            }

            // Dual Independent PC + Phone Volume Mixer Card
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
                        Text("PC & Phone Volume Mixer", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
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

                    // 1. Independent PC Audio Volume (0% - 200%)
                    Column {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("PC Audio Volume (Headphones)", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                            Text("${pcVolumePct.toInt()}%", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = accentGreen)
                        }
                        Slider(
                            value = pcVolumePct,
                            onValueChange = { onPcVolumeChange(it) },
                            valueRange = 0f..200f,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    // 2. Independent Phone Apps Volume (Shizuku PlayerProxy: YouTube / Reels / Other Apps)
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Phone Apps Vol (YouTube/Reels)", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Surface(
                                    color = if (phoneAppsVolume <= 1f) Color(0xFFFEF3C7) else Color(0xFFF8FAFC),
                                    border = cardBorder,
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier.clickable {
                                        val next = if (phoneAppsVolume <= 1f) 100f else 0f
                                        phoneAppsVolume = next
                                        lastSentAppsVol = next.toInt()
                                        onSetOtherAppsVolume(next.toInt())
                                    }
                                ) {
                                    Text(
                                        text = if (phoneAppsVolume <= 1f) "Unmute Apps" else "Mute Apps",
                                        fontSize = 10.sp,
                                        color = textPrimary,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                    )
                                }
                                Text("${phoneAppsVolume.toInt()}%", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = accentBlue)
                            }
                        }
                        Slider(
                            value = phoneAppsVolume,
                            onValueChange = { next ->
                                phoneAppsVolume = next
                                val nextInt = next.toInt()
                                if (kotlin.math.abs(nextInt - lastSentAppsVol) >= 4) {
                                    lastSentAppsVol = nextInt
                                    onSetOtherAppsVolume(nextInt)
                                }
                            },
                            onValueChangeFinished = {
                                val fin = phoneAppsVolume.toInt()
                                lastSentAppsVol = fin
                                onSetOtherAppsVolume(fin)
                            },
                            valueRange = 0f..100f,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = if (shizukuState.shizukuRunning && shizukuState.permissionGranted) {
                                "Shizuku: ${shizukuState.otherAppsVolStatus}"
                            } else {
                                "Requires Shizuku running to mute/scale YouTube independently (especially useful on 3.5mm AUX)"
                            },
                            fontSize = 10.sp,
                            color = textSecondary
                        )
                    }

                    // 3. Remote Windows PC Bridge TX Volume (over UDP FLAG_CONTROL)
                    Column {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Windows PC Bridge Vol (Remote)", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                            Text(
                                text = if (pcIp.isNotBlank()) "${winRemoteVolume.toInt()}%" else "Enter PC IP",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textSecondary
                            )
                        }
                        Slider(
                            value = winRemoteVolume,
                            enabled = pcIp.isNotBlank(),
                            onValueChange = { next ->
                                winRemoteVolume = next
                                val v = next.toInt()
                                if (kotlin.math.abs(v - lastSentWinVol) >= 3) {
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

                    // 4. Phone System Media Volume (STREAM_MUSIC) + Physical Vol Key Mode
                    Column {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Phone System Media (Master)", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = textPrimary)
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
                        Text("Vol Buttons Control:", fontSize = 10.5.sp, color = textSecondary)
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

            // Audio Engine & Shizuku Separate App Sound Settings
            Surface(
                color = Color.White,
                border = cardBorder,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("HD+ Output & Shizuku Routing", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            "audiotrack" to "HD+ AudioTrack (Shizuku/TWS)",
                            "oboe" to "C++ Oboe (Low Latency)"
                        ).forEach { (key, label) ->
                            val selected = engine == key
                            Surface(
                                color = if (selected) Color(0xFFE0F2FE) else Color(0xFFF8FAFC),
                                border = BorderStroke(1.dp, if (selected) accentBlue else Color(0xFFE2E8F0)),
                                shape = RoundedCornerShape(9.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable(enabled = !isConnected) { engine = key }
                            ) {
                                Box(modifier = Modifier.padding(8.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = label,
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) Color(0xFF0369A1) else textSecondary
                                    )
                                }
                            }
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            15 to "15ms Low",
                            30 to "30ms HD+",
                            50 to "50ms BT Stable"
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
                                    }
                            ) {
                                Box(modifier = Modifier.padding(vertical = 7.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = label,
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) Color(0xFF065F46) else textSecondary
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Lock Output -> Headphones / TWS", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                            Text(
                                text = if (isConnected) "Active Route: $routedLabel" else "Keeps PC audio on BT/Wired even when phone media uses Speaker",
                                fontSize = 10.5.sp,
                                color = if (isConnected) accentGreen else textSecondary
                            )
                        }
                        Switch(checked = lockExternalOutput, onCheckedChange = { lockExternalOutput = it }, enabled = !isConnected)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Isolate YouTube/Phone -> Speaker (Shizuku)", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                            Text(
                                text = shizukuState.statusMessage,
                                fontSize = 10.5.sp,
                                color = if (shizukuState.isolatedActive) accentGreen else if (shizukuState.shizukuRunning) Color(0xFF0369A1) else Color(0xFFB45309)
                            )
                        }
                        Switch(
                            checked = shizukuIsolate,
                            onCheckedChange = { next ->
                                userTouchedShizuku = true
                                if (next) {
                                    val st = onRefreshShizuku()
                                    if (st.shizukuRunning) shizukuIsolate = true
                                } else {
                                    shizukuIsolate = false
                                    shizukuForceSpeaker = false
                                }
                            },
                            enabled = !isConnected
                        )
                    }

                    if (shizukuIsolate) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Infinix / MTK Force Speaker (BT Only)", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                                Text(
                                    text = if (externalStatus.hasWiredAnalog && !externalStatus.hasBluetooth) {
                                        "Disabled on 3.5mm AUX (use BT TWS for split routing)"
                                    } else {
                                        "Enable if YouTube ignores Shizuku on Bluetooth TWS"
                                    },
                                    fontSize = 10.5.sp,
                                    color = textSecondary
                                )
                            }
                            Switch(
                                checked = shizukuForceSpeaker && externalStatus.hasBluetooth,
                                onCheckedChange = { shizukuForceSpeaker = it },
                                enabled = !isConnected && externalStatus.hasBluetooth
                            )
                        }
                    }

                    if (externalStatus.hasWiredAnalog && !externalStatus.hasBluetooth) {
                        Surface(
                            color = Color(0xFFFFFBEB),
                            border = BorderStroke(1.dp, Color(0xFFFDE68A)),
                            shape = RoundedCornerShape(9.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "3.5mm AUX Split Limit (Infinix/MediaTek): Wired jack shares 1 HAL primary path with Phone Speaker, so OS cannot send App A only to Speaker + PC only to AUX. Use Bluetooth TWS for Speaker split, OR mute/lower Phone Apps Volume above while on 3.5mm AUX.",
                                fontSize = 10.5.sp,
                                color = Color(0xFF92400E),
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }

                    Surface(
                        color = Color(0xFFF8FAFC),
                        border = BorderStroke(1.dp, Color(0xFFE2E8F0)),
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("OS Media Route: ${shizukuState.mediaRouteProbe}", fontSize = 10.5.sp, color = textPrimary)
                            Text("PulseBridge Route: $routedLabel", fontSize = 10.5.sp, color = textSecondary)
                            if (beepResult != null) {
                                Text(beepResult!!, fontSize = 10.5.sp, fontWeight = FontWeight.Medium, color = accentBlue)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(
                                    onClick = { onTestShizukuIsolation(shizukuForceSpeaker && externalStatus.hasBluetooth) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp),
                                    border = cardBorder
                                ) {
                                    Text("Apply & Check", fontSize = 10.5.sp, color = textPrimary)
                                }
                                OutlinedButton(
                                    onClick = {
                                        onClearShizukuLocks()
                                        phoneAppsVolume = 100f
                                        lastSentAppsVol = 100
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp),
                                    border = cardBorder
                                ) {
                                    Text("Reset Locks", fontSize = 10.5.sp, color = Color(0xFFB45309))
                                }
                                OutlinedButton(
                                    onClick = { onTestMediaProbeTone { beepResult = it } },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp),
                                    border = cardBorder
                                ) {
                                    Text("Beep Test", fontSize = 10.5.sp, color = accentBlue)
                                }
                            }
                        }
                    }

                    if (shizukuState.shizukuRunning && !shizukuState.permissionGranted) {
                        OutlinedButton(
                            onClick = { onRefreshShizuku() },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(9.dp),
                            border = cardBorder
                        ) {
                            Text("Grant Shizuku Permission", fontSize = 12.sp, color = accentBlue)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Headphones / BT Only Guard", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                            Text("Mutes built-in speaker if headset unplugs", fontSize = 10.5.sp, color = textSecondary)
                        }
                        Switch(checked = requireExternal, onCheckedChange = { requireExternal = it }, enabled = !isConnected)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-Pause Phone Media", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                            Text("Off = allows YouTube on Speaker + PC in TWS", fontSize = 10.5.sp, color = textSecondary)
                        }
                        Switch(checked = audioFocus, onCheckedChange = { audioFocus = it }, enabled = !isConnected)
                    }
                }
            }

            // Background Survival & Infinix XOS Battery Exemption Card
            Surface(
                color = if (isBatteryUnrestricted) Color(0xFFECFDF5) else Color(0xFFFFFBEB),
                border = BorderStroke(
                    1.dp,
                    if (isBatteryUnrestricted) Color(0xFFA7F3D0) else Color(0xFFFDE68A)
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (isBatteryUnrestricted) {
                            "Background Run: Unrestricted Battery Active"
                        } else {
                            "Background Run Restricted — Tap Below!"
                        },
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isBatteryUnrestricted) Color(0xFF065F46) else Color(0xFF92400E)
                    )
                    Text(
                        text = if (isBatteryUnrestricted) {
                            "MediaSession + WakeLock + WiFiLock keep PC audio streaming cleanly with screen off or app minimized."
                        } else {
                            "Android/Infinix XOS battery saver can freeze audio when switching apps or locking screen."
                        },
                        fontSize = 10.5.sp,
                        color = textSecondary
                    )
                    OutlinedButton(
                        onClick = { onRequestUnrestrictedBattery() },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, if (isBatteryUnrestricted) Color(0xFFA7F3D0) else Color(0xFFF59E0B))
                    ) {
                        Text(
                            text = if (isBatteryUnrestricted) "Battery Settings (Unrestricted OK)" else "Fix Background Run (Allow Unrestricted Battery)",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isBatteryUnrestricted) Color(0xFF065F46) else Color(0xFF92400E)
                        )
                    }
                    Text(
                        text = "Infinix XOS tip: Also enable Phone Master -> Toolbox -> Auto-start -> PulseBridge, and lock the app card in Recents.",
                        fontSize = 10.sp,
                        color = textSecondary
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (isConnected) {
                OutlinedButton(
                    onClick = {
                        isMuted = !isMuted
                        AudioRelayService.isMutedState = isMuted
                        NativeBridge.setMuted(isMuted)
                    },
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = cardBorder
                ) {
                    Text(if (isMuted) "Unmute Audio" else "Mute Audio", color = textPrimary)
                }
            }

            Button(
                onClick = {
                    if (!isConnected) {
                        val target = pcIp.trim()
                        if (target.isEmpty()) {
                            validationError = "Enter your PC's Wi-Fi IP shown in the Windows PulseBridge app."
                        } else {
                            validationError = null
                            onStartAudio(
                                BridgeLaunchConfig(
                                    mode = mode,
                                    pcIp = target,
                                    engine = engine,
                                    jitterMs = jitterMs,
                                    audioFocus = audioFocus,
                                    requireExternalOutput = requireExternal,
                                    lockExternalOutput = lockExternalOutput,
                                    shizukuIsolate = shizukuIsolate,
                                    shizukuForceSpeaker = shizukuForceSpeaker && externalStatus.hasBluetooth,
                                    outputTarget = outputTarget,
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
}
