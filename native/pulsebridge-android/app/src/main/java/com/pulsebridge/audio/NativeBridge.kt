package com.pulsebridge.audio

object NativeBridge {
    init {
        System.loadLibrary("oboe")
        System.loadLibrary("pulsebridge_audio")
    }

    external fun setDefaultStreamValues(sampleRate: Int, framesPerBurst: Int)
    external fun startReceiver(pcIp: String, controlPort: Int, speakerPort: Int): Boolean
    external fun stop()
    external fun setMuted(muted: Boolean)
    external fun setVolume(volumePct: Int)
    external fun setJitterBufferMs(ms: Int)
    external fun setOutputMode(mode: Int) // 0=Auto (BT Safe/Wired LL), 1=Safe (OpenSL ES), 2=Low-Latency
    external fun setActiveOutputIsBluetooth(isBt: Boolean)
    external fun setExternalOutputAllowed(allowed: Boolean, deviceId: Int)
    external fun requestLatencyReset()
    external fun requestStreamRestart()

    external fun isRunning(): Boolean
    external fun isStreamActive(): Boolean
    external fun getLevelPercent(): Int
    external fun getRxPackets(): Int
    external fun getLostPackets(): Int
    external fun getFecRecoveredPackets(): Int
    external fun getReorderedPackets(): Int
    external fun getUnderrunCount(): Int
    external fun getArqRecoveredPackets(): Int
    external fun getEffectiveJitterMs(): Int
    external fun getActiveCodecCode(): Int     // 0=Waiting, 1=Opus HD+, 2=Lossless PCM16
    external fun getStreamSampleRate(): Int
    external fun getStreamBurstFrames(): Int
    external fun getStreamBufferFrames(): Int
    external fun getStreamXRunCount(): Int
    external fun getStreamApiCode(): Int       // 1=AAudio, 2=OpenSL ES
    external fun getStreamFormatCode(): Int    // 1=Float32, 2=PCM16
}
