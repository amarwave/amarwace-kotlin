package io.amarwave.calls

import android.content.Context
import android.util.Log
import io.amarwave.AmarWave
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** What calls use of [AmarWave]. The tests use another one. */
internal interface Line {
    val api: String
    val me: String?

    /** On any thread. */
    fun listen(news: (JSONObject) -> Unit, signedIn: () -> Unit)
}

/** Sends JSON, and returns the status and the text of the answer. */
internal typealias Send = suspend (url: String, body: JSONObject, headers: Map<String, String>) -> Pair<Int, String>

/** Everything around the calls. The tests use others. */
internal class Parts(val line: Line, val device: Device, val room: (CoroutineScope) -> MediaRoom, val send: Send)

/**
 * Audio and video calls, for two people or a group.
 *
 * The user must be signed in on the AmarWave connection, because the calls come in on the
 * user's own channel. Make it once, in `onCreate` of your `Application`, and use it on the
 * main thread.
 *
 * ```kotlin
 * val aw = AmarWave(AmarWaveConfig(
 *     appKey = "YOUR_APP_KEY", userAuthEndpoint = "https://example.com/user/auth"))
 * aw.connect().signin()
 * val calls = AmarWaveCalls(context, aw, authEndpoint = "https://example.com/call/auth")
 *
 * calls.onIncoming = { call -> showCall(call) }
 * val call = calls.start(listOf("karim"), video = true)
 * ```
 *
 * @param authEndpoint The full address on your server that allows a call. It gets
 *   `{to, video, call_id}` and answers with `authorizeCall()`.
 * @param notification The notification while there is a call. It keeps the sound on when the
 *   user opens another app. `null` turns it off: then Android may stop the call there.
 * @param ringing The words of a call that rings while the app is closed or the phone is
 *   locked. It needs Beams, see the guide. `null`: ring only while the app is open.
 * @property authHeaders Extra headers for [authEndpoint], as for the login of your user. You
 *   may change them.
 */
