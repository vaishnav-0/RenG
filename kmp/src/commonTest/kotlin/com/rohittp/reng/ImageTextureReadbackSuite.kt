package com.rohittp.reng

import com.rohittp.reng.internal.gl.GL_BLEND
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
import com.rohittp.reng.internal.gl.ShaderDialect
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

internal const val IMAGE_TEXTURE_READBACK_PIXELS: Int = 128

/**
 * ADR 0115 on a real driver: a picture drawn smaller than it was made is filtered, not point-sampled.
 *
 * The fixture is a 120-texel checkerboard of one-texel cells drawn about 45 pixels across, so every
 * output pixel covers about 2.7 texels a side. Its box average -- the reference downsample -- is flat
 * mid grey, so any pixel far from grey is aliasing: a sample that skipped texels and landed on one
 * cell. The claims:
 *
 * - **A Geometry's image texture** ([Geometry.imageTextures]) reads back flat grey everywhere inside.
 * - **The same Geometry naming it as data** (the default) aliases: nearest sampling lands each pixel
 *   on black or white. This is the control that proves the fixture measures minification, not the
 *   frame: if it read grey too, the first claim would say nothing.
 * - **A sticker** drawn at the same size reads back flat grey: its own image is mipmapped too.
 * - **Premultiplied, then averaged.** One-texel columns of opaque blue and fully transparent red read
 *   back as half-covered blue with no red: the chain is built from premultiplied texels, so a
 *   transparent texel's colour never reaches the result.
 */
internal fun runImageTextureReadbackSuite(
    binding: GlBinding,
    probe: RenderContextProbe,
    dialect: ShaderDialect,
) {
    val target = createImageTextureReadbackTarget(binding)
    val renderer = createRenderer(
        RendererConfiguration(
            outputPixelSize = OutputPixelSize(IMAGE_TEXTURE_READBACK_PIXELS, IMAGE_TEXTURE_READBACK_PIXELS),
            transport = ImageTextureTransport(),
            store = RecordingStyleStore(),
            basemapStyle = null,
        ),
        binding,
        probe,
    )
    val failures = ImageTextureCollectedFailures()
    var frameIndex = 0L
    try {
        val renderTarget = renderer.mintRenderTarget(FramebufferName(target.toUInt()))
        fun drawFrame(plan: FramePlan): IntArray = clearDrawAndRead(binding, renderer, target, renderTarget, plan)

        failures.run("a geometry image texture minifies to its box average") {
            val frame = drawFrame(geometryPlan(frameIndex++, CHECKER_URL, picture = true))
            val measure = frame.measureInterior(GREY)
            println("RenG image texture readback: dialect=$dialect case=geometry picture $measure")
            measure.requireMinified()
            assertTrue(
                measure.worstDeviation <= TOLERANCE,
                "a minified picture must read the checkerboard's grey within $TOLERANCE, was $measure",
            )
        }

        failures.run("control: the same texture as data aliases") {
            val frame = drawFrame(geometryPlan(frameIndex++, CHECKER_URL, picture = false))
            val measure = frame.measureInterior(GREY)
            println("RenG image texture readback: dialect=$dialect case=geometry data $measure")
            measure.requireMinified()
            assertTrue(
                measure.farPixels * 4 >= measure.pixels,
                "nearest sampling must leave most pixels far from grey, or the fixture measures nothing: $measure",
            )
        }

        failures.run("a minified sticker image minifies to its box average") {
            val frame = drawFrame(stickerPlan(frameIndex++))
            val measure = frame.measureInterior(GREY)
            println("RenG image texture readback: dialect=$dialect case=sticker $measure")
            measure.requireMinified()
            assertTrue(
                measure.worstDeviation <= TOLERANCE,
                "a minified sticker must read the checkerboard's grey within $TOLERANCE, was $measure",
            )
        }

        failures.run("a picture's chain is built from premultiplied texels") {
            val frame = drawFrame(geometryPlan(frameIndex++, COLUMNS_URL, picture = true))
            val measure = frame.measureInterior(HALF_BLUE)
            println("RenG image texture readback: dialect=$dialect case=premultiplied columns $measure")
            measure.requireMinified()
            assertTrue(
                measure.worstDeviation <= TOLERANCE,
                "transparent red between opaque blue must read ${HALF_BLUE.contentToString()} within " +
                    "$TOLERANCE, with no red, was $measure",
            )
        }
    } finally {
        renderer.close()
        binding.deleteFramebuffers(1, intArrayOf(target))
    }
    failures.throwIfAny()
}

