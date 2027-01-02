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
import com.rohittp.reng.internal.projection.ResolvedFrameCamera
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.projection.ResolvedMercatorCamera
import com.rohittp.reng.internal.projection.WORLD_CIRCUMFERENCE_METRES
import com.rohittp.reng.internal.projection.cameraRelativeLogicalPosition
import com.rohittp.reng.internal.projection.globeCameraRelativePosition
import com.rohittp.reng.internal.projection.physicalPixelGlobeRay
import com.rohittp.reng.internal.projection.projectMercator
import com.rohittp.reng.internal.projection.resolveGlobeCamera
import com.rohittp.reng.internal.projection.resolveMercatorCamera
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR 0099's gate: frames carrying a `Line3D`, drawn through the public API, read back off a real driver.
 *
 * No basemap is drawn, so the frame is the cleared sentinel wherever the line is not, and "the line drew
 * here" is unambiguous. Every position claim is predicted here, in `Double`, from the resolved camera's
 * own view-projection -- the projection of a point is shared with the Geometry path, which has its own
 * gates; what these cases measure is RenG's line vertex stage: extrusion, width, trimming, `t`, `s`,
 * occlusion and draw state.
 */
internal suspend fun runLine3DReadbackSuite(
    binding: GlBinding,
    probe: RenderContextProbe,
    dialect: ShaderDialect,
) {
    println("RenG line readback: driver=${binding.getString(GL_RENDERER)} dialect=$dialect")
    val target = createLineTarget(binding)
    val renderer = createRenderer(
        RendererConfiguration(
            outputPixelSize = OutputPixelSize(LINE_READBACK_PIXELS, LINE_READBACK_PIXELS),
            transport = LineTransport(),
            store = RecordingStyleStore(),
            basemapStyle = null,
        ),
        binding,
        probe,
    )
    val failures = ArrayList<String>()
    var cases = 0
    suspend fun case(name: String, body: suspend () -> Unit) {
        cases += 1
        try {
            body()
            println("RenG line readback: PASSED [$name]")
        } catch (error: AssertionError) {
            val message = error.message ?: error.toString()
            failures += "[$name] $message"
            println("RenG line readback FAILED [$name] $message")
        }
    }
    try {
        val fixture = LineFixture(binding, renderer, renderer.mintRenderTarget(FramebufferName(target.toUInt())), target)
        case("a pixel width is exactly that many pixels") { assertPixelWidthIsExact(fixture) }
        case("a diagonal line follows its predicted path") { assertDiagonalFollowsThePrediction(fixture) }
        case("rengLineT draws exactly the first half") { assertDrawOnHalf(fixture) }
        case("rengLineS runs from -1 on the right to 1 on the left") { assertAcrossCoordinate(fixture) }
        case("a round cap extends half a width past the end") { assertRoundCap(fixture) }
        case("a metre width is thinner far than near and never below its minimum") { assertMetreWidth(fixture) }
        case("a lifted globe arc peaks where predicted, past the limb") { assertGlobeArcPeak(fixture) }
        case("a line behind the globe is hidden") { assertHiddenBehindTheGlobe(fixture) }
        case("a great circle over the pole draws on a globe and is refused under Mercator") {
            assertPolarGreatCircle(fixture)
        }
        case("a line through the near plane draws no stray triangles") { assertNearPlane(fixture) }
        case("a model in front hides the line") { assertModelOccludes(fixture) }
        case("a line that draws nothing leaves every other pixel unchanged") { assertNoStateLeaks(fixture) }
        case("rengLineShade follows the frame's light") { assertShade(fixture) }
        case("an emissive line glows") { assertEmissiveGlows(fixture) }
    } finally {
        renderer.close()
        binding.deleteFramebuffers(1, intArrayOf(target))
    }
    if (failures.isNotEmpty()) {
        throw AssertionError("${failures.size} of $cases line readback cases failed:\n" + failures.joinToString("\n"))
    }
}

internal const val LINE_READBACK_PIXELS: Int = 256

private val ABSENT: IntArray = intArrayOf(0, 96, 32, 255)
private val RED: IntArray = intArrayOf(255, 0, 0, 255)

private const val RED_FRAGMENT: String =
    "#version 300 es\nprecision highp float;\nout vec4 colour;\nvoid main() { colour = vec4(1.0, 0.0, 0.0, 1.0); }\n"

