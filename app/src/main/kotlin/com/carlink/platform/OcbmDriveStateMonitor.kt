package com.carlink.platform

import android.car.Car
import android.car.drivingstate.CarUxRestrictionsManager
import android.content.Context
import com.carlink.diagnostics.DiagnosticJournal

/** Mirrors the vehicle's driver-distraction policy, with restrictions on while the state is unknown. */
internal class OcbmDriveStateMonitor(
    private val context: Context,
    private val onRestrictionsChanged: (Boolean) -> Unit,
) {
    private var car: Car? = null
    private var manager: CarUxRestrictionsManager? = null
    private var running = false
    private var previous: Boolean? = null

    private val listener =
        CarUxRestrictionsManager.OnUxRestrictionsChangedListener { restrictions ->
            if (manager != null) publish(restrictions.isRequiresDistractionOptimization)
        }

    /** Call on the main thread, after checking that the car library is available. */
    fun start() {
        if (running) return
        running = true
        runCatching {
            Car.createCar(context, null, Car.CAR_WAIT_TIMEOUT_DO_NOT_WAIT) { connectedCar, ready ->
                if (running) {
                    if (ready) attach(connectedCar) else detach()
                }
            }
        }.onSuccess { car = it }.onFailure {
            running = false
            detach()
        }
    }

    fun stop() {
        running = false
        detach()
        runCatching { car?.disconnect() }
        car = null
    }

    private fun attach(connectedCar: Car) {
        detach()
        runCatching {
            val restrictions = connectedCar.getCarManager(Car.CAR_UX_RESTRICTION_SERVICE) as? CarUxRestrictionsManager
                ?: return
            manager = restrictions
            restrictions.registerListener(listener)
            publish(restrictions.currentCarUxRestrictions?.isRequiresDistractionOptimization)
        }.onFailure { detach() }
    }

    private fun detach() {
        val oldManager = manager
        manager = null
        runCatching { oldManager?.unregisterListener() }
        publish(null)
    }

    private fun publish(restricted: Boolean?) {
        if (restricted == previous) return
        previous = restricted
        DiagnosticJournal.record(
            DiagnosticJournal.Channel.SESSION,
            "ocbm_vehicle_restrictions",
            "state" to when (restricted) {
                true -> "restricted"
                false -> "unrestricted"
                null -> "unavailable"
            },
        )
        onRestrictionsChanged(restricted != false)
    }
}
