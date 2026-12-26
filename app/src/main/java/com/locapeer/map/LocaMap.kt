package com.locapeer.map

import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger
import com.google.gson.JsonArray
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.gestures.RotateGestureDetector
import org.maplibre.android.gestures.ShoveGestureDetector
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.atan2
import kotlin.math.roundToInt

/** Where a marker's icon sits relative to its coordinate. */
enum class MarkerAnchor(internal val value: String) { BOTTOM(Property.ICON_ANCHOR_BOTTOM), CENTER(Property.ICON_ANCHOR_CENTER) }

/** A bitmap pin. [id] is reported to `onMarkerClick` when [clickable]; higher [zIndex] draws on top. */
data class MapMarker(
    val id: String,
    val lat: Double,
    val lng: Double,
    val icon: Bitmap,
    val anchor: MarkerAnchor = MarkerAnchor.BOTTOM,
    val clickable: Boolean = true,
    val zIndex: Float = 0f,
)

/**
 * A screen-space icon rotated about its own centre, drawn below the markers. Used for a
 * contact's heading arrow: keeping it out of the pin bitmap means the pin keeps one bitmap (and
 * one texture) however the contact turns.
 */
data class MapArrow(
    val id: String,
    val lat: Double,
    val lng: Double,
    val icon: Bitmap,
    val rotationDegrees: Float,
    val zIndex: Float = 0f,
)

/** A geofence-style circle, drawn as a filled polygon with an outline. Colours are ARGB ints. */
data class MapCircle(
    val lat: Double,
    val lng: Double,
    val radiusMetres: Double,
    val fillArgb: Int,
    val strokeArgb: Int,
    val strokeWidthDp: Float = 2f,
)

/**
 * An arbitrary polygon area, drawn with the same fill/stroke styling as [MapCircle]. Points
 * are (lat, lng) pairs; the ring is closed implicitly.
 */
data class MapPolygon(
    val points: List<Pair<Double, Double>>,
    val fillArgb: Int,
    val strokeArgb: Int,
    val strokeWidthDp: Float = 2f,
)

/** A polyline such as a history trail. */
data class MapLine(val points: List<LatLng>, val argb: Int, val widthDp: Float = 3f)

/**
 * Camera helpers over a ready map. Zoom values here are MapLibre's; convert stored osmdroid-scale
 * values with [MapGeometry.fromLegacyZoom].
 */
class LocaMapController internal constructor(val map: MapLibreMap, val view: MapView) {
    val zoom: Double get() = map.cameraPosition.zoom

    /** The angles the user asked for with a button, until they turn or tilt the map by hand. */
    private var bearingGoal: Double? = null
    private var tiltGoal: Double? = null
    private var tiltedByHand = false

    /** Whether the user has tilted the map by hand since the last call. */
    fun takeTiltedByHand(): Boolean = tiltedByHand.also { tiltedByHand = false }

    init {
        map.addOnRotateListener(object : MapLibreMap.OnRotateListener {
            override fun onRotateBegin(detector: RotateGestureDetector) { bearingGoal = null }
            override fun onRotate(detector: RotateGestureDetector) {}
            override fun onRotateEnd(detector: RotateGestureDetector) {}
        })
        map.addOnShoveListener(object : MapLibreMap.OnShoveListener {
            override fun onShoveBegin(detector: ShoveGestureDetector) {
                tiltGoal = null
                tiltedByHand = true
            }
            override fun onShove(detector: ShoveGestureDetector) {}
            override fun onShoveEnd(detector: ShoveGestureDetector) {}
        })
    }

    fun animateTo(lat: Double, lng: Double, zoom: Double? = null) = animate(LatLng(lat, lng), zoom)

    /**
     * Following someone re-centres the map often, and a new move ends the one under way. Each one
     * finishes the turn or tilt the user asked for, or the map would stop part of the way there.
     * Whatever is not set here stays as it is.
     */
    private fun animate(target: LatLng? = null, zoom: Double? = null) {
        val position = CameraPosition.Builder().target(target)
        zoom?.let { position.zoom(it) }
        bearingGoal?.let { position.bearing(it) }
        tiltGoal?.let { position.tilt(it) }
        map.animateCamera(CameraUpdateFactory.newCameraPosition(position.build()))
    }