// ---------------------------------------------------------------------------------------------
// Plans
// ---------------------------------------------------------------------------------------------

private const val CENTRE_LATITUDE: Double = 10.0
private const val CENTRE_LONGITUDE: Double = 20.0

/** About 45 logical pixels a side at zoom 9: inside the frame, which Apple's software renderer needs. */
private const val HALF_SIDE_DEGREES: Double = 0.03

private fun camera(): Camera = Camera(CENTRE_LATITUDE, CENTRE_LONGITUDE, 9.0, 0.0, 0.0)

private fun geometryPlan(frameIndex: Long, url: String, picture: Boolean): FramePlan = FramePlan(
    frameIndex = frameIndex,
    camera = camera(),
    drawBasemap = false,
    drawLabels = false,
    geometries = listOf(
        Geometry(
            topLeft = Vector3(CENTRE_LATITUDE + HALF_SIDE_DEGREES, CENTRE_LONGITUDE - HALF_SIDE_DEGREES, 0.0),
            bottomRight = Vector3(CENTRE_LATITUDE - HALF_SIDE_DEGREES, CENTRE_LONGITUDE + HALF_SIDE_DEGREES, 0.0),
            shaderPair = ShaderPair(PICTURE_VERTEX, PICTURE_FRAGMENT),
            textures = mapOf("uPicture" to ResourceLocator(url)),
            imageTextures = if (picture) setOf("uPicture") else emptySet(),
        ),
    ),
)

private fun stickerPlan(frameIndex: Long): FramePlan = FramePlan(
    frameIndex = frameIndex,
    camera = camera(),
    drawBasemap = false,
    drawLabels = false,
    stickers = listOf(
        Sticker(
            placement = Placement(
                positionMode = AnchoringMode.SCREEN,
                position = Vector3(64.0, 64.0, 0.0),
                rotationMode = AnchoringMode.SCREEN,
                rotation = Vector3(0.0, 0.0, 0.0),
                scaleMode = AnchoringMode.SCREEN,
                scale = 45.0 / PICTURE_SIDE,
            ),
            image = ResourceLocator(CHECKER_URL),
        ),
    ),
)

private const val PICTURE_VERTEX: String =
    "#version 300 es\n" +
        "in vec3 aPosition;\n" +
        "in vec2 aTexCoord;\n" +
        "uniform mat4 uModelViewProjection;\n" +
        "out vec2 pictureUv;\n" +
        "void main() {\n" +
        "    pictureUv = aTexCoord;\n" +
        "    gl_Position = uModelViewProjection * vec4(aPosition, 1.0);\n" +
        "}\n"

/** The texel as sampled: premultiplied for a picture, as the stored bytes for data. */
private const val PICTURE_FRAGMENT: String =
    "#version 300 es\n" +
        "precision highp float;\n" +
        "uniform sampler2D uPicture;\n" +
        "in vec2 pictureUv;\n" +
        "out vec4 colour;\n" +
        "void main() { colour = texture(uPicture, pictureUv); }\n"

// ---------------------------------------------------------------------------------------------
// Measurement
// ---------------------------------------------------------------------------------------------

/** Half the 0..255 range, either side of which the box average of black and white rounds. */
private val GREY: IntArray = intArrayOf(128, 128, 128, 255)

/** Opaque blue averaged with transparent, premultiplied: half blue at half coverage, no red. */
private val HALF_BLUE: IntArray = intArrayOf(0, 0, 128, 128)

/** Trilinear filtering of a flat level is flat; this leaves room for the level blend's rounding. */
private const val TOLERANCE: Int = 16

/** A pixel this far from the reference sat on one cell: what a nearest sample of the checker reads. */
private const val FAR: Int = 48