private const val HALF_FRAGMENT: String =
    "#version 300 es\nprecision highp float;\nout vec4 colour;\n" +
        "void main() { if (rengLineT > 0.5) discard; colour = vec4(1.0, 0.0, 0.0, 1.0); }\n"

private const val ACROSS_FRAGMENT: String =
    "#version 300 es\nprecision highp float;\nout vec4 colour;\n" +
        "void main() { colour = vec4(rengLineS * 0.5 + 0.5, 0.0, 0.0, 1.0); }\n"

/** Writes its output before discarding: WebGL refuses a draw whose program never writes a live draw buffer. */
private const val DISCARD_FRAGMENT: String =
    "#version 300 es\nprecision highp float;\nout vec4 colour;\nvoid main() { colour = vec4(1.0); discard; }\n"

private const val SHADE_FRAGMENT: String =
    "#version 300 es\nprecision highp float;\nout vec4 colour;\n" +
        "void main() { float k = rengLineShade(); colour = vec4(k, k, k, 1.0); }\n"

private const val EMISSIVE_FRAGMENT: String =
    "#version 300 es\nprecision highp float;\nout vec4 colour;\nvoid main() { colour = vec4(1.0, 1.0, 1.0, 1.0); }\n"

private const val GEOMETRY_VERTEX: String =
    "#version 300 es\nlayout(location = 0) in vec3 aPosition;\nuniform mat4 uModelViewProjection;\n" +
        "void main() { gl_Position = uModelViewProjection * vec4(aPosition, 1.0); }\n"
private const val GEOMETRY_FRAGMENT: String =
    "#version 300 es\nprecision highp float;\nout vec4 colour;\nvoid main() { colour = vec4(0.0, 0.0, 0.5, 0.5); }\n"

private const val QUAD_PAIR_GLB_URL: String = "https://models.example/line-quad-pair.glb"

// ---- the cases ------------------------------------------------------------------------------------------

private val FLAT_CAMERA: Camera = Camera(0.0, 0.0, 1.0, 0.0, 0.0)

/** A horizontal line through the centre row, at an exact pixel centre, is exactly `w` rows tall. */
private suspend fun assertPixelWidthIsExact(fixture: LineFixture) {
    for (width in listOf(1.0, 6.0, 15.0)) {
        val frame = fixture.render(
            flatPlan(fixture, listOf(Line3D(equator(-20.0, 20.0), RED_FRAGMENT, width = LineWidth.Pixels(width)))),
        )
        for (column in listOf(90, 128, 170)) {
            val run = frame.verticalRun(column, RED)
            assertEquals(width.roundToInt(), run.size, "at column $column a ${width}px line is ${run.size} rows")
            val predicted = fixture.project(FLAT_CAMERA, Vector3(0.0, 0.0, 0.0)).second
            val centre = (run.first() + run.last() + 1) / 2.0
            assertTrue(abs(centre - predicted) <= 0.5, "the line's centre is $centre, predicted $predicted")
        }
    }
}

/** A diagonal line's centre at three columns is where the endpoints' projections put it. */
private suspend fun assertDiagonalFollowsThePrediction(fixture: LineFixture) {
    val from = Vector3(-15.0, -25.0, 0.0)
    val to = Vector3(12.0, 30.0, 0.0)
    val frame = fixture.render(flatPlan(fixture, listOf(Line3D(listOf(from, to), RED_FRAGMENT, width = LineWidth.Pixels(4.0)))))
    val a = fixture.project(FLAT_CAMERA, from)
    val b = fixture.project(FLAT_CAMERA, to)
    // At pitch zero Mercator is affine on screen, so the centre line is the straight segment a-b.
    for (column in listOf(80, 128, 170)) {
        val x = column + 0.5
        val predicted = a.second + (b.second - a.second) * (x - a.first) / (b.first - a.first)
        val run = frame.verticalRun(column, RED)
        assertTrue(run.isNotEmpty(), "the diagonal line must cross column $column")
        val centre = (run.first() + run.last() + 1) / 2.0
        assertTrue(abs(centre - predicted) <= 1.0, "at column $column the centre is $centre, predicted $predicted")
        val slope = (b.second - a.second) / (b.first - a.first)
        val expectedRun = 4.0 * sqrt(1.0 + slope * slope)
        assertTrue(abs(run.size - expectedRun) <= 1.5, "at column $column the run is ${run.size}, predicted $expectedRun")
    }
}

