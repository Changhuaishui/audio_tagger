package com.example.tagger.ui.player

import android.graphics.Bitmap
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.example.tagger.model.SlideshowImage

/**
 * 沉浸式全屏幻灯片背景。
 *
 * [index] 由 [SlideshowTimeline.indexAt] 从播放位置推导，是一个普通 Int——
 * 它不变时 Compose 会整体跳过这棵子树，因此虽然播放进度每 500ms 刷新一次，
 * 图片层并不会跟着每秒重绘两次。
 *
 * 用 Crossfade 而非自绘淡入淡出：转场期间它恰好只保留 2 个子节点，
 * 天然满足「内存里最多 3 张全屏位图」的约束。
 *
 * 加载中或解码失败时**什么都不画**，让下层已有的模糊封面透出来，优雅降级。
 */
@Composable
fun SlideshowBackground(
    images: List<SlideshowImage>,
    index: Int,
    loadBitmap: suspend (SlideshowImage, Int, Int) -> Bitmap?,
    modifier: Modifier = Modifier
) {
    if (images.isEmpty()) return

    // 按屏幕尺寸解码，避免把原图整张读进内存
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val reqW = remember(configuration.screenWidthDp, density) {
        with(density) { configuration.screenWidthDp.dp.roundToPx() }
    }
    val reqH = remember(configuration.screenHeightDp, density) {
        with(density) { configuration.screenHeightDp.dp.roundToPx() }
    }

    val safeIndex = index.coerceIn(0, images.lastIndex)

    // 预取下一张，使切换时几乎总是命中缓存（只预取 1 张，不破坏内存约束）
    LaunchedEffect(safeIndex, images) {
        if (images.size > 1) {
            val next = images[(safeIndex + 1) % images.size]
            loadBitmap(next, reqW, reqH)
        }
    }

    Crossfade(
        targetState = safeIndex,
        animationSpec = tween(durationMillis = 700),
        label = "slideshow",
        modifier = modifier.fillMaxSize()
    ) { page ->
        val image = images.getOrNull(page)
        val bitmap by produceState<Bitmap?>(initialValue = null, key1 = image?.id) {
            value = image?.let { loadBitmap(it, reqW, reqH) }
        }

        Box(modifier = Modifier.fillMaxSize()) {
            bitmap?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = "幻灯片",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            }
        }
    }
}
