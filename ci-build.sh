#!/usr/bin/env bash
# legado 云端构建脚本（Gitee Go / GitHub Actions 通用）
# 用法：bash ci-build.sh
set -euo pipefail

log() { echo -e "\n=== $* ==="; }

log "环境信息"
uname -a || true
echo "CPU: $(nproc) 核"
free -m || true
df -h . || true

# ---------- JDK 17 ----------
jdk_ok() {
  if command -v java >/dev/null 2>&1; then
    java -version 2>&1 | grep -q 'version "17' && return 0
  fi
  return 1
}

if jdk_ok; then
  log "已有 JDK 17：$(java -version 2>&1 | head -1)"
else
  log "安装 JDK 17 (Temurin)"
  mkdir -p "$HOME/tools"
  JDK_TGZ="$HOME/tools/jdk17.tar.gz"
  curl -fL --retry 3 --connect-timeout 20 -o "$JDK_TGZ" \
    "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse" \
  || curl -fL --retry 3 --connect-timeout 20 -o "$JDK_TGZ" \
    "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jdk/x64/linux/OpenJDK17U-jdk_x64_linux_hotspot_17.0.13_11.tar.gz"
  mkdir -p "$HOME/tools/jdk17"
  tar xzf "$JDK_TGZ" -C "$HOME/tools/jdk17" --strip-components=1
  export JAVA_HOME="$HOME/tools/jdk17"
  export PATH="$JAVA_HOME/bin:$PATH"
  java -version
fi

# ---------- Android SDK ----------
SDK_DIR="$HOME/android-sdk"
CT_ZIP="$HOME/tools/cmdline-tools.zip"

if [ ! -x "$SDK_DIR/cmdline-tools/latest/bin/sdkmanager" ]; then
  log "安装 Android cmdline-tools"
  mkdir -p "$HOME/tools" "$SDK_DIR/cmdline-tools"
  curl -fL --retry 3 --connect-timeout 20 -o "$CT_ZIP" \
    "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" \
  || curl -fL --retry 3 --connect-timeout 20 -o "$CT_ZIP" \
    "https://mirrors.cloud.tencent.com/AndroidSDK/commandlinetools-linux-11076708_latest.zip"
  cd "$SDK_DIR/cmdline-tools"
  if command -v unzip >/dev/null 2>&1; then
    unzip -q "$CT_ZIP"
  else
    echo "无 unzip，改用 python3 解压"
    python3 -m zipfile -e "$CT_ZIP" .
  fi
  if [ -d cmdline-tools ]; then mv cmdline-tools latest; fi
  cd - >/dev/null
fi

export ANDROID_HOME="$SDK_DIR"
export ANDROID_SDK_ROOT="$SDK_DIR"
export PATH="$SDK_DIR/cmdline-tools/latest/bin:$SDK_DIR/platform-tools:$PATH"

log "接受 SDK 许可"
yes | sdkmanager --licenses > /dev/null 2>&1 || true

log "安装编译所需 SDK 组件"
sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"

log "写入 local.properties"
echo "sdk.dir=$SDK_DIR" > local.properties

# ---------- 构建 ----------
log "开始构建 optimized APK（同包名同证书可覆盖升级，关闭 debuggable 以启用 AOT 编译）"
chmod +x gradlew
# 版本号必须每次唯一，否则系统把两个包当同一版本，安装器就弹“卸载后安装”，一卸载数据全没。
# 以前 versionName 只到小时（yy.MMddHH），一小时内出两版必撞；
# versionCode 取“10000 + git 提交数”，而 CI 是浅克隆，rev-list 只数得到 1，于是永远 10001。
# 改为按时间算：versionName 到分钟，versionCode 用 2026-01-01 起的分钟数（单调递增，远小于上限）。
VERSION_NAME="3.$(date +%y.%m%d%H%M)"
VERSION_CODE=$(( 1000000 + ( $(date +%s) - $(date -u -d '2026-01-01 00:00:00' +%s) ) / 60 ))
log "版本号 versionName=$VERSION_NAME versionCode=$VERSION_CODE"
./gradlew :app:assembleOptimized --no-daemon --stacktrace \
  -PVERSION_NAME="$VERSION_NAME" \
  -PVERSION_CODE="$VERSION_CODE" \
  -x lintVitalAppOptimized \
  -x lintVitalAnalyzeAppOptimized \
  -x lintVitalReportAppOptimized \
  -Pabi=arm64-v8a \
  -PRELEASE_STORE_FILE="${LEGADO_STORE_FILE:-$PWD/app/ci-debug.keystore}" \
  -PRELEASE_STORE_PASSWORD="${LEGADO_STORE_PASSWORD:?缺少 LEGADO_STORE_PASSWORD}" \
  -PRELEASE_KEY_ALIAS="${LEGADO_KEY_ALIAS:?缺少 LEGADO_KEY_ALIAS}" \
  -PRELEASE_KEY_PASSWORD="${LEGADO_KEY_PASSWORD:?缺少 LEGADO_KEY_PASSWORD}"

log "构建产物"
find app/build/outputs/apk -name '*.apk' -exec ls -lh {} \;
