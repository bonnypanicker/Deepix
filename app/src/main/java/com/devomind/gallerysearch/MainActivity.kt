package com.devomind.gallerysearch

import android.Manifest
import android.animation.ValueAnimator
import android.app.RecoverableSecurityException
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.Trace
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.devomind.gallerysearch.databinding.ActivityMainBinding
import com.devomind.gallerysearch.db.PersonEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: ImageAdapter
    private lateinit var favoritesStore: FavoritesStore
    private lateinit var albumPinStore: AlbumPinStore
    private lateinit var collectionAlbumStore: CollectionAlbumStore
    private var imageEncoder: ImageEncoder? = null
    private var nsfwClassifier: NsfwClassifier? = null
    private var nsfwComputeJob: Job? = null
    private var textEncoder: TextEncoder? = null
    // Tracks the one-shot text-encoder load — the search critical path. The ~135 MB models are
    // only warmed eagerly when a background index pass will run; otherwise they load lazily on the
    // first search so idle/paused cold starts stay light. Completes true once the text encoder is
    // attached, false if the load failed.
    private var encodersReady: kotlinx.coroutines.CompletableDeferred<Boolean>? = null
    // The vision model (72 MB) is only needed by image-to-image search, so it loads after — and
    // never blocks — a text query. Null until that load has been requested.
    private var visionEncodersReady: kotlinx.coroutines.CompletableDeferred<Boolean>? = null
    private var repository: GalleryRepository? = null
    private var dbRepository: DbRepository? = null
    private var albums: List<GalleryRepository.Album> = emptyList()
    private var imageItems: List<GalleryRepository.MediaItem> = emptyList()
    /** The album covers the user has chosen by hand, kept outside the repository so the
     *  gallery can set one without reaching into the library's own state. */
    private val albumCoverStore by lazy { AlbumCoverStore(this) }
    private var collectionItems: List<GalleryRepository.MediaItem> = emptyList()
    private var videoItems: List<GalleryRepository.MediaItem> = emptyList()
    private var allUris: List<Uri> = emptyList()
    /** Only the in-scope photos, i.e. what indexing actually covers. [allUris] is the whole library. */
    private var indexScopeUris: List<Uri> = emptyList()
    /**
     * In-scope photos a completed pass still didn't embed — corrupt files, unsupported codecs.
     * Retrying them on every refresh is what spun the worker; skip them until the app restarts.
     */
    private var permanentlyUnindexedUris: Set<Uri> = emptySet()
    private var allTags: List<com.devomind.gallerysearch.db.TagEntity> = emptyList()
    private var tagUriMap: Map<Long, Set<String>> = emptyMap()
    /** The viewer edits tags as Room-only writes this screen never observes — set on resume. */
    private var tagCacheStale = false
    private var currentAlbum: GalleryRepository.Album? = null
    private var currentFolder: FolderNode? = null
    private var currentCollectionAlbum: CollectionAlbum? = null
    private var collectionAlbums: List<CollectionAlbum> = emptyList()
    /** Non-persisted virtual collection, rebuilt from the Room face index. */
    private var peopleCollection: GalleryRepository.Album? = null
    private var peopleCollectionRefreshGeneration = 0
    private var lastFaceIndexPeopleRefresh = -1
    /** Prevent worker callbacks from rendering or pruning pins before MediaStore is loaded. */
    private var librarySnapshotReady = false
    private var mediaObserverRegistered = false
    private val libraryRefreshMutex = Mutex()
    private val mediaRefreshScheduler by lazy {
        MediaRefreshScheduler(lifecycleScope) {
            refreshVisibleItems(onlyIfMediaChanged = true)?.join()
        }
    }
    private val mediaObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            mediaRefreshScheduler.onMediaChanged()
        }
    }

    /**
     * The MediaStore provider root, built from [MediaStore.AUTHORITY] instead of
     * [MediaStore.AUTHORITY_URI]. That field only exists from API 29, and a static read of it is
     * resolved by the runtime, not inlined — so on Android 8/9 it throws `NoSuchFieldError` at launch,
     * before the first frame, which is the crash 26–28 devices reported. `AUTHORITY` has been a
     * compile-time String since API 1, so the URI is the same value ("content://media") on every level.
     */
    private val mediaStoreAuthorityUri: Uri = Uri.parse("content://${MediaStore.AUTHORITY}")
    private var folderTreeRoots = listOf<FolderNode>()
    /**
     * The folder tree as album resolution sees it, held against the exact [collectionItems] list it
     * was built from: a media change or a hide installs a new list, which rebuilds it. The Albums page
     * re-renders often against an unchanged library, and this walk is a folder album's whole cost.
     */
    private var albumFolderTree: Pair<List<GalleryRepository.MediaItem>, List<FolderNode>>? = null
    private var folderSort = FolderSort.Name
    private var currentMode = Mode.Browse
    private var preAlbumDetailSection = Section.Collection
    private var activeSection = Section.Collection
    private var openSafeAfterInitialRender = false

    /** Sections whose landing page is a date-sorted timeline the LIMIT preview can paint. */
    private val previewableSections = setOf(Section.Collection, Section.Videos, Section.Favorites)

    /** True while the visible grid came from the startup LIMIT preview, until the full library lands. */
    private var firstFrameWasPreview = false
    private var searchMode = SearchMode.Hybrid
    private var searchJob: Job? = null
    private var searchDebounceJob: Job? = null
    /** The Locations card resolves after the first paint — see [scheduleLocationSection]. */
    private var locationSectionJob: Job? = null
    private var renderJob: Job? = null
    private var lastProgressRefresh = -1
    private var indexRunning = false
    private var chargingPrefSnapshot = false
    private var settingsLaunchAccent: AccentPalette.Choice? = null
    private var pendingDeleteUris: List<Uri> = emptyList()
    private var pendingDeleteNeedsRetry = false
    /** Whether [pendingDeleteUris] is a permanent delete rather than a move to the Recycle Bin. */
    private var pendingDeletePermanent = false
    private val hiddenDeletedUris = linkedSetOf<Uri>()
    private var topInsetPx = 0
    private var bottomSystemInsetPx = 0
    private var imeBottomInsetPx = 0

    // Auto-hide chrome: the floating bars track scroll distance 1:1 (0 = fully visible,
    // 1 = fully translated out) and settle to the nearest state when the scroll stops. With
    // imageGrid's clipToPadding=false, photos flow into the vacated status-bar space.
    private var barProgress = 0f
    private var barAnimator: ValueAnimator? = null
    private var selectionActive = false
    /** How many tiles the last [renderSelectionState] was told about, so growth can be told from shrinkage. */
    private var selectionCount = 0
    /** One preview tip per selection session: it is shown when the selection first grows past one tile. */
    private var selectionPreviewHintShown = false

    // Infinite scroll state for search results
    // Supports lazy loading with 20 results per page, capped at 80 total
    private var fullSearchResults: List<PhotoSearchResult> = emptyList()
    private var searchSectionResults: List<SearchSectionResult> = emptyList()
    private var selectedSearchSection: SearchSection? = null
    /** Album filter shown above an open photo-grid search section; null = the unfiltered set. */
    private var selectedSearchAlbumId: String? = null
    /**
     * Whether the user picked an album pill during this query. Needed because null already means "All",
     * so the field alone cannot tell "no choice made yet" from "the user chose All" — and without it the
     * album-derived default overwrites an explicit All on the next render.
     */
    private var searchAlbumScopePicked = false
    private var searchLandingVisible = false
    private var currentDisplayedSearchResultCount = 0
    private var searchResultsMaster: List<PhotoSearchResult> = emptyList()
    private var imageSearchActive = false
    private var suppressSearchInput = false
    // "Alive" search bar: the empty-state hint crossfades through what search can do
    // (AI image search, metadata search) plus live indexing progress when a pass is running.
    private var searchHintIndex = 0
    private var indexProgressCurrent = 0
    private var indexProgressTotal = 0
    private var cleanupRunning = false
    private var cleanupQueued = false
    private var cleanupProgress = 0 to 0
    private var compressionPrepareRunning = false
    private var compressionCommitRunning = false
    private var compressionPrepareProgress = 0 to 0
    private var compressionCommitProgress = 0 to 0
    private var compressionBatchPhase: CompressionBatchStore.Phase? = null
    private var compressionReviewCount = 0
    private val searchHintRunnable = Runnable { cycleSearchHint() }
    private val activeFilters = LinkedHashSet<String>()

    // ---- Pre-query search empty state ----
    private var searchPeoplePreviews: List<SearchPersonPreview> = emptyList()
    private var recentSearchQueries: List<String> = emptyList()
    private var searchBinShortcutVisible = false
    /** True once people/recents/bin data has been loaded for this search session. */
    private var searchEmptyDataLoaded = false
    private var searchEmptyDataJob: Job? = null
    /** True while the index worker sits ENQUEUED/BLOCKED on constraints (not actively running). */
    private var indexQueued = false

    // Stable callback references: GalleryCell equality depends on them — fresh lambdas per render
    // would force every section to rebind on each indexing-progress tick.
    private val onSearchEmptyQueryClick: (String) -> Unit = { runSearchQuery(it) }
    private val onSearchPersonPreviewClick: (SearchPersonPreview) -> Unit = {
        PersonDetailActivity.launch(this, it.personId)
    }
    private val onSearchTimeFilterClick: (SearchTimeFilter) -> Unit = { filter ->
        if (filter.query.isBlank()) showYearPickerDialog() else runSearchQuery(filter.query)
    }
    private val onSearchDatePickerClick: () -> Unit = { showDatePickerDialog() }
    private val onSearchShortcutClick: (SearchShortcutItem) -> Unit = { item ->
        when (item.shortcut) {
            SearchShortcut.Videos -> navigateToSection(Section.Videos)
            SearchShortcut.Favorites -> navigateToSection(Section.Favorites)
            SearchShortcut.Screenshots -> runSearchQuery("is:screenshot")
            SearchShortcut.Selfies -> runSearchQuery("selfie")
            SearchShortcut.RecentlyDeleted -> startActivity(Intent(this, BinActivity::class.java))
        }
    }
    private val onRecentSearchRemove: (String) -> Unit = { query ->
        recentSearchQueries = recentSearchQueries.filterNot { it == query }
        refreshSearchEmptyStateIfVisible()
        lifecycleScope.launch(Dispatchers.IO) { dbRepository?.removeRecentSearch(query) }
    }
    private val onRecentSearchesClear: () -> Unit = {
        recentSearchQueries = emptyList()
        refreshSearchEmptyStateIfVisible()
        lifecycleScope.launch(Dispatchers.IO) { dbRepository?.clearRecentSearches() }
    }
    private val onIndexBannerDismiss: () -> Unit = {
        indexBannerDismissed = true
        refreshSearchEmptyStateIfVisible()
    }
    private val onIndexBannerClick: () -> Unit = {
        startActivity(Intent(this, IndexingActivity::class.java))
    }

    // Incremental (paged) loading of the browse timeline grid so large libraries render fast.
    private var pagedItems: List<GalleryRepository.MediaItem> = emptyList()
    private var pagedDisplayedCount = 0
    private var pagedLastDay: String? = null
    private var pagedContext: String? = null   // null = paging inactive (e.g. albums/folders/search)
    private var pagingInFlight = false
    private var pagedPrefixCount = 0            // non-timeline cells prepended (e.g. pinned header)
    // Day headers only make sense while the list is in date order; name/size orders go flat.
    private var pagedDateOrdered = true
    // Incremented only by a real user/content scroll. Async renders capture this before work
    // starts so a late completion cannot pull an active fling back to the first item.
    private var gridScrollRevision = 0L
    // Where the albums grid was scrolled when a detail page replaced it: the first visible cell
    // and its top offset. The Albums render consumes it once so Back lands where the user left off
    // instead of at the top; it is cleared whenever navigation leaves for another section, so a
    // fresh visit to the albums list still starts at the top.
    private var albumsGridScrollAnchor: Pair<Int, Int>? = null

    // Collage thumbnail scale (1..5); adjustable by pinch gesture + Settings. Cached here so the
    // justified-rows builder doesn't hit SharedPreferences per day-row.
    private var collageScaleLevel = DesignTokens.COLLAGE_SCALE_DEFAULT

    // The sort chip label the current paged listing was rendered with, kept so a width change can
    // rebuild the listing's already-displayed slice with the same affordance instead of a fresh one.
    private var pagedSortLabel = ""

    private val monthFormatter = DateTimeFormatter.ofPattern("MMM yyyy", Locale.getDefault())
        .withZone(ZoneId.systemDefault())
    private val dayFormatter = DateTimeFormatter.ofPattern("EEEE d", Locale.getDefault())
        .withZone(ZoneId.systemDefault())

    /**
     * The first-run tour owns the cold start it appears in, and its permissions page asks for media
     * access itself — so this callback usually lands on the already-granted path of
     * [requestGalleryPermission] and only has to bring the gallery up. Leaving the tour through Back
     * skips that asking, which is why the callback still runs the ordinary request flow, and the
     * result registry redelivers it after process death so a tour killed mid-way cannot leave
     * MainActivity with no permission path.
     */
    private val onboardingLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { requestGalleryPermission() }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.any { it.value } || StoragePermissions.hasPartialMediaAccess(this)) {
            initializeCore()
            maybeShowPartialAccessNotice()
            // The storage dialog has just been dismissed, so chaining the notification request
            // here (rather than concurrently in onCreate) makes it show on first launch.
            ensureNotificationPermission()
        } else {
            showPermissionDeniedDialog()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Optional: indexing/cleanup still run; this just enables their progress notifications. */ }

    private val viewerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        binding.imageGrid.cancelPendingInputEvents()
        val changed = result.data?.getBooleanExtra(ViewerActivity.ExtraContentChanged, false) == true
        if (changed) refreshVisibleItems()
    }

    private val cleanupLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val changed = result.data?.getBooleanExtra(SmartCleanupActivity.ExtraContentChanged, false) == true
        if (changed) refreshVisibleItems()
    }

    private val selectionPreviewLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // The preview changes nothing, but the grid underneath has been idle the whole time it was
        // covered — drop any input it was holding so the next tap lands on the tile it points at.
        binding.imageGrid.cancelPendingInputEvents()
    }

    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val accentChangedByResult =
            result.data?.getBooleanExtra(SettingsActivity.ExtraAccentChanged, false) == true
        // Compared against the accent in force, not the stored key: buying PRO can re-paint this screen
        // without that key moving at all (a paid choice that was being demoted to Azure).
        val accentChangedByPreference =
            settingsLaunchAccent != null && settingsLaunchAccent != AccentPalette.current(this)
        settingsLaunchAccent = null
        val accentChanged = accentChangedByResult || accentChangedByPreference
        if (accentChanged) recreate() else {
            applyBottomBarConfig()
            applyDisplaySettings()
        }
    }

    private val safeLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // Photos successfully moved into the Safe: remove the originals. They're already encrypted
        // in the vault, so this is a permanent delete — binning them would only leave a duplicate
        // in the Recycle Bin. Without all-files access it still goes through the platform
        // MediaStore consent flow.
        @Suppress("DEPRECATION")
        val imported = result.data?.getParcelableArrayListExtra<Uri>(SafeActivity.ExtraImportedUris)
        if (result.resultCode == RESULT_OK && !imported.isNullOrEmpty()) {
            deleteUris(imported, permanent = true)
        }
    }

    private val deleteRequestLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val uris = pendingDeleteUris
        val needsRetry = pendingDeleteNeedsRetry
        val permanent = pendingDeletePermanent
        pendingDeleteUris = emptyList()
        pendingDeleteNeedsRetry = false
        pendingDeletePermanent = false

        if (result.resultCode != RESULT_OK || uris.isEmpty()) return@registerForActivityResult
        if (needsRetry) {
            deleteUris(uris, afterApproval = true, permanent = permanent)
        } else {
            onDeleteCompleted(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        val splashScreen = installSplashScreen()
        // Hold the splash until the first gallery content is laid out (keepSplash
        // flips false in dismissLoadingOverlay), with a hard timeout as a safety net.
        splashScreen.setKeepOnScreenCondition { keepSplash }
        AccentPalette.apply(this)
        super.onCreate(savedInstanceState)
        // No requestWindowFeature() here: installSplashScreen() has already added
        // window content, and the theme (windowNoTitle=true) covers the title bar.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.BLACK

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.postDelayed({ keepSplash = false }, SPLASH_MAX_HOLD_MS)
        configureEdgeToEdge()

        // Process-death restore: reopen the section the user was browsing. Search/detail modes
        // restore to their parent section (their backing state is intentionally not persisted).
        if (savedInstanceState == null) {
            when (BottomBarConfig.defaultPage(this)) {
                BottomBarDestination.Collection -> activeSection = Section.Collection
                BottomBarDestination.Videos -> activeSection = Section.Videos
                BottomBarDestination.Albums -> activeSection = Section.Albums
                BottomBarDestination.Favorites -> activeSection = Section.Favorites
                BottomBarDestination.Folders -> activeSection = Section.Folders
                BottomBarDestination.Safe -> {
                    activeSection = Section.Collection
                    openSafeAfterInitialRender = true
                }
            }
        } else {
            savedInstanceState.getString(STATE_SECTION)?.let { saved ->
                activeSection = runCatching { Section.valueOf(saved) }.getOrDefault(activeSection)
            }
        }
        favoritesStore = FavoritesStore(this)
        albumPinStore = AlbumPinStore(this)
        collectionAlbumStore = CollectionAlbumStore(this)

        adapter = ImageAdapter(
            onPhotoClick = { item, view -> openMedia(item, view) },
            onSelectionChanged = ::renderSelectionState,
            onAlbumClick = ::openAlbum,
            onAlbumLongClick = ::showAlbumPinMenu,
            onFolderClick = ::openFolder,
            onFolderExpandClick = ::toggleFolderExpanded,
            onCreateSmartAlbum = { showCreateSmartAlbumDialog() },
            onDismissSmartAlbumOnboarding = {
                IndexPreferences.setSmartAlbumOnboardingDismissed(this)
                if (activeSection == Section.Albums && currentMode == Mode.Browse) renderAlbums()
            },
            onSortClick = { anchor -> onHeaderSortClick(anchor) },
            onSelectedLongClick = { item, view -> openSelectionPreview(item, view) }
        )
        adapter.useCollageLayout = IndexPreferences.isCollageLayout(this)
        applyDensityPreferences()
        adapter.showAlbumFolderSize = IndexPreferences.isShowAlbumFolderSize(this)
        collageScaleLevel = IndexPreferences.getCollageScale(this)

        val initialSpanCount = spanCountForLayout()
        val layoutManager = GridLayoutManager(this, initialSpanCount)
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = adapter.spanSizeAt(position, layoutManager.spanCount)
        }

        binding.imageGrid.layoutManager = layoutManager

        val scaleGestureListener = ThumbnailScaleGestureListener { zoomIn ->
            // Album cards aren't thumbnails; a pinch would resize every card on the albums page.
            // Checked per gesture step: the listing under this adapter changes at runtime.
            if (currentMode != Mode.Browse || activeSection != Section.Albums) {
                if (adapter.useCollageLayout) adjustCollageScale(zoomIn) else adjustGridColumns(zoomIn, layoutManager)
            }
        }
        val scaleGestureDetector = android.view.ScaleGestureDetector(this, scaleGestureListener)

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        val touchListener = View.OnTouchListener { _, event ->
            scaleGestureDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount > 1) {
                        adapter.endSelectionGesture()
                    }
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    adapter.endSelectionGesture()
                }
            }
            false
        }
        binding.imageGrid.setOnTouchListener(touchListener)

        binding.imageGrid.adapter = adapter
        binding.imageGrid.setHasFixedSize(true)
        binding.imageGrid.setItemViewCacheSize(12)
        // A rotation is handled in place (see the manifest's configChanges), so nothing is recreated
        // and the grid's new measured width is the first number that is certainly the new one —
        // onConfigurationChanged runs before the measure pass, where it would still read the old.
        binding.imageGrid.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val width = right - left
            if (width > 0 && width != oldRight - oldLeft) onGridWidthChanged(width)
        }
        // Photo/collage rows dominate fling churn; a deeper recycle pool avoids re-inflation
        // (the default pool keeps only 5 per view type).
        binding.imageGrid.recycledViewPool.setMaxRecycledViews(ImageAdapter.ViewTypePhoto, 24)
        binding.imageGrid.recycledViewPool.setMaxRecycledViews(ImageAdapter.ViewTypeCollage, 16)
        binding.fastScrollIndicator.attach(binding.imageGrid, adapter)

        binding.imageGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0) gridScrollRevision++
                if (dy <= 0) return
                val layoutManager = rv.layoutManager as GridLayoutManager
                val lastVisible = layoutManager.findLastVisibleItemPosition()
                val total = adapter.itemCount
                if (currentMode == Mode.Search) {
                    // Infinite scroll pagination for search results
                    if (fullSearchResults.isNotEmpty() &&
                        currentDisplayedSearchResultCount < fullSearchResults.size &&
                        lastVisible >= total - 6
                    ) {
                        paginateSearchResults()
                    }
                } else if (pagedContext != null) {
                    // Incremental loading of the browse timeline grid.
                    if (pagedDisplayedCount < pagedItems.size && lastVisible >= total - PAGE_PREFETCH_CELLS) {
                        paginateBrowse()
                    }
                }
            }
        })

        // Chrome auto-hide: the bars follow the scroll 1:1 — scrolling down slides them out at
        // the same rate as the content, scrolling up slides them back in — and they settle to the
        // nearer end-state when the scroll halts. The very top of the list always reveals them.
        binding.imageGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0 && canAutoHideBars()) {
                    val travelPx = maxOf(
                        binding.topOverlay.height.toFloat(),
                        binding.bottomPanel.height.toFloat()
                    )
                    if (travelPx > 0f) {
                        barAnimator?.cancel()
                        barProgress = (barProgress + dy / travelPx).coerceIn(0f, 1f)
                        applyBarTranslations()
                    }
                }
                if (barProgress > 0f) {
                    val layoutManager = rv.layoutManager as GridLayoutManager
                    val first = layoutManager.findViewByPosition(0)
                    if (layoutManager.findFirstVisibleItemPosition() == 0 && first != null &&
                        layoutManager.getDecoratedTop(first) >= rv.paddingTop - dp(8)
                    ) {
                        showBars()
                    }
                }
            }

            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState != RecyclerView.SCROLL_STATE_IDLE) return
                when {
                    barProgress > 0f && barProgress <= 0.5f -> showBars()
                    barProgress > 0.5f && barProgress < 1f -> hideBars()
                }
            }
        })

        bindChrome()
        applyBottomBarConfig()
        bindBackNavigation()
        // Notification permission is requested only after the storage-permission flow resolves —
        // Android drops a second runtime-permission dialog launched while the first is still
        // pending, which previously lost the notification prompt on first launch.
        // On the very first launch the tour goes first, and its result callback starts that flow.
        if (FirstRunActivity.shouldShow(this)) {
            onboardingLauncher.launch(FirstRunActivity.intent(this))
        } else {
            requestGalleryPermission()
        }
        observeIndexWorker()
        observeFaceIndexWorker()
        observeBackgroundWorkers()
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun bindChrome() {
        binding.menuBtn.setOnClickListener { binding.drawerLayout.openDrawer(GravityCompat.START) }
        binding.addAlbumBtn.setOnClickListener { showCreateAlbumMenu() }
        binding.searchSparkle.setOnClickListener {
            startActivity(Intent(this, IndexingActivity::class.java))
        }
        binding.searchTrailingBtn.setOnClickListener {
            if (currentMode == Mode.Search) submitSearch() else openSearch()
        }
        binding.searchClearBtn.setOnClickListener {
            if (currentMode == Mode.Search) onSearchClear()
        }

        binding.drawerCollection.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            navigateToSection(Section.Collection)
        }
        binding.drawerAlbums.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            navigateToSection(Section.Albums)
        }
        binding.drawerSearch.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            openSearch()
        }
        binding.drawerFolders.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            navigateToSection(Section.Folders)
        }
        binding.drawerSafe.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            openSafe()
        }
        binding.drawerSafe.visibility = if (FeatureFlags.SAFE_ENABLED) View.VISIBLE else View.GONE
        binding.drawerPeople.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, PersonAlbumsActivity::class.java))
        }
        binding.drawerBin.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, BinActivity::class.java))
        }
        binding.drawerBin.visibility = if (FeatureFlags.RECYCLE_BIN_ENABLED) View.VISIBLE else View.GONE
        binding.drawerSmartCleanup.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startSmartCleanup()
        }
        binding.drawerTaskCleanup.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startSmartCleanup()
        }
        binding.drawerTaskCompression.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            // The screen adopts the active batch with no hand-off; if it finished in the
            // meantime it just closes again.
            startActivity(Intent(this, CompressionActivity::class.java))
        }
        binding.drawerTaskIndexing.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            // The row is a status, and the Indexing page is where the work is controlled: it
            // carries the one pause/play toggle that covers pausing, resuming, starting and
            // re-indexing. Tapping a row of the background list to pause what it was reporting
            // was a surprise in a place the user was only reading.
            startActivity(Intent(this, IndexingActivity::class.java))
        }

        binding.drawerSettings.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            chargingPrefSnapshot = IndexPreferences.isChargingOnlyIndexing(this)
            settingsLaunchAccent = AccentPalette.current(this)
            settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
        }

        // The way back to a purchase from anywhere in the gallery. It is not a dead row once the verdict
        // is held either: the Pro page states the unlock and carries Restore, which is exactly what a new
        // phone or a refund needs.
        binding.drawerPro.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            ProPaywall.open(this)
        }

        // The row's label is a fact about the verdict, and the verdict can move while the drawer is shut
        // (a purchase through Play's sheet, a purchase offered from another screen, a refund). Re-reading
        // it as the drawer settles is the one moment that has to be right.
        binding.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) = updateDrawerState()
        })

        binding.bottomCollections.setOnClickListener { navigateToSection(Section.Collection) }
        binding.bottomAlbums.setOnClickListener { navigateToSection(Section.Albums) }
        binding.bottomFavorites.setOnClickListener { navigateToSection(Section.Favorites) }
        binding.bottomVideos.setOnClickListener { navigateToSection(Section.Videos) }
        binding.bottomFolders.setOnClickListener { navigateToSection(Section.Folders) }
        binding.bottomSafe.setOnClickListener { openSafe() }

        binding.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                searchDebounceJob?.cancel()
                recordRecentSearchQuery(effectiveQuery())
                submitSearch()
                true
            } else {
                false
            }
        }
        binding.searchInput.doAfterTextChanged { editable ->
            if (suppressSearchInput) return@doAfterTextChanged
            if (imageSearchActive) {
                imageSearchActive = false
                clearImageSearchThumb()
            }
            // Pause the rotating hint while typing; resume it once the field is empty again.
            if (editable.isNullOrEmpty()) startSearchHintCycle() else stopSearchHintCycle()
            updateSearchPillState()
            // searchPanel visibility is cosmetic (summary header); the session gate is the mode.
            if (currentMode == Mode.Search) {
                // The previous query's result owners are dropped, but its rendered cards are left on
                // screen (see showSearchPending): blanking the grid on every key made the cards
                // disappear and come back a debounce later, which reads as a flash.
                searchJob?.cancel()
                clearSearchPresentationForPendingInput()
                searchDebounceJob?.cancel()
                searchDebounceJob = lifecycleScope.launch {
                    delay(DesignTokens.SEARCH_INPUT_DEBOUNCE_MS)
                    if (currentMode == Mode.Search) {
                        submitSearch()
                    }
                }
            }
        }
        binding.searchInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && currentMode != Mode.Search) {
                openSearch()
            }
        }

        binding.selectAllBtn.setOnClickListener { adapter.selectAll() }
        binding.shareSelectionBtn.setOnClickListener { shareSelected() }
        binding.safeSelectionBtn.setOnClickListener { moveSelectedToSafe() }
        binding.deleteSelectionBtn.setOnClickListener { confirmDeleteSelected() }
    }

    private fun configureEdgeToEdge() {
        configureCutoutMode()
        // Grid content must start below the floating top overlay and stay scrollable above the
        // nav bar / keyboard. The overlay's height changes after the initial inset pass (title
        // hides in search, the summary panel collapses/expands), so sync on every overlay relayout
        // instead of a one-shot measurement — otherwise content lands underneath the search bar.
        val syncGridPadding = {
            binding.imageGrid.updatePadding(
                top = binding.topOverlay.height,
                bottom = maxOf(bottomSystemInsetPx, imeBottomInsetPx) + dp(84)
            )
        }
        binding.topOverlay.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) {
                syncGridPadding()
                // Translations scale with overlay height — re-apply on every relayout.
                applyBarTranslations()
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val systemInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topInsetPx = systemInsets.top
            bottomSystemInsetPx = systemInsets.bottom
            imeBottomInsetPx = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            binding.topOverlay.updatePadding(top = systemInsets.top)
            binding.drawerPanel.updatePadding(top = systemInsets.top + dp(28), bottom = systemInsets.bottom + dp(24))

            // IME changes (adjustResize) reflow the decor without changing the overlay's height,
            // while overlay relayouts cover padding/top changes; post so both happen post-layout.
            binding.topOverlay.post(syncGridPadding)
            binding.bottomPanel.updatePadding(bottom = systemInsets.bottom)
            binding.selectionBar.updatePadding(bottom = systemInsets.bottom)
            if (imeBottomInsetPx > 0 && barProgress > 0f) {
                // An opening keyboard implies the user wants the search UI — never trap it away.
                showBars()
            } else if (barProgress > 0f) {
                binding.bottomPanel.post { applyBarTranslations() }
            }
            insets
        }
    }

    private fun canAutoHideBars(): Boolean = !selectionActive && imeBottomInsetPx == 0

    private fun applyBarTranslations() {
        binding.topOverlay.translationY = -binding.topOverlay.height.toFloat() * barProgress
        binding.bottomPanel.translationY = binding.bottomPanel.height.toFloat() * barProgress
    }

    private fun showBars(animate: Boolean = true) = setBarProgress(0f, animate)

    private fun hideBars() = setBarProgress(1f, true)

    private fun setBarProgress(target: Float, animate: Boolean) {
        barAnimator?.cancel()
        if (!animate || barProgress == target) {
            barProgress = target
            applyBarTranslations()
            return
        }
        val distance = abs(target - barProgress)
        barAnimator = ValueAnimator.ofFloat(barProgress, target).apply {
            duration = (DesignTokens.MENU_FADE_DURATION_MS * distance).toLong().coerceAtLeast(60L)
            addUpdateListener { animator ->
                barProgress = animator.animatedValue as Float
                applyBarTranslations()
            }
            start()
        }
    }

    private fun configureCutoutMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val params = window.attributes
        params.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.attributes = params
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun bindBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.drawerLayout.isDrawerOpen(GravityCompat.START) -> binding.drawerLayout.closeDrawer(GravityCompat.START)
                    adapter.selectionCount > 0 -> adapter.clearSelection()
                    // Section grid returns to the category card landing before leaving search.
                    currentMode == Mode.Search && !searchLandingVisible && searchSectionResults.isNotEmpty() ->
                        showSearchLanding()
                    currentMode == Mode.Search && !binding.searchInput.text.isNullOrBlank() -> binding.searchInput.text?.clear()
                    currentMode == Mode.Search -> closeSearch(clearQuery = false)
                    currentMode == Mode.AlbumDetail -> {
                        currentAlbum = null
                        navigateToSection(preAlbumDetailSection)
                    }
                    currentMode == Mode.FolderDetail -> {
                        currentFolder = null
                        navigateToSection(preAlbumDetailSection)
                    }
                    currentMode == Mode.CollectionAlbumDetail -> {
                        currentCollectionAlbum = null
                        navigateToSection(preAlbumDetailSection)
                    }
                    else -> finish()
                }
            }
        })
    }

    private fun requestGalleryPermission() {
        val permissions = StoragePermissions.requiredMediaPermissions()
        if (StoragePermissions.hasMediaAccess(this)) {
            // Partial (API 34 "Select photos") counts as granted — don't re-prompt every launch.
            initializeCore()
            maybeShowPartialAccessNotice()
            // Storage already granted (no dialog shown) — safe to prompt for notifications now.
            ensureNotificationPermission()
        } else {
            permissionLauncher.launch(permissions)
        }
    }

    /** One-shot banner explaining that only selected photos are visible, with a fix action. */
    private fun maybeShowPartialAccessNotice() {
        if (!StoragePermissions.hasPartialMediaAccess(this)) return
        MetroBanner.show(
            this,
            "Showing only the photos you selected",
            actionLabel = "Manage",
            durationMs = 8000
        ) {
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    /** Denied outright: explain why the app can't run instead of dying with a toast. */
    private fun showPermissionDeniedDialog() {
        MetroDialog.confirm(
            context = this,
            title = "Photo access needed",
            message = "Pixa AI Gallery is a gallery — it can't show anything without permission to read " +
                "your photos and videos. Nothing ever leaves your phone.",
            positive = "Open settings",
            negative = "Exit",
            cancelable = false,
            onNegative = { finish() },
            onPositive = {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
                finish()
            }
        )
    }

    private fun initializeCore() {
        if (!mediaObserverRegistered) {
            contentResolver.registerContentObserver(mediaStoreAuthorityUri, true, mediaObserver)
            mediaObserverRegistered = true
        }
        // -------------------- TRACK A (UI critical path) --------------
        lifecycleScope.launch {
            try {
                // Repository constructors touch disk (prefs, filesDir) — keep them off the main thread.
                val repo = withContext(Dispatchers.IO) { GalleryRepository(applicationContext) }
                repository = repo
                dbRepository = withContext(Dispatchers.IO) { DbRepository(applicationContext) }
                collectionAlbums = withContext(Dispatchers.IO) { collectionAlbumStore.getAll() }

                // Two-stage startup: the landing timeline paints from a LIMIT-sized newest slice,
                // with the pinned-albums row resolved by a small bucket-filtered query so the
                // strip is complete on the very first frame. The full enumeration, People, and
                // search-only tag reads are intentionally held until that frame has had time to
                // draw. Starting every MediaStore/Room task at once made cold starts contend with
                // their own preview query on larger libraries. Non-timeline landings need the
                // complete snapshot for their counts and trees, so they still start full-first.
                val timelineLanding = currentMode == Mode.Browse && !openSafeAfterInitialRender &&
                    activeSection in previewableSections

                val full = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    loadLibrarySnapshot(repo)
                }
                val deferredTags = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    // Search-only N+1 read; nothing on the first-frame path consumes it.
                    val tags = dbRepository?.getAllTags().orEmpty()
                    tags to tags.associate { tag ->
                        tag.id to dbRepository?.getMediaUrisForTag(tag.id).orEmpty().toSet()
                    }
                }
                val deferredPeople = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    loadPeopleCollection()
                }
                val migrateFavorites = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    runCatching { favoritesStore.migrateLegacyIfNeeded() }
                        .onFailure { Log.w("MainActivity", "Favorite migration failed", it) }
                }

                if (timelineLanding) {
                    // Legacy favourites live in SharedPreferences on upgrades. A user who opens
                    // directly into Favorites should never see an empty transient page while the
                    // one-time Room migration is still queued; other landings stay fully async.
                    if (activeSection == Section.Favorites) {
                        migrateFavorites.start()
                        migrateFavorites.join()
                    }
                    val pinnedIds = withContext(Dispatchers.IO) {
                        if (activeSection == Section.Collection) albumPinStore.getPinnedAlbumIds().toSet()
                        else emptySet()
                    }
                    val preview = async(Dispatchers.IO) {
                        repo.loadRecentSnapshot(emptySet(), PREVIEW_IMAGE_LIMIT, PREVIEW_VIDEO_LIMIT)
                    }
                    val pinnedAlbums = async(Dispatchers.IO) { repo.loadAlbumsForBucketIds(pinnedIds) }

                    val p = preview.await()
                    applyLibrarySnapshot(
                        LibrarySnapshot(pinnedAlbums.await(), p.imageItems, p.collectionItems, p.videoItems)
                    )
                    currentAlbum = null
                    lastProgressRefresh = -1
                    renderCurrentState()
                    firstFrameWasPreview = true

                    // Yield the main dispatcher so RecyclerView can commit and draw the preview
                    // before the heavy MediaStore and Room work takes over background resources.
                    delay(FIRST_FRAME_HEAD_START_DELAY_MS)
                }

                full.start()
                deferredTags.start()
                deferredPeople.start()
                migrateFavorites.start()

                // Stage 2: the full library, People, and tags roll in underneath what's on screen.
                val snapshot = full.await()
                // Cover-override housekeeping is a prefs pass with a possible disk write — kept
                // off the critical path, run here with the real album list to validate against.
                withContext(Dispatchers.IO) {
                    repo.cleanupAlbumCovers(snapshot.albums.map { it.id }.toSet())
                }
                applyLibrarySnapshot(snapshot)
                peopleCollection = deferredPeople.await()

                if (!firstFrameWasPreview) {
                    currentAlbum = null
                    lastProgressRefresh = -1
                    renderCurrentState()
                    if (openSafeAfterInitialRender) {
                        openSafeAfterInitialRender = false
                        binding.root.post { openSafe() }
                    }
                } else {
                    reconcileAfterFullSnapshot()
                }

                // Tags land whenever they land — only search reads them.
                val (tags, tagUris) = deferredTags.await()
                allTags = tags
                tagUriMap = tagUris
                primeMetadataIndexAsync()
            } catch (error: Throwable) {
                showFatalError(error)
                return@launch
            }

            mediaRefreshScheduler.onReady()

            // -------------------- TRACK B (model warm-up) -------------
            loadEncodersInBackground()

            // -------------------- TRACK C (index after first render) ----
            binding.root.post {
                startIndexingIfAllowed()
                maybeShowGridGestureHint()
            }
            // Model compatibility and vector-index repair are maintenance, not prerequisites for
            // showing the gallery. Let the initial UI settle before using their disk and CPU.
            binding.root.postDelayed(
                { (application as GallerySearchApp).scheduleFaceMaintenanceAfterStartup() },
                FACE_MAINTENANCE_START_DELAY_MS
            )
        }
    }

    /**
     * One-time discoverability hint for the grid gestures (pinch to resize, long-press to select).
     * Shown once after the first successful library render, never again after dismissal/timeout.
     */
    private fun maybeShowGridGestureHint() {
        if (IndexPreferences.wasHintShown(this, IndexPreferences.HINT_PINCH_GRID)) return
        if (collectionItems.isEmpty()) return  // nothing to gesture on; keep the hint for later
        IndexPreferences.setHintShown(this, IndexPreferences.HINT_PINCH_GRID)
        IndexPreferences.setHintShown(this, IndexPreferences.HINT_LONG_PRESS_SELECT)
        MetroBanner.show(
            this,
            "Pinch to resize the grid · long-press a photo to select",
            actionLabel = "Got it",
            durationMs = 8000
        )
    }

    private fun loadEncodersInBackground() {
        // The text encoder (64 MB) dominates cold-start memory pressure, so it is only warmed
        // eagerly when a background index pass is actually going to run. When indexing is paused,
        // stopped, or complete, it waits for the user to search — so an idle/paused cold start
        // opens fast instead of reloading the model against the first frames. The vision session
        // is never warmed here; IndexWorker builds its own and image-to-image loads it on demand.
        // The readiness check reads the whole on-disk embedding index (and can block on a still
        // warming SharedPreferences load), so it must not run on the main thread — it once stalled
        // the first frame by seconds.
        lifecycleScope.launch {
            if (shouldRunBackgroundIndexing()) {
                ensureEncodersLoaded(warmupDelayMs = ENCODER_WARMUP_DELAY_MS)
            } else {
                maybeStartBackgroundIndexing()   // updates paused/idle status text + drawer label
            }
        }
    }

    /**
     * Loads the text encoder and the on-disk embedding caches exactly once, then wires them
     * into the repository. Safe to call from multiple entry points: returns the same in-flight
     * [CompletableDeferred] so callers can await readiness. On failure the guard is reset so the
     * next search can retry. [warmupDelayMs] lets the eager (indexing) path yield to the first
     * frames. The vision encoder is not loaded here at all — see [loadVisionEncoder].
     */
    private fun ensureEncodersLoaded(
        warmupDelayMs: Long = 0
    ): kotlinx.coroutines.CompletableDeferred<Boolean> {
        encodersReady?.let { return it }
        val ready = kotlinx.coroutines.CompletableDeferred<Boolean>()
        encodersReady = ready
        lifecycleScope.launch {
            if (warmupDelayMs > 0) delay(warmupDelayMs)
            val sharedEncoders = (application as GallerySearchApp).sharedEncoders
            val text = withContext(Dispatchers.IO) {
                // Persist the fixed ORT thread count before encoder construction so every startup
                // path uses the same session configuration without paying benchmark latency.
                ThreadBenchmark.getOrBenchmark(applicationContext)
                runCatching { sharedEncoders.getTextEncoder() }.getOrNull()
            }
            if (text == null) {
                Log.w(TAG, "Text encoder failed to load; semantic search disabled.")
                encodersReady = null      // allow a retry on the next search
                ready.complete(false)
                // Metadata/filename search still works — say so instead of failing silently.
                MetroBanner.show(
                    this@MainActivity,
                    "AI engine couldn't load — search by name and date still works",
                    durationMs = 6000
                )
                return@launch
            }
            textEncoder = text
            // Text only: the vision encoder is attached by [loadVisionEncoder] when something that
            // needs it asks, and attachEncoders leaves a null image argument untouched.
            repository?.attachEncoders(null, text)
            withContext(Dispatchers.IO) {
                repository?.loadCachedIndexForUris(allUris)
                repository?.loadCachedMetadataIndexForUris(allUris)
            }
            ready.complete(true)
            // If the user was already searching (metadata-only until now), re-run to add AI results.
            if (currentMode == Mode.Search && !binding.searchInput.text.isNullOrBlank()) {
                submitSearch()
            }
            maybeStartBackgroundIndexing()
        }
        return ready
    }

    /**
     * Loads the vision encoder — the only thing that needs it is image-to-image search, which
     * awaits this call. Nothing on the text-search path starts it: its OrtSession is a second
     * 72 MB asset read plus graph parse, and paying that beside a query's scoring pass is exactly
     * the latency the text path is meant to avoid. Idempotent: returns the same in-flight deferred,
     * or an already-completed one when the encoder is attached. Indexing is unaffected — IndexWorker
     * builds its own repository and encodes through the process-wide SharedEncoders cache.
     */
    private fun loadVisionEncoder(): kotlinx.coroutines.CompletableDeferred<Boolean> {
        imageEncoder?.let { return kotlinx.coroutines.CompletableDeferred(true) }
        visionEncodersReady?.let { return it }
        val ready = kotlinx.coroutines.CompletableDeferred<Boolean>()
        visionEncodersReady = ready
        lifecycleScope.launch {
            val sharedEncoders = (application as GallerySearchApp).sharedEncoders
            val image = withContext(Dispatchers.IO) {
                // Acquired through the shared holder so an indexing pass finishing at this moment can't
                // release the session we're about to attach.
                runCatching { sharedEncoders.acquireVisionEncoder() }.getOrNull()
            }
            if (image == null) {
                Log.w(TAG, "Vision encoder failed to load; image-to-image search disabled.")
                visionEncodersReady = null    // allow a retry on the next request
                ready.complete(false)
                return@launch
            }
            imageEncoder = image
            repository?.attachEncoders(image, textEncoder)
            ready.complete(true)
        }
        return ready
    }

    /**
     * Indexing begins on its own. The tour already told the user what the scan does and where it runs,
     * and [enqueueBackgroundIndexing] records that as consent, so a first launch starts quietly instead
     * of interrupting with a dialog. A deliberate pause or stop still holds until the user says
     * otherwise.
     */
    private fun startIndexingIfAllowed() {
        if (IndexPreferences.isIndexPaused(applicationContext)) {
            updateIndexingRow()
            return
        }
        // User explicitly stopped indexing — don't silently restart it.
        if (IndexPreferences.isIndexStopped(applicationContext)) {
            updateIndexingRow()
            return
        }
        if (IndexPreferences.isIndexConsentGiven(applicationContext)) {
            lifecycleScope.launch { maybeStartBackgroundIndexing() }
        } else {
            enqueueBackgroundIndexing(showBanner = false)
        }
    }

    private fun resumeIndexing() {
        IndexPreferences.setIndexPaused(this, false)
        IndexPreferences.setIndexStopped(this, false)
        // REPLACE, not KEEP: a resume must adopt the folder scope and constraints as they are now,
        // instead of reviving an older queued spec that still points at the previous selection.
        enqueueIndexWork(ExistingWorkPolicy.REPLACE)
        updateIndexingRow()
        refreshSearchEmptyStateIfVisible()
        MetroBanner.show(this, "Indexing resumed")
    }

    private fun updateIndexingRow() {
        val row = binding.drawerTaskIndexing
        val bar = binding.drawerTaskIndexingProgress
        if (!indexRunning && !IndexPreferences.isIndexPaused(this)) {
            row.visibility = View.GONE
            bar.visibility = View.GONE
            updateBackgroundHeaderVisibility()
            return
        }
        row.visibility = View.VISIBLE
        binding.drawerTaskIndexingStatus.text = when {
            indexRunning && indexProgressTotal > 0 ->
                getString(R.string.drawer_task_status_progress, indexProgressCurrent, indexProgressTotal)
            indexRunning ->
                if (IndexPreferences.isChargingOnlyIndexing(this)) {
                    getString(R.string.drawer_task_status_queued_charge)
                } else {
                    getString(R.string.drawer_task_status_starting)
                }
            else -> getString(R.string.drawer_task_status_paused)
        }
        if (indexRunning && indexProgressTotal > 0) {
            bar.isIndeterminate = false
            bar.max = indexProgressTotal
            bar.progress = indexProgressCurrent.coerceIn(0, indexProgressTotal)
            bar.visibility = View.VISIBLE
        } else if (indexRunning) {
            bar.isIndeterminate = true
            bar.visibility = View.VISIBLE
        } else {
            bar.visibility = View.GONE
        }
        updateBackgroundHeaderVisibility()
    }

    private fun enqueueIndexWork(policy: ExistingWorkPolicy, initialDelaySeconds: Long = 0) {
        IndexWorker.cancelStatusNotification(this)
        val request = IndexWorker.buildWorkRequest(this, initialDelaySeconds)
        WorkManager.getInstance(this).enqueueUniqueWork(INDEX_WORK_NAME, policy, request)
    }

    /** The gallery view always shows every photo — folder selection only affects AI indexing. */
    private suspend fun loadLibrarySnapshot(repo: GalleryRepository): LibrarySnapshot {
        // The repository hands every list back pre-sorted in the NewestFirst total order —
        // re-sorting here was a redundant O(n log n) pass on every startup and refresh.
        val full = repo.loadSnapshot(emptySet())
        return LibrarySnapshot(full.albums, full.imageItems, full.collectionItems, full.videoItems)
    }

    private fun applyLibrarySnapshot(snapshot: LibrarySnapshot) {
        val hidden = hiddenDeletedUris
        val visibleImages = snapshot.imageItems.filterNot { it.uri in hidden }
        val visibleCollection = snapshot.collectionItems.filterNot { it.uri in hidden }
        val visibleVideos = snapshot.videoItems.filterNot { it.uri in hidden }
        albums = snapshot.albums
        imageItems = visibleImages
        collectionItems = visibleCollection
        videoItems = visibleVideos
        allUris = visibleImages.map { it.uri }
        refreshIndexScopeUris()
        librarySnapshotReady = true
    }

    /**
     * The in-memory URI list the indexing gates compare against ("is there anything left to index?").
     * Kept as a function because the folder scope can change outside a library reload — returning from
     * the Indexing screen otherwise left the gates running against the previous selection.
     */
    private fun refreshIndexScopeUris() {
        val scope = IndexScopeStore.getFolderIds(applicationContext)
        indexScopeUris = if (scope.isEmpty()) allUris
        else imageItems.filter { it.bucketId in scope }.map { it.uri }
    }

    /**
     * Swaps the freshly loaded full library in under the LIMIT preview. On the landing timeline,
     * a displayed-prefix match lets pagination continue seamlessly into the rest of the library;
     * whatever is visible gets a re-render only while the user is still at the top of the grid,
     * so a scroll in progress is never yanked. Screens opened mid-window keep their content —
     * backing state is already updated and their next natural render picks it up.
     */
    private fun reconcileAfterFullSnapshot() {
        firstFrameWasPreview = false
        currentAlbum = currentAlbum?.let { current -> albums.firstOrNull { it.id == current.id } }
        if (currentMode != Mode.Browse) return

        val layoutManager = binding.imageGrid.layoutManager as? GridLayoutManager
        val atTop = layoutManager?.findFirstVisibleItemPosition().let { it == null || it <= 0 }
        if (!atTop || isFinishing) {
            // Scrolled away from the top: keep the viewport exactly where it is and roll the
            // People chip / refreshed pins into the strip in place instead of re-rendering.
            refreshPinnedStripInPlace()
            return
        }

        if (activeSection in previewableSections &&
            pagedContext != null &&
            SortManager.optionFor(this, "section:$activeSection") == SortOption.NewestFirst
        ) {
            val fullList = when (activeSection) {
                Section.Videos -> videoItems
                Section.Favorites -> favoriteItems
                else -> collectionItems
            }
            if (pagedItems.size <= fullList.size &&
                pagedItems.asSequence().zip(fullList.asSequence()).all { (a, b) -> a.uri == b.uri }
            ) {
                // The displayed slice is a true prefix of the full list: swap the backing list
                // without touching the visible cells.
                pagedItems = fullList
            }
        }
        // Brings in what the preview couldn't show: People chip, full album grid, folder tree.
        renderCurrentSection()
    }

    private val favoriteItems: List<GalleryRepository.MediaItem>
        get() {
            val favoriteKeys = favoritesStore.all()
            return collectionItems.filter { it.uri.toString() in favoriteKeys }
        }

    private val albumDetailItems: List<GalleryRepository.MediaItem>
        get() {
            val album = currentAlbum ?: return emptyList()
            val record = collectionAlbums.find { it.id == album.id }
            return if (record != null) {
                collectionAlbumItems(record)
            } else {
                collectionItems.filter { it.bucketId == album.id }
            }
        }

    private fun folderDetailItems(folder: FolderNode? = currentFolder): List<GalleryRepository.MediaItem> {
        return folder?.let { flattenFolderItems(it) }.orEmpty()
    }

    private fun flattenFolderItems(node: FolderNode): List<GalleryRepository.MediaItem> {
        return node.directItems + node.children.flatMap { flattenFolderItems(it) }
    }

    private fun currentSearchPhotoItems(): List<GalleryRepository.MediaItem> {
        return when {
            // Album context no longer narrows the pool: the whole library is searched and the
            // album pills scope the grid — the originating album's pill is auto-selected, and
            // every other album with hits stays one tap away.
            currentAlbum != null -> imageItems
            currentFolder != null -> folderDetailItems().filter { it.mediaType == GalleryRepository.MediaType.Image }
            activeSection == Section.Collection -> imageItems
            activeSection == Section.Favorites -> favoriteItems.filter { it.mediaType == GalleryRepository.MediaType.Image }
            activeSection == Section.Albums -> imageItems
            activeSection == Section.Folders -> imageItems
            else -> emptyList()
        }
    }

    private fun switchSection(section: Section) {
        searchJob?.cancel()
        searchDebounceJob?.cancel()
        renderJob?.cancel()

        // Reset search pagination state
        fullSearchResults = emptyList()
        currentDisplayedSearchResultCount = 0

        activeSection = section
        // A visit to another section ends the current albums listing for good; the scroll anchor
        // that a detail page left behind must not resurface on the next fresh Albums open.
        if (section != Section.Albums) albumsGridScrollAnchor = null
        currentAlbum = null
        currentFolder = null
        currentCollectionAlbum = null
        adapter.clearSelection()
        if (currentMode == Mode.Search) {
            updateSearchMetaText()
            submitSearch()
        } else {
            renderCurrentSection()
        }
    }

    private fun navigateToSection(section: Section) {
        if (currentMode == Mode.Search) {
            // Leaving search for a section abandons what was typed — the back gesture already empties
            // the box, and a query left behind would reappear the next time search opens.
            suppressSearchInput = true
            binding.searchInput.text?.clear()
            suppressSearchInput = false
            closeSearch(clearQuery = false)
        }
        switchSection(section)
    }

    /**
     * Rebuilds whatever is on screen. [keepViewport] is for refreshes of the current listing —
     * media changes, index passes, edits made in the viewer — which must leave the user where they
     * were. Navigation calls it without it and lands at the top.
     */
    private fun renderCurrentState(keepViewport: Boolean = false) {
        when (currentMode) {
            Mode.Browse -> renderCurrentSection(keepViewport)
            Mode.AlbumDetail -> currentAlbum?.let { renderAlbumDetail(it, keepViewport) }
                ?: renderCurrentSection(keepViewport)
            Mode.FolderDetail -> currentFolder?.let { renderFolderDetail(it, keepViewport) }
                ?: renderCurrentSection(keepViewport)
            Mode.CollectionAlbumDetail -> currentCollectionAlbum?.let {
                renderCollectionAlbumDetail(it, keepViewport)
            } ?: renderCurrentSection(keepViewport)
            Mode.Search -> openSearch()
        }
    }

    private fun renderCurrentSection(keepViewport: Boolean = false) {
        when (activeSection) {
            Section.Collection -> renderMediaSection(
                title = "collections",
                items = collectionItems,
                emptyCell = GalleryCell.Empty(
                    text = "No photos yet",
                    hint = "Photos and videos on this device show up here automatically.",
                    iconRes = R.drawable.ic_deepix_collections_24_regular
                ),
                keepViewport = keepViewport
            )
            Section.Videos -> renderMediaSection(
                title = "videos",
                items = videoItems,
                emptyCell = GalleryCell.Empty(
                    text = "No videos yet",
                    hint = "Videos you record or save appear here.",
                    iconRes = R.drawable.ic_fluent_video_24_regular
                ),
                keepViewport = keepViewport
            )
            Section.Albums -> renderAlbums(keepViewport)
            Section.Favorites -> renderMediaSection(
                title = "favorites",
                items = favoriteItems,
                emptyCell = GalleryCell.Empty(
                    text = "No favorites yet",
                    hint = "Tap the heart on any photo to keep it here.",
                    iconRes = R.drawable.ic_fluent_heart_24_regular
                ),
                keepViewport = keepViewport
            )
            Section.Folders -> renderFolders(keepViewport)
        }
    }

    private fun renderFolders(keepViewport: Boolean = false) {
        currentMode = Mode.Browse
        pagedContext = null  // folder tree is not a paged timeline
        binding.searchPanel.visibility = View.GONE
        updateTopBarForMode("folders")
        updateDrawerState()
        updateBottomPanelState()
        showBottomPanel()

        val previousExpanded = collectExpandedStates(folderTreeRoots)
        val roots = buildFolderTree(collectionItems, previousExpanded)
        folderTreeRoots = roots
        val cells = flattenFolderNodes(roots)
        // A refresh rebuilds the same tree; keep the folder the user was looking at.
        val inPlaceAnchor = if (
            keepViewport && adapter.cells.any { it is GalleryCell.FolderCell }
        ) currentGridAnchor() else null
        adapter.replaceCells(
            if (cells.isEmpty()) {
                listOf(
                    GalleryCell.Empty(
                        text = "No folders yet",
                        hint = "Folders that contain photos or videos appear here.",
                        iconRes = R.drawable.ic_fluent_folder_24_regular
                    )
                )
            } else {
                cells
            }
        )
        if (inPlaceAnchor != null && inPlaceAnchor.first < adapter.itemCount) {
            scrollGridTo(inPlaceAnchor.first, inPlaceAnchor.second)
        } else {
            resetGridToTop()
        }
        updateFastScrollVisibility()
    }

    /**
     * The folder a media row lives in, as storage-relative segments.
     * - Strips absolute storage prefixes (e.g. /storage/emulated/0/, /sdcard/).
     * - Drops the filename so files are grouped under their parent directory.
     * Falls back to the bucket name for items that have no usable path.
     *
     * The rules live in [AlbumRules.folderSegments] with the volume patterns compiled once; this method
     * used to compile three regexes per photo, which is what froze an old phone the first time an album
     * folder tree had to be built.
     */
    private fun folderSegmentsFor(
        path: String,
        bucketName: String,
        displayName: String?
    ): List<String> = AlbumRules.folderSegments(path, bucketName, displayName)

    private fun buildFolderTree(
        items: List<GalleryRepository.MediaItem>,
        expandedStates: Map<String, Boolean> = emptyMap()
    ): List<FolderNode> {
        data class MutableNode(
            val name: String,
            val path: String,
            val depth: Int,
            val directItems: MutableList<GalleryRepository.MediaItem> = mutableListOf(),
            val children: MutableMap<String, MutableNode> = mutableMapOf()
        )

        val roots = mutableMapOf<String, MutableNode>()
        items.forEach { item ->
            val segments = folderSegmentsFor(item.path, item.bucketName, item.displayName)
            if (segments.isEmpty()) return@forEach

            val rootName = segments.first()
            val root = roots.getOrPut(rootName) { MutableNode(rootName, rootName, 0) }
            var current = root
            for (i in 1 until segments.size) {
                val segment = segments[i]
                val childPath = segments.take(i + 1).joinToString("/")
                current = current.children.getOrPut(segment) { MutableNode(segment, childPath, i) }
            }
            current.directItems += item
        }

        fun toFolderNode(node: MutableNode): FolderNode {
            val childNodes = sortFolderNodes(node.children.values.map { toFolderNode(it) })
            val count = node.directItems.size + childNodes.sumOf { it.itemCount }
            val directCover = node.directItems.maxByOrNull { it.dateMillis }
            val newestChild = childNodes.maxByOrNull { it.latestDateMillis }
            val cover = directCover?.uri ?: newestChild?.coverUri
            return FolderNode(
                path = node.path,
                name = node.name,
                depth = node.depth,
                coverUri = cover,
                itemCount = count,
                imageCount = node.directItems.count { it.mediaType == GalleryRepository.MediaType.Image } +
                    childNodes.sumOf { it.imageCount },
                videoCount = node.directItems.count { it.mediaType == GalleryRepository.MediaType.Video } +
                    childNodes.sumOf { it.videoCount },
                folderCount = childNodes.size + childNodes.sumOf { it.folderCount },
                sizeBytes = node.directItems.sumOf { it.sizeBytes } + childNodes.sumOf { it.sizeBytes },
                latestDateMillis = maxOf(
                    node.directItems.maxOfOrNull { it.dateMillis } ?: 0L,
                    childNodes.maxOfOrNull { it.latestDateMillis } ?: 0L
                ),
                directItems = node.directItems,
                expanded = expandedStates[node.path] ?: (node.depth == 0),
                children = childNodes
            )
        }

        return sortFolderNodes(roots.values.map { toFolderNode(it) })
    }

    private fun sortFolderNodes(nodes: List<FolderNode>): List<FolderNode> = when (folderSort) {
        FolderSort.Name -> nodes.sortedBy { it.name.lowercase(Locale.getDefault()) }
        FolderSort.Newest -> nodes.sortedByDescending { it.latestDateMillis }
        FolderSort.MostItems -> nodes.sortedByDescending { it.itemCount }
    }

    private fun collectExpandedStates(nodes: List<FolderNode>): Map<String, Boolean> {
        val map = mutableMapOf<String, Boolean>()
        nodes.forEach { node ->
            map[node.path] = node.expanded
            map.putAll(collectExpandedStates(node.children))
        }
        return map
    }

    private fun flattenFolderNodes(nodes: List<FolderNode>): List<GalleryCell> {
        val cells = mutableListOf<GalleryCell>()
        nodes.forEach { node ->
            cells += GalleryCell.FolderCell(node)
            if (node.expanded) {
                cells += flattenFolderNodes(node.children)
            }
        }
        return cells
    }

    private fun openFolder(node: FolderNode) {
        if (node.isLeaf && node.directItems.isEmpty()) return
        renderFolderDetail(node)
    }

    private fun toggleFolderExpanded(node: FolderNode) {
        folderTreeRoots = updateNodeExpanded(folderTreeRoots, node.path, !node.expanded)
        adapter.updateCells(flattenFolderNodes(folderTreeRoots))
        updateFastScrollVisibility()
    }

    private fun setAllFoldersExpanded(expanded: Boolean) {
        fun update(nodes: List<FolderNode>): List<FolderNode> = nodes.map { node ->
            node.copy(expanded = expanded, children = update(node.children))
        }
        folderTreeRoots = update(folderTreeRoots)
        adapter.updateCells(flattenFolderNodes(folderTreeRoots))
        updateFastScrollVisibility()
    }

    private fun showFolderOptions(anchor: View) {
        fun setSort(sort: FolderSort) {
            folderSort = sort
            val expanded = collectExpandedStates(folderTreeRoots)
            folderTreeRoots = buildFolderTree(collectionItems, expanded)
            adapter.updateCells(flattenFolderNodes(folderTreeRoots))
            resetGridToTop()
        }
        MetroDropdownMenu.show(
            anchor,
            listOf(
                MetroDropdownMenu.Item(
                    getString(R.string.folder_sort_name),
                    selected = folderSort == FolderSort.Name
                ) { setSort(FolderSort.Name) },
                MetroDropdownMenu.Item(
                    getString(R.string.folder_sort_newest),
                    selected = folderSort == FolderSort.Newest
                ) { setSort(FolderSort.Newest) },
                MetroDropdownMenu.Item(
                    getString(R.string.folder_sort_items),
                    selected = folderSort == FolderSort.MostItems
                ) { setSort(FolderSort.MostItems) },
                MetroDropdownMenu.Item(getString(R.string.folder_expand_all)) {
                    setAllFoldersExpanded(true)
                },
                MetroDropdownMenu.Item(getString(R.string.folder_collapse_all)) {
                    setAllFoldersExpanded(false)
                }
            )
        )
    }

    private fun updateNodeExpanded(nodes: List<FolderNode>, path: String, expanded: Boolean): List<FolderNode> {
        return nodes.map { node ->
            if (node.path == path) {
                node.copy(expanded = expanded)
            } else {
                node.copy(children = updateNodeExpanded(node.children, path, expanded))
            }
        }
    }

    private fun renderFolderDetail(folder: FolderNode, keepViewport: Boolean = false) {
        renderJob?.cancel()
        preAlbumDetailSection = activeSection
        if (!keepViewport) rememberAlbumsGridScroll()
        currentMode = Mode.FolderDetail
        currentFolder = folder
        binding.searchPanel.visibility = View.GONE
        val items = folderDetailItems(folder)
        updateTopBarForMode(folder.name)
        updateDrawerState()
        updateBottomPanelState()
        showBottomPanel()

        renderPagedTimeline(
            items,
            GalleryCell.Empty("Nothing in this folder", iconRes = R.drawable.ic_fluent_folder_24_regular),
            "folder:${folder.path}",
            keepViewport = keepViewport
        )
    }

    private fun renderMediaSection(
        title: String?,
        items: List<GalleryRepository.MediaItem>,
        emptyCell: GalleryCell.Empty,
        keepViewport: Boolean = false
    ) {
        renderJob?.cancel()
        currentMode = Mode.Browse
        binding.searchPanel.visibility = View.GONE
        updateTopBarForMode(title)
        updateDrawerState()
        updateBottomPanelState()
        showBottomPanel()

        val expectedSection = activeSection

        // Pinned-albums strip is prepended to the Collections page (cheap; from in-memory state).
        val prefix = mutableListOf<GalleryCell>()
        if (expectedSection == Section.Collection && librarySnapshotReady) {
            buildPinnedAlbumStrip()?.let { prefix += it }
        }

        // Section lists are snapshot lists — already in the NewestFirst total order.
        renderPagedTimeline(
            items,
            emptyCell,
            "section:$expectedSection",
            prefix,
            dateSorted = true,
            keepViewport = keepViewport
        )
    }

    /**
     * Builds the pinned-albums/People strip for the Collections page from in-memory state, or
     * null when there is nothing to show. Shared by the section render and the in-place strip
     * refresh so both produce byte-identical cells.
     */
    private fun buildPinnedAlbumStrip(): GalleryCell.PinnedAlbumsHeader? {
        // Never prune pins against an empty/partial album list — that erases saved pins.
        if (albums.isNotEmpty()) {
            val validIds = albums.map { it.id }.toSet() + collectionAlbums.map { it.id }.toSet()
            albumPinStore.cleanup(validIds)
        }
        ensureDefaultPins()
        val pinnedIds = albumPinStore.getPinnedAlbumIds()
        val collectionById = collectionAlbumViews().associateBy { it.id }
        val albumById = (albums + collectionById.values).associateBy { it.id }
        val pinnedAlbums = listOfNotNull(peopleCollection) +
            pinnedIds.filterNot { it == PeopleAlbumId }.mapNotNull { albumById[it] }
        if ((peopleCollection != null || IndexPreferences.isShowPinnedInCollections(this)) &&
            pinnedAlbums.isNotEmpty()
        ) {
            return GalleryCell.PinnedAlbumsHeader(pinnedAlbums)
        }
        return null
    }

    /**
     * Swaps just the pinned-albums strip cell for a freshly built one — used when the full
     * library lands while the user has scrolled away from the top, where a full section render
     * would yank the grid back to position 0. DiffUtil reduces this to a single-item change;
     * no visible cell besides the strip rebinds.
     */
    private fun refreshPinnedStripInPlace() {
        if (currentMode != Mode.Browse || activeSection != Section.Collection || !librarySnapshotReady) return
        if (pagedContext == null) return  // the strip only exists on the paged timeline
        val index = adapter.cells.indexOfFirst { it is GalleryCell.PinnedAlbumsHeader }
        val strip = buildPinnedAlbumStrip()
        when {
            strip == null && index < 0 -> Unit
            strip == null -> adapter.updateCells(adapter.cells.toMutableList().apply { removeAt(index) })
            index < 0 -> adapter.updateCells(listOf(strip) + adapter.cells)
            adapter.cells[index] == strip -> Unit  // nothing changed
            else -> adapter.updateCells(adapter.cells.toMutableList().apply { set(index, strip) })
        }
    }

    /**
     * The Albums-page order ([AlbumsSortScope]) over the current library. Shared by the Albums grid
     * and the Albums search section so both list the same albums in the same sequence.
     */
    private fun albumComparator(option: SortOption): Comparator<GalleryRepository.Album> {
        val albumDates = collectionItems.groupingBy { it.bucketId }
            .fold(0L) { latest, item -> maxOf(latest, item.dateMillis) }
        val smartDates = collectionAlbums.associate { it.id to it.updatedAt }
        // A smart album's "date" is when it was last rebuilt; a device album's is its newest photo.
        fun dateOf(album: GalleryRepository.Album): Long =
            smartDates[album.id] ?: albumDates[album.id] ?: 0L
        return when (option) {
            SortOption.NameAsc -> Comparator { first, second ->
                String.CASE_INSENSITIVE_ORDER.compare(first.name, second.name)
            }
            SortOption.NameDesc -> Comparator { first, second ->
                String.CASE_INSENSITIVE_ORDER.compare(second.name, first.name)
            }
            SortOption.OldestFirst -> compareBy<GalleryRepository.Album> { dateOf(it) }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            else -> compareByDescending<GalleryRepository.Album> { dateOf(it) }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        }
    }

    private fun renderAlbums(keepViewport: Boolean = false) {
        currentMode = Mode.Browse
        pagedContext = null  // albums grid is not a paged timeline
        binding.searchPanel.visibility = View.GONE
        refreshTagCacheForAlbums()
        // A refresh rebuilds the same album tiles underneath the user; keep the row they were on.
        val inPlaceAnchor = if (
            keepViewport && adapter.cells.any { it is GalleryCell.AlbumCell }
        ) currentGridAnchor() else null

        // Never prune pins against an empty/partial album list — that erases saved pins.
        if (albums.isNotEmpty()) {
            val validIds = albums.map { it.id }.toSet() + collectionAlbums.map { it.id }.toSet()
            albumPinStore.cleanup(validIds)
        }
        ensureDefaultPins()
        val pinnedIds = albumPinStore.getPinnedAlbumIds()

        // A folder album stands for its own device folder, and once photos are put in it MediaStore
        // reports that folder as a bucket of its own. Both would otherwise be listed — the album under
        // PINNED and its folder under OTHERS — so the bucket steps aside for the album.
        val deviceAlbums = AlbumRules.withoutMirroredFolders(albums, collectionAlbums)
        val collectionViews = collectionAlbumViews()
        val albumById = (deviceAlbums + collectionViews).associateBy { it.id }

        val pinnedAlbums = pinnedIds.mapNotNull { albumById[it] }
        val currentSort = SortManager.optionFor(this, AlbumsSortScope)
        // Saved albums are listed whether or not they are pinned: pinning decides which header an album
        // sits under, never whether it is visible at all.
        val normalAlbums = (deviceAlbums + collectionViews)
            .filter { it.id !in pinnedIds }
            .sortedWith(albumComparator(currentSort))
        val cells = mutableListOf<GalleryCell>()
        // Onboarding: nudge first-time users to try smart albums (until dismissed).
        if (collectionAlbums.none { it.kind == AlbumKind.Smart } &&
            !IndexPreferences.isSmartAlbumOnboardingDismissed(this)
        ) {
            cells += GalleryCell.SmartAlbumOnboarding
        }
        if (pinnedAlbums.isNotEmpty()) {
            cells += GalleryCell.Header("PINNED", "")
            pinnedAlbums.forEach { cells += GalleryCell.AlbumCell(it) }
        }
        if (normalAlbums.isNotEmpty()) {
            cells += GalleryCell.Header("OTHERS", "", sortLabel = currentSort.label)
            normalAlbums.forEach { cells += GalleryCell.AlbumCell(it) }
        }

        adapter.replaceCells(
            if (cells.isEmpty()) {
                listOf(
                    GalleryCell.Empty(
                        text = "No albums yet",
                        hint = "Device albums show up here. You can also save an album of your own — " +
                            "by description, by folder, or by tag.",
                        iconRes = R.drawable.ic_fluent_album_24_regular,
                        actionLabel = "New album",
                        onAction = { showCreateAlbumMenu() }
                    )
                )
            }
            else cells
        )
        val anchor = albumsGridScrollAnchor ?: inPlaceAnchor
        albumsGridScrollAnchor = null
        // Returning from an album: resume where the list was left. A refresh keeps the row that
        // was on screen. A list that shrank under the user (album deleted, pins reordered) falls
        // back to the top rather than a clamped guess.
        if (anchor != null && anchor.first < adapter.itemCount) {
            scrollGridTo(anchor.first, anchor.second)
        } else {
            resetGridToTop()
        }
        updateFastScrollVisibility()
        updateTopBarForMode("albums")
        updateDrawerState()
        updateBottomPanelState()
        showBottomPanel()
    }

    /**
     * On first run (before the user has pinned anything), auto-pin the most
     * relevant device albums so the Albums tab isn't empty at the top.
     */
    private fun ensureDefaultPins() {
        if (albumPinStore.isInitialized()) return
        if (albums.isEmpty()) return // wait until the library has loaded
        val ranked = albums.sortedWith(
            compareByDescending<GalleryRepository.Album> { albumRelevanceScore(it.name) }
                .thenByDescending { it.count }
        )
        val defaults = ranked.take(4).map { it.id }
        if (defaults.isNotEmpty()) {
            albumPinStore.setPinnedOrder(defaults)
        } else {
            albumPinStore.markInitialized()
        }
    }

    /** Higher score => more likely to be a meaningful album worth pinning. */
    private fun albumRelevanceScore(name: String): Int {
        val n = name.lowercase(Locale.getDefault())
        return when {
            n.contains("camera") || n == "dcim" -> 100
            n.contains("screenshot") -> 80
            n.contains("download") -> 70
            n.contains("whatsapp") && n.contains("image") -> 65
            n.contains("whatsapp") -> 60
            n.contains("pictures") || n.contains("photos") -> 55
            n.contains("instagram") || n.contains("telegram") || n.contains("snapchat") -> 50
            else -> 0
        }
    }

    private fun renderAlbumDetail(album: GalleryRepository.Album, keepViewport: Boolean = false) {
        renderJob?.cancel()
        preAlbumDetailSection = activeSection
        if (!keepViewport) rememberAlbumsGridScroll()
        currentMode = Mode.AlbumDetail
        currentAlbum = album
        binding.searchPanel.visibility = View.GONE
        val items = albumDetailItems
        updateTopBarForMode(album.name)
        updateDrawerState()
        updateBottomPanelState()
        showBottomPanel()

        renderPagedTimeline(
            items,
            GalleryCell.Empty("Nothing in this album", iconRes = R.drawable.ic_fluent_album_24_regular),
            "album:${album.id}",
            keepViewport = keepViewport
        )
    }

    /**
     * Shows the fast-scroll bar whenever the current listing is long enough to be
     * worth scrolling. Measured from the actual scroll range after layout (not from
     * date-header count), so it appears on every image listing regardless of how the
     * photos are spread across months.
     */
    private fun updateFastScrollVisibility() {
        binding.imageGrid.removeCallbacks(fastScrollVisibilityRunnable)
        binding.imageGrid.post(fastScrollVisibilityRunnable)
    }

    private val fastScrollVisibilityRunnable = Runnable {
        val rv = binding.imageGrid
        val range = rv.computeVerticalScrollRange()
        val extent = rv.computeVerticalScrollExtent()
        val scrollable = extent > 0 && range > extent * FAST_SCROLL_MIN_RATIO
        binding.fastScrollIndicator.visibility = if (scrollable) View.VISIBLE else View.GONE
        if (scrollable) binding.fastScrollIndicator.syncToRecyclerView()
    }

    private fun openSearch() {
        renderJob?.cancel()
        showBars(animate = false)
        // Start warming the encoders as soon as the user enters search, so the models are usually
        // ready by the time a query is submitted (they may have been deferred at startup).
        ensureEncodersLoaded()
        currentMode = Mode.Search
        pagedContext = null  // search has its own pagination
        binding.searchPanel.visibility = View.VISIBLE
        binding.screenTitle.visibility = View.GONE
        binding.searchBox.visibility = View.VISIBLE
        binding.imageGrid.removeCallbacks(fastScrollVisibilityRunnable)
        binding.fastScrollIndicator.visibility = View.GONE
        if (imageSearchActive) {
            stopSearchHintCycle()
            binding.searchInput.hint = "Photos similar to this image"
        } else {
            startSearchHintCycle()
        }
        syncSearchClearButton()
        binding.searchInput.requestFocus()
        updateSearchMetaText()
        updateDrawerState()
        updateBottomPanelState()
        updateSearchPillState()
        if (effectiveQuery().isBlank()) {
            setSearchResultSummary("")
            if (imageSearchActive) {
                // Similar-image search paints its own loading/results — skip the landing content.
                adapter.replaceCells(listOf(GalleryCell.Empty("Photos similar to this image")))
            } else {
                renderSearchEmptyState()
            }
            resetGridToTop()
        } else {
            submitSearch()
        }
    }

    /** The trailing button is always the search glyph; only the in-box clear button tracks mode. */
    private fun syncSearchClearButton() {
        binding.searchClearBtn.visibility =
            if (currentMode == Mode.Search) View.VISIBLE else View.GONE
    }

    private fun closeSearch(clearQuery: Boolean) {
        renderJob?.cancel()
        searchJob?.cancel()
        searchDebounceJob?.cancel()
        binding.searchPanel.visibility = View.GONE
        if (clearQuery) {
            // The text still in the box is the user's final formulation — commit it to history.
            recordRecentSearchQuery(binding.searchInput.text?.toString().orEmpty())
            binding.searchInput.text?.clear()
            activeFilters.clear()
        }
        imageSearchActive = false
        clearImageSearchThumb()
        binding.searchInput.clearFocus()
        // The next search session re-reads people/recent/bin data for its empty state.
        searchEmptyDataLoaded = false
        currentMode = if (currentAlbum != null) Mode.AlbumDetail else Mode.Browse
        startSearchHintCycle()
        syncSearchClearButton()
        renderCurrentState()
    }

    private fun updateSearchMetaText() {
        updateSearchPillState()
    }

    // ---------------------------------------------------------------------------------------------
    // "Alive" search bar — rotating hints
    // ---------------------------------------------------------------------------------------------

    private val orderedSearchHints = listOf(
        "Search with AI",
        "\"Beach at sunset\"",
        "\"Birthday cake\"",
        "\"Handwritten note\"",
        "\"screenshot\"",
        "\"Documents\"",
        "Search metadata",
        "Search by description"
    )

    /** The rotating hints shown while the field is empty. Indexing progress joins in only while a pass runs. */
    private fun searchHints(): List<CharSequence> {
        val hints = ArrayList<CharSequence>()
        if (indexRunning && indexProgressTotal > 0) {
            val pct = (indexProgressCurrent * 100 / indexProgressTotal).coerceIn(0, 100)
            hints += "AI Learning Photos\u2026 $pct%"
        }
        hints.addAll(orderedSearchHints)
        return hints
    }


    /** True only when the empty-state hint is actually visible and worth animating. */
    private fun canCycleSearchHint(): Boolean =
        !imageSearchActive && binding.searchInput.text.isNullOrEmpty()

    /** Starts (or restarts) the rotating hint. Cheap: one delayed Runnable on the view's own handler. */
    private fun startSearchHintCycle() {
        stopSearchHintCycle()
        if (!canCycleSearchHint()) return
        searchHintIndex = 0
        cycleSearchHint()
    }

    private fun stopSearchHintCycle() {
        binding.searchInput.removeCallbacks(searchHintRunnable)
        binding.searchInput.animate().cancel()
        binding.searchInput.alpha = 1f
    }

    private fun cycleSearchHint() {
        if (!canCycleSearchHint()) return
        val hints = searchHints()
        if (hints.isEmpty()) return
        val next = hints[searchHintIndex % hints.size]
        searchHintIndex = (searchHintIndex + 1) % hints.size
        val input = binding.searchInput
        // Crossfade the hint. The field is empty here, so fading the view only affects the hint text.
        input.animate()
            .alpha(0f)
            .setDuration(SEARCH_HINT_FADE_MS)
            .withEndAction {
                input.hint = next
                input.animate().alpha(1f).setDuration(SEARCH_HINT_FADE_MS).start()
            }
            .start()
        input.postDelayed(searchHintRunnable, SEARCH_HINT_INTERVAL_MS)
    }

    /**
     * [liveRefresh] is the indexing-driven re-score: results only grow as more embeddings land,
     * so the current presentation (drilled-in section, scroll position) is preserved and no
     * loading cell replaces the grid while the pipeline reruns underneath.
     */
    private fun submitSearch(liveRefresh: Boolean = false) {
        val query = effectiveQuery()
        val repo = repository ?: return
        searchDebounceJob?.cancel()
        searchJob?.cancel()
        locationSectionJob?.cancel()
        val parsedQuery = StructuredSearch.parse(query)
        val sessionMode = searchMode
        val sessionAlbumId = currentAlbum?.id
        val sessionSection = activeSection

        if (!parsedQuery.hasAnyCriteria) {
            renderSearchEmptyState()
            resetGridToTop()
            return
        }

        currentMode = Mode.Search
        if (!liveRefresh) clearSearchPresentationForPendingInput()
        val favoriteKeys = favoritesStore.all()

        searchJob = lifecycleScope.launch {
            // Per-query stage timings: "smart results are slow" can only be fixed once the slow stage
            // is known — encoder wait, text encode + library scoring, or the grid render. Trace
            // sections are thread-local, so every mark() runs on this coroutine's Main thread and
            // never inside a withContext block; the withContext hops show up as gaps in the slices.
            val timingStart = SystemClock.elapsedRealtime()
            val timingLog = StringBuilder()
            var timingMark = timingStart
            var timingSection: String? = null
            fun mark(stage: String) {
                if (!BuildConfig.DEBUG) return
                val now = SystemClock.elapsedRealtime()
                if (timingSection != null) Trace.endSection()
                timingSection = stage
                Trace.beginSection("search:$stage")
                if (timingLog.isNotEmpty()) timingLog.append(' ')
                timingLog.append(stage).append('=').append(now - timingMark).append("ms")
                timingMark = now
            }
            try {
                val filterLookup = if (parsedQuery.needsFilterLookup) {
                    withContext(Dispatchers.IO) { buildFilterLookup(parsedQuery, currentSearchPhotoItems()) }
                } else {
                    StructuredSearch.FilterLookup()
                }
                val structuredItems = parsedQuery.filterItems(currentSearchPhotoItems(), favoriteKeys, filterLookup)
                mark("filter")

                // Natural-language people: "photos of john", "me and my brother at a beach".
                // Person mentions become a photo-pool constraint (AND across mentions) and leave a
                // stripped text that semantic/metadata actually rank ("john" has no visual embedding).
                var personClause = withContext(Dispatchers.IO) { resolvePersonQueryClause(parsedQuery.textQuery) }
                mark("person")
                // A bare person word ("john", "me", "brother") is answered directly from the
                // People index: the whole pool under the People pill, no semantic pass (a name has no
                // visual embedding). Person found but pool empty → drop the person reading and run
                // the word as a plain smart search instead.
                val barePersonWord = personClause != null &&
                    parsedQuery.textQuery.trim().split(Regex("\\s+")).count { it.isNotEmpty() } == 1
                val poolItems = personClause?.let { clause ->
                    structuredItems.filter { it.uri.toString() in clause.photoUris }
                }
                if (barePersonWord && !poolItems.isNullOrEmpty()) {
                    if (!isSearchSessionCurrent(query, sessionMode, sessionSection, sessionAlbumId)) return@launch
                    val now = System.currentTimeMillis().coerceAtLeast(1L).toDouble()
                    val peopleResults = poolItems.sortedByDescending { it.dateMillis }.map { item ->
                        PhotoSearchResult(
                            item = item,
                            sources = SearchSources(ai = false, metadata = false),
                            score = (item.dateMillis / now).coerceIn(0.0, 1.0).toFloat()
                        )
                    }
                    // A direct person lookup deliberately skips Smart/semantic, but filename and
                    // other metadata matches remain their own unmodified section.
                    val metadataResults = if (sessionMode != SearchMode.AiOnly) {
                        val metadataHits = withContext(Dispatchers.Default) {
                            buildMetadataHits(repo, parsedQuery.textQuery, structuredItems)
                        }
                        withContext(Dispatchers.Default) {
                            buildMergedPhotoSearchResults(structuredItems, metadataHits, emptyList())
                        }
                    } else {
                        emptyList()
                    }
                    val results = mergePersonAndMetadataResults(peopleResults, metadataResults)
                    mark("metadata")
                    renderSearchResults(
                        query = query,
                        results = results,
                        emptyText = "No matching results",
                        preserveSelection = liveRefresh,
                        peopleResultUris = poolItems.mapTo(LinkedHashSet()) { it.uri.toString() }
                    )
                    mark("render")
                    scheduleLocationSection(query, sessionMode, sessionSection, sessionAlbumId)
                    return@launch
                }
                if (barePersonWord) personClause = null
                // Person-scoped sentence ("me and my brother at the beach"): every result is
                // already person-filtered, so the People pill would be redundant — suppress it.
                val personScoped = personClause != null
                val effectiveText = personClause?.strippedText ?: parsedQuery.textQuery
                val filteredItems = if (personClause != null) poolItems.orEmpty() else structuredItems

                if (!isSearchSessionCurrent(query, sessionMode, sessionSection, sessionAlbumId)) return@launch

                if (filteredItems.isEmpty()) {
                    renderSearchResults(
                        query = query,
                        results = emptyList(),
                        emptyText = "No photos match the active filters"
                    )
                    return@launch
                }

                val shouldSearchMetadata = sessionMode != SearchMode.AiOnly
                val shouldSearchAi = sessionMode != SearchMode.MetadataOnly && effectiveText.isNotBlank()
                val metadataHits = if (shouldSearchMetadata) {
                    withContext(Dispatchers.Default) {
                        buildMetadataHits(repo, effectiveText, filteredItems)
                    }
                } else {
                    emptyList()
                }
                mark("metadata")

                if (!shouldSearchAi) {
                    if (!isSearchSessionCurrent(query, sessionMode, sessionSection, sessionAlbumId)) return@launch
                    val metadataOnly = withContext(Dispatchers.Default) {
                        buildMergedPhotoSearchResults(filteredItems, metadataHits, emptyList())
                    }
                    mark("merge")
                    renderSearchResults(
                        query = query,
                        results = metadataOnly,
                        emptyText = "No matching results",
                        preserveSelection = liveRefresh,
                        personScoped = personScoped,
                        forceSmartSection = personScoped
                    )
                    mark("render")
                    scheduleLocationSection(query, sessionMode, sessionSection, sessionAlbumId)
                    return@launch
                }

                // Encoders may have been deferred at startup — load them on demand for AI search.
                // The semantic pass is the slow part: show a loading screen, but when the fast metadata
                // pass already found matches, keep them visible underneath (progressive results).
                if (textEncoder == null) {
                    ensureEncodersLoaded().await()
                    if (!isSearchSessionCurrent(query, sessionMode, sessionSection, sessionAlbumId)) return@launch
                }
                mark("encoder")
                val interimResults = if (metadataHits.isNotEmpty()) {
                    withContext(Dispatchers.Default) {
                        buildMergedPhotoSearchResults(filteredItems, metadataHits, emptyList())
                    }
                } else {
                    emptyList()
                }
                if (interimResults.isNotEmpty() && !liveRefresh) {
                    renderSearchResults(
                        query = query,
                        results = interimResults,
                        emptyText = "No matching results",
                        preserveSelection = true,
                        personScoped = personScoped,
                        forceSmartSection = personScoped
                    )
                } else if (!liveRefresh) {
                    showSearchPending()
                }
                mark("interim")

                val semanticResults = if (textEncoder == null) {
                    emptyList()
                } else {
                    withContext(Dispatchers.Default) { repo.search(effectiveText) }
                }
                mark("semantic")
                val finalResults = withContext(Dispatchers.Default) {
                    buildMergedPhotoSearchResults(
                        baseItems = filteredItems,
                        metadataHits = metadataHits,
                        semanticResults = semanticResults
                    )
                }
                mark("merge")

                if (!isSearchSessionCurrent(query, sessionMode, sessionSection, sessionAlbumId)) return@launch
                renderSearchResults(
                    query = query,
                    results = finalResults,
                    emptyText = "No matching results",
                    preserveSelection = liveRefresh || interimResults.isNotEmpty(),
                    personScoped = personScoped,
                    forceSmartSection = personScoped
                )
                mark("render")
                scheduleLocationSection(query, sessionMode, sessionSection, sessionAlbumId)
            } catch (cancelled: CancellationException) {
                Log.d(TAG, "Search job cancelled.", cancelled)
            } catch (error: Throwable) {
                Log.e(TAG, "Search failed for \"$query\".", error)
                // Explicit failed state (icon + one-line diagnosis + retry) instead of a raw
                // stack-trace dialog; PhotoSearchResult cells stay untouched.
                if (isSearchSessionCurrent(query, sessionMode, sessionSection, sessionAlbumId)) {
                    clearSearchSections()
                    adapter.replaceCells(
                        listOf(
                            GalleryCell.Empty(
                                text = "Search failed",
                                hint = "Something went wrong while running this search " +
                                    "(${error.javaClass.simpleName}: ${error.message?.take(80)}). " +
                                    "If it keeps failing, rebuild the index from Settings.",
                                iconRes = R.drawable.ic_fluent_error_circle_24_regular,
                                actionLabel = "Retry search",
                                onAction = { submitSearch() }
                            )
                        )
                    )
                    resetGridToTop()
                }
            } finally {
                // Runs on every exit path, including cancelled queries mid-typing.
                if (timingSection != null) Trace.endSection()
                if (BuildConfig.DEBUG) {
                    Log.d(
                        TAG,
                        "search \"${query.take(32)}\" total=${SystemClock.elapsedRealtime() - timingStart}ms " +
                            timingLog
                    )
                }
            }
        }
    }

    private suspend fun buildFilterLookup(
        parsedQuery: StructuredSearch.ParsedQuery,
        items: List<GalleryRepository.MediaItem>
    ): StructuredSearch.FilterLookup {
        val db = dbRepository ?: return StructuredSearch.FilterLookup()
        val tagFilters = parsedQuery.filters.filterIsInstance<StructuredSearch.TagFilter>()
        val exifFilters = parsedQuery.filters.filter {
            it is StructuredSearch.MakeFilter || it is StructuredSearch.ModelFilter ||
                it is StructuredSearch.IsoFilter || it is StructuredSearch.FocalLengthFilter
        }

        val tagNameToUris = if (tagFilters.isNotEmpty()) {
            val allTags = db.getAllTags()
            val tagNameMap = allTags.associateBy { it.name.lowercase(Locale.getDefault()) }
            tagFilters.mapNotNull { filter ->
                val tag = tagNameMap[filter.value.lowercase(Locale.getDefault())]
                    ?: return@mapNotNull null
                val uris = db.getMediaUrisForTag(tag.id)
                tag.name.lowercase(Locale.getDefault()) to uris.toSet()
            }.toMap()
        } else {
            emptyMap()
        }

        val exifByUri = if (exifFilters.isNotEmpty()) {
            db.getExifForUris(items.map { it.uri.toString() })
        } else {
            emptyMap()
        }

        return StructuredSearch.FilterLookup(tagNameToUris, exifByUri)
    }

    private fun buildMetadataHits(
        repo: GalleryRepository,
        textQuery: String,
        items: List<GalleryRepository.MediaItem>
    ): List<MetadataSearch.Hit> {
        if (items.isEmpty()) return emptyList()
        if (textQuery.isBlank()) {
            return items.sortedByDescending { it.dateMillis }
                .mapIndexed { index, item ->
                    MetadataSearch.Hit(
                        uri = item.uri.toString(),
                        score = (items.size - index).toFloat()
                    )
                }
        }
        return repo.searchMetadata(textQuery, items)
    }

    /**
     * Named/labeled people mentioned in the query (resolved by [PersonQueryResolver]) as a concrete
     * photo pool: AND across mentions ("me AND my brother"), OR within a mention (two "John"s).
     * [strippedText] is the person-free remainder used for semantic/metadata ranking.
     */
    private data class PersonQueryClause(
        val strippedText: String,
        val photoUris: Set<String>
    )

    private suspend fun resolvePersonQueryClause(textQuery: String): PersonQueryClause? {
        val repo = dbRepository ?: return null
        val people = repo.visiblePeople()
        val match = PersonQueryResolver.resolve(textQuery, people) ?: return null
        var pool: MutableSet<String>? = null
        for (group in match.groups) {
            val groupUris = HashSet<String>()
            for (personId in group) {
                repo.facesForPerson(personId).mapTo(groupUris) { it.photoUri }
            }
            val merged = pool
            if (merged == null) {
                pool = groupUris
            } else {
                merged.retainAll(groupUris)
                if (merged.isEmpty()) break
            }
        }
        return PersonQueryClause(strippedText = match.strippedText, photoUris = pool.orEmpty())
    }

    /**
     * Builds timeline cells (day headers + per-day justified rows) for the slice [from, to).
     * [continuingDay] is the last day header emitted by the previous page, so a header isn't
     * repeated across page boundaries. Returns the cells plus the last day emitted (for the next
     * page). Pages must start on a day boundary (see [nextPageEnd]) so justified rows aren't split.
     *
     * When [dateOrdered] is false the list isn't in date order, so date headers would interleave
     * meaninglessly; the slice renders as one flat run instead.
     */
    private fun buildTimelinePage(
        items: List<GalleryRepository.MediaItem>,
        from: Int,
        to: Int,
        continuingDay: String?,
        useCollageLayout: Boolean,
        dateOrdered: Boolean
    ): Pair<List<GalleryCell>, String?> {
        val rowWidthPx = adapter.widthOr(resources.displayMetrics.widthPixels)
        if (!dateOrdered) {
            val cells = ArrayList<GalleryCell>(to - from)
            appendDayCells(cells, items.subList(from, to), useCollageLayout, rowWidthPx)
            return cells to null
        }
        val cells = ArrayList<GalleryCell>()
        var lastDay: String? = continuingDay
        var currentDayItems = ArrayList<GalleryRepository.MediaItem>()

        for (i in from until to) {
            val item = items[i]
            val dayKey = safeFormat(dayFormatter, item.dateMillis, "")
            if (dayKey != lastDay) {
                if (currentDayItems.isNotEmpty()) {
                    appendDayCells(cells, currentDayItems, useCollageLayout, rowWidthPx)
                    currentDayItems = ArrayList()
                }
                if (dayKey.isNotEmpty()) {
                    cells += GalleryCell.Header(
                        title = dayHeaderTitle(item.dateMillis),
                        subtitle = safeFormat(monthFormatter, item.dateMillis, "")
                    )
                    lastDay = dayKey
                }
            }
            currentDayItems.add(item)
        }

        if (currentDayItems.isNotEmpty()) {
            appendDayCells(cells, currentDayItems, useCollageLayout, rowWidthPx)
        }
        return cells to lastDay
    }

    /** End index (exclusive) of the next page within the active listing. */
    private fun nextPageEnd(from: Int): Int = pageEndWithin(pagedItems, from, pagedDateOrdered)

    /**
     * End index (exclusive) of the page starting at [from]: ~PAGE_SIZE items, extended to the day
     * boundary so justified rows aren't split mid-day. Non-date orders have no day grouping, so
     * they take the plain slice.
     */
    private fun pageEndWithin(
        items: List<GalleryRepository.MediaItem>,
        from: Int,
        dateOrdered: Boolean
    ): Int = TimelinePaging.endWithin(items.size, from, dateOrdered) { index ->
        safeFormat(dayFormatter, items[index].dateMillis, "")
    }

    /** End index (exclusive) that covers at least [target] items, for an in-place refresh. */
    private fun pageEndCovering(
        items: List<GalleryRepository.MediaItem>,
        target: Int,
        dateOrdered: Boolean
    ): Int = TimelinePaging.coveringEnd(items.size, target, dateOrdered) { index ->
        safeFormat(dayFormatter, items[index].dateMillis, "")
    }

    /**
     * Hangs the sort affordance on the first header of a listing, or prepends a standalone row when
     * the order emits no headers to hang it on (name/size/modified). Applied to the first page only,
     * so later pages appended by [paginateBrowse] can't each grow their own chip.
     */
    private fun withSortAffordance(cells: List<GalleryCell>, label: String): List<GalleryCell> {
        val headerIndex = cells.indexOfFirst { it is GalleryCell.Header }
        if (headerIndex < 0) return listOf(GalleryCell.SortRow(label)) + cells
        return cells.toMutableList().also {
            it[headerIndex] = (it[headerIndex] as GalleryCell.Header).copy(sortLabel = label)
        }
    }

    /**
     * Renders a browse timeline incrementally: the first page is built and shown immediately, then
     * more pages are appended as the user scrolls (see [paginateBrowse]).
     *
     * This is the one place browse listings get ordered. [contextKey] carries the active sort so a
     * re-render under a new order can't be mistaken for the in-flight job of the previous one.
     */
    private fun renderPagedTimeline(
        items: List<GalleryRepository.MediaItem>,
        emptyCell: GalleryCell.Empty,
        scopeKey: String,
        prefixCells: List<GalleryCell> = emptyList(),
        dateSorted: Boolean = false,
        keepViewport: Boolean = false
    ) {
        renderJob?.cancel()
        val scrollRevisionAtRenderStart = gridScrollRevision
        val sortOption = SortManager.optionFor(this, scopeKey)
        val contextKey = "$scopeKey|${sortOption.key}"
        // A refresh of the listing already on screen (a media change, a completed index pass, a
        // delete or a viewer edit) rebuilds the same rows. It must not throw the viewport back to
        // the first item. Navigation to another section, album, folder or sort changes the key,
        // which is what starts a fresh listing at the top.
        val refreshingSameListing =
            keepViewport && pagedContext == contextKey && adapter.itemCount > 0
        val displayedBeforeRefresh = pagedDisplayedCount
        pagedSortLabel = sortOption.label
        pagedItems = emptyList()
        pagedDisplayedCount = 0
        pagedLastDay = null
        pagedContext = contextKey
        pagedDateOrdered = sortOption.dateOrdered
        pagingInFlight = false
        pagedPrefixCount = prefixCells.size

        if (items.isEmpty()) {
            adapter.replaceCells(prefixCells + emptyCell)
            pagedContext = null
            resetGridToTop(scrollRevisionAtRenderStart)
            updateFastScrollVisibility()
            binding.fastScrollIndicator.syncToRecyclerView()
            return
        }

        val useCollage = adapter.useCollageLayout
        renderJob = lifecycleScope.launch {
            val page = withContext(Dispatchers.Default) {
                // Snapshot lists arrive pre-sorted in the NewestFirst total order; sorting again
                // is a redundant O(n log n) pass on every section render.
                val sorted = if (dateSorted && sortOption == SortOption.NewestFirst) {
                    items
                } else {
                    MediaSorter.sort(items, sortOption)
                }
                // A refresh also rebuilds every row the user had already paged to, otherwise
                // restoring their place would only land on the end of a truncated first page.
                val to = if (refreshingSameListing) {
                    pageEndCovering(sorted, displayedBeforeRefresh, sortOption.dateOrdered)
                } else {
                    pageEndWithin(sorted, 0, sortOption.dateOrdered)
                }
                val (cells, lastDay) = buildTimelinePage(sorted, 0, to, null, useCollage, sortOption.dateOrdered)
                FirstPage(sorted, cells, lastDay, to)
            }
            if (pagedContext != contextKey) return@launch
            pagedItems = page.items
            pagedDisplayedCount = page.end
            pagedLastDay = page.lastDay
            val newCells = prefixCells + withSortAffordance(page.cells, sortOption.label)
            if (refreshingSameListing) {
                // Diff instead of replace: RecyclerView offsets the scroll for rows inserted or
                // removed above the viewport, so the tile under the user's eye stays put. An
                // unchanged list is left alone entirely.
                if (adapter.cells != newCells) adapter.updateCells(newCells)
            } else {
                adapter.replaceCells(newCells)
                resetGridToTop(scrollRevisionAtRenderStart)
            }
            updateFastScrollVisibility()
            binding.fastScrollIndicator.syncToRecyclerView()
        }
    }

    /** Sorted items plus their first rendered page, produced together off the main thread. */
    private class FirstPage(
        val items: List<GalleryRepository.MediaItem>,
        val cells: List<GalleryCell>,
        val lastDay: String?,
        val end: Int
    )

    /** Appends the next timeline page when the user nears the bottom of the grid. */
    private fun paginateBrowse() {
        val ctx = pagedContext ?: return
        if (pagingInFlight || pagedDisplayedCount >= pagedItems.size) return
        val from = pagedDisplayedCount
        val to = nextPageEnd(from)
        if (to <= from) return
        val continuing = pagedLastDay
        val useCollage = adapter.useCollageLayout
        val items = pagedItems
        val dateOrdered = pagedDateOrdered
        pagingInFlight = true
        lifecycleScope.launch {
            val (cells, lastDay) = withContext(Dispatchers.Default) {
                buildTimelinePage(items, from, to, continuing, useCollage, dateOrdered)
            }
            if (pagedContext == ctx && pagedDisplayedCount == from && items === pagedItems) {
                pagedDisplayedCount = to
                pagedLastDay = lastDay
                adapter.appendCells(cells)
                updateFastScrollVisibility()
            }
            pagingInFlight = false
        }
    }

    private fun appendDayCells(
        cells: MutableList<GalleryCell>,
        dayItems: List<GalleryRepository.MediaItem>,
        useCollageLayout: Boolean,
        rowWidthPx: Int
    ) {
        if (!useCollageLayout) {
            dayItems.forEach { cells += GalleryCell.Photo(it, featured = false) }
            return
        }
        appendJustifiedRows(cells, dayItems, rowWidthPx)
    }

    /**
     * Lays photos out as justified rows (Aves / Google-Photos mosaic style): each row is scaled so
     * its photos keep their true aspect ratio and together fill the full width. Every tile's
     * rendered dimensions match its aspect ratio within ~1px, so thumbnails are shown uncropped
     * with no letterbox "container" and no gaps between them.
     */
    private fun appendJustifiedRows(
        cells: MutableList<GalleryCell>,
        dayItems: List<GalleryRepository.MediaItem>,
        rowWidthPx: Int,
        sourcesFor: ((GalleryRepository.MediaItem) -> SearchSources)? = null
    ) {
        val spanCount = DesignTokens.COLLAGE_SPAN_COUNT
        val width = rowWidthPx.coerceAtLeast(1)
        val padPx = (DesignTokens.COLLAGE_TILE_PADDING_DP * resources.displayMetrics.density).toDouble()
        val hPad = padPx * 2  // horizontal gap consumed per tile (left + right padding)
        val vPad = padPx * 2  // vertical gap consumed per row (top + bottom padding)
        // Average tile width for the chosen scale — used as the minimum row height. Measured against
        // the reference (portrait) width rather than the row's own, so a wider window packs more
        // tiles into a row of the same height instead of drawing the same few tiles larger; the row
        // still fills the real width, which is what `width` below is for.
        val targetExtent = (
            Responsive.collageExtentWidthPx(this, width) / DesignTokens.collageRowsPerWidth(collageScaleLevel)
            ).toDouble()
        val heightMax = targetExtent * DesignTokens.COLLAGE_MAX_INCOMPLETE_ROW_HEIGHT_RATIO.toDouble()
        // A tile narrower than this splits the row early. Must sit comfortably BELOW the average
        // tile width so an ordinary portrait+landscape mix stays in one row (Aves's extent is the
        // grid column width, i.e. much smaller than our average-tile target).
        val minTileWidth = targetExtent * 0.6

        fun availableWidth(itemCount: Int): Double =
            (width - itemCount * hPad).coerceAtLeast(1.0)

        val row = ArrayList<GalleryRepository.MediaItem>()
        var ratioSum = 0.0
        var minRatio = Double.POSITIVE_INFINITY

        fun aspectOf(item: GalleryRepository.MediaItem): Double {
            // MediaStore width/height are the RAW file dimensions; for EXIF-rotated photos the
            // displayed orientation swaps them. Use the on-screen aspect so tiles match the image
            // the user actually sees (otherwise portraits lay out as wide tiles with empty sides).
            var w = item.width
            var h = item.height
            if (item.mediaType == GalleryRepository.MediaType.Image &&
                (item.orientationDegrees == 90 || item.orientationDegrees == 270)
            ) {
                val tmp = w; w = h; h = tmp
            }
            val ratio = if (w > 0 && h > 0) w.toDouble() / h.toDouble() else 1.0
            return ratio.coerceIn(
                DesignTokens.COLLAGE_MIN_ASPECT.toDouble(),
                DesignTokens.COLLAGE_MAX_ASPECT.toDouble()
            )
        }

        fun flush(complete: Boolean) {
            if (row.isEmpty()) return

            val avail = availableWidth(row.size)
            // Image height = available width / sum(aspect). The row's full height includes the
            // per-tile vertical padding. A complete row fills the width exactly; a sparse final
            // row is capped at heightMax so it doesn't balloon, and stays left-aligned.
            var imageH = avail / ratioSum
            if (!complete && imageH > heightMax) {
                imageH = heightMax
            }
            val rowHeight = (imageH + vPad).toInt().coerceAtLeast(1)

            val spans = IntArray(row.size)
            var assigned = 0
            for (i in row.indices) {
                // Each span carries its image width PLUS the tile's horizontal padding, so the
                // rendered image area keeps the exact aspect while gaps stay between tiles.
                val spanPx = aspectOf(row[i]) * imageH + hPad
                spans[i] = Math.round(spanPx / width * spanCount).toInt().coerceAtLeast(1)
                assigned += spans[i]
            }
            if (complete) {
                // Reconcile rounding so a complete row exactly fills the width.
                var diff = spanCount - assigned
                while (diff != 0) {
                    val idx = if (diff > 0) {
                        spans.indices.maxByOrNull { spans[it] }!!
                    } else {
                        spans.indices.filter { spans[it] > 1 }.maxByOrNull { spans[it] } ?: break
                    }
                    spans[idx] += if (diff > 0) 1 else -1
                    diff += if (diff > 0) -1 else 1
                }
            }
            for (i in row.indices) {
                cells += GalleryCell.Photo(
                    item = row[i],
                    searchSources = sourcesFor?.invoke(row[i]) ?: SearchSources(),
                    collageSpan = spans[i].coerceIn(1, spanCount),
                    collageHeightPx = rowHeight
                )
            }
            row.clear()
            ratioSum = 0.0
            minRatio = Double.POSITIVE_INFINITY
        }

        for (item in dayItems) {
            val ratio = aspectOf(item)
            val nextCount = row.size + 1
            val nextRatioSum = ratioSum + ratio
            val nextAvail = availableWidth(nextCount)
            val nextMinWidth = nextAvail * minOf(ratio, minRatio) / nextRatioSum
            val nextHeight = nextAvail / nextRatioSum
            // Break before appending an item that would make the narrowest tile narrower than
            // [minTileWidth] or the row shorter than [targetExtent] (Aves row-break condition).
            if (row.isNotEmpty() && (nextMinWidth < minTileWidth || nextHeight < targetExtent)) {
                flush(complete = true)
            }
            row.add(item)
            ratioSum += ratio
            minRatio = minOf(minRatio, ratio)
        }
        if (row.isNotEmpty()) flush(complete = false)
    }

    private fun buildMergedPhotoSearchResults(
        baseItems: List<GalleryRepository.MediaItem>,
        metadataHits: List<MetadataSearch.Hit>,
        semanticResults: List<GalleryRepository.SemanticSearchHit>
    ): List<PhotoSearchResult> {
        if (baseItems.isEmpty()) return emptyList()

        data class SearchAccumulator(
            val item: GalleryRepository.MediaItem,
            var aiScore: Float = 0f,
            var metadataScore: Float = 0f
        )

        val byUri = baseItems.associateBy { it.uri }
        val merged = LinkedHashMap<Uri, SearchAccumulator>()
        val scopedSemanticHits = semanticResults.filter { it.uri in byUri }

        metadataHits.forEachIndexed { index, hit ->
            val item = byUri[Uri.parse(hit.uri)] ?: return@forEachIndexed
            val entry = merged.getOrPut(item.uri) { SearchAccumulator(item) }
            entry.metadataScore = normalizedRank(index, metadataHits.size)
        }
        scopedSemanticHits.forEach { hit ->
            val item = byUri[hit.uri] ?: return@forEach
            val entry = merged.getOrPut(hit.uri) { SearchAccumulator(item) }
            // The cosine itself, not its place in the list. Ranking by position throws away the
            // margin between the best match and the tenth, which is the thing the user is reading.
            entry.aiScore = hit.score
        }

        return merged.values.map { entry ->
            val hasAi = entry.aiScore > 0f
            val hasMetadata = entry.metadataScore > 0f
            PhotoSearchResult(
                item = entry.item,
                sources = SearchSources(ai = hasAi, metadata = hasMetadata),
                score = if (hasAi) entry.aiScore else entry.metadataScore
            )
        }
            // Similarity first, and the clock only breaks an exact tie. A name or album match still
            // rides along as its own source, but it can no longer lift a weak visual match above a
            // stronger one, and a newer photo can no longer outrank a closer one. Sources stay
            // grouped because their scores are in different units: a cosine and a rank.
            .sortedWith(
                compareByDescending<PhotoSearchResult> { it.sources.ai }
                    .thenByDescending { it.score }
                    .thenByDescending { it.item.dateMillis }
            )
            .toList()  // Return full list without hard cap
    }

    /** Combines a direct people pool with metadata hits without allowing either to create Smart results. */
    private fun mergePersonAndMetadataResults(
        peopleResults: List<PhotoSearchResult>,
        metadataResults: List<PhotoSearchResult>
    ): List<PhotoSearchResult> {
        val byUri = LinkedHashMap<Uri, PhotoSearchResult>()
        metadataResults.forEach { byUri[it.item.uri] = it }
        peopleResults.forEach { person ->
            val metadata = byUri[person.item.uri]
            byUri[person.item.uri] = person.copy(
                sources = SearchSources(ai = false, metadata = metadata?.sources?.metadata == true),
                score = maxOf(person.score, metadata?.score ?: 0f)
            )
        }
        return byUri.values.sortedWith(
            compareByDescending<PhotoSearchResult> { it.score }
                .thenByDescending { it.item.dateMillis }
        )
    }

    private suspend fun renderSearchResults(
        query: String,
        results: List<PhotoSearchResult>,
        emptyText: String,
        preserveSelection: Boolean = false,
        /** Person-scoped sentence: every result is already person-filtered — hide the People pill. */
        personScoped: Boolean = false,
        /** Direct one-word person lookup: the explicit People card owns its result set. */
        peopleResultUris: Set<String>? = null,
        /** A people-containing sentence belongs in Smart even if its stripped scene text is blank. */
        forceSmartSection: Boolean = false
    ) {
        val visibleResults = results.filterNot { it.item.uri in hiddenDeletedUris }
        // Captured before the reset below: a viewport-preserving refresh keeps every row the
        // user already paginated to, otherwise the grid would collapse back to the first page.
        val previouslyDisplayedCount = currentDisplayedSearchResultCount
        searchResultsMaster = visibleResults
        currentDisplayedSearchResultCount = 0
        searchSectionResults = buildSearchSections(
            query = query,
            results = visibleResults,
            personScoped = personScoped,
            peopleResultUris = peopleResultUris,
            forceSmartSection = forceSmartSection
        )

        if (searchSectionResults.isEmpty()) {
            selectedSearchSection = null
            searchLandingVisible = false
            fullSearchResults = emptyList()
            adapter.replaceCells(listOf(searchEmptyCell(emptyText)))
            resetGridToTop()
            setSearchResultSummary(getString(R.string.no_results))
            return
        }

        // The user drilled into a section grid before the slow AI pass landed:
        // refresh that same grid in place instead of snapping back to the cards.
        val selectedSection = selectedSearchSection
        if (preserveSelection && selectedSection != null && !searchLandingVisible) {
            searchSectionResults.firstOrNull { it.section == selectedSection }?.let { group ->
                fullSearchResults = group.results
                // The section is already on screen, so a progressive re-render (the semantic
                // pass landing, an indexing re-score) diffs the rows underneath the user and
                // keeps the tile they are reading. Only a new query starts the grid at the top.
                applySortAndShow(
                    preserveViewport = true,
                    previouslyDisplayed = previouslyDisplayedCount
                )
                return
            }
        }

        if (imageSearchActive) {
            // Image-similarity is itself a single scoped result set — skip the landing cards.
            openSearchSection(searchSectionResults.first().section)
        } else {
            showSearchLanding()
        }
    }

    /** Stacked category summary cards — one per section with results, in fixed taxonomy order. */
    private fun showSearchLanding() {
        // Landing is card-only; the grid's infinite scroll must not paginate section results.
        fullSearchResults = emptyList()
        currentDisplayedSearchResultCount = 0
        clearSearchAlbumChips()
        val alreadyLanding = searchLandingVisible
        adapter.updateCells(
            searchSectionResults.map { section ->
                GalleryCell.SearchSection(section = section) { openSearchSection(section.section) }
            }
        )
        searchLandingVisible = true
        // Progressive renders re-enter here as more categories resolve; only the first
        // entry into the landing scrolls to top — later inserts stay in place.
        if (!alreadyLanding) resetGridToTop()
        // The cards below carry their own counts ("Smart · 25"), so a summary above them only said
        // the same thing twice. Leaving it empty collapses the row: the grid starts directly under
        // the search field instead of behind a band of text.
        setSearchResultSummary("")
    }

    // ---------------------------------------------------------------------------------------------
    // Search page: pre-query empty state
    //
    // Priority order (top → bottom): indexing banner (conditional), suggestion chips, people row,
    // quick time filters, content shortcuts, recent searches. Sections with no data are omitted.
    // ---------------------------------------------------------------------------------------------

    private fun renderSearchEmptyState() {
        clearSearchSections()
        fullSearchResults = emptyList()
        currentDisplayedSearchResultCount = 0
        ensureSearchEmptyStateData()
        val cells = ArrayList<GalleryCell>(8)
        currentIndexBannerCell()?.let(cells::add)
        cells += GalleryCell.SuggestionChips(searchSessionSuggestions, onSearchEmptyQueryClick)
        if (searchPeoplePreviews.isNotEmpty()) {
            cells += GalleryCell.PeopleRow(searchPeoplePreviews, onSearchPersonPreviewClick)
        }
        cells += GalleryCell.TimeFilters(currentTimeFilters(), onSearchTimeFilterClick, onSearchDatePickerClick)
        cells += GalleryCell.ContentShortcuts(currentContentShortcuts(), onSearchShortcutClick)
        if (recentSearchQueries.isNotEmpty()) {
            cells += GalleryCell.RecentSearches(
                recentSearchQueries,
                onSearchEmptyQueryClick,
                onRecentSearchRemove,
                onRecentSearchesClear
            )
        }
        adapter.updateCells(cells)
    }

    /** Re-renders only while the pre-query empty state is actually on screen. */
    private fun refreshSearchEmptyStateIfVisible() {
        if (currentMode == Mode.Search && !imageSearchActive && effectiveQuery().isBlank()) {
            renderSearchEmptyState()
        }
    }

    /**
     * The banner appears while indexing is running (determinate X / Y), queued on constraints, or
     * paused with partial progress. Dismissal is per-session: [indexBannerDismissed] lives in the
     * companion, so it resets on the next app start (banner re-appears if indexing is incomplete).
     */
    private fun currentIndexBannerCell(): GalleryCell.IndexBanner? {
        if (indexBannerDismissed) return null
        val paused = IndexPreferences.isIndexPaused(this)
        val pct = IndexPreferences.getIndexProgressPercent(this)
        return when {
            indexRunning && indexProgressTotal > 0 -> GalleryCell.IndexBanner(
                IndexBannerStatus.Running, indexProgressCurrent, indexProgressTotal, onIndexBannerDismiss, onIndexBannerClick
            )
            indexQueued -> GalleryCell.IndexBanner(IndexBannerStatus.Queued, 0, 0, onIndexBannerDismiss, onIndexBannerClick)
            indexRunning -> GalleryCell.IndexBanner(IndexBannerStatus.Starting, 0, 0, onIndexBannerDismiss, onIndexBannerClick)
            paused && pct in 1..99 -> GalleryCell.IndexBanner(IndexBannerStatus.Paused, 0, 0, onIndexBannerDismiss, onIndexBannerClick)
            else -> null
        }
    }

    /** Today/Yesterday/This week/This month map to concrete date tokens; "Year…" opens a picker. */
    private fun currentTimeFilters(): List<SearchTimeFilter> {
        val today = LocalDate.now()
        val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return listOf(
            SearchTimeFilter("Today", "date:$today"),
            SearchTimeFilter("Yesterday", "date:${today.minusDays(1)}"),
            SearchTimeFilter("This week", "after:$weekStart"),
            SearchTimeFilter("This month", "date:${YearMonth.now()}"),
            SearchTimeFilter("Year…", "")
        )
    }

    private fun currentContentShortcuts(): List<SearchShortcutItem> {
        return buildList {
            add(SearchShortcutItem(SearchShortcut.Videos, "Videos", R.drawable.ic_fluent_video_24_regular))
            add(SearchShortcutItem(SearchShortcut.Screenshots, "Screenshots", R.drawable.ic_fluent_crop_24_regular))
            add(SearchShortcutItem(SearchShortcut.Favorites, "Favorites", R.drawable.ic_fluent_heart_24_regular))
            add(SearchShortcutItem(SearchShortcut.Selfies, "Selfies", R.drawable.ic_fluent_perspective_24_regular))
            if (searchBinShortcutVisible) {
                add(SearchShortcutItem(SearchShortcut.RecentlyDeleted, "Recently deleted", R.drawable.ic_fluent_delete_24_regular))
            }
        }
    }

    /** Executes [query] as if typed into the search box (bypassing the input debounce). */
    private fun runSearchQuery(query: String) {
        suppressSearchInput = true
        binding.searchInput.setText(query)
        suppressSearchInput = false
        binding.searchInput.setSelection(query.length)
        recordRecentSearchQuery(query)
        submitSearch()
    }

    /**
     * Persists a committed query: chip/suggestion taps, IME search, or the final text when leaving
     * search. Filter-only queries (date:/is:/fav=) carry no semantic text, so they aren't history.
     */
    private fun recordRecentSearchQuery(rawQuery: String) {
        val query = rawQuery.trim()
        if (query.length < 2 || query.length > 100) return
        if (StructuredSearch.parse(query).textQuery.isBlank()) return
        recentSearchQueries =
            (listOf(query) + recentSearchQueries.filterNot { it.equals(query, ignoreCase = true) })
                .take(MaxRecentSearchesShown)
        lifecycleScope.launch(Dispatchers.IO) { dbRepository?.recordRecentSearch(query) }
    }

    /** Loads people previews, recent searches, and bin state once per search session. */
    private fun ensureSearchEmptyStateData() {
        if (searchEmptyDataLoaded || searchEmptyDataJob?.isActive == true) return
        searchEmptyDataJob = lifecycleScope.launch {
            searchPeoplePreviews = loadSearchPersonPreviews()
            val stored = withContext(Dispatchers.IO) {
                dbRepository?.recentSearches(MaxRecentSearchesShown).orEmpty()
            }
            // Anything recorded this session outranks stored rows with the same text.
            recentSearchQueries = (recentSearchQueries + stored)
                .distinctBy { it.lowercase() }
                .take(MaxRecentSearchesShown)
            searchBinShortcutVisible = withContext(Dispatchers.IO) {
                FeatureFlags.RECYCLE_BIN_ENABLED &&
                    IndexPreferences.isRecycleBinEnabled(applicationContext) &&
                    BinStore.count(applicationContext) > 0
            }
            searchEmptyDataLoaded = true
            refreshSearchEmptyStateIfVisible()
        }
    }

    /**
     * Top person clusters for the "Search by person" row. Counts come from the cheap distinct-uri
     * query; full face rows (with embeddings) are loaded only for the few persons actually shown.
     */
    private suspend fun loadSearchPersonPreviews(): List<SearchPersonPreview> {
        val db = dbRepository ?: return emptyList()
        return withContext(Dispatchers.IO) {
            val persons = db.visiblePeople()
            if (persons.isEmpty()) return@withContext emptyList<SearchPersonPreview>()
            val ranked = persons
                .map { it to db.photoCountForPerson(it.personId) }
                .filter { it.second > 0 }
                .sortedWith(
                    compareByDescending<Pair<PersonEntity, Int>> { it.second }
                        .thenBy { it.first.personId }
                )
                .take(MaxPersonPreviews)
            val exemplars = ranked.map { (person, _) ->
                val faces = db.facesForPerson(person.personId)
                // Mirror PersonAlbumsActivity: sharpest eligible embedded face, then the stored
                // exemplar pointer, then best available quality.
                val face = faces.asSequence()
                    .filter { it.embeddingJson != null && !it.isLowQuality }
                    .maxByOrNull { it.qualityScore }
                    ?: person.exemplarFaceId.takeIf { it > 0 }?.let { id -> faces.find { f -> f.faceId == id } }
                    ?: faces.maxByOrNull { it.qualityScore }
                person to face
            }
            val dims = FaceDetectionDims.resolve(
                contentResolver,
                exemplars.mapNotNull { it.second?.photoUri }.toHashSet()
            )
            exemplars.map { (person, face) ->
                val dim = face?.photoUri?.let { dims[it] }
                SearchPersonPreview(
                    personId = person.personId,
                    displayName = PersonIdentity.displayName(person),
                    photoUri = face?.photoUri?.let(Uri::parse),
                    faceId = face?.faceId ?: 0L,
                    bboxJson = face?.bboxJson,
                    detectionWidth = dim?.get(0) ?: 0,
                    detectionHeight = dim?.get(1) ?: 0,
                    rotationDegrees = face?.rotationDegrees ?: 0
                )
            }
        }
    }

    /** Calendar glyph beside "Jump to date": any day up to today, searched as an exact date. */
    private fun showDatePickerDialog() {
        MetroDatePicker.show(this) { date ->
            runSearchQuery("date:$date")
        }
    }

    /** "Year…" chip: pick from years actually present in the library (fallback: last 20 years). */
    private fun showYearPickerDialog() {
        val currentYear = LocalDate.now().year
        val oldestYear = imageItems.asSequence()
            .map { Instant.ofEpochMilli(it.dateMillis).atZone(ZoneId.systemDefault()).year }
            .minOrNull() ?: (currentYear - 20)
        val years = (currentYear downTo oldestYear.coerceIn(1970, currentYear))
            .map { it.toString() }
            .toTypedArray()
        MetroDialog.items(this, options = years.toList(), title = "Pick a year") { which ->
            runSearchQuery("date:${years[which]}")
        }
    }

    /**
     * No-results state for search. If the index is still building, says so (partial results are
     * expected); otherwise nudges toward relaxing filters / trying different words.
     */
    private fun searchEmptyCell(emptyText: String): GalleryCell.Empty {
        // Prefer the live WorkManager progress over the persisted percent: the SharedPreferences
        // value lags the running pass (starts at 0, or stays stale from a previous run), which
        // showed "Indexing is 0% done" while the banner already reported real counts.
        val progress = if (indexRunning && indexProgressTotal > 0) {
            (indexProgressCurrent * 100 / indexProgressTotal).coerceIn(0, 100)
        } else {
            IndexPreferences.getIndexProgressPercent(this)
        }
        val stillIndexing = indexRunning || (progress in 1..99 && !IndexPreferences.isIndexStopped(this))
        val indexIdle = !indexRunning && progress < 100 &&
            (IndexPreferences.isIndexStopped(this) || IndexPreferences.isIndexPaused(this))
        return when {
            indexIdle -> GalleryCell.Empty(
                text = "AI search isn't ready",
                hint = "Indexing is ${if (progress > 0) "$progress% done and " else ""}paused, so AI " +
                    "search only sees part of your library. Resume it to search everything.",
                iconRes = R.drawable.ic_deepix_ai_orb_24,
                actionLabel = "Resume indexing",
                onAction = { resumeIndexing() }
            )
            stillIndexing -> GalleryCell.Empty(
                text = emptyText,
                hint = "Indexing is $progress% done — AI search only covers indexed photos yet. " +
                    "Try again in a bit, or use different words.",
                iconRes = R.drawable.ic_fluent_search_24_regular
            )
            activeFilters.isNotEmpty() -> GalleryCell.Empty(
                text = emptyText,
                hint = "Active filters narrow the results. Clear them or broaden the search.",
                iconRes = R.drawable.ic_fluent_filter_24_regular,
                actionLabel = "Clear filters",
                onAction = {
                    activeFilters.clear()
                    onFiltersChanged()
                }
            )
            else -> GalleryCell.Empty(
                text = emptyText,
                hint = "Try describing the scene differently — \"dog on the beach\", " +
                    "\"birthday cake\", \"receipts\".",
                iconRes = R.drawable.ic_fluent_search_24_regular
            )
        }
    }

    /**
     * Renders the open search section's results in its own sort scope. Date orders group results
     * under day headers; the rest keep the flat grid with infinite pagination. Either way the first
     * header — or a slim row above a headerless grid — carries the sort chip, like the browse listings.
     */
    private fun applySortAndShow(preserveViewport: Boolean = false, previouslyDisplayed: Int = 0) {
        val sort = searchSortOption()
        // Re-derive from the section's own ranked list every time: fullSearchResults is already
        // shuffled by whatever order was applied last, so Relevance can't be restored from it.
        val ranked = searchSectionResults.firstOrNull { it.section == selectedSearchSection }?.results
            ?: fullSearchResults
        renderSearchAlbumChips(ranked)
        val filtered = if (selectedSearchSection in SearchAlbumChipSections) {
            selectedSearchAlbumId?.let { albumId ->
                ranked.filter { it.item.bucketId == albumId }
            } ?: ranked
        } else {
            ranked
        }
        fullSearchResults = sortResults(filtered, sort)
        currentDisplayedSearchResultCount = 0

        val cells = if (sort.dateOrdered) {
            // Date-grouped: render all (capped) with day headers; pagination disabled.
            val capped = fullSearchResults.take(SEARCH_DISPLAY_CAP)
            currentDisplayedSearchResultCount = fullSearchResults.size
            buildSearchTimelineCells(capped)
        } else {
            val pageTarget = if (preserveViewport) {
                maxOf(SEARCH_PAGE_SIZE, previouslyDisplayed)
            } else {
                SEARCH_PAGE_SIZE
            }
            val firstPage = fullSearchResults.take(pageTarget)
            currentDisplayedSearchResultCount = firstPage.size
            buildSearchPhotoCells(firstPage)
        }
        if (preserveViewport) {
            // Diff-based in-place update: the user's scroll position and drilled-in section
            // survive a re-render underneath them (a progressive pass landing, an index re-score).
            adapter.updateCells(withSortAffordance(cells, sort.label))
        } else {
            adapter.replaceCells(withSortAffordance(cells, sort.label))
            resetGridToTop()
        }
        updateFastScrollVisibility()
        binding.fastScrollIndicator.syncToRecyclerView()
        updateSearchResultCount()
    }

    /**
     * Flat result grid for a sorted search section. In collage mode it runs through the
     * justified-rows builder so search matches the browse collage; in grid mode it stays 1-span photos.
     */
    private fun buildSearchPhotoCells(results: List<PhotoSearchResult>): List<GalleryCell> {
        if (!adapter.useCollageLayout) {
            return results.map {
                GalleryCell.Photo(item = it.item, featured = false, searchSources = it.sources)
            }
        }
        val cells = ArrayList<GalleryCell>(results.size)
        val sources = results.associate { it.item.uri to it.sources }
        appendJustifiedRows(cells, results.map { it.item }, adapter.widthOr(resources.displayMetrics.widthPixels)) {
            sources[it.uri] ?: SearchSources()
        }
        return cells
    }

    /** Groups ranked results under day headers while preserving the AI/text source badges. */
    private fun buildSearchTimelineCells(results: List<PhotoSearchResult>): List<GalleryCell> {
        val cells = ArrayList<GalleryCell>(results.size + 8)
        val rowWidthPx = adapter.widthOr(resources.displayMetrics.widthPixels)
        val sources = results.associate { it.item.uri to it.sources }
        var lastDay: String? = null
        var dayItems = ArrayList<GalleryRepository.MediaItem>()

        fun flushDay() {
            if (dayItems.isEmpty()) return
            if (adapter.useCollageLayout) {
                appendJustifiedRows(cells, dayItems, rowWidthPx) { sources[it.uri] ?: SearchSources() }
            } else {
                dayItems.forEach {
                    cells += GalleryCell.Photo(item = it, featured = false, searchSources = sources[it.uri] ?: SearchSources())
                }
            }
            dayItems = ArrayList()
        }

        for (result in results) {
            val dayKey = safeFormat(dayFormatter, result.item.dateMillis, "")
            if (dayKey != lastDay) {
                flushDay()
                if (dayKey.isNotEmpty()) {
                    cells += GalleryCell.Header(
                        title = dayHeaderTitle(result.item.dateMillis),
                        subtitle = safeFormat(monthFormatter, result.item.dateMillis, "")
                    )
                    lastDay = dayKey
                }
            }
            dayItems.add(result.item)
        }
        flushDay()
        return cells
    }

    /**
     * Orders search results with the listing [option]. [SortOption.Relevance] keeps the score
     * ranking the results arrive in, which [MediaSorter] has no way to reproduce.
     */
    private fun sortResults(results: List<PhotoSearchResult>, option: SortOption): List<PhotoSearchResult> {
        if (option == SortOption.Relevance) return results
        val byUri = results.associateBy { it.item.uri }
        return MediaSorter.sort(results.map { it.item }, option).mapNotNull { byUri[it.uri] }
    }

    /** Updates the small result-header area without leaving an empty band above the grid. */
    private fun setSearchResultSummary(text: CharSequence) {
        binding.searchResultSummary.text = text
        updateSearchHeaderVisibility()
    }

    private fun updateSearchResultCount() {
        // Chip sections carry a useful album filter in this position; a photo count would merely
        // repeat information the grid already communicates.
        if (selectedSearchSection in SearchAlbumChipSections) {
            setSearchResultSummary("")
            return
        }
        val section = searchSectionResults.firstOrNull { it.section == selectedSearchSection }
        val total = section?.count ?: fullSearchResults.size
        setSearchResultSummary(when {
            total == 0 -> getString(R.string.no_results)
            section != null -> "${section.section.label} · $total"
            total == 1 -> resources.getQuantityString(R.plurals.result_count, 1, 1)
            else -> getString(R.string.photos_count_summary, total)
        })
    }

    private fun onSearchClear() {
        if (effectiveQuery().isBlank() && !imageSearchActive) {
            closeSearch(clearQuery = true)
            return
        }
        activeFilters.clear()
        imageSearchActive = false
        clearImageSearchThumb()
        suppressSearchInput = true
        binding.searchInput.text?.clear()
        suppressSearchInput = false
        updateSearchPillState()
        renderSearchEmptyState()
        resetGridToTop()
        setSearchResultSummary("")
        binding.searchInput.requestFocus()
    }

    private fun paginateSearchResults() {
        if (currentDisplayedSearchResultCount >= fullSearchResults.size) return

        val nextBatch = fullSearchResults
            .drop(currentDisplayedSearchResultCount)
            .take(SEARCH_PAGE_SIZE)

        if (nextBatch.isEmpty()) return

        val newCells = buildSearchPhotoCells(nextBatch)

        currentDisplayedSearchResultCount += nextBatch.size
        adapter.appendCells(newCells)
        updateSearchResultCount()
    }

    /** Image-to-image search across the whole library using the image embedding. */
    private fun searchSimilarImage(uri: Uri, cropRect: FloatArray? = null) {
        // Defence in depth: every current caller is already gated, but no future caller should be
        // able to reach the paid embedding pass without the unlock.
        if (FreeTier.visualSearchLocked(Entitlements.isUnlocked(this))) {
            ProUpsell.showImageSearch(this)
            return
        }
        val repo = repository ?: return
        val isRegion = cropRect != null && cropRect.size >= 4

        currentMode = Mode.Search
        imageSearchActive = true
        binding.searchPanel.visibility = View.VISIBLE
        suppressSearchInput = true
        binding.searchInput.setText("")
        suppressSearchInput = false
        showImageSearchThumb(uri, cropRect)
        binding.imageGrid.removeCallbacks(fastScrollVisibilityRunnable)
        binding.fastScrollIndicator.visibility = View.GONE
        binding.screenTitle.visibility = View.GONE
        binding.searchBox.visibility = View.VISIBLE
        syncSearchClearButton()
        updateDrawerState()
        updateBottomPanelState()
        updateSearchPillState()
        // The embedding pass is slow, so the grid may sit on the searching row — but only when it
        // has no result of its own to keep (see showSearchPending).
        showSearchPending()

        searchJob?.cancel()
        searchJob = lifecycleScope.launch {
            // Image-to-image needs the vision encoder; load it on demand if it was deferred.
            if (imageEncoder == null) loadVisionEncoder().await()
            if (!imageSearchActive || currentMode != Mode.Search) return@launch
            val pool = imageItems
            val byUri = pool.associateBy { it.uri }
            val hits = withContext(Dispatchers.Default) {
                val embedding = if (isRegion) {
                    val region = android.graphics.RectF(cropRect!![0], cropRect[1], cropRect[2], cropRect[3])
                    repo.imageEmbeddingForRegion(uri, region)
                } else {
                    repo.imageEmbedding(uri)
                } ?: return@withContext null
                repo.searchByEmbedding(embedding, excludeUri = uri.toString(), floor = SIMILAR_IMAGE_FLOOR, limit = 500)
            }
            if (!imageSearchActive || currentMode != Mode.Search) return@launch
            if (hits == null) {
                MetroBanner.show(this@MainActivity, "Couldn't analyze this image yet — try after indexing")
                renderSearchResults("", emptyList(), "No similar photos")
                return@launch
            }
            val results = hits.mapNotNull { hit ->
                byUri[hit.uri]?.let { item ->
                    PhotoSearchResult(item, SearchSources(ai = true, metadata = false), hit.score)
                }
            }
            renderSearchResults("", results, "No similar photos found")
        }
    }

    private fun isSearchSessionCurrent(
        query: String,
        mode: SearchMode,
        section: Section,
        albumId: String?
    ): Boolean {
        return currentMode == Mode.Search &&
            effectiveQuery() == query &&
            searchMode == mode &&
            activeSection == section &&
            currentAlbum?.id == albumId
    }

    /** Composes the free text and the selected structured filters into the search query. */
    private fun effectiveQuery(): String {
        val text = binding.searchInput.text?.toString()?.trim().orEmpty()
        return (listOf(text) + activeFilters)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim()
    }

    private fun onFiltersChanged() {
        if (imageSearchActive) {
            imageSearchActive = false
            clearImageSearchThumb()
        }
        if (effectiveQuery().isBlank()) {
            clearSearchSections()
            renderSearchEmptyState()
            resetGridToTop()
        } else {
            submitSearch()
        }
    }

    /** Builds the virtual People collection from persisted recognized faces. */
    private suspend fun loadPeopleCollection(): GalleryRepository.Album? {
        val faceDao = com.devomind.gallerysearch.db.GalleryDatabase
            .getInstance(applicationContext)
            .faceDao()
        val faceCount = faceDao.countAll()
        if (faceCount < MinPeopleFaces) return null
        return GalleryRepository.Album(
            id = PeopleAlbumId,
            name = getString(R.string.people_title),
            count = faceCount,
            coverUri = faceDao.bestRecognizedFacePhotoUri()?.let(Uri::parse)
        )
    }

    private fun refreshPeopleCollection() {
        val requestGeneration = ++peopleCollectionRefreshGeneration
        lifecycleScope.launch {
            val updated = withContext(Dispatchers.IO) { loadPeopleCollection() }
            if (requestGeneration != peopleCollectionRefreshGeneration || updated == peopleCollection) return@launch
            peopleCollection = updated
            if (librarySnapshotReady && activeSection == Section.Collection && currentMode == Mode.Browse) {
                binding.imageGrid.post {
                    if (!isFinishing && librarySnapshotReady &&
                        activeSection == Section.Collection && currentMode == Mode.Browse
                    ) renderCurrentSection()
                }
            }
        }
    }

    private fun updateSearchPillState() {
        // Mode-gated, not visibility-gated: the summary panel now collapses when empty,
        // which is precisely the blank-query state this function serves.
        if (currentMode != Mode.Search || effectiveQuery().isNotBlank()) return
        clearSearchSections()
    }

    private fun clearSearchSections() {
        locationSectionJob?.cancel()
        searchSectionResults = emptyList()
        selectedSearchSection = null
        selectedSearchAlbumId = null
        searchAlbumScopePicked = false
        searchLandingVisible = false
        clearSearchAlbumChips()
    }

    /**
     * Detaches every result owner from the query that is about to change, so nothing stale can be
     * paged, opened or counted while the new one resolves. The rendered cells are not touched here
     * — see [showSearchPending] for why.
     */
    private fun clearSearchPresentationForPendingInput() {
        searchResultsMaster = emptyList()
        fullSearchResults = emptyList()
        currentDisplayedSearchResultCount = 0
        clearSearchSections()
        if (effectiveQuery().isBlank() && !imageSearchActive) {
            renderSearchEmptyState()
            setSearchResultSummary("")
            return
        }
        showSearchPending()
    }

    /**
     * The "Searching your library" row for a query that is still resolving, shown *instead of* the
     * result only when there is no result to keep.
     *
     * Every keystroke used to blank the grid to this row, so cards a user was reading vanished and
     * came back a debounce later — a flash on each key. What is on screen while a new query runs is
     * the previous query's result, which the render replaces in place, so the honest state is to
     * leave it alone. The row is still worth its flash when the grid holds the pre-query hints (the
     * first query of a session) or an older loading row, where there is nothing to preserve.
     */
    private fun showSearchPending() {
        if (adapter.isShowingResults()) return
        adapter.replaceCells(listOf(GalleryCell.Loading(getString(R.string.search_loading))))
        resetGridToTop()
        // Only the centered loading cell carries the label; keeping the summary empty collapses the
        // header row above it so "Searching your library" isn't drawn twice.
        setSearchResultSummary("")
    }

    private fun openSearchSection(section: SearchSection) {
        val group = searchSectionResults.firstOrNull { it.section == section } ?: return
        selectedSearchSection = section
        searchLandingVisible = false
        if (section !in SearchAlbumChipSections) clearSearchAlbumChips()
        if (section == SearchSection.Albums && group.albums.isNotEmpty()) {
            // Album search is based solely on album names. Open album tiles rather than turning
            // every photo inside a matching album into a search hit.
            fullSearchResults = emptyList()
            currentDisplayedSearchResultCount = 0
            val albumSort = SortManager.optionFor(this, AlbumsSortScope)
            val cells = group.albums.sortedWith(albumComparator(albumSort)).map(GalleryCell::AlbumCell)
            adapter.replaceCells(withSortAffordance(cells, albumSort.label))
            resetGridToTop()
            return
        }
        fullSearchResults = group.results
        applySortAndShow()
    }

    /**
     * Reuses the horizontal album-pill treatment from Compression's "Choose other photos" view.
     * Pills are built from the section's hits themselves, so each choice always yields a non-empty
     * result grid. When search began inside a real album, its MediaStore bucket is selected by
     * default until the user taps a pill — including "All", whose id is the same null the default
     * writes, hence [searchAlbumScopePicked]. The pool spans the whole library, so every album with
     * hits gets a pill.
     */
    private fun renderSearchAlbumChips(results: List<PhotoSearchResult>) {
        val showChips = selectedSearchSection in SearchAlbumChipSections
        binding.searchAlbumChipScroll.visibility = if (showChips) View.VISIBLE else View.GONE
        if (!showChips) {
            updateSearchHeaderVisibility()
            return
        }

        val albumsInResults = results
            .groupBy { it.item.bucketId }
            .mapNotNull { (id, matches) ->
                id.takeIf { it.isNotBlank() }?.let { Triple(it, matches.first().item.bucketName, matches.size) }
            }
            .sortedWith(compareByDescending<Triple<String, String, Int>> { it.third }.thenBy { it.second })

        val availableIds = albumsInResults.mapTo(HashSet()) { it.first }
        if (!searchAlbumScopePicked) {
            selectedSearchAlbumId = currentAlbum
                ?.takeIf { it.kind == AlbumKind.Device && it.id in availableIds }
                ?.id
        } else if (selectedSearchAlbumId != null && selectedSearchAlbumId !in availableIds) {
            // The picked album stopped having hits in this set (a section or sort change): fall back to
            // All instead of filtering to a pill that is no longer on the row.
            selectedSearchAlbumId = null
        }

        binding.searchAlbumChipRow.removeAllViews()
        fun addChip(label: String, albumId: String?) {
            val chip = layoutInflater.inflate(
                R.layout.item_search_chip,
                binding.searchAlbumChipRow,
                false
            ) as TextView
            chip.text = label
            val active = selectedSearchAlbumId == albumId
            chip.setBackgroundColor(if (active) DesignTokens.accent(this) else getColor(R.color.metroBgCard))
            chip.setTextColor(
                if (active) getColor(R.color.metroTextPrimary) else getColor(R.color.metroTextStrong)
            )
            chip.setOnClickListener {
                // Recorded even when the pill is already the derived default: a tap is an explicit
                // choice, and from now on the album-derived default must not overwrite it.
                searchAlbumScopePicked = true
                if (selectedSearchAlbumId == albumId) return@setOnClickListener
                selectedSearchAlbumId = albumId
                applySortAndShow()
            }
            binding.searchAlbumChipRow.addView(chip)
        }

        addChip("All", null)
        albumsInResults.forEach { (id, name) -> addChip(name, id) }
        updateSearchHeaderVisibility()
    }

    private fun clearSearchAlbumChips() {
        binding.searchAlbumChipScroll.visibility = View.GONE
        binding.searchAlbumChipRow.removeAllViews()
        updateSearchHeaderVisibility()
    }

    private fun updateSearchHeaderVisibility() {
        val hasSummary = binding.searchResultSummary.text.isNotEmpty()
        binding.searchHeaderRow.visibility = if (hasSummary) View.VISIBLE else View.GONE
        val hasAlbumChips = binding.searchAlbumChipScroll.visibility == View.VISIBLE
        binding.searchPanel.visibility = if (hasSummary || hasAlbumChips) View.VISIBLE else View.GONE
    }

    /** Re-reads the search-only tag cache after the viewer (Room-only tag writes) may have changed it. */
    private suspend fun refreshTagCache() {
        val tags = withContext(Dispatchers.IO) { dbRepository?.getAllTags().orEmpty() }
        val uris = withContext(Dispatchers.IO) {
            tags.associate { tag ->
                tag.id to dbRepository?.getMediaUrisForTag(tag.id).orEmpty().toSet()
            }
        }
        allTags = tags
        tagUriMap = uris
        tagCacheStale = false
    }

    private suspend fun buildSearchSections(
        query: String,
        results: List<PhotoSearchResult>,
        personScoped: Boolean = false,
        peopleResultUris: Set<String>? = null,
        forceSmartSection: Boolean = false
    ): List<SearchSectionResult> {
        val resultByUri = results.associateBy { it.item.uri.toString() }
        val text = StructuredSearch.parse(query).textQuery.trim().lowercase(Locale.getDefault())
        // Tag edits never reach this screen as media events, so unstale the cache at search time.
        if (tagCacheStale) refreshTagCache()
        val smart = results.filter { it.sources.ai }
        val metadata = results.filter { it.sources.metadata }
        val matchedAlbums = if (text.isBlank()) emptyList() else albums.filter { it.name.lowercase(Locale.getDefault()).contains(text) }
        val matchedTags = if (text.isBlank()) emptyList() else allTags.filter { it.name.lowercase(Locale.getDefault()).contains(text) }
        val tagUris = matchedTags.flatMapTo(LinkedHashSet()) { tag -> tagUriMap[tag.id].orEmpty() }
        val explicitPeople = peopleResultUris?.mapNotNull(resultByUri::get).orEmpty()
        // Name-based sections (Albums/Tags) resolve through the current photo pool and
        // stand on their own — they are never intersected with the semantic/metadata result sets.
        val pool = currentSearchPhotoItems()
        val itemsByUri = pool.associateBy { it.uri }
        return buildList {
            val smartSectionResults = if (forceSmartSection) results else smart
            smartSectionResults.takeIf { it.isNotEmpty() }?.let {
                add(SearchSectionResult(SearchSection.Smart, it.size, it))
            }
            // Person-scoped sentences ("anusree and divya") already Smart-label every hit; re-listing
            // the person photos under Metadata just duplicates the Smart section, so suppress it.
            if (!personScoped) {
                metadata.takeIf { it.isNotEmpty() }?.let { add(SearchSectionResult(SearchSection.Metadata, it.size, it)) }
            }
            matchedAlbums.takeIf { it.isNotEmpty() }?.let {
                val covers = it.mapIndexedNotNull { index, album ->
                    itemsByUri[album.coverUri]?.let { item ->
                        PhotoSearchResult(item, SearchSources(), 1f - index * 0.01f)
                    }
                }
                add(SearchSectionResult(SearchSection.Albums, it.size, covers, it))
            }
            // Tags: photos carrying a tag whose name matches the query — same independence rule.
            if (tagUris.isNotEmpty()) {
                val tagResults = tagUris.mapNotNull { uri ->
                    itemsByUri[Uri.parse(uri)]?.let { PhotoSearchResult(it, SearchSources(), 1f) }
                }
                if (tagResults.isNotEmpty()) {
                    add(SearchSectionResult(SearchSection.Tags, tagResults.size, tagResults))
                }
            }
            if (!personScoped && explicitPeople.isNotEmpty()) {
                add(SearchSectionResult(SearchSection.People, explicitPeople.size, explicitPeople))
            }
        }
    }

    /**
     * Resolves the "Locations" card after the semantic/metadata results are already on screen.
     *
     * The pass reads MediaProvider (EXIF for photos never opened in the viewer), the GPS table and the
     * geocode cache, so running it inside [buildSearchSections] delayed every text search by the time
     * it took to read a bounded batch of photos — on the render path, for a card most queries never
     * fill. Appending it re-enters [showSearchLanding], which keeps the scroll position because the
     * landing is already showing.
     */
    private fun scheduleLocationSection(
        query: String,
        sessionMode: SearchMode,
        sessionSection: Section,
        sessionAlbumId: String?
    ) {
        locationSectionJob?.cancel()
        val text = StructuredSearch.parse(query).textQuery.trim()
        val db = dbRepository
        if (text.isBlank() || db == null) return
        val pool = currentSearchPhotoItems()
        if (pool.isEmpty()) return
        // The EXIF sweep covers the whole library, not the section-scoped pool: the repair cursor is
        // an index into a stable list, and a Favorites- or folder-scoped search would otherwise
        // advance it over a shorter list and skip rows. Matching results are still mapped through
        // [pool], so which photos the card can show is unchanged.
        val libraryUris = imageItems.map { it.uri }
        locationSectionJob = lifecycleScope.launch {
            // matchingUris dispatches its own I/O; this await suspends the coroutine, not the thread.
            val locationUris = LocationSearch.matchingUris(
                this@MainActivity, text, db, libraryUris
            )
            if (locationUris.isEmpty()) return@launch
            if (!isSearchSessionCurrent(query, sessionMode, sessionSection, sessionAlbumId)) return@launch
            if (searchSectionResults.any { it.section == SearchSection.Locations }) return@launch
            val itemsByUri = pool.associateBy { it.uri }
            val results = locationUris.mapNotNull { uri ->
                itemsByUri[Uri.parse(uri)]?.let { item -> PhotoSearchResult(item, SearchSources(), 1f) }
            }
            if (results.isEmpty()) return@launch
            searchSectionResults = searchSectionResults +
                SearchSectionResult(SearchSection.Locations, results.size, results)
            // The landing is the only surface that lists sections. A drilled-in grid keeps its
            // viewport and still finds the card when the user comes back to the landing.
            if (selectedSearchSection == null) showSearchLanding()
        }
    }

    private fun createSearchPillView(
        label: String,
        selected: Boolean,
        onClick: () -> Unit
    ): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(
                this@MainActivity,
                if (selected) R.drawable.search_filter_chip_active_bg else R.drawable.search_filter_chip_bg
            )
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            isClickable = true
            isFocusable = true
            addView(TextView(this@MainActivity).apply {
                text = label
                textSize = 14f
                includeFontPadding = false
                maxWidth = dp(160)
                ellipsize = TextUtils.TruncateAt.END
                setSingleLine()
                setTextColor(if (selected) Color.WHITE else ContextCompat.getColor(this@MainActivity, R.color.metroTextPrimary))
            })
            setOnClickListener { onClick() }
        }
    }

    private fun showImageSearchThumb(uri: Uri, cropRect: FloatArray? = null) {
        binding.searchImageThumb.visibility = View.VISIBLE
        binding.searchImageThumb.setOnClickListener { clearImageSearch() }
        binding.searchSparkle.visibility = View.GONE
        stopSearchHintCycle()
        binding.searchInput.hint = if (cropRect != null) "Photos similar to this region" else "Photos similar to this image"

        if (cropRect == null || cropRect.size < 4) {
            com.bumptech.glide.Glide.with(this)
                .load(uri)
                .centerCrop()
                .into(binding.searchImageThumb)
            return
        }

        // Region search: show the cropped preview so the user sees exactly what's being matched.
        val repo = repository
        val region = android.graphics.RectF(cropRect[0], cropRect[1], cropRect[2], cropRect[3])
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) { repo?.regionThumbnail(uri, region) }
            if (!imageSearchActive) return@launch
            if (bitmap != null) {
                com.bumptech.glide.Glide.with(this@MainActivity).clear(binding.searchImageThumb)
                binding.searchImageThumb.scaleType = ImageView.ScaleType.CENTER_CROP
                binding.searchImageThumb.setImageBitmap(bitmap)
            } else {
                com.bumptech.glide.Glide.with(this@MainActivity).load(uri).centerCrop().into(binding.searchImageThumb)
            }
        }
    }

    private fun clearImageSearchThumb() {
        binding.searchImageThumb.visibility = View.GONE
        binding.searchImageThumb.setOnClickListener(null)
        com.bumptech.glide.Glide.with(this).clear(binding.searchImageThumb)
        binding.searchSparkle.visibility = View.VISIBLE
        startSearchHintCycle()
    }

    private fun clearImageSearch() {
        imageSearchActive = false
        clearImageSearchThumb()
        updateSearchPillState()
        if (effectiveQuery().isBlank()) {
            renderSearchEmptyState()
            resetGridToTop()
        } else {
            submitSearch()
        }
    }

    private fun formatSearchToken(key: String, value: String): String {
        return if (value.any { it.isWhitespace() }) {
            "$key:\"$value\""
        } else {
            "$key=$value"
        }
    }

    private fun filterSummaryText(parsedQuery: StructuredSearch.ParsedQuery, resultCount: Int): String {
        val filterCount = parsedQuery.filters.size
        return if (filterCount <= 0) {
            resources.getQuantityString(R.plurals.result_count, resultCount, resultCount)
        } else {
            resources.getQuantityString(R.plurals.photos_match_filters, resultCount, resultCount, filterCount)
        }
    }

    private fun resetGridToTop(expectedScrollRevision: Long? = null) = scrollGridTo(0, 0, expectedScrollRevision)

    /**
     * Notes how far the albums grid was scrolled before a detail page replaces it, so the return
     * to the list can resume there. Recorded only while the albums list is what's on screen: a
     * detail opened from another section disarms the resume instead of inheriting a stale spot.
     */
    private fun rememberAlbumsGridScroll() {
        if (activeSection != Section.Albums || currentMode != Mode.Browse) {
            albumsGridScrollAnchor = null
            return
        }
        val manager = binding.imageGrid.layoutManager as? GridLayoutManager ?: return
        val position = manager.findFirstVisibleItemPosition()
        if (position < 0) return
        val offset = (manager.findViewByPosition(position)?.top ?: 0) - binding.imageGrid.paddingTop
        albumsGridScrollAnchor = position to offset
    }

    private fun scrollGridTo(position: Int, offset: Int, expectedScrollRevision: Long? = null) {
        // A timeline render can take long enough for the user to start scrolling the previous
        // content. In that case the newer content may still be applied, but it must not reset
        // their viewport once the asynchronous build finishes.
        if (expectedScrollRevision != null && gridScrollRevision != expectedScrollRevision) return
        val resetRevision = gridScrollRevision
        // Clear GridLayoutManager's span caches so a freshly replaced cell list
        // lays out with the correct span sizes on the very first pass (otherwise
        // collage tiles briefly render with stale span widths).
        (binding.imageGrid.layoutManager as? GridLayoutManager)?.spanSizeLookup?.apply {
            isSpanIndexCacheEnabled = false
            isSpanGroupIndexCacheEnabled = false
            invalidateSpanIndexCache()
            invalidateSpanGroupIndexCache()
        }
        binding.imageGrid.stopScroll()
        binding.imageGrid.post {
            if (!binding.imageGrid.isAttachedToWindow) return@post
            if (gridScrollRevision != resetRevision) {
                binding.fastScrollIndicator.syncToRecyclerView()
                dismissLoadingOverlay()
                return@post
            }
            // Offset 0 on position 0 is the top, which is what a plain scrollToPosition(0) asked
            // for; the paired form also lets a restored viewport land mid-row.
            val manager = binding.imageGrid.layoutManager as? GridLayoutManager
            if (manager != null) {
                manager.scrollToPositionWithOffset(position, offset)
            } else {
                binding.imageGrid.scrollToPosition(position)
            }
            binding.fastScrollIndicator.syncToRecyclerView()
            dismissLoadingOverlay()
        }
    }

    private var loadingOverlayDismissed = false
    private var keepSplash = true

    private fun dismissLoadingOverlay() {
        keepSplash = false
        if (loadingOverlayDismissed) return
        loadingOverlayDismissed = true
        binding.loadingOverlay.animate()
            .alpha(0f)
            .setDuration(220)
            .withEndAction { binding.loadingOverlay.visibility = View.GONE }
            .start()
    }

    private fun safeFormat(
        formatter: DateTimeFormatter,
        millis: Long,
        fallback: String
    ): String {
        return runCatching { formatter.format(Instant.ofEpochMilli(millis)) }.getOrDefault(fallback)
    }

    /** Friendly day header title: "Today", "Yesterday", or the short weekday + date. */
    private fun dayHeaderTitle(millis: Long): String {
        val date = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()
        val today = LocalDate.now(ZoneId.systemDefault())
        return when (date) {
            today -> getString(R.string.today)
            today.minusDays(1) -> getString(R.string.yesterday)
            else -> safeFormat(dayFormatter, millis, "")
        }
    }

    private fun normalizedRank(index: Int, total: Int): Float {
        if (total <= 0) return 0f
        if (total == 1) return 1f
        return 1f - (index.toFloat() / total.toFloat())
    }

    private fun openAlbum(album: GalleryRepository.Album) {
        if (album.id == PeopleAlbumId) {
            startActivity(Intent(this, PersonAlbumsActivity::class.java))
            return
        }
        if (album.kind == AlbumKind.Device) {
            renderAlbumDetail(album)
            return
        }
        val record = collectionAlbums.find { it.id == album.id } ?: return
        renderCollectionAlbumDetail(record)
    }

    private fun showAlbumPinMenu(album: GalleryRepository.Album, anchor: View) {
        if (album.kind != AlbumKind.Device) {
            collectionAlbums.find { it.id == album.id }?.let { showCollectionAlbumMenu(it, anchor) }
            return
        }
        val isPinned = albumPinStore.isPinned(album.id)
        MetroDropdownMenu.show(
            anchor,
            listOf(
                MetroDropdownMenu.Item(if (isPinned) "Unpin album" else "Pin album") {
                    if (isPinned) albumPinStore.unpin(album.id) else albumPinStore.pin(album.id)
                    if (currentMode == Mode.Browse && currentAlbum == null) {
                        renderCurrentSection()
                    }
                }
            )
        )
    }

    private fun showCollectionAlbumMenu(record: CollectionAlbum, anchor: View) {
        val isSmart = record.kind == AlbumKind.Smart
        MetroDropdownMenu.show(
            anchor,
            buildList {
                // A folder album owns its folder, so putting photos in it is the one thing worth offering
                // from inside. The other kinds are read out of the library or a search, so nothing the user
                // adds by hand would survive the next render. Move/copy runs on scoped storage now: the
                // copies land through a MediaStore insert and a move's originals leave via the delete policy.
                if (record.kind == AlbumKind.Folder && FeatureFlags.ALBUM_FOLDER_OPS_ENABLED) {
                    add(MetroDropdownMenu.Item(getString(R.string.album_add_photos)) {
                        showAlbumAddPhotosDialog(record)
                    })
                }
                // Only a smart album has something to rebuild: the other kinds hold a rule the library
                // is read through on every render, so they are never stale.
                if (isSmart) add(MetroDropdownMenu.Item("Refresh") { handleSmartAlbumRefresh(record) })
                add(MetroDropdownMenu.Item("Rename") { showRenameCollectionAlbumDialog(record) })
                if (isSmart) add(MetroDropdownMenu.Item("Edit prompt") { showEditPromptDialog(record) })
                if (record.kind == AlbumKind.Tags) {
                    add(MetroDropdownMenu.Item("Edit tags") { showTagAlbumDialog(record) })
                }
                // A saved album lives under PINNED or OTHERS, never both and never neither, so the
                // menu has to be able to move it either way — an unpinned album is now still on the
                // page and needs a way back up.
                val isPinned = albumPinStore.isPinned(record.id)
                add(
                    MetroDropdownMenu.Item(if (isPinned) "Unpin" else "Pin") {
                        if (isPinned) albumPinStore.unpin(record.id) else albumPinStore.pin(record.id)
                        renderCurrentSection()
                    }
                )
                add(MetroDropdownMenu.Item("Delete", danger = true) { confirmDeleteCollectionAlbum(record) })
            }
        )
    }

    private fun handleSmartAlbumRefresh(smart: CollectionAlbum) {
        lifecycleScope.launch {
            refreshSmartAlbum(smart)
            if (currentMode == Mode.CollectionAlbumDetail && currentCollectionAlbum?.id == smart.id) {
                val refreshed = collectionAlbumStore.get(smart.id)
                if (refreshed != null) renderCollectionAlbumDetail(refreshed)
            } else {
                renderCurrentSection()
            }
        }
    }

    private fun showRenameCollectionAlbumDialog(smart: CollectionAlbum) {
        MetroDialog.input(
            this,
            title = "Rename album",
            label = "NAME",
            positive = "Rename",
            initial = smart.name,
            iconRes = collectionAlbumIconRes(smart.kind)
        ) { newName ->
            collectionAlbums = collectionAlbumStore.upsert(
                smart.copy(name = newName, updatedAt = System.currentTimeMillis())
            )
            if (currentMode == Mode.CollectionAlbumDetail && currentCollectionAlbum?.id == smart.id) {
                currentCollectionAlbum = collectionAlbumStore.get(smart.id)
            }
            renderCurrentSection()
        }
    }

    private fun showEditPromptDialog(smart: CollectionAlbum) {
        MetroDialog.input(
            this,
            title = "Edit prompt",
            label = "WHAT TO FIND",
            positive = "Save & refresh",
            initial = smart.prompt,
            iconRes = R.drawable.ic_deepix_ai_orb_24
        ) { newPrompt ->
            val updated = smart.copy(prompt = newPrompt, updatedAt = System.currentTimeMillis())
            collectionAlbums = collectionAlbumStore.upsert(updated)
            handleSmartAlbumRefresh(updated)
        }
    }

    private fun confirmDeleteCollectionAlbum(album: CollectionAlbum) {
        MetroDialog.confirm(
            this,
            title = getString(R.string.delete_album_title, albumKindLabel(album.kind)),
            message = getString(R.string.delete_album_message, album.name),
            positive = getString(R.string.delete),
            danger = true
        ) {
            collectionAlbumStore.delete(album.id)
            albumPinStore.unpin(album.id)
            collectionAlbums = collectionAlbumStore.getAll()
            if (currentMode == Mode.CollectionAlbumDetail && currentCollectionAlbum?.id == album.id) {
                currentCollectionAlbum = null
                navigateToSection(activeSection)
            } else {
                renderCurrentSection()
            }
        }
    }

    /** The word a menu or a dialog calls this kind of album. */
    private fun albumKindLabel(kind: AlbumKind): String = when (kind) {
        AlbumKind.Smart -> getString(R.string.album_kind_smart)
        AlbumKind.Folder -> getString(R.string.album_kind_folder)
        AlbumKind.Tags -> getString(R.string.album_kind_tags)
        AlbumKind.Device -> "album"  // a device album is never deleted through this menu
    }

    private fun collectionAlbumIconRes(kind: AlbumKind): Int = when (kind) {
        AlbumKind.Folder -> R.drawable.ic_fluent_folder_24_regular
        AlbumKind.Tags -> R.drawable.ic_fluent_tag_24_regular
        else -> R.drawable.ic_deepix_ai_orb_24
    }

    private fun renderCollectionAlbumDetail(album: CollectionAlbum, keepViewport: Boolean = false) {
        renderJob?.cancel()
        preAlbumDetailSection = activeSection
        if (!keepViewport) rememberAlbumsGridScroll()
        currentMode = Mode.CollectionAlbumDetail
        currentCollectionAlbum = album
        binding.searchPanel.visibility = View.GONE
        updateTopBarForMode(album.name)
        updateDrawerState()
        updateBottomPanelState()
        showBottomPanel()

        renderPagedTimeline(
            collectionAlbumItems(album),
            collectionAlbumEmptyCell(album),
            collectionAlbumScopeKey(album),
            keepViewport = keepViewport
        )
    }

    /** Why the album is empty says what to do about it, and only a smart album can be refreshed. */
    private fun collectionAlbumEmptyCell(album: CollectionAlbum): GalleryCell.Empty = when (album.kind) {
        AlbumKind.Folder -> if (AlbumRules.isAlbumFolderPath(album.folderPath)) {
            // The album made this folder, so an empty one is simply not filled yet.
            GalleryCell.Empty(
                text = getString(R.string.folder_album_empty, album.name),
                hint = getString(R.string.folder_album_empty_hint),
                iconRes = R.drawable.ic_fluent_folder_24_regular
            )
        } else {
            GalleryCell.Empty(
                text = getString(R.string.folder_album_gone, album.name),
                hint = getString(R.string.folder_album_gone_hint),
                iconRes = R.drawable.ic_fluent_folder_24_regular
            )
        }
        AlbumKind.Tags -> GalleryCell.Empty(
            text = getString(R.string.collection_album_empty_tags),
            hint = getString(R.string.collection_album_empty_tags_hint),
            iconRes = R.drawable.ic_fluent_tag_24_regular
        )
        else -> GalleryCell.Empty(
            text = "No matches yet",
            hint = "This smart album fills itself as matching photos are indexed. " +
                "Refresh it from the album menu, or broaden its description.",
            iconRes = R.drawable.ic_deepix_ai_orb_24
        )
    }

    // ------------------------------------------------------------------ saving an album ("+")

    /**
     * The Albums page's "+". Three kinds, in the order a person is likeliest to reach for them: an
     * album the phone fills from a description, an album of a folder the app makes and keeps,
     * and an album of the photos they tagged themselves.
     */
    private fun showCreateAlbumMenu() {
        MetroDropdownMenu.show(
            binding.addAlbumBtn,
            listOf(
                MetroDropdownMenu.Item(getString(R.string.album_kind_smart)) { showCreateSmartAlbumDialog() },
                MetroDropdownMenu.Item(getString(R.string.album_kind_folder)) { askFolderAlbumName() },
                MetroDropdownMenu.Item(getString(R.string.album_kind_tags)) { showTagAlbumDialog(null) }
            )
        )
    }

    private fun askFolderAlbumName() {
        MetroDialog.input(
            this,
            title = getString(R.string.folder_album_name_title),
            label = getString(R.string.label_name),
            positive = getString(R.string.create),
            hint = getString(R.string.folder_album_name_hint),
            iconRes = R.drawable.ic_fluent_folder_24_regular
        ) { name -> createFolderAlbum(name) }
    }

    /**
     * Makes an album of a folder of the app's own, named after the album. The alternative — browsing the
     * device for a folder to mirror — asked which of dozens of directories the user was about to want as
     * an album, and picked one that already had other things in it. Here the folder is empty and the
     * album decides what goes in it.
     */
    private fun createFolderAlbum(name: String) {
        val folderPath = AlbumRules.albumFolderPath(
            albumFolderRootSegment(),
            AlbumRules.AlbumFolderParent,
            name
        )
        if (folderPath == null) {
            MetroDialog.message(
                this,
                title = getString(R.string.album_kind_folder),
                message = getString(R.string.folder_album_bad_name),
                iconRes = R.drawable.ic_fluent_folder_24_regular
            )
            return
        }
        // The album's id is its folder, so a repeated name is the same album rather than a second one.
        val existing = collectionAlbums.find { it.id == CollectionAlbumStore.folderIdFor(folderPath) }
        if (existing != null) {
            MetroDialog.message(
                this,
                title = getString(R.string.album_kind_folder),
                message = getString(R.string.folder_album_exists, existing.name),
                iconRes = R.drawable.ic_fluent_folder_24_regular
            )
            return
        }
        val now = System.currentTimeMillis()
        saveCollectionAlbum(
            CollectionAlbum(
                id = CollectionAlbumStore.folderIdFor(folderPath),
                // The cleaned leaf rather than what was typed: the tile and the folder on disk say the
                // same thing, even when the name arrived with something the path cannot hold.
                name = folderPath.substringAfterLast('/'),
                prompt = "",
                searchMode = searchMode.name,
                memberUris = emptyList(),
                coverUri = null,
                createdAt = now,
                updatedAt = now,
                kind = AlbumKind.Folder,
                folderPath = folderPath
            ),
            pin = true
        )
        // Said out loud because the folder does not exist on disk yet — MediaStore makes it the moment
        // the first photo is put in, and the user needs to know where to look for it.
        MetroBanner.show(this, getString(R.string.folder_album_made, folderPath))
    }

    /** The public folder new album folders are made under, as the path segment MediaStore writes. */
    private fun albumFolderRootSegment(): String =
        IndexPreferences.getAlbumFolderDir(this)
            ?: if (IndexPreferences.getAlbumFolderRoot(this) == IndexPreferences.SAFE_ROOT_DOCUMENTS) {
                "Documents"
            } else {
                "Pictures"
            }

    /**
     * Opens the tag album dialog — a new one, or [existing] to edit it. Tags come from the same cache
     * the search row reads, and the viewer writes them straight to Room, so the cache is brought up to
     * date first rather than showing "no tags yet" for tags made a minute ago.
     */
    private fun showTagAlbumDialog(existing: CollectionAlbum?) {
        lifecycleScope.launch {
            if (tagCacheStale || allTags.isEmpty()) refreshTagCache()
            openTagAlbumDialog(existing)
        }
    }

    private fun openTagAlbumDialog(existing: CollectionAlbum?) {
        val tags = allTags.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        if (tags.isEmpty()) {
            MetroDialog.message(
                this,
                title = getString(R.string.album_kind_tags),
                message = getString(R.string.tag_album_none),
                iconRes = R.drawable.ic_fluent_tag_24_regular
            )
            return
        }
        val dialogView = layoutInflater.inflate(R.layout.dialog_tag_album, null)
        val chipRow = dialogView.findViewById<LinearLayout>(R.id.tagAlbumTags)
        val nameInput = dialogView.findViewById<EditText>(R.id.tagAlbumName)
        val cancelBtn = dialogView.findViewById<TextView>(R.id.tagAlbumCancel)
        val createBtn = dialogView.findViewById<TextView>(R.id.tagAlbumCreate)
        val selected = existing?.tagNames?.toHashSet() ?: hashSetOf<String>()

        val dialog = AlertDialog.Builder(this, R.style.Theme_GallerySearch_Dialog)
            .setView(dialogView)
            .create()

        if (existing != null) {
            nameInput.setText(existing.name)
            nameInput.setSelection(existing.name.length)
            createBtn.text = getString(R.string.save)
        }
        // Rebuilt on every tap: the pill pair (accent fill / outline) is the selection state, and
        // redrawing a row of chips costs nothing beside deciding which tags to pick.
        fun rebuildChips() {
            chipRow.removeAllViews()
            tags.forEach { tag ->
                chipRow.addView(createSearchPillView(tag.name, tag.name in selected) {
                    if (!selected.remove(tag.name)) selected.add(tag.name)
                    rebuildChips()
                })
            }
        }
        rebuildChips()

        cancelBtn.setOnClickListener { dialog.dismiss() }
        createBtn.setOnClickListener {
            // Offered in the display order, so an album's saved list does not depend on tap order.
            val chosen = tags.map { it.name }.filter { it in selected }
            if (chosen.isEmpty()) {
                MetroBanner.show(this, getString(R.string.tag_album_empty_tags))
                return@setOnClickListener
            }
            val name = nameInput.text.toString().trim()
            if (name.isEmpty()) {
                MetroBanner.show(this, getString(R.string.tag_album_empty_name))
                return@setOnClickListener
            }
            dialog.dismiss()
            saveTagAlbum(existing, name, chosen)
        }
        dialog.show()
    }

    /**
     * Adds photos to a folder album by picking them out of the rest of the library. An album reads its
     * folder on every render, so this writes files rather than editing a list: whatever lands in that
     * folder is in the album.
     */
    private fun showAlbumAddPhotosDialog(album: CollectionAlbum) {
        showAddPhotosToFolderDialog(
            targetPath = album.folderPath,
            alreadyIn = collectionAlbumItems(album).mapTo(HashSet()) { it.uri },
            targetName = album.name
        )
    }

    /**
     * Adds photos to a folder by picking them out of the rest of the library. A folder reads its
     * contents on every render, so this writes files rather than editing a list: whatever lands in
     * that folder is in it. The folder is named by its MediaStore-relative path, so the same picker
     * fills one of the app's own album folders and a device folder alike.
     */
    private fun showAddPhotosToFolderDialog(
        targetPath: String,
        alreadyIn: Set<Uri>,
        targetName: String
    ) {
        val candidates = imageItems.filterNot { it.uri in alreadyIn }
        if (candidates.isEmpty()) {
            MetroDialog.message(
                this,
                title = getString(R.string.album_add_photos),
                message = getString(R.string.album_nothing_to_add),
                iconRes = R.drawable.ic_fluent_folder_24_regular
            )
            return
        }
        openAlbumAddPhotosDialog(targetPath, targetName, candidates)
    }

    private fun openAlbumAddPhotosDialog(
        targetPath: String,
        targetName: String,
        candidates: List<GalleryRepository.MediaItem>
    ) {
        val view = layoutInflater.inflate(R.layout.dialog_album_add_photos, null)
        val grid = view.findViewById<RecyclerView>(R.id.albumPickGrid)
        val status = view.findViewById<TextView>(R.id.albumPickStatus)
        val cancelBtn = view.findViewById<TextView>(R.id.albumPickCancel)
        val copyBtn = view.findViewById<TextView>(R.id.albumPickCopy)
        val moveBtn = view.findViewById<TextView>(R.id.albumPickMove)
        val dialog = AlertDialog.Builder(this, R.style.Theme_GallerySearch_Dialog)
            .setView(view)
            .create()

        // Held in a variable the click lambda reads at tap time: a tile tap has to ask the adapter which
        // one it belongs to, and the adapter is what the tap lands on.
        var picker: ImageAdapter? = null
        var running = false
        val adapter = ImageAdapter(
            // A tap selects here rather than opening the viewer — this grid exists to pick, not to browse.
            onPhotoClick = { item, _ -> picker?.toggle(item.uri) },
            onSelectionChanged = { count ->
                if (!running) {
                    status.text = if (count == 0) getString(R.string.album_pick_none)
                    else getString(R.string.album_pick_count, count)
                }
            },
            onAlbumClick = {},
            onAlbumLongClick = { _, _ -> }
        )
        picker = adapter
        val columns = { Responsive.gridColumns(this, IndexPreferences.getGridColumnCount(this).coerceIn(3, 6)) }
        val layoutManager = GridLayoutManager(this, columns())
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = adapter.spanSizeAt(position, layoutManager.spanCount)
        }
        adapter.gridColumnCount = columns()
        grid.layoutManager = layoutManager
        grid.adapter = adapter
        grid.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val width = right - left
            if (width > 0 && width != oldRight - oldLeft) {
                val firstMeasure = adapter.gridWidthPx == 0
                adapter.gridWidthPx = width
                adapter.gridColumnCount = columns()
                layoutManager.spanCount = adapter.gridColumnCount
                if (firstMeasure) return@addOnLayoutChangeListener
                layoutManager.spanSizeLookup.invalidateSpanIndexCache()
                adapter.notifyItemRangeChanged(0, adapter.itemCount, "grid_change")
            }
        }
        adapter.replaceCells(candidates.map { GalleryCell.Photo(it) })

        fun setButtonsEnabled(enabled: Boolean) {
            cancelBtn.isClickable = enabled
            copyBtn.isClickable = enabled
            moveBtn.isClickable = enabled
            val alpha = if (enabled) 1f else 0.4f
            copyBtn.alpha = alpha
            moveBtn.alpha = alpha
        }

        fun start(move: Boolean) {
            if (running) return
            val chosen = adapter.selectedUris().toSet()
            val picked = candidates.filter { it.uri in chosen }
            if (picked.isEmpty()) {
                MetroBanner.show(this, getString(R.string.album_pick_none))
                return
            }
            running = true
            setButtonsEnabled(false)
            val progressLabel =
                if (move) R.string.album_move_progress else R.string.album_copy_progress
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    AlbumFolderOps.copyInto(
                        context = this@MainActivity,
                        sources = picked,
                        relativePath = targetPath,
                        onProgress = { done, total ->
                            runOnUiThread {
                                if (running) status.text = getString(progressLabel, done, total)
                            }
                        }
                    )
                }
                running = false
                dialog.dismiss()
                applyAlbumAddPhotos(result, move, targetName)
            }
        }

        cancelBtn.setOnClickListener { if (!running) dialog.dismiss() }
        copyBtn.setOnClickListener { start(move = false) }
        moveBtn.setOnClickListener { start(move = true) }
        dialog.show()
    }

    /**
     * What a finished copy run does. The album is filled *before* anything is deleted, and the originals
     * that leave go through the app's ordinary delete policy — Recycle Bin when it is on, so a move that
     * surprised someone stays undoable for its usual 30 days.
     */
    private fun applyAlbumAddPhotos(
        result: AlbumFolderOps.Result,
        move: Boolean,
        targetName: String
    ) {
        if (result.copied.isEmpty()) {
            // Nothing was verified, so nothing was deleted either.
            MetroBanner.show(this, getString(R.string.album_copy_none))
            return
        }
        val count = result.copied.size
        // The folder is named rather than called an album: it may be one of the device's own.
        val base = resources.getQuantityString(
            if (move) R.plurals.album_photos_moved else R.plurals.album_photos_copied,
            count,
            count,
            targetName
        )
        val message = if (result.failed.isEmpty()) base
        else "$base · ${getString(R.string.album_copy_failed, result.failed.size)}"
        if (move) {
            // The copies are put on screen while their originals still exist, so an album fills up before
            // anything leaves — and only the originals whose copy read back whole are handed to the delete.
            lifecycleScope.launch {
                refreshVisibleItems()?.join()
                performManagedDelete(result.copiedSources, outcomeLabel = message)
            }
        } else {
            MetroBanner.show(this, message)
            refreshVisibleItems()
        }
        lifecycleScope.launch { maybeStartBackgroundIndexing() }
    }

    private fun saveTagAlbum(existing: CollectionAlbum?, name: String, tagNames: List<String>) {
        val now = System.currentTimeMillis()
        val album = existing?.copy(name = name, tagNames = tagNames, updatedAt = now)
            ?: CollectionAlbum(
                id = CollectionAlbumStore.tagsId(),
                name = name,
                prompt = "",
                searchMode = searchMode.name,
                memberUris = emptyList(),
                coverUri = null,
                createdAt = now,
                updatedAt = now,
                kind = AlbumKind.Tags,
                tagNames = tagNames
            )
        saveCollectionAlbum(album, pin = existing == null)
    }

    /**
     * The one write path for a saved collection: store it, refresh the in-memory list, and re-render
     * whatever page is showing. [pin] puts a brand-new album under PINNED so it is where the user is
     * looking; unpinned albums stay on the page under OTHERS.
     */
    private fun saveCollectionAlbum(album: CollectionAlbum, pin: Boolean) {
        collectionAlbums = collectionAlbumStore.upsert(album)
        if (pin) albumPinStore.pin(album.id)
        if (currentMode == Mode.CollectionAlbumDetail && currentCollectionAlbum?.id == album.id) {
            renderCollectionAlbumDetail(album)
        } else {
            renderCurrentSection()
        }
    }

    /**
     * The Albums page's folder tree, built at most once per library snapshot. Deliberately separate
     * from [folderTreeRoots]: that one carries the Folders page's expansion state and is patched in
     * place as photos are hidden, while albums only ever ask the tree what a path holds.
     */
    private fun albumFolderRoots(): List<FolderNode> {
        albumFolderTree?.let { (source, roots) ->
            if (source === collectionItems) return roots
        }
        val roots = buildFolderTree(collectionItems)
        albumFolderTree = collectionItems to roots
        return roots
    }

    /**
     * The Albums-grid cells for every saved collection. A smart album reports the URIs it stored; a
     * folder or tag album asks the library how much it holds right now, so a tile's count is never
     * one photo behind — the same reason those kinds are not offered a Refresh.
     *
     * A folder album is folded from the device albums already in memory rather than from a folder tree
     * of every photo: a bucket is a directory, so the two agree, and the page no longer walks the whole
     * library on the UI thread the first time an album folder exists.
     */
    private fun collectionAlbumViews(): List<GalleryRepository.Album> {
        // The grid needs a count and a cover, not the membership itself, and one pass over the library
        // answers for every tag album at once — a photo can sit in several of them.
        val tagAlbums = collectionAlbums.filter { it.kind == AlbumKind.Tags }
        val tagCounts = HashMap<String, Int>(tagAlbums.size)
        val tagCovers = HashMap<String, GalleryRepository.MediaItem>(tagAlbums.size)
        if (tagAlbums.isNotEmpty()) {
            val memberships = tagAlbums.map { it to AlbumRules.tagUris(it.tagNames, allTags, tagUriMap) }
            collectionItems.forEach { item ->
                val key = item.uri.toString()
                memberships.forEach { (album, uris) ->
                    if (key in uris) {
                        tagCounts[album.id] = (tagCounts[album.id] ?: 0) + 1
                        if (!tagCovers.containsKey(album.id)) tagCovers[album.id] = item
                    }
                }
            }
        }
        return collectionAlbums.map { album ->
            when (album.kind) {
                AlbumKind.Folder -> {
                    val contents = AlbumRules.folderContents(albums, album.folderPath)
                    album.toAlbum(
                        count = contents.count,
                        coverUri = contents.coverUri?.toString()
                    )
                }
                AlbumKind.Tags -> album.toAlbum(
                    count = tagCounts[album.id] ?: 0,
                    coverUri = tagCovers[album.id]?.uri?.toString(),
                )
                else -> album.toAlbum()
            }
        }
    }

    /**
     * What a saved collection holds at this moment. The live kinds are resolved from the library on
     * every call rather than from a stored list, which is what takes a photo out of an album the same
     * instant it leaves the folder or loses the tag.
     */
    private fun collectionAlbumItems(album: CollectionAlbum): List<GalleryRepository.MediaItem> =
        when (album.kind) {
            AlbumKind.Folder -> {
                // The same walk the Folders page shows, so an album of a folder and that folder's own
                // row can never disagree about what is inside.
                val node = AlbumRules.findFolderNode(albumFolderRoots(), album.folderPath)
                node?.let { flattenFolderItems(it) }.orEmpty()
            }
            AlbumKind.Tags -> {
                val uris = AlbumRules.tagUris(album.tagNames, allTags, tagUriMap)
                collectionItems.filter { it.uri.toString() in uris }
            }
            else -> {
                // A smart album keeps the order its search ranked, which is the album's whole point.
                val order = album.memberUris.withIndex().associate { (index, uri) -> uri to index }
                collectionItems
                    .filter { it.uri.toString() in order.keys }
                    .sortedBy { order[it.uri.toString()] ?: Int.MAX_VALUE }
            }
        }

    private fun collectionAlbumScopeKey(album: CollectionAlbum): String =
        if (album.kind == AlbumKind.Smart) "smart:${album.id}" else album.id

    /**
     * Fills tag albums the moment the Albums page is opened after tag edits. The viewer writes tags
     * straight to Room and comes back with [tagCacheStale] set, and nothing else on this page reads
     * that cache — so without this an album would look empty until the next search refreshed it.
     */
    private fun refreshTagCacheForAlbums() {
        if (!tagCacheStale) return
        if (collectionAlbums.none { it.kind == AlbumKind.Tags }) return
        lifecycleScope.launch {
            refreshTagCache()
            if (currentMode == Mode.Browse && activeSection == Section.Albums) {
                rememberAlbumsGridScroll()
                renderAlbums()
            }
        }
    }

    private fun showCreateSmartAlbumDialog() {
        // Stopped at the door, not at Save: naming an album and describing it, only to be refused after,
        // is the distraction a cap should never cause. The count is the list already in memory.
        if (FreeTier.smartAlbumsBlocked(
                collectionAlbums.count { it.kind == AlbumKind.Smart },
                Entitlements.isUnlocked(this)
            )
        ) {
            ProUpsell.showSmartAlbumLimit(this)
            return
        }
        val dialogView = layoutInflater.inflate(R.layout.dialog_smart_album, null)
        val nameInput = dialogView.findViewById<EditText>(R.id.smartAlbumName)
        val promptInput = dialogView.findViewById<EditText>(R.id.smartAlbumPrompt)
        val suggestionRow = dialogView.findViewById<LinearLayout>(R.id.smartAlbumSuggestions)
        val cancelBtn = dialogView.findViewById<TextView>(R.id.smartAlbumCancel)
        val createBtn = dialogView.findViewById<TextView>(R.id.smartAlbumCreate)

        val dialog = AlertDialog.Builder(this, R.style.Theme_GallerySearch_Dialog)
            .setView(dialogView)
            .create()

        // Quick-start prompt chips: tapping fills the prompt (and the name if empty).
        val suggestions = listOf(
            "Beach days" to "sunset at the beach",
            "Food" to "food and meals",
            "Pets" to "cats and dogs",
            "Nature" to "mountains and landscapes",
            "Cars" to "cars and vehicles",
            "Documents" to "documents and screenshots"
        )
        suggestions.forEach { (label, prompt) ->
            val chip = createSearchPillView(label = label, selected = false) {
                promptInput.setText(prompt)
                promptInput.setSelection(prompt.length)
                if (nameInput.text.isNullOrBlank()) nameInput.setText(label)
            }
            suggestionRow.addView(chip)
        }

        cancelBtn.setOnClickListener { dialog.dismiss() }
        createBtn.setOnClickListener {
            val name = nameInput.text.toString().trim()
            val prompt = promptInput.text.toString().trim()
            if (name.isEmpty() || prompt.isEmpty()) {
                MetroBanner.show(this, "Album name and description are required")
                return@setOnClickListener
            }
            dialog.dismiss()
            createSmartAlbum(name, prompt)
        }

        dialog.show()
    }

    private fun createSmartAlbum(name: String, prompt: String) {
        if (repository == null) return
        lifecycleScope.launch {
            val resultUris = runSearchPipeline(
                query = prompt,
                mode = searchMode,
                candidateItems = currentSearchPhotoItems()
            ).take(CollectionAlbumStore.MAX_SMART_MEMBERS)

            val album = CollectionAlbum(
                id = CollectionAlbumStore.smartId(),
                name = name,
                prompt = prompt,
                searchMode = searchMode.name,
                memberUris = resultUris.map { it.toString() },
                coverUri = resultUris.firstOrNull()?.toString(),
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
                kind = AlbumKind.Smart
            )
            if (resultUris.isEmpty()) {
                MetroBanner.show(this@MainActivity, "No matches yet — you can refresh later")
            }
            saveCollectionAlbum(album, pin = true)
            maybeShowSmartAlbumNotice()
        }
    }

    /**
     * The free allowance, stated once, right after the first smart album exists. Deferred a beat so the
     * new album is on screen first, and only marked as shown if it really appeared: a notice nobody saw
     * must not spend the one time it was due.
     */
    private fun maybeShowSmartAlbumNotice() {
        val used = collectionAlbums.count { it.kind == AlbumKind.Smart }
        val due = FreeTier.smartAlbumNoticeDue(
            used = used,
            unlocked = Entitlements.isUnlocked(this),
            shownBefore = IndexPreferences.isSmartAlbumNoticeShown(this)
        )
        if (!due) return
        binding.root.postDelayed({
            if (isFinishing || isDestroyed ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                return@postDelayed
            }
            IndexPreferences.setSmartAlbumNoticeShown(this)
            ProUpsell.showSmartAlbumProgress(this, used)
        }, SmartAlbumNoticeDelayMs)
    }

    private suspend fun runSearchPipeline(
        query: String,
        mode: SearchMode,
        candidateItems: List<GalleryRepository.MediaItem>
    ): List<Uri> {
        val repo = repository ?: return emptyList()
        if (candidateItems.isEmpty()) return emptyList()

        val shouldSearchAi = mode != SearchMode.MetadataOnly
        val shouldSearchMetadata = mode != SearchMode.AiOnly

        val metadataHits = if (shouldSearchMetadata) {
            withContext(Dispatchers.Default) { repo.searchMetadata(query, candidateItems) }
        } else emptyList()

        // Encoders are deferred on paused/idle cold starts (loadEncodersInBackground); load them
        // on demand here, else repo.search() silently returns nothing and smart albums come up
        // empty despite an existing index.
        if (shouldSearchAi && textEncoder == null) {
            ensureEncodersLoaded().await()
        }

        val semanticResults = if (shouldSearchAi && textEncoder != null) {
            withContext(Dispatchers.Default) { repo.search(query) }
        } else emptyList()

        val merged = withContext(Dispatchers.Default) {
            buildMergedPhotoSearchResults(candidateItems, metadataHits, semanticResults)
        }
        return merged.map { it.item.uri }
    }

    private suspend fun refreshSmartAlbum(smart: CollectionAlbum): CollectionAlbum? {
        repository ?: return null
        val resultUris = runSearchPipeline(
            query = smart.prompt,
            mode = try { SearchMode.valueOf(smart.searchMode) } catch (_: Exception) { SearchMode.Hybrid },
            candidateItems = currentSearchPhotoItems()
        ).take(CollectionAlbumStore.MAX_SMART_MEMBERS)

        val updated = smart.copy(
            memberUris = resultUris.map { it.toString() },
            coverUri = resultUris.firstOrNull()?.toString(),
            updatedAt = System.currentTimeMillis()
        )
        collectionAlbums = collectionAlbumStore.upsert(updated)
        return updated
    }

    // ---------------------------------------------------------------------------------------------
    // Smart cleanup — opens a dedicated, interactive screen.
    // ---------------------------------------------------------------------------------------------

    /** Drawer "background" section re-sync: the compression row reads the batch store (phase and
     *  review count live there, not in worker progress), the other two just re-apply current
     *  state so changes made while the drawer was closed show up. */
    private fun refreshBackgroundTaskRows() {
        refreshCompressionTaskRow()
        updateIndexingRow()
        updateCleanupRow()
    }

    private fun refreshCompressionTaskRow() {
        lifecycleScope.launch {
            val batch = withContext(Dispatchers.IO) {
                runCatching { CompressionBatchStore(applicationContext).load() }.getOrNull()
            }
            if (isDestroyed || isFinishing) return@launch
            compressionBatchPhase = batch?.phase
            compressionReviewCount = batch?.items?.size ?: 0
            updateCompressionRow()
        }
    }

    private fun updateCompressionRow() {
        val row = binding.drawerTaskCompression
        val phase = compressionBatchPhase
        val active = phase == CompressionBatchStore.Phase.PREPARING ||
            phase == CompressionBatchStore.Phase.AWAITING_DECISION ||
            phase == CompressionBatchStore.Phase.COMMITTING
        if (!active) {
            row.visibility = View.GONE
            updateBackgroundHeaderVisibility()
            return
        }
        row.visibility = View.VISIBLE
        val bar = binding.drawerTaskCompressionProgress
        when (phase) {
            CompressionBatchStore.Phase.PREPARING -> {
                binding.drawerTaskCompressionStatus.text =
                    getString(R.string.drawer_task_compression_preparing)
                showTaskProgress(
                    bar,
                    compressionPrepareProgress.first,
                    compressionPrepareProgress.second,
                    compressionPrepareRunning
                )
            }
            CompressionBatchStore.Phase.AWAITING_DECISION -> {
                binding.drawerTaskCompressionStatus.text =
                    getString(R.string.drawer_task_compression_review, compressionReviewCount)
                bar.visibility = View.GONE
            }
            else -> {
                binding.drawerTaskCompressionStatus.text = getString(
                    R.string.drawer_task_compression_saving,
                    compressionCommitProgress.first,
                    compressionCommitProgress.second
                )
                showTaskProgress(
                    bar,
                    compressionCommitProgress.first,
                    compressionCommitProgress.second,
                    compressionCommitRunning
                )
            }
        }
        updateBackgroundHeaderVisibility()
    }

    private fun updateCleanupRow() {
        val row = binding.drawerTaskCleanup
        val bar = binding.drawerTaskCleanupProgress
        if (!cleanupRunning && !cleanupQueued) {
            row.visibility = View.GONE
            bar.visibility = View.GONE
            updateBackgroundHeaderVisibility()
            return
        }
        row.visibility = View.VISIBLE
        binding.drawerTaskCleanupStatus.text =
            if (cleanupProgress.second > 0) {
                getString(
                    R.string.drawer_task_cleanup_running,
                    cleanupProgress.first,
                    cleanupProgress.second
                )
            } else {
                getString(R.string.drawer_task_status_starting)
            }
        showTaskProgress(bar, cleanupProgress.first, cleanupProgress.second, cleanupRunning)
        updateBackgroundHeaderVisibility()
    }

    /** Determinate when live progress is known, indeterminate while merely queued/starting. */
    private fun showTaskProgress(bar: ProgressBar, current: Int, total: Int, running: Boolean) {
        if (running && total > 0) {
            bar.isIndeterminate = false
            bar.max = total
            bar.progress = current.coerceIn(0, total)
        } else {
            bar.isIndeterminate = true
        }
        bar.visibility = View.VISIBLE
    }

    /** The whole section (header included) exists only while background work is running —
     *  or paused, for indexing, since the row is the drawer's resume affordance. */
    private fun updateBackgroundHeaderVisibility() {
        val anyActive = binding.drawerTaskIndexing.visibility == View.VISIBLE ||
            binding.drawerTaskCleanup.visibility == View.VISIBLE ||
            binding.drawerTaskCompression.visibility == View.VISIBLE
        binding.drawerBackgroundHeader.visibility = if (anyActive) View.VISIBLE else View.GONE
    }

    private fun startSmartCleanup() {
        val repo = repository ?: run {
            MetroBanner.show(this, "Still loading — try again in a moment")
            return
        }
        val images = collectionItems.filter { it.mediaType == GalleryRepository.MediaType.Image }
        if (images.isEmpty()) {
            MetroBanner.show(this, "No photos to clean up yet")
            return
        }
        CleanupHandoff.items = images
        CleanupHandoff.indexedCount = repo.indexedCount
        cleanupLauncher.launch(Intent(this, SmartCleanupActivity::class.java))
    }

    private fun openMedia(item: GalleryRepository.MediaItem, sharedView: ImageView) {
        val items = currentViewerItems()
        val position = items.indexOfFirst { it.uri == item.uri }
        if (position < 0 || items.isEmpty()) {
            ViewerItemsHolder.store(listOf(item))
            val fallbackIntent = Intent(this, ViewerActivity::class.java).apply {
                putExtra(ViewerActivity.ExtraMarker, item.uri.toString())
                putExtra(ViewerActivity.ExtraPosition, 0)
            }
            viewerLauncher.launch(fallbackIntent)
            return
        }

        ViewerItemsHolder.store(items)
        // A center-cropped grid frame cannot transition cleanly into a fit-mode video surface;
        // Android briefly stretches that frame before playback. Photos retain the shared transition.
        val transitionName = if (item.mediaType == GalleryRepository.MediaType.Image &&
            sharedView.isAttachedToWindow && sharedView.width > 0 && sharedView.height > 0
        ) {
            // RecyclerView may rebind a thumbnail between taps. Restore the canonical name at
            // launch instead of trusting a recycled view's previous transition state.
            "media_${item.uri}".also { ViewCompat.setTransitionName(sharedView, it) }
        } else {
            null
        }
        // The source thumbnail is already on screen. Give the viewer a distinct Drawable copy so
        // its first frame is meaningful while Glide upgrades it to a full display-size image.
        transitionName?.let { ViewerTransitionPreview.store(it, sharedView.drawable) }
        val intent = Intent(this, ViewerActivity::class.java).apply {
            putExtra(ViewerActivity.ExtraMarker, item.uri.toString())
            putExtra(ViewerActivity.ExtraPosition, position)
            transitionName?.let { putExtra(ViewerActivity.ExtraTransitionName, it) }
            currentAlbum
                ?.takeIf { it.kind == AlbumKind.Device }
                ?.let { album ->
                    putExtra(ViewerActivity.ExtraAlbumId, album.id)
                    putExtra(ViewerActivity.ExtraAlbumName, album.name)
                }
        }

        if (transitionName != null) {
            val options = ActivityOptionsCompat.makeSceneTransitionAnimation(this, sharedView, transitionName)
            viewerLauncher.launch(intent, options)
        } else {
            viewerLauncher.launch(intent)
        }
    }

    /**
     * Full-screen preview of an already-selected still, opened by long-pressing its tile during a
     * selection. It is deliberately not the viewer: one image, no chrome, no paging, no actions —
     * pinch/double-tap to zoom, tap or back to leave. The shared-element hand-off mirrors
     * [openMedia] so the tile under the finger appears to expand into the preview.
     */
    private fun openSelectionPreview(item: GalleryRepository.MediaItem, sharedView: ImageView) {
        val transitionName = "media_${item.uri}".takeIf {
            sharedView.isAttachedToWindow && sharedView.width > 0 && sharedView.height > 0
        }
        transitionName?.let {
            ViewCompat.setTransitionName(sharedView, it)
            ViewerTransitionPreview.store(it, sharedView.drawable)
        }
        val intent = Intent(this, SelectionPreviewActivity::class.java).apply {
            putExtra(SelectionPreviewActivity.ExtraUri, item.uri.toString())
            transitionName?.let { putExtra(SelectionPreviewActivity.ExtraTransitionName, it) }
        }
        if (transitionName != null) {
            val options = ActivityOptionsCompat.makeSceneTransitionAnimation(this, sharedView, transitionName)
            selectionPreviewLauncher.launch(intent, options)
        } else {
            selectionPreviewLauncher.launch(intent)
        }
    }

    /**
     * The photos the viewer may page through — in exactly the order the grid is showing them.
     *
     * Each page keeps its own listing. Browse-style pages (sections, album detail, folder detail,
     * collection albums) render through [renderPagedTimeline], which sorts into [pagedItems] and
     * builds the cells from that same list; search keeps its filtered, sorted results in
     * [fullSearchResults]. Reading the raw section snapshots here — which are always newest-first —
     * is what made swiping disagree with the grid: pick "smallest to largest" and the photo after
     * the one you tapped was the newest one, not the one beside it.
     *
     * Search is checked first on purpose: [pagedItems] outlives the browse page that filled it, so
     * a search that trusted it would page through the last section's photos.
     */
    private fun currentViewerItems(): List<GalleryRepository.MediaItem> {
        if (currentMode == Mode.Search) return fullSearchResults.map { it.item }
        if (pagedContext != null && pagedItems.isNotEmpty()) return pagedItems
        // No listing owns the grid right now (or its first page is still being built): whatever is
        // rendered is, by definition, in the order the user can see.
        return adapter.cells.asSequence()
            .flatMap { cell ->
                when (cell) {
                    is GalleryCell.Photo -> sequenceOf(cell.item)
                    is GalleryCell.Collage -> cell.items.asSequence()
                    else -> emptySequence()
                }
            }
            .toList()
    }

    private fun renderSelectionState(count: Int) {
        val selecting = count > 0
        // The preview gesture is announced once the selection is really under way, not on the long
        // press that starts it: a tip about pressing a selected photo again lands before the user has
        // anything selected twice. It is shown on the first tile added after that — whatever adds it,
        // a tap or another long press — and only once per selection, so a run of taps does not chatter.
        val grewPastTheFirstTile = selecting && selectionActive && count > selectionCount &&
            !selectionPreviewHintShown
        selectionActive = selecting
        selectionCount = count
        if (!selecting) selectionPreviewHintShown = false
        // Selection swaps in the command bar and re-titles the header — both bars must be visible.
        showBars()
        // Metro pattern: the selection command bar takes over the bottom nav's slot.
        binding.selectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        binding.bottomPanel.visibility = if (selecting) View.GONE else View.VISIBLE
        binding.safeSelectionBtn.visibility =
            if (selecting && FeatureFlags.SAFE_ENABLED) View.VISIBLE else View.GONE

        if (selecting) {
            val label = resources.getQuantityString(R.plurals.selected_count, count, count)
            // Search mode hides the title row; revealing it would grow the overlay and shove the
            // grid down under the finger. There the count takes the query field's slot instead.
            val inSearchBar = currentMode == Mode.Search
            binding.screenTitle.visibility = if (inSearchBar) View.GONE else View.VISIBLE
            binding.screenTitle.text = label
            binding.selectionCaption.visibility = if (inSearchBar) View.VISIBLE else View.GONE
            binding.selectionCaption.text = label
            binding.searchInput.visibility = if (inSearchBar) View.GONE else View.VISIBLE
            // The search field stays where it is, on every page. It is the way out of a
            // selection as well as the way into a search, and taking it away with the
            // selection left the header with nothing in it.
            binding.searchBox.visibility = View.VISIBLE
            binding.searchTrailingBtn.visibility = View.GONE
            binding.menuBtn.setImageResource(R.drawable.ic_fluent_back_24_regular)
            binding.menuBtn.alpha = 1f
            binding.menuBtn.setOnClickListener { adapter.clearSelection() }
        } else {
            binding.selectionCaption.visibility = View.GONE
            binding.searchInput.visibility = View.VISIBLE
            binding.searchBox.visibility = View.VISIBLE
            binding.searchTrailingBtn.visibility = View.VISIBLE
            updateTopBarForMode(currentTopTitle())
        }

        if (grewPastTheFirstTile) {
            selectionPreviewHintShown = true
            // Lifted above the selection bar so the hint doesn't land on the command row.
            MetroBanner.show(
                this,
                getString(R.string.selection_preview_hint),
                durationMs = 4000,
                bottomMarginDp = 96
            )
        }
    }

    private fun currentTopTitle(): String? {
        return when (currentMode) {
            Mode.Search -> "search"
            Mode.AlbumDetail -> currentAlbum?.name
            Mode.FolderDetail -> currentFolder?.name
            Mode.CollectionAlbumDetail -> currentCollectionAlbum?.name
            Mode.Browse -> when (activeSection) {
                Section.Collection -> "collections"
                Section.Videos -> "videos"
                Section.Albums -> "albums"
                Section.Favorites -> "favorites"
                Section.Folders -> "folders"
            }
        }
    }

    private fun openSafe() {
        safeLauncher.launch(Intent(this, SafeActivity::class.java))
    }

    private fun moveSelectedToSafe() {
        val selected = adapter.selectedUris()
        if (selected.isEmpty()) return
        // Photos and videos can both be locked; other types (audio, documents) cannot.
        val media = selected.filter { uri ->
            val type = contentResolver.getType(uri)
            type == null || type.startsWith("image/") || type.startsWith("video/")
        }
        if (media.isEmpty()) {
            MetroBanner.show(this, "Only photos and videos can be moved to the Safe")
            return
        }
        adapter.clearSelection()
        // SafeActivity encrypts them, then returns the originals to delete via our consent flow.
        safeLauncher.launch(
            Intent(this, SafeActivity::class.java)
                .putParcelableArrayListExtra(SafeActivity.ExtraImportUris, ArrayList(media))
        )
    }

    private fun shareSelected() {
        val selected = adapter.selectedUris()
        if (selected.isEmpty()) return
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(selected))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share items"))
    }

    private fun confirmDeleteSelected() {
        val selected = adapter.selectedUris()
        if (selected.isEmpty()) return
        requestDelete(selected)
    }

    /** Confirms the delete and routes it through the platform MediaStore consent flow. */
    private fun requestDelete(uris: List<Uri>) {
        if (uris.isEmpty()) return
        // Every delete confirms first. Without all-files access the platform handles the actual
        // removal (system trash on API 30+, permanent consent on older releases).
        val toBin = DeleteCoordinator.usesBin(this)
        val noun = if (uris.size == 1) "this photo" else "${uris.size} photos"
        MetroDialog.confirm(
            context = this,
            title = if (toBin) "Move to Bin?" else "Delete permanently?",
            message = if (toBin) {
                "$noun will move to the Recycle Bin. You can restore them for 30 days."
            } else {
                "$noun will be deleted. You can restore them from the system trash for 30 days on Android 11+."
            },
            positive = "Proceed",
            danger = !toBin,
            iconRes = R.drawable.ic_fluent_delete_24_regular
        ) { performManagedDelete(uris) }
    }

    private fun hideDeletingUris(uris: Collection<Uri>) {
        val hidden = uris.toSet()
        if (hidden.isEmpty()) return

        hiddenDeletedUris.addAll(hidden)
        // A first-page build that captured the old lists must not land after this hide.
        renderJob?.cancel()

        imageItems = imageItems.filterNot { it.uri in hidden }
        collectionItems = collectionItems.filterNot { it.uri in hidden }
        videoItems = videoItems.filterNot { it.uri in hidden }
        allUris = allUris.filterNot { it in hidden }
        indexScopeUris = indexScopeUris.filterNot { it in hidden }

        // The display boundary moves back by the deleted photos that were already on screen;
        // a plain clamp would make the next paginateBrowse() skip items.
        val removedDisplayed = pagedItems.asSequence().take(pagedDisplayedCount).count { it.uri in hidden }
        pagedItems = pagedItems.filterNot { it.uri in hidden }
        pagedDisplayedCount = (pagedDisplayedCount - removedDisplayed).coerceAtLeast(0)

        fullSearchResults = fullSearchResults.filterNot { it.item.uri in hidden }
        searchResultsMaster = searchResultsMaster.filterNot { it.item.uri in hidden }
        searchSectionResults = searchSectionResults.mapNotNull { section ->
            val visible = section.results.filterNot { it.item.uri in hidden }
            when {
                section.albums.isNotEmpty() -> section
                visible.isEmpty() -> null
                else -> section.copy(count = visible.size, results = visible)
            }
        }

        // Folder nodes snapshot their own item lists — filter them too so detail re-renders and
        // back-navigation can't resurrect a deleted tile before the background reconciliation.
        folderTreeRoots = folderTreeRoots.map { it.withoutUris(hidden) }
        currentFolder = currentFolder?.withoutUris(hidden)

        adapter.removeMediaUris(hidden)
        updateSearchResultCountIfVisible()
        updateFastScrollVisibility()
    }

    private fun updateSearchResultCountIfVisible() {
        if (currentMode == Mode.Search && !searchLandingVisible) updateSearchResultCount()
    }

    /**
     * Deletes through the app's policy: Recycle Bin when it is on, direct or system consent when not.
     * [outcomeLabel] replaces the "n photos moved to Bin" wording when the caller is doing more than
     * deleting — a move into an album's folder reports the album, because "3 photos deleted" describes
     * half of what happened and reads like a loss.
     */
    private fun performManagedDelete(uris: List<Uri>, outcomeLabel: String? = null) {
        hideDeletingUris(uris)
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) { DeleteCoordinator.delete(this@MainActivity, uris) }
            when (outcome) {
                is DeleteCoordinator.Outcome.NeedsSystemDelete -> {
                    hiddenDeletedUris.removeAll(uris.toSet())
                    refreshVisibleItems()
                    deleteUris(uris)
                }
                is DeleteCoordinator.Outcome.Done -> {
                    val succeeded = outcome.succeededUris.toSet()
                    val failed = uris.filterNot { it in succeeded }.toSet()
                    hiddenDeletedUris.removeAll(failed)
                    // Failures need a full re-render so those tiles return; a clean sweep is
                    // already reflected in the grid, so only backing state is reconciled.
                    refreshVisibleItems(reRender = failed.isNotEmpty())
                    adapter.clearSelection()
                    val base = outcomeLabel ?: resources.getQuantityString(
                        if (outcome.toBin) R.plurals.photos_moved_to_bin else R.plurals.photos_deleted,
                        outcome.succeeded,
                        outcome.succeeded
                    )
                    val msg = buildString {
                        append(base)
                        if (outcome.failed > 0) append(" · ${outcome.failed} failed")
                    }
                    if (outcome.toBin && outcome.binnedIds.isNotEmpty()) {
                        val undoIds = outcome.binnedIds
                        MetroBanner.show(this@MainActivity, msg, actionLabel = "Undo", durationMs = 5000) {
                            lifecycleScope.launch {
                                val restored = withContext(Dispatchers.IO) {
                                    BinManager.restoreByIds(this@MainActivity, undoIds)
                                }
                                if (restored > 0) hiddenDeletedUris.removeAll(succeeded)
                                refreshVisibleItems()
                                MetroBanner.show(
                                    this@MainActivity,
                                    if (restored > 0) "$restored restored" else "Couldn't restore"
                                )
                            }
                        }
                    } else {
                        MetroBanner.show(this@MainActivity, msg)
                    }
                }
            }
        }
    }

    private fun refreshVisibleItems(
        afterCompletedIndexPass: Boolean = false,
        reRender: Boolean = true,
        onlyIfMediaChanged: Boolean = false
    ): Job? {
        val repo = repository ?: return null
        return lifecycleScope.launch(Dispatchers.IO) {
            libraryRefreshMutex.withLock {
                val snapshot = loadLibrarySnapshot(repo)
                if (onlyIfMediaChanged) {
                    val unchanged = withContext(Dispatchers.Main) {
                        snapshot.imageItems.filterNot { it.uri in hiddenDeletedUris } == imageItems &&
                            snapshot.videoItems.filterNot { it.uri in hiddenDeletedUris } == videoItems &&
                            snapshot.albums == albums
                    }
                    if (unchanged) return@withLock
                }
                // The worker owns its own repository instance, so this one still holds the embeddings
                // it had before the pass ran. Re-read the on-disk index or the count and search results
                // stay stuck at whatever was cached at load time.
                repo.loadCachedIndexForUris(snapshot.imageItems.map { it.uri })
                repo.loadCachedMetadataIndexForUris(snapshot.imageItems.map { it.uri })
                val refreshedTags = withContext(Dispatchers.IO) { dbRepository?.getAllTags().orEmpty() }
                val refreshedTagUriMap = withContext(Dispatchers.IO) {
                    refreshedTags.associate { tag ->
                        tag.id to dbRepository?.getMediaUrisForTag(tag.id).orEmpty().toSet()
                    }
                }
                val refreshedPeopleCollection = loadPeopleCollection()
                withContext(Dispatchers.Main) {
                    allTags = refreshedTags
                    tagUriMap = refreshedTagUriMap
                    applyLibrarySnapshot(snapshot)
                    peopleCollectionRefreshGeneration++
                    peopleCollection = refreshedPeopleCollection
                    // A finished pass had its chance at every in-scope photo; whatever is still missing
                    // can't be encoded, so stop counting it as outstanding work. The scan compares
                    // against the on-disk index, so keep it off the main thread.
                    if (afterCompletedIndexPass) {
                        permanentlyUnindexedUris = withContext(Dispatchers.IO) {
                            repo.unindexedUris(indexScopeUris).toSet()
                        }
                    }
                    currentAlbum = currentAlbum?.let { current -> albums.firstOrNull { it.id == current.id } }
                    if (!reRender) {
                        // The grid was already updated optimistically (delete flows). Re-rendering here
                        // would rebuild the timeline and yank the viewport back to the top, so only the
                        // backing state is swapped. Rebuild the listing when the hide left it in a
                        // shape the in-place path can't cover: emptied, or a page build that was
                        // cancelled mid-flight (paging state reset but old cells still on screen).
                        val mediaCellsVisible = adapter.cells.any {
                            it is GalleryCell.Photo || it is GalleryCell.Collage
                        }
                        if (currentMode != Mode.Search && pagedContext != null &&
                            (pagedItems.isEmpty() || !mediaCellsVisible)
                        ) {
                            renderCurrentState()
                        } else {
                            refreshPinnedStripInPlace()
                            if (currentMode == Mode.Search) updateSearchMetaText()
                        }
                    } else when {
                        currentMode == Mode.Search -> {
                            updateSearchMetaText()
                            // Same query, fresher data: keep the drilled-in section and the
                            // scroll position instead of restarting from the landing cards.
                            submitSearch(liveRefresh = true)
                        }
                        // Re-render of the listing already on screen: the user keeps their place.
                        else -> renderCurrentState(keepViewport = true)
                    }
                    maybeStartBackgroundIndexing()
                    primeMetadataIndexAsync()
                }
            }
        }
    }

    @Suppress("InstanceOfCheckForException")
    private fun deleteUris(uris: List<Uri>, afterApproval: Boolean = false, permanent: Boolean = false) {
        if (uris.isEmpty()) return
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && uris.size > 1 && !afterApproval) {
            MetroBanner.show(this, "Bulk delete requires Android 11 or newer")
            return
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !afterApproval) {
                pendingDeleteUris = uris
                pendingDeleteNeedsRetry = false
                pendingDeletePermanent = permanent
                // API 30+: the platform performs the delete itself. Bin moves stay recoverable;
                // a permanent delete (the Safe's move) skips the trash so no duplicate lingers.
                val request = if (permanent) {
                    MediaStore.createDeleteRequest(contentResolver, uris)
                } else {
                    MediaStore.createTrashRequest(contentResolver, uris, true)
                }
                deleteRequestLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                return
            }

            val deleted = uris.filter { contentResolver.delete(it, null, null) > 0 }
            if (deleted.isNotEmpty()) {
                onDeleteCompleted(deleted, failedCount = uris.size - deleted.size)
            } else {
                MetroBanner.show(this, "${uris.size} photos couldn't be deleted")
            }
        } catch (error: Throwable) {
            val isRecoverable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                error is RecoverableSecurityException && !afterApproval
            if (isRecoverable) {
                pendingDeleteUris = uris
                pendingDeleteNeedsRetry = true
                pendingDeletePermanent = permanent
                launchDeleteConsent(error.userAction.actionIntent.intentSender)
            } else {
                MetroBanner.show(this, "Delete failed: ${error.message}")
            }
        }
    }

    private fun launchDeleteConsent(intentSender: IntentSender) {
        deleteRequestLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
    }

    private fun onDeleteCompleted(uris: List<Uri>, failedCount: Int = 0) {
        hideDeletingUris(uris)
        adapter.clearSelection()
        refreshVisibleItems(reRender = false)
        val count = uris.size
        val label = if (count == 1) "1 photo deleted" else "$count photos deleted"
        MetroBanner.show(this, if (failedCount > 0) "$label · $failedCount failed" else label)
    }

    private fun enqueueBackgroundIndexing(
        showBanner: Boolean = true,
        replace: Boolean = false,
        initialDelaySeconds: Long = 0
    ) {
        IndexPreferences.setIndexPaused(this, false)
        IndexPreferences.setIndexStopped(this, false)
        IndexPreferences.setIndexConsentGiven(this, true)
        enqueueIndexWork(
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            initialDelaySeconds
        )
        updateIndexingRow()
        if (showBanner) {
            MetroBanner.show(this, "Indexing started")
        }
    }

    private fun observeIndexWorker() {
        WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(INDEX_WORK_NAME)
            .observe(this) { infos ->
                val work = IndexWorker.pickRelevantWorkInfo(infos) ?: return@observe
                indexRunning = work.state == WorkInfo.State.RUNNING || work.state == WorkInfo.State.ENQUEUED
                indexQueued = work.state == WorkInfo.State.ENQUEUED || work.state == WorkInfo.State.BLOCKED
                // Breathes on the same signal the drawer row reads, deliberately not on RUNNING alone: a
                // constrained pass — charging-only, the 22:00 night delay, a thermal or compression wait
                // that returns retry — sits in ENQUEUED, which is most of an overnight pass.
                binding.searchSparkle.setIndexing(indexRunning)
                when (work.state) {
                    // CANCELLED is the pause path; its progress is stale like a re-queued run's.
                    WorkInfo.State.ENQUEUED,
                    WorkInfo.State.BLOCKED,
                    WorkInfo.State.CANCELLED -> {
                        // Progress from the previous run is stale once work is re-queued.
                        indexProgressCurrent = 0
                        indexProgressTotal = 0
                        // pickRelevantWorkInfo only reports CANCELLED when no pass is live, so any
                        // status pill still up is an orphan. IndexController's pause/stop paths clear
                        // it already; this catches cancellations WorkManager initiates itself.
                        IndexWorker.cancelStatusNotification(this)
                    }
                    WorkInfo.State.RUNNING -> {
                        val current = work.progress.getInt(IndexWorker.ProgressCurrentKey, 0)
                        val total = work.progress.getInt(IndexWorker.ProgressTotalKey, 0)
                        indexProgressCurrent = current
                        indexProgressTotal = total
                        maybeRefreshLiveIndex(current)
                    }
                    WorkInfo.State.SUCCEEDED -> {
                        if (IndexPreferences.isIndexPaused(this)) {
                            updateIndexingRow()
                            refreshSearchEmptyStateIfVisible()
                            return@observe
                        }
                        refreshVisibleItems(afterCompletedIndexPass = true)
                        refreshSensitiveBlur()
                        MetroBanner.show(this, "Indexing complete — AI search is ready")
                    }
                    WorkInfo.State.FAILED -> {
                        MetroBanner.show(this, "Indexing failed")
                    }
                }
                updateIndexingRow()
                refreshSearchEmptyStateIfVisible()
            }
    }

    /** Live status for the drawer's "background" section: compression prepare/commit and the
     *  smart-cleanup scan. Indexing has its own observer — it also drives search-side UI. */
    private fun observeBackgroundWorkers() {
        val workManager = WorkManager.getInstance(this)
        workManager.getWorkInfosForUniqueWorkLiveData(CompressionWorker.PrepareWorkName)
            .observe(this) { infos ->
                val work = IndexWorker.pickRelevantWorkInfo(infos)
                compressionPrepareRunning =
                    work?.state == WorkInfo.State.RUNNING || work?.state == WorkInfo.State.ENQUEUED
                if (work?.state == WorkInfo.State.RUNNING) {
                    compressionPrepareProgress = work.progress.getInt(CompressionWorker.ProgressCurrentKey, 0) to
                        work.progress.getInt(CompressionWorker.ProgressTotalKey, 0)
                }
                refreshCompressionTaskRow()
            }
        workManager.getWorkInfosForUniqueWorkLiveData(CompressionWorker.CommitWorkName)
            .observe(this) { infos ->
                val work = IndexWorker.pickRelevantWorkInfo(infos)
                compressionCommitRunning =
                    work?.state == WorkInfo.State.RUNNING || work?.state == WorkInfo.State.ENQUEUED
                if (work?.state == WorkInfo.State.RUNNING) {
                    compressionCommitProgress = work.progress.getInt(CompressionWorker.ProgressCurrentKey, 0) to
                        work.progress.getInt(CompressionWorker.ProgressTotalKey, 0)
                }
                refreshCompressionTaskRow()
            }
        workManager.getWorkInfosForUniqueWorkLiveData(CleanupWorker.WorkName)
            .observe(this) { infos ->
                val work = IndexWorker.pickRelevantWorkInfo(infos)
                cleanupRunning = work?.state == WorkInfo.State.RUNNING
                cleanupQueued = work?.state == WorkInfo.State.ENQUEUED || work?.state == WorkInfo.State.BLOCKED
                if (work?.state == WorkInfo.State.RUNNING) {
                    cleanupProgress = work.progress.getInt(CleanupWorker.ProgressCurrentKey, 0) to
                        work.progress.getInt(CleanupWorker.ProgressTotalKey, 0)
                } else if (cleanupQueued) {
                    // Progress from the previous scan is stale once work is re-queued.
                    cleanupProgress = 0 to 0
                }
                updateCleanupRow()
            }
    }

    /** Keeps the virtual People collection in sync with the Room face index, without polling. */
    private fun observeFaceIndexWorker() {
        WorkManager.getInstance(this)
            .getWorkInfosByTagLiveData(FaceIndexWorker.WorkTag)
            .observe(this) { infos ->
                val work = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                    ?: infos.firstOrNull { it.state == WorkInfo.State.ENQUEUED }
                    ?: infos.firstOrNull()
                    ?: return@observe
                val indexedFaces = work.progress.getInt(FaceIndexWorker.StatsFacesKey, -1)
                if (work.state == WorkInfo.State.RUNNING &&
                    indexedFaces >= MinPeopleFaces && indexedFaces != lastFaceIndexPeopleRefresh
                ) {
                    lastFaceIndexPeopleRefresh = indexedFaces
                    refreshPeopleCollection()
                }
                if (work.state == WorkInfo.State.SUCCEEDED) {
                    refreshPeopleCollection()
                    // New clusters may exist for the search page's people row — force a reload.
                    searchEmptyDataLoaded = false
                    refreshSearchEmptyStateIfVisible()
                }
            }
    }

    private fun maybeRefreshLiveIndex(current: Int) {
        if (imageItems.isEmpty()) return
        // Progress ticks fire whether or not a search is on screen. Reloading both index files from
        // disk every INDEX_LIVE_REFRESH_STEP photos is dead work when nothing will re-score them,
        // so gate on the search before touching I/O.
        val query = binding.searchInput.text?.toString()?.trim().orEmpty()
        if (currentMode != Mode.Search || query.isEmpty()) return
        val isStep = current > 0 && (current % DesignTokens.INDEX_LIVE_REFRESH_STEP == 0 || current == 1)
        val shouldRefresh = isStep && current != lastProgressRefresh
        if (!shouldRefresh) return
        lastProgressRefresh = current

        val repo = repository ?: return
        // A user-driven search already snapshots the freshest index when its indexing pass runs;
        // cancelling it here would flash the grid. The next progress step re-scores instead.
        if (searchJob?.isActive == true) return
        lifecycleScope.launch(Dispatchers.IO) {
            repo.loadCachedIndexForUris(allUris)
            repo.loadCachedMetadataIndexForUris(allUris)
            withContext(Dispatchers.Main) {
                if (query.isNotBlank() && currentMode == Mode.Search) {
                    submitSearch(liveRefresh = true)
                }
            }
        }
    }

    /**
     * True when a background index pass should run now: consent given, work remaining, and neither
     * paused nor stopped. Used both to enqueue the worker and to decide whether to warm the
     * encoders eagerly at startup (only when indexing needs them). Runs on IO: it reads the whole
     * on-disk embedding index to find unindexed photos, which once blocked cold start for seconds.
     */
    private suspend fun shouldRunBackgroundIndexing(): Boolean = withContext(Dispatchers.IO) {
        val repo = repository ?: return@withContext false
        if (indexScopeUris.isEmpty()) return@withContext false
        if (!IndexPreferences.isIndexConsentGiven(applicationContext)) return@withContext false
        if (!hasUnindexedWork(repo)) return@withContext false
        if (IndexPreferences.isIndexPaused(applicationContext)) return@withContext false
        if (IndexPreferences.isIndexStopped(applicationContext)) return@withContext false
        true
    }

    /**
     * Compares URIs rather than counts. A count check can't tell "work remaining" apart from
     * "these photos can never be encoded" (corrupt file, unsupported codec), and the latter used to
     * leave indexedCount permanently below the target — so every refresh re-enqueued the worker,
     * which finished, refreshed, and re-enqueued again. The index read runs on IO.
     */
    private suspend fun hasUnindexedWork(repo: GalleryRepository): Boolean = withContext(Dispatchers.IO) {
        repo.unindexedUris(indexScopeUris).any { it !in permanentlyUnindexedUris }
    }

    private suspend fun maybeStartBackgroundIndexing() {
        val repo = repository ?: return
        if (indexScopeUris.isEmpty()) return
        if (!IndexPreferences.isIndexConsentGiven(applicationContext)) return  // wait for user approval
        if (!hasUnindexedWork(repo)) return
        if (IndexPreferences.isIndexPaused(applicationContext)) {
            updateIndexingRow()
            return
        }
        // Respect an explicit Stop — don't silently restart while browsing.
        if (IndexPreferences.isIndexStopped(applicationContext)) {
            updateIndexingRow()
            return
        }
        // Startup already waits for the initial UI/library load before calling this, so enqueue
        // immediately instead of adding an extra fixed delay that leaves indexing "queued".
        enqueueIndexWork(ExistingWorkPolicy.KEEP)
    }

    private fun primeMetadataIndexAsync() {
        val repo = repository ?: return
        val visibleUris = allUris
        if (visibleUris.isEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            repo.loadCachedMetadataIndexForUris(visibleUris)
            if (repo.metadataIndexedCount < visibleUris.size) {
                val allImages = repo.getImageItemsForAlbumIds(emptySet())
                repo.rebuildMetadataIndex(allImages)
                repo.loadCachedMetadataIndexForUris(visibleUris)
            }
        }
    }

    private fun updateTopBarForMode(title: String?) {
        if (currentMode == Mode.AlbumDetail) {
            binding.menuBtn.setImageResource(R.drawable.ic_fluent_back_24_regular)
            binding.menuBtn.alpha = 1f
            binding.menuBtn.setOnClickListener {
                currentAlbum = null
                switchSection(preAlbumDetailSection)
            }
        } else if (currentMode == Mode.FolderDetail) {
            binding.menuBtn.setImageResource(R.drawable.ic_fluent_back_24_regular)
            binding.menuBtn.alpha = 1f
            binding.menuBtn.setOnClickListener {
                currentFolder = null
                switchSection(preAlbumDetailSection)
            }
        } else if (currentMode == Mode.CollectionAlbumDetail) {
            binding.menuBtn.setImageResource(R.drawable.ic_fluent_back_24_regular)
            binding.menuBtn.alpha = 1f
            binding.menuBtn.setOnClickListener {
                currentCollectionAlbum = null
                switchSection(preAlbumDetailSection)
            }
        } else {
            binding.menuBtn.setImageResource(R.drawable.ic_fluent_navigation_24_regular)
            binding.menuBtn.alpha = 1f
            binding.menuBtn.setOnClickListener { binding.drawerLayout.openDrawer(GravityCompat.START) }
        }

        binding.screenTitle.visibility = if (title == null || currentMode == Mode.Search) View.GONE else View.VISIBLE
        binding.screenTitle.text = title.orEmpty()
        val showSearchChrome = adapter.selectionCount == 0
        // Search keeps the box while multi-selecting: its caption carries the count in the query
        // field's slot, which is what holds the overlay at a constant height.
        val captionInSearchBox = !showSearchChrome && currentMode == Mode.Search
        // The field is not part of the selection. It stays on every page, so a long-press
        // never takes the header's search away.
        binding.searchBox.visibility = View.VISIBLE
        binding.searchTrailingBtn.visibility = if (showSearchChrome) View.VISIBLE else View.GONE
        binding.selectionCaption.visibility = if (captionInSearchBox) View.VISIBLE else View.GONE
        binding.searchInput.visibility = if (captionInSearchBox) View.GONE else View.VISIBLE
        val isAlbumsSection = activeSection == Section.Albums &&
            currentMode == Mode.Browse &&
            adapter.selectionCount == 0
        binding.addAlbumBtn.visibility = if (isAlbumsSection) View.VISIBLE else View.GONE
        updateOverflowButton()
    }

    /**
     * The overflow button in the header, and what it opens. Where the user is decides that: the
     * folders list sorts itself, an album's own menu adds photos to it, a device folder's menu
     * fills it, and a long-press selection gets the actions that apply to what is selected.
     */
    private fun updateOverflowButton() {
        val selecting = adapter.selectionCount > 0
        // Inside a saved collection the "more" button is that album's own menu — the way in for adding
        // photos to the album being looked at, rather than going back out to the grid to long-press it.
        val albumDetailRecord = currentCollectionAlbum.takeIf {
            currentMode == Mode.CollectionAlbumDetail && !selecting
        }
        // A device folder gets one as well, so the folder on screen is not a dead end: its menu is
        // the way to add photos to it.
        val inDeviceFolder = currentMode == Mode.FolderDetail
        val inFoldersList = activeSection == Section.Folders && currentMode == Mode.Browse
        val visible = selecting || inDeviceFolder || inFoldersList
        binding.folderOptionsBtn.visibility =
            if (visible || albumDetailRecord != null) View.VISIBLE else View.GONE
        binding.folderOptionsBtn.contentDescription = getString(
            when {
                selecting -> R.string.selection_options
                albumDetailRecord != null -> R.string.album_options
                else -> R.string.folder_options
            }
        )
        binding.folderOptionsBtn.setOnClickListener { anchor ->
            when {
                selecting -> showSelectionMenu(anchor)
                albumDetailRecord != null -> showCollectionAlbumMenu(albumDetailRecord, anchor)
                inDeviceFolder -> showFolderDetailMenu(anchor)
                else -> showFolderOptions(anchor)
            }
        }
    }

    /**
     * The overflow for a long-press selection: the actions that apply to what is selected. The
     * command bar along the bottom already carries select all, share, safe and delete, so this is
     * the rest of them — and the one place a selection can be sent somewhere else.
     */
    private fun showSelectionMenu(anchor: View) {
        val selected = adapter.selectedUris()
        if (selected.isEmpty()) return
        // Every kind of media in the selection, not only the stills: the count, the size and the
        // delete all cover videos too.
        val items = selected.mapNotNull { uri -> collectionItems.firstOrNull { it.uri == uri } }
        val stills = items.filter { it.mediaType == GalleryRepository.MediaType.Image }
        val options = mutableListOf<MetroDropdownMenu.Item>()

        // A folder is somewhere photos can go. The destinations are the app's own folder
        // albums — the ones it created and can write into — and they hold stills, so a
        // selection of nothing but videos has nowhere to go.
        val destinations = collectionAlbums.filter { it.kind == AlbumKind.Folder }
        if (destinations.isNotEmpty() && stills.isNotEmpty()) {
            options += MetroDropdownMenu.Item(getString(R.string.move_to)) {
                showMoveToFolderPicker(destinations)
            }
        }
        // A cover is one photo, and there has to be an album to cover.
        val album = currentAlbum
        if (stills.size == 1 && album != null) {
            options += MetroDropdownMenu.Item(getString(R.string.set_as_album_cover)) {
                setAsAlbumCover(album, stills.first())
            }
        }
        // The editor takes one photo at a time, and only stills.
        val editable = stills.firstOrNull()
        if (editable != null) {
            options += MetroDropdownMenu.Item(getString(R.string.edit)) {
                openEditorFor(editable)
            }
        }
        options += MetroDropdownMenu.Item(getString(R.string.share)) { shareSelected() }
        options += MetroDropdownMenu.Item(getString(R.string.info)) { showSelectionInfo(items) }
        options += MetroDropdownMenu.Item(getString(R.string.delete), danger = true) {
            confirmDeleteSelected()
        }
        MetroDropdownMenu.show(anchor, options)
    }

    /**
     * Where a selection can be sent: the app's own folder albums. A device folder is the user's
     * own library organisation, and the app writes into the folders it made.
     */
    private fun showMoveToFolderPicker(destinations: List<CollectionAlbum>) {
        if (destinations.isEmpty()) {
            MetroDialog.message(
                this,
                title = getString(R.string.move_to),
                message = getString(R.string.no_other_folder),
                iconRes = R.drawable.ic_fluent_folder_24_regular
            )
            return
        }
        MetroDialog.singleChoice(
            context = this,
            title = getString(R.string.move_to_folder_title),
            options = destinations.map { it.name },
            checkedIndex = -1
        ) { index ->
            val target = destinations.getOrNull(index) ?: return@singleChoice
            moveSelectionInto(target)
        }
    }

    /**
     * Moves the selection into a folder album: the copies are written and verified while the
     * originals are still in the library, and only then do the originals go — through the
     * ordinary delete policy, so the move stays undoable in the Bin for its usual thirty days.
     */
    private fun moveSelectionInto(target: CollectionAlbum) {
        val picked = adapter.selectedUris()
        if (picked.isEmpty()) return
        val sources = imageItems.filter { it.uri in picked }
        if (sources.isEmpty()) {
            MetroBanner.show(this, getString(R.string.album_pick_none))
            return
        }
        adapter.clearSelection()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                AlbumFolderOps.copyInto(
                    context = this@MainActivity,
                    sources = sources,
                    relativePath = target.folderPath
                )
            }
            if (result.copied.isEmpty()) {
                MetroBanner.show(this@MainActivity, getString(R.string.album_copy_none))
                return@launch
            }
            val count = result.copied.size
            val message = if (result.failed.isEmpty()) {
                getString(R.string.moved_to_folder, count, target.name)
            } else {
                "${getString(R.string.moved_to_folder, count, target.name)} · " +
                    getString(R.string.album_copy_failed, result.failed.size)
            }
            // The copies are on screen before the originals leave, and only the originals whose
            // copy read back whole are handed to the delete.
            refreshVisibleItems()?.join()
            performManagedDelete(result.copiedSources, outcomeLabel = message)
        }
    }

    /** The overflow of a device folder: the things that apply to the folder itself. */
    private fun showFolderDetailMenu(anchor: View) {
        val folder = currentFolder ?: return
        val options = mutableListOf<MetroDropdownMenu.Item>()
        options += MetroDropdownMenu.Item(getString(R.string.album_add_photos)) {
            showAddPhotosToFolderDialog(
                targetPath = folder.path,
                alreadyIn = folderDetailItems(folder).mapTo(HashSet()) { it.uri },
                targetName = folder.name
            )
        }
        options += MetroDropdownMenu.Item(getString(R.string.info)) {
            MetroDialog.message(
                this,
                title = folder.name,
                message = getString(
                    R.string.selection_info_size,
                    formatStorageSize(folder.sizeBytes),
                    folder.name
                ),
                iconRes = R.drawable.ic_fluent_folder_24_regular
            )
        }
        MetroDropdownMenu.show(anchor, options)
    }

    /** A size in the units the rest of the app counts in. */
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
            "$bytes B"
        } else {
            val pattern = if (value >= 10.0) "%.0f %s" else "%.1f %s"
            String.format(java.util.Locale.getDefault(), pattern, value, units[unit])
        }
    }

    /** A cover is one photo, and the album it belongs to is the one on screen. */
    private fun setAsAlbumCover(album: GalleryRepository.Album, item: GalleryRepository.MediaItem) {
        if (item.mediaType == GalleryRepository.MediaType.Video) return
        albumCoverStore.setCover(album.id, item.uri)
        refreshVisibleItems()
        MetroBanner.show(this, getString(R.string.album_cover_set, album.name.ifBlank { "album" }))
    }

    /** The editor takes a single still. */
    private fun openEditorFor(item: GalleryRepository.MediaItem) {
        if (item.mediaType != GalleryRepository.MediaType.Image) return
        val intent = Intent(this, PhotoEditorActivity::class.java).apply {
            putExtra(PhotoEditorActivity.ExtraUri, item.uri)
        }
        startActivity(intent)
    }

    /** What the selection is: how many, how big, and where they are. */
    private fun showSelectionInfo(items: List<GalleryRepository.MediaItem>) {
        val bytes = items.sumOf { it.sizeBytes }
        val where = currentFolder?.name ?: currentAlbum?.name ?: currentCollectionAlbum?.name
        val place = where?.takeIf { it.isNotBlank() } ?: getString(R.string.your_library)
        MetroDialog.message(
            this,
            title = resources.getQuantityString(R.plurals.selected_count, items.size, items.size),
            message = getString(R.string.selection_info_size, formatStorageSize(bytes), place),
            iconRes = R.drawable.ic_fluent_info_24_regular
        )
    }

    private enum class FolderSort { Name, Newest, MostItems }

    /**
     * The paging context key of the current listing, which doubles as the sort-preference scope.
     * Null on screens that don't sort media (albums grid, folder tree).
     */
    private fun currentScopeKey(): String? = when (currentMode) {
        Mode.AlbumDetail -> currentAlbum?.let { "album:${it.id}" }
        Mode.FolderDetail -> currentFolder?.let { "folder:${it.path}" }
        Mode.CollectionAlbumDetail -> currentCollectionAlbum?.let(::collectionAlbumScopeKey)
        Mode.Search -> searchSortScope()
        Mode.Browse -> when (activeSection) {
            Section.Collection, Section.Videos, Section.Favorites -> "section:$activeSection"
            Section.Albums, Section.Folders -> null
        }
    }

    /**
     * Header-level sort chip click. Album tiles — on the Albums section and in the Albums search
     * section — use the album orders; every other listing uses the media orders.
     */
    private fun onHeaderSortClick(anchor: View) {
        val albumsListing = (currentMode == Mode.Browse && activeSection == Section.Albums) ||
            (currentMode == Mode.Search && selectedSearchSection == SearchSection.Albums)
        if (albumsListing) showAlbumSortMenu(anchor) else showSortMenu(anchor)
    }

    /**
     * Each search section keeps its own order, the way each browse section does. Smart is the only
     * one with a ranking of its own, so it alone offers Relevance — and opens on it.
     */
    private fun searchSortScope(): String? =
        selectedSearchSection?.let { "$SearchSortScopePrefix${it.name}" }

    private fun searchHasRelevance(): Boolean =
        currentMode == Mode.Search && selectedSearchSection == SearchSection.Smart

    private fun searchSortOptions(): List<SortOption> =
        if (searchHasRelevance()) SortOption.SEARCH_OPTIONS else SortOption.MEDIA_OPTIONS

    private fun searchSortOption(): SortOption = SortManager.optionFor(
        this,
        searchSortScope(),
        if (searchHasRelevance()) SortOption.Relevance else null
    )

    /**
     * Opens the sort dropdown for the active listing. The scope is read at click time rather than
     * captured: the adapter is built once in [onCreate], but the listing under it changes.
     */
    private fun showSortMenu(anchor: View) {
        val scopeKey = currentScopeKey() ?: return
        // Smart opens on the engine's ranking and offers it back; every other listing opens on
        // the global order.
        val searching = currentMode == Mode.Search
        val current = if (searching) searchSortOption() else SortManager.optionFor(this, scopeKey)
        val options = if (searching) searchSortOptions() else SortOption.MEDIA_OPTIONS
        SortMenu.show(anchor, current, options) { picked ->
            SortManager.setOption(this, scopeKey, picked)
            // A search section is its own result set — re-order it in place instead of re-rendering
            // the browse listing that happens to sit behind it.
            if (searching) applySortAndShow() else renderCurrentState()
        }
    }

    private fun updateDrawerState() {
        val inactive = Color.rgb(10, 10, 10)
        // Selected page wears a shade of the active accent, blended over the same dark base as
        // the idle rows so the block stays one surface while following the theme palette.
        val active = ColorUtils.blendARGB(inactive, DesignTokens.accent(this), 0.30f)
        binding.drawerCollection.setBackgroundColor(
            if (currentMode != Mode.Search && activeSection == Section.Collection) active else inactive
        )
        val albumsHighlighted = (currentMode != Mode.Search && activeSection == Section.Albums) ||
            currentMode == Mode.AlbumDetail || currentMode == Mode.CollectionAlbumDetail
        binding.drawerAlbums.setBackgroundColor(if (albumsHighlighted) active else inactive)
        binding.drawerSearch.setBackgroundColor(if (currentMode == Mode.Search) active else inactive)
        binding.drawerFolders.setBackgroundColor(
            if (currentMode != Mode.Search && activeSection == Section.Folders) active else inactive
        )
        // The promotional row is the drawer's only row that reports a fact rather than a place, so it
        // says what is still to be had: "unlock pro" with a lock, "pixa pro" with a check once owned.
        // The glyph is re-tinted here because replacing a compound drawable drops the XML's tint, and
        // an accent-adaptive row that turns white on one device is a bug report waiting to happen.
        val unlocked = Entitlements.isUnlocked(this)
        binding.drawerPro.setText(if (unlocked) R.string.drawer_pro_owned else R.string.drawer_pro)
        ContextCompat.getDrawable(
            this,
            if (unlocked) R.drawable.ic_fluent_checkmark_24_regular else R.drawable.ic_fluent_lock_closed_24_regular
        )?.let { glyph ->
            glyph.setTint(DesignTokens.accent(this))
            binding.drawerPro.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, glyph, null)
        }
        updateIndexingRow()
    }

    /**
     * The user's density choice, widened to the window they are actually looking at: a sideways phone
     * gets more tiles of the same size instead of the portrait tiles drawn larger. Album cards are
     * derived from the same preference so their row count grows with the window too.
     */
    private fun applyDensityPreferences() {
        val preferred = IndexPreferences.getGridColumnCount(this)
        adapter.gridColumnCount = Responsive.gridColumns(this, preferred)
        adapter.albumCardSpanBase = Responsive.albumCardSpan(preferred)
    }

    /** The span canvas the current layout mode paints into. */
    private fun spanCountForLayout(): Int =
        if (adapter.useCollageLayout) DesignTokens.COLLAGE_SPAN_COUNT else adapter.gridColumnCount

    /**
     * Re-lays the listing at the grid's new width. The viewport is anchored to the item it was
     * showing and restored afterwards: a rotation changes every row's height, so the same pixel
     * offset would otherwise land on an unrelated part of the list.
     */
    private fun onGridWidthChanged(widthPx: Int) {
        val firstMeasure = adapter.gridWidthPx == 0
        adapter.gridWidthPx = widthPx
        applyDensityPreferences()
        applyChromeForHeight()
        applySpanCountForLayout()
        // The first measure only records the width — nothing has been drawn against an older one,
        // and the listing the activity is already building will read this value.
        if (firstMeasure) return
        val anchor = currentGridAnchor()
        relayoutCurrentListing()
        if (anchor != null) scrollGridTo(anchor.first, anchor.second)
        updateFastScrollVisibility()
    }

    /** The topmost item the grid is showing, with its offset below the header — or null if unseen. */
    private fun currentGridAnchor(): Pair<Int, Int>? {
        val manager = binding.imageGrid.layoutManager as? GridLayoutManager ?: return null
        val position = manager.findFirstVisibleItemPosition()
        if (position < 0) return null
        val offset = (manager.findViewByPosition(position)?.top ?: 0) - binding.imageGrid.paddingTop
        return position to offset
    }

    /**
     * Rebuilds what is on screen at the new geometry, without restarting the listing: the paged
     * browse paths re-lay the slice already displayed (a fresh first page would discard everything
     * past it), a search re-sorts its own loaded results in place, and the card listings — whose
     * tiles size themselves at bind time — just rebind.
     */
    private fun relayoutCurrentListing() {
        val contextKey = pagedContext
        if (currentMode == Mode.Search) {
            applySortAndShow(
                preserveViewport = true,
                previouslyDisplayed = currentDisplayedSearchResultCount
            )
            return
        }
        val items = pagedItems
        if (contextKey != null && items.isNotEmpty()) {
            val to = pagedDisplayedCount.coerceIn(1, items.size)
            val (cells, _) = buildTimelinePage(items, 0, to, null, adapter.useCollageLayout, pagedDateOrdered)
            adapter.replaceCells(adapter.cells.take(pagedPrefixCount) + withSortAffordance(cells, pagedSortLabel))
            return
        }
        adapter.notifyItemRangeChanged(0, adapter.itemCount, "grid_change")
    }

    /**
     * A short window spends its height on content rather than on the gap below the last row: that
     * gap exists so the action bar never covers a thumbnail, and on a sideways phone it is a visible
     * slice of the viewport. The bars themselves already give way to scrolling.
     */
    private fun applyChromeForHeight() {
        val cramped = Responsive.cramped(this)
        val bottomPaddingPx = dp(if (cramped) GRID_BOTTOM_PADDING_CRAMPED_DP else GRID_BOTTOM_PADDING_DP)
        if (binding.imageGrid.paddingBottom != bottomPaddingPx) {
            binding.imageGrid.setPadding(
                binding.imageGrid.paddingLeft,
                binding.imageGrid.paddingTop,
                binding.imageGrid.paddingRight,
                bottomPaddingPx
            )
        }
        // The bar's own height is the other half of the budget: on a 360dp-tall screen every dp it
        // spends on itself is a dp of photo it does not have. This sizes the row, not the panel: the
        // panel stays wrap_content so the navigation-bar inset is padding below the row rather than
        // height taken out of it.
        val barHeightPx = dp(if (cramped) BOTTOM_BAR_HEIGHT_CRAMPED_DP else BOTTOM_BAR_HEIGHT_DP)
        val bar = binding.bottomTabs
        if (bar.layoutParams.height != barHeightPx) {
            bar.layoutParams = bar.layoutParams.apply { height = barHeightPx }
            bar.requestLayout()
        }
    }

    /** Pinch step in grid mode: fewer columns on zoom-in (bigger), more on zoom-out (smaller). */
    private fun adjustGridColumns(zoomIn: Boolean, layoutManager: GridLayoutManager) {
        val preferred = IndexPreferences.getGridColumnCount(this)
        val next = (if (zoomIn) preferred - 1 else preferred + 1)
            .coerceIn(DesignTokens.GRID_MIN_COLUMNS, DesignTokens.GRID_MAX_COLUMNS)
        if (next == preferred) return
        IndexPreferences.setGridColumnCount(this, next)
        applyDensityPreferences()
        layoutManager.spanCount = spanCountForLayout()
        layoutManager.spanSizeLookup.invalidateSpanIndexCache()
        adapter.notifyItemRangeChanged(0, adapter.itemCount, "grid_change")
    }

    /**
     * Pinch step in collage mode: a lower scale level on zoom-in (bigger thumbnails), higher on
     * zoom-out (smaller). Collage spans/heights are precomputed per cell, so this rebuilds the
     * current view's cells (in-memory, no library reload) via [rerenderForDisplayChange].
     */
    private fun adjustCollageScale(zoomIn: Boolean) {
        val current = collageScaleLevel
        val next = (if (zoomIn) current - 1 else current + 1)
            .coerceIn(DesignTokens.COLLAGE_SCALE_MIN, DesignTokens.COLLAGE_SCALE_MAX)
        if (next == current) return
        collageScaleLevel = next
        IndexPreferences.setCollageScale(this, next)
        rerenderForDisplayChange()
    }

    /**
     * Makes the current view reflect a display change (collage scale, layout mode, density) without
     * reloading the library: [relayoutCurrentListing] re-lays what is already on screen, and the
     * viewport is put back where the user had it.
     */
    private fun rerenderForDisplayChange() {
        val anchor = currentGridAnchor()
        applySpanCountForLayout()
        relayoutCurrentListing()
        if (anchor != null) scrollGridTo(anchor.first, anchor.second)
    }

    /** Points the layout manager's canvas at whatever the current mode paints into. */
    private fun applySpanCountForLayout() {
        val layoutManager = binding.imageGrid.layoutManager as? GridLayoutManager ?: return
        val spanCount = spanCountForLayout()
        if (layoutManager.spanCount != spanCount) layoutManager.spanCount = spanCount
    }

    private fun applyDisplaySettings() {
        adapter.useCollageLayout = IndexPreferences.isCollageLayout(this)
        applyDensityPreferences()
        adapter.showAlbumFolderSize = IndexPreferences.isShowAlbumFolderSize(this)
        collageScaleLevel = IndexPreferences.getCollageScale(this)
        val layoutManager = binding.imageGrid.layoutManager as GridLayoutManager
        layoutManager.spanCount = spanCountForLayout()
        layoutManager.spanSizeLookup.invalidateSpanIndexCache()
        // Rebuild the current view's cells synchronously so display-only toggles (e.g. the albums
        // folder-size subtitle, which only changes on rebind) take effect immediately instead of
        // waiting on the async library reload below. Mirrors adjustCollageScale().
        rerenderForDisplayChange()
        updateDrawerState()
        // If the "only while charging" preference changed while indexing is active, re-apply it.
        if (indexRunning && IndexPreferences.isChargingOnlyIndexing(this) != chargingPrefSnapshot) {
            enqueueBackgroundIndexing(showBanner = false, replace = true)
        }
        refreshSensitiveBlur()
        refreshVisibleItems()
    }

    /**
     * Beta: classifies indexed photos as sensitive/NSFW with the on-device encoders and tells
     * the adapter which uris to blur. Runs off the main thread; reuses stored embeddings so it's
     * just dot products. Called on settings return and after the index loads.
     */
    private fun refreshSensitiveBlur() {
        // Feature temporarily disabled — never classify or blur.
        val enabled = NsfwClassifier.FEATURE_ENABLED && IndexPreferences.isBlurSensitive(this)
        if (!enabled) {
            nsfwComputeJob?.cancel()
            adapter.setSensitiveState(false, emptySet())
            return
        }
        val repo = repository ?: return
        val text = textEncoder ?: return
        val classifier = nsfwClassifier ?: NsfwClassifier(text).also { nsfwClassifier = it }
        nsfwComputeJob?.cancel()
        nsfwComputeJob = lifecycleScope.launch {
            val flagged = withContext(Dispatchers.Default) {
                val embeddings = repo.allEmbeddings()
                if (embeddings.isEmpty() || !classifier.isReady()) return@withContext emptySet<String>()
                embeddings.asSequence()
                    .filter { classifier.isSensitive(it.value) }
                    .map { it.key }
                    .toSet()
            }
            adapter.setSensitiveState(true, flagged)
        }
    }

    private fun updateBottomPanelState() {
        updateBottomTab(
            tab = binding.bottomCollections,
            icon = binding.bottomCollectionsIcon,
            active = currentMode != Mode.Search && activeSection == Section.Collection
        )
        updateBottomTab(
            tab = binding.bottomAlbums,
            icon = binding.bottomAlbumsIcon,
            active = (currentMode != Mode.Search && activeSection == Section.Albums) ||
                currentMode == Mode.AlbumDetail ||
                currentMode == Mode.CollectionAlbumDetail
        )
        updateBottomTab(
            tab = binding.bottomFavorites,
            icon = binding.bottomFavoritesIcon,
            active = currentMode != Mode.Search && activeSection == Section.Favorites
        )
        updateBottomTab(
            tab = binding.bottomVideos,
            icon = binding.bottomVideosIcon,
            active = currentMode != Mode.Search && activeSection == Section.Videos
        )
        updateBottomTab(
            tab = binding.bottomFolders,
            icon = binding.bottomFoldersIcon,
            active = currentMode != Mode.Search && activeSection == Section.Folders
        )
        updateBottomTab(
            tab = binding.bottomSafe,
            icon = binding.bottomSafeIcon,
            active = false
        )
    }

    private fun showAlbumSortMenu(anchor: View) {
        val current = SortManager.optionFor(this, AlbumsSortScope)
        SortMenu.show(anchor, current, SortOption.ALBUM_OPTIONS) { picked ->
            SortManager.setOption(this, AlbumsSortScope, picked)
            // The same order drives the Albums search section, so re-open it in place there.
            if (currentMode == Mode.Search) openSearchSection(SearchSection.Albums) else renderAlbums()
        }
    }

    private fun applyBottomBarConfig() {
        val tabs = mapOf(
            BottomBarDestination.Collection to binding.bottomCollections,
            BottomBarDestination.Videos to binding.bottomVideos,
            BottomBarDestination.Albums to binding.bottomAlbums,
            BottomBarDestination.Favorites to binding.bottomFavorites,
            BottomBarDestination.Folders to binding.bottomFolders,
            BottomBarDestination.Safe to binding.bottomSafe
        )
        // Safe is flagged off in this release (no all-files access to back the vault). A user who
        // previously enabled the Safe tab must not see it until the SAF-backed rebuild ships.
        val visibleDestinations = BottomBarConfig.enabledOrder(this)
            .filter { it != BottomBarDestination.Safe || FeatureFlags.SAFE_ENABLED }
        // The panel is a shell whose bottom padding absorbs the navigation-bar inset, so the tabs
        // themselves are added to the fixed-height row inside it.
        binding.bottomTabs.removeAllViews()
        visibleDestinations.forEach { destination ->
            tabs.getValue(destination).let { tab ->
                tab.visibility = View.VISIBLE
                binding.bottomTabs.addView(tab)
            }
        }
        tabs.filterKeys { it !in visibleDestinations }.values.forEach {
            it.visibility = View.GONE
        }
        updateBottomPanelState()
    }

    private fun updateBottomTab(tab: View, icon: ImageView, active: Boolean) {
        tab.alpha = if (active) 1f else 0.72f
        icon.imageTintList = ColorStateList.valueOf(
            if (active) DesignTokens.accent(this) else ContextCompat.getColor(this, R.color.metroTextTertiary)
        )
        icon.scaleX = if (active) 1f else 0.92f
        icon.scaleY = if (active) 1f else 0.92f
    }

    private fun showBottomPanel() {
        binding.bottomPanel.translationY = 0f
    }

    private fun showFatalError(error: Throwable) {
        dismissLoadingOverlay()
        Log.e(TAG, "Fatal error.", error)
        // Production copy: one-line diagnosis, no raw stack trace (full trace stays in Logcat).
        MetroDialog.message(
            this,
            title = "Something went wrong",
            message = "${error.javaClass.simpleName}: ${error.message ?: "Unknown error"}\n\n" +
                "Try restarting the app. If this keeps happening, report it to the developer.",
            positive = "Close",
            scrollableMessage = true
        )
    }

    override fun onResume() {
        super.onResume()
        handlePendingImageSearch()
        mediaRefreshScheduler.onResume()
        startSearchHintCycle()
        // Names/relationships saved on the People or person-detail screens feed the search row.
        searchEmptyDataLoaded = false
        // The viewer may have applied tag edits while this screen was paused.
        tagCacheStale = true
        // The Indexing screen may have changed the folder scope while this one was paused; the
        // indexing gates read this list, and no library reload is pending to refresh it.
        refreshIndexScopeUris()
        refreshSearchEmptyStateIfVisible()
        refreshBackgroundTaskRows()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    /**
     * A Pro image search started in the viewer arrives here as an intent extra, from the main
     * grid, People or the external open screen alike. Consume the extra so a later resume does
     * not repeat the search.
     */
    private fun handlePendingImageSearch() {
        val incoming = intent ?: return
        val similarUri = incoming.getStringExtra(ViewerActivity.ExtraFindSimilarUri) ?: return
        val crop = incoming.getFloatArrayExtra(ViewerActivity.ExtraFindSimilarCrop)
        incoming.removeExtra(ViewerActivity.ExtraFindSimilarUri)
        incoming.removeExtra(ViewerActivity.ExtraFindSimilarCrop)
        if (FreeTier.visualSearchLocked(Entitlements.isUnlocked(this))) {
            ProUpsell.showImageSearch(this)
        } else {
            searchSimilarImage(Uri.parse(similarUri), crop)
        }
    }

    override fun onPause() {
        mediaRefreshScheduler.onPause()
        super.onPause()
        stopSearchHintCycle()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // Feeds the Quiet index profile: background indexing paces itself while someone is actually
        // using the phone rather than stopping and paying full reconciliation again.
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) IndexHardwareMonitor.noteUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        if (mediaObserverRegistered) {
            contentResolver.unregisterContentObserver(mediaObserver)
            mediaObserverRegistered = false
        }
        super.onDestroy()
        stopSearchHintCycle()
        searchDebounceJob?.cancel()
        searchJob?.cancel()
        renderJob?.cancel()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SECTION, activeSection.name)
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val STATE_SECTION = "state_section"
        private const val AlbumsSortScope = "section:Albums"
        // Prefix of every search section's own sort scope, e.g. "search:Smart".
        private const val SearchSortScopePrefix = "search:"
        private const val INDEX_WORK_NAME = "gallery_background_index"
        private const val PeopleAlbumId = "virtual:people"
        private const val MinPeopleFaces = 5
        // Safety cap: never hold the launch splash longer than this even if content stalls.
        private const val SPLASH_MAX_HOLD_MS = 2500L
        private const val SmartAlbumNoticeDelayMs = 450L
        // Gives RecyclerView one uncontentious frame before the complete MediaStore scan begins.
        private const val FIRST_FRAME_HEAD_START_DELAY_MS = 180L
        private const val FACE_MAINTENANCE_START_DELAY_MS = 2_500L
        private const val ENCODER_WARMUP_DELAY_MS = 1200L
        // Show the fast-scroll bar once content exceeds ~1.5 viewports.
        private const val FAST_SCROLL_MIN_RATIO = 1.5f
        // The gap under the last row (so the bar never covers a thumbnail) and the bar's own height,
        // at full and at trimmed. A sideways phone has ~360dp of height, and chrome it spends on
        // itself is photo it does not show.
        private const val GRID_BOTTOM_PADDING_DP = 84
        private const val GRID_BOTTOM_PADDING_CRAMPED_DP = 68
        private const val BOTTOM_BAR_HEIGHT_DP = 64
        private const val BOTTOM_BAR_HEIGHT_CRAMPED_DP = 56
        private const val SEARCH_PAGE_SIZE = 30
        private const val SEARCH_DISPLAY_CAP = 1500
        private const val SIMILAR_IMAGE_FLOOR = 0.55f
        // Incremental browse-grid paging: first page renders fast, more append on scroll.
        // Sizes are in source items (not cells); rows/headers are derived per page.
        private const val PAGE_PREFETCH_CELLS = 12
        // Two-stage startup: the first frame paints from a LIMIT-sized newest slice plus a
        // bucket-filtered pinned-albums query (so the strip is complete on paint), while the
        // full enumeration runs underneath (see initializeCore / reconcileAfterFullSnapshot).
        private const val PREVIEW_IMAGE_LIMIT = 300
        private const val PREVIEW_VIDEO_LIMIT = 150
        // "Alive" search-bar hint rotation.
        private const val SEARCH_HINT_INTERVAL_MS = 4200L
        private const val SEARCH_HINT_FADE_MS = 220L
        // Search empty state: past queries shown / person clusters in the face row.
        private const val MaxRecentSearchesShown = 10
        private const val MaxPersonPreviews = 10
        // Photo-grid search sections that carry the album-pill filter (All + albums with hits).
        // Albums shows album tiles instead; People is a single identity-scoped set.
        private val SearchAlbumChipSections = setOf(
            SearchSection.Smart, SearchSection.Metadata, SearchSection.Tags, SearchSection.Locations
        )

        /** Per-process dismissal of the search-screen indexing banner; resets on app start. */
        @Volatile
        private var indexBannerDismissed = false

        /** Semantic-search discovery chips: a stable per-session subset of a curated pool. */
        private val searchSessionSuggestions: List<String> by lazy {
            listOf(
                "beach", "birthday cake", "documents", "sunset", "pets", "receipts",
                "handwritten note", "mountain hike", "concert", "wedding", "food on a plate",
                "snow", "city at night", "kids playing"
            ).shuffled().take(8)
        }
    }

    private enum class SearchMode {
        Hybrid,
        AiOnly,
        MetadataOnly
    }
}