/** A program discarding `rengLineT > 0.5` on a symmetric equator line stops at the centre column. */
private suspend fun assertDrawOnHalf(fixture: LineFixture) {
    val frame = fixture.render(flatPlan(fixture, listOf(Line3D(equator(-20.0, 20.0), HALF_FRAGMENT, width = LineWidth.Pixels(6.0)))))
    val row = LINE_READBACK_PIXELS / 2
    val left = fixture.project(FLAT_CAMERA, Vector3(0.0, -20.0, 0.0)).first
    val right = fixture.project(FLAT_CAMERA, Vector3(0.0, 20.0, 0.0)).first
    // t = 0.5 exactly at lon 0, the centre of the screen, so column 127 (centre 127.5) is drawn and 128 is not.
    for (column in (left.toInt() + 1)..127) {
        assertTrue(frame.pixel(column, row).near(RED), "column $column is before half way and must be drawn")
    }
    for (column in 128 until right.toInt()) {
        assertTrue(frame.pixel(column, row).near(ABSENT), "column $column is past half way and must not be drawn")
    }
}

/** A west-to-east line's left is north, up the screen: `s` reads `+1` at the top and `-1` at the bottom. */
private suspend fun assertAcrossCoordinate(fixture: LineFixture) {
    val width = 32.0
    val frame = fixture.render(
        flatPlan(fixture, listOf(Line3D(equator(-20.0, 20.0), ACROSS_FRAGMENT, width = LineWidth.Pixels(width)))),
    )
    val column = 100
    val top = 128 - 16
    val values = (top until top + 32).map { frame.pixel(column, it)[0] }
    // At the pixel centre half a pixel inside each edge, s = +-(1 - 1/32).
    val edge = (1.0 - 1.0 / width)
    assertTrue(abs(values.first() - 255.0 * (edge * 0.5 + 0.5)) <= 3.0, "the top row reads ${values.first()}")
    assertTrue(abs(values.last() - 255.0 * (-edge * 0.5 + 0.5)) <= 3.0, "the bottom row reads ${values.last()}")
    assertTrue(values.zipWithNext().all { (a, b) -> a >= b }, "s must fall steadily from top to bottom: $values")
    assertTrue(frame.pixel(column, top - 1).near(ABSENT) && frame.pixel(column, top + 32).near(ABSENT), "the line is 32 rows")
}

/** A round cap draws a quarter width past the end on the axis; a butt cap draws nothing there. */
private suspend fun assertRoundCap(fixture: LineFixture) {
    val width = 20.0
    val end = fixture.project(FLAT_CAMERA, Vector3(0.0, 20.0, 0.0)).first
    val probeColumn = (end + width / 4.0).toInt()
    val row = LINE_READBACK_PIXELS / 2
    val butt = fixture.render(flatPlan(fixture, listOf(Line3D(equator(-20.0, 20.0), RED_FRAGMENT, LineWidth.Pixels(width)))))
    val round = fixture.render(
        flatPlan(fixture, listOf(Line3D(equator(-20.0, 20.0), RED_FRAGMENT, LineWidth.Pixels(width), cap = LineCap.ROUND))),
    )
    assertTrue(butt.pixel(probeColumn, row).near(ABSENT), "a butt cap must stop at the end point")
    assertTrue(round.pixel(probeColumn, row).near(RED), "a round cap must reach past the end point")
    assertTrue(round.pixel((end + width / 2.0 + 1.5).toInt(), row).near(ABSENT), "a round cap stops at half a width")
}

/**
 * Along a meridian under a pitched camera, a `Metres` width is the predicted `metres * scale * focal / w`
 * at a near and a far row -- wider near -- and, with a tiny width, the minimum everywhere.
 */
