package io.amarwave.calls

import org.json.JSONObject

/** Where a user is in a call. */
public enum class PersonState {
    RINGING,

    /** In the call. */
    JOINED,
    REJECTED, BUSY, MISSED, LEFT, REMOVED;

    internal companion object {
        fun of(name: String): PersonState =
            if (name == "in") JOINED else values().find { it.name.equals(name, ignoreCase = true) } ?: LEFT
    }
}

public enum class CallState {
    /** Somebody calls, and you did not answer yet. */
    INCOMING,

    /** You called or answered, picture and sound are being connected. */
    CONNECTING,

    /** You are in the call. The others may still ring, see [AmarWaveCall.people]. */
    CONNECTED,

    /** The network is gone, it comes back by itself. */
    RECONNECTING,

    /** Over, see [AmarWaveCall.endReason]. */
    ENDED,
}

/**
 * The notification while there is a call.
 *
 * @property hangUp The text of the button.
 * @property icon Name of an image in `res/drawable`, white on transparent. Without it, the icon of the app.
 */
public data class CallNotification(
    val title: String = "Call",
    val text: String = "Tap to go back to the call",
    val hangUp: String = "Hang up",
    val icon: String? = null,
) {
    internal fun toMap() = listOfNotNull(
        "title" to title, "text" to text, "hangUp" to hangUp, icon?.let { "icon" to it },
    ).toMap()
}

/**
 * The words of a call that rings while the app is closed or the phone is locked.
 *
 * @property channel The name of these notifications in the settings of the phone.
 * @property icon Name of an image in `res/drawable`, white on transparent. Without it, the icon of the app.
 */
public data class CallRinging(
    val audio: String = "Audio call",
    val video: String = "Video call",
    val answer: String = "Answer",
    val decline: String = "Decline",
    val channel: String = "Incoming calls",
    val icon: String? = null,
) {
    internal fun toMap() = listOfNotNull(
        "audio" to audio, "video" to video, "answer" to answer, "decline" to decline,
        "channel" to channel, icon?.let { "icon" to it },
    ).toMap()
}

/**
 * An error of a call, with a text for the user of the app. [status] is the HTTP status when
 * a server refused, or else 0.
 */
public class CallsException(message: String, public val status: Int = 0) : Exception(message)

/** A call as AmarWave sends it. */
internal class CallNews(
    val id: String,
    val video: Boolean,
    val by: String,
    val people: Map<String, PersonState>,
    val version: Int,
    val ended: String?,
    val key: String,
) {
    companion object {
        fun of(o: JSONObject): CallNews {
            val people = o.optJSONObject("people") ?: JSONObject()
            return CallNews(
                o.getString("id"), o.optBoolean("video"), o.optString("by"),
                people.keys().asSequence().associateWith { PersonState.of(people.getString(it)) },
                o.optInt("version"), o.text("ended"), o.text("key").orEmpty(),
            )
        }
    }
}

/** Without it Android makes the text "null" of an empty value. */
internal fun JSONObject.text(name: String): String? = if (isNull(name)) null else getString(name)

/** The way into the media server. */
internal class CallPass(val url: String, val token: String)

/** What AmarWave answers. */
internal class Order(val call: CallNews, val pass: CallPass?)

/** A call that the user answered on the lock screen or in the notification. */
internal class Answered(val user: String, val call: CallNews)
