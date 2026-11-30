package com.devomind.gallerysearch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CircleCrop
import com.devomind.gallerysearch.databinding.ItemAlbumBinding
import com.devomind.gallerysearch.databinding.ItemCollageBinding
import com.devomind.gallerysearch.databinding.ItemEmptyBinding
import com.devomind.gallerysearch.databinding.ItemFolderBinding
import com.devomind.gallerysearch.databinding.ItemImageBinding
import com.devomind.gallerysearch.databinding.ItemPinnedAlbumChipBinding
import com.devomind.gallerysearch.databinding.ItemPinnedAlbumsHeaderBinding
import com.devomind.gallerysearch.databinding.ItemSearchChipBinding
import com.devomind.gallerysearch.databinding.ItemSearchIndexBannerBinding
import com.devomind.gallerysearch.databinding.ItemSearchLoadingBinding
import com.devomind.gallerysearch.databinding.ItemSearchPeopleRowBinding
import com.devomind.gallerysearch.databinding.ItemSearchPersonBinding
import com.devomind.gallerysearch.databinding.ItemSearchRecentRowBinding
import com.devomind.gallerysearch.databinding.ItemSearchRecentSearchesBinding
import com.devomind.gallerysearch.databinding.ItemSearchSectionBinding
import com.devomind.gallerysearch.databinding.ItemSearchShortcutBinding
import com.devomind.gallerysearch.databinding.ItemSearchShortcutsBinding
import com.devomind.gallerysearch.databinding.ItemSearchSuggestionsBinding
import com.devomind.gallerysearch.databinding.ItemSearchTimeFiltersBinding
import com.devomind.gallerysearch.databinding.ItemSmartAlbumOnboardingBinding
import com.devomind.gallerysearch.databinding.ItemSortRowBinding
import com.devomind.gallerysearch.databinding.ItemTimelineHeaderBinding
import java.text.NumberFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Applies the Metro selection visuals to one thumbnail: a dim scrim over the photo with a
 * centered accent check — the same style the Safe grid uses. [animate] is true only for a
 * genuine user toggle so the tick doesn't pop every time a cell is recycled/scrolled back
 * into view.
 */
