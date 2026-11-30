package io.github.mangi.eta.ui.components

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Share
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.imagegen.GeneratedImageStore
import io.github.mangi.eta.agent.videogen.GeneratedVideoStore
import io.github.mangi.eta.ui.components.chat.rememberChatImageBitmap
import java.io.File
import java.net.URI
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

private const val MAX_CHAT_VIDEO_THUMBNAIL_DIMENSION_PX = 2048

@Stable
internal data class ChatVideoThumbnail(
    val bitmap: ImageBitmap,
    val width: Int,
    val height: Int,
    val durationMs: Long,
)

private val chatVideoThumbnailCache = object : LruCache<String, ChatVideoThumbnail>(24 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ChatVideoThumbnail): Int =
        (value.bitmap.width * value.bitmap.height * 4).coerceAtLeast(1)
}

internal fun isChatVideoSource(source: String): Boolean {
    val clean = source.trim().substringBefore('?').substringBefore('#').lowercase()
    return clean.endsWith(".mp4") ||
        clean.endsWith(".webm") ||
        clean.endsWith(".mov") ||
        clean.endsWith(".mkv") ||
        clean.endsWith(".m4v")
}

internal fun resolveChatMediaFile(source: String): File? = resolveLocalMediaFile(source.trim())

@Composable
internal fun rememberChatVideoThumbnail(source: String): ChatVideoThumbnail? {
    val cached = remember(source) { chatVideoThumbnailCache.get(source) }
    var thumbnail by remember(source) { mutableStateOf(cached) }
    LaunchedEffect(source) {
        if (thumbnail == null) {
            thumbnail = withContext(Dispatchers.IO) {
                decodeVideoThumbnail(source)?.also { chatVideoThumbnailCache.put(source, it) }
            }
        }
    }
    return thumbnail
}

internal fun decodeVideoThumbnail(source: String): ChatVideoThumbnail? {
    val file = resolveLocalMediaFile(source.trim()) ?: return null
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(file.absolutePath)
        val rawFrame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: retriever.getFrameAtTime()
            ?: return null
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()
            ?.coerceAtLeast(0L)
            ?: 0L
        val maxDim = maxOf(rawFrame.width, rawFrame.height)
        val finalBitmap = if (maxDim > MAX_CHAT_VIDEO_THUMBNAIL_DIMENSION_PX && rawFrame.width > 0 && rawFrame.height > 0) {
            val scale = MAX_CHAT_VIDEO_THUMBNAIL_DIMENSION_PX.toFloat() / maxDim.toFloat()
            val scaledW = (rawFrame.width * scale).toInt().coerceAtLeast(1)
            val scaledH = (rawFrame.height * scale).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(rawFrame, scaledW, scaledH, true).also {
                if (it !== rawFrame) rawFrame.recycle()
            }
        } else {
            rawFrame
        }
        val imgBitmap = finalBitmap.asImageBitmap()
        ChatVideoThumbnail(
            bitmap = imgBitmap,
            width = imgBitmap.width,
            height = imgBitmap.height,
            durationMs = durationMs,
        )
    } catch (_: Throwable) {
        null
    } finally {
        runCatching { retriever.release() }
    }
}

private suspend fun showToast(appContext: Context, message: String) {
    withContext(Dispatchers.Main) {
        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
    }
}

internal suspend fun saveChatVideoToGallery(context: Context, source: String) {
    val appContext = context.applicationContext ?: context
    withContext(Dispatchers.IO + NonCancellable) {
        try {
            val file = resolveLocalMediaFile(source.trim()) ?: run {
                showToast(appContext, appContext.getString(R.string.ui_misc_save_failed_retry))
                return@withContext
            }
            val resolver = appContext.contentResolver
            val lowerName = file.name.lowercase()
            val (mimeType, extension) = when {
                lowerName.endsWith(".webm") -> "video/webm" to "webm"
                lowerName.endsWith(".mov") -> "video/quicktime" to "mov"
                lowerName.endsWith(".mkv") -> "video/x-matroska" to "mkv"
                else -> "video/mp4" to "mp4"
            }
            val filename = "VID_${System.currentTimeMillis()}.$extension"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Eta")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                showToast(appContext, appContext.getString(R.string.ui_misc_save_failed_retry))
                return@withContext
            }
            val written = runCatching {
                val stream = resolver.openOutputStream(uri) ?: error("Unable to open gallery output stream")
                file.inputStream().use { input ->
                    stream.use { output ->
                        input.copyTo(output)
                    }
                }
            }.isSuccess
            if (written) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                showToast(appContext, appContext.getString(R.string.videogen_card_saved_single))
            } else {
                runCatching { resolver.delete(uri, null, null) }
                showToast(appContext, appContext.getString(R.string.ui_misc_save_failed_retry))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            showToast(appContext, appContext.getString(R.string.ui_misc_save_failed_retry))
        }
    }
}

