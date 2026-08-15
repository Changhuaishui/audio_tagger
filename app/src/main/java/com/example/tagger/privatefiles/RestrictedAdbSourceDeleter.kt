package com.example.tagger.privatefiles

import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * “移动”专用的最小删除器。
 *
 * 只删除路径策略范围内、仍与用户选择时大小和修改时间一致的普通文件；不接受目录、
 * 通配符或任意命令。调用方还必须先完成目标副本回读校验并取得用户二次确认。
 */
class RestrictedAdbSourceDeleter(
    private val connection: LocalAdbConnectionManager,
    private val sync: AdbSyncClient
) {
    fun deleteUnchangedRegularFile(entry: PrivateRemoteEntry) {
        val safePath = PrivatePathPolicy.requireAllowed(entry.path)
        require(!entry.isDirectory && !entry.isSymbolicLink) { "只允许删除已选择的普通文件" }
        require(safePath != PrivatePathPolicy.ROOT) { "不允许删除根目录" }
        require(safePath.none { it.code in 1..31 || it.code == 127 }) { "文件路径包含不支持的控制字符" }

        val before = sync.stat(safePath)
        check(before.exists && before.isRegularFile) { "源文件已不存在或不是普通文件" }
        check(before.size == entry.size && before.modifiedAtSeconds == entry.modifiedAtSeconds) {
            "源文件在复制后发生变化，已保留原文件"
        }

        val marker = "__AUDIOTAGGER_DELETE_${UUID.randomUUID()}__"
        val command = buildDeleteCommand(safePath, marker)
        val output = connection.openStream("shell:$command").use { stream ->
            readLimited(stream.openInputStream(), MAX_SHELL_OUTPUT_BYTES)
        }
        val exitCode = parseExitCode(output, marker)
        if (exitCode != 0) throw IOException("源文件删除失败（退出码 $exitCode）")

        val parent = requireNotNull(PrivatePathPolicy.parent(safePath)) { "源文件父目录无效" }
        val stillExists = sync.list(parent).any { it.name == entry.name }
        if (stillExists) throw IOException("删除命令完成，但源文件仍存在")
    }

    companion object {
        internal fun buildDeleteCommand(path: String, marker: String): String =
            "rm -- ${shellQuote(path)}; rc=\$?; printf '\\n%s:%s\\n' '$marker' \"\$rc\""

        internal fun shellQuote(value: String): String =
            "'" + value.replace("'", "'\"'\"'") + "'"

        internal fun parseExitCode(output: String, marker: String): Int {
            val line = output.lineSequence().lastOrNull { it.startsWith("$marker:") }
                ?: throw IOException("无法确认源文件删除结果")
            return line.substringAfter(':').trim().toIntOrNull()
                ?: throw IOException("源文件删除结果无效")
        }

        private fun readLimited(input: InputStream, maximum: Int): String {
            val bytes = ArrayList<Byte>()
            val buffer = ByteArray(1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (bytes.size + count > maximum) throw IOException("删除命令输出异常")
                repeat(count) { bytes += buffer[it] }
            }
            return bytes.toByteArray().toString(StandardCharsets.UTF_8)
        }

        private const val MAX_SHELL_OUTPUT_BYTES = 64 * 1024
    }
}
