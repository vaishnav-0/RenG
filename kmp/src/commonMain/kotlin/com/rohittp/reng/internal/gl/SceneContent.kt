package com.rohittp.reng.internal.gl

import com.rohittp.reng.AltitudeMode
import com.rohittp.reng.AnchoringMode
import com.rohittp.reng.BasemapBlend
import com.rohittp.reng.BlendMode
import com.rohittp.reng.Bloom
import com.rohittp.reng.Geometry
import com.rohittp.reng.Line3D
import com.rohittp.reng.OutputPixelSize
import com.rohittp.reng.Placement
import com.rohittp.reng.PipelineStage
import com.rohittp.reng.RenGErrorCode
import com.rohittp.reng.ShaderValue
import com.rohittp.reng.Vector3
import com.rohittp.reng.internal.failureContextDiagnostic
import com.rohittp.reng.internal.math.DoubleMatrix3
import com.rohittp.reng.internal.math.DoubleMatrix4
import com.rohittp.reng.internal.math.DoubleVector3
import com.rohittp.reng.internal.model.DecodedModel
import com.rohittp.reng.internal.model.ModelDrawItem
import com.rohittp.reng.internal.model.ResolvedMaterial
import com.rohittp.reng.internal.planning.BasemapTileInstance
import com.rohittp.reng.internal.planning.BasemapTileQuad
import com.rohittp.reng.internal.planning.DrawRegime
import com.rohittp.reng.internal.planning.DrawnThingReference
import com.rohittp.reng.internal.planning.GroundCap
import com.rohittp.reng.internal.planning.ResolvedGeometry
import com.rohittp.reng.internal.planning.ResolvedPlacement
import com.rohittp.reng.internal.planning.SpatialOutcome
import com.rohittp.reng.internal.planning.resolveBasemapTileQuad
import com.rohittp.reng.internal.planning.resolveGlobePlacement
import com.rohittp.reng.internal.planning.resolvePlacement
import com.rohittp.reng.internal.projection.MERCATOR_MAXIMUM_LATITUDE_DEGREES
import com.rohittp.reng.internal.projection.ResolvedFrameCamera
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.projection.ResolvedMercatorCamera
import com.rohittp.reng.internal.projection.WORLD_CIRCUMFERENCE_METRES
import com.rohittp.reng.internal.projection.globeMetresToLogicalPixels
import com.rohittp.reng.internal.terrain.DemTileWindow
import com.rohittp.reng.internal.terrain.GroundSurface
import com.rohittp.reng.internal.terrain.frameGroundCellsPerTileSide
import com.rohittp.reng.internal.renGFailure

/**
 * One sticker still carrying its raw, unresolved [Placement] plus the GL texture name its image
 * already uploaded to (Task 4's `uploadTexture`, run once by whoever assembles a [SceneContent]).
 * [SceneContent] resolves [placement] against the frame's camera at draw time — see the class KDoc
 * for why that does not repeat the mistake ADR 0024 warns against.
 *
 * [imageWidthPixels] and [imageHeightPixels] are the uploaded image's own pixel dimensions
 * (`internal.image.DecodedImage.width`/`.height`) — `CONTEXT.md`: a Sticker draws "as a centred
 * local XY quad whose width and height are the image's pixel dimensions." Defaulting both to `1`
 * keeps every pre-existing caller (and test) that has no image dimensions to report compiling
 * unchanged, at exactly the unit-quad size this cycle shipped before Task 9b's fix.
 */
internal class SceneSticker(
    val placement: Placement,
    val texture: Int,
    val imageWidthPixels: Int = 1,
    val imageHeightPixels: Int = 1,
    val opacity: Float = 1f,
    val blend: BlendMode = BlendMode.OVER,
    /** The consumer program it is drawn with, or `null` for the plain sticker (ADR 0087). */
    val shader: SceneStickerShader? = null,
    /** A latched external texture, or `null` for the sticker image (ADR 0095). */
    val external: ResolvedExternalSticker? = null,
)

/**
 * A sticker's consumer program as a [SceneContent] receives it: compiled and leased, its uniforms the
 * `prepare()`-time snapshot, its textures already uploaded, and its ground rectangle already resolved
 * against this frame's camera -- by whoever assembles the scene, which is also who can report a
 * rectangle the camera could not carry (ADR 0087).
 */
internal class SceneStickerShader(
    val pipeline: ConsumerStickerPipeline,
    val uniforms: Map<String, ShaderValue>,
    val textures: Map<String, Int>,
    val ground: StickerGroundMapping = StickerGroundMapping.NONE,
)

/**
 * One consumer [Geometry] paired with the [GeometryPipeline] already compiled — and cached by
 * shader pair — for its own [Geometry.shaderPair]. Compiling and caching that program is
 * `GlProgramCache` bookkeeping that belongs to whoever assembles a [SceneContent] once per frame
 * (Cycle F-1 Task 9's renderer), not to [SceneContent] itself.
 *
 * [consumerUniforms] and [consumerTextures] are the [PreparedFrame][com.rohittp.reng.PreparedFrame]-time
 * SNAPSHOTS of [geometry]'s own [Geometry.uniforms] and [Geometry.textures] — never the live `Map`
 * references [geometry] itself carries. Reading `geometry.uniforms`/`geometry.textures` directly at
 * draw time would be a second, later read of the same caller-owned object beyond
 * `FramePlanningCore.plan()`'s single synchronous read, exactly the gap `Geometry`'s own KDoc warns
 * about: a consumer mutating one of those maps between `prepare()` and `draw()` would then render
 * content differing from what the frame's canonical identity already hashed.
 * `com.rohittp.reng.RenGPreparedFrame` takes both snapshots once, at `prepare()` time.
 *
 * [consumerUniforms] deliberately has NO default, even though `geometry.uniforms` would compile as
 * one. "Unreachable in the current codebase" is a property of today's call graph, not a language
 * guarantee — the same reasoning `internal.gl.requireResolvedAtDrawTime`'s typed-conversion applies
 * to a provably-unreachable failure applies here to a merely-currently-single call site: a future
 * second production constructor of [SceneGeometry] (a preview path, a batch or dry-run renderer)
 * that forgot to pass this parameter would silently reintroduce the exact live-map hazard this class
 * exists to close, with the compiler offering no resistance. Every caller, test included, must pass
 * it explicitly.
 *
 * [consumerTextures] carries each consumer sampler name's ALREADY-UPLOADED GL texture object name —
 * not a [com.rohittp.reng.internal.image.DecodedImage] — because upload-and-cache-by-`ResourceKey`
 * (Task 9b's texture-lifetime fix) happens one layer up, in whoever assembles a [SceneContent], the
 * same layer [SceneSticker.texture] already establishes the pattern for. Its default of `emptyMap()`
 * carries no equivalent hazard — it never reads any live reference, so a caller with no consumer
 * textures at all may still omit it safely.
 */
internal class SceneGeometry(
    val geometry: Geometry,
    val pipeline: GeometryPipeline,
    val consumerUniforms: Map<String, ShaderValue>,
    val consumerTextures: Map<String, Int> = emptyMap(),
)

/**
 * One `Line3D` with its compiled program, its `prepare()`-time uniform snapshot and its uploaded
 * textures (ADR 0099), on [SceneGeometry]'s terms: [consumerUniforms] has no default for that class's
 * reason.
 */
internal class SceneLine(
    val line: Line3D,
    val pipeline: LinePipeline,
    val consumerUniforms: Map<String, ShaderValue>,
    val consumerTextures: Map<String, Int> = emptyMap(),
)

/**
 * One unwrapped basemap tile draw instance paired with the GL texture its rendered PNG already
 * uploaded to (whoever assembles a [SceneContent] runs the decode, upload and residency lease once
 * per frame, exactly as it does for [SceneSticker.texture]).
 *
 * [instance] is carried raw and resolved here at draw time — the same shape [SceneSticker] uses for
 * its [Placement], and for the same reason ([SceneContent]'s class KDoc): the resolution is a pure
 * function of [instance] and the frame's camera. N world copies of one canonical tile appear as N
 * entries sharing one [texture], because
 * [com.rohittp.reng.internal.firewall.basemapTileKey]'s instance overload projects the copy away
 * while [com.rohittp.reng.internal.planning.resolveBasemapTileQuad] keeps it.
 */
internal class SceneGroundTile(
    val instance: BasemapTileInstance,
    val texture: Int,
    /**
     * Which part of [texture] this tile occupies (ADR 0057).
     *
     * [GroundTileWindow.WHOLE] for a tile drawn from its own texture, which is every tile unless the
     * consumer set a per-frame rasterisation budget and this one was drawn from an ancestor instead.
     * Declared with a default so the many construction sites that draw exact tiles say nothing about
     * it, and the one that does not says it explicitly.
     */
    val colourWindow: GroundTileWindow = GroundTileWindow.WHOLE,
    /** ADR 0086's target-style texture paired by identical [instance], or `null` without a blend. */
    val blendTexture: Int? = null,
    /** The target style's own provisional window; it is independent of [colourWindow] (ADR 0086). */
    val blendColourWindow: GroundTileWindow = GroundTileWindow.WHOLE,
    /** Primary LOD-zero edge strips, present on cap and world-edge-row instances when available. */
    val worldStrips: GroundEdgeStrips? = null,
    /** ADR 0086 target style's derived LOD-zero edge strips, independently optional. */
    val blendWorldStrips: GroundEdgeStrips? = null,
    /**
     * This tile's own padded DEM texture and the sub-rectangle of it this tile occupies, or `null`
     * when the frame declares no terrain or Rentile returned no DEM for this canonical tile.
     *
     * **`null` is a picture rather than an error** (ADR 0041): the tile draws the flat ground RenG
     * has drawn since `0.3.0`, one diagnostic per frame names how many tiles did so, and the frame
     * still renders. N world copies of one canonical tile share one entry here exactly as they share
     * one [texture], because a DEM is acquired per canonical tile.
     *
     * [com.rohittp.reng.internal.terrain.DemTileWindow] rather than four floats, because the
     * rectangle is exact in `Double` — a power-of-two `childScale` with integer offsets — and the
     * two sides of a shared edge are bit-identical only while it stays that way. The narrowing to
     * `Float` happens once, in [drawGroundPhase], at the same place every other narrowing in this
     * file happens.
     */
    val elevation: SceneTileDem? = null,
    /**
     * ADR 0098's one-channel water mask for this tile, or `null` when the frame reads none or this
     * tile has none (it then draws as dry land).
     */
    val waterMask: Int? = null,
    /** Which part of [waterMask] this tile occupies: the whole of it unless it is an ancestor's. */
    val waterWindow: GroundTileWindow = GroundTileWindow.WHOLE,
)

/** ADR 0113: where this tile's waves start, or `null` for a Mercator cap instance, which draws none. */
internal fun SceneGroundTile.waveAddress(): GroundWaveAddress? =
    if (instance.cap != null) null else GroundWaveAddress(instance.lod, instance.canonicalX, instance.tileY)

/** Whether this tile is in its world's top or bottom row, from which a globe hangs a polar cap (ADR 0104). */
internal fun SceneGroundTile.isPolarRowTile(): Boolean =
    instance.tileY.toLong() == 0L || instance.tileY.toLong() == (1L shl instance.lod) - 1L

/** One ground tile's DEM: the uploaded padded texture, and which part of it this tile reads. */
internal class SceneTileDem(val demTexture: Int, val window: DemTileWindow)

/**
 * What a frame's terrain is, once acquisition, padding and upload have all happened: how to
 * read a texel, how big the source DEM is, how far to exaggerate it, and how finely terrain alone
 * would like the ground subdivided.
 *
 * **[cellsPerTileSide] is terrain's *claim*, not the frame's answer.** [SceneContent] reconciles it
 * with the globe's curvature claim through
 * [com.rohittp.reng.internal.terrain.frameGroundCellsPerTileSide], because a frame draws its whole
 * ground at one granularity or a sliver of background shows between two tiles that disagree.
 * Carrying the claim rather than the answer is what keeps that reconciliation in one place -- one
 * place `RenGRenderer.prepare` now reaches too, to put a label anchor on this surface.
 *
 * Non-null exactly when the frame's style declared a `terrain` block RenG agreed with, including
 * when every one of its tiles turned out to have no DEM: the decode and the exaggeration are
 * properties of the source rather than of the coverage.
 */
internal class SceneTerrain(
    decode: FloatArray,
    val interiorSizePx: Int,
    val exaggeration: Double,
    val cellsPerTileSide: Int,
    /** The frame's terrain floor in metres (ADR 0101), or `null` for none. */
    val floorMetres: Double? = null,
    /**
     * The same displaced surface, readable on the CPU, or `null` when nothing in this frame asked a
     * question of it.
     *
     * **It is built per frame and only on demand**, because a frame that asks nothing of the surface
     * needs no tile index. Rentile `0.7.0` hands over decoded texels and [GroundSurface] keeps their
     * immutable [com.rohittp.reng.internal.image.DecodedImage] references directly, so constructing
     * this surface copies no DEM raster.
     *
     * **It is built during `prepare()` and carried here, not derived at draw time**, because the
     * label placement pass rode this exact object before the frame existed -- ADR 0035 puts label
     * collision inside `prepare()`. Two constructions would be two indexes and two answers to which
     * of the frame's tiles displace, even though both reference the same pixels.
     */
    val surface: GroundSurface? = null,
) {
    /** [com.rohittp.reng.internal.gl.demDecodeCoefficients] for the source's own encoding. */
    val decode: FloatArray = decode.copyOf()

    init {
        require(decode.size == 4) { "a DEM decode carries three weights and an offset" }
        require(interiorSizePx > 0) { "a DEM tile has a positive interior" }
        require(cellsPerTileSide >= 1) { "a ground grid has at least one cell a side" }
    }
}

/**
 * One model still carrying its raw, unresolved [Placement], plus everything the layer above already
 * derived for it once per frame: the decoded GLB, its node hierarchy composed for this frame's
 * animation state, its joint palettes, its uploaded GPU geometry, and its textures.
 *
 * [SceneContent] resolves [placement] against the frame's camera at draw time, exactly as it does
 * for a [SceneSticker] and for the same reason (see the class KDoc): the resolution is a pure
 * function of [placement] and the camera. Everything else here is *not* pure — decoding, node
 * composition, skinning, uploading and texture residency all belong to whoever assembles a
 * [SceneContent] (Task 16's renderer), which is why they arrive already done.
 *
 * [nodeTransforms] is index-parallel with `model.document.nodes`, as
 * [com.rohittp.reng.internal.model.composeGlobalTransforms] returns it, and is `null` at a node the
 * default scene never reaches. A draw item at such a node has no place in the world and is dropped
 * rather than drawn at the origin.
 *
 * [jointMatricesBySkin] is keyed by the skin index a [com.rohittp.reng.internal.model.ModelDrawItem]
 * names. A skin absent from the map draws its mesh statically — legal glTF, and the same fallback
 * [modelShaderVariantFor] already makes for joints and weights present with no palette.
 *
 * [uploaded] is keyed by `(meshIndex, primitiveIndex)`, the same key
 * [com.rohittp.reng.internal.model.DecodedModel.primitiveFor] resolves, so two draw items
 * instancing one mesh share one [UploadedPrimitive] rather than uploading it twice.
 *
 * [imageTextures] is index-parallel with `model.images`, and [overrideTexture] is `Model.texture`'s
 * already-uploaded name. `CONTEXT.md` states the override as replacing "every rendered primitive's
 * base-colour texture while preserving other material properties", so it wins over the authored
 * image wherever it is present — including on a primitive whose material names no texture at all.
 */
