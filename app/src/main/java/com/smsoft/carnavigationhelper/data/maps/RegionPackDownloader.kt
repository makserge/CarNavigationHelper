package com.smsoft.carnavigationhelper.data.maps

import com.smsoft.carnavigationhelper.data.transfer.NoSignals
import com.smsoft.carnavigationhelper.data.transfer.SignalSource
import com.smsoft.carnavigationhelper.data.transfer.TransferConfig
import com.smsoft.carnavigationhelper.nav.RoutingTileDir
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

// What a region pack is made of on this device
enum class PackStatus { NOT_INSTALLED, PARTIAL, COMPLETE }

object PackState {
    fun status(pack: RegionPack, installed: Set<RegionFileKind>): PackStatus {
        val have = pack.files.count { it.kind in installed }
        return when {
            have == 0 -> PackStatus.NOT_INSTALLED
            have == pack.files.size -> PackStatus.COMPLETE
            else -> PackStatus.PARTIAL
        }
    }

    fun missing(pack: RegionPack, installed: Set<RegionFileKind>): List<RegionFileKind> =
        pack.files.map { it.kind }.filter { it !in installed }
}

sealed interface PackDownloadState {
    // Bytes of the whole pack that are here (installed files included), and the size of the whole pack
    data class Progress(val bytesDone: Long, val totalBytes: Long, val kind: RegionFileKind) : PackDownloadState
    data class Verifying(val kind: RegionFileKind) : PackDownloadState
    data object Done : PackDownloadState

    // Files installed before the failure stay installed; the next download continues with the rest
    data class Failed(val kind: RegionFileKind?, val error: RegionDownloadError) : PackDownloadState
}

