package mihon.feature.recommendation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.manga.components.MangaCover
import mihon.core.navigation.GlobalSearchRoute
import mihon.core.navigation.LocalNavigator
import mihon.core.navigation.RecommendationDetailsRoute
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.domain.recommendation.model.ReviewSortOption
import mihon.feature.recommendation.components.MarkReadRatingDialog
import mihon.feature.recommendation.components.MediaReviewCard
import mihon.feature.recommendation.components.OriginBadge
import mihon.feature.recommendation.components.RatingStarBar
import mihon.feature.recommendation.components.ScoreDistributionChart
import mihon.feature.recommendation.components.ScoreSourcePill
import mihon.feature.recommendation.components.formatCompactCount
import mihon.feature.recommendation.components.formatStarRating
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.OpenInNew
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.Search
import mihon.icons.materialsymbols.roundedfilled.CheckCircle
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecommendationDetailsScreen(route: RecommendationDetailsRoute) {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val uriHandler = LocalUriHandler.current
    val snackbarHostState = remember { SnackbarHostState() }

    val viewModel = assistedMetroViewModel<RecommendationDetailsViewModel, RecommendationDetailsViewModel.Factory> {
        create(
            anilistId = route.anilistId,
            malId = route.malId,
            initialTitle = route.initialTitle,
            initialCoverUrl = route.initialCoverUrl,
            matchPercent = route.matchPercent,
            matchReasons = route.matchReasons,
        )
    }

    LaunchedEffect(Unit) {
        viewModel.feedbackEvents.collect { event ->
            snackbarHostState.showSnackbar(context.stringResource(event.toStringResource()))
        }
    }

    val state by viewModel.state.collectAsStateWithLifecycle()
    val displayTitle = state.details?.media?.title ?: state.initialTitle.orEmpty()

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = { scrollBehavior ->
            AppBar(
                title = displayTitle,
                navigateUp = navigator::pop,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { contentPadding ->
        when {
            state.isLoading -> {
                LoadingScreen(modifier = Modifier.padding(contentPadding))
            }

            state.details == null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(contentPadding)
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = stringResource(MR.strings.recommendations_error_load),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(onClick = viewModel::retry) {
                            Text(text = stringResource(MR.strings.action_retry))
                        }
                    }
                }
            }

            else -> {
                val details = state.details!!
                val media = details.media

                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(contentPadding),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    item(key = "header") {
                        DetailHeaderSection(media = media)
                    }

                    item(key = "actions") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { navigator.push(GlobalSearchRoute(searchQuery = media.title)) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(
                                    imageVector = MaterialSymbols.Rounded.Search,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(text = stringResource(MR.strings.recommendations_find_in_app))
                            }

                            val userStarRating = media.userStarRating
                            val readLabel = when {
                                media.isMarkedRead && userStarRating != null -> stringResource(
                                    MR.strings.recommendations_marked_read_rated,
                                    formatStarRating(userStarRating),
                                )
                                media.isMarkedRead -> stringResource(MR.strings.recommendations_marked_read)
                                else -> stringResource(MR.strings.recommendations_mark_read_and_rate)
                            }
                            if (media.isMarkedRead) {
                                FilledTonalButton(
                                    onClick = { viewModel.showMarkReadDialog(true) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Icon(
                                        imageVector = MaterialSymbols.RoundedFilled.CheckCircle,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(text = readLabel)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { viewModel.showMarkReadDialog(true) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Icon(
                                        imageVector = MaterialSymbols.Rounded.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(text = readLabel)
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                media.siteUrl?.let { url ->
                                    OutlinedButton(
                                        onClick = { uriHandler.openUri(url) },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(
                                            imageVector = MaterialSymbols.AutoMirroredRounded.OpenInNew,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(text = stringResource(MR.strings.recommendations_open_anilist))
                                    }
                                }
                                media.malUrl?.let { url ->
                                    OutlinedButton(
                                        onClick = { uriHandler.openUri(url) },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(
                                            imageVector = MaterialSymbols.AutoMirroredRounded.OpenInNew,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(text = stringResource(MR.strings.recommendations_open_mal))
                                    }
                                }
                            }
                        }
                    }

                    if (media.matchReasons.isNotEmpty()) {
                        item(key = "why_recommended") {
                            Card(
                                shape = RoundedCornerShape(14.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
                                ),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = stringResource(MR.strings.recommendations_why_recommended),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    media.matchReasons.forEach { reason ->
                                        Text(
                                            text = "• $reason",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    item(key = "accurate_rating") {
                        AccurateRatingBreakdownCard(media = media)
                    }

                    if (media.genres.isNotEmpty() || media.tags.isNotEmpty()) {
                        item(key = "genres_tags") {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                media.genres.forEach { genre ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    ) {
                                        Text(
                                            text = genre,
                                            style = MaterialTheme.typography.labelMedium,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                                media.tags.forEach { tag ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    ) {
                                        Text(
                                            text = tag,
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (media.description.isNotBlank()) {
                        item(key = "synopsis") {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = stringResource(MR.strings.recommendations_synopsis),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = media.description,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    if (details.similarTitles.isNotEmpty()) {
                        item(key = "similar_titles") {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    text = stringResource(MR.strings.recommendations_similar_titles),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                LazyRow(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    items(details.similarTitles, key = { it.anilistId }) { similar ->
                                        SimilarTitleCard(
                                            media = similar,
                                            onClick = {
                                                navigator.push(
                                                    RecommendationDetailsRoute(
                                                        anilistId = similar.anilistId,
                                                        malId = similar.malId,
                                                        initialTitle = similar.title,
                                                        initialCoverUrl = similar.coverUrl,
                                                    ),
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    item(key = "reviews_header") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = stringResource(
                                    MR.strings.recommendations_reviews_section,
                                    state.sortedReviews.size,
                                ),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (state.sortedReviews.isNotEmpty()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val sortChips = listOf(
                                        ReviewSortOption.MOST_HELPFUL to
                                            MR.strings.recommendations_review_sort_helpful,
                                        ReviewSortOption.HIGHEST_SCORE to
                                            MR.strings.recommendations_review_sort_score,
                                        ReviewSortOption.NEWEST to
                                            MR.strings.recommendations_review_sort_newest,
                                    )
                                    sortChips.forEach { (option, labelRes) ->
                                        FilterChip(
                                            selected = state.reviewSort == option,
                                            onClick = { viewModel.selectReviewSort(option) },
                                            label = { Text(text = stringResource(labelRes)) },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (state.sortedReviews.isEmpty()) {
                        item(key = "reviews_empty") {
                            Text(
                                text = stringResource(MR.strings.recommendations_reviews_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        items(state.sortedReviews, key = { it.id }) { review ->
                            MediaReviewCard(
                                review = review,
                                showMediaHeader = false,
                            )
                        }
                    }
                }
            }
        }
    }

    val currentMedia = state.details?.media
    if (state.showMarkReadDialog && currentMedia != null) {
        MarkReadRatingDialog(
            media = currentMedia,
            accounts = state.accounts,
            onSave = viewModel::markMediaRead,
            onUnmark = viewModel::unmarkMediaRead,
            onDismiss = { viewModel.showMarkReadDialog(false) },
        )
    }
}

@Composable
private fun DetailHeaderSection(media: RecommendedMedia) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!media.bannerUrl.isNullOrBlank()) {
            AsyncImage(
                model = media.bannerUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .clip(RoundedCornerShape(14.dp)),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            MangaCover.Book(
                data = media.coverUrl,
                contentDescription = media.title,
                modifier = Modifier.width(110.dp),
                shape = RoundedCornerShape(12.dp),
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OriginBadge(originCode = media.originCode)
                    media.matchPercent?.let { match ->
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        ) {
                            Text(
                                text = stringResource(MR.strings.recommendations_match_percent, match),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }

                Text(
                    text = media.title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )

                media.romajiTitle?.let { romaji ->
                    Text(
                        text = romaji,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                val metaParts = buildList {
                    media.startYear?.let { add(it.toString()) }
                    media.status?.let { add(it.lowercase(Locale.US).replaceFirstChar { c -> c.uppercase() }) }
                    media.chapters?.takeIf { it > 0 }?.let {
                        add(stringResource(MR.strings.recommendations_chapters_count, it))
                    }
                }
                if (metaParts.isNotEmpty()) {
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun AccurateRatingBreakdownCard(media: RecommendedMedia) {
    val rating = media.rating
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(MR.strings.recommendations_accurate_rating),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                RatingStarBar(
                    starRating = rating.starRating,
                    starSize = 22.dp,
                )
                if (rating.totalVotes > 0) {
                    Text(
                        text = stringResource(
                            MR.strings.recommendations_ratings_count,
                            formatCompactCount(rating.totalVotes),
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rating.anilistRating?.let { al ->
                    val votesSuffix = if (al.voteCount > 0) " (${formatCompactCount(al.voteCount)})" else ""
                    ScoreSourcePill(
                        label = "AniList ${String.format(Locale.US, "%.1f", al.scoreOutOf10)}/10$votesSuffix",
                    )
                }
                rating.malRating?.let { mal ->
                    val votesSuffix = if (mal.voteCount > 0) " (${formatCompactCount(mal.voteCount)})" else ""
                    ScoreSourcePill(
                        label = "MAL ${String.format(Locale.US, "%.2f", mal.scoreOutOf10)}/10$votesSuffix",
                    )
                }
            }

            if (rating.scoreDistribution.isNotEmpty()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(MR.strings.recommendations_score_distribution),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ScoreDistributionChart(buckets = rating.scoreDistribution)
            }
        }
    }
}

@Composable
private fun SimilarTitleCard(
    media: RecommendedMedia,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .width(108.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MangaCover.Book(
            data = media.coverUrl,
            contentDescription = media.title,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
        )
        Text(
            text = media.title,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        RatingStarBar(
            starRating = media.rating.starRating,
            starSize = 11.dp,
            showNumeric = true,
        )
    }
}
