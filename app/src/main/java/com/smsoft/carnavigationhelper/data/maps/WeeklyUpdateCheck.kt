package com.smsoft.carnavigationhelper.data.maps

// The weekly check of the downloaded regions against the add-on's catalogue. It only compares versions (the catalogue
// request already sends the ETag); it never starts a download: a region with a newer version is marked "update
// available" (badge on the Regions screen) and the user starts the update with the existing button, which keeps the
// one-region-at-a-time queue. No Android here
object WeeklyUpdateCheck {
    const val INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

    // Due when never checked, a week has passed, or the clock went back (a stored time in the future must not block
    // the check until the clock catches up)
    fun due(nowMs: Long, lastMs: Long?): Boolean =
        lastMs == null || lastMs <= 0L || nowMs < lastMs || nowMs - lastMs >= INTERVAL_MS

    // The check goes out only when it is due and the network qualifies (unmetered; with the mobile setting any validated
    // network that is not roaming), the same rule as the install work. Without a network nothing is tried
    // force ("Check now") skips the age check only, never the network rule
    fun shouldRun(nowMs: Long, lastMs: Long?, networkEligible: Boolean, force: Boolean = false): Boolean =
        networkEligible && (force || due(nowMs, lastMs))

    // The time is stored only when the add-on really answered, so an unreachable add-on is asked again at the next start
    fun timeToStore(nowMs: Long, reachable: Boolean): Long? = if (reachable) nowMs else null
}
