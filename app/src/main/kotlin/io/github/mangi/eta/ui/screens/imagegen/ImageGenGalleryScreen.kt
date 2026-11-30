package io.github.mangi.eta.ui.screens.imagegen

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.imagegen.GeneratedImageRecord
import io.github.mangi.eta.agent.imagegen.GeneratedImageStore
import io.github.mangi.eta.agent.videogen.GeneratedVideoRecord
import io.github.mangi.eta.agent.videogen.GeneratedVideoStore
import io.github.mangi.eta.ui.components.ChatVideoPlayerDialog
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.LocalChatImagePreviewer
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.TopBarActionButton
import io.github.mangi.eta.ui.components.chat.rememberChatImageBitmap
import io.github.mangi.eta.ui.components.chat.videoActionLabelRes
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.formatVideoDuration
import io.github.mangi.eta.ui.components.rememberChatVideoThumbnail
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.Delete
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class GalleryFilter {
    ALL,
    IMAGES,
    VIDEOS,
}

private sealed interface GalleryMediaItem {
    val key: String
    val createdAtMs: Long

    data class Image(val record: GeneratedImageRecord) : GalleryMediaItem {
        override val key: String get() = "img_${record.id}"
        override val createdAtMs: Long get() = record.createdAt
    }

    data class Video(val record: GeneratedVideoRecord) : GalleryMediaItem {
        override val key: String get() = "vid_${record.id}"
        override val createdAtMs: Long get() = record.createdAtMs
    }
}

