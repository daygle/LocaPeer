package com.locapeer.beacon

/** What a permission re-check should do to the Activity Recognition subscription. */
internal enum class ArRegistrationAction { REGISTER, UNREGISTER, NONE }

/**
 * The Activity Recognition subscription is registered once on the heartbeat service's start
 * path, so a permission granted after the service is already running (from the permission
 * screen, or from the system app settings) would otherwise sit unused until the service
 * restarted - leaving the AR arrival fast path and AR-fused motion labels off in the
 * meantime. This maps the current permission/subscription state to the action that closes
 * that gap, and stays a no-op when nothing changed so repeated foreground refreshes are
 * cheap.
 *
 * A failed registration attempt leaves `registered` false, so the next refresh retries it.
 */
internal fun arRegistrationAction(
    granted: Boolean,
    registered: Boolean,
): ArRegistrationAction = when {
    granted && !registered -> ArRegistrationAction.REGISTER
    !granted && registered -> ArRegistrationAction.UNREGISTER
    else -> ArRegistrationAction.NONE
}
