package uk.jj.pdfplus.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.artifex.mupdf.fitz.Document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import uk.jj.pdfplus.MuBg
import uk.jj.pdfplus.pdf.NeedsPassword
import uk.jj.pdfplus.reader.Reader
import java.io.File

internal class PdfInputRequest(
    val files: List<File>,
    val warnSigned: Boolean = false,
    val ready: (Map<String, String>) -> Unit,
)

@Composable
internal fun PdfPasswordGate(request: PdfInputRequest, dismiss: () -> Unit) {
    val ctx = LocalContext.current
    var index by remember(request) { mutableStateOf(0) }
    var attempt by remember(request) { mutableStateOf(Pair(0, "")) }
    var prompt by remember(request) { mutableStateOf(false) }
    var checking by remember(request) { mutableStateOf(true) }
    var wrong by remember(request) { mutableStateOf(false) }
    var signed by remember(request) { mutableStateOf(false) }
    val passwords = remember(request) { mutableStateMapOf<String, String>() }
    val file = request.files.getOrNull(index)

    LaunchedEffect(request, index, attempt) {
        if (file == null) {
            if (!request.warnSigned || !signed) {
                val authorised = passwords.toMap()
                dismiss()
                request.ready(authorised)
            }
            return@LaunchedEffect
        }
        val candidate = if (attempt.first > 0) attempt.second
            else Reader.sessions.firstOrNull { it.path == file.canonicalPath }?.authorisedPassword
        checking = true
        try {
            val details = withContext(MuBg) {
                val document = Document.openDocument(file.path)
                try {
                    val encrypted = document.needsPassword()
                    if (encrypted && (candidate == null || !document.authenticatePassword(candidate))) throw NeedsPassword()
                    encrypted to (document.isPDF && document.asPDF().countSignatures() > 0)
                } finally { document.destroy() }
            }
            if (details.first && candidate != null) passwords[file.path] = candidate
            signed = signed || details.second
            prompt = false
            wrong = false
            attempt = 0 to ""
            index++
        } catch (e: CancellationException) {
            throw e
        } catch (_: NeedsPassword) {
            wrong = attempt.first > 0
            prompt = true
        } catch (_: Exception) {
            dismiss()
            ctx.toast("Could not open ${file.name}. Check that the file is available and readable.")
        } finally { checking = false }
    }

    if (file != null && prompt) {
        val field = remember(file, attempt.first) { Field("PDF password", password = true) }
        FormDialog("Unlock ${file.name}", listOf(field), "Continue",
            if (wrong) "That password did not open this PDF. Try again." else "Enter its password to use this document with the selected tool.",
            onDismiss = dismiss,
            extra = { if (checking) Text("Checking password…") }) {
            if (!checking) attempt = (attempt.first + 1) to field.value
        }
    } else if (file == null && request.warnSigned && signed) {
        ConfirmDialog("Digitally signed input", "A new or rewritten output may invalidate or omit the original signatures. The input files stay as they are.", "Continue", dismiss) {
            val authorised = passwords.toMap()
            dismiss()
            request.ready(authorised)
        }
    }
}
