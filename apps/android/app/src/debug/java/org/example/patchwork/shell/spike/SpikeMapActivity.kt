package org.example.patchwork.shell.spike

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** Throwaway code for #252: one map, started only by its test. */
class SpikeMapActivity : ComponentActivity() {
    lateinit var mapView: MapView
    @Volatile var map: MapLibreMap? = null
    @Volatile var idleAt = 0L
    val tileActions: MutableMap<String, AtomicInteger> = Collections.synchronizedMap(sortedMapOf())
    val failures: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        mapView = MapView(this)
        mapView.onCreate(null)
        mapView.addOnDidBecomeIdleListener { idleAt = SystemClock.elapsedRealtime() }
        mapView.addOnDidFailLoadingMapListener { failures += it }
        mapView.addOnTileActionListener { operation, _, _, _, _, _, source ->
            tileActions.getOrPut("$source:$operation") { AtomicInteger() }.incrementAndGet()
        }
        mapView.getMapAsync { it.uiSettings.isRotateGesturesEnabled = false; map = it }
        setContent {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                AndroidView({ mapView }, Modifier.weight(1f))
                Text("© OpenStreetMap contributors · Protomaps · Boundaries: US Census Bureau, 2020", fontSize = 11.sp)
            }
        }
    }

    fun show(style: String, base: String, state: String, lat: Double, lng: Double, zoom: Double) {
        val json = assets.open("$style.json").bufferedReader().use { it.readText() }
            .replace("__BASE__", base).replace("__STATE__", state)
        val map = checkNotNull(map)
        map.cameraPosition = CameraPosition.Builder().target(LatLng(lat, lng)).zoom(zoom).build()
        map.setStyle(Style.Builder().fromJson(json))
    }

    override fun onStart() { super.onStart(); mapView.onStart() }
    override fun onResume() { super.onResume(); mapView.onResume() }
    override fun onPause() { mapView.onPause(); super.onPause() }
    override fun onStop() { mapView.onStop(); super.onStop() }
    override fun onDestroy() { mapView.onDestroy(); super.onDestroy() }
}
