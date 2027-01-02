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
import com.rohittp.reng.internal.projection.GeographicPosition
import com.rohittp.reng.internal.projection.GlobeRayResult
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.projection.ScreenProjection
import com.rohittp.reng.internal.projection.physicalPixelGlobeRay
import com.rohittp.reng.internal.projection.projectVisibleGeographicPosition
import com.rohittp.reng.internal.projection.resolveGlobeCamera
import com.rohittp.reng.internal.projection.unitSphereDirection
import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertTrue

/**
 * ADR 0097's gate: frames carrying a public `Lighting`, drawn through the public API, read back off a
 * real driver and asserted against arithmetic.
 *
 * **The basemap is one flat grey, and that is what makes every case measure the light.** Every tile
 * is the same opaque `(128, 128, 128)`, so an unlit ground is that grey at every pixel and any
 * departure from it is the lighting's doing -- imagery cannot hide a shading error or fake a
 * gradient. [assertTheFixtureIsFlatGreyUnlit] proves that premise before anything relies on it.
 *
 * **Most cases compare a measured pixel with a prediction computed here, in `Double`, from a ray cast
 * per pixel** ([physicalPixelGlobeRay]) and the formula ADR 0097 records. The prediction carries the
 * light into view space through `viewMatrix * globeFixedToCameraRelative`, not through the
 * east/north/up path the renderer uses, so a sign or axis error in either shows up as a disagreement
 * rather than cancelling. Each case also states its claim in screen terms -- "the light's side is
 * brighter" -- so that a prediction which shared a convention error with the renderer could not pass
 * it on its own.
 *
 * What it does **not** claim: anything about terrain-shaded lighting (no DEM in this fixture), blended
 * styles, or how good the studio look is; and nothing here compares against a stored image.
 */
internal suspend fun runLightingReadbackSuite(
    binding: GlBinding,
    probe: RenderContextProbe,
    dialect: ShaderDialect,
) {
    println("RenG lighting readback: driver=${binding.getString(GL_RENDERER)} dialect=$dialect")
    val target = createLightingTarget(binding)
    val renderer = createRenderer(
        RendererConfiguration(
            outputPixelSize = OutputPixelSize(LIGHTING_READBACK_PIXELS, LIGHTING_READBACK_PIXELS),
            transport = LightingTransport(),
            store = RecordingStyleStore(),
            basemapStyle = ResourceLocator(LIGHTING_STYLE_URL),
        ),
        binding,
        probe,
    )
    val failures = ArrayList<String>()
    suspend fun case(name: String, body: suspend () -> Unit) {
        try {
            body()
            println("RenG lighting readback: PASSED [$name]")
        } catch (error: AssertionError) {
            val message = error.message ?: error.toString()
            failures += "[$name] $message"
            println("RenG lighting readback FAILED [$name] $message")
        }
    }
    try {
        val fixture = LightingFixture(binding, renderer, renderer.mintRenderTarget(FramebufferName(target.toUInt())), target)
        case("the fixture is flat grey unlit") { assertTheFixtureIsFlatGreyUnlit(fixture) }
        case("a camera-anchored light keeps its limb on screen") { assertCameraAnchoredLightKeepsItsLimb(fixture) }
        case("a sun lights the subsolar side and leaves the far side at ambient") { assertSunLightsTheSubsolarSide(fixture) }
        case("limb darkening darkens the limb and not the centre") { assertLimbDarkening(fixture) }
        case("a rim adds colour at the limb only") { assertRimAtTheLimbOnly(fixture) }
        case("a faded-out frame is the unlit frame") { assertFadeEndsAtTheUnlitFrame(fixture) }
        case("globe and flat frames agree at the switch") { assertGlobeAndFlatAgreeAtTheSwitch(fixture) }
        case("a model is lit from the camera light's direction") { assertModelFollowsTheCameraLight(fixture) }
        case("a model beside the pole draws on a globe looking at the pole") { assertAModelBesideThePoleDraws(fixture) }
    } finally {
        renderer.close()
        binding.deleteFramebuffers(1, intArrayOf(target))
    }
    if (failures.isNotEmpty()) {
        throw AssertionError(
            "${failures.size} of $LIGHTING_CASE_COUNT lighting readback cases failed:\n" + failures.joinToString("\n"),
        )
    }
}

/**
 * 256, as `GlobeFrameReadbackSuite` explains: at zoom 1 the whole planet is a disc of radius about
 * 114.5 pixels in it, inscribed with the corners empty. Every globe camera below stays within about
 * 15 degrees of the equator so that neither polar cap -- which carries no tile -- reaches the disc.
 */
internal const val LIGHTING_READBACK_PIXELS: Int = 256

private const val LIGHTING_CASE_COUNT: Int = 9

