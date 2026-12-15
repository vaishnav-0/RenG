package com.rohittp.reng.internal.firewall

import com.rohittp.reng.ConcurrentRecorder
import com.rohittp.reng.RenGErrorCode
import com.rohittp.reng.ResourceAccessMode
import com.rohittp.reng.ResourceClass
import com.rohittp.reng.ResourceKey
import com.rohittp.reng.ResourceLimits
import com.rohittp.reng.ResourceLocator
import com.rohittp.reng.StoredRawResource
import com.rohittp.reng.StoredRawResourceMetadata
import com.rohittp.reng.Transport
import com.rohittp.reng.TransportRequest
import com.rohittp.reng.TransportResponse
import com.rohittp.reng.internal.basemap.BasemapStyleManifest
import com.rohittp.reng.internal.basemap.BasemapStyleManifestOutcome
import com.rohittp.reng.internal.basemap.deriveBasemapStyleManifest
import com.rohittp.reng.internal.basemap.tileTimeRoutes
import com.rohittp.reng.internal.identity.CanonicalBytes
import com.rohittp.reng.internal.identity.PureKotlinSha256
import com.rohittp.reng.internal.identity.ResourceKeyDeriver
import com.rohittp.reng.internal.planning.CanonicalBasemapTile
import com.rohittp.reng.internal.terrain.DemEncoding
import com.rohittp.reng.internal.terrain.DemTileCoordinate
import com.rohittp.reng.internal.terrain.DemTileWindow
import com.rohittp.reng.internal.terrain.demTileWindowFor
import com.rohittp.reng.internal.terrain.demTexelsOf
import com.rohittp.rentile.PreparedStyle
import com.rohittp.rentile.DemTexels
import com.rohittp.rentile.DemTileContent
import com.rohittp.rentile.TerrainDemEncoding
import com.rohittp.rentile.TerrainSourceDescriptor
import com.rohittp.rentile.TileId
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

/**
 * Cycle C's task 20 across ADR 0016's firewall: the terrain descriptor, the ground radiance, the DEM
 * request and its perimeter ring, and ADR 0041's degradation.
 *
 * **Everything here is Skia-free, which is why it lives in `commonTest`.** A DEM tile that genuinely
 * arrives has been through Rentile's decoder, and this project's `androidHostTest` runtime resolves
 * skiko's API without its native library -- so the cases that need a *successful* acquisition are
 * driven through [TerrainAcquisition.matchDemTiles] with hand-constructed [DemTileContent]s rather than
 * through a rasteriser. The frame-to-frame cases that need the real decoder are `TerrainContentReuseTest`,
 * in `cglTest`.
 */
class TerrainAcquisitionTest {

    // ---- the descriptor, and the digest that hides in it ------------------------------------------

    /**
     * The style declares terrain, and every field of the descriptor is read from the *source* rather than
     * from the `terrain` block -- which is why the fixture sets all four away from Rentile's own defaults
     * (`tileSize` defaults to 512, `minzoom` to 0, `maxzoom` to 30, `encoding` to mapbox). A fixture at
     * the defaults cannot tell a descriptor that was read from one that was invented.
     */
    @Test
    fun exposesTheStylesTerrainDescriptor() = runTest {
        withTerrainHost { host, acquisition ->
            val style = host.terrainStyle(TERRAIN_STYLE_JSON)
            val declared = assertIs<TerrainSourceOutcome.Declared>(
                acquisition.terrainSource(style, terrainManifest(TERRAIN_STYLE_JSON)),
            )
            assertEquals(TERRAIN_SOURCE_ID, declared.source.styleSourceId)
            // RenG's own enum, never Rentile's: the translation is the firewall's job and this is where
            // it either happened or did not.
            assertEquals(DemEncoding.TERRARIUM, declared.source.encoding)
            assertEquals(256, declared.source.tileSizePx)
            assertEquals(2, declared.source.minimumZoom)
            assertEquals(14, declared.source.maximumZoom)
        }
    }

    /**
     * The trap, named on its own so nothing has to rediscover it: Rentile's
     * [TerrainSourceDescriptor.sourceId] is `sha256Hex` of the style's source id, not the source id.
     *
     * The digest is a literal rather than a derivation, so this case cannot agree with a hashing bug by
     * restating it.
     */
    @Test
    fun theEnginesTerrainSourceIdIsADigestRatherThanTheStylesOwn() = runTest {
        withTerrainHost { host, _ ->
            val descriptor = host.terrainSourceDescriptor(host.terrainStyle(TERRAIN_STYLE_JSON))
            assertNotEquals(TERRAIN_SOURCE_ID, descriptor?.sourceId)
            assertEquals(TERRAIN_SOURCE_ID_DIGEST, descriptor?.sourceId)
        }
    }

    /** No `terrain` block: flat ground is what the style asked for, and nothing is degraded. */
    @Test
    fun reportsNoTerrainForAStyleThatDeclaresNone() = runTest {
        withTerrainHost { host, acquisition ->
            val style = host.terrainStyle(LIT_STYLE_JSON)
            assertIs<TerrainSourceOutcome.NotDeclared>(
                acquisition.terrainSource(style, terrainManifest(LIT_STYLE_JSON)),
            )
        }
    }

