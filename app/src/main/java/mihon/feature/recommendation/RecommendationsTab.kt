package mihon.feature.recommendation

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.result.ResultEffect
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.AppBarTitle
import eu.kanade.presentation.components.SearchToolbar
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.track.anilist.AnilistApi
import eu.kanade.tachiyomi.ui.home.TopLevelRoute
import eu.kanade.tachiyomi.util.system.openInBrowser
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import mihon.core.navigation.LocalNavigator
import mihon.core.navigation.RecommendationDetailsRoute
import mihon.domain.recommendation.model.ConnectedAccounts
import mihon.domain.recommendation.model.ContentOrigin
import mihon.domain.recommendation.model.RecommendationFeedMode
import mihon.domain.recommendation.model.RecommendationSort
import mihon.domain.recommendation.model.RecommendedMedia
import mihon.feature.recommendation.components.MarkReadRatingDialog
import mihon.feature.recommendation.components.MediaReviewCard
import mihon.feature.recommendation.components.RecommendationMediaCard
import mihon.feature.recommendation.components.TrackerAccountsBanner
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.Sort
import mihon.icons.materialsymbols.rounded.Person
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen

@Composable
fun RecommendationsTab() {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val viewModel = metroViewModel<RecommendationsViewModel>()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        viewModel.feedbackEvents.collect { event ->
            snackbarHostState.showSnackbar(context.stringResource(event.toStringResource()))
        }
    }

    ResultEffect<Unit>(resultKey = TopLevelRoute.Recommendations.reselectEventKey) {
        scope.launch { listState.animateScrollToItem(0) }
    }

    val openDetails: (RecommendedMedia) -> Unit = { media ->
        navigator.push(
            RecommendationDetailsRoute(
                anilistId = media.anilistId,
                malId = media.malId,
                initialTitle = media.title,
                initialCoverUrl = media.coverUrl,
                matchPercent = media.matchPercent,
                matchReasons = media.matchReasons,
            ),
        )
    }

    val connectAniList: () -> Unit = {
        context.openInBrowser(AnilistApi.authUrl(), forceDefaultBrowser = true)
    }
    val connectMyAnimeList: () -> Unit = {
        val url = context.appGraph.trackerManager.myAnimeList.authUrl()
        context.openInBrowser(url, forceDefaultBrowser = true)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = { scrollBehavior ->
            SearchToolbar(
                titleContent = {
                    AppBarTitle(title = stringResource(MR.strings.recommendations_title))
                },
                searchQuery = state.searchQuery,
                onChangeSearchQuery = viewModel::updateSearchQuery,
                onSearch = viewModel::submitSearch,
                placeholderText = stringResource(MR.strings.recommendations_search_hint),
                actions = {
                    AppBarActions(
                        persistentListOf(
                            AppBar.Action(
                                title = stringResource(MR.strings.recommendations_sort_title),
                                icon = MaterialSymbols.AutoMirroredRounded.Sort,
                                onClick = { viewModel.showDialog(RecommendationsViewModel.Dialog.Sort) },
                            ),
                            AppBar.Action(
                                title = stringResource(MR.strings.recommendations_manage_accounts),
                                icon = MaterialSymbols.Rounded.Person,
                                onClick = { viewModel.showDialog(RecommendationsViewModel.Dialog.Accounts) },
                            ),
                            AppBar.Action(
                                title = stringResource(MR.strings.recommendations_refresh),
                                icon = MaterialSymbols.Rounded.Refresh,
                                onClick = viewModel::refresh,
                            ),
                        ),
                    )
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
        ) {
            OriginToggleRow(
                selectedOrigin = state.origin,
                onSelectOrigin = viewModel::selectOrigin,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            )

            FeedModeChipsRow(
                selectedMode = state.feedMode,
                showAlreadyRead = state.showAlreadyRead,
                onSelectMode = viewModel::selectFeedMode,
                onToggleShowAlreadyRead = viewModel::toggleShowAlreadyRead,
                modifier = Modifier.fillMaxWidth(),
            )

            if (state.feedMode != RecommendationFeedMode.REVIEWS) {
                GenreFilterRow(
                    selectedGenre = state.selectedGenre,
                    onSelectGenre = viewModel::selectGenre,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (state.isRefreshing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            when {
                state.isLoading -> {
                    LoadingScreen()
                }

                state.error != null && state.mediaItems.isEmpty() && state.reviewItems.isEmpty() -> {
                    ErrorRetryState(
                        onRetry = viewModel::refresh,
                    )
                }

                state.feedMode == RecommendationFeedMode.REVIEWS && state.searchQuery.isNullOrBlank() -> {
                    ReviewsFeedList(
                        state = state,
                        listState = listState,
                        onClickReviewMedia = { mediaId, malId, title, cover ->
                            navigator.push(
                                RecommendationDetailsRoute(
                                    anilistId = mediaId,
                                    malId = malId,
                                    initialTitle = title,
                                    initialCoverUrl = cover,
                                ),
                            )
                        },
                        onLoadMore = viewModel::loadMore,
                    )
                }

                else -> {
                    MediaFeedList(
                        state = state,
                        listState = listState,
                        onClickMedia = openDetails,
                        onClickMarkRead = { media ->
                            viewModel.showDialog(RecommendationsViewModel.Dialog.MarkRead(media))
                        },
                        onConnectAniList = connectAniList,
                        onConnectMyAnimeList = connectMyAnimeList,
                        onLoadMore = viewModel::loadMore,
                    )
                }
            }
        }
    }

    when (val dialog = state.dialog) {
        RecommendationsViewModel.Dialog.Sort -> {
            SortSelectionDialog(
                currentSort = state.sort,
                includeBestMatch = state.feedMode == RecommendationFeedMode.FOR_YOU ||
                    !state.searchQuery.isNullOrBlank(),
                onSelect = viewModel::selectSort,
                onDismiss = { viewModel.showDialog(null) },
            )
        }
        RecommendationsViewModel.Dialog.Accounts -> {
            TrackerAccountsDialog(
                accounts = state.accounts,
                onConnectAniList = {
                    viewModel.showDialog(null)
                    connectAniList()
                },
                onConnectMyAnimeList = {
                    viewModel.showDialog(null)
                    connectMyAnimeList()
                },
                onDismiss = { viewModel.showDialog(null) },
            )
        }
        is RecommendationsViewModel.Dialog.MarkRead -> {
            MarkReadRatingDialog(
                media = dialog.media,
                accounts = state.accounts,
                onSave = { status, starRating ->
                    viewModel.markMediaRead(dialog.media, status, starRating)
                },
                onUnmark = { viewModel.unmarkMediaRead(dialog.media) },
                onDismiss = { viewModel.showDialog(null) },
            )
        }
        null -> Unit
    }
}

@Composable
private fun OriginToggleRow(
    selectedOrigin: ContentOrigin,
    onSelectOrigin: (ContentOrigin) -> Unit,
    modifier: Modifier = Modifier,
) {
    val origins = listOf(
        ContentOrigin.MANHWA,
        ContentOrigin.MANHUA,
        ContentOrigin.MANGA,
        ContentOrigin.ALL,
    )
    SingleChoiceSegmentedButtonRow(modifier = modifier) {
        origins.forEachIndexed { index, origin ->
            val label = when (origin) {
                ContentOrigin.MANHWA -> stringResource(MR.strings.recommendations_origin_manhwa)
                ContentOrigin.MANHUA -> stringResource(MR.strings.recommendations_origin_manhua)
                ContentOrigin.MANGA -> stringResource(MR.strings.recommendations_origin_manga)
                ContentOrigin.ALL -> stringResource(MR.strings.recommendations_origin_all)
            }
            SegmentedButton(
                selected = selectedOrigin == origin,
                onClick = { onSelectOrigin(origin) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = origins.size),
                label = {
                    Text(
                        text = label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

@Composable
private fun FeedModeChipsRow(
    selectedMode: RecommendationFeedMode,
    showAlreadyRead: Boolean,
    onSelectMode: (RecommendationFeedMode) -> Unit,
    onToggleShowAlreadyRead: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val modes = listOf(
            RecommendationFeedMode.FOR_YOU to MR.strings.recommendations_mode_for_you,
            RecommendationFeedMode.BROWSE to MR.strings.recommendations_mode_browse,
            RecommendationFeedMode.REVIEWS to MR.strings.recommendations_mode_reviews,
        )
        items(modes, key = { it.first.name }) { (mode, labelRes) ->
            FilterChip(
                selected = selectedMode == mode,
                onClick = { onSelectMode(mode) },
                label = { Text(text = stringResource(labelRes)) },
            )
        }
        if (selectedMode != RecommendationFeedMode.REVIEWS) {
            item(key = "show_read_toggle") {
                FilterChip(
                    selected = showAlreadyRead,
                    onClick = onToggleShowAlreadyRead,
                    leadingIcon = {
                        Icon(
                            imageVector = if (showAlreadyRead) {
                                MaterialSymbols.RoundedFilled.Visibility
                            } else {
                                MaterialSymbols.RoundedFilled.VisibilityOff
                            },
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = { Text(text = stringResource(MR.strings.recommendations_show_read)) },
                )
            }
        }
    }
}

@Composable
private fun GenreFilterRow(
    selectedGenre: String?,
    onSelectGenre: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item {
            FilterChip(
                selected = selectedGenre == null,
                onClick = { onSelectGenre(null) },
                label = { Text(text = stringResource(MR.strings.recommendations_all_genres)) },
            )
        }
        items(RecommendationsViewModel.FEATURED_GENRES, key = { it }) { genre ->
            FilterChip(
                selected = selectedGenre == genre,
                onClick = { onSelectGenre(genre) },
                label = { Text(text = genre) },
            )
        }
    }
}

@Composable
private fun MediaFeedList(
    state: RecommendationsViewModel.State,
    listState: LazyListState,
    onClickMedia: (RecommendedMedia) -> Unit,
    onClickMarkRead: (RecommendedMedia) -> Unit,
    onConnectAniList: () -> Unit,
    onConnectMyAnimeList: () -> Unit,
    onLoadMore: () -> Unit,
) {
    val showConnectBanner = state.feedMode == RecommendationFeedMode.FOR_YOU &&
        state.searchQuery.isNullOrBlank() &&
        (!state.accounts.aniListConnected || !state.accounts.myAnimeListConnected)

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showConnectBanner) {
            item(key = "connect_banner") {
                TrackerAccountsBanner(
                    accounts = state.accounts,
                    onConnectAniList = onConnectAniList,
                    onConnectMyAnimeList = onConnectMyAnimeList,
                )
            }
        }

        if (state.mediaItems.isEmpty()) {
            item(key = "empty_catalog") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(MR.strings.recommendations_empty_catalog),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(state.mediaItems, key = { it.anilistId }) { media ->
                RecommendationMediaCard(
                    media = media,
                    onClick = { onClickMedia(media) },
                    onClickMarkRead = { onClickMarkRead(media) },
                )
            }

            if (state.hasNextPage) {
                item(key = "load_more_media") {
                    LoadMoreFooter(
                        isLoadingMore = state.isLoadingMore,
                        onLoadMore = onLoadMore,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReviewsFeedList(
    state: RecommendationsViewModel.State,
    listState: LazyListState,
    onClickReviewMedia: (mediaId: Int, malId: Int?, title: String?, coverUrl: String?) -> Unit,
    onLoadMore: () -> Unit,
) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state.reviewItems.isEmpty()) {
            item(key = "empty_reviews") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(MR.strings.recommendations_empty_reviews),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(state.reviewItems, key = { it.id }) { review ->
                val mediaId = review.mediaId
                MediaReviewCard(
                    review = review,
                    showMediaHeader = true,
                    onClickMedia = mediaId?.let { id ->
                        {
                            onClickReviewMedia(
                                id,
                                review.mediaMalId,
                                review.mediaTitle,
                                review.mediaCoverUrl,
                            )
                        }
                    },
                )
            }

            if (state.hasNextPage) {
                item(key = "load_more_reviews") {
                    LoadMoreFooter(
                        isLoadingMore = state.isLoadingMore,
                        onLoadMore = onLoadMore,
                    )
                }
            }
        }
    }
}

@Composable
private fun LoadMoreFooter(
    isLoadingMore: Boolean,
    onLoadMore: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (isLoadingMore) {
            CircularProgressIndicator(modifier = Modifier.size(28.dp))
        } else {
            OutlinedButton(onClick = onLoadMore) {
                Text(text = stringResource(MR.strings.recommendations_load_more))
            }
        }
    }
}

@Composable
private fun ErrorRetryState(
    onRetry: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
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
            Button(onClick = onRetry) {
                Text(text = stringResource(MR.strings.action_retry))
            }
        }
    }
}

@Composable
private fun SortSelectionDialog(
    currentSort: RecommendationSort,
    includeBestMatch: Boolean,
    onSelect: (RecommendationSort) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = buildList {
        if (includeBestMatch) {
            add(RecommendationSort.BEST_MATCH to MR.strings.recommendations_sort_best_match)
        }
        add(RecommendationSort.TOP_RATED to MR.strings.recommendations_sort_top_rated)
        add(RecommendationSort.MOST_POPULAR to MR.strings.recommendations_sort_most_popular)
        add(RecommendationSort.TRENDING to MR.strings.recommendations_sort_trending)
        add(RecommendationSort.MOST_FAVORITED to MR.strings.recommendations_sort_most_favorited)
        add(RecommendationSort.NEWEST to MR.strings.recommendations_sort_newest)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(MR.strings.recommendations_sort_title)) },
        text = {
            Column {
                options.forEach { (sort, labelRes) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = currentSort == sort,
                            onClick = { onSelect(sort) },
                        )
                        TextButton(
                            onClick = { onSelect(sort) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = stringResource(labelRes),
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
private fun TrackerAccountsDialog(
    accounts: ConnectedAccounts,
    onConnectAniList: () -> Unit,
    onConnectMyAnimeList: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(MR.strings.recommendations_accounts_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(MR.strings.recommendations_accounts_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                HorizontalDivider()

                AccountStatusRow(
                    name = "AniList",
                    logoRes = R.drawable.brand_anilist,
                    isConnected = accounts.aniListConnected,
                    username = accounts.aniListUsername,
                    connectLabel = stringResource(MR.strings.recommendations_connect_anilist),
                    onConnect = onConnectAniList,
                )

                AccountStatusRow(
                    name = "MyAnimeList",
                    logoRes = R.drawable.brand_myanimelist,
                    isConnected = accounts.myAnimeListConnected,
                    username = accounts.myAnimeListUsername,
                    connectLabel = stringResource(MR.strings.recommendations_connect_mal),
                    onConnect = onConnectMyAnimeList,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(MR.strings.action_ok))
            }
        },
    )
}

@Composable
private fun AccountStatusRow(
    name: String,
    logoRes: Int,
    isConnected: Boolean,
    username: String?,
    connectLabel: String,
    onConnect: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Image(
            painter = painterResource(logoRes),
            contentDescription = name,
            modifier = Modifier.size(28.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            val statusText = when {
                isConnected && !username.isNullOrBlank() -> stringResource(
                    MR.strings.recommendations_accounts_connected_as,
                    username,
                )
                isConnected -> stringResource(MR.strings.recommendations_accounts_connected)
                else -> stringResource(MR.strings.recommendations_accounts_not_connected)
            }
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = if (isConnected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        if (!isConnected) {
            OutlinedButton(onClick = onConnect) {
                Text(text = connectLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
