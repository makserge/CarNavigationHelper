package com.smsoft.carnavigationhelper.evsync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress

class HttpEvSettingsApiTest {
    private lateinit var server: HttpServer
    private var handler: (HttpExchange) -> Unit = { it.sendResponseHeaders(500, -1) }
    private val seen = ArrayList<Triple<String, String?, String>>()

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            seen += Triple(ex.requestMethod + " " + ex.requestURI.path, ex.requestHeaders.getFirst("Authorization"),
                ex.requestBody.readBytes().toString(Charsets.UTF_8))
            handler(ex)
            ex.close()
        }
        server.start()
    }

    @After
    fun stop() = server.stop(0)

    private fun api(token: String = "tok") = HttpEvSettingsApi("http://127.0.0.1:${server.address.port}/", token)

    private fun answer(code: Int, body: String) = { ex: HttpExchange ->
        val bytes = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    @Test
    fun getReadsRevisionAndSettingsAndSendsTheBearerToken() {
        handler = answer(200, """{"revision":3,"updated_at":"x","settings":{"cards":["A"]}}""")
        val r = api().get() as EvFetchResult.Ok
        assertEquals(3, r.doc.revision)
        assertEquals(setOf("A"), EvSettingsDoc.parse(r.doc.settings).prefs.ownedCards)
        assertEquals(Triple("GET /api/settings/ev", "Bearer tok", ""), seen.single())
    }

    @Test
    fun emptyStoreIsRevisionZero() {
        handler = answer(200, """{"revision":0,"updated_at":null,"settings":{}}""")
        val r = api().get() as EvFetchResult.Ok
        assertEquals(RemoteDoc(0, JsonObject(emptyMap())), r.doc)
    }

    @Test
    fun getMapsStatusCodes() {
        handler = answer(401, "{}")
        assertEquals(EvFetchResult.Unauthorized, api().get())
        handler = answer(404, "{}")
        assertEquals(EvFetchResult.NotSupported, api().get())
        handler = answer(503, "{}")
        assertEquals(EvFetchResult.ServerError(503), api().get())
        handler = answer(200, "not json")
        assertEquals(EvFetchResult.Malformed, api().get())
        handler = answer(200, """{"revision":"x","settings":{}}""")
        assertEquals(EvFetchResult.Malformed, api().get())
        handler = answer(200, """{"revision":1,"settings":[]}""")
        assertEquals(EvFetchResult.Malformed, api().get())
    }

    @Test
    fun anOversizedAnswerIsMalformedNotAnOutOfMemory() {
        val big = "x".repeat(5_100_000)
        handler = answer(200, """{"revision":1,"settings":{},"pad":"$big"}""")
        assertEquals(EvFetchResult.Malformed, api().get())
    }

    @Test
    fun redirectsAreNotFollowedAndTheTokenStaysHome() {
        handler = { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:1/evil")
            ex.sendResponseHeaders(302, -1)
        }
        assertEquals(EvFetchResult.ServerError(302), api().get())
        assertEquals(1, seen.size)
    }

    @Test
    fun putSendsBaseRevisionAndSettings() {
        handler = answer(200, """{"revision":2,"updated_at":"x","settings":{}}""")
        val settings = EvSettingsDoc.EMPTY
        val r = api().put(1, settings) as EvPutResult.Ok
        assertEquals(2, r.doc.revision)
        val (call, auth, body) = seen.single()
        assertEquals("PUT /api/settings/ev", call)
        assertEquals("Bearer tok", auth)
        val sent = EvSettingsDoc.parseText(body)!!
        assertEquals("1", sent["base_revision"].toString())
        assertEquals(settings, sent["settings"])
    }

    @Test
    fun putMapsConflictAndRefusals() {
        handler = answer(409, """{"error":"revision_conflict","revision":5,"settings":{"cards":["B"]}}""")
        val c = api().put(1, EvSettingsDoc.EMPTY) as EvPutResult.Conflict
        assertEquals(5, c.current.revision)
        handler = answer(409, "garbage")
        assertEquals(EvPutResult.Malformed, api().put(1, EvSettingsDoc.EMPTY))
        handler = answer(400, "{}")
        assertEquals(EvPutResult.Rejected, api().put(1, EvSettingsDoc.EMPTY))
        handler = answer(413, "{}")
        assertEquals(EvPutResult.Rejected, api().put(1, EvSettingsDoc.EMPTY))
        handler = answer(401, "{}")
        assertEquals(EvPutResult.Unauthorized, api().put(1, EvSettingsDoc.EMPTY))
        handler = answer(500, "{}")
        assertEquals(EvPutResult.ServerError(500), api().put(1, EvSettingsDoc.EMPTY))
    }

    @Test
    fun aDocumentOverOneMegabyteIsNotSent() {
        val cards = (1..60_000).joinToString(",") { "\"card number $it\"" }
        val big = EvSettingsDoc.parseText("""{"cards":[$cards]}""")!!
        assertEquals(EvPutResult.Rejected, api().put(0, big))
        assertTrue(seen.isEmpty())
    }

    @Test
    fun anUnreachableServerIsANetworkError() {
        val dead = HttpEvSettingsApi("http://127.0.0.1:1", "tok")
        assertTrue(dead.get() is EvFetchResult.NetworkError)
        assertTrue(dead.put(0, EvSettingsDoc.EMPTY) is EvPutResult.NetworkError)
    }

    @Test
    fun aBadAddressIsNotACrash() {
        assertTrue(HttpEvSettingsApi("ftp://x", "t").get() is EvFetchResult.ServerError)
        assertTrue(HttpEvSettingsApi("", "t").get() is EvFetchResult.ServerError)
    }

    @Test
    fun parseDocRejectsNegativeRevisionAndNonObjects() {
        assertNull(HttpEvSettingsApi.parseDoc(null))
        assertNull(HttpEvSettingsApi.parseDoc("[]"))
        assertNull(HttpEvSettingsApi.parseDoc("""{"revision":-1,"settings":{}}"""))
        assertNotNull(HttpEvSettingsApi.parseDoc("""{"revision":0,"settings":{}}"""))
    }
}
