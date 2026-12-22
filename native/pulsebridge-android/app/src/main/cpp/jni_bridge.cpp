#include <jni.h>
#include "oboe_engine.cpp"

static PulseOboeEngine gEngine;

extern "C" {

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_setDefaultStreamValues(
    JNIEnv* /*env*/, jobject /*thiz*/, jint sampleRate, jint framesPerBurst
) {
    gEngine.setDefaultStreamValues(sampleRate, framesPerBurst);
}

JNIEXPORT jboolean JNICALL
Java_com_pulsebridge_audio_NativeBridge_startReceiver(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring pcIp,
    jint controlPort,
    jint speakerPort
) {
    const char* rawIp = pcIp ? env->GetStringUTFChars(pcIp, nullptr) : nullptr;
    std::string ip = rawIp ? rawIp : "";
    if (rawIp) env->ReleaseStringUTFChars(pcIp, rawIp);
    return gEngine.startReceiver(ip, controlPort, speakerPort) ? JNI_TRUE : JNI_FALSE;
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
Java_com_pulsebridge_audio_NativeBridge_setJitterBufferMs(JNIEnv* /*env*/, jobject /*thiz*/, jint ms) {
    gEngine.setJitterBufferMs(ms);
}

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_setOutputMode(JNIEnv* /*env*/, jobject /*thiz*/, jint mode) {
    gEngine.setOutputMode(mode);
}

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_setActiveOutputIsBluetooth(
    JNIEnv* /*env*/, jobject /*thiz*/, jboolean isBt
) {
    gEngine.setActiveOutputIsBluetooth(isBt == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_setExternalOutputAllowed(
    JNIEnv* /*env*/, jobject /*thiz*/, jboolean allowed, jint deviceId
) {
    gEngine.setExternalOutputAllowed(allowed == JNI_TRUE, deviceId);
}

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_requestLatencyReset(JNIEnv* /*env*/, jobject /*thiz*/) {
    gEngine.requestLatencyReset();
}

JNIEXPORT void JNICALL
Java_com_pulsebridge_audio_NativeBridge_requestStreamRestart(JNIEnv* /*env*/, jobject /*thiz*/) {
    gEngine.requestStreamRestart();
}

JNIEXPORT jboolean JNICALL
Java_com_pulsebridge_audio_NativeBridge_isRunning(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.isRunning() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_pulsebridge_audio_NativeBridge_isStreamActive(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.isStreamActive() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getLevelPercent(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getLevelPercent();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getRxPackets(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getRxPackets();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getLostPackets(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getLostPackets();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getFecRecoveredPackets(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getFecRecoveredPackets();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getReorderedPackets(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getReorderedPackets();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getUnderrunCount(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getUnderrunCount();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getArqRecoveredPackets(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getArqRecoveredPackets();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getEffectiveJitterMs(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getEffectiveJitterMs();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getActiveCodecCode(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getActiveCodecCode();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getStreamSampleRate(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getStreamSampleRate();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getStreamBurstFrames(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getStreamBurstFrames();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getStreamBufferFrames(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getStreamBufferFrames();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getStreamXRunCount(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getStreamXRunCount();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getStreamApiCode(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getStreamApiCode();
}

JNIEXPORT jint JNICALL
Java_com_pulsebridge_audio_NativeBridge_getStreamFormatCode(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getStreamFormatCode();
}

} // extern "C"