/** The grey every tile is, and therefore what an unlit ground reads at every pixel. */
private const val GREY: Int = 128

/** The clear colour: a sentinel no lit or unlit grey can produce, so "nothing drew" is unambiguous. */
private val ABSENT: IntArray = intArrayOf(0, 96, 32, 255)

/**
 * How far a measured channel may sit from its prediction. Eight-bit quantisation of a `Float`
 * shading result is half a level; the rest is the difference between the driver's interpolated,
 * renormalised per-fragment normal and the exact sphere normal at the pixel centre, which near a limb
 * moves quickly with position.
 */
private const val PREDICTION_TOLERANCE: Double = 5.0

// ---- the cases --------------------------------------------------------------------------------------

/**
 * The premise of every other case: with no lighting, the disc is the tile grey everywhere and the
 * corners are the cleared sentinel. If tiles rendered any other colour, or the clear colour leaked
 * into the disc, a "brightness" below would be measuring the fixture.
 */
private suspend fun assertTheFixtureIsFlatGreyUnlit(fixture: LightingFixture) {
    val camera = globeCamera(latitude = 0.0, longitude = 0.0)
    val frame = fixture.render(globePlan(fixture.nextFrameIndex(), camera, lighting = null))
    val resolved = fixture.resolveGlobe(camera)
    val radius = fixture.discRadius(resolved)
    for (fraction in listOf(0.0, 0.5, 0.85)) {
        for (angle in listOf(0.0, 90.0, 180.0, 270.0)) {
            val (column, row) = discPixel(radius, fraction, angle)
            val pixel = frame.pixel(column, row)
            assertTrue(
                pixel.isGrey(GREY, 2),
                "unlit disc pixel at fraction $fraction angle $angle is ${pixel.describe()}, not grey $GREY",
            )
        }
    }
    assertTrue(frame.pixel(1, 1).contentEquals(ABSENT), "the frame's corner must stay the cleared sentinel")
}

/**
 * A camera-anchored light lights the limb on the light's own side of the screen, and keeps doing so
 * when the camera moves to a different latitude, longitude and bearing. A world-anchored light would
 * move its lit limb as the camera turned; this one must not.
 */
private suspend fun assertCameraAnchoredLightKeepsItsLimb(fixture: LightingFixture) {
    val lighting = Lighting(
        anchor = LightAnchor.Camera(Vector3(0.55, 0.68, -0.45)),
        ambient = 0.3f,
        diffuse = 0.7f,
    )
    // The light's direction on screen: up and to the right.
    val screenAngle = atan2Degrees(0.68, 0.55)
    for (camera in listOf(globeCamera(0.0, 0.0), globeCamera(12.0, 100.0, bearing = 40.0))) {
        val resolved = fixture.resolveGlobe(camera)
        val radius = fixture.discRadius(resolved)
        val frame = fixture.render(globePlan(fixture.nextFrameIndex(), camera, lighting))
        val (litColumn, litRow) = discPixel(radius, 0.9, screenAngle)
        val (darkColumn, darkRow) = discPixel(radius, 0.9, screenAngle + 180.0)
        val lit = frame.pixel(litColumn, litRow)
        val dark = frame.pixel(darkColumn, darkRow)
        assertTrue(
            lit[0] > dark[0] + 30,
            "camera $camera: the light-side limb ${lit.describe()} must be well above the far limb ${dark.describe()}",
        )
        fixture.assertMatchesPrediction(frame, resolved, lighting, litColumn, litRow, "light-side limb, $camera")
        fixture.assertMatchesPrediction(frame, resolved, lighting, darkColumn, darkRow, "far limb, $camera")
    }
}

/**
 * A sun over (0, 0) seen from above (0, 90): the subsolar side is the screen's left (west), lit and
 * matching the prediction; the right is past the terminator and reads the ambient term alone.
 */
private suspend fun assertSunLightsTheSubsolarSide(fixture: LightingFixture) {
    val lighting = Lighting(anchor = LightAnchor.Sun(0.0, 0.0), ambient = 0.25f, diffuse = 0.75f)
    val camera = globeCamera(latitude = 0.0, longitude = 90.0)
    val resolved = fixture.resolveGlobe(camera)
    val radius = fixture.discRadius(resolved)
    val frame = fixture.render(globePlan(fixture.nextFrameIndex(), camera, lighting))
    val (dayColumn, dayRow) = discPixel(radius, 0.6, 180.0)
    val (nightColumn, nightRow) = discPixel(radius, 0.6, 0.0)
    val day = frame.pixel(dayColumn, dayRow)
    val night = frame.pixel(nightColumn, nightRow)
    val ambientGrey = GREY * 0.25
    assertTrue(
        abs(night[0] - ambientGrey) <= 3.0 && night.isGrey(night[0], 1),
        "the night side ${night.describe()} must read the ambient grey ${ambientGrey.roundToInt()}",
    )
    assertTrue(day[0] > night[0] + 20, "the day side ${day.describe()} must be well above the night side")
    fixture.assertMatchesPrediction(frame, resolved, lighting, dayColumn, dayRow, "day side")
}

