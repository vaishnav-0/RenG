package com.rohittp.reng.internal.gl

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DrapeMeshTest {
    @Test fun latticeContainsClippedEdgesAndEveryStrictlyInteriorCellLine() {
        val mesh = assertNotNull(drapeMesh(
            bounds = bounds(west = 0.1, east = 0.8, north = 0.2, south = 0.9),
            lod = 0, unwrappedX = 0L, tileY = 0, cellsPerTileSide = 4,
        ))
        val xs = listOf(0.1f, 0.25f, 0.5f, 0.75f, 0.8f)
        val ys = listOf(0.2f, 0.25f, 0.5f, 0.75f, 0.9f)
        assertEquals(25, mesh.nodeCount)
        for (row in ys.indices) for (column in xs.indices) {
            assertEquals(xs[column], mesh.vertices[(row * xs.size + column) * 4])
            assertEquals(ys[row], mesh.vertices[(row * xs.size + column) * 4 + 1])
        }
        assertContentEquals(shortArrayOf(0, 5, 1, 1, 5, 6), mesh.triangleIndices.copyOfRange(0, 6))
        assertEquals(16 * 6, mesh.triangleIndices.size)
        assertUv(mesh, node = 0, u = 0f, v = 0f)
        assertUv(mesh, node = 4, u = 1f, v = 0f)
        assertUv(mesh, node = 20, u = 0f, v = 1f)
        assertUv(mesh, node = 24, u = 1f, v = 1f)
    }

    @Test fun geometryWhollyInsideOneCellKeepsItsOwnCornersAndGroundFold() {
        val mesh = assertNotNull(drapeMesh(
            bounds = bounds(west = 0.31, east = 0.4, north = 0.32, south = 0.44),
            lod = 0, unwrappedX = 0L, tileY = 0, cellsPerTileSide = 4,
        ))
        assertContentEquals(
            floatArrayOf(0.31f, 0.32f, 0f, 0f, 0.4f, 0.32f, 1f, 0f,
                0.31f, 0.44f, 0f, 1f, 0.4f, 0.44f, 1f, 1f),
            mesh.vertices,
        )
        assertContentEquals(shortArrayOf(0, 2, 1, 1, 2, 3), mesh.triangleIndices)
    }

    @Test fun wholeTileHasNoDuplicateCellLinesAndBothTrianglesOfEveryCell() {
        val mesh = assertNotNull(drapeMesh(
            bounds = bounds(west = 0.25, east = 0.5, north = 0.5, south = 0.75),
            lod = 2, unwrappedX = 1L, tileY = 2, cellsPerTileSide = 2,
        ))
        assertEquals(9, mesh.nodeCount)
        assertContentEquals(
            shortArrayOf(0, 3, 1, 1, 3, 4, 1, 4, 2, 2, 4, 5,
                3, 6, 4, 4, 6, 7, 4, 7, 5, 5, 7, 8),
            mesh.triangleIndices,
        )
        assertUv(mesh, node = 4, u = 0.5f, v = 0.5f)
        assertUv(mesh, node = 8, u = 1f, v = 1f)
    }

    @Test fun tileClipsUvInTheGeometryDomainRatherThanRestartingIt() {
        val mesh = assertNotNull(drapeMesh(
            bounds = bounds(west = 0.0, east = 1.0, north = 0.0, south = 1.0),
            lod = 2, unwrappedX = 1L, tileY = 2, cellsPerTileSide = 1,
        ))
        assertContentEquals(floatArrayOf(0f, 0f, 0.25f, 0.5f), mesh.vertices.copyOfRange(0, 4))
        assertUv(mesh, node = 3, u = 0.5f, v = 0.75f)
    }

    @Test fun antimeridianUsesUnwrappedTileCoordinatesAndContinuousUv() {
        val bounds = bounds(west = 0.9375, east = 1.0625, north = 0.25, south = 0.5)
        val west = assertNotNull(drapeMesh(
            bounds = bounds, lod = 2, unwrappedX = 3L, tileY = 1, cellsPerTileSide = 4,
        ))
        val east = assertNotNull(drapeMesh(
            bounds = bounds, lod = 2, unwrappedX = 4L, tileY = 1, cellsPerTileSide = 4,
        ))
        assertUv(west, node = 0, u = 0f, v = 0f)
        assertUv(west, node = 1, u = 0.5f, v = 0f)
        assertUv(east, node = 0, u = 0.5f, v = 0f)
        assertUv(east, node = 1, u = 1f, v = 0f)
        assertEquals(1f, west.vertices[4])
        assertEquals(0f, east.vertices[0])
    }

    @Test fun disjointAndTouchingOnlyPartsAreAbsent() {
        val bounds = bounds(west = 0.1, east = 0.25, north = 0.1, south = 0.25)
        for ((x, y) in listOf(1L to 0, 0L to 1, 3L to 3)) {
            assertNull(drapeMesh(bounds = bounds, lod = 2, unwrappedX = x, tileY = y, cellsPerTileSide = 4))
        }
    }

    @Test fun oversizedPartDeclinesInsteadOfWrappingUnsignedShortIndices() {
        assertNull(drapeMesh(
            bounds = bounds(west = 0.0, east = 1.0, north = 0.0, south = 1.0),
            lod = 0, unwrappedX = 0L, tileY = 0, cellsPerTileSide = 256,
        ))
    }

    @Test fun capturedLayoutIsFiveTightlyPackedFloats() {
        assertEquals(20, DRAPED_VERTEX_STRIDE_BYTES)
    }

    private fun assertUv(mesh: DrapeMesh, node: Int, u: Float, v: Float) {
        assertEquals(u, mesh.vertices[node * 4 + 2])
        assertEquals(v, mesh.vertices[node * 4 + 3])
    }

    private fun bounds(west: Double, east: Double, north: Double, south: Double): GeometryMercatorBounds =
        GeometryMercatorBounds(
            westX = west, eastX = east, northY = north, southY = south,
            northAltitudeMetres = 0.0, southAltitudeMetres = 0.0,
        )
}
