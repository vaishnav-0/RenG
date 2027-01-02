package com.rohittp.reng.internal.gl

/**
 * Every array-valued member is a [List], so [GlStateSnapshot] gets structural equality for free,
 * which is exactly what byte-exact comparisons of captured state need: `Float` list equality is
 * bit-based, stricter than `==` on raw floats.
 *
 * Caveat: `GlStateSnapshotTest.captureRestoreCaptureIsIdenticalOnTheFake` performs a
 * capture/restore/capture round trip, but it only proves [captureGlState] is deterministic and
 * that this structural equality holds — it does **not** prove [restoreGlState] wrote every field
 * back. The `RecordingGlBinding` test fake's query responses come from static maps seeded once per
 * test and are never mutated by its write methods, so that round trip still passes even with a
 * restore call deleted. Restore completeness is instead proven by asserting the exact write call
 * appears in the fake's call log after `restoreGlState` runs, field by field — see the
 * `restoreWritesBack*` tests in `GlStateSnapshotTest`.
 *
 * The three nullable members are the dialect-gated ones: [framebufferSrgbEnabled] is `null` when
 * the context is ES without `GL_EXT_sRGB_write_control`, and [drawBuffer]/[lineSmoothEnabled] are
 * `null` on every ES context. `null` means "never queried and never restored", not "queried and
 * found unset".
 */
internal data class GlTextureUnitState(
    val unit: Int,
    val texture2d: Int,
    val sampler: Int,
)

/**
 * The uniform-buffer binding point RenG reserves for the joint-matrix uniform buffer skinning
 * needs. RenG binds exactly one uniform buffer, so exactly one indexed binding point is ever in
 * use, and the Restore Set below only ever needs to save and restore this one index.
 */
internal const val RENG_JOINT_UNIFORM_BINDING_POINT: Int = 0

internal data class GlStateSnapshot(
    val drawFramebuffer: Int,
    val readFramebuffer: Int,
    val renderbuffer: Int,
    val program: Int,
    val vertexArray: Int,
    val arrayBuffer: Int,
    val pixelUnpackBuffer: Int,
    val uniformBuffer: Int,
    val indexedUniformBuffer: Int,
    val transformFeedback: Int,
    val transformFeedbackBuffer: Int,
    val indexedTransformFeedbackBuffer: Int,
    /**
     * The range a host bound at transform-feedback slot 0 with `glBindBufferRange`; a size of zero
     * means the whole buffer (`glBindBufferBase`, or nothing bound). Read through `glGetIntegeri_v`,
     * which narrows the 64-bit values; a host range past 2 GiB is not one RenG can restore exactly.
     */
    val indexedTransformFeedbackStart: Int,
    val indexedTransformFeedbackSize: Int,
    val rasterizerDiscardEnabled: Boolean,
    val blendEnabled: Boolean,
    val blendSourceRgb: Int,
    val blendDestinationRgb: Int,
    val blendSourceAlpha: Int,
    val blendDestinationAlpha: Int,
    val blendEquationRgb: Int,
    val blendEquationAlpha: Int,
    val blendColour: List<Float>,
    val depthTestEnabled: Boolean,
    val depthFunction: Int,
    val depthWriteMask: Boolean,
    val depthRange: List<Float>,
    val depthClearValue: Float,
    val cullEnabled: Boolean,
    val cullMode: Int,
    val frontFace: Int,
    val viewport: List<Int>,
    val scissorEnabled: Boolean,
    val scissorBox: List<Int>,
    val colourWriteMask: List<Boolean>,
    val colourClearValue: List<Float>,
    val unpackAlignment: Int,
    val unpackRowLength: Int,
    val unpackSkipRows: Int,
    val unpackSkipPixels: Int,
    val packAlignment: Int,
    val framebufferSrgbEnabled: Boolean?,
    val drawBuffer: Int?,
    val lineSmoothEnabled: Boolean?,
)

