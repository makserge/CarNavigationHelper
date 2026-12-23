package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.nav.ev.EvPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The adapter polls the car only on request, and a UDS read on a locked car can trigger the alarm, so the app asks only while
 * somebody needs the data. Besides the car-data screens (their own wish, see the Vehicle screen) an EV trip asks for it while
 * it is NAVIGATING (the plan preview, a stop, a finished or cancelled trip do not; the one-shot planning read has its own
 * short wish, see VehicleLinkLiveSource). When the car is closed ([carClosed]: Android Auto / power / USB events) every
 * wish is dropped at once and nothing asks again until a screen is entered or a trip starts anew.
 *
 * Focus rule (2026-12-14, car alarm incident): CAN may be asked only while the app has focus ([focus]: activity RESUMED and
 * top-resumed). No exemption for navigation or an EV trip. Losing focus silences the link at once ([VehicleLink.setPollingAllowed]
 * false: wishes dropped, queue purged, OFF + STOP_JOB). Gaining it again is the only thing that resumes (clean state: the EV
 * trip wish is asked anew, the parked screen wish comes back, a closed-car latch is cleared). A touch, onStart or onUserInteraction
 * never resumes.
 *
 * Parked dead-man (2026-12-14, H3: the box delivers NO focus / pause / screen-off event when the owner locks the car): while not moving (GPS speed
 * under [MOVING_MPS] with a fresh fix, or no fix) for [PARKED_IDLE_MS] AND no touch for [PARKED_IDLE_MS], [VehicleLink.parkSilence] silences exactly
 * like a focus loss. It ignores navigation / trip mode and every Android lifecycle event. It is lifted by a touch after the silence, the Resume
 * button, a focus gain, or (while focused) GPS speed of [RESUME_MPS] or more (a moving car is not locked); then the trip wish is asked anew.
 *
 * Presence = a real finger down only (UserActivity.touch from dispatchTouchEvent ACTION_DOWN): keys, onUserInteraction, onStart, focus events and
 * programmatic input do not count. A focus gain re-checks the parked rule at once.
 *
 * 12 V rule ([TwelveVoltRule], from the Status millivolts) and the adapter's own lock gate bit (Status byte 14 bit 0, firmware 0.3.0-10r): the same
 * silence as the parked dead-man. Lifted only by a touch (or movement) together with a healthy 12 V (or fresh charging evidence), or, for the gate
 * bit, with the bit cleared; every lift goes through [liftAllowed] (also the Resume button and a focus gain, via [VehicleLink.setResumeGate]).
 *
 * Outer dead-man rule (extra bound): no user touch for [IDLE_LIMIT_MS] AND the device not moving (GPS speed under [MOVING_MPS] or
 * unknown or old) -> [VehicleLink.suspendPolling] (all wishes dropped, OFF sent). The screen going off suspends always.
 */
