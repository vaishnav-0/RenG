package com.rohittp.reng.internal.planning

import com.rohittp.reng.Backdrop
import com.rohittp.reng.Diagnostic
import com.rohittp.reng.DiagnosticCode
import com.rohittp.reng.DiagnosticSeverity
import com.rohittp.reng.FramePlan
import com.rohittp.reng.OutputPixelSize
import com.rohittp.reng.ProjectionMode
import com.rohittp.reng.PipelineStage
import com.rohittp.reng.RawResourceKey
import com.rohittp.reng.ResourceClass
import com.rohittp.reng.ResourceKey
import com.rohittp.reng.ResourceKind
import com.rohittp.reng.ResourceLimits
import com.rohittp.reng.ResourceLocator
import com.rohittp.reng.RenGErrorCode
import com.rohittp.reng.ShaderPair
import com.rohittp.reng.backdropForCore
import com.rohittp.reng.basemapForCore
import com.rohittp.reng.waterMaskInUse
import com.rohittp.reng.internal.DiagnosticField
import com.rohittp.reng.internal.failure.FailureDescriptor
import com.rohittp.reng.internal.freshListCopy
import com.rohittp.reng.internal.identity.HashedCanonicalBytes
import com.rohittp.reng.internal.identity.ResourceKeyDeriver
import com.rohittp.reng.internal.maximumBytesFor
import com.rohittp.reng.internal.requireUnicodeScalars
import com.rohittp.reng.internal.resource.RentilePrivateKey
import com.rohittp.reng.internal.resource.RentilePrivateKeyResolver
import com.rohittp.reng.internal.shader.ShaderProfileMemo

internal data class FramePlanningRequest(
    val plan: FramePlan,
    val outputPixelSize: OutputPixelSize,
    val basemapStyle: ResourceLocator?,
    val resourceLimits: ResourceLimits,
    val maximumBasemapTileInstances: Int,
    val previousSelectedLod: Int?,
    val additionalBasemapStyles: List<ResourceLocator> = emptyList(),
    val extendGroundPastPoles: Boolean = false,
) {
    val basemapStyleCount: Int = if (basemapStyle == null) 0 else 1 + additionalBasemapStyles.size

    fun basemapStyleAt(index: Int): ResourceLocator? = when {
        index == 0 -> basemapStyle
        index > 0 -> additionalBasemapStyles.getOrNull(index - 1)
        else -> null
    }

    init {
        require(maximumBasemapTileInstances > 0) { "maximumBasemapTileInstances must be positive" }
        require(previousSelectedLod == null || previousSelectedLod in MINIMUM_MERCATOR_LOD..MAXIMUM_MERCATOR_LOD) {
            "previousSelectedLod must be within the Mercator LOD range"
        }
    }
}

internal sealed interface StaticResourceReference {
    val resourceKey: ResourceKey
    val rawKey: RawResourceKey?
    val canonicalIdentity: HashedCanonicalBytes

    data class External(
        val resourceClass: ResourceClass,
        val locator: ResourceLocator,
        val maximumResponseBytes: Long,
        override val resourceKey: ResourceKey,
        override val rawKey: RawResourceKey,
        val privateRentileKey: RentilePrivateKey,
        override val canonicalIdentity: HashedCanonicalBytes,
    ) : StaticResourceReference {
        init {
            require(maximumResponseBytes > 0L) { "maximum response bytes must be positive" }
            require(resourceClass.isStaticDirect) {
                "external references require a static direct resource class"
            }
            require(resourceKey.kind == ResourceKind.EXTERNAL) {
                "external references require an external resource key"
            }
            require(resourceKey.resourceClass == resourceClass && rawKey.resourceClass == resourceClass) {
                "external reference keys must carry the reference resource class"
            }
            require(rawKey.stableId == resourceKey.stableId) {
                "external raw and resource keys must share their stable id"
            }
            require(resourceKey.stableId == canonicalIdentity.digest.lowercaseHex) {
                "external stable id must be its canonical identity digest"
            }
        }
    }

    data class GeometryProgram(
        val shaderPair: ShaderPair,
        override val resourceKey: ResourceKey,
        override val canonicalIdentity: HashedCanonicalBytes,
    ) : StaticResourceReference {
        override val rawKey: RawResourceKey? = null

        init {
            require(resourceKey.kind == ResourceKind.GEOMETRY_PROGRAM) {
                "geometry program references require a geometry program resource key"
            }
            require(resourceKey.stableId == canonicalIdentity.digest.lowercaseHex) {
                "geometry program stable id must be its canonical identity digest"
            }
        }
    }
}

