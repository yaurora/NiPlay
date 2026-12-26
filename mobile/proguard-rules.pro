# Keep readable stacktraces while enabling aggressive R8 dead-code removal
# on Compose, Media3, WorkManager, bcprov-jdk18on, and unused helpers.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.shilapi.xcertplay.media.SpeexEchoCanceller { *; }
-keep class com.shilapi.xcertplay.transport.LinuxI2cTransport { *; }
-keep class com.shilapi.xcertplay.airplay.NativeAirPlayChacha { *; }
-keep class com.shilapi.xcertplay.transport.UsbConfigurationNative { *; }
-keep class com.shilapi.xcertplay.network.LegacyHotspotRadio { *; }

-dontwarn org.bouncycastle.**
-dontwarn javax.**
-dontwarn java.lang.invoke.**
-dontwarn sun.misc.**
