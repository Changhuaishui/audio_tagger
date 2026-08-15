package com.example.tagger.privatefiles

import java.util.Locale

/** 先按扩展名分类；没有扩展名或扩展名伪装时可再用文件头补强。 */
object PrivateFileTypeDetector {
    private val audio = setOf(
        "mp3", "flac", "m4a", "m4b", "aac", "ogg", "oga", "opus", "wav", "wave",
        "wma", "ape", "aiff", "aif", "amr", "mid", "midi", "mka", "ac3", "dts"
    )
    private val images = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "tif",
        "tiff", "svg", "ico", "dng", "raw"
    )
    private val videos = setOf(
        "mp4", "mkv", "webm", "mov", "avi", "flv", "wmv", "m4v", "3gp", "3g2",
        "mpeg", "mpg", "ts", "m2ts", "vob", "rm", "rmvb"
    )
    private val documents = setOf(
        "pdf", "txt", "md", "csv", "json", "xml", "html", "htm", "doc", "docx", "xls",
        "xlsx", "ppt", "pptx", "epub", "rtf", "log", "srt", "ass"
    )
    private val archives = setOf(
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz", "apk", "apks", "xapk"
    )

    fun fromName(name: String): PrivateFileCategory {
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (extension) {
            in audio -> PrivateFileCategory.AUDIO
            in images -> PrivateFileCategory.IMAGE
            in videos -> PrivateFileCategory.VIDEO
            in documents -> PrivateFileCategory.DOCUMENT
            in archives -> PrivateFileCategory.ARCHIVE
            else -> PrivateFileCategory.OTHER
        }
    }

    fun detect(name: String, header: ByteArray): PrivateFileCategory {
        val named = fromName(name)
        if (named != PrivateFileCategory.OTHER) return named
        if (header.isEmpty()) return PrivateFileCategory.OTHER

        return when {
            startsWith(header, 0xFF, 0xD8, 0xFF) -> PrivateFileCategory.IMAGE
            startsWithAscii(header, "\u0089PNG\r\n\u001a\n") -> PrivateFileCategory.IMAGE
            startsWithAscii(header, "GIF87a") || startsWithAscii(header, "GIF89a") ->
                PrivateFileCategory.IMAGE
            startsWithAscii(header, "BM") -> PrivateFileCategory.IMAGE
            startsWithAscii(header, "ID3") || startsWithAscii(header, "fLaC") ||
                startsWithAscii(header, "OggS") -> PrivateFileCategory.AUDIO
            startsWith(header, 0xFF, 0xFB) || startsWith(header, 0xFF, 0xF3) ||
                startsWith(header, 0xFF, 0xF2) -> PrivateFileCategory.AUDIO
            isRiff(header, "WAVE") -> PrivateFileCategory.AUDIO
            isRiff(header, "AVI ") -> PrivateFileCategory.VIDEO
            isWebp(header) -> PrivateFileCategory.IMAGE
            isIsoBaseMedia(header) -> classifyIsoBaseMedia(header)
            startsWith(header, 0x1A, 0x45, 0xDF, 0xA3) -> PrivateFileCategory.VIDEO
            startsWithAscii(header, "%PDF-") -> PrivateFileCategory.DOCUMENT
            startsWith(header, 0x50, 0x4B, 0x03, 0x04) ||
                startsWith(header, 0x50, 0x4B, 0x05, 0x06) ||
                startsWith(header, 0x50, 0x4B, 0x07, 0x08) ||
                startsWith(header, 0x52, 0x61, 0x72, 0x21) ||
                startsWith(header, 0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) ->
                PrivateFileCategory.ARCHIVE
            else -> PrivateFileCategory.OTHER
        }
    }

    fun mimeType(entry: PrivateRemoteEntry): String {
        val extension = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (extension) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heif"
            "avif" -> "image/avif"
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "m4a", "m4b" -> "audio/mp4"
            "ogg", "oga", "opus" -> "audio/ogg"
            "wav", "wave" -> "audio/wav"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "pdf" -> "application/pdf"
            "txt", "md", "log" -> "text/plain"
            "zip" -> "application/zip"
            "json" -> "application/json"
            // 无扩展名只能确定大类，不能伪造具体 MIME；通配 MIME 也可能被 DocumentsProvider 拒绝。
            else -> "application/octet-stream"
        }
    }

    private fun isRiff(bytes: ByteArray, kind: String): Boolean =
        startsWithAscii(bytes, "RIFF") && asciiAt(bytes, 8, kind)

    private fun isWebp(bytes: ByteArray): Boolean =
        startsWithAscii(bytes, "RIFF") && asciiAt(bytes, 8, "WEBP")

    private fun isIsoBaseMedia(bytes: ByteArray): Boolean = bytes.size >= 12 && asciiAt(bytes, 4, "ftyp")

    private fun classifyIsoBaseMedia(bytes: ByteArray): PrivateFileCategory {
        val brand = if (bytes.size >= 12) {
            bytes.copyOfRange(8, 12).toString(Charsets.ISO_8859_1)
        } else ""
        return if (brand.startsWith("M4A") || brand.startsWith("M4B")) {
            PrivateFileCategory.AUDIO
        } else if (brand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif", "avis")) {
            PrivateFileCategory.IMAGE
        } else {
            PrivateFileCategory.VIDEO
        }
    }

    private fun startsWithAscii(bytes: ByteArray, prefix: String): Boolean = asciiAt(bytes, 0, prefix)

    private fun asciiAt(bytes: ByteArray, offset: Int, value: String): Boolean {
        val expected = value.toByteArray(Charsets.ISO_8859_1)
        if (offset < 0 || bytes.size < offset + expected.size) return false
        return expected.indices.all { bytes[offset + it] == expected[it] }
    }

    private fun startsWith(bytes: ByteArray, vararg prefix: Int): Boolean {
        if (bytes.size < prefix.size) return false
        return prefix.indices.all { (bytes[it].toInt() and 0xFF) == prefix[it] }
    }
}
