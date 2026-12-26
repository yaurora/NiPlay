package com.diplay.maphost

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/** The NTDA3 sample supplies frames when NiPlay binds its exported map service. */
class Ntda3MapHostActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "NiPlay map host is ready. Open NiPlay to attach the external map."
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(20, 24, 32))
        })
    }
}
