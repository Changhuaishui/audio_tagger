package com.example.tagger.ui.player

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.tagger.core.AlbumInfo
import com.example.tagger.core.SlideshowImageLoader
import com.example.tagger.core.SlideshowManager
import com.example.tagger.data.UserPreferencesRepository
import com.example.tagger.model.SlideshowConfig
import com.example.tagger.model.SlideshowDisplayMode
import com.example.tagger.model.SlideshowImage
import com.example.tagger.model.SlideshowSource
import com.example.tagger.model.SlideshowTiming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val TAG = "SlideshowViewModel"

/**
 * 幻灯片 UI 状态。
 *
 * showManageSheet 与 userModeOverride 放在 ViewModel 而非 Compose 局部 state，
 * 这样旋转屏幕后弹窗与显示模式都不会丢。
 */
data class SlideshowUiState(
    val configs: Map<String, SlideshowConfig> = emptyMap(),
    val boundSongKey: String? = null,
    /** 当前绑定歌曲的 uri 字符串，首次为该歌创建配置时写入 sourceUri */
    val boundSongUri: String = "",
    val isImporting: Boolean = false,
    val showManageSheet: Boolean = false,
    /** 用户手动切换的显示模式；null 表示跟随默认策略 */
    val userModeOverride: SlideshowDisplayMode? = null,
    /** 已解析的播放用图片列表（IMPORTED=导入图；ALBUM=相册实时图） */
    val currentImages: List<SlideshowImage> = emptyList(),
    /** 是否展示「选择相册」列表 */
    val showAlbumPicker: Boolean = false,
    /** 相册影集列表 */
    val albums: List<AlbumInfo> = emptyList(),
    val albumLoadError: String? = null,
    val message: String? = null
) {
    val currentConfig: SlideshowConfig?
        get() = boundSongKey?.let { configs[it] }

    /** 有可用图片时默认沉浸式，否则回退经典封面轮播 */
    val effectiveMode: SlideshowDisplayMode
        get() = userModeOverride ?: if (currentConfig?.isUsable == true) {
            SlideshowDisplayMode.IMMERSIVE
        } else {
            SlideshowDisplayMode.CLASSIC
        }
}

/**
 * 幻灯片 ViewModel。
 *
 * 不并入 PlayerViewModel：后者只应负责 ExoPlayer，混入 DataStore + 文件 IO +
 * 位图缓存会让 onCleared() 的职责变得复杂。
 */
class SlideshowViewModel(application: Application) : AndroidViewModel(application) {

    private val manager = SlideshowManager(application)
    private val repository = UserPreferencesRepository(application)

    /** 全屏背景用（较大缓存） */
    val fullLoader = SlideshowImageLoader(SlideshowImageLoader.fullScreenCacheKb(), application.contentResolver)

    /** 管理弹窗缩略图用（较小缓存） */
    val thumbLoader = SlideshowImageLoader(SlideshowImageLoader.thumbnailCacheKb(), application.contentResolver)

    private val _uiState = MutableStateFlow(SlideshowUiState())
    val uiState: StateFlow<SlideshowUiState> = _uiState.asStateFlow()

    private var cleanedUp = false

    init {
        viewModelScope.launch {
            repository.slideshowConfigsFlow.collect { configs ->
                _uiState.value = _uiState.value.copy(configs = configs)
                // 启动后做一次孤儿目录清理（只在首批数据到达时执行一次）
                if (!cleanedUp) {
                    cleanedUp = true
                    manager.cleanupOrphanDirs(configs.keys)
                }
                val key = _uiState.value.boundSongKey
                val cfg = key?.let { configs[it] }
                val images = withContext(Dispatchers.IO) { resolveImages(cfg) }
                _uiState.value = _uiState.value.copy(currentImages = images)
            }
        }
    }

    /** 绑定当前播放的歌曲；切歌时调用 */
    fun bindSong(uri: Uri?) {
        val key = uri?.let { manager.songKey(it) }
        if (key == _uiState.value.boundSongKey) return

        // 切歌时清掉上一首的位图缓存，并复位用户手动选择的显示模式
        key?.let { fullLoader.trimForSong(it) }
        _uiState.value = _uiState.value.copy(
            boundSongKey = key,
            boundSongUri = uri?.toString().orEmpty(),
            userModeOverride = null,
            currentImages = emptyList(),
            showAlbumPicker = false,
            albums = emptyList(),
            albumLoadError = null
        )
        Log.d(TAG, "绑定歌曲: $uri -> $key")
        viewModelScope.launch {
            val cfg = key?.let { repository.getSlideshowConfig(it) }
            val images = withContext(Dispatchers.IO) { resolveImages(cfg) }
            _uiState.value = _uiState.value.copy(currentImages = images)
        }
    }

