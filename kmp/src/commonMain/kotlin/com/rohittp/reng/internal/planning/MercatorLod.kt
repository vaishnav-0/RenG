package com.rohittp.reng.internal.planning

import com.rohittp.reng.internal.projection.ClosedMercatorFootprint
import com.rohittp.reng.internal.projection.GroundRayResult
import com.rohittp.reng.internal.projection.ResolvedMercatorCamera
import com.rohittp.reng.internal.projection.admissibleGroundRows
import com.rohittp.reng.internal.projection.footprintForAdmissibleRowRange
import com.rohittp.reng.internal.projection.fullScanAdmissibleGroundRows
import com.rohittp.reng.internal.projection.physicalPixelGroundRay
import com.rohittp.reng.internal.projection.pixelRayCoordinates
import com.rohittp.reng.internal.projection.yUnclippedFootprintForAdmissibleRowRange
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.sqrt

internal data class LodObservation(val selectedLod: Int)

/**
 * Chooses the basemap LOD one frame draws its ground from, given the camera [zoom] and the LOD the
 * previous frame settled on.
 *
 * **Why the thresholds are asymmetric.** A rendered tile is a fixed 512-texel raster
 * (`RenderOptions.SUPPORTED_OUTPUT_SIZES` offers nothing larger), and
 * [resolveBasemapTileQuad] gives it a side of `512 * 2^(zoom - selectedLod)` output pixels. So the
 * selection decides, exactly, how many screen pixels one texel is stretched across:
 *
 * ```
 * screenPixelsPerTexel = 2^(zoom - selectedLod)
 * ```
 *
 * **This rule is shared with `ProjectionMode.GLOBE`, and that is a result rather than an
 * assumption.** The identity above holds on the plane only because a Mercator tile's output-pixel
 * width does not depend on latitude; on a sphere it does, by `cos(latitude)`. G1 restores it by
 * scaling the globe by `1 / cos(latitude)` instead — [latitudeMatchedGlobeZoom] — so the two factors
 * cancel at the camera's own latitude, which is the latitude a single per-frame LOD is chosen at.
 * The premise is executable as [basemapTileSideLogicalPixels] and is asserted at latitudes where
 * neither factor is near 1. What a globe camera must *not* do is observe its LOD at
 * [latitudeMatchedGlobeZoom]: that is a scale exponent, and reading it here selects a LOD several
 * levels too fine and multiplies the tile count instead of holding it.
 *
 * Above 1.0 the tile is magnified and every antialiased road edge in it is smeared by the sampler
 * before the eye ever sees it; below 1.0 it is minified and the raster carries more detail than the
 * screen can show. Measured on the visual harness at 960x540 over a real MapTiler style, the
 * contrast-weighted width of a road edge is affine in that ratio — roughly `0.89 + 2.27 * ratio`
 * output pixels, a floor of about a pixel plus a term the ratio controls outright. Two frames of the
 * same view either side of a LOD boundary make the point on their own: zoom 11.49 at LOD 11
 * (ratio 1.404) measures 4.08 pixels of edge, and zoom 11.51 at LOD 12 (ratio 0.712) measures 2.51.
 *
 * The historyless rule is round-to-nearest, which keeps the ratio inside `[0.707, 1.414]` and leaves
 * a tile's features at their styled size on average. Hysteresis exists so a zoom hovering on a
 * boundary does not thrash the tile set, but a symmetric band spends half of itself *coarser* than
 * that rule — and coarser is the blurry direction. [UPPER_HYSTERESIS_OFFSET] therefore sits exactly
 * on the historyless boundary and the whole 0.5-level band is spent below it: **a remembered LOD may
 * only ever be finer than the LOD this same zoom would have selected from scratch, never coarser.**
 * The band is the same width it was when it was symmetric, so the thrash it exists to prevent is
 * prevented just as well.
 *
 * The two comparisons differ in strictness on purpose. The upward one is strict (`>`) so the
 * threshold agrees with `ceil(zoom - 0.5)` at the exact boundary instead of overshooting it by one
 * level. The downward one is closed (`<=`) so that LOD 0 stays reachable: `zoom` is clamped to
 * `[0, 22]`, so a strict `<` at an offset of a whole level would leave the coarsest LOD selectable
 * only by a renderer with no LOD history at all.
 *
 * A remembered LOD is therefore retained exactly while `zoom` is in `(selectedLod - 1,
 * selectedLod + 0.5]`, which bounds `screenPixelsPerTexel` to `(0.5, 1.414]`.
 */
