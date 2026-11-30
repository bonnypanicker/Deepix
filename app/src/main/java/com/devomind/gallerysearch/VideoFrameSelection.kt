package com.devomind.gallerysearch

/**
 * Which still of a video stands for it, and whether that still is dark enough to be mistaken for
 * an empty tile.
 *
 * Picking frame 0 — or the first second, which is often still the opening keyframe — gives a black
 * thumbnail for videos that fade in from black, start on a black slate, or open with a dark scene.
 * The rule here is the one galleries settle on: look at a frame a little way in, and if that frame
 * is black, step to the next plausible moment instead of drawing the black one.
 *
 * Pure and device-free on purpose: both halves are unit-tested without a decoder.
 */
internal object VideoFrameSelection {

    /** MediaMetadataRetriever's "whatever frame you consider representative" time. */
    const val REPRESENTATIVE_US = -1L

    /** Luminance (0..255) at or below this counts as a black pixel. */
    const val BLACK_LUMINANCE = 20

    /** A frame is black when at least this share of its sampled pixels are black pixels. */
    const val BLACK_PERCENT = 98

    /** Each frame is ranked on a grid this wide/tall, never on its full pixel count. */
    const val SAMPLE_DIM = 32

    /**
     * Moments to try, as a share of the duration. The first is where a representative frame is
     * most likely to be: a little way past the opening. The rest spread outwards so a black
     * keyframe early in the file cannot hide the whole video.
     */
    private val FRACTIONS = doubleArrayOf(0.10, 0.25, 0.50, 0.05, 0.75, 0.35)

    /** Opening frames are not useful for a poster; start no earlier than this. */
    private const val EARLY_FLOOR_US = 400_000L

    /** Beyond a few seconds, "10% in" is just an arbitrary later frame; cap it. */
    private const val EARLY_CAP_US = 3_000_000L

    /**
     * Timestamps to try in order, in microseconds. Frame 0 is always last: it is the one that
     * caused the black tile, but a video whose every other candidate is unreadable still deserves
     * a picture.
     */
    fun candidateTimesUs(durationMs: Long): List<Long> {
        if (durationMs <= 0L) return listOf(REPRESENTATIVE_US)
        val durationUs = durationMs * 1000L
        if (durationUs <= 1L) return listOf(0L)
        val seen = LinkedHashSet<Long>()
        for (fraction in FRACTIONS) {
            var timeUs = (durationUs * fraction).toLong()
            if (fraction <= 0.25) {
                timeUs = timeUs.coerceIn(
                    minOf(EARLY_FLOOR_US, durationUs),
                    minOf(EARLY_CAP_US, durationUs)
                )
            }
            seen += timeUs.coerceIn(0L, durationUs - 1L)
        }
        seen += 0L
        return seen.toList()
    }

    /**
     * True when almost every sampled pixel is black. The 98% bar leaves room for a letterboxed
     * video (black bars are a fifth of the frame) and for a tiny bright detail on a black slate —
     * neither makes a useful thumbnail, but a night scene with a few visible highlights does.
     */
    fun isMostlyBlack(luminance: IntArray): Boolean {
        if (luminance.isEmpty()) return true
        val dark = luminance.count { it <= BLACK_LUMINANCE }
        return dark * 100 >= luminance.size * BLACK_PERCENT
    }
}
