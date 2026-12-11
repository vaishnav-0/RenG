package com.rohittp.reng.internal.gl

import com.rohittp.reng.PipelineStage
import com.rohittp.reng.RenGErrorCode
import com.rohittp.reng.ResourceKey
import com.rohittp.reng.ShaderPair
import com.rohittp.reng.ShaderValue
import com.rohittp.reng.internal.failure.FailureDescriptor
import com.rohittp.reng.internal.identity.ResourceKeyDeriver
import com.rohittp.reng.internal.shader.scanShaderProfile

/**
 * The prefix every name of [LINE_SHADER_PREAMBLE] and [LINE_VERTEX_SOURCE] shares, reserved against a
 * `Line3D`'s uniform and texture names (ADR 0099) on ADR 0071's reasoning.
 */
internal const val LINE_RESERVED_NAME_PREFIX: String = "rengLine"

/**
 * The clip-space `w` a line segment is trimmed to before it is extruded.
 *
 * RenG's projection puts the near plane at `w = 1` (one logical pixel, reverse-Z), and a vertex behind
 * it has a meaningless screen position: dividing by a negative `w` mirrors it through the centre of
 * the screen, which is how an unclipped screen-space line throws a triangle across the whole frame.
 * Trimming every segment to a hair in front of the plane first -- the three.js `LineMaterial` and
 * Cesium `PolylineCommon` recipe -- keeps every extruded vertex's divide positive. The margin is a
 * sixty-fourth of a logical pixel: far enough that `z <= w` survives rounding, near enough to be
 * invisible.
 */
private const val LINE_NEAR_W_GLSL: String = "1.015625"

/**
 * RenG's own vertex stage for every `Line3D` (ADR 0099). The consumer supplies only the fragment stage.
 *
 * Each vertex carries the point it belongs to ([LINE_POINT]), the other end of its segment
 * ([LINE_OTHER]), and the neighbour beyond its own point ([LINE_BEYOND]), all camera-relative logical
 * pixels projected on the CPU in `Double`; a role (`x`: 0 segment corner, 1 join centre, 2 join
 * incoming corner, 3 join outgoing corner, 4 cap centre, 5 cap rim; `y`: the side, or the cap angle;
 * `z`: whether the point is its segment's end, or its line's last point; `w`: whether a neighbour
 * exists); `(t, other t, h, other h)`, where `h` is the CPU's horizon clearance (positive where the
 * point is visible past the globe); and the two points' widths in logical pixels for a `Metres` width
 * (zero for `Pixels`).
 *
 * A segment is the part of `[start, end]` where `w >= LINE_NEAR_W` and `h >= 0`. Both are linear along
 * the segment -- clip `w` exactly, `h` by construction -- so the kept interval is two divisions, the
 * same in all four corners of the segment, which is why a segment is culled or trimmed whole and never
 * by halves. A trimmed end is butt; an untrimmed one with a neighbour is mitred while the mitre is
 * within the limit, and otherwise left square for the join triangle to bevel. The join triangle
 * degenerates exactly when the mitre applies, so a translucent line is blended once at a gentle corner.
 *
 * The width is `clamp(worldWidth * focal / w, minimum, maximum)` pixels -- a `Pixels` width passes the
 * same number as minimum and maximum -- and the offset is added in clip space scaled by `w`, so depth is
 * the centre line's.
 */
