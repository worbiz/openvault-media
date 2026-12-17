package io.opencode.vault

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VaultCryptoTest {
    private val crypto = VaultCrypto()

    @Test
    fun `hybrid kem roundtrip`() {
        val kem = crypto.generateHybridKem()
        val (dek, packed) = crypto.encapsulateForRecipient(kem.mlkemPublic, kem.x25519Public)
        val recovered = crypto.decapsulate(kem.mlkemPrivate, kem.x25519Private, packed).getOrThrow()
        assertContentEquals(dek, recovered)
    }

    @Test
    fun `mldsa87 sign verify`() {
        val sig = crypto.generateHybridSig()
        val msg = "vault-manifest".toByteArray()
        val s = crypto.signManifest(sig.mldsaPrivate, msg)
        assertTrue(crypto.verifyManifest(sig.mldsaPublic, msg, s))
        assertTrue(!crypto.verifyManifest(sig.mldsaPublic, "tampered".toByteArray(), s))
    }

    @Test
    fun `aead roundtrip and tamper fails`() {
        val key = crypto.randomBytes(32)
        val box = crypto.xchachaEncrypt(key, "secret payload".toByteArray(), "aad".toByteArray())
        val plain = crypto.xchachaDecrypt(key, box, "aad".toByteArray()).getOrThrow()
        assertEquals("secret payload", plain.toString(Charsets.UTF_8))
        val tampered = box.copy(ciphertext = box.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 0xff).toByte() })
        val bad = crypto.xchachaDecrypt(key, tampered, "aad".toByteArray())
        assertTrue(bad.isFailure)
    }
}
