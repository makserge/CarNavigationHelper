package com.smsoft.carnavigationhelper.nav.ev.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.nav.ev.BoundingBox
import com.smsoft.carnavigationhelper.nav.ev.BuiltinOperators
import com.smsoft.carnavigationhelper.nav.ev.Charger
import com.smsoft.carnavigationhelper.nav.ev.ChargerDb
import com.smsoft.carnavigationhelper.nav.ev.ChargerRow
import com.smsoft.carnavigationhelper.nav.ev.ChargerSource
import com.smsoft.carnavigationhelper.nav.ev.EvNavigation
import com.smsoft.carnavigationhelper.nav.ev.EvVehicleChoice
import com.smsoft.carnavigationhelper.nav.ev.LiveVehicle
import com.smsoft.carnavigationhelper.nav.ev.LiveVehicleSource
import com.smsoft.carnavigationhelper.nav.ev.OperatorCatalog
import com.smsoft.carnavigationhelper.nav.ev.OperatorInfo
import com.smsoft.carnavigationhelper.nav.ev.OperatorPrefsCodec
import com.smsoft.carnavigationhelper.nav.ev.OperatorPreferences
import com.smsoft.carnavigationhelper.vehicle.Freshness
import com.smsoft.carnavigationhelper.vehicle.PollProfile
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import dagger.hilt.android.qualifiers.ApplicationContext
import com.smsoft.carnavigationhelper.nav.ev.BatteryCapacity
import com.smsoft.carnavigationhelper.nav.ev.BatterySetting
import com.smsoft.carnavigationhelper.nav.ev.MaxCharge
import com.smsoft.carnavigationhelper.evsync.EvLocalSettings
import com.smsoft.carnavigationhelper.evsync.EvSettingsDoc
import com.smsoft.carnavigationhelper.evsync.EvStamping
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withTimeoutOrNull
import com.smsoft.carnavigationhelper.vehicle.VehiclePollingGuard
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Where the charger databases (*.sqlite) live: getExternalFilesDir("chargers"). */
object ChargerStore {
    fun dir(context: Context): File {
        val d = context.getExternalFilesDir("chargers") ?: File(context.filesDir, "chargers")
        d.mkdirs()
        return d
    }

    fun files(dir: File): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".sqlite") }?.sortedBy { it.name } ?: emptyList()
}

/**
 * Reads every *.sqlite in the chargers directory (read-only). The schema is in tools/CHARGER_DB.md. Missing files, missing
 * optional columns and broken files are tolerated; a charger id that is in several files is returned once (first file wins).
 */
class SqliteChargerSource(private val dirProvider: () -> File) : ChargerSource, OperatorCatalog {
    constructor(context: Context) : this({ ChargerStore.dir(context) })

    override val id: String = "sqlite"
    override val displayName: String = "Charger database"

    fun hasData(): Boolean = ChargerStore.files(dirProvider()).isNotEmpty()

    override fun chargersIn(box: BoundingBox): List<Charger> {
        val seen = HashSet<String>()
        val out = ArrayList<Charger>()
        for (f in ChargerStore.files(dirProvider())) {
            for (c in queryFile(f, box)) if (seen.add(c.id)) out += c
        }
        return out
    }

    override fun operators(): List<OperatorInfo> {
        val counts = LinkedHashMap<String, Int>()
        for (f in ChargerStore.files(dirProvider())) {
            try {
                open(f).use { db ->
                    if (!ChargerDb.usable(columns(db))) return@use
                    if ("operator" !in columns(db)) return@use
                    db.rawQuery(ChargerDb.OPERATORS_SQL, null).use { c ->
                        while (c.moveToNext()) {
                            val name = c.getString(0)?.trim().orEmpty()
                            if (name.isNotEmpty()) counts[name] = (counts[name] ?: 0) + c.getInt(1)
                        }
                    }
                }
            } catch (e: Exception) {
                // A broken file must not hide the operators of the others
            }
        }
        return counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { OperatorInfo(it.key, it.value) }
    }

    private fun open(f: File): SQLiteDatabase =
        SQLiteDatabase.openDatabase(f.absolutePath, null, SQLiteDatabase.OPEN_READONLY)

    private fun columns(db: SQLiteDatabase): Set<String> =
        db.rawQuery("PRAGMA table_info(${ChargerDb.TABLE})", null).use { c ->
            val set = HashSet<String>()
            while (c.moveToNext()) set += c.getString(1)
            set
        }

