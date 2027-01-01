package io.amarwave.calls

import android.content.Context
import com.twilio.audioswitch.AudioDevice
import io.livekit.android.AudioOptions
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.AudioSwitchHandler
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.renderer.TextureViewRenderer
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.TrackPublication
import io.livekit.android.room.track.VideoPreset169
import io.livekit.android.room.track.VideoQuality
import io.livekit.android.room.track.VideoTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import livekit.org.webrtc.PeerConnectionFactory

/** What a call hears of the media server, on the main thread. */
internal interface MediaNews {
    /** The picture or microphone of somebody changed. */
    fun media()
    fun speaking(users: List<String>)
    fun lost()
    fun back()
    fun closed()
}

/** What calls use of LiveKit, for one call. The tests use another one. */
internal interface MediaRoom {
    /** Turns on the microphone, or with [front] a camera. Nobody hears or sees it yet. */
    suspend fun open(front: Boolean?)
    suspend fun connect(pass: CallPass, news: MediaNews)

    /** The others hear and see what is open now. */
    suspend fun publish()
    suspend fun microphone(on: Boolean)

    /** Turns the camera off, or on again after [publish]. */
    suspend fun camera(on: Boolean)
    fun switchCamera(front: Boolean)

    /** A headset goes before the loudspeaker, unless [force]. */
    fun speaker(on: Boolean, force: Boolean = false)

    /** The permission comes from the media server, a moment after the change to video. */
    val mayUseCamera: Boolean
    fun isMuted(user: String): Boolean

    /** Was the camera of this user ever on? */
    fun hasCamera(user: String): Boolean

    /** Is it on now? */
    fun showsCamera(user: String): Boolean
    fun picture(user: String): VideoTrack?
    fun prepare(view: TextureViewRenderer)

    /** [box] on the screen shows [user] in this size, or with 0 no more. */
    fun size(user: String, box: Any, width: Int, height: Int)

    /** Are the pictures of the others needed? */
    fun watch(on: Boolean)

    /** Everything off. */
    fun close()
}

/**
 * LiveKit puts the start of the encryption into the first packets, and they get bigger than 512
 * bytes. The media server closes a TCP connection that starts so, and sometimes does not answer
 * over UDP either (github.com/livekit/livekit/issues/5423). WebRTC takes the last settings.
 */
private fun smallFirstPacket(context: Context) {
    LiveKit.init(context)
    PeerConnectionFactory.initialize(
        PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
            .setNativeLibraryName("lkjingle_peerconnection_so")
            .createInitializationOptions(),
    )
}

internal class LiveKitRoom(context: Context, private val scope: CoroutineScope) : MediaRoom {
    private val sound = AudioSwitchHandler(context).apply { loggingEnabled = false }

    // Not adaptiveStream: it pauses WebRTC while pictures still arrive, and then a picture
    // sometimes stays empty for the rest of the call. size() and watch() do the same work.
    private val room = LiveKit.create(
        context.also(::smallFirstPacket),
        RoomOptions(adaptiveStream = false, dynacast = true),
        LiveKitOverrides(audioOptions = AudioOptions(audioHandler = sound)),
    )
    private val own = mutableListOf<Track>()
    private var closed = false
    private var listening: Job? = null
    private val boxes = HashMap<Any, Pair<String, Track.Dimensions>>()
    private var watching = true

    override suspend fun open(front: Boolean?) {
        val me = room.localParticipant
        // The camera takes some time.
        val track = withContext(Dispatchers.IO) {
            if (front == null) return@withContext me.createAudioTrack()
            val params = VideoPreset169.H540.capture
            me.createVideoTrack(options = LocalVideoTrackOptions(position = position(front), captureParams = params))
                .also { it.startCapture() }
        }
        own += track
        if (closed) track.stop()
    }

    private fun position(front: Boolean) = if (front) CameraPosition.FRONT else CameraPosition.BACK

