package com.rohittp.reng.internal.planning

import com.rohittp.reng.AnchoringMode
import com.rohittp.reng.Backdrop
import com.rohittp.reng.FramePlan
import com.rohittp.reng.OutputPixelSize
import com.rohittp.reng.PipelineStage
import com.rohittp.reng.Placement
import com.rohittp.reng.RenGErrorCode
import com.rohittp.reng.backdropForCore
import com.rohittp.reng.internal.DiagnosticField
import com.rohittp.reng.internal.failure.FailureDescriptor
import com.rohittp.reng.internal.failureContextDiagnostic
import com.rohittp.reng.internal.projection.ClosedMercatorFootprint
import com.rohittp.reng.internal.projection.GeographicPosition
import com.rohittp.reng.internal.projection.isBeyondMercatorLatitude
import com.rohittp.reng.internal.projection.validateGlobePolarLinePosition
import com.rohittp.reng.internal.projection.validateMercatorLinePosition
import com.rohittp.reng.internal.projection.ResolvedMercatorCamera
import com.rohittp.reng.internal.projection.clippedPhysicalPixelFootprint
import com.rohittp.reng.internal.projection.resolveMercatorCamera
import com.rohittp.reng.internal.shader.ShaderProfileMemo
import com.rohittp.reng.internal.shader.ShaderProfilePlan
import com.rohittp.reng.internal.shader.containsExtensionDirective

/**
 * [extendGroundPastPoles] is the renderer's configured default; the frame's own
 * [FramePlan.extendGroundPastPoles] wins over it when set. Resolving it here, the one place every
 * Mercator tile selection passes through, keeps prepare, read-ahead and the draw (which only ever
 * sees the cap instances selected here) in agreement.
 */
