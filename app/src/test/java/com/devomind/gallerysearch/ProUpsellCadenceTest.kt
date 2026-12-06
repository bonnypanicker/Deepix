package com.devomind.gallerysearch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ProUpsellCadenceTest {

    @Test
    fun theCardWaitsForTheThirdOpen() {
        assertEquals(3, ProUpsellCadence.EVERY_NTH_OPEN)
    }

    @Test
    fun itShowsOnEveryThirdOpenOnly() {
        val shown = (1..9).filter { ProUpsellCadence.shouldShow(it) }
        assertEquals(listOf(3, 6, 9), shown)
    }

    @Test
    fun itNeverShowsOnTheFirstOrSecondOpen() {
        assertFalse(ProUpsellCadence.shouldShow(0))
        assertFalse(ProUpsellCadence.shouldShow(1))
        assertFalse(ProUpsellCadence.shouldShow(2))
    }
}
