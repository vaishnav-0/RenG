package com.rohittp.reng.internal.gl

import com.rohittp.reng.ShaderPair
import com.rohittp.reng.WaterTreatment

/**
 * Which twin of a ground program a frame draws through (ADR 0097, ADR 0098).
 *
 * [PLAIN] is the program every frame drew before either ADR: no lighting and no water mask. The other
 * three are derived from its source by fixed rewrites ([treatedGroundShaderPair]) and compiled on the
 * first frame that needs each, so a renderer that never lights or masks its ground compiles nothing
 * new and draws its old programs byte for byte.
 */
internal enum class GroundTreatment(val lit: Boolean, val water: Boolean) {
    PLAIN(lit = false, water = false),
    LIT(lit = true, water = false),
    WATER(lit = false, water = true),
    LIT_WATER(lit = true, water = true),
    ;

    internal companion object {
        fun of(lit: Boolean, water: Boolean): GroundTreatment = when {
            lit && water -> LIT_WATER
            lit -> LIT
            water -> WATER
            else -> PLAIN
        }
    }
}

internal const val GROUND_WATER_MASK_UNIFORM_NAME: String = "rengGroundWaterMask"
internal const val GROUND_WATER_WINDOW_UNIFORM_NAME: String = "rengGroundWaterWindow"
internal const val GROUND_WATER_PRESENT_UNIFORM_NAME: String = "rengGroundWaterPresent"
internal const val GROUND_WATER_TINT_UNIFORM_NAME: String = "rengGroundWaterTint"

/** ADR 0107's `(red, green, blue, depthMetres)` of the shallow colour; a depth of `0` is no shallows. */
internal const val GROUND_WATER_SHALLOWS_UNIFORM_NAME: String = "rengGroundWaterShallows"

/**
 * ADR 0114's bathymetry ramp: four `(red, green, blue, depthMetres)` stops in increasing depth, a short ramp padded
 * with copies of its last stop. Read only where [GROUND_WATER_BATHYMETRY_COUNT_UNIFORM_NAME] is above `0`.
 */
internal const val GROUND_WATER_BATHYMETRY_UNIFORM_NAME: String = "rengGroundWaterBathymetry"

/** ADR 0114: how many of the ramp's stops are real; `0` is no ramp, and the shader skips it on that uniform. */
internal const val GROUND_WATER_BATHYMETRY_COUNT_UNIFORM_NAME: String = "rengGroundWaterBathymetryCount"

/** ADR 0107's detail: how much of the imagery's `2Y` modulates the tint, `1` being ADR 0098's formula. */
internal const val GROUND_WATER_DETAIL_UNIFORM_NAME: String = "rengGroundWaterDetail"

/**
 * ADR 0112's DEM coordinate: the point's place in its DEM source tile's normalized `(u, v)`, written only by a
 * displacing vertex stage and read per fragment for ADR 0107's depth. (ADR 0107 carried the depth itself here.)
 */
internal const val GROUND_WATER_DEPTH_VARYING_NAME: String = "rengGroundWaterDemSource"

/**
 * The texture unit a water mask is bound to, on both grounds. Past every unit either ground already
 * uses (the Mercator ground's six world strips and blend targets end at 6, the globe's at 2) and well
 * inside the sixteen fragment texture units GLES 3.0 and GL 3.3 both guarantee, so a mask, an ADR 0086
 * blend, a DEM and the world strips can all be bound in one draw. Touching it is captured and restored
 * like any other unit ([TextureUnitCapture], ADR 0055).
 */
internal const val GROUND_WATER_TEXTURE_UNIT: Int = 7

private const val MAIN_OPENING: String = "void main() {\n"

/** How [GROUND_ELEVATION_SOURCE] opens its function: the mark of a displacing vertex stage. */
internal const val GROUND_ELEVATION_FUNCTION_DECLARATION: String = "float rengGroundElevationMetres(vec2 grid) {"

