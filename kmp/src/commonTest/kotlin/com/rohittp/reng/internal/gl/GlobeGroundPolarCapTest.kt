package com.rohittp.reng.internal.gl

import com.rohittp.reng.internal.projection.MERCATOR_MAXIMUM_LATITUDE_DEGREES
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** ADR 0104's polar cap twins: the text they rewrite and the CPU arithmetic that mirrors them. */
class GlobeGroundPolarCapTest {
    @Test
    fun theEdgeColatitudeIsMercatorsLimit() {
        assertEquals(2.0 * atan(exp(-PI)), GLOBE_POLAR_CAP_EDGE_COLATITUDE, 1e-15)
        assertEquals((90.0 - MERCATOR_MAXIMUM_LATITUDE_DEGREES) * PI / 180.0, GLOBE_POLAR_CAP_EDGE_COLATITUDE, 1e-12)
    }

    @Test
    fun theTaperIsOneWithinTheLimitAndZeroAtThePoles() {
        for (latitude in listOf(0.0, 60.0, -80.0, MERCATOR_MAXIMUM_LATITUDE_DEGREES, -MERCATOR_MAXIMUM_LATITUDE_DEGREES)) {
            assertEquals(1.0, globePolarCapElevationTaper(latitude), "latitude $latitude")
        }
        assertEquals(0.0, globePolarCapElevationTaper(90.0))
        assertEquals(0.0, globePolarCapElevationTaper(-90.0))
        val halfway = 90.0 - (90.0 - MERCATOR_MAXIMUM_LATITUDE_DEGREES) / 2.0
        assertEquals(0.25, globePolarCapElevationTaper(halfway), 1e-12)
        assertEquals(0.25, globePolarCapElevationTaper(-halfway), 1e-12)
    }

    @Test
    fun theSharpFadeIsFourOfTheTilesOwnTexelsAlongTheEdge() {
        val texel = 2.0 * PI * sin(GLOBE_POLAR_CAP_EDGE_COLATITUDE) / (512.0 * 4.0)
        assertEquals(4.0 * texel, globePolarCapSharpFadeRadians(2, 512, 1f).toDouble(), 1e-9)
        // A provisional tile reads a quarter of an ancestor: its texels are four times as wide.
        assertEquals(16.0 * texel, globePolarCapSharpFadeRadians(2, 512, 0.25f).toDouble(), 1e-9)
    }

    @Test
    fun theOrdinaryGlobeSourcesCarryNothingOfTheCap() {
        val ordinary = listOf(
            GLOBE_GROUND_VERTEX_SOURCE,
            GLOBE_GROUND_MIXED_VERTEX_SOURCE,
            TERRAIN_GLOBE_GROUND_VERTEX_SOURCE,
            TERRAIN_SHADED_GLOBE_GROUND_VERTEX_SOURCE,
            TERRAIN_MIXED_GLOBE_GROUND_VERTEX_SOURCE,
            TERRAIN_SHADED_MIXED_GLOBE_GROUND_VERTEX_SOURCE,
            GROUND_FRAGMENT_SOURCE,
            GROUND_MIXED_FRAGMENT_SOURCE,
            GROUND_SHADED_FRAGMENT_SOURCE,
            GROUND_SHADED_MIXED_FRAGMENT_SOURCE,
        )
        ordinary.forEach { source -> assertFalse(source.contains("rengGroundCap"), source) }
    }

    @Test
    fun everyGlobeVertexStageRewritesToACapTwin() {
        val stages = mapOf(
            GLOBE_GROUND_VERTEX_SOURCE to (false to false),
            GLOBE_GROUND_MIXED_VERTEX_SOURCE to (false to false),
            TERRAIN_GLOBE_GROUND_VERTEX_SOURCE to (true to false),
            TERRAIN_SHADED_GLOBE_GROUND_VERTEX_SOURCE to (true to true),
            TERRAIN_MIXED_GLOBE_GROUND_VERTEX_SOURCE to (true to false),
            TERRAIN_SHADED_MIXED_GLOBE_GROUND_VERTEX_SOURCE to (true to true),
        )
        for ((source, flags) in stages) {
            val (terrain, shaded) = flags
            val cap = polarCapGlobeGroundVertexSource(source)
            assertEquals(1, occurrences(cap, "rengGroundCapDirection = direction;"))
            assertEquals(1, occurrences(cap, "if (rengGroundCapFraction < 1.0)"))
            // The re-evaluated rows come after the tile's own evaluation, which stays as it was.
            assertTrue(cap.indexOf("vec3 direction = vec3(") < cap.indexOf("rengGroundCapFraction"))
            assertEquals(terrain, cap.contains("(rengGroundCapFraction * rengGroundCapFraction)"))
            assertEquals(shaded, cap.contains("rengGroundNormalEnu = rengGroundCapTaperedNormal("))
            // Whatever the twin adds, it removes nothing the ordinary stage computed.
            source.lines().filter { line ->
                !line.contains("float radial = ") && line.isNotBlank()
            }.forEach { line -> assertTrue(cap.contains(line), "the cap twin dropped: $line") }
        }
    }

