package uk.jj.pdfplus

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import uk.jj.pdfplus.data.BackupCipher
import javax.crypto.AEADBadTagException

class BackupCipherTest {
    private val password = "p@ss,☕/2026".toCharArray()
    @Test fun roundTripAndFreshSalt() {
        val data = "Bookmarked PDF · page 42".toByteArray()
        val first = BackupCipher.encrypt(data, password)
        assertFalse(first.contentEquals(BackupCipher.encrypt(data, password)))
        assertArrayEquals(data, BackupCipher.decrypt(first, password))
    }
    @Test fun rejectsWrongPasswordAndChangedCiphertext() {
        val encrypted = BackupCipher.encrypt(byteArrayOf(1, 2, 3), password)
        assertThrows(AEADBadTagException::class.java) { BackupCipher.decrypt(encrypted, "another password".toCharArray()) }
        encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 1).toByte()
        assertThrows(AEADBadTagException::class.java) { BackupCipher.decrypt(encrypted, password) }
    }
    @Test fun rejectsUnknownAndTruncatedData() {
        assertThrows(IllegalArgumentException::class.java) { BackupCipher.decrypt(byteArrayOf(0, 1), password) }
    }
}
