package com.rohittp.reng.internal.projection

import com.rohittp.reng.PipelineStage
import com.rohittp.reng.RenGErrorCode
import com.rohittp.reng.internal.DiagnosticField
import com.rohittp.reng.internal.failure.FailureDescriptor
import com.rohittp.reng.internal.failureContextDiagnostic
import com.rohittp.reng.internal.math.DoubleMatrix3
import com.rohittp.reng.internal.math.DoubleVector3
import com.rohittp.reng.internal.planning.SpatialOutcome
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

internal const val WGS84_SEMI_MAJOR_AXIS_METRES: Double = 6378137.0
internal val WGS84_FLATTENING: Double = 1.0 / 298.257223563
internal val WGS84_ECCENTRICITY_SQUARED: Double = WGS84_FLATTENING * (2.0 - WGS84_FLATTENING)
internal const val WORLD_CIRCUMFERENCE_METRES: Double = 40075016.68557849
internal const val MERCATOR_MAXIMUM_LATITUDE_DEGREES: Double = 85.0511287798066

private const val MINIMUM_MERCATOR_COPY_INDEX: Double = -16384.0
private const val MAXIMUM_MERCATOR_COPY_INDEX: Double = 16384.0
private const val MINIMUM_MERCATOR_SUPPORT_X: Double = -16384.0
private const val MAXIMUM_MERCATOR_SUPPORT_X: Double = 16385.0

internal data class GeographicPosition(
    val latitude: Double,
    val unwrappedLongitude: Double,
    val altitudeMetres: Double,
)

internal data class MercatorPosition(val x: Double, val y: Double, val z: Double)

internal data class Wgs84LocalFrame(
    val ecefPosition: DoubleVector3,
    val basisEastNorthUp: DoubleMatrix3,
)

internal fun projectMercator(position: GeographicPosition): MercatorPosition {
    val latitudeRadians = position.latitude.degreesToRadians()
    val x = (position.unwrappedLongitude + 180.0) / 360.0
    val y = when (position.latitude) {
        MERCATOR_MAXIMUM_LATITUDE_DEGREES -> 0.0
        -MERCATOR_MAXIMUM_LATITUDE_DEGREES -> 1.0
        else -> (1.0 - asinh(tan(latitudeRadians)) / PI) / 2.0
    }
    val z = position.altitudeMetres / (WORLD_CIRCUMFERENCE_METRES * cos(latitudeRadians))
    return MercatorPosition(x, y, z)
}

internal fun mercatorCopyIndex(unwrappedLongitude: Double): Double =
    floor((unwrappedLongitude + 180.0) / 360.0)

internal fun isWithinMercatorPlanningSupport(x: Double, y: Double): Boolean =
    x.isFinite() &&
        y.isFinite() &&
        x >= MINIMUM_MERCATOR_SUPPORT_X &&
        x <= MAXIMUM_MERCATOR_SUPPORT_X &&
        y >= 0.0 &&
        y <= 1.0

internal fun validateMercatorCamera(position: GeographicPosition): SpatialOutcome<MercatorPosition> =
    validateMercatorPosition(
        position = position.copy(altitudeMetres = 0.0),
        fields = MercatorPositionFields.Camera,
    )

internal fun validateMercatorMapPosition(position: GeographicPosition): SpatialOutcome<MercatorPosition> =
    validateMercatorPosition(position, MercatorPositionFields.MapPosition)

internal fun validateMercatorGeometryPosition(position: GeographicPosition): SpatialOutcome<MercatorPosition> =
    validateMercatorPosition(position, MercatorPositionFields.Geometry)

/** One `Line3D` point, by the rules a Geometry corner meets, failing under the line's own fields (ADR 0099). */
internal fun validateMercatorLinePosition(position: GeographicPosition): SpatialOutcome<MercatorPosition> =
    validateMercatorPosition(position, MercatorPositionFields.Line)

/**
 * One `Line3D` point **on a globe frame** whose latitude lies past Mercator's limit (ADR 0099, amended):
 * a sphere has no latitude limit, so up to the poles themselves it is carried, under the same fields
 * and the same world-copy bound on its longitude that [validateMercatorLinePosition] applies. `null`
 * when it is carried. Every point within Mercator's limit is still checked by
 * [validateMercatorLinePosition], so no point a globe frame accepted before is judged differently.
 */
