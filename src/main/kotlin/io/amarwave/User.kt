package io.amarwave

import org.json.JSONArray

internal const val USER_CHANNEL = "#server-to-user-"

/**
 * The users that the signed-in user may watch, as `aw.user.watchlist`. Your server
 * gives their IDs in `watchlist` when it confirms the user.
 *
 * - "online": these users came online. Also sent after the sign-in, for those who are.
 * - "offline": these users went offline, or were not online at the sign-in.
 *
 * ```kotlin
 * aw.user.watchlist.bind("online") { ids -> println(ids) }
 * ```
 */
class Watchlist internal constructor() : EventEmitter() {

    /** IDs of the watched users that are online now. Empty when disconnected. */
    @Volatile var online: Set<String> = emptySet()
        internal set

    internal fun changed(events: JSONArray) {
        for (i in 0 until events.length()) {
            val event = events.getJSONObject(i)
            val name  = event.getString("name")
            val list  = event.getJSONArray("user_ids")
            val ids   = List(list.length()) { list.getString(it) }
            online = if (name == "online") online + ids else online - ids.toSet()
            emit(name, ids)
        }
    }
}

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

    /** Who is online of the users your server put into the `watchlist`. */
    val watchlist = Watchlist()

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
        watchlist.online = emptySet()
        channel?.subscribed = false
    }
}
