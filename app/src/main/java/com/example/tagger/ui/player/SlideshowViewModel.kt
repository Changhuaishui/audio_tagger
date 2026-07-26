package com.example.tagger.ui.player

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.tagger.core.SlideshowImageLoader
import com.example.tagger.core.SlideshowManager
import com.example.tagger.data.UserPreferencesRepository
import com.example.tagger.model.SlideshowConfig
import com.example.tagger.model.SlideshowDisplayMode
import com.example.tagger.model.SlideshowImage
import com.example.tagger.model.SlideshowTiming
import kotlinx.coroutines.flow.MutableStateFlow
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
    val fullLoader = SlideshowImageLoader(SlideshowImageLoader.fullScreenCacheKb())

    /** 管理弹窗缩略图用（较小缓存） */
    val thumbLoader = SlideshowImageLoader(SlideshowImageLoader.thumbnailCacheKb())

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
            userModeOverride = null
        )
        Log.d(TAG, "绑定歌曲: $uri -> $key")
    }

    /** 解析某张图片在磁盘上的文件，供 UI 层解码 */
    suspend fun loadFullImage(image: SlideshowImage, reqW: Int, reqH: Int): Bitmap? {
        val key = _uiState.value.boundSongKey ?: return null
        return fullLoader.load(manager.imageFile(key, image), reqW, reqH)
    }

    suspend fun loadThumbnail(image: SlideshowImage, size: Int): Bitmap? {
        val key = _uiState.value.boundSongKey ?: return null
        return thumbLoader.load(manager.imageFile(key, image), size, size)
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
