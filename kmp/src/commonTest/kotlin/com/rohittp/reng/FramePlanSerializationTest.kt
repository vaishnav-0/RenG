package com.rohittp.reng

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Cycle K task 2: the gate that stands in for a compiler.
 *
 * Twelve hand-written serializers is twelve places a property can be forgotten, and a forgotten
 * property is not a compile error -- it is a field that silently decodes to its default. **That is
 * the failure mode this file exists to catch, and it drives the fixture's shape**: every value below
 * differs from the default the constructor would supply, so a dropped property round-trips to
 * something the original was not and equality fails. A fixture built from defaults would round-trip
 * perfectly through a serializer that dropped half the type.
 *
 * The key lists are written out by hand from the public API rather than derived from the surrogates'
 * descriptors. Deriving them would be exactly the circular check the project keeps finding: a
 * surrogate missing a property also has a descriptor missing it, and the assertion would pass.
 */
class FramePlanSerializationTest {
    private val json = Json

    private val maximalPlan: FramePlan
        get() {
            val mapPlacement = Placement(
                positionMode = AnchoringMode.MAP,
                position = Vector3(12.5, -37.25, 480.0),
                rotationMode = AnchoringMode.SCREEN,
                rotation = Vector3(15.0, -42.5, 91.25),
                scaleMode = AnchoringMode.MAP,
                scale = 2.75,
                altitudeMode = AltitudeMode.GROUND_RELATIVE,
            )
            return FramePlan(
                frameIndex = 4_294_967_296L,
                camera = Camera(
                    latitude = 46.5,
                    unwrappedLongitude = -1234.75,
                    zoom = 13.25,
                    bearing = 271.5,
                    pitch = 62.25,
                ),
                projectionMode = ProjectionMode.GLOBE,
                drawBasemap = false,
                drawLabels = false,
                stickers = listOf(
                    Sticker(
                        placement = mapPlacement,
                        image = ResourceLocator("sticker://one.png"),
                        opacity = 0.75f,
                        blend = BlendMode.SCREEN,
                        shader = StickerShader(
                            fragmentSource = "#version 300 es\nout vec4 c;\nvoid main() { c = rengStickerColour(); }\n",
                            uniforms = mapOf("uPopLine" to ShaderValue.Vec4(0.1f, 0.2f, 0.3f, 0.4f)),
                            textures = mapOf("uDistance" to ResourceLocator("texture://distance.png")),
                            ground = GroundRectangle(Vector3(48.5, -38.0, 12.0), Vector3(44.5, -36.5, -4.0)),
                        ),
                        transient = true,
                        layer = 7,
                        external = ExternalFrame(sourceId = "video-one", frame = 41L),
                    ),
                ),
                models = listOf(
                    Model(
                        placement = mapPlacement,
                        glb = ResourceLocator("model://one.glb"),
                        texture = ResourceLocator("texture://one.png"),
                        animationTracks = listOf(
                            AnimationTrack(AnimationSelector.Name("walk"), 1.5),
                            AnimationTrack(AnimationSelector.Index(7L), 2.25),
                        ),
                        opacity = 0.5f,
                        layer = 8,
                    ),
                ),
                geometries = listOf(
                    Geometry(
                        // north-west corner to south-east corner: latitude descends and
                        // longitude ascends, which `Geometry`'s own `init` requires.
                        topLeft = Vector3(2.5, -1.5, 3.5),
                        bottomRight = Vector3(-2.5, 1.5, -3.5),
                        shaderPair = ShaderPair("#version 300 es\nvoid main() {}", "void main() {}"),
                        uniforms = mapOf(
                            "uScalar" to ShaderValue.Scalar(1.5f),
                            "uVec2" to ShaderValue.Vec2(1.5f, 2.5f),
                            "uVec3" to ShaderValue.Vec3(1.5f, 2.5f, 3.5f),
                            "uVec4" to ShaderValue.Vec4(1.5f, 2.5f, 3.5f, 4.5f),
                            "uInteger" to ShaderValue.Integer(11),
                            "uMat4" to ShaderValue.Mat4(FloatArray(16) { it + 0.5f }),
                        ),
                        textures = mapOf("uTexture" to ResourceLocator("geometry://one.png")),
                        altitudeMode = AltitudeMode.GROUND_RELATIVE,
                        emissive = true,
                        blend = BlendMode.MULTIPLY,
                        bloomReach = 0.5f,
                        layer = 9,
                        imageTextures = setOf("uTexture"),
                    ),
                ),
                bloom = Bloom(
                    intensity = 1.5f,
                    levelWeights = listOf(0.25f, 0.75f),
                    insideSuppression = 0.5f,
                    whiteness = 0.25f,
                    highPrecisionEmission = true,
                    reachLevel = 1,
                    reachGain = 2f,
                ),
                basemap = BasemapSelection(
                    style = 1,
                    blend = BasemapBlend(
                        toStyle = 2,
                        mask = BlendMask.Linear(
                            angleRadians = 1.25f,
                            position = 0.75f,
                            feather = 0.125f,
                        ),
                    ),
                    waterMask = WaterMask(style = 0, resolution = 64),
                ),
                extendGroundPastPoles = false,
                lighting = Lighting(
                    anchor = LightAnchor.Camera(Vector3(0.55, 0.68, -0.45)),
                    ambient = 0.3f,
                    diffuse = 0.6f,
                    terminatorSoftness = 0.25f,
                    limbDarkening = LimbDarkening(strength = 0.4f, exponent = 0.75f),
                    rim = Rim(red = 0.25f, green = 0.5f, blue = 1f, strength = 0.8f, exponent = 3f),
                    fadeZooms = 4.5..6.0,
                    specular = Specular(strength = 0.35f, shininess = 16f, direction = Vector3(0.4, 0.7, 0.6)),
                ),
                water = WaterTreatment(
                    red = 0.05f,
                    green = 0.2f,
                    blue = 0.45f,
                    strength = 0.75f,
                    detail = 0.25f,
                    shallows = WaterShallows(red = 0.4f, green = 0.8f, blue = 0.95f, depthMetres = 1500f),
                    waves = WaterWaves(strength = 0.3f, wavelengthMetres = 25_000f, speedMetresPerSecond = 4f, timeSeconds = 12.5),
                    bathymetry = WaterBathymetry(
                        listOf(WaterDepthStop(500f, 0.3f, 0.7f, 0.9f), WaterDepthStop(4500f, 0.15f, 0.35f, 0.65f)),
                    ),
                ),
                lines = listOf(
                    Line3D(
                        points = listOf(Vector3(40.5, -73.75, 0.0), Vector3(45.0, -30.0, 9000.0), Vector3(51.5, -0.25, 12.5)),
                        fragmentSource = "#version 300 es\nout vec4 c;\nvoid main() { c = vec4(rengLineT); }\n",
                        width = LineWidth.Metres(metres = 1500.0, minimumPixels = 1.5, maximumPixels = 24.0),
                        altitudeMode = AltitudeMode.GROUND_RELATIVE,
                        join = LineJoin.BEVEL,
                        cap = LineCap.ROUND,
                        uniforms = mapOf("uProgress" to ShaderValue.Vec2(0.625f, 0.25f)),
                        textures = mapOf("uDash" to ResourceLocator("texture://dash.png")),
                        blend = BlendMode.ADDITIVE,
                        emissive = true,
                        bloomReach = 0.5f,
                        layer = 11,
                    ),
                    Line3D(
                        points = listOf(Vector3(1.0, 2.0, 3.0), Vector3(4.0, 5.0, 6.0)),
                        fragmentSource = "#version 300 es\nout vec4 c;\nvoid main() { c = vec4(1.0); }\n",
                        width = LineWidth.Pixels(3.5),
                    ),
                ),
                terrainExaggeration = 32.5,
                terrainFloorMetres = -12.5,
            )
        }

