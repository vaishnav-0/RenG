package com.rohittp.reng

import com.rohittp.reng.internal.canonicalDouble
import com.rohittp.reng.internal.canonicalFloat
import com.rohittp.reng.internal.freshListCopy
import com.rohittp.reng.internal.gl.BACKDROP_RESERVED_NAME_PREFIX
import com.rohittp.reng.internal.gl.GEOMETRY_RESERVED_NAME_PREFIX
import com.rohittp.reng.internal.gl.MAXIMUM_CONSUMER_TEXTURES
import com.rohittp.reng.internal.gl.MAXIMUM_STICKER_SHADER_TEXTURES
import com.rohittp.reng.internal.gl.RESERVED_SHADER_NAMES
import com.rohittp.reng.internal.gl.STICKER_RESERVED_NAME_PREFIX
import com.rohittp.reng.internal.requireFiniteFloat
import com.rohittp.reng.internal.requireUnicodeScalars

/**
 * What a frame paints behind everything else it draws: a repeating image, or a shader the consumer
 * writes (ADR 0068, ADR 0071).
 *
 * **It needs no horizon.** The backdrop is drawn first and full frame, so the ground covers it
 * wherever the ground draws, and wherever it does not -- above the horizon of a steep camera, or
 * anywhere in a frame with `drawBasemap = false` -- the backdrop is what remains. Nothing here
 * computes that boundary because nothing has to.
 *
 * Sealed rather than one type with a nullable shader: a backdrop is a pattern or a program, and
 * neither "both" nor "neither" means anything.
 */
@kotlinx.serialization.Serializable(with = BackdropSerializer::class)
public sealed interface Backdrop {

    /**
     * A repeating image, with no response to bearing or pitch and a hard edge where the ground
     * meets it.
     *
     * [tileSizeLogicalPixels] is how far the pattern repeats on screen, in logical pixels, rather
     * than a multiple of [image]'s own dimensions: choosing a pattern should not require knowing
     * its encoded size.
     */
    public data class Pattern(
        public val image: ResourceLocator,
        public val tileSizeLogicalPixels: Double = DEFAULT_BACKDROP_TILE_SIZE_LOGICAL_PIXELS,
    ) : Backdrop {
        init {
            val validated = canonicalDouble(tileSizeLogicalPixels, "tileSizeLogicalPixels")
            require(validated > 0.0) { "tileSizeLogicalPixels must be positive" }
        }
    }

    /**
     * A shader pair drawn over the same full-frame clip-space quad (ADR 0071).
     *
     * The vertex stage is the consumer's, and the one thing RenG binds into it is a `vec2`
     * clip-space position at `layout(location = 0)` -- by location, never by name. RenG also sets
     * `uResolution` (`vec2`, pixels) and `uFrameIndex` (`uint`) on whichever stage declares them,
     * and sets nothing else: a shader declaring neither still draws (ADR 0008).
     *
     * [uniforms] and [textures] bind by name, in name order, exactly as a [Geometry]'s do. Names
     * reserved for RenG's own interface are rejected, and so is anything beginning `rengBackdrop`:
     * that prefix is RenG's, and holding it back is what lets a later cycle add a uniform without
     * breaking a consumer who claimed the name first.
     *
     * Not a `data class`, because a generated `toString` would print the shader source.
     */
    public class Shader(
        public val shaderPair: ShaderPair,
        public val uniforms: Map<String, ShaderValue> = emptyMap(),
        public val textures: Map<String, ResourceLocator> = emptyMap(),
    ) : Backdrop {
        init {
            require(uniforms.keys.none(::isReservedBackdropShaderName)) {
                "a backdrop uniform must not use a name reserved for RenG's own shader interface"
            }
            require(textures.keys.none(::isReservedBackdropShaderName)) {
                "a backdrop texture must not use a name reserved for RenG's own shader interface"
            }
            require(textures.size <= MAXIMUM_CONSUMER_TEXTURES) {
                "a backdrop may declare at most $MAXIMUM_CONSUMER_TEXTURES consumer textures"
            }
        }

        override fun equals(other: Any?): Boolean =
            other is Shader &&
                shaderPair == other.shaderPair &&
                uniforms == other.uniforms &&
                textures == other.textures

        override fun hashCode(): Int {
            var result = shaderPair.hashCode()
            result = 31 * result + uniforms.hashCode()
            result = 31 * result + textures.hashCode()
            return result
        }

        override fun toString(): String =
            "Backdrop.Shader(shaderPair=<redacted>, uniforms=<redacted>, textures=<redacted>)"
    }
}

/** A 256 logical pixel repeat, which is one canonical tile side and a sane default for a pattern. */
private const val DEFAULT_BACKDROP_TILE_SIZE_LOGICAL_PIXELS: Double = 256.0