internal fun validateGlobePolarLinePosition(position: GeographicPosition): SpatialOutcome.Failure? =
    validateGlobePolarPosition(position, MercatorPositionFields.Line)

/**
 * A globe **camera** target past Mercator's limit (ADR 0103): carried up to the poles under the camera's
 * own fields and [validateMercatorCamera]'s world-copy bound, exactly as a polar `Line3D` point is. A target
 * within the limit is still judged by [validateMercatorCamera] alone, so no camera a globe frame accepted
 * before is judged differently; a `MERCATOR` frame never reaches this.
 */
internal fun validateGlobePolarCameraPosition(position: GeographicPosition): SpatialOutcome.Failure? =
    validateGlobePolarPosition(position.copy(altitudeMetres = 0.0), MercatorPositionFields.Camera)

/**
 * A **map position** -- a map-anchored sticker or model -- on a globe frame past Mercator's limit (ADR
 * 0103), under [validateMercatorMapPosition]'s fields and world-copy bound. As for the camera, a position
 * within the limit is still judged by [validateMercatorMapPosition] alone.
 */
internal fun validateGlobePolarMapPosition(position: GeographicPosition): SpatialOutcome.Failure? =
    validateGlobePolarPosition(position, MercatorPositionFields.MapPosition)

private fun validateGlobePolarPosition(
    position: GeographicPosition,
    fields: MercatorPositionFields,
): SpatialOutcome.Failure? {
    if (!position.latitude.isFinite() || position.latitude < -90.0 || position.latitude > 90.0) {
        return invalidMercatorValue(fields.latitude)
    }
    if (!position.unwrappedLongitude.isFinite()) return invalidMercatorValue(fields.unwrappedLongitude)
    val copyIndex = mercatorCopyIndex(position.unwrappedLongitude)
    if (copyIndex < MINIMUM_MERCATOR_COPY_INDEX || copyIndex > MAXIMUM_MERCATOR_COPY_INDEX) {
        return invalidMercatorValue(fields.unwrappedLongitude)
    }
    if (!position.altitudeMetres.isFinite()) return invalidMercatorValue(requireNotNull(fields.altitude))
    return null
}

/**
 * The latitude a globe derives its **scale** from (ADR 0103): the camera's own, held at Mercator's limit
 * beyond it. A globe is sized so its ground scale at the camera's latitude matches Mercator's (ADR 0037),
 * and that factor, `1 / cos(latitude)`, has no value at a pole; past the limit the scale keeps the value
 * it has at the limit, so a camera that flies over a pole neither zooms in nor stops. Inside the limit
 * this is the identity.
 */
internal fun globeScaleLatitude(latitude: Double): Double =
    if (isBeyondMercatorLatitude(latitude)) {
        latitude.coerceIn(-MERCATOR_MAXIMUM_LATITUDE_DEGREES, MERCATOR_MAXIMUM_LATITUDE_DEGREES)
    } else {
        latitude
    }

/** Whether [latitude] lies past Mercator's limit, where only a globe frame carries a camera target, a map
 * position or a `Line3D` point (ADRs 0099 and 0103). `false` for a non-finite latitude, which the ordinary
 * Mercator check refuses. */
internal fun isBeyondMercatorLatitude(latitude: Double): Boolean =
    latitude < -MERCATOR_MAXIMUM_LATITUDE_DEGREES || latitude > MERCATOR_MAXIMUM_LATITUDE_DEGREES

internal fun wgs84LocalFrame(position: GeographicPosition): Wgs84LocalFrame {
    val latitudeRadians = position.latitude.degreesToRadians()
    val longitudeRadians = canonicalWgs84LongitudeDegrees(position.unwrappedLongitude).degreesToRadians()
    val sineLatitude = sin(latitudeRadians)
    val cosineLatitude = cos(latitudeRadians)
    val sineLongitude = sin(longitudeRadians)
    val cosineLongitude = cos(longitudeRadians)
    val primeVerticalRadius = WGS84_SEMI_MAJOR_AXIS_METRES /
        sqrt(1.0 - WGS84_ECCENTRICITY_SQUARED * sineLatitude * sineLatitude)
    val altitude = position.altitudeMetres

    val ecef = DoubleVector3(
        x = (primeVerticalRadius + altitude) * cosineLatitude * cosineLongitude,
        y = (primeVerticalRadius + altitude) * cosineLatitude * sineLongitude,
        z = ((1.0 - WGS84_ECCENTRICITY_SQUARED) * primeVerticalRadius + altitude) * sineLatitude,
    )
    val east = DoubleVector3(-sineLongitude, cosineLongitude, 0.0)
    val north = DoubleVector3(
        -sineLatitude * cosineLongitude,
        -sineLatitude * sineLongitude,
        cosineLatitude,
    )
    val up = DoubleVector3(
        cosineLatitude * cosineLongitude,
        cosineLatitude * sineLongitude,
        sineLatitude,
    )
    return Wgs84LocalFrame(ecef, DoubleMatrix3.fromColumns(east, north, up))
}

