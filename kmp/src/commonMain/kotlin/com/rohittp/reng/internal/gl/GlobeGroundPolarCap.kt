package com.rohittp.reng.internal.gl

import com.rohittp.reng.ShaderPair
import com.rohittp.reng.internal.projection.MERCATOR_MAXIMUM_LATITUDE_DEGREES
import com.rohittp.reng.internal.projection.isBeyondMercatorLatitude
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/*
 * The globe's polar cap programs (ADR 0104): the cap wedges [globeGroundPolarCapEdges] hangs off every
 * top- and bottom-row tile, drawn through twins of the ordinary globe programs that low-pass the edge row
 * in longitude as the cap closes on the pole, instead of stretching each edge texel into a streak.
 *
 * ## What the twins change, and only for a cap
 *
 * - **Rows are spaced in colatitude, not isometric latitude.** A cap's grid runs from `psi = pi` to
 *   [POLAR_CAP_ISOMETRIC_LATITUDE], so linear rows put almost all of them within a third of a degree of the
 *   pole and leave the first cell a flat chord from 85.05 to 88.3 degrees. The twin re-evaluates every row
 *   but the edge one at a colatitude linear in the grid; the edge row keeps the tile's own evaluation, so
 *   it lands on the same vertices the tile's last row does.
 * - **Terrain tapers to sea level.** The cap's DEM is its edge row stretched toward the pole, so every
 *   wedge reached the pole at its own height: a fan of radii with no single pole. The displacement is
 *   multiplied by `(colatitude / edge colatitude)^2`, which is exactly 1 on the edge row and 0 at the pole,
 *   and the shaded normal is the tapered surface's ([GLOBE_POLAR_CAP_TAPERED_NORMAL_GLSL]).
 * - **Colour is the edge row low-passed in longitude** ([GLOBE_POLAR_CAP_COLOUR_GLSL]), from ADR 0094's
 *   LOD-zero edge strips, by a width that grows with the arc travelled from the edge divided by the
 *   parallel's circumference, until it is the whole strip at the pole.
 *
 * Every ordinary tile keeps drawing through the ordinary programs, so a frame whose caps draw no pixel is
 * the frame it was.
 */

/** The colatitude of Mercator's limit, `2 atan(exp(-pi))`, in radians: 4.9489 degrees of arc. */
internal const val GLOBE_POLAR_CAP_EDGE_COLATITUDE: Double = 0.08637409704956427

/**
 * How many units of longitudinal blur, in ground arc, the cap gains per unit of arc travelled from its edge.
 * At 1 the blur's footprint on the ground is the distance from the edge, so the cap reads as the edge
 * colours softening as they converge rather than as a second texture.
 */
internal const val GLOBE_POLAR_CAP_BLUR_PER_ARC: Double = 1.0

/**
 * Over how many of its own tile's edge texels, in arc from the edge, the cap hands the tile's sharp edge
 * colour over to the smoothed one. The sharp row is continuous with the imagery at the edge itself; after
 * a few texels it would be a streak, so it is gone by then.
 */
internal const val GLOBE_POLAR_CAP_SHARP_FADE_TEXELS: Double = 4.0

/** The texture units the primary and the ADR 0086 target edge strip are bound to; Mercator's own (ADR 0094). */
internal const val GLOBE_POLAR_CAP_STRIP_TEXTURE_UNIT: Int = 3
internal const val GLOBE_POLAR_CAP_BLEND_STRIP_TEXTURE_UNIT: Int = 4

internal const val GLOBE_POLAR_CAP_SHARP_FADE_UNIFORM_NAME: String = "rengGroundCapSharpFade"
internal const val GLOBE_POLAR_CAP_SMOOTHING_UNIFORM_NAME: String = "rengGroundCapSmoothing"

/**
 * The arc, in radians, over which a cap hung from a tile at [lod] hands its sharp edge colour over to the
 * smoothed one: [GLOBE_POLAR_CAP_SHARP_FADE_TEXELS] of that tile's texels along the edge parallel. A
 * provisional tile (ADR 0057) samples [windowScale] of an ancestor, whose texels are that much wider.
 */
