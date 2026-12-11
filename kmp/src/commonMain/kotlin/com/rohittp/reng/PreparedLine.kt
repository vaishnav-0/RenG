package com.rohittp.reng

/**
 * One `Line3D` as `prepare()` left it (ADR 0099): the line itself -- immutable, its points already
 * copied -- its uniform map snapshotted with `.toMap()` for [PreparedGeometry]'s reason, and its
 * consumer textures decoded, as a sticker program's are.
 *
 * Its mesh is not built here. Projection depends only on the frame's camera and drawn ground, both
 * of which the draw already holds, and a mesh built from them at draw is the same mesh; keeping it
 * out of the prepared frame keeps its CPU reservation what it was.
 */
internal class PreparedLine(
    internal val line: Line3D,
    internal val uniformsSnapshot: Map<String, ShaderValue>,
    internal val consumerTextures: Map<String, PreparedGeometryTexture>,
)