internal class PlannedFrameCore(
    val spatialPlan: FrameSpatialPlan,
    staticResourceTraversal: List<StaticResourceReference>,
) {
    private val staticResourceTraversalSnapshot: List<StaticResourceReference> =
        freshListCopy(staticResourceTraversal)

    init {
        val plannedGeometries = spatialPlan.geometries
        val geometryPrograms =
            staticResourceTraversalSnapshot.filterIsInstance<StaticResourceReference.GeometryProgram>()
        require(geometryPrograms.size == plannedGeometries.size) {
            "geometry program traversal entries and planned geometries must have equal size"
        }
        for (index in geometryPrograms.indices) {
            require(geometryPrograms[index].shaderPair == plannedGeometries[index].shaderPair) {
                "geometry program traversal entries and planned geometries must correspond by index"
            }
        }
        val basemapStyleRoutes = staticResourceTraversalSnapshot.count { reference ->
            reference is StaticResourceReference.External &&
                reference.resourceClass == ResourceClass.BASEMAP_STYLE
        }
        // The primary, ADR 0086's blend target and ADR 0098's water mask.
        require(basemapStyleRoutes <= 3) {
            "at most three basemap styles may be traversed"
        }
        if (basemapStyleRoutes >= 2) {
            val styleKeys = staticResourceTraversalSnapshot.mapNotNull { reference ->
                (reference as? StaticResourceReference.External)
                    ?.takeIf { it.resourceClass == ResourceClass.BASEMAP_STYLE }
                    ?.resourceKey
            }
            require(styleKeys.distinct().size == basemapStyleRoutes) {
                "a basemap style may be traversed at most once"
            }
        }
        require(basemapStyleRoutes == 0 || spatialPlan.tileSelection != null) {
            "a traversed basemap style requires a planned tile selection"
        }
    }

    val staticResourceTraversal: List<StaticResourceReference>
        get() = freshListCopy(staticResourceTraversalSnapshot)

    /**
     * The traversal itself, without [staticResourceTraversal]'s copy, for a reader that only scans it.
     *
     * The snapshot is copied at construction and never written after, so a read-only view of it is as
     * immutable as a copy; `prepareItem` scans it four times per frame and copied the whole traversal
     * each time. The copying getter stays for callers that keep or hand on what they read.
     */
    val staticResourceTraversalView: List<StaticResourceReference>
        get() = staticResourceTraversalSnapshot

    override fun equals(other: Any?): Boolean =
        other is PlannedFrameCore &&
            spatialPlan == other.spatialPlan &&
            staticResourceTraversalSnapshot == other.staticResourceTraversalSnapshot

    override fun hashCode(): Int {
        var result = spatialPlan.hashCode()
        result = 31 * result + staticResourceTraversalSnapshot.hashCode()
        return result
    }
}

internal sealed interface FramePlanningOutcome {
    data class Success(val planned: PlannedFrameCore) : FramePlanningOutcome

    data class Failure(val failure: FailureDescriptor) : FramePlanningOutcome
}

/**
 * The spatial half of planning one frame: camera, LOD, footprint, tile selection and placements, and
 * nothing else. **Pure**: it reads no history and touches no state, which
 * is why `Renderer.readAhead` (ADR 0075) can ask it what tiles a *future* plan will need. Both
 * [FramePlanningCore.plan] and read-ahead call this one function, so the tiles warmed for a frame cannot
 * drift from the tiles `prepare` later selects for it.
 *
 * This is an exhaustive dispatch to two sibling planners rather than one planner taking a mode, because the
 * globe's footprint and tile selection are not the Mercator ones reparameterised -- see
 * `planGlobeSpatial` and `selectGlobeTiles` for what actually differs.
 */
