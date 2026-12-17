package io.opencode.vault

import io.opencode.vaultdomain.AppResult
import io.opencode.vaultdomain.ErrorCode
import io.opencode.vaultdomain.appFailure
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.pqc.crypto.crystals.dilithium.DilithiumKeyGenerationParameters
import org.bouncycastle.pqc.crypto.crystals.dilithium.DilithiumKeyPairGenerator
import org.bouncycastle.pqc.crypto.crystals.dilithium.DilithiumParameters
import org.bouncycastle.pqc.crypto.crystals.dilithium.DilithiumPrivateKeyParameters
import org.bouncycastle.pqc.crypto.crystals.dilithium.DilithiumPublicKeyParameters
import org.bouncycastle.pqc.crypto.crystals.dilithium.DilithiumSigner
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import java.nio.CharBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Security
import java.security.spec.NamedParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object CryptoBootstrap {
    @Volatile private var done = false
    fun ensure() {
        if (done) return
        synchronized(this) {
            if (!done) {
                if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
                    Security.addProvider(BouncyCastleProvider())
                }
                done = true
            }
        }
    }
}

data class HybridKemKeyPair(
    val mlkemPublic: ByteArray,
    val mlkemPrivate: ByteArray,
    val x25519Public: ByteArray,
    val x25519Private: ByteArray,
)

data class HybridSigKeyPair(
    val mldsaPublic: ByteArray,
    val mldsaPrivate: ByteArray,
)

data class AeadBox(val nonce: ByteArray, val ciphertext: ByteArray)

@kotlinx.serialization.Serializable
data class KdfParams(
    val memoryKb: Int = 65536,
    val iterations: Int = 3,
    val parallelism: Int = 1,
    val hashLength: Int = 32,
)

/**
 * Hybrid PQ crypto (offline, on-device only).
 * KEM: ML-KEM-1024 (FIPS 203, NIST L5) + X25519, combined via HKDF-SHA256.
 * AEAD: XChaCha20-Poly1305 (per-object/per-chunk key, 24-byte nonce, HChaCha20 subkey).
 * Signature: Dilithium5 (ML-DSA-87 level, NIST L5) for vault manifest/index.
 * KDF: Argon2id.
 *
 * Vault header is versioned for migration to FIPS 204 final ML-DSA-87 encoding.
 */
/** `open` so tests can subclass it and observe what plaintext/keys are handed to the cipher. */
open class VaultCrypto(private val random: SecureRandom = SecureRandom()) {
    init { CryptoBootstrap.ensure() }

    fun generateHybridKem(): HybridKemKeyPair {
        val gen = MLKEMKeyPairGenerator()
        gen.init(MLKEMKeyGenerationParameters(random, MLKEMParameters.ml_kem_1024))
        val k = gen.generateKeyPair()
        val kyberPub = (k.public as MLKEMPublicKeyParameters).encoded
        val kyberPriv = (k.private as MLKEMPrivateKeyParameters).encoded

        val xGen = KeyPairGenerator.getInstance("X25519")
        xGen.initialize(NamedParameterSpec("X25519"), random)
        val x = xGen.generateKeyPair()
        return HybridKemKeyPair(
            mlkemPublic = kyberPub,
            mlkemPrivate = kyberPriv,
            x25519Public = x.public.encoded,
            x25519Private = x.private.encoded,
        )
    }

    fun generateHybridSig(): HybridSigKeyPair {
        val gen = DilithiumKeyPairGenerator()
        gen.init(DilithiumKeyGenerationParameters(random, DilithiumParameters.dilithium5))
        val kp = gen.generateKeyPair()
        return HybridSigKeyPair(
            mldsaPublic = (kp.public as DilithiumPublicKeyParameters).encoded,
            mldsaPrivate = (kp.private as DilithiumPrivateKeyParameters).encoded,
        )
    }

    fun deriveKek(passphrase: CharArray, salt: ByteArray, params: KdfParams): ByteArray {
        val p = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withSalt(salt)
            .withMemoryAsKB(params.memoryKb)
            .withIterations(params.iterations)
            .withParallelism(params.parallelism)
            .build()
        val gen = Argon2BytesGenerator()
        gen.init(p)
        val out = ByteArray(params.hashLength)
        // D11: encode the passphrase without materializing it as a String. A String
        // copy of the passphrase can never be wiped; CharBuffer.wrap() does not copy
        // the characters and the encoder's heap buffer is zeroized below. The UTF-8
        // bytes are identical to String(passphrase).toByteArray(UTF_8), so existing
        // vault files keep unlocking (pinned by SecretsHygieneTest).
        val encoded = Charsets.UTF_8.encode(CharBuffer.wrap(passphrase))
        val passBytes = ByteArray(encoded.remaining())
        try {
            encoded.get(passBytes)
            gen.generateBytes(passBytes, out)
        } finally {
            fillZero(passBytes)
            if (encoded.hasArray()) fillZero(encoded.array())
        }
        return out
    }

