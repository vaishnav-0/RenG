package com.rohittp.reng

import com.rohittp.reng.internal.gl.*
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Full renderer readback over TerrainFrameReadbackSuite's 64-texel triangular ridge DEM. The
 * negative overrides only the feedback program's has-DEM uniform: the ground still draws the hill.
 * Thus an accidentally flat ground cannot make an undraped geometry satisfy the comparison.
 *
 * The 3% comparison budget is provisional, not a measurement of this new path. The existing CPU
 * ridge fixture records a 1.71% coplanar shortfall; 3% leaves 1.29 percentage points for clipped
 * edges and globe Float projection. Run on both rasterisers before accepting this budget. Each
 * assertion carries actual differing-pixel counts, including the forced-flat negative.
 */
internal fun runGeometryDrapeReadbackSuite(
    binding: GlBinding,
    probe: RenderContextProbe,
    dialect: ShaderDialect,
    /**
     * Whether this rasteriser should drape the fixture's zoom-13 frame of a projection on the GPU, or
     * null to accept either path and only print which one its self-check chose.
     */
    expectsGpuDrape: (ProjectionMode) -> Boolean?,
    /**
     * False where this driver's trig moves the globe ground itself, so the exact CPU drape is off the
     * ground and the GPU drape, which moves with it, cannot be held to the CPU's pixels.
     */
    cpuIsTheReference: (ProjectionMode) -> Boolean = { true },
) {
    val observed = DrapeReadbackBinding(delegate = binding)
    val target = drapeReadbackTarget(binding)
    val transport = TerrainFrameTransport()
    val renderer = createRenderer(
        RendererConfiguration(
            outputPixelSize = OutputPixelSize(width = DRAPE_PIXELS, height = DRAPE_PIXELS),
            transport = transport,
            store = TerrainFrameStore(),
            basemapStyle = ResourceLocator(value = FINE_TERRAIN_STYLE_URL),
        ),
        observed,
        probe,
    ) as RenGRenderer
    val renderTarget = renderer.mintRenderTarget(FramebufferName(value = target.framebuffer.toUInt()))
    var frameIndex = 0L
    val failures = ArrayList<String>()
    val measurements = ArrayList<String>()
    fun case(name: String, run: () -> Unit) {
        try {
            run()
        } catch (failure: AssertionError) {
            failures += "$name: ${failure.message}"
        }
    }
    fun render(mode: ProjectionMode, gpu: Boolean, flat: Boolean = false, outline: Boolean = false,
               camera: Camera = DRAPE_CAMERA, geometryCopies: Int = 1): BooleanArray {
        renderer.useGpuGeometryDrape = gpu
        observed.forceFlatDrape = flat
        transport.relief = DemRelief.RIDGE
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, target.framebuffer)
        binding.disable(GL_SCISSOR_TEST)
        binding.colorMask(true, true, true, true)
        binding.viewport(0, 0, DRAPE_PIXELS, DRAPE_PIXELS)
        binding.clearColor(0f, 0f, 0f, 0f)
        binding.clear(GL_COLOR_BUFFER_BIT)
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
        val plan = FramePlan(
            frameIndex = frameIndex++, camera = camera, projectionMode = mode, drawBasemap = true,
            geometries = List(geometryCopies) { drapeReadbackGeometry(outline = outline) },
        )
        val frame = runBlocking { renderer.prepare(plan) }
        try {
            renderer.draw(frame, renderTarget)
        } finally {
            frame.close()
        }
        val pixels = ByteArray(DRAPE_PIXEL_COUNT * 4)
        binding.bindFramebuffer(GL_READ_FRAMEBUFFER, target.framebuffer)
        binding.readBuffer(GL_COLOR_ATTACHMENT0)
        binding.pixelStorei(GL_PACK_ALIGNMENT, 1)
        binding.readPixels(0, 0, DRAPE_PIXELS, DRAPE_PIXELS, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        binding.bindFramebuffer(GL_READ_FRAMEBUFFER, 0)
        return BooleanArray(DRAPE_PIXEL_COUNT) { pixel ->
            val offset = pixel * 4
            (pixels[offset].toInt() and 255) >= 250 &&
                (pixels[offset + 1].toInt() and 255) <= 5 &&
                (pixels[offset + 2].toInt() and 255) >= 250
        }
    }
    try {
        case("cache ownership") { assertDrapeCacheOwnership(binding) }
        for (mode in ProjectionMode.entries) {
            val cpu = render(mode = mode, gpu = false)
            val beforeCaptures = observed.captures
            val gpu = render(mode = mode, gpu = true)
            // Read before the flat render below, which would overwrite it.
            val gpuParts = renderer.geometryDrapePartsLastFrame
            val flat = render(mode = mode, gpu = true, flat = true)
            val difference = cpu.indices.count { cpu[it] != gpu[it] }
            val flatDifference = cpu.indices.count { cpu[it] != flat[it] }
            val onGpu = gpuParts > 0
            val selfCheck = renderer.geometryDrapeSelfCheckError(globe = mode == ProjectionMode.GLOBE)
            val measurement = "$dialect $mode (${if (onGpu) "GPU" else "CPU fallback"}, " +
                "self-check error ${selfCheck ?: "refused"}): " +
                "GPU/CPU=$difference/$DRAPE_PIXEL_COUNT, " +
                "flat GPU/CPU=$flatDifference/$DRAPE_PIXEL_COUNT, bound=$DRAPE_DIFFERENCE_BUDGET, " +
                "painted CPU=${cpu.count { it }} GPU=${gpu.count { it }} flat=${flat.count { it }}"
            measurements += measurement
            println("RenG geometry drape readback: $measurement")
            case("$mode path") {
                expectsGpuDrape(mode)?.let { expected ->
                    assertEquals(expected, onGpu, "the drape self-check chose the wrong path; $measurement")
                }
            }
            if (!onGpu) {
                // A refused program never draws: both renders are the CPU drape, pixel for pixel.
                case("$mode fallback") {
                    assertEquals(0, difference, "the CPU fallback must be exactly the CPU drape; $measurement")
                }
                continue
            }
            if (!cpuIsTheReference(mode)) {
                case("$mode capture") {
                    assertTrue(observed.captures > beforeCaptures, "GPU path must run transform feedback; $measurement")
                }
                continue
            }
            case("$mode coverage") {
                assertTrue(observed.captures > beforeCaptures, "GPU path must run transform feedback; $measurement")
                assertTrue(cpu.count { it } > DRAPE_PIXEL_COUNT * 9 / 10, "CPU reference must paint real area; $measurement")
                assertTrue(gpu.count { it } > DRAPE_PIXEL_COUNT * 9 / 10, "GPU drape must paint real area; $measurement")
                assertTrue(difference <= DRAPE_DIFFERENCE_BUDGET, measurement)
            }
            case("$mode sensitivity") {
                assertTrue(flatDifference > DRAPE_DIFFERENCE_BUDGET * 5, measurement)
            }
            case("$mode frame cache") {
                val before = renderer.geometryDrapeMeshBuildCount
                assertTrue(before > 0, "the first GPU frame must build parts")
                render(mode = mode, gpu = true)
                assertEquals(before, renderer.geometryDrapeMeshBuildCount, "same camera must reuse every part")
                val shifted = Camera(
                    latitude = DRAPE_CAMERA.latitude,
                    unwrappedLongitude = DRAPE_CAMERA.unwrappedLongitude + 0.00000001,
                    zoom = DRAPE_CAMERA.zoom, bearing = DRAPE_CAMERA.bearing, pitch = DRAPE_CAMERA.pitch,
                )
                render(mode = mode, gpu = true, camera = shifted)
                assertEquals(before, renderer.geometryDrapeMeshBuildCount, "motion within this LOD/tile set must reuse parts")
            }
            case("$mode ridge outline") {
                val outline = render(mode = mode, gpu = true, outline = true)
                // Both long sides cross each ridge; one visible run could be only the nearer side.
                // Ignore only the 16 columns at each viewport edge, never the ridge crest columns.
                for (column in 16 until DRAPE_PIXELS - 16) {
                    var runs = 0
                    var previous = false
                    for (row in 0 until DRAPE_PIXELS) {
                        val ink = outline[row * DRAPE_PIXELS + column]
                        if (ink && !previous) runs += 1
                        previous = ink
                    }
                    assertEquals(2, runs, "$mode: both outlines must survive the ridge in column $column")
                }
            }
        }
        case("host feedback object and range survive a GPU drape frame") {
            fun integer(pname: Int) = IntArray(1).also { binding.getIntegerv(pname, it) }.single()
            fun indexed(pname: Int) = IntArray(1).also { binding.getIntegeri_v(pname, 0, it) }.single()
            val previousObject = integer(GL_TRANSFORM_FEEDBACK_BINDING)
            val previousBuffer = integer(GL_TRANSFORM_FEEDBACK_BUFFER_BINDING)
            val hostObject = IntArray(1)
            val hostBuffer = IntArray(1)
            binding.genTransformFeedbacks(1, hostObject)
            binding.genBuffers(1, hostBuffer)
            try {
                binding.bindTransformFeedback(GL_TRANSFORM_FEEDBACK, hostObject[0])
                binding.bindBuffer(GL_TRANSFORM_FEEDBACK_BUFFER, hostBuffer[0])
                binding.bufferData(GL_TRANSFORM_FEEDBACK_BUFFER, 1024, null, GL_DYNAMIC_DRAW)
                binding.bindBufferRange(GL_TRANSFORM_FEEDBACK_BUFFER, 0, hostBuffer[0], 256, 128)
                render(mode = ProjectionMode.MERCATOR, gpu = true)
                assertTrue(renderer.geometryDrapePartsLastFrame > 0, "this frame must capture real drape parts")
                assertEquals(hostObject[0], integer(GL_TRANSFORM_FEEDBACK_BINDING))
                assertEquals(hostBuffer[0], indexed(GL_TRANSFORM_FEEDBACK_BUFFER_BINDING))
                assertEquals(256, indexed(GL_TRANSFORM_FEEDBACK_BUFFER_START))
                assertEquals(128, indexed(GL_TRANSFORM_FEEDBACK_BUFFER_SIZE))
            } finally {
                binding.bindTransformFeedback(GL_TRANSFORM_FEEDBACK, previousObject)
                binding.bindBuffer(GL_TRANSFORM_FEEDBACK_BUFFER, previousBuffer)
                binding.deleteTransformFeedbacks(1, hostObject)
                binding.deleteBuffers(1, hostBuffer)
            }
        }
        // ADR 0117: the drape never fails the terrain frame. A GL error from its feedback pass drops
        // that frame's captures, the frame draws (it must not throw) on the CPU drape, and the next
        // frame drapes on the GPU again.
        case("MERCATOR feedback error falls back for one frame") {
            val cpu = render(mode = ProjectionMode.MERCATOR, gpu = false)
            val abandonedBefore = renderer.geometryDrapeAbandonedFrames
            observed.failNextFeedback = true
            val failed = render(mode = ProjectionMode.MERCATOR, gpu = true)
            assertEquals(abandonedBefore + 1, renderer.geometryDrapeAbandonedFrames, "the error must be seen")
            assertEquals(0, renderer.geometryDrapePartsLastFrame, "the failed frame drapes nothing on the GPU")
            assertEquals(0, cpu.indices.count { cpu[it] != failed[it] }, "the failed frame is the CPU drape")
            render(mode = ProjectionMode.MERCATOR, gpu = true)
            assertTrue(renderer.geometryDrapePartsLastFrame > 0, "the next frame drapes on the GPU again")
        }
        case("MERCATOR output allocation error falls back for one frame") {
            render(mode = ProjectionMode.MERCATOR, gpu = true)
            val fullPartCount = renderer.geometryDrapePartsLastFrame
            assertTrue(fullPartCount > 0, "the fixture must first drape on the GPU")
            val cpu = render(mode = ProjectionMode.MERCATOR, gpu = false, geometryCopies = 2)
            val abandonedBefore = renderer.geometryDrapeAbandonedFrames
            // All earlier frames draw one geometry. A second needs a new output pool slot, so this
            // really reaches bufferData even when the first slot is already large enough.
            observed.failNextOutputAllocation = true
            val failed = render(mode = ProjectionMode.MERCATOR, gpu = true, geometryCopies = 2)
            assertEquals(false, observed.failNextOutputAllocation, "the output allocation must be attempted")
            assertEquals(abandonedBefore + 1, renderer.geometryDrapeAbandonedFrames)
            assertEquals(0, renderer.geometryDrapePartsLastFrame)
            assertEquals(0, cpu.indices.count { cpu[it] != failed[it] }, "allocation failure draws the CPU drape")
            val allocationsBefore = observed.outputAllocations
            val capturesBefore = observed.captures
            render(mode = ProjectionMode.MERCATOR, gpu = true, geometryCopies = 2)
            assertEquals(fullPartCount, renderer.geometryDrapePartsLastFrame, "the next frame recovers every part")
            assertEquals(fullPartCount * 2, observed.captures - capturesBefore, "both geometries capture every part")
            assertTrue(observed.outputAllocations > allocationsBefore, "failed storage must be allocated again")
        }
        // A pitched frame's ground mixes LODs (near tiles finer than far ones), the usual case in an
        // app; the drape must take it on the GPU, each part on its own tile's ground.
        case("MERCATOR pitched, mixed LODs") {
            val pitched = Camera(
                latitude = DRAPE_CAMERA.latitude, unwrappedLongitude = DRAPE_CAMERA.unwrappedLongitude,
                zoom = DRAPE_CAMERA.zoom, bearing = DRAPE_CAMERA.bearing, pitch = DRAPE_PITCHED_DEGREES,
            )
            val cpu = render(mode = ProjectionMode.MERCATOR, gpu = false, camera = pitched)
            val gpu = render(mode = ProjectionMode.MERCATOR, gpu = true, camera = pitched)
            val lods = renderer.geometryDrapeGroundLodsLastFrame
            val parts = renderer.geometryDrapePartsLastFrame
            val flat = render(mode = ProjectionMode.MERCATOR, gpu = true, flat = true, camera = pitched)
            val difference = cpu.indices.count { cpu[it] != gpu[it] }
            val cpuOnly = cpu.indices.count { cpu[it] && !gpu[it] }
            fun runsPerColumn(mask: BooleanArray): Map<Int, Int> = (16 until DRAPE_PIXELS - 16).map { column ->
                var runs = 0
                var previous = false
                for (row in 0 until DRAPE_PIXELS) {
                    val ink = mask[row * DRAPE_PIXELS + column]
                    if (ink && !previous) runs += 1
                    previous = ink
                }
                runs
            }.groupingBy { it }.eachCount()
            val gpuOutline = runsPerColumn(render(mode = ProjectionMode.MERCATOR, gpu = true, outline = true, camera = pitched))
            val cpuOutline = runsPerColumn(render(mode = ProjectionMode.MERCATOR, gpu = false, outline = true, camera = pitched))
            println("RenG geometry drape readback: pitched outline runs per column GPU=$gpuOutline CPU=$cpuOutline")
            measurements += "pitched outline runs per column GPU=$gpuOutline CPU=$cpuOutline"
            val flatOnly = cpu.indices.count { flat[it] && !gpu[it] }
            val measurement = "$dialect MERCATOR pitched $DRAPE_PITCHED_DEGREES deg: ground LODs=$lods parts=$parts " +
                "GPU/CPU=$difference/$DRAPE_PIXEL_COUNT, CPU-only=$cpuOnly flat-only=$flatOnly, " +
                "painted CPU=${cpu.count { it }} GPU=${gpu.count { it }} flat=${flat.count { it }}"
            measurements += measurement
            println("RenG geometry drape readback: $measurement")
            assertTrue(lods > 1, "the fixture must reach a mixed-LOD ground; $measurement")
            assertTrue(parts > 0, "a mixed-LOD ground drapes on the GPU; $measurement")
            // The CPU drape is no reference at this pitch: it loses both outline edges in most columns
            // (532 of 736 on Apple hardware), sunk under the ground it should ride. A ridge may hide one
            // edge behind it or split one into runs, but nothing on the ground may lose both.
            assertEquals(null, gpuOutline[0], "every column keeps an outline edge on the GPU drape; GPU=$gpuOutline")
        }
        // The real consumer uses aTexCoord for the outline, so the two-run check also exercises the
        // vec3/vec2 feedback layout at its 20-byte stride rather than position capture alone.
        assertEquals(GL_NO_ERROR, binding.getError(), "feedback and consumer draws must leave no GL error")
        case("decoded DEM texels are released on close") {
            val held = renderer.decodedDemTexelCount
            assertTrue(held > 0, "the terrain fixture must retain decoded DEM texels")
            renderer.close()
            assertEquals(0, renderer.decodedDemTexelCount, "terminal close releases decoded DEM texels")
        }
        case("zero decoded DEM budget retains no texels") {
            val uncached = createRenderer(
                RendererConfiguration(
                    outputPixelSize = OutputPixelSize(width = DRAPE_PIXELS, height = DRAPE_PIXELS),
                    transport = transport,
                    store = TerrainFrameStore(),
                    basemapStyle = ResourceLocator(value = FINE_TERRAIN_STYLE_URL),
                    maximumDecodedDemBytes = 0L,
                ),
                binding,
                probe,
            ) as RenGRenderer
            try {
                repeat(2) { index ->
                    val frame = runBlocking {
                        uncached.prepare(FramePlan(frameIndex = index.toLong(), camera = DRAPE_CAMERA))
                    }
                    try {
                        assertEquals(0, uncached.decodedDemTexelCount, "a zero budget retains no decoded DEM texels")
                    } finally {
                        frame.close()
                    }
                }
            } finally {
                uncached.close()
            }
        }
    } finally {
        renderer.close()
        binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
        binding.bindFramebuffer(GL_READ_FRAMEBUFFER, 0)
        binding.deleteFramebuffers(1, intArrayOf(target.framebuffer))
        binding.deleteTextures(1, intArrayOf(target.texture))
    }
    if (failures.isNotEmpty()) {
        throw AssertionError((measurements + failures).joinToString("\n"))
    }
}

