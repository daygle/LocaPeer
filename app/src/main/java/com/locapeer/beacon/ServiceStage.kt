package com.locapeer.beacon

/** Where the location service is in its life. It only moves forward, until it is destroyed. */
internal enum class ServiceStage {
    /** Not started yet, or destroyed. */
    STOPPED,

    /** In the foreground, reading the stored settings and an SOS to resume. */
    LOADING,

    /** The stored settings are in use, and they (or an SOS) allow the service to run. */
    RUNNING;

    /**
     * Whether GPS may run and heartbeats may be sent. While the settings are still being read only
     * for an SOS: the defaults say that sharing is on, with no schedule.
     */
    fun mayCollect(isSos: Boolean): Boolean = this == RUNNING || (this == LOADING && isSos)
}
