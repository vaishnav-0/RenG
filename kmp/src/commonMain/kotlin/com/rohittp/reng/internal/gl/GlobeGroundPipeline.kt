package com.rohittp.reng.internal.gl

import com.rohittp.reng.BlendMask
import com.rohittp.reng.PipelineStage
import com.rohittp.reng.ResourceKey
import com.rohittp.reng.ShaderPair
import com.rohittp.reng.internal.failure.FailureDescriptor
import com.rohittp.reng.internal.identity.ResourceKeyDeriver
import com.rohittp.reng.internal.math.DoubleMatrix4
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.projection.globeFixedViewProjection
import com.rohittp.reng.internal.shader.scanShaderProfile
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor

/**
 * The ground on a sphere: one **shared, cached** subdivided grid, drawn once per basemap tile with
 * the tile's own longitude and isometric-latitude edges as uniforms.
 *
 * ## Why the grid is shared rather than built per tile
 *
 * A two-triangle quad cannot bend, so a globe ground tile needs vertices that a Mercator one does
 * not. The field's answer is unanimous and it is not "tessellate per tile": MapLibre caches meshes
 * by granularity in `createTileMesh` and Mapbox builds **one** grid buffer for the entire globe,
 * both handing the tile's identity to the shader as uniforms
 * (`docs/research/2026-08-28-g-globe-prior-art.md`, finding 1). This file does the same — a grid is
 * built the first time a granularity is asked for and lives in [GlobeGroundPipeline.grids] until the
 * pipeline is deleted, so a frame allocates nothing and uploads one `vec4` per tile.
 *
 * ## Why the vertex shader projects, where a `Geometry` is projected on the CPU
 *
 * ADR 0008's consumer contract makes RenG subdivide a `Geometry` and project its vertices on the CPU
 * so a consumer's shader stays linear. The ground's shader is RenG's own, so the same reasoning does
 * not apply and the opposite constraint does: CPU projection would mean per-tile, per-frame vertex
 * work over a buffer that changes every frame, which is exactly what the shared grid exists to
 * avoid. The grid therefore carries a **unit `(u, v)` cell coordinate** and nothing else, and the
 * sphere is evaluated per vertex from two uniforms.
 *
 * ## The one number this design owes, measured rather than assumed
 *
 * A globe-fixed position has the magnitude of the planet — `radiusLogicalPixels` reaches 3.9 x 10^9
 * at zoom 22 — while the quantity being kept is a screen-sized offset from the camera. The Mercator
 * ground never meets this because `resolveBasemapTileQuad` rebases each tile against the camera
 * **in `Double` on the CPU**, so nothing large is ever narrowed. Here the narrowing to `Float`
 * happens with the radius still in the matrix, and `Float`'s 24-bit significand puts the resulting
 * ground displacement at roughly `4 x 10^-6 * 2^zoom` logical pixels. Measured on a 960 x 540 frame:
 * **0.008 logical pixels at zoom 10**, 0.165 at zoom 14, **0.979 at zoom 17**, 2.557 at zoom 18 and
 * 45.8 at zoom 22.
 * `GlobeGroundPipelineTest.theFloatNarrowedGroundStaysSubPixelUntilTheMeasuredZoom` measures it
 * rather than restating it.
 *
 * That bound is deliberately not fixed here, and the reason is that the spec's own sagitta numbers
 * put the interesting zooms on the other side of it: a frame-sized quad bows 27.9 logical pixels
 * from its chord at zoom 4, 1.75 at zoom 8 and 0.44 at zoom 10, so above roughly zoom 12 a globe and
 * a tangent plane are the same picture. Fixing this would mean an analytically rebased, tile-local
 * formulation of the sphere — the field's per-tile origin rebasing — and both shipping web renderers
 * dodge it instead by transitioning to Mercator around zoom 12. Section 5 of
 * `docs/superpowers/specs/2026-08-28-cycle-g-globe-design.md` leaves that transition open pending a
 * measurement; this is one of the measurements it was waiting for.
 */
internal const val GLOBE_GROUND_VERTEX_SOURCE: String =
    "#version 300 es\n" +
        "precision highp float;\n" +
        "layout(location = 0) in vec2 rengGlobeGroundGrid;\n" +
        "uniform mat4 rengGlobeGroundUnitSphereToClip;\n" +
        "uniform vec4 rengGlobeGroundTileEdges;\n" +
        "uniform vec2 rengGlobeGroundTileUvV;\n" +
        "out vec2 rengGroundUv;\n" +
        "uniform vec3 rengGroundColourWindow;\n" +
        "void main() {\n" +
        "    float longitude = mix(rengGlobeGroundTileEdges.x, rengGlobeGroundTileEdges.y, " +
        "rengGlobeGroundGrid.x);\n" +
        "    float isometricLatitude = mix(rengGlobeGroundTileEdges.z, rengGlobeGroundTileEdges.w, " +
        "rengGlobeGroundGrid.y);\n" +
        "    float tangentHalfAngle = exp(isometricLatitude);\n" +
        "    float tangentSquared = tangentHalfAngle * tangentHalfAngle;\n" +
        "    float denominator = tangentSquared + 1.0;\n" +
        "    float sineLatitude = (tangentSquared - 1.0) / denominator;\n" +
        "    float cosineLatitude = 2.0 * tangentHalfAngle / denominator;\n" +
        "    vec3 direction = vec3(cosineLatitude * cos(longitude), cosineLatitude * sin(longitude), " +
        "sineLatitude);\n" +
        "    vec2 rengGroundTileUv = vec2(rengGlobeGroundGrid.x, mix(rengGlobeGroundTileUvV.x, " +
        "rengGlobeGroundTileUvV.y, rengGlobeGroundGrid.y));\n" +
        "    rengGroundUv = rengGroundTileUv * rengGroundColourWindow.x + rengGroundColourWindow.yz;\n" +
        "    gl_Position = rengGlobeGroundUnitSphereToClip * vec4(direction, 1.0);\n" +
        "}\n"

/** ADR 0086's globe mixed vertex stage; the pinned ordinary source above is unchanged. */
internal const val GLOBE_GROUND_MIXED_VERTEX_SOURCE: String =
    "#version 300 es\n" +
        "precision highp float;\n" +
        "layout(location = 0) in vec2 rengGlobeGroundGrid;\n" +
        "uniform mat4 rengGlobeGroundUnitSphereToClip;\n" +
        "uniform vec4 rengGlobeGroundTileEdges;\n" +
        "uniform vec2 rengGlobeGroundTileUvV;\n" +
        "out vec2 rengGroundUv;\n" +
        "out vec2 rengGroundBlendUv;\n" +
        "uniform vec3 rengGroundColourWindow;\n" +
        "uniform vec3 rengGroundBlendColourWindow;\n" +
        "void main() {\n" +
        "    float longitude = mix(rengGlobeGroundTileEdges.x, rengGlobeGroundTileEdges.y, " +
        "rengGlobeGroundGrid.x);\n" +
        "    float isometricLatitude = mix(rengGlobeGroundTileEdges.z, rengGlobeGroundTileEdges.w, " +
        "rengGlobeGroundGrid.y);\n" +
        "    float tangentHalfAngle = exp(isometricLatitude);\n" +
        "    float tangentSquared = tangentHalfAngle * tangentHalfAngle;\n" +
        "    float denominator = tangentSquared + 1.0;\n" +
        "    float sineLatitude = (tangentSquared - 1.0) / denominator;\n" +
        "    float cosineLatitude = 2.0 * tangentHalfAngle / denominator;\n" +
        "    vec3 direction = vec3(cosineLatitude * cos(longitude), cosineLatitude * sin(longitude), " +
        "sineLatitude);\n" +
        "    vec2 rengGroundTileUv = vec2(rengGlobeGroundGrid.x, mix(rengGlobeGroundTileUvV.x, " +
        "rengGlobeGroundTileUvV.y, rengGlobeGroundGrid.y));\n" +
        "    rengGroundUv = rengGroundTileUv * rengGroundColourWindow.x + rengGroundColourWindow.yz;\n" +
        "    rengGroundBlendUv = rengGroundTileUv * rengGroundBlendColourWindow.x + " +
        "rengGroundBlendColourWindow.yz;\n" +
        "    gl_Position = rengGlobeGroundUnitSphereToClip * vec4(direction, 1.0);\n" +
        "}\n"

/**
 * The globe ground's fragment stage is [GROUND_FRAGMENT_SOURCE] itself, not a copy of it.
 *
 * [GroundPipeline]'s own KDoc argues the ground must **not** share a program with stickers, because
 * a sticker's shading is consumer content free to grow while the ground's must keep sampling its
 * tile unchanged. Between the two ground modes that argument runs the other way: the globe and the
 * Mercator ground are required to sample the identical texture identically, and the cycle's
 * cross-mode agreement gate asserts exactly that. Sharing the source makes the two impossible to
 * drift apart; a second copy would make a drift a silent edit rather than a visible one.
 *
 * The vertex stage therefore writes the varying under the shared name `rengGroundUv` and the
 * pipeline resolves the sampler under [GROUND_TEXTURE_UNIFORM_NAME]. Only the vertex source differs,
 * which is enough for [ResourceKeyDeriver.internalPipeline] to derive a distinct key and
 * [GlProgramCache] to hold a distinct program.
 */
internal val GLOBE_GROUND_SHADER_PAIR: ShaderPair =
    ShaderPair(vertexSource = GLOBE_GROUND_VERTEX_SOURCE, fragmentSource = GROUND_FRAGMENT_SOURCE)

internal const val GLOBE_GROUND_UNIT_SPHERE_TO_CLIP_UNIFORM_NAME: String =
    "rengGlobeGroundUnitSphereToClip"
internal const val GLOBE_GROUND_TILE_EDGES_UNIFORM_NAME: String = "rengGlobeGroundTileEdges"
internal const val GLOBE_GROUND_TILE_UV_V_UNIFORM_NAME: String = "rengGlobeGroundTileUvV"
internal const val GLOBE_GROUND_RADIAL_PER_METRE_UNIFORM_NAME: String =
    "rengGlobeGroundRadialPerMetre"

