package com.locapeer.map

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdate
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.gestures.RotateGestureDetector
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.mockito.Mockito
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class FaceNorthTest {
    /** Where each animation was told to end; a new one cancels the one before, as MapLibre does. */
    private val bearings = mutableListOf<Double>()
    private var running: MapLibreMap.CancelableCallback? = null
    private var rotateListener: MapLibreMap.OnRotateListener? = null

    private val map: MapLibreMap = Mockito.mock(MapLibreMap::class.java) { call ->
        when (call.method.name) {
            // Part of the way round, however often it is asked.
            "getCameraPosition" -> CameraPosition.Builder().target(LatLng(1.0, 2.0)).zoom(12.0).bearing(40.0).build()
            "animateCamera" -> {
                running?.onCancel()
                running = call.arguments.filterIsInstance<MapLibreMap.CancelableCallback>().firstOrNull()
                bearings += (call.arguments[0] as CameraUpdate).getCameraPosition(call.mock as MapLibreMap)!!.bearing
                null
            }
            "addOnRotateListener" -> {
                rotateListener = call.getArgument(0)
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
}
