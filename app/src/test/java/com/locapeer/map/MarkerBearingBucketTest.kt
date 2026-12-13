package com.locapeer.map

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The pin's direction arrow is baked into its bitmap, so the cache key carries the bearing. The
 * key used to quantise to 15-degree steps (24 bitmaps per moving contact), which overflowed the
 * icon cache and made every bearing tick re-rasterise the pin and re-upload its texture. It now
 * snaps to 45-degree steps: eight bitmaps per contact, which the byte-bounded cache holds.
 */
class MarkerBearingBucketTest {

    @Test
    fun `bearings snap to the nearest 45 degree step`() {
        assertEquals(0, MarkerIconFactory.bearingBucket(0f))
        assertEquals(0, MarkerIconFactory.bearingBucket(22f))
        assertEquals(45, MarkerIconFactory.bearingBucket(23f))
        assertEquals(90, MarkerIconFactory.bearingBucket(90f))
        assertEquals(180, MarkerIconFactory.bearingBucket(179f))
        assertEquals(270, MarkerIconFactory.bearingBucket(269f))
        assertEquals(315, MarkerIconFactory.bearingBucket(330f))
        // 350 is nearer to 360 than to 315, and 360 wraps to north.
        assertEquals(0, MarkerIconFactory.bearingBucket(350f))
    }

    @Test
    fun `out of range bearings wrap instead of going negative`() {
        assertEquals(0, MarkerIconFactory.bearingBucket(360f))
        assertEquals(0, MarkerIconFactory.bearingBucket(-1f))
        assertEquals(0, MarkerIconFactory.bearingBucket(-10f))
        assertEquals(45, MarkerIconFactory.bearingBucket(405f))
        assertEquals(315, MarkerIconFactory.bearingBucket(-45f))
    }

    @Test
    fun `a full turn produces only eight distinct buckets`() {
        val buckets = (0 until 360).map { MarkerIconFactory.bearingBucket(it.toFloat()) }.toSet()
        assertEquals(setOf(0, 45, 90, 135, 180, 225, 270, 315), buckets)
    }
}
