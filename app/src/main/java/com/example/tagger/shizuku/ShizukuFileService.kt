package com.example.tagger.shizuku

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import androidx.annotation.Keep
import java.io.File
import java.io.FileNotFoundException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import kotlin.system.exitProcess

/**
 * 运行在 Shizuku shell/root 身份下的最小文件服务。
 * 不提供通用命令执行，只允许访问 [TelegramPathPolicy.ROOT_PATH] 内的文件。
 */
@Keep
class ShizukuFileService : IPrivateFileService.Stub {

    constructor() : super() {
        Log.i(TAG, "UserService 已创建，uid=${Os.getuid()}")
    }

    @Keep
    constructor(context: Context) : super() {
        Log.i(TAG, "UserService 已使用 Context 创建，uid=${Os.getuid()}, package=${context.packageName}")
    }

    override fun probe(verifyWrite: Boolean): RemoteProbeResult {
        val root = TelegramPathPolicy.root
        val uid = Os.getuid()
        if (!root.exists() || !root.isDirectory) {
            return RemoteProbeResult(
                code = RemoteProbeResult.CODE_MISSING,
                message = "Telegram 目录不存在：${root.path}",
                uid = uid,
                entryCount = 0,
                canRead = false,
                canWrite = false
            )
        }

        val children = try {
            root.listFiles() ?: return RemoteProbeResult(
                code = RemoteProbeResult.CODE_DENIED,
                message = "系统拒绝列出 Telegram 目录",
                uid = uid,
                entryCount = 0,
                canRead = false,
                canWrite = false
            )
        } catch (e: SecurityException) {
            return RemoteProbeResult(
                code = RemoteProbeResult.CODE_DENIED,
                message = "系统拒绝读取 Telegram 目录：${e.message.orEmpty()}",
                uid = uid,
                entryCount = 0,
                canRead = false,
                canWrite = false
            )
        }

        if (!canOpenSampleFile(root)) {
            return RemoteProbeResult(
                code = RemoteProbeResult.CODE_DENIED,
                message = "目录可以列出，但系统拒绝打开其中的文件",
                uid = uid,
                entryCount = children.size,
                canRead = false,
                canWrite = false
            )
        }

        val canWrite = if (verifyWrite) runWriteProbe(root) else false
        val detail = if (verifyWrite) {
            if (canWrite) "目录读写探针通过" else "目录可读，但临时写入探针失败"
        } else {
            "目录读取探针通过，尚未执行临时写入测试"
        }
        return RemoteProbeResult(
            code = RemoteProbeResult.CODE_READY,
            message = detail,
            uid = uid,
            entryCount = children.size,
            canRead = true,
            canWrite = canWrite
        )
    }

    override fun stat(relativePath: String): RemoteFileEntry {
        val file = TelegramPathPolicy.resolve(relativePath)
        if (!file.exists()) throw FileNotFoundException("文件不存在：$relativePath")
        if (Files.isSymbolicLink(file.toPath())) {
            throw SecurityException("不允许访问符号链接：$relativePath")
        }
        return file.toRemoteEntry()
    }

