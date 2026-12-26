package com.locapeer.map

import android.app.Application
import android.graphics.PointF
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdate
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.gestures.RotateGestureDetector
import org.maplibre.android.gestures.ShoveGestureDetector
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Projection
import org.maplibre.android.maps.UiSettings
import org.mockito.Mockito
import org.robolectric.annotation.Config
import kotlin.math.atan2

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class FaceNorthTest {
    /** Where each animation was told to end; a new one cancels the one before, as MapLibre does. */
    private val bearings = mutableListOf<Double>()
    private val tilts = mutableListOf<Double>()
    private var running: MapLibreMap.CancelableCallback? = null
    private var rotateListener: MapLibreMap.OnRotateListener? = null
    private var shoveListener: MapLibreMap.OnShoveListener? = null
    private var bearing = 40.0
    private var tilt = 0.0
    private val gestures = Mockito.mock(UiSettings::class.java)

    /** A tilted map seen in perspective: every street to the north runs to a point 800 up from the centre. */
    private val projection = Mockito.mock(Projection::class.java) { call ->
        if (call.method.name != "toScreenLocation") return@mock null
        val point = call.getArgument<LatLng>(0)
        val north = (point.latitude - 1.0) * 1e5
        val scale = 800 / (800 + north)
        PointF(((point.longitude - 2.0) * 1e5 * scale).toFloat(), (-800 * (1 - scale)).toFloat())
    }

    private val map: MapLibreMap = Mockito.mock(MapLibreMap::class.java) { call ->
        when (call.method.name) {
            // Part of the way round, however often it is asked.
            "getCameraPosition" -> CameraPosition.Builder().target(LatLng(1.0, 2.0)).zoom(12.0).bearing(bearing).tilt(tilt).build()
            "getUiSettings" -> gestures
            "getProjection" -> projection
            "animateCamera" -> {
                running?.onCancel()
                running = call.arguments.filterIsInstance<MapLibreMap.CancelableCallback>().firstOrNull()
                val end = (call.arguments[0] as CameraUpdate).getCameraPosition(call.mock as MapLibreMap)!!
                bearings += end.bearing
                tilts += end.tilt
                null
            }
            "addOnRotateListener" -> {
                rotateListener = call.getArgument(0)
                null
            }
            "addOnShoveListener" -> {
                shoveListener = call.getArgument(0)
                null
            }
            else -> null
        }
    }
    private val controller = LocaMapController(map, Mockito.mock(MapView::class.java))

    @Test
    fun `new positions during a turn to north all finish the turn`() {
        controller.faceNorth()
        controller.animateTo(1.0, 2.0)
        controller.animateTo(1.1, 2.1)
        controller.animateTo(1.2, 2.2, zoom = 15.0)
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0), bearings)
    }

    @Test
    fun `once the user turns the map, new positions leave its angle alone`() {
        controller.animateTo(1.0, 2.0)
        controller.faceNorth()
        rotateListener!!.onRotateBegin(Mockito.mock(RotateGestureDetector::class.java))
        controller.animateTo(1.1, 2.1)
        // -1 is MapLibre's "leave as it is".
        assertEquals(listOf(-1.0, 0.0, -1.0), bearings)
    }

    @Test
    fun `switching rotation off turns a turned map back to north`() {
        controller.setCanRotate(false)
        Mockito.verify(gestures).isRotateGesturesEnabled = false
        Mockito.verify(gestures).isTiltGesturesEnabled = false
        assertEquals(listOf(0.0), bearings)
    }

    @Test
    fun `the camera is left alone when the map already faces north, or may be turned`() {
        controller.setCanRotate(true)
        Mockito.verify(gestures).isRotateGesturesEnabled = true
        Mockito.verify(gestures).isTiltGesturesEnabled = true
        bearing = 0.0
        controller.setCanRotate(false)
        assertEquals(emptyList<Double>(), bearings)
    }

    @Test
    fun `switching rotation off lays a tilted map flat, even one that faces north`() {
        bearing = 0.0
        tilt = 30.0
        controller.setCanRotate(false)
        assertEquals(listOf(0.0), tilts)
    }

    @Test
    fun `the 3D view finishes tilting while positions arrive, and leaves the bearing alone`() {
        controller.setTilted(true)
        controller.animateTo(1.0, 2.0)
        assertEquals(listOf(50.0, 50.0), tilts)
        assertEquals(listOf(-1.0, -1.0), bearings)

        // Tilted by hand since: new positions leave that alone.
        shoveListener!!.onShoveBegin(Mockito.mock(ShoveGestureDetector::class.java))
        controller.animateTo(1.1, 2.1)
        assertEquals(-1.0, tilts.last(), 0.0)

        controller.setTilted(false)
        assertEquals(0.0, tilts.last(), 0.0)
    }

    @Test
    fun `facing north also lays the map flat`() {
        controller.setTilted(true)
        controller.faceNorth()
        controller.animateTo(1.0, 2.0)
        assertEquals(listOf(50.0, 0.0, 0.0), tilts)
        assertEquals(listOf(-1.0, 0.0, 0.0), bearings)
    }

    @Test
    fun `on a flat map an arrow only turns with the map`() {
        assertEquals(50.0, controller.headingOnScreen(1.0, 2.0, heading = 90.0), 1e-9)
    }

    @Test
    fun `on a tilted map an arrow follows its street towards the horizon`() {
        bearing = 0.0
        tilt = 50.0
        // North from the middle is straight up; from 200 to the right it leans in to the same point.
        assertEquals(0.0, controller.headingOnScreen(1.0, 2.0, heading = 0.0), 0.5)
        assertEquals(-Math.toDegrees(atan2(200.0, 800.0)), controller.headingOnScreen(1.0, 2.002, heading = 0.0), 0.5)
        assertEquals(180.0 - Math.toDegrees(atan2(200.0, 800.0)), controller.headingOnScreen(1.0, 2.002, heading = 180.0), 0.5)
        assertEquals(90.0, controller.headingOnScreen(1.0, 2.002, heading = 90.0), 0.5)
    }

    @Test
    fun `the remembered view is not applied over a tilt by hand or one under way`() {
        controller.matchTilted(false)
        assertEquals(emptyList<Double>(), tilts)
        controller.matchTilted(true)
        controller.matchTilted(true)
        assertEquals(listOf(50.0), tilts)

        // The user leans it less, and that is then remembered as tilted.
        shoveListener!!.onShoveBegin(Mockito.mock(ShoveGestureDetector::class.java))
        tilt = 20.0
        assertEquals(listOf(true, false), listOf(controller.takeTiltedByHand(), controller.takeTiltedByHand()))
        controller.matchTilted(true)
        assertEquals(listOf(50.0), tilts)
    }
}
