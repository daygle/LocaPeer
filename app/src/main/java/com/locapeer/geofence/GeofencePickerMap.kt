package com.locapeer.geofence

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.view.MotionEvent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.DrawableCompat
import com.locapeer.R
import com.locapeer.ui.theme.GeofenceBoth
import com.locapeer.util.GeoMath
import kotlin.math.hypot
import org.maplibre.android.geometry.LatLng
import com.locapeer.map.LocaMap
import com.locapeer.map.LocaMapController
import com.locapeer.map.MapCircle
import com.locapeer.map.MapGeometry
import com.locapeer.map.MapLine
import com.locapeer.map.MapMarker
import com.locapeer.map.MapPolygon
import com.locapeer.map.MarkerAnchor
import androidx.core.graphics.drawable.toBitmap

/** Tap tolerance (dp) for reusing an existing polygon vertex instead of adding a new one. */
private const val VERTEX_TOUCH_RADIUS_DP = 24

/**
 * Whether [tap] lands within [radiusPx] of an existing vertex. Uses the map projection so the
 * tolerance stays constant on screen at any zoom; without a controller nothing is close.
 */
private fun isNearExistingVertex(
    controller: LocaMapController?,
    vertices: List<Pair<Double, Double>>,
    tap: LatLng,
    radiusPx: Float
): Boolean {
    val projection = controller?.map?.projection ?: return false
    val screen = projection.toScreenLocation(tap)
    return nearestVertexIndex(controller, vertices, screen.x, screen.y, radiusPx) != null
}

/**
 * Index of the nearest vertex within [radiusPx] of a map-view point (x, y), or null when the
 * touch starts clear of every vertex. Ties go to the first match, which is what a tap on a
 * shared point should do.
 */
private fun nearestVertexIndex(
    controller: LocaMapController?,
    vertices: List<Pair<Double, Double>>,
    x: Float,
    y: Float,
    radiusPx: Float
): Int? {
    val projection = controller?.map?.projection ?: return null
    var best: Int? = null
    var bestDistance = radiusPx
    vertices.forEachIndexed { index, (lat, lng) ->
        val point = projection.toScreenLocation(LatLng(lat, lng))
        val distance = hypot((point.x - x).toDouble(), (point.y - y).toDouble()).toFloat()
        if (distance < bestDistance || (best == null && distance == bestDistance)) {
            best = index
            bestDistance = distance
        }
    }
    return best
}

/** Breathing room (px) around the geofence circle when fitting the camera on open. */
private const val MAP_FIT_PADDING_PX = 80