/**
 * The globe ground's displacing vertex stage: [GLOBE_GROUND_VERTEX_SOURCE] with
 * [GROUND_ELEVATION_SOURCE] composed in and the emitted direction no longer a unit one.
 *
 * **This is where "the radial scale becomes per vertex" actually happens.**
 * [composeGlobeGroundUnitSphereToClip] folds the sphere's radius into the frame's one matrix
 * precisely so this stage could emit a unit direction, and its own KDoc has said since Cycle G that
 * terrain would change that. It changes it here, and by the smallest amount that is correct:
 *
 * ```
 * gl_Position = unitSphereToClip * vec4(direction * (1.0 + metres * radialPerMetre), 1.0)
 * ```
 *
 * **The radius stays in the matrix, in `Double`, and only the *multiple* is per vertex.** The
 * literal reading — pull the radius out as a `Float` uniform and emit `direction * (R + h)` — was
 * rejected because `radiusLogicalPixels` reaches `3.9 x 10^9` at zoom 22 and `Float` would quantise
 * it to about 234 logical pixels there, discarding exactly the property
 * `GlobeGroundPipelineTest.theFloatNarrowedGroundStaysSubPixelUntilTheMeasuredZoom` was written to
 * measure. In the form above the new rounding is half an ulp of `1.0` times the radius, which is the
 * same `6 x 10^-8 * R` the `Float` `direction` already contributes: the same order, no new failure
 * mode, and nothing measured has to be re-measured.
 *
 * **`radialPerMetre` carries no `1 / cos(latitude)` and must never grow one.** It is
 * `globeMetresToLogicalPixels(R) / R`, whose own KDoc states the trap: a sphere has no Mercator area
 * distortion, so copying the Mercator ground's `cosh` term here would be **2x too large at latitude
 * 60** while agreeing exactly at the equator, where a fixture naturally gets written. That the two
 * projections' conversions look different in these two shaders is the point rather than an
 * inconsistency.
 *
 * Everything else — the sphere evaluation, the polar-cap identity, the UV, the winding ADR 0038's
 * cull depends on — is [GLOBE_GROUND_VERTEX_SOURCE]'s, unchanged. Displacement does not change
 * winding, so the far-hemisphere cull survives it.
 */
private fun terrainGlobeGroundVertexSource(shading: Boolean): String =
    "#version 300 es\n" +
        "precision highp float;\n" +
        "layout(location = 0) in vec2 rengGlobeGroundGrid;\n" +
        "uniform mat4 rengGlobeGroundUnitSphereToClip;\n" +
        "uniform vec4 rengGlobeGroundTileEdges;\n" +
        "uniform vec2 rengGlobeGroundTileUvV;\n" +
        "uniform float rengGlobeGroundRadialPerMetre;\n" +
        GROUND_ELEVATION_SOURCE +
        (if (shading) GROUND_NORMAL_SOURCE else "") +
        "out vec2 rengGroundUv;\n" +
        "uniform vec3 rengGroundColourWindow;\n" +
        (if (shading) "out vec3 rengGroundNormalEnu;\n" else "") +
        "void main() {\n" +
        "    float longitude = mix(rengGlobeGroundTileEdges.x, rengGlobeGroundTileEdges.y, " +
        "rengGlobeGroundGrid.x);\n" +
        "    float isometricLatitude = mix(rengGlobeGroundTileEdges.z, rengGlobeGroundTileEdges.w, " +
        "rengGlobeGroundGrid.y);\n" +
        "    float tangentHalfAngle = exp(isometricLatitude);\n" +
        "    float tangentSquared = tangentHalfAngle * tangentHalfAngle;\n" +
        "    float denominator = tangentSquared + 1.0;\n" +
        "    float sineLatitude = (tangentSquared - 1.0) / denominator;\n" +
        "    float cosineLatitude = 2.0 * tangentHalfAngle / denominator;\n" +
        "    vec3 direction = vec3(cosineLatitude * cos(longitude), cosineLatitude * sin(longitude), " +
        "sineLatitude);\n" +
        "    float radial = 1.0 + rengGroundElevationMetres(rengGlobeGroundGrid) * " +
        "rengGlobeGroundRadialPerMetre;\n" +
        "    vec2 rengGroundTileUv = vec2(rengGlobeGroundGrid.x, mix(rengGlobeGroundTileUvV.x, " +
        "rengGlobeGroundTileUvV.y, rengGlobeGroundGrid.y));\n" +
        "    rengGroundUv = rengGroundTileUv * rengGroundColourWindow.x + rengGroundColourWindow.yz;\n" +
        (
            if (shading) {
                "    rengGroundNormalEnu = rengGroundEnuNormal(rengGlobeGroundGrid, cosineLatitude);\n"
            } else {
                ""
            }
            ) +
        "    gl_Position = rengGlobeGroundUnitSphereToClip * vec4(direction * radial, 1.0);\n" +
        "}\n"

internal val TERRAIN_GLOBE_GROUND_VERTEX_SOURCE: String = terrainGlobeGroundVertexSource(shading = false)

/**
 * [TERRAIN_GLOBE_GROUND_VERTEX_SOURCE] with [GROUND_NORMAL_SOURCE] composed in, for a renderer whose
 * configuration asked for terrain shading. See `terrainGroundVertexSource` for why one builder emits
 * both and why the unshaded text is the same characters rather than merely equivalent.
 *
 * **`cosineLatitude` is handed over as it stands, with no `cosh` and no reciprocal**, and that
 * asymmetry with the Mercator shader is the same one
 * [com.rohittp.reng.internal.projection.globeMetresToLogicalPixels] already warns about from the
 * other side. Mercator's tile is measured in equatorial metres and its ground metres are smaller by
 * `cos(latitude)`, which the Mercator shader reaches as `1 / cosh(PI * (1 - 2y))`; a sphere's
 * parallel is literally `cos(latitude)` times the equator, and the value is sitting in a local
 * already. Passing Mercator's `cosh` term here would be exactly 2x wrong at latitude 60 and
 * perfectly right at the equator, where a fixture naturally gets written.
 */
internal val TERRAIN_SHADED_GLOBE_GROUND_VERTEX_SOURCE: String =
    terrainGlobeGroundVertexSource(shading = true)

/** ADR 0086's displacing globe mixed stage; the pinned ordinary variants remain unchanged. */
private fun terrainMixedGlobeGroundVertexSource(shading: Boolean): String =
    "#version 300 es\n" +
        "precision highp float;\n" +
        "layout(location = 0) in vec2 rengGlobeGroundGrid;\n" +
        "uniform mat4 rengGlobeGroundUnitSphereToClip;\n" +
        "uniform vec4 rengGlobeGroundTileEdges;\n" +
        "uniform vec2 rengGlobeGroundTileUvV;\n" +
        "uniform float rengGlobeGroundRadialPerMetre;\n" +
        GROUND_ELEVATION_SOURCE +
        (if (shading) GROUND_NORMAL_SOURCE else "") +
        "out vec2 rengGroundUv;\n" +
        "out vec2 rengGroundBlendUv;\n" +
        "uniform vec3 rengGroundColourWindow;\n" +
        "uniform vec3 rengGroundBlendColourWindow;\n" +
        (if (shading) "out vec3 rengGroundNormalEnu;\n" else "") +
        "void main() {\n" +
        "    float longitude = mix(rengGlobeGroundTileEdges.x, rengGlobeGroundTileEdges.y, " +
        "rengGlobeGroundGrid.x);\n" +
        "    float isometricLatitude = mix(rengGlobeGroundTileEdges.z, rengGlobeGroundTileEdges.w, " +
        "rengGlobeGroundGrid.y);\n" +
        "    float tangentHalfAngle = exp(isometricLatitude);\n" +
        "    float tangentSquared = tangentHalfAngle * tangentHalfAngle;\n" +
        "    float denominator = tangentSquared + 1.0;\n" +
        "    float sineLatitude = (tangentSquared - 1.0) / denominator;\n" +
        "    float cosineLatitude = 2.0 * tangentHalfAngle / denominator;\n" +
        "    vec3 direction = vec3(cosineLatitude * cos(longitude), cosineLatitude * sin(longitude), " +
        "sineLatitude);\n" +
        "    float radial = 1.0 + rengGroundElevationMetres(rengGlobeGroundGrid) * " +
        "rengGlobeGroundRadialPerMetre;\n" +
        "    vec2 rengGroundTileUv = vec2(rengGlobeGroundGrid.x, mix(rengGlobeGroundTileUvV.x, " +
        "rengGlobeGroundTileUvV.y, rengGlobeGroundGrid.y));\n" +
        "    rengGroundUv = rengGroundTileUv * rengGroundColourWindow.x + rengGroundColourWindow.yz;\n" +
        "    rengGroundBlendUv = rengGroundTileUv * rengGroundBlendColourWindow.x + " +
        "rengGroundBlendColourWindow.yz;\n" +
        (
            if (shading) {
                "    rengGroundNormalEnu = rengGroundEnuNormal(rengGlobeGroundGrid, cosineLatitude);\n"
            } else {
                ""
            }
            ) +
        "    gl_Position = rengGlobeGroundUnitSphereToClip * vec4(direction * radial, 1.0);\n" +
        "}\n"

internal val TERRAIN_MIXED_GLOBE_GROUND_VERTEX_SOURCE: String =
    terrainMixedGlobeGroundVertexSource(shading = false)

internal val TERRAIN_SHADED_MIXED_GLOBE_GROUND_VERTEX_SOURCE: String =
    terrainMixedGlobeGroundVertexSource(shading = true)

internal val TERRAIN_GLOBE_GROUND_SHADER_PAIR: ShaderPair =
    ShaderPair(vertexSource = TERRAIN_GLOBE_GROUND_VERTEX_SOURCE, fragmentSource = GROUND_FRAGMENT_SOURCE)

internal val TERRAIN_SHADED_GLOBE_GROUND_SHADER_PAIR: ShaderPair = ShaderPair(
    vertexSource = TERRAIN_SHADED_GLOBE_GROUND_VERTEX_SOURCE,
    fragmentSource = GROUND_SHADED_FRAGMENT_SOURCE,
)

private val GLOBE_GROUND_MIXED_SHADER_PAIR: ShaderPair = ShaderPair(
    vertexSource = GLOBE_GROUND_MIXED_VERTEX_SOURCE,
    fragmentSource = GROUND_MIXED_FRAGMENT_SOURCE,
)

/**
 * The globe ground's displacing program and every uniform location it needs, compiled beside the
 * flat one on [TerrainGroundProgram]'s reasoning exactly.
 */
