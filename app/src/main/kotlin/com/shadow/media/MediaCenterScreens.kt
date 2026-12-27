package com.shadow.media

import androidx.lifecycle.compose.collectAsStateWithLifecycle

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Subscriptions
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.ExternalSourceKind
import com.shadow.media.model.ExternalSourceSummary
import com.shadow.media.model.LiveChannel
import com.shadow.media.model.LiveProgram
import com.shadow.media.model.UnifiedMediaItem
import com.shadow.media.model.UnifiedMediaPage
import com.shadow.media.provider.MediaProvider
import com.shadow.media.provider.ProviderBrowseRequest
import com.shadow.media.provider.ProviderSearchRequest
import com.shadow.media.model.IntegrationKind
import com.shadow.media.model.MediaItem
import com.shadow.media.model.MediaSection
import com.shadow.media.model.embyTicksToMilliseconds
import com.shadow.media.ui.EmbyArtwork
import com.shadow.media.ui.EmptyStatePanel
import com.shadow.media.ui.MediaPosterCard
import com.shadow.media.ui.withoutEmoji
import com.shadow.media.ui.ScreenHeader
import com.shadow.media.ui.shadowTvFocus
import coil3.compose.AsyncImage

@Composable
internal fun DiscoverScreen(state: MainUiState, viewModel: MainViewModel) {
    BackHandler(onBack = viewModel::back)
    val resultProviders = remember(state.discoverResults) {
        state.discoverResults.mapTo(linkedSetOf()) { it.key.providerId }
    }
    val failedProviders = remember(state.providerSearchFailures) {
        state.providerSearchFailures.distinctBy { it.providerId }
    }
    val loaders = resultProviders.associateWith { id ->
        androidx.compose.runtime.key(id) { rememberMdcImageLoader(viewModel.artworkProvider(id)) }
    }
    val providerNames = remember(state.providerDescriptors) {
        state.providerDescriptors.associate { it.id to it.name }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
        contentPadding = PaddingValues(bottom = 36.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            ScreenHeader(
                title = "发现",
                subtitle = "跨 ${state.providerDescriptors.size} 个内容服务统一检索",
                actionLabel = "返回首页",
                onAction = viewModel::back,
            )
        }
        item {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = state.discoverQuery,
                    onValueChange = viewModel::updateDiscoverQuery,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("搜索影视、频道和我的书库") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { viewModel.searchProviders() }),
                )
                Button(
                    onClick = viewModel::searchProviders,
                    enabled = state.discoverQuery.isNotBlank() && !state.isSearchingProviders,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.Explore, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.isSearchingProviders) "正在聚合结果" else "跨源搜索")
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.providerDescriptors, key = { it.id }) { provider ->
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                        ) {
                            Text(
                                provider.name.withoutEmoji(),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
        }
        if (failedProviders.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                ) {
                    Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Rounded.ErrorOutline, null, tint = MaterialTheme.colorScheme.error)
                        Text(
                            "${failedProviders.size} 个服务暂时不可用，其余结果不受影响",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }
            items(failedProviders, key = { "retry:${it.providerId}" }) { failure ->
                TextButton(enabled = !state.isSearchingProviders && failure.providerId !in state.loadingSearchPages,
                    onClick = { viewModel.loadSearchPage(failure.providerId, retry = true) }, modifier = Modifier.padding(horizontal = 20.dp)) {
                    Text("重试 ${failure.providerName}")
                }
            }
        }
        if (state.discoverResults.isEmpty() && !state.isSearchingProviders) {
            item {
                EmptyStatePanel(
                    if (state.discoverQuery.isBlank()) "输入关键词，同时搜索 Emby、直播和已导入的安全 HTTP 站点"
                    else "没有找到匹配结果，可以换一个更短的关键词",
                    Modifier.padding(horizontal = 20.dp),
                )
            }
        }
        items(state.discoverResults, key = { com.shadow.media.model.scopedContentId(it.key.providerId, it.key.itemId) }) { item ->
            UnifiedResultCard(
                item = item,
                providerName = providerNames[item.key.providerId].orEmpty(),
                loader = loaders[item.key.providerId],
                onClick = { viewModel.openUnifiedItem(item) },
            )
        }
        items(state.providerSearchNext.keys.toList(), key = { "next:$it" }) { id ->
            OutlinedButton(enabled = !state.isSearchingProviders && id !in state.loadingSearchPages,
                onClick = { viewModel.loadSearchPage(id) }, modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                Text(if (id in state.loadingSearchPages) "正在加载" else "更多 · ${providerNames[id].orEmpty()}")
            }
        }
        state.errorMessage?.let { message ->
            item { Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 20.dp)) }
        }
    }
}

@Composable
private fun UnifiedResultCard(item: UnifiedMediaItem, providerName: String, loader: MdcImageLoader?, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).shadowTvFocus(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.62f),
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            UnifiedPoster(item, Modifier.size(width = 78.dp, height = 108.dp), loader)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(item.title.withoutEmoji(), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(item.year?.toString(), item.rating?.let { "%.1f".format(it) }, item.type)
                        .joinToString(" · "),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelMedium,
                )
                item.subtitle?.let {
                    Text(it.withoutEmoji(), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(providerName.withoutEmoji(), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            }
            Icon(Icons.Rounded.ChevronRight, "查看详情")
        }
    }
}

