package com.rohittp.reng

import com.rohittp.reng.internal.canonicalDouble
import com.rohittp.reng.internal.canonicalFloat
import kotlin.math.sqrt

/**
 * The light one frame is drawn under (ADR 0097): where it comes from, how strong it is, and three
 * shaping terms for a globe -- a soft terminator, limb darkening and a rim.
 *
 * **A frame without one is drawn exactly as before.** `FramePlan.lighting = null` keeps the ground
 * unlit, keeps models under ADR 0026's fixed light and keeps `RendererConfiguration.terrainShading`
 * on its own relief path, by running the very programs that drew those frames. A frame with one
 * lights the ground and every model by it instead.
 *
 * ## The formula
 *
 * For a ground fragment with unit normal `N`, unit direction to the eye `V` and unit direction to the
 * light `L`:
 *
 * ```
 * d     = clamp((N.L + terminatorSoftness) / (1 + terminatorSoftness), 0, 1)
 * limb  = mix(1 - limbDarkening.strength, 1, pow(max(N.V, 0), limbDarkening.exponent))
 * rim   = rim.colour * rim.strength * pow(1 - max(N.V, 0), rim.exponent) * alpha
 * lit   = min(colour.rgb * (ambient + diffuse * d) * limb + rim + spec, alpha)
 * drawn = mix(colour.rgb, lit, weight)
 * ```
 *
 * `spec` is zero unless the frame names a water mask and this lighting carries a [specular] term;
 * then it is the glint over water, `spec = specular.strength * pow(max(R.V, 0), specular.shininess)
 * * mask * alpha` with `R = reflect(-L, N)`, and zero wherever `N.L <= 0` (ADR 0098).
 *
 * `colour` is the basemap texel, premultiplied, so the clamp against its own `alpha` keeps the result
 * a valid premultiplied colour. `weight` is `1` unless [fadeZooms] fades it. `N` is the sphere's
 * normal on a globe and the map's up on a flat frame; with `RendererConfiguration.terrainShading` on,
 * the diffuse term uses the terrain's own normal while limb darkening and the rim keep the
 * geometric one, because they describe the silhouette rather than the relief. `V` is taken per
 * fragment from the real eye position, so a flat frame and a globe frame of the same camera light a
 * patch alike where curvature is negligible.
 *
 * A model is lit by [anchor], [ambient], [diffuse] and [terminatorSoftness] alone: limb darkening,
 * the rim and the fade describe the ground's silhouette and do not apply to it.
 *
 * @property anchor Where the light is: fixed to the camera, or to the world as a sun.
 * @property ambient The fraction of a surface's own colour that reaches the frame with no light on
 *   it. Non-negative; ADR 0026's value, `0.35`, by default.
 * @property diffuse The fraction the directional term adds at full incidence. Non-negative; ADR
 *   0026's value, `0.65`, by default, so `ambient + diffuse` is one and a fully lit surface keeps
 *   its own colour.
 * @property terminatorSoftness How far past the geometric terminator the light wraps, `w >= 0`.
 *   `0` is plain Lambert; larger values soften the day/night edge.
 * @property limbDarkening Darkens a globe towards its silhouette, or `null` for none.
 * @property rim Adds a thin coloured glow at a globe's silhouette, or `null` for none.
 * @property fadeZooms The zoom range over which the lighting fades out, or `null` for never. At
 *   `start` and below the frame is fully lit; at `end` and above it is drawn unlit, exactly as a
 *   frame without lighting; between, the ground mixes linearly between the two. Models keep the
 *   light at every zoom. A range with `start == end` switches at that zoom. The fade fades
 *   [specular] with the rest of the ground's light.
 * @property specular A glint on water, or `null` for none (ADR 0098). It reads the frame's water mask
 *   ([BasemapSelection.waterMask]) and contributes nothing on a frame without one: land never glints.
 */
