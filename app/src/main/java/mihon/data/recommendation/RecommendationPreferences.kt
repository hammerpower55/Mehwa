package mihon.data.recommendation

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.domain.recommendation.model.LocalReadEntry
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.system.logcat

@Inject
@SingleIn(AppScope::class)
class RecommendationPreferences(
    preferenceStore: PreferenceStore,
    private val json: Json,
) {

    val showAlreadyRead: Preference<Boolean> = preferenceStore.getBoolean("mehwa_show_already_read", false)

    private val localReadEntriesPref: Preference<String> = preferenceStore.getString(
        key = "mehwa_local_read_entries",
        defaultValue = "[]",
    )

    fun getReadEntries(): List<LocalReadEntry> = decodeEntries(localReadEntriesPref.get())

    fun observeReadEntries(): Flow<List<LocalReadEntry>> = localReadEntriesPref.changes().map(::decodeEntries)

    @Synchronized
    fun upsertReadEntry(entry: LocalReadEntry) {
        val current = getReadEntries().filterNot { it.anilistId == entry.anilistId }
        val updated = (listOf(entry) + current).sortedByDescending { it.updatedAtEpochMillis }
        localReadEntriesPref.set(encodeEntries(updated))
    }

    @Synchronized
    fun removeReadEntry(anilistId: Int) {
        val updated = getReadEntries().filterNot { it.anilistId == anilistId }
        localReadEntriesPref.set(encodeEntries(updated))
    }

    private fun decodeEntries(raw: String): List<LocalReadEntry> {
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<LocalReadEntry>>(raw) }
            .onFailure { logcat(LogPriority.WARN, it) { "Recommendations: Failed to decode local read entries" } }
            .getOrDefault(emptyList())
    }

    private fun encodeEntries(entries: List<LocalReadEntry>): String {
        return runCatching { json.encodeToString(entries) }
            .onFailure { logcat(LogPriority.WARN, it) { "Recommendations: Failed to encode local read entries" } }
            .getOrDefault("[]")
    }
}
