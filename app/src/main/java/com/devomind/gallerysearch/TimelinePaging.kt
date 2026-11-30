package com.devomind.gallerysearch

/**
 * Page boundaries for the paged browse timelines (sections, album details, folder details).
 *
 * Kept out of [MainActivity] so the boundary rules are testable without a device: the activity
 * only supplies the day key. Sizes are in source items, not cells; rows and headers are derived
 * by the caller.
 */
internal object TimelinePaging {
    /** Items shown by a fresh listing, before the day-boundary extension. */
    const val PAGE_SIZE = 120

    /** How far a single page may stretch to finish the day it ends on. */
    const val PAGE_MAX = 320

    /**
     * End index (exclusive) of the page starting at [from].
     *
     * Date-ordered listings extend past the nominal page size until the day changes, so a
     * justified row never gets split across two pages. Headerless orders take the plain slice.
     */
    fun endWithin(
        size: Int,
        from: Int,
        dateOrdered: Boolean,
        dayOf: (Int) -> String
    ): Int {
        if (from >= size) return size
        var end = minOf(from + PAGE_SIZE, size)
        if (!dateOrdered) return end
        if (end in (from + 1) until size) {
            val boundaryDay = dayOf(end - 1)
            while (end < size && (end - from) < PAGE_MAX && dayOf(end) == boundaryDay) {
                end++
            }
        }
        return end
    }

    /**
     * End index (exclusive) that keeps paging until at least [target] items are covered.
     *
     * Used when a listing is rebuilt in place: the user may already have scrolled through several
     * pages, and keeping the viewport is only possible if the rows they are looking at still
     * exist. A fresh listing passes its single page end instead.
     */
    fun coveringEnd(
        size: Int,
        target: Int,
        dateOrdered: Boolean,
        dayOf: (Int) -> String
    ): Int {
        if (size <= 0) return 0
        var end = endWithin(size, 0, dateOrdered, dayOf)
        val wanted = target.coerceAtMost(size)
        while (end < wanted) {
            val next = endWithin(size, end, dateOrdered, dayOf)
            if (next <= end) break
            end = next
        }
        return end
    }
}
