package mihon.data.recommendation

import com.apollographql.apollo.ApolloClient
import com.apollographql.apollo.api.Optional
import com.apollographql.apollo.network.okHttpClient
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.dataOrElse
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import kotlinx.coroutines.Dispatchers
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.MediaReview
import mihon.domain.recommendation.model.RecommendationPage
import mihon.domain.recommendation.model.RecommendationSort
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.ReviewSource
import mihon.domain.recommendation.model.ReviewsPage
import mihon.domain.recommendation.model.ScoreBucket
import mihon.domain.recommendation.model.SeedRecommendationCandidate
import mihon.domain.recommendation.model.UserListStatus
import mihon.domain.recommendation.model.UserMediaEntry
import mihon.domain.recommendation.service.RatingCalculator
import mihon.graphql.anilist.AniListAnimeAdaptationsByMalIdsQuery
import mihon.graphql.anilist.AniListDiscoveryBrowseQuery
import mihon.graphql.anilist.AniListDiscoveryByMalIdsQuery
import mihon.graphql.anilist.AniListDiscoveryDetailsQuery
import mihon.graphql.anilist.AniListDiscoveryReviewsQuery
import mihon.graphql.anilist.AniListUserMediaListsQuery
import mihon.graphql.anilist.fragment.DiscoveryMediaFragment
import mihon.graphql.anilist.type.MediaFormat
import mihon.graphql.anilist.type.MediaListStatus
import mihon.graphql.anilist.type.MediaRelation
import mihon.graphql.anilist.type.MediaSort
import mihon.graphql.anilist.type.MediaType
import org.jsoup.Jsoup
import kotlin.time.Duration.Companion.minutes

/**
 * Queries AniList's GraphQL API for manga/manhwa discovery, score distributions, community reviews,
 * and authenticated user manga + anime lists.
 */
