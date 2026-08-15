package com.example.tagger.ui

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.tagger.model.ScannedAudioItem
import com.example.tagger.shizuku.ShizukuAccessState
import com.example.tagger.ui.theme.AppPrimaryColor
import com.example.tagger.ui.theme.AppleGray1
import com.example.tagger.ui.theme.AppleGray5
import com.example.tagger.ui.theme.AppleGray6

/**
 * 雷达扫描对话框 - 支持自定义路径过滤
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RadarScanDialog(
    isScanning: Boolean,
    scanProgress: Float,
    scannedItems: List<ScannedAudioItem>,
    selectedUris: Set<Uri>,
    existingPaths: Set<String>,  // 已导入文件的路径（用于去重）
    // 路径选择相关
    availablePaths: List<ScanPathOption> = emptyList(),
    selectedPaths: List<String> = emptyList(),
    onTogglePath: (String) -> Unit = {},
    onToggleAllPaths: () -> Unit = {},
    onAddSafFolder: () -> Unit = {},  // 添加应用私有目录（SAF 授权，如 Telegram）
    shizukuAccessState: ShizukuAccessState = ShizukuAccessState.Checking,
    onRequestShizukuAccess: () -> Unit = {},
    onOpenPrivateFiles: () -> Unit = {},
    // 扫描操作
    onStartScan: () -> Unit,
    onCancelScan: () -> Unit = {},
    onToggleSelection: (Uri) -> Unit,
    onSelectAll: () -> Unit,
    onDeselectAll: () -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit
) {
    // 判断当前阶段
    val isDetectingPaths = isScanning && availablePaths.isEmpty() && scannedItems.isEmpty()
    // 即使 MediaStore 当前没有目录，也要保留 Shizuku/SAF 授权入口，避免出现空白弹窗。
    val isPathSelectionPhase = !isScanning && scannedItems.isEmpty()
    val isScanningFiles = isScanning && availablePaths.isNotEmpty()
    val hasResults = scannedItems.isNotEmpty()

    // 可选中的项目 (排除已导入的，根据 filePath 判断)
    val selectableItems = scannedItems.filter { it.path == null || it.path !in existingPaths }
    val allSelectableUris = selectableItems.map { it.uri }.toSet()
    val isAllSelected = allSelectableUris.isNotEmpty() && selectedUris.containsAll(allSelectableUris)

    // 路径全选状态
    val isAllPathsSelected = availablePaths.isNotEmpty() &&
        selectedPaths.size == availablePaths.size

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = !isScanning,
            dismissOnClickOutside = !isScanning
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.85f),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // 标题栏
                TopAppBar(
                    title = {
                        Text(
                            when {
                                isPathSelectionPhase -> "选择扫描目录"
                                hasResults -> "扫描结果"
                                else -> "雷达扫描"
                            }
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss, enabled = !isScanning) {
                            Icon(Icons.Default.Close, "关闭")
                        }
                    },
                    actions = {
                        // 路径选择阶段：全选按钮
                        if (isPathSelectionPhase) {
                            TextButton(onClick = onToggleAllPaths) {
                                Text(
                                    if (isAllPathsSelected) "取消全选" else "全选",
                                    color = AppPrimaryColor
                                )
                            }
                        }
                        // 结果阶段：全选按钮
                        if (hasResults && !isScanning) {
                            TextButton(
                                onClick = if (isAllSelected) onDeselectAll else onSelectAll
                            ) {
                                Text(
                                    if (isAllSelected) "取消全选" else "全选",
                                    color = AppPrimaryColor
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                )

                // 内容区
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    when {
                        // 正在检测可用路径
                        isDetectingPaths -> {
                            LoadingState(message = "正在检测音频目录...")
                        }
                        // 路径选择阶段
                        isPathSelectionPhase -> {
                            PathSelectionList(
                                paths = availablePaths,
                                selectedPaths = selectedPaths,
                                onTogglePath = onTogglePath,
                                onAddSafFolder = onAddSafFolder,
                                shizukuAccessState = shizukuAccessState,
                                onRequestShizukuAccess = onRequestShizukuAccess,
                                onOpenPrivateFiles = onOpenPrivateFiles
                            )
                        }
                        // 扫描文件中
                        isScanningFiles -> {
                            LoadingState(
                                message = "正在扫描音频文件...",
                                onCancel = onCancelScan
                            )
                        }
                        // 显示扫描结果
                        hasResults -> {
                            ScanResultList(
                                items = scannedItems,
                                selectedUris = selectedUris,
                                existingPaths = existingPaths,
                                onToggleSelection = onToggleSelection
                            )
                        }
                        // 空结果
                        !isScanning && availablePaths.isNotEmpty() -> {
                            EmptyScanResult()
                        }
                    }
                }

                // 底部操作栏 - 路径选择阶段
                AnimatedVisibility(visible = isPathSelectionPhase) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 3.dp
                    ) {
                        Column {
                            HorizontalDivider(color = AppleGray5)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // 统计信息
                                val totalAudioCount = availablePaths
                                    .filter { it.path in selectedPaths && !it.isShizuku }
                                    .sumOf { it.audioCount }
                                Column {
                                    Text(
                                        "已选 ${selectedPaths.size} 个目录",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        if (availablePaths.any { it.path in selectedPaths && it.isShizuku }) {
                                            "媒体库约 $totalAudioCount 个，私有目录将在扫描时统计"
                                        } else {
                                            "约 $totalAudioCount 个音频文件"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = AppleGray1
                                    )
                                }

                                // 开始扫描按钮
                                Button(
                                    onClick = onStartScan,
                                    enabled = selectedPaths.isNotEmpty(),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = AppPrimaryColor
                                    )
                                ) {
                                    Icon(
                                        Icons.Outlined.Radar,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("开始扫描")
                                }
                            }
                        }
                    }
                }

                // 底部操作栏 - 结果阶段
                AnimatedVisibility(visible = hasResults && !isScanning) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 3.dp
                    ) {
                        Column {
                            HorizontalDivider(color = AppleGray5)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // 统计信息
                                Column {
                                    Text(
                                        "发现 ${scannedItems.size} 个文件",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    val existingInScan = scannedItems.count { it.path != null && it.path in existingPaths }
                                    if (existingInScan > 0) {
                                        Text(
                                            "其中 $existingInScan 个已导入",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = AppleGray1
                                        )
                                    }
                                }

                                // 导入按钮
                                Button(
                                    onClick = onImport,
                                    enabled = selectedUris.isNotEmpty(),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = AppPrimaryColor
                                    )
                                ) {
                                    Text(
                                        if (selectedUris.isEmpty()) "导入"
                                        else "导入 (${selectedUris.size})"
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LoadingState(message: String, onCancel: (() -> Unit)? = null) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(64.dp),
            color = AppPrimaryColor,
            strokeWidth = 4.dp
        )

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            message,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )

        if (onCancel != null) {
            Spacer(modifier = Modifier.height(16.dp))
            TextButton(onClick = onCancel) {
                Text("取消扫描", color = AppPrimaryColor)
            }
        }
    }
}

@Composable
private fun PathSelectionList(
    paths: List<ScanPathOption>,
    selectedPaths: List<String>,
    onTogglePath: (String) -> Unit,
    onAddSafFolder: () -> Unit = {},
    shizukuAccessState: ShizukuAccessState,
    onRequestShizukuAccess: () -> Unit,
    onOpenPrivateFiles: () -> Unit
) {
    LazyColumn(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text(
                "选择要扫描的目录：",
                style = MaterialTheme.typography.bodySmall,
                color = AppleGray1,
                modifier = Modifier.padding(start = 4.dp, bottom = 4.dp)
            )
        }

        items(paths, key = { it.path }) { pathOption ->
            PathOptionRow(
                option = pathOption,
                isSelected = pathOption.path in selectedPaths,
                onToggle = { onTogglePath(pathOption.path) }
            )
        }

        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = AppPrimaryColor.copy(alpha = 0.07f)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        "无需 Shizuku：应用内无线 ADB",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "可浏览 Android/data，分类图片、音频、视频等文件，并安全复制到自选目录。源文件只读。",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppleGray1
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = onOpenPrivateFiles,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = AppPrimaryColor)
                    ) {
                        Text("打开私有文件扫描")
                    }
                }
            }
        }

        item {
            ShizukuAccessCard(
                state = shizukuAccessState,
                onRequestAccess = onRequestShizukuAccess
            )
        }

        // 拓展扫描：添加应用私有目录（如 Telegram 的 Android/data 目录）
        item {
            OutlinedButton(
                onClick = onAddSafFolder,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = AppPrimaryColor
                )
            ) {
                Icon(
                    Icons.Outlined.CreateNewFolder,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("尝试系统目录授权（部分 ROM）")
            }
        }

        item {
            Text(
                "Android 13+ 通常会阻止 SAF 选择 Android/data；此入口仅作为 ROM 兼容通道。",
                style = MaterialTheme.typography.labelSmall,
                color = AppleGray1,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }

        item {
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ShizukuAccessCard(
    state: ShizukuAccessState,
    onRequestAccess: () -> Unit
) {
    val title: String
    val detail: String
    val actionLabel: String
    val actionEnabled: Boolean
    when (state) {
        ShizukuAccessState.Checking -> {
            title = "正在检测 Shizuku"
            detail = "正在检查服务与已有授权…"
            actionLabel = "检测中"
            actionEnabled = false
        }
        ShizukuAccessState.Connecting -> {
            title = "正在连接私有目录服务"
            detail = "首次启动 UserService 可能需要几秒钟。"
            actionLabel = "连接中"
            actionEnabled = false
        }
        ShizukuAccessState.NotRunning -> {
            title = "Shizuku 未运行"
            detail = "请安装并通过无线调试启动 Shizuku，然后返回这里重试。"
            actionLabel = "重新检测"
            actionEnabled = true
        }
        ShizukuAccessState.PermissionRequired -> {
            title = "需要 Shizuku 授权"
            detail = "授权后会在 Telegram 目录创建并立即删除一个临时文件，用于验证读写能力。"
            actionLabel = "授权并检测"
            actionEnabled = true
        }
        ShizukuAccessState.PermissionDenied -> {
            title = "Shizuku 授权已拒绝"
            detail = "请在 Shizuku 的授权应用列表中允许 AudioTagger。"
            actionLabel = "再次检测"
            actionEnabled = true
        }
        ShizukuAccessState.TargetMissing -> {
            title = "未找到 Telegram 私有目录"
            detail = "请先让 Telegram 下载至少一个文件，或确认使用的是 org.telegram.messenger。"
            actionLabel = "重新检测"
            actionEnabled = true
        }
        is ShizukuAccessState.Ready -> {
            title = if (state.canWrite) "Shizuku 已就绪（可读写）" else "Shizuku 已就绪（写入待验证）"
            detail = "uid=${state.uid}，根目录当前 ${state.entryCount} 个直接条目。${state.detail}"
            actionLabel = if (state.canWrite) "重新检测" else "验证写入"
            actionEnabled = true
        }
        is ShizukuAccessState.Unavailable -> {
            title = "Shizuku 暂不可用"
            detail = state.reason
            actionLabel = "重新检测"
            actionEnabled = true
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = AppPrimaryColor.copy(alpha = 0.07f)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = AppleGray1
            )
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = onRequestAccess,
                enabled = actionEnabled,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = AppPrimaryColor)
            ) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
private fun PathOptionRow(
    option: ScanPathOption,
    isSelected: Boolean,
    onToggle: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
        shape = RoundedCornerShape(12.dp),
        color = if (isSelected) AppPrimaryColor.copy(alpha = 0.1f)
               else MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = isSelected,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(
                    checkedColor = AppPrimaryColor,
                    uncheckedColor = AppleGray1
                )
            )

            Spacer(modifier = Modifier.width(12.dp))

            // 文件夹图标
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(AppleGray6),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Outlined.Folder,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = AppPrimaryColor
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = option.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (option.isSafTree || option.isShizuku) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(2.dp))

                Text(
                    text = if (option.isShizuku) "连接已就绪，扫描时统计" else "${option.audioCount} 个音频文件",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppleGray1
                )
            }

            // 私有目录访问来源标识
            if (option.isSafTree || option.isShizuku) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = AppPrimaryColor.copy(alpha = 0.1f)
                ) {
                    Text(
                        if (option.isShizuku) "Shizuku" else "SAF",
                        style = MaterialTheme.typography.labelSmall,
                        color = AppPrimaryColor,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyScanResult() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            Icons.Outlined.MusicNote,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = AppleGray1
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "未发现音频文件",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            "选中的目录中没有找到音频文件",
            style = MaterialTheme.typography.bodyMedium,
            color = AppleGray1
        )
    }
}

@Composable
private fun ScanResultList(
    items: List<ScannedAudioItem>,
    selectedUris: Set<Uri>,
    existingPaths: Set<String>,  // 已导入文件的路径（用于去重）
    onToggleSelection: (Uri) -> Unit
) {
    LazyColumn(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(items, key = { it.uri.toString() }) { item ->
            val isExisting = item.path != null && item.path in existingPaths
            val isSelected = item.uri in selectedUris

            ScannedAudioItemRow(
                item = item,
                isSelected = isSelected,
                isExisting = isExisting,
                onToggle = {
                    if (!isExisting) {
                        onToggleSelection(item.uri)
                    }
                }
            )
        }

        item {
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ScannedAudioItemRow(
    item: ScannedAudioItem,
    isSelected: Boolean,
    isExisting: Boolean,
    onToggle: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !isExisting, onClick = onToggle),
        shape = RoundedCornerShape(12.dp),
        color = when {
            isExisting -> AppleGray6.copy(alpha = 0.5f)
            isSelected -> AppPrimaryColor.copy(alpha = 0.1f)
            else -> MaterialTheme.colorScheme.surface
        }
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 复选框或已导入图标
            if (isExisting) {
                Icon(
                    Icons.Outlined.CheckCircle,
                    contentDescription = "已导入",
                    modifier = Modifier.size(24.dp),
                    tint = AppPrimaryColor
                )
            } else {
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = null,
                    colors = CheckboxDefaults.colors(
                        checkedColor = AppPrimaryColor,
                        uncheckedColor = AppleGray1
                    )
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            // 音乐图标
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(AppleGray6),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Outlined.MusicNote,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (isExisting) AppleGray1.copy(alpha = 0.5f) else AppleGray1
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            // 文件信息
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (isExisting)
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    else
                        MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(2.dp))

                Text(
                    text = item.displayArtist,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (isExisting) AppleGray1.copy(alpha = 0.5f) else AppleGray1
                )

                Spacer(modifier = Modifier.height(4.dp))

                // 时长和大小
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = item.formattedDuration,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isExisting) AppleGray1.copy(alpha = 0.5f) else AppleGray1
                    )
                    Text(
                        text = item.formattedSize,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isExisting) AppleGray1.copy(alpha = 0.5f) else AppleGray1
                    )
                }
            }

            // 已导入标签
            if (isExisting) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = AppPrimaryColor.copy(alpha = 0.1f)
                ) {
                    Text(
                        "已导入",
                        style = MaterialTheme.typography.labelSmall,
                        color = AppPrimaryColor,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}
