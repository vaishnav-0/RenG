package com.rohittp.reng.internal.projection

import com.rohittp.reng.OutputPixelSize
import com.rohittp.reng.internal.DiagnosticField
import com.rohittp.reng.internal.math.DoubleMatrix4
import com.rohittp.reng.internal.math.DoubleVector3
import com.rohittp.reng.internal.planning.SpatialOutcome
import com.rohittp.reng.internal.planning.resolveCameraRelativeMapPosition

/**
 * The forward direction of [physicalPixelGroundRay]: where a point in the world lands on the
 * screen, rather than what a pixel is looking at.
 *
 * Nothing in `commonMain` computed this before Cycle E-labels. The perspective divide and the
 * viewport transform lived only inside the GPU, because every drawn thing until labels handed the
 * GPU a model-view-projection matrix and let the fixed-function pipeline finish the job. A label
 * cannot: collision resolves on the CPU during `prepare()`, so the pixel has to exist there.
 *
 * "Not visible" is deliberately not representable as a pixel. A point behind the camera divides by
 * a negative `w` and lands on a perfectly plausible-looking pixel on the *wrong side* of the
 * screen, where it would then collide with labels it should never have met.
 */
internal sealed interface ScreenProjection {
    /**
     * The point is in front of the near plane and therefore has a pixel.
     *
     * [pixelX] and [pixelY] are `CONTEXT.md`'s continuous output-pixel screen space: bounds
     * `[0, width]` by `[0, height]`, pixel centres at half-integer coordinates, origin top-left,
     * positive x rightward and positive y **downward**. World space is y-up and screen space is
     * y-down, so [pixelY] is not [pixelX]'s mirror image and the two are not interchangeable.
     *
     * Being projected does **not** mean being inside the viewport — [pixelX] and [pixelY] may lie
     * outside those bounds, and for a label that is a decision for the collision pass rather than
     * for this function, since a label box can straddle an edge.
     *
     * [w] is the clip-space `w` the GPU would divide by, which for RenG's projection matrix (bottom
     * row `(0, 0, -1, 0)`) is exactly `-z_view`: the distance in front of the camera plane, in
     * logical pixels. It is always at least [NEAR_DISTANCE_LOGICAL_PIXELS] here. It is the same
     * quantity [GroundRayResult.Hit.t] reports for the inverse direction.
     */
    data class Projected(
        val pixelX: Double,
        val pixelY: Double,
        val w: Double,
    ) : ScreenProjection

    /**
     * The point is at or behind the near plane, so no pixel exists for it.
     *
     * [w] is the measured value rather than a flag: below [NEAR_DISTANCE_LOGICAL_PIXELS], possibly
     * zero or negative (strictly behind the camera plane), and non-finite when the position was or
     * when the clip-space row overflowed. Callers that want to distinguish "just too close" from
     * "behind me" read [w]; callers that only want to drop the label ignore it.
     */
    data class BehindNearPlane(val w: Double) : ScreenProjection

    /**
     * The position has no pixel at all, for one of three reasons: it is outside RenG's Mercator
     * planning support, or its camera-relative logical position is not GPU-representable — the two
     * guards [com.rohittp.reng.internal.planning.resolvePlacement] already applies to a consumer's
     * map position — or it is in front of the near plane but so far off-axis that the pixel itself
     * overflows `Double`.
     *
     * That third reason is the reason this case carries no `w`: the depth divisor can be perfectly
     * finite while the pixel is not, so there is no single number that describes the rejection.
     */
    data object OutsideSupportedDomain : ScreenProjection
}

/**
 * Projects `(latitude, longitude, altitude)` to a screen pixel and a depth divisor, in `Double`, on
 * the CPU.
 *
 * Reuses the pieces that already exist rather than re-deriving the camera:
 * [validateMercatorMapPosition] applies the Mercator domain, [resolveCameraRelativeMapPosition]
 * turns the absolute Mercator position into camera-relative logical pixels, and
 * [projectCameraRelativeLogicalPosition] applies [ResolvedMercatorCamera]'s own view and projection
 * matrices — the same two matrices [com.rohittp.reng.internal.gl.composeGeometryViewProjection]
 * hands the GPU. Nothing about the camera is restated here, so the CPU and the GPU cannot disagree.
 *
 * Both guards collapse to [ScreenProjection.OutsideSupportedDomain] and the
 * [com.rohittp.reng.internal.failure.FailureDescriptor] they built is deliberately discarded: a
 * label anchor is engine-derived rather than consumer-supplied, so one unprojectable anchor must
 * drop that label rather than fail the frame, and there is no consumer field to name in a
 * diagnostic. The descriptors carry only static field names, never adapter data, so nothing is
 * lost. [DiagnosticField.MAP_POSITION_LATITUDE] and its two siblings are passed only because
 * [resolveCameraRelativeMapPosition] requires them to build a descriptor this function throws away.
 */