/**
 * Whether [name] is RenG's rather than a consumer's: one of the documented interface names, or
 * anything under the `rengBackdrop` prefix RenG's own backdrop uniforms already use (ADR 0071).
 */
private fun isReservedBackdropShaderName(name: String): Boolean =
    name in RESERVED_SHADER_NAMES || name.startsWith(BACKDROP_RESERVED_NAME_PREFIX)

/**
 * A screen-space bloom applied to this frame's emissive [Geometry]s.
 *
 * [intensity] scales the light added to the frame. [levelWeights] weights each emission-image mip
 * level, where index zero is full resolution and index `k` is the output size divided by `2^k`.
 * [insideSuppression] removes bloom from opaque emission interiors, and [whiteness] moves bloom
 * colour toward its brightest channel.
 *
 * [highPrecisionEmission] asks for a half-float emission image and downsample chain, so an emitter's
 * light can exceed one (ADR 0085). It is honoured only where the context can render to half-float
 * colour; elsewhere the frame draws with the eight-bit chain and reports
 * [DiagnosticCode.BLOOM_EMISSION_PRECISION_REDUCED].
 *
 * [reachLevel] and [reachGain] shape the far band a [Geometry.bloomReach] adds: every emitter with a
 * positive reach is drawn a second time, scaled by its reach, into a full-resolution reach image that
 * is downsampled through the same kernel and added into downsample level [reachLevel] at
 * [reachGain], so it adds light that only the levels at and below [reachLevel] carry. Over a uniform
 * field the far band's gain is `reachGain * intensity * sum(levelWeights[reachLevel..])` (1.7 for the
 * default weights at level 3, against 3.4 for the whole chain); it is not normalised. A [reachLevel]
 * beyond [levelWeights]' last index adds into the deepest level the frame computes; with a single
 * level weight there is no chain and no far band.
 */
@kotlinx.serialization.Serializable(with = BloomSerializer::class)
public class Bloom(
    intensity: Float = 1f,
    levelWeights: List<Float> = DEFAULT_LEVEL_WEIGHTS,
    insideSuppression: Float = 0f,
    whiteness: Float = 0f,
    highPrecisionEmission: Boolean = false,
    reachLevel: Int = DEFAULT_REACH_LEVEL,
    reachGain: Float = 1f,
) {
    public val intensity: Float
    private val levelWeightSnapshot: ArrayList<Float>
    public val insideSuppression: Float
    public val whiteness: Float
    public val highPrecisionEmission: Boolean
    public val reachLevel: Int
    public val reachGain: Float

    public val levelWeights: List<Float>
        get() = freshListCopy(levelWeightSnapshot)

    init {
        require(requireFiniteFloat(intensity, "intensity") >= 0f) {
            "intensity must be non-negative"
        }
        require(levelWeights.size in 1..8) {
            "levelWeights must contain between one and eight values"
        }
        levelWeights.forEachIndexed { index, weight ->
            require(requireFiniteFloat(weight, "levelWeights[$index]") >= 0f) {
                "levelWeights[$index] must be non-negative"
            }
        }
        require(insideSuppression in 0f..1f) { "insideSuppression must be between zero and one" }
        require(whiteness in 0f..1f) { "whiteness must be between zero and one" }
        require(reachLevel in 1..MAXIMUM_REACH_LEVEL) {
            "reachLevel must be between one and $MAXIMUM_REACH_LEVEL"
        }
        require(requireFiniteFloat(reachGain, "reachGain") >= 0f) { "reachGain must be non-negative" }

        this.intensity = canonicalFloat(intensity, "intensity")
        levelWeightSnapshot = ArrayList(
            levelWeights.mapIndexed { index, weight ->
                canonicalFloat(weight, "levelWeights[$index]")
            },
        )
        this.insideSuppression = canonicalFloat(insideSuppression, "insideSuppression")
        this.whiteness = canonicalFloat(whiteness, "whiteness")
        this.highPrecisionEmission = highPrecisionEmission
        this.reachLevel = reachLevel
        this.reachGain = canonicalFloat(reachGain, "reachGain")
    }

    override fun equals(other: Any?): Boolean =
        other is Bloom &&
            intensity == other.intensity &&
            levelWeightSnapshot == other.levelWeightSnapshot &&
            insideSuppression == other.insideSuppression &&
            whiteness == other.whiteness &&
            highPrecisionEmission == other.highPrecisionEmission &&
            reachLevel == other.reachLevel &&
            reachGain == other.reachGain

    override fun hashCode(): Int {
        var result = intensity.hashCode()
        result = 31 * result + levelWeightSnapshot.hashCode()
        result = 31 * result + insideSuppression.hashCode()
        result = 31 * result + whiteness.hashCode()
        result = 31 * result + highPrecisionEmission.hashCode()
        result = 31 * result + reachLevel
        result = 31 * result + reachGain.hashCode()
        return result
    }

    override fun toString(): String =
        "Bloom(intensity=$intensity, levelWeights=$levelWeightSnapshot, " +
            "insideSuppression=$insideSuppression, whiteness=$whiteness, " +
            "highPrecisionEmission=$highPrecisionEmission, reachLevel=$reachLevel, reachGain=$reachGain)"

    public companion object {
        public val DEFAULT_LEVEL_WEIGHTS: List<Float>
            get() = listOf(0f, 0.9f, 0.8f, 0.6f, 0.45f, 0.35f, 0.3f)

        /** The downsample level a [Geometry.bloomReach] far band is injected into by default. */
        public const val DEFAULT_REACH_LEVEL: Int = 3

        /** The deepest downsample level: [levelWeights] holds at most eight values. */
        public const val MAXIMUM_REACH_LEVEL: Int = 7
    }
}

