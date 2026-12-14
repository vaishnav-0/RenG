# Ground-relative geometry is draped on the GPU

A phone terrain frame spent about 23 ms of a 37 ms GL-thread draw rebuilding ground-relative geometry
on the CPU. Each frame descended a camera-culled quadtree, sampled terrain at its nodes, projected the
nodes in Double and uploaded the grid. The GPU had spare capacity while this work repeated.

## Decision

**Cache height-free geometry parts on the ground's tile lattice, then drape their nodes with transform
feedback before drawing map content.** Both globe and Mercator use this path by default. Only tiles in
the frame's already culled ground set contribute parts. Mercator cap instances are excluded; globe
polar caps are separate ground draws and never enter the part set. Geometry validation keeps geometry
inside the Web Mercator latitude band.

A part contains tile-local `gx, gy` and the geometry's `u, v`, built in Kotlin without GL. Each axis
contains the clipped geometry edges and every ground-cell line strictly between them. Cells use the
ground's `(NW, SW, NE), (NE, SW, SE)` order, including clipped cells. Full ground cells therefore share
the ground's faces; a clipped edge cell can still cross the ground's diagonal internally.

**Transform feedback preserves ADR 0008's consumer shader contract.** A RenG-owned vertex program
captures `rengDrapedPosition` (`vec3`) and `rengDrapedUv` (`vec2`), interleaved. GLES 3.0 interleaved
feedback packs their five floats tightly: 20 bytes per node, with no vec4 padding. The consumer's
unchanged shader pair then reads `x, y, z, u, v` in camera-relative logical pixels and texture
coordinates. RenG prepends nothing to that pair. A second VAO per consumer geometry pipeline keeps the
CPU VAO's attribute pointers and element binding intact. Emission redraws retain the same output
buffer, offsets and part index buffers, and use the same consumer-value replay as CPU draws.

## Exact semantics

- `u` is linear in the geometry's validated Mercator west/east bounds; `v` is linear in its north/south
  bounds. Both are computed from each node's Mercator position in Double at mesh build time, then
  narrowed once. The geometry's own corners retain exact 0/1 endpoints.
- Height is the triangulated ground surface, not the DEM texel underneath an arbitrary point. Find the
  containing cell at the frame's reconciled `cellsPerTileSide`, evaluate `rengGroundElevationMetres`
  at the containing triangle's three corners, and interpolate. `s + t <= 1` selects the north-west
  triangle across the SW–NE diagonal. The composed `GROUND_ELEVATION_SOURCE` owns nearest-texel
  flooring, padded-ring access, windowing, decoding, terrain floor and exaggeration. Floor precedes
  exaggeration; the drape does not exaggerate the result a second time.
- A tile with DEM adds `GROUND_DRAPE_LIFT_METRES` (4 m). A tile whose `SceneGroundTile.elevation` is null
  adds zero metres and no lift, matching the CPU surface's null answer.
- The geometry's altitude interpolates from north to south in `v`. Globe adds it to the drape metres.
  Mercator's affine resolved quad already contains this altitude, so it adds only the drape rise.
- Globe direction uses the ground's exact tile-edge uniforms from `globeGroundTileEdges`, mixing
  longitude and isometric latitude and evaluating the same exponential/trigonometric expressions.
  Its radial multiple is `1 + altitude * radialPerMetre`, with the ground's own
  `globeMetresToLogicalPixels(R) / R` value. The CPU composes
  `globeFixedToCameraRelative * scale(R)` in Double and narrows the one matrix once. Radius is never
  introduced as a separate Float uniform.
