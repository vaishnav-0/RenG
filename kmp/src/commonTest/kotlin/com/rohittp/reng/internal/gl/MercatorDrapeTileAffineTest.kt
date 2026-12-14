package com.rohittp.reng.internal.gl

import com.rohittp.reng.internal.math.DoubleVector3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MercatorDrapeTileAffineTest {
    @Test fun tileAffineMatchesGeometryAffineAtAllFourCornersIncludingWorldCopies() {
        val topLeft = DoubleVector3(-1234.567, 789.123, 17.5)
        val east = DoubleVector3(9876.543, 12.25, 0.0)
        val south = DoubleVector3(-24.75, -6789.321, 83.25)
        val corners = listOf(topLeft, topLeft + east, topLeft + east + south, topLeft + south)
        for (bounds in listOf(
            bounds(0.0, 1.0, 0.0, 1.0),
            bounds(0.9375, 1.1875, 0.15, 0.85),
            bounds(-0.1875, 0.0625, 0.15, 0.85),
        )) {
            val lod = 4
            val dimension = (1L shl lod).toDouble()
            val firstX = (bounds.westX * dimension).toLong()
            for (x in firstX..firstX + 2) for (y in listOf(3, 8, 12)) {
                val tile = mercatorDrapeTileAffine(bounds, corners, lod, x, y)
                for (gx in listOf(0.0, 1.0)) for (gy in listOf(0.0, 1.0)) {
                    val u = ((x + gx) / dimension - bounds.westX) / (bounds.eastX - bounds.westX)
                    val v = ((y + gy) / dimension - bounds.northY) / (bounds.southY - bounds.northY)
                    val expected = topLeft + east * u + south * v
                    val actual = tile.origin + tile.east * gx + tile.south * gy
                    assertEquals(expected.x, actual.x, 1e-10, "x=$x y=$y grid=($gx,$gy)")
                    assertEquals(expected.y, actual.y, 1e-10)
                    assertEquals(expected.z, actual.z, 1e-10)
                }
            }
        }
    }

    @Test fun worldSpanningGeometryAtZoom22KeepsAdjacentNodesDistinctInFloat() {
        val zoom = 22
        val worldPixels = 512.0 * (1L shl zoom)
        // The camera is at the north-west corner of this tile, in the middle of the world quad.
        val topLeft = DoubleVector3(-worldPixels / 2, worldPixels / 2, 5.0)
        val east = DoubleVector3(worldPixels, 0.0, 0.0)
        val south = DoubleVector3(0.0, -worldPixels, 0.0)
        val bounds = bounds(0.0, 1.0, 0.0, 1.0)
        val tileX = 1L shl (zoom - 1)
        val tileY = tileX.toInt()
        val tile = mercatorDrapeTileAffine(
            bounds, listOf(topLeft, topLeft + east, topLeft + east + south, topLeft + south),
            zoom, tileX, tileY,
        )
        val mesh = assertNotNull(drapeMesh(bounds, zoom, tileX, tileY, cellsPerTileSide = 64))
        fun oldX(node: Int): Float = topLeft.x.toFloat() + east.x.toFloat() * mesh.vertices[node * 4 + 2] +
            south.x.toFloat() * mesh.vertices[node * 4 + 3]
        fun shaderX(node: Int): Float = tile.origin.x.toFloat() + tile.east.x.toFloat() * mesh.vertices[node * 4] +
            tile.south.x.toFloat() * mesh.vertices[node * 4 + 1]
        assertEquals(mesh.vertices[2], mesh.vertices[6], "geometry UVs lose this eight-pixel step")
        assertEquals(oldX(0), oldX(1), "the previous Float formula collapses adjacent nodes")
        assertEquals(0f, shaderX(0))
        assertEquals(8f, shaderX(1))
        assertTrue(shaderX(1) > shaderX(0), "tile-local Float arithmetic preserves the lattice spacing")
    }

    private fun bounds(west: Double, east: Double, north: Double, south: Double) = GeometryMercatorBounds(
        westX = west, eastX = east, northY = north, southY = south,
        northAltitudeMetres = 0.0, southAltitudeMetres = 0.0,
    )
}
