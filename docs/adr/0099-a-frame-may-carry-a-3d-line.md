# A frame may carry a 3D line

A flight arc rises off the globe: its altitude climbs from the departure, peaks mid-route and falls to the
arrival, and an animation draws it on progressively. Nothing in a frame could draw one. A `Geometry` is a
rectangle whose altitude varies only north to south; a `Model` is a fixed mesh, re-uploaded by the consumer
for every frame of a draw-on and lit as a solid; a chain of map-anchored Stickers breaks at every joint.

`FramePlan` gains a trailing `lines: List<Line3D> = emptyList()`. A `Line3D` is

```kotlin
Line3D(
    points: List<Vector3>,           // (latitude, unwrappedLongitude, altitudeMetres), at least two
    fragmentSource: String,          // a complete Shader Profile fragment program
    width: LineWidth = LineWidth.Pixels(2.0),
    altitudeMode: AltitudeMode = ABSOLUTE,
    join: LineJoin = MITER,          // or BEVEL
    cap: LineCap = BUTT,             // or ROUND
    uniforms, textures, blend, emissive, bloomReach, layer,  // as on a Geometry
)
```

with `LineWidth.Pixels(pixels)` or `LineWidth.Metres(metres, minimumPixels = 1, maximumPixels = null)`.
An empty list draws exactly what the frame drew before.

## The consumer writes only the fragment stage

The task as first written gave a `Line3D` a consumer `ShaderPair` with attributes `aLineT`/`aLineS`, as a
`Geometry` has. That is not what was built. Everything a line's vertex stage does -- projecting camera-relative
points, extruding them to a width in pixels, mitring corners, trimming segments at the near plane and the
limb -- is RenG's, has exactly one right answer, and is where a consumer can break precision or throw a
triangle across the screen. ADR 0087 already settled the shape for this: a Sticker Shader is a consumer
fragment stage behind RenG's vertex stage, with a preamble inserted after the `#version` line and every
preamble name under a reserved prefix. A line does the same, under `rengLine`:

- `in float rengLineT`, `in float rengLineS` (the requested `aLineT`/`aLineS`), `in float rengLineWidthPixels`;
- `rengLineEdgeDistancePixels()`, `rengLineCoverage()` for antialiasing inside the exact width;
- `rengLineNormalView()`, `rengLineLightDirectionView`, `rengLineAmbient`, `rengLineDiffuse`,
  `rengLineHasLighting()`, `rengLineShade()` -- the frame's model light (ADR 0026 or ADR 0097);
- `rengLineLengthMetres`, `rengLineEmissionPass`; and `uResolution`/`uFrameIndex` by name, as a Geometry.

A consumer gets every input the requested contract listed; it cannot redeclare them, so a mismatch is a
planning failure rather than a black line. `uModelViewProjection` is not offered: a fragment program has
no use for it, and the vertex stage's own matrix is RenG's.

## Geometry: CPU projection, GPU extrusion

Every point is projected in `Double` into the camera-relative logical pixels a Geometry's grid uses -- the
globe through `cameraRelativeLogicalPosition`, Mercator with altitude scaled by `1/cos(latitude)` as a
Placement's is -- and narrowed last. The vertex stage receives, per vertex, its point, the other end of its
segment and the neighbour beyond its point, and extrudes in screen space: `clip.xy += offset * pixels /
viewport * clip.w`, so depth stays the centre line's. A segment is two triangles, an interior point one
bevel triangle, a round cap eight; the bevel collapses wherever the mitre applies, so a translucent line is
blended once at a gentle corner. `MITER` mitres while the mitre is within `LineJoin.MITER_LIMIT` (2) half
widths and bevels beyond; `BEVEL` always bevels.

**Near plane.** Each segment is trimmed to clip `w >= 1 + 1/64` before its screen direction or ends are
computed -- the three.js `LineMaterial` / Cesium recipe -- so no extruded vertex divides by a negative `w`.
A segment wholly behind the camera is culled.

**Width.** `Pixels(w)` is exactly `w` output pixels across, at every depth; the geometry carries no
antialiasing padding, so `rengLineCoverage()` only takes coverage away inside it. `Metres` is
`clamp(metres * metresToLogical * focal / w, minimumPixels, maximumPixels)` per vertex, with `focal` the
camera distance in logical pixels -- a near end wider than a far one, never below the minimum.

**`t`.** Cumulative chord length on a sphere of the WGS84 equatorial radius plus each point's declared
altitude, divided by the total. It is independent of the camera, the projection mode and the terrain, so a
draw-on progress means the same fraction of the route in every frame and across a projection switch; and 3D
rather than ground length, so a draw-on does not appear to speed up on the climb.

**Subdivision.** The consumer densifies its route. On a globe only, RenG splits a segment whose chord would
sag more than half a logical pixel below its great circle (`r(1 - cos(θ/2n)) <= 0.5`, the globe ground's
tolerance), interpolating direction along the great circle and altitude and `t` linearly. Under Mercator it
adds none: a segment is straight on the plane, as a Geometry's edge is. A line carries at most 16,384
points, and subdivision adds at most 256 to a segment.

## Occlusion: depth against what wrote depth, an analytic horizon against the globe