    fun wrap(kek: ByteArray, plaintext: ByteArray, aad: ByteArray): AeadBox = aeadEncrypt(kek, plaintext, aad)
    fun unwrap(kek: ByteArray, box: AeadBox, aad: ByteArray): AppResult<ByteArray> = aeadDecrypt(kek, box, aad)

    fun signManifest(mldsaPrivateEncoded: ByteArray, manifestBytes: ByteArray): ByteArray {
        val priv = DilithiumPrivateKeyParameters(DilithiumParameters.dilithium5, mldsaPrivateEncoded, null)
        val signer = DilithiumSigner()
        signer.init(true, priv)
        return signer.generateSignature(manifestBytes)
    }

    fun verifyManifest(mldsaPublicEncoded: ByteArray, manifestBytes: ByteArray, signature: ByteArray): Boolean {
        val pub = DilithiumPublicKeyParameters(DilithiumParameters.dilithium5, mldsaPublicEncoded)
        val signer = DilithiumSigner()
        signer.init(false, pub)
        return signer.verifySignature(manifestBytes, signature)
    }

    fun encapsulateForRecipient(mlkemPublicEncoded: ByteArray, x25519PublicEncoded: ByteArray): Pair<ByteArray, ByteArray> {
        val kemGen = MLKEMGenerator(random)
        val pub = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_1024, mlkemPublicEncoded)
        val secretWithEnc = kemGen.generateEncapsulated(pub)
        val mlkemSecret = secretWithEnc.secret.copyOf(32)
        val mlkemCipher = secretWithEnc.encapsulation

        val kf = KeyFactory.getInstance("X25519")
        val xPub = kf.generatePublic(X509EncodedKeySpec(x25519PublicEncoded))
        val kpGen = KeyPairGenerator.getInstance("X25519")
        kpGen.initialize(NamedParameterSpec("X25519"), random)
        val eph = kpGen.generateKeyPair()
        val ka = KeyAgreement.getInstance("X25519")
        ka.init(eph.private)
        ka.doPhase(xPub, true)
        val xSecret = ka.generateSecret()

