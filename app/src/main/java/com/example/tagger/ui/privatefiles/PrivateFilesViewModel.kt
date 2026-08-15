package com.example.tagger.ui.privatefiles

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.tagger.privatefiles.LocalAdbEndpoint
import com.example.tagger.privatefiles.LocalAdbFileClient
import com.example.tagger.privatefiles.PrivateFileCategory
import com.example.tagger.privatefiles.PrivateFileScanner
import com.example.tagger.privatefiles.PrivateFileTypeDetector
import com.example.tagger.privatefiles.PrivatePathPolicy
import com.example.tagger.privatefiles.PrivateRemoteEntry
import com.example.tagger.privatefiles.PrivateThumbnailRepository
import com.example.tagger.privatefiles.SafPrivateFileExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class LocalAdbPhase {
    IDLE,
    FINDING_PAIRING,
    PAIRING,
    CONNECTING,
    READY,
    ERROR
}

enum class PrivateTransferMode {
    SAVE_COPY,
    MOVE
}

data class PrivateFilesUiState(
    val adbPhase: LocalAdbPhase = LocalAdbPhase.IDLE,
    val statusMessage: String = "尚未连接",
    val pairingHost: String = "127.0.0.1",
    val pairingPort: String = "",
    val pairingCode: String = "",
    val connectionPort: String = "",
    val currentPath: String = PrivatePathPolicy.ROOT,
    val directories: List<PrivateRemoteEntry> = emptyList(),
    val files: List<PrivateRemoteEntry> = emptyList(),
    val isRecursiveResults: Boolean = false,
    val isLoadingDirectory: Boolean = false,
    val isScanning: Boolean = false,
    val selectedPaths: Set<String> = emptySet(),
    val categoryFilter: PrivateFileCategory? = null,
    val scannedDirectoryCount: Int = 0,
    val scanTruncated: Boolean = false,
    val destinationTreeUri: Uri? = null,
    val destinationLabel: String? = null,
    val isExporting: Boolean = false,
    val isDeletingSources: Boolean = false,
    val transferMode: PrivateTransferMode = PrivateTransferMode.SAVE_COPY,
    val showMoveConfirmation: Boolean = false,
    val exportCompleted: Int = 0,
    val exportTotal: Int = 0,
    val exportCurrentName: String? = null,
    val exportCurrentBytes: Long = 0,
    val lastMessage: String? = null
)

class PrivateFilesViewModel(application: Application) : AndroidViewModel(application) {
    private val client = LocalAdbFileClient(application)
    private val scanner = PrivateFileScanner(client)
    private val exporter = SafPrivateFileExporter(application, client)
    private val thumbnails = PrivateThumbnailRepository(application, client)
    private val preferences = application.getSharedPreferences(PREFS_NAME, 0)

    private val _uiState = MutableStateFlow(PrivateFilesUiState())
    val uiState: StateFlow<PrivateFilesUiState> = _uiState.asStateFlow()

    private var operationJob: Job? = null
    private var discoveredPairingEndpoint: LocalAdbEndpoint? = null

    init {
        restoreSourcePath()
        restoreDestination()
    }

    /** 全屏页首次进入：已保存本机 ADB 身份时自动寻找当前动态端口。 */
    fun openScreen() {
        when {
            client.isConnected -> launchOperation { loadDirectory(_uiState.value.currentPath) }
            client.hasStoredIdentity -> connectExisting()
            else -> _uiState.value = _uiState.value.copy(
                adbPhase = LocalAdbPhase.IDLE,
                statusMessage = "首次使用需要与系统无线调试配对"
            )
        }
    }

    fun updatePairingPort(value: String) {
        discoveredPairingEndpoint = null
        _uiState.value = _uiState.value.copy(
            pairingHost = LOOPBACK_HOST,
            pairingPort = value.filter(Char::isDigit).take(5)
        )
    }

    fun updatePairingCode(value: String) {
        _uiState.value = _uiState.value.copy(pairingCode = value.filter(Char::isDigit).take(6))
    }

    fun updateConnectionPort(value: String) {
        _uiState.value = _uiState.value.copy(connectionPort = value.filter(Char::isDigit).take(5))
    }

