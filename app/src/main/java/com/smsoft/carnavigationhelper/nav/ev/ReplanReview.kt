package com.smsoft.carnavigationhelper.nav.ev

import java.util.Locale

/**
 * What a replan changed for the worse and the one-line diag texts of the EV trip. Pure, no Android: the controller decides
 * what is spoken and shown, this only compares two plans. The planner's own decisions (reserves, charge cap, AC) are not touched.
 */
object ReplanReview {

    /**
     * The notices for what [after] has that [before] lacked: reserves lowered (status TIGHT), a stop above the charge limit
     * (HIGH_CHARGE_TARGET), a slow AC stop (AC_STOP). Most serious first. [before] null = no earlier plan: everything counts.
     * Compared against the earlier plan so a repeat of a known downgrade is not announced again.
     */
    fun downgrades(before: PlanResult?, after: PlanResult): List<EvNotice> {
        if (!after.ok) return emptyList()
        val out = ArrayList<EvNotice>()
        if (after.status == PlanStatus.TIGHT && before?.status != PlanStatus.TIGHT) out += EvNotice.REPLAN_TIGHT
        if (after.has(WarningCode.HIGH_CHARGE_TARGET) && before?.has(WarningCode.HIGH_CHARGE_TARGET) != true) out += EvNotice.REPLAN_HIGH_CHARGE
        if (after.has(WarningCode.AC_STOP) && before?.has(WarningCode.AC_STOP) != true) out += EvNotice.REPLAN_AC_STOP
        return out
    }

    private fun PlanResult.has(code: WarningCode): Boolean = warnings.any { it.code == code }

    /** The summary line of a plan: [what] is "plan" or "replan:<reason>". */
    fun planLine(what: String, mode: PlanMode, socFrac: Double, source: SocSource, result: PlanResult): String {
        val t = result.totals
        val codes = result.warnings.joinToString(",") { it.code.name }.ifEmpty { "-" }
        return "ev $what: mode=$mode soc=${pct(socFrac)}% src=$source status=${result.status} stops=${result.stops.size} " +
            "dist=${f1(t.distanceM / 1000.0)}km total=${f0(t.totalMinutes)}min cost=${f2(t.cost)}EUR " +
            "estimated=${t.stopsWithEstimatedPrice} warnings=[$codes]"
    }

    /** One line per stop: where, what it charges and how the price came about ([PriceSource], effective EUR/kWh and EUR/min). */
    fun stopLine(index: Int, count: Int, s: PlanStop): String {
        val kwhPrice = if (s.gridKwh > 0.0) s.cost.amount / s.gridKwh else Double.NaN
        val minPrice = if (s.chargeMinutes > 0.0) s.cost.amount / s.chargeMinutes else Double.NaN
        val site = s.charger.price
        val siteText = if (site == null) "-" else "${num(site.perKwh)}/${num(site.perMinute)}/${num(site.perSession)}"
        return "ev stop ${index + 1}/$count: ${EvSpeech.stopName(s)} op=${s.charger.operator ?: "-"} mode=${s.operatorMode} " +
            "src=${s.cost.source} estimated=${s.cost.priceEstimated} ${if (s.dc) "DC" else "AC"} ${f0(s.ratedKw)}kW " +
            "along=${f1(s.alongM / 1000.0)}km arr=${pct(s.arrivalSocFrac)}% dep=${pct(s.departureSocFrac)}% " +
            "grid=${f1(s.gridKwh)}kWh charge=${f0(s.chargeMinutes)}min stop=${f0(s.stopMinutes)}min " +
            "amount=${f2(s.cost.amount)}EUR eff=${f2(kwhPrice)}EUR/kWh,${f2(minPrice)}EUR/min site(kWh/min/session)=$siteText"
    }

    /** Every line of a plan: the summary, then one per stop. */
    fun lines(what: String, mode: PlanMode, socFrac: Double, source: SocSource, result: PlanResult): List<String> =
        listOf(planLine(what, mode, socFrac, source, result)) + result.stops.mapIndexed { i, s -> stopLine(i, result.stops.size, s) }

    /** A replan that gave no plan: [result] null = the route or the calculation failed, else no charger was reachable. */
    fun failedLine(reason: EvNotice, mode: PlanMode, socFrac: Double, result: PlanResult?): String =
        "ev replan:${reason.name} FAILED mode=$mode soc=${pct(socFrac)}% " +
            (if (result == null) "result=none" else "status=${result.status} failure=${result.failure?.message ?: "-"}")

    private fun pct(frac: Double) = if (frac.isFinite()) Math.round(frac * 100).toInt().toString() else "nan"
    private fun f0(v: Double) = String.format(Locale.ROOT, "%.0f", v)
    private fun f1(v: Double) = String.format(Locale.ROOT, "%.1f", v)
    private fun f2(v: Double) = String.format(Locale.ROOT, "%.2f", v)
    private fun num(v: Double?) = if (v == null) "-" else String.format(Locale.ROOT, "%.2f", v)
}
