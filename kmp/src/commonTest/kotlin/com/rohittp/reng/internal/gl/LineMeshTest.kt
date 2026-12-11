package com.rohittp.reng.internal.gl

import com.rohittp.reng.Camera
import com.rohittp.reng.Line3D
import com.rohittp.reng.LineCap
import com.rohittp.reng.LineJoin
import com.rohittp.reng.LineWidth
import com.rohittp.reng.OutputPixelSize
import com.rohittp.reng.Vector3
import com.rohittp.reng.internal.math.DoubleVector3
import com.rohittp.reng.internal.planning.SpatialOutcome
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.projection.ResolvedMercatorCamera
import com.rohittp.reng.internal.projection.resolveGlobeCamera
import com.rohittp.reng.internal.projection.resolveMercatorCamera
import com.rohittp.reng.internal.shader.scanShaderProfile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** ADR 0099: the CPU half of a line -- its mesh, `t`, subdivision and horizon clearance. */
class LineMeshTest {
    private val source = "#version 300 es\nprecision highp float;\nout vec4 c;\nvoid main() { c = vec4(rengLineT); }\n"
    private val size = OutputPixelSize(256, 256)

    private fun mercator(camera: Camera): ResolvedMercatorCamera =
        (resolveMercatorCamera(camera, size) as SpatialOutcome.Success).value

    private fun globe(camera: Camera): ResolvedGlobeCamera =
        (resolveGlobeCamera(camera, size) as SpatialOutcome.Success).value

    private fun mesh(line: Line3D, camera: com.rohittp.reng.internal.projection.ResolvedFrameCamera): LineMesh =
        (lineMesh(line, camera) as SpatialOutcome.Success).value

    @Test
    fun aLineOfNPointsIsTwoTrianglesPerSegmentAndOnePerJoin() {
        val points = (0..9).map { Vector3(0.0, it.toDouble(), 0.0) }
        val camera = mercator(Camera(0.0, 4.5, 3.0, 0.0, 0.0))
        val butt = mesh(Line3D(points, source), camera)
        assertEquals(6 * 9 + 3 * 8, butt.vertexCount)
        assertEquals(butt.vertexCount * LINE_VERTEX_COMPONENT_COUNT, butt.vertices.size)
        val round = mesh(Line3D(points, source, cap = LineCap.ROUND), camera)
        assertEquals(butt.vertexCount + 2 * 3 * LINE_CAP_SEGMENTS, round.vertexCount)
    }

    @Test
    fun repeatedPointsAreDroppedAndMercatorAddsNone() {
        val points = listOf(Vector3(0.0, 0.0, 0.0), Vector3(0.0, 0.0, 0.0), Vector3(0.0, 90.0, 0.0))
        val line = mesh(Line3D(points, source), mercator(Camera(0.0, 0.0, 1.0, 0.0, 0.0)))
        assertEquals(2, line.pointCount)
    }

    @Test
    fun aLongGlobeSegmentIsSubdividedAndAShortOneIsNot() {
        val camera = globe(Camera(0.0, 0.0, 3.0, 0.0, 0.0))
        val long = mesh(Line3D(listOf(Vector3(0.0, -40.0, 0.0), Vector3(0.0, 40.0, 0.0)), source), camera)
        val short = mesh(Line3D(listOf(Vector3(0.0, 0.0, 0.0), Vector3(0.0, 0.001, 0.0)), source), camera)
        assertTrue(long.pointCount > 10, "an 80-degree chord must be subdivided, got ${long.pointCount}")
        assertEquals(2, short.pointCount)
        assertEquals(1, subdivisionsFor(0.0, 1000.0))
        // r (1 - cos(angle / 2n)) <= 0.5 at the count returned, and not at one fewer.
        val radius = 10_000.0
        val angle = 0.5
        val n = subdivisionsFor(angle, radius)
        assertTrue(radius * (1 - kotlin.math.cos(angle / (2 * n))) <= 0.5 + 1e-9)
        assertTrue(radius * (1 - kotlin.math.cos(angle / (2 * (n - 1)))) > 0.5)
    }

    /** `t` runs 0..1 in vertex order, is camera-independent, and splits a symmetric line at its middle. */
    @Test
    fun tIsTheFractionOfTheCameraIndependentLength() {
        val points = listOf(Vector3(0.0, -10.0, 0.0), Vector3(0.0, 0.0, 0.0), Vector3(0.0, 10.0, 0.0))
        val a = mesh(Line3D(points, source), mercator(Camera(0.0, 0.0, 3.0, 0.0, 0.0)))
        val b = mesh(Line3D(points, source), mercator(Camera(30.0, 40.0, 9.0, 45.0, 30.0)))
        fun tOf(mesh: LineMesh, vertex: Int) = mesh.vertices[vertex * LINE_VERTEX_COMPONENT_COUNT + 13]
        assertEquals(0f, tOf(a, 0))
        // The first segment's end corner (vertex 2) is the middle point.
        assertTrue(abs(tOf(a, 2) - 0.5f) < 1e-6f, "the middle point's t is ${tOf(a, 2)}")
        assertEquals(tOf(a, 2), tOf(b, 2))
        // 20 degrees of the equator on a 6378137 m sphere.
        assertTrue(abs(a.lengthMetres - 2 * 6378137.0 * kotlin.math.sin(PI / 36.0) * 2) < 1.0, "length ${a.lengthMetres}")
    }

