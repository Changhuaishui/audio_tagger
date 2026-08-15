package com.example.tagger.shizuku

import java.io.File

/**
 * Shizuku 进程的最小权限边界：只允许访问 Telegram 的公开外部私有目录。
 * 所有传给 UserService 的路径都必须是相对路径，并再次经过 canonical 校验。
 */
object TelegramPathPolicy {
    const val ROOT_PATH =
        "/storage/emulated/0/Android/data/org.telegram.messenger/files/Telegram"

    val root: File
        get() = File(ROOT_PATH)

    fun resolve(relativePath: String): File = resolve(root, relativePath)

    fun resolve(rootDirectory: File, relativePath: String): File {
        require('\u0000' !in relativePath) { "路径包含非法字符" }
        require(!File(relativePath).isAbsolute) { "不允许绝对路径" }

        val canonicalRoot = rootDirectory.canonicalFile
        val candidate = if (relativePath.isBlank()) {
            canonicalRoot
        } else {
            File(canonicalRoot, relativePath).canonicalFile
        }
        val rootPrefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separator
        require(candidate == canonicalRoot || candidate.path.startsWith(rootPrefix)) {
            "路径越过 Telegram 授权目录"
        }
        return candidate
    }

    fun relativePath(file: File): String = relativePath(root, file)

    fun relativePath(rootDirectory: File, file: File): String {
        val canonicalRoot = rootDirectory.canonicalFile
        val canonicalFile = file.canonicalFile
        resolve(canonicalRoot, canonicalFile.relativeTo(canonicalRoot).path)
        return canonicalFile.relativeTo(canonicalRoot).path
            .replace(File.separatorChar, '/')
            .takeUnless { it == "." }
            .orEmpty()
    }

    fun requireSafeLeafName(name: String) {
        require(name.isNotBlank()) { "文件名不能为空" }
        require(name != "." && name != "..") { "文件名非法" }
        require('/' !in name && '\\' !in name && '\u0000' !in name) { "文件名不能包含路径字符" }
    }
}
