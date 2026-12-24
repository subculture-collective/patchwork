package org.example.patchwork.shell.listing

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import org.example.patchwork.shell.R
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.displayDate
import org.example.patchwork.shell.ui.displayLocale

/** One published part of a service, with when it was confirmed and where it came from. */
internal data class ServicePart(val text: String, val confirmed: String?, val source: Evidence, val apply: String? = null)

/** A service's words for the screen and for paper. [today] describes this moment, so it is never printed. */
internal data class ServiceSection(val service: Service, val today: List<Pair<String, String>>,
    val parts: List<ServicePart>)

internal val dayLabels = listOf(R.string.services_day_0, R.string.services_day_1, R.string.services_day_2,
    R.string.services_day_3, R.string.services_day_4, R.string.services_day_5, R.string.services_day_6)

private val factLabels = mapOf(
    FactKey.DELIVERY to R.string.services_field_delivery, FactKey.SERVICE_AREA to R.string.services_field_service_area,
    FactKey.ELIGIBILITY_NOTES to R.string.services_field_requirements, FactKey.COST to R.string.services_field_cost,
    FactKey.LANGUAGES to R.string.services_field_languages, FactKey.ACCESSIBILITY to R.string.services_field_accessibility,
    FactKey.DOCUMENTS to R.string.services_field_documents, FactKey.APPOINTMENT to R.string.services_field_appointment)

internal val valueLabels = mapOf(
    "in-person" to R.string.services_value_in_person, "remote" to R.string.services_value_remote,
    "hybrid" to R.string.services_value_hybrid, "required" to R.string.services_value_required,
    "recommended" to R.string.services_value_recommended, "walk-in" to R.string.services_value_walk_in)

internal val questionLabels = mapOf(
    Question.AGE_YEARS to R.string.services_question_age, Question.HOUSEHOLD_SIZE to R.string.services_question_household,
    Question.ANNUAL_INCOME to R.string.services_question_income, Question.STATE to R.string.services_question_state,
    Question.VETERAN to R.string.services_question_veteran, Question.PREGNANT to R.string.services_question_pregnant)

private fun timeOfDay(minutes: Int) = "%02d:%02d".format(java.util.Locale.ROOT, minutes / 60, minutes % 60)

/** [text], marked when the evidence behind it is not current. */
@Composable
private fun marked(text: String, evidence: Evidence, now: Instant) =
    if (evidence.currentAt(now)) text else "$text · ${stringResource(R.string.services_needs_confirmation)}"

@Composable
private fun confirmed(evidence: Evidence, now: Instant): String? {
    val date = evidence.confirmedAt?.takeUnless { it.isAfter(now) } ?: return null
    return stringResource(if (evidence.currentAt(now)) R.string.services_confirmed else R.string.services_last_confirmed,
        displayDate(date.toString()))
}

/** The weekly hours and the days with other hours, one line each. */
@Composable
internal fun hoursLines(hours: Hours): List<String> {
    val lines = mutableListOf<String>()
    hours.weekly.forEach { (day, interval) ->
        val line = stringResource(R.string.services_field, stringResource(dayLabels[day]),
            "${timeOfDay(interval.start)}–${timeOfDay(interval.end)}")
        lines += if (interval.end < interval.start) "$line · ${stringResource(R.string.services_next_day)}" else line
    }
    val dates = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(displayLocale())
    hours.exceptions.forEach { (date, intervals) ->
        val day = dates.format(date)
        lines += if (intervals.isEmpty()) stringResource(R.string.services_closed_on, day)
            else stringResource(R.string.services_special_hours, day,
                intervals.joinToString { "${timeOfDay(it.start)}–${timeOfDay(it.end)}" })
    }
    return lines
}

