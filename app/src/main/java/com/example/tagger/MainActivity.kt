package com.example.tagger

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.tagger.ui.MainScreen
import com.example.tagger.ui.MainViewModel
import com.example.tagger.ui.PendingRenameAction
import com.example.tagger.ui.player.PlayerViewModel
import com.example.tagger.ui.player.SlideshowViewModel
import com.example.tagger.ui.theme.AudioTaggerTheme
import com.example.tagger.ui.video.VideoViewModel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    companion object {
        // 版本标记 - 用于验证新版本正在运行
        const val VERSION_TAG = "v0815d_private_files_fullscreen"
        private const val TAG = "MainActivity"

        /** 系统外部存储 DocumentsProvider authority */
        private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

        /** Telegram 应用内音频目录（雷达拓展扫描的默认深链接位置） */
        private const val TELEGRAM_AUDIO_DOC_ID =
            "primary:Android/data/org.telegram.messenger/files/Telegram"
    }

    private val viewModel: MainViewModel by viewModels()
    private val videoViewModel: VideoViewModel by viewModels()
    private val playerViewModel: PlayerViewModel by viewModels()
    private val slideshowViewModel: SlideshowViewModel by viewModels()

    // 待执行的操作类型
    private var pendingPickerType: PickerType? = null

    private enum class PickerType {
        AUDIO, VIDEO
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            launchAudioFilePicker()
        } else {
            Toast.makeText(this, "需要音频读取权限", Toast.LENGTH_SHORT).show()
        }
    }

    private val videoPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            launchVideoFilePicker()
        } else {
            Toast.makeText(this, "需要视频读取权限", Toast.LENGTH_SHORT).show()
        }
    }

    private var pendingImagesAction: (() -> Unit)? = null

    private val imagesPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            pendingImagesAction?.invoke()
        } else {
            Toast.makeText(this, "需要图片读取权限才能绑定相册", Toast.LENGTH_SHORT).show()
        }
        pendingImagesAction = null
    }

    /** 在已获 READ_MEDIA_IMAGES 权限后执行 action；未授权则先请求 */
    private fun withImagesPermission(action: () -> Unit) {
        when {
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_MEDIA_IMAGES
            ) == PackageManager.PERMISSION_GRANTED -> action()
            shouldShowRequestPermissionRationale(Manifest.permission.READ_MEDIA_IMAGES) ->
                imagesPermissionLauncher.launch(Manifest.permission.READ_MEDIA_IMAGES)
            else -> {
                pendingImagesAction = action
                imagesPermissionLauncher.launch(Manifest.permission.READ_MEDIA_IMAGES)
            }
        }
    }

    private val audioFilePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                } catch (_: Exception) {}
            }
            viewModel.loadAudioFiles(uris)
        }
    }

    private val videoFilePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let {
            try {
                contentResolver.takePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            videoViewModel.analyzeVideo(it)
        }
    }

    /**
     * SAF 目录树授权选择器（雷达拓展扫描：Android/data 等私有目录）
     * 授权成功后持久化权限，并刷新雷达扫描的可用路径列表
     */
    private val safFolderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val persisted = try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                contentResolver.persistedUriPermissions.any {
                    it.uri == uri && it.isReadPermission
                }
            } catch (e: Exception) {
                Log.w(TAG, "持久化目录授权失败", e)
                false
            }
            if (persisted) {
                viewModel.onSafTreeGranted(uri)
            } else {
                Toast.makeText(this, "目录授权未保存，请改用 Shizuku 扫描", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * 打开系统目录选择器，深链接直达 Telegram 私有音频目录。
     * 注意：原生 Android 13+ 会禁止授权 Android/data，部分国产 ROM（如 HyperOS）放行。
     */
    private fun launchSafFolderPicker() {
        val initialUri = try {
            DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, TELEGRAM_AUDIO_DOC_ID)
        } catch (e: Exception) {
            null
        }
        try {
            safFolderPickerLauncher.launch(initialUri)
        } catch (e: Exception) {
            Log.e(TAG, "无法打开目录选择器", e)
            Toast.makeText(this, "无法打开系统目录选择器", Toast.LENGTH_SHORT).show()
        }
    }

    private val mediaStoreWriteLauncher: ActivityResultLauncher<IntentSenderRequest> =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                Log.d(TAG, "MediaStore write permission granted")
                viewModel.onWritePermissionGranted()
            } else {
                Log.w(TAG, "MediaStore write permission denied")
                viewModel.onWritePermissionDenied()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 版本验证日志
        Log.d(TAG, "========== 版本检查 ==========")
        Log.d(TAG, "当前版本: $VERSION_TAG")
        Log.d(TAG, "功能: Blur 播放器 + 封面轮播 + 随机循环 + 播放队列")
        Log.d(TAG, "===============================")

        // 监听 MediaStore 写权限请求
        lifecycleScope.launch {
            viewModel.writePermissionRequest.collect { request ->
                try {
                    val intent = MediaStore.createWriteRequest(contentResolver, request.uris)
                    mediaStoreWriteLauncher.launch(IntentSenderRequest.Builder(intent).build())
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to create write request", e)
                    viewModel.onWritePermissionDenied()
                }
            }
        }

        setContent {
            AudioTaggerTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val uiState by viewModel.uiState.collectAsState()
                    val videoUiState by videoViewModel.uiState.collectAsState()
                    val playerState by playerViewModel.uiState.collectAsState()
                    val slideshowState by slideshowViewModel.uiState.collectAsState()

                    Box(modifier = Modifier.fillMaxSize()) {
                        MainScreen(
                        uiState = uiState,
                        videoUiState = videoUiState,
                        playerState = playerState,
                        onPickFiles = { checkAudioPermissionAndPick() },
                        onPickVideo = { checkVideoPermissionAndPick() },
                        onSelectItem = { viewModel.selectItem(it) },
                        onSaveItem = { viewModel.saveItem(it) },
                        onRemoveItem = { viewModel.removeItem(it) },
                        onBatchFill = { viewModel.batchFillFromFileName() },
                        onBatchSave = { viewModel.batchSaveAll() },
                        onClearAll = { viewModel.clearAll() },
                        onClearMessage = { viewModel.clearMessage() },
                        // 敏感词检测
                        onBatchCheckSensitive = { viewModel.batchCheckSensitive() },
                        onCheckSensitive = { viewModel.checkSensitiveWord(it) },
                        onCloseSensitiveCheck = { viewModel.closeSensitiveCheck() },
                        // 封面选择
                        onPickCover = { viewModel.updateSelectedItemCover(it) },
                        // 多选模式
                        onToggleSelectionMode = { viewModel.toggleSelectionMode() },
                        onToggleItemSelection = { viewModel.toggleItemSelection(it) },
                        onToggleSelectAll = { viewModel.toggleSelectAll() },
                        onRemoveSelected = { viewModel.removeSelectedItems() },
                        onOptimizeSelected = { viewModel.requestWritePermissionAndRename(PendingRenameAction.OPTIMIZE_FILE_NAMES) },
                        onRemoveSensitiveWords = { viewModel.requestWritePermissionAndRename(PendingRenameAction.REMOVE_SENSITIVE_WORDS) },
                        onSmartReplace = { viewModel.requestWritePermissionAndRename(PendingRenameAction.SMART_REPLACE) },
                        onToggleSyncTitle = { viewModel.toggleSyncTitleWhenRename() },
                        onShowBatchCoverSheet = { viewModel.showBatchCoverSheet(true) },
                        onDismissBatchCoverSheet = { viewModel.showBatchCoverSheet(false) },
                        onBatchApplyCover = { uris, mode -> viewModel.batchApplyCover(uris, mode) },
                        // 视频提取
                        onSelectVideoFormat = { videoViewModel.selectFormat(it) },
                        onSelectVideoTrack = { videoViewModel.selectTrack(it) },
                        onStartExtraction = { videoViewModel.startExtraction(videoUiState.extractionConfig) },
                        onDismissFormatSelector = { videoViewModel.dismissFormatSelector() },
                        onDismissProgressDialog = { videoViewModel.dismissProgressDialog() },
                        onImportExtractedAudio = {
                            videoUiState.extractedResult?.let { result ->
                                val videoMeta = videoUiState.videoMetadata
                                if (videoMeta != null) {
                                    // 使用视频信息（标题和缩略图）填充音频标签
                                    viewModel.loadAudioFileWithVideoMetadata(
                                        audioUri = result.audioUri,
                                        videoTitle = videoMeta.title,
                                        thumbnail = videoMeta.thumbnail,
                                        thumbnailBytes = videoMeta.thumbnailBytes
                                    )
                                } else {
                                    // 如果没有视频元数据，直接加载
                                    viewModel.loadAudioFiles(listOf(result.audioUri))
                                }
                                videoViewModel.clearExtractedResult()
                            }
                        },
                        onClearVideoMessage = { videoViewModel.clearMessage() },
                        onRunVideoDiagnostic = { videoViewModel.runDiagnostic() },
                        // 修复扩展名
                        onFixExtension = { viewModel.fixFileExtension(it) },
                        // 雷达扫描
                        onShowRadarScan = { checkPermissionAndShowRadarScan() },
                        onStartRadarScan = { viewModel.startRadarScan() },
                        onCancelRadarScan = { viewModel.cancelRadarScan() },
                        onToggleScannedSelection = { viewModel.toggleScannedItemSelection(it) },
                        onSelectAllScanned = { viewModel.selectAllScannedItems() },
                        onDeselectAllScanned = { viewModel.deselectAllScannedItems() },
                        onImportScanned = { viewModel.importSelectedScannedItems() },
                        onDismissRadarDialog = { viewModel.dismissRadarDialog() },
                        onToggleScanPath = { viewModel.toggleScanPath(it) },
                        onToggleAllScanPaths = { viewModel.toggleAllScanPaths() },
                        onAddSafScanFolder = { launchSafFolderPicker() },
                        onRequestShizukuAccess = { viewModel.requestShizukuAccess() },
                        onShowPrivateFiles = {
                            startActivity(Intent(this@MainActivity, PrivateFilesActivity::class.java))
                        },
                        // 处理方案
                        onShowProcessScheme = { viewModel.showProcessSchemeDialog() },
                        onDismissProcessScheme = { viewModel.dismissProcessSchemeDialog() },
                        onSetUseReplacement = { viewModel.setUseReplacement(it) },
                        onSetUseObfuscation = { viewModel.setUseObfuscation(it) },
                        onSetSaveMapping = { viewModel.setSaveMapping(it) },
                        onShowReplacementRules = { viewModel.showReplacementRulesSheet() },
                        onDismissReplacementRules = { viewModel.dismissReplacementRulesSheet() },
                        onShowObfuscationMode = { viewModel.showObfuscationModeSheet() },
                        onDismissObfuscationMode = { viewModel.dismissObfuscationModeSheet() },
                        onSelectObfuscationMode = { viewModel.selectObfuscationMode(it) },
                        onAddReplacementRule = { find, replace -> viewModel.addReplacementRule(find, replace) },
                        onDeleteReplacementRule = { viewModel.deleteReplacementRule(it) },
                        onToggleReplacementRule = { viewModel.toggleReplacementRule(it) },
                        onExecuteProcessScheme = { viewModel.requestWritePermissionAndRename(PendingRenameAction.EXECUTE_PROCESS_SCHEME) },
                        onOpenWithExternalApp = {
                            val selectedItems = uiState.audioList.filter { it.uri in uiState.selectedUris }
                            selectedItems.forEach { openWithExternalApp(it.uri) }
                        },
                        onOpenSingleFile = { openWithExternalApp(it.uri) },
                        // 前台播放器
                        onPlayItem = { item -> playerViewModel.setPlaylistAndPlay(uiState.audioList, item) },
                        onTogglePlayPause = { playerViewModel.togglePlayPause() },
                        onPlayNext = { playerViewModel.playNext() },
                        onPlayPrevious = { playerViewModel.playPrevious() },
                        onSeekTo = { playerViewModel.seekTo(it) },
                        onClearPlayerError = { playerViewModel.clearError() },
                        onToggleShuffle = { playerViewModel.toggleShuffle() },
                        onCycleRepeat = { playerViewModel.cycleRepeatMode() },
                        onSeekToItem = { playerViewModel.seekToItem(it) },
                        onRemoveFromQueue = { playerViewModel.removeFromPlaylist(it) },
                        // 歌曲幻灯片
                        slideshowState = slideshowState,
                        onBindSlideshowSong = { slideshowViewModel.bindSong(it) },
                        onShowSlideshowSheet = { slideshowViewModel.showManageSheet(true) },
                        onDismissSlideshowSheet = { slideshowViewModel.showManageSheet(false) },
                        onImportSlideshowImages = { slideshowViewModel.importImages(it) },
                        onDeleteSlideshowImage = { slideshowViewModel.deleteImage(it) },
                        onMoveSlideshowImage = { from, to -> slideshowViewModel.moveImage(from, to) },
                        onSetSlideshowTiming = { slideshowViewModel.setTiming(it) },
                        onSetSlideshowIntervalMs = { slideshowViewModel.setIntervalMs(it) },
                        onSetSlideshowEnabled = { slideshowViewModel.setEnabled(it) },
                        onClearSlideshow = { slideshowViewModel.clearAll() },
                        onToggleSlideshowMode = { slideshowViewModel.toggleDisplayMode() },
                        onClearSlideshowMessage = { slideshowViewModel.clearMessage() },
                        // 相册绑定（听歌自动切换图片 - 不复制、不限张数）
                        onRequestBindAlbum = { withImagesPermission { slideshowViewModel.showAlbumPicker(true) } },
                        onPickAlbum = { bucketId, name -> slideshowViewModel.bindAlbum(bucketId, name) },
                        onUnbindAlbum = { slideshowViewModel.unbindAlbum() },
                        onLoadAlbums = { slideshowViewModel.loadAlbums() },
                        onDismissAlbumPicker = { slideshowViewModel.showAlbumPicker(false) },
                        loadSlideBitmap = { image, w, h ->
                            slideshowViewModel.loadFullImage(image, w, h)
                        },
                            loadSlideThumbnail = { image, size ->
                                slideshowViewModel.loadThumbnail(image, size)
                            }
                        )
                    }
                }
            }
        }
    }

    private val radarPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            viewModel.showRadarScanDialog()
        } else {
            Toast.makeText(this, "需要音频读取权限才能扫描", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkPermissionAndShowRadarScan() {
        when {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_MEDIA_AUDIO
            ) == PackageManager.PERMISSION_GRANTED -> {
                viewModel.showRadarScanDialog()
            }
            shouldShowRequestPermissionRationale(Manifest.permission.READ_MEDIA_AUDIO) -> {
                Toast.makeText(this, "需要音频读取权限来扫描设备上的音频文件", Toast.LENGTH_LONG).show()
                radarPermissionLauncher.launch(Manifest.permission.READ_MEDIA_AUDIO)
            }
            else -> {
                radarPermissionLauncher.launch(Manifest.permission.READ_MEDIA_AUDIO)
            }
        }
    }

    private fun checkAudioPermissionAndPick() {
        when {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_MEDIA_AUDIO
            ) == PackageManager.PERMISSION_GRANTED -> {
                launchAudioFilePicker()
            }
            shouldShowRequestPermissionRationale(Manifest.permission.READ_MEDIA_AUDIO) -> {
                Toast.makeText(this, "需要音频读取权限来编辑标签", Toast.LENGTH_LONG).show()
                audioPermissionLauncher.launch(Manifest.permission.READ_MEDIA_AUDIO)
            }
            else -> {
                audioPermissionLauncher.launch(Manifest.permission.READ_MEDIA_AUDIO)
            }
        }
    }

    private fun checkVideoPermissionAndPick() {
        when {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_MEDIA_VIDEO
            ) == PackageManager.PERMISSION_GRANTED -> {
                launchVideoFilePicker()
            }
            shouldShowRequestPermissionRationale(Manifest.permission.READ_MEDIA_VIDEO) -> {
                Toast.makeText(this, "需要视频读取权限来提取音轨", Toast.LENGTH_LONG).show()
                videoPermissionLauncher.launch(Manifest.permission.READ_MEDIA_VIDEO)
            }
            else -> {
                videoPermissionLauncher.launch(Manifest.permission.READ_MEDIA_VIDEO)
            }
        }
    }

    private fun launchAudioFilePicker() {
        audioFilePickerLauncher.launch(
            arrayOf(
                "audio/mpeg",
                "audio/mp4",
                "audio/flac",
                "audio/ogg",
                "audio/x-wav",
                "audio/wav",
                "audio/*"
            )
        )
    }

    private fun openWithExternalApp(uri: Uri) {
        try {
            // 使用 ACTION_SEND 更适合导入到音乐播放器（网易云音乐会提供"导入云盘"等选项）
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = contentResolver.getType(uri) ?: "audio/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(Intent.createChooser(intent, "选择音乐播放器打开"))
            } else {
                Toast.makeText(this, "未找到可处理音频文件的应用，请先安装网易云音乐", Toast.LENGTH_LONG).show()
            }
        } catch (e: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "未找到可处理音频文件的应用，请先安装网易云音乐", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开文件: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchVideoFilePicker() {
        videoFilePickerLauncher.launch(
            arrayOf(
                "video/mp4",
                "video/x-matroska",
                "video/webm",
                "video/avi",
                "video/quicktime",
                "video/*"
            )
        )
    }
}