internal fun globePolarCapSharpFadeRadians(lod: Int, textureSidePixels: Int, windowScale: Float): Float {
    require(lod >= 0 && textureSidePixels > 0) { "a cap hangs from a real tile" }
    require(windowScale > 0f && windowScale <= 1f) { "a colour window is a part of its texture" }
    val texelsAround = textureSidePixels.toDouble() * windowScale * (1L shl lod).toDouble()
    return (
        GLOBE_POLAR_CAP_SHARP_FADE_TEXELS * 2.0 * PI * sin(GLOBE_POLAR_CAP_EDGE_COLATITUDE) / texelsAround
        ).toFloat()
}

/**
 * The fraction of the DEM's edge-row elevation a globe's polar cap carries at [latitudeDegrees]: 1 within
 * Mercator's limit, `(colatitude / edge colatitude)^2` past it, and 0 at the pole. The CPU's half of the
 * taper the cap's vertex stage applies, so a `GROUND_RELATIVE` placement past the limit stands on the cap
 * the GPU draws.
 */
internal fun globePolarCapElevationTaper(latitudeDegrees: Double): Double {
    if (!isBeyondMercatorLatitude(latitudeDegrees)) return 1.0
    val fraction = ((90.0 - abs(latitudeDegrees)) / (90.0 - MERCATOR_MAXIMUM_LATITUDE_DEGREES)).coerceIn(0.0, 1.0)
    return fraction * fraction
}

private const val MAIN_OPENING: String = "void main() {\n"

private const val DIRECTION_STATEMENT: String =
    "    vec3 direction = vec3(cosineLatitude * cos(longitude), cosineLatitude * sin(longitude), " +
        "sineLatitude);\n"

private const val RADIAL_STATEMENT: String =
    "    float radial = 1.0 + rengGroundElevationMetres(rengGlobeGroundGrid) * " +
        "rengGlobeGroundRadialPerMetre;\n"

private const val NORMAL_STATEMENT: String =
    "    rengGroundNormalEnu = rengGroundEnuNormal(rengGlobeGroundGrid, cosineLatitude);\n"

private const val PRIMARY_SAMPLE: String = "texture(rengGroundTexture, rengGroundUv)"
private const val TARGET_SAMPLE: String = "texture(rengGroundBlendTexture, rengGroundBlendUv)"

private const val EARTH_RADIUS_METRES_GLSL: String = "6378137.0"
private const val EDGE_COLATITUDE_GLSL: String = "0.08637409704956427"

/**
 * Written after the vertex stage's `direction`: decides which pole this cap closes, re-evaluates a
 * non-edge row at a colatitude linear in the grid, and hands the fragment stage the direction.
 *
 * The edge row is the one whose fraction is exactly `1.0` -- `grid.y` is exactly `1` on the north cap's
 * last row and exactly `0` on the south cap's first, and `1.0 - 0.0` is exact -- so it keeps the vertex
 * the tile's own last row computed, bit for bit, from the same `psi`.
 */
private val CAP_ROWS_GLSL: String =
    "    bool rengGroundCapNorth = rengGlobeGroundTileEdges.z > 0.0;\n" +
        "    float rengGroundCapFraction = rengGroundCapNorth ? rengGlobeGroundGrid.y : " +
        "1.0 - rengGlobeGroundGrid.y;\n" +
        "    if (rengGroundCapFraction < 1.0) {\n" +
        "        float rengGroundCapColatitude = $EDGE_COLATITUDE_GLSL * rengGroundCapFraction;\n" +
        "        cosineLatitude = sin(rengGroundCapColatitude);\n" +
        "        sineLatitude = rengGroundCapNorth ? cos(rengGroundCapColatitude) : " +
        "-cos(rengGroundCapColatitude);\n" +
        "        direction = vec3(cosineLatitude * cos(longitude), cosineLatitude * sin(longitude), " +
        "sineLatitude);\n" +
        "    }\n" +
        "    rengGroundCapDirection = direction;\n"

