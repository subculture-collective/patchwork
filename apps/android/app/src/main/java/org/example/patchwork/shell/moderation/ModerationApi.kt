package org.example.patchwork.shell.moderation

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONArray
import org.json.JSONObject

/** A word the server uses. UNKNOWN stands for one that this version of the app does not know. */
interface Wire { val wire: String }
enum class CaseStatus(override val wire: String) : Wire { QUEUED("queued"), RESOLVED("resolved"), UNKNOWN("") }
enum class Visibility(override val wire: String) : Wire { VISIBLE("visible"), DELISTED("delisted"), SUSPENDED("suspended"), UNKNOWN("") }
enum class Appeal(override val wire: String) : Wire {
    NONE("none"), PENDING("pending"), UNDER_REVIEW("under-review"), UPHELD("upheld"), REJECTED("rejected"), UNKNOWN("")
}
enum class Priority(override val wire: String) : Wire { URGENT("urgent"), HIGH("high"), NORMAL("normal"), LOW("low"), UNKNOWN("") }
enum class SubjectType(override val wire: String) : Wire {
    AID_POST("aid-post"), RESOURCE("directory-resource"), CONVERSATION("conversation"), OTHER("other"), UNKNOWN("")
}
enum class Origin(override val wire: String) : Wire {
    VISITOR("visitor-created"), SOURCED("sourced-public"), SYNTHETIC("synthetic"), UNKNOWN("")
}
enum class CaseAction(override val wire: String) : Wire {
    REOPEN("reopen"), SUSPEND("suspend-visibility"), DELIST("delist"), RESTORE("restore-visibility"),
    OPEN_APPEAL("open-appeal"), REVIEW_APPEAL("start-appeal-review"),
    UPHOLD_APPEAL("resolve-appeal-upheld"), REJECT_APPEAL("resolve-appeal-rejected"), UNKNOWN("")
}
enum class PauseReason(override val wire: String) : Wire {
    PRIVACY("privacy"), AUTHORIZATION("authorization"), ABUSE("abuse"), INTEGRITY("integrity"),
    BACKLOG("moderation-backlog"), MONITORING("monitoring"), BACKUP("backup"), UNKNOWN("")
}

inline fun <reified T> read(word: String?): T where T : Enum<T>, T : Wire =
    enumValues<T>().find { it.wire == word && it.name != "UNKNOWN" } ?: enumValueOf("UNKNOWN")

data class CaseState(val status: CaseStatus, val visibility: Visibility, val appeal: Appeal) {
    val known get() = status != CaseStatus.UNKNOWN && visibility != Visibility.UNKNOWN && appeal != Appeal.UNKNOWN
}

/** What was reported and where the case stands. The words in it are other people's: never keep or log them. */
data class Case(val uri: String, val type: SubjectType, val reasons: List<String>, val newEvidence: Boolean,
    val state: CaseState, val priority: Priority, val label: String?, val origin: Origin, val reports: Int,
    val requestedAt: String, val updatedAt: String) {
    override fun toString() = "Case(redacted)"
}

class AuditEntry(val id: String, val action: CaseAction, val actor: String, val reason: String, val at: String,
    val key: String, val before: CaseState, val after: CaseState)

/** Where [action] leads, as `applyModerationTransition` decides on the server. Null when it would be refused. */
fun CaseState.after(action: CaseAction, newEvidence: Boolean): CaseState? {
    val appealing = appeal == Appeal.PENDING || appeal == Appeal.UNDER_REVIEW
    return when (action) {
        CaseAction.REOPEN -> copy(status = CaseStatus.QUEUED).takeIf { status == CaseStatus.RESOLVED && newEvidence && !appealing }
        CaseAction.DELIST -> copy(status = CaseStatus.RESOLVED, visibility = Visibility.DELISTED)
        CaseAction.SUSPEND -> copy(status = CaseStatus.RESOLVED, visibility = Visibility.SUSPENDED)
        CaseAction.RESTORE -> copy(status = if (appealing) CaseStatus.QUEUED else CaseStatus.RESOLVED, visibility = Visibility.VISIBLE)
        CaseAction.OPEN_APPEAL -> copy(status = CaseStatus.QUEUED, appeal = Appeal.PENDING)
        CaseAction.REVIEW_APPEAL -> copy(status = CaseStatus.QUEUED, appeal = Appeal.UNDER_REVIEW).takeIf { appeal == Appeal.PENDING }
        CaseAction.UPHOLD_APPEAL -> copy(status = CaseStatus.RESOLVED, appeal = Appeal.UPHELD).takeIf { appealing }
        CaseAction.REJECT_APPEAL -> CaseState(CaseStatus.RESOLVED, Visibility.VISIBLE, Appeal.REJECTED).takeIf { appealing }
        CaseAction.UNKNOWN -> null
    }.takeIf { known }
}

/** The actions the web console shows in this state, less the ones the server would refuse. */
fun Case.offered(): List<CaseAction> = CaseAction.entries.filter { action ->
    state.after(action, newEvidence) != null && when (action) {
        CaseAction.SUSPEND -> state.visibility != Visibility.SUSPENDED
        CaseAction.DELIST -> state.visibility != Visibility.DELISTED
        CaseAction.RESTORE -> state.visibility != Visibility.VISIBLE
        CaseAction.OPEN_APPEAL -> state.appeal == Appeal.NONE
        CaseAction.UPHOLD_APPEAL, CaseAction.REJECT_APPEAL -> state.appeal == Appeal.UNDER_REVIEW
        else -> true
    }
}

