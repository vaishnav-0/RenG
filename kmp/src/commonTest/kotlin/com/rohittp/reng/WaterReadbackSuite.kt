package com.rohittp.reng

import com.rohittp.reng.internal.gl.GL_COLOR_ATTACHMENT0
import com.rohittp.reng.internal.gl.GL_COLOR_BUFFER_BIT
import com.rohittp.reng.internal.gl.GL_DRAW_FRAMEBUFFER
import com.rohittp.reng.internal.gl.GL_FRAMEBUFFER_COMPLETE
import com.rohittp.reng.internal.gl.GL_PACK_ALIGNMENT
import com.rohittp.reng.internal.gl.GL_READ_FRAMEBUFFER
import com.rohittp.reng.internal.gl.GL_RENDERER
import com.rohittp.reng.internal.gl.GL_RGBA
import com.rohittp.reng.internal.gl.GL_RGBA8
import com.rohittp.reng.internal.gl.GL_SCISSOR_TEST
import com.rohittp.reng.internal.gl.GL_TEXTURE_2D
import com.rohittp.reng.internal.gl.GL_UNSIGNED_BYTE
import com.rohittp.reng.internal.gl.GlBinding
import com.rohittp.reng.internal.gl.RenderContextProbe
import com.rohittp.reng.internal.gl.ShaderDialect
import com.rohittp.reng.internal.math.DoubleMatrix4
import com.rohittp.reng.internal.math.DoubleVector3
import com.rohittp.reng.internal.planning.SpatialOutcome
import com.rohittp.reng.internal.projection.GlobeRayResult
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.projection.physicalPixelGlobeRay
import com.rohittp.reng.internal.projection.resolveGlobeCamera
import com.rohittp.reng.internal.projection.unitSphereDirection
import com.rohittp.reng.internal.thread.PlatformLock
import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.assertTrue

/**
 * ADR 0098's gate: frames that name a water mask, drawn through the public API, read back off a real
 * driver and asserted against arithmetic.
 *
 * **Two styles, one known coastline.** The basemap (style 0) is one flat opaque grey, as in
 * `LightingReadbackSuite`, so every departure from it is the water treatment's or the light's doing.
 * The mask (style 1) is a raster source whose tiles this fixture draws per request: white over every
 * longitude between -170 and 10, black elsewhere, with the column the edge crosses carrying its
 * exact fractional coverage -- an antialiased meridian coastline at whatever level the engine asks
 * for. (A GeoJSON polygon would be the natural fixture, but Rentile's GeoJSON profile admits line
 * strings only.) So a pixel's ray-cast longitude says whether it is water, and nothing about the
 * mask has to be read off the renderer to predict it. Style 2 is a flat red for the ADR 0086 blend case, and style 3 a raster mask whose
 * eastern tiles fail to download, for the missing-tile case.
 *
 * Predictions are computed here in `Double`: the tint from ADR 0098's formula, the glint from a ray
 * cast per pixel and the Phong term carried into view space through
 * `viewMatrix * globeFixedToCameraRelative`, as `LightingReadbackSuite` carries its light.
 *
 * What it does **not** claim: anything about vector-tile water layers, terrain, or the look; nothing
 * here compares against a stored image.
 */
internal suspend fun runWaterReadbackSuite(
    binding: GlBinding,
    probe: RenderContextProbe,
    dialect: ShaderDialect,
) {
    println("RenG water readback: driver=${binding.getString(GL_RENDERER)} dialect=$dialect")
    val target = createWaterTarget(binding)
    val diagnostics = ArrayList<Diagnostic>()
    val diagnosticsLock = PlatformLock()
    val renderer = createRenderer(
        RendererConfiguration(
            outputPixelSize = OutputPixelSize(WATER_READBACK_PIXELS, WATER_READBACK_PIXELS),
            transport = WaterTransport(),
            store = RecordingStyleStore(),
            basemapStyle = ResourceLocator(GREY_STYLE_URL),
            additionalBasemapStyles = listOf(
                ResourceLocator(MASK_STYLE_URL),
                ResourceLocator(RED_STYLE_URL),
                ResourceLocator(BROKEN_MASK_STYLE_URL),
                ResourceLocator(TERRAIN_GREY_STYLE_URL),
                ResourceLocator(TERRAIN_RAMP_STYLE_URL),
            ),
            diagnosticSink = DiagnosticSink { diagnostic -> diagnosticsLock.withLock { diagnostics += diagnostic } },
        ),
        binding,
        probe,
    )
    val failures = ArrayList<String>()
    suspend fun case(name: String, body: suspend () -> Unit) {
        try {
            body()
            println("RenG water readback: PASSED [$name]")
        } catch (error: AssertionError) {
            val message = error.message ?: error.toString()
            failures += "[$name] $message"
            println("RenG water readback FAILED [$name] $message")
        }        catch (error: RenGException) {
            // A frame that fails outright is this suite's finding too; the remaining cases still run.
            val message = "$error ${error.diagnostics}"
            failures += "[$name] $message"
            println("RenG water readback FAILED [$name] $message")
        }
    }
    try {
        val fixture = WaterFixture(
            binding,
            renderer,
            renderer.mintRenderTarget(FramebufferName(target.toUInt())),
            target,
            diagnostics,
            diagnosticsLock,
        )
        case("null water and specular leave the lit and the unlit frame byte for byte") { assertNullIsIdentity(fixture) }
        case("a tint recolours the water only, and strength zero is the identity") { assertTintRecoloursWaterOnly(fixture) }
        case("the coastline is antialiased") { assertCoastlineIsAntialiased(fixture) }
        case("a glint peaks where predicted, inside the water, and is zero on land") { assertGlintPeaksInTheWater(fixture) }
        case("a fade removes the glint but keeps the tint") { assertFadeKeepsTheTint(fixture) }
        case("a tile with no mask draws dry and is reported") { assertMissingMaskTileDrawsDry(fixture) }
        case("a mask and an ADR 0086 blend draw in one frame") { assertMaskWithBlend(fixture) }
        case("detail zero draws the flat tint, and half detail keeps half the imagery's modulation") { assertDetailFlattensTheImagery(fixture) }
        case("shallows colour the water by its unfloored DEM depth, and only on terrain") { assertShallowsFollowTheDepth(fixture) }
        case("shallows read the DEM's depth interpolated between texel centres, not a texel per vertex") { assertShallowsInterpolateTheDepth(fixture) }
        case("a bathymetry ramp colours the water by its interpolated depth, under the shallows, and only on terrain") { assertBathymetryFollowsTheDepth(fixture) }
        case("waves of strength zero and a glint direction equal to the light change no byte") { assertCalmWavesAreIdentity(fixture) }
        case("a glint direction moves the glint's peak to where it predicts") { assertGlintDirectionMovesThePeak(fixture) }
        case("resolved waves break the glint into texture on water and leave land alone") { assertWavesTextureTheGlint(fixture) }
        case("sub-pixel waves widen the glint into a dimmer, broader sheen") { assertFineWavesWidenTheGlint(fixture) }
        case("moving waves drift with the consumer's clock, and still waves ignore it") { assertWavesDriftWithTime(fixture) }
    } finally {
        renderer.close()
        binding.deleteFramebuffers(1, intArrayOf(target))
    }
    if (failures.isNotEmpty()) {
        throw AssertionError(
            "${failures.size} of $WATER_CASE_COUNT water readback cases failed:\n" + failures.joinToString("\n"),
        )
    }
}

/** 256, as `LightingReadbackSuite` explains: the zoom-1 globe is a disc inscribed in it. */
internal const val WATER_READBACK_PIXELS: Int = 256

private const val WATER_CASE_COUNT: Int = 16

/** The basemap's grey, and therefore every untreated, unlit ground pixel. */
private const val GREY: Int = 128

/** The blend target's opaque colour. */
private val RED: IntArray = intArrayOf(200, 60, 60)

/** The clear colour, a sentinel no ground pixel can produce. */
private val ABSENT: IntArray = intArrayOf(0, 96, 32, 255)

/** How far a measured channel may sit from its `Double` prediction: quantisation plus normal interpolation. */
private const val PREDICTION_TOLERANCE: Double = 5.0

/** The band of longitudes the mask style calls water, in degrees, at every latitude. */
private const val WATER_WEST: Double = -170.0
private const val WATER_EAST: Double = 10.0

private val TINT = WaterTreatment(red = 0.1f, green = 0.3f, blue = 0.6f)

private val MASK = BasemapSelection(style = 0, waterMask = WaterMask(style = 1))

// ---- the cases --------------------------------------------------------------------------------------

/**
 * ADR 0098's compatibility promise. A mask named with neither a treatment nor a specular term is not
 * read at all, so the frame is the unmasked frame to the byte, lit or unlit; and a specular term with
 * no mask contributes nothing, so a lit frame carrying one is the lit frame to the byte.
 */
