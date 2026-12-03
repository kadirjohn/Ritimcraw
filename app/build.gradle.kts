plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.ritim.ritimcraw"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "com.kadirjohn.ritimcraw"
        minSdk = 34
        targetSdk = 36
        versionCode = 2
        versionName = "1.0-rc1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // In-app updater (WP 12.1, F11): the trusted GitHub owner/repo whose
        // releases carry update.json + the APK. Off in the debug build below.
        buildConfigField("String", "UPDATE_REPO", "\"kadirjohn/Ritimcraw\"")
        buildConfigField("boolean", "UPDATER_ENABLED", "true")

        ndk {
            // One ABI only (sprint plan Global Constraints).
            abiFilters += "arm64-v8a"
        }
    }

    // NDK 30.0.16248370 + the SDK's CMake 4.1.2 build librawedit_jni.so from
    // app/src/main/cpp (which pulls in core/ as a static lib). The version
    // pin is required: AGP defaults to CMake 3.22.1, which is not installed
    // (CXX1300), so point it at the only installed SDK CMake.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
    }
    ndkVersion = "30.0.16248370"

    // LiteRT 2.4.1 runtime + GPU accelerator (WP 11.1, prebuilt, see
    // third_party/litert/BUILD_INFO.txt). Packaged as plain jniLibs: the
    // native ML code dlopens libLiteRt.so, which loads the accelerator by
    // name. An absent directory packages nothing (ML then reports Unsupported).
    sourceSets["main"].jniLibs.srcDir(rootProject.file("third_party/litert/jni"))

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // The .debug package is a separate app with its own signer; it
            // never updates itself from release builds (WP 12.1).
            buildConfigField("boolean", "UPDATER_ENABLED", "false")
        }
        release {
            // E5 release-readiness branch: R8 minification is ON for the
            // first time (main keeps isMinifyEnabled = false; merging this
            // is the owner's call). The rules that make it safe live in
            // proguard-rules.pro: the JNI bridge's symbol-named native
            // methods (NativeSource), the classes it constructs through
            // FindClass (FrameInfoK, ContainerIdentityK), the Runnable
            // listener it invokes, and every wire enum persisted BY NAME
            // (ExportSettingsWire, ExportStore rows, metadata records,
            // timeline tracks, proxy signature — renamed constants would
            // silently re-stale every proxy and refuse old project files).
            isMinifyEnabled = true
            // Resource shrinking rides along: the debug-only screens are
            // BuildConfig.DEBUG-gated, so the R8 tree-shaker prunes their
            // code paths and the unused strings go with them.
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    // Offline builds: the release lint-vital task needs lint jars that are
    // not in the Gradle cache and cannot be downloaded, so vital lint is
    // disabled for release (unit tests + the desktop C++ suite still gate
    // every commit).
    lint {
        checkReleaseBuilds = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        // PreviewMetrics (the debug-only latency/fps harness) reads
        // BuildConfig.DEBUG to gate its logcat output.
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    // Core icons only: material-icons-extended is NOT in the offline Gradle
    // cache (BOM maps it to 1.7.0 but no artifact was ever downloaded).
    // material-icons-core 1.7.0 is cached (transitive via material3 1.3.0).
    implementation("androidx.compose.material:material-icons-core")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    // GPU proxy path (G3, docs/PROXY_PLAN.md): Transformer (transcode) +
    // effect (Presentation downscale) + common. Versions live in
    // gradle/libs.versions.toml (media3 = 1.5.1, kept pinned).
    implementation(libs.media3.transformer)
    implementation(libs.media3.effect)
    implementation(libs.media3.common)
    // HEIF/AVIF still writer (AvifWriter, 10-bit AVIF photo export).
    implementation(libs.androidx.heifwriter)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}