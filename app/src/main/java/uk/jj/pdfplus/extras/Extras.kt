package uk.jj.pdfplus.extras

import android.content.Context
import android.graphics.RectF
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.artifex.mupdf.fitz.Font
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uk.jj.pdfplus.App
import uk.jj.pdfplus.BuildConfig
import uk.jj.pdfplus.MuBg
import uk.jj.pdfplus.pdf.Para
import uk.jj.pdfplus.pdf.PdfDoc
import uk.jj.pdfplus.pdf.PdfTools
import uk.jj.pdfplus.reader.Session
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.max

// ---------------- Read aloud ----------------

class VoiceItem(val voice: Voice, val label: String)

class Speaker(ctx: Context, private val scope: CoroutineScope) {
    var ready by mutableStateOf(false)
    var speaking by mutableStateOf(false)
    var session: Session? = null
    private var page = 0
    private var index = 0
    private var chunkEnd = 0
    private var chunkStart = 0
    private var paras: List<Para> = emptyList()
    private var stopped = true

    private val tts: TextToSpeech = TextToSpeech(ctx.applicationContext) { status ->
        ready = status == TextToSpeech.SUCCESS
        if (ready) applySettings()
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { scope.launch {
                if (!stopped && id == "p$page-$index-$chunkStart") {
                    chunkStart = chunkEnd
                    if (chunkStart >= (paras.getOrNull(index)?.text?.length ?: 0)) { index++; chunkStart = 0 }
                    speakCurrent()
                }
            } }
            @Deprecated("Deprecated in Java") override fun onError(id: String?) { scope.launch { speaking = false } }
        })
    }

    fun voices(): List<VoiceItem> {
        val all = runCatching { tts.voices?.toList() }.getOrNull() ?: return emptyList()
        val usable = all.filter { !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
        val out = ArrayList<VoiceItem>()
        usable.groupBy { it.locale }.toSortedMap(compareBy { it.displayName }).forEach { (locale, list) ->
            list.sortedBy { it.name }.forEachIndexed { n, v ->
                out.add(VoiceItem(v, "${locale.getDisplayName(Locale.UK)} · Voice ${n + 1}" + if (v.isNetworkConnectionRequired) " (needs internet)" else ""))
            }
        }
        val mine = Locale.getDefault().language
        return out.sortedBy { if (it.voice.locale.language == mine) 0 else 1 }
    }

    fun applySettings() {
        val name = App.prefs.ttsVoice
        if (name.isNotEmpty()) runCatching { tts.voices?.firstOrNull { it.name == name }?.let { tts.voice = it } }
        tts.setSpeechRate(App.prefs.ttsRate)
    }

    fun sample() { tts.speak("This is how this voice sounds when it reads your document.", TextToSpeech.QUEUE_FLUSH, null, "sample") }

    fun start(s: Session, fromPage: Int) {
        if (!ready) { s.toast = "The Android speech engine is unavailable. Check the text-to-speech settings on this device."; return }
        session = s; page = fromPage; index = 0; chunkStart = 0; stopped = false; speaking = true
        scope.launch { loadPage(); speakCurrent() }
    }

    private suspend fun loadPage() { paras = session?.read { it.paragraphs(page) } ?: emptyList() }

    private suspend fun speakCurrent() {
        val s = session ?: return stop()
        var guard = 0
        while (index >= paras.size) {
            page++; index = 0
            if (page >= s.pageCount || guard++ > 400) return stop()
            loadPage()
        }
        while (index < 0) {
            page--; if (page < 0) { page = 0; index = 0; loadPage(); break }
            loadPage(); index = max(0, paras.size - 1)
        }
        if (paras.isEmpty()) return stop()
        val p = paras[index]
        s.view?.speakRect = page to RectF(p.rect)
        if (s.page != page) s.view?.scrollToPage(page, yPoints = p.rect.top)
        val limit = minOf(3900, TextToSpeech.getMaxSpeechInputLength()).coerceAtLeast(2)
        chunkEnd = (chunkStart + limit).coerceAtMost(p.text.length)
        if (chunkEnd < p.text.length) {
            val space = p.text.lastIndexOf(' ', chunkEnd - 1)
            if (space > chunkStart) chunkEnd = space + 1
            else if (Character.isHighSurrogate(p.text[chunkEnd - 1])) chunkEnd--
        }
        tts.speak(p.text.substring(chunkStart, chunkEnd), TextToSpeech.QUEUE_FLUSH, null, "p$page-$index-$chunkStart")
        speaking = true
    }

    fun pause() { stopped = true; speaking = false; tts.stop() }
    fun resume() { stopped = false; scope.launch { speakCurrent() } }
    fun skip(delta: Int) { tts.stop(); index += delta; chunkStart = 0; stopped = false; scope.launch { speakCurrent() } }
    fun stop() { stopped = true; speaking = false; tts.stop(); session?.view?.speakRect = null; session = null }
    fun shutdown() { runCatching { tts.stop(); tts.shutdown() } }
}

