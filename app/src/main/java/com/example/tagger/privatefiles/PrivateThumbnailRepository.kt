package com.example.tagger.privatefiles

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * 图片/视频缩略图只缓存在应用自己的 cacheDir。源文件通过 ADB RECV 只读获取，
 * 临时原文件在缩略图生成后立即删除，不会写回 Android/data。
 */
class PrivateThumbnailRepository(
    context: Context,
    private val client: LocalAdbFileClient
) {
    private val cacheDirectory = File(context.applicationContext.cacheDir, CACHE_DIRECTORY)
    private val generationMutex = Mutex()

    suspend fun load(entry: PrivateRemoteEntry): Bitmap? = withContext(Dispatchers.IO) {
        if (!isEligible(entry)) return@withContext null
        val cached = cacheFile(entry)
        BitmapFactory.decodeFile(cached.absolutePath)?.let { return@withContext it }

        generationMutex.withLock {
            BitmapFactory.decodeFile(cached.absolutePath)?.let { return@withLock it }
            generate(entry, cached)
        }
    }

    private suspend fun generate(entry: PrivateRemoteEntry, cached: File): Bitmap? {
        cacheDirectory.mkdirs()
        val source = File.createTempFile("source_", ".bin", cacheDirectory)
        val pendingThumbnail = File.createTempFile("thumbnail_", ".part", cacheDirectory)
        return try {
            val activeContext = coroutineContext
            FileOutputStream(source).use { output ->
                val digest = client.copyFile(entry.path, output) { activeContext.ensureActive() }
                if (entry.size >= 0 && digest.byteCount != entry.size) return null
            }
            val raw = when (entry.category) {
                PrivateFileCategory.IMAGE -> BitmapFactory.decodeFile(source.absolutePath)
                PrivateFileCategory.VIDEO -> videoFrame(source)
                else -> null
            } ?: return null
            val thumbnail = scaleDown(raw)
            if (thumbnail !== raw) raw.recycle()

            FileOutputStream(pendingThumbnail).use { output ->
                check(thumbnail.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
                    "缩略图编码失败"
                }
            }
            if (cached.exists()) cached.delete()
            if (!pendingThumbnail.renameTo(cached)) return thumbnail
            pruneCache()
            thumbnail
        } finally {
            source.delete()
            pendingThumbnail.delete()
        }
    }

    private fun videoFrame(source: File): Bitmap? = MediaMetadataRetriever().run {
        try {
            setDataSource(source.absolutePath)
            getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally {
            release()
        }
    }

    private fun scaleDown(source: Bitmap): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= THUMBNAIL_EDGE_PX) return source
        val ratio = THUMBNAIL_EDGE_PX.toFloat() / longest
        return Bitmap.createScaledBitmap(
            source,
            (source.width * ratio).toInt().coerceAtLeast(1),
            (source.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun isEligible(entry: PrivateRemoteEntry): Boolean {
        if (entry.isDirectory || entry.isSymbolicLink || entry.size <= 0) return false
        return when (entry.category) {
            PrivateFileCategory.IMAGE -> entry.size <= MAX_IMAGE_SOURCE_BYTES
            PrivateFileCategory.VIDEO -> entry.size <= MAX_VIDEO_SOURCE_BYTES
            else -> false
        }
    }

    private fun cacheFile(entry: PrivateRemoteEntry): File {
        val raw = "${entry.path}\u0000${entry.size}\u0000${entry.modifiedAtSeconds}"
        val key = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(cacheDirectory, "$key.jpg")
    }

    private fun pruneCache() {
        val files = cacheDirectory.listFiles { file -> file.extension == "jpg" }
            ?.sortedByDescending(File::lastModified)
            .orEmpty()
        var retainedBytes = 0L
        files.forEachIndexed { index, file ->
            retainedBytes += file.length()
            if (index >= MAX_CACHE_FILES || retainedBytes > MAX_CACHE_BYTES) file.delete()
        }
    }

    private companion object {
        const val CACHE_DIRECTORY = "private_file_thumbnails_v1"
        const val THUMBNAIL_EDGE_PX = 320
        const val JPEG_QUALITY = 84
        const val MAX_CACHE_FILES = 256
        const val MAX_CACHE_BYTES = 64L * 1024L * 1024L
        const val MAX_IMAGE_SOURCE_BYTES = 64L * 1024L * 1024L
        const val MAX_VIDEO_SOURCE_BYTES = 256L * 1024L * 1024L
    }
}