/** Limb darkening with no directional term: the centre keeps the grey, the limb falls as predicted. */
private suspend fun assertLimbDarkening(fixture: LightingFixture) {
    val lighting = Lighting(
        anchor = LightAnchor.Camera(Vector3(0.0, 0.0, 1.0)),
        ambient = 1f,
        diffuse = 0f,
        limbDarkening = LimbDarkening(strength = 0.8f, exponent = 1f),
    )
    val camera = globeCamera(latitude = 10.0, longitude = -40.0)
    val resolved = fixture.resolveGlobe(camera)
    val radius = fixture.discRadius(resolved)
    val frame = fixture.render(globePlan(fixture.nextFrameIndex(), camera, lighting))
    val centre = frame.pixel(LIGHTING_READBACK_PIXELS / 2, LIGHTING_READBACK_PIXELS / 2)
    val (edgeColumn, edgeRow) = discPixel(radius, 0.9, 135.0)
    val edge = frame.pixel(edgeColumn, edgeRow)
    assertTrue(centre.isGrey(GREY, 3), "the centre ${centre.describe()} must keep the grey: N.V is one there")
    assertTrue(edge[0] < centre[0] - 30, "the limb ${edge.describe()} must be well below the centre")
    fixture.assertMatchesPrediction(frame, resolved, lighting, edgeColumn, edgeRow, "darkened limb")
}

/** A red rim: the centre stays grey, the limb gains red and keeps its green and blue. */
private suspend fun assertRimAtTheLimbOnly(fixture: LightingFixture) {
    val lighting = Lighting(
        anchor = LightAnchor.Camera(Vector3(0.0, 0.0, 1.0)),
        ambient = 1f,
        diffuse = 0f,
        rim = Rim(red = 1f, green = 0f, blue = 0f, strength = 1f, exponent = 3f),
    )
    val camera = globeCamera(latitude = -5.0, longitude = 60.0)
    val resolved = fixture.resolveGlobe(camera)
    val radius = fixture.discRadius(resolved)
    val frame = fixture.render(globePlan(fixture.nextFrameIndex(), camera, lighting))
    val centre = frame.pixel(LIGHTING_READBACK_PIXELS / 2, LIGHTING_READBACK_PIXELS / 2)
    val (edgeColumn, edgeRow) = discPixel(radius, 0.93, 300.0)
    val edge = frame.pixel(edgeColumn, edgeRow)
    assertTrue(centre.isGrey(GREY, 3), "the centre ${centre.describe()} must carry no rim")
    assertTrue(edge[0] - edge[1] >= 20, "the limb ${edge.describe()} must gain red")
    assertTrue(abs(edge[1] - GREY) <= 3 && abs(edge[2] - GREY) <= 3, "the rim must add red only: ${edge.describe()}")
    fixture.assertMatchesPrediction(frame, resolved, lighting, edgeColumn, edgeRow, "rim")
}

/**
 * At `fadeZooms.end` the frame is **byte for byte** the unlit frame, and halfway through the fade a
 * dark-side pixel sits halfway between the unlit grey and the fully lit value.
 */
private suspend fun assertFadeEndsAtTheUnlitFrame(fixture: LightingFixture) {
    val lighting = Lighting(
        anchor = LightAnchor.Camera(Vector3(1.0, 0.0, 0.0)),
        ambient = 0.2f,
        diffuse = 0.8f,
        limbDarkening = LimbDarkening(0.5f),
        rim = Rim(0.2f, 0.6f, 1f, strength = 0.8f),
        fadeZooms = 0.5..1.0,
    )
    val atEnd = globeCamera(latitude = 5.0, longitude = 15.0, zoom = 1.0)
    val unlit = fixture.render(globePlan(fixture.nextFrameIndex(), atEnd, lighting = null))
    val faded = fixture.render(globePlan(fixture.nextFrameIndex(), atEnd, lighting))
    val differing = unlit.bytes.indices.count { unlit.bytes[it] != faded.bytes[it] }
    assertTrue(differing == 0, "a frame at fadeZooms.end must equal the unlit frame; $differing bytes differ")

    val halfway = globeCamera(latitude = 5.0, longitude = 15.0, zoom = 0.75)
    val resolved = fixture.resolveGlobe(halfway)
    val radius = fixture.discRadius(resolved)
    val frame = fixture.render(globePlan(fixture.nextFrameIndex(), halfway, lighting))
    // The far side from a light at screen right, where the full light would be ambient alone.
    val (column, row) = discPixel(radius, 0.5, 180.0)
    val measured = frame.pixel(column, row)
    assertTrue(
        measured[0] < GREY - 20,
        "halfway through the fade the dark side ${measured.describe()} must still be visibly lit",
    )
    fixture.assertMatchesPrediction(frame, resolved, lighting, column, row, "halfway through the fade", weight = 0.5)
}

