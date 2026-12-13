package com.rohittp.reng.internal.gl

import com.rohittp.reng.ShaderPair
import com.rohittp.reng.WaterShallows
import com.rohittp.reng.WaterTreatment
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** ADR 0098's shader rewrites and frame values, off the GPU. The pictures are `WaterReadbackSuite`'s. */
class GroundWaterTest {
    private val vertex =
        "#version 300 es\nin vec2 a;\nout vec2 uv;\nvoid main() {\n    vec2 rengGroundTileUv = a;\n    uv = rengGroundTileUv;\n}\n"
    private val shadedFragment =
        "#version 300 es\nout vec4 rengGroundColour;\nvoid main() {\n    rengGroundColour = vec4(0.25);\n}\n"
    private val unshadedFragment =
        "#version 300 es\nout vec4 rengGroundColour;\nvoid main() {\n    rengGroundColour = vec4(0.5);\n}\n"
    private val plain = ShaderPair(vertex, shadedFragment)

    private fun pair(treatment: GroundTreatment): ShaderPair = treatedGroundShaderPair(
        treatment = treatment,
        plain = plain,
        unshadedFragment = unshadedFragment,
        geometricNormal = "vec3(0.0, 0.0, 1.0)",
        lightNormal = "vec3(0.0, 0.0, 1.0)",
    )

    @Test
    fun anUntreatedProgramIsThePlainPairItself() {
        assertSame(plain, pair(GroundTreatment.PLAIN))
    }

    @Test
    fun aLitProgramIsAdr0097sLitTwinUnchanged() {
        val lit = pair(GroundTreatment.LIT)
        assertEquals(litGroundVertexSource(vertex, "vec3(0.0, 0.0, 1.0)", "vec3(0.0, 0.0, 1.0)"), lit.vertexSource)
        assertEquals(litGroundFragmentSource(unshadedFragment), lit.fragmentSource)
        assertFalse(GROUND_LIGHT_SPECULAR_UNIFORM_NAME in lit.fragmentSource, "a lit twin reads no specular term")
        assertEquals(groundLightingGlsl(specular = false), GROUND_LIGHTING_GLSL)
    }

    @Test
    fun anUnlitWateredProgramWrapsThePlainFragmentSoTerrainShadingStillShadesTheWater() {
        val watered = pair(GroundTreatment.WATER)
        assertTrue("rengGroundColour = vec4(0.25);" in watered.fragmentSource, "the plain body must survive")
        assertFalse("vec4(0.5)" in watered.fragmentSource, "the unshaded body is the lit twins' alone")
        assertTrue("rengGroundWatered(rengGroundColour, rengGroundWater)" in watered.fragmentSource)
        assertFalse("rengGroundLit(" in watered.fragmentSource, "an unlit watered program applies no light")
        assertTrue("uniform vec3 $GROUND_WATER_WINDOW_UNIFORM_NAME;" in watered.vertexSource)
        assertTrue(watered.vertexSource.trimEnd().endsWith("$GROUND_WATER_WINDOW_UNIFORM_NAME.yz;\n}"))
        assertFalse("rengGroundViewPosition" in watered.vertexSource, "an unlit watered vertex stage is not lit")
    }

    @Test
    fun aLitWateredProgramTintsBeforeItLightsAndHandsTheGlintTheSameMaskValue() {
        val both = pair(GroundTreatment.LIT_WATER)
        val fragment = both.fragmentSource
        val tint = fragment.indexOf("rengGroundColour = rengGroundWatered(rengGroundColour, rengGroundWater);")
        val light = fragment.indexOf("rengGroundColour = rengGroundLit(rengGroundColour, rengGroundWater);")
        assertTrue(tint >= 0 && light > tint, "the tint must precede the light, which reads the same mask value")
        assertTrue("uniform vec2 $GROUND_LIGHT_SPECULAR_UNIFORM_NAME;" in fragment)
        assertTrue("vec4(0.5)" in fragment, "a lit program wraps the unshaded fragment")
        assertTrue("rengGroundViewPosition" in both.vertexSource && GROUND_WATER_WINDOW_UNIFORM_NAME in both.vertexSource)
    }

    @Test
    fun aFlatWateredProgramReadsDetailButNoDepth() {
        val watered = pair(GroundTreatment.LIT_WATER)
        assertTrue("uniform float $GROUND_WATER_DETAIL_UNIFORM_NAME;" in watered.fragmentSource)
        assertFalse(GROUND_WATER_SHALLOWS_UNIFORM_NAME in watered.fragmentSource, "a flat tile has no depth")
        assertFalse(GROUND_WATER_DEPTH_VARYING_NAME in watered.fragmentSource)
        assertFalse(GROUND_WATER_DEPTH_VARYING_NAME in watered.vertexSource)
    }

