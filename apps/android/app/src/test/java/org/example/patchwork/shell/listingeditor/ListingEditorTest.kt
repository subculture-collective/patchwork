package org.example.patchwork.shell.listingeditor

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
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
import org.example.patchwork.shell.stewardship.Claim
import org.example.patchwork.shell.stewardship.StewardshipApi
import org.example.patchwork.shell.stewardship.mayEdit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ListingEditorTest {
    private fun fixture(name: String) =
        JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())
    private val request = fixture("listing-edit-request")
    private val uri = request.getString("resourceUri")
    private val opened = request.getString("expectedUpdatedAt")
    private val newHours = request.getString("openHours")
    private val later = "2026-11-17T09:00:00.000Z"

    /** The published listing, with whatever someone else changed since. */
    private fun published(change: JSONObject.() -> Unit = {}) =
        body(fixture("listing-detail").apply { getJSONArray("results").getJSONObject(0).change() })
    private fun changedByAnother() = published {
        put("updatedAt", later)
        put("name", "Fictional Kitchen and Pantry")
        getJSONObject("contact").put("phone", "+1-202-555-0199")
    }

    /** Android's JSON has no equality, so compare the values. */
    private fun plain(value: Any?): Any? = if (value is JSONObject) value.keys().asSequence().associateWith { plain(value.get(it)) }
        else value
    private fun body(value: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(value.toString())
    private fun refusal(name: String) = fixture("listing-edit-refusals").getJSONObject(name).let {
        body(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }
    private fun dropped() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    /** Each request takes the next answer scripted for its method, or else the shared fixture. */
    private val reads = ArrayDeque<MockResponse>()
    private val changes = ArrayDeque<MockResponse>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.method == "GET") reads.removeFirstOrNull() ?: published()
                else changes.removeFirstOrNull() ?: body(fixture("listing-edit-saved"))
        }
        start()
    }
    private val member = Member("did:plc:fictionalowner",
        MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, {}))

    @After fun stop() {
        member.viewModelStore.clear()
        server.shutdown()
    }

    private fun model(io: CoroutineDispatcher = Dispatchers.Unconfined) =
        ListingEditorViewModel(ListingEditorApi(member.api), CoroutineScope(Dispatchers.Unconfined), io)
    private fun open() = model().apply { open(uri); requests() }
    private fun requests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.toList()
    private fun puts() = requests().filter { it.method == "PUT" }
    private fun RecordedRequest.json() = JSONObject(body.clone().readUtf8())
    private fun ListingEditorViewModel.value(field: ListingField) = state.draft[field]

    @Test fun fillsTheFormWithThePublishedFieldsAndNoAddress() {
        val model = model()
        model.open(uri)
        val sent = requests().single()
        assertEquals("/api/query/directory-resource", sent.requestUrl!!.encodedPath)
        assertEquals(uri, sent.requestUrl!!.queryParameter("uri"))
        assertEquals(ListingField.entries.toSet(), model.state.draft.keys)
        assertEquals("Fictional Community Kitchen", model.value(ListingField.NAME))
        assertEquals("+1-202-555-0100", model.value(ListingField.PHONE))
        assertEquals(opened, model.state.original!!.updatedAt)
        assertFalse(model.state.original!!.details.values.any { "Example Street" in it })
        assertFalse(model.state.dirty)
        assertFalse(model.state.canSave)
        assertEquals("ListingEditorState(redacted)", model.state.toString())
        model.save()
        assertTrue(requests().isEmpty())
    }

    @Test fun savesExactlyTheSharedRequestAndReadsBackWhatWasPublished() {
        val model = open()
        model.edit(ListingField.HOURS, "  $newHours ")
        reads.add(published { put("updatedAt", later); put("openHours", newHours) })
        model.save()
        val sent = requests()
        assertEquals(listOf("PUT", "GET"), sent.map { it.method })
        assertEquals("/api/organizations/public-resource", sent[0].path)
        // The service details are not sent, so the server keeps them.
        assertEquals(plain(request), plain(sent[0].json()))
        assertEquals(R.string.listing_editor_updated, model.state.notice)
        assertEquals(newHours, model.value(ListingField.HOURS))
        assertEquals(later, model.state.original!!.updatedAt)
        assertFalse(model.state.dirty)
        assertTrue(model.takeSaved(uri))
        assertFalse(model.takeSaved(uri))
    }

    @Test fun leavesAnEmptyPhoneOut() {
        val model = open()
        model.edit(ListingField.PHONE, "  ")
        model.save()
        assertFalse(puts().single().json().getJSONObject("contact").has("phone"))
    }

    @Test fun refusesWhatTheServerWouldBeforeSendingIt() {
        val limits = mapOf(ListingField.NAME to 120, ListingField.HOURS to 200, ListingField.REQUIREMENTS to 500,
            ListingField.PHONE to 32)
        for ((field, limit) in limits) {
            assertNull(field.name, field.problem(" ${"a".repeat(limit)} "))
            assertEquals(field.name, ListingProblem.TOO_LONG, field.problem("a".repeat(limit + 1)))
            assertEquals(field.name, ListingProblem.MISSING.takeIf { field != ListingField.PHONE },
                field.problem(" \u00a0\ufeff"))
        }
        assertEquals(ListingProblem.MISSING, ListingField.WEBSITE.problem(""))
        for (bad in listOf("example.test", "ftp://example.test", "HTTPS://example.test", "https://", "https://a b")) {
            assertEquals(bad, ListingProblem.NOT_A_LINK, ListingField.WEBSITE.problem(bad))
        }
        assertNull(ListingField.WEBSITE.problem("http://example.test/a"))
        val model = open()
        model.edit(ListingField.NAME, "")
        assertFalse(model.state.canSave)
        model.save()
        assertTrue(requests().isEmpty())
    }

    @Test fun aChangeLostToTheNetworkKeepsTheTextAndIsSentAgainOnlyWhenAsked() {
        val model = open()
        model.edit(ListingField.HOURS, newHours)
        changes.add(dropped())
        model.save()
        assertEquals(R.string.member_offline, model.state.notice)
        assertEquals(newHours, model.value(ListingField.HOURS))
        assertFalse(model.takeSaved(uri))
        val first = puts()
        assertEquals(1, first.size)
        changes.add(dropped())
        model.save()
        val second = puts().single()
        assertEquals(first[0].getHeader("Idempotency-Key"), second.getHeader("Idempotency-Key"))
        model.edit(ListingField.HOURS, "$newHours Closed on holidays.")
        model.save()
        assertNotEquals(second.getHeader("Idempotency-Key"), puts().single().getHeader("Idempotency-Key"))
    }

    @Test fun eachRefusalIsNamedAndKeepsTheText() {
        for ((name, text) in mapOf("editNotClaimed" to R.string.listing_editor_claim_required,
            "editByMember" to R.string.listing_editor_manager_required,
            "editBySteward" to R.string.listing_editor_manager_required,
            "editByOutsider" to R.string.listing_editor_manager_required,
            "editUnverified" to R.string.listing_editor_verification_required,
            "editGone" to R.string.listing_editor_gone)) {
            val model = open()
            model.edit(ListingField.HOURS, newHours)
            changes.add(refusal(name))
            model.save()
            assertEquals(name, text, model.state.notice)
            assertEquals(name, newHours, model.value(ListingField.HOURS))
            assertTrue(name, model.state.dirty)
            assertFalse(name, model.takeSaved(uri))
        }
        val model = open()
        model.edit(ListingField.HOURS, newHours)
        changes.add(body(JSONObject().put("error", JSONObject().put("code", "INTERNAL_ERROR")), 500))
        model.save()
        assertEquals(R.string.listing_editor_rejected, model.state.notice)
    }

    private fun conflicted(): ListingEditorViewModel {
        val model = open()
        model.edit(ListingField.HOURS, newHours)
        changes.add(refusal("editChanged"))
        reads.add(changedByAnother())
        model.save()
        return model
    }

    @Test fun aChangedListingShowsBothVersionsAndIsNotOverwritten() {
        val model = conflicted()
        assertTrue(model.state.conflict)
        assertEquals(newHours, model.value(ListingField.HOURS))
        assertEquals("Fictional Kitchen and Pantry", model.state.published!!.details[ListingField.NAME])
        val refused = puts().single()
        assertFalse(model.state.canSave)
        model.save()
        assertTrue(requests().isEmpty())

        model.keepChanges()
        assertFalse(model.state.conflict)
        assertEquals(newHours, model.value(ListingField.HOURS))
        // What the steward did not edit keeps the other person's change.
        assertEquals("+1-202-555-0199", model.value(ListingField.PHONE))
        assertEquals("Fictional Kitchen and Pantry", model.value(ListingField.NAME))
        assertTrue(requests().isEmpty())
        model.save()
        val sent = puts().single()
        assertEquals(later, sent.json().getString("expectedUpdatedAt"))
        assertEquals("+1-202-555-0199", sent.json().getJSONObject("contact").getString("phone"))
        assertNotEquals(refused.getHeader("Idempotency-Key"), sent.getHeader("Idempotency-Key"))
    }

    @Test fun reloadingAfterAConflictAsksBeforeItReplacesTheText() {
        val model = conflicted()
        model.reload()
        assertEquals(Discard.RELOAD, model.state.asking)
        model.keepEditing()
        assertEquals(newHours, model.value(ListingField.HOURS))
        model.reload()
        model.discard()
        assertFalse(model.state.conflict)
        assertFalse(model.state.dirty)
        assertEquals(later, model.state.original!!.updatedAt)
        assertEquals("Fictional Kitchen and Pantry", model.value(ListingField.NAME))
    }

    @Test fun aConflictThatCannotBeReadYetCanBeComparedLater() {
        val model = open()
        model.edit(ListingField.HOURS, newHours)
        changes.add(refusal("editChanged"))
        reads.add(dropped())
        model.save()
        assertTrue(model.state.conflict)
        assertNull(model.state.published)
        assertEquals(R.string.member_offline, model.state.notice)
        model.keepChanges()
        assertTrue(model.state.conflict)
        reads.add(changedByAnother())
        model.compare()
        assertEquals(later, model.state.published!!.updatedAt)
        assertNull(model.state.notice)
        assertEquals(newHours, model.value(ListingField.HOURS))
    }

    @Test fun leavingWithUnsavedTextAsksFirst() {
        val model = open()
        model.close()
        assertNull(model.state.uri)
        model.open(uri)
        model.edit(ListingField.HOURS, newHours)
        model.close()
        assertEquals(Discard.CLOSE, model.state.asking)
        model.keepEditing()
        assertEquals(newHours, model.value(ListingField.HOURS))
        // Opening the same listing again shows the same text.
        model.open(uri)
        assertEquals(newHours, model.value(ListingField.HOURS))
        model.close()
        model.discard()
        assertNull(model.state.uri)
        assertTrue(model.state.draft.isEmpty())
    }

    @Test fun aChangeOnItsWayIsSentOnceAndAnsweredBeforeTheEditorCloses() {
        val waiting = ArrayDeque<Runnable>()
        val model = model(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { waiting.add(block) }
        })
        fun answer() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }
        model.open(uri)
        answer()
        model.edit(ListingField.HOURS, newHours)
        model.save()
        model.save()
        model.edit(ListingField.HOURS, "Typed while saving")
        model.close()
        assertEquals(uri, model.state.uri)
        assertNull(model.state.asking)
        assertEquals(newHours, model.value(ListingField.HOURS))
        answer()
        assertEquals(1, puts().size)
    }

    @Test fun aListingThatCannotBeReadSaysWhyAndCanBeReadAgain() {
        for ((response, text) in listOf(dropped() to R.string.member_offline,
            body(JSONObject().put("error", JSONObject().put("code", "NOT_FOUND")), 404) to R.string.listing_editor_gone,
            body(JSONObject().put("results", "none")) to R.string.listing_editor_load_failed)) {
            val model = model()
            reads.add(response)
            model.open(uri)
            assertEquals(text, model.state.loadFailure)
            assertNull(model.state.original)
            model.retry()
            assertNull(model.state.loadFailure)
            assertNotNull(model.state.original)
        }
    }

    @Test fun signingOutDropsTheUnsavedText() {
        val model = open()
        member.viewModelStore.put("editor", model)
        model.edit(ListingField.HOURS, newHours)
        assertNull(member.after(AuthState()) { error("nobody is signed in") })
        assertNull(member.viewModelStore.get("editor"))
    }

    @Test fun onlyAnApprovedClaimOfAnOwnerOrAdminOffersTheEditor() {
        reads.add(body(fixture("resource-claim-list")))
        val claims = StewardshipApi(member.api).claims(member.did)
        assertEquals(listOf("approved"), claims.filter { it.mayEdit }.map { it.status })
        fun claim(status: String, canEdit: Boolean) =
            Claim("id", uri, "organization", "Fictional", "did", status, "", "", canEdit)
        assertTrue(claim("approved", true).mayEdit)
        assertFalse(claim("approved", false).mayEdit)
        for (status in listOf("pending", "denied", "revoked", "future")) assertFalse(status, claim(status, true).mayEdit)
    }
}
