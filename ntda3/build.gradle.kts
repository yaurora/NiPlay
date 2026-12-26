import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
}

// Optional local-only input. CI and ordinary source builds contain no accessory identity.
val niplayAuthenticationAssets = providers.environmentVariable("NIPLAY_AUTH_ASSETS_DIR")
    .orNull?.takeIf { it.isNotBlank() }?.let { file(it).canonicalFile }

// Directories this build writes and deletes; an input inside them would be destroyed.
val niplayModuleBuildDir: File = layout.buildDirectory.get().asFile
val niplayStandaloneStaging: File = File(niplayModuleBuildDir, "standalone-assets")

// Checked at configuration time so every entry (preBuild included) stops before any delete.
niplayAuthenticationAssets?.let { source ->
    val buildDir = niplayModuleBuildDir.canonicalFile
    val inputDir = source.canonicalFile
    check(inputDir != buildDir && !inputDir.path.startsWith(buildDir.path + File.separator)) {
        "NIPLAY_AUTH_ASSETS_DIR must not point inside $buildDir: this module deletes build " +
            "outputs. Point it at the durable asset root instead."
    }
    val staging = niplayStandaloneStaging.canonicalFile
    for (name in listOf("identity.pk8", "certificate.p7b")) {
        val assetFile = inputDir.resolve("offline-mfi/$name")
        if (!assetFile.exists()) continue
        val resolved = assetFile.canonicalFile
        check(!resolved.path.startsWith(staging.path + File.separator)) {
            "$name resolves inside $staging: this build deletes that directory. " +
                "Point NIPLAY_AUTH_ASSETS_DIR at the durable asset root instead."
        }
    }
}

