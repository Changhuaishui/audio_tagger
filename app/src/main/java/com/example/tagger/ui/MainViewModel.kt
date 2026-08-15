package com.example.tagger.ui

import android.app.Application
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.tagger.core.FileNameOptimizer
import com.example.tagger.core.FileNameProcessor
import com.example.tagger.core.SensitiveCheckResult
import com.example.tagger.core.SensitiveWordChecker
import com.example.tagger.core.SlideshowManager
import com.example.tagger.core.TagEditor
import com.example.tagger.core.WriteResult
import com.example.tagger.core.radar.ShizukuRadarScanner
import com.example.tagger.core.smart.SmartReplacer
import com.example.tagger.data.UserPreferencesRepository
import com.example.tagger.model.AudioMetadata
import com.example.tagger.model.ObfuscationMode
import com.example.tagger.model.ReplacementRule
import com.example.tagger.model.ScannedAudioItem
import com.example.tagger.shizuku.ShizukuAccessState
import com.example.tagger.shizuku.ShizukuFileClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MainUiState(
    val audioList: List<AudioMetadata> = emptyList(),
    val isLoading: Boolean = false,
    val selectedItem: AudioMetadata? = null,
    val message: String? = null,
    // 敏感词检测相关
    val sensitiveWords: Set<String> = emptySet(),
    val showSensitiveCheck: Boolean = false,
    val sensitiveCheckText: String = "",
    val sensitiveCheckResult: SensitiveCheckResult? = null,
    val isSensitiveChecking: Boolean = false,
    // 多选模式
    val isSelectionMode: Boolean = false,
    val selectedUris: Set<Uri> = emptySet(),
    // 雷达扫描状态
    val showRadarDialog: Boolean = false,
    val isScanning: Boolean = false,
    val scanProgress: Float = 0f,
    val scannedItems: List<ScannedAudioItem> = emptyList(),
    val selectedScannedUris: Set<Uri> = emptySet(),
    val scanPaths: List<String> = emptyList(),  // 用户选择的扫描路径
    val availablePaths: List<ScanPathOption> = emptyList(),  // 可选的路径列表
    val shizukuAccessState: ShizukuAccessState = ShizukuAccessState.Checking,
    // 处理方案相关
    val showProcessSchemeDialog: Boolean = false,
    val showReplacementRulesSheet: Boolean = false,
    val showObfuscationModeSheet: Boolean = false,
    val replacementRules: List<ReplacementRule> = emptyList(),
    val selectedObfuscationMode: ObfuscationMode? = null,
    val useReplacement: Boolean = false,
    val useObfuscation: Boolean = false,
    val saveMapping: Boolean = true,
    // 批量重命名时同步修改 tag 中的歌曲名（title）
    val syncTitleWhenRename: Boolean = false,
    // 批量封面选择弹窗
    val showBatchCoverSheet: Boolean = false
)