@Composable
internal fun UnifiedDetailScreen(state: MainUiState, viewModel: MainViewModel) {
    val integrations = viewModel.integrations.state.collectAsStateWithLifecycle()
    BackHandler(onBack = viewModel::back)
    val context = LocalContext.current
    val detail = state.selectedUnifiedDetail
    val loader = rememberMdcImageLoader(detail?.item?.key?.providerId?.let(viewModel::artworkProvider))
    var selectedLine by rememberSaveable(detail?.item?.key?.stableId) { mutableStateOf<String?>(null) }
    var descending by rememberSaveable(detail?.item?.key?.stableId) { mutableStateOf(false) }
    val series = detail?.takeIf { it.item.key.providerId.startsWith("mdc-tvbox:") && it.item.type == "Series" }
    val guide = series?.let { current ->
        androidx.compose.runtime.key(current.item.key) {
            val history by remember(viewModel, current.item.key) { viewModel.episodeHistory(current.item.key) }
                .collectAsStateWithLifecycle(initialValue = null)
            remember(current, history, selectedLine) {
                history?.let { tvBoxEpisodeGuide(current.item, current.children, it, selectedLine, current.canSelectTvBoxEpisode) }
            }
        }
    }
    val lines = guide?.lineChoices.orEmpty()
    val episodes = if (series != null) guide?.episodes.orEmpty() else detail?.children.orEmpty()
    LazyColumn(
        modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
        contentPadding = PaddingValues(bottom = 36.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            ScreenHeader(
                title = detail?.item?.title?.withoutEmoji() ?: "内容详情",
                subtitle = detail?.item?.subtitle?.withoutEmoji() ?: "正在读取 Provider 元数据",
                actionLabel = "返回",
                onAction = viewModel::back,
            )
        }
        if (detail != null) {
            val firstTarget = if (series != null) {
                guide?.target
            } else {
                episodes.firstOrNull { !it.type.equals("Folder", true) } ?: episodes.firstOrNull()
                    ?: detail.item.takeUnless { it.type.equals("Folder", true) }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    UnifiedPoster(detail.item, Modifier.size(width = 116.dp, height = 164.dp), loader)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(detail.item.title.withoutEmoji(), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Text(
                            listOfNotNull(
                                detail.item.year?.toString(),
                                detail.item.rating?.let { "评分 %.1f".format(it) },
                                detail.item.type,
                            ).joinToString(" · "),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Button(
                            onClick = {
                                firstTarget?.let { target ->
                                    if (target.type.equals("Folder", true)) viewModel.openUnifiedItem(target)
                                    else viewModel.playUnifiedItem(target, useSavedPosition = state.handoffDetailKey != target.key)
                                }
                            },
                            enabled = firstTarget != null,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(if (firstTarget?.type.equals("Folder", true) == true) Icons.Rounded.FolderOpen else Icons.Rounded.PlayArrow, null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                when {
                                    series != null -> guide?.action ?: "正在读取观看记录"
                                    firstTarget == null -> "没有可播放条目"
                                    firstTarget.type.equals("Folder", true) -> "打开文件夹"
                                    firstTarget.key == state.handoffDetailKey && firstTarget.progressMs > 0 ->
                                        "从 ${formatDuration(firstTarget.progressMs)} 继续"
                                    detail.children.isEmpty() -> "立即播放"
                                    else -> "播放第一集"
                                }
                            )
                        }
                        if (detail.children.isEmpty() && detail.item.type.lowercase() in setOf("movie", "video", "episode", "music", "audio", "audiobook")) OutlinedButton(onClick = { viewModel.downloadUnified(detail.item) }) { Text("保存离线副本") }
                        OutlinedButton(
                            enabled = series == null || firstTarget != null,
                            onClick = {
                                val target = firstTarget ?: detail.item
                                val link = viewModel.handoffLink(target).toString()
                                context.startActivity(
                                    Intent.createChooser(
                                        Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_TEXT, link)
                                            putExtra(Intent.EXTRA_TITLE, target.title.withoutEmoji())
                                        },
                                        "发送播放接力链接",
                                    )
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.CastConnected, null)
                            Spacer(Modifier.width(8.dp))
                            Text("发送到其他设备")
                        }
                        if (
                            detail.item.externalIds.keys.any { it.equals("Tmdb", true) } &&
                            integrations.value.integrations.any { it.kind == IntegrationKind.SEERR }
                        ) {
                            OutlinedButton(
                                onClick = viewModel::requestSelectedMedia,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Rounded.Subscriptions, null)
                                Spacer(Modifier.width(8.dp))
                                Text("加入想看 / 订阅")
                            }
                        }
                    }
                }
            }
            detail.item.overview?.takeIf(String::isNotBlank)?.let { overview ->
                item {
                    Text(
                        overview.withoutEmoji(),
                        modifier = Modifier.padding(horizontal = 20.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            if (detail.genres.isNotEmpty() || detail.people.isNotEmpty()) {
                item {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items((detail.genres + detail.people).distinct(), key = { it }) { label ->
                            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                                Text(label.withoutEmoji(), Modifier.padding(horizontal = 12.dp, vertical = 7.dp), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
            if (detail.cached) item { Text("正在显示本机目录快照", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall) }
            if (detail.children.isNotEmpty()) {
                item {
                    Text(
                        "目录与选集",
                        modifier = Modifier.padding(horizontal = 20.dp),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (lines.isNotEmpty()) item {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (lines.size > 1) ChoiceMenu(guide?.line.orEmpty(), lines) { selectedLine = it }
                        if (episodes.size > 1) TextButton(onClick = { descending = !descending }) { Text(if (descending) "倒序" else "正序") }
                    }
                }
                if (guide?.needsSelection == true) item {
                    Text("分集列表尚未确认完整，可从下方手动选集", Modifier.padding(horizontal = 20.dp),
                        style = MaterialTheme.typography.bodySmall)
                }
                items(if (descending) episodes.asReversed() else episodes, key = { it.key.stableId }) { child ->
                    Card(
                        onClick = {
                            if (child.type.equals("Folder", true)) viewModel.openUnifiedItem(child)
                            else viewModel.playUnifiedItem(child)
                        },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.58f),
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ),
                    ) {
                        Row(Modifier.fillMaxWidth().padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                            UnifiedPoster(child, Modifier.size(width = 58.dp, height = 82.dp), loader)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(child.title.withoutEmoji(), style = MaterialTheme.typography.titleMedium)
                                val metadata = listOfNotNull(child.subtitle, child.season?.let { "第 $it 季" })
                                    .joinToString(" · ")
                                if (metadata.isNotBlank()) Text(metadata.withoutEmoji(), style = MaterialTheme.typography.bodySmall)
                                if (guide != null && (child.played || child.progressMs > 0)) {
                                    Text(if (child.played) "已看完" else "看到 ${formatDuration(child.progressMs)}",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            Icon(
                                if (child.type.equals("Folder", true)) Icons.Rounded.ChevronRight else Icons.Rounded.PlayArrow,
                                if (child.type.equals("Folder", true)) "打开" else "播放",
                            )
                        }
                    }
                }
            }
            if (detail.childrenNextPageToken != null) item {
                TextButton(enabled = !state.isLoading && !state.isLoadingMore, onClick = viewModel::loadMoreUnifiedChildren,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                    Text(if (state.isLoadingMore) "加载中…" else "加载更多目录项")
                }
            }
        } else if (!state.isLoading) {
            item { EmptyStatePanel("Provider 没有返回可展示的详情", Modifier.padding(horizontal = 20.dp)) }
        }
        state.errorMessage?.let { message ->
            item { Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 20.dp)) }
        }
        integrations.value.integrationMessage?.let { message ->
            item { Text(message.withoutEmoji(), color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 20.dp)) }
        }
    }
}

@Composable
private fun UnifiedPoster(item: UnifiedMediaItem, modifier: Modifier, loader: MdcImageLoader?) {
    Surface(modifier = modifier.clip(MaterialTheme.shapes.medium), color = MaterialTheme.colorScheme.primaryContainer) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                if (item.type.equals("Folder", true)) Icons.Rounded.FolderOpen else Icons.Rounded.Movie,
                null,
                modifier = Modifier.size(30.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            if (loader != null && item.posterUrl != null) {
                MdcArtwork(item.posterUrl, item.title, loader, Modifier.fillMaxSize())
            } else if (item.posterUrl != null) {
                AsyncImage(
                    model = item.posterUrl,
                    contentDescription = item.title,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
        }
    }
}

@Composable
internal fun MediaHomeScreen(state: MainUiState, viewModel: MainViewModel) {
    BackHandler(onBack = viewModel::back)
    LazyColumn(
        modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        item {
            ScreenHeader(
                title = "今天看什么",
                subtitle = state.session?.let { "${it.userName} · 私人片库" } ?: "你的故事，从这里开始",
                actionLabel = "服务器",
                onAction = viewModel::showServers,
            )
        }
        state.homeSections.firstOrNull { it.items.isNotEmpty() }?.let { section ->
            item {
                val featured = section.items.first()
                Card(onClick = { viewModel.playHomeSection(section, featured) }, modifier = Modifier.padding(horizontal = 20.dp).fillMaxWidth()) {
                    Box(Modifier.fillMaxWidth().height(280.dp)) {
                        EmbyArtwork(state.session, featured.id, featured.name, Modifier.fillMaxSize(), imageTag = featured.imageTag)
                        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .12f), Color.Black.copy(alpha = .9f)))))
                        Column(Modifier.align(Alignment.BottomStart).padding(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(section.title, style = MaterialTheme.typography.labelLarge, color = Color.White.copy(alpha = .8f))
                            Text(featured.name, style = MaterialTheme.typography.headlineMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, color = Color.White)
                            Text(featured.overview.orEmpty().ifBlank { "打开你的私人影院" }, maxLines = 2, overflow = TextOverflow.Ellipsis, color = Color.White.copy(alpha = .8f))
                            FilledTonalButton(onClick = { viewModel.playHomeSection(section, featured) }) { Icon(Icons.Rounded.PlayArrow, null); Text(if (featured.playbackPositionTicks > 0) "继续观看" else "开始观看") }
                        }
                    }
                }
            }
        }
        if (state.homeSections.isEmpty() && !state.isLoading) {
            item {
                EmptyStatePanel(
                    "添加 Emby、网络存储或影视订阅，建立你的私人影院",
                    Modifier.padding(horizontal = 20.dp),
                )
            }
        }
        items(state.homeSections, key = MediaSection::id) { section ->
            MediaSectionRow(
                state = state,
                section = section,
                onPlay = { item -> viewModel.playHomeSection(section, item) },
                onFavorite = viewModel::toggleFavorite,
            )
        }
        state.errorMessage?.let { message ->
            item {
                Text(
                    message,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }
        }
    }
}

@Composable
private fun MediaHubActions(
    libraryCount: Int,
    sourceCount: Int,
    providerCount: Int,
    storageCount: Int,
    onLibraries: () -> Unit,
    onSources: () -> Unit,
    onDiscover: () -> Unit,
    onNetworkStorages: () -> Unit,
    onSettings: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HubActionCard(
                title = "发现",
                subtitle = "$providerCount 个内容服务",
                icon = { Icon(Icons.Rounded.Explore, null) },
                onClick = onDiscover,
                modifier = Modifier.weight(1f),
            )
            HubActionCard(
                title = "媒体库",
                subtitle = "$libraryCount 个片库",
                icon = { Icon(Icons.Rounded.VideoLibrary, null) },
                onClick = onLibraries,
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HubActionCard(
                title = "网络媒体库",
                subtitle = "$storageCount 个存储",
                icon = { Icon(Icons.Rounded.Storage, null) },
                onClick = onNetworkStorages,
                modifier = Modifier.weight(1f),
            )
            HubActionCard(
                title = "控制台",
                subtitle = "功能与诊断",
                icon = { Icon(Icons.Rounded.Tune, null) },
                onClick = onSettings,
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HubActionCard(
                title = "影视仓",
                subtitle = "$sourceCount 个订阅",
                icon = { Icon(Icons.Rounded.Dns, null) },
                onClick = onSources,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun HubActionCard(
    title: String,
    subtitle: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        onClick = onClick,
        modifier = modifier.shadowTvFocus(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.66f),
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                Box(Modifier.padding(10.dp), contentAlignment = Alignment.Center) { icon() }
            }
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun MediaSectionRow(
    state: MainUiState,
    section: MediaSection,
    onPlay: (MediaItem) -> Unit,
    onFavorite: (MediaItem) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(section.title, style = MaterialTheme.typography.titleLarge)
                Text(
                    "${section.items.size} 部内容",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Icon(Icons.Rounded.PlayArrow, null, tint = MaterialTheme.colorScheme.primary)
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(section.items, key = MediaItem::id) { item ->
                HomePosterCard(state, item, onPlay, onFavorite)
            }
        }
    }
}

@Composable
private fun HomePosterCard(
    state: MainUiState,
    item: MediaItem,
    onPlay: (MediaItem) -> Unit,
    onFavorite: (MediaItem) -> Unit,
) {
    Column(Modifier.width(142.dp)) {
        Card(onClick = { onPlay(item) }) {
            Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f)) {
                EmbyArtwork(
                    state.session,
                    item.id,
                    item.name,
                    Modifier.fillMaxSize(),
                    imageTag = item.imageTag,
                )
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent, Color.Black.copy(alpha = 0.76f)))
                    )
                )
                Surface(
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.62f),
                ) {
                    IconButton(onClick = { onFavorite(item) }, modifier = Modifier.size(38.dp)) {
                        Icon(
                            Icons.Rounded.Favorite,
                            "收藏",
                            tint = if (item.favorite) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.72f),
                        )
                    }
                }
                if (item.playbackPositionTicks > 0) {
                    Text(
                        formatCompactDuration(item.playbackPositionTicks.embyTicksToMilliseconds()),
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.align(Alignment.BottomStart).padding(10.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(
            listOfNotNull(item.productionYear?.toString(), item.seriesName).joinToString(" · ").ifBlank { item.type },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun SeriesDetailScreen(state: MainUiState, viewModel: MainViewModel) {
    BackHandler(onBack = viewModel::back)
    val series = state.selectedSeries
    val context = LocalContext.current
    val marks = remember(context) { EpisodeWatchMarks(context) }
    val provider = state.session?.providerId
    var revision by remember(provider, series?.id) { mutableIntStateOf(0) }
    val today = java.time.LocalDate.now()
    val known = remember(state.detailEpisodes, series?.id, provider, today) {
        if (provider == null || series == null) emptyMap() else state.detailEpisodes.filter {
            it.seriesId == series.id && it.type == "Episode" && (it.seasonNumber ?: -1) >= 0 &&
                (it.episodeNumber ?: 0) > 0 && episodeHasAired(it.premiereDate, today)
        }.groupBy { requireNotNull(it.seasonNumber) }.mapValues { (_, episodes) ->
            episodes.map { episodeMarkKey(provider, it) }.distinct()
        }.toSortedMap()
    }
    val seen = remember(provider, state.detailEpisodes, revision) {
        if (provider == null) emptySet() else state.detailEpisodes.mapNotNullTo(mutableSetOf()) { episode ->
            val key = episodeMarkKey(provider, episode)
            key.takeIf { marks.watched(key) || episode.played && marks.read(key) == null }
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(150.dp),
        modifier = Modifier.fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            ScreenHeader(
                title = series?.name ?: "详情",
                subtitle = listOfNotNull(series?.productionYear?.toString(), series?.communityRating?.let { "评分 %.1f".format(it) })
                    .joinToString(" · ").ifBlank { "剧集与播放进度" },
                actionLabel = "返回封面墙",
                onAction = viewModel::back,
            )
        }
        if (series != null && provider != null && series.type == "Series") {
            item(span = { GridItemSpan(maxLineSpan) }) { SeriesCalendarControls(provider, series, state.detailEpisodes) }
        }
        series?.overview?.takeIf(String::isNotBlank)?.let { overview ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    )
                ) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(overview, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 6, overflow = TextOverflow.Ellipsis)
                        FilledTonalButton(onClick = { viewModel.toggleFavorite(series) }) {
                            Icon(Icons.Rounded.Favorite, null)
                            Spacer(Modifier.width(6.dp))
                            Text(if (series.favorite) "取消收藏" else "收藏")
                        }
                    }
                }
            }
        }
        known.forEach { (season, keys) ->
            item(span = { GridItemSpan(maxLineSpan) }, key = "season-$season") {
                val watched = keys.count(seen::contains)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("第 $season 季 · 已播中看过 $watched / ${keys.size}", Modifier.weight(1f))
                    TextButton(onClick = {
                        val account = provider ?: return@TextButton
                        val ids = keys.toSet()
                        marks.markEpisodes(account, state.detailEpisodes.filter { episodeMarkKey(account, it) in ids }, watched < keys.size)
                        revision++
                    }) {
                        Text(if (watched == keys.size) "清除本季已播标记" else "标记本季已播集")
                    }
                }
            }
        }
        gridItems(state.detailEpisodes, key = MediaItem::id) { episode ->
            Column {
            MediaPosterCard(
                session = state.session,
                item = episode,
                episodeLabel = episodeLabel(episode),
                progress = mediaProgress(episode),
                onClick = { viewModel.playEpisode(episode) },
                onFavorite = { viewModel.toggleFavorite(episode) },
                onOffline = { viewModel.downloadEmby(episode) },
            )
            if (provider != null && episode.type == "Episode" && episode.id.isNotBlank()) {
                val key = episodeMarkKey(provider, episode)
                TextButton(enabled = key in seen || episodeAirDate(episode.premiereDate) == null ||
                    episodeHasAired(episode.premiereDate, today), onClick = { marks.markEpisodes(provider, listOf(episode), key !in seen); revision++ }) {
                    Text(if (key in seen) "已看 · 撤销" else "标为已看")
                }
            }
            }
        }
        if (!state.isLoading && state.detailEpisodes.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { EmptyStatePanel("没有找到可播放的剧集") }
        }
    }
}

