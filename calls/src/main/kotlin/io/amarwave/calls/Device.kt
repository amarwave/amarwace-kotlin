package io.amarwave.calls

import android.Manifest
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.resume

internal const val TAG = "AmarWave"

/** What calls use of the phone. The tests use another one. */
internal interface Device {
    /** Ring while the app is closed, or not when [texts] is null. */
    fun setRinging(api: String, texts: CallRinging?, answered: () -> Unit, hangUp: () -> Unit)
    fun setNames(names: Map<String, String>)
    fun takeAnswered(): Answered?
    fun stopRinging(id: String)

    /**
     * Runs [ring] when the user sees the app. The push message rings before that, also when
     * the app is still connected in the background. [ring] hears whether it took some time.
     */
    fun whenShown(ring: (waited: Boolean) -> Unit)
    fun callOver()

    /** Keeps the app running in the background. Returns what stops that. */
    fun start(api: String, call: CallNews, user: String, notification: CallNotification?, seen: (background: Boolean) -> Unit): () -> Unit

    /** Asks the user for what a call needs, if it is missing, or for [all] that is useful. */
    suspend fun allow(video: Boolean, all: Boolean = false): Boolean
    fun hasHeadset(): Boolean

    /** A tablet has no small speaker at the ear. */
    fun hasEarpiece(): Boolean
    fun canFillLockScreen(): Boolean
    fun openLockScreenSettings()
}

internal class AndroidDevice(private val context: Context) : Device {
    override fun setRinging(api: String, texts: CallRinging?, answered: () -> Unit, hangUp: () -> Unit) {
        Phone.listen { event -> if (event == "answered") answered() else hangUp() }
        Phone.setRinging(context, if (texts == null) null else api, texts?.toMap())
    }

    override fun setNames(names: Map<String, String>) = Phone.setNames(context, names)

    override fun takeAnswered(): Answered? {
        val o = JSONObject(Phone.takeAnswered(context) ?: return null)
        val user = o.getString("user")
        o.put("people", JSONObject().put(o.getString("by"), "in").put(user, "ringing"))
        return Answered(user, CallNews.of(o))
    }

    override fun stopRinging(id: String) = Phone.stopRinging(context, id)

    override fun whenShown(ring: (waited: Boolean) -> Unit) {
        if (CallApp.inFront()) return ring(false)
        CallApp.watchers.add(object : CallApp.Watcher {
            override fun seen(app: Boolean) {
                if (app && CallApp.watchers.remove(this)) ring(true)
            }
        })
    }

    override fun callOver() = Phone.over()

    override fun start(api: String, call: CallNews, user: String, notification: CallNotification?, seen: (Boolean) -> Unit): () -> Unit {
        val watcher = CallApp.Watcher { app -> seen(!app) }
        CallApp.watchers.add(watcher)
        if (notification != null) {
            try {
                val about = JSONObject().put("api", api).put("id", call.id).put("user", user).put("key", call.key)
                Phone.start(context, about.toString(), notification.toMap())
            } catch (e: RuntimeException) { // the app is in the background already
                Log.w(TAG, "The call will be silent in the background: $e")
            }
        }
        return {
            CallApp.watchers.remove(watcher)
            if (notification != null) Phone.stop(context)
        }
    }

    override suspend fun allow(video: Boolean, all: Boolean): Boolean {
        val missing = Phone.missing(context, video)
            .filter { all || it == Manifest.permission.RECORD_AUDIO || it == Manifest.permission.CAMERA }
        if (missing.isEmpty()) return true
        // Who answered on the lock screen gets the question when the app is there.
        withTimeoutOrNull(WAIT_FOR_APP) {
            suspendCancellableCoroutine { go -> whenShown { if (go.isActive) go.resume(Unit) } }
            suspendCancellableCoroutine { go ->
                val before = AskActivity.done
                AskActivity.done = Runnable {
                    before?.run()
                    if (go.isActive) go.resume(Unit)
                }
                if (before != null) return@suspendCancellableCoroutine // it is asking already
                context.startActivity(
                    Intent(context, AskActivity::class.java).putExtra(AskActivity.WANTED, missing.toTypedArray())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        return Phone.allowed(context, video)
    }

    override fun hasHeadset() = Phone.hasHeadset(context)
    override fun hasEarpiece() = Phone.hasEarpiece(context)
    override fun canFillLockScreen() = Phone.canFillLockScreen(context)
    override fun openLockScreenSettings() = Phone.openLockScreenSettings(context)

    private companion object {
        /** With the time that the user needs for the questions. */
        const val WAIT_FOR_APP = 40_000L
    }
}