@Inject
@SingleIn(AppScope::class)
class AniListDiscoveryApi(
    networkHelper: NetworkHelper,
    private val trackerManager: TrackerManager,
) {

    private val publicClient by lazy {
        val okHttp = networkHelper.client.newBuilder()
            .rateLimit(permits = 25, period = 1.minutes)
            .build()
        ApolloClient.Builder()
            .serverUrl(ANILIST_GRAPHQL_URL)
            .okHttpClient(okHttp)
            .dispatcher(Dispatchers.IO)
            .httpExposeErrorBody(true)
            .build()
    }

    private val authClient by lazy {
        ApolloClient.Builder()
            .serverUrl(ANILIST_GRAPHQL_URL)
            .okHttpClient(trackerManager.aniList.getAuthenticatedClient())
            .dispatcher(Dispatchers.IO)
            .httpExposeErrorBody(true)
            .build()
    }

    suspend fun browseCatalog(
        origin: ContentOrigin,
        sort: RecommendationSort,
        query: String?,
        genre: String?,
        page: Int,
        perPage: Int = 25,
    ): RecommendationPage {
        val trimmedQuery = query?.trim()?.takeIf { it.isNotEmpty() }
        val apiSorts = buildSortList(sort, hasSearchQuery = trimmedQuery != null)

        return publicClient
            .query(
                AniListDiscoveryBrowseQuery(
                    page = page,
                    perPage = perPage,
                    countryOfOrigin = Optional.presentIfNotNull(origin.countryCode),
                    search = Optional.presentIfNotNull(trimmedQuery),
                    genre = Optional.presentIfNotNull(genre?.takeIf { it.isNotBlank() }),
                    sort = Optional.present(apiSorts),
                ),
            )
            .execute()
            .dataOrElse(
                errorLog = "AniList Discovery: Browse failed",
                default = { RecommendationPage(emptyList(), hasNextPage = false, currentPage = page) },
            ) { data ->
                val pageData = data.Page
                val items = pageData?.media
                    ?.mapNotNull { it?.discoveryMediaFragment?.toRecommendedMedia() }
                    .orEmpty()
                val sortedItems = if (sort == RecommendationSort.TOP_RATED && trimmedQuery == null) {
                    items.sortedByDescending { it.rating.scoreOutOf10 }
                } else {
                    items
                }
                RecommendationPage(
                    items = sortedItems,
                    hasNextPage = pageData?.pageInfo?.hasNextPage == true,
                    currentPage = pageData?.pageInfo?.currentPage ?: page,
                )
            }
    }

    suspend fun getMediaDetails(anilistId: Int): AniListDetailPayload? {
        return publicClient
            .query(AniListDiscoveryDetailsQuery(id = anilistId))
            .execute()
            .dataOrElse(
                errorLog = "AniList Discovery: Details failed for id=$anilistId",
                default = { null },
            ) { data ->
                val media = data.Media ?: return@dataOrElse null
                val mappedMedia = media.discoveryMediaFragment.toRecommendedMedia()
                val reviews = media.reviews?.nodes
                    ?.mapNotNull { node ->
                        if (node == null) return@mapNotNull null
                        MediaReview(
                            id = "al_${node.id}",
                            source = ReviewSource.ANILIST,
                            authorName = node.user?.name.orEmpty().ifBlank { "AniList User" },
                            authorAvatarUrl = node.user?.avatar?.medium,
                            scoreOutOf10 = node.score?.takeIf { it > 0 }?.let { it / 10.0 },
                            summary = node.summary?.let(::cleanPlainText)?.takeIf { it.isNotBlank() },
                            body = cleanPlainText(node.body.orEmpty()),
                            helpfulCount = node.rating ?: 0,
                            totalVotes = node.ratingAmount ?: 0,
                            isSpoiler = false,
                            tags = emptyList(),
                            createdAtEpochSeconds = node.createdAt.toLong(),
                            siteUrl = node.siteUrl,
                            mediaId = mappedMedia.anilistId,
                            mediaMalId = mappedMedia.malId,
                            mediaTitle = mappedMedia.title,
                            mediaCoverUrl = mappedMedia.coverUrl,
                            mediaOriginCode = mappedMedia.originCode,
                        )
                    }
                    .orEmpty()

                val similar = media.recommendations?.nodes
                    ?.mapNotNull { node ->
                        node?.mediaRecommendation?.discoveryMediaFragment?.toRecommendedMedia()
                    }
                    ?.distinctBy { it.anilistId }
                    .orEmpty()

                AniListDetailPayload(
                    media = mappedMedia,
                    reviews = reviews,
                    similarTitles = similar,
                )
            }
    }

    suspend fun getCommunityReviews(
        origin: ContentOrigin,
        page: Int,
        perPage: Int = 30,
    ): ReviewsPage {
        return publicClient
            .query(AniListDiscoveryReviewsQuery(page = page, perPage = perPage))
            .execute()
            .dataOrElse(
                errorLog = "AniList Discovery: Reviews feed failed",
                default = { ReviewsPage(emptyList(), hasNextPage = false, currentPage = page) },
            ) { data ->
                val pageData = data.Page
                val items = pageData?.reviews
                    ?.mapNotNull { review ->
                        if (review == null) return@mapNotNull null
                        val media = review.media ?: return@mapNotNull null
                        if (media.format == MediaFormat.NOVEL) return@mapNotNull null
                        if (!origin.matchesOriginCode(media.countryOfOrigin)) return@mapNotNull null

                        val title = media.title?.english?.takeIf { it.isNotBlank() }
                            ?: media.title?.userPreferred.orEmpty()
                        MediaReview(
                            id = "al_${review.id}",
                            source = ReviewSource.ANILIST,
                            authorName = review.user?.name.orEmpty().ifBlank { "AniList User" },
                            authorAvatarUrl = review.user?.avatar?.medium,
                            scoreOutOf10 = review.score?.takeIf { it > 0 }?.let { it / 10.0 },
                            summary = review.summary?.let(::cleanPlainText)?.takeIf { it.isNotBlank() },
                            body = cleanPlainText(review.body.orEmpty()),
                            helpfulCount = review.rating ?: 0,
                            totalVotes = review.ratingAmount ?: 0,
                            isSpoiler = false,
                            tags = emptyList(),
                            createdAtEpochSeconds = review.createdAt.toLong(),
                            siteUrl = review.siteUrl,
                            mediaId = media.id,
                            mediaMalId = media.idMal,
                            mediaTitle = title,
                            mediaCoverUrl = media.coverImage?.extraLarge ?: media.coverImage?.large,
                            mediaOriginCode = media.countryOfOrigin,
                        )
                    }
                    .orEmpty()

                ReviewsPage(
                    items = items,
                    hasNextPage = pageData?.pageInfo?.hasNextPage == true,
                    currentPage = pageData?.pageInfo?.currentPage ?: page,
                )
            }
    }

    suspend fun getMediaByMalIds(malIds: List<Int>): List<RecommendedMedia> {
        val uniqueIds = malIds.distinct().take(50)
        if (uniqueIds.isEmpty()) return emptyList()

        return publicClient
            .query(AniListDiscoveryByMalIdsQuery(malIds = Optional.present(uniqueIds)))
            .execute()
            .dataOrElse(
                errorLog = "AniList Discovery: Lookup by MAL IDs failed",
                default = { emptyList() },
            ) { data ->
                data.Page?.media
                    ?.mapNotNull { it?.discoveryMediaFragment?.toRecommendedMedia() }
                    .orEmpty()
            }
    }

    suspend fun getAnimeAdaptationsByMalIds(malIds: List<Int>): Map<Int, List<RecommendedMedia>> {
        val uniqueIds = malIds.distinct().take(50)
        if (uniqueIds.isEmpty()) return emptyMap()

        return publicClient
            .query(AniListAnimeAdaptationsByMalIdsQuery(malIds = Optional.present(uniqueIds)))
            .execute()
            .dataOrElse(
                errorLog = "AniList Discovery: Anime adaptation lookup failed",
                default = { emptyMap() },
            ) { data ->
                data.Page?.media
                    ?.mapNotNull { anime ->
                        val animeMalId = anime?.idMal ?: return@mapNotNull null
                        val adaptations = anime.relations?.edges
                            ?.mapNotNull { edge ->
                                val relation = edge?.relationType
                                if (relation != MediaRelation.SOURCE && relation != MediaRelation.ADAPTATION) {
                                    return@mapNotNull null
                                }
                                val node = edge.node ?: return@mapNotNull null
                                if (node.type != MediaType.MANGA ||
                                    node.discoveryMediaFragment.format == MediaFormat.NOVEL
                                ) {
                                    return@mapNotNull null
                                }
                                node.discoveryMediaFragment.toRecommendedMedia()
                            }
                            ?.distinctBy { it.anilistId }
                            .orEmpty()
                        if (adaptations.isEmpty()) null else animeMalId to adaptations
                    }
                    ?.toMap()
                    .orEmpty()
            }
    }

    suspend fun getUserMediaEntries(type: MediaType): List<UserMediaEntry> {
        val aniList = trackerManager.aniList
        if (!aniList.isLoggedIn) return emptyList()
        val userId = aniList.getUsername().toIntOrNull() ?: return emptyList()

        return authClient
            .query(AniListUserMediaListsQuery(userId = userId, type = type))
            .execute()
            .dataOrElse(
                errorLog = "AniList Discovery: Failed to fetch user $type list",
                default = { emptyList() },
            ) { data ->
                val isAnime = type == MediaType.ANIME
                data.MediaListCollection?.lists
                    ?.flatMap { group -> group?.entries.orEmpty() }
                    ?.mapNotNull { entry ->
                        val media = entry?.media ?: return@mapNotNull null
                        val title = media.title?.english?.takeIf { it.isNotBlank() }
                            ?: media.title?.userPreferred.orEmpty()

                        val seedRecs = if (!isAnime) {
                            media.recommendations?.nodes
                                ?.mapNotNull { node ->
                                    val rec = node?.mediaRecommendation?.discoveryMediaFragment
                                        ?.toRecommendedMedia()
                                        ?: return@mapNotNull null
                                    SeedRecommendationCandidate(
                                        media = rec,
                                        communityRating = node.rating ?: 1,
                                    )
                                }
                                .orEmpty()
                        } else {
                            emptyList()
                        }

                        // When the user loved an anime, capture its source manga/manhwa adaptation so
                        // Mehwa can recommend reading the original comic.
                        val adaptations = if (isAnime) {
                            media.relations?.edges
                                ?.mapNotNull { edge ->
                                    val relation = edge?.relationType
                                    if (relation != MediaRelation.SOURCE && relation != MediaRelation.ADAPTATION) {
                                        return@mapNotNull null
                                    }
                                    val node = edge.node ?: return@mapNotNull null
                                    if (node.type != MediaType.MANGA ||
                                        node.discoveryMediaFragment.format == MediaFormat.NOVEL
                                    ) {
                                        return@mapNotNull null
                                    }
                                    node.discoveryMediaFragment.toRecommendedMedia()
                                }
                                .orEmpty()
                        } else {
                            emptyList()
                        }

                        val nonSpoilerTags = media.tags
                            ?.filterNotNull()
                            ?.filter { it.isMediaSpoiler != true && (it.rank ?: 0) >= 60 }
                            ?.map { it.name }
                            .orEmpty()

                        UserMediaEntry(
                            anilistId = media.id,
                            malId = media.idMal,
                            title = title,
                            isAnime = isAnime,
                            status = mapAniListStatus(entry.status),
                            scoreOutOf100 = entry.score?.takeIf { it > 0.0 },
                            genres = media.genres?.filterNotNull().orEmpty(),
                            tags = nonSpoilerTags,
                            seedRecommendations = seedRecs,
                            crossMediaAdaptations = adaptations,
                        )
                    }
                    .orEmpty()
            }
    }

    private fun buildSortList(sort: RecommendationSort, hasSearchQuery: Boolean): List<MediaSort> {
        return when (sort) {
            RecommendationSort.BEST_MATCH -> if (hasSearchQuery) {
                listOf(MediaSort.SEARCH_MATCH, MediaSort.SCORE_DESC)
            } else {
                listOf(MediaSort.SCORE_DESC, MediaSort.POPULARITY_DESC)
            }
            RecommendationSort.TOP_RATED -> listOf(MediaSort.SCORE_DESC, MediaSort.POPULARITY_DESC)
            RecommendationSort.MOST_POPULAR -> listOf(MediaSort.POPULARITY_DESC, MediaSort.SCORE_DESC)
            RecommendationSort.TRENDING -> listOf(MediaSort.TRENDING_DESC, MediaSort.POPULARITY_DESC)
            RecommendationSort.MOST_FAVORITED -> listOf(MediaSort.FAVOURITES_DESC, MediaSort.SCORE_DESC)
            RecommendationSort.NEWEST -> listOf(MediaSort.START_DATE_DESC, MediaSort.POPULARITY_DESC)
        }
    }

    private fun mapAniListStatus(status: MediaListStatus?): UserListStatus = when (status) {
        MediaListStatus.CURRENT -> UserListStatus.CURRENT
        MediaListStatus.COMPLETED -> UserListStatus.COMPLETED
        MediaListStatus.PAUSED -> UserListStatus.PAUSED
        MediaListStatus.DROPPED -> UserListStatus.DROPPED
        MediaListStatus.PLANNING -> UserListStatus.PLANNING
        MediaListStatus.REPEATING -> UserListStatus.REPEATING
        else -> UserListStatus.CURRENT
    }

    private fun DiscoveryMediaFragment.toRecommendedMedia(): RecommendedMedia {
        val preferredTitle = title?.english?.takeIf { it.isNotBlank() }
            ?: title?.userPreferred?.takeIf { it.isNotBlank() }
            ?: title?.romaji.orEmpty()
        val romaji = title?.romaji?.takeIf { it.isNotBlank() && !it.equals(preferredTitle, ignoreCase = true) }

        val buckets = stats?.scoreDistribution
            ?.mapNotNull { item ->
                val s = item?.score ?: return@mapNotNull null
                val c = item.amount ?: return@mapNotNull null
                ScoreBucket(score = s, count = c)
            }
            .orEmpty()

        val accurateRating = RatingCalculator.calculateAccurateRating(
            anilistAverageScore = averageScore,
            anilistMeanScore = meanScore,
            scoreDistribution = buckets,
            malMeanScore = null,
            malScoredBy = null,
        )

        val visibleTags = tags
            ?.filterNotNull()
            ?.filter { it.isMediaSpoiler != true && it.isGeneralSpoiler != true && (it.rank ?: 0) >= 55 }
            ?.sortedByDescending { it.rank ?: 0 }
            ?.take(8)
            ?.map { it.name }
            .orEmpty()

        return RecommendedMedia(
            anilistId = id,
            malId = idMal,
            title = preferredTitle,
            romajiTitle = romaji,
            synonyms = synonyms?.filterNotNull().orEmpty(),
            coverUrl = coverImage?.extraLarge ?: coverImage?.large.orEmpty(),
            bannerUrl = bannerImage,
            originCode = countryOfOrigin,
            format = format?.rawValue,
            status = status?.rawValue,
            chapters = chapters,
            startYear = startDate?.year,
            genres = genres?.filterNotNull().orEmpty(),
            tags = visibleTags,
            description = cleanPlainText(description.orEmpty()),
            popularity = popularity ?: 0,
            favourites = favourites ?: 0,
            rating = accurateRating,
            siteUrl = siteUrl,
            malUrl = idMal?.let { "https://myanimelist.net/manga/$it" },
        )
    }

    private fun cleanPlainText(raw: String): String {
        if (raw.isBlank()) return ""
        val withoutHtml = Jsoup.parse(raw).wholeText()
        return withoutHtml
            .replace(ANILIST_SPOILER_TAG_REGEX, "[Spoiler]")
            .replace(ANILIST_IMAGE_TAG_REGEX, "")
            .replace(MARKDOWN_LINK_REGEX, "$1")
            .replace(EXCESSIVE_NEWLINES_REGEX, "\n\n")
            .trim()
    }

    companion object {
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private val ANILIST_SPOILER_TAG_REGEX = Regex("~!(.*?)!~", RegexOption.DOT_MATCHES_ALL)
        private val ANILIST_IMAGE_TAG_REGEX = Regex("img\\d*%?\\([^)]*\\)", RegexOption.IGNORE_CASE)
        private val MARKDOWN_LINK_REGEX = Regex("\\[([^\\]]+)]\\([^)]+\\)")
        private val EXCESSIVE_NEWLINES_REGEX = Regex("\\n{3,}")
    }
}

data class AniListDetailPayload(
    val media: RecommendedMedia,
    val reviews: List<MediaReview>,
    val similarTitles: List<RecommendedMedia>,
)
