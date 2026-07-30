package com.example.tagger.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.example.tagger.model.ObfuscationMapping
import com.example.tagger.model.ObfuscationMode
import com.example.tagger.model.ReplacementRule
import com.example.tagger.model.SlideshowConfig
import com.example.tagger.model.SlideshowImage
import com.example.tagger.model.SlideshowSource
import com.example.tagger.model.SlideshowTiming
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

// 扩展属性，创建 DataStore 实例
private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "user_preferences")

/**
 * 用户偏好设置仓库 - 持久化存储替换规则和混淆配置
 */
class UserPreferencesRepository(private val context: Context) {

    // ==================== 替换规则 ====================

    /**
     * 获取所有替换规则
     */
    val replacementRulesFlow: Flow<List<ReplacementRule>> = context.dataStore.data.map { prefs ->
        val json = prefs[PreferencesKeys.REPLACEMENT_RULES] ?: "[]"
        parseReplacementRules(json)
    }

    /**
     * 获取当前替换规则（同步获取）
     */
    suspend fun getReplacementRules(): List<ReplacementRule> {
        return replacementRulesFlow.first()
    }

    /**
     * 添加替换规则
     */
    suspend fun addReplacementRule(rule: ReplacementRule) {
        context.dataStore.edit { prefs ->
            val currentRules = parseReplacementRules(prefs[PreferencesKeys.REPLACEMENT_RULES] ?: "[]")
            val updatedRules = currentRules + rule
            prefs[PreferencesKeys.REPLACEMENT_RULES] = serializeReplacementRules(updatedRules)
        }
    }

    /**
     * 删除替换规则
     */
    suspend fun deleteReplacementRule(ruleId: String) {
        context.dataStore.edit { prefs ->
            val currentRules = parseReplacementRules(prefs[PreferencesKeys.REPLACEMENT_RULES] ?: "[]")
            val updatedRules = currentRules.filter { it.id != ruleId }
            prefs[PreferencesKeys.REPLACEMENT_RULES] = serializeReplacementRules(updatedRules)
        }
    }

    /**
     * 更新规则启用状态
     */
    suspend fun toggleRuleEnabled(ruleId: String) {
        context.dataStore.edit { prefs ->
            val currentRules = parseReplacementRules(prefs[PreferencesKeys.REPLACEMENT_RULES] ?: "[]")
            val updatedRules = currentRules.map { rule ->
                if (rule.id == ruleId) rule.copy(isEnabled = !rule.isEnabled) else rule
            }
            prefs[PreferencesKeys.REPLACEMENT_RULES] = serializeReplacementRules(updatedRules)
        }
    }

    /**
     * 保存所有替换规则
     */
    suspend fun saveReplacementRules(rules: List<ReplacementRule>) {
        context.dataStore.edit { prefs ->
            prefs[PreferencesKeys.REPLACEMENT_RULES] = serializeReplacementRules(rules)
        }
    }

    // ==================== 混淆映射 ====================

    /**
     * 获取所有混淆映射
     */
    val obfuscationMappingsFlow: Flow<List<ObfuscationMapping>> = context.dataStore.data.map { prefs ->
        val json = prefs[PreferencesKeys.OBFUSCATION_MAPPINGS] ?: "[]"
        parseObfuscationMappings(json)
    }

    /**
     * 添加混淆映射
     */
    suspend fun addObfuscationMapping(mapping: ObfuscationMapping) {
        context.dataStore.edit { prefs ->
            val currentMappings = parseObfuscationMappings(prefs[PreferencesKeys.OBFUSCATION_MAPPINGS] ?: "[]")
            val updatedMappings = currentMappings + mapping
            prefs[PreferencesKeys.OBFUSCATION_MAPPINGS] = serializeObfuscationMappings(updatedMappings)
        }
    }

    /**
     * 清除所有混淆映射
     */
    suspend fun clearObfuscationMappings() {
        context.dataStore.edit { prefs ->
            prefs[PreferencesKeys.OBFUSCATION_MAPPINGS] = "[]"
        }
    }

    // ==================== 编号计数器 ====================

