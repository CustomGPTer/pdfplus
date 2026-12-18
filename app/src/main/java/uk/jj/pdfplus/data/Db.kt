package uk.jj.pdfplus.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

data class PdfFile(
    val path: String,
    val name: String,
    val size: Long,
    val mtime: Long,
    val pages: Int = 0,
    val favourite: Boolean = false,
    val lastOpened: Long = 0,
    val lastPage: Int = 0,
    val tags: String = "",
    val source: String = "phone",   // phone | private | drive
    val driveId: String = "",
    val indexed: Boolean = false,
    val colourMode: String = "",
    val viewMode: Int = -1,
    val zoom: Float = 1f,
) {
    val tagList: List<String> get() = tags.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    val folder: String get() = path.substringBeforeLast('/', "")
}

data class Bookmark(val id: Long, val path: String, val page: Int, val label: String, val created: Long)
data class Collection(val id: Long, val name: String, val count: Int)
data class TextHit(val path: String, val name: String, val page: Int, val snippet: String)

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "library.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE files(
                path TEXT PRIMARY KEY, name TEXT NOT NULL, size INTEGER, mtime INTEGER, pages INTEGER DEFAULT 0,
                fav INTEGER DEFAULT 0, lastOpened INTEGER DEFAULT 0, lastPage INTEGER DEFAULT 0, tags TEXT DEFAULT '',
                source TEXT DEFAULT 'phone', driveId TEXT DEFAULT '', indexed INTEGER DEFAULT 0,
                colourMode TEXT DEFAULT '', viewMode INTEGER DEFAULT -1, zoom REAL DEFAULT 1)"""
        )
        db.execSQL("CREATE INDEX files_opened ON files(lastOpened)")
        db.execSQL("CREATE TABLE bookmarks(id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT, page INTEGER, label TEXT, created INTEGER)")
        db.execSQL("CREATE TABLE collections(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE)")
        db.execSQL("CREATE TABLE collection_files(cid INTEGER, path TEXT, PRIMARY KEY(cid, path))")
        db.execSQL("CREATE VIRTUAL TABLE pagetext USING fts4(path, page, body, notindexed=path, notindexed=page)")
        addReadingState(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) addReadingState(db)
    }

    private fun addReadingState(db: SQLiteDatabase) {
        for (column in listOf("recentAt", "positionAt", "favouriteAt", "tagsAt", "appearanceAt")) {
            db.execSQL("ALTER TABLE files ADD COLUMN $column INTEGER NOT NULL DEFAULT 0")
        }
        db.execSQL("""
            UPDATE files SET recentAt=lastOpened, positionAt=lastOpened,
            favouriteAt=MAX(lastOpened,fav), tagsAt=MAX(lastOpened,CASE WHEN tags!='' THEN 1 ELSE 0 END),
            appearanceAt=MAX(lastOpened,CASE WHEN colourMode!='' OR viewMode>=0 THEN 1 ELSE 0 END)
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE bookmark_changes(
                path TEXT NOT NULL, page INTEGER NOT NULL, label TEXT NOT NULL,
                changed INTEGER NOT NULL, deleted INTEGER NOT NULL, PRIMARY KEY(path,page,label))
        """.trimIndent())
        db.execSQL("""
            INSERT INTO bookmark_changes(path,page,label,changed,deleted)
            SELECT path,page,COALESCE(label,''),MAX(COALESCE(created,0)),0
            FROM bookmarks GROUP BY path,page,COALESCE(label,'')
        """.trimIndent())
    }

    private fun Cursor.toFile() = PdfFile(
        path = getString(0), name = getString(1), size = getLong(2), mtime = getLong(3), pages = getInt(4),
        favourite = getInt(5) != 0, lastOpened = getLong(6), lastPage = getInt(7), tags = getString(8) ?: "",
        source = getString(9) ?: "phone", driveId = getString(10) ?: "", indexed = getInt(11) != 0,
        colourMode = getString(12) ?: "", viewMode = getInt(13), zoom = getFloat(14),
    )

    private val cols = "path,name,size,mtime,pages,fav,lastOpened,lastPage,tags,source,driveId,indexed,colourMode,viewMode,zoom"

    private fun query(where: String, args: Array<String> = emptyArray(), order: String = "name COLLATE NOCASE", limit: Int = 0): List<PdfFile> {
        val out = ArrayList<PdfFile>()
        val sql = "SELECT $cols FROM files WHERE $where ORDER BY $order" + if (limit > 0) " LIMIT $limit" else ""
        readableDatabase.rawQuery(sql, args).use { c -> while (c.moveToNext()) out.add(c.toFile()) }
        return out
    }

    fun allFiles(source: String = "phone"): List<PdfFile> = query("source=?", arrayOf(source))
    fun everyFile(): List<PdfFile> = query("source IN ('phone','drive','private')")
    fun recent(limit: Int = 60): List<PdfFile> = query("lastOpened>0 AND source IN ('phone','drive')", order = "lastOpened DESC", limit = limit)
    fun favourites(): List<PdfFile> = query("fav=1 AND source IN ('phone','drive')")
    fun file(path: String): PdfFile? = query("path=?", arrayOf(path)).firstOrNull()
    fun byName(q: String): List<PdfFile> = query("name LIKE ? AND source IN ('phone','drive')", arrayOf("%$q%"), limit = 200)
    fun withTag(tag: String): List<PdfFile> = query("(','||tags||',') LIKE ? AND source IN ('phone','drive')", arrayOf("%,$tag,%"))
    fun unindexed(limit: Int): List<PdfFile> = query("indexed=0 AND source='phone'", order = "lastOpened DESC, mtime DESC", limit = limit)
    fun withoutPageCount(limit: Int): List<PdfFile> = query("pages=0 AND source IN ('phone','private','drive')", order = "lastOpened DESC, mtime DESC", limit = limit)

    fun allTags(): List<String> {
        val set = sortedSetOf<String>(String.CASE_INSENSITIVE_ORDER)
        readableDatabase.rawQuery("SELECT tags FROM files WHERE tags!='' AND source IN ('phone','drive')", null).use { c ->
            while (c.moveToNext()) c.getString(0).split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { set.add(it) }
        }
        return set.toList()
    }

    /** Insert new files and refresh size/mtime of changed ones; keeps user data (favourite, tags, position). */
    fun upsertScanned(found: List<PdfFile>, source: String, complete: Boolean = true) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = HashMap<String, Long>()
            db.rawQuery("SELECT path, mtime FROM files WHERE source=?", arrayOf(source)).use { c ->
                while (c.moveToNext()) existing[c.getString(0)] = c.getLong(1)
            }
            for (f in found) {
                val old = existing.remove(f.path)
                if (old == null) {
                    db.execSQL("UPDATE files SET source=?, size=?, mtime=?, indexed=0, pages=0 WHERE path=? AND source=?", arrayOf(source, f.size, f.mtime, f.path, "unavailable:$source"))
                    db.insertWithOnConflict("files", null, ContentValues().apply {
                        put("path", f.path); put("name", f.name); put("size", f.size); put("mtime", f.mtime)
                        put("source", source); put("driveId", f.driveId)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                } else if (old != f.mtime) {
                    db.update("files", ContentValues().apply {
                        put("size", f.size); put("mtime", f.mtime); put("pages", 0); put("indexed", 0)
                    }, "path=?", arrayOf(f.path))
                    db.delete("pagetext", "path=?", arrayOf(f.path))
                }
            }
            if (complete) for (gone in existing.keys) {
                db.execSQL("UPDATE files SET source=?, indexed=0 WHERE path=?", arrayOf("unavailable:$source", gone))
                db.delete("pagetext", "path=?", arrayOf(gone))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun removeInternal(db: SQLiteDatabase, path: String) {
        db.delete("files", "path=?", arrayOf(path))
        db.delete("pagetext", "path=?", arrayOf(path))
        db.delete("bookmarks", "path=?", arrayOf(path))
        db.delete("bookmark_changes", "path=?", arrayOf(path))
        db.delete("collection_files", "path=?", arrayOf(path))
    }

    fun remove(path: String) = removeInternal(writableDatabase, path)

    fun ensure(path: String, name: String, size: Long, mtime: Long, source: String = "phone") {
        writableDatabase.execSQL("UPDATE files SET source=?, size=?, mtime=?, pages=0, indexed=0 WHERE path=? AND source=?", arrayOf(source, size, mtime, path, "unavailable:$source"))
        writableDatabase.insertWithOnConflict("files", null, ContentValues().apply {
            put("path", path); put("name", name); put("size", size); put("mtime", mtime); put("source", source)
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun rename(oldPath: String, newPath: String, newName: String) {
        val db = writableDatabase
        db.execSQL("UPDATE files SET path=?, name=? WHERE path=?", arrayOf(newPath, newName, oldPath))
        db.execSQL("UPDATE bookmarks SET path=? WHERE path=?", arrayOf(newPath, oldPath))
        db.execSQL("UPDATE bookmark_changes SET path=? WHERE path=?", arrayOf(newPath, oldPath))
        db.execSQL("UPDATE collection_files SET path=? WHERE path=?", arrayOf(newPath, oldPath))
        db.execSQL("UPDATE pagetext SET path=? WHERE path=?", arrayOf(newPath, oldPath))
    }

    private fun update(path: String, block: ContentValues.() -> Unit) {
        writableDatabase.update("files", ContentValues().apply(block), "path=?", arrayOf(path))
    }

    fun setSource(path: String, source: String) = update(path) { put("source", source) }
    fun setFavourite(path: String, fav: Boolean) {
        changeReading(path, "favouriteAt", "fav!=?", arrayOf(if (fav) "1" else "0")) { put("fav", if (fav) 1 else 0) }
    }
    fun setTags(path: String, tags: List<String>) {
        val value = tags.joinToString(",")
        changeReading(path, "tagsAt", "tags!=?", arrayOf(value)) { put("tags", value) }
    }
    fun setPages(path: String, pages: Int) = update(path) { put("pages", pages) }
    fun setIndexed(path: String) = update(path) { put("indexed", 1) }
    fun refreshAfterSave(path: String, size: Long, mtime: Long, pages: Int) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            update(path) { put("size", size); put("mtime", mtime); put("pages", pages); put("indexed", 0) }
            db.delete("pagetext", "path=?", arrayOf(path))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun markOpened(path: String) = setOpened(path, System.currentTimeMillis())
    fun setOpened(path: String, time: Long) =
        changeReading(path, "recentAt", "lastOpened!=?", arrayOf(time.toString())) { put("lastOpened", time) }
    fun clearRecent(path: String) = setOpened(path, 0)
    fun savePosition(path: String, page: Int, zoom: Float) =
        changeReading(path, "positionAt", "(lastPage!=? OR ABS(zoom-?)>0.0001)", arrayOf(page.toString(), zoom.toString())) {
            put("lastPage", page); put("zoom", zoom)
        }
    fun saveViewPrefs(path: String, colourMode: String, viewMode: Int) =
        changeReading(path, "appearanceAt", "(colourMode!=? OR viewMode!=?)", arrayOf(colourMode, viewMode.toString())) {
            put("colourMode", colourMode); put("viewMode", viewMode)
        }

    private fun changeReading(path: String, clock: String, condition: String, args: Array<String>, change: ContentValues.() -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val previous = db.rawQuery("SELECT $clock FROM files WHERE path=?", arrayOf(path)).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0
            }
            db.update("files", ContentValues().apply {
                change()
                put(clock, maxOf(previous + 1, System.currentTimeMillis()))
            }, "path=? AND $condition", arrayOf(path, *args))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private data class ReadingField(val clock: String, val values: Map<String, String>)
    private val readingFields = listOf(
        ReadingField("recentAt", mapOf("opened" to "lastOpened")),
        ReadingField("positionAt", mapOf("page" to "lastPage", "zoom" to "zoom")),
        ReadingField("favouriteAt", mapOf("fav" to "fav")),
        ReadingField("tagsAt", mapOf("tags" to "tags")),
        ReadingField("appearanceAt", mapOf("colour" to "colourMode", "view" to "viewMode")),
    )

    /** Merge individual fields and bookmark events against the latest local transaction. */
    internal fun mergeReading(path: String, remote: JSONObject?): JSONObject? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val file = file(path)?.takeIf { it.source == "phone" || it.source == "drive" } ?: return null
            val local = JSONObject().put("name", file.name).put("opened", file.lastOpened)
                .put("page", file.lastPage).put("zoom", file.zoom.toDouble()).put("fav", file.favourite)
                .put("tags", file.tags).put("colour", file.colourMode).put("view", file.viewMode)
            val columns = readingFields.joinToString(",") { it.clock }
            db.rawQuery("SELECT $columns FROM files WHERE path=?", arrayOf(path)).use { c ->
                check(c.moveToFirst())
                readingFields.forEachIndexed { index, field ->
                    val clock = c.getLong(index)
                    val incoming = remote?.optLong(field.clock, remote.optLong("opened")) ?: 0
                    val complete = remote != null && field.values.keys.all(remote::has)
                    val localValue = field.values.keys.joinToString("\u0000") { local.optString(it) }
                    val remoteValue = field.values.keys.joinToString("\u0000") { remote?.optString(it).orEmpty() }
                    if (complete && incoming > 0 && (incoming > clock || (incoming == clock && remoteValue > localValue))) {
                        checkNotNull(remote)
                        val values = ContentValues()
                        for ((json, column) in field.values) {
                            when (json) {
                                "fav" -> { val value = remote.optBoolean(json); values.put(column, if (value) 1 else 0); local.put(json, value) }
                                "zoom" -> { val value = remote.optDouble(json, 1.0).let { if (it.isFinite()) it.coerceIn(1.0, 16.0) else 1.0 }; values.put(column, value); local.put(json, value) }
                                "opened" -> { val value = remote.optLong(json).coerceAtLeast(0); values.put(column, value); local.put(json, value) }
                                "page", "view" -> { val value = remote.optInt(json).coerceAtLeast(if (json == "page") 0 else -1); values.put(column, value); local.put(json, value) }
                                else -> { val value = remote.optString(json); values.put(column, value); local.put(json, value) }
                            }
                        }
                        values.put(field.clock, incoming)
                        db.update("files", values, "path=?", arrayOf(path))
                        local.put(field.clock, incoming)
                    } else local.put(field.clock, clock)
                }
            }
            val events = remote?.optJSONArray("markEvents") ?: remote?.optJSONArray("marks")
            for (i in 0 until (events?.length() ?: 0)) {
                val item = events?.optJSONObject(i) ?: continue
                val page = item.optInt("page", -1)
                if (page < 0) continue
                val label = item.optString("label")
                val changed = item.optLong("changed", item.optLong("created")).coerceAtLeast(0)
                val deleted = item.optBoolean("deleted")
                val current = bookmarkEvent(db, path, page, label)
                if (current == null || changed > current.first || (changed == current.first && deleted && !current.second)) {
                    writeBookmarkEvent(db, path, page, label, changed, deleted)
                }
            }
            val active = JSONArray()
            val changes = JSONArray()
            db.rawQuery("SELECT page,label,changed,deleted FROM bookmark_changes WHERE path=? ORDER BY page,label", arrayOf(path)).use { c ->
                while (c.moveToNext()) {
                    val item = JSONObject().put("page", c.getInt(0)).put("label", c.getString(1)).put("created", c.getLong(2))
                    if (c.getInt(3) == 0) active.put(JSONObject(item.toString()))
                    changes.put(item.put("changed", c.getLong(2)).put("deleted", c.getInt(3) != 0))
                }
            }
            local.put("marks", active).put("markEvents", changes)
            db.setTransactionSuccessful()
            return local.takeIf { active.length() > 0 || changes.length() > 0 || readingFields.any { field -> it.optLong(field.clock) > 0 } }
        } finally { db.endTransaction() }
    }

    // Bookmarks
    fun bookmarks(path: String): List<Bookmark> {
        val out = ArrayList<Bookmark>()
        readableDatabase.rawQuery("SELECT id,path,page,label,created FROM bookmarks WHERE path=? ORDER BY page", arrayOf(path)).use { c ->
            while (c.moveToNext()) out.add(Bookmark(c.getLong(0), c.getString(1), c.getInt(2), c.getString(3) ?: "", c.getLong(4)))
        }
        return out
    }

    fun allBookmarks(): List<Bookmark> {
        val out = ArrayList<Bookmark>()
        readableDatabase.rawQuery("SELECT id,path,page,label,created FROM bookmarks ORDER BY path, page", null).use { c ->
            while (c.moveToNext()) out.add(Bookmark(c.getLong(0), c.getString(1), c.getInt(2), c.getString(3) ?: "", c.getLong(4)))
        }
        return out
    }

    private fun bookmarkEvent(db: SQLiteDatabase, path: String, page: Int, label: String): Pair<Long, Boolean>? =
        db.rawQuery("SELECT changed,deleted FROM bookmark_changes WHERE path=? AND page=? AND label=?", arrayOf(path, page.toString(), label)).use { c ->
            if (c.moveToFirst()) c.getLong(0) to (c.getInt(1) != 0) else null
        }

    private fun writeBookmarkEvent(db: SQLiteDatabase, path: String, page: Int, label: String, changed: Long, deleted: Boolean) {
        db.execSQL("INSERT OR REPLACE INTO bookmark_changes(path,page,label,changed,deleted) VALUES(?,?,?,?,?)",
            arrayOf(path, page, label, changed, if (deleted) 1 else 0))
        val args = arrayOf(path, page.toString(), label)
        if (deleted) db.delete("bookmarks", "path=? AND page=? AND COALESCE(label,'')=?", args)
        else if (!db.rawQuery("SELECT 1 FROM bookmarks WHERE path=? AND page=? AND COALESCE(label,'')=? LIMIT 1", args).use { it.moveToFirst() }) {
            db.execSQL("INSERT INTO bookmarks(path,page,label,created) VALUES(?,?,?,?)", arrayOf(path, page, label, changed))
        }
    }

    private fun bookmarkTransaction(block: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try { block(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    fun addBookmark(path: String, page: Int, label: String, created: Long = System.currentTimeMillis()) = bookmarkTransaction { db ->
        val old = bookmarkEvent(db, path, page, label)
        if (old?.second != false) writeBookmarkEvent(db, path, page, label, maxOf(created, (old?.first ?: -1) + 1), false)
    }

    fun deleteBookmark(id: Long) = bookmarkTransaction { db ->
        val entry = db.rawQuery("SELECT path,page,COALESCE(label,'') FROM bookmarks WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) Triple(c.getString(0), c.getInt(1), c.getString(2)) else null
        }
        entry?.let { (path, page, label) -> deleteMark(db, path, page, label) }
    }

    private fun deleteMark(db: SQLiteDatabase, path: String, page: Int, label: String) {
        val old = bookmarkEvent(db, path, page, label)
        writeBookmarkEvent(db, path, page, label, maxOf(System.currentTimeMillis(), (old?.first ?: -1) + 1), true)
    }

    fun deleteBookmarkAt(path: String, page: Int) = bookmarkTransaction { db ->
        bookmarks(path).filter { it.page == page }.forEach { deleteMark(db, path, it.page, it.label) }
    }
    fun clearBookmarks(path: String) = bookmarkTransaction { db ->
        bookmarks(path).forEach { deleteMark(db, path, it.page, it.label) }
    }

    // Collections
    fun collections(): List<Collection> {
        val out = ArrayList<Collection>()
        readableDatabase.rawQuery(
            "SELECT c.id, c.name, (SELECT COUNT(*) FROM collection_files f JOIN files p ON p.path=f.path WHERE f.cid=c.id AND p.source IN ('phone','drive')) FROM collections c ORDER BY c.name COLLATE NOCASE", null
        ).use { c -> while (c.moveToNext()) out.add(Collection(c.getLong(0), c.getString(1), c.getInt(2))) }
        return out
    }

    fun addCollection(name: String): Long =
        writableDatabase.insertWithOnConflict("collections", null, ContentValues().apply { put("name", name) }, SQLiteDatabase.CONFLICT_IGNORE)

    fun deleteCollection(id: Long) {
        writableDatabase.delete("collections", "id=?", arrayOf(id.toString()))
        writableDatabase.delete("collection_files", "cid=?", arrayOf(id.toString()))
    }

    fun collectionFiles(id: Long): List<PdfFile> =
        query("source IN ('phone','drive') AND path IN (SELECT path FROM collection_files WHERE cid=?)", arrayOf(id.toString()))

    fun collectionsOf(path: String): Set<Long> {
        val out = HashSet<Long>()
        readableDatabase.rawQuery("SELECT cid FROM collection_files WHERE path=?", arrayOf(path)).use { c -> while (c.moveToNext()) out.add(c.getLong(0)) }
        return out
    }

    fun setInCollection(id: Long, path: String, member: Boolean) {
        if (member) writableDatabase.insertWithOnConflict("collection_files", null, ContentValues().apply { put("cid", id); put("path", path) }, SQLiteDatabase.CONFLICT_IGNORE)
        else writableDatabase.delete("collection_files", "cid=? AND path=?", arrayOf(id.toString(), path))
    }

    // Full-text index
    fun clearSearchIndex() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("pagetext", null, null)
            db.execSQL("UPDATE files SET indexed=0")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun indexPages(path: String, pages: List<Pair<Int, String>>, expectedMtime: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val current = file(path)
            if (current == null || current.source != "phone" || current.mtime != expectedMtime) return
            db.delete("pagetext", "path=?", arrayOf(path))
            val st = db.compileStatement("INSERT INTO pagetext(path,page,body) VALUES(?,?,?)")
            for ((page, body) in pages) {
                if (body.isBlank()) continue
                st.bindString(1, path); st.bindLong(2, page.toLong()); st.bindString(3, body); st.executeInsert(); st.clearBindings()
            }
            db.update("files", ContentValues().apply { put("indexed", 1) }, "path=?", arrayOf(path))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun searchText(query: String, limit: Int = 150): List<TextHit> {
        val terms = query.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return emptyList()
        val match = terms.joinToString(" ") { "$it*" }
        val out = ArrayList<TextHit>()
        try {
            readableDatabase.rawQuery(
                "SELECT t.path, t.page, snippet(pagetext, '', '', '…', -1, 14), f.name FROM pagetext t JOIN files f ON f.path=t.path " +
                    "WHERE pagetext MATCH ? AND f.source IN ('phone','drive') LIMIT $limit", arrayOf(match)
            ).use { c ->
                while (c.moveToNext()) out.add(TextHit(c.getString(0), c.getString(3), c.getInt(1), c.getString(2).replace('\n', ' ')))
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun indexedCount(): Pair<Int, Int> {
        readableDatabase.rawQuery("SELECT SUM(indexed), COUNT(*) FROM files WHERE source='phone'", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) to c.getInt(1) else 0 to 0
        }
    }
}
