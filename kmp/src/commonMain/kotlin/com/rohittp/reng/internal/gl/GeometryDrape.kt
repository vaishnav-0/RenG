package com.rohittp.reng.internal.gl

import com.rohittp.reng.ResourceKey
import com.rohittp.reng.PipelineStage
import com.rohittp.reng.RenGErrorCode
import com.rohittp.reng.ShaderPair
import com.rohittp.reng.internal.identity.ResourceKeyDeriver
import com.rohittp.reng.internal.math.DoubleMatrix4
import com.rohittp.reng.internal.math.DoubleVector3
import com.rohittp.reng.internal.planning.SpatialOutcome
import com.rohittp.reng.internal.planning.resolveGeometry
import com.rohittp.reng.internal.projection.ResolvedFrameCamera
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.projection.ResolvedMercatorCamera
import com.rohittp.reng.internal.projection.WORLD_CIRCUMFERENCE_METRES
import com.rohittp.reng.internal.projection.globeMetresToLogicalPixels
import com.rohittp.reng.internal.shader.scanShaderProfile
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin

/** A height-free, tile-local lattice: gx, gy, u, v, with the ground's SW–NE fold. */
internal class DrapeMesh(
    val vertices: FloatArray,
    val triangleIndices: ShortArray,
) {
    val nodeCount: Int get() = vertices.size / 4
}

/**
 * Clips in unwrapped Mercator coordinates. A tile across +180 degrees has x == 2^lod, rather
 * than x == 0; its DEM is still the wrapped tile's DEM. No camera or elevation enters this mesh.
 * Null also declines a lattice too large for an unsigned short, so its caller can use the CPU path.
 */
internal fun drapeMesh(
    bounds: GeometryMercatorBounds,
    lod: Int,
    unwrappedX: Long,
    tileY: Int,
    cellsPerTileSide: Int,
): DrapeMesh? {
    require(lod in 0..30)
    require(cellsPerTileSide >= 1)
    val dimension = (1L shl lod).toDouble()
    val tileWest = unwrappedX.toDouble() / dimension
    val tileNorth = tileY.toDouble() / dimension
    val west = maxOf(bounds.westX, tileWest)
    val east = minOf(bounds.eastX, (unwrappedX.toDouble() + 1.0) / dimension)
    val north = maxOf(bounds.northY, tileNorth)
    val south = minOf(bounds.southY, (tileY.toDouble() + 1.0) / dimension)
    if (west >= east || north >= south) return null

    fun axis(start: Double, end: Double, tileStart: Double): DoubleArray {
        val first = (start - tileStart) * dimension
        val last = (end - tileStart) * dimension
        val interior = (1 until cellsPerTileSide).filter {
            val grid = it.toDouble() / cellsPerTileSide
            grid > first && grid < last
        }
        return DoubleArray(interior.size + 2) { index ->
            when (index) {
                0 -> first
                interior.size + 1 -> last
                else -> interior[index - 1].toDouble() / cellsPerTileSide
            }
        }
    }
    val xs = axis(west, east, tileWest)
    val ys = axis(north, south, tileNorth)
    if (xs.size.toLong() * ys.size > 65_536L) return null
    val vertices = FloatArray(xs.size * ys.size * 4)
    for (row in ys.indices) {
        for (column in xs.indices) {
            val offset = (row * xs.size + column) * 4
            // Retain the clipped endpoints themselves: this guarantees exact 0/1 UV at the
            // geometry's own corners even when tileStart + grid / dimension rounds by one ULP.
            val x = when (column) {
                0 -> west
                xs.lastIndex -> east
                else -> tileWest + xs[column] / dimension
            }
            val y = when (row) {
                0 -> north
                ys.lastIndex -> south
                else -> tileNorth + ys[row] / dimension
            }
            vertices[offset] = xs[column].toFloat()
            vertices[offset + 1] = ys[row].toFloat()
            vertices[offset + 2] = ((x - bounds.westX) / (bounds.eastX - bounds.westX)).toFloat()
            vertices[offset + 3] = ((y - bounds.northY) / (bounds.southY - bounds.northY)).toFloat()
        }
    }
    val indices = ShortArray((xs.size - 1) * (ys.size - 1) * 6)
    var offset = 0
    for (row in 0 until ys.lastIndex) {
        for (column in 0 until xs.lastIndex) {
            val nw = row * xs.size + column
            val ne = nw + 1
            val sw = nw + xs.size
            val se = sw + 1
            indices[offset++] = nw.toShort()
            indices[offset++] = sw.toShort()
            indices[offset++] = ne.toShort()
            indices[offset++] = ne.toShort()
            indices[offset++] = sw.toShort()
            indices[offset++] = se.toShort()
        }
    }
    return DrapeMesh(vertices = vertices, triangleIndices = indices)
}

