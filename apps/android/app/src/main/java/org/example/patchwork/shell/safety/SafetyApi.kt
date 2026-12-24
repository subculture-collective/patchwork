package org.example.patchwork.shell.safety

import androidx.annotation.StringRes
import java.io.IOException
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.DiscoveryFailure
import org.example.patchwork.shell.discovery.PublicApi
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONException
import org.json.JSONObject

/** The reasons the server accepts, in the web form's order. */
enum class ReportReason(val wire: String, @StringRes val label: Int) {
    SPAM("spam", R.string.safety_reason_spam), ABUSE("abuse", R.string.safety_reason_abuse),
    FRAUD("fraud", R.string.safety_reason_fraud), OTHER("other", R.string.safety_reason_other)
}

const val DETAILS_MAX = 1000

private val record = Regex("at://(did:[^/]+)/[^/]+/[^/]+")

/** Who published the record at [uri], or null when it is not one the server takes a report about. */
fun author(uri: String): String? = record.matchEntire(uri)?.groupValues?.get(1)

/** Both calls answer whether this was new. The server applies a repeated key once. */
class SafetyApi(private val api: MemberApi) {
    fun report(uri: String, reason: ReportReason, details: String, key: String): Boolean =
        send("/reports", "reportId", key, JSONObject().put("subjectUri", uri).put("reason", reason.wire)
            .apply { if (details.isNotBlank()) put("details", details.trim()) })

    fun block(did: String, key: String): Boolean =
        send("/blocks", "blockId", key, JSONObject().put("subjectDid", did))

    private fun send(path: String, id: String, key: String, body: JSONObject): Boolean {
        val answer = api.send("POST", path, body, key)
        try {
            answer.getString(id)
            return answer.getBoolean("created")
        } catch (_: JSONException) { throw MemberFailure("INVALID_RESPONSE", 200) }
    }
}

/** UNCLEAR: the server answered, but not in a way this app can read. UNREACHABLE: it did not answer. */
enum class Service { UNCHECKED, RUNNING, PAUSED, UNCLEAR, UNREACHABLE }

/** [message] is what moderators wrote about a pause. */
data class ServiceState(val service: Service = Service.UNCHECKED, val message: String = "", val checking: Boolean = false)

/** Whether changes are paused. Anyone may ask, so no session is sent. Call it off the UI thread. */
fun serviceState(api: PublicApi): ServiceState = try {
    val status = api.get(api.url("/status").build()).getJSONObject("maintenance")
    // Only a real true or false counts. Anything else must not pass for normal service.
    when (status.opt("active")) {
        true -> ServiceState(Service.PAUSED, (status.opt("publicMessage") as? String).orEmpty().trim().take(300))
        false -> ServiceState(Service.RUNNING)
        else -> ServiceState(Service.UNCLEAR)
    }
} catch (_: DiscoveryFailure) { ServiceState(Service.UNCLEAR) } catch (_: JSONException) { ServiceState(Service.UNCLEAR) }
catch (_: IOException) { ServiceState(Service.UNREACHABLE) }
