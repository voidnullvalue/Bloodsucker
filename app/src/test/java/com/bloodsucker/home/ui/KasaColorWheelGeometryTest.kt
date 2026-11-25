package com.bloodsucker.home.ui

import androidx.compose.ui.geometry.Offset
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KasaColorWheelGeometryTest {
    private val diameter = 300f
    private val center = Offset(150f, 150f)
    private val fieldHalf = KasaColorWheelGeometry.fieldHalf(diameter)
    private val fieldTopLeft = Offset(center.x - fieldHalf, center.y - fieldHalf)

    @Test fun dimensionsKeepShippedRingProportions() {
        // 0.13 ring width and 180 x 2.5 degree arcs, as shipped.
        assertEquals(39f, KasaColorWheelGeometry.ringWidth(diameter), 0.001f)
        assertEquals(150f, KasaColorWheelGeometry.ringOuterRadius(diameter), 0.001f)
        assertEquals(111f, KasaColorWheelGeometry.ringInnerRadius(diameter), 0.001f)
        assertEquals(130.5f, KasaColorWheelGeometry.ringCenterRadius(diameter), 0.001f)
        assertEquals(180, KasaColorWheelGeometry.HUE_RING_STEPS)
        assertEquals(2.5f, KasaColorWheelGeometry.HUE_RING_STEP_DEGREES, 0f)
    }

    @Test fun ringStrokeStaysInsideCanvasAndHitBand() {
        for (d in listOf(120f, 180f, 240f, 300f)) {
            val outer = KasaColorWheelGeometry.ringOuterRadius(d)
            val inner = KasaColorWheelGeometry.ringInnerRadius(d)
            val centerLine = KasaColorWheelGeometry.ringCenterRadius(d)
            val halfStroke = KasaColorWheelGeometry.ringWidth(d) / 2f
            assertEquals(d / 2f, outer, 0.001f)
            assertEquals(outer, centerLine + halfStroke, 0.001f)
            assertEquals(inner, centerLine - halfStroke, 0.001f)
            assertTrue("inner edge must stay inside the canvas", inner >= 0f)
        }
    }

    @Test fun ringHitTestCoversOnlyTheRingBand() {
        assertTrue(KasaColorWheelGeometry.isOnHueRing(150f, diameter))
        assertTrue(KasaColorWheelGeometry.isOnHueRing(111f, diameter))
        assertFalse(KasaColorWheelGeometry.isOnHueRing(110.999f, diameter))
        assertFalse(KasaColorWheelGeometry.isOnHueRing(0f, diameter))
        assertFalse(KasaColorWheelGeometry.isOnHueRing(150.001f, diameter))
    }

    @Test fun hueIsZeroAtTwelveOClockAndGrowsClockwise() {
        assertEquals(0f, KasaColorWheelGeometry.hueAt(Offset(150f, 50f), center), 0.001f)
        assertEquals(90f, KasaColorWheelGeometry.hueAt(Offset(250f, 150f), center), 0.001f)
        assertEquals(180f, KasaColorWheelGeometry.hueAt(Offset(150f, 250f), center), 0.001f)
        assertEquals(270f, KasaColorWheelGeometry.hueAt(Offset(50f, 150f), center), 0.001f)
    }

    @Test fun hueAndArcStartStayInSync() {
        // Each hue is drawn starting at hue - 90 degrees, so a touch on the ring
        // at that screen angle must read the same hue back.
        val radius = KasaColorWheelGeometry.ringCenterRadius(diameter)
        for (hue in listOf(0f, 45f, 90f, 180f, 270f, 359f)) {
            val radians = KasaColorWheelGeometry.markerRadians(hue)
            val touch = Offset(center.x + cos(radians) * radius, center.y + sin(radians) * radius)
            assertEquals(hue, KasaColorWheelGeometry.hueAt(touch, center), 0.01f)
        }
    }

    @Test fun squareCornersClearTheHueRing() {
        for (d in listOf(120f, 180f, 240f, 300f)) {
            val cornerRadius = KasaColorWheelGeometry.fieldCornerRadius(d)
            assertTrue("square corner must stay inside the ring", cornerRadius <= KasaColorWheelGeometry.ringInnerRadius(d))
            assertEquals(
                KasaColorWheelGeometry.ringInnerRadius(d) - d * KasaColorWheelGeometry.FIELD_INSET_FRACTION,
                cornerRadius,
                0.001f,
            )
            assertTrue("square must keep a usable area", KasaColorWheelGeometry.fieldHalf(d) > 0f)
        }
    }

    @Test fun fieldMapsSaturationRightAndBrightnessUp() {
        val topLeft = KasaColorWheelGeometry.fieldSelection(fieldTopLeft, diameter, center)!!
        assertEquals(0f, topLeft.first, 0.001f)
        assertEquals(100f, topLeft.second, 0.001f)
        val bottomRightPoint = Offset(center.x + fieldHalf, center.y + fieldHalf)
        val bottomRight = KasaColorWheelGeometry.fieldSelection(bottomRightPoint, diameter, center)!!
        assertEquals(100f, bottomRight.first, 0.001f)
        assertEquals(0f, bottomRight.second, 0.001f)
        val middle = KasaColorWheelGeometry.fieldSelection(center, diameter, center)!!
        assertEquals(50f, middle.first, 0.001f)
        assertEquals(50f, middle.second, 0.001f)
        assertNull(KasaColorWheelGeometry.fieldSelection(Offset(150f, 30f), diameter, center))
    }

    @Test fun selectingRingOnlyChangesHue() {
        val radius = KasaColorWheelGeometry.ringCenterRadius(diameter)
        val touch = Offset(center.x + radius, center.y)
        val result = KasaColorWheelGeometry.select(touch, 300, 300, hue = 12f, saturation = 40f, brightness = 60f)!!
        assertEquals(90f, result.first, 0.001f)
        assertEquals(40f, result.second, 0f)
        assertEquals(60f, result.third, 0f)
    }

    @Test fun ringMarkerAndHitTestUseTheSameCentreLine() {
        val radius = KasaColorWheelGeometry.ringCenterRadius(diameter)
        for (hue in listOf(0f, 90f, 180f, 270f)) {
            val radians = KasaColorWheelGeometry.markerRadians(hue)
            val marker = Offset(center.x + cos(radians) * radius, center.y + sin(radians) * radius)
            assertTrue(KasaColorWheelGeometry.isOnHueRing((marker - center).getDistance(), diameter))
            val selected = KasaColorWheelGeometry.select(marker, 300, 300, 10f, 20f, 30f)!!
            assertEquals(hue, selected.first, 0.01f)
        }
    }

    @Test fun selectingFieldOnlyChangesSaturationAndBrightness() {
        val result = KasaColorWheelGeometry.select(center, 300, 300, hue = 12f, saturation = 40f, brightness = 60f)!!
        assertEquals(12f, result.first, 0f)
        assertEquals(50f, result.second, 0.001f)
        assertEquals(50f, result.third, 0.001f)
    }

    @Test fun selectingSquareEdgesPreservesFullSvRange() {
        val topLeft = KasaColorWheelGeometry.select(fieldTopLeft, 300, 300, 12f, 40f, 60f)!!
        assertEquals(0f, topLeft.second, 0.001f)
        assertEquals(100f, topLeft.third, 0.001f)
        val bottomRight = KasaColorWheelGeometry.select(
            Offset(center.x + fieldHalf, center.y + fieldHalf), 300, 300, 12f, 40f, 60f,
        )!!
        assertEquals(100f, bottomRight.second, 0.001f)
        assertEquals(0f, bottomRight.third, 0.001f)
    }

    @Test fun tapsOutsideRingAndFieldAreIgnored() {
        // A square corner stays outside the ring band and outside the field.
        assertNull(KasaColorWheelGeometry.select(Offset(40f, 40f), 300, 300, 0f, 0f, 100f))
        // A picker that has not been measured yet yields no selection.
        assertNull(KasaColorWheelGeometry.select(center, 0, 0, 0f, 0f, 100f))
    }

    @Test fun fieldMarkerTracksSaturationAndBrightness() {
        val fieldSize = fieldHalf * 2f
        assertEquals(fieldTopLeft, KasaColorWheelGeometry.fieldMarker(fieldTopLeft, fieldSize, 0f, 100f))
        assertEquals(
            Offset(fieldTopLeft.x + fieldSize, fieldTopLeft.y + fieldSize),
            KasaColorWheelGeometry.fieldMarker(fieldTopLeft, fieldSize, 100f, 0f),
        )
    }

    @Test fun widePixelDensity294ViewportIsCappedAt240Dp() {
        // 1080px / 294dpi override = 587.8dp wide; card content is 32dp narrower
        // on each side. Screen height is 1306dp. Without a cap the square wheel
        // would be ~524dp tall and push the panel controls far below the fold.
        val wheel = KasaColorWheelGeometry.wheelDiameterDp(
            availableWidthDp = 1080f / (294f / 160f) - 64f,
            availableHeightDp = Float.POSITIVE_INFINITY,
            screenHeightDp = 2400f / (294f / 160f),
        )
        assertEquals(240f, wheel, 0.001f)
    }

    @Test fun narrowPortraitUsesWidthAndScreenHeight() {
        // The 32% screen-height bound wins on a short/narrow portrait screen.
        assertEquals(
            204.8f,
            KasaColorWheelGeometry.wheelDiameterDp(320f, Float.POSITIVE_INFINITY, 640f),
            0.001f,
        )
        // A genuinely narrow card still wins over the cap.
        assertEquals(
            180f,
            KasaColorWheelGeometry.wheelDiameterDp(180f, Float.POSITIVE_INFINITY, 900f),
            0.001f,
        )
    }

    @Test fun compactLandscapeIsConstrainedByScreenHeight() {
        // Pixel 6 turns 1080x2400 into a ~588dp-tall landscape viewport.
        assertEquals(
            188.16f,
            KasaColorWheelGeometry.wheelDiameterDp(520f, Float.POSITIVE_INFINITY, 588f),
            0.001f,
        )
        // A compact 360dp-tall landscape keeps the wheel small enough to scroll.
        assertEquals(
            115.2f,
            KasaColorWheelGeometry.wheelDiameterDp(520f, Float.POSITIVE_INFINITY, 360f),
            0.001f,
        )
    }

    @Test fun finiteParentHeightAlsoBoundsWheel() {
        assertEquals(
            150f,
            KasaColorWheelGeometry.wheelDiameterDp(500f, 150f, 1300f),
            0.001f,
        )
    }

    @Test fun invalidConstraintsProduceNoWheel() {
        assertEquals(0f, KasaColorWheelGeometry.wheelDiameterDp(0f, Float.POSITIVE_INFINITY, 800f), 0f)
        assertEquals(0f, KasaColorWheelGeometry.wheelDiameterDp(-10f, Float.POSITIVE_INFINITY, 800f), 0f)
        assertEquals(0f, KasaColorWheelGeometry.wheelDiameterDp(320f, Float.POSITIVE_INFINITY, 0f), 0f)
        assertEquals(0f, KasaColorWheelGeometry.wheelDiameterDp(Float.NaN, Float.POSITIVE_INFINITY, 800f), 0f)
    }

    @Test fun fieldHalfMatchesDiagonalInsetAtThreeHundred() {
        assertEquals(71.064f, fieldHalf, 0.001f)
        assertEquals(
            KasaColorWheelGeometry.ringInnerRadius(diameter) - diameter * KasaColorWheelGeometry.FIELD_INSET_FRACTION,
            fieldHalf * sqrt(2f),
            0.001f,
        )
    }
}
