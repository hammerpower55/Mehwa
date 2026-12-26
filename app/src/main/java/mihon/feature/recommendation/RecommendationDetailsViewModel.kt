package mihon.feature.recommendation

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.domain.recommendation.interactor.GetRecommendationDetails
import mihon.domain.recommendation.interactor.MarkRecommendationRead
import mihon.domain.recommendation.interactor.ObserveConnectedRecommendationAccounts
import mihon.domain.recommendation.interactor.ObserveReadRecommendations
import mihon.domain.recommendation.interactor.UnmarkRecommendationRead
import mihon.domain.recommendation.model.AccurateRating
import mihon.domain.recommendation.model.ConnectedAccounts
import mihon.domain.recommendation.model.LocalReadEntry
import mihon.domain.recommendation.model.MediaReview
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.RecommendedMediaDetails
import mihon.domain.recommendation.model.ReviewSortOption
import mihon.domain.recommendation.model.UserListStatus
import tachiyomi.core.common.util.system.logcat

@AssistedInject
class RecommendationDetailsViewModel(
    @Assisted private val anilistId: Int,
    @Assisted private val malId: Int?,
    @Assisted private val initialTitle: String?,
    @Assisted private val initialCoverUrl: String?,
    @Assisted private val matchPercent: Int?,
    @Assisted private val matchReasons: List<String>,
    private val getRecommendationDetails: GetRecommendationDetails,
    private val markRecommendationRead: MarkRecommendationRead,
    private val unmarkRecommendationRead: UnmarkRecommendationRead,
    private val observeReadRecommendations: ObserveReadRecommendations,
    private val observeConnectedAccounts: ObserveConnectedRecommendationAccounts,
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(
            anilistId: Int,
            malId: Int?,
            initialTitle: String?,
            initialCoverUrl: String?,
            matchPercent: Int?,
            matchReasons: List<String>,
        ): RecommendationDetailsViewModel
    }

    private val _state = MutableStateFlow(
        State(
            initialTitle = initialTitle,
            initialCoverUrl = initialCoverUrl,
        ),
    )
    val state: StateFlow<State> = _state.asStateFlow()

    private val _feedbackEvents = Channel<ReadFeedbackEvent>(Channel.BUFFERED)
    val feedbackEvents: Flow<ReadFeedbackEvent> = _feedbackEvents.receiveAsFlow()

    private var readEntries: List<LocalReadEntry> = emptyList()

    init {
        viewModelScope.launch {
            observeConnectedAccounts.subscribe()
                .distinctUntilChanged()
                .collect { accounts ->
                    _state.update { it.copy(accounts = accounts) }
                }
        }
        viewModelScope.launch {
            observeReadRecommendations.subscribe().collect { entries ->
                readEntries = entries
                _state.update { current ->
                    val details = current.details ?: return@update current
                    current.copy(
                        details = details.copy(
                            media = overlaySingleMedia(details.media, entries),
                        ),
                    )
                }
            }
        }
        load()
    }

    fun retry() {
        load()
    }

    fun showMarkReadDialog(show: Boolean) {
        _state.update { it.copy(showMarkReadDialog = show) }
    }

    fun markMediaRead(status: UserListStatus, starRating: Double?) {
        val media = _state.value.details?.media ?: return
        val accounts = _state.value.accounts
        _state.update { it.copy(showMarkReadDialog = false) }
        viewModelScope.launch {
            try {
                val result = markRecommendationRead.await(
                    media = media,
                    status = status,
                    starRating = starRating,
                )
                _feedbackEvents.trySend(result.toFeedbackEvent(accounts, hasMalId = media.malId != null))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "RecommendationDetails: Failed to mark read id=$anilistId" }
                _feedbackEvents.trySend(ReadFeedbackEvent.SAVED_PARTIAL_ERROR)
            }
        }
    }

    fun unmarkMediaRead() {
        val media = _state.value.details?.media ?: return
        _state.update { it.copy(showMarkReadDialog = false) }
        viewModelScope.launch {
            try {
                unmarkRecommendationRead.await(media.anilistId)
                _feedbackEvents.trySend(ReadFeedbackEvent.UNMARKED)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "RecommendationDetails: Failed to unmark read id=$anilistId" }
            }
        }
    }

    fun selectReviewSort(sortOption: ReviewSortOption) {
        _state.update { current ->
            current.copy(
                reviewSort = sortOption,
                sortedReviews = sortReviews(current.details?.reviews.orEmpty(), sortOption),
            )
        }
    }

    private fun load() {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            try {
                val seed = initialTitle?.let { title ->
                    RecommendedMedia(
                        anilistId = anilistId,
                        malId = malId,
                        title = title,
                        romajiTitle = null,
                        coverUrl = initialCoverUrl.orEmpty(),
                        bannerUrl = null,
                        originCode = null,
                        format = null,
                        status = null,
                        chapters = null,
                        startYear = null,
                        genres = emptyList(),
                        tags = emptyList(),
                        description = "",
                        popularity = 0,
                        favourites = 0,
                        rating = AccurateRating(
                            starRating = 0.0,
                            scoreOutOf10 = 0.0,
                            totalVotes = 0,
                            anilistRating = null,
                            malRating = null,
                            scoreDistribution = emptyList(),
                        ),
                        matchPercent = matchPercent,
                        matchReasons = matchReasons,
                        siteUrl = null,
                        malUrl = malId?.let { "https://myanimelist.net/manga/$it" },
                    )
                }

                getRecommendationDetails.subscribe(
                    anilistId = anilistId,
                    malId = malId,
                    seedMedia = seed,
                ).collect { details ->
                    val overlaid = details.copy(media = overlaySingleMedia(details.media, readEntries))
                    _state.update { current ->
                        current.copy(
                            isLoading = false,
                            details = overlaid,
                            sortedReviews = sortReviews(overlaid.reviews, current.reviewSort),
                            error = null,
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "RecommendationDetails: Failed to load id=$anilistId" }
                _state.update {
                    it.copy(
                        isLoading = false,
                        error = e.message ?: "Unknown error",
                    )
                }
            }
        }
    }

    private fun sortReviews(
        reviews: List<MediaReview>,
        sortOption: ReviewSortOption,
    ): List<MediaReview> {
        return when (sortOption) {
            ReviewSortOption.MOST_HELPFUL -> reviews.sortedByDescending { it.helpfulCount }
            ReviewSortOption.HIGHEST_SCORE -> reviews.sortedByDescending { it.scoreOutOf10 ?: -1.0 }
            ReviewSortOption.NEWEST -> reviews.sortedByDescending { it.createdAtEpochSeconds }
        }
    }

    @Immutable
    data class State(
        val initialTitle: String? = null,
        val initialCoverUrl: String? = null,
        val isLoading: Boolean = true,
        val details: RecommendedMediaDetails? = null,
        val reviewSort: ReviewSortOption = ReviewSortOption.MOST_HELPFUL,
        val sortedReviews: List<MediaReview> = emptyList(),
        val accounts: ConnectedAccounts = ConnectedAccounts(
            aniListConnected = false,
            aniListUsername = null,
            myAnimeListConnected = false,
            myAnimeListUsername = null,
        ),
        val showMarkReadDialog: Boolean = false,
        val error: String? = null,
    )
}
