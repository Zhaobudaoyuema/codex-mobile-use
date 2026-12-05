import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val privateProps = Properties().apply {
    val file = rootProject.file("local.private.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

fun privateSetting(key: String): String {
    val raw = System.getenv(key)?.takeIf { it.isNotBlank() }
        ?: privateProps.getProperty(key)?.trim().orEmpty()
    return raw.replace("\\", "\\\\").replace("\"", "\\\"")
}

android {
    namespace = "com.tianshangfei.mobileuse"
    compileSdk = 34

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.tianshangfei.mobileuse"
        minSdk = 30
        targetSdk = 34
        versionCode = 43
        versionName = "0.10.12"

        buildConfigField("String", "DEFAULT_RELAY_URL", "\"${privateSetting("MOBILE_USE_RELAY_URL")}\"")
        buildConfigField("String", "DEFAULT_UPDATE_URL", "\"${privateSetting("MOBILE_USE_UPDATE_URL")}\"")
        buildConfigField("String", "DEVICE_SECRET", "\"${privateSetting("MOBILE_USE_DEVICE_SECRET")}\"")
        buildConfigField("String", "OPERATOR_PUBKEY", "\"${privateSetting("MOBILE_USE_OPERATOR_PUBKEY")}\"")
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
