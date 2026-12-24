package org.example.patchwork.shell.location

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import livekit.org.webrtc.AddIceObserver
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.Logging
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription

/** Connects two phones through the relay. This file is the only one that knows the WebRTC library. */
class WebRtcPeers(private val context: Context) : PeerFactory {
    override fun connect(relay: Relay, offers: Boolean, events: PeerEvents): LocationPeer {
        val configuration = PeerConnection.RTCConfiguration(relay.servers.map {
            PeerConnection.IceServer.builder(it.urls).setUsername(it.username).setPassword(it.credential).createIceServer()
        })
        configuration.iceTransportsType = PeerConnection.IceTransportsType.RELAY
        return WebRtcPeer(context, configuration, offers, events)
    }
}

/**
 * One peer connection with its data channel. The app never calls this directly, because only [WebRtcPeers] limits the
 * connection to the relay; a test does, to connect two of them inside one process.
 *
 * The library's calls wait for its own threads, so they run on [work]. Its reports go to the main thread in order.
 * What goes wrong is reported without its text, which can hold addresses.
 */
internal class WebRtcPeer(context: Context, configuration: PeerConnection.RTCConfiguration, private val offers: Boolean,
    private val events: PeerEvents) : LocationPeer {
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val opened = AtomicBoolean()
    @Volatile private var ended = false
    @Volatile private var channel: DataChannel? = null
    private var connection: PeerConnection? = null

    init {
        onWork {
            val made = checkNotNull(library(context).createPeerConnection(configuration, Watcher()))
            connection = made
            if (offers) {
                use(made.createDataChannel(LABEL, DataChannel.Init().apply { ordered = true }))
                describe(made)
            }
        }
    }

    private fun onWork(step: () -> Unit) {
        try {
            work.execute { if (!ended) try { step() } catch (_: Throwable) { tell { failed() } } }
        } catch (_: RejectedExecutionException) {} // Closed in the meantime.
    }

    private fun tell(event: PeerEvents.() -> Unit) { main.post { if (!ended) events.event() } }

    override fun accept(description: Description) = onWork {
        val made = checkNotNull(connection)
        val type = if (description.offer) SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER
        made.setRemoteDescription(Sdp(set = {
            tell { accepted() }
            if (description.offer) onWork { describe(made) }
        }), SessionDescription(type, description.sdp))
    }

    private fun describe(made: PeerConnection) {
        val created = Sdp(created = { own ->
            onWork { made.setLocalDescription(Sdp(set = { tell { described(Description(offers, own.description)) } }), own) }
        })
        if (offers) made.createOffer(created, MediaConstraints()) else made.createAnswer(created, MediaConstraints())
    }

    override fun add(candidate: Candidate) = onWork {
        checkNotNull(connection).addIceCandidate(IceCandidate(candidate.mid.orEmpty(), candidate.line ?: 0, candidate.text),
            // One that cannot be used leaves the others. If none works, the attempt runs out of time.
            object : AddIceObserver {
                override fun onAddSuccess() {}
                override fun onAddFailure(message: String?) {}
            })
    }

    override fun send(text: String) = onWork {
        check(checkNotNull(channel).send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false)))
    }

    override fun close() {
        if (ended) return
        ended = true
        work.execute {
            channel?.let {
                it.unregisterObserver()
                it.close()
            }
            connection?.close()
            channel?.dispose()
            connection?.dispose()
        }
        work.shutdown()
    }

    private fun use(value: DataChannel) {
        channel = value
        value.registerObserver(Listener(value))
        // It can be open already, and then nothing else says so.
        if (value.state() == DataChannel.State.OPEN) open()
    }

    private fun open() { if (opened.compareAndSet(false, true)) tell { opened() } }

    private inner class Listener(private val value: DataChannel) : DataChannel.Observer {
        override fun onStateChange() = when (value.state()) {
            DataChannel.State.OPEN -> open()
            DataChannel.State.CLOSING, DataChannel.State.CLOSED -> tell { closed() }
            else -> {}
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            // The buffer is only valid during this call. No character takes more than three bytes for each unit counted.
            val text = if (buffer.binary || buffer.data.remaining() > MESSAGE_CHARACTERS * 3) null
                else try { Charsets.UTF_8.newDecoder().decode(buffer.data).toString() } catch (_: CharacterCodingException) { null }
            tell { said(text) }
        }
        override fun onBufferedAmountChange(previous: Long) {}
    }

    private inner class Watcher : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            val own = Candidate(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex, candidate.usernameFragment)
            tell { found(own) }
        }
        override fun onIceGatheringChange(value: PeerConnection.IceGatheringState) {
            if (value == PeerConnection.IceGatheringState.COMPLETE) tell { gathered() }
        }
        override fun onConnectionChange(value: PeerConnection.PeerConnectionState) {
            if (value == PeerConnection.PeerConnectionState.DISCONNECTED || value == PeerConnection.PeerConnectionState.FAILED)
                tell { lost() }
        }
        override fun onDataChannel(value: DataChannel) {
            if (offers || channel != null || value.label() != LABEL) tell { unexpected() } else use(value)
        }
        override fun onSignalingChange(value: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(value: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(value: Boolean) {}
        override fun onIceCandidatesRemoved(value: Array<out IceCandidate>?) {}
        override fun onAddStream(value: MediaStream?) {}
        override fun onRemoveStream(value: MediaStream?) {}
        override fun onRenegotiationNeeded() {}
    }

    private inner class Sdp(private val created: (SessionDescription) -> Unit = {}, private val set: () -> Unit = {}) : SdpObserver {
        override fun onCreateSuccess(value: SessionDescription) = created(value)
        override fun onSetSuccess() = set()
        override fun onCreateFailure(message: String?) = tell { failed() }
        override fun onSetFailure(message: String?) = tell { failed() }
    }

    private companion object {
        const val LABEL = "exact-location"
        private var factory: PeerConnectionFactory? = null

        @Synchronized fun library(context: Context): PeerConnectionFactory = factory ?: run {
            // This drops the log of the library's Java part. It should silence the native part too, but WebRTC 150
            // still writes shortened addresses to the phone's log, and nothing here can stop that (#599).
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setInjectableLogger({ _, _, _ -> }, Logging.Severity.LS_NONE).createInitializationOptions())
            PeerConnectionFactory.builder().createPeerConnectionFactory().also { factory = it }
        }
    }
}
