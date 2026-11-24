package com.smsoft.carnavigationhelper.data.usb

// What the pack offers compared with what is installed. No Android here.

enum class OfferStatus {
    // Not installed
    NEW,

    // Another content with a newer version
    NEWER,

    // Another content with the same version (or a version that can not be compared)
    DIFFERENT,

    // Another content with an older version: offered, but not selected by default (a downgrade)
    OLDER,

    // The installed file is the file of the pack: skipped
    SAME,

    // The file named in the manifest is not on the stick
    SOURCE_MISSING,

    // The file on the stick has another size than the manifest says
    SOURCE_BAD_SIZE,
}

// The installed file of an item. sha256: from the install record, or computed; null when it is not known
data class InstalledFile(val size: Long, val version: String?, val sha256: String?)

data class Offer(val item: UsbItem, val status: OfferStatus, val installedVersion: String?) {
    val selectable: Boolean get() = status != OfferStatus.SAME && status != OfferStatus.SOURCE_MISSING && status != OfferStatus.SOURCE_BAD_SIZE
    val selectedByDefault: Boolean get() = selectable && status != OfferStatus.OLDER
}

object UsbPlanner {
    // sourceSize: size of the item on the stick (null: not there; all parts of a compressed item, UsbPackFiles.sourceSize);
    // installed: the installed file of the item (null: none)
    fun plan(
        items: List<UsbItem>,
        sourceSize: (UsbItem) -> Long?,
        installed: (UsbItem) -> InstalledFile?,
    ): List<Offer> = items.sortedWith(compareBy({ it.kind.ordinal }, { it.id })).map { item ->
        val src = sourceSize(item)
        val inst = if (src == item.sourceBytes) installed(item) else null
        val status = when {
            src == null -> OfferStatus.SOURCE_MISSING
            src != item.sourceBytes -> OfferStatus.SOURCE_BAD_SIZE
            inst == null -> OfferStatus.NEW
            inst.sha256 != null && inst.sha256.equals(item.sha256, ignoreCase = true) -> OfferStatus.SAME
            else -> compareVersions(item.version, inst.version)
        }
        Offer(item, status, inst?.version?.takeIf { it.isNotBlank() })
    }

    private fun compareVersions(offered: String, installed: String?): OfferStatus {
        if (installed.isNullOrBlank() || offered.isBlank()) return OfferStatus.DIFFERENT
        val c = VersionOrder.compare(offered, installed)
        return when {
            c > 0 -> OfferStatus.NEWER
            c < 0 -> OfferStatus.OLDER
            else -> OfferStatus.DIFFERENT
        }
    }

    // The items the screen preselects ("Import")
    fun defaultSelection(offers: List<Offer>): Set<String> = offers.filter { it.selectedByDefault }.map { it.item.key }.toSet()

    // The offers that are meant for the card "USB update found": something to install that is not a downgrade
    fun hasUpdates(offers: List<Offer>): Boolean = offers.any { it.selectedByDefault }

    // The chosen offers in import order; keys that are not selectable are dropped
    fun selected(offers: List<Offer>, keys: Set<String>): List<UsbItem> =
        offers.filter { it.selectable && it.item.key in keys }.map { it.item }
}
