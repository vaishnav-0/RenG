package com.rohittp.reng.internal.gl

import com.rohittp.reng.ShaderPair
import com.rohittp.reng.WaterWaves
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ADR 0113's wave texture, tile origins and shader rewrites, off the GPU. The pictures are `WaterReadbackSuite`'s. */
class GroundWavesTest {
    private val texels = waveSlopeTexels()

    private fun slope(column: Int, row: Int, channel: Int): Double {
        val c = ((column % WAVE_TEXTURE_SIDE) + WAVE_TEXTURE_SIDE) % WAVE_TEXTURE_SIDE
        val r = ((row % WAVE_TEXTURE_SIDE) + WAVE_TEXTURE_SIDE) % WAVE_TEXTURE_SIDE
        val byte = texels[(r * WAVE_TEXTURE_SIDE + c) * 4 + channel].toInt() and 0xff
        return (byte / 255.0 * 2.0 - 1.0) * WAVE_SLOPE_ENCODING_MAX
    }

    @Test
    fun theTextureIsTheSameEveryTime() {
        assertContentEquals(texels, waveSlopeTexels())
        assertEquals(WAVE_TEXTURE_SIDE * WAVE_TEXTURE_SIDE * 4, texels.size)
    }

    @Test
    fun theSlopesHaveUnitRmsAndNoMean() {
        var sumX = 0.0
        var sumY = 0.0
        var sumSquares = 0.0
        val n = WAVE_TEXTURE_SIDE * WAVE_TEXTURE_SIDE
        for (row in 0 until WAVE_TEXTURE_SIDE) {
            for (column in 0 until WAVE_TEXTURE_SIDE) {
                val x = slope(column, row, 0)
                val y = slope(column, row, 1)
                sumX += x
                sumY += y
                sumSquares += x * x + y * y
            }
        }
        val rms = sqrt(sumSquares / n)
        assertTrue(abs(rms - 1.0) < 0.05, "the field must have unit RMS slope: $rms")
        assertTrue(abs(sumX / n) < 0.02 && abs(sumY / n) < 0.02, "the field must have no mean slope: ${sumX / n}, ${sumY / n}")
    }

    /** A tileable field is as smooth across its wrap as inside it. */
    @Test
    fun theTextureTilesWithoutASeam() {
        fun step(column: Int, row: Int): Double = abs(slope(column + 1, row, 0) - slope(column, row, 0))
        var interior = 0.0
        var seam = 0.0
        for (row in 0 until WAVE_TEXTURE_SIDE) {
            interior += step(WAVE_TEXTURE_SIDE / 2, row)
            seam += step(WAVE_TEXTURE_SIDE - 1, row)
        }
        assertTrue(seam < 1.5 * interior, "the wrap must be no rougher than the interior: seam $seam, interior $interior")
    }

    @Test
    fun theBlueChannelIsTheSquaredSlope() {
        for ((column, row) in listOf(3 to 7, 100 to 200, 255 to 0)) {
            val x = slope(column, row, 0)
            val y = slope(column, row, 1)
            val stored = (texels[(row * WAVE_TEXTURE_SIDE + column) * 4 + 2].toInt() and 0xff) / 255.0
            val expected = (x * x + y * y) / (WAVE_SLOPE_ENCODING_MAX * WAVE_SLOPE_ENCODING_MAX)
            assertTrue(abs(stored - expected) < 0.02, "texel ($column, $row): stored $stored, expected $expected")
        }
    }