internal class SceneModel(
    val placement: Placement,
    val model: DecodedModel,
    val nodeTransforms: List<DoubleMatrix4?>,
    val jointMatricesBySkin: Map<Int, List<DoubleMatrix4>>,
    val uploaded: Map<Pair<Int, Int>, UploadedPrimitive>,
    val imageTextures: List<Int>,
    val overrideTexture: Int?,
    val opacity: Float = 1f,
)

/**
 * Everything one frame needs [SceneContent] to draw. [outputPixelSize] and [frameIndex] feed the
 * documented `uResolution` / `uFrameIndex` uniforms directly; they play no part in placement
 * resolution itself, since [camera] already folded the output size into its projection matrix.
 *
 * [groundTiles] is empty whenever the frame draws no basemap, no style is configured, or the frame
 * selected no tile.
 *
 * **[labels] is the fourth scene list, and it is outside [mapOrder] and [screenOrder] on purpose
 * (ADR 0034).** Labels are engine-derived: no entry in any of the caller's three `FramePlan` lists
 * corresponds to one, so a label cannot be named by a [DrawnThingReference], whose members mean
 * "the *n*th entry of the caller's own list". Ground tiles are similarly engine-derived. The
 * bijection below counts caller-authored [stickers], [models] and [geometries]; labels and ground
 * tiles are outside it for exactly the reason they are outside the two order lists.
 *
 * A [LabelBatch] carries its own atlas texture, and [outputPixelSize] is the label pass's only
 * per-frame uniform, so [SceneContent] builds the [LabelWorld] from this list and this class's own
 * [outputPixelSize] rather than carrying a second copy of the frame's size.
 *
 * **[icons] is the other half of phase 5, and it is a separate list because it is a separate
 * texture.** An icon and its text are one symbol, but a batch is per atlas texture and a sprite
 * atlas is not a glyph atlas, so the two halves cannot share a draw however much they share a
 * meaning. Keeping them as two lists is what makes the phase's internal order -- every icon, then
 * every glyph -- a property of the phase rather than of how a frame's symbols happen to be
 * interleaved; see [drawLabelPhase].
 *
 * **[mapOrder] and [screenOrder] are the planner's answer, carried rather than re-derived.**
 * The spatial planner splits placed things by `Placement.positionMode`. ADR 0096 then merges the
 * map placements with every Geometry and sorts by `layer`, type rank (Geometry, Model, Sticker),
 * then source index. The screen stack remains sorted by `screenCompositeZ`, then type and source
 * index. These two lists are the only authority for where and in what order each caller-authored
 * drawn thing goes.
 *
 * Both lists are complete draw orders. The renderer sets `completeMapOrder` for its planner-built
 * order. For compatibility with older direct test callers, the default rule treats a supplied
 * [mapOrder] containing no `GeometryAt` as the old membership list and expands it to every Geometry,
 * then its Models, then its Stickers, preserving each type's list order. The explicit flag matters
 * in a frame with no Geometry, where an ADR 0096 order can otherwise have no `GeometryAt` marker.
 * After that one expansion the ordinary exact-once validation is unchanged.
 *
 * The two lists are required to be a **bijection** onto [stickers], [models] and [geometries]: every
 * reference in range, no reference twice, and every caller-authored drawn thing named exactly once.
 * Anything else is a caller that built the two halves inconsistently.
 */
internal class Scene(
    val outputPixelSize: OutputPixelSize,
    val frameIndex: Long,
    val stickers: List<SceneSticker> = emptyList(),
    val geometries: List<SceneGeometry> = emptyList(),
    val groundTiles: List<SceneGroundTile> = emptyList(),
    val basemapBlend: BasemapBlend? = null,
    /**
     * This frame's terrain, or `null` when its style declared none — which is 28 of the corpus's 34
     * styles and every frame of three published releases.
     */
    val terrain: SceneTerrain? = null,
    val models: List<SceneModel> = emptyList(),
    val labels: List<LabelBatch> = emptyList(),
    val icons: List<IconBatch> = emptyList(),
    mapOrder: List<DrawnThingReference> = emptyList(),
    screenOrder: List<DrawnThingReference> = emptyList(),
    completeMapOrder: Boolean = false,
    /** ADR 0099's lines, named by `LineAt` in [mapOrder]. */
    val lines: List<SceneLine> = emptyList(),
) {
    val mapOrder: List<DrawnThingReference> = mapOrder.let { supplied ->
        if (!completeMapOrder && supplied.none { it is DrawnThingReference.GeometryAt }) {
            ArrayList<DrawnThingReference>(geometries.size + lines.size + supplied.size).apply {
                geometries.indices.mapTo(this) { DrawnThingReference.GeometryAt(it) }
                lines.indices.mapTo(this) { DrawnThingReference.LineAt(it) }
                addAll(supplied.filterIsInstance<DrawnThingReference.ModelAt>())
                addAll(supplied.filterIsInstance<DrawnThingReference.StickerAt>())
            }
        } else {
            supplied.toList()
        }
    }
    val screenOrder: List<DrawnThingReference> = screenOrder.toList()

    init {
        val referenced = HashSet<DrawnThingReference>()
        for (reference in this.mapOrder) {
            require(referenced.add(reference)) { "each drawn thing may appear in exactly one draw order" }
        }
        for (reference in this.screenOrder) {
            require(referenced.add(reference)) { "each drawn thing may appear in exactly one draw order" }
        }
        for (reference in referenced) {
            val available = when (reference) {
                is DrawnThingReference.StickerAt -> stickers.size
                is DrawnThingReference.ModelAt -> models.size
                is DrawnThingReference.GeometryAt -> geometries.size
                is DrawnThingReference.LineAt -> lines.size
            }
            val index = when (reference) {
                is DrawnThingReference.StickerAt -> reference.index
                is DrawnThingReference.ModelAt -> reference.index
                is DrawnThingReference.GeometryAt -> reference.index
                is DrawnThingReference.LineAt -> reference.index
            }
            require(index in 0 until available) { "a draw order may only reference a drawn thing the scene carries" }
        }
        // Caller-authored drawn things only, and ADR 0034 keeps it that way: `labels` is
        // engine-derived, has no `FramePlan` entry to be the n-th of, and is named by neither order
        // list. Adding it to this sum would make every label-bearing scene fail construction.
        require(referenced.size == stickers.size + models.size + geometries.size + lines.size) {
            "every sticker, model, geometry and line must appear in exactly one of mapOrder and screenOrder"
        }
        require(this.screenOrder.none { it is DrawnThingReference.LineAt }) {
            "a Line3D has no Placement and can never reach the screen stack"
        }
    }
}

/**
 * The [GlFrameContent] Cycle D always left a seam for: its own KDoc says "Cycle D draws no frame
 * content of its own; Cycle E replaces this with the real scene draw." This is that replacement.
 *
 * **Ordering (ADRs 0024, 0025, 0027, 0030, 0034 and 0096).** The map regime draws first,
 * depth-tested; the screen regime then composites on top with depth testing off. Ground remains
 * first. Caller-authored map content then follows [Scene.mapOrder], sorted by ascending `layer` with
 * ADR 0025/0030's former phase order as the within-layer tie-break: Geometry, Model, Sticker, each
 * in source-list order. Consecutive references of one type form a run and establish that type's
 * existing state. ADR 0034 keeps labels between the two regimes. ADR 0080 bloom runs immediately
 * after the last emissive Geometry in the merged order:
 *
 * ```
 * map regime (depth tested throughout, ADR 0027)
 *   1 ground (test, AND write when displaced, ADR 0039)
 *   2 mapOrder by (layer, Geometry < Model < Sticker, source index)
 *       ... last emissive Geometry
 *       [emissive redraw tests depth; BLOOM chain/composite is screen-space, ADR 0080]
 *       ... later map content
 *   5 LABELS   depth test OFF   <-- ADR 0034, and OUTSIDE both regimes
 * screen regime (no depth)
 *   6 consumer screen-anchored stickers, by z (ADR 0024; layer ignored)
 * ```
 *
 * **Labels are not a member of the map regime, and saying so is what keeps ADR 0034 from
 * contradicting ADRs 0027 and 0030.** ADR 0027 requires *every map-regime pass* to enable
 * `GL_DEPTH_TEST` and set `glDepthMask(GL_FALSE)`, and ADR 0030 amends that for the model pass alone.
 * [beginLabelPass] *disables* the test, which would read as a third exception if the label pass were
 * inside the map regime. It is not: it is a fourth scene list drawn between the regimes, described by
 * a phase number rather than by a regime name, so both of those ADRs continue to describe every pass
 * that *is* in the map regime without amendment. Bloom is interstitial work inside the merged map
 * walk rather than a drawn-thing type: it samples only the emissive Geometry redraw, so later map
 * content, labels and the screen stack cover it. A non-emissive Geometry between two
 * emitters is necessarily below the last-emitter boundary and still receives bloom; removing that
 * known sandwich limit would require a later-content occlusion mask (ADR 0080). Thus a consumer's
 * screen-anchored sticker covers a label, and a label covers every map-regime item. What still binds
 * the label pass is
 * `SceneContentTest.exactlyOnePhaseWritesDepthItIsTheModelPassAndTheMaskIsOffAgainOnTheWayOut`:
 * exactly one phase in a whole scene enables depth writes and it is the model pass. The label pass
 * enables none, and the test off is genuinely *needed* here rather than merely restated — every map
 * run leaves `GL_DEPTH_TEST` enabled behind it.
 *
 * **The phase order is a relative order, not a claim that any earlier phase produced pixels.** The
 * label pass is orthogonal to the basemap (`FramePlan.drawLabels` against `FramePlan.drawBasemap`),
 * so the label phase runs on a frame with no ground at all — which is why [Scene.labels] joins the
 * nothing-to-draw guard below rather than being reachable only past a ground tile.
 *
 * **Which regime each drawn thing is in, and its order within its own type, is
 * [Scene.mapOrder]/[Scene.screenOrder] — never re-derived here.** [draw] walks the merged map order
 * in consecutive same-type runs. [drawScreenStack] walks [Scene.screenOrder] straight through.
 *
 * Each [Placement] is still re-resolved here for its **matrices**, which is a different claim and
 * still a sound one — see [requireResolvedAtDrawTime]. What no longer happens is reading
 * `ResolvedPlacement.drawRegime` or `.screenCompositeZ` back out of that resolution to decide regime
 * or order. The `require`s inside [composeMapCameraSpaceModel] and [composeScreenModelViewProjection]
 * stay, and change meaning slightly: they are now the cross-check that the planner's regime and the
 * placement's own resolution agree, and they fail loudly rather than letting the two silently diverge.
 *
 * That order used to be arbitrary and is now load-bearing. `drawFrame` tests `GL_GEQUAL`, not
 * `GL_GREATER` (ADR 0025), and the map regime has **four depth phases** rather than one policy:
 *
 * - **The ground tests depth, and writes it exactly when this frame's ground is displaced**
 *   (ADR 0039, superseding ADR 0027 for this pass alone, as ADR 0030 already did for the model
 *   pass). Terrain that cannot occlude is not terrain: a model standing behind a ridge would paint
 *   straight over it. The condition is the frame's rather than the tile's, and it is not a hedge —
 *   an unconditional write revives ADR 0027's coplanar defect in the 28 of 34 corpus styles that
 *   declare no terrain, and buys nothing in any of them, because a flat ground has no relief to
 *   occlude with. [drawGround] and [drawGlobeGround] own the decision, because they are the only
 *   passes that know which of a frame's tiles carry a DEM.
 * - **Each [Geometry] tests depth and writes none** (ADR 0027). ADR 0025's tie-break
 *   closed only the bit-identical case, and the two defects that actually shipped were near-ties — a
 *   coplanar `Geometry` tearing itself apart frame to frame as the epsilon between two different
 *   matrix products changed sign, and a billboard bisected along its anchor row by a ground plane
 *   whose depth varies down the screen. Flat map-plane content acting as an occluder was the single
 *   cause of both. Among runs that write nothing, later in the merged map order wins, full stop,
 *   not merely on an exact tie.
 * - **Models test *and* write** (ADR 0030, which supersedes ADR 0027 for this pass alone). A mesh
 *   that writes no depth cannot occlude itself: every triangle passes the test against whatever is
 *   behind it and paints in submission order, so back faces show through front ones. Back-face
 *   culling hides that for a closed convex mesh and for nothing else, and 109 of the 111 materials in
 *   the consumer's own corpus are `doubleSided`. [drawModels] owns both halves of this phase — writes
 *   on for the opaque primitives, off again for the blended ones — and leaves the mask **off** behind
 *   it unconditionally, which is what the sticker pass after it depends on.
 * - **Map-anchored stickers test and write none** (ADR 0027 again, unchanged).
 *
 * The map regime still *tests* depth throughout, so content that genuinely wrote nearer depth — a
 * model since ADR 0030, and a displaced ground since ADR 0039 — occludes what is drawn after it.
 * Consequently a later layer does not paint over a nearer Model. The ground goes first because it
 * is the backdrop everything else paints onto. ADR 0030 records the
 * cost it accepts: a billboard sharing space with a model can still be cut along its own anchor row,
 * exactly as ADR 0027 describes against the ground, because a model is a real occluder again.
 *
 * **Why resolving [Placement]/[Geometry] here does not put spatial-failure handling inside a GL
 * draw call.** Cycle F-1 Tasks 5 and 6 pushed placement and geometry resolution out of
 * [drawStickers]/[drawGeometry] because [resolvePlacement]/[geometryGrid] can fail and a GL draw
 * call has no way to surface that failure. That resolution still happens exactly once, at
 * `FRAME_PLANNING`, inside `internal.planning.planMercatorSpatial` — whoever assembles a
 * [SceneContent] (Task 9's renderer) only does so with a [Geometry]/[Placement] plus [camera] pair
 * that has *already* resolved successfully during `prepare()`. Both resolver functions are pure and
 * deterministic in [camera] and their one domain argument, so calling them again here on the
 * identical inputs cannot newly fail — it is exactly as safe as threading `FRAME_PLANNING`'s
 * resolved objects all the way into this GL layer would have been, without growing that seam before
 * Task 9 fixes what a prepared frame actually retains. A resolution failure reaching [draw] is
 * therefore a caller contract violation, not a legitimate runtime outcome, and is reported as a
 * typed [com.rohittp.reng.RenGException] (`INVALID_VALUE` at `DRAW`) via [requireResolvedAtDrawTime]
 * rather than silently swallowed, drawn wrong, or thrown as a bare untyped exception.
 *
 * **Precision.** [composeMapModelViewProjection], [composeScreenModelViewProjection], and
 * [composeGeometryViewProjection] multiply [ResolvedMercatorCamera]'s and [ResolvedPlacement]'s
 * `Double` matrices and vectors throughout, narrowing to `Float` only in the column-major array
 * each hands to [GlBinding.uniformMatrix4fv]. Geometry vertex positions come from
 * [ResolvedGeometry.cornersClockwiseFromTopLeft] untouched but for that same last-step narrowing:
 * this class never derives a vertex position from [Geometry.topLeft] / [Geometry.bottomRight]
 * degrees directly, which is what would discard Cycle B's sub-0.001px camera-relative precision.
 *
 * **Why [modelPipelines] may default to an empty map where [SceneGeometry.consumerUniforms] may not.**
 * That field has no default because omitting it would silently draw a geometry with none of its
 * consumer's uniforms — a wrong picture reported as a correct one. Omitting a model pipeline cannot
 * be silent: [drawModels] resolves each primitive's variant through `requireNotNull`, so a frame with
 * models and no pipelines fails loudly at the first primitive rather than drawing anything at all. A
 * frame with no models needs no pipelines, and making every such caller pass an empty map buys
 * nothing.
 *
 * [labelPipeline] is nullable on the same terms and for the same reason: a frame with no labels needs
 * none, and a frame *with* labels and none supplied hits a `requireNotNull` at phase 5 rather than
 * silently drawing a labelless map that looks finished.
 *
 * **[camera] is the frame's projection mode, and it is the only place that mode appears here.**
 * `ResolvedFrameCamera` is sealed over the two modes, so every decision that differs between them —
 * which ground entry point draws the basemap, which resolver a `Placement` goes through, which
 * `geometryGrid` overload subdivides a `Geometry` — is an exhaustive `when` on this one value. This
 * class used to take a separate `projectionMode: ProjectionMode` parameter defaulting to
 * `MERCATOR`, which was the honest shape while `FramePlanningCore` still refused `GLOBE` and no
 * globe camera could reach here; carrying both now would be two authorities on one rule, and the
 * one that could disagree with the pixels is the parameter.
 *
 * **[globeGroundPipeline] is required exactly when a globe frame carries ground tiles**, and is
 * `null` otherwise on [labelPipeline]'s terms: a mercator renderer must not pay for a program it
 * will never use, and a globe frame that reaches the ground pass without one hits a `requireNotNull`
 * rather than silently drawing a flat map.
 */
