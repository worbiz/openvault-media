package io.opencode.vault

import io.opencode.vaultdomain.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.BufferedSource
import okio.FileSystem
import okio.Path
import okio.buffer
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

@Serializable
data class VaultHeader(
    val version: Int = 1,
    val kdf: String = "argon2id",
    val kdfParams: KdfParams = KdfParams(),
    val kem: String = "ML-KEM-1024+X25519-hybrid",
    val aead: String = "XChaCha20-Poly1305(chunked,per-object-key,24B-nonce)",
    val sig: String = "Dilithium5-ML-DSA-87-level(+HKDF-SHA256)",
    val saltB64: String,
    val createdAtEpochMs: Long,
)

@Serializable
data class WrappedKeysFile(
    val mlkemPublicB64: String,
    val wrappedMlkemPrivateB64: String,
    val mlkemPrivNonceB64: String,
    val x25519PublicB64: String,
    val wrappedX25519PrivateB64: String,
    val x25519PrivNonceB64: String,
    val mldsaPublicB64: String,
    val wrappedMldsaPrivateB64: String,
    val mldsaPrivNonceB64: String,
    val wrappedDekMasterB64: String,
    val dekNonceB64: String,
)

@Serializable
data class VaultIndex(val version: Int = 1, val entries: MutableList<VaultEntry> = mutableListOf())

@Serializable
data class SignedEncryptedIndex(
    val nonceB64: String,
    val ciphertextB64: String,
    val signatureB64: String,
)

/**
 * U+0000 - the character used to wipe passphrase arrays (D10).
 * Named so the finally-blocks in initialize()/unlock() read clearly.
 */
private const val WIPED_PASSPHRASE_CHAR = '\u0000'

