package com.rohittp.reng

import com.rohittp.reng.internal.gl.GL_COLOR_ATTACHMENT0
import com.rohittp.reng.internal.gl.GL_COLOR_BUFFER_BIT
import com.rohittp.reng.internal.gl.GL_DRAW_FRAMEBUFFER
import com.rohittp.reng.internal.gl.GL_FRAMEBUFFER_COMPLETE
import com.rohittp.reng.internal.gl.GL_PACK_ALIGNMENT
import com.rohittp.reng.internal.gl.GL_READ_FRAMEBUFFER
import com.rohittp.reng.internal.gl.GL_RGBA
import com.rohittp.reng.internal.gl.GL_RGBA8
import com.rohittp.reng.internal.gl.GL_SCISSOR_TEST
import com.rohittp.reng.internal.gl.GL_TEXTURE_2D
import com.rohittp.reng.internal.gl.GL_UNSIGNED_BYTE
import com.rohittp.reng.internal.gl.GlBinding
import com.rohittp.reng.internal.gl.RenderContextProbe
import com.rohittp.reng.internal.planning.SpatialOutcome
import com.rohittp.reng.internal.projection.GeographicPosition
import com.rohittp.reng.internal.projection.GlobeRayResult
import com.rohittp.reng.internal.projection.MERCATOR_MAXIMUM_LATITUDE_DEGREES
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.projection.ScreenProjection
import com.rohittp.reng.internal.projection.globeGroundFootprint
import com.rohittp.reng.internal.projection.physicalPixelGlobeRay
import com.rohittp.reng.internal.projection.projectVisibleGeographicPosition
import com.rohittp.reng.internal.projection.resolveGlobeCamera
import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * **ADR 0104's gate: a globe's polar cap is its edge smoothed toward one colour at the pole**, read back
 * off a real driver through the public API.
 *
 * The basemap is eight meridian stripes, red and blue, 45 degrees each, drawn identically at every LOD
 * -- so the LOD-zero tile the cap smooths from is the same picture as the LOD-2 tiles the camera draws,
 * as a real basemap's is -- and the camera stands over the north pole at zoom 1.55, so the whole cap and
 * a ring of map beyond its edge fill a 512-pixel frame. Before ADR 0104 the cap was eight wedges of full
 * red and full blue meeting at the pole. Every expectation below is computed from the fixture's own
 * constants and a ray cast in `Double` ([physicalPixelGlobeRay]); nothing on the expected side decodes a
 * PNG.
 *
 * - **Contrast falls with latitude.** Every cap pixel is binned by how far it is from the pole as a
 *   fraction of the cap's 4.95 degrees, and each bin's red range is measured. Near the edge the stripes are
 *   still there (the blur is a few degrees of longitude against 45-degree stripes); halfway they have
 *   lost much of their contrast; by a quarter of the way from the pole almost all; and within 8% of the
 *   pole the cap is one colour.
 * - **The pole is the edge's mean**: half red and half blue, `(127.5, 0, 127.5)`, within mip-chain rounding.
 * - **No seam at 85.0511 degrees.** At 72 longitudes clear of a stripe boundary, the cap 0.03 degrees
 *   inside its edge and the map 0.1 degrees outside it carry the same stripe colour.
 * - **A frame whose cap is out of view is untouched**: the same equatorial frame drawn by a renderer that
 *   has never drawn a cap and again after the polar frames compiled the cap programs and built the strips
 *   is byte-identical.
 */
