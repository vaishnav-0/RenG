package com.rohittp.reng.internal.gl

/**
 * The lit ground (ADR 0097): every ground program has a lit twin, built from the unlit one's own
 * source by the two functions below, and a frame without a `Lighting` never runs a twin.
 *
 * **Derived, not written beside.** Each twin is its unlit program's source with a few lines added,
 * never a second copy: the vertex stage gains three varyings computed after its own `gl_Position`,
 * and the fragment stage's `main` is renamed and wrapped. So the unlit sources are untouched --
 * every program an unlit frame runs is byte for byte the one it ran before -- and a later edit to an
 * unlit source reaches its twin in the same commit, with nothing to keep in step by hand.
 *
 * **Why view space.** The lighting is evaluated with the normal, the view direction and the light all
 * in the camera's view space. A camera-anchored light is already there; a sun is rotated there once
 * per frame on the CPU, in `Double`. The view-space position is recovered from `gl_Position` through
 * the inverse projection rather than through a second model-view matrix, so neither projection needs
 * a new per-tile uniform, and its precision is the precision `gl_Position` already has: on a globe it
 * stays a screen-sized, camera-relative quantity at every zoom, where an eye position in unit-sphere
 * units would lose the view direction to `Float` cancellation at high zoom.
 */
internal const val GROUND_CLIP_TO_VIEW_UNIFORM_NAME: String = "rengGroundClipToView"
internal const val GROUND_NORMAL_TO_VIEW_UNIFORM_NAME: String = "rengGroundNormalToView"
internal const val GROUND_LIGHT_DIRECTION_UNIFORM_NAME: String = "rengGroundLightDirection"
internal const val GROUND_LIGHT_TERMS_UNIFORM_NAME: String = "rengGroundLightTerms"
internal const val GROUND_LIGHT_LIMB_UNIFORM_NAME: String = "rengGroundLightLimb"
internal const val GROUND_LIGHT_RIM_UNIFORM_NAME: String = "rengGroundLightRim"

/** ADR 0098's `(strength, shininess)`, declared only in a lit program that also reads a water mask. */
internal const val GROUND_LIGHT_SPECULAR_UNIFORM_NAME: String = "rengGroundLightSpecular"

/**
 * ADR 0113's glint light: the unit view-space direction the water's glint mirrors, which is the frame's
 * light unless `Specular.direction` names another. Declared beside [GROUND_LIGHT_SPECULAR_UNIFORM_NAME].
 */
internal const val GROUND_LIGHT_GLINT_UNIFORM_NAME: String = "rengGroundLightGlint"

/**
 * ADR 0113's map north for the wave tangents, in view space: the globe's axis on a globe, the map's north on a
 * flat frame. East is `cross(pole, N)` and north `cross(N, east)` at every fragment.
 */
internal const val GROUND_WAVE_POLE_UNIFORM_NAME: String = "rengGroundWavePole"

/** The Mercator ground's geometric normal: the map's own up, in its east/north/up axes. */
internal const val MERCATOR_GROUND_UP_GLSL: String = "vec3(0.0, 0.0, 1.0)"

/** The globe ground's geometric normal: the unit-sphere `direction` its vertex stage builds. */
internal const val GLOBE_GROUND_UP_GLSL: String = "direction"

/**
 * The terrain normal on a globe, carried from the vertex's own east/north/up frame into globe-fixed
 * axes: `east = (-sin lon, cos lon, 0)`, `north = (-sin lat cos lon, -sin lat sin lon, cos lat)` and
 * `up = direction`, which is the right-handed frame `globeEastNorthUpBasis` builds on the CPU.
 */
internal const val GLOBE_TERRAIN_NORMAL_GLSL: String =
    "rengGroundEnuToGlobe(rengGroundNormalEnu, longitude, sineLatitude, cosineLatitude, direction)"

internal const val GLOBE_ENU_TO_GLOBE_GLSL: String =
    "vec3 rengGroundEnuToGlobe(vec3 enu, float longitude, float sineLatitude, float cosineLatitude, " +
        "vec3 up) {\n" +
        "    float sineLongitude = sin(longitude);\n" +
        "    float cosineLongitude = cos(longitude);\n" +
        "    vec3 east = vec3(-sineLongitude, cosineLongitude, 0.0);\n" +
        "    vec3 north = vec3(-sineLatitude * cosineLongitude, -sineLatitude * sineLongitude, " +
        "cosineLatitude);\n" +
        "    return east * enu.x + north * enu.y + up * enu.z;\n" +
        "}\n"

