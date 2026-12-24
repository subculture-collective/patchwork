package org.example.patchwork.shell

import android.Manifest
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import org.example.patchwork.shell.location.PhonePositions
import org.example.patchwork.shell.location.Position
import org.example.patchwork.shell.location.Precision
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The real listener on the phone's real location service, with a provider that a test moves. No screen. */
class PhonePositionsTest {
    // The phone gives positions to an app that is in front.
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(LocationManager::class.java)
    private val provider = if (LocationManager.FUSED_PROVIDER in manager.allProviders) LocationManager.FUSED_PROVIDER
        else LocationManager.GPS_PROVIDER

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    @Before fun prepare() {
        for (permission in listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
        shell("cmd location set-location-enabled true")
        shell("appops set ${context.packageName} android:mock_location allow")
        @Suppress("DEPRECATION")
        manager.addTestProvider(provider, false, false, false, false, true, true, true,
            Criteria.POWER_LOW, Criteria.ACCURACY_FINE)
        manager.setTestProviderEnabled(provider, true)
    }
    @After fun clean() {
        manager.removeTestProvider(provider)
        shell("appops set ${context.packageName} android:mock_location default")
    }

    /** Moves the phone until [heard]. The phone passes on one position every two seconds. */
    private fun moveUntil(heard: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 20_000
        while (!heard()) {
            assertTrue("no position arrived", SystemClock.elapsedRealtime() < until)
            manager.setTestProviderLocation(provider, Location(provider).apply {
                latitude = 12.3456789
                longitude = -98.7654321
                accuracy = 8f
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            })
            SystemClock.sleep(250)
            instrumentation.waitForIdleSync()
        }
    }

    @Test fun theListenerIsTakenAwayFromThePhone() {
        val source = PhonePositions(context)
        assertEquals(Precision.EXACT, source.allowed())
        // Nothing here ignores what arrives, so silence can only mean that the phone has stopped reporting.
        val first = mutableListOf<Position>()
        val second = mutableListOf<Position>()
        var takeFirst: (() -> Unit)? = null
        var takeSecond: (() -> Unit)? = null
        val before = SystemClock.elapsedRealtime()
        instrumentation.runOnMainSync {
            takeFirst = source.listen({ first += it }, {})
            takeSecond = source.listen({ second += it }, {})
        }
        assertNotNull(takeFirst)
        assertNotNull(takeSecond)
        try {
            moveUntil { first.isNotEmpty() && second.isNotEmpty() }
            assertEquals(12.3456789, first.last().latitude, 0.0001)
            assertEquals(8f, first.last().accuracy)
            assertTrue(first.last().takenAt in before..SystemClock.elapsedRealtime())
            instrumentation.runOnMainSync { takeFirst!!() }
            val heard = first.size
            val more = second.size + 2
            moveUntil { second.size >= more }
            assertEquals(heard, first.size)
        } finally {
            instrumentation.runOnMainSync {
                takeFirst!!()
                takeSecond!!()
            }
        }
    }
}