/**
 * The projection switch: one camera at zoom 6, drawn as a globe and as a flat map under the same
 * camera-anchored light with limb darkening and a rim. Over a grid of pixels across the frame the two
 * agree to within a few levels, while the light itself moves those pixels well away from the unlit
 * grey and varies across the frame -- so the agreement is about the lighting, not about two grey
 * frames agreeing.
 */
private suspend fun assertGlobeAndFlatAgreeAtTheSwitch(fixture: LightingFixture) {
    val lighting = Lighting(
        anchor = LightAnchor.Camera(Vector3(0.55, 0.68, 0.45)),
        ambient = 0.45f,
        diffuse = 0.45f,
        terminatorSoftness = 0.2f,
        limbDarkening = LimbDarkening(strength = 0.6f, exponent = 0.7f),
        rim = Rim(0.3f, 0.5f, 1f, strength = 0.5f, exponent = 2f),
    )
    val camera = Camera(25.0, 30.0, SWITCH_ZOOM, 20.0, 30.0)
    val globe = fixture.render(globePlan(fixture.nextFrameIndex(), camera, lighting))
    val unlitGlobe = fixture.render(globePlan(fixture.nextFrameIndex(), camera, lighting = null))
    val flat = fixture.render(
        FramePlan(
            frameIndex = fixture.nextFrameIndex(),
            camera = camera,
            projectionMode = ProjectionMode.MERCATOR,
            drawLabels = false,
            lighting = lighting,
        ),
    )
    var worst = 0
    var lowest = 255
    var highest = 0
    var visiblyLit = 0
    var samples = 0
    val uncovered = ArrayList<String>()
    for (row in 8 until LIGHTING_READBACK_PIXELS - 8 step 18) {
        for (column in 8 until LIGHTING_READBACK_PIXELS - 8 step 18) {
            val onGlobe = globe.pixel(column, row)
            val onUnlitGlobe = unlitGlobe.pixel(column, row)
            val onFlat = flat.pixel(column, row)
            if (onGlobe.contentEquals(ABSENT) || onUnlitGlobe.contentEquals(ABSENT) || onFlat.contentEquals(ABSENT)) {
                // Known, and not the light's (ADR 0097, "Known"). On the Apple Software Renderer this
                // pitched zoom-6 globe frame intermittently leaves the frame's left edge (column 8,
                // rows 98/116/134) as the cleared sentinel, in a lit frame on one run and in the
                // unlit frame -- `lighting = null`, rendered just after the lit one -- on another,
                // while the lit frame beside it had ground; in other runs, six alternating unlit/lit
                // renders all covered it. Edge coverage that comes and goes regardless of lighting is
                // the globe ground's, so it is counted and bounded below rather than deciding this
                // case, and the unlit frame's reading is printed beside it as continuing evidence.
                uncovered += "($column, $row) globe ${onGlobe.describe()} unlit globe ${onUnlitGlobe.describe()} " +
                    "flat ${onFlat.describe()}"
                continue
            }
            for (channel in 0 until 3) worst = max(worst, abs(onGlobe[channel] - onFlat[channel]))
            lowest = min(lowest, onFlat[1])
            highest = max(highest, onFlat[1])
            if (abs(onFlat[1] - GREY) >= 8) visiblyLit += 1
            samples += 1
        }
    }
    println("RenG lighting readback: switch zoom $SWITCH_ZOOM worst globe/flat channel difference $worst over $samples pixels, green range $lowest..$highest")
    if (uncovered.isNotEmpty()) println("RenG lighting readback: switch samples without ground in some frame: $uncovered")
    assertTrue(uncovered.size * 20 <= samples, "at most one sample in twenty may lack ground: ${uncovered.size} did")
    assertTrue(worst <= 4, "globe and flat frames must agree at the switch: worst channel difference $worst")
    assertTrue(visiblyLit * 2 >= samples, "the light must move most samples off the grey: $visiblyLit of $samples did")
    assertTrue(highest - lowest >= 6, "the light must vary across the frame: green range $lowest..$highest")
}

/**
 * Two flat patches whose normals face screen-left and screen-right, lit by a camera light from the
 * right and then from the left: each time the patch facing the light reads `ambient + diffuse` and
 * the other `ambient`. And with no lighting both read ADR 0026's fixed light, unchanged.
 */