    /**
     * Whether two fingers can turn and tilt the map. Taking that away also puts it back flat, with
     * north at the top.
     */
    fun setCanRotate(canRotate: Boolean) {
        map.uiSettings.isRotateGesturesEnabled = canRotate
        map.uiSettings.isTiltGesturesEnabled = canRotate
        // Only if it is needed: a move here would end one under way, such as the first framing.
        val position = map.cameraPosition
        if (!canRotate && (position.bearing != 0.0 || position.tilt != 0.0)) faceNorth()
    }

    /** Put north at the top again, with the map flat. */
    fun faceNorth() {
        bearingGoal = 0.0
        tiltGoal = 0.0
        animate()
    }

    /** Lean the map back for the 3D view, or lay it flat again. */
    fun setTilted(tilted: Boolean, animate: Boolean = true) {
        val goal = if (tilted) MAP_MAX_TILT else 0.0
        tiltGoal = goal
        if (animate) animate() else map.moveCamera(CameraUpdateFactory.tiltTo(goal))
    }

    /** [setTilted], unless the map already is or is on its way, by hand to any angle included. */
    fun matchTilted(tilted: Boolean) {
        val isTilted = looksTilted(tiltGoal ?: map.cameraPosition.tilt)
        if (isTilted != tilted) setTilted(tilted)
    }

    /**
     * Which way something heading [heading] degrees from north at ([lat], [lng]) goes on the screen,
     * in degrees clockwise from straight up. On a tilted map streets run together into the
     * distance, so this depends on the place as well.
     */
    fun headingOnScreen(lat: Double, lng: Double, heading: Double): Double {
        val position = map.cameraPosition
        val flat = heading - position.bearing
        if (!looksTilted(position.tilt)) return flat
        val (aheadLat, aheadLng) = MapGeometry.pointAlong(lat, lng, heading, 10 * MapGeometry.metresPerDp(lat, position.zoom))
        val from = map.projection.toScreenLocation(LatLng(lat, lng))
        val ahead = map.projection.toScreenLocation(LatLng(aheadLat, aheadLng))
        val angle = Math.toDegrees(atan2((ahead.x - from.x).toDouble(), (from.y - ahead.y).toDouble()))
        return if (angle.isFinite()) angle else flat
    }

    fun moveTo(lat: Double, lng: Double, zoom: Double? = null) {
        val target = LatLng(lat, lng)
        map.moveCamera(if (zoom == null) CameraUpdateFactory.newLatLng(target) else CameraUpdateFactory.newLatLngZoom(target, zoom))
    }

    /**
     * Frame [points] with [paddingPx] around them. A single point (or points too close together to
     * form bounds) is centred at [singlePointZoom] instead, since there is nothing to fit.
     */
    fun fit(points: List<LatLng>, paddingPx: Int, animate: Boolean, singlePointZoom: Double) {
        if (points.isEmpty()) return
        whenLaidOut {
            val lats = points.map { it.latitude }
            val lngs = points.map { it.longitude }
            val tiny = lats.max() - lats.min() < 1e-4 && lngs.max() - lngs.min() < 1e-4
            val update = if (points.size == 1 || tiny) {
                CameraUpdateFactory.newLatLngZoom(LatLng(lats.average(), lngs.average()), singlePointZoom)
            } else {
                CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().includes(points).build(), paddingPx)
            }
            if (animate) map.animateCamera(update) else map.moveCamera(update)
        }
    }

    /** Bounds fitting needs the view's size; run [block] now if measured, else after first layout. */
    private fun whenLaidOut(block: () -> Unit) {
        if (view.width > 0 && view.height > 0) {
            block()
            return
        }
        /** Runs [block] after the first real layout, and gives up if the view goes away first. */
        class PendingLayout(
            private val view: View,
            private val block: () -> Unit
        ) : View.OnLayoutChangeListener, View.OnAttachStateChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (v.width == 0 || v.height == 0) return
                detach()
                block()
            }

            override fun onViewAttachedToWindow(v: View) = Unit

            // The screen can close before the map is ever laid out. The camera move must not run
            // then: by that point the map is destroyed and the listener would outlive its view.
            override fun onViewDetachedFromWindow(v: View) = detach()

            private fun detach() {
                view.removeOnLayoutChangeListener(this)
                view.removeOnAttachStateChangeListener(this)
            }
        }
        val pending = PendingLayout(view, block)
        view.addOnLayoutChangeListener(pending)
        view.addOnAttachStateChangeListener(pending)
    }
}