internal class SceneContent(
    private val camera: ResolvedFrameCamera,
    private val scene: Scene,
    private val stickerPipeline: StickerPipeline,
    private val groundPipeline: GroundPipeline,
    private val modelPipelines: Map<ModelShaderVariant, ModelPipeline> = emptyMap(),
    private val labelPipeline: LabelPipeline? = null,
    private val iconPipeline: IconPipeline? = null,
    private val globeGroundPipeline: GlobeGroundPipeline? = null,
    private val backdrop: ResolvedBackdrop? = null,
    private val bloom: Bloom? = null,
    private val bloomResources: BloomResources? = null,
    private val surfaceFramebuffer: Int? = null,
    private val surfaceDepthRenderbuffer: Int? = null,
    /**
     * This frame's resolved `Lighting` (ADR 0097), or `null` for a frame without one: the ground then
     * draws through its ordinary programs and models under ADR 0026's light, exactly as before.
     * When [FrameLighting.ground] is present, the ground draws through its pipeline's lit twin, which
     * whoever assembles the scene has already compiled.
     */
    private val lighting: FrameLighting? = null,
    /**
     * ADR 0098's frame-wide water values, or `null` for a frame whose ground reads no water mask.
     * When present, the ground draws through its pipeline's watered twin (lit or not, by [lighting]),
     * which whoever assembles the scene has already compiled, and each [SceneGroundTile.waterMask]
     * is that tile's mask.
     */
    private val water: GroundWaterFrame? = null,
    /**
     * ADR 0102's copy of the scene's depth, or `null`. Passed by whoever assembles the scene only for
     * a frame whose displaced ground writes depth and which carries a camera-facing map-anchored
     * sticker; with it, each such sticker is drawn whole or not at all by the depth at its anchor.
     * Without it -- every other frame, and a context that refused the copy -- stickers draw as before.
     */
    private val stickerAnchorDepth: StickerAnchorDepthTarget? = null,
    private val geometryDrapeCache: GeometryDrapeCache? = null,
    private val forceCpuGeometryDrape: Boolean = false,
) : GlFrameContent {

    /**
     * Whether ADR 0102's anchor test applies to this frame's billboards: the ground writes depth
     * (ADR 0039's displaced frame, decided by exactly [drawGround]'s and [drawGlobeGround]'s rule)
     * and the copy exists to read it from.
     */
    private val anchorTestsBillboards: Boolean = stickerAnchorDepth != null &&
        surfaceFramebuffer != null &&
        scene.terrain != null &&
        scene.groundTiles.any { it.elevation != null }

    /** Whether depth has been written since the copy was last taken; the ground's comes first. */
    private var stickerAnchorDepthStale: Boolean = true

    /**
     * The granularity this frame's whole ground is drawn at, reconciled once.
     *
     * [drawGroundPhase] used to compute this twice, once per projection arm, and it is hoisted
     * because [groundSurface] must answer against the *same* number: the CPU lookup finds the ground
     * grid cell containing a point, and a lookup at terrain's unreconciled claim would find the wrong
     * cell on every globe frame whose curvature asks for more cells than the DEM does.
     *
     * `1` with no ground tiles, where nothing reads it: the globe's curvature claim needs a LOD and a
     * frame with no ground has none.
     *
     * **The reconciliation itself is [frameGroundCellsPerTileSide]'s** rather than written here,
     * because `RenGRenderer.prepare` needs the identical number to put a label anchor on this
     * surface and a second `when` over the camera is a second chance to answer differently.
     */
    private val frameGroundCells: Int = frameGroundCellsPerTileSide(
        camera = camera,
        selectedLod = scene.groundTiles.firstOrNull()?.instance?.lod,
        terrainCells = scene.terrain?.cellsPerTileSide ?: 1,
    )

    /**
     * The surface a `GROUND_RELATIVE` altitude is measured from, or `null` when this frame drew none.
     *
     * `null` is ADR 0040's stated cost -- "where terrain is absent or degraded, `GROUND_RELATIVE`
     * resolves against the flat ground and therefore means `ABSOLUTE`" -- and it is why every frame
     * RenG has ever drawn is unchanged by this cycle rather than merely believed to be: a style with
     * no `terrain` block has no [SceneTerrain] at all, and a frame with no ground tiles has nothing
     * to ride.
     */
    private val groundSurface: GroundSurface? = scene.terrain?.surface
        ?.takeIf { scene.groundTiles.isNotEmpty() && !it.isEmpty }

    override var drainedOwnError: Int = GL_NO_ERROR
        private set

    override fun draw(binding: GlBinding) {
        // ADR 0068, and it is deliberately the first thing here -- ahead of the emptiness check
        // below as well as ahead of the ground. A frame carrying nothing but a backdrop is a frame
        // that draws its backdrop; returning early on an empty *scene* would make the one case a
        // consumer is most likely to try first, a backdrop with `drawBasemap = false`, silently
        // paint nothing.
        if (backdrop != null) {
            drawBackdrop(
                binding = binding,
                backdrop = backdrop,
                resolutionWidthPixels = scene.outputPixelSize.width.toFloat(),
                resolutionHeightPixels = scene.outputPixelSize.height.toFloat(),
                frameIndex = scene.frameIndex,
            )
        }

        if (scene.groundTiles.isEmpty() &&
            scene.geometries.isEmpty() &&
            scene.lines.isEmpty() &&
            scene.models.isEmpty() &&
            scene.stickers.isEmpty() &&
            scene.labels.isEmpty() &&
            scene.icons.isEmpty()
        ) {
            return
        }

        if (scene.groundTiles.isNotEmpty()) {
            binding.enable(GL_DEPTH_TEST)
            // No `depthMask` here, and its absence is ADR 0039's. The ground's mask is now a
            // *decision* -- on in a displaced frame, off in a flat one -- and [drawGround] and
            // [drawGlobeGround] are the two places that can make it, because they are the only ones
            // that know which of this frame's tiles carry a DEM. A `depthMask(false)` at this level
            // would be a second authority that is wrong in every terrain frame and immediately
            // overwritten in all of them: harmless in pixels, and exactly the kind of line a later
            // reader takes for the rule.
            drawGroundPhase(binding)
        }

        val gpuDrapes = drapeGeometries(binding)

        val geometryViewProjection = if (scene.geometries.isEmpty()) {
            null
        } else {
            when (camera) {
                is ResolvedMercatorCamera -> composeGeometryViewProjection(camera)
                is ResolvedGlobeCamera -> composeGeometryViewProjection(camera)
            }
        }
        val lastEmissiveReferenceIndex = if (bloom == null) {
            -1
        } else {
            scene.mapOrder.indexOfLast { reference ->
                (reference is DrawnThingReference.GeometryAt && scene.geometries[reference.index].geometry.emissive) ||
                    (reference is DrawnThingReference.LineAt && scene.lines[reference.index].line.emissive)
            }
        }
        // ADR 0080 (2026-10-21 and 2026-10-22 amendments), ADR 0085 and ADR 0096: the texture this
        // frame's normal draws left on each consumer unit, and each emitter's consumer state at its
        // normal draw. One history spans the merged map walk because intervening stickers and models
        // can bind those units too.
        val consumerHistory = if (lastEmissiveReferenceIndex >= 0) {
            ConsumerValueHistory(binding as? TextureUnitCapturingBinding)
        } else {
            null
        }

        var mapOrderIndex = 0
        while (mapOrderIndex < scene.mapOrder.size) {
            when (scene.mapOrder[mapOrderIndex]) {
                is DrawnThingReference.GeometryAt -> {
                    // ADR 0027: the map regime tests depth and writes none. `drawGeometry` runs a
                    // consumer's own shader pair, so unlike `drawGround` and `drawStickers` it
                    // establishes no pipeline state of its own. Each Geometry run therefore owns
                    // the same state the former single Geometry phase did.
                    binding.enable(GL_DEPTH_TEST)
                    binding.depthMask(false)
                    // ADR 0038: a Geometry run must not inherit culling from ground or a Model run;
                    // the winding emitted by a consumer's shader pair is the consumer's own.
                    binding.disable(GL_CULL_FACE)
                    // ADR 0073: Geometry writes premultiplied colour and each run owns blend state.
                    binding.enable(GL_BLEND)
                    binding.blendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD)
                    var currentBlend: BlendMode? = null
                    while (mapOrderIndex < scene.mapOrder.size) {
                        val reference = scene.mapOrder[mapOrderIndex] as? DrawnThingReference.GeometryAt ?: break
                        val sceneGeometry = scene.geometries[reference.index]
                        if (sceneGeometry.geometry.blend != currentBlend) {
                            applyPremultipliedBlendMode(binding, sceneGeometry.geometry.blend)
                            currentBlend = sceneGeometry.geometry.blend
                        }
                        val gpuDrape = gpuDrapes[reference.index]
                        val grid = if (gpuDrape == null) {
                            val drape = groundDrapeFor(sceneGeometry.geometry)
                            val cellsPerSide = geometryCellsPerSideFor(sceneGeometry.geometry, drape)
                            when (camera) {
                                is ResolvedMercatorCamera ->
                                    geometryGrid(sceneGeometry.geometry, camera, cellsPerSide, drape)
                                is ResolvedGlobeCamera ->
                                    geometryGrid(sceneGeometry.geometry, camera, cellsPerSide, drape)
                            }.requireResolvedAtDrawTime()
                        } else null
                        val drawsSomething = gpuDrape?.parts?.isNotEmpty() ?: checkNotNull(grid).triangleIndices.isNotEmpty()
                        fun drawInstance(drawBinding: GlBinding, emissionPass: Int, replay: EmitterConsumerValues? = null) {
                            val uniforms = if (replay == null) sceneGeometry.consumerUniforms else emptyMap()
                            val textures = if (replay == null) sceneGeometry.consumerTextures else emptyMap()
                            if (gpuDrape != null) {
                                drawDrapedGeometry(
                                    binding = drawBinding,
                                    pipeline = sceneGeometry.pipeline,
                                    draped = gpuDrape,
                                    modelViewProjection = checkNotNull(geometryViewProjection),
                                    resolutionWidthPixels = scene.outputPixelSize.width.toFloat(),
                                    resolutionHeightPixels = scene.outputPixelSize.height.toFloat(),
                                    boundsWestSouthEastNorthDegrees = sceneGeometry.geometry.boundsWestSouthEastNorth(),
                                    frameIndex = scene.frameIndex,
                                    consumerUniforms = uniforms,
                                    consumerTextures = textures,
                                    emissionPass = emissionPass,
                                    consumerReplay = replay,
                                )
                            } else {
                                drawGeometry(
                                    binding = drawBinding,
                                    pipeline = sceneGeometry.pipeline,
                                    grid = checkNotNull(grid),
                                    modelViewProjection = checkNotNull(geometryViewProjection),
                                    resolutionWidthPixels = scene.outputPixelSize.width.toFloat(),
                                    resolutionHeightPixels = scene.outputPixelSize.height.toFloat(),
                                    boundsWestSouthEastNorthDegrees = sceneGeometry.geometry.boundsWestSouthEastNorth(),
                                    frameIndex = scene.frameIndex,
                                    consumerUniforms = uniforms,
                                    consumerTextures = textures,
                                    emissionPass = emissionPass,
                                    consumerReplay = replay,
                                )
                            }
                        }
                        drawInstance(binding, emissionPass = 0)
                        if (consumerHistory != null) {
                            if (drawsSomething) {
                                consumerHistory.record(sceneGeometry.pipeline, sceneGeometry.consumerTextures)
                            }
                            if (sceneGeometry.geometry.emissive) {
                                consumerHistory.snapshotEmitter(
                                    program = sceneGeometry.pipeline,
                                    bloomReach = sceneGeometry.geometry.bloomReach,
                                    drawsSomething = drawsSomething,
                                ) { redrawBinding, values ->
                                    drawInstance(redrawBinding, emissionPass = 1, replay = values)
                                    endGeometryEmissionPass(redrawBinding, sceneGeometry.pipeline)
                                }
                            }
                        }
                        if (mapOrderIndex == lastEmissiveReferenceIndex) {
                            // ADR 0080: bloom composites immediately after the last emitter in the
                            // merged order. It re-establishes this run's known state except the blend
                            // function, so the next Geometry must bind its own blend again.
                            drawBloomPhase(binding, checkNotNull(consumerHistory))
                            currentBlend = null
                        }
                        mapOrderIndex += 1
                    }
                    applyPremultipliedBlendMode(binding, BlendMode.OVER)
                }

                is DrawnThingReference.LineAt -> {
                    // ADR 0099: a line run owns the state a Geometry run does -- depth tested, never
                    // written (ADR 0027), no culling, premultiplied blending per line.
                    binding.enable(GL_DEPTH_TEST)
                    binding.depthMask(false)
                    binding.disable(GL_CULL_FACE)
                    binding.enable(GL_BLEND)
                    binding.blendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD)
                    val frame = lineFrame()
                    var currentBlend: BlendMode? = null
                    while (mapOrderIndex < scene.mapOrder.size) {
                        val reference = scene.mapOrder[mapOrderIndex] as? DrawnThingReference.LineAt ?: break
                        val sceneLine = scene.lines[reference.index]
                        if (sceneLine.line.blend != currentBlend) {
                            applyPremultipliedBlendMode(binding, sceneLine.line.blend)
                            currentBlend = sceneLine.line.blend
                        }
                        val mesh = lineMesh(sceneLine.line, camera, lineGroundFor(sceneLine.line))
                            .requireResolvedAtDrawTime()
                        drawLine(
                            binding = binding,
                            pipeline = sceneLine.pipeline,
                            mesh = mesh,
                            frame = frame,
                            consumerUniforms = sceneLine.consumerUniforms,
                            consumerTextures = sceneLine.consumerTextures,
                        )
                        if (consumerHistory != null) {
                            if (mesh.vertexCount > 0) {
                                consumerHistory.record(sceneLine.pipeline, sceneLine.consumerTextures)
                            }
                            if (sceneLine.line.emissive) {
                                consumerHistory.snapshotEmitter(
                                    program = sceneLine.pipeline,
                                    bloomReach = sceneLine.line.bloomReach,
                                    drawsSomething = mesh.vertexCount > 0,
                                ) { redrawBinding, values ->
                                    drawLine(
                                        binding = redrawBinding,
                                        pipeline = sceneLine.pipeline,
                                        mesh = mesh,
                                        frame = frame,
                                        consumerUniforms = emptyMap(),
                                        consumerTextures = emptyMap(),
                                        emissionPass = 1,
                                        consumerReplay = values,
                                    )
                                    endLineEmissionPass(redrawBinding, sceneLine.pipeline)
                                }
                            }
                        }
                        if (mapOrderIndex == lastEmissiveReferenceIndex) {
                            drawBloomPhase(binding, checkNotNull(consumerHistory))
                            currentBlend = null
                        }
                        mapOrderIndex += 1
                    }
                    applyPremultipliedBlendMode(binding, BlendMode.OVER)
                }

                is DrawnThingReference.ModelAt -> {
                    val run = ArrayList<SceneModel>()
                    while (mapOrderIndex < scene.mapOrder.size) {
                        val reference = scene.mapOrder[mapOrderIndex] as? DrawnThingReference.ModelAt ?: break
                        run += scene.models[reference.index]
                        mapOrderIndex += 1
                    }
                    val resolvedModels = run.mapNotNull { model ->
                        drawTimePlacement(model.placement)?.let { resolveModel(model, camera, it) }
                    }
                    // ADR 0030: Model runs are the map-regime runs that test AND write depth because
                    // a mesh has to occlude itself. `drawModels` owns the whole run's depth state.
                    // ADR 0097: a frame's Lighting replaces ADR 0026's light for its models; without
                    // one, `adr0026ModelLight` is that light exactly.
                    val modelLight = lighting?.model ?: adr0026ModelLight(camera)
                    drawModels(
                        binding = binding,
                        pipelines = modelPipelines,
                        models = resolvedModels,
                        lightDirectionCameraSpace = modelLight.directionCameraSpace,
                        textureBindingObserver = consumerHistory?.let { history ->
                            { unit: Int, texture: Int -> history.recordTextureBinding(unit, texture) }
                        },
                        ambient = modelLight.ambient,
                        diffuse = modelLight.diffuse,
                        terminatorSoftness = modelLight.terminatorSoftness,
                    )
                    // A model writes depth (ADR 0030), so a later sticker run's anchors read a new copy.
                    stickerAnchorDepthStale = true
                }

                is DrawnThingReference.StickerAt -> {
                    val run = ArrayList<SceneSticker>()
                    while (mapOrderIndex < scene.mapOrder.size) {
                        val reference = scene.mapOrder[mapOrderIndex] as? DrawnThingReference.StickerAt ?: break
                        run += scene.stickers[reference.index]
                        mapOrderIndex += 1
                    }
                    // ADR 0038 records the pre-existing cull-state gap: `drawStickers` owns no cull
                    // state. The quad has the ground quad's winding, so it remains front-facing.
                    // ADR 0102: in a frame whose displaced ground writes depth, a billboard is drawn
                    // whole or not at all by the depth at its anchor, read from a copy taken here --
                    // after everything that wrote depth before this run.
                    val anchorDepth = stickerAnchorDepth?.takeIf {
                        anchorTestsBillboards && run.any { sticker -> sticker.isBillboard() }
                    }
                    if (anchorDepth != null && stickerAnchorDepthStale) {
                        captureStickerAnchorDepth(binding, anchorDepth, checkNotNull(surfaceFramebuffer))
                        stickerAnchorDepthStale = false
                    }
                    val resolvedStickers = run.mapNotNull {
                        mapAnchoredSticker(it, anchorDepthTest = anchorDepth != null && it.isBillboard())
                    }
                    drawStickers(binding, stickerPipeline, StickerWorld(resolvedStickers, anchorDepth?.texture))
                    consumerHistory?.recordStickerRun(resolvedStickers)
                }
            }
        }

        drawLabelPhase(binding)
        drawScreenStack(binding)
    }

    /**
     * ADR 0080's emission redraw and dual-Kawase chain, immediately after the last emitter.
     *
     * Each redraw re-uploads its grid into buffers owned by a pipeline shared with the normal pass.
     * This happens in the middle of that pass; the next ordinary [drawGeometry] call re-uploads its
     * own vertex and index bytes before drawing.
     */
    private fun drawBloomPhase(binding: GlBinding, consumerHistory: ConsumerValueHistory) {
        val bloom = bloom ?: return
        val resources = bloomResources ?: return
        val emitters = consumerHistory.emitters
        if (emitters.isEmpty()) return
        // The consumer units as the normal pass leaves them, which the restore below returns to.
        val unitsAtNormalPassEnd = consumerHistory.currentBindings()
        val framebuffer = requireNotNull(surfaceFramebuffer) {
            "bloom requires the main offscreen framebuffer"
        }
        val depthRenderbuffer = requireNotNull(surfaceDepthRenderbuffer) {
            "bloom requires the main offscreen depth renderbuffer"
        }
        require(resources.sharedDepthRenderbuffer == depthRenderbuffer) {
            "the emission image must share the main offscreen depth renderbuffer"
        }

        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, resources.emission.framebuffer)
        binding.viewport(0, 0, resources.emission.width, resources.emission.height)
        binding.clearColor(0f, 0f, 0f, 0f)
        binding.clear(GL_COLOR_BUFFER_BIT)
        binding.enable(GL_DEPTH_TEST)
        binding.depthFunc(GL_GEQUAL)
        binding.depthMask(false)
        binding.disable(GL_CULL_FACE)
        binding.enable(GL_BLEND)
        binding.blendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD)
        binding.blendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)

        // Each emitter is redrawn with the grid or line mesh its normal draw resolved moments earlier,
        // so the identical geometry; the far band redraws a subset of them with the same consumer values.
        for (emitter in emitters) drawEmissionRedraw(binding, emitter)

        // ADR 0085's far band, only when some emitter asks for it with a weight that adds anything:
        // with every bloomReach at zero (or a zero reachGain) no extra draw happens and the frame is
        // the one ADR 0083 drew.
        val farBandLevel = bloomFarBandLevel(bloom)
        val someEmitterReaches = emitters.any { it.bloomReach > 0f }
        val farBand = if (farBandLevel != null && bloomHasFarBand(bloom, someEmitterReaches)) {
            BloomFarBand(farBandLevel) {
                drawBloomFarBand(binding, emitters)
            }
        } else {
            null
        }

        drawBloom(binding, resources, bloom, framebuffer, farBand)

        // Every value here is owned by this loop; asking the driver what the just-run chain changed
        // would add synchronous glGet* calls and native allocations to every bloom frame. Programs,
        // vertex arrays, buffers and generic texture bindings need no restoration because the next
        // drawGeometry binds and uploads all of them for itself.
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer)
        binding.viewport(0, 0, scene.outputPixelSize.width, scene.outputPixelSize.height)
        binding.enable(GL_DEPTH_TEST)
        binding.depthFunc(GL_GEQUAL)
        binding.depthMask(false)
        binding.disable(GL_CULL_FACE)
        binding.enable(GL_BLEND)
        binding.blendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD)

        // Consumer locations belong to a shared program and omitted values deliberately retain that
        // program's previous value; a sampler an omitting draw inherits samples whatever its unit then
        // holds. Emission and far redraws and the bloom chain disturb both, so before the loop
        // continues every consumer texture unit gets back the texture the normal pass left on it,
        // whoever bound it, and every program the redraws touched gets back every value its shadow
        // holds -- everything RenG has set on it since link, as the normal pass left it (ADR 0080's
        // 2026-10-21 and 2026-10-22 amendments).
        consumerHistory.restoreTextureUnits(binding, unitsAtNormalPassEnd)
        for (index in emitters.indices) {
            val pipeline = emitters[index].program
            val program = pipeline.program
            // Each program once, at its first emitter; emitters are few, so a scan beats a set.
            if (emitters.indexOfFirst { it.program.program == program } != index) continue
            binding.useProgram(program)
            restoreConsumerValues(binding, pipeline)
        }
    }

    /**
     * One emitter drawn with its emission flag (`rengGeometryEmissionPass` or `rengLineEmissionPass`) at
     * one, into whatever target is bound.
     */
    private fun drawEmissionRedraw(binding: GlBinding, emitter: BloomEmitter) {
        emitter.redraw(binding, emitter.values)
    }

    /**
     * ADR 0085: every emitter with a positive [com.rohittp.reng.Geometry.bloomReach], drawn again into
     * the target [drawBloom] has bound, with the grid, view-projection and consumer values of its
     * emission redraw and `rengGeometryEmissionPass` at one.
     *
     * The target is the full-resolution reach image, which shares the main depth renderbuffer, so the depth state is the emission redraw's. Each emitter's
     * premultiplied light is scaled by its reach through the blend constant's alpha and composited
     * over the reach image as the emission redraw composites (`CONSTANT_ALPHA, ONE_MINUS_SRC_ALPHA`;
     * alpha `ONE, ONE_MINUS_SRC_ALPHA`, unscaled). `reachGain` is applied later, unclamped, where the
     * reach image's level is added to the chain.
     *
     * A consumer value an emitter omits inherits its program's previous value, so a far redraw, like
     * the emission redraw, replays [BloomEmitter.values]: every value its program held and the texture
     * on each unit its samplers read, at its normal draw. The blend colour is
     * returned to GL's default afterwards; it is a member of the Restore Set, so the consumer's own
     * value comes back when the draw returns either way.
     */
    private fun drawBloomFarBand(
        binding: GlBinding,
        emitters: List<BloomEmitter>,
    ) {
        binding.enable(GL_DEPTH_TEST)
        binding.depthFunc(GL_GEQUAL)
        binding.depthMask(false)
        binding.disable(GL_CULL_FACE)
        binding.enable(GL_BLEND)
        binding.blendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD)
        binding.blendFuncSeparate(GL_CONSTANT_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        for (emitter in emitters) {
            // An emitter with an empty grid bound nothing in the emission redraw, and draws nothing here.
            if (!emitter.drawsSomething) continue
            val reach = emitter.bloomReach
            if (reach <= 0f) continue
            binding.blendColor(0f, 0f, 0f, reach)
            drawEmissionRedraw(binding, emitter)
        }
        binding.blendColor(0f, 0f, 0f, 0f)
    }

    /**
     * ADR 0034's phase 5: every label the placement pass left standing, drawn after the whole map
     * regime and before the screen regime's first bind, with the depth test off.
     *
     * **This sits here, between the merged map walk and [drawScreenStack], and the position is the whole
     * contract.** A label carries its meaning by being *readable* — a half-covered pin is still a pin
     * and a half-covered label is nothing — so it wins over every map-regime pass. It loses to the
     * screen regime, because that is where a consumer puts a HUD, an attribution badge or a cursor,
     * and a label painting over those would make the consumer's own overlay unreliable in a way they
     * cannot fix: they do not control where labels land. Both halves of that are things the losing
     * party can do something about, which is why phase 5 rather than 4 or 6.
     *
     * **One batch, and the phase is what guarantees it.** [drawLabels] issues one `glDrawElements`
     * per [LabelBatch] however many glyphs the batch carries, and a program switch inside a batch is
     * a flush. Merging labels into [Scene.screenOrder] would let one consumer sticker landing between
     * two labels split the batch in two, making the label draw count a function of the consumer's
     * plan rather than of the label content. A fourth list drawn as its own phase has exactly one
     * batch by construction.
     *
     * The depth state belongs to [beginLabelPass] rather than to this method. Model and Sticker runs
     * own their depth state; Geometry-run depth state is set at this level because [drawGeometry]
     * runs a consumer's shader pair and establishes none of its own. The label pass runs a program
     * RenG wrote, so it owns its state: the `disable(GL_DEPTH_TEST)` every map-run type leaves it
     * needing, and no depth write at all, so nothing about ADR 0027's billboard fix or
     * ADR 0030's exit mask moves. [drawScreenStack] then disables the test again for itself,
     * idempotently, exactly as it did before this phase existed.
     */
    private fun drawLabelPhase(binding: GlBinding) {
        drawIconPass(binding)
        if (scene.labels.isEmpty()) return
        val pipeline = requireNotNull(labelPipeline) {
            "a scene carrying labels must be drawn with a label pipeline"
        }
        drawLabels(binding, pipeline, LabelWorld(scene.outputPixelSize, scene.labels))
    }

    /**
     * Phase 5's first half: **every icon, before every glyph.**
     *
     * An icon and its text are one symbol, and MapLibre draws a symbol's icon beneath its text
     * because a plate is a backdrop for a name -- a name half-covered by its own shield is
     * unreadable, and a shield half-covered by its own name is still a shield. RenG takes the same
     * order for the same reason.
     *
     * **It is stated as a phase order rather than a per-symbol one, and that is the batch's
     * doing.** A batch is per atlas texture, glyphs and sprites are two different textures, and one
     * program switch inside a batch is a flush. Interleaving symbol by symbol -- icon, its text,
     * next icon, next text -- would cost a texture bind and a program bind per symbol and would make
     * the label pass's draw count a function of how many symbols carry icons. Two draws, whole-phase
     * ordered, is the only shape under which "icons beneath text" survives batching at all. The cost
     * is real and stated: one symbol's icon is beneath *every* symbol's text, not only its own, so
     * two symbols overlapping enough for it to matter would show the far label's glyphs over the
     * near symbol's plate. Collision exists precisely to keep that pair off the screen together.
     *
     * The pass owns its own GL state ([beginIconPass]) exactly as [drawLabels] does, so this runs
     * straight after the merged map walk with the depth test still on and turns it off itself.
     */
    private fun drawIconPass(binding: GlBinding) {
        if (scene.icons.isEmpty()) return
        val pipeline = requireNotNull(iconPipeline) {
            "a scene carrying icons must be drawn with an icon pipeline"
        }
        drawIcons(binding, pipeline, IconWorld(scene.outputPixelSize, scene.icons))
    }

    /**
     * ADR 0024's screen regime: one ordered stack across every drawn-thing type, composited on top
     * of the whole map regime with depth testing off. The order is [Scene.screenOrder] exactly —
     * `MercatorSpatialPlanner` already applied `CONTEXT.md`'s rule (greater `position.z` composites
     * on top, ties keep stable plan order with stickers before models), and re-sorting it here is
     * the duplicate this method exists instead of.
     *
     * **It walks the merged order rather than a sticker list, even though the stack is stickers-only
     * today.** ADR 0029 refuses a `SCREEN`-positioned [com.rohittp.reng.Model] at frame planning, so
     * no model can legitimately reach here — but building the stack out of `Scene.stickers` would
     * hard-code that refusal into the loop's *shape*, and the day ADR 0029 is revisited the merge
     * would have to be reinvented. A model reaching here is a contract violation and is reported as
     * one, exactly as [resolveModel] reports the same violation from the map side.
     *
     * The program is bound per **element** rather than once per type, so interleaving two types in
     * one stack costs a program switch and nothing else. With one type it binds once.
     */
    private fun drawScreenStack(binding: GlBinding) {
        if (scene.screenOrder.isEmpty()) return

        binding.disable(GL_DEPTH_TEST)
        var boundProgram: Int? = null
        var stickerBlend = BlendMode.OVER
        for (reference in scene.screenOrder) {
            when (reference) {
                is DrawnThingReference.StickerAt -> {
                    if (boundProgram != stickerPipeline.program) {
                        beginStickerPass(binding, stickerPipeline)
                        boundProgram = stickerPipeline.program
                        stickerBlend = BlendMode.OVER
                    }
                    val sticker = screenCompositedSticker(scene.stickers[reference.index])
                    if (sticker.blend != stickerBlend) {
                        applyPremultipliedBlendMode(binding, sticker.blend)
                        stickerBlend = sticker.blend
                    }
                    drawOneSticker(binding, stickerPipeline, sticker)
                }
                is DrawnThingReference.ModelAt -> throw IllegalArgumentException(
                    "ADR 0029 refuses a SCREEN-positioned Model before drawing; one reached the screen stack",
                )
                is DrawnThingReference.GeometryAt -> throw IllegalArgumentException(
                    "a Geometry has no Placement and can never reach the screen stack",
                )
                is DrawnThingReference.LineAt -> throw IllegalArgumentException(
                    "a Line3D has no Placement and can never reach the screen stack",
                )
            }
        }
        applyPremultipliedBlendMode(binding, BlendMode.OVER)
    }

    /**
     * Phase 1, at whichever of the two ground entry points this frame's projection mode names.
     *
     * **There are two of them and a globe frame must reach the second.** [drawGround] draws one shared,
     * subdivided grid per tile with a per-tile matrix; [drawGlobeGround] draws one shared,
     * subdivided grid per tile with a per-tile `vec4` of edges and one matrix for the whole frame.
     * Routing a globe frame to the first would draw a tangent plane — which is not obviously wrong on
     * screen at high zoom, and is exactly the kind of defect that survives a look at the output — so
     * the choice is an exhaustive `when` over the sealed camera rather than a flag.
     *
     * Every one of `drawGlobeGround`'s inputs is derived here from what the tiles already carry:
     * `globeGroundTileEdges` from each instance's own `(lod, tileY, unwrappedX)`, and the frame's one
     * granularity from the camera and that same LOD. The tiles all sit at one LOD because
     * `selectGlobeTiles` emits one, which is the premise `globeGroundCellsPerTileSide` is written
     * against: two meshes sharing a sphere edge at different granularities leave a sliver of
     * background between them.
     */
    private fun drawGroundPhase(binding: GlBinding) {
        val terrain = scene.terrain
        val blendFrame = scene.basemapBlend?.let { blend ->
            GroundBlendFrame(
                mask = blend.mask,
                frameWidth = scene.outputPixelSize.width.toFloat(),
                frameHeight = scene.outputPixelSize.height.toFloat(),
            )
        }
        val dem = terrain?.let {
            GroundDemUniforms(
                decode = it.decode,
                interiorSizePx = it.interiorSizePx,
                // Narrowed within `Float`'s range: a plan may carry any finite `Double` (ADR 0100,
                // 0101), and one past `Float.MAX_VALUE` must not become an infinite uniform.
                exaggeration = it.exaggeration.toFiniteFloat(),
                floorMetres = it.floorMetres?.toFiniteFloat() ?: NO_GROUND_FLOOR_METRES,
            )
        }
        fun mercatorTiles(source: List<SceneGroundTile>, camera: ResolvedMercatorCamera): List<ResolvedGroundTile> =
            source.map { tile ->
                val cap = tile.instance.cap
                val lodScale = (1L shl tile.instance.lod).toDouble()
                val lastRow = (1L shl tile.instance.lod) - 1L
                val northEdge = cap == null && tile.instance.tileY.toLong() == 0L
                val southEdge = cap == null && tile.instance.tileY.toLong() == lastRow
                fun stripOf(strips: GroundEdgeStrips?): Int? = when {
                    cap == GroundCap.NORTH || northEdge -> strips?.northTexture
                    cap == GroundCap.SOUTH || southEdge -> strips?.southTexture
                    else -> null
                }
                fun oppositeStripOf(strips: GroundEdgeStrips?): Int? =
                    strips?.southTexture?.takeIf { northEdge && southEdge }
                val worldStrip = stripOf(tile.worldStrips)
                val blendWorldStrip = stripOf(tile.blendWorldStrips)
                val capMode = when {
                    worldStrip == null -> 0
                    cap == GroundCap.NORTH -> GROUND_CAP_MODE_NORTH
                    cap == GroundCap.SOUTH -> GROUND_CAP_MODE_SOUTH
                    northEdge && southEdge -> GROUND_CAP_MODE_BOTH_EDGES
                    northEdge -> GROUND_CAP_MODE_NORTH_EDGE
                    southEdge -> GROUND_CAP_MODE_SOUTH_EDGE
                    else -> 0
                }
                ResolvedGroundTile(
                    modelViewProjection = composeGroundModelViewProjection(
                        camera,
                        resolveBasemapTileQuad(tile.instance, camera),
                    ),
                    texture = tile.texture,
                    colourWindow = tile.colourWindow,
                    blendTexture = tile.blendTexture,
                    blendColourWindow = tile.blendColourWindow,
                    uvV = when (cap) {
                        GroundCap.NORTH -> NORTH_POLAR_CAP_UV_V
                        GroundCap.SOUTH -> SOUTH_POLAR_CAP_UV_V
                        null -> ORDINARY_TILE_UV_V
                    },
                    worldStrip = worldStrip,
                    blendWorldStrip = blendWorldStrip,
                    oppositeWorldStrip = oppositeStripOf(tile.worldStrips),
                    blendOppositeWorldStrip = oppositeStripOf(tile.blendWorldStrips),
                    capMode = capMode,
                    capSpanTiles = tile.instance.capSpanTiles.toFloat(),
                    // The canonical column, not the unwrapped one: the strip sampler repeats, and a world copy
                    // thousands of worlds away would spend the Float's mantissa on the copy index.
                    capWorldUStart = (tile.instance.canonicalX.toDouble() / lodScale).toFloat(),
                    capWorldUWidth = (1.0 / lodScale).toFloat(),
                    capLodScale = lodScale.toFloat(),
                    capTileSideLogicalPixels = (camera.worldSizeLogicalPixels / lodScale).toFloat(),
                    worldStripSide = tile.worldStrips?.sidePx?.toFloat() ?: 1f,
                    blendWorldStripSide = tile.blendWorldStrips?.sidePx?.toFloat() ?: 1f,
                    waterMask = tile.waterMask,
                    waterWindow = tile.waterWindow,
                    waveAddress = tile.waveAddress(),
                    elevation = tile.elevation?.let { demTile ->
                        val tileDem = groundTileDemOf(demTile, tile.instance.lod)
                        MercatorGroundTileDem(
                            dem = when (cap) {
                                GroundCap.NORTH -> polarCapDem(tileDem, north = true)
                                GroundCap.SOUTH -> polarCapDem(tileDem, north = false)
                                null -> tileDem
                            },
                            mercatorY = when (cap) {
                                GroundCap.NORTH -> NORTH_POLAR_CAP_UV_V
                                GroundCap.SOUTH -> SOUTH_POLAR_CAP_UV_V
                                null -> mercatorTileYEdges(tile.instance.lod, tile.instance.tileY)
                            },
                        )
                    },
                )
            }

        // ADR 0104: a globe ground draws its tiles, then the wedges that close the poles through the cap
        // twin. Caps and tiles never overlap -- they share only the 85.0511-degree edge -- so drawing the
        // caps second changes no pixel a tile owns.
        class GlobeGround(val tiles: List<ResolvedGlobeGroundTile>, val caps: List<ResolvedGlobeGroundTile>)
        fun globeGround(source: List<SceneGroundTile>): GlobeGround {
            val tiles = ArrayList<ResolvedGlobeGroundTile>(source.size)
            val caps = ArrayList<ResolvedGlobeGroundTile>()
            for (tile in source) {
                val edges = globeGroundTileEdges(
                    lod = tile.instance.lod,
                    tileY = tile.instance.tileY.toLong(),
                    unwrappedX = tile.instance.unwrappedX,
                )
                val tileDem = tile.elevation?.let { groundTileDemOf(it, tile.instance.lod) }
                tiles += ResolvedGlobeGroundTile(
                    edges = edges,
                    texture = tile.texture,
                    colourWindow = tile.colourWindow,
                    blendTexture = tile.blendTexture,
                    blendColourWindow = tile.blendColourWindow,
                    elevation = tileDem,
                    waterMask = tile.waterMask,
                    waterWindow = tile.waterWindow,
                    waveAddress = tile.waveAddress(),
                )
                // A top- or bottom-row tile also paints the cap above or below it, because web Mercator
                // ends at 85.0511 degrees and a sphere shows the hole that leaves. At lod 0 one tile is
                // both rows and draws both caps, which is why these are two independent conditions.
                for (north in listOf(true, false)) {
                    val row = if (north) 0L else (1L shl tile.instance.lod) - 1L
                    if (tile.instance.tileY.toLong() != row) continue
                    val strips = tile.worldStrips?.let { primary ->
                        GlobePolarCapStrips(
                            strip = if (north) primary.northTexture else primary.southTexture,
                            stripSidePixels = primary.sidePx.toFloat(),
                            blendStrip = tile.blendWorldStrips?.let { if (north) it.northTexture else it.southTexture },
                            blendStripSidePixels = (tile.blendWorldStrips?.sidePx ?: primary.sidePx).toFloat(),
                            sharpFadeRadians = globePolarCapSharpFadeRadians(
                                lod = tile.instance.lod,
                                textureSidePixels = primary.sidePx,
                                windowScale = tile.colourWindow.scale,
                            ),
                        )
                    }
                    caps += ResolvedGlobeGroundTile(
                        edges = globeGroundPolarCapEdges(edges, north = north),
                        texture = tile.texture,
                        // The cap carries the same window as the tile it hangs from: its collapsed v
                        // lands on the window's own edge, which is the tile's last row inside the
                        // ancestor rather than the ancestor's.
                        colourWindow = tile.colourWindow,
                        blendTexture = tile.blendTexture,
                        blendColourWindow = tile.blendColourWindow,
                        uvV = if (north) NORTH_POLAR_CAP_UV_V else SOUTH_POLAR_CAP_UV_V,
                        elevation = tileDem?.let { polarCapDem(it, north = north) },
                        waterMask = tile.waterMask,
                        waterWindow = tile.waterWindow,
                        polarCapStrips = strips,
                    )
                }
            }
            return GlobeGround(tiles, caps)
        }
        when (camera) {
            is ResolvedMercatorCamera -> {
                val elevation = dem?.let {
                    MercatorGroundElevationFrame(
                        dem = it,
                        // `projectMercator`'s own altitude scale with its `1 / cos(latitude)` term
                        // left out, because the vertex shader applies that per vertex -- see
                        // [TERRAIN_GROUND_VERTEX_SOURCE].
                        equatorialLogicalPixelsPerMetre =
                            (camera.worldSizeLogicalPixels / WORLD_CIRCUMFERENCE_METRES).toFloat(),
                    )
                }
                val groundLighting = lighting?.ground
                drawGround(
                    binding = binding,
                    pipeline = groundPipeline.forTreatment(
                        GroundTreatment.of(lit = groundLighting != null, water = water != null),
                    ),
                    tiles = mercatorTiles(scene.groundTiles, camera),
                    // Mercator has no curvature claim on the granularity, so terrain's is the whole
                    // answer -- and `groundCellsPerTileSide` is still where it is spent, so the cap and
                    // the reconciliation rule live in one place for both projections.
                    cellsPerTileSide = frameGroundCells,
                    elevation = elevation,
                    blend = blendFrame,
                    lighting = groundLighting,
                    water = water,
                )
            }

            is ResolvedGlobeCamera -> {
                val groundLighting = lighting?.ground
                val unlitGlobePipeline = requireNotNull(globeGroundPipeline) {
                    "a globe frame carrying ground tiles must be drawn with the globe ground pipeline"
                }
                val globePipeline = unlitGlobePipeline.forTreatment(
                    GroundTreatment.of(lit = groundLighting != null, water = water != null),
                )
                val unitSphereToClip = composeGlobeGroundUnitSphereToClip(camera)
                val elevation = dem?.let {
                    GlobeGroundElevationFrame(
                        dem = it,
                        // `globeMetresToLogicalPixels(R) / R`, which is `1 / a` and independent of
                        // zoom -- written as the quotient so it follows the one function that owns
                        // the globe's metre scale. A sphere has no `1 / cos(latitude)`.
                        radialMultiplePerMetre = (
                            globeMetresToLogicalPixels(camera.radiusLogicalPixels) /
                                camera.radiusLogicalPixels
                            ).toFloat(),
                    )
                }
                val treatment = GroundTreatment.of(lit = groundLighting != null, water = water != null)
                val ground = globeGround(scene.groundTiles)
                // The pass's one depth answer for both calls, on [drawGlobeGround]'s own rule: a cap
                // carries its tile's DEM, so it is displaced exactly when its tile is.
                val writeDepth = elevation != null && ground.tiles.any { it.elevation != null }
                drawGlobeGround(
                    binding = binding,
                    pipeline = globePipeline,
                    tiles = ground.tiles,
                    unitSphereToClip = unitSphereToClip,
                    // The frame's one granularity: the globe's curvature claim and terrain's, reconciled
                    // by `max` and capped by the grid's own 16-bit-index ceiling. Two meshes sharing an
                    // edge on the sphere must be subdivided identically, so this is one number for the
                    // whole ground and never one per tile.
                    cellsPerTileSide = frameGroundCells,
                    elevation = elevation,
                    blend = blendFrame,
                    lighting = groundLighting,
                    water = water,
                    writeDepth = writeDepth,
                )
                if (ground.caps.isNotEmpty()) {
                    drawGlobeGround(
                        binding = binding,
                        pipeline = unlitGlobePipeline.capsForTreatment(treatment),
                        tiles = ground.caps,
                        unitSphereToClip = unitSphereToClip,
                        cellsPerTileSide = frameGroundCells,
                        elevation = elevation,
                        blend = blendFrame,
                        lighting = groundLighting,
                        water = water,
                        writeDepth = writeDepth,
                    )
                }
            }
        }
    }

    /**
     * One [SceneTileDem] narrowed to the four `Float`s [GroundTileDem] hands the shader, plus the
     * one metric a shaded ground needs and a displacing one does not.
     *
     * **[lod] is the *requested* tile's, never the DEM's source LOD.** The number answers "how many
     * metres of ground does one grid unit of this tile span", and the grid belongs to the tile being
     * drawn; under overzoom the source DEM is coarser and its own side would be too large by exactly
     * `childScale`, which would flatten every slope by the same factor.
     */
    private fun groundTileDemOf(tile: SceneTileDem, lod: Int): GroundTileDem = GroundTileDem(
        demTexture = tile.demTexture,
        window = floatArrayOf(
            tile.window.uMinimum.toFloat(),
            tile.window.uMaximum.toFloat(),
            tile.window.vMinimum.toFloat(),
            tile.window.vMaximum.toFloat(),
        ),
        tileSideMetres = (WORLD_CIRCUMFERENCE_METRES / (1L shl lod).toDouble()).toFloat(),
    )

    /**
     * A polar cap wedge's DEM window: its tile's own, with `v` collapsed onto the edge the cap hangs
     * from, exactly as [NORTH_POLAR_CAP_UV_V] collapses the colour texture's.
     *
     * The cap covers the world above +85.0511 degrees or below -85.0511, which web Mercator does not
     * tile at all, so no DEM texel describes it. The honest elevation there is the one at the tile's
     * own last row, continued outward -- the same answer [padDemTexture]'s `WORLD_EDGE` fill gives
     * the ring for the same region, so the cap and the tile it hangs from meet at one height.
     */
    private fun polarCapDem(tile: GroundTileDem, north: Boolean): GroundTileDem {
        val v = if (north) tile.window[2] else tile.window[3]
        return GroundTileDem(
            demTexture = tile.demTexture,
            window = floatArrayOf(tile.window[0], tile.window[1], v, v),
            tileSideMetres = tile.tileSideMetres,
        )
    }

    /**
     * One [Placement] resolved against this frame's camera at draw time, or `null` when the globe is
     * standing in front of it.
     *
     * **`null` is not a failure and is not a viewport test.** ADR 0038 culls the far hemisphere, and
     * a placement on it projects to a perfectly ordinary pixel — an antipodal one lands dead centre
     * with a large positive `w`, because `w` is the distance in front of the *camera plane* and a
     * camera outside the sphere has the whole planet in front of it. Nothing about the projected
     * value distinguishes it, which is why `resolveGlobePlacement` answers the limb-plane question
     * separately and this is where that answer is spent.
     *
     * **The cull is here rather than in the plan** because `Scene` requires every sticker and every
     * model to be named exactly once by `mapOrder` or `screenOrder`: a plan that dropped a hidden
     * placement would be indistinguishable from a caller that forgot to build the orders, which is
     * the one thing that check exists to catch. `planGlobeSpatial` therefore keeps every entry and
     * discards the horizon verdict, and this re-resolution — the same re-resolution Mercator has
     * always done here, on the same purity argument — recovers it.
     *
     * Under Mercator this is `resolvePlacement` and nothing else, so no mercator pixel moves.
     */
    private fun drawTimePlacement(rawPlacement: Placement): ResolvedPlacement? {
        val placement = groundResolved(rawPlacement)
        return when (camera) {
            is ResolvedMercatorCamera -> resolvePlacement(placement, camera).requireResolvedAtDrawTime()
            is ResolvedGlobeCamera -> {
                val resolved = resolveGlobePlacement(placement, camera).requireResolvedAtDrawTime()
                if (resolved.beyondHorizon) null else resolved.placement
            }
        }
    }

    /**
     * ADR 0040's `GROUND_RELATIVE`, spent: the declared altitude becomes an offset above the surface
     * the ground drew under the anchor in this same frame.
     *
     * **The whole of the resolution is an addition in metres, and that is not a shortcut.** Both
     * projections already carry altitude in metres all the way to their own conversion --
     * `projectMercator`'s `altitude / (C * cos latitude)` and `projectGlobe`'s `R + altitude * R / a`
     * -- and both of those conversions are the *same expression* the corresponding ground vertex
     * shader applies to its DEM metres. So adding here puts the anchor on the ground in both modes
     * with no mode-specific arithmetic, and a second conversion would be the drift ADR 0039's erratum
     * warns about wearing a helpful face.
     *
     * **No lift.** [GROUND_DRAPE_LIFT_METRES] exists for a surface drawn coplanar with the ground; a
     * sticker is a screen-parallel billboard carrying one depth and a model has volume and writes its
     * own, so neither is a second copy of the terrain. Task 14's spike says so in as many words, and
     * lifting them would move a pin off the ridge it was asked to stand on to fix a defect it does
     * not have.
     *
     * `GROUND_RELATIVE` on a `SCREEN` position cannot reach here: `Placement`'s own `require` refuses
     * that pairing at construction, which is why this reads the mode and never the anchoring.
     */
    private fun groundResolved(placement: Placement): Placement {
        if (placement.altitudeMode != AltitudeMode.GROUND_RELATIVE) return placement
        val surface = groundSurface ?: return placement
        // A globe map position past Mercator's limit (ADR 0103) reads the ground at the limit, the row a
        // globe's polar cap carries its DEM from (ADR 0094), tapered toward sea level as the cap's vertex
        // stage tapers it (ADR 0104), as a polar `Line3D` point does; within the limit the coercion is the
        // identity and the taper is 1, and a Mercator frame never carries such a position.
        val groundLatitude =
            placement.position.x.coerceIn(-MERCATOR_MAXIMUM_LATITUDE_DEGREES, MERCATOR_MAXIMUM_LATITUDE_DEGREES)
        val metres = surface.elevationMetresBeneath(
            latitude = groundLatitude,
            unwrappedLongitude = placement.position.y,
            cellsPerTileSide = frameGroundCells,
        )?.let { it * globePolarCapElevationTaper(placement.position.x) } ?: return placement
        // Rebuilt rather than copied: `Placement` is a hand-written class with an `init` contract and
        // no `copy`, and every field is carried across so that a field added later fails to compile
        // here instead of being silently dropped from every ground-relative placement.
        return Placement(
            positionMode = placement.positionMode,
            position = Vector3(placement.position.x, placement.position.y, placement.position.z + metres),
            rotationMode = placement.rotationMode,
            rotation = placement.rotation,
            scaleMode = placement.scaleMode,
            scale = placement.scale,
            altitudeMode = placement.altitudeMode,
        )
    }

    /**
     * The drape a `GROUND_RELATIVE` [Geometry] rides, or `null` for every other geometry and every
     * frame with no drawn terrain.
     *
     * **[GROUND_DRAPE_LIFT_METRES] is added here rather than by the caller** so that the one place
     * that decides a geometry is coplanar with the ground is the one place that pays for it, and so
     * that a node over a coverage gap -- where the lookup answers `null` -- gets neither the surface
     * nor the lift, which is what keeps the gap flat at exactly the altitude the consumer declared.
     */
    /** What every line in this frame is drawn with (ADR 0099): the camera, the output and the light. */
    private fun lineFrame(): LineFrame = LineFrame(
        viewProjection = camera.viewProjection.toColumnMajorFloatArray(),
        view = camera.viewMatrix.toColumnMajorFloatArray(),
        viewportWidth = scene.outputPixelSize.width.toFloat(),
        viewportHeight = scene.outputPixelSize.height.toFloat(),
        focalLogicalPixels = when (camera) {
            is ResolvedMercatorCamera -> camera.cameraDistanceLogicalPixels
            is ResolvedGlobeCamera -> camera.cameraDistanceLogicalPixels
        }.toFloat(),
        light = lighting?.model ?: adr0026ModelLight(camera),
        lightingPresent = lighting != null,
        frameIndex = scene.frameIndex,
    )

    /**
     * ADR 0040's `GROUND_RELATIVE` for a line: the surface this frame drew, sampled under each point, or
     * `null` -- and so `ABSOLUTE` -- where it drew none, exactly as a Placement resolves.
     */
    private fun lineGroundFor(line: Line3D): LineGround? {
        if (line.altitudeMode != AltitudeMode.GROUND_RELATIVE) return null
        val surface = groundSurface ?: return null
        return LineGround { latitude, unwrappedLongitude ->
            surface.elevationMetresBeneath(
                latitude = latitude,
                unwrappedLongitude = unwrappedLongitude,
                cellsPerTileSide = frameGroundCells,
            )
        }
    }

    /** Ground tiles already carry camera culling, DEM ownership and the frame's selected LOD. */
    private fun drapeGeometries(binding: GlBinding): Map<Int, DrapedGeometry> {
        val cache = geometryDrapeCache ?: return emptyMap()
        cache.beginFrame()
        if (forceCpuGeometryDrape || groundSurface == null || scene.groundTiles.isEmpty()) return emptyMap()
        val terrain = scene.terrain ?: return emptyMap()
        val program = cache.program(globe = camera is ResolvedGlobeCamera) ?: return emptyMap()
        // The feedback pass is judged by the flags it raises, so the queue must hold none of the
        // frame's earlier steps; one that does is kept for drawFrame, and this frame drapes on the CPU.
        val earlier = GlErrorQueue.firstOwnError(binding)
        if (earlier != GL_NO_ERROR) {
            drainedOwnError = earlier
            return emptyMap()
        }
        // A pitched Mercator frame's ground mixes LODs, near tiles finer than far ones. The ground draws
        // each tile at the frame's one cells-per-side whatever its LOD, and each part here is keyed,
        // lifted and DEM-sampled with its own tile's LOD, so a part lies on exactly its tile's ground.
        cache.groundLodsThisFrame = scene.groundTiles.map { it.instance.lod }.distinct().size
        val dem = GroundDemUniforms(
            decode = terrain.decode,
            interiorSizePx = terrain.interiorSizePx,
            exaggeration = terrain.exaggeration.toFiniteFloat(),
            floorMetres = terrain.floorMetres?.toFiniteFloat() ?: NO_GROUND_FLOOR_METRES,
        )
        val draped = HashMap<Int, DrapedGeometry>()
        // Cleanup writes indexed slot 0 even when there are no parts to capture.
        cache.bindFeedback(binding)
        binding.enable(GL_RASTERIZER_DISCARD)
        try {
            scene.geometries.forEachIndexed { index, item ->
                if (groundDrapeFor(item.geometry) != null) {
                    drapeGeometry(
                        binding = binding,
                        cache = cache,
                        program = program,
                        camera = camera,
                        geometry = item.geometry,
                        tiles = scene.groundTiles,
                        cellsPerTileSide = frameGroundCells,
                        dem = dem,
                        tileDem = { tile -> tile.elevation?.let { groundTileDemOf(it, tile.instance.lod) } },
                    )?.let { draped[index] = it }
                }
            }
        } finally {
            binding.disable(GL_RASTERIZER_DISCARD)
            // Feedback must be unbound before its output becomes a vertex source. All texture binds
            // went through the same capturing binding as the ground's, so consumer-unit replay sees
            // the DEM on unit 1 too. Restore the ground phase's active-unit handoff.
            binding.bindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER, 0, 0)
            binding.bindBuffer(GL_TRANSFORM_FEEDBACK_BUFFER, 0)
            binding.bindVertexArray(0)
            binding.bindBuffer(GL_ARRAY_BUFFER, 0)
            binding.useProgram(0)
            binding.activeTexture(GL_TEXTURE0)
        }
        // ADR 0117: the drape is optional and never fails the terrain frame. A flag from the feedback
        // pass (GL_OUT_OF_MEMORY growing an output buffer, say) drops this frame's captures, and every
        // geometry draws on its CPU drape instead.
        if (GlErrorQueue.firstOwnError(binding) != GL_NO_ERROR) {
            cache.abandonFrame(binding)
            return emptyMap()
        }
        return draped
    }

    private fun groundDrapeFor(geometry: Geometry): GroundDrape? {
        if (geometry.altitudeMode != AltitudeMode.GROUND_RELATIVE) return null
        val surface = groundSurface ?: return null
        return object : GroundDrape {
            override fun altitudeMetresAt(mercatorX: Double, mercatorY: Double): Double =
                surface.elevationMetresAt(mercatorX, mercatorY, frameGroundCells)
                    ?.plus(GROUND_DRAPE_LIFT_METRES)
                    ?: 0.0

            override val ceilingMetres: Double = surface.ceilingMetres + GROUND_DRAPE_LIFT_METRES
        }
    }

    /**
     * How many cells a [Geometry] is subdivided into: the camera's own answer, raised to the ground's
     * node spacing when the geometry is draped.
     *
     * An undraped geometry gets exactly what it got in `0.3.0` -- one cell under Mercator, the
     * curvature count on a globe -- because [drapeCellsPerSide] is consulted only through a non-null
     * drape.
     */
    private fun geometryCellsPerSideFor(geometry: Geometry, drape: GroundDrape?): Int {
        val fromCamera = when (camera) {
            is ResolvedMercatorCamera -> geometryCellsPerSide(geometry, camera)
            is ResolvedGlobeCamera -> geometryCellsPerSide(geometry, camera)
        }
        if (drape == null) return fromCamera
        val lod = scene.groundTiles.firstOrNull()?.instance?.lod ?: return fromCamera
        val worldSize = when (camera) {
            is ResolvedMercatorCamera -> camera.worldSizeLogicalPixels
            is ResolvedGlobeCamera -> camera.worldSizeLogicalPixels
        }
        return maxOf(
            fromCamera,
            drapeCellsPerSide(
                geometry = geometry,
                worldSizeLogicalPixels = worldSize,
                groundCellsPerTileSide = frameGroundCells,
                selectedLod = lod,
            ),
        )
    }

    /**
     * One map-anchored sticker's draw instance. [composeMapCameraSpaceModel]'s own `require` is what
     * catches a planner regime that contradicts the placement's resolution, which is the only way
     * these two can now disagree.
     */
    private fun mapAnchoredSticker(sticker: SceneSticker, anchorDepthTest: Boolean = false): ResolvedSticker? {
        val resolved = drawTimePlacement(sticker.placement) ?: return null
        return ResolvedSticker(
            modelViewProjection = composeMapModelViewProjection(camera, resolved, sticker.localDimensions()),
            texture = sticker.texture,
            opacity = sticker.opacity,
            blend = sticker.blend,
            shader = sticker.shader?.let(::resolvedStickerShader),
            external = sticker.external,
            anchorDepthTest = anchorDepthTest,
        )
    }

    /**
     * [shader] as its draw takes it. The same for both regimes, because the ground mapping maps a
     * window pixel and knows nothing of the sticker drawn there.
     */
    private fun resolvedStickerShader(shader: SceneStickerShader): ResolvedStickerShader =
        ResolvedStickerShader(
            pipeline = shader.pipeline,
            uniforms = shader.uniforms,
            textures = shader.textures,
            ground = shader.ground,
        )

    /** One screen-composited sticker's draw instance; see [mapAnchoredSticker] for the regime cross-check. */
    private fun screenCompositedSticker(sticker: SceneSticker): ResolvedSticker {
        val resolved = requireNotNull(drawTimePlacement(sticker.placement)) {
            "a screen-composited placement is never behind the globe's limb"
        }
        return ResolvedSticker(
            modelViewProjection = composeScreenModelViewProjection(
                scene.outputPixelSize,
                resolved,
                sticker.localDimensions(),
            ),
            texture = sticker.texture,
            opacity = sticker.opacity,
            blend = sticker.blend,
            shader = sticker.shader?.let(::resolvedStickerShader),
            external = sticker.external,
        )
    }
}

