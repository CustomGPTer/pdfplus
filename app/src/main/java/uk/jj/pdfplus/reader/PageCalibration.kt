package uk.jj.pdfplus.reader

import org.json.JSONObject
import uk.jj.pdfplus.App

/** Object references keep each scale with its sheet through edits and undo. Persist by
 * position after a successful save, because a full PDF rewrite can renumber objects. */
internal class PageCalibration(private val path: String) {
    private val scales = mutableMapOf<Int, String>()
    private var order = emptyList<Int>()
    private var savedOrder = emptyList<Int>()
    private var revision = ""
    private val key = "page-scales:$path"

    fun open(refs: List<Int>, revision: String) {
        this.revision = revision
        order = refs
        savedOrder = refs
        scales.clear()
        val record = runCatching { JSONObject(App.prefs.str(key)) }.getOrNull()
        if (record == null) {
            val legacy = App.prefs.str("scale:$path")
            refs.forEachIndexed { page, ref ->
                App.prefs.str("scale:$path:page:$page", legacy).takeIf { it.isNotEmpty() }?.let { scales[ref] = it }
            }
        } else if (record.optString("revision") == revision) {
            val values = record.optJSONObject("pages")
            refs.forEachIndexed { page, ref ->
                values?.optString(page.toString())?.takeIf { it.isNotEmpty() }?.let { scales[ref] = it }
            }
        } else if ((record.optJSONObject("pages")?.length() ?: 0) > 0) {
            refs.forEach { scales[it] = RECALIBRATE }
        }
        // Establish a revision even for files carrying an old calibration preference.
        if (record != null || scales.isNotEmpty()) persist()
    }

    fun reorder(refs: List<Int>) { order = refs }

    fun recover(refs: List<Int>) {
        val calibrated = scales.isNotEmpty()
        scales.clear()
        if (calibrated) refs.forEach { scales[it] = RECALIBRATE }
        order = refs
    }

    fun saved(before: List<Int>, after: List<Int>, revision: String) {
        val byPage = before.map { scales[it] }
        scales.clear()
        after.forEachIndexed { index, ref -> byPage.getOrNull(index)?.let { scales[ref] = it } }
        order = after
        savedOrder = after
        this.revision = revision
        persist()
    }

    fun get(page: Int): String? = order.getOrNull(page)?.let(scales::get)

    fun set(page: Int, scale: String) {
        val ref = order.getOrNull(page) ?: return
        scales[ref] = scale
        if (order == savedOrder) persist()
    }

    private fun persist() {
        val values = JSONObject()
        savedOrder.forEachIndexed { page, ref -> scales[ref]?.let { values.put(page.toString(), it) } }
        App.prefs.set(key, JSONObject().put("revision", revision).put("pages", values).toString())
    }

    companion object { const val RECALIBRATE = "recalibrate" }
}