@kotlinx.serialization.Serializable(with = LightingSerializer::class)
public class Lighting(
    anchor: LightAnchor,
    ambient: Float = DEFAULT_AMBIENT,
    diffuse: Float = DEFAULT_DIFFUSE,
    terminatorSoftness: Float = 0f,
    limbDarkening: LimbDarkening? = null,
    rim: Rim? = null,
    fadeZooms: ClosedRange<Double>? = null,
    specular: Specular? = null,
) {
    public val anchor: LightAnchor
    public val ambient: Float
    public val diffuse: Float
    public val terminatorSoftness: Float
    public val limbDarkening: LimbDarkening?
    public val rim: Rim?
    public val fadeZooms: ClosedRange<Double>?
    public val specular: Specular?

    init {
        val validatedAmbient = canonicalFloat(ambient, "ambient")
        require(validatedAmbient >= 0f) { "ambient must be non-negative" }
        val validatedDiffuse = canonicalFloat(diffuse, "diffuse")
        require(validatedDiffuse >= 0f) { "diffuse must be non-negative" }
        val validatedSoftness = canonicalFloat(terminatorSoftness, "terminatorSoftness")
        require(validatedSoftness >= 0f) { "terminatorSoftness must be non-negative" }
        val validatedFade = fadeZooms?.let { range ->
            val start = canonicalDouble(range.start, "fadeZooms.start")
            val end = canonicalDouble(range.endInclusive, "fadeZooms.endInclusive")
            require(start <= end) { "fadeZooms must not end before it starts" }
            start..end
        }

        this.anchor = anchor
        this.ambient = validatedAmbient
        this.diffuse = validatedDiffuse
        this.terminatorSoftness = validatedSoftness
        this.limbDarkening = limbDarkening
        this.rim = rim
        this.fadeZooms = validatedFade
        this.specular = specular
    }

    override fun equals(other: Any?): Boolean =
        other is Lighting &&
            anchor == other.anchor &&
            ambient == other.ambient &&
            diffuse == other.diffuse &&
            terminatorSoftness == other.terminatorSoftness &&
            limbDarkening == other.limbDarkening &&
            rim == other.rim &&
            fadeZooms == other.fadeZooms &&
            specular == other.specular

    override fun hashCode(): Int {
        var result = anchor.hashCode()
        result = 31 * result + ambient.hashCode()
        result = 31 * result + diffuse.hashCode()
        result = 31 * result + terminatorSoftness.hashCode()
        result = 31 * result + limbDarkening.hashCode()
        result = 31 * result + rim.hashCode()
        result = 31 * result + fadeZooms.hashCode()
        result = 31 * result + specular.hashCode()
        return result
    }

    override fun toString(): String =
        "Lighting(anchor=$anchor, ambient=$ambient, diffuse=$diffuse, " +
            "terminatorSoftness=$terminatorSoftness, limbDarkening=$limbDarkening, rim=$rim, " +
            "fadeZooms=$fadeZooms, specular=$specular)"

    public companion object {
        /** ADR 0026's ambient term, so a default [Lighting] keeps a model's balance of light. */
        public const val DEFAULT_AMBIENT: Float = 0.35f

        /** ADR 0026's diffuse term; with [DEFAULT_AMBIENT] it sums to one. */
        public const val DEFAULT_DIFFUSE: Float = 0.65f
    }
}

/**
 * Where a [Lighting]'s light is anchored.
 *
 * Sealed: the light moves with the camera or it stays with the world, and those are the two
 * readings a frame can ask for.
 */
@kotlinx.serialization.Serializable(with = LightAnchorSerializer::class)
public sealed interface LightAnchor {

    /**
     * A light fixed to the camera: [direction] points **toward** the light in view space, `x` to the
     * right of the screen, `y` up it and `z` out of it toward the viewer.
     *
     * The light keeps its place on screen however the camera moves, so a globe keeps its lit limb on
     * the same side of the frame -- the studio look. `(0.55, 0.68, -0.45)` lights a globe from the
     * upper right and slightly behind it, so the far limb glows and the opposite one darkens.
     *
     * [direction] need not be unit length; it is normalised when the frame is drawn. It must not be
     * the zero vector.
     */
    public class Camera(direction: Vector3) : LightAnchor {
        public val direction: Vector3