- Mercator positions use the tile-local grid, not the geometry-wide Float UV. Per part, the CPU
  derives `tileOrigin = TL + E*u0 + S*v0`, `tileEast = E*du`, `tileSouth = S*dv` from the resolved
  coplanar quad in Double, using the tile's unwrapped x. Only the uploaded uniforms narrow to Float;
  the shader evaluates `tileOrigin + tileEast*gx + tileSouth*gy`. Geometry-wide UV remains the texture
  coordinate. This retains adjacent lattice positions for world-spanning geometry at zoom 22. Its rise is
  `metres * worldSizeLogicalPixels / WORLD_CIRCUMFERENCE_METRES * cosh(PI * (1 - 2*y))`, with `y` mixed
  from `mercatorTileYEdges` at `gy`.
- Each part binds exactly its ground tile's `GroundTileDem` and the frame's `GroundDemUniforms` through
  `bindGroundElevationFrame` and `bindGroundElevationTile`, including ancestor windows and missing DEM.
  The drape phase uses the capturing binding, so DEM binds on unit 1 are visible to consumer texture
  replay, and restores active unit 0 on handoff. Rasterizer discard and feedback bindings are cleared
  in a finally block before consumer drawing.

## Cache and lifetime

Each renderer owns a byte-capped LRU of static vertex/index buffer pairs, keyed by
`(westX, eastX, northY, southY, tile lod, tile unwrapped x, tile y, cellsPerTileSide)`. The default bound
is **16 MiB**, charged as the actual vertex and index byte counts. Camera position, altitude, DEM
identity, floor and exaggeration are not mesh identity. LOD is the ground's selected LOD, so its switch
changes the part key on the same frame as the ground. Unwrapped x preserves UV continuity across the
antimeridian; a globe visits the canonical tile's copies intersecting the geometry's unwrapped bounds.
Mercator uses the frame tile's actual world copy.

Frame pins protect every part through the map pass and emission redraw. Admission evicts unpinned LRU
entries and deletes both buffers. If the frame's pins leave no room within the bound, that geometry
uses the CPU path. A growable pool supplies output buffers per geometry, reused on subsequent frames;
part output offsets are multiples of 20 and therefore satisfy feedback's four-byte alignment.

Programs use distinct internal pipeline roles and `GlProgramCache`, with the existing shader compiler's
feedback-varying seam. As with the ground's own grids, the renderer directly owns these internal
buffers. Close deletes meshes, outputs, the input VAO, the context's lazily created transform-feedback
object and programs; declared context loss forgets their names without issuing deletes, then allows
recreation in the replacement context.

Decoded DEM texels are CPU state and survive context loss. Terminal renderer close clears that cache
and prevents a preparation completing later from retaining texels again. Snapshots held by in-flight
readers retain their own references. Its short critical sections use the renderer's synchronous
`PlatformLock`, so close and acquisition serialize without a suspending close.

## Mixed LODs

A pitched Mercator frame's ground mixes LODs, near tiles finer than far ones; it is the usual frame in
an app. The ground draws every tile at the frame's one cells-per-side whatever its LOD, and a part is
keyed, lifted and DEM-sampled with its own tile's LOD, so each part lies on exactly its own tile's
ground and the drape takes such a frame like any other. (The first cut declined mixed LODs. Every
pitched terrain frame then fell to the CPU, and Geoanimator's terrain readbacks showed it: a region's
border still broke over the hill.)

At a boundary between LODs, a coarse tile's edge is straight between its own nodes, while the finer
neighbour's nodes along it sample its own DEM, so a filled region can show a hairline step there. The
ground has the same T-junctions and no skirts, so the drape matches the ground it lies on.

## Fallback

The existing CPU `geometryGrid` drape branches remain. They run when no drape surface/ground set
exists, when a part exceeds unsigned-short indexing or cannot enter
the bounded cache, when the optional drape program fails to compile or link, or when it fails its
self-check. Refusal emits the existing failure diagnostic once and keeps that projection on the CPU
until context loss; it never fails the terrain frame (ADR 0041). `RenGRenderer.useGpuGeometryDrape` is
an internal default-on switch for reference tests. An altitude that cannot be passed as a finite Float
also falls back.

### A failing feedback pass