internal fun runGlobePolarCapReadbackCase(binding: GlBinding, probe: RenderContextProbe) {
    val target = createPolarCapTarget(binding)
    val renderer = createRenderer(
        RendererConfiguration(
            outputPixelSize = OutputPixelSize(POLAR_CAP_PIXELS, POLAR_CAP_PIXELS),
            transport = PolarCapTransport(),
            store = RecordingStyleStore(),
            basemapStyle = ResourceLocator(POLAR_CAP_STYLE_URL),
        ),
        binding,
        probe,
    )
    try {
        val renderTarget = renderer.mintRenderTarget(FramebufferName(target.toUInt()))
        var frameIndex = 0L
        fun render(camera: Camera): ByteArray = renderPolarCapFrame(
            binding,
            renderer,
            renderTarget,
            target,
            FramePlan(
                frameIndex = frameIndex++,
                camera = camera,
                projectionMode = ProjectionMode.GLOBE,
                drawBasemap = true,
                drawLabels = false,
            ),
        )

        // Zoom 4 over the equator: the frame spans about 22 degrees of latitude, so neither cap is in it --
        // which the footprint's exact test confirms -- where at the polar frame's zoom the whole globe and
        // both caps on its limb would be.
        val equatorial = Camera(0.0, 20.0, 4.0, 0.0, 0.0)
        val equatorialFootprint = globeGroundFootprint(
            (
                resolveGlobeCamera(equatorial, OutputPixelSize(POLAR_CAP_PIXELS, POLAR_CAP_PIXELS))
                    as SpatialOutcome.Success<ResolvedGlobeCamera>
                ).value,
        )
        assertTrue(
            (0 until 8).none { eighth ->
                listOf(true, false).any { north ->
                    equatorialFootprint.admitsPolarCap(eighth / 8.0, (eighth + 1) / 8.0, north)
                }
            },
            "the equatorial frame must show no cap, or it cannot stand for a frame without one",
        )
        val equatorialBefore = render(equatorial)

        val camera = Camera(90.0, 0.0, POLAR_CAP_ZOOM, 0.0, 0.0)
        val frame = render(camera)
        val resolved = (
            resolveGlobeCamera(camera, OutputPixelSize(POLAR_CAP_PIXELS, POLAR_CAP_PIXELS))
                as SpatialOutcome.Success<ResolvedGlobeCamera>
            ).value

        // ---- contrast by distance from the pole, and the pole's colour
        val bins = POLAR_CAP_BINS.map { ContrastBin(it.first, it.second) }
        for (row in 0 until POLAR_CAP_PIXELS) {
            for (column in 0 until POLAR_CAP_PIXELS) {
                val hit = physicalPixelGlobeRay(resolved, column, POLAR_CAP_PIXELS - 1 - row)
                if (hit !is GlobeRayResult.Hit) continue
                val psi = PI * (1.0 - 2.0 * hit.point.y)
                if (psi <= PI) continue
                val fraction = 2.0 * atan(exp(-psi)) / POLAR_CAP_EDGE_COLATITUDE
                val colour = polarCapColourAt(frame, column, row)
                bins.firstOrNull { fraction >= it.from && fraction < it.until }?.add(colour)
            }
        }
        val report = bins.joinToString { it.describe() }
        println("RenG polar cap readback: $report")
        bins.forEach { bin -> assertTrue(bin.pixels > 50, "every cap bin must be sampled: $report") }
        val (pole, quarter, half, edge) = bins
        assertTrue(edge.redRange() > 180, "near its edge the cap still carries the stripes: $report")
        assertTrue(half.redRange() < edge.redRange() - 40, "halfway to the pole the stripes have softened: $report")
        assertTrue(quarter.redRange() < half.redRange(), "contrast keeps falling toward the pole: $report")
        assertTrue(pole.redRange() <= 16 && pole.blueRange() <= 16, "the pole is one colour: $report")
        val mean = pole.mean()
        assertTrue(
            abs(mean[0] - 127.5) <= 8.0 && mean[1] <= 8.0 && abs(mean[2] - 127.5) <= 8.0,
            "the pole carries the edge's mean (127.5, 0, 127.5): $report",
        )

        // ---- the seam at Mercator's limit
        var compared = 0
        var worst = 0
        for (step in 0 until 72) {
            val longitude = -177.5 + step * 5.0
            val offset = (longitude + 180.0) % 45.0
            if (offset < 6.0 || offset > 39.0) continue
            val expected = if (floor((longitude + 180.0) / 45.0).toInt() % 2 == 0) STRIPE_RED else STRIPE_BLUE
            val inside = polarCapWindowPixel(resolved, MERCATOR_MAXIMUM_LATITUDE_DEGREES + 0.03, longitude)
            val outside = polarCapWindowPixel(resolved, MERCATOR_MAXIMUM_LATITUDE_DEGREES - 0.1, longitude)
            val capColour = polarCapColourAt(frame, inside.first, inside.second)
            val mapColour = polarCapColourAt(frame, outside.first, outside.second)
            val difference = (0 until 3).maxOf { abs(capColour[it] - mapColour[it]) }
            worst = maxOf(worst, difference)
            assertTrue(
                (0 until 3).all { abs(mapColour[it] - expected[it]) <= 16 },
                "at longitude $longitude the map beside the cap must be its stripe ${expected.toList()}, " +
                    "found ${mapColour.toList()}",
            )
            assertTrue(
                difference <= 24,
                "at longitude $longitude the cap's edge ${capColour.toList()} must continue the map's " +
                    "${mapColour.toList()}",
            )
            compared += 1
        }
        println("RenG polar cap readback: seam compared at $compared longitudes, worst channel difference $worst")
        assertTrue(compared >= 40, "the seam must be compared around the pole, not at a handful of longitudes")

        // ---- a frame with no cap in view is the frame it was
        val equatorialAfter = render(equatorial)
        val differing = equatorialBefore.indices.count { equatorialBefore[it] != equatorialAfter[it] }
        assertEquals(0, differing, "a frame whose caps are out of view must not change once caps have drawn")
    } finally {
        renderer.close()
        binding.deleteFramebuffers(1, intArrayOf(target))
    }
}