private val DRAPE_COMMON_SOURCE: String = """
    precision highp float;
    layout(location = 0) in vec2 rengDrapeGrid;
    layout(location = 1) in vec2 rengDrapeUv;
    out vec3 rengDrapedPosition;
    out vec2 rengDrapedUv;
    uniform float rengDrapeCells;
    uniform int rengDrapeHasDem;
    uniform vec2 rengDrapeAltitudes;
""".trimIndent() + "\n" + GROUND_ELEVATION_SOURCE + """
    float rengDrapeSurfaceMetres() {
        if (rengDrapeHasDem == 0) return 0.0;
        vec2 cell = min(floor(rengDrapeGrid * rengDrapeCells), vec2(rengDrapeCells - 1.0));
        vec2 nw = cell / rengDrapeCells;
        vec2 se = (cell + 1.0) / rengDrapeCells;
        vec2 st = clamp((rengDrapeGrid - nw) * rengDrapeCells, 0.0, 1.0);
        float ne = rengGroundElevationMetres(vec2(se.x, nw.y));
        float sw = rengGroundElevationMetres(vec2(nw.x, se.y));
        float height;
        if (st.x + st.y <= 1.0) {
            float h = rengGroundElevationMetres(nw);
            height = h + st.x * (ne - h) + st.y * (sw - h);
        } else {
            float h = rengGroundElevationMetres(se);
            height = h + (1.0 - st.x) * (sw - h) + (1.0 - st.y) * (ne - h);
        }
        return height + ${GROUND_DRAPE_LIFT_METRES};
    }
""".trimIndent() + "\n"

internal val GLOBE_GEOMETRY_DRAPE_VERTEX_SOURCE: String = "#version 300 es\n" + DRAPE_COMMON_SOURCE + """
    uniform mat4 rengDrapeUnitSphereToCameraRelative;
    uniform vec4 rengGlobeGroundTileEdges;
    uniform float rengGlobeGroundRadialPerMetre;
    void main() {
        float longitude = mix(rengGlobeGroundTileEdges.x, rengGlobeGroundTileEdges.y, rengDrapeGrid.x);
        float psi = mix(rengGlobeGroundTileEdges.z, rengGlobeGroundTileEdges.w, rengDrapeGrid.y);
        float tangentHalfAngle = exp(psi);
        float tangentSquared = tangentHalfAngle * tangentHalfAngle;
        float denominator = tangentSquared + 1.0;
        float sineLatitude = (tangentSquared - 1.0) / denominator;
        float cosineLatitude = 2.0 * tangentHalfAngle / denominator;
        vec3 direction = vec3(cosineLatitude * cos(longitude), cosineLatitude * sin(longitude), sineLatitude);
        float altitude = mix(rengDrapeAltitudes.x, rengDrapeAltitudes.y, rengDrapeUv.y) + rengDrapeSurfaceMetres();
        float radial = 1.0 + altitude * rengGlobeGroundRadialPerMetre;
        rengDrapedPosition = (rengDrapeUnitSphereToCameraRelative * vec4(direction * radial, 1.0)).xyz;
        rengDrapedUv = rengDrapeUv;
        gl_Position = vec4(0.0, 0.0, 0.0, 1.0);
    }
""".trimIndent()

internal val MERCATOR_GEOMETRY_DRAPE_VERTEX_SOURCE: String = "#version 300 es\n" + DRAPE_COMMON_SOURCE + """
    uniform vec3 rengDrapeTileOrigin;
    uniform vec3 rengDrapeTileEast;
    uniform vec3 rengDrapeTileSouth;
    uniform vec2 rengGroundMercatorY;
    uniform float rengGroundElevationScale;
    void main() {
        vec3 onQuad = rengDrapeTileOrigin + rengDrapeTileEast * rengDrapeGrid.x + rengDrapeTileSouth * rengDrapeGrid.y;
        float y = mix(rengGroundMercatorY.x, rengGroundMercatorY.y, rengDrapeGrid.y);
        float rise = rengDrapeSurfaceMetres() * rengGroundElevationScale *
            cosh(3.141592653589793 * (1.0 - 2.0 * y));
        // The affine resolved quad already carries the geometry's own altitude.
        rengDrapedPosition = onQuad + vec3(0.0, 0.0, rise);
        rengDrapedUv = rengDrapeUv;
        gl_Position = vec4(0.0, 0.0, 0.0, 1.0);
    }
""".trimIndent()

private const val DRAPE_FRAGMENT_SOURCE: String =
    "#version 300 es\nprecision highp float;\nout vec4 colour;\nvoid main() { colour = vec4(0.0); }\n"

/** GLES 3.0 interleaved feedback tightly packs vec3 then vec2: five floats, no vec4 padding. */
internal const val DRAPED_VERTEX_STRIDE_BYTES: Int = GEOMETRY_VERTEX_COMPONENT_COUNT * Float.SIZE_BYTES

internal class GeometryDrapeProgram(
    val key: ResourceKey,
    val program: Int,
    val elevation: GroundElevationUniformLocations,
    val cells: Int,
    val hasDem: Int,
    val altitudes: Int,
    val unitSphereToCameraRelative: Int,
    val tileEdges: Int,
    val radialPerMetre: Int,
    val tileOrigin: Int,
    val tileEast: Int,
    val tileSouth: Int,
    val mercatorY: Int,
    val elevationScale: Int,
)

