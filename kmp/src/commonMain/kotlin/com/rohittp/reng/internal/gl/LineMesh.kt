package com.rohittp.reng.internal.gl

import com.rohittp.reng.AltitudeMode
import com.rohittp.reng.Line3D
import com.rohittp.reng.LineCap
import com.rohittp.reng.LineJoin
import com.rohittp.reng.LineWidth
import com.rohittp.reng.internal.DiagnosticField
import com.rohittp.reng.internal.math.DoubleVector3
import com.rohittp.reng.internal.planning.SpatialOutcome
import com.rohittp.reng.internal.planning.gpuRepresentabilityFailure
import com.rohittp.reng.internal.planning.isGpuRepresentable
import com.rohittp.reng.internal.projection.GeographicPosition
import com.rohittp.reng.internal.projection.ResolvedFrameCamera
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.projection.ResolvedMercatorCamera
import com.rohittp.reng.internal.projection.WGS84_SEMI_MAJOR_AXIS_METRES
import com.rohittp.reng.internal.projection.WORLD_CIRCUMFERENCE_METRES
import com.rohittp.reng.internal.projection.cameraRelativeLogicalPosition
import com.rohittp.reng.internal.projection.globeMetresToLogicalPixels
import com.rohittp.reng.internal.projection.unitSphereDirection
import com.rohittp.reng.internal.projection.MERCATOR_MAXIMUM_LATITUDE_DEGREES
import com.rohittp.reng.internal.projection.isBeyondMercatorLatitude
import com.rohittp.reng.internal.projection.validateGlobePolarLinePosition
import com.rohittp.reng.internal.projection.validateMercatorLinePosition
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One `Line3D` as [drawLine] uploads it: [vertexCount] vertices of [LINE_VERTEX_COMPONENT_COUNT]
 * floats each, drawn as independent triangles, plus the per-line values [LINE_VERTEX_SOURCE] reads
 * as uniforms (ADR 0099).
 *
 * Every position in it is camera-relative logical pixels computed in `Double` and narrowed last, by
 * the same projection a `Geometry`'s grid goes through, so a line keeps a Geometry's precision at
 * every zoom. The screen-space work -- direction, mitre, width, near-plane and horizon trims -- is the
 * vertex stage's, because it depends on nothing but the projected points and the camera.
 */
internal class LineMesh(
    val vertices: FloatArray,
    val vertexCount: Int,
    val lengthMetres: Float,
    val minimumPixels: Float,
    val maximumPixels: Float,
    val miterLimit: Float,
    /** How many points the line had once RenG's own globe subdivision and de-duplication ran. */
    val pointCount: Int,
)

/** The elevation the displaced ground has under a point, for a `GROUND_RELATIVE` line, or `null`. */
internal fun interface LineGround {
    fun elevationMetres(latitude: Double, unwrappedLongitude: Double): Double?
}

/** The segments of a round cap's half-disc. Eight keep a 40-pixel cap within a pixel of round. */
internal const val LINE_CAP_SEGMENTS: Int = 8

/**
 * The clearance a point on the camera's side of the globe is given, in logical pixels, so that a line
 * lying on the ground there is never culled by the rounding of `|P - C| - R`. See [horizonClearance].
 */
private const val NEAR_SIDE_CLEARANCE_LOGICAL_PIXELS: Double = 1.0

/** The most points RenG's globe subdivision may add to one segment, and to one line. */
private const val MAXIMUM_SUBDIVISIONS_PER_SEGMENT: Int = 256
private const val MAXIMUM_SUBDIVIDED_POINTS: Int = 65536

/** The largest finite width clamp; a `Metres` width with no maximum is clamped to this. */
private const val UNBOUNDED_PIXELS: Float = 1.0e30f

/** One point once projected: camera-relative position, `t`, horizon clearance, width in logical px. */
private class ProjectedLinePoint(
    val position: DoubleVector3,
    val t: Double,
    val clearance: Double,
    val worldWidth: Double,
)

