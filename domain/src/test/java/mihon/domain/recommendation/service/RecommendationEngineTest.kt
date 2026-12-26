package mihon.domain.recommendation.service

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.ScoreBucket
import mihon.domain.recommendation.model.SeedRecommendationCandidate
import mihon.domain.recommendation.model.UserListStatus
import mihon.domain.recommendation.model.UserMediaEntry
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class RecommendationEngineTest {

    @Test
    fun `respects manhwa vs manga origin toggle and excludes already read titles`() {
        val alreadyRead = media(id = 1, title = "Solo Leveling", origin = "KR", genres = listOf("Action", "Fantasy"))
        val recManhwa = media(id = 2, title = "Omniscient Reader", origin = "KR", genres = listOf("Action", "Fantasy"))
        val recManga = media(id = 3, title = "Berserk", origin = "JP", genres = listOf("Action", "Fantasy"))

        val userHistory = listOf(
            UserMediaEntry(
                anilistId = 1,
                malId = null,
                title = "Solo Leveling",
                isAnime = false,
                status = UserListStatus.COMPLETED,
                scoreOutOf100 = 95.0,
                genres = listOf("Action", "Fantasy"),
                tags = listOf("Dungeon"),
                seedRecommendations = listOf(
                    SeedRecommendationCandidate(recManhwa, communityRating = 40),
                    SeedRecommendationCandidate(recManga, communityRating = 40),
                ),
            ),
        )

        val manhwaOnly = RecommendationEngine.rankPersonalized(
            userEntries = userHistory,
            catalogCandidates = listOf(alreadyRead, recManhwa, recManga),
            originFilter = ContentOrigin.MANHWA,
        )
        manhwaOnly.map { it.anilistId } shouldBe listOf(2)

        val mangaOnly = RecommendationEngine.rankPersonalized(
            userEntries = userHistory,
            catalogCandidates = listOf(alreadyRead, recManhwa, recManga),
            originFilter = ContentOrigin.MANGA,
        )
        mangaOnly.map { it.anilistId } shouldBe listOf(3)
    }

    @Test
    fun `uses watched anime history to recommend source manhwa adaptations and matching genres`() {
        val towerOfGodManhwa = media(
            id = 10,
            title = "Tower of God",
            origin = "KR",
            genres = listOf("Action", "Adventure", "Fantasy"),
            score = 84,
        )
        val unrelatedSliceOfLife = media(
            id = 11,
            title = "Quiet Cafe Days",
            origin = "KR",
            genres = listOf("Slice of Life"),
            score = 86,
        )

        val watchedAnime = listOf(
            UserMediaEntry(
                anilistId = 500,
                malId = 40221,
                title = "Tower of God",
                isAnime = true,
                status = UserListStatus.COMPLETED,
                scoreOutOf100 = 90.0,
                genres = listOf("Action", "Adventure", "Fantasy"),
                tags = emptyList(),
                crossMediaAdaptations = listOf(towerOfGodManhwa),
            ),
        )

        val ranked = RecommendationEngine.rankPersonalized(
            userEntries = watchedAnime,
            catalogCandidates = listOf(unrelatedSliceOfLife, towerOfGodManhwa),
            originFilter = ContentOrigin.MANHWA,
        )

        ranked.first().anilistId shouldBe 10
        ranked.first().matchReasons shouldContain "Source of Tower of God anime (9/10)"
    }

    @Test
    fun `penalizes dropped genres so liked genres rank above disliked ones`() {
        val likedCandidate = media(
            id = 20,
            title = "Shadow Blade",
            origin = "KR",
            genres = listOf("Action"),
            score = 82,
        )
        val dislikedCandidate = media(
            id = 21,
            title = "High School Drama",
            origin = "KR",
            genres = listOf("Romance"),
            score = 82,
        )

        val history = listOf(
            UserMediaEntry(
                anilistId = 100,
                malId = null,
                title = "Favorite Action",
                isAnime = false,
                status = UserListStatus.COMPLETED,
                scoreOutOf100 = 95.0,
                genres = listOf("Action"),
                tags = emptyList(),
            ),
            UserMediaEntry(
                anilistId = 101,
                malId = null,
                title = "Dropped Romance",
                isAnime = false,
                status = UserListStatus.DROPPED,
                scoreOutOf100 = 20.0,
                genres = listOf("Romance"),
                tags = emptyList(),
            ),
        )

        val ranked = RecommendationEngine.rankPersonalized(
            userEntries = history,
            catalogCandidates = listOf(dislikedCandidate, likedCandidate),
            originFilter = ContentOrigin.MANHWA,
        )

        ranked.first().anilistId shouldBe 20
        ranked.map { it.anilistId } shouldNotContain 100
        ranked.map { it.anilistId } shouldNotContain 101
    }

    @Test
    fun `deduplicates already read titles across romaji and synonyms`() {
        val candidateByKoreanTitle = media(
            id = 30,
            title = "Na Honjaman Level Up",
            romajiTitle = "Na Honjaman Level Up",
            synonyms = listOf("Solo Leveling", "I Alone Level Up"),
            origin = "KR",
            genres = listOf("Action"),
        )
        val freshCandidate = media(
            id = 31,
            title = "SSS-Class Revival Hunter",
            origin = "KR",
            genres = listOf("Action"),
        )

        val history = listOf(
            UserMediaEntry(
                anilistId = null,
                malId = 121496,
                title = "Solo Leveling",
                isAnime = false,
                status = UserListStatus.COMPLETED,
                scoreOutOf100 = 90.0,
                genres = listOf("Action"),
                tags = emptyList(),
            ),
        )

        val ranked = RecommendationEngine.rankPersonalized(
            userEntries = history,
            catalogCandidates = listOf(candidateByKoreanTitle, freshCandidate),
            originFilter = ContentOrigin.MANHWA,
        )

        ranked.map { it.anilistId } shouldBe listOf(31)
    }

    @Test
    fun `boosts multi-seed consensus candidates recommended by multiple favorites`() {
        val singleSeedRec = media(id = 40, title = "Single Seed Pick", origin = "KR", genres = listOf("Action"))
        val consensusRec = media(id = 41, title = "Consensus Pick", origin = "KR", genres = listOf("Action"))

        val history = listOf(
            UserMediaEntry(
                anilistId = 201,
                malId = null,
                title = "Favorite One",
                isAnime = false,
                status = UserListStatus.COMPLETED,
                scoreOutOf100 = 95.0,
                genres = listOf("Action"),
                tags = emptyList(),
                seedRecommendations = listOf(
                    SeedRecommendationCandidate(singleSeedRec, communityRating = 25),
                    SeedRecommendationCandidate(consensusRec, communityRating = 20),
                ),
            ),
            UserMediaEntry(
                anilistId = 202,
                malId = null,
                title = "Favorite Two",
                isAnime = false,
                status = UserListStatus.COMPLETED,
                scoreOutOf100 = 90.0,
                genres = listOf("Action"),
                tags = emptyList(),
                seedRecommendations = listOf(
                    SeedRecommendationCandidate(consensusRec, communityRating = 20),
                ),
            ),
        )

        val ranked = RecommendationEngine.rankPersonalized(
            userEntries = history,
            catalogCandidates = listOf(singleSeedRec, consensusRec),
            originFilter = ContentOrigin.MANHWA,
        )

        ranked.first().anilistId shouldBe 41
        ranked.first().matchReasons.first() shouldBe "Recommended by 2 of your favorites (Favorite One & Favorite Two)"
    }

    @Test
    fun `surfaces planning list entries with a backlog boost instead of excluding them`() {
        val plannedTitle = media(id = 50, title = "Planned Gem", origin = "KR", genres = listOf("Fantasy"), score = 85)
        val otherTitle = media(id = 51, title = "Other Gem", origin = "KR", genres = listOf("Fantasy"), score = 85)

        val history = listOf(
            UserMediaEntry(
                anilistId = 300,
                malId = null,
                title = "Completed Fantasy",
                isAnime = false,
                status = UserListStatus.COMPLETED,
                scoreOutOf100 = 90.0,
                genres = listOf("Fantasy"),
                tags = emptyList(),
            ),
            UserMediaEntry(
                anilistId = 50,
                malId = null,
                title = "Planned Gem",
                isAnime = false,
                status = UserListStatus.PLANNING,
                scoreOutOf100 = null,
                genres = listOf("Fantasy"),
                tags = emptyList(),
            ),
        )

        val ranked = RecommendationEngine.rankPersonalized(
            userEntries = history,
            catalogCandidates = listOf(otherTitle, plannedTitle),
            originFilter = ContentOrigin.MANHWA,
        )

        ranked.first().anilistId shouldBe 50
        ranked.first().matchReasons shouldContain "On your Plan to Read list"
    }

    @Test
    fun `includes already read titles with status and star rating when includeAlreadyRead is enabled`() {
        val alreadyRead = media(id = 60, title = "Solo Leveling", origin = "KR", genres = listOf("Action"))
        val unread = media(id = 61, title = "The Beginning After The End", origin = "KR", genres = listOf("Action"))

        val history = listOf(
            UserMediaEntry(
                anilistId = 60,
                malId = null,
                title = "Solo Leveling",
                isAnime = false,
                status = UserListStatus.COMPLETED,
                scoreOutOf100 = 90.0,
                genres = listOf("Action"),
                tags = emptyList(),
            ),
        )

        val hiddenByDefault = RecommendationEngine.rankPersonalized(
            userEntries = history,
            catalogCandidates = listOf(alreadyRead, unread),
            originFilter = ContentOrigin.MANHWA,
            includeAlreadyRead = false,
        )
        hiddenByDefault.map { it.anilistId } shouldBe listOf(61)

        val shownWhenEnabled = RecommendationEngine.rankPersonalized(
            userEntries = history,
            catalogCandidates = listOf(alreadyRead, unread),
            originFilter = ContentOrigin.MANHWA,
            includeAlreadyRead = true,
        )
        shownWhenEnabled.map { it.anilistId } shouldContain 60
        val readItem = shownWhenEnabled.first { it.anilistId == 60 }
        readItem.isMarkedRead shouldBe true
        readItem.userStatus shouldBe UserListStatus.COMPLETED
        readItem.userStarRating shouldBe 4.5
    }

    @Test
    fun `star ratings on newly marked read titles shift taste ranking`() {
        val mysteryCandidate = media(
            id = 70,
            title = "Mystery Masterpiece",
            origin = "KR",
            genres = listOf("Mystery"),
            score = 80,
        )
        val sportsCandidate = media(
            id = 71,
            title = "Sports Showdown",
            origin = "KR",
            genres = listOf("Sports"),
            score = 80,
        )

        val history = listOf(
            UserMediaEntry(
                anilistId = 700,
                malId = null,
                title = "Loved Mystery",
                isAnime = false,
                status = UserListStatus.COMPLETED,
                scoreOutOf100 = 100.0,
                genres = listOf("Mystery"),
                tags = emptyList(),
            ),
            UserMediaEntry(
                anilistId = 701,
                malId = null,
                title = "Disliked Sports",
                isAnime = false,
                status = UserListStatus.COMPLETED,
                scoreOutOf100 = 20.0,
                genres = listOf("Sports"),
                tags = emptyList(),
            ),
        )

        val ranked = RecommendationEngine.rankPersonalized(
            userEntries = history,
            catalogCandidates = listOf(sportsCandidate, mysteryCandidate),
            originFilter = ContentOrigin.MANHWA,
        )

        ranked.first().anilistId shouldBe 70
    }

    private fun media(
        id: Int,
        title: String,
        origin: String,
        genres: List<String>,
        romajiTitle: String? = null,
        synonyms: List<String> = emptyList(),
        score: Int = 85,
    ): RecommendedMedia {
        val rating = RatingCalculator.calculateAccurateRating(
            anilistAverageScore = score,
            anilistMeanScore = score,
            scoreDistribution = listOf(ScoreBucket(score = 80, count = 5_000)),
            malMeanScore = null,
            malScoredBy = null,
        )
        return RecommendedMedia(
            anilistId = id,
            malId = null,
            title = title,
            romajiTitle = romajiTitle,
            synonyms = synonyms,
            coverUrl = "https://example.com/$id.jpg",
            bannerUrl = null,
            originCode = origin,
            format = "MANGA",
            status = "RELEASING",
            chapters = 100,
            startYear = 2022,
            genres = genres,
            tags = emptyList(),
            description = "Description",
            popularity = 10_000,
            favourites = 1_000,
            rating = rating,
            siteUrl = null,
            malUrl = null,
        )
    }
}