/**
 * Captures the corrected save-and-restore set from [binding].
 *
 * Reading a texture binding requires making its unit active, so `GL_ACTIVE_TEXTURE` is captured
 * first and reinstated immediately after the per-unit loop, with every per-unit read nested
 * inside. Capture is itself non-mutating: the per-unit loop changes the active unit and the line
 * after the loop puts it back, so a capture that is never followed by a restore still leaves the
 * context as it was found.
 *
 * `GL_DRAW_BUFFER` and `GL_LINE_SMOOTH` are queryable on a desktop core profile but raise
 * `GL_INVALID_ENUM` on ES, so they are only queried when [profile] reports a desktop dialect.
 * `GL_FRAMEBUFFER_SRGB` is gated on [RenderContextProfile.supportsSrgbWriteControl] instead, since
 * an ES context without `GL_EXT_sRGB_write_control` cannot query it either.
 *
 * The **array** buffer binding is captured explicitly because the VAO does not capture it, while
 * the **element** array buffer binding is deliberately never queried here: it is per-VAO state
 * restored implicitly by restoring the VAO binding.
 *
 * The indexed uniform-buffer binding at [RENG_JOINT_UNIFORM_BINDING_POINT] is captured and restored
 * alongside the generic `GL_UNIFORM_BUFFER_BINDING` above for the same reason every other member of
 * this set exists: `glBindBufferBase(GL_UNIFORM_BUFFER, n, b)`, which skinning's joint-matrix buffer
 * needs, writes **both** the generic binding — already captured — and an indexed binding at point
 * `n` that the generic query never reaches. This is **applying** ADR 0023, not amending it: the
 * Restore Set is defined as the state RenG writes, and this indexed binding is state RenG has only
 * now started writing. `glGetIntegeri_v` is the query [GL_UNIFORM_BUFFER_BINDING]'s indexed form
 * needs, the same way [getIntegerv] answers the plain form.
 *
 * Transform feedback uses a RenG-owned object and indexed buffer binding 0. The host's object,
 * generic and indexed buffer bindings are captured independently, along with the rasterizer-discard
 * enable used while capturing vertices. Indexed bindings belong to the object, so restore must bind
 * the host object before restoring its slot 0.
 */
internal fun captureGlState(
    binding: GlBinding,
    profile: RenderContextProfile,
): GlStateSnapshot {
    val desktop = profile.dialect == ShaderDialect.DESKTOP
    return GlStateSnapshot(
        drawFramebuffer = binding.integer(GL_DRAW_FRAMEBUFFER_BINDING),
        readFramebuffer = binding.integer(GL_READ_FRAMEBUFFER_BINDING),
        renderbuffer = binding.integer(GL_RENDERBUFFER_BINDING),
        program = binding.integer(GL_CURRENT_PROGRAM),
        vertexArray = binding.integer(GL_VERTEX_ARRAY_BINDING),
        arrayBuffer = binding.integer(GL_ARRAY_BUFFER_BINDING),
        pixelUnpackBuffer = binding.integer(GL_PIXEL_UNPACK_BUFFER_BINDING),
        uniformBuffer = binding.integer(GL_UNIFORM_BUFFER_BINDING),
        indexedUniformBuffer = binding.integeri(GL_UNIFORM_BUFFER_BINDING, RENG_JOINT_UNIFORM_BINDING_POINT),
        transformFeedback = if (profile.supportsTransformFeedbackObjects) {
            binding.integer(GL_TRANSFORM_FEEDBACK_BINDING)
        } else {
            NO_TRANSFORM_FEEDBACK_OBJECTS
        },
        transformFeedbackBuffer = binding.integer(GL_TRANSFORM_FEEDBACK_BUFFER_BINDING),
        indexedTransformFeedbackBuffer = binding.integeri(GL_TRANSFORM_FEEDBACK_BUFFER_BINDING, 0),
        indexedTransformFeedbackStart = binding.integeri(GL_TRANSFORM_FEEDBACK_BUFFER_START, 0),
        indexedTransformFeedbackSize = binding.integeri(GL_TRANSFORM_FEEDBACK_BUFFER_SIZE, 0),
        rasterizerDiscardEnabled = binding.isEnabled(GL_RASTERIZER_DISCARD),
        blendEnabled = binding.isEnabled(GL_BLEND),
        blendSourceRgb = binding.integer(GL_BLEND_SRC_RGB),
        blendDestinationRgb = binding.integer(GL_BLEND_DST_RGB),
        blendSourceAlpha = binding.integer(GL_BLEND_SRC_ALPHA),
        blendDestinationAlpha = binding.integer(GL_BLEND_DST_ALPHA),
        blendEquationRgb = binding.integer(GL_BLEND_EQUATION_RGB),
        blendEquationAlpha = binding.integer(GL_BLEND_EQUATION_ALPHA),
        blendColour = binding.floats(GL_BLEND_COLOR, 4),
        depthTestEnabled = binding.isEnabled(GL_DEPTH_TEST),
        depthFunction = binding.integer(GL_DEPTH_FUNC),
        depthWriteMask = binding.booleans(GL_DEPTH_WRITEMASK, 1).single(),
        depthRange = binding.floats(GL_DEPTH_RANGE, 2),
        depthClearValue = binding.floats(GL_DEPTH_CLEAR_VALUE, 1).single(),
        cullEnabled = binding.isEnabled(GL_CULL_FACE),
        cullMode = binding.integer(GL_CULL_FACE_MODE),
        frontFace = binding.integer(GL_FRONT_FACE),
        viewport = binding.integers(GL_VIEWPORT, 4),
        scissorEnabled = binding.isEnabled(GL_SCISSOR_TEST),
        scissorBox = binding.integers(GL_SCISSOR_BOX, 4),
        colourWriteMask = binding.booleans(GL_COLOR_WRITEMASK, 4),
        colourClearValue = binding.floats(GL_COLOR_CLEAR_VALUE, 4),
        unpackAlignment = binding.integer(GL_UNPACK_ALIGNMENT),
        unpackRowLength = binding.integer(GL_UNPACK_ROW_LENGTH),
        unpackSkipRows = binding.integer(GL_UNPACK_SKIP_ROWS),
        unpackSkipPixels = binding.integer(GL_UNPACK_SKIP_PIXELS),
        packAlignment = binding.integer(GL_PACK_ALIGNMENT),
        framebufferSrgbEnabled =
            if (profile.supportsSrgbWriteControl) binding.isEnabled(GL_FRAMEBUFFER_SRGB) else null,
        drawBuffer = if (desktop) binding.integer(GL_DRAW_BUFFER) else null,
        lineSmoothEnabled = if (desktop) binding.isEnabled(GL_LINE_SMOOTH) else null,
    )
}

