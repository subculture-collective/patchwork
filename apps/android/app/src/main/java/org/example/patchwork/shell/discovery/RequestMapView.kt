package org.example.patchwork.shell.discovery

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.gson.JsonObject
import java.net.URI
import kotlin.math.hypot
import kotlinx.coroutines.delay
import okhttp3.HttpUrl
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.style.expressions.Expression.*
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.tile.TileOperation
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point

/** What the drawn map tells the screen. */
interface RequestMapEvents {
    fun drawn()
    fun unavailable()
    fun read(file: HttpUrl, read: Boolean)
    fun moved(camera: MapCamera, view: MapBox)
    fun arrived(move: MapMove)
    fun chosen(level: MapLevel, id: String) {}
    fun pinChosen(id: String) {}
}

/**
 * The drawn map. TalkBack sees one element with [description]; the buttons and the list beside it do
 * everything a gesture does. Gives up after [limitMillis] without a base map, because the SDK reports no error
 * for an archive it cannot read.
 */
@Composable
internal fun RequestMapView(files: MapFiles, camera: MapCamera?, move: MapMove?, drawing: MapDrawing?, drawn: Boolean,
    description: String, limitMillis: Long, events: RequestMapEvents, modifier: Modifier = Modifier,
    maxZoom: Double = RequestMapViewModel.MAX_ZOOM) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val language = if (LocalConfiguration.current.locales[0].language == "es") "es" else "en"
    val current by rememberUpdatedState(events)
    val holder = remember { runCatching { MapHolder(context, files, camera, maxZoom, dark, language) { current } }.getOrNull() }
    if (holder == null) {
        // The phone cannot load the SDK's native code.
        LaunchedEffect(Unit) { events.unavailable() }
        return
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        lifecycle.addObserver(holder)
        onDispose { lifecycle.removeObserver(holder); holder.close() }
    }
    LaunchedEffect(drawn) {
        if (!drawn) { delay(limitMillis); events.unavailable() }
    }
    AndroidView({ holder.view }, modifier.semantics { contentDescription = description }) {
        holder.move(move)
        holder.draw(drawing)
    }
}

/** Keeps a drag on the map from scrolling the page. */
private class MapFrame(context: Context) : FrameLayout(context) {
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        return false
    }
}

