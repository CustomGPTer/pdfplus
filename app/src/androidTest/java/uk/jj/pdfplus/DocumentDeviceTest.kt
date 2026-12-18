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

    /** Moves the last cross-reference offset so MuPDF must repair the file when it first reads that object. */
    private fun damageCrossReference(file: File) {
        val bytes = file.readBytes()
        val text = String(bytes, Charsets.ISO_8859_1)
        val table = text.lastIndexOf("\nxref")
        assertTrue("expected a classic cross-reference table", table > 0)
        val entry = Regex("(\\d{10}) 00000 n").findAll(text, table).last()
        val moved = String.format(java.util.Locale.ROOT, "%010d", entry.groupValues[1].toLong() + 7)
        moved.toByteArray(Charsets.ISO_8859_1).copyInto(bytes, entry.range.first)
        file.writeBytes(bytes)
    }

    @Test fun damagedFileKeepsEveryEditAndBrokenOutputIsRejected() {
        val original = blank(6)
        damageCrossReference(original)
        assertTrue(runCatching { PdfIntegrity.verify(original) }.exceptionOrNull() is PdfIntegrity.Damaged)
        val stamped = File(work, "stamped.pdf")
        PdfTools.watermark(original.path, stamped.path, "DRAFT", 60f, 0.3f, 45f, android.graphics.Color.GRAY)
        PdfIntegrity.verify(stamped, expectedPages = 6)
        read(stamped) { pdf -> for (i in 0 until pdf.pageCount) assertTrue("page ${i + 1}", pdf.pageText(i).contains("DRAFT")) }
        val numbered = File(work, "numbered.pdf")
        PdfTools.pageNumbers(stamped.path, numbered.path, 0, 1, "Page {n}", 10f, false)
        read(numbered) { pdf -> for (i in 0 until pdf.pageCount) assertTrue(pdf.pageText(i).contains("DRAFT") && pdf.pageText(i).contains("Page ${i + 1}")) }
    }

    @Test fun externalRevisionCannotBeReplacedByStaleEdits() {
        val original = blank(1)
        val updated = File(work, "external.pdf")
        val separate = File(work, "my-edits.pdf")
        PdfTools.headerFooter(original.path, updated.path, "External revision", "", 14f)
        read(original) { pdf ->
            pdf.addNote(0, 35f, 35f, "My note", android.graphics.Color.BLUE)
            Files.move(updated.toPath(), original.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            assertTrue(runCatching { pdf.save() }.exceptionOrNull() is SourceChanged)
            assertTrue(pdf.hasChanges)
            pdf.saveAs(separate.path)
        }
        read(original) { assertTrue(it.pageText(0).contains("External revision")) }
        read(separate) { assertTrue(it.annots(0).any { note -> note.contents == "My note" }) }
    }

    @Test fun passwordIsUsedByToolsAndPermissionsStillApply() {
        val original = blank(2)
        val protected = File(work, "protected.pdf")
        val password = "Readable-42"
        PdfTools.protect(original.path, protected.path, password, "Owner Key 78", true, false, false, false)
        assertTrue(runCatching { PdfTools.split(protected.path, 1, work, "wrong", "invalid") }.exceptionOrNull() is NeedsPassword)
        assertTrue(runCatching { PdfTools.toText(protected.path, File(work, "no-copy.txt").path, password) }.isFailure)
        val parts = PdfTools.split(protected.path, 1, work, "owner-parts", "Owner Key 78")
        assertEquals(2, parts.size)
        val merged = File(work, "owner-merge.pdf")
        PdfTools.merge(listOf(protected.path, parts.first().path), merged.path, passwords = mapOf(protected.path to "Owner Key 78"))
        read(merged) { assertEquals(3, it.pageCount) }
    }

    @Test fun readingStateMergesIndependentChangesAndBookmarkRemoval() {
        val file = blank()
        val db = App.db
        try {
            db.ensure(file.path, file.name, file.length(), file.lastModified())
            db.setOpened(file.path, 5)
            db.setFavourite(file.path, true)
            db.addBookmark(file.path, 0, "Sheet one")
            val snapshot = checkNotNull(db.mergeReading(file.path, null))
            db.deleteBookmarkAt(file.path, 0)
            val remote = org.json.JSONObject().put("opened", 5).put("page", 1).put("zoom", 2.5)
                .put("positionAt", System.currentTimeMillis() + 1000)
                .put("marks", snapshot.getJSONArray("marks"))
            val merged = checkNotNull(db.mergeReading(file.path, remote))
            assertTrue(merged.getBoolean("fav"))
            assertEquals(1, merged.getInt("page"))
            assertEquals(2.5, merged.getDouble("zoom"), 0.001)
            assertTrue(db.bookmarks(file.path).isEmpty())
            assertTrue(merged.getJSONArray("markEvents").getJSONObject(0).getBoolean("deleted"))
        } finally { db.remove(file.path) }
    }

    @Test fun calibrationFollowsPageReorderAndSurvivesSave() {
        val original = blank(2)
        val prefs = "page-scales:${original.path}"
        try {
            read(original) { pdf ->
                val calibration = uk.jj.pdfplus.reader.PageCalibration(original.path)
                calibration.open(pdf.pageReferences().orEmpty(), pdf.revisionId)
                calibration.set(0, "1.25|m")
                calibration.set(1, "2.5|ft")
                PageOps.arrange(pdf, listOf(1, 0))
                val beforeSave = pdf.pageReferences().orEmpty()
                calibration.reorder(beforeSave)
                assertEquals("2.5|ft", calibration.get(0))
                assertEquals("1.25|m", calibration.get(1))
                pdf.save()
                calibration.saved(beforeSave, pdf.pageReferences().orEmpty(), pdf.revisionId)
            }
            read(original) { pdf ->
                val calibration = uk.jj.pdfplus.reader.PageCalibration(original.path)
                calibration.open(pdf.pageReferences().orEmpty(), pdf.revisionId)
                assertEquals("2.5|ft", calibration.get(0))
                assertEquals("1.25|m", calibration.get(1))
            }
        } finally { App.prefs.remove(prefs) }
    }

    @Test fun exifOrientationTransformsAllFourCorners() {
        val reference = listOf(android.graphics.Color.RED, android.graphics.Color.GREEN, android.graphics.Color.BLUE, android.graphics.Color.YELLOW)
        val expected = listOf("0123", "1032", "3210", "2301", "0213", "2031", "3120", "1302")
        for ((index, order) in expected.withIndex()) {
            val input = File(work, "orientation-${index + 1}.jpg")
            val raw = android.graphics.Bitmap.createBitmap(100, 60, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(raw)
            val paint = android.graphics.Paint()
            reference.forEachIndexed { corner, colour ->
                paint.color = colour
                val left = (corner % 2) * 50f
                val top = (corner / 2) * 30f
                canvas.drawRect(left, top, left + 50f, top + 30f, paint)
            }
            input.outputStream().use { raw.compress(android.graphics.Bitmap.CompressFormat.JPEG, 100, it) }
            raw.recycle()
            android.media.ExifInterface(input.path).apply {
                setAttribute(android.media.ExifInterface.TAG_ORIENTATION, (index + 1).toString()); saveAttributes()
            }
            val output = checkNotNull(PdfTools.loadUpright(input.path, 200))
            try {
                assertEquals(if (index >= 4) 60 else 100, output.width)
                assertEquals(if (index >= 4) 100 else 60, output.height)
                fun distance(a: Int, b: Int) = kotlin.math.abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)) +
                    kotlin.math.abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)) +
                    kotlin.math.abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b))
                val corners = listOf(5 to 5, output.width - 6 to 5, 5 to output.height - 6, output.width - 6 to output.height - 6)
                assertEquals("EXIF ${index + 1}", order, corners.joinToString("") { (x, y) ->
                    reference.indices.minBy { distance(output.getPixel(x, y), reference[it]) }.toString()
                })
            } finally { output.recycle() }
        }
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
        val mixed = File(work, "mixed.pdf")
        PdfTools.headerFooter(original.path, mixed.path, "EXISTING HEADER", "", 16f)
        val count = kotlinx.coroutines.runBlocking { uk.jj.pdfplus.extras.Ocr.makeSearchable(mixed.path, searchable.path, { _, _ -> }, range = "2") }
        assertEquals(1, count)
        read(searchable) { pdf ->
            assertFalse(pdf.pageText(0).contains("SITE", ignoreCase = true))
            assertTrue(pdf.pageText(1).contains("SITE", ignoreCase = true))
            assertEquals(1, Regex("EXISTING", RegexOption.IGNORE_CASE).findAll(pdf.pageText(1)).count())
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
        val copy = File(work, "signed-copy.pdf")
        read(original) { it.saveAs(copy.path) }
        assertArrayEquals(original.readBytes(), copy.readBytes())
        read(copy) { pdf ->
            val widget = checkNotNull(pdf.rawWidget(0, 0))
            assertTrue(widget.isSigned)
            val report = uk.jj.pdfplus.sign.SignatureCheck.report(widget)
            assertTrue(report, report.contains("Signed content matches its signature"))
            assertTrue(report, report.contains("could not be established"))
        }
    }

    @Test fun closingAnOpeningTabDoesNotPublishItsDocument() {
        val original = blank()
        val monitor = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        var closing: uk.jj.pdfplus.reader.Session? = null
        monitor.runOnMainSync {
            Reader.open(original.path)
            closing = checkNotNull(Reader.current)
            Reader.closeTab(checkNotNull(closing), discard = true)
        }
        repeat(100) {
            var closed = false
            monitor.runOnMainSync { closed = Reader.sessions.none { it === closing } && closing?.doc == null }
            if (closed) {
                kotlinx.coroutines.runBlocking { kotlinx.coroutines.withContext(Mu) { } }
                monitor.waitForIdleSync()
                assertNull(closing?.doc)
                assertFalse(Reader.hasOpenFile(original))
                return
            }
            Thread.sleep(50)
        }
        fail("Closing tab was not removed")
    }

    @Test fun leavingSyncPersistsAnOptOutOnlyAfterSuccessfulMove() {
        val original = blank()
        val db = App.db
        val drive = uk.jj.pdfplus.extras.Drive
        val file = File(drive.syncedDir(), work.name + ".pdf")
        val key = "syncExcluded:${file.name}"
        original.copyTo(file)
        db.ensure(file.path, file.name, file.length(), file.lastModified())
        val record = checkNotNull(db.file(file.path))
        try {
            kotlinx.coroutines.runBlocking {
                assertFalse(drive.leaveSynced(file) { false })
                assertFalse(App.prefs.bool(key))
                assertTrue(drive.leaveSynced(file) { uk.jj.pdfplus.data.Library.setPrivate(record, true) })
            }
            assertTrue(App.prefs.bool(key))
            assertFalse(file.exists())
            assertTrue(File(App.privateDir(), file.name).isFile)
        } finally {
            file.delete()
            val private = File(App.privateDir(), file.name)
            private.delete()
            db.remove(file.path)
            db.remove(private.path)
            App.prefs.remove(key)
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
