package com.pulsebridge.audio

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.util.concurrent.Executors

data class ShizukuUiState(
    val shizukuRunning: Boolean = false,
    val permissionGranted: Boolean = false,
    val isolatedActive: Boolean = false,
    val statusMessage: String = "Checking Shizuku...",
    val mediaRouteProbe: String = "Unknown",
    val otherAppsVolumePct: Int = 100,
    val otherAppsVolStatus: String = "100% (Normal)"
)

object ShizukuAudioRouter {
    private const val REQ_CODE_SHIZUKU = 1001
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var userService: IShizukuAudioService? = null
    @Volatile
    private var boundArgs: Shizuku.UserServiceArgs? = null
    @Volatile
    private var isBinding: Boolean = false
    @Volatile
    private var pendingCallbacks = mutableListOf<(IShizukuAudioService?) -> Unit>()
    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    var currentState: ShizukuUiState = ShizukuUiState()
        private set

    private var onStateUpdated: ((ShizukuUiState) -> Unit)? = null

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_CODE_SHIZUKU) {
            refreshStatus(forcePermGranted = (grantResult == PackageManager.PERMISSION_GRANTED))
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        userService = null
        isBinding = false
        updateIsolationState(false, "Shizuku service stopped")
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            isBinding = false
            val service = if (binder != null && binder.isBinderAlive) {
                IShizukuAudioService.Stub.asInterface(binder)
            } else {
                null
            }
            userService = service
            val callbacks: List<(IShizukuAudioService?) -> Unit>
            synchronized(pendingCallbacks) {
                callbacks = pendingCallbacks.toList()
                pendingCallbacks.clear()
            }
            callbacks.forEach { it(service) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBinding = false
            userService = null
        }
    }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("L") }
        }
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceivedListener) }
        runCatching { Shizuku.addBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.addRequestPermissionResultListener(permissionListener) }
    }

    fun setStateListener(context: Context?, listener: ((ShizukuUiState) -> Unit)?) {
        if (context != null) {
            appContextRef = context.applicationContext
        }
        onStateUpdated = listener
        refreshStatus()
    }

    fun refreshStatus(forcePermGranted: Boolean? = null): ShizukuUiState {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = when {
            !running -> false
            forcePermGranted != null -> forcePermGranted
            else -> runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        }
        val mediaProbe = appContextRef?.let { probeCurrentMediaRoute(it) } ?: currentState.mediaRouteProbe
        val msg = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> "Requires Android 12+ for Shizuku routing"
            !running -> "Shizuku not running (open Shizuku app to start)"
            !granted -> "Shizuku running · Tap Grant to enable Speaker Isolation"
            currentState.isolatedActive -> currentState.statusMessage
            else -> "Shizuku ready · Tap Connect or enable MTK Force Speaker if needed"
        }
        val next = currentState.copy(
            shizukuRunning = running,
            permissionGranted = granted,
            statusMessage = msg,
            mediaRouteProbe = mediaProbe
        )
        currentState = next
        onStateUpdated?.invoke(next)
        return next
    }

    fun requestPermission() {
        runCatching {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(REQ_CODE_SHIZUKU)
            } else {
                refreshStatus()
            }
        }
    }

    @SuppressLint("PrivateApi")
    fun probeCurrentMediaRoute(context: Context): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "AudioManager unavailable"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("L") }
        }
        // Query AudioManager.getDevicesForAttributes(USAGE_MEDIA) via hidden API bypass to see where YouTube routes right now
        val mediaAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val reflected = runCatching {
            val m = AudioManager::class.java.getMethod("getDevicesForAttributes", AudioAttributes::class.java)
            m.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val list = m.invoke(am, mediaAttrs) as? List<Any> ?: return@runCatching null
            if (list.isEmpty()) return@runCatching null
            list.joinToString(", ") { attr ->
                val type = runCatching { attr.javaClass.getMethod("getType").invoke(attr) as? Int ?: 0 }.getOrDefault(0)
                val addr = runCatching { attr.javaClass.getMethod("getAddress").invoke(attr) as? String ?: "" }.getOrDefault("")
                val label = deviceTypeLabel(type)
                if (addr.isNotBlank()) "$label [$addr]" else label
            }
        }.getOrNull()
        if (!reflected.isNullOrBlank()) return reflected

        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val firstExt = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        return if (firstExt != null) {
            "${deviceTypeLabel(firstExt.type)} (OS Default)"
        } else {
            "Phone Speaker"
        }
    }

    private fun deviceTypeLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone Speaker"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth TWS/A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Call SCO"
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_AUX_LINE -> "Wired Headphones/AUX"
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio"
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        ) {
            "Bluetooth LE Audio"
        } else {
            "Device($type)"
        }
    }

    private fun getBuiltInSpeakerInfo(context: Context): Pair<Int, String> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val dev = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val addr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dev != null) {
            runCatching { dev.address }.getOrNull().orEmpty()
        } else {
            ""
        }
        return (dev?.type ?: AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) to addr
    }

    @SuppressLint("PrivateApi")
    private fun applyBinderStrategyDevices(
        context: Context,
        targetDeviceInfos: List<AudioDeviceInfo>
    ): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "ERR:API<31"
        if (targetDeviceInfos.isEmpty()) return "ERR:No target audio devices"
        return runCatching {
            val rawBinder = SystemServiceHelper.getSystemService(Context.AUDIO_SERVICE)
                ?: return@runCatching "ERR:No audio binder"
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.media.IAudioService\$Stub")
            val iAudio = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
                ?: return@runCatching "ERR:Null IAudioService"

            val devAttrClass = Class.forName("android.media.AudioDeviceAttributes")
            val devAttrCtor = devAttrClass.getConstructor(AudioDeviceInfo::class.java)
            val listArg = targetDeviceInfos.map { dev -> devAttrCtor.newInstance(dev) }
            val stratClass = Class.forName("android.media.audiopolicy.AudioProductStrategy")
            @Suppress("UNCHECKED_CAST")
            val strategies = stratClass.getMethod("getAudioProductStrategies").invoke(null) as? List<Any>
                ?: emptyList()
            val getId = stratClass.getMethod("getId")
            val supportsAttr = stratClass.getMethod("supportsAudioAttributes", AudioAttributes::class.java)
            val mediaAttr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            val gameAttr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build()
            val unknownAttr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_UNKNOWN).build()

            var okCount = 0
            val matchedIds = strategies.mapNotNull { s ->
                val id = getId.invoke(s) as? Int ?: -1
                val matches = (supportsAttr.invoke(s, mediaAttr) as? Boolean == true) ||
                    (supportsAttr.invoke(s, gameAttr) as? Boolean == true) ||
                    (supportsAttr.invoke(s, unknownAttr) as? Boolean == true) ||
                    s.toString().lowercase().let { it.contains("media") || it.contains("music") }
                if (matches && id >= 0) id else null
            }.ifEmpty { listOf(0) }

            for (id in matchedIds) {
                val res = runCatching {
                    val m = iAudio.javaClass.getMethod(
                        "setPreferredDevicesForStrategy",
                        Int::class.javaPrimitiveType,
                        List::class.java
                    )
                    (m.invoke(iAudio, id, listArg) as? Int)
                }.getOrNull() ?: if (listArg.size == 1) {
                    runCatching {
                        val m = iAudio.javaClass.getMethod(
                            "setPreferredDeviceForStrategy",
                            Int::class.javaPrimitiveType,
                            devAttrClass
                        )
                        (m.invoke(iAudio, id, listArg.first()) as? Int)
                    }.getOrNull()
                } else {
                    null
                }
                if (res == 0) okCount++
            }
            if (okCount > 0) "OK:Binder $okCount/${matchedIds.size} strategies" else "ERR:Binder rejected (${matchedIds.size})"
        }.getOrElse { "ERR:${it.message}" }
    }

    private fun tryDirectShizukuBinderStrategy(context: Context): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val speakerDev = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?: return "ERR:No built-in speaker device"
        return applyBinderStrategyDevices(context, listOf(speakerDev))
    }

    fun applyCombinedOutputStrategy(
        context: Context,
        devices: List<AudioDeviceInfo>,
        onComplete: ((String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        executor.execute {
            val st = refreshStatus()
            if (!st.shizukuRunning || !st.permissionGranted || devices.isEmpty()) {
                val msg = if (devices.isEmpty()) "Dual output waiting for devices" else "Dual mode using dual AudioTracks"
                onComplete?.invoke(msg)
                return@execute
            }
            val res = applyBinderStrategyDevices(appCtx, devices)
            val route = probeCurrentMediaRoute(appCtx)
            updateIsolationState(res.startsWith("OK:"), "Dual routing: $res ($route)", route)
            onComplete?.invoke(res)
        }
    }

    @SuppressLint("PrivateApi")
    private fun clearDirectShizukuBinderStrategy() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            val rawBinder = SystemServiceHelper.getSystemService(Context.AUDIO_SERVICE) ?: return
            val iAudio = Class.forName("android.media.IAudioService\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, ShizukuBinderWrapper(rawBinder)) ?: return
            val stratClass = Class.forName("android.media.audiopolicy.AudioProductStrategy")
            @Suppress("UNCHECKED_CAST")
            val strategies = stratClass.getMethod("getAudioProductStrategies").invoke(null) as? List<Any> ?: return
            val getId = stratClass.getMethod("getId")
            for (s in strategies) {
                val id = getId.invoke(s) as? Int ?: continue
                if (id < 0) continue
                runCatching {
                    iAudio.javaClass.getMethod("removePreferredDevicesForStrategy", Int::class.javaPrimitiveType)
                        .invoke(iAudio, id)
                }
                runCatching {
                    iAudio.javaClass.getMethod("removePreferredDeviceForStrategy", Int::class.javaPrimitiveType)
                        .invoke(iAudio, id)
                }
            }
        }
    }

    private fun withService(context: Context, block: (IShizukuAudioService?) -> Unit) {
        val existing = userService
        if (existing != null && runCatching { existing.asBinder().isBinderAlive }.getOrDefault(false)) {
            block(existing)
            return
        }
        val st = refreshStatus()
        if (!st.shizukuRunning || !st.permissionGranted) {
            block(null)
            return
        }
        synchronized(pendingCallbacks) {
            pendingCallbacks.add(block)
            if (isBinding) return
            isBinding = true
        }
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuAudioUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_audio")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
            .tag("pulsebridge_shizuku_audio")
        boundArgs = args
        runCatching {
            Shizuku.bindUserService(args, serviceConnection)
        }.onFailure {
            isBinding = false
            val callbacks: List<(IShizukuAudioService?) -> Unit>
            synchronized(pendingCallbacks) {
                callbacks = pendingCallbacks.toList()
                pendingCallbacks.clear()
            }
            callbacks.forEach { cb -> cb(null) }
        }
    }

    fun applySpeakerIsolation(
        context: Context,
        forceMediaSpeaker: Boolean = false,
        onComplete: ((String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        executor.execute {
            val st = refreshStatus()
            if (!st.shizukuRunning) {
                val msg = "Shizuku not running"
                updateIsolationState(false, msg)
                onComplete?.invoke(msg)
                return@execute
            }
            if (!st.permissionGranted) {
                requestPermission()
                val msg = "Grant Shizuku permission when prompted"
                updateIsolationState(false, msg)
                onComplete?.invoke(msg)
                return@execute
            }

            // Stage 1: Direct app-context ShizukuBinderWrapper using genuine OS speaker AudioDeviceInfo
            val directRes = tryDirectShizukuBinderStrategy(appCtx)
            val routeAfterDirect = probeCurrentMediaRoute(appCtx)
            if (directRes.startsWith("OK:") && routeAfterDirect.contains("Speaker") && !forceMediaSpeaker) {
                val msg = "Verified: YouTube/Phone apps -> $routeAfterDirect ($directRes)"
                updateIsolationState(true, msg, routeAfterDirect)
                onComplete?.invoke(msg)
                return@execute
            }

            // Stage 2: Escalate via privileged shell UID UserService (strategy + AudioSystem role + optional MTK FORCE_SPEAKER)
            val (spkType, spkAddr) = getBuiltInSpeakerInfo(appCtx)
            withService(appCtx) { service ->
                executor.execute {
                    val userRes = if (service != null) {
                        runCatching {
                            service.isolateMediaToSpeaker(spkType, spkAddr, forceMediaSpeaker)
                        }.getOrElse { "ERR:${it.message}" }
                    } else {
                        "ERR:UserService bind failed"
                    }
                    val routeAfter = probeCurrentMediaRoute(appCtx)
                    val routeIsSpeaker = routeAfter.contains("Speaker")
                    val summary = when {
                        routeIsSpeaker -> "Verified: Phone Media -> $routeAfter ($userRes)"
                        userRes.startsWith("OK:") -> "Applied ($userRes) · OS still reports: $routeAfter — try MTK Force Speaker"
                        directRes.startsWith("OK:") -> "Applied ($directRes) · OS reports: $routeAfter"
                        else -> "Rejected: $directRes / $userRes"
                    }
                    updateIsolationState(routeIsSpeaker || userRes.startsWith("OK:") || directRes.startsWith("OK:"), summary, routeAfter)
                    onComplete?.invoke(summary)
                }
            }
        }
    }

    fun clearSpeakerIsolation(context: Context, onComplete: ((String) -> Unit)? = null) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        executor.execute {
            clearDirectShizukuBinderStrategy()
            val existing = userService
            if (existing != null && runCatching { existing.asBinder().isBinderAlive }.getOrDefault(false)) {
                runCatching { existing.clearMediaIsolation() }
            } else if (refreshStatus().let { it.shizukuRunning && it.permissionGranted }) {
                withService(appCtx) { svc ->
                    if (svc != null) {
                        executor.execute {
                            runCatching { svc.clearMediaIsolation() }
                            val route = probeCurrentMediaRoute(appCtx)
                            updateIsolationState(false, "Cleared Shizuku/MTK audio locks ($route)", route)
                            onComplete?.invoke("Cleared Shizuku/MTK audio locks ($route)")
                        }
                        return@withService
                    }
                }
            }
            val route = probeCurrentMediaRoute(appCtx)
            updateIsolationState(false, "Restored normal audio output ($route)", route)
            onComplete?.invoke("Restored normal audio output ($route)")
        }
    }

    fun unbindIfNeeded() {
        val args = boundArgs ?: return
        runCatching { Shizuku.unbindUserService(args, serviceConnection, true) }
        boundArgs = null
        userService = null
        isBinding = false
    }

    fun clearOtherAppsVolume(context: Context, onComplete: ((String) -> Unit)? = null) {
        setOtherAppsVolume(context, 100, onComplete)
    }

    fun setOtherAppsVolume(context: Context, volumePct: Int, onComplete: ((String) -> Unit)? = null) {
        val clampedPct = volumePct.coerceIn(0, 100)
        val appCtx = context.applicationContext
        appContextRef = appCtx
        executor.execute {
            val st = refreshStatus()
            if (!st.shizukuRunning) {
                val msg = "Shizuku not running — start Shizuku to control YouTube/Reels independently"
                updateVolumeState(clampedPct, msg)
                onComplete?.invoke(msg)
                return@execute
            }
            if (!st.permissionGranted) {
                val msg = "Grant Shizuku permission to control other apps volume"
                updateVolumeState(clampedPct, msg)
                onComplete?.invoke(msg)
                return@execute
            }
            val myUid = android.os.Process.myUid()
            withService(appCtx) { service ->
                executor.execute {
                    val res = if (service != null) {
                        runCatching {
                            service.setOtherAppsVolume(myUid, clampedPct / 100.0f)
                        }.getOrElse { "ERR:${it.message}" }
                    } else {
                        "ERR:UserService bind failed"
                    }
                    val statusMsg = if (res.startsWith("OK:")) {
                        res.removePrefix("OK:")
                    } else {
                        "Shizuku vol error: $res"
                    }
                    updateVolumeState(clampedPct, statusMsg)
                    onComplete?.invoke(statusMsg)
                }
            }
        }
    }

    private fun updateVolumeState(pct: Int, msg: String) {
        val next = currentState.copy(
            otherAppsVolumePct = pct,
            otherAppsVolStatus = msg
        )
        currentState = next
        onStateUpdated?.invoke(next)
    }

    private fun updateIsolationState(isolated: Boolean, msg: String, routeProbe: String? = null) {
        val base = refreshStatus()
        val next = base.copy(
            isolatedActive = isolated,
            statusMessage = msg,
            mediaRouteProbe = routeProbe ?: base.mediaRouteProbe
        )
        currentState = next
        onStateUpdated?.invoke(next)
    }
}