private class InteriorMeasure(
    val pixels: Int,
    val widthPixels: Int,
    val worstDeviation: Int,
    val farPixels: Int,
) {
    fun requireMinified() {
        assertTrue(pixels > 400, "the picture must cover pixels to measure it, covered $pixels")
        assertTrue(
            widthPixels * 2 <= PICTURE_SIDE,
            "the picture must be drawn at most half its size to be minified, was $widthPixels pixels wide",
        )
    }

    override fun toString(): String =
        "interiorPixels=$pixels width=$widthPixels worstDeviation=$worstDeviation farPixels=$farPixels"
}

/**
 * Compares every drawn pixel at least two pixels inside the drawn box with [expected], channel by
 * channel: the edge rows are a coverage ramp, not the picture.
 */
private fun IntArray.measureInterior(expected: IntArray): InteriorMeasure {
    val side = IMAGE_TEXTURE_READBACK_PIXELS
    var minX = side
    var minY = side
    var maxX = -1
    var maxY = -1
    for (y in 0 until side) {
        for (x in 0 until side) {
            if ((0 until 4).any { this[(y * side + x) * 4 + it] != 0 }) {
                minX = minOf(minX, x)
                minY = minOf(minY, y)
                maxX = maxOf(maxX, x)
                maxY = maxOf(maxY, y)
            }
        }
    }
    if (maxX < 0) return InteriorMeasure(0, 0, 0, 0)
    var pixels = 0
    var worst = 0
    var far = 0
    for (y in minY + 2..maxY - 2) {
        for (x in minX + 2..maxX - 2) {
            val offset = (y * side + x) * 4
            val deviation = (0 until 4).maxOf { abs(this[offset + it] - expected[it]) }
            pixels += 1
            worst = maxOf(worst, deviation)
            if (deviation >= FAR) far += 1
        }
    }
    return InteriorMeasure(pixels, maxX - minX + 1, worst, far)
}

// ---------------------------------------------------------------------------------------------
// Readback
// ---------------------------------------------------------------------------------------------

private fun clearDrawAndRead(
    binding: GlBinding,
    renderer: Renderer,
    targetFramebuffer: Int,
    renderTarget: RenderTarget,
    plan: FramePlan,
): IntArray {
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFramebuffer)
    binding.disable(GL_BLEND)
    binding.disable(GL_SCISSOR_TEST)
    binding.colorMask(true, true, true, true)
    binding.viewport(0, 0, IMAGE_TEXTURE_READBACK_PIXELS, IMAGE_TEXTURE_READBACK_PIXELS)
    binding.clearColor(0f, 0f, 0f, 0f)
    binding.clear(GL_COLOR_BUFFER_BIT)
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)

    runBlocking { renderer.prepare(plan) }.use { renderer.draw(it, renderTarget) }

    val bytes = ByteArray(IMAGE_TEXTURE_READBACK_PIXELS * IMAGE_TEXTURE_READBACK_PIXELS * 4)
    binding.bindFramebuffer(GL_READ_FRAMEBUFFER, targetFramebuffer)
    binding.readBuffer(GL_COLOR_ATTACHMENT0)
    binding.pixelStorei(GL_PACK_ALIGNMENT, 1)
    binding.readPixels(
        0, 0, IMAGE_TEXTURE_READBACK_PIXELS, IMAGE_TEXTURE_READBACK_PIXELS, GL_RGBA, GL_UNSIGNED_BYTE, bytes,
    )
    binding.bindFramebuffer(GL_READ_FRAMEBUFFER, 0)
    return IntArray(bytes.size) { bytes[it].toInt() and 0xff }
}

private fun createImageTextureReadbackTarget(binding: GlBinding): Int {
    val names = IntArray(1)
    binding.genTextures(1, names)
    val texture = names[0]
    binding.bindTexture(GL_TEXTURE_2D, texture)
    binding.texStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, IMAGE_TEXTURE_READBACK_PIXELS, IMAGE_TEXTURE_READBACK_PIXELS)
    binding.genFramebuffers(1, names)
    val framebuffer = names[0]
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer)
    binding.framebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0)
    assertEquals(
        GL_FRAMEBUFFER_COMPLETE,
        binding.checkFramebufferStatus(GL_DRAW_FRAMEBUFFER),
        "the image texture readback target must be complete",
    )
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
    return framebuffer
}

private class ImageTextureCollectedFailures {
    private val failures = ArrayList<String>()

    fun run(name: String, block: () -> Unit) {
        try {
            block()
        } catch (failure: Throwable) {
            failures += "$name: ${failure.message ?: failure::class.simpleName}"
        }
    }