    /**
     * RenG's own reading of `terrain.source` and the engine's compiled one must name the same source. A
     * frame where they do not degrades rather than displacing from a source RenG never routed.
     */
    @Test
    fun refusesAStyleAndAManifestThatNameDifferentTerrainSources() = runTest {
        withTerrainHost { host, acquisition ->
            val style = host.terrainStyle(TERRAIN_STYLE_JSON)
            assertIs<TerrainSourceOutcome.Disagreed>(
                acquisition.terrainSource(style, terrainManifest(OTHER_TERRAIN_STYLE_JSON)),
            )
        }
    }

    /**
     * The same disagreement in the other direction, which is a different branch and not a symmetry of the
     * case above: the engine compiled no terrain source while RenG's manifest names one. Whichever side is
     * wrong, the ring RenG preregistered is for a source the engine will never ask for.
     */
    @Test
    fun refusesAManifestThatNamesTerrainForAStyleTheEngineCompiledWithout() = runTest {
        withTerrainHost { host, acquisition ->
            val style = host.terrainStyle(LIT_STYLE_JSON)
            assertIs<TerrainSourceOutcome.Disagreed>(
                acquisition.terrainSource(style, terrainManifest(TERRAIN_STYLE_JSON)),
            )
        }
    }

    // ---- ground radiance, which is not about terrain at all ---------------------------------------

    /**
     * Half of the independence claim: a style with `lights` and no `terrain` still has a ground radiance.
     * The other half is [reportsNoGroundRadianceForAStyleWithTerrainAndNoLights], and neither direction is
     * worth anything without the other.
     */
    @Test
    fun exposesGroundRadianceForAStyleWithLightsAndNoTerrain() = runTest {
        withTerrainHost { host, acquisition ->
            val style = host.terrainStyle(LIT_STYLE_JSON)
            val radiance = assertNotNull(acquisition.groundRadiance(style))
            assertIs<TerrainSourceOutcome.NotDeclared>(
                acquisition.terrainSource(style, terrainManifest(LIT_STYLE_JSON)),
            )
            assertTrue(
                radiance.red > 0.0 && radiance.red < 1.0,
                "Rentile's own default lights land near-white rather than white: ${radiance.red}",
            )
        }
    }

    /** The other half: terrain without lights compiles no radiance. */
    @Test
    fun reportsNoGroundRadianceForAStyleWithTerrainAndNoLights() = runTest {
        withTerrainHost { host, acquisition ->
            val style = host.terrainStyle(TERRAIN_STYLE_JSON)
            assertNull(acquisition.groundRadiance(style))
            assertIs<TerrainSourceOutcome.Declared>(
                acquisition.terrainSource(style, terrainManifest(TERRAIN_STYLE_JSON)),
            )
        }
    }

    /**
     * The three components are gamma re-encoded over a *sum*, so full ambient plus full directional light
     * from directly overhead reaches `2^(1/2.2)`, roughly `1.370`. Above one is legal, and RenG does not
     * clamp it on the way past.
     *
     * The bound is arithmetic on `2` rather than a copy of Rentile's formula, and the `> 1.0` assertion is
     * the claim itself: a clamp at one would leave the equality below failing by 0.37, which no tolerance
     * hides.
     */
    @Test
    fun leavesGroundRadianceUnclampedAboveOne() = runTest {
        withTerrainHost { host, acquisition ->
            val radiance = assertNotNull(acquisition.groundRadiance(host.terrainStyle(SATURATED_LIGHT_STYLE_JSON)))
            val bound = 2.0.pow(1.0 / 2.2)
            listOf(radiance.red, radiance.green, radiance.blue).forEach { component ->
                assertTrue(component > 1.0, "a radiance component above one is legal, got $component")
                assertTrue(abs(component - bound) < 1e-9, "and it reaches the encoding's own ceiling $bound")
            }
        }
    }

    // ---- the request: the visible set plus a perimeter ring ---------------------------------------

    /**
     * The ring, asserted against the exact nine tiles one visible tile expands to.
     *
     * Nine rather than five, because a padded DEM border needs its corner texels and only the diagonal
     * neighbour carries them.
     */
    @Test
    fun requestsTheVisibleSetAndItsWholeEightNeighbourhood() {
        val requested = terrainTileRequest(listOf(TERRAIN_TILE))
        val expected = (1..3).flatMap { y ->
            (4..6).map { x -> CanonicalBasemapTile(lod = 3, tileY = y, canonicalX = x) }
        }
        assertEquals(expected.toSet(), requested.toSet())
        assertEquals(9, requested.size, "no tile is asked for twice")
        assertEquals(TERRAIN_TILE, requested.first(), "the visible set leads, so a caller can still find it")
    }

    /**
     * `y` is clipped and `x` wraps, exactly as Rentile's own `RasterSample.neighbor` does it. At zoom 1
     * the tile `(0, 0)` has no northern neighbour at all, and its western and eastern neighbours are the
     * *same* tile -- so the expansion is four tiles, not nine.
     *
     * The clip is load-bearing rather than tidy: Rentile's `validateTile` throws for a `y` outside the
     * world, and one throw fails the whole call.
     */
    @Test
    fun clipsTheRingAtThePoleAndWrapsItAcrossTheAntimeridian() {
        val requested = terrainTileRequest(listOf(CanonicalBasemapTile(lod = 1, tileY = 0, canonicalX = 0)))
        assertEquals(
            setOf(
                CanonicalBasemapTile(lod = 1, tileY = 0, canonicalX = 0),
                CanonicalBasemapTile(lod = 1, tileY = 0, canonicalX = 1),
                CanonicalBasemapTile(lod = 1, tileY = 1, canonicalX = 0),
                CanonicalBasemapTile(lod = 1, tileY = 1, canonicalX = 1),
            ),
            requested.toSet(),
        )
        assertEquals(4, requested.size)
        assertTrue(requested.none { it.tileY < 0 }, "a neighbour off the top of the world does not exist")
    }

