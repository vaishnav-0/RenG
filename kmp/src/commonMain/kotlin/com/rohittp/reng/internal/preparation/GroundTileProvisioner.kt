package com.rohittp.reng.internal.preparation

import com.rohittp.reng.PreparedGroundInstance
import com.rohittp.reng.PipelineStage
import com.rohittp.reng.RGBA_BYTES_PER_PIXEL
import com.rohittp.reng.RenGErrorCode
import com.rohittp.reng.RenGException
import com.rohittp.reng.internal.DiagnosticField
import com.rohittp.reng.internal.failureContextDiagnostic
import com.rohittp.reng.internal.renGFailure
import com.rohittp.reng.RenGMetricName
import com.rohittp.reng.RenGRenderPriority
import com.rohittp.reng.RendererConfiguration
import com.rohittp.reng.ResourceAccessMode
import com.rohittp.reng.ResourceKey
import com.rohittp.reng.ResourceLimits
import com.rohittp.reng.internal.basemap.BasemapStyleManifest
import com.rohittp.reng.internal.basemap.tileTimeRoutes
import com.rohittp.reng.internal.cache.BoundedMemo
import com.rohittp.reng.internal.firewall.BasemapEngineHost
import com.rohittp.reng.internal.firewall.BasemapTilePixels
import com.rohittp.reng.internal.firewall.BasemapTilePreparation
import com.rohittp.reng.internal.firewall.BasemapTileRendering
import com.rohittp.reng.internal.firewall.PreparedBasemapTiles
import com.rohittp.reng.internal.firewall.RenderedBasemapTile
import com.rohittp.reng.internal.firewall.WATER_MASK_RENDER_SIZE_PIXELS
import com.rohittp.reng.internal.gl.GlObjectRegistry
import com.rohittp.reng.internal.gl.GroundTileWindow
import com.rohittp.reng.internal.gl.ancestorOf
import com.rohittp.reng.internal.gl.windowWithin
import com.rohittp.reng.internal.identity.ResourceKeyDeriver
import com.rohittp.reng.internal.failure.toException
import com.rohittp.reng.internal.metrics.EngineMetricRecorder
import com.rohittp.reng.internal.planning.BasemapTileInstance
import com.rohittp.reng.internal.planning.CanonicalBasemapTile
import com.rohittp.reng.internal.planning.presentableFailedTiles
import com.rohittp.reng.internal.readahead.RenderedTileCache
import com.rohittp.reng.internal.thread.PlatformLock
import com.rohittp.rentile.PreparedStyle
import kotlin.coroutines.cancellation.CancellationException

/**
 * Provisions a frame's ground tiles during `prepare`: which tiles the engine rasterises and under which
 * budgets (ADRs 0044, 0046, 0052, 0057, 0077), and the frame's ground instances over them.
 */
