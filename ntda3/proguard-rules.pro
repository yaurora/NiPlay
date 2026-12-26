# Keep readable stacktraces while enabling aggressive R8 dead-code removal
# on third-party dependencies (bcprov-jdk18on, unused helpers, unused stdlib).
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# Checked-in AIDL Binder stubs handed to vendor AnwSdkService over parent delegation.
-keep class com.anwsdk.service.** { *; }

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
