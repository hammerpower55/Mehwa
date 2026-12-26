package mihon.data.recommendation

import androidx.core.net.toUri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.domain.recommendation.model.UserListStatus
import okhttp3.FormBody
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat

/**
 * Reads the logged-in user's MyAnimeList manga/manhwa and anime lists plus MAL recommendations
 * using the existing MyAnimeList OAuth client.
 */
@Inject
@SingleIn(AppScope::class)
class MyAnimeListDiscoveryApi(
    private val trackerManager: TrackerManager,
    private val json: Json,
) {

    suspend fun getUserMangaList(): List<MalUserListEntry> = fetchUserList(isAnime = false)

    suspend fun getUserAnimeList(): List<MalUserListEntry> = fetchUserList(isAnime = true)

    suspend fun saveUserMangaEntry(
        malId: Int,
        status: UserListStatus,
        scoreOutOf10: Int?,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val mal = trackerManager.myAnimeList
        if (!mal.isLoggedIn) {
            return@withContext Result.failure(IllegalStateException("MyAnimeList not connected"))
        }

        runCatching {
            val malStatus = when (status) {
                UserListStatus.COMPLETED -> "completed"
                UserListStatus.CURRENT -> "reading"
                UserListStatus.PAUSED -> "on_hold"
                UserListStatus.DROPPED -> "dropped"
                UserListStatus.PLANNING -> "plan_to_read"
                UserListStatus.REPEATING -> "reading"
            }
            val formBody = FormBody.Builder()
                .add("status", malStatus)
                .add("is_rereading", (status == UserListStatus.REPEATING).toString())
                .apply {
                    if (scoreOutOf10 != null) {
                        add("score", scoreOutOf10.coerceIn(0, 10).toString())
                    }
                }
                .build()
            val url = "$BASE_API_URL/manga/$malId/my_list_status"
            val request = Request.Builder()
                .url(url)
                .put(formBody)
                .build()
            mal.getAuthenticatedClient().newCall(request).await().use { response ->
                if (!response.isSuccessful) {
                    val errorBody = response.body.string().take(180)
                    throw IllegalStateException("MAL HTTP ${response.code}: $errorBody")
                }
            }
        }.onFailure {
            logcat(LogPriority.WARN, it) { "MAL: Failed to save manga list status for id=$malId" }
        }
    }

    suspend fun getMangaDetailsWithRecommendations(malId: Int): MalMangaRecommendationDetail? =
        withContext(Dispatchers.IO) {
            val mal = trackerManager.myAnimeList
            if (!mal.isLoggedIn) return@withContext null

            runCatching {
                val url = "$BASE_API_URL/manga/$malId".toUri().buildUpon()
                    .appendQueryParameter(
                        "fields",
                        "id,mean,num_scoring_users,recommendations{node{id,title},num_recommendations}",
                    )
                    .build()
                    .toString()
                val response = mal.getAuthenticatedClient().newCall(GET(url)).awaitSuccess()
                val dto = with(json) { response.parseAs<MalMangaDetailDto>() }
                MalMangaRecommendationDetail(
                    malId = dto.id,
                    meanScore = dto.mean,
                    numScoringUsers = dto.numScoringUsers,
                    recommendationIds = dto.recommendations
                        .sortedByDescending { it.numRecommendations }
                        .map { it.node.id to it.numRecommendations },
                )
            }
                .onFailure { logcat(LogPriority.WARN, it) { "MAL: Failed to fetch manga details for id=$malId" } }
                .getOrNull()
        }

    private suspend fun fetchUserList(isAnime: Boolean): List<MalUserListEntry> = withContext(Dispatchers.IO) {
        val mal = trackerManager.myAnimeList
        if (!mal.isLoggedIn) return@withContext emptyList()

        val endpoint = if (isAnime) "animelist" else "mangalist"
        val results = mutableListOf<MalUserListEntry>()
        var offset = 0

        runCatching {
            val authClient = mal.getAuthenticatedClient()
            repeat(MAX_PAGES) {
                val url = "$BASE_API_URL/users/@me/$endpoint".toUri().buildUpon()
                    .appendQueryParameter("fields", "list_status,genres,media_type,mean,num_scoring_users")
                    .appendQueryParameter("limit", PAGE_LIMIT.toString())
                    .appendQueryParameter("offset", offset.toString())
                    .appendQueryParameter("nsfw", "false")
                    .build()
                    .toString()

                val response = authClient.newCall(GET(url)).awaitSuccess()
                val page = with(json) { response.parseAs<MalUserListResponse>() }

                page.data.forEach { item ->
                    val status = mapMalStatus(item.listStatus?.status)
                    results += MalUserListEntry(
                        malId = item.node.id,
                        title = item.node.title,
                        isAnime = isAnime,
                        status = status,
                        scoreOutOf100 = item.listStatus?.score?.takeIf { it > 0 }?.let { it * 10.0 },
                        genres = item.node.genres.map { it.name },
                        mediaType = item.node.mediaType,
                    )
                }

                if (page.paging?.next.isNullOrBlank()) {
                    return@runCatching
                }
                offset += PAGE_LIMIT
            }
        }.onFailure {
            logcat(LogPriority.WARN, it) { "MAL: Failed to fetch user $endpoint" }
        }

        results
    }

    private fun mapMalStatus(status: String?): UserListStatus = when (status) {
        "reading", "watching" -> UserListStatus.CURRENT
        "completed" -> UserListStatus.COMPLETED
        "on_hold" -> UserListStatus.PAUSED
        "dropped" -> UserListStatus.DROPPED
        "plan_to_read", "plan_to_watch" -> UserListStatus.PLANNING
        else -> UserListStatus.CURRENT
    }

    companion object {
        private const val BASE_API_URL = "https://api.myanimelist.net/v2"
        private const val PAGE_LIMIT = 200
        private const val MAX_PAGES = 3
    }
}

data class MalUserListEntry(
    val malId: Int,
    val title: String,
    val isAnime: Boolean,
    val status: UserListStatus,
    val scoreOutOf100: Double?,
    val genres: List<String>,
    val mediaType: String?,
)

data class MalMangaRecommendationDetail(
    val malId: Int,
    val meanScore: Double?,
    val numScoringUsers: Int?,
    val recommendationIds: List<Pair<Int, Int>>,
)

@Serializable
private data class MalUserListResponse(
    val data: List<MalUserListItemDto> = emptyList(),
    val paging: MalPagingDto? = null,
)

@Serializable
private data class MalPagingDto(
    val next: String? = null,
)

@Serializable
private data class MalUserListItemDto(
    val node: MalUserListNodeDto,
    @SerialName("list_status") val listStatus: MalUserListStatusDto? = null,
)

@Serializable
private data class MalUserListNodeDto(
    val id: Int,
    val title: String = "",
    @SerialName("media_type") val mediaType: String? = null,
    val genres: List<MalGenreDto> = emptyList(),
)

@Serializable
private data class MalGenreDto(
    val name: String,
)

@Serializable
private data class MalUserListStatusDto(
    val status: String? = null,
    val score: Int = 0,
)

@Serializable
private data class MalMangaDetailDto(
    val id: Int,
    val mean: Double? = null,
    @SerialName("num_scoring_users") val numScoringUsers: Int? = null,
    val recommendations: List<MalRecommendationEdgeDto> = emptyList(),
)

@Serializable
private data class MalRecommendationEdgeDto(
    val node: MalRecommendationNodeDto,
    @SerialName("num_recommendations") val numRecommendations: Int = 0,
)

@Serializable
private data class MalRecommendationNodeDto(
    val id: Int,
    val title: String = "",
)