@Composable
internal fun ExternalSourcesScreen(
    state: MainUiState,
    viewModel: MainViewModel,
    onBack: () -> Unit = viewModel::back,
    onBrowseMdc: (() -> Unit)? = null,
    discoveryStatus: @Composable () -> Unit = {},
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching { readExternalSourceFile(context.contentResolver, uri) }
                    .onSuccess { (name, payload) ->
                        viewModel.importLocalExternalSource(uri.toString(), name, payload)
                    }
                    .onFailure { error ->
                        viewModel.reportExternalSourceError(error.message ?: "无法读取这个文件")
                    }
            }
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
        contentPadding = PaddingValues(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader(
                title = "影视仓",
                subtitle = "URL / 本地文件 · 导入后直接浏览",
                actionLabel = if (onBrowseMdc == null) "返回媒体中心" else "返回影视仓",
                onAction = onBack,
            )
        }
        item { discoveryStatus() }
        item {
            Card(
                modifier = Modifier.padding(horizontal = 20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
            ) {
                Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Rounded.AddLink, null, tint = MaterialTheme.colorScheme.primary)
                    Column {
                        Text("导入片源", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "支持 TVBox 配置、多仓目录和 M3U/TXT 直播订阅。",
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
        if (onBrowseMdc != null) item {
            TextButton(onClick = onBrowseMdc, modifier = Modifier.padding(horizontal = 20.dp)) { Text("浏览 MDC 片源") }
        }
        item {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = state.sourceUrl,
                    onValueChange = viewModel::updateSourceUrl,
                    label = { Text("配置或直播订阅地址") },
                    placeholder = { Text("https://example.com/config.json") },
                    leadingIcon = { Icon(Icons.Rounded.AddLink, null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = state.sourceAllowInsecureHttp,
                        onCheckedChange = viewModel::updateSourceAllowInsecure,
                    )
                    Text(
                        "允许 HTTP 主地址及其二级源（仅勾选你信任的配置）",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(
                    onClick = viewModel::addExternalSource,
                    enabled = state.sourceUrl.isNotBlank() && !state.isInspectingSource,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                ) {
                    Text(if (state.isInspectingSource) "正在导入并展开直播…" else "从 URL 导入")
                }
                OutlinedButton(
                    onClick = {
                        filePicker.launch(
                            arrayOf(
                                "application/json",
                                "application/x-mpegURL",
                                "audio/x-mpegurl",
                                "text/plain",
                                "*/*",
                            )
                        )
                    },
                    enabled = !state.isInspectingSource,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                ) {
                    Icon(Icons.Rounded.FolderOpen, null)
                    Spacer(Modifier.width(8.dp))
                    Text("从本地文件导入")
                }
                state.externalSourceReadError?.let { TextButton(onClick = viewModel::refreshExternalSources) { Text("$it · 重试") } }
                state.errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }
        if (state.externalSources.isEmpty()) {
            item {
                EmptyStatePanel(
                    "还没有外部订阅；Shadow 不会预置或分发内容源",
                    Modifier.padding(horizontal = 20.dp),
                )
            }
        }
        items(state.externalSources, key = ExternalSourceSummary::id) { source ->
            ExternalSourceCard(
                source = source,
                onOpen = { viewModel.openExternalSource(source) },
                onRemove = { viewModel.removeExternalSource(source.id) },
            )
        }
    }
}

@Composable
private fun ExternalSourceCard(
    source: ExternalSourceSummary,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    Card(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).shadowTvFocus(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                Icon(
                    if (source.kind == ExternalSourceKind.LIVE_PLAYLIST) Icons.Rounded.LiveTv else Icons.Rounded.Storage,
                    null,
                    modifier = Modifier.padding(12.dp).size(24.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(source.name.withoutEmoji(), style = MaterialTheme.typography.titleMedium)
                Text(
                    source.url,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    when (source.kind) {
                        ExternalSourceKind.LIVE_PLAYLIST -> "${source.liveCount} 个直播条目"
                        ExternalSourceKind.DECLARATIVE -> "${source.siteCount} 个仓库入口"
                        ExternalSourceKind.TVBOX_CONFIG -> "${source.siteCount} 个站点 · ${source.liveCount} 个直播配置"
                    },
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelMedium,
                )
                if (source.runtimeRequiredCount > 0) {
                    Text(
                        "${source.runtimeRequiredCount} 个站点需要隔离运行时，当前不会执行",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            IconButton(onClick = onRemove) {
                Icon(Icons.Rounded.DeleteOutline, "移除订阅", tint = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
internal fun ExternalItemsScreen(state: MainUiState, viewModel: MainViewModel) {
    val guide = viewModel.liveGuide.state.collectAsStateWithLifecycle().value
    val source = state.selectedExternalSource
    val now by rememberGuideTime()
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var scheduleId by rememberSaveable(source?.id) { mutableStateOf<String?>(null) }
    var programQuery by rememberSaveable(source?.id) { mutableStateOf("") }
    val schedule = scheduleId?.let { id -> state.externalEntries.find { it.id == id } }
    BackHandler { if (schedule != null) scheduleId = null else viewModel.back() }
    var catalogs by remember(source?.id) { mutableStateOf<List<MediaProvider>?>(null) }
    LaunchedEffect(source) {
        try { catalogs = source?.let { viewModel.externalCatalogs(it.id) }.orEmpty() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { catalogs = emptyList() }
    }
    if (schedule != null) {
        LiveSchedule(schedule, guide.livePrograms[schedule.epgId].orEmpty(), programQuery, now,
            source?.allowInsecureHttp == true, { scheduleId = null }, viewModel::playExternalEntry, viewModel::playCatchup)
        return
    }
    val query = state.externalQuery.trim()
    val hits = rememberGuideMatches(guide.livePrograms, query, now)
    val groups = remember(state.liveChannels) {
        state.liveChannels.mapNotNull(LiveChannel::group).distinct().sorted()
    }
    val favoritePrefix = "external:${source?.id}:"
    val filteredChannels = remember(
        state.liveChannels,
        query, hits, favoritePrefix,
        state.externalGroup,
        guide.liveFavoriteKeys,
    ) {
        state.liveChannels.filter { channel ->
            val matchesQuery = query.isBlank() ||
                channel.title.contains(query, true) || channel.group.orEmpty().contains(query, true) ||
                hits?.get(channel.epgId) != null
            val matchesGroup = when (state.externalGroup) {
                null -> true
                LIVE_FAVORITES_FILTER -> "$favoritePrefix${channel.id}" in guide.liveFavoriteKeys
                else -> channel.group == state.externalGroup
            }
            matchesQuery && matchesGroup
        }
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
        contentPadding = PaddingValues(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader(
                title = source?.name ?: "直播中心",
                subtitle = if (state.liveChannels.isEmpty()) "" else
                    "${state.liveChannels.size} 个频道 · ${state.externalEntries.size} 条线路",
                actionLabel = if (state.externalFromLiveHome) "返回直播" else "返回影视仓",
                onAction = viewModel::back,
            )
        }
        if (!catalogs.isNullOrEmpty()) item {
            ImportedVodCatalog(catalogs.orEmpty(), viewModel)
        }
        if (state.liveChannels.isNotEmpty()) {
        item {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = state.externalQuery,
                    onValueChange = viewModel::updateExternalQuery,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(if (guide.livePrograms.isEmpty()) "搜索频道" else "搜索频道或节目") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    trailingIcon = { if (state.externalQuery.isNotEmpty()) IconButton(onClick = {
                        viewModel.updateExternalQuery("")
                    }) { Icon(Icons.Rounded.Close, "清空频道搜索") } },
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        FilterChip(
                            selected = state.externalGroup == null,
                            onClick = { viewModel.setExternalGroup(null) },
                            label = { Text("全部") },
                        )
                    }
                    item {
                        FilterChip(
                            selected = state.externalGroup == LIVE_FAVORITES_FILTER,
                            onClick = { viewModel.setExternalGroup(LIVE_FAVORITES_FILTER) },
                            label = { Text("收藏") },
                            leadingIcon = { Icon(Icons.Rounded.Star, null, Modifier.size(18.dp)) },
                        )
                    }
                    items(groups, key = { it }) { group ->
                        FilterChip(
                            selected = state.externalGroup == group,
                            onClick = { viewModel.setExternalGroup(group) },
                            label = { Text(group.withoutEmoji()) },
                        )
                    }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (guide.isLoadingGuide) "正在更新节目单" else guide.liveGuideMessage.orEmpty(),
                    Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
                if (source != null && state.externalEntries.any { !it.epgUrl.isNullOrBlank() && it.epgId != null }) {
                    IconButton(onClick = { viewModel.liveGuide.load(source, state.externalEntries) },
                        enabled = !guide.isLoadingGuide) { Icon(Icons.Rounded.Refresh, "刷新节目单") }
                }
            }
            if (guide.isLoadingGuide || hits == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp))
        }
        }
        if (state.externalEntries.isEmpty() && catalogs?.isEmpty() == true) {
            item {
                EmptyStatePanel(
                    when (source?.kind) {
                        ExternalSourceKind.TVBOX_CONFIG ->
                            "这个配置没有可直接访问的影视站点或直播频道。"
                        ExternalSourceKind.DECLARATIVE ->
                            "这个多仓目录没有可直接访问的影视站点或直播频道。"
                        else -> "这个视频源没有找到有效的 HTTP(S) 播放地址"
                    },
                    Modifier.padding(horizontal = 20.dp),
                )
            }
        }
        if (state.liveChannels.isNotEmpty() && hits != null && filteredChannels.isEmpty()) {
            item { EmptyStatePanel("没有符合当前筛选条件的频道", Modifier.padding(horizontal = 20.dp)) }
        }
        items(filteredChannels, key = LiveChannel::id) { channel ->
            val programs = channel.epgId?.let(guide.livePrograms::get).orEmpty()
            val stableKey = "$favoritePrefix${channel.id}"
            LiveChannelCard(
                channel = channel,
                programs = programs,
                now = now,
                allowHttp = source?.allowInsecureHttp == true,
                match = hits?.get(channel.epgId),
                onSchedule = { stream, search ->
                    programQuery = if (search) query else ""
                    scheduleId = stream.id
                },
                favorite = stableKey in guide.liveFavoriteKeys,
                onPlay = viewModel::playExternalEntry,
                lineDescription = viewModel::liveLineDescription,
                onFavorite = { viewModel.toggleLiveFavorite(channel) },
                onCatchup = viewModel::playCatchup,
            )
        }
    }
}

@Composable
private fun ImportedVodCatalog(providers: List<MediaProvider>, viewModel: MainViewModel) {
    var site by rememberSaveable { mutableStateOf("") }
    var input by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableStateOf("1") }
    var result by remember { mutableStateOf<UnifiedMediaPage?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    val provider = providers.firstOrNull { it.descriptor.id == site } ?: providers.first()
    LaunchedEffect(provider, query, page, retry) {
        result = null
        error = null
        try {
            result = if (query.isBlank()) provider.browse(ProviderBrowseRequest(pageToken = page))
            else provider.search(ProviderSearchRequest(query, pageToken = page))
            ensureActive()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "影视目录读取失败" }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        ChoiceMenu(provider.descriptor.name, providers.map { MdcTvBoxChoice(it.descriptor.id, it.descriptor.name) }) {
            site = it
            page = "1"
        }
        OutlinedTextField(input, { input = it.take(200) }, singleLine = true, label = { Text("片名") },
            modifier = Modifier.fillMaxWidth())
        TextButton(onClick = { query = input.trim(); page = "1"; retry++ }) { Text("搜索本站") }
        val loaded = result
        when {
            error != null -> {
                Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { retry++ }) { Text("重试") }
            }
            loaded == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            loaded.items.isEmpty() -> Text("没有找到影片")
            else -> {
                loaded.items.distinctBy { it.key }.forEach { film ->
                    TextButton(onClick = { viewModel.openUnifiedItem(film) }, modifier = Modifier.fillMaxWidth()) {
                        Text(film.title)
                    }
                }
                Row {
                    TextButton(onClick = { page = (page.toInt() - 1).toString() }, enabled = page != "1") { Text("上一页") }
                    loaded.nextPageToken?.let { next -> TextButton(onClick = { page = next }) { Text("下一页") } }
                }
            }
        }
    }
}

@Composable
internal fun LiveChannelCard(
    channel: LiveChannel,
    programs: List<LiveProgram>,
    now: Long,
    allowHttp: Boolean,
    match: LiveProgram?,
    onSchedule: (ExternalMediaEntry, Boolean) -> Unit,
    favorite: Boolean,
    onPlay: (ExternalMediaEntry) -> Unit,
    lineDescription: (ExternalMediaEntry) -> String,
    onFavorite: () -> Unit,
    onCatchup: (ExternalMediaEntry, LiveProgram) -> Unit,
) {
    var selectedStream by rememberSaveable(channel.id, channel.streams.size) { mutableIntStateOf(0) }
    val stream = channel.streams.getOrElse(selectedStream) { channel.streams.first() }
    val current = programs.firstOrNull { it.onAir(now) }
    val next = programs.firstOrNull { it.startEpochMs >= (current?.endEpochMs ?: now) }
    val catchup = remember(programs, now, stream, allowHttp) {
        if (stream.catchupSource.isNullOrBlank()) emptyList() else programs.asReversed().asSequence()
            .filter { it.endEpochMs <= now }.take(3)
            .filter { com.shadow.media.network.CatchupUrlResolver.resolve(stream, it, now, allowHttp) != null }.toList()
    }
    Card(
        onClick = { onPlay(stream) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).shadowTvFocus(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.size(58.dp).clip(MaterialTheme.shapes.medium),
                ) {
                    if (channel.logoUrl != null) {
                        AsyncImage(
                            model = channel.logoUrl,
                            contentDescription = channel.title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.padding(6.dp),
                        )
                    } else {
                        Icon(Icons.Rounded.LiveTv, null, modifier = Modifier.padding(15.dp))
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(channel.title.withoutEmoji(), style = MaterialTheme.typography.titleMedium)
                    channel.group?.let {
                        Text(it.withoutEmoji(), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    }
                    Text(
                        current?.let { "直播中 · ${it.title.withoutEmoji()}" } ?: "实时直播",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onFavorite) {
                    Icon(
                        if (favorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                        if (favorite) "取消收藏" else "收藏频道",
                        tint = if (favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(Icons.Rounded.PlayArrow, "播放")
            }
            current?.let { program ->
                val progress = ((now - program.startEpochMs).toFloat() /
                    (program.endEpochMs - program.startEpochMs).coerceAtLeast(1)).coerceIn(0f, 1f)
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatLiveTime(program.startEpochMs), style = MaterialTheme.typography.labelSmall)
                    Text(formatLiveTime(program.endEpochMs), style = MaterialTheme.typography.labelSmall)
                }
            }
            next?.let {
                Text(
                    "接下来 ${formatLiveTime(it.startEpochMs)} · ${it.title.withoutEmoji()}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (channel.streams.size > 1) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(channel.streams.indices.toList(), key = { channel.streams[it].id }) { index ->
                        FilterChip(
                            selected = selectedStream == index,
                            onClick = { selectedStream = index },
                            label = { Text("线路 ${index + 1} · ${lineDescription(channel.streams[index])}") },
                            leadingIcon = if (index == selectedStream) {
                                { Icon(Icons.Rounded.SwapHoriz, null, Modifier.size(18.dp)) }
                            } else null,
                        )
                    }
                }
            }
            if (programs.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (match != null) "匹配 · ${match.title.withoutEmoji()}" else
                        current?.let { "还剩 ${(it.endEpochMs - now + 59_999) / 60_000} 分钟" } ?: "${programs.size} 个节目",
                        Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge)
                    OutlinedButton(onClick = { onSchedule(stream, match != null) }) {
                        Text(if (match != null) "查看匹配" else "节目单")
                    }
                }
            }
            if (catchup.isNotEmpty()) {
                val replayRow = androidx.compose.runtime.key(stream.id, catchup.first().startEpochMs) {
                    androidx.compose.foundation.lazy.rememberLazyListState()
                }
                LazyRow(state = replayRow, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(catchup, key = { it.startEpochMs }) { program ->
                        FilledTonalButton(onClick = { onCatchup(stream, program) }) {
                            Icon(Icons.Rounded.History, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("${formatLiveTime(program.startEpochMs)} ${program.title.withoutEmoji()}", maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

private const val LIVE_FAVORITES_FILTER = "__favorites__"

private suspend fun readExternalSourceFile(
    resolver: ContentResolver,
    uri: Uri,
): Pair<String, String> = withContext(Dispatchers.IO) {
    val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: uri.lastPathSegment ?: "本地视频源"
    val bytes = resolver.openInputStream(uri)?.use { it.readLimitedBytes(MAX_EXTERNAL_SOURCE_BYTES) }
        ?: throw IOException("无法打开这个文件")
    displayName to bytes.decodeToString()
}

private fun InputStream.readLimitedBytes(maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream(minOf(maxBytes, EXTERNAL_SOURCE_BUFFER_SIZE))
    val buffer = ByteArray(EXTERNAL_SOURCE_BUFFER_SIZE)
    var total = 0
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) throw IOException("配置超过 2 MiB 安全上限")
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}

private const val MAX_EXTERNAL_SOURCE_BYTES = 2 * 1024 * 1024
private const val EXTERNAL_SOURCE_BUFFER_SIZE = 8 * 1024

private fun episodeLabel(item: MediaItem): String = (if (item.nextUp) "下一集 · " else "") + if (item.seriesName != null) {
    "${item.seriesName} · S${item.seasonNumber ?: 0}E${item.episodeNumber ?: 0}"
} else item.type

private fun mediaProgress(item: MediaItem): Float {
    val duration = item.runTimeTicks ?: return 0f
    if (duration <= 0) return 0f
    return (item.playbackPositionTicks.toDouble() / duration).toFloat().coerceIn(0f, 1f)
}

private fun formatCompactDuration(milliseconds: Long): String {
    val minutes = milliseconds / 60_000
    return if (minutes >= 60) "${minutes / 60}h ${minutes % 60}m" else "${minutes}m"
}
