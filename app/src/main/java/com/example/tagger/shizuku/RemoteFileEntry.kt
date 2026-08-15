package com.example.tagger.shizuku

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** 通过 Binder 分页返回的私有目录条目。路径始终相对于 Telegram 根目录。 */
@Parcelize
data class RemoteFileEntry(
    val relativePath: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long
) : Parcelable
