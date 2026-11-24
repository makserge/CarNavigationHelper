package com.smsoft.carnavigationhelper.nav.ev

/**
 * All numeric choices of the EV planner (milestone M8) in one place. Defaults follow the design document
 * (2026-11-12-carnav-ev-planner-design.md); the design section is named next to each group.
 * SOC values are fractions 0..1 of usable capacity.
 */
data class EvConfig(
    // --- 2.2 Energy model physics ---
    val gravity: Double = 9.81,
    /** Drivetrain efficiency below 50 km/h; rises linearly to [etaDriveHigh] at 100 km/h. */
    val etaDriveLow: Double = 0.86,
    val etaDriveHigh: Double = 0.90,
    /** Share of potential energy that is recovered when going downhill. */
    val etaRegen: Double = 0.65,
    val baseAuxKw: Double = 0.3,
    /** Heating below [heatBelowC]: kW per degree, capped at [hvacMaxKw]; times [resistiveFactor] without a heat pump. */
    val heatBelowC: Double = 18.0,
    val heatKwPerDeg: Double = 0.10,
    val hvacMaxKw: Double = 2.5,
    val resistiveFactor: Double = 1.8,
    val coolAboveC: Double = 24.0,
    val coolKwPerDeg: Double = 0.08,
    /** Cold battery multiplier: 1.0 at 15 C and above, [coldFactorAt5C] at 5 C, [coldFactorAtMinus5C] at -5 C and below. */
    val coldFactorAt5C: Double = 1.05,
    val coldFactorAtMinus5C: Double = 1.10,
    /** Used when the user gave no temperature (the plan then carries a wider margin). */
    val defaultTempC: Double = 10.0,
    /** Speed assumed for a maneuver without usable time or length. */
    val unknownSpeedKmh: Double = 80.0,
    val minSpeedKmh: Double = 8.0,
    /** Segments are split at this length so that speed and elevation apply locally. */
    val segmentSplitM: Double = 2000.0,
    /** Default speed cap (what the user drives, not what the routing engine assumes). */
    val maxCruiseKmh: Double = 130.0,

    // --- 2.6 Reserve and uncertainty ---
    val reserveStopFrac: Double = 0.10,
    val reserveDestFrac: Double = 0.15,
    val hardFloorFrac: Double = 0.05,
    /** One-sided z for about 90 percent: E_plan = E_mean * (1 + z * sigmaRel) + elevation term. */
    val z: Double = 1.28,
    val sigmaRelDefault: Double = 0.10,
    val sigmaRelMin: Double = 0.05,
    val sigmaTempGuessAdd: Double = 0.05,
    val sigmaManualSocAdd: Double = 0.03,
    /** Without elevation data: extra kWh per 100 km plus a fixed sigma term (scaled down for legs under 50 km). */
    val elevationMissingKwhPer100Km: Double = 1.5,
    val elevationSigmaKwh: Double = 0.8,

    // --- 3.1 Charging model ---
    val dcGridEfficiency: Double = 0.95,
    val acGridEfficiency: Double = 0.90,
    val acMaxKw: Double = 11.0,
    /** AC power is flat up to this SOC, then [acTaperFactor] of it. */
    val acTaperAboveSoc: Double = 0.95,
    val acTaperFactor: Double = 0.5,
    val stopOverheadMin: Double = 3.0,
    /** Shared-power sites: use this share of the site limit. */
    val siteShareFactor: Double = 0.9,
    /** Battery warm-up while driving: degrees per minute, capped. */
    val batteryWarmupPerMin: Double = 0.08,
    val batteryWarmupMaxC: Double = 15.0,
    /** DC temperature derate points (battery C to factor): 25 -> 1.0, 15 -> 0.8, 5 -> 0.5, 0 and below -> 0.3. */
    val dcDerateAt25C: Double = 1.0,
    val dcDerateAt15C: Double = 0.8,
    val dcDerateAt5C: Double = 0.5,
    val dcDerateAt0C: Double = 0.3,
    /** Integration step of the charge curve. */
    val curveStepFrac: Double = 0.01,

    // --- 4/5 Corridor ---
    val corridorWidthKm: Double = 5.0,
    val sparseWidthKm: Double = 8.0,
    /** A 50 km bin with fewer sites than this uses [sparseWidthKm]. */
    val sparseMinSitesPer50Km: Int = 3,
    val fallbackWidthKm: Double = 15.0,
    val minDcKw: Double = 50.0,
    val mergeDistanceM: Double = 300.0,
    val binKm: Double = 10.0,
    val keepPerBin: Int = 3,
    val motorwayDetourKmOneWay: Double = 0.5,
    val motorwayDetourMinOneWay: Double = 2.0,
    val offRouteDetourFactor: Double = 1.4,
    val detourSpeedKmh: Double = 50.0,
    /** Chargers closer than this to the start are ignored (cannot be a sensible stop). */
    val minStopDistanceM: Double = 200.0,

    // --- 5.2/5.4 Planner ---
    val maxChargeFrac: Double = 0.80,
    /** Smallest charge worth a stop. */
    val minChargeStepFrac: Double = 0.05,
    /** Charge targets tried at a stop (the user's max charge is always tried too). */
    val chargeTargetsFrac: List<Double> = listOf(0.5, 0.6, 0.7, 0.8, 0.9, 1.0),
    /** DP label resolution for the arrival SOC. */
    val socBucketFrac: Double = 0.02,
    val valueOfTimeEurPerHour: Double = 15.0,
    val fewestStopsWeight: Double = 1_000_000.0,

    // --- Decision 2026-11-12: prices come from the user's operator settings ---
    /** Used for ranking when the user entered no default tariff; results are flagged "price estimated". */
    val fallbackDcEurPerKwh: Double = 0.59,
    val fallbackAcEurPerKwh: Double = 0.45,
    /** Operator mode adjustments, deliberately smaller than the cost of an extra stop so they never add a stop alone. */
    val preferBonusEur: Double = 0.5,
    val avoidPenaltyEur: Double = 5.0,
    val preferBonusMin: Double = 1.0,
    val avoidPenaltyMin: Double = 20.0,
)
