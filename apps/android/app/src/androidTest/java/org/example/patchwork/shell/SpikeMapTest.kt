package org.example.patchwork.shell

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.example.patchwork.shell.spike.SpikeMapActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.offline.OfflineManager
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Throwaway evidence for #252: what the SDK draws, asks for and costs. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SpikeMapTest {
    private data class Served(val path: String, val range: String?, val status: Int, val bytes: Int)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val assets = instrumentation.context.assets
    private val served: MutableList<Served> = Collections.synchronizedList(mutableListOf())
    @Volatile private var lastRequest = 0L
    @Volatile private var ranges = true
    private val server = MockWebServer()
    private val base = "http://127.0.0.1:${server.apply { start() }.port}"
    private val out = File(checkNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?:
        instrumentation.targetContext.getExternalFilesDir(null)?.path)).apply { mkdirs() }
    private val report = JSONObject()

    @Before fun serve() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                lastRequest = SystemClock.elapsedRealtime()
                val path = checkNotNull(request.path).removePrefix("/")
                val body = runCatching { assets.open(path.substringAfterLast('/')).use { it.readBytes() } }.getOrNull()
                    ?: return MockResponse().setResponseCode(404).also { served += Served(path, null, 404, 0) }
                val header = request.getHeader("Range")
                val asked = header?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }?.destructured
                // The same headers the web server sends for these two paths.
                val response = MockResponse().setHeader("ETag", "\"spike\"").setHeader("Cache-Control",
                    if (path.startsWith("tiles/")) "public, max-age=31536000, immutable" else "no-cache, no-store, must-revalidate")
                if (asked != null && ranges && path.startsWith("tiles/")) {
                    val from = asked.component1().toInt()
                    val to = minOf(asked.component2().toInt(), body.size - 1)
                    served += Served(path, header, 206, to - from + 1)
                    return response.setResponseCode(206).setHeader("Content-Range", "bytes $from-$to/${body.size}")
                        .setBody(Buffer().write(body, from, to - from + 1))
                }
                served += Served(path, header, 200, body.size)
                return response.setBody(Buffer().write(body))
            }
        }
        val cleared = CountDownLatch(1)
        instrumentation.runOnMainSync {
            org.maplibre.android.MapLibre.getInstance(instrumentation.targetContext)
            OfflineManager.getInstance(instrumentation.targetContext).clearAmbientCache(object : OfflineManager.FileSourceCallback {
                override fun onSuccess() = cleared.countDown()
                override fun onError(message: String) = cleared.countDown()
            })
        }
        assertTrue(cleared.await(20, TimeUnit.SECONDS))
    }

    @After fun finish() { runCatching { server.shutdown() } }

    private fun save(name: String) {
        File(out, "$name.json").writeText(report.toString(1))
        report.toString(1).lines().forEach { Log.i("Spike252", it) }
    }

    private fun shot(name: String) {
        val image = instrumentation.uiAutomation.takeScreenshot()
        File(out, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun memory(): JSONObject {
        Runtime.getRuntime().gc(); Thread.sleep(500)
        val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        return JSONObject().apply {
            listOf("total-pss", "native-heap", "graphics", "java-heap").forEach { put(it, info.getMemoryStat("summary.$it").toInt() / 1024) }
        }
    }

    private fun open(): Pair<ActivityScenario<SpikeMapActivity>, SpikeMapActivity> {
        val scenario = ActivityScenario.launch(SpikeMapActivity::class.java)
        lateinit var activity: SpikeMapActivity
        scenario.onActivity { activity = it }
        val end = SystemClock.elapsedRealtime() + 20_000
        while (activity.map == null && SystemClock.elapsedRealtime() < end) Thread.sleep(50)
        checkNotNull(activity.map)
        return scenario to activity
    }

    /** Runs [change], waits for the map to go idle and the server quiet, and records what it took. */
    private fun stage(name: String, activity: SpikeMapActivity, timeout: Long = 60_000, change: SpikeMapActivity.() -> Unit): Boolean {
        served.clear(); activity.tileActions.clear(); activity.failures.clear()
        val start = SystemClock.elapsedRealtime()
        activity.runOnUiThread { activity.change() }
        val end = start + timeout
        var idle = false
        while (!idle && SystemClock.elapsedRealtime() < end) {
            Thread.sleep(100)
            val now = SystemClock.elapsedRealtime()
            idle = activity.idleAt > start && now - activity.idleAt > 700 && now - maxOf(lastRequest, start) > 700
        }
        val requests = synchronized(served) { served.toList() }
        report.put(name, JSONObject().apply {
            put("idle", idle); put("idleMs", if (idle) activity.idleAt - start else -1)
            put("memoryMB", memory())
            put("archive", JSONObject().apply {
                val tiles = requests.filter { it.path.startsWith("tiles/") }
                put("requests", tiles.size); put("bytes", tiles.sumOf { it.bytes })
                put("ranges", JSONArray(tiles.map { "${it.range} -> ${it.status} ${it.bytes}" }))
            })
            put("other", JSONArray(requests.filterNot { it.path.startsWith("tiles/") }.map { "${it.path} ${it.status} ${it.bytes}" }))
            put("tileActions", JSONObject(synchronized(activity.tileActions) { activity.tileActions.mapValues { it.value.get() } }))
            put("failures", JSONArray(activity.failures.toList()))
        })
        shot(name)
        return idle
    }

    private fun drawn(activity: SpikeMapActivity, vararg layers: String): Int {
        var count = 0
        instrumentation.runOnMainSync {
            val view = activity.mapView
            count = activity.map!!.queryRenderedFeatures(RectF(0f, 0f, view.width.toFloat(), view.height.toFloat()), *layers).size
        }
        return count
    }

    @Test fun a_basemapThenGeography() {
        report.put("before", memory())
        val (scenario, activity) = open()
        assertTrue(stage("a1-basemap", activity) { show("spike-base", base, "17", 41.88, -87.70, 9.6) })
        assertTrue("water", drawn(activity, "water") > 0)
        assertTrue("place names", drawn(activity, "places_locality") > 0)
        assertTrue(stage("a2-zip", activity) { show("spike-light-en", base, "17", 41.88, -87.70, 9.6) })
        assertEquals(5, drawn(activity, "resource-pin"))
        assertTrue("counts", drawn(activity, "zip-count") >= 8)
        instrumentation.runOnMainSync {
            val map = activity.map!!
            val tapped = map.projection.toScreenLocation(LatLng(41.78236, -87.60027))
            report.put("tapped", map.queryRenderedFeatures(PointF(tapped.x, tapped.y), "zip-fill").map { it.getStringProperty("id") }.toString())
            report.put("attribution", JSONArray(map.style!!.sources.map { "${it.id}: ${it.attribution}" }))
            report.put("metersPerPixelZoom9.6", map.projection.getMetersPerPixelAtLatitude(41.88))
            report.put("density", activity.resources.displayMetrics.density.toDouble())
        }
        assertEquals("[60637]", report.getString("tapped"))
        report.put("accessibility", JSONArray(nodes(instrumentation.uiAutomation.rootInActiveWindow)))
        stage("a3-county", activity) { map!!.cameraPosition = org.maplibre.android.camera.CameraPosition.Builder(map!!.cameraPosition).zoom(7.0).build() }
        assertTrue(drawn(activity, "county-fill") > 0); assertEquals(0, drawn(activity, "zip-fill"))
        stage("a4-state", activity) { map!!.cameraPosition = org.maplibre.android.camera.CameraPosition.Builder(map!!.cameraPosition).zoom(4.5).build() }
        assertTrue(drawn(activity, "state-fill") > 0)
        // The largest ZIP file (Texas, 4.6 MB); the extract has no tiles there.
        stage("a5-texas", activity) { show("spike-light-en", base, "48", 29.76, -95.37, 9.6) }
        assertTrue(drawn(activity, "zip-line") > 0)
        stage("a6-back", activity) { show("spike-light-en", base, "17", 41.88, -87.70, 9.6) }
        scenario.close()
        report.put("closed", memory())
        save("a-geography")
    }

    @Test fun b_darkInSpanish() {
        val (scenario, activity) = open()
        assertTrue(stage("b1-dark-es", activity) { show("spike-dark-es", base, "17", 41.88, -87.70, 9.6) })
        scenario.close(); save("b-dark")
    }

    @Test fun c_serverWithoutRanges() {
        ranges = false
        val (scenario, activity) = open()
        stage("c1-no-ranges", activity, 20_000) { show("spike-base", base, "17", 41.88, -87.70, 9.6) }
        report.put("water", drawn(activity, "water"))
        scenario.close(); save("c-no-ranges")
    }

    @Test fun d_offlineAfterOneLook() {
        val (first, activity) = open()
        assertTrue(stage("d1-online", activity) { show("spike-light-en", base, "17", 41.88, -87.70, 9.6) })
        first.close()
        server.shutdown()
        val (second, again) = open()
        stage("d2-offline", again, 20_000) { show("spike-light-en", base, "17", 41.88, -87.70, 9.6) }
        report.put("offlineWater", drawn(again, "water")); report.put("offlineZips", drawn(again, "zip-line"))
        stage("d3-offline-new-area", again, 15_000) { map!!.cameraPosition = org.maplibre.android.camera.CameraPosition.Builder(map!!.cameraPosition).zoom(8.0).target(LatLng(42.0, -88.0)).build() }
        second.close(); save("d-offline")
    }

    private fun nodes(node: AccessibilityNodeInfo?): List<String> = if (node == null) emptyList() else
        listOfNotNull("${node.className} text=${node.text} description=${node.contentDescription} clickable=${node.isClickable}"
            .takeIf { node.text != null || node.contentDescription != null }) + (0 until node.childCount).flatMap { nodes(node.getChild(it)) }
}
