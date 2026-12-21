package com.pulsebridge.audio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AudioRelayService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var deviceMonitor: AudioDeviceMonitor? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private var audioTrack: AudioTrack? = null
    private var secondaryAudioTrack: AudioTrack? = null
    private var trackThread: Thread? = null
    private var mediaSession: MediaSession? = null
    private val trackRunning = AtomicBoolean(false)
    @Volatile private var requireExternalOutput: Boolean = true
    @Volatile private var lockExternalOutput: Boolean = true
    @Volatile private var shizukuIsolateEnabled: Boolean = false
    @Volatile private var shizukuForceSpeaker: Boolean = false
    @Volatile private var outputTarget: String = "auto"
    @Volatile private var preferredDeviceId: Int = 0
    @Volatile private var btIsolationApplied: Boolean = false

    private val routingListener = AudioRouting.OnRoutingChangedListener { router ->
        val dev = router.routedDevice
        if (dev != null) {
            activeRoutedDeviceLabel = dev.productName?.toString()?.takeIf { it.isNotBlank() }
                ?: "Device #${dev.type}"
            updateMediaSessionSubtitle(activeRoutedDeviceLabel)
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener {
        // Keep streaming PC audio smoothly; user controls Stop manually
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (action == ACTION_STOP) {
            stopRelay()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val prefs = getSharedPreferences("pulsebridge_prefs", Context.MODE_PRIVATE)
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: (prefs.getString("mode", "speaker") ?: "speaker")
        val pcIp = (intent?.getStringExtra(EXTRA_PC_IP) ?: prefs.getString("pc_ip", "")).orEmpty().trim()
        val micPort = intent?.getIntExtra(EXTRA_MIC_PORT, 59150) ?: 59150
        val speakerPort = intent?.getIntExtra(EXTRA_SPEAKER_PORT, 59151) ?: 59151
        val engine = intent?.getStringExtra(EXTRA_ENGINE) ?: (prefs.getString("engine", "audiotrack") ?: "audiotrack")
        val jitterMs = intent?.getIntExtra(EXTRA_JITTER_MS, prefs.getInt("jitter_ms", 30)) ?: prefs.getInt("jitter_ms", 30)
        val useAudioFocus = intent?.getBooleanExtra(EXTRA_AUDIO_FOCUS, prefs.getBoolean("audio_focus", false))
            ?: prefs.getBoolean("audio_focus", false)
        requireExternalOutput = intent?.getBooleanExtra(EXTRA_REQUIRE_EXTERNAL, prefs.getBoolean("require_external", true))
            ?: prefs.getBoolean("require_external", true)
        lockExternalOutput = intent?.getBooleanExtra(EXTRA_LOCK_EXTERNAL_OUTPUT, prefs.getBoolean("lock_external_output", true))
            ?: prefs.getBoolean("lock_external_output", true)
        shizukuIsolateEnabled = intent?.getBooleanExtra(EXTRA_SHIZUKU_ISOLATE, prefs.getBoolean("shizuku_isolate", false))
            ?: prefs.getBoolean("shizuku_isolate", false)
        shizukuForceSpeaker = intent?.getBooleanExtra(EXTRA_SHIZUKU_FORCE_SPEAKER, prefs.getBoolean("shizuku_force_speaker", false))
            ?: prefs.getBoolean("shizuku_force_speaker", false)
        val outputTargetExtra = intent?.getStringExtra(EXTRA_OUTPUT_TARGET)
            ?: (prefs.getString("output_target", "auto") ?: "auto")
        val pcVolumePct = (intent?.getIntExtra(EXTRA_PC_VOLUME_PCT, prefs.getFloat("pc_volume_pct", 100f).toInt())
            ?: prefs.getFloat("pc_volume_pct", 100f).toInt()).coerceIn(0, 200)
        val pcMuted = intent?.getBooleanExtra(EXTRA_PC_MUTED, false) ?: false
        outputTarget = outputTargetExtra
        preferredDeviceId = intent?.getIntExtra(EXTRA_PREFERRED_DEVICE_ID, 0) ?: 0

        val enableMic = (mode == "mic" || mode == "both") && hasMicPerm && pcIp.isNotEmpty()
        val enableSpeaker = mode == "speaker" || mode == "both"
        val useAudioTrack = enableSpeaker && (engine == "audiotrack" || outputTarget == "dual" || outputTarget == "aux" || outputTarget == "bt")

        val am = (audioManager ?: getSystemService(Context.AUDIO_SERVICE) as AudioManager).also {
            audioManager = it
        }
        if (!enableMic || outputTarget == "aux") {
            runCatching {
                am.mode = AudioManager.MODE_NORMAL
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
                if (!enableMic) {
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = false
                    @Suppress("DEPRECATION")
                    am.stopBluetoothSco()
                }
            }
        }

        ensureMediaSession("Connecting to PC audio...")
        ensureNotification(enableMic)
        acquireLocks()
        if (useAudioFocus) {
            requestMediaAudioFocus()
        } else {
            abandonAudioFocus()
        }
        startExternalAudioGate()
        NativeBridge.setJitterBufferMs(jitterMs)

        val statusNow = deviceMonitor?.evaluate()
        val onlyWiredAuxActive = (statusNow?.hasWiredAnalog == true && statusNow.hasBluetooth != true)
        val effectiveShizukuIsolate = shizukuIsolateEnabled && outputTarget != "aux" && !onlyWiredAuxActive

        if (outputTarget == "dual" && enableSpeaker) {
            val dualList = listOfNotNull(statusNow?.bluetoothDevice, statusNow?.wiredAuxDevice)
            ShizukuAudioRouter.applyCombinedOutputStrategy(this, dualList)
            btIsolationApplied = false
        } else if (effectiveShizukuIsolate && enableSpeaker) {
            btIsolationApplied = statusNow?.hasBluetooth == true
            ShizukuAudioRouter.applySpeakerIsolation(this, forceMediaSpeaker = shizukuForceSpeaker)
        } else if (ShizukuAudioRouter.currentState.isolatedActive) {
            btIsolationApplied = false
            // Wait briefly so any previous Shizuku/MTK speaker lock clears before opening wired AUX AudioTrack
            val clearLatch = CountDownLatch(1)
            ShizukuAudioRouter.clearSpeakerIsolation(this) { clearLatch.countDown() }
            runCatching { clearLatch.await(250, TimeUnit.MILLISECONDS) }
        } else if (ShizukuAudioRouter.currentState.shizukuRunning) {
            btIsolationApplied = false
            ShizukuAudioRouter.clearSpeakerIsolation(this)
        } else {
            btIsolationApplied = false
        }

        stopAudioTrackPlayer()
        val started = NativeBridge.startEngineEx(
            enableMic = enableMic,
            enableSpeaker = enableSpeaker,
            pcIp = pcIp,
            micPort = micPort,
            speakerPort = speakerPort,
            externalAudioTrack = useAudioTrack
        )
        isServiceRunning = started
        if (!started) {
            abandonAudioFocus()
            releaseMediaSession()
            releaseLocks()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (useAudioTrack) {
            startAudioTrackPlayer()
        }
        NativeBridge.setVolume(pcVolumePct)
        NativeBridge.setMuted(pcMuted)
        isMutedState = pcMuted
        if (pcMuted) {
            setMediaSessionPlaybackState(false)
        }

        return START_STICKY
    }

    private fun stopRelay() {
        isServiceRunning = false
        isMutedState = false
        btIsolationApplied = false
        stopAudioTrackPlayer()
        abandonAudioFocus()
        releaseMediaSession()
        releaseLocks()
        if (ShizukuAudioRouter.currentState.otherAppsVolumePct < 100) {
            ShizukuAudioRouter.clearOtherAppsVolume(this)
        }
        if (shizukuIsolateEnabled || outputTarget == "dual") {
            ShizukuAudioRouter.clearSpeakerIsolation(this)
            shizukuIsolateEnabled = false
        }
        runCatching {
            audioManager?.let { am ->
                am.mode = AudioManager.MODE_NORMAL
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
        }
        deviceMonitor?.stop()
        NativeBridge.stop()
        activeRoutedDeviceLabel = "Stopped"
    }

    private fun applyOutputPolicy(status: ExternalAudioStatus?) {
        val hasRequestedDevice = when (outputTarget) {
            "aux" -> status?.wiredAuxDevice != null
            "bt" -> status?.bluetoothDevice != null
            "dual" -> status?.isConnected == true
            else -> status?.isConnected == true
        }

        val explicitPreferred: AudioDeviceInfo? = when {
            preferredDeviceId > 0 -> deviceMonitor?.listExternalOutputs()?.firstOrNull { it.id == preferredDeviceId }
            outputTarget == "aux" -> if (status?.hasBluetooth == true) status.wiredAuxDevice else null
            outputTarget == "bt" -> status?.bluetoothDevice
            outputTarget == "dual" -> status?.bluetoothDevice ?: status?.wiredAuxDevice
            // When only wired 3.5mm AUX / USB is plugged in (no BT), leave preferredDevice null so MediaTek uses native wired routing
            lockExternalOutput && status?.hasBluetooth == true -> status.deviceInfo
            else -> null
        }

        val allowed = !requireExternalOutput || hasRequestedDevice
        val devId = explicitPreferred?.id ?: status?.wiredAuxDevice?.id ?: if (preferredDeviceId > 0) preferredDeviceId else (status?.deviceId ?: 0)
        NativeBridge.setExternalOutputAllowed(allowed, devId)

        if (isServiceRunning && shizukuIsolateEnabled && outputTarget != "aux" && status?.hasBluetooth == true && !btIsolationApplied) {
            btIsolationApplied = true
            ShizukuAudioRouter.applySpeakerIsolation(this, forceMediaSpeaker = shizukuForceSpeaker)
        } else if (status?.hasBluetooth != true) {
            btIsolationApplied = false
        }

        val track = audioTrack ?: return
        val accepted = runCatching { track.setPreferredDevice(explicitPreferred) }.getOrDefault(false)
        if (!accepted && explicitPreferred != null) {
            // On some MediaTek/Android ROMs, strict setPreferredDevice on wired jacks falls back cleanly to system default
            runCatching { track.setPreferredDevice(null) }
        }

        val auxMirror = if (outputTarget == "dual" && status?.wiredAuxDevice != null && status.bluetoothDevice != null) {
            status.wiredAuxDevice
        } else {
            null
        }
        runCatching { secondaryAudioTrack?.setPreferredDevice(auxMirror) }

        if (outputTarget == "dual") {
            val btName = status?.bluetoothLabel
            val auxName = status?.wiredAuxLabel
            activeRoutedDeviceLabel = when {
                btName != null && auxName != null -> "Dual: $auxName + $btName"
                btName != null -> "Bluetooth only ($btName — plug AUX for dual)"
                auxName != null -> "3.5mm AUX only ($auxName — connect TWS for dual)"
                else -> "Waiting for AUX / Bluetooth"
            }
            updateMediaSessionSubtitle(activeRoutedDeviceLabel)
            return
        }

        val routed = runCatching { track.routedDevice }.getOrNull() ?: explicitPreferred ?: status?.deviceInfo
        if (routed != null) {
            activeRoutedDeviceLabel = routed.productName?.toString()?.takeIf { it.isNotBlank() }
                ?: status?.deviceLabel
                ?: "External Headset"
        } else if (outputTarget == "aux") {
            activeRoutedDeviceLabel = "Waiting for 3.5mm AUX"
        } else if (outputTarget == "bt") {
            activeRoutedDeviceLabel = "Waiting for Bluetooth/TWS"
        }
        updateMediaSessionSubtitle(activeRoutedDeviceLabel)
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

    private fun createStreamAudioTrack(minBufBytes: Int): AudioTrack {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(48000)
            // Universal 16-bit PCM avoids silent float HAL drops on MediaTek 3.5mm wired AUX paths
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        return AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun startAudioTrackPlayer() {
        stopAudioTrackPlayer()
        val minBufBytes = AudioTrack.getMinBufferSize(
            48000,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(480 * 2 * 2 * 4)

        val track = createStreamAudioTrack(minBufBytes)
        audioTrack = track
        runCatching { track.addOnRoutingChangedListener(routingListener, null) }

        val auxMirrorTrack = if (outputTarget == "dual") {
            runCatching { createStreamAudioTrack(minBufBytes) }.getOrNull()
        } else {
            null
        }
        secondaryAudioTrack = auxMirrorTrack

        applyOutputPolicy(deviceMonitor?.evaluate())
        track.play()
        runCatching { auxMirrorTrack?.play() }

        trackRunning.set(true)
        trackThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val frameChunk = 480 // 10ms @ 48kHz
            val pcmFloat = FloatArray(frameChunk * 2)
            val pcm16 = ShortArray(frameChunk * 2)
            var activeTrack = track
            var activeAuxMirror = auxMirrorTrack
            while (trackRunning.get() && NativeBridge.isRunning()) {
                val readFrames = NativeBridge.pullSpeakerPcm(pcmFloat, frameChunk)
                if (readFrames > 0) {
                    val samples = readFrames * 2
                    for (i in 0 until samples) {
                        val s = pcmFloat[i].coerceIn(-1.0f, 1.0f)
                        pcm16[i] = (s * 32767.0f).toInt().toShort()
                    }
                    val written = runCatching {
                        activeTrack.write(pcm16, 0, samples, AudioTrack.WRITE_BLOCKING)
                    }.getOrDefault(-6)
                    if (written < 0) {
                        // Automatically recover AudioTrack if Bluetooth TWS reconnected or route invalidated
                        if (!trackRunning.get() || !NativeBridge.isRunning()) break
                        runCatching { activeTrack.removeOnRoutingChangedListener(routingListener) }
                        runCatching { activeTrack.stop() }
                        runCatching { activeTrack.release() }
                        runCatching { Thread.sleep(140) }
                        val recovered = runCatching { createStreamAudioTrack(minBufBytes) }.getOrNull()
                        if (recovered != null && trackRunning.get() && NativeBridge.isRunning()) {
                            audioTrack = recovered
                            activeTrack = recovered
                            runCatching { recovered.addOnRoutingChangedListener(routingListener, null) }
                            applyOutputPolicy(deviceMonitor?.evaluate())
                            runCatching { recovered.play() }
                        } else {
                            break
                        }
                    }
                    if (activeAuxMirror != null) {
                        val auxRes = runCatching {
                            activeAuxMirror.write(pcm16, 0, samples, AudioTrack.WRITE_NON_BLOCKING)
                        }.getOrDefault(0)
                        if (auxRes < 0) {
                            runCatching { activeAuxMirror.release() }
                            secondaryAudioTrack = null
                            activeAuxMirror = null
                        }
                    }
                } else {
                    Thread.sleep(4)
                }
            }
        }, "PulseBridge-AudioTrack").apply { start() }
    }

    private fun stopAudioTrackPlayer() {
        trackRunning.set(false)
        runCatching { audioTrack?.removeOnRoutingChangedListener(routingListener) }
        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }
        runCatching { secondaryAudioTrack?.pause() }
        runCatching { secondaryAudioTrack?.flush() }
        runCatching { trackThread?.join(300) }
        trackThread = null
        runCatching { audioTrack?.release() }
        audioTrack = null
        runCatching { secondaryAudioTrack?.release() }
        secondaryAudioTrack = null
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
        val session = mediaSession ?: MediaSession(this, "PulseBridgeAudioSession").apply {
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
                    updateMediaSessionSubtitle("Paused (Tap Play / TWS button to resume)")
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
            .putString(MediaMetadata.METADATA_KEY_TITLE, "PulseBridge HD+")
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

    private fun ensureNotification(hasMicService: Boolean) {
        val channelId = "pulsebridge_audio_playback"
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(channelId, "PulseBridge HD+ Playback", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Keeps PC audio streaming active while app is in background or screen is off"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, AudioRelayService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_pause),
            "Stop",
            stopPending
        ).build()

        val builder = Notification.Builder(this, channelId)
            .setContentTitle("PulseBridge HD+ Active")
            .setContentText("Streaming PC audio to headphones / AUX / BT")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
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

        val notification = builder.build()
        val serviceTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (hasMicService) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
        } else {
            0
        }
        ServiceCompat.startForeground(this, 101, notification, serviceTypes)
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PulseBridge::AudioLock").apply {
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
            wifiLock = wm.createWifiLock(lockType, "PulseBridge::LowLatencyWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep foreground audio relay alive even if user clears Recents on Infinix XOS
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopRelay()
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile
        var isServiceRunning: Boolean = false
        @Volatile
        var isMutedState: Boolean = false
        @Volatile
        var activeRoutedDeviceLabel: String = "Idle"

        const val ACTION_START = "com.pulsebridge.START"
        const val ACTION_STOP = "com.pulsebridge.STOP"
        const val EXTRA_MODE = "mode"
        const val EXTRA_PC_IP = "pc_ip"
        const val EXTRA_MIC_PORT = "mic_port"
        const val EXTRA_SPEAKER_PORT = "speaker_port"
        const val EXTRA_ENGINE = "engine"
        const val EXTRA_JITTER_MS = "jitter_ms"
        const val EXTRA_AUDIO_FOCUS = "audio_focus"
        const val EXTRA_REQUIRE_EXTERNAL = "require_external"
        const val EXTRA_LOCK_EXTERNAL_OUTPUT = "lock_external_output"
        const val EXTRA_SHIZUKU_ISOLATE = "shizuku_isolate"
        const val EXTRA_SHIZUKU_FORCE_SPEAKER = "shizuku_force_speaker"
        const val EXTRA_OUTPUT_TARGET = "output_target"
        const val EXTRA_PREFERRED_DEVICE_ID = "preferred_device_id"
        const val EXTRA_PC_VOLUME_PCT = "pc_volume_pct"
        const val EXTRA_PC_MUTED = "pc_muted"

        const val CMD_WIN_BRIDGE_VOL = 1
        const val CMD_WIN_BRIDGE_MUTE = 2
        const val CMD_WIN_MASTER_VOL = 3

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
