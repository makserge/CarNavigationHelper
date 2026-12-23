package com.smsoft.carnavigationhelper.data.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import androidx.core.content.ContextCompat
import com.smsoft.carnavigationhelper.data.maps.HaRegionsRepository
import com.smsoft.carnavigationhelper.data.maps.RegionDownloader
import com.smsoft.carnavigationhelper.data.maps.RegionFileKind
import com.smsoft.carnavigationhelper.data.maps.RegionUpdates
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

// Where a pack can be: a volume's folder of this app (Android/data/<package>/files), no permission needed for it
data class UsbVolume(val filesDir: File, val removable: Boolean, val mounted: Boolean) {
    val packDir: File get() = UsbPackFiles.packDir(filesDir)
}

sealed interface UsbPackView {
    val volume: UsbVolume

    // Same pack, same state: the card "USB update found" is dismissed per signature
    // names: the catalogue name of the regions the pack has files for, by region id (the screen shows the id of the others)
    data class Ready(
        override val volume: UsbVolume,
        val manifest: UsbManifest,
        val offers: List<Offer>,
        val names: Map<String, String> = emptyMap(),
    ) : UsbPackView {
        val signature: String get() = volume.packDir.path + "|" + manifest.created + "|" + manifest.items.joinToString(",") { it.sha256.take(8) }
    }

    data class Invalid(override val volume: UsbVolume, val problem: ManifestProblem) : UsbPackView
    data class Unreadable(override val volume: UsbVolume) : UsbPackView
}

data class UsbScan(
    val scanning: Boolean = false,
    val scannedOnce: Boolean = false,
    // A stick (a removable or secondary volume) is mounted
    val stickMounted: Boolean = false,
    // The folders where a pack is looked for, for the help text
    val folders: List<String> = emptyList(),
    val packs: List<UsbPackView> = emptyList(),
) {
    val readyPacks: List<UsbPackView.Ready> get() = packs.filterIsInstance<UsbPackView.Ready>()
}