    @Test
    fun everyGlobeFragmentStageSamplesThroughTheCapColour() {
        for (source in listOf(GROUND_FRAGMENT_SOURCE, GROUND_SHADED_FRAGMENT_SOURCE)) {
            val cap = polarCapGlobeGroundFragmentSource(source)
            assertEquals(1, occurrences(cap, "rengGroundCapColour(texture(rengGroundTexture, rengGroundUv)"))
            assertFalse(cap.contains("rengGroundCapBlendColour("))
        }
        for (source in listOf(GROUND_MIXED_FRAGMENT_SOURCE, GROUND_SHADED_MIXED_FRAGMENT_SOURCE)) {
            val cap = polarCapGlobeGroundFragmentSource(source)
            assertEquals(1, occurrences(cap, "rengGroundCapColour(texture(rengGroundTexture, rengGroundUv)"))
            assertEquals(
                1,
                occurrences(cap, "rengGroundCapBlendColour(texture(rengGroundBlendTexture, rengGroundBlendUv))"),
            )
        }
    }

    @Test
    fun aCapTwinStillTakesTheLightAndTheWaterRewrites() {
        val cap = polarCapGlobeGroundShaderPair(TERRAIN_SHADED_GLOBE_GROUND_SHADER_PAIR, polarCap = true)
        val lit = treatedGroundShaderPair(
            treatment = GroundTreatment.LIT_WATER,
            plain = cap,
            unshadedFragment = polarCapGlobeGroundFragmentSource(GROUND_FRAGMENT_SOURCE),
            geometricNormal = GLOBE_GROUND_UP_GLSL,
            lightNormal = GLOBE_TERRAIN_NORMAL_GLSL,
            helpers = GLOBE_ENU_TO_GLOBE_GLSL,
        )
        assertTrue(lit.vertexSource.contains("rengGroundCapDirection = direction;"))
        assertTrue(lit.fragmentSource.contains("rengGroundCapColour(texture(rengGroundTexture, rengGroundUv)"))
        assertTrue(lit.fragmentSource.contains("rengGroundWatered("))
        assertEquals(cap, polarCapGlobeGroundShaderPair(cap, polarCap = false))
    }

    @Test
    fun aStageItCannotReadIsRefused() {
        assertFailsWith<IllegalArgumentException> { polarCapGlobeGroundVertexSource(GROUND_VERTEX_SOURCE) }
        assertFailsWith<IllegalArgumentException> {
            polarCapGlobeGroundFragmentSource("#version 300 es\nvoid main() {\n}\n")
        }
    }

    @Test
    fun theCapColourWidthIsTheArcFromTheEdgeOverTheParallel() {
        // Restating the shader's width in Double: it is the whole strip before the pole, and narrow at the edge.
        fun width(fraction: Double): Double {
            val colatitude = fraction * GLOBE_POLAR_CAP_EDGE_COLATITUDE
            val arc = GLOBE_POLAR_CAP_EDGE_COLATITUDE - colatitude
            return minOf(1.0, GLOBE_POLAR_CAP_BLUR_PER_ARC * arc / (2.0 * PI * sin(colatitude)))
        }
        assertTrue(width(0.99) < 1.0 / 512.0)
        assertTrue(abs(width(0.5) - 1.0 / (2.0 * PI)) < 1e-3)
        assertEquals(1.0, width(0.1))
        assertTrue(GLOBE_POLAR_CAP_COLOUR_GLSL.contains("0.15915494309189535 * arc"))
    }

    private fun occurrences(text: String, of: String): Int = text.windowed(of.length).count { it == of }
}
