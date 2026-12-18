package uk.jj.pdfplus.extras

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.IntentSenderRequest
import androidx.compose.runtime.mutableStateOf
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import uk.jj.pdfplus.App
import uk.jj.pdfplus.data.Library
import uk.jj.pdfplus.data.PdfFile
import uk.jj.pdfplus.pdf.FileRevision
import uk.jj.pdfplus.reader.Reader
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import kotlin.coroutines.resume

class DriveItem(val id: String, val name: String, val size: Long, val modified: Long, val folder: Boolean, val md5: String = "")

/**
 * Google Drive: browse PDFs in folders the user picked (read-only), keep reading state in step between
 * devices (hidden app-data file), and mirror the "Synced" folder (files this app uploaded itself).
 */
object Drive {
    private val SCOPES = listOf(
        "https://www.googleapis.com/auth/drive.readonly",
        "https://www.googleapis.com/auth/drive.appdata",
        "https://www.googleapis.com/auth/drive.file",
    )
    private const val API = "https://www.googleapis.com/drive/v3"
    private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
    private const val FOLDER = "application/vnd.google-apps.folder"
    private const val STATE_FILE = "pdfplus-state.json"
    private const val SYNC_FOLDER = "PDF+ Sync"

    val status = mutableStateOf("")
    private var token: String? = null
    private var tokenAt = 0L
    private var syncing = false
    private val fileSync = Mutex()

    fun isSynced(file: File): Boolean = App.outputRoots().any {
        File(it, "Synced").absoluteFile == file.absoluteFile.parentFile
    }

    private fun exclusion(name: String) = "syncExcluded:$name"
    private fun excluded(name: String) = App.prefs.bool(exclusion(name))

    /** A local opt-out deliberately leaves the user's existing Drive backup alone. */
    suspend fun leaveSynced(file: File, move: () -> Boolean): Boolean = fileSync.withLock {
        if (!isSynced(file)) return@withLock move()
        val previous = excluded(file.name)
        if (!App.prefs.persist(exclusion(file.name), true)) return@withLock false
        try {
            val moved = move()
            if (!moved) App.prefs.persist(exclusion(file.name), previous)
            moved
        } catch (e: Exception) {
            App.prefs.persist(exclusion(file.name), previous)
            throw e
        }
    }

    suspend fun joinSynced(file: PdfFile): Boolean = fileSync.withLock {
        val dir = syncedDir()
        val destination = Library.uniqueFile(dir, File(file.path).name)
        val previous = excluded(destination.name)
        if (!App.prefs.persist(exclusion(destination.name), false)) return@withLock false
        val moved = Library.moveTo(file, dir, destination)
        if (!moved) App.prefs.persist(exclusion(destination.name), previous)
        moved
    }

    val connected: Boolean get() = App.prefs.driveAccount.isNotEmpty()
    fun syncedDir(): File = File(App.outputDir(), "Synced").apply { mkdirs() }
    fun driveDir(): File = File(App.outputDir(), "Drive").apply { mkdirs() }

    private fun request() = AuthorizationRequest.builder().setRequestedScopes(SCOPES.map { Scope(it) }).build()

    /** Returns a token without showing anything, or null if Google needs the user to approve first. */
    suspend fun silentToken(ctx: Context): String? {
        token?.let { if (System.currentTimeMillis() - tokenAt < 40 * 60_000) return it }
        return suspendCancellableCoroutine { cont ->
            Identity.getAuthorizationClient(ctx).authorize(request())
                .addOnSuccessListener { r -> val t = if (r.hasResolution()) null else r.accessToken; if (t != null) { token = t; tokenAt = System.currentTimeMillis() }; if (cont.isActive) cont.resume(t) }
                .addOnFailureListener { if (cont.isActive) cont.resume(null) }
        }
    }

