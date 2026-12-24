package com.carlink.platform

enum class ProjectionAppearance(val label: String) {
    AUTO("Auto"),
    LIGHT("Light"),
    DARK("Dark"),
    ;

    fun isNight(hostNight: Boolean): Boolean = when (this) {
        AUTO -> hostNight
        LIGHT -> false
        DARK -> true
    }
}

/**
 * Decides when the host's day/night state is written to the adapter, which relays it to the
 * projected phone as the CarPlay / Android Auto appearance (`StartNightMode` 16 /
 * `StopNightMode` 17).
 *
 * ## Why this exists
 *
 * The first implementation wrote the state once, straight after the adapter init sequence —
 * while the status line still read "Waiting for phone..." — and then suppressed every later
 * write of the same value for the rest of the session. Nothing wrote it again when a phone
 * actually connected. Nothing in the repository documents that the adapter keeps a
 * pre-phone night-mode command for the phone session that follows; if it does not, a head
 * unit that is already dark when CarPlay starts never tells the phone, and the dedupe then
 * blocks every retry until the vehicle flips to day and back.
 *
 * ## Rules
 *
 *  - **Adapter ready** (init sequence sent): write the host state as a primer. Harmless if
 *    the adapter drops it, and saves a light-to-dark switch after the first frame if it
 *    keeps it.
 *  - **Phone session started** (first video frame of a session): write the host state
 *    unconditionally. This is the only write known to have a phone behind it.
 *  - **Host changed**: write only when the value differs from what the current phone session
 *    was last told. AAOS delivers configuration changes in bursts and, for Carlink, through
 *    two paths (application and activity); the adapter forwards every command to the phone,
 *    which re-themes its whole UI on each one.
 *  - **Session ended** (stop, error, unplug and restart): forget everything except the host
 *    state itself.
 *  - A failed write is not remembered, so the next trigger retries it.
 *
 * ## Thread safety
 *
 * Fed from the main thread (configuration callbacks), the USB read thread (first video frame)
 * and the connect coroutine (adapter ready). Every entry point is synchronized and [send] runs
 * under the lock, so it must only enqueue the write, never block on it.
 */
class NightModeSync(
    initialAppearance: ProjectionAppearance = ProjectionAppearance.AUTO,
    private val send: (night: Boolean) -> Boolean,
) {
    enum class Trigger { HOST_CHANGED, APPEARANCE_CHANGED, ADAPTER_READY, PHONE_SESSION_STARTED }

    enum class Action { SENT, SEND_FAILED, SKIPPED }

    data class Outcome(
        val trigger: Trigger,
        val action: Action,
        val night: Boolean,
        val reason: String,
        val phoneSessionLive: Boolean,
    )

    /**
     * @param lastSentReachedPhone whether [lastSent] was written while a phone session was
     *   streaming. A primer written before the phone connected does not count.
     */
    data class State(
        val hostNight: Boolean? = null,
        val adapterReady: Boolean = false,
        val phoneSessionLive: Boolean = false,
        val lastSent: Boolean? = null,
        val lastSentReachedPhone: Boolean = false,
    )

    private var state = State()
    private var appearance = initialAppearance

    val snapshot: State
        @Synchronized get() = state

    @Synchronized
    fun onHostNightMode(night: Boolean): Outcome = updateAppearance(Trigger.HOST_CHANGED, night)

    @Synchronized
    fun onAppearanceChanged(appearance: ProjectionAppearance, hostNight: Boolean): Outcome {
        this.appearance = appearance
        return updateAppearance(Trigger.APPEARANCE_CHANGED, hostNight)
    }

    private fun updateAppearance(trigger: Trigger, hostNight: Boolean): Outcome {
        state = state.copy(hostNight = hostNight)
        val night = appearance.isNight(hostNight)
        val s = state
        return when {
            !s.adapterReady -> skip(trigger, night, "no adapter session; sent when one starts")
            trigger == Trigger.APPEARANCE_CHANGED && s.lastSent == night ->
                write(trigger, night, "appearance selected again")
            s.lastSent == night && (s.lastSentReachedPhone || !s.phoneSessionLive) ->
                skip(trigger, night, "unchanged")
            s.lastSent == null -> write(trigger, night, "not yet sent on this session")
            s.lastSent != night -> write(trigger, night, "effective appearance changed")
            else -> write(trigger, night, "last write did not reach the phone session")
        }
    }

    @Synchronized
    fun onAdapterReady(hostNight: Boolean): Outcome {
        state = state.copy(hostNight = hostNight, adapterReady = true)
        val reason =
            if (state.phoneSessionLive) "adapter ready with the phone already streaming" else "adapter ready; primer before any phone session"
        return write(Trigger.ADAPTER_READY, appearance.isNight(hostNight), reason)
    }

    @Synchronized
    fun onPhoneSessionStarted(hostNight: Boolean): Outcome {
        state = state.copy(hostNight = hostNight, adapterReady = true, phoneSessionLive = true, lastSentReachedPhone = false)
        return write(Trigger.PHONE_SESSION_STARTED, appearance.isNight(hostNight), "phone session started")
    }

    @Synchronized
    fun onSessionEnded() {
        state = State(hostNight = state.hostNight)
    }

    private fun write(
        trigger: Trigger,
        night: Boolean,
        reason: String,
    ): Outcome {
        val ok = send(night)
        if (ok) state = state.copy(lastSent = night, lastSentReachedPhone = state.phoneSessionLive)
        return Outcome(trigger, if (ok) Action.SENT else Action.SEND_FAILED, night, reason, state.phoneSessionLive)
    }

    private fun skip(
        trigger: Trigger,
        night: Boolean,
        reason: String,
    ) = Outcome(trigger, Action.SKIPPED, night, reason, state.phoneSessionLive)
}
