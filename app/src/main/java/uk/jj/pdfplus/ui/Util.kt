package uk.jj.pdfplus.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.pdfplus.App
import uk.jj.pdfplus.data.Library
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

fun Context.toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

fun Context.copyText(text: String) {
    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("PDF+", text))
}

fun Context.fileUri(f: File): Uri = FileProvider.getUriForFile(this, "$packageName.files", f)

fun Context.shareFiles(files: List<File>, mime: String = "application/pdf") {
    if (files.isEmpty()) return
    val uris = ArrayList(files.map { fileUri(it) })
    val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]) else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    i.type = mime
    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    startActivity(Intent.createChooser(i, "Share"))
}

fun Context.shareText(text: String, subject: String) {
    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, subject), "Share"))
}

fun Context.openWith(f: File, mime: String) {
    runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(fileUri(f), mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
        .onFailure { toast("Saved to ${f.parentFile?.name}/${f.name}. No app on this phone opens that type.") }
}

fun Context.openUrl(url: String) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }

fun Context.printPdf(f: File, password: String?, count: Int) {
    val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
    pm.print(f.name, object : PrintDocumentAdapter() {
        private var layout: PrintAttributes? = null
        override fun onLayout(old: PrintAttributes?, new: PrintAttributes?, signal: CancellationSignal?, cb: LayoutResultCallback, extras: Bundle?) {
            if (signal?.isCanceled == true) { cb.onLayoutCancelled(); return }
            layout = new
            cb.onLayoutFinished(PrintDocumentInfo.Builder(f.name).setPageCount(count).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build(), old != new)
        }
        override fun onWrite(pages: Array<out PageRange>?, dest: ParcelFileDescriptor, signal: CancellationSignal?, cb: WriteResultCallback) {
            val attrs = layout ?: return cb.onWriteFailed("Choose paper and printer settings first")
            val selected = (0 until count).filter { i -> pages == null || pages.any { i in it.start..it.end } }
            if (selected.isEmpty()) return cb.onWriteFailed("Choose at least one page")
            App.instance.scope.launch {
                val result = runCatching {
                    withContext(uk.jj.pdfplus.MuBg) {
                        val source = uk.jj.pdfplus.pdf.PdfDoc.open(f.path, password)
                        try {
                            check(source.printAllowed && source.pageCount == count) { "The document changed. Start printing again." }
                            val output = android.print.pdf.PrintedPdfDocument(this@printPdf, attrs)
                            try {
                                for (index in selected) {
                                    signal?.throwIfCanceled()
                                    source.measureMore(index, 1)
                                    val size = source.sizes[index]
                                    val page = output.startPage(index)
                                    try {
                                        val box = android.graphics.RectF(0f, 0f, output.pageContentRect.width().toFloat(), output.pageContentRect.height().toFloat())
                                        val fit = minOf(box.width() / size[0], box.height() / size[1])
                                        val width = size[0] * fit
                                        val height = size[1] * fit
                                        val preferredDpi = attrs.resolution?.horizontalDpi ?: 300
                                        val dpi = preferredDpi.coerceIn(72, if (source.highQualityPrintAllowed) 300 else 150)
                                        val scale = minOf(fit * dpi / 72f, 3200f / maxOf(size[0], size[1]))
                                        val image = source.render(index, scale, 0, 0, maxOf(1, (size[0] * scale).toInt()), maxOf(1, (size[1] * scale).toInt()), false)
                                        try {
                                            val left = (box.width() - width) / 2f
                                            val top = (box.height() - height) / 2f
                                            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
                                            if (attrs.colorMode == PrintAttributes.COLOR_MODE_MONOCHROME) paint.colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply { setSaturation(0f) })
                                            page.canvas.drawBitmap(image, null, android.graphics.RectF(left, top, left + width, top + height), paint)
                                        } finally { image.recycle() }
                                    } finally { output.finishPage(page) }
                                }
                                signal?.throwIfCanceled()
                                FileOutputStream(dest.fileDescriptor).use { output.writeTo(it) }
                            } finally { output.close() }
                        } finally { source.close() }
                    }
                }
                if (signal?.isCanceled == true) cb.onWriteCancelled()
                else if (result.isFailure) cb.onWriteFailed(result.exceptionOrNull()?.message ?: "Print failed")
                else cb.onWriteFinished(selected.map { PageRange(it, it) }.toTypedArray())
            }
        }
    }, null)
}

fun Context.displayName(uri: Uri): String {
    var name = ""
    runCatching { contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: "" } }
    if (name.isBlank()) name = uri.lastPathSegment?.substringAfterLast('/') ?: "document"
    return name
}

/** Copies a document handed over by another app into [dir] so it can be opened and edited. */
fun Context.importUri(uri: Uri, dir: File, fallbackExt: String = ""): File? = runCatching {
    if (uri.scheme == "file") return@runCatching File(uri.path!!)
    var name = displayName(uri).replace('/', '-')
    if (fallbackExt.isNotEmpty() && !name.contains('.')) name += ".$fallbackExt"
    dir.mkdirs()
    val out = Library.uniqueFile(dir, name)
    try {
        contentResolver.openInputStream(uri)!!.use { i -> FileOutputStream(out).use { o -> i.copyTo(o); o.fd.sync() } }
        check(out.length() > 0L)
        out
    } catch (e: Exception) { out.delete(); throw e }
}.getOrNull()

fun Context.readBytes(uri: Uri, limit: Int = 16 * 1024 * 1024): ByteArray? = runCatching {
    contentResolver.openInputStream(uri)!!.use { input ->
        val bytes = java.io.ByteArrayOutputStream()
        val block = ByteArray(16384)
        while (true) {
            val n = input.read(block)
            if (n < 0) break
            require(bytes.size() + n <= limit)
            bytes.write(block, 0, n)
        }
        bytes.toByteArray()
    }
}.getOrNull()

suspend fun Context.stampImage(uri: Uri): Pair<ByteArray, Float>? = withContext(kotlinx.coroutines.Dispatchers.IO) {
    val folder = java.nio.file.Files.createTempDirectory(cacheDir.toPath(), "stamp-").toFile()
    try {
        val src = importUri(uri, folder) ?: return@withContext null
        val bitmap = uk.jj.pdfplus.pdf.PdfTools.loadUpright(src.path, 2000) ?: return@withContext null
        try {
            val bytes = java.io.ByteArrayOutputStream()
            check(bitmap.compress(if (bitmap.hasAlpha()) android.graphics.Bitmap.CompressFormat.PNG else android.graphics.Bitmap.CompressFormat.JPEG, 90, bytes))
            bytes.toByteArray() to bitmap.width.toFloat() / bitmap.height
        } finally { bitmap.recycle() }
    } finally { folder.deleteRecursively() }
}

fun signatureDir(): File = File(App.instance.filesDir, "signatures").apply { mkdirs() }
