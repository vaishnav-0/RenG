# A globe camera and map positions reach the poles

**On a `GLOBE` frame the camera may look at any latitude in `[-90, 90]`, and a map-anchored sticker or model
may stand at one; a globe's scale is taken at the camera's latitude held to Mercator's ±85.0511°.** ADR 0099's
amendment let a `Line3D` cross a pole on a globe; this does the same for the two other things a consumer
animates over one. `MERCATOR` frames keep the limit and keep refusing past it, under the same fields
(`camera.latitude`, `mapPosition.latitude`). Every camera, position and tile selection within the limit is
resolved exactly as before (one exception, below).

## Why the camera was refused

`resolveGlobeCamera` validated its target with `validateMercatorCamera`, because two things it derives were
defined only inside Mercator's band. The **scale**: ADR 0037 sizes the sphere by `1 / cos(latitude)` so the
ground scale at the camera's latitude matches Mercator's, and that has no value at a pole. And the **anchor
basis**: east was `normalize(polar × up)`, which vanishes at a pole. Neither is a property of a sphere, so a
follow camera over a polar flight stopped at 85.05° while the route drawn under it went on.

## The decision

- **Where the camera looks and the latitude its scale is taken at are separate.** The scale latitude is the
  camera's own clamped to ±85.0511° (`globeScaleLatitude`), so past the limit `effectiveZoom`, the world size
  and the radius hold exactly the value a camera at the limit has -- the cosine is read off the same Mercator
  direction a limit camera computes -- and nothing zooms or stops at the edge. `latitudeMatchedGlobeZoom` and
  `basemapTileSideLogicalPixels` take it the same way, so terrain granularity and label ground lookups, which
  pass the camera's latitude, agree with the camera. The globe's G1 cancellation still holds past the limit,
  because both of its factors are taken at the same clamped latitude.
- **Past the limit the basis is written from latitude and longitude** (`polarGlobeEastNorthUpBasis`): `up` is
  `(cos φ cos λ, cos φ sin λ, sin φ)` and `east` is `(-sin λ, cos λ, 0)`, which is the vector the existing
  construction reaches wherever it is defined. At the pole itself the longitude names the frame: north is the
  direction away from the camera's own meridian, the limit of that meridian's north as it climbs. It is finite
  and orthonormal at ±90 for every bearing, and continuous across the limit to within 1e-9. Within the limit
  the existing basis is used unchanged.
- **`ResolvedGlobeCamera.mercatorAnchor` of a polar camera is the scale latitude's Mercator position**: the
  camera's own `x`, and `y` at the poleward edge, 0 or 1. On a globe nothing reads its `y` but the scale; the
  world copy reads its `x`. A screen-positioned placement with a map rotation now takes the camera's stored
  basis rather than rebuilding it from `mercatorAnchor`, the identical matrix within the limit.
- **A map position past the limit** is validated by `validateGlobePolarMapPosition` -- latitude in `[-90, 90]`,
  the same world-copy bound and altitude finiteness, under the `mapPosition.*` fields -- and placed by
  `projectGlobe`'s polar branch with the polar basis for its rotation. A `GROUND_RELATIVE` one reads the ground
  at the limit, the row the globe's polar cap carries its DEM from (ADR 0094), as a polar `Line3D` point does,
  times the taper ADR 0104 brings the cap to sea level at the pole with.
  The globe's `projectGeographicPosition` projects one too. Geometry corners keep Mercator's limit in both
  modes: a Geometry is a Mercator rectangle.

## The polar cap is selected with its row

The globe ground closes each pole with a wedge hung off every top- or bottom-row tile drawn
(`globeGroundPolarCapEdges`), but tiles were selected only when their own cell showed ground. A camera at a
pole sees nothing but cap once the cap fills its frame (zoom 1.4 in a 256-pixel one), so it would select no
tile and draw the backdrop. A row tile is now
kept when its cell **or its wedge** shows visible ground (`admitsMercatorCellOrCap`), tested cell first, so the
selection is a superset that adds only tiles whose cap alone is in view.

**That is the exception to "unchanged within the limit".** A camera short of the limit that looks over a
pole -- the cap's far wedges in view, their tiles not -- used to show the backdrop through those wedges and now
draws them. Measured on `Apple M2 Pro` with `GlobeFrameReadbackSuite`'s fixture, five globe frames rendered
before and after: three are byte-identical (85.0511° N zoom 1; 60° N pitch 30; 85° N zoom 4 pitch 20), and
two change, both by losing backdrop pixels inside the planet -- 85.0511° S zoom 2 bearing 200 pitch 45 from
758 to 0, and 85.0511° N zoom 3 pitch 60 from 6,816 to 3,936, the remainder being sky above the horizon.

The cost of a camera looking straight at a pole is every row tile at the selected LOD, `2^lod`: the default
Tile Budget of 512 holds LOD 9, so such a camera past zoom 9.5 fails closed with `basemap.tileInstances`
rather than drawing a hole. A coarser LOD for cap-only tiles would remove that ceiling; nobody needs it yet.

## Consequences

- `CONTEXT.md`'s **Camera** and **Map Anchoring** entries name the globe's wider range.
- `FramePlanningCoreTest`'s invalid-globe-camera fixture moves from latitude 90 to an out-of-range world copy,
  since a globe camera at 90 is now valid; the globe/Mercator agreement it asserts is unchanged.
- Tested: the scale clamp (`GlobeLodTest`), the polar basis at ±90 for bearings 0/90/270 and its continuity,
  and a within-limit camera equal field for field to the pre-0103 formulation (`GlobeCameraTest`); the cap
  selection at both poles (`GlobeTileSelectorTest`); polar map placements (`GlobePlacementResolverTest`); and
  planning in both modes (`FramePlanningCoreTest`). Readbacks, on `Apple M2 Pro` and `Apple Software
  Renderer`: `GlobeFrameReadbackSuite` draws cameras at 90° N (bearings 0, 90, 270) and 88° S, finds the cap's
  meridian seam through the pole in the colours an independent ray cast predicts, and a sticker at 89° where
  a hand derivation puts it (a deliberately rotated polar basis fails it; so does the old cell-only tile
  selection, with backdrop at the pole); `LightingReadbackSuite` draws a model at 89° N under a camera at the
  pole, lit as predicted; both refuse the same plans under Mercator with the right field.