/** One map view, from its creation until it leaves the screen. */
@SuppressLint("ViewConstructor")
private class MapHolder(context: Context, private val files: MapFiles, camera: MapCamera?, maxZoom: Double, dark: Boolean, language: String,
    private val events: () -> RequestMapEvents) : LifecycleEventObserver {
    val view = MapFrame(context)
    private val map: MapView
    private var ready: MapLibreMap? = null
    private var style: Style? = null
    private var state = Lifecycle.State.INITIALIZED
    private var closed = false
    private var nextMove: MapMove? = null
    private var nextDrawing: MapDrawing? = null
    private var shown: MapDrawing? = null
    private val added = mutableSetOf<String>()
    private val colors: JSONObject

    init {
        MapLibre.getInstance(context.applicationContext)
        HttpRequestUtil.setOkHttpClient(mapClient(files) { file, read -> tell { read(file, read) } })
        fun asset(name: String) = context.assets.open("map/$name").bufferedReader().use { it.readText() }
        val appearance = if (dark) "dark" else "light"
        colors = JSONObject(asset("overlays.json")).getJSONObject(appearance)
        val json = asset("style-$appearance-$language.json").replace("pmtiles://ARCHIVE", "pmtiles://${files.archive}")
        val options = MapLibreMapOptions.createFromAttributes(context)
            // A texture moves with the page it is in; the default surface draws over it.
            .textureMode(true)
            // The credit beside the map is always readable, and the SDK's is behind a button.
            .attributionEnabled(false).logoEnabled(false).compassEnabled(false)
            .rotateGesturesEnabled(false).tiltGesturesEnabled(false)
            .minZoomPreference(RequestMapViewModel.MIN_ZOOM).maxZoomPreference(maxZoom)
        camera?.let { options.camera(CameraPosition.Builder().target(LatLng(it.latitude, it.longitude)).zoom(it.zoom).build()) }
        map = MapView(context, options)
        // The frame's own description is the one TalkBack reads.
        map.importantForAccessibility = FrameLayout.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.addView(map)
        map.addOnDidFailLoadingMapListener { tell { unavailable() } }
        map.addOnTileActionListener { action, _, _, _, _, _, source ->
            if (action == TileOperation.EndParse && source == "protomaps") tell { drawn() }
        }
        map.getMapAsync { loaded ->
            loaded.addOnCameraIdleListener { report(loaded) }
            loaded.addOnMapClickListener { point -> choose(loaded, point) }
            loaded.setStyle(Style.Builder().fromJson(json)) { style = it; draw(nextDrawing) }
            map.doOnLayout { ready = loaded; move(nextMove); report(loaded) }
        }
    }

    /** SDK threads report too, and may still do so after the map has gone. */
    private fun tell(what: RequestMapEvents.() -> Unit) { view.post { if (!closed) events().what() } }

    private fun report(loaded: MapLibreMap) {
        val target = loaded.cameraPosition.target ?: return
        val box = loaded.projection.visibleRegion.latLngBounds
        val moved = MapCamera(target.latitude, target.longitude, loaded.cameraPosition.zoom)
        val shown = MapBox(box.longitudeWest, box.latitudeSouth, box.longitudeEast, box.latitudeNorth)
        tell { moved(moved, shown) }
    }

    fun move(move: MapMove?) {
        nextMove = move
        val loaded = ready ?: return
        if (move == null) return
        nextMove = null
        val fit = move.box?.let { loaded.getCameraForLatLngBounds(LatLngBounds.from(it.north, it.east, it.south, it.west)) }
        val target = fit?.target ?: loaded.cameraPosition.target ?: return
        // No animation: nothing on the page moves by itself.
        loaded.moveCamera(CameraUpdateFactory.newLatLngZoom(target, maxOf(fit?.zoom ?: 0.0, move.zoom)))
        // The new view first: once the move is over, the files of what is in view are read.
        report(loaded)
        tell { arrived(move) }
    }

    private fun choose(loaded: MapLibreMap, point: LatLng): Boolean {
        val finger = loaded.projection.toScreenLocation(point)
        if (shown?.pins != null) return choosePin(loaded, finger)
        // The number first, then the smallest area under the finger.
        val layers = listOf("counts") + listOf("-zip", "-county", "states").flatMap { end -> added.filter { it.endsWith(end) } }.map { "$it-fill" }
        layers.forEach { layer ->
            val feature = loaded.queryRenderedFeatures(finger, layer).firstOrNull() ?: return@forEach
            val level = when {
                layer == "counts" -> MapLevel.valueOf(feature.getStringProperty("level"))
                layer.contains("-zip") -> MapLevel.ZIPS
                layer.contains("-county") -> MapLevel.COUNTIES
                else -> MapLevel.STATES
            }
            tell { chosen(level, feature.getStringProperty("id")) }
            return true
        }
        return false
    }

    /** The pin nearest to the finger, within the 48 dp a touch target needs. */
    private fun choosePin(loaded: MapLibreMap, finger: PointF): Boolean {
        val reach = 24 * view.resources.displayMetrics.density
        val near = RectF(finger.x - reach, finger.y - reach, finger.x + reach, finger.y + reach)
        val pin = loaded.queryRenderedFeatures(near, "pins").minByOrNull {
            val at = it.geometry() as Point
            loaded.projection.toScreenLocation(LatLng(at.latitude(), at.longitude())).let { pin -> hypot(pin.x - finger.x, pin.y - finger.y) }
        } ?: return false
        tell { pinChosen(pin.getStringProperty("id")) }
        return true
    }

    fun draw(drawing: MapDrawing?) {
        nextDrawing = drawing
        val style = style ?: return
        if (drawing == null || drawing == shown || closed) return
        shown = drawing
        drawing.pins?.let { return drawPins(style, it) }
        val wanted = setOf("states") + drawing.counties.map { "$it-county" } + drawing.zips.map { "$it-zip" }
        // A state's files leave the memory with the state.
        (added - wanted).forEach { file ->
            style.removeLayer("$file-fill"); style.removeLayer("$file-line"); style.removeSource(file)
            added.remove(file)
        }
        wanted.forEach { file ->
            if (added.add(file)) addBoundary(style, file)
            val selected = eq(get("id"), literal(drawing.selected))
            val zip = file.endsWith("-zip")
            style.getLayerAs<FillLayer>("$file-fill")?.apply {
                if (zip) setFilter(`in`(get("id"), literal(drawing.zipIds.toTypedArray())))
                setProperties(fillOpacity(switchCase(selected, literal(if (zip) 0.3f else 0.15f), literal(if (file.endsWith("-county")) 0.025f else 0.09f))))
            }
            style.getLayerAs<LineLayer>("$file-line")?.apply {
                if (zip) setFilter(`in`(get("id"), literal(drawing.zipIds.toTypedArray())))
                setProperties(lineWidth(switchCase(selected, literal(2.5f), literal(1f))))
            }
        }
        val counts = FeatureCollection.fromFeatures(drawing.areas.map { area ->
            Feature.fromGeometry(Point.fromLngLat(area.longitude, area.latitude), JsonObject().apply {
                addProperty("id", area.id); addProperty("level", area.level.name); addProperty("count", area.count)
            })
        })
        style.getSourceAs<GeoJsonSource>("counts")?.setGeoJson(counts) ?: run {
            style.addSource(GeoJsonSource("counts", counts))
            style.addLayer(SymbolLayer("counts", "counts").withProperties(
                textField(toString(get("count"))), textFont(arrayOf("Noto Sans Medium")), textSize(17f),
                // Where two numbers would overlap, the larger one stays.
                symbolSortKey(subtract(get("count"))), textPadding(4f),
                textColor(colors.getString("text")), textHaloColor(colors.getString("halo")), textHaloWidth(2f)))
        }
    }

    private fun drawPins(style: Style, pins: List<MapPin>) {
        val features = FeatureCollection.fromFeatures(pins.map { pin ->
            Feature.fromGeometry(Point.fromLngLat(pin.longitude, pin.latitude), JsonObject().apply {
                addProperty("id", pin.id); addProperty("count", pin.count)
            })
        })
        style.getSourceAs<GeoJsonSource>("pins")?.let { it.setGeoJson(features); return }
        style.addSource(GeoJsonSource("pins", features))
        val several = gt(get("count"), literal(1))
        style.addLayer(CircleLayer("pins", "pins").withProperties(
            circleRadius(switchCase(several, literal(16f), literal(8f))), circleColor(colors.getString("area")),
            circleStrokeColor(colors.getString("halo")), circleStrokeWidth(2f)))
        style.addLayer(SymbolLayer("pin-counts", "pins").withFilter(several).withProperties(
            textField(toString(get("count"))), textFont(arrayOf("Noto Sans Medium")), textSize(14f),
            textColor(colors.getString("halo")), textAllowOverlap(true), textIgnorePlacement(true)))
    }

    private fun addBoundary(style: Style, file: String) {
        val level = when { file.endsWith("-zip") -> MapLevel.ZIPS; file.endsWith("-county") -> MapLevel.COUNTIES; else -> MapLevel.STATES }
        val color = colors.getString(if (level == MapLevel.COUNTIES) "county" else "area")
        style.addSource(GeoJsonSource(file, URI(files.boundary(file).toString())))
        val fill = FillLayer("$file-fill", file).withProperties(fillColor(colors.getString("area")))
        val line = LineLayer("$file-line", file).withProperties(lineColor(color))
        listOf(fill, line).forEach { layer ->
            layer.minZoom = level.from.toFloat()
            if (level == MapLevel.STATES) layer.maxZoom = MapLevel.COUNTIES.from.toFloat()
            // Under the place names, which are the style's last layers.
            style.addLayerBelow(layer, FIRST_LABEL)
        }
    }

    override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) = follow(event)

    private fun follow(event: Lifecycle.Event) {
        if (closed) return
        when (event) {
            Lifecycle.Event.ON_CREATE -> map.onCreate(null)
            Lifecycle.Event.ON_START -> map.onStart()
            Lifecycle.Event.ON_RESUME -> map.onResume()
            Lifecycle.Event.ON_PAUSE -> map.onPause()
            Lifecycle.Event.ON_STOP -> map.onStop()
            Lifecycle.Event.ON_DESTROY -> { closed = true; map.onDestroy() }
            Lifecycle.Event.ON_ANY -> return
        }
        state = event.targetState
    }

    /** Runs the lifecycle down from wherever it is, so that the SDK frees its memory. */
    fun close() {
        while (!closed) follow(Lifecycle.Event.downFrom(state) ?: Lifecycle.Event.ON_DESTROY)
    }

    private companion object { const val FIRST_LABEL = "water_waterway_label" }
}
