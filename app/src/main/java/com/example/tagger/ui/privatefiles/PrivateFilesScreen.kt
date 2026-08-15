package com.example.tagger.ui.privatefiles

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.tagger.privatefiles.PrivateFileCategory
import com.example.tagger.privatefiles.PrivatePathPolicy
import com.example.tagger.privatefiles.PrivateRemoteEntry
import com.example.tagger.ui.theme.AppPrimaryColor
import com.example.tagger.ui.theme.AppleGray1
import com.example.tagger.ui.theme.AppleGray5
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrivateFilesScreen(
    state: PrivateFilesUiState,
    onClose: () -> Unit,
    onConnectExisting: () -> Unit,
    onFindPairingService: () -> Unit,
    onPairingPortChange: (String) -> Unit,
    onPairingCodeChange: (String) -> Unit,
    onConnectionPortChange: (String) -> Unit,
    onPairAndConnect: () -> Unit,
    onOpenDirectory: (String) -> Unit,
    onGoToParent: () -> Unit,
    onRefresh: () -> Unit,
    onRecursiveScan: () -> Unit,
    onCategoryFilter: (PrivateFileCategory?) -> Unit,
    onToggleFile: (String) -> Unit,
    onToggleAllVisible: () -> Unit,
    onSelectNewest: () -> Unit,
    onChooseDestination: () -> Unit,
    onSave: () -> Unit,
    onRequestMove: () -> Unit,
    onConfirmMove: () -> Unit,
    onDismissMove: () -> Unit,
    onCancelOperation: () -> Unit,
    loadThumbnail: suspend (PrivateRemoteEntry) -> Bitmap?
) {
    val busy = state.isScanning || state.isExporting || state.isLoadingDirectory ||
        state.adbPhase in setOf(
            LocalAdbPhase.FINDING_PAIRING,
            LocalAdbPhase.PAIRING,
            LocalAdbPhase.CONNECTING
        )
    val canGoUp = state.adbPhase == LocalAdbPhase.READY &&
        (state.isRecursiveResults || state.currentPath != PrivatePathPolicy.ROOT)

    BackHandler {
        when {
            state.showMoveConfirmation -> onDismissMove()
            state.isDeletingSources -> Unit
            busy -> onCancelOperation()
            canGoUp -> onGoToParent()
            else -> onClose()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Android/data 文件")
                        if (state.adbPhase == LocalAdbPhase.READY) {
                            Text(
                                if (state.isRecursiveResults) "递归结果 · 最新优先" else "已记住当前目录",
                                style = MaterialTheme.typography.labelSmall,
                                color = AppleGray1
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            when {
                                busy -> onCancelOperation()
                                canGoUp -> onGoToParent()
                                else -> onClose()
                            }
                        },
                        enabled = !state.isDeletingSources
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
                actions = {
                    if (state.adbPhase == LocalAdbPhase.READY && !busy) {
                        TextButton(onClick = onSelectNewest) { Text("选最新") }
                        TextButton(onClick = onToggleAllVisible) { Text("全选") }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        bottomBar = {
            if (state.adbPhase == LocalAdbPhase.READY && !state.isScanning) {
                TransferBar(
                    state = state,
                    onChooseDestination = onChooseDestination,
                    onSave = onSave,
                    onMove = onRequestMove,
                    onCancel = onCancelOperation
                )
            }
        }
    ) { innerPadding ->
        Box(Modifier.fillMaxSize().padding(innerPadding)) {
            when {
                state.adbPhase != LocalAdbPhase.READY -> ConnectionSetup(
                    state = state,
                    onConnectExisting = onConnectExisting,
                    onFindPairingService = onFindPairingService,
                    onPairingPortChange = onPairingPortChange,
                    onPairingCodeChange = onPairingCodeChange,
                    onConnectionPortChange = onConnectionPortChange,
                    onPairAndConnect = onPairAndConnect,
                    onCancel = onCancelOperation
                )
                state.isScanning -> BusyContent(
                    title = "正在递归扫描…",
                    detail = state.statusMessage,
                    onCancel = onCancelOperation
                )
                else -> FileBrowser(
                    state = state,
                    onOpenDirectory = onOpenDirectory,
                    onRefresh = onRefresh,
                    onRecursiveScan = onRecursiveScan,
                    onCategoryFilter = onCategoryFilter,
                    onToggleFile = onToggleFile,
                    loadThumbnail = loadThumbnail
                )
            }

            if (state.isLoadingDirectory && state.adbPhase == LocalAdbPhase.READY) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = AppPrimaryColor)
                            Spacer(Modifier.height(12.dp))
                            Text("正在读取已记住的目录…")
                        }
                    }
                }
            }
        }
    }

    if (state.showMoveConfirmation) {
        AlertDialog(
            onDismissRequest = onDismissMove,
            title = { Text("确认移动 ${state.selectedPaths.size} 个文件？") },
            text = {
                Text(
                    "应用会先把每个文件保存到目标目录并回读校验；只有校验成功且源文件未发生变化时，" +
                        "才删除 Android/data 中对应的单个原文件。删除无法撤销。"
                )
            },
            confirmButton = {
                Button(
                    onClick = onConfirmMove,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("确认移动并删除原文件") }
            },
            dismissButton = { TextButton(onClick = onDismissMove) { Text("取消") } }
        )
    }
}

