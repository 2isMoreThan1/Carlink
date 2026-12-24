package com.carlink.cluster

/** Tracks live Templates Host sessions on the main thread and hands off the relay when needed. */
internal class ClusterSessionRegistry<T : Any>(
    private val start: (T) -> Boolean,
    private val stop: (T) -> Unit,
    private val publishAvailability: (Boolean) -> Unit,
) {
    private val sessions = linkedSetOf<T>()

    var primary: T? = null
        private set

    fun attach(session: T) {
        if (sessions.add(session) && primary == null) electPrimary()
    }

    fun detach(session: T) {
        if (!sessions.remove(session) || primary !== session) return
        primary = null
        stop(session)
        electPrimary()
    }

    private fun electPrimary() {
        primary = sessions.firstOrNull(start)
        publishAvailability(primary != null)
    }
}