/** One confirmed decision. It never changes, so sending it again after a lost answer is the same request. */
class Decision(val uri: String, val action: CaseAction, val reason: String, val seen: String, at: Instant = Instant.now()) {
    val key = UUID.randomUUID().toString()
    val occurredAt: String = milliseconds.format(at)
    override fun toString() = "Decision(redacted)"

    private companion object {
        val milliseconds: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
    }
}

/** Whether Patchwork is read-only, as the server says. [override] is set by its operators and ends only there. */
data class Maintenance(val active: Boolean, val override: Boolean, val reasons: List<PauseReason>, val message: String,
    val updatedAt: String)

/** Someone changed the case after the moderator saw it. Nothing was applied. */
const val CASE_CHANGED = "MODERATION_CASE_CHANGED"
const val CASE_MISSING = "QUEUE_ITEM_NOT_FOUND"
const val PAUSE_STEP_UP = "MAINTENANCE_STEP_UP_REQUIRED"
const val PAUSE_OVERRIDE = "MAINTENANCE_ENVIRONMENT_OVERRIDE_ACTIVE"
const val PUBLIC_MESSAGE_MAX = 300

class ModerationApi(private val api: MemberApi) {
    // The queue has no pages, so it can be larger than other answers.
    fun queue(): List<Case> = decoded { list(JSONObject(String(api.download("/moderation/queue"), Charsets.UTF_8)), ::case) }

    fun case(uri: String): Case = ask("/moderation/state", uri).let { decoded { case(it.getJSONObject("item")) } }

    /** Newest first. */
    fun audit(uri: String): List<AuditEntry> = ask("/moderation/audit", uri).let { decoded { list(it, ::entry).reversed() } }

    fun decide(decision: Decision): Case {
        val answer = api.send("POST", "/moderation/policy/apply", JSONObject().put("subjectUri", decision.uri)
            .put("action", decision.action.wire).put("reason", decision.reason).put("occurredAt", decision.occurredAt)
            .put("expectedUpdatedAt", decision.seen), decision.key)
        return decoded { case(answer.getJSONObject("item")) }
    }

    fun maintenance(): Maintenance = api.get("/maintenance").let { decoded {
        val state = it.getJSONObject("maintenance")
        Maintenance(state.getBoolean("active"), state.getBoolean("environmentOverride"),
            strings(state.getJSONArray("reasonCodes")).map { word -> read<PauseReason>(word) },
            state.getString("publicMessage"), state.getString("updatedAt"))
    } }

    fun pause(reasons: Set<PauseReason>, message: String) {
        api.send("POST", "/maintenance/declare", JSONObject().put("reasonCodes", JSONArray(reasons.sorted().map { it.wire }))
            .put("publicMessage", message), UUID.randomUUID().toString())
    }

    fun resume() { api.send("POST", "/maintenance/resume", JSONObject(), UUID.randomUUID().toString()) }

    /** The server repeats its first answer for a key, so each time we look needs a new one. */
    private fun ask(path: String, uri: String) =
        api.send("POST", path, JSONObject().put("subjectUri", uri), UUID.randomUUID().toString())

    private fun case(item: JSONObject): Case {
        val newEvidence = item.optBoolean("needsTriage")
        val codes = item.optJSONArray("reasonCodes")?.let(::strings).orEmpty()
        return Case(item.getString("subjectUri"), read(item.optString("subjectType")),
            // A kept mark whose case details were deleted has no reason left.
            if (newEvidence || codes.isEmpty()) listOf(item.getString("latestReason")).filter { it.isNotBlank() } else codes, newEvidence, state(item),
            read(item.optString("priority").ifEmpty { "normal" }),
            (item.optJSONObject("safePreview")?.opt("label") as? String)?.takeIf { it.isNotBlank() },
            read(item.optString("recordOrigin")), item.optInt("reportCount"), item.getString("requestedAt"), item.getString("updatedAt"))
    }

    private fun state(json: JSONObject) =
        CaseState(read(json.optString("queueStatus")), read(json.optString("visibility")), read(json.optString("appealState")))

    private fun entry(json: JSONObject) = AuditEntry(json.getString("actionId"), read(json.optString("action")),
        json.getString("actorDid"), json.getString("reason"), json.getString("occurredAt"), json.optString("idempotencyKey"),
        state(json.getJSONObject("previousState")), state(json.getJSONObject("nextState")))

    private fun <T> list(answer: JSONObject, read: (JSONObject) -> T): List<T> =
        answer.getJSONArray("results").let { items -> List(items.length()) { read(items.getJSONObject(it)) } }

    private fun strings(array: JSONArray) = List(array.length()) { array.getString(it) }

    /** What could not be read is not repeated in the failure, because it may be private. */
    private fun <T> decoded(read: () -> T): T = try { read() } catch (failure: MemberFailure) { throw failure }
        catch (_: Exception) { throw MemberFailure("INVALID_RESPONSE") }
}
