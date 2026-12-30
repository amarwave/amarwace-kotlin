package io.amarwave

import java.util.concurrent.ConcurrentHashMap

/**
 * Represents a subscribed AmarWave channel.
 *
 * Obtained via [AmarWave.subscribe]. Safe to call [bind] and [publish] immediately —
 * publishes are queued until the channel is confirmed subscribed.
 *
 * ```kotlin
 * val ch = aw.subscribe("chat-room")
 *
 * ch.bind("subscribed") { Log.d("AW", "Ready!") }
 * ch.bind("message")    { data -> println(data) }
 *
 * ch.publish("message", mapOf("user" to "Ali", "text" to "Hello!"))
 * ```
 */
class Channel internal constructor(
    /** The channel name (e.g. "chat-room", "private-orders"). */
    val name: String,
    private val aw: AmarWave,
) : EventEmitter() {

    /**
     * How many connections are on this channel now. Null until the server tells it,
     * which needs "Live subscriber count" in the settings of your app.
     */
    @Volatile var subscriptionCount: Int? = null
        internal set

    /** True once the server confirms subscription. */
    @Volatile var subscribed: Boolean = false
        internal set

    private val memberInfo = ConcurrentHashMap<String, Map<*, *>>()

    /**
     * Who is on a `presence-` channel: `user_info` by `user_id`. Filled when
     * "subscribed" fires and kept up to date. Empty for other channels.
     */
    val members: Map<String, Map<*, *>> get() = memberInfo.toMap()

    /** How many people are on this `presence-` channel. */
    val memberCount: Int get() = memberInfo.size

    /** You on a `presence-` channel: `user_id` and `user_info`, as your server signed them. */
    @Volatile var me: Map<String, Any?>? = null
        private set

    /** The last event received, or where the subscription started. */
    @Volatile internal var lastEventId: String? = null

    private data class QueuedPublish(val event: String, val data: Any?)
    private val queue = ArrayDeque<QueuedPublish>()

    /**
     * Publish an event on this channel via HTTP.
     * If the channel is not yet subscribed, the publish is queued and sent once confirmed.
     *
     * @return `true` if the event was accepted by the server, `false` on error.
     */
    fun publish(event: String, data: Any? = null): Boolean {
        if (!subscribed) {
            queue.addLast(QueuedPublish(event, data))
            return true
        }
        return aw.publish(name, event, data)
    }

    /** Alias for [publish] — Pusher-compatible name. */
    fun trigger(event: String, data: Any? = null): Boolean = publish(event, data)

    /**
     * Send an event straight to the others on this `private-` or `presence-`
     * channel, for example "is typing". Needs no App Secret. You do not get your
     * own event, and it is not sent again after a reconnect.
     *
     * The name gets `client-` in front if it is not there yet, so the others
     * bind `client-typing` here:
     *
     * ```kotlin
     * ch.sendClientEvent("typing", mapOf("name" to "Ali"))
     * ```
     *
     * @return `false` when not subscribed.
     */
    fun sendClientEvent(event: String, data: Any? = null): Boolean {
        require(name.startsWith("private-") || name.startsWith("presence-")) {
            "Client events work only on private- and presence- channels"
        }
        if (!subscribed) return false
        return aw.sendClientEvent(name, if (event.startsWith("client-")) event else "client-$event", data)
    }

    internal fun setMe(data: Any?) {
        val d = data as? Map<*, *> ?: return
        me = mapOf("user_id" to d["user_id"].toString(), "user_info" to d["user_info"])
    }

    internal fun setMembers(data: Any?) {
        val presence = (data as? Map<*, *>)?.get("presence") as? Map<*, *> ?: return
        memberInfo.clear()
        (presence["hash"] as? Map<*, *>)?.forEach { (id, info) ->
            memberInfo[id.toString()] = info as? Map<*, *> ?: emptyMap<String, Any?>()
        }
    }

    internal fun memberEvent(added: Boolean, member: Map<*, *>) {
        val id = member["user_id"].toString()
        if (added) memberInfo[id] = member["user_info"] as? Map<*, *> ?: emptyMap<String, Any?>()
        else memberInfo.remove(id)
        fireEvent(if (added) "member_added" else "member_removed", member)
    }

    internal fun fireEvent(event: String, data: Any?) = emit(event, data)

    internal fun flushQueue() {
        while (queue.isNotEmpty()) {
            val q = queue.removeFirst()
            aw.publish(name, q.event, q.data)
        }
    }
}
