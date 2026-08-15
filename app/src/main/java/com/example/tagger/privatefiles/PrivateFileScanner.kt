package com.example.tagger.privatefiles

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.util.ArrayDeque

class PrivateFileScanner(private val client: LocalAdbFileClient) {
    suspend fun scan(
        root: String,
        onProgress: (files: Int, directories: Int) -> Unit = { _, _ -> }
    ): PrivateScanResult {
        val safeRoot = PrivatePathPolicy.requireAllowed(root)
        val pending = ArrayDeque<PendingDirectory>()
        pending += PendingDirectory(safeRoot, 0)
        val files = ArrayList<PrivateRemoteEntry>()
        var visitedDirectories = 0
        var skippedDirectories = 0
        var truncated = false

        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            if (visitedDirectories >= MAX_DIRECTORIES || files.size >= MAX_FILES) {
                truncated = true
                break
            }
            val current = pending.removeFirst()
            val children = try {
                client.listChildren(current.path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                skippedDirectories++
                emptyList()
            }
            visitedDirectories++

            for (entry in children) {
                currentCoroutineContext().ensureActive()
                if (entry.isSymbolicLink) continue
                if (entry.isDirectory) {
                    if (current.depth < MAX_DEPTH && pending.size < MAX_DIRECTORIES) {
                        pending += PendingDirectory(entry.path, current.depth + 1)
                    } else {
                        truncated = true
                    }
                    continue
                }
                if (files.size >= MAX_FILES) {
                    truncated = true
                    break
                }
                val namedCategory = PrivateFileTypeDetector.fromName(entry.name)
                val category = if (namedCategory != PrivateFileCategory.OTHER) {
                    namedCategory
                } else {
                    val header = try {
                        client.readPrefix(entry.path, SNIFF_BYTES)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        ByteArray(0)
                    }
                    PrivateFileTypeDetector.detect(entry.name, header)
                }
                files += entry.copy(category = category)
            }
            onProgress(files.size, visitedDirectories)
        }

        return PrivateScanResult(
            files = files.sortedWith(
                compareByDescending<PrivateRemoteEntry> { it.modifiedAtSeconds }
                    .thenByDescending { it.name.lowercase() }
            ),
            visitedDirectories = visitedDirectories,
            skippedDirectories = skippedDirectories,
            truncated = truncated
        )
    }

    private data class PendingDirectory(val path: String, val depth: Int)

    private companion object {
        const val MAX_FILES = 20_000
        const val MAX_DIRECTORIES = 4_000
        const val MAX_DEPTH = 24
        const val SNIFF_BYTES = 4 * 1024
    }
}
