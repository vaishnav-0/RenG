package com.rohittp.reng.internal.gl

/**
 * ADR 0102: the copy of the frame's depth a billboard's vertex stage reads at its own anchor.
 *
 * A camera-facing map-anchored sticker -- a billboard -- in a frame whose displaced ground writes
 * depth (ADR 0039) is hidden or drawn **as a whole**, by what that depth says at its anchor's pixel,
 * instead of being depth-tested fragment by fragment against a surface it was never part of. The
 * test needs the scene's depth where the anchor lands, and a depth attachment cannot be sampled while
 * it is the bound draw target, so [captureStickerAnchorDepth] blits the surface's depth into this
 * texture right before a run of stickers that needs it.
 *
 * One full-size `GL_DEPTH_COMPONENT24` texture, the surface's own depth format, so the blit is a
 * format-identical copy that GLES 3.0 and desktop GL 3.3 both allow; allocated on the first frame
 * that needs it, never resized, because the output size is fixed at setup (ADR 0012).
 */
internal class StickerAnchorDepthTarget(
    val framebuffer: Int,
    val texture: Int,
    val width: Int,
    val height: Int,
)

/**
 * The texture unit the copy is bound to while stickers draw. The image is unit zero and a consumer
 * sticker program's textures are units one to [MAXIMUM_STICKER_SHADER_TEXTURES], so this is the
 * first unit no sticker program uses for anything else, and below GLES 3.0's guaranteed sixteen.
 */
internal const val STICKER_ANCHOR_DEPTH_TEXTURE_UNIT: Int = MAXIMUM_STICKER_SHADER_TEXTURES + 1

internal const val STICKER_ANCHOR_DEPTH_UNIFORM_NAME: String = "rengStickerAnchorDepth"
internal const val STICKER_ANCHOR_DEPTH_TEST_UNIFORM_NAME: String = "rengStickerAnchorDepthTest"

/**
 * Allocates the copy, or returns `null` when the context refuses it -- the frame then draws its
 * billboards as ADR 0039 left them, cut by the displaced ground, rather than failing.
 */
internal fun createStickerAnchorDepthTarget(binding: GlBinding, width: Int, height: Int): StickerAnchorDepthTarget? {
    GlErrorQueue.drainOnEntry(binding)
    val names = IntArray(1)
    binding.genTextures(1, names)
    val texture = names[0]
    binding.bindTexture(GL_TEXTURE_2D, texture)
    binding.texStorage2D(GL_TEXTURE_2D, 1, GL_DEPTH_COMPONENT24, width, height)
    // A depth texture is not filterable in GLES 3.0; NEAREST keeps it complete, and texelFetch reads
    // it without filtering anyway.
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
    binding.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    binding.genFramebuffers(1, names)
    val framebuffer = names[0]
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer)
    binding.framebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, texture, 0)
    // No colour attachment, so no draw buffer: a desktop context before 4.1 calls a framebuffer whose
    // draw buffer names a missing attachment incomplete.
    binding.drawBuffers(1, intArrayOf(GL_NONE))
    val status = binding.checkFramebufferStatus(GL_DRAW_FRAMEBUFFER)
    val error = GlErrorQueue.firstOwnError(binding)
    if (status != GL_FRAMEBUFFER_COMPLETE || error != GL_NO_ERROR) {
        binding.deleteFramebuffers(1, intArrayOf(framebuffer))
        binding.deleteTextures(1, intArrayOf(texture))
        return null
    }
    return StickerAnchorDepthTarget(framebuffer, texture, width, height)
}

internal fun deleteStickerAnchorDepthTarget(binding: GlBinding, target: StickerAnchorDepthTarget) {
    binding.deleteFramebuffers(1, intArrayOf(target.framebuffer))
    binding.deleteTextures(1, intArrayOf(target.texture))
}

/**
 * Copies [surfaceFramebuffer]'s depth into [target] and leaves [surfaceFramebuffer] bound for drawing
 * again. The read framebuffer binding it changes is in the Restore Set, as the bloom composite's
 * colour copy already relies on.
 */
internal fun captureStickerAnchorDepth(binding: GlBinding, target: StickerAnchorDepthTarget, surfaceFramebuffer: Int) {
    binding.bindFramebuffer(GL_READ_FRAMEBUFFER, surfaceFramebuffer)
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, target.framebuffer)
    binding.blitFramebuffer(
        0, 0, target.width, target.height,
        0, 0, target.width, target.height,
        GL_DEPTH_BUFFER_BIT, GL_NEAREST,
    )
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, surfaceFramebuffer)
}
