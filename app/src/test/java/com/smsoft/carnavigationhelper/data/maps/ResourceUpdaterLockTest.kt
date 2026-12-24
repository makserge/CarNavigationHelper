package com.smsoft.carnavigationhelper.data.maps

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch

/** The weekly charger update and the USB import write the same part file: never at the same time. */
class ResourceUpdaterLockTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun waitsForAnotherWriterAndTakesItsResult() = runBlocking {
        val dir = tmp.newFolder("chargers")
        val new = ByteArray(3_000) { it.toByte() }
        val sha = RegionDownloader.sha256Hex(tmp.newFile("source").apply { writeBytes(new) })
        val target = File(dir, "chargers-de.sqlite")
        val asked = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/resources/manifest") { ex ->
            val body = """{"resources":[{"kind":"chargers","name":"${target.name}","size":${new.size},"sha256":"$sha"}]}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            asked.countDown()
        }
        server.start()
        val mutex = FileLocks.mutexFor(target)
        mutex.lock()
        try {
            val update = async(Dispatchers.IO) {
                val updater = ResourceUpdater { dir }
                val base = "http://127.0.0.1:${server.address.port}"
                updater.download(base, "t", updater.check(base, "t") as ResourceOutcome.Done)
            }
            withTimeout(5_000) { while (asked.count > 0) delay(10) }
            delay(200)
            assertFalse(update.isCompleted)
            assertEquals(0, dir.list()!!.size)
            // the USB import installs the same version meanwhile (the server has no file to give)
            target.writeBytes(new)
            mutex.unlock()
            assertEquals(ResourceOutcome.Done(updated = 1, failed = 0, listed = 1), withTimeout(5_000) { update.await() })
        } finally {
            server.stop(0)
        }
    }
}
