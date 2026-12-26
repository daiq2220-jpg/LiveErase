package com.liveerase.app

import android.app.Application
import android.util.Log
import org.opencv.android.OpenCVLoader

class LiveEraseApp : Application() {

    companion object {
        private const val TAG = "LiveEraseApp"
        @Volatile
        var isOpenCvReady: Boolean = false
            private set
    }

    override fun onCreate() {
        super.onCreate()
        isOpenCvReady = try {
            OpenCVLoader.initLocal()
        } catch (e: Throwable) {
            Log.w(TAG, "OpenCV native init failed, falling back to pure-Kotlin inpainter", e)
            false
        }
        Log.i(TAG, "OpenCV ready: $isOpenCvReady")
    }
}
