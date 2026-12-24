package com.smsoft.carnavigationhelper.data.database.repository

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import com.smsoft.carnavigationhelper.data.database.CarNavigationHelperDatabase
import com.smsoft.carnavigationhelper.data.database.entity.Song
import com.smsoft.carnavigationhelper.data.database.dao.PlaylistRules
import com.smsoft.carnavigationhelper.data.sync.StorageException
import com.smsoft.carnavigationhelper.data.sync.SyncRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

class PlayerRepository@Inject constructor(
    database: CarNavigationHelperDatabase,
) {
    private val playerPlaylistDao = database.playerPlaylistDao()
    // Playable songs only
    val getAll = playerPlaylistDao.getAll()
    // The same songs for the screen, the queue and the rescan watcher: one query for all of them (a query per collector
    // ran 3 times after every write of the table, each filling several CursorWindows at 15,000 rows) and no new list
    // when only a loudness was written (PlaylistRules.sameForQueue)
    val playlist: Flow<List<Song>> = playerPlaylistDao.getPlaylist()
        .conflate()
        .distinctUntilChanged(PlaylistRules::sameForQueue)
        .shareIn(CoroutineScope(SupervisorJob() + Dispatchers.IO), SharingStarted.WhileSubscribed(5000), replay = 1)
    val getBlacklisted: Flow<List<Song>> = playerPlaylistDao.getBlacklisted()

    // Every writer of the playlist table takes this lock. A rescan lists the folder first and commits that list at
    // the end, so a song that a running sync added or removed in between would be overwritten by the stale listing
    private val playlistWrites = Mutex()

    suspend fun setBlacklisted(id: Long, blacklisted: Boolean) =
        playerPlaylistDao.setBlacklisted(id, blacklisted)

    suspend fun setLoudness(id: Long, loudness: Double, peak: Double) =
        playerPlaylistDao.setLoudness(id, loudness, peak)

    // Only a complete scan replaces the rows. A stopped or failed scan (CancellationException or any other error
    // escapes from scanFiles) leaves the playlist as it was: a partial list would drop the rest of the folder, and an
    // empty one would stop the music. Files that are still there keep id, blacklist flag and loudness (replaceAll)
    suspend fun updatePlaylist(
        context: Context,
        path: Uri,
        callback: (Triple<Int, Long, Long>) -> Unit
    ) {
        // The lock covers the listing too, otherwise the commit would still be based on a stale folder listing
        playlistWrites.withLock {
            val songs = scanFiles(context, path, callback)
            if (songs.isNotEmpty()) {
                playerPlaylistDao.replaceAll(songs)
            }
        }
    }

    // One file that a sync just copied: read it and add it to the playlist, so the totals follow during the sync
    suspend fun addSong(context: Context, uri: Uri, fileName: String, fileSize: Long) {
        val song = withContext(Dispatchers.IO) { readSong(context, ScanFile(uri, fileName, fileSize), null) }
        playlistWrites.withLock {
            withContext(NonCancellable) {
                playerPlaylistDao.deleteByUri(uri.toString())
                playerPlaylistDao.insertAll(listOf(song))
            }
        }
    }

    // Several files that a sync just copied: their tags are read first (outside the lock, one failing file does not stop
    // the others), then all rows are replaced in one go. Throws after inserting what could be read if any file failed, so
    // the caller knows the playlist needs a rescan
    suspend fun addSongs(context: Context, files: List<Triple<Uri, String, Long>>) {
        val songs = withContext(Dispatchers.IO) {
            files.map { (uri, name, size) -> runCatching { readSong(context, ScanFile(uri, name, size), null) }.getOrNull() }
        }
        val readable = songs.filterNotNull()
        playlistWrites.withLock {
            withContext(NonCancellable) {
                readable.forEach { playerPlaylistDao.deleteByUri(it.contentUri) }
                if (readable.isNotEmpty()) playerPlaylistDao.insertAll(readable)
            }
        }
        if (readable.size != files.size) throw java.io.IOException("Tags of ${files.size - readable.size} files could not be read")
    }

    // Uris of every song in the table, blacklisted ones included. The sync uses it to find synced files that never
    // reached the playlist
    suspend fun songUris(): Set<String> = playerPlaylistDao.getUris().toHashSet()

    // One file that a sync just removed
    suspend fun removeSong(uri: Uri) {
        playlistWrites.withLock {
            withContext(NonCancellable) { playerPlaylistDao.deleteByUri(uri.toString()) }
        }
    }

    // An audio file of the folder, name and size come from the folder listing
    private data class ScanFile(val uri: Uri, val fileName: String, val fileSize: Long)

    // One children query per folder, subfolders are listed recursively
    // Checks for a stop at every entry, so that a big folder can be stopped while it is listed
    private suspend fun listAudioFiles(context: Context, path: Uri, parentId: String): List<ScanFile> {
        val files = mutableListOf<ScanFile>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(path, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE
        )
        // A null cursor is a provider that failed, not an empty folder: read as empty, the songs of the folder would leave the
        // playlist with their blacklist flags and loudness. The scan fails and the playlist stays as it was
        val rows = context.contentResolver.query(childrenUri, projection, null, null, null)
            ?: throw StorageException("The provider could not list the folder")
        rows.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val mimeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)

            while (cursor.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val docId = cursor.getString(idIndex)
                val mimeType = cursor.getString(mimeIndex)
                if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                    files.addAll(listAudioFiles(context, path, docId))
                } else if (mimeType?.startsWith("audio/") == true &&
                    // An unfinished sync copy is not a song; older versions left them as "x.mp3.sync.part.mp3"
                    !SyncRules.isSyncTemp(cursor.getString(nameIndex) ?: docId)
                ) {
                    files.add(
                        ScanFile(
                            uri = DocumentsContract.buildDocumentUriUsingTree(path, docId),
                            fileName = cursor.getString(nameIndex) ?: docId,
                            fileSize = cursor.getLong(sizeIndex)
                        )
                    )
                }
            }
        }
        return files
    }

    // The callback reports the running totals chunk by chunk
    private suspend fun scanFiles(
        context: Context,
        path: Uri,
        callback: (Triple<Int, Long, Long>) -> Unit,
    ): List<Song> {
        val songs = mutableListOf<Song>()
        val files = withContext(Dispatchers.IO) {
            listAudioFiles(context, path, DocumentsContract.getTreeDocumentId(path))
        }
        // Songs of the last scan by uri. A file with the same known size and a readable duration keeps its tags and is not opened again
        val previousSongs = (getAll.first() + getBlacklisted.first()).associateBy { it.contentUri }

        var totalAmount = 0
        var totalDuration = 0L
        var totalSize = 0L

        files.chunked(PARALLEL_SCANS).forEach { chunk ->
            val chunkSongs = coroutineScope {
                chunk.map { file ->
                    async(Dispatchers.IO) { readSong(context, file, previousSongs[file.uri.toString()]) }
                }.awaitAll()
            }
            songs.addAll(chunkSongs)
            chunkSongs.forEach { song ->
                totalAmount++
                totalDuration += song.duration
                totalSize += song.fileSize
            }
            callback(Triple(totalAmount, totalDuration, totalSize))
        }
        return songs
    }

    private fun readSong(context: Context, file: ScanFile, previous: Song?): Song {
        var artist: String? = null
        var title: String? = null
        var duration = 0L

        if (previous != null && file.fileSize > 0 && previous.fileSize == file.fileSize && previous.duration > 0) {
            artist = previous.artist
            title = previous.title
            duration = previous.duration
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, file.uri)
                artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                duration =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
            } catch (_: Exception) {
            } finally {
                retriever.release()
            }
        }

        return Song(
            id = 0,
            fileName = file.fileName,
            artist = artist,
            title = title ?: file.fileName,
            duration = duration,
            contentUri = file.uri.toString(),
            fileSize = file.fileSize
        )
    }

    companion object {
        // Files whose tags are read at the same time
        private const val PARALLEL_SCANS = 4
    }
}
