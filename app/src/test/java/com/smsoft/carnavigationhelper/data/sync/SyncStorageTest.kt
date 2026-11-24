package com.smsoft.carnavigationhelper.data.sync

import android.database.Cursor
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.Proxy

class SyncStorageTest {

    private data class Entry(val docId: String, val name: String, val size: Long, val isDir: Boolean)

    // A cursor over canned rows (document id, name, size, mime type). Only what FolderListing reads is answered
    private class FakeRows(private val rows: List<List<Any?>>) {
        var closed = false
            private set
        private var position = -1

        val cursor: Cursor = Proxy.newProxyInstance(
            Cursor::class.java.classLoader, arrayOf(Cursor::class.java)
        ) { _, method, args ->
            when (method.name) {
                "moveToNext" -> ++position < rows.size
                "getString" -> rows[position][args!![0] as Int] as String?
                "getLong" -> rows[position][args!![0] as Int] as Long
                "close" -> {
                    closed = true
                    null
                }
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Cursor
    }

    // A stream that fails on the named calls, like a card that is pulled in the middle of a copy
    private class BrokenStream(private val broken: Set<String>) : OutputStream() {
        private fun failIfBroken(call: String) {
            if (call in broken) throw IOException("$call failed: EIO (I/O error)")
        }

        override fun write(b: Int) = failIfBroken("write")
        override fun write(b: ByteArray, off: Int, len: Int) = failIfBroken("write")
        override fun flush() = failIfBroken("flush")
        override fun close() = failIfBroken("close")
    }

    private fun read(cursor: Cursor?) = FolderListing.read(cursor, ::Entry)

    // The case of the bug: the provider throws FileNotFoundException inside query() when the volume is not mounted or
    // the folder is gone, and the system hands the app null. That used to be read as an empty folder
    @Test
    fun aProviderThatCannotListIsNotAnEmptyFolder() {
        assertThrows(StorageException::class.java) { read(null) }
    }

    @Test
    fun anEmptyFolderIsStillEmpty() {
        val rows = FakeRows(emptyList())
        assertEquals(emptyList<Entry>(), read(rows.cursor))
        assertTrue(rows.closed)
    }

    @Test
    fun rowsBecomeEntriesInOrder() {
        val rows = FakeRows(
            listOf(
                listOf("primary:Music/a.mp3", "a.mp3", 5L, "audio/mpeg"),
                listOf("primary:Music/Album", "Album", 0L, DocumentsContract.Document.MIME_TYPE_DIR),
                // No display name: the document id stands in
                listOf("primary:Music/odd", null, 7L, "audio/mpeg"),
            )
        )
        assertEquals(
            listOf(
                Entry("primary:Music/a.mp3", "a.mp3", 5L, isDir = false),
                Entry("primary:Music/Album", "Album", 0L, isDir = true),
                Entry("primary:Music/odd", "primary:Music/odd", 7L, isDir = false),
            ),
            read(rows.cursor)
        )
        assertTrue(rows.closed)
    }

    @Test
    fun theCursorIsClosedWhenReadingFails() {
        val rows = FakeRows(listOf(listOf("id", "a.mp3", 1L, "audio/mpeg")))
        assertThrows(IllegalStateException::class.java) {
            FolderListing.read(rows.cursor) { _, _, _, _ -> error("broken row") }
        }
        assertTrue(rows.closed)
    }

    // read() takes the columns by position, so the projection must keep this order
    @Test
    fun projectionMatchesTheOrderRead() {
        assertEquals(
            listOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            FolderListing.PROJECTION.toList()
        )
    }

    // The copy loop counts an IOException as a lost connection, so a storage failure must not be one
    @Test
    fun storageErrorsAreNeverNetworkErrors() {
        assertFalse(IOException::class.java.isAssignableFrom(StorageException::class.java))
        // DocumentsContract throws FileNotFoundException when the volume or the folder is gone
        val gone = assertThrows(StorageException::class.java) {
            storageCall { throw FileNotFoundException("No root for 1234-ABCD") }
        }
        assertTrue(gone.cause is FileNotFoundException)
        val failed = assertThrows(StorageException::class.java) {
            storageCall { throw IOException("write failed: EIO (I/O error)") }
        }
        assertTrue(failed.cause is IOException)
    }

    @Test
    fun otherErrorsAndResultsPassThrough() {
        assertEquals(42, storageCall { 42 })
        // A provider error of one file stays a failed file: the copy loop handles RuntimeException by itself
        val provider = IllegalStateException("Failed to touch x.mp3")
        assertSame(provider, assertThrows(IllegalStateException::class.java) { storageCall { throw provider } })
        // Already a storage failure (ensureDirectory runs inside copyFile's own calls): not wrapped a second time
        val inner = StorageException("inner")
        assertSame(inner, assertThrows(StorageException::class.java) { storageCall { throw inner } })
        // The Stop button passes untouched
        val stop = CancellationException("Sync stopped")
        assertSame(stop, assertThrows(CancellationException::class.java) { storageCall { throw stop } })
    }

    @Test
    fun theFileStreamPassesBytesThrough() {
        val sink = ByteArrayOutputStream()
        StorageOutputStream(sink).use { out ->
            out.write(1)
            out.write(byteArrayOf(2, 3, 4, 5), 1, 2)
            out.flush()
        }
        assertArrayEquals(byteArrayOf(1, 3, 4), sink.toByteArray())
    }

    // SyncClient.download writes the file from inside its network loop: what the file's stream throws must come out
    // as StorageException, and everything else that comes out of the download is the network's
    @Test
    fun aFailingFileStreamIsAStorageFailure() {
        assertThrows(StorageException::class.java) { StorageOutputStream(BrokenStream(setOf("write"))).write(7) }
        assertThrows(StorageException::class.java) {
            StorageOutputStream(BrokenStream(setOf("write"))).write(byteArrayOf(1, 2), 0, 2)
        }
        assertThrows(StorageException::class.java) { StorageOutputStream(BrokenStream(setOf("flush"))).flush() }
        // The copy was written but the provider fails to close it: not a finished copy either
        val closing = assertThrows(StorageException::class.java) { StorageOutputStream(BrokenStream(setOf("close"))).close() }
        assertTrue(closing.cause is IOException)
    }

    @Test
    fun aStorageFailureEndsTheRunAsRetryable() {
        val cause = StorageException("The provider could not list the folder")
        val ended = storageUnavailable(cause)
        assertEquals(SyncFailure.STORAGE_UNAVAILABLE, ended.reason)
        // The card may come back, and a retry before the add-on is asked costs no network
        assertTrue(ended.retryable)
        assertSame(cause, ended.cause)
    }
}
