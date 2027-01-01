package io.amarwave.test.calltest

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Log
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import io.amarwave.AmarWave
import io.amarwave.AmarWaveConfig
import io.amarwave.EventEmitter
import io.amarwave.calls.AmarWaveCall
import io.amarwave.calls.AmarWaveCalls
import io.amarwave.calls.CallState
import io.amarwave.calls.CallView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

private const val URL = "http://localhost:4500" // adb reverse brings it to the computer
private val http = OkHttpClient()

private suspend fun ask(path: String, body: JSONObject = JSONObject()) = withContext(Dispatchers.IO) {
    http.newCall(Request.Builder().url(URL + path).post(body.toString().toRequestBody()).build()).execute()
        .use { JSONObject(it.body!!.string()) }
}

/** The app of the test in the emulator. It tells server.mjs what happens. */
class TestApp : Application() {
    val shown = MutableStateFlow<AmarWaveCall?>(null)
    lateinit var aw: AmarWave
    lateinit var calls: AmarWaveCalls
    private val notes = kotlinx.coroutines.channels.Channel<String>(1000)

    override fun onCreate() {
        super.onCreate()
        GlobalScope.launch { for (text in notes) ask("/note", JSONObject().put("note", text)) }
        aw = AmarWave(AmarWaveConfig(appKey = "YOUR_APP_KEY", apiHost = "localhost", apiPort = 4500, forceTLS = false))
        aw.user.javaClass.getDeclaredField("id").apply { isAccessible = true }.set(aw.user, "ali")
        io.livekit.android.LiveKit.loggingLevel = io.livekit.android.util.LoggingLevel.VERBOSE
        calls = AmarWaveCalls(this, aw, authEndpoint = "$URL/auth")
        calls.setNames(mapOf("sara" to "Sara Khan"))
        calls.onIncoming = { call ->
            note("incoming ${call.id}: ${call.state.name.lowercase()}")
            show(call)
        }
    }

    fun note(text: String) { notes.trySend(text) }

    fun show(call: AmarWaveCall) {
        shown.value = call
        GlobalScope.launch(Dispatchers.Main) {
            var last = call.state
            call.changes.collect {
                if (call.state != last) note("state ${call.state.name.lowercase()}")
                last = call.state
            }
        }
        GlobalScope.launch(Dispatchers.Main) {
            note("ended: ${call.ended.await()}")
            if (shown.value === call) shown.value = null
        }
    }

    /** An event of AmarWave, without AmarWave. */
    fun event(name: String, data: Map<String, Any>) {
        EventEmitter::class.java.methods.first { it.name.startsWith("emit") && it.parameterCount == 2 }.invoke(aw.user, name, data)
    }
}

private suspend fun until(seconds: Int = 40, ok: suspend () -> Boolean): Boolean {
    repeat(seconds * 10) {
        if (ok()) return true
        delay(100)
    }
    return ok()
}

class MainActivity : Activity() {
    private val app get() = application as TestApp
    private var view: CallView
        get() = screen!!
        set(value) { screen = value }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        view = CallView(this)
        view.name = { if (it == "sara") "Sara Khan" else "Ali" }
        setContentView(view)
        GlobalScope.launch(Dispatchers.Main) { app.shown.collect { view.call = it } }
        if (started) return
        started = true // Android may make the screen again at once
        GlobalScope.launch(Dispatchers.Main) {
            try {
                test()
            } catch (e: Throwable) {
                Log.e("AmarWave test", "failed", e)
                app.note("FAILED $e")
            }
        }
    }

    private fun textures(of: View): List<TextureView> = when (of) {
        is TextureView -> listOf(of)
        is ViewGroup -> (0 until of.childCount).flatMap { textures(of.getChildAt(it)) }
        else -> emptyList()
    }

    /** Does the picture of sara move on the screen? */
    private suspend fun pictures() {
        fun now() = textures(view).maxByOrNull { it.width }?.takeIf { it.width > 600 && it.isAvailable }
            ?.getBitmap(Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888))
        var different = 0
        var before: Bitmap? = null
        until(20) {
            delay(300)
            val bitmap = now()
            if (bitmap != null && before != null && !bitmap.sameAs(before)) different++
            before = bitmap
            different > 5
        }
        app.note("pictures of sara: ${if (different > 5) "many" else different}")
    }

    private suspend fun test() {
        val mode = ask("/mode").getString("mode")
        val calls = app.calls
        app.note("started, mode $mode, allowed ${calls.askPermissions()}")
        if (mode == "wait" || mode == "ask") return

        app.note("1. I call")
        val call = calls.start(listOf("sara"), video = true)
        app.show(call)
        until { call.state != CallState.CONNECTING }
        app.note("connected: ${call.state.name.lowercase()}, camera ${call.cameraIsOn}, loudspeaker ${call.speaker}")
        pictures()
        call.mute()
        app.note("muted ${call.muted}")
        call.unmute()
        app.note("muted ${call.muted}")
        call.setSpeaker(false)
        app.note("loudspeaker ${call.speaker}")
        call.setSpeaker(true)
        call.switchCamera()
        app.note("front camera ${call.frontCamera}")
        delay(2000)
        call.switchCamera()
        call.cameraOff()
        app.note("camera ${call.cameraIsOn}")
        call.cameraOn()
        app.note("camera ${call.cameraIsOn}")
        app.note("look") // the runner takes a picture and goes to the background
        until(60) { delay(900); ask("/mode").getString("mode") == "back" }
        delay(3000)
        app.note("after the background: ${call.state.name.lowercase()}, camera ${call.cameraIsOn}")
        pictures()
        call.hangUp()

        app.note("2. sara calls")
        app.event("aw-call", mapOf("id" to "x1", "video" to false, "by" to "sara", "version" to 1, "key" to "KEY",
            "people" to mapOf("sara" to "in", "ali" to "ringing")))
        until { app.shown.value?.id == "x1" }
        val second = calls.current!!
        second.accept()
        until { second.state != CallState.CONNECTING }
        app.note("connected: ${second.state.name.lowercase()}")
        delay(1000)
        second.hangUp()
        app.note("done")
    }

    private companion object {
        var started = false
        var screen: CallView? = null // the newest one
    }
}