    fun findPairingService() {
        discoveredPairingEndpoint = null
        launchOperation {
            _uiState.value = _uiState.value.copy(
                adbPhase = LocalAdbPhase.FINDING_PAIRING,
                pairingHost = LOOPBACK_HOST,
                pairingPort = "",
                pairingCode = "",
                statusMessage = "正在搜索系统配对端口…",
                lastMessage = "搜索期间也可直接输入系统当前显示的端口和配对码"
            )
            val endpoint = client.discoverPairingService()
            discoveredPairingEndpoint = endpoint
            _uiState.value = _uiState.value.copy(
                adbPhase = LocalAdbPhase.IDLE,
                pairingHost = endpoint.host,
                pairingPort = endpoint.port.toString(),
                statusMessage = "已找到配对端口 ${endpoint.port}"
            )
        }
    }

    fun pairAndConnect() {
        val state = _uiState.value
        val pairingPort = state.pairingPort.toIntOrNull()
        val connectionPort = state.connectionPort.toIntOrNull()
        if (rejectInvalidConnectionPort(state)) return
        if (
            pairingPort == null || pairingPort !in 1..65535 ||
            !state.pairingCode.matches(Regex("\\d{6}"))
        ) {
            _uiState.value = state.copy(lastMessage = "请输入系统当前显示的配对端口和 6 位配对码")
            return
        }
        launchOperation {
            _uiState.value = _uiState.value.copy(
                adbPhase = LocalAdbPhase.PAIRING,
                statusMessage = "正在配对；不会执行任意 Shell 命令…",
                lastMessage = null
            )
            val endpoint = resolvePairingEndpoint(discoveredPairingEndpoint, pairingPort)
            client.pairAndConnect(endpoint, state.pairingCode, connectionPort)
            onConnected("无线 ADB 已配对并连接")
        }
    }

    fun connectExisting() {
        val state = _uiState.value
        val connectionPort = state.connectionPort.toIntOrNull()
        if (rejectInvalidConnectionPort(state)) return
        launchOperation {
            _uiState.value = _uiState.value.copy(
                adbPhase = LocalAdbPhase.CONNECTING,
                statusMessage = if (connectionPort == null) {
                    "正在自动发现当前无线 ADB 端口…"
                } else {
                    "正在连接本机端口 $connectionPort…"
                },
                lastMessage = null
            )
            if (connectionPort != null) client.connectExisting(connectionPort) else client.connectExisting()
            onConnected("已连接本机无线 ADB")
        }
    }

    fun openDirectory(path: String) {
        if (_uiState.value.adbPhase != LocalAdbPhase.READY) return
        launchOperation { loadDirectory(PrivatePathPolicy.requireAllowed(path)) }
    }

    fun refreshDirectory() = openDirectory(_uiState.value.currentPath)

    fun goToParentDirectory() {
        if (_uiState.value.isRecursiveResults) {
            refreshDirectory()
        } else {
            PrivatePathPolicy.parent(_uiState.value.currentPath)?.let(::openDirectory)
        }
    }

    fun scanCurrentDirectory() {
        val root = _uiState.value.currentPath
        launchOperation {
            _uiState.value = _uiState.value.copy(
                isScanning = true,
                selectedPaths = emptySet(),
                scannedDirectoryCount = 0,
                scanTruncated = false,
                lastMessage = null
            )
            val result = scanner.scan(root) { files, directories ->
                _uiState.value = _uiState.value.copy(
                    statusMessage = "已发现 $files 个文件，扫描 $directories 个目录",
                    scannedDirectoryCount = directories
                )
            }
            _uiState.value = _uiState.value.copy(
                isScanning = false,
                isRecursiveResults = true,
                files = newestFirst(result.files),
                selectedPaths = emptySet(),
                scannedDirectoryCount = result.visitedDirectories,
                scanTruncated = result.truncated,
                statusMessage = "递归扫描完成：${result.files.size} 个文件（最新优先）",
                lastMessage = buildString {
                    if (result.skippedDirectories > 0) append("${result.skippedDirectories} 个目录无法读取。")
                    if (result.truncated) append("达到安全上限，结果已截断。")
                }.ifBlank { null }
            )
        }
    }

    fun setCategoryFilter(category: PrivateFileCategory?) {
        _uiState.value = _uiState.value.copy(categoryFilter = category)
    }

    fun toggleFile(path: String) {
        val current = _uiState.value.selectedPaths
        _uiState.value = _uiState.value.copy(
            selectedPaths = if (path in current) current - path else current + path
        )
    }

    fun selectNewestVisible() {
        val state = _uiState.value
        val newest = visibleFiles(state).maxWithOrNull(
            compareBy<PrivateRemoteEntry> { it.modifiedAtSeconds }.thenBy { it.name }
        )
        _uiState.value = state.copy(
            selectedPaths = newest?.let { setOf(it.path) }.orEmpty(),
            lastMessage = newest?.let { "已选择最新文件：${it.name}" } ?: "当前筛选下没有文件"
        )
    }

