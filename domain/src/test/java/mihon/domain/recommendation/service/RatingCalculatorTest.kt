package mihon.domain.recommendation.service

import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.shouldBe
import mihon.domain.recommendation.model.ScoreBucket
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class RatingCalculatorTest {

    @Test
    fun `high vote title outranks low vote title with higher raw score via Bayesian shrinkage`() {
        val established = RatingCalculator.calculateAccurateRating(
            anilistAverageScore = 90,
            anilistMeanScore = 90,
            scoreDistribution = listOf(ScoreBucket(score = 90, count = 20_000)),
            malMeanScore = 8.95,
            malScoredBy = 50_000,
        )
        val tinySample = RatingCalculator.calculateAccurateRating(
            anilistAverageScore = 100,
            anilistMeanScore = 100,
            scoreDistribution = listOf(ScoreBucket(score = 100, count = 4)),
            malMeanScore = null,
            malScoredBy = null,
        )

        established.scoreOutOf10 shouldBeGreaterThan tinySample.scoreOutOf10
        established.starRating shouldBeGreaterThan tinySample.starRating
        established.totalVotes shouldBe 70_000
    }

    @Test
    fun `combines AniList and MyAnimeList ratings fairly when both have large vote counts`() {
        val combined = RatingCalculator.calculateAccurateRating(
            anilistAverageScore = 86,
            anilistMeanScore = 86,
            scoreDistribution = listOf(
                ScoreBucket(score = 90, count = 18_000),
                ScoreBucket(score = 80, count = 12_000),
            ),
            malMeanScore = 8.80,
            malScoredBy = 150_000,
        )

        // Both platforms exceed the 25k effective cap, so the combined score should sit cleanly between 8.6 and 8.8.
        combined.scoreOutOf10 shouldBeGreaterThan 8.60
        combined.scoreOutOf10 shouldBeLessThan 8.80
        combined.starRating shouldBeGreaterThan 4.30
        combined.starRating shouldBeLessThan 4.42
        combined.anilistRating?.voteCount shouldBe 30_000
        combined.malRating?.voteCount shouldBe 150_000
    }

    @Test
    fun `popularity calibrated list score stays consistent with detail score distribution`() {
        val cardRating = RatingCalculator.calculateAccurateRating(
            anilistAverageScore = 88,
            anilistMeanScore = 88,
            scoreDistribution = emptyList(),
            malMeanScore = null,
            malScoredBy = null,
            anilistPopularity = 40_000,
        )
        val detailRating = RatingCalculator.calculateAccurateRating(
            anilistAverageScore = 88,
            anilistMeanScore = 88,
            scoreDistribution = listOf(ScoreBucket(score = 90, count = 18_000)),
            malMeanScore = null,
            malScoredBy = null,
            anilistPopularity = 40_000,
        )

        cardRating.starRating shouldBe detailRating.starRating
        cardRating.scoreOutOf10 shouldBe detailRating.scoreOutOf10
    }

    @Test
    fun `returns zero rating when neither platform has a score`() {
        val empty = RatingCalculator.calculateAccurateRating(
            anilistAverageScore = null,
            anilistMeanScore = null,
            scoreDistribution = emptyList(),
            malMeanScore = null,
            malScoredBy = null,
        )

        empty.starRating shouldBe 0.0
        empty.scoreOutOf10 shouldBe 0.0
        empty.totalVotes shouldBe 0
    }
}
