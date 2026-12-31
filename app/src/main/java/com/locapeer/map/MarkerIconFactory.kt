package com.locapeer.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.util.LruCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.applyCanvas
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.toColorInt
import com.locapeer.ui.components.readableOn
import com.locapeer.util.nameInitial
import com.locapeer.util.normalizeHexColor
import kotlin.math.asin

private val PIN_COLORS = listOf(
    "#E53935", "#F57C00", "#F9A825", "#388E3C",
    "#00897B", "#0097A7", "#1976D2", "#303F9F",
    "#7B1FA2", "#C2185B", "#5D4037", "#455A64"
)

// abs of the remainder (not floorMod) keeps every contact's existing default colour; taking the
// remainder first also avoids abs(Int.MIN_VALUE) staying negative.
internal fun pinColorIndex(hashCode: Int): Int = Math.abs(hashCode % PIN_COLORS.size)

/**
 * The contact's own colour: [pinColor] as they chose it, or one picked from their name. The map
 * greys a pin out or turns it red on top of this.
 */
internal fun contactColor(displayName: String, pinColor: String): Int =
    normalizeHexColor(pinColor).ifEmpty { PIN_COLORS[pinColorIndex(displayName.hashCode())] }.toColorInt()

/** Pin geometry, in dp. The arrow layer's offset is derived from the same numbers. */
private const val PIN_SIZE_DP = 48f
private const val SELECTED_PIN_SIZE_DP = 60f
private const val TAIL_DROP_DP = 9f
private const val ARROW_REACH_DP = 18f
private const val ARROW_HALF_WIDTH_DP = 11f

/** The pin of a contact with an active SOS, whatever their own colour is. */
internal const val SOS_PIN_COLOR = "#D32F2F"

object MarkerIconFactory {

