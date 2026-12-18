package uk.jj.pdfplus.reader

import android.graphics.Color
import android.graphics.RectF
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.artifex.mupdf.fitz.PDFAnnotation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.pdfplus.App
import uk.jj.pdfplus.Mu
import uk.jj.pdfplus.data.Library
import uk.jj.pdfplus.pdf.AnnotInfo
import uk.jj.pdfplus.pdf.Editor
import uk.jj.pdfplus.pdf.EditRecovery
import uk.jj.pdfplus.pdf.ImageHit
import uk.jj.pdfplus.pdf.LinkInfo
import uk.jj.pdfplus.pdf.NeedsPassword
import uk.jj.pdfplus.pdf.SourceChanged
import uk.jj.pdfplus.pdf.PdfDoc
import uk.jj.pdfplus.pdf.TextLineInfo
import uk.jj.pdfplus.pdf.WidgetInfo
import uk.jj.pdfplus.ui.printPdf
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

enum class RTool(val label: String, val view: ViewTool) {
    NONE("", ViewTool.NONE),
    HIGHLIGHT("Highlight", ViewTool.MARKUP), UNDERLINE("Underline", ViewTool.MARKUP), STRIKE("Strikeout", ViewTool.MARKUP), SQUIGGLE("Squiggle", ViewTool.MARKUP),
    PEN("Pen", ViewTool.INK), MARKER("Marker", ViewTool.INK), ERASER("Eraser", ViewTool.ERASER),
    TEXT("Text box", ViewTool.DRAG_RECT), CALLOUT("Callout", ViewTool.DRAG_LINE), NOTE("Note", ViewTool.TAP),
    RECT("Rectangle", ViewTool.DRAG_RECT), ELLIPSE("Ellipse", ViewTool.DRAG_RECT), CLOUD("Cloud", ViewTool.DRAG_RECT),
    LINE("Line", ViewTool.DRAG_LINE), ARROW("Arrow", ViewTool.DRAG_LINE),
    STAMP("Stamp", ViewTool.TAP), IMAGE("Picture", ViewTool.TAP), SIGN("Signature", ViewTool.TAP), TICK("Tick", ViewTool.TAP), CROSS("Cross", ViewTool.TAP), DATE("Date", ViewTool.TAP),
    REDACT("Redact", ViewTool.DRAG_RECT), REDACT_TEXT("Redact text", ViewTool.MARKUP),
    MEASURE("Length", ViewTool.DRAG_LINE), MEASURE_PATH("Path", ViewTool.POINTS), MEASURE_AREA("Area", ViewTool.POINTS), CALIBRATE("Set scale", ViewTool.DRAG_LINE),
    FIELD_TEXT("Text field", ViewTool.DRAG_RECT), FIELD_CHECK("Tick box", ViewTool.DRAG_RECT), FIELD_SIGN("Signature box", ViewTool.DRAG_RECT), CERT_SIGN("Digital signature", ViewTool.DRAG_RECT),
    EDIT_TEXT("Edit text", ViewTool.TAP), EDIT_IMAGE("Edit picture", ViewTool.TAP),
}

sealed class RDialog {
    class Password(val wrong: Boolean) : RDialog()
    class TextBox(val page: Int, val rect: RectF, val calloutTo: FloatArray?) : RDialog()
    class Note(val page: Int, val x: Float, val y: Float) : RDialog()
    class EditAnnot(val a: AnnotInfo) : RDialog()
    class FieldText(val w: WidgetInfo) : RDialog()
    class FieldChoice(val w: WidgetInfo) : RDialog()
    class SignatureField(val w: WidgetInfo) : RDialog()
    class Calibrate(val page: Int, val points: Float) : RDialog()
    class EditLine(val line: TextLineInfo) : RDialog()
    class Picture(val hit: ImageHit) : RDialog()
    class StampPick(val page: Int, val x: Float, val y: Float) : RDialog()
    class CertSign(val page: Int, val rect: RectF, val existing: Int = -1) : RDialog()
    class Message(val title: String, val text: String) : RDialog()
    object UnsavedClose : RDialog()
    object Recover : RDialog()
}

class Selection(val page: Int, val quads: List<FloatArray>, val a: FloatArray, val b: FloatArray)