private suspend fun assertMetreWidth(fixture: LineFixture) {
    val camera = Camera(0.0, 0.0, 6.0, 0.0, 55.0)
    val resolved = fixture.resolveMercator(camera)
    val line = listOf(Vector3(-2.0, 0.0, 0.0), Vector3(3.0, 0.0, 0.0))
    val metres = 25_000.0
    val frame = fixture.render(
        FramePlan(fixture.nextFrameIndex(), camera, drawBasemap = false, drawLabels = false,
            lines = listOf(Line3D(line, RED_FRAGMENT, LineWidth.Metres(metres, minimumPixels = 1.0)))),
    )
    val widths = ArrayList<Pair<Double, Int>>()
    for (latitude in listOf(-0.8, 0.0, 0.6)) {
        val point = Vector3(latitude, 0.0, 0.0)
        val (_, row, w) = fixture.projectWithDepth(camera, point)
        val scale = resolved.worldSizeLogicalPixels / (WORLD_CIRCUMFERENCE_METRES * cos(latitude * PI / 180.0))
        val predicted = metres * scale * resolved.cameraDistanceLogicalPixels / w
        val run = frame.horizontalRun(row.toInt(), RED)
        println("RenG line readback: metre width at latitude $latitude predicted $predicted measured ${run.size}")
        assertTrue(abs(run.size - predicted) <= 1.5, "at latitude $latitude the line is ${run.size}px, predicted $predicted")
        widths += predicted to run.size
    }
    assertTrue(widths.first().second > widths.last().second, "the near end must be wider than the far end: $widths")

    val clamped = fixture.render(
        FramePlan(fixture.nextFrameIndex(), camera, drawBasemap = false, drawLabels = false,
            lines = listOf(Line3D(line, RED_FRAGMENT, LineWidth.Metres(1.0, minimumPixels = 5.0)))),
    )
    for (latitude in listOf(-0.8, 0.0, 0.6)) {
        val row = fixture.project(camera, Vector3(latitude, 0.0, 0.0)).second
        val run = clamped.horizontalRun(row.toInt(), RED)
        assertEquals(5, run.size, "a one-metre line must be clamped to its five-pixel minimum at latitude $latitude")
    }
}

private val GLOBE_CAMERA: Camera = Camera(0.0, 0.0, 0.5, 0.0, 0.0)

/** A great-circle arc lifted 2,000 km at its middle: its peak is red where predicted, off the disc. */
private suspend fun assertGlobeArcPeak(fixture: LineFixture) {
    val peakMetres = 1_500_000.0
    val points = (0..64).map { index ->
        val f = index / 64.0
        Vector3(0.0, 40.0 + 60.0 * f, peakMetres * sin(PI * f))
    }
    val frame = fixture.render(
        FramePlan(fixture.nextFrameIndex(), GLOBE_CAMERA, ProjectionMode.GLOBE, drawBasemap = false, drawLabels = false,
            lines = listOf(Line3D(points, RED_FRAGMENT, LineWidth.Pixels(5.0)))),
    )
    val resolved = fixture.resolveGlobe(GLOBE_CAMERA)
    val peak = fixture.project(GLOBE_CAMERA, Vector3(0.0, 70.0, peakMetres))
    // The peak is the arc's rightmost point on screen, so the pixel whose centre is inside it is the
    // one a whole pixel to its left.
    val column = (peak.first - 1.0).toInt()
    val row = peak.second.toInt()
    assertTrue(column in 0 until LINE_READBACK_PIXELS, "the fixture's peak must be on screen, predicted at $column")
    assertTrue(frame.pixel(column, row).near(RED), "the arc's peak at ($column, $row) reads ${frame.pixel(column, row).describe()}")
    assertTrue(
        physicalPixelGlobeRay(resolved, column, row) !is GlobeRayResult.Hit,
        "the fixture's peak must lie beyond the globe's disc for this case to mean anything",
    )
    val start = fixture.project(GLOBE_CAMERA, points[3])
    assertTrue(frame.pixel(start.first.toInt(), start.second.toInt()).near(RED), "the arc's low near end must draw")
}

/** A meridian on the far side draws nothing at all; the same meridian on the near side draws. */
private suspend fun assertHiddenBehindTheGlobe(fixture: LineFixture) {
    suspend fun drawn(longitude: Double): Int {
        val frame = fixture.render(
            FramePlan(fixture.nextFrameIndex(), GLOBE_CAMERA, ProjectionMode.GLOBE, drawBasemap = false, drawLabels = false,
                lines = listOf(Line3D((0..20).map { Vector3(-20.0 + 2.0 * it, longitude, 0.0) }, RED_FRAGMENT, LineWidth.Pixels(4.0)))),
        )
        return frame.count(RED)
    }
    val near = drawn(60.0)
    val far = drawn(120.0)
    println("RenG line readback: near meridian $near px, far meridian $far px")
    assertTrue(near > 100, "a near-side meridian must draw, drew $near")
    assertEquals(0, far, "a meridian behind the globe must draw nothing")
}

