package com.rohittp.reng.internal.gl

import com.rohittp.reng.LightAnchor
import com.rohittp.reng.Lighting
import com.rohittp.reng.internal.math.DoubleMatrix4
import com.rohittp.reng.internal.math.DoubleVector3
import com.rohittp.reng.internal.projection.ResolvedFrameCamera
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.projection.ResolvedMercatorCamera
import com.rohittp.reng.internal.projection.globeEastNorthUpBasis
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One frame's [Lighting] resolved against its camera (ADR 0097): what the ground's lit programs and
 * the model programs are handed.
 *
 * [ground] is `null` when the ground draws unlit this frame -- because the frame carries no
 * lighting, or because [Lighting.fadeZooms] has faded it out entirely. Either way the ground then
 * runs its ordinary programs, so "faded out" and "never lit" are the same pixels rather than two
 * results that agree to within a tolerance.
 */
internal class FrameLighting(
    val ground: GroundLightingFrame?,
    val model: ModelLight,
)

/**
 * What a model is shaded by: a view-space direction toward the light, and
 * `ambient + diffuse * max((N.L + softness) / (1 + softness), 0)`.
 *
 * ADR 0026's light is the instance [adr0026ModelLight] builds, with `diffuse = 1 - ambient` evaluated
 * in `Float` exactly as the model shader used to evaluate it, and `softness = 0`, at which the
 * softened term is `max(N.L, 0)` to the bit. That is why a frame without lighting draws its models as
 * before although the shader now takes the diffuse term as a uniform.
 */
internal class ModelLight(
    val directionCameraSpace: FloatArray,
    val ambient: Float,
    val diffuse: Float,
    val terminatorSoftness: Float,
) {
    init {
        require(directionCameraSpace.size == 3) { "a light direction requires exactly three components" }
    }
}

/** ADR 0026's fixed light, as a [ModelLight], for a frame without [Lighting]. */
internal fun adr0026ModelLight(camera: ResolvedFrameCamera): ModelLight = ModelLight(
    directionCameraSpace = sceneLightDirectionCameraSpace(camera),
    ambient = SCENE_LIGHT_AMBIENT,
    diffuse = 1f - SCENE_LIGHT_AMBIENT,
    terminatorSoftness = 0f,
)

/**
 * The per-frame uniforms a lit ground program reads.
 *
 * - [clipToView] is the inverse of the frame's projection, column-major: the vertex stage recovers
 *   each vertex's view-space position from the `gl_Position` it already computed, so neither
 *   projection needs a second per-tile matrix and the view direction is the real one per fragment.
 * - [normalToView] rotates the vertex stage's normals into view space, column-major as a `mat4`
 *   whose upper 3x3 is used: globe-fixed axes on a globe, the map's east/north/up on a flat frame.
 * - [direction] is the unit direction toward the light in view space.
 * - [terms] is `(ambient, diffuse, terminatorSoftness, weight)`, where `weight` is the fade.
 * - [limb] is `(strength, exponent)`; strength `0` when the frame has no limb darkening.
 * - [rim] is `(red * strength, green * strength, blue * strength, exponent)`; all zero but the
 *   exponent when the frame has no rim.
 * - [specular] is ADR 0098's `(strength, shininess)`; `(0, 1)` when the lighting carries none. Only a
 *   program that reads a water mask declares it, so a frame without one never sets it.
 * - [glint] is ADR 0113's direction toward the glint's light in view space: [direction] itself unless the
 *   specular names its own, so a frame that names none mirrors exactly the light it mirrored before.
 * - [wavePole] is ADR 0113's map north in view space, from which the waves' tangents are built.
 */
