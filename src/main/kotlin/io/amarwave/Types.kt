package io.amarwave

/** Current state of the WebSocket connection. */
enum class ConnectionState {
    INITIALIZED, CONNECTING, CONNECTED, DISCONNECTED
}

/** SDK configuration passed to [AmarWave]. */
data class AmarWaveConfig(
    /** Your app's public key. */
    val appKey: String,
    /** Your app's secret — used for HMAC auth on private/presence channels. */
    val appSecret: String = "",
    /** Named cluster: "default", "eu", "us", "ap1", "ap2". */
    val cluster: String = "default",
    /** Override WebSocket hostname (skips cluster resolution when set). */
    val wsHost: String? = null,
    /** Plain-WebSocket port. Default: 80. */
    val wsPort: Int = 80,
    /** TLS WebSocket port. Default: 443. */
    val wssPort: Int = 443,
    /** Override API hostname. */
    val apiHost: String? = null,
    /** API port. Default: 8000. */
    val apiPort: Int = 8000,
    /**
     * true: always wss:// and https://. false: plain ws:// and http://.
     * null (default): TLS is on, and off only for a local server (localhost or a private network IP address).
     */
    val forceTLS: Boolean? = null,
    /** Server auth endpoint for private/presence channels (server-side auth mode). */
    val authEndpoint: String = "/broadcasting/auth",
    /** Headers sent with server-auth requests. */
    val authHeaders: Map<String, String> = emptyMap(),
    /** Initial reconnect delay in ms. Doubles on each failure (exponential back-off). */
    val reconnectDelay: Long = 1_000L,
    /** Maximum reconnect delay in ms. */
    val maxReconnectDelay: Long = 30_000L,
    /** Maximum reconnect attempts. 0 never gives up. */
    val maxRetries: Int = 0,
    /** Inactivity timeout before a ping is sent (ms). */
    val activityTimeout: Long = 25_000L,
    /** Time to wait for a pong before reconnecting (ms). */
    val pongTimeout: Long = 15_000L,
    /** Full address on your server that confirms the user for [AmarWave.signin]. Uses [authHeaders]. */
    val userAuthEndpoint: String = "/broadcasting/user-auth",
    /** How long connecting may take before it is tried again (ms). Also for one request to your auth endpoints. */
    val connectTimeout: Long = 20_000L,
)

/** 10.x.x.x, 127.x.x.x, 172.16.x.x to 172.31.x.x and 192.168.x.x */
private val LOCAL_IPV4 =
    Regex("""(10|127)(\.\d{1,3}){3}|172\.(1[6-9]|2\d|3[01])(\.\d{1,3}){2}|192\.168(\.\d{1,3}){2}""")

/**
 * True for a server on the developer's own PC or local network. TLS is off by default only for
 * these. Looks at the text of the host and makes no DNS lookup.
 */
internal fun isLocalServer(cluster: String, hostname: String?): Boolean {
    val host = hostname.orEmpty().lowercase().removeSurrounding("[", "]")
    return cluster.lowercase() == "local" || host == "localhost" || host.endsWith(".localhost") ||
        host == "::1" || LOCAL_IPV4.matches(host)
}

/** Whether to use TLS for [hostname], or for the cluster's own host when it is null. */
internal fun AmarWaveConfig.usesTLS(hostname: String?): Boolean =
    forceTLS ?: !isLocalServer(cluster, hostname)

/** @internal Resolved cluster URLs. */
internal data class ClusterConfig(
    val wss: String,
    val ws:  String,
    val api: String,
)

/** A single event registered with [Channel.bind]. */
internal typealias EventHandler = (data: Any?) -> Unit