/**
 * ADR 0099's amendment: a globe carries a line past Mercator's latitude limit. A great circle up the
 * prime meridian, over the north pole and down the antimeridian draws through the pole -- the pixel the
 * pole projects to is the line's -- and on beyond it; the identical plan under Mercator is refused as a
 * [RenGException] naming `line.latitude`, where before the fix both projections refused it, and refused
 * it with an `IllegalArgumentException` from the diagnostic's own constructor.
 */
private suspend fun assertPolarGreatCircle(fixture: LineFixture) {
    val camera = POLAR_CAMERA
    val points = (0..16).map { Vector3(50.0 + 2.5 * it, 0.0, 0.0) } +
        (1..16).map { Vector3(90.0 - 2.5 * it, 180.0, 0.0) }
    val line = Line3D(points, RED_FRAGMENT, LineWidth.Pixels(5.0))
    fun plan(mode: ProjectionMode) = FramePlan(
        fixture.nextFrameIndex(), camera, mode, drawBasemap = false, drawLabels = false, lines = listOf(line),
    )
    val frame = fixture.render(plan(ProjectionMode.GLOBE))
    val globe = fixture.resolveGlobe(camera)
    val pole = fixture.projectGlobeFixed(globe, DoubleVector3(0.0, 0.0, globe.radiusLogicalPixels))
    val beyond = fixture.projectWithDepth(camera, Vector3(75.0, 180.0, 0.0), globe = true)
    val before = fixture.projectWithDepth(camera, Vector3(75.0, 0.0, 0.0), globe = true)
    val drawn = frame.count(RED)
    println("RenG line readback: polar great circle draws $drawn px; pole predicted at (${pole.first}, ${pole.second})")
    listOf("the pole" to pole, "75N on the antimeridian" to (beyond.first to beyond.second),
        "75N on the prime meridian" to (before.first to before.second)).forEach { (name, at) ->
        val column = at.first.toInt()
        val row = at.second.toInt()
        assertTrue(column in 0 until LINE_READBACK_PIXELS && row in 0 until LINE_READBACK_PIXELS, "$name must be on screen")
        assertTrue(frame.pixel(column, row).near(RED), "$name at ($column, $row) reads ${frame.pixel(column, row).describe()}")
    }
    assertTrue(drawn > 400, "the arc must draw along its length, drew $drawn")

    val refused = kotlin.test.assertFailsWith<RenGException> { fixture.render(plan(ProjectionMode.MERCATOR)) }
    assertEquals(RenGErrorCode.INVALID_VALUE, refused.code)
    assertEquals("line.latitude", refused.diagnostics.single().fieldName)
}

/** Looking at latitude 60 at zoom 0, so the pole and the arc fifteen degrees beyond it are both in the frame. */
private val POLAR_CAMERA: Camera = Camera(60.0, 0.0, 0.0, 0.0, 0.0)

/**
 * A meridian from behind a pitched camera to in front of it: the visible part is a stripe down the centre
 * column reaching the bottom edge, and no pixel outside that stripe is drawn.
 */
private suspend fun assertNearPlane(fixture: LineFixture) {
    val camera = Camera(0.0, 0.0, 10.0, 0.0, 60.0)
    val frame = fixture.render(
        FramePlan(fixture.nextFrameIndex(), camera, drawBasemap = false, drawLabels = false,
            lines = listOf(Line3D(listOf(Vector3(-1.0, 0.0, 0.0), Vector3(0.05, 0.0, 0.0)), RED_FRAGMENT, LineWidth.Pixels(6.0)))),
    )
    var stray = 0
    var drawn = 0
    for (row in 0 until LINE_READBACK_PIXELS) {
        for (column in 0 until LINE_READBACK_PIXELS) {
            if (!frame.pixel(column, row).near(RED)) continue
            drawn += 1
            if (abs(column + 0.5 - 128.0) > 4.0) stray += 1
        }
    }
    assertTrue(frame.pixel(128, LINE_READBACK_PIXELS - 1).near(RED), "the line must reach the bottom edge")
    assertTrue(drawn > 6 * 100, "the line must draw its visible part, drew $drawn")
    assertEquals(0, stray, "no pixel more than half a width from the centre column may be drawn")

    val behind = fixture.render(
        FramePlan(fixture.nextFrameIndex(), camera, drawBasemap = false, drawLabels = false,
            lines = listOf(Line3D(listOf(Vector3(-1.0, 0.0, 0.0), Vector3(-0.5, 0.0, 0.0)), RED_FRAGMENT, LineWidth.Pixels(6.0)))),
    )
    assertEquals(0, behind.count(RED), "a line wholly behind the camera draws nothing")
}