    /**
     * 获取并递增编号计数器
     */
    suspend fun getAndIncrementCounter(): Int {
        var result = 1
        context.dataStore.edit { prefs ->
            val current = prefs[PreferencesKeys.NUMBERED_COUNTER] ?: 1
            result = current
            prefs[PreferencesKeys.NUMBERED_COUNTER] = current + 1
        }
        return result
    }

    /**
     * 重置编号计数器
     */
    suspend fun resetCounter() {
        context.dataStore.edit { prefs ->
            prefs[PreferencesKeys.NUMBERED_COUNTER] = 1
        }
    }

    // ==================== 歌曲幻灯片 ====================

    /**
     * 所有歌曲的幻灯片配置，key 为 songKey。
     *
     * 注意：这里只存**索引**（文件名与顺序、间隔、模式），图片字节一律在
     * filesDir/slideshows/ 下。Preferences DataStore 每次 edit 会整文件重写，
     * 把图片塞进来会导致改一次间隔就产生几 MB 磁盘写。
     */
    val slideshowConfigsFlow: Flow<Map<String, SlideshowConfig>> = context.dataStore.data.map { prefs ->
        parseSlideshowConfigs(prefs[PreferencesKeys.SLIDESHOW_CONFIGS] ?: "[]")
    }

    suspend fun getSlideshowConfigs(): Map<String, SlideshowConfig> = slideshowConfigsFlow.first()

    suspend fun getSlideshowConfig(songKey: String): SlideshowConfig? =
        slideshowConfigsFlow.first()[songKey]

    /** 保存（新增或覆盖）一首歌的幻灯片配置 */
    suspend fun saveSlideshowConfig(config: SlideshowConfig) {
        context.dataStore.edit { prefs ->
            val current = parseSlideshowConfigs(prefs[PreferencesKeys.SLIDESHOW_CONFIGS] ?: "[]")
            val updated = current + (config.songKey to config.copy(updatedAt = System.currentTimeMillis()))
            prefs[PreferencesKeys.SLIDESHOW_CONFIGS] = serializeSlideshowConfigs(updated)
        }
    }

    suspend fun deleteSlideshowConfig(songKey: String) {
        context.dataStore.edit { prefs ->
            val current = parseSlideshowConfigs(prefs[PreferencesKeys.SLIDESHOW_CONFIGS] ?: "[]")
            prefs[PreferencesKeys.SLIDESHOW_CONFIGS] = serializeSlideshowConfigs(current - songKey)
        }
    }

    /** 歌曲 uri 变化（部分重命名路径会换 uri）时迁移配置 */
    suspend fun migrateSlideshowKey(oldKey: String, newKey: String, newSourceUri: String) {
        if (oldKey == newKey) return
        context.dataStore.edit { prefs ->
            val current = parseSlideshowConfigs(prefs[PreferencesKeys.SLIDESHOW_CONFIGS] ?: "[]")
            val old = current[oldKey] ?: return@edit
            val migrated = old.copy(
                songKey = newKey,
                sourceUri = newSourceUri,
                updatedAt = System.currentTimeMillis()
            )
            prefs[PreferencesKeys.SLIDESHOW_CONFIGS] =
                serializeSlideshowConfigs(current - oldKey + (newKey to migrated))
        }
    }

    // ==================== JSON 序列化/反序列化 ====================