        init {
            val length = sqrt(
                direction.x * direction.x + direction.y * direction.y + direction.z * direction.z,
            )
            require(length > 0.0 && length.isFinite()) { "a light direction must be a non-zero finite vector" }
            this.direction = direction
        }

        override fun equals(other: Any?): Boolean = other is Camera && direction == other.direction

        override fun hashCode(): Int = direction.hashCode()

        override fun toString(): String = "LightAnchor.Camera(direction=$direction)"
    }

    /**
     * A light fixed to the world: a sun directly overhead at ([subsolarLatitude],
     * [subsolarLongitude]), in degrees, infinitely far away.
     *
     * On a globe the hemisphere centred on that point is lit and the rest falls to the ambient
     * term, with a day/night terminator between. On a flat frame the light keeps the direction it
     * has at the camera's own ground anchor.
     */
    public class Sun(subsolarLatitude: Double, subsolarLongitude: Double) : LightAnchor {
        public val subsolarLatitude: Double
        public val subsolarLongitude: Double

        init {
            val latitude = canonicalDouble(subsolarLatitude, "subsolarLatitude")
            require(latitude in -90.0..90.0) { "subsolarLatitude must be between -90 and 90 degrees" }
            this.subsolarLatitude = latitude
            this.subsolarLongitude = canonicalDouble(subsolarLongitude, "subsolarLongitude")
        }

        override fun equals(other: Any?): Boolean =
            other is Sun &&
                subsolarLatitude == other.subsolarLatitude &&
                subsolarLongitude == other.subsolarLongitude

        override fun hashCode(): Int = 31 * subsolarLatitude.hashCode() + subsolarLongitude.hashCode()

        override fun toString(): String =
            "LightAnchor.Sun(subsolarLatitude=$subsolarLatitude, subsolarLongitude=$subsolarLongitude)"
    }
}

/**
 * Darkens a surface as it turns away from the viewer:
 * `factor = mix(1 - strength, 1, pow(max(N.V, 0), exponent))`.
 *
 * @property strength How dark the silhouette gets, from `0` (no darkening) to `1` (black at the
 *   silhouette).
 * @property exponent How quickly the darkening gives way toward the centre; positive. `1` is
 *   linear in `N.V`; smaller values keep more of the disc bright.
 */
@kotlinx.serialization.Serializable(with = LimbDarkeningSerializer::class)
public class LimbDarkening(strength: Float, exponent: Float = 1f) {
    public val strength: Float
    public val exponent: Float

    init {
        val validatedStrength = canonicalFloat(strength, "strength")
        require(validatedStrength in 0f..1f) { "strength must be between zero and one" }
        val validatedExponent = canonicalFloat(exponent, "exponent")
        require(validatedExponent > 0f) { "exponent must be positive" }
        this.strength = validatedStrength
        this.exponent = validatedExponent
    }

    override fun equals(other: Any?): Boolean =
        other is LimbDarkening && strength == other.strength && exponent == other.exponent

    override fun hashCode(): Int = 31 * strength.hashCode() + exponent.hashCode()

    override fun toString(): String = "LimbDarkening(strength=$strength, exponent=$exponent)"
}

/**
 * A thin glow added at a silhouette: `colour * strength * pow(1 - max(N.V, 0), exponent)`, scaled
 * by the surface's own alpha so it never paints where the ground is transparent.
 *
 * @property red The glow's red channel, straight (not premultiplied), from `0` to `1`.
 * @property green The glow's green channel, from `0` to `1`.
 * @property blue The glow's blue channel, from `0` to `1`.
 * @property strength How much of the colour is added at the very silhouette; non-negative.
 * @property exponent How tightly the glow hugs the silhouette; positive. Larger is thinner.
 */