/** `(from, until)` as fractions of the cap's colatitude: the pole, a quarter, a half, the edge. */
private val POLAR_CAP_BINS: List<Pair<Double, Double>> =
    listOf(0.0 to 0.08, 0.22 to 0.3, 0.5 to 0.58, 0.88 to 0.94)

private class ContrastBin(val from: Double, val until: Double) {
    var pixels: Int = 0
    private val minimum = intArrayOf(255, 255, 255)
    private val maximum = intArrayOf(0, 0, 0)
    private val sum = DoubleArray(3)

    fun add(colour: IntArray) {
        pixels += 1
        for (channel in 0 until 3) {
            minimum[channel] = minOf(minimum[channel], colour[channel])
            maximum[channel] = maxOf(maximum[channel], colour[channel])
            sum[channel] += colour[channel].toDouble()
        }
    }

    fun redRange(): Int = maximum[0] - minimum[0]

    fun blueRange(): Int = maximum[2] - minimum[2]

    fun mean(): DoubleArray = DoubleArray(3) { sum[it] / pixels }

    fun describe(): String =
        "[$from, $until): $pixels px, red range ${redRange()}, blue range ${blueRange()}, " +
            "mean ${mean().map { (it * 10.0).roundToInt() / 10.0 }}"
}

private fun renderPolarCapFrame(
    binding: GlBinding,
    renderer: Renderer,
    renderTarget: RenderTarget,
    targetFramebuffer: Int,
    plan: FramePlan,
): ByteArray {
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFramebuffer)
    binding.disable(GL_SCISSOR_TEST)
    binding.colorMask(true, true, true, true)
    binding.viewport(0, 0, POLAR_CAP_PIXELS, POLAR_CAP_PIXELS)
    binding.clearColor(0f, 96f / 255f, 32f / 255f, 1f)
    binding.clear(GL_COLOR_BUFFER_BIT)
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
    val frame = runBlocking { renderer.prepare(plan) }
    try {
        renderer.draw(frame, renderTarget)
    } finally {
        frame.close()
    }
    val pixels = ByteArray(POLAR_CAP_PIXELS * POLAR_CAP_PIXELS * 4)
    binding.bindFramebuffer(GL_READ_FRAMEBUFFER, targetFramebuffer)
    binding.readBuffer(GL_COLOR_ATTACHMENT0)
    binding.pixelStorei(GL_PACK_ALIGNMENT, 1)
    binding.readPixels(0, 0, POLAR_CAP_PIXELS, POLAR_CAP_PIXELS, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
    binding.bindFramebuffer(GL_READ_FRAMEBUFFER, 0)
    return pixels
}

/** [column] rightward and [row] upward from the bottom-left, `glReadPixels`' own order. */
private fun polarCapColourAt(pixels: ByteArray, column: Int, row: Int): IntArray {
    val offset = (row * POLAR_CAP_PIXELS + column) * 4
    return IntArray(4) { pixels[offset + it].toInt() and 0xff }
}

/** Where ([latitude], [longitude]) lands, rounded to a bottom-up window pixel. */
private fun polarCapWindowPixel(camera: ResolvedGlobeCamera, latitude: Double, longitude: Double): Pair<Int, Int> {
    val projected = projectVisibleGeographicPosition(camera, GeographicPosition(latitude, longitude, 0.0))
    assertTrue(projected is ScreenProjection.Projected, "($latitude, $longitude) must be in view: $projected")
    val pixel = projected as ScreenProjection.Projected
    val column = (pixel.pixelX - 0.5).roundToInt()
    val row = (POLAR_CAP_PIXELS - pixel.pixelY - 0.5).roundToInt()
    assertTrue(column in 0 until POLAR_CAP_PIXELS && row in 0 until POLAR_CAP_PIXELS, "($latitude, $longitude) is off the frame")
    return column to row
}

private fun createPolarCapTarget(binding: GlBinding): Int {
    val names = IntArray(1)
    binding.genTextures(1, names)
    val texture = names[0]
    binding.bindTexture(GL_TEXTURE_2D, texture)
    binding.texStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, POLAR_CAP_PIXELS, POLAR_CAP_PIXELS)
    binding.genFramebuffers(1, names)
    val framebuffer = names[0]
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer)
    binding.framebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0)
    assertEquals(
        GL_FRAMEBUFFER_COMPLETE,
        binding.checkFramebufferStatus(GL_DRAW_FRAMEBUFFER),
        "the polar cap readback target must be a complete framebuffer",
    )
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
    return framebuffer
}