    /** The whole world in one tile has no neighbours, and each lod expands against its own dimension. */
    @Test
    fun expandsEachLodAgainstItsOwnWorldDimension() {
        val wholeWorld = CanonicalBasemapTile(lod = 0, tileY = 0, canonicalX = 0)
        assertEquals(listOf(wholeWorld), terrainTileRequest(listOf(wholeWorld)))

        val mixed = terrainTileRequest(listOf(wholeWorld, CanonicalBasemapTile(lod = 1, tileY = 0, canonicalX = 0)))
        assertEquals(1, mixed.count { it.lod == 0 }, "the zoom 0 tile still has no ring")
        assertEquals(4, mixed.count { it.lod == 1 }, "and the zoom 1 tile keeps its own")
    }

    /**
     * The ring costs no extra preregistration, which is the whole reason it is affordable -- and this case
     * proves that rather than asserting it.
     *
     * Only the **visible** tile is handed to `tileTimeRoutes`, so the routes below are the 3x3
     * neighbourhood it declares for a `raster-dem` source and nothing more. The firewall refuses an
     * unpreregistered url at the store index before the consumer's `Transport` is ever reached, so a
     * consumer that saw all nine urls saw nine routes that already existed. The urls are hand-written
     * literals, so this cannot pass by restating the composition under test.
     */
    @Test
    fun asksForEveryRingTileOverRoutesTheVisibleSetAlreadyPreregistered() = runTest {
        val transport = RecordingTerrainTransport()
        val host = basemapEngineHost(transport = transport, store = CountingHostStore())
        try {
            val manifest = terrainManifest(TERRAIN_STYLE_JSON)
            host.withOperation(
                ResourceAccessMode.NORMAL,
                tileTimeRoutes(manifest, listOf(TERRAIN_TILE), ResourceAccessMode.NORMAL, ResourceLimits()),
            ) {
                val style = host.terrainStyle(TERRAIN_STYLE_JSON)
                TerrainAcquisition(host).acquire(style, manifest, listOf(TERRAIN_TILE))
            }
            val requestedUrls = transport.requestedUrls()
            assertEquals(TERRAIN_RING_URLS.toSet(), requestedUrls.toSet())
            assertEquals(TERRAIN_RING_URLS.size, requestedUrls.size, "and each exactly once")
        } finally {
            host.close()
        }
    }

    /** A frame with no ground tiles asks the engine for nothing, and reports no missing coverage. */
    @Test
    fun asksForNothingWhenTheFrameHasNoVisibleTiles() = runTest {
        val transport = RecordingTerrainTransport()
        val host = basemapEngineHost(transport = transport, store = CountingHostStore())
        try {
            val outcome = host.withOperation(ResourceAccessMode.NORMAL) {
                val style = host.terrainStyle(TERRAIN_STYLE_JSON)
                TerrainAcquisition(host).acquire(style, terrainManifest(TERRAIN_STYLE_JSON), emptyList())
            }
            val acquired = assertIs<TerrainAcquisitionOutcome.Acquired>(outcome)
            assertTrue(acquired.requestedTiles.isEmpty())
            assertTrue(acquired.absentTiles.isEmpty())
            assertTrue(transport.requestedUrls().isEmpty())
        } finally {
            host.close()
        }
    }

    // ---- matching a short, reordered result list onto its request ---------------------------------

    /**
     * **The mechanism ADR 0041 says makes absence observable at all.**
     *
     * Rentile drops a tile below `minimumZoom` or outside the source's `bounds` through `mapNotNull` --
     * no diagnostic, no exception -- and exposes no `bounds` to predict it with, so a short list is
     * ordinary rather than exceptional. The fixture is short *and* out of order, which is what separates
     * "matched by `requestedTile`" from every cheaper rule: matching by position pairs the first requested
     * tile with a result for a different one. The assertions read the payload rather than the key, so a
     * map built by position cannot satisfy them by construction.
     */
    @Test
    fun matchesEachResultToTheTileItWasRequestedForRatherThanToItsPosition() {
        val host = basemapEngineHost()
        try {
            val requested = listOf(
                CanonicalBasemapTile(lod = 3, tileY = 2, canonicalX = 4),
                CanonicalBasemapTile(lod = 3, tileY = 2, canonicalX = 5),
                CanonicalBasemapTile(lod = 3, tileY = 2, canonicalX = 6),
                CanonicalBasemapTile(lod = 3, tileY = 3, canonicalX = 5),
            )
            // The engine answered for three of the four, and not in the order they were asked for.
            val results = listOf(
                demTile(requested[3], payload = 30),
                demTile(requested[0], payload = 10),
                demTile(requested[2], payload = 20),
            )

            val matched = TerrainAcquisition(host).matchDemTiles(requested, results, tileSizePx = 1)

            assertEquals(3, matched.size)
            assertEquals(10, payloadOf(matched[requested[0]]))
            assertNull(matched[requested[1]], "the tile the engine dropped stays dropped")
            assertEquals(20, payloadOf(matched[requested[2]]))
            assertEquals(30, payloadOf(matched[requested[3]]))
        } finally {
            host.close()
        }
    }

