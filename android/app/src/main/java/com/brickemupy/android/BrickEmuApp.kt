package com.brickemupy.android

import android.app.Application
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform

class BrickEmuApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(this))
        }
        com.brickemupy.android.wearsync.NetworkMirrorServer.start(this)
    }
}