@kotlinx.serialization.Serializable(with = StickerSerializer::class)
public data class Sticker(
    public val placement: Placement,
    public val image: ResourceLocator,
    public val opacity: Float = 1f,
    public val blend: BlendMode = BlendMode.OVER,
    /**
     * A fragment program this sticker is drawn with instead of RenG's own, or `null` for the plain
     * image (ADR 0087). Its placement, quad, blend and depth state are the plain sticker's either way;
     * only the colour each fragment writes is the consumer's.
     *
     * Declared last so the append-only data-class ABI gives it `component5` without moving any
     * existing component.
     */
    public val shader: StickerShader? = null,
    /**
     * Drop [image]'s resident bytes and texture as soon as no open Prepared Frame uses it, rather than
     * keeping them for reuse (ADR 0093). For an image drawn once, such as a video frame. Declared last
     * for the append-only ABI.
     */
    public val transient: Boolean = false,
    /**
     * Orders map-anchored drawn things across types (ADR 0096); lower draws first; ties keep
     * today's order — Geometry, then Model, then Sticker, each in its own list order. Ignored for a
     * screen-anchored Sticker, whose order is `position.z`. A Model writes depth, so a
     * later layer does not draw over a nearer model.
     *
     * Declared after [transient] for the append-only data-class ABI.
     */
    public val layer: Int = 0,
    /**
     * A frame from a consumer-owned external source, drawn instead of [image] when it is ready
     * (ADR 0095). [image] remains the required fallback and is prepared normally. A sticker with
     * both [shader] and [external] is drawn from [image] through [shader]; consumer fragment
     * programs do not sample external textures.
     *
     * Declared after [layer], and last, for the append-only data-class ABI.
     */
    public val external: ExternalFrame? = null,
) {
    init {
        require(requireFiniteFloat(opacity, "opacity") in 0f..1f) {
            "opacity must be between zero and one"
        }
        require(!(opacity == 0f && 1f / opacity < 0f)) {
            "opacity must not be negative zero"
        }
    }
}

/** A frame from a consumer's external source, drawn instead of fetching [Sticker.image]. */
@kotlinx.serialization.Serializable
public data class ExternalFrame(public val sourceId: String, public val frame: Long)

/** The GL texture target an [ExternalFrameLatch] is sampled through. */
public enum class ExternalTextureTarget {
    EXTERNAL_OES,
    TEXTURE_2D,
}

/** What a source returns for one draw: the GL texture to sample and its texture-coordinate transform. */
public class ExternalFrameLatch(
    public val target: ExternalTextureTarget,
    /** The name RenG created for [ExternalFrameSource.attach], or the source's own 2D texture. */
    public val textureName: Int,
    /** A 4x4 column-major matrix applied to `(u, v, 0, 1)`; the identity when no transform is needed. */
    public val transform: FloatArray,
) {
    init {
        require(transform.size == 16) { "an external frame transform must contain 16 elements" }
    }
}

/** Consumer-implemented; every call happens on RenG's GL thread with its context current. */
public interface ExternalFrameSource {
    /** Once, before the first latch: [textureName] is a fresh GL texture RenG created for this source. */
    public fun attach(textureName: Int): Unit

    /** Makes [frame] current and returns how to sample it, or `null` when it is not ready yet. */
    public fun latch(frame: Long): ExternalFrameLatch?

    /** The source is unregistered or the context is going away; release GL-side objects. */
    public fun detach(): Unit
}