/**
 * ADR 0112's DEM coordinate, declared in a displacing watered vertex stage after [GROUND_ELEVATION_SOURCE]'s
 * uniforms: the grid point mapped into its DEM source tile through the same window [GROUND_ELEVATION_SOURCE]
 * maps it through, **not** snapped to a texel. It is affine in the grid, so interpolating it across a cell is
 * exact, and the fragment stage reads the depth there ([GROUND_WATER_DEPTH_FRAGMENT_GLSL]).
 *
 * ADR 0107 read the depth here, per vertex, from the one texel containing the vertex. That is a point sample:
 * where a cell is narrower than a texel (an overzoomed or coarse DEM) the depth is a texel's value held across
 * the cells inside it and stepping at its edge, and where a cell is wider (64 cells over a 256-texel tile, the
 * production case) it keeps one texel in four and aliases the rest. Through the shallows' smoothstep either
 * error draws as a blocky, ragged shelf edge.
 */
internal const val GROUND_WATER_DEPTH_VERTEX_GLSL: String =
    "out vec2 $GROUND_WATER_DEPTH_VARYING_NAME;\n" +
        "vec2 rengGroundWaterDemSourceOf(vec2 grid) {\n" +
        "    return vec2(\n" +
        "        mix(rengGroundDemWindow.x, rengGroundDemWindow.y, grid.x),\n" +
        "        mix(rengGroundDemWindow.z, rengGroundDemWindow.w, grid.y));\n" +
        "}\n"

/**
 * ADR 0112's depth, per fragment: metres below sea level, decoded from the four padded DEM texels around the
 * fragment's [GROUND_WATER_DEPTH_VARYING_NAME] and interpolated bilinearly between their centres -- **after**
 * decoding, because a filtered tap across a packed channel decodes the elevation of nothing, and **before**
 * `rengGroundDemFloor` and the exaggeration, as ADR 0107 rules. The decode is [GROUND_ELEVATION_SOURCE]'s own
 * `dot(channels, decode.xyz) + decode.w`.
 *
 * Interior texel `k` covers source `[k, k + 1) / interior` and sits at padded index `k + 1`, so the texel pair
 * around a source point starts at `floor(source * interior - 0.5) + 1`, which runs from `0` (the west ring) to
 * `interior` -- its partner at `interior + 1` is the east ring -- for every source point in `0..1`. Both rings
 * are the neighbours' own edge texels ([padDemTexture]), so the depth is continuous across a tile edge.
 *
 * The DEM uniforms are redeclared here, in the fragment stage, with the vertex stage's types and precision, as
 * GLSL requires of a uniform both stages share.
 */
internal const val GROUND_WATER_DEPTH_FRAGMENT_GLSL: String =
    "uniform highp sampler2D rengGroundDem;\n" +
        "uniform highp vec4 rengGroundDemDecode;\n" +
        "uniform highp vec2 rengGroundDemGrid;\n" +
        "in vec2 $GROUND_WATER_DEPTH_VARYING_NAME;\n" +
        "float rengGroundWaterDemMetres(ivec2 texel) {\n" +
        "    return dot(texelFetch(rengGroundDem, texel, 0).rgb, rengGroundDemDecode.xyz) + rengGroundDemDecode.w;\n" +
        "}\n" +
        "float rengGroundWaterDepthMetres() {\n" +
        "    float interior = rengGroundDemGrid.x;\n" +
        "    vec2 position = clamp($GROUND_WATER_DEPTH_VARYING_NAME, 0.0, 1.0) * interior - 0.5;\n" +
        "    vec2 first = floor(position);\n" +
        "    vec2 along = position - first;\n" +
        "    ivec2 texel = clamp(ivec2(first) + 1, ivec2(0), ivec2(int(interior)));\n" +
        "    float north = mix(rengGroundWaterDemMetres(texel), rengGroundWaterDemMetres(texel + ivec2(1, 0)), along.x);\n" +
        "    float south = mix(rengGroundWaterDemMetres(texel + ivec2(0, 1)), " +
        "rengGroundWaterDemMetres(texel + ivec2(1, 1)), along.x);\n" +
        "    return -mix(north, south, along.y);\n" +
        "}\n"

/** Every ground vertex stage builds this local before applying its colour window. */
private const val GROUND_TILE_UV_LOCAL: String = "vec2 rengGroundTileUv"

