# A billboard is hidden by its anchor, not by its fragments

**In a frame whose displaced ground writes depth (ADR 0039), a camera-facing map-anchored sticker -- a
billboard -- is drawn whole or not at all, by the scene's depth at its anchor's pixel, and its fragments are
not depth-tested.** This supersedes the paragraph of ADR 0039 that accepted "a billboard sharing space with
terrain can be cut along its anchor row" and closes, for terrain, the billboard-versus-volume policy ADR 0027
and ADR 0030 recorded as owed. Every frame whose ground writes no depth -- no `terrain` block, or every tile
drawn flat -- is drawn exactly as before.

## What the accepted defect became

ADR 0039 accepted the cut because terrain was a mountain beside a marker, a narrow place. It is not narrow any
more. The Geoanimator app draws a globe with terrain at a zoom-boosted exaggeration of about 30, and a frame
with terrain **writes ground depth even where the DEM is flat** -- the condition is "this frame's ground is
displaced", and a 0 m DEM displaced 30 times is still displaced. So the defect stopped needing a mountain: it
needs only a pitched camera. The app measured its vehicle, a 110-pixel camera-facing image sticker, over a
flat 0 m DEM at globe zoom 3.3 and pitch 14 -- 6,006 pixels above its anchor row and 6,006 below without
terrain, 6,006 and 640 with it. `TerrainFrameReadbackSuite` reproduces it on `Apple M2 Pro` with a 112-pixel
sticker over the fixture's sea-level DEM at exaggeration 30, as pixels above / below the anchor row:

