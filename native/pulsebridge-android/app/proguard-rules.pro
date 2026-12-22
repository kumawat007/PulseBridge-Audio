# PulseBridge v2.0.0 ProGuard / R8 Release Keep Rules (Zero Shizuku / Zero Hidden APIs)

-keepclasseswithmembernames class * {
    native <methods>;
}

-keep class com.pulsebridge.audio.NativeBridge { *; }
-keep class com.pulsebridge.audio.AudioRelayService { *; }
-keep class com.pulsebridge.audio.AudioRelayService$* { *; }
-keep class com.pulsebridge.audio.AudioDeviceMonitor { *; }