private const val MAIN_OPENING: String = "void main() {\n"

/**
 * [source]'s lit twin: the same vertex stage, with three varyings written after its own last
 * statement.
 *
 * - `rengGroundViewPosition`, the vertex in view space, recovered from `gl_Position` through
 *   [GROUND_CLIP_TO_VIEW_UNIFORM_NAME].
 * - `rengGroundLimbNormal`, [geometricNormal] rotated into view space: the shape's own normal, which
 *   limb darkening and the rim read because they describe the silhouette.
 * - `rengGroundLightNormal`, [lightNormal] rotated the same way: the normal the diffuse term reads,
 *   which is the terrain's when the renderer shades terrain and the geometric one otherwise.
 *
 * Both normal expressions are evaluated in [source]'s `main` scope, so they may name its locals.
 * [helpers] is GLSL declared ahead of `main` for them. The rotation is a `mat4` whose upper 3x3 is
 * used, because `GlBinding` sets matrices as `mat4` and a second setter is not worth one uniform.
 */
internal fun litGroundVertexSource(
    source: String,
    geometricNormal: String,
    lightNormal: String,
    helpers: String = "",
): String {
    require(source.indexOf(MAIN_OPENING) >= 0 && source.indexOf(MAIN_OPENING) == source.lastIndexOf(MAIN_OPENING)) {
        "a lit ground vertex stage wraps exactly one main"
    }
    require(source.endsWith("}\n")) { "a ground vertex stage ends with its main" }
    val declarations =
        "uniform mat4 $GROUND_CLIP_TO_VIEW_UNIFORM_NAME;\n" +
            "uniform mat4 $GROUND_NORMAL_TO_VIEW_UNIFORM_NAME;\n" +
            "out vec3 rengGroundViewPosition;\n" +
            "out vec3 rengGroundLimbNormal;\n" +
            "out vec3 rengGroundLightNormal;\n" +
            helpers
    val tail =
        "    vec4 rengGroundViewPoint = $GROUND_CLIP_TO_VIEW_UNIFORM_NAME * gl_Position;\n" +
            "    rengGroundViewPosition = rengGroundViewPoint.xyz / rengGroundViewPoint.w;\n" +
            "    rengGroundLimbNormal = mat3($GROUND_NORMAL_TO_VIEW_UNIFORM_NAME) * ($geometricNormal);\n" +
            "    rengGroundLightNormal = mat3($GROUND_NORMAL_TO_VIEW_UNIFORM_NAME) * ($lightNormal);\n"
    return source.replace(MAIN_OPENING, declarations + MAIN_OPENING).dropLast(2) + tail + "}\n"
}

/**
 * [source]'s lit twin: its `main` renamed `rengGroundUnlitColour` and called from a new `main` that
 * passes the colour it wrote through [GROUND_LIGHTING_GLSL].
 *
 * Renaming rather than editing is what keeps every early `return` in the pole-cap branches correct
 * without touching them: whichever path the unlit stage takes, it ends by having written
 * `rengGroundColour`, and only then is the light applied.
 */
internal fun litGroundFragmentSource(source: String): String {
    require(source.indexOf(MAIN_OPENING) >= 0 && source.indexOf(MAIN_OPENING) == source.lastIndexOf(MAIN_OPENING)) {
        "a lit ground fragment stage wraps exactly one main"
    }
    return source.replace(MAIN_OPENING, GROUND_LIGHTING_GLSL + "void rengGroundUnlitColour() {\n") +
        MAIN_OPENING +
        "    rengGroundUnlitColour();\n" +
        "    rengGroundColour = rengGroundLit(rengGroundColour);\n" +
        "}\n"
}

/**
 * ADR 0097's formula, once, for every lit ground fragment stage.
 *
 * `terms` is `(ambient, diffuse, terminatorSoftness, weight)`, `limb` is `(strength, exponent)` and
 * `rim` is `(red, green, blue, exponent)` with the strength already folded into the colour. The
 * colour is premultiplied, so the rim is scaled by its alpha and the lit colour is clamped against
 * it: a highlight never breaks the premultiplied invariant the ground composites under. `facing` is
 * clamped at zero before either `pow`, so neither is handed a negative base, and `pow(0, e)` with a
 * positive `e` -- which every validated exponent is -- is zero.
 *
 * This is [groundLightingGlsl] without specular, character for character the source ADR 0097
 * shipped, so a lit frame with no water mask runs the program it ran before ADR 0098.
 */
