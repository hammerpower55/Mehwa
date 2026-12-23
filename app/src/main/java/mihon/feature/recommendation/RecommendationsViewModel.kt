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
                    } else if (previous != accounts && _state.value.feedMode == RecommendationFeedMode.FOR_YOU) {
                        loadCurrentFeed(forceRefresh = true)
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
                hasNextPage = false,
            )
        }
        if (_state.value.feedMode == RecommendationFeedMode.FOR_YOU && _state.value.searchQuery.isNullOrBlank()) {
            _state.update { current ->
                current.copy(mediaItems = sortPersonalizedItems(current.rawPersonalizedItems, sort))
            }
        } else {
            loadCurrentFeed(forceRefresh = false)
        }
    }

    fun selectGenre(genre: String?) {
        val nextGenre = if (_state.value.selectedGenre == genre) null else genre
        _state.update {
            it.copy(
                selectedGenre = nextGenre,
                feedMode = if (nextGenre != null && it.feedMode == RecommendationFeedMode.REVIEWS) {
                    RecommendationFeedMode.BROWSE
                } else {
                    it.feedMode
                },
                currentPage = 1,
                hasNextPage = false,
            )
        }
        loadCurrentFeed(forceRefresh = false)
    }

    fun updateSearchQuery(query: String?) {
        _state.update { it.copy(searchQuery = query) }
        searchDebounceJob?.cancel()
        searchDebounceJob = viewModelScope.launch {
            if (!query.isNullOrBlank()) {
                delay(350L)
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
                    _state.update {
                        it.copy(
                            reviewItems = (it.reviewItems + result.items).distinctBy { r -> r.id },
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
                    _state.update {
                        it.copy(
                            mediaItems = (it.mediaItems + result.items).distinctBy { m -> m.anilistId },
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
        activeLoadJob = viewModelScope.launch {
            val current = _state.value
            val activeSearch = current.searchQuery?.trim()?.takeIf { it.isNotEmpty() }

            _state.update {
                it.copy(
                    isLoading = true,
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
                        _state.update {
                            it.copy(
                                isLoading = false,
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
                        val filteredByGenre = current.selectedGenre?.let { genre ->
                            items.filter { item -> item.genres.any { g -> g.equals(genre, ignoreCase = true) } }
                        } ?: items
                        _state.update {
                            it.copy(
                                isLoading = false,
                                rawPersonalizedItems = filteredByGenre,
                                mediaItems = sortPersonalizedItems(filteredByGenre, it.sort),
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
                        _state.update {
                            it.copy(
                                isLoading = false,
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
                        error = e.message ?: "Unknown error",
                    )
                }
            }
        }
    }

    private fun sortPersonalizedItems(
        items: List<RecommendedMedia>,
        sort: RecommendationSort,
    ): List<RecommendedMedia> {
        return when (sort) {
            RecommendationSort.BEST_MATCH -> items
            RecommendationSort.TOP_RATED -> items.sortedByDescending { it.rating.scoreOutOf10 }
            RecommendationSort.MOST_POPULAR -> items.sortedByDescending { it.popularity }
            RecommendationSort.TRENDING -> items.sortedByDescending { it.popularity }
            RecommendationSort.MOST_FAVORITED -> items.sortedByDescending { it.favourites }
            RecommendationSort.NEWEST -> items.sortedByDescending { it.startYear ?: 0 }
        }
    }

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
