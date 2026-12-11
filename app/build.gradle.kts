plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.amyrmo.damavand.lite"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.amyrmo.damavand.rust"
        minSdk = 26
        targetSdk = 34
        versionCode = (project.property("damavand.versionCode") as String).toInt()
        versionName = project.property("damavand.versionName") as String
        vectorDrawables { useSupportLibrary = true }
    }

    // The lite branch still carries the old monolith tree (shared/, old
    // app/src/main/). The fresh Lite sources live under app/src/lite/ so
    // the old tree is never compiled; jniLibs still come from the CI's
    // fetch location (app/src/main/jniLibs).
    sourceSets {
        getByName("main") {
            java.srcDirs("src/lite/java")
            res.srcDirs("src/lite/res")
            manifest.srcFile("src/lite/AndroidManifest.xml")
            assets.srcDirs("src/lite/assets")
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }

    buildFeatures {
        // SettingsScreen reads BuildConfig.VERSION_NAME / VERSION_CODE.
        buildConfig = true
    }

    buildTypes {
        release {
            // 2.0.0: R8/minify deliberately OFF. The 1.1.x builds (AGP 9 +
            // R8 full mode) died on launch twice with no proven cause, so
            // every unproven build variable is removed until the app is
            // proven to open on-device. The APK is native-lib dominated
            // anyway; minify saves ~1 MB of dex at most.
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Keep the unused core .so files (fetched by tools/get-cores.sh so the
    // CI verify step passes) OUT of the APK: the rust variant ships only
    // the DMcore core (libxray_ffi + libxray_mobile_jni, from
    // dmcore-mobile-0.11.4.aar, fetched in CI) and the hev tun bridge.
    // useLegacyPackaging = true stores native libs uncompressed AND the
    // manifest sets android:extractNativeLibs="true" (the Khazar-proven
    // combination) so the JNI loader can always find them.
    packaging {
        jniLibs {
            useLegacyPackaging = true
            excludes += setOf(
                "lib/arm64-v8a/libtor.so",
                "lib/arm64-v8a/libobfs4proxy.so",
                "lib/arm64-v8a/libsnowflake.so",
                "lib/arm64-v8a/libconjure.so",
                "lib/arm64-v8a/libsnispoof.so",
                "lib/arm64-v8a/libzeptun-jni.so",
                "lib/arm64-v8a/libzeptun.so",
                "lib/armeabi-v7a/libtor.so",
                "lib/armeabi-v7a/libobfs4proxy.so",
                "lib/armeabi-v7a/libsnowflake.so",
                "lib/armeabi-v7a/libconjure.so",
                "lib/armeabi-v7a/libsnispoof.so",
                "lib/armeabi-v7a/libzeptun-jni.so",
                "lib/armeabi-v7a/libzeptun.so",
                "lib/x86_64/libtor.so",
                "lib/x86_64/libobfs4proxy.so",
                "lib/x86_64/libsnowflake.so",
                "lib/x86_64/libconjure.so",
                "lib/x86_64/libsnispoof.so",
                "lib/x86_64/libzeptun-jni.so",
                "lib/x86_64/libzeptun.so",
            )
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}


dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    // BOM-managed material3 (1.3.0) — restored 2026-11-21: the 1.5.0 pin revert
    // accidentally dropped this line entirely, and CI run 44879547946 went red
    // on 123 unresolved material3 references.
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    // 1.0.1.8 (Portal): morphing shapes live in PortalHomeScreen.kt, built
    // directly on graphics-shapes — material3 stays on the BOM's 1.3.0.
    // (Pinning material3 1.5.0 pulled Compose 1.12, which needs compileSdk 37
    // + AGP 9; CI run 44877422449 went red on 22 dependency errors.)
    implementation("androidx.graphics:graphics-shapes:1.0.1")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    // 1.0.7 (U-19 fix): repeatOnLifecycle lives here — without it
    // StatsScreen's RESUMED-gated loop does not compile.
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("io.coil-kt.coil3:coil-compose:3.0.4")
    implementation("io.coil-kt.coil3:coil-svg:3.0.4")
    // 3.1.0 (PattNG): QR codes for sharing a profile (pure Java, no Android dep).
    implementation("com.google.zxing:core:3.5.3")
    // 1.0.11 (ZedSecure SubscriptionsSheet): drag reorder of the
    // subscription list (sh.calvin.reorderable 3.1.0, same version).
    implementation("sh.calvin.reorderable:reorderable:3.1.0")
    // 3.2.0 (PattNG): QR scan import (CameraX + ML Kit, Play Services variant).
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation("com.google.android.gms:play-services-mlkit-barcode-scanning:18.3.1")
    implementation(files("libs/dmcore-mobile-0.11.4.aar"))
    testImplementation("junit:junit:4.13.2")
}