/**
 * The tapered surface's ENU normal. East: the taper times the edge row's own slope, which
 * [GROUND_NORMAL_SOURCE] already divides by the parallel's length, so `taper / cos(latitude)` falls to
 * zero at the pole instead of growing without bound. North: the taper's own rise, `2 f E / (edge arc R)`,
 * downhill toward the pole wherever the edge stands above sea level.
 */
internal val GLOBE_POLAR_CAP_TAPERED_NORMAL_GLSL: String =
    "vec3 rengGroundCapTaperedNormal(vec3 normal, float fraction, float metres, bool north) {\n" +
        "    vec2 slope = normal.xy / normal.z * (fraction * fraction);\n" +
        "    float rise = 2.0 * fraction * metres / ($EDGE_COLATITUDE_GLSL * $EARTH_RADIUS_METRES_GLSL);\n" +
        "    slope.y += north ? rise : -rise;\n" +
        "    return normalize(vec3(slope, 1.0));\n" +
        "}\n"

/**
 * [source], an ordinary globe ground vertex stage, as its polar cap twin. Applied before any ADR 0097 or
 * 0098 rewrite, which then reads the re-evaluated `direction`, `sineLatitude` and `cosineLatitude`.
 */
internal fun polarCapGlobeGroundVertexSource(source: String): String {
    requireOnce(source, MAIN_OPENING, "a globe ground vertex stage has one main")
    requireOnce(source, DIRECTION_STATEMENT, "a globe ground vertex stage builds its direction once")
    val terrain = source.contains(RADIAL_STATEMENT)
    val shaded = source.contains(NORMAL_STATEMENT)
    require(!shaded || terrain) { "only a displacing globe ground stage derives a terrain normal" }
    val declarations = "out vec3 rengGroundCapDirection;\n" +
        (if (shaded) GLOBE_POLAR_CAP_TAPERED_NORMAL_GLSL else "")
    var rewritten = source
        .replace(MAIN_OPENING, declarations + MAIN_OPENING)
        .replace(DIRECTION_STATEMENT, DIRECTION_STATEMENT + CAP_ROWS_GLSL)
    if (terrain) {
        rewritten = rewritten.replace(
            RADIAL_STATEMENT,
            "    float rengGroundCapMetres = rengGroundElevationMetres(rengGlobeGroundGrid) * " +
                "(rengGroundCapFraction * rengGroundCapFraction);\n" +
                "    float radial = 1.0 + rengGroundCapMetres * rengGlobeGroundRadialPerMetre;\n",
        )
    }
    if (shaded) {
        rewritten = rewritten.replace(
            NORMAL_STATEMENT,
            NORMAL_STATEMENT +
                "    rengGroundNormalEnu = rengGroundCapTaperedNormal(rengGroundNormalEnu, " +
                "rengGroundCapFraction, rengGroundElevationMetres(rengGlobeGroundGrid), rengGroundCapNorth);\n",
        )
    }
    return rewritten
}

/**
 * A cap fragment's colour from its tile's sharp edge texel and an edge strip: the strip's edge rows
 * low-passed in longitude by a width that is the arc travelled from the edge over the parallel's own
 * circumference, so the footprint on the ground grows with the distance from the edge and the width
 * reaches the whole strip -- its mean -- before the pole.
 *
 * `textureLod` at `v` on the strip's own edge row (0 north, 1 south, clamped) reads, at level `k`, the
 * mean of the `2^k` outermost rows of LOD zero; from level 3 on that is ADR 0094's whole band, and the
 * top level is the band's mean. The five-tap tent is ADR 0094's. The sharp texel is handed over to the
 * smoothed colour within `rengGroundCapSharpFade` of the edge, so at the edge itself the cap is exactly
 * the imagery it continues. With `rengGroundCapSmoothing` zero -- no strip resolved this frame -- the
 * cap is the collapsed edge it was before ADR 0104.
 */
