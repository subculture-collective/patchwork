package org.example.patchwork.shell

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import livekit.org.webrtc.AddIceObserver
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/** Throwaway evidence for issue #251: this app's process against the real web component. */
@RunWith(AndroidJUnit4::class)
class SpikeRtcTest {
    private val base = "http://10.0.2.2:47251"
    private var peer: Peer? = null

    @After fun close() { peer?.close() }

    @Test fun a_directWebOffers() = exchange("direct, web offers", "offerer", "direct")
    @Test fun b_directNativeOffers() = exchange("direct, native offers", "answerer", "direct")
    @Test fun c_relayWebOffers() = exchange("relay only, web offers", "offerer", "relay")
    @Test fun d_relayNativeOffers() = exchange("relay only, native offers", "answerer", "relay")
    @Test fun e_firefoxRelay() = exchange("relay only, Firefox offers", "offerer", "relay", "firefox")

    @Test fun e_firefoxRelayAgain() = exchange("relay only, Firefox offers, second time", "offerer", "relay", "firefox")

    @Test fun f_webRefusesWrongProof() = refusedByWeb("web refuses wrong native proof") { it.sendAuth("not-the-proof") }
    @Test fun g_webRefusesBinaryProof() = refusedByWeb("web refuses proof sent as binary") { it.sendAuth(it.proof, binary = true) }
    @Test fun h_webRefusesLocationFirst() = refusedByWeb("web refuses location before proof") { it.sendLocation() }

    @Test fun i_nativeRefusesWrongProof() {
        val peer = connect("native refuses wrong web proof", "offerer", "direct", webProof = "wrong")
        peer.pumpUntil(30) { peer.refused }
        assertTrue("wrong proof accepted", !peer.authenticated)
        peer.finish("refused by native")
    }

    @Test fun j_expiredRelayCredential() {
        val peer = connect("expired relay credential", "offerer", "relay-expired", authenticate = false)
        val opened = peer.pumpFor(25) { peer.open }
        peer.finish(if (opened) "OPENED" else "no channel; native state ${peer.state}, relay candidates ${peer.candidateCount}, error codes ${peer.errors.distinct()}")
        assertTrue(!opened)
    }

    /** Observation only: a default browser hides its address behind a .local name. */
    @Test fun k_mdnsObservation() {
        val peer = connect("direct, browser hides address (mDNS)", "offerer", "direct", browser = "chromium-mdns", authenticate = false)
        val opened = peer.pumpFor(40) { peer.open }
        peer.finish(if (opened) "opened" else "no channel; native state ${peer.state}")
    }

    @Test fun l_emptyCandidate() {
        val peer = connect("empty candidate", "offerer", "direct", authenticate = false)
        peer.pumpUntil(30) { peer.open }
        val result = CompletableFuture<String>()
        peer.connection.addIceCandidate(IceCandidate("0", 0, ""), object : AddIceObserver {
            override fun onAddSuccess() { result.complete("accepted") }
            override fun onAddFailure(message: String?) { result.complete("error") }
        })
        peer.finish("empty candidate string: ${runCatching { result.get(5, TimeUnit.SECONDS) }.getOrElse { it.javaClass.simpleName }}")
    }

    private fun exchange(name: String, webRole: String, transport: String, browser: String = "chromium") {
        val peer = connect(name, webRole, transport, browser)
        peer.pumpUntil(45) { peer.authenticated && peer.webText().contains("Encrypted peer channel active") }
        peer.sendLocation()
        peer.pumpUntil(10) { peer.webText().contains("0.500000, -30.250000") }
        call("/spike/share", JSONObject().put("connectionId", peer.id))
        peer.pumpUntil(15) { peer.location != null }
        assertEquals(1.25, peer.location!!.getDouble("latitude"), 0.0)
        assertEquals(-31.5, peer.location!!.getDouble("longitude"), 0.0)
        peer.finish("proof accepted both ways, synthetic location both ways, label=${peer.channel!!.label()}", close = true)
    }

    private fun refusedByWeb(name: String, first: (Peer) -> Unit) {
        val peer = connect(name, "answerer", "direct", authenticate = false)
        peer.pumpUntil(30) { peer.open }
        first(peer)
        peer.pumpUntil(15) { peer.webText().contains("received invalid data") }
        peer.pumpUntil(15) { peer.closed }
        peer.finish("refused by web, channel closed")
    }

    private fun connect(
        name: String, webRole: String, transport: String, browser: String = "chromium",
        webProof: String = "good", authenticate: Boolean = true,
    ): Peer {
        val id = call("/spike/scenario", JSONObject().put("name", name).put("webRole", webRole)
            .put("transport", transport).put("browser", browser).put("webProof", webProof)).getString("connectionId")
        return Peer(id, authenticate).also { peer = it; it.start() }
    }

