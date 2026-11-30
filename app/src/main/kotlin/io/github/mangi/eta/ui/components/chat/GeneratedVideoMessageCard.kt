package io.github.mangi.eta.ui.components.chat

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.videogen.GeneratedVideoActivityPayload
import io.github.mangi.eta.agent.videogen.GeneratedVideoStore
import io.github.mangi.eta.ui.components.ChatVideoPlayerDialog
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusWarning
import io.github.mangi.eta.ui.components.formatVideoDuration
import io.github.mangi.eta.ui.components.rememberChatVideoThumbnail
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import io.github.mangi.eta.ui.screens.imagegen.formatImageStorageSize
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

@StringRes
internal fun videoActionLabelRes(action: String?): Int = when (action?.trim()?.lowercase()) {
    "extend" -> R.string.videogen_action_extend
    "edit" -> R.string.videogen_action_edit
    "upscale" -> R.string.videogen_action_upscale
    "assemble", "concat" -> R.string.videogen_action_concat
    "chain" -> R.string.videogen_action_chain
    else -> R.string.videogen_action_generate
}

/**
 * 聊天流中的原生 AI 生视频卡片（脱离工作过程折叠条，直接展示在对话正文）。
 *
 * - Running: 动作标签、规格胶囊、分段进度、实时计时与提示词预览；
 * - Completed: 首帧缩略图 + 播放按钮 + 时长胶囊，点击进入全屏播放器，支持保存相册、分享与展开详情；
 * - Failed / Cancelled: 错误提示、扣费状态与排查建议；若存在部分已完成片段（如连拍中途失败），仍同时渲染可播放片段。
 */