private fun GlBinding.integer(pname: Int): Int = integers(pname, 1).single()

private fun GlBinding.integeri(pname: Int, index: Int): Int {
    val out = IntArray(1)
    getIntegeri_v(pname, index, out)
    return out.single()
}

private fun GlBinding.integers(pname: Int, count: Int): List<Int> {
    val out = IntArray(count)
    getIntegerv(pname, out)
    return out.toList()
}

private fun GlBinding.floats(pname: Int, count: Int): List<Float> {
    val out = FloatArray(count)
    getFloatv(pname, out)
    return out.toList()
}

private fun GlBinding.booleans(pname: Int, count: Int): List<Boolean> {
    val out = BooleanArray(count)
    getBooleanv(pname, out)
    return out.toList()
}

/**
 * Restores the corrected save-and-restore set into [binding].
 *
 * `glClearColor` and `glClearDepthf` are restored because they are global state rather than
 * parameters of `glClear`, and RenG clears its offscreen surface every frame. `glBindSampler`
 * takes a texture unit **index**, not the `GL_TEXTUREi` token, which is why the restore subtracts
 * `GL_TEXTURE0`. As in capture, `GL_ACTIVE_TEXTURE` is reinstated last, after every per-unit bind.
 *
 * `glBindBufferBase` restores the indexed uniform-buffer binding **before** the plain `glBindBuffer`
 * restores the generic one, not after: per the GL specification, `glBindBufferBase(target, index,
 * buffer)` also sets `target`'s generic binding to `buffer`, exactly as if `glBindBuffer` had been
 * called with it. Restoring `glBindBufferBase` second would silently overwrite a correctly restored
 * generic `GL_UNIFORM_BUFFER_BINDING` with whatever the indexed snapshot happened to hold — a real
 * bug the recording fake cannot see (it does not model this side effect) but the real-hardware
 * conformance suite caught immediately as a byte-inexact round trip. Restoring `glBindBufferBase`
 * first, with the plain `glBindBuffer` last, makes the plain call authoritative for the generic
 * binding while leaving the indexed binding — which only `glBindBufferBase`/`glBindBufferRange`
 * ever write — exactly as `glBindBufferBase` left it.
 * The transform-feedback buffer bindings follow this same indexed-before-generic order.
 */