    private fun parseReplacementRules(json: String): List<ReplacementRule> {
        return try {
            val array = JSONArray(json)
            (0 until array.length()).map { i ->
                val obj = array.getJSONObject(i)
                ReplacementRule(
                    id = obj.getString("id"),
                    findText = obj.getString("findText"),
                    replaceWith = obj.getString("replaceWith"),
                    isEnabled = obj.optBoolean("isEnabled", true)
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun serializeReplacementRules(rules: List<ReplacementRule>): String {
        val array = JSONArray()
        rules.forEach { rule ->
            val obj = JSONObject().apply {
                put("id", rule.id)
                put("findText", rule.findText)
                put("replaceWith", rule.replaceWith)
                put("isEnabled", rule.isEnabled)
            }
            array.put(obj)
        }
        return array.toString()
    }

    private fun parseObfuscationMappings(json: String): List<ObfuscationMapping> {
        return try {
            val array = JSONArray(json)
            (0 until array.length()).map { i ->
                val obj = array.getJSONObject(i)
                ObfuscationMapping(
                    obfuscatedName = obj.getString("obfuscatedName"),
                    originalName = obj.getString("originalName"),
                    originalTitle = obj.optString("originalTitle", ""),
                    originalArtist = obj.optString("originalArtist", ""),
                    timestamp = obj.optLong("timestamp", System.currentTimeMillis())
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * 解析幻灯片配置。
     *
     * 与上面两个 parse 方法不同，这里**逐条 try/catch**：一条坏记录只跳过自己，
     * 不会像整体 catch 那样把用户全部歌曲的幻灯片一次性丢光。
     */
    private fun parseSlideshowConfigs(json: String): Map<String, SlideshowConfig> {
        val array = try {
            JSONArray(json)
        } catch (e: Exception) {
            return emptyMap()
        }
        val result = LinkedHashMap<String, SlideshowConfig>()
        for (i in 0 until array.length()) {
            try {
                val obj = array.getJSONObject(i)
                val songKey = obj.getString("songKey")
                val imagesArray = obj.optJSONArray("images") ?: JSONArray()
                val images = ArrayList<SlideshowImage>(imagesArray.length())
                for (j in 0 until imagesArray.length()) {
                    try {
                        val img = imagesArray.getJSONObject(j)
                        images += SlideshowImage(
                            id = img.getString("id"),
                            fileName = img.optString("fileName").takeIf { it.isNotEmpty() },
                            contentUri = img.optString("contentUri").takeIf { it.isNotEmpty() },
                            width = img.optInt("width", 0),
                            height = img.optInt("height", 0),
                            addedAt = img.optLong("addedAt", 0L)
                        )
                    } catch (e: Exception) {
                        // 单张坏记录跳过
                    }
                }
                result[songKey] = SlideshowConfig(
                    songKey = songKey,
                    sourceUri = obj.optString("sourceUri", ""),
                    source = runCatching {
                        SlideshowSource.valueOf(obj.optString("source", SlideshowSource.IMPORTED.name))
                    }.getOrDefault(SlideshowSource.IMPORTED),
                    albumBucketId = obj.optString("albumBucketId").takeIf { it.isNotEmpty() },
                    albumName = obj.optString("albumName").takeIf { it.isNotEmpty() },
                    images = images,
                    timing = runCatching {
                        SlideshowTiming.valueOf(obj.optString("timing", SlideshowTiming.FIXED.name))
                    }.getOrDefault(SlideshowTiming.FIXED),
                    intervalMs = obj.optLong("intervalMs", SlideshowConfig.DEFAULT_INTERVAL_MS),
                    enabled = obj.optBoolean("enabled", true),
                    updatedAt = obj.optLong("updatedAt", 0L)
                )
            } catch (e: Exception) {
                // 单首歌坏记录跳过
            }
        }
        return result
    }

    private fun serializeSlideshowConfigs(map: Map<String, SlideshowConfig>): String {
        val array = JSONArray()
        map.values.forEach { config ->
            val imagesArray = JSONArray()
            config.images.forEach { img ->
                imagesArray.put(JSONObject().apply {
                    put("id", img.id)
                    img.fileName?.let { put("fileName", it) }
                    img.contentUri?.let { put("contentUri", it) }
                    put("width", img.width)
                    put("height", img.height)
                    put("addedAt", img.addedAt)
                })
            }
            array.put(JSONObject().apply {
                put("songKey", config.songKey)
                put("sourceUri", config.sourceUri)
                put("source", config.source.name)
                config.albumBucketId?.let { put("albumBucketId", it) }
                config.albumName?.let { put("albumName", it) }
                put("images", imagesArray)
                put("timing", config.timing.name)
                put("intervalMs", config.intervalMs)
                put("enabled", config.enabled)
                put("updatedAt", config.updatedAt)
            })
        }
        return array.toString()
    }

    private fun serializeObfuscationMappings(mappings: List<ObfuscationMapping>): String {
        val array = JSONArray()
        mappings.forEach { mapping ->
            val obj = JSONObject().apply {
                put("obfuscatedName", mapping.obfuscatedName)
                put("originalName", mapping.originalName)
                put("originalTitle", mapping.originalTitle)
                put("originalArtist", mapping.originalArtist)
                put("timestamp", mapping.timestamp)
            }
            array.put(obj)
        }
        return array.toString()
    }
}