/**
 * [line] projected through [camera], or the failure a point that cannot be carried produces -- which
 * frame planning has already ruled out for the declared points, so at draw this succeeds.
 *
 * ## The length `t` measures
 *
 * `t` is cumulative 3D length on a sphere of the WGS84 equatorial radius plus each point's *declared*
 * altitude -- chords between consecutive points -- divided by the total. Neither the camera nor the
 * projection mode nor the terrain enters it, so a draw-on progress means the same fraction of the route
 * in every frame of an animation and on both sides of a projection switch. 3D rather than ground
 * length, because a route that climbs is longer than its ground track and a draw-on should not appear
 * to speed up on the climb.
 *
 * ## RenG's own subdivision, on a globe only
 *
 * The consumer densifies its route; RenG adds points only where a straight chord between two of them
 * would sag more than half a logical pixel below the great-circle arc they stand for -- the globe
 * ground's own tolerance -- interpolating direction along the great circle and altitude and `t`
 * linearly. Under Mercator it adds none: a Geometry's edge is straight on the plane, and a line's
 * segment is too.
 *
 * ## The horizon clearance
 *
 * Per point, in logical pixels, positive where the point is visible past the globe: for a point whose
 * sight line from the eye meets its nearest approach to the centre beyond the point itself (the camera's
 * side), its height above the sphere plus [NEAR_SIDE_CLEARANCE_LOGICAL_PIXELS]; otherwise the sight
 * line's nearest approach to the centre less the radius -- negative exactly when the line of sight
 * passes through the planet. The two agree, but for that small clearance, where they meet, so
 * interpolating the value linearly along a segment and cutting it at zero, as the vertex stage does,
 * puts the cut on the limb to within the segment's own chord error. Computed in `Double` where the
 * radius is up to 3.9e9 logical pixels; nothing of it reaches a `Float` but the final difference.
 */
