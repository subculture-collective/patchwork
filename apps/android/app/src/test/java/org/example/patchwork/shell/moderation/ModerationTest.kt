package org.example.patchwork.shell.moderation

import java.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import okhttp3.mockwebserver.MockResponse
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.AuthPhase
import org.example.patchwork.shell.auth.AuthState
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.after
import org.example.patchwork.shell.profile.ProfileServer
import org.example.patchwork.shell.profile.fixture
import org.example.patchwork.shell.profile.wire
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Stands in for the phone's prompt. With [answer] null the prompt stays open until the test answers it. */
class FakeLock(override var secure: Boolean = true, var answer: Boolean? = true) : DeviceLock {
    val asked = mutableListOf<(Boolean) -> Unit>()
    var dismissed = 0
    override fun ask(answer: (Boolean) -> Unit): () -> Unit {
        asked += answer
        this.answer?.let(answer)
        return { dismissed++ }
    }
}

class UnlockGateTest {
    private var now = 0L
    private val gate = UnlockGate { now }
    private val lock = FakeLock()
    private var sent = 0
    private val problems = mutableListOf<UnlockProblem>()
    private fun pass() = gate.pass(lock, { problems += it }) { sent++ }

    @Test fun anUnlockCountsForFiveMinutes() {
        pass()
        now = UNLOCK_WINDOW_MS
        pass()
        assertEquals(1, lock.asked.size)
        now = UNLOCK_WINDOW_MS + 1
        pass()
        assertEquals(2, lock.asked.size)
        assertEquals(3, sent)
    }

    @Test fun aRefusedPromptOrAPhoneWithoutAScreenLockSendsNothing() {
        lock.answer = false
        pass()
        lock.secure = false
        pass()
        assertEquals(listOf(UnlockProblem.NOT_UNLOCKED, UnlockProblem.NO_SCREEN_LOCK), problems)
        assertEquals(1, lock.asked.size)
        // Taking the screen lock away also ends an unlock that is still fresh.
        lock.secure = true; lock.answer = true
        pass()
        lock.secure = false
        pass()
        assertEquals(1, sent)
        assertEquals(UnlockProblem.NO_SCREEN_LOCK, problems.last())
    }

    @Test fun aLateAnswerDoesNothingAndIsNotAnUnlock() {
        lock.answer = null
        pass()
        gate.cancel()
        assertEquals(1, lock.dismissed)
        lock.asked.single()(true)
        assertEquals(0, sent)
        // Only the newest of two prompts counts, and only once.
        pass(); pass()
        lock.asked[1](true)
        assertEquals(0, sent)
        lock.asked[2](true); lock.asked[2](true)
        assertEquals(1, sent)
        assertEquals(emptyList<UnlockProblem>(), problems)
    }
}