    /**
     * The same short list read the way ADR 0041's coverage diagnostic reads it: the dropped tiles are
     * named, in request order, and everything else is acquired. A consumer acts differently on two missing
     * tiles and on a hundred, so this has to be the tiles that are genuinely missing rather than however
     * many the returned list happened to be short by.
     */
    @Test
    fun namesTheTilesTheEngineDroppedRatherThanCountingTheShortfall() {
        val host = basemapEngineHost()
        try {
            val requested = terrainTileRequest(listOf(TERRAIN_TILE))
            val dropped = setOf(requested[1], requested[4])
            val results = requested.filterNot { it in dropped }.reversed().map { demTile(it, payload = 1) }

            val acquired = TerrainAcquisitionOutcome.Acquired(
                source = TERRAIN_SOURCE,
                requestedTiles = requested,
                demTiles = TerrainAcquisition(host).matchDemTiles(requested, results, tileSizePx = 1),
            )

            assertEquals(listOf(requested[1], requested[4]), acquired.absentTiles)
            assertEquals(7, acquired.acquiredTileCount)
            assertNull(acquired.demTileFor(requested[1]))
            assertNotNull(acquired.demTileFor(requested[0]))
        } finally {
            host.close()
        }
    }

    /**
     * The translation seam, asserted at the one shape that can tell every axis apart: an overzoomed,
     * world-wrapped request whose source tile agrees with it in no coordinate at all.
     *
     * The pair is Rentile's own fixture (`RasterResourceTest.kt:19-51`) -- a `z = 4` request at `x = 13`,
     * `y = 10` answered from its `z = 2` ancestor -- so the window derived from the translated pair is
     * checked against a number Rentile itself publishes rather than against RenG's arithmetic restated.
     * Running it *through* `demTileWindowFor` is the point: a transposed or canonicalised translation
     * would still produce a `DemTileCoordinate`, and only the window says whether it produced the right
     * one.
     *
     * **Only decoded texels cross this API.** That preserves Task 13's finding: RenG used to re-decode
     * `ValidatedDemTile.bytes` with its own PNG decoder,
     * and five of the corpus's six terrain styles serve **WebP**, so every one of those tiles fetched
     * 200, passed the engine's validation and was thrown away without a word. Rentile decodes the
     * container now, so what crosses this seam is pixels, with no encoded container to decode again.
     */
    @Test
    fun translatesTheEnginesTileIdsAndEncodingIntoRenGsOwnVocabulary() {
        val host = basemapEngineHost()
        try {
            val requested = CanonicalBasemapTile(lod = 4, tileY = 10, canonicalX = 13)
            val result = DemTileContent(
                requestedTile = TileId(z = 4, x = 13, y = 10),
                sourceTile = TileId(z = 2, x = 3, y = 2),
                sourceId = TERRAIN_SOURCE_ID_DIGEST,
                encoding = TerrainDemEncoding.MAPBOX,
                contentDigest = TERRAIN_SOURCE_ID_DIGEST,
                texels = DemTexels(width = 1, height = 1, rgba = byteArrayOf(7, 8, 9, -1)),
            )

            val dem = assertNotNull(
                TerrainAcquisition(host).matchDemTiles(listOf(requested), listOf(result), tileSizePx = 1)[requested],
                "a DEM whose container RenG cannot decode is still a DEM Rentile decoded",
            )

            assertEquals(DemTileCoordinate(z = 4, x = 13, y = 10), dem.requestedTile)
            assertEquals(DemTileCoordinate(z = 2, x = 3, y = 2), dem.sourceTile)
            assertEquals(DemEncoding.MAPBOX, dem.encoding)
            assertEquals(
                DemTileWindow(childScale = 4, childX = 1, childY = 2),
                demTileWindowFor(dem.requestedTile, dem.sourceTile),
                "the translated pair still resolves to Rentile's own published window",
            )
            assertContentEquals(
                byteArrayOf(7, 8, 9, -1),
                dem.texels.image.rgbaSnapshot(),
                "the engine's own decoded texels cross the firewall unaltered",
            )
            assertEquals(TERRAIN_SOURCE_ID_DIGEST, dem.texels.contentDigest)
        } finally {
            host.close()
        }
    }

    /**
     * **Rows cross top-down, and nothing further along can tell if they did not.**
     *
     * Rentile documents `DemTexels` as rows ordered top-down from the tile's top edge, which under XYZ
     * is its **north** edge, and RenG's own canonical decoded form says the same. A flip here mirrors
     * every tile about its own centre line: it compiles, renders, and produces
     * terrain, which is `GroundPipeline`'s own "invisible on a solid-coloured tile and catastrophic on a
     * real map". The padded-texture and readback fixtures cannot catch it -- one builds its own texels
     * and the others are uniform per tile -- so the assertion belongs here, where the engine's array
     * becomes RenG's.
     *
     * The fixture's four texels differ in **red**, so a flip, a transpose and a column swap each move a
     * different byte.
     */
    @Test
    fun adoptsTheEnginesTexelsInTheirOwnRowOrder() {
        val host = basemapEngineHost()
        try {
            val requested = CanonicalBasemapTile(lod = 3, tileY = 2, canonicalX = 4)
            val id = TileId(z = 3, x = 4, y = 2)
            // Row 0 (north): red 1 then 2. Row 1 (south): red 3 then 4.
            val rgba = byteArrayOf(
                1, 0, 0, -1, 2, 0, 0, -1,
                3, 0, 0, -1, 4, 0, 0, -1,
            )
            val result = DemTileContent(
                requestedTile = id,
                sourceTile = id,
                sourceId = TERRAIN_SOURCE_ID_DIGEST,
                encoding = TerrainDemEncoding.MAPBOX,
                contentDigest = TERRAIN_SOURCE_ID_DIGEST,
                texels = DemTexels(width = 2, height = 2, rgba = rgba),
            )

            val dem = assertNotNull(
                TerrainAcquisition(host).matchDemTiles(listOf(requested), listOf(result), tileSizePx = 2)[requested],
            )

            assertContentEquals(rgba, dem.texels.image.rgbaSnapshot(), "the engine's rows, in the engine's order")
            assertTrue(dem.texels.image.readRgbaBytes { it === rgba }, "adoption transfers the exact array")
        } finally {
            host.close()
        }
    }