android {
    namespace = "com.shilapi.niplay.ntda3"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.shilapi.niplay.ntda3"
        minSdk = 19
        targetSdk = 19
        val resolvedVersionCode = providers.gradleProperty("niplayVersionCode")
            .orElse("1")
            .get()
            .trim()
            .toIntOrNull()
            ?.takeIf { it > 0 }
            ?: error("niplayVersionCode must be a positive integer")
        val resolvedVersionName = providers.gradleProperty("niplayVersionName")
            .orElse("0.1")
            .get()
            .trim()
            .ifEmpty { "0.1" }
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        fun escapeBuildConfigString(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"")

        val niplayGitStamp = providers.gradleProperty("niplayGitStamp")
            .orElse("local")
            .get()
            .replace("\"", "")
        val otaBaseUrl = providers.gradleProperty("niplayOtaBaseUrl")
            .orElse(providers.environmentVariable("NIPLAY_OTA_BASE_URL"))
            .orElse("")
            .get()
            .trim()
            .trimEnd('/')
        val otaToken = providers.gradleProperty("niplayOtaToken")
            .orElse(providers.environmentVariable("NIPLAY_OTA_TOKEN"))
            .orElse("")
            .get()
            .trim()

        buildConfigField("String", "GIT_BUILD_STAMP", "\"${escapeBuildConfigString(niplayGitStamp)}\"")
        buildConfigField("String", "OTA_BASE_URL", "\"${escapeBuildConfigString(otaBaseUrl)}\"")
        buildConfigField("String", "OTA_TOKEN", "\"${escapeBuildConfigString(otaToken)}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Product builds stay armeabi-v7a (default here and in CI). The bench emulator
        // overrides the same property with arm64-v8a so AGP matches the arm64-only AVD
        // (scripts/bench-emulator.sh); that variant is bench-only, never distributed.
        val targetAbis = providers.gradleProperty("xcertplayAbis").orElse("armeabi-v7a").get()
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }

        ndk {
            abiFilters.addAll(targetAbis)
        }
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        localeFilters += listOf("en", "zh-rCN")
        ignoreAssetsPattern =
            "!navigation_test.pcm:!byd-hud-icons:!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~"
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
        }
        create("standalone") {
            initWith(getByName("debug"))
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            isCrunchPngs = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            matchingFallbacks += listOf("debug")
        }
    }

    packaging {
        resources {
            excludes += listOf(
                "org/bouncycastle/pqc/**",
                "org/bouncycastle/x509/**",
                "META-INF/versions/**",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module",
                "kotlin/**",
                "DebugProbesKt.bin",
            )
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    // This is a sideloaded head-unit APK, not a Play-distributed modern app.
    lint {
        disable += "ExpiredTargetSdkVersion"
        // Build-time API 19 gate: direct calls to framework APIs newer than minSdk 19 fail the
        // build (the AudioTrack / concurrent-collections NoSuchMethodError class of car crash).
        // Reflection targets are out of scope here; see Api19RuntimeApiGuardTest for Java 8 APIs.
        error += listOf("NewApi", "DrawAllocation", "Recycle", "StaticFieldLeak", "WrongThread")
    }
}

val niplayAssetCopies = niplayAuthenticationAssets?.let { dir ->
    val target = File(layout.buildDirectory.asFile.get(), "standalone-assets")
    android.sourceSets.getByName("main").assets.srcDir(target)
    target
}

tasks.register("prepareStandaloneNtda3Authentication") {
    val source = niplayAuthenticationAssets
    val target = niplayAssetCopies
    if (source != null) inputs.dir(source)
    if (target != null) outputs.dir(target)
    doLast {
        require(source != null && target != null)
        target.deleteRecursively()
        target.mkdirs()
        for (name in listOf("identity.pk8", "certificate.p7b")) {
            val file = source.resolve("offline-mfi/$name")
            require(file.isFile && file.length() > 0) { "Standalone authentication file is missing: $name" }
            val destination = File(target, "offline-mfi/$name")
            destination.parentFile.mkdirs()
            file.copyTo(destination, overwrite = true)
        }
    }
}
if (niplayAssetCopies != null) {
    tasks.named("preBuild") { dependsOn("prepareStandaloneNtda3Authentication") }
}

val niplayCredentialAssets = files(android.sourceSets.flatMap { source ->
    source.assets.directories.map { directory ->
        fileTree(directory) {
            include("**/offline-mfi/**", "**/*.pk8", "**/*.p7b", "**/*.key",
                "**/*.pem", "**/*.p12", "**/*.pfx", "**/*.jks", "**/*.keystore")
        }
    }
})

val rejectBundledNtda3Credentials by tasks.registering {
    group = "verification"
    description = "Reject unexpected credential files in the Ntda3 APK assets."
    val filesToCheck = niplayCredentialAssets
    val allowed = niplayAssetCopies?.let { dir ->
        listOf("identity.pk8", "certificate.p7b").map { File(dir, "offline-mfi/$it").canonicalFile }.toSet()
    } ?: emptySet()
    inputs.files(filesToCheck)
    doLast {
        check(allowed.all { it.isFile }) { "Explicit local authentication assets are incomplete" }
        val unexpected = filesToCheck.files.filter { it.canonicalFile !in allowed }
        check(unexpected.isEmpty()) { "Unexpected credential files in Ntda3 APK assets" }
    }
}
tasks.named("preBuild") { dependsOn(rejectBundledNtda3Credentials) }
if (niplayAssetCopies != null) {
    tasks.named("rejectBundledNtda3Credentials") { dependsOn("prepareStandaloneNtda3Authentication") }
}

val verifyStandaloneNtda3Authentication by tasks.registering {
    group = "verification"
    description = "Require explicit runtime authentication input for a standalone car-test Ntda3 APK."
    val directory = niplayAuthenticationAssets
    doLast {
        check(directory != null) {
            "Standalone Ntda3 car builds require NIPLAY_AUTH_ASSETS_DIR; assembleDebug alone is source-only."
        }
        check(listOf("identity.pk8", "certificate.p7b").all {
            directory.resolve("offline-mfi/$it").let { file -> file.isFile && file.length() > 0 }
        }) { "Standalone CarPlay authentication files are missing or empty" }
    }
}
tasks.named("preBuild") { mustRunAfter(verifyStandaloneNtda3Authentication) }
// The installable car-test APK gets its own name so a source/CI build of :ntda3 cannot
// overwrite it at outputs/apk/debug/ntda3-debug.apk.
val standaloneDebugApk = layout.buildDirectory.file("standalone-apk/ntda3-standalone-debug.apk")
tasks.register("assembleStandaloneDebug") {
    group = "build"
    description = "Build a standalone Ntda3 car-test APK with explicitly provisioned authentication."
    dependsOn(verifyStandaloneNtda3Authentication, "assembleStandalone")
    val source = niplayAuthenticationAssets
    val debugApk = layout.buildDirectory.file("outputs/apk/standalone/ntda3-standalone.apk")
    val publishedApk = standaloneDebugApk
    if (source != null) inputs.dir(source)
    inputs.file(debugApk)
    outputs.file(publishedApk)
    doLast {
        val built = debugApk.get().asFile
        check(built.isFile) { "Expected the packaged debug APK at ${built.path}" }
        check(source != null) {
            "Standalone Ntda3 car builds require NIPLAY_AUTH_ASSETS_DIR; assembleDebug alone is source-only."
        }
        ZipFile(built).use { zip ->
            for (name in listOf("identity.pk8", "certificate.p7b")) {
                val entry = zip.getEntry("assets/offline-mfi/$name")
                check(entry != null && entry.size > 0L) {
                    "Packaged authentication asset is missing or empty in ${built.name}: $name"
                }
                // Sealed comparison: the packaged bytes must be the provisioned ones.
                val packaged = zip.getInputStream(entry).readBytes()
                val provisioned = source.resolve("offline-mfi/$name").readBytes()
                check(packaged.contentEquals(provisioned)) {
                    "Packaged authentication asset does not match the provisioned source: $name"
                }
            }
        }
        val target = publishedApk.get().asFile
        val parent = target.parentFile
        if (!parent.isDirectory) check(parent.mkdirs()) { "Could not create ${parent.path}" }
        // Fails loudly (UnsupportedOperationException) rather than publishing into a wider mode.
        Files.setPosixFilePermissions(parent.toPath(), PosixFilePermissions.fromString("rwx------"))
        // Same-directory temp then atomic replace: a failed copy never truncates the last good APK.
        val temporary = File(parent, ".${target.name}.tmp-${System.nanoTime()}")
        try {
            built.copyTo(temporary, overwrite = true)
            check(temporary.length() == built.length()) { "Standalone APK copy is incomplete" }
            Files.setPosixFilePermissions(temporary.toPath(), PosixFilePermissions.fromString("rw-------"))
            Files.move(
                temporary.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } finally {
            if (temporary.exists() && !temporary.delete()) {
                logger.warn("Left task-owned temporary file behind: ${temporary.path}")
            }
        }
    }
}

dependencies {
    compileOnly(libs.androidx.annotation)
    implementation(project(":shared"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("org.mockito:mockito-core:5.20.0")
    // First instrumentation dependencies in this repo (2026-11-07): the bench emulator rig
    // (scripts/bench-emulator.sh) needed a runner on the API 24 arm64 AVD. All three are
    // minSdk 19 compatible, so the arm32 product build is unaffected.
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:rules:1.5.0")
}