/** A model lifted above a line, with the line in a later layer, hides the line where it covers it. */
private suspend fun assertModelOccludes(fixture: LineFixture) {
    val model = Model(
        placement = Placement(
            positionMode = AnchoringMode.MAP,
            position = Vector3(0.0, 0.0, 50_000.0),
            rotationMode = AnchoringMode.SCREEN,
            rotation = Vector3(0.0, 0.0, 0.0),
            scaleMode = AnchoringMode.SCREEN,
            scale = 40.0,
        ),
        glb = ResourceLocator(QUAD_PAIR_GLB_URL),
    )
    val line = Line3D(equator(-20.0, 20.0), RED_FRAGMENT, LineWidth.Pixels(6.0), layer = 1)
    val lineOnly = fixture.render(flatPlan(fixture, listOf(line)))
    val modelOnly = fixture.render(FramePlan(fixture.nextFrameIndex(), FLAT_CAMERA, drawBasemap = false, drawLabels = false, models = listOf(model)))
    val both = fixture.render(
        FramePlan(fixture.nextFrameIndex(), FLAT_CAMERA, drawBasemap = false, drawLabels = false, models = listOf(model), lines = listOf(line)),
    )
    val covered = 128 - 20
    val row = 128
    assertTrue(lineOnly.pixel(covered, row).near(RED), "the line alone must draw under the model")
    assertTrue(!modelOnly.pixel(covered, row).near(ABSENT), "the model must cover ($covered, $row)")
    assertTrue(
        both.pixel(covered, row).near(modelOnly.pixel(covered, row)),
        "under the model the line must be hidden: read ${both.pixel(covered, row).describe()}, " +
            "the model alone ${modelOnly.pixel(covered, row).describe()}",
    )
    assertTrue(both.pixel(180, row).near(RED), "away from the model the line must still draw")
}

/**
 * A line whose program discards every fragment, drawn before a translucent Geometry, leaves the frame
 * exactly the Geometry-only frame: the line run restores the blend and depth state it changed.
 */
private suspend fun assertNoStateLeaks(fixture: LineFixture) {
    val geometry = Geometry(
        topLeft = Vector3(10.0, -30.0, 0.0),
        bottomRight = Vector3(-10.0, 30.0, 0.0),
        shaderPair = ShaderPair(GEOMETRY_VERTEX, GEOMETRY_FRAGMENT),
        layer = 1,
    )
    val alone = fixture.render(FramePlan(fixture.nextFrameIndex(), FLAT_CAMERA, drawBasemap = false, drawLabels = false, geometries = listOf(geometry)))
    val withLine = fixture.render(
        FramePlan(fixture.nextFrameIndex(), FLAT_CAMERA, drawBasemap = false, drawLabels = false, geometries = listOf(geometry),
            lines = listOf(Line3D(equator(-20.0, 20.0), DISCARD_FRAGMENT, LineWidth.Pixels(8.0), blend = BlendMode.ADDITIVE))),
    )
    assertEquals(0, alone.countDiffering(withLine), "a line that draws nothing must change no pixel")
}

/** With a camera light straight at the viewer, the centre of the tube is fully lit and the edge is ambient. */
private suspend fun assertShade(fixture: LineFixture) {
    val frame = fixture.render(
        FramePlan(fixture.nextFrameIndex(), FLAT_CAMERA, drawBasemap = false, drawLabels = false,
            lighting = Lighting(LightAnchor.Camera(Vector3(0.0, 0.0, 1.0)), ambient = 0.2f, diffuse = 0.8f),
            lines = listOf(Line3D(equator(-20.0, 20.0), SHADE_FRAGMENT, LineWidth.Pixels(40.0)))),
    )
    val centre = frame.pixel(100, 128)
    val edge = frame.pixel(100, 128 - 20)
    println("RenG line readback: shade centre ${centre.describe()} edge ${edge.describe()}")
    assertTrue(abs(centre[0] - 255) <= 4, "the tube's centre faces the light and must be fully lit, read ${centre.describe()}")
    assertTrue(edge[0] < 0.45 * 255, "the tube's edge faces sideways and must be near ambient, read ${edge.describe()}")
}