internal fun lineMesh(
    line: Line3D,
    camera: ResolvedFrameCamera,
    ground: LineGround? = null,
): SpatialOutcome<LineMesh> {
    val declared = line.pointsForCore()
    val metres = (line.width as? LineWidth.Metres)?.metres ?: 0.0

    // Camera-independent cumulative length, from declared altitudes.
    val cumulative = DoubleArray(declared.size)
    var previous: DoubleVector3? = null
    for (index in declared.indices) {
        val point = declared[index]
        val here = sphereCentredPosition(point.x, point.y, point.z)
        if (previous != null) cumulative[index] = cumulative[index - 1] + (here - previous).length()
        previous = here
    }
    val totalLength = cumulative.last()

    // Resolved altitude and validated Mercator position for each declared point. On a globe a point
    // past Mercator's latitude limit (ADR 0099's amendment) has no Mercator `y`: it keeps its longitude's
    // `x`, is marked polar, and takes its direction from its latitude directly below.
    val globe = camera is ResolvedGlobeCamera
    val altitudes = DoubleArray(declared.size)
    val mercatorX = DoubleArray(declared.size)
    val mercatorY = DoubleArray(declared.size)
    val polar = BooleanArray(declared.size)
    for (index in declared.indices) {
        val point = declared[index]
        polar[index] = globe && isBeyondMercatorLatitude(point.x)
        var altitude = point.z
        if (line.altitudeMode == AltitudeMode.GROUND_RELATIVE && ground != null) {
            // A polar point reads the ground at Mercator's limit, which is the row a globe's polar cap
            // carries its DEM from (ADR 0094); everything else reads where it is, as before.
            val groundLatitude = if (polar[index]) {
                point.x.coerceIn(-MERCATOR_MAXIMUM_LATITUDE_DEGREES, MERCATOR_MAXIMUM_LATITUDE_DEGREES)
            } else {
                point.x
            }
            ground.elevationMetres(groundLatitude, point.y)?.let { altitude += it + GROUND_DRAPE_LIFT_METRES }
        }
        val position = GeographicPosition(point.x, point.y, altitude)
        altitudes[index] = altitude
        if (polar[index]) {
            validateGlobePolarLinePosition(position)?.let { return it }
            mercatorX[index] = (point.y + 180.0) / 360.0
            mercatorY[index] = Double.NaN
            continue
        }
        val outcome = validateMercatorLinePosition(position)
        if (outcome is SpatialOutcome.Failure) return outcome
        val mercator = (outcome as SpatialOutcome.Success).value
        mercatorX[index] = mercator.x
        mercatorY[index] = mercator.y
    }
    fun tAt(index: Int): Double =
        if (totalLength > 0.0) cumulative[index] / totalLength else index.toDouble() / (declared.size - 1)

    val projected = ArrayList<ProjectedLinePoint>(declared.size)
    when (camera) {
        is ResolvedMercatorCamera -> {
            val worldSize = camera.worldSizeLogicalPixels
            for (index in declared.indices) {
                val latitudeRadians = declared[index].x * PI / 180.0
                val metresToLogical = worldSize / (WORLD_CIRCUMFERENCE_METRES * cos(latitudeRadians))
                projected += ProjectedLinePoint(
                    position = DoubleVector3(
                        (mercatorX[index] - camera.mercatorAnchor.x) * worldSize,
                        (camera.mercatorAnchor.y - mercatorY[index]) * worldSize,
                        altitudes[index] * metresToLogical,
                    ),
                    t = tAt(index),
                    clearance = 1.0,
                    worldWidth = metres * metresToLogical,
                )
            }
        }
        is ResolvedGlobeCamera -> {
            val radius = camera.radiusLogicalPixels
            val metresToLogical = globeMetresToLogicalPixels(radius)
            val eye = camera.cameraBack * camera.cameraDistanceLogicalPixels
            fun globePoint(direction: DoubleVector3, altitude: Double, t: Double): ProjectedLinePoint {
                val position = cameraRelativeLogicalPosition(camera, direction * (radius + altitude * metresToLogical))
                return ProjectedLinePoint(
                    position = position,
                    t = t,
                    clearance = horizonClearance(position, eye, radius),
                    worldWidth = metres * metresToLogical,
                )
            }
            val directions = declared.indices.map {
                if (polar[it]) {
                    polarUnitDirection(declared[it].x, mercatorX[it])
                } else {
                    unitSphereDirection(mercatorX[it], mercatorY[it])
                }
            }
            for (index in declared.indices) {
                if (index > 0) {
                    val from = directions[index - 1]
                    val to = directions[index]
                    val angle = acos(from.dot(to).coerceIn(-1.0, 1.0))
                    val highest = radius + max(altitudes[index - 1], altitudes[index]).coerceAtLeast(0.0) * metresToLogical
                    val pieces = subdivisionsFor(angle, highest)
                        .coerceAtMost(MAXIMUM_SUBDIVIDED_POINTS - projected.size - (declared.size - index))
                        .coerceAtLeast(1)
                    for (piece in 1 until pieces) {
                        val fraction = piece.toDouble() / pieces
                        projected += globePoint(
                            direction = slerp(from, to, angle, fraction),
                            altitude = altitudes[index - 1] + (altitudes[index] - altitudes[index - 1]) * fraction,
                            t = tAt(index - 1) + (tAt(index) - tAt(index - 1)) * fraction,
                        )
                    }
                }
                projected += globePoint(directions[index], altitudes[index], tAt(index))
            }
        }
    }

    // A zero-length segment has no direction on screen; dropping it changes nothing drawn.
    val points = ArrayList<ProjectedLinePoint>(projected.size)
    for (point in projected) {
        val last = points.lastOrNull()
        if (last != null && last.position.x == point.position.x && last.position.y == point.position.y &&
            last.position.z == point.position.z
        ) {
            continue
        }
        points += point
    }
    for (point in points) {
        if (!isGpuRepresentable(point.position.x)) return gpuRepresentabilityFailure(DiagnosticField.LINE_UNWRAPPED_LONGITUDE)
        if (!isGpuRepresentable(point.position.y)) return gpuRepresentabilityFailure(DiagnosticField.LINE_LATITUDE)
        if (!isGpuRepresentable(point.position.z)) return gpuRepresentabilityFailure(DiagnosticField.LINE_ALTITUDE)
    }

    val (minimumPixels, maximumPixels) = when (val width = line.width) {
        is LineWidth.Pixels -> width.pixels.toFloat() to width.pixels.toFloat()
        is LineWidth.Metres -> width.minimumPixels.toFloat() to (width.maximumPixels?.toFloat() ?: UNBOUNDED_PIXELS)
    }
    val miterLimit = when (line.join) {
        LineJoin.MITER -> LineJoin.MITER_LIMIT.toFloat()
        LineJoin.BEVEL -> 1f
    }
    val vertices = if (points.size < 2) FloatArray(0) else emitLineVertices(points, line.cap == LineCap.ROUND)
    return SpatialOutcome.Success(
        LineMesh(
            vertices = vertices,
            vertexCount = vertices.size / LINE_VERTEX_COMPONENT_COUNT,
            lengthMetres = totalLength.toFloat(),
            minimumPixels = minimumPixels,
            maximumPixels = maximumPixels,
            miterLimit = miterLimit,
            pointCount = points.size,
        ),
    )
}