internal fun formatVideoDuration(durationMs: Long): String {
    val totalSeconds = (durationMs.coerceAtLeast(0L) / 1000L).toInt()
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}

internal suspend fun shareChatVideo(
    context: Context,
    source: String,
    videoIdOrPath: String? = null,
): Result<Unit> = withContext(Dispatchers.IO) {
    val candidate = videoIdOrPath?.trim()?.takeIf { it.isNotEmpty() } ?: source.trim()
    val resolvedFile = resolveLocalMediaFile(source.trim())
    if (videoIdOrPath != null || (resolvedFile != null && GeneratedVideoStore.isManagedGeneratedFile(context, resolvedFile))) {
        val managedResult = GeneratedVideoStore.shareVideo(context, candidate)
        if (managedResult.isSuccess) return@withContext managedResult
    }
    runCatching {
        val file = resolvedFile ?: error("Local video file not found")
        val appContext = context.applicationContext ?: context
        val authority = "${appContext.packageName}.fileprovider"
        val shareFile = runCatching {
            FileProvider.getUriForFile(appContext, authority, file)
            file
        }.getOrElse {
            val sharedDir = File(appContext.cacheDir, "shared_videos").apply { mkdirs() }
            val ext = file.extension.ifBlank { "mp4" }
            val copy = File(sharedDir, "share_${System.currentTimeMillis()}.$ext")
            file.copyTo(copy, overwrite = true)
            copy
        }
        val contentUri = FileProvider.getUriForFile(appContext, authority, shareFile)
        val mimeType = when (shareFile.extension.lowercase()) {
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "gif" -> "image/gif"
            else -> "video/mp4"
        }
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(
            sendIntent,
            appContext.getString(R.string.videogen_share_chooser_title),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }
}

/**
 * 复用型全屏视频播放器弹窗：支持原生 VideoView + MediaController 播放、保存至相册（Movies/Eta）与系统分享。
 */
@Composable
internal fun ChatVideoPlayerDialog(
    source: String,
    onDismiss: () -> Unit,
    videoIdOrPath: String? = null,
    title: String? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val coroutineScope = rememberCoroutineScope()
    var saving by remember(source) { mutableStateOf(false) }
    var sharing by remember(source) { mutableStateOf(false) }
    val videoFile = remember(source) { resolveChatMediaFile(source) }
    var videoViewRef by remember(source) { mutableStateOf<VideoView?>(null) }

    DisposableEffect(source) {
        onDispose {
            runCatching { videoViewRef?.stopPlayback() }
            videoViewRef = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.96f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onDismiss() },
            contentAlignment = Alignment.Center,
        ) {
            if (videoFile != null) {
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            val controller = MediaController(ctx)
                            controller.setAnchorView(this)
                            setMediaController(controller)
                            setVideoPath(videoFile.absolutePath)
                            setOnPreparedListener { mp ->
                                mp.isLooping = true
                                start()
                            }
                            videoViewRef = this
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 72.dp),
                )
            } else {
                Text(
                    text = stringResource(R.string.videogen_player_missing),
                    style = MiuixTheme.textStyles.body2,
                    color = Color.White.copy(alpha = 0.78f),
                )
            }

            // 顶部返回按钮与可选标题
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.16f))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.videogen_player_close_desc),
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
                if (!title.isNullOrBlank()) {
                    Text(
                        text = title,
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = Color.White.copy(alpha = 0.88f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // 底部操作胶囊：分享 + 保存到 Movies/Eta
            if (videoFile != null) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .navigationBarsPadding()
                        .padding(end = 20.dp, bottom = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.16f))
                            .clickable(enabled = !sharing) {
                                sharing = true
                                coroutineScope.launch {
                                    try {
                                        val res = shareChatVideo(context, source, videoIdOrPath)
                                        if (res.isFailure) {
                                            Toast.makeText(
                                                context,
                                                resources.getString(R.string.videogen_card_share_failed),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                    } finally {
                                        sharing = false
                                    }
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = Color.White.copy(alpha = if (sharing) 0.6f else 0.94f),
                        )
                        Text(
                            text = stringResource(R.string.imagegen_card_action_share),
                            style = MiuixTheme.textStyles.footnote1.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = Color.White.copy(alpha = if (sharing) 0.6f else 0.94f),
                        )
                    }

                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.16f))
                            .clickable(enabled = !saving) {
                                saving = true
                                coroutineScope.launch {
                                    try {
                                        val managed = videoIdOrPath != null ||
                                            GeneratedVideoStore.isManagedGeneratedFile(context, videoFile)
                                        if (managed) {
                                            val res = withContext(Dispatchers.IO + NonCancellable) {
                                                GeneratedVideoStore.exportToGallery(
                                                    context,
                                                    videoIdOrPath ?: videoFile.absolutePath,
                                                )
                                            }
                                            Toast.makeText(
                                                context,
                                                resources.getString(
                                                    if (res.isSuccess) R.string.videogen_card_saved_single
                                                    else R.string.videogen_card_save_failed,
                                                ),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        } else {
                                            saveChatVideoToGallery(context, source)
                                        }
                                    } finally {
                                        saving = false
                                    }
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = Color.White.copy(alpha = if (saving) 0.6f else 0.94f),
                        )
                        Text(
                            text = stringResource(if (saving) R.string.page_saving_d70d42 else R.string.action_save),
                            style = MiuixTheme.textStyles.footnote1.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = Color.White.copy(alpha = if (saving) 0.6f else 0.94f),
                        )
                    }
                }
            }
        }
    }
}

