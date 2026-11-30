package uk.jj.pdfplus

import android.content.Intent
import android.graphics.RectF
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uk.jj.pdfplus.pdf.*
import uk.jj.pdfplus.reader.Reader
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class DocumentDeviceTest {
    private lateinit var work: File
    @Before fun createFolder() { work = Files.createTempDirectory(App.instance.cacheDir.toPath(), "device-test").toFile() }
    @After fun cleanup() { work.deleteRecursively() }

    private fun blank(count: Int = 2): File = File(work, "original.pdf").also { PdfTools.blank(it, 595f, 842f, count) }
    private fun <T> read(file: File, password: String? = null, action: (PdfDoc) -> T): T {
        val pdf = PdfDoc.open(file.path, password)
        try { return action(pdf) } finally { pdf.close() }
    }

    @Test fun renderEditSaveAndReopen() {
        val original = blank()
        read(original) { pdf ->
            val thumbnail = pdf.thumbnail(0, 140)
            assertEquals(140, thumbnail.width)
            thumbnail.recycle()
            pdf.addFreeText(0, RectF(20f, 20f, 220f, 80f), "Site note", 14f, android.graphics.Color.BLUE)
            assertTrue(pdf.hasChanges)
            pdf.undo()
            assertTrue(pdf.canRedo)
            pdf.redo()
            pdf.save()
        }
        read(original) { assertTrue(it.annots(0).any { a -> a.contents == "Site note" }) }
    }

    @Test fun splitDoesNotReplaceExistingAndMergeRestoresPageCount() {
        val original = blank(3)
        val first = PdfTools.split(original.path, 2, work, "part")
        val again = PdfTools.split(original.path, 2, work, "part")
        assertTrue(first.intersect(again.toSet()).isEmpty())
        val merged = File(work, "merged.pdf")
        PdfTools.merge(first.map { it.path }, merged.path)
        read(merged) { assertEquals(3, it.pageCount) }
    }

    @Test fun encryptedPdfRoundTripsPunctuationAndUnicode() {
        val original = blank()
        val protected = File(work, "locked.pdf")
        val pass = "Résumé,=図42"
        val owner = "Owner,£+84"
        PdfTools.protect(original.path, protected.path, pass, owner, true, false, false, false)
        read(protected, pass) { assertEquals(2, it.pageCount); assertFalse(it.copyAllowed) }
        assertTrue(runCatching { read(protected, "wrong") {} }.isFailure)
        val unlocked = File(work, "unlocked.pdf")
        assertTrue(runCatching { PdfTools.unlock(protected.path, pass, unlocked.path) }.isFailure)
        PdfTools.unlock(protected.path, owner, unlocked.path)
        read(unlocked) { assertEquals(2, it.pageCount) }
    }

    @Test fun permanentlyRedactedTextIsAbsentAfterReopening() {
        val original = blank(1)
        val marked = File(work, "marked.pdf")
        PdfTools.headerFooter(original.path, marked.path, "REMOVE-ME", "", 16f)
        read(marked) { pdf ->
            assertTrue(pdf.pageText(0).contains("REMOVE-ME"))
            pdf.addRedactMark(0, RectF(0f, 0f, 595f, 90f), null)
            assertEquals(1, pdf.applyRedactions(0, true))
            pdf.save()
        }
        read(marked) { assertFalse(it.pageText(0).contains("REMOVE-ME")) }
        assertFalse(marked.readText(Charsets.ISO_8859_1).contains("/Prev "))
    }

    @Test fun viewIntentSurvivesActivityRecreation() {
        val file = blank()
        val intent = Intent(App.instance, MainActivity::class.java).setAction(Intent.ACTION_VIEW)
            .setDataAndType(androidx.core.content.FileProvider.getUriForFile(App.instance, "uk.jj.pdfplus.files", file), "application/pdf").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            fun awaitOpen() {
                var opened = false
                repeat(100) {
                    scenario.onActivity { opened = Reader.current?.name?.startsWith("original") == true && Reader.current?.doc != null }
                    if (opened) return
                    Thread.sleep(100)
                }
                fail("Document did not open")
            }
            awaitOpen()
            scenario.recreate()
            awaitOpen()
            scenario.onActivity { Reader.current?.let { Reader.closeTab(it) } }
        }
    }
}
