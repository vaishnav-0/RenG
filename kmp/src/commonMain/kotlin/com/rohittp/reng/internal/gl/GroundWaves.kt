package com.rohittp.reng.internal.gl

import com.rohittp.reng.WaterWaves
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * ADR 0113's rippled water: a tileable slope texture generated once, sampled twice in Web Mercator space, and the
 * GLSL that tilts the glint's normal by it.
 */

internal const val GROUND_WAVE_TEXTURE_UNIFORM_NAME: String = "rengGroundWaves"

/** Per tile: the two layers' texture-space origins at the tile's north-west corner, `(a.x, a.y, b.x, b.y)`. */
internal const val GROUND_WAVE_TILE_UNIFORM_NAME: String = "rengGroundWaveTile"

/** Per tile: layer A's texture repeats across the tile; `0` draws no waves (a polar cap, a frame without them). */
internal const val GROUND_WAVE_SPAN_UNIFORM_NAME: String = "rengGroundWaveSpan"

/** Per frame: the slope scale `strength * SLOPE_ENCODING_MAX / sqrt(1 + B_WEIGHT^2)`. */
internal const val GROUND_WAVE_STRENGTH_UNIFORM_NAME: String = "rengGroundWaveStrength"

/** The watered vertex stage's plain tile coordinate, written only in a lit watered twin. */
internal const val GROUND_WAVE_UV_VARYING_NAME: String = "rengGroundWaveUv"

/**
 * The texture unit the wave texture is bound to: the first past the water mask's (7), inside the sixteen fragment
 * units GLES 3.0 guarantees. Captured and restored like every other unit (ADR 0055).
 */
internal const val GROUND_WAVE_TEXTURE_UNIT: Int = 8

/** The texture's side in texels. 256 RGBA8 texels with a full mip chain is 341 KiB, allocated once. */
internal const val WAVE_TEXTURE_SIDE: Int = 256

/** The longest wave in the texture repeats this many times across it, so one repeat is this many wavelengths. */
internal const val WAVE_TEXTURE_WAVELENGTHS: Int = 4

/** The shortest wave is this many times shorter than the longest: wavenumbers 4 to 64 of the 256-texel tile. */
private const val WAVE_BAND_OCTAVE_RATIO: Int = 16

/** Per-mode height amplitude falls as `k^-WAVE_SPECTRUM_EXPONENT`: slopes fall as `k^-(exponent - 1)`. */
private const val WAVE_SPECTRUM_EXPONENT: Double = 2.2

/** Slopes are stored as `s / SLOPE_ENCODING_MAX` in `-1..1`; the field is normalised to unit RMS slope first. */
internal const val WAVE_SLOPE_ENCODING_MAX: Double = 3.0

/** Layer B's weight against layer A; B is `sqrt(5)` times finer and turned by `atan(1/2)`. */
internal const val WAVE_LAYER_B_WEIGHT: Double = 0.7

/** Layer B drifts this fraction of the consumer's speed (shorter waves are slower). */
private const val WAVE_LAYER_B_SPEED: Double = 0.8

/** The Web Mercator world's width at the equator, metres. */
private const val WAVE_WORLD_METRES: Double = 40_075_016.685578488

/** The fixed seed: the texture is part of the picture, so it never changes between runs or platforms. */
private const val WAVE_SEED: Long = 0x5EA5_1DE5L

/**
 * The wave sampling GLSL, declared in a lit watered fragment stage ahead of `rengGroundLit`.
 *
 * `rengGroundWaved` returns the glint's `(strength, shininess)` and writes the rippled normal. Layer A is read at
 * `tile.xy + uv * span`; layer B at `tile.zw + M (uv * span)` with `M = [[2, -1], [1, 2]]`, whose slope is carried
 * back to A's axes by `M^T / sqrt(5)`. Both reads are trilinear and sit in uniform control flow (the caller's
 * branch is on a uniform), so the implicit derivatives a mipmapped `texture` needs are defined on GLES 3.0.
 *
 * The texture's blue channel is `|s|^2` (encoded), mip-averaged with the slopes: `b - |rg|^2` is the slope
 * variance the mip level averaged away. It widens the glint's Phong lobe, `R` deviating twice as far as `N`:
 * `roughness = 2 / (shininess + 2) + 4 k^2 variance`, `shininess' = 2 / roughness - 2`, and the peak scales by
 * `(shininess' + 2) / (shininess + 2)` so a widened lobe spreads the same light rather than adding more.
 */
