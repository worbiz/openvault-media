package io.opencode.vault

import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Golden fixture for the OV01 object container (C1 of the architecture review).
 *
 * The expected bytes were derived independently of the implementation: from
 * the format description in ObjectContainer.kt, using XChaCha20-Poly1305 per
 * draft-irtf-cfrg-xchacha, verified against that draft's own test vectors
 * (HChaCha20 block function 2.2.1, AEAD 2.8/A.3.1). A failure here means
 * put()/open() drifted from the on-disk format and previously written vault
 * objects would no longer open - do not regenerate this literal casually.
 */
class ObjectContainerTest {

    @Test
    fun `OV01 container bytes match the golden fixture`() {
        val out = Buffer()
        val stats = ObjectContainer.write(
            out = out,
            crypto = FixedNonceCrypto(),
            id = ID,
            dek = DEK,
            wrappedDek = WRAPPED_DEK,
            plaintext = Buffer().write(PLAINTEXT),
        )

        assertEquals(EXPECTED_SHA256, stats.sha256Hex, "SHA-256 over the plaintext")
        assertEquals(PLAINTEXT.size.toLong(), stats.plainSizeBytes, "plaintext size")
        assertEquals(EXPECTED_CONTAINER_HEX, out.readByteString().hex(), "OV01 container bytes")
    }

    /** Routes the fixture's deterministic nonce through the real cipher. */
    private class FixedNonceCrypto : VaultCrypto() {
        override fun xchachaEncrypt(key: ByteArray, plaintext: ByteArray, aad: ByteArray, nonce: ByteArray): AeadBox =
            super.xchachaEncrypt(key, plaintext, aad, NONCE)
    }

    private companion object {
        const val ID = "entry-0001"
        val DEK = ByteArray(32) { it.toByte() } // 000102...1f
        val WRAPPED_DEK = ByteArray(300) { ((it * 7 + 3) and 0xff).toByte() } // pins the 4-byte BE length (00 00 01 2c)
        val NONCE = ByteArray(24) { (0xa0 + it).toByte() } // a0a1...b7
        val PLAINTEXT = "openvault-media: OV01 golden fixture\n".toByteArray()
        const val EXPECTED_SHA256 = "8d99e3d75d26d92e9421c23ffe7ad2d91c3f3281746c68c6664fb87642682187"
        const val EXPECTED_CONTAINER_HEX =
            "4f5630310000012c030a11181f262d343b424950575e656c737a81888f969da4abb2b9c0c7ced5dce3eaf1" +
            "f8ff060d141b222930373e454c535a61686f767d848b9299a0a7aeb5bcc3cad1d8dfe6edf4fb020910171e" +
            "252c333a41484f565d646b727980878e959ca3aab1b8bfc6cdd4dbe2e9f0f7fe050c131a21282f363d444b" +
            "525960676e757c838a91989fa6adb4bbc2c9d0d7dee5ecf3fa01080f161d242b323940474e555c636a7178" +
            "7f868d949ba2a9b0b7bec5ccd3dae1e8eff6fd040b121920272e353c434a51585f666d747b828990979ea5" +
            "acb3bac1c8cfd6dde4ebf2f900070e151c232a31383f464d545b626970777e858c939aa1a8afb6bdc4cbd2" +
            "d9e0e7eef5fc030a11181f262d343b424950575e656c737a81888f969da4abb2b9c0c7ced5dce3eaf1f8ff" +
            "060d141b22293000000018a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7000000352a9c6f73" +
            "c13cd1c0154240ec1559c2fa1be5c91c9b26adb67124ee89c7c5974ea5f2d84a4cb4ee54a8c77b52490bb9" +
            "3c5992cb73d1"
    }
}
