package uk.jj.pdfplus.pdf

internal fun matchingRanges(text: String, needle: String, caseSensitive: Boolean, wholeWord: Boolean): List<IntRange> {
    if (needle.isEmpty()) return emptyList()
    fun word(cp: Int) = Character.isLetterOrDigit(cp) || cp == '_'.code ||
        Character.getType(cp) in setOf(Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt())
    val hits = mutableListOf<IntRange>()
    var from = 0
    while (from < text.length) {
        val at = text.indexOf(needle, from, ignoreCase = !caseSensitive)
        if (at < 0) break
        val end = at + needle.length
        if (!wholeWord || ((at == 0 || !word(text.codePointBefore(at))) && (end == text.length || !word(text.codePointAt(end))))) hits += at until end
        from = at + Character.charCount(text.codePointAt(at))
    }
    return hits
}