    /**
     * **The one check RenG still owes on a DEM, at the seam where it is now made.**
     *
     * Rentile bounds a DEM's dimensions against its own policy ceiling and never against the
     * `tileSizePx` its own `TerrainSourceDescriptor` declares, so a source can answer with an image
     * the padding and window arithmetic were never built for. A result that disagrees is dropped, and
     * dropping it here rather than later is the point: ADR 0041's coverage diagnostic already counts a
     * requested tile with no entry in the match, so a DEM that arrives unusable is reported by the
     * machinery that already existed, instead of vanishing at draw time with nothing listening.
     *
     * The second tile is the same fixture at the size the source declared, so the refusal cannot be
     * mistaken for a match that never worked.
     */
    @Test
    fun dropsAResultWhoseTexelsAreNotTheSizeTheSourceDeclared() {
        val host = basemapEngineHost()
        try {
            val requested = listOf(
                CanonicalBasemapTile(lod = 3, tileY = 2, canonicalX = 4),
                CanonicalBasemapTile(lod = 3, tileY = 2, canonicalX = 5),
            )
            val results = listOf(demTile(requested[0], payload = 10), demTile(requested[1], payload = 20))

            val atOne = TerrainAcquisition(host).matchDemTiles(requested, results, tileSizePx = 1)
            val atTwo = TerrainAcquisition(host).matchDemTiles(requested, results, tileSizePx = 2)

            assertEquals(2, atOne.size, "one-texel results agree with a source declaring one texel")
            assertTrue(atTwo.isEmpty(), "and disagree with one declaring two, so neither is matched")
        } finally {
            host.close()
        }
    }

    // ---- decoded content held across frames ------------------------------------------------------

    @Test
    fun terminalClearDropsDecodedTexelsAndRefusesLateRecordings() = runTest {
        val cache = DecodedDemTexels(capacityBytes = 16)
        val texels = cachedTexels("held")
        cache.recordUse(listOf(texels))
        val inFlight = cache.snapshot()
        assertEquals(1, cache.size)
        cache.clear()
        assertEquals(0, cache.size)
        assertTrue(cache.snapshot().isEmpty())
        cache.recordUse(inFlight.values)
        assertTrue(cache.snapshot().isEmpty(), "a preparation completing after close cannot retain texels again")
        assertSame(texels, inFlight["held"], "an in-flight frame keeps its own strong reference")
        cache.clear()
        assertEquals(0, cache.size, "terminal clear is idempotent")
    }

    @Test
    fun evictsTheLeastRecentlyUsedDigestAndRecallingOneMakesItMostRecent() = runTest {
        val cache = DecodedDemTexels(capacityBytes = 2L * 4)
        val a = cachedTexels("a")
        val b = cachedTexels("b")
        val c = cachedTexels("c")
        cache.recordUse(listOf(a, b))
        val held = cache.snapshot()
        cache.recordUse(listOf(assertNotNull(held["a"])))
        cache.recordUse(listOf(c))
        assertEquals(listOf("a", "c"), cache.snapshot().keys.toList(), "recall spared a and evicted b")
        assertSame(b, held["b"], "another frame's strong snapshot survives eviction")
        cache.recordUse(listOf(b))
        assertEquals(listOf("c", "b"), cache.snapshot().keys.toList(), "a is now the eldest")
    }

    @Test
    fun cacheCapacityCountsPixelsRatherThanEntries() = runTest {
        val small = cachedTexels("small") // 4 bytes.
        val large = cachedTexels("large", tileSizePx = 2) // 16 bytes.
        val cache = DecodedDemTexels(capacityBytes = 16)
        cache.recordUse(listOf(small, large))
        assertEquals(setOf("large"), cache.snapshot().keys)
        cache.recordUse(listOf(small))
        assertEquals(setOf("small"), cache.snapshot().keys)
    }

    @Test
    fun zeroCapacityRetainsNoDecodedTexelsAcrossRecordings() = runTest {
        val cache = DecodedDemTexels(capacityBytes = 0)
        repeat(2) {
            cache.recordUse(listOf(cachedTexels("small"), cachedTexels("large", tileSizePx = 2)))
            assertEquals(0, cache.size)
            assertTrue(cache.snapshot().isEmpty())
        }
    }