private const val OSM_SOURCE = "osm"
private const val OSM_LAYER = "osm-tiles"
private const val CIRCLE_SOURCE = "loca-circles"
private const val CIRCLE_FILL_LAYER = "loca-circles-fill"
private const val CIRCLE_LINE_LAYER = "loca-circles-line"
private const val LINE_SOURCE = "loca-lines"
private const val LINE_LAYER = "loca-lines"
private const val MARKER_SOURCE = "loca-markers"
private const val MARKER_LAYER = "loca-markers"
private const val ARROW_SOURCE = "loca-arrows"
private const val ARROW_LAYER = "loca-arrows"

/** OpenStreetMap's standard raster tiles, as osmdroid's MAPNIK source used. No API key needed. */
private const val OSM_TILE_URL = "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
private const val OSM_ATTRIBUTION = "<a href=\"https://www.openstreetmap.org/copyright\">© OpenStreetMap contributors</a>"
private const val OSM_MAX_ZOOM = 19f
/** MapLibre zoom (512 px world) at which OSM tiles stop gaining detail; a little overzoom is fine. */
private const val MAP_MAX_ZOOM = 19.0

/** How far the map leans back in the 3D view, in degrees. Further, and street names are too squashed to read. */
private const val MAP_MAX_TILT = 50.0

/** A lean of less than a degree looks flat. */
private fun looksTilted(tilt: Double) = tilt >= 1.0

/**
 * The app's map: OpenStreetMap raster tiles rendered by MapLibre Native, with optional dark
 * styling, bitmap markers, circles and lines, plus the scale bar and compass overlays.
 * The MapView's lifecycle follows the hosting screen's.
 *
 * [onReady] runs once the style has loaded, with a [LocaMapController] for camera control.
 * [onMapClick] / [onMapLongClick] return true when they consumed the gesture. [onCameraIdle]
 * reports where the camera settled after each move, in MapLibre zoom.
 */
