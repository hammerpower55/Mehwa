package mihon.domain.recommendation.interactor

import dev.zacsweers.metro.Inject
import mihon.domain.recommendation.model.ReadSyncResult
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.UserListStatus
import mihon.domain.recommendation.repository.RecommendationRepository

@Inject
class MarkRecommendationRead(
    private val repository: RecommendationRepository,
) {
    suspend fun await(
        media: RecommendedMedia,
        status: UserListStatus = UserListStatus.COMPLETED,
        starRating: Double? = null,
    ): ReadSyncResult {
        return repository.markMediaRead(
            media = media,
            status = status,
            starRating = starRating,
        )
    }
}
