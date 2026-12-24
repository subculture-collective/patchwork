package org.example.patchwork.shell.verification

import androidx.lifecycle.ViewModelStore
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.example.patchwork.shell.posting.contract
import org.example.patchwork.shell.stewardship.StewardshipApi
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class VerificationTest {
    private val steward = "did:plc:fictionalsteward"
    private val library = contract("organization-created").getJSONObject("organization").getString("id")
    private val pantry = "at://$steward/app.patchwork.directory.resource/fictional-pantry"
    private val street = "1 Fictional Canary Way"
    private val file = "00000008-1111-4111-8111-111111111111"

    /** Each request takes the next answer scripted for it, or else the shared fixture. */
    private val scripted = mutableMapOf<String, ArrayDeque<MockResponse>>()
    private fun body(value: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(value.toString())
    private var role = "steward"
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val name = "${request.method} ${request.requestUrl!!.encodedPath.removePrefix("/api")}"
                scripted[name]?.removeFirstOrNull()?.let { return it }
                return when (name) {
                    "GET /verification/mine" -> body(contract("verification-mine"))
                    "GET /organizations/mine" -> body(contract("organization-mine").apply {
                        getJSONArray("organizations").getJSONObject(1).getJSONObject("membership").put("role", role)
                    })
                    "GET /organizations/resources" -> body(contract("stewardship-resources"))
                    "POST /verification/applications" -> body(contract("verification-application-submitted"), 201)
                    "POST /verification/appeals" -> body(contract("verification-appeal-submitted"), 201)
                    "POST /verification/exact-address/requests" -> body(contract("verification-address-requested"), 201)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }
    private fun next(name: String, response: MockResponse) { scripted.getOrPut(name) { ArrayDeque() }.add(response) }
    private fun refusal(name: String) = contract("verification-refusals").getJSONObject(name).let {
        body(JSONObject().put("error", JSONObject().put("code", it.getString("code")).put("message", street)), it.getInt("status"))
    }
    private fun dropped() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun posts() = requests().filter { it.method == "POST" }
    private val RecordedRequest.key get() = getHeader("Idempotency-Key")
    private val RecordedRequest.json get() = JSONObject(body.readUtf8())

    private var refusals = 0
    private val member = MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, { refusals++ })
    private val api = VerificationApi(member)
    private val model = VerificationViewModel(steward, api, OrganizationsApi(member), StewardshipApi(member),
        CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
    private val state get() = model.state
    private fun application(status: String) = state.record!!.applications.first { it.status == status }
    private fun edit(change: ApplicationDraft.() -> ApplicationDraft) = model.edit(state.draft.change())
    private fun typeAddress(confidential: Boolean = false) {
        model.chooseAddressScope(Scope(library))
        model.chooseAddressScope(Scope(library, pantry))
        model.editAddress(ExactAddress(" $street ", "41,5", "-87.5", confidential))
    }
    /** The member's applications, each with the next of [statuses]. */
    private fun withStatuses(vararg statuses: String) = body(contract("verification-mine").apply {
        statuses.forEachIndexed { index, status -> getJSONArray("applications").getJSONObject(index).put("status", status) }
    })

    @After fun stop() = server.shutdown()

    private fun load() { model.reload(); requests() }

    @Test fun decodesTheSharedAnswerAndLeavesAddressesAndOtherPeoplesRowsBehind() {
        next("GET /verification/mine", body(contract("verification-mine").apply {
            for (rows in listOf("applications", "exactAddressRequests")) {
                val other = JSONObject(getJSONArray(rows).getJSONObject(0).toString()).put("applicantDid", "did:plc:fictionalstranger")
                getJSONArray(rows).put(other)
            }
        }))
        val record = api.mine(steward)
        assertEquals(listOf("pending", "approved", "denied"), record.applications.map { it.status })
        assertEquals(listOf(Subject.VOLUNTEER, Subject.RESOURCE, Subject.VOLUNTEER), record.applications.map { it.subject })
        assertEquals(listOf("", "2027-12-01T12:00:00.000Z", ""), record.applications.map { it.expiresAt })
        assertEquals(listOf("denied" to "The fictional card is still missing."), record.appeals.map { it.status to it.note })
        assertEquals(listOf("quarantined" to "Confidential facilities cannot publish exact addresses.",
            "rejected" to "The fictional sign shows another number."), record.addresses.map { it.status to it.reason })
        val kept = AddressRequest::class.java.declaredFields.map { it.name }
        assertTrue(kept.toString(), kept.none { "street" in it.lowercase() || "itude" in it })
    }

    @Test fun aBrokenAnswerIsAFailureWithoutItsText() {
        next("GET /verification/mine", body(JSONObject().put("applications", street)))
        val failure = assertThrows(MemberFailure::class.java) { api.mine(steward) }
        assertEquals("INVALID_RESPONSE", failure.code)
        assertFalse("$failure ${failure.cause}".contains("Canary"))
    }

    @Test fun anUnknownStatusOrSubjectAllowsNothing() {
        next("GET /verification/mine", body(contract("verification-mine").apply {
            getJSONArray("applications").getJSONObject(0).put("status", "paused").put("subjectType", "robot")
        }))
        load()
        val item = application("paused")
        assertNull(item.subject)
        assertFalse(state.record!!.canAppeal(item))
        assertFalse(state.record!!.canRenew(item))
        model.renew(item)
        model.startAppeal(item)
        model.editAppeal("Fictional")
        model.appeal()
        assertEquals(0, posts().size)
    }

    @Test fun eachSubjectIsSentAsTheWebAppSendsIt() {
        role = "owner"
        load()
        edit { copy(label = " Fictional card ", issuer = " ", notes = "") }
        model.apply()
        val volunteer = posts().single().json
        assertEquals(setOf("subjectType", "evidence"), volunteer.keys().asSequence().toSet())
        val evidence = volunteer.getJSONArray("evidence").getJSONObject(0)
        assertEquals(listOf("identity", "Fictional card"), listOf("kind", "label").map(evidence::getString))
        for (name in listOf("issuer", "issuedAt", "attachmentId", "privateNotes")) assertTrue(name, evidence.has(name) && evidence.isNull(name))
        assertEquals(R.string.verification_submitted, state.notice)
        assertEquals(ApplicationDraft(), state.draft)

        edit { copy(subject = Subject.ORGANIZATION, label = "Fictional registration") }
        model.apply()
        assertEquals("nothing is sent without an organization", 0, posts().size)
        edit { copy(scope = Scope(library)) }
        model.apply()
        posts().single().json.let {
            assertEquals(library, it.getString("organizationId"))
            assertFalse(it.has("resourceUri"))
            assertEquals("organization-registration", it.getJSONArray("evidence").getJSONObject(0).getString("kind"))
        }

        edit { copy(subject = Subject.RESOURCE, label = "Fictional letter", issuer = "Library", attachmentId = file, notes = "Private") }
        assertEquals("another subject starts without an organization", Scope(), state.draft.scope)
        edit { copy(scope = Scope(library)) }
        edit { copy(scope = Scope(library, pantry)) }
        model.apply()
        posts().single().json.let {
            assertEquals(pantry, it.getString("resourceUri"))
            val sent = it.getJSONArray("evidence").getJSONObject(0)
            assertEquals(listOf("service-authorization", "Library", file, "Private"),
                listOf("kind", "issuer", "attachmentId", "privateNotes").map(sent::getString))
        }
        assertEquals(ApplicationDraft(Subject.RESOURCE, Scope(library, pantry)), state.draft)
    }

    @Test fun aRetryUsesTheSameKeyAndAChangedOrRefusedFormANewOne() {
        load()
        edit { copy(label = "Fictional card") }
        next("POST /verification/applications", dropped())
        model.apply()
        assertEquals(R.string.member_offline, state.notice)
        assertEquals("Fictional card", state.draft.label)
        next("POST /verification/applications", MockResponse().setResponseCode(502))
        model.apply()
        next("POST /verification/applications", refusal("applicationOpen"))
        model.apply()
        assertEquals(R.string.verification_application_open, state.notice)
        model.apply()
        val keys = posts().map { it.key }
        assertEquals(4, keys.size)
        assertEquals(1, keys.take(3).toSet().size)
        assertNotEquals(keys[2], keys[3])
        edit { copy(label = "First") }
        next("POST /verification/applications", dropped())
        model.apply()
        edit { copy(label = "Second") }
        model.apply()
        assertEquals(2, posts().map { it.key }.toSet().size)
    }

    @Test fun everyAnswerIsFollowedByAFreshRead() {
        load()
        edit { copy(label = "Fictional card") }
        next("GET /verification/mine", withStatuses("under-review"))
        model.apply()
        assertEquals("under-review", state.record!!.applications[0].status)
        edit { copy(label = "Fictional card") }
        next("POST /verification/applications", refusal("applicationOpen"))
        next("GET /verification/mine", withStatuses("approved"))
        model.apply()
        assertEquals("approved", state.record!!.applications[0].status)
    }

    @Test fun renewalIsANewApplicationForTheSameSubject() {
        load()
        // One application for the volunteer is still open.
        next("GET /verification/mine", withStatuses("pending", "approved", "expired"))
        model.reload()
        assertFalse(state.record!!.canRenew(application("expired")))
        assertTrue(state.record!!.canRenew(application("approved")))
        for (status in listOf("denied", "revoked", "pending")) {
            next("GET /verification/mine", withStatuses("denied", status, "denied"))
            model.reload()
            assertFalse(status, state.record!!.canRenew(state.record!!.applications[1]))
        }
        load()
        edit { copy(label = "Fictional letter") }
        model.renew(application("approved"))
        assertEquals(ApplicationDraft(Subject.RESOURCE, Scope(library, pantry), "Fictional letter"), state.draft)
        assertEquals(application("approved").id, state.renewing)
        requests()
        model.apply()
        assertEquals(pantry, posts().single().json.getString("resourceUri"))
        assertNull(state.renewing)
        model.renew(application("approved"))
        edit { copy(subject = Subject.VOLUNTEER) }
        assertNull(state.renewing)
    }

    @Test fun onlyADecisionAgainstTheMemberCanBeAppealed() {
        load()
        val denied = application("denied")
        for (status in listOf("pending", "approved")) {
            model.startAppeal(application(status))
            model.editAppeal("Fictional")
            model.appeal()
        }
        model.startAppeal(denied)
        model.editAppeal("  ")
        model.appeal()
        assertEquals(0, posts().size)
        model.editAppeal(" The record is complete. ")
        next("POST /verification/appeals", dropped())
        model.appeal()
        model.appeal()
        val (first, second) = posts()
        assertEquals(first.key, second.key)
        assertEquals("The record is complete.", second.json.getString("reason"))
        assertEquals(R.string.verification_appeal_submitted, state.notice)
        assertNull(state.appealing)
        assertEquals("", state.appealReason)
        // Another appeal can follow a denied one, but not an open one.
        assertTrue(state.record!!.canAppeal(denied))
        next("GET /verification/mine", body(contract("verification-mine").apply {
            getJSONArray("appeals").getJSONObject(0).put("status", "under-review")
        }))
        model.startAppeal(denied)
        model.reload()
        assertFalse(state.record!!.canAppeal(denied))
        assertNull(state.appealing)
    }

    @Test fun anExactAddressIsSentOnlyWhenCompleteAndThenForgotten() {
        load()
        typeAddress()
        for ((latitude, longitude) in listOf("" to "-87.5", "91" to "-87.5", "41.5" to "-180.5", "NaN" to "1", "4e1" to "1", "41.5" to "west")) {
            model.editAddress(ExactAddress(street, latitude, longitude))
            model.requestAddress()
        }
        model.editAddress(ExactAddress(" ", "41.5", "-87.5"))
        model.requestAddress()
        assertEquals(0, posts().size)
        typeAddress(confidential = true)
        next("POST /verification/exact-address/requests", dropped())
        model.requestAddress()
        assertEquals("a lost answer keeps the form for a retry", " $street ", state.address.street)
        model.requestAddress()
        val (first, second) = posts()
        assertEquals(first.key, second.key)
        second.json.let {
            assertEquals(setOf("organizationId", "resourceUri", "streetAddress", "latitude", "longitude", "confidentialFacility"),
                it.keys().asSequence().toSet())
            assertEquals(listOf(library, pantry, street), listOf("organizationId", "resourceUri", "streetAddress").map(it::getString))
            assertEquals(41.5, it.getDouble("latitude"), 0.0)
            assertEquals(-87.5, it.getDouble("longitude"), 0.0)
            assertTrue(it.getBoolean("confidentialFacility"))
        }
        assertEquals(R.string.verification_address_quarantined, state.notice)
        assertEquals("", state.address.street + state.address.latitude + state.address.longitude)
        for ((status, notice) in listOf("pending" to R.string.verification_address_submitted, "future" to R.string.verification_address_received)) {
            typeAddress()
            next("POST /verification/exact-address/requests", body(contract("verification-address-requested").apply {
                getJSONObject("request").put("status", status) }, 201))
            model.requestAddress()
            assertEquals(notice, state.notice)
        }
    }

    @Test fun leavingTheScreenForgetsTheAddressAndItIsInNoText() {
        load()
        typeAddress()
        next("POST /verification/exact-address/requests", refusal("addressOpen"))
        model.requestAddress()
        assertEquals(R.string.verification_address_open, state.notice)
        assertEquals("the form stays after a refusal", " $street ", state.address.street)
        val text = "$state ${state.address} ${state.record!!.addresses} ${state.record!!.applications} ${state.record!!.appeals} ${state.draft}"
        for (secret in listOf("Canary", "41", "87.5")) assertFalse(secret, text.contains(secret))
        edit { copy(label = "Kept") }
        model.forgetAddress()
        assertEquals("", state.address.street + state.address.latitude + state.address.longitude)
        assertEquals("Kept", state.draft.label)
    }

    @Test fun aStewardActsOnlyForTheirOwnActiveListings() {
        load()
        model.chooseAddressScope(Scope(library))
        fun listings(did: String) = state.listings(Scope(library), did)?.map { it.name }
        assertEquals(listOf("Fictional Pantry"), listings(steward))
        assertEquals(emptyList<String>(), listings("did:plc:fictionalhelper"))
        assertFalse(state.allows(Subject.ORGANIZATION, Scope(library), steward))
        role = "owner"
        load()
        assertEquals("one that is due or expired is out for an owner too", listOf("Fictional Pantry"), listings("did:plc:fictionalowner"))
        for (other in listOf("member", "future")) {
            role = other
            model.reload()
            assertNull(state.listings(Scope(library), steward).orEmpty().firstOrNull())
            assertFalse(state.allows(Subject.ORGANIZATION, Scope(library), steward))
            assertTrue("the server refuses these to $other", requests().none { it.path!!.contains("/organizations/resources") })
        }
    }

    @Test fun aChosenFileThatIsGoneIsTakenOffTheApplication() {
        load()
        edit { copy(attachmentId = file) }
        model.filesChanged(setOf(file))
        assertEquals(file, state.draft.attachmentId)
        model.filesChanged(emptySet())
        assertNull(state.draft.attachmentId)
        assertEquals(R.string.verification_file_gone, state.notice)
    }

    @Test fun everyRefusalHasItsOwnWords() {
        val refusals = contract("verification-refusals")
        for (name in refusals.keys()) {
            assertNotEquals(name, R.string.member_failed, verificationFailureText(refusals.getJSONObject(name).getString("code")))
        }
        assertEquals(R.string.member_failed, verificationFailureText("FUTURE_CODE"))
    }

    @Test fun offlineKeepsWhatWasShownAndRefusedAccessKeepsNothing() {
        load()
        typeAddress()
        edit { copy(label = "Fictional card", notes = "Private") }
        next("GET /verification/mine", dropped())
        model.reload()
        assertEquals(R.string.member_offline, state.loadFailure)
        assertNotNull(state.record)
        next("GET /verification/mine", MockResponse().setResponseCode(500))
        model.reload()
        assertNull(state.record)
        assertEquals("Fictional card", state.draft.label)
        model.reload()
        assertNull(state.loadFailure)
        next("GET /verification/mine", body(JSONObject().put("error", JSONObject().put("code", "AUTHENTICATION_REQUIRED")), 401))
        model.reload()
        assertEquals(1, refusals)
        assertEquals(VerificationState(loadFailure = R.string.auth_expired).copy(address = state.address), state)
        assertEquals("", state.address.street)
    }

    @Test fun signingOutForgetsEverything() {
        val store = ViewModelStore().apply { put("verification", model) }
        load()
        typeAddress()
        edit { copy(label = "Fictional card", attachmentId = file) }
        store.clear()
        assertEquals(VerificationState().copy(address = state.address), state)
        assertEquals("", state.address.street)
        model.reload()
        assertNull(state.record)
    }

    @Test fun theLimitsAreTheServersOwn() {
        val source = File(System.getProperty("patchwork.contracts")!!).resolve("../../../services/api/src/verification-case-service.ts").readText()
        for (rule in listOf("label: z.string().trim().min(1).max($LABEL_MAX)", "issuer: z.string().trim().max($ISSUER_MAX)",
            "privateNotes: z.string().trim().max($TEXT_MAX)", "reason: z.string().trim().min(1).max($TEXT_MAX)",
            "streetAddress: z.string().trim().min(1).max($STREET_MAX)")) assertTrue(rule, source.contains(rule))
    }
}