internal fun projectGeographicPosition(
    camera: ResolvedMercatorCamera,
    position: GeographicPosition,
): ScreenProjection {
    val projected = validateMercatorMapPosition(position)
    if (projected !is SpatialOutcome.Success) return ScreenProjection.OutsideSupportedDomain

    val logical = resolveCameraRelativeMapPosition(
        projected = projected.value,
        camera = camera,
        latitudeField = DiagnosticField.MAP_POSITION_LATITUDE,
        longitudeField = DiagnosticField.MAP_POSITION_UNWRAPPED_LONGITUDE,
        altitudeField = DiagnosticField.MAP_POSITION_ALTITUDE,
    )
    if (logical !is SpatialOutcome.Success) return ScreenProjection.OutsideSupportedDomain

    return projectCameraRelativeLogicalPosition(camera, logical.value)
}

/**
 * [projectGeographicPosition] for a camera orbiting the globe.
 *
 * The two arms differ in exactly one step. Mercator's goes through
 * [com.rohittp.reng.internal.planning.resolveCameraRelativeMapPosition], which scales a Mercator
 * offset by the world size and guards each component for GPU representability because an
 * unbounded world-copy index reaches it. The globe's goes through [globeCameraRelativePosition],
 * and carries no such guard because it cannot fire: every camera-relative coordinate on a sphere is
 * bounded by `2 * radius + cameraDistance`, and [Camera.zoom]'s `0..22` with Mercator's latitude
 * clip bound the radius itself at about 3.9 x 10^9 logical pixels. A guard that no input can trip
 * is a dead branch, and the reason it is absent belongs here rather than in a reader's guess.
 *
 * The Mercator domain check is shared, because the globe re-projects the coordinates the basemap
 * tiles are cut in: a position Mercator cannot express is one the globe has no tile for either.
 */
internal fun projectGeographicPosition(
    camera: ResolvedGlobeCamera,
    position: GeographicPosition,
): ScreenProjection {
    if (isBeyondMercatorLatitude(position.latitude)) {
        // ADR 0103: a sphere carries a map position up to the poles. A label anchor never lies here --
        // it comes from a Mercator tile -- but a position the globe places, it also projects.
        if (validateGlobePolarMapPosition(position) != null) return ScreenProjection.OutsideSupportedDomain
        return projectCameraRelativeLogicalPosition(camera, globeCameraRelativePosition(camera, position))
    }
    val projected = validateMercatorMapPosition(position)
    if (projected !is SpatialOutcome.Success) return ScreenProjection.OutsideSupportedDomain

    return projectCameraRelativeLogicalPosition(
        camera,
        globeCameraRelativePosition(
            camera = camera,
            mercatorX = projected.value.x,
            mercatorY = projected.value.y,
            altitudeMetres = position.altitudeMetres,
        ),
    )
}

/**
 * [projectGeographicPosition] for a caller that has not chosen a projection mode, plus the one
 * question a globe adds: **is the planet standing in front of this?**
 *
 * The label path is that caller. E-labels wrote it against `ResolvedMercatorCamera` and it reads
 * exactly three things off the camera — [ResolvedFrameCamera.outputPixelSize] for its viewport,
 * [ResolvedFrameCamera.right] for the map's on-screen rotation, and this projection — so widening
 * the parameter type is the whole of what a globe needed from it. **`ScreenProjection`'s arithmetic
 * needed no globe arm**: the perspective divide and the viewport transform are mode-independent, and
 * the mode-specific step happens before them, in [globeCameraRelativePosition].
 *
 * The horizon test is not, and could not be, part of that arithmetic. A label anchor on the far side
 * of the planet is [ScreenProjection.Projected] with a large positive [ScreenProjection.Projected.w]
 * and a pixel that can sit anywhere on screen including dead centre, so nothing about the projected
 * value distinguishes it. [isBeyondGlobeHorizon] is a separate dot product against
 * [ResolvedGlobeCamera.limbPlane], and this function is where the label path gets both answers as
 * one.
 *
 * A hidden anchor collapses to [ScreenProjection.OutsideSupportedDomain] rather than to a fourth
 * case, because every caller of this already treats "not [ScreenProjection.Projected]" as "this
 * label has no place on this screen", and inventing a case they would all fold back together buys a
 * distinction nobody reads. Under Mercator this is [projectGeographicPosition] and nothing else, so
 * no mercator label moves by a pixel.
 *
 * **What it deliberately does not fix.** A label far from the camera anchor still takes its
 * map-space rotation from [ResolvedFrameCamera.right], which is the *camera anchor's* north rather
 * than the label's own. On a plane those are the same direction everywhere; on a sphere they diverge
 * with distance, so `text-rotation-alignment: map` is approximated near the limb. It is recorded
 * here rather than hidden, and it is the same approximation the shipping web renderers make.
 */
