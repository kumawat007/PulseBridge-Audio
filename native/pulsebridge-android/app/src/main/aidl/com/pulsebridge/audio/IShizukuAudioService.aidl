package com.pulsebridge.audio;

interface IShizukuAudioService {
    void destroy() = 16777114;
    String isolateMediaToSpeaker(int speakerType, String speakerAddress, boolean forceMediaSpeaker) = 1;
    String clearMediaIsolation() = 2;
    String probeAudioRouting() = 3;
    String setOtherAppsVolume(int excludeUid, float volumeScalar) = 4;
    String probeActiveAppsPlayback(int excludeUid) = 5;
}
