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
        return File(File(App.instance.noBackupFilesDir, "edit-recovery").apply { mkdirs() }, "$id.draft.pdf")
    }
    fun fileFor(path: String) = journal(path)
    fun record(d: PdfDoc, target: File) {
        val pdf = d.pdf ?: return
        // Keep object numbers and the reader's undo history. Use a complete private draft
        // so recovery can reopen it independently after process death.
        if (pdf.countSignatures() != 0) {
            // For signed documents the byte ranges of the existing signatures must survive.
            d.writeRecoveryCopy(target, signed = true)
        } else d.writeRecoveryCopy(target, signed = false)
    }
}