/**
 * 512 pixels: at zoom 1.55 the cap's edge stands about 236 pixels from the pole, so the whole cap and a
 * ring of map beyond it are in a frame whose half-width is 256. The LOD is 2 -- `ceil(1.55 - 0.5)` on a
 * fresh renderer -- two levels finer than the LOD-zero tile the cap smooths from.
 */
private const val POLAR_CAP_PIXELS: Int = 512
private const val POLAR_CAP_ZOOM: Double = 1.55

/** `2 atan(exp(-pi))`, the colatitude of Mercator's limit, in radians. */
private val POLAR_CAP_EDGE_COLATITUDE: Double = 2.0 * atan(exp(-PI))

private val STRIPE_RED: IntArray = intArrayOf(255, 0, 0, 255)
private val STRIPE_BLUE: IntArray = intArrayOf(0, 0, 255, 255)

private const val POLAR_CAP_STYLE_URL: String = "https://styles.example/polar-cap.json"
private const val POLAR_CAP_TILE_TEMPLATE: String = "https://tiles.example/cap/{z}/{x}/{y}.png"

private val POLAR_CAP_STYLE_JSON: String =
    """{"version":8,"name":"reng-polar-cap",""" +
        """"sources":{"s":{"type":"raster","tiles":["$POLAR_CAP_TILE_TEMPLATE"],"tileSize":512}},""" +
        """"layers":[{"id":"bg","type":"background","paint":{"background-color":"#000000"}},""" +
        """{"id":"r","type":"raster","source":"s"}]}"""

/**
 * The style, and the stripe picture's part for each tile: a tile at LOD `z` spans `360 / 2^z` degrees, so
 * LOD 0 carries all eight stripes, LOD 1 four, LOD 2 two, and from LOD 3 on a tile is one stripe's colour,
 * red when `floor(x * 8 / 2^z)` is even.
 */
private class PolarCapTransport : Transport {
    override suspend fun execute(request: TransportRequest): TransportResponse {
        val url = request.locator.value
        if (url == POLAR_CAP_STYLE_URL) {
            return TransportResponse(
                statusCode = 200,
                body = POLAR_CAP_STYLE_JSON.encodeToByteArray(),
                metadata = TransportResponseMetadata(contentType = "application/json"),
            )
        }
        require(url.startsWith(POLAR_CAP_TILE_TEMPLATE.substringBefore("{z}"))) {
            "the polar cap fixture serves no body for $url"
        }
        val segments = url.removeSuffix(".png").split('/')
        val lod = segments[segments.size - 3].toInt()
        val tileX = segments[segments.size - 2].toLong()
        val body = when (lod) {
            0 -> STRIPES_LOD_0_PNG
            1 -> STRIPES_LOD_1_PNG
            2 -> STRIPES_LOD_2_PNG
            else -> if ((tileX * 8L / (1L shl lod)) % 2L == 0L) RED_PNG else BLUE_PNG
        }
        return TransportResponse(
            statusCode = 200,
            body = body,
            metadata = TransportResponseMetadata(contentType = "image/png"),
        )
    }
}

// Real PNGs, 256x2 (stripes) or 2x2 (solid), generated once with CPython's zlib/struct as
// GlobeFrameReadbackSuite documents, with each row `R` for `(x // w) % 2 == 0` and `B` otherwise, where
// `w` is 32, 64 and 128 for LOD 0, 1 and 2.
private val STRIPES_LOD_0_PNG: ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAQAAAAACCAYAAAC3zQLZAAAAJklEQVR42mP4z8DwfyDxAFv/f9T/o/4fyf5nGE0Ao/4f9f/I9T8A9TD8LvjHK7YAAAAASUVORK5CYII=",
)
private val STRIPES_LOD_1_PNG: ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAQAAAAACCAYAAAC3zQLZAAAAI0lEQVR42mP4z8DwfyTjEe79/6PxP8KDYDQBjBYAo/E/cjEA9TD8LjOaNUYAAAAASUVORK5CYII=",
)
private val STRIPES_LOD_2_PNG: ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAQAAAAACCAYAAAC3zQLZAAAAH0lEQVR42mP4z8DwfxSPXDwaBCMcj4bAaAEwikcuBgD1MPwu8TpIhAAAAABJRU5ErkJggg==",
)
private val RED_PNG: ByteArray =
    Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAEUlEQVR42mP4z8DwH4QZYAwAR8oH+Rq28akAAAAASUVORK5CYII=")
private val BLUE_PNG: ByteArray =
    Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAEElEQVR42mNgYPj/H4KhDAA/0gf5XBPgQgAAAABJRU5ErkJggg==")