The drape never fails the terrain frame. Its phase first drains the frame's own GL flags; one from an
earlier step is kept for `drawFrame` to report as before (`GlFrameContent.drainedOwnError`, since a flag
cannot be pushed back), and that frame drapes on the CPU. A flag raised by the feedback pass itself, such
as `GL_OUT_OF_MEMORY` growing an output buffer, drops the frame's captures, so every geometry draws on its
CPU drape. Abandonment deletes the output pool and meshes uploaded during that frame, removing their
claimed capacities and cache charges; earlier meshes remain cached. The next frame allocates again and
tries the GPU; the program is not refused. Suite cases inject an error after feedback and at an output
`bufferData` that leaves storage unallocated, check CPU fallback, and require the next frame to recover
the full part set on the GPU.

### The self-check

A driver can link the program and still compute something else. Apple's software rasteriser does: its
`sin`/`cos` are off by about 1e-3 near 0.15 rad, and a zoom-13 globe (radius ~667,000 logical pixels)
turns that into a 700-pixel shift. A readback of the captured buffer showed the capture itself correct
on both Apple rasterisers (same parts, node counts, offsets and UVs; Mercator positions equal to the
float); only the globe positions moved, and with an identity matrix the x and y errors imply two
different longitudes, so it is the builtins, not our arithmetic.

So, once per program per context, right after linking, `drapeProgramSelfCheckError` captures four
lattice nodes into a 1x1 framebuffer of its own (a draw needs a complete draw framebuffer even with
rasterizer discard, and nothing has bound one when a program first links), reads them back through
`GlBinding.readBufferFloats` (`glMapBufferRange`, two new roster entry points) and compares them with
double-precision expectations: the unit sphere at two far-apart tiles for the globe, a known
tile-local affine for Mercator. The fourth node's grid differs from its UV, so position expectations
follow the grid while texture coordinates must pass through bit-exact. A capture that is missing,
misplaced, mispacked or non-finite refuses the program; a Mercator error above 1e-3 pixels refuses it.

The self-check runs without a DEM (`hasDem = 0`), so it checks the capture, the projection and the
UV pass-through but not DEM sampling, the Mercator `cosh` rise or the 4 m lift; a driver that gets those
wrong would pass it. The readback suites cover them on the drivers measured. A constant-DEM variant would
need its own DEM texture and decode uniforms, and was left out.

The globe error is measured and kept, but never judged. The ground globe shader
(`GlobeGroundPipeline`) evaluates the same `exp`/`sin`/`cos` at the same lattice nodes, so on a driver
with coarse trig the ground itself moves by `error x radius`, and the GPU drape moves with it. The exact
CPU drape would then sit off the ground, partly under it. A fallback keyed to agreement with the CPU
would make outlines worse exactly where it fires, so the globe drape stays on the GPU unless the capture
is grossly wrong. Measured self-check errors (unit sphere for the globe, logical pixels for Mercator):

| driver | Mercator | globe | globe ground shift at zoom 13 |
|---|---|---|---|
| Apple hardware (CGL default, M-series) | 1.9e-6 | 1.0e-7 | 0.07 px |
| Apple software (CGL) | 5.7e-6 | 7.2e-4 | ~480 px |
| Mali-G615 (Nothing A015, ES 3.2) | 1.9e-6 | 1.1e-5 | ~7 px |

The phone shows the point. At zoom 13 the GPU drape paints 100% of the viewport, as on Apple hardware,
while the exact CPU drape paints 49%, the rest being under the shifted ground. Geoanimator draws the
globe only below zoom 6 (radius < 5,215 px), where the Mali shift is 0.06 px, so in the app the
distinction is invisible there either way.

### Host state

