package com.locapeer.beacon

import android.app.Application
import android.content.Intent
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ActivityRecognitionFeedTest {
    private val feed = ActivityRecognitionFeed(RuntimeEnvironment.getApplication())

    private fun entered(vararg activities: Int): Intent {
        val events = activities.mapIndexed { i, type ->
            ActivityTransitionEvent(type, ActivityTransition.ACTIVITY_TRANSITION_ENTER, i.toLong())
        }
        return Intent().also {
            SafeParcelableSerializer.serializeToIntentExtra(
                ActivityTransitionResult(events), it, "com.google.android.location.internal.EXTRA_ACTIVITY_TRANSITION_RESULT",
            )
        }
    }

    @Test fun `the newest activity is taken over, with the one before it`() {
        assertEquals(
            ActivityRecognitionFeed.Reading(null, MotionState.DRIVING),
            feed.read(entered(DetectedActivity.WALKING, DetectedActivity.IN_VEHICLE)),
        )
        assertEquals(
            ActivityRecognitionFeed.Reading(MotionState.DRIVING, MotionState.STATIONARY),
            feed.read(entered(DetectedActivity.STILL)),
        )
        assertTrue(feed.confirmsStill())
    }

    @Test fun `an intent without a usable activity keeps the reading`() {
        feed.read(entered(DetectedActivity.WALKING))
        assertNull(feed.read(null))
        assertNull(feed.read(Intent()))
        assertNull(feed.read(entered(DetectedActivity.TILTING)))
        assertEquals(MotionState.WALKING, feed.state)
    }

    @Test fun `a reading goes stale until it is repeated`() {
        feed.read(entered(DetectedActivity.IN_VEHICLE))
        ShadowSystemClock.advanceBy(Duration.ofMillis(MotionFusion.AR_STALE_MS + 1))
        assertTrue(feed.isStale())
        feed.read(entered(DetectedActivity.IN_VEHICLE))
        assertFalse(feed.isStale())
    }

    @Test fun `leaving a place drops only a still reading`() {
        feed.read(entered(DetectedActivity.WALKING))
        feed.dropStill()
        assertEquals(MotionState.WALKING, feed.state)
        feed.read(entered(DetectedActivity.STILL))
        feed.dropStill()
        assertNull(feed.state)
    }
}
