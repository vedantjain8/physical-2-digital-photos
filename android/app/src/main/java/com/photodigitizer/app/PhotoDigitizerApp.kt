package com.photodigitizer.app

import android.app.Application
import android.util.Log
import com.photodigitizer.app.config.SettingsRepository
import com.photodigitizer.app.data.AppDatabase
import com.photodigitizer.app.data.CaptureRepository
import com.photodigitizer.app.network.UploadScheduler
import org.opencv.android.OpenCVLoader

class PhotoDigitizerApp : Application() {
    lateinit var settingsRepo: SettingsRepository
        private set
    lateinit var captureRepo: CaptureRepository
        private set

    override fun onCreate() {
        super.onCreate()
        if (!OpenCVLoader.initLocal()) {
            Log.e("PhotoDigitizerApp", "OpenCVLoader.initLocal() returned false")
        }
        settingsRepo = SettingsRepository(this)
        val db = AppDatabase.getInstance(this)
        captureRepo = CaptureRepository(this, db.captureDao())

        UploadScheduler.registerNetworkCallback(this)
        UploadScheduler.enqueueImmediate(this)
    }
}
