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
import logcat.LogPriority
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
import mihon.graphql.anilist.AniListDiscoveryOriginReviewsQuery
import mihon.graphql.anilist.AniListDiscoveryReviewsQuery
import mihon.graphql.anilist.AniListSaveMediaEntryMutation
import mihon.graphql.anilist.AniListSeedRelationsBatchQuery
import mihon.graphql.anilist.AniListUserMediaListsQuery
import mihon.graphql.anilist.fragment.DiscoveryMediaCardFragment
import mihon.graphql.anilist.fragment.DiscoveryMediaFragment
import mihon.graphql.anilist.type.MediaFormat
import mihon.graphql.anilist.type.MediaListStatus
import mihon.graphql.anilist.type.MediaRelation
import mihon.graphql.anilist.type.MediaSort
import mihon.graphql.anilist.type.MediaType
import tachiyomi.core.common.util.system.logcat
import kotlin.time.Duration.Companion.minutes

/**
 * Queries AniList's GraphQL API for manga/manhwa/manhua discovery, score distributions,
 * community reviews, and 2-phase fast user manga + anime lists.
 */
@Inject
@SingleIn(AppScope::class)
class AniListDiscoveryApi(
    networkHelper: NetworkHelper,
    private val trackerManager: TrackerManager,
) {

    private val publicClient by lazy {
        val okHttp = networkHelper.client.newBuilder()
            .rateLimit(permits = 28, period = 1.minutes)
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
        perPage: Int = 30,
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
                    ?.mapNotNull { it?.discoveryMediaCardFragment?.toRecommendedMedia() }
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
                        val rawBody = node.body.orEmpty()
                        val hasSpoiler = ANILIST_SPOILER_TAG_REGEX.containsMatchIn(rawBody)
                        MediaReview(
                            id = "al_${node.id}",
                            source = ReviewSource.ANILIST,
                            authorName = node.user?.name.orEmpty().ifBlank { "AniList User" },
                            authorAvatarUrl = node.user?.avatar?.medium,
                            scoreOutOf10 = node.score?.takeIf { it > 0 }?.let { it / 10.0 },
                            summary = node.summary?.let(::cleanPlainText)?.takeIf { it.isNotBlank() },
                            body = cleanPlainText(rawBody),
                            helpfulCount = node.rating ?: 0,
                            totalVotes = node.ratingAmount ?: 0,
                            isSpoiler = hasSpoiler,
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
                        node?.mediaRecommendation?.discoveryMediaCardFragment?.toRecommendedMedia()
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
        perPage: Int = 25,
    ): ReviewsPage {
        // For Manhwa, Manhua, or Manga, query origin-filtered titles directly with their top reviews
        // so the user gets dozens of accurate reviews instead of discarding 90% of a JP-heavy global feed.
        if (origin != ContentOrigin.ALL) {
            return publicClient
                .query(
                    AniListDiscoveryOriginReviewsQuery(
                        page = page,
                        perPage = 16,
                        countryOfOrigin = Optional.presentIfNotNull(origin.countryCode),
                    ),
                )
                .execute()
                .dataOrElse(
                    errorLog = "AniList Discovery: Origin reviews failed for $origin",
                    default = { ReviewsPage(emptyList(), hasNextPage = false, currentPage = page) },
                ) { data ->
                    val pageData = data.Page
                    val reviews = pageData?.media
                        ?.flatMap { media ->
                            if (media == null) return@flatMap emptyList()
                            val title = media.title?.english?.takeIf { it.isNotBlank() }
                                ?: media.title?.userPreferred.orEmpty()
                            media.reviews?.nodes
                                ?.mapNotNull { review ->
                                    if (review == null) return@mapNotNull null
                                    val rawBody = review.body.orEmpty()
                                    val hasSpoiler = ANILIST_SPOILER_TAG_REGEX.containsMatchIn(rawBody)
                                    MediaReview(
                                        id = "al_${review.id}",
                                        source = ReviewSource.ANILIST,
                                        authorName = review.user?.name.orEmpty().ifBlank { "AniList User" },
                                        authorAvatarUrl = review.user?.avatar?.medium,
                                        scoreOutOf10 = review.score?.takeIf { it > 0 }?.let { it / 10.0 },
                                        summary = review.summary?.let(::cleanPlainText)?.takeIf { it.isNotBlank() },
                                        body = cleanPlainText(rawBody),
                                        helpfulCount = review.rating ?: 0,
                                        totalVotes = review.ratingAmount ?: 0,
                                        isSpoiler = hasSpoiler,
                                        tags = emptyList(),
                                        createdAtEpochSeconds = review.createdAt.toLong(),
                                        siteUrl = review.siteUrl,
                                        mediaId = media.id,
                                        mediaMalId = media.idMal,
                                        mediaTitle = title,
                                        mediaCoverUrl = media.coverImage?.large,
                                        mediaOriginCode = media.countryOfOrigin,
                                    )
                                }
                                .orEmpty()
                        }
                        ?.distinctBy { it.id }
                        ?.sortedByDescending { it.helpfulCount }
                        .orEmpty()

                    ReviewsPage(
                        items = reviews,
                        hasNextPage = pageData?.pageInfo?.hasNextPage == true,
                        currentPage = pageData?.pageInfo?.currentPage ?: page,
                    )
                }
        }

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

                        val title = media.title?.english?.takeIf { it.isNotBlank() }
                            ?: media.title?.userPreferred.orEmpty()
                        val rawBody = review.body.orEmpty()
                        val hasSpoiler = ANILIST_SPOILER_TAG_REGEX.containsMatchIn(rawBody)
                        MediaReview(
                            id = "al_${review.id}",
                            source = ReviewSource.ANILIST,
                            authorName = review.user?.name.orEmpty().ifBlank { "AniList User" },
                            authorAvatarUrl = review.user?.avatar?.medium,
                            scoreOutOf10 = review.score?.takeIf { it > 0 }?.let { it / 10.0 },
                            summary = review.summary?.let(::cleanPlainText)?.takeIf { it.isNotBlank() },
                            body = cleanPlainText(rawBody),
                            helpfulCount = review.rating ?: 0,
                            totalVotes = review.ratingAmount ?: 0,
                            isSpoiler = hasSpoiler,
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
                    ?.mapNotNull { it?.discoveryMediaCardFragment?.toRecommendedMedia() }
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
                                    node.discoveryMediaCardFragment.format == MediaFormat.NOVEL
                                ) {
                                    return@mapNotNull null
                                }
                                node.discoveryMediaCardFragment.toRecommendedMedia()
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

        val baseEntries = authClient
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

                        val nonSpoilerTags = media.tags
                            ?.filterNotNull()
                            ?.filter { it.isMediaSpoiler != true && (it.rank ?: 0) >= 60 }
                            ?.map { it.name }
                            .orEmpty()

                        UserMediaEntry(
                            anilistId = media.id,
                            malId = media.idMal,
                            title = title,
                            alternateTitles = media.synonyms?.filterNotNull().orEmpty(),
                            isAnime = isAnime,
                            status = mapAniListStatus(entry.status),
                            scoreOutOf100 = entry.score?.takeIf { it > 0.0 },
                            genres = media.genres?.filterNotNull().orEmpty(),
                            tags = nonSpoilerTags,
                        )
                    }
                    .orEmpty()
            }

        if (baseEntries.isEmpty()) return emptyList()

        // Phase 2: fetch recommendations/adaptations ONLY for the user's top-rated seed titles in one batch call.
        val topSeedIds = baseEntries
            .filter { it.status != UserListStatus.DROPPED && it.status != UserListStatus.PLANNING }
            .sortedWith(
                compareByDescending<UserMediaEntry> { it.scoreOutOf100 ?: 0.0 }
                    .thenBy { it.status.ordinal },
            )
            .mapNotNull { it.anilistId }
            .distinct()
            .take(MAX_ANILIST_SEED_BATCH)

        if (topSeedIds.isEmpty()) return baseEntries

        val relationsById = fetchSeedRelationsBatch(topSeedIds)
        return baseEntries.map { entry ->
            val extra = entry.anilistId?.let { relationsById[it] } ?: return@map entry
            entry.copy(
                seedRecommendations = extra.seedRecommendations,
                crossMediaAdaptations = extra.crossMediaAdaptations,
            )
        }
    }

    private suspend fun fetchSeedRelationsBatch(ids: List<Int>): Map<Int, SeedBatchData> {
        return publicClient
            .query(AniListSeedRelationsBatchQuery(ids = Optional.present(ids)))
            .execute()
            .dataOrElse(
                errorLog = "AniList Discovery: Seed batch lookup failed",
                default = { emptyMap() },
            ) { data ->
                data.Page?.media
                    ?.mapNotNull { media ->
                        if (media == null) return@mapNotNull null
                        val isAnime = media.type == MediaType.ANIME

                        val seedRecs = if (!isAnime) {
                            media.recommendations?.nodes
                                ?.mapNotNull { node ->
                                    val rec = node?.mediaRecommendation?.discoveryMediaCardFragment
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

                        val adaptations = if (isAnime) {
                            media.relations?.edges
                                ?.mapNotNull { edge ->
                                    val relation = edge?.relationType
                                    if (relation != MediaRelation.SOURCE && relation != MediaRelation.ADAPTATION) {
                                        return@mapNotNull null
                                    }
                                    val node = edge.node ?: return@mapNotNull null
                                    if (node.type != MediaType.MANGA ||
                                        node.discoveryMediaCardFragment.format == MediaFormat.NOVEL
                                    ) {
                                        return@mapNotNull null
                                    }
                                    node.discoveryMediaCardFragment.toRecommendedMedia()
                                }
                                ?.distinctBy { it.anilistId }
                                .orEmpty()
                        } else {
                            emptyList()
                        }

                        media.id to SeedBatchData(
                            seedRecommendations = seedRecs,
                            crossMediaAdaptations = adaptations,
                        )
                    }
                    ?.toMap()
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

    suspend fun saveUserMediaEntry(
        anilistId: Int,
        status: UserListStatus,
        scoreOutOf100: Int?,
    ): Result<Unit> {
        if (!trackerManager.aniList.isLoggedIn) {
            return Result.failure(IllegalStateException("AniList not connected"))
        }

        return runCatching {
            val response = authClient
                .mutation(
                    AniListSaveMediaEntryMutation(
                        mediaId = anilistId,
                        status = status.toAniListStatus(),
                        scoreRaw = Optional.presentIfNotNull(scoreOutOf100?.coerceIn(0, 100)),
                    ),
                )
                .execute()

            if (response.exception != null) {
                throw response.exception!!
            }
            if (response.hasErrors()) {
                val msg = response.errors?.firstOrNull()?.message ?: "AniList GraphQL error"
                throw IllegalStateException(msg)
            }
            if (response.data?.SaveMediaListEntry?.id == null) {
                throw IllegalStateException("AniList did not return saved entry")
            }
        }.onFailure {
            logcat(LogPriority.WARN, it) { "AniList Discovery: Failed to save entry for mediaId=$anilistId" }
        }
    }

    private fun UserListStatus.toAniListStatus(): MediaListStatus = when (this) {
        UserListStatus.CURRENT -> MediaListStatus.CURRENT
        UserListStatus.COMPLETED -> MediaListStatus.COMPLETED
        UserListStatus.PAUSED -> MediaListStatus.PAUSED
        UserListStatus.DROPPED -> MediaListStatus.DROPPED
        UserListStatus.PLANNING -> MediaListStatus.PLANNING
        UserListStatus.REPEATING -> MediaListStatus.REPEATING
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

    private fun DiscoveryMediaCardFragment.toRecommendedMedia(): RecommendedMedia {
        val preferredTitle = title?.english?.takeIf { it.isNotBlank() }
            ?: title?.userPreferred?.takeIf { it.isNotBlank() }
            ?: title?.romaji.orEmpty()
        val romaji = title?.romaji?.takeIf { it.isNotBlank() && !it.equals(preferredTitle, ignoreCase = true) }

        val accurateRating = RatingCalculator.calculateAccurateRating(
            anilistAverageScore = averageScore,
            anilistMeanScore = meanScore,
            scoreDistribution = emptyList(),
            malMeanScore = null,
            malScoredBy = null,
            anilistPopularity = popularity,
        )

        return RecommendedMedia(
            anilistId = id,
            malId = idMal,
            title = preferredTitle,
            romajiTitle = romaji,
            synonyms = synonyms?.filterNotNull().orEmpty(),
            coverUrl = coverImage?.large.orEmpty(),
            bannerUrl = null,
            originCode = countryOfOrigin,
            format = format?.rawValue,
            status = status?.rawValue,
            chapters = chapters,
            startYear = startDate?.year,
            genres = genres?.filterNotNull().orEmpty(),
            tags = emptyList(),
            description = cleanPlainText(description.orEmpty()),
            popularity = popularity ?: 0,
            favourites = favourites ?: 0,
            rating = accurateRating,
            siteUrl = siteUrl,
            malUrl = idMal?.let { "https://myanimelist.net/manga/$it" },
        )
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
            anilistPopularity = popularity,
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
        return raw
            .replace(HTML_BR_REGEX, "\n")
            .replace(HTML_TAG_REGEX, "")
            .replace(ANILIST_SPOILER_TAG_REGEX, "[Spoiler]")
            .replace(ANILIST_IMAGE_TAG_REGEX, "")
            .replace(ANILIST_CENTER_TAG_REGEX, "")
            .replace(MARKDOWN_LINK_REGEX, "$1")
            .replace(MARKDOWN_HEADING_REGEX, "")
            .replace(MARKDOWN_EMPHASIS_REGEX, "")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace(EXCESSIVE_NEWLINES_REGEX, "\n\n")
            .trim()
    }

    private data class SeedBatchData(
        val seedRecommendations: List<SeedRecommendationCandidate>,
        val crossMediaAdaptations: List<RecommendedMedia>,
    )

    companion object {
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private const val MAX_ANILIST_SEED_BATCH = 12
        private val HTML_BR_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val ANILIST_SPOILER_TAG_REGEX = Regex("~!(.*?)!~", RegexOption.DOT_MATCHES_ALL)
        private val ANILIST_IMAGE_TAG_REGEX = Regex("img\\d*%?\\([^)]*\\)", RegexOption.IGNORE_CASE)
        private val ANILIST_CENTER_TAG_REGEX = Regex("~~~")
        private val MARKDOWN_LINK_REGEX = Regex("\\[([^\\]]+)]\\([^)]+\\)")
        private val MARKDOWN_HEADING_REGEX = Regex("(?m)^#{1,6}\\s+")
        private val MARKDOWN_EMPHASIS_REGEX = Regex("(___|\\*\\*|__|~~)")
        private val EXCESSIVE_NEWLINES_REGEX = Regex("\\n{3,}")
    }
}

data class AniListDetailPayload(
    val media: RecommendedMedia,
    val reviews: List<MediaReview>,
    val similarTitles: List<RecommendedMedia>,
)
