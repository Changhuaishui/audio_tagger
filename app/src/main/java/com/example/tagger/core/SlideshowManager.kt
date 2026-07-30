package com.example.tagger.core

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import com.example.tagger.model.SlideshowImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/** 一个相册影集的元信息（用于专辑绑定选择器） */
data class AlbumInfo(
    val bucketId: String,
    val name: String,
    val count: Int
)

private const val TAG = "SlideshowManager"

/**
 * 幻灯片图片的磁盘管理器。
 *
 * 图片一律**复制**到 App 私有目录 `filesDir/slideshows/<songKey>/`，
 * 而不是保存 URI 引用——这样用户在相册删除原图、重启手机、换存储卡都不影响幻灯片。
 * 用 filesDir 而非 cacheDir，因为后者会被系统在低存储时清空。
 */
class SlideshowManager(private val context: Context) {

    companion object {
        private const val ROOT_DIR = "slideshows"

        /** 导入时压缩的长边上限（像素） */
        private const val MAX_EDGE = 1920

        private const val JPEG_QUALITY = 88

        /** 单个源文件体积上限，超过直接跳过（防御超大 RAW/全景图） */
        private const val MAX_SOURCE_BYTES = 30L * 1024 * 1024

        /** 每首歌的图片数量上限 */
        const val MAX_IMAGES_PER_SONG = 30
    }

    /** 导入结果 */
    data class ImportResult(
        val added: List<SlideshowImage>,
        val failed: Int,
        val error: String? = null
    )

    /**
     * 由歌曲 uri 推导稳定的 songKey。
     *
     * 用 uri 而非 filePath：本 App 的重命名主路径（MediaStore）成功后 uri 不变，
     * 而 filePath 必然改变；对 file:// 而言 uri 本身就是 filePath 的超集。
     */
    fun songKey(uri: Uri): String {
        val digest = MessageDigest.getInstance("MD5").digest(uri.toString().toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** 获取（必要时创建）某首歌的图片目录 */
    fun songDir(songKey: String): File {
        val dir = File(File(context.filesDir, ROOT_DIR), songKey)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun imageFile(songKey: String, image: SlideshowImage): File {
        val name = image.fileName ?: "invalid_${image.id}"
        return File(songDir(songKey), name)
    }

    /**
     * 列出设备上的图片相册影集（按图片数量降序）。
     * 需要 READ_MEDIA_IMAGES（Android 13+）或 READ_EXTERNAL_STORAGE 权限。
     */
    fun listAlbums(): List<AlbumInfo> {
        val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Images.Media.BUCKET_ID,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME
        )
        val map = LinkedHashMap<String, AlbumInfo>()
        try {
            context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_ID)
                val nameIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                while (c.moveToNext()) {
                    val bucketId = c.getString(idIdx) ?: continue
                    val name = c.getString(nameIdx) ?: "相册"
                    val existing = map[bucketId]
                    map[bucketId] = existing?.copy(count = existing.count + 1)
                        ?: AlbumInfo(bucketId, name, 1)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "列举相册失败", e)
        }
        return map.values.sortedByDescending { it.count }
    }

    /**
     * 查询某相册影集下的全部图片，按添加时间升序。
     * 返回带 contentUri 的 [SlideshowImage]，播放时按需解码，不复制到 App。
     */
    fun queryAlbumImages(bucketId: String): List<SlideshowImage> {
        val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATE_ADDED
        )
        val selection = "${MediaStore.Images.Media.BUCKET_ID} = ?"
        val selectionArgs = arrayOf(bucketId)
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} ASC"
        val result = mutableListOf<SlideshowImage>()
        try {
            context.contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val dateIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                while (c.moveToNext()) {
                    val id = c.getLong(idIdx)
                    val added = c.getLong(dateIdx) * 1000L
                    result += SlideshowImage(
                        id = id.toString(),
                        contentUri = ContentUris.withAppendedId(uri, id).toString(),
                        addedAt = added
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "查询相册图片失败: $bucketId", e)
        }
        return result
    }