internal const val LINE_VERTEX_SOURCE: String =
    "#version 300 es\n" +
        "precision highp float;\n" +
        "layout(location = 0) in vec3 rengLinePoint;\n" +
        "layout(location = 1) in vec3 rengLineOther;\n" +
        "layout(location = 2) in vec3 rengLineBeyond;\n" +
        "layout(location = 3) in vec4 rengLineRole;\n" +
        "layout(location = 4) in vec4 rengLineScalars;\n" +
        "layout(location = 5) in vec2 rengLineWorldWidths;\n" +
        "uniform mat4 rengLineViewProjection;\n" +
        "uniform mat4 rengLineView;\n" +
        "uniform vec2 rengLineViewport;\n" +
        "uniform vec4 rengLineWidth;\n" +
        "out float rengLineT;\n" +
        "out float rengLineS;\n" +
        "out float rengLineWidthPixels;\n" +
        "out vec3 rengLineSideView;\n" +
        "out vec3 rengLineFacingView;\n" +
        "const float RENG_LINE_NEAR_W = $LINE_NEAR_W_GLSL;\n" +
        "const vec4 RENG_LINE_CULLED = vec4(2.0, 2.0, 2.0, 1.0);\n" +
        "vec2 rengLineScreen(vec4 c) { return c.xy / c.w * (0.5 * rengLineViewport); }\n" +
        "vec2 rengLinePerp(vec2 d) { return vec2(-d.y, d.x); }\n" +
        "vec4 rengLineNearTrim(vec4 from, vec4 to) {\n" +
        "    if (to.w >= RENG_LINE_NEAR_W) return to;\n" +
        "    return mix(from, to, (from.w - RENG_LINE_NEAR_W) / (from.w - to.w));\n" +
        "}\n" +
        "bool rengLineMiter(vec2 dIn, vec2 dOut, vec2 normal, out vec2 offset) {\n" +
        "    vec2 sum = dIn + dOut;\n" +
        "    if (dot(sum, sum) < 1.0e-12) return false;\n" +
        "    vec2 miter = rengLinePerp(normalize(sum));\n" +
        "    float along = dot(miter, normal);\n" +
        "    if (along <= 0.0) return false;\n" +
        "    float mitreLength = 1.0 / along;\n" +
        "    if (mitreLength > rengLineWidth.w) return false;\n" +
        "    offset = miter * mitreLength;\n" +
        "    return true;\n" +
        "}\n" +
        "void main() {\n" +
        "    float role = rengLineRole.x;\n" +
        "    vec4 cP = rengLineViewProjection * vec4(rengLinePoint, 1.0);\n" +
        "    vec4 cO = rengLineViewProjection * vec4(rengLineOther, 1.0);\n" +
        "    vec4 cN = rengLineViewProjection * vec4(rengLineBeyond, 1.0);\n" +
        "    float hP = rengLineScalars.z;\n" +
        "    float hO = rengLineScalars.w;\n" +
        "    vec4 clip = cP;\n" +
        "    vec2 offset = vec2(0.0);\n" +
        "    float side = 0.0;\n" +
        "    float t = rengLineScalars.x;\n" +
        "    float worldWidth = rengLineWorldWidths.x;\n" +
        "    vec3 tangent3 = rengLineOther - rengLinePoint;\n" +
        "    vec3 position3 = rengLinePoint;\n" +
        "    bool culled = false;\n" +
        "    if (role < 0.5) {\n" +
        "        bool isEnd = rengLineRole.z > 0.5;\n" +
        "        vec4 cS = isEnd ? cO : cP;\n" +
        "        vec4 cE = isEnd ? cP : cO;\n" +
        "        float hS = isEnd ? hO : hP;\n" +
        "        float hE = isEnd ? hP : hO;\n" +
        "        float lo = 0.0;\n" +
        "        float hi = 1.0;\n" +
        "        if (cS.w < RENG_LINE_NEAR_W) {\n" +
        "            if (cE.w < RENG_LINE_NEAR_W) culled = true;\n" +
        "            else lo = max(lo, (RENG_LINE_NEAR_W - cS.w) / (cE.w - cS.w));\n" +
        "        } else if (cE.w < RENG_LINE_NEAR_W) {\n" +
        "            hi = min(hi, (cS.w - RENG_LINE_NEAR_W) / (cS.w - cE.w));\n" +
        "        }\n" +
        "        if (hS < 0.0) {\n" +
        "            if (hE < 0.0) culled = true;\n" +
        "            else lo = max(lo, hS / (hS - hE));\n" +
        "        } else if (hE < 0.0) {\n" +
        "            hi = min(hi, hS / (hS - hE));\n" +
        "        }\n" +
        "        if (lo >= hi) culled = true;\n" +
        "        float u = isEnd ? hi : lo;\n" +
        "        bool trimmed = isEnd ? hi < 1.0 : lo > 0.0;\n" +
        "        if (trimmed) clip = mix(cS, cE, u);\n" +
        "        vec2 along = rengLineScreen(mix(cS, cE, hi)) - rengLineScreen(mix(cS, cE, lo));\n" +
        "        vec2 dir = dot(along, along) > 1.0e-12 ? normalize(along) : vec2(1.0, 0.0);\n" +
        "        vec2 normal = rengLinePerp(dir);\n" +
        "        side = rengLineRole.y;\n" +
        "        offset = normal;\n" +
        "        if (!trimmed && rengLineRole.w > 0.5) {\n" +
        "            vec2 toBeyond = rengLineScreen(rengLineNearTrim(cP, cN)) - rengLineScreen(cP);\n" +
        "            if (dot(toBeyond, toBeyond) > 1.0e-12) {\n" +
        "                vec2 beyond = normalize(toBeyond);\n" +
        "                vec2 mitred;\n" +
        "                if (rengLineMiter(isEnd ? dir : -beyond, isEnd ? beyond : dir, normal, mitred)) offset = mitred;\n" +
        "            }\n" +
        "        }\n" +
        "        offset *= side;\n" +
        "        float tS = isEnd ? rengLineScalars.y : rengLineScalars.x;\n" +
        "        float tE = isEnd ? rengLineScalars.x : rengLineScalars.y;\n" +
        "        float wS = isEnd ? rengLineWorldWidths.y : rengLineWorldWidths.x;\n" +
        "        float wE = isEnd ? rengLineWorldWidths.x : rengLineWorldWidths.y;\n" +
        "        vec3 pS = isEnd ? rengLineOther : rengLinePoint;\n" +
        "        vec3 pE = isEnd ? rengLinePoint : rengLineOther;\n" +
        "        t = mix(tS, tE, u);\n" +
        "        worldWidth = mix(wS, wE, u);\n" +
        "        tangent3 = pE - pS;\n" +
        "        position3 = mix(pS, pE, u);\n" +
        "    } else if (role < 3.5) {\n" +
        "        if (cP.w < RENG_LINE_NEAR_W || hP < 0.0) culled = true;\n" +
        "        vec2 p = rengLineScreen(cP);\n" +
        "        vec2 toIn = p - rengLineScreen(rengLineNearTrim(cP, cO));\n" +
        "        vec2 toOut = rengLineScreen(rengLineNearTrim(cP, cN)) - p;\n" +
        "        if (dot(toIn, toIn) <= 1.0e-12 || dot(toOut, toOut) <= 1.0e-12) culled = true;\n" +
        "        vec2 dIn = normalize(toIn);\n" +
        "        vec2 dOut = normalize(toOut);\n" +
        "        vec2 unused;\n" +
        "        if (dot(dIn + dOut, dIn + dOut) < 1.0e-12) culled = true;\n" +
        "        if (rengLineMiter(dIn, dOut, rengLinePerp(dIn), unused)) culled = true;\n" +
        "        float outer = dIn.x * dOut.y - dIn.y * dOut.x > 0.0 ? -1.0 : 1.0;\n" +
        "        if (role > 2.5) { offset = rengLinePerp(dOut) * outer; side = outer; }\n" +
        "        else if (role > 1.5) { offset = rengLinePerp(dIn) * outer; side = outer; }\n" +
        "        tangent3 = rengLineBeyond - rengLineOther;\n" +
        "    } else {\n" +
        "        if (cP.w < RENG_LINE_NEAR_W || hP < 0.0) culled = true;\n" +
        "        bool isLast = rengLineRole.z > 0.5;\n" +
        "        vec2 toOther = rengLineScreen(rengLineNearTrim(cP, cO)) - rengLineScreen(cP);\n" +
        "        vec2 inward = dot(toOther, toOther) > 1.0e-12 ? normalize(toOther) : vec2(-1.0, 0.0);\n" +
        "        vec2 dir = isLast ? -inward : inward;\n" +
        "        if (role > 4.5) {\n" +
        "            float angle = rengLineRole.y;\n" +
        "            offset = cos(angle) * rengLinePerp(dir) - sin(angle) * inward;\n" +
        "            side = cos(angle);\n" +
        "        }\n" +
        "        tangent3 = isLast ? rengLinePoint - rengLineOther : rengLineOther - rengLinePoint;\n" +
        "    }\n" +
        "    if (culled) {\n" +
        "        gl_Position = RENG_LINE_CULLED;\n" +
        "        rengLineT = 0.0;\n" +
        "        rengLineS = 0.0;\n" +
        "        rengLineWidthPixels = 0.0;\n" +
        "        rengLineSideView = vec3(1.0, 0.0, 0.0);\n" +
        "        rengLineFacingView = vec3(0.0, 0.0, 1.0);\n" +
        "        return;\n" +
        "    }\n" +
        "    float pixels = clamp(worldWidth * rengLineWidth.z / clip.w, rengLineWidth.x, rengLineWidth.y);\n" +
        "    gl_Position = vec4(clip.xy + offset * (pixels / rengLineViewport) * clip.w, clip.z, clip.w);\n" +
        "    vec3 viewPosition = (rengLineView * vec4(position3, 1.0)).xyz;\n" +
        "    vec3 toEye = dot(viewPosition, viewPosition) > 0.0 ? normalize(-viewPosition) : vec3(0.0, 0.0, 1.0);\n" +
        "    vec3 viewTangent = mat3(rengLineView) * tangent3;\n" +
        "    viewTangent = dot(viewTangent, viewTangent) > 0.0 ? normalize(viewTangent) : vec3(1.0, 0.0, 0.0);\n" +
        "    vec3 sideways = cross(toEye, viewTangent);\n" +
        "    rengLineSideView = dot(sideways, sideways) > 1.0e-12 ? normalize(sideways) : vec3(1.0, 0.0, 0.0);\n" +
        "    vec3 facing = toEye - dot(toEye, viewTangent) * viewTangent;\n" +
        "    rengLineFacingView = dot(facing, facing) > 1.0e-12 ? normalize(facing) : toEye;\n" +
        "    rengLineT = t;\n" +
        "    rengLineS = side;\n" +
        "    rengLineWidthPixels = pixels;\n" +
        "}\n"

