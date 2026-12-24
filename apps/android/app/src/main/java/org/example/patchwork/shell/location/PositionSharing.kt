package org.example.patchwork.shell.location

import java.time.Instant
import kotlin.math.ceil

/**
 * At most one position every ten seconds. That is enough to find a person who walks, about 14 metres on, and
 * nothing next to what the channel can carry.
 */
const val SEND_MILLIS = 10 * 1000L
/** What a whole session of five minutes has room for. It counts for the attempt, however often sending starts again. */
const val SENDS_AT_MOST = 30
/** How old a position may be when it is sent. */
const val FRESH_MILLIS = 10 * 1000L
/**
 * The largest radius in which the phone is fairly sure to be. Phones reach it outdoors and mostly indoors too, and it
 * still means a certain building. An approximate position is off by a kilometre or more. The other person is not told
 * the accuracy, because the message has no place for it, so a worse one must not be sent at all.
 */
const val ACCURATE_METERS = 50f
/** Satellites can take most of a minute to be found. After that, the phone stops looking. */
const val LOOK_MILLIS = 60 * 1000L

/** A position from the phone. [takenAt] is by the [LocationClock]; [time] is the time of day in milliseconds. */
class Position(val latitude: Double, val longitude: Double, val accuracy: Float?, val takenAt: Long, val time: Long)

enum class Precision { EXACT, APPROXIMATE, NONE }

/** The phone's position. Everything is called on the thread the attempt runs on. */
interface PositionSource {
    /** What the person lets the app know at this moment. */
    fun allowed(): Precision
    /**
     * Listens until the function it returns is called, which takes the listener away from the phone. Returns null
     * when it cannot listen. [off] says that location was switched off on the phone.
     */
    fun listen(found: (Position) -> Unit, off: () -> Unit): (() -> Unit)?
}

enum class Sharing { OFF, LOOKING, SENDING }

/** Why this person's position is not being sent. None of these ends the connection. */
enum class Trouble { REFUSED, APPROXIMATE, TAKEN_AWAY, SWITCHED_OFF, NOT_FOUND, ENOUGH }

/** The last position that was sent, without the position. */
class Sent(val capturedAt: String, val accuracyMeters: Int, val secondsAgo: Long)

class OwnSharing(val sharing: Sharing = Sharing.OFF, val sent: Sent? = null, val trouble: Trouble? = null)

/**
 * The rules for sending this person's own position during one [LocationAttempt]. It keeps no position: one that may
 * be sent goes out at once, and any other is dropped.
 *
 * [authorized] ends the attempt when its time is up, and is asked again for every single position.
 */
internal class PositionSharing(private val source: PositionSource, private val clock: LocationClock,
    private val authorized: () -> Boolean, private val send: (SharedLocation) -> Unit, private val changed: () -> Unit) {
    /** Stands for one press on the button. What the phone reports for an earlier one counts for nothing. */
    private var press: Any? = null
    private var remove: (() -> Unit)? = null
    private var asking = false
    private var trouble: Trouble? = null
    /** Only a position taken after this may be sent. */
    private var after = 0L
    private var lookUntil = 0L
    /** Whether this press has led to a position that was sent. */
    private var found = false
    private var count = 0
    private var sentAt: Long? = null
    private var sent: Pair<String, Int>? = null

    val state: OwnSharing get() {
        val ago = sentAt?.let { clock.now() - it }
        return OwnSharing(when {
            press == null -> Sharing.OFF
            // A position is due and has not come.
            !found || ago == null || ago >= 2 * SEND_MILLIS -> Sharing.LOOKING
            else -> Sharing.SENDING
        }, sent?.let { (time, accuracy) -> Sent(time, accuracy, (ago ?: 0) / 1000) }, trouble)
    }

    /** The person wants to send. Says whether the phone must first ask for the permission; [answered] then goes on. */
    fun start(): Boolean {
        if (press != null || !authorized()) return false
        if (source.allowed() == Precision.EXACT) {
            listen()
            return false
        }
        asking = true
        trouble = null
        changed()
        return true
    }

    /** The person has answered the phone's question. An answer that nobody waits for any more counts for nothing. */
    fun answered() {
        if (!asking) return
        asking = false
        if (!authorized()) return
        when (source.allowed()) {
            Precision.EXACT -> listen()
            Precision.APPROXIMATE -> stop(Trouble.APPROXIMATE)
            Precision.NONE -> stop(Trouble.REFUSED)
        }
    }

    private fun listen() {
        if (count >= SENDS_AT_MOST) return stop(Trouble.ENOUGH)
        val mine = Any()
        press = mine
        trouble = null
        after = clock.now()
        lookUntil = after + LOOK_MILLIS
        found = false
        val made = source.listen({ if (press === mine) take(it) }, { if (press === mine) stop(Trouble.SWITCHED_OFF) })
        when {
            press !== mine -> made?.invoke()
            made == null -> if (permitted()) stop(Trouble.SWITCHED_OFF)
            else -> {
                remove = made
                changed()
            }
        }
    }

    private fun take(position: Position) {
        if (!authorized() || !permitted()) return
        val now = clock.now()
        if (position.takenAt <= after || now - position.takenAt !in 0..FRESH_MILLIS) return
        // Zero is how some phones say that they do not know.
        val accuracy = position.accuracy?.takeIf { it > 0f && it <= ACCURATE_METERS } ?: return
        if (position.latitude !in -90.0..90.0 || position.longitude !in -180.0..180.0) return
        sentAt?.let { if (now - it < SEND_MILLIS) return }
        val time = Instant.ofEpochMilli(position.time).toString()
        send(SharedLocation(position.latitude, position.longitude, time))
        sent = time to ceil(accuracy).toInt()
        sentAt = now
        after = position.takenAt
        lookUntil = now + LOOK_MILLIS
        found = true
        if (++count >= SENDS_AT_MOST) stop(Trouble.ENOUGH) else changed()
    }

    /** Whether the app may still know the exact position. If not, it stops at once. */
    private fun permitted(): Boolean {
        val allowed = source.allowed()
        if (allowed != Precision.EXACT) stop(if (allowed == Precision.NONE) Trouble.TAKEN_AWAY else Trouble.APPROXIMATE)
        return allowed == Precision.EXACT
    }

    /** Called at least once a second. */
    fun tick() {
        if (press != null && permitted() && clock.now() >= lookUntil) stop(Trouble.NOT_FOUND)
    }

    /** Takes the listener away from the phone and keeps the connection. */
    fun stop(why: Trouble? = null) {
        clear()
        trouble = why
        changed()
    }

    /** As [stop], when the attempt itself is over and shows nothing any more. */
    fun clear() {
        asking = false
        press = null
        val listener = remove
        remove = null
        listener?.invoke()
    }
}
