# 天上飞 R8 裁剪保留规则

# app_process 入口（由无线 ADB 启动，必须保留精确类名与 main 方法签名）
-keep class com.tianshangfei.mobileuse.background.FlyHelperMain {
    public static void main(java.lang.String[]);
}

# AIDL 接口与服务端实现（跨进程 Binder 调用）
-keep class com.tianshangfei.mobileuse.background.IFlyShell { *; }
-keep class com.tianshangfei.mobileuse.background.IFlyShell$** { *; }
-keep class com.tianshangfei.mobileuse.background.FlyShellService { *; }

# Android 四大组件与 Manifest 注册类
-keep class com.tianshangfei.mobileuse.MainActivity { *; }
-keep class com.tianshangfei.mobileuse.AuthorizedClientsActivity { *; }
-keep class com.tianshangfei.mobileuse.SafetySettingsActivity { *; }
-keep class com.tianshangfei.mobileuse.AuditLogActivity { *; }
-keep class com.tianshangfei.mobileuse.SelfCheckActivity { *; }
-keep class com.tianshangfei.mobileuse.MobileUseForegroundService { *; }
-keep class com.tianshangfei.mobileuse.KeepAliveJobService { *; }
-keep class com.tianshangfei.mobileuse.KeepAliveReceiver { *; }
-keep class com.tianshangfei.mobileuse.background.BackgroundHandoffProvider { *; }
-keep class com.tianshangfei.mobileuse.wireless.WirelessDebugActivity { *; }
-keep class com.tianshangfei.mobileuse.wireless.WirelessPairingReceiver { *; }

# OkHttp 可选平台依赖（未引入 conscrypt/bouncycastle/openjsse）
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
