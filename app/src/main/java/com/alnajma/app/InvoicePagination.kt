package com.alnajma.app

/** Splits measured invoice rows into page ranges without separating a row. */
internal fun paginateInvoiceRows(
    rowHeights: List<Float>,
    maxRowsPerPage: Int = 18,
    maxBodyHeight: Float = 430f
): List<IntRange> {
    require(maxRowsPerPage > 0)
    require(maxBodyHeight > 0f)
    if (rowHeights.isEmpty()) return emptyList()

    val pages = mutableListOf<IntRange>()
    var start = 0
    while (start < rowHeights.size) {
        var end = start
        var height = 0f
        while (end < rowHeights.size && end - start < maxRowsPerPage) {
            val next = rowHeights[end].coerceAtLeast(23f)
            if (end > start && height + next > maxBodyHeight) break
            height += next
            end++
        }
        pages += start until end
        start = end
    }
    return pages
}
