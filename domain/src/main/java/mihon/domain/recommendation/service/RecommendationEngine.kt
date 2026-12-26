package mihon.domain.recommendation.service

import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.UserListStatus
import mihon.domain.recommendation.model.UserMediaEntry
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Ranks personalized manga and manhwa recommendations from the user's combined reading and watching
 * history (AniList, MyAnimeList, and local library).
 *
 * Uses Bayesian-smoothed per-genre and per-tag mean affinity (so quality of enjoyment outweighs raw
 * volume), multi-seed consensus boosting across independently recommending favorites, cross-media
 * anime-to-source adaptation matching, alternative-title deduplication, and planning-backlog boosts.
 */
object RecommendationEngine {

    private const val ANIME_TASTE_WEIGHT = 0.75
    private const val MANGA_TASTE_WEIGHT = 1.0
    private const val AFFINITY_PRIOR_STRENGTH = 2.0
    private const val MAX_REASONS_PER_ITEM = 2

    private data class AffinityAccumulator(
        var weightedSum: Double = 0.0,
        var count: Double = 0.0,
    ) {
        fun smoothedAffinity(): Double {
            if (count <= 0.0) return 0.0
            return (weightedSum / (count + AFFINITY_PRIOR_STRENGTH)).coerceIn(-1.0, 1.0)
        }
    }

    private data class SeedHit(
        val seedKey: String,
        val seedTitle: String,
        val signal: Double,
        val reason: String,
        val isAdaptation: Boolean,
    )