internal class GroundLightingFrame(
    val clipToView: FloatArray,
    val normalToView: FloatArray,
    val direction: FloatArray,
    val terms: FloatArray,
    val limb: FloatArray,
    val rim: FloatArray,
    val specular: FloatArray = floatArrayOf(0f, 1f),
    val glint: FloatArray = direction,
    val wavePole: FloatArray = floatArrayOf(0f, 0f, 1f),
) {
    init {
        require(clipToView.size == 16 && normalToView.size == 16) { "lighting matrices carry sixteen values" }
        require(direction.size == 3 && terms.size == 4 && limb.size == 2 && rim.size == 4 && specular.size == 2) {
            "lighting vectors carry their documented component counts"
        }
        require(glint.size == 3 && wavePole.size == 3) { "lighting vectors carry their documented component counts" }
    }
}

/**
 * [lighting] resolved for one frame of [camera], whose plan asked for [planZoom].
 *
 * [planZoom] is the frame's `Camera.zoom` as the consumer wrote it, never a globe's effective zoom:
 * [Lighting.fadeZooms] is written against the number a consumer uses to switch projections, and the
 * fade has to mean the same thing on both sides of that switch.
 */
internal fun resolveFrameLighting(
    lighting: Lighting?,
    camera: ResolvedFrameCamera,
    planZoom: Double,
): FrameLighting {
    if (lighting == null) return FrameLighting(ground = null, model = adr0026ModelLight(camera))
    val direction = lightDirectionView(lighting.anchor, camera)
    val directionFloats = floatArrayOf(direction.x.toFloat(), direction.y.toFloat(), direction.z.toFloat())
    val weight = lightingWeight(lighting.fadeZooms, planZoom)
    val ground = if (weight <= 0.0) {
        null
    } else {
        val limb = lighting.limbDarkening
        val rim = lighting.rim
        GroundLightingFrame(
            clipToView = requireNotNull(camera.projectionMatrix.inverse()) {
                "a frame's projection is invertible"
            }.toColumnMajorFloatArray(),
            normalToView = normalToViewMatrix(camera).toColumnMajorFloatArray(),
            direction = directionFloats,
            terms = floatArrayOf(
                lighting.ambient,
                lighting.diffuse,
                lighting.terminatorSoftness,
                weight.toFloat(),
            ),
            limb = floatArrayOf(limb?.strength ?: 0f, limb?.exponent ?: 1f),
            rim = floatArrayOf(
                (rim?.red ?: 0f) * (rim?.strength ?: 0f),
                (rim?.green ?: 0f) * (rim?.strength ?: 0f),
                (rim?.blue ?: 0f) * (rim?.strength ?: 0f),
                rim?.exponent ?: 1f,
            ),
            specular = floatArrayOf(
                lighting.specular?.strength ?: 0f,
                lighting.specular?.shininess ?: 1f,
            ),
            glint = lighting.specular?.direction?.let { glint ->
                val unit = normalised(DoubleVector3(glint.x, glint.y, glint.z))
                floatArrayOf(unit.x.toFloat(), unit.y.toFloat(), unit.z.toFloat())
            } ?: directionFloats,
            wavePole = wavePoleView(camera),
        )
    }
    return FrameLighting(
        ground = ground,
        model = ModelLight(
            directionCameraSpace = directionFloats,
            ambient = lighting.ambient,
            diffuse = lighting.diffuse,
            terminatorSoftness = lighting.terminatorSoftness,
        ),
    )
}

/**
 * How much of the lit picture this frame shows: `1` at or below `fadeZooms.start`, `0` at or above
 * `fadeZooms.end`, linear between, and `1` everywhere when there is no fade.
 */
internal fun lightingWeight(fadeZooms: ClosedRange<Double>?, zoom: Double): Double {
    if (fadeZooms == null) return 1.0
    // End first, so a range with `start == end` switches off at that zoom rather than dividing by 0.
    if (zoom >= fadeZooms.endInclusive) return 0.0
    if (zoom <= fadeZooms.start) return 1.0
    return 1.0 - (zoom - fadeZooms.start) / (fadeZooms.endInclusive - fadeZooms.start)
}

