package org.example.patchwork.shell.profile

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.example.patchwork.shell.discovery.PublicGeography
import org.example.patchwork.shell.member.Member
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class VolunteerProfileTest {
    private val server = ProfileServer()
    private val me = "did:example:mobile-fixture"
    private val loaded = fixture("volunteer-profile")
    private val uri = loaded.getString("uri")

    private fun geography(): PublicGeography {
        fun file(name: String) = JSONObject(File(System.getProperty("patchwork.geography"), name).readText())
        return PublicGeography(file("postal-index.json"), file("county-index.json"), file("geography-names.json"))
    }
    private fun model(io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined) =
        VolunteerProfileModel(server.api, me, ::geography, server.scope(), io)

    private fun listing(vararg authors: String, more: Boolean = false) = server.answer(JSONObject()
        .put("results", JSONArray(authors.map { JSONObject().put("authorDid", it)
            .put("uri", "at://$it/app.patchwork.volunteer.profile/demo") }))
        .put("hasNextPage", more))

    private fun opened(profile: JSONObject = loaded): VolunteerProfileModel {
        listing(me)
        server.answer(profile)
        return model().also { server.sent(); server.sent() }
    }

    @After fun stop() = server.stop()

    @Test fun findsTheOwnProfileAcrossPagesAndSendsTheSharedSaveBody() {
        listing("did:example:someone-else", more = true)
        listing(me)
        server.answer(loaded)
        val model = model()
        assertEquals("GET /api/query/volunteers?page=1&pageSize=50", server.sent().line)
        assertEquals("GET /api/query/volunteers?page=2&pageSize=50", server.sent().line)
        assertTrue(server.sent().line.startsWith("GET /api/at/volunteer-profile?uri="))
        val form = model.state.form!!
        assertTrue(model.state.published)
        assertEquals("route planning, meal delivery", form.skills)
        assertEquals("volunteer@example.test", form.contactEmail)
        assertEquals("28", form.precisionKm)

        server.answer(fixture("volunteer-profile").put("cid", "bafy-fictional-profile-2"))
        model.edit(form.copy(availability = "immediate"))
        model.save()
        val save = server.sent()
        assertEquals("PUT /api/at/volunteer-profile", save.line)
        assertNotNull(save.key)
        assertEquals(wire(fixture("volunteer-profile-save")), wire(save.body))
        assertEquals(ProfileNotice.UPDATED, model.state.notice)
    }

    @Test fun whatTheFormDoesNotShowSurvivesAndNothingSetsARoleOrVerification() {
        val newer = fixture("volunteer-profile")
        newer.getJSONObject("record").put("role", "moderator")
            .put("verificationCheckpoints", JSONObject().put("identityCheck", "approved"))
            .put("capabilities", JSONArray(listOf("transport", "future-capability")))
            .put("availability", "future-availability")
        newer.getJSONObject("record").getJSONObject("serviceArea").put("futureArea", "kept")
        newer.getJSONObject("privateProfile").put("contactPhone", "000-0000").put("futurePrivate", 7)
        newer.getJSONObject("privateProfile").getJSONObject("matchingPreferences").put("futureMatching", true)
        val model = opened(newer)
        server.answer(newer)
        model.edit(model.state.form!!.copy(bio = "Fictional new bio."))
        model.save()
        val body = server.sent().body!!
        val profile = body.getJSONObject("profile")
        assertEquals(setOf("displayName", "bio", "capabilities", "availability", "contactPreference", "skills",
            "languages", "serviceArea"), profile.keys().asSequence().toSet())
        assertEquals("future-capability", profile.getJSONArray("capabilities").getString(1))
        assertEquals("future-availability", profile.getString("availability"))
        assertEquals("chat-or-call", profile.getString("contactPreference"))
        assertEquals("kept", profile.getJSONObject("serviceArea").getString("futureArea"))
        val private = body.getJSONObject("privateProfile")
        assertEquals("000-0000", private.getString("contactPhone"))
        assertEquals(7, private.getInt("futurePrivate"))
        assertTrue(private.getJSONObject("matchingPreferences").getBoolean("futureMatching"))
        assertFalse(body.toString().contains("verification"))
        assertFalse(body.toString().contains("moderator"))
    }

    @Test fun publishesAnApproximateAreaFromAZipOrCounty() {
        listing()
        val model = model()
        server.sent()
        assertFalse(model.state.published)
        model.save()
        assertEquals(setOf(ProfileField.NAME, ProfileField.CAPABILITIES), model.state.problems)
        assertEquals(1, server.requests)

        model.searchArea("99999999")
        model.useArea()
        assertTrue(model.state.areaUnknown)
        model.searchArea("60601")
        model.useArea()
        assertEquals("Cook County, Illinois", model.state.form!!.areaLabel)
        model.removeArea()
        assertNull(model.state.form!!.areaPoint)
        model.searchArea("Cook County, Illinois")
        model.useArea()
        model.edit(model.state.form!!.copy(displayName = " Fictional Volunteer ", capabilities = listOf("childcare"),
            noPermanentAddress = true))

        listing()
        server.answer(loaded, 201)
        model.save()
        server.sent()
        val create = server.sent()
        assertEquals("POST /api/at/volunteer-profile", create.line)
        val body = create.body!!
        assertFalse(body.has("uri"))
        assertEquals("Fictional Volunteer", body.getJSONObject("profile").getString("displayName"))
        assertFalse(body.getJSONObject("profile").has("skills"))
        assertFalse(body.getJSONObject("profile").has("bio"))
        val area = body.getJSONObject("profile").getJSONObject("serviceArea")
        assertTrue(area.getBoolean("noPermanentAddress"))
        assertTrue(area.getDouble("precisionKm") in 1.0..50.0)
        assertTrue(body.getJSONObject("privateProfile").isNull("contactEmail"))
        assertEquals(ProfileNotice.PUBLISHED, model.state.notice)
    }

    @Test fun aProfilePublishedElsewhereIsNotPublishedTwice() {
        listing()
        val model = model()
        server.sent()
        model.edit(VolunteerForm(displayName = "Fictional Volunteer", capabilities = listOf("other")))
        listing(me)
        server.answer(loaded)
        model.save()
        assertTrue(model.state.conflict)
        assertEquals(3, server.requests)
    }

    @Test fun aStaleSaveKeepsWhatWasTypedUntilTheCurrentVersionIsLoaded() {
        val model = opened()
        model.edit(model.state.form!!.copy(bio = "Fictional typed bio."))
        server.answer(fixture("volunteer-profile-conflict"), 400)
        model.save()
        assertTrue(model.state.conflict)
        assertNull(model.state.work)
        assertEquals("Fictional typed bio.", model.state.form!!.bio)
        server.sent()

        val current = fixture("volunteer-profile").put("cid", "bafy-fictional-profile-9")
        current.getJSONObject("record").put("bio", "Fictional bio from elsewhere.")
        server.answer(current)
        model.loadCurrent()
        assertFalse(model.state.conflict)
        assertEquals("Fictional bio from elsewhere.", model.state.form!!.bio)
        server.sent()
        server.answer(current)
        model.save()
        assertEquals("bafy-fictional-profile-9", server.sent().body!!.getString("expectedCid"))
    }

    @Test fun offlineKeepsTheFormAndARetryReusesItsKeyUntilTheChangeIsEdited() {
        val model = opened()
        model.edit(model.state.form!!.copy(bio = "Fictional typed bio."))
        server.drop()
        model.save()
        assertEquals("OFFLINE", model.state.failure)
        assertFalse(model.state.conflict)
        assertEquals("Fictional typed bio.", model.state.form!!.bio)
        val first = server.sent().key
        server.drop()
        model.save()
        assertEquals(first, server.sent().key)
        model.edit(model.state.form!!.copy(bio = "Fictional edited bio."))
        server.answer(loaded)
        model.save()
        assertNotEquals(first, server.sent().key)
    }

    @Test fun deletingSendsTheLoadedRevisionAndEmptiesTheForm() {
        val model = opened()
        server.answer(MockResponse().setResponseCode(204))
        model.delete()
        val delete = server.sent()
        assertEquals("DELETE /api/at/volunteer-profile", delete.line)
        assertEquals(wire(JSONObject().put("uri", uri).put("expectedCid", loaded.getString("cid"))), wire(delete.body))
        assertEquals(ProfileNotice.DELETED, model.state.notice)
        assertFalse(model.state.published)
        assertEquals(VolunteerForm(), model.state.form)
    }

    @Test fun aDeletedProfileStillListedIsNotOpenedAndAnIncompleteAnswerIsRefused() {
        listing(me)
        server.refuse("NOT_FOUND")
        assertFalse(model().state.published)
        listing(me)
        server.answer(fixture("volunteer-profile").apply { remove("privateProfile") })
        val model = model()
        assertNull(model.state.form)
        assertEquals("INVALID_RESPONSE", model.state.failure)
    }

    @Test fun signingOutWhileASaveRunsDropsTheAnswer() {
        listing(me)
        server.answer(loaded)
        val member = Member(me, server.api)
        val model = model(Dispatchers.IO)
        member.viewModelStore.put("volunteer", model)
        val scope = model.coroutineScope()
        runBlocking { scope.coroutineContext.job.children.toList().joinAll() }
        server.sent(); server.sent()
        server.answer(MockResponse().setBody(loaded.toString()).setHeadersDelay(300, TimeUnit.MILLISECONDS))
        model.save()
        val running = scope.coroutineContext.job.children.toList()
        server.sent()
        member.viewModelStore.clear()
        runBlocking { running.joinAll() }
        assertEquals(ProfileWork.SAVING, model.state.work)
        assertNull(model.state.notice)
    }
}
