package com.smsoft.carnavigationhelper.vehicle.ui

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.data.usb.UsbVolumes
import com.smsoft.carnavigationhelper.data.usb.UsbWatcher
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.ev.EvTripController
import com.smsoft.carnavigationhelper.service.NavigationServiceRules
import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.CarState
import com.smsoft.carnavigationhelper.vehicle.SwitchingVehicleLink
import com.smsoft.carnavigationhelper.vehicle.VehicleConfig
import com.smsoft.carnavigationhelper.vehicle.VehicleSettings
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ota.AndroidOtaTransport
import com.smsoft.carnavigationhelper.vehicle.ota.OtaBlocker
import com.smsoft.carnavigationhelper.vehicle.ota.OtaClient
import com.smsoft.carnavigationhelper.vehicle.ota.OtaFolder
import com.smsoft.carnavigationhelper.vehicle.ota.OtaFormat
import com.smsoft.carnavigationhelper.vehicle.ota.OtaHolder
import com.smsoft.carnavigationhelper.vehicle.ota.OtaInfo
import com.smsoft.carnavigationhelper.vehicle.ota.OtaMockWarning
import com.smsoft.carnavigationhelper.vehicle.ota.OtaPackageEntry
import com.smsoft.carnavigationhelper.vehicle.ota.OtaPackageScanner
import com.smsoft.carnavigationhelper.vehicle.ota.OtaParse
import com.smsoft.carnavigationhelper.vehicle.ota.OtaPreflight
import com.smsoft.carnavigationhelper.vehicle.ota.OtaProbe
import com.smsoft.carnavigationhelper.vehicle.ota.OtaProblem
import com.smsoft.carnavigationhelper.vehicle.ota.OtaRunPhase
import com.smsoft.carnavigationhelper.vehicle.ota.OtaRunUi
import com.smsoft.carnavigationhelper.vehicle.ota.OtaScheduler
import com.smsoft.carnavigationhelper.vehicle.ota.OtaSource
import com.smsoft.carnavigationhelper.vehicle.ota.OtaStartInputs
import com.smsoft.carnavigationhelper.vehicle.ota.OtaStartRules
import com.smsoft.carnavigationhelper.vehicle.ota.OtaVersionText
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

// What the screen Settings > Vehicle > Adapter firmware shows (the decisions are in OtaStartRules, unit-tested)
data class FirmwareUiState(
    val choice: AdapterChoice = AdapterChoice.MOCK,
    val paired: Boolean = false,
    val adapterName: String? = null,
    val carState: CarState? = null,
    val navigating: Boolean = false,
    val checking: Boolean = false,
    val info: OtaInfo? = null,
    val checkProblem: OtaProblem? = null,
    val checkProblemCode: Int = 0,
    val packages: List<OtaPackageEntry> = emptyList(),
    val selectedPath: String? = null,
    val confirmed: Boolean = false,
    val startProblem: OtaProblem? = null,
    val run: OtaRunUi = OtaRunUi(),
    val folders: List<String> = emptyList(),
) {
    // The chosen package; without a choice the newest usable one
    val selected: OtaPackageEntry?
        get() = packages.firstOrNull { it.file.path == selectedPath }
            ?: packages.firstOrNull { it.usable && (info == null || it.isNewerThan(info)) }
            ?: packages.firstOrNull { it.usable }

    val inputs: OtaStartInputs
        get() = OtaStartInputs(choice, paired, navigating, carState, info, run.phase == OtaRunPhase.QUEUED || run.phase == OtaRunPhase.RUNNING, selected, confirmed)

    val blocker: OtaBlocker? get() = OtaStartRules.blocker(inputs)
    val adapterProblem: OtaProblem? get() = OtaStartRules.adapterProblem(inputs)
    val canCheck: Boolean get() = choice == AdapterChoice.REAL && paired && !navigating && !checking && !running
    val running: Boolean get() = run.phase == OtaRunPhase.QUEUED || run.phase == OtaRunPhase.RUNNING
    val noVehicleData: Boolean get() = OtaStartRules.noVehicleData(carState)

    // A mock-CAN package for an adapter that runs a real-CAN build
    val mockWarning: Boolean get() = OtaMockWarning.applies(selected?.header, info)
}