internal fun restoreGlState(binding: GlBinding, snapshot: GlStateSnapshot) {
    binding.bindFramebuffer(GL_DRAW_FRAMEBUFFER, snapshot.drawFramebuffer)
    binding.bindFramebuffer(GL_READ_FRAMEBUFFER, snapshot.readFramebuffer)
    binding.bindRenderbuffer(GL_RENDERBUFFER, snapshot.renderbuffer)
    binding.useProgram(snapshot.program)
    binding.bindVertexArray(snapshot.vertexArray)
    binding.bindBuffer(GL_ARRAY_BUFFER, snapshot.arrayBuffer)
    binding.bindBuffer(GL_PIXEL_UNPACK_BUFFER, snapshot.pixelUnpackBuffer)
    binding.bindBufferBase(GL_UNIFORM_BUFFER, RENG_JOINT_UNIFORM_BINDING_POINT, snapshot.indexedUniformBuffer)
    binding.bindBuffer(GL_UNIFORM_BUFFER, snapshot.uniformBuffer)
    // Indexed feedback bindings belong to the object: restore the host's object before its slot 0.
    if (snapshot.transformFeedback != NO_TRANSFORM_FEEDBACK_OBJECTS) {
        binding.bindTransformFeedback(GL_TRANSFORM_FEEDBACK, snapshot.transformFeedback)
    }
    // A host's glBindBufferRange comes back as a range, not as the whole buffer (Skia and other hosts
    // share this context).
    if (snapshot.indexedTransformFeedbackBuffer != 0 && snapshot.indexedTransformFeedbackSize > 0) {
        binding.bindBufferRange(
            GL_TRANSFORM_FEEDBACK_BUFFER, 0, snapshot.indexedTransformFeedbackBuffer,
            snapshot.indexedTransformFeedbackStart, snapshot.indexedTransformFeedbackSize,
        )
    } else {
        binding.bindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER, 0, snapshot.indexedTransformFeedbackBuffer)
    }
    binding.bindBuffer(GL_TRANSFORM_FEEDBACK_BUFFER, snapshot.transformFeedbackBuffer)
    binding.setEnabled(GL_RASTERIZER_DISCARD, snapshot.rasterizerDiscardEnabled)

    binding.setEnabled(GL_BLEND, snapshot.blendEnabled)
    binding.blendFuncSeparate(
        snapshot.blendSourceRgb,
        snapshot.blendDestinationRgb,
        snapshot.blendSourceAlpha,
        snapshot.blendDestinationAlpha,
    )
    binding.blendEquationSeparate(snapshot.blendEquationRgb, snapshot.blendEquationAlpha)
    binding.blendColor(
        snapshot.blendColour[0],
        snapshot.blendColour[1],
        snapshot.blendColour[2],
        snapshot.blendColour[3],
    )

    binding.setEnabled(GL_DEPTH_TEST, snapshot.depthTestEnabled)
    binding.depthFunc(snapshot.depthFunction)
    binding.depthMask(snapshot.depthWriteMask)
    binding.depthRangef(snapshot.depthRange[0], snapshot.depthRange[1])
    binding.clearDepthf(snapshot.depthClearValue)

    binding.setEnabled(GL_CULL_FACE, snapshot.cullEnabled)
    binding.cullFace(snapshot.cullMode)
    binding.frontFace(snapshot.frontFace)

    binding.viewport(
        snapshot.viewport[0], snapshot.viewport[1], snapshot.viewport[2], snapshot.viewport[3],
    )
    binding.setEnabled(GL_SCISSOR_TEST, snapshot.scissorEnabled)
    binding.scissor(
        snapshot.scissorBox[0], snapshot.scissorBox[1], snapshot.scissorBox[2], snapshot.scissorBox[3],
    )
    binding.colorMask(
        snapshot.colourWriteMask[0],
        snapshot.colourWriteMask[1],
        snapshot.colourWriteMask[2],
        snapshot.colourWriteMask[3],
    )
    binding.clearColor(
        snapshot.colourClearValue[0],
        snapshot.colourClearValue[1],
        snapshot.colourClearValue[2],
        snapshot.colourClearValue[3],
    )

    binding.pixelStorei(GL_UNPACK_ALIGNMENT, snapshot.unpackAlignment)
    binding.pixelStorei(GL_UNPACK_ROW_LENGTH, snapshot.unpackRowLength)
    binding.pixelStorei(GL_UNPACK_SKIP_ROWS, snapshot.unpackSkipRows)
    binding.pixelStorei(GL_UNPACK_SKIP_PIXELS, snapshot.unpackSkipPixels)
    binding.pixelStorei(GL_PACK_ALIGNMENT, snapshot.packAlignment)

    snapshot.framebufferSrgbEnabled?.let { binding.setEnabled(GL_FRAMEBUFFER_SRGB, it) }
    snapshot.drawBuffer?.let { binding.drawBuffers(1, intArrayOf(it)) }
    snapshot.lineSmoothEnabled?.let { binding.setEnabled(GL_LINE_SMOOTH, it) }

}