// Downloads the missing files of a pack (map, routing, places), each resumable and checked by RegionDownloader and
// installed atomically into the folder of its kind. One after another by default; with concurrentFiles > 1 the biggest
// file starts first and the small ones run beside it, sharing the stream budget. Cancel = cancel the collecting coroutine.
class RegionPackDownloader(
    private val dirs: KindDirs,
    private val freeSpace: (File) -> Long = { it.usableSpace },
    private val onChanged: () -> Unit = { RegionStore.notifyChanged() },
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 10_000,
    private val concurrentFiles: Int = 1,
    private val transferConfig: TransferConfig = RegionDownloader.REGION_TRANSFER_CONFIG,
    private val signals: SignalSource = NoSignals,
) {
    companion object {
        // Bytes still to come for the missing files, partial files counted, in installed-byte units (a compressed
        // partial file counts with its share of the installed size). The base of the progress and of "bytes here"
        fun remainingBytes(pack: RegionPack, dirs: KindDirs, stale: Set<RegionFileKind> = emptySet()): Long = pack.files.sumOf { file ->
            if (File(dirs(file.kind), file.name).isFile && file.kind !in stale) {
                0L
            } else {
                val dir = dirs(file.kind)
                val t = file.transfer
                if (t != null && TransferChoice.compressed(t, file.bytes, file.sha256, dir, file.name)) {
                    val haveT = RegionStore.partBytes(dir, TransferNames.gzName(file.name), t.bytes)
                    file.bytes - TransferScale.installed(haveT, t.bytes, file.bytes)
                } else {
                    file.bytes - RegionStore.partBytes(dir, file.name, file.bytes)
                }
            }
        }

        // Disk space the missing files still need, without the reserve (checked once for the total, not once per file):
        // plain, the bytes still to fetch; compressed, the compressed bytes still to fetch plus the whole unpacked file
        // (both are on the disk before the install). Every file counted at once (files may run in parallel). A routing file
        // of 4 GiB or more is unpacked into a tile folder after the install and needs that room too, or it never routes
        fun neededSpace(pack: RegionPack, dirs: KindDirs, stale: Set<RegionFileKind> = emptySet()): Long = pack.files.sumOf { file ->
            if (File(dirs(file.kind), file.name).isFile && file.kind !in stale) {
                0L
            } else {
                val dir = dirs(file.kind)
                val t = file.transfer
                val tiles = if (file.kind == RegionFileKind.ROUTING) RoutingTileDir.unpackSpace(file.bytes) else 0L
                if (t != null && TransferChoice.compressed(t, file.bytes, file.sha256, dir, file.name)) {
                    val haveT = RegionStore.partBytes(dir, TransferNames.gzName(file.name), t.bytes)
                    // The lower of the two: RegionDownloader falls back to the plain file when only that fits. An unpacked
                    // leftover is deleted before the next run writes, so it counts as free
                    val unpackLeft = TransferNames.unpackFile(dir, file.name).length()
                    val plain = (file.bytes - RegionStore.partBytes(dir, file.name, file.bytes)).coerceAtLeast(0L) + tiles
                    // The compressed file is gone before the tile folder is made
                    val compressedNeed = (maxOf((t.bytes - haveT).coerceAtLeast(0L), tiles - haveT) + file.bytes - unpackLeft).coerceAtLeast(0L)
                    if (haveT > 0L) compressedNeed else minOf(compressedNeed, plain)
                } else {
                    (file.bytes - RegionStore.partBytes(dir, file.name, file.bytes)).coerceAtLeast(0L) + tiles
                }
            }
        }
    }

    // headers: sent with every request (bearer token). stale: installed kinds whose file is outdated; their new files
    // are downloaded next to the old ones and replace them only after the SHA-256 matched. onInstalled: one file of
    // the pack is in place
    fun download(
        pack: RegionPack,
        serverUrl: String,
        headers: Map<String, String> = emptyMap(),
        stale: Set<RegionFileKind> = emptySet(),
        onInstalled: (RegionFile) -> Unit = {},
    ): Flow<PackDownloadState> = channelFlow {
        val missing = pack.files.filter { !File(dirs(it.kind), it.name).isFile || it.kind in stale }
        if (missing.isNotEmpty()) {
            val probe = dirs(missing.first().kind).also { it.mkdirs() }
            val needed = neededSpace(pack, dirs, stale) + RegionDownloader.RESERVE_BYTES
            if (freeSpace(probe) < needed) {
                send(PackDownloadState.Failed(null, RegionDownloadError.NotEnoughSpace(needed)))
                return@channelFlow
            }
        }
        var base = pack.files.filter { it !in missing }.sumOf { it.bytes }
        fun downloaderFor(file: RegionFile, streams: Int) = RegionDownloader(
            dir = dirs(file.kind),
            freeSpace = freeSpace,
            onChanged = onChanged,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            headers = headers,
            replaceExisting = file.kind in stale,
            // Missing when the pack was planned: if it is there now, a region that shares the file installed it
            verifyExisting = file.kind !in stale,
            transferConfig = transferConfig.copy(kMax = streams),
            signals = signals,
        )
        if (concurrentFiles > 1 && missing.size > 1) {
            // The biggest file first. The streams are shared: each file runs on what is left of the budget after the
            // others took one each
            val ordered = missing.sortedByDescending { it.bytes }
            val running = minOf(concurrentFiles, ordered.size)
            val streams = (transferConfig.kMax - (running - 1)).coerceAtLeast(2)
            val done = ConcurrentHashMap<RegionFileKind, Long>()
            val failure = AtomicReference<Pair<RegionFileKind, RegionDownloadError>?>(null)
            val installedLock = Any()
            coroutineScope {
                val scopeJob = coroutineContext[kotlinx.coroutines.Job]
                val gate = Semaphore(running)
                for (file in ordered) {
                    launch {
                        gate.withPermit {
                            if (failure.get() != null) return@withPermit
                            downloaderFor(file, if (file === ordered.first()) streams else minOf(streams, 2))
                                .download(pack.unit(file), serverUrl).collect { state ->
                                    when (state) {
                                        is RegionDownloadState.Progress -> {
                                            done[file.kind] = state.bytesDone
                                            trySend(PackDownloadState.Progress(base + done.values.sum(), pack.totalBytes, file.kind))
                                        }
                                        RegionDownloadState.Verifying -> trySend(PackDownloadState.Verifying(file.kind))
                                        RegionDownloadState.Done -> {
                                            done[file.kind] = file.bytes
                                            synchronized(installedLock) { onInstalled(file) }
                                        }
                                        is RegionDownloadState.Failed -> if (failure.compareAndSet(null, file.kind to state.error)) {
                                            // The others stop; their partial files stay for the next try
                                            scopeJob?.cancelChildren()
                                        }
                                    }
                                }
                        }
                    }
                }
            }
            failure.get()?.let { (kind, error) ->
                send(PackDownloadState.Failed(kind, error))
                return@channelFlow
            }
            send(PackDownloadState.Done)
            return@channelFlow
        }
        for (file in missing) {
            val downloader = downloaderFor(file, transferConfig.kMax)
            var failure: RegionDownloadError? = null
            downloader.download(pack.unit(file), serverUrl).collect { state ->
                when (state) {
                    is RegionDownloadState.Progress ->
                        trySend(PackDownloadState.Progress(base + state.bytesDone, pack.totalBytes, file.kind))
                    RegionDownloadState.Verifying -> trySend(PackDownloadState.Verifying(file.kind))
                    RegionDownloadState.Done -> Unit
                    is RegionDownloadState.Failed -> failure = state.error
                }
            }
            failure?.let {
                send(PackDownloadState.Failed(file.kind, it))
                return@channelFlow
            }
            base += file.bytes
            onInstalled(file)
        }
        send(PackDownloadState.Done)
    }.conflate()
}
