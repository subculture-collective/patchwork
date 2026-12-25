package org.example.patchwork.shell

import android.content.ContentResolver
import android.content.res.Configuration
import android.net.Uri
import android.os.LocaleList
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentLinkedQueue
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.example.patchwork.shell.attachments.*
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.organizations.*
import org.example.patchwork.shell.stewardship.StewardedResource
import org.example.patchwork.shell.verification.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Applying, renewing, appealing and asking for an exact address, on the responses the server's tests check. */
class VerificationJourneyTest {
    @get:Rule val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val server = MockWebServer()
    private val steward = "did:plc:fictionalsteward"
    private val library = fixture("organization-created").getJSONObject("organization").getString("id")
    private val pantry = "at://$steward/app.patchwork.directory.resource/fictional-pantry"
    private val file = "00000008-1111-4111-8111-111111111111"
    private val inbox = PhotoInbox.of(context)
    private val street = "1 Fictional Canary Way"

    @After fun stop() {
        inbox.clear()
        server.shutdown()
    }

    private fun fixture(name: String) = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets.open("$name.json")
        .bufferedReader().use { it.readText() })
    private fun tag(name: String) = compose.onNodeWithTag("verification.$name")
    private fun press(name: String) = tag(name).performScrollTo().performClick()
    private fun type(name: String, text: String) = tag(name).performScrollTo().performTextReplacement(text)
    private fun text(id: Int) = context.getString(id)
    private fun awaitNotice(id: Int) = compose.waitUntil(10_000) {
        compose.onAllNodes(hasTestTag("verification.notice") and hasText(text(id))).fetchSemanticsNodes().isNotEmpty()
    }

    /** Text files the app could have written that hold the address. */
    private fun filesWithAddress(): List<File> = listOfNotNull(context.dataDir, context.externalCacheDir, context.getExternalFilesDir(null))
        .flatMap { it.walk().filter { file -> file.isFile && file.length() < 1_000_000 }.toList() }
        .filter { file -> runCatching { file.readText(Charsets.ISO_8859_1).contains("Fictional Canary") }.getOrDefault(false) }

    private val nothing = object : VerificationActions {
        override fun reload() = Unit
        override fun edit(draft: ApplicationDraft) = Unit
        override fun apply() = Unit
        override fun renew(item: Application) = Unit
        override fun startAppeal(item: Application?) = Unit
        override fun editAppeal(reason: String) = Unit
        override fun appeal() = Unit
        override fun chooseAddressScope(scope: Scope) = Unit
        override fun editAddress(address: ExactAddress) = Unit
        override fun requestAddress() = Unit
    }

    private fun application(id: String, status: String, subject: Subject? = Subject.VOLUNTEER, ref: String = steward) =
        Application(id, subject, if (subject == Subject.VOLUNTEER) "" else library, ref, status, "2026-12-01T12:00:00.000Z",
            if (status == "approved" || status == "expired") "2027-12-01T12:00:00.000Z" else "")
    private val organization = MyOrganization(library, OrganizationProfileInfo("Fictional Tool Library", "", "", "", "", ""), "steward")
    private val listings = mapOf(library to listOf(StewardedResource(pantry, "Fictional Pantry", true, "active", steward)))

    private fun panel(state: () -> VerificationState, actions: VerificationActions = nothing) = compose.setContent {
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { VerificationPanel(state(), steward, emptyList(), false, actions) {} }
        }
    }

    @Test fun applyRenewAppealAndRequestAnAddress() {
        val sent = ConcurrentLinkedQueue<Pair<String, JSONObject>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath.removePrefix("/api")
                if (request.method == "POST") sent += path to JSONObject(request.body.readUtf8())
                val (name, status) = when (path) {
                    "/verification/mine" -> "verification-mine" to 200
                    "/verification/applications" -> "verification-application-submitted" to 201
                    "/verification/appeals" -> "verification-appeal-submitted" to 201
                    "/verification/exact-address/requests" -> "verification-address-requested" to 201
                    "/organizations/mine" -> "organization-mine" to 200
                    "/organizations/resources" -> "stewardship-resources" to 200
                    "/attachments" -> "attachment-list" to 200
                    else -> return MockResponse().setResponseCode(404)
                }
                val body = fixture(name)
                if (name == "organization-mine") body.getJSONArray("organizations").getJSONObject(1).getJSONObject("membership").put("role", "steward")
                return MockResponse().setResponseCode(status).setBody(body.toString())
            }
        }
        val member = Member(steward, MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, {}))
        var open by mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalViewModelStoreOwner provides member) {
                    if (open) Column(Modifier.verticalScroll(rememberScrollState())) { VerificationScreen(member) }
                }
            }
        }
        val denied = "00000000-0000-4000-8000-000000000003"
        val approved = "00000000-0000-4000-8000-000000000002"
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("verification.submit").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("attachments.open.$file").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("verification.loading").fetchSemanticsNodes().isEmpty() }

        // Only evidence is listed here, and it can come from the camera too.
        compose.onNodeWithText("fictional-schedule.pdf").assertDoesNotExist()
        for (name in listOf("takePhoto", "pickImage", "pickPdf")) compose.onNodeWithTag("attachments.$name").assertExists()

        tag("submit").assertIsNotEnabled()
        type("label", "Fictional card")
        press("file")
        tag("file.$file").performClick()
        press("submit")
        awaitNotice(R.string.verification_submitted)
        // The applications are read again after an answer, and Renew does nothing until they are here.
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("verification.loading").fetchSemanticsNodes().isEmpty() }
        sent.last().second.let {
            assertEquals("volunteer", it.getString("subjectType"))
            assertEquals(file, it.getJSONArray("evidence").getJSONObject(0).getString("attachmentId"))
        }

        press("renew.$approved")
        tag("renewing").assertExists()
        type("label", "Fictional letter")
        press("submit")
        compose.waitUntil(10_000) { sent.size == 2 }
        assertEquals(pantry, sent.last().second.getString("resourceUri"))
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("verification.loading").fetchSemanticsNodes().isEmpty() }

        press("appeal.$denied")
        tag("appealSubmit").performScrollTo().assertIsNotEnabled()
        type("appealReason", "The fictional record is complete.")
        press("appealSubmit")
        awaitNotice(R.string.verification_appeal_submitted)
        assertEquals(denied, sent.last().second.getString("applicationId"))
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("verification.loading").fetchSemanticsNodes().isEmpty() }

        // The warning is there before any field for the address is.
        tag("address.warning").assertExists()
        tag("address.street").assertDoesNotExist()
        press("address.organization")
        tag("address.organization.$library").performClick()
        press("address.listing")
        tag("address.listing.$pantry").performClick()
        type("address.street", street)
        type("address.latitude", "41.5")
        tag("address.submit").assertIsNotEnabled()
        type("address.longitude", "-87.5")
        press("address.confidential")
        assertEquals("nothing is sent before the button is pressed", 3, sent.size)

        // Leaving the screen forgets the address.
        compose.runOnIdle { open = false }
        compose.waitForIdle()
        compose.runOnIdle { open = true }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("verification.address.street").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("verification.loading").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText(street).assertDoesNotExist()
        type("address.street", street)
        type("address.latitude", "41.5")
        type("address.longitude", "-87.5")
        press("address.submit")
        awaitNotice(R.string.verification_address_quarantined)
        assertEquals(street, sent.last().second.getString("streetAddress"))
        compose.onNodeWithText(street).assertDoesNotExist()
        assertEquals(emptyList<File>(), filesWithAddress())

        // Signing out clears it all.
        compose.runOnIdle { open = false; member.viewModelStore.clear() }
    }

    @Test fun everyStatusReadsDifferentlyAndAllowsOnlyItsOwnActions() {
        val statuses = listOf("pending", "under-review", "approved", "denied", "revoked", "expired", "paused")
        // Each is for another listing, so no open application stands in the way of a renewal.
        val record = VerificationRecord(statuses.map { application(it, it, Subject.RESOURCE, "$pantry-$it") } + application("robot", "approved", null),
            listOf(Appeal("denied", "denied", "The fictional record is incomplete."), Appeal("revoked", "under-review", "")),
            listOf(AddressRequest("a", library, pantry, "rejected", "The fictional sign differs.", ""),
                AddressRequest("b", library, pantry, "approved", "", "2027-12-01T12:00:00.000Z"),
                AddressRequest("c", library, pantry, "paused", "", "")))
        var state by mutableStateOf(VerificationState(record, listOf(organization), listings))
        panel({ state })
        val labels = statuses.map { tag("status.$it").performScrollTo().fetchSemanticsNode().config[SemanticsProperties.Text].joinToString { line -> line.text } }
        assertEquals(statuses.size, labels.toSet().size)
        tag("status.paused").assertTextEquals(text(R.string.verification_status_unknown))
        for (id in statuses) {
            if (id in setOf("approved", "expired")) tag("renew.$id").assertExists() else tag("renew.$id").assertDoesNotExist()
            // The revoked one has an open appeal already.
            if (id in setOf("denied", "expired")) tag("appeal.$id").assertExists() else tag("appeal.$id").assertDoesNotExist()
            if (id in setOf("approved", "expired")) tag("expires.$id").assertExists() else tag("expires.$id").assertDoesNotExist()
        }
        compose.onNodeWithText(text(R.string.verification_subject_unknown)).assertExists()
        tag("renew.robot").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.verification_reason, "The fictional record is incomplete.")).assertExists()
        compose.onNodeWithText(context.getString(R.string.verification_reason, "The fictional sign differs.")).assertExists()
        tag("address.status.c").assertTextEquals(text(R.string.verification_status_unknown))

        compose.runOnIdle { state = state.copy(busy = true) }
        for (name in listOf("renew.approved", "appeal.denied", "subject", "submit")) tag(name).performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { state = VerificationState(busy = true) }
        tag("loading").assertExists()
        tag("none").assertDoesNotExist()
        compose.runOnIdle { state = VerificationState(loadFailure = R.string.member_offline) }
        tag("retry").assertIsEnabled()
        tag("submit").assertDoesNotExist()
        compose.runOnIdle { state = VerificationState(VerificationRecord(emptyList(), emptyList(), emptyList())) }
        tag("none").assertExists()
        // Without an organization, only the member's own identity can be verified.
        tag("address.noOrganization").assertExists()
        tag("address.street").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(draft = ApplicationDraft(Subject.ORGANIZATION, label = "Fictional")) }
        tag("scope.noOrganization").assertTextEquals(text(R.string.verification_needs_admin))
        tag("submit").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            state = state.copy(organizations = listOf(organization), resources = mapOf(library to emptyList()),
                draft = ApplicationDraft(Subject.RESOURCE, Scope(library), "Fictional"))
        }
        tag("scope.noListing").assertExists()
        tag("submit").performScrollTo().assertIsNotEnabled()
    }

    @Test fun onlyTheCameraAppCanReachTheOnePhotoItWasAskedFor() {
        val folder = File(context.noBackupFilesDir, "camera")
        val provider = context.packageManager.resolveContentProvider("${context.packageName}.photos", 0)!!
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
        fun address(name: String) = Uri.parse("${ContentResolver.SCHEME_CONTENT}://${context.packageName}.photos/$name")
        fun write(name: String) = context.contentResolver.openOutputStream(address(name))!!.use { it.write("\u00ff\u00d8\u00ff\u00d9".toByteArray(Charsets.ISO_8859_1)) }
        inbox.clear()
        for (name in listOf("photo.jpg", "%2E%2E%2Fphoto.jpg", "camera/photo.jpg")) {
            assertThrows(FileNotFoundException::class.java) { write(name) }
        }
        val name = inbox.open()
        write(name)
        assertEquals(listOf(name), folder.list()!!.toList())
        assertEquals("image/jpeg", inbox.take().type)
        assertFalse(folder.exists())
        assertThrows(FileNotFoundException::class.java) { write(name) }
        inbox.clear()
    }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        val record = VerificationRecord(listOf(application("1", "expired"), application("2", "approved", Subject.RESOURCE, pantry)), emptyList(),
            listOf(AddressRequest("a", library, pantry, "quarantined", "Motivo ficticio", "")))
        val state = VerificationState(record, listOf(organization), listings, ApplicationDraft(Subject.RESOURCE, Scope(library, pantry), "Carta ficticia"),
            appealing = "1", appealReason = "Ficticio", addressScope = Scope(library, pantry), address = ExactAddress("Calle Ficticia 1", "41.5", "-87.5"),
            notice = R.string.verification_address_quarantined)
        val files = object : AttachmentsActions {
            override fun reload() = Unit
            override fun upload() = Unit
            override fun dropUpload() = Unit
            override fun open(file: Attachment) = Unit
            override fun page(index: Int) = Unit
            override fun closeFile() = Unit
            override fun delete(file: Attachment) = Unit
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) {
                            VerificationPanel(state, steward, emptyList(), false, nothing) {
                                AttachmentsPanel(AttachmentsState(emptyList(), limit = null), files, true, {}, {}, {})
                            }
                        }
                    }
                }
            }
        }
        for (name in listOf("notice", "status.1", "renew.1", "appealReason", "appealSubmit", "appealCancel", "renew.2", "subject",
            "scope.organization", "scope.listing", "label", "issuer", "file", "notes", "submit", "address.warning", "address.organization",
            "address.listing", "address.street", "address.latitude", "address.longitude", "address.confidential", "address.submit",
            "address.status.a")) tag(name).performScrollTo().assertIsDisplayed()
        for (name in listOf("takePhoto", "pickImage", "pickPdf")) compose.onNodeWithTag("attachments.$name").performScrollTo().assertIsDisplayed()
        tag("address.submit").assertIsEnabled()
        compose.onNodeWithText(spanish.getString(R.string.verification_address_public)).assertExists()
    }
}
