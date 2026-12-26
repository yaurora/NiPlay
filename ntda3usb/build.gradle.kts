plugins {
    id("com.android.application")
}

// Bench utility for the NTDA3 head unit: one tap switches the USB OTG port to
// device mode so adb works after a reboot. Not part of any product build.
android {
    namespace = "com.shilapi.ntda3usb"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.shilapi.ntda3usb"
        minSdk = 19
        targetSdk = 19
        versionCode = 1
        versionName = "1.3"
    }

    // Sideloaded head-unit APK, not a Play-distributed app.
    lint {
        disable += "ExpiredTargetSdkVersion"
        // Same minSdk 19 gate as :ntda3: this utility runs on the car.
        error += listOf("NewApi", "WrongThread")
    }
}

dependencies {
    compileOnly(libs.androidx.annotation)
    testImplementation("junit:junit:4.13.2")
}
