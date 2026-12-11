package com.rohittp.reng

import com.rohittp.reng.internal.canonicalDouble
import com.rohittp.reng.internal.gl.LINE_RESERVED_NAME_PREFIX
import com.rohittp.reng.internal.gl.MAXIMUM_CONSUMER_TEXTURES
import com.rohittp.reng.internal.gl.RESERVED_SHADER_NAMES
import com.rohittp.reng.internal.requireFiniteFloat
import com.rohittp.reng.internal.requireUnicodeScalars

/**
 * A line through three-dimensional geographic points, painted by a consumer fragment program
 * (ADR 0099). Meant for routes lifted off the ground -- a flight arc rising off the globe -- whose
 * height varies along their length, which neither a [Geometry] (a rectangle whose altitude varies
 * only north to south) nor a [Model] (a fixed mesh that cannot draw on progressively) can express.
 *
 * [points] are `Vector3(latitude, unwrappedLongitude, altitudeMetres)`, at least two of them. RenG
 * draws a straight 3D segment between consecutive points, so a consumer wanting a great circle or an
 * arc densifies it: on a globe RenG adds points along the great circle only where a segment is so long
 * that its chord would sag visibly below the arc between its ends, and never anywhere else; under
 * Mercator it adds none, so a segment is straight on the plane.
 *
 * The line is a screen-facing ribbon [width] wide: RenG projects every point on the CPU in `Double`,
 * camera-relative exactly as a [Geometry]'s vertices are, and extrudes it in its own vertex stage. It
 * tests depth like other map-regime content and writes none, so a [Model] or displaced terrain in front
 * of it hides it; where it passes behind the globe it is cut at the limb. It is never lit by RenG, but
 * its program is handed the frame's light to shade itself with.
 *
 * [fragmentSource] is a complete Shader Profile fragment shader (`#version 300 es` first) writing
 * premultiplied colour to its own `out vec4`. RenG inserts a preamble after the directive, as it does
 * for a [StickerShader], giving the program:
 *
 * - `in float rengLineT` -- how far along the whole line this fragment is, `0` at the first point and
 *   `1` at the last, as a fraction of the line's 3D length measured on a sphere of the WGS84 equatorial
 *   radius plus each point's declared altitude. It is independent of the camera and the projection, so
 *   a program discarding `rengLineT > progress` draws the line on at a steady rate.
 * - `in float rengLineS` -- across the line, `-1` on its right edge, `0` on its centre and `1` on its
 *   left edge, looking along increasing `rengLineT`.
 * - `in float rengLineWidthPixels` -- the line's on-screen width at this fragment, in output pixels.
 * - `float rengLineEdgeDistancePixels()` and `float rengLineCoverage()` -- the distance in pixels from
 *   the nearer edge, and a one-pixel coverage ramp from it, for a program that antialiases its edge.
 *   The geometry is exactly [width] wide; the ramp only ever takes coverage away inside it.
 * - `vec3 rengLineNormalView()` -- the normal of a round tube through the line at this fragment, in view
 *   space: towards the viewer at the centre, sideways at the edges.
 * - `rengLineLightDirectionView` (`vec3`, towards the light), `rengLineAmbient`, `rengLineDiffuse`,
 *   `bool rengLineHasLighting()` and `float rengLineShade()` (`ambient + diffuse * max(N.L, 0)`) -- the
 *   frame's [Lighting] as its models receive it, or ADR 0026's fixed light when the frame has none.
 * - `rengLineLengthMetres` (`float`) -- the length `rengLineT` is a fraction of.
 * - `rengLineEmissionPass` (`int`) -- `1` while an [emissive] line is redrawn into the bloom's emission
 *   image, `0` otherwise.
 *
 * `uResolution` and `uFrameIndex` are set as for a [Geometry] when the program declares them. Every
 * preamble name begins `rengLine`, as does anything RenG adds later, which is why that prefix is
 * refused for [uniforms] and [textures], as are the names reserved for RenG's own shader interface. A
 * source may not carry `#extension`; frame planning refuses one.
 *
 * [uniforms] and [textures] bind by name, in name order, exactly as a [Geometry]'s do, every texture
 * bit-exact data sampled nearest and clamped, at most fifteen.
 *
 * [emissive], [bloomReach], [blend] and [layer] mean what they mean on a [Geometry]; in the map order a
 * line sorts after the Geometries of its layer and before its Models.
 *
 * Not a `data class`, because a generated `toString` would print the shader source and because
 * [points] is copied rather than retained.
 */
