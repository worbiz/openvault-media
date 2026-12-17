#!/usr/bin/env bash
set -euo pipefail
# Downloads pinned binaries into packaging/bundles/<target>/ and verifies SHA256.
# Requires: curl, sha256sum, tar/unzip. Run on a networked machine; release builds stay offline.
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
LOCK="$ROOT/packaging/manifests/pins.lock.env"
[ -f "$LOCK" ] || { echo "Missing $LOCK"; exit 1; }
# shellcheck disable=SC1090
source "$LOCK"

fetch() { # url sha256 out
  local url="$1" sha="$2" out="$3"
  [ -n "$url" ] && [ -n "$sha" ] || { echo "SKIP (unfilled pin): $out"; return 0; }
  mkdir -p "$(dirname "$out")"
  if [ -f "$out" ]; then echo "EXISTS $out"; else echo "GET $url"; curl -fL --retry 3 -o "$out.part" "$url"; mv "$out.part" "$out"; fi
  echo "$sha  $out" | sha256sum -c -
}

# Linux x64
fetch "${YTDLP_LINUX_X64_URL:-}" "${YTDLP_LINUX_X64_SHA256:-}" "$ROOT/packaging/bundles/linux-x86_64/bin/yt-dlp"
fetch "${FFMPEG_LINUX_X64_URL:-}" "${FFMPEG_LINUX_X64_SHA256:-}" "$ROOT/packaging/bundles/linux-x86_64/bin/ffmpeg.tar.xz"
fetch "${DENO_LINUX_X64_URL:-}" "${DENO_LINUX_X64_SHA256:-}" "$ROOT/packaging/bundles/linux-x86_64/bin/deno.zip"
fetch "${JDK_LINUX_X64_URL:-}" "${JDK_LINUX_X64_SHA256:-}" "$ROOT/packaging/bundles/linux-x86_64/jre.tar.gz"

# Linux i686 (best-effort)
fetch "${YTDLP_LINUX_I686_URL:-}" "${YTDLP_LINUX_I686_SHA256:-}" "$ROOT/packaging/bundles/linux-i686/bin/yt-dlp"
fetch "${FFMPEG_LINUX_I686_URL:-}" "${FFMPEG_LINUX_I686_SHA256:-}" "$ROOT/packaging/bundles/linux-i686/bin/ffmpeg.tar.xz"
fetch "${DENO_LINUX_I686_URL:-}" "${DENO_LINUX_I686_SHA256:-}" "$ROOT/packaging/bundles/linux-i686/bin/deno.zip"
fetch "${JDK_LINUX_I686_URL:-}" "${JDK_LINUX_I686_SHA256:-}" "$ROOT/packaging/bundles/linux-i686/jre.tar.gz"

# Windows x64
fetch "${YTDLP_WINDOWS_X64_URL:-}" "${YTDLP_WINDOWS_X64_SHA256:-}" "$ROOT/packaging/bundles/windows-x64/bin/yt-dlp.exe"
fetch "${FFMPEG_WINDOWS_X64_URL:-}" "${FFMPEG_WINDOWS_X64_SHA256:-}" "$ROOT/packaging/bundles/windows-x64/bin/ffmpeg.zip"
fetch "${DENO_WINDOWS_X64_URL:-}" "${DENO_WINDOWS_X64_SHA256:-}" "$ROOT/packaging/bundles/windows-x64/bin/deno.zip"
fetch "${JDK_WINDOWS_X64_URL:-}" "${JDK_WINDOWS_X64_SHA256:-}" "$ROOT/packaging/bundles/windows-x64/jre.zip"

# Android ABIs
for abi in arm64-v8a armeabi-v7a x86_64; do
  ABI_UP=$(echo "$abi" | tr '[:lower:]-' '[:upper:]_')
  fetch "$(eval echo \${YTDLP_ANDROID_${ABI_UP}_URL:-})" "$(eval echo \${YTDLP_ANDROID_${ABI_UP}_SHA256:-})" "$ROOT/packaging/bundles/android/$abi/libytdlp.so"
  fetch "$(eval echo \${FFMPEG_ANDROID_${ABI_UP}_URL:-})" "$(eval echo \${FFMPEG_ANDROID_${ABI_UP}_SHA256:-})" "$ROOT/packaging/bundles/android/$abi/ffmpeg.zip"
done

# Unpack the Android ffmpeg zips into the layout verify-bundles.sh expects.
# Upstream zip layout: <abi>/bin/ffmpeg, <abi>/bin/ffprobe, <abi>/lib/*.so.
# The app executes them from nativeLibraryDir, so they must be named
# libffmpeg.so / libffprobe.so there (MainActivity + FfmpegTranscoder).
unzip_quiet() { # zipfile destdir
  if command -v unzip >/dev/null 2>&1; then unzip -qo "$1" -d "$2"
  else python3 -m zipfile -e "$1" "$2"; fi
}
for abi in arm64-v8a armeabi-v7a x86_64; do
  d="$ROOT/packaging/bundles/android/$abi"
  [ -f "$d/ffmpeg.zip" ] || continue
  tmp="$(mktemp -d)"
  unzip_quiet "$d/ffmpeg.zip" "$tmp"
  cp "$tmp/$abi/bin/ffmpeg"  "$d/libffmpeg.so"
  cp "$tmp/$abi/bin/ffprobe" "$d/libffprobe.so"
  cp "$tmp/$abi/lib/"*.so    "$d/"
  chmod 755 "$d/libffmpeg.so" "$d/libffprobe.so"
  rm -rf "$tmp"
  echo "UNPACKED $d (libffmpeg.so, libffprobe.so, libav*.so)"
done

echo "Done. Verify with verify-bundles.sh (unfilled pins are reported as WARN/FAIL)."
