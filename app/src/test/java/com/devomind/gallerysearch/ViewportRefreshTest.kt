package com.devomind.gallerysearch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A refresh of the listing already on screen must not throw the viewport back to the first item.
 *
 * The symptom was intermittent because it depended on timing: the jump happened when a background
 * refresh (a MediaStore change, a finished index pass, an edit made in the viewer) rebuilt the
 * listing while the user was already scrolled deep, and only that rebuild reset the grid. The
 * existing scroll-revision guard covered "the user scrolled *during* the build", not "the user had
 * already scrolled before the build began".
 *
 * The rules now are: a rebuild of the same listing diffs its rows in place and keeps every page the
 * user had loaded; a different section, album, folder, query or sort still starts at the top.
 */
class ViewportRefreshTest {

    private val main = source("MainActivity.kt")

    // ------------------------------------------------------------------ page boundaries

    @Test
    fun aHeaderlessListingTakesAFixedSlice() {
        assertEquals(120, TimelinePaging.endWithin(1000, 0, false) { "" })
        assertEquals(1000, TimelinePaging.endWithin(1000, 900, false) { "" })
        assertEquals(50, TimelinePaging.endWithin(50, 0, false) { "" })
        assertEquals(20, TimelinePaging.endWithin(20, 20, false) { "" })
    }

    @Test
    fun aDateOrderedPageFinishesTheDayItEndsOn() {
        // Days of 50: the nominal 120-item page ends inside day 2, so it stretches to 150.
        val end = TimelinePaging.endWithin(400, 0, true) { (it / 50).toString() }
        assertEquals(150, end)
    }

    @Test
    fun onePageNeverStretchesPastTheMaximum() {
        assertEquals(TimelinePaging.PAGE_MAX, TimelinePaging.endWithin(1000, 0, true) { "same-day" })
    }

    @Test
    fun coveringEndRebuildsTheRowsTheUserHadAlreadyPagedTo() {
        // 320 + 320: the refresh must not truncate the listing to a single first page.
        val end = TimelinePaging.coveringEnd(1000, 500, true) { "same-day" }
        assertEquals(640, end)
    }

    @Test
    fun coveringEndStopsAtTheEndOfTheList() {
        assertEquals(200, TimelinePaging.coveringEnd(200, 5000, true) { "same-day" })
        assertEquals(0, TimelinePaging.coveringEnd(0, 10, true) { "same-day" })
    }

    @Test
    fun coveringEndNeverShowsFewerRowsThanAFreshPage() {
        assertEquals(150, TimelinePaging.coveringEnd(1000, 10, true) { (it / 50).toString() })
        assertEquals(360, TimelinePaging.coveringEnd(1000, 300, false) { "" })
    }

    // ------------------------------------------------------------------ render wiring

    @Test
    fun aRefreshOfTheListingOnScreenDiffsInsteadOfResetting() {
        val render = main
            .substringAfter("private fun renderPagedTimeline(")
            .substringBefore("private class FirstPage")
        assertTrue(
            "a new listing can only be told apart from a refresh by its context",
            "keepViewport && pagedContext == contextKey && adapter.itemCount > 0" in render
        )
        assertTrue(
            "the refresh rebuilds the rows already loaded",
            "pageEndCovering(sorted, displayedBeforeRefresh, sortOption.dateOrdered)" in render
        )
        val branch = render.substringAfter("val newCells =")
        val updateAt = branch.indexOf("adapter.updateCells(newCells)")
        val resetAt = branch.indexOf("resetGridToTop(scrollRevisionAtRenderStart)")
        assertTrue("the refresh path diffs the rows", updateAt in 0 until resetAt)
    }

    @Test
    fun backgroundRefreshesAskForTheViewportToBeKept() {
        val refresh = main
            .substringAfter("private fun refreshVisibleItems(")
            .substringBefore("private fun deleteUris(")
        assertTrue(
            "a media refresh re-renders the current listing in place",
            "renderCurrentState(keepViewport = true)" in refresh
        )
        assertTrue(
            "and re-runs the current search instead of clearing its presentation",
            "submitSearch(liveRefresh = true)" in refresh
        )
    }

    @Test
    fun aProgressiveSearchPassKeepsTheDrilledInGrid() {
        val render = main
            .substringAfter("private suspend fun renderSearchResults(")
            .substringBefore("private fun showSearchLanding")
        val branch = render
            .substringAfter("if (preserveSelection && selectedSection != null && !searchLandingVisible)")
            .substringBefore("if (imageSearchActive)")
        assertTrue(
            "the section on screen is diffed under the user",
            "preserveViewport = true" in branch
        )
        assertTrue(
            "and keeps the pages they had loaded",
            "previouslyDisplayed = previouslyDisplayedCount" in branch
        )
        assertTrue("the branch must not reset to the top", "resetGridToTop" !in branch)
    }

    private fun source(file: String): String =
        File(moduleDir(), "src/main/java/com/devomind/gallerysearch/$file").readText()
            .replace("\r\n", "\n")

    private fun moduleDir(): File {
        val from = File(System.getProperty("user.dir") ?: ".")
        return listOf(from, File(from, "app")).firstOrNull {
            File(it, "src/main/java/com/devomind/gallerysearch/MainActivity.kt").isFile
        } ?: throw AssertionError("could not find the app module starting from $from")
    }
}