    fun throwIfAny() {
        if (failures.isNotEmpty()) {
            throw AssertionError(failures.joinToString(prefix = "Image texture readback failures:\n", separator = "\n"))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Fixture images
// ---------------------------------------------------------------------------------------------

private class ImageTextureTransport : Transport {
    override suspend fun execute(request: TransportRequest): TransportResponse {
        val body = when (request.locator.value) {
            CHECKER_URL -> CHECKER_PNG
            COLUMNS_URL -> COLUMNS_PNG
            else -> error("unexpected image texture locator")
        }
        return TransportResponse(
            statusCode = 200,
            body = body,
            metadata = TransportResponseMetadata(contentType = "image/png"),
        )
    }
}

private const val CHECKER_URL: String = "https://pictures.example/checker.png"
private const val COLUMNS_URL: String = "https://pictures.example/columns.png"

/** Even, so every level of the chain averages whole pairs of cells. */
private const val PICTURE_SIDE: Int = 120

/** One-texel cells of opaque black and white. */
private val CHECKER_PNG: ByteArray = picturePng { x, y ->
    if ((x + y) % 2 == 0) intArrayOf(0, 0, 0, 255) else intArrayOf(255, 255, 255, 255)
}

/** One-texel columns of opaque blue and fully transparent red: red that only an unpremultiplied average shows. */
private val COLUMNS_PNG: ByteArray = picturePng { x, _ ->
    if (x % 2 == 0) intArrayOf(0, 0, 255, 255) else intArrayOf(255, 0, 0, 0)
}

/** A [PICTURE_SIDE]-square truecolour-with-alpha PNG, one stored (uncompressed) deflate block. */
private fun picturePng(texel: (Int, Int) -> IntArray): ByteArray {
    val side = PICTURE_SIDE
    val payload = ByteArray(side * (1 + side * 4))
    var offset = 0
    for (y in 0 until side) {
        payload[offset++] = 0
        for (x in 0 until side) {
            texel(x, y).forEach { payload[offset++] = it.toByte() }
        }
    }
    check(payload.size <= 0xffff) { "one stored deflate block holds at most 65535 bytes" }
    val zlib = ArrayList<Byte>()
    zlib += 0x78
    zlib += 0x01
    zlib += 1
    zlib += (payload.size and 0xff).toByte()
    zlib += (payload.size ushr 8).toByte()
    zlib += (payload.size.inv() and 0xff).toByte()
    zlib += ((payload.size.inv() ushr 8) and 0xff).toByte()
    payload.forEach { zlib += it }
    var a = 1L
    var b = 0L
    for (byte in payload) {
        a = (a + (byte.toInt() and 0xff)) % 65521
        b = (b + a) % 65521
    }
    val adler = (b shl 16) or a
    for (shift in listOf(24, 16, 8, 0)) zlib += (adler ushr shift).toByte()

    val header = ByteArray(13)
    writeBigEndian(header, 0, side.toLong())
    writeBigEndian(header, 4, side.toLong())
    header[8] = 8
    header[9] = 6
    return byteArrayOf(-0x77, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
        pngChunk("IHDR", header) + pngChunk("IDAT", zlib.toByteArray()) + pngChunk("IEND", ByteArray(0))
}

private fun pngChunk(kind: String, payload: ByteArray): ByteArray {
    val kindBytes = kind.encodeToByteArray()
    val length = ByteArray(4).also { writeBigEndian(it, 0, payload.size.toLong()) }
    val crc = ByteArray(4).also { writeBigEndian(it, 0, crc32(kindBytes + payload)) }
    return length + kindBytes + payload + crc
}

private fun writeBigEndian(target: ByteArray, offset: Int, value: Long) {
    for (index in 0 until 4) target[offset + index] = (value ushr (24 - 8 * index)).toByte()
}

private fun crc32(bytes: ByteArray): Long {
    var crc = 0xffffffffL
    for (byte in bytes) {
        crc = crc xor (byte.toLong() and 0xff)
        repeat(8) { crc = if (crc and 1L != 0L) (crc ushr 1) xor 0xedb88320L else crc ushr 1 }
    }
    return crc xor 0xffffffffL
}