private suspend fun assertModelFollowsTheCameraLight(fixture: LightingFixture) {
    val camera = Camera(10.0, 20.0, 3.0, 0.0, 0.0)
    val leftColumn = (LIGHTING_READBACK_PIXELS / 2 - 0.55 * MODEL_SCALE).roundToInt()
    val rightColumn = (LIGHTING_READBACK_PIXELS / 2 + 0.55 * MODEL_SCALE).roundToInt()
    val row = LIGHTING_READBACK_PIXELS / 2
    suspend fun drawn(lighting: Lighting?): Pair<IntArray, IntArray> {
        val frame = fixture.render(
            FramePlan(
                frameIndex = fixture.nextFrameIndex(),
                camera = camera,
                drawBasemap = false,
                drawLabels = false,
                models = listOf(
                    Model(
                        placement = Placement(
                            positionMode = AnchoringMode.MAP,
                            position = Vector3(camera.latitude, camera.unwrappedLongitude, 0.0),
                            rotationMode = AnchoringMode.SCREEN,
                            rotation = Vector3(0.0, 0.0, 0.0),
                            scaleMode = AnchoringMode.SCREEN,
                            scale = MODEL_SCALE,
                        ),
                        glb = ResourceLocator(QUAD_PAIR_GLB_URL),
                    ),
                ),
                lighting = lighting,
            ),
        )
        return frame.pixel(leftColumn, row) to frame.pixel(rightColumn, row)
    }
    fun expectGrey(pixel: IntArray, shade: Double, what: String) {
        val expected = 255.0 * shade
        assertTrue(
            pixel.isGrey(pixel[0], 1) && abs(pixel[0] - expected) <= PREDICTION_TOLERANCE,
            "$what is ${pixel.describe()}, predicted grey ${expected.roundToInt()}",
        )
    }
    val fromRight = drawn(Lighting(LightAnchor.Camera(Vector3(1.0, 0.0, 1.0)), ambient = 0.2f, diffuse = 0.8f))
    expectGrey(fromRight.second, 1.0, "lit from the right, the right-facing patch")
    expectGrey(fromRight.first, 0.2, "lit from the right, the left-facing patch")
    val fromLeft = drawn(Lighting(LightAnchor.Camera(Vector3(-1.0, 0.0, 1.0)), ambient = 0.2f, diffuse = 0.8f))
    expectGrey(fromLeft.first, 1.0, "lit from the left, the left-facing patch")
    expectGrey(fromLeft.second, 0.2, "lit from the left, the right-facing patch")

    // ADR 0026: azimuth 335, elevation 45, so toward the light is (-0.299, 0.641, 0.707) in view space
    // at bearing 0 and pitch 0; against the patches' (-+0.707, 0, 0.707) normals, 0.35 + 0.65 * N.L.
    val adrLight = DoubleVector3(sin(335.0 * PI / 180.0) * cos(PI / 4.0), cos(335.0 * PI / 180.0) * cos(PI / 4.0), sin(PI / 4.0))
    val half = 1.0 / sqrt(2.0)
    val unlit = drawn(null)
    expectGrey(unlit.first, 0.35 + 0.65 * max(0.0, -half * adrLight.x + half * adrLight.z), "with no lighting, the left patch")
    expectGrey(unlit.second, 0.35 + 0.65 * max(0.0, half * adrLight.x + half * adrLight.z), "with no lighting, the right patch")
}

/**
 * ADR 0103: a globe camera may look at a pole and a model may stand past Mercator's limit. The camera is
 * at 90 N, zoom 1.4 -- so the scale is the limit's and the sphere's radius about 2,490 pixels -- and the
 * quad pair stands at 89 N, 90 degrees east of the camera's meridian, which a hand derivation puts
 * `R cos 89` (about 43 pixels) right of the centre at bearing 0. Both patches must draw there, lit by
 * ADR 0026's unlit-frame light exactly as [assertModelFollowsTheCameraLight] predicts for a flat frame --
 * screen-anchored rotation and scale make the two the same picture. Mercator refuses the same model under
 * `mapPosition.latitude`.
 */