@kotlinx.serialization.Serializable(with = Line3DSerializer::class)
public class Line3D(
    points: List<Vector3>,
    fragmentSource: String,
    width: LineWidth = LineWidth.Pixels(DEFAULT_LINE_WIDTH_PIXELS),
    altitudeMode: AltitudeMode = AltitudeMode.ABSOLUTE,
    join: LineJoin = LineJoin.MITER,
    cap: LineCap = LineCap.BUTT,
    uniforms: Map<String, ShaderValue> = emptyMap(),
    textures: Map<String, ResourceLocator> = emptyMap(),
    blend: BlendMode = BlendMode.OVER,
    emissive: Boolean = false,
    bloomReach: Float = 0f,
    layer: Int = 0,
) {
    private val pointSnapshot: ArrayList<Vector3>
    public val points: List<Vector3>
        get() = ArrayList(pointSnapshot)
    public val fragmentSource: String
    public val width: LineWidth

    /**
     * How [points]' altitudes are measured. `GROUND_RELATIVE` adds the displaced ground's elevation under
     * each point, as a [Placement]'s does, wherever the frame draws terrain, and means `ABSOLUTE` where
     * it draws none (ADR 0040).
     */
    public val altitudeMode: AltitudeMode
    public val join: LineJoin
    public val cap: LineCap
    public val uniforms: Map<String, ShaderValue>
    public val textures: Map<String, ResourceLocator>
    public val blend: BlendMode
    public val emissive: Boolean
    public val bloomReach: Float
    public val layer: Int

    init {
        require(points.size >= 2) { "a line needs at least two points" }
        require(points.size <= MAXIMUM_LINE_POINTS) { "a line may carry at most $MAXIMUM_LINE_POINTS points" }
        points.forEachIndexed { index, point ->
            require(point.x in -90.0..90.0) { "points[$index] latitude must be within the supported range" }
        }
        requireUnicodeScalars(fragmentSource, "fragmentSource", nonBlank = true)
        require(uniforms.keys.none(::isReservedLineShaderName)) {
            "a line uniform must not use a name reserved for RenG's own shader interface"
        }
        require(textures.keys.none(::isReservedLineShaderName)) {
            "a line texture must not use a name reserved for RenG's own shader interface"
        }
        require(textures.size <= MAXIMUM_CONSUMER_TEXTURES) {
            "a line may declare at most $MAXIMUM_CONSUMER_TEXTURES consumer textures"
        }
        require(requireFiniteFloat(bloomReach, "bloomReach") in 0f..1f) {
            "bloomReach must be between zero and one"
        }
        require(!(bloomReach == 0f && 1f / bloomReach < 0f)) { "bloomReach must not be negative zero" }

        this.pointSnapshot = ArrayList(points)
        this.fragmentSource = fragmentSource
        this.width = width
        this.altitudeMode = altitudeMode
        this.join = join
        this.cap = cap
        this.uniforms = uniforms.toMap()
        this.textures = textures.toMap()
        this.blend = blend
        this.emissive = emissive
        this.bloomReach = bloomReach
        this.layer = layer
    }

    /** RenG's own read of [points], without the public getter's copy. */
    internal fun pointsForCore(): List<Vector3> = pointSnapshot

    override fun equals(other: Any?): Boolean =
        other is Line3D &&
            pointSnapshot == other.pointSnapshot &&
            fragmentSource == other.fragmentSource &&
            width == other.width &&
            altitudeMode == other.altitudeMode &&
            join == other.join &&
            cap == other.cap &&
            uniforms == other.uniforms &&
            textures == other.textures &&
            blend == other.blend &&
            emissive == other.emissive &&
            bloomReach == other.bloomReach &&
            layer == other.layer

    override fun hashCode(): Int {
        var result = pointSnapshot.hashCode()
        result = 31 * result + fragmentSource.hashCode()
        result = 31 * result + width.hashCode()
        result = 31 * result + altitudeMode.hashCode()
        result = 31 * result + join.hashCode()
        result = 31 * result + cap.hashCode()
        result = 31 * result + uniforms.hashCode()
        result = 31 * result + textures.hashCode()
        result = 31 * result + blend.hashCode()
        result = 31 * result + emissive.hashCode()
        result = 31 * result + (if (bloomReach == 0f) 0f else bloomReach).hashCode()
        result = 31 * result + layer
        return result
    }

    override fun toString(): String =
        "Line3D(points=${pointSnapshot.size}, fragmentSource=<redacted>, width=$width, " +
            "altitudeMode=$altitudeMode, join=$join, cap=$cap, uniforms=<redacted>, textures=<redacted>, " +
            "blend=$blend, emissive=$emissive, bloomReach=$bloomReach, layer=$layer)"

    public companion object {
        /** The most points one line may carry before RenG's own globe subdivision. */
        public const val MAXIMUM_LINE_POINTS: Int = 16384
    }
}