@Composable
internal fun serviceSections(profile: ServiceProfile, now: Instant): List<ServiceSection> =
    profile.services.map { service ->
        val locale = displayLocale()
        val minute = now.truncatedTo(ChronoUnit.MINUTES)
        val schedule = service.scheduleAt(now, now)
        val next = remember(service, minute) { service.nextOpening(now) }
        val today = buildList {
            add("schedule" to stringResource(when (schedule) {
                Schedule.OPEN -> R.string.services_schedule_open
                Schedule.CLOSED -> R.string.services_schedule_closed
                Schedule.UNKNOWN -> R.string.services_schedule_unknown
            }))
            val zone = service.hours?.value?.zone
            if (next != null && zone != null) add("next" to stringResource(R.string.services_next_opening,
                DateTimeFormatter.ofLocalizedDateTime(FormatStyle.FULL, FormatStyle.SHORT).withLocale(locale)
                    .format(next.atZone(zone)), service.hours.value.zoneName))
            if (service.changedToday(now)) add("changed" to stringResource(R.string.services_changed_today))
        }
        val parts = buildList {
            service.hours?.let { fact ->
                val lines = mutableListOf<String>()
                val hours = fact.value
                lines += marked(stringResource(R.string.services_hours,
                    hours?.zoneName ?: stringResource(R.string.services_unknown)), fact.evidence, now)
                if (hours != null) lines += hoursLines(hours)
                add(ServicePart(lines.joinToString("\n"), confirmed(fact.evidence, now), fact.evidence))
            }
            FactKey.entries.forEach { key ->
                val fact = service.facts[key] ?: return@forEach
                val unknown = stringResource(R.string.services_unknown)
                val value = fact.values?.map { item -> valueLabels[item]
                    ?.takeIf { key == FactKey.DELIVERY || key == FactKey.APPOINTMENT }?.let { stringResource(it) } ?: item }
                    ?.joinToString(", ")?.takeIf { it.isNotBlank() } ?: unknown
                val line = stringResource(R.string.services_field, stringResource(factLabels.getValue(key)), value)
                add(ServicePart(marked(line, fact.evidence, now), confirmed(fact.evidence, now), fact.evidence))
            }
            service.application?.let { fact ->
                // Only a current link is offered; an old one is named but cannot be followed.
                val link = fact.values?.single()?.takeIf { fact.evidence.currentAt(now) }
                val label = stringResource(R.string.services_apply)
                val text = if (link != null) label else if (fact.values == null)
                    stringResource(R.string.services_field, label, stringResource(R.string.services_unknown))
                    else marked(label, fact.evidence, now)
                add(ServicePart(text, confirmed(fact.evidence, now), fact.evidence, link))
            }
        }
        ServiceSection(service, today, parts)
    }

@Composable
private fun SourceLink(evidence: Evidence, tag: String, open: (String, String) -> Unit) {
    if (evidence.sourceName.isEmpty()) return
    val text = stringResource(R.string.services_source, evidence.sourceName)
    val link = webLink(evidence.sourceUrl)
    if (link == null) Text(text) else TextButton(onClick = { open(link, link) }, modifier = Modifier.testTag(tag)) { Text(text) }
}

/**
 * The web's "Services at this location". The answers live only in this composition: never in saved
 * state, a view model, a request or a file.
 */