    /**
     * The round trip, over a plan whose every property differs from its default.
     *
     * `FramePlan`, `Model` and `Geometry` all compare by content -- `FramePlan` over its private
     * list snapshots -- so this one assertion reaches every leaf of the tree.
     */
    @Test
    fun aMaximalPlanSurvivesEncodingAndDecodingUnchanged() {
        val original = maximalPlan
        assertEquals(original, json.decodeFromString(FramePlan.serializer(), json.encodeToString(FramePlan.serializer(), original)))
    }

    @Test
    fun aDocumentWrittenBeforeLayerExistedDefaultsEveryLayerToZero() {
        val olderDocument = json.encodeToString(FramePlan.serializer(), maximalPlan)
            .replace(",\"layer\":7", "")
            .replace(",\"layer\":8", "")
            .replace(",\"layer\":9", "")
            .replace(",\"layer\":11", "")
        assertTrue("\"layer\"" !in olderDocument)

        val decoded = json.decodeFromString(FramePlan.serializer(), olderDocument)
        assertEquals(0, decoded.stickers.single().layer)
        assertEquals(0, decoded.models.single().layer)
        assertEquals(0, decoded.geometries.single().layer)
    }

    /**
     * Every property of every type appears in the document, by name.
     *
     * The round trip above is the primary gate, but it can only observe a dropped property through
     * a value that changed. This observes the *absence of the key itself*, which is the more direct
     * statement and the one that fails with a legible message. `Json` omits a property equal to its
     * default, so this doubles as a check that the fixture really is maximal: a key missing here
     * means either the surrogate dropped it or the fixture used a default for it.
     */
    @Test
    fun everyPublicPropertyOfEveryReachableTypeIsWrittenByName() {
        val document = json.encodeToString(FramePlan.serializer(), maximalPlan)
        val expectedKeys = listOf(
            // FramePlan
            "frameIndex", "camera", "projectionMode", "drawBasemap", "drawLabels",
            "stickers", "models", "geometries", "bloom", "basemap", "extendGroundPastPoles",
            "lighting",
            // Lighting + LightAnchor.Camera + LimbDarkening + Rim (ADR 0097)
            "anchor", "direction", "ambient", "diffuse", "terminatorSoftness", "limbDarkening", "rim",
            "fadeStartZoom", "fadeEndZoom", "strength", "exponent", "red", "green", "blue",
            // WaterMask + Specular + WaterTreatment (ADR 0098)
            "waterMask", "resolution", "specular", "shininess", "water",
            // ADR 0107
            "detail", "shallows", "depthMetres",
            // ADR 0113
            "waves", "wavelengthMetres", "speedMetresPerSecond",
            // ADR 0100
            "terrainExaggeration",
            // ADR 0101
            "terrainFloorMetres",
            // Camera
            "latitude", "unwrappedLongitude", "zoom", "bearing", "pitch",
            // Placement
            "positionMode", "position", "rotationMode", "rotation", "scaleMode", "scale",
            "altitudeMode",
            // Vector3
            "x", "y", "z",
            // Sticker
            "placement", "image", "opacity", "blend", "shader", "transient", "layer", "external",
            // ExternalFrame
            "sourceId", "frame",
            // StickerShader + GroundRectangle (its corners share Geometry's key names)
            "ground",
            // Model
            "glb", "texture", "animationTracks", "opacity",
            // AnimationTrack + AnimationSelector
            "animation", "timeSeconds", "value",
            // Geometry
            "topLeft", "bottomRight", "shaderPair", "uniforms", "textures", "emissive", "blend",
            "bloomReach",
            // Bloom
            "intensity", "levelWeights", "insideSuppression", "whiteness",
            "highPrecisionEmission", "reachLevel", "reachGain",
            // BasemapSelection + BasemapBlend + BlendMask.Linear
            "style", "toStyle", "mask", "angleRadians", "position", "feather",
            // ShaderPair
            "vertexSource", "fragmentSource",
            // ShaderValue
            "w", "elements",
            // Line3D + LineWidth (ADR 0099)
            "lines", "points", "width", "join", "cap", "pixels", "metres", "minimumPixels", "maximumPixels",
        )
        for (key in expectedKeys) {
            assertTrue("\"$key\"" in document, "no `$key` in the encoded plan")
        }
    }

