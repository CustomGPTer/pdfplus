package uk.jj.pdfplus.pdf

import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject
import java.io.File
import java.util.Collections
import java.util.WeakHashMap

/**
 * Guards against MuPDF repairing a damaged file in the middle of an edit.
 *
 * MuPDF reads objects lazily. When it meets an object whose cross-reference entry is wrong it rebuilds the
 * whole table from the file. Objects created since the file was opened only exist in memory, so the rebuild
 * drops them and later objects reuse their numbers. Pages edited before the repair then point at the wrong
 * objects: glyph drawings, picture data or nothing. The saved file shows black shapes and missing content.
 *
 * [settle] parses every object as soon as a file is opened for editing, so any repair happens before the
 * first change. [save] refuses to write if a repair still happened later, and [verify] reopens every written
 * file and checks that each page's content is intact before the file is kept.
 */
object PdfIntegrity {

    class Damaged(message: String) : IllegalStateException(message)

    private const val LATE_REPAIR = "This PDF is damaged and PDF+ had to repair it while working. " +
        "Nothing was saved. Open it, choose Save a copy, then run the tool on the copy."

    private val repairedWhenSettled: MutableMap<PDFDocument, Boolean> = Collections.synchronizedMap(WeakHashMap())

    /** Parses every object now. Call straight after opening, before any change. */
    fun settle(doc: PDFDocument) {
        var repaired = doc.wasRepaired()
        loadAll(doc)
        // A repair renumbers the table; walk it again so every rebuilt object has been parsed too.
        if (doc.wasRepaired() != repaired) { repaired = doc.wasRepaired(); loadAll(doc) }
        repairedWhenSettled[doc] = doc.wasRepaired()
    }

    private fun loadAll(doc: PDFDocument) {
        val count = doc.countObjects()
        for (num in 1 until count) {
            val ref = runCatching { doc.newIndirect(num, 0) }.getOrNull() ?: continue
            try {
                runCatching {
                    val target = ref.resolve()
                    if (target !== ref) target.release()
                }
            } finally { ref.release() }
        }
        for (page in 0 until doc.countPages()) runCatching { doc.findPage(page).release() }
    }

    /** True when MuPDF repaired the file after [settle] ran, so edits made before the repair may be lost. */
    fun repairedLate(doc: PDFDocument): Boolean {
        val settled = repairedWhenSettled[doc] ?: return false
        return doc.wasRepaired() && !settled
    }

    fun checkNotRepairedLate(doc: PDFDocument) {
        if (repairedLate(doc)) throw Damaged(LATE_REPAIR)
    }

    /** Saves, then reopens the result and checks it. A failed check deletes the output. */
    fun save(doc: PDFDocument, out: String, options: String, password: String? = null) {
        checkNotRepairedLate(doc)
        val pages = doc.countPages()
        try {
            doc.save(out, options)
            verify(File(out), if (options.contains("encrypt=keep")) password else null, pages)
        } catch (error: Throwable) {
            File(out).delete()
            throw error
        }
    }

    /**
     * Reopens [file] and checks that it opens without repair, has the expected number of pages, and that every
     * page's content entries are streams. Throws [Damaged] when any check fails.
     */
    fun verify(file: File, password: String? = null, expectedPages: Int? = null) {
        val opened = try { Document.openDocument(file.path) } catch (error: Exception) {
            throw Damaged("The saved PDF could not be reopened: ${error.message}")
        }
        try {
            if (opened.needsPassword() && (password == null || !opened.authenticatePassword(password))) return
            val pdf = opened.asPDF() ?: throw Damaged("The saved file is not a PDF")
            val pages = pdf.countPages()
            if (expectedPages != null && pages != expectedPages) throw Damaged("The saved PDF has $pages pages instead of $expectedPages")
            for (i in 0 until pages) {
                val page = pdf.findPage(i)
                try {
                    val contents = page.get("Contents")
                    try { checkContents(contents, i) } finally { contents.release() }
                } finally { page.release() }
            }
            loadAll(pdf)
            if (pdf.wasRepaired()) throw Damaged("The saved PDF is damaged")
        } finally { opened.destroy() }
    }

    /** Frees a wrapper now instead of waiting for the finalizer. The shared Null object is never freed. */
    fun PDFObject?.release() { if (this != null && this !== PDFObject.Null) runCatching { destroy() } }

    private fun checkContents(contents: PDFObject?, page: Int) {
        if (contents == null || contents.isNull) return
        if (contents.isArray) {
            for (k in 0 until contents.size()) {
                val part = contents.get(k)
                try { if (!part.isStream) throw Damaged("Page ${page + 1} of the saved PDF is damaged") } finally { part.release() }
            }
        } else if (!contents.isStream) throw Damaged("Page ${page + 1} of the saved PDF is damaged")
    }
}
