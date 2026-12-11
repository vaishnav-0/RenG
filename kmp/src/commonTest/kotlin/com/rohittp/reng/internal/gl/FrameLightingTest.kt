package com.rohittp.reng.internal.gl

import com.rohittp.reng.Camera
import com.rohittp.reng.LightAnchor
import com.rohittp.reng.Lighting
import com.rohittp.reng.LimbDarkening
import com.rohittp.reng.OutputPixelSize
import com.rohittp.reng.Rim
import com.rohittp.reng.Vector3
import com.rohittp.reng.internal.planning.SpatialOutcome
import com.rohittp.reng.internal.projection.ResolvedFrameCamera
import com.rohittp.reng.internal.projection.resolveGlobeCamera
import com.rohittp.reng.internal.projection.resolveMercatorCamera
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ADR 0097's arithmetic and validation, off the GPU. The pictures are `LightingReadbackSuite`'s. */
class FrameLightingTest {
    private val size = OutputPixelSize(320, 240)

    private fun globe(camera: Camera): ResolvedFrameCamera =
        (resolveGlobeCamera(camera, size) as SpatialOutcome.Success).value

    private fun mercator(camera: Camera): ResolvedFrameCamera =
        (resolveMercatorCamera(camera, size) as SpatialOutcome.Success).value

    @Test
    fun aFrameWithoutLightingHasNoGroundLightAndAdr0026sModelLightExactly() {
        val camera = globe(Camera(10.0, 20.0, 2.0, 30.0, 15.0))
        val resolved = resolveFrameLighting(null, camera, 2.0)
        assertNull(resolved.ground)
        assertContentEquals(sceneLightDirectionCameraSpace(camera), resolved.model.directionCameraSpace)
        assertEquals(SCENE_LIGHT_AMBIENT, resolved.model.ambient)
        assertEquals(1f - SCENE_LIGHT_AMBIENT, resolved.model.diffuse)
        assertEquals(0f, resolved.model.terminatorSoftness)
    }

    @Test
    fun theFadeWeightIsOneBeforeZeroAfterAndLinearBetween() {
        assertEquals(1.0, lightingWeight(null, 12.0))
        assertEquals(1.0, lightingWeight(4.0..6.0, 3.0))
        assertEquals(1.0, lightingWeight(4.0..6.0, 4.0))
        assertEquals(0.5, lightingWeight(4.0..6.0, 5.0), 1e-12)
        assertEquals(0.0, lightingWeight(4.0..6.0, 6.0))
        assertEquals(0.0, lightingWeight(4.0..6.0, 9.0))
        // A degenerate range is a step: lit below, unlit at and above.
        assertEquals(1.0, lightingWeight(5.0..5.0, 4.999))
        assertEquals(0.0, lightingWeight(5.0..5.0, 5.0))
    }

    @Test
    fun aFadedOutFrameDrawsAnUnlitGroundButKeepsItsModelLight() {
        val camera = globe(Camera(0.0, 0.0, 6.5, 0.0, 0.0))
        val lighting = Lighting(LightAnchor.Camera(Vector3(1.0, 0.0, 0.0)), fadeZooms = 4.0..6.0)
        val resolved = resolveFrameLighting(lighting, camera, 6.5)
        assertNull(resolved.ground)
        assertContentEquals(floatArrayOf(1f, 0f, 0f), resolved.model.directionCameraSpace)
    }

    @Test
    fun aCameraAnchorIsTheNormalisedDirectionWhateverTheCamera() {
        val anchor = LightAnchor.Camera(Vector3(0.55, 0.68, -0.45))
        val length = sqrt(0.55 * 0.55 + 0.68 * 0.68 + 0.45 * 0.45)
        for (camera in listOf(globe(Camera(0.0, 0.0, 1.0, 0.0, 0.0)), mercator(Camera(50.0, -120.0, 9.0, 200.0, 40.0)))) {
            val direction = lightDirectionView(anchor, camera)
            assertEquals(0.55 / length, direction.x, 1e-12)
            assertEquals(0.68 / length, direction.y, 1e-12)
            assertEquals(-0.45 / length, direction.z, 1e-12)
        }
    }

