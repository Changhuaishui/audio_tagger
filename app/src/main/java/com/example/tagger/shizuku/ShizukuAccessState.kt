package com.example.tagger.shizuku

/** 雷达界面可直接展示的 Shizuku 访问状态。 */
sealed interface ShizukuAccessState {
    data object Checking : ShizukuAccessState
    data object NotRunning : ShizukuAccessState
    data object PermissionRequired : ShizukuAccessState
    data object PermissionDenied : ShizukuAccessState
    data object Connecting : ShizukuAccessState
    data object TargetMissing : ShizukuAccessState

    data class Ready(
        val uid: Int,
        val canWrite: Boolean,
        val entryCount: Int,
        val detail: String
    ) : ShizukuAccessState

    data class Unavailable(val reason: String) : ShizukuAccessState
}
