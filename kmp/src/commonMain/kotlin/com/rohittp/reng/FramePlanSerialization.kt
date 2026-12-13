package com.rohittp.reng

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Frame Plan serialization (ADR 0042), in one file, by way of private surrogates.
 *
 * **Every serializer here decodes by calling the real public constructor.** That is the whole
 * design, and it is not a stylistic preference: RenG's public value types validate in `init` --
 * [Vector3] canonicalises and rejects NaN, [Camera] bounds zoom, bearing and pitch, [AnimationTrack]
 * refuses negative time, [Placement] refuses a ground-relative altitude on a screen-anchored
 * position, [Geometry] refuses a uniform named after one of RenG's own shader-interface names. A
 * deserializer that assigned fields directly would mint values the constructor forbids, and those
 * values would then flow into planning and GL having never been checked. Routing through the
 * constructor makes a decoded Frame Plan **exactly as validated as a constructed one**: a malformed
 * document fails with RenG's own `require` message, at the point of decoding, rather than becoming a
 * quietly illegal object.
 *
 * The shape is forced as well as chosen. Six of these classes take primary-constructor *parameters*
 * that are not properties -- [FramePlan] does it to keep private `ArrayList` snapshots and hand out
 * fresh copies on every read -- and the serialization plugin serializes constructor *properties*, so
 * a bare `@Serializable` on them does not compile in the first place.
 *
 * **Every surrogate property carries an explicit [SerialName].** The wire name is then a decision
 * recorded here rather than a consequence of a Kotlin identifier, so renaming a property is not
 * silently a format break. The corresponding hazard is that a *forgotten* property is silently a
 * dropped field, which no compiler catches; `FramePlanSerializationTest`'s round trip over a corpus
 * exercising every property of every type is what stands in for that compiler.
 *
 * **On redaction.** [ResourceLocator] and [ShaderPair] print `<redacted>` from `toString`, and this
 * file deliberately writes their real contents. Those two things are not in tension: redaction
 * exists so a URL bearing a signed token cannot leak into a diagnostic, a log line or an exception
 * message that RenG emits on its own initiative, whereas serializing is the caller explicitly asking
 * for the value back. A document produced here therefore carries resource URLs verbatim and should
 * be treated as carrying whatever those URLs carry.
 */

// ---------------------------------------------------------------------------------------------
// Vector3
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("Vector3")
private class Vector3Surrogate(
    @SerialName("x") val x: Double,
    @SerialName("y") val y: Double,
    @SerialName("z") val z: Double,
)

internal object Vector3Serializer : KSerializer<Vector3> {
    private val delegate = Vector3Surrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Vector3) {
        encoder.encodeSerializableValue(delegate, Vector3Surrogate(value.x, value.y, value.z))
    }
    override fun deserialize(decoder: Decoder): Vector3 {
        val surrogate = decoder.decodeSerializableValue(delegate)
        return Vector3(surrogate.x, surrogate.y, surrogate.z)
    }
}

// ---------------------------------------------------------------------------------------------
// ResourceLocator -- a single string, so it serializes *as* a string rather than as an object with
// one field. A locator is the commonest leaf in a corpus document and the flat form is what makes a
// hand-edited plan readable.
// ---------------------------------------------------------------------------------------------

internal object ResourceLocatorSerializer : KSerializer<ResourceLocator> {
    private val delegate = String.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ResourceLocator) {
        encoder.encodeSerializableValue(delegate, value.value)
    }
    override fun deserialize(decoder: Decoder): ResourceLocator =
        ResourceLocator(decoder.decodeSerializableValue(delegate))
}

// ---------------------------------------------------------------------------------------------
// Camera
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("Camera")
private class CameraSurrogate(
    @SerialName("latitude") val latitude: Double,
    @SerialName("unwrappedLongitude") val unwrappedLongitude: Double,
    @SerialName("zoom") val zoom: Double,
    @SerialName("bearing") val bearing: Double,
    @SerialName("pitch") val pitch: Double,
    // ADR 0111: absent in every document written before the lens existed, and omitted at the default.
    @SerialName("verticalFieldOfViewDegrees")
    val verticalFieldOfViewDegrees: Double = Camera.DEFAULT_VERTICAL_FIELD_OF_VIEW_DEGREES,
)

