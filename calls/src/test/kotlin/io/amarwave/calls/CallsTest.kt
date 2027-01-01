package io.amarwave.calls

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The rules of a call, with a small imitation of AmarWave, the media server and the phone.
 * Picture and sound are tested in the emulator and on a real phone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallsTest {
    @Before fun before() = Dispatchers.setMain(StandardTestDispatcher())
    @After fun after() = Dispatchers.resetMain()

    private fun accepted(video: Boolean = false): suspend (String) -> Reply? =
        { url -> if (url.endsWith("/accept")) pass(BOTH, video, version = 2) else null }

    private suspend fun refused(text: String, status: Int = 0, what: suspend () -> Unit) {
        val e = assertFailsWith<CallsException> { what() }
        assertContains(e.message!!, text)
        assertEquals(status, e.status)
    }

    private fun TestScope.seconds(n: Int) {
        advanceTimeBy(n * 1000L)
        runCurrent()
    }

    @Test fun `a call - asks the own server, rings, connects, hears the answer, hangs up`() = runTest {
        val x = World(this)
        val call = x.calls.start(listOf("sara"), video = true)
        assertEquals(listOf(AUTH, API), x.paths)
        assertEquals("""["sara"]""", x.posts[0].body.getJSONArray("to").toString())
        assertTrue(x.posts[0].body.getBoolean("video"))
        assertFalse(x.posts[0].body.has("call_id"))
        assertEquals("ORDER", x.posts[1].body.getString("call"))
        assertEquals("T", x.posts[0].headers["X-Token"])
        assertEquals(emptyMap(), x.posts[1].headers, "headers of the app do not go to AmarWave")
        assertSame(call, x.calls.current)
        runCurrent()
        assertEquals(CallState.CONNECTED, call.state)
        val room = x.media.room
        assertEquals("wss://media" to "PASS", room.at!!.url to room.at!!.token)
        assertEquals(listOf("microphone", "camera"), room.published)

        val before = call.changes.value
        x.news(BOTH, version = 3)
        x.news(version = 2) // came too late
        assertEquals(PersonState.JOINED to before + 1, call.people["sara"] to call.changes.value)
        refused("call already") { x.calls.start(listOf("nila")) }

        call.hangUp()
        assertEquals("hung up", call.ended.await())
        assertEquals("$API/c1/leave", x.paths.last())
        assertEquals("ali" to "KEY", x.posts.last().body.run { getString("user_id") to getString("key") })
        assertTrue(room.closed)
        assertNull(x.calls.current)
        x.news(version = 4, ended = "hung up")
        assertNull(x.calls.current)
        assertEquals(listOf(1, 1, 1), x.device.run { listOf(started, stopped, over) })
    }

    @Test fun `nobody rings when the microphone or camera does not work`() = runTest {
        for ((prepare, text) in listOf<Pair<World.() -> Unit, String>>(
            Pair({ device.allowed = false }, "microphone or camera is not allowed"),
            Pair({ media.fail = SecurityException("x") }, "microphone is not allowed"),
            Pair({ media.fail = IllegalStateException("in use") }, "microphone does not work: in use"),
            Pair({ media.noCamera = true }, "camera does not work"),
        )) {
            val x = World(this).apply(prepare)
            refused(text) { x.calls.start(listOf("sara"), video = true) }
            assertTrue(x.posts.isEmpty() && x.calls.current == null && x.media.rooms.all { it.closed })
        }
    }

    @Test fun `refused by the own server or by AmarWave - the microphone is off again`() = runTest {
        val own = World(this) { if (it == AUTH) 403 to JSONObject(mapOf("message" to "sara blocked you")) else null }
        refused("sara blocked you", 403) { own.calls.start(listOf("sara")) }
        assertTrue(own.media.room.closed)
        val strange = World(this) { 200 to "hello" }
        refused("authorizeCall") { strange.calls.start(listOf("sara")) }
        val aw = World(this) { if (it == AUTH) null else 409 to JSONObject(mapOf("message" to "you are in another call")) }
        refused("another call", 409) { aw.calls.start(listOf("sara")) }
        assertTrue(aw.media.room.closed && aw.calls.current == null)
        refused("cannot be reached") { World(this) { throw IOException("no network") }.calls.start(listOf("sara")) }
        refused("does not answer") { World(this) { delay(60_000); null }.calls.start(listOf("sara")) }
    }

    @Test fun `everybody busy - ended at once`() = runTest {
        val x = World(this) {
            if (it == AUTH) null else 200 to JSONObject().put("data", JSONObject().put("call", view(ended = "busy")).put("pass", JSONObject.NULL))
        }
        val call = x.calls.start(listOf("sara"))
        assertEquals(listOf(CallState.ENDED, "busy", "busy"), listOf(call.state, call.endReason, call.ended.await()))
        assertTrue(x.media.room.closed)
    }

    @Test fun `an answer that is faster than the start is not lost`() = runTest {
        for (ended in listOf(null, "rejected")) {
            val x = World(this)
            x.reply = { url ->
                if (url != AUTH) x.news(BOTH, version = 2, ended = ended)
                null
            }
            val call = x.calls.start(listOf("sara"))
            runCurrent()
            assertEquals(PersonState.JOINED to ended, call.people["sara"] to call.endReason)
            assertEquals(ended == null, x.media.room.at != null)
            assertEquals(ended != null, x.media.room.closed)
        }
    }

    @Test fun `an incoming call - accept, and removed by the caller`() = runTest {
        val x = World(this, reply = accepted())
        lateinit var call: AmarWaveCall
        x.calls.onIncoming = { call = it }
        x.ring()
        assertEquals(listOf("sara", CallState.INCOMING, false), listOf(call.from, call.state, call.video))
        assertEquals(listOf("c1"), x.device.quiet)
        val accepting = launch(UnconfinedTestDispatcher(testScheduler)) { call.accept() }
        refused("not ringing") { call.accept() } // a second press
        accepting.join()
        runCurrent()
        assertEquals(CallState.CONNECTED, call.state)
        x.news(mapOf("ali" to "removed", "sara" to "in"), version = 3)
        assertEquals("removed", call.endReason)
        assertTrue(x.media.room.closed)
    }

    @Test fun `a listener that comes later hears of the call`() = runTest {
        val x = World(this)
        x.ring()
        var call: AmarWaveCall? = null
        x.calls.onIncoming = { call = it }
        runCurrent()
        assertEquals(CallState.INCOMING, call?.state)
    }

    @Test fun `an incoming call that nobody answers here`() = runTest {
        for ((people, ended, reason) in listOf(
            Triple(mapOf("ali" to "missed", "sara" to "left"), "cancelled", "missed"),
            Triple(mapOf("ali" to "missed", "sara" to "in", "nila" to "in"), null, "missed"),
            Triple(BOTH, null, "answered on another device"),
        )) {
            val x = World(this)
            x.ring()
            val call = x.calls.current!!
            x.news(people, by = "sara", version = 2, ended = ended)
            assertEquals(reason to null, call.endReason to x.calls.current)
        }
        val x = World(this)
        x.ring()
        x.calls.current!!.reject()
        assertEquals(listOf("$API/c1/reject"), x.paths)
        x.news(RINGING, by = "sara", ended = "ended") // old news rings nobody
        assertNull(x.calls.current)
    }

    @Test fun `the microphone is refused on accept - it still rings`() = runTest {
        val x = World(this)
        x.device.allowed = false
        x.ring()
        val call = x.calls.current!!
        refused("not allowed") { call.accept() }
        assertEquals(CallState.INCOMING, call.state)
    }

    @Test fun `nobody answers and no news comes - missed after 55 seconds`() = runTest {
        val x = World(this)
        x.ring()
        val call = x.calls.current!!
        seconds(54)
        assertEquals(CallState.INCOMING, call.state)
        seconds(2)
        assertEquals("missed", call.endReason)
    }

    @Test fun `bad network - comes back, or gives up after 30 seconds`() = runTest {
        val x = World(this)
        val call = x.calls.start(listOf("sara"))
        runCurrent()
        val news = x.media.room.news
        news.lost()
        assertEquals(CallState.RECONNECTING, call.state)
        seconds(29)
        news.back()
        seconds(60)
        assertEquals(CallState.CONNECTED, call.state)
        news.lost()
        seconds(31)
        assertEquals("connection lost", call.endReason)
        assertTrue(x.paths.last().endsWith("/leave"))
    }

    @Test fun `the media server closes - waits a moment for the real reason`() = runTest {
        for (told in listOf(true, false)) {
            val x = World(this)
            val call = x.calls.start(listOf("sara"))
            runCurrent()
            x.media.room.news.closed()
            if (told) x.news(version = 2, ended = "ended")
            seconds(4)
            assertEquals(if (told) "ended" else "connection lost", call.endReason)
        }
        val x = World(this)
        x.media.broken = true
        val call = x.calls.start(listOf("sara"))
        runCurrent()
        assertEquals("could not connect", call.endReason)
    }

    @Test fun `after a reconnect to AmarWave it asks what happened`() = runTest {
        var over = false
        val x = World(this) {
            if (!it.endsWith("/state")) null
            else if (over) 410 to JSONObject(mapOf("message" to "this call is over")) else pass(BOTH, version = 5)
        }
        val call = x.calls.start(listOf("sara"))
        x.signedIn()
        runCurrent()
        assertEquals(PersonState.JOINED, call.people["sara"])
        over = true
        x.signedIn()
        runCurrent()
        assertEquals("ended", call.endReason)
    }

    @Test fun `says what is missing`() = runTest {
        val x = World(this)
        x.me = null
        refused("signin") { x.calls.start(listOf("sara")) }
        refused("full address") { AmarWaveCalls(x.parts, "/call/auth", emptyMap(), null, null) }
    }

    @Test fun `mute, others, add and end for all`() = runTest {
        val x = World(this) {
            when {
                it.endsWith("/end") -> 200 to JSONObject().put("data", JSONObject().put("call", view(version = 9, ended = "ended")))
                it.endsWith("/remove") -> pass(mapOf("ali" to "in", "sara" to "removed", "nila" to "in"), version = 8)
                else -> null
            }
        }
        val call = x.calls.start(listOf("sara"))
        runCurrent()
        val room = x.media.room
        room.muted["sara"] = false
        call.mute()
        assertEquals(true to false, call.muted to call.isMuted("sara"))
        call.unmute()
        assertEquals(listOf(false, true), room.microphones)
        call.add(listOf("nila"))
        assertEquals("c1" to """["nila"]""", x.posts[x.posts.size - 2].body.run { getString("call_id") to get("to").toString() })
        call.muteUser("sara")
        assertEquals("sara", x.posts.last().body.getString("who"))
        call.removeUser("sara")
        assertEquals(PersonState.REMOVED, call.people["sara"])
        call.endForAll()
        assertEquals("ended", call.endReason)
        refused("not in this call") { call.mute() }
    }

    // ─── The phone ───────────────────────────────────────────────────────────────

    @Test fun `no notification and no ringing when they are turned off`() = runTest {
        val x = World(this, notification = null, ringing = null)
        x.device.waiting = mutableListOf()
        x.calls.start(listOf("sara"))
        runCurrent()
        assertEquals(null to null, x.device.notification to x.device.texts)
        x.calls.current!!.end("ended")
        x.ring()
        assertTrue(x.device.waiting!!.isEmpty(), "the app rings by itself")
    }

    @Test fun `the button of the notification hangs up`() = runTest {
        val x = World(this)
        val call = x.calls.start(listOf("sara"))
        runCurrent()
        x.device.hangUp()
        runCurrent()
        assertEquals("hung up", call.endReason)
        assertTrue(x.paths.last().endsWith("/leave"))
    }

    @Test fun `in the background the camera waits, and only if it was on`() = runTest {
        val x = World(this)
        val call = x.calls.start(listOf("sara"), video = true)
        runCurrent()
        val cameras = x.media.room.cameras // on since the start
        x.device.seen(true)
        runCurrent()
        assertEquals(listOf(true), cameras) // not at once
        seconds(2)
        assertEquals(listOf(true, false), cameras)
        x.device.seen(false)
        runCurrent()
        assertEquals(listOf(true, false, true), cameras)
        assertTrue(call.cameraIsOn)
        // Back before it was off: start it again, as the phone has taken it.
        x.device.seen(true)
        x.device.seen(false)
        seconds(5)
        assertEquals(listOf(true, false, true, false, true), cameras)
        call.cameraOff()
        x.device.seen(true)
        seconds(5)
        x.device.seen(false)
        runCurrent()
        assertEquals(6, cameras.size)
        call.cameraOn()
        x.device.seen(true)
        call.hangUp()
        seconds(5)
        assertEquals(7, cameras.size, "the call is over: nothing more to turn off")
        assertEquals(listOf(false, true, false, true, false, true, false), x.media.room.watched, "no pictures of the others meanwhile")
    }

    @Test fun `the user leaves the app while a video call connects`() = runTest {
        val x = World(this)
        val call = x.calls.start(listOf("sara"), video = true)
        x.device.seen(true)
        runCurrent()
        seconds(2)
        assertEquals(CallState.CONNECTED to listOf(true, false), call.state to x.media.room.cameras)
        x.device.seen(false)
        runCurrent()
        assertEquals(listOf(true, false, true), x.media.room.cameras)
    }

    @Test fun `front and back camera, and the loudspeaker`() = runTest {
        val x = World(this)
        val call = x.calls.start(listOf("sara"), video = true)
        runCurrent()
        val room = x.media.room
        assertEquals(listOf(true to false), room.speakers)
        assertTrue(call.speaker && call.frontCamera)
        call.switchCamera()
        assertEquals(false to listOf(false), call.frontCamera to room.fronts)
        call.setSpeaker(false)
        assertEquals(false to (false to false), call.speaker to room.speakers.last())
        call.setSpeaker(true)
        assertEquals(true to (true to true), call.speaker to room.speakers.last())
        x.device.earpiece = false // a tablet
        call.setSpeaker(false)
        assertTrue(call.speaker)
        call.cameraOff()
        refused("camera is off") { call.switchCamera() }
    }

    @Test fun `an audio call that becomes a video call changes to the loudspeaker`() = runTest {
        for (headset in listOf(false, true)) {
            val x = World(this)
            x.device.headset = headset
            val call = x.calls.start(listOf("sara"))
            runCurrent()
            assertFalse(call.speaker)
            refused("changeToVideo") { call.cameraOn() }
            x.news(video = true, version = 2)
            assertEquals(true to !headset, call.video to call.speaker)
            assertEquals(true to false, x.media.room.speakers.last(), "a headset goes before it")
            call.cameraOn()
            assertEquals("camera", x.media.room.published.last())
        }
    }

    // ─── Ringing by the phone ────────────────────────────────────────────────────

    @Test fun `the phone rings, and the app gets the answered call`() = runTest {
        val x = World(this, reply = accepted())
        x.device.waiting = mutableListOf()
        val seen = mutableListOf<CallState>()
        x.calls.onIncoming = { seen += it.state }
        x.ring()
        assertEquals(1 to emptyList(), x.device.waiting!!.size to seen.toList(), "no second ringing in the app")
        x.device.waits = answeredCall()
        x.device.answer()
        runCurrent()
        val call = x.calls.current!!
        assertEquals(listOf(CallState.CONNECTING) to CallState.CONNECTED, seen.toList() to call.state)
        assertEquals("KEY", x.posts.single().body.getString("key"))
        x.device.hangUp()
        runCurrent()
        assertEquals(1, x.device.over)
    }

    @Test fun `the app rings when the user opens it`() = runTest {
        val x = World(this)
        x.device.waiting = mutableListOf()
        val seen = mutableListOf<CallState>()
        x.calls.onIncoming = { seen += it.state }
        x.ring()
        assertTrue(seen.isEmpty())
        x.device.waiting!!.single()(true)
        assertEquals(listOf(CallState.INCOMING) to listOf("c1"), seen.toList() to x.device.quiet.toList())
    }

    @Test fun `the phone stops ringing when the app hears that it is over`() = runTest {
        val x = World(this)
        x.device.waiting = mutableListOf()
        val seen = mutableListOf<AmarWaveCall>()
        x.calls.onIncoming = { seen += it }
        x.ring()
        x.news(BOTH, by = "sara", version = 2)
        x.device.waiting!!.single()(true)
        assertEquals(listOf(1, 0, null), listOf(x.device.over, seen.size, x.calls.current))
    }

    @Test fun `the answer started the app - also before the user is signed in`() = runTest {
        val x = World(this, answered = answeredCall(video = true), reply = accepted(video = true))
        x.me = null
        runCurrent()
        val call = x.calls.current!!
        assertEquals(listOf(CallState.CONNECTED, "sara", "ali"), listOf(call.state, call.from, call.me))
        assertEquals("PUSHKEY", x.posts.single().body.getString("key"))
        assertEquals(listOf("microphone", "camera"), x.media.room.published)
        var told: AmarWaveCall? = null
        x.calls.onIncoming = { told = it }
        runCurrent()
        assertSame(call, told)
    }

    @Test fun `the answer comes too late, or another device was faster`() = runTest {
        for ((status, reason) in listOf(410 to "missed", 409 to "answered on another device", 500 to "could not connect")) {
            val x = World(this, answered = answeredCall(), reply = { status to "{}" })
            var call: AmarWaveCall? = null
            x.calls.onIncoming = { call = it }
            runCurrent()
            assertEquals(reason, call!!.endReason)
            assertTrue(x.device.over == 1 && x.calls.current == null && x.media.room.closed)
        }
    }

    @Test fun `another user signed in, or another call runs`() = runTest {
        val x = World(this, answered = answeredCall())
        x.me = "nila"
        runCurrent()
        assertEquals(1 to 0, x.device.over to x.posts.size)
        val y = World(this) { if (it == API) pass(id = "c9") else null }
        val call = y.calls.start(listOf("sara"))
        runCurrent()
        y.device.waits = answeredCall()
        y.device.answer()
        runCurrent()
        assertEquals("c9" to CallState.CONNECTED, call.id to call.state)
    }

    @Test fun `a screen that closes does not stop a call halfway`() = runTest {
        val x = World(this) { if (it == AUTH) { delay(1000); null } else null }
        val screen = launch { x.calls.start(listOf("sara")) }
        seconds(0)
        screen.cancel()
        seconds(2)
        assertEquals(CallState.CONNECTED, x.calls.current?.state)
    }
}