/**
 * A consumer fragment program a [Sticker] is drawn with (ADR 0087).
 *
 * [fragmentSource] is a complete GLSL ES 3.00 fragment shader in the Shader Profile -- its first
 * directive line `#version 300 es`, its own `main`, and its own `out vec4` at location zero, which it
 * writes **premultiplied**. RenG inserts a fixed preamble on the line after the directive and changes
 * nothing else; the preamble declares a default `precision highp float`, and gives the program:
 *
 * - `vec4 rengStickerColour()` -- the sticker's image sample times its opacity, premultiplied: exactly
 *   what the plain sticker writes, for a PNG and an ETC2 image alike. A program whose `main` writes
 *   only this draws the same pixels as the sticker without a shader.
 * - `in vec2 rengStickerUv` -- the sticker's own texture coordinate, `(0, 0)` at the image's top-left
 *   texel and `(1, 1)` at its bottom-right.
 * - `vec2 rengStickerGroundUv()` -- where in [ground] the ground visible under this fragment lies: `u`
 *   from the west edge (0) to the east (1), `v` from the north edge (0) to the south (1), linear in
 *   Mercator exactly as a [Geometry]'s texture coordinate is. It is answered for the window pixel, not
 *   for the sticker, so a billboard, a sticker lying on the map and a screen-composited sticker all
 *   read the ground beneath them. Values outside `[0, 1]` are ground outside the rectangle; where the
 *   fragment's line of sight never meets the rectangle's plane -- above its horizon -- it is
 *   `vec2(-1.0)`. It answers for the **flat plane** at the rectangle's declared absolute altitudes:
 *   under terrain displacement it does not follow the draped ground, so a mask along a mountainous
 *   border shows parallax. Keep the value in `highp`; `mediump` is half precision on mobile GPUs and
 *   truncates it. Its resolution is one `Float` across the whole rectangle, so keep the rectangle
 *   tight around what the program reads: at zoom 18 a 40-degree rectangle is good to about a pixel
 *   and a 170-degree one to about five.
 * - `bool rengStickerHasGround()` -- whether this frame gives the program a rectangle at all: false
 *   with no [ground], under a globe camera, and when a Mercator camera cannot carry the rectangle
 *   (beyond its latitude limit or world-copy bounds; the sticker still draws and the frame reports
 *   [DiagnosticCode.STICKER_GROUND_UNAVAILABLE]). Where it is false, `rengStickerGroundUv()` is
 *   `vec2(-1.0)` everywhere. It is per frame, not per pixel: a pixel above the horizon of a frame that
 *   has ground still reads true. A mask can use it to tell "no ground this frame" from "this pixel is
 *   off the rectangle".
 *
 * Every preamble name begins `rengSticker`, and so does anything RenG adds later, which is why that
 * prefix is refused for [uniforms] and [textures], as are the names reserved for RenG's own shader
 * interface. A source may not carry `#extension`, because a directive must precede the preamble's
 * declarations; frame planning refuses one, naming `sticker.shader.fragmentSource`.
 *
 * [uniforms] and [textures] bind by name, in name order, exactly as a [Geometry]'s do, and every
 * texture uploads bit-exact as data, sampled nearest and clamped. The image holds unit zero, so the
 * textures take units one onwards and at most fourteen are allowed rather than a Geometry's fifteen.
 *
 * Not a `data class`, because a generated `toString` would print the shader source.
 */
