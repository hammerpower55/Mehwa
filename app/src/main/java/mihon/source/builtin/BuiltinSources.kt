package mihon.source.builtin

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.json.Json

/**
 * Provides preloaded built-in online sources for manga, manhwa, and manhua so Mehwa works
 * immediately out of the box without requiring separate extension installation.
 */
@Inject
@SingleIn(AppScope::class)
class BuiltinSources(
    networkHelper: NetworkHelper,
    json: Json,
) {

    val mangaDex: HttpSource = MangaDexBuiltinSource(
        name = "MangaDex",
        forcedOriginalLanguages = emptyList(),
        networkHelper = networkHelper,
        json = json,
    )

    val mangaDexManhwaManhua: HttpSource = MangaDexBuiltinSource(
        name = "MangaDex (Manhwa & Manhua)",
        forcedOriginalLanguages = listOf("ko", "zh", "zh-hk"),
        networkHelper = networkHelper,
        json = json,
    )

    val webtoon: HttpSource = WebtoonBuiltinSource(
        networkHelper = networkHelper,
        json = json,
    )

    val all: List<HttpSource> = listOf(
        mangaDexManhwaManhua,
        webtoon,
        mangaDex,
    )
}
