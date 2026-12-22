package it.frafol.camera

import android.app.Application

class CameraApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.startSession(this)
        UpdateCheckWorker.configure(this)
    }
}
