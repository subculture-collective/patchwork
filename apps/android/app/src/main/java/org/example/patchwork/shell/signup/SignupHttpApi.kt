package org.example.patchwork.shell.signup

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject

private val loopback = setOf("10.0.2.2", "127.0.0.1", "localhost")

class SignupHttpApi(private val baseUrl: String) : SignupApi {
    // No cookies, redirects, cache, logging or automatic retries. The account server alone may take 20 seconds.
    private val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .readTimeout(45, TimeUnit.SECONDS).callTimeout(45, TimeUnit.SECONDS).build()

    /** Once writing starts, the server may act on the request even if no answer arrives. */
    private class Body(private val bytes: ByteArray) : RequestBody() {
        @Volatile var sent = false
            private set
        override fun contentType() = "application/json".toMediaType()
        override fun contentLength() = bytes.size.toLong()
        // Also stops OkHttp from repeating the request after a 503 with Retry-After: 0.
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) { sent = true; sink.write(bytes) }
    }

    override fun create(request: SignupRequest): SignupResult {
        val url = (baseUrl.trimEnd('/') + "/auth/signup").toHttpUrlOrNull()
        if (url == null || !(url.isHttps || url.host in loopback)) return SignupResult.Refused("INSECURE_API")
        val body = Body(JSONObject().put("handle", request.handle).put("email", request.email)
            .put("password", request.password)
            .apply { if (request.invite.token != null) put("inviteToken", request.invite.token) else put("inviteCode", request.invite.code) }
            .put("policyVersion", POLICY_VERSION).put("asserted18OrOlder", true)
            .put("acceptedDocuments", JSONArray(POLICY_DOCUMENTS)).toString().toByteArray())
        return try {
            client.newCall(Request.Builder().url(url).header("Accept", "application/json")
                .header("Cache-Control", "no-store").post(body).build()).execute().use { response ->
                val source = response.body?.source()
                val json = if (source == null || source.request(65_537)) null
                    else runCatching { JSONObject(source.readUtf8()) }.getOrNull()
                val code = json?.optJSONObject("error")?.optString("code").orEmpty()
                when {
                    // Any other successful answer is unreadable, not proof that nothing was created.
                    response.isSuccessful -> if (json?.optString("did").orEmpty().startsWith("did:") &&
                        json?.optString("handle") == request.handle) SignupResult.Created else SignupResult.Unknown
                    // These 503 answers come before the account server is asked, or from its refusal.
                    response.code >= 500 && code !in refusedBeforeCreation -> SignupResult.Unknown
                    else -> SignupResult.Refused(code.ifEmpty { "SIGNUP_FAILED" })
                }
            }
        } catch (_: IOException) {
            if (body.sent) SignupResult.Unknown else SignupResult.Refused("OFFLINE")
        }
    }

    override fun cancel() = client.dispatcher.cancelAll()

    private companion object {
        val refusedBeforeCreation = setOf("SIGNUP_INVITATIONS_UNAVAILABLE", "PDS_INVITE_ISSUANCE_UNAVAILABLE", "PDS_RATE_LIMITED")
    }
}