/**
 * A billboard in ADR 0102's sense: a map-anchored sticker whose rotation is screen-anchored, so its quad
 * faces the camera instead of lying in the world. A map-rotated sticker is a surface in the world, and
 * its fragments' own depths are a true statement about where it is.
 */
private fun SceneSticker.isBillboard(): Boolean = placement.rotationMode == AnchoringMode.SCREEN

/**
 * `CONTEXT.md`: a Sticker draws "as a centred local XY quad whose width and height are the image's
 * pixel dimensions" — so the image's own dimensions scale the unit quad BEFORE the placement's own
 * (map-metres-per-unit or screen-pixels-per-unit) scale is applied, exactly the way
 * `affineModelMatrix`'s per-axis scale composes.
 */
private fun SceneSticker.localDimensions(): DoubleVector3 =
    DoubleVector3(imageWidthPixels.toDouble(), imageHeightPixels.toDouble(), 1.0)

/**
 * Every [ModelShaderVariant] [drawModels] can select for [models], in [allModelShaderVariants]' order,
 * so the renderer compiles exactly those before the draw rather than all eight.
 *
 * Asked before a camera exists, so it walks the same draw items [resolveModel] does and skips the two it
 * skips without one -- a node the default scene never reaches, a primitive with no uploaded geometry --
 * and feeds the same facts to [modelShaderVariantFor]'s own rule, through the same
 * [baseColourTextureFor] and [jointPaletteFor] and [packJointMatrices]' own [jointPaletteFits]. The one
 * skip it cannot make is [resolveModel]'s singular normal matrix, which depends on the camera, so the
 * answer can name a variant this frame then draws nothing with: a superset, never a subset, of what
 * [ModelDrawState] will look up.
 */
