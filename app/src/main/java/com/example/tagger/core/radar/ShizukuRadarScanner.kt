package com.example.tagger.core.radar

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.util.Log
import com.example.tagger.model.ScannedAudioItem
import com.example.tagger.shizuku.RemoteFileEntry
import com.example.tagger.shizuku.ShizukuFileClient
import com.example.tagger.shizuku.ShizukuFileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** 使用 Shizuku 分页遍历 Telegram 私有目录，并生成现有雷达可导入的结果。 */
class ShizukuRadarScanner(private val context: Context) {

    data class Budget(
        val maxAudioFiles: Int = 3_000,
        val maxEntries: Int = 20_000,
        val maxDirectories: Int = 2_000,
        val maxDepth: Int = 32,
        val maxUnknownFormatProbes: Int = 200,
        val timeoutMillis: Long = 30_000L
    )

    data class Result(
        val items: List<ScannedAudioItem>,
        val visitedEntries: Int,
        val visitedDirectories: Int,
        val skippedDirectories: Int,
        val truncated: Boolean
    )

    private data class PendingDirectory(val relativePath: String, val depth: Int)

    suspend fun scan(budget: Budget = Budget()): Result = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        val queue = ArrayDeque<PendingDirectory>()
        val visited = mutableSetOf<String>()
        val items = mutableListOf<ScannedAudioItem>()
        queue.add(PendingDirectory(relativePath = "", depth = 0))

        var visitedEntries = 0
        var visitedDirectories = 0
        var skippedDirectories = 0
        var unknownFormatProbes = 0
        var truncated = false

        scanLoop@ while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            if (SystemClock.elapsedRealtime() - startedAt >= budget.timeoutMillis ||
                visitedEntries >= budget.maxEntries ||
                visitedDirectories >= budget.maxDirectories ||
                items.size >= budget.maxAudioFiles
            ) {
                truncated = true
                break
            }

            val pending = queue.removeFirst()
            if (!visited.add(pending.relativePath)) continue
            visitedDirectories++

            var offset = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val page = try {
                    ShizukuFileClient.listChildren(pending.relativePath, offset, PAGE_SIZE)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    skippedDirectories++
                    Log.w(TAG, "跳过无法读取的 Shizuku 目录：${pending.relativePath}", e)
                    break
                }
                if (page.isEmpty()) break

                for (entry in page) {
                    currentCoroutineContext().ensureActive()
                    visitedEntries++
                    if (visitedEntries > budget.maxEntries || items.size >= budget.maxAudioFiles) {
                        truncated = true
                        break@scanLoop
                    }

                    if (entry.isDirectory) {
                        if (pending.depth < budget.maxDepth) {
                            queue.add(PendingDirectory(entry.relativePath, pending.depth + 1))
                        } else {
                            skippedDirectories++
                            truncated = true
                        }
                        continue
                    }

                    val knownAudio = isKnownAudioName(entry.name)
                    if (!knownAudio) {
                        if (unknownFormatProbes >= budget.maxUnknownFormatProbes) continue
                        unknownFormatProbes++
                    }
                    val item = readAudioItem(entry, keepWhenMetadataFails = knownAudio) ?: continue
                    if (item.duration in 1..30_000) continue
                    items += item
                }

                offset += page.size
                if (page.size < PAGE_SIZE) break
                if (SystemClock.elapsedRealtime() - startedAt >= budget.timeoutMillis) {
                    truncated = true
                    break@scanLoop
                }
            }
        }

        Result(
            items = items,
            visitedEntries = visitedEntries,
            visitedDirectories = visitedDirectories,
            skippedDirectories = skippedDirectories,
            truncated = truncated
        )
    }

    private fun readAudioItem(
        entry: RemoteFileEntry,
        keepWhenMetadataFails: Boolean
    ): ScannedAudioItem? {
        val uri = ShizukuFileProvider.uriFor(entry.relativePath)
        var duration = 0L
        var artist: String? = null
        var album: String? = null
        try {
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(context, uri)
                duration = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L
                artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            }
        } catch (e: Exception) {
            Log.w(TAG, "无法读取 Shizuku 文件的音频元数据：${entry.relativePath}", e)
            if (!keepWhenMetadataFails) return null
        }

        return ScannedAudioItem(
            uri = uri,
            displayName = entry.name.ifBlank { "未知文件" },
            artist = artist,
            album = album,
            duration = duration,
            size = entry.size,
            path = uri.toString()
        )
    }

    private fun isKnownAudioName(name: String): Boolean {
        val extension = name.substringAfterLast('.', "").lowercase()
        return extension in AUDIO_EXTENSIONS
    }

    companion object {
        private const val TAG = "ShizukuRadarScanner"
        private const val PAGE_SIZE = 200
        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "flac", "m4a", "mp4a", "aac", "ogg", "oga", "opus",
            "wav", "wma", "mka", "ape", "aiff"
        )
    }
}
