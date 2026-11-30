package uk.jj.pdfplus.pdf

import uk.jj.pdfplus.App
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** A MuPDF journal belongs to a particular on-disk revision. MuPDF also validates it on load. */
internal object EditRecovery {
    private fun journal(path: String): File {
        val source = File(path)
        val data = "${source.canonicalPath}\u0000${source.length()}\u0000${source.lastModified()}"
        val id = MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(App.instance.noBackupFilesDir, "edit-recovery").apply { mkdirs() }, "$id.journal")
    }
    fun fileFor(path: String) = journal(path)
    fun record(d: PdfDoc, target: File) {
        val pdf = d.pdf ?: return
        val tmp = File.createTempFile("edit-", ".partial", target.parentFile)
        try {
            pdf.saveJournal(tmp.path)
            java.io.RandomAccessFile(tmp, "rw").use { it.fd.sync() }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }
}
