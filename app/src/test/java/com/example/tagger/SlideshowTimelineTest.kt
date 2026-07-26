package com.example.tagger

import com.example.tagger.model.SlideshowTiming
import com.example.tagger.ui.player.SlideshowTimeline
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [SlideshowTimeline.indexAt] 是纯函数，幻灯片的全部时序行为都压在这里，
 * 因此值得单测覆盖各类边界。
 */
class SlideshowTimelineTest {

    // ==================== 边界：0 张 / 1 张 ====================

    @Test
    fun `没有图片时下标恒为 0`() {
        assertEquals(
            0,
            SlideshowTimeline.indexAt(99_000L, 200_000L, SlideshowTiming.FIXED, 5000L, 0)
        )
    }

    @Test
    fun `只有一张图时下标恒为 0`() {
        assertEquals(
            0,
            SlideshowTimeline.indexAt(99_000L, 200_000L, SlideshowTiming.FIXED, 5000L, 1)
        )
    }

    // ==================== FIXED：按间隔推进并循环 ====================

    @Test
    fun `FIXED 模式按间隔推进`() {
        val count = 3
        val interval = 5000L
        assertEquals(0, SlideshowTimeline.indexAt(0L, 0L, SlideshowTiming.FIXED, interval, count))
        assertEquals(0, SlideshowTimeline.indexAt(4_999L, 0L, SlideshowTiming.FIXED, interval, count))
        assertEquals(1, SlideshowTimeline.indexAt(5_000L, 0L, SlideshowTiming.FIXED, interval, count))
        assertEquals(2, SlideshowTimeline.indexAt(10_000L, 0L, SlideshowTiming.FIXED, interval, count))
    }

    @Test
    fun `FIXED 模式放完最后一张后循环回第一张`() {
        val count = 3
        val interval = 5000L
        assertEquals(0, SlideshowTimeline.indexAt(15_000L, 0L, SlideshowTiming.FIXED, interval, count))
        assertEquals(1, SlideshowTimeline.indexAt(20_000L, 0L, SlideshowTiming.FIXED, interval, count))
    }

    @Test
    fun `非法间隔被抬到下限而不是除零崩溃`() {
        // interval = 0 会导致除零，必须被 coerce 到 MIN_INTERVAL_MS
        assertEquals(
            1,
            SlideshowTimeline.indexAt(1_000L, 0L, SlideshowTiming.FIXED, 0L, 4)
        )
        assertEquals(
            2,
            SlideshowTimeline.indexAt(2_500L, 0L, SlideshowTiming.FIXED, -100L, 4)
        )
    }

    @Test
    fun `负的播放位置被钳为 0`() {
        assertEquals(
            0,
            SlideshowTimeline.indexAt(-5_000L, 0L, SlideshowTiming.FIXED, 5000L, 3)
        )
    }

    // ==================== EVEN：平均分配 ====================

    @Test
    fun `EVEN 模式把时长平均分给每张图`() {
        val duration = 240_000L // 4 分钟
        val count = 8           // 每张 30 秒
        assertEquals(0, SlideshowTimeline.indexAt(0L, duration, SlideshowTiming.EVEN, 5000L, count))
        assertEquals(0, SlideshowTimeline.indexAt(29_999L, duration, SlideshowTiming.EVEN, 5000L, count))
        assertEquals(1, SlideshowTimeline.indexAt(30_000L, duration, SlideshowTiming.EVEN, 5000L, count))
        assertEquals(7, SlideshowTimeline.indexAt(239_999L, duration, SlideshowTiming.EVEN, 5000L, count))
    }

    @Test
    fun `EVEN 模式末尾停在最后一张而不是回绕`() {
        val duration = 240_000L
        val count = 8
        // 播放位置略微超过时长（ExoPlayer 收尾时可能出现）不应回绕到第 0 张
        assertEquals(
            7,
            SlideshowTimeline.indexAt(250_000L, duration, SlideshowTiming.EVEN, 5000L, count)
        )
    }

    @Test
    fun `EVEN 模式在时长未知时降级为固定间隔`() {
        // duration = 0（缓冲中），应按 intervalMs 推进，而不是除零
        assertEquals(
            2,
            SlideshowTimeline.indexAt(10_000L, 0L, SlideshowTiming.EVEN, 5000L, 4)
        )
    }

    @Test
    fun `EVEN 模式歌太短图太多时抬到最短时长并循环`() {
        // 10 秒的歌配 20 张图 -> 每张 0.5 秒，低于 MIN_SLOT_MS(1.5s)
        val duration = 10_000L
        val count = 20
        assertEquals(
            0,
            SlideshowTimeline.indexAt(0L, duration, SlideshowTiming.EVEN, 5000L, count)
        )
        assertEquals(
            1,
            SlideshowTimeline.indexAt(SlideshowTimeline.MIN_SLOT_MS, duration, SlideshowTiming.EVEN, 5000L, count)
        )
        // 循环而非定格：位置远超时长时仍在推进
        assertEquals(
            2,
            SlideshowTimeline.indexAt(SlideshowTimeline.MIN_SLOT_MS * 2, duration, SlideshowTiming.EVEN, 5000L, count)
        )
    }

    // ==================== evenSlotMs ====================

    @Test
    fun `evenSlotMs 计算每张图时长并遵守下限`() {
        assertEquals(30_000L, SlideshowTimeline.evenSlotMs(240_000L, 8))
        assertEquals(SlideshowTimeline.MIN_SLOT_MS, SlideshowTimeline.evenSlotMs(10_000L, 20))
        assertEquals(0L, SlideshowTimeline.evenSlotMs(240_000L, 0))
        assertEquals(0L, SlideshowTimeline.evenSlotMs(0L, 8))
    }
}
