package mihon.domain.recommendation.interactor

import dev.zacsweers.metro.Inject
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.RecommendationPage
import mihon.domain.recommendation.model.RecommendationSort
import mihon.domain.recommendation.repository.RecommendationRepository

@Inject
class BrowseRecommendations(
    private val repository: RecommendationRepository,
) {
    suspend fun await(
        origin: ContentOrigin,
        sort: RecommendationSort,
        query: String? = null,
        genre: String? = null,
        page: Int = 1,
    ): RecommendationPage {
        return repository.browseCatalog(
            origin = origin,
            sort = sort,
            query = query,
            genre = genre,
            page = page,
        )
    }
}
