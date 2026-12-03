package uk.jj.pdfplus

import org.junit.Assert.*
import org.junit.Test
import uk.jj.pdfplus.pdf.PageSelection

class PageSelectionTest {
    @Test fun defaultsAndRanges() {
        assertEquals(listOf(0,1,2), PageSelection.parse("",3))
        assertEquals(listOf(0,2,3,4), PageSelection.parse("3-5, 1, 3",5))
    }
    @Test fun rejectsBadRanges() {
        for (range in listOf("0","3-2","3-","1,","-1","999999999","2-4-5"))
            assertTrue(range, runCatching { PageSelection.parse(range,5) }.isFailure)
    }
}
