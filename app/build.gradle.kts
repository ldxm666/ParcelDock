plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.crola.pickup"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.ldxm666.parceldock"
        minSdk = 28
        targetSdk = 35
        versionCode = 10011
        versionName = "1.0.5"
        // Match existing arm64-v8a jniLibs and drop ~29 MB of unused x86/x86_64/32-bit ML Kit libs.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    composeCompiler {
        stabilityConfigurationFile = layout.projectDirectory.file("compose_compiler_config.conf")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        resources {
            excludes += setOf("META-INF/*.kotlin_module")
        }
    }
}

dependencies {
    // Hook-process side: compile-only, never bundled into the UI classpath.
    compileOnly(files("../libs/libxposed-api-102.jar"))

    // UI only. Nothing here is referenced by PickupModule / core / hook.
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    // Keep the optional Douyin sign-in page separate from other providers' WebView sessions.
    implementation("androidx.webkit:webkit:1.12.1")

    // Frosted-glass bottom bar. Apache-2.0, built against Compose 1.7.x / Kotlin 2.0.21.
    implementation("dev.chrisbanes.haze:haze:1.1.0")

    // Transport experiment: PDD's own stack is OkHttp (HTTP/2); HttpURLConnection gets 54011.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Offline on-device Chinese + Latin OCR for floating-bubble screen capture (UI/service process only).
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    // Decode the actual Code 128 bars on user-initiated captures, including the check symbol.
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4:1.7.6")
    testImplementation("org.json:json:20240303")
}

tasks.withType<Test>().configureEach {
    // Each Android fixture owns its application and SQLite singleton.
    forkEvery = 1
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
}
