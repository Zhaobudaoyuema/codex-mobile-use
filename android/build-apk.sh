#!/usr/bin/env bash
# 构建 debug APK + 运行 JVM 单测。
# 前置:JDK17 / Android SDK(platforms-34, build-tools 34.0.0, platform-tools)/ gradle 8.7。
# 默认读取以下环境变量,未设置时回退到本机 tianshangfei-toolchain 约定位置。
set -euo pipefail

TOOLCHAIN="${MOBILE_USE_TOOLCHAIN:-$HOME/.cache/tianshangfei-toolchain}"
export JAVA_HOME="${JAVA_HOME:-$TOOLCHAIN/jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/34.0.0:$PATH"

GRADLE="${GRADLE:-$TOOLCHAIN/gradle/gradle-8.7/bin/gradle}"
cd "$(dirname "$0")"

echo "JAVA_HOME=$JAVA_HOME"
echo "ANDROID_HOME=$ANDROID_HOME"
"$JAVA_HOME/bin/java" -version 2>&1 | head -1

"$GRADLE" assembleDebug testDebugUnitTest --console=plain "$@"