@kotlinx.serialization.Serializable(with = StickerShaderSerializer::class)
public class StickerShader(
    public val fragmentSource: String,
    public val uniforms: Map<String, ShaderValue> = emptyMap(),
    public val textures: Map<String, ResourceLocator> = emptyMap(),
    public val ground: GroundRectangle? = null,
) {
    init {
        requireUnicodeScalars(fragmentSource, "fragmentSource", nonBlank = true)
        require(uniforms.keys.none(::isReservedStickerShaderName)) {
            "a sticker shader uniform must not use a name reserved for RenG's own shader interface"
        }
        require(textures.keys.none(::isReservedStickerShaderName)) {
            "a sticker shader texture must not use a name reserved for RenG's own shader interface"
        }
        require(textures.size <= MAXIMUM_STICKER_SHADER_TEXTURES) {
            "a sticker shader may declare at most $MAXIMUM_STICKER_SHADER_TEXTURES consumer textures"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is StickerShader &&
            fragmentSource == other.fragmentSource &&
            uniforms == other.uniforms &&
            textures == other.textures &&
            ground == other.ground

    override fun hashCode(): Int {
        var result = fragmentSource.hashCode()
        result = 31 * result + uniforms.hashCode()
        result = 31 * result + textures.hashCode()
        result = 31 * result + (ground?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "StickerShader(fragmentSource=<redacted>, uniforms=<redacted>, textures=<redacted>, ground=$ground)"
}

/**
 * A geographic rectangle on the ground, by a [Geometry]'s corner convention: [topLeft] and
 * [bottomRight] are `Vector3(latitude, unwrappedLongitude, altitudeMetres)`, the top-left strictly
 * north and west of the bottom-right, the span at most 360 degrees of longitude, and the northern
 * edge at [topLeft]'s altitude and the southern at [bottomRight]'s. Altitudes are absolute.
 */
@kotlinx.serialization.Serializable(with = GroundRectangleSerializer::class)
public data class GroundRectangle(
    public val topLeft: Vector3,
    public val bottomRight: Vector3,
) {
    init {
        require(topLeft.x in -90.0..90.0) { "topLeft latitude must be within the supported range" }
        require(bottomRight.x in -90.0..90.0) { "bottomRight latitude must be within the supported range" }
        require(topLeft.x > bottomRight.x) { "topLeft latitude must be north of bottomRight latitude" }
        require(topLeft.y < bottomRight.y) { "topLeft longitude must be west of bottomRight longitude" }
        require(bottomRight.y - topLeft.y <= 360.0) { "rectangle longitude span must not exceed 360 degrees" }
    }
}

/**
 * Whether [name] is RenG's rather than a consumer's in a [StickerShader]: a documented interface
 * name, or anything under the `rengSticker` prefix every name of the sticker preamble uses (ADR 0087).
 */
private fun isReservedStickerShaderName(name: String): Boolean =
    name in RESERVED_SHADER_NAMES || name.startsWith(STICKER_RESERVED_NAME_PREFIX)

@kotlinx.serialization.Serializable
public sealed interface AnimationSelector {
    @kotlinx.serialization.Serializable(with = AnimationSelectorNameSerializer::class)
    public data class Name(public val value: String) : AnimationSelector {
        init {
            requireUnicodeScalars(value, "animationName", nonBlank = true)
        }
    }

    @kotlinx.serialization.Serializable(with = AnimationSelectorIndexSerializer::class)
    public data class Index(public val value: Long) : AnimationSelector {
        init {
            require(value >= 0L) { "animation index must be non-negative" }
        }
    }
}

@kotlinx.serialization.Serializable(with = AnimationTrackSerializer::class)
public class AnimationTrack(animation: AnimationSelector, timeSeconds: Double) {
    public val animation: AnimationSelector
    public val timeSeconds: Double

    init {
        val validatedAnimation = animation
        val canonicalTimeSeconds = canonicalDouble(timeSeconds, "timeSeconds")
        require(canonicalTimeSeconds >= 0.0) { "timeSeconds must be non-negative" }

        this.animation = validatedAnimation
        this.timeSeconds = canonicalTimeSeconds
    }

    override fun equals(other: Any?): Boolean =
        other is AnimationTrack && animation == other.animation && timeSeconds == other.timeSeconds

    override fun hashCode(): Int = 31 * animation.hashCode() + timeSeconds.hashCode()
}

@kotlinx.serialization.Serializable(with = ModelSerializer::class)
public class Model(
    placement: Placement,
    glb: ResourceLocator,
    texture: ResourceLocator? = null,
    animationTracks: List<AnimationTrack> = emptyList(),
    opacity: Float = 1f,
    layer: Int = 0,
) {
    public val placement: Placement
    public val glb: ResourceLocator
    public val texture: ResourceLocator?
    private val animationTrackSnapshot: ArrayList<AnimationTrack>
    public val animationTracks: List<AnimationTrack>
        get() = freshListCopy(animationTrackSnapshot)
    public val opacity: Float
    /**
     * Orders map-anchored drawn things across types (ADR 0096); lower draws first; ties keep
     * today's order — Geometry, then Model, then Sticker, each in its own list order. Ignored for a
     * screen-anchored Sticker, whose order is `position.z`. A Model writes depth, so a later layer
     * does not draw over a nearer model.
     */
    public val layer: Int

    init {
        val validatedPlacement = placement
        val validatedGlb = glb
        val validatedTexture = texture
        val snapshot = ArrayList(animationTracks)
        require(requireFiniteFloat(opacity, "opacity") in 0f..1f) {
            "opacity must be between zero and one"
        }

        this.placement = validatedPlacement
        this.glb = validatedGlb
        this.texture = validatedTexture
        this.animationTrackSnapshot = snapshot
        this.opacity = canonicalFloat(opacity, "opacity")
        this.layer = layer
    }

    override fun equals(other: Any?): Boolean =
        other is Model &&
            placement == other.placement &&
            glb == other.glb &&
            texture == other.texture &&
            animationTrackSnapshot == other.animationTrackSnapshot &&
            opacity == other.opacity &&
            layer == other.layer

    override fun hashCode(): Int {
        var result = placement.hashCode()
        result = 31 * result + glb.hashCode()
        result = 31 * result + (texture?.hashCode() ?: 0)
        result = 31 * result + animationTrackSnapshot.hashCode()
        result = 31 * result + opacity.hashCode()
        result = 31 * result + layer
        return result
    }
}

internal fun Model.animationTracksForCore(): List<AnimationTrack> = animationTracks

@kotlinx.serialization.Serializable(with = ShaderPairSerializer::class)
public data class ShaderPair(
    public val vertexSource: String,
    public val fragmentSource: String,
) {
    init {
        requireUnicodeScalars(vertexSource, "vertexSource", nonBlank = true)
        requireUnicodeScalars(fragmentSource, "fragmentSource", nonBlank = true)
    }

    override fun toString(): String = "ShaderPair(<redacted>)"
}

/**
 * A value a consumer shader pair may bind by documented uniform name (see [Geometry.uniforms]).
 *
 * Every finite-numeric variant follows the same canonicalization discipline `Vector3` establishes in
 * `CONTEXT.md`: non-finite components are rejected at construction, and `-0.0f`/`0.0f` compare and hash
 * identically. [Scalar], [Vec2], [Vec3], and [Vec4] stay `data class`es — so `copy` and `componentN` work
 * as a consumer expects — but hand-write `equals`/`hashCode` rather than accepting the generated ones:
 * Kotlin's data-class codegen compares `Float` properties with `Float.compare` (matching boxed
 * `Float.equals`, which treats `-0.0f` and `0.0f` as unequal so that hash codes stay consistent with a
 * naive implementation), not with the `==` operator's IEEE-754 semantics. Writing `x == other.x` by hand
 * over statically-typed `Float` uses the IEEE-754 comparison instead, so `-0.0f` and `0.0f` compare equal;
 * `hashCode` then has to normalize the sign of zero itself to stay consistent. [Integer] has no
 * floating-point component and needs neither. [Mat4] is a plain `class` rather than a `data class`
 * specifically so its backing array can be copied defensively and its elements canonicalized at
 * construction; a `data class` over a `FloatArray` would compare by reference.
 */
@kotlinx.serialization.Serializable
public sealed interface ShaderValue {
    @kotlinx.serialization.Serializable(with = ShaderValueScalarSerializer::class)
    public data class Scalar(public val value: Float) : ShaderValue {
        init {
            requireFiniteFloat(value, "value")
        }

        override fun equals(other: Any?): Boolean = other is Scalar && value == other.value

        override fun hashCode(): Int = zeroCanonicalizedHash(value)
    }

    @kotlinx.serialization.Serializable(with = ShaderValueVec2Serializer::class)
    public data class Vec2(public val x: Float, public val y: Float) : ShaderValue {
        init {
            requireFiniteFloat(x, "x")
            requireFiniteFloat(y, "y")
        }

        override fun equals(other: Any?): Boolean = other is Vec2 && x == other.x && y == other.y

        override fun hashCode(): Int = 31 * zeroCanonicalizedHash(x) + zeroCanonicalizedHash(y)
    }

    @kotlinx.serialization.Serializable(with = ShaderValueVec3Serializer::class)
    public data class Vec3(public val x: Float, public val y: Float, public val z: Float) : ShaderValue {
        init {
            requireFiniteFloat(x, "x")
            requireFiniteFloat(y, "y")
            requireFiniteFloat(z, "z")
        }

        override fun equals(other: Any?): Boolean =
            other is Vec3 && x == other.x && y == other.y && z == other.z

        override fun hashCode(): Int {
            var result = zeroCanonicalizedHash(x)
            result = 31 * result + zeroCanonicalizedHash(y)
            result = 31 * result + zeroCanonicalizedHash(z)
            return result
        }
    }

    @kotlinx.serialization.Serializable(with = ShaderValueVec4Serializer::class)
    public data class Vec4(
        public val x: Float,
        public val y: Float,
        public val z: Float,
        public val w: Float,
    ) : ShaderValue {
        init {
            requireFiniteFloat(x, "x")
            requireFiniteFloat(y, "y")
            requireFiniteFloat(z, "z")
            requireFiniteFloat(w, "w")
        }

        override fun equals(other: Any?): Boolean =
            other is Vec4 && x == other.x && y == other.y && z == other.z && w == other.w

        override fun hashCode(): Int {
            var result = zeroCanonicalizedHash(x)
            result = 31 * result + zeroCanonicalizedHash(y)
            result = 31 * result + zeroCanonicalizedHash(z)
            result = 31 * result + zeroCanonicalizedHash(w)
            return result
        }
    }

    @kotlinx.serialization.Serializable(with = ShaderValueIntegerSerializer::class)
    public data class Integer(public val value: Int) : ShaderValue

    @kotlinx.serialization.Serializable(with = ShaderValueMat4Serializer::class)
    public class Mat4(elements: FloatArray) : ShaderValue {
        private val elementSnapshot: FloatArray

        init {
            require(elements.size == MAT4_ELEMENT_COUNT) {
                "Mat4 requires exactly $MAT4_ELEMENT_COUNT elements"
            }
            elementSnapshot = FloatArray(MAT4_ELEMENT_COUNT) { index ->
                canonicalFloat(elements[index], "elements[$index]")
            }
        }

        override fun equals(other: Any?): Boolean =
            other is Mat4 && elementSnapshot.contentEquals(other.elementSnapshot)

        override fun hashCode(): Int = elementSnapshot.contentHashCode()

        override fun toString(): String = "ShaderValue.Mat4(<redacted>)"

        /**
         * A fresh defensive copy of the canonicalized 16 elements, for internal use only (the GL uniform
         * binder). Not part of the public API: a
         * consumer has no supported way to read a [Mat4] back out.
         */
        internal fun elementsForCore(): FloatArray = elementSnapshot.copyOf()
    }
}

// Float.hashCode() (java.lang.Float.floatToIntBits under the hood on JVM, equivalently bit-based on
// every other target) gives -0.0f and 0.0f different results, even though the `==` operator above
// treats them as equal. Normalizing the sign of zero before hashing keeps equals()/hashCode() consistent
// without needing to canonicalize a ShaderValue's stored value itself.
private fun zeroCanonicalizedHash(value: Float): Int = (if (value == 0.0f) 0.0f else value).hashCode()

private const val MAT4_ELEMENT_COUNT = 16

@kotlinx.serialization.Serializable(with = GeometrySerializer::class)
public data class Geometry(
    public val topLeft: Vector3,
    public val bottomRight: Vector3,
    public val shaderPair: ShaderPair,
    /**
     * Consumer uniform values, bound by name at draw time to whichever of `shaderPair`'s programs
     * declares that name (ADR 0008: undeclared names are silently never bound, never an error).
     * A name matching one of RenG's documented shader-interface names (see
     * `internal.gl.RESERVED_SHADER_NAMES`) is rejected at construction, loudly, rather than being
     * silently overwritten by RenG's own binding at draw time.
     *
     * **No-mutation-after-construction contract.** This property stores the caller's own `Map`
     * reference directly, with no defensive copy — a forced consequence of keeping [Geometry] a
     * `data class` so `copy()` and structural `equals` keep working the way every other RenG value
     * type's does. `FramePlanningCore.plan()` reads this map exactly once, synchronously, and
     * serializes it into the plan's immutable canonical bytes, so that reader can never observe a
     * mutation. `internal.gl.drawGeometry` (Cycle F-1 Task 7) is a second, later reader of the same
     * object — but by the time it runs, at draw time, `com.rohittp.reng.RenGPreparedFrame` (Task 9b)
     * has already taken its own `.toMap()` snapshot at `prepare()` time, so a caller mutating this
     * `Map` between `prepare()` and a later `draw()` on that same frame cannot change what draws or
     * diverge from what the frame's recorded identity already hashed. A caller should still treat a
     * `Map` passed here as immutable from the moment it is passed — RenG's own protection is a
     * defence for its internal correctness, not a licence to keep mutating a map handed to it.
     */
    public val uniforms: Map<String, ShaderValue> = emptyMap(),
    /**
     * Consumer texture bindings, by sampler name declared in `shaderPair`. Bulk data — a boundary
     * mask, a signed-distance field, values packed across RGBA channels — travels this way rather
     * than as a [ShaderValue], since GLSL has no array-valued uniform of usable size for it. Every
     * texture bound through this map that [imageTextures] does not name uploads bit-exact, never
     * premultiplied — see
     * `internal.gl.TextureContent.DATA` — because a consumer data payload is not decorative pixel
     * colour and a multiply would silently corrupt it, exactly as `CONTEXT.md` documents for
     * terrain samples.
     *
     * Capped at `internal.gl.MAXIMUM_CONSUMER_TEXTURES`: GLES 3.0 guarantees only sixteen fragment
     * texture image units, and RenG's own draw of a geometry keeps headroom in that budget rather
     * than exactly saturating it. A name colliding with a documented reserved shader name, or a map
     * larger than the budget, is rejected at construction rather than silently dropped or wrapped at
     * bind time. See [uniforms]'s KDoc for the identical no-mutation-after-construction contract,
     * which applies here too.
     */
    public val textures: Map<String, ResourceLocator> = emptyMap(),
    /**
     * How this geometry's corner altitudes are measured.
     *
     * **A [Geometry] carries no [Placement]** — `CONTEXT.md` says so, and it is why the mode has to
     * reach it on a field of its own rather than through one. **One mode governs both corners**: the
     * glossary already makes the northern edge [topLeft]'s `z`, the southern edge [bottomRight]'s,
     * and altitude interpolate north-to-south between them, so a rectangle with one corner pinned to
     * the ellipsoid and the other riding a ridge is a shape nobody asked for. Under
     * [AltitudeMode.GROUND_RELATIVE] that interpolated altitude becomes an offset above a surface
     * sampled at every subdivided vertex rather than only at the two corners — the difference
     * between a quad draped over a ridge and one cutting through it.
     *
     * **Appended after [textures], so no earlier `componentN` moved.** [Geometry] is a
     * `data class`, so a field inserted between [bottomRight] and [shaderPair] — where it would read
     * best — would renumber `component3` through `component5` and break every consumer that
     * destructures one. It takes `component6` instead, and the canonical encoder takes the next free
     * tag for the same reason (ADR 0018).
     */
    public val altitudeMode: AltitudeMode = AltitudeMode.ABSOLUTE,
    /**
     * Whether this Geometry contributes light to the frame's emission image.
     *
     * An emissive Geometry is drawn normally and drawn again into the frame's emission image when
     * the frame has a [Bloom]; it has no effect when [FramePlan.bloom] is `null`.
     *
     * Declared last so the append-only data-class ABI gives it `component7` without moving any
     * existing component.
     */
    public val emissive: Boolean = false,
    /**
     * How this Geometry composites with the colour already in the frame.
     *
     * Declared last so the append-only data-class ABI gives it `component8` without moving any
     * existing component.
     */
    public val blend: BlendMode = BlendMode.OVER,
    /**
     * How much of a wide-only far band this Geometry adds to the frame's [Bloom], between zero and
     * one (ADR 0085).
     *
     * A positive reach draws an [emissive] Geometry a second time, scaled by its reach, into a
     * full-resolution reach image whose downsample is added into the bloom's level
     * [Bloom.reachLevel] at [Bloom.reachGain]; the ordinary emission redraw is unchanged, so zero (the
     * default) adds nothing and draws nothing. It has no effect on a Geometry that is not [emissive]
     * or in a frame without a [Bloom]. The second draw is exactly the emission redraw's --
     * `rengGeometryEmissionPass` at one, the output resolution, the same depth test -- so a shader
     * needs no change for it.
     *
     * Declared last so the append-only data-class ABI gives it `component9` without moving any
     * existing component.
     */
    public val bloomReach: Float = 0f,
    /**
     * Orders map-anchored drawn things across types (ADR 0096); lower draws first; ties keep
     * today's order — Geometry, then Model, then Sticker, each in its own list order. Ignored for a
     * screen-anchored Sticker, whose order is `position.z`. A Model writes depth, so a later layer
     * does not draw over a nearer model.
     *
     * Declared last for the append-only data-class ABI.
     */
    public val layer: Int = 0,
    /**
     * The names in [textures] that are pictures rather than data (ADR 0115): each is premultiplied at
     * upload, as a [Sticker]'s image is, and sampled trilinearly through a mip chain RenG generates,
     * so a shader reading it sees premultiplied colour and a minified picture does not alias.
     *
     * Every other name keeps the bit-exact, nearest-sampled data upload [textures] describes, which is
     * what a mask, a distance field or a packed payload needs. Each name here must also be a key of
     * [textures]. A locator named by both kinds in one frame is uploaded once per kind.
     *
     * Declared last for the append-only data-class ABI.
     */
    public val imageTextures: Set<String> = emptySet(),
) {
    init {
        require(requireFiniteFloat(bloomReach, "bloomReach") in 0f..1f) {
            "bloomReach must be between zero and one"
        }
        require(!(bloomReach == 0f && 1f / bloomReach < 0f)) {
            "bloomReach must not be negative zero"
        }
        require(topLeft.x in -90.0..90.0) { "topLeft latitude must be within the supported range" }
        require(bottomRight.x in -90.0..90.0) { "bottomRight latitude must be within the supported range" }
        require(topLeft.x > bottomRight.x) { "topLeft latitude must be north of bottomRight latitude" }
        require(topLeft.y < bottomRight.y) { "topLeft longitude must be west of bottomRight longitude" }
        require(bottomRight.y - topLeft.y <= 360.0) { "geometry longitude span must not exceed 360 degrees" }
        require(uniforms.keys.none(::isReservedGeometryShaderName)) {
            "a geometry uniform must not use a name reserved for RenG's own documented shader interface"
        }
        require(textures.keys.none(::isReservedGeometryShaderName)) {
            "a geometry texture must not use a name reserved for RenG's own documented shader interface"
        }
        require(textures.size <= MAXIMUM_CONSUMER_TEXTURES) {
            "a geometry may declare at most $MAXIMUM_CONSUMER_TEXTURES consumer textures"
        }
        require(textures.keys.containsAll(imageTextures)) {
            "every geometry image texture must name one of its textures"
        }
    }

    override fun toString(): String =
            "Geometry(topLeft=$topLeft, bottomRight=$bottomRight, shaderPair=<redacted>, " +
            "uniforms=<redacted>, textures=<redacted>, altitudeMode=$altitudeMode, emissive=$emissive, " +
            "blend=$blend, bloomReach=$bloomReach, layer=$layer, imageTextures=<redacted>)"
}

private fun isReservedGeometryShaderName(name: String): Boolean =
    name in RESERVED_SHADER_NAMES || name.startsWith(GEOMETRY_RESERVED_NAME_PREFIX)