// ---------------- OCR ----------------

object Ocr {
    val scripts = listOf("Latin", "Chinese", "Devanagari", "Japanese", "Korean")

    /** What each script is called on screen; the stored value stays as above. */
    fun label(script: String) = if (script == "Latin") "English and European" else script

    private fun client(script: String) = when (script) {
        "Chinese" -> TextRecognition.getClient(com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions.Builder().build())
        "Devanagari" -> TextRecognition.getClient(com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions.Builder().build())
        "Japanese" -> TextRecognition.getClient(com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions.Builder().build())
        "Korean" -> TextRecognition.getClient(com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private data class RecognisedWord(val text: String, val rect: android.graphics.Rect)

    private suspend fun recognise(
        client: com.google.mlkit.vision.text.TextRecognizer, bmp: android.graphics.Bitmap
    ): List<List<RecognisedWord>> = suspendCancellableCoroutine { cont ->
        client.process(InputImage.fromBitmap(bmp, 0)).addOnSuccessListener { text ->
            val lines = text.textBlocks.flatMap { block ->
                block.lines.map { line ->
                    line.elements.mapNotNull { word -> word.boundingBox?.let { RecognisedWord(word.text, it) } }
                        .ifEmpty { listOfNotNull(line.boundingBox?.let { RecognisedWord(line.text, it) }) }
                }
            }
            if (cont.isActive) cont.resume(lines)
        }.addOnFailureListener { if (cont.isActive) cont.resumeWith(Result.failure(it)) }
    }

    internal fun isAlreadySearchable(text: String, bounds: android.graphics.RectF, words: List<uk.jj.pdfplus.pdf.Para>): Boolean {
        fun normalise(value: String) = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
            .lowercase(java.util.Locale.ROOT).filterNot { it.isWhitespace() }
        val value = normalise(text)
        val area = bounds.width() * bounds.height()
        if (area <= 0f) return true
        var covered = 0f
        for (word in words) {
            val a = word.rect
            val intersection = android.graphics.RectF()
            if (!intersection.setIntersect(a, bounds)) continue
            val overlap = intersection.width() * intersection.height()
            if (overlap >= minOf(a.width() * a.height(), area) * 0.45f && normalise(word.text) == value) return true
            covered += overlap
        }
        return covered >= area * 0.70f
    }

    suspend fun makeSearchable(input: String, out: String, progress: (Int, Int) -> Unit, script: String = "Latin", range: String = "", password: String? = null): Int = withContext(MuBg) {
        val reader = PdfDoc.open(input, password, trackRevision = false)
        try {
            val selected = uk.jj.pdfplus.pdf.PageSelection.parse(range, reader.pageCount)
            val pdf = PdfTools.openPdf(input, password)
            try {
                val recognizer = client(script)
                try {
                    var done = 0
                    for ((k, i) in selected.withIndex()) {
                        progress(k, selected.size)
                        reader.measureMore(i, 1)
                        val s = reader.sizes[i]
                        val scale = minOf(4f, 2200f / max(s[0], s[1]))
                        val bmp = reader.render(i, scale, 0, 0, maxOf(1, (s[0] * scale).toInt()), maxOf(1, (s[1] * scale).toInt()), false)
                        val recognised = try { recognise(recognizer, bmp) } finally { bmp.recycle() }
                        val existing = reader.textWords(i)
                        val lines = buildList {
                            for (line in recognised) {
                                val words = ArrayList<String>()
                                val bounds = android.graphics.RectF()
                                fun finish() {
                                    if (words.isNotEmpty() && !bounds.isEmpty) {
                                        add(PdfTools.OcrLine(words.joinToString(" "), bounds.left, bounds.top, bounds.width(), bounds.height()))
                                    }
                                    words.clear()
                                    bounds.setEmpty()
                                }
                                for (word in line) {
                                    val r = word.rect
                                    val rect = android.graphics.RectF(r.left / scale + s[2], r.top / scale + s[3], r.right / scale + s[2], r.bottom / scale + s[3])
                                    if (isAlreadySearchable(word.text, rect, existing)) finish() else {
                                        words.add(word.text)
                                        bounds.union(rect)
                                    }
                                }
                                finish()
                            }
                        }
                        if (lines.isNotEmpty()) { PdfTools.unicodeTextLayer(pdf, i, lines); done++ }
                    }
                    progress(selected.size, selected.size)
                    uk.jj.pdfplus.pdf.PdfIntegrity.save(pdf, out, "garbage=2,compress,encrypt=keep", password)
                    done
                } finally { recognizer.close() }
            } finally { pdf.destroy() }
        } finally { reader.close() }
    }
}

// ---------------- AI with the user's own key ----------------

object Ai {
    val PROVIDERS = listOf("openai" to "OpenAI", "anthropic" to "Anthropic", "gemini" to "Google Gemini")

    private fun http(url: String, headers: Map<String, String>, body: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000; c.readTimeout = 120000
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) { c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val msg = runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }.getOrNull()
            throw RuntimeException(if (!msg.isNullOrBlank()) msg else "The AI service returned error $code")
        }
        return text
    }