    @Test
    fun heldContentIsCheckedAgainstEachSourcesTileSizeAndMissingHeldContentIsAbsent() {
        val host = basemapEngineHost()
        try {
            val fresh = demTile(TERRAIN_TILE, payload = 1)
            val omitted = DemTileContent(
                requestedTile = fresh.requestedTile,
                sourceTile = fresh.sourceTile,
                sourceId = fresh.sourceId,
                encoding = fresh.encoding,
                contentDigest = fresh.contentDigest,
                texels = null,
            )
            val acquisition = TerrainAcquisition(host)
            val texels = assertNotNull(
                acquisition.matchDemTiles(listOf(TERRAIN_TILE), listOf(fresh), tileSizePx = 1)[TERRAIN_TILE],
            ).texels
            val held = mapOf(fresh.contentDigest to texels)
            val suppliedAgain = assertNotNull(
                acquisition.matchDemTiles(
                    listOf(TERRAIN_TILE), listOf(demTile(TERRAIN_TILE, payload = 1)), 1, held,
                )[TERRAIN_TILE],
            )
            assertNotSame(texels, suppliedAgain.texels, "non-null texels take precedence over held content")
            val recalled = acquisition.matchDemTiles(listOf(TERRAIN_TILE), listOf(omitted), 1, held)
            assertSame(texels, assertNotNull(recalled[TERRAIN_TILE]).texels)
            assertTrue(acquisition.matchDemTiles(listOf(TERRAIN_TILE), listOf(omitted), 2, held).isEmpty())
            assertTrue(acquisition.matchDemTiles(listOf(TERRAIN_TILE), listOf(omitted), 0, held).isEmpty())
            assertTrue(acquisition.matchDemTiles(listOf(TERRAIN_TILE), listOf(omitted), 1).isEmpty())
        } finally {
            host.close()
        }
    }

    @Test
    fun equalContentAcrossTilesStylesAndEncodingsSharesOnlyTheTexels() {
        val host = basemapEngineHost()
        try {
            val other = CanonicalBasemapTile(lod = 3, tileY = 2, canonicalX = 4)
            val id = TileId(z = 3, x = 4, y = 2)
            val held = cachedTexels("shared")
            val result = DemTileContent(
                requestedTile = id,
                sourceTile = id,
                sourceId = "another-source",
                encoding = TerrainDemEncoding.MAPBOX,
                contentDigest = "shared",
                texels = null,
            )
            val matched = assertNotNull(
                TerrainAcquisition(host).matchDemTiles(
                    requested = listOf(other),
                    results = listOf(result),
                    tileSizePx = 1,
                    heldTexels = mapOf("shared" to held),
                )[other],
            )
            assertSame(held, matched.texels)
            assertEquals(DemEncoding.MAPBOX, matched.encoding)
            assertEquals(DemTileCoordinate(z = 3, x = 4, y = 2), matched.requestedTile)
        } finally {
            host.close()
        }
    }

    @Test
    fun theCopyingPathKeepsTheCallersArrayIndependent() {
        val rgba = byteArrayOf(1, 2, 3, -1)
        val texels = assertNotNull(demTexelsOf(1, 1, rgba, tileSizePx = 1, contentDigest = "copy"))
        assertTrue(texels.image.readRgbaBytes { it !== rgba })
        rgba[0] = 99
        assertEquals(1, texels.image.rgbaByteAt(0).toInt())
    }

    // ---- ADR 0041: terrain degrades, it never fails a frame ---------------------------------------

    /**
     * A DEM tile the consumer cannot serve fails Rentile's whole call, and RenG answers with a flat ground
     * rather than with a lost frame.
     *
     * The failure it carries is the firewall's own sanitized one -- a code, a stage, no engine text and no
     * cause -- and that is asserted here, because a degradation that forwarded an adapter's message would
     * breach ADR 0016 while still satisfying every type assertion above it.
     */
    @Test
    fun degradesToFlatGroundWhenTheEngineFailsTheWholeAcquisition() = runTest {
        val transport = RecordingTerrainTransport(statusCode = 404)
        val host = basemapEngineHost(transport = transport, store = CountingHostStore())
        try {
            val manifest = terrainManifest(TERRAIN_STYLE_JSON)
            val outcome = host.withOperation(
                ResourceAccessMode.NORMAL,
                tileTimeRoutes(manifest, listOf(TERRAIN_TILE), ResourceAccessMode.NORMAL, ResourceLimits()),
            ) {
                val style = host.terrainStyle(TERRAIN_STYLE_JSON)
                TerrainAcquisition(host).acquire(style, manifest, listOf(TERRAIN_TILE))
            }

            val degraded = assertIs<TerrainAcquisitionOutcome.Degraded>(outcome)
            assertEquals(TerrainDegradationReason.ACQUISITION_FAILED, degraded.reason)
            assertEquals(RenGErrorCode.RESOURCE_UNAVAILABLE, degraded.failure?.code)
            assertNull(degraded.failure?.cause, "a RenG failure never carries an engine cause")
            assertTrue(
                degraded.failure?.message?.contains("tiles.example") != true,
                "and never an adapter's locator",
            )
        } finally {
            host.close()
        }
    }

