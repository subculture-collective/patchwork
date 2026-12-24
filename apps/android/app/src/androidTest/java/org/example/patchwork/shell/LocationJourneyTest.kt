package org.example.patchwork.shell

import android.Manifest
import android.content.res.Configuration
import android.os.LocaleList
import android.os.Process
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import livekit.org.webrtc.PeerConnection
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.inbox.inboxScreen
import org.example.patchwork.shell.location.*
import org.example.patchwork.shell.member.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Sharing an exact location, answered from the shared wire fixtures. No test here reaches a relay. */
class LocationJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val connection = "81111111-1111-4111-8111-111111111111"
    // Values that must stay in memory, easy to look for elsewhere.
    private val ownProof = "canary-own-proof".padEnd(43, '0')
    private val peerProof = "canary-peer-proof".padEnd(43, '0')
    private val credential = "canary-credential"
    private val sdp = "v=0\r\ns=canary-description\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int) = instrumentation.targetContext.getString(id)
    private fun json(body: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(body.toString())

    @Volatile private var relay = true
    private val changes = CopyOnWriteArrayList<Pair<String, String>>()
    private fun changes(path: String) = changes.filter { it.first == "/api/location/$path" }.map { JSONObject(it.second) }
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                if (request.method == "POST") changes += path to request.body.readUtf8()
                return when {
                    path == "/api/location/consent" && !relay -> fixture("location-refusals").getJSONObject("relayUnavailable").let {
                        json(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
                    }
                    path == "/api/location/consent" || path.startsWith("/api/location/session") ->
                        json(fixture("location-session-relay").apply {
                            getJSONObject("session").put("participantProof", ownProof).put("expectedPeerProof", peerProof)
                                .getJSONArray("iceServers").getJSONObject(0).put("credential", credential)
                        })
                    path.startsWith("/api/location/") -> json(JSONObject())
                    path == "/api/coordination/mine" -> json(fixture("inbox-mine"))
                    path == "/api/outcomes/mine" -> json(JSONObject().put("feedback", org.json.JSONArray()))
                    path.startsWith("/api/inbox") -> json(fixture("inbox"))
                    path.startsWith("/api/identity/handles") -> json(JSONObject().put("handles",
                        JSONObject().put("did:plc:fictionalhelper", "helper.example.test")))
                    path.startsWith("/api/query/aid-post") -> json(fixture("coordination-post"))
                    else -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
            }
        }
        start()
    }
    private val member = Member("did:plc:fictionalowner", MemberApi(
        server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {}))

    /** Stands in for the connection to the other person. */
    private class StandIn(val events: PeerEvents) : LocationPeer {
        val said = CopyOnWriteArrayList<String>()
        @Volatile var closed = false
        override fun accept(description: Description) {}
        override fun add(candidate: Candidate) {}
        override fun send(text: String) { said += text }
        override fun close() { closed = true }
    }
    private val peers = CopyOnWriteArrayList<StandIn>()

    /** Stands in for the phone's position. Used on the main thread only. */
    private class Positions : PositionSource {
        var allowed = Precision.EXACT
        var listening = 0
        val listeners = mutableListOf<(Position) -> Unit>()
        override fun allowed() = allowed
        override fun listen(found: (Position) -> Unit, off: () -> Unit): () -> Unit {
            listeners += found
            listening++
            return { listening-- }
        }
        /** In the open sea. Also reaches listeners that were taken away, as a late answer would. */
        fun find() {
            val now = SystemClock.elapsedRealtime()
            listeners.toList().forEach { it(Position(12.3456789, -98.7654321, 8.2f, now, 1_798_113_600_000)) }
        }
    }
    private val positions = Positions()
    private val model = LocationViewModel({ _, _, events -> StandIn(events).also { peers += it } }, positions) {
        LocationApi(member.api, it)
    }
    private fun locations() = peers.single().said.map(::JSONObject).filter { it.getString("kind") == "location" }
    /** A position is only sent when it is younger than the press, so the phone finds one a moment later. */
    private fun find() = await {
        compose.runOnUiThread { positions.find() }
        locations().isNotEmpty()
    }

    @After fun stop() {
        compose.runOnUiThread {
            model.close()
            member.viewModelStore.clear()
        }
        server.shutdown()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(what: () -> Boolean) = compose.waitUntil(10_000, what)
    private fun awaitTag(tag: String) = await { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitText(text: String) = await { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    private fun click(tag: String) = node(tag).performScrollTo().performClick()
    private fun onPeer(act: PeerEvents.() -> Unit) = compose.runOnUiThread { peers.single().events.act() }
    private val secure get() = compose.runOnUiThread {
        compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }
    /** The other person's side opens the channel and proves itself. */
    private fun confirm() {
        await { peers.isNotEmpty() }
        onPeer {
            described(Description(true, sdp))
            found(Candidate("candidate:1 1 udp 1 192.0.2.7 4000 typ relay canary-candidate", "0", 0, null))
            opened()
            said(JSONObject().put("kind", "auth").put("proof", peerProof).toString())
        }
        awaitTag("location.share")
    }

    @Test fun withoutARelayTheScreenSaysSoAndNothingConnects() {
        relay = false
        compose.setContent {
            var open by remember { mutableStateOf<MemberScreen?>(null) }
            CompositionLocalProvider(LocalMemberLinks provides MemberLinks(openPost = {})) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        MemberArea(member, true, listOf(inboxScreen), open, { open = it }) {}
                    }
                }
            }
        }
        click("member.inbox")
        awaitTag("inbox.connection")
        click("inbox.connection")
        awaitTag("inbox.location")
        click("inbox.location")
        awaitTag("location.start")
        node("location.with").assertTextContains("@helper.example.test", substring = true)
        assertTrue(secure)
        // Opening the screen agrees to nothing.
        compose.runOnIdle { assertTrue(changes("consent").isEmpty()) }
        click("location.start")
        awaitText(text(R.string.location_unavailable))
        node("location.start").assertDoesNotExist()
        node("location.stop").assertDoesNotExist()
        assertTrue(changes("consent").single().getBoolean("consent"))
        click("location.back")
        awaitTag("inbox.location")
        assertFalse(secure)
    }

    @Test fun sendingStartsByItsOwnPressAndStopLeavesNothingBehind() {
        compose.runOnUiThread { model.open(LocationTarget(connection, "@helper.example.test")) }
        // Asking Android itself to save would count as leaving the app, which ends the session.
        val saving = SaveableStateRegistry(null) { true }
        compose.setContent {
            CompositionLocalProvider(LocalSaveableStateRegistry provides saving) {
                MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { LocationScreen(model) } }
            }
        }
        click("location.start")
        confirm()
        await { changes("signal").size == 2 }
        assertEquals(ownProof, JSONObject(peers.single().said.single()).getString("proof"))
        // Agreeing to the connection sends nothing, and the screen says beforehand what the button does and for whom.
        node("location.about").assertTextContains("@helper.example.test", substring = true)
        compose.runOnIdle { assertEquals(0, positions.listeners.size) }
        click("location.share")
        awaitText(text(R.string.location_looking))
        find()
        assertEquals(setOf("kind", "latitude", "longitude", "capturedAt"), locations().single().keys().asSequence().toSet())
        assertEquals(12.3456789, locations().single().getDouble("latitude"), 0.0)
        awaitTag("location.sent")
        node("location.stopSharing").assertExists()
        onPeer { said("""{"kind":"location","latitude":1.25,"longitude":-31.5,"capturedAt":"2026-12-24T12:00:00.000Z"}""") }
        awaitTag("location.received")

        // While everything is held: not in what Android would save, and not in a file.
        val session = fixture("location-session-relay").getJSONObject("session").getString("id")
        val secrets = listOf("canary", session, "12.34567", "98.76543", "-31.5")
        val kept = compose.runOnIdle { saving.performSave() }.toString()
        for (secret in secrets) assertFalse("$secret in the saved state", secret in kept)
        instrumentation.targetContext.dataDir.walk().filter { it.isFile && it.canRead() }.forEach { file ->
            val content = file.readBytes().toString(Charsets.ISO_8859_1)
            for (secret in secrets.take(4)) assertFalse("$secret in ${file.name}", secret in content)
        }

        click("location.stop")
        awaitText(text(R.string.location_ended_stopped))
        node("location.received").assertDoesNotExist()
        node("location.left").assertDoesNotExist()
        node("location.sent").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, positions.listening)
            positions.find()
            assertEquals(1, locations().size)
        }
        assertTrue(peers.single().closed)
        await { changes("revoke").size == 1 }
        assertEquals(connection, changes("revoke").single().getString("connectionId"))
        assertEquals(1, changes("consent").size)
    }

    @Test fun theApproximatePermissionSendsNothingAndSaysWhy() {
        positions.allowed = Precision.NONE
        val asked = CopyOnWriteArrayList<List<String>>()
        // The phone's question, answered with "approximate".
        val phone = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    asked += (input as Array<*>).map { it.toString() }
                    positions.allowed = Precision.APPROXIMATE
                    dispatchResult(requestCode, mapOf(Manifest.permission.ACCESS_COARSE_LOCATION to true,
                        Manifest.permission.ACCESS_FINE_LOCATION to false))
                }
            }
        }
        compose.runOnUiThread { model.open(LocationTarget(connection, "@helper.example.test")) }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides phone) {
                MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { LocationScreen(model) } }
            }
        }
        click("location.start")
        confirm()
        // Neither opening the screen nor the confirmed connection asks.
        assertTrue(asked.isEmpty())
        click("location.share")
        awaitText(text(R.string.location_trouble_approximate))
        assertEquals(listOf(listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)), asked)
        node("location.settings").assertExists()
        node("location.share").assertExists()
        node("location.stop").assertExists()
        compose.runOnIdle {
            assertTrue(positions.listeners.isEmpty())
            assertTrue(locations().isEmpty())
            assertFalse(peers.single().closed)
        }
    }

    @Test fun goingToTheBackgroundEndsItAndComingBackStartsNothing() {
        val context = instrumentation.targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        compose.runOnUiThread { model.open(LocationTarget(connection, "@helper.example.test")) }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f),
                // The translated context hides the activity that asks for the permission.
                LocalActivityResultRegistryOwner provides compose.activity) {
                MaterialTheme {
                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) { LocationScreen(model) }
                    }
                }
            }
        }
        node("location.start").performScrollTo().assertIsDisplayed().performClick()
        confirm()
        for (tag in listOf("location.back", "location.stop", "location.left", "location.share"))
            node(tag).performScrollTo().assertIsDisplayed()
        click("location.share")
        awaitTag("location.stopSharing")
        find()
        awaitTag("location.sent")
        compose.runOnIdle { assertEquals(1, positions.listening) }

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertTrue(peers.single().closed)
        instrumentation.runOnMainSync {
            assertEquals(0, positions.listening)
            positions.find()
        }
        assertEquals(1, locations().size)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitText(spanish.getString(R.string.location_ended_left))
        node("location.start").performScrollTo().assertIsDisplayed()
        await { changes("revoke").size == 1 }
        compose.runOnIdle {
            assertEquals(1, changes("consent").size)
            assertEquals(1, peers.size)
            assertEquals(1, positions.listeners.size)
            assertEquals(0, positions.listening)
        }
    }

    /** One end of a real connection inside this process. Everything about it happens on the main thread. */
    private class End(offers: Boolean) : PeerEvents {
        lateinit var other: End
        val heard = CopyOnWriteArrayList<String?>()
        @Volatile var open = false
        @Volatile var over = false
        private var ready = false
        private val early = mutableListOf<Candidate>()
        /** The full network addresses of this end. */
        val addresses = CopyOnWriteArrayList<String>()
        // Without a relay, which the app itself never does. Nothing leaves the phone.
        val peer = WebRtcPeer(InstrumentationRegistry.getInstrumentation().targetContext,
            PeerConnection.RTCConfiguration(emptyList()), offers, this)
        private fun take(candidate: Candidate) { if (ready) peer.add(candidate) else early += candidate }
        override fun described(description: Description) = other.peer.accept(description)
        override fun found(candidate: Candidate) {
            addresses += candidate.text.split(' ')[4]
            other.take(candidate)
        }
        override fun gathered() {}
        override fun accepted() {
            ready = true
            early.forEach(peer::add)
        }
        override fun opened() { open = true }
        override fun said(text: String?) { heard += text }
        override fun unexpected() { over = true }
        override fun closed() { over = true }
        override fun lost() { over = true }
        override fun failed() { over = true }
    }

    @Test fun twoRealConnectionsInThisProcessExchangeMessages() {
        lateinit var ends: List<End>
        instrumentation.runOnMainSync {
            ends = listOf(End(true), End(false))
            ends[0].other = ends[1]
            ends[1].other = ends[0]
        }
        try {
            compose.waitUntil(20_000) { ends.all { it.open } }
            instrumentation.runOnMainSync {
                ends[0].peer.send("from the offerer")
                ends[1].peer.send("from the answerer, ñ")
            }
            compose.waitUntil(10_000) { ends.all { it.heard.isNotEmpty() } }
            assertEquals(listOf<String?>("from the answerer, ñ"), ends[0].heard)
            assertEquals(listOf<String?>("from the offerer"), ends[1].heard)
            assertFalse(ends.any { it.over })
            instrumentation.runOnMainSync { ends[0].peer.close() }
            compose.waitUntil(20_000) { ends[1].over }
            assertFalse(ends[0].over)
        } finally { instrumentation.runOnMainSync { ends.forEach { it.peer.close() } } }
        // The library writes to the phone's log and cannot be stopped (#599). It shortens the addresses there, and
        // neither the messages nor the session descriptions may appear.
        val log = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "--pid=${Process.myPid()}"))
            .inputStream.bufferedReader().use { it.readText() }
        val addresses = ends.flatMap { it.addresses }.distinct()
        assertTrue(addresses.isNotEmpty())
        // Everything here is made up, so a failure may show the lines.
        val secrets = addresses + listOf("from the offerer", "from the answerer", "ice-pwd", "a=fingerprint")
        assertEquals(emptyList<String>(), log.lines().filter { line -> secrets.any { it in line } }.take(6))
    }
}
