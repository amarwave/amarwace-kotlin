package io.amarwave.calls

import io.livekit.android.renderer.TextureViewRenderer
import io.livekit.android.room.track.VideoTrack
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.json.JSONObject

/* A small imitation of AmarWave, the media server and the phone. */

internal const val AUTH = "https://shop.test/call/auth"
internal const val API = "https://amarwave.com/api/v1/calls"
internal typealias Reply = Pair<Int, Any>

internal class FakeRoom(private val media: FakeMedia) : MediaRoom {
    val opened = mutableListOf<String>()
    val published = mutableListOf<String>()
    val muted = mutableMapOf<String, Boolean>()
    val cameras = mutableListOf<Boolean>()
    val microphones = mutableListOf<Boolean>()
    val fronts = mutableListOf<Boolean>()
    val watched = mutableListOf<Boolean>()
    val speakers = mutableListOf<Pair<Boolean, Boolean>>()
    var at: CallPass? = null
    var closed = false
    lateinit var news: MediaNews

    override suspend fun open(front: Boolean?) {
        media.fail?.let { throw it }
        if (front != null && media.noCamera) throw NotImplementedError("no camera")
        opened += if (front == null) "microphone" else "camera"
    }

    override suspend fun connect(pass: CallPass, news: MediaNews) {
        this.news = news
        at = pass
        check(!media.broken) { "no way" }
    }

    override suspend fun publish() {
        for (track in opened - published.toSet()) {
            published += track
            if (track == "camera") cameras += true else muted["ali"] = false
        }
    }

    override suspend fun microphone(on: Boolean) {
        microphones += on
        muted["ali"] = !on
    }

    override suspend fun camera(on: Boolean) { cameras += on }
    override fun switchCamera(front: Boolean) { fronts += front }
    override fun speaker(on: Boolean, force: Boolean) { speakers += on to force }
    override val mayUseCamera get() = true
    override fun isMuted(user: String) = muted[user] ?: true
    override fun hasCamera(user: String) = user == "ali" && cameras.isNotEmpty()
    override fun showsCamera(user: String) = hasCamera(user) && cameras.last()
    override fun picture(user: String): VideoTrack? = null
    override fun prepare(view: TextureViewRenderer) {}
    override fun size(user: String, box: Any, width: Int, height: Int) {}
    override fun watch(on: Boolean) { watched += on }
    override fun close() { closed = true }
}

internal class FakeMedia {
    var fail: Throwable? = null
    var noCamera = false
    var broken = false
    val rooms = mutableListOf<FakeRoom>()
    val room get() = rooms.single()
}

internal class FakeDevice : Device {
    var waits: Answered? = null
    var allowed = true
    val asked = mutableListOf<Pair<Boolean, Boolean>>()
    val quiet = mutableListOf<String>()
    var over = 0
    var started = 0
    var stopped = 0
    var headset = false
    var earpiece = true
    var notification: CallNotification? = null
    var texts: CallRinging? = null

    /** What [whenShown] waits for. Null: the app rings at once. */
    var waiting: MutableList<(Boolean) -> Unit>? = null
    var seen: (Boolean) -> Unit = {}
    lateinit var answer: () -> Unit
    lateinit var hangUp: () -> Unit

    override fun setRinging(api: String, texts: CallRinging?, answered: () -> Unit, hangUp: () -> Unit) {
        this.texts = texts
        answer = answered
        this.hangUp = hangUp
    }

    override fun setNames(names: Map<String, String>) {}
    override fun takeAnswered() = waits.also { waits = null }
    override fun stopRinging(id: String) { quiet += id }
    override fun whenShown(ring: (waited: Boolean) -> Unit) { waiting?.add(ring) ?: ring(false) }
    override fun callOver() { over++ }
    override fun start(api: String, call: CallNews, user: String, notification: CallNotification?, seen: (Boolean) -> Unit): () -> Unit {
        this.notification = notification
        this.seen = seen
        started++
        return { stopped++ }
    }

    override suspend fun allow(video: Boolean, all: Boolean): Boolean {
        asked += video to all
        return allowed
    }

    override fun hasHeadset() = headset
    override fun hasEarpiece() = earpiece
    override fun canFillLockScreen() = true
    override fun openLockScreenSettings() {}
}

internal class Sent(val url: String, val body: JSONObject, val headers: Map<String, String>)

@OptIn(ExperimentalCoroutinesApi::class)
internal class World(
    private val test: TestScope,
    answered: Answered? = null,
    notification: CallNotification? = CallNotification(),
    ringing: CallRinging? = CallRinging(),
    /** An answer in place of the usual one, or null. */
    var reply: suspend (url: String) -> Reply? = { null },
) {
    val media = FakeMedia()
    val device = FakeDevice().apply { waits = answered }
    val posts = mutableListOf<Sent>()
    var me: String? = "ali"
    private lateinit var hear: (JSONObject) -> Unit
    lateinit var signedIn: () -> Unit

    private val line = object : Line {
        override val api = "https://amarwave.com"
        override val me get() = this@World.me
        override fun listen(news: (JSONObject) -> Unit, signedIn: () -> Unit) {
            hear = news
            this@World.signedIn = signedIn
        }
    }

    val parts = Parts(line, device, { FakeRoom(media).also(media.rooms::add) }) { url, body, headers ->
        posts += Sent(url, body, headers)
        val (status, answer) = reply(url)
            ?: if (url == AUTH) 200 to JSONObject(mapOf("auth" to "k:sig", "call" to "ORDER"))
            else pass(video = (media.rooms.lastOrNull()?.opened?.size ?: 0) > 1)
        status to answer.toString()
    }
    val calls = AmarWaveCalls(
        parts, AUTH, mapOf("X-Token" to "T"), notification, ringing,
    )

    fun news(
        people: Map<String, String> = CALLING, by: String = "ali", video: Boolean = false,
        version: Int = 1, ended: String? = null, id: String = "c1",
    ) {
        hear(view(people, by, video, version, ended, id))
        test.runCurrent()
    }

    fun ring(video: Boolean = false) = news(RINGING, by = "sara", video = video)
    val paths get() = posts.map { it.url }
}

internal val CALLING = mapOf("ali" to "in", "sara" to "ringing")
internal val RINGING = mapOf("ali" to "ringing", "sara" to "in")
internal val BOTH = mapOf("ali" to "in", "sara" to "in")

internal fun view(
    people: Map<String, String> = CALLING, by: String = "ali", video: Boolean = false,
    version: Int = 1, ended: String? = null, id: String = "c1",
): JSONObject = JSONObject().put("id", id).put("video", video).put("by", by).put("people", JSONObject(people))
    .put("version", version).put("key", "KEY").put("ended", ended ?: JSONObject.NULL)

internal fun pass(people: Map<String, String> = CALLING, video: Boolean = false, version: Int = 1, id: String = "c1"): Reply =
    200 to JSONObject().put(
        "data",
        JSONObject().put("call", view(people, video = video, version = version, id = id))
            .put("pass", JSONObject().put("url", "wss://media").put("token", "PASS")),
    )

internal fun answeredCall(video: Boolean = false) = Answered(
    "ali", CallNews("c1", video, "sara", mapOf("sara" to PersonState.JOINED, "ali" to PersonState.RINGING), 1, null, "PUSHKEY"),
)