internal class TerrainGlobeGroundProgram(
    val key: ResourceKey,
    val program: Int,
    val unitSphereToClipUniformLocation: Int,
    /**
     * Which part of the bound texture a tile samples (ADR 0057): scale, then u and v offsets.
     *
     * The identity window is what an exact tile gets, so this is written for every tile and the
     * shader carries no branch and no second variant.
     */
    val colourWindowUniformLocation: Int,
    val tileEdgesUniformLocation: Int,
    val tileUvVUniformLocation: Int,
    val textureUniformLocation: Int,
    val radialPerMetreUniformLocation: Int,
    val elevation: GroundElevationUniformLocations,
    /** ADR 0097's per-frame lighting uniforms, present only in a lit twin's program. */
    val lighting: GroundLightingUniformLocations? = null,
    /** ADR 0098's water-mask uniforms, present only in a watered twin's program. */
    val water: GroundWaterUniformLocations? = null,
    /** ADR 0104's edge-strip uniforms, present only in a polar cap twin's program. */
    val cap: GlobeGroundCapUniformLocations? = null,
)

internal class GlobeGroundMixedProgram(
    val key: ResourceKey,
    val program: Int,
    val unitSphereToClipUniformLocation: Int,
    val colourWindowUniformLocation: Int,
    val tileEdgesUniformLocation: Int,
    val tileUvVUniformLocation: Int,
    val textureUniformLocation: Int,
    val blendColourWindowUniformLocation: Int,
    val blendTextureUniformLocation: Int,
    val blendKindUniformLocation: Int,
    val blendParamsUniformLocation: Int,
    val blendFrameSizeUniformLocation: Int,
    val radialPerMetreUniformLocation: Int = -1,
    val elevation: GroundElevationUniformLocations? = null,
    /** ADR 0097's per-frame lighting uniforms, present only in a lit twin's program. */
    val lighting: GroundLightingUniformLocations? = null,
    /** ADR 0098's water-mask uniforms, present only in a watered twin's program. */
    val water: GroundWaterUniformLocations? = null,
    /** ADR 0104's edge-strip uniforms, present only in a polar cap twin's program. */
    val cap: GlobeGroundCapUniformLocations? = null,
)

/**
 * One subdivided grid: `cellsPerSide^2` quads over the unit `(u, v)` square, indexed as triangles.
 *
 * `u` runs west to east and `v` runs **north to south**, the convention [GroundGrid] states once for both
 * grounds
 * so that the shared fragment stage samples row zero of a rendered basemap tile at the tile's north
 * edge in both modes. The grid coordinate is the texture coordinate: a Mercator raster tile's
 * texture is parameterised by Mercator `x`/`y` and so is this grid, which is what keeps the UVs
 * linear while the position is not.
 */
internal class GlobeGroundGrid(
    val cellsPerSide: Int,
    val vertexArray: Int,
    val vertexBuffer: Int,
    val indexBuffer: Int,
    val indexCount: Int,
)

internal class GlobeGroundPipeline(
    val key: ResourceKey,
    val program: Int,
    val unitSphereToClipUniformLocation: Int,
    /**
     * Which part of the bound texture a tile samples (ADR 0057): scale, then u and v offsets.
     *
     * The identity window is what an exact tile gets, so this is written for every tile and the
     * shader carries no branch and no second variant.
     */
    val colourWindowUniformLocation: Int,
    val tileEdgesUniformLocation: Int,
    val tileUvVUniformLocation: Int,
    val textureUniformLocation: Int,
    /** The displacing program this pipeline draws a tile with a DEM through. */
    val terrain: TerrainGlobeGroundProgram,
    val terrainShading: Boolean,
    var mixed: GlobeGroundMixedProgram? = null,
    var terrainMixed: GlobeGroundMixedProgram? = null,
    /**
     * Every grid this pipeline has been asked for, keyed by [GlobeGroundGrid.cellsPerSide].
     *
     * Mutable and owned here because the granularity a frame needs is a function of the camera and
     * is therefore unknown at creation time, and because "shared and cached" is the whole point:
     * [globeGroundGrid] builds one on first use and every later frame at that granularity reuses it.
     * The map is bounded by construction — [globeGroundCellsPerTileSide] returns powers of two up to
     * [MAXIMUM_GLOBE_GROUND_CELLS_PER_TILE_SIDE], so at most eight entries can ever exist.
     */
    val grids: MutableMap<Int, GlobeGroundGrid> = mutableMapOf(),
    /** Which twin every program here is (ADR 0097, ADR 0098); see [GroundPipeline.treatment]. */
    val treatment: GroundTreatment = GroundTreatment.PLAIN,
    /** ADR 0097's per-frame lighting uniforms in [program], present exactly when [lit]. */
    val lighting: GroundLightingUniformLocations? = null,
    /** ADR 0098's water-mask uniforms in [program], present exactly when [treatment] reads water. */
    val water: GroundWaterUniformLocations? = null,
    /**
     * This pipeline's twins by treatment, compiled on first use by [ensureGlobeGroundTwin] and sharing
     * [grids]. Always empty on a twin itself.
     */
    val twins: MutableMap<GroundTreatment, GlobeGroundPipeline> = mutableMapOf(),
    /**
     * Whether every program here is ADR 0104's polar cap twin, drawing only the wedges that close the
     * poles. Such a pipeline draws caps and nothing else, and reads [cap].
     */
    val polarCap: Boolean = false,
    /** ADR 0104's edge-strip uniforms in [program], present exactly when [polarCap]. */
    val cap: GlobeGroundCapUniformLocations? = null,
    /**
     * This pipeline's polar cap twins by treatment, compiled on first use by [ensureGlobeGroundCapTwin]
     * and sharing [grids]. Always empty on any twin itself.
     */
    val capTwins: MutableMap<GroundTreatment, GlobeGroundPipeline> = mutableMapOf(),
) {
    /** Whether every program here is an ADR 0097 lit twin; see [GroundPipeline.lit]. */
    val lit: Boolean get() = treatment.lit

    /** [GroundPipeline.forTreatment]'s globe counterpart. */
    fun forTreatment(treatment: GroundTreatment): GlobeGroundPipeline =
        if (treatment == GroundTreatment.PLAIN) {
            this
        } else {
            requireNotNull(twins[treatment]) {
                "a $treatment globe ground must be drawn with its compiled twin (ADR 0097/0098)"
            }
        }

    /** The polar cap twin a frame of [treatment] draws its caps through (ADR 0104). */
    fun capsForTreatment(treatment: GroundTreatment): GlobeGroundPipeline =
        requireNotNull(capTwins[treatment]) {
            "a $treatment globe ground's polar caps must be drawn with its compiled cap twin (ADR 0104)"
        }
}

internal sealed interface GlobeGroundPipelineResult {
    data class Created(val pipeline: GlobeGroundPipeline) : GlobeGroundPipelineResult

    data class Failed(val failure: FailureDescriptor) : GlobeGroundPipelineResult
}

/** [terrainShading] picks the displacing source, on [createGroundPipeline]'s reasoning exactly. */
internal fun createGlobeGroundPipeline(
    binding: GlBinding,
    dialect: ShaderDialect,
    cache: GlProgramCache,
    deriver: ResourceKeyDeriver = ResourceKeyDeriver(),
    terrainShading: Boolean = false,
): GlobeGroundPipelineResult = buildGlobeGroundPipeline(
    binding = binding,
    dialect = dialect,
    cache = cache,
    deriver = deriver,
    terrainShading = terrainShading,
    treatment = GroundTreatment.PLAIN,
    grids = mutableMapOf(),
    polarCap = false,
)

/** [ensureGroundTwin]'s globe counterpart: compiles [pipeline]'s [treatment] twin on first use. */
internal fun ensureGlobeGroundTwin(
    binding: GlBinding,
    dialect: ShaderDialect,
    cache: GlProgramCache,
    pipeline: GlobeGroundPipeline,
    treatment: GroundTreatment,
    deriver: ResourceKeyDeriver = ResourceKeyDeriver(),
): FailureDescriptor? {
    require(pipeline.treatment == GroundTreatment.PLAIN) { "a twin has no twin of its own" }
    if (treatment == GroundTreatment.PLAIN || pipeline.twins[treatment] != null) return null
    return when (
        val result = buildGlobeGroundPipeline(
            binding = binding,
            dialect = dialect,
            cache = cache,
            deriver = deriver,
            terrainShading = pipeline.terrainShading,
            treatment = treatment,
            grids = pipeline.grids,
            polarCap = false,
        )
    ) {
        is GlobeGroundPipelineResult.Created -> {
            pipeline.twins[treatment] = result.pipeline
            null
        }
        is GlobeGroundPipelineResult.Failed -> result.failure
    }
}

/**
 * Compiles [pipeline]'s ADR 0104 polar cap twin for [treatment] on the first globe frame that draws a
 * cap, or does nothing when it exists. Its programs are the ordinary ones rewritten by
 * [polarCapGlobeGroundShaderPair] before any treatment wraps them, and it shares [pipeline]'s grids.
 */
internal fun ensureGlobeGroundCapTwin(
    binding: GlBinding,
    dialect: ShaderDialect,
    cache: GlProgramCache,
    pipeline: GlobeGroundPipeline,
    treatment: GroundTreatment,
    deriver: ResourceKeyDeriver = ResourceKeyDeriver(),
): FailureDescriptor? {
    require(pipeline.treatment == GroundTreatment.PLAIN && !pipeline.polarCap) { "a twin has no twin of its own" }
    if (pipeline.capTwins[treatment] != null) return null
    return when (
        val result = buildGlobeGroundPipeline(
            binding = binding,
            dialect = dialect,
            cache = cache,
            deriver = deriver,
            terrainShading = pipeline.terrainShading,
            treatment = treatment,
            grids = pipeline.grids,
            polarCap = true,
        )
    ) {
        is GlobeGroundPipelineResult.Created -> {
            pipeline.capTwins[treatment] = result.pipeline
            null
        }
        is GlobeGroundPipelineResult.Failed -> result.failure
    }
}

/** [ensureLitGroundPipeline]'s globe counterpart. */
internal fun ensureLitGlobeGroundPipeline(
    binding: GlBinding,
    dialect: ShaderDialect,
    cache: GlProgramCache,
    pipeline: GlobeGroundPipeline,
    deriver: ResourceKeyDeriver = ResourceKeyDeriver(),
): FailureDescriptor? = ensureGlobeGroundTwin(binding, dialect, cache, pipeline, GroundTreatment.LIT, deriver)

/**
 * The flat globe pair under [treatment]; a lit twin's normals are both the sphere's. A [polarCap] twin
 * (ADR 0104) rewrites the plain sources before the treatment wraps them.
 */
