package com.example.tagger.privatefiles

/** Android/data 文件的粗粒度类型；未知格式仍保留为 [OTHER]，不会被扫描器丢弃。 */
enum class PrivateFileCategory(val displayName: String) {
    AUDIO("音频"),
    IMAGE("图片"),
    VIDEO("视频"),
    DOCUMENT("文档"),
    ARCHIVE("压缩包"),
    OTHER("其他")
}

data class PrivateRemoteEntry(
    val name: String,
    val path: String,
    val size: Long,
    val modifiedAtSeconds: Long,
    val mode: Int,
    val isDirectory: Boolean,
    val isSymbolicLink: Boolean = false,
    val category: PrivateFileCategory = PrivateFileCategory.OTHER
)

data class PrivateScanResult(
    val files: List<PrivateRemoteEntry>,
    val visitedDirectories: Int,
    val skippedDirectories: Int,
    val truncated: Boolean
)

data class PrivateRemoteStat(
    val mode: Int,
    val size: Long,
    val modifiedAtSeconds: Long
) {
    val exists: Boolean get() = mode != 0
    val isRegularFile: Boolean get() = mode and FILE_TYPE_MASK == FILE_TYPE_REGULAR

    private companion object {
        const val FILE_TYPE_MASK = 0xF000
        const val FILE_TYPE_REGULAR = 0x8000
    }
}

data class PrivateExportItemResult(
    val sourcePath: String,
    val destinationName: String?,
    val success: Boolean,
    val message: String
)

data class PrivateExportBatchResult(
    val items: List<PrivateExportItemResult>
) {
    val successCount: Int get() = items.count { it.success }
    val failedCount: Int get() = items.size - successCount
}