private suspend fun assertAModelBesideThePoleDraws(fixture: LightingFixture) {
    val camera = Camera(90.0, 20.0, 1.4, 0.0, 0.0)
    val anchor = Vector3(89.0, 110.0, 0.0)
    val resolved = fixture.resolveGlobe(camera)
    val projected = projectVisibleGeographicPosition(resolved, GeographicPosition(anchor.x, anchor.y, anchor.z))
    assertTrue(projected is ScreenProjection.Projected, "the anchor at 89 N must project, gave $projected")
    val column = (projected as ScreenProjection.Projected).pixelX - 0.5
    val row = LIGHTING_READBACK_PIXELS - projected.pixelY - 0.5
    val centre = LIGHTING_READBACK_PIXELS / 2.0 - 0.5
    val arc = resolved.radiusLogicalPixels * cos(89.0 * PI / 180.0)
    assertTrue(
        abs(column - (centre + arc)) < 0.5 && abs(row - centre) < 0.5,
        "the anchor projects to ($column, $row); by hand it is ${centre + arc} right of a centre at $centre",
    )
    fun plan(mode: ProjectionMode, planCamera: Camera) = FramePlan(
        frameIndex = fixture.nextFrameIndex(),
        camera = planCamera,
        projectionMode = mode,
        drawBasemap = false,
        drawLabels = false,
        models = listOf(
            Model(
                placement = Placement(
                    positionMode = AnchoringMode.MAP,
                    position = anchor,
                    rotationMode = AnchoringMode.SCREEN,
                    rotation = Vector3(0.0, 0.0, 0.0),
                    scaleMode = AnchoringMode.SCREEN,
                    scale = MODEL_SCALE,
                ),
                glb = ResourceLocator(QUAD_PAIR_GLB_URL),
            ),
        ),
    )
    val frame = fixture.render(plan(ProjectionMode.GLOBE, camera))
    val left = frame.pixel((column - 0.55 * MODEL_SCALE).roundToInt(), row.roundToInt())
    val right = frame.pixel((column + 0.55 * MODEL_SCALE).roundToInt(), row.roundToInt())
    val adrLight = DoubleVector3(
        sin(335.0 * PI / 180.0) * cos(PI / 4.0),
        cos(335.0 * PI / 180.0) * cos(PI / 4.0),
        sin(PI / 4.0),
    )
    val half = 1.0 / sqrt(2.0)
    for ((pixel, shade) in listOf(
        left to 0.35 + 0.65 * max(0.0, -half * adrLight.x + half * adrLight.z),
        right to 0.35 + 0.65 * max(0.0, half * adrLight.x + half * adrLight.z),
    )) {
        val expected = 255.0 * shade
        assertTrue(
            pixel.isGrey(pixel[0], 1) && abs(pixel[0] - expected) <= PREDICTION_TOLERANCE,
            "a patch of the model at 89 N is ${pixel.describe()}, predicted grey ${expected.roundToInt()}",
        )
    }

    val refused = kotlin.test.assertFailsWith<RenGException> {
        fixture.render(plan(ProjectionMode.MERCATOR, Camera(80.0, 20.0, 1.4, 0.0, 0.0)))
    }
    assertTrue(
        refused.code == RenGErrorCode.INVALID_VALUE &&
            refused.diagnostics.single().fieldName == "mapPosition.latitude",
        "Mercator must refuse a model at 89 N under mapPosition.latitude, refused ${refused.code} " +
            refused.diagnostics.map { it.fieldName },
    )
}

private const val SWITCH_ZOOM: Double = 6.0
private const val MODEL_SCALE: Double = 40.0

// ---- the fixture -------------------------------------------------------------------------------------

