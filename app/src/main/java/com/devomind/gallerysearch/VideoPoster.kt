package com.devomind.gallerysearch

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.data.DataFetcher
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.signature.ObjectKey
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A video whose poster frame Glide should decode for a tile or a viewer page.
 *
 * A separate model class rather than the bare [Uri] on purpose: it gives video posters their own
 * engine cache entries and their own loader, so a poster is never confused with the photo at the
 * same URI. The frame itself is chosen by [VideoFrameSelection]; this file only turns that choice
 * into a Bitmap and hands it to Glide.
 */
data class VideoPoster(val uri: Uri)

/** Glide entry point for [VideoPoster]. Decodes on Glide's source executor, off the main thread. */
class VideoPosterLoader(private val context: Context) : ModelLoader<VideoPoster, Bitmap> {

    override fun buildLoadData(
        model: VideoPoster,
        width: Int,
        height: Int,
        options: Options
    ): ModelLoader.LoadData<Bitmap> = ModelLoader.LoadData(
        ObjectKey(model),
        VideoPosterFetcher(context.applicationContext, model.uri, width, height)
    )

    override fun handles(model: VideoPoster): Boolean = true

    class Factory(private val context: Context) : ModelLoaderFactory<VideoPoster, Bitmap> {
        override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<VideoPoster, Bitmap> =
            VideoPosterLoader(context)

        override fun teardown() = Unit
    }
}

private class VideoPosterFetcher(
    private val context: Context,
    private val uri: Uri,
    private val targetWidth: Int,
    private val targetHeight: Int
) : DataFetcher<Bitmap> {

    @Volatile
    private var cancelled = false

    override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in Bitmap>) {
        val bitmap = try {
            VideoPosterDecoder.decode(context, uri, targetWidth, targetHeight) { cancelled }
        } catch (error: Exception) {
            if (!cancelled) callback.onLoadFailed(error)
            return
        }
        if (bitmap == null) {
            if (!cancelled) callback.onLoadFailed(IOException("No readable video frame for $uri"))
            return
        }
        if (cancelled) {
            bitmap.recycle()
            return
        }
        callback.onDataReady(bitmap)
    }

    override fun cleanup() = Unit

    override fun cancel() {
        cancelled = true
    }

    override fun getDataClass(): Class<Bitmap> = Bitmap::class.java

    override fun getDataSource(): DataSource = DataSource.LOCAL
}

/**
 * Decodes the representative still of a video: a frame a little way in, moving on to later frames
 * when that one is black.
 *
 * Also used by the Safe, which needs the same choice as a JPEG rather than as a Glide request.
 */
internal object VideoPosterDecoder {

    /**
     * Poster for a video the app can read straight from its URI.
     */
    fun decode(
        context: Context,
        uri: Uri,
        targetWidth: Int,
        targetHeight: Int,
        isCancelled: () -> Boolean = { false }
    ): Bitmap? = withRetriever(targetWidth, targetHeight, isCancelled) {
        it.setDataSource(context, uri)
    }

    /** Poster for a video that only exists as a file, e.g. an entry decrypted out of the vault. */
    fun decodeFile(
        path: String,
        targetWidth: Int,
        targetHeight: Int,
        isCancelled: () -> Boolean = { false }
    ): Bitmap? = withRetriever(targetWidth, targetHeight, isCancelled) {
        it.setDataSource(path)
    }