internal data class DrapeMeshKey(
    val westX: Double,
    val eastX: Double,
    val northY: Double,
    val southY: Double,
    val lod: Int,
    val unwrappedX: Long,
    val tileY: Int,
    val cellsPerTileSide: Int,
)

internal class UploadedDrapeMesh(
    val vertexBuffer: Int,
    val indexBuffer: Int,
    val nodeCount: Int,
    val indexCount: Int,
    val byteCount: Int,
)

internal class DrapedGeometryPart(val outputOffset: Int, val mesh: UploadedDrapeMesh)
internal class DrapedGeometry(val outputBuffer: Int, val parts: List<DrapedGeometryPart>)

/** Renderer-owned GL-thread cache. Frame pins include parts saved for an emission redraw. */
internal class GeometryDrapeCache(private val maximumMeshBytes: Int = 16 * 1024 * 1024) {
    init {
        require(maximumMeshBytes >= 0)
    }

    private val meshes = LinkedHashMap<DrapeMeshKey, UploadedDrapeMesh>()
    private val pinned = HashSet<DrapeMeshKey>()
    private val uploadedThisFrame = HashSet<DrapeMeshKey>()
    private var meshBytes: Int = 0
    internal var buildCount: Long = 0
        private set
    private var vertexArray: Int = 0
    private var transformFeedback: Int = 0
    private val outputs = ArrayList<DrapeOutputBuffer>()
    private var nextOutput: Int = 0
    private val programs = HashMap<Boolean, GeometryDrapeProgram>()
    private val refusedPrograms = HashSet<Boolean>()
    private val selfCheckErrors = HashMap<Boolean, Double>()

    fun beginFrame() {
        pinned.clear()
        uploadedThisFrame.clear()
        nextOutput = 0
        groundLodsThisFrame = 0
    }

    /**
     * Forgets this frame's captures after its feedback pass raised a GL error, so the frame draws on
     * the CPU drape and [partsThisFrame] reads zero. Allocations made during the failed pass cannot be
     * trusted: discard its new meshes and output storage so the next frame allocates them again.
     */
    fun abandonFrame(binding: GlBinding) {
        uploadedThisFrame.forEach { key ->
            meshes.remove(key)?.let { mesh ->
                deleteMesh(binding, mesh)
                meshBytes -= mesh.byteCount
            }
        }
        uploadedThisFrame.clear()
        outputs.forEach { binding.deleteBuffers(1, intArrayOf(it.name)) }
        outputs.clear()
        pinned.clear()
        nextOutput = 0
        groundLodsThisFrame = 0
        abandonedFrames += 1
    }

    /** Frames whose feedback pass raised a GL error and fell back to the CPU drape. For tests. */
    internal var abandonedFrames: Long = 0
        private set

    /** Failure is reported once by the renderer; that projection then remains on its CPU path. */
    fun ensureProgram(
        binding: GlBinding,
        dialect: ShaderDialect,
        cache: GlProgramCache,
        globe: Boolean,
        deriver: ResourceKeyDeriver,
        transformFeedbackObjects: Boolean = true,
    ): GlProgramResult? {
        ownsFeedbackObject = transformFeedbackObjects
        if (globe in programs || globe in refusedPrograms) return null
        val pair = ShaderPair(
            vertexSource = if (globe) GLOBE_GEOMETRY_DRAPE_VERTEX_SOURCE else MERCATOR_GEOMETRY_DRAPE_VERTEX_SOURCE,
            fragmentSource = DRAPE_FRAGMENT_SOURCE,
        )
        val key = deriver.internalPipeline(
            role = if (globe) InternalPipelineRole.GEOMETRY_DRAPE_GLOBE else InternalPipelineRole.GEOMETRY_DRAPE_MERCATOR,
            shaderPair = pair,
        ).key
        val vertexPlan = scanShaderProfile(pair.vertexSource)
        val fragmentPlan = scanShaderProfile(pair.fragmentSource)
        val result = if (vertexPlan == null || fragmentPlan == null) {
            GlProgramResult.Failed(failure = shaderProgramFailure(RenGErrorCode.SHADER_COMPILE_FAILED, key))
        } else {
            cache.getOrCompile(
                binding = binding,
                dialect = dialect,
                key = key,
                vertexPlan = vertexPlan,
                fragmentPlan = fragmentPlan,
                transformFeedbackVaryings = arrayOf("rengDrapedPosition", "rengDrapedUv"),
            )
        }
        if (result is GlProgramResult.Failed) {
            refusedPrograms += globe
            return result
        }
        val program = (result as GlProgramResult.Linked).program
        fun location(name: String): Int = binding.getUniformLocation(program, name)
        val linked = GeometryDrapeProgram(
            key = key,
            program = program,
            elevation = resolveGroundElevationUniforms(binding, program),
            cells = location("rengDrapeCells"),
            hasDem = location("rengDrapeHasDem"),
            altitudes = location("rengDrapeAltitudes"),
            unitSphereToCameraRelative = location("rengDrapeUnitSphereToCameraRelative"),
            tileEdges = location(GLOBE_GROUND_TILE_EDGES_UNIFORM_NAME),
            radialPerMetre = location(GLOBE_GROUND_RADIAL_PER_METRE_UNIFORM_NAME),
            tileOrigin = location("rengDrapeTileOrigin"),
            tileEast = location("rengDrapeTileEast"),
            tileSouth = location("rengDrapeTileSouth"),
            mercatorY = location("rengGroundMercatorY"),
            elevationScale = location("rengGroundElevationScale"),
        )
        val error = drapeProgramSelfCheckError(binding, linked, globe, this)
        if (error == null || (!globe && error > SELF_CHECK_MERCATOR_TOLERANCE_PIXELS)) {
            // Refused for the life of this context: the CPU drape stays, and the renderer stages the
            // diagnostic below once, as it does for a program that failed to link.
            cache.remove(key)?.let(binding::deleteProgram)
            refusedPrograms += globe
            return GlProgramResult.Failed(failure = glOperationFailure(stage = PipelineStage.GPU_RESOURCE, resourceKey = key))
        }
        programs[globe] = linked
        selfCheckErrors[globe] = error
        return result
    }

