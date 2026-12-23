package mihon.domain.recommendation.interactor

import dev.zacsweers.metro.Inject
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.ReviewsPage
import mihon.domain.recommendation.repository.RecommendationRepository

@Inject
class GetCommunityReviews(
    private val repository: RecommendationRepository,
) {
    suspend fun await(
        origin: ContentOrigin,
        page: Int = 1,
    ): ReviewsPage {
        return repository.getCommunityReviews(
            origin = origin,
            page = page,
        )
    }
}