private fun globeGroundShaderPair(treatment: GroundTreatment, polarCap: Boolean): ShaderPair = treatedGroundShaderPair(
    treatment = treatment,
    plain = polarCapGlobeGroundShaderPair(GLOBE_GROUND_SHADER_PAIR, polarCap),
    unshadedFragment = polarCapGlobeGroundFragment(GROUND_FRAGMENT_SOURCE, polarCap),
    geometricNormal = GLOBE_GROUND_UP_GLSL,
    lightNormal = GLOBE_GROUND_UP_GLSL,
)

/**
 * The displacing globe pair, on [terrainGroundShaderPair]'s terms: lit, the unshaded fragment stage
 * is wrapped by the lighting and the diffuse term reads the terrain normal carried into globe-fixed
 * axes when shading is on, while limb darkening and the rim keep the sphere's own normal.
 */
private fun terrainGlobeGroundShaderPair(
    terrainShading: Boolean,
    treatment: GroundTreatment,
    polarCap: Boolean,
): ShaderPair =
    treatedGroundShaderPair(
        treatment = treatment,
        plain = polarCapGlobeGroundShaderPair(
            if (terrainShading) TERRAIN_SHADED_GLOBE_GROUND_SHADER_PAIR else TERRAIN_GLOBE_GROUND_SHADER_PAIR,
            polarCap,
        ),
        unshadedFragment = polarCapGlobeGroundFragment(GROUND_FRAGMENT_SOURCE, polarCap),
        geometricNormal = GLOBE_GROUND_UP_GLSL,
        lightNormal = if (terrainShading) GLOBE_TERRAIN_NORMAL_GLSL else GLOBE_GROUND_UP_GLSL,
        helpers = if (terrainShading) GLOBE_ENU_TO_GLOBE_GLSL else "",
        demGrid = "rengGlobeGroundGrid",
    )

private fun buildGlobeGroundPipeline(
    binding: GlBinding,
    dialect: ShaderDialect,
    cache: GlProgramCache,
    deriver: ResourceKeyDeriver,
    terrainShading: Boolean,
    treatment: GroundTreatment,
    grids: MutableMap<Int, GlobeGroundGrid>,
    polarCap: Boolean,
): GlobeGroundPipelineResult {
    val lit = treatment.lit
    val water = treatment.water
    val flatPair = globeGroundShaderPair(treatment, polarCap)
    val key = deriver.internalPipeline(InternalPipelineRole.GLOBE_GROUND, flatPair).key
    val vertexPlan = scanShaderProfile(flatPair.vertexSource)
        ?: return GlobeGroundPipelineResult.Failed(glOperationFailure(PipelineStage.GPU_RESOURCE, key))
    val fragmentPlan = scanShaderProfile(flatPair.fragmentSource)
        ?: return GlobeGroundPipelineResult.Failed(glOperationFailure(PipelineStage.GPU_RESOURCE, key))

    val program = when (
        val result = cache.getOrCompile(binding, dialect, key, vertexPlan, fragmentPlan)
    ) {
        is GlProgramResult.Linked -> result.program
        is GlProgramResult.Failed -> return GlobeGroundPipelineResult.Failed(result.failure)
    }

    val terrainPair = terrainGlobeGroundShaderPair(terrainShading, treatment, polarCap)
    val terrainKey = deriver
        .internalPipeline(InternalPipelineRole.TERRAIN_GLOBE_GROUND, terrainPair)
        .key
    val terrainVertexPlan = scanShaderProfile(terrainPair.vertexSource)
        ?: return GlobeGroundPipelineResult.Failed(glOperationFailure(PipelineStage.GPU_RESOURCE, terrainKey))
    val terrainFragmentPlan = if (terrainPair.fragmentSource != flatPair.fragmentSource) {
        scanShaderProfile(terrainPair.fragmentSource)
            ?: return GlobeGroundPipelineResult.Failed(
                glOperationFailure(PipelineStage.GPU_RESOURCE, terrainKey),
            )
    } else {
        fragmentPlan
    }
    val terrainProgram = when (
        val result = cache.getOrCompile(binding, dialect, terrainKey, terrainVertexPlan, terrainFragmentPlan)
    ) {
        is GlProgramResult.Linked -> result.program
        is GlProgramResult.Failed -> return GlobeGroundPipelineResult.Failed(result.failure)
    }

    return GlobeGroundPipelineResult.Created(
        GlobeGroundPipeline(
            key = key,
            program = program,
            unitSphereToClipUniformLocation = binding.getUniformLocation(
                program,
                GLOBE_GROUND_UNIT_SPHERE_TO_CLIP_UNIFORM_NAME,
            ),
            tileEdgesUniformLocation = binding.getUniformLocation(
                program,
                GLOBE_GROUND_TILE_EDGES_UNIFORM_NAME,
            ),
            tileUvVUniformLocation = binding.getUniformLocation(
                program,
                GLOBE_GROUND_TILE_UV_V_UNIFORM_NAME,
            ),
            textureUniformLocation = binding.getUniformLocation(program, GROUND_TEXTURE_UNIFORM_NAME),
            colourWindowUniformLocation = binding.getUniformLocation(
                program,
                GROUND_COLOUR_WINDOW_UNIFORM_NAME,
            ),
            terrain = TerrainGlobeGroundProgram(
                key = terrainKey,
                program = terrainProgram,
                unitSphereToClipUniformLocation = binding.getUniformLocation(
                    terrainProgram,
                    GLOBE_GROUND_UNIT_SPHERE_TO_CLIP_UNIFORM_NAME,
                ),
                tileEdgesUniformLocation = binding.getUniformLocation(
                    terrainProgram,
                    GLOBE_GROUND_TILE_EDGES_UNIFORM_NAME,
                ),
                tileUvVUniformLocation = binding.getUniformLocation(
                    terrainProgram,
                    GLOBE_GROUND_TILE_UV_V_UNIFORM_NAME,
                ),
                textureUniformLocation = binding.getUniformLocation(
                    terrainProgram,
                    GROUND_TEXTURE_UNIFORM_NAME,
                ),
                colourWindowUniformLocation = binding.getUniformLocation(
                    terrainProgram,
                    GROUND_COLOUR_WINDOW_UNIFORM_NAME,
                ),
                radialPerMetreUniformLocation = binding.getUniformLocation(
                    terrainProgram,
                    GLOBE_GROUND_RADIAL_PER_METRE_UNIFORM_NAME,
                ),
                elevation = resolveGroundElevationUniforms(binding, terrainProgram),
                lighting = if (lit) resolveGroundLightingUniforms(binding, terrainProgram) else null,
                water = if (water) resolveGroundWaterUniforms(binding, terrainProgram) else null,
                cap = if (polarCap) resolveGlobeGroundCapUniforms(binding, terrainProgram) else null,
            ),
            terrainShading = terrainShading,
            grids = grids,
            treatment = treatment,
            lighting = if (lit) resolveGroundLightingUniforms(binding, program) else null,
            water = if (water) resolveGroundWaterUniforms(binding, program) else null,
            polarCap = polarCap,
            cap = if (polarCap) resolveGlobeGroundCapUniforms(binding, program) else null,
        ),
    )
}

/**
 * Deletes the program and **every** cached grid.
 *
 * Each grid's element array buffer is deleted explicitly rather than left to its vertex array, for
 * the reason [deleteUploadedPrimitive] already records: deleting a VAO frees the VAO object alone,
 * never the buffers whose bindings it recorded.
 */
internal fun deleteGlobeGroundPipeline(
    binding: GlBinding,
    cache: GlProgramCache,
    pipeline: GlobeGroundPipeline,
) {
    pipeline.grids.values.forEach { grid ->
        binding.deleteVertexArrays(1, intArrayOf(grid.vertexArray))
        binding.deleteBuffers(2, intArrayOf(grid.vertexBuffer, grid.indexBuffer))
    }
    pipeline.grids.clear()
    deleteGlobeGroundPrograms(binding, cache, pipeline)
    // The twins share the grids just released, so only their programs remain to delete.
    pipeline.twins.values.forEach { twin -> deleteGlobeGroundPrograms(binding, cache, twin) }
    pipeline.twins.clear()
    pipeline.capTwins.values.forEach { twin -> deleteGlobeGroundPrograms(binding, cache, twin) }
    pipeline.capTwins.clear()
}

private fun deleteGlobeGroundPrograms(binding: GlBinding, cache: GlProgramCache, pipeline: GlobeGroundPipeline) {
    cache.remove(pipeline.key)?.let { binding.deleteProgram(it) }
    cache.remove(pipeline.terrain.key)?.let { binding.deleteProgram(it) }
    pipeline.mixed?.let { mixed -> cache.remove(mixed.key)?.let { binding.deleteProgram(it) } }
    pipeline.terrainMixed?.let { mixed -> cache.remove(mixed.key)?.let { binding.deleteProgram(it) } }
}