internal fun planMercatorSpatial(
    plan: FramePlan,
    outputPixelSize: OutputPixelSize,
    previousSelectedLod: Int?,
    maximumBasemapTileInstances: Int,
    basemapStyleConfigured: Boolean,
    extendGroundPastPoles: Boolean = false,
    shaderProfileMemo: ShaderProfileMemo = ShaderProfileMemo(),
): SpatialOutcome<FrameSpatialPlan> {
    val cameraOutcome = resolveMercatorCamera(plan.camera, outputPixelSize)
    if (cameraOutcome is SpatialOutcome.Failure) return cameraOutcome
    val camera = (cameraOutcome as SpatialOutcome.Success).value
    val lodObservation = observeMercatorLod(plan.camera.zoom, previousSelectedLod)

    var footprint: ClosedMercatorFootprint? = null
    var tileSelection: TileSelectionOutcome.Success? = null
    // E-labels task 8b: the footprint and the tile selection are the *frame's*, not the ground's.
    // `drawLabels` is fully orthogonal to `drawBasemap` (FramePlan.drawLabels), and the label handover
    // takes its own tile list -- `BasemapEngineHost.acquireLabelCandidates` is handed exactly these
    // canonical tiles -- so a `drawBasemap = false, drawLabels = true` frame needs this selection just
    // as much as a ground-drawing one does. Gating it on `drawBasemap` alone made that pairing, which
    // E7 declares legal, silently render nothing at all.
    //
    // Only the *ground draw itself* stays gated on `drawBasemap` alone; that gate lives at the single
    // point where RenGRenderer.prepare decides which canonical tiles the engine rasterizes. Nothing
    // here selects a tile the ground-drawing frame would not have selected: with `drawBasemap = true`
    // the condition is exactly what it was, so the three pairings that already worked are untouched.
    if ((plan.drawBasemap || plan.drawLabels) && basemapStyleConfigured) {
        footprint = clippedPhysicalPixelFootprint(camera)
        when (
            // ADR 0065: one LOD per band rather than one for the frame. `footprint` above stays
            // the whole frame's -- it is what `FrameSpatialPlan` carries and what the label handover
            // reasons about -- while the tiles come from the banded decomposition of the same rays.
            val selection = selectBandedBasemapTiles(
                camera = camera,
                selectedLod = lodObservation.selectedLod,
                maximumBasemapTileInstances = maximumBasemapTileInstances,
                extendGroundPastPoles = plan.extendGroundPastPoles ?: extendGroundPastPoles,
            )
        ) {
            is TileSelectionOutcome.OverBudget -> return basemapTileBudgetFailure(selection)
            is TileSelectionOutcome.Success -> tileSelection = selection
        }
    }

    val mapEntries = ArrayList<ResolvedDrawnThing>()
    val screenEntries = ArrayList<ResolvedDrawnThing>()
    for ((index, sticker) in plan.stickersForCore().withIndex()) {
        val outcome = resolveDrawnThing(DrawnThingReference.StickerAt(index), sticker.placement, camera)
        if (outcome is SpatialOutcome.Failure) return outcome
        appendByDrawRegime((outcome as SpatialOutcome.Success).value, mapEntries, screenEntries)
    }
    for ((index, model) in plan.modelsForCore().withIndex()) {
        // ADR 0029: a SCREEN-positioned Model is refused before acquisition or drawing, never
        // substituted. screenOrthographicProjection (internal/gl/SceneContent.kt) has no z row at
        // all, so a volumetric mesh drawn there would show its back faces through its front ones --
        // a silently wrong picture rather than a missing one. Only a Model's SCREEN *position* is
        // refused: a SCREEN-positioned Sticker is flat and has no interior to occlude, and a SCREEN
        // rotation or scale over a MAP position is the billboard ADR 0029 explicitly keeps working.
        if (model.placement.positionMode == AnchoringMode.SCREEN) {
            return screenPositionedModelFailure()
        }
        val outcome = resolveDrawnThing(DrawnThingReference.ModelAt(index), model.placement, camera)
        if (outcome is SpatialOutcome.Failure) return outcome
        appendByDrawRegime((outcome as SpatialOutcome.Success).value, mapEntries, screenEntries)
    }
    screenEntries.sortWith(screenCompositingOrder)

    val geometries = ArrayList<ResolvedGeometry>()
    val shaderProfiles = ArrayList<Pair<ShaderProfilePlan, ShaderProfilePlan>>()
    for (geometry in plan.geometriesForCore()) {
        val geometryOutcome = resolveGeometry(geometry, camera)
        if (geometryOutcome is SpatialOutcome.Failure) return geometryOutcome
        val vertexProfile =
            shaderProfileMemo.profileOf(geometry.shaderPair.vertexSource) ?: return shaderProfileFailure()
        val fragmentProfile =
            shaderProfileMemo.profileOf(geometry.shaderPair.fragmentSource) ?: return shaderProfileFailure()
        geometries += (geometryOutcome as SpatialOutcome.Success).value
        shaderProfiles += vertexProfile to fragmentProfile
    }

    // ADR 0071. Scanned here but not carried: `shaderProfiles` is paired with `geometries` by size
    // and the backdrop has no geometry. What the scan buys is the failure arriving as the
    // consumer's INVALID_VALUE at FRAME_PLANNING rather than as a GL fault at draw;
    // `createConsumerBackdropPipeline` re-scans for itself, as `createGeometryPipeline` does.
    (plan.backdropForCore() as? Backdrop.Shader)?.let { backdrop ->
        shaderProfileMemo.profileOf(backdrop.shaderPair.vertexSource) ?: return shaderProfileFailure()
        shaderProfileMemo.profileOf(backdrop.shaderPair.fragmentSource) ?: return shaderProfileFailure()
    }

    // ADR 0087. A sticker program's source is scanned here for the backdrop's reason. Its ground
    // rectangle is deliberately not resolved: one the camera cannot carry degrades that sticker to
    // no ground at draw rather than failing the frame.
    checkStickerShaderSources(plan, shaderProfileMemo)?.let { return it }
    checkLines(plan, shaderProfileMemo)?.let { return it }

    return SpatialOutcome.Success(
        FrameSpatialPlan(
            camera = camera,
            lodObservation = lodObservation,
            footprint = footprint,
            tileSelection = tileSelection,
            mapEntries = mapEntries,
            screenEntries = screenEntries,
            geometries = geometries,
            shaderProfiles = shaderProfiles,
        ),
    )
}

private fun resolveDrawnThing(
    reference: DrawnThingReference,
    placement: Placement,
    camera: ResolvedMercatorCamera,
): SpatialOutcome<ResolvedDrawnThing> = when (val outcome = resolvePlacement(placement, camera)) {
    is SpatialOutcome.Failure -> outcome
    is SpatialOutcome.Success -> SpatialOutcome.Success(ResolvedDrawnThing(reference, outcome.value))
}

