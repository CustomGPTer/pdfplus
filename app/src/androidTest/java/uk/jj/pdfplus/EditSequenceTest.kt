package uk.jj.pdfplus

import android.graphics.RectF
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uk.jj.pdfplus.pdf.Editor
import uk.jj.pdfplus.pdf.PdfDoc
import java.io.File

/**
 * Edits a page's text and adds form fields, lets Java's garbage collector run (as it does at any
 * moment on a phone), then checks every page still draws and the document saves.
 */
@RunWith(AndroidJUnit4::class)
class EditSequenceTest {
    private fun log(s: String) = Log.i("EditSeq", s)
    private fun copy(name: String): File = File(App.instance.cacheDir, name).also { f ->
        InstrumentationRegistry.getInstrumentation().context.assets.open("sample.pdf").use { i -> f.outputStream().use { i.copyTo(it) } }
    }
    private fun contents(d: PdfDoc, page: Int): String = runCatching {
        val c = d.pdfPage(page)!!.`object`.get("Contents")
        if (c.isArray) (0 until c.size()).joinToString(",", "[", "]") { k -> val it = c.get(k); if (it.isStream) "s" else "BROKEN" } else if (c.isStream) "s" else "BROKEN"
    }.getOrElse { "error ${it.message}" }
    private fun gc() = repeat(4) { System.gc(); System.runFinalization(); Thread.sleep(150) }

    @Test fun editFieldsCollectSave() {
        val f = copy("seq.pdf")
        val d = PdfDoc.open(f.path)
        try {
            val b = d.text(0).blocks.first { bl -> bl.lines?.any { l -> buildString { l.chars.forEach { appendCodePoint(it.c) } }.contains("line 5") } == true }
            val line = Editor.lineAt(d, 0, (b.bbox.x0 + b.bbox.x1) / 2, (b.bbox.y0 + b.bbox.y1) / 2)!!
            assertTrue(Editor.replaceLine(d, line, "Edited line five", "sans")); d.invalidate()
            gc()
            assertTrue(Editor.addTextField(d, 0, RectF(100f, 600f, 300f, 620f), false)); d.invalidate()
            assertTrue(Editor.addCheckbox(d, 0, RectF(320f, 600f, 340f, 620f))); d.invalidate()
            gc()
            log("contents ${contents(d, 0)}")
            assertTrue("page content broken: ${contents(d, 0)}", !contents(d, 0).contains("BROKEN"))
            d.thumbnail(0, 120).recycle()
            d.save()
            log("saved ok")
        } finally { d.close() }
    }
}