    /** 解析某张图片在磁盘上的文件，供 UI 层解码 */
    suspend fun loadFullImage(image: SlideshowImage, reqW: Int, reqH: Int): Bitmap? {
        val key = _uiState.value.boundSongKey ?: return null
        return if (image.contentUri != null) {
            fullLoader.loadUri(Uri.parse(image.contentUri), reqW, reqH)
        } else {
            fullLoader.load(manager.imageFile(key, image), reqW, reqH)
        }
    }

    suspend fun loadThumbnail(image: SlideshowImage, size: Int): Bitmap? {
        val key = _uiState.value.boundSongKey ?: return null
        return if (image.contentUri != null) {
            thumbLoader.loadUri(Uri.parse(image.contentUri), size, size)
        } else {
            thumbLoader.load(manager.imageFile(key, image), size, size)
        }
    }

    /** 导入用户选中的图片 */
    fun importImages(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val state = _uiState.value
        val key = state.boundSongKey ?: return
        val sourceUri = state.currentConfig?.sourceUri?.ifEmpty { state.boundSongUri }
            ?: state.boundSongUri

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isImporting = true)
            val existing = _uiState.value.currentConfig?.images ?: emptyList()
            val result = manager.importImages(key, uris, existing.size)

            if (result.added.isNotEmpty()) {
                val base = _uiState.value.currentConfig
                    ?: SlideshowConfig(songKey = key, sourceUri = sourceUri)
                repository.saveSlideshowConfig(base.copy(images = base.images + result.added))
            }
            _uiState.value = _uiState.value.copy(
                isImporting = false,
                message = result.error ?: "已导入 ${result.added.size} 张图片"
            )
        }
    }

    fun deleteImage(image: SlideshowImage) {
        val key = _uiState.value.boundSongKey ?: return
        val config = _uiState.value.currentConfig ?: return
        viewModelScope.launch {
            manager.deleteImage(key, image)
            repository.saveSlideshowConfig(
                config.copy(images = config.images.filterNot { it.id == image.id })
            )
        }
    }

    /** 调整图片顺序（只改列表顺序，磁盘不动） */
    fun moveImage(from: Int, to: Int) {
        val config = _uiState.value.currentConfig ?: return
        if (from !in config.images.indices || to !in config.images.indices) return
        val reordered = config.images.toMutableList().apply { add(to, removeAt(from)) }
        viewModelScope.launch {
            repository.saveSlideshowConfig(config.copy(images = reordered))
        }
    }

    fun setTiming(timing: SlideshowTiming) = updateConfig { it.copy(timing = timing) }

    fun setIntervalMs(ms: Long) = updateConfig {
        it.copy(intervalMs = ms.coerceAtLeast(SlideshowTimeline.MIN_INTERVAL_MS))
    }

    fun setEnabled(enabled: Boolean) = updateConfig { it.copy(enabled = enabled) }

    /** 清空当前歌曲的全部幻灯片（图片文件 + 配置记录） */
    fun clearAll() {
        val key = _uiState.value.boundSongKey ?: return
        viewModelScope.launch {
            manager.deleteAll(key)
            repository.deleteSlideshowConfig(key)
            fullLoader.removeForSong(key)
            thumbLoader.removeForSong(key)
            _uiState.value = _uiState.value.copy(
                userModeOverride = null,
                currentImages = emptyList(),
                message = "已清空幻灯片"
            )
        }
    }

    /** 在沉浸式与经典封面轮播之间切换 */
    fun toggleDisplayMode() {
        val next = when (_uiState.value.effectiveMode) {
            SlideshowDisplayMode.IMMERSIVE -> SlideshowDisplayMode.CLASSIC
            SlideshowDisplayMode.CLASSIC -> SlideshowDisplayMode.IMMERSIVE
        }
        _uiState.value = _uiState.value.copy(userModeOverride = next)
    }

    fun showManageSheet(show: Boolean) {
        _uiState.value = _uiState.value.copy(showManageSheet = show)
    }

    fun clearMessage() {
        _uiState.value = _uiState.value.copy(message = null)
    }

    /**
     * 歌曲被重命名且 uri 发生变化时迁移幻灯片绑定关系。
     * MediaStore 重命名路径 uri 不变，这里只处理 file:// / SAF 这类会换 uri 的路径。
     */
    fun migrateSong(oldUri: Uri, newUri: Uri) {
        if (oldUri == newUri) return
        val oldKey = manager.songKey(oldUri)
        val newKey = manager.songKey(newUri)
        viewModelScope.launch {
            if (manager.migrateKey(oldKey, newKey)) {
                repository.migrateSlideshowKey(oldKey, newKey, newUri.toString())
                if (_uiState.value.boundSongKey == oldKey) {
                    _uiState.value = _uiState.value.copy(boundSongKey = newKey)
                }
            }
        }
    }

    /**
     * 绑定某个相册影集：保存 ALBUM 模式配置（不复制图片，不限制张数），
     * 图片在播放时按相册实时读取。
     */
    fun bindAlbum(bucketId: String, name: String) {
        val state = _uiState.value
        val key = state.boundSongKey ?: return
        val sourceUri = state.currentConfig?.sourceUri?.ifEmpty { state.boundSongUri }
            ?: state.boundSongUri
        viewModelScope.launch {
            val config = SlideshowConfig(
                songKey = key,
                sourceUri = sourceUri,
                source = SlideshowSource.ALBUM,
                albumBucketId = bucketId,
                albumName = name,
                timing = SlideshowTiming.FIXED,
                intervalMs = SlideshowConfig.DEFAULT_INTERVAL_MS,
                enabled = true,
                updatedAt = System.currentTimeMillis()
            )
            repository.saveSlideshowConfig(config)
            _uiState.value = _uiState.value.copy(
                showAlbumPicker = false,
                albums = emptyList(),
                albumLoadError = null,
                message = "已绑定相册：$name"
            )
        }
    }

    /** 解除相册绑定，回到无幻灯片状态 */
    fun unbindAlbum() {
        val key = _uiState.value.boundSongKey ?: return
        viewModelScope.launch {
            val config = _uiState.value.currentConfig ?: return@launch
            repository.saveSlideshowConfig(
                config.copy(
                    source = SlideshowSource.IMPORTED,
                    albumBucketId = null,
                    albumName = null,
                    images = emptyList()
                )
            )
            _uiState.value = _uiState.value.copy(
                currentImages = emptyList(),
                message = "已解除相册绑定"
            )
        }
    }

    /** 展示/隐藏「选择相册」列表；展示时立即拉取相册列表 */
    fun showAlbumPicker(show: Boolean) {
        _uiState.value = _uiState.value.copy(
            showAlbumPicker = show,
            albumLoadError = null,
            albums = if (show) emptyList() else _uiState.value.albums
        )
        if (show) loadAlbums()
    }

    /** 重新拉取相册列表（权限已授予的情况下） */
    fun loadAlbums() {
        viewModelScope.launch {
            try {
                val list = manager.listAlbums()
                _uiState.value = _uiState.value.copy(albums = list, albumLoadError = null)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(albumLoadError = "无法读取相册：${e.message}")
            }
        }
    }

    /** 根据配置解析出实际播放用的图片列表 */
    private suspend fun resolveImages(config: SlideshowConfig?): List<SlideshowImage> {
        if (config == null) return emptyList()
        return when (config.source) {
            SlideshowSource.IMPORTED -> config.images
            SlideshowSource.ALBUM ->
                config.albumBucketId?.let { manager.queryAlbumImages(it) } ?: emptyList()
        }
    }

    private fun updateConfig(transform: (SlideshowConfig) -> SlideshowConfig) {
        val config = _uiState.value.currentConfig ?: return
        viewModelScope.launch { repository.saveSlideshowConfig(transform(config)) }
    }

    override fun onCleared() {
        super.onCleared()
        fullLoader.clear()
        thumbLoader.clear()
        Log.d(TAG, "幻灯片位图缓存已释放")
    }
}
