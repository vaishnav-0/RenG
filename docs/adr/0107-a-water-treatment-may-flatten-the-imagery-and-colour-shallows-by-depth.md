# A water treatment may flatten the imagery and colour shallows by depth

ADR 0098's water treatment recolours water as `min(tint * 2Y, a)`, so the drawn sea keeps the imagery's own
luminance. That is what a recoloured satellite ocean should do when the imagery's shading is depth. On the
satellite basemaps a consumer actually uses it is not: their ocean is a dark teal of nearly one luminance, with
sea-floor relief (ridges, fracture zones, trenches) baked in as hillshade. Tinted through `2Y`, the relief
doubles in contrast and the shelves stay as dark as the abyss. The reference look (mult.dev's globe, a
colour-relief bathymetry layer under satellite land) is the opposite: a light cyan over every continental
shelf, a deep blue past the slope, and almost no relief.

`WaterTreatment` gains two trailing parameters, both defaulting to ADR 0098's picture:

- `detail: Float = 1`, in `0..1`: how much of the imagery's `2Y` modulates the tint.
- `shallows: WaterShallows? = null`: `WaterShallows(red, green, blue, depthMetres > 0)`, a colour for shallow
  water.

## The formula

With `d` the water's depth in metres below sea level, read where the ground is displaced by a DEM:

```
tint' = shallows == null || no DEM ? tint : mix(shallows, tint, smoothstep(0, shallows.depthMetres, d))
water = min(tint' * mix(a, 2Y, detail), a)
drawn = mix(c.rgb, water, strength * m)
```

At `detail = 1`, `mix(a, 2Y, 1)` is `2Y` and the formula is ADR 0098's. At `0` the water is the flat tint
(premultiplied by `a`), so the relief the imagery bakes in is gone and only the frame's `Lighting` shades the
sea. Between the two the imagery's modulation is kept in proportion.

## The depth comes from the DEM, before the floor

> **Superseded in part by ADR 0112:** the depth is now read per fragment, bilinearly between decoded texel
> centres. The per-vertex read below drew blocky shelf edges.

The depth is the terrain's own elevation, decoded from the tile's DEM texel exactly as `GROUND_ELEVATION_SOURCE`
decodes it -- the same window mapping, the same texel-centre snap, the same decode -- but **before**
`rengGroundDemFloor` and the exaggeration, negated. ADR 0101's floor exists to make the sea's *geometry* flat;
the colour still wants the depth the floor hid, so a frame that floors its sea at 0 colours it by depth anyway.

It is read **per vertex** of the displaced ground grid and interpolated across each cell, as one more varying in
the watered twin of a displacing program (`rengGroundWaterDepth`). That costs one DEM fetch per vertex, which
the displacement already pays for once, and none per fragment. Terrain grids are at most 64 cells a tile
(`MAXIMUM_TERRAIN_CELLS_PER_TILE_SIDE`), so a cell is a few pixels on a globe and the shelf edge is as soft as
a colour-relief layer draws it. A per-fragment read was rejected: a DEM is `GL_NEAREST` by necessity (a bilinear
tap across a packed channel decodes the elevation of nothing), so a smooth fragment depth needs four decoded taps
per water fragment for a colour that does not need that resolution.

**No DEM, no depth.** A watered twin of a flat program does not declare the varying or the shallows uniform, so
a flat frame, and a terrain frame's tile whose DEM did not arrive (ADR 0041 draws it through the flat program),
draws the plain tint. A consumer that wants shallows on every frame needs terrain on every frame; the app's look
does.

## Programs

`treatedGroundShaderPair` gains `demGrid: String?`, the GLSL name of a displacing stage's grid coordinate. Its
four callers that displace (the globe and Mercator terrain programs, plain and mixed) pass it. With it, the
watered vertex twin declares `GROUND_WATER_DEPTH_VERTEX_GLSL` and writes the depth last; the watered fragment
twin declares the shallows uniform and the varying. Every watered twin declares `rengGroundWaterDetail`, which
`bindGroundWaterFrame` sets on every program switch, because an unset float reads 0 and would flatten every
treated sea. Untreated and lit-only programs are untouched; a treated frame with neither new value draws ADR
0098's picture, up to the rounding of `mix(a, 2Y, 1)`.

## Tests

`WaterReadbackSuite` gains two cases, on both Apple rasterisers on the JVM and macosArm64 and on every
conformance target that registers the suite:

- **Detail.** Over the red basemap, whose `2Y` is 0.70, interior water reads the tint at detail 0, the tint times
  0.85 at 0.5, and `tint * 2Y` at 1; land stays red.
- **Shallows.** Style 4 is the grey basemap over a DEM that is 50 m deep west of 30° W, 4,000 m deep east of it,
  and land past 10° E, floored at 0. Shelf water reads the shallow colour blended a smoothstep's worth (0.7%)
  toward the tint, deep water the tint, and land grey; the same treatment on the flat grey style equals the plain
  tint byte for byte.

With the shader's shallows blend and detail term disabled, both cases fail (shelf water reads the tint; detail-0
water reads `tint * 2Y`). `GroundWaterTest` pins the rewrites: a flat twin reads detail and no depth, a displacing
twin writes the depth last from its DEM grid and never reads the floor, the depth's texel-selecting lines are
`GROUND_ELEVATION_SOURCE`'s own, and the frame value carries both. `WaterTest` and `FramePlanSerializationTest`
cover validation, equality and the round trip.