/**
 * [source] with the water mask's coordinate added: one uniform window and one varying, written after
 * the stage's own last statement from the same `rengGroundTileUv` the colour window reads.
 *
 * The mask is a separate texture with its own window because it is resolved separately: a tile whose
 * own mask is not resident yet is drawn from an ancestor's mask through the window it occupies there
 * (ADR 0057's mechanism), independently of whether its colour came from its own texture. A polar cap's
 * collapsed `v` therefore lands on the mask's own edge row, exactly as it lands on the colour's.
 *
 * With [demGrid] -- the GLSL name of a displacing stage's grid coordinate, the one it hands
 * `rengGroundElevationMetres` -- the stage also writes ADR 0112's DEM coordinate
 * ([GROUND_WATER_DEPTH_VERTEX_GLSL]), from which the fragment stage reads the shallows' depth.
 */
internal fun wateredGroundVertexSource(source: String, demGrid: String? = null): String {
    require(source.indexOf(MAIN_OPENING) >= 0 && source.indexOf(MAIN_OPENING) == source.lastIndexOf(MAIN_OPENING)) {
        "a watered ground vertex stage wraps exactly one main"
    }
    require(source.contains(GROUND_TILE_UV_LOCAL)) { "a watered ground vertex stage builds rengGroundTileUv" }
    require(source.endsWith("}\n")) { "a ground vertex stage ends with its main" }
    if (demGrid != null) {
        require(source.contains(GROUND_ELEVATION_FUNCTION_DECLARATION)) {
            "a watered vertex stage given a DEM grid reads the DEM"
        }
    }
    val declarations =
        "uniform vec3 $GROUND_WATER_WINDOW_UNIFORM_NAME;\n" +
            "out vec2 rengGroundWaterUv;\n" +
            (if (demGrid != null) GROUND_WATER_DEPTH_VERTEX_GLSL else "")
    val tail =
        "    rengGroundWaterUv = rengGroundTileUv * $GROUND_WATER_WINDOW_UNIFORM_NAME.x + " +
            "$GROUND_WATER_WINDOW_UNIFORM_NAME.yz;\n" +
            (if (demGrid != null) "    $GROUND_WATER_DEPTH_VARYING_NAME = rengGroundWaterDemSourceOf($demGrid);\n" else "")
    return source.replace(MAIN_OPENING, declarations + MAIN_OPENING).dropLast(2) + tail + "}\n"
}

/**
 * ADR 0098's water treatment, once, for every watered ground fragment stage.
 *
 * `rengGroundWaterAmount` is the tile's mask value, times `rengGroundWaterPresent`, which is `0` for a
 * tile drawn with no mask at all: such a tile is dry land rather than whatever the bound unit holds.
 * `rengGroundWatered` is `WaterTreatment`'s formula, with the tint and the strength in
 * `rengGroundWaterTint`; a frame with no treatment hands it a strength of `0`, at which `mix` returns
 * the colour it was given.
 */
internal val GROUND_WATER_GLSL: String = groundWaterGlsl(depth = false)

/**
 * [GROUND_WATER_GLSL], or -- with [depth], for a fragment stage behind a displacing vertex stage --
 * ADR 0107's shallows added: the tint is first blended from the shallow colour toward itself by the
 * fragment's depth, read bilinearly from the DEM (ADR 0112). Without [depth] the shallows uniform is not declared at all, so a flat tile has
 * no depth to misread. [GROUND_WATER_DETAIL_UNIFORM_NAME] is declared in both.
 */
