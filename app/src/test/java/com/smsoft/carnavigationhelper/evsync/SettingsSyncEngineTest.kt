package com.smsoft.carnavigationhelper.evsync

import com.smsoft.carnavigationhelper.nav.ev.BatterySetting
import com.smsoft.carnavigationhelper.nav.ev.DefaultTariff
import com.smsoft.carnavigationhelper.nav.ev.EvVehicleChoice
import com.smsoft.carnavigationhelper.nav.ev.OperatorMode
import com.smsoft.carnavigationhelper.nav.ev.OperatorPreferences
import com.smsoft.carnavigationhelper.nav.ev.OperatorSetting
import com.smsoft.carnavigationhelper.nav.ev.Tariff
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NOW = 1_800_000_000_000L

private fun op(mode: OperatorMode = OperatorMode.NEUTRAL, ac: Double? = null, at: Long = 0L, note: String? = null) =
    OperatorSetting(mode, ac?.let { Tariff(acPerKwh = it) }, emptySet(), note, at)

private fun doc(
    ops: Map<String, OperatorSetting> = emptyMap(),
    cards: Set<String> = emptySet(),
    default: DefaultTariff? = null,
    battery: BatterySetting = BatterySetting(),
    restrict: Boolean = false,
    stamps: Map<String, Long> = emptyMap(),
): JsonObject = EvSettingsDoc.build(EvLocalSettings(OperatorPreferences(ops, cards, default, restrict), battery, stamps))

private class FakeApi(var remote: RemoteDoc = RemoteDoc(0, doc())) : EvSettingsApi {
    var getResult: EvFetchResult? = null
    var putResults = ArrayDeque<EvPutResult>()
    val puts = ArrayList<Pair<Int, JsonObject>>()
    var gets = 0

    override fun get(): EvFetchResult {
        gets++
        return getResult ?: EvFetchResult.Ok(remote)
    }

    override fun put(baseRevision: Int, settings: JsonObject): EvPutResult {
        puts += baseRevision to settings
        putResults.removeFirstOrNull()?.let {
            if (it is EvPutResult.Conflict) remote = it.current
            return it
        }
        if (baseRevision != remote.revision) return EvPutResult.Conflict(remote)
        remote = RemoteDoc(remote.revision + 1, settings)
        return EvPutResult.Ok(remote)
    }
}

private class FakeState(var base: SyncBase = SyncBase(0, EvSettingsDoc.EMPTY)) : EvSyncState {
    var saves = 0
    override fun load() = base
    override fun save(base: SyncBase) {
        this.base = base
        saves++
    }
}

private class FakeLocal(var current: JsonObject = doc()) : EvLocalStore {
    var writes = 0
    var refuse = false
    override fun read() = current
    override fun writeIfUnchanged(expected: JsonObject, new: JsonObject): Boolean {
        if (refuse || expected != current) return false
        current = new
        writes++
        return true
    }
}

class SettingsSyncEngineTest {
    private fun engine(api: FakeApi, state: FakeState, local: FakeLocal) = SettingsSyncEngine(api, state, local) { NOW }

    @Test
    fun bothUnchangedDoesNothing() {
        val api = FakeApi()
        val state = FakeState()
        val local = FakeLocal()
        assertEquals(SyncStatus.UP_TO_DATE, engine(api, state, local).sync().status)
        assertTrue(api.puts.isEmpty())
        assertEquals(0, state.saves)
    }

    @Test
    fun localChangedPushesWithTheBaseRevision() {
        val mine = doc(ops = mapOf("Ionity" to op(OperatorMode.AVOID, 0.5, NOW - 10)), stamps = mapOf("cards" to 5L))
        val api = FakeApi()
        val state = FakeState()
        val local = FakeLocal(mine)
        assertEquals(SyncStatus.PUSHED, engine(api, state, local).sync().status)
        assertEquals(listOf(0 to mine), api.puts)
        assertEquals(SyncBase(1, mine), state.base)
        // The next run has nothing to do
        assertEquals(SyncStatus.UP_TO_DATE, engine(api, state, local).sync().status)
        assertEquals(1, api.puts.size)
    }

