package uk.jj.pdfplus

import org.junit.Assert.assertEquals
import org.junit.Test
import uk.jj.pdfplus.pdf.matchingRanges

class WordSearchTest {
    @Test fun caseAndSingleCharacters() {
        assertEquals(listOf(0..0, 1..1), matchingRanges("aA", "a", false, false))
        assertEquals(listOf(1..1), matchingRanges("aA", "A", true, false))
    }
    @Test fun wholeWordAndSupplementaryCharacters() {
        assertEquals(listOf(4..6), matchingRanges("🐈: cat!", "cat", true, true))
        assertEquals(emptyList<IntRange>(), matchingRanges("cat_cat catfish", "cat", false, true))
        assertEquals(emptyList<IntRange>(), matchingRanges("e\u0301", "e", true, true))
    }
    @Test fun emptyAndOverlappingMatches() {
        assertEquals(emptyList<IntRange>(), matchingRanges("abc", "", false, false))
        assertEquals(listOf(0..1, 1..2), matchingRanges("aaa", "aa", true, false))
    }
}
