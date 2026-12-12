package com.rohittp.reng.internal.projection

import com.rohittp.reng.Camera
import com.rohittp.reng.OutputPixelSize
import com.rohittp.reng.internal.planning.SpatialOutcome
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * ADR 0111: a camera's vertical field of view.
 *
 * The claims are the three the lens makes. The default lens resolves to exactly the camera RenG always
 * resolved, bit for bit; zoom keeps its meaning at every lens, because the camera's distance moves with
 * the focal length so the ground at the anchor keeps one logical pixel per output pixel; and the forward
 * and inverse directions agree at a lens other than the default, which is what the inverse rays' new
 * divisor is for.
 */
class CameraLensTest {
    @Test
    fun theDefaultLensIsTheClosedFormAndAnyOtherIsItsTangent() {
        assertEquals(FOCAL_LENGTH_SCALE, focalLengthScale(45.0))
        assertEquals(1.0 + sqrt(2.0), focalLengthScale(Camera.DEFAULT_VERTICAL_FIELD_OF_VIEW_DEGREES))
        assertEquals(sqrt(3.0), focalLengthScale(60.0), 1e-12)
        assertEquals(1.0 / tan(10.0 * PI / 180.0), focalLengthScale(20.0), 1e-12)
    }

    @Test
    fun aFiveArgumentCameraResolvesExactlyAsAnExplicitDefaultLens() {
        for ((latitude, pitch) in listOf(12.5 to 0.0, -33.0 to 41.0, 70.0 to 66.0)) {
            val legacy = Camera(latitude, 151.2, 5.3, 37.0, pitch)
            val explicit = Camera(latitude, 151.2, 5.3, 37.0, pitch, 45.0)
            assertEquals(legacy, explicit)
            assertEquals(legacy.hashCode(), explicit.hashCode())
            assertEquals(legacy.toString(), explicit.toString())
            assertEquals(mercator(legacy), mercator(explicit))
            assertEquals(globe(legacy), globe(explicit))
        }
    }

    @Test
    fun aLensOutsideTheSupportedRangeIsRefused() {
        assertFailsWith<IllegalArgumentException> { Camera(0.0, 0.0, 3.0, 0.0, 0.0, 9.9) }
        assertFailsWith<IllegalArgumentException> { Camera(0.0, 0.0, 3.0, 0.0, 0.0, 120.1) }
        assertFailsWith<IllegalArgumentException> { Camera(0.0, 0.0, 3.0, 0.0, 0.0, Double.NaN) }
        Camera(0.0, 0.0, 3.0, 0.0, 0.0, Camera.MINIMUM_VERTICAL_FIELD_OF_VIEW_DEGREES)
        Camera(0.0, 0.0, 3.0, 0.0, 0.0, Camera.MAXIMUM_VERTICAL_FIELD_OF_VIEW_DEGREES)
    }

    @Test
    fun theCameraStandsWhereTheLensSpansTheFrameHeight() {
        for (fieldOfView in FIELDS_OF_VIEW) {
            val resolved = mercator(Camera(10.0, 20.0, 4.0, 0.0, 0.0, fieldOfView))
            val expected = OUTPUT.height / (2.0 * tan(fieldOfView / 2.0 * PI / 180.0))
            assertEquals(expected, resolved.cameraDistanceLogicalPixels, expected * 1e-12)
            assertEquals(expected, globe(Camera(10.0, 20.0, 4.0, 0.0, 0.0, fieldOfView)).cameraDistanceLogicalPixels, expected * 1e-12)
        }
    }

    /**
     * Zoom keeps its meaning: a short step on the ground at the anchor moves the same number of output
     * pixels at every lens, in both modes and at any pitch, because a lens changes perspective away from
     * the anchor and never the scale at it.
     */
    @Test
    fun zoomKeepsTheGroundScaleAtTheAnchorAtEveryLens() {
        for (pitch in listOf(0.0, 30.0, 55.0)) {
            for (mode in listOf("mercator", "globe")) {
                val reference = anchorStepPixels(Camera(35.0, -20.0, 3.7, 25.0, pitch), mode)
                for (fieldOfView in FIELDS_OF_VIEW) {
                    val step = anchorStepPixels(Camera(35.0, -20.0, 3.7, 25.0, pitch, fieldOfView), mode)
                    assertEquals(reference.first, step.first, reference.first * 1e-4, "$mode east, pitch $pitch, lens $fieldOfView")
                    assertEquals(reference.second, step.second, reference.second * 1e-4, "$mode north, pitch $pitch, lens $fieldOfView")
                }
            }
        }
    }

    @Test
    fun theAnchorProjectsToTheFrameCentreAtEveryLens() {
        for (fieldOfView in FIELDS_OF_VIEW) {
            val camera = Camera(-12.0, 77.0, 2.2, 140.0, 38.0, fieldOfView)
            val anchor = GeographicPosition(-12.0, 77.0, 0.0)
            for (projected in listOf(
                projectGeographicPosition(mercator(camera), anchor),
                projectGeographicPosition(globe(camera), anchor),
            )) {
                val pixel = assertIs<ScreenProjection.Projected>(projected)
                assertEquals(OUTPUT.width / 2.0, pixel.pixelX, 1e-6)
                assertEquals(OUTPUT.height / 2.0, pixel.pixelY, 1e-6)
            }
        }
    }