    /**
     * Byte-bounded, not entry-bounded: a pin bitmap is ~180 KB at 3x density, so a fixed entry
     * count would let the cache grow with screen density. 12 MB holds the pins of a whole map
     * screen plus one arrow per contact colour.
     */
    private const val CACHE_BYTES = 12 * 1024 * 1024
    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount + key.length * 2
    }

    /**
     * Creates a colored circle with the contact's emoji or initial as a marker icon.
     *
     * The heading arrow is deliberately not part of this bitmap: it is drawn by
     * [directionArrow] as its own rotated symbol, so a moving contact keeps the same pin bitmap
     * (and the map keeps the same texture) as its bearing changes.
     */
    fun create(
        context: Context,
        displayName: String,
        isOverdue: Boolean,
        isSos: Boolean,
        pin: PinStyle = PinStyle(),
        isSelected: Boolean = false,
        isLive: Boolean = false,
        isWatchingMe: Boolean = false
    ): BitmapDrawable {
        val density = context.resources.displayMetrics.density
        val safePinColor = normalizeHexColor(pin.color)
        // An SOS is no time for a joke: only the red and who it is.
        val symbol = if (isSos) nameInitial(displayName) else pinSymbol(displayName, pin.emoji)
        val showLive = isLive && !isSos && !isOverdue
        val key = "pin-$density-$symbol-$displayName-$isOverdue-$isSos-$safePinColor-$isSelected-$showLive-$isWatchingMe"
        cache.get(key)?.let { return it.toDrawable(context.resources) }

        val sizePx = (density * if (isSelected) SELECTED_PIN_SIZE_DP else PIN_SIZE_DP).toInt()
        val radius = sizePx / 2f - 2f
        val liveReach = if (showLive) density * 4f else 0f
        // The eye badge sits on the ring's upper-right and pokes slightly past it.
        val eyeReach = if (isWatchingMe) density * 3f else 0f
        val sideTopPad = density * 4f + maxOf(liveReach, eyeReach)
        val tailDrop = density * TAIL_DROP_DP
        val width = (sizePx + sideTopPad * 2f).toInt().coerceAtLeast(1)
        val height = (sideTopPad + radius * 2f + tailDrop + density * 2f).toInt().coerceAtLeast(1)
        val bitmap = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.applyCanvas {
            val cx = width / 2f
            val cy = sideTopPad + radius

            val fillColor = pinFillColor(displayName, isSos, isOverdue, safePinColor)

            // Shadow
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x33000000
                this.setShadowLayer(6f, 0f, 3f, 0x55000000)
            }
            drawCircle(cx, cy + 2, radius, shadowPaint)

            // Circle fill
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }
            drawCircle(cx, cy, radius, fillPaint)

            // White border
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                style = Paint.Style.STROKE
                strokeWidth = density * 2.5f
            }
            drawCircle(cx, cy, radius - 1, borderPaint)

            if (showLive) {
                drawCircle(cx, cy, radius + density * 2.5f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = "#00C853".toColorInt()
                    style = Paint.Style.STROKE
                    strokeWidth = density * 2.5f
                })
            }

            // Emoji or initial
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = readableOn(Color(fillColor)).toArgb()
                textSize = sizePx * 0.42f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val bounds = Rect()
            textPaint.getTextBounds(symbol, 0, symbol.length, bounds)
            drawText(symbol, cx, cy - bounds.exactCenterY(), textPaint)

            // Tail (downward triangle to anchor the pin)
            val tailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }
            val halfBase = density * 4.5f
            val path = android.graphics.Path().apply {
                moveTo(cx - halfBase, cy + radius - 2)
                lineTo(cx + halfBase, cy + radius - 2)
                lineTo(cx, cy + radius + tailDrop)
                close()
            }
            drawPath(path, tailPaint)

            if (isWatchingMe) drawEyeBadge(cx, cy, radius, density)
        }

        cache.put(key, bitmap)
        return bitmap.toDrawable(context.resources)
    }

    /** The pin's fill colour, shared by the pin and its arrow so the two always match. */
    private fun pinFillColor(displayName: String, isSos: Boolean, isOverdue: Boolean, safePinColor: String): Int =
        when {
            isSos -> SOS_PIN_COLOR.toColorInt()
            isOverdue -> "#9E9E9E".toColorInt()
            else -> contactColor(displayName, safePinColor)
        }

    // MapLibre style pixels are density-independent. Negative Y moves the
    // symbol up from the bottom anchor to the centre of the pin's ring.
    internal data class ArrowGeometry(val canvasPx: Int, val offsetY: Float)

    internal fun arrowGeometry(density: Float): ArrowGeometry {
        val radius = (density * PIN_SIZE_DP).toInt() / 2f - 2f
        val canvas = (2f * (radius + density * ARROW_REACH_DP + density * 2f)).toInt().coerceAtLeast(1)
        return ArrowGeometry(
            canvasPx = canvas,
            offsetY = -(radius / density + TAIL_DROP_DP + 2f)
        )
    }

    /**
     * The heading arrow for a moving contact, drawn pointing north so the map can rotate it by
     * the bearing. It is a separate symbol from the pin: the pin bitmap never changes as the
     * contact turns, so neither it nor its texture is rebuilt.
     *
     * The square canvas is centred on the ring's centre, so rotating about the icon's anchor
     * (its centre) swings the arrow around the ring instead of around the pin's tail.
     */
    fun directionArrow(
        context: Context,
        displayName: String,
        pinColor: String,
        isSos: Boolean,
        isOverdue: Boolean
    ): Bitmap {
        val density = context.resources.displayMetrics.density
        val safePinColor = normalizeHexColor(pinColor)
        val geometry = arrowGeometry(density)
        val fillColor = pinFillColor(displayName, isSos, isOverdue, safePinColor)
        val key = "arrow-$density-$fillColor"
        cache.get(key)?.let { return it }
        val radius = (density * PIN_SIZE_DP).toInt() / 2f - 2f
        val bitmap = createBitmap(geometry.canvasPx, geometry.canvasPx, Bitmap.Config.ARGB_8888)
        bitmap.applyCanvas {
            val c = geometry.canvasPx / 2f
            val baseR = radius + density * 1f
            val tipR = radius + density * ARROW_REACH_DP
            // The base follows the ring, so a wide arrow leaves no gap at its corners.
            val halfAngle = Math.toDegrees(asin(density * ARROW_HALF_WIDTH_DP / baseR).toDouble()).toFloat()
            val path = android.graphics.Path().apply {
                moveTo(c, c - tipR)
                arcTo(c - baseR, c - baseR, c + baseR, c + baseR, -90f + halfAngle, -2f * halfAngle, false)
                close()
            }
            drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor })
            drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                style = Paint.Style.STROKE
                strokeWidth = density * 2f
                strokeJoin = Paint.Join.ROUND
            })
        }

        cache.put(key, bitmap)
        return bitmap
    }

    /**
     * Small white disc with a dark eye at the pin's upper-right, marking a contact who is
     * watching us live right now (their open map is what speeds up our broadcasts).
     */
    private fun android.graphics.Canvas.drawEyeBadge(cx: Float, cy: Float, radius: Float, density: Float) {
        val diag = (radius * 0.72f)
        val bx = cx + diag
        val by = cy - diag
        val br = density * 8f
        drawCircle(bx, by + density * 0.5f, br, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x33000000
            setShadowLayer(3f, 0f, 1f, 0x55000000)
        })
        drawCircle(bx, by, br, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() })
        val ink = 0xFF263238.toInt()
        // Almond outline of the eye: two arcs meeting at the corners.
        val halfW = br * 0.72f
        val halfH = br * 0.62f
        val almond = android.graphics.Path().apply {
            moveTo(bx - halfW, by)
            quadTo(bx, by - halfH * 1.4f, bx + halfW, by)
            quadTo(bx, by + halfH * 1.4f, bx - halfW, by)
            close()
        }
        drawPath(almond, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            style = Paint.Style.STROKE
            strokeWidth = density * 1.4f
            strokeJoin = Paint.Join.ROUND
        })
        drawCircle(bx, by, br * 0.26f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink })
    }

    /**
     * Small filled circle for intermediate waypoint markers on the history map. [alpha] below
     * 1 dims the dot (and its border); the history view uses that for rejected readings so
     * they stay visible without reading as part of the trusted trail.
     */
    fun createDotIcon(
        context: Context,
        pinColor: String,
        isSos: Boolean = false,
        isSelected: Boolean = false,
        alpha: Float = 1f,
    ): BitmapDrawable {
        val safePinColor = normalizeHexColor(pinColor)
        val alphaByte = (alpha.coerceIn(0f, 1f) * 255f).toInt()
        val dp = context.resources.displayMetrics.density
        val key = "dot-$dp-$safePinColor-$isSos-$isSelected-$alphaByte"
        cache.get(key)?.let { return it.toDrawable(context.resources) }

        val dotPx = (dp * if (isSelected) 20 else 14).toInt()
        val haloPx = if (isSelected) (dp * 7).toInt() else 0
        val sizePx = dotPx + haloPx * 2
        val bitmap = createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        bitmap.applyCanvas {
            val cx = sizePx / 2f
            val radius = dotPx / 2f - dp

            val fillColor = when {
                isSos -> SOS_PIN_COLOR.toColorInt()
                safePinColor.isNotEmpty() -> safePinColor.toColorInt()
                else -> "#1976D2".toColorInt()
            }

            if (isSelected) {
                drawCircle(cx, cx, cx, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = (fillColor and 0x00FFFFFF) or 0x55000000
                })
            }

            val dimmedFill = (fillColor and 0x00FFFFFF) or (alphaByte shl 24)
            val dimmedBorder = (0xFFFFFF or (alphaByte shl 24))
            drawCircle(cx, cx, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dimmedFill })
            drawCircle(cx, cx, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = dimmedBorder
                style = Paint.Style.STROKE
                strokeWidth = dp * if (isSelected) 2f else 1.5f
            })
        }

        cache.put(key, bitmap)
        return bitmap.toDrawable(context.resources)
    }

    /**
     * A small rounded label drawn at a geofence centre showing its name and the contact it
     * tracks, so it's clear on the map which user each geofence relates to.
     */
    fun createGeofenceLabel(context: Context, rawTitle: String, subtitle: String, color: Int): BitmapDrawable {
        // The bitmap is as wide as the text, so a long name (an older row, or one from another
        // device) could exceed the maximum bitmap size; a map label only needs the start.
        val title = if (rawTitle.length > MAX_LABEL_CHARS) rawTitle.take(MAX_LABEL_CHARS - 1) + "…" else rawTitle
        val dp = context.resources.displayMetrics.density
        // The length keeps "A-B" with "C" apart from "A" with "B-C".
        val key = "gflabel-$dp-${title.length}-$title-$subtitle-$color"
        cache.get(key)?.let { return it.toDrawable(context.resources) }

        val padH = dp * 8
        val padV = dp * 5
        val gap = dp * 2

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = 0xFF1A1C1E.toInt()
            textSize = dp * 12
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val shortSubtitle = if (subtitle.length > MAX_LABEL_CHARS) subtitle.take(MAX_LABEL_CHARS - 1) + "…" else subtitle
        val subtitleText = "👤 $shortSubtitle"
        val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = 0xFF43474E.toInt()
            textSize = dp * 10
        }

        val titleBounds = Rect().also { titlePaint.getTextBounds(title, 0, title.length, it) }
        val subBounds = Rect().also { subtitlePaint.getTextBounds(subtitleText, 0, subtitleText.length, it) }

        val contentW = maxOf(titlePaint.measureText(title), subtitlePaint.measureText(subtitleText))
        val titleH = titleBounds.height().toFloat()
        val subH = subBounds.height().toFloat()

        val width = (contentW + padH * 2).toInt().coerceAtLeast(1)
        val height = (titleH + subH + gap + padV * 2).toInt().coerceAtLeast(1)
        val bitmap = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.applyCanvas {
            val rect = android.graphics.RectF(dp, dp, width - dp, height - dp)
            drawRoundRect(rect, dp * 6, dp * 6, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = 0xF2FFFFFF.toInt()
            })
            drawRoundRect(rect, dp * 6, dp * 6, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                style = Paint.Style.STROKE
                strokeWidth = dp * 1.5f
            })

            val textX = padH
            val titleBaseline = padV - titleBounds.top
            drawText(title, textX, titleBaseline, titlePaint)
            val subBaseline = titleBaseline + titleBounds.bottom + gap - subBounds.top
            drawText(subtitleText, textX, subBaseline, subtitlePaint)
        }

        cache.put(key, bitmap)
        return bitmap.toDrawable(context.resources)
    }

    private var myLocationCache: Pair<String, Bitmap>? = null

    /**
     * Creates the dot with a soft halo for the user's own location, using their chosen pin colour.
     * [isWatched] adds the same eye badge a watcher's pin gets, so the user can tell they
     * are being watched live even by a contact who has no pin on their map.
     */
    fun createMyLocationIcon(context: Context, pinColor: String = "", isSos: Boolean = false, isWatched: Boolean = false): BitmapDrawable {
        val dp = context.resources.displayMetrics.density
        val cacheKey = "$dp-$pinColor-$isSos-$isWatched"
        myLocationCache?.takeIf { it.first == cacheKey }?.let { return it.second.toDrawable(context.resources) }
        val sizePx = (dp * 48).toInt()
        val bitmap = createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        bitmap.applyCanvas {
            val cx = sizePx / 2f

            val baseColor = if (isSos) SOS_PIN_COLOR.toColorInt()
                else normalizeHexColor(pinColor).takeIf { it.isNotEmpty() }?.toColorInt()
                    ?: 0xFF4285F4.toInt()
            val haloArgb = (baseColor and 0x00FFFFFF) or 0x33000000

            // Halo
            drawCircle(cx, cx, cx - 2, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = haloArgb })

            // Inner dot
            drawCircle(cx, cx, dp * 8, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = baseColor })

            // White border
            drawCircle(cx, cx, dp * 8, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                style = Paint.Style.STROKE
                strokeWidth = dp * 2f
            })

            // Same badge as a watcher's pin, on the ring's upper-right; the radius is chosen
            // so the badge (8dp radius plus shadow) stays inside the 48dp bitmap.
            if (isWatched) drawEyeBadge(cx, cx, (cx - dp * 9f) / 0.72f, dp)
        }

        myLocationCache = cacheKey to bitmap
        return bitmap.toDrawable(context.resources)
    }
}

private const val MAX_LABEL_CHARS = 40
