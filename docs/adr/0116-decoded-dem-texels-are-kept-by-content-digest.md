# Decoded DEM texels are kept by content digest

Each frame acquires the visible DEM tiles and their one-tile perimeter ring. Re-decoding those tiles and
copying their RGBA arrays consumed roughly half of terrain preparation CPU. The additional RenG copy in
`DecodedImage.freshCopy` alone accounted for 7.5% of a phone's GL thread.

## Decision

**Each renderer's `TerrainAcquisition` holds a byte-capped LRU of `contentDigest -> DemTexels`.** The default
capacity is `48L * 1024 * 1024` bytes. A 512px RGBA tile occupies `512 * 512 * 4 = 1,048,576` bytes, or 1 MiB;
48 MiB therefore holds 48 such tiles. A phone frame's visible set plus ring is approximately 30–40 tiles,
leaving room for nearby content while bounding retained decoded memory. Actual dimensions determine each
entry's charge. Frame results and snapshots can keep evicted entries alive until their frame finishes.

**Rentile verifies content on every frame; RenG holds decoded texels.** The firewall calls
`acquireTerrainTileContent` with the digests of a strong snapshot taken under a coroutine mutex. Rentile
still reads each resource and SHA-256-verifies its stored bytes. Only a digest it has already validated
and RenG says it holds may omit the decode and texel copy. New bytes produce a new digest even at the
same URL. `RELOAD` needs no RenG exception: the engine re-fetches, and the resulting digest decides.

Null texels resolve through that snapshot, which remains valid if another acquisition evicts entries
while the engine runs. Successful uses update recency and evict eldest entries under the mutex. The
mutex never spans engine acquisition. An unexpectedly missing held digest is an absent tile. Results
still match by `requestedTile`, and fresh and held images pass the same source `tileSizePx` check.
Acquisition failures still degrade to flat ground under ADR 0041; cancellation still propagates.

**Fresh texels transfer ownership without copying.** Rentile's non-null `DemTileContent.texels` array
belongs outright to its caller; Rentile neither shares nor retains it. RenG passes it through the explicit
`demTexelsOf(takeOwnership = true)` path to `DecodedImage.takeOwnership`. The default path still copies
arrays supplied by callers that retain them. Encoded channels, row order and alpha remain unchanged.

## Budget

The cache is bounded by `RendererConfiguration.maximumDecodedDemBytes` (default 48 MiB), so hosts can fit
it to their available heap alongside their other CPU budgets. An Android export with a 512 MiB Java heap
limit ran out of memory while this cache held its full 48 MiB unaccounted for by the host.

## Considered

- **Cache by style digest and tile id, and stop asking the engine.** The `proto/dem-memo-unsafe` prototype
  did this and failed 14 cases across the terrain-frame and ground-anchor readback suites
  (`MacosGlConformanceTest.theTerrainFrameReadbackSuitePassesOnBothAppleRasterisers` and
  `theGroundAnchorReadbackSuitePassesOnBothAppleRasterisers`). Stored bytes can change under the same URL
  and tile id. Only verified content identity can preserve the current heights.
- **Include style, tile id or encoding in the decoded key.** The texels are raw encoded RGBA channels.
  Equal content digests identify the same bytes regardless of those metadata; encoding and source/request
  coordinates remain on each `AcquiredDemTile`, where sampling needs them.
- **Retain decoded arrays in Rentile as well.** RenG needs their lifetime across frames for terrain
  sampling and upload. RenG owns the memory budget and the arrays; Rentile owns resource reads, digest
  verification and validation. Retaining another decoded copy would duplicate that responsibility.

## Tested

`TerrainContentReuseTest` (`cglTest`, through the real engine's decoder and a store that persists, as an
app's does) checks repeated acquisition shares the same `DemTexels` and encoded heights, then changes the
served bytes at the same tile within one acquisition instance and checks a `RELOAD` frame sees the new
digest and heights. A store that forgets its writes turns every frame into a fetch, and a fetch always
decodes, so the readback suites, whose stores forget, exercise the fresh path on every frame.
`TerrainAcquisitionTest` checks LRU recall and eviction, pixel-based byte charging,
zero capacity, strong snapshots after eviction, held-image size checks, absent held content, metadata
independent of shared texels, and ownership adoption versus the default copying path.

The full JVM and macOS native suites, including the terrain-frame and ground-anchor readbacks, remain
the acceptance gate. What still costs per frame is the store read and SHA-256 verification for each tile;
held content avoids decoding and the decoded-buffer copies, not acquisition or content verification.
