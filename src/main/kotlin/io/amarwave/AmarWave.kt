package io.amarwave

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

/** Close code of the server after it disconnected the user. */
private const val USER_DISCONNECTED = 4009

/**
 * AmarWave real-time WebSocket client for Android / JVM.
 *
 * ```kotlin
 * val aw = AmarWave(AmarWaveConfig(
 *     appKey    = "YOUR_APP_KEY",
 *     appSecret = "YOUR_APP_SECRET",
 *     cluster   = "default",
 *     forceTLS  = true,
 * ))
 *
 * aw.connection.bind("connected") {
 *     Log.d("AW", "Connected: ${aw.connection.socketId}")
 * }
 *
 * val ch = aw.subscribe("chat-room")
 * ch.bind("subscribed") { ch.publish("hello", mapOf("user" to "Ali")) }
 * ch.bind("hello")      { data -> Log.d("AW", data.toString()) }
 * ```
 */
class AmarWave(private val config: AmarWaveConfig) : EventEmitter() {

    // ── Public ────────────────────────────────────────────────────────────────

    /** Pusher-compatible connection proxy. Bind lifecycle events here. */
    val connection = Connection { socketId }

    /** Current connection state. */
    var state: ConnectionState = ConnectionState.INITIALIZED
        private set

    /** Socket ID assigned by the server. Null when disconnected. */
    @Volatile var socketId: String? = null
        private set

    /** The signed-in user. See [signin]. */
    val user = User()

    // ── Internal ──────────────────────────────────────────────────────────────

    @Volatile private var signinWanted = false
    @Volatile private var signingIn: String? = null

    private val log = Logger.getLogger("AmarWave")

