package com.pulsebridge.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import androidx.annotation.Keep
import org.lsposed.hiddenapibypass.HiddenApiBypass
import kotlin.system.exitProcess

@Keep
class ShizukuAudioUserService : IShizukuAudioService.Stub {
    private val serviceContext: Context?
    @Volatile private var forceUseApplied: Boolean = false
    @Volatile private var targetOtherVolume: Float = 1.0f
    @Volatile private var excludedClientUid: Int = -1
    @Volatile private var playbackWatcherRegistered: Boolean = false
    private var watcherThread: HandlerThread? = null
    private var playbackCallbackObj: AudioManager.AudioPlaybackCallback? = null

    constructor(context: Context) {
        this.serviceContext = context
        initHiddenApi()
    }

    constructor() {
        this.serviceContext = null
        initHiddenApi()
    }

    private fun initHiddenApi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("L") }
        }
    }

    override fun destroy() {
        targetOtherVolume = 1.0f
        runCatching { applyVolumeToActiveConfigs(excludedClientUid, 1.0f) }
        runCatching {
            playbackCallbackObj?.let { cb ->
                getAudioManager()?.unregisterAudioPlaybackCallback(cb)
            }
            playbackCallbackObj = null
            watcherThread?.quitSafely()
            watcherThread = null
            playbackWatcherRegistered = false
        }
        runCatching { clearMediaIsolation() }
        exitProcess(0)
    }

    private fun getAudioManager(): AudioManager? {
        return runCatching {
            serviceContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun getIAudioService(): Any? {
        return runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, Context.AUDIO_SERVICE) as? IBinder ?: return null
            val stubClass = Class.forName("android.media.IAudioService\$Stub")
            stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.getOrNull()
    }

    private data class StrategyEntry(
        val strategyObj: Any,
        val id: Int,
        val label: String
    )

    @SuppressLint("PrivateApi")
    private fun queryTargetMediaStrategies(am: AudioManager?): List<StrategyEntry> {
        val stratClass = runCatching {
            Class.forName("android.media.audiopolicy.AudioProductStrategy")
        }.getOrNull() ?: return emptyList()

        val rawList: List<*> = runCatching {
            stratClass.getMethod("getAudioProductStrategies").invoke(null) as? List<*>
        }.getOrNull() ?: runCatching {
            am?.let {
                AudioManager::class.java.getMethod("getAudioProductStrategies").invoke(it) as? List<*>
            }
        }.getOrNull() ?: emptyList<Any>()

        val mediaAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val movieAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val gameAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .build()
        val unknownAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val getIdMethod = runCatching { stratClass.getMethod("getId") }.getOrNull()
        val supportsMethod = runCatching {
            stratClass.getMethod("supportsAudioAttributes", AudioAttributes::class.java)
        }.getOrNull()

        val matched = mutableListOf<StrategyEntry>()
        val all = mutableListOf<StrategyEntry>()

        for (item in rawList) {
            if (item == null) continue
            val id = runCatching { (getIdMethod?.invoke(item) as? Int) ?: -1 }.getOrDefault(-1)
            val label = item.toString()
            val entry = StrategyEntry(item, id, label)
            all += entry

            val supportsMedia = listOf(mediaAttrs, movieAttrs, gameAttrs, unknownAttrs).any { attrs ->
                runCatching { supportsMethod?.invoke(item, attrs) as? Boolean ?: false }.getOrDefault(false)
            }
            val lower = label.lowercase()
            val nameLooksMedia = lower.contains("media") || lower.contains("music") || lower.contains("game")
            if (supportsMedia || nameLooksMedia) {
                matched += entry
            }
        }

        if (matched.isNotEmpty()) return matched
        return all.filter { it.id == 0 || it.id == 1 }.ifEmpty { all.take(2) }
    }

    @SuppressLint("PrivateApi")
    private fun buildSpeakerAttributes(am: AudioManager?, speakerType: Int, speakerAddress: String): Any? {
        val devClass = runCatching {
            Class.forName("android.media.AudioDeviceAttributes")
        }.getOrNull() ?: return null

        val realInfo = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.firstOrNull { it.type == speakerType || it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        if (realInfo != null) {
            val byInfo = runCatching {
                devClass.getConstructor(AudioDeviceInfo::class.java).newInstance(realInfo)
            }.getOrNull()
            if (byInfo != null) return byInfo
        }

        val resolvedType = if (speakerType > 0) speakerType else AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        return runCatching {
            val ctor = devClass.getDeclaredConstructor(
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java
            )
            ctor.isAccessible = true
            ctor.newInstance(2 /* ROLE_OUTPUT */, resolvedType, speakerAddress)
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun applyViaAudioSystemRole(
        strategyId: Int,
        speakerAttrs: Any,
        speakerType: Int,
        speakerAddress: String
    ): Boolean {
        return runCatching {
            val audioSys = Class.forName("android.media.AudioSystem")
            val rolePreferred = runCatching {
                audioSys.getField("DEVICE_ROLE_PREFERRED").getInt(null)
            }.getOrDefault(1)
            val listArg = listOf(speakerAttrs)

            val listMethod = audioSys.methods.firstOrNull { m ->
                m.name == "setDevicesRoleForStrategy" &&
                    m.parameterTypes.size == 3 &&
                    List::class.java.isAssignableFrom(m.parameterTypes[2])
            }
            if (listMethod != null) {
                val res = listMethod.invoke(null, strategyId, rolePreferred, listArg)
                if ((res as? Int) == 0) return@runCatching true
            }

            val arrayMethod = audioSys.methods.firstOrNull { m ->
                m.name == "setDevicesRoleForStrategy" &&
                    m.parameterTypes.size == 4
            }
            if (arrayMethod != null) {
                val res = arrayMethod.invoke(
                    null,
                    strategyId,
                    rolePreferred,
                    intArrayOf(speakerType),
                    arrayOf(speakerAddress)
                )
                if ((res as? Int) == 0) return@runCatching true
            }
            false
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi")
    private fun setForceUseMediaSpeaker(enable: Boolean): String? {
        return runCatching {
            val audioSys = Class.forName("android.media.AudioSystem")
            val m = audioSys.getMethod("setForceUse", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            val forMedia = 1
            val cfg = if (enable) 1 /* FORCE_SPEAKER */ else 0 /* FORCE_NONE */
            val res = (m.invoke(null, forMedia, cfg) as? Int) ?: -1
            forceUseApplied = enable && res == 0
            "setForceUse($forMedia,$cfg)=$res"
        }.getOrElse { "setForceUseErr:${it.message}" }
    }

    override fun isolateMediaToSpeaker(
        speakerType: Int,
        speakerAddress: String?,
        forceMediaSpeaker: Boolean
    ): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return "ERR:Requires Android 12+ (API 31+)"
        }
        val am = getAudioManager()
        val iAudio = getIAudioService()
        val safeAddr = speakerAddress ?: ""
        val safeType = if (speakerType > 0) speakerType else AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        val speakerAttrs = buildSpeakerAttributes(am, safeType, safeAddr)
            ?: return "ERR:Cannot build Phone Speaker AudioDeviceAttributes"
        val devAttrClass = speakerAttrs.javaClass
        val strategies = queryTargetMediaStrategies(am)
        if (strategies.isEmpty()) {
            return "ERR:No AudioProductStrategy entries found"
        }

        val listArg = listOf(speakerAttrs)
        var appliedCount = 0
        var lastErr: String? = null

        for (entry in strategies) {
            var ok = false
            // 1. Direct IAudioService Binder (multi then single)
            if (iAudio != null && entry.id >= 0) {
                val r1 = runCatching {
                    val m = iAudio.javaClass.getMethod(
                        "setPreferredDevicesForStrategy",
                        Int::class.javaPrimitiveType,
                        List::class.java
                    )
                    m.invoke(iAudio, entry.id, listArg) as? Int
                }
                if (r1.isSuccess && r1.getOrNull() == 0) {
                    ok = true
                } else {
                    if (r1.isFailure) lastErr = r1.exceptionOrNull()?.message
                    val r2 = runCatching {
                        val m = iAudio.javaClass.getMethod(
                            "setPreferredDeviceForStrategy",
                            Int::class.javaPrimitiveType,
                            devAttrClass
                        )
                        m.invoke(iAudio, entry.id, speakerAttrs) as? Int
                    }
                    if (r2.isSuccess && r2.getOrNull() == 0) {
                        ok = true
                    } else if (r2.isFailure) {
                        lastErr = r2.exceptionOrNull()?.message
                    }
                }
            }

            // 2. Fallback: AudioManager @SystemApi reflection
            if (!ok && am != null) {
                val amRes = runCatching {
                    val m = AudioManager::class.java.getMethod(
                        "setPreferredDevicesForStrategy",
                        Class.forName("android.media.audiopolicy.AudioProductStrategy"),
                        List::class.java
                    )
                    m.invoke(am, entry.strategyObj, listArg) as? Boolean ?: false
                }
                if (amRes.getOrDefault(false)) {
                    ok = true
                } else if (amRes.isFailure) {
                    lastErr = amRes.exceptionOrNull()?.message
                }
            }

            // 3. Fallback: AudioSystem.setDevicesRoleForStrategy
            if (!ok && entry.id >= 0) {
                ok = applyViaAudioSystemRole(entry.id, speakerAttrs, safeType, safeAddr)
            }

            if (ok) appliedCount++
        }

        val forceNote = if (forceMediaSpeaker) {
            " | ${setForceUseMediaSpeaker(true)}"
        } else {
            if (forceUseApplied) setForceUseMediaSpeaker(false)
            ""
        }

        return if (appliedCount > 0 || (forceMediaSpeaker && forceUseApplied)) {
            "OK:$appliedCount/${strategies.size} strategies (addr='$safeAddr')$forceNote"
        } else {
            "ERR:${lastErr ?: "AudioPolicy rejected strategy override"}$forceNote"
        }
    }

    override fun clearMediaIsolation(): String {
        targetOtherVolume = 1.0f
        runCatching { applyVolumeToActiveConfigs(excludedClientUid, 1.0f) }
        val forceClearNote = setForceUseMediaSpeaker(false) ?: "forceResetSkipped"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "OK:$forceClearNote"
        val am = getAudioManager()
        val iAudio = getIAudioService()
        val strategies = queryTargetMediaStrategies(am)
        var cleared = 0

        for (entry in strategies) {
            var ok = false
            if (iAudio != null && entry.id >= 0) {
                ok = runCatching {
                    val m = iAudio.javaClass.getMethod(
                        "removePreferredDevicesForStrategy",
                        Int::class.javaPrimitiveType
                    )
                    (m.invoke(iAudio, entry.id) as? Int) == 0
                }.getOrDefault(false) || runCatching {
                    val m = iAudio.javaClass.getMethod(
                        "removePreferredDeviceForStrategy",
                        Int::class.javaPrimitiveType
                    )
                    (m.invoke(iAudio, entry.id) as? Int) == 0
                }.getOrDefault(false)
            }
            if (!ok && am != null) {
                ok = runCatching {
                    val m = AudioManager::class.java.getMethod(
                        "removePreferredDeviceForStrategy",
                        Class.forName("android.media.audiopolicy.AudioProductStrategy")
                    )
                    m.invoke(am, entry.strategyObj) as? Boolean ?: false
                }.getOrDefault(false)
            }
            if (ok) cleared++
        }
        return "OK:Cleared $cleared strategies ($forceClearNote)"
    }

    override fun probeAudioRouting(): String {
        val am = getAudioManager()
        val strategies = queryTargetMediaStrategies(am)
        return "OK:SDK=${Build.VERSION.SDK_INT},strategies=${strategies.size},ids=${strategies.joinToString(",") { it.id.toString() }}"
    }

    private fun ensurePlaybackWatcher() {
        if (playbackWatcherRegistered) return
        val am = getAudioManager() ?: return
        synchronized(this) {
            if (playbackWatcherRegistered) return
            val thread = HandlerThread("PulseBridge-PlaybackWatcher").apply { start() }
            watcherThread = thread
            val handler = Handler(thread.looper)
            val cb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                    val vol = targetOtherVolume
                    if (vol < 0.999f) {
                        applyVolumeToConfigsList(configs.orEmpty(), excludedClientUid, vol)
                    }
                }
            }
            playbackCallbackObj = cb
            runCatching {
                am.registerAudioPlaybackCallback(cb, handler)
                playbackWatcherRegistered = true
            }
        }
    }

    private fun fetchActiveConfigs(): List<AudioPlaybackConfiguration> {
        val am = getAudioManager()
        val direct = runCatching { am?.activePlaybackConfigurations.orEmpty() }.getOrDefault(emptyList())
        if (direct.isNotEmpty()) return direct
        val iAudio = getIAudioService() ?: return emptyList()
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            (iAudio.javaClass.getMethod("getActivePlaybackConfigurations").invoke(iAudio) as? List<AudioPlaybackConfiguration>)
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun applyVolumeToConfigsList(
        configs: List<AudioPlaybackConfiguration>,
        excludeUid: Int,
        volumeScalar: Float
    ): Int {
        val clamped = volumeScalar.coerceIn(0.0f, 1.0f)
        var scaledCount = 0
        for (cfg in configs) {
            val usage = runCatching { cfg.audioAttributes.usage }.getOrDefault(AudioAttributes.USAGE_MEDIA)
            if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION ||
                usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING ||
                usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE ||
                usage == AudioAttributes.USAGE_ALARM
            ) {
                continue
            }
            val uid = runCatching {
                cfg.javaClass.getMethod("getClientUid").invoke(cfg) as? Int ?: -1
            }.getOrDefault(-1)
            if ((excludeUid > 0 && uid == excludeUid) || uid == Process.myUid()) {
                continue
            }
            val proxy = runCatching {
                cfg.javaClass.getMethod("getPlayerProxy").invoke(cfg)
            }.getOrNull() ?: continue
            val ok = runCatching {
                proxy.javaClass.getMethod("setVolume", Float::class.javaPrimitiveType).invoke(proxy, clamped)
                true
            }.getOrDefault(false)
            if (ok) scaledCount++
        }
        return scaledCount
    }

    private fun applyVolumeToActiveConfigs(excludeUid: Int, volumeScalar: Float): Int {
        return applyVolumeToConfigsList(fetchActiveConfigs(), excludeUid, volumeScalar)
    }

    override fun setOtherAppsVolume(excludeUid: Int, volumeScalar: Float): String {
        val clamped = volumeScalar.coerceIn(0.0f, 1.0f)
        excludedClientUid = excludeUid
        targetOtherVolume = clamped
        if (clamped < 0.999f) {
            ensurePlaybackWatcher()
        }
        val count = applyVolumeToActiveConfigs(excludeUid, clamped)
        val pct = (clamped * 100f).toInt()
        return "OK:Phone apps scaled to $pct% ($count active stream(s))"
    }

    override fun probeActiveAppsPlayback(excludeUid: Int): String {
        val configs = fetchActiveConfigs()
        var otherCount = 0
        for (cfg in configs) {
            val uid = runCatching {
                cfg.javaClass.getMethod("getClientUid").invoke(cfg) as? Int ?: -1
            }.getOrDefault(-1)
            if (uid != excludeUid && uid != Process.myUid()) otherCount++
        }
        return "OK:total=${configs.size},otherApps=$otherCount"
    }
}
