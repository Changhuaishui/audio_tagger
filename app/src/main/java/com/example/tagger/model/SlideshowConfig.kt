package com.example.tagger.model

/**
 * 幻灯片图片来源模式。
 */
enum class SlideshowSource {
    /** 用户逐张导入并复制到 App 私有目录（传统模式） */
    IMPORTED,

    /** 绑定某个相册影集，播放时实时读取该相册的图片（不复制、不限张数） */
    ALBUM
}

/**
 * 幻灯片单张图片。
 *
 * - IMPORTED 模式：[fileName] 即磁盘文件名（位于 filesDir/slideshows/<songKey>/ 下），
 *   顺序由 [SlideshowConfig.images] 的列表顺序决定，调整顺序时磁盘零 IO。
 * - ALBUM 模式：[contentUri] 即相册图片的 MediaStore content:// URI，播放时按需解码，不落盘。
 */
data class SlideshowImage(
    val id: String,
    val fileName: String? = null,
    val contentUri: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val addedAt: Long = System.currentTimeMillis()
)

/** 切换节奏模式 */
enum class SlideshowTiming {
    /** 固定间隔（可调），循环播放直到歌曲结束 */
    FIXED,

    /** 平均分配到歌曲总时长，一轮正好放完 */
    EVEN
}

/** 播放页显示模式 */
enum class SlideshowDisplayMode {
    /** 沉浸式全屏幻灯片 */
    IMMERSIVE,

    /** 经典 280dp 封面卡片轮播 */
    CLASSIC
}

/**
 * 单首歌曲的幻灯片配置。
 *
 * @param songKey md5(uri.toString())，同时用作磁盘目录名
 * @param sourceUri 原始 uri.toString()，用于重命名迁移与排障
 */
data class SlideshowConfig(
    val songKey: String,
    val sourceUri: String,
    val source: SlideshowSource = SlideshowSource.IMPORTED,
    val albumBucketId: String? = null,
    val albumName: String? = null,
    val images: List<SlideshowImage> = emptyList(),
    val timing: SlideshowTiming = SlideshowTiming.FIXED,
    val intervalMs: Long = DEFAULT_INTERVAL_MS,
    val enabled: Boolean = true,
    val updatedAt: Long = 0L
) {
    /** 是否可用于播放（已启用，且 IMPORTED 至少有一张图 / ALBUM 已绑定相册） */
    val isUsable: Boolean
        get() = enabled && when (source) {
            SlideshowSource.IMPORTED -> images.isNotEmpty()
            SlideshowSource.ALBUM -> !albumBucketId.isNullOrEmpty()
        }

    companion object {
        const val DEFAULT_INTERVAL_MS = 5000L
    }
}