    fun program(globe: Boolean): GeometryDrapeProgram? = programs[globe]

    /** Whether this context refused the [globe] drape program, at link or at its self-check. For tests. */
    internal fun refused(globe: Boolean): Boolean = globe in refusedPrograms

    /** How many LODs the current frame's ground tiles span, set once the frame starts its feedback pass. For tests. */
    internal var groundLodsThisFrame: Int = 0

    /** How many parts the current frame draped on the GPU; zero when it draped on the CPU. For tests. */
    internal val partsThisFrame: Int get() = pinned.size

    /**
     * The accepted [globe] program's measured self-check error, or null before one is accepted. A
     * globe error is kept, never judged: the ground globe shader evaluates the same `exp`/`sin`/`cos`
     * at the same lattice nodes, so on a driver with coarse trig the ground moves by the same amount
     * and the GPU drape moves with it, where the exact CPU drape would sit off the ground. For tests.
     */
    internal fun selfCheckError(globe: Boolean): Double? = selfCheckErrors[globe]

    fun mesh(binding: GlBinding, key: DrapeMeshKey, bounds: GeometryMercatorBounds): UploadedDrapeMesh? {
        meshes.remove(key)?.let {
            meshes[key] = it
            pinned += key
            return it
        }
        val mesh = drapeMesh(
            bounds = bounds, lod = key.lod, unwrappedX = key.unwrappedX, tileY = key.tileY,
            cellsPerTileSide = key.cellsPerTileSide,
        ) ?: return null
        val byteCount = mesh.vertices.size * Float.SIZE_BYTES + mesh.triangleIndices.size * Short.SIZE_BYTES
        if (byteCount > maximumMeshBytes) return null
        val victims = meshes.entries.iterator()
        while (meshBytes + byteCount > maximumMeshBytes && victims.hasNext()) {
            val victim = victims.next()
            if (victim.key in pinned) continue
            deleteMesh(binding, victim.value)
            meshBytes -= victim.value.byteCount
            victims.remove()
        }
        if (meshBytes + byteCount > maximumMeshBytes) return null
        val names = IntArray(2)
        binding.genBuffers(2, names)
        val vertices = ByteArray(mesh.vertices.size * Float.SIZE_BYTES)
        writeLittleEndianFloats(mesh.vertices, vertices)
        binding.bindBuffer(GL_ARRAY_BUFFER, names[0])
        binding.bufferData(GL_ARRAY_BUFFER, vertices.size, vertices, GL_STATIC_DRAW)
        val indices = ByteArray(mesh.triangleIndices.size * Short.SIZE_BYTES)
        mesh.triangleIndices.forEachIndexed { index, value ->
            indices[index * 2] = value.toByte()
            indices[index * 2 + 1] = (value.toInt() ushr 8).toByte()
        }
        // Through this cache's own VAO, so the caller's VAO element binding is not replaced. WebGL fixes a
        // buffer's kind at its first bind, so index data must never pass through ARRAY_BUFFER.
        bindOwnVertexArray(binding)
        binding.bindBuffer(GL_ELEMENT_ARRAY_BUFFER, names[1])
        binding.bufferData(GL_ELEMENT_ARRAY_BUFFER, indices.size, indices, GL_STATIC_DRAW)
        val uploaded = UploadedDrapeMesh(
            vertexBuffer = names[0], indexBuffer = names[1], nodeCount = mesh.nodeCount,
            indexCount = mesh.triangleIndices.size, byteCount = byteCount,
        )
        meshes[key] = uploaded
        uploadedThisFrame += key
        pinned += key
        meshBytes += byteCount
        buildCount += 1
        return uploaded
    }

    fun output(binding: GlBinding, requiredBytes: Int): Int {
        if (nextOutput == outputs.size) {
            val names = IntArray(1)
            binding.genBuffers(1, names)
            outputs += DrapeOutputBuffer(name = names[0], capacity = 0)
        }
        val output = outputs[nextOutput++]
        if (output.capacity < requiredBytes) {
            output.capacity = grownScratchSize(output.capacity, requiredBytes)
            binding.bindBuffer(GL_TRANSFORM_FEEDBACK_BUFFER, output.name)
            binding.bufferData(GL_TRANSFORM_FEEDBACK_BUFFER, output.capacity, null, GL_DYNAMIC_DRAW)
        }
        return output.name
    }

