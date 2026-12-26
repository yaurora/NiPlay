package com.diplay.maphost

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle

/** Selects the embedding API supported by this Android version. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = if (Build.VERSION.SDK_INT >= 30) ModernMapHostActivity::class.java else Ntda3MapHostActivity::class.java
        startActivity(Intent(this, target))
        finish()
    }
}
