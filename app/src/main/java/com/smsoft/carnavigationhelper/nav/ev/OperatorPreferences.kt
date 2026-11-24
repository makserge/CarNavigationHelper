package com.smsoft.carnavigationhelper.nav.ev

import kotlin.math.max

/** How much the user likes an operator (decision 2026-11-12). */
enum class OperatorMode { PREFER, NEUTRAL, AVOID, EXCLUDE }

/** Tariff entered by the user. A null price means "not entered". Prices are in the user's currency. */
data class Tariff(
    val acPerKwh: Double? = null,
    val dcPerKwh: Double? = null,
    val perMinute: Double = 0.0,
    val sessionFee: Double = 0.0,
)

/** The one default tariff the planner uses where an operator has no price (shown as "price estimated"). */
data class DefaultTariff(
    val acPerKwh: Double? = null,
    val dcPerKwh: Double? = null,
    val sessionFee: Double = 0.0,
)

/** Setting of one operator. [requiredCards] are the cards or apps that work there (names as the user wrote them). */
data class OperatorSetting(
    val mode: OperatorMode = OperatorMode.NEUTRAL,
    val tariff: Tariff? = null,
    val requiredCards: Set<String> = emptySet(),
    val note: String? = null,
    /** Epoch ms of the last edit (0 = unknown). Used by the sync with the add-on to pick the newer of two edits. */
    val updatedAt: Long = 0L,
)

/**
 * The user's operator choices. Keys of [settings] and [ownedCards] are compared after [normalize].
 *
 * Usable rule (only when [restrictToUsable] is true): an operator is usable if one of its [OperatorSetting.requiredCards]
 * is owned; or, with no required cards listed, if a card named like the operator is owned or the user entered a tariff
 * for it (a tariff means there is a way to pay). Operators that are not usable count as EXCLUDE.
 * With [restrictToUsable] false everything is usable and only the explicit modes apply.
 */
data class OperatorPreferences(
    val settings: Map<String, OperatorSetting> = emptyMap(),
    val ownedCards: Set<String> = emptySet(),
    val defaultTariff: DefaultTariff? = null,
    val restrictToUsable: Boolean = false,
) {
    private val byKey: Map<String, OperatorSetting> = settings.mapKeys { normalize(it.key) }
    private val cardKeys: Set<String> = ownedCards.map { normalize(it) }.toSet()

    fun setting(operator: String?): OperatorSetting? = operator?.let { byKey[normalize(it)] }

    fun isUsable(operator: String?): Boolean {
        if (!restrictToUsable) return true
        if (operator == null) return false
        val s = setting(operator)
        val required = s?.requiredCards.orEmpty().map { normalize(it) }
        if (required.isNotEmpty()) return required.any { it in cardKeys }
        return normalize(operator) in cardKeys || s?.tariff != null
    }

    /** The mode that counts for planning: unusable operators are EXCLUDE. */
    fun effectiveMode(operator: String?): OperatorMode {
        val explicit = setting(operator)?.mode ?: OperatorMode.NEUTRAL
        if (explicit == OperatorMode.EXCLUDE) return OperatorMode.EXCLUDE
        if (!isUsable(operator)) return OperatorMode.EXCLUDE
        return explicit
    }

    fun tariffFor(operator: String?): Tariff? = setting(operator)?.tariff

    companion object {
        val NONE = OperatorPreferences()

        /** Lower case letters and digits only, so "EnBW mobility+" and "enbw Mobility" match. */
        fun normalize(name: String): String = name.lowercase().filter { it.isLetterOrDigit() }
    }
}

/** Where a price came from. */
enum class PriceSource { OPERATOR_TARIFF, CHARGER_PRICE, DEFAULT_TARIFF, BUILTIN_FALLBACK }

/** Estimated cost of one stop. [priceEstimated] is true when the price did not come from the user's operator tariff. */
data class StopCost(val amount: Double, val priceEstimated: Boolean, val source: PriceSource)

/**
 * Cost of a charging stop from the user's tariffs (decision 2026-11-12). Order of the energy price:
 * the operator's tariff for this current type, the price known on the charger, the user's default tariff,
 * then the built-in fallback. Only the first is "not estimated". The session fee comes from the same level
 * as the energy price (or the operator tariff when only the energy price is missing there).
 */
class CostFunction(private val config: EvConfig = EvConfig()) {

    fun stopCost(
        charger: Charger,
        dc: Boolean,
        gridKwh: Double,
        chargeMinutes: Double,
        prefs: OperatorPreferences,
    ): StopCost {
        val tariff = prefs.tariffFor(charger.operator)
        val own = if (dc) tariff?.dcPerKwh else tariff?.acPerKwh
        val perMin = tariff?.perMinute ?: 0.0
        val sessionOp = tariff?.sessionFee ?: 0.0
        if (own != null) {
            return StopCost(own * gridKwh + perMin * chargeMinutes + sessionOp, false, PriceSource.OPERATOR_TARIFF)
        }
        val onCharger = charger.price?.perKwh
        if (onCharger != null) {
            val p = charger.price
            val minute = (p?.perMinute ?: 0.0) * chargeMinutes
            return StopCost(onCharger * gridKwh + minute + (p?.perSession ?: 0.0) + sessionOp, false, PriceSource.CHARGER_PRICE)
        }
        val def = prefs.defaultTariff
        val defPrice = if (dc) def?.dcPerKwh else def?.acPerKwh
        if (defPrice != null) {
            val session = max(sessionOp, def?.sessionFee ?: 0.0)
            return StopCost(defPrice * gridKwh + perMin * chargeMinutes + session, true, PriceSource.DEFAULT_TARIFF)
        }
        val fallback = if (dc) config.fallbackDcEurPerKwh else config.fallbackAcEurPerKwh
        return StopCost(fallback * gridKwh + perMin * chargeMinutes + sessionOp, true, PriceSource.BUILTIN_FALLBACK)
    }
}