    /**
     * Decoding runs the real constructor, so a document the constructor would refuse is refused.
     *
     * **This is the property the whole surrogate design exists for.** Each case below is a value
     * some `init` block rejects, and each would be perfectly representable in the format: a
     * deserializer that assigned fields directly would produce a `Camera` at zoom 99, a
     * `AnimationTrack` at negative time, or a `Placement` claiming a ground-relative altitude on a
     * screen-anchored position -- objects that would then reach planning and GL unchecked.
     */
    @Test
    fun aDocumentTheConstructorWouldRefuseIsRefusedAtDecoding() {
        val valid = json.encodeToString(FramePlan.serializer(), maximalPlan)
        val refusals = mapOf(
            "zoom beyond the supported range" to valid.replace("\"zoom\":13.25", "\"zoom\":99.0"),
            "negative animation time" to valid.replace("\"timeSeconds\":1.5", "\"timeSeconds\":-1.5"),
            "bearing at a full turn" to valid.replace("\"bearing\":271.5", "\"bearing\":360.0"),
            "negative frame index" to valid.replace("\"frameIndex\":4294967296", "\"frameIndex\":-1"),
            "a negative ambient" to valid.replace("\"ambient\":0.3", "\"ambient\":-0.3"),
            "a fade that ends before it starts" to valid.replace("\"fadeEndZoom\":6.0", "\"fadeEndZoom\":4.0"),
            "a fade with no end" to valid.replace(",\"fadeEndZoom\":6.0", ""),
            "a camera light with no direction" to valid.replace("\"direction\":{\"x\":0.55,\"y\":0.68,\"z\":-0.45}", "\"direction\":{\"x\":0.0,\"y\":0.0,\"z\":0.0}"),
            "a water mask resolution the renderer does not draw" to valid.replace("\"resolution\":64", "\"resolution\":100"),
            "a water mask on the primary style" to valid.replace("\"waterMask\":{\"style\":0", "\"waterMask\":{\"style\":1"),
            "a water strength above one" to valid.replace("\"strength\":0.75", "\"strength\":1.75"),
            "a specular with no shininess" to valid.replace("\"shininess\":16.0", "\"shininess\":0.0"),
            "a negative specular" to valid.replace("\"strength\":0.35", "\"strength\":-0.35"),
            "a negative terrain exaggeration" to valid.replace("\"terrainExaggeration\":32.5", "\"terrainExaggeration\":-32.5"),
            "a terrain floor past any finite value" to valid.replace("\"terrainFloorMetres\":-12.5", "\"terrainFloorMetres\":1e400"),
            "limb darkening stronger than one" to valid.replace("\"strength\":0.4", "\"strength\":1.4"),
            "ground-relative altitude on a screen-anchored position" to
                valid.replace("\"positionMode\":\"MAP\"", "\"positionMode\":\"SCREEN\""),
        )
        for ((name, document) in refusals) {
            assertTrue(document != valid, "the fixture for `$name` did not change the document")
            assertFailsWith<IllegalArgumentException>("`$name` decoded without complaint") {
                json.decodeFromString(FramePlan.serializer(), document)
            }
        }
    }

