package com.locapeer.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowColumn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.locapeer.R
import com.locapeer.util.DisplayFormat

/** Longest the scale bar may grow, in dp. */
private const val SCALE_BAR_MAX_DP = 100.0

/**
 * Distance scale in the top-right corner, under the compass, sized for the current zoom at the map's
 * centre latitude, in the user's distance unit. [camera] gives that latitude and zoom, or null
 * before the map is ready.
 */
@Composable
internal fun BoxScope.MapScaleBar(camera: () -> Pair<Double, Double>?, isDark: Boolean, below: Dp = 0.dp) {
    val (lat, zoom) = camera() ?: return
    val metresPerDp = MapGeometry.metresPerDp(lat, zoom)
    if (!metresPerDp.isFinite() || metresPerDp <= 0.0) return
    val (metres, label) = MapGeometry.scaleBar(SCALE_BAR_MAX_DP * metresPerDp, DisplayFormat.useImperialDistance)
    val widthDp = (metres / metresPerDp).toFloat()
    if (widthDp <= 0f) return
    val ink = if (isDark) Color.White else Color.Black
    Column(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .belowWarning(below)
            .padding(top = 72.dp, end = 20.dp),
        horizontalAlignment = Alignment.End
    ) {
        Text(label, color = ink, fontSize = 11.sp)
        Canvas(modifier = Modifier.width(widthDp.dp).height(6.dp)) {
            val stroke = 2.dp.toPx()
            drawLine(ink, Offset(0f, size.height), Offset(size.width, size.height), stroke)
            drawLine(ink, Offset(0f, 0f), Offset(0f, size.height), stroke)
            drawLine(ink, Offset(size.width, 0f), Offset(size.width, size.height), stroke)
        }
    }
}

private val ATTRIBUTION_BOTTOM = 2.dp
private val ATTRIBUTION_LINE_HEIGHT = 12.sp

/**
 * How far above the bottom of the map (inside the navigation bar) a bottom-left control must sit to
 * leave [MapAttribution] uncovered. It grows with the phone's text size, as the credit does.
 */
@Composable
internal fun mapAttributionClearance(): Dp =
    ATTRIBUTION_BOTTOM + with(LocalDensity.current) { ATTRIBUTION_LINE_HEIGHT.toDp() } + 6.dp

/**
 * The OpenStreetMap credit the tile licence requires, small in the bottom-left corner. Screens put
 * their own bottom-left controls above it, see [mapAttributionClearance]. Tapping it opens the
 * copyright page.
 */
@Composable
internal fun BoxScope.MapAttribution(isDark: Boolean) {
    val uriHandler = LocalUriHandler.current
    Text(
        stringResource(R.string.map_osm_attribution),
        color = if (isDark) Color.White else Color.Black,
        fontSize = 9.sp,
        // Without this the line is as tall as body text, and the credit reaches up under controls.
        lineHeight = ATTRIBUTION_LINE_HEIGHT,
        maxLines = 1,
        modifier = Modifier
            .align(Alignment.BottomStart)
            .navigationBarsPadding()
            .padding(start = 4.dp, bottom = ATTRIBUTION_BOTTOM)
            .background(
                (if (isDark) Color.Black else Color.White).copy(alpha = 0.6f),
                RoundedCornerShape(3.dp)
            )
            .clickable {
                // No browser installed: the credit is still shown, there is just nowhere to go.
                try { uriHandler.openUri(OSM_COPYRIGHT_URL) } catch (_: Exception) {}
            }
            .padding(horizontal = 3.dp)
    )
}

private const val OSM_COPYRIGHT_URL = "https://www.openstreetmap.org/copyright"

/**
 * Compass in the top-right corner: the red needle points to north on the map as the user turns it,
 * and pressing it turns the map back so north is at the top and lays it flat. The needle leans back
 * with a tilted map.
 */