    private fun queryFile(f: File, box: BoundingBox): List<Charger> = try {
        open(f).use { db ->
            val cols = columns(db)
            if (!ChargerDb.usable(cols)) return@use emptyList()
            db.rawQuery(ChargerDb.selectSql(cols), ChargerDb.selectArgs(box)).use { c ->
                val list = ArrayList<Charger>()
                while (c.moveToNext()) {
                    val row = ChargerRow(
                        id = c.getString(0), name = c.getString(1), operator = c.getString(2),
                        lat = c.getDouble(3), lon = c.getDouble(4),
                        maxKw = if (c.isNull(5)) null else c.getDouble(5),
                        points = if (c.isNull(6)) null else c.getInt(6),
                        connectors = c.getString(7),
                        motorway = !c.isNull(8) && c.getInt(8) != 0,
                    )
                    ChargerDb.toCharger(row)?.let { list += it }
                }
                list
            }
        }
    } catch (e: Exception) {
        emptyList()
    }
}

/** The operator list for the screen: the installed database, or the built-in list as fallback. */
data class OperatorListing(val operators: List<OperatorInfo>, val builtIn: Boolean)

fun OperatorCatalog.listing(): OperatorListing {
    val real = try {
        operators()
    } catch (e: Exception) {
        emptyList()
    }
    return if (real.isNotEmpty()) OperatorListing(real, false) else OperatorListing(BuiltinOperators.list, true)
}

/** EV planner settings in DataStore: operator preferences (JSON), vehicle choice, "enable EV planning". */
@Singleton
class EvPreferencesRepository @Inject constructor(private val dataStore: DataStore<Preferences>) {
    private fun Flow<Preferences>.safe(): Flow<Preferences> = catch { e ->
        if (e is IOException) emit(emptyPreferences()) else throw e
    }

    val operatorPrefs: Flow<OperatorPreferences> =
        dataStore.data.safe().map { OperatorPrefsCodec.decode(it[OPERATOR_PREFS]) }
    val vehicle: Flow<EvVehicleChoice> = dataStore.data.safe().map { EvVehicleChoice.fromStored(it[VEHICLE]) }
    val enabled: Flow<Boolean> = dataStore.data.safe().map { it[ENABLED] ?: DEFAULT_ENABLED }

    /** The one battery capacity setting (preset plus optional custom kWh): planner profile and trip energy use it. */
    val battery: Flow<BatterySetting> = dataStore.data.safe().map {
        BatterySetting(EvVehicleChoice.fromStored(it[VEHICLE]), it[CUSTOM_KWH]?.takeIf { v -> BatteryCapacity.isValid(v) })
    }

    private val batteryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The current usable capacity in kWh for code that needs it synchronously (the trip recorder). */
    val batteryKwh: StateFlow<Double> = battery.map { it.usableKwh }
        .stateIn(batteryScope, SharingStarted.Eagerly, BatteryCapacity.DEFAULT_KWH)

    /** Epoch ms source of the edit stamps (replaced in tests). */
    internal var clock: () -> Long = System::currentTimeMillis

    /** The settings that are synced with the add-on, as a canonical document (see [EvSettingsDoc]). */
    val syncDocument: Flow<JsonObject> = dataStore.data.safe().map { snapshotOf(it) }.distinctUntilChanged()

    suspend fun syncSnapshot(): JsonObject = snapshotOf(dataStore.data.safe().first())

    /**
     * Stores [new] (a synced document) without stamping it as a local edit, but only when the settings still are
     * [expected]: a user edit that came in meanwhile wins and is synced by the next run.
     */
    suspend fun replaceSynced(expected: JsonObject, new: JsonObject): Boolean {
        var done = false
        dataStore.edit { prefs ->
            if (snapshotOf(prefs) != expected) return@edit
            val doc = EvSettingsDoc.parse(new)
            prefs[OPERATOR_PREFS] = OperatorPrefsCodec.encode(doc.prefs)
            prefs[VEHICLE] = doc.battery.choice.stored
            val custom = doc.battery.customKwh
            if (custom != null) prefs[CUSTOM_KWH] = custom else prefs.remove(CUSTOM_KWH)
            prefs[SYNC_STAMPS] = EvStamping.encodeStamps(doc.stamps)
            done = true
        }
        return done
    }

    private fun snapshotOf(prefs: Preferences): JsonObject = EvSettingsDoc.build(
        EvLocalSettings(
            prefs = OperatorPrefsCodec.decode(prefs[OPERATOR_PREFS]),
            battery = BatterySetting(
                EvVehicleChoice.fromStored(prefs[VEHICLE]),
                prefs[CUSTOM_KWH]?.takeIf { v -> BatteryCapacity.isValid(v) },
            ),
            stamps = EvStamping.decodeStamps(prefs[SYNC_STAMPS]),
        ),
    )

