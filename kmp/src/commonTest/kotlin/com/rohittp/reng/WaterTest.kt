package com.rohittp.reng

import com.rohittp.reng.internal.identity.ResourceKeyDeriver
import com.rohittp.reng.internal.planning.CanonicalBasemapTile
import com.rohittp.reng.internal.preparation.reduceToWaterMask
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** ADR 0098's public values, the frame's mask decision, a mask's reduction and its key. */
class WaterTest {
    private val camera = Camera(10.0, 20.0, 3.0, 0.0, 0.0)
    private val lighting = Lighting(LightAnchor.Camera(Vector3(0.0, 0.0, 1.0)))
    private val masked = BasemapSelection(style = 0, waterMask = WaterMask(style = 1))

    @Test
    fun aWaterMaskNamesAStyleAtASupportedResolution() {
        assertEquals(128, WaterMask(style = 2).resolution)
        assertEquals(setOf(32, 64, 128, 256), WaterMask.SUPPORTED_RESOLUTIONS)
        assertFailsWith<IllegalArgumentException> { WaterMask(style = -1) }
        assertFailsWith<IllegalArgumentException> { WaterMask(style = 1, resolution = 100) }
        assertFailsWith<IllegalArgumentException> { WaterMask(style = 1, resolution = 512) }
    }

    @Test
    fun aMaskStyleMustDifferFromTheStylesItTreats() {
        assertFailsWith<IllegalArgumentException> { BasemapSelection(style = 1, waterMask = WaterMask(style = 1)) }
        assertFailsWith<IllegalArgumentException> {
            BasemapSelection(style = 0, blend = BasemapBlend(2, BlendMask.Uniform(0.5f)), waterMask = WaterMask(style = 2))
        }
        assertEquals(masked, BasemapSelection(style = 0, waterMask = WaterMask(style = 1)))
        assertNotEquals(masked, BasemapSelection(style = 0))
    }

    @Test
    fun aTreatmentAndASpecularTermAreValidatedWhereTheyAreBuilt() {
        assertFailsWith<IllegalArgumentException> { WaterTreatment(1.5f, 0f, 0f) }
        assertFailsWith<IllegalArgumentException> { WaterTreatment(0f, 0f, 0f, strength = -0.1f) }
        assertFailsWith<IllegalArgumentException> { WaterTreatment(0f, 0f, Float.NaN) }
        assertFailsWith<IllegalArgumentException> { WaterTreatment(0f, 0f, 0f, detail = 1.5f) }
        assertFailsWith<IllegalArgumentException> { WaterTreatment(0f, 0f, 0f, detail = -0.5f) }
        assertFailsWith<IllegalArgumentException> { WaterShallows(0.5f, 0.5f, 0.5f, depthMetres = 0f) }
        assertFailsWith<IllegalArgumentException> { WaterShallows(1.5f, 0.5f, 0.5f, depthMetres = 100f) }
        assertEquals(WaterTreatment.DEFAULT_DETAIL, WaterTreatment(0.1f, 0.2f, 0.3f).detail)
        assertNull(WaterTreatment(0.1f, 0.2f, 0.3f).shallows)
        val shallows = WaterShallows(0.4f, 0.8f, 0.95f, depthMetres = 1500f)
        assertEquals(shallows, WaterShallows(0.4f, 0.8f, 0.95f, depthMetres = 1500f))
        assertEquals(
            WaterTreatment(0.1f, 0.2f, 0.3f, detail = 0.25f, shallows = shallows),
            WaterTreatment(0.1f, 0.2f, 0.3f, detail = 0.25f, shallows = shallows),
        )
        assertNotEquals(WaterTreatment(0.1f, 0.2f, 0.3f), WaterTreatment(0.1f, 0.2f, 0.3f, detail = 0.25f))
        assertNotEquals(WaterTreatment(0.1f, 0.2f, 0.3f), WaterTreatment(0.1f, 0.2f, 0.3f, shallows = shallows))
        val stops = listOf(WaterDepthStop(500f, 0.3f, 0.7f, 0.9f), WaterDepthStop(4500f, 0.15f, 0.35f, 0.65f))
        assertFailsWith<IllegalArgumentException> { WaterBathymetry(stops.take(1)) }
        assertFailsWith<IllegalArgumentException> { WaterBathymetry(stops + stops + stops) }
        assertFailsWith<IllegalArgumentException> { WaterBathymetry(stops.reversed()) }
        assertFailsWith<IllegalArgumentException> { WaterBathymetry(listOf(stops[0], stops[0])) }
        assertFailsWith<IllegalArgumentException> { WaterDepthStop(-1f, 0.5f, 0.5f, 0.5f) }
        assertFailsWith<IllegalArgumentException> { WaterDepthStop(10f, 0.5f, 1.5f, 0.5f) }
        assertNull(WaterTreatment(0.1f, 0.2f, 0.3f).bathymetry)
        assertEquals(WaterBathymetry(stops), WaterBathymetry(stops.toMutableList()))
        assertNotEquals(WaterTreatment(0.1f, 0.2f, 0.3f), WaterTreatment(0.1f, 0.2f, 0.3f, bathymetry = WaterBathymetry(stops)))
        assertFailsWith<IllegalArgumentException> { Specular(strength = -1f) }
        assertFailsWith<IllegalArgumentException> { Specular(strength = 1f, shininess = 0f) }
        assertEquals(Specular.DEFAULT_SHININESS, Specular(0.5f).shininess)
        assertEquals(Specular(0.5f, 8f), Specular(0.5f, 8f))
    }

