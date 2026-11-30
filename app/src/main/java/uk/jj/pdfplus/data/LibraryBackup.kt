package uk.jj.pdfplus.data

import org.json.JSONArray
import org.json.JSONObject
import uk.jj.pdfplus.App
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal object LibraryBackup {
    fun export(password: CharArray): ByteArray {
        val p = App.prefs
        val settings = JSONObject().put("theme", p.theme).put("dark", p.darkMode).put("author", p.author)
            .put("view", p.viewMode).put("colour", p.colourMode).put("ttsRate", p.ttsRate.toDouble())
        val db = App.db
        val documents = JSONArray()
        val bookmarks = db.allBookmarks().groupBy { it.path }
        db.everyFile().filter { it.source != "private" }.forEach { file ->
            if (file.favourite || file.tags.isNotBlank() || file.lastOpened > 0 || bookmarks.containsKey(file.path)) {
                val marks = JSONArray()
                bookmarks[file.path].orEmpty().forEach { marks.put(JSONObject().put("page", it.page).put("label", it.label)) }
                documents.put(JSONObject().put("path", file.path).put("size", file.size).put("name", file.name)
                    .put("fav", file.favourite).put("tags", file.tags).put("page", file.lastPage).put("zoom", file.zoom.toDouble()).put("marks", marks))
            }
        }
        val plain = JSONObject().put("version", 1).put("settings", settings).put("documents", documents).toString().toByteArray()
        return try { BackupCipher.encrypt(plain, password) } finally { plain.fill(0); password.fill(' ') }
    }

    fun restore(stream: InputStream, password: CharArray): String {
        val raw = ByteArrayOutputStream()
        val buffer = ByteArray(16384)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            require(raw.size() + n <= BackupCipher.LIMIT) { "Backup is too large" }
            raw.write(buffer, 0, n)
        }
        val plain = try { BackupCipher.decrypt(raw.toByteArray(), password) } finally { password.fill(' ') }
        val root = try { JSONObject(plain.toString(Charsets.UTF_8)) } finally { plain.fill(0) }
        require(root.getInt("version") == 1)
        val settings = root.getJSONObject("settings")
        val docs = root.getJSONArray("documents")
        val db = App.db
        val files = db.everyFile().filter { it.source != "private" }
        val paths = files.associateBy { it.path }
        val portable = files.groupBy { it.name to it.size }
        var restored = 0
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            for (i in 0 until docs.length()) {
                val record = docs.getJSONObject(i)
                val name = record.getString("name")
                val size = record.getLong("size")
                val file = paths[record.getString("path")]?.takeIf { it.size == size && it.name == name } ?: portable[name to size]?.singleOrNull() ?: continue
                db.setFavourite(file.path, record.getBoolean("fav"))
                db.setTags(file.path, record.getString("tags").split(',').filter(String::isNotBlank))
                db.savePosition(file.path, record.getInt("page").coerceIn(0, maxOf(0, file.pages - 1)), record.getDouble("zoom").toFloat().coerceIn(1f, 16f))
                val existing = db.bookmarks(file.path).map { it.page to it.label }.toMutableSet()
                val marks = record.getJSONArray("marks")
                for (j in 0 until marks.length()) {
                    val mark = marks.getJSONObject(j)
                    val page = mark.getInt("page")
                    val label = mark.getString("label")
                    if (page >= 0 && (file.pages <= 0 || page < file.pages) && existing.add(page to label)) db.addBookmark(file.path, page, label)
                }
                restored++
            }
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
        App.prefs.apply {
            theme = settings.optString("theme", theme); darkMode = settings.optString("dark", darkMode)
            author = settings.optString("author", author); viewMode = settings.optInt("view", viewMode).coerceIn(0, 2)
            colourMode = settings.optString("colour", colourMode); ttsRate = settings.optDouble("ttsRate", ttsRate.toDouble()).toFloat().coerceIn(0.5f, 2f)
        }
        return "Restored settings and $restored of ${docs.length()} document records."
    }
}