internal fun observeMercatorLod(
    zoom: Double,
    previousSelectedLod: Int?,
): LodObservation {
    require(zoom.isFinite() && zoom in MINIMUM_LOD.toDouble()..MAXIMUM_LOD.toDouble()) {
        "zoom must be within the Mercator LOD range"
    }
    require(previousSelectedLod == null || previousSelectedLod in MINIMUM_LOD..MAXIMUM_LOD) {
        "previousSelectedLod must be within the Mercator LOD range"
    }

    if (previousSelectedLod == null) {
        val selected = ceil(zoom - 0.5).toInt().coerceIn(MINIMUM_LOD, MAXIMUM_LOD)
        return LodObservation(selected)
    }

    var selected = previousSelectedLod
    while (selected < MAXIMUM_LOD && zoom > selected.toDouble() + UPPER_HYSTERESIS_OFFSET) {
        selected += 1
    }
    while (selected > MINIMUM_LOD && zoom <= selected.toDouble() - LOWER_HYSTERESIS_OFFSET) {
        selected -= 1
    }
    return LodObservation(selected)
}

private const val MINIMUM_LOD: Int = 0
private const val MAXIMUM_LOD: Int = 22

/**
 * The historyless boundary itself: a remembered LOD is abandoned the moment `ceil(zoom - 0.5)` would
 * have chosen a finer one, so hysteresis never holds the ground at a coarser, blurrier level.
 */
private const val UPPER_HYSTERESIS_OFFSET: Double = 0.5

/**
 * The historyless boundary plus the whole hysteresis band, so a remembered LOD is held one half
 * level past the point round-to-nearest would have dropped it. Finer than necessary costs tiles;
 * coarser than necessary costs sharpness, and sharpness is the one the eye reads as quality.
 */
private const val LOWER_HYSTERESIS_OFFSET: Double = 1.0

/**
 * One horizontal band of the frame whose rows all resolve to a single basemap [lod] (ADR 0065).
 * [firstRow] and [lastRow] are inclusive physical pixel rows, and adjacent bands abut exactly.
 */
internal data class GroundLodBand(
    val firstRow: Int,
    val lastRow: Int,
    val lod: Int,
)

/**
 * The frame's ground, decomposed into bands that each carry their own LOD (ADR 0065).
 *
 * A row walk rather than a quadtree descent because the decomposition is one-dimensional: on a
 * plane `theta = pitch + atan(v)` exactly, so every pixel in a row sees the ground at one angle.
 * MapLibre descends a quadtree because it must also serve a globe and terrain; ADR 0067 keeps both
 * on one LOD per frame here.
 *
 * Bands come back in row order, which is coarse to fine. A short band therefore always merges into
 * the finer of its neighbours, and the draw order that results puts the finer tile on top where two
 * bands' tiles share an edge.
 */
internal fun groundLodBands(
    camera: ResolvedMercatorCamera,
    selectedLod: Int,
): List<GroundLodBand> {
    require(selectedLod in MINIMUM_LOD..MAXIMUM_LOD) {
        "selectedLod must be within the Mercator LOD range"
    }

    val height = camera.outputPixelSize.height
    val rows = admissibleGroundRows(camera) ?: return emptyList()
    val raw = lodRuns(rows.first, rows.last) { pixelY -> lodForRow(camera, pixelY, selectedLod) }
    return mergeBandsTooShortToEarnTheirOwnSelection(raw, height)
}

/** [groundLodForRow] for one admissible row: the per-row level [groundLodBands] runs over. */
private fun lodForRow(camera: ResolvedMercatorCamera, pixelY: Int, selectedLod: Int): Int {
    val hit = physicalPixelGroundRay(camera, pixelX = 0, pixelY = pixelY) as GroundRayResult.Hit
    val v = pixelRayCoordinates(camera.outputPixelSize, 0, pixelY, camera.focalLengthScale).v
    return groundLodForRow(q = hit.q, v = v, cosinePitch = camera.cameraBack.z, selectedLod = selectedLod)
}