internal fun planSpatial(
    plan: FramePlan,
    outputPixelSize: OutputPixelSize,
    previousSelectedLod: Int?,
    maximumBasemapTileInstances: Int,
    basemapStyleConfigured: Boolean,
    extendGroundPastPoles: Boolean = false,
    // A renderer passes the one it owns, so a consumer's shader text is scanned once rather than on every
    // frame. The memo is of a pure function of an immutable `String`, so it changes no answer and leaves
    // this function as pure as the KDoc above says; the default, a memo of this call alone, is what a
    // caller with no renderer to own one gets.
    shaderProfileMemo: ShaderProfileMemo = ShaderProfileMemo(),
): SpatialOutcome<FrameSpatialPlan> = when (plan.projectionMode) {
    ProjectionMode.GLOBE -> planGlobeSpatial(
        plan,
        outputPixelSize,
        previousSelectedLod,
        maximumBasemapTileInstances,
        basemapStyleConfigured,
        shaderProfileMemo,
    )
    ProjectionMode.MERCATOR -> planMercatorSpatial(
        plan = plan,
        outputPixelSize = outputPixelSize,
        previousSelectedLod = previousSelectedLod,
        maximumBasemapTileInstances = maximumBasemapTileInstances,
        basemapStyleConfigured = basemapStyleConfigured,
        extendGroundPastPoles = extendGroundPastPoles,
        shaderProfileMemo = shaderProfileMemo,
    )
}

