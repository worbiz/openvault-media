package io.opencode.vault

import io.opencode.vaultdomain.AppResult
import io.opencode.vaultdomain.MediaMeta
import okio.Buffer
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * D9-D12: secrets must not outlive the operation that needed them.
 *
 *  - D10 initialize()/unlock() are handed the caller's passphrase CharArray and
 *    used to keep it untouched, so the passphrase stayed in the heap after every
 *    unlock. The store now owns that boundary and zeroizes the array it is given,
 *    on the success and on the failure path alike.
 *  - D11 deriveKek() built an immutable String copy of the passphrase
 *    (concatToString()), which cannot be wiped. The UTF-8 encoding now goes
 *    through a zeroizable ByteBuffer - but the derived key must stay byte-for-byte
 *    identical, otherwise existing vault files could no longer be opened.
 *  - D12 put() kept the plaintext chunk copies (1 MB scratch buffer plus one
 *    copy per chunk) after encrypting them; only the DEK was wiped.
 *
 * D9 (the passphrase String held in Compose state) lives in the two UI modules,
 * which are compile-only in CI - it is covered by code review instead.
 */
class SecretsHygieneTest {

    private fun isZeroed(chars: CharArray) = chars.all { it.code == 0 }

    private fun passphrase() = "correct horse battery staple".toCharArray()

    private fun meta(title: String) = MediaMeta(
        title = title,
        sourceUrl = "https://example.com/v",
        extractor = "example",
        originalFileName = "$title.mp4",
        mimeType = "video/mp4",
        extension = "mp4",
        durationSeconds = 12L,
        sizeBytes = 0L,
        createdAtEpochMs = 1L,
    )

    private fun payload(seed: Int) = "secret-$seed ".repeat(64).toByteArray()

    private fun newStore(root: Path, crypto: VaultCrypto = VaultCrypto()) =
        FileVaultStore(root = root, fs = FileSystem.SYSTEM, crypto = crypto)

    @Test
    fun `initialize and unlock zeroize the passphrase array they are given`() {
        val store = newStore(Files.createTempDirectory("ov-d10").toString().toPath())

        val initPass = passphrase()
        store.initialize(initPass).getOrThrow()
        assertTrue(isZeroed(initPass), "initialize() must zeroize the passphrase array")

        val unlockPass = passphrase()
        store.unlock(unlockPass).getOrThrow()
        assertTrue(isZeroed(unlockPass), "unlock() must zeroize the passphrase array")

        // Failure path: a wrong passphrase must not linger in the heap either.
        store.lock()
        val wrongPass = "wrong".toCharArray()
        store.unlock(wrongPass)
        assertTrue(isZeroed(wrongPass), "a failed unlock() must zeroize the passphrase array too")
    }

    @Test
    fun `deriveKek derives the same key as the old string-based encoding`() {
        // Guards the D11 refactor: if the UTF-8 encoding of the passphrase changed,
        // every existing vault file would become unopenable.
        val passphrase = "passwort-Ω-42-mit-ümlauten".toCharArray()
        val salt = ByteArray(16) { (it * 7).toByte() }
        val params = KdfParams(memoryKb = 8192, iterations = 2, parallelism = 1, hashLength = 32)

        val reference = ByteArray(params.hashLength)
        val referencePassBytes = passphrase.concatToString().toByteArray(Charsets.UTF_8)
        try {
            val gen = Argon2BytesGenerator()
            gen.init(
                Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withSalt(salt)
                    .withMemoryAsKB(params.memoryKb)
                    .withIterations(params.iterations)
                    .withParallelism(params.parallelism)
                    .build(),
            )
            gen.generateBytes(referencePassBytes, reference)
        } finally {
            referencePassBytes.fill(0)
        }

        val actual = VaultCrypto().deriveKek(passphrase, salt, params)
        assertContentEquals(reference, actual, "deriveKek output changed - existing vaults would not unlock")

        // deriveKek() must not consume the caller's array; only the vault boundary wipes it.
        assertContentEquals("passwort-Ω-42-mit-ümlauten".toCharArray(), passphrase)
    }

    @Test
    fun `put zeroizes the plaintext chunks after encrypting them`() {
        val root = Files.createTempDirectory("ov-d12").toString().toPath()
        val chunks = mutableListOf<ByteArray>()
        val observingCrypto = object : VaultCrypto() {
            override fun xchachaEncrypt(key: ByteArray, plaintext: ByteArray, aad: ByteArray, nonce: ByteArray): AeadBox {
                chunks += plaintext
                return super.xchachaEncrypt(key, plaintext, aad, nonce)
            }
        }
        val store = newStore(root, observingCrypto)
        store.initialize(passphrase()).getOrThrow()

        store.put(Buffer().write(payload(7)), meta("hygiene")).getOrThrow()

        assertTrue(chunks.isNotEmpty(), "expected at least one encrypted chunk")
        // These are the very array instances put() created for each chunk; once the
        // call returns they must hold no plaintext anymore. put() also calls
        // writeIndex(), which encrypts the index JSON (titles/URLs) - that array is
        // observed here as well and must be wiped too.
        chunks.forEach { chunk ->
            assertTrue(chunk.all { it == 0.toByte() }, "plaintext chunk was not zeroized after put()")
        }
    }

    @Test
    fun `open zeroizes the decrypted chunks after copying them`() {
        val root = Files.createTempDirectory("ov-d12-read").toString().toPath()
        val decrypted = mutableListOf<ByteArray>()
        val observingCrypto = object : VaultCrypto() {
            override fun xchachaDecrypt(key: ByteArray, box: AeadBox, aad: ByteArray): AppResult<ByteArray> {
                return super.xchachaDecrypt(key, box, aad).also { r -> r.getOrNull()?.let { decrypted += it } }
            }
        }
        val store = newStore(root, observingCrypto)
        store.initialize(passphrase()).getOrThrow()
        val id = store.put(Buffer().write(payload(9)), meta("hygiene-read")).getOrThrow().id

        store.open(id).getOrThrow()

        assertTrue(decrypted.isNotEmpty(), "expected at least one decrypted chunk")
        // readIndex() hands the decrypted index JSON and open() hands each decrypted
        // media chunk to the caller; both are copies made for this call only and must
        // not survive it. (The okio buffer inside DecryptedObject is the intended
        // output and is owned by the caller.)
        decrypted.forEach { chunk ->
            assertTrue(chunk.all { it == 0.toByte() }, "decrypted plaintext was not zeroized after open()")
        }
    }
}
