package com.locapeer.sos

import kotlinx.serialization.Serializable

/** Kind 1078 payload: the sender's SOS ended at [endedAtMs], on the clock that dated its alerts. */
@Serializable
data class SosEndedPayload(
    val deviceId: String,
    val endedAtMs: Long,
    /** The sender's regular update interval, which applies again now. */
    val expectedIntervalSeconds: Long,
    /** When regular updates to the recipient resume; see [com.locapeer.sharing.SharingPausePayload]. */
    val quietUntilMs: Long = 0L,
)
