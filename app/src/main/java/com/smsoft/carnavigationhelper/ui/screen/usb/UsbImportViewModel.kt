package com.smsoft.carnavigationhelper.ui.screen.usb

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.data.maps.RegionDownloadScheduler
import com.smsoft.carnavigationhelper.data.maps.RegionQueueStore
import com.smsoft.carnavigationhelper.data.maps.WorkPhase
import com.smsoft.carnavigationhelper.data.usb.Offer
import com.smsoft.carnavigationhelper.data.usb.UsbImport
import com.smsoft.carnavigationhelper.data.usb.UsbImportHolder
import com.smsoft.carnavigationhelper.data.usb.UsbImportRequest
import com.smsoft.carnavigationhelper.data.usb.UsbImportRules
import com.smsoft.carnavigationhelper.data.usb.UsbImportScheduler
import com.smsoft.carnavigationhelper.data.usb.UsbImportUi
import com.smsoft.carnavigationhelper.data.usb.UsbPackView
import com.smsoft.carnavigationhelper.data.usb.UsbPlanner
import com.smsoft.carnavigationhelper.data.usb.UsbScan
import com.smsoft.carnavigationhelper.data.usb.UsbVolumes
import com.smsoft.carnavigationhelper.data.usb.UsbWatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import javax.inject.Inject

data class UsbScreenState(
    val scan: UsbScan = UsbScan(),
    val import: UsbImportUi = UsbImportUi(),
    // The user's changes of the preselection, by "<pack signature>/<item key>"
    val overrides: Map<String, Boolean> = emptyMap(),
    val folderHint: String = "",
) {
    fun isSelected(pack: UsbPackView.Ready, offer: Offer): Boolean =
        offer.selectable && (overrides[pack.signature + "/" + offer.item.key] ?: offer.selectedByDefault)

    fun selectedKeys(pack: UsbPackView.Ready): Set<String> = pack.offers.filter { isSelected(pack, it) }.map { it.item.key }.toSet()
}

@HiltViewModel
class UsbImportViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val watcher: UsbWatcher,
    private val holder: UsbImportHolder,
) : ViewModel() {
    private val overrides = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    val uiState: StateFlow<UsbScreenState> = combine(
        watcher.scan,
        holder.state,
        RegionQueueStore.flow(context),
        RegionDownloadScheduler.phases(context),
        overrides,
    ) { scan, held, queue, phases, over ->
        val running = phases.filterValues { it == WorkPhase.RUNNING }.keys
        val merged = UsbImportRules.merge(
            held = held,
            workRunning = phases[UsbImport.QUEUE_ID] == WorkPhase.RUNNING,
            workQueued = phases[UsbImport.QUEUE_ID] == WorkPhase.QUEUED,
            inQueue = UsbImport.inQueue(queue),
            queuePosition = UsbImport.queuePosition(queue, running),
        )
        UsbScreenState(scan, merged, over, UsbVolumes.folderHint(context))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UsbScreenState(folderHint = UsbVolumes.folderHint(context)))

    init {
        // The screen is open: look again (a stick that was plugged in while the app was away)
        watcher.refresh()
    }

    fun rescan() = watcher.refresh()

    fun toggle(pack: UsbPackView.Ready, offer: Offer, selected: Boolean) {
        overrides.update { it + (pack.signature + "/" + offer.item.key to selected) }
    }

    // "Import": everything that is new or changed (the preselection), whatever the check boxes say
    fun importUpdates(pack: UsbPackView.Ready) = start(pack, UsbPlanner.defaultSelection(pack.offers))

    // "Import selected": the check boxes
    fun importSelected(pack: UsbPackView.Ready) = start(pack, uiState.value.selectedKeys(pack))

    private fun start(pack: UsbPackView.Ready, keys: Set<String>) {
        if (uiState.value.import.active) return
        val chosen = UsbPlanner.selected(pack.offers, keys).map { it.key }
        if (chosen.isEmpty()) return
        UsbImportScheduler.start(context, holder, UsbImportRequest(pack.volume.packDir.path, chosen))
    }

    fun cancel() = UsbImportScheduler.cancel(context, holder)

    // The result of a finished import has been seen
    fun clearResult() {
        holder.update { if (it.active) it else UsbImportUi() }
        watcher.refresh()
    }
}