internal fun requiredModelShaderVariants(models: List<SceneModel>): List<ModelShaderVariant> {
    if (models.isEmpty()) return emptyList()
    val required = HashSet<ModelShaderVariant>()
    for (sceneModel in models) {
        val model = sceneModel.model
        for (item in model.drawItems) {
            if (sceneModel.nodeTransforms.getOrNull(item.nodeIndex) == null) continue
            val uploaded = sceneModel.uploaded[item.meshIndex to item.primitiveIndex] ?: continue
            val material = model.primitiveFor(item).material
            required += modelShaderVariantFor(
                attributes = uploaded.attributes,
                hasJointPalette = sceneModel.jointPaletteFor(item)?.let(::jointPaletteFits) == true,
                hasBaseColourTexture = sceneModel.baseColourTextureFor(material) != null,
                alphaMode = material.alphaMode,
            )
        }
    }
    return MODEL_SHADER_VARIANT_ORDER.filter { it in required }
}

/** [allModelShaderVariants] built once, since [requiredModelShaderVariants] runs on every model frame. */
private val MODEL_SHADER_VARIANT_ORDER: List<ModelShaderVariant> = allModelShaderVariants()

/** The texture a primitive of [material] samples: the override when there is one, else its authored image. */
private fun SceneModel.baseColourTextureFor(material: ResolvedMaterial): Int? =
    overrideTexture ?: material.baseColourImageIndex?.let { imageTextures.getOrNull(it) }

