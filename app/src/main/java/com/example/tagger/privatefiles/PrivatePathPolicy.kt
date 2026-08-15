package com.example.tagger.privatefiles

/**
 * 把本地 ADB 文件能力限制在共享存储的 Android/data 树内。
 *
 * 路径只能来自本对象校验后的绝对路径；扫描器还会跳过符号链接，避免越界读取。
 */
object PrivatePathPolicy {
    const val ROOT = "/storage/emulated/0/Android/data"

    fun requireAllowed(path: String): String {
        require(path.isNotBlank()) { "目录不能为空" }
        require('\u0000' !in path) { "目录包含非法字符" }
        require(path.startsWith('/')) { "必须使用绝对路径" }

        val normalizedParts = mutableListOf<String>()
        path.split('/').forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> throw IllegalArgumentException("不允许使用上级目录")
                else -> normalizedParts += part
            }
        }
        val normalized = "/" + normalizedParts.joinToString("/")
        require(normalized == ROOT || normalized.startsWith("$ROOT/")) {
            "只允许访问 Android/data 目录"
        }
        return normalized
    }

    fun child(parent: String, name: String): String {
        val safeParent = requireAllowed(parent)
        require(name.isNotBlank() && name != "." && name != "..") { "文件名无效" }
        require('/' !in name && '\u0000' !in name) { "文件名包含非法字符" }
        return requireAllowed("$safeParent/$name")
    }

    fun parent(path: String): String? {
        val safe = requireAllowed(path)
        if (safe == ROOT) return null
        return safe.substringBeforeLast('/').let(::requireAllowed)
    }
}