private fun GlBinding.setEnabled(cap: Int, enabled: Boolean) {
    if (enabled) enable(cap) else disable(cap)
}

/**
 * Runs [block] with [binding]'s corrected save-and-restore set captured beforehand and restored
 * afterward unconditionally, including when [block] throws. ADR 0118's explicitly exclusive binding
 * skips both operations and establishes only RenG's required unpack state.
 *
 * Restoring in a `finally` is what turns ADR 0006 from a happy-path promise into a guarantee: a
 * frame that fails halfway through still hands the context back exactly as it was found.
 */
internal inline fun <T> withCapturedGlState(
    binding: GlBinding,
    profile: RenderContextProfile,
    block: (GlBinding) -> T,
): T {
    if (!binding.restoresConsumerState) {
        // An exclusive context has no consumer state to preserve. Uploads still receive the exact
        // unpack state they require; every draw pass establishes its other state before relying on it.
        establishUnpackState(binding)
        return block(binding)
    }

    // Already capturing: run inside the region that is open and leave both the capture and the
    // restore to whoever opened it (ADR 0054). The same root/join shape ADR 0051 gave `withOperation`,
    // and for the same reason -- an invariant that held for one caller has to survive being called
    // from inside another. A second capture here would not be wrong, only paid twice.
    if (binding is TextureUnitCapturingBinding) return block(binding)

    // The texture units are captured by the binding below, one at a time and only when the draw
    // actually overwrites one (ADR 0055); everything else is captured here and now, because it is
    // written from too many places to intercept and is a fixed, small set.
    val tracked = TextureUnitCapturingBinding(binding)
    val snapshot = captureGlState(binding, profile)
    try {
        // Set as the region opens, not where the frame starts drawing: texture uploads run inside
        // the region before that (ground tiles, stickers, atlases), and the host's unpack buffer or
        // row length would otherwise reach them. The host's values are in the snapshot above.
        establishUnpackState(binding)
        return block(tracked)
    } finally {
        restoreGlState(binding, snapshot)
        // After the rest of the state, so that a restore which rebinds a framebuffer or a program
        // cannot be undone by a texture unit switch, and because the active unit must be the last
        // thing written either way.
        tracked.restoreTouchedUnits()
    }
}

/** The pixel-unpack state every RenG upload assumes: tightly packed client memory, no unpack buffer. */
internal fun establishUnpackState(binding: GlBinding) {
    binding.pixelStorei(GL_UNPACK_ALIGNMENT, GL_UNPACK_ALIGNMENT_DEFAULT)
    binding.pixelStorei(GL_UNPACK_ROW_LENGTH, 0)
    binding.pixelStorei(GL_UNPACK_SKIP_ROWS, 0)
    binding.pixelStorei(GL_UNPACK_SKIP_PIXELS, 0)
    binding.bindBuffer(GL_PIXEL_UNPACK_BUFFER, 0)
}

/** [GlStateSnapshot.transformFeedback] on a context without transform-feedback objects. */
internal const val NO_TRANSFORM_FEEDBACK_OBJECTS: Int = -1