internal class FramePlanningCore(
    private val resourceKeyDeriver: ResourceKeyDeriver,
    private val rentilePrivateKeyResolver: RentilePrivateKeyResolver,
    private val shaderProfileMemo: ShaderProfileMemo = ShaderProfileMemo(),
) {
    internal fun plan(request: FramePlanningRequest): FramePlanningOutcome {
        val plan = request.plan
        val selection = plan.basemapForCore()
        if (selection != null && (
                selection.style !in 0 until request.basemapStyleCount ||
                    selection.blend?.toStyle?.let { it !in 0 until request.basemapStyleCount } == true ||
                    selection.waterMask?.style?.let { it !in 0 until request.basemapStyleCount } == true
                )
        ) {
            return FramePlanningOutcome.Failure(
                FailureDescriptor(
                    code = RenGErrorCode.INVALID_VALUE,
                    stage = PipelineStage.FRAME_PLANNING,
                    diagnostic = Diagnostic(
                        code = DiagnosticCode.BASEMAP_STYLE_INDEX_OUT_OF_RANGE,
                        severity = DiagnosticSeverity.ERROR,
                        stage = PipelineStage.FRAME_PLANNING,
                        fieldName = DiagnosticField.FRAME_INDEX.wireName,
                    ),
                ),
            )
        }
        val spatialOutcome = planSpatial(
            plan = plan,
            outputPixelSize = request.outputPixelSize,
            previousSelectedLod = request.previousSelectedLod,
            maximumBasemapTileInstances = request.maximumBasemapTileInstances,
            basemapStyleConfigured = request.basemapStyleCount > 0,
            extendGroundPastPoles = request.extendGroundPastPoles,
            shaderProfileMemo = shaderProfileMemo,
        )
        if (spatialOutcome is SpatialOutcome.Failure) {
            return FramePlanningOutcome.Failure(spatialOutcome.failure)
        }
        val spatialPlan = (spatialOutcome as SpatialOutcome.Success).value

        requireShaderNamesAreUnicodeScalars(plan)

        return FramePlanningOutcome.Success(
            PlannedFrameCore(
                spatialPlan = spatialPlan,
                staticResourceTraversal = staticResourceTraversal(request),
            ),
        )
    }

    private fun staticResourceTraversal(
        request: FramePlanningRequest,
    ): List<StaticResourceReference> {
        val plan = request.plan
        val references = ArrayList<StaticResourceReference>()
        val privateKeysByRoute = HashMap<Pair<ResourceLocator, ResourceClass>, RentilePrivateKey>()

        fun external(locator: ResourceLocator, resourceClass: ResourceClass) {
            val derived = resourceKeyDeriver.external(resourceClass, locator)
            val privateRentileKey = privateKeysByRoute.getOrPut(locator to resourceClass) {
                rentilePrivateKeyResolver.resolve(locator, resourceClass)
            }
            references += StaticResourceReference.External(
                resourceClass = resourceClass,
                locator = locator,
                maximumResponseBytes = request.resourceLimits.maximumBytesFor(resourceClass),
                resourceKey = derived.key,
                rawKey = requireNotNull(derived.rawKey),
                privateRentileKey = privateRentileKey,
                canonicalIdentity = derived.identity,
            )
        }

        val selection = plan.basemapForCore()
        val primaryStyleIndex = selection?.style ?: 0
        // E-labels task 8b: labels come *from* the style, so the style is traversed when either draw
        // switch is set, not when `drawBasemap` alone is. The condition is deliberately the same
        // expression `planMercatorSpatial` gates its tile selection on: [PlannedFrameCore]'s own
        // "a traversed basemap style requires a planned tile selection" invariant fails closed if the
        // two ever drift apart, so widening one without the other is caught rather than shipped.
        if (plan.drawBasemap || plan.drawLabels) {
            request.basemapStyleAt(primaryStyleIndex)?.let { style ->
                external(style, ResourceClass.BASEMAP_STYLE)
            }
        }
        if (plan.drawBasemap) {
            selection?.blend?.let { blend ->
                request.basemapStyleAt(blend.toStyle)?.let { style ->
                    external(style, ResourceClass.BASEMAP_STYLE)
                }
            }
        }
        // ADR 0098: the mask style traverses last, and only for a frame that reads it -- one that draws
        // its basemap and carries a water treatment or a specular term. A mask whose locator is one the
        // frame already traverses is not traversed twice: the renderer finds it by key either way.
        plan.waterMaskInUse()?.let { mask ->
            request.basemapStyleAt(mask.style)?.let { style ->
                val already = references.any { reference ->
                    reference is StaticResourceReference.External &&
                        reference.resourceClass == ResourceClass.BASEMAP_STYLE &&
                        reference.locator == style
                }
                if (!already) external(style, ResourceClass.BASEMAP_STYLE)
            }
        }
        for (sticker in plan.stickersForCore()) {
            external(sticker.image, ResourceClass.STICKER_IMAGE)
            // ADR 0087: a sticker program's textures are consumer data exactly as a Geometry's are,
            // so they traverse under MODEL_TEXTURE in name order. Safe among the sticker images,
            // which RenGRenderer pairs back by position only after filtering to STICKER_IMAGE.
            sticker.shader?.let { shader ->
                for ((_, locator) in shader.textures.entries.sortedBy { it.key }) {
                    external(locator, ResourceClass.MODEL_TEXTURE)
                }
            }
        }
        // ADR 0068. Its own class rather than STICKER_IMAGE: RenGRenderer pairs that class's
        // references with plan.stickers by index, and a backdrop among them is an off-by-one in
        // every sticker's texture.
        when (val backdrop = plan.backdropForCore()) {
            null -> Unit
            is Backdrop.Pattern -> external(backdrop.image, ResourceClass.BACKDROP_IMAGE)
            // ADR 0071. Its textures traverse, its program does not, and the asymmetry is the same
            // by-index trap ADR 0068 avoided one list over: `geometryPrograms` is required to have
            // exactly one entry per planned geometry, so a backdrop's program among them is an
            // off-by-one in every geometry's program. The backdrop compiles its own from the
            // ShaderPair it already carries.
            //
            // MODEL_TEXTURE rather than BACKDROP_IMAGE, because that class is the wrapping
            // GL_REPEAT pattern sampler and these are ordinary clamped consumer textures. Safe to
            // share, unlike the program list: `externalImageReference` re-derives a MODEL_TEXTURE
            // key from the locator rather than reading the traversal back by position.
            is Backdrop.Shader ->
                for ((_, locator) in backdrop.textures.entries.sortedBy { it.key }) {
                    external(locator, ResourceClass.MODEL_TEXTURE)
                }
        }
        for (model in plan.modelsForCore()) {
            external(model.glb, ResourceClass.MODEL_GLB)
            model.texture?.let { texture -> external(texture, ResourceClass.MODEL_TEXTURE) }
        }
        for (geometry in plan.geometriesForCore()) {
            val derived = resourceKeyDeriver.geometryProgram(geometry.shaderPair)
            references += StaticResourceReference.GeometryProgram(
                shaderPair = geometry.shaderPair,
                resourceKey = derived.key,
                canonicalIdentity = derived.identity,
            )
            // Cycle F-1 Task 9b: a Geometry's consumer textures are external, static-direct
            // resources exactly like a sticker's image or a model's texture override, so they must
            // be traversed here too -- otherwise a consumer supplying one gets silence, no fetch and
            // no error. Sorted by name for the same determinism reason RenGRenderer/drawGeometry
            // sort their own texture-unit assignment: a fixed, non-locale-sensitive iteration order
            // (plain String comparison) so the same document always traverses the same way. Reuses
            // ResourceClass.MODEL_TEXTURE rather than adding a new enum entry -- this cycle's ABI is
            // frozen, and a geometry consumer texture is exactly the same kind of resource (a
            // directly-fetched, non-basemap texture payload) MODEL_TEXTURE already names; nothing
            // about isStaticDirect or maximumBytesFor's meaning depends on which drawn thing uses it.
            for ((_, locator) in geometry.textures.entries.sortedBy { it.key }) {
                external(locator, ResourceClass.MODEL_TEXTURE)
            }
        }
        // ADR 0099: a line program's textures are consumer data exactly as a sticker program's are, and
        // traverse the same way -- MODEL_TEXTURE, name order, re-derived by locator rather than read back
        // by position. Its program does not traverse, for the backdrop's reason: `geometryPrograms` is
        // paired with the planned geometries by index.
        for (line in plan.linesForCore()) {
            for ((_, locator) in line.textures.entries.sortedBy { it.key }) {
                external(locator, ResourceClass.MODEL_TEXTURE)
            }
        }
        return references
    }
}

