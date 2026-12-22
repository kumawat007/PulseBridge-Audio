package com.pulsebridge.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

/**
 * PulseBridge v2.0.0 — Pure PC -> Bluetooth TWS / Headphones Foreground Service
 * Zero Shizuku, Zero Microphone, Zero Developer Mode, Zero Hidden APIs.
 */
class AudioRelayService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var deviceMonitor: AudioDeviceMonitor? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var mediaSession: MediaSession? = null
    private var plugReceiverRegistered = false

    @Volatile private var requireExternalOutput: Boolean = true
    @Volatile private var preferBluetooth: Boolean = true

    private val focusListener = AudioManager.OnAudioFocusChangeListener {
        // Keep streaming smoothly; user controls Pause/Play/Stop manually or via TWS touch controls
    }

    // Fallback headset/route broadcast per Google Oboe TechNote_Disconnect
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY ||
                intent?.action == Intent.ACTION_HEADSET_PLUG
            ) {
                applyOutputPolicy(deviceMonitor?.evaluate())
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (action == ACTION_STOP) {
            stopRelay()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pcIp = (intent?.getStringExtra(EXTRA_PC_IP) ?: prefs.getString("pc_ip", "")).orEmpty().trim()
        val controlPort = intent?.getIntExtra(EXTRA_CONTROL_PORT, 59150) ?: 59150
        val speakerPort = intent?.getIntExtra(EXTRA_SPEAKER_PORT, 59151) ?: 59151
        val rawJitter = intent?.getIntExtra(EXTRA_JITTER_MS, prefs.getInt("jitter_ms", 0))
            ?: prefs.getInt("jitter_ms", 0)
        val jitterMs = if (rawJitter <= 0) 0 else rawJitter.coerceIn(15, 100)
        val outputMode = (intent?.getIntExtra(EXTRA_OUTPUT_MODE, prefs.getInt("output_mode", 0))
            ?: prefs.getInt("output_mode", 0)).coerceIn(0, 2)
        val useAudioFocus = intent?.getBooleanExtra(EXTRA_AUDIO_FOCUS, prefs.getBoolean("audio_focus", true))
            ?: prefs.getBoolean("audio_focus", true)
        requireExternalOutput = intent?.getBooleanExtra(EXTRA_REQUIRE_EXTERNAL, prefs.getBoolean("require_external", true))
            ?: prefs.getBoolean("require_external", true)
        preferBluetooth = intent?.getBooleanExtra(EXTRA_PREFER_BT, prefs.getBoolean("prefer_bt", true))
            ?: prefs.getBoolean("prefer_bt", true)
        val pcVolumePct = (intent?.getIntExtra(EXTRA_PC_VOLUME_PCT, prefs.getFloat("pc_volume_pct", 100f).toInt())
            ?: prefs.getFloat("pc_volume_pct", 100f).toInt()).coerceIn(0, 200)
        val pcMuted = intent?.getBooleanExtra(EXTRA_PC_MUTED, false) ?: false

        val am = (audioManager ?: getSystemService(Context.AUDIO_SERVICE) as AudioManager).also {
            audioManager = it
        }

        // Feed device's optimal native sample rate & burst into Oboe DefaultStreamValues (per Oboe GettingStarted.md)
        val nativeSr = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        val nativeBurst = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 240
        NativeBridge.setDefaultStreamValues(nativeSr, nativeBurst)

        // Guarantee Bluetooth TWS stays in HD Stereo A2DP / LE Audio (never mono SCO call mode)
        runCatching {
            am.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn = false
            @Suppress("DEPRECATION")
            am.stopBluetoothSco()
        }

        ensureMediaSession("Connecting to PC...")
        ensureNotification()
        acquireLocks()
        registerNoisyReceiver()

        if (useAudioFocus) {
            requestMediaAudioFocus()
        } else {
            abandonAudioFocus()
        }

        startExternalAudioGate()
        NativeBridge.setOutputMode(outputMode)
        NativeBridge.setJitterBufferMs(jitterMs)
        NativeBridge.setVolume(pcVolumePct)
        NativeBridge.setMuted(pcMuted)
        isMutedState = pcMuted

        val started = NativeBridge.startReceiver(pcIp, controlPort, speakerPort)
        isServiceRunning = started
        if (!started) {
            abandonAudioFocus()
            releaseMediaSession()
            releaseLocks()
            unregisterNoisyReceiver()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (pcMuted) {
            setMediaSessionPlaybackState(false)
        } else {
            setMediaSessionPlaybackState(true)
        }
        applyOutputPolicy(deviceMonitor?.evaluate())
        return START_STICKY
    }

    private fun stopRelay() {
        isServiceRunning = false
        isMutedState = false
        unregisterNoisyReceiver()
        abandonAudioFocus()
        releaseMediaSession()
        releaseLocks()
        deviceMonitor?.stop()
        NativeBridge.stop()
        activeRoutedDeviceLabel = "Stopped"
    }

    private fun startExternalAudioGate() {
        if (deviceMonitor == null) {
            deviceMonitor = AudioDeviceMonitor(this).apply {
                onStatusChanged = { status -> applyOutputPolicy(status) }
            }
        }
        val initial = deviceMonitor?.evaluate()
        applyOutputPolicy(initial)
        deviceMonitor?.start()
    }

    private fun applyOutputPolicy(status: ExternalAudioStatus?) {
        val btDev = status?.bluetoothDevice
        val targetDev = when {
            preferBluetooth && btDev != null -> btDev
            status?.deviceInfo != null -> status.deviceInfo
            else -> null
        }

        val allowed = !requireExternalOutput || (status?.isConnected == true)
        // Steer explicitly only when Bluetooth is connected; otherwise let Android pick active headset natively
        val isBt = status?.hasBluetooth == true
        val explicitId = if (targetDev != null && isBt) targetDev.id else 0
        NativeBridge.setActiveOutputIsBluetooth(isBt)
        NativeBridge.setExternalOutputAllowed(allowed, explicitId)

        activeRoutedDeviceLabel = when {
            targetDev != null -> status?.bluetoothLabel?.takeIf { targetDev == btDev }
                ?: status?.deviceLabel
                ?: "Bluetooth / Headset"
            !requireExternalOutput -> "Phone Speaker (Guard Off)"
            else -> "Waiting for TWS / Headphones"
        }
        updateMediaSessionSubtitle(activeRoutedDeviceLabel)
    }

    private fun registerNoisyReceiver() {
        if (plugReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            addAction(Intent.ACTION_HEADSET_PLUG)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(noisyReceiver, filter)
            }
            plugReceiverRegistered = true
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!plugReceiverRegistered) return
        runCatching { unregisterReceiver(noisyReceiver) }
        plugReceiverRegistered = false
    }

    private fun requestMediaAudioFocus() {
        val am = (audioManager ?: getSystemService(Context.AUDIO_SERVICE) as AudioManager).also {
            audioManager = it
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        audioFocusRequest = req
        am.requestAudioFocus(req)
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
        audioFocusRequest = null
    }

    private fun setMediaSessionPlaybackState(playing: Boolean) {
        val session = mediaSession ?: return
        val state = PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_STOP or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY)
            .setState(
                if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                1.0f
            )
            .build()
        session.setPlaybackState(state)
    }

    private fun ensureMediaSession(subtitle: String) {
        val session = mediaSession ?: MediaSession(this, "PulseBridgeV2Session").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    NativeBridge.setMuted(false)
                    isMutedState = false
                    setMediaSessionPlaybackState(true)
                    updateMediaSessionSubtitle(activeRoutedDeviceLabel)
                }

                override fun onPause() {
                    NativeBridge.setMuted(true)
                    isMutedState = true
                    setMediaSessionPlaybackState(false)
                    updateMediaSessionSubtitle("Paused (Tap Play / TWS to resume)")
                }

                override fun onStop() {
                    stopRelay()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            })
            mediaSession = this
        }
        setMediaSessionPlaybackState(true)
        updateMediaSessionSubtitle(subtitle)
        session.isActive = true
    }

    private fun updateMediaSessionSubtitle(subtitle: String) {
        val session = mediaSession ?: return
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "PulseBridge v2 HD+")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
            .build()
        session.setMetadata(metadata)
    }

    private fun releaseMediaSession() {
        runCatching {
            mediaSession?.isActive = false
            mediaSession?.release()
        }
        mediaSession = null
    }

    private fun ensureNotification() {
        val channelId = "pulsebridge_v2_playback"
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            channelId,
            "PulseBridge v2 Playback",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Keeps PC audio streaming cleanly to Bluetooth TWS with screen off"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)

        val openPending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this,
            1,
            Intent(this, AudioRelayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_pause),
            "Stop",
            stopPending
        ).build()

        val builder = Notification.Builder(this, channelId)
            .setContentTitle("PulseBridge v2 HD+")
            .setContentText("PC Audio → Bluetooth TWS")
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentIntent(openPending)
            .addAction(stopAction)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        mediaSession?.sessionToken?.let { token ->
            builder.style = Notification.MediaStyle()
                .setMediaSession(token)
                .setShowActionsInCompactView(0)
        }

        val serviceTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(this, 201, builder.build(), serviceTypes)
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PulseBridgeV2::AudioLock").apply {
                setReferenceCounted(false)
                acquire(24 * 60 * 60 * 1000L)
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lockType = if (Build.VERSION.SDK_INT >= 29) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(lockType, "PulseBridgeV2::LowLatencyWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep streaming alive when user swipes app from Recents
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopRelay()
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val PREFS_NAME = "pulsebridge_v2_prefs"

        @Volatile var isServiceRunning: Boolean = false
        @Volatile var isMutedState: Boolean = false
        @Volatile var activeRoutedDeviceLabel: String = "Idle"

        const val ACTION_START = "com.pulsebridge.v2.START"
        const val ACTION_STOP = "com.pulsebridge.v2.STOP"
        const val EXTRA_PC_IP = "pc_ip"
        const val EXTRA_CONTROL_PORT = "control_port"
        const val EXTRA_SPEAKER_PORT = "speaker_port"
        const val EXTRA_JITTER_MS = "jitter_ms"
        const val EXTRA_OUTPUT_MODE = "output_mode"
        const val EXTRA_AUDIO_FOCUS = "audio_focus"
        const val EXTRA_REQUIRE_EXTERNAL = "require_external"
        const val EXTRA_PREFER_BT = "prefer_bt"
        const val EXTRA_PC_VOLUME_PCT = "pc_volume_pct"
        const val EXTRA_PC_MUTED = "pc_muted"

        const val CMD_WIN_BRIDGE_VOL = 1
        const val CMD_WIN_BRIDGE_MUTE = 2

        private val controlExecutor = Executors.newSingleThreadExecutor()

        fun sendRemoteControl(pcIp: String, port: Int, cmd: Int, value: Int) {
            val cleanIp = pcIp.trim()
            if (cleanIp.isEmpty()) return
            controlExecutor.execute {
                runCatching {
                    val buf = ByteArray(13)
                    buf[0] = 0x42.toByte() // MAGIC 0x5042 little-endian ('P''B')
                    buf[1] = 0x50.toByte()
                    buf[10] = 0x04.toByte() // FLAG_CONTROL
                    buf[11] = cmd.coerceIn(0, 255).toByte()
                    buf[12] = value.coerceIn(0, 255).toByte()
                    val addr = InetAddress.getByName(cleanIp)
                    DatagramSocket().use { sock ->
                        sock.send(DatagramPacket(buf, buf.size, addr, port))
                    }
                }
            }
        }
    }
}
