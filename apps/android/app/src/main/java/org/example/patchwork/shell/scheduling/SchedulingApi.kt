package org.example.patchwork.shell.scheduling

import java.time.DateTimeException
import java.time.Instant
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONException
import org.json.JSONObject

/** A status this version of the app does not know is [UNKNOWN], which allows nothing. */
enum class WindowStatus(val wire: String) {
    PROPOSED("proposed"), CONFIRMED("confirmed"), DECLINED("declined"), CANCELLED("cancelled"), EXPIRED("expired"),
    UNKNOWN("")
}

/**
 * The one time window of a connection. [timezone] is the name of the zone it was proposed in, and [canPropose]
 * whether the server lets this member write the next proposal.
 */
class Window(val connectionId: String, val proposer: String, val recipient: String, val start: Instant, val end: Instant,
    val timezone: String, val status: WindowStatus, val version: Int, val canPropose: Boolean) {
    // It is private, and this may reach a log.
    override fun toString() = "Window(redacted)"
}

enum class Decision(val wire: String, val result: WindowStatus) {
    ACCEPT("accept", WindowStatus.CONFIRMED), DECLINE("decline", WindowStatus.DECLINED),
    CANCEL("cancel", WindowStatus.CANCELLED)
}

/** A change to send. Equal commands are the same change, so they repeat one key. */
sealed interface Command {
    val connectionId: String

    data class Propose(override val connectionId: String, val startAt: String, val endAt: String, val timezone: String,
        val expectedVersion: Int?) : Command

    data class Decide(override val connectionId: String, val decision: Decision, val expectedVersion: Int) : Command

    /** Whether [window], as the server has it now, shows this change made by [did]. */
    fun landed(window: Window?, did: String): Boolean = window != null && when (this) {
        is Propose -> window.version == (expectedVersion ?: 0) + 1 && window.proposer == did &&
            window.timezone == timezone && window.start == instant(startAt) && window.end == instant(endAt)
        is Decide -> window.version == expectedVersion + 1 && window.status == decision.result
    }
}

private fun instant(value: String): Instant = java.time.OffsetDateTime.parse(value).toInstant()

/** Requests for time windows. Every call blocks. Nothing here carries a place. */
class SchedulingApi(private val api: MemberApi, val did: String) {
    /** The windows of all this member's connections. */
    fun windows(): List<Window> {
        val response = api.get("/coordination/windows")
        return decode {
            val rows = response.getJSONArray("windows")
            List(rows.length()) { window(rows.getJSONObject(it)) }
        }
    }

    fun send(command: Command, key: String): Window {
        val body = JSONObject().put("connectionId", command.connectionId)
        val response = when (command) {
            is Command.Propose -> {
                body.put("startAt", command.startAt).put("endAt", command.endAt).put("timezone", command.timezone)
                command.expectedVersion?.let { body.put("expectedVersion", it) }
                api.send("POST", "/coordination/windows", body, key)
            }
            is Command.Decide -> api.send("POST", "/coordination/window-decisions",
                body.put("action", command.decision.wire).put("expectedVersion", command.expectedVersion), key)
        }
        return decode { window(response.getJSONObject("window")).also { require(it.connectionId == command.connectionId) } }
    }

    /** Only a window that names this member is shown. */
    private fun window(row: JSONObject): Window {
        val proposer = row.getString("proposerDid")
        val recipient = row.getString("recipientDid")
        require(proposer == did || recipient == did)
        val status = row.getString("status").let { name -> WindowStatus.entries.find { it.wire == name } } ?: WindowStatus.UNKNOWN
        return Window(row.getString("connectionId"), proposer, recipient, Instant.parse(row.getString("startAt")),
            Instant.parse(row.getString("endAt")), row.getString("timezone"), status, row.getInt("version"),
            row.getBoolean("canPropose") && status != WindowStatus.UNKNOWN)
    }

    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) {
        throw MemberFailure("INVALID_RESPONSE", 200)
    } catch (_: IllegalArgumentException) { throw MemberFailure("INVALID_RESPONSE", 200) }
    catch (_: DateTimeException) { throw MemberFailure("INVALID_RESPONSE", 200) }
}