/** Compiles ADR 0086's two globe mixed variants on the first blended globe frame. */
internal fun ensureGlobeGroundMixedPrograms(
    binding: GlBinding,
    dialect: ShaderDialect,
    cache: GlProgramCache,
    pipeline: GlobeGroundPipeline,
    deriver: ResourceKeyDeriver = ResourceKeyDeriver(),
): FailureDescriptor? {
    if (pipeline.mixed != null && pipeline.terrainMixed != null) return null
    val mixedPair = treatedGroundShaderPair(
        treatment = pipeline.treatment,
        plain = polarCapGlobeGroundShaderPair(GLOBE_GROUND_MIXED_SHADER_PAIR, pipeline.polarCap),
        unshadedFragment = polarCapGlobeGroundFragment(GROUND_MIXED_FRAGMENT_SOURCE, pipeline.polarCap),
        geometricNormal = GLOBE_GROUND_UP_GLSL,
        lightNormal = GLOBE_GROUND_UP_GLSL,
    )
    val mixedKey = deriver.internalPipeline(
        role = InternalPipelineRole.GROUND_MIXED,
        shaderPair = mixedPair,
    ).key
    val vertexPlan = scanShaderProfile(mixedPair.vertexSource)
        ?: return glOperationFailure(PipelineStage.GPU_RESOURCE, mixedKey)
    val mixedFragmentPlan = scanShaderProfile(mixedPair.fragmentSource)
        ?: return glOperationFailure(PipelineStage.GPU_RESOURCE, mixedKey)
    if (pipeline.mixed == null) {
        val program = when (
            val result = cache.getOrCompile(
                binding = binding,
                dialect = dialect,
                key = mixedKey,
                vertexPlan = vertexPlan,
                fragmentPlan = mixedFragmentPlan,
            )
        ) {
            is GlProgramResult.Linked -> result.program
            is GlProgramResult.Failed -> return result.failure
        }
        pipeline.mixed = globeGroundMixedProgram(
            binding = binding,
            key = mixedKey,
            program = program,
            treatment = pipeline.treatment,
            polarCap = pipeline.polarCap,
        )
    }

    val terrainMixedPair = treatedGroundShaderPair(
        treatment = pipeline.treatment,
        plain = polarCapGlobeGroundShaderPair(
            ShaderPair(
                vertexSource = if (pipeline.terrainShading) {
                    TERRAIN_SHADED_MIXED_GLOBE_GROUND_VERTEX_SOURCE
                } else {
                    TERRAIN_MIXED_GLOBE_GROUND_VERTEX_SOURCE
                },
                fragmentSource = if (pipeline.terrainShading) {
                    GROUND_SHADED_MIXED_FRAGMENT_SOURCE
                } else {
                    GROUND_MIXED_FRAGMENT_SOURCE
                },
            ),
            pipeline.polarCap,
        ),
        unshadedFragment = polarCapGlobeGroundFragment(GROUND_MIXED_FRAGMENT_SOURCE, pipeline.polarCap),
        geometricNormal = GLOBE_GROUND_UP_GLSL,
        lightNormal = if (pipeline.terrainShading) GLOBE_TERRAIN_NORMAL_GLSL else GLOBE_GROUND_UP_GLSL,
        helpers = if (pipeline.terrainShading) GLOBE_ENU_TO_GLOBE_GLSL else "",
        demGrid = "rengGlobeGroundGrid",
    )
    val terrainMixedKey = deriver.internalPipeline(
        role = InternalPipelineRole.GROUND_MIXED,
        shaderPair = terrainMixedPair,
    ).key
    val terrainVertexPlan = scanShaderProfile(terrainMixedPair.vertexSource)
        ?: return glOperationFailure(PipelineStage.GPU_RESOURCE, terrainMixedKey)
    val terrainFragmentPlan = scanShaderProfile(terrainMixedPair.fragmentSource)
        ?: return glOperationFailure(PipelineStage.GPU_RESOURCE, terrainMixedKey)
    if (pipeline.terrainMixed == null) {
        val program = when (
            val result = cache.getOrCompile(
                binding = binding,
                dialect = dialect,
                key = terrainMixedKey,
                vertexPlan = terrainVertexPlan,
                fragmentPlan = terrainFragmentPlan,
            )
        ) {
            is GlProgramResult.Linked -> result.program
            is GlProgramResult.Failed -> return result.failure
        }
        pipeline.terrainMixed = globeGroundMixedProgram(
            binding = binding,
            key = terrainMixedKey,
            program = program,
            terrain = true,
            treatment = pipeline.treatment,
            polarCap = pipeline.polarCap,
        )
    }
    return null
}

private fun globeGroundMixedProgram(
    binding: GlBinding,
    key: ResourceKey,
    program: Int,
    terrain: Boolean = false,
    treatment: GroundTreatment = GroundTreatment.PLAIN,
    polarCap: Boolean = false,
): GlobeGroundMixedProgram = GlobeGroundMixedProgram(
    key = key,
    program = program,
    unitSphereToClipUniformLocation = binding.getUniformLocation(
        program,
        GLOBE_GROUND_UNIT_SPHERE_TO_CLIP_UNIFORM_NAME,
    ),
    colourWindowUniformLocation = binding.getUniformLocation(program, GROUND_COLOUR_WINDOW_UNIFORM_NAME),
    tileEdgesUniformLocation = binding.getUniformLocation(program, GLOBE_GROUND_TILE_EDGES_UNIFORM_NAME),
    tileUvVUniformLocation = binding.getUniformLocation(program, GLOBE_GROUND_TILE_UV_V_UNIFORM_NAME),
    textureUniformLocation = binding.getUniformLocation(program, GROUND_TEXTURE_UNIFORM_NAME),
    blendColourWindowUniformLocation = binding.getUniformLocation(
        program,
        GROUND_BLEND_COLOUR_WINDOW_UNIFORM_NAME,
    ),
    blendTextureUniformLocation = binding.getUniformLocation(program, GROUND_BLEND_TEXTURE_UNIFORM_NAME),
    blendKindUniformLocation = binding.getUniformLocation(program, GROUND_BLEND_KIND_UNIFORM_NAME),
    blendParamsUniformLocation = binding.getUniformLocation(program, GROUND_BLEND_PARAMS_UNIFORM_NAME),
    blendFrameSizeUniformLocation = binding.getUniformLocation(program, GROUND_BLEND_FRAME_SIZE_UNIFORM_NAME),
    radialPerMetreUniformLocation = if (terrain) {
        binding.getUniformLocation(program, GLOBE_GROUND_RADIAL_PER_METRE_UNIFORM_NAME)
    } else {
        -1
    },
    elevation = if (terrain) resolveGroundElevationUniforms(binding, program) else null,
    lighting = if (treatment.lit) resolveGroundLightingUniforms(binding, program) else null,
    water = if (treatment.water) resolveGroundWaterUniforms(binding, program) else null,
    cap = if (polarCap) resolveGlobeGroundCapUniforms(binding, program) else null,
)

/**
 * The grid for [cellsPerSide], built once and reused forever after.
 *
 * Building GL objects on the draw path is unusual in this codebase and is deliberate here: the
 * granularity a frame needs follows the camera, so it cannot be known when the renderer is set up,
 * and eagerly building all eight possible grids would allocate about 350 KB of buffers a session may
 * never touch. This is `createTileMesh`'s own arrangement.
 */
internal fun globeGroundGrid(
    binding: GlBinding,
    pipeline: GlobeGroundPipeline,
    cellsPerSide: Int,
): GlobeGroundGrid {
    require(cellsPerSide in 1..MAXIMUM_GLOBE_GROUND_CELLS_PER_TILE_SIDE) {
        "a globe ground grid needs between one and $MAXIMUM_GLOBE_GROUND_CELLS_PER_TILE_SIDE cells a side"
    }
    pipeline.grids[cellsPerSide]?.let { return it }

    val names = IntArray(1)
    binding.genVertexArrays(1, names)
    val vertexArray = names[0]
    binding.genBuffers(1, names)
    val vertexBuffer = names[0]
    binding.bindVertexArray(vertexArray)
    binding.bindBuffer(GL_ARRAY_BUFFER, vertexBuffer)
    val vertices = littleEndianBytes(globeGroundGridVertices(cellsPerSide))
    binding.bufferData(GL_ARRAY_BUFFER, vertices.size, vertices, GL_STATIC_DRAW)
    binding.enableVertexAttribArray(0)
    binding.vertexAttribPointer(0, 2, GL_FLOAT, false, GLOBE_GROUND_STRIDE_BYTES, 0)

    binding.genBuffers(1, names)
    val indexBuffer = names[0]
    // Bound while the vertex array is bound, and never unbound: the element array buffer binding is
    // vertex-array state, so re-binding the VAO at draw time restores it.
    binding.bindBuffer(GL_ELEMENT_ARRAY_BUFFER, indexBuffer)
    val indices = globeGroundGridIndices(cellsPerSide)
    val indexBytes = littleEndianShortBytes(indices)
    binding.bufferData(GL_ELEMENT_ARRAY_BUFFER, indexBytes.size, indexBytes, GL_STATIC_DRAW)

    val grid = GlobeGroundGrid(
        cellsPerSide = cellsPerSide,
        vertexArray = vertexArray,
        vertexBuffer = vertexBuffer,
        indexBuffer = indexBuffer,
        indexCount = indices.size,
    )
    pipeline.grids[cellsPerSide] = grid
    return grid
}

/**
 * The grid's `(u, v)` pairs, row-major from the north-west corner: `(cellsPerSide + 1)^2` vertices.
 *
 * Each coordinate is `index / cellsPerSide` evaluated in `Float`, so the four boundary values are
 * **exactly** `0` and `1`. That exactness is load-bearing rather than tidy: the vertex shader
 * reconstructs a vertex's longitude as `mix(west, east, u)`, and `mix` returns its endpoint exactly
 * at `u = 0` and `u = 1`. Two tiles sharing an edge are handed the identical `Float` for it by
 * [globeGroundTileEdges], so their shared vertices land on the identical position and the seam is
 * closed by construction rather than by a border ring, a skirt or half a pixel of padding — the
 * three mechanisms the field uses instead (`docs/research/2026-08-28-g-globe-prior-art.md`, Q7).
 */
internal fun globeGroundGridVertices(cellsPerSide: Int): FloatArray =
    groundGridVertices(cellsPerSide)

/**
 * The grid's triangles, two per cell, wound **counter-clockwise as seen from outside the sphere**.
 *
 * That winding is the whole of ADR 0038's globe mechanism: the far hemisphere is exactly the
 * back-facing set, and `drawFrame` has already established `GL_CCW` and `GL_BACK` scene-wide. Seen
 * from outside with north up, east is to the right and `v` grows downward, so the naive
 * `(i, j), (i + 1, j), (i, j + 1)` order is clockwise and would cull the near hemisphere while
 * drawing the far one — a mirror-image globe that looks plausible in a single-tile fixture.
 */
internal fun globeGroundGridIndices(cellsPerSide: Int): ShortArray =
    groundGridIndices(cellsPerSide)