internal val GROUND_LIGHTING_GLSL: String = groundLightingGlsl(specular = false)

/**
 * [GROUND_LIGHTING_GLSL], or with [specular] ADR 0098's water glint added to it: `rengGroundLit` then
 * takes the fragment's water mask value too, and adds
 * `strength * pow(max(dot(reflect(-L, N), V), 0), shininess) * water * alpha` to the lit colour before
 * its clamp, with `N` the geometric normal (`rengGroundLimbNormal`) and the whole term zero where
 * `N.L <= 0`. It sits inside `mix(colour, lit, weight)`, so `Lighting.fadeZooms` fades it with the rest.
 *
 * ADR 0113: the glint mirrors [GROUND_LIGHT_GLINT_UNIFORM_NAME] (the frame light unless `Specular.direction`
 * names its own), and where the tile's wave span is above 0 its `N` is rippled by [GROUND_WAVES_GLSL], whose
 * slope variance also widens the lobe. Diffuse shading keeps the geometric normal.
 *
 * Built from one template so the specular variant cannot drift from the shipped one: without
 * [specular] every added line is the empty string.
 */
internal fun groundLightingGlsl(specular: Boolean): String =
    "uniform vec3 $GROUND_LIGHT_DIRECTION_UNIFORM_NAME;\n" +
        "uniform vec4 $GROUND_LIGHT_TERMS_UNIFORM_NAME;\n" +
        "uniform vec2 $GROUND_LIGHT_LIMB_UNIFORM_NAME;\n" +
        "uniform vec4 $GROUND_LIGHT_RIM_UNIFORM_NAME;\n" +
        (if (specular) "uniform vec2 $GROUND_LIGHT_SPECULAR_UNIFORM_NAME;\n" + GROUND_WAVES_GLSL else "") +
        "in vec3 rengGroundViewPosition;\n" +
        "in vec3 rengGroundLimbNormal;\n" +
        "in vec3 rengGroundLightNormal;\n" +
        (if (specular) "vec4 rengGroundLit(vec4 colour, float water) {\n" else "vec4 rengGroundLit(vec4 colour) {\n") +
        "    vec3 toEye = normalize(-rengGroundViewPosition);\n" +
        "    vec3 limbNormal = normalize(rengGroundLimbNormal);\n" +
        "    vec3 lightNormal = normalize(rengGroundLightNormal);\n" +
        "    float softness = $GROUND_LIGHT_TERMS_UNIFORM_NAME.z;\n" +
        "    float diffuse = clamp((dot(lightNormal, $GROUND_LIGHT_DIRECTION_UNIFORM_NAME) + softness) / " +
        "(1.0 + softness), 0.0, 1.0);\n" +
        "    float facing = clamp(dot(limbNormal, toEye), 0.0, 1.0);\n" +
        "    float limb = mix(1.0 - $GROUND_LIGHT_LIMB_UNIFORM_NAME.x, 1.0, " +
        "pow(facing, $GROUND_LIGHT_LIMB_UNIFORM_NAME.y));\n" +
        "    vec3 rim = $GROUND_LIGHT_RIM_UNIFORM_NAME.rgb * pow(1.0 - facing, $GROUND_LIGHT_RIM_UNIFORM_NAME.w) * " +
        "colour.a;\n" +
        (
            if (specular) {
                "    vec3 glintNormal = limbNormal;\n" +
                    "    vec2 glintTerms = $GROUND_LIGHT_SPECULAR_UNIFORM_NAME;\n" +
                    "    if ($GROUND_WAVE_SPAN_UNIFORM_NAME > 0.0) {\n" +
                    "        glintTerms = rengGroundWaved(limbNormal, water, glintTerms, glintNormal);\n" +
                    "    }\n" +
                    "    float incidence = dot(glintNormal, $GROUND_LIGHT_GLINT_UNIFORM_NAME);\n" +
                    "    vec3 mirrored = reflect(-$GROUND_LIGHT_GLINT_UNIFORM_NAME, glintNormal);\n" +
                    "    float glint = incidence > 0.0 ? glintTerms.x * " +
                    "pow(max(dot(mirrored, toEye), 0.0), glintTerms.y) : 0.0;\n" +
                    "    rim += vec3(glint * water * colour.a);\n"
            } else {
                ""
            }
            ) +
        "    float shade = ($GROUND_LIGHT_TERMS_UNIFORM_NAME.x + $GROUND_LIGHT_TERMS_UNIFORM_NAME.y * diffuse) * " +
        "limb;\n" +
        "    vec3 lit = min(colour.rgb * shade + rim, vec3(colour.a));\n" +
        "    return vec4(mix(colour.rgb, lit, $GROUND_LIGHT_TERMS_UNIFORM_NAME.w), colour.a);\n" +
        "}\n"