    private fun withRetriever(
        targetWidth: Int,
        targetHeight: Int,
        isCancelled: () -> Boolean,
        attach: (MediaMetadataRetriever) -> Unit
    ): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            attach(retriever)
            selectFrame(retriever, targetWidth, targetHeight, isCancelled)
        } catch (error: Exception) {
            null
        } finally {
            release(retriever)
        }
    }

    /**
     * Walks the candidate timestamps until one is not black. Keyframes are cheap, so they are tried
     * first; only when every one of them is dark is one exact (non-keyframe) decode paid for. If the
     * video is genuinely dark, the brightest frame seen is returned rather than nothing.
     */
    private fun selectFrame(
        retriever: MediaMetadataRetriever,
        targetWidth: Int,
        targetHeight: Int,
        isCancelled: () -> Boolean
    ): Bitmap? {
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L
        var width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toIntOrNull() ?: 0
        var height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toIntOrNull() ?: 0
        // The retriever returns the frame already turned upright, so the decode size must be
        // computed in display orientation — the same swap Glide's own video decoder performs.
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            ?.toIntOrNull() ?: 0
        if (rotation == 90 || rotation == 270) {
            val swapped = width
            width = height
            height = swapped
        }

        val source = FrameSource(retriever, width, height, targetWidth, targetHeight)
        val candidates = VideoFrameSelection.candidateTimesUs(durationMs)
        var best: Bitmap? = null
        var bestLuminance = -1

        for (timeUs in candidates) {
            if (isCancelled()) break
            val frame = source.frameAt(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
            val score = score(frame)
            if (!score.black) {
                best?.recycle()
                return frame
            }
            if (score.luminance > bestLuminance) {
                best?.recycle()
                best = frame
                bestLuminance = score.luminance
            } else {
                frame.recycle()
            }
        }

        // A long GOP can pin every sync frame to the same black keyframe at the head of the file.
        // An exact decode is much more expensive than a keyframe, so it only happens once, and
        // only after every cheap candidate has failed.
        val first = candidates.firstOrNull { it >= 0L }
        if (best != null && first != null && !isCancelled()) {
            val exact = source.frameAt(first, MediaMetadataRetriever.OPTION_CLOSEST)
            if (exact != null) {
                val score = score(exact)
                if (!score.black) {
                    best.recycle()
                    return exact
                }
                if (score.luminance > bestLuminance) {
                    best.recycle()
                    best = exact
                } else {
                    exact.recycle()
                }
            }
        }

        if (best == null && !isCancelled()) {
            // No duration or no readable frame at any timestamp: let the platform pick one.
            val representative = try {
                retriever.getFrameAtTime(VideoFrameSelection.REPRESENTATIVE_US)
            } catch (error: Exception) {
                null
            }
            return representative?.let(source::fit)
        }
        return best
    }

    private fun score(frame: Bitmap): FrameScore {
        val sampleWidth = min(frame.width, VideoFrameSelection.SAMPLE_DIM)
        val sampleHeight = min(frame.height, VideoFrameSelection.SAMPLE_DIM)
        if (sampleWidth <= 0 || sampleHeight <= 0) return FrameScore(0, black = true)
        val sample = if (frame.width == sampleWidth && frame.height == sampleHeight) {
            frame
        } else {
            Bitmap.createScaledBitmap(frame, sampleWidth, sampleHeight, true)
        }
        val pixels = IntArray(sampleWidth * sampleHeight)
        sample.getPixels(pixels, 0, sampleWidth, 0, 0, sampleWidth, sampleHeight)
        if (sample !== frame) sample.recycle()
        val luminance = IntArray(pixels.size) { luminanceOf(pixels[it]) }
        return FrameScore(luminance.average().toInt(), VideoFrameSelection.isMostlyBlack(luminance))
    }

    private fun luminanceOf(argb: Int): Int {
        val red = (argb shr 16) and 0xFF
        val green = (argb shr 8) and 0xFF
        val blue = argb and 0xFF
        return (red * 299 + green * 587 + blue * 114) / 1000
    }

    private fun release(retriever: MediaMetadataRetriever) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                retriever.close()
            } else {
                retriever.release()
            }
        } catch (error: Exception) {
            // The retriever is being discarded; a failed close changes nothing.
        }
    }

    private class FrameScore(val luminance: Int, val black: Boolean)

    /**
     * Decodes one timestamp at the size the request will actually draw. Frames are scaled so they
     * cover the target (Glide then center-crops or fit-centers them); decoding any smaller would be
     * upscaled again by the transformation.
     */
    private class FrameSource(
        private val retriever: MediaMetadataRetriever,
        private val videoWidth: Int,
        private val videoHeight: Int,
        private val targetWidth: Int,
        private val targetHeight: Int
    ) {
        private val scaledSize: Pair<Int, Int>? = run {
            if (videoWidth <= 0 || videoHeight <= 0) return@run null
            val width: Int
            val height: Int
            if (targetWidth > 0 && targetHeight > 0) {
                width = targetWidth
                height = targetHeight
            } else {
                width = MAX_ORIGINAL_DIMENSION
                height = MAX_ORIGINAL_DIMENSION
            }
            val scale = max(
                width.toFloat() / videoWidth,
                height.toFloat() / videoHeight
            ).coerceAtMost(1f)
            if (scale >= 1f) return@run null
            (videoWidth * scale).roundToInt().coerceAtLeast(1) to
                (videoHeight * scale).roundToInt().coerceAtLeast(1)
        }

        fun frameAt(timeUs: Long, option: Int): Bitmap? {
            if (scaledSize != null && timeUs >= 0L && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                val (width, height) = scaledSize
                try {
                    retriever.getScaledFrameAtTime(timeUs, option, width, height)
                        ?.let { return it }
                } catch (error: Exception) {
                    // Fall back to a full-size frame below; some codecs refuse scaled decode.
                }
            }
            val frame = try {
                retriever.getFrameAtTime(timeUs, option)
            } catch (error: Exception) {
                null
            } ?: return null
            return fit(frame)
        }

        /** Scales a full-size frame down to the requested size, preserving its aspect ratio. */
        fun fit(frame: Bitmap): Bitmap {
            if (frame.width <= 0 || frame.height <= 0) return frame
            val scale = if (targetWidth > 0 && targetHeight > 0) {
                max(
                    targetWidth.toFloat() / frame.width,
                    targetHeight.toFloat() / frame.height
                )
            } else {
                MAX_ORIGINAL_DIMENSION.toFloat() / max(frame.width, frame.height)
            }
            if (scale >= 1f) return frame
            val width = (frame.width * scale).roundToInt().coerceIn(1, frame.width)
            val height = (frame.height * scale).roundToInt().coerceIn(1, frame.height)
            val scaled = Bitmap.createScaledBitmap(frame, width, height, true)
            if (scaled !== frame) frame.recycle()
            return scaled
        }
    }

    /**
     * Above this, a poster decoded without a target size is pointless for any screen in the app.
     * Only reachable when Glide has no view size yet, which the real call sites always supply.
     */
    private const val MAX_ORIGINAL_DIMENSION = 1600
}
