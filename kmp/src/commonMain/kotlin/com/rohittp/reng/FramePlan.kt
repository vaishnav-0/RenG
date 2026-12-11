package com.rohittp.reng

import com.rohittp.reng.internal.freshListCopy

@kotlinx.serialization.Serializable
public enum class ProjectionMode {
    @kotlinx.serialization.SerialName("MERCATOR")
    MERCATOR,
    @kotlinx.serialization.SerialName("GLOBE")
    GLOBE,
}

@kotlinx.serialization.Serializable(with = FramePlanSerializer::class)
public class FramePlan(
    frameIndex: Long,
    camera: Camera,
    projectionMode: ProjectionMode = ProjectionMode.MERCATOR,
    drawBasemap: Boolean = true,
    drawLabels: Boolean = true,
    stickers: List<Sticker> = emptyList(),
    models: List<Model> = emptyList(),
    geometries: List<Geometry> = emptyList(),
    /**
     * What this frame paints behind everything else it draws, or `null` for none (ADR 0068).
     *
     * **`null` is not a degraded backdrop, it is the absence of the pass**, and it is what every
     * frame written before this field existed means: the surface keeps being cleared to transparent
     * black, so a consumer compositing RenG's output over its own background does not start
     * receiving opaque pixels because it upgraded.
     *
     * **Appended after the original fields, and that is an ABI decision** -- the same one
     * `ResourceLimits` records for its own trailing fields: every earlier parameter is positional
     * in shipped consumer code.
     */
    backdrop: Backdrop? = null,
    /**
     * The screen-space bloom applied to emissive geometries, or `null` for no emission pass.
     * Declared last so every earlier positional parameter keeps its meaning.
     */
    bloom: Bloom? = null,
    /** The configured basemap style or two-style blend drawn by this frame (ADR 0086). */
    basemap: BasemapSelection? = null,
    /**
     * Whether this frame extends Mercator ground past the poles (ADR 0094), or `null` to follow
     * [RendererConfiguration.extendGroundPastPoles].
     *
     * **A per-frame override, not a second switch.** `true` and `false` win over the configuration
     * for this frame alone, in both directions, so a consumer can draw the pole bands on one frame and
     * leave its own [backdrop] showing past the map's edge on the next. `null` is what every frame
     * written before this field existed means, and it changes nothing about them.
     *
     * Appended after [basemap] for the ABI reason [backdrop] records: every earlier parameter is
     * positional in shipped consumer code. Globe frames ignore it, as they ignore the configuration.
     */
    extendGroundPastPoles: Boolean? = null,
    /**
     * The light this frame is drawn under (ADR 0097), or `null` for the lighting every earlier
     * release drew: an unlit ground, models under ADR 0026's fixed light, and terrain shading on its
     * own relief path.
     *
     * **`null` is not a default light, it is the absence of one**, and RenG keeps it pixel-identical
     * by drawing such a frame with exactly the programs it drew before this field existed. A
     * [Lighting] lights the ground and every model; see its KDoc for the formula.
     *
     * Appended after [extendGroundPastPoles] for the ABI reason [backdrop] records.
     */
    lighting: Lighting? = null,
    /**
     * How this frame recolours water (ADR 0098), or `null` for not at all.
     *
     * It reads the water mask [basemap] names ([BasemapSelection.waterMask]) and is a no-op without
     * one; with one, water is tinted toward the treatment's colour while keeping its own shading. It
     * is styling rather than light, so it applies with or without [lighting] and does not fade.
     *
     * Appended after [lighting] for the ABI reason [backdrop] records.
     */
    water: WaterTreatment? = null,
    /**
     * Lines through three-dimensional geographic points (ADR 0099), drawn in the map order with the
     * frame's Geometries, Models and Stickers by `layer`. Empty draws none and changes nothing.
     *
     * Appended after [water] for the ABI reason [backdrop] records.
     */
    lines: List<Line3D> = emptyList(),
    /**
     * The terrain exaggeration this frame draws with (ADR 0100), or `null` for the style's own
     * `terrain.exaggeration` -- what every frame written before this field existed means, and
     * pixel-identical to it.
     *
     * **A per-frame value, so it may change on every frame for free.** It is a shader uniform and a
     * multiplier on the CPU's elevation lookups, never an input to a tile, a DEM texture or a resource
     * key, so a camera move that eases the exaggeration from 40 at a globe zoom to 2 close up
     * rasterises and uploads nothing that a frame at a fixed exaggeration would not. It replaces the
     * style's value everywhere this frame reads it: the ground's displacement in both projections,
     * terrain shading's slopes, `GROUND_RELATIVE` placements and draped geometries, and label anchors.
     *
     * Finite and `>= 0`. **`0` flattens the ground but keeps the terrain**: the frame still acquires
     * its DEM and draws the subdivided, displacing programs at zero height, so it is the picture of a
     * flat DEM (ADR 0039's depth writes, the terrain granularity, and a `GROUND_RELATIVE` altitude that
     * resolves against a surface at sea level rather than as `ABSOLUTE`), not the picture of a style
     * with no `terrain` block. A frame whose style declares no terrain ignores it.
     *
     * Appended after [lines] for the ABI reason [backdrop] records.
     */
    terrainExaggeration: Double? = null,
    /**
     * The lowest elevation, in metres, this frame's ground is drawn at (ADR 0101), or `null` for no
     * floor -- what every frame written before this field existed means, and pixel-identical to it.
     *
     * Every DEM elevation below it is raised to it **before** [terrainExaggeration] (or the style's
     * exaggeration) multiplies it, so a floor of `0` draws a Terrarium ocean's bathymetry as a smooth
     * sea at sea level however strongly the land is exaggerated. Like the exaggeration it is a uniform
     * and a clamp on the CPU's elevation lookups, never an input to a tile, a DEM texture or a key, so
     * it may change on every frame for free; it applies everywhere the exaggeration does -- the
     * ground's displacement, terrain shading's slopes (floored ground is flat and shades flat, with a
     * slope only where the coast rises out of it), `GROUND_RELATIVE` content and label anchors. Any
     * finite value; a frame whose style declares no terrain ignores it.
     *
     * Appended after [terrainExaggeration] for the ABI reason [backdrop] records.
     */
    terrainFloorMetres: Double? = null,
) {
    public val frameIndex: Long
    public val camera: Camera
    public val projectionMode: ProjectionMode
    public val drawBasemap: Boolean

    /**
     * Whether this frame draws the basemap's labels.
     *
     * **Fully orthogonal to [drawBasemap].** All four pairings are legal frames, including
     * `drawBasemap = false` with `drawLabels = true` — labels over a caller-drawn background is a
     * frame RenG supports rather than a contradiction it refuses. Nothing validates the pair, and no
     * error code names any combination of the two.
     */
    public val drawLabels: Boolean
    private val stickerSnapshot: ArrayList<Sticker>
    private val modelSnapshot: ArrayList<Model>
    private val geometrySnapshot: ArrayList<Geometry>
    private val lineSnapshot: ArrayList<Line3D>
    public val stickers: List<Sticker>
        get() = freshListCopy(stickerSnapshot)
    public val models: List<Model>
        get() = freshListCopy(modelSnapshot)
    public val geometries: List<Geometry>
        get() = freshListCopy(geometrySnapshot)
    public val lines: List<Line3D>
        get() = freshListCopy(lineSnapshot)
    public val backdrop: Backdrop?
    public val bloom: Bloom?
    public val basemap: BasemapSelection?
    public val extendGroundPastPoles: Boolean?
    public val lighting: Lighting?
    public val water: WaterTreatment?
    public val terrainExaggeration: Double?
    public val terrainFloorMetres: Double?

    init {
        require(frameIndex >= 0L) { "frameIndex must be non-negative" }
        require(terrainExaggeration == null || (terrainExaggeration.isFinite() && terrainExaggeration >= 0.0)) {
            "a terrain exaggeration is finite and not negative"
        }
        require(terrainFloorMetres == null || terrainFloorMetres.isFinite()) { "a terrain floor is finite" }
        val validatedCamera = camera
        val validatedProjectionMode = projectionMode
        val stickerCopy = ArrayList(stickers)
        val modelCopy = ArrayList(models)
        val geometryCopy = ArrayList(geometries)
        val lineCopy = ArrayList(lines)

        this.frameIndex = frameIndex
        this.camera = validatedCamera
        this.projectionMode = validatedProjectionMode
        this.drawBasemap = drawBasemap
        this.drawLabels = drawLabels
        this.stickerSnapshot = stickerCopy
        this.modelSnapshot = modelCopy
        this.geometrySnapshot = geometryCopy
        this.lineSnapshot = lineCopy
        this.backdrop = backdrop
        this.bloom = bloom
        this.basemap = basemap
        this.extendGroundPastPoles = extendGroundPastPoles
        this.lighting = lighting
        this.water = water
        this.terrainExaggeration = terrainExaggeration
        this.terrainFloorMetres = terrainFloorMetres
    }

    override fun equals(other: Any?): Boolean =
        other is FramePlan &&
            frameIndex == other.frameIndex &&
            camera == other.camera &&
            projectionMode == other.projectionMode &&
            drawBasemap == other.drawBasemap &&
            drawLabels == other.drawLabels &&
            stickerSnapshot == other.stickerSnapshot &&
            modelSnapshot == other.modelSnapshot &&
            geometrySnapshot == other.geometrySnapshot &&
            backdrop == other.backdrop &&
            bloom == other.bloom &&
            basemap == other.basemap &&
            extendGroundPastPoles == other.extendGroundPastPoles &&
            lighting == other.lighting &&
            water == other.water &&
            lineSnapshot == other.lineSnapshot &&
            terrainExaggeration == other.terrainExaggeration &&
            terrainFloorMetres == other.terrainFloorMetres

    override fun hashCode(): Int {
        var result = frameIndex.hashCode()
        result = 31 * result + camera.hashCode()
        result = 31 * result + projectionMode.hashCode()
        result = 31 * result + drawBasemap.hashCode()
        result = 31 * result + drawLabels.hashCode()
        result = 31 * result + stickerSnapshot.hashCode()
        result = 31 * result + modelSnapshot.hashCode()
        result = 31 * result + geometrySnapshot.hashCode()
        result = 31 * result + backdrop.hashCode()
        result = 31 * result + bloom.hashCode()
        result = 31 * result + basemap.hashCode()
        result = 31 * result + extendGroundPastPoles.hashCode()
        result = 31 * result + lighting.hashCode()
        result = 31 * result + water.hashCode()
        result = 31 * result + lineSnapshot.hashCode()
        result = 31 * result + terrainExaggeration.hashCode()
        result = 31 * result + terrainFloorMetres.hashCode()
        return result
    }

    // RenG's own reads of the three lists, without the public getters' defensive copy. Members rather
    // than extensions because only a member can reach the snapshots. Each snapshot is copied from the
    // caller's list in `init` and never written after, so handing it out typed as a read-only List is
    // as immutable as a copy for code that neither casts it nor keeps it past the plan.
    internal fun stickersForCore(): List<Sticker> = stickerSnapshot

    internal fun modelsForCore(): List<Model> = modelSnapshot

    internal fun geometriesForCore(): List<Geometry> = geometrySnapshot

    internal fun linesForCore(): List<Line3D> = lineSnapshot
}

internal fun FramePlan.backdropForCore(): Backdrop? = backdrop

internal fun FramePlan.bloomForCore(): Bloom? = bloom

internal fun FramePlan.basemapForCore(): BasemapSelection? = basemap

/**
 * The water mask this frame actually reads (ADR 0098), or `null` when nothing would: a mask is
 * acquired and rasterised only for a frame that draws its basemap and carries a water treatment or a
 * specular term. A frame that names a mask and reads none of it is the frame without one.
 */
internal fun FramePlan.waterMaskInUse(): WaterMask? {
    val mask = basemap?.waterMask ?: return null
    if (!drawBasemap) return null
    return if (water != null || lighting?.specular != null) mask else null
}