private class LightingFixture(
    private val binding: GlBinding,
    private val renderer: Renderer,
    private val renderTarget: RenderTarget,
    private val targetFramebuffer: Int,
) {
    private var frameIndex: Long = 0L

    fun nextFrameIndex(): Long = frameIndex++

    suspend fun render(plan: FramePlan): LightingFrame {
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFramebuffer)
        binding.disable(GL_SCISSOR_TEST)
        binding.colorMask(true, true, true, true)
        binding.viewport(0, 0, LIGHTING_READBACK_PIXELS, LIGHTING_READBACK_PIXELS)
        binding.clearColor(ABSENT[0] / 255f, ABSENT[1] / 255f, ABSENT[2] / 255f, ABSENT[3] / 255f)
        binding.clear(GL_COLOR_BUFFER_BIT)
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)

        val frame = renderer.prepare(plan)
        try {
            renderer.draw(frame, renderTarget)
        } finally {
            frame.close()
        }

        val pixels = ByteArray(LIGHTING_READBACK_PIXELS * LIGHTING_READBACK_PIXELS * 4)
        binding.bindFramebuffer(GL_READ_FRAMEBUFFER, targetFramebuffer)
        binding.readBuffer(GL_COLOR_ATTACHMENT0)
        binding.pixelStorei(GL_PACK_ALIGNMENT, 1)
        binding.readPixels(0, 0, LIGHTING_READBACK_PIXELS, LIGHTING_READBACK_PIXELS, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        binding.bindFramebuffer(GL_READ_FRAMEBUFFER, 0)
        return LightingFrame(pixels)
    }

    fun resolveGlobe(camera: Camera): ResolvedGlobeCamera =
        (
            resolveGlobeCamera(camera, OutputPixelSize(LIGHTING_READBACK_PIXELS, LIGHTING_READBACK_PIXELS))
                as SpatialOutcome.Success<ResolvedGlobeCamera>
            ).value

    /** The disc's radius in pixels, from the ray cast along the centre row (pitch zero centres it). */
    fun discRadius(camera: ResolvedGlobeCamera): Double {
        val centre = LIGHTING_READBACK_PIXELS / 2
        var column = centre
        while (column < LIGHTING_READBACK_PIXELS && rayHit(camera, column, centre) != null) column += 1
        assertTrue(column < LIGHTING_READBACK_PIXELS, "the fixture's globe must fit inside the frame")
        return (column - centre).toDouble()
    }

    private fun rayHit(camera: ResolvedGlobeCamera, column: Int, row: Int): DoubleVector3? {
        val hit = physicalPixelGlobeRay(camera, column, LIGHTING_READBACK_PIXELS - 1 - row)
        if (hit !is GlobeRayResult.Hit) return null
        return unitSphereDirection(hit.point.x, hit.point.y.coerceIn(0.0, 1.0))
    }

    /**
     * ADR 0097's formula at pixel ([column], [row]), evaluated here in `Double` for a grey basemap.
     *
     * The light, the normal and the surface point are all carried into view space through
     * `viewMatrix * globeFixedToCameraRelative` -- the matrix the ground's own vertex stage projects
     * through -- and a sun's direction is the plain `(cos lat cos lon, cos lat sin lon, sin lat)`.
     */
    fun predicted(
        camera: ResolvedGlobeCamera,
        lighting: Lighting,
        column: Int,
        row: Int,
        weight: Double,
    ): DoubleArray {
        val normal = requireNotNull(rayHit(camera, column, row)) { "a predicted pixel must be on the globe" }
        val toView = camera.viewMatrix * camera.globeFixedToCameraRelative
        val surface = normal * camera.radiusLogicalPixels
        val position = DoubleVector3(
            toView.homogeneousRow(0, surface),
            toView.homogeneousRow(1, surface),
            toView.homogeneousRow(2, surface),
        )
        val viewNormal = rotate(toView, normal)
        val light = when (val anchor = lighting.anchor) {
            is LightAnchor.Camera -> unit(DoubleVector3(anchor.direction.x, anchor.direction.y, anchor.direction.z))
            is LightAnchor.Sun -> {
                val latitude = anchor.subsolarLatitude * PI / 180.0
                val longitude = anchor.subsolarLongitude * PI / 180.0
                unit(rotate(toView, DoubleVector3(cos(latitude) * cos(longitude), cos(latitude) * sin(longitude), sin(latitude))))
            }
        }
        val toEye = unit(position * -1.0)
        val softness = lighting.terminatorSoftness.toDouble()
        val diffuse = ((viewNormal.dot(light) + softness) / (1.0 + softness)).coerceIn(0.0, 1.0)
        val facing = viewNormal.dot(toEye).coerceIn(0.0, 1.0)
        val limb = lighting.limbDarkening?.let { 1.0 - it.strength + it.strength * facing.pow(it.exponent.toDouble()) } ?: 1.0
        val shade = (lighting.ambient + lighting.diffuse * diffuse) * limb
        val rim = lighting.rim
        val rimAmount = rim?.let { it.strength * (1.0 - facing).pow(it.exponent.toDouble()) } ?: 0.0
        val colour = DoubleArray(3) { channel ->
            val rimChannel = when (channel) {
                0 -> rim?.red ?: 0f
                1 -> rim?.green ?: 0f
                else -> rim?.blue ?: 0f
            }.toDouble()
            val lit = min(GREY / 255.0 * shade + rimChannel * rimAmount, 1.0)
            255.0 * (GREY / 255.0 + (lit - GREY / 255.0) * weight)
        }
        return colour
    }

    fun assertMatchesPrediction(
        frame: LightingFrame,
        camera: ResolvedGlobeCamera,
        lighting: Lighting,
        column: Int,
        row: Int,
        what: String,
        weight: Double = 1.0,
    ) {
        val expected = predicted(camera, lighting, column, row, weight)
        val measured = frame.pixel(column, row)
        val worst = (0 until 3).maxOf { abs(measured[it] - expected[it]) }
        assertTrue(
            worst <= PREDICTION_TOLERANCE,
            "$what at ($column, $row): measured ${measured.describe()}, predicted " +
                "(${expected[0].roundToInt()},${expected[1].roundToInt()},${expected[2].roundToInt()})",
        )
    }
}

private class LightingFrame(val bytes: ByteArray) {
    /** One pixel, in `glReadPixels`' bottom-up rows. */
    fun pixel(column: Int, row: Int): IntArray {
        val offset = (row * LIGHTING_READBACK_PIXELS + column) * 4
        return IntArray(4) { bytes[offset + it].toInt() and 0xff }
    }
}

