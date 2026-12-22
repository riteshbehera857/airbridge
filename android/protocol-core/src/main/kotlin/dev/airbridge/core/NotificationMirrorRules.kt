package dev.airbridge.core

/** Decides which posted notifications are worth sending to the Mac (PROTOCOL §8.3). */
object NotificationMirrorRules {
    /**
     * Ongoing and in-progress notifications are updated again and again while they run, and every
     * update would alert on the Mac. Calls are the exception: an app's incoming call is an ongoing
     * notification too.
     */
    fun shouldMirror(isOngoing: Boolean, isCall: Boolean, hasActiveProgress: Boolean): Boolean =
        isCall || !(isOngoing || hasActiveProgress)

    /** A bar at its maximum is finished, and [max] is 0 when there is no bar. */
    fun hasActiveProgress(progress: Int, max: Int, indeterminate: Boolean): Boolean =
        indeterminate || progress < max
}