/** Where a lit ground program reads [GroundLightingFrame]; every value is `-1` in an unlit one. */
internal class GroundLightingUniformLocations(
    val clipToView: Int,
    val normalToView: Int,
    val direction: Int,
    val terms: Int,
    val limb: Int,
    val rim: Int,
    /** ADR 0098's specular term; `-1` in a program that reads no water mask. */
    val specular: Int = -1,
    /** ADR 0113's glint direction, declared with [specular]. */
    val glint: Int = -1,
    /** ADR 0113's wave pole, declared with [specular]. */
    val wavePole: Int = -1,
)

internal fun resolveGroundLightingUniforms(binding: GlBinding, program: Int): GroundLightingUniformLocations =
    GroundLightingUniformLocations(
        clipToView = binding.getUniformLocation(program, GROUND_CLIP_TO_VIEW_UNIFORM_NAME),
        normalToView = binding.getUniformLocation(program, GROUND_NORMAL_TO_VIEW_UNIFORM_NAME),
        direction = binding.getUniformLocation(program, GROUND_LIGHT_DIRECTION_UNIFORM_NAME),
        terms = binding.getUniformLocation(program, GROUND_LIGHT_TERMS_UNIFORM_NAME),
        limb = binding.getUniformLocation(program, GROUND_LIGHT_LIMB_UNIFORM_NAME),
        rim = binding.getUniformLocation(program, GROUND_LIGHT_RIM_UNIFORM_NAME),
        specular = binding.getUniformLocation(program, GROUND_LIGHT_SPECULAR_UNIFORM_NAME),
        glint = binding.getUniformLocation(program, GROUND_LIGHT_GLINT_UNIFORM_NAME),
        wavePole = binding.getUniformLocation(program, GROUND_WAVE_POLE_UNIFORM_NAME),
    )

/**
 * Sets [frame] on the program just made current. Called on every program switch inside a ground
 * pass, since a uniform belongs to the program that was current when it was set.
 */
internal fun bindGroundLightingFrame(
    binding: GlBinding,
    locations: GroundLightingUniformLocations,
    frame: GroundLightingFrame,
) {
    if (locations.clipToView >= 0) binding.uniformMatrix4fv(locations.clipToView, 1, false, frame.clipToView)
    if (locations.normalToView >= 0) {
        binding.uniformMatrix4fv(locations.normalToView, 1, false, frame.normalToView)
    }
    if (locations.direction >= 0) {
        binding.uniform3f(locations.direction, frame.direction[0], frame.direction[1], frame.direction[2])
    }
    if (locations.terms >= 0) {
        binding.uniform4f(locations.terms, frame.terms[0], frame.terms[1], frame.terms[2], frame.terms[3])
    }
    if (locations.limb >= 0) binding.uniform2f(locations.limb, frame.limb[0], frame.limb[1])
    if (locations.rim >= 0) {
        binding.uniform4f(locations.rim, frame.rim[0], frame.rim[1], frame.rim[2], frame.rim[3])
    }
    if (locations.specular >= 0) binding.uniform2f(locations.specular, frame.specular[0], frame.specular[1])
    if (locations.glint >= 0) binding.uniform3f(locations.glint, frame.glint[0], frame.glint[1], frame.glint[2])
    if (locations.wavePole >= 0) {
        binding.uniform3f(locations.wavePole, frame.wavePole[0], frame.wavePole[1], frame.wavePole[2])
    }
}