    /** Starts sign-in. If Google needs a consent screen, [launch] is called with it; otherwise [done] gets the token. */
    fun signIn(activity: Activity, launch: (IntentSenderRequest) -> Unit, done: (String?) -> Unit) {
        Identity.getAuthorizationClient(activity).authorize(request())
            .addOnSuccessListener { r ->
                val pi = r.pendingIntent
                if (r.hasResolution() && pi != null) launch(IntentSenderRequest.Builder(pi.intentSender).build())
                else { token = r.accessToken; tokenAt = System.currentTimeMillis(); done(token) }
            }
            .addOnFailureListener { done(null) }
    }

    fun fromConsent(activity: Activity, data: Intent?): String? = runCatching {
        Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data).accessToken
    }.getOrNull()?.also { token = it; tokenAt = System.currentTimeMillis() }

    fun signOut() {
        token = null
        App.prefs.driveAccount = ""; App.prefs.driveFolders = ""; App.prefs.syncState = false; App.prefs.syncFiles = false
    }

    // ---- HTTP ----

    private fun open(url: String, t: String, method: String = "GET"): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000; c.readTimeout = 60000; c.requestMethod = method
        c.setRequestProperty("Authorization", "Bearer $t")
        return c
    }

    private fun read(c: HttpURLConnection): String {
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw RuntimeException("Google Drive error $code")
        return text
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun esc(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")

    private fun list(t: String, q: String, spaces: String = "drive"): List<DriveItem> {
        val out = ArrayList<DriveItem>()
        var page: String? = null
        do {
            val url = "$API/files?q=${enc(q)}&spaces=$spaces&pageSize=500&orderBy=name&fields=${enc("nextPageToken,files(id,name,size,modifiedTime,mimeType,md5Checksum)")}" + (page?.let { "&pageToken=${enc(it)}" } ?: "")
            val j = JSONObject(read(open(url, t)))
            val a = j.optJSONArray("files") ?: JSONArray()
            for (i in 0 until a.length()) {
                val f = a.getJSONObject(i)
                out.add(DriveItem(f.getString("id"), f.optString("name"), f.optString("size", "0").toLongOrNull() ?: 0, runCatching { Instant.parse(f.optString("modifiedTime")).toEpochMilli() }.getOrDefault(0), f.optString("mimeType") == FOLDER, f.optString("md5Checksum")))
            }
            page = j.optString("nextPageToken").ifEmpty { null }
        } while (page != null && out.size < 5000)
        return out
    }

    suspend fun accountName(t: String): String = withContext(Dispatchers.IO) {
        runCatching { JSONObject(read(open("$API/about?fields=${enc("user(displayName,emailAddress)")}", t))).getJSONObject("user").let { it.optString("emailAddress").ifEmpty { it.optString("displayName") } } }.getOrDefault("Google account")
    }

    suspend fun folders(t: String, parent: String): List<DriveItem> = withContext(Dispatchers.IO) {
        list(t, "'${esc(parent)}' in parents and mimeType='$FOLDER' and trashed=false")
    }

    /** PDFs inside a chosen folder, including its sub-folders (up to four levels down). */
    suspend fun pdfs(t: String, folderId: String): List<DriveItem> = withContext(Dispatchers.IO) {
        val out = ArrayList<DriveItem>()
        var level = listOf(folderId)
        repeat(4) {
            val next = ArrayList<String>()
            for (id in level) {
                val items = list(t, "'${esc(id)}' in parents and (mimeType='application/pdf' or mimeType='$FOLDER') and trashed=false")
                out.addAll(items.filter { !it.folder }); next.addAll(items.filter { it.folder }.map { it.id })
            }
            level = next
            if (level.isEmpty() || out.size > 4000) return@withContext out
        }
        out
    }

    private fun download(
        t: String, item: DriveItem, dest: File,
        initial: java.nio.file.attribute.BasicFileAttributes? = if (dest.exists()) FileRevision.attributes(dest) else null,
    ): Boolean {
        if (Reader.hasOpenFile(dest)) return false
        val c = open("$API/files/${item.id}?alt=media", t)
        val tmp = File.createTempFile("pdfplus-download-", ".part", dest.parentFile)
        try {
            if (c.responseCode !in 200..299) error("Google Drive error ${c.responseCode}")
            c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16); o.fd.sync() } }
            check(tmp.length() > 0L && (item.size <= 0L || tmp.length() == item.size)) { "Incomplete download" }
            check(item.md5.isEmpty() || digest(tmp, "MD5").equals(item.md5, true)) { "Download checksum mismatch" }
            var replaced = false
            Reader.replaceIfClosed(dest) {
                val unchanged = if (initial == null) !dest.exists() else runCatching {
                    FileRevision.sameFile(initial, FileRevision.attributes(dest))
                }.getOrDefault(false)
                if (unchanged) {
                    if (initial == null) Files.move(tmp.toPath(), dest.toPath())
                    else Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    replaced = true
                }
            }
            return replaced
        } finally { c.disconnect(); tmp.delete() }
    }

    /** Fetches a Drive PDF into Documents/PDF+/Drive (skipped if the same copy is already there). */
    suspend fun fetch(t: String, item: DriveItem): File = withContext(Dispatchers.IO) {
        val dir = File(driveDir(), item.id.replace(Regex("[^A-Za-z0-9_-]"), "_")).apply { mkdirs() }
        val name = item.name.replace('/', '-').let { if (it.endsWith(".pdf", true)) it else "$it.pdf" }
        val key = "driveCopy:${item.id}"
        val prev = App.prefs.str(key).split('|', limit = 3)
        val original = File(dir, prev.getOrNull(2)?.takeIf { it.endsWith(".pdf", true) && !it.contains('/') } ?: name)
        val update = prev.firstOrNull() != item.modified.toString()
        var dest = if (update && original.exists() &&
            (Reader.hasOpenFile(original) || prev.getOrNull(1)?.toLongOrNull() != original.lastModified())) Library.uniqueFile(dir, name) else original
        if (!dest.exists() || update) {
            if (!download(t, item, dest)) {
                dest = Library.uniqueFile(dir, name)
                check(download(t, item, dest)) { "The local Drive copy is open or changed" }
            }
            App.prefs.set(key, "${item.modified}|${dest.lastModified()}|${dest.name}")
        }
        Library.register(dest); dest
    }

    /** Creates ([id] null) or replaces a file's content. Returns the file id. */
    private fun upload(t: String, id: String?, name: String, parent: String?, mime: String, bytes: () -> java.io.InputStream, length: Long): String {
        val start = open(if (id == null) "$UPLOAD/files?uploadType=resumable" else "$UPLOAD/files/$id?uploadType=resumable", t, if (id == null) "POST" else "PATCH")
        start.doOutput = true
        start.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        start.setRequestProperty("X-Upload-Content-Type", mime)
        val meta = JSONObject()
        if (id == null) { meta.put("name", name); if (parent != null) meta.put("parents", JSONArray().put(parent)) }
        start.outputStream.use { it.write(meta.toString().toByteArray()) }
        if (start.responseCode !in 200..299) throw RuntimeException("Google Drive error ${start.responseCode}")
        val session = start.getHeaderField("Location") ?: throw RuntimeException("Google Drive did not start the upload")
        val put = URL(session).openConnection() as HttpURLConnection
        put.requestMethod = "PUT"; put.doOutput = true; put.connectTimeout = 20000; put.readTimeout = 120000
        put.setRequestProperty("Content-Type", mime)
        put.setFixedLengthStreamingMode(length)
        bytes().use { i -> put.outputStream.use { o -> i.copyTo(o, 1 shl 16) } }
        return JSONObject(read(put)).getString("id")
    }

    // ---- Reading state ----

    private fun digest(file: File, algorithm: String): String {
        val hash = java.security.MessageDigest.getInstance(algorithm)
        java.security.DigestInputStream(file.inputStream(), hash).use { input ->
            val data = ByteArray(65536)
            while (input.read(data) >= 0) { }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    private fun stateKey(file: uk.jj.pdfplus.data.PdfFile): String? {
        val original = File(file.path)
        if (App.outputRoots().any { File(it, "Drive") == original.parentFile?.parentFile }) return "drive:" + original.parentFile!!.name
        if (isSynced(original)) return "synced:" + original.name
        if (!original.isFile || !original.canRead()) return null
        val key = "stateIdentity:" + original.path
        val stamp = "${original.length()}:${original.lastModified()}:"
        val cache = App.prefs.str(key)
        if (cache.startsWith(stamp)) return "sha256:" + cache.removePrefix(stamp)
        val hash = runCatching { digest(original, "SHA-256") }.getOrNull() ?: return null
        App.prefs.set(key, stamp + hash)
        return "sha256:$hash"
    }

    private fun mergeState(remote: JSONObject): JSONObject {
        val files = remote.optJSONObject("files") ?: JSONObject()
        val local = App.db.everyFile().filter { it.source in setOf("phone", "drive") }
        val sameNames = local.groupingBy { it.name }.eachCount()
        for (file in local) {
            val key = stateKey(file) ?: continue
            val matching = files.optJSONObject(key)
            val legacy = files.optJSONObject(file.name).takeIf { sameNames[file.name] == 1 }
            val updated = App.db.mergeReading(file.path, matching ?: legacy) ?: continue
            files.put(key, updated)
            if (legacy != null && key != file.name) files.remove(file.name)
        }
        applySettings(remote)
        val p = App.prefs
        val settings = JSONObject().put("theme", p.theme).put("dark", p.darkMode).put("viewMode", p.viewMode).put("colourMode", p.colourMode)
            .put("author", p.author).put("ttsRate", p.ttsRate.toDouble()).put("changed", p.long("settingsChanged"))
        return JSONObject().put("files", files).put("settings", settings)
    }

    private fun applySettings(remote: JSONObject) {
        val s = remote.optJSONObject("settings") ?: return
        val p = App.prefs
        if (s.optLong("changed") > p.long("settingsChanged")) {
            p.theme = s.optString("theme", p.theme); p.darkMode = s.optString("dark", p.darkMode); p.viewMode = s.optInt("viewMode", p.viewMode)
            p.colourMode = s.optString("colourMode", p.colourMode); p.author = s.optString("author", p.author); p.ttsRate = s.optDouble("ttsRate", 1.0).toFloat()
            p.set("settingsChanged", s.optLong("changed"))
        }
    }

    private fun syncState(t: String) {
        val existing = list(t, "name='$STATE_FILE'", "appDataFolder").firstOrNull()
        val remote = if (existing == null) JSONObject() else JSONObject(read(open("$API/files/${existing.id}?alt=media", t)))
        val body = mergeState(remote).toString().toByteArray()
        upload(t, existing?.id, STATE_FILE, "appDataFolder", "application/json", { body.inputStream() }, body.size.toLong())
    }

    // ---- Files ----

    private fun syncFiles(t: String): String {
        var folder = list(t, "name='${esc(SYNC_FOLDER)}' and mimeType='$FOLDER' and trashed=false").firstOrNull()?.id
        if (folder == null) {
            val c = open("$API/files", t, "POST"); c.doOutput = true; c.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            c.outputStream.use { it.write(JSONObject().put("name", SYNC_FOLDER).put("mimeType", FOLDER).toString().toByteArray()) }
            folder = JSONObject(read(c)).getString("id")
        }
        val remoteItems = list(t, "'$folder' in parents and mimeType='application/pdf' and trashed=false")
            .filterNot { excluded(it.name.replace('/', '-')) }
        val remote = remoteItems.groupBy { it.name.replace('/', '-') }
        check(remote.values.none { it.size > 1 }) { "Duplicate filenames in the synced Drive folder. Rename the duplicates before syncing." }
        val root = syncedDir()
        val local = root.listFiles().orEmpty().filter { it.isFile && it.extension.equals("pdf", true) }.associateBy { it.name }
        var moved = 0
        var deferred = 0
        val conflicts = ArrayList<String>()
        for (name in (local.keys + remote.keys).filterNot(::excluded)) {
            val file = File(root, name)
            if (Reader.hasOpenFile(file)) { deferred++; continue }
            val remoteItem = remote[name]?.singleOrNull()
            val localFile = local[name]
            val key = "syncBaseline:$folder:$name"
            if (localFile == null && !App.prefs.all().containsKey(exclusion(name)) &&
                App.prefs.str(key).isNotEmpty() && File(App.privateDir(), name).isFile) {
                App.prefs.persist(exclusion(name), true)
                continue
            }
            val initial = localFile?.let(FileRevision::attributes)
            val last = App.prefs.str(key).split('|')
            val hash = localFile?.let { digest(it, "MD5") }
            val localChanged = localFile != null &&
                (last.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { it != hash }
                    ?: (last.firstOrNull()?.toLongOrNull() != localFile.lastModified()))
            val remoteChanged = remoteItem != null && last.getOrNull(1)?.toLongOrNull() != remoteItem.modified
            fun remember(remoteTime: Long, localHash: String) {
                App.prefs.set(key, "${file.lastModified()}|$remoteTime|$localHash")
            }
            if (localFile != null && remoteItem != null && !hash.isNullOrEmpty() && hash.equals(remoteItem.md5, true)) {
                remember(remoteItem.modified, hash)
                continue
            }
            if (localFile != null && remoteItem != null && localChanged && remoteChanged) {
                conflicts.add(name)
                continue
            }
            if (localFile != null && (remoteItem == null || localChanged)) {
                status.value = "Uploading $name"
                val snapshot = File.createTempFile("sync-upload-", ".part", App.instance.cacheDir)
                try {
                    localFile.copyTo(snapshot, overwrite = true)
                    if (digest(snapshot, "MD5") != hash || Reader.hasOpenFile(file)) { deferred++; continue }
                    val id = upload(t, remoteItem?.id, name, folder, "application/pdf", { snapshot.inputStream() }, snapshot.length())
                    val info = JSONObject(read(open("$API/files/$id?fields=modifiedTime", t)))
                    remember(Instant.parse(info.getString("modifiedTime")).toEpochMilli(), checkNotNull(hash))
                    moved++
                } finally { snapshot.delete() }
            } else if (remoteItem != null && (localFile == null || remoteChanged)) {
                status.value = "Downloading $name"
                if (!download(t, remoteItem, file, initial)) { deferred++; continue }
                remember(remoteItem.modified, remoteItem.md5.ifEmpty { digest(file, "MD5") })
                Library.register(file)
                moved++
            }
        }
        return buildString {
            append(if (moved > 0) "Sync finished: $moved file(s) updated." else "No files updated.")
            if (deferred > 0) append(" $deferred open or changing file(s) deferred.")
            if (conflicts.isNotEmpty()) append(" Both copies differ: ${conflicts.joinToString()}. Review the copies before syncing them.")
        }
    }

    /** Runs whichever kinds of sync are switched on. Quietly does nothing if Google needs the user first. */
    fun sync(ctx: Context, force: Boolean = false, report: (String) -> Unit = {}) {
        val p = App.prefs
        if (!connected || (!p.syncState && !p.syncFiles) || syncing) return
        if (!force && System.currentTimeMillis() - p.long("lastSync") < 10 * 60_000) return
        syncing = true
        App.instance.scope.launch {
            try {
                val t = silentToken(ctx)
                if (t == null) { report("Google needs you to sign in again. Open Settings, Google Drive."); return@launch }
                val summary = withContext(Dispatchers.IO) {
                    fileSync.withLock {
                        if (p.syncState) { status.value = "Syncing reading positions"; syncState(t) }
                        if (p.syncFiles) syncFiles(t) else "Reading state synced."
                    }
                }
                p.set("lastSync", System.currentTimeMillis())
                Library.changed()
                report(summary)
            } catch (e: Throwable) {
                report("Sync did not finish: ${e.message ?: "no connection"}")
            } finally { status.value = ""; syncing = false }
        }
    }
}