private suspend fun assertNullIsIdentity(fixture: WaterFixture) {
    val camera = globeCamera(0.0, 0.0)
    val lighting = Lighting(LightAnchor.Camera(Vector3(-0.5, 0.2, 1.0)), ambient = 0.4f, diffuse = 0.5f)
    val unlit = fixture.render(globePlan(fixture, camera))
    assertTrue(unlit.pixel(WATER_READBACK_PIXELS / 2, WATER_READBACK_PIXELS / 2).isGrey(GREY, 2), "the fixture's ground must be grey")
    val maskedUnlit = fixture.render(globePlan(fixture, camera, basemap = MASK))
    assertSameBytes(unlit, maskedUnlit, "an unlit frame naming a mask with no treatment")
    val lit = fixture.render(globePlan(fixture, camera, lighting = lighting))
    val maskedLit = fixture.render(globePlan(fixture, camera, lighting = lighting, basemap = MASK))
    assertSameBytes(lit, maskedLit, "a lit frame naming a mask with no treatment or specular")
    val specularWithoutMask = fixture.render(
        globePlan(fixture, camera, lighting = lighting.withSpecular(Specular(0.4f))),
    )
    assertSameBytes(lit, specularWithoutMask, "a lit frame whose specular has no mask to read")
}

/**
 * A full-strength tint makes every interior water pixel `tint * 2 * Y(grey)` and leaves every land
 * pixel grey; at strength zero the treated frame equals the untreated one; at half strength water is
 * halfway between.
 */
private suspend fun assertTintRecoloursWaterOnly(fixture: WaterFixture) {
    val camera = globeCamera(5.0, WATER_EAST)
    val resolved = fixture.resolveGlobe(camera)
    val untreated = fixture.render(globePlan(fixture, camera))
    val tinted = fixture.render(globePlan(fixture, camera, basemap = MASK, water = TINT))
    val half = fixture.render(globePlan(fixture, camera, basemap = MASK, water = TINT.withStrength(0.5f)))
    val none = fixture.render(globePlan(fixture, camera, basemap = MASK, water = TINT.withStrength(0f)))
    assertSameBytes(untreated, none, "a tint at strength zero")
    val waterColour = tintedGrey(GREY.toDouble(), GREY.toDouble(), GREY.toDouble(), TINT)
    var water = 0
    var land = 0
    for (row in 8 until WATER_READBACK_PIXELS step 8) {
        for (column in 8 until WATER_READBACK_PIXELS step 8) {
            val place = fixture.interiorPlaceOf(resolved, column, row) ?: continue
            when (classify(place)) {
                Surface.WATER -> {
                    water += 1
                    assertNear(tinted.pixel(column, row), waterColour, "tinted water at ($column, $row) $place")
                    val halfway = DoubleArray(3) { (GREY + waterColour[it]) / 2.0 }
                    assertNear(half.pixel(column, row), halfway, "half-strength water at ($column, $row) $place")
                }
                Surface.LAND -> {
                    land += 1
                    assertTrue(tinted.pixel(column, row).isGrey(GREY, 1), "land at ($column, $row) $place must stay grey: ${tinted.pixel(column, row).describe()}")
                }
                Surface.COAST -> Unit
            }
        }
    }
    assertTrue(water >= 40 && land >= 40, "the camera must see both water and land: $water water, $land land samples")
    fixture.assertNoWaterDiagnostic("a fully masked frame")
}

/**
 * Along a row crossing the coast at longitude 10 on a flat zoom-3 frame, the blue channel falls from
 * the water's to the land's through at least one intermediate value, monotonically, within a few
 * pixels: the mask's coverage survived rasterisation, reduction and sampling as a ramp, not a step.
 */
private suspend fun assertCoastlineIsAntialiased(fixture: WaterFixture) {
    val camera = Camera(0.0, WATER_EAST, 3.0, 0.0, 0.0)
    val frame = fixture.render(
        FramePlan(
            frameIndex = fixture.nextFrameIndex(),
            camera = camera,
            projectionMode = ProjectionMode.MERCATOR,
            drawLabels = false,
            basemap = MASK,
            water = TINT,
        ),
    )
    val waterBlue = tintedGrey(GREY.toDouble(), GREY.toDouble(), GREY.toDouble(), TINT)[2].roundToInt()
    val row = WATER_READBACK_PIXELS / 2
    val blues = IntArray(WATER_READBACK_PIXELS) { frame.pixel(it, row)[2] }
    assertTrue(abs(blues[8] - waterBlue) <= 2, "the left of the frame must be water: blue ${blues[8]}, expected $waterBlue")
    assertTrue(abs(blues[WATER_READBACK_PIXELS - 8] - GREY) <= 1, "the right of the frame must be land: blue ${blues[WATER_READBACK_PIXELS - 8]}")
    val ramp = (0 until WATER_READBACK_PIXELS).filter { blues[it] in (GREY + 2) until (waterBlue - 2) }
    println("RenG water readback: coastline ramp columns $ramp blues ${ramp.map { blues[it] }}")
    assertTrue(ramp.isNotEmpty(), "the coastline must pass through an intermediate value; the row steps straight from water to land")
    assertTrue(ramp.last() - ramp.first() <= 8, "the coastline ramp must be a few pixels wide: columns $ramp")
    for (column in ramp.first()..ramp.last() + 1) {
        assertTrue(blues[column] <= blues[column - 1] + 1, "the coastline must fall monotonically: ${blues.slice(ramp.first() - 1..ramp.last() + 1)}")
    }
}

/**
 * A camera light up and to the left over a lit globe with a specular term: the brightest added light
 * is where the Double prediction puts it -- within three pixels -- and matches the predicted value
 * there; every land pixel matches the lit frame without specular, so the glint is zero off the water.
 */
private suspend fun assertGlintPeaksInTheWater(fixture: WaterFixture) {
    val specular = Specular(strength = 0.4f, shininess = 32f)
    val lighting = Lighting(LightAnchor.Camera(Vector3(-0.7, 0.2, 1.0)), ambient = 0.4f, diffuse = 0.4f, specular = specular)
    val camera = globeCamera(0.0, 0.0)
    val resolved = fixture.resolveGlobe(camera)
    val plain = fixture.render(globePlan(fixture, camera, lighting = lighting.withSpecular(null)))
    val glinting = fixture.render(globePlan(fixture, camera, lighting = lighting, basemap = MASK))
    var predictedPeak = Triple(-1, -1, -1.0)
    var measuredPeak = Triple(-1, -1, -1)
    var worstLand = 0
    var landSamples = 0
    for (row in 0 until WATER_READBACK_PIXELS) {
        for (column in 0 until WATER_READBACK_PIXELS) {
            val place = fixture.placeOf(resolved, column, row) ?: continue
            val surface = classify(place)
            if (surface == Surface.WATER) {
                val glint = fixture.predictedGlint(resolved, lighting, column, row)
                if (glint > predictedPeak.third) predictedPeak = Triple(column, row, glint)
            }
            val added = glinting.pixel(column, row)[0] - plain.pixel(column, row)[0]
            if (added > measuredPeak.third) measuredPeak = Triple(column, row, added)
            if (surface == Surface.LAND) {
                landSamples += 1
                for (channel in 0 until 3) {
                    worstLand = max(worstLand, abs(glinting.pixel(column, row)[channel] - plain.pixel(column, row)[channel]))
                }
            }
        }
    }
    println("RenG water readback: glint predicted peak $predictedPeak, measured peak $measuredPeak, worst land difference $worstLand over $landSamples pixels")
    assertTrue(landSamples > 1000, "the camera must see land: $landSamples pixels")
    assertTrue(worstLand <= 1, "the glint must be zero on land: worst channel difference $worstLand")
    assertTrue(predictedPeak.third > 0.3, "the fixture's predicted peak must be a strong glint: $predictedPeak")
    assertTrue(measuredPeak.third >= 60, "the glint must add visible light: peak added red ${measuredPeak.third}")
    val distance = sqrt(
        ((measuredPeak.first - predictedPeak.first).toDouble()).pow(2) +
            ((measuredPeak.second - predictedPeak.second).toDouble()).pow(2),
    )
    assertTrue(distance <= 3.0, "the glint must peak where predicted: measured $measuredPeak, predicted $predictedPeak")
    val expected = fixture.predictedLit(resolved, lighting, predictedPeak.first, predictedPeak.second, water = 1.0)
    assertNear(glinting.pixel(predictedPeak.first, predictedPeak.second), expected, "the predicted peak")
}

/**
 * ADR 0098's ordering: the tint is applied before the light and the light's fade weighs only the
 * light, so a frame past `fadeZooms.end` with a tint and a glint is the unlit tinted frame to the byte.
 */