/**
 * What RenG inserts after a consumer line program's `#version` line (ADR 0099), and the whole of the
 * interface it promises that program. Every line ends in LF and none is a directive, so the source
 * stays a Shader Profile whose directive is the consumer's own first one.
 */
internal const val LINE_SHADER_PREAMBLE: String =
    "precision highp float;\n" +
        "in float rengLineT;\n" +
        "in float rengLineS;\n" +
        "in float rengLineWidthPixels;\n" +
        "in vec3 rengLineSideView;\n" +
        "in vec3 rengLineFacingView;\n" +
        "uniform int rengLineEmissionPass;\n" +
        "uniform float rengLineLengthMetres;\n" +
        "uniform vec3 rengLineLightDirectionView;\n" +
        "uniform float rengLineAmbient;\n" +
        "uniform float rengLineDiffuse;\n" +
        "uniform float rengLineLightingPresent;\n" +
        "bool rengLineHasLighting() {\n" +
        "    return rengLineLightingPresent > 0.5;\n" +
        "}\n" +
        "float rengLineEdgeDistancePixels() {\n" +
        "    return (1.0 - min(abs(rengLineS), 1.0)) * 0.5 * rengLineWidthPixels;\n" +
        "}\n" +
        "float rengLineCoverage() {\n" +
        "    return clamp(rengLineEdgeDistancePixels() + 0.5, 0.0, 1.0);\n" +
        "}\n" +
        "vec3 rengLineNormalView() {\n" +
        "    float rengLineAcross = clamp(rengLineS, -1.0, 1.0);\n" +
        "    vec3 rengLineSide = normalize(rengLineSideView);\n" +
        "    vec3 rengLineFacing = normalize(rengLineFacingView);\n" +
        "    return normalize(rengLineSide * rengLineAcross +\n" +
        "        rengLineFacing * sqrt(max(1.0 - rengLineAcross * rengLineAcross, 0.0)));\n" +
        "}\n" +
        "float rengLineShade() {\n" +
        "    return rengLineAmbient +\n" +
        "        rengLineDiffuse * max(dot(rengLineNormalView(), rengLineLightDirectionView), 0.0);\n" +
        "}\n"