/** Exercises real names without relying on a fake binding's buffer-delete bookkeeping. */
private fun assertDrapeCacheOwnership(binding: GlBinding) {
    val deleted = ArrayList<Int>()
    val observed = object : GlBinding by binding {
        override fun deleteBuffers(count: Int, names: IntArray) {
            for (index in 0 until count) deleted += names[index]
            binding.deleteBuffers(count, names)
        }
    }
    val bounds = GeometryMercatorBounds(
        westX = 0.0, eastX = 1.0, northY = 0.0, southY = 1.0,
        northAltitudeMetres = 0.0, southAltitudeMetres = 0.0,
    )
    val key = DrapeMeshKey(
        westX = 0.0, eastX = 1.0, northY = 0.0, southY = 1.0,
        lod = 1, unwrappedX = 0L, tileY = 0, cellsPerTileSide = 2,
    )
    // A 3x3 lattice occupies 9*16 + 24*2 == 192 bytes. Exactly one fits.
    val cache = GeometryDrapeCache(maximumMeshBytes = 192)
    val programs = GlProgramCache()
    try {
        cache.beginFrame()
        val first = checkNotNull(cache.mesh(binding = observed, key = key, bounds = bounds))
        val hit = cache.mesh(binding = observed, key = key, bounds = bounds)
        assertTrue(first === hit)
        assertEquals(1L, cache.buildCount)
        val neighbour = key.copy(unwrappedX = 1L)
        assertNull(cache.mesh(binding = observed, key = neighbour, bounds = bounds), "frame pin prevents eviction")
        cache.beginFrame()
        val second = checkNotNull(cache.mesh(binding = observed, key = neighbour, bounds = bounds))
        assertTrue(first.vertexBuffer in deleted && first.indexBuffer in deleted, "LRU eviction deletes both buffers")
        assertEquals(2L, cache.buildCount)
        val output = cache.output(binding = observed, requiredBytes = 80)
        cache.beginFrame()
        assertEquals(output, cache.output(binding = observed, requiredBytes = 40), "output pool reuses its allocation")
        val beforeClose = deleted.size
        cache.delete(binding = observed, cache = programs)
        assertEquals(beforeClose + 3, deleted.size, "close deletes exactly two mesh buffers and one output")
        assertTrue(second.vertexBuffer in deleted && second.indexBuffer in deleted)
        assertTrue(output in deleted, "close deletes output buffers too")
        // Simulate declared loss, then release the abandoned names manually in this test's still-live
        // context. Production must forget them without deleting names in a replacement context.
        cache.beginFrame()
        val lost = checkNotNull(cache.mesh(binding = observed, key = key, bounds = bounds))
        val before = deleted.size
        cache.forgetContext()
        cache.delete(binding = observed, cache = programs)
        assertEquals(before, deleted.size, "loss followed by close issues no deletes")
        binding.deleteBuffers(2, intArrayOf(lost.vertexBuffer, lost.indexBuffer))
    } finally {
        cache.delete(binding = observed, cache = programs)
    }
}