private suspend fun assertFadeKeepsTheTint(fixture: WaterFixture) {
    val camera = globeCamera(0.0, 0.0, zoom = 1.0)
    val faded = Lighting(
        LightAnchor.Camera(Vector3(-0.7, 0.2, 1.0)),
        ambient = 0.4f,
        diffuse = 0.4f,
        specular = Specular(0.4f),
        fadeZooms = 0.5..1.0,
    )
    val tintedUnlit = fixture.render(globePlan(fixture, camera, basemap = MASK, water = TINT))
    val tintedFaded = fixture.render(globePlan(fixture, camera, lighting = faded, basemap = MASK, water = TINT))
    assertSameBytes(tintedUnlit, tintedFaded, "a tinted, glinting frame at fadeZooms.end")
    val centre = tintedFaded.pixel(WATER_READBACK_PIXELS / 2 - 30, WATER_READBACK_PIXELS / 2)
    assertTrue(!centre.isGrey(GREY, 4), "the faded frame must still be tinted: ${centre.describe()}")
}

/**
 * Style 3's eastern tiles fail to download: the frame still draws everywhere, the western water is
 * tinted, the eastern half -- which the mask would have called water too -- draws as the untreated
 * grey, and the frame reports `WATER_MASK_INCOMPLETE`.
 */
private suspend fun assertMissingMaskTileDrawsDry(fixture: WaterFixture) {
    fixture.clearDiagnostics()
    val frame = fixture.render(
        FramePlan(
            frameIndex = fixture.nextFrameIndex(),
            camera = Camera(0.0, 0.0, 2.0, 0.0, 0.0),
            projectionMode = ProjectionMode.MERCATOR,
            drawLabels = false,
            basemap = BasemapSelection(style = 0, waterMask = WaterMask(style = 3)),
            water = TINT,
        ),
    )
    val waterColour = tintedGrey(GREY.toDouble(), GREY.toDouble(), GREY.toDouble(), TINT)
    val row = WATER_READBACK_PIXELS / 2
    for (column in listOf(16, 48, 96)) {
        assertNear(frame.pixel(column, row), waterColour, "the masked west at column $column")
    }
    for (column in listOf(160, 208, 240)) {
        val pixel = frame.pixel(column, row)
        assertTrue(!pixel.contentEquals(ABSENT), "the unmasked east must still draw at column $column")
        assertTrue(pixel.isGrey(GREY, 1), "the unmasked east must draw dry at column $column: ${pixel.describe()}")
    }
    val reported = fixture.diagnosticsWith(DiagnosticCode.WATER_MASK_INCOMPLETE)
    assertTrue(reported.isNotEmpty(), "a frame drawing tiles with no mask must report WATER_MASK_INCOMPLETE; got ${fixture.diagnosticCodes()}")
    println("RenG water readback: missing-mask diagnostic $reported")
}

/**
 * A uniform half blend to red with a tint: land is the blend's midpoint, water is the tint applied to
 * that midpoint's luminance, so the mask reads the same tile through both textures in one draw.
 */
private suspend fun assertMaskWithBlend(fixture: WaterFixture) {
    val camera = globeCamera(5.0, WATER_EAST)
    val resolved = fixture.resolveGlobe(camera)
    val frame = fixture.render(
        globePlan(
            fixture,
            camera,
            basemap = BasemapSelection(
                style = 0,
                blend = BasemapBlend(toStyle = 2, mask = BlendMask.Uniform(0.5f)),
                waterMask = WaterMask(style = 1),
            ),
            water = TINT,
        ),
    )
    val mixed = DoubleArray(3) { (GREY + RED[it]) / 2.0 }
    val waterColour = tintedGrey(mixed[0], mixed[1], mixed[2], TINT)
    var water = 0
    var land = 0
    for (row in 8 until WATER_READBACK_PIXELS step 8) {
        for (column in 8 until WATER_READBACK_PIXELS step 8) {
            val place = fixture.interiorPlaceOf(resolved, column, row) ?: continue
            when (classify(place)) {
                Surface.WATER -> {
                    water += 1
                    assertNear(frame.pixel(column, row), waterColour, "blended water at ($column, $row) $place")
                }
                Surface.LAND -> {
                    land += 1
                    assertNear(frame.pixel(column, row), mixed, "blended land at ($column, $row) $place")
                }
                Surface.COAST -> Unit
            }
        }
    }
    assertTrue(water >= 40 && land >= 40, "the camera must see both water and land: $water water, $land land samples")
}

/**
 * ADR 0107's detail, over the red basemap, whose luminance is far from mid-grey so `2Y` is far from 1:
 * at detail `0` interior water is the tint itself, at `0.5` the tint times `mix(1, 2Y, 0.5)`, and at
 * the default `1` ADR 0098's `tint * 2Y`. Land stays red in all three.
 */
private suspend fun assertDetailFlattensTheImagery(fixture: WaterFixture) {
    val camera = globeCamera(5.0, WATER_EAST)
    val resolved = fixture.resolveGlobe(camera)
    val redMasked = BasemapSelection(style = 2, waterMask = WaterMask(style = 1))
    val luminance = (0.2126 * RED[0] + 0.7152 * RED[1] + 0.0722 * RED[2]) / 255.0
    val tint = doubleArrayOf(TINT.red.toDouble(), TINT.green.toDouble(), TINT.blue.toDouble())
    var water = 0
    var land = 0
    for (detail in listOf(0f, 0.5f, 1f)) {
        val treatment = WaterTreatment(TINT.red, TINT.green, TINT.blue, detail = detail)
        val frame = fixture.render(globePlan(fixture, camera, basemap = redMasked, water = treatment))
        val scale = 1.0 + (2.0 * luminance - 1.0) * detail
        val expected = DoubleArray(3) { minOf(tint[it] * scale, 1.0) * 255.0 }
        for (row in 8 until WATER_READBACK_PIXELS step 8) {
            for (column in 8 until WATER_READBACK_PIXELS step 8) {
                val place = fixture.interiorPlaceOf(resolved, column, row) ?: continue
                when (classify(place)) {
                    Surface.WATER -> {
                        water += 1
                        assertNear(frame.pixel(column, row), expected, "detail $detail water at ($column, $row) $place")
                    }
                    Surface.LAND -> {
                        land += 1
                        assertNear(frame.pixel(column, row), RED.map { it.toDouble() }.toDoubleArray(), "detail $detail land at ($column, $row)")
                    }
                    Surface.COAST -> Unit
                }
            }
        }
    }
    assertTrue(water >= 120 && land >= 120, "the camera must see both water and land: $water water, $land land samples")
}

/**
 * ADR 0107's shallows on style 4, the grey basemap over a DEM that is [SHALLOW_METRES] deep west of
 * [SHELF_EDGE] and [DEEP_METRES] deep east of it, floored at sea level so the globe stays a sphere:
 * interior water over the shelf is the shallow colour blended a smoothstep's worth toward the tint,
 * over the deep water it is the tint, and land is grey. The same treatment on the flat grey style,
 * which has no DEM, draws exactly the plain tint -- the shallows are read only where a DEM displaces
 * the ground.
 */
private suspend fun assertShallowsFollowTheDepth(fixture: WaterFixture) {
    val camera = globeCamera(5.0, SHELF_EDGE + 20.0)
    val resolved = fixture.resolveGlobe(camera)
    val shallows = WaterShallows(red = 0.9f, green = 0.8f, blue = 0.2f, depthMetres = 1000f)
    val treatment = WaterTreatment(TINT.red, TINT.green, TINT.blue, detail = 0f, shallows = shallows)
    val terrainMasked = BasemapSelection(style = 4, waterMask = WaterMask(style = 1))
    val frame = fixture.render(globePlan(fixture, camera, basemap = terrainMasked, water = treatment, floorMetres = 0.0))
    val t = smoothstep(0.0, shallows.depthMetres.toDouble(), -SHALLOW_METRES)
    val shelf = doubleArrayOf(
        shallows.red + (TINT.red - shallows.red) * t,
        shallows.green + (TINT.green - shallows.green) * t,
        shallows.blue + (TINT.blue - shallows.blue) * t,
    ).map { it * 255.0 }.toDoubleArray()
    val deep = doubleArrayOf(TINT.red * 255.0, TINT.green * 255.0, TINT.blue * 255.0)
    var shelfSamples = 0
    var deepSamples = 0
    var land = 0
    for (row in 8 until WATER_READBACK_PIXELS step 8) {
        for (column in 8 until WATER_READBACK_PIXELS step 8) {
            val place = fixture.interiorPlaceOf(resolved, column, row) ?: continue
            when (classify(place)) {
                Surface.WATER -> when {
                    place.longitude < SHELF_EDGE - SHELF_MARGIN -> {
                        shelfSamples += 1
                        assertNear(frame.pixel(column, row), shelf, "shelf water at ($column, $row) $place")
                    }
                    place.longitude > SHELF_EDGE + SHELF_MARGIN -> {
                        deepSamples += 1
                        assertNear(frame.pixel(column, row), deep, "deep water at ($column, $row) $place")
                    }
                    else -> Unit
                }
                Surface.LAND -> {
                    land += 1
                    assertTrue(frame.pixel(column, row).isGrey(GREY, 1), "land at ($column, $row) must stay grey: ${frame.pixel(column, row).describe()}")
                }
                Surface.COAST -> Unit
            }
        }
    }
    assertTrue(shelfSamples >= 20 && deepSamples >= 20 && land >= 20, "the camera must see shelf, deep water and land: $shelfSamples, $deepSamples, $land")
    val flatMasked = BasemapSelection(style = 0, waterMask = WaterMask(style = 1))
    val flatShallows = fixture.render(globePlan(fixture, camera, basemap = flatMasked, water = treatment))
    val flatTint = fixture.render(
        globePlan(fixture, camera, basemap = flatMasked, water = WaterTreatment(TINT.red, TINT.green, TINT.blue, detail = 0f)),
    )
    assertSameBytes(flatTint, flatShallows, "shallows on a frame with no DEM")
}