| frame | no terrain | terrain, before | terrain, after |
|---|---|---|---|
| Mercator zoom 4 pitch 45, on the ground | 6,272 / 6,272 | 6,272 / **0** | 6,272 / 6,272 |
| Mercator, lifted 50 km | 6,498 / 6,384 | 6,498 / **1,938** | 6,498 / 6,384 |
| globe zoom 3.3 pitch 14 (the app's), on the ground | 6,272 / 6,272 | 6,272 / **243** | 6,272 / 6,272 |
| globe, lifted 50 km | 6,384 / 6,272 | 6,384 / **3,992** | 6,384 / 6,272 |

"After" is the no-terrain sticker's pixel set exactly -- 0 differing sticker pixels in all four -- and
`Apple Software Renderer` reads the same.

## Why the obvious fixes do not work

The billboard already carries one depth, its anchor's: its quad is screen-parallel. That is the cause, not a
cure. The ground under the quad's lower half is nearer than the anchor because it tilts toward the camera, so
a per-fragment test of the anchor's depth against it deletes that half, and no constant or slope-scaled bias
closes it, because the deficit grows with the quad's height on screen (ADR 0027 measured both). "Write the
anchor's depth for every fragment, with a small bias" is the same per-fragment comparison against the same
nearer ground. Testing at the anchor's depth *at the anchor's pixel* is the only comparison that asks the
question a marker needs answered: **is the thing it marks visible?**

## The decision

Right before a run of stickers that needs it, `SceneContent` blits the surface's depth into a full-size
`GL_DEPTH_COMPONENT24` texture (the surface's own format, so the blit is a format-identical copy GLES 3.0 and
desktop GL 3.3 both allow), and again before a later run only if a model has written depth since. The
sticker vertex stage, `STICKER_VERTEX_SOURCE`, shared by the plain, external-image and consumer sticker
programs, then reads that copy at the four texels around the anchor's window position -- the quad's local
origin, `rengStickerModelViewProjection[3]` -- and if even the **farthest** of them is nearer than the anchor
by more than `STICKER_ANCHOR_DEPTH_RELATIVE_BIAS` (1/256) of the anchor's window depth, moves every vertex
outside the clip volume. Otherwise the quad is drawn with depth testing off. An anchor off the frame reads the
edge texel nearest it.

- **The farthest of four, not the one under the anchor.** The anchor lies between texel centres, and a surface
  through it has texels on both sides of its depth; on a slope the near half of its own neighbourhood must not
  hide it. A billboard on a silhouette edge is therefore visible when any of the four sees past the edge.
- **A relative bias.** Window depth under RenG's reverse-Z projection is `near / distance`, so 1/256 of it is
  1/256 of the anchor's distance: an occluder must stand at least that far in front. It absorbs the copy's
  24-bit quantisation and the gap between a CPU-resolved `GROUND_RELATIVE` anchor and the GPU-displaced
  surface (ADR 0039's erratum); a ridge hiding a marker is nearer by far more.
- **Billboards only.** A map-anchored sticker whose rotation is `SCREEN`. A `MAP`-rotated sticker is a surface
  in the world -- a decal lying on the ground, by default -- and its fragments' own depths are true statements
  about where it is, so it keeps the per-fragment test.
- **Only where the ground writes depth.** The test runs when the frame has terrain and some ground tile drew
  displaced (exactly `drawGround`'s and `drawGlobeGround`'s rule) and the frame carries a billboard; the copy
  is allocated on the first such frame, forgotten with the context and deleted by `close()`. Everywhere else
  `rengStickerAnchorDepthTest` is bound to zero -- the stage reads nothing and `gl_Position` is what it always
  was -- and no copy is taken. A context that refuses the copy draws billboards as ADR 0039 left them rather
  than failing the frame.
- **The copy's unit** is 15, `MAXIMUM_STICKER_SHADER_TEXTURES + 1`: the image is unit 0 and a consumer sticker
  program's textures are units 1 to 14. The depth sampler uniform is bound to it on every sticker draw, test
  or not, because left at its linked default of unit 0 it would share the image's unit with a different
  sampler type in the external-image program, which GL refuses to draw.

## What it costs

- **Models no longer cut a billboard per pixel in a terrain frame.** The copy holds the models' depth too, so a
  model *at* the anchor hides the billboard whole; a model in front of only part of it does not. This is the
  semantics of a marker, ADR 0030's own rule ("a marker paints over the scene it marks"), and the alternative
  -- a per-fragment test against the models' depth without the ground's -- needs either `gl_FragDepth` written
  by every sticker program, consumer programs included, or a second depth buffer. In a frame without terrain
  ADR 0030's per-fragment test against models is unchanged, cut and all.
- **Partial occlusion by relief is gone.** A billboard half behind a ridge is hidden or shown whole, by its
  anchor. A marker that pops at a ridge is the honest picture of "is this place visible"; a marker sliced by
  every slope it stands on is not a picture of anything.
- **One full-frame depth blit per sticker run** in a terrain frame with billboards (usually one per frame), a
  four-texel fetch per sticker vertex, and 4 bytes a pixel of texture memory once allocated.

## Models

A `MAP`-rotated model (every model the Geoanimator app draws) is a volume placed in the world: where it meets
the displaced ground it really does intersect it, and the depth test showing that is correct. A `SCREEN`-rotated
model -- CONTEXT's "billboard case" for a model -- would be cut by tilted ground for the billboard's reason,
since its screen-down axis points into the ground under a pitched camera. It is not given this rule: a model
must keep its per-fragment depth to occlude itself (ADR 0030), so whole-or-nothing visibility does not fit
it, and a screen-rotated model on terrain stays the owed case.

## Tests

`TerrainFrameReadbackSuite` gains two cases, on both Apple rasterisers on the JVM and macosArm64 and wherever
the suite is registered. **A billboard on displaced ground is drawn whole**: the table above, asserted as the
no-terrain sticker's exact pixel set with the lower half above a floor of 4,000 pixels, in both projections, on
the ground and lifted. **A billboard whose anchor is behind the relief is hidden**: looking east at pitch 60
across a tile raised 500 km to a sea-level sticker just beyond it, at zoom 6 in both projections; the case
first proves its premise -- over a sea-level DEM the sticker draws (4,422 Mercator and 4,356 globe pixels), and
over the relief without it the anchor's pixel shows the raised tile -- then asserts the sticker paints at most
16 pixels (it paints 0). The suite's existing cases, including the sticker at absolute zero buried under the
plateau (0 pixels), are unchanged. `StickerPipelineTest` pins the bias literal and the unit.