@Composable
internal fun GeneratedVideoMessageCard(
    message: ToolActivityMessageUi,
    assistantOverlay: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val payload = remember(message.command) { GeneratedVideoActivityPayload.decode(message.command) }
    val horizontalPad = if (assistantOverlay) 14.dp else 20.dp
    val maxWidth = if (assistantOverlay) 276.dp else 324.dp

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPad, vertical = 6.dp),
    ) {
        when (message.status) {
            ToolActivityStatusUi.Running -> {
                VideoGeneratingPlaceholderCard(
                    messageId = message.id,
                    payload = payload,
                    maxWidth = maxWidth,
                )
            }

            ToolActivityStatusUi.Success -> {
                val videos = payload?.videos.orEmpty()
                if (videos.isNotEmpty() && payload != null) {
                    GeneratedVideosContentCard(
                        messageId = message.id,
                        payload = payload,
                        assistantOverlay = assistantOverlay,
                        maxWidth = maxWidth,
                    )
                } else {
                    GeneratedVideoStatusNotice(
                        isError = false,
                        isCancelled = false,
                        title = message.resultSummary ?: stringResource(R.string.videogen_card_completed),
                        detail = payload?.prompt,
                        charged = payload?.charged,
                        remediationHint = payload?.remediationHint,
                        maxWidth = maxWidth,
                    )
                }
            }

            ToolActivityStatusUi.Failed, ToolActivityStatusUi.Unknown -> {
                val isCancelled = payload?.status.equals("cancelled", ignoreCase = true)
                val actionLabel = stringResource(videoActionLabelRes(payload?.action))
                val baseTitle = stringResource(
                    if (isCancelled) R.string.videogen_card_cancelled else R.string.videogen_card_failed,
                )
                val title = if (!payload?.action.isNullOrBlank() && payload.action != "generate") {
                    "$actionLabel · $baseTitle"
                } else {
                    baseTitle
                }
                val detail = payload?.error
                    ?: message.outcomeLine()
                    ?: message.resultSummary
                    ?: baseTitle
                val partialVideos = payload?.videos.orEmpty()

                Column(
                    modifier = Modifier
                        .widthIn(max = maxWidth)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GeneratedVideoStatusNotice(
                        isError = !isCancelled,
                        isCancelled = isCancelled,
                        title = title,
                        detail = if (partialVideos.isNotEmpty()) {
                            listOfNotNull(
                                detail.takeIf { it.isNotBlank() },
                                stringResource(R.string.videogen_card_partial_notice),
                            ).joinToString("\n")
                        } else {
                            detail
                        },
                        charged = payload?.charged,
                        remediationHint = payload?.remediationHint,
                        maxWidth = maxWidth,
                    )
                    if (partialVideos.isNotEmpty() && payload != null) {
                        GeneratedVideosContentCard(
                            messageId = message.id,
                            payload = payload,
                            assistantOverlay = assistantOverlay,
                            maxWidth = maxWidth,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VideoGeneratingPlaceholderCard(
    messageId: String,
    payload: GeneratedVideoActivityPayload?,
    maxWidth: androidx.compose.ui.unit.Dp,
) {
    var elapsedSeconds by remember(messageId) { mutableIntStateOf(0) }
    LaunchedEffect(messageId) {
        while (true) {
            delay(1_000L)
            elapsedSeconds += 1
        }
    }
    val transition = rememberInfiniteTransition(label = "gen_vid_shimmer")
    val pulse by transition.animateFloat(
        initialValue = 0.36f,
        targetValue = 0.86f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1250, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "gen_vid_pulse",
    )

    val aspectRatio = remember(payload?.aspectRatio) { parseVideoPlaceholderRatio(payload?.aspectRatio) }
    val surfaceBg = MiuixTheme.colorScheme.surfaceContainerHigh
    val accent = MiuixTheme.colorScheme.primary
    val titleColor = MiuixTheme.colorScheme.onSurface
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val actionLabel = stringResource(videoActionLabelRes(payload?.action))

    val specChips = remember(payload) {
        buildList {
            payload?.model?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            payload?.aspectRatio?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            payload?.durationSec?.takeIf { it > 0 }?.let { add("${it}s") }
            payload?.resolution?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    val chainLabel = when {
        payload?.completedLinks != null && payload.totalLinks != null && payload.totalLinks > 0 ->
            stringResource(R.string.videogen_card_chain_progress, payload.completedLinks, payload.totalLinks)
        payload?.totalLinks != null && payload.totalLinks > 0 ->
            stringResource(R.string.videogen_card_chain_total, payload.totalLinks)
        else -> null
    }

    Column(
        modifier = Modifier
            .widthIn(max = maxWidth)
            .fillMaxWidth()
            .squircleSurface(color = surfaceBg, cornerRadius = 18.dp)
            .squircleBorder(0.75.dp, accent.copy(alpha = 0.16f), 18.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio)
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            accent.copy(alpha = 0.08f * pulse),
                            accent.copy(alpha = 0.20f * pulse),
                            accent.copy(alpha = 0.06f * pulse),
                        ),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            // 左上角动作标签
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.16f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    text = actionLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = accent,
                )
            }

            // 右上角连拍段数进度
            if (chainLabel != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .clip(CircleShape)
                        .background(surfaceBg.copy(alpha = 0.85f))
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = chainLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = titleColor,
                    )
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(20.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Videocam,
                        contentDescription = null,
                        tint = accent.copy(alpha = pulse),
                        modifier = Modifier.size(24.dp),
                    )
                }
                Text(
                    text = actionLabel,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = titleColor,
                )
                Text(
                    text = if (elapsedSeconds > 0) {
                        stringResource(R.string.imagegen_card_elapsed_seconds, elapsedSeconds)
                    } else {
                        stringResource(R.string.imagegen_card_please_wait)
                    },
                    fontSize = 12.sp,
                    color = summaryColor,
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (specChips.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    specChips.forEach { chip ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(MiuixTheme.colorScheme.surfaceContainer)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = chip,
                                fontSize = 11.sp,
                                color = summaryColor,
                            )
                        }
                    }
                }
            }
            val promptPreview = payload?.prompt?.trim().orEmpty()
            if (promptPreview.isNotEmpty()) {
                Text(
                    text = promptPreview,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = summaryColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun GeneratedVideosContentCard(
    messageId: String,
    payload: GeneratedVideoActivityPayload,
    assistantOverlay: Boolean,
    maxWidth: androidx.compose.ui.unit.Dp,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    var detailsExpanded by rememberSaveable(messageId) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var playingItem by remember { mutableStateOf<GeneratedVideoActivityPayload.GeneratedVideoItem?>(null) }

    val surfaceBg = MiuixTheme.colorScheme.surfaceContainerHigh
    val titleColor = MiuixTheme.colorScheme.onSurface
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val borderColor = MiuixTheme.colorScheme.outline.copy(alpha = 0.14f)
    val actionLabel = stringResource(videoActionLabelRes(payload.action))

    Column(
        modifier = Modifier
            .widthIn(max = maxWidth)
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (payload.videos.size == 1) {
            val item = payload.videos.first()
            GeneratedVideoTile(
                item = item,
                fallbackAspectRatio = payload.aspectRatio,
                fallbackDurationSec = payload.durationSec,
                actionBadge = actionLabel.takeIf { payload.action != "generate" },
                clipBadge = null,
                surfaceBg = surfaceBg,
                borderColor = borderColor,
                modifier = Modifier.fillMaxWidth(),
                onClick = { playingItem = item },
            )
        } else {
            val rows = payload.videos.chunked(2)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                rows.forEachIndexed { rowIdx, rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        rowItems.forEachIndexed { colIdx, item ->
                            val clipNumber = rowIdx * 2 + colIdx + 1
                            GeneratedVideoTile(
                                item = item,
                                fallbackAspectRatio = payload.aspectRatio,
                                fallbackDurationSec = payload.durationSec,
                                actionBadge = null,
                                clipBadge = stringResource(R.string.videogen_card_clip_index, clipNumber),
                                surfaceBg = surfaceBg,
                                borderColor = borderColor,
                                forceSquare = true,
                                modifier = Modifier.weight(1f),
                                onClick = { playingItem = item },
                            )
                        }
                        if (rowItems.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        if (!assistantOverlay) {
            val firstVideo = payload.videos.first()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VideoCardChipButton(
                    icon = Icons.Rounded.Download,
                    label = when {
                        saving -> stringResource(R.string.imagegen_card_saving)
                        payload.videos.size > 1 -> stringResource(R.string.videogen_card_save_all)
                        else -> stringResource(R.string.videogen_card_save_gallery)
                    },
                    enabled = !saving,
                    surfaceBg = surfaceBg,
                    contentColor = titleColor,
                    onClick = {
                        if (saving) return@VideoCardChipButton
                        saving = true
                        scope.launch {
                            val okCount = withContext(Dispatchers.IO) {
                                payload.videos.count { vid ->
                                    GeneratedVideoStore.exportToGallery(context, vid.id.ifBlank { vid.filePath }).isSuccess
                                }
                            }
                            saving = false
                            if (okCount > 0) {
                                haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                                val msg = if (okCount == 1) {
                                    resources.getString(R.string.videogen_card_saved_single)
                                } else {
                                    resources.getString(R.string.videogen_card_saved_multiple, okCount)
                                }
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(
                                    context,
                                    resources.getString(R.string.videogen_card_save_failed),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                )
                VideoCardChipButton(
                    icon = Icons.Rounded.Share,
                    label = stringResource(R.string.imagegen_card_action_share),
                    surfaceBg = surfaceBg,
                    contentColor = titleColor,
                    onClick = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                GeneratedVideoStore.shareVideo(
                                    context,
                                    firstVideo.id.ifBlank { firstVideo.filePath },
                                )
                            }
                            if (res.isFailure) {
                                Toast.makeText(
                                    context,
                                    resources.getString(R.string.videogen_card_share_failed),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                )
                Spacer(modifier = Modifier.weight(1f))
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { detailsExpanded = !detailsExpanded }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.videogen_card_details_label),
                        fontSize = 11.sp,
                        color = summaryColor,
                    )
                    Icon(
                        imageVector = if (detailsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = summaryColor,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }

            AnimatedVisibility(visible = detailsExpanded) {
                val totalBytes = remember(payload.videos) { payload.videos.sumOf { it.bytes.coerceAtLeast(0L) } }
                val totalDurationMs = remember(payload.videos, payload.durationSec) {
                    val sum = payload.videos.sumOf { it.durationMs.coerceAtLeast(0L) }
                    if (sum > 0L) sum else (payload.durationSec?.toLong() ?: 0L) * 1000L
                }
                val remoteIds = remember(payload.videos) {
                    payload.videos.mapNotNull { it.remoteMediaId?.trim()?.takeIf(String::isNotEmpty) }.distinct()
                }
                val metaParts = buildList {
                    add(actionLabel)
                    payload.model.takeIf { it.isNotBlank() }?.let(::add)
                    val firstDim = payload.videos.firstOrNull()?.takeIf { it.width > 0 && it.height > 0 }
                    if (firstDim != null) {
                        add("${firstDim.width}×${firstDim.height}")
                    } else {
                        payload.resolution.takeIf { it.isNotBlank() }?.let(::add)
                    }
                    if (totalDurationMs >= 1000L) {
                        add(formatVideoDuration(totalDurationMs))
                    }
                    if (totalBytes > 0L) {
                        add(formatImageStorageSize(totalBytes))
                    }
                    payload.creditsSpent?.let { credits ->
                        add(stringResource(R.string.videogen_card_credits_spent, credits))
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(surfaceBg)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (metaParts.isNotEmpty()) {
                        Text(
                            text = metaParts.joinToString(" · "),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = summaryColor,
                        )
                    }
                    if (payload.prompt.isNotBlank()) {
                        Text(
                            text = payload.prompt,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = titleColor.copy(alpha = 0.88f),
                        )
                    }
                    if (remoteIds.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.videogen_card_remote_id, remoteIds.joinToString(", ")),
                            fontSize = 10.sp,
                            color = summaryColor.copy(alpha = 0.85f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }

    playingItem?.let { item ->
        ChatVideoPlayerDialog(
            source = item.filePath,
            videoIdOrPath = item.id.ifBlank { item.filePath },
            title = payload.prompt.takeIf { it.isNotBlank() } ?: actionLabel,
            onDismiss = { playingItem = null },
        )
    }
}

@Composable
private fun GeneratedVideoTile(
    item: GeneratedVideoActivityPayload.GeneratedVideoItem,
    fallbackAspectRatio: String,
    fallbackDurationSec: Int?,
    actionBadge: String?,
    clipBadge: String?,
    surfaceBg: Color,
    borderColor: Color,
    forceSquare: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val thumbnail = rememberChatVideoThumbnail(item.filePath)
    val fileExists = remember(item.filePath, thumbnail) {
        thumbnail != null || File(item.filePath.removePrefix("file://")).isFile
    }
    val ratio = remember(item.width, item.height, thumbnail, fallbackAspectRatio, forceSquare) {
        when {
            forceSquare -> 1f
            item.width > 0 && item.height > 0 ->
                (item.width.toFloat() / item.height.toFloat()).coerceIn(0.56f, 1.95f)
            thumbnail != null && thumbnail.width > 0 && thumbnail.height > 0 ->
                (thumbnail.width.toFloat() / thumbnail.height.toFloat()).coerceIn(0.56f, 1.95f)
            else -> parseVideoPlaceholderRatio(fallbackAspectRatio)
        }
    }
    val effectiveDurationMs = item.durationMs.takeIf { it > 0L }
        ?: thumbnail?.durationMs?.takeIf { it > 0L }
        ?: (fallbackDurationSec?.toLong()?.takeIf { it > 0L }?.times(1000L) ?: 0L)

    Box(
        modifier = modifier
            .aspectRatio(ratio)
            .squircleSurface(color = surfaceBg, cornerRadius = 16.dp)
            .squircleBorder(0.75.dp, borderColor, 16.dp)
            .clickable(enabled = fileExists, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        when {
            thumbnail != null -> {
                Image(
                    bitmap = thumbnail.bitmap,
                    contentDescription = stringResource(R.string.videogen_generated_video_desc),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            !fileExists -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VideocamOff,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = stringResource(R.string.videogen_card_video_missing),
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(surfaceBg),
                )
            }
        }

        if (fileExists) {
            // 居中播放按钮覆盖层
            Box(
                modifier = Modifier
                    .size(if (forceSquare) 42.dp else 52.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.56f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(R.string.ui_misc_markdown_play_video),
                    tint = Color.White,
                    modifier = Modifier.size(if (forceSquare) 24.dp else 30.dp),
                )
            }
        }

        // 左上角动作或片段编号角标
        val topBadge = clipBadge ?: actionBadge
        if (!topBadge.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.58f))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
            ) {
                Text(
                    text = topBadge,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                )
            }
        }

        // 右下角时长胶囊 m:ss
        if (effectiveDurationMs >= 1000L) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
            ) {
                Text(
                    text = formatVideoDuration(effectiveDurationMs),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
private fun VideoCardChipButton(
    icon: ImageVector,
    label: String,
    surfaceBg: Color,
    contentColor: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(surfaceBg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = contentColor.copy(alpha = if (enabled) 0.85f else 0.4f),
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = contentColor.copy(alpha = if (enabled) 0.88f else 0.4f),
        )
    }
}

@Composable
private fun GeneratedVideoStatusNotice(
    isError: Boolean,
    isCancelled: Boolean,
    title: String,
    detail: String?,
    charged: String?,
    remediationHint: String?,
    maxWidth: androidx.compose.ui.unit.Dp,
) {
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val accentColor = when {
        isError -> StatusError
        isCancelled -> StatusWarning
        else -> MiuixTheme.colorScheme.primary
    }
    val bg = when {
        isError -> StatusError.copy(alpha = if (dark) 0.16f else 0.09f)
        isCancelled -> StatusWarning.copy(alpha = if (dark) 0.16f else 0.10f)
        else -> MiuixTheme.colorScheme.surfaceContainerHigh
    }
    val titleColor = MiuixTheme.colorScheme.onSurface
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary

    Row(
        modifier = Modifier
            .widthIn(max = maxWidth)
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .padding(horizontal = 13.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = if (isError || isCancelled) Icons.Rounded.ErrorOutline else Icons.Rounded.Videocam,
            contentDescription = null,
            tint = accentColor,
            modifier = Modifier
                .padding(top = 1.dp)
                .size(18.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                text = title,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = titleColor,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = summaryColor,
                )
            }
            MediaChargedNoticeBadge(charged = charged)
            if (!remediationHint.isNullOrBlank()) {
                Text(
                    text = remediationHint,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = titleColor.copy(alpha = 0.78f),
                )
            }
        }
    }
}

private fun parseVideoPlaceholderRatio(ratio: String?): Float = when (ratio?.trim()) {
    "9:16" -> 9f / 16f
    "1:1" -> 1f
    "4:3" -> 4f / 3f
    "3:4" -> 3f / 4f
    else -> 16f / 9f
}