    /** Pixel to ground and back, at lenses other than the default, through both modes' inverse rays. */
    @Test
    fun pixelsRoundTripThroughTheGroundAtAWiderLens() {
        for (fieldOfView in listOf(30.0, 60.0, 100.0)) {
            val flat = mercator(Camera(41.0, -3.5, 6.4, 210.0, 35.0, fieldOfView))
            val sphere = globe(Camera(41.0, -3.5, 2.6, 210.0, 20.0, fieldOfView))
            for ((x, y) in listOf(0 to OUTPUT.height - 1, 137 to 371, 600 to 300, OUTPUT.width - 1 to OUTPUT.height - 1)) {
                val flatHit = assertIs<GroundRayResult.Hit>(physicalPixelGroundRay(flat, x, y), "flat $fieldOfView ($x, $y)")
                assertLandsOn(projectGeographicPosition(flat, geographic(flatHit.point)), x, y, "flat $fieldOfView")
            }
            // Nearer the centre, where the sphere fills the frame at every one of these lenses.
            for ((x, y) in listOf(300 to 200, 426 to 254, 520 to 330, 380 to 300)) {
                val sphereHit = assertIs<GlobeRayResult.Hit>(physicalPixelGlobeRay(sphere, x, y), "globe $fieldOfView ($x, $y)")
                assertLandsOn(projectGeographicPosition(sphere, geographic(sphereHit.point)), x, y, "globe $fieldOfView")
            }
        }
    }

    /** The top row looks `pitch + fov / 2` from straight down, so a wider lens reaches the horizon sooner. */
    @Test
    fun aWiderLensMeetsTheHorizonAtALowerPitch() {
        val ceiling = Camera.maximumGroundFillingPitchDegrees(60.0)
        assertEquals(59.25, ceiling, 1e-12)
        assertEquals(
            Camera.MAXIMUM_GROUND_FILLING_PITCH_DEGREES,
            Camera.maximumGroundFillingPitchDegrees(45.0),
        )
        fun topRowSeesGround(pitch: Double): Boolean =
            physicalPixelGroundRay(mercator(Camera(0.0, 0.0, 5.0, 0.0, pitch, 60.0)), 0, 0) is GroundRayResult.Hit
        assertTrue(topRowSeesGround(ceiling - 0.05))
        assertTrue(!topRowSeesGround(ceiling + 0.05))
        assertTrue(physicalPixelGroundRay(mercator(Camera(0.0, 0.0, 5.0, 0.0, ceiling + 0.05)), 0, 0) is GroundRayResult.Hit)
    }

    private fun anchorStepPixels(camera: Camera, mode: String): Pair<Double, Double> {
        val step = 1e-4
        fun pixel(latitude: Double, longitude: Double): ScreenProjection.Projected {
            val position = GeographicPosition(latitude, longitude, 0.0)
            val projected = if (mode == "mercator") {
                projectGeographicPosition(mercator(camera), position)
            } else {
                projectGeographicPosition(globe(camera), position)
            }
            return assertIs<ScreenProjection.Projected>(projected)
        }
        val centre = pixel(camera.latitude, camera.unwrappedLongitude)
        val east = pixel(camera.latitude, camera.unwrappedLongitude + step)
        val north = pixel(camera.latitude + step, camera.unwrappedLongitude)
        return hypot(east.pixelX - centre.pixelX, east.pixelY - centre.pixelY) to
            hypot(north.pixelX - centre.pixelX, north.pixelY - centre.pixelY)
    }

    private fun assertLandsOn(projected: ScreenProjection, x: Int, y: Int, label: String) {
        val pixel = assertIs<ScreenProjection.Projected>(projected, "$label ($x, $y)")
        assertTrue(
            abs(pixel.pixelX - (x + 0.5)) < 1e-4 && abs(pixel.pixelY - (y + 0.5)) < 1e-4,
            "$label: pixel ($x, $y) came back as (${pixel.pixelX}, ${pixel.pixelY})",
        )
    }

    private fun geographic(point: MercatorGroundPoint): GeographicPosition = GeographicPosition(
        latitude = atan(sinh(PI * (1.0 - 2.0 * point.y))) * 180.0 / PI,
        unwrappedLongitude = point.x * 360.0 - 180.0,
        altitudeMetres = 0.0,
    )

    private fun mercator(camera: Camera): ResolvedMercatorCamera =
        assertIs<SpatialOutcome.Success<ResolvedMercatorCamera>>(resolveMercatorCamera(camera, OUTPUT)).value

    private fun globe(camera: Camera): ResolvedGlobeCamera =
        assertIs<SpatialOutcome.Success<ResolvedGlobeCamera>>(resolveGlobeCamera(camera, OUTPUT)).value

    private companion object {
        val OUTPUT = OutputPixelSize(853, 509)
        val FIELDS_OF_VIEW = listOf(10.0, 30.0, 45.0, 59.2, 60.0, 90.0, 120.0)
    }
}
