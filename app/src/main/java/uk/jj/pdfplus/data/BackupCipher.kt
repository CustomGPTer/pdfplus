package uk.jj.pdfplus.data

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object BackupCipher {
    private val header = "PDFPLUS-B1".toByteArray(Charsets.US_ASCII)
    private const val SALT = 16
    private const val NONCE = 12
    const val LIMIT = 16 * 1024 * 1024

    private fun cipher(mode: Int, password: CharArray, salt: ByteArray, nonce: ByteArray): Cipher {
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
        try {
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(header)
            }
        } finally { key.fill(0) }
    }

    fun encrypt(plain: ByteArray, password: CharArray): ByteArray {
        require(plain.size <= LIMIT - 64)
        val random = SecureRandom()
        val salt = ByteArray(SALT).also(random::nextBytes)
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        return header + salt + nonce + cipher(Cipher.ENCRYPT_MODE, password, salt, nonce).doFinal(plain)
    }

    fun decrypt(encrypted: ByteArray, password: CharArray): ByteArray {
        val end = header.size + SALT + NONCE
        require(encrypted.size in (end + 16)..LIMIT && encrypted.copyOfRange(0, header.size).contentEquals(header)) { "Unknown backup format" }
        val salt = encrypted.copyOfRange(header.size, header.size + SALT)
        val nonce = encrypted.copyOfRange(header.size + SALT, end)
        return cipher(Cipher.DECRYPT_MODE, password, salt, nonce).doFinal(encrypted, end, encrypted.size - end)
    }
}
