package uk.jj.pdfplus.ui

import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.pdfplus.App
import uk.jj.pdfplus.MuBg
import uk.jj.pdfplus.data.Library
import uk.jj.pdfplus.data.PdfFile
import uk.jj.pdfplus.extras.Ocr
import uk.jj.pdfplus.pdf.Office
import uk.jj.pdfplus.pdf.PdfTools
import uk.jj.pdfplus.reader.Reader
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class T(val title: String, val about: String, val section: String) {
    BLANK("Blank PDF", "Choose a paper size, orientation and page count.", "Create"),
    SCAN("Scan to PDF", "Photograph paper with the camera. Edges are found and straightened, and the text is made searchable.", "Create"),
    IMG2PDF("Pictures to PDF", "Turn photos or screenshots into one PDF.", "Create"),
    ANY2PDF("Other file to PDF", "Text, web pages, ebooks and basic Word, Excel or PowerPoint files.", "Create"),
    OCR("Make searchable (OCR)", "Reads the words on scanned pages so you can search, select and copy them.", "Improve"),
    COMPRESS("Compress", "Make a PDF smaller for email by squeezing its pictures.", "Improve"),
    FLATTEN("Flatten", "Bake notes, drawings and filled-in form answers into the pages so they cannot be changed.", "Improve"),
    MERGE("Merge", "Join several PDFs into one, in the order you pick them.", "Pages"),
    COMPARE("Compare revisions", "Compare corresponding page numbers visually. Changes are highlighted in a separate PDF.", "Pages"),
    SPLIT("Split", "Cut a PDF into smaller files every so many pages.", "Pages"),
    NUMBERS("Page numbers", "Print a number on every page.", "Pages"),
    HEADFOOT("Header and footer", "Print a line of text at the top and bottom of every page.", "Pages"),
    WATERMARK("Watermark", "Print faint text such as DRAFT across every page.", "Pages"),
    PROTECT("Add a password", "Lock a PDF so it needs a password to open, and choose what others may do with it.", "Protect"),
    UNLOCK("Remove a password", "Save an unlocked copy of a PDF whose password you know.", "Protect"),
    PDF2DOCX("PDF to Word", "Basic: the text and headings come across, the page layout does not.", "Convert"),
    PDF2XLSX("PDF to Excel", "Basic: simple tables come across as rows and columns, one sheet per page.", "Convert"),
    PDF2IMG("PDF to pictures", "Save each page as a JPG or PNG.", "Convert"),
    PDF2TXT("PDF to plain text", "Save just the words as a text file.", "Convert"),
}

private typealias Result = ToolResult
private val out get() = ToolJobs.outputDirectory

