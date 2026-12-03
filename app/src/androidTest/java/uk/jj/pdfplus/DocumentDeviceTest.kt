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

    @Test fun recoveryPreservesDraftAndOriginalSeparately() {
        val original = blank()
        val initial = original.readBytes()
        val draft = File(work, "recovery.pdf")
        read(original) { pdf ->
            pdf.addFreeText(0, RectF(20f, 20f, 200f, 80f), "Recovery note", 14f, android.graphics.Color.BLACK)
            pdf.writeRecoveryCopy(draft, false)
            assertTrue(pdf.hasChanges)
        }
        assertArrayEquals(initial, original.readBytes())
        read(original) { pdf ->
            pdf.recoverEdits(draft)
            assertTrue(pdf.annots(0).any { it.contents == "Recovery note" })
            pdf.save()
        }
        read(original) { assertTrue(it.annots(0).any { a -> a.contents == "Recovery note" }) }
    }

    @Test fun unicodeWatermarkAndIndependentPageCopy() {
        val original = blank()
        val output = File(work, "unicode.pdf")
        PdfTools.watermark(original.path, output.path, "Résumé 東京", 36f, 1f, 0f, android.graphics.Color.BLACK)
        read(output) { pdf ->
            assertTrue(pdf.pageText(0).contains("Résumé"))
            assertTrue(pdf.pageText(0).contains("東京"))
            pdf.addNote(0, 35f, 35f, "Keep this mark", android.graphics.Color.BLUE)
            PageOps.duplicate(pdf, listOf(0))
            pdf.structureChanged()
            assertEquals(3, pdf.pageCount)
            assertTrue(pdf.annots(1).any { it.contents == "Keep this mark" })
            pdf.save()
        }
        read(output) { assertEquals(3, it.pageCount) }
    }

    @Test fun compareFindsChangedPageOnly() {
        val original = blank(1)
        val other = File(work, "other.pdf")
        PdfTools.headerFooter(original.path, other.path, "Changed", "", 18f)
        val report = File(work, "changes.pdf")
        assertEquals(0, RevisionDiff.compare(original.path, original.path, report) { _, _ -> })
        assertEquals(1, RevisionDiff.compare(original.path, other.path, report) { _, _ -> })
        read(report) { assertEquals(1, it.pageCount) }
    }

    @Test fun failedExportKeepsOriginalAndEdits() {
        val original = blank()
        val bytes = original.readBytes()
        read(original) { pdf ->
            pdf.addNote(0, 40f, 40f, "Still here", android.graphics.Color.BLUE)
            assertTrue(runCatching { pdf.saveAs(File(work, "absent/child.pdf").path) }.isFailure)
            assertArrayEquals(bytes, original.readBytes())
            assertTrue(pdf.hasChanges)
            pdf.save()
        }
        read(original) { assertTrue(it.annots(0).any { a -> a.contents == "Still here" }) }
    }

    @Test fun formValuePersistsAfterSave() {
        val original = blank()
        read(original) { pdf ->
            assertTrue(Editor.addTextField(pdf, 0, RectF(50f, 50f, 260f, 105f), false))
            pdf.setWidgetText(0, 0, "Approved")
            pdf.save()
        }
        read(original) { assertEquals("Approved", it.rawWidget(0, 0)?.value) }
    }

    @Test fun indexChangeAndPrivateCollectionVisibility() {
        val original = blank()
        val db = App.db
        val id = db.addCollection("Fixture " + work.name)
        try {
            db.ensure(original.path, original.name, original.length(), 101L)
            db.addBookmark(original.path, 1, "Drawing")
            db.setInCollection(id, original.path, true)
            db.indexPages(original.path, listOf(0 to "xyztokensite"), 101L)
            assertTrue(db.searchText("xyztokensite").any { it.path == original.path })
            db.refreshAfterSave(original.path, original.length(), 102L, 2)
            assertFalse(db.searchText("xyztokensite").any { it.path == original.path })
            db.indexPages(original.path, listOf(0 to "outdatedxyztoken"), 101L)
            assertFalse(db.searchText("outdatedxyztoken").any { it.path == original.path })
            db.setSource(original.path, "private")
            assertTrue(db.collectionFiles(id).isEmpty())
            assertEquals("Drawing", db.bookmarks(original.path).single().label)
        } finally { db.deleteCollection(id); db.remove(original.path) }
    }

    @Test fun offlineOcrOnlyAddsTextToRequestedPage() {
        val picture = File(work, "scan.png")
        val bmp = android.graphics.Bitmap.createBitmap(1200, 900, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            android.graphics.Canvas(bmp).apply {
                drawColor(android.graphics.Color.WHITE)
                drawText("SITE DRAWING", 100f, 350f, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; textSize = 100f })
            }
            picture.outputStream().use { assertTrue(bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bmp.recycle() }
        val original = File(work, "scans.pdf")
        val searchable = File(work, "searchable.pdf")
        PdfTools.imagesToPdf(listOf(picture.path, picture.path), original.path, true)
        val count = kotlinx.coroutines.runBlocking { uk.jj.pdfplus.extras.Ocr.makeSearchable(original.path, searchable.path, { _, _ -> }, range = "2") }
        assertEquals(1, count)
        read(searchable) { pdf ->
            assertTrue(pdf.pageText(0).isBlank())
            assertTrue(pdf.pageText(1).contains("SITE", ignoreCase = true))
        }
    }

    @Test(timeout = 60000) fun signedDocumentDistinguishesIntegrityFromCertificateTrust() {
        val original = blank(1)
        val pair = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val subject = org.bouncycastle.asn1.x500.X500Name("CN=PDF Plus Device Test")
        val now = System.currentTimeMillis()
        val builder = org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(subject, java.math.BigInteger.ONE,
            java.util.Date(now - 86400000), java.util.Date(now + 86400000), subject, pair.public)
        val certificate = org.bouncycastle.cert.jcajce.JcaX509CertificateConverter().getCertificate(
            builder.build(org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256withRSA").build(pair.private)))
        val signer = uk.jj.pdfplus.sign.DigitalId.signer(uk.jj.pdfplus.sign.DigitalId.Loaded(pair.private, listOf(certificate)))
        try {
            read(original) { pdf ->
                val index = Editor.addSignatureField(pdf, 0, RectF(30f, 40f, 210f, 100f))
                val widget = checkNotNull(pdf.rawWidget(0, index))
                assertTrue(widget.sign(signer, 31, null, "Fixture", "Device test"))
                pdf.save()
            }
        } finally { signer.destroy() }
        read(original) { pdf ->
            val widget = checkNotNull(pdf.rawWidget(0, 0))
            assertTrue(widget.isSigned)
            val report = uk.jj.pdfplus.sign.SignatureCheck.report(widget)
            assertTrue(report, report.contains("Signed content matches its signature"))
            assertTrue(report, report.contains("could not be established"))
        }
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
