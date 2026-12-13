# The shallows' depth is read per fragment, between texel centres

ADR 0107 read the water's depth **per vertex**, from the one DEM texel containing the vertex, and interpolated it
across each ground cell. Its argument was that a cell is a few pixels on a globe, so the shelf edge would be as
soft as a colour-relief layer draws it. In the mult.dev recreation it was not. The Gulf of Mexico and Caribbean
shelves drew blotchy, blocky patches with stepped edges, and the water specular made them more obvious.

## Why the per-vertex read was wrong

A vertex read is a point sample of the DEM at the grid's spacing, and the grid rarely matches the DEM:

- **Coarser grid than DEM (the production case).** Terrarium tiles are 256 texels, and terrain grids are capped at
  64 cells a tile (`MAXIMUM_TERRAIN_CELLS_PER_TILE_SIDE`). Each vertex therefore keeps one texel in four and
  aliases the rest.
- **Finer grid than DEM (overzoom, or a globe whose curvature wants more cells).** A texel's value holds across
  every cell inside it, then steps at the texel's edge. The vertex also reads the containing texel's centre, so
  the depth is up to half a texel off.

The shallows blend is `smoothstep(0, depthMetres, d)` over a few hundred metres, while a continental slope drops
thousands of metres. Either error therefore draws as a hard, cell-shaped edge. We confirmed this with A/B stills
of the same frame at t = 4 s:

- **Shallows off:** the blocky patches vanish, at detail 0.5 and at detail 0.
- **Detail 0 and lighting off:** the patches remain.
- **No DEM:** the patches vanish.

## Decision

The displacing watered vertex stage now writes only the grid point's **DEM source coordinate**
(`rengGroundWaterDemSource`). It maps that point through the same window `GROUND_ELEVATION_SOURCE` uses, but does
not snap it to a texel. The coordinate is affine in the grid, so interpolating it across a cell is exact.

The fragment stage reads the depth (`GROUND_WATER_DEPTH_FRAGMENT_GLSL`) in four steps:

1. Fetch the four padded texels around the point with `texelFetch`.
2. Decode each texel with the elevation's own `dot(channels, decode.xyz) + decode.w`.
3. Interpolate the decoded values bilinearly between texel centres.
4. Negate the result, still before the floor and the exaggeration, as ADR 0107 rules.

Decoding happens before interpolating, so the filtering concern ADR 0107 raised does not apply: a bilinear tap
across a packed channel decodes the elevation of nothing. The pair of texels around a point starts between
padded index 0 (the west ring) and `interior`, and its partner can be the east ring. Both rings are the
neighbours' own edge texels, so the depth is continuous across tile edges.

**Cost.** Each water fragment in a displacing watered program makes four texel fetches. Only treated frames with
terrain run these programs. Flat programs, unwatered programs and frames without shallows are unchanged, and so
are their pixels.

## Tests

`WaterReadbackSuite` adds a case: "shallows read the DEM's depth interpolated between texel centres, not a texel
per vertex". It uses style 5, a coarse DEM served only at zoom 0, so every ground tile overzooms it and one
texel spans 5.6° and several cells. The DEM's depth falls linearly with longitude at 15 m per degree. Linear
interpolation between texel centres reproduces a linear ramp exactly, so every interior water pixel on the slope
must read the shallows blend at its own longitude's depth, within the suite's 5-level tolerance.

- **Before this change:** the case failed on Apple M2 Pro, worst error 21.7 levels.
- **After this change:** it passes on both Apple rasterisers.

`GroundWaterTest` now checks three things:

- The vertex stage writes the coordinate last.
- The fragment stage reads the depth.
- The depth never reads the floor and decodes as the elevation does.