    @Test
    fun remoteNewerAndLocalUnchangedIsAdopted() {
        val theirs = doc(ops = mapOf("Ionity" to op(OperatorMode.PREFER, 0.4, 100)), cards = setOf("EnBW"),
            battery = BatterySetting(EvVehicleChoice.ID3_77, 70.0))
        val api = FakeApi(RemoteDoc(4, theirs))
        val state = FakeState(SyncBase(3, doc()))
        val local = FakeLocal(doc())
        assertEquals(SyncStatus.ADOPTED, engine(api, state, local).sync().status)
        assertEquals(theirs, local.current)
        assertTrue(api.puts.isEmpty())
        assertEquals(SyncBase(4, theirs), state.base)
    }

    @Test
    fun newPhoneAdoptsTheBoxEvenWithDefaultLocalSettings() {
        val theirs = doc(ops = mapOf("EnBW" to op(OperatorMode.PREFER, 0.5, 100)), default = DefaultTariff(0.5, 0.6, 1.0))
        val api = FakeApi(RemoteDoc(7, theirs))
        val state = FakeState()
        val local = FakeLocal()
        assertEquals(SyncStatus.ADOPTED, engine(api, state, local).sync().status)
        assertEquals(theirs, local.current)
        assertTrue(api.puts.isEmpty())
    }

    @Test
    fun emptyRemoteGetsTheLocalSettings() {
        val mine = doc(cards = setOf("EnBW"), stamps = mapOf("cards" to 9L))
        val api = FakeApi(RemoteDoc(0, JsonObject(emptyMap())))
        assertEquals(SyncStatus.PUSHED, engine(api, FakeState(), FakeLocal(mine)).sync().status)
        assertEquals(0, api.puts.single().first)
    }

    @Test
    fun aBoxThatLostItsDataGetsTheLocalSettingsAgain() {
        val mine = doc(cards = setOf("EnBW"), stamps = mapOf("cards" to 9L))
        val api = FakeApi(RemoteDoc(0, JsonObject(emptyMap())))
        val state = FakeState(SyncBase(5, mine))
        val local = FakeLocal(mine)
        assertEquals(SyncStatus.PUSHED, engine(api, state, local).sync().status)
        assertEquals(mine, local.current)
        assertEquals(0, api.puts.single().first)
        assertEquals(1, state.base.revision)
    }

    @Test
    fun aBoxThatLostItsDataDoesNotWipeTheLocalSettingsWhenNothingChanged() {
        val mine = doc(cards = setOf("EnBW"))
        val api = FakeApi(RemoteDoc(0, JsonObject(emptyMap())))
        val state = FakeState(SyncBase(5, mine))
        val local = FakeLocal(mine)
        engine(api, state, local).sync()
        assertEquals(mine, local.current)
    }

