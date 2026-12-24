package org.example.patchwork.shell.signup

import java.io.File
import java.net.ServerSocket
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class SignupHttpApiTest {
    private val server = MockWebServer().apply { start() }
    private val api = SignupHttpApi("http://127.0.0.1:${server.port}/api/")
    private fun fixture(name: String) = File(System.getProperty("patchwork.contracts"), name).readText()
    private fun request(fixture: JSONObject) = SignupRequest(fixture.getString("handle"), fixture.getString("email"),
        fixture.getString("password"), Invite.parse(if (fixture.has("inviteCode")) fixture.getString("inviteCode")
            else "https://patchwork.example.test/signup?invite=${fixture.getString("inviteToken")}")!!)
    private val account = request(JSONObject(fixture("signup-request-code.json")))
    private fun answer(status: Int, body: String) { server.enqueue(MockResponse().setResponseCode(status).setBody(body)) }
    @After fun close() { server.shutdown() }

    @Test fun requestHoldsExactlyTheSharedFieldsAndNoBrowserHeader() {
        for (name in listOf("signup-request-code.json", "signup-request-invitation.json")) {
            val expected = JSONObject(fixture(name))
            server.enqueue(MockResponse().setResponseCode(201).addHeader("Set-Cookie", "edge=1; Path=/")
                .setBody(fixture("signup-created.json")))
            assertEquals(SignupResult.Created, api.create(request(expected)))
            val sent = server.takeRequest()
            assertEquals("POST", sent.method)
            assertEquals("/api/auth/signup", sent.path)
            assertTrue(sent.getHeader("Content-Type")!!.startsWith("application/json"))
            // The server refuses an app request that carries any of these.
            for (header in sent.headers.names()) assertFalse(header, header.lowercase().let {
                it in setOf("origin", "cookie", "referer", "authorization") || it.startsWith("sec-") })
            val body = JSONObject(sent.body.readUtf8())
            assertEquals(expected.keys().asSequence().toSet(), body.keys().asSequence().toSet())
            for (key in expected.keys().asSequence().toSet()) assertEquals(key, expected.get(key).toString(), body.get(key).toString())
        }
    }

    @Test fun packagedPolicyIsTheServersCurrentOne() {
        val current = JSONObject(fixture("native-auth-policy.json"))
        assertEquals(current.getString("policyVersion"), POLICY_VERSION)
        assertEquals(current.getJSONArray("requiredDocuments").toString(), JSONArray(POLICY_DOCUMENTS).toString())
    }

    @Test fun everyServerErrorIsARefusalOrAnOpenQuestion() {
        val errors = JSONArray(fixture("signup-errors.json"))
        for (index in 0 until errors.length()) errors.getJSONObject(index).let {
            val code = it.getString("code")
            answer(it.getInt("status"), "{\"error\":{\"code\":\"$code\",\"message\":\"private diagnostic\"}}")
            assertEquals(code, if (it.getBoolean("accountMayExist")) SignupResult.Unknown else SignupResult.Refused(code),
                api.create(account))
        }
    }

    @Test fun lostOrUnreadableAnswersNeverClaimEitherOutcomeAndAreNotResent() {
        val lost = listOf(
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
            MockResponse().setResponseCode(201).setBody("{\"did\":\"did:plc:fixture\"}").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            MockResponse().setResponseCode(502).setBody("<html>Bad gateway</html>"),
            MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("{}"),
            MockResponse().setResponseCode(201).setBody("not JSON"),
            MockResponse().setResponseCode(201).setBody("{\"did\":\"did:plc:fixture\",\"handle\":\"other.subcult.tv\"}"),
            MockResponse().setResponseCode(200).setBody("{}"),
            MockResponse().setResponseCode(201).setBody("x".repeat(70_000)))
        lost.forEachIndexed { index, response ->
            server.enqueue(response)
            assertEquals("case $index", SignupResult.Unknown, api.create(account))
            assertEquals("case $index was sent once", index + 1, server.requestCount)
        }
    }

    @Test fun nothingIsCreatedWhenTheRequestNeverLeftOrWasRefused() {
        val closed = ServerSocket(0).use { it.localPort }
        assertEquals(SignupResult.Refused("OFFLINE"), SignupHttpApi("http://127.0.0.1:$closed").create(account))
        for (base in listOf("http://api.example.test", "http://192.0.2.7:4000", "", "ftp://127.0.0.1")) {
            assertEquals(base, SignupResult.Refused("INSECURE_API"), SignupHttpApi(base).create(account))
        }
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "http://127.0.0.1:${server.port}/other").setBody("{}"))
        assertEquals(SignupResult.Refused("SIGNUP_FAILED"), api.create(account))
        assertEquals("the password does not follow a redirect", 1, server.requestCount)
        answer(403, "<html>Blocked</html>")
        assertEquals(SignupResult.Refused("SIGNUP_FAILED"), api.create(account))
    }
}