    fun toggleAllVisible() {
        val state = _uiState.value
        val visible = visibleFiles(state).mapTo(mutableSetOf()) { it.path }
        val next = if (visible.isNotEmpty() && state.selectedPaths.containsAll(visible)) {
            state.selectedPaths - visible
        } else {
            state.selectedPaths + visible
        }
        _uiState.value = state.copy(selectedPaths = next)
    }

    fun onDestinationGranted(uri: Uri) {
        val label = destinationLabel(uri)
        preferences.edit().putString(KEY_DESTINATION_URI, uri.toString()).apply()
        _uiState.value = _uiState.value.copy(
            destinationTreeUri = uri,
            destinationLabel = label,
            lastMessage = "目标目录已记住；保存不会覆盖同名文件"
        )
    }

    fun saveSelected() = transferSelected(PrivateTransferMode.SAVE_COPY)

    fun requestMoveSelected() {
        val state = _uiState.value
        when {
            state.destinationTreeUri == null ->
                _uiState.value = state.copy(lastMessage = "请先选择并授权目标目录")
            selectedEntries(state).isEmpty() ->
                _uiState.value = state.copy(lastMessage = "请先选择要移动的文件")
            else -> _uiState.value = state.copy(showMoveConfirmation = true, lastMessage = null)
        }
    }

    fun dismissMoveConfirmation() {
        _uiState.value = _uiState.value.copy(showMoveConfirmation = false)
    }

    fun confirmMoveSelected() {
        _uiState.value = _uiState.value.copy(showMoveConfirmation = false)
        transferSelected(PrivateTransferMode.MOVE)
    }

    suspend fun loadThumbnail(entry: PrivateRemoteEntry): Bitmap? = thumbnails.load(entry)

    fun cancelCurrentOperation() {
        val state = _uiState.value
        if (state.isDeletingSources) {
            _uiState.value = state.copy(lastMessage = "正在核对并删除已成功复制的单个源文件，此阶段不能取消")
            return
        }
        operationJob?.cancel()
        operationJob = null
        _uiState.value = state.copy(
            isLoadingDirectory = false,
            isScanning = false,
            isExporting = false,
            adbPhase = if (client.isConnected) LocalAdbPhase.READY else LocalAdbPhase.IDLE,
            statusMessage = "操作已取消",
            lastMessage = if (state.transferMode == PrivateTransferMode.MOVE) {
                "已停止后续移动；已完成的目标副本会保留，尚未进入源文件删除阶段"
            } else {
                "本次临时目标文件已清理；Android/data 源文件没有改动"
            }
        )
    }

    private fun transferSelected(mode: PrivateTransferMode) {
        val state = _uiState.value
        val destination = state.destinationTreeUri
        val selected = selectedEntries(state)
        if (destination == null) {
            _uiState.value = state.copy(lastMessage = "请先选择并授权目标目录")
            return
        }
        if (selected.isEmpty()) {
            _uiState.value = state.copy(lastMessage = "请先选择文件")
            return
        }
        launchOperation {
            _uiState.value = _uiState.value.copy(
                isExporting = true,
                isDeletingSources = false,
                transferMode = mode,
                exportCompleted = 0,
                exportTotal = selected.size,
                exportCurrentName = null,
                exportCurrentBytes = 0,
                lastMessage = null
            )
            val copyResult = exporter.export(selected, destination) { completed, total, name, bytes ->
                _uiState.value = _uiState.value.copy(
                    exportCompleted = completed,
                    exportTotal = total,
                    exportCurrentName = name,
                    exportCurrentBytes = bytes
                )
            }
            if (mode == PrivateTransferMode.SAVE_COPY) {
                _uiState.value = _uiState.value.copy(
                    isExporting = false,
                    selectedPaths = emptySet(),
                    exportCompleted = copyResult.successCount,
                    statusMessage = "保存完成：成功 ${copyResult.successCount}，失败 ${copyResult.failedCount}",
                    lastMessage = if (copyResult.failedCount == 0) {
                        "所有副本均已回读并通过 SHA-256 校验；源文件未删除"
                    } else {
                        copyResult.items.firstOrNull { !it.success }?.message ?: "部分文件保存失败"
                    }
                )
                return@launchOperation
            }

            val successfulPaths = copyResult.items
                .asSequence()
                .filter { it.success }
                .mapTo(mutableSetOf()) { it.sourcePath }
            var deletedCount = 0
            val deleteFailures = mutableListOf<String>()
            _uiState.value = _uiState.value.copy(
                isDeletingSources = true,
                statusMessage = "副本已校验，正在逐个核对源文件…",
                exportCurrentBytes = 0
            )
            selected.filter { it.path in successfulPaths }.forEachIndexed { index, entry ->
                _uiState.value = _uiState.value.copy(
                    exportCompleted = index,
                    exportCurrentName = entry.name
                )
                runCatching { client.deleteVerifiedSource(entry) }
                    .onSuccess { deletedCount++ }
                    .onFailure { deleteFailures += "${entry.name}：${it.message ?: "删除失败"}" }
            }
            _uiState.value = _uiState.value.copy(
                isExporting = false,
                isDeletingSources = false,
                selectedPaths = emptySet(),
                exportCompleted = deletedCount,
                statusMessage = "移动完成：$deletedCount 个源文件已删除",
                lastMessage = buildString {
                    if (copyResult.failedCount > 0) append("${copyResult.failedCount} 个文件保存失败，源文件已保留。")
                    if (deleteFailures.isNotEmpty()) {
                        if (isNotEmpty()) append(' ')
                        append("${deleteFailures.size} 个源文件未删除；目标副本已保留。")
                    }
                    if (copyResult.failedCount == 0 && deleteFailures.isEmpty()) {
                        append("每个文件均在目标校验成功后才删除源文件。")
                    }
                }
            )
            loadDirectory(_uiState.value.currentPath, preserveMessage = true)
        }
    }