/** SAF 扫描时按扩展名识别音频（Telegram 缓存文件 MIME 常缺失） */
private val SAF_AUDIO_EXTENSIONS = setOf(
    "mp3", "flac", "m4a", "mp4a", "aac", "ogg", "oga", "opus", "wav", "wma", "mka", "ape", "aiff"
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "MainViewModel"
        private const val SHIZUKU_TELEGRAM_LOCATION = "shizuku://telegram-private-audio"
    }

    private val tagEditor = TagEditor(application)
    private val sensitiveChecker = SensitiveWordChecker(application)
    private val smartReplacer = SmartReplacer(application)
    private val fileNameOptimizer = FileNameOptimizer(sensitiveChecker, smartReplacer)
    private val preferencesRepository = UserPreferencesRepository(application)
    private val fileNameProcessor = FileNameProcessor(preferencesRepository)
    private val slideshowManager = SlideshowManager(application)
    private val shizukuRadarScanner = ShizukuRadarScanner(application)

    private val _uiState = MutableStateFlow(MainUiState())

    // 使用 SharedFlow 替代 LocalBroadcastManager 发送事件
    private val _audioSavedEvent = MutableSharedFlow<AudioSavedEvent>()
    /** 音频保存事件流，外部可订阅 */
    val audioSavedEvent: SharedFlow<AudioSavedEvent> = _audioSavedEvent.asSharedFlow()
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    /** 请求 MediaStore 写权限的事件 */
    private val _writePermissionRequest = MutableSharedFlow<WritePermissionRequest>()
    val writePermissionRequest: SharedFlow<WritePermissionRequest> = _writePermissionRequest.asSharedFlow()

    /** 待执行的写入操作（等待 MediaStore 写权限授予后重试） */
    private var pendingWriteAction: PendingWriteAction? = null
    private var pendingSaveItem: AudioMetadata? = null
    private var pendingRequestedUris: List<Uri> = emptyList()
    private var pendingBatchCoverUris: List<Uri> = emptyList()
    private var pendingBatchCoverMode: com.example.tagger.model.CoverAssignmentMode = com.example.tagger.model.CoverAssignmentMode.SAME

    /** 已通过 MediaStore.createWriteRequest() 获得写权限的 URI（内存缓存） */
    private val grantedMediaStoreUris = mutableSetOf<Uri>()
    private var radarScanJob: Job? = null

    init {
        ShizukuFileClient.initialize(application)
        viewModelScope.launch {
            ShizukuFileClient.state.collect { state ->
                applyShizukuAccessState(state)
            }
        }
    }

    /**
     * 重命名文件，并在 uri 发生变化时同步迁移该歌曲绑定的幻灯片。
     *
     * MediaStore 重命名路径成功后 uri 不变（幻灯片天然跟着走）；
     * File.renameTo 与 DocumentsContract 两条路径会换 uri，必须迁移，
     * 否则用户优化完违禁词文件名，幻灯片就"丢"了。
     *
     * 所有重命名调用都应走这里，而不是直接调 tagEditor.renameFile。
     */
    private suspend fun renameFileAndMigrateSlideshow(uri: Uri, newName: String): RenameResult {
        val result = withContext(Dispatchers.IO) { tagEditor.renameFile(uri, newName) }
        if (result is RenameResult.Success && result.newUri != uri) {
            val oldKey = slideshowManager.songKey(uri)
            val newKey = slideshowManager.songKey(result.newUri)
            if (slideshowManager.migrateKey(oldKey, newKey)) {
                preferencesRepository.migrateSlideshowKey(oldKey, newKey, result.newUri.toString())
            }
        }
        return result
    }

    /**
     * 加载选中的音频文件（自动去重，根据 filePath 检查）
     */
    fun loadAudioFiles(uris: List<Uri>) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            // 获取已导入文件的路径集合（用于去重）
            val existingPaths = _uiState.value.audioList.map { it.filePath }.toSet()

            val items = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    tagEditor.readFromUri(uri)
                }
            }

            // 过滤掉已存在的文件（根据 filePath 去重）
            val newItems = items.filter { it.filePath !in existingPaths }
            val skippedCount = items.size - newItems.size

            val message = when {
                skippedCount > 0 && newItems.isNotEmpty() ->
                    "已加载 ${newItems.size} 个文件，跳过 $skippedCount 个重复"
                skippedCount > 0 && newItems.isEmpty() ->
                    "所有文件已导入过，跳过 $skippedCount 个"
                else ->
                    "已加载 ${newItems.size} 个文件"
            }

            _uiState.value = _uiState.value.copy(
                audioList = _uiState.value.audioList + newItems,
                isLoading = false,
                message = message
            )
        }
    }

    /**
     * 加载从视频提取的音频文件，并自动填充视频的标题和封面
     *
     * @param audioUri 提取的音频文件 URI
     * @param videoTitle 视频标题（用于填充音频的 title 字段）
     * @param thumbnail 视频缩略图（用于填充音频的封面）
     * @param thumbnailBytes 缩略图原始字节（用于保存）
     */
    fun loadAudioFileWithVideoMetadata(
        audioUri: Uri,
        videoTitle: String,
        thumbnail: Bitmap?,
        thumbnailBytes: ByteArray?
    ) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            val item = withContext(Dispatchers.IO) {
                tagEditor.readFromUri(audioUri)
            }

            if (item != null) {
                // 用视频信息填充音频标签
                val updatedItem = item.copy(
                    // 如果音频本身没有标题，使用视频标题
                    title = if (item.title.isEmpty()) videoTitle else item.title,
                    // 如果音频本身没有封面，使用视频缩略图
                    coverArt = if (item.coverArt == null) thumbnail else item.coverArt,
                    coverArtBytes = if (item.coverArtBytes == null) thumbnailBytes else item.coverArtBytes,
                    coverArtMimeType = if (item.coverArtBytes == null && thumbnailBytes != null) "image/jpeg" else item.coverArtMimeType,
                    cover = if (item.cover == null && thumbnailBytes != null) {
                        com.example.tagger.model.CoverArt(thumbnailBytes, "image/jpeg")
                    } else item.cover
                )

                _uiState.value = _uiState.value.copy(
                    audioList = _uiState.value.audioList + updatedItem,
                    isLoading = false,
                    message = "已导入并填充视频信息: $videoTitle"
                )
            } else {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    message = "无法读取提取的音频文件"
                )
            }
        }
    }

    /**
     * 选择要编辑的项目
     */
    fun selectItem(item: AudioMetadata?) {
        _uiState.value = _uiState.value.copy(selectedItem = item)
    }

    /**
     * 更新正在编辑的项目的封面
     */
    fun updateSelectedItemCover(imageUri: Uri) {
        viewModelScope.launch {
            val coverData = withContext(Dispatchers.IO) {
                tagEditor.loadCoverFromUri(imageUri)
            }

            coverData?.let { (bitmap, bytes, mimeType) ->
                val currentItem = _uiState.value.selectedItem ?: return@let
                val updatedItem = currentItem.copy(
                    coverArt = bitmap,
                    coverArtBytes = bytes,
                    coverArtMimeType = mimeType,
                    cover = com.example.tagger.model.CoverArt(bytes, mimeType)
                )
                _uiState.value = _uiState.value.copy(selectedItem = updatedItem)
            }
        }
    }

    /**
     * 保存编辑后的元数据（包括文件名变更）
     */
    fun saveItem(item: AudioMetadata) {
        if (requestWritePermissionIfNeeded(
                uris = listOf(item.uri),
                action = PendingWriteAction.SAVE_ITEM,
                item = item,
                requestAllLoadedMediaStoreUris = true
            )
        ) {
            return
        }
        saveItemAfterPermission(item)
    }

    private fun saveItemAfterPermission(item: AudioMetadata) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            // 找到原始项目，检查文件名是否变更
            val originalItem = _uiState.value.audioList.find { it.uri == item.uri }
            val fileNameChanged = originalItem != null && originalItem.displayName != item.displayName

            var currentUri = item.uri
            var currentItem = item

            // 如果文件名变更，先重命名
            if (fileNameChanged) {
                val renameResult = renameFileAndMigrateSlideshow(item.uri, item.displayName)
                when (renameResult) {
                    is RenameResult.Success -> {
                        currentUri = renameResult.newUri
                        currentItem = item.copy(uri = currentUri)
                    }
                    is RenameResult.Error -> {
                        _uiState.value = _uiState.value.copy(
                            isLoading = false,
                            message = "重命名失败: ${renameResult.message}"
                        )
                        return@launch
                    }
                    is RenameResult.NeedPermission -> {
                        _uiState.value = _uiState.value.copy(
                            isLoading = false,
                            message = "需要写权限才能重命名文件"
                        )
                        return@launch
                    }
                }
            }

            // 写入标签
            val result = withContext(Dispatchers.IO) {
                tagEditor.writeToUri(currentUri, currentItem)
            }

            when (result) {
                is WriteResult.Success -> {
                    // 更新列表中的项目
                    val updatedList = _uiState.value.audioList.map {
                        if (it.uri == item.uri) currentItem else it
                    }
                    val message = if (fileNameChanged) {
                        "保存成功（文件已重命名）"
                    } else {
                        "保存成功"
                    }
                    _uiState.value = _uiState.value.copy(
                        audioList = updatedList,
                        selectedItem = null,
                        isLoading = false,
                        message = message
                    )
                    // 发送事件通知文件已保存
                    emitAudioSaved(currentItem)
                }
                is WriteResult.PartialSuccess -> {
                    // 标签已保存，但封面失败
                    val updatedList = _uiState.value.audioList.map {
                        if (it.uri == item.uri) currentItem else it
                    }
                    _uiState.value = _uiState.value.copy(
                        audioList = updatedList,
                        selectedItem = null,
                        isLoading = false,
                        message = "标签已保存，但封面未能写入：${result.message}"
                    )
                    emitAudioSaved(currentItem)
                }
                is WriteResult.Error -> {
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        message = result.message
                    )
                }
            }
        }
    }

    /**
     * 发送单个文件保存成功的事件
     */
    private fun emitAudioSaved(item: AudioMetadata) {
        viewModelScope.launch {
            _audioSavedEvent.emit(AudioSavedEvent.Single(item.filePath, item.uri))
        }
    }

    /**
     * 发送批量保存成功的事件
     */
    private fun emitAudioSavedBatch(items: List<AudioMetadata>) {
        viewModelScope.launch {
            _audioSavedEvent.emit(AudioSavedEvent.Batch(items.map { it.filePath }))
        }
    }

    /**
     * 从文件名批量填充标签
     */
    fun batchFillFromFileName() {
        viewModelScope.launch {
            val updated = tagEditor.batchFillFromFileName(_uiState.value.audioList)
            _uiState.value = _uiState.value.copy(
                audioList = updated,
                message = "已从文件名解析标签"
            )
        }
    }

    /**
     * 批量保存所有修改
     */
    fun batchSaveAll() {
        val items = _uiState.value.audioList
        if (requestWritePermissionIfNeeded(items.map { it.uri }, PendingWriteAction.BATCH_SAVE_ALL)) {
            return
        }
        batchSaveAllAfterPermission()
    }

    private fun batchSaveAllAfterPermission() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            val successItems = mutableListOf<AudioMetadata>()
            val partialItems = mutableListOf<Pair<AudioMetadata, String>>()  // 封面失败的项
            var failCount = 0
            withContext(Dispatchers.IO) {
                _uiState.value.audioList.forEach { item ->
                    when (val result = tagEditor.writeToUri(item.uri, item)) {
                        is WriteResult.Success -> successItems.add(item)
                        is WriteResult.PartialSuccess -> {
                            successItems.add(item)
                            partialItems.add(item to result.message)
                        }
                        is WriteResult.Error -> failCount++
                    }
                }
            }

            val message = buildString {
                if (successItems.isNotEmpty()) {
                    append("已保存 ${successItems.size} 个文件")
                }
                if (partialItems.isNotEmpty()) {
                    append("，其中 ${partialItems.size} 个封面未能写入")
                }
                if (failCount > 0) {
                    if (isNotEmpty()) append("；")
                    append("$failCount 个失败")
                }
            }

            _uiState.value = _uiState.value.copy(
                isLoading = false,
                message = message
            )

            // 发送事件通知批量保存完成
            if (successItems.isNotEmpty()) {
                emitAudioSavedBatch(successItems)
            }
        }
    }

    /**
     * 移除项目
     */
    fun removeItem(item: AudioMetadata) {
        val updatedList = _uiState.value.audioList.filter { it.uri != item.uri }
        _uiState.value = _uiState.value.copy(audioList = updatedList)
    }

    /**
     * 清空列表
     */
    fun clearAll() {
        _uiState.value = _uiState.value.copy(
            audioList = emptyList(),
            isSelectionMode = false,
            selectedUris = emptySet()
        )
    }

    /**
     * 清除消息
     */
    fun clearMessage() {
        _uiState.value = _uiState.value.copy(message = null)
    }

    // ==================== 多选模式 ====================

    /**
     * 切换选择模式
     */
    fun toggleSelectionMode() {
        val currentMode = _uiState.value.isSelectionMode
        _uiState.value = _uiState.value.copy(
            isSelectionMode = !currentMode,
            selectedUris = emptySet()  // 退出选择模式时清空选中
        )
    }

    /**
     * 切换"同步修改歌曲名"开关
     */
    fun toggleSyncTitleWhenRename() {
        _uiState.value = _uiState.value.copy(
            syncTitleWhenRename = !_uiState.value.syncTitleWhenRename
        )
    }

    /**
     * 显示/隐藏批量封面弹窗
     */
    fun showBatchCoverSheet(show: Boolean) {
        _uiState.value = _uiState.value.copy(showBatchCoverSheet = show)
    }

    /**
     * 切换单个项目的选中状态
     */
    fun toggleItemSelection(item: AudioMetadata) {
        val currentSelected = _uiState.value.selectedUris
        val newSelected = if (currentSelected.contains(item.uri)) {
            currentSelected - item.uri
        } else {
            currentSelected + item.uri
        }
        _uiState.value = _uiState.value.copy(selectedUris = newSelected)
    }

    /**
     * 全选/取消全选
     */
    fun toggleSelectAll() {
        val allUris = _uiState.value.audioList.map { it.uri }.toSet()
        val currentSelected = _uiState.value.selectedUris
        val newSelected = if (currentSelected.size == allUris.size) {
            emptySet()  // 已全选，则取消全选
        } else {
            allUris  // 否则全选
        }
        _uiState.value = _uiState.value.copy(selectedUris = newSelected)
    }

    /**
     * 移除选中的项目（从列表中移除，不删除源文件）
     */
    fun removeSelectedItems() {
        val selectedUris = _uiState.value.selectedUris
        if (selectedUris.isEmpty()) return

        val updatedList = _uiState.value.audioList.filter { it.uri !in selectedUris }
        val removedCount = _uiState.value.audioList.size - updatedList.size

        _uiState.value = _uiState.value.copy(
            audioList = updatedList,
            selectedUris = emptySet(),
            isSelectionMode = false,
            message = "已移除 $removedCount 个文件"
        )
    }

    /**
     * 批量删除选中文件名中的违禁词（纯删除，不做对调/分隔符）
     *
     * 注意：默认只修改文件名。若开启 [syncTitleWhenRename]，会同步将处理后的名称写入 title 标签。
     */
    fun removeSensitiveWordsFromFileNames() {
        val selectedUris = _uiState.value.selectedUris
        if (selectedUris.isEmpty()) {
            _uiState.value = _uiState.value.copy(message = "请先选择文件")
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            val selectedItems = _uiState.value.audioList.filter { it.uri in selectedUris }
            var removedCount = 0
            var skippedCount = 0
            var tagSyncCount = 0
            val failedItems = mutableListOf<Pair<String, String>>()
            val updatedList = _uiState.value.audioList.toMutableList()
            val syncTitle = _uiState.value.syncTitleWhenRename

            for (item in selectedItems) {
                try {
                    val result = fileNameOptimizer.removeSensitiveWords(item.displayName)

                    if (!result.isChanged) {
                        skippedCount++
                        continue
                    }

                    val renameResult = renameFileAndMigrateSlideshow(item.uri, result.optimizedName)

                    when (renameResult) {
                        is RenameResult.Success -> {
                            val index = updatedList.indexOfFirst { it.uri == item.uri }
                            if (index >= 0) {
                                val oldItem = updatedList[index]
                                val newTitle = result.optimizedName.substringBeforeLast('.', result.optimizedName)
                                var updatedItem = oldItem.copy(
                                    uri = renameResult.newUri,
                                    displayName = result.optimizedName,
                                    filePath = oldItem.filePath
                                )
                                if (syncTitle && newTitle != oldItem.title) {
                                    updatedItem = updatedItem.copy(title = newTitle)
                                    val writeResult = withContext(Dispatchers.IO) {
                                        tagEditor.writeToUri(renameResult.newUri, updatedItem)
                                    }
                                    if (writeResult is WriteResult.Success || writeResult is WriteResult.PartialSuccess) {
                                        tagSyncCount++
                                    }
                                }
                                updatedList[index] = updatedItem
                            }
                            removedCount++
                        }
                        is RenameResult.Error -> {
                            failedItems.add(item.displayName to renameResult.message)
                        }
                        is RenameResult.NeedPermission -> {
                            failedItems.add(item.displayName to "需要写权限")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failedItems.add(item.displayName to (e.message ?: "未知错误"))
                }
            }

            val message = buildString {
                if (removedCount > 0) {
                    append("已删除 $removedCount 个文件名中的违禁词")
                }
                if (tagSyncCount > 0) {
                    if (isNotEmpty()) append("，")
                    append("同步更新 $tagSyncCount 个歌曲名")
                }
                if (skippedCount > 0) {
                    if (isNotEmpty()) append("，")
                    append("$skippedCount 个无需处理")
                }
                if (failedItems.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("✗ ${failedItems.size} 个失败:")
                    failedItems.take(3).forEach { (name, reason) ->
                        append("\n  · $name: $reason")
                    }
                    if (failedItems.size > 3) {
                        append("\n  ...还有 ${failedItems.size - 3} 个")
                    }
                }
                if (removedCount == 0 && skippedCount == 0 && failedItems.isEmpty()) {
                    append("选中文件名未发现违禁词")
                }
            }

            _uiState.value = _uiState.value.copy(
                audioList = updatedList,
                selectedUris = emptySet(),
                isSelectionMode = false,
                isLoading = false,
                message = message
            )
        }
    }

    /**
     * 优化选中文件的文件名（处理违禁词）
     *
     * 优化策略:
     * 1. 字符对调: "敏感" → "感敏"
     * 2. 插入分隔符: "敏感" → "敏_感"
     * 3. 删除违禁词
     *
     * 注意：默认只修改文件名。若开启 [syncTitleWhenRename]，会同步将处理后的名称写入 title 标签。
     */
    fun optimizeSelectedFileNames() {
        val selectedUris = _uiState.value.selectedUris
        if (selectedUris.isEmpty()) {
            _uiState.value = _uiState.value.copy(message = "请先选择要优化的文件")
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            val selectedItems = _uiState.value.audioList.filter { it.uri in selectedUris }
            var optimizedCount = 0
            var skippedCount = 0
            var tagSyncCount = 0
            val failedItems = mutableListOf<Pair<String, String>>()
            val updatedList = _uiState.value.audioList.toMutableList()
            val syncTitle = _uiState.value.syncTitleWhenRename

            for (item in selectedItems) {
                try {
                    val nameWithoutExt = item.displayName.substringBeforeLast('.', item.displayName)
                    val extension = item.displayName.substringAfterLast('.', "")

                    val result = fileNameOptimizer.optimize(nameWithoutExt)

                    if (!result.isChanged) {
                        skippedCount++
                        continue
                    }

                    val newDisplayName = if (extension.isNotEmpty()) {
                        "${result.optimizedName}.$extension"
                    } else {
                        result.optimizedName
                    }

                    val renameResult = renameFileAndMigrateSlideshow(item.uri, newDisplayName)

                    when (renameResult) {
                        is RenameResult.Success -> {
                            val index = updatedList.indexOfFirst { it.uri == item.uri }
                            if (index >= 0) {
                                val oldItem = updatedList[index]
                                val newTitle = newDisplayName.substringBeforeLast('.', newDisplayName)
                                var updatedItem: AudioMetadata
                                if (syncTitle) {
                                    updatedItem = oldItem.copy(
                                        uri = renameResult.newUri,
                                        displayName = newDisplayName,
                                        filePath = oldItem.filePath
                                    )
                                    if (newTitle != oldItem.title) {
                                        updatedItem = updatedItem.copy(title = newTitle)
                                        val writeResult = withContext(Dispatchers.IO) {
                                            tagEditor.writeToUri(renameResult.newUri, updatedItem)
                                        }
                                        if (writeResult is WriteResult.Success || writeResult is WriteResult.PartialSuccess) {
                                            tagSyncCount++
                                        }
                                    }
                                } else {
                                    // 未开启同步时，重新读取文件以保持 tag 最新
                                    updatedItem = withContext(Dispatchers.IO) {
                                        tagEditor.readFromUri(renameResult.newUri)
                                    } ?: oldItem.copy(
                                        uri = renameResult.newUri,
                                        displayName = newDisplayName,
                                        filePath = oldItem.filePath
                                    )
                                }
                                updatedList[index] = updatedItem
                            }
                            optimizedCount++
                        }
                        is RenameResult.Error -> {
                            failedItems.add(item.displayName to renameResult.message)
                        }
                        is RenameResult.NeedPermission -> {
                            failedItems.add(item.displayName to "需要写权限")
                        }
                    }
                } catch (e: Exception) {
                    failedItems.add(item.displayName to (e.message ?: "未知错误"))
                }
            }

            val message = buildString {
                if (optimizedCount > 0) {
                    append("✓ 已优化 $optimizedCount 个文件名")
                }
                if (tagSyncCount > 0) {
                    if (isNotEmpty()) append("，")
                    append("同步更新 $tagSyncCount 个歌曲名")
                }
                if (skippedCount > 0) {
                    if (isNotEmpty()) append("，")
                    append("$skippedCount 个无需优化")
                }
                if (failedItems.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("✗ ${failedItems.size} 个失败:")
                    failedItems.take(3).forEach { (name, reason) ->
                        append("\n  · $name: $reason")
                    }
                    if (failedItems.size > 3) {
                        append("\n  ...还有 ${failedItems.size - 3} 个")
                    }
                }
                if (optimizedCount == 0 && skippedCount == 0 && failedItems.isEmpty()) {
                    append("选中的文件无需优化")
                }
            }

            _uiState.value = _uiState.value.copy(
                audioList = updatedList,
                selectedUris = emptySet(),
                isSelectionMode = false,
                isLoading = false,
                message = message
            )
        }
    }

    /**
     * 智能替换选中文件名中的违禁词（意会/拼音/相近字/语序）
     *
     * 注意：默认只修改文件名。若开启 [syncTitleWhenRename]，会同步将处理后的名称写入 title 标签。
     */
    fun smartReplaceSelectedFileNames() {
        val selectedUris = _uiState.value.selectedUris
        if (selectedUris.isEmpty()) {
            _uiState.value = _uiState.value.copy(message = "请先选择文件")
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            val selectedItems = _uiState.value.audioList.filter { it.uri in selectedUris }
            var replacedCount = 0
            var skippedCount = 0
            var tagSyncCount = 0
            val failedItems = mutableListOf<Pair<String, String>>()
            val updatedList = _uiState.value.audioList.toMutableList()
            val syncTitle = _uiState.value.syncTitleWhenRename

            for (item in selectedItems) {
                try {
                    val result = fileNameOptimizer.smartReplace(item.displayName)

                    if (!result.isChanged) {
                        skippedCount++
                        continue
                    }

                    val renameResult = renameFileAndMigrateSlideshow(item.uri, result.optimizedName)

                    when (renameResult) {
                        is RenameResult.Success -> {
                            val index = updatedList.indexOfFirst { it.uri == item.uri }
                            if (index >= 0) {
                                val oldItem = updatedList[index]
                                val newTitle = result.optimizedName.substringBeforeLast('.', result.optimizedName)
                                var updatedItem = oldItem.copy(
                                    uri = renameResult.newUri,
                                    displayName = result.optimizedName,
                                    filePath = oldItem.filePath
                                )
                                if (syncTitle && newTitle != oldItem.title) {
                                    updatedItem = updatedItem.copy(title = newTitle)
                                    val writeResult = withContext(Dispatchers.IO) {
                                        tagEditor.writeToUri(renameResult.newUri, updatedItem)
                                    }
                                    if (writeResult is WriteResult.Success || writeResult is WriteResult.PartialSuccess) {
                                        tagSyncCount++
                                    }
                                }
                                updatedList[index] = updatedItem
                            }
                            replacedCount++
                        }
                        is RenameResult.Error -> {
                            failedItems.add(item.displayName to renameResult.message)
                        }
                        is RenameResult.NeedPermission -> {
                            failedItems.add(item.displayName to "需要写权限")
                        }
                    }
                } catch (e: Exception) {
                    failedItems.add(item.displayName to (e.message ?: "未知错误"))
                }
            }

            val message = buildString {
                if (replacedCount > 0) {
                    append("已智能替换 $replacedCount 个文件名中的违禁词")
                }
                if (tagSyncCount > 0) {
                    if (isNotEmpty()) append("，")
                    append("同步更新 $tagSyncCount 个歌曲名")
                }
                if (skippedCount > 0) {
                    if (isNotEmpty()) append("，")
                    append("$skippedCount 个无需处理")
                }
                if (failedItems.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("✗ ${failedItems.size} 个失败:")
                    failedItems.take(3).forEach { (name, reason) ->
                        append("\n  · $name: $reason")
                    }
                    if (failedItems.size > 3) {
                        append("\n  ...还有 ${failedItems.size - 3} 个")
                    }
                }
                if (replacedCount == 0 && skippedCount == 0 && failedItems.isEmpty()) {
                    append("选中文件名未发现违禁词")
                }
            }

            _uiState.value = _uiState.value.copy(
                audioList = updatedList,
                selectedUris = emptySet(),
                isSelectionMode = false,
                isLoading = false,
                message = message
            )
        }
    }

    /**
     * 批量为选中文件添加封面（入口，先检查 MediaStore 写权限）
     *
     * @param imageUris 选择的图片 URI 列表
     * @param mode 封面分配策略
     */
    fun batchApplyCover(imageUris: List<Uri>, mode: com.example.tagger.model.CoverAssignmentMode) {
        val selectedUris = _uiState.value.selectedUris
        if (selectedUris.isEmpty()) {
            _uiState.value = _uiState.value.copy(message = "请先选择音频文件")
            return
        }
        if (imageUris.isEmpty()) {
            _uiState.value = _uiState.value.copy(message = "请先选择图片")
            return
        }

        val selectedItems = _uiState.value.audioList.filter { it.uri in selectedUris }
        val mediaStoreUris = collectMediaStoreUris(selectedItems)

        if (mediaStoreUris.isNotEmpty()) {
            // 需要请求 MediaStore 写权限
            pendingWriteAction = PendingWriteAction.BATCH_APPLY_COVER
            pendingBatchCoverUris = imageUris
            pendingBatchCoverMode = mode
            pendingSaveItem = null
            pendingRequestedUris = mediaStoreUris
            viewModelScope.launch {
                _writePermissionRequest.emit(WritePermissionRequest(mediaStoreUris))
            }
            return
        }

        batchApplyCoverInternal(imageUris, mode)
    }

    /**
     * 批量为选中文件添加封面（内部实现，权限已确认）
     */
    private fun batchApplyCoverInternal(imageUris: List<Uri>, mode: com.example.tagger.model.CoverAssignmentMode) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, showBatchCoverSheet = false)

            val selectedUris = _uiState.value.selectedUris
            val selectedItems = _uiState.value.audioList.filter { it.uri in selectedUris }
            var successCount = 0
            var failCount = 0
            val updatedList = _uiState.value.audioList.toMutableList()
            val random = java.util.Random()

            // 预加载所有图片数据
            val coverDataList = withContext(Dispatchers.IO) {
                imageUris.mapNotNull { uri ->
                    tagEditor.loadCoverFromUri(uri)?.let { (bitmap, bytes, mimeType) ->
                        com.example.tagger.model.CoverArt(bytes, mimeType) to bitmap
                    }
                }
            }

            if (coverDataList.isEmpty()) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    message = "无法加载选择的图片"
                )
                return@launch
            }

            for ((index, item) in selectedItems.withIndex()) {
                try {
                    val coverPair = when (mode) {
                        com.example.tagger.model.CoverAssignmentMode.SAME -> coverDataList.first()
                        com.example.tagger.model.CoverAssignmentMode.SEQUENTIAL -> coverDataList[index % coverDataList.size]
                        com.example.tagger.model.CoverAssignmentMode.RANDOM -> coverDataList[random.nextInt(coverDataList.size)]
                    }
                    val (coverArt, bitmap) = coverPair

                    val updatedItem = item.copy(
                        cover = coverArt,
                        coverArt = bitmap,
                        coverArtBytes = coverArt.bytes,
                        coverArtMimeType = coverArt.mimeType
                    )

                    val writeResult = withContext(Dispatchers.IO) {
                        tagEditor.writeToUri(item.uri, updatedItem)
                    }

                    when (writeResult) {
                        is WriteResult.Success,
                        is WriteResult.PartialSuccess -> {
                            val listIndex = updatedList.indexOfFirst { it.uri == item.uri }
                            if (listIndex >= 0) {
                                updatedList[listIndex] = updatedItem
                            }
                            successCount++
                        }
                        is WriteResult.Error -> {
                            failCount++
                        }
                    }
                } catch (e: Exception) {
                    Log.e("MainViewModel", "批量添加封面失败: ${item.displayName}", e)
                    failCount++
                }
            }

            val message = buildString {
                append("已添加封面 $successCount 个")
                if (failCount > 0) {
                    append("，$failCount 个失败")
                }
            }

            _uiState.value = _uiState.value.copy(
                audioList = updatedList,
                selectedUris = emptySet(),
                isSelectionMode = false,
                isLoading = false,
                message = message
            )
        }
    }

    /**
     * 从文件路径加载音频（用于导入转换后的文件）
     */
    fun loadAudioFilesFromPaths(paths: List<String>) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            val items = withContext(Dispatchers.IO) {
                paths.mapNotNull { path ->
                    val file = java.io.File(path)
                    if (file.exists()) {
                        tagEditor.read(file, android.net.Uri.fromFile(file))
                    } else null
                }
            }

            _uiState.value = _uiState.value.copy(
                audioList = _uiState.value.audioList + items,
                isLoading = false,
                message = "已导入 ${items.size} 个文件"
            )
        }
    }

    // ==================== 敏感词检测功能 ====================

    /**
     * 初始化敏感词检测器
     */
    init {
        viewModelScope.launch {
            sensitiveChecker.initialize()
            // 初始化智能替换引擎
            smartReplacer.initialize(sensitiveChecker)
            // 初始化完成后更新词库到 UI 状态
            _uiState.value = _uiState.value.copy(
                sensitiveWords = sensitiveChecker.getWordSet()
            )
        }
    }

    /**
     * 检测单个文件名
     */
    fun checkSensitiveWord(item: AudioMetadata) {
        val textToCheck = buildString {
            append(item.displayName)
            if (item.title.isNotEmpty()) append(" ${item.title}")
            if (item.artist.isNotEmpty()) append(" ${item.artist}")
            if (item.album.isNotEmpty()) append(" ${item.album}")
        }
        checkSensitiveText(textToCheck)
    }

    /**
     * 检测指定文本
     */
    fun checkSensitiveText(text: String) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                showSensitiveCheck = true,
                sensitiveCheckText = text,
                sensitiveCheckResult = null,
                isSensitiveChecking = true
            )

            val result = sensitiveChecker.checkOffline(text)

            _uiState.value = _uiState.value.copy(
                sensitiveCheckResult = result,
                isSensitiveChecking = false
            )
        }
    }

    /**
     * 批量检测所有文件
     */
    fun batchCheckSensitive() {
        if (_uiState.value.audioList.isEmpty()) {
            _uiState.value = _uiState.value.copy(message = "没有文件可检测")
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            var issueCount = 0
            val allFoundWords = mutableListOf<String>()

            _uiState.value.audioList.forEach { item ->
                val textToCheck = "${item.displayName} ${item.title} ${item.artist}"
                val result = sensitiveChecker.checkOffline(textToCheck)
                if (!result.isClean) {
                    issueCount++
                    allFoundWords.addAll(result.foundWords.map { it.word })
                }
            }

            val message = if (issueCount == 0) {
                "全部文件通过检测，未发现敏感词"
            } else {
                "检测到 $issueCount 个文件包含敏感词: ${allFoundWords.distinct().take(5).joinToString()}"
            }

            _uiState.value = _uiState.value.copy(
                isLoading = false,
                message = message
            )
        }
    }

    /**
     * 关闭敏感词检测对话框
     */
    fun closeSensitiveCheck() {
        _uiState.value = _uiState.value.copy(
            showSensitiveCheck = false,
            sensitiveCheckText = "",
            sensitiveCheckResult = null
        )
    }

    // ==================== 修复扩展名功能 ====================

    /**
     * 修复文件扩展名（重命名文件）
     */
    fun fixFileExtension(item: AudioMetadata) {
        if (!item.isFormatMismatch) {
            _uiState.value = _uiState.value.copy(message = "文件扩展名正确，无需修复")
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            val result = renameFileAndMigrateSlideshow(item.uri, item.correctedDisplayName)

            when (result) {
                is RenameResult.Success -> {
                    // 重新读取文件信息并更新列表
                    val updatedItem = withContext(Dispatchers.IO) {
                        tagEditor.readFromUri(result.newUri)
                    }

                    if (updatedItem != null) {
                        val updatedList = _uiState.value.audioList.map {
                            if (it.uri == item.uri) updatedItem else it
                        }
                        _uiState.value = _uiState.value.copy(
                            audioList = updatedList,
                            selectedItem = updatedItem,  // 更新选中项
                            isLoading = false,
                            message = "已修复: ${item.displayName} → ${updatedItem.displayName}"
                        )
                    } else {
                        // 重命名成功但无法重新读取，从列表中移除
                        val updatedList = _uiState.value.audioList.filter { it.uri != item.uri }
                        _uiState.value = _uiState.value.copy(
                            audioList = updatedList,
                            selectedItem = null,
                            isLoading = false,
                            message = "已修复扩展名，但无法读取新文件"
                        )
                    }
                }
                is RenameResult.Error -> {
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        message = "修复失败: ${result.message}"
                    )
                }
                is RenameResult.NeedPermission -> {
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        message = "需要写权限才能修复扩展名"
                    )
                }
            }
        }
    }

    // ==================== 雷达扫描功能 ====================

    /**
     * 显示雷达扫描对话框，并检测可用的音频路径
     */
    fun showRadarScanDialog() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                showRadarDialog = true,
                scannedItems = emptyList(),
                selectedScannedUris = emptySet(),
                isScanning = true,  // 先显示加载状态
                scanProgress = 0f,
                scanPaths = emptyList(),
                availablePaths = emptyList()
            )

            // 在后台检测可用路径，并对已有 Shizuku 授权执行一次只读能力探针。
            val paths = withContext(Dispatchers.IO) {
                val shizukuState = ShizukuFileClient.refreshAndProbe(verifyWrite = false)
                detectAvailablePaths() +
                    detectSafTreeOptions() +
                    listOfNotNull(shizukuPathOption(shizukuState))
            }

            _uiState.value = _uiState.value.copy(
                isScanning = false,
                availablePaths = paths,
                // 默认选中所有路径
                scanPaths = paths.map { it.path }
            )
        }
    }

    /** 用户主动启用 Shizuku；探针会创建并立即删除一个临时文件验证写权限。 */
    fun requestShizukuAccess() {
        _uiState.value = _uiState.value.copy(
            message = "正在连接 Shizuku，并执行 Telegram 目录临时读写探针…"
        )
        ShizukuFileClient.requestAccessAndProbe()
    }

    private fun applyShizukuAccessState(state: ShizukuAccessState) {
        val current = _uiState.value
        val withoutShizuku = current.availablePaths.filterNot {
            it.sourceType == ScanSourceType.SHIZUKU
        }
        val option = shizukuPathOption(state)
        val updatedPaths = if (option != null) withoutShizuku + option else withoutShizuku
        val updatedSelection = when {
            option != null && current.showRadarDialog ->
                (current.scanPaths + SHIZUKU_TELEGRAM_LOCATION).distinct()
            else -> current.scanPaths - SHIZUKU_TELEGRAM_LOCATION
        }
        _uiState.value = current.copy(
            shizukuAccessState = state,
            availablePaths = updatedPaths,
            scanPaths = updatedSelection
        )
    }

    private fun shizukuPathOption(state: ShizukuAccessState): ScanPathOption? {
        if (state !is ShizukuAccessState.Ready) return null
        return ScanPathOption(
            path = SHIZUKU_TELEGRAM_LOCATION,
            displayName = "Telegram 私有目录（Shizuku）",
            audioCount = 0,
            isSelected = true,
            sourceType = ScanSourceType.SHIZUKU
        )
    }

    /**
     * 关闭雷达扫描对话框
     */
    fun dismissRadarDialog() {
        radarScanJob?.cancel()
        radarScanJob = null
        _uiState.value = _uiState.value.copy(
            showRadarDialog = false,
            scannedItems = emptyList(),
            selectedScannedUris = emptySet(),
            isScanning = false,
            scanProgress = 0f,
            scanPaths = emptyList(),
            availablePaths = emptyList()
        )
    }

    /**
     * 切换扫描路径的选中状态
     */
    fun toggleScanPath(path: String) {
        val currentPaths = _uiState.value.scanPaths
        val newPaths = if (currentPaths.contains(path)) {
            currentPaths - path
        } else {
            currentPaths + path
        }
        _uiState.value = _uiState.value.copy(scanPaths = newPaths)
    }

    /**
     * 全选/取消全选扫描路径
     */
    fun toggleAllScanPaths() {
        val allPaths = _uiState.value.availablePaths.map { it.path }
        val currentPaths = _uiState.value.scanPaths
        val newPaths = if (currentPaths.size == allPaths.size) {
            emptyList()
        } else {
            allPaths
        }
        _uiState.value = _uiState.value.copy(scanPaths = newPaths)
    }

    /**
     * 检测设备上有音频文件的目录
     */
    private fun detectAvailablePaths(): List<ScanPathOption> {
        val context = getApplication<Application>()
        val pathCounts = mutableMapOf<String, Int>()

        val projection = arrayOf(
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.DURATION
        )

        // 只统计 > 30秒的音频
        val selection = "${MediaStore.Audio.Media.DURATION} > ?"
        val selectionArgs = arrayOf("30000")

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)

                while (cursor.moveToNext()) {
                    val path = cursor.getString(dataColumn) ?: continue
                    // 提取顶级目录 (如 /storage/emulated/0/Music)
                    val topDir = extractTopDirectory(path)
                    if (topDir != null) {
                        pathCounts[topDir] = (pathCounts[topDir] ?: 0) + 1
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 按文件数量排序，生成选项列表
        return pathCounts.entries
            .sortedByDescending { it.value }
            .map { (path, count) ->
                ScanPathOption(
                    path = path,
                    displayName = formatPathForDisplay(path),
                    audioCount = count,
                    isSelected = true
                )
            }
    }

    /**
     * 从完整路径提取顶级目录
     * 例如: /storage/emulated/0/Music/artist/song.mp3 -> /storage/emulated/0/Music
     */
    private fun extractTopDirectory(fullPath: String): String? {
        // 常见的存储根目录
        val storageRoots = listOf(
            "/storage/emulated/0/",
            "/storage/emulated/legacy/",
            "/sdcard/"
        )

        for (root in storageRoots) {
            if (fullPath.startsWith(root)) {
                val relativePath = fullPath.removePrefix(root)
                val firstDir = relativePath.split("/").firstOrNull { it.isNotEmpty() }
                if (firstDir != null) {
                    return root + firstDir
                }
            }
        }

        // 外部 SD 卡: /storage/XXXX-XXXX/
        if (fullPath.startsWith("/storage/")) {
            val parts = fullPath.removePrefix("/storage/").split("/")
            if (parts.size >= 2) {
                return "/storage/${parts[0]}/${parts[1]}"
            }
        }

        return null
    }

    /**
     * 格式化路径用于显示
     */
    private fun formatPathForDisplay(path: String): String {
        return path
            .replace("/storage/emulated/0/", "")
            .replace("/storage/emulated/legacy/", "")
            .replace("/sdcard/", "")
            .ifEmpty { path }
    }

    /**
     * 开始雷达扫描 - 使用 MediaStore API 查询选中路径下的音频文件
     */
    fun startRadarScan() {
        val selectedPaths = _uiState.value.scanPaths
        if (selectedPaths.isEmpty()) {
            _uiState.value = _uiState.value.copy(
                message = "请至少选择一个扫描目录"
            )
            return
        }

        radarScanJob?.cancel()
        radarScanJob = viewModelScope.launch {
            val runningJob = currentCoroutineContext()[Job]
            try {
                _uiState.value = _uiState.value.copy(
                    isScanning = true,
                    scanProgress = 0f,
                    scannedItems = emptyList(),
                    selectedScannedUris = emptySet()
                )

                val selectedOptions = _uiState.value.availablePaths.filter { it.path in selectedPaths }
                val (items, scanMessage) = withContext(Dispatchers.IO) {
                    val fileDirs = selectedOptions
                        .filter { it.sourceType == ScanSourceType.MEDIA_STORE }
                        .map { it.path }
                    val safTrees = selectedOptions
                        .filter { it.sourceType == ScanSourceType.SAF }
                        .map { it.path }
                    val useShizuku = selectedOptions.any { it.sourceType == ScanSourceType.SHIZUKU }
                    val result = mutableListOf<ScannedAudioItem>()
                    val notes = mutableListOf<String>()
                    if (fileDirs.isNotEmpty()) {
                        result += scanAudioFiles(fileDirs)
                    }
                    safTrees.forEach { treeUriString ->
                        result += scanSafTreeAudio(treeUriString)
                    }
                    if (useShizuku) {
                        try {
                            val privateResult = shizukuRadarScanner.scan()
                            result += privateResult.items
                            if (privateResult.skippedDirectories > 0) {
                                notes += "${privateResult.skippedDirectories} 个私有子目录无权读取"
                            }
                            if (privateResult.truncated) {
                                notes += "私有目录达到扫描上限，结果已安全截断"
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "Shizuku 私有目录扫描失败", e)
                            notes += "Shizuku 扫描失败：${e.message ?: "未知错误"}"
                        }
                    }
                    result.distinctBy { it.path ?: it.uri.toString() } to
                        notes.joinToString("；").ifBlank { null }
                }

                _uiState.value = _uiState.value.copy(
                    isScanning = false,
                    scanProgress = 1f,
                    scannedItems = items,
                    message = scanMessage ?: if (items.isEmpty()) "未发现符合条件的音频文件" else null
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "雷达扫描失败", e)
                _uiState.value = _uiState.value.copy(
                    isScanning = false,
                    scanProgress = 0f,
                    message = "雷达扫描失败：${e.message ?: "未知错误"}"
                )
            } finally {
                if (radarScanJob === runningJob) radarScanJob = null
            }
        }
    }

    fun cancelRadarScan() {
        radarScanJob?.cancel()
        radarScanJob = null
        _uiState.value = _uiState.value.copy(
            isScanning = false,
            scanProgress = 0f,
            message = "已取消雷达扫描"
        )
    }

    // ==================== SAF 私有目录扫描（拓展扫描） ====================
    //
    // MediaStore 不会索引 Android/data 下的应用私有目录（如 Telegram 的
    // /storage/emulated/0/Android/data/org.telegram.messenger/files/Telegram/），
    // 因此这类目录必须通过 SAF（OpenDocumentTree）授权后用 DocumentsContract 递归遍历。
    // 授权关系由系统 persistedUriPermissions 持久化，无需自行存储。

    /**
     * SAF 授权后回调：刷新雷达扫描的可用路径列表（保持对话框打开）
     */
    fun onSafTreeGranted(treeUri: Uri) {
        Log.d(TAG, "SAF 目录授权成功: $treeUri")
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                showRadarDialog = true,
                isScanning = true,
                scannedItems = emptyList(),
                selectedScannedUris = emptySet(),
                availablePaths = emptyList(),
                scanPaths = emptyList()
            )

            val paths = withContext(Dispatchers.IO) {
                detectAvailablePaths() +
                    detectSafTreeOptions() +
                    listOfNotNull(shizukuPathOption(ShizukuFileClient.state.value))
            }

            _uiState.value = _uiState.value.copy(
                isScanning = false,
                availablePaths = paths,
                scanPaths = paths.map { it.path },
                message = "已添加私有目录授权"
            )
        }
    }

    /**
     * 从系统持久化授权中检测已授权的 SAF 目录树，生成扫描选项
     */
    private suspend fun detectSafTreeOptions(): List<ScanPathOption> {
        val context = getApplication<Application>()
        return context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && DocumentsContract.isTreeUri(it.uri) }
            .mapNotNull { perm ->
                try {
                    val treeUri = perm.uri
                    ScanPathOption(
                        path = treeUri.toString(),
                        displayName = treeUriToDisplayPath(treeUri),
                        audioCount = listAudioInTree(treeUri, maxFiles = 500).size,
                        isSelected = true,
                        sourceType = ScanSourceType.SAF
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "读取 SAF 授权目录失败: ${perm.uri}", e)
                    null
                }
            }
    }

    /**
     * 将 tree URI 转为可读路径用于显示
     * 例如 tree/primary:Android/data/org.telegram.messenger/files/Telegram
     *  -> Android/data/org.telegram.messenger/files/Telegram
     */
    private fun treeUriToDisplayPath(treeUri: Uri): String {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parts = docId.split(":", limit = 2)
            when {
                parts.size == 2 && parts[0] == "primary" -> parts[1].ifEmpty { "内部存储" }
                parts.size == 2 -> "${parts[0]}/${parts[1]}"
                else -> docId
            }
        } catch (e: Exception) {
            treeUri.lastPathSegment ?: treeUri.toString()
        }
    }

    /** SAF 扫描发现的音频条目（中间结构） */
    private data class SafAudioEntry(
        val uri: Uri,
        val docId: String,
        val name: String,
        val size: Long,
        val isConfirmedAudio: Boolean
    )

    /**
     * 递归遍历 SAF 目录树，收集音频文件（BFS，带数量上限防止超大目录卡死）
     */
    private suspend fun listAudioInTree(
        treeUri: Uri,
        maxFiles: Int = 3_000,
        maxEntries: Int = 20_000,
        maxDirectories: Int = 2_000,
        maxDepth: Int = 32,
        maxUnknownFormatProbes: Int = 200,
        timeoutMillis: Long = 30_000L
    ): List<SafAudioEntry> {
        val context = getApplication<Application>()
        val resolver = context.contentResolver
        val result = mutableListOf<SafAudioEntry>()
        val dirQueue = ArrayDeque<Pair<String, Int>>()
        val visitedDirectories = mutableSetOf<String>()
        dirQueue.add(DocumentsContract.getTreeDocumentId(treeUri) to 0)
        val startedAt = SystemClock.elapsedRealtime()
        var entryCount = 0
        var directoryCount = 0
        var unknownFormatProbes = 0
        var stopScan = false

        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )

        while (dirQueue.isNotEmpty() && result.size < maxFiles && !stopScan) {
            currentCoroutineContext().ensureActive()
            if (entryCount >= maxEntries || directoryCount >= maxDirectories ||
                SystemClock.elapsedRealtime() - startedAt >= timeoutMillis
            ) {
                break
            }
            val (dirId, depth) = dirQueue.removeFirst()
            if (!visitedDirectories.add(dirId)) continue
            directoryCount++
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId)
            try {
                resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext() && result.size < maxFiles) {
                        currentCoroutineContext().ensureActive()
                        entryCount++
                        if (entryCount > maxEntries ||
                            SystemClock.elapsedRealtime() - startedAt >= timeoutMillis
                        ) {
                            stopScan = true
                            break
                        }
                        val docId = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: ""
                        val mime = cursor.getString(2)
                        val size = cursor.getLong(3)

                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (depth < maxDepth) dirQueue.add(docId to depth + 1)
                        } else {
                            val confirmedAudio = isAudioFile(name, mime)
                            val shouldProbeUnknown = !confirmedAudio &&
                                name.substringAfterLast('.', "").isEmpty() &&
                                unknownFormatProbes < maxUnknownFormatProbes
                            if (!confirmedAudio && !shouldProbeUnknown) continue
                            if (shouldProbeUnknown) unknownFormatProbes++
                            result.add(
                                SafAudioEntry(
                                    uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                                    docId = docId,
                                    name = name,
                                    size = size,
                                    isConfirmedAudio = confirmedAudio
                                )
                            )
                        }
                    }
                }
                if (stopScan) break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "遍历 SAF 目录失败: $dirId", e)
            }
        }
        return result
    }

    /**
     * 判断是否为音频文件（MIME 优先，扩展名兜底——Telegram 缓存文件 MIME 常缺失）
     */
    private fun isAudioFile(name: String, mime: String?): Boolean {
        if (mime != null && (mime.startsWith("audio/") || mime == "application/ogg" || mime == "application/x-flac")) {
            return true
        }
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in SAF_AUDIO_EXTENSIONS
    }

    /**
     * 扫描单个 SAF 授权目录树，转换为 ScannedAudioItem 列表。
     * 逐个读取时长（用于沿用 >30 秒过滤规则）；读不到时长的文件保留（不误杀）。
     */
    private suspend fun scanSafTreeAudio(treeUriString: String): List<ScannedAudioItem> {
        val context = getApplication<Application>()
        val treeUri = Uri.parse(treeUriString)

        val entries = try {
            listAudioInTree(treeUri)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "SAF 目录扫描失败: $treeUriString", e)
            emptyList()
        }

        return entries.mapNotNull { entry ->
            var duration = 0L
            var artist: String? = null
            var album: String? = null
            try {
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(context, entry.uri)
                    duration = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION
                    )?.toLongOrNull() ?: 0L
                    artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                }
            } catch (e: Exception) {
                Log.w(TAG, "读取音频时长失败: ${entry.name}")
                if (!entry.isConfirmedAudio) return@mapNotNull null
            }

            // 沿用 MediaStore 扫描的 >30 秒过滤；时长未知（0）时保留
            if (duration in 1..30000) return@mapNotNull null

            ScannedAudioItem(
                uri = entry.uri,
                displayName = entry.name.ifEmpty { "未知文件" },
                artist = artist,
                album = album,
                duration = duration,
                size = entry.size,
                path = docIdToPseudoPath(entry.docId) ?: entry.uri.toString()
            )
        }
    }

    /**
     * 将 SAF documentId 转为伪文件路径（与 TagEditor.getFilePathFromUri 的推导规则一致，
     * 保证雷达结果与已导入列表之间的去重判断成立）
     * 例如 primary:Android/data/xxx/a.mp3 -> /storage/emulated/0/Android/data/xxx/a.mp3
     */
    private fun docIdToPseudoPath(docId: String): String? {
        val parts = docId.split(":", limit = 2)
        if (parts.size != 2) return null
        return if (parts[0] == "primary") {
            "/storage/emulated/0/${parts[1]}"
        } else {
            "/storage/${parts[0]}/${parts[1]}"
        }
    }

    /**
     * 使用 MediaStore API 扫描指定路径下的音频文件
     *
     * @param pathFilters 要扫描的目录路径列表，为空则扫描全部
     */
    private fun scanAudioFiles(pathFilters: List<String> = emptyList()): List<ScannedAudioItem> {
        val context = getApplication<Application>()
        val items = mutableListOf<ScannedAudioItem>()

        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATA  // 文件路径
        )

        // 构建过滤条件
        val selectionBuilder = StringBuilder()
        val selectionArgsList = mutableListOf<String>()

        // 时长过滤：> 30秒
        selectionBuilder.append("${MediaStore.Audio.Media.DURATION} > ?")
        selectionArgsList.add("30000")

        // 路径过滤
        if (pathFilters.isNotEmpty()) {
            selectionBuilder.append(" AND (")
            pathFilters.forEachIndexed { index, path ->
                if (index > 0) selectionBuilder.append(" OR ")
                selectionBuilder.append("${MediaStore.Audio.Media.DATA} LIKE ?")
                selectionArgsList.add("$path/%")
            }
            selectionBuilder.append(")")
        }

        val selection = selectionBuilder.toString()
        val selectionArgs = selectionArgsList.toTypedArray()
        val sortOrder = "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val displayNameColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val artistColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val durationColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idColumn)
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        id
                    )

                    val item = ScannedAudioItem(
                        uri = contentUri,
                        displayName = cursor.getString(displayNameColumn) ?: "未知文件",
                        artist = cursor.getString(artistColumn),
                        album = cursor.getString(albumColumn),
                        duration = cursor.getLong(durationColumn),
                        size = cursor.getLong(sizeColumn),
                        path = cursor.getString(dataColumn)
                    )
                    items.add(item)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return items
    }

    /**
     * 切换扫描结果项的选中状态
     */
    fun toggleScannedItemSelection(uri: Uri) {
        val currentSelected = _uiState.value.selectedScannedUris
        val newSelected = if (currentSelected.contains(uri)) {
            currentSelected - uri
        } else {
            currentSelected + uri
        }
        _uiState.value = _uiState.value.copy(selectedScannedUris = newSelected)
    }

    /**
     * 全选所有可选的扫描结果 (排除已导入的，根据 filePath 判断)
     */
    fun selectAllScannedItems() {
        val existingPaths = _uiState.value.audioList.map { it.filePath }.toSet()
        val allSelectableUris = _uiState.value.scannedItems
            .filter { it.path == null || it.path !in existingPaths }
            .map { it.uri }
            .toSet()
        _uiState.value = _uiState.value.copy(selectedScannedUris = allSelectableUris)
    }

    /**
     * 取消全选扫描结果
     */
    fun deselectAllScannedItems() {
        _uiState.value = _uiState.value.copy(selectedScannedUris = emptySet())
    }

    /**
     * 导入选中的扫描结果
     */
    fun importSelectedScannedItems() {
        val selectedUris = _uiState.value.selectedScannedUris.toList()
        if (selectedUris.isEmpty()) return

        // 关闭对话框
        _uiState.value = _uiState.value.copy(
            showRadarDialog = false,
            scannedItems = emptyList(),
            selectedScannedUris = emptySet()
        )

        // 复用现有的加载逻辑
        loadAudioFiles(selectedUris)
    }

    /**
     * 获取已导入文件的 URI 集合 (用于在扫描结果中标记已导入)
     */
    fun getExistingUris(): Set<Uri> {
        return _uiState.value.audioList.map { it.uri }.toSet()
    }

    // ==================== 处理方案功能 ====================

    /**
     * 显示处理方案对话框
     */
    fun showProcessSchemeDialog() {
        // 先加载最新的替换规则
        viewModelScope.launch {
            val rules = preferencesRepository.getReplacementRules()
            _uiState.value = _uiState.value.copy(
                showProcessSchemeDialog = true,
                replacementRules = rules
            )
        }
    }

    /**
     * 关闭处理方案对话框
     */
    fun dismissProcessSchemeDialog() {
        _uiState.value = _uiState.value.copy(
            showProcessSchemeDialog = false,
            useReplacement = false,
            useObfuscation = false
        )
    }

    /**
     * 切换是否使用替换规则
     */
    fun setUseReplacement(use: Boolean) {
        _uiState.value = _uiState.value.copy(useReplacement = use)
    }

    /**
     * 切换是否使用混淆
     */
    fun setUseObfuscation(use: Boolean) {
        _uiState.value = _uiState.value.copy(useObfuscation = use)
    }

    /**
     * 设置是否保存映射
     */
    fun setSaveMapping(save: Boolean) {
        _uiState.value = _uiState.value.copy(saveMapping = save)
    }

    /**
     * 显示替换规则管理弹窗
     */
    fun showReplacementRulesSheet() {
        _uiState.value = _uiState.value.copy(showReplacementRulesSheet = true)
    }

    /**
     * 关闭替换规则管理弹窗
     */
    fun dismissReplacementRulesSheet() {
        _uiState.value = _uiState.value.copy(showReplacementRulesSheet = false)
    }

    /**
     * 显示混淆模式选择弹窗
     */
    fun showObfuscationModeSheet() {
        _uiState.value = _uiState.value.copy(showObfuscationModeSheet = true)
    }

    /**
     * 关闭混淆模式选择弹窗
     */
    fun dismissObfuscationModeSheet() {
        _uiState.value = _uiState.value.copy(showObfuscationModeSheet = false)
    }

    /**
     * 选择混淆模式
     */
    fun selectObfuscationMode(mode: ObfuscationMode) {
        _uiState.value = _uiState.value.copy(selectedObfuscationMode = mode)
    }

    /**
     * 添加替换规则
     */
    fun addReplacementRule(findText: String, replaceWith: String) {
        if (findText.isEmpty()) return

        viewModelScope.launch {
            val rule = ReplacementRule(
                findText = findText,
                replaceWith = replaceWith
            )
            preferencesRepository.addReplacementRule(rule)
            // 刷新规则列表
            val rules = preferencesRepository.getReplacementRules()
            _uiState.value = _uiState.value.copy(replacementRules = rules)
        }
    }

    /**
     * 删除替换规则
     */
    fun deleteReplacementRule(ruleId: String) {
        viewModelScope.launch {
            preferencesRepository.deleteReplacementRule(ruleId)
            // 刷新规则列表
            val rules = preferencesRepository.getReplacementRules()
            _uiState.value = _uiState.value.copy(replacementRules = rules)
        }
    }

    /**
     * 切换规则启用状态
     */
    fun toggleReplacementRule(ruleId: String) {
        viewModelScope.launch {
            preferencesRepository.toggleRuleEnabled(ruleId)
            // 刷新规则列表
            val rules = preferencesRepository.getReplacementRules()
            _uiState.value = _uiState.value.copy(replacementRules = rules)
        }
    }

    /**
     * 执行处理方案
     */
    fun executeProcessScheme() {
        val state = _uiState.value
        val selectedUris = state.selectedUris
        if (selectedUris.isEmpty()) {
            _uiState.value = state.copy(message = "请先选择要处理的文件")
            return
        }

        if (!state.useReplacement && !state.useObfuscation) {
            _uiState.value = state.copy(message = "请至少选择一种处理方式")
            return
        }

        if (state.useObfuscation && state.selectedObfuscationMode == null) {
            _uiState.value = state.copy(message = "请先选择混淆模式")
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isLoading = true,
                showProcessSchemeDialog = false
            )

            val selectedItems = _uiState.value.audioList.filter { it.uri in selectedUris }
            var processedCount = 0
            var skippedCount = 0
            val failedItems = mutableListOf<Pair<String, String>>()
            val updatedList = _uiState.value.audioList.toMutableList()

            for (item in selectedItems) {
                try {
                    // 处理文件名
                    val newFileName = fileNameProcessor.processFileName(
                        metadata = item,
                        useReplacement = state.useReplacement,
                        useObfuscation = state.useObfuscation,
                        obfuscationMode = state.selectedObfuscationMode,
                        saveMapping = state.saveMapping
                    )

                    // 检查文件名是否有变化
                    if (newFileName == item.displayName) {
                        skippedCount++
                        continue
                    }

                    // 执行重命名
                    val renameResult = renameFileAndMigrateSlideshow(item.uri, newFileName)

                    when (renameResult) {
                        is RenameResult.Success -> {
                            // 重新读取文件信息
                            val updatedItem = withContext(Dispatchers.IO) {
                                tagEditor.readFromUri(renameResult.newUri)
                            }
                            if (updatedItem != null) {
                                val index = updatedList.indexOfFirst { it.uri == item.uri }
                                if (index >= 0) {
                                    updatedList[index] = updatedItem
                                }
                                processedCount++
                            } else {
                                failedItems.add(item.displayName to "重命名后无法读取文件")
                            }
                        }
                        is RenameResult.Error -> {
                            failedItems.add(item.displayName to renameResult.message)
                        }
                        is RenameResult.NeedPermission -> {
                            failedItems.add(item.displayName to "需要写权限")
                        }
                    }
                } catch (e: Exception) {
                    failedItems.add(item.displayName to (e.message ?: "未知错误"))
                }
            }

            val message = buildString {
                if (processedCount > 0) {
                    append("✓ 已处理 $processedCount 个文件")
                }
                if (skippedCount > 0) {
                    if (isNotEmpty()) append("，")
                    append("$skippedCount 个无需处理")
                }
                if (failedItems.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("✗ ${failedItems.size} 个失败:")
                    failedItems.take(3).forEach { (name, reason) ->
                        append("\n  · $name: $reason")
                    }
                    if (failedItems.size > 3) {
                        append("\n  ...还有 ${failedItems.size - 3} 个")
                    }
                }
                if (processedCount == 0 && skippedCount == 0 && failedItems.isEmpty()) {
                    append("选中的文件无需处理")
                }
            }

            _uiState.value = _uiState.value.copy(
                audioList = updatedList,
                selectedUris = emptySet(),
                isSelectionMode = false,
                isLoading = false,
                message = message,
                useReplacement = false,
                useObfuscation = false
            )
        }
    }

    /**
     * 收集选中项中的 MediaStore URI
     */
    private fun collectMediaStoreUris(items: List<AudioMetadata>): List<Uri> {
        return items.map { it.uri }.filter { isMediaStoreUri(it) && !hasWritePermission(it) }
    }

    private fun isMediaStoreUri(uri: Uri): Boolean {
        return uri.authority == "media" || uri.toString().contains("content://media/")
    }

    private fun hasWritePermission(uri: Uri): Boolean {
        if (uri in grantedMediaStoreUris) return true
        val context = getApplication<Application>()
        return context.checkUriPermission(
            uri,
            android.os.Process.myPid(),
            android.os.Process.myUid(),
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestWritePermissionIfNeeded(
        uris: List<Uri>,
        action: PendingWriteAction,
        item: AudioMetadata? = null,
        requestAllLoadedMediaStoreUris: Boolean = false
    ): Boolean {
        val mediaStoreUris = if (requestAllLoadedMediaStoreUris) {
            collectAllPendingMediaStoreUris(uris)
        } else {
            uris.filter { isMediaStoreUri(it) && !hasWritePermission(it) }.distinct()
        }
        if (mediaStoreUris.isEmpty()) return false

        pendingWriteAction = action
        pendingSaveItem = item
        pendingRequestedUris = mediaStoreUris
        viewModelScope.launch {
            _writePermissionRequest.emit(WritePermissionRequest(mediaStoreUris))
        }
        return true
    }

    /**
     * 请求 MediaStore 写权限（在批量重命名前调用）
     */
    fun requestWritePermissionAndRename(action: PendingRenameAction) {
        val selectedUris = _uiState.value.selectedUris
        val selectedItems = _uiState.value.audioList.filter { it.uri in selectedUris }
        val mediaStoreUris = collectMediaStoreUris(selectedItems)

        if (mediaStoreUris.isEmpty()) {
            // 没有 MediaStore URI，直接执行
            executeRenameAction(action)
            return
        }

        // 保存待执行操作，请求权限
        pendingWriteAction = when (action) {
            PendingRenameAction.OPTIMIZE_FILE_NAMES -> PendingWriteAction.OPTIMIZE_FILE_NAMES
            PendingRenameAction.REMOVE_SENSITIVE_WORDS -> PendingWriteAction.REMOVE_SENSITIVE_WORDS
            PendingRenameAction.SMART_REPLACE -> PendingWriteAction.SMART_REPLACE
            PendingRenameAction.EXECUTE_PROCESS_SCHEME -> PendingWriteAction.EXECUTE_PROCESS_SCHEME
        }
        pendingSaveItem = null
        pendingRequestedUris = mediaStoreUris
        viewModelScope.launch {
            _writePermissionRequest.emit(WritePermissionRequest(mediaStoreUris))
        }
    }

    /**
     * 写权限授予后调用，执行待处理的重命名操作
     */
    fun onWritePermissionGranted() {
        val action = pendingWriteAction ?: return
        val item = pendingSaveItem
        // 缓存已授权的 MediaStore URI，避免重复弹框
        grantedMediaStoreUris.addAll(pendingRequestedUris)
        pendingWriteAction = null
        pendingSaveItem = null
        pendingRequestedUris = emptyList()
        when (action) {
            PendingWriteAction.SAVE_ITEM -> item?.let { saveItemAfterPermission(it) }
            PendingWriteAction.BATCH_SAVE_ALL -> batchSaveAllAfterPermission()
            PendingWriteAction.OPTIMIZE_FILE_NAMES -> optimizeSelectedFileNames()
            PendingWriteAction.REMOVE_SENSITIVE_WORDS -> removeSensitiveWordsFromFileNames()
            PendingWriteAction.SMART_REPLACE -> smartReplaceSelectedFileNames()
            PendingWriteAction.EXECUTE_PROCESS_SCHEME -> executeProcessScheme()
            PendingWriteAction.BATCH_APPLY_COVER -> {
                val coverUris = pendingBatchCoverUris
                val coverMode = pendingBatchCoverMode
                pendingBatchCoverUris = emptyList()
                pendingBatchCoverMode = com.example.tagger.model.CoverAssignmentMode.SAME
                if (coverUris.isNotEmpty()) {
                    batchApplyCoverInternal(coverUris, coverMode)
                }
            }
        }
    }

    /**
     * 写权限被拒绝
     */
    fun onWritePermissionDenied() {
        pendingWriteAction = null
        pendingSaveItem = null
        pendingRequestedUris = emptyList()
        pendingBatchCoverUris = emptyList()
        pendingBatchCoverMode = com.example.tagger.model.CoverAssignmentMode.SAME
        _uiState.value = _uiState.value.copy(
            isLoading = false,
            message = "未获得写权限，无法修改文件"
        )
    }

    private fun executeRenameAction(action: PendingRenameAction) {
        when (action) {
            PendingRenameAction.OPTIMIZE_FILE_NAMES -> optimizeSelectedFileNames()
            PendingRenameAction.REMOVE_SENSITIVE_WORDS -> removeSensitiveWordsFromFileNames()
            PendingRenameAction.SMART_REPLACE -> smartReplaceSelectedFileNames()
            PendingRenameAction.EXECUTE_PROCESS_SCHEME -> executeProcessScheme()
        }
    }

    /**
     * 单文件编辑时也一次性请求当前列表里所有 MediaStore 文件的写权限。
     * Android 的 MediaStore 写授权按 URI 集合授予；一次请求多个 URI 后，后续批量保存不再重复弹框。
     */
    private fun collectAllPendingMediaStoreUris(triggerUris: List<Uri>): List<Uri> {
        val allLoadedUris = _uiState.value.audioList.map { it.uri }
        return (triggerUris + allLoadedUris)
            .filter { isMediaStoreUri(it) && !hasWritePermission(it) }
            .distinct()
    }
}

/**
 * 重命名操作结果
 */
sealed class RenameResult {
    data class Success(val newUri: Uri) : RenameResult()
    data class Error(val message: String) : RenameResult()
    data class NeedPermission(val uris: List<Uri>) : RenameResult()
}

/**
 * MediaStore 写权限请求事件
 */
data class WritePermissionRequest(val uris: List<Uri>)

/**
 * 待执行的重命名操作类型
 */
enum class PendingRenameAction {
    OPTIMIZE_FILE_NAMES,
    REMOVE_SENSITIVE_WORDS,
    SMART_REPLACE,
    EXECUTE_PROCESS_SCHEME
}

/**
 * 等待 MediaStore 写权限后继续执行的操作
 */
private enum class PendingWriteAction {
    SAVE_ITEM,
    BATCH_SAVE_ALL,
    OPTIMIZE_FILE_NAMES,
    REMOVE_SENSITIVE_WORDS,
    SMART_REPLACE,
    EXECUTE_PROCESS_SCHEME,
    BATCH_APPLY_COVER
}

/**
 * 扫描路径选项
 *
 * @param path 各扫描来源的稳定位置 ID；具体解释由 [sourceType] 决定。
 */
data class ScanPathOption(
    val path: String,
    val displayName: String,
    val audioCount: Int = 0,
    val isSelected: Boolean = false,
    val sourceType: ScanSourceType = ScanSourceType.MEDIA_STORE
) {
    val isSafTree: Boolean
        get() = sourceType == ScanSourceType.SAF

    val isShizuku: Boolean
        get() = sourceType == ScanSourceType.SHIZUKU
}

enum class ScanSourceType {
    MEDIA_STORE,
    SAF,
    SHIZUKU
}

/**
 * 音频保存事件（替代 LocalBroadcastManager）
 */
sealed class AudioSavedEvent {
    /** 单个文件保存 */
    data class Single(val filePath: String, val uri: Uri) : AudioSavedEvent()
    /** 批量保存 */
    data class Batch(val filePaths: List<String>) : AudioSavedEvent()
}