/**
 * One basemap tile's edges in the shader's own coordinates: `(west, east, north, south)` as
 * `(longitude, longitude, isometric latitude, isometric latitude)` in radians.
 *
 * This is the CPU half of the expression [com.rohittp.reng.internal.projection.unitSphereDirection]
 * evaluates: `psi = PI * (1 - 2y)` and `lambda = PI * (2x - 1)`, in `Double`, from the tile's own
 * exact rational coordinates. Two neighbours are handed the identical `Float` for the edge they
 * share, because `(unwrappedX + 1) / 2^lod` and the neighbour's `unwrappedX / 2^lod` are the same
 * `Double`.
 *
 * **Two endpoints per axis rather than an origin and a span, and the reason is the shader rather
 * than this function.** Spelling the same thing `origin + span * u` on the CPU would be harmless:
 * over 1,144 sampled tiles across every LOD the two `Double` results differ 196 times and the
 * narrowed `Float` results differ **never**. Spelling it that way in the *shader* is not harmless,
 * because there the multiply-add happens in `highp float` against a longitude near `PI`: at `u = 1`
 * it lands up to `2.384 x 10^-7` radians away from the neighbour's own west edge, which is 0.02
 * logical pixels of crack at zoom 10 and **5.09 at zoom 18**. `mix(west, east, u)` returns its
 * endpoints exactly, so the shared vertices coincide instead — no border ring, no skirt and no half
 * pixel of padding, which are the three mechanisms the field uses instead.
 *
 * **[unwrappedX] is wrapped here, exactly as [unitSphereDirection] wraps its Mercator `x`**: a
 * sphere has no world copies, so a tile in copy 3 draws where copy 0's does. The east edge is then
 * carried a full turn past the west one when the wrap would otherwise fold it back, so a tile
 * spanning the antimeridian stays a tile rather than becoming the rest of the planet.
 */
internal fun globeGroundTileEdges(lod: Int, tileY: Long, unwrappedX: Long): FloatArray {
    require(lod >= 0) { "a basemap tile's lod is never negative" }
    val tileCount = (1L shl lod).toDouble()
    val westMercatorX = unwrappedX.toDouble() / tileCount
    val eastMercatorX = (unwrappedX.toDouble() + 1.0) / tileCount
    val westLongitude = mercatorXLongitudeRadians(westMercatorX)
    val unwrappedEastLongitude = mercatorXLongitudeRadians(eastMercatorX)
    val eastLongitude =
        if (unwrappedEastLongitude > westLongitude) unwrappedEastLongitude
        else unwrappedEastLongitude + 2.0 * PI
    return floatArrayOf(
        westLongitude.toFloat(),
        eastLongitude.toFloat(),
        (PI * (1.0 - 2.0 * (tileY.toDouble() / tileCount))).toFloat(),
        (PI * (1.0 - 2.0 * ((tileY.toDouble() + 1.0) / tileCount))).toFloat(),
    )
}

/**
 * The isometric latitude standing in for a pole, and why a finite number is the exact answer.
 *
 * A pole is `psi = infinity`, which no uniform can carry. But the shader's own identity closes the
 * gap: it forms `t = exp(psi)` and then `sin(latitude) = (t^2 - 1) / (t^2 + 1)`. At `psi = 20`,
 * `t^2` is `2.35 x 10^17`, so in `highp float` the `-1` and `+1` are both lost to rounding and the
 * quotient is **exactly** `1.0` -- the pole, bit for bit, with no branch and no second formulation.
 * The residual is `cos(latitude) = 2t / t^2 = 4.1 x 10^-9` radians, which is 2.6 centimetres on
 * Earth. `exp(20)` is `4.9 x 10^8` and its square is nowhere near `float`'s ceiling, so nothing
 * overflows; the southern cap evaluates `exp(-20)` instead and loses nothing at all.
 */
internal const val POLAR_CAP_ISOMETRIC_LATITUDE: Float = 20.0f

/**
 * The wedge that closes a pole, for a top- or bottom-row tile whose [tileEdges] these reuse.
 *
 * **Web Mercator stops at 85.0511 degrees**, so the cap above it has no tile and, on a globe, no
 * pixels either -- a hole a flat map can never show because the region is not in frame at all.
 * Measured before this existed: 783 pixels of the harness's clear colour enclosed by the sphere at
 * zoom 2, a notch widening from 14 to 56 pixels across 24 rows.
 *
 * **The longitudes are the tile's own `Float`s, passed through untouched.** That is the whole reason
 * this takes [tileEdges] rather than recomputing from `lod` and `unwrappedX`: a cap sharing an edge
 * with its tile must share the *same* number, not an equal one, or the crack that
 * [globeGroundTileEdges] documents at 5.09 logical pixels reappears along every cap seam. Adjacent
 * caps meet for the same reason, since neighbouring tiles already agree on the longitude between
 * them.
 *
 * North stays at the grid's `v = 0` end in both directions, so a cap winds exactly as a tile does
 * and ADR 0038's far-hemisphere cull removes the far one with no special case.
 */
internal fun globeGroundPolarCapEdges(tileEdges: FloatArray, north: Boolean): FloatArray {
    require(tileEdges.size == 4) { "a globe ground tile carries four edges" }
    return if (north) {
        floatArrayOf(tileEdges[0], tileEdges[1], POLAR_CAP_ISOMETRIC_LATITUDE, tileEdges[2])
    } else {
        floatArrayOf(tileEdges[0], tileEdges[1], tileEdges[3], -POLAR_CAP_ISOMETRIC_LATITUDE)
    }
}

private fun mercatorXLongitudeRadians(mercatorX: Double): Double =
    PI * (2.0 * (mercatorX - floor(mercatorX)) - 1.0)

/**
 * One globe ground tile instance ready to draw: its four edges from [globeGroundTileEdges] and its
 * already-uploaded GL texture name.
 *
 * There is no per-tile matrix, which is the point. A Mercator ground tile carries a whole
 * model-view-projection because its geometry is a unit square that has to be moved and scaled into
 * place; a globe ground tile's geometry is fixed by where it is on the sphere, so its identity fits
 * in one `vec4` and every tile in the frame shares one uploaded matrix.
 */
internal class ResolvedGlobeGroundTile(
    val edges: FloatArray,
    val texture: Int,
    /**
     * Which part of [texture] this tile samples; the whole of it unless the tile is provisional
     * (ADR 0057).
     *
     * Applied to the uv the shader has already built, **after** [uvV]'s polar-cap collapse, so a cap
     * wedge lands on this window's own edge rather than the whole texture's.
     */
    val colourWindow: GroundTileWindow = GroundTileWindow.WHOLE,
    /** ADR 0086's paired target-style texture, present on every tile of a blended frame. */
    val blendTexture: Int? = null,
    /** Which part of [blendTexture] to sample when its style is provisional (ADR 0057/0086). */
    val blendColourWindow: GroundTileWindow = GroundTileWindow.WHOLE,
    /**
     * This tile's DEM and the window it reads, or `null` when the frame has no terrain or Rentile
     * returned no DEM for this tile (ADR 0041: that tile draws flat rather than failing the frame).
     *
     * A polar cap wedge carries its own tile's window with `v` collapsed onto the edge it hangs
     * from, for the same reason [uvV] collapses: the cap is outside the Mercator domain entirely, so
     * every elevation it can honestly claim is the one at the tile's own last row.
     */
    val elevation: GroundTileDem? = null,
    /**
     * Which rows of [texture] this quad samples, as `(v at the north edge, v at the south edge)`.
     *
     * `(0, 1)` for an ordinary tile, which is the whole texture and the only value that existed
     * before polar caps. A cap wedge pins both to the same row -- `(0, 0)` at the north pole and
     * `(1, 1)` at the south -- so the tile's own edge texels stretch over the cap. That is why the
     * ground sampler's `GL_CLAMP_TO_EDGE` is load-bearing here rather than incidental: `v = 0` under
     * linear filtering samples half a texel outside the texture, and `GL_REPEAT` would fetch the
     * opposite pole's row.
     */
    val uvV: FloatArray = ORDINARY_TILE_UV_V,
    /** ADR 0098's water mask for this tile; see [ResolvedGroundTile.waterMask]. */
    val waterMask: Int? = null,
    /** Which part of [waterMask] this tile occupies, applied after [uvV]'s collapse like the colour's. */
    val waterWindow: GroundTileWindow = GroundTileWindow.WHOLE,
    /**
     * ADR 0104's edge strips for a polar cap wedge drawn through a cap twin, or `null` -- for a cap,
     * when no strip resolved this frame and it draws its collapsed edge; never read for a tile.
     */
    val polarCapStrips: GlobePolarCapStrips? = null,
    /** ADR 0113's Web Mercator address for the waves' origin; `null` for a polar cap, which draws none. */
    val waveAddress: GroundWaveAddress? = null,
) {
    init {
        require(edges.size == 4) { "a globe ground tile carries four edges" }
        require(uvV.size == 2) { "a globe ground tile carries two texture v coordinates" }
    }
}

internal val ORDINARY_TILE_UV_V: FloatArray = floatArrayOf(0.0f, 1.0f)
internal val NORTH_POLAR_CAP_UV_V: FloatArray = floatArrayOf(0.0f, 0.0f)
internal val SOUTH_POLAR_CAP_UV_V: FloatArray = floatArrayOf(1.0f, 1.0f)

/**
 * The one matrix the globe ground uploads: a **unit sphere direction** to clip space.
 *
 * [globeFixedViewProjection] already writes the composition order once and takes a globe-fixed
 * position; folding the radius in as a scale here is what lets the vertex shader emit a unit
 * direction and nothing larger, and keeps the radius in `Double` until the single narrowing every
 * other compose function in this package performs.
 *
 * Altitude zero is **no longer** baked in, and this matrix did not change to say so.
 * [TERRAIN_GLOBE_GROUND_VERTEX_SOURCE] emits `direction * (1 + metres * radialPerMetre)` instead of
 * a unit direction, so the radial scale is per vertex while the radius stays here, per frame and in
 * `Double` until this one narrowing. That split is deliberate: moving the radius itself into a
 * `Float` uniform is the obvious reading of "per vertex" and would quantise a zoom-22 radius of
 * `3.9 x 10^9` to about 234 logical pixels, discarding the measurement this file's own KDoc records.
 */
internal fun composeGlobeGroundUnitSphereToClip(camera: ResolvedGlobeCamera): FloatArray {
    val radius = camera.radiusLogicalPixels
    val radialScale = DoubleMatrix4.rowMajor(
        radius, 0.0, 0.0, 0.0,
        0.0, radius, 0.0, 0.0,
        0.0, 0.0, radius, 0.0,
        0.0, 0.0, 0.0, 1.0,
    )
    return (globeFixedViewProjection(camera) * radialScale).toColumnMajorFloatArray()
}

