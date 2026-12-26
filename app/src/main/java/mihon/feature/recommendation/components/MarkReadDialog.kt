package mihon.feature.recommendation.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import mihon.domain.recommendation.model.ConnectedAccounts
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.UserListStatus
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun MarkReadRatingDialog(
    media: RecommendedMedia,
    accounts: ConnectedAccounts,
    onSave: (status: UserListStatus, starRating: Double?) -> Unit,
    onUnmark: () -> Unit,
    onDismiss: () -> Unit,
) {
    val initialStatus = when (media.userStatus) {
        UserListStatus.CURRENT -> UserListStatus.CURRENT
        UserListStatus.DROPPED -> UserListStatus.DROPPED
        else -> UserListStatus.COMPLETED
    }
    var selectedStatus by rememberSaveable(media.anilistId) { mutableStateOf(initialStatus) }
    var selectedStars by rememberSaveable(media.anilistId) { mutableStateOf(media.userStarRating) }

    val canSyncAniList = accounts.aniListConnected
    val canSyncMal = accounts.myAnimeListConnected && media.malId != null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (media.isMarkedRead) {
                        stringResource(MR.strings.recommendations_update_read_and_rate)
                    } else {
                        stringResource(MR.strings.recommendations_mark_read_and_rate)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = media.title,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(MR.strings.recommendations_status_label),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val statuses = listOf(
                            UserListStatus.COMPLETED to MR.strings.recommendations_status_completed,
                            UserListStatus.CURRENT to MR.strings.recommendations_status_reading,
                            UserListStatus.DROPPED to MR.strings.recommendations_status_dropped,
                        )
                        statuses.forEach { (status, labelRes) ->
                            FilterChip(
                                selected = selectedStatus == status,
                                onClick = { selectedStatus = status },
                                label = {
                                    Text(
                                        text = stringResource(labelRes),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(MR.strings.recommendations_your_rating_label),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (selectedStars != null) {
                            TextButton(onClick = { selectedStars = null }) {
                                Text(text = stringResource(MR.strings.recommendations_clear_rating))
                            }
                        }
                    }

                    InteractiveStarPicker(
                        rating = selectedStars,
                        onRatingChange = { selectedStars = it },
                    )

                    val ratingText = selectedStars?.let { stars ->
                        stringResource(
                            MR.strings.recommendations_your_rating_value,
                            formatStarRating(stars),
                            (stars * 2.0).roundToInt(),
                        )
                    } ?: stringResource(MR.strings.recommendations_your_rating_none)

                    Text(
                        text = ratingText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selectedStars != null) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        fontWeight = if (selectedStars != null) FontWeight.Medium else FontWeight.Normal,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(MR.strings.recommendations_taste_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val syncMessage = when {
                        canSyncAniList && canSyncMal -> stringResource(MR.strings.recommendations_sync_both)
                        canSyncAniList -> stringResource(MR.strings.recommendations_sync_anilist)
                        canSyncMal -> stringResource(MR.strings.recommendations_sync_mal)
                        else -> stringResource(MR.strings.recommendations_sync_local_only)
                    }
                    Text(
                        text = syncMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (canSyncAniList || canSyncMal) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }

                if (media.isMarkedRead) {
                    TextButton(
                        onClick = onUnmark,
                        modifier = Modifier.align(Alignment.Start),
                    ) {
                        Text(
                            text = stringResource(MR.strings.recommendations_unmark_read),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(selectedStatus, selectedStars) },
            ) {
                Text(text = stringResource(MR.strings.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
private fun InteractiveStarPicker(
    rating: Double?,
    onRatingChange: (Double) -> Unit,
) {
    val current = rating ?: 0.0
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (starIndex in 1..5) {
            val icon = when {
                current >= starIndex.toDouble() -> StarFullIcon
                current >= starIndex - 0.5 -> StarHalfIcon
                else -> StarOutlineIcon
            }
            val tint = if (current >= starIndex - 0.5) {
                StarGold
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
            Icon(
                imageVector = icon,
                contentDescription = "$starIndex stars",
                tint = tint,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable {
                        val full = starIndex.toDouble()
                        val half = starIndex - 0.5
                        val next = if (rating == full) half else full
                        onRatingChange(next)
                    }
                    .padding(4.dp),
            )
        }
    }
}

internal fun formatStarRating(rating: Double): String {
    return if (rating % 1.0 == 0.0) {
        rating.toInt().toString()
    } else {
        String.format(Locale.US, "%.1f", rating)
    }
}