    private suspend fun onConnected(message: String) {
        _uiState.value = _uiState.value.copy(
            adbPhase = LocalAdbPhase.READY,
            statusMessage = message,
            pairingCode = "",
            lastMessage = null
        )
        val remembered = _uiState.value.currentPath
        try {
            loadDirectory(remembered)
        } catch (error: Exception) {
            if (remembered == PrivatePathPolicy.ROOT) throw error
            preferences.edit().remove(KEY_SOURCE_PATH).apply()
            loadDirectory(PrivatePathPolicy.ROOT)
            _uiState.value = _uiState.value.copy(lastMessage = "上次目录已不可用，已回到 Android/data")
        }
    }

    private suspend fun loadDirectory(path: String, preserveMessage: Boolean = false) {
        val safePath = PrivatePathPolicy.requireAllowed(path)
        _uiState.value = _uiState.value.copy(
            isLoadingDirectory = true,
            isRecursiveResults = false,
            selectedPaths = emptySet(),
            lastMessage = if (preserveMessage) _uiState.value.lastMessage else null
        )
        val children = client.listChildren(safePath).filterNot(PrivateRemoteEntry::isSymbolicLink)
        val directories = children.asSequence()
            .filter(PrivateRemoteEntry::isDirectory)
            .sortedBy { it.name.lowercase() }
            .toList()
        val candidates = newestFirst(children.filterNot(PrivateRemoteEntry::isDirectory))
        val files = candidates.map { entry ->
            entry.copy(category = PrivateFileTypeDetector.fromName(entry.name))
        }

        preferences.edit().putString(KEY_SOURCE_PATH, safePath).apply()
        _uiState.value = _uiState.value.copy(
            currentPath = safePath,
            directories = directories,
            files = files,
            isLoadingDirectory = false,
            statusMessage = "${directories.size} 个子目录 · ${files.size} 个文件（最新优先）"
        )

        // 文件列表先出现，再渐进补强最新无扩展名文件的类型，避免用户等待数百次文件头读取。
        val refined = files.toMutableList()
        var pendingChanges = 0
        refined.indices.take(MAX_SNIFFED_FILES).forEach { index ->
            val current = refined[index]
            if (current.category != PrivateFileCategory.OTHER) return@forEach
            val detected = classifyEntry(current, maySniff = true)
            if (detected.category != current.category) {
                refined[index] = detected
                pendingChanges++
                if (pendingChanges >= CLASSIFICATION_UPDATE_BATCH) {
                    _uiState.value = _uiState.value.copy(files = refined.toList())
                    pendingChanges = 0
                }
            }
        }
        if (pendingChanges > 0) _uiState.value = _uiState.value.copy(files = refined.toList())
    }

    private suspend fun classifyEntry(entry: PrivateRemoteEntry, maySniff: Boolean): PrivateRemoteEntry {
        val named = PrivateFileTypeDetector.fromName(entry.name)
        if (named != PrivateFileCategory.OTHER || !maySniff) return entry.copy(category = named)
        val header = runCatching { client.readPrefix(entry.path, SNIFF_BYTES) }.getOrDefault(ByteArray(0))
        return entry.copy(category = PrivateFileTypeDetector.detect(entry.name, header))
    }

