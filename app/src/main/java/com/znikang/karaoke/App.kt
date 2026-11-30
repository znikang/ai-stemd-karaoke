package com.znikang.karaoke

import android.app.Application

/** Holds the native engine for the whole process: the screen and the separation service share it. */
class App : Application() {
    val native: Long by lazy { NativeBridge.create() }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
