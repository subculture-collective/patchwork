package org.example.patchwork.shell.giving

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.PublicApi
import org.example.patchwork.shell.home.HomeViewModel
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class GivingTest {
    private val server = MockWebServer()
    // One address, not "localhost": after a dropped connection the client would otherwise try the other one.
    private val base get() = "http://127.0.0.1:${server.port}/api"
    private val api by lazy { GivingApi(MemberApi(base, { "s".repeat(43) }, {})) }
    // Unconfined runs every step, requests included, before the action returns.
    private val model by lazy { GiftsViewModel(api, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined) }

    private fun fixture(name: String) =
        JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())
    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refusal(code: String) = JSONObject().put("error", JSONObject().put("code", code))

    @After fun stop() = server.shutdown()

    @Test fun decodesTheMembersOwnGiftsWithoutAskingForAnythingElse() {
        answer(fixture("account-support"))
        val history = api.history()
        assertEquals(listOf(2500L, 1050L, 500L), history.gifts.map { it.amountMinor })
        assertEquals(listOf("succeeded", "refunded", "pending"), history.gifts.map { it.status })
        assertEquals("Fictional Tool Library", history.gifts[1].recipient)
        assertEquals("2026-11-20T16:00:00.000Z", history.gifts[0].createdAt)
        assertEquals(listOf(300L, 1000L, 300L), history.monthly.map { it.amountMinor })
        assertEquals(listOf(R.string.giving_renews, R.string.giving_ends, null), history.monthly.map(::periodText))
        assertTrue(history.manageable)
        val request = server.takeRequest()
        assertEquals("GET /api/account/support HTTP/1.1", request.requestLine)
        assertEquals("Bearer " + "s".repeat(43), request.getHeader("Authorization"))
        // Neither an amount nor a recipient can reach a log through these objects.
        listOf(history, history.gifts[0], history.monthly[0]).forEach {
            assertFalse(it.toString().contains("Fictional") || it.toString().contains("2500") || it.toString().contains("general fund"))
        }
    }

    @Test fun aMemberWhoHasNotGivenHasNothingToShowOrManage() {
        answer(fixture("account-support-empty"))
        val history = api.history()
        assertTrue(history.gifts.isEmpty() && history.monthly.isEmpty())
        assertFalse(history.manageable)
    }

    @Test fun aStatusThisVersionDoesNotKnowIsShownAsUnknownWithoutAPeriod() {
        assertEquals(R.string.giving_status_unknown, giftStatusText("partially_refunded"))
        // A monthly status is not a status of a single gift, nor the other way round.
        assertEquals(R.string.giving_status_unknown, giftStatusText("active"))
        assertEquals(R.string.giving_status_unknown, monthlyStatusText("succeeded"))
        val end = "2099-01-15T16:00:00.000Z"
        for (status in listOf("on_hold", "canceled", "incomplete_expired")) {
            assertNull(status, periodText(MonthlyGift("", 300, status, end, false)))
        }
        assertNull(periodText(MonthlyGift("", 300, "active", null, false)))
    }

    @Test fun anotherCurrencyOrAMissingFieldIsNotShown() {
        val foreign = fixture("account-support").apply { getJSONArray("donations").getJSONObject(0).put("currency", "eur") }
        val partial = fixture("account-support").apply { remove("manageable") }
        for (body in listOf(foreign, partial)) {
            answer(body)
            assertEquals("INVALID_RESPONSE", assertThrows(MemberFailure::class.java) { api.history() }.code)
        }
    }

    @Test fun aMissingPeriodEndIsNone() {
        answer(fixture("account-support").apply {
            getJSONArray("subscriptions").getJSONObject(0).put("currentPeriodEnd", JSONObject.NULL)
        })
        assertNull(api.history().monthly[0].periodEnd)
    }

    @Test fun aFailedReadClearsTheGiftsAndSaysWhy() {
        answer(fixture("account-support"))
        model.load()
        assertEquals(3, model.state.history?.gifts?.size)
        assertFalse(model.state.busy)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        model.load()
        assertNull(model.state.history)
        assertEquals(R.string.member_offline, model.state.failure)
        answer(refusal("PAYMENTS_UNAVAILABLE"), 503)
        model.load()
        assertEquals(R.string.giving_unavailable, model.state.failure)
        answer(refusal("INTERNAL_ERROR"), 500)
        model.load()
        assertEquals(R.string.giving_load_failed, model.state.failure)
        answer(fixture("account-support-empty"))
        model.load()
        assertNull(model.state.failure)
        assertTrue(model.state.history!!.gifts.isEmpty())
    }

    @Test fun homeHidesTheLinkOnlyWhileTheServerSaysGivingIsOff() {
        val public = PublicApi(base)
        val home = HomeViewModel({ error("Home reads no listings here") }, { true },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined) { givingEnabled(public) }
        assertFalse(home.givingOff)
        answer(fixture("support-tiers-off"))
        home.refresh()
        assertTrue(home.givingOff)
        assertEquals("GET /api/support/tiers HTTP/1.1", server.takeRequest().requestLine)
        answer(fixture("support-tiers"))
        home.refresh()
        assertFalse(home.givingOff)
        // A check that fails, whatever the reason, keeps the link, also after an "off" answer.
        answer(fixture("support-tiers-off"))
        home.refresh()
        answer(refusal("PAYMENTS_UNAVAILABLE"), 503)
        home.refresh()
        assertFalse(home.givingOff)
        answer(JSONObject())
        home.refresh()
        assertFalse(home.givingOff)
    }
}
