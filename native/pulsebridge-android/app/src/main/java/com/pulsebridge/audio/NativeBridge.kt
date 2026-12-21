package com.pulsebridge.audio

object NativeBridge {
    init {
        System.loadLibrary("oboe")
        System.loadLibrary("pulsebridge_audio")
    }

    external fun startEngineEx(
        enableMic: Boolean,
        enableSpeaker: Boolean,
        pcIp: String,
        micPort: Int,
        speakerPort: Int,
        externalAudioTrack: Boolean
    ): Boolean
    external fun startMicToPc(pcIp: String, port: Int): Boolean
    external fun startPcToSpeaker(port: Int): Boolean
    external fun startDuplex(pcIp: String, micPort: Int, speakerPort: Int): Boolean
    external fun stop()
    external fun setMuted(muted: Boolean)
    external fun setVolume(volumePct: Int)
    external fun setJitterBufferMs(ms: Int)
    external fun pullSpeakerPcm(outBuffer: FloatArray, numFrames: Int): Int
    external fun setExternalOutputAllowed(allowed: Boolean, deviceId: Int)
    external fun getLevelPercent(): Int
    external fun isRunning(): Boolean
    external fun isSpeakerActive(): Boolean
    external fun isMicActive(): Boolean
    external fun getRxPackets(): Int
    external fun getTxPackets(): Int
}