    override fun listChildren(relativePath: String, offset: Int, limit: Int): List<RemoteFileEntry> {
        val directory = TelegramPathPolicy.resolve(relativePath)
        if (!directory.exists()) throw FileNotFoundException("目录不存在：$relativePath")
        require(directory.isDirectory) { "目标不是目录：$relativePath" }

        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, MAX_PAGE_SIZE)
        val children = directory.listFiles() ?: throw SecurityException("无法读取目录：$relativePath")
        return children.asSequence()
            .filterNot { Files.isSymbolicLink(it.toPath()) }
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
            .mapNotNull { child ->
                runCatching { child.toRemoteEntry() }
                    .onFailure { Log.w(TAG, "跳过无法读取的目录项：${child.path}", it) }
                    .getOrNull()
            }
            // offset 必须基于“可返回条目”，否则某个坏条目会让客户端误判为最后一页。
            .drop(safeOffset)
            .take(safeLimit)
            .toList()
    }

    override fun openFile(relativePath: String, mode: Int): ParcelFileDescriptor {
        val file = TelegramPathPolicy.resolve(relativePath)
        if (!file.exists()) throw FileNotFoundException("文件不存在：$relativePath")
        require(file.isFile) { "目标不是文件：$relativePath" }

        val parcelMode = when (mode) {
            MODE_READ -> ParcelFileDescriptor.MODE_READ_ONLY
            MODE_WRITE_TRUNCATE -> ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_TRUNCATE
            MODE_READ_WRITE -> ParcelFileDescriptor.MODE_READ_WRITE
            else -> throw IllegalArgumentException("不支持的打开模式：$mode")
        }
        return ParcelFileDescriptor.open(file, parcelMode)
    }

    override fun renameFile(relativePath: String, newName: String): String {
        TelegramPathPolicy.requireSafeLeafName(newName)
        val source = TelegramPathPolicy.resolve(relativePath)
        if (!source.exists()) throw FileNotFoundException("文件不存在：$relativePath")
        val parent = source.parentFile ?: throw IllegalStateException("无法获取父目录")
        val parentRelativePath = TelegramPathPolicy.relativePath(parent).trimEnd('/')
        val targetRelativePath = if (parentRelativePath.isEmpty()) {
            newName
        } else {
            "$parentRelativePath/$newName"
        }
        val target = TelegramPathPolicy.resolve(targetRelativePath)
        if (target.exists()) throw IllegalStateException("目标文件已存在：$newName")
        if (!source.renameTo(target)) throw IllegalStateException("系统拒绝重命名文件")
        return TelegramPathPolicy.relativePath(target)
    }

    override fun destroy() {
        Log.i(TAG, "销毁 Shizuku UserService")
        exitProcess(0)
    }

    private fun File.toRemoteEntry(): RemoteFileEntry {
        val canonical = TelegramPathPolicy.resolve(TelegramPathPolicy.relativePath(this))
        return RemoteFileEntry(
            relativePath = TelegramPathPolicy.relativePath(canonical),
            name = canonical.name.ifBlank { "Telegram" },
            isDirectory = canonical.isDirectory,
            size = if (canonical.isFile) canonical.length() else 0L,
            lastModified = canonical.lastModified()
        )
    }

    private fun runWriteProbe(root: File): Boolean {
        var source: File? = null
        var renamed: File? = null
        return try {
            // createTempFile 以 CREATE_NEW 语义创建，避免覆盖目录中任何已有用户文件。
            val created = File.createTempFile(".audiotagger_probe_", ".tmp", root)
            source = created
            val renameTarget = File(root, "${created.name}.renamed")
            renamed = renameTarget
            if (renameTarget.exists()) return false

            FileOutputStream(created, false).use { output ->
                output.write(PROBE_BYTES)
                output.fd.sync()
            }
            if (!created.renameTo(renameTarget)) return false
            renameTarget.readBytes().contentEquals(PROBE_BYTES)
        } catch (e: Exception) {
            Log.w(TAG, "Telegram 目录临时写入探针失败", e)
            false
        } finally {
            source?.let { runCatching { it.delete() } }
            renamed?.let { runCatching { it.delete() } }
        }
    }

    /** 在有限范围内找到一个普通文件并读取首字节，避免把“能列目录”误判为“能导入”。 */
    private fun canOpenSampleFile(root: File): Boolean {
        val queue = ArrayDeque<File>()
        val fallbackFiles = mutableListOf<File>()
        queue.add(root)
        var visitedDirectories = 0
        var visitedEntries = 0
        while (queue.isNotEmpty() &&
            visitedDirectories < PROBE_MAX_DIRECTORIES &&
            visitedEntries < PROBE_MAX_ENTRIES
        ) {
            val directory = queue.removeFirst()
            visitedDirectories++
            val children = directory.listFiles() ?: return false
            for (child in children) {
                visitedEntries++
                if (Files.isSymbolicLink(child.toPath())) continue
                when {
                    child.isDirectory -> queue.add(child)
                    child.isFile && isAudioName(child.name) -> return canReadFirstByte(child)
                    child.isFile && fallbackFiles.size < 8 -> fallbackFiles += child
                }
                if (visitedEntries >= PROBE_MAX_ENTRIES) break
            }
        }
        val sample = fallbackFiles.firstOrNull() ?: return true
        return canReadFirstByte(sample)
    }

    private fun canReadFirstByte(file: File): Boolean {
        return try {
            FileInputStream(file).use { input ->
                input.read()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "目录探针无法打开样本文件：${file.path}", e)
            false
        }
    }

    private fun isAudioName(name: String): Boolean {
        return name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS
    }

    companion object {
        private const val TAG = "ShizukuFileService"
        private const val MAX_PAGE_SIZE = 200
        private const val PROBE_MAX_DIRECTORIES = 64
        private const val PROBE_MAX_ENTRIES = 2_000

        const val MODE_READ = 0
        const val MODE_WRITE_TRUNCATE = 1
        const val MODE_READ_WRITE = 2

        private val PROBE_BYTES = "AudioTagger probe".toByteArray(Charsets.UTF_8)
        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "flac", "m4a", "mp4a", "aac", "ogg", "oga", "opus",
            "wav", "wma", "mka", "ape", "aiff"
        )
    }
}
