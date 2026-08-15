package com.example.tagger.privatefiles

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.coroutineContext

/**
 * 只向用户选定的 SAF 目录创建副本：临时文件 -> SHA-256 校验 -> 原子改名。
 * 不覆盖同名文件，也没有删除 ADB 源文件的代码路径。
 */
class SafPrivateFileExporter(
    context: Context,
    private val client: LocalAdbFileClient
) {
    private val resolver = context.applicationContext.contentResolver

    suspend fun export(
        entries: List<PrivateRemoteEntry>,
        destinationTree: Uri,
        onProgress: (completed: Int, total: Int, currentName: String, currentBytes: Long) -> Unit =
            { _, _, _, _ -> }
    ): PrivateExportBatchResult = withContext(Dispatchers.IO) {
        require(DocumentsContract.isTreeUri(destinationTree)) { "目标必须是系统目录授权" }
        val parentDocument = DocumentsContract.buildDocumentUriUsingTree(
            destinationTree,
            DocumentsContract.getTreeDocumentId(destinationTree)
        )
        val occupiedNames = queryChildNames(destinationTree).toMutableSet()
        val results = ArrayList<PrivateExportItemResult>(entries.size)

        entries.forEachIndexed { index, entry ->
            coroutineContext.ensureActive()
            val activeContext = coroutineContext
            val result = exportOne(
                entry = entry,
                parentDocument = parentDocument,
                occupiedNames = occupiedNames,
                onBytesCopied = { bytes ->
                    activeContext.ensureActive()
                    onProgress(index, entries.size, entry.name, bytes)
                }
            )
            results += result
            if (result.success && result.destinationName != null) {
                occupiedNames += result.destinationName.lowercase(Locale.ROOT)
            }
            onProgress(index + 1, entries.size, entry.name, 0L)
        }
        PrivateExportBatchResult(results)
    }

    private suspend fun exportOne(
        entry: PrivateRemoteEntry,
        parentDocument: Uri,
        occupiedNames: Set<String>,
        onBytesCopied: (Long) -> Unit
    ): PrivateExportItemResult {
        val finalName = nextAvailableName(entry.name.ifBlank { "未命名文件" }, occupiedNames)
        var temporaryUri: Uri? = null
        return try {
            val tempName = ".audiotagger_${UUID.randomUUID()}.part"
            temporaryUri = DocumentsContract.createDocument(
                resolver,
                parentDocument,
                PrivateFileTypeDetector.mimeType(entry),
                tempName
            ) ?: throw IOException("目标目录拒绝创建临时文件")

            val sourceDigest = resolver.openOutputStream(temporaryUri, "w")?.use { output ->
                client.copyFile(entry.path, output, onBytesCopied)
            } ?: throw IOException("无法写入目标临时文件")

            val destinationDigest = hashDocument(temporaryUri)
            if (sourceDigest.byteCount != destinationDigest.byteCount ||
                sourceDigest.sha256 != destinationDigest.sha256
            ) {
                throw IOException("复制校验失败，未生成最终文件")
            }

            DocumentsContract.renameDocument(resolver, temporaryUri, finalName)
                ?: throw IOException("目标目录不支持安全改名")
            temporaryUri = null
            PrivateExportItemResult(
                sourcePath = entry.path,
                destinationName = finalName,
                success = true,
                message = "已复制并校验"
            )
        } catch (e: CancellationException) {
            temporaryUri?.let(::deleteOwnTemporaryDocument)
            throw e
        } catch (e: Exception) {
            temporaryUri?.let(::deleteOwnTemporaryDocument)
            PrivateExportItemResult(
                sourcePath = entry.path,
                destinationName = null,
                success = false,
                message = e.message ?: "复制失败"
            )
        }
    }

    private suspend fun hashDocument(uri: Uri): AdbTransferDigest {
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        resolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                digest.update(buffer, 0, read)
                count += read
            }
        } ?: throw IOException("无法回读目标临时文件")
        return AdbTransferDigest(count, digest.digest().joinToString("") { "%02x".format(it) })
    }

    private fun queryChildNames(treeUri: Uri): Set<String> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        val names = mutableSetOf<String>()
        resolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (cursor.moveToNext()) {
                if (nameIndex >= 0) cursor.getString(nameIndex)?.let {
                    names += it.lowercase(Locale.ROOT)
                }
            }
        }
        return names
    }

    private fun deleteOwnTemporaryDocument(uri: Uri) {
        // 只删除本次 createDocument 返回的精确临时 URI；永不按路径、目录或通配符删除。
        runCatching { DocumentsContract.deleteDocument(resolver, uri) }
    }

    companion object {
        fun nextAvailableName(requested: String, occupiedLowercaseNames: Set<String>): String {
            val clean = requested.replace('/', '_').replace('\u0000', '_').ifBlank { "未命名文件" }
            if (clean.lowercase(Locale.ROOT) !in occupiedLowercaseNames) return clean
            val dot = clean.lastIndexOf('.')
            val hasExtension = dot > 0 && dot < clean.lastIndex
            val stem = if (hasExtension) clean.substring(0, dot) else clean
            val extension = if (hasExtension) clean.substring(dot) else ""
            var index = 1
            while (true) {
                val candidate = "$stem ($index)$extension"
                if (candidate.lowercase(Locale.ROOT) !in occupiedLowercaseNames) return candidate
                index++
            }
        }
    }
}