/**
 * The unit direction toward [anchor]'s light, in [camera]'s view space (`x` right, `y` up, `z`
 * toward the viewer).
 *
 * A camera anchor is already there. A sun is a globe-fixed direction, carried into the camera
 * anchor's east/north/up frame and from there through the view rotation -- on a globe through the
 * camera's own [ResolvedGlobeCamera.anchorEast] basis, and on a flat frame through the same basis
 * evaluated at the flat camera's anchor. The two therefore agree at the camera's anchor, which is
 * what keeps a sunlit frame continuous across a projection switch.
 */
internal fun lightDirectionView(anchor: LightAnchor, camera: ResolvedFrameCamera): DoubleVector3 = when (anchor) {
    is LightAnchor.Camera -> normalised(
        DoubleVector3(anchor.direction.x, anchor.direction.y, anchor.direction.z),
    )
    is LightAnchor.Sun -> {
        val sun = geographicUnitDirection(anchor.subsolarLatitude, anchor.subsolarLongitude)
        val (east, north, up) = when (camera) {
            is ResolvedGlobeCamera -> Triple(camera.anchorEast, camera.anchorNorth, camera.anchorUp)
            is ResolvedMercatorCamera -> {
                val basis = globeEastNorthUpBasis(camera.mercatorAnchor.x, camera.mercatorAnchor.y)
                Triple(basis.column(0), basis.column(1), basis.column(2))
            }
        }
        val enu = DoubleVector3(sun.dot(east), sun.dot(north), sun.dot(up))
        normalised(DoubleVector3(enu.dot(camera.right), enu.dot(camera.cameraUp), enu.dot(camera.cameraBack)))
    }
}

/**
 * The globe-fixed unit direction of a geographic position: `(cos lat cos lon, cos lat sin lon,
 * sin lat)`, the same axes the globe ground's vertex stage builds its `direction` in.
 */
internal fun geographicUnitDirection(latitudeDegrees: Double, longitudeDegrees: Double): DoubleVector3 {
    val latitude = latitudeDegrees * PI / 180.0
    val longitude = longitudeDegrees * PI / 180.0
    return DoubleVector3(cos(latitude) * cos(longitude), cos(latitude) * sin(longitude), sin(latitude))
}

/**
 * The rotation the lit ground's normals go through: globe-fixed axes to view space on a globe (the
 * rotation part of `viewMatrix * globeFixedToCameraRelative`), and the map's own east/north/up to
 * view space on a flat frame (the rotation part of `viewMatrix`). Translation is dropped, so only
 * the upper 3x3 is meaningful.
 */
internal fun normalToViewMatrix(camera: ResolvedFrameCamera): DoubleMatrix4 {
    val full = when (camera) {
        is ResolvedGlobeCamera -> camera.viewMatrix * camera.globeFixedToCameraRelative
        is ResolvedMercatorCamera -> camera.viewMatrix
    }
    return DoubleMatrix4.rowMajor(
        full[0, 0], full[0, 1], full[0, 2], 0.0,
        full[1, 0], full[1, 1], full[1, 2], 0.0,
        full[2, 0], full[2, 1], full[2, 2], 0.0,
        0.0, 0.0, 0.0, 1.0,
    )
}

/**
 * ADR 0113's map north in view space: the globe's axis (globe-fixed `z`) on a globe and the map's north (`y` of
 * its east/north/up axes) on a flat frame, both through [normalToViewMatrix].
 */
internal fun wavePoleView(camera: ResolvedFrameCamera): FloatArray {
    val rotation = normalToViewMatrix(camera)
    val axis = when (camera) {
        is ResolvedGlobeCamera -> 2
        is ResolvedMercatorCamera -> 1
    }
    return floatArrayOf(
        rotation[0, axis].toFloat(),
        rotation[1, axis].toFloat(),
        rotation[2, axis].toFloat(),
    )
}

private fun normalised(vector: DoubleVector3): DoubleVector3 {
    val length = sqrt(vector.dot(vector))
    return vector * (1.0 / length)
}