    @Test
    fun aFrameReadsItsMaskOnlyWhenItDrawsTheBasemapAndSomethingUsesIt() {
        fun plan(
            basemap: BasemapSelection? = masked,
            water: WaterTreatment? = null,
            lighting: Lighting? = null,
            drawBasemap: Boolean = true,
        ) = FramePlan(0, camera, drawBasemap = drawBasemap, basemap = basemap, lighting = lighting, water = water)
        val tint = WaterTreatment(0.1f, 0.2f, 0.3f)
        val glint = Lighting(lighting.anchor, specular = Specular(0.4f))
        assertNull(plan().waterMaskInUse(), "a mask nothing reads is not read")
        assertNull(plan(lighting = lighting).waterMaskInUse(), "a light without specular reads no mask")
        assertNull(plan(basemap = null, water = tint).waterMaskInUse(), "a treatment without a mask is a no-op")
        assertNull(plan(water = tint, drawBasemap = false).waterMaskInUse(), "no basemap, no mask")
        assertEquals(WaterMask(1), plan(water = tint).waterMaskInUse())
        assertEquals(WaterMask(1), plan(lighting = glint).waterMaskInUse())
    }

    @Test
    fun aMaskTexelIsTheBrightestChannelBoxAveragedOverItsBlock() {
        // 4x4 RGBA reduced to 2x2: top-left all white, top-right pure blue (max channel 255), bottom-left
        // half its pixels white (coverage 0.5), bottom-right transparent.
        val side = 4
        val rgba = ByteArray(side * side * 4)
        fun set(x: Int, y: Int, r: Int, g: Int, b: Int, a: Int) {
            val offset = (y * side + x) * 4
            rgba[offset] = r.toByte()
            rgba[offset + 1] = g.toByte()
            rgba[offset + 2] = b.toByte()
            rgba[offset + 3] = a.toByte()
        }
        for (y in 0..1) for (x in 0..1) set(x, y, 255, 255, 255, 255)
        for (y in 0..1) for (x in 2..3) set(x, y, 0, 0, 255, 255)
        set(0, 2, 255, 255, 255, 255)
        set(1, 3, 255, 255, 255, 255)
        assertContentEquals(
            byteArrayOf(255.toByte(), 255.toByte(), 128.toByte(), 0),
            reduceToWaterMask(rgba, side, side, 2),
        )
        assertFailsWith<IllegalArgumentException> { reduceToWaterMask(rgba, side, side, 3) }
    }

    @Test
    fun aMaskTileKeyNeverCollidesWithABasemapTileKey() {
        val deriver = ResourceKeyDeriver()
        val tile = CanonicalBasemapTile(lod = 3, tileY = 2, canonicalX = 5)
        val digest = "a".repeat(64)
        val mask = deriver.waterMaskTile(digest, tile, 256).key
        assertNotEquals(deriver.basemapTile(digest, tile, OutputPixelSize(256, 256)).key, mask)
        assertNotEquals(deriver.waterMaskTile(digest, tile, 128).key, mask)
        assertNotEquals(deriver.waterMaskTile(digest, tile.copy(canonicalX = 6), 256).key, mask)
        assertEquals(deriver.waterMaskTile(digest, tile, 256).key, mask)
    }
}
