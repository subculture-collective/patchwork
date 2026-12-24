package org.example.patchwork.shell.listingeditor

import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.listing.Question
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ServiceEditorTest {
    private fun fixture(name: String) =
        JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())
    private fun row() = fixture("listing-detail-full-services").getJSONArray("results").getJSONObject(0)
    private val profile = row().getJSONObject("serviceProfile").toString()
    private val request = fixture("listing-edit-services-request")
    private val uri = request.getString("resourceUri")
    private val later = "2026-11-17T09:00:00.000Z"
    private val source = Source("https://resources.example.test/info", "Fictional Community Kitchen",
        Instant.parse(request.getString("expectedUpdatedAt")))
    private val opened = ServicesDraft.of(profile)!!

    /** Android's JSON has no equality, so compare the values. */
    private fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
        is Number -> value.toDouble()
        else -> value
    }
    private fun assertSame(expected: Any?, actual: Any?) = assertEquals(plain(expected), plain(actual))
    private fun changed(change: JSONObject.() -> Unit) = JSONObject(profile).apply(change).toString()
    private fun JSONObject.service(index: Int) = getJSONArray("services").getJSONObject(index)

    private fun ServicesDraft.service(id: String, change: (ServiceDraft) -> ServiceDraft) =
        copy(services = services.map { if (it.id == id) change(it) else it })
    private fun ServiceDraft.value(field: ServiceField, text: String) = copy(values = values + (field to text))
    private fun ServiceDraft.hours(change: HoursDraft.() -> HoursDraft) = copy(hours = hours!!.change())

    /** The steward's edits behind the shared request. */
    private fun edits(draft: ServicesDraft): ServicesDraft {
        val rule = newRule.draft!!.copy(value = "60", description = "Age 60 or older")
        val delivery = newService().copy(id = "fictional-delivery", name = "Fictional delivery",
            values = mapOf(ServiceField.DOCUMENTS to "Proof of address\n\n Fictional card "),
            rules = listOf(RuleEntry(rule)))
        val next = draft.service("pantry") {
            it.value(ServiceField.COST, "A suggested fictional donation").hours {
                copy(weekly = weekly + WeeklyDraft(1, IntervalDraft("18:00", "2000")),
                    dates = dates + DateDraft("20261225"))
            }
        }.service("hot-meals") { it.copy(reconfirm = true) }
        return next.copy(services = next.services + delivery)
    }

    @Test fun readsEveryFieldOfTheSchemaIntoTheForm() {
        assertEquals("Fictional Community Kitchen", opened.organization)
        val pantry = opened.services.first()
        assertEquals(mapOf(
            ServiceField.SERVICE_AREA to "Cook County, Illinois",
            ServiceField.REQUIREMENTS to "Bring a fictional card.",
            ServiceField.COST to "Free",
            ServiceField.LANGUAGES to "English\nSpanish",
            ServiceField.ACCESSIBILITY to "Step-free entrance\nSeating, indoors",
            ServiceField.DOCUMENTS to "Fictional card",
            ServiceField.DELIVERY to "hybrid",
            ServiceField.APPOINTMENT to "recommended",
            ServiceField.APPLICATION to "https://resources.example.test/apply"), pantry.values)
        assertEquals("America/Chicago", pantry.hours!!.zone)
        // Times stay where the service is, and midnight at the end of a day stays the end of that day.
        assertEquals(listOf(WeeklyDraft(1, IntervalDraft("09:00", "17:00")),
            WeeklyDraft(4, IntervalDraft("22:00", "02:00")), WeeklyDraft(6, IntervalDraft("12:00", "24:00"))),
            pantry.hours.weekly)
        assertEquals(listOf(DateDraft("2026-11-23"), DateDraft("2026-11-27",
            listOf(IntervalDraft("10:00", "12:00"), IntervalDraft("13:00", "14:00")))), pantry.hours.dates)
        assertEquals(Question.entries, pantry.rules.map { it.draft!!.question })
        assertEquals(listOf("18", "6", "30000.5", "IL", "true", "false"), pantry.rules.map { it.draft!!.value })
        assertTrue(pantry.locked.isEmpty())
        assertFalse(pantry.hoursLocked || pantry.rulesLocked || pantry.partlyUnread)
    }

    @Test fun anUntouchedProfileKeepsItsMeaning() {
        assertSame(JSONObject(profile), opened.json(profile, source))
        // Changing something and changing it back leaves its evidence alone too.
        val back = opened.service("pantry") { it.value(ServiceField.COST, "Changed") }
            .service("pantry") { it.value(ServiceField.COST, "Free") }
        assertSame(JSONObject(profile), back.json(profile, source))
        assertEquals(opened, back)
    }

    @Test fun whatTheFormCannotShowIsSentBackAsItWas() {
        val strange = changed {
            put("futureProfileKey", JSONObject().put("kept", true))
            val pantry = service(0)
            pantry.put("futureField", "kept")
            pantry.getJSONObject("delivery").put("value", "by-drone")
            pantry.getJSONObject("cost").put("currency", "FIC")
            pantry.getJSONObject("languages").put("value", JSONArray().put("English").put(7))
            pantry.getJSONObject("hours").getJSONObject("value").put("repeat", "monthly")
            pantry.getJSONArray("eligibility").getJSONObject(1).put("question", "petOwner")
            pantry.getJSONArray("eligibility").getJSONObject(2).put("unless", "a fictional exception")
            getJSONArray("services").put("a-future-kind-of-entry")
        }
        val draft = ServicesDraft.of(strange)!!
        val pantry = draft.services.first()
        assertEquals(setOf(ServiceField.DELIVERY, ServiceField.COST, ServiceField.LANGUAGES), pantry.locked)
        assertTrue(pantry.hoursLocked)
        assertTrue(pantry.partlyUnread)
        assertEquals(listOf(false, true, true, false, false, false), pantry.rules.map { it.draft == null })
        assertTrue(draft.services.last().opaque)
        assertSame(JSONObject(strange), draft.json(strange, source))

        val edited = draft.service("pantry") {
            // A locked part is left alone even when the form holds something for it.
            it.value(ServiceField.DELIVERY, "remote").value(ServiceField.APPOINTMENT, "walk-in").copy(name = "Renamed")
        }
        val sent = edited.json(strange, source)
        val expected = JSONObject(strange).apply {
            service(0).put("name", "Renamed")
            service(0).getJSONObject("appointment").put("value", "walk-in").put("evidence", sent.service(0)
                .getJSONObject("appointment").getJSONObject("evidence"))
        }
        assertSame(expected, sent)
        assertTrue(edited.problems(strange).isEmpty())
    }

    @Test fun aProfileOfAnUnknownShapeIsNotEdited() {
        assertNull(ServicesDraft.of(changed { put("version", 2) }))
        assertNull(ServicesDraft.of(changed { put("services", JSONObject()) }))
        assertNull(ServicesDraft.of(changed { put("organizationName", 5) }))
        assertNull(ServicesDraft.of("[]"))
        assertEquals(ServicesDraft(), ServicesDraft.of(null))
        assertSame(JSONObject().put("version", 1).put("services", JSONArray()), ServicesDraft().json(null, source))
    }

    @Test fun removingAndEmptyingLeaveThoseParts() {
        val draft = opened.copy(organization = " ").service("pantry") {
            val values = it.values - ServiceField.DELIVERY + (ServiceField.COST to "  ")
            it.copy(values = values, hours = null, rules = it.rules.drop(5))
        }
        val sent = draft.copy(services = draft.services.filter { it.id != "hot-meals" }).json(profile, source)
        val expected = JSONObject(profile).apply {
            remove("organizationName")
            getJSONArray("services").remove(1)
            val pantry = service(0)
            listOf("cost", "delivery", "hours").forEach { pantry.remove(it) }
            val rules = pantry.getJSONArray("eligibility")
            repeat(5) { rules.remove(0) }
        }
        assertSame(expected, sent)
    }

    @Test fun theServerDatesWhatChangedAndKeepsTheRest() {
        val now = Instant.parse("2026-11-20T00:00:00Z")
        val expected = File(System.getProperty("patchwork.contracts"), "listing-edit-services-published.json")
            .readText().replace("\"NOW+30d\"", "\"2026-12-20T00:00:00Z\"").replace("\"NOW\"", "\"$now\"")
        assertSame(JSONObject(expected),
            confirmedProfile(request.getJSONObject("serviceProfile"), profile, setOf("hot-meals"), now))
    }

    @Test fun refusesWhatTheServerWouldAtTheEntryItIsIn() {
        val long = "a".repeat(1001)
        val draft = opened.copy(organization = "a".repeat(201)).service("pantry") {
            it.copy(name = " ")
                .value(ServiceField.SERVICE_AREA, long)
                .value(ServiceField.COST, "a".repeat(501))
                .value(ServiceField.LANGUAGES, List(31) { "English" }.joinToString("\n"))
                .value(ServiceField.DOCUMENTS, "a".repeat(201))
                .value(ServiceField.APPLICATION, "resources.example.test")
                .hours {
                    HoursDraft("Fiction/Nowhere",
                        listOf(WeeklyDraft(1, IntervalDraft("9am", "25:00")), WeeklyDraft(2, IntervalDraft("10:00", "1000")),
                            WeeklyDraft(3, IntervalDraft("24:00", "01:00"))),
                        listOf(DateDraft("2026-02-30"), DateDraft("2026-11-23"),
                            DateDraft("20261123", listOf(IntervalDraft("12:00", "09:00")))))
                }
                .copy(rules = listOf(
                    RuleEntry(newRule.draft!!.copy(value = "-1", description = " ")),
                    RuleEntry(newRule.draft!!.about(Question.STATE).copy(value = "Illinois", description = long)),
                    RuleEntry(newRule.draft!!.copy(value = "many", description = "Fictional"))))
        }
        assertEquals(listOf(null to "organization") + listOf("name", "serviceArea", "cost", "languages", "documents",
            "applicationUrl", "hours.zone", "weekly.0.start", "weekly.0.end", "weekly.1.end", "weekly.2.start",
            "date.0.date", "date.2.date", "date.2.0.end", "rule.0.value", "rule.0.description", "rule.1.value",
            "rule.1.description", "rule.2.value").map { "pantry" to it },
            draft.problems(profile).map { it.service to it.field })
        // A new service needs a name, and a name at the limit is taken.
        val added = newService()
        assertEquals(listOf("name"), ServicesDraft(services = listOf(added)).problems(null).map { it.field })
        assertTrue(ServicesDraft(services = listOf(added.copy(name = "a".repeat(160)))).problems(null).isEmpty())
    }

    @Test fun readsTimesAndDatesAsTheyAreTyped() {
        assertEquals(listOf(570, 570, 570, 0, 1440), listOf("930", "9:30", " 09:30 ", "00:00", "24:00").map(::minutes))
        for (bad in listOf("", "9", "24:01", "12:60", "noon", "1:2")) assertNull(bad, minutes(bad))
        assertEquals(1440, closingMinutes("00:00"))
        assertEquals("2026-11-23", isoDate("20261123"))
        for (bad in listOf("", "2026-13-01", "2026-02-30", "23/11/2026")) assertNull(bad, isoDate(bad))
    }

    private fun theirs(change: JSONObject.() -> Unit) = changed(change)
    private fun JSONObject.cost(index: Int, value: String) = service(index).getJSONObject("cost").put("value", value)

    @Test fun eachServiceTakesTheSideThatChangedIt() {
        val mine = opened.service("pantry") { it.value(ServiceField.COST, "Mine") }
        val published = theirs { cost(1, "Theirs") }
        val rebase = rebase(profile, mine, published, emptyMap())!!
        assertTrue(rebase.clashes.isEmpty())
        assertEquals(listOf("Mine", "Theirs"), rebase.draft.services.map { it.values[ServiceField.COST] })
        // Only the changed service is dated again when it is sent.
        val sent = rebase.draft.json(published, source)
        assertSame(JSONObject(published).service(1), sent.service(1))
    }

    @Test fun aServiceBothChangedIsChosenWholeAndNeverMerged() {
        val mine = opened.service("pantry") { it.value(ServiceField.COST, "Mine") }
        val published = theirs { service(0).put("name", "Theirs") }
        val unchosen = rebase(profile, mine, published, emptyMap())!!
        assertEquals(listOf("pantry"), unchosen.clashes.map { it.id })
        assertEquals("Mine", unchosen.draft.services.first().values[ServiceField.COST])

        val ours = rebase(profile, mine, published, mapOf("pantry" to true))!!.draft.services.first()
        assertEquals("Fictional pantry" to "Mine", ours.name to ours.values[ServiceField.COST])
        val other = rebase(profile, mine, published, mapOf("pantry" to false))!!.draft.services.first()
        assertEquals("Theirs" to "Free", other.name to other.values[ServiceField.COST])
    }

    @Test fun removalsAdditionsAndDatesAloneAreTold() {
        val redated = theirs {
            service(0).getJSONObject("cost").getJSONObject("evidence").put("confirmedAt", later)
            getJSONArray("services").put(JSONObject().put("id", "fictional-showers").put("name", "Fictional showers")
                .put("eligibility", JSONArray()))
        }
        val mine = opened.service("pantry") { it.value(ServiceField.COST, "Mine") }
        val kept = rebase(profile, mine, redated, emptyMap())!!
        assertTrue(kept.clashes.isEmpty())
        assertEquals(listOf("pantry", "hot-meals", "fictional-showers"), kept.draft.services.map { it.id })

        // Removed here and changed there has to be chosen.
        val without = opened.copy(services = opened.services.drop(1))
        val clash = rebase(profile, without, theirs { cost(0, "Theirs") }, emptyMap())!!.clashes.single()
        assertNull(clash.mine)
        assertEquals("Theirs", clash.theirs!!.values[ServiceField.COST])
        assertNull(rebase(profile, mine, theirs { put("version", 2) }, emptyMap()))
    }

    private fun body(value: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(value.toString())
    private fun published(change: JSONObject.() -> Unit = {}) = body(fixture("listing-detail-full-services")
        .apply { getJSONArray("results").getJSONObject(0).change() })
    private fun refusal(name: String) = fixture("listing-edit-refusals").getJSONObject(name).let {
        body(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }

    private val reads = ArrayDeque<MockResponse>()
    private val changes = ArrayDeque<MockResponse>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.method == "GET") reads.removeFirstOrNull() ?: published()
                else changes.removeFirstOrNull() ?: body(fixture("listing-edit-saved"))
        }
        start()
    }
    private val member = Member("did:plc:fictionalowner",
        MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, {}))

    @After fun stop() {
        member.viewModelStore.clear()
        server.shutdown()
    }

    private fun requests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.toList()
    private fun puts() = requests().filter { it.method == "PUT" }
    private fun RecordedRequest.json() = JSONObject(body.clone().readUtf8())
    private fun open() = ListingEditorViewModel(ListingEditorApi(member.api), CoroutineScope(Dispatchers.Unconfined),
        Dispatchers.Unconfined).apply { open(uri); requests() }
    private val ListingEditorViewModel.pantryCost get() = state.services!!.services.first().values[ServiceField.COST]
    private fun ListingEditorViewModel.cost(value: String) =
        editServices { draft -> draft.service("pantry") { it.value(ServiceField.COST, value) } }

    @Test fun sendsExactlyTheSharedRequest() {
        val model = open()
        assertFalse(model.state.dirty)
        model.editServices(::edits)
        assertTrue(model.state.canSave)
        model.save()
        assertSame(request, puts().single().json())
        assertEquals(R.string.listing_editor_updated, model.state.notice)
        assertFalse(model.state.dirty)
    }

    @Test fun leavesTheServiceDetailsOutWhenOnlyTheListingChanged() {
        val model = open()
        model.editServices { draft -> draft.service("pantry") { it.value(ServiceField.COST, "Free") } }
        model.edit(ListingField.HOURS, "Fictional new hours")
        model.save()
        val sent = puts().single().json()
        for (key in listOf("serviceProfile", "serviceProfileRevision", "reconfirmServiceIds")) {
            assertFalse(key, sent.has(key))
        }
    }

    @Test fun aRetryQuotesTheSameKeyAndTheSameDetails() {
        val model = open()
        model.cost("Mine")
        changes.add(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        model.save()
        val first = puts().single()
        assertEquals("Mine", model.pantryCost)
        changes.add(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        model.save()
        val second = puts().single()
        assertEquals(first.getHeader("Idempotency-Key"), second.getHeader("Idempotency-Key"))
        assertEquals(first.json().toString(), second.json().toString())
        model.cost("Other")
        model.save()
        assertNotEquals(second.getHeader("Idempotency-Key"), puts().single().getHeader("Idempotency-Key"))
    }

    @Test fun nothingIsSentWhileAnEntryWouldBeRefused() {
        val model = open()
        model.editServices { draft -> draft.service("pantry") { it.copy(name = "") } }
        assertFalse(model.state.canSave)
        model.save()
        assertTrue(requests().isEmpty())
    }

    private fun newer(change: JSONObject.() -> Unit) = published {
        put("updatedAt", later)
        put("serviceProfileRevision", 4)
        getJSONObject("serviceProfile").change()
    }

    @Test fun aStaleRevisionKeepsTheTextAndAsksWhichServiceToKeep() {
        val model = open()
        model.cost("Mine")
        changes.add(refusal("editServicesChanged"))
        reads.add(newer { cost(0, "Theirs"); cost(1, "Their meals") })
        model.save()
        assertTrue(model.state.conflict)
        assertEquals("Mine", model.pantryCost)
        assertEquals(listOf("pantry"), model.state.rebased!!.clashes.map { it.id })
        // Nothing is carried over until the service both changed has been chosen.
        assertFalse(model.state.canKeep)
        model.keepChanges()
        assertTrue(model.state.conflict)
        model.reload()
        assertEquals(Discard.RELOAD, model.state.asking)
        model.keepEditing()

        model.choose("pantry", true)
        model.keepChanges()
        assertFalse(model.state.conflict)
        assertEquals(listOf("Mine", "Their meals"),
            model.state.services!!.services.map { it.values[ServiceField.COST] })
        puts()
        model.save()
        val sent = puts().single().json()
        assertEquals(4, sent.getInt("serviceProfileRevision"))
        assertEquals(later, sent.getString("expectedUpdatedAt"))
        assertEquals("Mine", sent.getJSONObject("serviceProfile").service(0).getJSONObject("cost").getString("value"))
    }

    @Test fun servicesTheStewardLeftAloneTakeWhatIsPublished() {
        val model = open()
        model.edit(ListingField.HOURS, "Fictional new hours")
        changes.add(refusal("editServicesListingChanged"))
        reads.add(newer { cost(0, "Theirs") })
        model.save()
        assertTrue(model.state.canKeep)
        model.keepChanges()
        assertEquals("Theirs", model.pantryCost)
        puts()
        model.save()
        assertFalse(puts().single().json().has("serviceProfile"))
    }

    @Test fun aServiceThatCannotBeConfirmedAnyMoreSaysToReadAgain() {
        val model = open()
        model.editServices { draft -> draft.service("hot-meals") { it.copy(reconfirm = true) } }
        changes.add(refusal("editBadReconfirmation"))
        model.save()
        assertEquals(R.string.service_editor_reload_services, model.state.notice)
        assertTrue(model.state.dirty)
    }

    @Test fun detailsThisAppCannotReadAreNeverSent() {
        val model = ListingEditorViewModel(ListingEditorApi(member.api), CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined)
        reads.add(published { getJSONObject("serviceProfile").put("version", 2) })
        model.open(uri)
        assertNull(model.state.services)
        model.editServices { ServicesDraft() }
        assertNull(model.state.services)
        requests()
        model.edit(ListingField.HOURS, "Fictional new hours")
        model.save()
        assertFalse(puts().single().json().has("serviceProfile"))
    }
}
