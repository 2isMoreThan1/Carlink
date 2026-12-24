package com.carlink.phone

/**
 * State of the call owned by the projected phone, as reported over the Auto Box link.
 *
 * This is **not** an Android Telecom call. The call belongs to the iPhone and is carried
 * inside the CarPlay session; the head unit never registers it with `TelecomManager` and
 * this app holds no `InCallService`. Everything here is derived from the adapter's own
 * message stream — see [CallStateTracker] for the two sources and their precedence.
 *
 * The integer values are the wire values of the `CallStatus` field in the adapter's
 * `MediaData` subtype 100 (iAP2 CallStateEngine) JSON. They are mapped, not reused, so a
 * firmware that adds a value surfaces as [UNKNOWN] rather than as a silently wrong state.
 */
enum class CallState {
    /** No information has been received on this session. Distinct from [IDLE]. */
    UNKNOWN,

    /** The phone reported no call in progress. */
    IDLE,

    /** Outbound call placed, not yet answered by the far end. */
    DIALING,

    /** Inbound call alerting. This is the state in which "end call" means *reject*. */
    RINGING,

    /** Call is up and audio is flowing. "End call" means *hang up*. */
    ACTIVE,

    /** Teardown in progress; the phone will report [IDLE] shortly. */
    DISCONNECTING,
    ;

    /** True for states where a hang-up/reject command is meaningful. */
    val hasLiveCall: Boolean
        get() = this == DIALING || this == RINGING || this == ACTIVE

    companion object {
        fun fromWireValue(value: Int): CallState =
            when (value) {
                0 -> IDLE
                1 -> DIALING
                2 -> RINGING
                3 -> ACTIVE
                4 -> DISCONNECTING
                else -> UNKNOWN
            }
    }
}

/** Direction of the call described by a [CallState]. Wire values from `CallDirection`. */
enum class CallDirection {
    UNKNOWN,
    INCOMING,
    OUTGOING,
    ;

    companion object {
        fun fromWireValue(value: Int?): CallDirection =
            when (value) {
                1 -> INCOMING
                2 -> OUTGOING
                else -> UNKNOWN
            }
    }
}
