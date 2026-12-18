package uk.jj.pdfplus.pdf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.artifex.mupdf.fitz.PDFDocument
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Compares pages at the same position, including rendered text, drawings and scans. */
object RevisionDiff {
    fun compare(before: String, after: String, out: File, beforePassword: String? = null, afterPassword: String? = null, progress: (Int, Int) -> Unit): Int {
        val a = PdfDoc.open(before, beforePassword, trackRevision = false)
        try {
            val b = PdfDoc.open(after, afterPassword, trackRevision = false)
            try { return compareOpened(a, b, out, progress) } finally { b.close() }
        } finally { a.close() }
    }

    private fun compareOpened(a: PdfDoc, b: PdfDoc, out: File, progress: (Int, Int) -> Unit): Int {
        require(a.copyAllowed && b.copyAllowed) { "This PDF restricts copying pages into a report" }
        val report = PDFDocument()
        val tmp = File.createTempFile("compare-", ".part", out.parentFile)
        var changed = 0
        try {
            val total = max(a.pageCount, b.pageCount)
            for (i in 0 until total) {
                val old = size(a, i)
                val new = size(b, i)
                val width = max(old.first, new.first)
                val height = max(old.second, new.second)
                val scale = 1440f / max(width, height)
                val w = max(1, (width * scale).roundToInt())
                val h = max(1, (height * scale).roundToInt())
                val first = if (i < a.pageCount) a.render(i, scale, 0, 0, w, h, false) else null
                try {
                    val second = if (i < b.pageCount) b.render(i, scale, 0, 0, w, h, false) else null
                    try {
                        val preview = Bitmap.createBitmap(w, h + 76, Bitmap.Config.ARGB_8888)
                        try {
                            val canvas = Canvas(preview)
                            canvas.drawColor(Color.WHITE)
                            val left = IntArray(w)
                            val right = IntArray(w)
                            var different = old != new
                            for (y in 0 until h) {
                                if (first == null) left.fill(Color.WHITE) else first.getPixels(left, 0, w, 0, y, w, 1)
                                if (second == null) right.fill(Color.WHITE) else second.getPixels(right, 0, w, 0, y, w, 1)
                                for (x in 0 until w) {
                                    val l = left[x]; val r = right[x]
                                    val delta = max(abs(Color.red(l) - Color.red(r)), max(abs(Color.green(l) - Color.green(r)), abs(Color.blue(l) - Color.blue(r))))
                                    if (delta > 16) {
                                        different = true
                                        val newDarker = Color.red(r) + Color.green(r) + Color.blue(r) <= Color.red(l) + Color.green(l) + Color.blue(l)
                                        right[x] = if (newDarker) 0xff1455b8.toInt() else 0xffbf2166.toInt()
                                    } else {
                                        val gray = 160 + (Color.red(r) + Color.green(r) + Color.blue(r)) * 95 / 765
                                        right[x] = Color.rgb(gray, gray, gray)
                                    }
                                }
                                preview.setPixels(right, 0, w, 0, y + 76, w, 1)
                            }
                            if (different) {
                                val label = when { first == null -> "Added"; second == null -> "Removed"; else -> "Changed" }
                                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 22f }
                                canvas.drawText("Page ${i + 1}  ·  $label", 8f, 28f, paint)
                                paint.textSize = 16f
                                canvas.drawText("Blue: darker in revision    Pink: lighter in revision", 8f, 56f, paint)
                                val bytes = ByteArrayOutputStream()
                                check(preview.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                                PdfTools.addImagePage(report, bytes.toByteArray(), w, h + 76, false)
                                changed++
                            }
                        } finally { preview.recycle() }
                    } finally { second?.recycle() }
                } finally { first?.recycle() }
                progress(i + 1, total)
            }
            if (changed > 0) {
                PdfIntegrity.save(report, tmp.path, "garbage=2,compress")
                Files.move(tmp.toPath(), out.toPath())
            }
            return changed
        } finally { report.destroy(); tmp.delete() }
    }

    private fun size(doc: PdfDoc, page: Int): Pair<Float, Float> {
        if (page >= doc.pageCount) return 0f to 0f
        doc.measureMore(page, 1)
        return doc.sizes[page][0] to doc.sizes[page][1]
    }
}