/**
 * ADR 0112's smooth depth, on style 5: the grey basemap over a coarse DEM -- one 64-texel tile for the whole world
 * (`maxzoom` 0), so every ground tile reads it overzoomed and a texel spans 5.6 degrees of longitude and several
 * ground cells -- whose depth falls linearly with longitude, by
 * [RAMP_METRES_PER_DEGREE] from sea level at [WATER_WEST]. Interpolating between texel centres reproduces a linear
 * ramp exactly, so every interior water pixel must read the shallows blend at its own longitude's depth. A depth
 * read from one texel per vertex instead holds a texel's value across the cells inside it and steps at its edge:
 * up to half a texel (tens of metres here) off, which is the blocky shelf edge the reference recreation showed.
 */
private suspend fun assertShallowsInterpolateTheDepth(fixture: WaterFixture) {
    val camera = globeCamera(5.0, -120.0)
    val resolved = fixture.resolveGlobe(camera)
    val shallows = WaterShallows(red = 0.9f, green = 0.8f, blue = 0.2f, depthMetres = 600f)
    val treatment = WaterTreatment(TINT.red, TINT.green, TINT.blue, detail = 0f, shallows = shallows)
    val frame = fixture.render(
        globePlan(fixture, camera, basemap = BasemapSelection(style = 5, waterMask = WaterMask(style = 1)), water = treatment, floorMetres = 0.0),
    )
    var samples = 0
    var worst = 0.0
    var worstAt = ""
    for (row in 4 until WATER_READBACK_PIXELS step 4) {
        for (column in 4 until WATER_READBACK_PIXELS step 4) {
            val place = fixture.interiorPlaceOf(resolved, column, row) ?: continue
            if (classify(place) != Surface.WATER || place.longitude > -95.0) continue
            val t = smoothstep(0.0, shallows.depthMetres.toDouble(), rampDepthMetres(place.longitude))
            val expected = doubleArrayOf(
                shallows.red + (TINT.red - shallows.red) * t,
                shallows.green + (TINT.green - shallows.green) * t,
                shallows.blue + (TINT.blue - shallows.blue) * t,
            ).map { it * 255.0 }.toDoubleArray()
            val measured = frame.pixel(column, row)
            val off = (0 until 3).maxOf { abs(measured[it] - expected[it]) }
            if (off > worst) {
                worst = off
                worstAt = "($column, $row) $place measured ${measured.describe()} predicted " +
                    "(${expected[0].roundToInt()},${expected[1].roundToInt()},${expected[2].roundToInt()})"
            }
            samples += 1
        }
    }
    assertTrue(samples >= 200, "the camera must see the shelf's slope: $samples samples")
    assertTrue(worst <= PREDICTION_TOLERANCE, "shelf water must follow the interpolated depth; worst $worst at $worstAt")
}

/**
 * ADR 0114's bathymetry ramp on style 5's linear depth: four stops of very different colours over the 0..1100 m the
 * camera sees, so every interior water pixel must read the stops' piecewise-linear blend at its own longitude's
 * depth (detail 0, so the flat ramp colour). With shallows as well, the shallows blend from their colour toward
 * the ramp's by their smoothstep. On the flat style, which has no DEM, the ramp draws the plain tint byte for byte.
 */
private suspend fun assertBathymetryFollowsTheDepth(fixture: WaterFixture) {
    val camera = globeCamera(5.0, -120.0)
    val resolved = fixture.resolveGlobe(camera)
    val ramp = WaterBathymetry(
        listOf(
            WaterDepthStop(100f, 0.9f, 0.2f, 0.1f),
            WaterDepthStop(400f, 0.1f, 0.8f, 0.2f),
            WaterDepthStop(700f, 0.2f, 0.3f, 0.9f),
            WaterDepthStop(1000f, 0.8f, 0.8f, 0.8f),
        ),
    )
    fun rampAt(depth: Double): DoubleArray {
        val stops = ramp.stops
        var colour = doubleArrayOf(stops[0].red.toDouble(), stops[0].green.toDouble(), stops[0].blue.toDouble())
        for (i in 1 until stops.size) {
            val t = ((depth - stops[i - 1].depthMetres) / (stops[i].depthMetres - stops[i - 1].depthMetres)).coerceIn(0.0, 1.0)
            val below = doubleArrayOf(stops[i].red.toDouble(), stops[i].green.toDouble(), stops[i].blue.toDouble())
            colour = DoubleArray(3) { colour[it] + (below[it] - colour[it]) * t }
        }
        return colour
    }
    val shallows = WaterShallows(red = 1f, green = 1f, blue = 0f, depthMetres = 250f)
    val plain = WaterTreatment(TINT.red, TINT.green, TINT.blue, detail = 0f, bathymetry = ramp)
    val shallowed = WaterTreatment(TINT.red, TINT.green, TINT.blue, detail = 0f, shallows = shallows, bathymetry = ramp)
    for ((treatment, withShallows) in listOf(plain to false, shallowed to true)) {
        val frame = fixture.render(
            globePlan(fixture, camera, basemap = BasemapSelection(style = 5, waterMask = WaterMask(style = 1)), water = treatment, floorMetres = 0.0),
        )
        var samples = 0
        var worst = 0.0
        var worstAt = ""
        for (row in 4 until WATER_READBACK_PIXELS step 4) {
            for (column in 4 until WATER_READBACK_PIXELS step 4) {
                val place = fixture.interiorPlaceOf(resolved, column, row) ?: continue
                if (classify(place) != Surface.WATER || place.longitude > -95.0) continue
                val depth = rampDepthMetres(place.longitude)
                var colour = rampAt(depth)
                if (withShallows) {
                    val t = smoothstep(0.0, shallows.depthMetres.toDouble(), depth)
                    val shallow = doubleArrayOf(shallows.red.toDouble(), shallows.green.toDouble(), shallows.blue.toDouble())
                    colour = DoubleArray(3) { shallow[it] + (colour[it] - shallow[it]) * t }
                }
                val expected = colour.map { it * 255.0 }.toDoubleArray()
                val measured = frame.pixel(column, row)
                val off = (0 until 3).maxOf { abs(measured[it] - expected[it]) }
                if (off > worst) {
                    worst = off
                    worstAt = "($column, $row) $place measured ${measured.describe()} predicted " +
                        "(${expected[0].roundToInt()},${expected[1].roundToInt()},${expected[2].roundToInt()})"
                }
                samples += 1
            }
        }
        assertTrue(samples >= 200, "the camera must see the ramp's slope: $samples samples")
        assertTrue(
            worst <= PREDICTION_TOLERANCE,
            "water must follow the bathymetry ramp (shallows $withShallows); worst $worst at $worstAt",
        )
    }
    val flatMasked = BasemapSelection(style = 0, waterMask = WaterMask(style = 1))
    val flatRamp = fixture.render(globePlan(fixture, camera, basemap = flatMasked, water = plain))
    val flatTint = fixture.render(
        globePlan(fixture, camera, basemap = flatMasked, water = WaterTreatment(TINT.red, TINT.green, TINT.blue, detail = 0f)),
    )
    assertSameBytes(flatTint, flatRamp, "a bathymetry ramp on a frame with no DEM")
}

/** Style 5's depth below sea level at [longitude]: a linear ramp from [WATER_WEST]. */
private fun rampDepthMetres(longitude: Double): Double = (longitude - WATER_WEST) * RAMP_METRES_PER_DEGREE

private fun smoothstep(edge0: Double, edge1: Double, x: Double): Double {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)
}

// ---- the arithmetic ----------------------------------------------------------------------------------

/** ADR 0098's treatment of an opaque colour, in 0..255: `min(tint * 2 * Y, 1)` at full strength. */
private fun tintedGrey(red: Double, green: Double, blue: Double, tint: WaterTreatment): DoubleArray {
    val luminance = (0.2126 * red + 0.7152 * green + 0.0722 * blue) / 255.0
    val water = doubleArrayOf(tint.red.toDouble(), tint.green.toDouble(), tint.blue.toDouble())
        .map { minOf(it * 2.0 * luminance, 1.0) }
    val base = doubleArrayOf(red, green, blue)
    return DoubleArray(3) { base[it] / 255.0 + (water[it] - base[it] / 255.0) * tint.strength }.map { it * 255.0 }.toDoubleArray()
}

