plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    jvmToolchain(17)
}

// Marmot (White Noise) chats: MarmotKit 0.23.0 from the official release
// (github.com/marmot-protocol/mdk, tag marmotkit-v0.23.0, marmotkit-android-0.23.0.zip,
// sha256 8592bc2731f72e25b306eb9be85629f6c8a06eb9f4b2a3fae611e0c7449fe476), unpacked outside
// the repo because its native libraries are large. Override the folder with -Pminipod.marmotkit.dir=...
val marmotKitDir: File = providers.gradleProperty("minipod.marmotkit.dir").orNull?.let { file(it) }
    ?: File(System.getProperty("user.home"), "Library/Caches/minipod-marmotkit/0.23.0/marmotkit-android-0.23.0")
if (!marmotKitDir.resolve("kotlin").isDirectory) {
    throw GradleException("MarmotKit not found at $marmotKitDir. Download marmotkit-android-0.23.0.zip from " +
        "https://github.com/marmot-protocol/mdk/releases/tag/marmotkit-v0.23.0, check its sha256, unzip it there " +
        "(or pass -Pminipod.marmotkit.dir=...).")
}

android {
    namespace = "net.minipod.android"
    compileSdk = 36
    ndkVersion = "28.0.13004108"

    defaultConfig {
        applicationId = "net.minipod.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 21
        versionName = "2.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        // MiniPod to try on a phone: full speed (a debug build is far slower), and installed
        // next to the store version instead of replacing it. Never uploaded to the store.
        create("preview") {
            initWith(getByName("release"))
            // Optimized like the store build, so it scrolls and plays as smoothly as the real app.
            isMinifyEnabled = true
            applicationIdSuffix = ".preview"
            versionNameSuffix = "-preview"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            // Emulator (x86_64) and phones (arm64) only: MarmotKit's native library is large.
            // -Pminipod.abis=x86_64 for a smaller emulator-only build.
            ndk { abiFilters += (providers.gradleProperty("minipod.abis").orNull ?: "x86_64,arm64-v8a").split(",") }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

     buildFeatures {
        compose = true
    }

    // Android 15 (API 35) introduces 16 KB memory page size on Pixel Tablet and other
    // larger-screen devices. Native .so files must be page-aligned to install on those
    // devices, and AGP must store them uncompressed/aligned in the APK.
    // useLegacyPackaging = false is the documented switch — together with a 16 KB-aligned
    // secp256k1-kmp this clears the "Some libraries have LOAD segments not aligned at
    // 16 KB boundaries" warning Android Studio shows on the Pixel Tablet emulator.
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    sourceSets {
        getByName("main") {
            @Suppress("DEPRECATION")
            kotlin.srcDir(marmotKitDir.resolve("kotlin"))
            @Suppress("DEPRECATION")
            jniLibs.srcDir(marmotKitDir.resolve("jniLibs"))
        }
    }
}

dependencies {
    // MarmotKit's generated Kotlin calls its native library through JNA.
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    // Notifications for private notes (only started once the person turns them on).
    implementation(libs.firebase.messaging)
    implementation(libs.kotlinx.coroutines.play.services)
    // Compose BOM
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.compose.foundation)

    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    // Koin DI
    implementation(libs.koin.android)
    implementation(libs.koin.compose)

    // Media3 / ExoPlayer
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource)
    implementation(libs.media3.database)

    // Network
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.gson)

    // Storage
    implementation(libs.androidx.datastore)
    implementation(libs.androidx.security.crypto)

    // Biometric auth (gate private-key reveal + wallet spend)
    implementation(libs.androidx.biometric)

    // Crypto
    implementation(libs.secp256k1.kmp)
    implementation(libs.bouncy.castle)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // QR codes
    implementation(libs.zxing.core)

    // Image
    implementation(libs.coil)

    // Logging
    implementation(libs.timber)

    // Reads the invite that came along with a Play Store install (InstallInvite)
    implementation(libs.install.referrer)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.secp256k1.kmp.jvm) // signatures in tests that run on the computer
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
