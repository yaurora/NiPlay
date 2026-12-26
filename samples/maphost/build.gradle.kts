// Sample: how a launcher embeds DiPlay's live dashboard map. See docs/features/launcher-integration.md.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.diplay.maphost"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.diplay.maphost"
        minSdk = 19 // API 30 uses SurfaceControlViewHost; older units use the cross-process Surface sample.
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