private enum class Surface { WATER, LAND, COAST }

private class Place(val latitude: Double, val longitude: Double) {
    override fun toString(): String = "(lat ${(latitude * 10).roundToInt() / 10.0}, lon ${(longitude * 10).roundToInt() / 10.0})"
}

/** Water and land at least two degrees from either coast; the rest is coast. */
private fun classify(place: Place): Surface {
    val inside = place.longitude > WATER_WEST + 2 && place.longitude < WATER_EAST - 2
    val outside = place.longitude > WATER_EAST + 2 || place.longitude < WATER_WEST - 2
    return when {
        inside -> Surface.WATER
        outside -> Surface.LAND
        else -> Surface.COAST
    }
}

// ---- ADR 0113: rippled water ------------------------------------------------------------------------

private val WAVE_LIGHT = Lighting(
    LightAnchor.Camera(Vector3(-0.7, 0.2, 1.0)),
    ambient = 0.4f,
    diffuse = 0.4f,
    specular = Specular(strength = 0.4f, shininess = 32f),
)

/** Waves of strength zero, and a glint direction equal to the frame's light, are the glinting frame to the byte. */
private suspend fun assertCalmWavesAreIdentity(fixture: WaterFixture) {
    val camera = globeCamera(0.0, 0.0)
    val glinting = fixture.render(globePlan(fixture, camera, lighting = WAVE_LIGHT, basemap = MASK, water = TINT))
    val calm = fixture.render(
        globePlan(
            fixture, camera, lighting = WAVE_LIGHT, basemap = MASK,
            water = TINT.withWaves(WaterWaves(strength = 0f, wavelengthMetres = 1_000_000f, speedMetresPerSecond = 9f, timeSeconds = 3.0)),
        ),
    )
    assertSameBytes(glinting, calm, "waves of strength zero")
    val sameDirection = fixture.render(
        globePlan(
            fixture, camera, basemap = MASK, water = TINT,
            lighting = WAVE_LIGHT.withSpecular(Specular(0.4f, 32f, direction = Vector3(-0.7, 0.2, 1.0))),
        ),
    )
    assertSameBytes(glinting, sameDirection, "a glint direction equal to the light's")
    // And an unlit frame ignores waves altogether: they tilt only the glint.
    val unlit = fixture.render(globePlan(fixture, camera, basemap = MASK, water = TINT))
    val unlitWaves = fixture.render(
        globePlan(fixture, camera, basemap = MASK, water = TINT.withWaves(WaterWaves(0.5f, 1_000_000f))),
    )
    assertSameBytes(unlit, unlitWaves, "waves on an unlit frame")
}

/** A glint direction is mirrored instead of the light: the peak lands where the override predicts. */
private suspend fun assertGlintDirectionMovesThePeak(fixture: WaterFixture) {
    val camera = globeCamera(0.0, 0.0)
    val resolved = fixture.resolveGlobe(camera)
    val glintLight = Vector3(-0.3, -0.35, 1.0)
    val lighting = WAVE_LIGHT.withSpecular(Specular(0.4f, 32f, direction = glintLight))
    val plain = fixture.render(globePlan(fixture, camera, lighting = WAVE_LIGHT.withSpecular(null)))
    val glinting = fixture.render(globePlan(fixture, camera, lighting = lighting, basemap = MASK))
    var predicted = Triple(-1, -1, -1.0)
    var measured = Triple(-1, -1, -1)
    for (row in 0 until WATER_READBACK_PIXELS) {
        for (column in 0 until WATER_READBACK_PIXELS) {
            val place = fixture.placeOf(resolved, column, row) ?: continue
            if (classify(place) == Surface.WATER) {
                val glint = fixture.predictedGlint(resolved, lighting, column, row)
                if (glint > predicted.third) predicted = Triple(column, row, glint)
            }
            val added = glinting.pixel(column, row)[0] - plain.pixel(column, row)[0]
            if (added > measured.third) measured = Triple(column, row, added)
        }
    }
    println("RenG water readback: glint direction predicted peak $predicted, measured $measured")
    assertTrue(predicted.third > 0.3, "the fixture's predicted peak must be a strong glint: $predicted")
    val distance = sqrt(
        ((measured.first - predicted.first).toDouble()).pow(2) + ((measured.second - predicted.second).toDouble()).pow(2),
    )
    assertTrue(distance <= 3.0, "the glint must peak where its own direction predicts: measured $measured, predicted $predicted")
    // The light's own mirror point is far from it, so a test that still mirrored the light would fail here.
    var lightPeak = Triple(-1, -1, -1.0)
    for (row in 0 until WATER_READBACK_PIXELS) {
        for (column in 0 until WATER_READBACK_PIXELS) {
            val place = fixture.placeOf(resolved, column, row) ?: continue
            if (classify(place) != Surface.WATER) continue
            val glint = fixture.predictedGlint(resolved, WAVE_LIGHT, column, row)
            if (glint > lightPeak.third) lightPeak = Triple(column, row, glint)
        }
    }
    val apart = sqrt(((lightPeak.first - predicted.first).toDouble()).pow(2) + ((lightPeak.second - predicted.second).toDouble()).pow(2))
    assertTrue(apart > 20.0, "the fixture must separate the two mirror points: light $lightPeak, glint $predicted")
}

/**
 * Waves a few pixels long break the glint up: around the flat glint's peak the waved frame varies from pixel to
 * pixel far more than the smooth lobe does, while every land pixel is the flat-glint frame's to within one level.
 */
private suspend fun assertWavesTextureTheGlint(fixture: WaterFixture) {
    val camera = globeCamera(0.0, 0.0)
    val resolved = fixture.resolveGlobe(camera)
    val flat = fixture.render(globePlan(fixture, camera, lighting = WAVE_LIGHT, basemap = MASK, water = TINT))
    val waved = fixture.render(
        globePlan(
            fixture, camera, lighting = WAVE_LIGHT, basemap = MASK,
            water = TINT.withWaves(WaterWaves(strength = 0.25f, wavelengthMetres = 1_500_000f)),
        ),
    )
    var peak = Triple(-1, -1, -1.0)
    var worstLand = 0
    var landSamples = 0
    for (row in 0 until WATER_READBACK_PIXELS) {
        for (column in 0 until WATER_READBACK_PIXELS) {
            val place = fixture.placeOf(resolved, column, row) ?: continue
            when (classify(place)) {
                Surface.WATER -> {
                    val glint = fixture.predictedGlint(resolved, WAVE_LIGHT, column, row)
                    if (glint > peak.third) peak = Triple(column, row, glint)
                }
                Surface.LAND -> {
                    landSamples += 1
                    for (channel in 0 until 3) {
                        worstLand = max(worstLand, abs(waved.pixel(column, row)[channel] - flat.pixel(column, row)[channel]))
                    }
                }
                Surface.COAST -> Unit
            }
        }
    }
    val flatRoughness = neighbourRoughness(flat, peak.first, peak.second, radius = 24)
    val wavedRoughness = neighbourRoughness(waved, peak.first, peak.second, radius = 24)
    println(
        "RenG water readback: waves around the glint peak $peak: pixel-to-pixel roughness flat $flatRoughness, " +
            "waved $wavedRoughness; worst land difference $worstLand over $landSamples pixels",
    )
    assertTrue(landSamples > 1000, "the camera must see land: $landSamples pixels")
    assertTrue(worstLand <= 1, "waves must not touch land: worst channel difference $worstLand")
    assertTrue(
        wavedRoughness > 4.0 * flatRoughness + 2.0,
        "waves must break the glint into texture: roughness flat $flatRoughness, waved $wavedRoughness",
    )
}

/**
 * Waves far finer than a pixel average away in the mip chain; their variance widens the glint. The lobe's peak
 * falls and the area it lights grows, against the same frame drawn flat.
 */
private suspend fun assertFineWavesWidenTheGlint(fixture: WaterFixture) {
    val camera = globeCamera(0.0, 0.0)
    val plain = fixture.render(globePlan(fixture, camera, lighting = WAVE_LIGHT.withSpecular(null), basemap = MASK, water = TINT))
    val flat = fixture.render(globePlan(fixture, camera, lighting = WAVE_LIGHT, basemap = MASK, water = TINT))
    val fine = fixture.render(
        globePlan(
            fixture, camera, lighting = WAVE_LIGHT, basemap = MASK,
            water = TINT.withWaves(WaterWaves(strength = 0.2f, wavelengthMetres = 4_000f)),
        ),
    )
    fun lobe(frame: WaterFrame): Pair<Int, Int> {
        var peak = 0
        var lit = 0
        for (row in 0 until WATER_READBACK_PIXELS) {
            for (column in 0 until WATER_READBACK_PIXELS) {
                val added = frame.pixel(column, row)[0] - plain.pixel(column, row)[0]
                peak = max(peak, added)
                if (added >= 8) lit += 1
            }
        }
        return peak to lit
    }
    val (flatPeak, flatArea) = lobe(flat)
    val (finePeak, fineArea) = lobe(fine)
    println("RenG water readback: fine waves: flat glint peak $flatPeak over $flatArea pixels, waved peak $finePeak over $fineArea")
    assertTrue(flatPeak >= 60, "the flat glint must be strong: $flatPeak")
    assertTrue(finePeak < flatPeak - 10, "sub-pixel waves must lower the glint's peak: flat $flatPeak, waved $finePeak")
    assertTrue(fineArea > 3 * flatArea / 2, "sub-pixel waves must widen the glint: flat $flatArea pixels, waved $fineArea")
    val roughness = neighbourRoughness(fine, WATER_READBACK_PIXELS / 2, WATER_READBACK_PIXELS / 2, radius = 30)
    assertTrue(roughness < 2.0, "sub-pixel waves must average into a smooth sheen, not alias: roughness $roughness")
}

