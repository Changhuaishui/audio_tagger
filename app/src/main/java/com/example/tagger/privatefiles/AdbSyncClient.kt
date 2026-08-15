package com.example.tagger.privatefiles

import io.github.muntashirakon.adb.LocalServices
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class AdbTransferDigest(val byteCount: Long, val sha256: String)

/**
 * ADB sync v1 的只读子集：LIST 与 RECV。
 *
 * 此类刻意不实现 SEND、删除、重命名或 shell，因此不能修改 Android/data 源文件。
 */
class AdbSyncClient(private val connection: LocalAdbConnectionManager) {

    fun stat(path: String): PrivateRemoteStat {
        val safePath = PrivatePathPolicy.requireAllowed(path)
        connection.openStream(LocalServices.SYNC).use { stream ->
            val input = stream.openInputStream()
            val output = stream.openOutputStream()
            sendPathRequest(output, ID_STAT, safePath)
            return when (val response = readId(input)) {
                ID_STAT -> PrivateRemoteStat(
                    mode = readUInt32(input).toInt(),
                    size = readUInt32(input),
                    modifiedAtSeconds = readUInt32(input)
                )
                ID_FAIL -> throw IOException(readFailure(input))
                else -> throw IOException("ADB 文件状态响应异常：$response")
            }
        }
    }

    fun list(path: String, maxEntries: Int = 20_000): List<PrivateRemoteEntry> {
        val safePath = PrivatePathPolicy.requireAllowed(path)
        connection.openStream(LocalServices.SYNC).use { stream ->
            val input = stream.openInputStream()
            val output = stream.openOutputStream()
            sendPathRequest(output, ID_LIST, safePath)

            val entries = ArrayList<PrivateRemoteEntry>()
            while (true) {
                when (val response = readId(input)) {
                    ID_DENT -> {
                        val mode = readUInt32(input).toInt()
                        val size = readUInt32(input)
                        val modifiedAt = readUInt32(input)
                        val nameLength = readUInt32(input).toInt()
                        requirePayloadLength(nameLength, MAX_NAME_BYTES, "文件名")
                        val name = readExact(input, nameLength).toString(StandardCharsets.UTF_8)
                        if (name == "." || name == ".." || name.isBlank() || '/' in name || '\u0000' in name) {
                            continue
                        }
                        if (entries.size >= maxEntries) throw IOException("单个目录条目超过安全上限")
                        val fileType = mode and FILE_TYPE_MASK
                        entries += PrivateRemoteEntry(
                            name = name,
                            path = PrivatePathPolicy.child(safePath, name),
                            size = size,
                            modifiedAtSeconds = modifiedAt,
                            mode = mode,
                            isDirectory = fileType == FILE_TYPE_DIRECTORY,
                            isSymbolicLink = fileType == FILE_TYPE_SYMBOLIC_LINK
                        )
                    }
                    ID_DONE -> {
                        // LIST 的 DONE 后仍带一个 uint32；读取它以保持协议边界完整。
                        readUInt32(input)
                        return entries
                    }
                    ID_FAIL -> throw IOException(readFailure(input))
                    else -> throw IOException("ADB 目录响应异常：$response")
                }
            }
        }
    }

    fun readPrefix(path: String, maxBytes: Int = DEFAULT_SNIFF_BYTES): ByteArray {
        require(maxBytes in 1..MAX_SNIFF_BYTES) { "文件头读取长度无效" }
        val safePath = PrivatePathPolicy.requireAllowed(path)
        connection.openStream(LocalServices.SYNC).use { stream ->
            val input = stream.openInputStream()
            val output = stream.openOutputStream()
            sendPathRequest(output, ID_RECV, safePath)
            val result = ByteArrayOutputStream(maxBytes)
            while (result.size() < maxBytes) {
                when (val response = readId(input)) {
                    ID_DATA -> {
                        val length = readUInt32(input).toInt()
                        requirePayloadLength(length, MAX_DATA_BYTES, "文件块")
                        val block = readExact(input, length)
                        result.write(block, 0, minOf(block.size, maxBytes - result.size()))
                    }
                    ID_DONE -> {
                        readUInt32(input)
                        return result.toByteArray()
                    }
                    ID_FAIL -> throw IOException(readFailure(input))
                    else -> throw IOException("ADB 文件响应异常：$response")
                }
            }
            // 达到嗅探长度后关闭当前 sync 流，源文件没有任何写操作。
            return result.toByteArray()
        }
    }

