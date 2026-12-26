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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import mihon.domain.recommendation.model.ConnectedAccounts
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.LocalReadEntry
import mihon.domain.recommendation.model.ReadSyncResult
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
    private val recommendationPreferences: RecommendationPreferences,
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
    private val personalizedCache = ConcurrentHashMap<String, CacheEntry<List<RecommendedMedia>>>()
    private val trackerReadEntries = MutableStateFlow<List<LocalReadEntry>>(emptyList())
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

    override fun observeReadEntries(): Flow<List<LocalReadEntry>> {
        return combine(
            recommendationPreferences.observeReadEntries(),
            trackerReadEntries,
        ) { localEntries, remoteEntries ->
            mergeReadEntries(localEntries, remoteEntries)
        }
    }

    override suspend fun markMediaRead(
        media: RecommendedMedia,
        status: UserListStatus,
        starRating: Double?,
    ): ReadSyncResult = coroutineScope {
        val normalizedRating = starRating
            ?.takeIf { it > 0.0 }
            ?.let { ((it * 2.0).roundToInt() / 2.0).coerceIn(0.5, 5.0) }

        val entry = LocalReadEntry(
            anilistId = media.anilistId,
            malId = media.malId,
            title = media.title,
            romajiTitle = media.romajiTitle,
            synonyms = media.synonyms,
            genres = media.genres,
            tags = media.tags,
            status = status,
            starRating = normalizedRating,
            updatedAtEpochMillis = System.currentTimeMillis(),
        )

        recommendationPreferences.upsertReadEntry(entry)
        personalizedCache.clear()
        detailsCache.remove(media.anilistId)
        cachedUserEntries = null

        val alScore100 = normalizedRating?.let { (it * 20.0).roundToInt() }
        val malScore10 = normalizedRating?.let { (it * 2.0).roundToInt() }

        val alSyncDeferred = async {
            if (trackerManager.aniList.isLoggedIn) {
                aniListDiscoveryApi.saveUserMediaEntry(
                    anilistId = media.anilistId,
                    status = status,
                    scoreOutOf100 = alScore100,
                )
            } else {
                null
            }
        }
        val malSyncDeferred = async {
            val malId = media.malId
            if (trackerManager.myAnimeList.isLoggedIn && malId != null) {
                myAnimeListDiscoveryApi.saveUserMangaEntry(
                    malId = malId,
                    status = status,
                    scoreOutOf10 = malScore10,
                )
            } else {
                null
            }
        }

        val alResult = alSyncDeferred.await()
        val malResult = malSyncDeferred.await()

        ReadSyncResult(
            savedLocally = true,
            syncedToAniList = alResult?.isSuccess == true,
            syncedToMyAnimeList = malResult?.isSuccess == true,
            aniListError = alResult?.exceptionOrNull()?.message,
            myAnimeListError = malResult?.exceptionOrNull()?.message,
        )
    }

    override suspend fun unmarkMediaRead(anilistId: Int) {
        recommendationPreferences.removeReadEntry(anilistId)
        trackerReadEntries.value = trackerReadEntries.value.filterNot { it.anilistId == anilistId }
        personalizedCache.clear()
        detailsCache.remove(anilistId)
        cachedUserEntries = null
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
        includeAlreadyRead: Boolean,
        forceRefresh: Boolean,
    ): List<RecommendedMedia> = coroutineScope {
        val cacheKey = "${origin.name}:$includeAlreadyRead"
        if (!forceRefresh) {
            personalizedCache[cacheKey]?.takeIf { it.isFresh() }?.let { cached ->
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

        val remoteUserEntries = userEntriesDeferred.await()
        val localReadEntries = recommendationPreferences.getReadEntries()
        val libraryManga = libraryDeferred.await()
        val localTracksByManga = localTracksDeferred.await()
        val libraryTitles = libraryManga.mapTo(mutableSetOf()) { it.manga.title }

        val localLibraryEntries = libraryManga.map { item ->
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

        val effectiveUserEntries = mergeLocalReadWithRemoteEntries(
            localReadEntries = localReadEntries,
            remoteEntries = remoteUserEntries,
            localLibraryEntries = localLibraryEntries,
        )
        val catalogCandidates = topCatalogDeferred.await()
            .distinctBy { it.anilistId }
            .map(::applyCachedMalScore)

        val ranked = RecommendationEngine.rankPersonalized(
            userEntries = effectiveUserEntries,
            catalogCandidates = catalogCandidates,
            originFilter = origin,
            excludedNormalizedTitles = libraryTitles,
            includeAlreadyRead = includeAlreadyRead,
            limit = 50,
        )

        personalizedCache[cacheKey] = CacheEntry(ranked)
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
        trackerReadEntries.value = combined
            .filter { !it.isAnime && it.status != UserListStatus.PLANNING }
            .map { entry ->
                val star = entry.scoreOutOf100
                    ?.takeIf { it > 0.0 }
                    ?.let { (((it / 20.0) * 2.0).roundToInt() / 2.0).coerceIn(0.5, 5.0) }
                LocalReadEntry(
                    anilistId = entry.anilistId ?: -(entry.malId ?: entry.title.hashCode()),
                    malId = entry.malId,
                    title = entry.title,
                    synonyms = entry.alternateTitles,
                    genres = entry.genres,
                    tags = entry.tags,
                    status = entry.status,
                    starRating = star,
                )
            }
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

    private fun mergeReadEntries(
        localEntries: List<LocalReadEntry>,
        remoteEntries: List<LocalReadEntry>,
    ): List<LocalReadEntry> {
        val result = localEntries.toMutableList()
        val seenAnilistIds = localEntries.mapTo(mutableSetOf()) { it.anilistId }
        val seenMalIds = localEntries.mapNotNullTo(mutableSetOf()) { it.malId }
        val seenTitles = localEntries.flatMap { entry ->
            listOfNotNull(entry.title, entry.romajiTitle) + entry.synonyms
        }.mapNotNullTo(mutableSetOf()) { normalizeTitle(it).takeIf(String::isNotEmpty) }

        for (remote in remoteEntries) {
            val matchesAl = remote.anilistId > 0 && remote.anilistId in seenAnilistIds
            val matchesMal = remote.malId != null && remote.malId in seenMalIds
            val remoteNormTitle = normalizeTitle(remote.title)
            val matchesTitle = remoteNormTitle.isNotEmpty() && remoteNormTitle in seenTitles
            if (!matchesAl && !matchesMal && !matchesTitle) {
                result += remote
                if (remote.anilistId > 0) seenAnilistIds += remote.anilistId
                remote.malId?.let { seenMalIds += it }
                if (remoteNormTitle.isNotEmpty()) seenTitles += remoteNormTitle
            }
        }
        return result
    }

    private fun mergeLocalReadWithRemoteEntries(
        localReadEntries: List<LocalReadEntry>,
        remoteEntries: List<UserMediaEntry>,
        localLibraryEntries: List<UserMediaEntry>,
    ): List<UserMediaEntry> {
        if (localReadEntries.isEmpty()) return remoteEntries + localLibraryEntries

        val localByAlId = localReadEntries.associateBy { it.anilistId }
        val localByMalId = localReadEntries.mapNotNull { e -> e.malId?.let { it to e } }.toMap()
        val localByTitle = mutableMapOf<String, LocalReadEntry>()
        localReadEntries.forEach { entry ->
            normalizeTitle(entry.title).takeIf { it.isNotEmpty() }?.let { localByTitle[it] = entry }
            entry.romajiTitle?.let { romaji ->
                normalizeTitle(romaji).takeIf { it.isNotEmpty() }?.let { key -> localByTitle[key] = entry }
            }
        }

        val matchedLocalIds = mutableSetOf<Int>()
        val mergedRemote = remoteEntries.map { remote ->
            if (remote.isAnime) return@map remote
            val override = remote.anilistId?.let { localByAlId[it] }
                ?: remote.malId?.let { localByMalId[it] }
                ?: localByTitle[normalizeTitle(remote.title)]
            if (override != null) {
                matchedLocalIds += override.anilistId
                remote.copy(
                    anilistId = remote.anilistId ?: override.anilistId,
                    malId = remote.malId ?: override.malId,
                    status = override.status,
                    scoreOutOf100 = override.starRating?.times(20.0) ?: remote.scoreOutOf100,
                    genres = (remote.genres + override.genres).distinct(),
                    tags = (remote.tags + override.tags).distinct(),
                )
            } else {
                remote
            }
        }

        val standaloneLocals = localReadEntries
            .filterNot { it.anilistId in matchedLocalIds }
            .map { entry ->
                UserMediaEntry(
                    anilistId = entry.anilistId,
                    malId = entry.malId,
                    title = entry.title,
                    alternateTitles = listOfNotNull(entry.romajiTitle) + entry.synonyms,
                    isAnime = false,
                    status = entry.status,
                    scoreOutOf100 = entry.starRating?.times(20.0),
                    genres = entry.genres,
                    tags = entry.tags,
                )
            }

        return standaloneLocals + mergedRemote + localLibraryEntries
    }

    private fun normalizeTitle(title: String): String {
        return title.lowercase().replace(NON_ALPHANUMERIC_REGEX, "")
    }

    companion object {
        private const val CACHE_TTL_MS = 15L * 60L * 1000L
        private const val MAX_MAL_SEED_LOOKUPS = 4
        private const val MAX_MAL_ANIME_ADAPTATION_LOOKUPS = 20
        private val NON_ALPHANUMERIC_REGEX = Regex("[^a-z0-9]")
    }
}
