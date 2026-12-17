# Release Smoke Checklist (M0)

Use this for every target build. Mark PASS/FAIL with build id, arch, date, tester.

## 0. Pin & verify (before any build)
- [ ] `packaging/manifests/pins.lock.env` filled (no empty values for targets you ship)
- [ ] `packaging/manifests/SHA256SUMS` has real hashes for every bundled file
- [ ] `./packaging/scripts/verify-bundles.sh` => `VERIFY: PASS`
- [ ] `THIRD_PARTY_NOTICES/` contains licenses for yt-dlp, FFmpeg(LGPL build), deno/runtime, BouncyCastle, JDK

## 1. Build artifacts
- [ ] Linux x86_64: `.deb .rpm .AppImage .run` produced (`packaging/scripts/build-linux.sh x86_64`)
- [ ] Linux i686 (best-effort): available artifacts produced (`build-linux.sh i686`) or explicitly waived with reason
- [ ] Windows x64: `.exe .msi` produced (`packaging/scripts/build-windows.ps1`)
- [ ] Android: APK(s) for `arm64-v8a, armeabi-v7a, x86_64` signed (`packaging/scripts/build-android.sh`)

## 2. Offline install/start
- [ ] Install on clean machine/device (no dev tools, no network needed for launch)
- [ ] App starts to vault lock screen

## 3. Vault security
- [ ] Init vault with passphrase; lock/unlock works; wrong passphrase fails
- [ ] Vault dir contains only encrypted objects/index/keys (no `.mp4/.mp3/.ogg` plaintext)
- [ ] After lock, no decrypted media remains in app temp dirs
- [ ] Kill app during use -> no plaintext residue

## 4. Download (Engine A, all yt-dlp supported sites)
- [ ] Download enforces 480–1280p MP4 only
- [ ] Progress shown; failure shows error (no crash)
- [ ] Result playable from inside vault

## 5. Convert
- [ ] Convert stored MP4 -> MP3: plays, <=320 kbps, 44.1 kHz
- [ ] Convert stored MP4 -> OGG: plays, <=320 kbps, 44.1 kHz
- [ ] Original MP4 remains; converted files stored in vault (encrypted)

## 6. Export
- [ ] Export to `/Download` (or Downloads) works
- [ ] Export to `/Music` (or Music) works
- [ ] Exported file plays outside app; vault copy still encrypted

## 7. Platform-specific
- [ ] Linux x64: .deb installs, .AppImage/.run launch without system ffmpeg/python
- [ ] Linux i686: same as available (best-effort)
- [ ] Windows x64: .exe/.msi install/launch/uninstall clean
- [ ] Android arm64-v8a on B2 Ultra: install, download, convert, export to Music/Download
- [ ] Android armeabi-v7a / x86_64: install+basic smoke (device/emulator)

## 8. Evidence
- [ ] Record: artifact name + SHA256 + target + tester + date
- [ ] Save logs/screenshots for failures