/** How wide a [Line3D] is on screen (ADR 0099). */
@kotlinx.serialization.Serializable(with = LineWidthSerializer::class)
public sealed interface LineWidth {
    /** The same width everywhere on screen, in output pixels, whatever the distance. */
    public class Pixels(pixels: Double) : LineWidth {
        public val pixels: Double = canonicalDouble(pixels, "pixels")

        init {
            require(this.pixels > 0.0) { "pixels must be positive" }
        }

        override fun equals(other: Any?): Boolean = other is Pixels && pixels == other.pixels
        override fun hashCode(): Int = pixels.hashCode()
        override fun toString(): String = "LineWidth.Pixels($pixels)"
    }

    /**
     * A width on the ground, in metres at each point, so the line thins with distance as a real tube
     * would -- clamped on screen to at least [minimumPixels] and, when given, at most [maximumPixels].
     *
     * The minimum is what keeps a metre-scale route visible from orbit, where it would otherwise be far
     * thinner than a pixel. A metre is measured as the projection measures it at that point: uniformly
     * on a globe, and `1 / cos(latitude)` larger under Mercator, as a [Placement]'s altitude is.
     */
    public class Metres(
        metres: Double,
        minimumPixels: Double = DEFAULT_MINIMUM_LINE_PIXELS,
        maximumPixels: Double? = null,
    ) : LineWidth {
        public val metres: Double = canonicalDouble(metres, "metres")
        public val minimumPixels: Double = canonicalDouble(minimumPixels, "minimumPixels")
        public val maximumPixels: Double? = maximumPixels?.let { canonicalDouble(it, "maximumPixels") }

        init {
            require(this.metres > 0.0) { "metres must be positive" }
            require(this.minimumPixels > 0.0) { "minimumPixels must be positive" }
            require(this.maximumPixels == null || this.maximumPixels >= this.minimumPixels) {
                "maximumPixels must not be below minimumPixels"
            }
        }

        override fun equals(other: Any?): Boolean =
            other is Metres && metres == other.metres && minimumPixels == other.minimumPixels &&
                maximumPixels == other.maximumPixels

        override fun hashCode(): Int {
            var result = metres.hashCode()
            result = 31 * result + minimumPixels.hashCode()
            result = 31 * result + (maximumPixels?.hashCode() ?: 0)
            return result
        }

        override fun toString(): String = "LineWidth.Metres($metres, min=$minimumPixels, max=$maximumPixels)"
    }
}

/** How a [Line3D] turns a corner. */
@kotlinx.serialization.Serializable
public enum class LineJoin {
    /**
     * Mitred, while the mitre stays within [MITER_LIMIT] half-widths of the corner; a sharper corner is
     * bevelled instead, so a near-reversal never throws a spike across the screen.
     */
    @kotlinx.serialization.SerialName("MITER")
    MITER,

    /** Always bevelled: the outer corner is cut straight across. */
    @kotlinx.serialization.SerialName("BEVEL")
    BEVEL,
    ;

    public companion object {
        /** The longest mitre, as a multiple of the half-width, before [MITER] bevels. */
        public const val MITER_LIMIT: Double = 2.0
    }
}

/** How a [Line3D] ends at its first and last points. */
@kotlinx.serialization.Serializable
public enum class LineCap {
    /** Square across, exactly at the end point. */
    @kotlinx.serialization.SerialName("BUTT")
    BUTT,

    /** A half-disc of the line's width centred on the end point. */
    @kotlinx.serialization.SerialName("ROUND")
    ROUND,
}

internal const val DEFAULT_LINE_WIDTH_PIXELS: Double = 2.0
private const val DEFAULT_MINIMUM_LINE_PIXELS: Double = 1.0

/**
 * Whether [name] is RenG's rather than a consumer's in a [Line3D]: a documented interface name, or
 * anything under the `rengLine` prefix every preamble name uses (ADR 0099).
 */
private fun isReservedLineShaderName(name: String): Boolean =
    name in RESERVED_SHADER_NAMES || name.startsWith(LINE_RESERVED_NAME_PREFIX)