/**
 * [fragmentSource] with [LINE_SHADER_PREAMBLE] inserted on the line after its `#version 300 es`
 * directive, or `null` when it is not a Shader Profile at all; as [composeStickerFragmentSource].
 */
internal fun composeLineFragmentSource(fragmentSource: String): String? {
    val plan = scanShaderProfile(fragmentSource) ?: return null
    val end = plan.directiveEndExclusiveUtf16
    return fragmentSource.substring(0, end) + "\n" + LINE_SHADER_PREAMBLE.removeSuffix("\n") +
        fragmentSource.substring(end)
}

/** The pair a consumer line program is keyed by under [InternalPipelineRole.CONSUMER_LINE]. */
internal fun consumerLineShaderPair(fragmentSource: String): ShaderPair =
    ShaderPair(vertexSource = LINE_VERTEX_SOURCE, fragmentSource = fragmentSource)

internal const val LINE_VERTEX_COMPONENT_COUNT: Int = 19
private const val LINE_STRIDE_BYTES: Int = LINE_VERTEX_COMPONENT_COUNT * Float.SIZE_BYTES

/** One attribute of [LINE_VERTEX_SOURCE]: its location, component count and float offset in a vertex. */
private class LineAttribute(val location: Int, val components: Int, val offsetFloats: Int)

