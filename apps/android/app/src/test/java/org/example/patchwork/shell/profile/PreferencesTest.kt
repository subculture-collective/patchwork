package org.example.patchwork.shell.profile

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.example.patchwork.shell.member.Member
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PreferencesTest {
    private val server = ProfileServer()
    private val english = fixture("account-preferences-en")
    private val spanish = fixture("account-preferences-es")
    private val applied = mutableListOf<String>()

    private fun model(io: CoroutineDispatcher = Dispatchers.Unconfined) =
        PreferencesModel(server.api, { applied += it }, server.scope(), io)

    private fun opened(): PreferencesModel {
        server.answer(english)
        return model().also { server.sent() }
    }

    @After fun stop() = server.stop()

    @Test fun choosingALanguageSavesItThenSwitchesTheApp() {
        val model = opened()
        server.answer(english)
        server.answer(spanish)
        model.chooseLanguage("es")
        assertEquals("GET /api/account/preferences", server.sent().line)
        val save = server.sent()
        assertEquals("PUT /api/account/preferences", save.line)
        assertNotNull(save.key)
        assertEquals(wire(spanish), wire(save.body))
        assertEquals(listOf("es"), applied)
        assertEquals("es", model.state.values!!.language)
        assertTrue(model.state.saved)
    }

    @Test fun aRejectedLanguageChangesNothing() {
        val rejected = fixture("account-preferences-unsupported")
        val model = opened()
        server.answer(english)
        server.refuse(rejected.getString("expectedErrorCode"))
        model.chooseLanguage("fr")
        server.sent()
        assertEquals(wire(rejected.getJSONObject("preferences")), wire(server.sent().body!!.getJSONObject("preferences")))
        assertEquals("INVALID_ACCOUNT_PREFERENCES", model.state.failure)
        assertEquals("en", model.state.values!!.language)
        assertTrue(applied.isEmpty())
    }

    @Test fun aSaveKeepsUnknownFieldsAndChangesMadeElsewhere() {
        val model = opened()
        model.edit(model.state.values!!.copy(audience = "hidden"))
        val current = fixture("account-preferences-en")
        current.getJSONObject("preferences").put("futurePreference", "kept").put("language", "es")
            .getJSONObject("notifications").put("email", false).put("futureChannel", true)
        current.getJSONObject("preferences").getJSONObject("location").put("futureLocation", 3)
        val expected = JSONObject(current.toString()).apply { getJSONObject("preferences").put("audience", "hidden") }
        server.answer(current)
        server.answer(expected)
        model.save()
        server.sent()
        assertEquals(wire(expected), wire(server.sent().body))
        assertEquals("es", model.state.values!!.language)
        assertTrue(applied.isEmpty())
    }

    @Test fun choosingALanguageLeavesOtherEditsUnsaved() {
        val model = opened()
        model.edit(model.state.values!!.copy(audience = "public", noPermanentAddress = true))
        server.answer(english)
        server.answer(spanish)
        model.chooseLanguage("es")
        server.sent()
        assertEquals("authenticated", server.sent().body!!.getJSONObject("preferences").getString("audience"))
        assertEquals(PreferenceValues("public", "es", "approximate", true), model.state.values)
    }

    @Test fun offlineKeepsTheEditsAndARetryReusesItsKey() {
        val model = opened()
        model.edit(model.state.values!!.copy(sharing = "hidden"))
        server.answer(english)
        server.drop()
        model.save()
        server.sent()
        val first = server.sent().key
        assertEquals("OFFLINE", model.state.failure)
        assertEquals("hidden", model.state.values!!.sharing)
        server.drop()
        model.chooseLanguage("es")
        assertEquals("OFFLINE", model.state.failure)
        assertEquals("en", model.state.values!!.language)
        assertTrue(applied.isEmpty())
        server.sent()
        server.answer(english)
        server.answer(english)
        model.save()
        server.sent()
        assertEquals(first, server.sent().key)
    }

    @Test fun signingOutWhileASaveRunsDoesNotSwitchTheLanguage() {
        server.answer(english)
        val member = Member("did:example:mobile-fixture", server.api)
        val model = model(Dispatchers.IO)
        member.viewModelStore.put("preferences", model)
        val scope = model.coroutineScope()
        runBlocking { scope.coroutineContext.job.children.toList().joinAll() }
        server.sent()
        server.answer(english)
        server.answer(MockResponse().setBody(spanish.toString()).setHeadersDelay(300, TimeUnit.MILLISECONDS))
        model.chooseLanguage("es")
        val running = scope.coroutineContext.job.children.toList()
        server.sent(); server.sent()
        member.viewModelStore.clear()
        runBlocking { running.joinAll() }
        assertTrue(applied.isEmpty())
        assertEquals("en", model.state.values!!.language)
    }
}