// Finds the pack on the USB stick (and in the app's own folder, for adb push): the volumes' app folders from
// getExternalFilesDirs, rescanned when a volume is mounted or removed. Never imports by itself
@Singleton
class UsbWatcher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val haRepo: HaRegionsRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanLock = Mutex()
    private val _scan = MutableStateFlow(UsbScan())
    val scan: StateFlow<UsbScan> = _scan.asStateFlow()

    // The pack signatures the user dismissed (the card is not shown again for them in this run of the app)
    private val _dismissed = MutableStateFlow<Set<String>>(emptySet())
    val dismissed: StateFlow<Set<String>> = _dismissed.asStateFlow()

    private var pending: Job? = null
    private var retries: Job? = null
    private var started = false
    private val hashCache = ConcurrentHashMap<String, String>()

    // Idempotent. Called when the app starts
    @Synchronized
    fun start() {
        if (started) return
        started = true
        runCatching { registerReceiver() }
        runCatching { registerVolumeCallback() }
        recheck()
    }

    // The app starts (or comes to the foreground) with a stick that is already in: no "mounted" event follows, and the first look can come
    // before the volume's app folder is readable. So it looks again a few times over the next minute (a failed look costs nothing)
    @Synchronized
    fun recheck() {
        refresh()
        retries?.cancel()
        retries = scope.launch {
            for (d in RECHECK_DELAYS_MS) {
                delay(d)
                scanLock.withLock { scanNow() }
            }
        }
    }

    // Looks again after [delayMs] (a freshly mounted volume needs a moment before its folders can be listed)
    @Synchronized
    fun refresh(delayMs: Long = 0L) {
        pending?.cancel()
        pending = scope.launch {
            if (delayMs > 0) delay(delayMs)
            scanLock.withLock { scanNow() }
        }
    }

    fun dismiss(signature: String) {
        _dismissed.update { it + signature }
    }

    private fun registerReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_MEDIA_MOUNTED) {
                    // The app folder of the volume appears a moment after the mount
                    refresh(1_500L)
                    scope.launch {
                        delay(6_000L)
                        scanLock.withLock { scanNow() }
                    }
                } else {
                    refresh()
                }
            }
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    private fun registerVolumeCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val manager = context.getSystemService(StorageManager::class.java) ?: return
        manager.registerStorageVolumeCallback(
            Executors.newSingleThreadExecutor(),
            object : StorageManager.StorageVolumeCallback() {
                override fun onStateChanged(volume: StorageVolume) {
                    refresh(if (volume.state == Environment.MEDIA_MOUNTED) 1_500L else 0L)
                }
            },
        )
    }

    private suspend fun scanNow() {
        _scan.update { it.copy(scanning = true) }
        val volumes = UsbVolumes.list(context)
        // The pack folder of the internal storage (for "adb push") is made by the app: a folder that adb creates
        // belongs to the shell and the app can not read it
        volumes.firstOrNull { !it.removable && it.mounted }?.let { volume -> runCatching { volume.packDir.mkdirs() } }
        val views = ArrayList<UsbPackView>()
        for (volume in volumes) {
            if (!volume.mounted) continue
            views.add(
                when (val read = UsbPackFiles.read(volume.packDir)) {
                    UsbPackFiles.ReadResult.NoPack -> continue
                    UsbPackFiles.ReadResult.Unreadable -> UsbPackView.Unreadable(volume)
                    is UsbPackFiles.ReadResult.Bad -> UsbPackView.Invalid(volume, read.problem)
                    is UsbPackFiles.ReadResult.Found -> UsbPackView.Ready(volume, read.manifest, offers(volume, read.manifest), names(read.manifest))
                },
            )
        }
        _scan.value = UsbScan(
            scanning = false,
            scannedOnce = true,
            stickMounted = volumes.any { it.removable && it.mounted },
            folders = volumes.map { it.packDir.path },
            packs = views,
        )
    }

    private fun names(manifest: UsbManifest): Map<String, String> {
        val ids = manifest.items.map { it.id }.toSet()
        return (RegionUpdates.loadBuiltIn(context) + haRepo.status.value.packs)
            .filter { it.id in ids && it.name.isNotBlank() }
            .associate { it.id to it.name }
    }

    private fun offers(volume: UsbVolume, manifest: UsbManifest): List<Offer> {
        val dirs = UsbDirs.of(context)
        val packs = haRepo.status.value.packs + RegionUpdates.loadBuiltIn(context)
        return UsbPlanner.plan(
            manifest.items,
            sourceSize = { item -> UsbPackFiles.sourceSize(volume.packDir, item) },
            installed = { item -> installedFile(item, dirs, packs) },
        )
    }

    // The installed file of an item, with the version and SHA-256 of its install record. A file without a record is
    // hashed, only when its size already equals the offered one (cached by size and time)
    private fun installedFile(item: UsbItem, dirs: (UsbKind) -> File, packs: List<com.smsoft.carnavigationhelper.data.maps.RegionPack>): InstalledFile? {
        val file = File(dirs(item.kind), item.file)
        if (!file.isFile) return null
        val size = file.length()
        val record = recordOf(item, packs)
        val sha = record?.second ?: if (size == item.bytes) cachedSha(file, size) else null
        return InstalledFile(size, record?.first, sha)
    }

    // Version and SHA-256 recorded for the file of the item: the region's own record, and for a shared routing file the
    // record of any region that uses the file
    private fun recordOf(item: UsbItem, packs: List<com.smsoft.carnavigationhelper.data.maps.RegionPack>): Pair<String, String?>? {
        val kind = item.kind.regionKind ?: return null
        val ids = if (kind == RegionFileKind.ROUTING) {
            listOf(item.id) + packs.filter { it.file(RegionFileKind.ROUTING)?.name == item.file }.map { it.id }
        } else {
            listOf(item.id)
        }
        for (id in ids.distinct()) {
            val info = haRepo.installed(id) ?: continue
            val sha = info.shas[kind] ?: continue
            return info.version to sha
        }
        return null
    }

    private fun cachedSha(file: File, size: Long): String? {
        val key = file.absolutePath + "|" + size + "|" + file.lastModified()
        hashCache[key]?.let { return it }
        val sha = runCatching { RegionDownloader.sha256Hex(file) }.getOrNull() ?: return null
        hashCache[key] = sha
        return sha
    }

    companion object {
        /** Gaps between the looks after the app start / foreground: 1.5 s, 6 s, 20 s and 60 s after it. */
        val RECHECK_DELAYS_MS = listOf(1_500L, 4_500L, 14_000L, 40_000L)
    }
}

object UsbVolumes {
    // The app folders of all volumes: the first is the internal storage (adb push, no stick needed), the others are
    // sticks and cards. A volume that is not mounted is listed as not mounted
    fun list(context: Context): List<UsbVolume> {
        val dirs = try {
            context.getExternalFilesDirs(null)
        } catch (_: Exception) {
            return emptyList()
        }
        return dirs.mapIndexedNotNull { index, dir ->
            dir ?: return@mapIndexedNotNull null
            val state = try {
                Environment.getExternalStorageState(dir)
            } catch (_: Exception) {
                Environment.MEDIA_UNKNOWN
            }
            val removable = index > 0 || try {
                Environment.isExternalStorageRemovable(dir)
            } catch (_: Exception) {
                false
            }
            UsbVolume(dir, removable, state == Environment.MEDIA_MOUNTED)
        }
    }

    // Where to copy the pack on the stick, for the help text: <stick>/Android/data/<package>/files/carnav-update
    fun folderHint(context: Context): String = "Android/data/" + context.packageName + "/files/" + UsbLimits.PACK_FOLDER

}