    /**
     * 导入图片：逐张复制 + 降采样 + 修正 EXIF 朝向 + 压成 JPEG 落盘。
     *
     * 每张独立 try/catch，单张失败不影响其余。
     * 峰值内存任一时刻不超过 2 张长边 [MAX_EDGE] 的位图。
     */
    suspend fun importImages(
        songKey: String,
        uris: List<Uri>,
        existingCount: Int
    ): ImportResult = withContext(Dispatchers.IO) {
        val remaining = MAX_IMAGES_PER_SONG - existingCount
        if (remaining <= 0) {
            return@withContext ImportResult(
                emptyList(), uris.size,
                "每首歌最多 $MAX_IMAGES_PER_SONG 张图片"
            )
        }

        val accepted = uris.take(remaining)
        val truncated = uris.size - accepted.size
        val dir = songDir(songKey)
        val added = mutableListOf<SlideshowImage>()
        var failed = truncated

        accepted.forEach { uri ->
            val target = File(dir, "${System.currentTimeMillis()}_${(0..9999).random()}.jpg")
            try {
                val image = importSingle(uri, target)
                if (image != null) {
                    added += image
                } else {
                    failed++
                    if (target.exists()) target.delete()
                }
            } catch (e: IOException) {
                // 存储空间不足等 IO 错误：删除半成品后中止整批
                Log.e(TAG, "导入图片失败（IO）: $uri", e)
                if (target.exists()) target.delete()
                return@withContext ImportResult(
                    added, failed + 1, "存储空间不足，导入未完成"
                )
            } catch (t: Throwable) {
                // OutOfMemoryError 不是 Exception，必须捕 Throwable
                Log.e(TAG, "导入图片失败: $uri", t)
                failed++
                if (target.exists()) target.delete()
            }
        }

        val error = when {
            truncated > 0 -> "已达 $MAX_IMAGES_PER_SONG 张上限，$truncated 张未导入"
            failed > 0 -> "$failed 张图片导入失败"
            else -> null
        }
        Log.d(TAG, "导入完成: 成功 ${added.size} 张, 失败 $failed 张")
        ImportResult(added, failed, error)
    }

    /**
     * 复制单张图片。成功返回元数据，失败返回 null。
     * 注意：此函数内解码出的位图从不离开本函数，因此可以安全 recycle。
     */
    private fun importSingle(uri: Uri, target: File): SlideshowImage? {
        // 1. 体积预检
        val sourceSize = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull() ?: -1L
        if (sourceSize > MAX_SOURCE_BYTES) {
            Log.w(TAG, "源文件过大($sourceSize)，跳过: $uri")
            return null
        }

        // 2. 只探尺寸，不解码像素——防 OOM 第一道闸
        // 注意：inJustDecodeBounds 模式下 decodeStream 恒返回 null（只填充 bounds），
        // 不能把它的返回值当成功与否的判据，只能看 bounds.outWidth/outHeight
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = context.contentResolver.openInputStream(uri) ?: return null
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            Log.w(TAG, "无法解析图片尺寸: $uri")
            return null
        }

        // 3. 计算降采样倍率
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_EDGE * 2) {
            sample *= 2
        }

        // 4. 重新开流解码（InputStream 不可 reset）
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bitmap = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null

        // 5. 修正 EXIF 朝向（再开一次流）
        bitmap = applyExifRotation(uri, bitmap)

        // 6. 长边仍超限则精确缩放
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge > MAX_EDGE) {
            val ratio = MAX_EDGE.toFloat() / longEdge
            val scaled = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true
            )
            if (scaled !== bitmap) {
                bitmap.recycle()
                bitmap = scaled
            }
        }

        // 7. 落盘
        val width = bitmap.width
        val height = bitmap.height
        try {
            FileOutputStream(target).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                    return null
                }
            }
        } finally {
            bitmap.recycle()
        }

        return SlideshowImage(
            id = UUID.randomUUID().toString(),
            fileName = target.name,
            width = width,
            height = height
        )
    }

    /** 按 EXIF 朝向旋转位图；无需旋转时原样返回 */
    private fun applyExifRotation(uri: Uri, source: Bitmap): Bitmap {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return source
        }

        val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        if (rotated !== source) source.recycle()
        return rotated
    }

    /** 删除单张图片文件 */
    suspend fun deleteImage(songKey: String, image: SlideshowImage): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { imageFile(songKey, image).delete() }.getOrDefault(false)
        }

    /** 删除某首歌的全部图片与目录 */
    suspend fun deleteAll(songKey: String) = withContext(Dispatchers.IO) {
        runCatching { File(File(context.filesDir, ROOT_DIR), songKey).deleteRecursively() }
            .onFailure { Log.e(TAG, "清空幻灯片失败: $songKey", it) }
        Unit
    }

    /** 歌曲 uri 变化时迁移目录 */
    suspend fun migrateKey(oldKey: String, newKey: String): Boolean =
        withContext(Dispatchers.IO) {
            if (oldKey == newKey) return@withContext true
            val root = File(context.filesDir, ROOT_DIR)
            val from = File(root, oldKey)
            if (!from.exists()) return@withContext false
            val to = File(root, newKey)
            if (to.exists()) to.deleteRecursively()
            val ok = runCatching { from.renameTo(to) }.getOrDefault(false)
            Log.d(TAG, "迁移幻灯片目录 $oldKey -> $newKey: $ok")
            ok
        }

    /**
     * 清理孤儿目录：只删「磁盘上有目录但配置里没有记录」的，
     * 绝不因为歌曲文件找不到就删——外置存储未挂载时会误判。
     */
    suspend fun cleanupOrphanDirs(validKeys: Set<String>) = withContext(Dispatchers.IO) {
        val root = File(context.filesDir, ROOT_DIR)
        if (!root.exists()) return@withContext
        root.listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.name !in validKeys) {
                Log.d(TAG, "清理孤儿幻灯片目录: ${dir.name}")
                runCatching { dir.deleteRecursively() }
            }
        }
        Unit
    }
}
