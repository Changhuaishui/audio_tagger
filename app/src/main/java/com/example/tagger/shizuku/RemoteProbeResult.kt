package com.example.tagger.shizuku

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** Shizuku UserService 对目标目录执行的真实能力探测结果。 */
@Parcelize
data class RemoteProbeResult(
    val code: Int,
    val message: String,
    val uid: Int,
    val entryCount: Int,
    val canRead: Boolean,
    val canWrite: Boolean
) : Parcelable {
    companion object {
        const val CODE_READY = 0
        const val CODE_MISSING = 1
        const val CODE_DENIED = 2
        const val CODE_ERROR = 3
    }
}
