#!/bin/bash
# 命令行打包脚本。JDK / SDK / Gradle 路径通过环境变量提供：
#   JAVA_HOME          JDK 17 安装目录
#   ANDROID_SDK_ROOT   Android SDK 目录
#   GRADLE_USER_HOME   Gradle 缓存目录（可选）
# 未提供签名密钥时默认打出 debug 包；release 包需自备 keystore.properties。
set -e

: "${JAVA_HOME:?请先设置 JAVA_HOME（JDK 17）}"
: "${ANDROID_SDK_ROOT:?请先设置 ANDROID_SDK_ROOT}"
export PATH="$JAVA_HOME/bin:$PATH"

unset http_proxy https_proxy all_proxy HTTP_PROXY HTTPS_PROXY ALL_PROXY PROXY

cd "$(dirname "$0")"
gradle :app:assembleDebug --no-daemon --console=plain

APK="app/build/outputs/apk/debug/app-debug.apk"
echo "=== 产物 ==="
ls -lh "$APK"
