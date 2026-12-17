# OpenVault Media (Kotlin, Engine A)

Offline GUI app (Desktop Compose / Android Compose) that drives a bundled `yt-dlp` engine (all yt-dlp-supported sites) and stores all media in an on-device encrypted vault.

> This repository was split out of [`worbiz/baum_OS`](https://github.com/worbiz/baum_OS),
> which now holds only the VoidAmnesic ISO spec. History was rewritten with
> `git filter-repo`; the original is preserved in a local bundle.

## Status
- Gradle multi-module scaffold + core/vault/engine/transcode/export/workflow implemented.
- `:vault:test` + `:workflow:test` pass: **22 tests** - hybrid PQ KEM, AEAD, signed index,
  object integrity (index SHA-256 detects dropped chunks), vault roundtrip, index
  consistency under concurrent `put()`/`lock()`/`delete()`, secrets hygiene
  (passphrase/KEK/Plaintext zeroization, D9-D12), the OV01 container golden fixture,
  and full-pipeline workflow tests (fakes for all four ports).

## Architecture (Engine A)
- `core-domain`: null-safe models/ports (`DownloadJob` 480-1280p MP4, `VaultStore`, `Transcoder`, etc.).
- `engine-ytdlp`: wraps bundled `yt-dlp` (`--newline` progress), full site scope.
- `vault`: encrypted local vault (no plaintext persisted). 
- `media-transcode`: ffmpeg `mp3`/`ogg` (<=320kbps, 44.1kHz).
- `export`: export via the `ExportService` port - desktop file path, Android MediaStore (`/Download`, `/Music`).
- `workflow`: `VaultWorkflow` - shared suspend orchestration + observable state (entries/status/busy); both Compose UIs consume it and supply the coroutine scope and export paths.
- `app-desktop`, `app-android`: GUI.

## Crypto (vault v1, hybrid)
- KEM: **ML-KEM-1024 (FIPS 203, NIST L5) + X25519** (HKDF-SHA256 combined secret).
- AEAD: **XChaCha20-Poly1305** (256-bit key, 24-byte nonce, HChaCha20 subkey), per-object/per-chunk DEK.
- Manifest signature: **Dilithium5 (ML-DSA-87 security level, NIST L5)** over encrypted index (header versioned for FIPS 204 final encoding migration).
- KDF: **Argon2id** (64MiB, t=3, p=1) -> KEK wrapping keys.
- Note: ML-DSA is a signature scheme (not encryption); hybrid PQ+X25519 provides encryption confidentiality.

## Build
Requires JDK 21; the Gradle wrapper (`./gradlew`) is included, so no system-wide Gradle is
needed. Android builds additionally require the Android SDK/NDK.

```bash
./gradlew :vault:test            # unit tests (11 tests)
./gradlew :app-desktop:classes   # compile the desktop app
./gradlew :app-android:assembleDebug   # debug APK (needs Android SDK)
# desktop run (set bundled tool paths)
YTDLP_PATH=/path/yt-dlp FFMPEG_DIR=/path/ffmpeg/bin FFMPEG_PATH=/path/ffmpeg ./gradlew :app-desktop:run
```

### Environment variables (desktop app)
| Variable | Default | Purpose |
|---|---|---|
| `YTDLP_PATH` | `/usr/local/bin/yt-dlp` | path to the `yt-dlp` binary |
| `FFMPEG_DIR` | *(unset)* | directory passed to yt-dlp as `--ffmpeg-location` |
| `FFMPEG_PATH` | `/usr/bin/ffmpeg` | ffmpeg binary used by the transcoder |

CI runs the same tasks on every push (`.github/workflows/build.yml`: JVM tests + Android APK)
and is the compile/test oracle for this repository.

## Packaging (offline, pinned deps)
See `packaging/manifests/deps.env` and `packaging/scripts/`.
Targets: Android APK (arm64-v8a, armeabi-v7a, x86_64), Linux (x86_64, i686 best-effort) `.deb/.rpm/.AppImage/.run`, Windows x64 `.exe/.msi`.
Bundle pinned `yt-dlp` + Python runtime + ffmpeg/ffprobe (LGPL) + JRE/deno per arch; include `THIRD_PARTY_NOTICES`.

Android status: the `FFMPEG_ANDROID_*` pins are filled and SHA256-verified (FFmpeg 7.1 LGPL, per ABI); the Android yt-dlp engine is still blocked because yt-dlp needs a bundled Python runtime (`YTDLP_ANDROID_*` intentionally unfilled). `packaging/scripts/build-android.sh` stages `jniLibs` and aborts loudly while that blocker exists — details in `packaging/scripts/smoke-android.md`.

## Security/limits
- Engine A = full yt-dlp site support but depends on yt-dlp/ffmpeg binaries (version/pin for offline).
- Temp decrypt for transcode uses local temp files deleted after use; harden with OS secure temp/pipe for strict no-plaintext-on-disk.
- Linux i686 is best-effort depending on available JRE/ffmpeg/Python builds.
