package com.example.tagger.ui.player

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.tagger.core.SlideshowManager
import com.example.tagger.model.SlideshowConfig
import com.example.tagger.model.SlideshowImage
import com.example.tagger.model.SlideshowTiming
import com.example.tagger.ui.theme.AppPrimaryColor

private const val THUMB_PX = 360

/**
 * 幻灯片管理弹窗：导入 / 删除 / 调序 / 设置切换节奏。
 *
 * 选图用系统照片选择器（[ActivityResultContracts.PickMultipleVisualMedia]）：
 * minSdk 33 上始终可用，且**不需要 READ_MEDIA_IMAGES 权限**——选择器运行在独立进程，
 * 只对用户勾选的 URI 授予一次性读权限。这些 URI 不能 takePersistableUriPermission，
 * 但我们在回调里立刻复制到 App 私有目录，授权只需活到复制完成。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SlideshowManageSheet(
    songTitle: String,
    songDurationMs: Long,
    config: SlideshowConfig?,
    isImporting: Boolean,
    loadThumbnail: suspend (SlideshowImage, Int) -> Bitmap?,
    onPickImages: (List<Uri>) -> Unit,
    onDeleteImage: (SlideshowImage) -> Unit,
    onMoveImage: (from: Int, to: Int) -> Unit,
    onSetTiming: (SlideshowTiming) -> Unit,
    onSetIntervalMs: (Long) -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit
) {
    val images = config?.images ?: emptyList()
    val timing = config?.timing ?: SlideshowTiming.FIXED
    val intervalMs = config?.intervalMs ?: SlideshowConfig.DEFAULT_INTERVAL_MS
    val enabled = config?.enabled ?: true
    var showClearConfirm by remember { mutableStateOf(false) }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(
            SlideshowManager.MAX_IMAGES_PER_SONG
        )
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) onPickImages(uris)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding()
        ) {
            // 标题栏
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("歌曲幻灯片", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        songTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "关闭")
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // 添加图片
            if (isImporting) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = AppPrimaryColor
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text("正在导入…", style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                OutlinedButton(
                    onClick = {
                        photoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Icon(
                        Icons.Outlined.AddPhotoAlternate,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("添加图片（已有 ${images.size}/${SlideshowManager.MAX_IMAGES_PER_SONG} 张）")
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // 图片网格
            if (images.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(96.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "还没有图片。导入后播放这首歌时会自动轮播，直到歌曲结束。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(images, key = { it.id }) { image ->
                        val position = images.indexOfFirst { it.id == image.id }
                        SlideshowThumbnail(
                            image = image,
                            position = position,
                            total = images.size,
                            loadThumbnail = loadThumbnail,
                            onDelete = { onDeleteImage(image) },
                            onMoveLeft = { if (position > 0) onMoveImage(position, position - 1) },
                            onMoveRight = {
                                if (position < images.lastIndex) onMoveImage(position, position + 1)
                            }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))

            // 切换间隔
            Text("切换间隔", style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SlideshowTimeline.PRESET_INTERVALS_MS.forEach { ms ->
                    FilterChip(
                        selected = timing == SlideshowTiming.FIXED && intervalMs == ms,
                        onClick = { onSetIntervalMs(ms) },
                        enabled = timing == SlideshowTiming.FIXED,
                        label = { Text("${ms / 1000} 秒") }
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // 平均分配到歌曲时长
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("平均分配到歌曲时长", style = MaterialTheme.typography.bodyLarge)
                    val subtitle = if (images.isEmpty() || songDurationMs <= 0L) {
                        "一轮正好放完，不循环"
                    } else {
                        val slot = SlideshowTimeline.evenSlotMs(songDurationMs, images.size)
                        "每张约 %.1f 秒".format(slot / 1000f)
                    }
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = timing == SlideshowTiming.EVEN,
                    onCheckedChange = {
                        onSetTiming(if (it) SlideshowTiming.EVEN else SlideshowTiming.FIXED)
                    },
                    enabled = config != null
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // 启用开关
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("启用幻灯片", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "关闭后播放页回到普通封面显示",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = onSetEnabled,
                    enabled = config != null
                )
            }

            if (images.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(
                    onClick = { showClearConfirm = true },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("清空全部图片")
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空幻灯片") },
            text = { Text("将删除这首歌的全部 ${images.size} 张幻灯片图片，此操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    onClearAll()
                }) {
                    Text("清空", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            }
        )
    }
}

/**
 * 单张缩略图格子。
 *
 * 调序用左右箭头而非拖拽：Compose foundation 没有内置可重排网格，
 * 拖拽需要引第三方库或手写大量 pointerInput，箭头零依赖且够用。
 */
@Composable
private fun SlideshowThumbnail(
    image: SlideshowImage,
    position: Int,
    total: Int,
    loadThumbnail: suspend (SlideshowImage, Int) -> Bitmap?,
    onDelete: () -> Unit,
    onMoveLeft: () -> Unit,
    onMoveRight: () -> Unit
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = image.id) {
        value = loadThumbnail(image, THUMB_PX)
    }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            bitmap?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = "幻灯片第 ${position + 1} 张",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            }

            // 左下角序号
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    "${position + 1}",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White
                )
            }

            // 右上角删除
            IconButton(
                onClick = onDelete,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(2.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f))
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "删除",
                    tint = Color.White,
                    modifier = Modifier.size(14.dp)
                )
            }
        }

        // 调序箭头
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            IconButton(
                onClick = onMoveLeft,
                enabled = position > 0,
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                    contentDescription = "前移",
                    modifier = Modifier.size(18.dp)
                )
            }
            IconButton(
                onClick = onMoveRight,
                enabled = position < total - 1,
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "后移",
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