    @Test
    fun widthsAndJoinsReachTheUniforms() {
        val camera = mercator(Camera(0.0, 0.0, 3.0, 0.0, 0.0))
        val two = listOf(Vector3(0.0, 0.0, 0.0), Vector3(0.0, 1.0, 0.0))
        val pixels = mesh(Line3D(two, source, LineWidth.Pixels(7.0), join = LineJoin.BEVEL), camera)
        assertEquals(7f, pixels.minimumPixels)
        assertEquals(7f, pixels.maximumPixels)
        assertEquals(1f, pixels.miterLimit)
        assertEquals(0f, pixels.vertices[17])
        val metres = mesh(Line3D(two, source, LineWidth.Metres(100.0, 2.0, 9.0)), camera)
        assertEquals(2f, metres.minimumPixels)
        assertEquals(9f, metres.maximumPixels)
        assertEquals(LineJoin.MITER_LIMIT.toFloat(), metres.miterLimit)
        assertTrue(metres.vertices[17] > 0f)
    }

    /** Positive on the near side and past the limb, negative behind the planet. */
    @Test
    fun horizonClearanceSeparatesVisibleFromHidden() {
        val radius = 1000.0
        val eye = DoubleVector3(0.0, 0.0, 2000.0)
        val centre = DoubleVector3(0.0, 0.0, -radius)
        fun onSphere(x: Double, z: Double, r: Double = radius) = DoubleVector3(x * r, 0.0, z * r) + centre
        assertTrue(horizonClearance(onSphere(0.0, 1.0), eye, radius) >= 1.0, "the sub-camera point is visible")
        assertTrue(horizonClearance(onSphere(0.0, -1.0), eye, radius) < -500.0, "the antipode is hidden")
        assertTrue(horizonClearance(onSphere(1.0, 0.0, 1.5 * radius), eye, radius) > 0.0, "a high point beside the planet is visible")
        assertTrue(horizonClearance(onSphere(0.6, -0.8), eye, radius) < 0.0, "a far-side point is hidden")
    }

    /**
     * ADR 0099's amendment: a globe carries a point past Mercator's latitude limit, up to the pole, and a
     * great circle over the pole goes through it; a Mercator frame still refuses it, under the line's own
     * latitude field.
     */
    @Test
    fun aGlobeCarriesAPolarPointAndMercatorRefusesIt() {
        val overThePole = Line3D(listOf(Vector3(80.0, 0.0, 0.0), Vector3(90.0, 0.0, 0.0), Vector3(80.0, 180.0, 0.0)), source)
        val onTheGlobe = mesh(overThePole, globe(Camera(60.0, 0.0, 2.0, 0.0, 0.0)))
        assertTrue(onTheGlobe.vertexCount > 0)
        onTheGlobe.vertices.forEach { assertTrue(it.isFinite(), "every vertex component of a polar line is finite") }

        val refused = lineMesh(overThePole, mercator(Camera(60.0, 0.0, 2.0, 0.0, 0.0)))
        val failure = assertIs<SpatialOutcome.Failure>(refused)
        assertEquals("line.latitude", failure.failure.diagnostic?.fieldName)
    }

    /** The pole is one point whatever longitude names it: a polar point's direction ignores its longitude. */
    @Test
    fun aPolarPointsLongitudeDoesNotMoveIt() {
        val camera = globe(Camera(70.0, 0.0, 2.0, 0.0, 0.0))
        val viaZero = mesh(Line3D(listOf(Vector3(80.0, 0.0, 0.0), Vector3(90.0, 0.0, 0.0)), source), camera)
        val viaNinety = mesh(Line3D(listOf(Vector3(80.0, 0.0, 0.0), Vector3(90.0, 90.0, 0.0)), source), camera)
        assertEquals(viaZero.vertexCount, viaNinety.vertexCount)
        for (index in viaZero.vertices.indices) {
            val zero = viaZero.vertices[index]
            val ninety = viaNinety.vertices[index]
            assertTrue(abs(zero - ninety) <= 1e-3f, "component $index: $zero against $ninety")
        }
    }

    @Test
    fun theLineProgramsAreShaderProfiles() {
        assertNotNull(scanShaderProfile(LINE_VERTEX_SOURCE))
        val composed = assertNotNull(composeLineFragmentSource(source))
        assertNotNull(scanShaderProfile(composed))
        assertTrue(composed.startsWith("#version 300 es\n"))
        assertTrue("rengLineCoverage" in composed)
    }
}
