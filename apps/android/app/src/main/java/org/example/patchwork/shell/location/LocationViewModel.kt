package org.example.patchwork.shell.location

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay

object PhoneClock : LocationClock {
    override fun now() = SystemClock.elapsedRealtime()
    override suspend fun pause(millis: Long) = delay(millis)
}

/** Lasts as long as the app's process, so that the server still hears about the end of a screen or a sign-out. */
private object Lasting { val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

/** An accepted connection, and how the screens call the other person. */
class LocationTarget(val connection: String, val name: String)

interface LocationActions {
    fun start()
    fun stop()
    fun close()
    /** Sends a location that is nobody's, to try the connection. */
    fun sendMadeUp()
}

/** The one screen for sharing an exact location. It keeps everything in memory and starts nothing by itself. */
class LocationViewModel(private val peers: PeerFactory, private val clock: LocationClock = PhoneClock,
    private val scope: CoroutineScope = Lasting.scope, private val server: (connection: String) -> LocationServer
) : ViewModel(), LocationActions {
    var target by mutableStateOf<LocationTarget?>(null)
        private set
    var state by mutableStateOf(LocationState())
        private set
    private var attempt: LocationAttempt? = null
    private val used = mutableSetOf<String>()

    fun open(target: LocationTarget) {
        close()
        this.target = target
    }

    /** The person agrees, once, for this attempt. */
    override fun start() {
        val target = target ?: return
        if (state.running) return
        val earlier = attempt
        attempt = LocationAttempt(server(target.connection), peers, clock, scope, used) { state = it }
            .also { it.begin(earlier) }
    }

    override fun stop() = end(Ending.STOPPED)

    /** The screen is out of sight. */
    fun leave() = end(Ending.LEFT)

    override fun close() {
        leave()
        state = LocationState()
        target = null
    }

    override fun sendMadeUp() { attempt?.send(SharedLocation(1.25, -31.5, Instant.now().toString())) }

    private fun end(why: Ending) { attempt?.end(why) }

    override fun onCleared() = close()
}