/** The joint matrices of the skin [item] names, before packing; `null` when it names none. */
private fun SceneModel.jointPaletteFor(item: ModelDrawItem): List<DoubleMatrix4>? =
    item.skinIndex?.let { jointMatricesBySkin[it] }

/**
 * Turns one [SceneModel] into the flat list of primitive instances [drawModels] draws, resolving
 * [SceneModel.placement] against [camera] exactly as the sticker path does.
 *
 * **The node transform goes between the placement and the vertex.** A model's placement produces a
 * single camera-space model matrix for the whole asset ([composeMapCameraSpaceModel], with the
 * `(1, 1, 1)` local dimensions `CONTEXT.md` prescribes — "Model local dimensions are GLB
 * coordinates", so there is no per-asset pixel size to pre-scale by the way a sticker's image has).
 * Each draw item's own node then contributes its already-composed global transform on the right, so
 * a vertex travels `projection * placement * node`. That product stays `Double` end to end and
 * narrows once, in [toColumnMajorFloatArray] — composing the node transform onto an already-narrowed
 * placement matrix would throw away the precision the rest of this file exists to preserve.
 *
 * **Three draw items are dropped rather than drawn wrong**, each for a reason the types already
 * state. A node the default scene never reaches has no global transform, and inventing one would put
 * the mesh at the origin. A `(mesh, primitive)` pair with no uploaded geometry has nothing to draw.
 * And a singular camera-space model matrix has no normal matrix ([modelNormalMatrix] returns `null`
 * rather than substituting the identity), which is exactly the case a zero [Placement.scale]
 * produces — `CONTEXT.md` calls zero scale valid, and a zero-volume model correctly paints nothing.
 *
 * [ResolvedModelPrimitive.reverseWinding] is taken from the *node's* global transform rather than
 * from the full camera-space product, which is glTF's own rule and is equivalent here: a placement
 * contributes a proper rotation and a non-negative scalar scale, so it can never flip handedness.
 */
