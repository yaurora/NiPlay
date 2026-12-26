plugins {
    id("com.android.application")
}

// Minimal bench test app for NTDA3 stock Wi-Fi Direct (Wi-Di) discovery & connection.
// Not part of any product build.
android {
    namespace = "com.shilapi.ntda3widi"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.shilapi.ntda3widi"
        minSdk = 19
        targetSdk = 19
        versionCode = 1
        versionName = "1.0"
    }

    // Sideloaded head-unit APK, not a Play-distributed app.
    lint {
        disable += "ExpiredTargetSdkVersion"
        // Same minSdk 19 gate as :ntda3 and :ntda3usb: this app runs on the API 19 unit.
        error += listOf("NewApi", "WrongThread")
    }
}

dependencies {
    compileOnly(libs.androidx.annotation)
    testImplementation("junit:junit:4.13.2")
}