/** Test-only fault injection; all ground programs and textures retain their real DEM. */
private class DrapeReadbackBinding(private val delegate: GlBinding) : GlBinding by delegate {
    var forceFlatDrape: Boolean = false
    var captures: Int = 0
        private set
    private var currentProgram: Int = 0
    private val hasDemLocations = HashMap<Int, Int>()
    override fun getUniformLocation(program: Int, name: String): Int {
        val location = delegate.getUniformLocation(program, name)
        if (name == "rengDrapeHasDem") hasDemLocations[program] = location
        return location
    }
    override fun useProgram(program: Int) {
        currentProgram = program
        delegate.useProgram(program)
    }
    override fun uniform1i(location: Int, value: Int) {
        delegate.uniform1i(location, if (forceFlatDrape && hasDemLocations[currentProgram] == location) 0 else value)
    }
    override fun beginTransformFeedback(primitiveMode: Int) {
        captures += 1
        delegate.beginTransformFeedback(primitiveMode)
    }

    /** Set to make the next feedback pass report `GL_OUT_OF_MEMORY`, as a driver short of memory would. */
    var failNextFeedback: Boolean = false
    var failNextOutputAllocation: Boolean = false
    var outputAllocations: Int = 0
        private set
    private var injectedError: Int = GL_NO_ERROR
    override fun bufferData(target: Int, size: Int, data: ByteArray?, usage: Int) {
        if (target == GL_TRANSFORM_FEEDBACK_BUFFER && data == null && usage == GL_DYNAMIC_DRAW) {
            outputAllocations += 1
            if (failNextOutputAllocation) {
                failNextOutputAllocation = false
                injectedError = GL_OUT_OF_MEMORY
                // A failed allocation leaves the buffer's existing storage unchanged.
                return
            }
        }
        delegate.bufferData(target, size, data, usage)
    }
    override fun endTransformFeedback() {
        delegate.endTransformFeedback()
        if (failNextFeedback) {
            failNextFeedback = false
            injectedError = GL_OUT_OF_MEMORY
        }
    }
    override fun getError(): Int {
        val injected = injectedError
        if (injected != GL_NO_ERROR) {
            injectedError = GL_NO_ERROR
            return injected
        }
        return delegate.getError()
    }
}

