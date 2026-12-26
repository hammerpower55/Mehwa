package mihon.domain.recommendation.interactor

import dev.zacsweers.metro.Inject
import mihon.domain.recommendation.repository.RecommendationRepository

@Inject
class UnmarkRecommendationRead(
    private val repository: RecommendationRepository,
) {
    suspend fun await(anilistId: Int) {
        repository.unmarkMediaRead(anilistId)
    }
}
