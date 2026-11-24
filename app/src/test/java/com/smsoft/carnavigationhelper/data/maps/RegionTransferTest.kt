package com.smsoft.carnavigationhelper.data.maps

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

// The pieces of a compressed transfer: which variant is used, progress scaling with sizes above 4 GiB, the unpacker
class RegionTransferTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val gib = 1L shl 30

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun transfer(bytes: Long = 400, encoding: String = RegionTransfer.GZIP) = RegionTransfer(encoding, "r.tar.gz", bytes, shaB)

    private fun element(text: String): JsonElement = Json.parseToJsonElement(text)

    @Test
    fun aValidTransferIsParsed() {
        val t = RegionTransfer.parse(element("{\"encoding\":\"gzip\",\"url\":\"r.tar.gz\",\"bytes\":400,\"sha256\":\"$shaB\"}"))
        assertEquals(RegionTransfer("gzip", "r.tar.gz", 400, shaB), t)
        // the add-on's absolute path
        val ha = RegionTransfer.parse(element("{\"encoding\":\"gzip\",\"url\":\"/api/regions/files/x/routing.tar.gz\",\"bytes\":1,\"sha256\":\"$shaB\"}"))
        assertEquals("/api/regions/files/x/routing.tar.gz", ha!!.urlPath)
        // above 4 GiB as a Long
        val big = RegionTransfer.parse(element("{\"encoding\":\"gzip\",\"url\":\"r.gz\",\"bytes\":${5 * gib},\"sha256\":\"$shaB\"}"))
        assertEquals(5 * gib, big!!.bytes)
    }

    @Test
    fun anyBadTransferIsIgnored() {
        val bad = listOf(
            "\"gzip\"", "[1]", "null", "{}",
            "{\"encoding\":\"zstd\",\"url\":\"r.gz\",\"bytes\":400,\"sha256\":\"$shaB\"}",
            "{\"encoding\":1,\"url\":\"r.gz\",\"bytes\":400,\"sha256\":\"$shaB\"}",
            "{\"encoding\":\"gzip\",\"url\":\"r.gz\",\"bytes\":\"400\",\"sha256\":\"$shaB\"}",
            "{\"encoding\":\"gzip\",\"url\":\"r.gz\",\"bytes\":0,\"sha256\":\"$shaB\"}",
            "{\"encoding\":\"gzip\",\"url\":\"r.gz\",\"bytes\":-4,\"sha256\":\"$shaB\"}",
            "{\"encoding\":\"gzip\",\"url\":\"r.gz\",\"sha256\":\"$shaB\"}",
            "{\"encoding\":\"gzip\",\"url\":\"r.gz\",\"bytes\":400,\"sha256\":\"xyz\"}",
            "{\"encoding\":\"gzip\",\"url\":\"../r.gz\",\"bytes\":400,\"sha256\":\"$shaB\"}",
            "{\"encoding\":\"gzip\",\"url\":\"http://evil/r.gz\",\"bytes\":400,\"sha256\":\"$shaB\"}",
            "{\"encoding\":\"gzip\",\"url\":\"\",\"bytes\":400,\"sha256\":\"$shaB\"}",
            "{\"encoding\":\"gzip\",\"bytes\":400,\"sha256\":\"$shaB\"}",
        )
        for (text in bad) assertNull(text, RegionTransfer.parse(element(text)))
        assertNull(RegionTransfer.parse(null))
    }

    @Test
    fun theCompressedVariantIsUsedOnlyWhenItIsSmaller() {
        val dir = tmp.newFolder("routing")
        assertFalse(TransferChoice.compressed(null, 1000, shaA, dir, "r.tar"))
        assertTrue(TransferChoice.compressed(transfer(400), 1000, shaA, dir, "r.tar"))
        assertFalse(TransferChoice.compressed(transfer(1000), 1000, shaA, dir, "r.tar"))
        assertFalse(TransferChoice.compressed(transfer(1001), 1000, shaA, dir, "r.tar"))
        assertFalse(TransferChoice.compressed(transfer(400, encoding = "zstd"), 1000, shaA, dir, "r.tar"))
    }

    @Test
    fun aPlainDownloadUnderWayIsFinishedPlain() {
        val dir = tmp.newFolder("routing")
        RegionStore.partFile(dir, "r.tar").writeBytes(ByteArray(300))
        // a plain part of another entry does not count
        RegionStore.metaFile(dir, "r.tar").writeText(PartMeta(shaB, 1000).encode())
        assertTrue(TransferChoice.compressed(transfer(400), 1000, shaA, dir, "r.tar"))
        // a plain part of this entry and no compressed part: plain
        RegionStore.metaFile(dir, "r.tar").writeText(PartMeta(shaA, 1000).encode())
        assertFalse(TransferChoice.compressed(transfer(400), 1000, shaA, dir, "r.tar"))
        // a compressed part is there too: compressed
        RegionStore.partFile(dir, "r.tar.gz").writeBytes(ByteArray(100))
        assertTrue(TransferChoice.compressed(transfer(400), 1000, shaA, dir, "r.tar"))
    }

    @Test
    fun progressIsScaledWithoutOverflowAboveFourGib() {
        val plain = 5 * gib
        val compressed = 2 * gib
        assertEquals(plain, TransferScale.installed(compressed, compressed, plain))
        assertEquals(plain / 2, TransferScale.installed(gib, compressed, plain))
        assertEquals(0L, TransferScale.installed(0, compressed, plain))
        // never more than the installed size, never negative, no division by zero
        assertEquals(plain, TransferScale.installed(3 * gib, compressed, plain))
        assertEquals(0L, TransferScale.installed(-5, compressed, plain))
        assertEquals(0L, TransferScale.installed(10, 0, plain))
        // done * plain would overflow a Long here (2^30 * 60 * 2^30 > 2^63)
        val huge = 60 * gib
        assertEquals(huge / 2, TransferScale.installed(gib, compressed, huge))
        assertEquals(huge, TransferScale.installed(compressed, compressed, huge))
    }

    @Test
    fun spaceOfACompressedDownloadCountsTheMissingCompressedBytesAndTheWholeUnpackedFile() {
        assertEquals(
            (2 * gib - gib / 2) + 5 * gib + RegionDownloader.RESERVE_BYTES,
            RegionDownloader.neededSpaceCompressed(2 * gib, gib / 2, 5 * gib),
        )
    }

    @Test
    fun gzipIsUnpackedAndHashed() = runBlocking {
        val plain = ByteArray(200_000) { (it % 251).toByte() }
        val gz = tmp.newFile("r.tar.gz.part").also { it.writeBytes(gzip(plain)) }
        val out = File(tmp.root, "r.tar.unpack")
        val result = GzipUnpack.unpack(gz, out, plain.size.toLong(), bufferSize = 4096)
        assertEquals(GzipUnpack.Result.Ok(plain.size.toLong(), sha(plain)), result)
        assertTrue(out.readBytes().contentEquals(plain))
    }

    @Test
    fun corruptGzipIsReportedAndLeavesNoOutput() = runBlocking {
        val out = File(tmp.root, "r.tar.unpack")
        val notGzip = tmp.newFile("a.gz").also { it.writeBytes(ByteArray(1000) { 7 }) }
        assertEquals(GzipUnpack.Result.Corrupt, GzipUnpack.unpack(notGzip, out, 10_000))
        assertFalse(out.exists())
        // cut short
        val full = gzip(ByteArray(50_000) { (it % 13).toByte() })
        val cut = tmp.newFile("b.gz").also { it.writeBytes(full.copyOf(full.size / 2)) }
        assertEquals(GzipUnpack.Result.Corrupt, GzipUnpack.unpack(cut, out, 50_000))
        assertFalse(out.exists())
        // a damaged byte in the middle of a stream of varied data
        val random = java.util.Random(3)
        val varied = gzip(ByteArray(50_000) { (random.nextInt(16) + 'a'.code).toByte() })
        varied[varied.size / 2] = (varied[varied.size / 2] + 1).toByte()
        val damaged = tmp.newFile("c.gz").also { it.writeBytes(varied) }
        val result = GzipUnpack.unpack(damaged, out, 50_000)
        // the inflater or the CRC of the trailer finds it (or the damage unpacks to more bytes than expected)
        assertTrue(result.toString(), result == GzipUnpack.Result.Corrupt || result == GzipUnpack.Result.Overrun)
        assertFalse(out.exists())
    }

    @Test
    fun aGzipBombStopsAtTheExpectedSize() = runBlocking {
        val bomb = tmp.newFile("bomb.gz").also { it.writeBytes(gzip(ByteArray(1024 * 1024))) }
        val out = File(tmp.root, "r.tar.unpack")
        assertEquals(GzipUnpack.Result.Overrun, GzipUnpack.unpack(bomb, out, 1000, bufferSize = 4096))
        assertFalse(out.exists())
    }

    @Test
    fun aMissingSourceIsAStorageError() = runBlocking {
        val out = File(tmp.root, "r.tar.unpack")
        assertEquals(GzipUnpack.Result.Storage, GzipUnpack.unpack(File(tmp.root, "nope.gz"), out, 1000))
        assertFalse(out.exists())
    }

    @Test
    fun cancelDeletesTheOutput() {
        val out = File(tmp.root, "r.tar.unpack")
        // A stream that never ends: the same gzip member over and over (GZIPInputStream reads concatenated members while
        // more input is available), slowly, so the unpack runs until the cancel
        val endless = object : InputStream() {
            val gz = gzip(ByteArray(64 * 1024))
            var pos = 0
            override fun available(): Int = 1
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= gz.size) pos = 0
                val n = minOf(len, gz.size - pos)
                System.arraycopy(gz, pos, b, off, n)
                pos += n
                Thread.sleep(1)
                return n
            }
        }
        val error = runCatching {
            runBlocking {
                val job = async(Dispatchers.IO) { GzipUnpack.unpack(endless, out, Long.MAX_VALUE, bufferSize = 4096) }
                while (!out.exists() || out.length() < 200_000) Thread.sleep(5)
                job.cancel()
                job.await()
            }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertFalse(out.exists())
    }

    // Proves that GZIPInputStream checks the size of an output above 4 GiB (ISIZE is the size mod 2^32). Slow (minutes):
    // only with -Dslow=true
    @Test
    fun gzipStreamsAboveFourGibAreRead() {
        assumeTrue(System.getProperty("slow") == "true")
        val total = 4L * gib + gib / 2
        val pipeIn = java.io.PipedInputStream(1 shl 20)
        val pipeOut = java.io.PipedOutputStream(pipeIn)
        val writer = Thread {
            GZIPOutputStream(pipeOut, 1 shl 16).use { gz ->
                val chunk = ByteArray(1 shl 20)
                var left = total
                while (left > 0) {
                    val n = minOf(left, chunk.size.toLong()).toInt()
                    gz.write(chunk, 0, n)
                    left -= n
                }
            }
        }
        writer.start()
        var count = 0L
        GZIPInputStream(pipeIn, 1 shl 16).use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                count += n
            }
        }
        writer.join()
        assertEquals(total, count)
    }
}
