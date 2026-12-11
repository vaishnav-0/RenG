package com.rohittp.reng.internal.gl

import com.rohittp.reng.ShaderPair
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
    }

    @Test
    fun theMaskUsesAUnitNoOtherGroundTextureDoes() {
        // Mercator: 0 colour, 1 blend or DEM, 2 terrain blend, 3-6 world strips; the globe uses 0-2.
        // GLES 3.0 and GL 3.3 both guarantee sixteen fragment units, so unit 7 needs no capability check.
        assertEquals(7, GROUND_WATER_TEXTURE_UNIT)
    }
}
