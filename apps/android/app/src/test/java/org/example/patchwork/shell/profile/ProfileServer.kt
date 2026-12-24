package org.example.patchwork.shell.profile

import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.member.MemberApi
import org.json.JSONArray
import org.json.JSONObject

/** A fixture server and the shared wire fixtures for the profile screens. */
class ProfileServer {
    private val server = MockWebServer().apply { start() }
    // One address only: with "localhost", a dropped call makes OkHttp try the other address next.
    val api = MemberApi(server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {})

    /** Runs a view model's work on the test thread, so each call has finished when it returns. */
    fun scope() = CoroutineScope(Dispatchers.Unconfined)

    fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    fun answer(response: MockResponse) = server.enqueue(response)
    fun refuse(code: String, status: Int = 400) = answer(JSONObject().put("error", JSONObject().put("code", code)), status)
    fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))

    class Sent(val line: String, val key: String?, val body: JSONObject?)
    fun sent(): Sent {
        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "Nothing was sent" }
        val body = request.body.readUtf8()
        return Sent("${request.method} ${request.path}", request.getHeader("Idempotency-Key"),
            if (body.isEmpty()) null else JSONObject(body))
    }
    val requests get() = server.requestCount
    fun stop() = server.shutdown()
}

fun fixture(name: String) = JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())

/** Key order and number spelling do not matter on the wire. */
fun wire(value: Any?): Any? = when (value) {
    is JSONObject -> value.keys().asSequence().associateWith { wire(value.get(it)) }
    is JSONArray -> (0 until value.length()).map { wire(value.get(it)) }
    is Number -> value.toDouble()
    JSONObject.NULL -> null
    else -> value
}

/** The scope a view model runs its work in, to wait for that work in a test. */
fun androidx.lifecycle.ViewModel.coroutineScope() = viewModelScope
