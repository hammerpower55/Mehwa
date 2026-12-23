package mihon.domain.recommendation.interactor

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.Flow
import mihon.domain.recommendation.model.ConnectedAccounts
import mihon.domain.recommendation.repository.RecommendationRepository

@Inject
class ObserveConnectedRecommendationAccounts(
    private val repository: RecommendationRepository,
) {
    fun subscribe(): Flow<ConnectedAccounts> = repository.observeConnectedAccounts()
}
