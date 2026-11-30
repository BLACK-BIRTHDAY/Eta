package io.github.mangi.eta.agent.videogen

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.core.util.AtomicFile
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class GeneratedVideoRecord(
    val id: String,
    val fileName: String,
    val filePath: String = "",
    val mimeType: String = "video/mp4",
    val bytes: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0L,
    val prompt: String = "",
    val action: String = "generate",
    val backend: String = "",
    val model: String = "",
    val aspectRatio: String = "",
    val resolution: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val remoteMediaId: String? = null,
    val remoteProjectId: String? = null,
    val remotePath: String? = null,
    val creditsSpent: Int? = null,
) {
    fun resolvedFile(dir: File): File =
        if (filePath.isNotBlank()) File(filePath) else File(dir, fileName)
}

internal data class GeneratedVideoStagedInput(
    val tempFile: File,
    val mimeType: String,
    val prompt: String,
    val action: String,
    val backend: String,
    val model: String,
    val aspectRatio: String = "",
    val resolution: String = "",
    val remoteMediaId: String? = null,
    val remoteProjectId: String? = null,
    val remotePath: String? = null,
    val creditsSpent: Int? = null,
)

/**
 * 管理 AI 生成视频的流式落盘、元数据索引（`AtomicFile`）、系统相册导出（`Movies/Eta`）与分享。
 *
 * 所有大体积视频均通过临时文件流式下载后在 `indexLock` 边界内原子 rename 并提交索引，
 * 绝不将整段 MP4 字节载入内存。
 */
internal object GeneratedVideoStore {
    private const val DIR_NAME = "generated_videos"
    private const val INDEX_FILE = "index.json"
    private const val MAX_INDEX_RECORDS = 300
    private val indexLock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** 无 Room conversationId 入口（助手浮层 / 定时任务）的最近生成视频追踪。 */
    private val latestBySession = ConcurrentHashMap<String, String>()

    fun storageDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    fun createTempFile(context: Context): File {
        val dir = storageDir(context)
        return File(dir, ".vid_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.tmp")
    }

    fun isManagedGeneratedFile(context: Context, file: File): Boolean =
        isManagedGeneratedFileInDir(storageDir(context), file)

    internal fun isManagedGeneratedFileInDir(dir: File, file: File): Boolean = runCatching {
        val root = dir.canonicalFile
        val target = file.canonicalFile
        target.isFile &&
            target.path.startsWith(root.path + File.separator) &&
            target.name != INDEX_FILE &&
            !target.name.endsWith(".tmp") &&
            !target.name.endsWith(".bak") &&
            !target.name.endsWith(".new")
    }.getOrDefault(false)

    fun saveStagedVideo(
        context: Context,
        input: GeneratedVideoStagedInput,
        sessionKey: String? = null,
        beforeCommit: () -> Unit = {},
    ): GeneratedVideoRecord = saveStagedVideosBatch(
        context = context,
        inputs = listOf(input),
        sessionKey = sessionKey,
        beforeCommit = beforeCommit,
    ).single()

    fun saveStagedVideosBatch(
        context: Context,
        inputs: List<GeneratedVideoStagedInput>,
        sessionKey: String? = null,
        beforeCommit: () -> Unit = {},
    ): List<GeneratedVideoRecord> = saveStagedVideosBatchInDir(
        dir = storageDir(context),
        inputs = inputs,
        sessionKey = sessionKey,
        beforeCommit = beforeCommit,
    )

