# PulseBridge ProGuard / R8 Release Keep Rules

-keepclasseswithmembernames class * {
    native <methods>;
}

-keep class com.pulsebridge.audio.NativeBridge { *; }
-keep class com.pulsebridge.audio.AudioRelayService { *; }
-keep class com.pulsebridge.audio.AudioRelayService$* { *; }
-keep class com.pulsebridge.audio.AudioDeviceMonitor { *; }
-keep class com.pulsebridge.audio.ShizukuAudioRouter { *; }
-keep class com.pulsebridge.audio.ShizukuUiState { *; }

# Keep Shizuku API & HiddenApiBypass reflection entrypoints
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn org.lsposed.hiddenapibypass.**
-dontwarn android.media.**
-dontwarn android.os.ServiceManager

# Keep Shizuku UserService constructors and AIDL IPC classes
-keep class com.pulsebridge.audio.ShizukuAudioUserService {
    <init>();
    <init>(android.content.Context);
    public <methods>;
}
-keep class com.pulsebridge.audio.IShizukuAudioService { *; }
-keep class com.pulsebridge.audio.IShizukuAudioService$* { *; }
-keep class * implements android.os.IInterface { *; }
-keep class * extends android.os.Binder { *; }
-keep class **$Stub { *; }
-keep class **$Stub$Proxy { *; }
