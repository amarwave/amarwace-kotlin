package io.amarwave

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Runs against a small copy of the server on this computer. */
class BeamsTest {

    private val devices = mutableMapOf<String, JSONObject>()
    private var next = 1
    private var calls = 0
    private val reports = LinkedBlockingQueue<String>()
    private lateinit var server: HttpServer

    private val storage = object : BeamsStorage {
        val saved = mutableMapOf<String, String>()
        override fun read(key: String) = saved[key]
        override fun write(key: String, value: String?) {
            if (value == null) saved.remove(key) else saved[key] = value
        }
    }

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            calls++
            val req = JSONObject(exchange.requestBody.bufferedReader().readText())
            val (status, answer) = answer(exchange.requestURI.path, req, exchange.requestHeaders.getFirst("Authorization"))
            val bytes = answer.toString().toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After
    fun stopServer() = server.stop(0)

    private fun view(d: JSONObject) = JSONObject()
        .put("device_id", d["device_id"]).put("user_id", d["user_id"]).put("interests", d["interests"])

    private fun answer(path: String, req: JSONObject, login: String?): Pair<Int, JSONObject> {
        if (path == "/shop/auth") {
            if (login != "Bearer ali") return 404 to JSONObject()
            return 200 to JSONObject().put("auth", "KEY:${req["device_id"]}|${req["user_id"]}")
        }
        assertEquals("KEY", req["app_key"])
        if (path == "/api/v1/beams/browser/reports") {
            reports.add("${req["report"]} ${req["event"]}")
            return 200 to JSONObject()
        }
        val parts = path.removePrefix("/api/v1/beams/browser/devices").split("/")
        if (parts.size == 1) {
            val known = devices[req.optString("device_id")]?.takeIf { it["token"] == req.optString("token") }
            val device = known ?: JSONObject().put("device_id", "${next++}").put("token", "secret")
                .put("user_id", "").put("interests", JSONArray()).also { devices[it.getString("device_id")] = it }
            device.put("fcm", "${req["platform"]}:${req["fcm_token"]}")
            val view = view(device)
            if (known == null) view.put("token", "secret")
            return 200 to JSONObject().put("data", view)
        }
        val device = devices[parts[1]]?.takeIf { it["token"] == req["token"] }
            ?: return 404 to JSONObject().put("message", "device not found")
        when (parts[2]) {
            "delete" -> devices.remove(parts[1])
            "user" -> {
                val user = req.getString("user_id")
                if (user.isNotEmpty() && req.optString("auth") != "KEY:${parts[1]}|$user") return 403 to JSONObject()
                device.put("user_id", user)
            }
            "interests" -> {
                val names = device.getJSONArray("interests").map { it as String }.toMutableList()
                req.optJSONArray("remove")?.forEach { names.remove(it) }
                req.optJSONArray("add")?.forEach { names.add(it as String) }
                device.put("interests", JSONArray(names))
            }
        }
        return 200 to JSONObject().put("data", view(device))
    }

    private fun fails(text: String, block: () -> Unit) {
        try {
            block()
        } catch (e: BeamsException) {
            assertTrue(e.message, e.message!!.contains(text))
            return
        }
        fail("no error: $text")
    }

    @Test
    fun `Beams saves the phone, its interests and its user`() {
        val port = server.address.port
        val aw = AmarWave(AmarWaveConfig(appKey = "KEY", apiHost = "127.0.0.1", apiPort = port))
        val auth = "http://127.0.0.1:$port/shop/auth"
        val login = mapOf("Authorization" to "Bearer ali")
        val beams = aw.beams(storage, auth, login)

        assertNull(beams.state)
        fails("Call start() first") { beams.addInterest("news") }
        assertEquals(BeamsState("1", null, emptyList()), beams.start("t1"))
        beams.addInterest("news")
        beams.addInterest("sport")
        beams.setUser("ali")
        beams.removeInterest("sport")
        assertEquals(BeamsState("1", "ali", listOf("news")), beams.state)

        // After a restart nothing is asked, and a new Firebase token keeps the device
        val before = calls
        val again = aw.beams(storage, auth, login)
        again.start("t1")
        again.addInterest("news")
        assertEquals(before, calls)
        again.start("t2")
        assertEquals("android:t2", devices["1"]!!["fcm"])
        assertEquals(BeamsState("1", "ali", listOf("news")), again.state)
        again.clearUser()
        assertNull(again.state!!.userId)

        // The server deleted the device
        devices.clear()
        again.addInterest("sport")
        assertEquals(BeamsState("2", null, listOf("news", "sport")), again.state)

        // The customer's server says no. Its 404 must not look like a missing device
        fails("did not confirm") { aw.beams(storage, auth).setUser("sara") }
        fails("authEndpoint") { aw.beams(storage).setUser("sara") }
        assertEquals(3, next)

        again.stop()
        assertNull(again.state)
        assertTrue(devices.isEmpty())
        aw.shutdown()
    }

    @Test
    fun `reports what was opened and what arrived`() {
        val aw = AmarWave(AmarWaveConfig(appKey = "KEY", apiHost = "127.0.0.1", apiPort = server.address.port))
        val beams = aw.beams(storage)
        beams.opened(null)
        beams.opened("")
        beams.opened("c1")
        assertEquals("c1 opened", reports.poll(5, TimeUnit.SECONDS))
        beams.delivered("c2")
        assertEquals("c2 delivered", reports.poll(5, TimeUnit.SECONDS))
        assertTrue(reports.isEmpty())
        AmarWave(AmarWaveConfig(appKey = "KEY", apiHost = "127.0.0.1", apiPort = 1)).beams(storage).opened("c3") // nobody there
        aw.shutdown()
    }
}
