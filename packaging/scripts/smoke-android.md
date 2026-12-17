# Android Smoke (B2 Ultra / arm64)

## Prep
1. Build signed APK with pinned ABI libs (`packaging/scripts/build-android.sh`).
   **Blocked today** – see "Known blockers" below; the script stops with an
   explicit error instead of producing an APK that cannot download.
2. Ensure `app-android/src/main/jniLibs/arm64-v8a/` contains `libffmpeg.so`, `libffprobe.so`, and yt-dlp engine binary/lib expected by `YtDlpEngineAdapter`.
3. Install: `adb install -r dist/android/*arm64-v8a*.apk`

## Smoke
- Launch -> init vault (passphrase) -> lock -> unlock wrong pass (fail) -> unlock correct.
- Download test URL (480-1280p) over network; confirm item appears.
- Play from vault.
- Convert to MP3 and OGG (320kbps/44.1kHz) -> both playable.
- Edit metadata field, reopen to confirm; strip metadata.
- Export one item to Download, one to Music; confirm visible in system players.
- Inspect `adb shell run-as io.opencode.vaultmedia ls files/vault/objects` -> only `.chk` files.
- Reboot app / lock: no plaintext copies outside vault/export targets.

## Capture
`adb logcat -s OpenVault,yt-dlp,ffmpeg` + screenshot of library + exported file properties.

## Known blockers (state 2026-12-17)

`packaging/scripts/fetch-bundles.sh` + `build-android.sh` now wire the Android
engine honestly: the **FFmpeg pins are filled and verified**, the download +
unpack + `jniLibs` staging steps exist, and `build-android.sh` aborts with an
explicit error rather than shipping an APK that fails at runtime.

1. **yt-dlp has no Android runtime (hard blocker).**
   yt-dlp is a Python zipapp; Android ships no Python interpreter, so there is
   no `libytdlp.so` to bundle. `YTDLP_ANDROID_*` pins stay empty on purpose.
   Until a Python runtime (Chaquopy / python-for-android build) is shipped,
   every download fails with `ErrorCode.ENGINE_FAILED`.
2. **ffmpeg is dynamically linked without `DT_RUNPATH`.**
   The pinned `libffmpeg.so` (husen-hn v2.0.0, FFmpeg 7.1 LGPL) needs the 8
   bundled `libav*.so`, which land in the same `nativeLibraryDir`. Whether the
   bionic linker resolves them there must be verified on a device; if not, the
   spawn needs `LD_LIBRARY_PATH=<nativeLibraryDir>` (not yet implemented).
3. **`--ffmpeg-location` naming.**
   `MainActivity` passes `nativeLibraryDir` (a directory) to yt-dlp, which then
   looks for files named `ffmpeg`/`ffprobe`, not `libffmpeg.so`/`libffprobe.so`.
   Point it at the binary (yt-dlp accepts a file path too) once blocker 1 is
   solved.
4. **`libffprobe.so` is currently unused by the app** – it is bundled to satisfy
   `verify-bundles.sh` and future yt-dlp probing.

Items 2–4 are device-verifiable only (no emulator/SDK in this environment);
the CI APK is built without `jniLibs` and is compile-verified only.