    @Test
    fun bothChangedDifferentOperatorsAreUnited() {
        val base = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.1, 10)))
        val mine = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.1, 10), "B" to op(OperatorMode.AVOID, 0.2, 50)))
        val theirs = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.1, 10), "C" to op(OperatorMode.EXCLUDE, null, 60)))
        val api = FakeApi(RemoteDoc(2, theirs))
        val state = FakeState(SyncBase(1, base))
        val local = FakeLocal(mine)
        assertEquals(SyncStatus.MERGED, engine(api, state, local).sync().status)
        val ops = EvSettingsDoc.operators(local.current).keys
        assertEquals(setOf("A", "B", "C"), ops)
        assertEquals(2, api.puts.single().first)
        assertEquals(local.current, api.puts.single().second)
        assertEquals(SyncBase(3, local.current), state.base)
    }

    @Test
    fun sameOperatorChangedOnBothSidesTheNewerUpdatedAtWins() {
        val base = doc(ops = mapOf("A" to op(OperatorMode.NEUTRAL, 0.1, 10)))
        fun run(localAt: Long, remoteAt: Long): OperatorSetting {
            val mine = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.3, localAt)))
            val theirs = doc(ops = mapOf("A" to op(OperatorMode.AVOID, 0.4, remoteAt)))
            val local = FakeLocal(mine)
            engine(FakeApi(RemoteDoc(2, theirs)), FakeState(SyncBase(1, base)), local).sync()
            return com.smsoft.carnavigationhelper.nav.ev.OperatorPrefsCodec.decodeEntry(EvSettingsDoc.operators(local.current).getValue("A"))
        }
        assertEquals(OperatorMode.PREFER, run(200, 100).mode)
        assertEquals(OperatorMode.AVOID, run(100, 200).mode)
        // A tie goes to the add-on
        assertEquals(OperatorMode.AVOID, run(100, 100).mode)
    }

    @Test
    fun anOperatorEditedOnlyOnOneSideKeepsThatEditEvenWithAnOlderStamp() {
        val base = doc(ops = mapOf("A" to op(OperatorMode.NEUTRAL, 0.1, 10), "B" to op(OperatorMode.NEUTRAL, 0.1, 10)))
        // local edits A (old stamp), remote edits B (newer stamp)
        val mine = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.1, 20), "B" to op(OperatorMode.NEUTRAL, 0.1, 10)))
        val theirs = doc(ops = mapOf("A" to op(OperatorMode.NEUTRAL, 0.1, 10), "B" to op(OperatorMode.AVOID, 0.1, 999)))
        val local = FakeLocal(mine)
        engine(FakeApi(RemoteDoc(2, theirs)), FakeState(SyncBase(1, base)), local).sync()
        val ops = EvSettingsDoc.operators(local.current)
        assertEquals("PREFER", ops.getValue("A")["mode"].toString().trim('"'))
        assertEquals("AVOID", ops.getValue("B")["mode"].toString().trim('"'))
    }

    @Test
    fun removalLosesAgainstALaterEditAndWinsAgainstAnEarlierOne() {
        val base = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.1, 10)))
        fun run(removedAt: Long, editedAt: Long): Set<String> {
            val mine = doc(stamps = mapOf(EvSettingsDoc.DELETED_PREFIX + "A" to removedAt))
            val theirs = doc(ops = mapOf("A" to op(OperatorMode.AVOID, 0.2, editedAt)))
            val local = FakeLocal(mine)
            engine(FakeApi(RemoteDoc(2, theirs)), FakeState(SyncBase(1, base)), local).sync()
            return EvSettingsDoc.operators(local.current).keys
        }
        assertEquals(emptySet<String>(), run(removedAt = 500, editedAt = 100))
        assertEquals(setOf("A"), run(removedAt = 100, editedAt = 500))
    }

    @Test
    fun removalOnTheOtherSideIsAdoptedWhenLocalIsUntouched() {
        val base = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.1, 10), "B" to op(OperatorMode.AVOID, 0.1, 10)))
        val mine = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.1, 10), "B" to op(OperatorMode.AVOID, 0.1, 10)),
            cards = setOf("X"), stamps = mapOf("cards" to 50L))
        val theirs = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.1, 10)), stamps = mapOf(EvSettingsDoc.DELETED_PREFIX + "B" to 60L))
        val local = FakeLocal(mine)
        engine(FakeApi(RemoteDoc(2, theirs)), FakeState(SyncBase(1, base)), local).sync()
        assertEquals(setOf("A"), EvSettingsDoc.operators(local.current).keys)
        assertEquals(setOf("X"), EvSettingsDoc.parse(local.current).prefs.ownedCards)
    }

    @Test
    fun groupsMergeByTheirOwnStamp() {
        val base = doc()
        val mine = doc(cards = setOf("Mine"), battery = BatterySetting(EvVehicleChoice.ID3_77), stamps = mapOf("cards" to 300L, "vehicle" to 100L))
        val theirs = doc(cards = setOf("Theirs"), battery = BatterySetting(EvVehicleChoice.ID3_58, 60.0),
            stamps = mapOf("cards" to 200L, "battery" to 400L))
        val local = FakeLocal(mine)
        engine(FakeApi(RemoteDoc(2, theirs)), FakeState(SyncBase(1, base)), local).sync()
        val merged = EvSettingsDoc.parse(local.current)
        assertEquals(setOf("Mine"), merged.prefs.ownedCards)
        assertEquals(60.0, merged.battery.customKwh!!, 0.0)
        assertEquals(EvVehicleChoice.ID3_77, merged.battery.choice)
    }

    @Test
    fun aRemoteClockFarInTheFutureDoesNotWinForever() {
        val base = doc(ops = mapOf("A" to op(OperatorMode.NEUTRAL, 0.1, 10)))
        val mine = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.3, NOW + SettingsSyncEngine.MAX_FUTURE_MS + 1000)))
        val theirs = doc(ops = mapOf("A" to op(OperatorMode.AVOID, 0.4, NOW + 365L * 24 * 3600 * 1000)))
        val local = FakeLocal(mine)
        engine(FakeApi(RemoteDoc(2, theirs)), FakeState(SyncBase(1, base)), local).sync()
        // Both stamps are cut to now plus a day: a tie, and a tie goes to the add-on
        assertEquals(OperatorMode.AVOID, EvSettingsDoc.parse(local.current).prefs.settings.getValue("A").mode)
        // A local stamp a few minutes ahead of the remote one still wins
        val local2 = FakeLocal(doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.3, NOW + 300_000))))
        val theirs2 = doc(ops = mapOf("A" to op(OperatorMode.AVOID, 0.4, NOW)))
        engine(FakeApi(RemoteDoc(2, theirs2)), FakeState(SyncBase(1, base)), local2).sync()
        assertEquals(OperatorMode.PREFER, EvSettingsDoc.parse(local2.current).prefs.settings.getValue("A").mode)
    }

    @Test
    fun mergeThatEqualsTheRemoteSendsNothing() {
        val base = doc(cards = setOf("A"), stamps = mapOf("cards" to 1L))
        val mine = doc(cards = setOf("A", "B"), stamps = mapOf("cards" to 10L))
        val theirs = doc(cards = setOf("A", "B"), stamps = mapOf("cards" to 20L))
        val api = FakeApi(RemoteDoc(2, theirs))
        val state = FakeState(SyncBase(1, base))
        assertEquals(SyncStatus.MERGED, engine(api, state, FakeLocal(mine)).sync().status)
        assertTrue(api.puts.isEmpty())
        assertEquals(2, state.base.revision)
    }

    @Test
    fun conflictIsRefetchedAndRetriedOnce() {
        val mine = doc(cards = setOf("Mine"), stamps = mapOf("cards" to 100L))
        val concurrent = doc(ops = mapOf("Z" to op(OperatorMode.AVOID, 0.9, 200)))
        val api = FakeApi(RemoteDoc(0, doc()))
        // The first PUT loses against a write that happened after our GET
        api.putResults.add(EvPutResult.Conflict(RemoteDoc(1, concurrent)))
        val state = FakeState()
        val local = FakeLocal(mine)
        val report = engine(api, state, local).sync()
        assertEquals(SyncStatus.MERGED, report.status)
        assertEquals(2, api.puts.size)
        assertEquals(1, api.puts[1].first)
        val merged = EvSettingsDoc.parse(local.current)
        assertEquals(setOf("Z"), merged.prefs.settings.keys)
        assertEquals(setOf("Mine"), merged.prefs.ownedCards)
        assertEquals(2, state.base.revision)
    }

    @Test
    fun aSecondConflictIsLeftToTheNextTrigger() {
        val mine = doc(cards = setOf("Mine"), stamps = mapOf("cards" to 100L))
        val api = FakeApi(RemoteDoc(0, doc()))
        api.putResults.add(EvPutResult.Conflict(RemoteDoc(1, doc())))
        api.putResults.add(EvPutResult.Conflict(RemoteDoc(2, doc())))
        val state = FakeState()
        val report = engine(api, state, FakeLocal(mine)).sync()
        assertEquals(SyncStatus.CONFLICT, report.status)
        assertEquals(2, api.puts.size)
        assertEquals(0, state.saves)
    }

    @Test
    fun networkAndServerErrorsAreSilentAndChangeNothing() {
        val mine = doc(cards = setOf("Mine"), stamps = mapOf("cards" to 100L))
        val cases = listOf(
            EvFetchResult.NetworkError("down") to SyncStatus.NETWORK,
            EvFetchResult.ServerError(500) to SyncStatus.SERVER,
            EvFetchResult.Unauthorized to SyncStatus.UNAUTHORIZED,
            EvFetchResult.NotSupported to SyncStatus.NOT_SUPPORTED,
            EvFetchResult.Malformed to SyncStatus.MALFORMED,
        )
        for ((fetch, expected) in cases) {
            val api = FakeApi().also { it.getResult = fetch }
            val state = FakeState()
            val local = FakeLocal(mine)
            val report = engine(api, state, local).sync()
            assertEquals(expected, report.status)
            assertFalse(report.status.ok)
            assertEquals(mine, local.current)
            assertEquals(0, state.saves)
            assertTrue(api.puts.isEmpty())
        }
    }

    @Test
    fun putFailuresKeepTheBaseSoTheNextRunTriesAgain() {
        val mine = doc(cards = setOf("Mine"), stamps = mapOf("cards" to 100L))
        val cases = listOf(
            EvPutResult.NetworkError("x") to SyncStatus.NETWORK,
            EvPutResult.ServerError(503) to SyncStatus.SERVER,
            EvPutResult.Rejected to SyncStatus.REJECTED,
            EvPutResult.Unauthorized to SyncStatus.UNAUTHORIZED,
            EvPutResult.Malformed to SyncStatus.MALFORMED,
            EvPutResult.NotSupported to SyncStatus.NOT_SUPPORTED,
        )
        for ((put, expected) in cases) {
            val api = FakeApi().also { it.putResults.add(put) }
            val state = FakeState()
            assertEquals(expected, engine(api, state, FakeLocal(mine)).sync().status)
            assertEquals(0, state.saves)
        }
    }

    @Test
    fun aLocalEditDuringTheRunIsNotOverwritten() {
        val theirs = doc(cards = setOf("Theirs"), stamps = mapOf("cards" to 100L))
        val api = FakeApi(RemoteDoc(1, theirs))
        val state = FakeState()
        val local = FakeLocal().also { it.refuse = true }
        assertEquals(SyncStatus.LOCAL_CHANGED, engine(api, state, local).sync().status)
        assertEquals(0, state.saves)
    }

    @Test
    fun malformedRemoteContentIsReadTolerantly() {
        // Valid JSON with garbage inside: unknown keys and broken entries are dropped, nothing crashes
        val garbage = EvSettingsDoc.parseText(
            """{"operators":{"A":5,"B":{"mode":"WEIRD","tariff":{"ac":"x"}}},"cards":"no","battery":{"custom_kwh":9999},"vehicle":7,"zzz":1}""",
        )!!
        val local = FakeLocal()
        val report = engine(FakeApi(RemoteDoc(1, garbage)), FakeState(), local).sync()
        assertEquals(SyncStatus.ADOPTED, report.status)
        val parsed = EvSettingsDoc.parse(local.current)
        assertEquals(setOf("B"), parsed.prefs.settings.keys)
        assertEquals(OperatorMode.NEUTRAL, parsed.prefs.settings.getValue("B").mode)
        assertNull(parsed.battery.customKwh)
        assertEquals(EvVehicleChoice.ID3_58, parsed.battery.choice)
    }

    @Test
    fun mergeIsStableWhenRunAgain() {
        val base = doc(ops = mapOf("A" to op(OperatorMode.NEUTRAL, 0.1, 10)))
        val mine = doc(ops = mapOf("A" to op(OperatorMode.PREFER, 0.3, 200), "B" to op(OperatorMode.AVOID, null, 50)), cards = setOf("X"), stamps = mapOf("cards" to 9L))
        val theirs = doc(ops = mapOf("A" to op(OperatorMode.AVOID, 0.4, 100)), cards = setOf("Y"), stamps = mapOf("cards" to 8L))
        val once = SettingsSyncEngine.merge(base, mine, theirs, NOW)
        val twice = SettingsSyncEngine.merge(base, once, theirs, NOW)
        assertEquals(once, twice)
    }
}