class FileVaultStore(
    private val root: Path,
    private val fs: FileSystem = FileSystem.SYSTEM,
    private val crypto: VaultCrypto = VaultCrypto(),
) : VaultStore {

    private val headerPath = root / "header.json"
    private val keysPath = root / "keys.enc.json"
    private val indexPath = root / "index.enc.json"
    private val objectsDir = root / "objects"
    /**
     * Keys/state of an unlocked vault.
     *
     * Every operation below that reads or mutates this (or the index derived
     * from it) is `@Synchronized` on the store instance. Two reasons:
     *
     *  - D1 (lost update): put/delete/updateMeta do a read-modify-write of the
     *    index. Both apps call put() from a background download thread while the
     *    UI thread runs transcodes/metadata updates, so without mutual
     *    exclusion two operations read the same index and the later writeIndex()
     *    silently drops the entry the other one just added (orphaned .chk file,
     *    item vanishes from the library).
     *  - D2 (use-after-zeroize): lock() zeroizes the very ByteArray instances an
     *    in-flight put/open/writeIndex still holds. The index would then be
     *    encrypted and signed with zeroized keys and could never be verified
     *    again -> permanent VAULT_CORRUPT for the whole vault. Holding the
     *    monitor for the whole operation makes lock() wait for in-flight work.
     *
     * `@Synchronized` is reentrant, so readMeta() -> list() is fine. isUnlocked
     * stays an unsynchronized volatile read (fast UI snapshot only).
     */
    @Volatile private var unlocked: UnlockedState? = null

    private data class UnlockedState(
        val mlkemPublic: ByteArray,
        val mlkemPrivate: ByteArray,
        val x25519Public: ByteArray,
        val x25519Private: ByteArray,
        val mldsaPublic: ByteArray,
        val mldsaPrivate: ByteArray,
        val dekMaster: ByteArray,
    ) {
        fun zeroize() {
            mlkemPrivate.fill(0.toByte()); x25519Private.fill(0.toByte()); mldsaPrivate.fill(0.toByte()); dekMaster.fill(0.toByte())
        }
    }

    override val isUnlocked: Boolean get() = unlocked != null
    override fun exists(): Boolean = fs.exists(headerPath) && fs.exists(keysPath)
    private val json = Json { prettyPrint = false; ignoreUnknownKeys = true; encodeDefaults = true }

    @Synchronized
    override fun initialize(passphrase: CharArray): AppResult<Unit> = try {
        runCatching {
            if (exists()) return appFailure(ErrorCode.INVALID_ARGUMENT, "Vault already exists at $root")
            fs.createDirectories(objectsDir)
            val salt = crypto.randomBytes(16)
            val kdfParams = KdfParams()
            val kek = crypto.deriveKek(passphrase, salt, kdfParams)
            val kem = crypto.generateHybridKem()
            val sig = crypto.generateHybridSig()
            val dekMaster = crypto.randomBytes(32)

            fun enc(plain: ByteArray, aad: String): AeadBox = crypto.wrap(kek, plain, aad.toByteArray())
            val wMlkem = enc(kem.mlkemPrivate, "mlkem-private")
            val wX = enc(kem.x25519Private, "x25519-private")
            val wDsa = enc(sig.mldsaPrivate, "mldsa-private")
            val wDek = enc(dekMaster, "dek-master")

            val header = VaultHeader(saltB64 = b64(salt), createdAtEpochMs = Instant.now().toEpochMilli(), kdfParams = kdfParams)
            val keys = WrappedKeysFile(
                mlkemPublicB64 = b64(kem.mlkemPublic),
                wrappedMlkemPrivateB64 = b64(wMlkem.ciphertext), mlkemPrivNonceB64 = b64(wMlkem.nonce),
                x25519PublicB64 = b64(kem.x25519Public),
                wrappedX25519PrivateB64 = b64(wX.ciphertext), x25519PrivNonceB64 = b64(wX.nonce),
                mldsaPublicB64 = b64(sig.mldsaPublic),
                wrappedMldsaPrivateB64 = b64(wDsa.ciphertext), mldsaPrivNonceB64 = b64(wDsa.nonce),
                wrappedDekMasterB64 = b64(wDek.ciphertext), dekNonceB64 = b64(wDek.nonce),
            )
            atomicWrite(headerPath, json.encodeToString(header))
            atomicWrite(keysPath, json.encodeToString(keys))

            val state = UnlockedState(kem.mlkemPublic, kem.mlkemPrivate, kem.x25519Public, kem.x25519Private, sig.mldsaPublic, sig.mldsaPrivate, dekMaster)
            writeIndex(VaultIndex(), state)
            kek.fill(0.toByte())
            unlocked = state
        }.fold(onSuccess = { Result.success(Unit) }, onFailure = { appFailure(ErrorCode.CRYPTO_ERROR, "Failed to initialize vault", cause = it) })
    } finally {
        // D10: the caller's passphrase array is zeroized before we return - on the
        // success path, on every failure path and on the early "already exists"
        // return above. Callers must hand in a fresh array per call and must not
        // reuse it afterwards (documented on VaultStore in Ports.kt).
        passphrase.fill(WIPED_PASSPHRASE_CHAR)
    }

    @Synchronized
    override fun unlock(passphrase: CharArray): AppResult<Unit> = try {
        runCatching {
            if (!exists()) return appFailure(ErrorCode.INVALID_ARGUMENT, "Vault does not exist at $root")
            val header = json.decodeFromString<VaultHeader>(fs.read(headerPath) { readUtf8() })
            val keys = json.decodeFromString<WrappedKeysFile>(fs.read(keysPath) { readUtf8() })
            val kek = crypto.deriveKek(passphrase, deb64(header.saltB64), header.kdfParams)
            fun dec(ctB64: String, nonceB64: String, aad: String): ByteArray =
                crypto.unwrap(kek, AeadBox(deb64(nonceB64), deb64(ctB64)), aad.toByteArray()).getOrElse { throw it }
            val mlkemPriv = dec(keys.wrappedMlkemPrivateB64, keys.mlkemPrivNonceB64, "mlkem-private")
            val xPriv = dec(keys.wrappedX25519PrivateB64, keys.x25519PrivNonceB64, "x25519-private")
            val dsaPriv = dec(keys.wrappedMldsaPrivateB64, keys.mldsaPrivNonceB64, "mldsa-private")
            val dekMaster = dec(keys.wrappedDekMasterB64, keys.dekNonceB64, "dek-master")
            kek.fill(0.toByte())
            val state = UnlockedState(deb64(keys.mlkemPublicB64), mlkemPriv, deb64(keys.x25519PublicB64), xPriv, deb64(keys.mldsaPublicB64), dsaPriv, dekMaster)
            // verify index readability/signature on unlock
            readIndex(state).getOrElse { state.zeroize(); throw it }
            unlocked = state
        }.fold(onSuccess = { Result.success(Unit) }, onFailure = {
            when (it) { is AppException -> Result.failure(it) else -> appFailure(ErrorCode.VAULT_AUTH_FAILED, "Unlock failed (wrong passphrase or corrupt vault)", cause = it) }
        })
    } finally {
        // D10: same contract as initialize() - the passphrase array is wiped
        // before returning, whether the unlock succeeded or failed.
        passphrase.fill(WIPED_PASSPHRASE_CHAR)
    }

    @Synchronized
    override fun lock() { unlocked?.zeroize(); unlocked = null }

    @Synchronized
    override fun put(source: BufferedSource, meta: MediaMeta, derivedFrom: VaultId?): AppResult<VaultEntry> {
        val state = unlocked ?: return appFailure(ErrorCode.VAULT_LOCKED, "Vault is locked")
        return runCatching {
            fs.createDirectories(objectsDir)
            val id = VaultId(UUID.randomUUID().toString())
            val objPath = objectsDir / "${id.value}.chk"
            val (dek, wrappedDek) = crypto.encapsulateForRecipient(state.mlkemPublic, state.x25519Public)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var plainSize = 0L
                val tmp = objectsDir / "${id.value}.tmp"
                fs.sink(tmp).buffer().use { out ->
                    out.writeUtf8("OV01")
                    writeInt(out, wrappedDek.size)
                    out.write(wrappedDek)
                    val chunkSize = 1024 * 1024
                    val buf = ByteArray(chunkSize)
                    try {
                        while (true) {
                            val read = source.read(buf, 0, chunkSize)
                            if (read <= 0) break
                            // D12: this copy carries the plaintext of the chunk and
                            // must not outlive the encryption right below.
                            val plain = buf.copyOf(read)
                            try {
                                digest.update(plain, 0, read)
                                plainSize += read
                                val box = crypto.xchachaEncrypt(dek, plain, aad = id.value.toByteArray())
                                writeInt(out, box.nonce.size); out.write(box.nonce)
                                writeInt(out, box.ciphertext.size); out.write(box.ciphertext)
                            } finally {
                                plain.fill(0.toByte())
                            }
                        }
                    } finally {
                        // D12: the 1 MB scratch buffer held plaintext as well.
                        buf.fill(0.toByte())
                    }
                }
                fs.atomicMove(tmp, objPath)
                val encryptedSize = fs.metadata(objPath).size ?: -1L
                val entry = VaultEntry(
                    id = id, meta = meta.copy(sizeBytes = plainSize),
                    storedAtEpochMs = Instant.now().toEpochMilli(), encryptedSizeBytes = encryptedSize,
                    sha256Hex = digest.digest().joinToString("") { "%02x".format(it) },
                    derivedFrom = derivedFrom, kind = kindFor(meta),
                )
                val index = readIndex(state).getOrThrow()
                index.entries.add(entry)
                writeIndex(index, state)
                entry
            } finally {
                // D12: wipe the DEK on the failure path too - previously the wipe
                // only ran after a successful write, so an error mid-upload left
                // the per-object key in memory.
                dek.fill(0.toByte())
            }
        }.fold(onSuccess = { Result.success(it) }, onFailure = {
            when (it) { is AppException -> Result.failure(it) else -> appFailure(ErrorCode.IO_ERROR, "Failed to store object in vault", cause = it) }
        })
    }

    @Synchronized
    override fun open(id: VaultId): AppResult<DecryptedObject> {
        val state = unlocked ?: return appFailure(ErrorCode.VAULT_LOCKED, "Vault is locked")
        return runCatching {
            val entry = readIndex(state).getOrThrow().entries.firstOrNull { it.id == id }
                ?: return appFailure(ErrorCode.INVALID_ARGUMENT, "Entry not found: $id")
            val objPath = objectsDir / "${id.value}.chk"
            if (!fs.exists(objPath)) return appFailure(ErrorCode.VAULT_CORRUPT, "Missing vault object for $id")
            val src = fs.source(objPath).buffer()
            val magic = src.readUtf8(4)
            if (magic != "OV01") { src.close(); return appFailure(ErrorCode.VAULT_CORRUPT, "Bad object header for $id") }
            val wrappedLen = readInt(src)
            val wrappedDek = src.readByteArray(wrappedLen.toLong())
            val dek = crypto.decapsulate(state.mlkemPrivate, state.x25519Private, wrappedDek).getOrElse {
                src.close(); throw (it as? AppException ?: AppException(AppError(ErrorCode.CRYPTO_ERROR, it.message ?: "decapsulate failed"), it))
            }
            val plain = Buffer()
            while (!src.exhausted()) {
                val nonceLen = readInt(src); val nonce = src.readByteArray(nonceLen.toLong())
                val ctLen = readInt(src); val ct = src.readByteArray(ctLen.toLong())
                val chunk = crypto.xchachaDecrypt(dek, AeadBox(nonce, ct), id.value.toByteArray()).getOrElse {
                    src.close(); dek.fill(0.toByte()); throw (it as? AppException ?: AppException(AppError(ErrorCode.CRYPTO_ERROR, it.message ?: "decrypt failed"), it))
                }
                // D12: the decrypted chunk is copied into the okio buffer above, so
                // this array must not outlive the copy - wipe it right away.
                plain.write(chunk)
                chunk.fill(0.toByte())
            }
            src.close(); dek.fill(0.toByte())
            DecryptedObject(entry, plain)
        }.fold(onSuccess = { Result.success(it) }, onFailure = {
            when (it) { is AppException -> Result.failure(it) else -> appFailure(ErrorCode.IO_ERROR, "Failed to open vault object", cause = it) }
        })
    }

    @Synchronized
    override fun list(): AppResult<List<VaultEntry>> {
        val state = unlocked ?: return appFailure(ErrorCode.VAULT_LOCKED, "Vault is locked")
        return readIndex(state).map { idx -> idx.entries.toList().sortedByDescending { it.storedAtEpochMs } }
    }
    @Synchronized
    override fun readMeta(id: VaultId): AppResult<VaultEntry> = list().mapCatching { entries ->
        entries.firstOrNull { it.id == id } ?: throw AppException(AppError(ErrorCode.INVALID_ARGUMENT, "Entry not found: $id"))
    }
    @Synchronized
    override fun delete(id: VaultId): AppResult<Unit> {
        val state = unlocked ?: return appFailure(ErrorCode.VAULT_LOCKED, "Vault is locked")
        return runCatching {
            val index = readIndex(state).getOrThrow()
            if (!index.entries.removeIf { it.id == id }) throw AppException(AppError(ErrorCode.INVALID_ARGUMENT, "Entry not found: $id"))
            // D3: persist the index BEFORE removing the object file. If this
            // fails the object is still on disk and the vault stays consistent
            // (the index is the source of truth). The old order deleted the
            // object first, so a failed index write left an index entry pointing
            // at a missing file -> VAULT_CORRUPT on the next open().
            writeIndex(index, state)
            val objPath = objectsDir / "${id.value}.chk"
            if (fs.exists(objPath)) fs.delete(objPath)
        }.fold(onSuccess = { Result.success(Unit) }, onFailure = { if (it is AppException) Result.failure(it) else appFailure(ErrorCode.IO_ERROR, "Delete failed", cause = it) })
    }
    @Synchronized
    override fun updateMeta(id: VaultId, meta: MediaMeta): AppResult<VaultEntry> {
        val state = unlocked ?: return appFailure(ErrorCode.VAULT_LOCKED, "Vault is locked")
        return runCatching {
            val index = readIndex(state).getOrThrow()
            val i = index.entries.indexOfFirst { it.id == id }
            if (i < 0) throw AppException(AppError(ErrorCode.INVALID_ARGUMENT, "Entry not found: $id"))
            val updated = index.entries[i].copy(meta = meta)
            index.entries[i] = updated
            writeIndex(index, state)
            updated
        }.fold(onSuccess = { Result.success(it) }, onFailure = { if (it is AppException) Result.failure(it) else appFailure(ErrorCode.IO_ERROR, "Update failed", cause = it) })
    }

    private fun readIndex(state: UnlockedState): AppResult<VaultIndex> = runCatching {
        if (!fs.exists(indexPath)) return Result.success(VaultIndex())
        val signed = json.decodeFromString<SignedEncryptedIndex>(fs.read(indexPath) { readUtf8() })
        val ct = deb64(signed.ciphertextB64)
        val nonce = deb64(signed.nonceB64)
        val sig = deb64(signed.signatureB64)
        // verify signature over ciphertext||nonce
        val signedBytes = nonce + ct
        if (!crypto.verifyManifest(state.mldsaPublic, signedBytes, sig)) {
            throw AppException(AppError(ErrorCode.VAULT_CORRUPT, "Vault index signature verification failed"))
        }
        val plain = crypto.xchachaDecrypt(state.dekMaster, AeadBox(nonce, ct), "vault-index".toByteArray())
            .getOrElse { throw it }
        try {
            json.decodeFromString<VaultIndex>(plain.toString(Charsets.UTF_8))
        } finally {
            // D12: wipe the decrypted index JSON (titles/URLs) as soon as it is
            // parsed. kotlinx.serialization needs a String here, so that short-lived
            // copy is the documented residual.
            plain.fill(0.toByte())
        }
    }.fold(onSuccess = { Result.success(it) }, onFailure = { if (it is AppException) Result.failure(it) else appFailure(ErrorCode.VAULT_CORRUPT, "Failed to read vault index", cause = it) })

    private fun writeIndex(index: VaultIndex, state: UnlockedState) {
        val plain = json.encodeToString(index).toByteArray(Charsets.UTF_8)
        try {
            val box = crypto.xchachaEncrypt(state.dekMaster, plain, "vault-index".toByteArray())
            val sig = crypto.signManifest(state.mldsaPrivate, box.nonce + box.ciphertext)
            val payload = SignedEncryptedIndex(nonceB64 = b64(box.nonce), ciphertextB64 = b64(box.ciphertext), signatureB64 = b64(sig))
            atomicWrite(indexPath, json.encodeToString(payload))
        } finally {
            // D12: the index JSON carries titles, source URLs and file names -
            // wipe it once it is encrypted, on the failure path too.
            plain.fill(0.toByte())
        }
    }

    private fun atomicWrite(path: Path, content: String) {
        val tmp = (path.parent ?: root) / (path.name + ".tmp")
        fs.sink(tmp).buffer().use { it.writeUtf8(content) }
        fs.atomicMove(tmp, path)
    }
    private fun kindFor(meta: MediaMeta): MediaKind = when {
        meta.mimeType.startsWith("video/") || meta.extension.lowercase() in setOf("mp4", "mkv", "webm", "mov") -> MediaKind.VIDEO
        meta.mimeType.startsWith("audio/") || meta.extension.lowercase() in setOf("mp3", "ogg", "m4a", "wav", "flac", "opus") -> MediaKind.AUDIO
        else -> MediaKind.OTHER
    }
    private fun b64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)
    private fun deb64(s: String): ByteArray = java.util.Base64.getDecoder().decode(s)
    private fun writeInt(sink: okio.BufferedSink, v: Int) { sink.writeByte((v ushr 24) and 0xff); sink.writeByte((v ushr 16) and 0xff); sink.writeByte((v ushr 8) and 0xff); sink.writeByte(v and 0xff) }
    private fun readInt(source: BufferedSource): Int { val b0 = source.readByte().toInt() and 0xff; val b1 = source.readByte().toInt() and 0xff; val b2 = source.readByte().toInt() and 0xff; val b3 = source.readByte().toInt() and 0xff; return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3 }
}