    private val http: OkHttpClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    /** For requests, which must not hang on a bad network. */
    private val calls: OkHttpClient = http.newBuilder()
        .callTimeout(config.connectTimeout, TimeUnit.MILLISECONDS)
        .build()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "amarwave-scheduler").also { it.isDaemon = true }
    }

    /** Asks the app's own server, which can take long and must not hold up the timers. */
    private val work: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "amarwave-work").also { it.isDaemon = true }
    }

    /** Guards [webSocket], which tells an old socket from the current one. */
    private val socketLock = Any()
    @Volatile private var webSocket: WebSocket? = null
    private val channels = ConcurrentHashMap<String, Channel>()
    private val retries  = AtomicInteger(0)

    /** [connect] was called, and nobody disconnected since. */
    @Volatile private var wanted = false
    @Volatile private var connectTimer:  ScheduledFuture<*>? = null
    @Volatile private var activityTimer: ScheduledFuture<*>? = null
    @Volatile private var pongTimer:     ScheduledFuture<*>? = null
    @Volatile private var reconnectTimer: ScheduledFuture<*>? = null

    private val resolvedWsBase: String

    /** The address of the AmarWave API that this client uses. */
    val apiUrl: String

    init {
        val clusterKey = config.cluster.lowercase()
        val cluster    = CLUSTERS[clusterKey] ?: CLUSTERS["default"]!!
        val useTLS     = config.usesTLS(config.wsHost)

        resolvedWsBase = when {
            config.wsHost != null -> {
                val port = if (useTLS) config.wssPort else config.wsPort
                "${if (useTLS) "wss" else "ws"}://${config.wsHost}:$port"
            }
            else -> if (useTLS) cluster.wss else cluster.ws
        }

        apiUrl = when {
            config.apiHost != null -> "http${if (config.usesTLS(config.apiHost)) "s" else ""}://${config.apiHost}:${config.apiPort}"
            else -> cluster.api
        }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Open the WebSocket connection. No-op if already connecting/connected.
     * Returns `this` for chaining.
     */
    fun connect(): AmarWave {
        if (state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING) return this
        forgetSocket()?.cancel()
        clearTimers()
        wanted = true
        retries.set(0)
        openSocket()
        return this
    }

    /**
     * See now whether the connection still works, and connect again if not. Call it
     * when the app is opened again and when the network changed, so that nobody has
     * to wait for the next try.
     */
    fun checkConnection(): AmarWave {
        if (!wanted) return this
        if (webSocket == null) {
            clearTimers()
            retries.set(0)
            openSocket()
        } else if (state == ConnectionState.CONNECTED && pongTimer == null) {
            ping()
        }
        return this
    }

    /**
     * Close the connection. Auto-reconnect will NOT fire after this.
     * Returns `this` for chaining.
     */
    fun disconnect(): AmarWave {
        wanted = false
        val ws = forgetSocket()
        closed(0)
        ws?.close(1000, "user")
        return this
    }

    /**
     * Subscribe to a channel. Auto-connects if needed.
     * Returns a [Channel] immediately — safe to [Channel.bind] at once.
     *
     * @param channelName Channel name, e.g. "chat-room", "private-orders", "presence-lobby"
     */
    fun subscribe(channelName: String): Channel {
        channels[channelName]?.let { return it }
        val ch = Channel(channelName, this)
        channels[channelName] = ch
        if (state == ConnectionState.CONNECTED) {
            work.submit { doSubscribe(ch) } // may ask the app's own server
        } else {
            connect()
        }
        return ch
    }

    /**
     * Unsubscribe from a channel.
     * Returns `this` for chaining.
     */
    fun unsubscribe(channelName: String): AmarWave {
        channels[channelName] ?: return this
        rawSend(mapOf("event" to "amarwave:unsubscribe", "data" to mapOf("channel" to channelName)))
        channels.remove(channelName)
        return this
    }

    /**
     * Get an already-subscribed channel by name. Returns null if not subscribed.
     */
    fun channel(channelName: String): Channel? = channels[channelName]

    /**
     * Say which user is on this connection. Your server at
     * [AmarWaveConfig.userAuthEndpoint] confirms it. After a reconnect it is done
     * again. Auto-connects if needed.
     *
     * ```kotlin
     * aw.user.bind("new-order") { order -> println(order) }
     * aw.signin()
     * ```
     */
    fun signin(): AmarWave {
        signinWanted = true
        if (state != ConnectionState.CONNECTED) connect()
        else if (user.id == null) work.submit { doSignin() }
        return this
    }

    /**
     * Publish an event via HTTP POST to /api/v1/trigger.
     * Runs synchronously — call from a background thread or wrap in a coroutine.
     *
     * @return `true` if the server accepted the event.
     */
    fun publish(channel: String, event: String, data: Any? = null): Boolean {
        val body = JSONObject().apply {
            put("app_key",    config.appKey)
            put("app_secret", config.appSecret)
            put("channel",    channel)
            put("name",       event)
            put("data",       if (data == null) JSONObject.NULL else data)
        }.toString()

        return try {
            val req = Request.Builder()
                .url("$apiUrl/api/v1/trigger")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            calls.newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            log.warning("[AmarWave] publish error: ${e.message}")
            false
        }
    }

    /**
     * Push notifications for this Android app. Create it once and keep it.
     *
     * @param storage      where the device is remembered, for example SharedPreferences
     * @param authEndpoint full address on your server that confirms the user, needed for [Beams.setUser]
     * @param authHeaders  extra headers for [authEndpoint], such as the login token of the user
     */
    @JvmOverloads
    fun beams(storage: BeamsStorage, authEndpoint: String? = null, authHeaders: Map<String, String> = emptyMap()): Beams =
        Beams(http.newBuilder().readTimeout(15, TimeUnit.SECONDS).build(), apiUrl, config.appKey, storage, authEndpoint, authHeaders)

    // ── WebSocket ─────────────────────────────────────────────────────────────

    private fun buildWsUrl(): String {
        val url = "$resolvedWsBase/ws?app_key=${config.appKey}&members=1"
        log.fine("[AmarWave] WS URL: $url")
        return url
    }

    private fun openSocket() {
        if (webSocket != null) return
        setState(ConnectionState.CONNECTING)
        val req = Request.Builder()
            .url(buildWsUrl())
            .addHeader("Origin",     "https://amarwave.com")
            .addHeader("User-Agent", "AmarWave-Kotlin/1.0")
            .build()
        val ws = synchronized(socketLock) {
            // Another thread was faster, or a listener called disconnect().
            if (webSocket != null || !wanted) return
            http.newWebSocket(req, listener).also { webSocket = it }
        }
        connectTimer = scheduler.schedule({
            if (socketId != null || !isCurrent(ws)) return@schedule
            val error = SocketTimeoutException("Connecting took too long")
            emit("error", error)
            connection.fireError(error)
            drop(ws)
        }, config.connectTimeout, TimeUnit.MILLISECONDS)
    }

    /** A socket that was given up can still report something later. */
    private fun isCurrent(ws: WebSocket) = synchronized(socketLock) { ws === webSocket }

    /** Takes the socket away, so that only one caller handles its end. */
    private fun forgetSocket(only: WebSocket? = null): WebSocket? = synchronized(socketLock) {
        webSocket?.takeIf { only == null || it === only }?.also { webSocket = null }
    }

    /** Ends the connection without waiting for an answer, which a dead one never gives. */
    private fun drop(ws: WebSocket) {
        if (forgetSocket(ws) == null) return
        closed(0)
        ws.cancel()
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(ws: WebSocket, response: Response) {
            log.fine("[AmarWave] WebSocket opened")
            // wait for connection_established message
        }

        override fun onMessage(ws: WebSocket, text: String) {
            if (!isCurrent(ws)) return
            clearPongTimer() // any message shows that the connection works
            resetActivityTimer()
            handleRawMessage(text)
        }

        override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
            if (forgetSocket(ws) == null) return
            log.warning("[AmarWave] WS failure: ${t.message}")
            emit("error", t)
            connection.fireError(t)
            closed(0)
        }

        // Without an answer to the server's close, OkHttp never calls onClosed.
        override fun onClosing(ws: WebSocket, code: Int, reason: String) {
            ws.close(1000, null)
        }

        override fun onClosed(ws: WebSocket, code: Int, reason: String) {
            log.fine("[AmarWave] WS closed: $code $reason")
            if (forgetSocket(ws) != null) closed(code)
        }
    }

    /** The channel of a message, also the one with the events for the user. */
    private fun channelOf(name: String): Channel? =
        channels[name] ?: user.channel?.takeIf { it.name == name }

    private fun handleRawMessage(raw: String) {
        val obj = try { JSONObject(raw) } catch (_: Exception) { return }
        val event   = obj.optString("event")
        val channel = obj.optString("channel")
        val data    = parseData(obj.opt("data"))
        val id      = obj.optString("id").ifEmpty { null }

        when (event) {
            "amarwave:connection_established" -> {
                val dataObj = data as? Map<*, *>
                socketId    = dataObj?.get("socket_id") as? String
                retries.set(0)
                connectTimer?.cancel(false)
                setState(ConnectionState.CONNECTED)
                log.info("[AmarWave] Connected — socket_id=$socketId")
                // Reset flags on the WS thread, then dispatch doSubscribe (which may
                // make a blocking HTTP call for server-side auth) to another thread so
                // we never block OkHttp's internal WebSocket listener thread.
                val pending = channels.values.map { it.also { ch -> ch.subscribed = false } }
                work.submit {
                    pending.forEach { doSubscribe(it) }
                    if (signinWanted) doSignin()
                }
            }

            "amarwave:signin_success" -> {
                val signed = (data as? Map<*, *>)?.get("user_data") as? String
                (parseData(signed) as? Map<*, *>)?.let { doSubscribe(user.signedIn(it, this)) }
            }

            "amarwave_internal:watchlist_events" ->
                ((data as? Map<*, *>)?.get("events") as? org.json.JSONArray)?.let { user.watchlist.changed(it) }

            "amarwave_internal:subscription_count" -> {
                val count = ((data as? Map<*, *>)?.get("subscription_count") as? Number)?.toInt()
                channelOf(channel)?.let {
                    it.subscriptionCount = count
                    it.fireEvent("subscription_count", count)
                }
            }

            "amarwave:cache_miss" -> channelOf(channel)?.fireEvent("cache_miss", null)

            "amarwave:disconnected" -> {
                // The server closed the connections of this user: do not come back.
                if (((data as? Map<*, *>)?.get("code") as? Number)?.toInt() == USER_DISCONNECTED) wanted = false
                emit(event, mapOf("channel" to channel, "data" to data))
            }

            "amarwave:error" -> {
                val msg = when (val d = data) {
                    is Map<*, *> -> d["message"] as? String ?: d.toString()
                    else         -> d?.toString() ?: "Server error"
                }
                log.warning("[AmarWave] Server error: $msg")
                if (msg.startsWith("user sign-in")) user.emit("error", msg)
                emit("error", RuntimeException(msg))
                connection.fireError(RuntimeException(msg))
            }

            "amarwave:pong" -> Unit

            "amarwave_internal:subscription_succeeded" -> {
                channelOf(channel)?.let { ch ->
                    ch.subscribed = true
                    ch.lastEventId = ch.lastEventId ?: id
                    ch.setMembers(data)
                    ch.fireEvent("subscribed", data)
                    // flushQueue makes blocking HTTP publish calls — dispatch off WS thread
                    work.submit { ch.flushQueue() }
                    log.info("[AmarWave] Subscribed → $channel")
                }
            }

            "amarwave_internal:subscription_error" -> {
                channels[channel]?.fireEvent("error", data)
                log.warning("[AmarWave] Subscription error on $channel: $data")
            }

            "amarwave_internal:member_added", "amarwave_internal:member_removed" -> {
                (data as? Map<*, *>)?.let { channels[channel]?.memberEvent(event.endsWith("added"), it) }
            }

            else -> {
                channelOf(channel)?.let { ch ->
                    if (id != null) ch.lastEventId = id
                    ch.fireEvent(event, data)
                }
                emit(event, mapOf("channel" to channel, "data" to data))
            }
        }
    }

    private fun parseData(raw: Any?): Any? = when (raw) {
        null, JSONObject.NULL -> null
        is String -> try {
            val obj = JSONObject(raw)
            jsonObjectToMap(obj)
        } catch (_: Exception) { raw }
        is JSONObject -> jsonObjectToMap(raw)
        else -> raw
    }

    private fun jsonObjectToMap(obj: JSONObject): Map<String, Any?> {
        val map = mutableMapOf<String, Any?>()
        obj.keys().forEach { key ->
            map[key] = when (val v = obj.get(key)) {
                JSONObject.NULL -> null
                is JSONObject   -> jsonObjectToMap(v)
                else            -> v
            }
        }
        return map
    }

    // ── User sign-in ──────────────────────────────────────────────────────────

    private fun doSignin(tries: Int = 0) {
        val socket = socketId ?: return
        if (tries == 0 && signingIn == socket) return
        signingIn = socket
        ask(config.userAuthEndpoint, JSONObject().put("socket_id", socket), socket, tries, { signinWanted },
            { user.emit("error", it) }, { doSignin(tries + 1) }, { signingIn = null }) { signed ->
            rawSend(mapOf("event" to "amarwave:signin", "data" to mapOf(
                "auth" to signed.getString("auth"), "user_data" to signed.getString("user_data"))))
        }
    }

    // ── Subscribe ─────────────────────────────────────────────────────────────

    internal fun doSubscribe(ch: Channel, tries: Int = 0) {
        val name = ch.name
        val socket = socketId ?: return
        val data = mutableMapOf<String, Any>("channel" to name)

        try {
            when {
                // ── Client-side HMAC (appSecret provided) ───────────────────
                name.startsWith("presence-") && config.appSecret.isNotEmpty() -> {
                    val channelData = JSONObject()
                        .put("user_id",   uid())
                        .put("user_info", JSONObject())
                        .toString()
                    val sig = hmacSha256(config.appSecret, "${socketId}:${name}:${channelData}")
                    data["auth"]         = "${config.appKey}:$sig"
                    data["channel_data"] = channelData
                }
                name.startsWith("private-") && config.appSecret.isNotEmpty() -> {
                    // Signed string: "<socket_id>:<channel_name>"
                    val sig = hmacSha256(config.appSecret, "${socketId}:${name}")
                    data["auth"] = "${config.appKey}:$sig"
                }
                // ── Server-side auth (no appSecret — call authEndpoint) ──────
                name.startsWith("private-") || name.startsWith("presence-") -> {
                    ask(config.authEndpoint, JSONObject().put("socket_id", socket).put("channel_name", name), socket, tries,
                        { channels[name] === ch }, { ch.fireEvent("error", it) }, { doSubscribe(ch, tries + 1) }) { signed ->
                        signed.keys().forEach { key -> data[key] = signed.get(key) }
                        sendSubscribe(ch, data)
                    }
                    return
                }
            }
        } catch (e: Exception) {
            ch.fireEvent("error", e.message)
            return
        }
        sendSubscribe(ch, data)
    }

    private fun sendSubscribe(ch: Channel, data: MutableMap<String, Any>) {
        // After a reconnect the server first sends what this channel missed.
        ch.lastEventId?.let { data["last_event_id"] = it }
        (data["channel_data"] as? String)?.let { ch.setMe(parseData(it)) }
        rawSend(mapOf("event" to "amarwave:subscribe", "data" to data))
    }

    internal fun sendClientEvent(channel: String, event: String, data: Any?): Boolean {
        if (state != ConnectionState.CONNECTED) return false
        return rawSend(mapOf("event" to event, "channel" to channel, "data" to (data ?: emptyMap<String, Any>())))
    }

    /**
     * Asks the app's own server for a signature and gives it to [signed]. On a bad
     * network it calls [again] a little later, as long as the connection is the same
     * and [needed]. A refusal is final. [failed] hears about the first problem and
     * about a refusal, and [end] is called when nothing more is tried.
     *
     * The server answers `{"auth":"<appKey>:<hmac_sha256_hex>"}`, for presence
     * channels with `"channel_data":"{\"user_id\":\"...\",\"user_info\":{}}"` too.
     */
    private fun ask(
        url: String, body: JSONObject, socket: String, tries: Int, needed: () -> Boolean,
        failed: (String) -> Unit, again: () -> Unit, end: () -> Unit = {}, signed: (JSONObject) -> Unit,
    ) {
        fun same() = socket == socketId && needed()
        if (!same()) return end()
        var refused = false
        val answer = try {
            val req = Request.Builder().url(url)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .addHeader("Content-Type", "application/json")
            config.authHeaders.forEach { (k, v) -> req.addHeader(k, v) }
            calls.newCall(req.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    refused = resp.code < 500 && resp.code != 408 && resp.code != 429
                    throw Exception("Auth endpoint returned ${resp.code}")
                }
                JSONObject(resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            // A wrong address never gets better.
            if (e is IllegalArgumentException) refused = true
            if (!same()) return end()
            val message = e.message ?: "Auth request failed"
            if (tries == 0 || refused) failed(message)
            if (refused) return end()
            log.warning("[AmarWave] $message, trying again")
            work.schedule(again, delay(tries), TimeUnit.MILLISECONDS)
            return
        }
        if (same()) signed(answer) // otherwise connected again meanwhile
        end()
    }

    // ── Timers ────────────────────────────────────────────────────────────────

    private fun resetActivityTimer() {
        clearActivityTimer()
        activityTimer = scheduler.schedule({ ping() }, config.activityTimeout, TimeUnit.MILLISECONDS)
    }

    private fun ping() {
        val ws = webSocket ?: return
        clearPongTimer()
        pongTimer = scheduler.schedule({
            log.warning("[AmarWave] Pong timeout — reconnecting")
            drop(ws)
        }, config.pongTimeout, TimeUnit.MILLISECONDS)
        rawSend(mapOf("event" to "amarwave:ping", "data" to emptyMap<String, Any>()))
    }

    private fun clearActivityTimer() {
        activityTimer?.cancel(false)
        activityTimer = null
    }

    private fun clearPongTimer() {
        pongTimer?.cancel(false)
        pongTimer = null
    }

    private fun clearTimers() {
        connectTimer?.cancel(false)
        connectTimer = null
        clearActivityTimer()
        clearPongTimer()
        reconnectTimer?.cancel(false)
        reconnectTimer = null
    }

    // ── Reconnect ─────────────────────────────────────────────────────────────

    /** After [forgetSocket]. */
    private fun closed(code: Int) {
        clearTimers()
        socketId = null
        user.left()
        channels.values.forEach { it.subscribed = false; it.subscriptionCount = null }
        if (code == USER_DISCONNECTED) wanted = false
        if (wanted) {
            if (config.maxRetries > 0 && retries.get() >= config.maxRetries) {
                log.warning("[AmarWave] Max reconnect attempts reached")
            } else {
                val delay = delay(retries.getAndIncrement())
                log.info("[AmarWave] Reconnecting in ${delay}ms (attempt ${retries.get()})…")
                reconnectTimer = scheduler.schedule({ openSocket() }, delay, TimeUnit.MILLISECONDS)
            }
        }
        setState(ConnectionState.DISCONNECTED) // last, because a listener may call connect()
    }

    /** Doubles with each try. Partly random, so that not everybody comes back at the same moment. */
    private fun delay(tries: Int): Long {
        val delay = minOf(config.reconnectDelay shl minOf(tries, 20), config.maxReconnectDelay)
        return (delay * (0.5 + Math.random() / 2)).toLong()
    }

    // ── Utilities ─────────────────────────────────────────────────────────────

    private fun rawSend(payload: Map<String, Any?>): Boolean {
        val ws = webSocket ?: return false
        if (ws.send(JSONObject(payload).toString())) return true
        log.warning("[AmarWave] Send failed — socket may be closing")
        return false
    }

    private fun setState(newState: ConnectionState) {
        state = newState
        emit(newState.name.lowercase())
        connection.fireState(newState)
    }

    /**
     * Shutdown the internal OkHttp dispatcher and scheduler.
     * Call this when your app/component is destroyed to free resources.
     */
    fun shutdown() {
        disconnect()
        scheduler.shutdown()
        work.shutdownNow()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}
