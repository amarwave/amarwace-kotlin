# AmarWave Calls for Android

Audio and video calls with [AmarWave](https://amarwave.com), for two people or a group, between apps and websites. AmarWave rings the others and carries the picture and sound. For Android 7 and newer, in Kotlin.

Open your app in the dashboard, then **Calls**, and turn on the switch. Then open **App Keys** and choose what the key of your server allows: audio calls only, or audio and video calls. Your server needs the two addresses of the [calls guide](https://amarwave.com/docs/calls-guide), the same as for a website.

## 1. Install

`settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

`build.gradle.kts` of your app:

```kotlin
dependencies {
    implementation("com.github.amarwave:amarwave-kotlin-calls:1.0.0")
}
```

The package brings the AmarWave client, its own permissions and its service: there is nothing to add to `AndroidManifest.xml`. Google Play asks what the microphone service is for: a call that goes on when the user leaves the app.

## 2. Your app

Make the client and the calls once, in your `Application`:

```kotlin
import io.amarwave.AmarWave
import io.amarwave.AmarWaveConfig
import io.amarwave.calls.AmarWaveCalls

class MyApp : Application() {
    lateinit var aw: AmarWave
    lateinit var calls: AmarWaveCalls

    override fun onCreate() {
        super.onCreate()
        val login = mapOf("Authorization" to "Bearer $token") // the login of your user
        aw = AmarWave(AmarWaveConfig(
            appKey = "YOUR_APP_KEY",
            userAuthEndpoint = "https://example.com/broadcasting/user-auth",
            authHeaders = login,
        ))
        aw.connect()
        aw.signin()
        calls = AmarWaveCalls(this, aw, authEndpoint = "https://example.com/call/auth", authHeaders = login)
    }
}
```

Then, on the main thread:

```kotlin
// Somebody calls me
calls.onIncoming = { call -> showCall(call) }

// I call somebody. It throws a CallsException: no camera, not allowed, ...
lifecycleScope.launch {
    try {
        showCall(calls.start(listOf("karim"), video = true))
    } catch (e: CallsException) {
        Toast.makeText(this@MainActivity, e.message, Toast.LENGTH_LONG).show()
    }
}

fun showCall(call: AmarWaveCall) {
    callView.call = call // a CallView of your layout: everybody in the call
    lifecycleScope.launch {
        call.changes.collect { // each change
            ringing.isVisible = call.state == CallState.INCOMING
            muteButton.text = if (call.muted) "Unmute" else "Mute"
        }
    }
    answer.setOnClickListener { lifecycleScope.launch { call.accept() } } // can throw a CallsException too
    decline.setOnClickListener { lifecycleScope.launch { call.reject() } }
    hangUp.setOnClickListener { lifecycleScope.launch { call.hangUp() } }
    lifecycleScope.launch {
        call.ended.await() // the reason
        closeCall()
    }
}
```

In Jetpack Compose, `val change by call.changes.collectAsState()` draws again with each change, and `AndroidView({ CallView(it).apply { this.call = call } })` shows everybody.

## Calls

| | |
|---|---|
| `calls.start(to, video)` | Call one user or a group. Without `video`, a call with sound only |
| `calls.onIncoming = { call -> }` | Somebody calls |
| `calls.current` | The call that rings or runs in this app, or `null` |
| `calls.askPermissions()` | Ask for the microphone, camera, notifications and Bluetooth headsets. Do it before the first call |

| One call | |
|---|---|
| `accept()`, `reject()`, `hangUp()` | Answer or leave |
| `mute()`, `unmute()`, `muted` | Own microphone |
| `cameraOn()`, `cameraOff()`, `cameraIsOn` | Own camera |
| `switchCamera()`, `frontCamera` | Front or back camera |
| `setSpeaker(on)`, `speaker` | Loudspeaker, or the small speaker at the ear. A headset is used by itself |
| `changeToVideo()` | Change an audio call to video. The others turn on their camera with `cameraOn()` |
| `add(to)` | Ring more people. A call of two becomes a group |
| `muteUser(id)`, `removeUser(id)`, `endForAll()` | Only for the user who started the call |
| `id`, `from`, `video`, `state`, `people`, `speaking`, `isMuted(id)`, `endReason` | What is going on |
| `changes`, `ended` | A flow that tells each change, and the reason when it is over |

`state` is `INCOMING`, `CONNECTING`, `CONNECTED`, `RECONNECTING` or `ENDED`.

| View | |
|---|---|
| `CallView` | Everybody. Set `call`, and `name` to turn a user ID into a name |
| `CallVideo` | The picture of one user, for a design of your own: `show(call, userId)` |

## In the background

The sound goes on when the user opens another app or locks the phone. The camera waits until your app is open again. A notification shows a button to hang up. Change its words with `notification = CallNotification(title = "Call", hangUp = "Hang up", icon = "ic_call")`; `icon` is an image in `res/drawable`. With `notification = null` Android may stop the call in the background.

When the user closes the app, the call ends for them.

## Ringing while the app is closed

The phone wakes up and rings, also when it is locked. The user sees who is calling, with Answer and Decline. AmarWave sends the message through [Beams](https://amarwave.com/docs/beams-phones), so your app needs Firebase and a phone that is linked to the user:

```kotlin
val beams = aw.beams(storage, "https://example.com/beams/auth", login)
withContext(Dispatchers.IO) { // both wait for the network
    beams.start(fcmToken)
    beams.setUser("karim")
}

calls.setNames(mapOf("sara" to "Sara Khan")) // shown when the closed app rings; without it, the user ID
if (!calls.canFillLockScreen) calls.openLockScreenSettings() // Android 14 and newer
```

When the user answers, your app opens and gets the call in `onIncoming`, already with the state `CONNECTING`: show the call, not the question. Over a locked phone your app can be seen until the call ends, so show only the call there.

Without `canFillLockScreen` the call rings as a notification. Change the words with `ringing = CallRinging(answer = "Answer", decline = "Decline")`; `ringing = null` turns it off.

Your own `FirebaseMessagingService` also gets these messages. Leave out those with `data["amarwave_call"]`. Google Play asks what the full screen permission is for: incoming calls. Android delivers nothing to an app that the user stopped with "Force stop", until it is opened again.

## Good to know

- Without the steps for ringing, a user rings only while your app is open and signed in.
- After 45 seconds the call is missed.
- While your app is open, it plays the ringtone itself.
- On a bad network the call comes back by itself. After 30 seconds without network it ends.
- How many people a call can have depends on your plan.
