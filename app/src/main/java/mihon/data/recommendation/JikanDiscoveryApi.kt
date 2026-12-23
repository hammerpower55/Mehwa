package mihon.data.recommendation

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.domain.recommendation.model.MediaReview
import mihon.domain.recommendation.model.ReviewSource
import tachiyomi.core.common.util.system.logcat
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Fetches public MyAnimeList ratings, vote counts, and community reviews through the Jikan v4 API,
 * since the official MAL v2 API does not expose community review endpoints.
 */
@Inject
@SingleIn(AppScope::class)
class JikanDiscoveryApi(
    networkHelper: NetworkHelper,
    private val json: Json,
) {

    private val client by lazy {
        networkHelper.client.newBuilder()
            .rateLimit(permits = 2, period = 1.seconds)
            .build()
    }

    suspend fun getMangaScore(malId: Int): JikanMangaScore? = withContext(Dispatchers.IO) {
        runCatching {
            val response = client.newCall(GET("$BASE_URL/manga/$malId")).awaitSuccess()
            with(json) {
                response.parseAs<JikanSingleResponse<JikanMangaData>>().data
            }?.let { data ->
                JikanMangaScore(
                    malId = data.malId,
                    score = data.score,
                    scoredBy = data.scoredBy,
                    url = data.url,
                )
            }
        }
            .onFailure { logcat(LogPriority.WARN, it) { "Jikan: Failed to fetch score for malId=$malId" } }
            .getOrNull()
    }

    suspend fun getMangaReviews(malId: Int, page: Int = 1): List<MediaReview> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "$BASE_URL/manga/$malId/reviews?page=$page&preliminary=true&spoilers=true"
            val response = client.newCall(GET(url)).awaitSuccess()
            val payload = with(json) { response.parseAs<JikanListResponse<JikanReviewData>>() }
            payload.data.map { review ->
                val helpful = review.reactions?.overall ?: 0
                MediaReview(
                    id = "mal_${review.malId}",
                    source = ReviewSource.MYANIMELIST,
                    authorName = review.user?.username.orEmpty().ifBlank { "MAL User" },
                    authorAvatarUrl = review.user?.images?.jpg?.imageUrl
                        ?: review.user?.images?.webp?.imageUrl,
                    scoreOutOf10 = review.score?.takeIf { it > 0 }?.toDouble(),
                    summary = review.tags.firstOrNull(),
                    body = review.review.trim(),
                    helpfulCount = helpful,
                    totalVotes = helpful,
                    isSpoiler = review.isSpoiler,
                    tags = review.tags,
                    createdAtEpochSeconds = parseIsoEpochSeconds(review.date),
                    siteUrl = review.url,
                    mediaMalId = malId,
                )
            }
        }
            .onFailure { logcat(LogPriority.WARN, it) { "Jikan: Failed to fetch reviews for malId=$malId" } }
            .getOrDefault(emptyList())
    }

    suspend fun getMangaRecommendationIds(malId: Int): List<Pair<Int, Int>> = withContext(Dispatchers.IO) {
        runCatching {
            val response = client.newCall(GET("$BASE_URL/manga/$malId/recommendations")).awaitSuccess()
            val payload = with(json) { response.parseAs<JikanListResponse<JikanRecommendationData>>() }
            payload.data
                .sortedByDescending { it.votes }
                .take(10)
                .map { it.entry.malId to it.votes }
        }
            .onFailure { logcat(LogPriority.WARN, it) { "Jikan: Failed to fetch recs for malId=$malId" } }
            .getOrDefault(emptyList())
    }

    private fun parseIsoEpochSeconds(rawDate: String?): Long {
        if (rawDate.isNullOrBlank()) return 0L
        return runCatching { Instant.parse(rawDate).epochSeconds }.getOrDefault(0L)
    }

    companion object {
        private const val BASE_URL = "https://api.jikan.moe/v4"
    }
}

data class JikanMangaScore(
    val malId: Int,
    val score: Double?,
    val scoredBy: Int?,
    val url: String?,
)

@Serializable
private data class JikanSingleResponse<T>(
    val data: T? = null,
)

@Serializable
private data class JikanListResponse<T>(
    val data: List<T> = emptyList(),
)

@Serializable
private data class JikanMangaData(
    @SerialName("mal_id") val malId: Int,
    val score: Double? = null,
    @SerialName("scored_by") val scoredBy: Int? = null,
    val url: String? = null,
)

@Serializable
private data class JikanReviewData(
    @SerialName("mal_id") val malId: Long,
    val url: String? = null,
    val date: String? = null,
    val review: String = "",
    val score: Int? = null,
    val tags: List<String> = emptyList(),
    @SerialName("is_spoiler") val isSpoiler: Boolean = false,
    val reactions: JikanReviewReactions? = null,
    val user: JikanReviewUser? = null,
)

@Serializable
private data class JikanReviewReactions(
    val overall: Int = 0,
)

@Serializable
private data class JikanReviewUser(
    val username: String? = null,
    val images: JikanImages? = null,
)

@Serializable
private data class JikanImages(
    val jpg: JikanImageUrl? = null,
    val webp: JikanImageUrl? = null,
)

@Serializable
private data class JikanImageUrl(
    @SerialName("image_url") val imageUrl: String? = null,
)

@Serializable
private data class JikanRecommendationData(
    val entry: JikanRecommendationEntry,
    val votes: Int = 0,
)

@Serializable
private data class JikanRecommendationEntry(
    @SerialName("mal_id") val malId: Int,
)
