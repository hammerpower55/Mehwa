package mihon.data.recommendation

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import mihon.domain.recommendation.model.ConnectedAccounts
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.RecommendationPage
import mihon.domain.recommendation.model.RecommendationSort
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.RecommendedMediaDetails
import mihon.domain.recommendation.model.ReviewsPage
import mihon.domain.recommendation.model.SeedRecommendationCandidate
import mihon.domain.recommendation.model.UserListStatus
import mihon.domain.recommendation.model.UserMediaEntry
import mihon.domain.recommendation.repository.RecommendationRepository
import mihon.domain.recommendation.service.RatingCalculator
import mihon.domain.recommendation.service.RecommendationEngine
import mihon.graphql.anilist.type.MediaType
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.track.interactor.GetTracksPerManga
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class RecommendationRepositoryImpl(
    private val trackerManager: TrackerManager,
    private val aniListDiscoveryApi: AniListDiscoveryApi,
    private val myAnimeListDiscoveryApi: MyAnimeListDiscoveryApi,
    private val jikanDiscoveryApi: JikanDiscoveryApi,
    private val getLibraryManga: GetLibraryManga,
    private val getTracksPerManga: GetTracksPerManga,
) : RecommendationRepository {

    private data class CacheEntry<T>(
        val value: T,
        val timestampMs: Long = System.currentTimeMillis(),
    ) {
        fun isFresh(): Boolean = (System.currentTimeMillis() - timestampMs) < CACHE_TTL_MS
    }

    private val malScoreCache = ConcurrentHashMap<Int, JikanMangaScore>()
    private val browseCache = ConcurrentHashMap<String, CacheEntry<RecommendationPage>>()
    private val reviewsCache = ConcurrentHashMap<String, CacheEntry<ReviewsPage>>()
    private val detailsCache = ConcurrentHashMap<Int, CacheEntry<RecommendedMediaDetails>>()
    private val personalizedCache = ConcurrentHashMap<ContentOrigin, CacheEntry<List<RecommendedMedia>>>()
    private var cachedUserEntries: CacheEntry<List<UserMediaEntry>>? = null

    override fun observeConnectedAccounts(): Flow<ConnectedAccounts> {
        return combine(
            trackerManager.aniList.isLoggedInFlow,
            trackerManager.myAnimeList.isLoggedInFlow,
        ) { alLoggedIn, malLoggedIn ->
            ConnectedAccounts(
                aniListConnected = alLoggedIn,
                aniListUsername = if (alLoggedIn) {
                    trackerManager.aniList.getDisplayUsername().takeIf { it.isNotBlank() }
                } else {
                    null
                },
                myAnimeListConnected = malLoggedIn,
                myAnimeListUsername = if (malLoggedIn) {
                    trackerManager.myAnimeList.getDisplayUsername().takeIf { it.isNotBlank() }
                } else {
                    null
                },
            )
        }
    }

    override suspend fun browseCatalog(
        origin: ContentOrigin,
        sort: RecommendationSort,
        query: String?,
        genre: String?,
        page: Int,
    ): RecommendationPage {
        val normalizedQuery = query?.trim().orEmpty()
        val normalizedGenre = genre?.trim().orEmpty()
        val cacheKey = "${origin.name}:${sort.name}:$normalizedQuery:$normalizedGenre:$page"

        browseCache[cacheKey]?.takeIf { it.isFresh() }?.let { cached ->
            return cached.value.copy(items = cached.value.items.map(::applyCachedMalScore))
        }

        val rawPage = aniListDiscoveryApi.browseCatalog(
            origin = origin,
            sort = sort,
            query = normalizedQuery.takeIf { it.isNotEmpty() },
            genre = normalizedGenre.takeIf { it.isNotEmpty() },
            page = page,
            perPage = 35,
        )
        val enrichedPage = rawPage.copy(
            items = rawPage.items.map(::applyCachedMalScore),
        )
        if (enrichedPage.items.isNotEmpty()) {
            browseCache[cacheKey] = CacheEntry(enrichedPage)
        }
        return enrichedPage
    }

    override suspend fun getPersonalizedRecommendations(
        origin: ContentOrigin,
        forceRefresh: Boolean,
    ): List<RecommendedMedia> = coroutineScope {
        if (!forceRefresh) {
            personalizedCache[origin]?.takeIf { it.isFresh() }?.let { cached ->
                return@coroutineScope cached.value.map(::applyCachedMalScore)
            }
        } else {
            cachedUserEntries = null
            personalizedCache.clear()
        }

        val userEntriesDeferred = async { loadCombinedUserEntries() }
        // Single fast lightweight catalog request instead of 3 redundant heavy calls.
        val topCatalogDeferred = async {
            browseCatalog(
                origin = origin,
                sort = RecommendationSort.TOP_RATED,
                query = null,
                genre = null,
                page = 1,
            ).items
        }
        val libraryDeferred = async { runCatching { getLibraryManga.await() }.getOrDefault(emptyList()) }
        val localTracksDeferred = async { runCatching { getTracksPerManga.await() }.getOrDefault(emptyMap()) }

        val userEntries = userEntriesDeferred.await()
        val libraryManga = libraryDeferred.await()
        val localTracksByManga = localTracksDeferred.await()
        val libraryTitles = libraryManga.mapTo(mutableSetOf()) { it.manga.title }

        val localEntries = libraryManga.map { item ->
            val tracks = localTracksByManga[item.id].orEmpty()
            val avgScore100 = tracks
                .mapNotNull { track ->
                    if (track.score <= 0.0) return@mapNotNull null
                    trackerManager.get(track.trackerId)?.get10PointScore(track)?.times(10.0)
                }
                .takeIf { it.isNotEmpty() }
                ?.average()

            val alTrackId = tracks.firstOrNull { it.trackerId == trackerManager.aniList.id }?.remoteId?.toInt()
            val malTrackId = tracks.firstOrNull { it.trackerId == trackerManager.myAnimeList.id }?.remoteId?.toInt()

            UserMediaEntry(
                anilistId = alTrackId,
                malId = malTrackId,
                title = item.manga.title,
                isAnime = false,
                status = if (item.hasStarted) UserListStatus.CURRENT else UserListStatus.PLANNING,
                scoreOutOf100 = avgScore100,
                genres = item.manga.genre.orEmpty(),
                tags = emptyList(),
            )
        }

        val effectiveUserEntries = userEntries + localEntries
        val catalogCandidates = topCatalogDeferred.await()
            .distinctBy { it.anilistId }
            .map(::applyCachedMalScore)

        val ranked = RecommendationEngine.rankPersonalized(
            userEntries = effectiveUserEntries,
            catalogCandidates = catalogCandidates,
            originFilter = origin,
            excludedNormalizedTitles = libraryTitles,
            limit = 50,
        )

        personalizedCache[origin] = CacheEntry(ranked)
        ranked
    }

    override suspend fun getCommunityReviews(
        origin: ContentOrigin,
        page: Int,
    ): ReviewsPage {
        val cacheKey = "${origin.name}:$page"
        reviewsCache[cacheKey]?.takeIf { it.isFresh() }?.let { return it.value }

        val result = aniListDiscoveryApi.getCommunityReviews(origin = origin, page = page)
        if (result.items.isNotEmpty()) {
            reviewsCache[cacheKey] = CacheEntry(result)
        }
        return result
    }

    override suspend fun getMediaDetails(
        anilistId: Int,
        malId: Int?,
        seedMedia: RecommendedMedia?,
    ): RecommendedMediaDetails {
        var latest: RecommendedMediaDetails? = null
        observeMediaDetails(anilistId, malId, seedMedia).collect { latest = it }
        return latest ?: throw IllegalStateException("Could not load details for media $anilistId")
    }

    override fun observeMediaDetails(
        anilistId: Int,
        malId: Int?,
        seedMedia: RecommendedMedia?,
    ): Flow<RecommendedMediaDetails> = flow {
        detailsCache[anilistId]?.takeIf { it.isFresh() }?.let { cached ->
            val withSeed = cached.value.copy(
                media = cached.value.media.copy(
                    matchPercent = seedMedia?.matchPercent ?: cached.value.media.matchPercent,
                    matchReasons = seedMedia?.matchReasons?.ifEmpty { cached.value.media.matchReasons }
                        ?: cached.value.media.matchReasons,
                ),
            )
            emit(withSeed)
            return@flow
        }

        // Phase 1: load AniList details immediately (~350ms) and render without waiting for Jikan.
        val anilistPayload = aniListDiscoveryApi.getMediaDetails(anilistId)
        val baseMedia = anilistPayload?.media
            ?: seedMedia
            ?: throw IllegalStateException("Could not load details for media $anilistId")

        val initialMedia = applyCachedMalScore(baseMedia).copy(
            matchPercent = seedMedia?.matchPercent ?: baseMedia.matchPercent,
            matchReasons = seedMedia?.matchReasons?.ifEmpty { baseMedia.matchReasons } ?: baseMedia.matchReasons,
        )

        val initialDetails = RecommendedMediaDetails(
            media = initialMedia,
            reviews = anilistPayload?.reviews.orEmpty().sortedByDescending { it.helpfulCount },
            similarTitles = anilistPayload?.similarTitles.orEmpty().map(::applyCachedMalScore),
            isMalEnriched = initialMedia.rating.malRating != null,
        )
        emit(initialDetails)

        // Phase 2: enrich asynchronously with MyAnimeList score + Jikan MAL reviews.
        val effectiveMalId = malId ?: baseMedia.malId
        if (effectiveMalId == null) {
            detailsCache[anilistId] = CacheEntry(initialDetails)
            return@flow
        }

        val enriched = coroutineScope {
            val malScoreDeferred = async { fetchAndCacheMalScore(effectiveMalId) }
            val malReviewsDeferred = async { jikanDiscoveryApi.getMangaReviews(effectiveMalId) }

            val malScore = malScoreDeferred.await()
            val malReviews = malReviewsDeferred.await()

            val enrichedRating = RatingCalculator.calculateAccurateRating(
                anilistAverageScore = baseMedia.rating.anilistRating?.let { (it.scoreOutOf10 * 10.0).roundToInt() },
                anilistMeanScore = null,
                scoreDistribution = baseMedia.rating.scoreDistribution,
                malMeanScore = malScore?.score,
                malScoredBy = malScore?.scoredBy,
                anilistPopularity = baseMedia.popularity,
            )

            val combinedReviews = (anilistPayload?.reviews.orEmpty() + malReviews)
                .distinctBy { it.id }
                .sortedByDescending { it.helpfulCount }

            initialDetails.copy(
                media = initialMedia.copy(rating = enrichedRating),
                reviews = combinedReviews,
                isMalEnriched = malScore?.score != null,
            )
        }

        detailsCache[anilistId] = CacheEntry(enriched)
        emit(enriched)
    }

    private suspend fun loadCombinedUserEntries(): List<UserMediaEntry> = coroutineScope {
        cachedUserEntries?.takeIf { it.isFresh() }?.let { return@coroutineScope it.value }

        val alMangaDeferred = async {
            if (trackerManager.aniList.isLoggedIn) {
                aniListDiscoveryApi.getUserMediaEntries(MediaType.MANGA)
            } else {
                emptyList()
            }
        }
        val alAnimeDeferred = async {
            if (trackerManager.aniList.isLoggedIn) {
                aniListDiscoveryApi.getUserMediaEntries(MediaType.ANIME)
            } else {
                emptyList()
            }
        }
        val malMangaDeferred = async {
            if (trackerManager.myAnimeList.isLoggedIn) {
                myAnimeListDiscoveryApi.getUserMangaList()
            } else {
                emptyList()
            }
        }
        val malAnimeDeferred = async {
            if (trackerManager.myAnimeList.isLoggedIn) {
                myAnimeListDiscoveryApi.getUserAnimeList()
            } else {
                emptyList()
            }
        }

        val alEntries = alMangaDeferred.await() + alAnimeDeferred.await()
        val malMangaEntries = malMangaDeferred.await()
        val malAnimeEntries = malAnimeDeferred.await()

        val malEnrichedMangaDeferred = async { enrichMalTopSeedsWithRecommendations(malMangaEntries) }
        val malEnrichedAnimeDeferred = async { enrichMalTopAnimeWithSourceAdaptations(malAnimeEntries) }

        val combined = alEntries + malEnrichedMangaDeferred.await() + malEnrichedAnimeDeferred.await()
        cachedUserEntries = CacheEntry(combined)
        combined
    }

    private suspend fun enrichMalTopSeedsWithRecommendations(
        malMangaEntries: List<MalUserListEntry>,
    ): List<UserMediaEntry> = coroutineScope {
        if (malMangaEntries.isEmpty()) return@coroutineScope emptyList()

        val topSeeds = malMangaEntries
            .filter { it.status != UserListStatus.DROPPED && it.status != UserListStatus.PLANNING }
            .sortedWith(
                compareByDescending<MalUserListEntry> { it.scoreOutOf100 ?: 0.0 }
                    .thenBy { it.status.ordinal },
            )
            .take(MAX_MAL_SEED_LOOKUPS)

        val seedRecPairsByMalId = topSeeds.map { seed ->
            async {
                val detail = myAnimeListDiscoveryApi.getMangaDetailsWithRecommendations(seed.malId)
                val pairs = detail?.recommendationIds?.take(6).orEmpty()
                seed.malId to pairs
            }
        }.awaitAll().toMap()

        val allRecommendedMalIds = seedRecPairsByMalId.values
            .flatten()
            .map { it.first }
            .distinct()
            .take(40)

        val resolvedByMalId = aniListDiscoveryApi.getMediaByMalIds(allRecommendedMalIds)
            .mapNotNull { media -> media.malId?.let { it to media } }
            .toMap()

        malMangaEntries.map { entry ->
            val recCandidates = seedRecPairsByMalId[entry.malId]
                .orEmpty()
                .mapNotNull { (recMalId, votes) ->
                    val media = resolvedByMalId[recMalId] ?: return@mapNotNull null
                    SeedRecommendationCandidate(media = media, communityRating = votes.coerceAtLeast(1))
                }

            UserMediaEntry(
                anilistId = null,
                malId = entry.malId,
                title = entry.title,
                isAnime = false,
                status = entry.status,
                scoreOutOf100 = entry.scoreOutOf100,
                genres = entry.genres,
                tags = emptyList(),
                seedRecommendations = recCandidates,
            )
        }
    }

    private suspend fun enrichMalTopAnimeWithSourceAdaptations(
        malAnimeEntries: List<MalUserListEntry>,
    ): List<UserMediaEntry> {
        if (malAnimeEntries.isEmpty()) return emptyList()

        val topAnimeIds = malAnimeEntries
            .filter { it.status != UserListStatus.DROPPED && it.status != UserListStatus.PLANNING }
            .sortedByDescending { it.scoreOutOf100 ?: 0.0 }
            .take(MAX_MAL_ANIME_ADAPTATION_LOOKUPS)
            .map { it.malId }

        val adaptationsByMalId = aniListDiscoveryApi.getAnimeAdaptationsByMalIds(topAnimeIds)

        return malAnimeEntries.map { entry ->
            UserMediaEntry(
                anilistId = null,
                malId = entry.malId,
                title = entry.title,
                isAnime = true,
                status = entry.status,
                scoreOutOf100 = entry.scoreOutOf100,
                genres = entry.genres,
                tags = emptyList(),
                crossMediaAdaptations = adaptationsByMalId[entry.malId].orEmpty(),
            )
        }
    }

    private suspend fun fetchAndCacheMalScore(malId: Int): JikanMangaScore? {
        malScoreCache[malId]?.let { return it }

        val officialMal = if (trackerManager.myAnimeList.isLoggedIn) {
            myAnimeListDiscoveryApi.getMangaDetailsWithRecommendations(malId)?.let { detail ->
                JikanMangaScore(
                    malId = detail.malId,
                    score = detail.meanScore,
                    scoredBy = detail.numScoringUsers,
                    url = "https://myanimelist.net/manga/${detail.malId}",
                )
            }
        } else {
            null
        }

        val resolved = officialMal ?: jikanDiscoveryApi.getMangaScore(malId)
        if (resolved != null) {
            malScoreCache[malId] = resolved
        }
        return resolved
    }

    private fun applyCachedMalScore(media: RecommendedMedia): RecommendedMedia {
        val malId = media.malId ?: return media
        val cached = malScoreCache[malId] ?: return media
        if (cached.score == null) return media

        val updated = RatingCalculator.calculateAccurateRating(
            anilistAverageScore = media.rating.anilistRating?.let { (it.scoreOutOf10 * 10.0).roundToInt() },
            anilistMeanScore = null,
            scoreDistribution = media.rating.scoreDistribution,
            malMeanScore = cached.score,
            malScoredBy = cached.scoredBy,
            anilistPopularity = media.popularity,
        )
        return media.copy(rating = updated)
    }

    companion object {
        private const val CACHE_TTL_MS = 15L * 60L * 1000L
        private const val MAX_MAL_SEED_LOOKUPS = 4
        private const val MAX_MAL_ANIME_ADAPTATION_LOOKUPS = 20
    }
}
