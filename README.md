# AmarWave Kotlin SDK

Real-time WebSocket client for [AmarWave](https://amarwave.com) — works on Android and JVM.

[![JitPack](https://jitpack.io/v/amarwave/amarwace-kotlin.svg)](https://jitpack.io/#amarwave/amarwace-kotlin)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

## Installation

### Step 1 — Add JitPack repository

**Gradle (settings.gradle.kts)**
```kotlin
dependencyResolutionManagement {
    repositories {
        maven("https://jitpack.io")
    }
}
```

**Gradle (settings.gradle — Groovy)**
```groovy
dependencyResolutionManagement {
    repositories {
        maven { url 'https://jitpack.io' }
    }
}
```

### Step 2 — Add the dependency

**build.gradle.kts**
```kotlin
dependencies {
    implementation("com.github.amarwave:amarwace-kotlin:1.6.0")
}
```

**build.gradle (Groovy)**
```groovy
dependencies {
    implementation 'com.github.amarwave:amarwace-kotlin:1.6.0'
}
```

> **Android** — add `INTERNET` permission to `AndroidManifest.xml`:
> ```xml
> <uses-permission android:name="android.permission.INTERNET" />
> ```

---

## Quick Start

```kotlin
import io.amarwave.AmarWave
import io.amarwave.AmarWaveConfig

val aw = AmarWave(AmarWaveConfig(
    appKey    = "YOUR_APP_KEY",
    appSecret = "YOUR_APP_SECRET",
    cluster   = "default",
    forceTLS  = true,   // this is the default
))

// Connection events
aw.connection.bind("connected")    { Log.d("AW", "Connected: ${aw.connection.socketId}") }
aw.connection.bind("disconnected") { Log.d("AW", "Disconnected") }
aw.connection.bind("error")        { err -> Log.e("AW", err.toString()) }

// Subscribe to a channel
val channel = aw.subscribe("chat-room")

channel.bind("subscribed") {
    Log.d("AW", "Ready!")
    // Publish once subscribed
    Thread { channel.publish("message", mapOf("user" to "Ali", "text" to "Hello!")) }.start()
}

channel.bind("message") { data ->
    Log.d("AW", "Message: $data")
}
```

---

## Android Activity / Fragment Integration

Always call `shutdown()` when the Activity or Fragment is destroyed to release resources.

```kotlin
class ChatActivity : AppCompatActivity() {

    private lateinit var aw: AmarWave
    private lateinit var channel: Channel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        aw = AmarWave(AmarWaveConfig(
            appKey   = BuildConfig.AMARWAVE_APP_KEY,
            cluster  = "default",
            forceTLS = true,
        ))

        channel = aw.subscribe("chat-room")

        channel.bind("message") { data ->
            runOnUiThread {
                // update UI
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        aw.shutdown()   // releases threads and connections
    }
}
```

---

## Channel Types

### Public channel
```kotlin
val ch = aw.subscribe("chat-room")
```

### Private channel (HMAC auth with appSecret)
```kotlin
val ch = aw.subscribe("private-orders")
// SDK signs automatically using your appSecret
```

### Who is online, client events and missed events

```kotlin
val room = aw.subscribe("presence-lobby")

room.bind("subscribed") { println("${room.memberCount} ${room.members} ${room.me}") }
room.bind("member_added") { member -> println("Joined $member") }
room.bind("member_removed") { member -> println("Left $member") }

room.sendClientEvent("typing", mapOf("on" to true))
room.bind("client-typing") { data -> println(data) }
```

`sendClientEvent` sends to the other members without your server. It works on `private-` and `presence-` channels and gives `false` when you are not subscribed yet.

After a lost connection the package joins your channels again and gets the events it missed. AmarWave keeps about the last 500 events of a channel, for up to 24 hours.

### Send to one user

```kotlin
aw.user.bind("signed_in") { user -> println("Signed in $user") }
aw.user.bind("new-order") { order -> println(order) }
aw.user.bind("error") { message -> println("Sign-in failed: $message") }
aw.signin()
```

The sign-in uses `userAuthEndpoint` in `AmarWaveConfig`, a full address on your server, with `authHeaders`. Your server answers with `{"auth": "...", "user_data": "..."}`; the AmarWave server packages make this for you with `authenticateUser`. See [Users](https://amarwave.com/docs/users).

After a reconnect the package signs in again and gets the events it missed. Use `aw.connect()` to come back after your server disconnected the user.

### Online status

Your server gives the IDs of up to 100 users in `watchlist` when it confirms the sign-in. The app first learns who of them is online, then every change.

```kotlin
aw.user.watchlist.bind("online") { ids -> println("Online: $ids") }
aw.user.watchlist.bind("offline") { ids -> println("Offline: $ids") }
aw.signin()
```

`aw.user.watchlist.online` has the IDs that are online now. See [Online Status](https://amarwave.com/docs/online-status).

### Live subscriber count

Turn on "Live subscriber count" in the settings of your app.

```kotlin
val live = aw.subscribe("live-match")
live.bind("subscription_count") { count -> println("$count watching now") }
```

It counts connections and works on all channels except presence channels. See [Live Subscriber Count](https://amarwave.com/docs/live-count).

### Cache channels

Put `cache-` in front of a channel name, or `private-cache-` and `presence-cache-`. AmarWave keeps the last event for 30 minutes, and a new subscriber gets it at once. If there is none, you get `cache_miss`.

```kotlin
val price = aw.subscribe("cache-price")
price.bind("update") { data -> println(data) }
price.bind("cache_miss") { println("No price yet") }
```

### Server-side auth (without appSecret on client)
```kotlin
val aw = AmarWave(AmarWaveConfig(
    appKey       = "YOUR_APP_KEY",
    authEndpoint = "https://your-server.com/broadcasting/auth",
    authHeaders  = mapOf("Authorization" to "Bearer $token"),
))
val ch = aw.subscribe("private-orders")
```

---

## Publishing Events

```kotlin
// Publish runs an HTTP POST — call from a background thread
Thread {
    val ok = aw.publish("chat-room", "message", mapOf(
        "user" to "Ali",
        "text" to "Hello from Kotlin!",
    ))
    Log.d("AW", "Published: $ok")
}.start()

// Or via the channel object
channel.publish("message", mapOf("user" to "Ali", "text" to "Hello!"))
```

---

## Connection Lifecycle

```kotlin
aw.connection.bind("connected")    { /* socket ready */ }
aw.connection.bind("disconnected") { /* offline, auto-reconnect will fire */ }
aw.connection.bind("connecting")   { /* attempting connection */ }
aw.connection.bind("error")        { err -> /* handle error */ }

// Reconnect settings
val aw = AmarWave(AmarWaveConfig(
    appKey          = "KEY",
    reconnectDelay  = 1_000L,   // 1s initial delay
    maxReconnectDelay = 30_000L, // 30s max
    maxRetries      = 0,        // never give up (default)
))
```

---

## Bad network

After a lost connection the package connects again by itself and never gives up. The wait grows from 1 to 30 seconds and is partly random. Then it subscribes again, signs the user in again and gets the events it missed. A dead connection is noticed after about 40 seconds.

This package is plain Kotlin, so it does not see your app. Tell it when the app is opened again and when the network changed, and it comes back at once:

```kotlin
// In your Application class. Needs androidx.lifecycle:lifecycle-process
ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
    override fun onStart(owner: LifecycleOwner) { aw.checkConnection() }
})

// Needs the permission ACCESS_NETWORK_STATE and Android 7 or newer
getSystemService(ConnectivityManager::class.java)
    .registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { aw.checkConnection() }
    })
```

A phone may stop the connection of an app in the background. No package can prevent that. The app gets what it missed when it is opened again; use [Beams](#beams-push-notifications) for messages that must arrive while it is closed.

A channel or `aw.user` gets `error` when your auth endpoint cannot be reached; the package asks again. Only a refusal, such as 403, is final.

---

## Beams: push notifications

Notifications arrive also when the app is closed. They go through your own Firebase project. First upload its key file in the AmarWave dashboard under **Beams**; the [guide](https://amarwave.com/docs/beams-phones) shows each step.

```kotlin
// Keep one of these for the whole app
class PhoneStorage(private val prefs: SharedPreferences) : BeamsStorage {
    override fun read(key: String) = prefs.getString(key, null)
    override fun write(key: String, value: String?) = prefs.edit().putString(key, value).apply()
}

val aw    = AmarWave(AmarWaveConfig(appKey = "YOUR_APP_KEY"))
val beams = aw.beams(PhoneStorage(getSharedPreferences("beams", MODE_PRIVATE)))

// The functions wait for the server, so not on the main thread
FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
    lifecycleScope.launch(Dispatchers.IO) {
        beams.start(token)
        beams.addInterest("news")
    }
}

// Link the phone to a user. Your server confirms it.
// aw.beams(storage, "https://your-site.com/beams/auth", mapOf("Authorization" to "Bearer $login"))
// beams.setUser("user-123")
```

Call `start` each time the app starts, and when Firebase gives a new token. Send from your server, never from the app.

### See who opened a notification

The dashboard shows how many people opened each notification when your app tells it:

```kotlin
// In the activity that the tap opens, in onCreate and in onNewIntent
beams.opened(intent.getStringExtra("amarwave_report"))

// Optional, in your FirebaseMessagingService: it arrived while the app is open
override fun onMessageReceived(message: RemoteMessage) {
    beams.delivered(message.data["amarwave_report"])
}
```

These two work in the background, so you can call them from any thread.

## Configuration

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `appKey` | String | (required) | Your application key |
| `appSecret` | String | `""` | Secret for HMAC auth on private/presence channels |
| `cluster` | String | `"default"` | Named cluster — resolves host automatically |
| `forceTLS` | Boolean | `true` | Use `wss://` and `https://`. Off by default only for a [local server](#local-development) |
| `wsHost` | String? | null | Override WebSocket hostname |
| `wsPort` | Int | 80 | WebSocket port (plain) |
| `wssPort` | Int | 443 | WebSocket port (TLS) |
| `apiHost` | String? | null | Override API hostname |
| `apiPort` | Int | 8000 | API port |
| `authEndpoint` | String | `/broadcasting/auth` | Server auth endpoint |
| `reconnectDelay` | Long | 1000 | Initial reconnect delay (ms) |
| `maxReconnectDelay` | Long | 30000 | Max reconnect delay (ms) |
| `maxRetries` | Int | 0 | Max reconnect attempts. 0 never gives up |
| `activityTimeout` | Long | 25000 | Inactivity timeout before ping (ms) |
| `pongTimeout` | Long | 15000 | Connect again if the ping gets no answer in this time (ms) |
| `connectTimeout` | Long | 20000 | How long connecting, or one request to your auth endpoint, may take (ms) |

## Local development

TLS (`wss://` and `https://`) is on by default. So this code works the same on `localhost` and in production:

```kotlin
val aw = AmarWave(AmarWaveConfig(appKey = "YOUR_APP_KEY", cluster = "default"))
```

What counts is the server that you connect to, not where your app runs. TLS is off by default only for a server on your own PC or network:

- `localhost`, and names that end with `.localhost`
- `127.x.x.x` and `::1`
- `10.x.x.x`, `172.16.x.x` to `172.31.x.x` and `192.168.x.x`

```kotlin
val aw = AmarWave(AmarWaveConfig(
    appKey = "YOUR_APP_KEY",
    wsHost = "10.0.2.2", // your PC, seen from the Android emulator
    wsPort = 3001,
))
```

For any other server without TLS, also a name like `mypc.local`, set `forceTLS = false`. Your own `true` or `false` always wins.

**Android** blocks plain connections by default from Android 9 (API level 28). Allow only your PC. Make `res/xml/network_security_config.xml`:

```xml
<?xml version="1.0" encoding="utf-8"?>
<network-security-config>
    <domain-config cleartextTrafficPermitted="true">
        <domain includeSubdomains="false">10.0.2.2</domain>
    </domain-config>
</network-security-config>
```

Then add `android:networkSecurityConfig="@xml/network_security_config"` to `<application>` in `AndroidManifest.xml`. In the Android emulator, `10.0.2.2` is your PC. For a real phone, write the network address of your PC.

An app that connects to amarwave.com needs none of this.

## Cluster shortcuts

| Cluster | WebSocket | API |
|---------|-----------|-----|
| `default` | `wss://amarwave.com` | `https://amarwave.com` |
| `eu` | `wss://amarwave.com` | `https://amarwave.com` |
| `us` | `wss://amarwave.com` | `https://amarwave.com` |
| `ap1` | `wss://amarwave.com` | `https://amarwave.com` |
| `ap2` | `wss://amarwave.com` | `https://amarwave.com` |

---

## Requirements

- Kotlin 1.9+
- Java 8+ / Android API 21+
- OkHttp 4.x (transitive dependency — no extra setup needed)

## License

MIT © [Mehedi Hasan](https://github.com/fnnaeem1881)
