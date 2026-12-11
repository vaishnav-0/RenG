# A frame may override terrain exaggeration

**Numbering.** Written as 0099 on `feat/terrain-exaggeration` and renumbered 0100 at integration with ADR 0099 (Line3D).

Terrain exaggeration is read from the style's `terrain.exaggeration` (`BasemapStyleManifest.terrainExaggeration`)
and was therefore fixed per configured style. The look this is for -- the travel-video globe, where mountains
visibly stand on the limb -- needs it to depend on zoom: about 30 to 40 times at zooms 2 to 3, about 2 to 3
times at zoom 10. Configuring one style per exaggeration and switching between them per frame would re-acquire
the style and re-rasterise every tile, so the value has to be a frame's, not a style's.

`FramePlan` gains a trailing `terrainExaggeration: Double? = null`. `null` means the style's value and is
what every frame written before this field existed means; such a frame draws byte for byte what it drew
before, because the code path is unchanged and the style's value flows exactly where it flowed. A value must
be finite and `>= 0`. A frame whose style declares no `terrain` ignores it.

## Where it is applied: once, after acquisition

Every consumer of the exaggeration already reads it from one object, the frame's `PreparedTerrain`, which
`prepare()` builds per frame from the acquisition. The override is chosen there --
`plan.terrainExaggeration ?: acquired.terrainExaggeration` -- and nothing downstream changes, because
everything downstream already took the value from that object:

- **the ground's displacement**, both projections and every program variant (plain, shaded, lit, watered and
  their twins): `PreparedTerrain` → `SceneTerrain` → `GroundDemUniforms.exaggeration`, uploaded as
  `rengGroundDemGrid.y` by `bindGroundElevationFrame`, which every displacing program shares through
  `GROUND_ELEVATION_SOURCE`;
- **terrain shading's slopes**: `GROUND_NORMAL_SOURCE` differences `rengGroundElevationMetres`, which already
  includes the exaggeration, so the normal tilts consistently with the displacement it shades -- and ADR
  0097's and 0098's lit and watered twins take their normal from the same function;
- **`GROUND_RELATIVE` placements and draped geometries** (ADR 0040): `PreparedTerrain.groundSurface` →
  `GroundSurface.exaggeration`, which multiplies every CPU lookup; `SceneContent.groundResolved` and
  `groundDrapeFor` read that surface;
- **label anchors over terrain**: the `LabelGroundElevation` built in `prepare()` reads the same surface;
- **`GROUND_RELATIVE` lines** (ADR 0099): `SceneContent.lineGroundFor` samples the same surface under
  each point;
- **visibility**: globe placements are culled on their resolved, raised positions, so they follow the
  surface. The geometry visibility footprint did not account for a drape at all -- only for the declared
  altitudes -- which a forty-fold exaggeration makes visible at the limb. `GroundDrape` gains a
  `ceilingMetres`, and the globe footprint widens its band's upper end by it; `SceneContent` reports
  `GroundSurface.ceilingMetres`, Everest's 8,849 m times the frame's exaggeration, plus the drape lift. That
  bound is the planet's, not the frame's DEM's (reading every texel for a frame maximum costs a pass over
  each DEM per frame), so a synthetic DEM encoding heights above Everest can still lose a cell at the limb;
  overstating it only admits cells the displaced ground's depth (ADR 0039) then hides.

**Nothing acquired, rasterised, uploaded or keyed depends on it.** The DEM is acquired before the override is
read, its padded texture is keyed by `PaddedDemTexture.contentKey` (the DEM digests alone), basemap tiles
never knew the exaggeration, and the granularity rule (`terrainCellsPerTileSide`) does not read it. A frame
that changes only its exaggeration therefore makes the same transport requests and rasterises the same tiles
as a repeated frame, which `TerrainFrameReadbackSuite` measures.

## What `0` means

`0` flattens the ground and keeps the terrain. The frame still acquires its DEM and draws the subdivided,
displacing, depth-writing programs, at zero height: it is the picture of a flat DEM, not of a style with no
`terrain` block. A `GROUND_RELATIVE` altitude resolves against a surface at sea level -- the same number
`ABSOLUTE` gives, by ADR 0040's other route -- and terrain shading sees no slope. Refusing `0` would have made
a zoom-driven curve that eases the relief out to flat need a second switch for its last frame; the flat-DEM
picture is cheap and well defined, so it is allowed. Negative values are refused: the style may declare one
(RenG honours a style's exaggeration unclamped), but a frame asking to invert its relief is far likelier a
bug in a consumer's curve than an intent.

## Not done here

The ground's tile selection does not widen for raised terrain: a mountain just beyond the globe's horizon
whose summit would peek over the limb is not drawn, because its tile is not selected (ADR 0038's accepted gap,
which a large exaggeration makes larger). The near and far planes are unchanged too. Both were true of a
style's exaggeration before this ADR.

## Tests

`TerrainFrameReadbackSuite` gains four cases, on both Apple rasterisers on the JVM and macosArm64 and
registered wherever the suite is: a frame over the 1.5 style overriding to 500 draws byte for byte the 500
style's frame with no override, ground and `GROUND_RELATIVE` sticker alike, in both projections; the globe
limb at overrides 250, 500 and 1,000 lands where a `Double` silhouette prediction puts it, and doubling the
override multiplies the limb's rise by the predicted ratio, with `0` drawing the sea-level DEM's frame;
a ground-relative sticker under an override of 250 is the absolute `250 km` sticker byte for byte and not
the style's `500 km` one; and a frame that changes only its exaggeration prepares exactly what a repeated
frame prepares. `FramePlanTest` and `FramePlanSerializationTest` cover the value, its equality, the round trip
and the refusal; `GeometryGridTest` covers the drape ceiling.

**Amended by ADR 0101**, which adds a per-frame terrain floor on exactly these terms.