@Composable
private fun ConnectionSetup(
    state: PrivateFilesUiState,
    onConnectExisting: () -> Unit,
    onFindPairingService: () -> Unit,
    onPairingPortChange: (String) -> Unit,
    onPairingCodeChange: (String) -> Unit,
    onConnectionPortChange: (String) -> Unit,
    onPairAndConnect: () -> Unit,
    onCancel: () -> Unit
) {
    val searching = state.adbPhase == LocalAdbPhase.FINDING_PAIRING
    val connecting = state.adbPhase in setOf(LocalAdbPhase.PAIRING, LocalAdbPhase.CONNECTING)
    val busy = searching || connecting
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = AppPrimaryColor.copy(alpha = 0.08f)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("配对身份和目录都会持久保存", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "通常只需保持无线调试开启，应用会自动发现动态连接端口并打开上次目录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppleGray1
                    )
                }
            }
        }
        item {
            Button(
                onClick = onConnectExisting,
                enabled = !connecting,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = AppPrimaryColor)
            ) { Text("连接已配对设备") }
        }
        item {
            HorizontalDivider(color = AppleGray5)
            Text("仅首次或系统撤销信任后重新配对", style = MaterialTheme.typography.titleMedium)
            Text(
                "打开系统“使用配对码配对设备”，保持弹窗不关闭。可自动搜索，也可手填当前配对端口和 6 位码。",
                style = MaterialTheme.typography.bodySmall,
                color = AppleGray1
            )
        }
        item {
            OutlinedButton(
                onClick = onFindPairingService,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("搜索配对端口（可选）") }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = state.pairingPort,
                    onValueChange = onPairingPortChange,
                    label = { Text("配对端口") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    enabled = !connecting
                )
                OutlinedTextField(
                    value = state.pairingCode,
                    onValueChange = onPairingCodeChange,
                    label = { Text("6 位配对码") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    enabled = !connecting
                )
            }
        }
        item {
            OutlinedTextField(
                value = state.connectionPort,
                onValueChange = onConnectionPortChange,
                label = { Text("连接端口（可选兜底）") },
                supportingText = { Text("通常留空自动发现；端口可能随无线调试服务变化") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                enabled = !connecting
            )
        }
        item {
            Button(
                onClick = onPairAndConnect,
                enabled = !connecting && state.pairingPort.isNotBlank() && state.pairingCode.length == 6,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = AppPrimaryColor)
            ) { Text("配对并连接") }
        }
        item {
            StatusBlock(state.statusMessage, state.lastMessage)
            if (busy) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("取消") }
            }
        }
    }
}