/**
 * How many pieces a chord of [angle] radians on a sphere of [radius] logical pixels is cut into so no
 * piece sags more than [GLOBE_GROUND_DEVIATION_TOLERANCE_LOGICAL_PIXELS] below its arc:
 * `r (1 - cos(angle / 2n)) <= tolerance`.
 */
internal fun subdivisionsFor(angle: Double, radius: Double): Int {
    if (!(angle > 0.0) || !(radius > 0.0)) return 1
    val ratio = 1.0 - GLOBE_GROUND_DEVIATION_TOLERANCE_LOGICAL_PIXELS / radius
    if (ratio <= -1.0) return 1
    val maximumHalfAngle = acos(ratio.coerceIn(-1.0, 1.0))
    if (!(maximumHalfAngle > 0.0)) return MAXIMUM_SUBDIVISIONS_PER_SEGMENT
    val pieces = ceil(angle / (2.0 * maximumHalfAngle))
    return if (pieces.isFinite()) pieces.toInt().coerceIn(1, MAXIMUM_SUBDIVISIONS_PER_SEGMENT) else 1
}

/**
 * The horizon clearance of [position] seen from [eye], both camera-relative, against a sphere of
 * [radius] centred at `(0, 0, -radius)` (ADR 0072); see [lineMesh].
 */
internal fun horizonClearance(position: DoubleVector3, eye: DoubleVector3, radius: Double): Double {
    val centre = DoubleVector3(0.0, 0.0, -radius)
    val sight = position - eye
    val sightSquared = sight.dot(sight)
    // The height above the sphere, written so the planet-sized terms cancel on one axis first.
    val fromCentre = DoubleVector3(position.x, position.y, position.z + radius)
    val height = fromCentre.length() - radius
    if (sightSquared <= 0.0) return height + NEAR_SIDE_CLEARANCE_LOGICAL_PIXELS
    val nearest = (centre - eye).dot(sight) / sightSquared
    if (nearest >= 1.0) return max(height, 0.0) + NEAR_SIDE_CLEARANCE_LOGICAL_PIXELS
    val closest = eye + sight * nearest
    val closestFromCentre = DoubleVector3(closest.x, closest.y, closest.z + radius)
    return closestFromCentre.length() - radius
}

/** A point on the sphere of the WGS84 equatorial radius plus [altitude], centred on the planet, in metres. */
/**
 * The unit direction of a point at [latitudeDegrees] on [unitSphereDirection]'s axes, with its longitude
 * taken from [mercatorX] exactly as that function takes it. For a point past Mercator's limit, where the
 * isometric latitude [unitSphereDirection] starts from is unbounded; at the poles themselves it is
 * `(0, 0, +-1)` whatever the longitude.
 */
private fun polarUnitDirection(latitudeDegrees: Double, mercatorX: Double): DoubleVector3 {
    val latitudeRadians = latitudeDegrees * PI / 180.0
    val longitudeRadians = PI * (2.0 * (mercatorX - floor(mercatorX)) - 1.0)
    val cosineLatitude = cos(latitudeRadians)
    return DoubleVector3(
        x = cosineLatitude * cos(longitudeRadians),
        y = cosineLatitude * sin(longitudeRadians),
        z = sin(latitudeRadians),
    )
}

private fun sphereCentredPosition(latitude: Double, longitude: Double, altitude: Double): DoubleVector3 {
    val phi = latitude * PI / 180.0
    val lambda = longitude * PI / 180.0
    val r = WGS84_SEMI_MAJOR_AXIS_METRES + altitude
    return DoubleVector3(r * cos(phi) * cos(lambda), r * cos(phi) * sin(lambda), r * sin(phi))
}

private fun slerp(from: DoubleVector3, to: DoubleVector3, angle: Double, fraction: Double): DoubleVector3 {
    val sine = sin(angle)
    if (sine < 1.0e-9) {
        val mixed = from * (1.0 - fraction) + to * fraction
        return mixed * (1.0 / mixed.length())
    }
    return from * (sin((1.0 - fraction) * angle) / sine) + to * (sin(fraction * angle) / sine)
}

