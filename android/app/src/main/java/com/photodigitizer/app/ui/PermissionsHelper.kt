package com.photodigitizer.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

object PermissionsHelper {
    // Android 17 (API 37) constant value; referenced by literal string so compileSdk 36 builds cleanly.
    const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    fun hasCameraPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    fun needsLocalNetworkPermission(): Boolean = Build.VERSION.SDK_INT >= 37

    fun hasLocalNetworkPermission(context: Context): Boolean {
        if (!needsLocalNetworkPermission()) return true
        return ContextCompat.checkSelfPermission(context, ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun requiredPermissions(): Array<String> = buildList {
        add(Manifest.permission.CAMERA)
        if (needsLocalNetworkPermission()) {
            add(ACCESS_LOCAL_NETWORK)
        }
    }.toTypedArray()
}
