package com.example.tagger.shizuku

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.example.tagger.BuildConfig

/**
 * 把 Shizuku UserService 返回的文件描述符包装成应用内部 content URI，
 * 让现有 TagEditor 的 ContentResolver 读写流程可以原样复用。
 */
class ShizukuFileProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        context?.let(ShizukuFileClient::initialize)
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val entry = ShizukuFileClient.statBlocking(relativePath(uri))
        val columns = projection?.toList().orEmpty().ifEmpty {
            listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, "mime_type", "last_modified")
        }
        return MatrixCursor(columns.toTypedArray(), 1).apply {
            addRow(columns.map { column ->
                when (column) {
                    OpenableColumns.DISPLAY_NAME -> entry.name
                    OpenableColumns.SIZE -> entry.size
                    "mime_type" -> mimeTypeForName(entry.name)
                    "last_modified" -> entry.lastModified
                    else -> null
                }
            })
        }
    }

    override fun getType(uri: Uri): String {
        val name = runCatching { ShizukuFileClient.statBlocking(relativePath(uri)).name }
            .getOrElse { relativePath(uri).substringAfterLast('/') }
        return mimeTypeForName(name)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val remoteMode = when {
            mode == "r" -> ShizukuFileService.MODE_READ
            'w' in mode && 't' in mode -> ShizukuFileService.MODE_WRITE_TRUNCATE
            'w' in mode -> ShizukuFileService.MODE_READ_WRITE
            else -> throw IllegalArgumentException("不支持的文件打开模式：$mode")
        }
        return ShizukuFileClient.openFileBlocking(relativePath(uri), remoteMode)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        throw UnsupportedOperationException("私有目录桥不支持创建任意文件")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw UnsupportedOperationException("私有目录桥不支持删除文件")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int {
        throw UnsupportedOperationException("请使用受限重命名接口")
    }

    companion object {
        val AUTHORITY: String = "${BuildConfig.APPLICATION_ID}.shizuku.files"

        fun isShizukuUri(uri: Uri): Boolean = uri.scheme == "content" && uri.authority == AUTHORITY

        fun uriFor(relativePath: String): Uri {
            validateRelativePath(relativePath)
            return Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("file")
                .appendQueryParameter("path", relativePath)
                .build()
        }

        fun relativePath(uri: Uri): String {
            require(isShizukuUri(uri)) { "不是 AudioTagger Shizuku URI：$uri" }
            val relativePath = uri.getQueryParameter("path")
                ?: throw IllegalArgumentException("Shizuku URI 缺少 path 参数")
            validateRelativePath(relativePath)
            return relativePath
        }

        fun rename(uri: Uri, newName: String): Uri {
            val newRelativePath = ShizukuFileClient.renameFileBlocking(relativePath(uri), newName)
            return uriFor(newRelativePath)
        }

        private fun validateRelativePath(relativePath: String) {
            require(relativePath.isNotBlank()) { "文件相对路径不能为空" }
            require('\u0000' !in relativePath) { "路径包含非法字符" }
            require(!relativePath.startsWith('/')) { "不允许绝对路径" }
            require(relativePath.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
                "路径包含非法片段"
            }
        }

        private fun mimeTypeForName(name: String): String {
            val extension = name.substringAfterLast('.', "").lowercase()
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                ?: when (extension) {
                    "flac" -> "audio/flac"
                    "ogg", "oga", "opus" -> "audio/ogg"
                    "m4a", "mp4a" -> "audio/mp4"
                    "wav" -> "audio/wav"
                    else -> "application/octet-stream"
                }
        }
    }
}
