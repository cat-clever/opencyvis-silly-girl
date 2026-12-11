import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "ai.sillygirl"
    compileSdk = 36

    // Platform signing: only enable if platform-key/platform.jks exists.
    // Without it, builds use the default debug keystore.
    val platformKeyFile = file("../platform-key/platform.jks")
    if (platformKeyFile.exists()) {
        signingConfigs {
            create("platform") {
                storeFile = platformKeyFile
                storePassword = System.getenv("PLATFORM_STORE_PASSWORD") ?: "android"
                keyAlias = System.getenv("PLATFORM_KEY_ALIAS") ?: "platform"
                keyPassword = System.getenv("PLATFORM_KEY_PASSWORD") ?: "android"
            }
        }
    }

    // Formal release signing for the standard flavor.
    // Reads from CI env vars first, then local android/keystore/keystore.properties.
    val releaseKeystorePropsFile = file("../keystore/keystore.properties")
    val releaseKeystoreProps = Properties().apply {
        if (releaseKeystorePropsFile.exists()) {
            releaseKeystorePropsFile.inputStream().use { load(it) }
        }
    }
    val envKeystorePath = System.getenv("RELEASE_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    val releaseKeyFile = when {
        envKeystorePath != null -> file(envKeystorePath)
        releaseKeystoreProps.getProperty("storeFile") != null ->
            file(releaseKeystoreProps.getProperty("storeFile"))
        else -> null
    }
    val releaseStorePassword = System.getenv("RELEASE_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: releaseKeystoreProps.getProperty("storePassword")
    val releaseKeyAlias = System.getenv("RELEASE_KEY_ALIAS")?.takeIf { it.isNotBlank() }
        ?: releaseKeystoreProps.getProperty("keyAlias")
        ?: "sillygirl"
    val releaseKeyPassword = System.getenv("RELEASE_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: releaseKeystoreProps.getProperty("keyPassword")
        ?: releaseStorePassword

    if (releaseKeyFile != null && releaseKeyFile.exists() && !releaseStorePassword.isNullOrBlank()) {
        signingConfigs {
            create("standardRelease") {
                storeFile = releaseKeyFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    defaultConfig {
        applicationId = "ai.sillygirl"
        minSdk = 30  // Android 11+ for SurfaceControl.screenshot()
        targetSdk = 36
        versionCode = 228
        versionName = "2.2.8"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=none"
            }
        }
    }

    lint {
        // System app uses hidden APIs and runs on a known SDK — NewApi is a false positive.
        abortOnError = false
    }

    flavorDimensions += "privilege"
    productFlavors {
        create("system") {
            dimension = "privilege"
        }
        create("standard") {
            dimension = "privilege"
            applicationIdSuffix = ".standard"
        }
    }

    buildTypes {
        debug {
            if (signingConfigs.findByName("platform") != null) {
                signingConfig = signingConfigs.getByName("platform")
            }
        }
        release {
            isMinifyEnabled = false
            // Ship arm64-v8a only in release APKs (jniLibs/proot is arm64-only anyway).
            // Cuts native CMake builds by 4x and significantly reduces APK size.
            ndk {
                abiFilters += "arm64-v8a"
            }
            if (signingConfigs.findByName("platform") != null) {
                signingConfig = signingConfigs.getByName("platform")
            }
        }
    }

    // Standard flavor uses the dedicated release.jks when configured (so local
    // builds and GitHub Releases share one permanent signing identity), falling
    // back to the default debug keystore for unconfigured contributor builds.
    androidComponents {
        onVariants { variant ->
            if (variant.flavorName == "standard") {
                val cfg = signingConfigs.findByName("standardRelease")
                    ?: signingConfigs.getByName("debug")
                variant.signingConfig.setConfig(cfg)
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/jni/CMakeLists.txt")
        }
    }

    buildFeatures {
        viewBinding = true
        aidl = true
        prefab = true
    }

    androidResources {
        // The Alpine rootfs is a tar archive read straight from assets.
        noCompress += listOf("tar", "tar.gz", "tgz", "proot-aarch64", "metadb", "dat", "mmdb")
        // Keep dotfiles (default_mount/root/.ashrc); the default AAPT pattern
        // drops everything starting with a dot.
        ignoreAssetsPattern =
            "!.svn:!.git:!.ds_store:!*.scc:!CVS:!thumbs.db:!picasa.ini:!*~"
    }

    packaging {
        resources {
            // Bouncy Castle OSGI manifests conflict
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
        jniLibs {
            // proot and its ELF loaders are executed from nativeLibraryDir,
            // so they must be extracted rather than mmap'd from the APK.
            useLegacyPackaging = true
            excludes += listOf("**/libonnxruntime.so", "**/libsherpa-onnx-jni.so")
        }
    }
}

dependencies {
    // Hidden APIs accessed via reflection at runtime — no compile-time stubs needed

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.preference:preference-ktx:1.2.1")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // On-device streaming ASR. Sherpa 8.5.1's JNI library is linked against
    // ONNX Runtime 1.24.3; exclude the stale transitive lib-onnx package.
    implementation("com.bihe0832.android:lib-sherpa-onnx:8.5.1") {
        exclude(group = "com.bihe0832.android", module = "lib-onnx")
    }
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.24.3")

    // Lifecycle (process-wide foreground/background detection for OverlayService)
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.lifecycle:lifecycle-common-java8:2.8.7")

    // OkHttp for LLM API calls
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Markdown rendering for chat messages
    val markwonVersion = "4.6.2"
    implementation("io.noties.markwon:core:$markwonVersion") {
        exclude(group = "org.jetbrains", module = "annotations-java5")
    }
    implementation("io.noties.markwon:ext-strikethrough:$markwonVersion") {
        exclude(group = "org.jetbrains", module = "annotations-java5")
    }
    implementation("io.noties.markwon:ext-tables:$markwonVersion") {
        exclude(group = "org.jetbrains", module = "annotations-java5")
    }
    implementation("io.noties.markwon:ext-tasklist:$markwonVersion") {
        exclude(group = "org.jetbrains", module = "annotations-java5")
    }
    implementation("io.noties.markwon:linkify:$markwonVersion") {
        exclude(group = "org.jetbrains", module = "annotations-java5")
    }

    // QR code generation (Feishu bot registration / Web Remote)
    implementation("com.google.zxing:core:3.4.1")

    // JSON parsing
    implementation("org.json:json:20240303")

    // Room
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // Shizuku SDK (user-space shell service via bindUserService)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // ADB pairing native (BoringSSL for SPAKE2 + HKDF + AES-GCM)
    implementation("io.github.vvb2060.ndk:boringssl:20250114")
    implementation("org.lsposed.libcxx:libcxx:27.0.12077973")
    // ADB key management (X.509 cert generation) + TLS with exportKeyingMaterial
    implementation("org.bouncycastle:bcpkix-jdk18on:1.80")
    implementation("org.conscrypt:conscrypt-android:2.5.3")

    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.14.0")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("io.mockk:mockk:1.13.12")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("app.cash.turbine:turbine:1.2.0")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