    /** A style and a manifest that disagree degrade too, and say which of the two reasons it was. */
    @Test
    fun degradesWithoutTouchingTheEngineWhenTheTwoReadingsDisagree() = runTest {
        val transport = RecordingTerrainTransport()
        val host = basemapEngineHost(transport = transport, store = CountingHostStore())
        try {
            val outcome = host.withOperation(ResourceAccessMode.NORMAL) {
                val style = host.terrainStyle(TERRAIN_STYLE_JSON)
                TerrainAcquisition(host).acquire(
                    style,
                    terrainManifest(OTHER_TERRAIN_STYLE_JSON),
                    listOf(TERRAIN_TILE),
                )
            }
            val degraded = assertIs<TerrainAcquisitionOutcome.Degraded>(outcome)
            assertEquals(TerrainDegradationReason.SOURCE_DISAGREEMENT, degraded.reason)
            assertNull(degraded.failure, "nothing failed: RenG disagreed with itself")
            assertTrue(transport.requestedUrls().isEmpty(), "and no DEM was fetched under the wrong source")
        } finally {
            host.close()
        }
    }

    /**
     * A cancelled frame is not a degraded frame. [TerrainAcquisition.acquire] catches
     * [com.rohittp.reng.RenGException] and nothing wider, so cancellation passes straight through -- and
     * it is asserted on type rather than on identity, because Kotlin's stack recovery may hand back a copy
     * carrying the original as its immediate cause.
     */
    @Test
    fun keepsCancellationUnwrappedRatherThanDegradingOnIt() = runTest {
        val cancellingTransport = object : Transport {
            override suspend fun execute(request: TransportRequest): TransportResponse =
                throw CancellationException("cancelled")
        }
        val host = basemapEngineHost(transport = cancellingTransport, store = CountingHostStore())
        try {
            val manifest = terrainManifest(TERRAIN_STYLE_JSON)
            host.withOperation(
                ResourceAccessMode.NORMAL,
                tileTimeRoutes(manifest, listOf(TERRAIN_TILE), ResourceAccessMode.NORMAL, ResourceLimits()),
            ) {
                val style = host.terrainStyle(TERRAIN_STYLE_JSON)
                assertFailsWith<CancellationException> {
                    TerrainAcquisition(host).acquire(style, manifest, listOf(TERRAIN_TILE))
                }
            }
        } finally {
            host.close()
        }
    }

    // ---- fixture plumbing --------------------------------------------------------------------------

    private suspend fun withTerrainHost(block: suspend (BasemapEngineHost, TerrainAcquisition) -> Unit) {
        val host = basemapEngineHost(transport = RecordingTerrainTransport(), store = CountingHostStore())
        try {
            host.withOperation(ResourceAccessMode.NORMAL) { block(host, TerrainAcquisition(host)) }
        } finally {
            host.close()
        }
    }
}

// ---- fixtures --------------------------------------------------------------------------------------

internal suspend fun BasemapEngineHost.terrainStyle(json: String): PreparedStyle =
    preparedStyle(TERRAIN_STYLE_KEY, terrainStyleRecord(json), TERRAIN_STYLE_BASE_URI)

private const val TERRAIN_STYLE_BASE_URI: String = "https://styles.example/terrain.json"
private const val TERRAIN_DEM_TEMPLATE: String = "https://tiles.example/t/d/{z}/{x}/{y}.png"
private const val TERRAIN_SOURCE_ID: String = "dem"

/** `sha256Hex("dem")`, written out rather than derived -- see the case that reads it. */
private const val TERRAIN_SOURCE_ID_DIGEST: String =
    "5bd1269b11fc4c7c128e36854805a009bde2de968bbe5ddf287cab7bdb1bd6d8"

/**
 * Every descriptor field set away from Rentile's default: `tileSize` defaults to 512, `minzoom` to 0,
 * `maxzoom` to 30 and `encoding` to mapbox. It declares no `lights`, which is one half of the
 * independence claim between terrain and ground radiance.
 */
internal val TERRAIN_STYLE_JSON: String =
    """{"version":8,"name":"reng-terrain-acquisition",""" +
        """"sources":{"$TERRAIN_SOURCE_ID":{"type":"raster-dem","tiles":["$TERRAIN_DEM_TEMPLATE"],""" +
        """"tileSize":256,"encoding":"terrarium","minzoom":2,"maxzoom":14}},""" +
        """"terrain":{"source":"$TERRAIN_SOURCE_ID"},""" +
        """"layers":[{"id":"bg","type":"background","paint":{"background-color":"#ffffff"}}]}"""

/** The same document with `terrain` naming a second, equally real source. */
private val OTHER_TERRAIN_STYLE_JSON: String =
    """{"version":8,"name":"reng-terrain-acquisition-other",""" +
        """"sources":{"$TERRAIN_SOURCE_ID":{"type":"raster-dem","tiles":["$TERRAIN_DEM_TEMPLATE"],""" +
        """"tileSize":256,"encoding":"terrarium","minzoom":2,"maxzoom":14},""" +
        """"other":{"type":"raster-dem","tiles":["https://tiles.example/t/o/{z}/{x}/{y}.png"],""" +
        """"tileSize":256,"minzoom":2,"maxzoom":14}},""" +
        """"terrain":{"source":"other"},""" +
        """"layers":[{"id":"bg","type":"background","paint":{"background-color":"#ffffff"}}]}"""

/** Lights and no terrain: the pairing Rentile compiles a ground radiance for and no DEM source from. */
private val LIT_STYLE_JSON: String =
    """{"version":8,"name":"reng-terrain-lit","sources":{},""" +
        """"lights":[{"id":"a","type":"ambient","properties":{"color":"#ffffff"}},""" +
        """{"id":"d","type":"directional","properties":{"color":"#ffffff"}}],""" +
        """"layers":[{"id":"bg","type":"background","paint":{"background-color":"#ffffff"}}]}"""