internal fun groundWaterGlsl(depth: Boolean): String =
    "uniform sampler2D $GROUND_WATER_MASK_UNIFORM_NAME;\n" +
        "uniform float $GROUND_WATER_PRESENT_UNIFORM_NAME;\n" +
        "uniform vec4 $GROUND_WATER_TINT_UNIFORM_NAME;\n" +
        "uniform float $GROUND_WATER_DETAIL_UNIFORM_NAME;\n" +
        (
            if (depth) {
                "uniform vec4 $GROUND_WATER_SHALLOWS_UNIFORM_NAME;\n" +
                    "uniform vec4 $GROUND_WATER_BATHYMETRY_UNIFORM_NAME[4];\n" +
                    "uniform float $GROUND_WATER_BATHYMETRY_COUNT_UNIFORM_NAME;\n" +
                    GROUND_WATER_DEPTH_FRAGMENT_GLSL
            } else {
                ""
            }
            ) +
        "in vec2 rengGroundWaterUv;\n" +
        "float rengGroundWaterAmount() {\n" +
        "    return texture($GROUND_WATER_MASK_UNIFORM_NAME, rengGroundWaterUv).r * " +
        "$GROUND_WATER_PRESENT_UNIFORM_NAME;\n" +
        "}\n" +
        "vec4 rengGroundWatered(vec4 colour, float water) {\n" +
        "    float luminance = dot(colour.rgb, vec3(0.2126, 0.7152, 0.0722));\n" +
        "    vec3 tint = $GROUND_WATER_TINT_UNIFORM_NAME.rgb;\n" +
        (
            if (depth) {
                // ADR 0114: the ramp replaces the tint, then the shallows blend toward it. Without a ramp the
                // shallows run ADR 0107's branch as it was, so a plan without one draws as before.
                "    if ($GROUND_WATER_BATHYMETRY_COUNT_UNIFORM_NAME > 0.0) {\n" +
                    "        float depth = rengGroundWaterDepthMetres();\n" +
                    "        tint = $GROUND_WATER_BATHYMETRY_UNIFORM_NAME[0].rgb;\n" +
                    "        for (int i = 1; i < 4; i++) {\n" +
                    "            vec4 above = $GROUND_WATER_BATHYMETRY_UNIFORM_NAME[i - 1];\n" +
                    "            vec4 below = $GROUND_WATER_BATHYMETRY_UNIFORM_NAME[i];\n" +
                    "            tint = mix(tint, below.rgb, " +
                    "clamp((depth - above.w) / max(below.w - above.w, 1e-3), 0.0, 1.0));\n" +
                    "        }\n" +
                    "        if ($GROUND_WATER_SHALLOWS_UNIFORM_NAME.w > 0.0) {\n" +
                    "            tint = mix($GROUND_WATER_SHALLOWS_UNIFORM_NAME.rgb, tint, " +
                    "smoothstep(0.0, $GROUND_WATER_SHALLOWS_UNIFORM_NAME.w, depth));\n" +
                    "        }\n" +
                    "    } else if ($GROUND_WATER_SHALLOWS_UNIFORM_NAME.w > 0.0) {\n" +
                    "        tint = mix($GROUND_WATER_SHALLOWS_UNIFORM_NAME.rgb, tint, " +
                    "smoothstep(0.0, $GROUND_WATER_SHALLOWS_UNIFORM_NAME.w, rengGroundWaterDepthMetres()));\n" +
                    "    }\n"
            } else {
                ""
            }
            ) +
        "    vec3 tinted = min(tint * mix(colour.a, 2.0 * luminance, $GROUND_WATER_DETAIL_UNIFORM_NAME), " +
        "vec3(colour.a));\n" +
        "    return vec4(mix(colour.rgb, tinted, $GROUND_WATER_TINT_UNIFORM_NAME.a * water), colour.a);\n" +
        "}\n"

/**
 * [source]'s watered twin: its `main` renamed `rengGroundUnlitColour`, as [litGroundFragmentSource]
 * renames it and for the same reason, then the treatment applied to the colour it wrote, then -- when
 * [lit] -- ADR 0097's light with ADR 0098's glint, which reads the same mask value.
 */
internal fun wateredGroundFragmentSource(source: String, lit: Boolean, depth: Boolean = false): String {
    require(source.indexOf(MAIN_OPENING) >= 0 && source.indexOf(MAIN_OPENING) == source.lastIndexOf(MAIN_OPENING)) {
        "a watered ground fragment stage wraps exactly one main"
    }
    val preamble = groundWaterGlsl(depth) + (if (lit) groundLightingGlsl(specular = true) else "")
    return source.replace(MAIN_OPENING, preamble + "void rengGroundUnlitColour() {\n") +
        MAIN_OPENING +
        "    rengGroundUnlitColour();\n" +
        "    float rengGroundWater = rengGroundWaterAmount();\n" +
        "    rengGroundColour = rengGroundWatered(rengGroundColour, rengGroundWater);\n" +
        (if (lit) "    rengGroundColour = rengGroundLit(rengGroundColour, rengGroundWater);\n" else "") +
        "}\n"
}