        val combined = hkdfSha256(concat(mlkemSecret, xSecret), info = "opencode-vault-dek-v1".toByteArray(Charsets.UTF_8), length = 32)
        val ephPub = eph.public.encoded
        val packed = ByteArray(4 + mlkemCipher.size + 4 + ephPub.size)
        putInt(packed, 0, mlkemCipher.size)
        System.arraycopy(mlkemCipher, 0, packed, 4, mlkemCipher.size)
        putInt(packed, 4 + mlkemCipher.size, ephPub.size)
        System.arraycopy(ephPub, 0, packed, 8 + mlkemCipher.size, ephPub.size)
        fillZero(mlkemSecret); fillZero(xSecret)
        return combined to packed
    }

    fun decapsulate(mlkemPrivateEncoded: ByteArray, x25519PrivateEncoded: ByteArray, packed: ByteArray): AppResult<ByteArray> = try {
        val mlkemCipherLen = getInt(packed, 0)
        val mlkemCipher = packed.copyOfRange(4, 4 + mlkemCipherLen)
        val ephLen = getInt(packed, 4 + mlkemCipherLen)
        val ephPub = packed.copyOfRange(8 + mlkemCipherLen, 8 + mlkemCipherLen + ephLen)

        val priv = MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_1024, mlkemPrivateEncoded)
        val extractor = MLKEMExtractor(priv)
        val mlkemSecret = extractor.extractSecret(mlkemCipher).copyOf(32)

        val kf = KeyFactory.getInstance("X25519")
        val xPriv = kf.generatePrivate(PKCS8EncodedKeySpec(x25519PrivateEncoded))
        val xEphPub = kf.generatePublic(X509EncodedKeySpec(ephPub))
        val ka = KeyAgreement.getInstance("X25519")
        ka.init(xPriv)
        ka.doPhase(xEphPub, true)
        val xSecret = ka.generateSecret()
        val combined = hkdfSha256(concat(mlkemSecret, xSecret), info = "opencode-vault-dek-v1".toByteArray(Charsets.UTF_8), length = 32)
        fillZero(mlkemSecret); fillZero(xSecret)
        Result.success(combined)
    } catch (t: Throwable) {
        appFailure(ErrorCode.CRYPTO_ERROR, "Failed to decapsulate vault key", cause = t)
    }

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    /**
     * XChaCha20-Poly1305. [nonce] must never repeat for a given [key]; the
     * default draws fresh random bytes. An explicit nonce exists for golden
     * test vectors only - reusing a (key, nonce) pair breaks the cipher.
     */
    fun aeadEncrypt(key: ByteArray, plaintext: ByteArray, aad: ByteArray, nonce: ByteArray = randomBytes(24)): AeadBox {
        val subKey = hchacha20(key.copyOf(32), nonce.copyOfRange(0, 16))
        val chachaNonce = ByteArray(12)
        System.arraycopy(nonce, 16, chachaNonce, 4, 8) // 4 zero bytes + last 8 bytes of 24-byte nonce
        val cipher = org.bouncycastle.crypto.modes.ChaCha20Poly1305()
        val params = org.bouncycastle.crypto.params.AEADParameters(org.bouncycastle.crypto.params.KeyParameter(subKey), 128, chachaNonce, aad)
        cipher.init(true, params)
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        var len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        len += cipher.doFinal(out, len)
        fillZero(subKey)
        return AeadBox(nonce, out.copyOf(len))
    }

    fun aeadDecrypt(key: ByteArray, box: AeadBox, aad: ByteArray): AppResult<ByteArray> = try {
        val nonce = box.nonce
        require(nonce.size == 24) { "Invalid nonce length" }
        val subKey = hchacha20(key.copyOf(32), nonce.copyOfRange(0, 16))
        val chachaNonce = ByteArray(12)
        System.arraycopy(nonce, 16, chachaNonce, 4, 8)
        val cipher = org.bouncycastle.crypto.modes.ChaCha20Poly1305()
        val params = org.bouncycastle.crypto.params.AEADParameters(org.bouncycastle.crypto.params.KeyParameter(subKey), 128, chachaNonce, aad)
        cipher.init(false, params)
        val out = ByteArray(cipher.getOutputSize(box.ciphertext.size))
        var len = cipher.processBytes(box.ciphertext, 0, box.ciphertext.size, out, 0)
        len += cipher.doFinal(out, len)
        fillZero(subKey)
        Result.success(out.copyOf(len))
    } catch (t: Throwable) {
        appFailure(ErrorCode.VAULT_AUTH_FAILED, "Decryption/authentication failed", cause = t)
    }

    /**
     * HChaCha20 per draft-irtf-cfrg-xchacha: derives a 256-bit subkey from key + 16-byte nonce.
     */
    private fun hchacha20(key: ByteArray, nonce16: ByteArray): ByteArray {
        fun le(u: ByteArray, o: Int): Int = (u[o].toInt() and 0xff) or ((u[o + 1].toInt() and 0xff) shl 8) or ((u[o + 2].toInt() and 0xff) shl 16) or ((u[o + 3].toInt() and 0xff) shl 24)
        fun rotl(v: Int, c: Int): Int = (v shl c) or (v ushr (32 - c))
        fun q(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
            x[a] = x[a] + x[b]; x[d] = rotl(x[d] xor x[a], 16)
            x[c] = x[c] + x[d]; x[b] = rotl(x[b] xor x[c], 12)
            x[a] = x[a] + x[b]; x[d] = rotl(x[d] xor x[a], 8)
            x[c] = x[c] + x[d]; x[b] = rotl(x[b] xor x[c], 7)
        }
        val st = intArrayOf(
            0x61707865, 0x3320646e, 0x79622d32, 0x6b206574,
            le(key,0), le(key,4), le(key,8), le(key,12),
            le(key,16), le(key,20), le(key,24), le(key,28),
            le(nonce16,0), le(nonce16,4), le(nonce16,8), le(nonce16,12)
        )
        repeat(10) {
            q(st,0,4,8,12); q(st,1,5,9,13); q(st,2,6,10,14); q(st,3,7,11,15)
            q(st,0,5,10,15); q(st,1,6,11,12); q(st,2,7,8,13); q(st,3,4,9,14)
        }
        val out = ByteArray(32)
        fun pack(v: Int, o: Int) { out[o]=(v and 0xff).toByte(); out[o+1]=((v ushr 8) and 0xff).toByte(); out[o+2]=((v ushr 16) and 0xff).toByte(); out[o+3]=((v ushr 24) and 0xff).toByte() }
        for (i in 0..3) pack(st[i], i*4)
        for (i in 0..3) pack(st[i+12], 16 + i*4)
        return out
    }

    open fun xchachaEncrypt(key: ByteArray, plaintext: ByteArray, aad: ByteArray, nonce: ByteArray = randomBytes(24)): AeadBox =
        aeadEncrypt(key, plaintext, aad, nonce)
    open fun xchachaDecrypt(key: ByteArray, box: AeadBox, aad: ByteArray): AppResult<ByteArray> = aeadDecrypt(key, box, aad)

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray = ByteArray(32), info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(0x01.toByte())
        return mac.doFinal().copyOf(length)
    }

    private fun concat(a: ByteArray, b: ByteArray): ByteArray {
        val out = ByteArray(a.size + b.size)
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size, b.size)
        return out
    }

    private fun putInt(buf: ByteArray, off: Int, v: Int) {
        buf[off] = ((v ushr 24) and 0xff).toByte()
        buf[off + 1] = ((v ushr 16) and 0xff).toByte()
        buf[off + 2] = ((v ushr 8) and 0xff).toByte()
        buf[off + 3] = (v and 0xff).toByte()
    }
    private fun getInt(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xff) shl 24) or ((buf[off + 1].toInt() and 0xff) shl 16) or
            ((buf[off + 2].toInt() and 0xff) shl 8) or (buf[off + 3].toInt() and 0xff)
}

fun ByteArray.zeroize() { fillZero(this) }
private fun fillZero(a: ByteArray) { java.util.Arrays.fill(a, 0.toByte()) }