/** Both lights at full intensity, the directional one straight overhead: the encoding's own ceiling. */
private val SATURATED_LIGHT_STYLE_JSON: String =
    """{"version":8,"name":"reng-terrain-saturated","sources":{},""" +
        """"lights":[{"id":"a","type":"ambient","properties":{"color":"#ffffff","intensity":1}},""" +
        """{"id":"d","type":"directional","properties":{"color":"#ffffff","intensity":1,""" +
        """"direction":[210,0]}}],""" +
        """"layers":[{"id":"bg","type":"background","paint":{"background-color":"#ffffff"}}]}"""

/** `TileId(z = 3, x = 5, y = 2)`: asymmetric in both axes, so a transposed ring fails rather than passes. */
private val TERRAIN_TILE: CanonicalBasemapTile = CanonicalBasemapTile(lod = 3, tileY = 2, canonicalX = 5)

/**
 * The nine urls [TERRAIN_TILE]'s eight-neighbourhood composes, written out by hand. A derivation here
 * would be `basemapTileUrl` restated, and this fixture exists to check the request against something that
 * is not the code that built it.
 */
private val TERRAIN_RING_URLS: List<String> = listOf(
    "https://tiles.example/t/d/3/4/1.png",
    "https://tiles.example/t/d/3/5/1.png",
    "https://tiles.example/t/d/3/6/1.png",
    "https://tiles.example/t/d/3/4/2.png",
    "https://tiles.example/t/d/3/5/2.png",
    "https://tiles.example/t/d/3/6/2.png",
    "https://tiles.example/t/d/3/4/3.png",
    "https://tiles.example/t/d/3/5/3.png",
    "https://tiles.example/t/d/3/6/3.png",
)

private val TERRAIN_SOURCE: TerrainSource = TerrainSource(
    styleSourceId = TERRAIN_SOURCE_ID,
    encoding = DemEncoding.TERRARIUM,
    tileSizePx = 256,
    minimumZoom = 2,
    maximumZoom = 14,
)

private val TERRAIN_STYLE_KEY: ResourceKey = ResourceKeyDeriver(PureKotlinSha256)
    .external(ResourceClass.BASEMAP_STYLE, ResourceLocator(TERRAIN_STYLE_BASE_URI))
    .key

private fun terrainStyleRecord(json: String): StoredRawResource {
    val bytes = json.encodeToByteArray()
    return StoredRawResource(
        bytes = bytes,
        contentDigest = PureKotlinSha256.digest(CanonicalBytes(bytes)).lowercaseHex,
        metadata = StoredRawResourceMetadata(storedAtEpochMillis = 0L),
    )
}

/** The one-texel payload [demTile] wrote, read back out of the texels the firewall adopted. */
private fun payloadOf(dem: AcquiredDemTile?): Int? =
    dem?.texels?.image?.rgbaSnapshot()?.get(0)?.toInt()?.and(0xFF)

internal fun terrainManifest(json: String): BasemapStyleManifest {
    val outcome = deriveBasemapStyleManifest(json.encodeToByteArray(), TERRAIN_STYLE_BASE_URI)
    return (outcome as BasemapStyleManifestOutcome.Derived).manifest
}

/**
 * One [DemTileContent] shaped exactly as `acquireTerrainTileContent` shapes it, with a one-byte payload
 * identifying the tile it belongs to. No rasteriser is involved: matching a result onto its request never
 * reads the bytes, which is what lets the hardest case in this suite run on every target.
 */
private fun demTile(tile: CanonicalBasemapTile, payload: Int): DemTileContent {
    val id = TileId(z = tile.lod, x = tile.canonicalX, y = tile.tileY)
    return DemTileContent(
        requestedTile = id,
        sourceTile = id,
        sourceId = TERRAIN_SOURCE_ID_DIGEST,
        encoding = TerrainDemEncoding.TERRARIUM,
        contentDigest = "payload-$payload",
        texels = DemTexels(width = 1, height = 1, rgba = byteArrayOf(payload.toByte(), 0, 0, -1)),
    )
}

/**
 * Records every url it is asked for and answers [statusCode]; nothing here needs a decodable body.
 *
 * [ConcurrentRecorder] rather than a plain list, for the reason the label fixture gives: Rentile acquires
 * a DEM neighbourhood as concurrent `Dispatchers.Default` children, so a `MutableList` genuinely loses
 * entries here.
 */
internal class RecordingTerrainTransport(
    private val statusCode: Int = 404,
    var body: ByteArray = ByteArray(0),
) : Transport {
    private val urls = ConcurrentRecorder<String>()

    suspend fun requestedUrls(): List<String> = urls.snapshot()

    override suspend fun execute(request: TransportRequest): TransportResponse {
        urls.record(request.locator.value)
        return TransportResponse(statusCode = statusCode, body = body)
    }
}

private fun cachedTexels(digest: String, tileSizePx: Int = 1): com.rohittp.reng.internal.terrain.DemTexels =
    requireNotNull(
        demTexelsOf(
            width = tileSizePx,
            height = tileSizePx,
            rgba = ByteArray(tileSizePx * tileSizePx * 4),
            tileSizePx = tileSizePx,
            contentDigest = digest,
        ),
    )
