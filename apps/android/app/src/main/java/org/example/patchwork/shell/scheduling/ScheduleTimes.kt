package org.example.patchwork.shell.scheduling

import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * A wall-clock time as picked, "yyyy-MM-ddTHH:mm", or empty. When the clocks go back a time happens twice,
 * and [later] says which of the two is meant.
 */
data class PickedTime(val local: String = "", val later: Boolean? = null)

/** A window being written. [zone] is the one its times were picked in, and does not follow the phone. */
data class Draft(val start: PickedTime = PickedTime(), val end: PickedTime = PickedTime(), val zone: ZoneId? = null)

/** Why a written window cannot be sent. */
enum class Problem { MISSING, SKIPPED, REPEATED, ORDER, PAST, TOO_LONG }

/** None when the clocks jump over this time, two when they go back over it, otherwise one. */
fun PickedTime.offsets(zone: ZoneId): List<ZoneOffset> =
    if (local.isEmpty()) emptyList() else zone.rules.getValidOffsets(LocalDateTime.parse(local))

/** The instant meant, or why there is none. */
private fun PickedTime.resolve(zone: ZoneId): Pair<Instant?, Problem?> {
    if (local.isEmpty()) return null to Problem.MISSING
    val offsets = offsets(zone)
    val offset = when (offsets.size) {
        0 -> return null to Problem.SKIPPED
        1 -> offsets[0]
        // The first offset is the one before the change, so it gives the earlier instant.
        else -> offsets[if (later ?: return null to Problem.REPEATED) 1 else 0]
    }
    return LocalDateTime.parse(local).toInstant(offset) to null
}

private val wire = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx")

/** An instant with the offset [zone] has then, which the server checks against the zone's name. */
fun wireTime(instant: Instant, zone: ZoneId): String = wire.format(instant.atZone(zone))

/** Repeats the server's limits on a window written in [zone]. The server still decides. */
fun Draft.check(zone: ZoneId, now: Instant): Pair<Problem?, Pair<String, String>?> {
    val (from, fromProblem) = start.resolve(zone)
    val (to, toProblem) = end.resolve(zone)
    val problem = fromProblem ?: toProblem ?: when {
        !from!!.isBefore(to) -> Problem.ORDER
        !from.isAfter(now) -> Problem.PAST
        Duration.between(from, to) > Duration.ofDays(7) -> Problem.TOO_LONG
        else -> null
    }
    return if (problem != null) problem to null else null to (wireTime(from!!, zone) to wireTime(to!!, zone))
}

private val offsetName = DateTimeFormatter.ofPattern("'UTC'xxx")

fun offsetText(offset: ZoneOffset): String = offsetName.format(offset)

/** A date and time as [zone] has it, with its offset, so the two 01:30s of one night can be told apart. */
fun zonedText(instant: Instant, zone: ZoneId, locale: Locale): String {
    val there = instant.atZone(zone)
    val written = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale).format(there)
    return "$written (${offsetText(there.offset)})"
}

/** The server takes named zones only. A phone set to a bare offset writes in UTC, and the screen says so. */
fun named(zone: ZoneId): ZoneId = if (zone.id in ZoneId.getAvailableZoneIds()) zone else ZoneId.of("UTC")

/** Null for a zone this phone's data does not have. */
fun zoneNamed(name: String): ZoneId? = runCatching { ZoneId.of(name) }.getOrNull()