public class AmarWaveCalls internal constructor(
    private val parts: Parts,
    private val authEndpoint: String,
    public var authHeaders: Map<String, String>,
    internal val notification: CallNotification?,
    private val ringing: CallRinging?,
) {
    public constructor(
        context: Context,
        aw: AmarWave,
        authEndpoint: String,
        authHeaders: Map<String, String> = emptyMap(),
        notification: CallNotification? = CallNotification(),
        ringing: CallRinging? = CallRinging(),
    ) : this(parts(context.applicationContext, aw), authEndpoint, authHeaders, notification, ringing)

    internal val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    internal val device get() = parts.device
    internal val api get() = parts.line.api

    /** The call that rings or runs in this app. */
    public var current: AmarWaveCall? = null
        private set
    private var starting = false

    /** News of calls that [start] does not know yet, as an answer can be faster. */
    private val early = mutableListOf<CallNews>()

    /** An incoming call that the app has not heard of yet. */
    private var untold: AmarWaveCall? = null

    /** The phone rings for this call, not the app. */
    private var held = false

    /**
     * Somebody calls. Answer with [AmarWaveCall.accept] or [AmarWaveCall.reject]. It also
     * hears of a call that came before it was set.
     *
     * A call that the user answered on the lock screen has the state [CallState.CONNECTING]
     * already: show the call, not the question.
     */
    public var onIncoming: ((AmarWaveCall) -> Unit)? = null
        set(listener) {
            field = listener
            scope.launch(Dispatchers.Main) { tell() }
        }

    init {
        if (!Regex("^https?://.+").matches(authEndpoint)) {
            throw CallsException("authEndpoint must be a full address, as https://example.com/call/auth")
        }
        parts.line.listen(
            news = { news -> scope.launch { heard(CallNews.of(news)) } },
            signedIn = { scope.launch { current?.refresh() } },
        )
        device.setRinging(
            api, ringing,
            answered = { scope.launch { answered() } },
            // When it fails, AmarWave notices by itself that the user is gone.
            hangUp = { scope.launch { quietly { current?.hangUp() } } },
        )
        scope.launch { answered() } // the answer may have started this app
    }

    /**
     * The names that the phone shows when it rings by itself, by user ID. They are kept on
     * the phone. Call it again when they change.
     */
    public fun setNames(names: Map<String, String>): Unit = device.setNames(names)

    /**
     * Ask for the microphone, with [video] also for the camera, and for notifications and
     * Bluetooth headsets. Do it before the first call: behind the lock screen nobody can be
     * asked. Returns whether a call is possible.
     */
    public suspend fun askPermissions(video: Boolean = true): Boolean = run { device.allow(video, all = true) }

    /**
     * Android 14 and newer: may a call fill the lock screen? Without it, it rings as a
     * notification. [openLockScreenSettings] opens the page where the user can allow it.
     */
    public val canFillLockScreen: Boolean get() = device.canFillLockScreen()

    /** See [canFillLockScreen]. */
    public fun openLockScreenSettings(): Unit = device.openLockScreenSettings()

    /**
     * Call one user or a group. Asks for the microphone, and the camera in a video call,
     * before anybody rings. When everybody is busy, the call is [CallState.ENDED] at once.
     */
    public suspend fun start(to: List<String>, video: Boolean = false): AmarWaveCall = run {
        val me = parts.line.me ?: throw CallsException("Sign in first: aw.signin()")
        if (starting || current != null) throw CallsException("There is a call already")
        starting = true
        early.clear()
        try {
            val room = open(video)
            try {
                val order = order(to, video)
                val call = AmarWaveCall(this@AmarWaveCalls, order.call, me, CallState.CONNECTING)
                if (order.call.ended != null || order.pass == null) {
                    call.end(order.call.ended ?: "ended")
                } else {
                    current = call
                    for (news in early) if (news.id == call.id) call.apply(news)
                }
                if (call.state == CallState.ENDED) room.close() else call.join(order.pass!!, room)
                call
            } catch (e: Throwable) {
                room.close()
                throw e
            }
        } finally {
            starting = false
            early.clear()
        }
    }

    // ─── Inside ──────────────────────────────────────────────────────────────────

    /** On the main thread, and to the end: a screen that closes does not stop it halfway. */
    internal suspend fun <T> run(what: suspend () -> T): T = scope.async { what() }.await()

    /** A new room with the microphone, and with [video] the camera. Asks the user. */
    internal suspend fun open(video: Boolean): MediaRoom {
        if (!device.allow(video)) {
            throw CallsException("The ${if (video) "microphone or camera" else "microphone"} is not allowed for this app.")
        }
        val room = parts.room(scope)
        try {
            turnOn(room, null)
            if (video) turnOn(room, true)
            return room
        } catch (e: Throwable) {
            room.close()
            throw e
        }
    }

    /** The microphone, or with [front] a camera. */
    internal suspend fun turnOn(room: MediaRoom, front: Boolean?) {
        try {
            room.open(front)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) { // LiveKit throws an Error when there is no camera
            Log.w(TAG, "call", e)
            val what = if (front == null) "microphone" else "camera"
            if (e is SecurityException) throw CallsException("The $what is not allowed for this app.")
            throw CallsException("The $what does not work: ${e.message}")
        }
    }

    private fun heard(news: CallNews) {
        val me = parts.line.me ?: return
        current?.let { if (it.id == news.id) return it.apply(news) }
        if (starting) early += news
        // In another call AmarWave does not ring. An old call of this app may still be open here.
        if (news.ended != null || news.people[me] != PersonState.RINGING || current != null) return
        val call = AmarWaveCall(this, news, me, CallState.INCOMING)
        held = ringing != null
        current = call
        untold = call
        if (!held) return tell()
        device.whenShown { waited ->
            if (waited) answered() // the answer may have opened the app
            if (untold === call) {
                device.stopRinging(call.id) // it rings here now
                held = false
                tell()
            }
        }
    }

    private fun tell() {
        val call = untold ?: return
        val listener = onIncoming ?: return
        if (held) return
        untold = null
        listener(call)
    }

    /** The user answered on the lock screen or in the notification. */
    private fun answered() {
        val it = device.takeAnswered() ?: return
        val me = parts.line.me
        if (me != null && me != it.user) return device.callOver() // somebody else uses this phone now
        held = false
        if (current == null && !starting) {
            current = AmarWaveCall(this, it.call, it.user, CallState.CONNECTING)
            untold = current
        }
        val call = current
        if (call?.id != it.call.id) return
        scope.launch { call.answer() }
        tell() // after the state has changed: the user is not asked again
    }

    internal fun over(call: AmarWaveCall) {
        if (current !== call) return
        current = null
        if (untold === call) untold = null
        device.callOver()
    }

    /** Asks the customer's server, then AmarWave rings. */
    internal suspend fun order(to: List<String>, video: Boolean, callId: String? = null): Order {
        val body = JSONObject().put("to", JSONArray(to)).put("video", video).put("call_id", callId)
        val signed = send(authEndpoint, body, authHeaders)
        val auth = signed.text("auth")
        val call = signed.text("call")
        if (auth == null || call == null) throw CallsException("Your server did not answer with authorizeCall()")
        return post("", JSONObject().put("auth", auth).put("call", call))
    }

    internal suspend fun post(path: String, body: JSONObject): Order {
        val data = send("$api/api/v1/calls$path", body, emptyMap()).optJSONObject("data")
        val call = data?.optJSONObject("call") ?: throw CallsException("The server gave a strange answer")
        val pass = data.optJSONObject("pass")
        return Order(CallNews.of(call), pass?.let { CallPass(it.getString("url"), it.getString("token")) })
    }

    private suspend fun send(url: String, body: JSONObject, headers: Map<String, String>): JSONObject {
        val (status, text) = try {
            withTimeoutOrNull(TIMEOUT) { parts.send(url, body, headers) } ?: throw CallsException("The server does not answer")
        } catch (e: IOException) {
            throw CallsException("The server cannot be reached")
        }
        val answer = try { JSONObject(text) } catch (_: JSONException) { JSONObject() }
        if (status in 200..299) return answer
        throw CallsException(answer.text("message") ?: answer.text("error") ?: "The server answered $status", status)
    }

    private companion object {
        const val TIMEOUT = 20_000L

        fun parts(context: Context, aw: AmarWave): Parts {
            val line = object : Line {
                override val api get() = aw.apiUrl
                override val me get() = aw.user.id
                override fun listen(news: (JSONObject) -> Unit, signedIn: () -> Unit) {
                    aw.user.bind("aw-call") { data -> (data as? Map<*, *>)?.let { news(JSONObject(it)) } }
                    aw.user.bind("signed_in") { signedIn() }
                }
            }
            val http = OkHttpClient()
            return Parts(line, AndroidDevice(context), { LiveKitRoom(context, it) }, http::sendJson)
        }
    }
}

private suspend fun OkHttpClient.sendJson(url: String, body: JSONObject, headers: Map<String, String>): Pair<Int, String> {
    val request = Request.Builder().url(url).header("Accept", "application/json")
        .post(body.toString().toRequestBody("application/json".toMediaType()))
    headers.forEach { (name, value) -> request.header(name, value) }
    val call = newCall(request.build())
    return suspendCancellableCoroutine { go ->
        go.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = go.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                try {
                    val text = response.use { it.body?.string().orEmpty() }
                    go.resume(response.code to text)
                } catch (e: IOException) {
                    go.resumeWithException(e)
                }
            }
        })
    }
}

/** For what nobody waits for. */
internal suspend fun quietly(what: suspend () -> Unit) {
    try {
        what()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "call: $e")
    }
}
