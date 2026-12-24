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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.domain.recommendation.interactor.GetRecommendationDetails
import mihon.domain.recommendation.model.AccurateRating
import mihon.domain.recommendation.model.MediaReview
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.RecommendedMediaDetails
import mihon.domain.recommendation.model.ReviewSortOption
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

    init {
        load()
    }

    fun retry() {
        load()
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
                    _state.update { current ->
                        current.copy(
                            isLoading = false,
                            details = details,
                            sortedReviews = sortReviews(details.reviews, current.reviewSort),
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
        val error: String? = null,
    )
}