    internal fun saveStagedVideosBatchInDir(
        dir: File,
        inputs: List<GeneratedVideoStagedInput>,
        sessionKey: String? = null,
        beforeCommit: () -> Unit = {},
    ): List<GeneratedVideoRecord> {
        if (inputs.isEmpty()) return emptyList()
        if (!dir.exists()) dir.mkdirs()
        val staged = mutableListOf<Triple<File, File, GeneratedVideoRecord>>()
        val committedFiles = mutableListOf<File>()
        try {
            inputs.forEach { input ->
                beforeCommit()
                if (!input.tempFile.isFile || input.tempFile.length() <= 0L) {
                    throw IOException("视频临时文件不存在或为空")
                }
                val normalizedMime = normalizeMimeType(input.mimeType)
                val ext = extensionForMime(normalizedMime)
                val id = "vid_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"
                val fileName = "$id.$ext"
                val targetFile = File(dir, fileName)
                val meta = extractVideoMetadataSafe(input.tempFile)
                val record = GeneratedVideoRecord(
                    id = id,
                    fileName = fileName,
                    filePath = targetFile.absolutePath,
                    mimeType = normalizedMime,
                    bytes = input.tempFile.length(),
                    width = meta.width,
                    height = meta.height,
                    durationMs = meta.durationMs,
                    prompt = input.prompt.trim().take(1200),
                    action = input.action.trim().ifEmpty { "generate" },
                    backend = input.backend.trim(),
                    model = input.model.trim(),
                    aspectRatio = input.aspectRatio.trim(),
                    resolution = input.resolution.trim(),
                    createdAtMs = System.currentTimeMillis(),
                    remoteMediaId = input.remoteMediaId?.trim()?.takeIf { it.isNotEmpty() },
                    remoteProjectId = input.remoteProjectId?.trim()?.takeIf { it.isNotEmpty() },
                    remotePath = input.remotePath?.trim()?.takeIf { it.isNotEmpty() },
                    creditsSpent = input.creditsSpent,
                )
                staged += Triple(input.tempFile, targetFile, record)
            }

            synchronized(indexLock) {
                beforeCommit()
                if (!dir.exists()) dir.mkdirs()
                staged.forEach { (tempFile, targetFile, _) ->
                    if (!tempFile.renameTo(targetFile)) {
                        // 跨文件系统兜底复制后删除临时文件。
                        tempFile.copyTo(targetFile, overwrite = true)
                        runCatching { tempFile.delete() }
                    }
                    committedFiles += targetFile
                }
                val newRecords = staged.map { it.third }
                val newIds = newRecords.mapTo(HashSet()) { it.id }
                val updated = (newRecords.asReversed() + readIndexLocked(dir).filterNot { it.id in newIds })
                    .take(MAX_INDEX_RECORDS)
                writeIndexAtomicLocked(dir, updated)
                if (!sessionKey.isNullOrBlank()) {
                    latestBySession[sessionKey] = newRecords.last().id
                }
                return newRecords
            }
        } catch (throwable: Throwable) {
            inputs.forEach { input -> runCatching { if (input.tempFile.exists()) input.tempFile.delete() } }
            staged.forEach { (tempFile, _, _) -> runCatching { if (tempFile.exists()) tempFile.delete() } }
            committedFiles.forEach { file -> runCatching { if (file.exists()) file.delete() } }
            if (throwable is RuntimeException) throw throwable
            throw IOException("保存生成视频到本地失败", throwable)
        }
    }

    fun latestGeneratedId(sessionKey: String?): String? {
        if (sessionKey.isNullOrBlank()) return null
        return latestBySession[sessionKey]
    }

    fun loadAll(context: Context): List<GeneratedVideoRecord> = loadAllInDir(storageDir(context))

    internal fun loadAllInDir(dir: File): List<GeneratedVideoRecord> {
        if (!dir.exists()) return emptyList()
        return synchronized(indexLock) {
            val indexed = readIndexLocked(dir).mapNotNull { rec ->
                val resolved = rec.resolvedFile(dir)
                if (!resolved.isFile) null
                else if (rec.filePath == resolved.absolutePath && rec.fileName.isNotBlank()) rec
                else rec.copy(filePath = resolved.absolutePath, fileName = resolved.name)
            }
            val knownPaths = indexed.mapTo(HashSet()) { it.filePath }
            val orphans = dir.listFiles()
                ?.filter {
                    it.isFile &&
                        it.name != INDEX_FILE &&
                        !it.name.endsWith(".tmp") &&
                        !it.name.endsWith(".bak") &&
                        !it.name.endsWith(".new") &&
                        it.absolutePath !in knownPaths
                }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
                .map { file ->
                    val meta = extractVideoMetadataSafe(file)
                    GeneratedVideoRecord(
                        id = file.nameWithoutExtension,
                        fileName = file.name,
                        filePath = file.absolutePath,
                        mimeType = mimeForExtension(file.extension),
                        bytes = file.length(),
                        width = meta.width,
                        height = meta.height,
                        durationMs = meta.durationMs,
                        createdAtMs = file.lastModified(),
                    )
                }
            (indexed + orphans).sortedByDescending { it.createdAtMs }
        }
    }

    fun findById(context: Context, id: String): GeneratedVideoRecord? =
        findByIdInDir(storageDir(context), id)