private fun bindSelectionVisual(
    dimScrim: View,
    checkBadge: View,
    isSelected: Boolean,
    animate: Boolean
) {
    dimScrim.visibility = if (isSelected) View.VISIBLE else View.GONE
    checkBadge.visibility = if (isSelected) View.VISIBLE else View.GONE
    checkBadge.animate().cancel()
    if (isSelected && animate) {
        checkBadge.scaleX = 0.6f
        checkBadge.scaleY = 0.6f
        checkBadge.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(120L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    } else {
        checkBadge.scaleX = 1f
        checkBadge.scaleY = 1f
    }
}

/**
 * Binds the sort affordance shared by the timeline header and the standalone sort row.
 * Must be called on every bind, including the null path: header holders are recycled across
 * every date header, so skipping the else-branch leaks a stale chip onto a later header.
 */
private fun bindSortChip(
    chip: LinearLayout,
    label: TextView,
    text: String?,
    onSortClick: (View) -> Unit
) {
    if (text == null) {
        chip.visibility = View.GONE
        chip.setOnClickListener(null)
        return
    }
    chip.visibility = View.VISIBLE
    label.text = text
    chip.contentDescription = chip.context.getString(R.string.sort_change_order) + ": " + text
    chip.setOnClickListener { onSortClick(it) }
}

/** One tappable chip for the empty-state suggestion / time-filter rows. */
private fun inflateChip(row: LinearLayout, text: String): TextView {
    val binding = ItemSearchChipBinding.inflate(LayoutInflater.from(row.context), row, false)
    binding.chipText.text = text
    return binding.root
}

sealed class GalleryCell {
    /**
     * A timeline group header. [sortLabel] is non-null on the single header that carries the sort
     * affordance (see MainActivity.withSortAffordance); every other header renders without one.
     */
    data class Header(
        val title: String,
        val subtitle: String,
        val sortLabel: String? = null
    ) : GalleryCell()

    /** Slim right-aligned sort chip, used when an order emits no date headers to hang it on. */
    data class SortRow(val label: String) : GalleryCell()

    data class Photo(
        val item: GalleryRepository.MediaItem,
        val featured: Boolean = false,
        val searchSources: SearchSources = SearchSources(),
        val collageSpan: Int = 0,
        val collageHeightPx: Int = 0
    ) : GalleryCell()
    data class Collage(val items: List<GalleryRepository.MediaItem>) : GalleryCell()
    data class AlbumCell(val album: GalleryRepository.Album) : GalleryCell()
    data class FolderCell(val node: FolderNode) : GalleryCell()
    data class PinnedAlbumsHeader(
        val albums: List<GalleryRepository.Album>
    ) : GalleryCell()
    data class SearchSection(
        val section: SearchSectionResult,
        val onClick: () -> Unit
    ) : GalleryCell()
    object SmartAlbumOnboarding : GalleryCell()

    /**
     * Full-span empty state: light headline, optional secondary hint, optional Fluent glyph
     * override, and an optional accent pill action (e.g. "Start indexing").
     */
    data class Empty(
        val text: String,
        val hint: String? = null,
        val iconRes: Int? = null,
        val actionLabel: String? = null,
        val onAction: (() -> Unit)? = null
    ) : GalleryCell()

    /** Full-span search loading state shown while the indexing pass is still running. */
    data class Loading(val text: String) : GalleryCell()

    // ---- Pre-query search empty-state sections ----

    /** Indexing status banner; tap opens the indexing page, [onDismiss] hides it for the session. */
    data class IndexBanner(
        val status: IndexBannerStatus,
        val current: Int,
        val total: Int,
        val onDismiss: () -> Unit,
        val onClick: () -> Unit
    ) : GalleryCell()

    /** Horizontal row of example semantic queries; tapping one executes it. */
    data class SuggestionChips(
        val queries: List<String>,
        val onQueryClick: (String) -> Unit
    ) : GalleryCell()

    /** Horizontal row of face-cluster circles; tapping one opens the person's photos. */
    data class PeopleRow(
        val people: List<SearchPersonPreview>,
        val onPersonClick: (SearchPersonPreview) -> Unit
    ) : GalleryCell()

    /** Horizontal row of quick date filters (Today / Yesterday / … / Year picker). */
    data class TimeFilters(
        val filters: List<SearchTimeFilter>,
        val onSelect: (SearchTimeFilter) -> Unit,
        val onPickDate: () -> Unit
    ) : GalleryCell()

    /** Horizontal row of content-type shortcut tiles (Videos, Screenshots, Favorites, …). */
    data class ContentShortcuts(
        val items: List<SearchShortcutItem>,
        val onSelect: (SearchShortcutItem) -> Unit
    ) : GalleryCell()

    /** Persisted past queries: tap re-runs, per-row remove, plus a clear-all action. */
    data class RecentSearches(
        val queries: List<String>,
        val onQueryClick: (String) -> Unit,
        val onRemove: (String) -> Unit,
        val onClearAll: () -> Unit
    ) : GalleryCell()
}

class ImageAdapter(
    private val onPhotoClick: (GalleryRepository.MediaItem, ImageView) -> Unit,
    private val onSelectionChanged: (Int) -> Unit,
    private val onAlbumClick: (GalleryRepository.Album) -> Unit,
    private val onAlbumLongClick: (GalleryRepository.Album, View) -> Unit,
    private val onFolderClick: (FolderNode) -> Unit = {},
    private val onFolderExpandClick: (FolderNode) -> Unit = {},
    private val onCreateSmartAlbum: () -> Unit = {},
    private val onDismissSmartAlbumOnboarding: () -> Unit = {},
    private val onSortClick: (View) -> Unit = {},
    /**
     * Multi-select only: a long-press on a tile that is already selected opens the full-screen
     * preview instead of starting the drag-select gesture. Null on hosts that never preview — they
     * keep the gesture on every tile.
     */
    private val onSelectedLongClick: ((GalleryRepository.MediaItem, ImageView) -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    var cells = mutableListOf<GalleryCell>()
        private set

    var gridColumnCount: Int = DesignTokens.GRID_DEFAULT_COLUMNS
    var useCollageLayout: Boolean = false

    /**
     * The width the grid actually lays out into, in px. Cell sizes divide this rather than
     * `displayMetrics.widthPixels`, which is the *panel*: a drawer over the content, a split-screen
     * half and a sideways phone all make the two differ, and a tile measured against the panel
     * overflows the grid it is standing in. Zero until the host has measured it, which is only ever
     * before anything is on screen.
     */
    var gridWidthPx: Int = 0

    /**
     * How many tile spans one album card occupies, taken from the user's density setting instead of
     * from the live canvas — which is what lets a wider window put more cards in the row rather than
     * drawing the same few cards twice as big.
     */
    var albumCardSpanBase: Int = 1

    // Set once from the host (and on settings change) so album binds never touch SharedPreferences.
    var showAlbumFolderSize: Boolean = false

    // Sensitive-content blur (Beta): NSFW-flagged uris are blurred until tapped to reveal.
    var blurSensitive: Boolean = false
        private set
    private var nsfwUris: Set<String> = emptySet()
    private val revealedUris = mutableSetOf<String>()

    private val selected = linkedSetOf<Uri>()
    private var selectionAnchor: Uri? = null
    private var selectionGestureActive = false

    /** Updates the blur toggle + the set of flagged uris and refreshes affected tiles. */
    fun setSensitiveState(enabled: Boolean, flagged: Set<String>) {
        val changed = enabled != blurSensitive || flagged != nsfwUris
        blurSensitive = enabled
        nsfwUris = flagged
        if (!enabled) revealedUris.clear()
        if (changed) notifyDataSetChanged()
    }

    private fun isBlurred(item: GalleryRepository.MediaItem): Boolean {
        if (!blurSensitive) return false
        val key = item.uri.toString()
        return key in nsfwUris && key !in revealedUris
    }

    private fun revealSensitive(uri: Uri) {
        if (!revealedUris.add(uri.toString())) return
        val index = cells.indexOfFirst { it is GalleryCell.Photo && it.item.uri == uri }
        if (index >= 0) notifyItemChanged(index)
    }

    init {
        setHasStableIds(true)
    }

    val selectionCount: Int
        get() = selected.size

    fun hasActiveSelectionGesture(): Boolean = selectionGestureActive && selectionAnchor != null

    fun selectAll() {
        val allUris = cells.asSequence()
            .flatMap { cell ->
                when (cell) {
                    is GalleryCell.Photo -> sequenceOf(cell.item.uri)
                    is GalleryCell.Collage -> cell.items.asSequence().map { it.uri }
                    else -> emptySequence()
                }
            }
            .toSet()

        val added = allUris - selected
        selected.addAll(allUris)
        if (selectionAnchor !in selected) {
            selectionAnchor = selected.firstOrNull()
        }
        selectionGestureActive = false
        if (added.isNotEmpty()) {
            notifySelectionChanged(added, selectionModeChanged = selected.size == added.size)
            onSelectionChanged(selected.size)
        }
    }

    override fun getItemViewType(position: Int): Int {
        return when (cells[position]) {
            is GalleryCell.Header -> ViewTypeHeader
            is GalleryCell.SortRow -> ViewTypeSortRow
            is GalleryCell.Photo -> ViewTypePhoto
            is GalleryCell.Collage -> ViewTypeCollage
            is GalleryCell.AlbumCell -> ViewTypeAlbum
            is GalleryCell.FolderCell -> ViewTypeFolder
            is GalleryCell.PinnedAlbumsHeader -> ViewTypePinnedAlbumsHeader
            is GalleryCell.SearchSection -> ViewTypeSearchSection
            is GalleryCell.SmartAlbumOnboarding -> ViewTypeSmartOnboarding
            is GalleryCell.Empty -> ViewTypeEmpty
            is GalleryCell.Loading -> ViewTypeLoading
            is GalleryCell.IndexBanner -> ViewTypeIndexBanner
            is GalleryCell.SuggestionChips -> ViewTypeSuggestionChips
            is GalleryCell.PeopleRow -> ViewTypePeopleRow
            is GalleryCell.TimeFilters -> ViewTypeTimeFilters
            is GalleryCell.ContentShortcuts -> ViewTypeContentShortcuts
            is GalleryCell.RecentSearches -> ViewTypeRecentSearches
        }
    }

    override fun getItemId(position: Int): Long = stableIdFor(cells[position])

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            ViewTypeHeader -> HeaderViewHolder(ItemTimelineHeaderBinding.inflate(inflater, parent, false), onSortClick)
            ViewTypeSortRow -> SortRowViewHolder(ItemSortRowBinding.inflate(inflater, parent, false), onSortClick)
            ViewTypeCollage -> CollageViewHolder(
                ItemCollageBinding.inflate(inflater, parent, false),
                onPhotoClick,
                ::handleSelectionTap,
                ::beginSelectionGesture,
                onSelectedLongClick
            )
            ViewTypeAlbum -> AlbumViewHolder(ItemAlbumBinding.inflate(inflater, parent, false), onAlbumClick, onAlbumLongClick)
            ViewTypeFolder -> FolderViewHolder(ItemFolderBinding.inflate(inflater, parent, false), onFolderClick, onFolderExpandClick)
            ViewTypePinnedAlbumsHeader -> PinnedAlbumsHeaderViewHolder(
                ItemPinnedAlbumsHeaderBinding.inflate(inflater, parent, false),
                onAlbumClick
            )
            ViewTypeSearchSection -> SearchSectionViewHolder(
                ItemSearchSectionBinding.inflate(inflater, parent, false)
            )
            ViewTypeEmpty -> EmptyViewHolder(ItemEmptyBinding.inflate(inflater, parent, false))
            ViewTypeLoading -> LoadingViewHolder(ItemSearchLoadingBinding.inflate(inflater, parent, false))
            ViewTypeIndexBanner -> IndexBannerViewHolder(ItemSearchIndexBannerBinding.inflate(inflater, parent, false))
            ViewTypeSuggestionChips -> SuggestionChipsViewHolder(ItemSearchSuggestionsBinding.inflate(inflater, parent, false))
            ViewTypePeopleRow -> PeopleRowViewHolder(ItemSearchPeopleRowBinding.inflate(inflater, parent, false))
            ViewTypeTimeFilters -> TimeFiltersViewHolder(ItemSearchTimeFiltersBinding.inflate(inflater, parent, false))
            ViewTypeContentShortcuts -> ContentShortcutsViewHolder(ItemSearchShortcutsBinding.inflate(inflater, parent, false))
            ViewTypeRecentSearches -> RecentSearchesViewHolder(ItemSearchRecentSearchesBinding.inflate(inflater, parent, false))
            ViewTypeSmartOnboarding -> SmartAlbumOnboardingViewHolder(
                ItemSmartAlbumOnboardingBinding.inflate(inflater, parent, false),
                onCreateSmartAlbum,
                onDismissSmartAlbumOnboarding
            )
            else -> PhotoViewHolder(
                ItemImageBinding.inflate(inflater, parent, false),
                onPhotoClick,
                ::handleSelectionTap,
                ::beginSelectionGesture,
                onSelectedLongClick,
                ::isBlurred,
                ::revealSensitive
            ).also { holder ->
                // Seed the ordinary grid size before this view is attached. Setting it for the
                // first time from onBindViewHolder asks imageGrid to lay out while it is already
                // computing its children, producing the "requestLayout() improperly called" warning.
                if (!useCollageLayout) {
                    holder.prepareGridHeight(
                        gridColumnCount,
                        widthOr(parent.width.takeIf { it > 0 } ?: parent.resources.displayMetrics.widthPixels)
                    )
                }
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val gridWidth = widthOr(holder.itemView.resources.displayMetrics.widthPixels)
        when (val cell = cells[position]) {
            is GalleryCell.Header -> (holder as HeaderViewHolder).bind(cell)
            is GalleryCell.SortRow -> (holder as SortRowViewHolder).bind(cell)
            is GalleryCell.Photo -> (holder as PhotoViewHolder).bind(
                cell,
                selected.isNotEmpty(),
                cell.item.uri in selected,
                gridColumnCount,
                useCollageLayout,
                gridWidth
            )
            is GalleryCell.Collage -> (holder as CollageViewHolder).bind(cell, selected, gridWidth)
            is GalleryCell.AlbumCell -> (holder as AlbumViewHolder).bind(
                cell.album,
                showAlbumFolderSize,
                albumCardWidthPx(gridWidth)
            )
            is GalleryCell.FolderCell -> (holder as FolderViewHolder).bind(cell.node, showAlbumFolderSize)
            is GalleryCell.PinnedAlbumsHeader -> (holder as PinnedAlbumsHeaderViewHolder).bind(cell)
            is GalleryCell.SearchSection -> (holder as SearchSectionViewHolder).bind(cell)
            is GalleryCell.SmartAlbumOnboarding -> Unit
            is GalleryCell.Empty -> (holder as EmptyViewHolder).bind(cell)
            is GalleryCell.Loading -> (holder as LoadingViewHolder).bind(cell)
            is GalleryCell.IndexBanner -> (holder as IndexBannerViewHolder).bind(cell)
            is GalleryCell.SuggestionChips -> (holder as SuggestionChipsViewHolder).bind(cell)
            is GalleryCell.PeopleRow -> (holder as PeopleRowViewHolder).bind(cell)
            is GalleryCell.TimeFilters -> (holder as TimeFiltersViewHolder).bind(cell)
            is GalleryCell.ContentShortcuts -> (holder as ContentShortcutsViewHolder).bind(cell)
            is GalleryCell.RecentSearches -> (holder as RecentSearchesViewHolder).bind(cell)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.any { it == PayloadSelection }) {
            when (val cell = cells[position]) {
                is GalleryCell.Photo -> (holder as PhotoViewHolder).bindSelection(cell, selected.isNotEmpty(), cell.item.uri in selected, animate = true)
                is GalleryCell.Collage -> (holder as CollageViewHolder).bindSelection(
                    cell,
                    selected,
                    widthOr(holder.itemView.resources.displayMetrics.widthPixels)
                )
                else -> onBindViewHolder(holder, position)
            }
            return
        }
        onBindViewHolder(holder, position)
    }

    override fun getItemCount(): Int = cells.size

    /**
     * True when the grid is showing a rendered result — photos, albums, folders, or the search
     * landing's section cards — rather than the pre-query hints or a "Searching your library" row.
     *
     * Search asks this before replacing the grid for a still-pending query. Wiping a result the
     * user is reading on every keystroke is a flash; replacing the hints is the "searching"
     * feedback the first query actually needs.
     */
    fun isShowingResults(): Boolean = cells.any {
        it is GalleryCell.Photo ||
            it is GalleryCell.Collage ||
            it is GalleryCell.AlbumCell ||
            it is GalleryCell.FolderCell ||
            it is GalleryCell.SearchSection
    }

    /** The grid's measured width, falling back to the panel only before the host has measured it. */
    internal fun widthOr(panelWidthPx: Int): Int = gridWidthPx.takeIf { it > 0 } ?: panelWidthPx

    /**
     * Album cards are sized in tile spans at the user's density, so the row count follows the canvas:
     * a wider window fits more cards at the same width rather than the same cards drawn wider.
     */
    private fun cardSpanFor(totalSpanCount: Int): Int {
        val cardsPerRow = (gridColumnCount / albumCardSpanBase.coerceAtLeast(1)).coerceAtLeast(1)
        return Responsive.cardSpan(totalSpanCount, cardsPerRow)
    }

    /**
     * The width one album card really gets, from the same span arithmetic the layout uses. The card's
     * cover sets its own height from this, so guessing it from half the screen left covers a
     * different size than the card was — most visibly the moment the window got wider than the phone.
     */
    internal fun albumCardWidthPx(gridWidthPx: Int): Int {
        val canvas = if (useCollageLayout) DesignTokens.COLLAGE_SPAN_COUNT else gridColumnCount
        val spans = cardSpanFor(canvas)
        return (gridWidthPx.toFloat() * spans / canvas).toInt().coerceAtLeast(160)
    }

    fun spanSizeAt(position: Int, totalSpanCount: Int): Int {
        return when (val cell = cells.getOrNull(position)) {
            is GalleryCell.Header,
            is GalleryCell.SortRow,
            is GalleryCell.Empty,
            is GalleryCell.Loading,
            is GalleryCell.PinnedAlbumsHeader,
            is GalleryCell.SearchSection -> totalSpanCount
            is GalleryCell.SmartAlbumOnboarding -> totalSpanCount
            is GalleryCell.Collage -> totalSpanCount
            is GalleryCell.IndexBanner,
            is GalleryCell.SuggestionChips,
            is GalleryCell.PeopleRow,
            is GalleryCell.TimeFilters,
            is GalleryCell.ContentShortcuts,
            is GalleryCell.RecentSearches -> totalSpanCount
            is GalleryCell.AlbumCell -> cardSpanFor(totalSpanCount)
            is GalleryCell.FolderCell -> totalSpanCount
            is GalleryCell.Photo -> {
                if (useCollageLayout) {
                    cell.collageSpan.coerceIn(1, totalSpanCount)
                } else {
                    1
                }
            }
            null -> 2
        }
    }

    fun updateCells(newCells: List<GalleryCell>) {
        val newUris = newCells.asSequence()
            .flatMap { cell ->
                when (cell) {
                    is GalleryCell.Photo -> sequenceOf(cell.item.uri)
                    is GalleryCell.Collage -> cell.items.asSequence().map { it.uri }
                    else -> emptySequence()
                }
            }
            .toSet()
        selected.retainAll(newUris)
        if (selectionAnchor !in selected) selectionAnchor = selected.firstOrNull()
        if (selected.isEmpty()) selectionGestureActive = false

        val oldCells = cells.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldCells.size
            override fun getNewListSize(): Int = newCells.size

            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                return stableIdFor(oldCells[oldItemPosition]) == stableIdFor(newCells[newItemPosition])
            }

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                return oldCells[oldItemPosition] == newCells[newItemPosition]
            }
        })

        cells.clear()
        cells.addAll(newCells)
        diff.dispatchUpdatesTo(this)
        onSelectionChanged(selected.size)
    }

    /**
     * Appends cells that continue the current listing — pagination, which only ever grows the list
     * at its end. [updateCells] would diff every cell and copy the list twice on the main thread,
     * which lands in the middle of the fling that asked for the page; an append is a range insert by
     * construction, so it needs neither. Selection is untouched: nothing leaves the list, so nothing
     * can fall out of it.
     */
    fun appendCells(newCells: List<GalleryCell>) {
        if (newCells.isEmpty()) return
        val start = cells.size
        cells.addAll(newCells)
        notifyItemRangeInserted(start, newCells.size)
    }

    fun removeMediaUris(uris: Set<Uri>) {
        if (uris.isEmpty()) return
        val filtered = cells.mapNotNull { cell ->
            when (cell) {
                is GalleryCell.Photo -> cell.takeUnless { it.item.uri in uris }
                is GalleryCell.Collage -> {
                    val remaining = cell.items.filterNot { it.uri in uris }
                    if (remaining.isEmpty()) null else cell.copy(items = remaining)
                }
                else -> cell
            }
        }
        updateCells(filtered)
    }

    fun replaceCells(newCells: List<GalleryCell>) {
        val newUris = newCells.asSequence()
            .flatMap { cell ->
                when (cell) {
                    is GalleryCell.Photo -> sequenceOf(cell.item.uri)
                    is GalleryCell.Collage -> cell.items.asSequence().map { it.uri }
                    else -> emptySequence()
                }
            }
            .toSet()
        selected.retainAll(newUris)
        if (selectionAnchor !in selected) selectionAnchor = selected.firstOrNull()
        if (selected.isEmpty()) selectionGestureActive = false
        cells.clear()
        cells.addAll(newCells)
        notifyDataSetChanged()
        onSelectionChanged(selected.size)
    }

    fun clearSelection() {
        if (selected.isEmpty()) return
        val previous = selected.toSet()
        selected.clear()
        selectionAnchor = null
        selectionGestureActive = false
        notifySelectionChanged(previous, selectionModeChanged = true)
        onSelectionChanged(0)
    }

    fun selectedUris(): List<Uri> = selected.toList()

    /** Public toggle so screens like Smart cleanup can make a plain tap select/deselect. */
    fun toggle(uri: Uri) = toggleSelection(uri)

    /** Replaces the current selection with [uris] that exist in the visible cells. */
    fun setSelection(uris: Collection<Uri>) {
        val present = cells.asSequence()
            .flatMap { cell ->
                when (cell) {
                    is GalleryCell.Photo -> sequenceOf(cell.item.uri)
                    is GalleryCell.Collage -> cell.items.asSequence().map { it.uri }
                    else -> emptySequence()
                }
            }
            .toSet()
        selected.clear()
        selected.addAll(uris.filter { it in present })
        selectionAnchor = selected.firstOrNull()
        selectionGestureActive = false
        notifyDataSetChanged()
        onSelectionChanged(selected.size)
    }

    fun beginSelectionGesture(uri: Uri) {
        selectionGestureActive = true
        val anchor = selectionAnchor
        when {
            selected.isEmpty() || anchor == null -> {
                ensureSelected(uri)
                selectionAnchor = uri
            }
            anchor == uri -> ensureSelected(uri)
            else -> {
                val changed = selectRange(anchor, uri)
                if (!changed) ensureSelected(uri)
                selectionAnchor = uri
            }
        }
    }

    fun extendSelectionGestureTo(uri: Uri): Boolean {
        val anchor = selectionAnchor ?: return false
        if (!selectionGestureActive) return false
        return selectRange(anchor, uri)
    }

    fun endSelectionGesture() {
        selectionGestureActive = false
    }

    fun mediaUriAt(recyclerView: RecyclerView, x: Float, y: Float): Uri? {
        val child = recyclerView.findChildViewUnder(x, y) ?: return null
        val holder = recyclerView.getChildViewHolder(child)
        val cell = cells.getOrNull(holder.bindingAdapterPosition) ?: return null
        return when {
            cell is GalleryCell.Photo -> cell.item.uri
            cell is GalleryCell.Collage && holder is CollageViewHolder -> {
                val localX = x - child.left
                val localY = y - child.top
                holder.uriAt(localX, localY, cell)
            }
            else -> null
        }
    }

    private fun handleSelectionTap(uri: Uri) {
        selectionGestureActive = false
        toggleSelection(uri)
        if (uri in selected) {
            selectionAnchor = uri
        } else if (selectionAnchor == uri) {
            selectionAnchor = selected.firstOrNull()
        }
    }

    private fun ensureSelected(uri: Uri) {
        val hadSelection = selected.isNotEmpty()
        if (selected.add(uri)) {
            notifySelectionChanged(setOf(uri), selectionModeChanged = !hadSelection)
            onSelectionChanged(selected.size)
        }
    }

    private fun selectRange(anchorUri: Uri, targetUri: Uri): Boolean {
        val ordered = orderedMediaUris()
        val anchorIndex = ordered.indexOf(anchorUri)
        val targetIndex = ordered.indexOf(targetUri)
        if (anchorIndex == -1 || targetIndex == -1) return false
        val start = minOf(anchorIndex, targetIndex)
        val end = maxOf(anchorIndex, targetIndex)
        val hadSelection = selected.isNotEmpty()
        val added = linkedSetOf<Uri>()
        for (index in start..end) {
            val uri = ordered[index]
            if (selected.add(uri)) {
                added += uri
            }
        }
        if (added.isEmpty()) return false
        notifySelectionChanged(added, selectionModeChanged = !hadSelection)
        onSelectionChanged(selected.size)
        return true
    }

    private fun orderedMediaUris(): List<Uri> {
        return cells.flatMap { cell ->
            when (cell) {
                is GalleryCell.Photo -> listOf(cell.item.uri)
                is GalleryCell.Collage -> cell.items.map { it.uri }
                else -> emptyList()
            }
        }
    }

    private fun toggleSelection(uri: Uri) {
        val hadSelection = selected.isNotEmpty()
        if (uri in selected) {
            selected -= uri
        } else {
            selected += uri
        }
        if (selected.isEmpty()) {
            selectionAnchor = null
            selectionGestureActive = false
        } else if (uri in selected) {
            selectionAnchor = uri
        }
        notifySelectionChanged(setOf(uri), selectionModeChanged = hadSelection != selected.isNotEmpty())
        onSelectionChanged(selected.size)
    }

    private fun notifySelectionChanged(affectedUris: Set<Uri>, selectionModeChanged: Boolean) {
        if (selectionModeChanged) {
            cells.forEachIndexed { index, cell ->
                if (cell is GalleryCell.Photo || cell is GalleryCell.Collage) {
                    notifyItemChanged(index, PayloadSelection)
                }
            }
            return
        }
        affectedUris.forEach { uri ->
            cells.forEachIndexed { index, cell ->
                val containsUri = when (cell) {
                    is GalleryCell.Photo -> cell.item.uri == uri
                    is GalleryCell.Collage -> cell.items.any { it.uri == uri }
                    else -> false
                }
                if (containsUri) {
                    notifyItemChanged(index, PayloadSelection)
                }
            }
        }
    }

    private fun stableIdFor(cell: GalleryCell): Long {
        // Values are unchanged from the interpolated form these replaced; StableId just folds the
        // parts without building the joined string.
        return when (cell) {
            // sortLabel is deliberately excluded: a sort change should rebind the header in place
            // (areContentsTheSame sees the field) rather than look like a different item.
            is GalleryCell.Header -> StableId.of("header:", cell.title, ":", cell.subtitle)
            is GalleryCell.SortRow -> StableId.of("sort_row")
            is GalleryCell.Photo -> StableId.of("photo:", cell.item.uri.toString())
            // Only ever two or three tiles, so the join is cheaper than threading separators by hand.
            is GalleryCell.Collage -> StableId.of("collage:", cell.items.joinToString("|") { it.uri.toString() })
            is GalleryCell.AlbumCell -> StableId.of("album:", cell.album.id)
            is GalleryCell.FolderCell -> StableId.of("folder:", cell.node.path)
            is GalleryCell.PinnedAlbumsHeader -> StableId.of("pinned_albums_header")
            is GalleryCell.SearchSection -> StableId.of("search_section:", cell.section.section.name)
            is GalleryCell.SmartAlbumOnboarding -> StableId.of("smart_album_onboarding")
            is GalleryCell.Empty -> StableId.of("empty:", cell.text)
            is GalleryCell.Loading -> StableId.of("search_loading")
            is GalleryCell.IndexBanner -> StableId.of("search_index_banner")
            is GalleryCell.SuggestionChips -> StableId.of("search_suggestions")
            is GalleryCell.PeopleRow -> StableId.of("search_people_row")
            is GalleryCell.TimeFilters -> StableId.of("search_time_filters")
            is GalleryCell.ContentShortcuts -> StableId.of("search_shortcuts")
            is GalleryCell.RecentSearches -> StableId.of("search_recents")
        }
    }

    class HeaderViewHolder(
        private val binding: ItemTimelineHeaderBinding,
        private val onSortClick: (View) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(cell: GalleryCell.Header) {
            binding.headerTitle.text = cell.title
            binding.headerSubtitle.text = cell.subtitle
            bindSortChip(binding.sortControl, binding.sortLabel, cell.sortLabel, onSortClick)
        }
    }

    class SortRowViewHolder(
        private val binding: ItemSortRowBinding,
        private val onSortClick: (View) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(cell: GalleryCell.SortRow) {
            bindSortChip(binding.sortControl, binding.sortLabel, cell.label, onSortClick)
        }
    }

    class PhotoViewHolder(
        private val binding: ItemImageBinding,
        private val onPhotoClick: (GalleryRepository.MediaItem, ImageView) -> Unit,
        private val onSelectionTap: (Uri) -> Unit,
        private val onSelectionGestureStart: (Uri) -> Unit,
        private val onSelectedLongClick: ((GalleryRepository.MediaItem, ImageView) -> Unit)? = null,
        private val isBlurred: (GalleryRepository.MediaItem) -> Boolean = { false },
        private val onReveal: (Uri) -> Unit = {}
    ) : RecyclerView.ViewHolder(binding.root) {

        /** The blank tile Glide shows until a thumbnail arrives; one per holder, reused per bind. */
        private var placeholder: ColorDrawable? = null

        /** Sizes a new ordinary-grid holder before RecyclerView attaches it. */
        fun prepareGridHeight(gridColumnCount: Int, gridWidth: Int) {
            val spacing = (DesignTokens.GRID_THUMBNAIL_SPACING_DP *
                binding.root.resources.displayMetrics.density).toInt()
            val height = ((gridWidth - spacing * (gridColumnCount - 1)) / gridColumnCount)
                .coerceAtLeast(1)
            setThumbnailHeight(height)
        }

        /**
         * A binding may re-use a holder after a width or layout-mode change. Avoid layout work when
         * its height is already correct; if RecyclerView is currently laying out, publish the one
         * genuine resize just after that pass rather than request another pass from inside it.
         */
        private fun setThumbnailHeight(height: Int) {
            if (binding.thumbnail.layoutParams.height == height) return
            val applyHeight = Runnable {
                val params = binding.thumbnail.layoutParams
                if (params.height != height) {
                    params.height = height
                    binding.thumbnail.layoutParams = params
                }
            }
            val recycler = binding.root.parent as? RecyclerView
            if (recycler?.isComputingLayout == true) {
                binding.root.post(applyHeight)
            } else {
                applyHeight.run()
            }
        }

        private fun loadThumbnail(
            context: android.content.Context,
            item: GalleryRepository.MediaItem,
            imageView: ImageView,
            width: Int,
            height: Int,
            blurred: Boolean,
            fitCenter: Boolean = false
        ) {
            // One blank tile per holder: this view is the only one that ever draws it, and a bind
            // used to allocate a fresh ColorDrawable for every recycled cell it flew past.
            val blank = placeholder ?: ColorDrawable(0xFF111111.toInt()).also { placeholder = it }
            // Blur = decode at a tiny size and let the ImageView upscale it (a cheap, all-API blur).
            val targetW = if (blurred) BLUR_DOWNSCALE_PX else width
            val targetH = if (blurred) BLUR_DOWNSCALE_PX else height
            val request = if (item.mediaType == GalleryRepository.MediaType.Video) {
                Glide.with(context)
                    .asBitmap()
                    // Not the raw URI: the poster loader skips a black opening frame instead of
                    // drawing whatever happens to sit at one second in.
                    .load(VideoPoster(item.uri))
                    // The frame is decoded from the video on demand; there is no source stream to
                    // cache, and a poster per tile size is not worth a disk entry.
                    .diskCacheStrategy(DiskCacheStrategy.NONE)
                    .apply { if (fitCenter) fitCenter() else centerCrop() }
                    .override(targetW, targetH)
                    .dontAnimate()
                    .placeholder(blank)
            } else {
                Glide.with(context)
                    .load(item.uri)
                    .format(DecodeFormat.PREFER_RGB_565)
                    .apply { if (fitCenter) fitCenter() else centerCrop() }
                    .override(targetW, targetH)
                    .dontAnimate()
                    .placeholder(blank)
            }
            request.into(imageView)
        }

        /**
         * [gridWidth] is the width the grid lays out into, handed in by the adapter: this holder is a
         * nested class with no enclosing instance, and `displayMetrics.widthPixels` is the panel, not
         * this listing.
         */
        fun bind(
            cell: GalleryCell.Photo,
            selectionMode: Boolean,
            isSelected: Boolean,
            gridColumnCount: Int,
            useCollageLayout: Boolean,
            gridWidth: Int
        ) {
            val metrics = binding.root.resources.displayMetrics
            val gutter = (DesignTokens.GRID_GUTTER * metrics.density).toInt()
            val blurred = isBlurred(cell.item)

            ViewCompat.setTransitionName(binding.thumbnail, "media_${cell.item.uri}")

            if (!useCollageLayout) {
                val gridGutterSpacing = (DesignTokens.GRID_THUMBNAIL_SPACING_DP * metrics.density).toInt()
                val cellSize = ((gridWidth - gridGutterSpacing * (gridColumnCount - 1)) / gridColumnCount).coerceAtLeast(1)

                val pad = (2 * metrics.density).toInt()
                binding.root.setPadding(pad, pad, pad, pad)
                binding.root.setBackgroundColor(ContextCompat.getColor(binding.root.context, R.color.metroBgPrimary))
                binding.thumbnail.setBackgroundColor(ContextCompat.getColor(binding.root.context, R.color.metroBgCard))
                binding.thumbnail.scaleType = ImageView.ScaleType.CENTER_CROP
                setThumbnailHeight(cellSize)
                loadThumbnail(binding.thumbnail.context, cell.item, binding.thumbnail, cellSize, cellSize, blurred)
            } else {
                // Justified-rows collage: height is precomputed per row so every
                // tile in a row lines up; width is filled by the grid span.
                // A thin uniform gap surrounds each tile (matches the row math, so the image
                // area keeps its exact aspect); the page background shows through the gap.
                val pad = (DesignTokens.COLLAGE_TILE_PADDING_DP * metrics.density).toInt()
                val rowHeight = if (cell.collageHeightPx > 0) {
                    cell.collageHeightPx
                } else {
                    ((gridWidth - gutter * 6) / 3).coerceAtLeast(96)
                }
                val imageHeight = (rowHeight - pad * 2).coerceAtLeast(1)
                val span = cell.collageSpan.coerceIn(1, DesignTokens.COLLAGE_SPAN_COUNT)
                val approxWidth = (gridWidth * span / DesignTokens.COLLAGE_SPAN_COUNT - pad * 2).coerceAtLeast(1)
                binding.root.setPadding(pad, pad, pad, pad)
                binding.root.setBackgroundColor(Color.TRANSPARENT)
                binding.thumbnail.setBackgroundColor(Color.TRANSPARENT)
                binding.thumbnail.scaleType = ImageView.ScaleType.FIT_CENTER
                setThumbnailHeight(imageHeight)
                // fitCenter guarantees the whole photo is always shown (never cropped); the image
                // area matches the aspect ratio within ~1px, so there is no visible letterbox.
                loadThumbnail(binding.thumbnail.context, cell.item, binding.thumbnail, approxWidth, imageHeight, blurred, fitCenter = true)
            }

            bindSelection(cell, selectionMode, isSelected, animate = false)
        }

        fun bindSelection(cell: GalleryCell.Photo, selectionMode: Boolean, isSelected: Boolean, animate: Boolean) {
            val blurred = isBlurred(cell.item)
            binding.sensitiveOverlay.visibility = if (blurred) View.VISIBLE else View.GONE
            bindSelectionVisual(
                dimScrim = binding.dimScrim,
                checkBadge = binding.checkBadge,
                isSelected = isSelected,
                animate = animate
            )
            // TalkBack: announce what the tile is and whether it's selected.
            val typeLabel = if (cell.item.mediaType == GalleryRepository.MediaType.Video) "Video" else "Photo"
            val dateLabel = cell.item.displayName ?: ""
            binding.root.contentDescription = if (dateLabel.isEmpty()) typeLabel else "$typeLabel, $dateLabel"
            binding.root.isSelected = isSelected
            ViewCompat.setStateDescription(
                binding.root,
                when {
                    isSelected -> "Selected"
                    selectionMode -> "Not selected"
                    else -> null
                }
            )
            if (cell.item.mediaType == GalleryRepository.MediaType.Video) {
                binding.badgeIcon.visibility = View.VISIBLE
                binding.videoBadge.visibility = View.VISIBLE
                binding.videoBadge.findViewById<TextView>(R.id.durationText)?.text = formatDuration(cell.item.durationMillis)
            } else if (isGifMime(cell.item.mimeType)) {
                // Reuse the video badge chrome so animated GIFs are identifiable in the grid.
                binding.badgeIcon.visibility = View.GONE
                binding.videoBadge.visibility = View.VISIBLE
                binding.videoBadge.findViewById<TextView>(R.id.durationText)?.text = GIF_BADGE_LABEL
            } else {
                binding.videoBadge.visibility = View.GONE
            }
            binding.root.setOnClickListener {
                when {
                    selectionMode -> onSelectionTap(cell.item.uri)
                    blurred -> onReveal(cell.item.uri)
                    else -> onPhotoClick(cell.item, binding.thumbnail)
                }
            }
            binding.root.setOnLongClickListener {
                // In a selection, a long-press on a tile that is already picked opens the
                // full-screen preview; anywhere else it still begins the drag-select gesture.
                // Only stills preview — a video tile would have no frame to show. Blurred tiles are
                // excluded too: the preview would show what the blur is hiding.
                val previewable = onSelectedLongClick != null && selectionMode && isSelected &&
                    !blurred && cell.item.mediaType == GalleryRepository.MediaType.Image
                if (previewable) {
                    onSelectedLongClick?.invoke(cell.item, binding.thumbnail)
                } else {
                    onSelectionGestureStart(cell.item.uri)
                }
                true
            }
        }

        private companion object {
            const val BLUR_DOWNSCALE_PX = 16
        }

    }

    class CollageViewHolder(
        private val binding: ItemCollageBinding,
        private val onPhotoClick: (GalleryRepository.MediaItem, ImageView) -> Unit,
        private val onSelectionTap: (Uri) -> Unit,
        private val onSelectionGestureStart: (Uri) -> Unit,
        private val onSelectedLongClick: ((GalleryRepository.MediaItem, ImageView) -> Unit)? = null
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(cell: GalleryCell.Collage, selected: Set<Uri>, gridWidth: Int) {
            val metrics = binding.root.resources.displayMetrics
            val gutter = (DesignTokens.GRID_GUTTER * metrics.density).toInt()
            val regularSize = ((gridWidth - gutter * 6) / 3).coerceAtLeast(96)
            val leadSize = regularSize * 2 + gutter
            binding.collageRoot.layoutParams = binding.collageRoot.layoutParams.apply {
                height = regularSize * 2 + gutter
            }

            bindTile(
                container = binding.leadTile,
                thumbnail = binding.leadThumbnail,
                dimScrim = binding.leadDimScrim,
                checkBadge = binding.leadCheckBadge,
                videoBadge = binding.leadVideoBadge,
                badgeIcon = binding.leadBadgeIcon,
                durationText = binding.leadDurationText,
                item = cell.items[0],
                overrideWidth = leadSize,
                overrideHeight = leadSize,
                selectionMode = selected.isNotEmpty(),
                isSelected = cell.items[0].uri in selected,
                loadImage = true,
                animate = false
            )
            bindTile(
                container = binding.topRightTile,
                thumbnail = binding.topRightThumbnail,
                dimScrim = binding.topRightDimScrim,
                checkBadge = binding.topRightCheckBadge,
                videoBadge = binding.topRightVideoBadge,
                badgeIcon = binding.topRightBadgeIcon,
                durationText = binding.topRightDurationText,
                item = cell.items[1],
                overrideWidth = regularSize,
                overrideHeight = regularSize,
                selectionMode = selected.isNotEmpty(),
                isSelected = cell.items[1].uri in selected,
                loadImage = true,
                animate = false
            )
            bindTile(
                container = binding.bottomRightTile,
                thumbnail = binding.bottomRightThumbnail,
                dimScrim = binding.bottomRightDimScrim,
                checkBadge = binding.bottomRightCheckBadge,
                videoBadge = binding.bottomRightVideoBadge,
                badgeIcon = binding.bottomRightBadgeIcon,
                durationText = binding.bottomRightDurationText,
                item = cell.items[2],
                overrideWidth = regularSize,
                overrideHeight = regularSize,
                selectionMode = selected.isNotEmpty(),
                isSelected = cell.items[2].uri in selected,
                loadImage = true,
                animate = false
            )
        }

        fun bindSelection(cell: GalleryCell.Collage, selected: Set<Uri>, gridWidth: Int) {
            val metrics = binding.root.resources.displayMetrics
            val gutter = (DesignTokens.GRID_GUTTER * metrics.density).toInt()
            val regularSize = ((gridWidth - gutter * 6) / 3).coerceAtLeast(96)
            val leadSize = regularSize * 2 + gutter
            bindTile(
                container = binding.leadTile,
                thumbnail = binding.leadThumbnail,
                dimScrim = binding.leadDimScrim,
                checkBadge = binding.leadCheckBadge,
                videoBadge = binding.leadVideoBadge,
                badgeIcon = binding.leadBadgeIcon,
                durationText = binding.leadDurationText,
                item = cell.items[0],
                overrideWidth = leadSize,
                overrideHeight = leadSize,
                selectionMode = selected.isNotEmpty(),
                isSelected = cell.items[0].uri in selected,
                loadImage = false,
                animate = true
            )
            bindTile(
                container = binding.topRightTile,
                thumbnail = binding.topRightThumbnail,
                dimScrim = binding.topRightDimScrim,
                checkBadge = binding.topRightCheckBadge,
                videoBadge = binding.topRightVideoBadge,
                badgeIcon = binding.topRightBadgeIcon,
                durationText = binding.topRightDurationText,
                item = cell.items[1],
                overrideWidth = regularSize,
                overrideHeight = regularSize,
                selectionMode = selected.isNotEmpty(),
                isSelected = cell.items[1].uri in selected,
                loadImage = false,
                animate = true
            )
            bindTile(
                container = binding.bottomRightTile,
                thumbnail = binding.bottomRightThumbnail,
                dimScrim = binding.bottomRightDimScrim,
                checkBadge = binding.bottomRightCheckBadge,
                videoBadge = binding.bottomRightVideoBadge,
                badgeIcon = binding.bottomRightBadgeIcon,
                durationText = binding.bottomRightDurationText,
                item = cell.items[2],
                overrideWidth = regularSize,
                overrideHeight = regularSize,
                selectionMode = selected.isNotEmpty(),
                isSelected = cell.items[2].uri in selected,
                loadImage = false,
                animate = true
            )
        }

        private fun bindTile(
            container: FrameLayout,
            thumbnail: ImageView,
            dimScrim: View,
            checkBadge: View,
            videoBadge: LinearLayout,
            badgeIcon: ImageView,
            durationText: TextView,
            item: GalleryRepository.MediaItem,
            overrideWidth: Int,
            overrideHeight: Int,
            selectionMode: Boolean,
            isSelected: Boolean,
            loadImage: Boolean,
            animate: Boolean
        ) {
            ViewCompat.setTransitionName(thumbnail, "media_${item.uri}")
            bindSelectionVisual(dimScrim, checkBadge, isSelected, animate)
            if (item.mediaType == GalleryRepository.MediaType.Video) {
                badgeIcon.visibility = View.VISIBLE
                videoBadge.visibility = View.VISIBLE
                durationText.text = formatDuration(item.durationMillis)
            } else if (isGifMime(item.mimeType)) {
                badgeIcon.visibility = View.GONE
                videoBadge.visibility = View.VISIBLE
                durationText.text = GIF_BADGE_LABEL
            } else {
                videoBadge.visibility = View.GONE
            }

            if (loadImage) {
                val request = if (item.mediaType == GalleryRepository.MediaType.Video) {
                    Glide.with(thumbnail.context)
                        .asBitmap()
                        .load(VideoPoster(item.uri))
                        .diskCacheStrategy(DiskCacheStrategy.NONE)
                        .centerCrop()
                        .override(overrideWidth, overrideHeight)
                        .placeholder(ColorDrawable(Color.rgb(17, 17, 17)))
                } else {
                    Glide.with(thumbnail.context)
                        .load(item.uri)
                        .format(DecodeFormat.PREFER_RGB_565)
                        .centerCrop()
                        .override(overrideWidth, overrideHeight)
                        .placeholder(ColorDrawable(Color.rgb(17, 17, 17)))
                }
                request.into(thumbnail)
            }

            container.setOnClickListener {
                if (selectionMode) onSelectionTap(item.uri) else onPhotoClick(item, thumbnail)
            }
            container.setOnLongClickListener {
                // Same rule as the ordinary grid: a picked still previews, every other tile
                // starts (or extends) the drag-select gesture.
                val previewable = onSelectedLongClick != null && selectionMode && isSelected &&
                    item.mediaType == GalleryRepository.MediaType.Image
                if (previewable) {
                    onSelectedLongClick?.invoke(item, thumbnail)
                } else {
                    onSelectionGestureStart(item.uri)
                }
                true
            }
        }

        fun uriAt(localX: Float, localY: Float, cell: GalleryCell.Collage): Uri? {
            return when {
                isPointInside(binding.leadTile, localX, localY) -> cell.items.getOrNull(0)?.uri
                isPointInside(binding.topRightTile, localX, localY) -> cell.items.getOrNull(1)?.uri
                isPointInside(binding.bottomRightTile, localX, localY) -> cell.items.getOrNull(2)?.uri
                else -> null
            }
        }

        private fun isPointInside(view: View, localX: Float, localY: Float): Boolean {
            return localX >= view.left && localX <= view.right && localY >= view.top && localY <= view.bottom
        }
    }

    class AlbumViewHolder(
        private val binding: ItemAlbumBinding,
        private val onAlbumClick: (GalleryRepository.Album) -> Unit,
        private val onAlbumLongClick: (GalleryRepository.Album, View) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(album: GalleryRepository.Album, showFolderSize: Boolean, cardWidthPx: Int) {
            val coverWidth = cardWidthPx.coerceAtLeast(160)
            // The cover's height is the album grid's own tile height, not a fraction of the
            // card's width. Deriving it from the width tied the cover's shape to the photo
            // grid's density setting: a third-width card got a 4:3 landscape cover where it
            // had always been a square-ish tile, and the cover came out shorter than the
            // design it was drawn to. The layout and the decode both read the height from
            // the same dimension, so the picture is fetched at the size it is drawn.
            val coverHeight = binding.albumCoverContainer.context.resources
                .getDimensionPixelSize(R.dimen.album_cover_height)
            binding.albumName.text = album.name
            // Saved collections carry their member count like any other album, so one branch covers both.
            val countText = if (album.count == 1) "1 item" else "${album.count} items"
            val showSize = album.kind == AlbumKind.Device && showFolderSize
            binding.albumCount.text = if (showSize && album.sizeBytes > 0L) {
                "$countText \u00b7 ${formatStorageSize(album.sizeBytes)}"
            } else {
                countText
            }
            // The orb is the AI mark: it claims a search made this album, which a folder or tag
            // collection — gathered by rule, not by model — does not.
            binding.smartOrb.visibility = if (album.kind == AlbumKind.Smart) View.VISIBLE else View.GONE
            // A live collection can legitimately have no cover yet (an empty tag set, a folder whose
            // first photo has no thumbnail), and Glide reports a null model as a load failure.
            if (album.coverUri == null) {
                Glide.with(binding.albumCover).clear(binding.albumCover)
                binding.albumCover.setImageDrawable(null)
            } else {
                Glide.with(binding.albumCover.context)
                    .load(album.coverUri)
                    .format(DecodeFormat.PREFER_RGB_565)
                    .centerCrop()
                    .override(coverWidth, coverHeight)
                    .placeholder(ColorDrawable(Color.rgb(17, 17, 17)))
                    .into(binding.albumCover)
            }
            binding.root.setOnClickListener { onAlbumClick(album) }
            binding.root.setOnLongClickListener {
                onAlbumLongClick(album, binding.root)
                true
            }
        }

        private fun formatStorageSize(bytes: Long): String {
            if (bytes <= 0L) return "0 KB"
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var unit = 0
            while (value >= 1024.0 && unit < units.lastIndex) {
                value /= 1024.0
                unit++
            }
            return if (unit == 0) {
                "${bytes} B"
            } else {
                val pattern = if (value >= 10.0) "%.0f %s" else "%.1f %s"
                String.format(java.util.Locale.getDefault(), pattern, value, units[unit])
            }
        }
    }

    class PinnedAlbumsHeaderViewHolder(
        private val binding: ItemPinnedAlbumsHeaderBinding,
        private val onAlbumClick: (GalleryRepository.Album) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {
        private val chipAdapter = PinnedAlbumAdapter(onAlbumClick)
        private val chipsLayout = LinearLayoutManager(
            binding.root.context,
            LinearLayoutManager.HORIZONTAL,
            false
        )
        private var boundFirstAlbumId: String? = null

        init {
            binding.pinnedAlbumsList.layoutManager = chipsLayout
            binding.pinnedAlbumsList.adapter = chipAdapter
            binding.pinnedAlbumsList.setHasFixedSize(true)
            binding.pinnedAlbumsList.itemAnimator = null
        }

        fun bind(cell: GalleryCell.PinnedAlbumsHeader) {
            // A detached snapshot avoids mutating the nested RecyclerView's backing list while
            // its parent is calculating timeline layout.
            val albums = cell.albums.toList()
            // A chip joining the front of a horizontal list does not shove the visible chips aside:
            // the nested list anchors on the child already at the start edge, so the newcomer lands
            // to the left of it and reads as an empty strip until scrolled. People arrives exactly
            // this way — the first frame draws the strip, the resolved library prepends People — so
            // bring it into view when the strip was resting at its start. A strip the user has
            // scrolled into keeps its viewport.
            val frontIsNew = albums.firstOrNull()?.id != boundFirstAlbumId
            val atStart = !binding.pinnedAlbumsList.canScrollHorizontally(-1)
            boundFirstAlbumId = albums.firstOrNull()?.id
            chipAdapter.submitList(albums) {
                if (frontIsNew && atStart) chipsLayout.scrollToPositionWithOffset(0, 0)
            }
        }
    }

    class PinnedAlbumAdapter(
        private val onAlbumClick: (GalleryRepository.Album) -> Unit
    ) : ListAdapter<GalleryRepository.Album, PinnedAlbumAdapter.ChipViewHolder>(
        object : DiffUtil.ItemCallback<GalleryRepository.Album>() {
            override fun areItemsTheSame(old: GalleryRepository.Album, new: GalleryRepository.Album) = old.id == new.id
            override fun areContentsTheSame(old: GalleryRepository.Album, new: GalleryRepository.Album) = old == new
        }
    ) {
        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = getItem(position).id.hashCode().toLong()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChipViewHolder {
            val binding = ItemPinnedAlbumChipBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ChipViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ChipViewHolder, position: Int) {
            holder.bind(getItem(position), onAlbumClick)
        }

        class ChipViewHolder(
            private val binding: ItemPinnedAlbumChipBinding
        ) : RecyclerView.ViewHolder(binding.root) {
            fun bind(album: GalleryRepository.Album, onAlbumClick: (GalleryRepository.Album) -> Unit) {
                binding.chipName.text = album.name
                if (album.coverUri == null) {
                    Glide.with(binding.chipCover).clear(binding.chipCover)
                    binding.chipCover.setImageDrawable(null)
                } else {
                    Glide.with(binding.chipCover.context)
                        .load(album.coverUri)
                        .format(DecodeFormat.PREFER_RGB_565)
                        .centerCrop()
                        .placeholder(ColorDrawable(Color.rgb(17, 17, 17)))
                        .into(binding.chipCover)
                }
                binding.root.setOnClickListener { onAlbumClick(album) }
            }
        }
    }

    class SearchSectionViewHolder(
        private val binding: ItemSearchSectionBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(cell: GalleryCell.SearchSection) {
            val section = cell.section
            binding.sectionLabel.text = section.section.label
            binding.sectionCount.text = sectionCountText(section.count)
            binding.sectionIcon.setImageResource(sectionIcon(section.section))
            val cover = section.results.maxByOrNull { it.score }?.item?.uri
            if (cover == null) {
                Glide.with(binding.sectionCover).clear(binding.sectionCover)
                binding.sectionCover.setImageDrawable(null)
                binding.sectionIcon.visibility = View.VISIBLE
            } else {
                Glide.with(binding.sectionCover)
                    .load(cover)
                    .format(DecodeFormat.PREFER_RGB_565)
                    .centerCrop()
                    .placeholder(ColorDrawable(
                        ContextCompat.getColor(binding.sectionCover.context, R.color.metroBgCard)
                    ))
                    .into(binding.sectionCover)
                binding.sectionIcon.visibility = View.GONE
            }
            binding.root.setOnClickListener { cell.onClick() }
        }

        private fun sectionCountText(count: Int): String {
            // Plain integer; comma separators only kick in above 999 (standard %,d grouping).
            val number = String.format(java.util.Locale.US, "%,d", count)
            return if (count == 1) "$number result" else "$number results"
        }

        private fun sectionIcon(section: SearchSection): Int = when (section) {
            SearchSection.Smart -> R.drawable.ic_deepix_ai_orb_24
            SearchSection.Metadata -> R.drawable.ic_fluent_image_search_24_regular
            SearchSection.Albums -> R.drawable.ic_fluent_album_24_regular
            SearchSection.Tags -> R.drawable.ic_fluent_tag_24_regular
            SearchSection.People -> R.drawable.ic_fluent_fingerprint_24_regular
            SearchSection.Locations -> R.drawable.ic_fluent_navigation_24_regular
        }
    }

    class EmptyViewHolder(private val binding: ItemEmptyBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(cell: GalleryCell.Empty) {
            binding.root.layoutParams = binding.root.layoutParams.apply {
                height = ImageAdapter.stateRowHeightPx(binding.root.context)
            }
            binding.emptyText.text = cell.text
            binding.emptyIcon.setImageResource(cell.iconRes ?: R.drawable.ic_fluent_image_24_regular)
            binding.emptyHint.visibility = if (cell.hint != null) View.VISIBLE else View.GONE
            binding.emptyHint.text = cell.hint
            val action = cell.actionLabel
            binding.emptyAction.visibility = if (action != null) View.VISIBLE else View.GONE
            binding.emptyAction.text = action
            binding.emptyAction.setOnClickListener { cell.onAction?.invoke() }
        }
    }

    class LoadingViewHolder(private val binding: ItemSearchLoadingBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(cell: GalleryCell.Loading) {
            binding.root.layoutParams = binding.root.layoutParams.apply {
                height = ImageAdapter.stateRowHeightPx(binding.root.context)
            }
            binding.loadingText.text = cell.text
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Pre-query search empty-state holders
    // ---------------------------------------------------------------------------------------------

    class IndexBannerViewHolder(
        private val binding: ItemSearchIndexBannerBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private val countFormat = NumberFormat.getIntegerInstance()

        fun bind(cell: GalleryCell.IndexBanner) {
            when (cell.status) {
                IndexBannerStatus.Running -> {
                    binding.bannerProgress.visibility = View.VISIBLE
                    binding.bannerProgress.isIndeterminate = false
                    binding.bannerProgress.max = cell.total.coerceAtLeast(1)
                    binding.bannerProgress.progress = cell.current.coerceIn(0, cell.total.coerceAtLeast(1))
                    binding.bannerLabel.text =
                        "Indexing photos… ${fmt(cell.current)} / ${fmt(cell.total)}"
                }
                IndexBannerStatus.Starting -> {
                    binding.bannerProgress.visibility = View.VISIBLE
                    binding.bannerProgress.isIndeterminate = true
                    binding.bannerLabel.text = "Indexing starting…"
                }
                IndexBannerStatus.Queued -> {
                    binding.bannerProgress.visibility = View.GONE
                    binding.bannerLabel.text = "Indexing queued — will resume when ready"
                }
                IndexBannerStatus.Paused -> {
                    binding.bannerProgress.visibility = View.GONE
                    binding.bannerLabel.text = "Paused — will resume"
                }
            }
            binding.bannerClose.setOnClickListener { cell.onDismiss() }
            binding.root.setOnClickListener { cell.onClick() }
        }

        private fun fmt(value: Int): String = countFormat.format(value)
    }

    class SuggestionChipsViewHolder(
        private val binding: ItemSearchSuggestionsBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(cell: GalleryCell.SuggestionChips) {
            binding.suggestionChipsRow.removeAllViews()
            cell.queries.forEach { query ->
                val chip = inflateChip(binding.suggestionChipsRow, query)
                chip.setOnClickListener { cell.onQueryClick(query) }
                binding.suggestionChipsRow.addView(chip)
            }
        }
    }

    class TimeFiltersViewHolder(
        private val binding: ItemSearchTimeFiltersBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(cell: GalleryCell.TimeFilters) {
            binding.timeFiltersDatePicker.setOnClickListener { cell.onPickDate() }
            binding.timeFiltersRow.removeAllViews()
            cell.filters.forEach { filter ->
                val chip = inflateChip(binding.timeFiltersRow, filter.label)
                chip.setOnClickListener { cell.onSelect(filter) }
                binding.timeFiltersRow.addView(chip)
            }
        }
    }

    class ContentShortcutsViewHolder(
        private val binding: ItemSearchShortcutsBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(cell: GalleryCell.ContentShortcuts) {
            binding.shortcutsRow.removeAllViews()
            val inflater = LayoutInflater.from(binding.root.context)
            cell.items.forEach { item ->
                val chipBinding = ItemSearchShortcutBinding.inflate(inflater, binding.shortcutsRow, false)
                chipBinding.shortcutIcon.setImageResource(item.iconRes)
                chipBinding.shortcutLabel.text = item.label
                chipBinding.root.setOnClickListener { cell.onSelect(item) }
                binding.shortcutsRow.addView(chipBinding.root)
            }
        }
    }

    class PeopleRowViewHolder(
        binding: ItemSearchPeopleRowBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private val peopleAdapter = SearchPersonRowAdapter()

        init {
            binding.peopleRowList.layoutManager =
                LinearLayoutManager(binding.root.context, LinearLayoutManager.HORIZONTAL, false)
            binding.peopleRowList.adapter = peopleAdapter
            binding.peopleRowList.itemAnimator = null
        }

        fun bind(cell: GalleryCell.PeopleRow) {
            peopleAdapter.onPersonClick = cell.onPersonClick
            // Detached snapshot, same as PinnedAlbumsHeaderViewHolder: the parent grid may be
            // mid-layout when an empty-state refresh lands.
            peopleAdapter.submitList(cell.people.toList())
        }
    }

    class SearchPersonRowAdapter(
        var onPersonClick: (SearchPersonPreview) -> Unit = {}
    ) : ListAdapter<SearchPersonPreview, SearchPersonRowAdapter.PersonViewHolder>(
        object : DiffUtil.ItemCallback<SearchPersonPreview>() {
            override fun areItemsTheSame(old: SearchPersonPreview, new: SearchPersonPreview) =
                old.personId == new.personId
            override fun areContentsTheSame(old: SearchPersonPreview, new: SearchPersonPreview) =
                old == new
        }
    ) {
        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = getItem(position).personId

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PersonViewHolder {
            return PersonViewHolder(
                ItemSearchPersonBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
        }

        override fun onBindViewHolder(holder: PersonViewHolder, position: Int) {
            holder.bind(getItem(position), onPersonClick)
        }

        companion object {
            private const val CoverSourceEdge = 768
            private const val CoverDecodePx = 512
            private const val CoverCacheKb = 8 * 1024

            /** Process-wide circular-cover cache shared by all search-people rows. */
            private val coverCache = object : LruCache<String, Bitmap>(CoverCacheKb) {
                override fun sizeOf(key: String, bitmap: Bitmap): Int = bitmap.allocationByteCount / 1024
            }

            /** Outlives individual holders; in-flight decode work is cancelled on rebind. */
            private val coverScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

            /** Center-crops [source] to a circle (search-people rows are circular; People tiles are square). */
            private fun circleMask(source: Bitmap): Bitmap {
                val size = minOf(source.width, source.height)
                val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(output)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
                paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
                val left = (source.width - size) / 2
                val top = (source.height - size) / 2
                canvas.drawBitmap(
                    source,
                    Rect(left, top, left + size, top + size),
                    Rect(0, 0, size, size),
                    paint
                )
                return output
            }
        }

        class PersonViewHolder(
            private val binding: ItemSearchPersonBinding
        ) : RecyclerView.ViewHolder(binding.root) {
            private var coverJob: Job? = null
            private var coverKey: String? = null

            fun bind(person: SearchPersonPreview, onClick: (SearchPersonPreview) -> Unit) {
                binding.personName.text = person.displayName
                binding.personName.visibility =
                    if (person.displayName.isNullOrBlank()) View.GONE else View.VISIBLE
                val image = binding.personFace
                coverJob?.cancel()
                coverJob = null
                coverKey = null
                Glide.with(image.context).clear(image)
                val placeholder = ColorDrawable(Color.rgb(41, 41, 41))
                val photoUri = person.photoUri
                val bbox = person.bboxJson?.let(::parseBbox)
                if (photoUri == null) {
                    image.setImageDrawable(placeholder)
                } else if (bbox != null && person.detectionWidth > 0 && person.detectionHeight > 0) {
                    // Same pipeline as PersonAlbumsActivity: region-decode the original photo at
                    // CoverSourceEdge (full-quality face crop), circle-mask, LRU-cache. Glide's
                    // whole-photo downsample + crop stays as the fallback.
                    val key = "${person.faceId}:${person.bboxJson}"
                    coverKey = key
                    val cached = coverCache.get(key)
                    if (cached != null) {
                        image.setImageBitmap(cached)
                    } else {
                        image.setImageDrawable(placeholder)
                        coverJob = coverScope.launch {
                            val decoded = withContext(Dispatchers.IO) {
                                runCatching {
                                    OriginalFaceCoverDecoder.decode(
                                        image.context.applicationContext,
                                        photoUri,
                                        bbox,
                                        person.detectionWidth,
                                        person.detectionHeight,
                                        CoverSourceEdge,
                                        rotationDegrees = person.rotationDegrees
                                    )
                                }.getOrNull()
                            }
                            if (decoded != null) {
                                val circular = circleMask(decoded)
                                coverCache.put(key, circular)
                                if (coverKey == key) image.setImageBitmap(circular)
                            } else if (coverKey == key) {
                                loadGlideCover(image, photoUri, bbox, person.detectionWidth, person.detectionHeight, placeholder, person.rotationDegrees)
                            }
                        }
                    }
                } else {
                    loadGlideCover(image, photoUri, bbox, person.detectionWidth, person.detectionHeight, placeholder, person.rotationDegrees)
                }
                binding.root.setOnClickListener { onClick(person) }
            }

            /** Fallback path: Glide decode + face crop (mirrors PersonAlbumsActivity's fallback). */
            private fun loadGlideCover(
                image: ImageView,
                photoUri: Uri,
                bbox: FloatArray?,
                detectionWidth: Int,
                detectionHeight: Int,
                placeholder: ColorDrawable,
                rotationDegrees: Int = 0
            ) {
                val request = Glide.with(image.context)
                    .load(photoUri)
                    .override(CoverDecodePx, CoverDecodePx)
                    .format(DecodeFormat.PREFER_ARGB_8888)
                    .placeholder(placeholder)
                if (bbox != null && detectionWidth > 0 && detectionHeight > 0) {
                    request
                        .transform(
                            FaceCropTransform(bbox, detectionWidth, detectionHeight, rotationDegrees = rotationDegrees),
                            CircleCrop()
                        )
                        .into(image)
                } else {
                    request.circleCrop().into(image)
                }
            }

            private fun parseBbox(json: String): FloatArray? = runCatching {
                val arr = org.json.JSONArray(json)
                floatArrayOf(
                    arr.getDouble(0).toFloat(),
                    arr.getDouble(1).toFloat(),
                    arr.getDouble(2).toFloat(),
                    arr.getDouble(3).toFloat()
                )
            }.getOrNull()
        }
    }

    class RecentSearchesViewHolder(
        private val binding: ItemSearchRecentSearchesBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(cell: GalleryCell.RecentSearches) {
            binding.recentClearAll.setOnClickListener { cell.onClearAll() }
            binding.recentRows.removeAllViews()
            val inflater = LayoutInflater.from(binding.root.context)
            cell.queries.forEach { query ->
                val rowBinding = ItemSearchRecentRowBinding.inflate(inflater, binding.recentRows, false)
                rowBinding.recentQuery.text = query
                rowBinding.recentRowRoot.setOnClickListener { cell.onQueryClick(query) }
                rowBinding.recentRemove.setOnClickListener { cell.onRemove(query) }
                binding.recentRows.addView(rowBinding.root)
            }
        }
    }


    class SmartAlbumOnboardingViewHolder(
        binding: ItemSmartAlbumOnboardingBinding,
        onCreateSmartAlbum: () -> Unit,
        onDismiss: () -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.onboardingCreateBtn.setOnClickListener { onCreateSmartAlbum() }
            binding.root.setOnClickListener { onCreateSmartAlbum() }
            binding.onboardingDismissBtn.setOnClickListener { onDismiss() }
        }
    }

    class FolderViewHolder(
        private val binding: ItemFolderBinding,
        private val onFolderClick: (FolderNode) -> Unit,
        private val onFolderExpandClick: (FolderNode) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(node: FolderNode, showFolderSize: Boolean) {
            binding.folderName.text = node.name
            val media = when {
                node.imageCount > 0 && node.videoCount > 0 ->
                    "${node.imageCount} photos · ${node.videoCount} videos"
                node.imageCount == 1 -> "1 photo"
                node.imageCount > 1 -> "${node.imageCount} photos"
                node.videoCount == 1 -> "1 video"
                else -> "${node.videoCount} videos"
            }
            val folders = when (node.folderCount) {
                0 -> null
                1 -> "1 subfolder"
                else -> "${node.folderCount} subfolders"
            }
            val size = node.sizeBytes.takeIf { showFolderSize && it > 0L }?.let(::formatStorageSize)
            binding.folderCount.text = listOfNotNull(media, folders, size).joinToString(" · ")
            val indentDp = node.depth.coerceAtMost(MAX_VISIBLE_FOLDER_DEPTH) * FOLDER_INDENT_DP
            val indentPx = (indentDp * binding.root.resources.displayMetrics.density).toInt()
            binding.folderIndent.layoutParams = binding.folderIndent.layoutParams.apply {
                width = indentPx
            }

            if (node.coverUri != null) {
                binding.folderPlaceholderIcon.visibility = View.GONE
                Glide.with(binding.folderThumbnail)
                    .load(node.coverUri)
                    .format(DecodeFormat.PREFER_RGB_565)
                    .centerCrop()
                    .placeholder(ColorDrawable(Color.rgb(17, 17, 17)))
                    .into(binding.folderThumbnail)
            } else {
                Glide.with(binding.folderThumbnail).clear(binding.folderThumbnail)
                binding.folderThumbnail.setImageDrawable(ColorDrawable(Color.rgb(17, 17, 17)))
                binding.folderPlaceholderIcon.visibility = View.VISIBLE
            }

            if (node.isLeaf) {
                binding.folderExpandIcon.visibility = View.GONE
                binding.folderExpandIcon.setOnClickListener(null)
                binding.root.setOnClickListener { onFolderClick(node) }
            } else {
                binding.folderExpandIcon.visibility = View.VISIBLE
                binding.folderExpandIcon.setImageResource(
                    if (node.expanded) R.drawable.ic_fluent_chevron_down_24_regular else R.drawable.ic_fluent_chevron_right_24_regular
                )
                binding.folderExpandIcon.contentDescription = binding.root.context.getString(
                    if (node.expanded) R.string.folder_collapse else R.string.folder_expand,
                    node.name
                )
                binding.root.setOnClickListener { onFolderClick(node) }
                binding.folderExpandIcon.setOnClickListener { onFolderExpandClick(node) }
            }
        }

        private fun formatStorageSize(bytes: Long): String {
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var unit = 0
            while (value >= 1024.0 && unit < units.lastIndex) {
                value /= 1024.0
                unit++
            }
            if (unit == 0) return "$bytes B"
            val pattern = if (value >= 10.0) "%.0f %s" else "%.1f %s"
            return String.format(java.util.Locale.getDefault(), pattern, value, units[unit])
        }
    }

    companion object {
        private const val FOLDER_INDENT_DP = 20
        private const val MAX_VISIBLE_FOLDER_DEPTH = 4
        private const val PayloadSelection = "payload_selection"
        private const val StateRowDp = 360f

        /**
         * The height a full-span state row (empty, loading) may take. Its layout measures 360dp, which
         * is a sideways phone's entire window, and a row taller than the grid leaves the screen
         * scrollable in order to show nothing.
         */
        internal fun stateRowHeightPx(context: android.content.Context): Int = Responsive.bodyHeightPx(
            context,
            (StateRowDp * context.resources.displayMetrics.density).toInt()
        )

        const val ViewTypeHeader = 1
        const val ViewTypePhoto = 2
        const val ViewTypeCollage = 3
        const val ViewTypeAlbum = 4
        const val ViewTypeEmpty = 5
        const val ViewTypePinnedAlbumsHeader = 6
        const val ViewTypeFolder = 7
        const val ViewTypeSmartOnboarding = 8
        const val ViewTypeSortRow = 9
        const val ViewTypeSearchSection = 10
        const val ViewTypeLoading = 11
        const val ViewTypeIndexBanner = 12
        const val ViewTypeSuggestionChips = 13
        const val ViewTypePeopleRow = 14
        const val ViewTypeTimeFilters = 15
        const val ViewTypeContentShortcuts = 16
        const val ViewTypeRecentSearches = 17

        private fun formatDuration(durationMs: Long): String {
            val totalSeconds = durationMs / 1000
            val minutes = totalSeconds / 60
            val seconds = totalSeconds % 60
            return String.format("%d:%02d", minutes, seconds)
        }

        private const val GIF_BADGE_LABEL = "GIF"

        private fun isGifMime(mimeType: String?): Boolean = mimeType.equals("image/gif", ignoreCase = true)
    }
}
