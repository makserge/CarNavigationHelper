package com.smsoft.carnavigationhelper.data.sync

import android.database.Cursor
import android.provider.DocumentsContract
import java.io.IOException
import java.io.OutputStream

// The storage under the music folder failed: the provider could not list a folder (SD card not mounted, folder moved
// or deleted), or creating, opening, writing or renaming a file failed. Kept apart from IOException, which in the sync
// means the network: a download reads the add-on and writes the file in one loop, so both sides throw IOException
class StorageException(message: String, cause: Throwable? = null) : Exception(message, cause)

// How a storage failure ends a run. Retryable: the card may come back, and a quick retry costs no network, because the
// music folder is checked before the add-on is asked anything
internal fun storageUnavailable(cause: StorageException) =
    SyncException(SyncFailure.STORAGE_UNAVAILABLE, retryable = true, cause = cause)

// Runs one call into the storage. DocumentsContract throws FileNotFoundException when the volume or the folder is gone
// (the app targets API 26+); that and any other IOException become a StorageException. Provider errors that are not
// IOExceptions (IllegalStateException when a file can not be created) pass through: they concern one file only
internal inline fun <T> storageCall(block: () -> T): T =
    try {
        block()
    } catch (e: IOException) {
        throw StorageException("Storage of the music folder failed", e)
    }

// The stream of the file being copied, as SyncClient.download gets it. Only what the file's stream throws becomes a
// StorageException, so an IOException that comes out of the download is the network's
internal class StorageOutputStream(private val out: OutputStream) : OutputStream() {
    override fun write(b: Int) = storageCall { out.write(b) }

    override fun write(b: ByteArray, off: Int, len: Int) = storageCall { out.write(b, off, len) }

    override fun flush() = storageCall { out.flush() }

    override fun close() = storageCall { out.close() }
}

// Reads the answer to a children query of the document provider
internal object FolderListing {
    // The columns read(), in the order it reads them
    val PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
    )

    // The children of one folder, each made by entry(document id, name, size, is a folder). A null cursor is not an
    // empty folder: DocumentsProvider.query answers null when the provider throws FileNotFoundException, which is what
    // happens when the volume is not mounted or the folder no longer exists. Read as empty, every synced file would
    // look deleted by hand and the sync would forget it added them
    fun <T> read(
        cursor: Cursor?,
        entry: (docId: String, name: String, size: Long, isDir: Boolean) -> T,
    ): List<T> {
        if (cursor == null) throw StorageException("The provider could not list the folder")
        return cursor.use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val docId = rows.getString(0)
                    val name = rows.getString(1) ?: docId
                    add(entry(docId, name, rows.getLong(2), rows.getString(3) == DocumentsContract.Document.MIME_TYPE_DIR))
                }
            }
        }
    }
}