    fun rankPersonalized(
        userEntries: List<UserMediaEntry>,
        catalogCandidates: List<RecommendedMedia>,
        originFilter: ContentOrigin,
        excludedNormalizedTitles: Set<String> = emptySet(),
        includeAlreadyRead: Boolean = false,
        limit: Int = 50,
    ): List<RecommendedMedia> {
        val consumedByAnilistId = mutableMapOf<Int, UserMediaEntry>()
        val consumedByMalId = mutableMapOf<Int, UserMediaEntry>()
        val consumedByTitle = mutableMapOf<String, UserMediaEntry>()
        val excludedLibraryTitles = excludedNormalizedTitles
            .map { normalizeTitle(it) }
            .filter { it.isNotEmpty() }
            .toMutableSet()

        val planningAnilistIds = mutableSetOf<Int>()
        val planningMalIds = mutableSetOf<Int>()

        val genreAccumulators = mutableMapOf<String, AffinityAccumulator>()
        val tagAccumulators = mutableMapOf<String, AffinityAccumulator>()
        val candidateMap = linkedMapOf<Int, RecommendedMedia>()
        val seedHitsByAnilistId = mutableMapOf<Int, MutableList<SeedHit>>()

        // Deduplicate user entries across AniList + MAL so a title tracked on both platforms
        // doesn't double-count its taste weight or emit duplicate seed reasons.
        val deduplicatedEntries = mergeDuplicateUserEntries(userEntries)

        for (entry in deduplicatedEntries) {
            if (!entry.isAnime) {
                if (entry.status == UserListStatus.PLANNING) {
                    entry.anilistId?.let { planningAnilistIds += it }
                    entry.malId?.let { planningMalIds += it }
                } else {
                    entry.anilistId?.let { consumedByAnilistId[it] = entry }
                    entry.malId?.let { consumedByMalId[it] = entry }
                    addNormalizedTitleEntries(consumedByTitle, entry)
                }
            }

            val entryWeight = computeEntryPreferenceWeight(entry)
            if (entryWeight == 0.0) continue

            val mediaMultiplier = if (entry.isAnime) ANIME_TASTE_WEIGHT else MANGA_TASTE_WEIGHT
            val weighted = entryWeight * mediaMultiplier

            for (genre in entry.genres) {
                val key = genre.trim().lowercase()
                if (key.isNotEmpty()) {
                    val acc = genreAccumulators.getOrPut(key) { AffinityAccumulator() }
                    acc.weightedSum += weighted
                    acc.count += mediaMultiplier
                }
            }
            for (tag in entry.tags) {
                val key = tag.trim().lowercase()
                if (key.isNotEmpty()) {
                    val acc = tagAccumulators.getOrPut(key) { AffinityAccumulator() }
                    acc.weightedSum += weighted
                    acc.count += mediaMultiplier
                }
            }

            if (entryWeight > 0.0) {
                val seedKey = "${if (entry.isAnime) "A" else "M"}:${normalizeTitle(entry.title)}"

                for (seed in entry.seedRecommendations) {
                    val rec = seed.media
                    if (!originFilter.matchesOriginCode(rec.originCode)) continue
                    candidateMap.putIfAbsent(rec.anilistId, rec)

                    val communityFactor = 1.0 + ln(seed.communityRating.coerceAtLeast(1).toDouble() + 1.0)
                    val signal = entryWeight * mediaMultiplier * communityFactor * 2.2
                    seedHitsByAnilistId.getOrPut(rec.anilistId) { mutableListOf() }.add(
                        SeedHit(
                            seedKey = seedKey,
                            seedTitle = entry.title,
                            signal = signal,
                            reason = buildSeedReason(entry),
                            isAdaptation = false,
                        ),
                    )
                }

                for (adaptation in entry.crossMediaAdaptations) {
                    if (!originFilter.matchesOriginCode(adaptation.originCode)) continue
                    candidateMap.putIfAbsent(adaptation.anilistId, adaptation)

                    val signal = entryWeight * 3.8
                    seedHitsByAnilistId.getOrPut(adaptation.anilistId) { mutableListOf() }.add(
                        SeedHit(
                            seedKey = seedKey,
                            seedTitle = entry.title,
                            signal = signal,
                            reason = buildAdaptationReason(entry),
                            isAdaptation = true,
                        ),
                    )
                }
            }
        }

        for (candidate in catalogCandidates) {
            if (!originFilter.matchesOriginCode(candidate.originCode)) continue
            candidateMap.putIfAbsent(candidate.anilistId, candidate)
        }

        val genreAffinity = genreAccumulators.mapValues { it.value.smoothedAffinity() }
        val tagAffinity = tagAccumulators.mapValues { it.value.smoothedAffinity() }
        val hasPersonalSignals = deduplicatedEntries.any { computeEntryPreferenceWeight(it) != 0.0 }

        return candidateMap.values
            .mapNotNull { candidate ->
                val matchedConsumed = findConsumedEntry(
                    candidate = candidate,
                    consumedByAnilistId = consumedByAnilistId,
                    consumedByMalId = consumedByMalId,
                    consumedByTitle = consumedByTitle,
                )
                val isExcludedByLibrary = isTitleInSet(candidate, excludedLibraryTitles)
                val isAlreadyRead = matchedConsumed != null || isExcludedByLibrary
                if (!includeAlreadyRead && isAlreadyRead) {
                    return@mapNotNull null
                }

                val hits = seedHitsByAnilistId[candidate.anilistId].orEmpty()
                val uniqueSeedHits = hits
                    .groupBy { it.seedKey }
                    .values
                    .map { group -> group.maxBy { it.signal } }

                val rawDirectSignal = uniqueSeedHits.sumOf { it.signal }
                val consensusMultiplier = if (uniqueSeedHits.size > 1) {
                    min(1.75, 1.0 + 0.25 * (uniqueSeedHits.size - 1))
                } else {
                    1.0
                }
                val directSignal = rawDirectSignal * consensusMultiplier
                val directNormalized = (directSignal / (directSignal + 6.0)).coerceIn(0.0, 1.0)

                val genreScore = if (candidate.genres.isEmpty()) {
                    0.0
                } else {
                    candidate.genres
                        .map { genre -> genreAffinity[genre.trim().lowercase()] ?: 0.0 }
                        .average()
                        .coerceIn(-1.0, 1.0)
                }

                val tagScore = if (candidate.tags.isEmpty()) {
                    0.0
                } else {
                    candidate.tags
                        .map { tag -> tagAffinity[tag.trim().lowercase()] ?: 0.0 }
                        .average()
                        .coerceIn(-1.0, 1.0)
                }

                val tasteScore = when {
                    candidate.genres.isNotEmpty() && candidate.tags.isNotEmpty() -> {
                        ((genreScore * 0.65) + (tagScore * 0.35)).coerceIn(-1.0, 1.0)
                    }
                    candidate.genres.isNotEmpty() -> genreScore
                    else -> tagScore
                }
                val tasteNormalized = ((tasteScore + 1.0) / 2.0).coerceIn(0.0, 1.0)

                val qualityNormalized = (candidate.rating.scoreOutOf10 / 10.0).coerceIn(0.0, 1.0)
                val isOnPlanningList = candidate.anilistId in planningAnilistIds ||
                    (candidate.malId != null && candidate.malId in planningMalIds)
                val planningBoost = if (isOnPlanningList) 0.06 else 0.0

                val composite = if (!hasPersonalSignals) {
                    (qualityNormalized + planningBoost).coerceIn(0.0, 1.0)
                } else {
                    (
                        (directNormalized * 0.46) +
                            (tasteNormalized * 0.29) +
                            (qualityNormalized * 0.25) +
                            planningBoost
                        ).coerceIn(0.0, 1.0)
                }

                val matchPercent = (composite * 100.0).roundToInt().coerceIn(1, 99)

                val reasons = buildReasons(
                    candidate = candidate,
                    uniqueSeedHits = uniqueSeedHits,
                    genreAffinity = genreAffinity,
                    isOnPlanningList = isOnPlanningList,
                )

                val userStarRating = matchedConsumed?.scoreOutOf100
                    ?.takeIf { it > 0.0 }
                    ?.let { (((it / 20.0) * 2.0).roundToInt() / 2.0).coerceIn(0.5, 5.0) }

                composite to candidate.copy(
                    matchPercent = if (hasPersonalSignals) matchPercent else null,
                    matchReasons = reasons,
                    isMarkedRead = isAlreadyRead,
                    userStatus = matchedConsumed?.status ?: if (isAlreadyRead) UserListStatus.CURRENT else null,
                    userStarRating = userStarRating,
                )
            }
            .sortedWith(
                compareByDescending<Pair<Double, RecommendedMedia>> { it.first }
                    .thenByDescending { it.second.rating.scoreOutOf10 }
                    .thenByDescending { it.second.popularity },
            )
            .take(limit)
            .map { it.second }
    }

