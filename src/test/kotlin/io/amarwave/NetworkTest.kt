package io.amarwave

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** A bad network, against a small local server that fails in different ways. */
class NetworkTest {

    private val clients = mutableListOf<AmarWave>()
    private val servers = mutableListOf<Server>()

    @After
    fun stop() {
        clients.forEach { it.shutdown() }
        servers.forEach { it.stop() }
    }

    /** [dead]: connections that are open but never answer. [silent]: tries that get no answer at all. */
    private inner class Server(
        // Chosen here: with port 0 MockWebServer does not let a second server use the port again on Linux.
        port: Int = ServerSocket(0).use { it.localPort },
        val dead: (Int) -> Boolean = { false },
        val silent: (Int) -> Boolean = { false },
        val auth: (Int) -> MockResponse = { MockResponse() },
    ) {
        val tries = AtomicInteger()
        val asked = AtomicInteger()
        val subs = CopyOnWriteArrayList<JSONObject>()
        val authBodies = CopyOnWriteArrayList<JSONObject>()
        val open = CopyOnWriteArrayList<WebSocket>()
        private val web = MockWebServer()
        val port: Int

        init {
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path!!.startsWith("/auth")) {
                        authBodies += JSONObject(request.body.readUtf8())
                        return auth(asked.incrementAndGet())
                    }
                    val n = tries.incrementAndGet()
                    if (silent(n)) return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    return MockResponse().withWebSocketUpgrade(Connection(n))
                }
            }
            web.start(port)
            this.port = web.port
            servers += this
        }

        fun drop() = open.forEach { it.close(1001, null) }

        fun stop() {
            try { web.shutdown() } catch (_: Exception) {}
        }

        private inner class Connection(val n: Int) : WebSocketListener() {
            private fun send(ws: WebSocket, event: String, data: Any, channel: String? = null) {
                ws.send(JSONObject().put("event", event).put("data", data).put("channel", channel).put("id", "$n-0").toString())
            }

            override fun onOpen(ws: WebSocket, response: Response) {
                open += ws
                send(ws, "amarwave:connection_established", JSONObject().put("socket_id", "$n.5"))
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (dead(n)) return
                val msg = JSONObject(text)
                val data = msg.getJSONObject("data")
                when (msg.getString("event")) {
                    "amarwave:ping" -> send(ws, "amarwave:pong", JSONObject())
                    "amarwave:subscribe" -> {
                        subs += data
                        send(ws, "amarwave_internal:subscription_succeeded", JSONObject(), data.getString("channel"))
                    }
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                open -= ws
                ws.close(1000, null)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                open -= ws
            }
        }
    }

    private fun client(port: Int, change: (AmarWaveConfig) -> AmarWaveConfig = { it }): AmarWave {
        val config = AmarWaveConfig(
            appKey = "k", wsHost = "127.0.0.1", wsPort = port, forceTLS = false,
            reconnectDelay = 5, maxReconnectDelay = 20,
        )
        return AmarWave(change(config)).also { clients += it }
    }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 8000
        while (!check()) {
            if (System.currentTimeMillis() > end) fail("timeout: $what")
            Thread.sleep(5)
        }
    }

    @Test
    fun `comes back after a long outage and asks for what it missed`() {
        val first = Server()
        val aw = client(first.port)
        val tries = AtomicInteger()
        aw.bind("connecting") { tries.incrementAndGet() }
        val news = aw.subscribe("news")
        until("subscribed") { news.subscribed }
        first.stop()
        until("many tries") { tries.get() > 25 }
        assertFalse(news.subscribed)
        val second = Server(first.port)
        until("subscribed again") { news.subscribed }
        assertEquals("1-0", second.subs.single().getString("last_event_id"))
    }

    @Test
    fun `still gives up with maxRetries`() {
        val server = Server()
        val aw = client(server.port) { it.copy(maxRetries = 2) }
        val tries = AtomicInteger()
        aw.bind("connecting") { tries.incrementAndGet() }
        aw.connect()
        until("connected") { aw.state == ConnectionState.CONNECTED }
        server.stop()
        until("three tries") { tries.get() == 3 }
        Thread.sleep(3000)
        assertEquals(3, tries.get())
        assertEquals(ConnectionState.DISCONNECTED, aw.state)
    }

    @Test
    fun `leaves a dead connection that never answers`() {
        val server = Server(dead = { it == 1 })
        val aw = client(server.port) { it.copy(activityTimeout = 100, pongTimeout = 200) }
        aw.connect()
        until("a second connection") { server.tries.get() == 2 }
        Thread.sleep(800)
        assertEquals("the good connection stays", 2, server.tries.get())
        assertEquals(ConnectionState.CONNECTED, aw.state)
    }

    @Test
    fun `does not wait forever while connecting`() {
        val server = Server(silent = { it < 3 })
        val aw = client(server.port) { it.copy(connectTimeout = 300) }
        val errors = CopyOnWriteArrayList<String?>()
        aw.bind("error") { errors += (it as Throwable).message }
        aw.connect()
        until("connected") { aw.state == ConnectionState.CONNECTED }
        assertEquals(listOf("Connecting took too long", "Connecting took too long"), errors)
        Thread.sleep(500)
        assertEquals(3, server.tries.get())
    }

    @Test
    fun `asks the auth endpoint again, but not after a refusal`() {
        val server = Server(auth = {
            when (it) {
                1 -> MockResponse().setResponseCode(503)
                2 -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                3 -> MockResponse().setBody("<html>") // the login page of a public Wi-Fi
                4 -> MockResponse().setBody("""{"auth":"k:sig","channel_data":"{\"user_id\":\"u1\"}"}""")
                else -> MockResponse().setResponseCode(403)
            }
        })
        val url = "http://127.0.0.1:${server.port}/auth"
        val aw = client(server.port) { it.copy(authEndpoint = url, userAuthEndpoint = url, connectTimeout = 500) }
        val errors = CopyOnWriteArrayList<Any?>()
        val room = aw.subscribe("presence-room")
        room.bind("error") { errors += it }
        // Other channels do not wait for the slow one.
        val news = aw.subscribe("news")
        until("the public channel") { news.subscribed }
        until("subscribed") { room.subscribed }
        assertEquals(4, server.asked.get())
        assertEquals(listOf<Any?>("Auth endpoint returned 503"), errors)
        assertEquals("1.5", server.authBodies[0].getString("socket_id"))
        assertEquals("presence-room", server.authBodies[0].getString("channel_name"))
        val sent = server.subs.single { it.getString("channel") == "presence-room" }
        assertEquals("k:sig", sent.getString("auth"))
        assertEquals("""{"user_id":"u1"}""", sent.getString("channel_data"))

        val failed = CopyOnWriteArrayList<Any?>()
        aw.user.bind("error") { failed += it }
        aw.signin()
        until("refused") { failed.isNotEmpty() }
        Thread.sleep(200)
        assertEquals(listOf<Any?>("Auth endpoint returned 403"), failed)
        assertEquals(5, server.asked.get())
    }

    @Test
    fun `checkConnection comes back at once`() {
        val server = Server(dead = { it == 1 })
        val aw = client(server.port) { it.copy(reconnectDelay = 60_000, maxReconnectDelay = 60_000, pongTimeout = 200) }
        aw.checkConnection() // nobody connected yet
        assertEquals(ConnectionState.INITIALIZED, aw.state)
        aw.connect()
        until("connected") { aw.state == ConnectionState.CONNECTED }
        aw.checkConnection()
        until("the dead connection is noticed") { aw.state == ConnectionState.DISCONNECTED }

        // From many threads at the same moment: still one connection
        (1..8).map { Thread { aw.checkConnection() }.also(Thread::start) }.forEach(Thread::join)
        until("back at once") { aw.state == ConnectionState.CONNECTED }
        aw.checkConnection() // a working connection stays
        Thread.sleep(500)
        assertEquals(2, server.tries.get())
        assertEquals(ConnectionState.CONNECTED, aw.state)

        aw.disconnect()
        aw.checkConnection()
        Thread.sleep(100)
        assertEquals(ConnectionState.DISCONNECTED, aw.state)
        assertEquals(2, server.tries.get())
    }

    @Test
    fun `disconnect and connect directly after each other`() {
        val server = Server()
        val aw = client(server.port)
        val news = aw.subscribe("news")
        until("subscribed") { news.subscribed }
        aw.disconnect().connect()
        until("subscribed again") { news.subscribed }
        server.drop()
        until("one more") { server.tries.get() == 3 && news.subscribed }
        Thread.sleep(300)
        assertEquals(3, server.tries.get())
        assertEquals(1, server.open.size)
    }
}
