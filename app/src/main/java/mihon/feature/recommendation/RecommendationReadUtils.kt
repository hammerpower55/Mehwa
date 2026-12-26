package mihon.feature.recommendation

import dev.icerock.moko.resources.StringResource
import mihon.domain.recommendation.model.ConnectedAccounts
import mihon.domain.recommendation.model.LocalReadEntry
import mihon.domain.recommendation.model.ReadSyncResult
import mihon.domain.recommendation.model.RecommendedMedia
import tachiyomi.i18n.MR

enum class ReadFeedbackEvent {
    SAVED_BOTH,
    SAVED_ANILIST,
    SAVED_MAL,
    SAVED_LOCAL,
    SAVED_PARTIAL_ERROR,
    UNMARKED,
}

internal fun ReadSyncResult.toFeedbackEvent(
    accounts: ConnectedAccounts,
    hasMalId: Boolean,
): ReadFeedbackEvent {
    val expectedAl = accounts.aniListConnected
    val expectedMal = accounts.myAnimeListConnected && hasMalId
    val hadSyncFailure = (expectedAl && !syncedToAniList) || (expectedMal && !syncedToMyAnimeList)
    return when {
        syncedToAniList && syncedToMyAnimeList -> ReadFeedbackEvent.SAVED_BOTH
        hadSyncFailure && !syncedToAniList && !syncedToMyAnimeList -> ReadFeedbackEvent.SAVED_PARTIAL_ERROR
        hadSyncFailure -> ReadFeedbackEvent.SAVED_PARTIAL_ERROR
        syncedToAniList -> ReadFeedbackEvent.SAVED_ANILIST
        syncedToMyAnimeList -> ReadFeedbackEvent.SAVED_MAL
        else -> ReadFeedbackEvent.SAVED_LOCAL
    }
}

internal fun ReadFeedbackEvent.toStringResource(): StringResource = when (this) {
    ReadFeedbackEvent.SAVED_BOTH -> MR.strings.recommendations_saved_synced_both
    ReadFeedbackEvent.SAVED_ANILIST -> MR.strings.recommendations_saved_synced_anilist
    ReadFeedbackEvent.SAVED_MAL -> MR.strings.recommendations_saved_synced_mal
    ReadFeedbackEvent.SAVED_LOCAL -> MR.strings.recommendations_saved_local
    ReadFeedbackEvent.SAVED_PARTIAL_ERROR -> MR.strings.recommendations_saved_sync_partial
    ReadFeedbackEvent.UNMARKED -> MR.strings.recommendations_unmarked_read
}

internal fun applyReadOverlay(
    items: List<RecommendedMedia>,
    readEntries: List<LocalReadEntry>,
    showAlreadyRead: Boolean,
    isSearching: Boolean,
): List<RecommendedMedia> {
    if (items.isEmpty()) return emptyList()
    val overlaid = if (readEntries.isEmpty()) {
        items.map { item ->
            if (item.isMarkedRead) {
                item.copy(isMarkedRead = false, userStatus = null, userStarRating = null)
            } else {
                item
            }
        }
    } else {
        val byAlId = readEntries.associateBy { it.anilistId }
        val byMalId = readEntries.mapNotNull { entry -> entry.malId?.let { it to entry } }.toMap()
        val byTitle = mutableMapOf<String, LocalReadEntry>()
        readEntries.forEach { entry ->
            normalizeReadTitle(entry.title).takeIf { it.isNotEmpty() }?.let { byTitle.putIfAbsent(it, entry) }
            entry.romajiTitle?.let { romaji ->
                normalizeReadTitle(romaji).takeIf { it.isNotEmpty() }?.let { byTitle.putIfAbsent(it, entry) }
            }
            entry.synonyms.forEach { syn ->
                normalizeReadTitle(syn).takeIf { it.isNotEmpty() }?.let { byTitle.putIfAbsent(it, entry) }
            }
        }

        items.map { media ->
            val matched = findReadEntry(media, byAlId, byMalId, byTitle)
            if (matched != null) {
                media.copy(
                    isMarkedRead = true,
                    userStatus = matched.status,
                    userStarRating = matched.starRating,
                )
            } else if (media.isMarkedRead) {
                media.copy(isMarkedRead = false, userStatus = null, userStarRating = null)
            } else {
                media
            }
        }
    }

    return if (showAlreadyRead || isSearching) {
        overlaid
    } else {
        overlaid.filterNot { it.isMarkedRead }
    }
}

internal fun overlaySingleMedia(
    media: RecommendedMedia,
    readEntries: List<LocalReadEntry>,
): RecommendedMedia {
    if (readEntries.isEmpty()) {
        return media.copy(isMarkedRead = false, userStatus = null, userStarRating = null)
    }
    val matched = readEntries.firstOrNull { entry ->
        (entry.anilistId > 0 && entry.anilistId == media.anilistId) ||
            (entry.malId != null && media.malId != null && entry.malId == media.malId) ||
            matchesByTitle(media, entry)
    }
    return if (matched != null) {
        media.copy(
            isMarkedRead = true,
            userStatus = matched.status,
            userStarRating = matched.starRating,
        )
    } else {
        media.copy(isMarkedRead = false, userStatus = null, userStarRating = null)
    }
}

private fun findReadEntry(
    media: RecommendedMedia,
    byAlId: Map<Int, LocalReadEntry>,
    byMalId: Map<Int, LocalReadEntry>,
    byTitle: Map<String, LocalReadEntry>,
): LocalReadEntry? {
    byAlId[media.anilistId]?.let { return it }
    media.malId?.let { malId -> byMalId[malId]?.let { return it } }
    byTitle[normalizeReadTitle(media.title)]?.let { return it }
    media.romajiTitle?.let { romaji -> byTitle[normalizeReadTitle(romaji)]?.let { return it } }
    for (syn in media.synonyms) {
        byTitle[normalizeReadTitle(syn)]?.let { return it }
    }
    return null
}

private fun matchesByTitle(media: RecommendedMedia, entry: LocalReadEntry): Boolean {
    val entryTitles = (listOfNotNull(entry.title, entry.romajiTitle) + entry.synonyms)
        .map { normalizeReadTitle(it) }
        .filter { it.isNotEmpty() }
        .toSet()
    if (entryTitles.isEmpty()) return false
    if (normalizeReadTitle(media.title) in entryTitles) return true
    val romaji = media.romajiTitle
    if (romaji != null && normalizeReadTitle(romaji) in entryTitles) return true
    return media.synonyms.any { normalizeReadTitle(it) in entryTitles }
}

private fun normalizeReadTitle(title: String): String {
    return title.lowercase().replace(NON_ALPHANUMERIC_REGEX, "")
}

private val NON_ALPHANUMERIC_REGEX = Regex("[^a-z0-9]")
