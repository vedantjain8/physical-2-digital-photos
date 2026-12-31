package com.photodigitizer.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object UploadScheduler {
    // Single unique work name prevents two UploadWorker instances racing on the same queue row.
    private const val UPLOAD_WORK_NAME = "photo_digitizer_upload"

    // Do NOT require internet validation: offline home LAN / Tailscale works with zero internet access.
    private val offlineLanConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
        .build()

    fun enqueueImmediate(context: Context) {
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(offlineLanConstraints)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            UPLOAD_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    fun scheduleDelayed(context: Context, delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(offlineLanConstraints)
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            UPLOAD_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    /**
     * Triggers immediate upload retry whenever Wi-Fi, Ethernet, or VPN (Tailscale) connects —
     * even when the router has NO internet access (never checks NET_CAPABILITY_INTERNET).
     */
    fun registerNetworkCallback(context: Context): ConnectivityManager.NetworkCallback {
        val appContext = context.applicationContext
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                enqueueImmediate(appContext)
            }
        }
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .build()
        cm.registerNetworkCallback(req, callback)
        return callback
    }
}
