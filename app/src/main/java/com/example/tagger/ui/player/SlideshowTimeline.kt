package com.example.tagger.ui.player

import com.example.tagger.model.SlideshowTiming

/**
 * 幻灯片计时：由播放位置**推导**当前应显示的图片下标，而不是跑一个独立定时器。
 *
 * 这样暂停、拖动进度条、切歌、旋转屏幕、退到后台再回来，全部自动正确——
 * 因为下标是 currentPosition 的纯函数，没有任何自己的状态会跟音频跑偏。
 *
 * 唯一代价：PlayerViewModel 的进度 ticker 是 500ms，切图最多晚 500ms，
 * 配 700ms 的 Crossfade 完全无感。不要为此调快 ticker——那会翻倍
 * PlayerUiState 的产生频率，波及进度条等所有订阅者。
 */
object SlideshowTimeline {

    /** EVEN 模式下每张图的最短占用时长 */
    const val MIN_SLOT_MS = 1500L

    /** FIXED 模式下允许的最短间隔 */
    const val MIN_INTERVAL_MS = 1000L

    /** UI 上可选的间隔预设 */
    val PRESET_INTERVALS_MS = listOf(3000L, 5000L, 8000L, 10_000L)

    /**
     * 推导当前应显示的图片下标。
     *
     * @param positionMs 当前播放位置
     * @param durationMs 歌曲总时长，未知时传 0
     * @param count 图片总数
     */
    fun indexAt(
        positionMs: Long,
        durationMs: Long,
        timing: SlideshowTiming,
        intervalMs: Long,
        count: Int
    ): Int {
        if (count <= 1) return 0
        val pos = positionMs.coerceAtLeast(0L)

        // EVEN 模式需要已知时长；缓冲中 duration 还是 0 时降级为 FIXED，
        // 等 duration 到位后下标会自动重算自纠正
        if (timing == SlideshowTiming.EVEN && durationMs > 0L) {
            val rawSlot = durationMs / count
            return if (rawSlot >= MIN_SLOT_MS) {
                // 正常情况：每张恰好出现一次，末尾停在最后一张（"平均分配"的语义）
                (pos / rawSlot).toInt().coerceIn(0, count - 1)
            } else {
                // 歌太短 / 图太多：抬到最短时长并改为循环，避免提前定格在最后一张
                ((pos / MIN_SLOT_MS) % count).toInt()
            }
        }

        val interval = intervalMs.coerceAtLeast(MIN_INTERVAL_MS)
        return ((pos / interval) % count).toInt()
    }

    /** EVEN 模式下每张图实际占用的时长，供 UI 显示「每张约 X.X 秒」 */
    fun evenSlotMs(durationMs: Long, count: Int): Long {
        if (count <= 0 || durationMs <= 0L) return 0L
        return (durationMs / count).coerceAtLeast(MIN_SLOT_MS)
    }
}
