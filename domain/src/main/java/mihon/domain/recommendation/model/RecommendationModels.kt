package mihon.domain.recommendation.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

enum class ContentOrigin(
    val countryCode: String?,
    val malType: String?,
) {
    MANHWA(countryCode = "KR", malType = "manhwa"),
    MANHUA(countryCode = "CN", malType = "manhua"),
    MANGA(countryCode = "JP", malType = "manga"),
    ALL(countryCode = null, malType = null),
    ;

    fun matchesOriginCode(originCode: String?): Boolean {
        val required = countryCode ?: return true
        if (this == MANHUA) {
            return originCode.equals("CN", ignoreCase = true) ||
                originCode.equals("TW", ignoreCase = true)
        }
        return originCode.equals(required, ignoreCase = true)
    }
}

enum class RecommendationSort {
    BEST_MATCH,
    TOP_RATED,
    MOST_POPULAR,
    TRENDING,
    MOST_FAVORITED,
    NEWEST,
}

enum class RecommendationFeedMode {
    FOR_YOU,
    BROWSE,
    REVIEWS,
}

enum class ReviewSource {
    ANILIST,
    MYANIMELIST,
}

enum class ReviewSortOption {
    MOST_HELPFUL,
    HIGHEST_SCORE,
    NEWEST,
}

@Immutable
data class ScoreBucket(
    val score: Int,
    val count: Int,
)

@Immutable
data class SourceRating(
    val scoreOutOf10: Double,
    val voteCount: Int,
)

@Immutable
data class AccurateRating(
    val starRating: Double,
    val scoreOutOf10: Double,
    val totalVotes: Int,
    val anilistRating: SourceRating?,
    val malRating: SourceRating?,
    val scoreDistribution: List<ScoreBucket>,
)

@Immutable
data class MediaReview(
    val id: String,
    val source: ReviewSource,
    val authorName: String,
    val authorAvatarUrl: String?,
    val scoreOutOf10: Double?,
    val summary: String?,
    val body: String,
    val helpfulCount: Int,
    val totalVotes: Int,
    val isSpoiler: Boolean,
    val tags: List<String>,
    val createdAtEpochSeconds: Long,
    val siteUrl: String?,
    val mediaId: Int? = null,
    val mediaMalId: Int? = null,
    val mediaTitle: String? = null,
    val mediaCoverUrl: String? = null,
    val mediaOriginCode: String? = null,
)

@Immutable
data class RecommendedMedia(
    val anilistId: Int,
    val malId: Int?,
    val title: String,
    val romajiTitle: String?,
    val synonyms: List<String> = emptyList(),
    val coverUrl: String,
    val bannerUrl: String?,
    val originCode: String?,
    val format: String?,
    val status: String?,
    val chapters: Int?,
    val startYear: Int?,
    val genres: List<String>,
    val tags: List<String>,
    val description: String,
    val popularity: Int,
    val favourites: Int,
    val rating: AccurateRating,
    val matchPercent: Int? = null,
    val matchReasons: List<String> = emptyList(),
    val isMarkedRead: Boolean = false,
    val userStatus: UserListStatus? = null,
    val userStarRating: Double? = null,
    val siteUrl: String?,
    val malUrl: String?,
)

@Immutable
data class RecommendedMediaDetails(
    val media: RecommendedMedia,
    val reviews: List<MediaReview>,
    val similarTitles: List<RecommendedMedia>,
    val isMalEnriched: Boolean,
)

@Immutable
data class RecommendationPage(
    val items: List<RecommendedMedia>,
    val hasNextPage: Boolean,
    val currentPage: Int,
)

@Immutable
data class ReviewsPage(
    val items: List<MediaReview>,
    val hasNextPage: Boolean,
    val currentPage: Int,
)

@Immutable
data class ConnectedAccounts(
    val aniListConnected: Boolean,
    val aniListUsername: String?,
    val myAnimeListConnected: Boolean,
    val myAnimeListUsername: String?,
) {
    val hasAnyAccount: Boolean
        get() = aniListConnected || myAnimeListConnected
}

@Serializable
enum class UserListStatus {
    CURRENT,
    COMPLETED,
    PAUSED,
    DROPPED,
    PLANNING,
    REPEATING,
}

@Immutable
@Serializable
data class LocalReadEntry(
    val anilistId: Int,
    val malId: Int? = null,
    val title: String,
    val romajiTitle: String? = null,
    val synonyms: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val status: UserListStatus = UserListStatus.COMPLETED,
    val starRating: Double? = null,
    val updatedAtEpochMillis: Long = 0L,
)

@Immutable
data class ReadSyncResult(
    val savedLocally: Boolean,
    val syncedToAniList: Boolean,
    val syncedToMyAnimeList: Boolean,
    val aniListError: String? = null,
    val myAnimeListError: String? = null,
)

data class SeedRecommendationCandidate(
    val media: RecommendedMedia,
    val communityRating: Int,
)

data class UserMediaEntry(
    val anilistId: Int?,
    val malId: Int?,
    val title: String,
    val alternateTitles: List<String> = emptyList(),
    val isAnime: Boolean,
    val status: UserListStatus,
    val scoreOutOf100: Double?,
    val genres: List<String>,
    val tags: List<String>,
    val seedRecommendations: List<SeedRecommendationCandidate> = emptyList(),
    val crossMediaAdaptations: List<RecommendedMedia> = emptyList(),
)