/**
 * One ground program's pair under [treatment].
 *
 * [plain] is returned as it is for [GroundTreatment.PLAIN], so the programs an untreated frame runs
 * stay the pinned ones. Every other treatment is derived: lit twins rewrite [plain]'s vertex stage with
 * [litGroundVertexSource] and wrap [unshadedFragment] -- the lighting replaces terrain shading's relief
 * path, ADR 0097 -- while an unlit watered twin wraps [plain]'s own fragment stage, so a renderer's
 * terrain shading still shades its water.
 *
 * [demGrid] names a displacing pair's grid coordinate (ADR 0107): its watered twins carry the water's
 * depth from vertex to fragment for [WaterTreatment.shallows]. A flat pair passes none, and its
 * twins are ADR 0098's.
 */
internal fun treatedGroundShaderPair(
    treatment: GroundTreatment,
    plain: ShaderPair,
    unshadedFragment: String,
    geometricNormal: String,
    lightNormal: String,
    helpers: String = "",
    demGrid: String? = null,
): ShaderPair {
    if (treatment == GroundTreatment.PLAIN) return plain
    val litVertex = if (treatment.lit) {
        litGroundVertexSource(plain.vertexSource, geometricNormal, lightNormal, helpers)
    } else {
        plain.vertexSource
    }
    return ShaderPair(
        // ADR 0114: the waves recover the tile coordinate from the mask's in the fragment stage, so the vertex
        // stage is ADR 0112's, unchanged by ADR 0113.
        vertexSource = if (treatment.water) {
            wateredGroundVertexSource(litVertex, demGrid)
        } else {
            litVertex
        },
        fragmentSource = when (treatment) {
            GroundTreatment.PLAIN -> error("handled above")
            GroundTreatment.LIT -> litGroundFragmentSource(unshadedFragment)
            GroundTreatment.WATER ->
                wateredGroundFragmentSource(plain.fragmentSource, lit = false, depth = demGrid != null)
            GroundTreatment.LIT_WATER ->
                wateredGroundFragmentSource(unshadedFragment, lit = true, depth = demGrid != null)
        },
    )
}

/** Where a watered ground program reads its mask; every value is `-1` in an unwatered one. */
internal class GroundWaterUniformLocations(
    val mask: Int,
    val window: Int,
    val present: Int,
    val tint: Int,
    /** ADR 0107's detail; declared in every watered program. */
    val detail: Int = -1,
    /** ADR 0107's shallows; `-1` in a program whose ground is not displaced. */
    val shallows: Int = -1,
    /** ADR 0114's four ramp stops (one location each) and their count; `-1` where the ground is not displaced. */
    val bathymetry: IntArray = IntArray(4) { -1 },
    val bathymetryCount: Int = -1,
    /** ADR 0113's wave texture, tile origin, span and strength; `-1` in an unlit watered program. */
    val waveTexture: Int = -1,
    val waveTile: Int = -1,
    val waveSpan: Int = -1,
    val waveStrength: Int = -1,
)

internal fun resolveGroundWaterUniforms(binding: GlBinding, program: Int): GroundWaterUniformLocations =
    GroundWaterUniformLocations(
        mask = binding.getUniformLocation(program, GROUND_WATER_MASK_UNIFORM_NAME),
        window = binding.getUniformLocation(program, GROUND_WATER_WINDOW_UNIFORM_NAME),
        present = binding.getUniformLocation(program, GROUND_WATER_PRESENT_UNIFORM_NAME),
        tint = binding.getUniformLocation(program, GROUND_WATER_TINT_UNIFORM_NAME),
        detail = binding.getUniformLocation(program, GROUND_WATER_DETAIL_UNIFORM_NAME),
        shallows = binding.getUniformLocation(program, GROUND_WATER_SHALLOWS_UNIFORM_NAME),
        bathymetry = IntArray(4) { binding.getUniformLocation(program, "$GROUND_WATER_BATHYMETRY_UNIFORM_NAME[$it]") },
        bathymetryCount = binding.getUniformLocation(program, GROUND_WATER_BATHYMETRY_COUNT_UNIFORM_NAME),
        waveTexture = binding.getUniformLocation(program, GROUND_WAVE_TEXTURE_UNIFORM_NAME),
        waveTile = binding.getUniformLocation(program, GROUND_WAVE_TILE_UNIFORM_NAME),
        waveSpan = binding.getUniformLocation(program, GROUND_WAVE_SPAN_UNIFORM_NAME),
        waveStrength = binding.getUniformLocation(program, GROUND_WAVE_STRENGTH_UNIFORM_NAME),
    )