@HiltViewModel
class AdapterFirmwareViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: VehicleSettings,
    private val link: VehicleLink,
    private val switching: SwitchingVehicleLink,
    private val env: BleEnvironment,
    private val holder: OtaHolder,
    private val watcher: UsbWatcher,
    navigation: NavigationController,
    evTrip: EvTripController,
) : ViewModel() {
    private data class Local(
        val checking: Boolean = false,
        val info: OtaInfo? = null,
        val problem: OtaProblem? = null,
        val problemCode: Int = 0,
        val packages: List<OtaPackageEntry> = emptyList(),
        val folders: List<String> = emptyList(),
        val selectedPath: String? = null,
        val confirmed: Boolean = false,
        val startProblem: OtaProblem? = null,
    )

    private val local = MutableStateFlow(Local())
    private var checkJob: Job? = null

    private val navigating = combine(navigation.state, evTrip.state) { n, e -> NavigationServiceRules.serviceWanted(n, e.phase) }

    val state: StateFlow<FirmwareUiState> = combine(
        settings.config, link.status, navigating, holder.state, local,
    ) { config: VehicleConfig?, status, nav, run, l ->
        FirmwareUiState(
            choice = config?.choice ?: AdapterChoice.MOCK,
            paired = config?.adapterAddress != null,
            adapterName = config?.adapterName ?: config?.adapterAddress,
            carState = status?.carState,
            navigating = nav,
            checking = l.checking,
            info = l.info,
            checkProblem = l.problem,
            checkProblemCode = l.problemCode,
            packages = l.packages,
            selectedPath = l.selectedPath,
            confirmed = l.confirmed,
            startProblem = l.startProblem,
            run = run,
            folders = l.folders,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FirmwareUiState())

    init {
        // A stick that is plugged in or removed: look again
        viewModelScope.launch {
            watcher.scan.map { it.stickMounted to it.folders }.distinctUntilChanged().collect { rescan() }
        }
        // After a run: read the adapter again, to show what it runs now
        viewModelScope.launch {
            holder.state.map { it.phase }.distinctUntilChanged().collect { phase ->
                if (phase == OtaRunPhase.FINISHED) {
                    local.value = local.value.copy(info = null)
                    check()
                }
            }
        }
    }

    // The screen opened: look for packages, and read the adapter once when that is possible
    fun onOpen() {
        rescan()
        if (state.value.canCheck && local.value.info == null) check()
    }

    fun rescan() {
        viewModelScope.launch {
            // Whatever a folder or a file does (an unreadable volume, a runtime missing an API), the screen stays up
            val (folders, list) = try {
                withContext(Dispatchers.IO) {
                    val dirs = packageFolders()
                    dirs.map { it.dir.path } to OtaPackageScanner.scan(dirs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(LOG_TAG, "package scan failed", e)
                local.value.folders to emptyList()
            }
            local.value = local.value.copy(packages = list, folders = folders)
        }
    }

    // The app's own folder (private files), the folder of the app on the internal storage (adb push) and the same folder
    // on every mounted removable volume (the USB stick)
    private fun packageFolders(): List<OtaFolder> {
        val out = ArrayList<OtaFolder>()
        out += OtaFolder(File(context.filesDir, OtaFormat.FOLDER), OtaSource.APP_FILES)
        val volumes = UsbVolumes.list(context).filter { it.mounted }
        // The folder of the internal storage is made by the app: a folder that adb creates belongs to the shell
        volumes.firstOrNull { !it.removable }?.let { runCatching { File(it.filesDir, OtaFormat.FOLDER).mkdirs() } }
        for (v in volumes) out += OtaFolder(File(v.filesDir, OtaFormat.FOLDER), if (v.removable) OtaSource.STICK else OtaSource.INTERNAL)
        return out
    }

    // Reads the adapter's OTA Info (a short extra connection: the vehicle link is paused meanwhile)
    fun check() {
        val s = state.value
        if (!s.canCheck) return
        local.value = local.value.copy(checking = true, problem = null, problemCode = 0, startProblem = null)
        checkJob = viewModelScope.launch {
            try {
                // The adapter takes one BLE connection: the vehicle link must be gone before the OTA connection
                switching.pauseAndWait(PAUSE_OWNER)
                val address = settings.config.value?.adapterAddress
                val client = OtaClient(AndroidOtaTransport(context, env, { address }))
                when (val r = withContext(Dispatchers.Default) { client.probe() }) {
                    is OtaProbe.Ok -> local.value = local.value.copy(info = r.info, problem = null)
                    is OtaProbe.Failed -> local.value = local.value.copy(info = null, problem = r.problem, problemCode = r.code)
                }
            } finally {
                withContext(NonCancellable) { switching.setPaused(PAUSE_OWNER, false) }
                local.value = local.value.copy(checking = false)
            }
        }
    }

    fun select(entry: OtaPackageEntry) {
        local.value = local.value.copy(selectedPath = entry.file.path, startProblem = null)
    }

    fun setConfirmed(on: Boolean) {
        local.value = local.value.copy(confirmed = on)
    }

    // Start: every rule again, the whole file is read and hashed, then the worker takes over
    fun start() {
        val s = state.value
        val entry = s.selected ?: return
        if (s.blocker != null) return
        viewModelScope.launch {
            val parsed = withContext(Dispatchers.IO) { OtaPackageScanner.load(entry.file) }
            val pkg = (parsed as? OtaParse.Ok)?.pkg
            val info = s.info
            if (pkg == null || info == null) {
                local.value = local.value.copy(startProblem = OtaProblem.PACKAGE_UNREADABLE)
                return@launch
            }
            OtaPreflight.check(info, pkg.header)?.let {
                local.value = local.value.copy(startProblem = it)
                return@launch
            }
            // The tick is for this run only
            local.value = local.value.copy(confirmed = false, startProblem = null)
            // false: a run is queued or running already, the screen shows that one
            OtaScheduler.start(context, holder, entry.file, OtaVersionText.of(pkg.header.fwVersion, listOf(entry)))
        }
    }

    fun cancel() = OtaScheduler.cancel(context)

    // The result is read: back to the normal screen
    fun clearResult() {
        if (holder.state.value.phase == OtaRunPhase.FINISHED) holder.set(OtaRunUi())
    }

    override fun onCleared() {
        checkJob?.cancel()
    }

    companion object {
        private const val PAUSE_OWNER = "ota-check"
        private const val LOG_TAG = "AdapterOta"
    }
}