internal val GLOBE_POLAR_CAP_COLOUR_GLSL: String =
    "uniform sampler2D $GROUND_WORLD_STRIP_UNIFORM_NAME;\n" +
        "uniform float $GROUND_WORLD_STRIP_SIDE_UNIFORM_NAME;\n" +
        "uniform float $GLOBE_POLAR_CAP_SHARP_FADE_UNIFORM_NAME;\n" +
        "uniform int $GLOBE_POLAR_CAP_SMOOTHING_UNIFORM_NAME;\n" +
        "in vec3 rengGroundCapDirection;\n" +
        "vec4 rengGroundCapColour(vec4 sharp, sampler2D strip, float side) {\n" +
        "    if ($GLOBE_POLAR_CAP_SMOOTHING_UNIFORM_NAME == 0) return sharp;\n" +
        "    vec3 d = rengGroundCapDirection;\n" +
        "    float ring = length(d.xy);\n" +
        "    float colatitude = atan(ring, abs(d.z));\n" +
        "    float arc = max($EDGE_COLATITUDE_GLSL - colatitude, 0.0);\n" +
        "    float width = min(1.0, ${glslFloat(GLOBE_POLAR_CAP_BLUR_PER_ARC / (2.0 * PI))} * arc / " +
        "max(sin(colatitude), 1.0e-20));\n" +
        "    float level = clamp(log2(max(width * side, 1.0)), 0.0, log2(side));\n" +
        "    float v = d.z > 0.0 ? 0.0 : 1.0;\n" +
        "    float u = ring > 0.0 ? atan(d.y, d.x) * ${glslFloat(1.0 / (2.0 * PI))} + 0.5 : 0.0;\n" +
        "    float spacing = width / float($CAP_BLUR_TAPS);\n" +
        "    vec4 sum = textureLod(strip, vec2(u - 2.0 * spacing, v), level);\n" +
        "    sum += 2.0 * textureLod(strip, vec2(u - spacing, v), level);\n" +
        "    sum += 3.0 * textureLod(strip, vec2(u, v), level);\n" +
        "    sum += 2.0 * textureLod(strip, vec2(u + spacing, v), level);\n" +
        "    sum += textureLod(strip, vec2(u + 2.0 * spacing, v), level);\n" +
        "    return mix(sharp, sum / 9.0, smoothstep(0.0, $GLOBE_POLAR_CAP_SHARP_FADE_UNIFORM_NAME, arc));\n" +
        "}\n"

/** ADR 0086's target-style half: its own strip when one resolved, else its sharp edge as before. */
internal val GLOBE_POLAR_CAP_BLEND_COLOUR_GLSL: String =
    "uniform sampler2D $GROUND_BLEND_WORLD_STRIP_UNIFORM_NAME;\n" +
        "uniform float $GROUND_BLEND_WORLD_STRIP_SIDE_UNIFORM_NAME;\n" +
        "uniform int $GROUND_BLEND_WORLD_AVAILABLE_UNIFORM_NAME;\n" +
        "vec4 rengGroundCapBlendColour(vec4 sharp) {\n" +
        "    if ($GROUND_BLEND_WORLD_AVAILABLE_UNIFORM_NAME == 0) return sharp;\n" +
        "    return rengGroundCapColour(sharp, $GROUND_BLEND_WORLD_STRIP_UNIFORM_NAME, " +
        "$GROUND_BLEND_WORLD_STRIP_SIDE_UNIFORM_NAME);\n" +
        "}\n"

/**
 * [source], an ordinary globe ground fragment stage, as its polar cap twin: every sample of the tile
 * texture -- and of the ADR 0086 target's, when [source] is mixed -- passes through the cap colour, and
 * nothing after it changes, so terrain shading, ADR 0097's light and ADR 0098's water apply to the cap's
 * colour exactly as they apply to a tile's.
 */
