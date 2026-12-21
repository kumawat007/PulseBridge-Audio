#include <jni.h>
#include "oboe_engine.cpp"

static PulseOboeEngine gEngine;

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_pulsebridge_audio_NativeBridge_startEngineEx(
    JNIEnv* env,
    jobject /*thiz*/,
    jboolean enableMic,
    jboolean enableSpeaker,
    jstring pcIp,
    jint micPort,
    jint speakerPort,
    jboolean externalAudioTrack
) {
    const char* rawIp = pcIp ? env->GetStringUTFChars(pcIp, nullptr) : nullptr;
    std::string ip = rawIp ? rawIp : "";
    if (rawIp) env->ReleaseStringUTFChars(pcIp, rawIp);
    bool ok = gEngine.startEngineEx(
        enableMic == JNI_TRUE,
        enableSpeaker == JNI_TRUE,
        ip,
        micPort,
        speakerPort,
        externalAudioTrack == JNI_TRUE
    );
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_setJitterBufferMs(JNIEnv* /*env*/, jobject /*thiz*/, jint ms) {
    gEngine.setJitterBufferMs(ms);
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_pullSpeakerPcm(
    JNIEnv* env, jobject /*thiz*/, jfloatArray outBuffer, jint numFrames
) {
    if (!outBuffer || numFrames <= 0) return 0;
    jfloat* ptr = env->GetFloatArrayElements(outBuffer, nullptr);
    if (!ptr) return 0;
    int written = gEngine.pullSpeakerPcm(ptr, numFrames);
    env->ReleaseFloatArrayElements(outBuffer, ptr, 0);
    return written;
}

JNIEXPORT jboolean JNICALL
Java_com_pulsebridge_audio_NativeBridge_startMicToPc(
    JNIEnv* env, jobject /*thiz*/, jstring pcIp, jint port
) {
    const char* rawIp = env->GetStringUTFChars(pcIp, nullptr);
    bool ok = gEngine.startMicToPc(rawIp ? rawIp : "127.0.0.1", port);
    if (rawIp) env->ReleaseStringUTFChars(pcIp, rawIp);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_pulsebridge_audio_NativeBridge_startPcToSpeaker(
    JNIEnv* /*env*/, jobject /*thiz*/, jint port
) {
    return gEngine.startPcToSpeaker(port) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_pulsebridge_audio_NativeBridge_startDuplex(
    JNIEnv* env, jobject /*thiz*/, jstring pcIp, jint micPort, jint speakerPort
) {
    const char* rawIp = env->GetStringUTFChars(pcIp, nullptr);
    bool ok = gEngine.startDuplex(rawIp ? rawIp : "127.0.0.1", micPort, speakerPort);
    if (rawIp) env->ReleaseStringUTFChars(pcIp, rawIp);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_stop(JNIEnv* /*env*/, jobject /*thiz*/) {
    gEngine.stop();
}

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_setMuted(JNIEnv* /*env*/, jobject /*thiz*/, jboolean muted) {
    gEngine.setMuted(muted == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_setVolume(JNIEnv* /*env*/, jobject /*thiz*/, jint volumePct) {
    gEngine.setVolume(volumePct);
}

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_setExternalOutputAllowed(
    JNIEnv* /*env*/, jobject /*thiz*/, jboolean allowed, jint deviceId
) {
    gEngine.setExternalOutputAllowed(allowed == JNI_TRUE, deviceId);
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getLevelPercent(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getLevelPercent();
}

JNIEXPORT jboolean JNICALL
Java_com_pulsebridge_audio_NativeBridge_isRunning(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.isRunning() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_pulsebridge_audio_NativeBridge_isSpeakerActive(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.isSpeakerActive() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_pulsebridge_audio_NativeBridge_isMicActive(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.isMicActive() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getRxPackets(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getRxPackets();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getTxPackets(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getTxPackets();
}

} // extern "C"