    suspend fun saveOperatorPrefs(p: OperatorPreferences) {
        dataStore.edit { prefs ->
            val old = OperatorPrefsCodec.decode(prefs[OPERATOR_PREFS])
            val (stamped, stamps) = EvStamping.stamp(old, p, EvStamping.decodeStamps(prefs[SYNC_STAMPS]), clock())
            prefs[OPERATOR_PREFS] = OperatorPrefsCodec.encode(stamped)
            prefs[SYNC_STAMPS] = EvStamping.encodeStamps(stamps)
        }
    }

    suspend fun setVehicle(v: EvVehicleChoice) {
        dataStore.edit { prefs ->
            if (EvVehicleChoice.fromStored(prefs[VEHICLE]) != v) stampGroup(prefs, EvSettingsDoc.VEHICLE)
            prefs[VEHICLE] = v.stored
        }
    }

    private fun stampGroup(prefs: androidx.datastore.preferences.core.MutablePreferences, group: String) {
        val stamps = EvStamping.decodeStamps(prefs[SYNC_STAMPS]) + (group to clock())
        prefs[SYNC_STAMPS] = EvStamping.encodeStamps(stamps)
    }

    /** Null or an invalid value removes the custom capacity (the preset applies). */
    suspend fun setCustomKwh(kwh: Double?) {
        dataStore.edit { prefs ->
            val new = kwh?.takeIf { BatteryCapacity.isValid(it) }
            if (prefs[CUSTOM_KWH]?.takeIf { BatteryCapacity.isValid(it) } != new) stampGroup(prefs, EvSettingsDoc.BATTERY)
            if (new != null) {
                prefs[CUSTOM_KWH] = new
            } else {
                prefs.remove(CUSTOM_KWH)
            }
        }
    }

    suspend fun setEnabled(on: Boolean) {
        dataStore.edit { it[ENABLED] = on }
    }

    /** The maximum charge target of the planner as a fraction (0.7..1.0); not synced. */
    val maxChargeFrac: Flow<Double> = dataStore.data.safe().map { MaxCharge.fraction(it[MAX_CHARGE_PCT]) }

    suspend fun setMaxChargePercent(percent: Int) {
        dataStore.edit { it[MAX_CHARGE_PCT] = MaxCharge.normalize(percent) }
    }

    /** The home electricity price (EUR/kWh) for the total trip cost; null = not set (the default tariff AC price applies). Not synced. */
    val homePriceEurPerKwh: Flow<Double?> = dataStore.data.safe().map { com.smsoft.carnavigationhelper.nav.ev.HomePrice.normalize(it[HOME_PRICE]) }

    /** Null or an invalid value removes the home price. */
    suspend fun setHomePriceEurPerKwh(eurPerKwh: Double?) {
        val v = com.smsoft.carnavigationhelper.nav.ev.HomePrice.normalize(eurPerKwh)
        dataStore.edit { if (v != null) it[HOME_PRICE] = v else it.remove(HOME_PRICE) }
    }

    private companion object {
        val MAX_CHARGE_PCT = intPreferencesKey("ev_max_charge_pct")
        val HOME_PRICE = doublePreferencesKey("ev_home_price_eur_kwh")
        val OPERATOR_PREFS = stringPreferencesKey("ev_operator_prefs")
        val VEHICLE = stringPreferencesKey("ev_vehicle")
        const val DEFAULT_ENABLED = true
        val ENABLED = booleanPreferencesKey("ev_planning_enabled")
        val CUSTOM_KWH = doublePreferencesKey("ev_custom_battery_kwh")
        val SYNC_STAMPS = stringPreferencesKey("ev_sync_stamps")
    }
}

/** [EvNavigation] on the real [NavigationController]. */
class NavigationControllerEvAdapter(private val controller: NavigationController) : EvNavigation {
    override val state: StateFlow<NavigationState> get() = controller.state
    override fun start(destination: RoutePoint) = controller.startLeg(destination)
    override fun startReplanned(destination: RoutePoint) = controller.startLeg(destination, keepDetours = true)
    override val avoid get() = controller.avoid
    override suspend fun currentFix() = controller.freshFix()
    override suspend fun resumeFix() = controller.freshFix(NavigationController.RESUME_WAIT_MS)
    override fun stop() = controller.stop()
    override suspend fun currentPosition(): RoutePoint? = controller.freshPosition()
}