private class DrapeReadbackTarget(val framebuffer: Int, val texture: Int)
private fun drapeReadbackTarget(binding: GlBinding): DrapeReadbackTarget {
    val names = IntArray(1)
    binding.genTextures(1, names)
    val texture = names[0]
    binding.bindTexture(GL_TEXTURE_2D, texture)
    binding.texStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, DRAPE_PIXELS, DRAPE_PIXELS)
    binding.genFramebuffers(1, names)
    val framebuffer = names[0]
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer)
    binding.framebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0)
    assertEquals(GL_FRAMEBUFFER_COMPLETE, binding.checkFramebufferStatus(GL_DRAW_FRAMEBUFFER))
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
    return DrapeReadbackTarget(framebuffer = framebuffer, texture = texture)
}

private fun drapeReadbackGeometry(outline: Boolean): Geometry {
    val halfLatitude = if (outline) 0.004 else 360.0 / 8192.0 * 0.7009
    val latitude = DRAPE_CAMERA.latitude - 360.0 / 8192.0 * 0.7009 / 64.0 / 3.0
    val longitude = DRAPE_CAMERA.unwrappedLongitude + 360.0 / 8192.0 / 64.0 / 2.0
    return Geometry(
        topLeft = Vector3(x = latitude + halfLatitude, y = longitude - 360.0 / 8192.0, z = 0.0),
        bottomRight = Vector3(x = latitude - halfLatitude, y = longitude + 360.0 / 8192.0, z = 0.0),
        altitudeMode = AltitudeMode.GROUND_RELATIVE,
        shaderPair = ShaderPair(
            vertexSource = """
                #version 300 es
                precision highp float;
                in vec3 aPosition;
                in vec2 aTexCoord;
                uniform mat4 uModelViewProjection;
                out vec2 uv;
                void main() {
                    uv = aTexCoord;
                    gl_Position = uModelViewProjection * vec4(aPosition, 1.0);
                }
            """.trimIndent(),
            fragmentSource = """
                #version 300 es
                precision highp float;
                in vec2 uv;
                out vec4 colour;
                void main() {
                    ${if (outline) "if (uv.y > 0.08 && uv.y < 0.92) discard;" else ""}
                    colour = vec4(1.0, 0.0, 1.0, 1.0);
                }
            """.trimIndent(),
        ),
    )
}

private const val DRAPE_PIXELS: Int = TERRAIN_FRAME_READBACK_PIXELS
private const val DRAPE_PIXEL_COUNT: Int = DRAPE_PIXELS * DRAPE_PIXELS
private const val DRAPE_DIFFERENCE_BUDGET: Int = DRAPE_PIXEL_COUNT * 3 / 100
private const val DRAPE_PITCHED_DEGREES: Double = 60.0

private val DRAPE_CAMERA: Camera = Camera(
    latitude = 45.4755, unwrappedLongitude = 8.6792, zoom = 13.0, bearing = 0.0, pitch = 0.0,
)
