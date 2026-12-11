package com.rohittp.reng

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** ADR 0099: a `Line3D`'s construction rules and its document form. */
class Line3DTest {
    private val json = Json
    private val source = "#version 300 es\nprecision highp float;\nout vec4 c;\nvoid main() { c = vec4(1.0); }\n"
    private val two = listOf(Vector3(0.0, 0.0, 0.0), Vector3(1.0, 1.0, 1000.0))

    @Test
    fun aLineNeedsTwoPointsAndAValidLatitude() {
        assertFailsWith<IllegalArgumentException> { Line3D(listOf(Vector3(0.0, 0.0, 0.0)), source) }
        assertFailsWith<IllegalArgumentException> { Line3D(listOf(Vector3(91.0, 0.0, 0.0), Vector3(0.0, 0.0, 0.0)), source) }
        assertFailsWith<IllegalArgumentException> {
            Line3D(List(Line3D.MAXIMUM_LINE_POINTS + 1) { Vector3(0.0, it * 0.001, 0.0) }, source)
        }
        Line3D(two, source)
    }

    @Test
    fun reservedNamesAndTooManyTexturesAreRefused() {
        assertFailsWith<IllegalArgumentException> {
            Line3D(two, source, uniforms = mapOf("rengLineProgress" to ShaderValue.Scalar(1f)))
        }
        assertFailsWith<IllegalArgumentException> {
            Line3D(two, source, uniforms = mapOf("uResolution" to ShaderValue.Scalar(1f)))
        }
        assertFailsWith<IllegalArgumentException> {
            Line3D(two, source, textures = mapOf("rengLineDash" to ResourceLocator("d.png")))
        }
        assertFailsWith<IllegalArgumentException> {
            Line3D(two, source, textures = (0..15).associate { "uT$it" to ResourceLocator("t$it.png") })
        }
        assertFailsWith<IllegalArgumentException> { Line3D(two, source, bloomReach = 1.5f) }
        assertFailsWith<IllegalArgumentException> { Line3D(two, " ") }
    }

    @Test
    fun widthsRefuseWhatCannotBeDrawn() {
        assertFailsWith<IllegalArgumentException> { LineWidth.Pixels(0.0) }
        assertFailsWith<IllegalArgumentException> { LineWidth.Pixels(Double.NaN) }
        assertFailsWith<IllegalArgumentException> { LineWidth.Metres(-1.0) }
        assertFailsWith<IllegalArgumentException> { LineWidth.Metres(10.0, minimumPixels = 0.0) }
        assertFailsWith<IllegalArgumentException> { LineWidth.Metres(10.0, minimumPixels = 4.0, maximumPixels = 2.0) }
        assertEquals(LineWidth.Metres(10.0, 2.0, 8.0), LineWidth.Metres(10.0, 2.0, 8.0))
    }

    /** The points are copied in, and the getter hands out a copy, so no caller can mutate a line. */
    @Test
    fun pointsAreSnapshotted() {
        val mutable = two.toMutableList()
        val line = Line3D(mutable, source)
        mutable += Vector3(2.0, 2.0, 0.0)
        assertEquals(2, line.points.size)
        (line.points as MutableList<Vector3>).clear()
        assertEquals(2, line.points.size)
    }

    @Test
    fun equalityCoversEveryFieldAndToStringRedactsTheSource() {
        val line = Line3D(two, source)
        assertEquals(line, Line3D(two, source))
        assertEquals(line.hashCode(), Line3D(two, source).hashCode())
        assertNotEquals(line, Line3D(two, source, cap = LineCap.ROUND))
        assertNotEquals(line, Line3D(two, source, layer = 1))
        assertNotEquals(line, Line3D(two, source, width = LineWidth.Pixels(3.0)))
        assertFalse("void main" in line.toString())
    }

    @Test
    fun aLineRoundTripsAndAnOlderPlanHasNone() {
        val full = Line3D(
            two,
            source,
            width = LineWidth.Metres(250.0, maximumPixels = 12.0),
            join = LineJoin.BEVEL,
            cap = LineCap.ROUND,
            uniforms = mapOf("uProgress" to ShaderValue.Scalar(0.5f)),
        )
        for (line in listOf(Line3D(two, source), full)) {
            assertEquals(line, json.decodeFromString(Line3D.serializer(), json.encodeToString(Line3D.serializer(), line)))
        }
        assertTrue("\"width\"" !in json.encodeToString(Line3D.serializer(), Line3D(two, source)))

        val plan = FramePlan(frameIndex = 0, camera = Camera(0.0, 0.0, 2.0, 0.0, 0.0))
        val document = json.encodeToString(FramePlan.serializer(), plan)
        assertTrue("\"lines\"" !in document, "an empty line list must not be written")
        assertEquals(emptyList(), json.decodeFromString(FramePlan.serializer(), document).lines)
    }

    @Test
    fun aWidthDocumentCarryingBothOrNeitherIsRefused() {
        val line = json.encodeToString(Line3D.serializer(), Line3D(two, source, width = LineWidth.Pixels(3.0)))
        val refusals = listOf(
            line.replace("{\"pixels\":3.0}", "{\"pixels\":3.0,\"metres\":4.0}"),
            line.replace("{\"pixels\":3.0}", "{}"),
            line.replace("{\"pixels\":3.0}", "{\"pixels\":3.0,\"minimumPixels\":1.0}"),
            line.replace("\"uniforms\"", "\"uniforms\"").replace("[{\"x\":0.0", "[{\"x\":95.0"),
        )
        for (document in refusals) {
            assertTrue(document != line, "a refusal fixture did not change the document")
            assertFailsWith<IllegalArgumentException> { json.decodeFromString(Line3D.serializer(), document) }
        }
    }
}
