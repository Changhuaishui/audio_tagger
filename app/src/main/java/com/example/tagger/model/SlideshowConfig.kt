package com.example.tagger.model

/**
 * 幻灯片单张图片。
 *
 * fileName 即磁盘上的文件名（位于 filesDir/slideshows/<songKey>/ 下），
 * 顺序**不编码进文件名**，而是由 [SlideshowConfig.images] 的列表顺序决定——
 * 这样调整顺序时磁盘零 IO、零重命名风险。
 */
data class SlideshowImage(
    val id: String,
    val fileName: String,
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
    val images: List<SlideshowImage> = emptyList(),
    val timing: SlideshowTiming = SlideshowTiming.FIXED,
    val intervalMs: Long = DEFAULT_INTERVAL_MS,
    val enabled: Boolean = true,
    val updatedAt: Long = 0L
) {
    /** 是否可用于播放（已启用且至少有一张图） */
    val isUsable: Boolean
        get() = enabled && images.isNotEmpty()

    companion object {
        const val DEFAULT_INTERVAL_MS = 5000L
    }
}