@Composable
fun ToolsTab(shortcut: String? = null, consumed: () -> Unit = {}) {
    val ctx = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    var picking by remember { mutableStateOf<T?>(null) }
    var params by remember { mutableStateOf<Triple<T, List<PdfFile>, Map<String, String>>?>(null) }
    var inputRequest by remember { mutableStateOf<PdfInputRequest?>(null) }
    var pendingJob by remember { mutableStateOf<(() -> Unit)?>(null) }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        val job = pendingJob
        pendingJob = null
        job?.invoke()
    }
    val busy = ToolJobs.busy
    val progress = ToolJobs.progress
    var createBlank by remember { mutableStateOf(false) }
    var scanOptions by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var paper by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("A4") }
    var colour by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("Colour") }
    var dpi by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(200) }
    var quality by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(85) }
    var scanScript by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("Latin") }

    fun run(label: String, work: suspend ((Int, Int) -> Unit) -> Result) {
        if (ToolJobs.busy != null || pendingJob != null) return
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !App.prefs.bool("askedPdfJobNotifications")) {
            App.prefs.set("askedPdfJobNotifications", true)
            pendingJob = { ToolJobs.run(label, work) }
            askNotifications.launch(permission)
        } else ToolJobs.run(label, work)
    }
    fun named(f: PdfFile, suffix: String, ext: String = "pdf") = Library.uniqueFile(out, f.name.removeSuffix(".pdf") + " ($suffix).$ext")

    suspend fun batch(files: List<PdfFile>, suffix: String, ext: String = "pdf", mime: String = "application/pdf",
                      progress: (Int, Int) -> Unit, work: (PdfFile, File) -> Unit): Result = withContext(MuBg) {
        val completed = mutableListOf<File>()
        val failures = mutableListOf<String>()
        for ((index, input) in files.withIndex()) {
            ToolJobs.checkpoint()
            val tmp = File.createTempFile("pdfplus-export-", ".part", out)
            try {
                work(input, tmp)
                ToolJobs.checkpoint()
                check(tmp.length() > 0) { "Empty output" }
                val target = named(input, suffix, ext)
                java.nio.file.Files.move(tmp.toPath(), target.toPath())
                completed.add(target)
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (e: Exception) {
                failures.add("${input.name} — ${e.message ?: "could not process file"}")
            } finally { tmp.delete() }
            progress(index + 1, files.size)
        }
        if (completed.isEmpty()) error(failures.joinToString("\n"))
        val summary = "${completed.size} of ${files.size} saved." + if (failures.isEmpty()) "" else "\n" + failures.joinToString("\n")
        Result(completed, summary, mime)
    }

    val scanLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val pages = GmsDocumentScanningResult.fromActivityResultIntent(res.data)?.pages.orEmpty()
        if (pages.isEmpty()) return@rememberLauncherForActivityResult
        run("Saving your scan") { progress ->
            val dir = java.nio.file.Files.createTempDirectory(App.instance.cacheDir.toPath(), "scan-").toFile()
            try {
                val images = withContext(kotlinx.coroutines.Dispatchers.IO) { pages.map { page ->
                    ToolJobs.checkpoint()
                    ctx.importUri(page.imageUri, dir, "jpg") ?: error("A scanned page could not be read")
                } }
                val raw = File(dir, "scan.pdf")
                withContext(MuBg) { PdfTools.imagesToPdf(images.map { it.path }, raw.path, paper != "Image size", quality, paper, dpi, colour, progress) }
                val target = Library.uniqueFile(out, "Scan " + SimpleDateFormat("yyyy-MM-dd HHmm", Locale.UK).format(Date()) + ".pdf")
                val message = if (scanScript == "Off") {
                    raw.copyTo(target)
                    "Scan saved."
                } else try {
                    val count = Ocr.makeSearchable(raw.path, target.path, progress, scanScript)
                    "Scan saved. Text recognised on $count of ${pages.size} pages."
                } catch (stop: kotlinx.coroutines.CancellationException) { throw stop }
                catch (error: Exception) {
                    raw.copyTo(target, overwrite = true)
                    "Scan saved. OCR could not finish: ${error.message ?: "recognition failed"}."
                }
                Result(listOf(target), message)
            } finally { dir.deleteRecursively() }
        }
    }
    val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        run("Building PDF") { p ->
            val dir = App.workFile("images").also { it.deleteRecursively() }
            val files = withContext(kotlinx.coroutines.Dispatchers.IO) { uris.map { ctx.importUri(it, dir, "jpg") ?: error("A selected picture could not be read") } }
            val target = Library.uniqueFile(out, "Pictures " + SimpleDateFormat("yyyy-MM-dd HHmm", Locale.UK).format(Date()) + ".pdf")
            withContext(MuBg) { PdfTools.imagesToPdf(files.map { it.absolutePath }, target.absolutePath, true, progress = p) }
            Result(listOf(target), "${files.size} picture(s) saved as one PDF.")
        }
    }
    val pickAny = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val src = withContext(kotlinx.coroutines.Dispatchers.IO) {
                ctx.importUri(uri, App.workFile("convert").also { it.deleteRecursively() })
            }
            if (src == null) ctx.toast("The file could not be read.") else {
                inputRequest = PdfInputRequest(listOf(src), warnSigned = true) { passwords ->
                    run("Converting to PDF") {
                        val target = Library.uniqueFile(out, src.name.substringBeforeLast('.') + ".pdf")
                        withContext(MuBg) { PdfTools.anyToPdf(src.absolutePath, target.absolutePath, passwords[src.path]) }
                        Result(listOf(target), "Converted to PDF.")
                    }
                }
            }
        }
    }

    fun start(t: T) {
        when (t) {
            T.BLANK -> createBlank = true
            T.SCAN -> scanOptions = true
            T.IMG2PDF -> pickImages.launch("image/*")
            T.ANY2PDF -> pickAny.launch(arrayOf("*/*"))
            else -> picking = t
        }
    }

    if (scanOptions) FormDialog("Scan settings", emptyList(), "Open scanner", onDismiss = { scanOptions = false }, extra = {
        @Composable fun options(label: String, values: List<String>, selected: String, choose: (String) -> Unit) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Row(Modifier.horizontalScroll(rememberScrollState())) { values.forEach { FilterChip(it == selected, { choose(it) }, { Text(Ocr.label(it)) }) } }
        }
        options("Paper", listOf("A4", "A3", "Letter", "Image size"), paper) { paper = it }
        options("Colour", listOf("Colour", "Greyscale", "Black and white"), colour) { colour = it }
        options("Resolution limit (dpi)", listOf("150", "200", "300"), dpi.toString()) { dpi = it.toInt() }
        options("Image quality (%)", listOf("65", "85", "100"), quality.toString()) { quality = it.toInt() }
        options("Searchable text", listOf("Off") + Ocr.scripts, scanScript) { scanScript = it }
    }) {
        scanOptions = false
                val opts = GmsDocumentScannerOptions.Builder().setGalleryImportAllowed(true).setPageLimit(60)
                    .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG).setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL).build()
                if (activity == null) ctx.toast("The scanner could not open from this screen.") else {
                    GmsDocumentScanning.getClient(opts).getStartScanIntent(activity)
                        .addOnSuccessListener { scanLauncher.launch(IntentSenderRequest.Builder(it).build()) }
                        .addOnFailureListener { ctx.toast("The scanner could not start. It needs Google Play services and may be downloading on first use. Try again in a minute.") }
                }
    }
    var editShortcut by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(shortcut) {
        if (shortcut == "EDIT") editShortcut = true else T.entries.firstOrNull { it.name == shortcut }?.let { start(it) }
        if (shortcut != null) consumed()
    }
    if (editShortcut) FilePickerDialog("Choose a PDF to edit", multi = false, onDismiss = { editShortcut = false }) { files ->
        editShortcut = false
        files.firstOrNull()?.let { Reader.open(it.path); Reader.current?.startEditing = true }
    }

    LazyColumn(Modifier.fillMaxSize()) {
        for (section in T.entries.map { it.section }.distinct()) {
            item { SectionTitle(section) }
            items(T.entries.filter { it.section == section }) { t ->
                Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), onClick = { start(t) }) {
                  Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Icon(when (t.section) { "Protect" -> Icons.Default.Lock; "Convert" -> Icons.Default.Transform; "Pages" -> Icons.Default.Layers; "Improve" -> Icons.Default.Tune; else -> Icons.Default.NoteAdd }, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                    Column {
                    Text(t.title, style = MaterialTheme.typography.bodyLarge)
                    Text(t.about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                  }
                }
            }
        }
        item {
            if (android.os.Build.VERSION.SDK_INT >= 33 && App.prefs.bool("askedPdfJobNotifications") &&
                ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                TextButton(onClick = {
                    ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName))
                }) { Text("Enable job notifications") }
            }
        }
    }

    if (createBlank) {
        val name = remember { Field("Document name", "Untitled") }
        val count = remember { Field("Pages (1–500)", "1", number = true) }
        var paper by remember { mutableStateOf("A4") }
        var landscape by remember { mutableStateOf(false) }
        val sizes = mapOf("A5" to (420f to 595f), "A4" to (595f to 842f), "A3" to (842f to 1191f), "Letter" to (612f to 792f))
        FormDialog("New document", listOf(name, count), "Create", onDismiss = { createBlank = false }, extra = {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (key in sizes.keys) FilterChip(paper == key, { paper = key }, { Text(key) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) { Text("Landscape", Modifier.weight(1f)); Switch(landscape, { landscape = it }) }
        }) {
            val n = count.value.toIntOrNull()
            val base = name.value.trim().removeSuffix(".pdf")
            if (n == null || n !in 1..500 || base.isBlank() || base.any { it == '/' || it == '\\' || it.isISOControl() }) {
                ctx.toast("Enter a filename and a page count from 1 to 500.")
            } else {
                val (w, h) = sizes.getValue(paper)
                createBlank = false
                run("Creating document") {
                    val target = Library.uniqueFile(out, "$base.pdf")
                    withContext(MuBg) { PdfTools.blank(target, if (landscape) h else w, if (landscape) w else h, n) }
                    Result(listOf(target), "$n page${if (n == 1) "" else "s"} · $paper")
                }
            }
        }
    }
    picking?.let { t ->
        val multi = t in setOf(T.MERGE, T.COMPARE, T.COMPRESS, T.WATERMARK, T.PROTECT, T.PDF2TXT, T.PDF2DOCX, T.PDF2XLSX)
        FilePickerDialog(if (t == T.COMPARE) "Pick original, then revision" else if (t == T.MERGE) "Pick the PDFs to merge, in order" else if (multi) "Pick one or more PDFs" else "Pick a PDF", multi = multi, onDismiss = { picking = null }) { files ->
            picking = null
            val f = files.first()
            val proceed: (Map<String, String>) -> Unit = { passwords ->
                when (t) {
                T.COMPARE -> if (files.size != 2) ctx.toast("Choose exactly two PDFs, original first.") else run("Comparing pages") { p ->
                    val target = named(f, "comparison")
                    val n = withContext(MuBg) { uk.jj.pdfplus.pdf.RevisionDiff.compare(f.path, files[1].path, target, passwords[f.path], passwords[files[1].path], p) }
                    if (n == 0) Result(emptyList(), "No visual differences found at the comparison resolution.")
                    else Result(listOf(target), "$n changed page(s). The report compares pages by their position in each file.")
                }
                T.MERGE -> if (files.size < 2) ctx.toast("Pick at least two PDFs to merge.") else run("Merging") { p ->
                    val target = named(f, "merged"); withContext(MuBg) { PdfTools.merge(files.map { it.path }, target.absolutePath, p, passwords) }; Result(listOf(target), "${files.size} PDFs merged.")
                }
                T.FLATTEN -> run("Flattening") { val target = named(f, "flattened"); withContext(MuBg) { PdfTools.flatten(f.path, target.absolutePath, passwords[f.path]) }; Result(listOf(target), "Flattened copy saved.") }
                T.PDF2DOCX -> run("Converting to Word") { p -> batch(files, "text", "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", p) { input, target -> Office.toDocx(input.path, target.path, passwords[input.path]) } }
                T.PDF2XLSX -> run("Converting to Excel") { p -> batch(files, "tables", "xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", p) { input, target -> Office.toXlsx(input.path, target.path, passwords[input.path]) } }
                T.PDF2TXT -> run("Saving text") { p -> batch(files, "text", "txt", "text/plain", p) { input, target -> PdfTools.toText(input.path, target.path, passwords[input.path]) } }
                    else -> params = Triple(t, files, passwords)
                }
            }
            if (t == T.UNLOCK) proceed(emptyMap()) else {
                inputRequest = PdfInputRequest(
                    files.map { File(it.path) },
                    warnSigned = t in setOf(T.MERGE, T.FLATTEN, T.OCR, T.SPLIT, T.COMPRESS, T.PROTECT, T.NUMBERS, T.HEADFOOT, T.WATERMARK),
                    ready = proceed,
                )
            }
        }
    }

    inputRequest?.let { PdfPasswordGate(it) { inputRequest = null } }

    params?.let { (t, files, passwords) ->
        val f = files.first()
        val close = { params = null }
        when (t) {
            T.OCR -> {
                val range = remember { Field("Pages (blank for all)", "") }
                var script by remember { mutableStateOf("Latin") }
                FormDialog("Make searchable", listOf(range), "Recognise", "Select the writing system and pages, for example 1, 3-5. Existing text is retained.", onDismiss = close, extra = {
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        for (item in Ocr.scripts) FilterChip(script == item, { script = item }, { Text(Ocr.label(item)) })
                    }
                }) {
                    close()
                    run("Recognising ${Ocr.label(script)} text") { progress ->
                        val target = named(f, "searchable")
                        val count = Ocr.makeSearchable(f.path, target.path, progress, script, range.value, passwords[f.path])
                        if (count == 0) { target.delete(); Result(emptyList(), "No new text found on the selected pages.") }
                        else Result(listOf(target), "$count page${if (count == 1) "" else "s"} made searchable.")
                    }
                }
            }
            T.SPLIT -> {
                val n = remember { Field("Pages in each file", "1", number = true) }
                FormDialog("Split", listOf(n), "Split", "${f.name} has ${f.pages} pages.", onDismiss = close) {
                    close(); val every = n.value.toIntOrNull()?.coerceAtLeast(1) ?: 1
                    run("Splitting") { val list = withContext(MuBg) { PdfTools.split(f.path, every, out, f.name.removeSuffix(".pdf"), passwords[f.path]) }; Result(list, "Split into ${list.size} files.") }
                }
            }
            T.COMPRESS -> {
                var level by remember { mutableIntStateOf(1) }
                FormDialog("Compress", emptyList(), "Compress", "Smaller files have softer pictures. Text stays sharp at every level.", onDismiss = close, extra = {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("Light", "Balanced", "Smallest", "Lossless").forEachIndexed { i, l -> FilterChip(level == i, { level = i }, { Text(l) }) } }
                }) {
                    close()
                    run("Compressing") { p ->
                        batch(files, "smaller", progress = p) { input, target ->
                            check(PdfTools.compress(input.path, target.path, level, password = passwords[input.path]) > 0) { "This setting produced no size saving" }
                        }
                    }
                }
            }
            T.PROTECT -> {
                val open = remember { Field("Password to open (leave empty for none)", password = true) }
                val owner = remember { Field("Password to change permissions", password = true) }
                var print by remember { mutableStateOf(true) }; var copy by remember { mutableStateOf(true) }
                var edit by remember { mutableStateOf(false) }; var annotate by remember { mutableStateOf(true) }
                FormDialog("Add a password", listOf(open, owner), "Protect", onDismiss = close, extra = {
                    for ((l, v, set) in listOf(Triple("Allow printing", print) { b: Boolean -> print = b }, Triple("Allow copying text", copy) { b: Boolean -> copy = b }, Triple("Allow editing pages", edit) { b: Boolean -> edit = b }, Triple("Allow notes and form filling", annotate) { b: Boolean -> annotate = b }))
                        Row(verticalAlignment = Alignment.CenterVertically) { Text(l, Modifier.weight(1f)); Switch(v, set) }
                }) {
                    if (open.value.isEmpty() && owner.value.isEmpty()) ctx.toast("Enter at least one password.")
                    else { close(); run("Protecting") { p -> batch(files, "protected", progress = p) { input, target -> PdfTools.protect(input.path, target.path, open.value, owner.value, print, copy, edit, annotate, passwords[input.path]) } } }
                }
            }
            T.UNLOCK -> {
                val pw = remember { Field("Current password", password = true) }
                FormDialog("Remove a password", listOf(pw), "Unlock", onDismiss = close) {
                    close(); run("Unlocking") { val target = named(f, "unlocked"); withContext(MuBg) { PdfTools.unlock(f.path, pw.value, target.absolutePath) }; Result(listOf(target), "Unlocked copy saved.") }
                }
            }
            T.NUMBERS -> {
                val fmt = remember { Field("Text ({n} = number, {total} = last page)", "Page {n} of {total}") }
                val start = remember { Field("Start counting at", "1", number = true) }
                var pos by remember { mutableIntStateOf(0) }; var skip by remember { mutableStateOf(false) }
                FormDialog("Page numbers", listOf(fmt, start), "Add", onDismiss = close, extra = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("Bottom centre", "Bottom right", "Top right").forEachIndexed { i, l -> val v = intArrayOf(0, 1, 4)[i]; FilterChip(pos == v, { pos = v }, { Text(l) }) } }
                    Row(verticalAlignment = Alignment.CenterVertically) { Text("Skip the first page", Modifier.weight(1f)); Switch(skip, { skip = it }) }
                }) {
                    close(); run("Adding numbers") { val target = named(f, "numbered"); withContext(MuBg) { PdfTools.pageNumbers(f.path, target.absolutePath, pos, start.value.toIntOrNull() ?: 1, fmt.value, 10f, skip, passwords[f.path]) }; Result(listOf(target), "Numbered copy saved.") }
                }
            }
            T.HEADFOOT -> {
                val h = remember { Field("Header") }; val ft = remember { Field("Footer") }
                FormDialog("Header and footer", listOf(h, ft), "Add", "Use {n} for the page number and {total} for the last page.", onDismiss = close) {
                    close(); run("Adding header and footer") { val target = named(f, "headed"); withContext(MuBg) { PdfTools.headerFooter(f.path, target.absolutePath, h.value, ft.value, 9f, passwords[f.path]) }; Result(listOf(target), "Copy saved.") }
                }
            }
            T.WATERMARK -> {
                val text = remember { Field("Text", "DRAFT") }
                var opacity by remember { mutableFloatStateOf(0.18f) }; var diagonal by remember { mutableStateOf(true) }
                FormDialog("Watermark", listOf(text), "Add", onDismiss = close, extra = {
                    Text("Strength"); androidx.compose.material3.Slider(opacity, { opacity = it }, valueRange = 0.05f..0.6f)
                    Row(verticalAlignment = Alignment.CenterVertically) { Text("Diagonal", Modifier.weight(1f)); Switch(diagonal, { diagonal = it }) }
                }) {
                    close(); if (text.value.isNotBlank()) run("Adding watermark") { p ->
                        batch(files, "watermarked", progress = p) { input, target -> PdfTools.watermark(input.path, target.path, text.value, (420f / maxOf(3, text.value.length)).coerceIn(28f, 96f), opacity, if (diagonal) 45f else 0f, 0xFF808080.toInt(), passwords[input.path]) }
                    }
                }
            }
            T.PDF2IMG -> {
                var jpeg by remember { mutableStateOf(true) }; var dpi by remember { mutableIntStateOf(150) }
                FormDialog("PDF to pictures", emptyList(), "Convert", onDismiss = close, extra = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { FilterChip(jpeg, { jpeg = true }, { Text("JPG") }); FilterChip(!jpeg, { jpeg = false }, { Text("PNG") }) }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { for (d in listOf(100, 150, 300)) FilterChip(dpi == d, { dpi = d }, { Text(if (d == 100) "Small" else if (d == 150) "Medium" else "Print quality") }) }
                }) {
                    close(); run("Saving pictures") { p ->
                        val dir = File(out, f.name.removeSuffix(".pdf") + " pages").apply { mkdirs() }
                        val list = withContext(MuBg) { PdfTools.toImages(f.path, dir, f.name.removeSuffix(".pdf"), dpi, jpeg, progress = p, password = passwords[f.path]) }
                        Result(list, "${list.size} picture(s) exported.", if (jpeg) "image/jpeg" else "image/png")
                    }
                }
            }
            else -> close()
        }
    }

    busy?.let { BusyDialog(it, progress, ToolJobs::requestCancel) }
    ToolJobs.result?.let { r ->
        AlertDialog(onDismissRequest = { ToolJobs.result = null }, title = { Text("Operation result") },
            text = { Text(r.message + if (r.files.isEmpty()) "" else "\n\nSaved to " + App.outputLocation(if (r.files.size == 1) r.files[0] else r.files[0].parentFile!!)) },
            confirmButton = {
                if (r.files.isEmpty()) TextButton(onClick = { ToolJobs.result = null }) { Text("OK") }
                else TextButton(onClick = { ToolJobs.result = null; val f = r.files.first(); if (f.name.endsWith(".pdf", true)) Reader.open(f.absolutePath) else ctx.openWith(f, r.mime) }) { Text("Open") }
            },
            dismissButton = { if (r.files.isNotEmpty()) Row { TextButton(onClick = { ctx.shareFiles(r.files, r.mime) }) { Text("Share") }; TextButton(onClick = { ToolJobs.result = null }) { Text("Close") } } })
    }
}