/** One open document (a tab). Holds the engine handle, the page view and everything the toolbars change. */
class Session(val path: String, private val scope: CoroutineScope) : PdfViewListener {
    var startEditing = false
    val name: String get() = File(path).name
    val isPrivate: Boolean get() = runCatching { File(path).canonicalPath.startsWith(App.privateDir().canonicalPath + File.separator) }.getOrDefault(true)
    var doc by mutableStateOf<PdfDoc?>(null)
    var loading by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    var view: PdfView? = null
    var page by mutableIntStateOf(0)
    var pageCount by mutableIntStateOf(0)
    var tool by mutableStateOf(RTool.NONE)
    var barsVisible by mutableStateOf(true)
    var dialog by mutableStateOf<RDialog?>(null)
    var selection by mutableStateOf<Selection?>(null)
    var selectedAnnot by mutableStateOf<AnnotInfo?>(null)
    var changeTick by mutableIntStateOf(0)
    var canUndo by mutableStateOf(false)
    var canRedo by mutableStateOf(false)
    var unsaved by mutableStateOf(false)
    var pointCount by mutableIntStateOf(0)
    var toast by mutableStateOf<String?>(null)
    var viewMode by mutableIntStateOf(App.prefs.viewMode)
    var colourMode by mutableStateOf(App.prefs.colourMode)

    // tool settings
    var markupColor by mutableIntStateOf(0xFFFFD400.toInt())
    var inkColor by mutableIntStateOf(0xFFE11D48.toInt())
    var shapeColor by mutableIntStateOf(0xFFE11D48.toInt())
    var textColor by mutableIntStateOf(0xFF111827.toInt())
    var inkWidth by mutableFloatStateOf(2f)
    var textSize by mutableFloatStateOf(12f)
    var pendingImage: ByteArray? = null
    var pendingImageAspect = 1f
    var pendingLabel = ""

    // measuring
    private val calibration = PageCalibration(path)
    private var calibrationVersion by mutableIntStateOf(0)
    private fun pageScale(p: Int): Pair<Float, String> {
        calibrationVersion
        val setting = calibration.get(p).orEmpty()
        return (setting.substringBefore('|').toFloatOrNull() ?: (25.4f / 72f)) to setting.substringAfter('|', "mm")
    }
    private fun canMeasure(p: Int): Boolean {
        if (calibration.get(p) != PageCalibration.RECALIBRATE) return true
        toast = "Set the scale again before measuring this sheet."
        return false
    }
    val unitsPerPoint get() = pageScale(page).first
    val unit get() = pageScale(page).second

    // search
    var searchQuery by mutableStateOf("")
    var caseSensitive by mutableStateOf(false)
    var wholeWord by mutableStateOf(false)
    var searchHits by mutableStateOf<List<Pair<Int, Int>>>(emptyList())
    var searchIndex by mutableIntStateOf(-1)
    var searching by mutableStateOf(false)
    private var searchJob: Job? = null
    private var password: String? = null
    private var startPage = 0
    private var savedViewport: FloatArray? = null
    private var recordedPosition: Pair<Int, Float>? = null
    private var recoveryFile: File? = null
    private var recoveryJob: Job? = null

    private var openRequest = 0
    private var closed = false
    internal val authorisedPassword get() = password

