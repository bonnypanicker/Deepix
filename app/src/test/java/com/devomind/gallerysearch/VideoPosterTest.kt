package com.devomind.gallerysearch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A video's thumbnail must be a frame worth looking at.
 *
 * The tile used to ask for one second in — which is frame 0 for a short clip, and often still the
 * opening keyframe for a long one. Videos that fade in from black, start on a black slate, or open
 * on a dark scene therefore showed a black rectangle with a video badge. The frame picker now walks
 * a handful of moments through the file and takes the first one that is not black, with the
 * platform's representative frame as the last resort.
 */
class VideoPosterTest {

    // ---------------------------------------------------------------- candidate timestamps

    @Test
    fun theFirstLookIsPastTheOpeningButNotDeepIntoTheVideo() {
        val candidates = VideoFrameSelection.candidateTimesUs(60_000L)
        // 10% of a minute is six seconds; a poster from the opening seconds is more useful.
        assertEquals(3_000_000L, candidates.first())
    }

    @Test
    fun candidatesSpreadAcrossTheWholeVideo() {
        val candidates = VideoFrameSelection.candidateTimesUs(60_000L)
        assertTrue("the middle of the video is a candidate", 30_000_000L in candidates)
        assertTrue("a later moment is a candidate", 45_000_000L in candidates)
        assertTrue("the start is kept as the last resort", 0L in candidates)
    }

    @Test
    fun aShortClipStillGetsSeveralUsableMoments() {
        val candidates = VideoFrameSelection.candidateTimesUs(2_000L)
        assertTrue("nothing outside the clip", candidates.all { it in 0L until 2_000_000L })
        assertEquals(400_000L, candidates.first())
        assertTrue(500_000L in candidates)
        assertTrue(700_000L in candidates)
        assertTrue(1_000_000L in candidates)
        assertTrue(1_500_000L in candidates)
    }

    @Test
    fun aClipShorterThanTheFloorIsClampedInsideItself() {
        val candidates = VideoFrameSelection.candidateTimesUs(300L)
        assertTrue(candidates.all { it in 0L until 300_000L })
        assertEquals(299_999L, candidates.first())
    }

    @Test
    fun candidatesNeverRepeat() {
        for (duration in listOf(1L, 300L, 2_000L, 60_000L, 3_600_000L)) {
            val candidates = VideoFrameSelection.candidateTimesUs(duration)
            assertEquals(
                "duplicates for ${duration}ms",
                candidates.size,
                candidates.toSet().size
            )
        }
    }

    @Test
    fun anUnreadableDurationAsksThePlatformForTheRepresentativeFrame() {
        assertEquals(
            listOf(VideoFrameSelection.REPRESENTATIVE_US),
            VideoFrameSelection.candidateTimesUs(0L)
        )
    }

    // ---------------------------------------------------------------- black-frame test

    @Test
    fun anAllBlackFrameIsBlack() {
        assertTrue(VideoFrameSelection.isMostlyBlack(IntArray(1024) { 0 }))
    }

    @Test
    fun oneSmallBrightDetailIsNotEnoughToSaveAFrame() {
        val frame = IntArray(1024)
        frame[512] = 255
        assertTrue(VideoFrameSelection.isMostlyBlack(frame))
    }

    @Test
    fun aFrameWithVisibleContentIsNotBlack() {
        val frame = IntArray(1024) { 40 }
        assertFalse(VideoFrameSelection.isMostlyBlack(frame))
    }

    @Test
    fun letterboxBarsDoNotMakeAFrameBlack() {
        // A 2.39:1 film in a 16:9 frame: a quarter of the samples are black bars, the rest is
        // picture. The old frame was perfectly usable and must not be thrown away.
        val frame = IntArray(1024) { index -> if (index / 32 < 8 || index / 32 >= 24) 0 else 90 }
        assertFalse(VideoFrameSelection.isMostlyBlack(frame))
    }

    @Test
    fun theBlackBarIsAHighThresholdNotAnAverage() {
        // Exactly 98% black still counts as black; 97% does not.
        assertTrue(VideoFrameSelection.isMostlyBlack(IntArray(100) { if (it < 98) 0 else 200 }))
        assertFalse(VideoFrameSelection.isMostlyBlack(IntArray(100) { if (it < 97) 0 else 200 }))
    }

    @Test
    fun anEmptySampleCountsAsBlack() {
        assertTrue(VideoFrameSelection.isMostlyBlack(IntArray(0)))
    }

    // ---------------------------------------------------------------- wiring

    @Test
    fun everyPosterSiteAsksForAVideoPoster() {
        val imageAdapter = source("ImageAdapter.kt")
        assertEquals(
            "both the grid tile and the collage tile load a VideoPoster",
            2,
            Regex("""\.load\(VideoPoster\(item\.uri\)\)""").findAll(imageAdapter).count()
        )
        assertFalse(
            "no site falls back to Glide's fixed-second video frame",
            ".frame(" in imageAdapter || "frameOf(" in imageAdapter
        )

        val viewer = source("MediaPagerAdapter.kt")
        assertTrue(
            "the viewer poster is a chosen frame too",
            ".load(VideoPoster(item.uri))" in viewer
        )
        assertFalse(
            "the viewer must not keep frame zero",
            "frameOf(" in viewer
        )

        val safe = source("SafeCrypto.kt")
        assertTrue(
            "vault thumbnails use the same frame choice",
            "VideoPosterDecoder.decode(context, source" in safe
        )
        assertTrue(
            "vault archive entries use the same frame choice",
            "VideoPosterDecoder.decodeFile(" in safe
        )
    }

    @Test
    fun thePosterLoaderIsRegisteredWithGlide() {
        val module = source("GalleryGlideModule.kt")
        assertTrue("VideoPoster must resolve to a Bitmap loader", "VideoPoster::class.java" in module)
        assertTrue("its loader must be registered", "VideoPosterLoader.Factory(context)" in module)
    }

    @Test
    fun decodeIsScaledAndFallsBackToAnExactFrame() {
        val poster = source("VideoPoster.kt")
        assertTrue(
            "a poster is decoded at the size it will be drawn",
            "getScaledFrameAtTime(" in poster
        )
        assertTrue(
            "a black keyframe is followed by one exact decode",
            "OPTION_CLOSEST)" in poster
        )
        assertTrue(
            "the retriever is always released",
            "retriever.close()" in poster && "retriever.release()" in poster
        )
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