/**
 * The frame-wide value a watered ground reads: [tint] is `(red, green, blue, strength)` of the frame's
 * [WaterTreatment], or all zero when the frame has none -- a mask read only by the glint.
 */
internal class GroundWaterFrame(
    val tint: FloatArray,
    /** ADR 0107's detail; `1` -- ADR 0098's `2Y` -- when the frame has no treatment, which then has strength `0`. */
    val detail: Float = WaterTreatment.DEFAULT_DETAIL,
    /** ADR 0107's `(red, green, blue, depthMetres)`, all zero when the treatment has no shallows. */
    val shallows: FloatArray = FloatArray(4),
    /** ADR 0113's waves, or `null` when the treatment has none (or none that draw). */
    val waves: GroundWaveFrame? = null,
    /** ADR 0114's four `(red, green, blue, depthMetres)` stops, padded with the last; all zero without a ramp. */
    val bathymetry: FloatArray = FloatArray(16),
    /** ADR 0114's real stop count; `0` without a ramp. */
    val bathymetryCount: Int = 0,
) {
    init {
        require(tint.size == 4) { "a water tint carries red, green, blue and strength" }
        require(shallows.size == 4) { "shallow water carries red, green, blue and a depth" }
        require(bathymetry.size == 16) { "a bathymetry ramp carries four padded stops" }
    }

    internal companion object {
        /** [waveTexture] is asked for only when the treatment's waves would draw, so it is made on first use. */
        fun of(treatment: WaterTreatment?, waveTexture: (() -> Int)? = null): GroundWaterFrame = if (treatment == null) {
            GroundWaterFrame(floatArrayOf(0f, 0f, 0f, 0f))
        } else {
            GroundWaterFrame(
                tint = floatArrayOf(treatment.red, treatment.green, treatment.blue, treatment.strength),
                detail = treatment.detail,
                shallows = treatment.shallows?.let { floatArrayOf(it.red, it.green, it.blue, it.depthMetres) }
                    ?: FloatArray(4),
                // Without a wave texture provider -- an unlit frame, or one with no glint -- the waves draw nothing.
                waves = waveTexture?.let { provide ->
                    treatment.waves?.takeIf { it.strength > 0f }?.let { GroundWaveFrame.of(it, provide()) }
                },
                bathymetry = treatment.bathymetry?.let(::bathymetryStops) ?: FloatArray(16),
                bathymetryCount = treatment.bathymetry?.stops?.size ?: 0,
            )
        }
    }
}

/**
 * ADR 0114's ramp as four `(red, green, blue, depthMetres)` stops. A shorter ramp repeats its last stop one metre
 * deeper each time, so the padded segments blend a colour into itself and change nothing.
 */
internal fun bathymetryStops(ramp: com.rohittp.reng.WaterBathymetry): FloatArray {
    val values = FloatArray(16)
    for (i in 0 until 4) {
        val stop = ramp.stops[minOf(i, ramp.stops.size - 1)]
        val padding = maxOf(0, i - (ramp.stops.size - 1))
        values[i * 4] = stop.red
        values[i * 4 + 1] = stop.green
        values[i * 4 + 2] = stop.blue
        values[i * 4 + 3] = stop.depthMetres + padding
    }
    return values
}

