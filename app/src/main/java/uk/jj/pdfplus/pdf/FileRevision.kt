package uk.jj.pdfplus.pdf

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest

internal class SourceChanged : java.io.IOException("The PDF on disk changed. Save a separate copy to keep your edits.")

internal object FileRevision {
    fun attributes(file: File): BasicFileAttributes =
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)

    fun sameFile(a: BasicFileAttributes, b: BasicFileAttributes) =
        a.size() == b.size() && a.lastModifiedTime() == b.lastModifiedTime() && a.fileKey() == b.fileKey()

    fun digest(file: File): ByteArray {
        val before = attributes(file)
        val hash = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream(), hash).use { input ->
            val buffer = ByteArray(65536)
            while (input.read(buffer) != -1) Unit
        }
        if (!sameFile(before, attributes(file))) throw SourceChanged()
        return hash.digest()
    }
}