    @Test
    fun aDisplacingWateredProgramCarriesTheUnflooredDepthFromItsDemGrid() {
        val displacing = ShaderPair(
            "#version 300 es\nin vec2 g;\n" + GROUND_ELEVATION_SOURCE +
                "void main() {\n    vec2 rengGroundTileUv = g;\n    float h = rengGroundElevationMetres(g);\n}\n",
            shadedFragment,
        )
        for (treatment in listOf(GroundTreatment.WATER, GroundTreatment.LIT_WATER)) {
            val watered = treatedGroundShaderPair(
                treatment = treatment,
                plain = displacing,
                unshadedFragment = unshadedFragment,
                geometricNormal = "vec3(0.0, 0.0, 1.0)",
                lightNormal = "vec3(0.0, 0.0, 1.0)",
                demGrid = "g",
            )
            assertTrue(
                watered.vertexSource.trimEnd().endsWith("$GROUND_WATER_DEPTH_VARYING_NAME = rengGroundWaterDemSourceOf(g);\n}"),
                "$treatment: the DEM coordinate must be written last, from the DEM grid",
            )
            assertTrue("in vec2 $GROUND_WATER_DEPTH_VARYING_NAME;" in watered.fragmentSource, "$treatment")
            assertTrue("uniform vec4 $GROUND_WATER_SHALLOWS_UNIFORM_NAME;" in watered.fragmentSource, "$treatment")
            assertTrue("rengGroundWaterDepthMetres()" in watered.fragmentSource, "$treatment: the depth is per fragment")
            assertFalse("rengGroundDemFloor" in GROUND_WATER_DEPTH_FRAGMENT_GLSL, "the depth is read before the floor")
            assertFalse("texelFetch" in watered.vertexSource.substringAfter(GROUND_ELEVATION_SOURCE), "$treatment")
        }
        assertFailsWith<IllegalArgumentException>("a flat stage has no DEM to read a depth from") {
            wateredGroundVertexSource(vertex, demGrid = "a")
        }
    }

    @Test
    fun theDepthReadsTheWindowAndTheDecodeTheElevationReads() {
        for (line in listOf(
            "        mix(rengGroundDemWindow.x, rengGroundDemWindow.y, grid.x),\n",
            "        mix(rengGroundDemWindow.z, rengGroundDemWindow.w, grid.y));\n",
        )) {
            assertTrue(line in GROUND_ELEVATION_SOURCE && line in GROUND_WATER_DEPTH_VERTEX_GLSL, "both must map: $line")
        }
        assertTrue("dot(channels, rengGroundDemDecode.xyz) + rengGroundDemDecode.w" in GROUND_ELEVATION_SOURCE)
        assertTrue(
            "rengGroundDemDecode.xyz) + rengGroundDemDecode.w" in GROUND_WATER_DEPTH_FRAGMENT_GLSL,
            "the depth decodes each texel as the elevation does, before interpolating",
        )
        assertTrue(GROUND_ELEVATION_FUNCTION_DECLARATION in GROUND_ELEVATION_SOURCE)
    }

    @Test
    fun aVertexStageWithoutTheTileCoordinateIsRefused() {
        assertFailsWith<IllegalArgumentException> {
            wateredGroundVertexSource("void main() {\n    gl_Position = vec4(0.0);\n}\n")
        }
    }

    @Test
    fun theFrameValueIsTheTreatmentOrAnIdentityStrengthOfZero() {
        assertContentEquals(floatArrayOf(0f, 0f, 0f, 0f), GroundWaterFrame.of(null).tint)
        assertContentEquals(
            floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f),
            GroundWaterFrame.of(WaterTreatment(0.1f, 0.2f, 0.3f, 0.4f)).tint,
        )
        assertEquals(1f, GroundWaterFrame.of(null).detail, "no treatment keeps ADR 0098's 2Y")
        assertContentEquals(FloatArray(4), GroundWaterFrame.of(WaterTreatment(0.1f, 0.2f, 0.3f)).shallows)
        val shaped = GroundWaterFrame.of(
            WaterTreatment(0.1f, 0.2f, 0.3f, 0.4f, detail = 0.25f, shallows = WaterShallows(0.5f, 0.6f, 0.7f, 800f)),
        )
        assertEquals(0.25f, shaped.detail)
        assertContentEquals(floatArrayOf(0.5f, 0.6f, 0.7f, 800f), shaped.shallows)
    }

    /** ADR 0114: a short ramp pads with its last stop, one metre deeper each time, so the padding changes nothing. */
    @Test
    fun theBathymetryRampIsPaddedToFourStops() {
        assertEquals(0, GroundWaterFrame.of(WaterTreatment(0.1f, 0.2f, 0.3f)).bathymetryCount)
        val ramp = com.rohittp.reng.WaterBathymetry(
            listOf(
                com.rohittp.reng.WaterDepthStop(500f, 0.3f, 0.7f, 0.9f),
                com.rohittp.reng.WaterDepthStop(4500f, 0.15f, 0.35f, 0.65f),
            ),
        )
        val frame = GroundWaterFrame.of(WaterTreatment(0.1f, 0.2f, 0.3f, bathymetry = ramp))
        assertEquals(2, frame.bathymetryCount)
        assertContentEquals(
            floatArrayOf(
                0.3f, 0.7f, 0.9f, 500f,
                0.15f, 0.35f, 0.65f, 4500f,
                0.15f, 0.35f, 0.65f, 4501f,
                0.15f, 0.35f, 0.65f, 4502f,
            ),
            frame.bathymetry,
        )
        val fragment = groundWaterGlsl(depth = true)
        assertTrue("uniform vec4 $GROUND_WATER_BATHYMETRY_UNIFORM_NAME[4];" in fragment)
        assertTrue("if ($GROUND_WATER_BATHYMETRY_COUNT_UNIFORM_NAME > 0.0)" in fragment, "the ramp sits behind a uniform")
        assertFalse(GROUND_WATER_BATHYMETRY_UNIFORM_NAME in groundWaterGlsl(depth = false), "a flat tile has no depth")
    }

    @Test
    fun theMaskUsesAUnitNoOtherGroundTextureDoes() {
        // Mercator: 0 colour, 1 blend or DEM, 2 terrain blend, 3-6 world strips; the globe uses 0-2.
        // GLES 3.0 and GL 3.3 both guarantee sixteen fragment units, so unit 7 needs no capability check.
        assertEquals(7, GROUND_WATER_TEXTURE_UNIT)
    }
}