/** With a speed, a later time draws different water; without one, the time is ignored. */
private suspend fun assertWavesDriftWithTime(fixture: WaterFixture) {
    val camera = globeCamera(0.0, 0.0)
    suspend fun at(speed: Float, time: Double): WaterFrame = fixture.render(
        globePlan(
            fixture, camera, lighting = WAVE_LIGHT, basemap = MASK,
            water = TINT.withWaves(WaterWaves(0.25f, 1_500_000f, speedMetresPerSecond = speed, timeSeconds = time)),
        ),
    )
    assertSameBytes(at(0f, 0.0), at(0f, 7.5), "still waves at a later time")
    val before = at(20_000f, 0.0)
    val after = at(20_000f, 7.5)
    val differing = (0 until WATER_READBACK_PIXELS * WATER_READBACK_PIXELS).count { index ->
        val column = index % WATER_READBACK_PIXELS
        val row = index / WATER_READBACK_PIXELS
        abs(before.pixel(column, row)[0] - after.pixel(column, row)[0]) > 2
    }
    println("RenG water readback: moving waves: $differing pixels changed by more than 2 levels")
    assertTrue(differing > 200, "moving waves must move: $differing pixels changed")
}

/**
 * The mean absolute second difference of red along rows in a square around a pixel: zero on any linear ramp, so
 * a smooth glint lobe reads near zero and texture does not.
 */
private fun neighbourRoughness(frame: WaterFrame, column: Int, row: Int, radius: Int): Double {
    var sum = 0.0
    var count = 0
    for (r in (row - radius).coerceAtLeast(0)..(row + radius).coerceAtMost(WATER_READBACK_PIXELS - 1)) {
        for (c in (column - radius).coerceAtLeast(1) until (column + radius).coerceAtMost(WATER_READBACK_PIXELS - 1)) {
            val a = frame.pixel(c - 1, r)
            val b = frame.pixel(c, r)
            val d = frame.pixel(c + 1, r)
            if (a.contentEquals(ABSENT) || b.contentEquals(ABSENT) || d.contentEquals(ABSENT)) continue
            sum += abs(a[0] - 2 * b[0] + d[0])
            count += 1
        }
    }
    return if (count == 0) 0.0 else sum / count
}

private fun WaterTreatment.withWaves(waves: WaterWaves?): WaterTreatment =
    WaterTreatment(red, green, blue, strength, detail, shallows, waves, bathymetry)

// ---- the fixture -------------------------------------------------------------------------------------

private class WaterFixture(
    private val binding: GlBinding,
    private val renderer: Renderer,
    private val renderTarget: RenderTarget,
    private val targetFramebuffer: Int,
    private val diagnostics: MutableList<Diagnostic>,
    private val diagnosticsLock: PlatformLock,
) {
    private var frameIndex: Long = 0L

    fun nextFrameIndex(): Long = frameIndex++

    fun clearDiagnostics() = diagnosticsLock.withLock { diagnostics.clear() }

    fun diagnosticsWith(code: DiagnosticCode): List<Diagnostic> = diagnosticsLock.withLock { diagnostics.filter { it.code == code } }

    fun diagnosticCodes(): List<DiagnosticCode> = diagnosticsLock.withLock { diagnostics.map { it.code } }

    fun assertNoWaterDiagnostic(what: String) {
        val reported = diagnosticsWith(DiagnosticCode.WATER_MASK_INCOMPLETE)
        assertTrue(reported.isEmpty(), "$what must not report WATER_MASK_INCOMPLETE: $reported")
    }

    suspend fun render(plan: FramePlan): WaterFrame {
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFramebuffer)
        binding.disable(GL_SCISSOR_TEST)
        binding.colorMask(true, true, true, true)
        binding.viewport(0, 0, WATER_READBACK_PIXELS, WATER_READBACK_PIXELS)
        binding.clearColor(ABSENT[0] / 255f, ABSENT[1] / 255f, ABSENT[2] / 255f, ABSENT[3] / 255f)
        binding.clear(GL_COLOR_BUFFER_BIT)
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)

        val frame = renderer.prepare(plan)
        try {
            renderer.draw(frame, renderTarget)
        } finally {
            frame.close()
        }

        val pixels = ByteArray(WATER_READBACK_PIXELS * WATER_READBACK_PIXELS * 4)
        binding.bindFramebuffer(GL_READ_FRAMEBUFFER, targetFramebuffer)
        binding.readBuffer(GL_COLOR_ATTACHMENT0)
        binding.pixelStorei(GL_PACK_ALIGNMENT, 1)
        binding.readPixels(0, 0, WATER_READBACK_PIXELS, WATER_READBACK_PIXELS, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        binding.bindFramebuffer(GL_READ_FRAMEBUFFER, 0)
        return WaterFrame(pixels)
    }

    fun resolveGlobe(camera: Camera): ResolvedGlobeCamera =
        (
            resolveGlobeCamera(camera, OutputPixelSize(WATER_READBACK_PIXELS, WATER_READBACK_PIXELS))
                as SpatialOutcome.Success<ResolvedGlobeCamera>
            ).value

    private fun normalAt(camera: ResolvedGlobeCamera, column: Int, row: Int): DoubleVector3? {
        val hit = physicalPixelGlobeRay(camera, column, WATER_READBACK_PIXELS - 1 - row)
        if (hit !is GlobeRayResult.Hit) return null
        return unitSphereDirection(hit.point.x, hit.point.y.coerceIn(0.0, 1.0))
    }

    /**
     * [placeOf], for a pixel at least four pixels inside the disc. The tessellated globe's limb sits a
     * little inside the exact sphere's, so a pixel the ray cast puts on the very edge may carry no
     * ground in any frame; that is the globe ground's business, not the water's.
     */
    fun interiorPlaceOf(camera: ResolvedGlobeCamera, column: Int, row: Int): Place? {
        for ((dx, dy) in listOf(4 to 0, -4 to 0, 0 to 4, 0 to -4)) {
            val c = column + dx
            val r = row + dy
            if (c !in 0 until WATER_READBACK_PIXELS || r !in 0 until WATER_READBACK_PIXELS) return null
            if (normalAt(camera, c, r) == null) return null
        }
        return placeOf(camera, column, row)
    }

    /** Where pixel ([column], [row]) (bottom-up) lands on the globe, or `null` off the disc. */
    fun placeOf(camera: ResolvedGlobeCamera, column: Int, row: Int): Place? {
        val normal = normalAt(camera, column, row) ?: return null
        return Place(asin(normal.z.coerceIn(-1.0, 1.0)) * 180.0 / PI, atan2(normal.y, normal.x) * 180.0 / PI)
    }

    private class ViewGeometry(
        val normal: DoubleVector3,
        val toEye: DoubleVector3,
        val light: DoubleVector3,
        /** ADR 0113's glint light, when the specular names one. */
        val glint: DoubleVector3? = null,
    )

    private fun viewGeometry(camera: ResolvedGlobeCamera, lighting: Lighting, column: Int, row: Int): ViewGeometry {
        val normal = requireNotNull(normalAt(camera, column, row)) { "a predicted pixel must be on the globe" }
        val toView = camera.viewMatrix * camera.globeFixedToCameraRelative
        val surface = normal * camera.radiusLogicalPixels
        val position = DoubleVector3(
            toView.homogeneousRow(0, surface),
            toView.homogeneousRow(1, surface),
            toView.homogeneousRow(2, surface),
        )
        val anchor = lighting.anchor as LightAnchor.Camera
        return ViewGeometry(
            normal = unit(rotate(toView, normal)),
            toEye = unit(position * -1.0),
            light = unit(DoubleVector3(anchor.direction.x, anchor.direction.y, anchor.direction.z)),
            glint = lighting.specular?.direction?.let { unit(DoubleVector3(it.x, it.y, it.z)) },
        )
    }

    /** ADR 0098's Phong term at the pixel, before the mask and the clamp. */
    fun predictedGlint(camera: ResolvedGlobeCamera, lighting: Lighting, column: Int, row: Int): Double {
        val specular = requireNotNull(lighting.specular)
        val view = viewGeometry(camera, lighting, column, row)
        val light = view.glint ?: view.light
        val incidence = view.normal.dot(light)
        if (incidence <= 0.0) return 0.0
        val mirrored = light * -1.0 + view.normal * (2.0 * incidence)
        return specular.strength * max(mirrored.dot(view.toEye), 0.0).pow(specular.shininess.toDouble())
    }

    /** ADR 0097's light plus ADR 0098's glint on the grey ground, for a camera light with no limb or rim. */
    fun predictedLit(camera: ResolvedGlobeCamera, lighting: Lighting, column: Int, row: Int, water: Double): DoubleArray {
        val view = viewGeometry(camera, lighting, column, row)
        val softness = lighting.terminatorSoftness.toDouble()
        val diffuse = ((view.normal.dot(view.light) + softness) / (1.0 + softness)).coerceIn(0.0, 1.0)
        val shade = lighting.ambient + lighting.diffuse * diffuse
        val glint = predictedGlint(camera, lighting, column, row) * water
        val value = minOf(GREY / 255.0 * shade + glint, 1.0) * 255.0
        return doubleArrayOf(value, value, value)
    }
}