    private fun bindOwnVertexArray(binding: GlBinding) {
        if (vertexArray == 0) {
            val names = IntArray(1)
            binding.genVertexArrays(1, names)
            vertexArray = names[0]
        }
        binding.bindVertexArray(vertexArray)
    }

    fun bindInput(binding: GlBinding, mesh: UploadedDrapeMesh) {
        bindOwnVertexArray(binding)
        binding.bindBuffer(GL_ARRAY_BUFFER, mesh.vertexBuffer)
        binding.enableVertexAttribArray(0)
        binding.enableVertexAttribArray(1)
        binding.vertexAttribPointer(0, 2, GL_FLOAT, false, 4 * Float.SIZE_BYTES, 0)
        binding.vertexAttribPointer(1, 2, GL_FLOAT, false, 4 * Float.SIZE_BYTES, 2 * Float.SIZE_BYTES)
    }

    /**
     * Whether captures get a private object; false on a desktop context below GL 4.0 without
     * `GL_ARB_transform_feedback2`, where they use the default object as before. Set by [ensureProgram].
     */
    internal var ownsFeedbackObject: Boolean = true

    /** All captures, including the program self-check, use this context's private object when it has one. */
    fun bindFeedback(binding: GlBinding) {
        if (!ownsFeedbackObject) return
        if (transformFeedback == 0) {
            val names = IntArray(1)
            binding.genTransformFeedbacks(1, names)
            transformFeedback = names[0]
        }
        binding.bindTransformFeedback(GL_TRANSFORM_FEEDBACK, transformFeedback)
    }

    fun delete(binding: GlBinding, cache: GlProgramCache) {
        meshes.values.forEach { deleteMesh(binding, it) }
        outputs.forEach { binding.deleteBuffers(1, intArrayOf(it.name)) }
        if (vertexArray != 0) binding.deleteVertexArrays(1, intArrayOf(vertexArray))
        if (transformFeedback != 0) binding.deleteTransformFeedbacks(1, intArrayOf(transformFeedback))
        programs.values.forEach { program -> cache.remove(program.key)?.let { binding.deleteProgram(it) } }
        forgetContext()
    }

    /** A lost context owns no live names; never delete names from its replacement context. */
    fun forgetContext() {
        meshes.clear()
        pinned.clear()
        uploadedThisFrame.clear()
        meshBytes = 0
        outputs.clear()
        nextOutput = 0
        vertexArray = 0
        transformFeedback = 0
        programs.clear()
        refusedPrograms.clear()
        selfCheckErrors.clear()
    }

    private fun deleteMesh(binding: GlBinding, mesh: UploadedDrapeMesh) {
        binding.deleteBuffers(2, intArrayOf(mesh.vertexBuffer, mesh.indexBuffer))
    }
}

private class DrapeOutputBuffer(val name: Int, var capacity: Int)

internal data class MercatorDrapeTileAffine(
    val origin: DoubleVector3,
    val east: DoubleVector3,
    val south: DoubleVector3,
)

/** Compose the tile's affine in Double; only the three uploaded uniforms narrow to Float. */
internal fun mercatorDrapeTileAffine(
    bounds: GeometryMercatorBounds,
    corners: List<DoubleVector3>,
    lod: Int,
    unwrappedX: Long,
    tileY: Int,
): MercatorDrapeTileAffine {
    val dimension = (1L shl lod).toDouble()
    val width = bounds.eastX - bounds.westX
    val height = bounds.southY - bounds.northY
    val u0 = (unwrappedX.toDouble() / dimension - bounds.westX) / width
    val v0 = (tileY.toDouble() / dimension - bounds.northY) / height
    val du = 1.0 / dimension / width
    val dv = 1.0 / dimension / height
    val topLeft = corners[0]
    val east = corners[1] - topLeft
    val south = corners[3] - topLeft
    return MercatorDrapeTileAffine(topLeft + east * u0 + south * v0, east * du, south * dv)
}

/** Composes the radius and camera-relative subtraction in Double, then narrows once. */
internal fun composeDrapeUnitSphereToCameraRelative(camera: ResolvedGlobeCamera): FloatArray {
    val radius = camera.radiusLogicalPixels
    val scale = DoubleMatrix4.rowMajor(
        radius, 0.0, 0.0, 0.0,
        0.0, radius, 0.0, 0.0,
        0.0, 0.0, radius, 0.0,
        0.0, 0.0, 0.0, 1.0,
    )
    return (camera.globeFixedToCameraRelative * scale).toColumnMajorFloatArray()
}