private fun resolveModel(
    sceneModel: SceneModel,
    camera: ResolvedFrameCamera,
    resolved: ResolvedPlacement,
): ResolvedModel {
    // ADR 0029 refuses a SCREEN-positioned Model at frame planning -- both spatial planners return
    // `screenPositionedModelFailure()` before acquisition -- so one cannot legitimately reach a draw.
    require(resolved.drawRegime == DrawRegime.MAP_OCCLUDED) {
        "ADR 0029 refuses a SCREEN-positioned Model before drawing; one reached SceneContent"
    }
    val placementModel = composeMapCameraSpaceModel(camera, resolved)
    val model = sceneModel.model

    val primitives = ArrayList<ResolvedModelPrimitive>(model.drawItems.size)
    for (item in model.drawItems) {
        val nodeTransform = sceneModel.nodeTransforms.getOrNull(item.nodeIndex) ?: continue
        val uploaded = sceneModel.uploaded[item.meshIndex to item.primitiveIndex] ?: continue
        val cameraSpaceModel = placementModel * nodeTransform
        val normalMatrix = modelNormalMatrix(cameraSpaceModel) ?: continue
        val material = model.primitiveFor(item).material
        primitives += ResolvedModelPrimitive(
            uploaded = uploaded,
            modelViewProjection = (camera.projectionMatrix * cameraSpaceModel).toColumnMajorFloatArray(),
            normalMatrix = normalMatrix,
            material = material,
            baseColourTexture = sceneModel.baseColourTextureFor(material),
            jointMatrices = sceneModel.jointPaletteFor(item)?.let { packJointMatrices(it) },
            reverseWinding = nodeTransform.linearDeterminant() < 0.0,
            opacity = sceneModel.opacity,
        )
    }
    return ResolvedModel(primitives)
}

/**
 * The determinant of this affine matrix's upper-left 3x3 linear block, which is the only part of it
 * that can reverse a triangle's winding. Its *sign* is all any caller reads; the magnitude is never
 * compared against a tolerance, because a near-zero determinant is a degeneracy
 * [modelNormalMatrix] already refuses on its own terms.
 */
private fun DoubleMatrix4.linearDeterminant(): Double =
    this[0, 0] * (this[1, 1] * this[2, 2] - this[1, 2] * this[2, 1]) -
        this[0, 1] * (this[1, 0] * this[2, 2] - this[1, 2] * this[2, 0]) +
        this[0, 2] * (this[1, 0] * this[2, 1] - this[1, 1] * this[2, 0])

/**
 * Unwraps a draw-time re-resolution (of a [Placement], [Geometry], or [com.rohittp.reng.Camera])
 * that a reviewer established CANNOT legitimately fail: only per-object resolution is re-derived at
 * draw time (the camera itself arrives already resolved), and every resolver this calls
 * ([resolvePlacement], [geometryGrid], [com.rohittp.reng.internal.projection.resolveMercatorCamera])
 * is pure and deterministic in its inputs, which are themselves immutable
 * (`com.rohittp.reng.RenGPreparedFrame` snapshots every mutable input before this ever runs — see
 * `Geometry.uniforms`/`.textures`'s KDoc). A [SpatialOutcome.Failure] reaching here is therefore a
 * caller contract violation, not a legitimate runtime outcome.
 *
 * **Typed, not [error].** This used to throw a bare, untyped `IllegalStateException` via [error] —
 * which contradicted RenG's typed-failure contract at exactly the boundary `drawFrame`'s
 * `try`/`finally` cannot shield a consumer from (state restoration still runs, but the exception
 * still escapes to the caller of `Renderer.draw`).
 *
 * **`RenGErrorCode.INVALID_VALUE` at [PipelineStage.DRAW], not `GPU_OPERATION_FAILED`.** A
 * resolution failure is semantically an invalid-value fault: [resolvePlacement], [geometryGrid],
 * and [com.rohittp.reng.internal.projection.resolveMercatorCamera] all report their OWN internal
 * failures as `INVALID_VALUE` at `FRAME_PLANNING`, so this reuses the SAME code, only relocated to
 * the stage it fires from here. `GPU_OPERATION_FAILED` ([glOperationFailure]) is
 * [GlErrorQueue]'s own wrapper for a genuine `glGetError()` result; reporting it here would send a
 * consumer to inspect their GL state when the actual fault is in their `FramePlan`. Extending
 * `internal.requireAllowedFailureContext`/`failureRule`'s allowlist to permit `INVALID_VALUE` at
 * `DRAW` is a private-file change invisible to `checkKotlinAbi` and costs no more than the reused
 * code it replaces — the no-new-public-ABI constraint never required picking the wrong code, it
 * only made the reused one the path of least resistance.
 *
 * `internal`, not `private`, specifically so a test can drive a synthetic
 * [SpatialOutcome.Failure] directly and assert the resulting shape without needing to construct an
 * actually-unreachable end-to-end scenario. Shared by [com.rohittp.reng.RenGRenderer]'s own
 * draw-time camera re-resolution, which used to duplicate this exact `error(...)` pattern.
 */
internal fun <T> SpatialOutcome<T>.requireResolvedAtDrawTime(): T = when (this) {
    is SpatialOutcome.Success -> value
    is SpatialOutcome.Failure -> throw renGFailure(
        code = RenGErrorCode.INVALID_VALUE,
        stage = PipelineStage.DRAW,
        failureContext = failureContextDiagnostic(stage = PipelineStage.DRAW),
    )
}

/**
 * The informational `uGeometryBounds` payload: west, south, east, north in degrees, straight from
 * [Geometry]'s own construction-time-validated corners (`topLeft.x > bottomRight.x` and
 * `topLeft.y < bottomRight.y`). Never fed into a vertex position — see [UNIFORM_GEOMETRY_BOUNDS].
 */
private fun Geometry.boundsWestSouthEastNorth(): FloatArray = floatArrayOf(
    topLeft.y.toFloat(),
    bottomRight.x.toFloat(),
    bottomRight.y.toFloat(),
    topLeft.x.toFloat(),
)

/**
 * A geometry carries no [Placement] (`CONTEXT.md`), so its vertices need no per-object model
 * matrix — [geometryGrid] already resolved and projected every grid vertex directly into
 * camera-relative logical pixels. The uniform documented as `uModelViewProjection` is therefore
 * exactly the camera's own view-projection for a geometry, and it stays a plain linear matrix on a
 * globe too, because the nonlinearity was spent on the CPU before any vertex was handed over.
 */
internal fun composeGeometryViewProjection(camera: ResolvedMercatorCamera): FloatArray =
    camera.viewProjection.toColumnMajorFloatArray()

/**
 * The inverse of that same product, column-major, or `null` when the camera does not invert
 * (ADR 0072) -- what `rengBackdropInverseViewProjection` carries to a backdrop shader.
 *
 * Its own named function rather than three lines at the call site, for the reason
 * `resolvedBackdropFor` is one: the factor order is the whole content, `view * projection` is a
 * perfectly valid matrix that draws a perfectly plausible wrong grid, and no GL call log can tell
 * the two apart. Naming it puts the order somewhere a test can reach.
 *
 * Takes [ResolvedFrameCamera] rather than either concrete camera because both modes build these
 * two matrices from the same two functions. What differs is the ground, not the matrix: under
 * Mercator it is the plane `z = 0`, under a globe that plane is only the sphere's tangent at the
 * anchor -- see ADR 0072.
 */
internal fun composeBackdropInverseViewProjection(camera: ResolvedFrameCamera): FloatArray? =
    camera.viewProjection.inverse()?.toColumnMajorFloatArray()

/**
 * The same matrix for a globe camera, and it is the same two factors in the same order.
 *
 * It is **not** [com.rohittp.reng.internal.projection.globeFixedViewProjection], which the globe
 * ground uploads: that one carries the globe-fixed-to-camera-relative transform as a third factor
 * because the ground's vertex shader emits a unit sphere direction. A `Geometry`'s vertices are
 * projected on the CPU and arrive already camera-relative — [geometryGrid] applies exactly that
 * third factor itself, in `Double`, before narrowing — so folding it in here would apply it twice.
 *
 * That is the whole of ADR 0008 surviving the globe: what a consumer's shader receives is still a
 * position and still a linear view-projection, because the nonlinearity was spent before the vertex
 * was handed over. Nothing in production reaches this yet — a `PreparedFrame` carries no projection
 * mode and `FramePlanningCore` still refuses `GLOBE` — and closing that seam is task 10's.
 */
internal fun composeGeometryViewProjection(camera: ResolvedGlobeCamera): FloatArray =
    camera.viewProjection.toColumnMajorFloatArray()