/** Sets the frame's tint and the mask's sampler unit on the program just made current. */
internal fun bindGroundWaterFrame(binding: GlBinding, locations: GroundWaterUniformLocations, frame: GroundWaterFrame) {
    if (locations.mask >= 0) binding.uniform1i(locations.mask, GROUND_WATER_TEXTURE_UNIT)
    if (locations.tint >= 0) {
        binding.uniform4f(locations.tint, frame.tint[0], frame.tint[1], frame.tint[2], frame.tint[3])
    }
    // Always set: an unset float reads 0, which would flatten every watered program's water.
    if (locations.detail >= 0) binding.uniform1f(locations.detail, frame.detail)
    if (locations.shallows >= 0) {
        binding.uniform4f(
            locations.shallows,
            frame.shallows[0],
            frame.shallows[1],
            frame.shallows[2],
            frame.shallows[3],
        )
    }
    // Always set, like the detail: the count gates the ramp, and a stale count from another frame must not leak.
    if (locations.bathymetryCount >= 0) binding.uniform1f(locations.bathymetryCount, frame.bathymetryCount.toFloat())
    if (frame.bathymetryCount > 0) {
        for (i in 0 until 4) {
            val location = locations.bathymetry[i]
            if (location >= 0) {
                val v = frame.bathymetry
                binding.uniform4f(location, v[i * 4], v[i * 4 + 1], v[i * 4 + 2], v[i * 4 + 3])
            }
        }
    }
    if (locations.waveTexture >= 0) binding.uniform1i(locations.waveTexture, GROUND_WAVE_TEXTURE_UNIT)
    if (locations.waveStrength >= 0) binding.uniform1f(locations.waveStrength, frame.waves?.strength ?: 0f)
}

/**
 * Sets one tile's mask: its window and presence, and the texture on [GROUND_WATER_TEXTURE_UNIT]. A tile
 * with no mask binds [fallbackTexture] -- any complete texture, so the sampler is never incomplete --
 * and a presence of `0`, which is what makes it dry land. Leaves [GL_TEXTURE0] selected only if the
 * caller selects it next, as every ground draw does before binding the colour texture.
 */
internal fun bindGroundWaterTile(
    binding: GlBinding,
    locations: GroundWaterUniformLocations,
    mask: Int?,
    window: GroundTileWindow,
    fallbackTexture: Int,
    waves: GroundWaveFrame? = null,
    waveAddress: GroundWaveAddress? = null,
) {
    if (locations.window >= 0) binding.uniform3f(locations.window, window.scale, window.offsetU, window.offsetV)
    if (locations.present >= 0) binding.uniform1f(locations.present, if (mask == null) 0f else 1f)
    // ADR 0113: a lit watered program reads its waves' origin and span per tile. A span of 0 -- no waves this
    // frame, or a polar cap, which has no Mercator address -- skips the waves in the shader, uniformly.
    if (locations.waveSpan >= 0) {
        val tile = if (waves != null && waveAddress != null) waves.tileOf(waveAddress) else null
        binding.uniform1f(locations.waveSpan, tile?.get(4) ?: 0f)
        if (tile != null && locations.waveTile >= 0) {
            binding.uniform4f(locations.waveTile, tile[0], tile[1], tile[2], tile[3])
        }
        // Unit 8 is touched only by a frame that draws waves; a skipped branch never samples it, so a frame
        // without waves leaves every texture unit exactly as before ADR 0113.
        if (waves != null && locations.waveTexture >= 0) {
            binding.activeTexture(GL_TEXTURE0 + GROUND_WAVE_TEXTURE_UNIT)
            binding.bindTexture(GL_TEXTURE_2D, waves.texture)
        }
    }
    binding.activeTexture(GL_TEXTURE0 + GROUND_WATER_TEXTURE_UNIT)
    binding.bindTexture(GL_TEXTURE_2D, mask ?: fallbackTexture)
}

/**
 * Uploads one reduced water mask as a `GL_R8` texture of [side] squared texels and returns its name:
 * linear filtering, so the antialiased coastline the reduction kept stays smooth when magnified, and
 * clamped on both axes, so a polar cap's collapsed `v` reads the mask's own edge row.
 *
 * One byte a texel, which is the whole of ADR 0098's memory case: a 128-texel mask is 16 KiB. Every
 * supported side is a multiple of four, so rows meet the default unpack alignment with no state change.
 */
internal fun uploadWaterMaskTexture(binding: GlBinding, mask: ByteArray, side: Int): Int {
    require(side > 0 && side % 4 == 0 && mask.size == side * side) { "a water mask is side squared bytes" }
    val names = IntArray(1)
    binding.genTextures(1, names)
    val texture = names[0]
    binding.bindTexture(GL_TEXTURE_2D, texture)
    binding.texImage2D(
        target = GL_TEXTURE_2D,
        level = 0,
        internalFormat = GL_R8,
        width = side,
        height = side,
        border = 0,
        format = GL_RED,
        type = GL_UNSIGNED_BYTE,
        pixels = mask,
    )
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    return texture
}