class ModerationTest {
    /** Holds each request back until the test lets it run. */
    private class Held : CoroutineDispatcher() {
        val waiting = ArrayDeque<Runnable>()
        var holding = false
        override fun dispatch(context: CoroutineContext, block: Runnable) { if (holding) waiting += block else block.run() }
        fun run() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }
    }

    private val server = ProfileServer()
    private val held = Held()
    private var elapsed = 0L
    private val lock = FakeLock()
    private val model = ModerationViewModel(ModerationApi(server.api), server.scope(), held, UnlockGate { elapsed })
    private val refusals = fixture("moderation-refusals")
    private val queue = fixture("moderation-queue")
    private val post = queue.getJSONArray("results").getJSONObject(0)
    private val decided = fixture("moderation-decided")
    private val audit = fixture("moderation-audit")
    private val conflict = fixture("moderation-conflict")
    private val nothing = JSONObject().put("total", 0).put("results", JSONArray())
    private val open get() = model.state.open!!

    @After fun stop() = server.stop()

    private fun refuse(name: String) = refusals.getJSONObject(name).let { server.refuse(it.getString("code"), it.getInt("status")) }
    private fun item(case: JSONObject) = JSONObject().put("item", case)
    private fun answerCase(case: JSONObject = item(post), entries: JSONObject = nothing) { server.answer(case); server.answer(entries) }
    private fun openPost() {
        server.answer(queue)
        model.start()
        answerCase()
        model.open(model.state.queue!!.first())
        repeat(3) { server.sent() }
    }
    private fun decide(action: CaseAction = CaseAction.DELIST) {
        model.edit("  Fictional reason ")
        model.ask(action)
        model.confirm(lock)
    }
    private fun auditWithKey(key: String) = JSONObject(audit.toString()).apply { getJSONArray("results").getJSONObject(0).put("idempotencyKey", key) }

    @Test fun everyStateAllowsWhatTheServerAllows() {
        val table = fixture("moderation-transitions")
        val actions = table.getJSONArray("actions").let { List(it.length()) { i -> read<CaseAction>(it.getString(i)) } }
        assertEquals(CaseAction.entries.toSet() - CaseAction.UNKNOWN, actions.toSet())
        fun state(words: JSONArray) = CaseState(read(words.getString(0)), read(words.getString(1)), read(words.getString(2)))
        val cases = table.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val before = state(case.getJSONArray("state"))
            assertTrue(before.known)
            val evidence = case.getBoolean("needsTriage")
            val next = case.getJSONArray("next")
            actions.forEachIndexed { a, action ->
                assertEquals("$before $evidence $action", next.optJSONArray(a)?.let(::state), before.after(action, evidence))
            }
        }
    }

    /** The conditions of the buttons in apps/web/src/routes/moderation.tsx. */
    private fun web(case: Case) = buildSet {
        if (case.newEvidence) add(CaseAction.REOPEN)
        if (case.state.visibility != Visibility.SUSPENDED) add(CaseAction.SUSPEND)
        if (case.state.visibility != Visibility.DELISTED) add(CaseAction.DELIST)
        if (case.state.visibility != Visibility.VISIBLE) add(CaseAction.RESTORE)
        if (case.state.appeal == Appeal.NONE) add(CaseAction.OPEN_APPEAL)
        if (case.state.appeal == Appeal.PENDING) add(CaseAction.REVIEW_APPEAL)
        if (case.state.appeal == Appeal.UNDER_REVIEW) { add(CaseAction.UPHOLD_APPEAL); add(CaseAction.REJECT_APPEAL) }
    }

    @Test fun theActionsAreTheWebOnesLessThoseTheServerRefuses() {
        val base = ModerationApi(server.apply { answer(queue) }.api).queue().first()
        for (status in CaseStatus.entries - CaseStatus.UNKNOWN) for (mark in Visibility.entries - Visibility.UNKNOWN)
            for (appeal in Appeal.entries - Appeal.UNKNOWN) for (evidence in listOf(false, true)) {
                val case = base.copy(state = CaseState(status, mark, appeal), newEvidence = evidence)
                assertEquals(web(case).filter { case.state.after(it, evidence) != null }.toSet(), case.offered().toSet())
            }
        // A state from a newer server is never treated as one the app knows.
        assertEquals(emptyList<CaseAction>(), base.copy(state = base.state.copy(appeal = Appeal.UNKNOWN)).offered())
    }

    @Test fun aMarkIsSaidToHideOnlyWhatItHides() {
        val base = ModerationApi(server.apply { answer(queue) }.api).queue().first()
        fun effects(uri: String) = base.copy(uri = uri).let { listOf(it.effect(CaseAction.DELIST), it.effect(CaseAction.SUSPEND)) }
        for (kind in listOf("aid.post", "directory.resource", "volunteer.profile"))
            assertEquals(kind, listOf(R.string.moderation_delist_effect, R.string.moderation_suspend_effect),
                effects("at://did:example:a/app.patchwork.$kind/one"))
        // An account, a conversation, a group and addresses this version does not know.
        for (uri in listOf("did:example:a", "at://did:example:a", "conversation:fictional", "at://did:example:a/app.patchwork.conversation/one",
            "at://did:example:a/app.patchwork.group/one", "at://did:example:a/app.patchwork.aid.postscript/one", "app.patchwork.aid.post", ""))
            assertEquals(uri, List(2) { R.string.moderation_mark_only_effect }, effects(uri))
    }

    @Test fun theQueueIsReadAndFiltered() {
        server.answer(queue)
        model.start()
        assertEquals("GET /api/moderation/queue", server.sent().line)
        val (first, second, third) = model.state.queue!!
        assertEquals("Fictional request: https://example.org/ride", first.label)
        assertEquals(listOf("contact-details"), first.reasons)
        assertEquals(CaseState(CaseStatus.QUEUED, Visibility.DELISTED, Appeal.UNDER_REVIEW), second.state)
        assertNull(second.label)
        // New evidence shows the newest reason, as on the web.
        assertEquals(listOf("user-report:spam"), third.reasons)
        fun found(filters: Filters) = model.state.queue!!.filter(filters::match)
        assertEquals(listOf(first, second, third), found(Filters()))
        assertEquals(listOf(first, second, third), found(Filters(status = CaseStatus.QUEUED)))
        assertEquals(listOf(third), found(Filters(status = CaseStatus.RESOLVED)))
        assertEquals(listOf(second), found(Filters(priority = Priority.HIGH)))
        assertEquals(listOf(third), found(Filters(appeal = Appeal.REJECTED)))
        assertEquals(listOf(second), found(Filters(type = SubjectType.RESOURCE)))
        assertEquals(emptyList<Case>(), found(Filters(priority = Priority.HIGH, type = SubjectType.AID_POST)))
        assertFalse("${model.state}$first${open(first)}".contains("ictional"))
    }
    private fun open(case: Case) = OpenCase(case.uri, case, reason = "Fictional reason")

    @Test fun aWordFromANewerServerIsNotMistakenForAKnownOne() {
        val odd = JSONObject(queue.toString()).apply {
            getJSONArray("results").getJSONObject(0).put("priority", "extreme").put("visibility", "blurred").put("subjectType", "poem")
        }
        server.answer(odd)
        val case = ModerationApi(server.api).queue().first()
        assertEquals(Priority.UNKNOWN, case.priority)
        assertEquals(SubjectType.UNKNOWN, case.type)
        assertFalse(case.state.known)
        server.answer(JSONObject().put("results", JSONArray().put(JSONObject())))
        model.start()
        assertEquals("INVALID_RESPONSE", model.state.failure)
        assertNull(model.state.queue)
    }

    @Test fun aKeptMarkWithoutItsCaseDetailsCanStillBeRemoved() {
        val kept = JSONObject(queue.toString()).apply {
            getJSONArray("results").getJSONObject(0).put("latestReason", "").put("reasonCodes", JSONArray()).put("needsTriage", false)
                .put("reportCount", 0).put("queueStatus", "resolved").put("visibility", "suspended").put("appealState", "none")
        }
        server.answer(kept)
        val case = ModerationApi(server.api).queue().first()
        assertEquals(emptyList<String>(), case.reasons)
        assertTrue(CaseAction.RESTORE in case.offered())
    }

    @Test fun aDecisionSaysWhichVersionWasSeenAndNeedsAReason() {
        openPost()
        model.ask(CaseAction.DELIST)
        assertNull(open.asking)
        model.edit("Fictional reason")
        model.ask(CaseAction.RESTORE)
        assertNull(open.asking)
        server.answer(decided)
        answerCase(decided, audit)
        decide()
        val sent = server.sent()
        assertEquals("POST /api/moderation/policy/apply", sent.line)
        assertEquals(setOf("subjectUri", "action", "reason", "occurredAt", "expectedUpdatedAt"), sent.body!!.keys().asSequence().toSet())
        assertEquals("delist", sent.body!!.getString("action"))
        assertEquals("Fictional reason", sent.body!!.getString("reason"))
        assertEquals(post.getString("updatedAt"), sent.body!!.getString("expectedUpdatedAt"))
        assertTrue(Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z").matches(sent.body!!.getString("occurredAt")))
        assertNotNull(sent.key)
        assertEquals(CaseNotice.RECORDED, open.notice)
        assertEquals("", open.reason)
        assertEquals(Visibility.DELISTED, open.case!!.state.visibility)
        assertEquals("Fictional reason: it asks for payment first", open.audit!!.single().reason)
    }

    @Test fun aCaseSomeoneElseDecidedShowsTheirDecisionAndSendsNothingAgain() {
        openPost()
        server.answer(conflict.getJSONObject("body"), conflict.getInt("status"))
        answerCase(decided, audit)
        decide(CaseAction.SUSPEND)
        assertEquals(CaseNotice.DECIDED_BY_OTHER, open.notice)
        assertEquals(CaseAction.DELIST, open.other!!.action)
        assertEquals("did:example:fictional-moderator", open.other!!.actor)
        assertEquals("Fictional reason", open.reason.trim())
        assertNull(open.unanswered)
        assertEquals(6, server.requests)
        model.sendAgain(lock)
        assertEquals(6, server.requests)
        // A new decision is about the case as it is now, with a key of its own.
        val old = server.sent().key
        repeat(2) { server.sent() }
        server.answer(decided); answerCase(decided, audit)
        decide(CaseAction.RESTORE)
        val next = server.sent()
        assertNotEquals(old, next.key)
        assertEquals("2026-12-24T09:00:00.000Z", next.body!!.getString("expectedUpdatedAt"))
    }

    @Test fun aConflictWithoutADecisionIsANewReportAndIsToldEvenWhenTheCaseCannotBeRead() {
        openPost()
        server.answer(conflict.getJSONObject("body"), 409)
        answerCase(item(JSONObject(post.toString()).put("updatedAt", "2026-12-24T09:30:00.000Z").put("reportCount", 2)))
        decide()
        assertEquals(CaseNotice.NEW_REPORT, open.notice)
        server.answer(conflict.getJSONObject("body"), 409)
        server.drop()
        decide()
        assertEquals(CaseNotice.CHANGED, open.notice)
        assertEquals("OFFLINE", open.failure)
        assertFalse(open.ready)
    }

    @Test fun aLostAnswerIsSentAgainAsTheSameRequest() {
        openPost()
        server.drop()
        decide()
        assertEquals(CaseNotice.UNANSWERED, open.notice)
        // Nothing else can be decided until this one is settled.
        model.ask(CaseAction.SUSPEND)
        assertNull(open.asking)
        // A refusal now says nothing about the first attempt.
        server.refuse("SESSION_EXPIRED", 401)
        model.sendAgain(lock)
        assertEquals(CaseNotice.UNANSWERED, open.notice)
        server.answer(decided); answerCase(decided, audit)
        model.sendAgain(lock)
        assertEquals(CaseNotice.RECORDED, open.notice)
        val attempts = List(3) { server.sent() }
        assertEquals(1, attempts.map { it.key }.toSet().size)
        assertEquals(1, attempts.map { wire(it.body) }.toSet().size)
    }

    @Test fun lookingAgainSettlesALostAnswer() {
        openPost()
        server.answer(MockResponse().setResponseCode(502).setBody("<html></html>"))
        decide()
        val key = server.sent().key!!
        answerCase()
        model.lookAgain()
        assertEquals("still unknown", CaseNotice.UNANSWERED, open.notice)
        answerCase(decided, auditWithKey(key))
        model.lookAgain()
        assertEquals(CaseNotice.RECORDED, open.notice)
        assertNull(open.unanswered)
        assertEquals("", open.reason)
    }

    @Test fun lookingAgainFindsThatSomeoneElseWasFaster() {
        openPost()
        server.drop()
        decide(CaseAction.SUSPEND)
        answerCase(decided, audit)
        model.lookAgain()
        assertEquals(CaseNotice.DECIDED_BY_OTHER, open.notice)
        assertNull(open.unanswered)
    }

    @Test fun aServerErrorIsNotSentAgainBecauseTheServerWouldRepeatIt() {
        openPost()
        server.refuse("INTERNAL_ERROR", 500)
        decide()
        assertFalse(open.resend)
        val sent = server.requests
        model.sendAgain(lock)
        assertEquals(sent, server.requests)
        answerCase()
        model.lookAgain()
        assertEquals(CaseNotice.NOT_RECORDED, open.notice)
        assertTrue(open.ready)
    }

    @Test fun losingAccessInTheMiddleClearsEverything() {
        openPost()
        refuse("accessDenied")
        decide()
        assertEquals(ModerationState(denied = true), model.state)
        // Also while the queue or one case is read.
        model.leave()
        refuse("accessDenied")
        model.start()
        assertTrue(model.state.denied)
        model.leave()
        server.answer(queue)
        model.start()
        refuse("accessDenied")
        model.open(model.state.queue!!.first())
        assertEquals(ModerationState(denied = true), model.state)
        model.leave()
        refuse("accessDenied")
        model.showPause(true)
        assertEquals(ModerationState(denied = true), model.state)
        assertEquals(PauseState(), model.pause.state)
    }

    @Test fun aCaseThatIsGoneCannotBeDecided() {
        openPost()
        refuse("caseMissing")
        model.lookAgain()
        assertNull(open.case)
        assertFalse(open.ready)
    }

    @Test fun answersAfterSignOutChangeNothing() {
        openPost()
        held.holding = true
        decide()
        assertTrue(open.sending)
        model.leave()
        server.answer(decided)
        held.run()
        assertEquals(ModerationState(), model.state)
        // The same for the queue and the state of the service.
        model.start(); model.showPause(true)
        server.answer(queue); server.answer(fixture("service-status-paused"))
        model.leave()
        held.run()
        assertEquals(ModerationState(), model.state)
        assertEquals(PauseState(), model.pause.state)
    }

    @Test fun anUnlockAfterTheCaseClosedSendsNothing() {
        openPost()
        lock.answer = null
        decide()
        server.answer(queue)
        model.close()
        val sent = server.requests
        lock.asked.single()(true)
        assertEquals(sent, server.requests)
        assertNull(model.state.open)
        assertEquals(1, lock.dismissed)
    }

    @Test fun aDecisionWithoutAnUnlockIsNotSent() {
        openPost()
        lock.answer = false
        decide()
        assertEquals(CaseNotice.NOT_UNLOCKED, open.notice)
        lock.secure = false
        decide()
        assertEquals(CaseNotice.NO_SCREEN_LOCK, open.notice)
        assertNotNull(open.case)
        assertEquals(3, server.requests)
    }

    @Test fun theRoleComesWithTheSessionAndGoesWithIt() {
        val signedInAt = Instant.parse("2026-12-24T09:00:00Z")
        fun state(role: String?, did: String = "did:example:one") = AuthState(AuthPhase.READY, did, role = role, signedInAt = signedInAt)
        val signIn = { did: String -> Member(did, server.api) }
        val member = null.after(state("moderator"), signIn)!!
        assertTrue(moderationScreen.shown(member))
        assertEquals(signedInAt, member.signedInAt)
        assertTrue(member.renewed().moderates)
        assertSame(member, member.after(state("user"), signIn))
        assertFalse(moderationScreen.shown(member))
        for (role in listOf("admin", "super_admin")) assertTrue(member.after(state(role), signIn)!!.moderates)
        assertFalse(member.after(state(null, "did:example:two"), signIn)!!.moderates)
    }

    // ---- Pausing

    private val running = fixture("service-status-running")
    private val paused = fixture("service-status-paused")
    private val pause get() = model.pause
    private val request = fixture("moderation-pause-request")
    private fun readState(answer: JSONObject = running) { server.answer(answer); model.showPause(true); server.sent() }
    private fun askToPause() {
        pause.choose(PauseReason.BACKUP, true)
        pause.choose(PauseReason.INTEGRITY, true)
        pause.ask(PauseCommand.PAUSE, request.getString("publicMessage"))
        pause.confirm(lock)
    }

    @Test fun aPauseIsSentOnceAndTheStateIsReadAfterwards() {
        readState()
        pause.ask(PauseCommand.PAUSE, "Fictional message")
        assertNull("needs a reason", pause.state.asking)
        pause.choose(PauseReason.BACKUP, true)
        pause.ask(PauseCommand.PAUSE, "x".repeat(301))
        pause.ask(PauseCommand.PAUSE, "  ")
        pause.ask(PauseCommand.RESUME)
        assertNull(pause.state.asking)
        // The answer to the command is not taken for the state of the service.
        server.answer(running); server.answer(paused)
        askToPause()
        val sent = server.sent()
        assertEquals("POST /api/maintenance/declare", sent.line)
        assertEquals(wire(request), wire(sent.body))
        assertEquals("GET /api/maintenance", server.sent().line)
        assertTrue(pause.state.service!!.active)
        assertEquals(PauseNotice.SENT, pause.state.notice)
        server.answer(running); server.answer(running)
        pause.ask(PauseCommand.RESUME)
        pause.confirm(lock)
        val resume = server.sent()
        assertEquals("POST /api/maintenance/resume", resume.line)
        assertNotEquals(sent.key, resume.key)
        assertFalse(pause.state.service!!.active)
    }

    @Test fun anUnclearAnswerNeverSaysPausedOrRunning() {
        readState()
        server.drop(); server.drop()
        askToPause()
        assertEquals(PauseNotice.UNCLEAR, pause.state.notice)
        assertNull(pause.state.service)
        assertEquals("OFFLINE", pause.state.failure)
        server.answer(paused)
        pause.load()
        assertTrue(pause.state.service!!.active)
    }

    @Test fun anOldSignInPausesNothing() {
        readState()
        refuse("signInNotRecent"); server.answer(running)
        askToPause()
        assertEquals(PauseNotice.SIGN_IN_TOO_OLD, pause.state.notice)
        assertFalse(pause.state.service!!.active)
        assertEquals(Instant.parse("2026-12-24T09:05:00Z"), signInExpiry(Instant.parse("2026-12-24T09:00:00Z")))
        assertNull(signInExpiry(null))
    }

    @Test fun aPauseSetByTheOperatorsCannotBeResumed() {
        val override = fixture("maintenance-override")
        readState(override)
        assertTrue(pause.state.service!!.run { active && this.override })
        pause.ask(PauseCommand.RESUME)
        assertNull(pause.state.asking)
        // It can also begin after the state was read.
        server.answer(paused); pause.load()
        refuse("override"); server.answer(override)
        pause.ask(PauseCommand.RESUME); pause.confirm(lock)
        assertEquals(PauseNotice.OVERRIDE, pause.state.notice)
        assertTrue(pause.state.service!!.override)
    }

    @Test fun aPauseNeedsTheUnlockAndSharesIt() {
        readState()
        lock.answer = false
        askToPause()
        assertEquals(PauseNotice.NOT_UNLOCKED, pause.state.notice)
        assertEquals(1, server.requests)
        lock.answer = null
        askToPause()
        model.showPause(false)
        lock.asked.last()(true)
        assertEquals(1, server.requests)
        // An unlock for the pause also covers a decision a moment later.
        lock.answer = true
        readState()
        server.answer(paused); server.answer(paused)
        askToPause()
        val prompts = lock.asked.size
        repeat(2) { server.sent() }
        model.showPause(false)
        openPost()
        server.answer(decided); answerCase(decided, audit)
        decide()
        assertEquals(prompts, lock.asked.size)
        assertEquals(CaseNotice.RECORDED, open.notice)
    }
}