/**
 * Composes one ground tile's model-view-projection matrix.
 *
 * The model matrix is expressed in **map** space — `Translate(centre) * Scale(side, side, 1)` on the
 * `z = 0` plane — and [ResolvedMercatorCamera.viewMatrix] is applied after it, deliberately unlike
 * [composeMapModelViewProjection], which applies its rotation and scale in *camera* space. A sticker
 * quad is oriented by its own resolved [ResolvedPlacement.directionTransform] and faces the camera
 * when that transform is the identity; a ground tile lies flat on the map whatever the camera's
 * pitch, so its local axes are map axes and it must be transformed before the view, not after.
 *
 * Every term stays `Double` until the single narrowing in [toColumnMajorFloatArray], and the quad
 * arrives already camera-relative from
 * [com.rohittp.reng.internal.planning.resolveBasemapTileQuad], so no absolute Mercator coordinate is
 * ever narrowed to `Float`.
 */
internal fun composeGroundModelViewProjection(
    camera: ResolvedMercatorCamera,
    quad: BasemapTileQuad,
): FloatArray {
    val mapSpaceModel = DoubleMatrix4.rowMajor(
        quad.sideLogicalPixels, 0.0, 0.0, quad.centreXLogicalPixels,
        0.0, quad.heightLogicalPixels, 0.0, quad.centreYLogicalPixels,
        0.0, 0.0, 1.0, 0.0,
        0.0, 0.0, 0.0, 1.0,
    )
    return (camera.viewProjection * mapSpaceModel).toColumnMajorFloatArray()
}

/**
 * Composes a map-anchored sticker or model's model-view-projection matrix from
 * [PlacementResolver][com.rohittp.reng.internal.planning.resolvePlacement]'s output and
 * [CameraMatrices][com.rohittp.reng.internal.projection.resolveMercatorCamera]'s output.
 *
 * [ResolvedPlacement.directionTransform] is already expressed as the rotation to apply directly in
 * *camera space* (`PlacementResolver` pre-multiplies out the view matrix's own rotation via the
 * anchor's and the camera's local ENU bases), so the anchor's position is first carried into view
 * space through [camera]'s view matrix, and [ResolvedPlacement.directionTransform] /
 * [ResolvedPlacement.logicalScale] are applied there — never re-multiplied against the view matrix's
 * rotation a second time, which would double-apply it.
 *
 * [localDimensions] scales the local unit quad's x/y/z axes independently BEFORE
 * [ResolvedPlacement.logicalScale] and [ResolvedPlacement.directionTransform] apply — see
 * [affineModelMatrix]'s per-axis (per-column) scale. It defaults to `(1, 1, 1)`, i.e. no local
 * pre-scale at all, which reproduces this function's pre-Task-9b behaviour bit-for-bit. A sticker's
 * caller passes its decoded image's own pixel dimensions here (`CONTEXT.md`: "a centred local XY
 * quad whose width and height are the image's pixel dimensions"); nothing else in this cycle has a
 * local size of its own to report.
 */
internal fun composeMapModelViewProjection(
    camera: ResolvedFrameCamera,
    placement: ResolvedPlacement,
    localDimensions: DoubleVector3 = DoubleVector3(1.0, 1.0, 1.0),
): FloatArray = (camera.projectionMatrix * composeMapCameraSpaceModel(camera, placement, localDimensions))
    .toColumnMajorFloatArray()

/**
 * The camera-space model matrix half of [composeMapModelViewProjection], kept `Double` and separate
 * because two callers need it at different points in the chain.
 *
 * A sticker wants the whole product straight away and [composeMapModelViewProjection] gives it that.
 * A model needs the matrix itself, twice over: each of its nodes composes its own global transform
 * onto the right of it before the projection applies ([resolveModel]), and [modelNormalMatrix]
 * documents its argument as the **camera-space** model matrix specifically, because
 * [sceneLightDirectionCameraSpace] delivers the light there and a diffuse term computed between two
 * different spaces is wrong in a way no assertion about either space alone would notice.
 *
 * See [composeMapModelViewProjection] for what each term means and why the rotation and scale are
 * applied in camera space rather than re-multiplied against the view matrix.
 *
 * **Both functions take a [ResolvedFrameCamera] rather than a Mercator one, and neither needed a
 * globe arm to do it.** They read only [ResolvedFrameCamera.viewMatrix] and
 * [ResolvedFrameCamera.projectionMatrix], which are the same two expressions in both projection
 * modes, and their other argument is a [ResolvedPlacement] whose `logicalPosition` is already
 * camera-relative east/north/up logical pixels — the frame
 * `internal.planning.resolveCameraRelativeMapPosition` produces under Mercator and
 * `internal.planning.resolveGlobePlacement` produces on a globe. Every mode-specific step was spent
 * before a placement got here, which is what lets one sticker and one model matrix path serve both.
 */
internal fun composeMapCameraSpaceModel(
    camera: ResolvedFrameCamera,
    placement: ResolvedPlacement,
    localDimensions: DoubleVector3 = DoubleVector3(1.0, 1.0, 1.0),
): DoubleMatrix4 {
    require(placement.drawRegime == DrawRegime.MAP_OCCLUDED) {
        "composeMapCameraSpaceModel requires a map-occluded placement"
    }
    val viewSpaceAnchor = camera.viewMatrix.transformAffinePoint(placement.logicalPosition)
    return affineModelMatrix(
        rotation = placement.directionTransform,
        scale = localDimensions * placement.logicalScale,
        translation = viewSpaceAnchor,
    )
}

/**
 * Composes a screen-anchored sticker or model's model-view-projection matrix directly in output
 * pixel space — `CONTEXT.md`'s Screen Anchoring never involves [camera]'s view or projection
 * matrix, since it is "resolution against continuous output-pixel screen space," not map space.
 *
 * [ResolvedPlacement.logicalPosition] is already `(position.x, position.y, 0)` in that pixel space
 * (positive x rightward, positive y downward, per `CONTEXT.md`). [ResolvedPlacement.directionTransform]
 * and every drawn thing's local axes (`CONTEXT.md`: "+x right, +y up, +z normal" for a Sticker) use
 * screen-right/screen-up/toward-viewer axes instead, so [SCREEN_ROTATION_ROW_SIGN] flips the y and z
 * rows of the rotation-and-scale block — never the translation — to reconcile the two conventions
 * before the result is combined with [screenOrthographicProjection].
 *
 * [localDimensions] is the same per-axis local pre-scale [composeMapModelViewProjection] documents;
 * it defaults to `(1, 1, 1)`, reproducing this function's pre-Task-9b behaviour bit-for-bit.
 */
internal fun composeScreenModelViewProjection(
    outputPixelSize: OutputPixelSize,
    placement: ResolvedPlacement,
    localDimensions: DoubleVector3 = DoubleVector3(1.0, 1.0, 1.0),
): FloatArray {
    require(placement.drawRegime == DrawRegime.SCREEN_COMPOSITED) {
        "composeScreenModelViewProjection requires a screen-composited placement"
    }
    val pixelSpaceModel = affineModelMatrix(
        rotation = placement.directionTransform,
        scale = localDimensions * placement.logicalScale,
        translation = placement.logicalPosition,
        rotationScaleRowSign = SCREEN_ROTATION_ROW_SIGN,
    )
    val modelViewProjection = screenOrthographicProjection(outputPixelSize) * pixelSpaceModel
    return modelViewProjection.toColumnMajorFloatArray()
}

/** Flips the y and z rows of a rotation-and-scale block; see [composeScreenModelViewProjection]. */
private val SCREEN_ROTATION_ROW_SIGN: DoubleVector3 = DoubleVector3(1.0, -1.0, -1.0)

/**
 * Builds `Translate(translation) * Rotate(rotation) * Scale(scale)` as a single row-major 4x4
 * matrix, applying [rotationScaleRowSign] to each row of the rotation-and-scale block and [scale]'s
 * three components to each COLUMN of it — never [translation], which is always carried through
 * unchanged. Per-column scaling is what makes [scale] anisotropic: `R * diag(scale.x, scale.y,
 * scale.z)` scales local axis `j` by `scale`'s `j`th component before rotation, exactly the local
 * pre-scale [composeMapModelViewProjection] and [composeScreenModelViewProjection] document. When
 * `scale.x == scale.y == scale.z` (every caller before Task 9b's sticker-sizing fix), this reduces
 * to the previous scalar behaviour bit-for-bit, since scaling every column by the same factor is
 * exactly what multiplying the whole row by that scalar already did.
 */
private fun affineModelMatrix(
    rotation: DoubleMatrix3,
    scale: DoubleVector3,
    translation: DoubleVector3,
    rotationScaleRowSign: DoubleVector3 = DoubleVector3(1.0, 1.0, 1.0),
): DoubleMatrix4 = DoubleMatrix4.rowMajor(
    rotationScaleRowSign.x * rotation[0, 0] * scale.x,
    rotationScaleRowSign.x * rotation[0, 1] * scale.y,
    rotationScaleRowSign.x * rotation[0, 2] * scale.z,
    translation.x,
    rotationScaleRowSign.y * rotation[1, 0] * scale.x,
    rotationScaleRowSign.y * rotation[1, 1] * scale.y,
    rotationScaleRowSign.y * rotation[1, 2] * scale.z,
    translation.y,
    rotationScaleRowSign.z * rotation[2, 0] * scale.x,
    rotationScaleRowSign.z * rotation[2, 1] * scale.y,
    rotationScaleRowSign.z * rotation[2, 2] * scale.z,
    translation.z,
    0.0, 0.0, 0.0, 1.0,
)

/**
 * Maps continuous output-pixel screen space — `[0, width]` by `[0, height]`, positive x rightward,
 * positive y downward (`CONTEXT.md`'s Screen Anchoring) — to clip space. `z` is fixed at `0`, safely
 * inside `[-1, 1]`, because the screen regime always draws with depth testing disabled
 * ([drawStickers]) and never needs a meaningful depth value.
 */
private fun screenOrthographicProjection(outputPixelSize: OutputPixelSize): DoubleMatrix4 {
    val width = outputPixelSize.width.toDouble()
    val height = outputPixelSize.height.toDouble()
    return DoubleMatrix4.rowMajor(
        2.0 / width, 0.0, 0.0, -1.0,
        0.0, -2.0 / height, 0.0, 1.0,
        0.0, 0.0, 0.0, 0.0,
        0.0, 0.0, 0.0, 1.0,
    )
}

/**
 * Transforms [point] as a homogeneous `(x, y, z, 1)` column vector through this matrix, assuming
 * (as every affine matrix in this file is) that the bottom row is `(0, 0, 0, 1)` so `w` is always
 * exactly `1` and never needs a perspective divide.
 */
private fun DoubleMatrix4.transformAffinePoint(point: DoubleVector3): DoubleVector3 = DoubleVector3(
    x = homogeneousRow(0, point),
    y = homogeneousRow(1, point),
    z = homogeneousRow(2, point),
)

/** This matrix's elements in the column-major order [GlBinding.uniformMatrix4fv] expects. */
internal fun DoubleMatrix4.toColumnMajorFloatArray(): FloatArray = FloatArray(16) { index ->
    columnMajorElement(index).toFloat()
}

/**
 * One emitter -- a Geometry, or a `Line3D` (ADR 0099) -- as its normal draw drew it, which is how the
 * bloom phase redraws it: [redraw] draws exactly what the normal draw did, with its emission flag at one
 * and the consumer values it is handed replayed.
 */
internal class BloomEmitter(
    val program: ShadowedConsumerProgram,
    val bloomReach: Float,
    /** Whether the normal draw drew anything; one that did not binds nothing and redraws nothing. */
    val drawsSomething: Boolean,
    val values: EmitterConsumerValues,
    val redraw: (GlBinding, EmitterConsumerValues) -> Unit,
)

/**
 * The texture each consumer unit holds as this frame's normal geometry draws left it, and each
 * emitter's consumer state at its normal draw (ADR 0080's 2026-10-22 note), kept only on a frame with
 * a bloom phase.
 *
 * Consumer values are sparse: an omitted uniform keeps its program's previous value, and an omitted
 * texture leaves its sampler pointing at a unit that holds whatever was last bound there. What each
 * program holds is its pipeline's [ConsumerValueShadow], which outlives the frame. What each unit holds
 * is read from [capturing], the capture region's binding, which sees every bind -- a consumer's,
 * another RenG pass's, and the host's original -- so a unit is put back exactly whoever bound it.
 * Outside a capture region [record], [recordStickerRun] and [recordTextureBinding] keep the units
 * touched by Geometry, Sticker and Model runs exact.
 */
internal class ConsumerValueHistory(private val capturing: TextureUnitCapturingBinding?) {
    /** Outside a capture region: the consumer texture on each unit, [UNTOUCHED_UNIT] where none. */
    private val textureByUnit = IntArray(MAXIMUM_CONSUMER_TEXTURES) { UNTOUCHED_UNIT }

    /** Each emitter as its normal draw drew it, in draw order. */
    val emitters: MutableList<BloomEmitter> = ArrayList()

    /** Records a normal draw that bound its values (a draw with an empty grid binds none). */
    fun record(program: ConsumerValueProgram, textures: Map<String, Int>) {
        if (capturing != null) return
        if (textures.isEmpty()) return
        val names = program.textureNameOrder.of(textures.keys)
        for (unit in names.indices) textureByUnit[unit] = textures.getValue(names[unit])
    }

    /** Records the exact units a completed Sticker run left bound. */
    fun recordStickerRun(stickers: List<ResolvedSticker>) {
        if (capturing != null) return
        for (sticker in stickers) {
            recordTextureBinding(0, sticker.texture)
            val shader = sticker.shader ?: continue
            val names = shader.pipeline.textureNameOrder.of(shader.textures.keys)
            for (index in names.indices) {
                recordTextureBinding(
                    STICKER_FIRST_CONSUMER_TEXTURE_UNIT + index,
                    shader.textures.getValue(names[index]),
                )
            }
        }
    }

    /** Records one bind performed by a non-Geometry run, in consumer-unit numbering. */
    fun recordTextureBinding(unit: Int, texture: Int) {
        if (capturing != null) return
        require(unit in textureByUnit.indices) { "a recorded texture unit must be a consumer unit" }
        textureByUnit[unit] = texture
    }

    /** Snapshots what an emitter drawn by [program] just drew with, and how to [redraw] it. */
    fun snapshotEmitter(
        program: ShadowedConsumerProgram,
        bloomReach: Float,
        drawsSomething: Boolean,
        redraw: (GlBinding, EmitterConsumerValues) -> Unit,
    ) {
        val values = EmitterConsumerValues(
            uniforms = program.consumerShadow.snapshot(),
            textureByUnit = currentBindings(),
        )
        emitters += BloomEmitter(program, bloomReach, drawsSomething, values, redraw)
    }

    /** Each consumer unit's texture now, in [rebindConsumerUnit]'s terms. */
    fun currentBindings(): IntArray = capturing?.consumerUnitBindings() ?: textureByUnit.copyOf()

    /** Puts every consumer unit back to [bindings], taken from [currentBindings] earlier. */
    fun restoreTextureUnits(binding: GlBinding, bindings: IntArray) {
        for (unit in bindings.indices) rebindConsumerUnit(binding, unit, bindings[unit])
    }
}

/** This value as the nearest finite `Float`: identity for every value inside `Float`'s range. */
private fun Double.toFiniteFloat(): Float =
    coerceIn(-Float.MAX_VALUE.toDouble(), Float.MAX_VALUE.toDouble()).toFloat()