private val LINE_ATTRIBUTES: List<LineAttribute> = listOf(
    LineAttribute(location = 0, components = 3, offsetFloats = 0),
    LineAttribute(location = 1, components = 3, offsetFloats = 3),
    LineAttribute(location = 2, components = 3, offsetFloats = 6),
    LineAttribute(location = 3, components = 4, offsetFloats = 9),
    LineAttribute(location = 4, components = 4, offsetFloats = 13),
    LineAttribute(location = 5, components = 2, offsetFloats = 17),
)

/**
 * One compiled consumer line program, with the vertex array and buffer every draw of it refills.
 * Locations are negative where the linked program dropped a name, and are then never set (ADR 0008).
 */
internal class LinePipeline(
    val key: ResourceKey,
    override val program: Int,
    val vertexArray: Int,
    val vertexBuffer: Int,
    val viewProjectionLocation: Int,
    val viewLocation: Int,
    val viewportLocation: Int,
    val widthLocation: Int,
    val emissionPassLocation: Int,
    val lengthMetresLocation: Int,
    val lightDirectionLocation: Int,
    val ambientLocation: Int,
    val diffuseLocation: Int,
    val lightingPresentLocation: Int,
    val resolutionLocation: Int,
    val frameIndexLocation: Int,
    override val consumerShadow: ConsumerValueShadow,
) : ShadowedConsumerProgram {
    private val consumerLocations: MutableMap<String, Int> = HashMap()

    override val uniformNameOrder: ConsumerNameOrder = ConsumerNameOrder()
    override val textureNameOrder: ConsumerNameOrder = ConsumerNameOrder()

    override fun consumerLocation(binding: GlBinding, name: String): Int {
        consumerLocations[name]?.let { return it }
        val location = binding.getUniformLocation(program, name)
        if (location >= 0) consumerLocations[name] = location
        return location
    }

    /** Reused across draws and grown by doubling, for [GeometryPipeline]'s reason. */
    private var vertexScratch: ByteArray = ByteArray(0)

    val vertexBytes: ByteArray get() = vertexScratch

    fun packVertexBytes(values: FloatArray, floatCount: Int): Int {
        val byteCount = floatCount * Float.SIZE_BYTES
        if (vertexScratch.size < byteCount) vertexScratch = ByteArray(grownScratchSize(vertexScratch.size, byteCount))
        writeLittleEndianFloats(values, vertexScratch, floatCount)
        return byteCount
    }
}

