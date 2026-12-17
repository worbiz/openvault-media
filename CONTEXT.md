# Context — openvault-media

Domain glossary. These names are the vocabulary for code, tests, and architecture
reviews. Add a term here when a concept gets a name; do not invent synonyms elsewhere.

## Vault

| Term | Meaning |
|---|---|
| **Vault** | On-device encrypted storage; no plaintext is persisted. Implemented by `FileVaultStore`. |
| **Vault index** | Signed, encrypted JSON listing every entry (titles, source URLs, file names). Source of truth for `list()` and `delete()`. |
| **Entry** | One stored media item: id + `MediaMeta` + reference to its object file. |
| **Object** | The encrypted bytes of one media item on disk (`<id>.chk`). |
| **Object container** | The OV01 wire format of an object: magic, wrapped DEK, per-chunk `[nonce][ct]` framing. Owned by the object-container module inside `vault`; `put()` and `open()` delegate to it. Chunk crypto lives behind the same seam, the hybrid KEM does not. |
| **Passphrase** | User secret. Zeroized at the vault boundary (`initialize()` / `unlock()`), on success and failure alike. |
| **KEK** | Argon2id-derived key that wraps the vault's master keys. |
| **DEK** | Per-object data key, wrapped for the vault's hybrid PQ KEM. |
| **UnlockedState** | The in-memory keys held while the vault is open; `lock()` zeroizes it. |

## Media pipeline

| Term | Meaning |
|---|---|
| **Download job** | A request to fetch one URL at a given quality (`DownloadJob`). |
| **Transcode** | Conversion of a vault object to mp3/ogg for playback. |
| **Export** | Writing a vault object to a platform destination (desktop file, Android MediaStore). |

## Application

| Term | Meaning |
|---|---|
| **Vault workflow** | The shared orchestration module (`workflow/`): unlock, download→put, transcode, export, and the observable state (entries/status/busy). Suspend functions; the UIs supply the coroutine scope and the concrete adapters. Both Compose apps are consumers of its one interface. |
| **Export** | Runs through the vault workflow via an injected `ExportService`. Two adapters justify the seam: `DesktopExportService` (file) and `AndroidExportService` (MediaStore). |

## Architecture decisions (settled, architecture review 2026-12-17)

- **Ports kept:** `VaultStore`, `DownloadEngine`, `Transcoder`, `ExportService`.
  `MetadataService` and the `metadata/` module are removed (never constructed).
- **Object container:** the OV01 framing plus per-chunk crypto is an internal
  module inside `vault`; the hybrid KEM stays in `FileVaultStore`. Format pinned
  by a hex fixture test.
- **Error mapping:** one `appResultOf(code, message) { … }` wrapper in
  `core-domain`; UI error strings stay presentation-side.
- **Execution order:** object container → error mapping → ports → workflow.