    /**
     * A sun overhead at the camera's own anchor points straight up out of the ground: with no pitch
     * that is toward the viewer, on a globe and on a flat map alike. A sun on the anchor's eastern
     * horizon points east, which at bearing 0 is screen right.
     */
    @Test
    fun aSunOverheadPointsAtTheViewerAndAnEasternSunPointsRight() {
        for (camera in listOf(globe(Camera(30.0, 40.0, 2.0, 0.0, 0.0)), mercator(Camera(30.0, 40.0, 8.0, 0.0, 0.0)))) {
            val overhead = lightDirectionView(LightAnchor.Sun(30.0, 40.0), camera)
            assertTrue(abs(overhead.z - 1.0) < 1e-9, "overhead sun $overhead must face the viewer")
            val east = lightDirectionView(LightAnchor.Sun(0.0, 130.0), camera)
            assertTrue(east.x > 0.99, "a sun on the eastern horizon at the equator, seen from 30N, must point right: $east")
        }
    }

    @Test
    fun theGroundFrameCarriesTheFormulasTerms() {
        val camera = mercator(Camera(0.0, 0.0, 10.0, 0.0, 0.0))
        val lighting = Lighting(
            anchor = LightAnchor.Camera(Vector3(0.0, 0.0, 2.0)),
            ambient = 0.2f,
            diffuse = 0.7f,
            terminatorSoftness = 0.3f,
            limbDarkening = LimbDarkening(0.4f, 2f),
            rim = Rim(1f, 0.5f, 0f, strength = 0.5f, exponent = 3f),
            fadeZooms = 9.0..11.0,
        )
        val ground = requireNotNull(resolveFrameLighting(lighting, camera, 10.0).ground)
        assertContentEquals(floatArrayOf(0f, 0f, 1f), ground.direction)
        assertContentEquals(floatArrayOf(0.2f, 0.7f, 0.3f, 0.5f), ground.terms)
        assertContentEquals(floatArrayOf(0.4f, 2f), ground.limb)
        assertContentEquals(floatArrayOf(0.5f, 0.25f, 0f, 3f), ground.rim)
    }

    @Test
    fun theConstructorsRefuseWhatTheFormulaCannotUse() {
        val anchor = LightAnchor.Camera(Vector3(0.0, 0.0, 1.0))
        assertFailsWith<IllegalArgumentException> { LightAnchor.Camera(Vector3(0.0, 0.0, 0.0)) }
        assertFailsWith<IllegalArgumentException> { LightAnchor.Sun(91.0, 0.0) }
        assertFailsWith<IllegalArgumentException> { LightAnchor.Sun(0.0, Double.NaN) }
        assertFailsWith<IllegalArgumentException> { Lighting(anchor, ambient = -0.1f) }
        assertFailsWith<IllegalArgumentException> { Lighting(anchor, diffuse = Float.NaN) }
        assertFailsWith<IllegalArgumentException> { Lighting(anchor, terminatorSoftness = -1f) }
        assertFailsWith<IllegalArgumentException> { Lighting(anchor, fadeZooms = 6.0..4.0) }
        assertFailsWith<IllegalArgumentException> { LimbDarkening(1.5f) }
        assertFailsWith<IllegalArgumentException> { LimbDarkening(0.5f, exponent = 0f) }
        assertFailsWith<IllegalArgumentException> { Rim(1.5f, 0f, 0f) }
        assertFailsWith<IllegalArgumentException> { Rim(1f, 0f, 0f, strength = -1f) }
        assertFailsWith<IllegalArgumentException> { Rim(1f, 0f, 0f, exponent = 0f) }
    }
}
