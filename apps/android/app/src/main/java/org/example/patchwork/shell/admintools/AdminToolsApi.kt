package org.example.patchwork.shell.admintools

import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.moderation.Wire
import org.example.patchwork.shell.moderation.read
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

enum class InvitationStatus(override val wire: String) : Wire {
    ACTIVE("active"), EXPIRED("expired"), REVOKED("revoked"), UNKNOWN("")
}
enum class LinkStatus(override val wire: String) : Wire {
    WAITING("waiting"), CONFIRMED("confirmed"), CORRECTED("corrected"), REVOKED("revoked"), EXPIRED("expired"), UNKNOWN("")
}
enum class DonationStatus(override val wire: String) : Wire {
    ONBOARDING("onboarding"), ACTIVE("active"), SUSPENDED("suspended"), CLOSED("closed"), UNKNOWN("")
}

/** One entry of a list. */
sealed interface AdminItem { val id: String }

/** The server never lists the code of an invitation or a link, only that it exists. */
data class Invitation(override val id: String, val expiresAt: String, val signups: Int, val status: InvitationStatus) : AdminItem
data class ProviderLink(override val id: String, val recipient: String, val page: String, val createdAt: String,
    val expiresAt: String, val status: LinkStatus) : AdminItem {
    override fun toString() = "ProviderLink(redacted)"
}
data class Recipient(override val id: String, val name: String, val status: DonationStatus, val reason: String?,
    val monthlyGifts: Int, val updatedAt: String) : AdminItem {
    override fun toString() = "Recipient(redacted)"
}

/** True while the entry's address works, so that it can be taken back. */
val AdminItem.open get() = when (this) {
    is Invitation -> status == InvitationStatus.ACTIVE
    is ProviderLink -> status == LinkStatus.WAITING || status == LinkStatus.CONFIRMED
    is Recipient -> false
}

/** What an administrator asks for, as they confirmed it. */
sealed interface Act
sealed interface Create : Act
data class CreateInvitation(val hours: Int) : Create
data class CreateLink(val listing: String, val recipient: String, val page: String) : Create {
    override fun toString() = "CreateLink(redacted)"
}
data class Revoke(val item: AdminItem) : Act
data class Suspend(val recipient: Recipient, val reason: String) : Act {
    override fun toString() = "Suspend(redacted)"
}
data class Restore(val recipient: Recipient, val reason: String) : Act {
    override fun toString() = "Restore(redacted)"
}

/** The address the server gives out once. It is held in memory only. [id] is its entry in the list. */
class Secret(val id: String, val url: String) {
    override fun toString() = "Secret(redacted)"
}

/** The server kept an earlier suspension with its reason, and recorded nothing new. */
const val ALREADY_SUSPENDED = "ALREADY_SUSPENDED"

/** The server checks the role on every call. None of these routes replays a change by its key. Every call blocks. */
class AdminToolsApi(private val api: MemberApi, private val webOrigin: String) {
    /** The newest 100. */
    fun invitations(): List<Invitation> = api.get("/admin/signup-invitations").let {
        decoded { it.getJSONArray("invitations").rows(::invitation) }
    }

    /** The newest 20 for one listing. */
    fun links(listing: String): List<ProviderLink> =
        api.get("/resource-corrections/links", mapOf("resourceUri" to listing)).let {
            decoded { it.getJSONArray("links").rows(::link) }
        }

    fun recipients(): List<Recipient> = api.get("/moderation/payment-recipients").let {
        decoded { it.getJSONArray("recipients").rows(::recipient) }
    }

    /** Returns the new address, or null when [act] makes none. */
    fun perform(act: Act): Secret? {
        when (act) {
            is CreateInvitation -> {
                val answer = post("/admin/signup-invitations", JSONObject().put("validForHours", act.hours))
                return decoded { secret(answer.getJSONObject("invitation").getString("inviteId"), answer.getString("url")) }
            }
            is CreateLink -> {
                val answer = post("/resource-corrections/links", JSONObject().put("resourceUri", act.listing)
                    .put("recipient", act.recipient).put("recipientUrl", act.page))
                // The part after "#" is not sent to a server when the provider opens the page.
                return decoded { secret(answer.getString("id"), "$webOrigin/confirm-listing#token=${answer.getString("token")}") }
            }
            is Revoke -> if (act.item is Invitation) {
                val answer = post("/admin/signup-invitations/revoke", JSONObject().put("inviteId", act.item.id))
                expect(decoded { invitation(answer.getJSONObject("invitation")) }.status == InvitationStatus.REVOKED)
            } else {
                val answer = post("/resource-corrections/links/revoke", JSONObject().put("id", act.item.id))
                expect(decoded { answer.getBoolean("revoked") })
            }
            is Suspend -> decide("suspend", act.recipient, act.reason).let {
                expect(it.status == DonationStatus.SUSPENDED)
                if (it.reason != act.reason) throw MemberFailure(ALREADY_SUSPENDED, 200)
            }
            is Restore -> expect(decide("restore", act.recipient, act.reason).status != DonationStatus.SUSPENDED)
        }
        return null
    }

    private fun decide(action: String, recipient: Recipient, reason: String): Recipient {
        val answer = post("/moderation/payment-recipients/$action", JSONObject().put("recipientId", recipient.id).put("reason", reason))
        return decoded { recipient(answer.getJSONObject("recipient")) }
    }

    private fun post(path: String, body: JSONObject) = api.send("POST", path, body, UUID.randomUUID().toString())

    private fun secret(id: String, url: String) = Secret(id, url).also { expect(url.toHttpUrlOrNull() != null) }

    private fun invitation(row: JSONObject) = Invitation(row.getString("inviteId"), row.getString("expiresAt"),
        row.getInt("successfulUseCount"), read(row.getString("status")))

    private fun link(row: JSONObject) = ProviderLink(row.getString("id"), row.getString("recipient"), row.getString("recipientUrl"),
        row.getString("createdAt"), row.getString("expiresAt"), read(row.getString("status")))

    private fun recipient(row: JSONObject) = Recipient(row.getString("recipientId"), row.getString("displayName"),
        read(row.getString("status")), if (row.isNull("suspensionReason")) null else row.getString("suspensionReason"),
        row.getInt("activeMonthlyGifts"), row.getString("updatedAt"))

    private fun <T> JSONArray.rows(read: (JSONObject) -> T): List<T> = List(length()) { read(getJSONObject(it)) }

    private fun expect(answered: Boolean) { if (!answered) throw MemberFailure("INVALID_RESPONSE") }

    // A parser's message can quote the response, so none of it is kept.
    private fun <T> decoded(read: () -> T): T = try { read() } catch (_: JSONException) { throw MemberFailure("INVALID_RESPONSE") }
}
