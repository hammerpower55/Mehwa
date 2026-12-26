package mihon.domain.recommendation.interactor

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.Flow
import mihon.domain.recommendation.model.LocalReadEntry
import mihon.domain.recommendation.repository.RecommendationRepository

@Inject
class ObserveReadRecommendations(
    private val repository: RecommendationRepository,
) {
    fun subscribe(): Flow<List<LocalReadEntry>> = repository.observeReadEntries()
}