/**
 * The maximal runs of equal [lodOf] over rows [first]..[last], in row order: what evaluating every
 * row and joining equal neighbours gives, found by bisection instead.
 *
 * Sound because the level is monotone in row (the offsets are, which is also why
 * [selectBandedBasemapTiles] can say bands never share a level): two rows with the same level bound
 * a run of it, so a range whose ends agree is one run without looking inside, and only ranges whose
 * ends differ are split. That is about `bands x log2(rows)` evaluations instead of one per row; at a
 * low pitch, where the angle is not monotone in row, the offset is 0 throughout, so the ends agree.
 * `MercatorLodTest` checks it against the per-row scan across a sweep of cameras.
 */
private fun lodRuns(first: Int, last: Int, lodOf: (Int) -> Int): List<GroundLodBand> {
    val runs = ArrayList<GroundLodBand>()
    fun extend(from: Int, to: Int, lod: Int) {
        val open = runs.lastOrNull()
        if (open != null && open.lod == lod && open.lastRow == from - 1) {
            runs[runs.size - 1] = open.copy(lastRow = to)
        } else {
            runs.add(GroundLodBand(firstRow = from, lastRow = to, lod = lod))
        }
    }

    // Covers rows a until b - 1, given the levels at a and b.
    fun cover(a: Int, lodA: Int, b: Int, lodB: Int) {
        when {
            lodA == lodB -> extend(a, b - 1, lodA)
            b - a == 1 -> extend(a, a, lodA)
            else -> {
                val mid = (a + b) ushr 1
                val lodMid = lodOf(mid)
                cover(a, lodA, mid, lodMid)
                cover(mid, lodMid, b, lodB)
            }
        }
    }

    val lastLod = lodOf(last)
    if (last > first) cover(first, lodOf(first), last, lastLod)
    extend(last, last, lastLod)
    return runs
}

/** Every row evaluated: the reference [groundLodBands] must agree with. Test use only. */
internal fun fullScanGroundLodBands(camera: ResolvedMercatorCamera, selectedLod: Int): List<GroundLodBand> {
    val rows = fullScanAdmissibleGroundRows(camera) ?: return emptyList()
    val raw = ArrayList<GroundLodBand>()
    for (pixelY in rows) {
        val lod = lodForRow(camera, pixelY, selectedLod)
        val open = raw.lastOrNull()
        if (open != null && open.lod == lod) {
            raw[raw.size - 1] = open.copy(lastRow = pixelY)
        } else {
            raw.add(GroundLodBand(firstRow = pixelY, lastRow = pixelY, lod = lod))
        }
    }
    return mergeBandsTooShortToEarnTheirOwnSelection(raw, camera.outputPixelSize.height)
}

/**
 * `lod(row) = selectedLod + floor(1.5 * log2(cos(theta) / cos(pitch)) + 0.5)`, the equal-screen-area
 * rule of ADR 0065 with MapLibre's tuning exponent `b` at 1.
 *
 * `cos(theta) = q / sqrt(1 + v * v)` with `q` and `v` already in hand, so a row costs one square
 * root and one logarithm and never an angle.
 *
 * An offset from [selectedLod] rather than an absolute level -- ADR 0065's deliberate divergence
 * from MapLibre, whose centre tile coarsens with pitch, where anchoring keeps the centre of the
 * frame as sharp as [observeMercatorLod] chose. The `0..22` clamp stops a camera a fraction of a
 * degree off the horizon, where `cos(pitch)` vanishes, asking for a level that does not exist.
 */
private fun groundLodForRow(
    q: Double,
    v: Double,
    cosinePitch: Double,
    selectedLod: Int,
): Int {
    val cosineRatio = q / (cosinePitch * sqrt(1.0 + v * v))
    if (!cosineRatio.isFinite() || cosineRatio <= 0.0) return selectedLod
    val offset = floor(EQUAL_SCREEN_AREA_EXPONENT * log2(cosineRatio) + 0.5)
    if (!offset.isFinite()) return selectedLod
    return (selectedLod + offset.toInt()).coerceIn(MINIMUM_LOD, MAXIMUM_LOD)
}

/**
 * A band costs its own tile selection, and `selectBasemapTiles` admits every tile *intersecting* a
 * footprint, so each extra band pays for the tiles straddling one more shared edge (ADR 0065).
 *
 * At shallow pitch the unmerged rule peels a sliver band off the top of the frame whose split costs
 * more tiles than the coarser level saves. Requiring a band to be worth a thirty-second of the frame
 * removes that outright (ADR 0065).
 *
 * A band merges forward, into the next in row order and so always the finer one, leaving a merged
 * band never blurrier than the rule asked for. A trailing band merges backward for the same reason.
 */
