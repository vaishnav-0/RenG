package com.rohittp.reng.internal.firewall

import com.rohittp.reng.RawResourceKey
import com.rohittp.reng.ResourceAccessMode
import com.rohittp.reng.ResourceLimits
import com.rohittp.reng.Store
import com.rohittp.reng.StoredRawResource
import com.rohittp.reng.internal.basemap.BasemapStyleManifest
import com.rohittp.reng.internal.basemap.tileTimeRoutes
import com.rohittp.reng.internal.planning.CanonicalBasemapTile
import com.rohittp.rentile.PreparedStyle
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlinx.coroutines.test.runTest

/**
 * Decoded DEM texels held across frames by content digest (ADR 0116), through the real engine: its PNG
 * decode and its digest verification. These need the platform's image decoder, which `androidHostTest`
 * lacks, so they live with the other decoding suites in `cglTest` (JVM and macOS).
 *
 * The store persists, as an app's does: a store that forgets every write makes each frame a fresh fetch,
 * and a fetch always decodes, so it could not show held content being reused.
 */
class TerrainContentReuseTest {

    @Test
    fun aSecondFrameReusesTheSameDecodedTexelsAndHeights() = runTest {
        val transport = RecordingTerrainTransport(statusCode = 200, body = TERRAIN_PNG_A)
        val host = basemapEngineHost(transport = transport, store = PersistingHostStore())
        try {
            val acquisition = TerrainAcquisition(host)
            val style = host.withOperation(ResourceAccessMode.NORMAL) { host.terrainStyle(CACHED_TERRAIN_STYLE_JSON) }
            val manifest = terrainManifest(CACHED_TERRAIN_STYLE_JSON)
            val first = host.acquireTerrainFrame(acquisition, style, manifest)
            val second = host.acquireTerrainFrame(acquisition, style, manifest)
            val firstDem = assertNotNull(first.demTileFor(CACHED_TERRAIN_TILE))
            val secondDem = assertNotNull(second.demTileFor(CACHED_TERRAIN_TILE))

            assertSame(firstDem.texels, secondDem.texels, "the engine omitted the held decode")
            assertContentEquals(firstDem.texels.image.rgbaSnapshot(), secondDem.texels.image.rgbaSnapshot())
            assertContentEquals(byteArrayOf(-128, 10, 0, -1), secondDem.texels.image.rgbaSnapshot().take(4).toByteArray())
            assertEquals(1, transport.requestedUrls().size, "the second normal frame reads stored content")
        } finally {
            host.close()
        }
    }

    @Test
    fun changedBytesAtTheSameTileReplaceTheHeightsWithinOneRenderer() = runTest {
        val transport = RecordingTerrainTransport(statusCode = 200, body = TERRAIN_PNG_A)
        val host = basemapEngineHost(transport = transport, store = PersistingHostStore())
        try {
            val acquisition = TerrainAcquisition(host)
            val style = host.withOperation(ResourceAccessMode.NORMAL) { host.terrainStyle(CACHED_TERRAIN_STYLE_JSON) }
            val manifest = terrainManifest(CACHED_TERRAIN_STYLE_JSON)
            val first = assertNotNull(
                host.acquireTerrainFrame(acquisition, style, manifest).demTileFor(CACHED_TERRAIN_TILE),
            )
            transport.body = TERRAIN_PNG_B
            val second = assertNotNull(
                host.acquireTerrainFrame(acquisition, style, manifest, ResourceAccessMode.RELOAD)
                    .demTileFor(CACHED_TERRAIN_TILE),
            )

            assertEquals(first.requestedTile, second.requestedTile)
            assertNotEquals(first.texels.contentDigest, second.texels.contentDigest)
            assertNotSame(first.texels, second.texels)
            // Terrarium's RGB(128, 10, 0) is 10 metres; RGB(128, 20, 0) is 20 metres.
            assertContentEquals(byteArrayOf(-128, 10, 0, -1), first.texels.image.rgbaSnapshot().take(4).toByteArray())
            assertContentEquals(byteArrayOf(-128, 20, 0, -1), second.texels.image.rgbaSnapshot().take(4).toByteArray())
            assertEquals(2, transport.requestedUrls().size, "RELOAD must serve B at the same URL")
        } finally {
            host.close()
        }
    }

    private suspend fun BasemapEngineHost.acquireTerrainFrame(
        acquisition: TerrainAcquisition,
        style: PreparedStyle,
        manifest: BasemapStyleManifest,
        accessMode: ResourceAccessMode = ResourceAccessMode.NORMAL,
    ): TerrainAcquisitionOutcome.Acquired = withOperation(
        accessMode,
        tileTimeRoutes(manifest, listOf(CACHED_TERRAIN_TILE), accessMode, ResourceLimits()),
    ) {
        assertIs<TerrainAcquisitionOutcome.Acquired>(acquisition.acquire(style, manifest, listOf(CACHED_TERRAIN_TILE)))
    }
}

/** Remembers every write, as a real store does, so the second frame of a test reads stored content. */
private class PersistingHostStore : Store {
    private val records = mutableMapOf<RawResourceKey, StoredRawResource>()

    override suspend fun read(key: RawResourceKey): StoredRawResource? = records[key]

    override suspend fun write(key: RawResourceKey, resource: StoredRawResource) {
        records[key] = resource
    }
}

// One zoom-zero tile has no ring, so the real engine cases isolate one content identity per frame.
private val CACHED_TERRAIN_TILE = CanonicalBasemapTile(lod = 0, tileY = 0, canonicalX = 0)
private val CACHED_TERRAIN_STYLE_JSON = TERRAIN_STYLE_JSON.replace("\"minzoom\":2", "\"minzoom\":0")

// Lossless 256px solid RGBA PNGs, Terrarium heights 10m and 20m. No runtime encoder is involved.
private val TERRAIN_PNG_A: ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAQAAAAEACAYAAABccqhmAAADHUlEQVR4nO3UoQEAIAzAsGmu5nM4Y6IR8VWde+YBTbMdAOwxAAgz" +
    "AAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgz" +
    "AAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgz" +
    "AAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgz" +
    "AAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgz" +
    "AAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgz" +
    "AAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgz" +
    "AAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgz" +
    "AAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgz" +
    "AAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgz" +
    "AAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgzAAgz" +
    "AAgzAAgzAAj7rXoXCGXfIYwAAAAASUVORK5CYII=",
)
private val TERRAIN_PNG_B: ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAQAAAAEACAYAAABccqhmAAADHklEQVR4nO3UoQEAIAzAsB3BwXwOZ0w0Ir6qc888oGm2A4A9BgBh" +
    "BgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBh" +
    "BgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBh" +
    "BgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBh" +
    "BgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBh" +
    "BgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBh" +
    "BgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBh" +
    "BgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBh" +
    "BgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBh" +
    "BgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBh" +
    "BgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBhBgBh" +
    "BgBhBgBhBgBhHwpoF57OOT4sAAAAAElFTkSuQmCC",
)
