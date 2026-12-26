package mihon.feature.recommendation

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.data.recommendation.RecommendationPreferences
import mihon.domain.recommendation.interactor.BrowseRecommendations
import mihon.domain.recommendation.interactor.GetCommunityReviews
import mihon.domain.recommendation.interactor.GetPersonalizedRecommendations
import mihon.domain.recommendation.interactor.MarkRecommendationRead
import mihon.domain.recommendation.interactor.ObserveConnectedRecommendationAccounts
import mihon.domain.recommendation.interactor.ObserveReadRecommendations
import mihon.domain.recommendation.interactor.UnmarkRecommendationRead
import mihon.domain.recommendation.model.ConnectedAccounts
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.LocalReadEntry
import mihon.domain.recommendation.model.MediaReview
import mihon.domain.recommendation.model.RecommendationFeedMode
import mihon.domain.recommendation.model.RecommendationSort
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.UserListStatus
import tachiyomi.core.common.util.system.logcat

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class RecommendationsViewModel(
    private val observeConnectedAccounts: ObserveConnectedRecommendationAccounts,
    private val browseRecommendations: BrowseRecommendations,
    private val getPersonalizedRecommendations: GetPersonalizedRecommendations,
    private val getCommunityReviews: GetCommunityReviews,
    private val markRecommendationRead: MarkRecommendationRead,
    private val unmarkRecommendationRead: UnmarkRecommendationRead,
    private val observeReadRecommendations: ObserveReadRecommendations,
    private val recommendationPreferences: RecommendationPreferences,
) : ViewModel() {

    private val _state = MutableStateFlow(
        State(showAlreadyRead = recommendationPreferences.showAlreadyRead.get()),
    )
    val state: StateFlow<State> = _state.asStateFlow()

    private val _feedbackEvents = Channel<ReadFeedbackEvent>(Channel.BUFFERED)
    val feedbackEvents: Flow<ReadFeedbackEvent> = _feedbackEvents.receiveAsFlow()

    private var activeLoadJob: Job? = null
    private var searchDebounceJob: Job? = null
    private var readEntries: List<LocalReadEntry> = emptyList()

    private val personalizedByKey = mutableMapOf<String, List<RecommendedMedia>>()
    private val browseByKey = mutableMapOf<String, CachedMediaList>()
    private val reviewsByOrigin = mutableMapOf<ContentOrigin, CachedReviewList>()

    private data class CachedMediaList(
        val items: List<RecommendedMedia>,
        val currentPage: Int,
        val hasNextPage: Boolean,
    )

    private data class CachedReviewList(
        val items: List<MediaReview>,
        val currentPage: Int,
        val hasNextPage: Boolean,
    )

    init {
        viewModelScope.launch {
            observeReadRecommendations.subscribe().collect { entries ->
                readEntries = entries
                reapplyVisibleMediaFilter()
            }
        }

        viewModelScope.launch {
            recommendationPreferences.showAlreadyRead.changes()
                .distinctUntilChanged()
                .collect { showRead ->
                    val changed = _state.value.showAlreadyRead != showRead
                    _state.update { it.copy(showAlreadyRead = showRead) }
                    if (changed) {
                        reapplyVisibleMediaFilter()
                        if (_state.value.feedMode == RecommendationFeedMode.FOR_YOU &&
                            _state.value.searchQuery.isNullOrBlank()
                        ) {
                            loadCurrentFeed(forceRefresh = false)
                        }
                    }
                }
        }

        viewModelScope.launch {
            var initialized = false
            observeConnectedAccounts.subscribe()
                .distinctUntilChanged()
                .collect { accounts ->
                    val previous = _state.value.accounts
                    _state.update { it.copy(accounts = accounts) }
                    if (!initialized) {
                        initialized = true
                        loadCurrentFeed(forceRefresh = false)
                    } else if (previous != accounts) {
                        personalizedByKey.clear()
                        if (_state.value.feedMode == RecommendationFeedMode.FOR_YOU) {
                            loadCurrentFeed(forceRefresh = true)
                        }
                    }
                }
        }
    }

    fun toggleShowAlreadyRead() {
        val next = !_state.value.showAlreadyRead
        recommendationPreferences.showAlreadyRead.set(next)
    }

    fun markMediaRead(
        media: RecommendedMedia,
        status: UserListStatus,
        starRating: Double?,
    ) {
        _state.update { it.copy(dialog = null) }
        val accounts = _state.value.accounts
        viewModelScope.launch {
            try {
                val result = markRecommendationRead.await(
                    media = media,
                    status = status,
                    starRating = starRating,
                )
                personalizedByKey.clear()
                _feedbackEvents.trySend(result.toFeedbackEvent(accounts, hasMalId = media.malId != null))
                if (_state.value.feedMode == RecommendationFeedMode.FOR_YOU &&
                    _state.value.searchQuery.isNullOrBlank()
                ) {
                    loadCurrentFeed(forceRefresh = false)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "Recommendations: Failed to mark media read" }
                _feedbackEvents.trySend(ReadFeedbackEvent.SAVED_PARTIAL_ERROR)
            }
        }
    }

    fun unmarkMediaRead(media: RecommendedMedia) {
        _state.update { it.copy(dialog = null) }
        viewModelScope.launch {
            try {
                unmarkRecommendationRead.await(media.anilistId)
                personalizedByKey.clear()
                _feedbackEvents.trySend(ReadFeedbackEvent.UNMARKED)
                if (_state.value.feedMode == RecommendationFeedMode.FOR_YOU &&
                    _state.value.searchQuery.isNullOrBlank()
                ) {
                    loadCurrentFeed(forceRefresh = false)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "Recommendations: Failed to unmark media read" }
            }
        }
    }

    fun selectOrigin(origin: ContentOrigin) {
        if (_state.value.origin == origin) return
        _state.update {
            it.copy(
                origin = origin,
                currentPage = 1,
                hasNextPage = false,
            )
        }
        loadCurrentFeed(forceRefresh = false)
    }

    fun selectFeedMode(mode: RecommendationFeedMode) {
        if (_state.value.feedMode == mode) return
        val nextSort = when (mode) {
            RecommendationFeedMode.FOR_YOU -> RecommendationSort.BEST_MATCH
            RecommendationFeedMode.BROWSE -> if (_state.value.sort == RecommendationSort.BEST_MATCH) {
                RecommendationSort.TOP_RATED
            } else {
                _state.value.sort
            }
            RecommendationFeedMode.REVIEWS -> _state.value.sort
        }
        _state.update {
            it.copy(
                feedMode = mode,
                sort = nextSort,
                currentPage = 1,
                hasNextPage = false,
            )
        }
        loadCurrentFeed(forceRefresh = false)
    }

    fun selectSort(sort: RecommendationSort) {
        _state.update {
            it.copy(
                sort = sort,
                dialog = null,
                currentPage = 1,
            )
        }
        val current = _state.value
        if (current.feedMode == RecommendationFeedMode.FOR_YOU && current.searchQuery.isNullOrBlank()) {
            val base = personalizedByKey[personalizedKey(current.origin, current.showAlreadyRead)]
                ?: current.rawPersonalizedItems
            _state.update {
                it.copy(
                    mediaItems = transformVisibleMedia(
                        items = applyGenreAndSort(base, current.selectedGenre, sort),
                        showAlreadyRead = current.showAlreadyRead,
                        isSearching = false,
                    ),
                    isLoading = false,
                    isRefreshing = false,
                )
            }
            return
        }

        // Re-sort currently visible items immediately (0ms), then fetch exact server-ordered page in background.
        if (current.rawMediaItems.isNotEmpty()) {
            val isSearching = !current.searchQuery.isNullOrBlank()
            _state.update {
                it.copy(
                    mediaItems = transformVisibleMedia(
                        items = applyGenreAndSort(current.rawMediaItems, current.selectedGenre, sort),
                        showAlreadyRead = current.showAlreadyRead,
                        isSearching = isSearching,
                    ),
                )
            }
        }
        loadCurrentFeed(forceRefresh = false)
    }

    fun selectGenre(genre: String?) {
        val nextGenre = if (_state.value.selectedGenre == genre) null else genre
        val nextMode = if (nextGenre != null && _state.value.feedMode == RecommendationFeedMode.REVIEWS) {
            RecommendationFeedMode.BROWSE
        } else {
            _state.value.feedMode
        }
        _state.update {
            it.copy(
                selectedGenre = nextGenre,
                feedMode = nextMode,
                currentPage = 1,
            )
        }

        val current = _state.value
        val isSearching = !current.searchQuery.isNullOrBlank()
        // Instant 0ms local filtering when in For You mode with cached personalized items.
        if (nextMode == RecommendationFeedMode.FOR_YOU && !isSearching) {
            val base = personalizedByKey[personalizedKey(current.origin, current.showAlreadyRead)]
            if (base != null) {
                _state.update {
                    it.copy(
                        mediaItems = transformVisibleMedia(
                            items = applyGenreAndSort(base, nextGenre, current.sort),
                            showAlreadyRead = current.showAlreadyRead,
                            isSearching = false,
                        ),
                        isLoading = false,
                        isRefreshing = false,
                    )
                }
                return
            }
        }

        // Show instant client-side subset from base catalog while fetching full genre page in background.
        val baseBrowseKey = browseKey(current.origin, current.sort, current.searchQuery, null)
        val cachedBase = browseByKey[baseBrowseKey]
        if (cachedBase != null) {
            val instantFiltered = transformVisibleMedia(
                items = applyGenreAndSort(cachedBase.items, nextGenre, current.sort),
                showAlreadyRead = current.showAlreadyRead,
                isSearching = isSearching,
            )
            if (instantFiltered.isNotEmpty()) {
                _state.update {
                    it.copy(
                        rawMediaItems = applyGenreAndSort(cachedBase.items, nextGenre, current.sort),
                        mediaItems = instantFiltered,
                        isLoading = false,
                    )
                }
            }
        }

        loadCurrentFeed(forceRefresh = false)
    }

    fun updateSearchQuery(query: String?) {
        _state.update { it.copy(searchQuery = query) }
        searchDebounceJob?.cancel()
        searchDebounceJob = viewModelScope.launch {
            if (!query.isNullOrBlank()) {
                delay(300L)
            }
            _state.update { it.copy(currentPage = 1, hasNextPage = false) }
            loadCurrentFeed(forceRefresh = false)
        }
    }

    fun submitSearch(query: String) {
        searchDebounceJob?.cancel()
        _state.update { it.copy(searchQuery = query, currentPage = 1, hasNextPage = false) }
        loadCurrentFeed(forceRefresh = false)
    }

    fun refresh() {
        val current = _state.value
        personalizedByKey.clear()
        browseByKey.remove(browseKey(current.origin, current.sort, current.searchQuery, current.selectedGenre))
        reviewsByOrigin.remove(current.origin)
        loadCurrentFeed(forceRefresh = true)
    }

    fun loadMore() {
        val current = _state.value
        if (current.isLoading || current.isLoadingMore || !current.hasNextPage) return

        val nextPage = current.currentPage + 1
        _state.update { it.copy(isLoadingMore = true) }

        viewModelScope.launch {
            try {
                if (current.feedMode == RecommendationFeedMode.REVIEWS && current.searchQuery.isNullOrBlank()) {
                    val result = getCommunityReviews.await(
                        origin = current.origin,
                        page = nextPage,
                    )
                    val merged = (current.reviewItems + result.items).distinctBy { r -> r.id }
                    reviewsByOrigin[current.origin] = CachedReviewList(
                        items = merged,
                        currentPage = result.currentPage,
                        hasNextPage = result.hasNextPage,
                    )
                    _state.update {
                        it.copy(
                            reviewItems = merged,
                            currentPage = result.currentPage,
                            hasNextPage = result.hasNextPage,
                            isLoadingMore = false,
                        )
                    }
                } else {
                    val result = browseRecommendations.await(
                        origin = current.origin,
                        sort = current.sort,
                        query = current.searchQuery,
                        genre = current.selectedGenre,
                        page = nextPage,
                    )
                    val mergedRaw = (current.rawMediaItems + result.items).distinctBy { m -> m.anilistId }
                    val key = browseKey(current.origin, current.sort, current.searchQuery, current.selectedGenre)
                    browseByKey[key] = CachedMediaList(
                        items = mergedRaw,
                        currentPage = result.currentPage,
                        hasNextPage = result.hasNextPage,
                    )
                    val isSearching = !current.searchQuery.isNullOrBlank()
                    _state.update {
                        it.copy(
                            rawMediaItems = mergedRaw,
                            mediaItems = transformVisibleMedia(
                                items = mergedRaw,
                                showAlreadyRead = it.showAlreadyRead,
                                isSearching = isSearching,
                            ),
                            currentPage = result.currentPage,
                            hasNextPage = result.hasNextPage,
                            isLoadingMore = false,
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "Recommendations: Failed to load page $nextPage" }
                _state.update { it.copy(isLoadingMore = false) }
            }
        }
    }

    fun showDialog(dialog: Dialog?) {
        _state.update { it.copy(dialog = dialog) }
    }

    private fun reapplyVisibleMediaFilter() {
        _state.update { current ->
            val isSearching = !current.searchQuery.isNullOrBlank()
            val base = if (current.feedMode == RecommendationFeedMode.FOR_YOU && !isSearching) {
                applyGenreAndSort(current.rawPersonalizedItems, current.selectedGenre, current.sort)
            } else {
                current.rawMediaItems
            }
            if (base.isEmpty()) {
                current
            } else {
                current.copy(
                    mediaItems = transformVisibleMedia(
                        items = base,
                        showAlreadyRead = current.showAlreadyRead,
                        isSearching = isSearching,
                    ),
                )
            }
        }
    }

    private fun loadCurrentFeed(forceRefresh: Boolean) {
        activeLoadJob?.cancel()
        val current = _state.value
        val activeSearch = current.searchQuery?.trim()?.takeIf { it.isNotEmpty() }
        val isSearching = activeSearch != null

        // Serve instant cached data when available without hitting the network again.
        if (!forceRefresh) {
            when {
                isSearching || current.feedMode == RecommendationFeedMode.BROWSE -> {
                    val key = browseKey(current.origin, current.sort, activeSearch, current.selectedGenre)
                    browseByKey[key]?.let { cached ->
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                rawMediaItems = cached.items,
                                mediaItems = transformVisibleMedia(
                                    items = cached.items,
                                    showAlreadyRead = it.showAlreadyRead,
                                    isSearching = isSearching,
                                ),
                                currentPage = cached.currentPage,
                                hasNextPage = cached.hasNextPage,
                                error = null,
                            )
                        }
                        return
                    }
                }
                current.feedMode == RecommendationFeedMode.FOR_YOU -> {
                    personalizedByKey[personalizedKey(current.origin, current.showAlreadyRead)]?.let { cached ->
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                rawPersonalizedItems = cached,
                                mediaItems = transformVisibleMedia(
                                    items = applyGenreAndSort(cached, current.selectedGenre, current.sort),
                                    showAlreadyRead = it.showAlreadyRead,
                                    isSearching = false,
                                ),
                                currentPage = 1,
                                hasNextPage = false,
                                error = null,
                            )
                        }
                        return
                    }
                }
                current.feedMode == RecommendationFeedMode.REVIEWS -> {
                    reviewsByOrigin[current.origin]?.let { cached ->
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                reviewItems = cached.items,
                                currentPage = cached.currentPage,
                                hasNextPage = cached.hasNextPage,
                                error = null,
                            )
                        }
                        return
                    }
                }
            }
        }

        val hasVisibleContent = if (current.feedMode == RecommendationFeedMode.REVIEWS && !isSearching) {
            current.reviewItems.isNotEmpty()
        } else {
            current.mediaItems.isNotEmpty()
        }

        activeLoadJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    isLoading = !hasVisibleContent,
                    isRefreshing = hasVisibleContent,
                    error = null,
                    isLoadingMore = false,
                )
            }

            try {
                when {
                    isSearching || current.feedMode == RecommendationFeedMode.BROWSE -> {
                        val page = browseRecommendations.await(
                            origin = current.origin,
                            sort = current.sort,
                            query = activeSearch,
                            genre = current.selectedGenre,
                            page = 1,
                        )
                        val key = browseKey(current.origin, current.sort, activeSearch, current.selectedGenre)
                        browseByKey[key] = CachedMediaList(
                            items = page.items,
                            currentPage = page.currentPage,
                            hasNextPage = page.hasNextPage,
                        )
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                rawMediaItems = page.items,
                                mediaItems = transformVisibleMedia(
                                    items = page.items,
                                    showAlreadyRead = it.showAlreadyRead,
                                    isSearching = isSearching,
                                ),
                                currentPage = page.currentPage,
                                hasNextPage = page.hasNextPage,
                                error = null,
                            )
                        }
                    }

                    current.feedMode == RecommendationFeedMode.FOR_YOU -> {
                        val includeRead = _state.value.showAlreadyRead
                        val items = getPersonalizedRecommendations.await(
                            origin = current.origin,
                            includeAlreadyRead = includeRead,
                            forceRefresh = forceRefresh,
                        )
                        personalizedByKey[personalizedKey(current.origin, includeRead)] = items
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                rawPersonalizedItems = items,
                                mediaItems = transformVisibleMedia(
                                    items = applyGenreAndSort(items, current.selectedGenre, it.sort),
                                    showAlreadyRead = it.showAlreadyRead,
                                    isSearching = false,
                                ),
                                currentPage = 1,
                                hasNextPage = false,
                                error = null,
                            )
                        }
                    }

                    current.feedMode == RecommendationFeedMode.REVIEWS -> {
                        val page = getCommunityReviews.await(
                            origin = current.origin,
                            page = 1,
                        )
                        reviewsByOrigin[current.origin] = CachedReviewList(
                            items = page.items,
                            currentPage = page.currentPage,
                            hasNextPage = page.hasNextPage,
                        )
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                reviewItems = page.items,
                                currentPage = page.currentPage,
                                hasNextPage = page.hasNextPage,
                                error = null,
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "Recommendations: Failed to load feed" }
                _state.update {
                    it.copy(
                        isLoading = false,
                        isRefreshing = false,
                        error = e.message ?: "Unknown error",
                    )
                }
            }
        }
    }

    private fun transformVisibleMedia(
        items: List<RecommendedMedia>,
        showAlreadyRead: Boolean,
        isSearching: Boolean,
    ): List<RecommendedMedia> {
        return applyReadOverlay(
            items = items,
            readEntries = readEntries,
            showAlreadyRead = showAlreadyRead,
            isSearching = isSearching,
        )
    }

    private fun applyGenreAndSort(
        items: List<RecommendedMedia>,
        genre: String?,
        sort: RecommendationSort,
    ): List<RecommendedMedia> {
        val filtered = if (genre.isNullOrBlank()) {
            items
        } else {
            items.filter { item -> item.genres.any { g -> g.equals(genre, ignoreCase = true) } }
        }
        return when (sort) {
            RecommendationSort.BEST_MATCH -> filtered
            RecommendationSort.TOP_RATED -> filtered.sortedByDescending { it.rating.scoreOutOf10 }
            RecommendationSort.MOST_POPULAR -> filtered.sortedByDescending { it.popularity }
            RecommendationSort.TRENDING -> filtered.sortedByDescending { it.popularity }
            RecommendationSort.MOST_FAVORITED -> filtered.sortedByDescending { it.favourites }
            RecommendationSort.NEWEST -> filtered.sortedByDescending { it.startYear ?: 0 }
        }
    }

    private fun personalizedKey(origin: ContentOrigin, showAlreadyRead: Boolean): String {
        return "${origin.name}:$showAlreadyRead"
    }

    private fun browseKey(
        origin: ContentOrigin,
        sort: RecommendationSort,
        query: String?,
        genre: String?,
    ): String = "${origin.name}:${sort.name}:${query.orEmpty()}:${genre.orEmpty()}"

    sealed interface Dialog {
        data object Sort : Dialog
        data object Accounts : Dialog
        data class MarkRead(val media: RecommendedMedia) : Dialog
    }

    @Immutable
    data class State(
        val origin: ContentOrigin = ContentOrigin.MANHWA,
        val feedMode: RecommendationFeedMode = RecommendationFeedMode.FOR_YOU,
        val sort: RecommendationSort = RecommendationSort.BEST_MATCH,
        val selectedGenre: String? = null,
        val searchQuery: String? = null,
        val showAlreadyRead: Boolean = false,
        val accounts: ConnectedAccounts = ConnectedAccounts(
            aniListConnected = false,
            aniListUsername = null,
            myAnimeListConnected = false,
            myAnimeListUsername = null,
        ),
        val isLoading: Boolean = true,
        val isRefreshing: Boolean = false,
        val isLoadingMore: Boolean = false,
        val currentPage: Int = 1,
        val hasNextPage: Boolean = false,
        val rawPersonalizedItems: List<RecommendedMedia> = emptyList(),
        val rawMediaItems: List<RecommendedMedia> = emptyList(),
        val mediaItems: List<RecommendedMedia> = emptyList(),
        val reviewItems: List<MediaReview> = emptyList(),
        val error: String? = null,
        val dialog: Dialog? = null,
    )

    companion object {
        val FEATURED_GENRES = listOf(
            "Action",
            "Fantasy",
            "Adventure",
            "Romance",
            "Drama",
            "Comedy",
            "Thriller",
            "Mystery",
            "Psychological",
            "Sci-Fi",
            "Slice of Life",
            "Horror",
            "Supernatural",
            "Sports",
        )
    }
}
