# BYD and modern-Android entry points launched by app_process from the installed classpath.
-keep class com.shilapi.xcertplay.hud.Byd13CatalogProbeMain {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.hud.BydAmbientLightTool {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.hud.BydCallPopupTool {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.hud.BydCarMusicRhythmTool {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.hud.BydCarPlayCallTool {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.hud.BydClusterSongTool {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.network.CarHotspotStartMain {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.network.HotspotJoinRepairMain {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.network.WifiScanPauseMain {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.transport.IphoneUsbGrantTool {
    public static void main(java.lang.String[]);
}

# Geely/Lynk AIDL interfaces bound across process boundaries.
-keep class com.geely.lib.oneosapi.input.** { *; }

# WorkManager worker instantiated via reflection.
-keep class com.shilapi.xcertplay.update.BackgroundUpdateWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
