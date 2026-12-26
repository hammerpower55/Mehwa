package mihon.domain.recommendation.repository

import kotlinx.coroutines.flow.Flow
import mihon.domain.recommendation.model.ConnectedAccounts
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.LocalReadEntry
import mihon.domain.recommendation.model.ReadSyncResult
import mihon.domain.recommendation.model.RecommendationPage
import mihon.domain.recommendation.model.RecommendationSort
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.RecommendedMediaDetails
import mihon.domain.recommendation.model.ReviewsPage
import mihon.domain.recommendation.model.UserListStatus

interface RecommendationRepository {

    fun observeConnectedAccounts(): Flow<ConnectedAccounts>

    fun observeReadEntries(): Flow<List<LocalReadEntry>>

    suspend fun browseCatalog(
        origin: ContentOrigin,
        sort: RecommendationSort,
        query: String?,
        genre: String?,
        page: Int,
    ): RecommendationPage

    suspend fun getPersonalizedRecommendations(
        origin: ContentOrigin,
        includeAlreadyRead: Boolean = false,
        forceRefresh: Boolean = false,
    ): List<RecommendedMedia>

    suspend fun getCommunityReviews(
        origin: ContentOrigin,
        page: Int,
    ): ReviewsPage

    suspend fun getMediaDetails(
        anilistId: Int,
        malId: Int?,
        seedMedia: RecommendedMedia? = null,
    ): RecommendedMediaDetails

    fun observeMediaDetails(
        anilistId: Int,
        malId: Int?,
        seedMedia: RecommendedMedia? = null,
    ): Flow<RecommendedMediaDetails>

    suspend fun markMediaRead(
        media: RecommendedMedia,
        status: UserListStatus = UserListStatus.COMPLETED,
        starRating: Double? = null,
    ): ReadSyncResult

    suspend fun unmarkMediaRead(anilistId: Int)
}