@Composable
internal fun ImageGenGalleryScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val previewer = LocalChatImagePreviewer.current

    var imageRecords by remember { mutableStateOf<List<GeneratedImageRecord>>(emptyList()) }
    var videoRecords by remember { mutableStateOf<List<GeneratedVideoRecord>>(emptyList()) }
    var imageBytes by remember { mutableLongStateOf(0L) }
    var videoBytes by remember { mutableLongStateOf(0L) }
    var filter by remember { mutableStateOf(GalleryFilter.ALL) }
    var confirmClearAll by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<GalleryMediaItem?>(null) }
    var retainedDelete by remember { mutableStateOf<GalleryMediaItem?>(null) }
    if (pendingDelete != null) retainedDelete = pendingDelete
    var playingVideo by remember { mutableStateOf<GeneratedVideoRecord?>(null) }
    val itemBounds = remember { mutableStateMapOf<Int, Rect>() }

    fun reload() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val imgs = GeneratedImageStore.listRecords(context)
                val vids = GeneratedVideoStore.loadAll(context)
                val imgB = GeneratedImageStore.totalStorageBytes(context)
                val vidB = GeneratedVideoStore.totalStorageBytes(context)
                listOf(imgs, vids, imgB, vidB)
            }
            @Suppress("UNCHECKED_CAST")
            imageRecords = loaded[0] as List<GeneratedImageRecord>
            @Suppress("UNCHECKED_CAST")
            videoRecords = loaded[1] as List<GeneratedVideoRecord>
            imageBytes = loaded[2] as Long
            videoBytes = loaded[3] as Long
        }
    }

    LaunchedEffect(Unit) { reload() }

    val allItems = remember(imageRecords, videoRecords) {
        (imageRecords.map { GalleryMediaItem.Image(it) } + videoRecords.map { GalleryMediaItem.Video(it) })
            .sortedByDescending { it.createdAtMs }
    }
    val visibleItems = remember(filter, allItems, imageRecords, videoRecords) {
        when (filter) {
            GalleryFilter.ALL -> allItems
            GalleryFilter.IMAGES -> imageRecords.map { GalleryMediaItem.Image(it) }
            GalleryFilter.VIDEOS -> videoRecords.map { GalleryMediaItem.Video(it) }
        }
    }
    val activeBytes = when (filter) {
        GalleryFilter.ALL -> imageBytes + videoBytes
        GalleryFilter.IMAGES -> imageBytes
        GalleryFilter.VIDEOS -> videoBytes
    }

    val imagePaths = remember(imageRecords) { imageRecords.map { it.filePath } }
    val imageIndexById = remember(imageRecords) {
        imageRecords.mapIndexed { idx, rec -> rec.id to idx }.toMap()
    }
    val openImageAt: (Int) -> Unit = { idx ->
        previewer?.open(
            images = imagePaths,
            initialIndex = idx,
            groupKey = "image_gen_gallery",
            sourceBoundsProvider = { page -> itemBounds[page] },
            sourceCornerRadius = 14.dp,
        )
    }

    val deleteSingle: (GalleryMediaItem) -> Unit = { item ->
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                when (item) {
                    is GalleryMediaItem.Image -> GeneratedImageStore.deleteRecord(context, item.record.filePath)
                    is GalleryMediaItem.Video -> GeneratedVideoStore.deleteById(context, item.record.id)
                }
            }
            pendingDelete = null
            reload()
            val msg = resources.getString(
                if (ok) R.string.imagegen_gallery_deleted else R.string.imagegen_gallery_delete_failed,
            )
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    val clearActiveTab: () -> Unit = {
        scope.launch {
            val count = withContext(Dispatchers.IO) {
                when (filter) {
                    GalleryFilter.ALL -> GeneratedImageStore.clearAll(context) + GeneratedVideoStore.clearAll(context)
                    GalleryFilter.IMAGES -> GeneratedImageStore.clearAll(context)
                    GalleryFilter.VIDEOS -> GeneratedVideoStore.clearAll(context)
                }
            }
            confirmClearAll = false
            reload()
            val msg = when {
                count <= 0 -> resources.getString(R.string.media_gallery_nothing_to_clear)
                filter == GalleryFilter.IMAGES ->
                    resources.getQuantityString(R.plurals.imagegen_gallery_cleared, count, count)
                filter == GalleryFilter.VIDEOS ->
                    resources.getString(R.string.media_gallery_cleared_videos, count)
                else ->
                    resources.getString(R.string.media_gallery_cleared_items, count)
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    val rows = remember(visibleItems) { visibleItems.chunked(2) }

    ScaffoldPage(
        title = stringResource(R.string.image_gen_gallery_title),
        onBack = onBack,
        actions = {
            if (visibleItems.isNotEmpty()) {
                TopBarActionButton(
                    icon = MiuixIcons.Glass.Delete,
                    contentDescription = stringResource(R.string.imagegen_gallery_clear_all_desc),
                    onClick = { confirmClearAll = true },
                )
            }
        },
        overlay = {
            val backdrop = currentGlassOverlayBackdrop()
            val clearTitle = when (filter) {
                GalleryFilter.ALL -> stringResource(R.string.media_gallery_clear_all_title)
                GalleryFilter.IMAGES -> stringResource(R.string.imagegen_gallery_clear_title)
                GalleryFilter.VIDEOS -> stringResource(R.string.media_gallery_clear_videos_title)
            }
            val clearSummary = when (filter) {
                GalleryFilter.ALL -> stringResource(
                    R.string.media_gallery_clear_all_message,
                    visibleItems.size,
                    formatImageStorageSize(activeBytes),
                )
                GalleryFilter.IMAGES -> pluralStringResource(
                    R.plurals.imagegen_gallery_clear_message,
                    visibleItems.size,
                    visibleItems.size,
                    formatImageStorageSize(activeBytes),
                )
                GalleryFilter.VIDEOS -> stringResource(
                    R.string.media_gallery_clear_videos_message,
                    visibleItems.size,
                    formatImageStorageSize(activeBytes),
                )
            }
            GlassDialog(
                show = confirmClearAll,
                title = clearTitle,
                summary = clearSummary,
                backdrop = backdrop,
                onDismissRequest = { confirmClearAll = false },
            ) {
                DialogActions(
                    cancelText = stringResource(R.string.action_cancel),
                    confirmText = stringResource(R.string.imagegen_action_clear),
                    destructive = true,
                    onCancel = { confirmClearAll = false },
                    onConfirm = clearActiveTab,
                )
            }

            val activeDelete = pendingDelete ?: retainedDelete
            val deleteTitle = when (activeDelete) {
                is GalleryMediaItem.Video -> stringResource(R.string.media_gallery_delete_video_title)
                else -> stringResource(R.string.imagegen_gallery_delete_title)
            }
            val deleteMessage = when (activeDelete) {
                is GalleryMediaItem.Video -> stringResource(R.string.media_gallery_delete_video_message)
                else -> stringResource(R.string.imagegen_gallery_delete_message)
            }
            GlassDialog(
                show = pendingDelete != null,
                title = deleteTitle,
                summary = deleteMessage,
                backdrop = backdrop,
                onDismissRequest = { pendingDelete = null },
                onDismissFinished = { if (pendingDelete == null) retainedDelete = null },
            ) {
                DialogActions(
                    cancelText = stringResource(R.string.action_cancel),
                    confirmText = stringResource(R.string.action_delete),
                    destructive = true,
                    confirmEnabled = activeDelete != null,
                    onCancel = { pendingDelete = null },
                    onConfirm = { activeDelete?.let(deleteSingle) },
                )
            }
        },
    ) {
        item(key = "filter_chips") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(top = 6.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GalleryFilterChip(
                    label = stringResource(R.string.media_gallery_tab_all, allItems.size),
                    selected = filter == GalleryFilter.ALL,
                    onClick = { filter = GalleryFilter.ALL },
                )
                GalleryFilterChip(
                    label = stringResource(R.string.media_gallery_tab_images, imageRecords.size),
                    selected = filter == GalleryFilter.IMAGES,
                    onClick = { filter = GalleryFilter.IMAGES },
                )
                GalleryFilterChip(
                    label = stringResource(R.string.media_gallery_tab_videos, videoRecords.size),
                    selected = filter == GalleryFilter.VIDEOS,
                    onClick = { filter = GalleryFilter.VIDEOS },
                )
            }
        }

        if (visibleItems.isEmpty()) {
            item(key = "empty_${filter.name}") {
                val (emptyIcon, emptyTitle, emptySummary) = when (filter) {
                    GalleryFilter.ALL -> Triple(
                        Icons.Rounded.PhotoLibrary,
                        stringResource(R.string.media_gallery_empty_all_title),
                        stringResource(R.string.media_gallery_empty_all_summary),
                    )
                    GalleryFilter.IMAGES -> Triple(
                        Icons.Rounded.PhotoLibrary,
                        stringResource(R.string.imagegen_gallery_empty_title),
                        stringResource(R.string.imagegen_gallery_empty_summary),
                    )
                    GalleryFilter.VIDEOS -> Triple(
                        Icons.Rounded.VideoLibrary,
                        stringResource(R.string.media_gallery_empty_videos_title),
                        stringResource(R.string.media_gallery_empty_videos_summary),
                    )
                }
                ListEmptyState(
                    icon = emptyIcon,
                    title = emptyTitle,
                    summary = emptySummary,
                )
            }
        } else {
            item(key = "summary") {
                Text(
                    text = stringResource(
                        R.string.media_gallery_header_summary,
                        visibleItems.size,
                        formatImageStorageSize(activeBytes),
                    ),
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            items(rows.size, key = { idx -> rows[idx].first().key }) { rowIdx ->
                val rowItems = rows[rowIdx]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowItems.forEach { item ->
                        when (item) {
                            is GalleryMediaItem.Image -> {
                                val imageIdx = imageIndexById[item.record.id] ?: 0
                                GalleryImageTile(
                                    record = item.record,
                                    index = imageIdx,
                                    modifier = Modifier.weight(1f),
                                    onBoundsChanged = { itemBounds[imageIdx] = it },
                                    onClick = { openImageAt(imageIdx) },
                                    onDelete = { pendingDelete = item },
                                )
                            }
                            is GalleryMediaItem.Video -> {
                                GalleryVideoTile(
                                    record = item.record,
                                    modifier = Modifier.weight(1f),
                                    onClick = { playingVideo = item.record },
                                    onDelete = { pendingDelete = item },
                                )
                            }
                        }
                    }
                    if (rowItems.size == 1) Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }

    playingVideo?.let { rec ->
        ChatVideoPlayerDialog(
            source = rec.filePath,
            videoIdOrPath = rec.id,
            title = rec.prompt.takeIf { it.isNotBlank() } ?: stringResource(videoActionLabelRes(rec.action)),
            onDismiss = { playingVideo = null },
        )
    }
}

@Composable
private fun GalleryFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(
                if (selected) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.surfaceContainerHigh,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = if (selected) {
                MiuixTheme.colorScheme.onPrimary
            } else {
                MiuixTheme.colorScheme.onSurface
            },
        )
    }
}

@Composable
private fun GalleryImageTile(
    record: GeneratedImageRecord,
    index: Int,
    modifier: Modifier = Modifier,
    onBoundsChanged: (Rect) -> Unit,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val previewer = LocalChatImagePreviewer.current
    val bitmap = rememberChatImageBitmap(record.filePath, maxDimensionPx = 560)
    val dateLabel = remember(record.createdAt) {
        SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(record.createdAt))
    }
    val cardBg = MiuixTheme.colorScheme.surfaceContainerHigh
    val titleColor = MiuixTheme.colorScheme.onSurface
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(cardBg),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .onGloballyPositioned { coords ->
                    if (coords.isAttached) onBoundsChanged(coords.boundsInWindow())
                }
                .graphicsLayer {
                    alpha = if (previewer?.isPresenting("image_gen_gallery", index) == true) 0f else 1f
                }
                .clickable(onClick = onClick),
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = record.prompt.ifBlank { stringResource(R.string.imagegen_generated_image_desc) },
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                val deleteImageDesc = stringResource(R.string.imagegen_gallery_delete_image_desc)
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = deleteImageDesc,
                    tint = Color.White,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = record.prompt.ifBlank { stringResource(R.string.imagegen_gallery_no_prompt) },
                fontSize = 12.sp,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = listOfNotNull(
                    record.model.takeIf { it.isNotBlank() },
                    dateLabel,
                ).joinToString(" · "),
                fontSize = 10.sp,
                color = summaryColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun GalleryVideoTile(
    record: GeneratedVideoRecord,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val thumbnail = rememberChatVideoThumbnail(record.filePath)
    val dateLabel = remember(record.createdAtMs) {
        SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(record.createdAtMs))
    }
    val actionLabel = stringResource(videoActionLabelRes(record.action))
    val effectiveDurationMs = record.durationMs.takeIf { it > 0L } ?: (thumbnail?.durationMs ?: 0L)
    val cardBg = MiuixTheme.colorScheme.surfaceContainerHigh
    val titleColor = MiuixTheme.colorScheme.onSurface
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(cardBg),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .background(MiuixTheme.colorScheme.surfaceContainer)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (thumbnail != null) {
                Image(
                    bitmap = thumbnail.bitmap,
                    contentDescription = record.prompt.ifBlank { stringResource(R.string.videogen_generated_video_desc) },
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            // 播放角标
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.56f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(R.string.ui_misc_markdown_play_video),
                    tint = Color.White,
                    modifier = Modifier.size(24.dp),
                )
            }
            // 左上角模型/动作角标
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Color.Black.copy(alpha = 0.54f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = actionLabel,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                )
            }
            // 右下角时长胶囊 m:ss
            if (effectiveDurationMs >= 1000L) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = formatVideoDuration(effectiveDurationMs),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                    )
                }
            }
            // 右上角删除按钮
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = stringResource(R.string.media_gallery_delete_video_desc),
                    tint = Color.White,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = record.prompt.ifBlank { actionLabel },
                fontSize = 12.sp,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = listOfNotNull(
                    record.model.takeIf { it.isNotBlank() },
                    dateLabel,
                ).joinToString(" · "),
                fontSize = 10.sp,
                color = summaryColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
