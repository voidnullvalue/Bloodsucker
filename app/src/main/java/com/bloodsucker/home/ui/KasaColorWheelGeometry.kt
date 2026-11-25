package com.bloodsucker.home.ui

import androidx.compose.ui.geometry.Offset
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Pure geometry, layout policy and hit testing for the Kasa hue/saturation/brightness wheel.
 *
 * The wheel keeps the 0.13 hue-ring / 0.035 inset proportions of the shipped
 * picker, but is bounded so it fits phone and compact landscape layouts. The
 * geometry is kept free of Compose runtime types so it can be unit tested on
 * the JVM.
 */
object KasaColorWheelGeometry {
    /** Hue ring stroke width, as a fraction of the wheel diameter. */
    const val RING_WIDTH_FRACTION = .13f

    /**
     * Radial clearance between the saturation/brightness square's corners and
     * the hue ring's inner edge, as a fraction of the wheel diameter.
     */
    const val FIELD_INSET_FRACTION = .035f

    /** Radius of the hue ring's centre line, as a fraction of the ring width (marker radius). */
    const val RING_MARKER_RADIUS_FRACTION = .22f

    /** Stroke width of the hue ring marker, as a fraction of the ring width. */
    const val RING_MARKER_STROKE_FRACTION = .12f

    /** Number of 2 degree arcs that make up the hue ring. */
    const val HUE_RING_STEPS = 180

    /** Sweep in degrees of each hue ring arc. */
    const val HUE_RING_STEP_DEGREES = 2.5f

    /** Largest diameter the picker may use on any screen, in dp. */
    const val MAX_DIAMETER_DP = 240f

    /** Largest share of the usable screen height the picker may occupy. */
    const val SCREEN_HEIGHT_FRACTION = .32f

    fun ringWidth(diameter: Float): Float = diameter * RING_WIDTH_FRACTION

    fun ringOuterRadius(diameter: Float): Float = diameter / 2f

    /** Inner edge of the drawn hue-ring stroke. */
    fun ringInnerRadius(diameter: Float): Float = ringOuterRadius(diameter) - ringWidth(diameter)

    /** Radius of the hue-ring stroke's centre line, where the marker is drawn. */
    fun ringCenterRadius(diameter: Float): Float =
        ringOuterRadius(diameter) - ringWidth(diameter) / 2f

    /**
     * Half the side of the saturation/brightness square nested inside the ring.
     *
     * The square is sized by its diagonal so all four corners stay clear of the
     * ring's inner edge instead of overlapping the hue band.
     */
    fun fieldHalf(diameter: Float): Float {
        val halfDiagonal = ringInnerRadius(diameter) - diameter * FIELD_INSET_FRACTION
        return (halfDiagonal / sqrt(2f)).coerceAtLeast(0f)
    }

    /** Distance from the wheel centre to a corner of the saturation/brightness square. */
    fun fieldCornerRadius(diameter: Float): Float = fieldHalf(diameter) * sqrt(2f)

    /**
     * Chooses a bounded wheel diameter in dp.
     *
     * Picks the smallest of the card's available width, its finite height (when
     * known), 32% of the usable screen height, and [MAX_DIAMETER_DP]. The screen
     * height term keeps the picker compact in landscape while the 240dp cap
     * prevents the wide Pixel 6 dp viewport from producing an oversized wheel.
     */
    fun wheelDiameterDp(
        availableWidthDp: Float,
        availableHeightDp: Float,
        screenHeightDp: Float,
    ): Float {
        if (!availableWidthDp.isFinite() || availableWidthDp <= 0f) return 0f
        if (!screenHeightDp.isFinite() || screenHeightDp <= 0f) return 0f
        val screenBound = screenHeightDp * SCREEN_HEIGHT_FRACTION
        val heightBound = if (availableHeightDp.isFinite() && availableHeightDp > 0f) {
            minOf(availableHeightDp, screenBound)
        } else {
            screenBound
        }
        return minOf(availableWidthDp, MAX_DIAMETER_DP, heightBound)
    }

    /** True when [distance] from the wheel centre lands on the hue ring itself. */
    fun isOnHueRing(distance: Float, diameter: Float): Boolean {
        val outer = ringOuterRadius(diameter)
        return distance in ringInnerRadius(diameter)..outer
    }

    /**
     * Hue for a touch at [position]: 0 at 12 o'clock, increasing clockwise to
     * 360, matching the hue ring's [hueDegrees] -> arc start angle convention.
     */
    fun hueAt(position: Offset, center: Offset): Float =
        ((atan2(position.y - center.y, position.x - center.x) * 180f / PI.toFloat()) + 90f + 360f) % 360f

    /** Arc start angle used to draw [hueDegrees] on the ring. */
    fun arcStartDegrees(hueDegrees: Float): Float = hueDegrees - 90f

    /** Angle in radians used to place the ring marker for [hueDegrees]. */
    fun markerRadians(hueDegrees: Float): Float = arcStartDegrees(hueDegrees) * PI.toFloat() / 180f

    /**
     * Resolves a touch inside the saturation (x, 0..100) / brightness (y, 100..0)
     * square, or `null` when the touch is outside the square.
     */
    fun fieldSelection(position: Offset, diameter: Float, center: Offset): Pair<Float, Float>? {
        val half = fieldHalf(diameter)
        val left = center.x - half
        val top = center.y - half
        if (position.x !in left..(left + half * 2f) || position.y !in top..(top + half * 2f)) return null
        val saturation = ((position.x - left) / (half * 2f) * 100f).coerceIn(0f, 100f)
        val brightness = (100f - (position.y - top) / (half * 2f) * 100f).coerceIn(0f, 100f)
        return saturation to brightness
    }

    /**
     * Hit test for a tap/drag at [position] inside a picker of [width] x [height].
     *
     * Returns the new `(hue, saturation, brightness)` triple, or `null` when the
     * gesture misses both the hue ring and the saturation/brightness field (or
     * the picker has no area yet). Touching the ring only replaces the hue;
     * touching the field only replaces saturation and brightness.
     */
    fun select(
        position: Offset,
        width: Int,
        height: Int,
        hue: Float,
        saturation: Float,
        brightness: Float,
    ): Triple<Float, Float, Float>? {
        val diameter = minOf(width, height).toFloat()
        if (diameter <= 0f) return null
        val center = Offset(width / 2f, height / 2f)
        if (isOnHueRing((position - center).getDistance(), diameter)) {
            return Triple(hueAt(position, center), saturation, brightness)
        }
        val field = fieldSelection(position, diameter, center) ?: return null
        return Triple(hue, field.first, field.second)
    }

    /** Saturation/brightness marker offset for the current values inside the square. */
    fun fieldMarker(hueFieldTopLeft: Offset, fieldSize: Float, saturation: Float, brightness: Float): Offset =
        Offset(
            hueFieldTopLeft.x + saturation / 100f * fieldSize,
            hueFieldTopLeft.y + (1f - brightness / 100f) * fieldSize,
        )
}