    internal fun computeEntryPreferenceWeight(entry: UserMediaEntry): Double {
        val score = entry.scoreOutOf100
        if (score != null && score > 0.0) {
            val centered = (score - 60.0) / 40.0
            val statusBoost = when (entry.status) {
                UserListStatus.COMPLETED, UserListStatus.REPEATING -> 1.15
                UserListStatus.CURRENT -> 1.0
                UserListStatus.PAUSED -> 0.7
                UserListStatus.DROPPED -> 0.9
                UserListStatus.PLANNING -> 0.0
            }
            return (centered * statusBoost).coerceIn(-1.2, 1.2)
        }

        return when (entry.status) {
            UserListStatus.REPEATING -> 0.8
            UserListStatus.COMPLETED -> 0.55
            UserListStatus.CURRENT -> 0.45
            UserListStatus.PAUSED -> 0.1
            UserListStatus.DROPPED -> -0.6
            UserListStatus.PLANNING -> 0.0
        }
    }

    internal fun normalizeTitle(title: String): String {
        return title.lowercase()
            .replace(NON_ALPHANUMERIC_REGEX, "")
    }

    private fun mergeDuplicateUserEntries(entries: List<UserMediaEntry>): List<UserMediaEntry> {
        val grouped = linkedMapOf<String, UserMediaEntry>()
        for (entry in entries) {
            val key = when {
                entry.malId != null -> "${entry.isAnime}:mal:${entry.malId}"
                entry.anilistId != null -> "${entry.isAnime}:al:${entry.anilistId}"
                else -> "${entry.isAnime}:title:${normalizeTitle(entry.title)}"
            }
            val existing = grouped[key]
            if (existing == null) {
                grouped[key] = entry
            } else {
                val mergedScore = listOfNotNull(existing.scoreOutOf100, entry.scoreOutOf100)
                    .takeIf { it.isNotEmpty() }
                    ?.average()
                grouped[key] = existing.copy(
                    anilistId = existing.anilistId ?: entry.anilistId,
                    malId = existing.malId ?: entry.malId,
                    alternateTitles = (existing.alternateTitles + entry.alternateTitles + entry.title).distinct(),
                    status = pickHigherPriorityStatus(existing.status, entry.status),
                    scoreOutOf100 = mergedScore,
                    genres = (existing.genres + entry.genres).distinct(),
                    tags = (existing.tags + entry.tags).distinct(),
                    seedRecommendations = (existing.seedRecommendations + entry.seedRecommendations)
                        .distinctBy { it.media.anilistId },
                    crossMediaAdaptations = (existing.crossMediaAdaptations + entry.crossMediaAdaptations)
                        .distinctBy { it.anilistId },
                )
            }
        }
        return grouped.values.toList()
    }

    private fun pickHigherPriorityStatus(a: UserListStatus, b: UserListStatus): UserListStatus {
        fun rank(status: UserListStatus): Int = when (status) {
            UserListStatus.REPEATING -> 6
            UserListStatus.COMPLETED -> 5
            UserListStatus.CURRENT -> 4
            UserListStatus.PAUSED -> 3
            UserListStatus.DROPPED -> 2
            UserListStatus.PLANNING -> 1
        }
        return if (rank(a) >= rank(b)) a else b
    }

