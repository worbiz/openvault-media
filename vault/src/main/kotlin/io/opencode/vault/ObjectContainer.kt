package io.opencode.vault

import io.opencode.vaultdomain.AppError
import io.opencode.vaultdomain.AppException
import io.opencode.vaultdomain.ErrorCode
import okio.BufferedSink
import okio.BufferedSource
import java.security.MessageDigest

/**
 * OV01 - the on-disk container of a single vault object.
 *
 * Wire format, all lengths big-endian Int32:
 *
 *     "OV01" | wrappedDekLen:Int | wrappedDek
 *           | (nonceLen:Int | nonce | ciphertextLen:Int | ciphertext)* until EOF
 *
 * Every chunk is sealed with XChaCha20-Poly1305 under the object's DEK; the
 * AAD binds each chunk to its entry id. The hybrid KEM that produces DEK and
 * wrappedDek stays in FileVaultStore - this module only frames and seals.
 *
 * The byte layout is pinned by ObjectContainerTest with a golden fixture that
 * was computed independently from the description above (XChaCha20-Poly1305
 * per draft-irtf-cfrg-xchacha, verified against that draft's test vectors).
 * If that test fails, put()/open() drifted from the format and previously
 * written objects would no longer open.
 */
internal object ObjectContainer {
    const val MAGIC = "OV01"
    const val CHUNK_SIZE = 1024 * 1024

    /**
     * Writes the container for one object and returns what was learned about
     * the plaintext on the way (SHA-256 and size, for the vault index entry).
     */
    fun write(
        out: BufferedSink,
        crypto: VaultCrypto,
        id: String,
        dek: ByteArray,
        wrappedDek: ByteArray,
        plaintext: BufferedSource,
    ): ContainerStats {
        out.writeUtf8(MAGIC)
        writeInt(out, wrappedDek.size)
        out.write(wrappedDek)
        val digest = MessageDigest.getInstance("SHA-256")
        var plainSize = 0L
        val buf = ByteArray(CHUNK_SIZE)
        try {
            while (true) {
                val read = plaintext.read(buf, 0, CHUNK_SIZE)
                if (read <= 0) break
                // D12: this copy carries the plaintext of the chunk and
                // must not outlive the encryption right below.
                val plain = buf.copyOf(read)
                try {
                    digest.update(plain, 0, read)
                    plainSize += read
                    val box = crypto.xchachaEncrypt(dek, plain, aad = id.toByteArray())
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
        return ContainerStats(
            sha256Hex = digest.digest().joinToString("") { "%02x".format(it) },
            plainSizeBytes = plainSize,
        )
    }
}

/** What [ObjectContainer.write] learned about the plaintext while sealing it. */
internal data class ContainerStats(val sha256Hex: String, val plainSizeBytes: Long)

/** Reads back what [ObjectContainer.write] wrote; format notes live there. */
internal class ObjectContainerReader(
    private val source: BufferedSource,
    private val crypto: VaultCrypto,
    private val id: String,
) {
    /** KEM-wrapped DEK from the container header; FileVaultStore decapsulates it. */
    val wrappedDek: ByteArray = readHeader()

    private fun readHeader(): ByteArray {
        val magic = source.readUtf8(4)
        if (magic != ObjectContainer.MAGIC) {
            source.close()
            throw AppException(AppError(ErrorCode.VAULT_CORRUPT, "Bad object header for $id"))
        }
        val wrappedLen = readInt(source)
        return source.readByteArray(wrappedLen.toLong())
    }

    /**
     * Decrypts the remaining chunks into [into] until EOF and returns the
     * SHA-256 of the plaintext. Per-chunk tags only prove that no single chunk
     * was modified; the index hash is what detects a dropped/reordered chunk,
     * because the AAD binds a chunk to the entry id but not to its position.
     */
    fun decryptInto(dek: ByteArray, into: BufferedSink): String {
        val digest = MessageDigest.getInstance("SHA-256")
        while (!source.exhausted()) {
            val nonceLen = readInt(source); val nonce = source.readByteArray(nonceLen.toLong())
            val ctLen = readInt(source); val ct = source.readByteArray(ctLen.toLong())
            val chunk = crypto.xchachaDecrypt(dek, AeadBox(nonce, ct), id.toByteArray()).getOrElse {
                throw (it as? AppException ?: AppException(AppError(ErrorCode.CRYPTO_ERROR, it.message ?: "decrypt failed"), it))
            }
            // D12: the decrypted chunk is copied into the okio buffer above, so
            // this array must not outlive the copy - wipe it right away.
            into.write(chunk)
            digest.update(chunk, 0, chunk.size)
            chunk.fill(0.toByte())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

private fun writeInt(sink: BufferedSink, v: Int) {
    sink.writeByte((v ushr 24) and 0xff); sink.writeByte((v ushr 16) and 0xff)
    sink.writeByte((v ushr 8) and 0xff); sink.writeByte(v and 0xff)
}

private fun readInt(source: BufferedSource): Int {
    val b0 = source.readByte().toInt() and 0xff; val b1 = source.readByte().toInt() and 0xff
    val b2 = source.readByte().toInt() and 0xff; val b3 = source.readByte().toInt() and 0xff
    return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
}