internal object CameraSerializer : KSerializer<Camera> {
    private val delegate = CameraSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Camera) {
        encoder.encodeSerializableValue(
            delegate,
            CameraSurrogate(
                value.latitude, value.unwrappedLongitude, value.zoom, value.bearing, value.pitch,
                value.verticalFieldOfViewDegrees,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): Camera {
        val it = decoder.decodeSerializableValue(delegate)
        return Camera(
            it.latitude, it.unwrappedLongitude, it.zoom, it.bearing, it.pitch, it.verticalFieldOfViewDegrees,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Placement
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("Placement")
private class PlacementSurrogate(
    @SerialName("positionMode") val positionMode: AnchoringMode,
    @SerialName("position") val position: Vector3,
    @SerialName("rotationMode") val rotationMode: AnchoringMode,
    @SerialName("rotation") val rotation: Vector3,
    @SerialName("scaleMode") val scaleMode: AnchoringMode,
    @SerialName("scale") val scale: Double,
    @SerialName("altitudeMode") val altitudeMode: AltitudeMode = AltitudeMode.ABSOLUTE,
)

internal object PlacementSerializer : KSerializer<Placement> {
    private val delegate = PlacementSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Placement) {
        encoder.encodeSerializableValue(
            delegate,
            PlacementSurrogate(
                value.positionMode, value.position, value.rotationMode, value.rotation,
                value.scaleMode, value.scale, value.altitudeMode,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): Placement {
        val it = decoder.decodeSerializableValue(delegate)
        return Placement(
            it.positionMode, it.position, it.rotationMode, it.rotation,
            it.scaleMode, it.scale, it.altitudeMode,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Backdrop
// ---------------------------------------------------------------------------------------------

/**
 * One surrogate over both cases rather than a polymorphic hierarchy, so a document written before
 * `Backdrop.Shader` existed -- carrying `image` and nothing else -- still reads back as a
 * [Backdrop.Pattern]. The case is decided by which half is present, and a document carrying both or
 * neither is rejected rather than guessed at.
 */
@Serializable
@SerialName("Backdrop")
private class BackdropSurrogate(
    @SerialName("image") val image: ResourceLocator? = null,
    @SerialName("tileSizeLogicalPixels") val tileSizeLogicalPixels: Double? = null,
    @SerialName("shaderPair") val shaderPair: ShaderPair? = null,
    @SerialName("uniforms") val uniforms: Map<String, ShaderValue> = emptyMap(),
    @SerialName("textures") val textures: Map<String, ResourceLocator> = emptyMap(),
)

internal object BackdropSerializer : KSerializer<Backdrop> {
    private val delegate = BackdropSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Backdrop) {
        val surrogate = when (value) {
            is Backdrop.Pattern -> BackdropSurrogate(
                image = value.image,
                tileSizeLogicalPixels = value.tileSizeLogicalPixels,
            )
            is Backdrop.Shader -> BackdropSurrogate(
                shaderPair = value.shaderPair,
                uniforms = value.uniforms,
                textures = value.textures,
            )
        }
        encoder.encodeSerializableValue(delegate, surrogate)
    }
    override fun deserialize(decoder: Decoder): Backdrop {
        val it = decoder.decodeSerializableValue(delegate)
        require((it.image == null) != (it.shaderPair == null)) {
            "a backdrop must carry exactly one of image or shaderPair"
        }
        if (it.shaderPair != null) return Backdrop.Shader(it.shaderPair, it.uniforms, it.textures)
        val image = requireNotNull(it.image)
        // An absent repeat distance takes the constructor's own default rather than a second copy
        // of the number here, which is why this is two calls and not one with an elvis.
        return it.tileSizeLogicalPixels
            ?.let { size -> Backdrop.Pattern(image, size) }
            ?: Backdrop.Pattern(image)
    }
}

// ---------------------------------------------------------------------------------------------
// Bloom
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("Bloom")
private class BloomSurrogate(
    @SerialName("intensity") val intensity: Float = 1f,
    @SerialName("levelWeights") val levelWeights: List<Float> = Bloom.DEFAULT_LEVEL_WEIGHTS,
    @SerialName("insideSuppression") val insideSuppression: Float = 0f,
    @SerialName("whiteness") val whiteness: Float = 0f,
    @SerialName("highPrecisionEmission") val highPrecisionEmission: Boolean = false,
    @SerialName("reachLevel") val reachLevel: Int = Bloom.DEFAULT_REACH_LEVEL,
    @SerialName("reachGain") val reachGain: Float = 1f,
)

internal object BloomSerializer : KSerializer<Bloom> {
    private val delegate = BloomSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Bloom) {
        encoder.encodeSerializableValue(
            delegate,
            BloomSurrogate(
                value.intensity, value.levelWeights, value.insideSuppression, value.whiteness,
                value.highPrecisionEmission, value.reachLevel, value.reachGain,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): Bloom {
        val it = decoder.decodeSerializableValue(delegate)
        return Bloom(
            it.intensity, it.levelWeights, it.insideSuppression, it.whiteness,
            it.highPrecisionEmission, it.reachLevel, it.reachGain,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Basemap selection (ADR 0086)
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("BlendMask.Uniform")
private class UniformBlendMaskSurrogate(@SerialName("amount") val amount: Float)

internal object UniformBlendMaskSerializer : KSerializer<BlendMask.Uniform> {
    private val delegate = UniformBlendMaskSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: BlendMask.Uniform) {
        encoder.encodeSerializableValue(delegate, UniformBlendMaskSurrogate(amount = value.amount))
    }
    override fun deserialize(decoder: Decoder): BlendMask.Uniform {
        val value = decoder.decodeSerializableValue(delegate)
        return BlendMask.Uniform(amount = value.amount)
    }
}

@Serializable
@SerialName("BlendMask.Radial")
private class RadialBlendMaskSurrogate(
    @SerialName("centreX") val centreX: Float,
    @SerialName("centreY") val centreY: Float,
    @SerialName("radius") val radius: Float,
    @SerialName("feather") val feather: Float,
)

internal object RadialBlendMaskSerializer : KSerializer<BlendMask.Radial> {
    private val delegate = RadialBlendMaskSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: BlendMask.Radial) {
        encoder.encodeSerializableValue(
            delegate,
            RadialBlendMaskSurrogate(
                centreX = value.centreX,
                centreY = value.centreY,
                radius = value.radius,
                feather = value.feather,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): BlendMask.Radial {
        val value = decoder.decodeSerializableValue(delegate)
        return BlendMask.Radial(
            centreX = value.centreX,
            centreY = value.centreY,
            radius = value.radius,
            feather = value.feather,
        )
    }
}

@Serializable
@SerialName("BlendMask.Linear")
private class LinearBlendMaskSurrogate(
    @SerialName("angleRadians") val angleRadians: Float,
    @SerialName("position") val position: Float,
    @SerialName("feather") val feather: Float,
)

internal object LinearBlendMaskSerializer : KSerializer<BlendMask.Linear> {
    private val delegate = LinearBlendMaskSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: BlendMask.Linear) {
        encoder.encodeSerializableValue(
            delegate,
            LinearBlendMaskSurrogate(
                angleRadians = value.angleRadians,
                position = value.position,
                feather = value.feather,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): BlendMask.Linear {
        val value = decoder.decodeSerializableValue(delegate)
        return BlendMask.Linear(
            angleRadians = value.angleRadians,
            position = value.position,
            feather = value.feather,
        )
    }
}

@Serializable
@SerialName("BasemapBlend")
private class BasemapBlendSurrogate(
    @SerialName("toStyle") val toStyle: Int,
    @SerialName("mask") val mask: BlendMask,
)

internal object BasemapBlendSerializer : KSerializer<BasemapBlend> {
    private val delegate = BasemapBlendSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: BasemapBlend) {
        encoder.encodeSerializableValue(
            delegate,
            BasemapBlendSurrogate(toStyle = value.toStyle, mask = value.mask),
        )
    }
    override fun deserialize(decoder: Decoder): BasemapBlend {
        val value = decoder.decodeSerializableValue(delegate)
        return BasemapBlend(toStyle = value.toStyle, mask = value.mask)
    }
}

@Serializable
@SerialName("BasemapSelection")
private class BasemapSelectionSurrogate(
    @SerialName("style") val style: Int = 0,
    @SerialName("blend") val blend: BasemapBlend? = null,
    @SerialName("waterMask") val waterMask: WaterMask? = null,
)

internal object BasemapSelectionSerializer : KSerializer<BasemapSelection> {
    private val delegate = BasemapSelectionSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: BasemapSelection) {
        encoder.encodeSerializableValue(
            delegate,
            BasemapSelectionSurrogate(style = value.style, blend = value.blend, waterMask = value.waterMask),
        )
    }
    override fun deserialize(decoder: Decoder): BasemapSelection {
        val value = decoder.decodeSerializableValue(delegate)
        return BasemapSelection(style = value.style, blend = value.blend, waterMask = value.waterMask)
    }
}

// ---------------------------------------------------------------------------------------------
// Water (ADR 0098)
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("WaterMask")
private class WaterMaskSurrogate(
    @SerialName("style") val style: Int,
    @SerialName("resolution") val resolution: Int = WaterMask.DEFAULT_RESOLUTION,
)

internal object WaterMaskSerializer : KSerializer<WaterMask> {
    private val delegate = WaterMaskSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: WaterMask) {
        encoder.encodeSerializableValue(delegate, WaterMaskSurrogate(value.style, value.resolution))
    }
    override fun deserialize(decoder: Decoder): WaterMask {
        val it = decoder.decodeSerializableValue(delegate)
        return WaterMask(it.style, it.resolution)
    }
}

@Serializable
@SerialName("WaterTreatment")
private class WaterTreatmentSurrogate(
    @SerialName("red") val red: Float,
    @SerialName("green") val green: Float,
    @SerialName("blue") val blue: Float,
    @SerialName("strength") val strength: Float = 1f,
    @SerialName("detail") val detail: Float = WaterTreatment.DEFAULT_DETAIL,
    @SerialName("shallows") val shallows: WaterShallows? = null,
    @SerialName("waves") val waves: WaterWaves? = null,
    @SerialName("bathymetry") val bathymetry: WaterBathymetry? = null,
)

internal object WaterTreatmentSerializer : KSerializer<WaterTreatment> {
    private val delegate = WaterTreatmentSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: WaterTreatment) {
        encoder.encodeSerializableValue(
            delegate,
            WaterTreatmentSurrogate(
                value.red, value.green, value.blue, value.strength, value.detail, value.shallows, value.waves,
                value.bathymetry,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): WaterTreatment {
        val it = decoder.decodeSerializableValue(delegate)
        return WaterTreatment(it.red, it.green, it.blue, it.strength, it.detail, it.shallows, it.waves, it.bathymetry)
    }
}

@Serializable
@SerialName("WaterWaves")
private class WaterWavesSurrogate(
    @SerialName("strength") val strength: Float,
    @SerialName("wavelengthMetres") val wavelengthMetres: Float,
    @SerialName("speedMetresPerSecond") val speedMetresPerSecond: Float = 0f,
    @SerialName("timeSeconds") val timeSeconds: Double = 0.0,
)

internal object WaterWavesSerializer : KSerializer<WaterWaves> {
    private val delegate = WaterWavesSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: WaterWaves) {
        encoder.encodeSerializableValue(
            delegate,
            WaterWavesSurrogate(value.strength, value.wavelengthMetres, value.speedMetresPerSecond, value.timeSeconds),
        )
    }
    override fun deserialize(decoder: Decoder): WaterWaves {
        val it = decoder.decodeSerializableValue(delegate)
        return WaterWaves(it.strength, it.wavelengthMetres, it.speedMetresPerSecond, it.timeSeconds)
    }
}

@Serializable
@SerialName("WaterShallows")
private class WaterShallowsSurrogate(
    @SerialName("red") val red: Float,
    @SerialName("green") val green: Float,
    @SerialName("blue") val blue: Float,
    @SerialName("depthMetres") val depthMetres: Float,
)

internal object WaterShallowsSerializer : KSerializer<WaterShallows> {
    private val delegate = WaterShallowsSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: WaterShallows) {
        encoder.encodeSerializableValue(
            delegate,
            WaterShallowsSurrogate(value.red, value.green, value.blue, value.depthMetres),
        )
    }
    override fun deserialize(decoder: Decoder): WaterShallows {
        val it = decoder.decodeSerializableValue(delegate)
        return WaterShallows(it.red, it.green, it.blue, it.depthMetres)
    }
}

@Serializable
@SerialName("WaterBathymetry")
private class WaterBathymetrySurrogate(
    @SerialName("stops") val stops: List<WaterDepthStop>,
)

internal object WaterBathymetrySerializer : KSerializer<WaterBathymetry> {
    private val delegate = WaterBathymetrySurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: WaterBathymetry) {
        encoder.encodeSerializableValue(delegate, WaterBathymetrySurrogate(value.stops))
    }
    override fun deserialize(decoder: Decoder): WaterBathymetry =
        WaterBathymetry(decoder.decodeSerializableValue(delegate).stops)
}

@Serializable
@SerialName("WaterDepthStop")
private class WaterDepthStopSurrogate(
    @SerialName("depthMetres") val depthMetres: Float,
    @SerialName("red") val red: Float,
    @SerialName("green") val green: Float,
    @SerialName("blue") val blue: Float,
)

internal object WaterDepthStopSerializer : KSerializer<WaterDepthStop> {
    private val delegate = WaterDepthStopSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: WaterDepthStop) {
        encoder.encodeSerializableValue(
            delegate,
            WaterDepthStopSurrogate(value.depthMetres, value.red, value.green, value.blue),
        )
    }
    override fun deserialize(decoder: Decoder): WaterDepthStop {
        val it = decoder.decodeSerializableValue(delegate)
        return WaterDepthStop(it.depthMetres, it.red, it.green, it.blue)
    }
}

// ---------------------------------------------------------------------------------------------
// Sticker
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("Sticker")
private class StickerSurrogate(
    @SerialName("placement") val placement: Placement,
    @SerialName("image") val image: ResourceLocator,
    @SerialName("opacity") val opacity: Float = 1f,
    @SerialName("blend") val blend: BlendMode = BlendMode.OVER,
    @SerialName("shader") val shader: StickerShader? = null,
    @SerialName("transient") val transient: Boolean = false,
    @SerialName("layer") val layer: Int = 0,
    @SerialName("external") val external: ExternalFrame? = null,
)

internal object StickerSerializer : KSerializer<Sticker> {
    private val delegate = StickerSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Sticker) {
        encoder.encodeSerializableValue(
            delegate,
            StickerSurrogate(
                placement = value.placement,
                image = value.image,
                opacity = value.opacity,
                blend = value.blend,
                shader = value.shader,
                transient = value.transient,
                layer = value.layer,
                external = value.external,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): Sticker {
        val it = decoder.decodeSerializableValue(delegate)
        return Sticker(
            placement = it.placement,
            image = it.image,
            opacity = it.opacity,
            blend = it.blend,
            shader = it.shader,
            transient = it.transient,
            layer = it.layer,
            external = it.external,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// StickerShader and GroundRectangle (ADR 0087)
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("StickerShader")
private class StickerShaderSurrogate(
    @SerialName("fragmentSource") val fragmentSource: String,
    @SerialName("uniforms") val uniforms: Map<String, ShaderValue> = emptyMap(),
    @SerialName("textures") val textures: Map<String, ResourceLocator> = emptyMap(),
    @SerialName("ground") val ground: GroundRectangle? = null,
)

internal object StickerShaderSerializer : KSerializer<StickerShader> {
    private val delegate = StickerShaderSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: StickerShader) {
        encoder.encodeSerializableValue(
            delegate,
            StickerShaderSurrogate(value.fragmentSource, value.uniforms, value.textures, value.ground),
        )
    }
    override fun deserialize(decoder: Decoder): StickerShader {
        val it = decoder.decodeSerializableValue(delegate)
        return StickerShader(it.fragmentSource, it.uniforms, it.textures, it.ground)
    }
}

@Serializable
@SerialName("GroundRectangle")
private class GroundRectangleSurrogate(
    @SerialName("topLeft") val topLeft: Vector3,
    @SerialName("bottomRight") val bottomRight: Vector3,
)

internal object GroundRectangleSerializer : KSerializer<GroundRectangle> {
    private val delegate = GroundRectangleSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: GroundRectangle) {
        encoder.encodeSerializableValue(delegate, GroundRectangleSurrogate(value.topLeft, value.bottomRight))
    }
    override fun deserialize(decoder: Decoder): GroundRectangle {
        val it = decoder.decodeSerializableValue(delegate)
        return GroundRectangle(it.topLeft, it.bottomRight)
    }
}

// ---------------------------------------------------------------------------------------------
// AnimationSelector -- a sealed hierarchy, so the format writes a discriminated union. The two
// arms are `Name` and `Index` rather than one nullable-of-each pair, because a selector is exactly
// one of the two and a shape that can express "neither" or "both" would need a runtime check the
// type system already makes unnecessary.
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("AnimationSelector.Name")
private class AnimationSelectorNameSurrogate(@SerialName("value") val value: String)

internal object AnimationSelectorNameSerializer : KSerializer<AnimationSelector.Name> {
    private val delegate = AnimationSelectorNameSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: AnimationSelector.Name) {
        encoder.encodeSerializableValue(delegate, AnimationSelectorNameSurrogate(value.value))
    }
    override fun deserialize(decoder: Decoder): AnimationSelector.Name =
        AnimationSelector.Name(decoder.decodeSerializableValue(delegate).value)
}

@Serializable
@SerialName("AnimationSelector.Index")
private class AnimationSelectorIndexSurrogate(@SerialName("value") val value: Long)

internal object AnimationSelectorIndexSerializer : KSerializer<AnimationSelector.Index> {
    private val delegate = AnimationSelectorIndexSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: AnimationSelector.Index) {
        encoder.encodeSerializableValue(delegate, AnimationSelectorIndexSurrogate(value.value))
    }
    override fun deserialize(decoder: Decoder): AnimationSelector.Index =
        AnimationSelector.Index(decoder.decodeSerializableValue(delegate).value)
}

// ---------------------------------------------------------------------------------------------
// AnimationTrack
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("AnimationTrack")
private class AnimationTrackSurrogate(
    @SerialName("animation") val animation: AnimationSelector,
    @SerialName("timeSeconds") val timeSeconds: Double,
)

internal object AnimationTrackSerializer : KSerializer<AnimationTrack> {
    private val delegate = AnimationTrackSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: AnimationTrack) {
        encoder.encodeSerializableValue(
            delegate, AnimationTrackSurrogate(value.animation, value.timeSeconds),
        )
    }
    override fun deserialize(decoder: Decoder): AnimationTrack {
        val it = decoder.decodeSerializableValue(delegate)
        return AnimationTrack(it.animation, it.timeSeconds)
    }
}

// ---------------------------------------------------------------------------------------------
// Model
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("Model")
private class ModelSurrogate(
    @SerialName("placement") val placement: Placement,
    @SerialName("glb") val glb: ResourceLocator,
    @SerialName("texture") val texture: ResourceLocator? = null,
    @SerialName("animationTracks") val animationTracks: List<AnimationTrack> = emptyList(),
    @SerialName("opacity") val opacity: Float = 1f,
    @SerialName("layer") val layer: Int = 0,
)

internal object ModelSerializer : KSerializer<Model> {
    private val delegate = ModelSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Model) {
        encoder.encodeSerializableValue(
            delegate,
            ModelSurrogate(
                placement = value.placement,
                glb = value.glb,
                texture = value.texture,
                animationTracks = value.animationTracks,
                opacity = value.opacity,
                layer = value.layer,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): Model {
        val it = decoder.decodeSerializableValue(delegate)
        return Model(
            placement = it.placement,
            glb = it.glb,
            texture = it.texture,
            animationTracks = it.animationTracks,
            opacity = it.opacity,
            layer = it.layer,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// ShaderPair. Written in full, not redacted -- see this file's header on why serializing and
// `toString` differ deliberately.
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("ShaderPair")
private class ShaderPairSurrogate(
    @SerialName("vertexSource") val vertexSource: String,
    @SerialName("fragmentSource") val fragmentSource: String,
)

internal object ShaderPairSerializer : KSerializer<ShaderPair> {
    private val delegate = ShaderPairSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ShaderPair) {
        encoder.encodeSerializableValue(
            delegate, ShaderPairSurrogate(value.vertexSource, value.fragmentSource),
        )
    }
    override fun deserialize(decoder: Decoder): ShaderPair {
        val it = decoder.decodeSerializableValue(delegate)
        return ShaderPair(it.vertexSource, it.fragmentSource)
    }
}

// ---------------------------------------------------------------------------------------------
// ShaderValue -- the second sealed hierarchy. `Mat4` is the one arm that cannot be reached through
// its own properties at all: its elements live in a private `FloatArray` snapshot, readable only
// through the module-internal `elementsForCore()`, which hands back a copy.
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("ShaderValue.Scalar")
private class ShaderValueScalarSurrogate(@SerialName("value") val value: Float)

internal object ShaderValueScalarSerializer : KSerializer<ShaderValue.Scalar> {
    private val delegate = ShaderValueScalarSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ShaderValue.Scalar) {
        encoder.encodeSerializableValue(delegate, ShaderValueScalarSurrogate(value.value))
    }
    override fun deserialize(decoder: Decoder): ShaderValue.Scalar =
        ShaderValue.Scalar(decoder.decodeSerializableValue(delegate).value)
}

@Serializable
@SerialName("ShaderValue.Vec2")
private class ShaderValueVec2Surrogate(
    @SerialName("x") val x: Float,
    @SerialName("y") val y: Float,
)

internal object ShaderValueVec2Serializer : KSerializer<ShaderValue.Vec2> {
    private val delegate = ShaderValueVec2Surrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ShaderValue.Vec2) {
        encoder.encodeSerializableValue(delegate, ShaderValueVec2Surrogate(value.x, value.y))
    }
    override fun deserialize(decoder: Decoder): ShaderValue.Vec2 {
        val it = decoder.decodeSerializableValue(delegate)
        return ShaderValue.Vec2(it.x, it.y)
    }
}

@Serializable
@SerialName("ShaderValue.Vec3")
private class ShaderValueVec3Surrogate(
    @SerialName("x") val x: Float,
    @SerialName("y") val y: Float,
    @SerialName("z") val z: Float,
)

internal object ShaderValueVec3Serializer : KSerializer<ShaderValue.Vec3> {
    private val delegate = ShaderValueVec3Surrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ShaderValue.Vec3) {
        encoder.encodeSerializableValue(delegate, ShaderValueVec3Surrogate(value.x, value.y, value.z))
    }
    override fun deserialize(decoder: Decoder): ShaderValue.Vec3 {
        val it = decoder.decodeSerializableValue(delegate)
        return ShaderValue.Vec3(it.x, it.y, it.z)
    }
}

@Serializable
@SerialName("ShaderValue.Vec4")
private class ShaderValueVec4Surrogate(
    @SerialName("x") val x: Float,
    @SerialName("y") val y: Float,
    @SerialName("z") val z: Float,
    @SerialName("w") val w: Float,
)

internal object ShaderValueVec4Serializer : KSerializer<ShaderValue.Vec4> {
    private val delegate = ShaderValueVec4Surrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ShaderValue.Vec4) {
        encoder.encodeSerializableValue(
            delegate, ShaderValueVec4Surrogate(value.x, value.y, value.z, value.w),
        )
    }
    override fun deserialize(decoder: Decoder): ShaderValue.Vec4 {
        val it = decoder.decodeSerializableValue(delegate)
        return ShaderValue.Vec4(it.x, it.y, it.z, it.w)
    }
}

@Serializable
@SerialName("ShaderValue.Integer")
private class ShaderValueIntegerSurrogate(@SerialName("value") val value: Int)

internal object ShaderValueIntegerSerializer : KSerializer<ShaderValue.Integer> {
    private val delegate = ShaderValueIntegerSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ShaderValue.Integer) {
        encoder.encodeSerializableValue(delegate, ShaderValueIntegerSurrogate(value.value))
    }
    override fun deserialize(decoder: Decoder): ShaderValue.Integer =
        ShaderValue.Integer(decoder.decodeSerializableValue(delegate).value)
}

@Serializable
@SerialName("ShaderValue.Mat4")
private class ShaderValueMat4Surrogate(@SerialName("elements") val elements: List<Float>)

internal object ShaderValueMat4Serializer : KSerializer<ShaderValue.Mat4> {
    private val delegate = ShaderValueMat4Surrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ShaderValue.Mat4) {
        encoder.encodeSerializableValue(
            delegate, ShaderValueMat4Surrogate(value.elementsForCore().toList()),
        )
    }
    override fun deserialize(decoder: Decoder): ShaderValue.Mat4 =
        ShaderValue.Mat4(decoder.decodeSerializableValue(delegate).elements.toFloatArray())
}

// ---------------------------------------------------------------------------------------------
// Geometry
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("Geometry")
private class GeometrySurrogate(
    @SerialName("topLeft") val topLeft: Vector3,
    @SerialName("bottomRight") val bottomRight: Vector3,
    @SerialName("shaderPair") val shaderPair: ShaderPair,
    @SerialName("uniforms") val uniforms: Map<String, ShaderValue> = emptyMap(),
    @SerialName("textures") val textures: Map<String, ResourceLocator> = emptyMap(),
    @SerialName("altitudeMode") val altitudeMode: AltitudeMode = AltitudeMode.ABSOLUTE,
    @SerialName("emissive") val emissive: Boolean = false,
    @SerialName("blend") val blend: BlendMode = BlendMode.OVER,
    @SerialName("bloomReach") val bloomReach: Float = 0f,
    @SerialName("layer") val layer: Int = 0,
    @SerialName("imageTextures") val imageTextures: Set<String> = emptySet(),
)

internal object GeometrySerializer : KSerializer<Geometry> {
    private val delegate = GeometrySurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Geometry) {
        encoder.encodeSerializableValue(
            delegate,
            GeometrySurrogate(
                topLeft = value.topLeft,
                bottomRight = value.bottomRight,
                shaderPair = value.shaderPair,
                uniforms = value.uniforms,
                textures = value.textures,
                altitudeMode = value.altitudeMode,
                emissive = value.emissive,
                blend = value.blend,
                bloomReach = value.bloomReach,
                layer = value.layer,
                imageTextures = value.imageTextures,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): Geometry {
        val it = decoder.decodeSerializableValue(delegate)
        return Geometry(
            topLeft = it.topLeft,
            bottomRight = it.bottomRight,
            shaderPair = it.shaderPair,
            uniforms = it.uniforms,
            textures = it.textures,
            altitudeMode = it.altitudeMode,
            emissive = it.emissive,
            blend = it.blend,
            bloomReach = it.bloomReach,
            layer = it.layer,
            imageTextures = it.imageTextures,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Lighting (ADR 0097)
// ---------------------------------------------------------------------------------------------

/**
 * One surrogate over both anchors, decided by which half is present, on [BackdropSurrogate]'s
 * reasoning: a document carrying both a direction and a subsolar point, or neither, is rejected
 * rather than guessed at.
 */
@Serializable
@SerialName("LightAnchor")
private class LightAnchorSurrogate(
    @SerialName("direction") val direction: Vector3? = null,
    @SerialName("subsolarLatitude") val subsolarLatitude: Double? = null,
    @SerialName("subsolarLongitude") val subsolarLongitude: Double? = null,
)

internal object LightAnchorSerializer : KSerializer<LightAnchor> {
    private val delegate = LightAnchorSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: LightAnchor) {
        val surrogate = when (value) {
            is LightAnchor.Camera -> LightAnchorSurrogate(direction = value.direction)
            is LightAnchor.Sun -> LightAnchorSurrogate(
                subsolarLatitude = value.subsolarLatitude,
                subsolarLongitude = value.subsolarLongitude,
            )
        }
        encoder.encodeSerializableValue(delegate, surrogate)
    }
    override fun deserialize(decoder: Decoder): LightAnchor {
        val it = decoder.decodeSerializableValue(delegate)
        val sun = it.subsolarLatitude != null || it.subsolarLongitude != null
        require((it.direction != null) != sun) {
            "a light anchor must carry exactly one of direction or a subsolar point"
        }
        if (it.direction != null) return LightAnchor.Camera(it.direction)
        return LightAnchor.Sun(
            subsolarLatitude = requireNotNull(it.subsolarLatitude) { "a sun needs subsolarLatitude" },
            subsolarLongitude = requireNotNull(it.subsolarLongitude) { "a sun needs subsolarLongitude" },
        )
    }
}

@Serializable
@SerialName("LimbDarkening")
private class LimbDarkeningSurrogate(
    @SerialName("strength") val strength: Float,
    @SerialName("exponent") val exponent: Float = 1f,
)

internal object LimbDarkeningSerializer : KSerializer<LimbDarkening> {
    private val delegate = LimbDarkeningSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: LimbDarkening) {
        encoder.encodeSerializableValue(delegate, LimbDarkeningSurrogate(value.strength, value.exponent))
    }
    override fun deserialize(decoder: Decoder): LimbDarkening {
        val it = decoder.decodeSerializableValue(delegate)
        return LimbDarkening(it.strength, it.exponent)
    }
}

@Serializable
@SerialName("Rim")
private class RimSurrogate(
    @SerialName("red") val red: Float,
    @SerialName("green") val green: Float,
    @SerialName("blue") val blue: Float,
    @SerialName("strength") val strength: Float = 1f,
    @SerialName("exponent") val exponent: Float = 4f,
)

internal object RimSerializer : KSerializer<Rim> {
    private val delegate = RimSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Rim) {
        encoder.encodeSerializableValue(
            delegate,
            RimSurrogate(value.red, value.green, value.blue, value.strength, value.exponent),
        )
    }
    override fun deserialize(decoder: Decoder): Rim {
        val it = decoder.decodeSerializableValue(delegate)
        return Rim(it.red, it.green, it.blue, it.strength, it.exponent)
    }
}

@Serializable
@SerialName("Specular")
private class SpecularSurrogate(
    @SerialName("strength") val strength: Float,
    @SerialName("shininess") val shininess: Float = Specular.DEFAULT_SHININESS,
    @SerialName("direction") val direction: Vector3? = null,
)

internal object SpecularSerializer : KSerializer<Specular> {
    private val delegate = SpecularSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Specular) {
        encoder.encodeSerializableValue(delegate, SpecularSurrogate(value.strength, value.shininess, value.direction))
    }
    override fun deserialize(decoder: Decoder): Specular {
        val it = decoder.decodeSerializableValue(delegate)
        return Specular(it.strength, it.shininess, it.direction)
    }
}

/**
 * [Lighting.fadeZooms] travels as two optional numbers rather than as a range object, so a document
 * reads `"fadeStartZoom": 5.0, "fadeEndZoom": 6.0`; one without the other is rejected.
 */
@Serializable
@SerialName("Lighting")
private class LightingSurrogate(
    @SerialName("anchor") val anchor: LightAnchor,
    @SerialName("ambient") val ambient: Float = Lighting.DEFAULT_AMBIENT,
    @SerialName("diffuse") val diffuse: Float = Lighting.DEFAULT_DIFFUSE,
    @SerialName("terminatorSoftness") val terminatorSoftness: Float = 0f,
    @SerialName("limbDarkening") val limbDarkening: LimbDarkening? = null,
    @SerialName("rim") val rim: Rim? = null,
    @SerialName("fadeStartZoom") val fadeStartZoom: Double? = null,
    @SerialName("fadeEndZoom") val fadeEndZoom: Double? = null,
    @SerialName("specular") val specular: Specular? = null,
)

internal object LightingSerializer : KSerializer<Lighting> {
    private val delegate = LightingSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Lighting) {
        encoder.encodeSerializableValue(
            delegate,
            LightingSurrogate(
                anchor = value.anchor,
                ambient = value.ambient,
                diffuse = value.diffuse,
                terminatorSoftness = value.terminatorSoftness,
                limbDarkening = value.limbDarkening,
                rim = value.rim,
                fadeStartZoom = value.fadeZooms?.start,
                fadeEndZoom = value.fadeZooms?.endInclusive,
                specular = value.specular,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): Lighting {
        val it = decoder.decodeSerializableValue(delegate)
        require((it.fadeStartZoom == null) == (it.fadeEndZoom == null)) {
            "a lighting fade must carry both fadeStartZoom and fadeEndZoom, or neither"
        }
        val fade = if (it.fadeStartZoom != null && it.fadeEndZoom != null) {
            it.fadeStartZoom..it.fadeEndZoom
        } else {
            null
        }
        return Lighting(
            anchor = it.anchor,
            ambient = it.ambient,
            diffuse = it.diffuse,
            terminatorSoftness = it.terminatorSoftness,
            limbDarkening = it.limbDarkening,
            rim = it.rim,
            fadeZooms = fade,
            specular = it.specular,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Line3D (ADR 0099)
// ---------------------------------------------------------------------------------------------

/**
 * A line width is a discriminated pair of shapes written flat, as a backdrop is: exactly one of
 * `pixels` and `metres` is present, and the clamps travel only with `metres`.
 */
@Serializable
@SerialName("LineWidth")
private class LineWidthSurrogate(
    @SerialName("pixels") val pixels: Double? = null,
    @SerialName("metres") val metres: Double? = null,
    @SerialName("minimumPixels") val minimumPixels: Double? = null,
    @SerialName("maximumPixels") val maximumPixels: Double? = null,
)

internal object LineWidthSerializer : KSerializer<LineWidth> {
    private val delegate = LineWidthSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: LineWidth) {
        val surrogate = when (value) {
            is LineWidth.Pixels -> LineWidthSurrogate(pixels = value.pixels)
            is LineWidth.Metres -> LineWidthSurrogate(
                metres = value.metres,
                minimumPixels = value.minimumPixels,
                maximumPixels = value.maximumPixels,
            )
        }
        encoder.encodeSerializableValue(delegate, surrogate)
    }
    override fun deserialize(decoder: Decoder): LineWidth {
        val it = decoder.decodeSerializableValue(delegate)
        require((it.pixels == null) != (it.metres == null)) {
            "a line width must carry exactly one of pixels or metres"
        }
        if (it.pixels != null) {
            require(it.minimumPixels == null && it.maximumPixels == null) {
                "a pixel line width carries no clamps"
            }
            return LineWidth.Pixels(it.pixels)
        }
        val metres = requireNotNull(it.metres)
        return if (it.minimumPixels == null) {
            LineWidth.Metres(metres, maximumPixels = it.maximumPixels)
        } else {
            LineWidth.Metres(metres, it.minimumPixels, it.maximumPixels)
        }
    }
}

@Serializable
@SerialName("Line3D")
private class Line3DSurrogate(
    @SerialName("points") val points: List<Vector3>,
    @SerialName("fragmentSource") val fragmentSource: String,
    @SerialName("width") val width: LineWidth? = null,
    @SerialName("altitudeMode") val altitudeMode: AltitudeMode = AltitudeMode.ABSOLUTE,
    @SerialName("join") val join: LineJoin = LineJoin.MITER,
    @SerialName("cap") val cap: LineCap = LineCap.BUTT,
    @SerialName("uniforms") val uniforms: Map<String, ShaderValue> = emptyMap(),
    @SerialName("textures") val textures: Map<String, ResourceLocator> = emptyMap(),
    @SerialName("blend") val blend: BlendMode = BlendMode.OVER,
    @SerialName("emissive") val emissive: Boolean = false,
    @SerialName("bloomReach") val bloomReach: Float = 0f,
    @SerialName("layer") val layer: Int = 0,
)

internal object Line3DSerializer : KSerializer<Line3D> {
    private val delegate = Line3DSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Line3D) {
        encoder.encodeSerializableValue(
            delegate,
            Line3DSurrogate(
                points = value.points,
                fragmentSource = value.fragmentSource,
                // The constructor's default is written as an absent key, as every other default is.
                width = value.width.takeUnless { it == LineWidth.Pixels(DEFAULT_LINE_WIDTH_PIXELS) },
                altitudeMode = value.altitudeMode,
                join = value.join,
                cap = value.cap,
                uniforms = value.uniforms,
                textures = value.textures,
                blend = value.blend,
                emissive = value.emissive,
                bloomReach = value.bloomReach,
                layer = value.layer,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): Line3D {
        val it = decoder.decodeSerializableValue(delegate)
        // An absent width takes the constructor's own default rather than a second copy of it here.
        return if (it.width == null) {
            Line3D(
                points = it.points,
                fragmentSource = it.fragmentSource,
                altitudeMode = it.altitudeMode,
                join = it.join,
                cap = it.cap,
                uniforms = it.uniforms,
                textures = it.textures,
                blend = it.blend,
                emissive = it.emissive,
                bloomReach = it.bloomReach,
                layer = it.layer,
            )
        } else {
            Line3D(
                points = it.points,
                fragmentSource = it.fragmentSource,
                width = it.width,
                altitudeMode = it.altitudeMode,
                join = it.join,
                cap = it.cap,
                uniforms = it.uniforms,
                textures = it.textures,
                blend = it.blend,
                emissive = it.emissive,
                bloomReach = it.bloomReach,
                layer = it.layer,
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// FramePlan
// ---------------------------------------------------------------------------------------------

@Serializable
@SerialName("FramePlan")
private class FramePlanSurrogate(
    @SerialName("frameIndex") val frameIndex: Long,
    @SerialName("camera") val camera: Camera,
    @SerialName("projectionMode") val projectionMode: ProjectionMode = ProjectionMode.MERCATOR,
    @SerialName("drawBasemap") val drawBasemap: Boolean = true,
    @SerialName("drawLabels") val drawLabels: Boolean = true,
    @SerialName("stickers") val stickers: List<Sticker> = emptyList(),
    @SerialName("models") val models: List<Model> = emptyList(),
    @SerialName("geometries") val geometries: List<Geometry> = emptyList(),
    @SerialName("backdrop") val backdrop: Backdrop? = null,
    @SerialName("bloom") val bloom: Bloom? = null,
    @SerialName("basemap") val basemap: BasemapSelection? = null,
    @SerialName("extendGroundPastPoles") val extendGroundPastPoles: Boolean? = null,
    @SerialName("lighting") val lighting: Lighting? = null,
    @SerialName("water") val water: WaterTreatment? = null,
    @SerialName("lines") val lines: List<Line3D> = emptyList(),
    @SerialName("terrainExaggeration") val terrainExaggeration: Double? = null,
    @SerialName("terrainFloorMetres") val terrainFloorMetres: Double? = null,
)

internal object FramePlanSerializer : KSerializer<FramePlan> {
    private val delegate = FramePlanSurrogate.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: FramePlan) {
        encoder.encodeSerializableValue(
            delegate,
            FramePlanSurrogate(
                frameIndex = value.frameIndex,
                camera = value.camera,
                projectionMode = value.projectionMode,
                drawBasemap = value.drawBasemap,
                drawLabels = value.drawLabels,
                stickers = value.stickers,
                models = value.models,
                geometries = value.geometries,
                backdrop = value.backdrop,
                bloom = value.bloom,
                basemap = value.basemap,
                extendGroundPastPoles = value.extendGroundPastPoles,
                lighting = value.lighting,
                water = value.water,
                lines = value.lines,
                terrainExaggeration = value.terrainExaggeration,
                terrainFloorMetres = value.terrainFloorMetres,
            ),
        )
    }
    override fun deserialize(decoder: Decoder): FramePlan {
        val it = decoder.decodeSerializableValue(delegate)
        return FramePlan(
            frameIndex = it.frameIndex,
            camera = it.camera,
            projectionMode = it.projectionMode,
            drawBasemap = it.drawBasemap,
            drawLabels = it.drawLabels,
            stickers = it.stickers,
            models = it.models,
            geometries = it.geometries,
            backdrop = it.backdrop,
            bloom = it.bloom,
            basemap = it.basemap,
            extendGroundPastPoles = it.extendGroundPastPoles,
            lighting = it.lighting,
            water = it.water,
            lines = it.lines,
            terrainExaggeration = it.terrainExaggeration,
            terrainFloorMetres = it.terrainFloorMetres,
        )
    }
}
