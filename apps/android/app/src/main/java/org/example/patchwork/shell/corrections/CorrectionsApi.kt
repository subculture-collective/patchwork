package org.example.patchwork.shell.corrections

import java.io.IOException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONException
import org.json.JSONObject

private const val PATH = "/resource-corrections"

/** The choices the web form offers, in its order. */
val correctionCategories = listOf("contact", "hours", "access", "closure", "other")

const val MIN_EXPLANATION = 10
const val MAX_EXPLANATION = 2000
private const val MAX_SOURCE = 2000

/** The words of a new report, or of an answer to the reviewer. */
data class CorrectionText(val explanation: String = "", val source: String = "") {
    val explanationValid get() = explanation.trim().length in MIN_EXPLANATION..MAX_EXPLANATION

    /** Empty, or a web address the server accepts. */
    val sourceValid get() = source.trim().let {
        it.isEmpty() || it.length <= MAX_SOURCE && (it.startsWith("http://") || it.startsWith("https://")) &&
            it.toHttpUrlOrNull() != null
    }
    val complete get() = explanationValid && sourceValid

    override fun toString() = "CorrectionText(redacted)"
}

/** A report as the server tells its writer about it. [changes] are listing fields a provider sent, by name. */
data class Correction(val id: String, val resourceUri: String, val explanation: String, val status: String,
    val revision: Int, val response: String, val changes: List<Pair<String, String>>) {
    override fun toString() = "Correction(redacted)"
}

data class CorrectionPage(val items: List<Correction>, val page: Int, val hasNext: Boolean)

private val receiptPattern = Regex("[a-f0-9]{64}")
fun isReceipt(value: String) = receiptPattern.matches(value.trim())

/**
 * A new secret for one report. Whoever has it can read and answer that report, and the server
 * takes it as the report's idempotency key: sending it twice makes one report.
 */
fun newReceipt(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

/**
 * Correction requests. A receipt stands for itself, so requests that carry one to read or answer a
 * report never send a session, and neither does anything without a [member]. Every call blocks.
 */
class CorrectionsApi(private val baseUrl: String, private val member: MemberApi? = null) {
    // No cookies, redirects, cache, logging or automatic retries.
    private val anyone = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false)
        .followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).build()

    /** A signed-in member's report is linked to their account. */
    fun submit(receipt: String, resourceUri: String, category: String, text: CorrectionText) {
        val body = text.json().put("receipt", receipt).put("resourceUri", resourceUri).put("category", category)
        val response = member?.change(PATH, body) ?: post(PATH, body)
        decode { response.getString("id") }
    }

    fun status(receipt: String): Correction {
        val response = post("$PATH/status", JSONObject().put("receipt", receipt))
        return decode { correction(response.getJSONObject("correction")) }
    }

    /** Answers the reviewer, with the [receipt] of the report or else as the member who wrote it. */
    fun respond(receipt: String?, correction: Correction, text: CorrectionText) {
        val body = text.json().put("revision", correction.revision)
        val path = "$PATH/respond"
        val response = if (receipt != null) post(path, body.put("receipt", receipt))
            else signedIn().change(path, body.put("id", correction.id))
        if (!response.optBoolean("updated")) throw MemberFailure("INVALID_RESPONSE")
    }

    /** The member's own reports. */
    fun mine(page: Int): CorrectionPage {
        val response = signedIn().get(PATH, mapOf("page" to page.toString()))
        return decode {
            val items = response.getJSONArray("items")
            CorrectionPage(List(items.length()) { correction(items.getJSONObject(it)) }, response.getInt("page"),
                response.getBoolean("hasNextPage"))
        }
    }

    private fun signedIn() = member ?: throw MemberFailure("AUTHENTICATION_REQUIRED", 401)

    // These routes read no Idempotency-Key: the receipt and the revision make a repeat safe.
    private fun MemberApi.change(path: String, body: JSONObject) = send("POST", path, body, UUID.randomUUID().toString())

    private fun CorrectionText.json() = JSONObject().put("explanation", explanation.trim())
        .apply { if (source.isNotBlank()) put("sourceUrl", source.trim()) }

    private fun post(path: String, body: JSONObject): JSONObject {
        val request = Request.Builder().url(baseUrl.trimEnd('/') + path).header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val (status, raw) = try {
            anyone.newCall(request).execute().use { response ->
                val source = response.body?.source() ?: throw MemberFailure("INVALID_RESPONSE", response.code)
                if (source.request(MAX_BODY_BYTES + 1)) throw MemberFailure("INVALID_RESPONSE", response.code)
                response.code to source.readUtf8()
            }
        } catch (_: IOException) { throw MemberFailure("OFFLINE") }
        val json = try { JSONObject(raw) } catch (_: JSONException) { null }
        if (status in 200..299) return json ?: throw MemberFailure("INVALID_RESPONSE", status)
        val code = json?.optJSONObject("error")?.optString("code").orEmpty()
        throw MemberFailure(if (Regex("[A-Z0-9_]{1,80}").matches(code)) code else "REQUEST_FAILED", status)
    }

    private fun correction(row: JSONObject): Correction {
        val patch = row.optJSONObject("provider_answer")?.optJSONObject("patch")
        val contact = patch?.optJSONObject("contact")
        val changes = listOf("name", "openHours", "eligibilityNotes")
            .mapNotNull { field -> patch?.takeIf { it.has(field) }?.let { field to it.getString(field) } } +
            contact?.let { listOf("url" to it.getString("url"), "phone" to it.optString("phone")) }.orEmpty()
        return Correction(row.getString("id"), row.getString("resource_uri"), row.getString("explanation"),
            row.getString("status"), row.getInt("revision"), if (row.isNull("response")) "" else row.getString("response"),
            changes)
    }

    // A parser's message can quote the response, so none of it is kept.
    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) {
        throw MemberFailure("INVALID_RESPONSE")
    }

    private companion object { const val MAX_BODY_BYTES = 1024 * 1024L }
}
