#!/bin/bash
# Сборка libshd_apm.so — модуль обработки звука WebRTC (webrtc-audio-processing 2.1, BSD) с обёрткой shd_apm.cc.
# Нужны: Android NDK r27c, meson и ninja (pip install --target), исходники пакета. Всё лежит вне репозитория:
#   NATIVE=~/StudioProjects/SmartHomeDashboard-native  (dl/wap-2.1.tar.gz, pytools/, сборочные папки)
# Результат: app/src/main/jniLibs/<abi>/libshd_apm.so и $NATIVE/out/host/libshd_apm.dylib (для тестов на Mac).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
NATIVE="${NATIVE:-$HOME/StudioProjects/SmartHomeDashboard-native}"
NDK="${NDK:-$HOME/Library/Android/sdk/ndk/27.2.12479018}"
TC="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
TARBALL="$NATIVE/dl/wap-2.1.tar.gz"
SHA=2358883a8551711f3b6169f6799c003dc1a6efd37bdb24a135a015cc9e3d7713
SRC="$NATIVE/src/wap"
ABSL="$SRC/subprojects/abseil-cpp-20240722.0"
export PATH="$NATIVE/pytools/bin:$PATH" PYTHONPATH="$NATIVE/pytools"

[ "$(shasum -a 256 "$TARBALL" | cut -d' ' -f1)" = "$SHA" ] || { echo "Архив исходников не тот: $TARBALL"; exit 1; }
if [ ! -d "$SRC" ]; then
  mkdir -p "$NATIVE/src" && tar xzf "$TARBALL" -C "$NATIVE/src" && mv "$NATIVE/src/webrtc-audio-processing-v2.1" "$SRC"
fi

libs() { find "$1" -name '*.a' | grep -v -e absl_flags -e examples; }

android() { # abi, тройка clang, cpu_family, cpu, флаги
  local abi=$1 triple=$2 family=$3 cpu=$4; shift 4
  local build="$NATIVE/build-$abi" cross="$NATIVE/$abi.ini"
  cat > "$cross" <<INI
[binaries]
c = '$TC/${triple}24-clang'
cpp = '$TC/${triple}24-clang++'
ar = '$TC/llvm-ar'
strip = '$TC/llvm-strip'
[host_machine]
system = 'android'
cpu_family = '$family'
cpu = '$cpu'
endian = 'little'
INI
  [ -f "$build/build.ninja" ] || (cd "$SRC" && meson setup "$build" --cross-file "$cross" --default-library=static --buildtype=release -Dgnustl=disabled >/dev/null)
  ninja -C "$build" >/dev/null
  local out="$REPO/app/src/main/jniLibs/$abi"
  mkdir -p "$out"
  # shellcheck disable=SC2046
  "$TC/${triple}24-clang++" -std=c++17 -O2 -fPIC -shared -fvisibility=hidden \
    -DWEBRTC_POSIX -DWEBRTC_ANDROID -DWEBRTC_LINUX -DNDEBUG -DWEBRTC_LIBRARY_IMPL "$@" \
    -I"$SRC" -I"$SRC/webrtc" -I"$ABSL" "$HERE/shd_apm.cc" \
    -Wl,--start-group $(libs "$build") -Wl,--end-group -llog -static-libstdc++ \
    -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 -Wl,--build-id=none -o "$out/libshd_apm.so"
  "$TC/llvm-strip" "$out/libshd_apm.so"
  echo "$abi: $(wc -c < "$out/libshd_apm.so") байт"
}

host() {
  local build="$NATIVE/build-host" out="$NATIVE/out/host"
  # Набор SDK по умолчанию (27.0) у этих инструментов командной строки не линкуется — берём 26-й.
  export SDKROOT="${SDKROOT:-/Library/Developer/CommandLineTools/SDKs/MacOSX26.sdk}"
  [ -f "$build/build.ninja" ] || (cd "$SRC" && meson setup "$build" --default-library=static --buildtype=release >/dev/null)
  ninja -C "$build" >/dev/null
  mkdir -p "$out/include"
  cp "$NDK/toolchains/llvm/prebuilt/darwin-x86_64/sysroot/usr/include/jni.h" "$out/include/"
  # shellcheck disable=SC2046
  clang++ -std=c++17 -O2 -fPIC -dynamiclib -DWEBRTC_POSIX -DWEBRTC_MAC -DNDEBUG -DWEBRTC_LIBRARY_IMPL \
    -I"$out/include" -I"$SRC" -I"$SRC/webrtc" -I"$ABSL" "$HERE/shd_apm.cc" \
    $(libs "$build") -framework CoreFoundation -o "$out/libshd_apm.dylib"
  echo "host: $out/libshd_apm.dylib"
}

case "${1:-all}" in
  host) host ;;
  android|all)
    android arm64-v8a aarch64-linux-android aarch64 aarch64 -DWEBRTC_ARCH_ARM64 -DWEBRTC_HAS_NEON
    android armeabi-v7a armv7a-linux-androideabi arm armv7 -DWEBRTC_ARCH_ARM -DWEBRTC_ARCH_ARM_V7 -DWEBRTC_HAS_NEON -mfpu=neon
    android x86_64 x86_64-linux-android x86_64 x86_64 -DWEBRTC_ENABLE_AVX2
    [ "${1:-all}" = all ] && host ;;
esac