@Composable
fun LocaMap(
    modifier: Modifier = Modifier,
    isDark: Boolean = false,
    markers: List<MapMarker> = emptyList(),
    arrows: List<MapArrow> = emptyList(),
    /** How far below its point on the map each arrow's centre goes, in style pixels: negative, up to the pin's ring. */
    arrowOffsetY: Float = 0f,
    circles: List<MapCircle> = emptyList(),
    polygons: List<MapPolygon> = emptyList(),
    lines: List<MapLine> = emptyList(),
    showScaleBar: Boolean = false,
    /** Lets the user turn and tilt the map, with a compass that puts it back and a 2D/3D button. */
    canRotate: Boolean = false,
    /** Whether the map leans back, if [canRotate]. The user's own changes come out of [onTiltedChange]. */
    tilted: Boolean = false,
    onTiltedChange: ((Boolean) -> Unit)? = null,
    /** Keeps the controls at the top right clear of something that covers the map this far down. */
    controlsBelow: Dp = 0.dp,
    onMarkerClick: ((String) -> Unit)? = null,
    onMapClick: ((LatLng) -> Boolean)? = null,
    onMapLongClick: ((LatLng) -> Boolean)? = null,
    onCameraIdle: ((target: LatLng, zoom: Double) -> Unit)? = null,
    /** Called when the user starts dragging (panning) the map by hand - never for zoom
     *  gestures or programmatic moves such as animateTo - so callers can drop a follow mode. */
    onUserCameraMove: (() -> Unit)? = null,
    onReady: (LocaMapController) -> Unit = {},
    configureView: (MapView) -> Unit = {},
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val context = LocalContext.current
    val densityDpi = LocalResources.current.displayMetrics.densityDpi
    val lifecycleOwner = LocalLifecycleOwner.current
    val markerClick by rememberUpdatedState(onMarkerClick)
    val mapClick by rememberUpdatedState(onMapClick)
    val mapLongClick by rememberUpdatedState(onMapLongClick)
    val ready by rememberUpdatedState(onReady)
    val cameraIdle by rememberUpdatedState(onCameraIdle)
    val userCameraMove by rememberUpdatedState(onUserCameraMove)
    val tiltedChange by rememberUpdatedState(onTiltedChange)
    val startsTilted by rememberUpdatedState(canRotate && tilted)

    val mapView = remember {
        MapLibre.getInstance(context.applicationContext)
        // Texture mode renders into a TextureView instead of the default GLSurfaceView. A
        // SurfaceView is a separate window layer punched through the view hierarchy, so until
        // the style has loaded and MapLibre has drawn its first frames the hole shows black - and
        // because the map screen enters with a fade, that black surface is visible for the
        // length of the animation. A TextureView is composited with the rest of the UI, so it
        // fades, clips and transforms like any other view. The cost is some extra GPU memory
        // and slightly slower drawing; four screens host a map, but only one at a time.
        MapView(context, MapLibreMapOptions.createFromAttributes(context).textureMode(true)).apply {
            onCreate(null)
            configureView(this)
        }
    }
    val registeredArrowImages = remember { HashSet<String>() }
    var loaded by remember { mutableStateOf<Pair<LocaMapController, Style>?>(null) }
    var camera by remember { mutableStateOf<Pair<Double, Double>?>(null) } // (lat, zoom)
    var bearing by remember { mutableDoubleStateOf(0.0) }
    var tilt by remember { mutableDoubleStateOf(0.0) }
    var cameraMoves by remember { mutableIntStateOf(0) }
    val registeredImages = remember { HashSet<String>() }
    // A number per bitmap. identityHashCode can be the same for two of them, which would show one
    // person's pin with another's picture.
    val imageIds = remember { WeakHashMap<Bitmap, Int>() }
    val nextImageId = remember { AtomicInteger() }
    fun imageId(bitmap: Bitmap) = imageIds.getOrPut(bitmap) { nextImageId.getAndIncrement() }
    // Set when the MapView is destroyed. getMapAsync and setStyle callbacks can still arrive
    // after the screen is gone; touching a destroyed map crashes the native renderer.
    val disposed = remember { AtomicBoolean(false) }

    // The view belongs to this composition. Replacing a lifecycle owner only
    // detaches its observer and pauses the view, which the new owner will reuse.
    DisposableEffect(mapView) {
        onDispose {
            disposed.set(true)
            mapView.onDestroy()
        }
    }

    // Mirror the screen's lifecycle onto the MapView. addObserver replays the events up to the
    // current state, so a map created on an already-resumed screen still starts and resumes.
    DisposableEffect(lifecycleOwner, mapView) {
        var state = Lifecycle.State.CREATED
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> { mapView.onStart(); state = Lifecycle.State.STARTED }
                Lifecycle.Event.ON_RESUME -> { mapView.onResume(); state = Lifecycle.State.RESUMED }
                Lifecycle.Event.ON_PAUSE -> { mapView.onPause(); state = Lifecycle.State.STARTED }
                Lifecycle.Event.ON_STOP -> { mapView.onStop(); state = Lifecycle.State.CREATED }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (state == Lifecycle.State.RESUMED) mapView.onPause()
            if (state.isAtLeast(Lifecycle.State.STARTED)) mapView.onStop()
        }
    }

    DisposableEffect(mapView) {
        mapView.getMapAsync { map ->
            if (disposed.get()) return@getMapAsync
            map.uiSettings.apply {
                // See setCanRotate for these two.
                isRotateGesturesEnabled = false
                isTiltGesturesEnabled = false
                isCompassEnabled = false
                isLogoEnabled = false
                // The built-in "i" button is replaced by the always-visible MapAttribution text.
                isAttributionEnabled = false
            }
            map.setMaxZoomPreference(MAP_MAX_ZOOM)
            map.setMaxPitchPreference(MAP_MAX_TILT)
            // OnMoveListener covers pan/drag only, not pinch or double-tap zoom, so a user
            // can zoom in on whatever they are following without breaking the follow.
            map.addOnMoveListener(object : MapLibreMap.OnMoveListener {
                override fun onMoveBegin(detector: org.maplibre.android.gestures.MoveGestureDetector) {
                    userCameraMove?.invoke()
                }
                override fun onMove(detector: org.maplibre.android.gestures.MoveGestureDetector) {}
                override fun onMoveEnd(detector: org.maplibre.android.gestures.MoveGestureDetector) {}
            })
            map.addOnCameraMoveListener {
                val position = map.cameraPosition
                camera = (position.target?.latitude ?: 0.0) to position.zoom
                bearing = position.bearing
                tilt = position.tilt
                cameraMoves++
            }
            map.addOnCameraIdleListener {
                val position = map.cameraPosition
                camera = (position.target?.latitude ?: 0.0) to position.zoom
                bearing = position.bearing
                tilt = position.tilt
                cameraMoves++
                position.target?.let { cameraIdle?.invoke(it, position.zoom) }
                if (loaded?.first?.takeTiltedByHand() == true) tiltedChange?.invoke(looksTilted(position.tilt))
            }
            map.addOnMapClickListener { point ->
                val hit = markerAt(map, point)
                if (hit != null) {
                    markerClick?.invoke(hit)
                    true
                } else {
                    mapClick?.invoke(point) ?: false
                }
            }
            map.addOnMapLongClickListener { point -> mapLongClick?.invoke(point) ?: false }
            map.setStyle(baseStyle()) { style ->
                if (disposed.get()) return@setStyle
                addOverlayLayers(style)
                val controller = LocaMapController(map, mapView)
                camera = map.cameraPosition.let { (it.target?.latitude ?: 0.0) to it.zoom }
                loaded = controller to style
                if (startsTilted) controller.setTilted(true, animate = false)
                ready(controller)
            }
        }
        onDispose {
            disposed.set(true)
            loaded = null
        }
    }

    LaunchedEffect(loaded, canRotate, tilted) {
        val controller = loaded?.first ?: return@LaunchedEffect
        controller.setCanRotate(canRotate)
        if (canRotate) controller.matchTilted(tilted)
    }
    LaunchedEffect(loaded, isDark) {
        val style = loaded?.second ?: return@LaunchedEffect
        style.getLayerAs<RasterLayer>(OSM_LAYER)?.setProperties(*rasterStyle(isDark))
    }
    LaunchedEffect(loaded, markers) {
        val style = loaded?.second ?: return@LaunchedEffect
        val used = HashSet<String>()
        val features = markers.mapIndexed { index, m ->
            val key = "icon-" + imageId(m.icon)
            if (used.add(key) && !registeredImages.contains(key)) {
                // MapLibre sizes images by bitmap density; an unset density would draw them at 0 px.
                if (m.icon.density == Bitmap.DENSITY_NONE) m.icon.density = densityDpi
                style.addImage(key, m.icon)
                registeredImages.add(key)
            }
            Feature.fromGeometry(Point.fromLngLat(m.lng, m.lat)).apply {
                addStringProperty("id", m.id)
                addStringProperty("icon", key)
                addStringProperty("anchor", m.anchor.value)
                addStringProperty("click", if (m.clickable) "1" else "0")
                addNumberProperty("z", m.zIndex)
                // Source order: among equal sort keys, a later feature draws on top.
                addNumberProperty("order", index)
            }
        }
        style.getSourceAs<GeoJsonSource>(MARKER_SOURCE)?.setGeoJson(FeatureCollection.fromFeatures(features))
        // Icons are regenerated as pins change; drop the ones no marker uses any more.
        val toRemove = registeredImages - used
        registeredImages.removeAll(toRemove)
        toRemove.forEach { style.removeImage(it) }
    }
    LaunchedEffect(loaded, arrows, arrowOffsetY) {
        val style = loaded?.second ?: return@LaunchedEffect
        val used = HashSet<String>()
        val icons = arrows.map { a ->
            val key = "arrow-icon-" + imageId(a.icon)
            if (used.add(key) && !registeredArrowImages.contains(key)) {
                if (a.icon.density == Bitmap.DENSITY_NONE) a.icon.density = densityDpi
                style.addImage(key, a.icon)
                registeredArrowImages.add(key)
            }
            key
        }
        // Where an arrow points on the screen depends on how the map lies. Whole degrees are enough
        // for the eye, and keep a moving map from redrawing the arrows every frame.
        val controller = loaded?.first ?: return@LaunchedEffect
        snapshotFlow {
            cameraMoves
            arrows.map { controller.headingOnScreen(it.lat, it.lng, it.rotationDegrees.toDouble()).roundToInt() }
        }.collect { rotations ->
            val features = arrows.mapIndexed { index, a ->
                val rotation = rotations[index].toDouble()
                val (offsetX, offsetY) = MapGeometry.offsetBeforeRotation(rotation, arrowOffsetY.toDouble())
                Feature.fromGeometry(Point.fromLngLat(a.lng, a.lat)).apply {
                    addStringProperty("id", a.id)
                    addStringProperty("icon", icons[index])
                    addNumberProperty("rot", rotation)
                    addProperty("offset", JsonArray().apply { add(offsetX); add(offsetY) })
                    addNumberProperty("z", a.zIndex)
                }
            }
            style.getSourceAs<GeoJsonSource>(ARROW_SOURCE)?.setGeoJson(FeatureCollection.fromFeatures(features))
            val toRemove = registeredArrowImages - used
            registeredArrowImages.removeAll(toRemove)
            toRemove.forEach { style.removeImage(it) }
        }
    }
    LaunchedEffect(loaded, circles, polygons) {
        val style = loaded?.second ?: return@LaunchedEffect
        val circleFeatures = circles.map { c ->
            val ring = MapGeometry.circle(c.lat, c.lng, c.radiusMetres).map { (lat, lng) -> Point.fromLngLat(lng, lat) }
            Feature.fromGeometry(Polygon.fromLngLats(listOf(ring))).apply {
                addStringProperty("fill", rgba(c.fillArgb))
                addStringProperty("stroke", rgba(c.strokeArgb))
                addNumberProperty("width", c.strokeWidthDp)
            }
        }
        val polygonFeatures = polygons.filter { it.points.size >= 3 }.map { p ->
            // GeoJSON linear rings must repeat the first point at the end; stored rings don't.
            val vertices = if (p.points.first() == p.points.last()) p.points else p.points + p.points.first()
            val ring = vertices.map { (lat, lng) -> Point.fromLngLat(lng, lat) }
            Feature.fromGeometry(Polygon.fromLngLats(listOf(ring))).apply {
                addStringProperty("fill", rgba(p.fillArgb))
                addStringProperty("stroke", rgba(p.strokeArgb))
                addNumberProperty("width", p.strokeWidthDp)
            }
        }
        style.getSourceAs<GeoJsonSource>(CIRCLE_SOURCE)
            ?.setGeoJson(FeatureCollection.fromFeatures(circleFeatures + polygonFeatures))
    }
    LaunchedEffect(loaded, lines) {
        val style = loaded?.second ?: return@LaunchedEffect
        val features = lines.filter { it.points.size >= 2 }.map { l ->
            Feature.fromGeometry(LineString.fromLngLats(l.points.map { Point.fromLngLat(it.longitude, it.latitude) })).apply {
                addStringProperty("color", rgba(l.argb))
                addNumberProperty("width", l.widthDp)
            }
        }
        style.getSourceAs<GeoJsonSource>(LINE_SOURCE)?.setGeoJson(FeatureCollection.fromFeatures(features))
    }

    Box(modifier = modifier) {
        AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())
        // Read inside, so a moving camera redraws the scale bar and not the whole map each frame.
        if (showScaleBar) MapScaleBar(camera = { camera }, isDark = isDark, below = controlsBelow)
        if (canRotate) {
            MapCompass(bearing = { bearing }, tilt = { tilt }, below = controlsBelow) {
                loaded?.first?.faceNorth()
                onTiltedChange?.invoke(false)
            }
            val leaning by remember { derivedStateOf { looksTilted(tilt) } }
            MapTiltButton(tilted = leaning, below = controlsBelow) {
                loaded?.first?.setTilted(!leaning)
                onTiltedChange?.invoke(!leaning)
            }
        }
        MapAttribution(isDark = isDark)
        overlay()
    }
}