/**
 * SOC and outside temperature from the [VehicleLink]. Only fresh, valid values count (stale ones are ignored: the
 * planner then asks for a manual SOC). Mock data is returned with [LiveVehicle.isMock] set.
 */
class VehicleLinkLiveSource(
    private val link: VehicleLink,
    private val clock: VehicleClock,
    private val store: com.smsoft.carnavigationhelper.nav.ev.LastSocStore? = null,
    private val wallMs: () -> Long = { System.currentTimeMillis() },
) : LiveVehicleSource {
    @Volatile private var remembered: com.smsoft.carnavigationhelper.nav.ev.LastKnownSoc? = null
    private var loaded = false

    // Every fresh non-mock SOC is kept (and persisted when it changed or the stored one is a minute old)
    private fun remember(socFrac: Double) {
        val now = wallMs()
        val before = lastKnown()
        val v = com.smsoft.carnavigationhelper.nav.ev.LastKnownSoc(socFrac, now)
        remembered = v
        val st = store
        if (st != null && (before == null || kotlin.math.abs(before.socFrac - socFrac) >= 0.001 || now - before.atWallMs >= 60_000L)) {
            runCatching { st.save(v) }
        }
    }

    override fun lastKnown(): com.smsoft.carnavigationhelper.nav.ev.LastKnownSoc? {
        remembered?.let { return it }
        if (!loaded) {
            loaded = true
            remembered = runCatching { store?.load() }.getOrNull()
        }
        return remembered
    }

    companion object {
        const val LIVE_TEMP_MIN_C = -50.0
        const val LIVE_TEMP_MAX_C = 60.0
    }

    /**
     * The planning read: asks for one short batch (the "ev-plan" wish, the EV set) and waits for a fresh SOC for [timeoutMs] at
     * most. The wish is withdrawn when the SOC arrives, after the timeout or when the caller is cancelled: it never keeps polling.
     */
    override suspend fun awaitCurrent(timeoutMs: Long): LiveVehicle? {
        current()?.let { return it }
        link.wantPolling(VehiclePollingGuard.OWNER_EV_PLAN, VehiclePollingGuard.EV_PROFILE)
        try {
            return withTimeoutOrNull(timeoutMs) {
                combine(link.signals, link.status) { _, _ -> current() }.first { it != null }
            }
        } finally {
            link.wantPolling(VehiclePollingGuard.OWNER_EV_PLAN, null)
        }
    }

    override fun current(): LiveVehicle? {
        val now = clock.nowMs()
        val profile = link.status.value?.let { s -> PollProfile.entries.firstOrNull { it.value == s.pollProfileRaw } }
        val signals = link.signals.value
        val soc = signals[SignalIds.SOC_DISPLAY] ?: return null
        if (soc.freshness(now, profile) != Freshness.FRESH) return null
        val pct = soc.physical ?: return null
        if (!pct.isFinite() || pct <= 0.0 || pct > 100.0) return null
        // A raw S16 of 0x8000 (-3276.8 C) or any implausible value must not reach the energy model
        val t = signals[SignalIds.OUTSIDE_TEMP]?.takeIf { it.freshness(now, profile) == Freshness.FRESH }?.physical
            ?.takeIf { it.isFinite() && it in LIVE_TEMP_MIN_C..LIVE_TEMP_MAX_C }
        val mock = link.dataIsMock.value || soc.isMock
        if (!mock) remember(pct / 100.0)
        return LiveVehicle(pct / 100.0, mock, t, ageMs = soc.ageMs(now) ?: 0L)
    }
}

/** The last known SOC in SharedPreferences (two numbers; written seldom). */
class PrefsLastSocStore(context: android.content.Context) : com.smsoft.carnavigationhelper.nav.ev.LastSocStore {
    private val prefs = context.applicationContext.getSharedPreferences("ev_last_soc", android.content.Context.MODE_PRIVATE)

    override fun load(): com.smsoft.carnavigationhelper.nav.ev.LastKnownSoc? {
        if (!prefs.contains("soc")) return null
        val soc = prefs.getFloat("soc", Float.NaN).toDouble()
        val at = prefs.getLong("at", 0L)
        return if (soc.isFinite() && soc > 0.0 && soc <= 1.0 && at > 0L) com.smsoft.carnavigationhelper.nav.ev.LastKnownSoc(soc, at) else null
    }

    override fun save(value: com.smsoft.carnavigationhelper.nav.ev.LastKnownSoc) {
        prefs.edit().putFloat("soc", value.socFrac.toFloat()).putLong("at", value.atWallMs).apply()
    }
}
