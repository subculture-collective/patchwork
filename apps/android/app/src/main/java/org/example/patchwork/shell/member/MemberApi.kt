package org.example.patchwork.shell.member

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Why a member request failed. Carries the server's stable code, never its message or body. */
class MemberFailure(val code: String, val status: Int = 0) : Exception(code)

/**
 * JSON requests made as the signed-in member. Every call blocks, so make it off the UI thread.
 * [onRefused] runs when the server no longer accepts the session, so the app checks who is signed in.
 * [onPaused] runs when the server refuses a change because Patchwork is paused.
 */
class MemberApi(private val baseUrl: String, private val token: () -> String?, private val onRefused: () -> Unit,
    private val onPaused: () -> Unit = {}) {
    // No shared cookies, redirects, HTTP cache, body logging or automatic retries of a change.
    private val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false)
        .followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).build()
    // A private file can be 10 MB on a slow connection.
    private val fileClient = client.newBuilder().callTimeout(3, TimeUnit.MINUTES).readTimeout(30, TimeUnit.SECONDS).build()

    fun get(path: String, query: Map<String, String> = emptyMap()): JSONObject =
        call(Request.Builder().url(url(path, query)))

    /** Makes a change. Send the same [key] when retrying the same change, so the server applies it once. */
    fun send(method: String, path: String, body: JSONObject, key: String): JSONObject =
        call(Request.Builder().url(url(path)).header("Idempotency-Key", key)
            .method(method, body.toString().toRequestBody("application/json".toMediaType())))

    /** Sends one file. A one-time upload token belongs in [headers], never in the address. */
    fun upload(path: String, headers: Map<String, String>, file: RequestBody): JSONObject =
        call(Request.Builder().url(url(path)).apply { headers.forEach { (name, value) -> header(name, value) } }.put(file), fileClient)

    /** A file the server sends, exactly as it sent it. It is held in memory and written nowhere. */
    fun download(path: String, query: Map<String, String> = emptyMap(), limit: Long = MAX_FILE_BYTES): ByteArray {
        val (status, raw) = exchange(Request.Builder().url(url(path, query)), fileClient, limit)
        if (status !in 200..299) decode(status, raw)
        return raw
    }

    private fun url(path: String, query: Map<String, String> = emptyMap()): HttpUrl =
        (baseUrl.trimEnd('/') + path).toHttpUrl().newBuilder().apply {
            query.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()

    private fun call(request: Request.Builder, client: OkHttpClient = this.client): JSONObject {
        val (status, raw) = exchange(request, client, MAX_BODY_BYTES)
        return decode(status, raw)
    }

    private fun exchange(request: Request.Builder, client: OkHttpClient, limit: Long): Pair<Int, ByteArray> {
        val session = token() ?: refused(MemberFailure("SESSION_EXPIRED", 401))
        request.header("Authorization", "Bearer $session").header("Accept", "application/json")
            .header("Cache-Control", "no-store")
        return try {
            client.newCall(request.build()).execute().use { response ->
                val source = response.body?.source() ?: throw MemberFailure("INVALID_RESPONSE", response.code)
                if (source.request(limit + 1)) throw MemberFailure("INVALID_RESPONSE", response.code)
                response.code to source.readByteArray()
            }
        } catch (_: IOException) { throw MemberFailure("OFFLINE") }
    }

    /** The body of a successful answer. Throws for every other one. */
    private fun decode(status: Int, raw: ByteArray): JSONObject {
        val successful = status in 200..299
        val body = try { if (successful && raw.isEmpty()) JSONObject() else JSONObject(String(raw, Charsets.UTF_8)) } catch (_: Exception) {
            throw MemberFailure(if (successful) "INVALID_RESPONSE" else "REQUEST_FAILED", status)
        }
        if (successful) return body
        val code = body.optJSONObject("error")?.optString("code").orEmpty()
        val failure = MemberFailure(if (Regex("[A-Z0-9_]{1,80}").matches(code)) code else "REQUEST_FAILED", status)
        if (status == 401 || code in setOf("ACCOUNT_DEACTIVATED", "CURRENT_POLICY_CONSENT_REQUIRED")) refused(failure)
        if (code == "MAINTENANCE_MODE_ACTIVE") onPaused()
        throw failure
    }

    private fun refused(failure: MemberFailure): Nothing { onRefused(); throw failure }

    private companion object {
        const val MAX_BODY_BYTES = 1024 * 1024L
        const val MAX_FILE_BYTES = 16 * 1024 * 1024L
    }
}
