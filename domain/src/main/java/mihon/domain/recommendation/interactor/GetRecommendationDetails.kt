package mihon.domain.recommendation.interactor

import dev.zacsweers.metro.Inject
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.RecommendedMediaDetails
import mihon.domain.recommendation.repository.RecommendationRepository

@Inject
class GetRecommendationDetails(
    private val repository: RecommendationRepository,
) {
    suspend fun await(
        anilistId: Int,
        malId: Int?,
        seedMedia: RecommendedMedia? = null,
    ): RecommendedMediaDetails {
        return repository.getMediaDetails(
            anilistId = anilistId,
            malId = malId,
            seedMedia = seedMedia,
        )
    }
}
