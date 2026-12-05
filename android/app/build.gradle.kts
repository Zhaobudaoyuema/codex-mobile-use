plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tianshangfei.mobileuse"
    compileSdk = 34

    buildFeatures {
        aidl = true
    }

    defaultConfig {
        applicationId = "com.tianshangfei.mobileuse"
        minSdk = 30
        targetSdk = 34
        versionCode = 35
        versionName = "0.10.4"
    }

    lint {
        checkReleaseBuilds = false
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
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
    // JVM 单测环境无 Android 内置 org.json,单独提供。
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // 仅 JVM 假 TLS 设备测试；不进入正式 APK。
    testImplementation("org.conscrypt:conscrypt-openjdk-uber:2.7.0")
}