    override suspend fun connect(pass: CallPass, news: MediaNews) {
        listening = scope.launch {
            room.events.collect { event ->
                when (event) {
                    is RoomEvent.TrackSubscribed -> event.participant.identity?.let { fit(it.value) }
                    is RoomEvent.TrackPublished, is RoomEvent.Reconnected -> if (!watching) watch(false)
                    else -> {}
                }
                when (event) {
                    is RoomEvent.TrackSubscribed, is RoomEvent.TrackUnsubscribed, is RoomEvent.TrackPublished,
                    is RoomEvent.TrackMuted, is RoomEvent.TrackUnmuted,
                    is RoomEvent.ParticipantConnected, is RoomEvent.ParticipantDisconnected,
                    -> news.media()
                    is RoomEvent.ActiveSpeakersChanged -> news.speaking(event.speakers.mapNotNull { it.identity?.value })
                    is RoomEvent.Reconnecting -> news.lost()
                    is RoomEvent.Reconnected -> news.back()
                    is RoomEvent.Disconnected -> news.closed()
                    else -> {}
                }
            }
        }
        room.connect(pass.url, pass.token, ConnectOptions(singlePeerConnection = false))
    }

    override suspend fun publish() {
        for (track in own.toList()) {
            if (closed || isPublished(track)) continue
            val done = when (track) {
                is LocalVideoTrack -> room.localParticipant.publishVideoTrack(track)
                is LocalAudioTrack -> room.localParticipant.publishAudioTrack(track)
                else -> true
            }
            if (!done && !closed) throw IllegalStateException("The media server did not take the ${track.kind}")
        }
    }

    private fun isPublished(track: Track) = room.localParticipant.trackPublications.values.any { it.track === track }

    override suspend fun microphone(on: Boolean) {
        room.localParticipant.setMicrophoneEnabled(on)
    }

    override suspend fun camera(on: Boolean) {
        withContext(Dispatchers.IO) { room.localParticipant.setCameraEnabled(on) }
    }

    override fun switchCamera(front: Boolean) {
        own.filterIsInstance<LocalVideoTrack>().lastOrNull()?.switchCamera(position = position(front))
    }

    override fun speaker(on: Boolean, force: Boolean) {
        val headsets = listOf(AudioDevice.BluetoothHeadset::class.java, AudioDevice.WiredHeadset::class.java)
        val loud = AudioDevice.Speakerphone::class.java
        val ear = AudioDevice.Earpiece::class.java
        sound.preferredDeviceList = when {
            on && force -> listOf(loud) + headsets + ear
            on -> headsets + loud + ear
            else -> headsets + ear + loud
        }
    }

    override val mayUseCamera: Boolean
        get() = room.localParticipant.permissions?.canPublishSources
            .let { it.isNullOrEmpty() || Track.Source.CAMERA in it }

    private fun find(user: String, source: Track.Source): TrackPublication? =
        if (closed) null else room.getParticipantByIdentity(user)?.getTrackPublication(source)

    override fun isMuted(user: String) = find(user, Track.Source.MICROPHONE)?.muted ?: true
    override fun hasCamera(user: String) = find(user, Track.Source.CAMERA) != null
    override fun showsCamera(user: String) = find(user, Track.Source.CAMERA)?.muted == false
    override fun picture(user: String): VideoTrack? =
        if (showsCamera(user)) find(user, Track.Source.CAMERA)?.track as? VideoTrack else null

    override fun prepare(view: TextureViewRenderer) = room.initVideoRenderer(view)

    override fun size(user: String, box: Any, width: Int, height: Int) {
        val before = boxes.remove(box)?.first
        if (width > 0 && height > 0) boxes[box] = user to Track.Dimensions(width, height)
        for (changed in setOfNotNull(before, user)) fit(changed)
    }

    /** The media server sends a picture no bigger than it is on the screen. */
    private fun fit(user: String) {
        val picture = find(user, Track.Source.CAMERA) as? RemoteTrackPublication ?: return
        // LiveKit sends the same size only once, but a new picture starts with the biggest again.
        picture.setVideoQuality(VideoQuality.LOW)
        val biggest = boxes.values.filter { it.first == user }.maxByOrNull { it.second.width * it.second.height }
        if (biggest != null) picture.setVideoDimensions(biggest.second)
    }

    override fun watch(on: Boolean) {
        watching = on
        if (closed) return
        for (person in room.remoteParticipants.values) {
            val picture = person.getTrackPublication(Track.Source.CAMERA) as? RemoteTrackPublication ?: continue
            if (picture.isDesired != on) picture.setSubscribed(on)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        listening?.cancel()
        // Not on the main thread, as it waits for the camera and the connection.
        scope.launch(Dispatchers.IO) {
            for (track in own.toList()) {
                runCatching {
                    track.stop()
                    if (!isPublished(track)) track.dispose() // LiveKit does it for the others
                }
            }
            runCatching { room.release() }
        }
    }
}