/** Returns null before issuing feedback if any part cannot use the GPU path. */
internal fun drapeGeometry(
    binding: GlBinding,
    cache: GeometryDrapeCache,
    program: GeometryDrapeProgram,
    camera: ResolvedFrameCamera,
    geometry: com.rohittp.reng.Geometry,
    tiles: List<SceneGroundTile>,
    cellsPerTileSide: Int,
    dem: GroundDemUniforms,
    tileDem: (SceneGroundTile) -> GroundTileDem?,
): DrapedGeometry? {
    val outcome = validatedGeometryMercatorBounds(geometry)
    if (outcome !is SpatialOutcome.Success) return null
    val bounds = outcome.value
    if (!bounds.northAltitudeMetres.toFloat().isFinite() || !bounds.southAltitudeMetres.toFloat().isFinite()) return null
    val parts = ArrayList<Pair<SceneGroundTile, UploadedDrapeMesh>>()
    for (tile in tiles) {
        if (tile.instance.cap != null) continue
        val dimension = 1L shl tile.instance.lod
        val north = tile.instance.tileY.toDouble() / dimension
        val south = (tile.instance.tileY + 1.0) / dimension
        if (bounds.northY >= south || bounds.southY <= north) continue
        // A globe has no world copies. Address every copy of this canonical column intersecting
        // the geometry's unwrapped interval; Mercator keeps the frame's actual world copy.
        val firstCopy = if (camera is ResolvedGlobeCamera) {
            floor(bounds.westX - (tile.instance.canonicalX + 1.0) / dimension).toLong() + 1L
        } else 0L
        val lastCopy = if (camera is ResolvedGlobeCamera) {
            ceil(bounds.eastX - tile.instance.canonicalX.toDouble() / dimension).toLong() - 1L
        } else 0L
        for (copy in firstCopy..lastCopy) {
            val x = if (camera is ResolvedGlobeCamera) tile.instance.canonicalX + copy * dimension
                else tile.instance.unwrappedX
            val west = x.toDouble() / dimension
            val east = (x.toDouble() + 1.0) / dimension
            if (bounds.westX >= east || bounds.eastX <= west) continue
            val mesh = cache.mesh(
                binding = binding,
                key = DrapeMeshKey(
                    westX = bounds.westX, eastX = bounds.eastX, northY = bounds.northY, southY = bounds.southY,
                    lod = tile.instance.lod, unwrappedX = x, tileY = tile.instance.tileY,
                    cellsPerTileSide = cellsPerTileSide,
                ),
                bounds = bounds,
            ) ?: return null
            parts += tile to mesh
        }
    }
    if (parts.isEmpty()) return DrapedGeometry(outputBuffer = 0, parts = emptyList())
    val requiredBytes = parts.sumOf { it.second.nodeCount.toLong() * DRAPED_VERTEX_STRIDE_BYTES }
    if (requiredBytes > Int.MAX_VALUE) return null
    val mercatorCorners = if (camera is ResolvedMercatorCamera) {
        val resolved = resolveGeometry(geometry, camera)
        if (resolved !is SpatialOutcome.Success) return null
        resolved.value.cornersClockwiseFromTopLeft
    } else null
    val output = cache.output(binding, requiredBytes.toInt())
    binding.useProgram(program.program)
    bindGroundElevationFrame(binding, program.elevation, dem)
    binding.uniform1f(program.cells, cellsPerTileSide.toFloat())
    binding.uniform2f(program.altitudes, bounds.northAltitudeMetres.toFloat(), bounds.southAltitudeMetres.toFloat())
    when (camera) {
        is ResolvedGlobeCamera -> {
            binding.uniformMatrix4fv(program.unitSphereToCameraRelative, 1, false, composeDrapeUnitSphereToCameraRelative(camera))
            binding.uniform1f(
                program.radialPerMetre,
                (globeMetresToLogicalPixels(camera.radiusLogicalPixels) / camera.radiusLogicalPixels).toFloat(),
            )
        }
        is ResolvedMercatorCamera -> {
            binding.uniform1f(program.elevationScale, (camera.worldSizeLogicalPixels / WORLD_CIRCUMFERENCE_METRES).toFloat())
        }
    }
    val drawn = ArrayList<DrapedGeometryPart>(parts.size)
    var offset = 0
    for ((tile, mesh) in parts) {
        cache.bindInput(binding, mesh)
        val elevation = tileDem(tile)
        binding.uniform1i(program.hasDem, if (elevation == null) 0 else 1)
        if (elevation != null) bindGroundElevationTile(binding, program.elevation, elevation)
        when (camera) {
            is ResolvedGlobeCamera -> {
                val edges = globeGroundTileEdges(
                    lod = tile.instance.lod, tileY = tile.instance.tileY.toLong(), unwrappedX = tile.instance.unwrappedX,
                )
                binding.uniform4f(program.tileEdges, edges[0], edges[1], edges[2], edges[3])
            }
            is ResolvedMercatorCamera -> {
                val affine = mercatorDrapeTileAffine(
                    bounds, checkNotNull(mercatorCorners), tile.instance.lod, tile.instance.unwrappedX, tile.instance.tileY,
                )
                binding.uniform3f(program.tileOrigin, affine.origin.x.toFloat(), affine.origin.y.toFloat(), affine.origin.z.toFloat())
                binding.uniform3f(program.tileEast, affine.east.x.toFloat(), affine.east.y.toFloat(), affine.east.z.toFloat())
                binding.uniform3f(program.tileSouth, affine.south.x.toFloat(), affine.south.y.toFloat(), affine.south.z.toFloat())
                val edges = mercatorTileYEdges(tile.instance.lod, tile.instance.tileY)
                binding.uniform2f(program.mercatorY, edges[0], edges[1])
            }
        }
        val size = mesh.nodeCount * DRAPED_VERTEX_STRIDE_BYTES
        cache.bindFeedback(binding)
        binding.bindBufferRange(GL_TRANSFORM_FEEDBACK_BUFFER, 0, output, offset, size)
        binding.beginTransformFeedback(GL_POINTS)
        try {
            binding.drawArrays(GL_POINTS, 0, mesh.nodeCount)
        } finally {
            binding.endTransformFeedback()
        }
        drawn += DrapedGeometryPart(outputOffset = offset, mesh = mesh)
        offset += size
    }
    return DrapedGeometry(outputBuffer = output, parts = drawn)
}