internal val GROUND_WAVES_GLSL: String =
    "uniform vec3 $GROUND_LIGHT_GLINT_UNIFORM_NAME;\n" +
        "uniform vec3 $GROUND_WAVE_POLE_UNIFORM_NAME;\n" +
        "uniform sampler2D $GROUND_WAVE_TEXTURE_UNIFORM_NAME;\n" +
        "uniform vec4 $GROUND_WAVE_TILE_UNIFORM_NAME;\n" +
        "uniform float $GROUND_WAVE_SPAN_UNIFORM_NAME;\n" +
        "uniform float $GROUND_WAVE_STRENGTH_UNIFORM_NAME;\n" +
        "in vec2 $GROUND_WAVE_UV_VARYING_NAME;\n" +
        "vec2 rengGroundWaved(vec3 normal, float water, vec2 terms, out vec3 rippled) {\n" +
        "    vec2 base = $GROUND_WAVE_UV_VARYING_NAME * $GROUND_WAVE_SPAN_UNIFORM_NAME;\n" +
        "    vec4 a = texture($GROUND_WAVE_TEXTURE_UNIFORM_NAME, $GROUND_WAVE_TILE_UNIFORM_NAME.xy + base);\n" +
        "    vec4 b = texture($GROUND_WAVE_TEXTURE_UNIFORM_NAME, $GROUND_WAVE_TILE_UNIFORM_NAME.zw + " +
        "vec2(2.0 * base.x - base.y, base.x + 2.0 * base.y));\n" +
        "    vec2 sa = a.rg * 2.0 - 1.0;\n" +
        "    vec2 sb = b.rg * 2.0 - 1.0;\n" +
        "    vec2 slope = sa + ${glslFloat(WAVE_LAYER_B_WEIGHT / sqrt(5.0))} * " +
        "vec2(2.0 * sb.x + sb.y, 2.0 * sb.y - sb.x);\n" +
        "    float variance = max(a.b - dot(sa, sa), 0.0) + " +
        "${glslFloat(WAVE_LAYER_B_WEIGHT * WAVE_LAYER_B_WEIGHT)} * max(b.b - dot(sb, sb), 0.0);\n" +
        "    float k = $GROUND_WAVE_STRENGTH_UNIFORM_NAME * water;\n" +
        "    vec3 eastRaw = cross($GROUND_WAVE_POLE_UNIFORM_NAME, normal);\n" +
        "    vec3 east = eastRaw * inversesqrt(max(dot(eastRaw, eastRaw), 1e-8));\n" +
        "    vec3 north = cross(normal, east);\n" +
        "    rippled = normalize(normal - k * (slope.x * east - slope.y * north));\n" +
        "    float roughness = 2.0 / (terms.y + 2.0) + 4.0 * k * k * variance;\n" +
        "    float widened = max(2.0 / roughness - 2.0, 0.5);\n" +
        "    return vec2(terms.x * (widened + 2.0) / (terms.y + 2.0), widened);\n" +
        "}\n"

private fun glslFloat(value: Double): String {
    val text = ((value * 1e7).roundToLong() / 1e7).toString()
    return if ('.' in text || 'e' in text || 'E' in text) text else "$text.0"
}

/**
 * The wave texture's texels, RGBA8, row-major from `v = 0`: red and green the slope `(dh/du, dh/dv)` encoded as
 * `0.5 + 0.5 s / SLOPE_ENCODING_MAX`, blue `|s|^2 / SLOPE_ENCODING_MAX^2`, alpha opaque.
 *
 * The surface is a band-limited Gaussian random field: every wavenumber `4 <= |k| <= 64` (cycles per tile) gets a
 * Gaussian complex amplitude `~ |k|^-2.2`, from a fixed-seed generator, and the slopes are the real parts of the
 * inverse transforms of `2 pi i k_x H` and `2 pi i k_y H`. Integer wavenumbers make it tile exactly. The field is
 * then normalised to unit RMS slope (both components together), so a wave's `strength` is its RMS slope.
 */