private fun resolveLocalMediaFile(source: String): File? = when {
    source.startsWith("file:", ignoreCase = true) -> {
        runCatching {
            File(URI(source)).takeIf(File::isFile)
        }.getOrNull() ?: Uri.parse(source).path?.let(::File)?.takeIf(File::isFile)
    }
    else -> File(source).takeIf(File::isFile)
}

@Stable
internal class ChatImagePreviewer {
    internal var request by mutableStateOf<ChatImagePreviewRequest?>(null)
        private set
    internal var targetOpen by mutableStateOf(false)
        private set
    internal var activePage by mutableIntStateOf(0)
    private var sessionId by mutableIntStateOf(0)

    fun open(
        images: List<String>,
        initialIndex: Int = 0,
        groupKey: Any? = null,
        sourceBoundsProvider: ((Int) -> Rect?)? = null,
        sourceCornerRadius: Dp = 16.dp,
        onEditImage: ((String) -> Unit)? = null,
    ) {
        if (images.isEmpty()) return
        val safeIndex = initialIndex.coerceIn(0, images.lastIndex)
        sessionId += 1
        activePage = safeIndex
        request = ChatImagePreviewRequest(
            id = sessionId,
            images = images.toList(),
            initialIndex = safeIndex,
            groupKey = groupKey,
            sourceBoundsProvider = sourceBoundsProvider,
            sourceCornerRadius = sourceCornerRadius,
            onEditImage = onEditImage,
        )
        targetOpen = true
    }

    fun dismiss() {
        targetOpen = false
    }

    /** 路由切换或导航重置时立即关闭，避免飞回已销毁页面的旧缩略图位置。 */
    fun closeImmediately() {
        targetOpen = false
        request = null
    }

    /** 绘制阶段读取：当前正在飞行或全屏展示的缩略图隐藏原位，避免开合过渡出现重影。 */
    fun isPresenting(groupKey: Any?, index: Int): Boolean {
        val current = request ?: return false
        return groupKey != null && current.groupKey == groupKey && activePage == index
    }

    internal fun clearIfClosed(id: Int) {
        if (!targetOpen && request?.id == id) {
            request = null
        }
    }
}