@Composable
private fun FileBrowser(
    state: PrivateFilesUiState,
    onOpenDirectory: (String) -> Unit,
    onRefresh: () -> Unit,
    onRecursiveScan: () -> Unit,
    onCategoryFilter: (PrivateFileCategory?) -> Unit,
    onToggleFile: (String) -> Unit,
    loadThumbnail: suspend (PrivateRemoteEntry) -> Bitmap?
) {
    val visibleFiles = state.files.filter {
        state.categoryFilter == null || it.category == state.categoryFilter
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Surface(color = AppPrimaryColor.copy(alpha = 0.06f), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(
                    state.currentPath.removePrefix("/storage/emulated/0/"),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onRefresh, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (state.isRecursiveResults) "返回目录" else "刷新")
                    }
                    OutlinedButton(onClick = onRecursiveScan, modifier = Modifier.weight(1f)) {
                        Text("递归扫描子目录")
                    }
                }
                Spacer(Modifier.height(6.dp))
                StatusBlock(state.statusMessage, state.lastMessage)
            }
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                FilterChip(
                    selected = state.categoryFilter == null,
                    onClick = { onCategoryFilter(null) },
                    label = { Text("全部 ${state.files.size}") }
                )
            }
            items(PrivateFileCategory.entries) { category ->
                val count = state.files.count { it.category == category }
                FilterChip(
                    selected = state.categoryFilter == category,
                    onClick = { onCategoryFilter(category) },
                    label = { Text("${category.displayName} $count") }
                )
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (!state.isRecursiveResults && state.categoryFilter == null) {
                items(state.directories, key = { it.path }) { directory ->
                    DirectoryRow(directory, onOpenDirectory)
                }
            }
            items(visibleFiles, key = { it.path }) { entry ->
                PrivateFileRow(
                    entry = entry,
                    selected = entry.path in state.selectedPaths,
                    enabled = !state.isExporting,
                    newest = entry.path == visibleFiles.firstOrNull()?.path,
                    onClick = { onToggleFile(entry.path) },
                    loadThumbnail = loadThumbnail
                )
            }
            if (visibleFiles.isEmpty() && (state.directories.isEmpty() || state.categoryFilter != null)) {
                item {
                    Text(
                        "当前范围没有匹配文件。",
                        color = AppleGray1,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun DirectoryRow(directory: PrivateRemoteEntry, onOpenDirectory: (String) -> Unit) {
    Surface(
        onClick = { onOpenDirectory(directory.path) },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    ) {
        Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Folder, null, tint = AppPrimaryColor)
            Spacer(Modifier.width(12.dp))
            Text(directory.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun PrivateFileRow(
    entry: PrivateRemoteEntry,
    selected: Boolean,
    enabled: Boolean,
    newest: Boolean,
    onClick: () -> Unit,
    loadThumbnail: suspend (PrivateRemoteEntry) -> Bitmap?
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = if (selected) AppPrimaryColor.copy(alpha = 0.09f) else MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(checked = selected, onCheckedChange = { onClick() }, enabled = enabled)
            FileThumbnail(entry = entry, loadThumbnail = loadThumbnail)
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        entry.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (newest) {
                        Spacer(Modifier.width(6.dp))
                        Text("最新", style = MaterialTheme.typography.labelSmall, color = AppPrimaryColor)
                    }
                }
                Text(
                    "${entry.category.displayName} · ${formatBytes(entry.size)} · ${formatTime(entry.modifiedAtSeconds)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppleGray1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun FileThumbnail(
    entry: PrivateRemoteEntry,
    loadThumbnail: suspend (PrivateRemoteEntry) -> Bitmap?
) {
    val thumbnail by produceState<Bitmap?>(
        initialValue = null,
        key1 = entry.path,
        key2 = entry.modifiedAtSeconds,
        key3 = entry.size
    ) {
        value = loadThumbnail(entry)
    }
    Box(
        modifier = Modifier.size(58.dp).clip(RoundedCornerShape(9.dp)),
        contentAlignment = Alignment.Center
    ) {
        Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxSize()) {
            if (thumbnail != null) {
                Image(
                    bitmap = requireNotNull(thumbnail).asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            } else {
                Box(contentAlignment = Alignment.Center) {
                    Icon(categoryIcon(entry.category), null, tint = AppPrimaryColor)
                }
            }
        }
        if (thumbnail != null && entry.category == PrivateFileCategory.VIDEO) {
            Icon(
                Icons.Default.PlayCircle,
                null,
                tint = androidx.compose.ui.graphics.Color.White,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@Composable
private fun TransferBar(
    state: PrivateFilesUiState,
    onChooseDestination: () -> Unit,
    onSave: () -> Unit,
    onMove: () -> Unit,
    onCancel: () -> Unit
) {
    Surface(tonalElevation = 4.dp, shadowElevation = 6.dp) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onChooseDestination,
                enabled = !state.isExporting,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Outlined.FolderOpen, null)
                Spacer(Modifier.width(8.dp))
                Text(
                    state.destinationLabel?.let { "保存到：$it" } ?: "选择并记住目标目录",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (state.isExporting) {
                val progress = if (state.exportTotal > 0) {
                    state.exportCompleted.toFloat() / state.exportTotal
                } else 0f
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Text(
                    if (state.isDeletingSources) {
                        "正在确认并删除源文件：${state.exportCurrentName.orEmpty()}"
                    } else {
                        "${state.exportCompleted}/${state.exportTotal}  ${state.exportCurrentName.orEmpty()}  " +
                            formatBytes(state.exportCurrentBytes)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!state.isDeletingSources) {
                    TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("取消") }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onSave,
                        enabled = state.selectedPaths.isNotEmpty() && state.destinationTreeUri != null,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = AppPrimaryColor)
                    ) { Text("保存副本 ${state.selectedPaths.size}") }
                    OutlinedButton(
                        onClick = onMove,
                        enabled = state.selectedPaths.isNotEmpty() && state.destinationTreeUri != null,
                        modifier = Modifier.weight(1f)
                    ) { Text("移动 ${state.selectedPaths.size}") }
                }
            }
        }
    }
}

@Composable
private fun BusyContent(title: String, detail: String, onCancel: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = AppPrimaryColor)
            Spacer(Modifier.height(16.dp))
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = AppleGray1)
            Spacer(Modifier.height(12.dp))
            TextButton(onClick = onCancel) { Text("取消扫描") }
        }
    }
}

@Composable
private fun StatusBlock(status: String, message: String?, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(status, style = MaterialTheme.typography.bodySmall)
        message?.let {
            Spacer(Modifier.height(3.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = AppleGray1)
        }
    }
}

private fun categoryIcon(category: PrivateFileCategory) = when (category) {
    PrivateFileCategory.AUDIO -> Icons.Outlined.MusicNote
    PrivateFileCategory.IMAGE -> Icons.Outlined.Image
    PrivateFileCategory.VIDEO -> Icons.Outlined.VideoFile
    PrivateFileCategory.DOCUMENT -> Icons.Outlined.Description
    PrivateFileCategory.ARCHIVE,
    PrivateFileCategory.OTHER -> Icons.AutoMirrored.Outlined.InsertDriveFile
}

private fun formatTime(epochSeconds: Long): String = runCatching {
    DATE_FORMATTER.format(Instant.ofEpochSecond(epochSeconds).atZone(ZoneId.systemDefault()))
}.getOrDefault("未知时间")

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024L * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
}

private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")
