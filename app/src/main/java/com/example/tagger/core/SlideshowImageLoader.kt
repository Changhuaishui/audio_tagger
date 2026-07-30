package com.example.tagger.core

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "SlideshowImageLoader"

/**
 * 幻灯片图片加载器：按需解码 + LRU 缓存。
 *
 * 硬性约束：任何时刻内存里最多 3 张全屏位图（当前张、预取的下一张、正在淡出的上一张）。
 * 绝不把 N 张图一次性全解码进列表——那是这类功能最常见的 OOM 来源。
 *
 * **故意不在 entryRemoved 里 recycle()**：Compose 的 `Image(bitmap.asImageBitmap())`
 * 持有底层 Bitmap 引用，若在缓存淘汰时 recycle 而该图还挂在正在淡出的 Crossfade
 * 子树上，会直接崩在 "Canvas: trying to use a recycled bitmap"。交给 GC 即可。
 */
class SlideshowImageLoader(maxKb: Int, private val resolver: ContentResolver? = null) {

    companion object {
        /** 全屏背景用的缓存容量：堆的 1/8 */
        fun fullScreenCacheKb(): Int =
            (Runtime.getRuntime().maxMemory() / 8 / 1024).toInt().coerceAtLeast(4 * 1024)

        /** 缩略图用的缓存容量：堆的 1/16 */
        fun thumbnailCacheKb(): Int =
            (Runtime.getRuntime().maxMemory() / 16 / 1024).toInt().coerceAtLeast(2 * 1024)
    }

    private val cache = object : LruCache<String, Bitmap>(maxKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount / 1024
    }

    /**
     * 解码图片到不超过 [reqW] x [reqH] 的尺寸。
     *
     * @param cfg 默认 RGB_565：全屏图位于渐变遮罩之下，色带不可见，内存直接减半
     * @return 失败（含 OOM）返回 null，UI 据此回退到底层模糊封面
     */
    suspend fun load(
        file: File,
        reqW: Int,
        reqH: Int,
        cfg: Bitmap.Config = Bitmap.Config.RGB_565
    ): Bitmap? = withContext(Dispatchers.IO) {
        val key = "${file.absolutePath}@${reqW}x${reqH}"
        cache.get(key)?.let { return@withContext it }

        try {
            if (!file.exists()) return@withContext null

            // 先只探尺寸
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null

            // AOSP 标准降采样算法
            var sample = 1
            if (reqW > 0 && reqH > 0) {
                while (bounds.outHeight / sample >= reqH && bounds.outWidth / sample >= reqW) {
                    sample *= 2
                }
                if (sample > 1) sample /= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = cfg
            }
            val bitmap = BitmapFactory.decodeFile(file.absolutePath, opts)
                ?: return@withContext null

            cache.put(key, bitmap)
            bitmap
        } catch (t: Throwable) {
            // OutOfMemoryError 不是 Exception，必须捕 Throwable
            Log.e(TAG, "解码幻灯片图片失败: ${file.name}", t)
            null
        }
    }

    /**
     * 从 content:// URI 解码图片（相册绑定模式用）。解码策略与 [load] 一致，仅来源不同。
     */
    suspend fun loadUri(
        uri: Uri,
        reqW: Int,
        reqH: Int,
        cfg: Bitmap.Config = Bitmap.Config.RGB_565
    ): Bitmap? = withContext(Dispatchers.IO) {
        val key = "uri:$uri@${reqW}x${reqH}"
        cache.get(key)?.let { return@withContext it }

        val r = resolver ?: return@withContext null
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            // 注意：inJustDecodeBounds 下 decodeStream 返回 null 属正常，不能拿它判空，
            // 只能靠 openInputStream 本身是否为 null 来判断（无权限 / URI 失效）
            r.openInputStream(uri) ?: return@withContext null
            r.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null

            var sample = 1
            if (reqW > 0 && reqH > 0) {
                while (bounds.outHeight / sample >= reqH && bounds.outWidth / sample >= reqW) {
                    sample *= 2
                }
                if (sample > 1) sample /= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = cfg
            }
            val bitmap = r.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return@withContext null

            cache.put(key, bitmap)
            bitmap
        } catch (t: Throwable) {
            Log.e(TAG, "解码相册图片失败: $uri", t)
            null
        }
    }

    /** 切歌时移除不属于当前歌曲的缓存条目，避免多首歌的图互相挤占 */
    fun trimForSong(songKey: String) {
        cache.snapshot().keys.forEach { key ->
            if (!key.contains("/$songKey/")) cache.remove(key)
        }
    }

    /** 移除某首歌的全部缓存条目（清空该歌幻灯片时调用） */
    fun removeForSong(songKey: String) {
        cache.snapshot().keys.forEach { key ->
            if (key.contains("/$songKey/")) cache.remove(key)
        }
    }

    fun clear() = cache.evictAll()
}