/**
 * How far a chord spanning one grid cell departs from the sphere it is standing in for, in logical
 * pixels, for a cell of [cellAngleRadians] on a globe of [radiusLogicalPixels].
 *
 * Two errors, and the second is the one a reader will not expect.
 *
 * - The **chord sagitta**, `R * (1 - cos(theta / 2))`, written exactly rather than as `R theta^2 /
 *   8` because at zoom 0 a single-cell tile spans the whole planet and the small-angle form is
 *   nonsense there.
 * - The **Gudermannian warp**. A cell's corners sit at the right latitudes, but a point halfway down
 *   it in Mercator `y` is drawn halfway along the chord, and `phi(psi)` is not linear: the error is
 *   `R * cos phi * sin phi * dpsi^2 / 8`, at most `R * dpsi^2 / 16` over all latitudes. This one has
 *   no counterpart in a flat renderer at all, and near the poles it is the **larger** of the two —
 *   its ratio to the north-south sagitta is `tan phi`, which is 11 at the Mercator clip.
 *
 * Their sum is what a granularity has to beat. Both are world-space displacements at unit
 * perspective scale, which is the right frame for the criterion: a tile near the camera projects
 * about one-to-one, and a tile out at the horizon has the same world error scaled *down* by
 * perspective.
 */
internal fun globeGroundCellDeviationLogicalPixels(
    radiusLogicalPixels: Double,
    cellAngleRadians: Double,
): Double = radiusLogicalPixels *
    ((1.0 - cos(cellAngleRadians / 2.0)) + cellAngleRadians * cellAngleRadians / 16.0)

/**
 * How many cells a side the ground grid needs so that no cell departs from the sphere by more than
 * [toleranceLogicalPixels], for tiles spanning [tileSpanRadians] on a globe of
 * [radiusLogicalPixels].
 *
 * **The camera bounds the work, not the world** — the spec's rule for the ground and for a
 * `Geometry` alike. Both arguments are camera-derived: the radius is
 * [ResolvedGlobeCamera.radiusLogicalPixels], which carries the zoom, and the span is the frame's
 * one selected LOD. The result falls from 64 at zoom 0 to 1 above zoom 11, halving every second
 * zoom level, and rises to the [MAXIMUM_GLOBE_GROUND_CELLS_PER_TILE_SIDE] cap when a source's
 * maximum zoom forces the frame to draw tiles far coarser than the camera.
 *
 * **One granularity for the whole frame, never one per tile.** MapLibre's most expensive globe bug
 * was two meshes sharing an edge at different granularities, and the rule that came out of it is
 * still a comment in its source: any two meshes that share an edge on the sphere must be subdivided
 * identically or a sliver of background shows through. RenG selects one LOD per frame, so one
 * granularity per frame is the whole of that obligation.
 *
 * **Why half a logical pixel.** A deviation under half a pixel cannot move a sample point into a
 * different pixel, and rounding up to a power of two means the granularity actually chosen beats it
 * by 2x to 4x. It is not a tuned constant: the readback suite renders the fixture at every
 * granularity from 1 to 128 and reports how many pixels each disagrees with the 128 reference over,
 * which is what turns "half a pixel" from a preference into a measurement.
 */
internal fun globeGroundCellsPerTileSide(
    radiusLogicalPixels: Double,
    tileSpanRadians: Double,
    toleranceLogicalPixels: Double = GLOBE_GROUND_DEVIATION_TOLERANCE_LOGICAL_PIXELS,
): Int {
    require(radiusLogicalPixels > 0.0) { "a globe has a positive radius" }
    require(tileSpanRadians > 0.0) { "a basemap tile spans a positive angle" }
    require(toleranceLogicalPixels > 0.0) { "a deviation tolerance is positive" }
    var cells = 1
    while (cells < MAXIMUM_GLOBE_GROUND_CELLS_PER_TILE_SIDE &&
        globeGroundCellDeviationLogicalPixels(
            radiusLogicalPixels,
            tileSpanRadians / cells.toDouble(),
        ) > toleranceLogicalPixels
    ) {
        cells *= 2
    }
    return cells
}

/** [globeGroundCellsPerTileSide] for the frame [camera] is looking at, whose tiles are at [lod]. */
internal fun globeGroundCellsPerTileSide(camera: ResolvedGlobeCamera, lod: Int): Int {
    require(lod >= 0) { "a basemap tile's lod is never negative" }
    return globeGroundCellsPerTileSide(
        radiusLogicalPixels = camera.radiusLogicalPixels,
        tileSpanRadians = 2.0 * PI / (1L shl lod).toDouble(),
    )
}

/**
 * Draws [tiles] as the frame's ground on a sphere, in the order given, from the one grid at
 * [cellsPerTileSide].
 *
 * **The pass state is [drawGround]'s, arm for arm.** Blend, depth test and depth mask are
 * established here for the reasons ADRs 0027 and 0039 and [drawGround] already record -- including
 * the conditional write: the globe's ground writes depth exactly when this frame's ground is
 * displaced, because terrain lands in both projections and a rule that held in one of them would be
 * two pictures of the same world. The cull enable is ADR 0038's globe arm: the far hemisphere is
 * exactly the back-facing set once the grid winds consistently, so `GL_CULL_FACE` removes it with no
 * depth involvement. `drawFrame` has established `frontFace(GL_CCW)` and `cullFace(GL_BACK)`
 * scene-wide and the ground is the first pass inside it, so neither the mode nor the winding is
 * restated.
 *
 * **What is not here is a `ProjectionMode`.** [drawGround]'s exhaustive `when` exists because one
 * function serves both modes with one geometry; this function is only ever the globe's, and a
 * parameter whose only legal value is `GLOBE` would be a mode that could be got wrong rather than a
 * decision. The seam between the two entry points — which one a `GLOBE` frame reaches — is task 10's
 * to close, and until it does, nothing in production calls this.
 *
 * The matrix is uploaded **once**, before the loop: every tile shares it, and the per-tile upload is
 * one `vec4`. That is the whole economy the shared grid buys.
 */
