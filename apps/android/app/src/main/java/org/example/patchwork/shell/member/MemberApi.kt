package org.example.patchwork.shell.member

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Why a member request failed. Carries the server's stable code, never its message or body. */
class MemberFailure(val code: String, val status: Int = 0) : Exception(code)

/**
 * JSON requests made as the signed-in member. Every call blocks, so make it off the UI thread.
 * [onRefused] runs when the server no longer accepts the session, so the app checks who is signed in.
 */
class MemberApi(private val baseUrl: String, private val token: () -> String?, private val onRefused: () -> Unit) {
    // No shared cookies, redirects, HTTP cache, body logging or automatic retries of a change.
    private val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false)
        .followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).build()

    fun get(path: String, query: Map<String, String> = emptyMap()): JSONObject =
        call(Request.Builder().url(url(path, query)))

    /** Makes a change. Send the same [key] when retrying the same change, so the server applies it once. */
    fun send(method: String, path: String, body: JSONObject, key: String): JSONObject =
        call(Request.Builder().url(url(path)).header("Idempotency-Key", key)
            .method(method, body.toString().toRequestBody("application/json".toMediaType())))

    private fun url(path: String, query: Map<String, String> = emptyMap()): HttpUrl =
        (baseUrl.trimEnd('/') + path).toHttpUrl().newBuilder().apply {
            query.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()

    private fun call(request: Request.Builder): JSONObject {
        val session = token() ?: refused(MemberFailure("SESSION_EXPIRED", 401))
        request.header("Authorization", "Bearer $session").header("Accept", "application/json")
            .header("Cache-Control", "no-store")
        val (status, raw) = try {
            client.newCall(request.build()).execute().use { response ->
                val source = response.body?.source() ?: throw MemberFailure("INVALID_RESPONSE", response.code)
                if (source.request(MAX_BODY_BYTES + 1)) throw MemberFailure("INVALID_RESPONSE", response.code)
                response.code to source.readUtf8()
            }
        } catch (_: IOException) { throw MemberFailure("OFFLINE") }
        val successful = status in 200..299
        val body = try { if (successful && raw.isEmpty()) JSONObject() else JSONObject(raw) } catch (_: Exception) {
            throw MemberFailure(if (successful) "INVALID_RESPONSE" else "REQUEST_FAILED", status)
        }
        if (successful) return body
        val code = body.optJSONObject("error")?.optString("code").orEmpty()
        val failure = MemberFailure(if (Regex("[A-Z0-9_]{1,80}").matches(code)) code else "REQUEST_FAILED", status)
        if (status == 401 || code in setOf("ACCOUNT_DEACTIVATED", "CURRENT_POLICY_CONSENT_REQUIRED")) refused(failure)
        throw failure
    }

    private fun refused(failure: MemberFailure): Nothing { onRefused(); throw failure }

    private companion object { const val MAX_BODY_BYTES = 1024 * 1024L }
}