    private fun addNormalizedTitleEntries(target: MutableMap<String, UserMediaEntry>, entry: UserMediaEntry) {
        normalizeTitle(entry.title).takeIf { it.isNotEmpty() }?.let { target[it] = entry }
        entry.alternateTitles.forEach { alt ->
            normalizeTitle(alt).takeIf { it.isNotEmpty() }?.let { target[it] = entry }
        }
    }

    private fun findConsumedEntry(
        candidate: RecommendedMedia,
        consumedByAnilistId: Map<Int, UserMediaEntry>,
        consumedByMalId: Map<Int, UserMediaEntry>,
        consumedByTitle: Map<String, UserMediaEntry>,
    ): UserMediaEntry? {
        consumedByAnilistId[candidate.anilistId]?.let { return it }
        candidate.malId?.let { malId -> consumedByMalId[malId]?.let { return it } }
        consumedByTitle[normalizeTitle(candidate.title)]?.let { return it }
        candidate.romajiTitle?.let { romaji -> consumedByTitle[normalizeTitle(romaji)]?.let { return it } }
        for (synonym in candidate.synonyms) {
            consumedByTitle[normalizeTitle(synonym)]?.let { return it }
        }
        return null
    }

    private fun isTitleInSet(
        candidate: RecommendedMedia,
        normalizedTitles: Set<String>,
    ): Boolean {
        if (normalizedTitles.isEmpty()) return false
        if (normalizeTitle(candidate.title) in normalizedTitles) return true
        if (candidate.romajiTitle != null && normalizeTitle(candidate.romajiTitle) in normalizedTitles) return true
        if (candidate.synonyms.any { normalizeTitle(it) in normalizedTitles }) return true
        return false
    }

    private fun buildSeedReason(entry: UserMediaEntry): String {
        val scoreText = entry.scoreOutOf100
            ?.takeIf { it > 0.0 }
            ?.let { " (${formatScore10(it / 10.0)}/10)" }
            .orEmpty()
        val kindSuffix = if (entry.isAnime) " anime" else ""
        return "Because you liked ${entry.title}$kindSuffix$scoreText"
    }

    private fun buildAdaptationReason(entry: UserMediaEntry): String {
        val scoreText = entry.scoreOutOf100
            ?.takeIf { it > 0.0 }
            ?.let { " (${formatScore10(it / 10.0)}/10)" }
            .orEmpty()
        return "Source of ${entry.title} anime$scoreText"
    }

    private fun buildReasons(
        candidate: RecommendedMedia,
        uniqueSeedHits: List<SeedHit>,
        genreAffinity: Map<String, Double>,
        isOnPlanningList: Boolean,
    ): List<String> {
        val sortedHits = uniqueSeedHits.sortedByDescending { it.signal }
        val result = mutableListOf<String>()

        val adaptationHit = sortedHits.firstOrNull { it.isAdaptation }
        if (adaptationHit != null) {
            result += adaptationHit.reason
        }

        val nonAdaptationHits = sortedHits.filterNot { it.isAdaptation }
        if (nonAdaptationHits.size >= 2 && result.size < MAX_REASONS_PER_ITEM) {
            val topTwo = nonAdaptationHits.take(2).joinToString(" & ") { it.seedTitle }
            result += "Recommended by ${nonAdaptationHits.size} of your favorites ($topTwo)"
        } else if (nonAdaptationHits.isNotEmpty() && result.size < MAX_REASONS_PER_ITEM) {
            result += nonAdaptationHits.first().reason
        }

        if (isOnPlanningList && result.size < MAX_REASONS_PER_ITEM) {
            result += "On your Plan to Read list"
        }

        if (result.size < MAX_REASONS_PER_ITEM) {
            val topMatchingGenres = candidate.genres
                .map { genre -> genre to (genreAffinity[genre.trim().lowercase()] ?: 0.0) }
                .filter { it.second > 0.0 }
                .sortedByDescending { it.second }
                .take(2)
                .map { it.first }
            if (topMatchingGenres.isNotEmpty()) {
                result += "Matches your taste: ${topMatchingGenres.joinToString(", ")}"
            }
        }

        return result.distinct().take(MAX_REASONS_PER_ITEM)
    }

    private fun formatScore10(score: Double): String {
        val rounded = (score * 10.0).roundToInt() / 10.0
        return if (rounded % 1.0 == 0.0) rounded.toInt().toString() else rounded.toString()
    }

    private val NON_ALPHANUMERIC_REGEX = Regex("[^a-z0-9]")
}