A line tests depth with `GEQUAL` and writes none, as a Geometry does (ADR 0027), so a Model or displaced
terrain in front of it hides it and it hides nothing. The globe ground writes no depth in a flat frame, so
depth alone would draw a line's far half straight through the planet.

**Chosen: (b) an analytic horizon test.** For each point the CPU computes, in `Double`, a horizon clearance
`h` in logical pixels: for a point whose sight line from the eye reaches its nearest approach to the globe
centre beyond the point (the near side), its height above the sphere plus one pixel; otherwise the sight
line's nearest approach to the centre less the radius, negative exactly when the line of sight passes
through the planet. The vertex stage trims each segment where linearly interpolated `h` crosses zero,
exactly as it trims at the near plane, so the line is cut at the limb to within one segment's chord error.
A low end on the near side always has `h >= 1` and never flickers; a line lying on the ground is visible
wherever the ground is. An arc high enough to clear the limb stays visible against space beyond the disc.

**Rejected: (a) the globe writes depth when a frame carries a line.** It would make the occlusion per pixel
and exact, but it changes the depth state every existing globe frame relies on -- ADR 0030's billboards
against the ground, a Geometry's coplanar drape, the order of flat content -- for every frame with a line,
and makes a line at altitude zero z-fight the sphere it lies on; only a lift (ADR 0040's
`GROUND_DRAPE_LIFT_METRES`) would hide that, and a lift a metre-scale line cannot afford from orbit. (b)
costs a handful of `Double` operations per point and changes nothing for any other drawn thing. Should a
consumer need a line occluded by the globe at sub-segment precision, (a) remains the route, gated per frame.

## Order, bloom, residency

In the map order a line sorts by `layer`, and within one layer after the Geometries and before the Models
(`Geometry, Line, Model, Sticker`), so adding lines moves no existing tie (ADR 0096). An emissive line
joins the bloom phase as a Geometry does: its redraw reuses the mesh its normal draw built and replays the
consumer values it was drawn with; `bloomReach` feeds the far band. Line programs share the consumer
pipeline residency under `InternalPipelineRole.CONSUMER_LINE`, keyed by RenG's vertex source and the
consumer's fragment source, and count against `maximumConsumerPipelinesPerFrame`. Line textures traverse,
decode and upload as a Sticker Shader's do. `GROUND_RELATIVE` adds the drawn ground's elevation under each
point, plus the drape lift, wherever the frame draws terrain.

## Cost

A line of `n` points after subdivision is `6(n-1) + 3(n-2)` vertices, plus 48 with round caps, at 76
bytes a vertex, rebuilt and uploaded every frame: a 64-point arc is 564 vertices, about 43 KB. The CPU work
per point is one projection, one horizon test and one chord length, all `Double`.

## Amendment, 2026-12-11 -- a globe carries a line to the poles, and a refused point is a diagnostic

**A globe frame accepts a `Line3D` point at any latitude in `[-90, 90]`.** The check this ADR first wrote ran
"the same check" in both modes -- Mercator's, latitude limited to ±85.0511° -- so a great circle over a pole,
an ordinary route on a sphere, was refused on the one projection that can draw it, and a consumer had to clamp
it. Now `checkLines` takes the frame's mode: under Mercator every point still meets a Geometry corner's rules;
on a globe a point within Mercator's limit meets exactly those rules too, so nothing a globe frame accepted is
judged differently, and a point past the limit meets the same world-copy bound on its longitude and finiteness
on its altitude, under the same line fields. `lineMesh` gives such a point its globe direction from its
latitude directly (`(cos φ cos λ, cos φ sin λ, sin φ)`, its longitude read as the Mercator path reads it), where
the isometric latitude the Mercator path starts from is unbounded; at the pole the direction is the same
whatever longitude names it. A `GROUND_RELATIVE` polar point reads the ground at Mercator's limit, the row a
globe's polar cap carries its DEM from (ADR 0094), tapered toward sea level at the pole as the cap is (ADR 0104). The globe subdivision is unchanged: a segment through the
pole is a great-circle slerp like any other.

**A refused point is a `RenGException`.** The four `line.*` diagnostic fields were appended to
`DiagnosticField` but never admitted at `FRAME_PLANNING`, so building the failure's own diagnostic threw the
`Diagnostic` constructor's `IllegalArgumentException` -- "fieldName is not valid at this pipeline stage",
naming neither -- instead of the `INVALID_VALUE` at `FRAME_PLANNING` this ADR promised. All four are now
allowlisted at that stage and in that failure's rule, and the constructor's message names the field and the
stage it refused (the allowlist check before it, which must never echo a caller's string, still does not); the
failure-rule message names its code and stage the same way. No other emitted field/stage pair shared the gap.

`Line3DReadbackSuite` gains a case: on a globe looking at latitude 60, a great circle up the prime meridian,
over the north pole and down the antimeridian draws through the pixel the pole projects to and on beyond it
(710 pixels on both Apple rasterisers), and the identical plan under Mercator fails with `INVALID_VALUE` naming
`line.latitude`. `LineMeshTest` and `FramePlanningCoreTest` cover the same at the mesh and the planning
boundary, and `DiagnosticsAndFailuresTest`'s table grows by the four line shapes.

ADR 0103 extends the same reach to a globe frame's camera and its map-anchored stickers and models, and moves
the polar direction this amendment introduced to `polarUnitSphereDirection`, where the camera, placements and
lines share it.