    /** A plan of nothing but its required fields survives, and writes only what it must. */
    @Test
    fun aMinimalPlanOmitsEveryDefaultedProperty() {
        val minimal = FramePlan(frameIndex = 0L, camera = Camera(0.0, 0.0, 0.0, 0.0, 0.0))
        val document = json.encodeToString(FramePlan.serializer(), minimal)
        assertEquals(minimal, json.decodeFromString(FramePlan.serializer(), document))
        val keys = (json.parseToJsonElement(document) as JsonObject).keys
        assertEquals(setOf("frameIndex", "camera"), keys, "a minimal plan wrote more than it had to")
    }

    /** ADR 0097: a sun anchor and a bare lighting round-trip, and an older document means no lighting. */
    @Test
    fun aSunLightingRoundTripsAndADocumentWithoutLightingMeansNull() {
        val camera = Camera(latitude = 0.0, unwrappedLongitude = 0.0, zoom = 0.0, bearing = 0.0, pitch = 0.0)
        for (
            lighting in listOf(
                Lighting(anchor = LightAnchor.Sun(subsolarLatitude = -23.5, subsolarLongitude = 191.25)),
                Lighting(anchor = LightAnchor.Camera(Vector3(0.0, 0.0, 1.0)), fadeZooms = 3.0..3.0),
                null,
            )
        ) {
            val plan = FramePlan(frameIndex = 0L, camera = camera, lighting = lighting)
            val document = json.encodeToString(FramePlan.serializer(), plan)
            assertEquals(plan, json.decodeFromString(FramePlan.serializer(), document))
            assertEquals(lighting != null, "\"lighting\"" in document)
        }
        val both = """{"frameIndex":0,"camera":{"latitude":0.0,"unwrappedLongitude":0.0,"zoom":0.0,"bearing":0.0,"pitch":0.0},""" +
            """"lighting":{"anchor":{"direction":{"x":1.0,"y":0.0,"z":0.0},"subsolarLatitude":0.0,"subsolarLongitude":0.0}}}"""
        assertFailsWith<IllegalArgumentException>("an anchor naming both a direction and a sun decoded") {
            json.decodeFromString(FramePlan.serializer(), both)
        }
    }

