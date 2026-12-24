package org.example.patchwork.shell.discovery

import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Anonymous, bounded public reads: no cookies, no redirects and nothing stored. */
class PublicApi(private val baseUrl: String) {
    private val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false)
        .followSslRedirects(false).callTimeout(20, TimeUnit.SECONDS).build()

    fun url(path: String): HttpUrl.Builder = (baseUrl.trimEnd('/') + path).toHttpUrl().newBuilder()

    fun get(url: HttpUrl, limit: Long = 512 * 1024L): JSONObject {
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .header("Cache-Control", "no-store").build()
        client.newCall(request).execute().use { response ->
            val source = response.body?.source() ?: throw DiscoveryFailure("INVALID_RESPONSE")
            if (source.request(limit + 1)) throw DiscoveryFailure("INVALID_RESPONSE")
            val raw = source.readUtf8()
            val body = try { JSONObject(raw) } catch (_: Exception) { throw DiscoveryFailure("INVALID_RESPONSE") }
            if (!response.isSuccessful) throw DiscoveryFailure(when {
                response.code == 400 -> "INVALID_QUERY"
                response.code == 404 -> "NOT_FOUND"
                response.code == 503 && body.optJSONObject("error")?.optString("code") == "MAINTENANCE_MODE_ACTIVE" -> "MAINTENANCE"
                else -> "REQUEST_FAILED"
            })
            return body
        }
    }
}