internal sealed interface LinePipelineResult {
    data class Created(val pipeline: LinePipeline) : LinePipelineResult

    data class Failed(val failure: FailureDescriptor) : LinePipelineResult
}

/**
 * Compiles [fragmentSource], with [LINE_SHADER_PREAMBLE] inserted, against [LINE_VERTEX_SOURCE],
 * reporting a failure as the consumer's, as [createConsumerStickerPipeline] does.
 */
internal fun createLinePipeline(
    binding: GlBinding,
    dialect: ShaderDialect,
    cache: GlProgramCache,
    fragmentSource: String,
    deriver: ResourceKeyDeriver = ResourceKeyDeriver(),
): LinePipelineResult {
    val key = deriver.internalPipeline(InternalPipelineRole.CONSUMER_LINE, consumerLineShaderPair(fragmentSource)).key
    val vertexPlan = scanShaderProfile(LINE_VERTEX_SOURCE)
        ?: return LinePipelineResult.Failed(glOperationFailure(PipelineStage.GPU_RESOURCE, key))
    val fragmentPlan = composeLineFragmentSource(fragmentSource)?.let(::scanShaderProfile)
        ?: return LinePipelineResult.Failed(
            shaderProgramFailure(RenGErrorCode.SHADER_COMPILE_FAILED, key, consumerAuthored = true),
        )
    val program = when (
        val result = cache.getOrCompile(binding, dialect, key, vertexPlan, fragmentPlan, consumerAuthored = true)
    ) {
        is GlProgramResult.Linked -> result.program
        is GlProgramResult.Failed -> return LinePipelineResult.Failed(result.failure)
    }

    val names = IntArray(1)
    binding.genVertexArrays(1, names)
    val vertexArray = names[0]
    binding.genBuffers(1, names)
    val vertexBuffer = names[0]
    binding.bindVertexArray(vertexArray)
    binding.bindBuffer(GL_ARRAY_BUFFER, vertexBuffer)
    for (attribute in LINE_ATTRIBUTES) {
        binding.enableVertexAttribArray(attribute.location)
        binding.vertexAttribPointer(
            attribute.location,
            attribute.components,
            GL_FLOAT,
            false,
            LINE_STRIDE_BYTES,
            attribute.offsetFloats * Float.SIZE_BYTES,
        )
    }

    fun location(name: String): Int = binding.getUniformLocation(program, name)
    return LinePipelineResult.Created(
        LinePipeline(
            key = key,
            program = program,
            vertexArray = vertexArray,
            vertexBuffer = vertexBuffer,
            viewProjectionLocation = location("rengLineViewProjection"),
            viewLocation = location("rengLineView"),
            viewportLocation = location("rengLineViewport"),
            widthLocation = location("rengLineWidth"),
            emissionPassLocation = location(UNIFORM_LINE_EMISSION_PASS),
            lengthMetresLocation = location("rengLineLengthMetres"),
            lightDirectionLocation = location("rengLineLightDirectionView"),
            ambientLocation = location("rengLineAmbient"),
            diffuseLocation = location("rengLineDiffuse"),
            lightingPresentLocation = location("rengLineLightingPresent"),
            resolutionLocation = location(UNIFORM_RESOLUTION),
            frameIndexLocation = location(UNIFORM_FRAME_INDEX),
            consumerShadow = cache.consumerShadow(key),
        ),
    )
}

internal fun deleteLinePipeline(binding: GlBinding, cache: GlProgramCache, pipeline: LinePipeline) {
    binding.deleteVertexArrays(1, intArrayOf(pipeline.vertexArray))
    binding.deleteBuffers(1, intArrayOf(pipeline.vertexBuffer))
    cache.remove(pipeline.key)?.let { binding.deleteProgram(it) }
}

/** `1` only while an emissive line is redrawn into the frame's emission image (ADR 0099). */
internal const val UNIFORM_LINE_EMISSION_PASS: String = "rengLineEmissionPass"

/**
 * What every line in one frame is drawn with: the camera's matrices, the output size, the focal length
 * that turns a logical-pixel width at depth `w` into pixels, and the light its models receive.
 */