/**
 * The clickable marker drawn on top under [point], if any. queryRenderedFeatures does not
 * return features in draw order, so where pins overlap, pick the one the user can see: the
 * highest sort key ("z"), then the latest in source order.
 */
private fun markerAt(map: MapLibreMap, point: LatLng): String? {
    val screen = map.projection.toScreenLocation(point)
    return map.queryRenderedFeatures(screen, MARKER_LAYER)
        .filter { it.getStringProperty("click") == "1" }
        .maxWithOrNull(
            compareBy<Feature>(
                { it.getNumberProperty("z")?.toDouble() ?: 0.0 },
                { it.getNumberProperty("order")?.toInt() ?: 0 }
            )
        )
        ?.getStringProperty("id")
}

private fun baseStyle(): Style.Builder {
    val tiles = TileSet("2.2.0", OSM_TILE_URL).apply {
        attribution = OSM_ATTRIBUTION
        setMaxZoom(OSM_MAX_ZOOM)
    }
    return Style.Builder()
        .withSource(RasterSource(OSM_SOURCE, tiles, 256))
        .withLayer(RasterLayer(OSM_LAYER, OSM_SOURCE))
}

private fun addOverlayLayers(style: Style) {
    style.addSource(GeoJsonSource(CIRCLE_SOURCE))
    style.addSource(GeoJsonSource(LINE_SOURCE))
    style.addSource(GeoJsonSource(MARKER_SOURCE))
    style.addSource(GeoJsonSource(ARROW_SOURCE))
    style.addLayer(
        FillLayer(CIRCLE_FILL_LAYER, CIRCLE_SOURCE).withProperties(
            PropertyFactory.fillColor(Expression.toColor(Expression.get("fill")))
        )
    )
    style.addLayer(
        LineLayer(CIRCLE_LINE_LAYER, CIRCLE_SOURCE).withProperties(
            PropertyFactory.lineColor(Expression.toColor(Expression.get("stroke"))),
            PropertyFactory.lineWidth(Expression.get("width")),
        )
    )
    style.addLayer(
        LineLayer(LINE_LAYER, LINE_SOURCE).withProperties(
            PropertyFactory.lineColor(Expression.toColor(Expression.get("color"))),
            PropertyFactory.lineWidth(Expression.get("width")),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
        )
    )
    // Below the pins, so an arrow never covers the eye badge of a contact who is watching. Each one
    // rotates about its own centre, which the offset places on the pin's ring, so the bearing is a
    // property of the feature and never a new bitmap. It has to be the icon's offset: a layer
    // translation slides along the ground, which takes arrows off their pins on a tilted map.
    style.addLayer(
        SymbolLayer(ARROW_LAYER, ARROW_SOURCE).withProperties(
            PropertyFactory.iconImage(Expression.get("icon")),
            PropertyFactory.iconRotate(Expression.get("rot")),
            PropertyFactory.iconOffset(Expression.get("offset")),
            PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_VIEWPORT),
            PropertyFactory.iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_VIEWPORT),
            PropertyFactory.iconAnchor(Property.ICON_ANCHOR_CENTER),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true),
            PropertyFactory.symbolSortKey(Expression.get("z")),
        )
    )
    style.addLayer(
        SymbolLayer(MARKER_LAYER, MARKER_SOURCE).withProperties(
            PropertyFactory.iconImage(Expression.get("icon")),
            PropertyFactory.iconAnchor(Expression.get("anchor")),
            // On a tilted map MapLibre shrinks distant icons, but not ones with an offset, as the
            // arrows have. This gives both the same size, so an arrow still fits its pin.
            PropertyFactory.iconOffset(arrayOf(0f, 0f)),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true),
            PropertyFactory.symbolSortKey(Expression.get("z")),
        )
    )
}

/**
 * Dark mode recolours the same OSM tiles instead of using a separate dark tile server: fully
 * desaturated, with brightness inverted (light land becomes dark, dark labels become light).
 * Swapping the brightness bounds is what inverts it.
 */
private fun rasterStyle(isDark: Boolean) = if (isDark) {
    arrayOf(
        PropertyFactory.rasterSaturation(-1f),
        PropertyFactory.rasterBrightnessMin(0.98f),
        PropertyFactory.rasterBrightnessMax(0.08f),
    )
} else {
    arrayOf(
        PropertyFactory.rasterSaturation(0f),
        PropertyFactory.rasterBrightnessMin(0f),
        PropertyFactory.rasterBrightnessMax(1f),
    )
}

/** ARGB int to a MapLibre colour string. */
internal fun rgba(argb: Int): String = String.format(
    Locale.US, "rgba(%d, %d, %d, %.3f)",
    (argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF, ((argb ushr 24) and 0xFF) / 255f
)
