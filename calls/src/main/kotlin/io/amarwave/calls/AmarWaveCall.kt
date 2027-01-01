package io.amarwave.calls

import io.livekit.android.renderer.TextureViewRenderer
import io.livekit.android.room.track.VideoTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * One call. You get it from [AmarWaveCalls.start] or [AmarWaveCalls.onIncoming].
 *
 * Collect [changes] and draw your call screen again with each one:
 *
 * ```kotlin
 * lifecycleScope.launch {
 *     call.changes.collect {
 *         title.text = call.state.name
 *         if (call.state == CallState.ENDED) finish()
 *     }
 * }
 * ```
 */
public class AmarWaveCall internal constructor(
    private val calls: AmarWaveCalls,
    news: CallNews,
    /** The own user ID. */
    public val me: String,
    state: CallState,
) {
    public val id: String = news.id

    /** The user who started the call. */
    public val from: String = news.by

    /** Is this a video call? A call with sound only can change to video. */
    public var video: Boolean = news.video
        private set
    public var state: CallState = state
        private set

    /** Everybody who was called, with where they are. */
    public var people: Map<String, PersonState> = news.people
        private set

    /**
     * Why the call ended: `hung up`, `rejected`, `busy`, `no answer`, `cancelled`, `missed`,
     * `ended`, `removed`, `connection lost`, ...
     */
    public var endReason: String? = null
        private set
    private val over = CompletableDeferred<String>()

    /** Wait for the end: `call.ended.await()` gives [endReason]. */
    public val ended: Deferred<String> get() = over

    /** The users who speak now. */
    public var speaking: List<String> = emptyList()
        private set

    /** Is the own picture from the front camera? Then [CallVideo] mirrors it. */
    public var frontCamera: Boolean = true
        private set

    /** Does the sound come from the loudspeaker? Without it, from the small speaker at the ear or a headset. */
    public var speaker: Boolean = false
        private set
    private val count = MutableStateFlow(0)

    /** Goes up with everything that changes in this call. */
    public val changes: StateFlow<Int> = count.asStateFlow()

    private var version = news.version
    private var key = news.key
    private var room: MediaRoom? = null
    private var background = false
    private var cameraWaits = false
    private var rest: Job? = null
    private var stopPhone: (() -> Unit)? = null
    private var timer: Job? = null
    private var accepting = false

    init {
        if (state == CallState.INCOMING) again(RING) { end("missed") }
    }

    // ─── Answer and leave ────────────────────────────────────────────────────────

    /** Answer. Asks for the microphone, and the camera in a video call, first. */
    public suspend fun accept(): Unit = calls.run {
        if (state != CallState.INCOMING || accepting) throw CallsException("This call is not ringing")
        accepting = true
        try {
            val room = calls.open(video)
            try {
                stillThere() // it may have ended while the phone asked for the camera
                val order = ask("accept")
                set(CallState.CONNECTING)
                apply(order.call)
                stillThere()
                join(order.pass!!, room)
            } catch (e: Throwable) {
                room.close()
                throw e
            }
        } finally {
            accepting = false
        }
    }

    private fun stillThere() {
        if (state == CallState.ENDED) throw CallsException("This call is over")
    }

    /** The user has answered already, on the lock screen or in the notification. */
    internal fun answer() {
        if (accepting || (state != CallState.INCOMING && room != null)) return
        accepting = true
        set(CallState.CONNECTING)
        calls.scope.launch { connectAnswered() }
    }

    private suspend fun connectAnswered() {
        var room: MediaRoom? = null
        try {
            room = calls.open(video)
            stillThere()
            val order = ask("accept")
            apply(order.call)
            stillThere()
            join(order.pass!!, room)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            room?.close()
            android.util.Log.w(TAG, "call: $e")
            val status = (e as? CallsException)?.status ?: 0
            end(
                when (status) {
                    409 -> "answered on another device"
                    410 -> "missed"
                    else -> "could not connect"
                },
            )
            if (status == 0) quietly { ask("reject") } // it is missed when that fails
        } finally {
            accepting = false
        }
    }

    /** Do not answer. */
    public suspend fun reject(): Unit = calls.run {
        if (state == CallState.INCOMING) {
            end("rejected")
            leave("reject")
        }
    }

    /** Leave the call. It goes on when two others are still in it. */
    public suspend fun hangUp(): Unit = calls.run {
        if (state == CallState.INCOMING) {
            reject()
        } else if (state != CallState.ENDED) {
            end("hung up")
            leave("leave")
        }
    }

    private suspend fun leave(how: String) {
        try {
            ask(how)
        } catch (e: CallsException) {
            if (e.status != 410) throw e // or else it is over already
        }
    }

    // ─── Microphone and camera ───────────────────────────────────────────────────

    public suspend fun mute(): Unit = calls.run { setMicrophone(false) }
    public suspend fun unmute(): Unit = calls.run { setMicrophone(true) }
    public val muted: Boolean get() = isMuted(me)

    public suspend fun cameraOff(): Unit = calls.run { setCamera(false) }

    /** Only in a video call. See [changeToVideo]. */
    public suspend fun cameraOn(): Unit = calls.run {
        if (!video) throw CallsException("This is an audio call. Use changeToVideo().")
        if (!calls.device.allow(video = true)) throw CallsException("The camera is not allowed for this app.")
        setCamera(true)
    }

    public val cameraIsOn: Boolean get() = room?.showsCamera(me) ?: false

    /**
     * Make this a video call for everybody and turn on the own camera. The others turn on
     * theirs with [cameraOn].
     */
    public suspend fun changeToVideo(): Unit = calls.run {
        need()
        if (!video) apply(ask("video").call)
        cameraOn()
    }

    private suspend fun setMicrophone(on: Boolean) {
        need().microphone(on)
        changed()
    }

    private suspend fun setCamera(on: Boolean) {
        val room = need()
        if (!on || room.hasCamera(me)) {
            room.camera(on)
        } else {
            var tries = 0
            while (!room.mayUseCamera && tries++ < 50) delay(100)
            calls.turnOn(room, frontCamera)
            room.publish()
        }
        changed()
    }

    // ─── Others ──────────────────────────────────────────────────────────────────

    /** Ring more users. Your server is asked first, as for a new call. */
    public suspend fun add(to: List<String>): Unit = calls.run {
        need()
        apply(calls.order(to, video, id).call)
    }

    /** Mute somebody, who can unmute again. Only for the user who started the call. */
    public suspend fun muteUser(userId: String): Unit = calls.run { ask("mute", userId) }

    /** Take somebody out of the call, or stop ringing. Only for the user who started the call. */
    public suspend fun removeUser(userId: String): Unit = calls.run { apply(ask("remove", userId).call) }

    /** End the call for everybody. Only for the user who started it. */
    public suspend fun endForAll(): Unit = calls.run { apply(ask("end").call) }

    // ─── Picture and sound ───────────────────────────────────────────────────────

    /** Is this user connected without sound? */
    public fun isMuted(userId: String): Boolean = room?.isMuted(userId) ?: true

    public fun setSpeaker(on: Boolean) {
        need().speaker(on, force = on)
        speaker = on || !calls.device.hasEarpiece()
        changed()
    }

    /** Change between the front and the back camera. */
    public fun switchCamera() {
        if (!cameraIsOn) throw CallsException("The camera is off")
        need().switchCamera(!frontCamera)
        frontCamera = !frontCamera
        changed()
    }

    // ─── Inside ──────────────────────────────────────────────────────────────────

    private fun need() = room ?: throw CallsException("You are not in this call")

    private fun changed() {
        count.value++
    }

    private suspend fun ask(action: String, who: String? = null): Order =
        calls.post("/$id/$action", JSONObject().put("user_id", me).put("key", key).put("who", who))

    /** Takes over news of AmarWave. Older news than known is ignored. */
    internal fun apply(news: CallNews) {
        if (state == CallState.ENDED || (news.version <= version && news.ended == null)) return
        version = news.version
        if (news.key.isNotEmpty()) key = news.key
        people = news.people
        val wasVideo = video
        video = news.video
        val mine = people[me]
        if (news.ended != null) {
            return end(if (state == CallState.INCOMING && mine == PersonState.MISSED) "missed" else news.ended)
        }
        if (state == CallState.INCOMING) {
            if (mine == PersonState.MISSED) return end("missed")
            if (mine != PersonState.RINGING && !accepting) return end("answered on another device")
        } else if (mine != PersonState.JOINED && !accepting) {
            return end(if (mine == PersonState.REMOVED) "removed" else "connection lost")
        }
        // Who looks at the phone does not hold it to the ear.
        if (video && !wasVideo && room != null) sound(true)
        changed()
    }

    /** The loudspeaker for a video call, the small speaker for an audio call. A headset goes before both. */
    private fun sound(loud: Boolean) {
        room?.speaker(loud)
        speaker = loud && !calls.device.hasHeadset()
    }

    /** The connection to AmarWave is back: ask what happened in between. */
    internal suspend fun refresh() {
        if (state == CallState.ENDED || accepting) return
        try {
            apply(ask("state").call)
        } catch (e: CallsException) {
            if (e.status == 410) end(if (state == CallState.INCOMING) "missed" else "ended")
        }
    }

    private fun set(new: CallState) {
        if (state == new || state == CallState.ENDED) return
        state = new
        changed()
    }

    private fun again(after: Long, what: () -> Unit) {
        timer?.cancel()
        timer = calls.scope.launch {
            delay(after)
            what()
        }
    }

    /** Connects [room], which has the microphone and the camera already. Does not wait for it. */
    internal fun join(pass: CallPass, room: MediaRoom) {
        timer?.cancel()
        this.room = room
        val about = CallNews(id, video, from, people, version, null, key)
        stopPhone = calls.device.start(calls.api, about, me, calls.notification, ::seen)
        sound(video)
        calls.scope.launch {
            try {
                room.connect(pass, News(room))
                room.publish()
                if (this@AmarWaveCall.room !== room) return@launch
                timer?.cancel()
                set(CallState.CONNECTED)
                restCamera() // the user left the app while it connected
            } catch (e: Exception) {
                if (this@AmarWaveCall.room !== room) return@launch
                android.util.Log.w(TAG, "call: $e")
                giveUp("could not connect")
            }
        }
    }

    private inner class News(private val from: MediaRoom) : MediaNews {
        private val ours get() = room === from && state != CallState.ENDED

        override fun media() = changed()

        override fun speaking(users: List<String>) {
            speaking = users
            changed()
        }

        override fun lost() {
            if (!ours || state != CallState.CONNECTED) return
            set(CallState.RECONNECTING)
            again(GIVE_UP) { giveUp("connection lost") }
        }

        override fun back() {
            if (!ours || state != CallState.RECONNECTING) return
            timer?.cancel()
            set(CallState.CONNECTED)
        }

        override fun closed() {
            // Before it was connected, connect() throws.
            if (!ours || state == CallState.CONNECTING) return
            // Mostly the call ended or this user was removed, and AmarWave says so in a moment.
            again(WHY) { giveUp("connection lost") }
        }
    }

    private fun giveUp(reason: String) {
        if (state == CallState.ENDED) return
        end(reason)
        calls.scope.launch { quietly { ask("leave") } } // when it fails, AmarWave notices it by itself
    }

    /** The picture of a user for [CallVideo], or null. Nobody sees it in the background. */
    internal fun picture(userId: String): VideoTrack? = if (background) null else room?.picture(userId)

    internal fun prepare(view: TextureViewRenderer) {
        room?.prepare(view)
    }

    internal fun size(userId: String, box: Any, width: Int, height: Int) {
        room?.size(userId, box, width, height)
    }

    /** Android allows no camera in the background, and others should not see a frozen picture. */
    private fun seen(inBackground: Boolean) {
        if (inBackground == background) return
        background = inBackground
        room?.watch(!inBackground)
        changed()
        restCamera()
    }

    private fun restCamera() {
        if (state == CallState.CONNECTING) return // it comes again when connected
        if (if (background) !cameraIsOn else !cameraWaits) return
        val early = rest != null // the phone has taken the camera, but it was not turned off here
        rest?.cancel()
        rest = null
        cameraWaits = background
        if (background) {
            rest = calls.scope.launch {
                delay(CAMERA_REST)
                rest = null
                cameraTo(false)
            }
        } else {
            calls.scope.launch {
                if (early) cameraTo(false)
                cameraTo(true)
            }
        }
    }

    private suspend fun cameraTo(on: Boolean) {
        quietly { room?.camera(on) }
        changed()
    }

    internal fun end(reason: String) {
        if (state == CallState.ENDED) return
        timer?.cancel()
        rest?.cancel()
        val left = room
        room = null
        stopPhone?.invoke()
        stopPhone = null
        speaking = emptyList()
        endReason = reason
        calls.over(this)
        set(CallState.ENDED)
        over.complete(reason)
        left?.close() // after the screens have heard of it
    }

    private companion object {
        /** Without network for so long, the call is over. */
        const val GIVE_UP = 30_000L

        /** AmarWave ends a ring after 45 seconds. This is for when that news never arrives. */
        const val RING = 55_000L

        /**
         * When the phone is locked, Android takes the camera away. It is turned off a moment
         * later, not at the same time.
         */
        const val CAMERA_REST = 1_000L

        /** After the media server closed the connection, so long for the news why. */
        const val WHY = 3_000L
    }
}