internal fun basemapTileBudgetFailure(
    overBudget: TileSelectionOutcome.OverBudget,
): SpatialOutcome.Failure = SpatialOutcome.Failure(
    FailureDescriptor(
        code = RenGErrorCode.RESOURCE_LIMIT_EXCEEDED,
        stage = PipelineStage.FRAME_PLANNING,
        diagnostic = failureContextDiagnostic(
            stage = PipelineStage.FRAME_PLANNING,
            fieldName = DiagnosticField.BASEMAP_TILE_INSTANCES,
            limit = overBudget.limit.toLong(),
            actual = overBudget.actual,
        ),
    ),
)

internal fun screenPositionedModelFailure(): SpatialOutcome.Failure = SpatialOutcome.Failure(
    FailureDescriptor(
        code = RenGErrorCode.UNSUPPORTED_ANCHORING_MODE,
        stage = PipelineStage.FRAME_PLANNING,
        diagnostic = failureContextDiagnostic(
            stage = PipelineStage.FRAME_PLANNING,
            fieldName = DiagnosticField.PLACEMENT_POSITION_MODE,
        ),
    ),
)

/**
 * ADR 0087: every sticker program's source must be a Shader Profile and carry no `#extension`, or the
 * frame fails as the consumer's INVALID_VALUE at FRAME_PLANNING naming `sticker.shader.fragmentSource`.
 * Shared by both planners, so a frame refused under one projection is refused under the other.
 */
internal fun checkStickerShaderSources(plan: FramePlan, shaderProfileMemo: ShaderProfileMemo): SpatialOutcome.Failure? {
    for (sticker in plan.stickersForCore()) {
        val source = sticker.shader?.fragmentSource ?: continue
        if (shaderProfileMemo.profileOf(source) == null || containsExtensionDirective(source)) {
            return SpatialOutcome.Failure(
                FailureDescriptor(
                    code = RenGErrorCode.INVALID_VALUE,
                    stage = PipelineStage.FRAME_PLANNING,
                    diagnostic = failureContextDiagnostic(
                        stage = PipelineStage.FRAME_PLANNING,
                        fieldName = DiagnosticField.STICKER_SHADER_FRAGMENT_SOURCE,
                    ),
                ),
            )
        }
    }
    return null
}

/**
 * ADR 0099: every `Line3D` point is a position the frame's projection can carry -- under Mercator, the
 * latitude limit and world-copy bounds a Geometry corner meets, under the line's own diagnostic fields;
 * on a [globe], the same except that a latitude past Mercator's limit is carried up to the poles (ADR
 * 0099's 2026-12-11 amendment), because a sphere has none and a great circle over a pole is an ordinary
 * route -- and every line program is a Shader Profile without `#extension`, for a sticker program's
 * reason. A line fails here rather than at draw.
 */
internal fun checkLines(
    plan: FramePlan,
    shaderProfileMemo: ShaderProfileMemo,
    globe: Boolean = false,
): SpatialOutcome.Failure? {
    for (line in plan.linesForCore()) {
        for (point in line.pointsForCore()) {
            val position = GeographicPosition(point.x, point.y, point.z)
            if (globe && isBeyondMercatorLatitude(point.x)) {
                validateGlobePolarLinePosition(position)?.let { return it }
                continue
            }
            val outcome = validateMercatorLinePosition(position)
            if (outcome is SpatialOutcome.Failure) return outcome
        }
        val source = line.fragmentSource
        if (shaderProfileMemo.profileOf(source) == null || containsExtensionDirective(source)) {
            return SpatialOutcome.Failure(
                FailureDescriptor(
                    code = RenGErrorCode.INVALID_VALUE,
                    stage = PipelineStage.FRAME_PLANNING,
                    diagnostic = failureContextDiagnostic(
                        stage = PipelineStage.FRAME_PLANNING,
                        fieldName = DiagnosticField.LINE_FRAGMENT_SOURCE,
                    ),
                ),
            )
        }
    }
    return null
}

internal fun shaderProfileFailure(): SpatialOutcome.Failure = SpatialOutcome.Failure(
    FailureDescriptor(
        code = RenGErrorCode.INVALID_VALUE,
        stage = PipelineStage.FRAME_PLANNING,
        diagnostic = failureContextDiagnostic(
            stage = PipelineStage.FRAME_PLANNING,
            fieldName = DiagnosticField.SHADER_PAIR,
        ),
    ),
)
