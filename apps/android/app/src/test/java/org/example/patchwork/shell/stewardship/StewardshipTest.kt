package org.example.patchwork.shell.stewardship

import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.AuthState
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.after
import org.example.patchwork.shell.organizations.MyOrganization
import org.example.patchwork.shell.organizations.OrganizationMember
import org.example.patchwork.shell.organizations.OrganizationProfileInfo
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class StewardshipTest {
    private fun fixture(name: String) =
        JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())
    private val library = fixture("organization-created").getJSONObject("organization").getString("id")
    private val catalog = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/"
    private val kitchen = "${catalog}fictional-community-kitchen"
    private val shelf = "${catalog}fictional-food-shelf"
    private val evidence = "Fictional staff page naming the applicant."
    private val owner = "did:plc:fictionalowner"
    private val steward = "did:plc:fictionalsteward"

    /** Each request takes the next answer scripted for it, or else the shared fixture. */
    private val scripted = mutableMapOf<String, ArrayDeque<MockResponse>>()
    private fun body(value: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(value.toString())
    private val usual = mapOf(
        "GET /organizations/mine" to "organization-mine",
        "GET /organizations/members" to "organization-members",
        "GET /identity/handles" to "identity-handles",
        "GET /organizations/resource-claims" to "resource-claim-list",
        "POST /organizations/resource-claims" to "resource-claim-submitted",
        "GET /organizations/stewardships" to "stewardship-list",
        "GET /organizations/resources" to "stewardship-resources",
        "POST /organizations/stewardships" to "stewardship-saved",
        "POST /organizations/stewardships/reconfirm" to "stewardship-saved")
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val name = "${request.method} ${request.requestUrl!!.encodedPath.removePrefix("/api")}"
                return scripted[name]?.removeFirstOrNull() ?: usual[name]?.let { body(fixture(it)) }
                    ?: MockResponse().setResponseCode(404)
            }
        }
    }
    private fun next(name: String, response: MockResponse) { scripted.getOrPut(name) { ArrayDeque() }.add(response) }
    private fun refusal(name: String): MockResponse {
        val refusal = fixture("stewardship-refusals").getJSONObject(name)
        return body(JSONObject().put("error", JSONObject().put("code", refusal.getString("code"))), refusal.getInt("status"))
    }
    private fun dropped() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun posts() = requests().filter { it.method == "POST" }

    private val member by lazy {
        Member(owner, MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, {}))
    }
    private fun claimModel(did: String = owner) = ClaimViewModel(did, StewardshipApi(member.api),
        OrganizationsApi(member.api), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
    private fun listsModel(did: String = owner) = StewardshipViewModel(did, StewardshipApi(member.api),
        OrganizationsApi(member.api), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
    /** The memberships, with the person's role in the fictional tool library replaced. */
    private fun mineAs(role: String) = body(fixture("organization-mine").apply {
        getJSONArray("organizations").getJSONObject(1).getJSONObject("membership").put("role", role)
    })
    private fun openLibrary(role: String = "owner", did: String = owner): StewardshipViewModel {
        val model = listsModel(did)
        next("GET /organizations/mine", mineAs(role))
        model.reload()
        next("GET /organizations/mine", mineAs(role))
        model.select(library)
        requests()
        return model
    }
    private fun organization(role: String) = MyOrganization(library, OrganizationProfileInfo("n", "", "", "", "", ""), role)
    private fun formWithEvidence(model: ClaimViewModel, uri: String = shelf) {
        model.show(uri)
        model.start()
        model.editEvidence("  $evidence ")
        requests()
    }

    @After fun stop() = server.shutdown()

    @Test fun decodesTheSharedResponsesAndKeepsOnlyTheMembersOwnClaims() {
        val api = StewardshipApi(member.api)
        val reviewers = fixture("resource-claim-list").put("reviewer", true)
        reviewers.getJSONArray("claims").getJSONObject(1).put("applicant_did", "did:plc:fictionalstranger")
            .put("evidence", "private-canary of someone else")
        next("GET /organizations/resource-claims", body(reviewers))
        val claims = api.claims(owner)
        assertEquals(listOf("pending", "approved"), claims.map { it.status })
        assertEquals("", claims[0].reason)
        assertEquals("The fictional staff page confirms the link.", claims[1].reason)
        assertFalse(claims.toString().contains("Fictional staff"))
        val stewardships = api.stewardships(library)
        assertEquals(listOf("due", "expired", "active"), stewardships.map { it.status })
        assertEquals(listOf(true, true, true, false), api.resources(library).map { it.stewarded })
        val left = fixture("stewardship-resources")
        left.getJSONArray("resources").getJSONObject(0).getJSONObject("stewardship").put("status", "revoked")
        next("GET /organizations/resources", body(left))
        assertEquals(listOf(false, true, true, false), api.resources(library).map { it.stewarded })
    }

    @Test fun aDateOrStatusDecidesWhereAStewardshipStands() {
        val now = Instant.parse("2026-11-20T00:00:00Z")
        fun standing(status: String, due: String = "2027-02-14T12:00:00.000Z") =
            Stewardship("s", library, shelf, steward, status, due).standing(now)
        assertEquals(Standing.CURRENT, standing("active"))
        assertEquals(Standing.DUE, standing("active", "2026-11-19T12:00:00.000Z"))
        assertEquals(Standing.DUE, standing("due"))
        assertEquals(Standing.EXPIRED, standing("expired"))
        assertEquals(Standing.REVOKED, standing("revoked"))
        assertEquals(Standing.UNKNOWN, standing("paused"))
        assertEquals(Standing.UNKNOWN, standing("active", "soon"))
    }

    @Test fun eachRoleAndStatusOffersOnlyWhatTheServerAllows() {
        fun item(status: String, assigned: String = steward, organizationId: String = library) =
            Stewardship("s", organizationId, shelf, assigned, status, "")
        for (status in listOf("active", "due", "expired")) {
            assertTrue(organization("owner").canReconfirm(item(status), owner))
            assertTrue(organization("admin").canReconfirm(item(status), "did:plc:fictionaladmin"))
            assertTrue(organization("steward").canReconfirm(item(status), steward))
            assertFalse(organization("steward").canReconfirm(item(status), "did:plc:fictionalhelper"))
            assertFalse(organization("member").canReconfirm(item(status, "did:plc:x"), "did:plc:x"))
            assertFalse(organization("future").canReconfirm(item(status), steward))
        }
        for (status in listOf("revoked", "paused")) assertFalse(organization("owner").canReconfirm(item(status), owner))
        assertFalse(organization("owner").canReconfirm(item("active", organizationId = "other"), owner))
        assertEquals(listOf(true, true, true, false, false),
            listOf("owner", "admin", "steward", "member", "future").map { organization(it).canListResources })
        assertEquals(listOf(true, true, true, false, false),
            listOf("owner", "admin", "steward", "member", "future").map { OrganizationMember("d", it).canSteward })
    }

    @Test fun submitsAClaimForAnOrganizationTheMemberManages() {
        val model = claimModel()
        model.show(shelf)
        model.start()
        // The member of the seed bank cannot claim for it.
        assertEquals(listOf(library), model.state.choices.map { it.id })
        requests()
        for (bad in listOf("", "x".repeat(19), "  " + "x".repeat(19) + "  ", "x".repeat(2001))) {
            model.editEvidence(bad)
            model.submit()
        }
        assertEquals(0, posts().size)
        model.editEvidence("  $evidence ")
        model.submit()
        val sent = posts().single()
        assertEquals("/api/organizations/resource-claims", sent.path)
        assertNotNull(sent.getHeader("Idempotency-Key"))
        val json = JSONObject(sent.body.readUtf8())
        assertEquals(listOf(shelf, library, evidence),
            listOf("resourceUri", "organizationId", "evidence").map(json::getString))
        assertEquals("", model.state.evidence)
        assertFalse(model.state.formOpen)
        assertEquals(R.string.stewardship_submitted, model.state.notice)
    }

    @Test fun retriesAClaimWithTheSameKeyAndNeverCallsAFailureSuccess() {
        val model = claimModel()
        formWithEvidence(model)
        next("POST /organizations/resource-claims", dropped())
        model.submit()
        assertEquals(R.string.member_offline, model.state.notice)
        assertEquals("  $evidence ", model.state.evidence)
        model.submit()
        val keys = posts().map { it.getHeader("Idempotency-Key") }
        assertEquals(2, keys.size)
        assertEquals(keys[0], keys[1])
        assertEquals(R.string.stewardship_submitted, model.state.notice)
    }

    @Test fun aRefusedClaimSaysWhy() {
        for ((name, text) in mapOf("claimByMember" to R.string.stewardship_manager_required,
            "claimPending" to R.string.stewardship_pending_refused,
            "claimNotPublic" to R.string.stewardship_not_public)) {
            val model = claimModel()
            formWithEvidence(model)
            next("POST /organizations/resource-claims", refusal(name))
            model.submit()
            assertEquals(name, text, model.state.notice)
            assertTrue(model.state.formOpen)
            assertFalse(model.state.taken)
        }
        val model = claimModel()
        formWithEvidence(model)
        next("POST /organizations/resource-claims", refusal("claimTaken"))
        model.submit()
        assertEquals(R.string.stewardship_taken, model.state.notice)
        assertTrue(model.state.taken)
        assertFalse(model.state.formOpen)
        assertEquals("", model.state.evidence)
    }

    @Test fun anOrganizationWithAnOpenClaimIsNotOfferedASecondOne() {
        val model = claimModel()
        model.show(kitchen)
        assertEquals(listOf("pending"), model.state.claims!!.map { it.status })
        model.start()
        assertTrue(model.state.choices.isEmpty())
        requests()
        model.editEvidence(evidence)
        model.submit()
        assertEquals(0, posts().size)
    }

    @Test fun evidenceStaysInMemoryAndGoesWithTheListingAndTheSession() {
        val model = claimModel()
        member.viewModelStore.put("claims", model)
        formWithEvidence(model)
        assertFalse(model.state.toString().contains("Fictional"))
        model.show(kitchen)
        assertEquals("", model.state.evidence)
        formWithEvidence(model)
        model.forget()
        assertEquals("", model.state.evidence)
        assertFalse(model.state.formOpen)
        assertNull(member.after(AuthState()) { error("nobody is signed in") })
        assertNull(member.viewModelStore.get("claims"))
    }

    @Test fun readsOnlyWhatTheRoleAllows() {
        for ((role, expected) in mapOf("owner" to listOf("members", "resources", "stewardships"),
            "steward" to listOf("resources", "stewardships"), "member" to listOf("stewardships"),
            "future" to listOf("stewardships"))) {
            val model = listsModel()
            next("GET /organizations/mine", mineAs(role))
            model.reload()
            requests()
            next("GET /organizations/mine", mineAs(role))
            model.select(library)
            val read = requests().map { it.requestUrl!!.encodedPath.substringAfterLast('/') }
                .filter { it in listOf("members", "resources", "stewardships") }.sorted()
            assertEquals(role, expected, read)
            assertEquals(3, model.state.holdings!!.stewardships.size)
        }
    }

    @Test fun reconfirmsOnceForEachTapAndRetriesWithTheSameKey() {
        val model = openLibrary()
        val item = model.state.holdings!!.stewardships[0]
        next("POST /organizations/stewardships/reconfirm", dropped())
        model.reconfirm(item)
        assertEquals(R.string.member_offline, model.state.notice)
        assertNotNull(model.state.holdings)
        model.reconfirm(item)
        val sent = posts()
        assertEquals(2, sent.size)
        assertEquals(sent[0].getHeader("Idempotency-Key"), sent[1].getHeader("Idempotency-Key"))
        val json = JSONObject(sent[1].body.readUtf8())
        assertEquals(library, json.getString("organizationId"))
        assertEquals(item.id, json.getString("stewardshipId"))
        assertEquals(R.string.stewardship_reconfirmed, model.state.notice)
        model.reconfirm(item)
        assertNotEquals(sent[0].getHeader("Idempotency-Key"), posts().single().getHeader("Idempotency-Key"))
    }

    @Test fun aRefusedReconfirmationOrAssignmentIsNotReportedAsDone() {
        for ((name, text) in mapOf("reconfirmByOtherSteward" to R.string.stewardship_reconfirm_forbidden,
            "reconfirmByMember" to R.string.organizations_role_forbidden,
            "reconfirmRevoked" to R.string.stewardship_gone)) {
            val model = openLibrary()
            next("POST /organizations/stewardships/reconfirm", refusal(name))
            model.reconfirm(model.state.holdings!!.stewardships[0])
            assertEquals(name, text, model.state.notice)
        }
        for ((name, text) in mapOf("assignBySteward" to R.string.organizations_role_forbidden,
            "assignToMember" to R.string.stewardship_steward_required,
            "assignOutsidersListing" to R.string.stewardship_members_required)) {
            val model = openLibrary()
            model.chooseResource(model.state.holdings!!.resources[3].uri)
            model.chooseSteward(steward)
            next("POST /organizations/stewardships", refusal(name))
            model.assign()
            assertEquals(name, text, model.state.notice)
            assertNotNull(model.state.resourceUri)
        }
    }

    @Test fun sendsNothingTheRoleDoesNotAllowAndAssignsForAnOwner() {
        for (role in listOf("steward", "member", "future")) {
            val model = openLibrary(role, "did:plc:fictionalhelper")
            model.holdingsFirst()?.let { model.reconfirm(it) }
            model.chooseResource(shelf)
            model.chooseSteward(steward)
            model.assign()
            assertEquals(role, 0, posts().size)
        }
        val model = openLibrary()
        val uri = model.state.holdings!!.resources[3].uri
        model.chooseResource(uri)
        model.chooseSteward(steward)
        model.assign()
        val json = JSONObject(posts().single().body.readUtf8())
        assertEquals(listOf(library, uri, steward),
            listOf("organizationId", "resourceUri", "stewardDid").map(json::getString))
        assertNull(model.state.resourceUri)
        assertEquals(R.string.stewardship_assigned, model.state.notice)
    }

    private fun StewardshipViewModel.holdingsFirst() = state.holdings?.stewardships?.firstOrNull()

    @Test fun aRefusedReadOffersNothingAndOfflineKeepsWhatWasShown() {
        val model = openLibrary()
        next("GET /organizations/mine", dropped())
        model.reload()
        assertNotNull(model.state.holdings)
        assertEquals(R.string.member_offline, model.state.loadFailure)
        next("GET /organizations/mine", mineAs("owner"))
        next("GET /organizations/stewardships", refusal("outsider"))
        model.reload()
        assertNull(model.state.holdings)
        assertEquals(R.string.organizations_membership_gone, model.state.loadFailure)
    }
}
