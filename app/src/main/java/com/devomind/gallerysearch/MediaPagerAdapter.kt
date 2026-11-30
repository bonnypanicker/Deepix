package com.devomind.gallerysearch

import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.devomind.gallerysearch.databinding.ItemViewerPageBinding
import java.util.Locale

class MediaPagerAdapter(
    private val items: List<GalleryRepository.MediaItem>,
    private val initialPosition: Int,
    private val initialTransitionName: String?,
    initialTransitionPreview: Drawable?,
    private val onInitialImageLoaded: () -> Unit,
    private val onMediaTap: () -> Unit,
    private val onMediaLongClick: () -> Unit = {},
    private val onVideoCompleted: () -> Unit = {},
    private val onScrubbingChanged: (Boolean) -> Unit = {},
    private val onPlayStateChanged: (Int, Boolean) -> Unit = { _, _ -> }
) : RecyclerView.Adapter<MediaPagerAdapter.PageViewHolder>() {

    // All live players, keyed by adapter position. Lets onDestroy release off-screen holders
    // that RecyclerView is caching but never handed back via onViewRecycled.
    private val activePlayers = SparseArray<ExoPlayer>()

    // Mute is a session-wide preference: muting one video keeps subsequent videos muted too.
    private var sessionMuted = false
    private var initialTransitionPreview: Drawable? = initialTransitionPreview

    // ViewPager2 can select a prefetched page before its holder is attached. Keeping selection in
    // the adapter makes a later video bind inherit the correct autoplay state.
    private var primaryPosition = initialPosition

    private object ReloadPayload

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
        val binding = ItemViewerPageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return PageViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PageViewHolder, position: Int) {
        val item = items[position]
        val isInitial = position == initialPosition
        val transitionName = if (isInitial) initialTransitionName else "media_${item.uri}"
        holder.bind(item, position, transitionName, isInitial && initialTransitionName != null)
    }

    override fun onBindViewHolder(holder: PageViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(ReloadPayload)) {
            holder.reload(items[position], position)
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    /**
     * Re-binds [position] even though its item (and Uri) is unchanged, so an in-place rewrite of the
     * file behind it is decoded again. A plain notifyItemChanged would be swallowed by the bind
     * guard that skips work for the same Uri.
     */
    fun refresh(position: Int) {
        if (position !in items.indices) return
        notifyItemChanged(position, ReloadPayload)
    }

    override fun onViewRecycled(holder: PageViewHolder) {
        holder.cleanup()
    }

    /** Releases every tracked player. Call from the host activity's onDestroy. */
    fun releaseAll() {
        for (i in 0 until activePlayers.size()) {
            activePlayers.valueAt(i).release()
        }
        activePlayers.clear()
    }

    fun setPrimaryPosition(position: Int) {
        primaryPosition = position
        for (i in 0 until activePlayers.size()) {
            val player = activePlayers.valueAt(i)
            if (activePlayers.keyAt(i) == position) player.play() else player.pause()
        }
    }

    inner class PageViewHolder(val binding: ItemViewerPageBinding) : RecyclerView.ViewHolder(binding.root) {
        var player: ExoPlayer? = null
        private var boundUri: Uri? = null
        private var boundTransitionName: String? = null
        private var boundItem: GalleryRepository.MediaItem? = null
        private var boundPosition: Int = -1
        private var userScrubbing = false
        private var imageScaleInitialized = false

        private val progressHandler = Handler(Looper.getMainLooper())
        private val progressRunnable = object : Runnable {
            override fun run() {
                val p = player ?: return
                val duration = p.duration
                if (duration > 0L && !userScrubbing) {
                    val pos = p.currentPosition.coerceIn(0L, duration)
                    binding.videoSeekBar.progress = ((pos * 1000L) / duration).toInt()
                    binding.videoElapsed.text = formatTime(pos)
                }
                progressHandler.postDelayed(this, 250L)
            }
        }

        fun bind(
            item: GalleryRepository.MediaItem,
            position: Int,
            transitionName: String?,
            isInitialSharedElement: Boolean
        ) {
            val isVideo = item.mediaType == GalleryRepository.MediaType.Video

            // Guard against RecyclerView/ViewPager2 double-binding the same video into this holder
            // during prefetch — recreating the player would orphan the previous one.
            if (isVideo && player != null && boundUri == item.uri) return
            // The same holds for an image, and the cost of ignoring it is visible: cleanup() clears
            // the loaded drawable, so re-binding the page already on screen paints the black page
            // background until a full-display-size decode lands. A different transition name means a
            // different shared-element contract, so that rebind still runs.
            if (!isVideo && boundUri == item.uri && boundTransitionName == transitionName) return

            cleanup()
            boundUri = item.uri
            boundTransitionName = transitionName
            boundItem = item
            boundPosition = position

            binding.photoView.setOnClickListener { onMediaTap() }
            binding.photoView.setOnLongClickListener {
                onMediaLongClick()
                true
            }
            binding.playerView.setOnClickListener { onMediaTap() }
            binding.playerView.setOnLongClickListener {
                onMediaLongClick()
                true
            }

            if (isVideo) {
                bindVideo(item, position, transitionName, isInitialSharedElement)
            } else {
                bindImage(item, transitionName, isInitialSharedElement)
            }
        }

        /**
         * Re-decode this page after the file behind its Uri was rewritten in place. [cleanup] drops
         * the previous frame and player; clearing the bound Uri lets the normal [bind] guards pass.
         */
        fun reload(item: GalleryRepository.MediaItem, position: Int) {
            cleanup()
            bind(item, position, transitionName = "media_${item.uri}", isInitialSharedElement = false)
        }

        /**
         * Re-issue the image load after the page changed size underneath it. The viewer handles a
         * rotation in place, so nothing recreates this holder and its bitmap stays at the decode
         * size the old window asked for. Videos are left alone: restarting playback to re-scale a
         * poster frame is a worse trade than one soft frame.
         */
        fun reloadImageForSizeChange() {
            val item = boundItem ?: return
            if (item.mediaType == GalleryRepository.MediaType.Video) return
            bindImage(item, transitionName = null, isInitialSharedElement = false)
        }

        /**
         * Decode for the space this page actually has rather than for the display: the two stop being
         * the same number as soon as the window is sideways or split, and a rotation handled in place
         * does not recreate the page. An override bigger than the view wastes the decode, a smaller
         * one asks the user to look at a soft image.
         */
        private fun decodeOverridePx(): Pair<Int, Int> {
            val metrics = binding.photoView.resources.displayMetrics
            val width = binding.photoView.width.takeIf { it > 0 } ?: metrics.widthPixels
            val height = binding.photoView.height.takeIf { it > 0 } ?: metrics.heightPixels
            return width to height
        }

        private fun bindImage(
            item: GalleryRepository.MediaItem,
            transitionName: String?,
            isInitialSharedElement: Boolean
        ) {
            binding.playerView.visibility = View.GONE
            binding.videoControls.visibility = View.GONE
            binding.playPauseButton.visibility = View.GONE
            binding.photoView.visibility = View.VISIBLE
            binding.loadingSpinner.visibility = View.VISIBLE
            binding.photoView.resetRotation()
            imageScaleInitialized = false

            if (transitionName != null) {
                ViewCompat.setTransitionName(binding.photoView, transitionName)
            }

            // On a thumbnail launch this is a copy of the image the user just tapped. Draw it
            // before the first frame, then let Glide replace it with the fit-sized resource. This
            // lets the shared-element transition begin at pre-draw rather than after a cold decode.
            val transitionPreview = if (isInitialSharedElement) {
                initialTransitionPreview.also { initialTransitionPreview = null }
            } else {
                null
            }
            if (transitionPreview != null) {
                binding.photoView.setImageDrawable(transitionPreview)
                binding.photoView.doOnPreDraw {
                    if (boundUri == item.uri) onInitialImageLoaded()
                }
            }

            val (overrideWidth, overrideHeight) = decodeOverridePx()
            Glide.with(binding.photoView)
                .load(item.uri)
                .format(DecodeFormat.PREFER_ARGB_8888)
                .error(R.drawable.ic_fluent_image_24_regular)
                .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                .override(overrideWidth, overrideHeight)
                .placeholder(transitionPreview)
                // The full-size decode is the slow part, and a page can arrive before it finishes —
                // the user then sees this view's black background. A tenth-scale decode costs almost
                // nothing and is small enough to survive the memory-cache pressure the full pages
                // cause, so the page always has something legible to show first.
                .thumbnail(0.1f)
                .dontAnimate()
                .fitCenter()
                .listener(object : RequestListener<Drawable> {
                    override fun onLoadFailed(
                        e: GlideException?,
                        model: Any?,
                        target: Target<Drawable>,
                        isFirstResource: Boolean
                    ): Boolean {
                        binding.loadingSpinner.visibility = View.GONE
                        if (isInitialSharedElement) onInitialImageLoaded()
                        return false
                    }

                    override fun onResourceReady(
                        resource: Drawable,
                        model: Any,
                        target: Target<Drawable>?,
                        dataSource: DataSource,
                        isFirstResource: Boolean
                    ): Boolean {
                        binding.loadingSpinner.visibility = View.GONE
                        initializeImageScaleOnce()
                        if (isInitialSharedElement) onInitialImageLoaded()
                        return false
                    }
                })
                .into(binding.photoView)
        }

        private fun bindVideo(
            item: GalleryRepository.MediaItem,
            position: Int,
            transitionName: String?,
            isInitialSharedElement: Boolean
        ) {
            // Keep a real MediaStore frame over the TextureView until the decoder has rendered its
            // first frame. STATE_READY only means decoding can start and otherwise exposes black.
            binding.photoView.visibility = View.VISIBLE
            binding.photoView.resetRotation()
            binding.playerView.visibility = View.VISIBLE
            binding.loadingSpinner.visibility = View.VISIBLE
            binding.videoControls.visibility = View.GONE
            binding.playPauseButton.visibility = View.GONE
            binding.videoSeekBar.progress = 0
            binding.videoElapsed.text = "0:00"
            binding.videoTotal.text = "0:00"
            setupSeekBar()

            binding.playPauseButton.setOnClickListener { togglePlayback() }
            binding.muteButton.setOnClickListener {
                sessionMuted = !sessionMuted
                applyMute()
            }


            if (transitionName != null) {
                ViewCompat.setTransitionName(binding.photoView, transitionName)
            }

            val (overrideWidth, overrideHeight) = decodeOverridePx()
            Glide.with(binding.photoView)
                // The poster is a frame chosen to be representative, not frame 0: a video that
                // fades in from black used to put a black still behind the spinner.
                .load(VideoPoster(item.uri))
                .format(DecodeFormat.PREFER_ARGB_8888)
                // The poster is decoded from the video itself; there is no source stream to cache.
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .override(overrideWidth, overrideHeight)
                .fitCenter()
                .dontAnimate()
                .listener(object : RequestListener<Drawable> {
                    override fun onLoadFailed(
                        e: GlideException?,
                        model: Any?,
                        target: Target<Drawable>,
                        isFirstResource: Boolean
                    ): Boolean {
                        if (boundUri == item.uri && isInitialSharedElement) onInitialImageLoaded()
                        return false
                    }

                    override fun onResourceReady(
                        resource: Drawable,
                        model: Any,
                        target: Target<Drawable>?,
                        dataSource: DataSource,
                        isFirstResource: Boolean
                    ): Boolean {
                        if (boundUri == item.uri && isInitialSharedElement) onInitialImageLoaded()
                        return false
                    }
                })
                .into(binding.photoView)

            val newPlayer = ExoPlayer.Builder(binding.root.context).build()
            newPlayer.apply {
                setMediaItem(Media3Item.fromUri(item.uri))
                repeatMode = Player.REPEAT_MODE_OFF
                playWhenReady = position == primaryPosition
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (player !== newPlayer) return
                        when (playbackState) {
                            Player.STATE_READY -> {
                                updateDurationLabel()
                                updateCenterButton()
                            }
                            Player.STATE_BUFFERING -> {
                                binding.loadingSpinner.visibility = View.VISIBLE
                            }
                            Player.STATE_ENDED -> {
                                stopProgressUpdates()
                                updateCenterButton()
                                onVideoCompleted()
                            }
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (player !== newPlayer) return
                        if (isPlaying) {
                            startProgressUpdates()
                        } else {
                            stopProgressUpdates()
                        }
                        updateCenterButton()
                        onPlayStateChanged(boundPosition, isPlaying)
                    }

                    override fun onRenderedFirstFrame() {
                        if (player !== newPlayer) return
                        binding.photoView.visibility = View.GONE
                        binding.loadingSpinner.visibility = View.GONE
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        if (player !== newPlayer) return
                        binding.loadingSpinner.visibility = View.GONE
                        android.util.Log.w("MediaPagerAdapter", "Video playback failed for ${item.uri}", error)
                        android.widget.Toast.makeText(
                            binding.root.context,
                            "This video cannot be played.",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                })
            }

            player = newPlayer
            activePlayers.put(position, newPlayer)
            // Attach the output surface before prepare; preparing first can render the initial frame
            // without a surface on fast local files and leave the TextureView black.
            binding.playerView.player = newPlayer
            applyMute()
            updateCenterButton()
            newPlayer.prepare()
        }

        private fun setupSeekBar() {
            binding.videoSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val duration = player?.duration ?: 0L
                        if (duration > 0L) {
                            val pos = progress * duration / 1000L
                            binding.videoElapsed.text = formatTime(pos)
                            // Live-scrub so the frame tracks the thumb instead of jumping on release.
                            player?.seekTo(pos)
                        }
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    userScrubbing = true
                    onScrubbingChanged(true)
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val duration = player?.duration ?: 0L
                    if (duration > 0L) {
                        player?.seekTo((seekBar?.progress ?: 0) * duration / 1000L)
                    }
                    userScrubbing = false
                    onScrubbingChanged(false)
                }
            })
        }

        private fun updateDurationLabel() {
            val duration = player?.duration ?: 0L
            if (duration > 0L) {
                binding.videoTotal.text = formatTime(duration)
            }
        }

        private fun startProgressUpdates() {
            progressHandler.removeCallbacks(progressRunnable)
            progressHandler.post(progressRunnable)
        }

        private fun stopProgressUpdates() {
            progressHandler.removeCallbacks(progressRunnable)
        }

        /** Shows the scrubber + center button only for video pages. No-op for images. */
        fun setVideoControlsVisible(visible: Boolean) {
            if (player == null) {
                binding.videoControls.visibility = View.GONE
                binding.playPauseButton.visibility = View.GONE
                return
            }
            binding.videoControls.visibility = if (visible) View.VISIBLE else View.GONE
            binding.playPauseButton.visibility = if (visible) View.VISIBLE else View.GONE
        }

        /** Play / pause, restarting from the beginning if the video had finished. */
        fun togglePlayback() {
            val p = player ?: return
            when {
                p.playbackState == Player.STATE_ENDED -> {
                    p.seekTo(0)
                    p.play()
                }
                p.isPlaying -> p.pause()
                else -> p.play()
            }
        }

        private fun updateCenterButton() {
            val p = player ?: return
            val icon = when {
                p.playbackState == Player.STATE_ENDED -> R.drawable.ic_fluent_replay_24_regular
                p.isPlaying -> R.drawable.ic_fluent_pause_24_regular
                else -> R.drawable.ic_fluent_play_24_regular
            }
            binding.playPauseButton.setImageResource(icon)
            binding.playPauseButton.contentDescription = when {
                p.playbackState == Player.STATE_ENDED -> "Replay"
                p.isPlaying -> "Pause"
                else -> "Play"
            }
        }

        private fun applyMute() {
            player?.volume = if (sessionMuted) 0f else 1f
            binding.muteButton.setImageResource(
                if (sessionMuted) R.drawable.ic_fluent_speaker_mute_24_regular
                else R.drawable.ic_fluent_speaker_2_24_regular
            )
            binding.muteButton.contentDescription = if (sessionMuted) "Unmute" else "Mute"
        }

        fun startPlayback() {
            if (binding.playerView.visibility == View.VISIBLE) {
                player?.play()
            }
        }

        fun pausePlayback() {
            if (binding.playerView.visibility == View.VISIBLE) {
                player?.pause()
            }
        }

        fun stopPlayback() {
            if (binding.playerView.visibility == View.VISIBLE) {
                player?.stop()
            }
        }

        fun isPlaying(): Boolean {
            return player?.isPlaying == true
        }

        fun isZoomed(): Boolean {
            return binding.photoView.visibility == View.VISIBLE && binding.photoView.scale > 1.0f
        }

        /** Restores PhotoView's fitted base scale after a bind or a shared-element hand-off. */
        fun resetPhotoZoomToFit() {
            if (binding.photoView.visibility != View.VISIBLE || binding.photoView.drawable == null) return
            binding.photoView.post {
                if (binding.photoView.visibility == View.VISIBLE && binding.photoView.drawable != null) {
                    runCatching { binding.photoView.setScale(binding.photoView.minimumScale, false) }
                }
            }
        }

        private fun initializeImageScaleOnce() {
            if (imageScaleInitialized) return
            imageScaleInitialized = true
            resetPhotoZoomToFit()
        }

        fun cleanup() {
            stopProgressUpdates()
            userScrubbing = false
            stopPlayback()
            player?.release()
            if (boundPosition >= 0) activePlayers.remove(boundPosition)
            player = null
            boundUri = null
            boundTransitionName = null
            imageScaleInitialized = false
            binding.playerView.player = null
            binding.videoControls.visibility = View.GONE
            binding.playPauseButton.visibility = View.GONE
            val ctx = binding.photoView.context.applicationContext
            Glide.with(ctx).clear(binding.photoView)
            binding.photoView.resetRotation()
        }

        private fun formatTime(ms: Long): String {
            if (ms <= 0L) return "0:00"
            val totalSeconds = ms / 1000L
            val minutes = totalSeconds / 60L
            val seconds = totalSeconds % 60L
            return String.format(Locale.getDefault(), "%d:%02d", minutes, seconds)
        }
    }
}
