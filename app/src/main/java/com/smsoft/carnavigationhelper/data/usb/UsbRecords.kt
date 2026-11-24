package com.smsoft.carnavigationhelper.data.usb

import com.smsoft.carnavigationhelper.data.maps.RegionFileKind
import com.smsoft.carnavigationhelper.data.maps.RegionPack

// What the installed-state records (HaRegionsRepository.recordInstalled: version and SHA-256 per file kind of a region)
// get after an item was installed from the stick, so the Regions screen shows the region as installed from this version
// and "update available" is judged against the Home Assistant catalogue exactly as after a download. No Android here.

data class RecordAction(val regionId: String, val version: String, val kind: RegionFileKind, val sha256: String)

object UsbRecords {
    // packs: the regions of the stored Home Assistant catalogue and of the built-in catalogue.
    // hasRecord: the region has an install record already. hasOtherFiles: a file of the region other than its routing
    // file is installed (a shared routing file alone says nothing about a region, see FileReferences).
    // oldVersion: the recorded version of the region (a region whose only change is the shared routing file keeps it)
    fun actions(
        item: UsbItem,
        packs: List<RegionPack>,
        hasRecord: (String) -> Boolean,
        hasOtherFiles: (RegionPack) -> Boolean,
        oldVersion: (String) -> String?,
    ): List<RecordAction> {
        val kind = item.kind.regionKind ?: return emptyList()
        return when (item.kind) {
            UsbKind.MAP, UsbKind.PLACES -> listOf(RecordAction(item.id, item.version, kind, item.sha256))
            UsbKind.ROUTING -> routing(item, kind, packs, hasRecord, hasOtherFiles, oldVersion)
            UsbKind.CHARGERS -> emptyList()
        }
    }

    private fun routing(
        item: UsbItem,
        kind: RegionFileKind,
        packs: List<RegionPack>,
        hasRecord: (String) -> Boolean,
        hasOtherFiles: (RegionPack) -> Boolean,
        oldVersion: (String) -> String?,
    ): List<RecordAction> {
        val result = LinkedHashMap<String, RecordAction>()
        // The region the item is named for (a plain region id; a routing group id is not a region)
        if (packs.any { it.id == item.id }) result[item.id] = RecordAction(item.id, item.version, kind, item.sha256)
        // Every other region that uses this routing file (the shared Germany file): only the ones that are installed
        for (pack in packs) {
            if (pack.id in result || pack.file(RegionFileKind.ROUTING)?.name != item.file) continue
            if (!hasRecord(pack.id) && !hasOtherFiles(pack)) continue
            result[pack.id] = RecordAction(pack.id, oldVersion(pack.id)?.takeIf { it.isNotBlank() } ?: item.version, kind, item.sha256)
        }
        return result.values.toList()
    }
}
