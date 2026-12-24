package com.carlink

import android.app.Application
import com.carlink.diagnostics.Diagnostics
import com.carlink.diagnostics.UsbLogExport

/**
 * Starts diagnostics before any other component of the process runs.
 *
 * The process can be started by MainActivity, by the media browser service the car media
 * center binds, by the cluster CarAppService, or by the voice interaction service. Only an
 * Application subclass runs first for all of them (after content providers, so Firebase's
 * own FirebaseInitProvider has already run).
 */
class CarlinkApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Diagnostics.initialize(this)
        UsbLogExport.initialize(this)
    }
}