private class WaterFrame(val bytes: ByteArray) {
    /** One pixel, in `glReadPixels`' bottom-up rows. */
    fun pixel(column: Int, row: Int): IntArray {
        val offset = (row * WATER_READBACK_PIXELS + column) * 4
        return IntArray(4) { bytes[offset + it].toInt() and 0xff }
    }
}

private fun assertSameBytes(expected: WaterFrame, actual: WaterFrame, what: String) {
    val differing = expected.bytes.indices.count { expected.bytes[it] != actual.bytes[it] }
    assertTrue(differing == 0, "$what must equal the frame without it byte for byte; $differing bytes differ")
}

private fun assertNear(measured: IntArray, expected: DoubleArray, what: String) {
    val worst = (0 until 3).maxOf { abs(measured[it] - expected[it]) }
    assertTrue(
        worst <= PREDICTION_TOLERANCE && measured[3] == 255,
        "$what: measured ${measured.describe()}, predicted " +
            "(${expected[0].roundToInt()},${expected[1].roundToInt()},${expected[2].roundToInt()})",
    )
}

private fun rotate(matrix: DoubleMatrix4, vector: DoubleVector3): DoubleVector3 = DoubleVector3(
    matrix[0, 0] * vector.x + matrix[0, 1] * vector.y + matrix[0, 2] * vector.z,
    matrix[1, 0] * vector.x + matrix[1, 1] * vector.y + matrix[1, 2] * vector.z,
    matrix[2, 0] * vector.x + matrix[2, 1] * vector.y + matrix[2, 2] * vector.z,
)

private fun unit(vector: DoubleVector3): DoubleVector3 = vector * (1.0 / sqrt(vector.dot(vector)))

private fun IntArray.isGrey(level: Int, tolerance: Int): Boolean =
    abs(this[0] - level) <= tolerance && abs(this[1] - level) <= tolerance && abs(this[2] - level) <= tolerance &&
        this[3] == 255

private fun IntArray.describe(): String = "(${this[0]},${this[1]},${this[2]},${this[3]})"

private fun Lighting.withSpecular(specular: Specular?): Lighting = Lighting(
    anchor = anchor,
    ambient = ambient,
    diffuse = diffuse,
    terminatorSoftness = terminatorSoftness,
    limbDarkening = limbDarkening,
    rim = rim,
    fadeZooms = fadeZooms,
    specular = specular,
)

private fun WaterTreatment.withStrength(strength: Float): WaterTreatment = WaterTreatment(red, green, blue, strength)

private fun globeCamera(latitude: Double, longitude: Double, zoom: Double = 1.0): Camera =
    Camera(latitude, longitude, zoom, 0.0, 0.0)

private fun globePlan(
    fixture: WaterFixture,
    camera: Camera,
    lighting: Lighting? = null,
    basemap: BasemapSelection? = null,
    water: WaterTreatment? = null,
    floorMetres: Double? = null,
): FramePlan = FramePlan(
    frameIndex = fixture.nextFrameIndex(),
    camera = camera,
    projectionMode = ProjectionMode.GLOBE,
    drawLabels = false,
    basemap = basemap,
    lighting = lighting,
    water = water,
    terrainFloorMetres = floorMetres,
)

private fun createWaterTarget(binding: GlBinding): Int {
    val names = IntArray(1)
    binding.genTextures(1, names)
    val texture = names[0]
    binding.bindTexture(GL_TEXTURE_2D, texture)
    binding.texStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, WATER_READBACK_PIXELS, WATER_READBACK_PIXELS)
    binding.genFramebuffers(1, names)
    val framebuffer = names[0]
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer)
    binding.framebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0)
    assertTrue(
        binding.checkFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE,
        "the water readback target must be complete",
    )
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
    return framebuffer
}

private const val GREY_STYLE_URL: String = "https://styles.example/water-grey.json"
private const val MASK_STYLE_URL: String = "https://styles.example/water-mask.json"
private const val RED_STYLE_URL: String = "https://styles.example/water-red.json"
private const val BROKEN_MASK_STYLE_URL: String = "https://styles.example/water-broken-mask.json"
private const val MASK_TILE_PREFIX: String = "https://tiles.example/water-mask/"
private const val GREY_TILE_PREFIX: String = "https://tiles.example/water-grey/"
private const val RED_TILE_PREFIX: String = "https://tiles.example/water-red/"
private const val BROKEN_MASK_TILE_PREFIX: String = "https://tiles.example/water-broken/"
private const val TERRAIN_GREY_STYLE_URL: String = "https://styles.example/water-terrain-grey.json"
private const val WATER_DEM_PREFIX: String = "https://tiles.example/water-dem/"
private const val TERRAIN_RAMP_STYLE_URL: String = "https://styles.example/water-terrain-ramp.json"
private const val RAMP_DEM_PREFIX: String = "https://tiles.example/water-ramp-dem/"

/** Style 5's slope: metres of depth per degree east of [WATER_WEST]. */
private const val RAMP_METRES_PER_DEGREE: Double = 15.0

/** ADR 0107's fixture DEM: a shelf west of this longitude, deep ocean east of it, land past [WATER_EAST]. */
private const val SHELF_EDGE: Double = -30.0

/** Samples this close to [SHELF_EDGE] are left out: the depth is interpolated across a ground cell. */
private const val SHELF_MARGIN: Double = 10.0
private const val SHALLOW_METRES: Double = -50.0
private const val DEEP_METRES: Double = -4000.0
private const val LAND_METRES: Double = 100.0

/**
 * Style 4: the grey basemap with a 64-pixel Mapbox-encoded `raster-dem` source the top-level `terrain`
 * block names, at exaggeration 1. Its frames are floored at sea level, so the depth only colours.
 */
private val TERRAIN_GREY_STYLE_JSON: String =
    """{"version":8,"name":"reng-water-terrain-grey",""" +
        """"sources":{"s":{"type":"raster","tiles":["${GREY_TILE_PREFIX}{z}/{x}/{y}.png"],"tileSize":512},""" +
        """"dem":{"type":"raster-dem","tiles":["${WATER_DEM_PREFIX}{z}/{x}/{y}.png"],"tileSize":64,""" +
        """"encoding":"mapbox","minzoom":0,"maxzoom":22}},""" +
        """"terrain":{"source":"dem","exaggeration":1},""" +
        """"layers":[{"id":"bg","type":"background","paint":{"background-color":"#000000"}},""" +
        """{"id":"r","type":"raster","source":"s"}]}"""

/**
 * DEM tile `z/x/y`, 64 texels a side, Mapbox-encoded (`(metres + 10000) / 0.1` big-endian over red,
 * green and blue): each column carries [SHALLOW_METRES] west of [SHELF_EDGE], [DEEP_METRES] up to
 * [WATER_EAST] and [LAND_METRES] east of it, by the longitude of its centre. Rows do not matter.
 */
private fun waterDemPng(z: Int, x: Int): ByteArray {
    val side = 64
    val tiles = (1 shl z).toDouble()
    val rgba = ByteArray(side * side * 4)
    for (column in 0 until side) {
        val longitude = (x + (column + 0.5) / side) / tiles * 360.0 - 180.0
        val metres = when {
            longitude < SHELF_EDGE -> SHALLOW_METRES
            longitude < WATER_EAST -> DEEP_METRES
            else -> LAND_METRES
        }
        val packed = ((metres + 10000.0) / 0.1).roundToInt()
        for (row in 0 until side) {
            val offset = (row * side + column) * 4
            rgba[offset] = (packed ushr 16).toByte()
            rgba[offset + 1] = (packed ushr 8).toByte()
            rgba[offset + 2] = packed.toByte()
            rgba[offset + 3] = -1
        }
    }
    return rgbaPng(side, side, rgba)
}

