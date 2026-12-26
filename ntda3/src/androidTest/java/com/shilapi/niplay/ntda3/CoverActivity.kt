package com.shilapi.niplay.ntda3

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Opaque full-screen cover used by [OverlayCoverRegressionTest]. It lives in the test
 * package (own process), so it cannot be driven through ActivityScenario; instead it
 * finishes itself after [EXTRA_COVER_MILLIS] and the test observes NiPlay pausing and
 * resuming around that window.
 */
class CoverActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(0xFF112233.toInt())
            addView(TextView(context).apply { text = "bench cover" })
        })
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, coverMillis())
    }

    private fun coverMillis(): Long =
        intent.getLongExtra(EXTRA_COVER_MILLIS, DEFAULT_COVER_MILLIS)

    companion object {
        const val EXTRA_COVER_MILLIS = "cover_millis"
        const val DEFAULT_COVER_MILLIS = 10_000L
    }
}
