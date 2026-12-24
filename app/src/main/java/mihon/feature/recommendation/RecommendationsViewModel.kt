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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.domain.recommendation.interactor.BrowseRecommendations
import mihon.domain.recommendation.interactor.GetCommunityReviews
import mihon.domain.recommendation.interactor.GetPersonalizedRecommendations
import mihon.domain.recommendation.interactor.ObserveConnectedRecommendationAccounts
import mihon.domain.recommendation.model.ConnectedAccounts
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.MediaReview
import mihon.domain.recommendation.model.RecommendationFeedMode
import mihon.domain.recommendation.model.RecommendationSort
import mihon.domain.recommendation.model.RecommendedMedia
import tachiyomi.core.common.util.system.logcat

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class RecommendationsViewModel(
    private val observeConnectedAccounts: ObserveConnectedRecommendationAccounts,
    private val browseRecommendations: BrowseRecommendations,
    private val getPersonalizedRecommendations: GetPersonalizedRecommendations,
    private val getCommunityReviews: GetCommunityReviews,
) : ViewModel() {

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var activeLoadJob: Job? = null
    private var searchDebounceJob: Job? = null

    private val personalizedByOrigin = mutableMapOf<ContentOrigin, List<RecommendedMedia>>()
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
                        personalizedByOrigin.clear()
                        if (_state.value.feedMode == RecommendationFeedMode.FOR_YOU) {
                            loadCurrentFeed(forceRefresh = true)
                        }
                    }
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
            val base = personalizedByOrigin[current.origin] ?: current.rawPersonalizedItems
            _state.update {
                it.copy(
                    mediaItems = applyGenreAndSort(base, current.selectedGenre, sort),
                    isLoading = false,
                    isRefreshing = false,
                )
            }
            return
        }

        // Re-sort currently visible items immediately (0ms), then fetch exact server-ordered page in background.
        if (current.mediaItems.isNotEmpty()) {
            _state.update {
                it.copy(mediaItems = applyGenreAndSort(current.mediaItems, current.selectedGenre, sort))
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
        // Instant 0ms local filtering when in For You mode with cached personalized items.
        if (nextMode == RecommendationFeedMode.FOR_YOU && current.searchQuery.isNullOrBlank()) {
            val base = personalizedByOrigin[current.origin]
            if (base != null) {
                _state.update {
                    it.copy(
                        mediaItems = applyGenreAndSort(base, nextGenre, current.sort),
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
            val instantFiltered = applyGenreAndSort(cachedBase.items, nextGenre, current.sort)
            if (instantFiltered.isNotEmpty()) {
                _state.update {
                    it.copy(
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
        personalizedByOrigin.remove(current.origin)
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
                    val merged = (current.mediaItems + result.items).distinctBy { m -> m.anilistId }
                    val key = browseKey(current.origin, current.sort, current.searchQuery, current.selectedGenre)
                    browseByKey[key] = CachedMediaList(
                        items = merged,
                        currentPage = result.currentPage,
                        hasNextPage = result.hasNextPage,
                    )
                    _state.update {
                        it.copy(
                            mediaItems = merged,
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

    private fun loadCurrentFeed(forceRefresh: Boolean) {
        activeLoadJob?.cancel()
        val current = _state.value
        val activeSearch = current.searchQuery?.trim()?.takeIf { it.isNotEmpty() }

        // Serve instant cached data when available without hitting the network again.
        if (!forceRefresh) {
            when {
                activeSearch != null || current.feedMode == RecommendationFeedMode.BROWSE -> {
                    val key = browseKey(current.origin, current.sort, activeSearch, current.selectedGenre)
                    browseByKey[key]?.let { cached ->
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                mediaItems = cached.items,
                                currentPage = cached.currentPage,
                                hasNextPage = cached.hasNextPage,
                                error = null,
                            )
                        }
                        return
                    }
                }
                current.feedMode == RecommendationFeedMode.FOR_YOU -> {
                    personalizedByOrigin[current.origin]?.let { cached ->
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                rawPersonalizedItems = cached,
                                mediaItems = applyGenreAndSort(cached, current.selectedGenre, current.sort),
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

        val hasVisibleContent = if (current.feedMode == RecommendationFeedMode.REVIEWS && activeSearch == null) {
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
                    activeSearch != null || current.feedMode == RecommendationFeedMode.BROWSE -> {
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
                                mediaItems = page.items,
                                currentPage = page.currentPage,
                                hasNextPage = page.hasNextPage,
                                error = null,
                            )
                        }
                    }

                    current.feedMode == RecommendationFeedMode.FOR_YOU -> {
                        val items = getPersonalizedRecommendations.await(
                            origin = current.origin,
                            forceRefresh = forceRefresh,
                        )
                        personalizedByOrigin[current.origin] = items
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                rawPersonalizedItems = items,
                                mediaItems = applyGenreAndSort(items, current.selectedGenre, it.sort),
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

    private fun browseKey(
        origin: ContentOrigin,
        sort: RecommendationSort,
        query: String?,
        genre: String?,
    ): String = "${origin.name}:${sort.name}:${query.orEmpty()}:${genre.orEmpty()}"

    sealed interface Dialog {
        data object Sort : Dialog
        data object Accounts : Dialog
    }

    @Immutable
    data class State(
        val origin: ContentOrigin = ContentOrigin.MANHWA,
        val feedMode: RecommendationFeedMode = RecommendationFeedMode.FOR_YOU,
        val sort: RecommendationSort = RecommendationSort.BEST_MATCH,
        val selectedGenre: String? = null,
        val searchQuery: String? = null,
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