internal fun waveSlopeTexels(side: Int = WAVE_TEXTURE_SIDE): ByteArray {
    require(side > 0 && side and (side - 1) == 0) { "the wave texture's side is a power of two" }
    val n = side * side
    val xRe = DoubleArray(n)
    val xIm = DoubleArray(n)
    val yRe = DoubleArray(n)
    val yIm = DoubleArray(n)
    val random = WaveRandom(WAVE_SEED)
    val lowest = WAVE_TEXTURE_WAVELENGTHS.toDouble()
    val highest = lowest * WAVE_BAND_OCTAVE_RATIO
    for (row in 0 until side) {
        val ky = if (row < side / 2) row else row - side
        for (column in 0 until side) {
            val kx = if (column < side / 2) column else column - side
            // Draw for every mode, so the sequence and therefore the field do not depend on the band.
            val gRe = random.gaussian()
            val gIm = random.gaussian()
            val k = sqrt((kx * kx + ky * ky).toDouble())
            if (k < lowest || k > highest) continue
            val amplitude = k.pow(-WAVE_SPECTRUM_EXPONENT)
            val hRe = gRe * amplitude
            val hIm = gIm * amplitude
            val index = row * side + column
            // i * 2 pi k * H = 2 pi k * (-hIm + i hRe)
            xRe[index] = -2.0 * PI * kx * hIm
            xIm[index] = 2.0 * PI * kx * hRe
            yRe[index] = -2.0 * PI * ky * hIm
            yIm[index] = 2.0 * PI * ky * hRe
        }
    }
    inverseFourier2d(xRe, xIm, side)
    inverseFourier2d(yRe, yIm, side)
    var sumSquares = 0.0
    for (i in 0 until n) sumSquares += xRe[i] * xRe[i] + yRe[i] * yRe[i]
    val scale = 1.0 / sqrt(sumSquares / n)
    val texels = ByteArray(n * 4)
    for (i in 0 until n) {
        val sx = (xRe[i] * scale).coerceIn(-WAVE_SLOPE_ENCODING_MAX, WAVE_SLOPE_ENCODING_MAX)
        val sy = (yRe[i] * scale).coerceIn(-WAVE_SLOPE_ENCODING_MAX, WAVE_SLOPE_ENCODING_MAX)
        val maxSquared = WAVE_SLOPE_ENCODING_MAX * WAVE_SLOPE_ENCODING_MAX
        texels[i * 4] = unorm8(0.5 + 0.5 * sx / WAVE_SLOPE_ENCODING_MAX)
        texels[i * 4 + 1] = unorm8(0.5 + 0.5 * sy / WAVE_SLOPE_ENCODING_MAX)
        texels[i * 4 + 2] = unorm8((sx * sx + sy * sy) / maxSquared)
        texels[i * 4 + 3] = 0xFF.toByte()
    }
    return texels
}

private fun unorm8(value: Double): Byte = (value.coerceIn(0.0, 1.0) * 255.0).roundToInt().toByte()

/** An in-place 2D inverse DFT (unnormalised) by rows, then columns, through [inverseFourier1d]. */
private fun inverseFourier2d(re: DoubleArray, im: DoubleArray, side: Int) {
    val rowRe = DoubleArray(side)
    val rowIm = DoubleArray(side)
    for (row in 0 until side) {
        for (c in 0 until side) {
            rowRe[c] = re[row * side + c]
            rowIm[c] = im[row * side + c]
        }
        inverseFourier1d(rowRe, rowIm)
        for (c in 0 until side) {
            re[row * side + c] = rowRe[c]
            im[row * side + c] = rowIm[c]
        }
    }
    for (column in 0 until side) {
        for (r in 0 until side) {
            rowRe[r] = re[r * side + column]
            rowIm[r] = im[r * side + column]
        }
        inverseFourier1d(rowRe, rowIm)
        for (r in 0 until side) {
            re[r * side + column] = rowRe[r]
            im[r * side + column] = rowIm[r]
        }
    }
}

/** Iterative radix-2 inverse FFT, `x[n] = sum X[k] e^{+2 pi i k n / N}`, unnormalised. */
private fun inverseFourier1d(re: DoubleArray, im: DoubleArray) {
    val n = re.size
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) {
            j = j xor bit
            bit = bit shr 1
        }
        j = j xor bit
        if (i < j) {
            val tr = re[i]; re[i] = re[j]; re[j] = tr
            val ti = im[i]; im[i] = im[j]; im[j] = ti
        }
    }
    var length = 2
    while (length <= n) {
        val angle = 2.0 * PI / length
        val wRe = cos(angle)
        val wIm = sin(angle)
        var start = 0
        while (start < n) {
            var uRe = 1.0
            var uIm = 0.0
            for (k in 0 until length / 2) {
                val a = start + k
                val b = a + length / 2
                val vRe = re[b] * uRe - im[b] * uIm
                val vIm = re[b] * uIm + im[b] * uRe
                re[b] = re[a] - vRe
                im[b] = im[a] - vIm
                re[a] += vRe
                im[a] += vIm
                val nextRe = uRe * wRe - uIm * wIm
                uIm = uRe * wIm + uIm * wRe
                uRe = nextRe
            }
            start += length
        }
        length = length shl 1
    }
}

/** A 64-bit linear congruential generator (Knuth's MMIX constants) with Box-Muller Gaussians: exact on every platform. */
private class WaveRandom(seed: Long) {
    private var state: Long = seed

    private fun uniform(): Double {
        state = state * 6364136223846793005L + 1442695040888963407L
        // The top 53 bits, in (0, 1].
        return ((state ushr 11).toDouble() + 1.0) / 9007199254740992.0
    }