    fun copyFile(
        path: String,
        destination: OutputStream,
        onBytesCopied: (Long) -> Unit = {}
    ): AdbTransferDigest {
        val safePath = PrivatePathPolicy.requireAllowed(path)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        connection.openStream(LocalServices.SYNC).use { stream ->
            val input = stream.openInputStream()
            val output = stream.openOutputStream()
            sendPathRequest(output, ID_RECV, safePath)
            while (true) {
                when (val response = readId(input)) {
                    ID_DATA -> {
                        val length = readUInt32(input).toInt()
                        requirePayloadLength(length, MAX_DATA_BYTES, "文件块")
                        copyExact(input, destination, length, digest) { copied ->
                            total += copied
                            onBytesCopied(total)
                        }
                    }
                    ID_DONE -> {
                        readUInt32(input)
                        destination.flush()
                        return AdbTransferDigest(total, digest.digest().toHex())
                    }
                    ID_FAIL -> throw IOException(readFailure(input))
                    else -> throw IOException("ADB 文件响应异常：$response")
                }
            }
        }
    }

    private fun sendPathRequest(output: OutputStream, id: String, path: String) {
        val pathBytes = path.toByteArray(StandardCharsets.UTF_8)
        requirePayloadLength(pathBytes.size, MAX_PATH_BYTES, "路径")
        output.write(id.toByteArray(StandardCharsets.US_ASCII))
        output.write(littleEndian(pathBytes.size.toLong()))
        output.write(pathBytes)
        output.flush()
    }

    private fun readFailure(input: InputStream): String {
        val length = readUInt32(input).toInt()
        requirePayloadLength(length, MAX_FAILURE_BYTES, "错误消息")
        return readExact(input, length).toString(StandardCharsets.UTF_8)
            .ifBlank { "ADB sync 操作失败" }
    }

    private fun readId(input: InputStream): String =
        readExact(input, 4).toString(StandardCharsets.US_ASCII)

    private fun readUInt32(input: InputStream): Long =
        ByteBuffer.wrap(readExact(input, 4)).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and UINT32_MASK

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bytes, offset, length - offset)
            if (count < 0) throw EOFException("ADB sync 响应提前结束")
            if (count == 0) continue
            offset += count
        }
        return bytes
    }

    private fun copyExact(
        input: InputStream,
        output: OutputStream,
        length: Int,
        digest: MessageDigest,
        onChunk: (Long) -> Unit
    ) {
        val buffer = ByteArray(minOf(COPY_BUFFER_BYTES, length.coerceAtLeast(1)))
        var remaining = length
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (count < 0) throw EOFException("ADB 文件块提前结束")
            if (count == 0) continue
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            remaining -= count
            onChunk(count.toLong())
        }
    }

    private fun requirePayloadLength(length: Int, maximum: Int, label: String) {
        if (length < 0 || length > maximum) throw IOException("$label 长度异常：$length")
    }

    private fun littleEndian(value: Long): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value.toInt()).array()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val ID_LIST = "LIST"
        const val ID_STAT = "STAT"
        const val ID_RECV = "RECV"
        const val ID_DENT = "DENT"
        const val ID_DATA = "DATA"
        const val ID_DONE = "DONE"
        const val ID_FAIL = "FAIL"
        const val FILE_TYPE_MASK = 0xF000
        const val FILE_TYPE_DIRECTORY = 0x4000
        const val FILE_TYPE_SYMBOLIC_LINK = 0xA000
        const val MAX_NAME_BYTES = 64 * 1024
        const val MAX_PATH_BYTES = 1024 * 1024
        const val MAX_DATA_BYTES = 4 * 1024 * 1024
        const val MAX_FAILURE_BYTES = 64 * 1024
        const val COPY_BUFFER_BYTES = 64 * 1024
        const val DEFAULT_SNIFF_BYTES = 4 * 1024
        const val MAX_SNIFF_BYTES = 64 * 1024
        const val UINT32_MASK = 0xFFFF_FFFFL
    }
}