/**
 * Refuses a uniform or texture name that is not a sequence of Unicode scalar values -- an isolated
 * UTF-16 surrogate -- on a sticker program, a geometry or a shader backdrop.
 *
 * Every other string a plan carries is checked where it is constructed (a [ResourceLocator], a
 * [ShaderPair]'s sources, an animation name). These map keys were only ever refused by the Frame
 * Identity encoding, which wrote each one as canonical UTF-8; that encoding is gone (ADR 0090), and
 * this keeps its refusal: the same `IllegalArgumentException` with the same message, at the same point
 * of `plan` -- after spatial planning, before the static resource traversal.
 */
private fun requireShaderNamesAreUnicodeScalars(plan: FramePlan) {
    for (sticker in plan.stickersForCore()) {
        val shader = sticker.shader ?: continue
        requireNamesAreUnicodeScalars(shader.uniforms.keys)
        requireNamesAreUnicodeScalars(shader.textures.keys)
    }
    for (geometry in plan.geometriesForCore()) {
        requireNamesAreUnicodeScalars(geometry.uniforms.keys)
        requireNamesAreUnicodeScalars(geometry.textures.keys)
    }
    for (line in plan.linesForCore()) {
        requireNamesAreUnicodeScalars(line.uniforms.keys)
        requireNamesAreUnicodeScalars(line.textures.keys)
    }
    val backdrop = plan.backdropForCore()
    if (backdrop is Backdrop.Shader) {
        requireNamesAreUnicodeScalars(backdrop.uniforms.keys)
        requireNamesAreUnicodeScalars(backdrop.textures.keys)
    }
}

private fun requireNamesAreUnicodeScalars(names: Set<String>) {
    for (name in names) {
        requireUnicodeScalars(name, CANONICAL_UTF8_FIELD, nonBlank = false)
    }
}

/** The field name the canonical UTF-8 encoder refused these names under, kept so the message is unchanged. */
private const val CANONICAL_UTF8_FIELD: String = "canonical UTF-8 value"

private val ResourceClass.isStaticDirect: Boolean
    get() = when (this) {
        ResourceClass.BASEMAP_STYLE,
        ResourceClass.STICKER_IMAGE,
        ResourceClass.BACKDROP_IMAGE,
        ResourceClass.MODEL_GLB,
        ResourceClass.MODEL_TEXTURE,
        -> true
        ResourceClass.BASEMAP_TILE_JSON,
        ResourceClass.BASEMAP_VECTOR_TILE,
        ResourceClass.BASEMAP_RASTER_TILE,
        ResourceClass.BASEMAP_DEM_TILE,
        ResourceClass.BASEMAP_SPRITE_JSON,
        ResourceClass.BASEMAP_SPRITE_IMAGE,
        ResourceClass.BASEMAP_GEO_JSON,
        ResourceClass.BASEMAP_GLYPH_RANGE,
        -> false
    }

private const val MINIMUM_MERCATOR_LOD: Int = 0
private const val MAXIMUM_MERCATOR_LOD: Int = 22