private fun DoubleVector3.length(): Double = sqrt(dot(this))

/**
 * Every triangle of a line through [points]: two per segment, one join triangle per interior point,
 * and [LINE_CAP_SEGMENTS] per end when [roundCaps]. Vertex layout: point, other, beyond (3 each), role
 * (4), `(t, other t, h, other h)`, `(width, other width)` -- see [LINE_VERTEX_SOURCE].
 */
private fun emitLineVertices(points: List<ProjectedLinePoint>, roundCaps: Boolean): FloatArray {
    val count = points.size
    val vertexCount = 6 * (count - 1) + 3 * (count - 2) + if (roundCaps) 2 * 3 * LINE_CAP_SEGMENTS else 0
    val out = FloatArray(vertexCount * LINE_VERTEX_COMPONENT_COUNT)
    var cursor = 0

    fun put(
        point: ProjectedLinePoint,
        other: ProjectedLinePoint,
        beyond: ProjectedLinePoint,
        role: Float,
        roleY: Float,
        roleZ: Float,
        roleW: Float,
    ) {
        out[cursor++] = point.position.x.toFloat()
        out[cursor++] = point.position.y.toFloat()
        out[cursor++] = point.position.z.toFloat()
        out[cursor++] = other.position.x.toFloat()
        out[cursor++] = other.position.y.toFloat()
        out[cursor++] = other.position.z.toFloat()
        out[cursor++] = beyond.position.x.toFloat()
        out[cursor++] = beyond.position.y.toFloat()
        out[cursor++] = beyond.position.z.toFloat()
        out[cursor++] = role
        out[cursor++] = roleY
        out[cursor++] = roleZ
        out[cursor++] = roleW
        out[cursor++] = point.t.toFloat()
        out[cursor++] = other.t.toFloat()
        out[cursor++] = point.clearance.toFloat()
        out[cursor++] = other.clearance.toFloat()
        out[cursor++] = point.worldWidth.toFloat()
        out[cursor++] = other.worldWidth.toFloat()
    }

    for (index in 0 until count - 1) {
        val start = points[index]
        val end = points[index + 1]
        val beforeStart = if (index > 0) points[index - 1] else start
        val afterEnd = if (index + 2 < count) points[index + 2] else end
        val startHasNeighbour = if (index > 0) 1f else 0f
        val endHasNeighbour = if (index + 2 < count) 1f else 0f
        // (start, right), (start, left), (end, right); (end, right), (start, left), (end, left).
        put(start, end, beforeStart, 0f, -1f, 0f, startHasNeighbour)
        put(start, end, beforeStart, 0f, 1f, 0f, startHasNeighbour)
        put(end, start, afterEnd, 0f, -1f, 1f, endHasNeighbour)
        put(end, start, afterEnd, 0f, -1f, 1f, endHasNeighbour)
        put(start, end, beforeStart, 0f, 1f, 0f, startHasNeighbour)
        put(end, start, afterEnd, 0f, 1f, 1f, endHasNeighbour)
    }
    for (index in 1 until count - 1) {
        val previous = points[index - 1]
        val point = points[index]
        val next = points[index + 1]
        put(point, previous, next, 1f, 0f, 0f, 1f)
        put(point, previous, next, 2f, 0f, 0f, 1f)
        put(point, previous, next, 3f, 0f, 0f, 1f)
    }
    if (roundCaps) {
        for (last in listOf(false, true)) {
            val point = if (last) points[count - 1] else points[0]
            val inward = if (last) points[count - 2] else points[1]
            val lastFlag = if (last) 1f else 0f
            for (segment in 0 until LINE_CAP_SEGMENTS) {
                val from = (PI * segment / LINE_CAP_SEGMENTS).toFloat()
                val to = (PI * (segment + 1) / LINE_CAP_SEGMENTS).toFloat()
                put(point, inward, point, 4f, 0f, lastFlag, 0f)
                put(point, inward, point, 5f, from, lastFlag, 0f)
                put(point, inward, point, 5f, to, lastFlag, 0f)
            }
        }
    }
    check(cursor == out.size) { "a line mesh fills exactly the vertices it counted" }
    return out
}