internal fun drawGlobeGround(
    binding: GlBinding,
    pipeline: GlobeGroundPipeline,
    tiles: List<ResolvedGlobeGroundTile>,
    unitSphereToClip: FloatArray,
    cellsPerTileSide: Int,
    elevation: GlobeGroundElevationFrame? = null,
    blend: GroundBlendFrame? = null,
    lighting: GroundLightingFrame? = null,
    water: GroundWaterFrame? = null,
    /**
     * Whether the pass writes depth, when the caller decides it for a ground drawn in two calls -- ADR
     * 0104's tiles, then their caps through the cap twin -- so both halves take the frame's one answer.
     * `null` derives it from [tiles] alone, as every single-call ground does.
     */
    writeDepth: Boolean? = null,
) {
    require(unitSphereToClip.size == 16) { "a model-view-projection matrix carries sixteen values" }
    if (tiles.isEmpty()) return
    require(tiles.all { tile -> (tile.blendTexture != null) == (blend != null) }) {
        "every tile in an ADR 0086 blended globe ground carries exactly one paired target texture"
    }
    require((lighting != null) == pipeline.lit) {
        "a lit globe ground draws through the lit twin and an unlit one through the ordinary pipeline"
    }
    require((water != null) == pipeline.treatment.water) {
        "a watered globe ground draws through a watered twin and only a watered ground does (ADR 0098)"
    }

    val grid = globeGroundGrid(binding, pipeline, cellsPerTileSide)
    binding.bindVertexArray(grid.vertexArray)
    binding.enable(GL_BLEND)
    binding.blendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD)
    binding.blendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
    binding.enable(GL_DEPTH_TEST)
    // [drawGround]'s rule exactly, and derived the same way: each tile's own answer resolved once,
    // the frame's answer `any` over it, so the mask and the per-tile program switch cannot disagree.
    // A polar cap carries its own tile's DEM, so a displaced cap is a displaced frame here too.
    val tileElevations = tiles.map { if (elevation == null) null else it.elevation }
    binding.depthMask(writeDepth ?: tileElevations.any { it != null })
    binding.enable(GL_CULL_FACE)

    // [drawGround]'s arrangement exactly: the two programs interleave in [tiles] order rather than
    // being partitioned, so a single absent DEM flattens one tile without reordering the ground, and
    // the frame's one matrix is re-uploaded on each switch because a uniform belongs to whichever
    // program was current when it was set.
    var displacing: Boolean? = null
    tiles.forEachIndexed { index, tile ->
        val tileElevation = tileElevations[index]
        val wantsDisplacement = tileElevation != null
        val mixedProgram = if (blend == null) {
            null
        } else {
            requireNotNull(if (wantsDisplacement) pipeline.terrainMixed else pipeline.mixed) {
                "mixed programs must be compiled before an ADR 0086 blended globe ground draw"
            }
        }
        if (displacing != wantsDisplacement) {
            displacing = wantsDisplacement
            val matrixLocation = if (mixedProgram != null) {
                val blendFrame = requireNotNull(blend)
                binding.useProgram(mixedProgram.program)
                if (mixedProgram.textureUniformLocation >= 0) {
                    binding.uniform1i(mixedProgram.textureUniformLocation, GLOBE_GROUND_PRIMARY_TEXTURE_UNIT)
                }
                if (mixedProgram.blendTextureUniformLocation >= 0) {
                    binding.uniform1i(
                        mixedProgram.blendTextureUniformLocation,
                        globeGroundBlendTextureUnit(wantsDisplacement = wantsDisplacement),
                    )
                }
                bindGlobeGroundBlendMask(
                    binding = binding,
                    program = mixedProgram,
                    mask = blendFrame.mask,
                    frameWidth = blendFrame.frameWidth,
                    frameHeight = blendFrame.frameHeight,
                )
                if (wantsDisplacement) {
                    if (mixedProgram.radialPerMetreUniformLocation >= 0) {
                        binding.uniform1f(
                            mixedProgram.radialPerMetreUniformLocation,
                            requireNotNull(elevation).radialMultiplePerMetre,
                        )
                    }
                    bindGroundElevationFrame(
                        binding = binding,
                        locations = requireNotNull(mixedProgram.elevation),
                        dem = requireNotNull(elevation).dem,
                    )
                }
                mixedProgram.unitSphereToClipUniformLocation
            } else if (wantsDisplacement) {
                binding.useProgram(pipeline.terrain.program)
                if (pipeline.terrain.textureUniformLocation >= 0) {
                    binding.uniform1i(
                        pipeline.terrain.textureUniformLocation,
                        GLOBE_GROUND_PRIMARY_TEXTURE_UNIT,
                    )
                }
                if (pipeline.terrain.radialPerMetreUniformLocation >= 0) {
                    binding.uniform1f(
                        pipeline.terrain.radialPerMetreUniformLocation,
                        requireNotNull(elevation).radialMultiplePerMetre,
                    )
                }
                bindGroundElevationFrame(
                    binding,
                    pipeline.terrain.elevation,
                    requireNotNull(elevation).dem,
                )
                pipeline.terrain.unitSphereToClipUniformLocation
            } else {
                binding.useProgram(pipeline.program)
                if (pipeline.textureUniformLocation >= 0) {
                    binding.uniform1i(pipeline.textureUniformLocation, GLOBE_GROUND_PRIMARY_TEXTURE_UNIT)
                }
                pipeline.unitSphereToClipUniformLocation
            }
            if (matrixLocation >= 0) {
                binding.uniformMatrix4fv(matrixLocation, 1, false, unitSphereToClip)
            }
            if (lighting != null) {
                val lightingLocations = when {
                    mixedProgram != null -> mixedProgram.lighting
                    wantsDisplacement -> pipeline.terrain.lighting
                    else -> pipeline.lighting
                }
                bindGroundLightingFrame(binding, requireNotNull(lightingLocations), lighting)
            }
            if (water != null) {
                val waterLocations = when {
                    mixedProgram != null -> mixedProgram.water
                    wantsDisplacement -> pipeline.terrain.water
                    else -> pipeline.water
                }
                bindGroundWaterFrame(binding, requireNotNull(waterLocations), water)
            }
            if (pipeline.polarCap) {
                val capLocations = requireNotNull(capLocationsOf(pipeline, mixedProgram, wantsDisplacement))
                if (capLocations.strip >= 0) binding.uniform1i(capLocations.strip, GLOBE_POLAR_CAP_STRIP_TEXTURE_UNIT)
                if (capLocations.blendStrip >= 0) {
                    binding.uniform1i(capLocations.blendStrip, GLOBE_POLAR_CAP_BLEND_STRIP_TEXTURE_UNIT)
                }
            }
        }

        val edgesLocation = if (mixedProgram != null) {
            mixedProgram.tileEdgesUniformLocation
        } else if (wantsDisplacement) {
            pipeline.terrain.tileEdgesUniformLocation
        } else {
            pipeline.tileEdgesUniformLocation
        }
        if (edgesLocation >= 0) {
            binding.uniform4f(edgesLocation, tile.edges[0], tile.edges[1], tile.edges[2], tile.edges[3])
        }
        val uvVLocation = if (mixedProgram != null) {
            mixedProgram.tileUvVUniformLocation
        } else if (wantsDisplacement) {
            pipeline.terrain.tileUvVUniformLocation
        } else {
            pipeline.tileUvVUniformLocation
        }
        if (uvVLocation >= 0) {
            binding.uniform2f(uvVLocation, tile.uvV[0], tile.uvV[1])
        }
        val windowLocation = if (mixedProgram != null) {
            mixedProgram.colourWindowUniformLocation
        } else if (wantsDisplacement) {
            pipeline.terrain.colourWindowUniformLocation
        } else {
            pipeline.colourWindowUniformLocation
        }
        if (windowLocation >= 0) {
            // Applied to the uv this shader has already built, which is what makes the polar caps
            // safe without a second thought: the cap constants collapse v onto 0 and 1, and 0 and 1
            // map through this window onto the window's OWN edges rather than the whole texture's
            // (ADR 0057). Written for every tile, identity included.
            binding.uniform3f(
                windowLocation,
                tile.colourWindow.scale,
                tile.colourWindow.offsetU,
                tile.colourWindow.offsetV,
            )
        }
        if (mixedProgram != null && mixedProgram.blendColourWindowUniformLocation >= 0) {
            binding.uniform3f(
                mixedProgram.blendColourWindowUniformLocation,
                tile.blendColourWindow.scale,
                tile.blendColourWindow.offsetU,
                tile.blendColourWindow.offsetV,
            )
        }
        if (tileElevation != null) {
            bindGroundElevationTile(
                binding = binding,
                locations = mixedProgram?.elevation ?: pipeline.terrain.elevation,
                tile = tileElevation,
            )
        }
        if (mixedProgram != null) {
            binding.activeTexture(
                GL_TEXTURE0 + globeGroundBlendTextureUnit(wantsDisplacement = wantsDisplacement),
            )
            binding.bindTexture(GL_TEXTURE_2D, requireNotNull(tile.blendTexture))
        }
        if (water != null) {
            val waterLocations = mixedProgram?.water ?: if (wantsDisplacement) pipeline.terrain.water else pipeline.water
            bindGroundWaterTile(
                binding = binding,
                locations = requireNotNull(waterLocations),
                mask = tile.waterMask,
                window = tile.waterWindow,
                fallbackTexture = tile.texture,
                waves = water.waves,
                waveAddress = tile.waveAddress,
            )
        }
        if (pipeline.polarCap) {
            bindGlobePolarCapTile(
                binding = binding,
                locations = requireNotNull(capLocationsOf(pipeline, mixedProgram, wantsDisplacement)),
                strips = tile.polarCapStrips,
                fallbackTexture = tile.texture,
            )
        }
        // Bind the target first so selecting unit zero also establishes the final active unit.
        binding.activeTexture(GL_TEXTURE0)
        binding.bindTexture(GL_TEXTURE_2D, tile.texture)
        binding.drawElements(GL_TRIANGLES, grid.indexCount, GL_UNSIGNED_SHORT, 0)
    }
}

private fun capLocationsOf(
    pipeline: GlobeGroundPipeline,
    mixedProgram: GlobeGroundMixedProgram?,
    wantsDisplacement: Boolean,
): GlobeGroundCapUniformLocations? = when {
    mixedProgram != null -> mixedProgram.cap
    wantsDisplacement -> pipeline.terrain.cap
    else -> pipeline.cap
}

/**
 * One cap's strips (ADR 0104) on units 3 and 4, or -- with none resolved -- [fallbackTexture] on both and
 * smoothing off, so the samplers are complete and never read. The target strip falls back to the
 * primary's texture with its availability off, which is ADR 0094's own fallback.
 */
private fun bindGlobePolarCapTile(
    binding: GlBinding,
    locations: GlobeGroundCapUniformLocations,
    strips: GlobePolarCapStrips?,
    fallbackTexture: Int,
) {
    if (locations.smoothing >= 0) binding.uniform1i(locations.smoothing, if (strips == null) 0 else 1)
    if (locations.stripSide >= 0) binding.uniform1f(locations.stripSide, strips?.stripSidePixels ?: 1f)
    if (locations.sharpFade >= 0) binding.uniform1f(locations.sharpFade, strips?.sharpFadeRadians ?: 1f)
    if (locations.blendStripSide >= 0) {
        binding.uniform1f(locations.blendStripSide, strips?.blendStripSidePixels ?: 1f)
    }
    if (locations.blendAvailable >= 0) {
        binding.uniform1i(locations.blendAvailable, if (strips?.blendStrip == null) 0 else 1)
    }
    binding.activeTexture(GL_TEXTURE0 + GLOBE_POLAR_CAP_STRIP_TEXTURE_UNIT)
    binding.bindTexture(GL_TEXTURE_2D, strips?.strip ?: fallbackTexture)
    binding.activeTexture(GL_TEXTURE0 + GLOBE_POLAR_CAP_BLEND_STRIP_TEXTURE_UNIT)
    binding.bindTexture(GL_TEXTURE_2D, strips?.blendStrip ?: strips?.strip ?: fallbackTexture)
}

private const val GLOBE_GROUND_PRIMARY_TEXTURE_UNIT: Int = 0
private const val GLOBE_GROUND_BLEND_TEXTURE_UNIT: Int = 1
private const val GLOBE_GROUND_TERRAIN_BLEND_TEXTURE_UNIT: Int = 2

/** Terrain already owns unit 1 for its DEM, so its ADR 0086 target texture uses unit 2. */
private fun globeGroundBlendTextureUnit(wantsDisplacement: Boolean): Int =
    if (wantsDisplacement) GLOBE_GROUND_TERRAIN_BLEND_TEXTURE_UNIT else GLOBE_GROUND_BLEND_TEXTURE_UNIT

private fun bindGlobeGroundBlendMask(
    binding: GlBinding,
    program: GlobeGroundMixedProgram,
    mask: BlendMask,
    frameWidth: Float,
    frameHeight: Float,
) {
    if (program.blendFrameSizeUniformLocation >= 0) {
        binding.uniform2f(program.blendFrameSizeUniformLocation, frameWidth, frameHeight)
    }
    when (mask) {
        is BlendMask.Uniform -> {
            if (program.blendKindUniformLocation >= 0) binding.uniform1i(program.blendKindUniformLocation, 0)
            if (program.blendParamsUniformLocation >= 0) {
                binding.uniform4f(program.blendParamsUniformLocation, mask.amount, 0f, 0f, 0f)
            }
        }
        is BlendMask.Radial -> {
            if (program.blendKindUniformLocation >= 0) binding.uniform1i(program.blendKindUniformLocation, 1)
            if (program.blendParamsUniformLocation >= 0) {
                binding.uniform4f(
                    program.blendParamsUniformLocation,
                    mask.centreX,
                    mask.centreY,
                    mask.radius,
                    mask.feather,
                )
            }
        }
        is BlendMask.Linear -> {
            if (program.blendKindUniformLocation >= 0) binding.uniform1i(program.blendKindUniformLocation, 2)
            if (program.blendParamsUniformLocation >= 0) {
                binding.uniform4f(
                    program.blendParamsUniformLocation,
                    mask.angleRadians,
                    mask.position,
                    mask.feather,
                    0f,
                )
            }
        }
    }
}

/**
 * MapLibre's own ceiling, and the widest grid a 16-bit index can address: 128 cells a side is
 * `129 * 129 = 16,641` vertices, where 256 would be 66,049 and overflow.
 */
internal const val MAXIMUM_GLOBE_GROUND_CELLS_PER_TILE_SIDE: Int = 128

internal const val GLOBE_GROUND_DEVIATION_TOLERANCE_LOGICAL_PIXELS: Double = 0.5

/** The index run's bytes in the little-endian host order every published target uses. */
private fun littleEndianShortBytes(values: ShortArray): ByteArray {
    val bytes = ByteArray(values.size * Short.SIZE_BYTES)
    values.forEachIndexed { index, value ->
        val bits = value.toInt()
        bytes[index * 2] = (bits and 0xff).toByte()
        bytes[index * 2 + 1] = ((bits ushr 8) and 0xff).toByte()
    }
    return bytes
}

private const val GLOBE_GROUND_STRIDE_BYTES: Int = 8