    internal fun findByIdInDir(dir: File, id: String): GeneratedVideoRecord? {
        val trimmed = id.trim()
        if (trimmed.isEmpty()) return null
        val rec = loadAllInDir(dir).firstOrNull { it.id == trimmed } ?: return null
        return rec.takeIf { isManagedGeneratedFileInDir(dir, rec.resolvedFile(dir)) }
    }

    fun deleteById(context: Context, id: String): Boolean =
        deleteByIdInDir(storageDir(context), id)

    internal fun deleteByIdInDir(dir: File, id: String): Boolean {
        val trimmed = id.trim()
        if (trimmed.isEmpty()) return false
        return synchronized(indexLock) {
            val current = readIndexLocked(dir)
            val targetRec = current.firstOrNull { it.id == trimmed }
            val file = targetRec?.resolvedFile(dir)
                ?: dir.listFiles()?.firstOrNull { it.isFile && it.nameWithoutExtension == trimmed }
            val deleted = if (file != null && file.exists()) file.delete() else true
            if (!deleted) return@synchronized false
            val remaining = current.filterNot { it.id == trimmed }
            runCatching { writeIndexAtomicLocked(dir, remaining) }.isSuccess.also { ok ->
                if (ok) latestBySession.entries.removeIf { it.value == trimmed }
            }
        }
    }

    fun deleteRecord(context: Context, filePath: String): Boolean {
        val dir = storageDir(context)
        return synchronized(indexLock) {
            val file = File(filePath)
            val deleted = if (file.exists()) file.delete() else true
            if (!deleted) return@synchronized false
            val current = readIndexLocked(dir)
            val removedIds = current.filter { it.filePath == filePath || it.resolvedFile(dir).absolutePath == filePath }
                .mapTo(HashSet()) { it.id }
            val remaining = current.filterNot { it.id in removedIds }
            runCatching { writeIndexAtomicLocked(dir, remaining) }.isSuccess.also { ok ->
                if (ok) latestBySession.entries.removeIf { it.value in removedIds }
            }
        }
    }

    fun clearAll(context: Context): Int = clearAllInDir(storageDir(context))

    internal fun clearAllInDir(dir: File): Int {
        if (!dir.exists()) return 0
        return synchronized(indexLock) {
            var removed = 0
            dir.listFiles()?.forEach { file ->
                if (file.isFile &&
                    file.name != INDEX_FILE &&
                    !file.name.endsWith(".tmp") &&
                    !file.name.endsWith(".bak") &&
                    !file.name.endsWith(".new") &&
                    file.delete()
                ) {
                    removed += 1
                }
            }
            val survivors = dir.listFiles()
                ?.filter {
                    it.isFile &&
                        it.name != INDEX_FILE &&
                        !it.name.endsWith(".tmp") &&
                        !it.name.endsWith(".bak") &&
                        !it.name.endsWith(".new")
                }
                ?.mapTo(HashSet()) { it.absolutePath }
                .orEmpty()
            val remaining = readIndexLocked(dir).filter { it.resolvedFile(dir).absolutePath in survivors }
            val survivorIds = remaining.mapTo(HashSet()) { it.id }
            runCatching { writeIndexAtomicLocked(dir, remaining) }
            latestBySession.entries.removeIf { it.value !in survivorIds }
            removed
        }
    }

    fun totalStorageBytes(context: Context): Long = totalStorageBytesInDir(storageDir(context))

    internal fun totalStorageBytesInDir(dir: File): Long {
        if (!dir.exists()) return 0L
        return synchronized(indexLock) {
            dir.listFiles()
                ?.filter {
                    it.isFile &&
                        it.name != INDEX_FILE &&
                        !it.name.endsWith(".tmp") &&
                        !it.name.endsWith(".bak") &&
                        !it.name.endsWith(".new")
                }
                ?.sumOf { it.length() }
                ?: 0L
        }
    }

    fun exportToGallery(context: Context, filePathOrId: String): Result<Uri> = runCatching {
        val (file, mimeType) = resolveManagedFile(context, filePathOrId)
            ?: error("找不到待导出的生成视频文件")
        val ext = extensionForMime(mimeType)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "Eta_${timestamp}_${UUID.randomUUID().toString().take(4)}.$ext"
        val resolver = context.applicationContext.contentResolver
        val isGif = mimeType.equals("image/gif", ignoreCase = true)
        val contentUri = if (isGif) {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            if (isGif) {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Eta")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            } else {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, mimeType)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Eta")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(contentUri, values)
            ?: error("无法写入系统相册")
        try {
            val outStream = resolver.openOutputStream(uri) ?: error("无法打开相册输出流")
            outStream.use { out ->
                FileInputStream(file).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                    }
                    out.flush()
                }
            }
            values.clear()
            if (isGif) {
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
            } else {
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            val updatedRows = resolver.update(uri, values, null, null)
            if (updatedRows <= 0) error("相册发布状态更新失败")
            uri
        } catch (throwable: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw throwable
        }
    }

