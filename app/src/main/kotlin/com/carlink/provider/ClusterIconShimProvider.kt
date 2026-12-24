package com.carlink.provider

import android.util.Log
import com.carlink.clustericons.ClusterIconProvider
import com.carlink.logging.Logger

/** In-app icon provider that keeps provider activity in Carlink's diagnostic logs. */
class ClusterIconShimProvider : ClusterIconProvider() {
    override fun log(priority: Int, message: String) {
        when (priority) {
            Log.WARN -> Logger.w(message, tag = Logger.Tags.ICON_SHIM)
            Log.INFO -> Logger.i(message, tag = Logger.Tags.ICON_SHIM)
            else -> Logger.d(message, tag = Logger.Tags.ICON_SHIM)
        }
    }
}
