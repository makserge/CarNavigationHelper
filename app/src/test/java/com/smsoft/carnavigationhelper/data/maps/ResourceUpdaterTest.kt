package com.smsoft.carnavigationhelper.data.maps

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest

class ResourceUpdaterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val data = "charger data".toByteArray()
    private val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private var manifestCode = 200
    private var manifest = """{"resources":[{"kind":"chargers","name":"c.sqlite","size":${data.size},"sha256":"$sha"}]}"""
    private var fileRequests = 0

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/resources/manifest") { x ->
            val body = manifest.toByteArray()
            x.sendResponseHeaders(manifestCode, body.size.toLong())
            x.responseBody.use { it.write(body) }
        }
        createContext("/api/resources/files/") { x ->
            fileRequests++
            x.sendResponseHeaders(200, data.size.toLong())
            x.responseBody.use { it.write(data) }
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"

    @After
    fun stop() = server.stop(0)

    private fun updater() = ResourceUpdater { tmp.root }

    private fun check() = runBlocking { updater().check(base, "t") }

    @Test
    fun checkingDownloadsNothingAndDownloadingDoes() {
        File(tmp.root, "c.sqlite").writeText("old")
        val checked = check() as ResourceOutcome.Done
        assertEquals(listOf("c.sqlite"), checked.pending.map { it.name })
        assertEquals(0, fileRequests)
        assertEquals("old", File(tmp.root, "c.sqlite").readText())
        assertTrue(ResourceRules.succeeded(checked))
        val done = runBlocking { updater().download(base, "t", checked) }
        assertEquals(1, done.updated)
        assertTrue(done.pending.isEmpty())
        assertArrayEquals(data, File(tmp.root, "c.sqlite").readBytes())
    }

    @Test
    fun anEmptyListOrAMissingEndpointIsNotASuccessfulCheck() {
        manifest = """{"resources":[]}"""
        assertEquals(0, (check() as ResourceOutcome.Done).listed)
        assertFalse(ResourceRules.succeeded(check()))
        manifestCode = 404
        assertEquals(ResourceOutcome.NoEndpoint, check())
        assertFalse(ResourceRules.succeeded(check()))
        assertFalse(ResourceRules.succeeded(ResourceOutcome.Done(updated = 0, failed = 1, listed = 1)))
    }

    @Test
    fun onlyTheFirstDatabaseIsAutomatic() {
        assertTrue(ResourceRules.automatic(hasDatabase = false, firstUnfinished = false))
        assertTrue(ResourceRules.automatic(hasDatabase = true, firstUnfinished = true))
        assertFalse(ResourceRules.automatic(hasDatabase = true, firstUnfinished = false))
    }
}
