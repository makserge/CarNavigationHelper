package com.smsoft.carnavigationhelper.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncRulesTest {

    private fun file(name: String, size: Long, mtime: Long, sha256: String? = null) =
        RemoteFile(name, size, mtime, sha256)

    @Test
    fun windowIsNewestFirstAndStrict() {
        val files = listOf(file("old.mp3", 40, 1), file("new.mp3", 40, 3), file("mid.mp3", 40, 2))
        val window = SyncRules.window(files, quota = 100)
        assertEquals(listOf("new.mp3", "mid.mp3"), window.files.map { it.name })
        assertTrue(window.tooLarge.isEmpty())
        // No limit known: everything, newest first
        assertEquals(listOf("new.mp3", "mid.mp3", "old.mp3"), SyncRules.window(files, null).files.map { it.name })
    }

    @Test
    fun fileLargerThanQuotaIsSkippedAndDoesNotEndWindow() {
        val files = listOf(file("huge.wav", 1_000, 10), file("a.mp3", 30, 9), file("b.mp3", 30, 8), file("c.mp3", 50, 7))
        val window = SyncRules.window(files, quota = 100)
        assertEquals(listOf("a.mp3", "b.mp3"), window.files.map { it.name })
        assertEquals(listOf("huge.wav"), window.tooLarge.map { it.name })
        // The newest file alone above the quota used to give an empty window
        assertEquals(1, SyncRules.window(listOf(file("huge.wav", 1_000, 10)), 100).tooLarge.size)
    }

    @Test
    fun evictionsRemoveOnlyWhatIsNeeded() {
        val oldestFirst = listOf("a" to 30L, "b" to 30L, "c" to 30L)
        // Room enough: nothing goes
        assertEquals(emptyList<String>(), SyncRules.evictions(oldestFirst, used = 60, incoming = 40, quota = 100).paths)
        // 20 bytes over: only the oldest
        val one = SyncRules.evictions(oldestFirst, used = 90, incoming = 30, quota = 100)
        assertEquals(listOf("a"), one.paths)
        assertTrue(one.fits)
        // Even all candidates are not enough
        val all = SyncRules.evictions(oldestFirst, used = 200, incoming = 50, quota = 100)
        assertEquals(listOf("a", "b", "c"), all.paths)
        assertFalse(all.fits)
        assertTrue(SyncRules.evictions(oldestFirst, used = 1_000, incoming = 1_000, quota = null).fits)
    }

    @Test
    fun fewAbsentFilesAreRemovedAtOnce() {
        val decision = SyncRules.absentRemoval(listOf("x.mp3"), trackedCount = 10, remoteEmpty = false, previousKey = "")
        assertTrue(decision.remove)
        assertEquals("", decision.pendingKey)
        assertFalse(SyncRules.absentRemoval(emptyList(), 10, remoteEmpty = true, previousKey = "").remove)
    }

    @Test
    fun emptyListWaitsForASecondSync() {
        val absent = listOf("a.mp3", "b.mp3")
        val first = SyncRules.absentRemoval(absent, trackedCount = 2, remoteEmpty = true, previousKey = "")
        assertFalse(first.remove)
        assertTrue(first.pendingKey.isNotEmpty())
        // Same files missing again: removed
        val second = SyncRules.absentRemoval(absent.reversed(), 2, remoteEmpty = true, previousKey = first.pendingKey)
        assertTrue(second.remove)
        assertEquals("", second.pendingKey)
    }

    @Test
    fun massRemovalNeedsTheSameFilesTwice() {
        val absent = (1..21).map { "f$it.mp3" }
        // 21 of 40 synced files: more than 20 and more than a quarter
        val first = SyncRules.absentRemoval(absent, trackedCount = 40, remoteEmpty = false, previousKey = "")
        assertFalse(first.remove)
        // Another set the next time: held again, with the new set pending
        val other = SyncRules.absentRemoval(
            absent.drop(1) + "f99.mp3", 40, remoteEmpty = false, previousKey = first.pendingKey
        )
        assertFalse(other.remove)
        assertTrue(other.pendingKey != first.pendingKey)
        assertTrue(SyncRules.absentRemoval(absent, 40, remoteEmpty = false, previousKey = first.pendingKey).remove)
        // 21 of 100: below a quarter, removed at once
        assertTrue(SyncRules.absentRemoval(absent, trackedCount = 100, remoteEmpty = false, previousKey = "").remove)
        // 20 of 20: at the 20-file floor, removed at once
        assertTrue(SyncRules.absentRemoval(absent.take(20), 20, remoteEmpty = false, previousKey = "").remove)
    }

    @Test
    fun syncTempNames() {
        assertTrue(SyncRules.isSyncTemp("01.mp3.sync.part"))
        assertTrue(SyncRules.isSyncTemp("01.mp3.sync (1).part"))
        assertTrue(SyncRules.isSyncTemp("01.mp3.sync.part.mp3"))
        assertTrue(SyncRules.isSyncTemp("01.mp3.sync.part (2).mp3"))
        assertFalse(SyncRules.isSyncTemp("01.mp3"))
        assertFalse(SyncRules.isSyncTemp("my.sync.party.mp3"))
    }

    @Test
    fun safeAudioNames() {
        assertTrue(SyncRules.isSafeAudioName("Album/CD 1/01 Rock+Roll 50% #1.mp3"))
        assertTrue(SyncRules.isSafeAudioName("x.FLAC"))
        assertFalse(SyncRules.isSafeAudioName("Album/../x.mp3"))
        assertFalse(SyncRules.isSafeAudioName(".hidden/x.mp3"))
        assertFalse(SyncRules.isSafeAudioName("a\\b.mp3"))
        assertFalse(SyncRules.isSafeAudioName("Album//x.mp3"))
        assertFalse(SyncRules.isSafeAudioName("cover.jpg"))
    }

    @Test
    fun localNamesFollowAndroidStorage() {
        assertEquals("Who Are You_.flac", SyncRules.localName("Who Are You?.flac"))
        assertEquals("a_b_c_.mp3", SyncRules.localName("a:b*c\u0001.mp3"))
        assertEquals("Live", SyncRules.localName("Live. "))
        assertEquals("_", SyncRules.localName("..."))
        val long = "ä".repeat(200) + ".flac"
        val trimmed = SyncRules.localName(long)
        assertTrue(trimmed.toByteArray(Charsets.UTF_8).size <= SyncRules.MAX_NAME_BYTES)
        assertTrue(trimmed.endsWith("ä.flac"))
        // Surrogate pairs are never split
        val emoji = SyncRules.localName("🎵".repeat(100) + ".mp3")
        assertTrue(emoji.endsWith("🎵.mp3"))
        assertEquals("Björk", SyncRules.localName("Björk"))
    }

    @Test
    fun canonicalIgnoresCaseNormalizationAndFatMapping() {
        assertEquals(SyncRules.canonical("Album"), SyncRules.canonical("ALBUM"))
        assertEquals(SyncRules.canonical("Björk"), SyncRules.canonical("Björk"))
        assertEquals(SyncRules.canonical("A?.mp3"), SyncRules.canonical("a_.MP3"))
        assertTrue(SyncRules.canonical("A.mp3") != SyncRules.canonical("B.mp3"))
    }

    @Test
    fun resolveFindsExistingFilesUnderAndroidNames() {
        val index = LocalIndex(
            files = mapOf("Live/Who Are You_.flac" to 10L, "Album/01.mp3" to 5L, "Album/Intro.mp3" to 7L),
            dirs = listOf("Live", "Album"),
        )
        // Exact
        assertEquals(LocalIndex.Target("Album/01.mp3", 5L, null), index.resolve("Album/01.mp3"))
        // Stored with '_': already there, not copied again as "(1)"
        assertEquals(LocalIndex.Target("Live/Who Are You_.flac", 10L, null), index.resolve("Live/Who Are You?.flac"))
        // Folder in another case is reused
        assertEquals(LocalIndex.Target("Album/02.mp3", null, null), index.resolve("ALBUM/02.mp3"))
        assertEquals("Album/01.mp3", index.resolve("ALBUM/01.mp3").path)
        // A file that differs only in case is a twin: copying it would make "intro (1).mp3"
        val twin = index.resolve("Album/INTRO.mp3")
        assertNull(twin.size)
        assertEquals("Album/Intro.mp3", twin.twin)
        // New folder and name get the Android form
        assertEquals(LocalIndex.Target("New_/a_.mp3", null, null), index.resolve("New:/a?.mp3"))
    }

    @Test
    fun resolveUsesRecordedNamesAndFollowsChanges() {
        val index = LocalIndex(files = mapOf("X (1)/a.mp3" to 3L), dirs = listOf("X (1)"))
        assertEquals(LocalIndex.Target("X (1)/a.mp3", 3L, null), index.resolve("X/a.mp3", alias = "X (1)/a.mp3"))
        // A recorded name that is gone is ignored
        assertEquals("X/b.mp3", index.resolve("X/b.mp3", alias = "X (1)/b.mp3").path)
        // Files copied during the run count for the next names
        index.addFile("New/a.mp3", 4L)
        assertEquals(4L, index.resolve("NEW/a.mp3").size)
        assertEquals("New/a.mp3", index.resolve("New/A.MP3").twin)
        index.removeFile("New/a.mp3")
        assertEquals(LocalIndex.Target("New/A.MP3", null, null), index.resolve("New/A.MP3"))
    }

    @Test
    fun completeCopies() {
        val sha = "a".repeat(64)
        assertTrue(SyncRules.isComplete(file("a.mp3", 10, 0), 10, null))
        assertFalse(SyncRules.isComplete(file("a.mp3", 10, 0), 9, null))
        // Unknown size: no length check
        assertTrue(SyncRules.isComplete(file("a.mp3", 0, 0), 9, null))
        assertTrue(SyncRules.isComplete(file("a.mp3", 10, 0, sha.uppercase()), 10, sha))
        assertFalse(SyncRules.isComplete(file("a.mp3", 10, 0, sha), 10, "b".repeat(64)))
        assertFalse(SyncRules.isComplete(file("a.mp3", 10, 0, sha), 10, null))
        // A hash that is not SHA-256 hex is not checked
        assertNull(SyncRules.expectedSha256(file("a.mp3", 10, 0, "not-a-hash")))
        assertTrue(SyncRules.isComplete(file("a.mp3", 10, 0, "not-a-hash"), 10, null))
    }

    @Test
    fun staleServerHashIsAcceptedOnTheSecondIdenticalDownload() {
        val listed = "a".repeat(64)
        val got = "c".repeat(64)
        val f = file("a.mp3", 10, 0, listed)
        // First mismatch: discarded and remembered
        assertEquals(SyncRules.CopyCheck.HASH_MISMATCH, SyncRules.checkCopy(f, 10, got, null))
        // Same bytes against the same listed hash: the server's hash is out of date
        assertEquals(SyncRules.CopyCheck.STALE_HASH, SyncRules.checkCopy(f, 10, got, HashMismatch(listed, got)))
        // Other bytes this time: a damaged transfer, not accepted
        assertEquals(
            SyncRules.CopyCheck.HASH_MISMATCH,
            SyncRules.checkCopy(f, 10, "d".repeat(64), HashMismatch(listed, got))
        )
        // The server changed its hash meanwhile: the old record does not count
        assertEquals(
            SyncRules.CopyCheck.HASH_MISMATCH,
            SyncRules.checkCopy(file("a.mp3", 10, 0, "b".repeat(64)), 10, got, HashMismatch(listed, got))
        )
        // Wrong length is never accepted, recorded or not
        assertEquals(SyncRules.CopyCheck.INCOMPLETE, SyncRules.checkCopy(f, 9, got, HashMismatch(listed, got)))
        assertEquals(SyncRules.CopyCheck.OK, SyncRules.checkCopy(f, 10, listed, HashMismatch(listed, got)))
    }

    @Test
    fun hashMismatchesAreKeptOnlyWhileTheFileIsListedWithTheSameHash() {
        val listed = "a".repeat(64)
        val records = mapOf(
            "kept.mp3" to HashMismatch(listed, "c".repeat(64)),
            "rehashed.mp3" to HashMismatch(listed, "c".repeat(64)),
            "gone.mp3" to HashMismatch(listed, "c".repeat(64)),
            "nohash.mp3" to HashMismatch(listed, "c".repeat(64)),
        )
        val remote = listOf(
            file("kept.mp3", 10, 0, listed.uppercase()),
            file("rehashed.mp3", 10, 0, "b".repeat(64)),
            file("nohash.mp3", 10, 0, null),
        )
        assertEquals(setOf("kept.mp3"), SyncRules.keptMismatches(records, remote).keys)
    }

    @Test
    fun bookkeepingWrittenByAnOlderVersionStillReads() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val old = """{"pendingRemovals":"k","interrupted":"x.mp3","localNames":{"a?.mp3":"a_.mp3"}}"""
        val read = json.decodeFromString(SyncBookkeeping.serializer(), old)
        assertEquals("k", read.pendingRemovals)
        assertEquals(0, read.pendingRemovalCount)
        assertTrue(read.hashMismatches.isEmpty())
    }

    @Test
    fun interruptedFileGoesLast() {
        val missing = listOf(file("big.flac", 9, 3), file("a.mp3", 1, 2), file("b.mp3", 1, 1))
        assertEquals(listOf("a.mp3", "b.mp3", "big.flac"), SyncRules.copyOrder(missing, "big.flac").map { it.name })
        assertEquals(missing, SyncRules.copyOrder(missing, ""))
        assertEquals(missing, SyncRules.copyOrder(missing, "gone.mp3"))
    }

    @Test
    fun removalKeyIgnoresOrder() {
        assertEquals(SyncRules.removalKey(listOf("a", "b")), SyncRules.removalKey(listOf("b", "a")))
        assertTrue(SyncRules.removalKey(listOf("a")) != SyncRules.removalKey(listOf("a", "b")))
    }

    // Stored: a to d. The user deleted a by hand, this run removed b itself (so it is not in trackedNow any more),
    // e was tracked ahead of a copy that never happened, f was copied
    private val previous = setOf("a.mp3", "b.mp3", "c.mp3", "d.mp3")
    private val trackedNow = setOf("a.mp3", "c.mp3", "d.mp3", "e.mp3", "f.mp3")
    private val onDisk = setOf("c.mp3", "d.mp3", "f.mp3")

    @Test
    fun aTrustedListingDropsWhatIsGoneAndWhatWasNeverCopied() {
        assertEquals(
            setOf("c.mp3", "d.mp3", "f.mp3"),
            SyncRules.trackedAfterRun(trackedNow, previous, listingTrusted = true) { it in onDisk }
        )
    }

    @Test
    fun afterAStorageFailureStoredPathsStayAndOnlyTheRunsOwnChangesCount() {
        // a stays (the listing may have been short), b stays gone (this run removed it), e is dropped (never
        // copied), f is kept (copied)
        assertEquals(
            setOf("a.mp3", "c.mp3", "d.mp3", "f.mp3"),
            SyncRules.trackedAfterRun(trackedNow, previous, listingTrusted = false) { it in onDisk }
        )
    }

    // What SYNC-2 did: a folder read as empty made every stored path look deleted by hand, and the sync forgot them all
    @Test
    fun anUntrustedEmptyListingDoesNotWipeTheRecords() {
        val stored = setOf("a.mp3", "Album/b.mp3", "Album/c.mp3")
        assertEquals(stored, SyncRules.trackedAfterRun(stored, stored, listingTrusted = false) { false })
        // A listing that completed without an error is believed, also when the folder really is empty
        assertEquals(emptySet<String>(), SyncRules.trackedAfterRun(stored, stored, listingTrusted = true) { false })
    }

    @Test
    fun onlyACopyOfTheSyncThatIsTooShortIsDamaged() {
        assertTrue(SyncRules.isDamagedCopy(tracked = true, localSize = 0, listedSize = 100))
        assertTrue(SyncRules.isDamagedCopy(tracked = true, localSize = 99, listedSize = 100))
        assertFalse(SyncRules.isDamagedCopy(tracked = true, localSize = 100, listedSize = 100))
        assertFalse(SyncRules.isDamagedCopy(tracked = true, localSize = 120, listedSize = 100))
        assertFalse(SyncRules.isDamagedCopy(tracked = false, localSize = 5, listedSize = 100))
        // the server did not say how long it is
        assertFalse(SyncRules.isDamagedCopy(tracked = true, localSize = 5, listedSize = 0))
    }
}