private fun validateMercatorPosition(
    position: GeographicPosition,
    fields: MercatorPositionFields,
): SpatialOutcome<MercatorPosition> {
    if (!position.latitude.isFinite() ||
        position.latitude < -MERCATOR_MAXIMUM_LATITUDE_DEGREES ||
        position.latitude > MERCATOR_MAXIMUM_LATITUDE_DEGREES
    ) {
        return invalidMercatorValue(fields.latitude)
    }
    if (!position.unwrappedLongitude.isFinite()) return invalidMercatorValue(fields.unwrappedLongitude)

    val copyIndex = mercatorCopyIndex(position.unwrappedLongitude)
    if (!copyIndex.isFinite() ||
        copyIndex < MINIMUM_MERCATOR_COPY_INDEX ||
        copyIndex > MAXIMUM_MERCATOR_COPY_INDEX
    ) {
        return invalidMercatorValue(fields.unwrappedLongitude)
    }
    if (!position.altitudeMetres.isFinite()) return invalidMercatorValue(requireNotNull(fields.altitude))

    val projected = projectMercator(position)
    if (!isWithinMercatorPlanningSupport(projected.x, projected.y)) {
        return invalidMercatorValue(fields.unwrappedLongitude)
    }
    if (!projected.z.isFinite()) return invalidMercatorValue(requireNotNull(fields.altitude))

    return SpatialOutcome.Success(projected)
}

private fun invalidMercatorValue(field: DiagnosticField): SpatialOutcome.Failure =
    SpatialOutcome.Failure(
        FailureDescriptor(
            code = RenGErrorCode.INVALID_VALUE,
            stage = PipelineStage.FRAME_PLANNING,
            diagnostic = failureContextDiagnostic(
                stage = PipelineStage.FRAME_PLANNING,
                fieldName = field,
            ),
        ),
    )

private fun canonicalWgs84LongitudeDegrees(unwrappedLongitude: Double): Double =
    unwrappedLongitude - 360.0 * mercatorCopyIndex(unwrappedLongitude)

/** Degrees to radians, shared across `internal.projection` so the camera, the Mercator
 * projection and the globe cannot disagree about the conversion. */
internal fun Double.degreesToRadians(): Double = this * PI / 180.0

private enum class MercatorPositionFields(
    val latitude: DiagnosticField,
    val unwrappedLongitude: DiagnosticField,
    val altitude: DiagnosticField?,
) {
    Camera(
        latitude = DiagnosticField.CAMERA_LATITUDE,
        unwrappedLongitude = DiagnosticField.CAMERA_UNWRAPPED_LONGITUDE,
        altitude = null,
    ),
    MapPosition(
        latitude = DiagnosticField.MAP_POSITION_LATITUDE,
        unwrappedLongitude = DiagnosticField.MAP_POSITION_UNWRAPPED_LONGITUDE,
        altitude = DiagnosticField.MAP_POSITION_ALTITUDE,
    ),
    Geometry(
        latitude = DiagnosticField.GEOMETRY_LATITUDE,
        unwrappedLongitude = DiagnosticField.GEOMETRY_UNWRAPPED_LONGITUDE,
        altitude = DiagnosticField.GEOMETRY_ALTITUDE,
    ),
    Line(
        latitude = DiagnosticField.LINE_LATITUDE,
        unwrappedLongitude = DiagnosticField.LINE_UNWRAPPED_LONGITUDE,
        altitude = DiagnosticField.LINE_ALTITUDE,
    ),
}