@Composable
internal fun ServiceDetails(listing: String, profile: ServiceProfile, sections: List<ServiceSection>, now: Instant,
    open: (String, String) -> Unit) {
    var checking by remember(listing) { mutableStateOf(false) }
    var typed by remember(listing) { mutableStateOf(emptyMap<Question, String>()) }
    val questions = profile.questions(now)
    val answers = typed.mapNotNull { (question, text) -> question.answer(text)?.let { question to it } }.toMap()

    Text(stringResource(R.string.services_heading), Modifier.semantics { heading() }.testTag("services.heading"),
        style = MaterialTheme.typography.titleLarge)
    if (profile.organizationName.isNotEmpty()) Text(profile.organizationName)
    if (profile.fromWebsite) Text(stringResource(R.string.services_from_website), Modifier.testTag("services.fromWebsite"))
    if (profile.unreadable) Text(stringResource(R.string.services_incomplete), Modifier.testTag("services.unreadable"))

    if (questions.isNotEmpty()) {
        val state = stringResource(if (checking) R.string.services_check_shown else R.string.services_check_hidden)
        OutlinedButton(onClick = { checking = !checking; typed = emptyMap() },
            modifier = Modifier.fillMaxWidth().testTag("services.check").semantics { stateDescription = state }) {
            Text(stringResource(R.string.services_check))
        }
        if (checking) {
            Text(stringResource(R.string.services_temporary), Modifier.testTag("services.temporary"))
            questions.forEach { question ->
                QuestionField(question, typed[question].orEmpty()) { typed = typed + (question to it) }
            }
            TextButton(onClick = { typed = emptyMap() }, modifier = Modifier.testTag("services.clear")) {
                Text(stringResource(R.string.services_clear))
            }
        }
    }

    sections.forEach { section ->
        val service = section.service
        val tag = "services.${service.id}"
        HorizontalDivider()
        Text(service.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        section.today.forEach { (name, text) -> Text(text, Modifier.testTag("$tag.$name"), fontWeight = FontWeight.Bold) }
        section.parts.forEachIndexed { index, part ->
            Text(part.text, Modifier.testTag("$tag.part.$index"))
            part.confirmed?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            SourceLink(part.source, "$tag.source.$index", open)
            part.apply?.let { link ->
                Button(onClick = { open(link, link) }, modifier = Modifier.fillMaxWidth().testTag("$tag.apply")) {
                    Text(stringResource(R.string.services_apply))
                }
            }
        }
        if (service.incomplete) Text(stringResource(R.string.services_incomplete), Modifier.testTag("$tag.incomplete"))
        if (checking && questions.isNotEmpty()) MatchOutcome(service, service.evaluate(answers, now), now, tag, open)
    }
}

@Composable
private fun QuestionField(question: Question, text: String, change: (String) -> Unit) {
    val label = stringResource(questionLabels.getValue(question))
    val tag = "services.question.${question.wire}"
    if (question.kind == AnswerKind.YES_NO) {
        Text(label)
        ChoiceMenu(text, listOf("", "true", "false"), {
            stringResource(when (it) { "true" -> R.string.services_yes; "false" -> R.string.services_no
                else -> R.string.services_skip })
        }, true, tag, label, change)
        return
    }
    val state = question.kind == AnswerKind.STATE
    val invalid = text.isNotEmpty() && question.answer(text) == null
    OutlinedTextField(text, { change(if (state) it.take(2) else it.take(15)) }, singleLine = true,
        label = { Text(label) }, isError = invalid,
        supportingText = if (!invalid) null else ({
            Text(stringResource(if (state) R.string.services_invalid_state else R.string.services_invalid_number))
        }),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,
            capitalization = if (state) KeyboardCapitalization.Characters else KeyboardCapitalization.None,
            keyboardType = if (state) KeyboardType.Text else KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth().testTag(tag))
}

@Composable
private fun MatchOutcome(service: Service, match: Match, now: Instant, tag: String, open: (String, String) -> Unit) {
    Text(stringResource(when (match.status) {
        MatchStatus.POTENTIAL_MATCH -> R.string.services_match_potential
        MatchStatus.NOT_MET -> R.string.services_match_not_met
        MatchStatus.MORE_INFORMATION -> R.string.services_match_more
    }), Modifier.testTag("$tag.match"), fontWeight = FontWeight.Bold)
    service.rules.zip(match.rules).forEachIndexed { index, (rule, status) ->
        val result = stringResource(when (status) {
            RuleStatus.MET -> R.string.services_rule_met
            RuleStatus.NOT_MET -> R.string.services_rule_not_met
            RuleStatus.UNKNOWN -> R.string.services_rule_unknown
        })
        val provider = stringResource(R.string.services_check_with_provider)
        val line = listOfNotNull(rule.description.takeIf { it.isNotEmpty() }, result,
            provider.takeIf { rule.test == null }).joinToString(" · ")
        Text(marked(line, rule.evidence, now), Modifier.testTag("$tag.rule.$index"))
        confirmed(rule.evidence, now)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        SourceLink(rule.evidence, "$tag.rule.$index.source", open)
    }
}
