package com.alnajma.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InvoicePaginationTest {
    @Test fun requestedInvoiceSizesFitAcrossPages() {
        val expectedPages = mapOf(1 to 1, 7 to 1, 28 to 2, 50 to 3)
        expectedPages.forEach { (count, pageCount) ->
            val ranges = paginateInvoiceRows(List(count) { 23f })
            assertEquals("$count items", pageCount, ranges.size)
            assertEquals((0 until count).toList(), ranges.flatMap { it.toList() })
        }
    }

    @Test fun wrappedRowsConsumePageHeightAndNeverOverlapFollowingRows() {
        val heights = listOf(23f, 70f, 23f, 115f, 23f, 23f, 150f, 23f, 23f, 23f)
        val ranges = paginateInvoiceRows(heights, maxRowsPerPage = 18, maxBodyHeight = 230f)
        assertTrue(ranges.size > 1)
        assertEquals((0 until heights.size).toList(), ranges.flatMap { it.toList() })
        ranges.forEach { range ->
            val height = range.sumOf { heights[it].coerceAtLeast(23f).toDouble() }
            assertTrue("page rows fit the height budget", height <= 230f || range.count() == 1)
        }
    }
}