@kotlinx.serialization.Serializable(with = RimSerializer::class)
public class Rim(
    red: Float,
    green: Float,
    blue: Float,
    strength: Float = 1f,
    exponent: Float = 4f,
) {
    public val red: Float
    public val green: Float
    public val blue: Float
    public val strength: Float
    public val exponent: Float

    init {
        val validatedRed = canonicalFloat(red, "red")
        val validatedGreen = canonicalFloat(green, "green")
        val validatedBlue = canonicalFloat(blue, "blue")
        require(validatedRed in 0f..1f && validatedGreen in 0f..1f && validatedBlue in 0f..1f) {
            "rim colour channels must be between zero and one"
        }
        val validatedStrength = canonicalFloat(strength, "strength")
        require(validatedStrength >= 0f) { "strength must be non-negative" }
        val validatedExponent = canonicalFloat(exponent, "exponent")
        require(validatedExponent > 0f) { "exponent must be positive" }
        this.red = validatedRed
        this.green = validatedGreen
        this.blue = validatedBlue
        this.strength = validatedStrength
        this.exponent = validatedExponent
    }

    override fun equals(other: Any?): Boolean =
        other is Rim &&
            red == other.red &&
            green == other.green &&
            blue == other.blue &&
            strength == other.strength &&
            exponent == other.exponent

    override fun hashCode(): Int {
        var result = red.hashCode()
        result = 31 * result + green.hashCode()
        result = 31 * result + blue.hashCode()
        result = 31 * result + strength.hashCode()
        result = 31 * result + exponent.hashCode()
        return result
    }

    override fun toString(): String =
        "Rim(red=$red, green=$green, blue=$blue, strength=$strength, exponent=$exponent)"
}

/**
 * A specular glint on water (ADR 0098): `strength * pow(max(R.V, 0), shininess)`, Phong's term with
 * `R = reflect(-L, N)` the light mirrored about the ground's geometric normal (the sphere's on a
 * globe, the map's up on a flat frame) and `V` the direction to the eye, scaled by the water mask and
 * by the ground's own alpha, and added to the lit colour before its clamp.
 *
 * It is white light added, so a strong glint saturates toward white, as a sun on the sea does. It is
 * zero wherever the surface faces away from the light (`N.L <= 0`), so the night side of a sunlit
 * globe never glints, and zero on land, because land has no mask.
 *
 * With [WaterTreatment.waves] (ADR 0113), `N` is the rippled water's normal and `shininess` is widened
 * by the slope variance its waves average away at the pixel's scale.
 *
 * @property strength How bright the glint is at its peak; non-negative. `0` adds nothing.
 * @property shininess How tight the glint is; positive. Larger is a smaller, sharper highlight.
 * @property direction Where the glint's own light is, fixed to the camera exactly as
 *   [LightAnchor.Camera.direction] is (view space, `z` toward the viewer, normalised when drawn), or
 *   `null` (the default) for the frame's light (ADR 0113). The diffuse light keeps the frame's
 *   [Lighting.anchor] either way, so a studio key light may sit at the upper right while the sea
 *   mirrors a light nearer the lens. It must not be the zero vector.
 */
@kotlinx.serialization.Serializable(with = SpecularSerializer::class)
public class Specular(strength: Float, shininess: Float = DEFAULT_SHININESS, direction: Vector3? = null) {
    public val strength: Float
    public val shininess: Float
    public val direction: Vector3?

    init {
        val validatedStrength = canonicalFloat(strength, "strength")
        require(validatedStrength >= 0f) { "strength must be non-negative" }
        val validatedShininess = canonicalFloat(shininess, "shininess")
        require(validatedShininess > 0f) { "shininess must be positive" }
        if (direction != null) {
            val length = sqrt(
                direction.x * direction.x + direction.y * direction.y + direction.z * direction.z,
            )
            require(length > 0.0 && length.isFinite()) { "a glint direction must be a non-zero finite vector" }
        }
        this.strength = validatedStrength
        this.shininess = validatedShininess
        this.direction = direction
    }

    override fun equals(other: Any?): Boolean =
        other is Specular && strength == other.strength && shininess == other.shininess &&
            direction == other.direction

    override fun hashCode(): Int =
        31 * strength.hashCode() + shininess.hashCode() + 961 * (direction?.hashCode() ?: 0)

    override fun toString(): String = "Specular(strength=$strength, shininess=$shininess, direction=$direction)"

    public companion object {
        /** A glint a few degrees across on a globe: tight enough to read as the sun, not as a haze. */
        public const val DEFAULT_SHININESS: Float = 32f
    }
}