    private fun selectedEntries(state: PrivateFilesUiState): List<PrivateRemoteEntry> =
        state.files.filter { it.path in state.selectedPaths }

    private fun visibleFiles(state: PrivateFilesUiState): List<PrivateRemoteEntry> =
        state.files.filter { state.categoryFilter == null || it.category == state.categoryFilter }

    private fun rejectInvalidConnectionPort(state: PrivateFilesUiState): Boolean {
        if (state.connectionPort.isBlank()) return false
        val value = state.connectionPort.toIntOrNull()
        if (value == null || value !in 1..65535) {
            _uiState.value = state.copy(lastMessage = "无线调试主页的连接端口无效")
            return true
        }
        return false
    }

    private fun launchOperation(block: suspend () -> Unit) {
        operationJob?.cancel()
        operationJob = viewModelScope.launch {
            try {
                block()
            } catch (error: TimeoutCancellationException) {
                val phase = _uiState.value.adbPhase
                val (status, detail) = when (phase) {
                    LocalAdbPhase.FINDING_PAIRING ->
                        "未自动发现配对端口" to "请直接输入系统当前配对弹窗的端口和 6 位码。"
                    LocalAdbPhase.CONNECTING ->
                        "未自动发现连接端口" to "无线调试仍开启时可重试，或临时填写主页当前连接端口。"
                    LocalAdbPhase.PAIRING ->
                        "配对后未自动发现连接端口" to "配对可能已成功；请点连接已配对设备。"
                    else -> "操作超时" to "请重试；未完成的源文件没有改动。"
                }
                _uiState.value = _uiState.value.copy(
                    adbPhase = LocalAdbPhase.IDLE,
                    isLoadingDirectory = false,
                    isScanning = false,
                    isExporting = false,
                    isDeletingSources = false,
                    statusMessage = status,
                    lastMessage = detail
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _uiState.value = _uiState.value.copy(
                    adbPhase = if (client.isConnected) LocalAdbPhase.READY else LocalAdbPhase.ERROR,
                    isLoadingDirectory = false,
                    isScanning = false,
                    isExporting = false,
                    isDeletingSources = false,
                    statusMessage = "操作未完成",
                    lastMessage = error.message ?: "未知错误"
                )
            }
        }
    }

    private fun restoreSourcePath() {
        val safePath = preferences.getString(KEY_SOURCE_PATH, null)
            ?.let { runCatching { PrivatePathPolicy.requireAllowed(it) }.getOrNull() }
            ?: return
        _uiState.value = _uiState.value.copy(currentPath = safePath)
    }

    private fun restoreDestination() {
        val raw = preferences.getString(KEY_DESTINATION_URI, null) ?: return
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return
        val hasWritePermission = getApplication<Application>().contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isWritePermission
        }
        if (hasWritePermission) {
            _uiState.value = _uiState.value.copy(
                destinationTreeUri = uri,
                destinationLabel = destinationLabel(uri)
            )
        }
    }

    private fun destinationLabel(uri: Uri): String = runCatching {
        DocumentsContract.getTreeDocumentId(uri)
            .removePrefix("primary:")
            .ifBlank { "内部存储根目录" }
    }.getOrDefault("已授权目录")

    override fun onCleared() {
        operationJob?.cancel()
        client.disconnect()
        super.onCleared()
    }

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val PREFS_NAME = "private_file_export"
        const val KEY_SOURCE_PATH = "source_path_v1"
        const val KEY_DESTINATION_URI = "destination_tree_uri"
        const val MAX_SNIFFED_FILES = 80
        const val CLASSIFICATION_UPDATE_BATCH = 8
        const val SNIFF_BYTES = 4 * 1024
    }
}

internal fun newestFirst(entries: List<PrivateRemoteEntry>): List<PrivateRemoteEntry> =
    entries.sortedWith(
        compareByDescending<PrivateRemoteEntry> { it.modifiedAtSeconds }
            .thenByDescending { it.name.lowercase() }
    )

internal fun resolvePairingEndpoint(
    discovered: LocalAdbEndpoint?,
    manuallyEnteredPort: Int
): LocalAdbEndpoint = discovered
    ?.takeIf { it.port == manuallyEnteredPort }
    ?: LocalAdbEndpoint("127.0.0.1", manuallyEnteredPort)