/** An emissive line under a frame bloom lights pixels beyond its own width; a plain one does not. */
private suspend fun assertEmissiveGlows(fixture: LineFixture) {
    fun plan(emissive: Boolean) = FramePlan(
        fixture.nextFrameIndex(), FLAT_CAMERA, drawBasemap = false, drawLabels = false,
        bloom = Bloom(intensity = 2f),
        lines = listOf(Line3D(equator(-20.0, 20.0), EMISSIVE_FRAGMENT, LineWidth.Pixels(4.0), emissive = emissive)),
    )
    val plain = fixture.render(plan(false))
    val glowing = fixture.render(plan(true))
    val outside = glowing.pixel(100, 128 - 6)
    assertTrue(plain.pixel(100, 128 - 6).near(ABSENT), "a plain line draws nothing beyond its width")
    assertTrue(!outside.near(ABSENT), "an emissive line must glow beyond its width, read ${outside.describe()}")
}

// ---- the fixture ----------------------------------------------------------------------------------------

private fun equator(fromLongitude: Double, toLongitude: Double): List<Vector3> =
    listOf(Vector3(0.0, fromLongitude, 0.0), Vector3(0.0, toLongitude, 0.0))

private fun flatPlan(fixture: LineFixture, lines: List<Line3D>): FramePlan =
    FramePlan(fixture.nextFrameIndex(), FLAT_CAMERA, drawBasemap = false, drawLabels = false, lines = lines)

private class LineFixture(
    private val binding: GlBinding,
    private val renderer: Renderer,
    private val renderTarget: RenderTarget,
    private val targetFramebuffer: Int,
) {
    private var frameIndex: Long = 0L

    fun nextFrameIndex(): Long = frameIndex++

    suspend fun render(plan: FramePlan): LineFrame {
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFramebuffer)
        binding.disable(GL_SCISSOR_TEST)
        binding.colorMask(true, true, true, true)
        binding.viewport(0, 0, LINE_READBACK_PIXELS, LINE_READBACK_PIXELS)
        binding.clearColor(ABSENT[0] / 255f, ABSENT[1] / 255f, ABSENT[2] / 255f, ABSENT[3] / 255f)
        binding.clear(GL_COLOR_BUFFER_BIT)
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)

        val frame = renderer.prepare(plan)
        try {
            renderer.draw(frame, renderTarget)
        } finally {
            frame.close()
        }

        val pixels = ByteArray(LINE_READBACK_PIXELS * LINE_READBACK_PIXELS * 4)
        binding.bindFramebuffer(GL_READ_FRAMEBUFFER, targetFramebuffer)
        binding.readBuffer(GL_COLOR_ATTACHMENT0)
        binding.pixelStorei(GL_PACK_ALIGNMENT, 1)
        binding.readPixels(0, 0, LINE_READBACK_PIXELS, LINE_READBACK_PIXELS, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        binding.bindFramebuffer(GL_READ_FRAMEBUFFER, 0)
        return LineFrame(pixels)
    }

    fun resolveMercator(camera: Camera): ResolvedMercatorCamera =
        (resolveMercatorCamera(camera, OutputPixelSize(LINE_READBACK_PIXELS, LINE_READBACK_PIXELS)) as SpatialOutcome.Success).value

    fun resolveGlobe(camera: Camera): ResolvedGlobeCamera =
        (resolveGlobeCamera(camera, OutputPixelSize(LINE_READBACK_PIXELS, LINE_READBACK_PIXELS)) as SpatialOutcome.Success).value

    /** [point] in physical pixels, `x` right and `y` down from the top-left corner. */
    fun project(camera: Camera, point: Vector3): Pair<Double, Double> {
        val (x, y, _) = projectWithDepth(camera, point)
        return x to y
    }

    /** A globe-fixed position in physical pixels, for a point no geographic entry point carries. */
    fun projectGlobeFixed(globe: ResolvedGlobeCamera, globeFixed: DoubleVector3): Pair<Double, Double> {
        val clip = transform(globe.viewProjection, cameraRelativeLogicalPosition(globe, globeFixed))
        return (clip[0] / clip[3] + 1.0) / 2.0 * LINE_READBACK_PIXELS to (1.0 - clip[1] / clip[3]) / 2.0 * LINE_READBACK_PIXELS
    }

    /** [project] and the point's clip `w`, under the frame's own projection mode for [camera]. */
    fun projectWithDepth(
        camera: Camera,
        point: Vector3,
        globe: Boolean = camera === GLOBE_CAMERA,
    ): Triple<Double, Double, Double> {
        val resolved: ResolvedFrameCamera
        val position: DoubleVector3
        if (globe) {
            val globe = resolveGlobe(camera)
            resolved = globe
            position = globeCameraRelativePosition(globe, GeographicPosition(point.x, point.y, point.z))
        } else {
            val mercator = resolveMercator(camera)
            resolved = mercator
            val projected = projectMercator(GeographicPosition(point.x, point.y, point.z))
            val worldSize = mercator.worldSizeLogicalPixels
            position = DoubleVector3(
                (projected.x - mercator.mercatorAnchor.x) * worldSize,
                (mercator.mercatorAnchor.y - projected.y) * worldSize,
                point.z * worldSize / (WORLD_CIRCUMFERENCE_METRES * cos(point.x * PI / 180.0)),
            )
        }
        val clip = transform(resolved.viewProjection, position)
        val ndcX = clip[0] / clip[3]
        val ndcY = clip[1] / clip[3]
        return Triple((ndcX + 1.0) / 2.0 * LINE_READBACK_PIXELS, (1.0 - ndcY) / 2.0 * LINE_READBACK_PIXELS, clip[3])
    }
}