internal class GroundTileProvisioner(
    private val configuration: RendererConfiguration,
    private val basemapEngineHost: BasemapEngineHost,
    private val glObjectRegistry: GlObjectRegistry,
    private val metricRecorder: EngineMetricRecorder,
    private val rawTileBudget: RawTileBudget,
    /** The read-ahead worker's rendered tiles, or `null` when that cache is disabled (ADR 0077). */
    private val renderedTileCache: RenderedTileCache?,
    /** The budget [applyRasterisationBudget] applies: the configured one unless the consumer replaced it. */
    private val maximumTilesRasterisedPerFrame: () -> Int = {
        configuration.resourceLimits.maximumTilesRasterisedPerFrame
    },
) {
    /**
     * Every tile this `prepareBatch` has already rasterised, or `null` outside one (ADR 0052).
     *
     * ADR 0046's residency filter cannot see inside a batch, because nothing in a batch is drawn and
     * so no texture becomes resident until the consumer draws: without this, every frame
     * re-rasterises every tile the frame before it just rendered.
     *
     * Batch-scoped and nothing wider. A renderer-lifetime memo would be an unbounded store of raw
     * pixels beside the two budgets that already govern them, and outside a batch there is a draw
     * between frames, which is what makes the residency filter sufficient there.
     */
    internal var batchRenderedTiles: MutableMap<ResourceKey, RenderedBasemapTile>? = null

    /**
     * Every water-mask tile this `prepareBatch` has already reduced, or `null` outside one (ADR 0098):
     * [batchRenderedTiles]' memo, for masks, and for its reason -- nothing in a batch is drawn, so no
     * mask becomes resident until the consumer draws.
     */
    internal var batchWaterMaskTiles: MutableMap<ResourceKey, PreparedWaterMaskTile>? = null

    /**
     * Pairs every unwrapped draw [instances] entry with the rendered tile it draws, by deriving RenG's
     * own [BasemapEngineHost.renderedTileKey] for it (ADR 0018) rather than by matching its
     * `(lod, tileY, canonicalX)` triple against [renderedTiles] structurally. The two agree by
     * construction, and that is the point: deriving the key here means the draw path resolves a tile
     * through the same identity the acquisition path named it with, so a divergence between them fails
     * this `check` loudly instead of drawing the wrong ground.
     *
     * The derivation is memoized per **canonical** tile, not performed per instance: the instance
     * overload projects the world copy away, so every copy of one tile derives the identical key, and a
     * frame at the 512-instance budget would otherwise pay 512 SHA-256 hashes for at most a few dozen
     * distinct answers.
     *
     * Returns empty whenever there is no basemap to place: no style configured, or no tile selected.
     *
     * **Rendering nothing is not having no ground.** `renderBasemapTiles` asks the engine only for
     * tiles whose texture is not already resident, so a frame that pans back over ground it has drawn
     * before legitimately renders nothing and still has ground to place; keying this on the rendered
     * list would drop the ground on exactly those frames.
     *
     * **"Already resident" means resident when this frame selected the tile, not resident now.**
     * [residentAtSelection] is the set `renderBasemapTiles` skipped for that reason, and it is accepted
     * here without asking the registry again. Asking again was a race: a skipped tile holds no lease,
     * a draw may overlap preparation by contract (CONTEXT.md), and that draw's byte-budget eviction
     * could delete the texture between selection and this `check`, which would then throw a bare
     * `IllegalStateException` out of `prepare` for a frame that was right at selection. The tile could
     * equally leave after this `check` passed and before the frame's own draw, so the draw is the one
     * place that answers it: `resolveGroundTiles` leases the texture if
     * it is still there, falls back to a resident ancestor, or fails with the typed
     * RESOURCE_UNAVAILABLE at DRAW that a consumer can answer by preparing again. The live registry
     * read stays as a fourth way to pass, for a tile that became resident since selection.
     *
     * The `check` keeps its real job: a key this frame neither rendered, nor saw resident at
     * selection, nor can find now, nor can cover from an ancestor is a key the acquisition path never
     * named -- the divergence between the two derivations this function exists to catch.
     */
    internal fun groundInstances(
        instances: List<BasemapTileInstance>,
        renderedTiles: List<RenderedBasemapTile>,
        residentAtSelection: Set<ResourceKey>,
        styleDigest: String?,
    ): List<PreparedGroundInstance> {
        if (instances.isEmpty() || styleDigest == null) return emptyList()
        val renderedKeys = renderedTiles.mapTo(HashSet()) { it.key }
        return instances.map { instance ->
            val canonical = CanonicalBasemapTile(
                lod = instance.lod,
                tileY = instance.tileY,
                canonicalX = instance.canonicalX,
            )
            // No local memo: the host's own remembrance (ADR 0069) collapses the world copies of one
            // canonical tile and shares the derivations `renderBasemapTiles` made for this frame.
            val key = basemapEngineHost.renderedTileKey(styleDigest, instance)
            // Rendered this frame, on the GPU when this frame selected it (and possibly evicted since
            // by an overlapping draw -- the draw answers that, see the KDoc), on the GPU now, or --
            // since ADR 0057 -- coming from a resident ancestor because this frame's budget declined
            // to rasterise it or, opted into, because it could not be downloaded.
            // All are ways for the draw to have pixels; only naming none of them is a defect.
            check(
                key in renderedKeys ||
                    key in residentAtSelection ||
                    glObjectRegistry.resident(key) != null ||
                    residentAncestorOf(styleDigest, canonical) != null,
            ) {
                "every selected tile instance must name a tile this frame rendered, one already " +
                    "resident, or a resident ancestor"
            }
            PreparedGroundInstance(instance = instance, resourceKey = key)
        }
    }

    /**
     * Declares the tile routes [manifest] says this frame's ground will make the engine ask for, then
     * acquires and draws it. Runs inside the style's own invocation, as [completedStyleManifest] does.
     *
     * Every tile it skips because its texture is already resident is added to [residentAtSelection],
     * which `groundInstances` reads instead of asking the registry a second time; see the comment at
     * the skip for why that second answer cannot be trusted.
     */
    internal suspend fun renderBasemapTiles(
        manifest: BasemapStyleManifest,
        style: PreparedStyle,
        canonicalTiles: List<CanonicalBasemapTile>,
        accessMode: ResourceAccessMode,
        priority: RenGRenderPriority,
        rawReservationSink: (RawTileBudget.Reservation) -> Unit,
        residentAtSelection: MutableSet<ResourceKey>,
        /**
         * Tiles in [canonicalTiles] that only improve the picture (ADR 0094's world source when the
         * frame does not also draw it); one that cannot be prepared is left out instead of failing.
         */
        optionalTiles: Set<CanonicalBasemapTile> = emptySet(),
    ): List<RenderedBasemapTile> {
        // Routes for EVERY visible tile, never only the missing ones. `tileTimeRoutes` expands a
        // `raster-dem` source through `demNeighbourhoodOrSelf`, so terrain's routes come from this
        // same list, and a resident colour texture says nothing about whether the DEM beneath it is
        // acquired, so narrowing this to `missing` would leave terrain unrouted.
        basemapEngineHost.registerRoutes(
            tileTimeRoutes(
                manifest = manifest,
                tiles = canonicalTiles,
                accessMode = accessMode,
                limits = configuration.resourceLimits,
            ),
        )

        // Only tiles that are neither resident on the GPU (ADR 0046) nor already rendered by this
        // batch (ADR 0052) go to the engine. The memo exists because residency cannot see inside a
        // batch, where nothing has been drawn yet.
        //
        // A memo hit is copied into THIS frame's tile list rather than left with the frame that
        // rendered it: a batch fixes no draw order, so a frame pointing at a sibling's texture
        // would answer RESOURCE_UNAVAILABLE for a tile the batch definitely rendered. The shared
        // RenderedBasemapTile is immutable and holds one copy of the pixels.
        //
        // Reading the registry here is the one cross-phase read: preparation touches it, every
        // other touch is under a draw. CONTEXT.md lets a draw overlap GL-free preparation, and a
        // consumer does exactly that -- an exporter prepares frame N+1 on a worker while frame N
        // draws on the GL thread. The read itself is safe, because `GlObjectRegistry` guards every
        // map behind its own PlatformLock. What it answers is not stable: a skipped tile is NOT
        // leased, so the overlapping draw's byte-budget eviction may delete its texture a moment
        // after this read. That is why a skip is recorded in [residentAtSelection] rather than
        // re-asked later in this `prepare`, and why the draw, not preparation, is where a tile gone
        // by then is answered (`resolveGroundTiles`' typed RESOURCE_UNAVAILABLE).
        val memo = batchRenderedTiles
        val alreadyRendered = ArrayList<RenderedBasemapTile>()
        val rememberedRaw = ArrayList<Pair<CanonicalBasemapTile, RenderedBasemapTile>>()
        val missing = ArrayList<CanonicalBasemapTile>(canonicalTiles.size)

        // ADR 0077. Tiles the read-ahead worker has already drawn are taken before anything is
        // rasterised, and enter the frame as raw tiles the batch memo handed back, so they take the same
        // raw-tile reservation and the same fallback when it does not fit. `RELOAD` asked for the bytes to
        // be fetched again, so it neither reads nor keeps what was drawn from the old ones.
        val cache = renderedTileCache
        if (cache != null) {
            if (accessMode == ResourceAccessMode.RELOAD) cache.discardEntries()
        }
        val takeFromCache = if (accessMode == ResourceAccessMode.RELOAD) null else cache
        val cachedKeys = ArrayList<ResourceKey>()
        val cachedHits = ArrayList<RenderedBasemapTile>()

        for (tile in canonicalTiles) {
            val key = basemapEngineHost.renderedTileKey(style, tile)
            if (glObjectRegistry.resident(key) != null) {
                residentAtSelection += key
                continue
            }
            val remembered = memo?.get(key)
            when (remembered?.pixels) {
                is BasemapTilePixels.Raw -> rememberedRaw += tile to remembered
                is BasemapTilePixels.Encoded -> alreadyRendered += remembered
                null -> {
                    val drawnAhead = takeFromCache?.peek(key)
                    if (drawnAhead == null) {
                        missing += tile
                    } else {
                        rememberedRaw += tile to drawnAhead
                        cachedKeys += key
                        cachedHits += drawnAhead
                    }
                }
            }
        }
        // ADR 0057's budget, applied here because here is where the rasterising happens. A tile left
        // out is not dropped: `resolveGroundTiles` draws it from a resident ancestor, and the next
        // `prepare()` selects it again -- it is still not resident -- and rasterises it under that
        // frame's own budget. Refinement rides the consumer's own loop and needs no background work.
        //
        // Only tiles that HAVE a resident ancestor may be deferred. A frame that cannot draw its
        // ground is not an improvement on a frame that is slow, so the budget bounds the work a
        // frame adds and can never make it draw nothing.
        applyRasterisationBudget(missing, style.digest)

        // ADR 0044's raw budget, charged by distinct pixel array (ADR 0052's note of 2026-11-06). This
        // frame takes its own hold on every remembered tile rather than borrowing the frame that rendered
        // it, so the pixels stay counted if that frame closes first; a tile an open frame already holds
        // costs nothing to hold again, and fresh tiles are reserved whole or not at all.
        val rawReservation = rawTileBudget.reserve()
        val rememberedPixels = rememberedRaw.map { (_, tile) -> tile.rawPixels() }
        var keptRemembered: List<Pair<CanonicalBasemapTile, RenderedBasemapTile>> = rememberedRaw
        var renderFreshAsRaw = false
        val freshBytes = checkedRawTileBytes(missing.size)
        if (
            freshBytes != null &&
            (freshBytes > 0L || rememberedPixels.isNotEmpty()) &&
            rawReservation.tryHold(rememberedPixels, freshBytes)
        ) {
            renderFreshAsRaw = freshBytes > 0L
        } else if (!rawReservation.tryHold(rememberedPixels, freshBytes = 0L)) {
            // Only a remembered tile no open frame holds can cost anything, so a batch memo hit does not
            // reach here: the frame that rendered or took it belongs to this same unfinished batch and is
            // open, unless renderer close has already closed it. What does is a tile the read-ahead worker
            // drew (ADR 0077), which nothing holds yet;
            // the ones that do not fit are rasterised again by this frame, as that ADR always said, while
            // whatever is already held stays shared.
            val unheld = rawReservation.holdAlreadyHeld(rememberedPixels).toHashSet()
            keptRemembered = rememberedRaw.filter { (_, tile) -> tile.rawPixels() !in unheld }
            missing += rememberedRaw.filter { (_, tile) -> tile.rawPixels() in unheld }.map { it.first }
            applyRasterisationBudget(missing, style.digest)
            val retriedBytes = checkedRawTileBytes(missing.size)
            if (retriedBytes != null && retriedBytes > 0L) {
                renderFreshAsRaw = rawReservation.tryHold(emptyList(), retriedBytes)
            }
        }
        // A reservation that holds nothing is not handed to the frame, exactly as none was taken before.
        val holdsRawPixels = rawReservation.bytes > 0L
        if (holdsRawPixels) rawReservationSink(rawReservation) else rawReservation.release()
        alreadyRendered += keptRemembered.map { it.second }
        if (takeFromCache != null && cachedKeys.isNotEmpty()) {
            // A tile leaves the cache as it enters the frame (or, when the reservation did not fit, as it
            // is redrawn): the frame holds it now, and a copy left behind would be the unbounded store of
            // pixels ADR 0052 refused. Counted as a hit only when the frame actually took it.
            cachedKeys.forEach(takeFromCache::remove)
            val taken = cachedHits.filter { hit -> keptRemembered.any { (_, kept) -> kept === hit } }
            if (taken.isNotEmpty()) {
                metricRecorder.record(RenGMetricName.RENDERED_TILE_CACHE_HITS, taken.size.toLong())
                if (memo != null) taken.forEach { memo[it.key] = it }
            }
        }
        if (missing.isEmpty()) return alreadyRendered
        // The batch owns engine-side resources and is closed as soon as the pixels are in hand: nothing
        // downstream of here reads it, because rendering is where a PreparedBatch's whole purpose ends.
        // `missing`, not `canonicalTiles`, on both halves: ADR 0044's raw budget is charged for the
        // tiles this frame actually rasterises rather than every tile it draws, which is where that
        // budget belongs now that a resident tile is never asked for (ADR 0046).
        val tilesAskedFor = missing.size
        val preparedFresh = prepareFreshTiles(style = style, missing = missing, optionalTiles = optionalTiles)
        if (missing.size != tilesAskedFor) {
            // ADR 0057's failed tiles left `missing`, and the reservation above was taken for them too.
            // ADR 0044 holds a frame's reservation to exactly the raw pixels it carries (the frame's own
            // `init` enforces it), so give the difference back now, before anything is rendered. The
            // same arithmetic that sized it: the remembered tiles the frame holds, plus the tiles still to
            // rasterise if they are rendered raw. Zero is a legal reservation.
            if (holdsRawPixels) {
                rawReservation.shrinkTo(
                    rawReservation.heldBytes +
                        (if (renderFreshAsRaw) checkNotNull(checkedRawTileBytes(missing.size)) else 0L),
                )
            }
        }
        if (preparedFresh == null) return alreadyRendered
        val renderOutcome = preparedFresh.use { prepared ->
            // The external renderer's contract is raw RGBA, so it cannot take the encoded fallback
            // used when this budget is full. Refuse before asking a worker for bytes RenG is not
            // allowed to retain, rather than silently holding them outside the configured ceiling.
            if (prepared.offloaded != null && !renderFreshAsRaw) {
                throw rawTileBudgetRefusal(missing.size)
            }
            val renderPriority = if (cache != null) RenGRenderPriority.URGENT else priority
            if (configuration.presentFailedTilesProvisionally && prepared.offloaded != null) {
                basemapEngineHost.renderTilesReportingUnavailableColour(
                    prepared,
                    asRawPixels = true,
                    priority = renderPriority,
                )
            } else {
                BasemapTileRendering.Rendered(
                    basemapEngineHost.renderTiles(
                        prepared,
                        asRawPixels = renderFreshAsRaw,
                        // The foreground goes first (ADR 0077): with a read-ahead worker drawing at
                        // NORMAL in the same gate, the frame being prepared must never wait for it.
                        priority = renderPriority,
                    ),
                )
            }
        }
        val freshlyRendered = when (renderOutcome) {
            is BasemapTileRendering.Rendered -> renderOutcome.tiles
            is BasemapTileRendering.ColourUnavailable -> {
                val presentable = presentableFailedTiles(
                    failed = renderOutcome.tiles,
                    requested = missing,
                    hasResidentAncestor = { tile -> residentAncestorOf(style.digest, tile) != null },
                ) ?: throw renderOutcome.failure
                missing.removeAll(presentable)
                if (holdsRawPixels) {
                    rawReservation.shrinkTo(
                        rawReservation.heldBytes + checkNotNull(checkedRawTileBytes(renderOutcome.rendered.size)),
                    )
                }
                metricRecorder.record(RenGMetricName.TILES_PRESENTED_AFTER_FAILURE, presentable.size.toLong())
                renderOutcome.rendered
            }
        }
        // Held from here by array, so a later frame of the batch that remembers one of them holds it
        // for nothing rather than being charged for it a second time.
        if (renderFreshAsRaw) {
            rawReservation.bindFresh(freshlyRendered.mapNotNull { (it.pixels as? BasemapTilePixels.Raw)?.rgba })
        }
        if (memo != null) freshlyRendered.forEach { memo[it.key] = it }
        return if (alreadyRendered.isEmpty()) freshlyRendered else alreadyRendered + freshlyRendered
    }

    /**
     * Acquires [missing] for rasterising, or answers `null` when nothing is left to rasterise.
     *
     * With [RendererConfiguration.presentFailedTilesProvisionally] off this is exactly
     * [BasemapEngineHost.prepareTiles], and fails exactly as it does. On, it is ADR 0057's "A tile that
     * could not be downloaded": a preparation whose only failure is colour tiles the engine could not
     * acquire drops those of them that have a resident ancestor from [missing] and asks for the rest once
     * more, and `resolveGroundTiles` then draws the dropped ones from their ancestors through the same
     * `colourWindow` a budget-deferred tile uses, reporting `GROUND_PRESENTED_PROVISIONALLY` the same way.
     *
     * **Why this exists.** Without it a tile that cannot download freezes every view that needs it,
     * though a coarser tile over it is resident on the GPU (ADR 0057 records the case).
     *
     * **All-or-nothing, deliberately.** If any tile the failure names has no resident ancestor, the
     * original failure is rethrown unchanged rather than the presentable ones being dropped and the
     * frame failing on the next request instead: the frame fails either way, and failing with the
     * failure it fails with today keeps the consumer's error handling exactly as it is. A frame that
     * cannot draw its ground is not an improvement on one that fails.
     *
     * [optionalTiles] are the one exception: ADR 0094's LOD-zero world texture, when the frame does not
     * also draw it, only improves cap smudging, so its failure is presentable even when provisional
     * ground is otherwise disabled.
     * It is removed before the retry and does not increment the presented-after-failure metric.
     *
     * **Once, deliberately.** The second request is [BasemapEngineHost.prepareTiles] itself, and whatever
     * it throws is the frame's failure. It costs no network for the tiles that succeeded the first
     * time: this invocation's firewall registry latched their responses and answers the engine's second
     * request from them. Nor does a failed route get a second attempt within the frame, because the tile
     * it belonged to is no longer asked for. The next `prepare` asks for it again: the tile is still not
     * resident, so refinement is ADR 0057's ordinary one and needs nothing here.
     *
     * The raw-tile reservation the caller took covered the tiles this leaves out, so the caller shrinks it
     * as soon as this returns with [missing] smaller: a frame's reservation must cover exactly the raw
     * pixels it carries (ADR 0044), and `RenGPreparedFrame`'s `init` refuses a frame for which it does not.
     */
    private suspend fun prepareFreshTiles(
        style: PreparedStyle,
        missing: MutableList<CanonicalBasemapTile>,
        optionalTiles: Set<CanonicalBasemapTile>,
    ): PreparedBasemapTiles? {
        val hasOptionalTile = missing.any { tile -> tile in optionalTiles }
        if (!configuration.presentFailedTilesProvisionally && !hasOptionalTile) {
            return basemapEngineHost.prepareTiles(style, missing)
        }
        val outcome = basemapEngineHost.prepareTilesReportingUnavailableColour(style, missing)
        val unavailable = when (outcome) {
            is BasemapTilePreparation.Prepared -> return outcome.tiles
            is BasemapTilePreparation.ColourUnavailable -> outcome
        }
        val presentable = presentableFailedTiles(
            failed = unavailable.tiles,
            requested = missing,
            hasResidentAncestor = { tile ->
                tile in optionalTiles ||
                    (configuration.presentFailedTilesProvisionally && residentAncestorOf(style.digest, tile) != null)
            },
        ) ?: throw unavailable.failure
        missing.removeAll(presentable)
        val retried = if (missing.isEmpty()) null else basemapEngineHost.prepareTiles(style, missing)
        // Counted only once the frame is going to prepare: a frame that failed on the second request
        // presents nothing, and a counter that said otherwise would be counting attempts, not frames.
        metricRecorder.record(
            RenGMetricName.TILES_PRESENTED_AFTER_FAILURE,
            presentable.count { tile -> tile !in optionalTiles }.toLong(),
        )
        return retried
    }

    /**
     * The nearest ancestor of [tile] whose rendered texture is already resident, with the window
     * [tile] occupies inside it — or `null` when no ancestor is resident (ADR 0057).
     *
     * Searched from the nearest upward, so a frame presents the sharpest ground it has rather than
     * the first it finds. The search stops at the root: there is no tile above LOD 0.
     *
     * Nothing here fetches, renders or guesses. A tile with no resident ancestor is rasterised
     * exactly as it always was.
     */
    internal fun residentAncestorOf(
        styleDigest: String,
        tile: CanonicalBasemapTile,
    ): Pair<ResourceKey, GroundTileWindow>? {
        for (levels in 1..tile.lod) {
            val ancestor = ancestorOf(tile, levels) ?: return null
            val key = basemapEngineHost.renderedTileKey(styleDigest, ancestor)
            if (glObjectRegistry.resident(key) != null) return key to windowWithin(tile, levels)
        }
        return null
    }

    /**
     * Rasterises and reduces the water-mask tiles [canonicalTiles] need under [style] at [resolution]
     * texels a side (ADR 0098), skipping every tile whose mask is already resident or already reduced
     * by this batch. Runs inside the mask style's own invocation, as [renderBasemapTiles] does.
     *
     * **Never fails the frame for a tile.** The mask is styling: a tile whose mask cannot be
     * rasterised -- its source tile failed to download, or the engine refused the batch -- is simply
     * left out, the draw finds neither it nor a resident ancestor's mask, draws the tile as dry land and
     * reports `WATER_MASK_INCOMPLETE`. Only cancellation propagates.
     *
     * **No raw-tile reservation.** Each tile is rendered raw at [WATER_MASK_RENDER_SIZE_PIXELS] and
     * reduced to [resolution] squared bytes before the next is kept, so the frame holds one byte per
     * mask texel, which its CPU reservation is charged for with the rest of its tiles. The transient
     * raw batch is bounded by `maximumTilesRasterisedPerFrame` exactly as a basemap batch is.
     */
    internal suspend fun renderWaterMaskTiles(
        manifest: BasemapStyleManifest,
        style: PreparedStyle,
        canonicalTiles: List<CanonicalBasemapTile>,
        resolution: Int,
        accessMode: ResourceAccessMode,
        priority: RenGRenderPriority,
        residentAtSelection: MutableSet<ResourceKey>,
    ): List<PreparedWaterMaskTile> {
        basemapEngineHost.registerRoutes(
            tileTimeRoutes(
                manifest = manifest,
                tiles = canonicalTiles,
                accessMode = accessMode,
                limits = configuration.resourceLimits,
            ),
        )
        val memo = batchWaterMaskTiles
        val kept = ArrayList<PreparedWaterMaskTile>()
        val missing = ArrayList<CanonicalBasemapTile>(canonicalTiles.size)
        for (tile in canonicalTiles) {
            val key = waterMaskKey(style.digest, tile, resolution)
            if (glObjectRegistry.resident(key) != null) {
                residentAtSelection += key
                continue
            }
            val remembered = memo?.get(key)
            if (remembered != null) kept += remembered else missing += tile
        }
        // ADR 0057's budget, for masks: a tile left out with a resident ancestor mask is drawn
        // through that ancestor's mask and rasterised by a later frame.
        val budget = maximumTilesRasterisedPerFrame()
        if (missing.size > budget) {
            val deferred = missing.drop(budget).filter { tile ->
                residentWaterMaskAncestorOf(style.digest, tile, resolution) != null
            }
            if (deferred.isNotEmpty()) missing.removeAll(deferred.toSet())
        }
        if (missing.isEmpty()) return kept
        val prepared = try {
            prepareWaterMaskBatch(style, missing)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: RenGException) {
            // A mask that cannot be prepared is dry land, never a failed frame (ADR 0098).
            null
        } ?: return kept
        val rendered = try {
            prepared.use { batch ->
                // The reporting form, so an external renderer's one failed mask leaves its siblings drawn.
                val outcome = basemapEngineHost.renderTilesReportingUnavailableColour(
                    batch,
                    asRawPixels = true,
                    priority = if (renderedTileCache != null) RenGRenderPriority.URGENT else priority,
                )
                when (outcome) {
                    is BasemapTileRendering.Rendered -> outcome.tiles
                    is BasemapTileRendering.ColourUnavailable -> outcome.rendered
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: RenGException) {
            return kept
        }
        for (tile in rendered) {
            val raw = tile.pixels as? BasemapTilePixels.Raw ?: continue
            val reduced = PreparedWaterMaskTile(
                key = waterMaskKey(style.digest, tile.tile, resolution),
                tile = tile.tile,
                side = resolution,
                mask = reduceToWaterMask(raw.rgba, raw.widthPx, raw.heightPx, resolution),
            )
            kept += reduced
            memo?.set(reduced.key, reduced)
        }
        return kept
    }

    /**
     * [prepareFreshTiles]' tolerant path, always on for a mask: tiles whose colour sources could not be
     * acquired are dropped and the rest asked for once more; anything else throws, and the caller
     * treats that as no mask.
     */
    private suspend fun prepareWaterMaskBatch(
        style: PreparedStyle,
        missing: MutableList<CanonicalBasemapTile>,
    ): PreparedBasemapTiles? {
        val outcome = basemapEngineHost.prepareTilesReportingUnavailableColour(
            style,
            missing,
            outputSizePixels = WATER_MASK_RENDER_SIZE_PIXELS,
        )
        val unavailable = when (outcome) {
            is BasemapTilePreparation.Prepared -> return outcome.tiles
            is BasemapTilePreparation.ColourUnavailable -> outcome
        }
        missing.removeAll(unavailable.tiles)
        if (missing.isEmpty()) return null
        return basemapEngineHost.prepareTiles(style, missing, outputSizePixels = WATER_MASK_RENDER_SIZE_PIXELS)
    }

    /**
     * RenG's identity for [tile]'s ADR 0098 mask under [styleDigest] at [resolution], derived once and
     * remembered: prepare and draw both ask for every visible tile's mask key every frame, which is ADR
     * 0069's reason for remembering basemap tile keys. Guarded because a draw may overlap preparation.
     */
    internal fun waterMaskKey(styleDigest: String, tile: CanonicalBasemapTile, resolution: Int): ResourceKey {
        val identity = WaterMaskKeyIdentity(styleDigest, tile, resolution)
        waterMaskKeysLock.withLock { waterMaskKeys.get(identity) }?.let { return it }
        val derived = ResourceKeyDeriver().waterMaskTile(styleDigest, tile, resolution).key
        return waterMaskKeysLock.withLock { waterMaskKeys.putIfAbsent(identity, derived) }
    }

    private data class WaterMaskKeyIdentity(val styleDigest: String, val tile: CanonicalBasemapTile, val resolution: Int)

    private val waterMaskKeys = BoundedMemo<WaterMaskKeyIdentity, ResourceKey>(MAXIMUM_REMEMBERED_WATER_MASK_KEYS)
    private val waterMaskKeysLock = PlatformLock()

    /**
     * [residentAncestorOf] for water masks: the nearest ancestor whose mask is resident, with the window
     * [tile] occupies in it, or `null`. What a tile whose own mask is not resident is drawn through.
     */
    internal fun residentWaterMaskAncestorOf(
        styleDigest: String,
        tile: CanonicalBasemapTile,
        resolution: Int,
    ): Pair<ResourceKey, GroundTileWindow>? {
        for (levels in 1..tile.lod) {
            val ancestor = ancestorOf(tile, levels) ?: return null
            val key = waterMaskKey(styleDigest, ancestor, resolution)
            if (glObjectRegistry.resident(key) != null) return key to windowWithin(tile, levels)
        }
        return null
    }

    /** The registry identity used for [tile] after this provisioner's style-specific render. */
    internal fun renderedTextureKey(styleDigest: String, tile: CanonicalBasemapTile): ResourceKey =
        basemapEngineHost.renderedTileKey(styleDigest, tile)

    /** Actual side of every square texture produced by the configured basemap renderer. */
    internal val renderedTextureSidePixels: Int
        get() = basemapEngineHost.tileOutputSizePixels

    /**
     * Whether [tileCount] tiles of raw pixels still fit under
     * [ResourceLimits.maximumInFlightRawBasemapTileBytes], counting what open Prepared Frames already
     * hold (ADR 0044).
     *
     * The estimate is exact rather than a guess: Rentile renders square tiles at the configured
     * output size, so a tile is `size * size * 4` bytes and the whole batch is that times its tile
     * count, all of it known before the render call. Answering `false` costs the frame an encode and
     * a decode -- the behaviour of every release before ADR 0044 -- and never fails it.
     */
    /**
     * The refusal for fresh tiles that do not fit ADR 0044's raw budget when an external renderer
     * supplies them (it can only return raw RGBA, so the encoded fallback does not exist). Raised at
     * [PipelineStage.FRAME_PREPARATION] with the byte figures, the shape the failure allowlist admits
     * for a preparation limit: the former `RESOURCE_LOOKUP` pair is not allowlisted, so its validator
     * threw a bare `IllegalArgumentException` instead, which consumers read as a broken renderer and
     * rebuilt the context for (2026-12-25, web preview, 3 of 6 plays).
     */
    private fun rawTileBudgetRefusal(freshTileCount: Int): RenGException {
        val limit = configuration.resourceLimits.maximumInFlightRawBasemapTileBytes
        val fresh = checkedRawTileBytes(freshTileCount) ?: Long.MAX_VALUE
        val outstanding = rawTileBudget.outstandingBytes()
        val requested = if (fresh > Long.MAX_VALUE - outstanding) Long.MAX_VALUE else outstanding + fresh
        return renGFailure(
            RenGErrorCode.RESOURCE_LIMIT_EXCEEDED,
            PipelineStage.FRAME_PREPARATION,
            failureContextDiagnostic(
                stage = PipelineStage.FRAME_PREPARATION,
                fieldName = DiagnosticField.PREPARED_FRAME_CPU_BYTES,
                limit = limit,
                actual = maxOf(requested, if (limit == Long.MAX_VALUE) limit else limit + 1),
            ),
        )
    }

    internal fun checkedRawTileBytes(tileCount: Int): Long? {
        if (tileCount < 0) return null
        val side = basemapEngineHost.tileOutputSizePixels.toLong()
        if (side < 0L || side > Long.MAX_VALUE / side.coerceAtLeast(1L)) return null
        val pixels = side * side
        if (pixels > Long.MAX_VALUE / RGBA_BYTES_PER_PIXEL) return null
        val perTile = pixels * RGBA_BYTES_PER_PIXEL
        return if (tileCount.toLong() > Long.MAX_VALUE / perTile.coerceAtLeast(1L)) {
            null
        } else {
            perTile * tileCount.toLong()
        }
    }

    private fun applyRasterisationBudget(
        missing: MutableList<CanonicalBasemapTile>,
        styleDigest: String,
    ) {
        val budget = maximumTilesRasterisedPerFrame()
        if (missing.size <= budget) return
        val deferred = missing.drop(budget).filter { tile -> residentAncestorOf(styleDigest, tile) != null }
        if (deferred.isNotEmpty()) missing.removeAll(deferred.toSet())
    }
}

/** A remembered raw tile's pixel array: the batch memo and the read-ahead cache remember only raw tiles here. */
private fun RenderedBasemapTile.rawPixels(): ByteArray = (pixels as BasemapTilePixels.Raw).rgba

/**
 * One ground tile's ADR 0098 water mask, reduced and ready to upload: [side] squared bytes, row zero
 * at the tile's north edge as every rendered tile has it, `0` dry and `255` water.
 */
internal class PreparedWaterMaskTile(
    val key: ResourceKey,
    val tile: CanonicalBasemapTile,
    val side: Int,
    val mask: ByteArray,
) {
    init {
        require(side > 0 && mask.size == side * side) { "a water mask carries side squared bytes" }
    }
}

/**
 * Reduces one rendered, premultiplied RGBA tile of [width] by [height] to a [side]-square mask: each
 * texel's value is the brightest of its red, green and blue -- so white water on black or on a
 * transparent background reads `255` -- box-averaged over the whole block of rendered pixels the mask
 * texel covers, rounded to nearest. A coastline's antialiased coverage therefore survives the
 * reduction as an intermediate value rather than being thresholded away.
 */
internal fun reduceToWaterMask(rgba: ByteArray, width: Int, height: Int, side: Int): ByteArray {
    require(width > 0 && height > 0 && rgba.size == width * height * 4) { "a rendered tile is width x height RGBA" }
    require(side > 0 && width % side == 0 && height % side == 0) { "a mask side divides the rendered tile" }
    val blockX = width / side
    val blockY = height / side
    val count = blockX * blockY
    val mask = ByteArray(side * side)
    for (maskRow in 0 until side) {
        for (maskColumn in 0 until side) {
            var sum = 0
            for (y in maskRow * blockY until (maskRow + 1) * blockY) {
                var offset = (y * width + maskColumn * blockX) * 4
                repeat(blockX) {
                    val red = rgba[offset].toInt() and 0xff
                    val green = rgba[offset + 1].toInt() and 0xff
                    val blue = rgba[offset + 2].toInt() and 0xff
                    sum += maxOf(red, green, blue)
                    offset += 4
                }
            }
            mask[maskRow * side + maskColumn] = ((sum + count / 2) / count).toByte()
        }
    }
    return mask
}

/** How many ADR 0098 mask keys [GroundTileProvisioner.waterMaskKey] remembers: several frames' worth. */
private const val MAXIMUM_REMEMBERED_WATER_MASK_KEYS: Int = 4096

/**
 * What one prepared frame carries for its ADR 0098 water mask: present exactly when the frame reads a
 * mask ([com.rohittp.reng.waterMaskInUse]), even when none of it could be rasterised.
 *
 * [styleDigest] is the compiled mask style's, or `null` when the style itself was unavailable -- then
 * every tile draws as dry land. [tiles] are the masks this frame reduced; a tile whose mask was
 * already resident at selection is not among them, exactly as a resident basemap tile is not among a
 * frame's rendered tiles. [treatment] is the frame's own `FramePlan.water`.
 */
internal class PreparedWaterMask(
    val styleDigest: String?,
    val resolution: Int,
    tiles: List<PreparedWaterMaskTile>,
    val treatment: com.rohittp.reng.WaterTreatment?,
) {
    val tiles: List<PreparedWaterMaskTile> = ArrayList(tiles)

    /** The CPU bytes the reduced masks hold, charged to the frame's reservation. */
    val cpuBytes: Long get() = tiles.sumOf { it.mask.size.toLong() }
}