    fun createShareUri(context: Context, filePathOrId: String): Result<Uri> = runCatching {
        val appContext = context.applicationContext
        val (file, _) = resolveManagedFile(appContext, filePathOrId)
            ?: error("找不到待分享的生成视频文件")
        val authority = "${appContext.packageName}.fileprovider"
        FileProvider.getUriForFile(appContext, authority, file)
    }

    fun shareVideo(context: Context, filePathOrId: String): Result<Unit> = runCatching {
        val appContext = context.applicationContext
        val (file, mimeType) = resolveManagedFile(appContext, filePathOrId)
            ?: error("无法准备待分享视频")
        val authority = "${appContext.packageName}.fileprovider"
        val contentUri = FileProvider.getUriForFile(appContext, authority, file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "分享视频").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }.onFailure { throwable ->
        AndroidAgentLogger.warn("GeneratedVideoStore share failed: type=${throwable.safeLogType()}")
    }

    private fun resolveManagedFile(context: Context, filePathOrId: String): Pair<File, String>? {
        val trimmed = filePathOrId.trim().removePrefix("file://")
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("vid_") && !trimmed.contains(File.separatorChar)) {
            val rec = findById(context, trimmed) ?: return null
            val file = File(rec.filePath).takeIf { isManagedGeneratedFile(context, it) } ?: return null
            return file.canonicalFile to rec.mimeType
        }
        val file = File(trimmed)
        if (!isManagedGeneratedFile(context, file)) return null
        return file.canonicalFile to mimeForExtension(file.extension)
    }

    private data class VideoMetadata(
        val width: Int = 0,
        val height: Int = 0,
        val durationMs: Long = 0L,
    )

    private fun extractVideoMetadataSafe(file: File): VideoMetadata = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (rotation == 90 || rotation == 270) {
                VideoMetadata(width = height.coerceAtLeast(0), height = width.coerceAtLeast(0), durationMs = durationMs.coerceAtLeast(0L))
            } else {
                VideoMetadata(width = width.coerceAtLeast(0), height = height.coerceAtLeast(0), durationMs = durationMs.coerceAtLeast(0L))
            }
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrDefault(VideoMetadata())

    internal fun normalizeMimeType(mimeType: String): String {
        val lower = mimeType.trim().lowercase()
        return when {
            lower == "image/gif" -> "image/gif"
            lower.startsWith("video/") -> lower
            else -> "video/mp4"
        }
    }

    private fun extensionForMime(mimeType: String): String = when (mimeType.lowercase()) {
        "video/webm" -> "webm"
        "video/quicktime" -> "mov"
        "video/x-matroska" -> "mkv"
        "image/gif" -> "gif"
        else -> "mp4"
    }

    private fun mimeForExtension(ext: String): String = when (ext.lowercase()) {
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "gif" -> "image/gif"
        else -> "video/mp4"
    }

    private fun readIndexLocked(dir: File): List<GeneratedVideoRecord> {
        val atomic = AtomicFile(File(dir, INDEX_FILE))
        if (!atomic.baseFile.isFile && !File(dir, "$INDEX_FILE.bak").isFile) return emptyList()
        return runCatching {
            val bytes = atomic.readFully()
            json.decodeFromString<List<GeneratedVideoRecord>>(bytes.toString(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun writeIndexAtomicLocked(dir: File, records: List<GeneratedVideoRecord>) {
        val baseFile = File(dir, INDEX_FILE)
        val atomic = AtomicFile(baseFile)
        val out = atomic.startWrite()
        try {
            out.write(json.encodeToString(records).toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
            // Windows JVM 单元测试中 File.renameTo 无法覆盖已存在目标文件，兜底用 REPLACE_EXISTING 完成替换。
            val pendingNew = File(dir, "$INDEX_FILE.new")
            if (pendingNew.isFile) {
                Files.move(pendingNew.toPath(), baseFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (throwable: Throwable) {
            atomic.failWrite(out)
            throw throwable
        }
    }
}