internal class ChatImagePreviewRequest(
    val id: Int,
    val images: List<String>,
    val initialIndex: Int,
    val groupKey: Any?,
    val sourceBoundsProvider: ((Int) -> Rect?)?,
    val sourceCornerRadius: Dp,
    val onEditImage: ((String) -> Unit)? = null,
)

internal val LocalChatImagePreviewer = compositionLocalOf<ChatImagePreviewer?> { null }

/**
 * 壳层顶部的全屏图片查看器宿主。
 *
 * 采用单 Animatable 驱动的原位共享边界过渡：从缩略图的真实窗口矩形（Crop 裁剪）平滑展开到全屏居中（Fit），
 * 全程只在绘制阶段读取动画进度，不创建 Dialog 子窗口、不改动系统栏触发整树重排，保证 120Hz 满帧过渡。
 */
@Composable
internal fun ChatImagePreviewHost(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val previewer = remember { ChatImagePreviewer() }
    var hostWindowOffset by remember { mutableStateOf(Offset.Zero) }
    CompositionLocalProvider(LocalChatImagePreviewer provides previewer) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .onGloballyPositioned { coords ->
                    if (coords.isAttached) {
                        hostWindowOffset = coords.positionInWindow()
                    }
                },
        ) {
            content()
            val activeRequest = previewer.request
            if (activeRequest != null) {
                key(activeRequest.id) {
                    ChatImageViewerOverlay(
                        request = activeRequest,
                        previewer = previewer,
                        hostWindowOffset = hostWindowOffset,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatImageViewerOverlay(
    request: ChatImagePreviewRequest,
    previewer: ChatImagePreviewer,
    hostWindowOffset: Offset,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val progress = remember { Animatable(0f) }
    val targetOpen = previewer.targetOpen
    val backState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        state = backState,
        isBackEnabled = targetOpen,
        onBackCompleted = previewer::dismiss,
    )

    LaunchedEffect(targetOpen) {
        if (targetOpen) {
            keyboard?.hide()
            progress.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = OPEN_SPRING_STIFFNESS,
                ),
            )
        } else {
            progress.animateTo(
                targetValue = 0f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = CLOSE_SPRING_STIFFNESS,
                ),
            )
            previewer.clearIfClosed(request.id)
        }
    }

    var zoomedPage by remember { mutableIntStateOf(-1) }
    val sourceCornerPx = with(LocalDensity.current) { request.sourceCornerRadius.toPx() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(Color.Black.copy(alpha = 0.94f * progress.value.coerceIn(0f, 1f)))
            },
    ) {
        if (request.images.size == 1) {
            val bitmap = rememberChatImageBitmap(request.images[0], maxDimensionPx = 2560)
            val sourceRect = request.sourceBoundsProvider?.invoke(0)?.translate(
                translateX = -hostWindowOffset.x,
                translateY = -hostWindowOffset.y,
            )
            HeroZoomableImageCanvas(
                bitmap = bitmap,
                progress = { progress.value },
                closing = !targetOpen,
                sourceRect = sourceRect,
                sourceCornerPx = sourceCornerPx,
                isActivePage = true,
                onZoomedChange = {},
                onDismiss = previewer::dismiss,
            )
        } else {
            val pagerState = rememberPagerState(
                initialPage = request.initialIndex,
                pageCount = { request.images.size },
            )
            LaunchedEffect(pagerState.currentPage) {
                previewer.activePage = pagerState.currentPage
            }
            val pagerScrollEnabled by remember {
                derivedStateOf { zoomedPage != pagerState.currentPage && targetOpen && progress.value > 0.96f }
            }
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 0,
                pageSpacing = 16.dp,
                userScrollEnabled = pagerScrollEnabled,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val bitmap = rememberChatImageBitmap(request.images[page], maxDimensionPx = 2560)
                val sourceRect = if (pagerState.currentPage == page) {
                    request.sourceBoundsProvider?.invoke(page)?.translate(
                        translateX = -hostWindowOffset.x,
                        translateY = -hostWindowOffset.y,
                    )
                } else {
                    null
                }
                HeroZoomableImageCanvas(
                    bitmap = bitmap,
                    progress = { progress.value },
                    closing = !targetOpen,
                    sourceRect = sourceRect,
                    sourceCornerPx = sourceCornerPx,
                    isActivePage = pagerState.settledPage == page,
                    onZoomedChange = { zoomed ->
                        if (zoomed) {
                            zoomedPage = page
                        } else if (zoomedPage == page) {
                            zoomedPage = -1
                        }
                    },
                    onDismiss = previewer::dismiss,
                )
            }
        }

        if (request.images.size > 1) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .graphicsLayer {
                        alpha = ((progress.value - 0.45f) / 0.55f).coerceIn(0f, 1f)
                    }
                    .statusBarsPadding()
                    .padding(top = 12.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.16f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    text = "${previewer.activePage + 1} / ${request.images.size}",
                    style = MiuixTheme.textStyles.footnote1.copy(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = Color.White.copy(alpha = 0.94f),
                )
            }
        }

        val currentSource = request.images.getOrNull(previewer.activePage)
        if (!currentSource.isNullOrBlank()) {
            val viewerContext = LocalContext.current
            val viewerResources = LocalResources.current
            val viewerScope = rememberCoroutineScope()
            val viewerHaptic = LocalHapticFeedback.current
            var saving by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .graphicsLayer {
                        alpha = ((progress.value - 0.45f) / 0.55f).coerceIn(0f, 1f)
                    }
                    .navigationBarsPadding()
                    .padding(bottom = 20.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.56f))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ViewerActionPill(
                    icon = Icons.Rounded.Download,
                    label = stringResource(if (saving) R.string.ui_misc_saving else R.string.action_save),
                    enabled = !saving,
                    onClick = {
                        if (saving) return@ViewerActionPill
                        saving = true
                        viewerScope.launch {
                            val result = withContext(Dispatchers.IO) {
                                val targetSource = resolveChatMediaFile(currentSource)?.absolutePath ?: currentSource
                                GeneratedImageStore.saveToSystemGallery(viewerContext, targetSource)
                            }
                            saving = false
                            if (result.isSuccess) {
                                viewerHaptic.performHapticFeedback(HapticFeedbackType.Confirm)
                                Toast.makeText(
                                    viewerContext,
                                    viewerResources.getString(R.string.ui_misc_image_saved_gallery),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                Toast.makeText(
                                    viewerContext,
                                    viewerResources.getString(R.string.ui_misc_save_failed_retry),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                )
                ViewerActionPill(
                    icon = Icons.Rounded.Share,
                    label = stringResource(R.string.ui_misc_share),
                    onClick = {
                        viewerScope.launch {
                            val result = withContext(Dispatchers.IO) {
                                val targetSource = resolveChatMediaFile(currentSource)?.absolutePath ?: currentSource
                                GeneratedImageStore.shareImage(viewerContext, targetSource)
                            }
                            if (result.isFailure) {
                                Toast.makeText(
                                    viewerContext,
                                    viewerResources.getString(R.string.ui_misc_share_failed),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                )
                request.onEditImage?.let { onEdit ->
                    ViewerActionPill(
                        icon = Icons.Rounded.AutoFixHigh,
                        label = stringResource(R.string.ui_misc_continue_editing),
                        onClick = {
                            viewerHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            previewer.dismiss()
                            onEdit(currentSource)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ViewerActionPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = Color.White.copy(alpha = if (enabled) 0.94f else 0.45f),
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = Color.White.copy(alpha = if (enabled) 0.94f else 0.45f),
        )
    }
}

@Composable
private fun HeroZoomableImageCanvas(
    bitmap: ImageBitmap?,
    progress: () -> Float,
    closing: Boolean,
    sourceRect: Rect?,
    sourceCornerPx: Float,
    isActivePage: Boolean,
    onZoomedChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val scale = remember { Animatable(1f) }
    val offsetX = remember { Animatable(0f) }
    val offsetY = remember { Animatable(0f) }
    val clipPath = remember { Path() }
    val imageDescription = stringResource(R.string.chat_image_attachment)
    val isZoomed by remember { derivedStateOf { scale.value > 1.02f } }

    LaunchedEffect(isZoomed) {
        onZoomedChange(isZoomed)
    }

    LaunchedEffect(isActivePage) {
        if (!isActivePage && scale.value != 1f) {
            scale.snapTo(1f)
            offsetX.snapTo(0f)
            offsetY.snapTo(0f)
        }
    }

    LaunchedEffect(closing) {
        if (closing && (scale.value != 1f || offsetX.value != 0f || offsetY.value != 0f)) {
            val closeSpec = spring<Float>(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = CLOSE_SPRING_STIFFNESS,
            )
            launch { scale.animateTo(1f, closeSpec) }
            launch { offsetX.animateTo(0f, closeSpec) }
            launch { offsetY.animateTo(0f, closeSpec) }
        }
    }

    if (bitmap == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        )
        return
    }

    val bmpW = bitmap.width.coerceAtLeast(1)
    val bmpH = bitmap.height.coerceAtLeast(1)
    val imageAspect = bmpW.toFloat() / bmpH.toFloat()
    val zoomSpring = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = ZOOM_SPRING_STIFFNESS,
    )

    fun fittedDimensions(viewW: Float, viewH: Float): Pair<Float, Float> {
        val viewAspect = viewW / viewH.coerceAtLeast(1f)
        return if (imageAspect > viewAspect) {
            viewW to (viewW / imageAspect)
        } else {
            (viewH * imageAspect) to viewH
        }
    }

    fun maxPan(viewW: Float, viewH: Float, targetScale: Float): Pair<Float, Float> {
        val (fitW, fitH) = fittedDimensions(viewW, viewH)
        val maxX = ((fitW * targetScale - viewW) / 2f).coerceAtLeast(0f)
        val maxY = ((fitH * targetScale - viewH) / 2f).coerceAtLeast(0f)
        return maxX to maxY
    }

    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .semantics { contentDescription = imageDescription }
            .pointerInput(bitmap) {
                detectTapGestures(
                    onTap = { onDismiss() },
                    onDoubleTap = { tapOffset ->
                        val viewW = size.width.toFloat().coerceAtLeast(1f)
                        val viewH = size.height.toFloat().coerceAtLeast(1f)
                        scope.launch {
                            if (scale.value > 1.05f) {
                                launch { scale.animateTo(1f, zoomSpring) }
                                launch { offsetX.animateTo(0f, zoomSpring) }
                                launch { offsetY.animateTo(0f, zoomSpring) }
                            } else {
                                val targetScale = DOUBLE_TAP_ZOOM_SCALE
                                val (maxX, maxY) = maxPan(viewW, viewH, targetScale)
                                val targetX = ((viewW / 2f - tapOffset.x) * (targetScale - 1f))
                                    .coerceIn(-maxX, maxX)
                                val targetY = ((viewH / 2f - tapOffset.y) * (targetScale - 1f))
                                    .coerceIn(-maxY, maxY)
                                launch { scale.animateTo(targetScale, zoomSpring) }
                                launch { offsetX.animateTo(targetX, zoomSpring) }
                                launch { offsetY.animateTo(targetY, zoomSpring) }
                            }
                        }
                    },
                )
            }
            .pointerInput(bitmap) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    val viewW = size.width.toFloat().coerceAtLeast(1f)
                    val viewH = size.height.toFloat().coerceAtLeast(1f)
                    do {
                        val event = awaitPointerEvent()
                        val pointerCount = event.changes.count { it.pressed }
                        val currentlyZoomed = scale.value > 1.02f
                        if (pointerCount >= 2 || currentlyZoomed) {
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            if (zoomChange != 1f || panChange != Offset.Zero) {
                                val nextScale = (scale.value * zoomChange).coerceIn(MIN_PINCH_SCALE, MAX_ZOOM_SCALE)
                                val (maxX, maxY) = maxPan(viewW, viewH, nextScale.coerceAtLeast(1f))
                                val nextX = if (nextScale <= 1f) {
                                    0f
                                } else {
                                    (offsetX.value + panChange.x).coerceIn(-maxX, maxX)
                                }
                                val nextY = if (nextScale <= 1f) {
                                    0f
                                } else {
                                    (offsetY.value + panChange.y).coerceIn(-maxY, maxY)
                                }
                                val canConsume = pointerCount >= 2 ||
                                    (panChange.x != 0f && nextX != offsetX.value) ||
                                    abs(panChange.y) > abs(panChange.x)
                                scope.launch {
                                    scale.snapTo(nextScale)
                                    offsetX.snapTo(nextX)
                                    offsetY.snapTo(nextY)
                                }
                                if (canConsume) {
                                    event.changes.forEach { change ->
                                        if (change.positionChanged()) change.consume()
                                    }
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })

                    if (scale.value < 1f) {
                        scope.launch {
                            launch { scale.animateTo(1f, zoomSpring) }
                            launch { offsetX.animateTo(0f, zoomSpring) }
                            launch { offsetY.animateTo(0f, zoomSpring) }
                        }
                    }
                }
            },
    ) {
        val viewW = size.width
        val viewH = size.height
        if (viewW <= 0f || viewH <= 0f) return@Canvas

        val p = progress().coerceIn(0f, 1f)
        val (fitW, fitH) = fittedDimensions(viewW, viewH)
        val targetLeft = (viewW - fitW) / 2f
        val targetTop = (viewH - fitH) / 2f
        val targetRight = targetLeft + fitW
        val targetBottom = targetTop + fitH

        val src = sourceRect?.takeIf { it.width > 1f && it.height > 1f }
        if (src != null && p < 0.999f) {
            // 从缩略图的 Crop 矩形连续插值到全屏 Fit 矩形，亚像素浮点矩阵变换无抖动。
            val cropScale = maxOf(src.width / fitW, src.height / fitH)
            val currentScale = lerp(cropScale, 1f, p) * scale.value
            val centerX = lerp(src.center.x, viewW / 2f, p) + offsetX.value * p
            val centerY = lerp(src.center.y, viewH / 2f, p) + offsetY.value * p
            val clipLeft = lerp(src.left, targetLeft, p)
            val clipTop = lerp(src.top, targetTop, p)
            val clipRight = lerp(src.right, targetRight, p)
            val clipBottom = lerp(src.bottom, targetBottom, p)
            val corner = lerp(sourceCornerPx, 0f, p)

            clipPath.reset()
            clipPath.addRoundRect(
                RoundRect(
                    left = clipLeft,
                    top = clipTop,
                    right = clipRight,
                    bottom = clipBottom,
                    cornerRadius = CornerRadius(corner, corner),
                ),
            )
            val totalScaleX = (fitW / bmpW.toFloat()) * currentScale
            val totalScaleY = (fitH / bmpH.toFloat()) * currentScale
            clipPath(clipPath) {
                withTransform({
                    translate(
                        left = centerX - (bmpW * totalScaleX) / 2f,
                        top = centerY - (bmpH * totalScaleY) / 2f,
                    )
                    scale(scaleX = totalScaleX, scaleY = totalScaleY, pivot = Offset.Zero)
                }) {
                    drawImage(
                        image = bitmap,
                        dstSize = IntSize(bmpW, bmpH),
                        filterQuality = FilterQuality.High,
                    )
                }
            }
        } else {
            val fallbackAlpha = if (src == null) p else 1f
            val fallbackScale = if (src == null) lerp(0.94f, 1f, p) else 1f
            val totalScaleX = (fitW / bmpW.toFloat()) * fallbackScale * scale.value
            val totalScaleY = (fitH / bmpH.toFloat()) * fallbackScale * scale.value
            val centerX = viewW / 2f + offsetX.value
            val centerY = viewH / 2f + offsetY.value
            withTransform({
                translate(
                    left = centerX - (bmpW * totalScaleX) / 2f,
                    top = centerY - (bmpH * totalScaleY) / 2f,
                )
                scale(scaleX = totalScaleX, scaleY = totalScaleY, pivot = Offset.Zero)
            }) {
                drawImage(
                    image = bitmap,
                    dstSize = IntSize(bmpW, bmpH),
                    alpha = fallbackAlpha,
                    filterQuality = FilterQuality.High,
                )
            }
        }
    }
}

private const val OPEN_SPRING_STIFFNESS = 580f
private const val CLOSE_SPRING_STIFFNESS = 680f
private const val ZOOM_SPRING_STIFFNESS = 520f
private const val DOUBLE_TAP_ZOOM_SCALE = 2.5f
private const val MIN_PINCH_SCALE = 0.85f
private const val MAX_ZOOM_SCALE = 4f