    private fun auth(provider: String, key: String): Map<String, String> = when (provider) {
        "anthropic" -> mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01")
        "gemini" -> mapOf("x-goog-api-key" to key)
        else -> mapOf("Authorization" to "Bearer $key")
    }

    suspend fun models(provider: String, key: String): List<String> = withContext(Dispatchers.IO) {
        when (provider) {
            "anthropic" -> JSONObject(http("https://api.anthropic.com/v1/models?limit=100", auth(provider, key), null)).getJSONArray("data").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
            "gemini" -> JSONObject(http("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200", auth(provider, key), null)).getJSONArray("models").let { a ->
                (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optJSONArray("supportedGenerationMethods")?.toString()?.contains("generateContent") == true }.map { it.getString("name").removePrefix("models/") }
            }
            else -> JSONObject(http("https://api.openai.com/v1/models", auth(provider, key), null)).getJSONArray("data").let { a ->
                (0 until a.length()).map { a.getJSONObject(it).getString("id") }.filter { it.startsWith("gpt") || it.startsWith("o") || it.startsWith("chatgpt") }.sorted()
            }
        }
    }

    suspend fun ask(system: String, user: String): String = withContext(Dispatchers.IO) {
        val p = App.prefs.aiProvider; val key = App.prefs.aiKey; val model = App.prefs.aiModel
        if (key.isBlank() || model.isBlank()) throw RuntimeException("Add your AI key and pick a model in Settings first.")
        when (p) {
            "anthropic" -> {
                val body = JSONObject().put("model", model).put("max_tokens", 2500).put("system", system)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
                val r = JSONObject(http("https://api.anthropic.com/v1/messages", auth(p, key), body.toString())).getJSONArray("content")
                (0 until r.length()).joinToString("") { r.getJSONObject(it).optString("text") }
            }
            "gemini" -> {
                val body = JSONObject().put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                    .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", user)))))
                val parts = JSONObject(http("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent", auth(p, key), body.toString()))
                    .getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                (0 until parts.length()).joinToString("") { parts.getJSONObject(it).optString("text") }
            }
            else -> {
                val body = JSONObject().put("model", model).put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system)).put(JSONObject().put("role", "user").put("content", user)))
                JSONObject(http("https://api.openai.com/v1/chat/completions", auth(p, key), body.toString()))
                    .getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
            }
        }
    }

    const val SYSTEM = "You help someone understand a PDF document. Answer only from the document text provided. " +
        "If the answer is not in the text, say so. Be concise and use plain language. Mention page numbers where you can."

    /** Collects the document text with page markers, capped so it fits in one request. */
    suspend fun documentText(s: Session, onlyPage: Int = -1, cap: Int = 120_000): Pair<String, Boolean> {
        val sb = StringBuilder(); var cut = false
        val range = if (onlyPage >= 0) onlyPage..onlyPage else 0 until s.pageCount
        for (i in range) {
            val t = s.read { it.pageText(i) }.orEmpty().trim()
            if (t.isEmpty()) continue
            if (sb.length + t.length > cap) { cut = true; break }
            sb.append("\n[Page ").append(i + 1).append("]\n").append(t).append('\n')
        }
        return sb.toString() to cut
    }
}

// ---------------- New-version check ----------------

object Updates {
    /** The public repository that holds PDF+'s source code (AGPL). New versions are found on torusapps.com. */
    const val REPO = "CustomGPTer/pdfplus"

    class Release(val version: String, val pageUrl: String, val apkUrl: String, val notes: String)

    private fun parts(v: String) = v.trim().removePrefix("v").split('.', '-').mapNotNull { it.toIntOrNull() }

    fun isNewer(remote: String, local: String): Boolean {
        val a = parts(remote); val b = parts(local)
        for (i in 0 until max(a.size, b.size)) { val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }; if (x != y) return x > y }
        return false
    }

    suspend fun check(): Release? = withContext(Dispatchers.IO) {
        runCatching {
            // torusapps.com's signed catalogue holds the newest version; its page has the download.
            val tag = uk.jj.pdfplus.TorusLinks.latestVersionNow() ?: return@runCatching null
            if (!isNewer(tag, BuildConfig.VERSION_NAME)) return@runCatching null
            Release(tag, uk.jj.pdfplus.TorusLinks.PAGE, "", "")
        }.getOrNull()
    }
}
