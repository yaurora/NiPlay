package com.shilapi.xcertplay.compat

import android.os.Process

/** Centralized thread-priority roles for CarPlay media, control, and background observers. */
object ThreadPriorityPolicy {
    enum class ThreadRole(val androidPriority: Int) {
        AUDIO_REALTIME(Process.THREAD_PRIORITY_AUDIO),
        VIDEO_OUTPUT(Process.THREAD_PRIORITY_DISPLAY),
        VIDEO_PIPELINE(Process.THREAD_PRIORITY_DISPLAY),
        CONTROL_SESSION(Process.THREAD_PRIORITY_FOREGROUND),
        BACKGROUND_IO(Process.THREAD_PRIORITY_BACKGROUND),
    }

    fun apply(
        role: ThreadRole,
        setter: (Int) -> Unit = Process::setThreadPriority,
    ): Boolean = runCatching { setter(role.androidPriority) }.isSuccess
}