    private fun call(path: String, body: JSONObject?, actor: String? = null): JSONObject {
        val request = URL(base + path).openConnection() as HttpURLConnection
        request.connectTimeout = 10_000
        request.readTimeout = 60_000
        actor?.let { request.setRequestProperty("x-spike-actor", "native:$it") }
        if (body != null) {
            request.doOutput = true
            request.setRequestProperty("content-type", "application/json")
            request.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val ok = request.responseCode == 200
        val text = (if (ok) request.inputStream else request.errorStream).bufferedReader().readText()
        check(ok) { "$path ${request.responseCode} $text" }
        return JSONObject(text)
    }

    private inner class Peer(val id: String, val authenticate: Boolean) : PeerConnection.Observer, DataChannel.Observer {
        lateinit var connection: PeerConnection
        lateinit var session: JSONObject
        val proof: String get() = session.getString("participantProof")
        @Volatile var channel: DataChannel? = null
        @Volatile var open = false
        @Volatile var closed = false
        @Volatile var authenticated = false
        @Volatile var refused = false
        @Volatile var location: JSONObject? = null
        @Volatile var state = "new"
        @Volatile var candidateCount = 0
        val errors = ConcurrentLinkedQueue<Int>()
        private val outgoing = ConcurrentLinkedQueue<Pair<String, JSONObject>>()
        private val waiting = mutableListOf<IceCandidate>()
        private var after = 0
        private var finished = false

        fun start() {
            call("/location/consent", JSONObject().put("connectionId", id).put("consent", true), id)
            val deadline = System.nanoTime() + 20_000_000_000
            while (true) {
                val value = call("/location/session?connectionId=$id&after=0", null, id).optJSONObject("session")
                if (value != null) { session = value; break }
                check(System.nanoTime() < deadline) { "no session" }
                Thread.sleep(200)
            }
            val servers = session.optJSONArray("iceServers")
            val list = (0 until (servers?.length() ?: 0)).map { index ->
                val server = servers!!.getJSONObject(index)
                val urls = server.getJSONArray("urls")
                PeerConnection.IceServer.builder((0 until urls.length()).map(urls::getString))
                    .setUsername(server.getString("username")).setPassword(server.getString("credential")).createIceServer()
            }
            val configuration = PeerConnection.RTCConfiguration(list).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                if (session.optString("iceTransportPolicy") == "relay") iceTransportsType = PeerConnection.IceTransportsType.RELAY
            }
            connection = factory.createPeerConnection(configuration, this)!!
            if (session.getString("role") == "offerer") {
                wire(connection.createDataChannel("exact-location", DataChannel.Init().apply { ordered = true }))
                describe(offer = true)
            }
        }

        private fun describe(offer: Boolean) {
            val created = sdp { if (offer) connection.createOffer(it, MediaConstraints()) else connection.createAnswer(it, MediaConstraints()) }!!
            sdp { connection.setLocalDescription(it, created) }
            outgoing += "description" to JSONObject().put("type", created.type.canonicalForm()).put("sdp", created.description)
        }

        private fun wire(value: DataChannel) {
            channel = value
            value.registerObserver(this)
            if (value.state() == DataChannel.State.OPEN) opened()
        }

        @Synchronized private fun opened() {
            if (open) return
            open = true
            if (authenticate) sendAuth(proof)
        }

        fun sendAuth(value: String, binary: Boolean = false) =
            send(JSONObject().put("kind", "auth").put("proof", value).toString(), binary)

        fun sendLocation() = send(JSONObject().put("kind", "location").put("latitude", 0.5).put("longitude", -30.25)
            .put("capturedAt", Instant.now().toString()).toString())

        private fun send(text: String, binary: Boolean = false) =
            check(channel!!.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), binary)))

        /** One round of what the web client's half-second poll does. */
        private fun pump() {
            while (true) {
                val (kind, payload) = outgoing.poll() ?: break
                call("/location/signal", JSONObject().put("connectionId", id).put("sessionId", session.getString("id"))
                    .put("kind", kind).put("payload", payload), id)
            }
            val signals = call("/location/session?connectionId=$id&after=$after", null, id).getJSONObject("session").getJSONArray("signals")
            for (index in 0 until signals.length()) {
                val signal = signals.getJSONObject(index)
                val payload = signal.getJSONObject("payload")
                when (signal.getString("kind")) {
                    "description" -> {
                        val type = SessionDescription.Type.fromCanonicalForm(payload.getString("type"))
                        sdp { connection.setRemoteDescription(it, SessionDescription(type, payload.getString("sdp"))) }
                        waiting.forEach(connection::addIceCandidate)
                        waiting.clear()
                        if (type == SessionDescription.Type.OFFER) describe(offer = false)
                    }
                    "candidate" -> if (payload.getString("candidate").isNotEmpty()) {
                        val candidate = IceCandidate(payload.optString("sdpMid"), payload.optInt("sdpMLineIndex"), payload.getString("candidate"))
                        if (connection.remoteDescription == null) waiting += candidate else connection.addIceCandidate(candidate)
                    }
                }
                after = maxOf(after, signal.getInt("sequence"))
            }
        }

        fun pumpFor(seconds: Long, done: () -> Boolean): Boolean {
            val deadline = System.nanoTime() + seconds * 1_000_000_000
            while (System.nanoTime() < deadline) {
                if (done()) return true
                pump()
                Thread.sleep(250)
            }
            return done()
        }

        fun pumpUntil(seconds: Long, done: () -> Boolean) {
            if (pumpFor(seconds, done)) return
            finish("FAILED: state=$state open=$open authenticated=$authenticated")
            throw AssertionError("timed out: state=$state open=$open authenticated=$authenticated")
        }

        fun webText(): String = call("/spike/web", JSONObject().put("connectionId", id)).getString("text")

        fun finish(outcome: String, close: Boolean = false) {
            if (finished) return
            finished = true
            call("/spike/finish", JSONObject().put("connectionId", id).put("platform", "android").put("outcome", outcome))
            if (close) close()
        }

        fun close() { if (::connection.isInitialized) runCatching { connection.close() } }

        override fun onMessage(buffer: DataChannel.Buffer) {
            val bytes = ByteArray(buffer.data.remaining()).also(buffer.data::get)
            val message = if (buffer.binary || bytes.size > 2_048) null else runCatching { JSONObject(String(bytes)) }.getOrNull()
            when {
                message?.optString("kind") == "auth" && message.optString("proof") == session.getString("expectedPeerProof") -> authenticated = true
                message?.optString("kind") == "location" && authenticated -> location = message
                else -> refused = true
            }
        }
        override fun onStateChange() {
            when (channel?.state()) {
                DataChannel.State.OPEN -> opened()
                DataChannel.State.CLOSED, DataChannel.State.CLOSING -> closed = true
                else -> Unit
            }
        }
        override fun onBufferedAmountChange(previous: Long) = Unit
        override fun onDataChannel(value: DataChannel) = wire(value)
        override fun onIceCandidate(candidate: IceCandidate) {
            candidateCount++
            outgoing += "candidate" to JSONObject().put("candidate", candidate.sdp).put("sdpMid", candidate.sdpMid)
                .put("sdpMLineIndex", candidate.sdpMLineIndex).put("usernameFragment", JSONObject.NULL)
        }
        override fun onIceCandidateError(event: livekit.org.webrtc.IceCandidateErrorEvent) { errors += event.errorCode }
        override fun onIceGatheringChange(value: PeerConnection.IceGatheringState) {
            if (value == PeerConnection.IceGatheringState.COMPLETE) outgoing += "end-of-candidates" to JSONObject()
        }
        override fun onConnectionChange(value: PeerConnection.PeerConnectionState) { state = value.name.lowercase() }
        override fun onSignalingChange(value: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(value: PeerConnection.IceConnectionState?) = Unit
        override fun onIceConnectionReceivingChange(value: Boolean) = Unit
        override fun onIceCandidatesRemoved(value: Array<out IceCandidate>?) = Unit
        override fun onAddStream(value: MediaStream?) = Unit
        override fun onRemoveStream(value: MediaStream?) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private fun sdp(run: (SdpObserver) -> Unit): SessionDescription? {
        val result = CompletableFuture<SessionDescription?>()
        run(object : SdpObserver {
            override fun onCreateSuccess(value: SessionDescription) { result.complete(value) }
            override fun onSetSuccess() { result.complete(null) }
            override fun onCreateFailure(message: String?) { result.completeExceptionally(IllegalStateException(message)) }
            override fun onSetFailure(message: String?) { result.completeExceptionally(IllegalStateException(message)) }
        })
        return result.get(15, TimeUnit.SECONDS)
    }

    companion object {
        private val factory by lazy {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
                .builder(InstrumentationRegistry.getInstrumentation().targetContext.applicationContext)
                .createInitializationOptions())
            // The monitor needs ACCESS_NETWORK_STATE, which src/debug adds for this spike.
            val monitor = InstrumentationRegistry.getArguments().getString("networkMonitor") != "off"
            PeerConnectionFactory.builder()
                .setOptions(PeerConnectionFactory.Options().apply { disableNetworkMonitor = !monitor })
                .createPeerConnectionFactory()
        }
    }
}