    /** Neighbouring tiles continue the field: one tile's origin plus its span is the next one's, modulo a repeat. */
    @Test
    fun tileOriginsAreContinuousAcrossTilesAndTheAntimeridian() {
        val frame = requireNotNull(GroundWaveFrame.of(WaterWaves(0.3f, 37_000f, 3f, 11.25), texture = 1))
        assertEquals(frame.repeatsPerWorld, kotlin.math.floor(frame.repeatsPerWorld), "a whole number of repeats a world")
        val lod = 6
        val last = (1 shl lod) - 1
        for ((x, y) in listOf(10 to 20, last to 5)) {
            val here = frame.tileOf(GroundWaveAddress(lod, x, y))
            val east = frame.tileOf(GroundWaveAddress(lod, (x + 1) % (1 shl lod), y))
            val south = frame.tileOf(GroundWaveAddress(lod, x, y + 1))
            val span = here[4].toDouble()
            fun wrapped(a: Double, b: Double): Double = abs(((a - b) % 1.0 + 1.5) % 1.0 - 0.5)
            // Layer A moves by (span, 0) eastward and (0, span) southward; layer B by M times that.
            assertTrue(wrapped(here[0] + span, east[0].toDouble()) < 1e-4, "A east at $x")
            assertTrue(wrapped(here[1].toDouble(), east[1].toDouble()) < 1e-4, "A east y at $x")
            assertTrue(wrapped(here[2] + 2 * span, east[2].toDouble()) < 1e-4, "B east at $x")
            assertTrue(wrapped(here[3] + span, east[3].toDouble()) < 1e-4, "B east y at $x")
            assertTrue(wrapped(here[1] + span, south[1].toDouble()) < 1e-4, "A south at $x")
            assertTrue(wrapped(here[2] - span, south[2].toDouble()) < 1e-4, "B south at $x")
            assertTrue(wrapped(here[3] + 2 * span, south[3].toDouble()) < 1e-4, "B south y at $x")
        }
    }

    @Test
    fun calmOrAbsentWavesResolveToNone() {
        assertNull(GroundWaveFrame.of(null, texture = 1))
        assertNull(GroundWaveFrame.of(WaterWaves(0f, 10_000f), texture = 1))
    }

    @Test
    fun wavesAreValidated() {
        assertFailsWith<IllegalArgumentException> { WaterWaves(-0.1f, 10_000f) }
        assertFailsWith<IllegalArgumentException> { WaterWaves(0.2f, 0f) }
        assertFailsWith<IllegalArgumentException> { WaterWaves(0.2f, 10_000f, speedMetresPerSecond = -1f) }
    }

    @Test
    fun onlyALitWateredTwinSamplesWaves() {
        val vertex =
            "#version 300 es\nin vec2 a;\nout vec2 uv;\nvoid main() {\n    vec2 rengGroundTileUv = a;\n    uv = rengGroundTileUv;\n}\n"
        val fragment = "#version 300 es\nout vec4 rengGroundColour;\nvoid main() {\n    rengGroundColour = vec4(0.5);\n}\n"
        fun pair(treatment: GroundTreatment): ShaderPair = treatedGroundShaderPair(
            treatment = treatment,
            plain = ShaderPair(vertex, fragment),
            unshadedFragment = fragment,
            geometricNormal = "vec3(0.0, 0.0, 1.0)",
            lightNormal = "vec3(0.0, 0.0, 1.0)",
        )
        val litWater = pair(GroundTreatment.LIT_WATER)
        // ADR 0114: the waves add nothing to the vertex stage; the fragment recovers the tile coordinate from the mask's.
        assertEquals(
            wateredGroundVertexSource(litGroundVertexSource(vertex, "vec3(0.0, 0.0, 1.0)", "vec3(0.0, 0.0, 1.0)", "")),
            litWater.vertexSource,
        )
        assertFalse("rengGroundWaveUv" in litWater.vertexSource)
        assertTrue("(rengGroundWaterUv - $GROUND_WATER_WINDOW_UNIFORM_NAME.yz)" in litWater.fragmentSource)
        assertTrue("uniform sampler2D $GROUND_WAVE_TEXTURE_UNIFORM_NAME;" in litWater.fragmentSource)
        assertTrue("if ($GROUND_WAVE_SPAN_UNIFORM_NAME > 0.0)" in litWater.fragmentSource, "waves sit behind a uniform branch")
        for (treatment in listOf(GroundTreatment.PLAIN, GroundTreatment.LIT, GroundTreatment.WATER)) {
            val pair = pair(treatment)
            assertFalse(GROUND_WAVE_TEXTURE_UNIFORM_NAME in pair.fragmentSource, "$treatment samples no waves")
        }
    }
}