/** Style 5: style 4 with the ramp DEM, served at zoom 0 only, so every ground tile overzooms it. */
private val TERRAIN_RAMP_STYLE_JSON: String = TERRAIN_GREY_STYLE_JSON
    .replace("reng-water-terrain-grey", "reng-water-terrain-ramp")
    .replace(WATER_DEM_PREFIX, RAMP_DEM_PREFIX)
    .replace("\"maxzoom\":22", "\"maxzoom\":0")

/** Ramp DEM tile `z/x/y`: each column carries [rampDepthMetres] at its centre's longitude, negated. */
private fun rampDemPng(z: Int, x: Int): ByteArray {
    val side = 64
    val tiles = (1 shl z).toDouble()
    val rgba = ByteArray(side * side * 4)
    for (column in 0 until side) {
        val longitude = (x + (column + 0.5) / side) / tiles * 360.0 - 180.0
        val packed = ((10000.0 - rampDepthMetres(longitude)) / 0.1).roundToInt()
        for (row in 0 until side) {
            val offset = (row * side + column) * 4
            rgba[offset] = (packed ushr 16).toByte()
            rgba[offset + 1] = (packed ushr 8).toByte()
            rgba[offset + 2] = packed.toByte()
            rgba[offset + 3] = -1
        }
    }
    return rgbaPng(side, side, rgba)
}

private fun rasterStyle(name: String, prefix: String, tileSize: Int): String =
    """{"version":8,"name":"$name",""" +
        """"sources":{"s":{"type":"raster","tiles":["$prefix{z}/{x}/{y}.png"],"tileSize":$tileSize}},""" +
        """"layers":[{"id":"bg","type":"background","paint":{"background-color":"#000000"}},""" +
        """{"id":"r","type":"raster","source":"s"}]}"""

/**
 * Mask tile `z/x/y`: 256 columns by four rows, each column white in proportion to how much of its
 * longitude span lies inside the water band -- so the meridian coasts are antialiased to one column at
 * every level -- and opaque throughout. Rows do not matter: the band holds at every latitude.
 */
private fun maskTilePng(z: Int, x: Int): ByteArray {
    val columns = 256
    val rows = 4
    val tiles = (1 shl z).toDouble()
    val rgba = ByteArray(columns * rows * 4)
    for (column in 0 until columns) {
        val west = (x + column / columns.toDouble()) / tiles * 360.0 - 180.0
        val east = (x + (column + 1) / columns.toDouble()) / tiles * 360.0 - 180.0
        val covered = (minOf(east, WATER_EAST) - maxOf(west, WATER_WEST)).coerceAtLeast(0.0) / (east - west)
        val value = (covered * 255.0).roundToInt().toByte()
        for (row in 0 until rows) {
            val offset = (row * columns + column) * 4
            rgba[offset] = value
            rgba[offset + 1] = value
            rgba[offset + 2] = value
            rgba[offset + 3] = -1
        }
    }
    return rgbaPng(columns, rows, rgba)
}

/** A truecolour-with-alpha PNG of [rgba] in one stored deflate block, as `StickerShaderReadbackSuite` builds one. */
private fun rgbaPng(width: Int, height: Int, rgba: ByteArray): ByteArray {
    val payload = ByteArray(height * (1 + width * 4))
    for (row in 0 until height) {
        rgba.copyInto(payload, row * (1 + width * 4) + 1, row * width * 4, (row + 1) * width * 4)
    }
    require(payload.size <= 0xffff) { "one stored block holds at most 65535 bytes" }
    var a = 1L
    var b = 0L
    for (byte in payload) {
        a = (a + (byte.toInt() and 0xff)) % 65521
        b = (b + a) % 65521
    }
    val adler = (b shl 16) or a
    val zlib = byteArrayOf(
        0x78, 0x01, 1,
        (payload.size and 0xff).toByte(), (payload.size ushr 8).toByte(),
        (payload.size.inv() and 0xff).toByte(), ((payload.size.inv() ushr 8) and 0xff).toByte(),
    ) + payload + ByteArray(4) { (adler ushr (24 - 8 * it)).toByte() }
    val header = ByteArray(13)
    writeBigEndian(header, 0, width.toLong())
    writeBigEndian(header, 4, height.toLong())
    header[8] = 8
    header[9] = 6
    return byteArrayOf(-0x77, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
        pngChunk("IHDR", header) + pngChunk("IDAT", zlib) + pngChunk("IEND", ByteArray(0))
}

private fun pngChunk(kind: String, payload: ByteArray): ByteArray {
    val kindBytes = kind.encodeToByteArray()
    val length = ByteArray(4).also { writeBigEndian(it, 0, payload.size.toLong()) }
    val crc = ByteArray(4).also { writeBigEndian(it, 0, pngCrc32(kindBytes + payload)) }
    return length + kindBytes + payload + crc
}

private fun writeBigEndian(target: ByteArray, offset: Int, value: Long) {
    for (index in 0 until 4) target[offset + index] = (value ushr (24 - 8 * index)).toByte()
}

private fun pngCrc32(bytes: ByteArray): Long {
    var crc = 0xffffffffL
    for (byte in bytes) {
        crc = crc xor (byte.toLong() and 0xff)
        repeat(8) { crc = if (crc and 1L != 0L) (crc ushr 1) xor 0xedb88320L else crc ushr 1 }
    }
    return crc xor 0xffffffffL
}

/** 2x2 opaque PNGs generated once with CPython's `zlib`/`struct`, as `LightingReadbackSuite`'s grey was. */
private val GREY_TILE_PNG: ByteArray =
    Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAEUlEQVR42mNoaGj4D8IMMAYAVvQJ/TakdjIAAAAASUVORK5CYII=")
private val WHITE_TILE_PNG: ByteArray =
    Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAADklEQVR4nGP4DwUMMAYAj4IP8TylVlEAAAAASUVORK5CYII=")
private val RED_TILE_PNG: ByteArray =
    Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAEUlEQVR4nGM4YWPzH4QZYAwAT6QI/d3jAgwAAAAASUVORK5CYII=")

private class WaterTransport : Transport {
    override suspend fun execute(request: TransportRequest): TransportResponse {
        val url = request.locator.value
        val (body, contentType) = when {
            url == GREY_STYLE_URL -> rasterStyle("reng-water-grey", GREY_TILE_PREFIX, 512).encodeToByteArray() to "application/json"
            url == RED_STYLE_URL -> rasterStyle("reng-water-red", RED_TILE_PREFIX, 512).encodeToByteArray() to "application/json"
            url == BROKEN_MASK_STYLE_URL ->
                rasterStyle("reng-water-broken", BROKEN_MASK_TILE_PREFIX, 256).encodeToByteArray() to "application/json"
            url == MASK_STYLE_URL -> rasterStyle("reng-water-mask", MASK_TILE_PREFIX, 256).encodeToByteArray() to "application/json"
            url == TERRAIN_GREY_STYLE_URL -> TERRAIN_GREY_STYLE_JSON.encodeToByteArray() to "application/json"
            url == TERRAIN_RAMP_STYLE_URL -> TERRAIN_RAMP_STYLE_JSON.encodeToByteArray() to "application/json"
            url.startsWith(RAMP_DEM_PREFIX) -> {
                val (z, x) = url.removePrefix(RAMP_DEM_PREFIX).split('/').let { it[0].toInt() to it[1].toInt() }
                rampDemPng(z, x) to "image/png"
            }
            url.startsWith(WATER_DEM_PREFIX) -> {
                val (z, x) = url.removePrefix(WATER_DEM_PREFIX).split('/').let { it[0].toInt() to it[1].toInt() }
                waterDemPng(z, x) to "image/png"
            }
            url.startsWith(MASK_TILE_PREFIX) -> {
                val (z, x) = url.removePrefix(MASK_TILE_PREFIX).split('/').let { it[0].toInt() to it[1].toInt() }
                maskTilePng(z, x) to "image/png"
            }
            url.startsWith(GREY_TILE_PREFIX) -> GREY_TILE_PNG to "image/png"
            url.startsWith(RED_TILE_PREFIX) -> RED_TILE_PNG to "image/png"
            url.startsWith(BROKEN_MASK_TILE_PREFIX) -> {
                // Western tiles are water; eastern tiles never arrive.
                val (z, x) = url.removePrefix(BROKEN_MASK_TILE_PREFIX).split('/').let { it[0].toInt() to it[1].toInt() }
                if (x < (1 shl z) / 2) {
                    WHITE_TILE_PNG to "image/png"
                } else {
                    return TransportResponse(statusCode = 404, body = ByteArray(0), metadata = TransportResponseMetadata(contentType = "text/plain"))
                }
            }
            else -> error("the water fixture serves no body for $url")
        }
        return TransportResponse(
            statusCode = 200,
            body = body,
            metadata = TransportResponseMetadata(contentType = contentType),
        )
    }
}