internal fun polarCapGlobeGroundFragmentSource(source: String): String {
    requireOnce(source, MAIN_OPENING, "a globe ground fragment stage has one main")
    require(source.contains(PRIMARY_SAMPLE)) { "a globe ground fragment stage samples its tile" }
    val mixed = source.contains(TARGET_SAMPLE)
    val declarations = GLOBE_POLAR_CAP_COLOUR_GLSL + (if (mixed) GLOBE_POLAR_CAP_BLEND_COLOUR_GLSL else "")
    var rewritten = source.replace(
        PRIMARY_SAMPLE,
        "rengGroundCapColour($PRIMARY_SAMPLE, $GROUND_WORLD_STRIP_UNIFORM_NAME, " +
            "$GROUND_WORLD_STRIP_SIDE_UNIFORM_NAME)",
    )
    if (mixed) rewritten = rewritten.replace(TARGET_SAMPLE, "rengGroundCapBlendColour($TARGET_SAMPLE)")
    return rewritten.replace(MAIN_OPENING, declarations + MAIN_OPENING)
}

/** [pair]'s polar cap twin when [polarCap], else [pair] itself. */
internal fun polarCapGlobeGroundShaderPair(pair: ShaderPair, polarCap: Boolean): ShaderPair =
    if (!polarCap) {
        pair
    } else {
        ShaderPair(
            vertexSource = polarCapGlobeGroundVertexSource(pair.vertexSource),
            fragmentSource = polarCapGlobeGroundFragmentSource(pair.fragmentSource),
        )
    }

/** [source] as its polar cap twin's fragment stage when [polarCap]. */
internal fun polarCapGlobeGroundFragment(source: String, polarCap: Boolean): String =
    if (polarCap) polarCapGlobeGroundFragmentSource(source) else source

/** Where a cap program reads its strips; every value is `-1` in an ordinary program. */
internal class GlobeGroundCapUniformLocations(
    val strip: Int,
    val stripSide: Int,
    val sharpFade: Int,
    val smoothing: Int,
    val blendStrip: Int,
    val blendStripSide: Int,
    val blendAvailable: Int,
)

internal fun resolveGlobeGroundCapUniforms(binding: GlBinding, program: Int): GlobeGroundCapUniformLocations =
    GlobeGroundCapUniformLocations(
        strip = binding.getUniformLocation(program, GROUND_WORLD_STRIP_UNIFORM_NAME),
        stripSide = binding.getUniformLocation(program, GROUND_WORLD_STRIP_SIDE_UNIFORM_NAME),
        sharpFade = binding.getUniformLocation(program, GLOBE_POLAR_CAP_SHARP_FADE_UNIFORM_NAME),
        smoothing = binding.getUniformLocation(program, GLOBE_POLAR_CAP_SMOOTHING_UNIFORM_NAME),
        blendStrip = binding.getUniformLocation(program, GROUND_BLEND_WORLD_STRIP_UNIFORM_NAME),
        blendStripSide = binding.getUniformLocation(program, GROUND_BLEND_WORLD_STRIP_SIDE_UNIFORM_NAME),
        blendAvailable = binding.getUniformLocation(program, GROUND_BLEND_WORLD_AVAILABLE_UNIFORM_NAME),
    )

/**
 * One cap's edge strips (ADR 0094's, for the pole it closes) and how it fades its sharp edge, or the
 * absence of strips: a cap drawn with none is the collapsed edge it was before ADR 0104, and keeps the
 * tapered terrain, so the ground is one shape whether or not the strips resolved.
 */
internal class GlobePolarCapStrips(
    val strip: Int,
    val stripSidePixels: Float,
    val blendStrip: Int?,
    val blendStripSidePixels: Float,
    val sharpFadeRadians: Float,
) {
    init {
        require(stripSidePixels > 0f && blendStripSidePixels > 0f) { "an edge strip has a positive side" }
        require(sharpFadeRadians > 0f && sharpFadeRadians.isFinite()) { "a cap fades its sharp edge over an arc" }
    }
}

private fun requireOnce(source: String, text: String, message: String) {
    val first = source.indexOf(text)
    require(first >= 0 && first == source.lastIndexOf(text)) { message }
}

private fun glslFloat(value: Double): String {
    val text = value.toString()
    require(!text.contains('E') && !text.contains('e')) { "a GLSL literal here is written positionally" }
    return if (text.contains('.')) text else "$text.0"
}
