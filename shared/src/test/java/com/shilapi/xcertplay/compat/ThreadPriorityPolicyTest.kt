package com.shilapi.xcertplay.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadPriorityPolicyTest {
    @Test
    fun rolePrioritiesFollowRealtimeToBackgroundOrdering() {
        assertTrue(ThreadPriorityPolicy.ThreadRole.AUDIO_REALTIME.androidPriority < ThreadPriorityPolicy.ThreadRole.VIDEO_OUTPUT.androidPriority)
        assertEquals(
            ThreadPriorityPolicy.ThreadRole.VIDEO_OUTPUT.androidPriority,
            ThreadPriorityPolicy.ThreadRole.VIDEO_PIPELINE.androidPriority,
        )
        assertTrue(ThreadPriorityPolicy.ThreadRole.VIDEO_PIPELINE.androidPriority < ThreadPriorityPolicy.ThreadRole.CONTROL_SESSION.androidPriority)
        assertTrue(ThreadPriorityPolicy.ThreadRole.CONTROL_SESSION.androidPriority < 0)
        assertTrue(ThreadPriorityPolicy.ThreadRole.BACKGROUND_IO.androidPriority > 0)
    }

    @Test
    fun applyDelegatesPriorityAndSwallowsSetterFailuresSafely() {
        val seen = mutableListOf<Int>()
        assertTrue(ThreadPriorityPolicy.apply(ThreadPriorityPolicy.ThreadRole.VIDEO_PIPELINE) { seen += it })
        assertEquals(listOf(ThreadPriorityPolicy.ThreadRole.VIDEO_PIPELINE.androidPriority), seen)

        assertFalse(ThreadPriorityPolicy.apply(ThreadPriorityPolicy.ThreadRole.BACKGROUND_IO) {
            throw SecurityException("denied")
        })
        assertFalse(ThreadPriorityPolicy.apply(ThreadPriorityPolicy.ThreadRole.CONTROL_SESSION) {
            throw IllegalArgumentException("unsupported")
        })
    }
}