    @Test
    fun theFramesPoleChoiceRoundTripsAndADocumentWithoutItMeansNull() {
        val camera = Camera(latitude = 0.0, unwrappedLongitude = 0.0, zoom = 0.0, bearing = 0.0, pitch = 0.0)
        for (value in listOf(true, false, null)) {
            val plan = FramePlan(frameIndex = 0L, camera = camera, extendGroundPastPoles = value)
            val document = json.encodeToString(FramePlan.serializer(), plan)
            assertEquals(plan, json.decodeFromString(FramePlan.serializer(), document))
            assertEquals(value != null, "\"extendGroundPastPoles\"" in document)
        }
        val older = """{"frameIndex":0,"camera":{"latitude":0.0,"unwrappedLongitude":0.0,"zoom":0.0,"bearing":0.0,"pitch":0.0}}"""
        assertEquals(null, json.decodeFromString(FramePlan.serializer(), older).extendGroundPastPoles)
    }

    @Test
    fun everyBasemapMaskRoundTripsAndNullIsOmitted() {
        val masks = listOf<BlendMask>(
            BlendMask.Uniform(amount = 0.25f),
            BlendMask.Radial(centreX = -1f, centreY = 2f, radius = 0.5f, feather = 0.1f),
            BlendMask.Linear(angleRadians = 3f, position = 0.5f, feather = 0.2f),
        )
        masks.forEachIndexed { index, mask ->
            val plan = FramePlan(
                frameIndex = index.toLong(),
                camera = Camera(
                    latitude = 0.0,
                    unwrappedLongitude = 0.0,
                    zoom = 0.0,
                    bearing = 0.0,
                    pitch = 0.0,
                ),
                basemap = BasemapSelection(
                    style = 0,
                    blend = BasemapBlend(toStyle = 1, mask = mask),
                ),
            )
            assertEquals(
                plan,
                json.decodeFromString(FramePlan.serializer(), json.encodeToString(FramePlan.serializer(), plan)),
            )
        }
        val without = json.encodeToString(
            FramePlan.serializer(),
            FramePlan(
                frameIndex = 0,
                camera = Camera(
                    latitude = 0.0,
                    unwrappedLongitude = 0.0,
                    zoom = 0.0,
                    bearing = 0.0,
                    pitch = 0.0,
                ),
            ),
        )
        assertTrue("\"basemap\"" !in without)
    }
}

/** ADR 0071: both backdrop cases over the wire, and what an older document still means. */
class BackdropSerializationTest {
    private val json = Json

    @Test
    fun bothCasesRoundTrip() {
        val pattern: Backdrop = Backdrop.Pattern(ResourceLocator("patterns/grid.png"), 128.0)
        val shader: Backdrop = Backdrop.Shader(
            shaderPair = ShaderPair(
                vertexSource = "#version 300 es\nvoid main() {}\n",
                fragmentSource = "#version 300 es\nvoid main() {}\n",
            ),
            uniforms = mapOf("uTint" to ShaderValue.Vec3(0.1f, 0.2f, 0.3f)),
            textures = mapOf("uMask" to ResourceLocator("masks/a.png")),
        )

        assertEquals(pattern, json.decodeFromString<Backdrop>(json.encodeToString(pattern)))
        assertEquals(shader, json.decodeFromString<Backdrop>(json.encodeToString(shader)))
    }

    /**
     * A document written before `Backdrop.Shader` existed carries `image` and nothing else. It must
     * still mean what it meant -- a pattern, at the default repeat -- rather than failing to parse
     * or arriving with a shader half nobody wrote.
     */
    @Test
    fun aDocumentWrittenBeforeTheShaderCaseStillReadsAsAPattern() {
        val decoded = json.decodeFromString<Backdrop>("""{"image":"patterns/grid.png"}""")

        assertEquals(Backdrop.Pattern(ResourceLocator("patterns/grid.png")), decoded)
    }

    /** Neither half, or both, is a document nobody could have written: rejected, not guessed at. */
    @Test
    fun aDocumentCarryingBothHalvesOrNeitherIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            json.decodeFromString<Backdrop>("""{"tileSizeLogicalPixels":64.0}""")
        }
        assertFailsWith<IllegalArgumentException> {
            json.decodeFromString<Backdrop>(
                """{"image":"p.png","shaderPair":{"vertexSource":"v","fragmentSource":"f"}}""",
            )
        }
    }
}

/** ADR 0087: a sticker's program over the wire, and what an older sticker document still means. */
class StickerShaderSerializationTest {
    private val json = Json

