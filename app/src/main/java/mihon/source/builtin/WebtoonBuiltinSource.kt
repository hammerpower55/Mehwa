package mihon.source.builtin

import androidx.core.net.toUri
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import eu.kanade.tachiyomi.network.parseAs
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
import org.jsoup.Jsoup
import kotlin.time.Duration.Companion.seconds

/**
 * Built-in official WEBTOON English source for manhwa and webtoons.
 * Uses WEBTOON's public pages for catalog/viewer and the mobile episodes API for full chapter lists.
 */
class WebtoonBuiltinSource(
    private val networkHelper: NetworkHelper,
    private val json: Json,
) : HttpSource() {

    override val name: String = "WEBTOON"

    override val baseUrl: String = "https://www.webtoons.com"

    @Deprecated("Use the language API instead", ReplaceWith("language"))
    override val lang: String = "en"

    override val supportsLatest: Boolean = true

    override val client: OkHttpClient by lazy {
        networkHelper.client.newBuilder()
            .rateLimit(permits = 3, period = 1.seconds)
            .build()
    }

    override fun headersBuilder(): Headers.Builder = Headers.Builder().apply {
        add("User-Agent", DESKTOP_USER_AGENT)
        add("Referer", "$baseUrl/")
        add("Cookie", CONSENT_COOKIES)
    }

    override suspend fun getPopularManga(page: Int): MangasPage = withContext(Dispatchers.IO) {
        val response = client.newCall(GET("$baseUrl/en/ranking/popular", headers)).awaitSuccess()
        val html = response.body.string()
        parseWebtoonListPage(html)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = withContext(Dispatchers.IO) {
        val response = client.newCall(GET("$baseUrl/en/originals", headers)).awaitSuccess()
        val html = response.body.string()
        parseWebtoonListPage(html)
    }

    override suspend fun getSearchManga(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return@withContext getPopularManga(page)
        }
        val url = "$baseUrl/en/search/originals".toUri().buildUpon()
            .appendQueryParameter("keyword", trimmed)
            .appendQueryParameter("page", page.coerceAtLeast(1).toString())
            .build()
            .toString()
        val response = client.newCall(GET(url, headers)).awaitSuccess()
        val html = response.body.string()
        val doc = Jsoup.parse(html, baseUrl)

        val mangas = doc.select("a._card_item, ul.webtoon_list li a").mapNotNull { el ->
            val href = el.attr("abs:href").takeIf { it.contains("title_no=") } ?: return@mapNotNull null
            val titleText = el.selectFirst(".title, .subj")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: el.selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val cover = el.selectFirst("img")?.let { img ->
                img.attr("src").ifBlank { img.attr("data-url") }
            }?.takeIf { it.isNotBlank() }

            SManga.create().apply {
                setUrlWithoutDomain(href)
                title = titleText
                thumbnail_url = cover
            }
        }.distinctBy { it.url }

        val hasNext = doc.selectFirst(".paginate a.pg_next, .paginate a[href*='page=${page + 1}']") != null
        MangasPage(mangas = mangas, hasNextPage = hasNext)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = withContext(Dispatchers.IO) {
        val updatedManga = if (fetchDetails) {
            fetchWebtoonDetails(manga)
        } else {
            manga
        }
        val updatedChapters = if (fetchChapters) {
            fetchWebtoonEpisodes(manga.url)
        } else {
            chapters
        }
        SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val fullUrl = if (chapter.url.startsWith("http")) chapter.url else "$baseUrl${chapter.url}"
        val response = client.newCall(GET(fullUrl, headers)).awaitSuccess()
        val doc = Jsoup.parse(response.body.string(), baseUrl)

        doc.select("div#_imageList img[data-url], div.viewer_img img[data-url]")
            .mapNotNull { it.attr("data-url").takeIf { url -> url.startsWith("http") } }
            .mapIndexed { index, imgUrl ->
                Page(index = index, imageUrl = imgUrl)
            }
    }

    override fun imageRequest(page: Page): Request {
        return GET(page.imageUrl!!, headers)
    }

    private fun parseWebtoonListPage(html: String): MangasPage {
        val doc = Jsoup.parse(html, baseUrl)
        val mangas = doc.select("ul.webtoon_list li a[href*='title_no='], a._ranking_title_a[href*='title_no=']")
            .mapNotNull { el ->
                val href = el.attr("abs:href").takeIf { it.contains("title_no=") } ?: return@mapNotNull null
                val titleText = el.selectFirst(".title, .subj")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: el.selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val cover = el.selectFirst("img")?.let { img ->
                    img.attr("src").ifBlank { img.attr("data-url") }
                }?.takeIf { it.isNotBlank() }

                SManga.create().apply {
                    setUrlWithoutDomain(href)
                    title = titleText
                    thumbnail_url = cover
                }
            }
            .distinctBy { it.url }

        return MangasPage(mangas = mangas, hasNextPage = false)
    }

    private suspend fun fetchWebtoonDetails(manga: SManga): SManga {
        val fullUrl = if (manga.url.startsWith("http")) manga.url else "$baseUrl${manga.url}"
        val response = client.newCall(GET(fullUrl, headers)).awaitSuccess()
        val doc = Jsoup.parse(response.body.string(), baseUrl)

        val titleText = doc.selectFirst("h1.subj")?.text()?.trim()
        val summaryText = doc.selectFirst("p.summary")?.text()?.trim()
        val authorText = doc.selectFirst(".author_area")
            ?.clone()
            ?.apply { select("button").remove() }
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        val genreText = doc.selectFirst("h2.genre")?.text()?.trim()
        val coverUrl = doc.selectFirst("meta[property='og:image']")?.attr("content")?.takeIf { it.isNotBlank() }

        val genres = buildList {
            add("Manhwa")
            add("Webtoon")
            if (!genreText.isNullOrBlank()) add(genreText)
        }.distinct()

        return SManga.create().apply {
            url = manga.url
            title = titleText ?: manga.title
            thumbnail_url = coverUrl ?: manga.thumbnail_url
            author = authorText
            artist = authorText
            description = summaryText
            genre = genres.joinToString(", ")
            status = if (doc.selectFirst(".day_info:contains(COMPLETED)") != null) {
                SManga.COMPLETED
            } else {
                SManga.ONGOING
            }
            initialized = true
        }
    }

    private suspend fun fetchWebtoonEpisodes(mangaUrl: String): List<SChapter> {
        val titleNo = extractTitleNo(mangaUrl) ?: return emptyList()
        val apiUrl = "$MOBILE_BASE_URL/api/v1/webtoon/$titleNo/episodes?pageSize=99999"
        val mobileHeaders = Headers.Builder()
            .add("User-Agent", MOBILE_USER_AGENT)
            .add("Referer", "$MOBILE_BASE_URL/")
            .build()

        val response = client.newCall(GET(apiUrl, mobileHeaders)).awaitSuccess()
        val payload = with(json) { response.parseAs<WebtoonEpisodesResponse>() }
        return payload.result?.episodeList
            .orEmpty()
            .sortedByDescending { it.episodeNo }
            .mapNotNull { ep ->
                val link = ep.viewerLink?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                SChapter.create().apply {
                    url = link
                    name = ep.episodeTitle.orEmpty().ifBlank { "Episode ${ep.episodeNo}" }
                    chapter_number = ep.episodeNo.toFloat()
                    date_upload = ep.exposureDateMillis
                }
            }
    }

    private fun extractTitleNo(url: String): String? {
        return TITLE_NO_REGEX.find(url)?.groupValues?.getOrNull(1)
    }

    companion object {
        private const val MOBILE_BASE_URL = "https://m.webtoons.com"
        private const val DESKTOP_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
        private const val MOBILE_USER_AGENT = "Mozilla/5.0 (Linux; Android 14) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36"
        private const val CONSENT_COOKIES = "pagGDPR=true; needGDPR=false; needCCPA=false; needCOPPA=false;"
        private val TITLE_NO_REGEX = Regex("title_no=(\\d+)")
    }
}

@Serializable
private data class WebtoonEpisodesResponse(
    val result: WebtoonEpisodesResult? = null,
)

@Serializable
private data class WebtoonEpisodesResult(
    val episodeList: List<WebtoonEpisodeDto> = emptyList(),
)

@Serializable
private data class WebtoonEpisodeDto(
    val episodeNo: Int = 0,
    val episodeTitle: String? = null,
    val viewerLink: String? = null,
    val exposureDateMillis: Long = 0L,
)