@Composable
internal fun BoxScope.MapCompass(bearing: () -> Double, tilt: () -> Double, below: Dp = 0.dp, onClick: () -> Unit) {
    MapCornerButton(stringResource(R.string.map_cd_face_north), endPadding = COMPASS_END, below = below, onClick = onClick) {
        // Read while drawing, so a turning map redraws the needle and nothing else. Two layers: the
        // needle turns on the ground, and the ground leans back.
        Canvas(
            modifier = Modifier
                .size(36.dp)
                .graphicsLayer { rotationX = tilt().toFloat() }
                .graphicsLayer { rotationZ = -bearing().toFloat() }
        ) {
            val cx = size.width / 2
            val cy = size.height / 2
            val half = size.width * 0.12f
            val north = Path().apply {
                moveTo(cx, 0f); lineTo(cx - half, cy); lineTo(cx + half, cy); close()
            }
            val south = Path().apply {
                moveTo(cx, size.height); lineTo(cx - half, cy); lineTo(cx + half, cy); close()
            }
            drawPath(north, Color(0xFFD32F2F))
            drawPath(south, Color(0xFF616161))
        }
    }
}

/** Beside the compass: leans the map back for a 3D view, and lays it flat again. Shows what a press gives. */
@Composable
internal fun BoxScope.MapTiltButton(tilted: Boolean, below: Dp = 0.dp, onClick: () -> Unit) {
    MapCornerButton(
        stringResource(if (tilted) R.string.map_cd_view_2d else R.string.map_cd_view_3d),
        endPadding = COMPASS_END + CORNER_BUTTON_SIZE + 8.dp,
        below = below,
        onClick = onClick
    ) {
        Text(
            if (tilted) "2D" else "3D",
            color = Color.Black,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            // The button's own description says it in full.
            modifier = Modifier.clearAndSetSemantics {}
        )
    }
}

private val COMPASS_END = 21.dp
private val CORNER_BUTTON_SIZE = 48.dp

/** A round white button at the top right of the map, as light on a dark map as the compass needs. */
@Composable
private fun BoxScope.MapCornerButton(
    label: String,
    endPadding: Dp,
    below: Dp,
    onClick: () -> Unit,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .belowWarning(below)
            .padding(top = 16.dp, end = endPadding)
            .size(CORNER_BUTTON_SIZE)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.85f))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
        content = content
    )
}

/** Clear of the status bar, or of a warning that reaches down to [bottom], which covers that bar too. */
private fun Modifier.belowWarning(bottom: Dp): Modifier =
    if (bottom > 0.dp) padding(top = bottom) else statusBarsPadding()

private val MAP_BUTTON_SIZE = 56.dp
private val MAP_BUTTON_SPACING = 16.dp
private val MAP_BUTTONS_BOTTOM = 32.dp
private const val MAP_BUTTON_COUNT = 4

/** Room the compass and the scale bar under it take at the top right, with a gap. */
private val CORNER_CONTROLS_HEIGHT = 112.dp

/** How far those reach in from the right, the 2D/3D button furthest, with a gap. */
private val CORNER_CONTROLS_WIDTH = COMPASS_END + CORNER_BUTTON_SIZE * 2 + 8.dp + 16.dp

/**
 * The map's four round buttons at the bottom right: one column, or on a map too low for that under
 * the compass (a phone on its side, split screen) one row, or two by two where a row is too wide.
 * Where a warning leaves too little height even for the row, it goes beside the compass.
 */
@Composable
internal fun MapButtons(controlsBelow: Dp, buttons: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().navigationBarsPadding(), contentAlignment = Alignment.BottomEnd) {
        val top = maxOf(controlsBelow, WindowInsets.statusBars.asPaddingValues().calculateTopPadding())
        val column = (MAP_BUTTON_SIZE + MAP_BUTTON_SPACING) * MAP_BUTTON_COUNT + MAP_BUTTONS_BOTTOM
        val rows = when {
            maxHeight >= top + CORNER_CONTROLS_HEIGHT + column -> MAP_BUTTON_COUNT
            // Leaves half of the width for the connection status at the other side.
            maxWidth >= column * 2 -> 1
            else -> 2
        }
        val beside = rows == 1 && maxHeight < top + CORNER_CONTROLS_HEIGHT + MAP_BUTTON_SIZE + MAP_BUTTONS_BOTTOM
        FlowColumn(
            modifier = Modifier.padding(end = if (beside) CORNER_CONTROLS_WIDTH else 24.dp, bottom = MAP_BUTTONS_BOTTOM),
            verticalArrangement = Arrangement.spacedBy(MAP_BUTTON_SPACING),
            horizontalArrangement = Arrangement.spacedBy(MAP_BUTTON_SPACING),
            maxItemsInEachColumn = rows
        ) { buttons() }
    }
}
