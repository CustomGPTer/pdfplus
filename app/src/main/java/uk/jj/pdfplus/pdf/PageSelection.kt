package uk.jj.pdfplus.pdf

internal object PageSelection {
    fun parse(value: String, count: Int): List<Int> {
        require(count > 0) { "The PDF has no pages" }
        if (value.isBlank()) return (0 until count).toList()
        val selected = sortedSetOf<Int>()
        for (part in value.split(',')) {
            val bounds = part.trim().split('-')
            val start = bounds.first().trim().toIntOrNull()
            val end = bounds.last().trim().toIntOrNull()
            require(bounds.size in 1..2 && start != null && end != null && start in 1..count && end in start..count) {
                "Enter pages from 1 to $count, for example 1, 3-5."
            }
            for (page in start..end) selected.add(page - 1)
        }
        return selected.toList()
    }
}