/**
 * A map for picking a geofence:
 * - circle mode: tap or long-press sets the centre, with the radius drawn around it,
 * - polygon mode: tap or long-press adds a vertex, and dragging an existing vertex moves it.
 * Pinch zooms the map in both modes.
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
internal fun GeofencePickerMap(
    lat: Double?,
    lng: Double?,
    radiusMetres: Int,
    polygon: List<Pair<Double, Double>>,
    polygonMode: Boolean,
    initialCamera: LatLng?,
    recenterTo: LatLng?,
    onRecentered: () -> Unit,
    onPointSelected: (Double, Double) -> Unit,
    onVertexMoved: (index: Int, lat: Double, lng: Double) -> Unit,
    onVertexDragStart: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var map by remember { mutableStateOf<LocaMapController?>(null) }
    // A tap this close (in screen pixels) to an existing vertex is treated as hitting that
    // vertex rather than adding a nearly identical point on top of it.
    val vertexTouchRadiusPx = with(LocalDensity.current) { VERTEX_TOUCH_RADIUS_DP.dp.toPx() }
    val addPointIfNew: (LatLng) -> Unit = { point ->
        if (!polygonMode || !isNearExistingVertex(map, polygon, point, vertexTouchRadiusPx)) {
            onPointSelected(point.latitude, point.longitude)
        }
    }

    // Vertex dragging is handled at the MapView touch level instead of with a Compose overlay:
    // returning false lets MapLibre handle taps, pans and pinch exactly as before, and true is
    // returned only for a gesture that began on a vertex (so that drag moves the point instead
    // of the map). The updated-state holders keep the listener - which LocaMap creates once with
    // the first composition's lambda - reading current values.
    val currentPolygon by rememberUpdatedState(polygon)
    val currentPolygonMode by rememberUpdatedState(polygonMode)
    val currentTouchRadiusPx by rememberUpdatedState(vertexTouchRadiusPx)
    val currentOnVertexMoved by rememberUpdatedState(onVertexMoved)
    val currentOnVertexDragStart by rememberUpdatedState(onVertexDragStart)
    val draggedVertex = remember { intArrayOf(-1) }
    val dragMoved = remember { booleanArrayOf(false) }

    LaunchedEffect(recenterTo, map) {
        val mv = map ?: return@LaunchedEffect
        val target = recenterTo ?: return@LaunchedEffect
        mv.animateTo(target.latitude, target.longitude, MapGeometry.fromLegacyZoom(15.0))
        onRecentered()
    }

    val strokeColor = GeofenceBoth
    val fillArgb = android.graphics.Color.argb(40,
        (strokeColor.red * 255).toInt(),
        (strokeColor.green * 255).toInt(),
        (strokeColor.blue * 255).toInt())
    val strokeArgb = android.graphics.Color.argb(220,
        (strokeColor.red * 255).toInt(),
        (strokeColor.green * 255).toInt(),
        (strokeColor.blue * 255).toInt())
    // Themed pin, tinted to match the circle outline.
    val pin = remember(strokeArgb) {
        ContextCompat.getDrawable(context, R.drawable.ic_notif_location)?.let {
            val wrapped = DrawableCompat.wrap(it).mutate()
            DrawableCompat.setTint(wrapped, strokeArgb)
            wrapped.toBitmap()
        }
    }

    val centreLat = lat
    val centreLng = lng
    // A small dot per polygon vertex, tinted like the outline. MapLibre sizes images by
    // density, and LocaMap assigns the screen density when it registers them.
    val vertexIcon = remember(strokeArgb) {
        val sizePx = 14
        createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
            val canvas = Canvas(this)
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = strokeArgb
                style = Paint.Style.FILL
            }
            canvas.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f - 3f, fill)
            val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                style = Paint.Style.STROKE
                strokeWidth = 2f
            }
            canvas.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f - 3f, outline)
        }
    }
    val showPolygon = polygonMode && polygon.size >= 3
    // Highlight the edges that make the ring invalid, so the problem is visible while
    // drawing rather than only in the error text under the form.
    val crossingEdges = remember(polygon) { GeoMath.crossingEdgeIndices(polygon) }
    val crossingLines = if (crossingEdges.isEmpty()) emptyList() else crossingEdges.map { index ->
        val a = polygon[index]
        val b = polygon[(index + 1) % polygon.size]
        MapLine(
            points = listOf(LatLng(a.first, a.second), LatLng(b.first, b.second)),
            argb = 0xFFFF3B30.toInt(),
            widthDp = 3f
        )
    }
    LocaMap(
        modifier = modifier,
        lines = crossingLines,
        circles = if (!polygonMode && centreLat != null && centreLng != null) listOf(
            MapCircle(centreLat, centreLng, radiusMetres.toDouble(), fillArgb = fillArgb, strokeArgb = strokeArgb, strokeWidthDp = 2f)
        ) else emptyList(),
        polygons = if (showPolygon) listOf(
            MapPolygon(polygon, fillArgb = fillArgb, strokeArgb = strokeArgb, strokeWidthDp = 2f)
        ) else emptyList(),
        markers = when {
            polygonMode -> polygon.mapIndexed { index, point ->
                MapMarker(
                    id = "vertex-$index",
                    lat = point.first,
                    lng = point.second,
                    icon = vertexIcon,
                    anchor = MarkerAnchor.CENTER,
                    clickable = false,
                    zIndex = 3f
                )
            }
            centreLat != null && centreLng != null && pin != null -> listOf(
                MapMarker(id = "centre", lat = centreLat, lng = centreLng, icon = pin, clickable = false)
            )
            else -> emptyList()
        },
        onMapClick = { p -> addPointIfNew(p); true },
        onMapLongClick = { p -> addPointIfNew(p); true },
        configureView = { view ->
            view.setOnTouchListener { _, event ->
                val controller = map
                if (!currentPolygonMode || controller == null) {
                    draggedVertex[0] = -1
                    return@setOnTouchListener false
                }
                val vertices = currentPolygon
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        draggedVertex[0] = nearestVertexIndex(
                            controller, vertices, event.x, event.y, currentTouchRadiusPx
                        ) ?: -1
                        dragMoved[0] = false
                        draggedVertex[0] >= 0
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val index = draggedVertex[0]
                        if (index !in vertices.indices) {
                            false
                        } else {
                            // Only now is it an edit: a tap on a vertex changes nothing to undo.
                            if (!dragMoved[0]) {
                                dragMoved[0] = true
                                currentOnVertexDragStart()
                            }
                            val point = controller.map.projection
                                .fromScreenLocation(PointF(event.x, event.y))
                            currentOnVertexMoved(index, point.latitude, point.longitude)
                            true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val wasDragging = draggedVertex[0] >= 0
                        draggedVertex[0] = -1
                        wasDragging
                    }
                    // Pointer add/remove mid-drag must not tilt the map under the finger.
                    else -> draggedVertex[0] >= 0
                }
            }
        },
        onReady = { controller ->
            map = controller
            // Frame the whole area rather than a fixed zoom, so a large radius/polygon
            // isn't cut off.
            val fitRing = when {
                polygon.isNotEmpty() -> polygon
                initialCamera != null -> MapGeometry.circle(initialCamera.latitude, initialCamera.longitude, radiusMetres.toDouble())
                else -> emptyList()
            }
            if (fitRing.isNotEmpty()) {
                controller.fit(
                    fitRing.map { (la, ln) -> LatLng(la, ln) },
                    MAP_FIT_PADDING_PX,
                    animate = false,
                    singlePointZoom = MapGeometry.fromLegacyZoom(15.0)
                )
            } else {
                controller.moveTo(0.0, 0.0, MapGeometry.fromLegacyZoom(4.0))
            }
        }
    )
}
