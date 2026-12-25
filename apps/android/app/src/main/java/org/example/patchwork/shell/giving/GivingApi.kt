package org.example.patchwork.shell.giving

import org.example.patchwork.shell.discovery.PublicApi
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The website's pages for giving and for managing gifts. The app takes no payment and starts none. */
const val GIVE_PATH = "/support"
const val MANAGE_PATH = "/settings"

/** Whether the server takes gifts now. Anyone may ask. Blocks, and throws when that cannot be checked. */
fun givingEnabled(api: PublicApi): Boolean = api.get(api.url("/support/tiers").build()).getBoolean("paymentsEnabled")

// Amounts and recipients are private. These are not data classes, because those print their fields.

/** A gift that was made once. */
class Gift(val recipient: String, val amountMinor: Long, val status: String, val createdAt: String)

/** A monthly gift. [periodEnd] is when it renews, or when it stops if [endsThen]. */
class MonthlyGift(val recipient: String, val amountMinor: Long, val status: String, val periodEnd: String?,
    val endsThen: Boolean)

/** [manageable] is true when the website has something for this member to manage. */
class GiftHistory(val gifts: List<Gift>, val monthly: List<MonthlyGift>, val manageable: Boolean)

/** The signed-in member's own gifts. Every call blocks. */
class GivingApi(private val api: MemberApi) {
    fun history(): GiftHistory {
        val response = api.get("/account/support")
        return try {
            GiftHistory(
                response.getJSONArray("donations").rows {
                    Gift(it.getString("recipientName"), it.dollarCents(), it.getString("status"), it.getString("createdAt"))
                },
                response.getJSONArray("subscriptions").rows {
                    MonthlyGift(it.getString("recipientName"), it.dollarCents(), it.getString("status"),
                        if (it.isNull("currentPeriodEnd")) null else it.getString("currentPeriodEnd"),
                        it.getBoolean("cancelAtPeriodEnd"))
                },
                response.getJSONArray("manageable").length() > 0)
        } catch (_: JSONException) {
            // A parser's message can quote the response, so none of it is kept.
            throw MemberFailure("INVALID_RESPONSE")
        }
    }
}

private fun <T> JSONArray.rows(read: (JSONObject) -> T): List<T> = List(length()) { read(getJSONObject(it)) }

/** The server's amounts are US cents. Another currency must not be shown as dollars. */
private fun JSONObject.dollarCents(): Long {
    if (getString("currency") != "usd") throw MemberFailure("INVALID_RESPONSE")
    return getLong("amountMinor")
}
