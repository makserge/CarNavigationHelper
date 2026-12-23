package com.smsoft.carnavigationhelper.nav.ev

import kotlin.math.max
import kotlin.math.min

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
    private val keyTokens: List<Pair<List<String>, OperatorSetting>> =
        settings.map { (k, v) -> brandTokens(k) to v }.filter { it.first.isNotEmpty() }
    private val cardKeys: Set<String> = ownedCards.map { normalize(it) }.toSet()
    private val cardTokens: List<List<String>> = ownedCards.map { brandTokens(it) }.filter { it.isNotEmpty() }

    // The same charger operator is asked for many times per plan (accept, mode, cost): one lookup each
    private val settingMemo = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val subscribedMemo = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * The setting of [operator]: the exact name (after [normalize]) first, else the setting of the same brand: its name words are the
     * start of the operator's words or the other way round ("EnBW" and "EnBW mobility+ AG"). The longest common start wins.
     */
    fun setting(operator: String?): OperatorSetting? {
        if (operator == null) return null
        val hit = settingMemo.getOrPut(operator) { lookup(operator) ?: NO_SETTING }
        return hit as? OperatorSetting
    }

    private fun lookup(operator: String): OperatorSetting? {
        byKey[normalize(operator)]?.let { return it }
        val t = brandTokens(operator)
        if (t.isEmpty()) return null
        var best: OperatorSetting? = null
        var bestLen = 0
        for ((k, s) in keyTokens) {
            if (!sameBrand(t, k)) continue
            val len = min(t.size, k.size)
            if (len > bestLen) { best = s; bestLen = len }
        }
        return best
    }

    /** True when the user owns a card or subscription named like this operator (the same brand matching as [setting]). */
    fun isSubscribed(operator: String?): Boolean {
        if (operator == null || cardTokens.isEmpty()) return false
        return subscribedMemo.getOrPut(operator) {
            if (normalize(operator) in cardKeys) true else {
                val t = brandTokens(operator)
                t.isNotEmpty() && cardTokens.any { sameBrand(t, it) }
            }
        }
    }

    fun isUsable(operator: String?): Boolean {
        if (!restrictToUsable) return true
        if (operator == null) return false
        val s = setting(operator)
        val required = s?.requiredCards.orEmpty().map { normalize(it) }
        if (required.isNotEmpty()) return required.any { it in cardKeys }
        // An operator the user marked as preferred is one they can pay at
        if (s?.mode == OperatorMode.PREFER) return true
        return isSubscribed(operator) || s?.tariff != null
    }

    /** The mode that counts for planning: unusable operators are EXCLUDE. */
    fun effectiveMode(operator: String?): OperatorMode {
        val explicit = setting(operator)?.mode ?: OperatorMode.NEUTRAL
        if (explicit == OperatorMode.EXCLUDE) return OperatorMode.EXCLUDE
        if (!isUsable(operator)) return OperatorMode.EXCLUDE
        return explicit
    }

    /** What the planner weighs: [effectiveMode], and a neutral operator the user has a card or subscription for counts as preferred. */
    fun planningMode(operator: String?): OperatorMode {
        val m = effectiveMode(operator)
        return if (m == OperatorMode.NEUTRAL && isSubscribed(operator)) OperatorMode.PREFER else m
    }

    fun tariffFor(operator: String?): Tariff? = setting(operator)?.tariff

    companion object {
        val NONE = OperatorPreferences()
        private val NO_SETTING = Any()

        /** Lower case letters and digits only, so "EnBW mobility+" and "enbw Mobility" match. */
        fun normalize(name: String): String = name.lowercase().filter { it.isLetterOrDigit() }

        // Legal forms and filler that differ between the spellings of one operator
        private val FILLER = setOf("gmbh", "mbh", "ag", "kg", "ohg", "se", "co", "und", "and", "ltd", "bv", "sa", "srl", "inc", "ev", "the")

        // A one-word name this general is not a brand: it must match exactly
        private val GENERIC = setOf("stadtwerke", "energie", "energy", "charging", "ladestation", "ladestationen", "parking", "hotel", "e", "park")

        private val SPLIT = Regex("[^\\p{L}\\p{N}]+")

        /** The brand words of an operator name: lower case, dots inside a word dropped ("E.ON" is "eon"), legal forms removed. */
        internal fun brandTokens(name: String): List<String> =
            name.lowercase().replace(".", "").split(SPLIT).filter { it.isNotEmpty() && it !in FILLER }

        /** Same brand: one word list is the start of the other (a one-word generic name only matches exactly). */
        internal fun sameBrand(a: List<String>, b: List<String>): Boolean {
            val n = min(a.size, b.size)
            if (n == 0) return false
            for (i in 0 until n) if (a[i] != b[i]) return false
            if (a.size != b.size && n == 1 && a[0] in GENERIC) return false
            return a[0].length >= 2
        }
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
        // The price known on the charger: an energy price, or only a time price (also a price)
        val p = charger.price
        val siteKwh = p?.perKwh?.takeIf { it.isFinite() && it >= 0.0 }
        val siteMinute = p?.perMinute?.takeIf { it.isFinite() && it > 0.0 }
        if (p != null && (siteKwh != null || siteMinute != null)) {
            // The site's time price wins; without one the operator tariff's time price still applies
            val minuteRate = siteMinute ?: perMin
            return StopCost((siteKwh ?: 0.0) * gridKwh + minuteRate * chargeMinutes + p.perSession + sessionOp, false, PriceSource.CHARGER_PRICE)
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
