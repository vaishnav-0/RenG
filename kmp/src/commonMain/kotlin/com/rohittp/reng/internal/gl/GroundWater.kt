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

/**
 * The texture unit a water mask is bound to, on both grounds. Past every unit either ground already
 * uses (the Mercator ground's six world strips and blend targets end at 6, the globe's at 2) and well
 * inside the sixteen fragment texture units GLES 3.0 and GL 3.3 both guarantee, so a mask, an ADR 0086
 * blend, a DEM and the world strips can all be bound in one draw. Touching it is captured and restored
 * like any other unit ([TextureUnitCapture], ADR 0055).
 */
internal const val GROUND_WATER_TEXTURE_UNIT: Int = 7

private const val MAIN_OPENING: String = "void main() {\n"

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
 */
internal fun wateredGroundVertexSource(source: String): String {
    require(source.indexOf(MAIN_OPENING) >= 0 && source.indexOf(MAIN_OPENING) == source.lastIndexOf(MAIN_OPENING)) {
        "a watered ground vertex stage wraps exactly one main"
    }
    require(source.contains(GROUND_TILE_UV_LOCAL)) { "a watered ground vertex stage builds rengGroundTileUv" }
    require(source.endsWith("}\n")) { "a ground vertex stage ends with its main" }
    val declarations =
        "uniform vec3 $GROUND_WATER_WINDOW_UNIFORM_NAME;\n" +
            "out vec2 rengGroundWaterUv;\n"
    val tail =
        "    rengGroundWaterUv = rengGroundTileUv * $GROUND_WATER_WINDOW_UNIFORM_NAME.x + " +
            "$GROUND_WATER_WINDOW_UNIFORM_NAME.yz;\n"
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
internal val GROUND_WATER_GLSL: String =
    "uniform sampler2D $GROUND_WATER_MASK_UNIFORM_NAME;\n" +
        "uniform float $GROUND_WATER_PRESENT_UNIFORM_NAME;\n" +
        "uniform vec4 $GROUND_WATER_TINT_UNIFORM_NAME;\n" +
        "in vec2 rengGroundWaterUv;\n" +
        "float rengGroundWaterAmount() {\n" +
        "    return texture($GROUND_WATER_MASK_UNIFORM_NAME, rengGroundWaterUv).r * " +
        "$GROUND_WATER_PRESENT_UNIFORM_NAME;\n" +
        "}\n" +
        "vec4 rengGroundWatered(vec4 colour, float water) {\n" +
        "    float luminance = dot(colour.rgb, vec3(0.2126, 0.7152, 0.0722));\n" +
        "    vec3 tinted = min($GROUND_WATER_TINT_UNIFORM_NAME.rgb * (2.0 * luminance), vec3(colour.a));\n" +
        "    return vec4(mix(colour.rgb, tinted, $GROUND_WATER_TINT_UNIFORM_NAME.a * water), colour.a);\n" +
        "}\n"

/**
 * [source]'s watered twin: its `main` renamed `rengGroundUnlitColour`, as [litGroundFragmentSource]
 * renames it and for the same reason, then the treatment applied to the colour it wrote, then -- when
 * [lit] -- ADR 0097's light with ADR 0098's glint, which reads the same mask value.
 */
internal fun wateredGroundFragmentSource(source: String, lit: Boolean): String {
    require(source.indexOf(MAIN_OPENING) >= 0 && source.indexOf(MAIN_OPENING) == source.lastIndexOf(MAIN_OPENING)) {
        "a watered ground fragment stage wraps exactly one main"
    }
    val preamble = GROUND_WATER_GLSL + (if (lit) groundLightingGlsl(specular = true) else "")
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
 */
internal fun treatedGroundShaderPair(
    treatment: GroundTreatment,
    plain: ShaderPair,
    unshadedFragment: String,
    geometricNormal: String,
    lightNormal: String,
    helpers: String = "",
): ShaderPair {
    if (treatment == GroundTreatment.PLAIN) return plain
    val litVertex = if (treatment.lit) {
        litGroundVertexSource(plain.vertexSource, geometricNormal, lightNormal, helpers)
    } else {
        plain.vertexSource
    }
    return ShaderPair(
        vertexSource = if (treatment.water) wateredGroundVertexSource(litVertex) else litVertex,
        fragmentSource = when (treatment) {
            GroundTreatment.PLAIN -> error("handled above")
            GroundTreatment.LIT -> litGroundFragmentSource(unshadedFragment)
            GroundTreatment.WATER -> wateredGroundFragmentSource(plain.fragmentSource, lit = false)
            GroundTreatment.LIT_WATER -> wateredGroundFragmentSource(unshadedFragment, lit = true)
        },
    )
}

/** Where a watered ground program reads its mask; every value is `-1` in an unwatered one. */
internal class GroundWaterUniformLocations(
    val mask: Int,
    val window: Int,
    val present: Int,
    val tint: Int,
)

internal fun resolveGroundWaterUniforms(binding: GlBinding, program: Int): GroundWaterUniformLocations =
    GroundWaterUniformLocations(
        mask = binding.getUniformLocation(program, GROUND_WATER_MASK_UNIFORM_NAME),
        window = binding.getUniformLocation(program, GROUND_WATER_WINDOW_UNIFORM_NAME),
        present = binding.getUniformLocation(program, GROUND_WATER_PRESENT_UNIFORM_NAME),
        tint = binding.getUniformLocation(program, GROUND_WATER_TINT_UNIFORM_NAME),
    )

/**
 * The frame-wide value a watered ground reads: [tint] is `(red, green, blue, strength)` of the frame's
 * [WaterTreatment], or all zero when the frame has none -- a mask read only by the glint.
 */
internal class GroundWaterFrame(val tint: FloatArray) {
    init {
        require(tint.size == 4) { "a water tint carries red, green, blue and strength" }
    }

    internal companion object {
        fun of(treatment: WaterTreatment?): GroundWaterFrame = GroundWaterFrame(
            if (treatment == null) {
                floatArrayOf(0f, 0f, 0f, 0f)
            } else {
                floatArrayOf(treatment.red, treatment.green, treatment.blue, treatment.strength)
            },
        )
    }
}

/** Sets the frame's tint and the mask's sampler unit on the program just made current. */
internal fun bindGroundWaterFrame(binding: GlBinding, locations: GroundWaterUniformLocations, frame: GroundWaterFrame) {
    if (locations.mask >= 0) binding.uniform1i(locations.mask, GROUND_WATER_TEXTURE_UNIT)
    if (locations.tint >= 0) {
        binding.uniform4f(locations.tint, frame.tint[0], frame.tint[1], frame.tint[2], frame.tint[3])
    }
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
) {
    if (locations.window >= 0) binding.uniform3f(locations.window, window.scale, window.offsetU, window.offsetV)
    if (locations.present >= 0) binding.uniform1f(locations.present, if (mask == null) 0f else 1f)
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