    @Test
    fun aStickerWithAndWithoutAProgramRoundTrips() {
        val plain = Sticker(PLACEMENT, ResourceLocator("sticker.png"))
        val bare = plain.copy(shader = StickerShader(SOURCE))
        val full = plain.copy(
            shader = StickerShader(
                SOURCE,
                uniforms = mapOf("uSide" to ShaderValue.Integer(1)),
                textures = mapOf("uDistance" to ResourceLocator("distance.png")),
                ground = GroundRectangle(Vector3(1.0, -1.0, 0.0), Vector3(-1.0, 1.0, 0.0)),
            ),
        )
        for (sticker in listOf(plain, bare, full)) {
            assertEquals(sticker, json.decodeFromString<Sticker>(json.encodeToString(sticker)))
        }
        assertTrue("\"shader\"" !in json.encodeToString(plain), "an absent program must not be written")
        assertTrue("\"ground\"" !in json.encodeToString(bare), "an absent rectangle must not be written")
    }

    /** A sticker document written before the field existed carries no `shader`, and means no program. */
    @Test
    fun aDocumentWrittenBeforeTheFieldExistedStillReadsAsAPlainSticker() {
        val document = json.encodeToString(Sticker(PLACEMENT, ResourceLocator("sticker.png"), 0.5f))
        val decoded = json.decodeFromString<Sticker>(document)

        assertEquals(null, decoded.shader)
        assertEquals(Sticker(PLACEMENT, ResourceLocator("sticker.png"), 0.5f), decoded)
    }

    /** Decoding runs the constructors, so a reserved name or an inverted rectangle is refused. */
    @Test
    fun aDocumentTheConstructorsWouldRefuseIsRefused() {
        val valid = json.encodeToString(
            Sticker(
                PLACEMENT,
                ResourceLocator("sticker.png"),
                shader = StickerShader(
                    SOURCE,
                    uniforms = mapOf("uTint" to ShaderValue.Scalar(1f)),
                    ground = GroundRectangle(Vector3(1.0, -1.0, 0.0), Vector3(-1.0, 1.0, 0.0)),
                ),
            ),
        )
        val refusals = listOf(
            valid.replace("\"uTint\"", "\"rengStickerTint\""),
            valid.replace("\"x\":1.0,\"y\":-1.0", "\"x\":-2.0,\"y\":-1.0"),
        )
        for (document in refusals) {
            assertTrue(document != valid, "a refusal fixture did not change the document")
            assertFailsWith<IllegalArgumentException> { json.decodeFromString<Sticker>(document) }
        }
    }

    /** ADR 0093: `transient` round-trips, is omitted at its default, and an older document reads as false. */
    @Test
    fun aStickerWithAndWithoutTransientRoundTrips() {
        val plain = Sticker(PLACEMENT, ResourceLocator("frame.rrgb"))
        val transient = plain.copy(transient = true)
        for (sticker in listOf(plain, transient)) {
            assertEquals(sticker, json.decodeFromString<Sticker>(json.encodeToString(sticker)))
        }
        assertTrue("\"transient\"" !in json.encodeToString(plain), "the default must not be written")
        assertTrue("\"transient\":true" in json.encodeToString(transient))
        assertEquals(false, json.decodeFromString<Sticker>(json.encodeToString(plain)).transient)
    }

    /** ADR 0095: `external` round-trips, is omitted at its default, and an older document reads as null. */
    @Test
    fun aStickerWithAndWithoutExternalRoundTrips() {
        val plain = Sticker(PLACEMENT, ResourceLocator("poster.png"))
        val external = plain.copy(external = ExternalFrame("video", 1_000_000_000_000L))
        for (sticker in listOf(plain, external)) {
            assertEquals(sticker, json.decodeFromString<Sticker>(json.encodeToString(sticker)))
        }
        assertTrue("\"external\"" !in json.encodeToString(plain), "the default must not be written")
        assertTrue("\"sourceId\":\"video\"" in json.encodeToString(external))
        assertEquals(null, json.decodeFromString<Sticker>(json.encodeToString(plain)).external)
    }

    private companion object {
        const val SOURCE: String = "#version 300 es\nout vec4 c;\nvoid main() { c = rengStickerColour(); }\n"
        val PLACEMENT: Placement = Placement(
            positionMode = AnchoringMode.SCREEN,
            position = Vector3(1.0, 2.0, 0.0),
            rotationMode = AnchoringMode.SCREEN,
            rotation = Vector3(0.0, 0.0, 0.0),
            scaleMode = AnchoringMode.SCREEN,
            scale = 1.0,
        )
    }
}
