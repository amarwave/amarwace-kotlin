package io.amarwave

internal const val USER_CHANNEL = "#server-to-user-"

/**
 * The signed-in user, as [AmarWave.user]. Bind the events here that your server
 * sends to this user.
 *
 * - "signed_in": the server confirmed the user, events can arrive now.
 * - "error": the sign-in failed.
 *
 * ```kotlin
 * aw.user.bind("new-order") { order -> println(order) }
 * aw.signin()
 * ```
 */
class User internal constructor() : EventEmitter() {

    /** ID of the signed-in user. Null before the sign-in and when disconnected. */
    @Volatile var id: String? = null
        private set

    /** Everything your server signed about the user. */
    @Volatile var data: Map<*, *>? = null
        private set

    /** Kept over a reconnect, so that missed events arrive. */
    @Volatile internal var channel: Channel? = null
        private set

    internal fun signedIn(user: Map<*, *>, aw: AmarWave): Channel {
        id   = user["id"].toString()
        data = user
        val name = USER_CHANNEL + id
        channel?.let { if (it.name == name) return it }
        return Channel(name, aw).also { ch ->
            ch.bindGlobal { event, d ->
                if (event == "subscribed") emit("signed_in", data)
                else if (!event.startsWith("amarwave")) emit(event, d)
            }
            channel = ch
        }
    }

    internal fun left() {
        id   = null
        data = null
        channel?.subscribed = false
    }
}
