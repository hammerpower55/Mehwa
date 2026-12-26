package mihon.domain.recommendation.interactor

import dev.zacsweers.metro.Inject
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.repository.RecommendationRepository

@Inject
class GetPersonalizedRecommendations(
    private val repository: RecommendationRepository,
) {
    suspend fun await(
        origin: ContentOrigin,
        includeAlreadyRead: Boolean = false,
        forceRefresh: Boolean = false,
    ): List<RecommendedMedia> {
        return repository.getPersonalizedRecommendations(
            origin = origin,
            includeAlreadyRead = includeAlreadyRead,
            forceRefresh = forceRefresh,
        )
    }
}