internal fun projectVisibleGeographicPosition(
    camera: ResolvedFrameCamera,
    position: GeographicPosition,
): ScreenProjection = when (camera) {
    is ResolvedMercatorCamera -> projectGeographicPosition(camera, position)
    is ResolvedGlobeCamera -> {
        val projected = projectGeographicPosition(camera, position)
        if (projected is ScreenProjection.Projected && isBeyondGlobeHorizon(camera, position)) {
            ScreenProjection.OutsideSupportedDomain
        } else {
            projected
        }
    }
}

/**
 * The half of [projectGeographicPosition] that starts from an already camera-relative logical
 * position — the shape [resolveCameraRelativeMapPosition] and
 * [com.rohittp.reng.internal.planning.ResolvedPlacement.logicalPosition] both produce, so a caller
 * holding one does not pay the Mercator conversion twice.
 *
 * Applies `projectionMatrix * viewMatrix` in `Double`, then the perspective divide, then the
 * viewport transform. The viewport transform is the exact inverse of the one
 * [com.rohittp.reng.internal.gl.composeScreenModelViewProjection]'s orthographic matrix applies in
 * the other direction (`ndcX = 2 * pixelX / width - 1`, `ndcY = 1 - 2 * pixelY / height`), which is
 * what puts pixel centres at half-integers and makes the round trip through
 * [physicalPixelGroundRay] — which converts a pixel *index* by adding that same half — land back on
 * `index + 0.5`.
 *
 * The near-plane test is written as `!(w >= near)` rather than `w < near` so that a non-finite `w`
 * is rejected instead of dividing into NaN pixels. A NaN pixel is worse than a missing one: it
 * compares false against every bound, so it would silently survive a viewport cull and then poison
 * collision. Coordinates large enough to overflow the clip-space row while leaving `w` finite are
 * caught by the second guard, on the pixels themselves; between them no non-finite number can leave
 * this function as a [ScreenProjection.Projected].
 */
internal fun projectCameraRelativeLogicalPosition(
    camera: ResolvedMercatorCamera,
    logicalPosition: DoubleVector3,
): ScreenProjection = projectCameraRelativeLogicalPosition(
    viewProjection = camera.viewProjection,
    outputPixelSize = camera.outputPixelSize,
    logicalPosition = logicalPosition,
)

/**
 * The same projection for a camera that orbits the globe.
 *
 * **This file needed no globe arm in its arithmetic, and that is a finding rather than an
 * omission.** Cycle G's spec once said the horizon test comes from the sign of [w]; it does not,
 * and the same correction explains why nothing here changes. [w] is `-z_view`, the distance in
 * front of the *camera plane*, and a camera outside the sphere has the whole planet in front of it,
 * so an antipodal position carries a large **positive** [w] and is [ScreenProjection.Projected]
 * with a perfectly good pixel. Deciding that it is behind the planet is a limb-plane dot product
 * against [ResolvedGlobeCamera.eyeGlobeFixed], which is a different question asked somewhere else.
 *
 * So the perspective divide and the viewport transform are projection-mode-independent: both modes
 * hand this the same kind of input -- a camera-relative east/north/up logical position -- and share
 * [cameraViewMatrix] and [cameraProjectionMatrix] besides. Only the step *before* it differs, and
 * that step is [globeCameraRelativePosition] rather than anything in `ScreenProjection`. E-labels'
 * whole label path therefore keeps working under Mercator byte for byte, and gains a globe by
 * choosing its camera.
 */
internal fun projectCameraRelativeLogicalPosition(
    camera: ResolvedGlobeCamera,
    logicalPosition: DoubleVector3,
): ScreenProjection = projectCameraRelativeLogicalPosition(
    viewProjection = camera.viewProjection,
    outputPixelSize = camera.outputPixelSize,
    logicalPosition = logicalPosition,
)

internal fun projectCameraRelativeLogicalPosition(
    viewProjection: DoubleMatrix4,
    outputPixelSize: OutputPixelSize,
    logicalPosition: DoubleVector3,
): ScreenProjection {
    val w = viewProjection.homogeneousRow(HOMOGENEOUS_W_ROW, logicalPosition)
    if (!(w >= NEAR_DISTANCE_LOGICAL_PIXELS)) return ScreenProjection.BehindNearPlane(w)

    val normalisedX = viewProjection.homogeneousRow(0, logicalPosition) / w
    val normalisedY = viewProjection.homogeneousRow(1, logicalPosition) / w
    val pixelX = (normalisedX + 1.0) * 0.5 * outputPixelSize.width.toDouble()
    val pixelY = (1.0 - normalisedY) * 0.5 * outputPixelSize.height.toDouble()
    if (!pixelX.isFinite() || !pixelY.isFinite()) return ScreenProjection.OutsideSupportedDomain

    return ScreenProjection.Projected(pixelX = pixelX, pixelY = pixelY, w = w)
}

private const val HOMOGENEOUS_W_ROW: Int = 3
