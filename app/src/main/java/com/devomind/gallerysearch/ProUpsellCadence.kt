package com.devomind.gallerysearch

/**
 * How often a Pro card may interrupt a screen the user opened for something else.
 *
 * Every third open is a nudge; every open is a toll booth. The first card is the third visit, and a
 * user who ignores it gets the same gap before the next one rather than a reminder on every return.
 */
object ProUpsellCadence {
    const val EVERY_NTH_OPEN = 3

    fun shouldShow(openNumber: Int): Boolean = openNumber > 0 && openNumber % EVERY_NTH_OPEN == 0
}