internal class LineFrame(
    val viewProjection: FloatArray,
    val view: FloatArray,
    val viewportWidth: Float,
    val viewportHeight: Float,
    val focalLogicalPixels: Float,
    val light: ModelLight,
    val lightingPresent: Boolean,
    val frameIndex: Long,
)

/**
 * Draws one line's [mesh] with [pipeline]. Every uniform is set only where the program declared it;
 * consumer values bind exactly as a Geometry's do, or are replayed for an emission redraw.
 */
internal fun drawLine(
    binding: GlBinding,
    pipeline: LinePipeline,
    mesh: LineMesh,
    frame: LineFrame,
    consumerUniforms: Map<String, ShaderValue>,
    consumerTextures: Map<String, Int>,
    emissionPass: Int = 0,
    consumerReplay: EmitterConsumerValues? = null,
) {
    if (mesh.vertexCount == 0) return
    binding.useProgram(pipeline.program)
    binding.bindVertexArray(pipeline.vertexArray)
    binding.bindBuffer(GL_ARRAY_BUFFER, pipeline.vertexBuffer)
    val byteCount = pipeline.packVertexBytes(mesh.vertices, mesh.vertexCount * LINE_VERTEX_COMPONENT_COUNT)
    binding.bufferData(GL_ARRAY_BUFFER, byteCount, pipeline.vertexBytes, GL_DYNAMIC_DRAW)

    if (pipeline.viewProjectionLocation >= 0) {
        binding.uniformMatrix4fv(pipeline.viewProjectionLocation, 1, false, frame.viewProjection)
    }
    if (pipeline.viewLocation >= 0) binding.uniformMatrix4fv(pipeline.viewLocation, 1, false, frame.view)
    if (pipeline.viewportLocation >= 0) {
        binding.uniform2f(pipeline.viewportLocation, frame.viewportWidth, frame.viewportHeight)
    }
    if (pipeline.widthLocation >= 0) {
        binding.uniform4f(
            pipeline.widthLocation,
            mesh.minimumPixels,
            mesh.maximumPixels,
            frame.focalLogicalPixels,
            mesh.miterLimit,
        )
    }
    if (pipeline.emissionPassLocation >= 0) binding.uniform1i(pipeline.emissionPassLocation, emissionPass)
    if (pipeline.lengthMetresLocation >= 0) binding.uniform1f(pipeline.lengthMetresLocation, mesh.lengthMetres)
    if (pipeline.lightDirectionLocation >= 0) {
        val direction = frame.light.directionCameraSpace
        binding.uniform3f(pipeline.lightDirectionLocation, direction[0], direction[1], direction[2])
    }
    if (pipeline.ambientLocation >= 0) binding.uniform1f(pipeline.ambientLocation, frame.light.ambient)
    if (pipeline.diffuseLocation >= 0) binding.uniform1f(pipeline.diffuseLocation, frame.light.diffuse)
    if (pipeline.lightingPresentLocation >= 0) {
        binding.uniform1f(pipeline.lightingPresentLocation, if (frame.lightingPresent) 1f else 0f)
    }
    if (pipeline.resolutionLocation >= 0) {
        binding.uniform2f(pipeline.resolutionLocation, frame.viewportWidth, frame.viewportHeight)
    }
    if (pipeline.frameIndexLocation >= 0) binding.uniform1ui(pipeline.frameIndexLocation, frame.frameIndex.toInt())

    if (consumerReplay != null) {
        replayConsumerValues(binding, pipeline, consumerReplay)
    } else {
        bindConsumerValues(binding, pipeline, consumerUniforms, consumerTextures)
    }
    binding.drawArrays(GL_TRIANGLES, 0, mesh.vertexCount)
}

/** Restores the documented emission flag after an emission redraw has finished. */
internal fun endLineEmissionPass(binding: GlBinding, pipeline: LinePipeline) {
    if (pipeline.emissionPassLocation < 0) return
    binding.useProgram(pipeline.program)
    binding.uniform1i(pipeline.emissionPassLocation, 0)
}