private fun mergeBandsTooShortToEarnTheirOwnSelection(
    bands: List<GroundLodBand>,
    outputHeight: Int,
): List<GroundLodBand> {
    if (bands.size <= 1) return bands
    val minimumRows = outputHeight / MINIMUM_BAND_FRACTION_OF_FRAME

    val merged = ArrayList<GroundLodBand>()
    var carriedFirstRow = -1
    for ((index, band) in bands.withIndex()) {
        val firstRow = if (carriedFirstRow >= 0) carriedFirstRow else band.firstRow
        val rows = band.lastRow - firstRow + 1
        if (rows < minimumRows && index < bands.size - 1) {
            carriedFirstRow = firstRow
            continue
        }
        carriedFirstRow = -1
        merged.add(band.copy(firstRow = firstRow))
    }

    val last = merged.last()
    if (merged.size > 1 && last.lastRow - last.firstRow + 1 < minimumRows) {
        val previous = merged[merged.size - 2]
        merged.removeAt(merged.size - 1)
        merged[merged.size - 1] = previous.copy(lastRow = last.lastRow)
    }
    return merged
}

/**
 * Every band's tiles, selected at that band's own level and unioned (ADR 0065).
 *
 * A band is a footprint and a level, which is what `selectBasemapTiles` takes. With pole extension
 * enabled, each band supplies its y-unclipped footprint and therefore selects its own cap instances
 * at its own level. Bands never share a level -- the offsets are monotone in row -- so concatenating
 * cannot duplicate an instance, and row order is the coarse-to-fine draw order ADR 0065 relies on.
 *
 * The budget bounds the total, because a caller asking for 512 instances asked for 512 in the
 * frame; each band is still offered the whole budget so none fails on a share of it.
 */
internal fun selectBandedBasemapTiles(
    camera: ResolvedMercatorCamera,
    selectedLod: Int,
    maximumBasemapTileInstances: Int,
    extendGroundPastPoles: Boolean = false,
): TileSelectionOutcome {
    require(maximumBasemapTileInstances > 0) { "maximumBasemapTileInstances must be positive" }

    val bands = groundLodBands(camera, selectedLod)
    if (bands.isEmpty()) return selectBasemapTiles(ClosedMercatorFootprint.Empty, selectedLod, maximumBasemapTileInstances)

    val instances = ArrayList<BasemapTileInstance>()
    val canonicalResources = ArrayList<CanonicalBasemapTile>()
    var total = 0L
    for (band in bands) {
        val footprint = if (extendGroundPastPoles) {
            yUnclippedFootprintForAdmissibleRowRange(camera, band.firstRow, band.lastRow)
        } else {
            footprintForAdmissibleRowRange(camera, band.firstRow, band.lastRow)
        }
        when (
            val selection = selectBasemapTiles(
                footprint = footprint,
                lod = band.lod,
                maximumInstances = maximumBasemapTileInstances,
                extendGroundPastPoles = extendGroundPastPoles,
            )
        ) {
            is TileSelectionOutcome.OverBudget -> return selection
            is TileSelectionOutcome.Success -> {
                val selected = selection.instances
                total += selected.size.toLong()
                if (total > maximumBasemapTileInstances.toLong()) {
                    return TileSelectionOutcome.OverBudget(
                        limit = maximumBasemapTileInstances,
                        actual = total,
                    )
                }
                instances.addAll(selected)
                canonicalResources.addAll(selection.canonicalResources)
            }
        }
    }
    return TileSelectionOutcome.Success(instances, canonicalResources.distinct())
}

/**
 * `b / 2 + 1` with MapLibre's tuning exponent `b` at 1: the equal-screen-area case, where a tile's
 * projected area on screen is the same near the camera as it is near the horizon, and the frame's
 * tile count therefore stops growing with pitch. See ADR 0065 for why `b = 1` is written here
 * directly rather than through the `maxZoomLevelsOnScreen` indirection MapLibre expresses it with.
 */
private const val EQUAL_SCREEN_AREA_EXPONENT: Double = 1.5

/** A band shorter than a thirty-second of the frame is merged rather than selected for separately. */
private const val MINIMUM_BAND_FRACTION_OF_FRAME: Int = 32
