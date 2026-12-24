package mihon.domain.recommendation.service

import mihon.domain.recommendation.model.AccurateRating
import mihon.domain.recommendation.model.ScoreBucket
import mihon.domain.recommendation.model.SourceRating
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Computes confidence-weighted, cross-platform star ratings from AniList and MyAnimeList data.
 *
 * Uses Bayesian shrinkage toward a global prior so titles with very few votes do not artificially
 * outrank established titles, while capping per-platform weight so neither AniList nor MAL drowns
 * out the other when both have substantial vote counts.
 */
object RatingCalculator {

    private const val PRIOR_SCORE_OUT_OF_10 = 7.0
    private const val BAYESIAN_CONFIDENCE_VOTES = 100.0
    private const val MAX_EFFECTIVE_PLATFORM_VOTES = 25_000.0
    private const val ANILIST_POPULARITY_TO_VOTES_RATIO = 0.45

    fun calculateAccurateRating(
        anilistAverageScore: Int?,
        anilistMeanScore: Int?,
        scoreDistribution: List<ScoreBucket>,
        malMeanScore: Double?,
        malScoredBy: Int?,
        anilistPopularity: Int? = null,
    ): AccurateRating {
        val normalizedBuckets = scoreDistribution
            .filter { it.score in 10..100 && it.count > 0 }
            .sortedBy { it.score }

        val exactAnilistVotes = normalizedBuckets.sumOf { it.count }
        val effectiveAnilistVotes = when {
            exactAnilistVotes > 0 -> exactAnilistVotes
            anilistPopularity != null && anilistPopularity > 0 -> {
                (anilistPopularity * ANILIST_POPULARITY_TO_VOTES_RATIO).roundToInt().coerceAtLeast(1)
            }
            else -> 0
        }

        val anilistRawScore10 = when {
            anilistAverageScore != null && anilistAverageScore > 0 -> anilistAverageScore / 10.0
            anilistMeanScore != null && anilistMeanScore > 0 -> anilistMeanScore / 10.0
            exactAnilistVotes > 0 -> {
                val weightedSum = normalizedBuckets.sumOf { (it.score / 10.0) * it.count }
                weightedSum / exactAnilistVotes
            }
            else -> null
        }

        val anilistSource = anilistRawScore10?.let { score ->
            SourceRating(
                scoreOutOf10 = roundToTwoDecimals(score),
                voteCount = effectiveAnilistVotes,
            )
        }

        val validMalScore = malMeanScore?.takeIf { it in 0.01..10.0 }
        val malVotes = (malScoredBy ?: 0).coerceAtLeast(0)
        val malSource = validMalScore?.let { score ->
            SourceRating(
                scoreOutOf10 = roundToTwoDecimals(score),
                voteCount = malVotes,
            )
        }

        val totalVotes = (anilistSource?.voteCount ?: 0) + (malSource?.voteCount ?: 0)

        val combinedOutOf10 = when {
            anilistSource != null && malSource != null -> {
                val alWeight = effectiveWeight(anilistSource.voteCount)
                val malWeight = effectiveWeight(malSource.voteCount)
                val alBayesian = bayesianShrink(anilistSource.scoreOutOf10, anilistSource.voteCount)
                val malBayesian = bayesianShrink(malSource.scoreOutOf10, malSource.voteCount)
                (alBayesian * alWeight + malBayesian * malWeight) / (alWeight + malWeight)
            }
            anilistSource != null -> bayesianShrink(anilistSource.scoreOutOf10, anilistSource.voteCount)
            malSource != null -> bayesianShrink(malSource.scoreOutOf10, malSource.voteCount)
            else -> 0.0
        }.coerceIn(0.0, 10.0)

        val rounded10 = roundToTwoDecimals(combinedOutOf10)
        val starRating = roundToTwoDecimals(rounded10 / 2.0)

        return AccurateRating(
            starRating = starRating,
            scoreOutOf10 = rounded10,
            totalVotes = totalVotes,
            anilistRating = anilistSource,
            malRating = malSource,
            scoreDistribution = normalizedBuckets,
        )
    }

    private fun bayesianShrink(rawScoreOutOf10: Double, votes: Int): Double {
        if (votes <= 0) {
            return (rawScoreOutOf10 * 0.85) + (PRIOR_SCORE_OUT_OF_10 * 0.15)
        }
        val v = votes.toDouble()
        return ((v / (v + BAYESIAN_CONFIDENCE_VOTES)) * rawScoreOutOf10) +
            ((BAYESIAN_CONFIDENCE_VOTES / (v + BAYESIAN_CONFIDENCE_VOTES)) * PRIOR_SCORE_OUT_OF_10)
    }

    private fun effectiveWeight(votes: Int): Double {
        if (votes <= 0) return BAYESIAN_CONFIDENCE_VOTES
        return min(votes.toDouble(), MAX_EFFECTIVE_PLATFORM_VOTES) + BAYESIAN_CONFIDENCE_VOTES
    }

    private fun roundToTwoDecimals(value: Double): Double {
        return (value * 100.0).roundToInt() / 100.0
    }
}