    fun open(pw: String? = null, atPage: Int = -1) {
        if (closed || doc != null) return
        val request = ++openRequest
        loading = true
        error = null
        scope.launch {
            var acquired: PdfDoc? = null
            try {
                val file = withContext(Dispatchers.IO) {
                    val f = File(path)
                    App.db.ensure(path, f.name, f.length(), f.lastModified())
                    App.db.file(path)
                }
                if (closed || request != openRequest) return@launch
                // Keep ownership across dispatcher changes, including cancellation on return.
                val opened = withContext(Mu + NonCancellable) {
                    val d = PdfDoc.open(path, pw)
                    acquired = d
                    Triple(d, d.pdf?.wasRepaired() == true, d.pageReferences().orEmpty())
                }
                if (closed || request != openRequest) return@launch
                val (d, repaired, refs) = opened
                withContext(Dispatchers.IO) {
                    App.db.markOpened(path)
                    if (file?.pages != d.pageCount) App.db.setPages(path, d.pageCount)
                }
                if (closed || request != openRequest) return@launch
                password = pw
                pageCount = d.pageCount
                startPage = (if (atPage >= 0) atPage else file?.lastPage ?: 0).coerceIn(0, maxOf(0, d.pageCount - 1))
                page = startPage
                recordedPosition = (file?.lastPage ?: 0) to (file?.zoom ?: 1f)
                savedViewport = if (atPage < 0) App.prefs.str("viewport:$path").split('|').mapNotNull(String::toFloatOrNull).toFloatArray().takeIf { it.size == 4 && it[0].toInt() == startPage } else null
                if (file != null) {
                    if (file.viewMode >= 0) viewMode = file.viewMode
                    if (file.colourMode.isNotEmpty()) colourMode = file.colourMode
                    if (atPage < 0 && savedViewport == null && file.zoom > 1f) {
                        savedViewport = floatArrayOf(startPage.toFloat(), file.zoom, 0.5f, 0.1f)
                    }
                }
                calibration.open(refs, d.revisionId)
                calibrationVersion++
                recoveryFile = EditRecovery.fileFor(path)
                dialog = when {
                    recoveryFile?.isFile == true -> RDialog.Recover
                    repaired -> RDialog.Message("Recovered PDF", "PDF+ rebuilt the damaged file index. Use Save a copy to keep a repaired document.")
                    else -> null
                }
                doc = d
                acquired = null
                loading = false
                Library.changed()
                view?.let { attach(it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (closed || request != openRequest) return@launch
                loading = false
                if (e is NeedsPassword) dialog = RDialog.Password(pw != null)
                else error = when {
                    e is SourceChanged -> "This PDF changed while opening. Open it again to see the current version."
                    !File(path).exists() -> "This file has moved or is no longer available."
                    !File(path).canRead() -> "Access has changed. Open the PDF again from Files."
                    File(path).length() == 0L -> "The file is empty. Download or export the PDF again."
                    else -> "The PDF could not be opened or repaired. Try another copy of the original."
                }
            } finally {
                acquired?.let { d -> withContext(Mu + NonCancellable) { d.close() } }
            }
        }
    }

    fun attach(v: PdfView) {
        view = v
        v.listener = this
        v.stylusOnly = App.prefs.stylusOnlyInk
        val d = doc ?: return
        v.mode = viewMode
        applyColours()
        if (v.doc !== d) { v.setDocument(d, page); savedViewport?.takeIf { it[0].toInt() == page }?.let { v.restoreViewport(it) } }
        applyTool()
    }

    fun applyColours() {
        val v = view ?: return
        when (colourMode) {
            "night" -> { v.setTint(null, null); v.night = true }
            "sepia" -> { v.night = false; v.setTint(0xFFF4ECD8.toInt(), 0xFF3B2F1E.toInt()) }
            "grey" -> { v.night = false; v.setTint(0xFFDCDCDC.toInt(), 0xFF202020.toInt()) }
            "custom" -> { v.night = false; v.setTint(App.prefs.customPaper, App.prefs.customInk) }
            else -> { v.night = false; v.setTint(null, null) }
        }
    }

    fun setViewPrefs(mode: Int = viewMode, colour: String = colourMode) {
        viewMode = mode; colourMode = colour
        view?.mode = mode; applyColours()
        scope.launch(Dispatchers.IO) { App.db.saveViewPrefs(path, colour, mode) }
    }

    fun pickTool(t: RTool) {
        tool = if (tool == t) RTool.NONE else t
        applyTool()
    }

    private fun applyTool() {
        val v = view ?: return
        v.tool = tool.view
        v.previewOval = tool == RTool.ELLIPSE
        v.pointsClosed = tool == RTool.MEASURE_AREA
        v.toolColor = when (tool) { RTool.PEN, RTool.MARKER -> inkColor; RTool.REDACT -> Color.BLACK; else -> shapeColor }
        v.toolWidth = if (tool == RTool.MARKER) inkWidth * 5 else inkWidth
        v.clearSelection(); v.deselectAnnot()
    }

    fun toolSettingsChanged() = applyTool()

    // ---- running things on the document ----

    /** Runs [block] on the reader thread, then repaints [page] (or everything) and refreshes undo/save state. */
    fun edit(page: Int = -1, structure: Boolean = false, block: (PdfDoc) -> Unit) {
        val d = doc ?: return
        scope.launch {
            val result = withContext(Mu) { runCatching { block(d) } }
            if (result.isFailure) toast = "The document could not be edited. Your existing changes have been kept."
            afterChange(page, structure)
        }
    }

    suspend fun <T> read(block: (PdfDoc) -> T): T? {
        val d = doc ?: return null
        return withContext(Mu) { runCatching { block(d) }.getOrNull() }
    }

    suspend fun afterChange(page: Int = -1, structure: Boolean = false) {
        val d = doc ?: return
        val st = withContext(Mu) { Triple(d.canUndo, d.canRedo, d.hasChanges) }
        canUndo = st.first; canRedo = st.second; unsaved = st.third
        if (structure) {
            val refs = withContext(Mu) { d.structureChanged(); d.pageReferences().orEmpty() }
            calibration.reorder(refs)
            calibrationVersion++
            pageCount = d.pageCount
        }
        view?.refresh(page, structure)
        changeTick++
        recoveryJob?.cancel()
        val journal = recoveryFile
        if (unsaved && journal != null) recoveryJob = scope.launch {
            kotlinx.coroutines.delay(1500)
            val recorded = withContext(Mu) { runCatching { if (doc === d && d.hasChanges) EditRecovery.record(d, journal) }.isSuccess }
            if (!recorded) toast = "Could not save a recovery draft. Save your work manually."
        } else if (!unsaved) journal?.delete()
    }

    fun recoverEdits() {
        val journal = recoveryFile ?: return
        val d = doc ?: return
        scope.launch {
            val recovered = withContext(Mu) { runCatching { d.recoverEdits(journal) }.isSuccess }
            if (recovered) {
                calibration.recover(withContext(Mu) { d.pageReferences().orEmpty() })
                dialog = null
                afterChange(structure = true)
                toast = "Edits recovered. Review and save your PDF."
            }
            else dialog = RDialog.Message("Recovery unavailable", "This draft does not match the current document revision.")
        }
    }

    fun discardRecovery() { recoveryJob?.cancel(); recoveryFile?.delete() }

    fun undo() = edit(structure = true) { it.undo() }
    fun redo() = edit(structure = true) { it.redo() }

    fun save(failed: () -> Unit = {}, then: () -> Unit = {}) {
        val d = doc ?: return failed()
        view?.commitInk()
        scope.launch {
            val result = withContext(Mu) {
                runCatching {
                    if (!d.hasChanges) null else {
                        val before = d.pageReferences().orEmpty()
                        d.save()
                        Triple(before, d.pageReferences().orEmpty(), d.revisionId)
                    }
                }
            }
            val ok = result.isSuccess
            if (ok) {
                unsaved = false
                result.getOrThrow()?.let { (before, after, revision) ->
                    calibration.saved(before, after, revision)
                    calibrationVersion++
                    discardRecovery()
                    recoveryFile = EditRecovery.fileFor(path)
                    withContext(Dispatchers.IO) { val f = File(path); App.db.refreshAfterSave(path, f.length(), f.lastModified(), d.pageCount) }
                    Library.changed(); Library.startIndexing()
                }
                pageCount = d.pageCount
                then()
            } else {
                val error = result.exceptionOrNull()
                if (error is SourceChanged) dialog = RDialog.Message(
                    "PDF changed on disk", "Your edits are still open. Use Save a copy to keep them separately, or discard your edits and reopen the current PDF."
                ) else if (error is uk.jj.pdfplus.pdf.PdfIntegrity.Damaged) dialog = RDialog.Message(
                    "PDF not saved", error.message ?: "The saved file failed its check, so the original was kept."
                ) else toast = "Could not save to this location. Use Save a copy."
                failed()
            }
        }
    }

    fun saveCopy(target: File, flatten: Boolean, done: (Boolean) -> Unit) {
        val d = doc ?: return done(false)
        view?.commitInk()
        scope.launch {
            val ok = withContext(Mu) {
                runCatching {
                    if (flatten) {
                        val staged = java.nio.file.Files.createTempDirectory(target.parentFile!!.toPath(), ".flatten-").toFile()
                        try {
                            val input = File(staged, "input.pdf")
                            val output = File(staged, "output.pdf")
                            d.saveAs(input.path, rewrite = true)
                            uk.jj.pdfplus.pdf.PdfTools.flatten(input.path, output.path, password)
                            java.nio.file.Files.move(output.toPath(), target.toPath())
                        } finally { staged.deleteRecursively() }
                    }
                    else d.saveAs(target.absolutePath)
                    true
                }.getOrDefault(false)
            }
            if (ok) withContext(Dispatchers.IO) { Library.register(target) }
            done(ok)
        }
    }

    fun close(then: () -> Unit = {}) {
        closed = true
        openRequest++
        searchJob?.cancel()
        recoveryJob?.cancel()
        if (doc != null) savePosition()
        password = null
        val d = doc; doc = null; view?.setDocument(null); view = null
        if (d != null) scope.launch { withContext(Mu) { runCatching { d.close() } }; then() } else then()
    }

    fun savePosition() {
        if (doc == null) return
        val p = page; val z = view?.zoom ?: savedViewport?.getOrNull(1) ?: 1f
        view?.viewport()?.let { savedViewport = it; App.prefs.set("viewport:$path", it.joinToString("|")) }
        val previous = recordedPosition
        if (previous?.first == p && kotlin.math.abs(previous.second - z) <= 0.0001f) return
        recordedPosition = p to z
        scope.launch(Dispatchers.IO) { App.db.savePosition(path, p, z) }
    }

    fun goTo(p: Int) { view?.scrollToPage(p.coerceIn(0, maxOf(0, pageCount - 1))) }

    fun printFrom(context: android.content.Context) {
        if (doc?.printAllowed == true) context.printPdf(File(path), password, pageCount)
    }

    // ---- search ----

    fun search(q: String) {
        searchJob?.cancel()
        searchQuery = q
        val d = doc
        searchHits = emptyList(); searchIndex = -1; view?.hits = emptyMap(); view?.currentHit = null
        if (q.isEmpty() || d == null) { searching = false; return }
        searching = true
        searchJob = scope.launch {
            val all = HashMap<Int, List<List<FloatArray>>>()
            val flat = ArrayList<Pair<Int, Int>>()
            val order = (page until pageCount) + (0 until page)
            var shown = false
            for (i in order) {
                val h = withContext(Mu) { runCatching { d.search(i, q, caseSensitive, wholeWord) }.getOrDefault(emptyList()) }
                if (h.isNotEmpty()) {
                    all[i] = h
                    // Hits from pages before the start page sort in front, so keep the counter on the hit being shown.
                    val current = searchHits.getOrNull(searchIndex)
                    for (k in h.indices) flat.add(i to k)
                    flat.sortWith(compareBy({ it.first }, { it.second }))
                    searchHits = flat.toList(); view?.hits = HashMap(all)
                    if (!shown) { shown = true; searchIndex = flat.indexOf(i to 0); showHit() }
                    else if (current != null) searchIndex = flat.indexOf(current)
                }
            }
            searching = false
        }
    }

    fun stepSearch(delta: Int) {
        if (searchHits.isEmpty()) return
        searchIndex = ((searchIndex + delta) % searchHits.size + searchHits.size) % searchHits.size
        showHit()
    }

    private fun showHit() {
        val h = searchHits.getOrNull(searchIndex) ?: return
        view?.currentHit = h
        val q = view?.hits?.get(h.first)?.getOrNull(h.second)?.firstOrNull() ?: return
        view?.scrollToPage(h.first, yPoints = q[1])
    }

    // ---- measuring ----

    private fun fmt(points: Float, p: Int, area: Boolean = false): String {
        val (factor, unit) = pageScale(p)
        return if (area) String.format(Locale.UK, "%.2f %s²", points * factor * factor, unit)
        else String.format(Locale.UK, "%.3f %s", points * factor, unit)
    }
    fun setScale(upp: Float, u: String, p: Int = page) {
        require(upp.isFinite() && upp > 0)
        calibration.set(p, "$upp|$u")
        calibrationVersion++
    }

    fun finishPoints() {
        val v = view ?: return
        val (p, pts) = v.takePoints()
        if (p < 0 || pts.size < 4 || !canMeasure(p)) return
        var len = 0f
        var k = 2
        while (k + 1 < pts.size) { len += hypot(pts[k] - pts[k - 2], pts[k + 1] - pts[k - 1]); k += 2 }
        if (tool == RTool.MEASURE_AREA && pts.size >= 6) {
            var area = 0f
            val n = pts.size / 2
            for (i in 0 until n) { val j = (i + 1) % n; area += pts[i * 2] * pts[j * 2 + 1] - pts[j * 2] * pts[i * 2 + 1] }
            area = abs(area) / 2f
            len += hypot(pts[0] - pts[pts.size - 2], pts[1] - pts[pts.size - 1])
            val label = "Area ${fmt(area, p, true)}, perimeter ${fmt(len, p)}"
            edit(p) { it.addPoly(p, pts, true, shapeColor, 1.5f, label); it.addFreeText(p, labelRect(pts), label, 9f, shapeColor) }
        } else {
            val label = "Length ${fmt(len, p)}"
            edit(p) { it.addPoly(p, pts, false, shapeColor, 1.5f, label); it.addFreeText(p, labelRect(pts), label, 9f, shapeColor) }
        }
    }

    private fun labelRect(pts: FloatArray): RectF {
        val x = pts[pts.size - 2]; val y = pts[pts.size - 1]
        return RectF(x + 4f, y - 14f, x + 190f, y + 2f)
    }

    // ---- view callbacks ----

    override fun onTap() { barsVisible = !barsVisible }
    override fun onPageChanged(page: Int) { this.page = page }

    override fun onSelection(page: Int, quads: List<FloatArray>, a: FloatArray?, b: FloatArray?) {
        selection = if (page >= 0 && quads.isNotEmpty() && a != null && b != null) Selection(page, quads, a, b) else null
    }

    fun markupSelection(type: Int) {
        val s = selection ?: return
        val colour = markupColor
        view?.clearSelection()
        if (type == PDFAnnotation.TYPE_REDACT) edit(s.page) { it.addRedactMark(s.page, null, s.quads) }
        else edit(s.page) { it.addMarkup(s.page, type, s.quads, if (type == PDFAnnotation.TYPE_HIGHLIGHT) colour else shapeColor, 1f) }
    }

    suspend fun selectionText(): String {
        if (doc?.copyAllowed != true) return ""
        val s = selection ?: return ""
        return read { it.selectionText(s.page, s.a[0], s.a[1], s.b[0], s.b[1]) }.orEmpty()
    }

    override fun onMarkup(page: Int, quads: List<FloatArray>) {
        when (tool) {
            RTool.HIGHLIGHT -> edit(page) { it.addMarkup(page, PDFAnnotation.TYPE_HIGHLIGHT, quads, markupColor, 1f) }
            RTool.UNDERLINE -> edit(page) { it.addMarkup(page, PDFAnnotation.TYPE_UNDERLINE, quads, shapeColor, 1f) }
            RTool.STRIKE -> edit(page) { it.addMarkup(page, PDFAnnotation.TYPE_STRIKE_OUT, quads, shapeColor, 1f) }
            RTool.SQUIGGLE -> edit(page) { it.addMarkup(page, PDFAnnotation.TYPE_SQUIGGLY, quads, shapeColor, 1f) }
            RTool.REDACT_TEXT -> edit(page) { it.addRedactMark(page, null, quads) }
            else -> {}
        }
    }

    override fun onInk(page: Int, strokes: List<FloatArray>, pressure: Float) {
        val marker = tool == RTool.MARKER
        val w = (if (marker) inkWidth * 5 else inkWidth) * (0.6f + pressure.coerceIn(0f, 1.5f) * 0.8f).let { if (pressure >= 0.99f) 1f else it }
        val c = inkColor
        edit(page) { it.addInk(page, strokes, c, w, if (marker) 0.4f else 1f) }
    }

    override fun onErase(page: Int, x: Float, y: Float, radius: Float) {
        val d = doc ?: return
        scope.launch {
            val hit = withContext(Mu) { runCatching { d.eraseAt(page, x, y, radius) }.getOrDefault(false) }
            if (hit) afterChange(page)
        }
    }

    override fun onRect(page: Int, rect: RectF) {
        val c = shapeColor; val w = inkWidth
        when (tool) {
            RTool.RECT -> edit(page) { it.addShape(page, PDFAnnotation.TYPE_SQUARE, rect, c, Color.TRANSPARENT, w, 1f) }
            RTool.ELLIPSE -> edit(page) { it.addShape(page, PDFAnnotation.TYPE_CIRCLE, rect, c, Color.TRANSPARENT, w, 1f) }
            RTool.CLOUD -> edit(page) { it.addShape(page, PDFAnnotation.TYPE_SQUARE, rect, c, Color.TRANSPARENT, w, 1f, cloudy = true) }
            RTool.TEXT -> dialog = RDialog.TextBox(page, rect, null)
            RTool.REDACT -> edit(page) { it.addRedactMark(page, rect, null) }
            RTool.FIELD_TEXT -> edit(page) { Editor.addTextField(it, page, rect, rect.height() > 40f) }
            RTool.FIELD_CHECK -> edit(page) { val s = minOf(rect.width(), rect.height()); Editor.addCheckbox(it, page, RectF(rect.left, rect.top, rect.left + s, rect.top + s)) }
            RTool.FIELD_SIGN -> edit(page) { Editor.addSignatureField(it, page, rect) }
            RTool.CERT_SIGN -> dialog = RDialog.CertSign(page, rect)
            else -> {}
        }
    }

    override fun onLine(page: Int, ax: Float, ay: Float, bx: Float, by: Float) {
        val c = shapeColor; val w = inkWidth
        when (tool) {
            RTool.LINE -> edit(page) { it.addLine(page, ax, ay, bx, by, false, c, w) }
            RTool.ARROW -> edit(page) { it.addLine(page, ax, ay, bx, by, true, c, w) }
            RTool.MEASURE -> { if (!canMeasure(page)) return; val label = fmt(hypot(bx - ax, by - ay), page); edit(page) { it.addLine(page, ax, ay, bx, by, false, c, 1.2f, label) } }
            RTool.CALIBRATE -> dialog = RDialog.Calibrate(page, hypot(bx - ax, by - ay))
            RTool.CALLOUT -> dialog = RDialog.TextBox(page, RectF(bx, by - 18f, bx + 170f, by + 18f), floatArrayOf(ax, ay))
            else -> {}
        }
    }

    override fun onToolTap(page: Int, x: Float, y: Float) {
        when (tool) {
            RTool.NOTE -> dialog = RDialog.Note(page, x, y)
            RTool.STAMP -> dialog = RDialog.StampPick(page, x, y)
            RTool.IMAGE, RTool.SIGN -> {
                val bytes = pendingImage ?: return
                val w = if (tool == RTool.SIGN) 150f else 220f
                val h = w / pendingImageAspect
                val label = pendingLabel
                edit(page) { it.addImageStamp(page, RectF(x - w / 2, y - h / 2, x + w / 2, y + h / 2), bytes, label) }
                if (tool == RTool.IMAGE) pickTool(RTool.NONE)
            }
            RTool.TICK -> edit(page) { it.addInk(page, listOf(floatArrayOf(x - 6f, y, x - 2f, y + 5f, x + 7f, y - 7f)), textColor, 1.6f, 1f) }
            RTool.CROSS -> edit(page) { it.addInk(page, listOf(floatArrayOf(x - 6f, y - 6f, x + 6f, y + 6f), floatArrayOf(x + 6f, y - 6f, x - 6f, y + 6f)), textColor, 1.6f, 1f) }
            RTool.DATE -> { val t = java.text.SimpleDateFormat("d MMM yyyy", Locale.UK).format(java.util.Date()); edit(page) { it.addFreeText(page, RectF(x, y - 8f, x + 90f, y + 8f), t, textSize, textColor) } }
            RTool.EDIT_TEXT -> scope.launch { read { Editor.lineAt(it, page, x, y) }?.let { dialog = RDialog.EditLine(it) } ?: run { toast = "No text found there. Scanned pages need OCR first." } }
            RTool.EDIT_IMAGE -> scope.launch { read { Editor.imageAt(it, page, x, y, false) }?.let { dialog = RDialog.Picture(it) } ?: run { toast = "No picture found there." } }
            else -> {}
        }
    }

    override fun onPointsChanged(count: Int) { pointCount = count }
    override fun onAnnotSelected(a: AnnotInfo?) { selectedAnnot = a }
    override fun onAnnotMoved(a: AnnotInfo, dx: Float, dy: Float) = edit(a.page) { it.moveAnnot(a.page, a.index, dx, dy) }
    override fun onAnnotResized(a: AnnotInfo, rect: RectF) = edit(a.page) { it.resizeAnnot(a.page, a.index, rect) }

    override fun onWidget(w: WidgetInfo) {
        if ((w.kind != "signature" || !w.signed) && (w.readOnly || doc?.formAllowed != true)) { toast = "This field is read-only."; return }
        when (w.kind) {
            "text" -> dialog = RDialog.FieldText(w)
            "check", "radio" -> edit(w.page) { it.toggleWidget(w.page, w.index) }
            "choice" -> dialog = RDialog.FieldChoice(w)
            "signature" -> dialog = RDialog.SignatureField(w)
        }
    }

    var onExternalLink: (String) -> Unit = {}
    override fun onLink(l: LinkInfo) { if (l.page >= 0) goTo(l.page) else if (l.uri.isNotBlank()) onExternalLink(l.uri) }
}

/** The set of open tabs. */
object Reader {
    val sessions = mutableStateListOf<Session>()
    var current by mutableStateOf<Session?>(null)

    private val activePaths = mutableSetOf<String>()

    internal fun hasOpenFile(file: File): Boolean = synchronized(activePaths) { file.canonicalPath in activePaths }

    internal fun replaceIfClosed(file: File, replace: () -> Unit): Boolean = synchronized(activePaths) {
        if (file.canonicalPath in activePaths) false else { replace(); true }
    }

    fun open(path: String, page: Int = -1) {
        val canonical = File(path).canonicalPath
        val existing = sessions.firstOrNull { it.path == canonical }
        if (existing != null) { current = existing; if (page >= 0) existing.goTo(page); return }
        if (sessions.size >= 6) { current?.toast = "Close a document tab before opening another (maximum six)."; return }
        val s = Session(canonical, App.instance.scope)
        synchronized(activePaths) { activePaths.add(canonical) }
        sessions.add(s); current = s
        s.open(atPage = page)
    }

    fun closeTab(s: Session, discard: Boolean = false, finished: () -> Unit = {}) {
        val finish = {
            s.close {
                sessions.remove(s)
                synchronized(activePaths) { activePaths.remove(s.path) }
                if (current === s) current = sessions.lastOrNull()
                finished()
            }
        }
        s.view?.commitInk()
        App.instance.scope.launch {
            val changed = s.read { it.hasChanges } ?: false
            if (changed && !discard) {
                if (App.prefs.autoSave) s.save(then = finish)
                else { current = s; s.dialog = RDialog.UnsavedClose }
            } else { if (discard) s.discardRecovery(); finish() }
        }
    }

    fun saveAndClose(tabs: List<Session>) {
        fun next(index: Int) {
            val tab = tabs.getOrNull(index) ?: return
            if (tab !in sessions) return next(index + 1)
            if (tab.loading) { current = tab; tab.toast = "Wait for this document to finish opening."; return }
            val close = { closeTab(tab, finished = { next(index + 1) }) }
            if (tab.doc == null) close() else tab.save(failed = { current = tab }, then = close)
        }
        next(0)
    }

    /** Save open edits and close the native handle before a file is renamed, moved or deleted. */
    fun prepareFileOperation(path: String, finished: () -> Unit) {
        val s = sessions.firstOrNull { it.path == File(path).canonicalPath } ?: return finished()
        val close = { closeTab(s, finished = finished) }
        if (s.doc == null) close() else s.save(then = close)
    }

    /** Leave the reader but keep tabs open. */
    fun hide() { current?.let { it.view?.commitInk(); if (App.prefs.autoSave && it.doc != null) it.save(); it.savePosition() }; current = null }

    fun saveAll() { for (s in sessions) { s.view?.commitInk(); if (App.prefs.autoSave && s.doc != null) s.save(); s.savePosition() } }
}