Every capture, including the self-check, binds RenG's own transform-feedback object. An inactive host
object therefore keeps its recorded capture count and indexed buffer state. The Restore Set captures
`GL_TRANSFORM_FEEDBACK_BINDING` and rebinds the host's object **before** restoring its slot-0 range
(`GL_TRANSFORM_FEEDBACK_BUFFER_START` and `_SIZE`) with `glBindBufferRange`, then restores the generic
buffer binding. It still assumes the host has no transform feedback active or paused across a RenG call.
Transform-feedback objects need ES 3.0, desktop GL 4.0 or `GL_ARB_transform_feedback2`, and RenG's desktop
floor is 3.3; on a context without them (`RenderContextProfile.supportsTransformFeedbackObjects`) captures
use the default object as before and the Restore Set neither queries nor restores the object binding.
The GL roster appends `glGenTransformFeedbacks`, `glBindTransformFeedback`, and
`glDeleteTransformFeedbacks` (99 to 102 entries), preserving existing Linux table ordinals.

## Tested

`DrapeMeshTest` checks clipped lattices, the ground's fold order, exact geometry-corner UVs, one-cell
geometry, whole tiles, per-tile UV continuity, antimeridian parts, absent overlap, unsigned-short
limits and the five-float stride.

`MercatorDrapeTileAffineTest` compares Double affines at all four tile corners, including unwrapped
world copies, and checks that Float positions eight pixels apart at zoom 22 remain distinct where the
old geometry-wide Float formula collapses them. `GeometryDrapeCacheTest` checks abandoned allocation
recovery and feedback-object release versus context-loss forgetting. The conformance suite runs RenG's
self-check with a host feedback object and range bound, checking the host range before and after restore;
the snapshot unit test checks object-before-range-before-generic restore order. The decoded DEM cache
unit test covers terminal clear and late recordings; the readback suite checks renderer close empties it.

`GeometryDrapeReadbackSuite`, registered in `MacosGlConformanceTest`, uses the existing terrain-frame
transport and triangular-ridge DEM in both projections. It compares solid-colour GPU and forced CPU
coverage, forces only the GPU drape flat while retaining the hill under it, checks both outline edges
survive every interior viewport column across the ridge, and checks repeated frames and camera motion
within the same LOD/tile set build no new parts. Its outline shader consumes UVs, exercising the vec3
plus vec2 feedback layout. It also checks pinned admission, real GL-buffer eviction/deletion, output
reuse and context-loss forgetting.

Its bound is 17,694 of 589,824 pixels (3%), and its forced-flat negative must exceed five times that
count. Measured at zoom 13 (GPU/CPU differing pixels; flat control):

| rasteriser | Mercator | globe |
|---|---|---|
| Apple hardware | 10,057; 579,767 | 10,005; 579,819 |
| Apple software | 10,061; 579,763 | 499,746 (CPU is off the ground; not compared) |
| Mali-G615 | 9,984; 579,840 | 298,708 (CPU paints 49%, GPU 100%; not compared) |

The ~10,000 pixels match the existing CPU fixture's documented 10,070 (coplanar offset-lattice chords on
the CPU side), so the GPU drape is at least as complete as the CPU one. The suite also asserts which
path each driver takes (GPU everywhere, in `MacosGlConformanceTest` and
`AndroidGlConformanceTest.theGeometryDrapeReadbackSuitePassesOnARealEsContext`), that a fallback frame
is the CPU drape pixel for pixel, and, where a driver's trig moves the globe ground so the CPU is no
reference (`cpuIsTheReference`), only that the capture ran; the numbers are still printed.

A pitched case (60 degrees, five ground LODs, 17 parts) asserts the mixed ground drapes on the GPU and
that no column loses both edges of a thin outline across the ridge. The CPU is no reference there: on
Apple hardware it loses both edges in 532 of 736 columns, where the GPU keeps one or more in all 736.

The existing terrain-frame, ground-anchor, geometry-subdivision and globe-frame gates remain unchanged
and must pass. A failure requires classifying an implementation defect, a CPU-error expectation, or an
incidental detail with evidence before changing any existing expectation.