private fun rotate(matrix: DoubleMatrix4, vector: DoubleVector3): DoubleVector3 = DoubleVector3(
    matrix[0, 0] * vector.x + matrix[0, 1] * vector.y + matrix[0, 2] * vector.z,
    matrix[1, 0] * vector.x + matrix[1, 1] * vector.y + matrix[1, 2] * vector.z,
    matrix[2, 0] * vector.x + matrix[2, 1] * vector.y + matrix[2, 2] * vector.z,
)

private fun unit(vector: DoubleVector3): DoubleVector3 = vector * (1.0 / sqrt(vector.dot(vector)))

private fun atan2Degrees(y: Double, x: Double): Double = kotlin.math.atan2(y, x) * 180.0 / PI

/**
 * The pixel at [fraction] of [radius] from the frame's centre, toward screen angle [angleDegrees]
 * (zero to the right, ninety up), in bottom-up rows.
 */
private fun discPixel(radius: Double, fraction: Double, angleDegrees: Double): Pair<Int, Int> {
    val centre = LIGHTING_READBACK_PIXELS / 2.0
    val angle = angleDegrees * PI / 180.0
    return Pair(
        (centre + cos(angle) * radius * fraction).toInt(),
        (centre + sin(angle) * radius * fraction).toInt(),
    )
}

private fun IntArray.isGrey(level: Int, tolerance: Int): Boolean =
    abs(this[0] - level) <= tolerance && abs(this[1] - level) <= tolerance && abs(this[2] - level) <= tolerance &&
        this[3] == 255

private fun IntArray.describe(): String = "(${this[0]},${this[1]},${this[2]},${this[3]})"

private fun globeCamera(
    latitude: Double,
    longitude: Double,
    bearing: Double = 0.0,
    zoom: Double = 1.0,
): Camera = Camera(latitude, longitude, zoom, bearing, 0.0)

private fun globePlan(frameIndex: Long, camera: Camera, lighting: Lighting?): FramePlan = FramePlan(
    frameIndex = frameIndex,
    camera = camera,
    projectionMode = ProjectionMode.GLOBE,
    drawLabels = false,
    lighting = lighting,
)

private fun createLightingTarget(binding: GlBinding): Int {
    val names = IntArray(1)
    binding.genTextures(1, names)
    val texture = names[0]
    binding.bindTexture(GL_TEXTURE_2D, texture)
    binding.texStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, LIGHTING_READBACK_PIXELS, LIGHTING_READBACK_PIXELS)
    binding.genFramebuffers(1, names)
    val framebuffer = names[0]
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer)
    binding.framebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0)
    assertTrue(
        binding.checkFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE,
        "the lighting readback target must be complete",
    )
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
    return framebuffer
}

private const val LIGHTING_STYLE_URL: String = "https://styles.example/lighting.json"
private const val LIGHTING_TILE_TEMPLATE: String = "https://tiles.example/lit/{z}/{x}/{y}.png"
private const val QUAD_PAIR_GLB_URL: String = "https://models.example/quad-pair.glb"

/** An opaque black background under one raster source whose every tile is [GREY_TILE_PNG]. */
private val LIGHTING_STYLE_JSON: String =
    """{"version":8,"name":"reng-lighting",""" +
        """"sources":{"s":{"type":"raster","tiles":["$LIGHTING_TILE_TEMPLATE"],"tileSize":512}},""" +
        """"layers":[{"id":"bg","type":"background","paint":{"background-color":"#000000"}},""" +
        """{"id":"r","type":"raster","source":"s"}]}"""

/**
 * A real 2x2 RGBA PNG of opaque `(128, 128, 128)`, generated once with CPython's `zlib`/`struct`
 * exactly as `GlobeFrameReadbackSuite` documents for its tiles. Nothing on the expected side decodes it.
 */
private val GREY_TILE_PNG: ByteArray =
    Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAEUlEQVR42mNoaGj4D8IMMAYAVvQJ/TakdjIAAAAASUVORK5CYII=")

private class LightingTransport : Transport {
    override suspend fun execute(request: TransportRequest): TransportResponse {
        val url = request.locator.value
        val (body, contentType) = when {
            url == LIGHTING_STYLE_URL -> LIGHTING_STYLE_JSON.encodeToByteArray() to "application/json"
            url == QUAD_PAIR_GLB_URL -> facingQuadPairGlb() to "model/gltf-binary"
            url.startsWith(LIGHTING_TILE_TEMPLATE.substringBefore("{z}")) -> GREY_TILE_PNG to "image/png"
            else -> error("the lighting fixture serves no body for $url")
        }
        return TransportResponse(
            statusCode = 200,
            body = body,
            metadata = TransportResponseMetadata(contentType = contentType),
        )
    }
}
