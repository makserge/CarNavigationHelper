package com.smsoft.carnavigationhelper.vehicle

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.smsoft.carnavigationhelper.repository.privateDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

data class VehicleConfig(
    val choice: AdapterChoice,
    // Bonded adapter (set by the pairing button). Null = none paired
    val adapterAddress: String?,
    val adapterName: String?,
    // Bond generation the adapter advertised when this device paired (see AdapterWire.GEN_STEP_ON_BOND); a different one later means the adapter was paired with another device since. Null = unknown
    val adapterGen: Int? = null,
)

// Vehicle settings in DataStore. The adapter choice is a normal setting (user_prefs, backed up, default Mock); the
// paired adapter's address and name live in the private file that backups leave out, because a bond does not move to
// another phone with a restore.
@Singleton
class VehicleSettings @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    @ApplicationContext context: Context,
) {
    private val privateStore: DataStore<Preferences> = context.privateDataStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun Flow<Preferences>.safe(): Flow<Preferences> = catch { e ->
        if (e is IOException) emit(emptyPreferences()) else throw e
    }

    // null until both files are read, so nobody connects to the wrong source during the first milliseconds
    val config: StateFlow<VehicleConfig?> = combine(dataStore.data.safe(), privateStore.data.safe()) { prefs, priv ->
        VehicleConfig(
            choice = AdapterChoice.fromStored(prefs[ADAPTER_CHOICE]),
            adapterAddress = priv[ADAPTER_ADDRESS]?.takeIf { it.isNotBlank() },
            adapterName = priv[ADAPTER_NAME]?.takeIf { it.isNotBlank() },
            adapterGen = priv[ADAPTER_GEN],
        )
    }.map<VehicleConfig, VehicleConfig?> { it }.stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun setChoice(choice: AdapterChoice) {
        dataStore.edit { it[ADAPTER_CHOICE] = choice.stored }
    }

    suspend fun setPaired(address: String, name: String?, gen: Int? = null) {
        privateStore.edit {
            it[ADAPTER_ADDRESS] = address
            if (gen == null) it.remove(ADAPTER_GEN) else it[ADAPTER_GEN] = gen
            if (name.isNullOrBlank()) it.remove(ADAPTER_NAME) else it[ADAPTER_NAME] = name
        }
    }

    suspend fun clearPaired() {
        privateStore.edit {
            it.remove(ADAPTER_ADDRESS)
            it.remove(ADAPTER_NAME)
            it.remove(ADAPTER_GEN)
        }
    }

    companion object {
        val ADAPTER_CHOICE = stringPreferencesKey("vehicle_adapter")
        val ADAPTER_ADDRESS = stringPreferencesKey("vehicle_adapter_address")
        val ADAPTER_NAME = stringPreferencesKey("vehicle_adapter_name")
        val ADAPTER_GEN = intPreferencesKey("vehicle_adapter_gen")
    }
}
