package mihon.source.builtin

import androidx.core.net.toUri
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import eu.kanade.tachiyomi.network.parseAs
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Built-in MangaDex source powered by the official MangaDex v5 REST API.
 * Covers manga, manhwa, and manhua out of the box without requiring external extensions.
 */
class MangaDexBuiltinSource(
    override val name: String,
    private val forcedOriginalLanguages: List<String>,
    private val networkHelper: NetworkHelper,
    private val json: Json,
) : HttpSource() {

    override val baseUrl: String = "https://mangadex.org"

    @Deprecated("Use the language API instead", ReplaceWith("language"))
    override val lang: String = "en"

    override val supportsLatest: Boolean = true

    override val client: OkHttpClient by lazy {
        networkHelper.client.newBuilder()
            .rateLimit(permits = 4, period = 1.seconds)
            .build()
    }

    override fun headersBuilder(): Headers.Builder = Headers.Builder().apply {
        add("User-Agent", "Mehwa/1.0 (Android; MangaDex Built-in)")
        add("Referer", "$baseUrl/")
    }

    override fun getFilterList(): FilterList {
        return if (forcedOriginalLanguages.isEmpty()) {
            FilterList(OriginFilter())
        } else {
            FilterList()
        }
    }

    override suspend fun getPopularManga(page: Int): MangasPage {
        return fetchMangaList(
            page = page,
            orderParam = "order[followedCount]",
            query = null,
            selectedOriginLanguages = forcedOriginalLanguages,
        )
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        return fetchMangaList(
            page = page,
            orderParam = "order[latestUploadedChapter]",
            query = null,
            selectedOriginLanguages = forcedOriginalLanguages,
        )
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val originFromFilter = filters.filterIsInstance<OriginFilter>()
            .firstOrNull()
            ?.selectedLanguages()
            .orEmpty()
        val effectiveOrigins = forcedOriginalLanguages.ifEmpty { originFromFilter }
        return fetchMangaList(
            page = page,
            orderParam = if (query.isBlank()) "order[followedCount]" else "order[relevance]",
            query = query.trim().takeIf { it.isNotEmpty() },
            selectedOriginLanguages = effectiveOrigins,
        )
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = withContext(Dispatchers.IO) {
        val mangaId = extractId(manga.url)
        val updatedManga = if (fetchDetails) {
            fetchMangaDetailsById(mangaId) ?: manga
        } else {
            manga
        }
        val updatedChapters = if (fetchChapters) {
            fetchAllEnglishChapters(mangaId)
        } else {
            chapters
        }
        SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val chapterId = extractId(chapter.url)
        val response = client.newCall(GET("$API_URL/at-home/server/$chapterId", headers)).awaitSuccess()
        val payload = with(json) { response.parseAs<MdAtHomeResponse>() }
        val base = payload.baseUrl
        val hash = payload.chapter.hash
        val (qualityPath, files) = if (payload.chapter.data.isNotEmpty()) {
            "data" to payload.chapter.data
        } else {
            "data-saver" to payload.chapter.dataSaver
        }
        files.mapIndexed { index, filename ->
            Page(index = index, imageUrl = "$base/$qualityPath/$hash/$filename")
        }
    }

    override fun mangaDetailsRequest(manga: SManga): Request {
        val id = extractId(manga.url)
        return GET("$baseUrl/title/$id", headers)
    }

    private suspend fun fetchMangaList(
        page: Int,
        orderParam: String,
        query: String?,
        selectedOriginLanguages: List<String>,
    ): MangasPage = withContext(Dispatchers.IO) {
        val offset = ((page - 1).coerceAtLeast(0)) * PAGE_LIMIT
        val uriBuilder = "$API_URL/manga".toUri().buildUpon()
            .appendQueryParameter("limit", PAGE_LIMIT.toString())
            .appendQueryParameter("offset", offset.toString())
            .appendQueryParameter("availableTranslatedLanguage[]", "en")
            .appendQueryParameter("hasAvailableChapters", "true")
            .appendQueryParameter("contentRating[]", "safe")
            .appendQueryParameter("contentRating[]", "suggestive")
            .appendQueryParameter("contentRating[]", "erotica")
            .appendQueryParameter("includes[]", "cover_art")
            .appendQueryParameter("includes[]", "author")
            .appendQueryParameter("includes[]", "artist")
            .appendQueryParameter(orderParam, "desc")

        if (!query.isNullOrBlank()) {
            uriBuilder.appendQueryParameter("title", query)
        }
        selectedOriginLanguages.forEach { langCode ->
            uriBuilder.appendQueryParameter("originalLanguage[]", langCode)
        }

        val response = client.newCall(GET(uriBuilder.build().toString(), headers)).awaitSuccess()
        val payload = with(json) { response.parseAs<MdMangaListResponse>() }
        val mangas = payload.data.map { it.toSManga() }
        val hasNext = (offset + payload.data.size) < payload.total
        MangasPage(mangas = mangas, hasNextPage = hasNext)
    }

    private suspend fun fetchMangaDetailsById(mangaId: String): SManga? {
        val url = "$API_URL/manga/$mangaId".toUri().buildUpon()
            .appendQueryParameter("includes[]", "cover_art")
            .appendQueryParameter("includes[]", "author")
            .appendQueryParameter("includes[]", "artist")
            .build()
            .toString()
        val response = client.newCall(GET(url, headers)).awaitSuccess()
        val payload = with(json) { response.parseAs<MdMangaSingleResponse>() }
        return payload.data?.toSManga()
    }

    private suspend fun fetchAllEnglishChapters(mangaId: String): List<SChapter> {
        val collected = mutableListOf<SChapter>()
        var offset = 0

        repeat(MAX_CHAPTER_PAGES) {
            val feedUrl = "$API_URL/manga/$mangaId/feed".toUri().buildUpon()
                .appendQueryParameter("translatedLanguage[]", "en")
                .appendQueryParameter("limit", CHAPTER_PAGE_LIMIT.toString())
                .appendQueryParameter("offset", offset.toString())
                .appendQueryParameter("order[chapter]", "desc")
                .appendQueryParameter("order[volume]", "desc")
                .appendQueryParameter("includes[]", "scanlation_group")
                .appendQueryParameter("contentRating[]", "safe")
                .appendQueryParameter("contentRating[]", "suggestive")
                .appendQueryParameter("contentRating[]", "erotica")
                .build()
                .toString()

            val response = client.newCall(GET(feedUrl, headers)).awaitSuccess()
            val payload = with(json) { response.parseAs<MdChapterListResponse>() }

            payload.data.forEach { dto ->
                val attrs = dto.attributes
                // Skip external-only or unavailable chapters with 0 hosted pages.
                if (attrs.pages <= 0 || !attrs.externalUrl.isNullOrBlank() || attrs.isUnavailable) {
                    return@forEach
                }
                val scanlators = dto.relationships
                    .filter { it.type == "scanlation_group" }
                    .mapNotNull { it.attributes?.name?.takeIf { n -> n.isNotBlank() } }
                    .joinToString(", ")

                collected += SChapter.create().apply {
                    url = "/chapter/${dto.id}"
                    name = formatChapterTitle(attrs.volume, attrs.chapter, attrs.title)
                    chapter_number = attrs.chapter?.toFloatOrNull() ?: -1f
                    date_upload = parseEpochMillis(attrs.publishAt ?: attrs.readableAt ?: attrs.createdAt)
                    scanlator = scanlators.ifBlank { null }
                }
            }

            offset += payload.data.size
            if (payload.data.isEmpty() || offset >= payload.total) {
                return collected
            }
        }
        return collected
    }

    private fun MdMangaDto.toSManga(): SManga {
        val attrs = attributes
        val resolvedTitle = pickEnglishTitle(attrs.title, attrs.altTitles)
        val coverFile = relationships
            .firstOrNull { it.type == "cover_art" }
            ?.attributes
            ?.fileName

        val authors = relationships
            .filter { it.type == "author" }
            .mapNotNull { it.attributes?.name?.takeIf { n -> n.isNotBlank() } }
            .distinct()
        val artists = relationships
            .filter { it.type == "artist" }
            .mapNotNull { it.attributes?.name?.takeIf { n -> n.isNotBlank() } }
            .distinct()

        val tagNames = attrs.tags
            .mapNotNull { it.attributes.name["en"] }
            .toMutableList()
        when (attrs.originalLanguage) {
            "ko" -> if (tagNames.none { it.equals("Manhwa", ignoreCase = true) }) tagNames.add(0, "Manhwa")
            "zh", "zh-hk" -> if (tagNames.none { it.equals("Manhua", ignoreCase = true) }) tagNames.add(0, "Manhua")
            "ja" -> if (tagNames.none { it.equals("Manga", ignoreCase = true) }) tagNames.add(0, "Manga")
        }

        return SManga.create().apply {
            url = "/title/$id"
            title = resolvedTitle
            thumbnail_url = coverFile?.let { "$UPLOADS_URL/covers/$id/$it.512.jpg" }
            author = authors.joinToString(", ").ifBlank { null }
            artist = artists.joinToString(", ").ifBlank { null }
            description = (attrs.description["en"] ?: attrs.description.values.firstOrNull()).orEmpty().trim()
            genre = tagNames.distinct().joinToString(", ").ifBlank { null }
            status = when (attrs.status) {
                "ongoing" -> SManga.ONGOING
                "completed" -> SManga.COMPLETED
                "hiatus" -> SManga.ON_HIATUS
                "cancelled" -> SManga.CANCELLED
                else -> SManga.UNKNOWN
            }
            initialized = true
        }
    }

    private fun pickEnglishTitle(
        primary: Map<String, String>,
        altTitles: List<Map<String, String>>,
    ): String {
        primary["en"]?.takeIf { it.isNotBlank() }?.let { return it }
        altTitles.firstNotNullOfOrNull { it["en"]?.takeIf { t -> t.isNotBlank() } }?.let { return it }
        return primary.values.firstOrNull { it.isNotBlank() }
            ?: altTitles.firstNotNullOfOrNull { it.values.firstOrNull { t -> t.isNotBlank() } }
            ?: "Untitled"
    }

    private fun formatChapterTitle(volume: String?, chapter: String?, title: String?): String {
        val prefix = buildString {
            if (!volume.isNullOrBlank()) append("Vol.$volume ")
            if (!chapter.isNullOrBlank()) append("Ch.$chapter")
        }.trim()
        val cleanTitle = title?.trim().orEmpty()
        return when {
            prefix.isNotEmpty() && cleanTitle.isNotEmpty() -> "$prefix - $cleanTitle"
            prefix.isNotEmpty() -> prefix
            cleanTitle.isNotEmpty() -> cleanTitle
            else -> "Oneshot"
        }
    }

    private fun extractId(path: String): String {
        return path.trimEnd('/').substringAfterLast('/')
    }

    private fun parseEpochMillis(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        return runCatching { Instant.parse(iso).toEpochMilliseconds() }.getOrDefault(0L)
    }

    private class OriginFilter : Filter.Select<String>(
        "Origin",
        arrayOf("All", "Manhwa (Korean)", "Manhua (Chinese)", "Manga (Japanese)"),
    ) {
        fun selectedLanguages(): List<String> = when (state) {
            1 -> listOf("ko")
            2 -> listOf("zh", "zh-hk")
            3 -> listOf("ja")
            else -> emptyList()
        }
    }

    companion object {
        private const val API_URL = "https://api.mangadex.org"
        private const val UPLOADS_URL = "https://uploads.mangadex.org"
        private const val PAGE_LIMIT = 24
        private const val CHAPTER_PAGE_LIMIT = 500
        private const val MAX_CHAPTER_PAGES = 3
    }
}

@Serializable
private data class MdMangaListResponse(
    val data: List<MdMangaDto> = emptyList(),
    val total: Int = 0,
)

@Serializable
private data class MdMangaSingleResponse(
    val data: MdMangaDto? = null,
)

@Serializable
private data class MdMangaDto(
    val id: String,
    val attributes: MdMangaAttributes,
    val relationships: List<MdRelationshipDto> = emptyList(),
)

@Serializable
private data class MdMangaAttributes(
    val title: Map<String, String> = emptyMap(),
    val altTitles: List<Map<String, String>> = emptyList(),
    val description: Map<String, String> = emptyMap(),
    val originalLanguage: String? = null,
    val status: String? = null,
    val tags: List<MdTagDto> = emptyList(),
)

@Serializable
private data class MdTagDto(
    val attributes: MdTagAttributes,
)

@Serializable
private data class MdTagAttributes(
    val name: Map<String, String> = emptyMap(),
)

@Serializable
private data class MdRelationshipDto(
    val id: String = "",
    val type: String = "",
    val attributes: MdRelationshipAttributes? = null,
)

@Serializable
private data class MdRelationshipAttributes(
    val name: String? = null,
    val fileName: String? = null,
)

@Serializable
private data class MdChapterListResponse(
    val data: List<MdChapterDto> = emptyList(),
    val total: Int = 0,
)

@Serializable
private data class MdChapterDto(
    val id: String,
    val attributes: MdChapterAttributes,
    val relationships: List<MdRelationshipDto> = emptyList(),
)

@Serializable
private data class MdChapterAttributes(
    val volume: String? = null,
    val chapter: String? = null,
    val title: String? = null,
    val externalUrl: String? = null,
    val isUnavailable: Boolean = false,
    val publishAt: String? = null,
    val readableAt: String? = null,
    val createdAt: String? = null,
    val pages: Int = 0,
)

@Serializable
private data class MdAtHomeResponse(
    val baseUrl: String = "",
    val chapter: MdAtHomeChapter = MdAtHomeChapter(),
)

@Serializable
private data class MdAtHomeChapter(
    val hash: String = "",
    val data: List<String> = emptyList(),
    val dataSaver: List<String> = emptyList(),
)
