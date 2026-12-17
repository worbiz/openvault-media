#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SUMS="$ROOT/packaging/manifests/SHA256SUMS"
LOCK="$ROOT/packaging/manifests/pins.lock.env"
fail=0

echo "== pin lock =="
if grep -qE '=$' "$LOCK"; then
  echo "WARN: empty pin values remain in $LOCK (fill before release build):"
  grep -nE '=$' "$LOCK" | sed 's/^/  /' || true
  fail=1
else
  echo "OK: no empty pins"
fi

echo "== checksums =="
if [ -f "$SUMS" ] && grep -qvE '^(#|$|<sha256>)' "$SUMS"; then
  (cd "$ROOT" && sha256sum -c "$SUMS") || fail=1
else
  echo "WARN: no real checksums in $SUMS (template only)"; fail=1
fi

echo "== required layout (per target you build) =="
check() { [ -e "$1" ] && echo "OK  $1" || { echo "MISS $1"; fail=1; }; }
# linux-x64 example
if [ -d "$ROOT/packaging/bundles/linux-x86_64" ]; then
  check "$ROOT/packaging/bundles/linux-x86_64/bin/yt-dlp"
  check "$ROOT/packaging/bundles/linux-x86_64/bin/ffmpeg"
  check "$ROOT/packaging/bundles/linux-x86_64/bin/ffprobe"
  check "$ROOT/packaging/bundles/linux-x86_64/jre/bin/java"
fi
if [ -d "$ROOT/packaging/bundles/windows-x64" ]; then
  check "$ROOT/packaging/bundles/windows-x64/bin/yt-dlp.exe"
  check "$ROOT/packaging/bundles/windows-x64/bin/ffmpeg.exe"
  check "$ROOT/packaging/bundles/windows-x64/bin/ffprobe.exe"
  check "$ROOT/packaging/bundles/windows-x64/jre/bin/java.exe"
fi
for abi in arm64-v8a armeabi-v7a x86_64; do
  d="$ROOT/packaging/bundles/android/$abi"
  if [ -d "$d" ]; then
    check "$d/libffmpeg.so"; check "$d/libffprobe.so"
    # libytdlp.so only exists once the Android Python runtime blocker is solved
    # and the matching YTDLP_ANDROID_* pin has been filled.
    ABI_UP=$(echo "$abi" | tr '[:lower:]-' '[:upper:]_')
    if grep -qE "^YTDLP_ANDROID_${ABI_UP}_URL=.+" "$LOCK"; then
      check "$d/libytdlp.so"
    else
      echo "SKIP $d/libytdlp.so (YTDLP_ANDROID_${ABI_UP}_URL unfilled: needs Android Python runtime)"
    fi
  fi
done

[ $fail -eq 0 ] && echo "VERIFY: PASS" || { echo "VERIFY: FAIL (fix pins/checksums/layout)"; exit 1; }
