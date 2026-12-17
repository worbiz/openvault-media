#!/usr/bin/env bash
set -euo pipefail
# Builds Android APKs for arm64-v8a, armeabi-v7a, x86_64.
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:?set ANDROID SDK path}"
export JAVA_HOME="${JAVA_HOME:?set JDK 17/21}"

# --- Stage pinned engine binaries into jniLibs -----------------------------
# AGP packs app-android/src/main/jniLibs/<abi>/* into nativeLibraryDir, which
# MainActivity reads at runtime (File(applicationInfo.nativeLibraryDir, ...)).
# Source of truth is packaging/bundles/android/<abi>/ (see fetch-bundles.sh).
STAGE_FAILED=0
for abi in arm64-v8a armeabi-v7a x86_64; do
  src="$ROOT/packaging/bundles/android/$abi"
  dst="$ROOT/app-android/src/main/jniLibs/$abi"
  if [ ! -f "$src/libffmpeg.so" ] || [ ! -f "$src/libffprobe.so" ]; then
    echo "ERROR: $src/libffmpeg.so or libffprobe.so missing." >&2
    echo "       Run packaging/scripts/fetch-bundles.sh first (fills the" >&2
    echo "       FFMPEG_ANDROID_* pins and unpacks the per-ABI zips)." >&2
    STAGE_FAILED=1
    continue
  fi
  mkdir -p "$dst"
  cp -a "$src"/*.so "$dst/"
  echo "STAGED $abi -> $dst ($(ls "$dst" | wc -l) files)"
done
[ "$STAGE_FAILED" -eq 0 ] || { echo "ABORT: engine binaries not staged." >&2; exit 1; }

# --- BLOCKER: Android yt-dlp engine ----------------------------------------
# yt-dlp is a Python zipapp; Android ships no Python runtime, so there is no
# libytdlp.so to bundle yet and the YTDLP_ANDROID_* pins stay empty. Building
# anyway would produce an APK where every download fails at runtime with
# ENGINE_FAILED, so fail loudly here instead.
if [ ! -f "$ROOT/app-android/src/main/jniLibs/arm64-v8a/libytdlp.so" ]; then
  cat >&2 <<'EOF'
ERROR: app-android/src/main/jniLibs/<abi>/libytdlp.so is missing.

The Android download engine cannot work without a yt-dlp runtime:
  * yt-dlp is a Python zipapp (needs a bundled Python interpreter),
  * YTDLP_ANDROID_* pins in packaging/manifests/pins.lock.env are empty,
  * YtDlpEngineAdapter exec()s nativeLibraryDir/libytdlp.so and would fail
    with ErrorCode.ENGINE_FAILED on every download.

To unblock: ship an Android Python runtime (e.g. Chaquopy/python-for-android
build), expose it as libytdlp.so (zipapp + interpreter), then fill the pins
and re-run packaging/scripts/fetch-bundles.sh.

Known runtime items to verify on a device once that is done (not fixable here):
  * ffmpeg is dynamically linked without DT_RUNPATH; its libav*.so live in
    nativeLibraryDir, so the spawn may need LD_LIBRARY_PATH set to that dir,
  * MainActivity passes nativeLibraryDir to yt-dlp --ffmpeg-location, which
    expects files named "ffmpeg"/"ffprobe", not "libffmpeg.so".
EOF
  exit 1
fi

cd "$ROOT"
./gradlew :app-android:assembleRelease
mkdir -p dist/android
cp app-android/build/outputs/apk/release/*.apk dist/android/ || true
echo "APKs in dist/android (ABIs: arm64-v8a, armeabi-v7a, x86_64). Sign before distribution."