/**
 * How far [program] lands from what the CPU drape computes, on this context's driver, measured once
 * when the program links and before any frame trusts it; null when the capture itself is wrong.
 *
 * Four lattice nodes are captured with transform feedback and read back. The globe arm runs with a unit
 * radius, so its output is the unit-sphere direction itself, at two tiles chosen far apart in longitude
 * and latitude; the Mercator arm runs a known affine quad. A driver whose `sin`/`cos` are approximate
 * fails the globe arm: Apple's software rasteriser is off by about 1e-3 at a longitude of 0.15 rad,
 * which a zoom-13 camera (radius ~667,000 logical pixels) turns into a 700-pixel shift. That is
 * returned, not refused: the ground globe shader shares those builtins at the same nodes and moves by
 * the same amount, so the GPU drape stays on the ground (see [GeometryDrapeCache.selfCheckError]). The
 * Mercator arm, pure affine arithmetic, returns its error in logical pixels and is refused past
 * [SELF_CHECK_MERCATOR_TOLERANCE_PIXELS]. A capture that writes nothing, writes elsewhere, packs
 * differently or loses a texture coordinate returns null and refuses either program.
 */
internal fun drapeProgramSelfCheckError(
    binding: GlBinding,
    program: GeometryDrapeProgram,
    globe: Boolean,
    cache: GeometryDrapeCache,
): Double? {
    cache.bindFeedback(binding)
    val nodes = floatArrayOf(
        0f, 0f, 0f, 0f,
        1f, 0f, 1f, 0f,
        0f, 1f, 0f, 1f,
        0.37f, 0.81f, 0.25f, 0.6f,
    )
    val nodeCount = nodes.size / 4
    val names = IntArray(2)
    val vertexArray = IntArray(1)
    // A draw needs a complete draw framebuffer even with rasterizer discard, and a program links
    // before any frame has bound one: the capture brings a 1x1 target of its own.
    val previousDrawFramebuffer = IntArray(1)
    binding.getIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, previousDrawFramebuffer)
    val framebuffer = IntArray(1)
    val renderbuffer = IntArray(1)
    binding.genFramebuffers(1, framebuffer)
    binding.genRenderbuffers(1, renderbuffer)
    binding.genBuffers(2, names)
    binding.genVertexArrays(1, vertexArray)
    try {
        binding.bindRenderbuffer(GL_RENDERBUFFER, renderbuffer[0])
        binding.renderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, 1, 1)
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer[0])
        binding.framebufferRenderbuffer(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, renderbuffer[0])
        binding.useProgram(program.program)
        binding.uniform1f(program.cells, 1f)
        binding.uniform1i(program.hasDem, 0)
        binding.uniform2f(program.altitudes, 0f, 0f)
        binding.bindVertexArray(vertexArray[0])
        val input = ByteArray(nodes.size * Float.SIZE_BYTES)
        writeLittleEndianFloats(nodes, input)
        binding.bindBuffer(GL_ARRAY_BUFFER, names[0])
        binding.bufferData(GL_ARRAY_BUFFER, input.size, input, GL_STATIC_DRAW)
        binding.enableVertexAttribArray(0)
        binding.enableVertexAttribArray(1)
        binding.vertexAttribPointer(0, 2, GL_FLOAT, false, 4 * Float.SIZE_BYTES, 0)
        binding.vertexAttribPointer(1, 2, GL_FLOAT, false, 4 * Float.SIZE_BYTES, 2 * Float.SIZE_BYTES)
        val outputBytes = nodeCount * DRAPED_VERTEX_STRIDE_BYTES
        binding.bindBuffer(GL_TRANSFORM_FEEDBACK_BUFFER, names[1])
        binding.bufferData(GL_TRANSFORM_FEEDBACK_BUFFER, outputBytes, null, GL_DYNAMIC_DRAW)

        fun capture(): FloatArray? {
            cache.bindFeedback(binding)
            binding.bindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER, 0, names[1])
            binding.enable(GL_RASTERIZER_DISCARD)
            binding.beginTransformFeedback(GL_POINTS)
            try {
                binding.drawArrays(GL_POINTS, 0, nodeCount)
            } finally {
                binding.endTransformFeedback()
                binding.disable(GL_RASTERIZER_DISCARD)
            }
            binding.bindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER, 0, 0)
            binding.bindBuffer(GL_TRANSFORM_FEEDBACK_BUFFER, names[1])
            val out = FloatArray(nodeCount * GEOMETRY_VERTEX_COMPONENT_COUNT) { Float.NaN }
            return out.takeIf { binding.readBufferFloats(GL_TRANSFORM_FEEDBACK_BUFFER, 0, out) }
        }

        fun error(out: FloatArray?, expectedPosition: (Int) -> DoubleArray): Double? {
            if (out == null) return null
            var largest = 0.0
            for (node in 0 until nodeCount) {
                val at = node * GEOMETRY_VERTEX_COMPONENT_COUNT
                val expected = expectedPosition(node)
                for (axis in 0 until 3) {
                    val difference = abs(out[at + axis] - expected[axis])
                    // NaN fails this comparison too, which is the point.
                    if (!(difference <= SELF_CHECK_GROSS_ERROR)) return null
                    largest = maxOf(largest, difference)
                }
                if (out[at + 3] != nodes[node * 4 + 2] || out[at + 4] != nodes[node * 4 + 3]) return null
            }
            return largest
        }

        return if (globe) {
            binding.uniformMatrix4fv(program.unitSphereToCameraRelative, 1, false, IDENTITY_MATRIX)
            binding.uniform1f(program.radialPerMetre, 0f)
            var largest = 0.0
            for (edges in SELF_CHECK_GLOBE_TILE_EDGES) {
                binding.uniform4f(program.tileEdges, edges[0], edges[1], edges[2], edges[3])
                val tileError = error(capture()) { node ->
                    val longitude = edges[0] + (edges[1] - edges[0]) * nodes[node * 4].toDouble()
                    val psi = edges[2] + (edges[3] - edges[2]) * nodes[node * 4 + 1].toDouble()
                    val t = exp(psi)
                    val cosine = 2.0 * t / (t * t + 1.0)
                    doubleArrayOf(cosine * cos(longitude), cosine * sin(longitude), (t * t - 1.0) / (t * t + 1.0))
                } ?: return null
                largest = maxOf(largest, tileError)
            }
            largest
        } else {
            val topLeft = doubleArrayOf(-300.0, 200.0, 5.0)
            val east = doubleArrayOf(600.0, 10.0, 0.0)
            val south = doubleArrayOf(-20.0, -400.0, 0.0)
            binding.uniform3f(program.tileOrigin, topLeft[0].toFloat(), topLeft[1].toFloat(), topLeft[2].toFloat())
            binding.uniform3f(program.tileEast, east[0].toFloat(), east[1].toFloat(), east[2].toFloat())
            binding.uniform3f(program.tileSouth, south[0].toFloat(), south[1].toFloat(), south[2].toFloat())
            binding.uniform2f(program.mercatorY, 0.3f, 0.31f)
            binding.uniform1f(program.elevationScale, 1f)
            error(capture()) { node ->
                val gx = nodes[node * 4].toDouble()
                val gy = nodes[node * 4 + 1].toDouble()
                DoubleArray(3) { axis -> topLeft[axis] + east[axis] * gx + south[axis] * gy }
            }
        }
    } finally {
        binding.bindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER, 0, 0)
        binding.bindBuffer(GL_TRANSFORM_FEEDBACK_BUFFER, 0)
        binding.bindVertexArray(0)
        binding.bindBuffer(GL_ARRAY_BUFFER, 0)
        binding.useProgram(0)
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, previousDrawFramebuffer[0])
        binding.bindRenderbuffer(GL_RENDERBUFFER, 0)
        binding.deleteVertexArrays(1, vertexArray)
        binding.deleteBuffers(2, names)
        binding.deleteFramebuffers(1, framebuffer)
        binding.deleteRenderbuffers(1, renderbuffer)
    }
}

private val IDENTITY_MATRIX: FloatArray = floatArrayOf(
    1f, 0f, 0f, 0f,
    0f, 1f, 0f, 0f,
    0f, 0f, 1f, 0f,
    0f, 0f, 0f, 1f,
)

/** One tile near Greenwich at mid latitude, one far east in the south: `west, east, northPsi, southPsi`. */
private val SELF_CHECK_GLOBE_TILE_EDGES: List<FloatArray> = listOf(
    floatArrayOf(0.15f, 0.16f, 0.95f, 0.94f),
    floatArrayOf(2.9f, 3.1f, -1.2f, -1.25f),
)

/**
 * Past this a capture is not imprecise but wrong -- unwritten, misplaced or mispacked -- in either
 * arm's units: a unit-sphere direction is off by at most 2, and the Mercator quad spans a few hundred
 * pixels, so a tenth of a unit is far beyond any arithmetic error and well inside any real fault.
 */
private const val SELF_CHECK_GROSS_ERROR: Double = 0.1

/** A float-exact affine evaluation of a few-hundred-pixel quad lands well inside this. */
private const val SELF_CHECK_MERCATOR_TOLERANCE_PIXELS: Double = 1e-3
