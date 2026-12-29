package io.amarwave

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

/** Keeps a small text on the device, for example in SharedPreferences. */
interface BeamsStorage {
    fun read(key: String): String?

    /** Saves [value], or removes it when it is null. */
    fun write(key: String, value: String?)
}

/** What is saved about this device. */
data class BeamsState(val deviceId: String, val userId: String?, val interests: List<String>)

/** An error from Beams. [status] is the HTTP status, or 0 when there was no answer. */
class BeamsException(message: String, val status: Int = 0) : Exception(message)

/**
 * Push notifications for this Android app. They arrive also when the app is closed.
 * Firebase gives the token and shows the notification; AmarWave knows who gets it.
 *
 * Get it with [AmarWave.beams]. Every function waits for the answer of the server, so call
 * them from a background thread or `withContext(Dispatchers.IO)`. They throw [BeamsException].
 */
class Beams internal constructor(
    private val http: OkHttpClient,
    private val apiBase: String,
    private val appKey: String,
    private val storage: BeamsStorage,
    private val authEndpoint: String?,
    private val authHeaders: Map<String, String>,
) {
    private class Saved(
        val deviceId: String, val token: String, val fcmToken: String,
        val userId: String?, val interests: List<String>, val savedAt: Long,
    )

    private val storageKey = "amarwave-beams:$appKey"

    /** The saved state of this device, or null before [start]. */
    val state: BeamsState?
        @Synchronized get() = load()?.let { BeamsState(it.deviceId, it.userId, it.interests) }

    /** Save this device. Call it each time the app starts, and when Firebase gives a new token. */
    @Synchronized
    fun start(fcmToken: String): BeamsState {
        val saved = load()
        if (saved == null || saved.fcmToken != fcmToken || System.currentTimeMillis() - saved.savedAt >= REFRESH_MS) {
            save(saved, fcmToken)
        }
        return state!!
    }

    /** Follow an interest (a topic such as "news"). */
    @Synchronized
    fun addInterest(name: String) {
        if (name !in need().interests) change("interests") { JSONObject().put("add", JSONArray(listOf(name))) }
    }

    /** Stop following an interest. */
    @Synchronized
    fun removeInterest(name: String) {
        if (name in need().interests) change("interests") { JSONObject().put("remove", JSONArray(listOf(name))) }
    }

    /**
     * Link this device to a user. Your server confirms it: `authEndpoint` gets
     * `{user_id, device_id}` and returns `{auth}`.
     */
    @Synchronized
    fun setUser(userId: String) {
        if (need().userId != userId) {
            change("user") { deviceId -> JSONObject().put("user_id", userId).put("auth", sign(userId, deviceId)) }
        }
    }

    /** Unlink the user, for example when they log out. */
    @Synchronized
    fun clearUser() {
        if (need().userId != null) change("user") { JSONObject().put("user_id", "") }
    }

    /**
     * Tell AmarWave that somebody opened a notification, for the report in the dashboard.
     * Pass `intent.getStringExtra("amarwave_report")` of the activity that the tap started.
     * It works in the background, so you can call it from any thread. It never throws, and
     * does nothing with null.
     */
    fun opened(report: String?) = report(report, "opened")

    /**
     * Tell AmarWave that a notification arrived. Call it in `onMessageReceived` with
     * `message.data["amarwave_report"]`. Android calls that only while your app is open.
     */
    fun delivered(report: String?) = report(report, "delivered")

    /** Stop notifications and forget this device. */
    @Synchronized
    fun stop() {
        val saved = load() ?: return
        try {
            post("/devices/${saved.deviceId}/delete", JSONObject().put("token", saved.token))
        } catch (e: BeamsException) {
            if (e.status != 404) throw e
        }
        storage.write(storageKey, null)
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    private fun report(report: String?, event: String) {
        if (report.isNullOrEmpty()) return
        val body = JSONObject().put("app_key", appKey).put("report", report).put("event", event)
        val req = try {
            Request.Builder().url("$apiBase/api/v1/beams/browser/reports")
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        } catch (_: IllegalArgumentException) {
            return
        }
        http.newCall(req).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) = response.close()
            override fun onFailure(call: Call, e: IOException) {} // offline: a report is not worth an error
        })
    }

    private fun save(saved: Saved?, fcmToken: String): Saved {
        val body = JSONObject().put("fcm_token", fcmToken).put("platform", "android")
        if (saved != null) body.put("device_id", saved.deviceId).put("token", saved.token)
        return store(post("/devices", body), saved?.token.orEmpty(), fcmToken)
    }

    /** Change the device. A device that the server deleted is saved again first. */
    private fun change(what: String, body: (deviceId: String) -> JSONObject) {
        fun send(s: Saved) {
            store(post("/devices/${s.deviceId}/$what", body(s.deviceId).put("token", s.token)), s.token, s.fcmToken)
        }
        val saved = need()
        try {
            send(saved)
        } catch (e: BeamsException) {
            if (e.status != 404) throw e
            var again = save(saved, saved.fcmToken)
            if (saved.interests.isNotEmpty()) {
                val add = JSONObject().put("token", again.token).put("add", JSONArray(saved.interests))
                again = store(post("/devices/${again.deviceId}/interests", add), again.token, again.fcmToken)
            }
            send(again)
        }
    }

    private fun sign(userId: String, deviceId: String): String {
        val url = authEndpoint ?: throw BeamsException("Set authEndpoint in aw.beams() to link a user.")
        val (status, json) = request(url, JSONObject().put("user_id", userId).put("device_id", deviceId), authHeaders)
        val auth = json.optString("auth")
        // Without the status: 404 means that AmarWave does not know the device.
        if (status !in 200..299 || auth.isEmpty()) {
            throw BeamsException("Your server did not confirm the user at $url (status $status).")
        }
        return auth
    }

    private fun post(path: String, body: JSONObject): JSONObject {
        val (status, json) = request("$apiBase/api/v1/beams/browser$path", body.put("app_key", appKey), emptyMap())
        if (status !in 200..299) {
            throw BeamsException(json.optString("message").ifEmpty { "Request failed ($status)" }, status)
        }
        return json.optJSONObject("data") ?: JSONObject()
    }

    private fun request(url: String, body: JSONObject, headers: Map<String, String>): Pair<Int, JSONObject> {
        try {
            val req = Request.Builder().url(url).post(body.toString().toRequestBody("application/json".toMediaType()))
            headers.forEach { (name, value) -> req.header(name, value) }
            http.newCall(req.build()).execute().use { res ->
                val text = res.body?.string().orEmpty()
                val json = try { JSONObject(text) } catch (_: JSONException) { JSONObject() }
                return res.code to json
            }
        } catch (e: IOException) {
            throw BeamsException("Could not reach $url: ${e.message}")
        } catch (e: IllegalArgumentException) {
            throw BeamsException("$url is not a valid address")
        }
    }

    private fun need(): Saved = load() ?: throw BeamsException("Call start() first.")

    private fun load(): Saved? = try {
        storage.read(storageKey)?.let { text ->
            val o = JSONObject(text)
            Saved(
                o.getString("deviceId"), o.getString("token"), o.getString("fcmToken"),
                o.optString("userId").ifEmpty { null }, names(o.getJSONArray("interests")), o.getLong("savedAt"),
            )
        }
    } catch (_: JSONException) {
        null
    }

    private fun store(device: JSONObject, token: String, fcmToken: String): Saved {
        val saved = Saved(
            device.getString("device_id"), device.optString("token").ifEmpty { token }, fcmToken,
            device.optString("user_id").ifEmpty { null }, names(device.optJSONArray("interests") ?: JSONArray()),
            System.currentTimeMillis(),
        )
        storage.write(storageKey, JSONObject()
            .put("deviceId", saved.deviceId).put("token", saved.token).put("fcmToken", saved.fcmToken)
            .put("userId", saved.userId.orEmpty()).put("interests", JSONArray(saved.interests)).put("savedAt", saved.savedAt)
            .toString())
        return saved
    }

    private fun names(list: JSONArray) = List(list.length()) { list.getString(it) }

    private companion object {
        /** Known devices tell the server once a day that they still exist. */
        const val REFRESH_MS = 24 * 60 * 60 * 1000L
    }
}