class VehiclePollingGuard(
    private val link: VehicleLink,
    private val evPhase: Flow<EvPhase>,
    private val carClosed: Flow<Unit>,
    private val scope: CoroutineScope,
    /** GPS speed in m/s of the device, null when unknown. */
    private val speedMps: Flow<Float?> = flowOf(null),
    /** Monotonic clock and the time of the last touch of the user. */
    private val clock: () -> Long = UserActivity::nowMs,
    private val lastTouchMs: () -> Long = { UserActivity.lastMs.value },
    private val screenOff: Flow<Unit> = emptyFlow(),
    /** The app has focus (resumed and top-resumed). Only then may anything poll ([VehicleLink.setPollingAllowed]). */
    private val focus: Flow<Boolean> = flowOf(true),
    /** The adapter's 12 V in mV from every Status (null = no status). Feeds the 12 V rule ([TwelveVoltRule]). */
    private val v12mV: Flow<Int?> = flowOf(null),
    /** True while fresh charging evidence exists (HV power into the pack of 1 kW or more, received within 10 s): the 12 V rule does not trip then. */
    private val chargingEvidence: () -> Boolean = { false },
    /** The adapter's own lock gate (Status byte 14 bit 0, firmware 0.3.0-10r): the authority when present. false = no status. */
    private val lockGate: Flow<Boolean> = flowOf(false),
    /** The head unit shows the box ([HeadUnitLinkMonitor]): false = lost, silence at once; true = back, resumes NOTHING by itself; null = unknown, no effect. */
    private val headUnitShown: Flow<Boolean?> = flowOf(null),
    /**
     * The vehicle's own speed in km/h from the SPEED signal (null = none or older than [DrivingEvidence.FRESH_MS]). A second source of "the car is moving"
     * beside the GPS: it does not vanish in a tunnel or before the first fix, and it is the car itself that says so.
     */
    private val vehicleKmh: Flow<Float?> = flowOf(null),
    /** Decision log for the owner's analysis of drives (announce.log): only written to, never read; null = off. */
    private val diag: VehicleDecisionLog? = null,
    /** The wait between two dead-man checks; injectable for the tests (stays the last parameter: the tests pass it as a trailing lambda). */
    private val checkDelay: suspend (Long) -> Unit = { delay(it) },
) {
    private val twelveVolt = TwelveVoltRule(clock)
    @Volatile private var lastV12: Int? = null
    // The silence in force was (also) caused by the 12 V rule: only a touch together with a healthy 12 V (or charging evidence) lifts it
    @Volatile private var v12Silenced = false
    @Volatile private var gateSilenced = false
    @Volatile private var lockGateNow = false
    // The head unit dropped the box (screen off / session closed): every lift is refused until it shows the box again AND a real touch or movement comes
    @Volatile private var headUnitLost = false
    private var started = false
    @Volatile private var lastPhase: EvPhase = EvPhase.IDLE
    @Volatile private var speedNow: Float? = null
    @Volatile private var vehicleKmhNow: Float? = null
    // The car was moving (GPS or vehicle) at the moment the standing-still clock started: a red light or a jam, not a parking
    @Volatile private var stoppedFromDriving = false
    // The standing-still clock started because the GPS speed vanished (tunnel, lost fix), not because a live fix said "stopped"
    @Volatile private var unconfirmedStop = false
    @Volatile private var focusNow = true
    // Since when the device has been standing still (no fix counts as still); null while moving
    @Volatile private var stillSinceMs: Long? = null
    // The last touch at the moment of the parked silence: a later touch lifts it
    @Volatile private var touchAtPark = Long.MIN_VALUE
    // 10w: the last moment a user-started cell check / fault code read was running (counts as presence, see [readPresent])
    @Volatile private var lastReadMs = Long.MIN_VALUE

    // What the guard knows now, for the decision log
    private fun dctx(): VehicleDecisionLog.Context {
        val now = clock()
        return VehicleDecisionLog.Context(
            gpsMps = speedNow,
            vehicleKmh = vehicleKmhNow,
            v12mV = lastV12,
            stillS = stillSinceMs?.let { (now - it) / 1000 },
            touchS = (now - lastTouchMs()).takeIf { it >= 0 }?.div(1000),
        )
    }

    /** Idempotent. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            evPhase.collect { lastPhase = it }
        }
        scope.launch {
            evPhase.map { wantsPolling(it) }.distinctUntilChanged().collect { want ->
                link.wantPolling(OWNER_EV_TRIP, if (want) EV_PROFILE else null)
            }
        }
        scope.launch { carClosed.collect { link.carClosed() } }
        scope.launch {
            focus.distinctUntilChanged().collect { f ->
                focusNow = f
                diag?.note(if (f) "FOCUS gain" else "FOCUS loss", dctx())
                link.setPollingAllowed(f)
                // Explicit resume from a clean state: the trip wish was dropped with the focus, ask for it anew while the leg still runs
                if (f && wantsPolling(lastPhase)) link.wantPolling(OWNER_EV_TRIP, EV_PROFILE)
                // A focus gain is no person: an untouched, standing device is silenced again at once (not after the next check)
                if (f) checkParked()
            }
        }
        link.setResumeGate { liftAllowed() }
        scope.launch { v12mV.collect { onV12(it) } }
        scope.launch { lockGate.collect { onLockGate(it) } }
        scope.launch { headUnitShown.collect { onHeadUnit(it) } }
        stillSinceMs = clock()
        scope.launch { speedMps.collect { onSpeed(it) } }
        scope.launch { vehicleKmh.collect { onVehicleSpeed(it) } }
        scope.launch { screenOff.collect { diag?.note("SUSPEND screen-off", dctx()); link.suspendPolling() } }
        scope.launch {
            var idleLogged = false
            while (true) {
                checkDelay(CHECK_INTERVAL_MS)
                checkParked()
                if (idleExpired()) {
                    if (!idleLogged) diag?.note("SUSPEND idle", dctx())
                    idleLogged = true
                    link.suspendPolling()
                } else {
                    idleLogged = false
                }
            }
        }
    }

    /** True when the GPS or the vehicle reports a speed above a crawl. */
    private fun movingNow(): Boolean {
        val g = speedNow
        val k = vehicleKmhNow
        return (g != null && g >= MOVING_MPS) || (k != null && k >= VEHICLE_MOVING_KMH)
    }

    /**
     * True when the car is certainly driving: GPS speed of [RESUME_MPS] or more, or the vehicle's own speed of [VEHICLE_RESUME_KMH] or more (both fresh: the
     * module turns a fix older than 5 s into null). A moving car is not locked: the 12 V rule and the head unit's picture neither silence it nor keep
     * a lift from it (the adapter's own lock gate bit still does).
     */
    internal fun drivingNow(): Boolean {
        val g = speedNow
        val k = vehicleKmhNow
        return (g != null && g >= RESUME_MPS) || (k != null && k >= VEHICLE_RESUME_KMH)
    }

    // Re-evaluates the standing-still clock after a speed input changed
    private fun updateStill(prevMoving: Boolean, fromGapOfFix: Boolean) {
        if (movingNow()) {
            stillSinceMs = null
            unconfirmedStop = false
            return
        }
        if (stillSinceMs == null) {
            stillSinceMs = clock()
            stoppedFromDriving = prevMoving
            unconfirmedStop = prevMoving && fromGapOfFix && vehicleKmhNow == null
        } else if (!fromGapOfFix) {
            // A live reading says "slow": the stop is confirmed, no tunnel grace any more
            unconfirmedStop = false
        }
    }

    private fun onSpeed(v: Float?) {
        val prev = movingNow()
        speedNow = v
        updateStill(prev, fromGapOfFix = v == null)
        tryResumeByMoving()
    }

    private fun onVehicleSpeed(k: Float?) {
        val prev = movingNow()
        vehicleKmhNow = k
        updateStill(prev, fromGapOfFix = k == null && speedNow == null)
        tryResumeByMoving()
    }

    // A moving car is not locked: resume by itself while focused (the trip wish is asked anew), no touch needed
    private fun tryResumeByMoving() {
        if (drivingNow() && focusNow && link.standstillParked.value && liftAllowed()) resumeFromParked(VehicleDecisionLog.MOVING)
    }

    /** A Status arrived: the 12 V rule may silence the polling (same path as the parked dead-man: gate closed, wishes parked, OFF + STOP_JOB). */
    internal fun onV12(mv: Int?) {
        lastV12 = mv
        if (mv == null) return
        if (twelveVolt.onSample(mv, chargingEvidence())) {
            // A car that drives is awake whatever the adapter's 12 V says under load: only a PARKED car is silenced by the 12 V rule
            if (drivingNow()) {
                diag?.skipped("PAUSE", VehicleDecisionLog.DRIVING_EVIDENCE, dctx())
                return
            }
            v12Silenced = true
            if (!link.standstillParked.value) touchAtPark = lastTouchMs()
            if (!link.standstillParked.value) {
                diag?.pause(VehicleDecisionLog.V12, dctx())
                link.parkSilence()
            }
        }
    }

    /**
     * The one question every lift of a silence asks (touch, Resume button, movement, focus gain): without a 12 V silence always yes; with one only
     * at a healthy 12 V or with fresh charging evidence. A yes ends the 12 V silence (the caller lifts the latch right away).
     */
    internal fun liftAllowed(): Boolean {
        if (headUnitLost) { // the head unit does not show the box: nothing lifts the silence (touch and movement only count once it is back)
            diag?.refused("LIFT", VehicleDecisionLog.HEADUNIT, dctx())
            return false
        }
        if (!v12Silenced) return true
        if (lockGateNow) { // the adapter still refuses: nothing to ask
            diag?.refused("LIFT", VehicleDecisionLog.LOCKGATE, dctx())
            return false
        }
        // Driving: the car is awake, a low 12 V reading is load, not a lock
        if (drivingNow()) {
            v12Silenced = false
            gateSilenced = false
            diag?.note("LIFT allowed " + VehicleDecisionLog.DRIVING_EVIDENCE, dctx())
            return true
        }
        // The adapter's bit is the authority: once it is cleared (its own 12 V / charging bypass rules) a gate silence may end; the app's own rule needs its numbers
        if (!gateSilenced && !TwelveVoltRule.resumeOk(lastV12, chargingEvidence())) {
            diag?.refused("LIFT", VehicleDecisionLog.V12, dctx())
            return false
        }
        diag?.note("LIFT allowed " + (if (gateSilenced) VehicleDecisionLog.LOCKGATE else VehicleDecisionLog.V12) + "-cleared", dctx())
        v12Silenced = false
        gateSilenced = false
        return true
    }

    /**
     * The head unit's picture: false = silence at once (same path as a focus loss: gate closed, wishes parked, queue purged, OFF + STOP_JOB), once;
     * true = it is back: only clears the flag, nothing resumes (a returning picture is not a person; the head unit may wake on a locked car);
     * null = unknown, no effect. The lift needs the picture AND a real touch or GPS speed of [RESUME_MPS] ([liftAllowed]).
     */
    internal fun onHeadUnit(shown: Boolean?) {
        when (shown) {
            false -> {
                // A session flap while the car drives (Android Auto reconnect) is no owner leaving: a car that moves is not locked
                if (drivingNow()) {
                    diag?.skipped("PAUSE", VehicleDecisionLog.DRIVING_EVIDENCE + " (headunit)", dctx())
                    return
                }
                headUnitLost = true
                if (!link.standstillParked.value) {
                    touchAtPark = lastTouchMs()
                    diag?.pause(VehicleDecisionLog.HEADUNIT, dctx())
                    link.parkSilence()
                }
            }
            true -> {
                if (headUnitLost) diag?.note("HEADUNIT back (nothing resumes by itself)", dctx())
                headUnitLost = false
            }
            null -> Unit
        }
    }

    /** The adapter's lock gate bit of a Status: set = silence now (once; the same path as the 12 V rule), no retries. */
    internal fun onLockGate(closed: Boolean) {
        lockGateNow = closed
        if (!closed) return
        gateSilenced = true
        v12Silenced = true
        if (!link.standstillParked.value) touchAtPark = lastTouchMs()
        if (!link.standstillParked.value) {
            diag?.pause(VehicleDecisionLog.LOCKGATE, dctx())
            link.parkSilence()
        }
    }

    private fun resumeFromParked(reason: String) {
        diag?.lift(reason, dctx())
        link.resumePolling()
        if (wantsPolling(lastPhase)) link.wantPolling(OWNER_EV_TRIP, EV_PROFILE)
    }

    /** True while no safety silence is in force: only then may a running job count as presence. */
    private fun noSafetySilence(): Boolean = !lockGateNow && !headUnitLost && !v12Silenced && !gateSilenced

    /**
     * 10w / 10s: a running cell check or fault code read is the user's presence (a check takes ~90 s without a touch): the touch window is extended for
     * the duration of the job and [READ_GRACE_MS] after it, but never beyond [JOB_TOUCH_CAP_MS] after the last real touch (a job cannot keep an
     * abandoned car polling for ever). It never holds against the 12 V rule, the lock gate or a lost head unit: with any of those nothing is presence
     * (those silence at once on their own paths, job or not).
     */
    private fun noteRead() {
        val now = clock()
        if (link.readActive && noSafetySilence() && now - lastTouchMs() < JOB_TOUCH_CAP_MS) lastReadMs = now
    }

    /** True while a job holds the parked timer (running, or just ended, inside the cap, no safety silence). */
    internal fun jobHolds(): Boolean {
        val now = clock()
        noteRead()
        return lastReadMs != Long.MIN_VALUE && now - lastReadMs < READ_GRACE_MS && now - lastTouchMs() < JOB_TOUCH_CAP_MS && noSafetySilence()
    }

    /** True when the device has stood still, untouched, for [PARKED_IDLE_MS] (the parked dead-man). */
    internal fun parkedExpired(): Boolean {
        val now = clock()
        if (jobHolds()) return false
        val still = stillSinceMs ?: return false
        return now - still >= parkedLimitMs() && now - lastTouchMs() >= PARKED_IDLE_MS
    }

    /** How long standing still takes to count as parked: longer after a stop from driving (red light, jam) and while the GPS merely vanished (tunnel). */
    internal fun parkedLimitMs(): Long {
        var limit = PARKED_IDLE_MS
        if (stoppedFromDriving) limit = AFTER_DRIVE_IDLE_MS
        if (unconfirmedStop) limit = maxOf(limit, PARKED_IDLE_MS + GPS_GAP_GRACE_MS)
        return limit
    }

    /** One pass of the check loop: lifts the parked silence on a touch, or applies it. */
    internal fun checkParked() {
        if (link.standstillParked.value) {
            tryResumeByMoving()
            if (!link.standstillParked.value) return
            val touched = lastTouchMs()
            if (touched > touchAtPark && focusNow) {
                if (liftAllowed()) resumeFromParked(VehicleDecisionLog.TOUCH)
                else touchAtPark = touched // refused (12 V): this touch is used up, a new one is needed once the 12 V is healthy
            }
            return
        }
        if (parkedExpired()) {
            touchAtPark = lastTouchMs()
            if (!link.standstillParked.value) {
                diag?.pause(VehicleDecisionLog.PARKED, dctx())
                link.parkSilence()
            }
        }
    }

    /** True when nothing needs the data any more (see the class comment). */
    internal fun idleExpired(): Boolean {
        if (clock() - lastTouchMs() < IDLE_LIMIT_MS) return false
        return !movingNow()
    }

    companion object {
        const val OWNER_EV_TRIP = "ev-trip"
        const val OWNER_SCREEN = "screen"

        /** The short wish of the planning read that waits for a fresh SOC (withdrawn when it arrives or after 12 s). */
        const val OWNER_EV_PLAN = "ev-plan"

        /** An EV trip needs only SOC, odometer, range and speed: the DRIVING set, not the whole dashboard. */
        val EV_PROFILE = PollProfile.DRIVING

        const val IDLE_LIMIT_MS = 5 * 60_000L
        /** Parked dead-man: standing still and untouched this long silences the polling (dashboard and charging dashboard alike). */
        const val PARKED_IDLE_MS = 30_000L

        /** GPS speed (m/s) at which a parked silence is lifted by itself while focused. */
        const val RESUME_MPS = 3.0f

        /** 10w: the parked rule stays off this long after a user-started check / read ended. */
        const val READ_GRACE_MS = 10_000L

        /** A running user job extends the touch window only up to this long after the last real touch. */
        const val JOB_TOUCH_CAP_MS = 4 * 60_000L

        const val CHECK_INTERVAL_MS = 1_000L

        /** Vehicle speed (km/h) that counts as moving for the standing-still clock, and the one that lifts a silence by itself (about 3 m/s). */
        const val VEHICLE_MOVING_KMH = 5f
        const val VEHICLE_RESUME_KMH = 10.8f

        /** Standing still after DRIVING (red light, jam) needs this long, not the 30 s of a car that has been parked since the start. */
        const val AFTER_DRIVE_IDLE_MS = 75_000L

        /** A GPS speed that vanished (tunnel, lost fix) while moving adds this much to the parked rule until a live reading confirms the stop. */
        const val GPS_GAP_GRACE_MS = 60_000L
        const val MOVING_MPS = 1.0f

        /** Only driving a leg: not planning, not the preview, not paused at a stop, not done, not idle. */
        fun wantsPolling(phase: EvPhase): Boolean = phase == EvPhase.NAVIGATING
    }
}