private fun transform(matrix: DoubleMatrix4, point: DoubleVector3): DoubleArray = DoubleArray(4) { row ->
    matrix[row, 0] * point.x + matrix[row, 1] * point.y + matrix[row, 2] * point.z + matrix[row, 3]
}

private class LineFrame(private val pixels: ByteArray) {
    /** The pixel at ([column], [row]) with [row] counted down from the top. */
    fun pixel(column: Int, row: Int): IntArray {
        val offset = ((LINE_READBACK_PIXELS - 1 - row) * LINE_READBACK_PIXELS + column) * 4
        return IntArray(4) { pixels[offset + it].toInt() and 0xff }
    }

    fun verticalRun(column: Int, colour: IntArray): List<Int> =
        (0 until LINE_READBACK_PIXELS).filter { pixel(column, it).near(colour) }

    fun horizontalRun(row: Int, colour: IntArray): List<Int> =
        (0 until LINE_READBACK_PIXELS).filter { pixel(it, row).near(colour) }

    fun count(colour: IntArray): Int {
        var total = 0
        for (row in 0 until LINE_READBACK_PIXELS) for (column in 0 until LINE_READBACK_PIXELS) {
            if (pixel(column, row).near(colour)) total += 1
        }
        return total
    }

    fun countDiffering(other: LineFrame): Int = pixels.indices.step(4).count { offset ->
        (0 until 4).any { pixels[offset + it] != other.pixels[offset + it] }
    }
}

private fun IntArray.near(other: IntArray, tolerance: Int = 2): Boolean = indices.all { abs(this[it] - other[it]) <= tolerance }

private fun IntArray.describe(): String = "(${this[0]},${this[1]},${this[2]},${this[3]})"

private fun createLineTarget(binding: GlBinding): Int {
    val names = IntArray(1)
    binding.genTextures(1, names)
    val texture = names[0]
    binding.bindTexture(GL_TEXTURE_2D, texture)
    binding.texStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, LINE_READBACK_PIXELS, LINE_READBACK_PIXELS)
    binding.genFramebuffers(1, names)
    val framebuffer = names[0]
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer)
    binding.framebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0)
    assertTrue(
        binding.checkFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE,
        "the line readback target must be complete",
    )
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
    return framebuffer
}

private class LineTransport : Transport {
    override suspend fun execute(request: TransportRequest): TransportResponse {
        val url = request.locator.value
        check(url == QUAD_PAIR_GLB_URL) { "the line fixture serves no body for $url" }
        return TransportResponse(
            statusCode = 200,
            body = facingQuadPairGlb(),
            metadata = TransportResponseMetadata(contentType = "model/gltf-binary"),
        )
    }
}