    fun gaussian(): Double {
        val u = uniform()
        val v = uniform()
        return sqrt(-2.0 * ln(u)) * cos(2.0 * PI * v)
    }
}

/**
 * Uploads [waveSlopeTexels] as a mipmapped, repeating `GL_RGBA8` texture and returns its name. Trilinear filtering
 * is what keeps a wave smaller than a pixel from aliasing: the mip chain averages it, and ADR 0113's variance term
 * turns what was averaged into a wider glint.
 */
internal fun uploadWaveTexture(binding: GlBinding): Int {
    val names = IntArray(1)
    binding.genTextures(1, names)
    val texture = names[0]
    binding.activeTexture(GL_TEXTURE0 + GROUND_WAVE_TEXTURE_UNIT)
    binding.bindTexture(GL_TEXTURE_2D, texture)
    binding.texImage2D(
        target = GL_TEXTURE_2D,
        level = 0,
        internalFormat = GL_RGBA8,
        width = WAVE_TEXTURE_SIDE,
        height = WAVE_TEXTURE_SIDE,
        border = 0,
        format = GL_RGBA,
        type = GL_UNSIGNED_BYTE,
        pixels = waveSlopeTexels(),
    )
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT)
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT)
    binding.generateMipmap(GL_TEXTURE_2D)
    binding.activeTexture(GL_TEXTURE0)
    return texture
}

/** Which Web Mercator tile a ground draw covers, for its wave origin; a polar cap has none. */
internal class GroundWaveAddress(val lod: Int, val canonicalX: Int, val tileY: Int)

/**
 * One frame's waves resolved: the texture, the GLSL slope scale, and the texture repeats across the world (a whole
 * number, so the field is continuous across the antimeridian) with each layer's drift, in repeats.
 */
internal class GroundWaveFrame(
    val texture: Int,
    val strength: Float,
    val repeatsPerWorld: Double,
    val driftA: DoubleArray,
    val driftB: DoubleArray,
) {
    /** `(a.x, a.y, b.x, b.y)` at [address]'s north-west corner, each in `0..1`, and the tile's span in repeats. */
    fun tileOf(address: GroundWaveAddress): FloatArray {
        val tiles = (1L shl address.lod).toDouble()
        val x = address.canonicalX / tiles * repeatsPerWorld
        val y = address.tileY / tiles * repeatsPerWorld
        return floatArrayOf(
            fraction(x + driftA[0]),
            fraction(y + driftA[1]),
            fraction(2.0 * x - y + driftB[0]),
            fraction(x + 2.0 * y + driftB[1]),
            (repeatsPerWorld / tiles).toFloat(),
        )
    }

    internal companion object {
        /** [waves] resolved against the wave [texture], or `null` when they would draw nothing. */
        fun of(waves: WaterWaves?, texture: Int): GroundWaveFrame? {
            if (waves == null || waves.strength <= 0f) return null
            val repeatMetres = waves.wavelengthMetres.toDouble() * WAVE_TEXTURE_WAVELENGTHS
            val repeats = max(1.0, (WAVE_WORLD_METRES / repeatMetres).roundToLong().toDouble())
            // Drift in repeats: metres travelled over the repeat's true length (a whole number per world).
            val travelled = waves.speedMetresPerSecond.toDouble() * waves.timeSeconds * repeats / WAVE_WORLD_METRES
            val a = doubleArrayOf(travelled * DRIFT_A_X, travelled * DRIFT_A_Y)
            val bx = travelled * WAVE_LAYER_B_SPEED * DRIFT_B_X
            val by = travelled * WAVE_LAYER_B_SPEED * DRIFT_B_Y
            // Layer B's coordinates are M = [[2, -1], [1, 2]] times A's, so its drift is too.
            val b = doubleArrayOf(2.0 * bx - by, bx + 2.0 * by)
            val strength = waves.strength * WAVE_SLOPE_ENCODING_MAX / sqrt(1.0 + WAVE_LAYER_B_WEIGHT * WAVE_LAYER_B_WEIGHT)
            return GroundWaveFrame(texture, strength.toFloat(), repeats, a, b)
        }

        // Layer A drifts 20 degrees north of east, layer B 120 degrees from it (tile v points south).
        private val DRIFT_A_X = cos(PI / 9.0)
        private val DRIFT_A_Y = -sin(PI / 9.0)
        private val DRIFT_B_X = cos(PI / 9.0 + 2.0 * PI / 3.0)
        private val DRIFT_B_Y = -sin(PI / 9.0 + 2.0 * PI / 3.0)
    }
}

private fun fraction(value: Double): Float = (value - floor(value)).toFloat().let { if (it >= 1f) 0f else it }
