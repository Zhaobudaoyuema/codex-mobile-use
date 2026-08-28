plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nami.mobileuse"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.nami.mobileuse"
        minSdk = 30
        targetSdk = 34
        versionCode = 3
        versionName = "0.3.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // 主代码用 Android 内置 org.json(android.jar),不额外 implementation 以免 duplicate class。
    // WebSocket 客户端(主动连 Relay 的 WSS/WS 通道)。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.core:core-ktx:1.13.1")
    // JVM 单测环境无 Android 内置 org.json,单独提供。
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
