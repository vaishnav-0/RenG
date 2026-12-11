# A frame may floor its terrain

ADR 0100 let a frame exaggerate its terrain, and the app now does, about 31 times at zoom 3. Terrarium DEM
tiles carry bathymetry, so a boosted exaggeration draws the ocean floor too: trenches and ridges stand out of
the sea, and the globe's limb dents inward wherever it crosses deep water. The look wants a smooth sea under
mountains that stand on the limb, so the bathymetry has to stop at sea level without the land stopping with it.

`FramePlan` gains a trailing `terrainFloorMetres: Double? = null`, after `terrainExaggeration`. Every DEM
elevation below it is raised to it **before** the exaggeration multiplies it -- `max(metres, floor) *
exaggeration` -- so a floor of 0 draws every basin as level ground at sea level however strong the
exaggeration. `null` is no floor: what every earlier frame means, and pixel-identical to it. Any finite value
is accepted (a negative floor keeps shallow shelves and drops only the deep sea; a positive one raises low
land), and a style without `terrain` ignores it.

## Applied where the exaggeration is, by the same route

The floor travels beside ADR 0100's exaggeration on `PreparedTerrain` (`floorMetres`), chosen after
acquisition and keyed into nothing, so it reaches every consumer the exaggeration does:

- **the ground's displacement**: `GROUND_ELEVATION_SOURCE` gains `uniform highp float rengGroundDemFloor`
  and returns `max(decoded, floor) * exaggeration`, so both projections and every program variant (plain,
  shaded, lit, watered) clamp. `bindGroundElevationFrame` uploads it on every switch into a displacing
  program, always, because an unset uniform reads 0 and would floor every basin at sea level. A frame with
  no floor uploads `-Float.MAX_VALUE` (`NO_GROUND_FLOOR_METRES`), at which `max` returns the decoded value
  bit for bit;
- **terrain shading's normal**: `GROUND_NORMAL_SOURCE` differences `rengGroundElevationMetres`, so two taps
  that both fall below the floor are equal and floored ground shades exactly flat, normal `(0, 0, 1)`. The
  only slope left is across the coast, where one tap is floored and the other is not -- the shoreline
  rising out of the sea, which is the slope there really is;
- **`GROUND_RELATIVE` placements, draped geometries, `Line3D`s and label anchors**: `GroundSurface` clamps
  each corner texel before interpolation and exaggeration, the shader's own order (it clamps per vertex and
  the mesh interpolates between vertices), so content rides the surface the ground draws;
- `GroundSurface.ceilingMetres`, the globe geometry footprint's bound, never falls below Everest's.

As with the exaggeration, the uniform is narrowed into `Float`'s range at the one place it narrows
(`SceneContent`), so a plan carrying a finite `Double` beyond `Float.MAX_VALUE` -- for either field --
draws a clamped value rather than failing the draw on an infinite uniform.

**Nothing acquired, rasterised, uploaded or keyed depends on it**, so it may change on every frame for free;
`TerrainFrameReadbackSuite` measures a frame that changes only its floor making the requests and rasterising
the tiles a repeated frame does.

**The rejected alternative: a water mask.** ADR 0098's mask knows where the water is and could hold the
ground at sea level only there, keeping inland depressions such as the Dead Sea. It is acquired and rasterised
per tile and is optional, and it is a colour treatment, not geometry; a ground that displaced differently with
and without a mask would make the mask's residency visible in the silhouette. A floor is one number, needs no
acquisition, and is what the look asks for. The cost is that land below the floor is flattened too, which at
a floor of 0 is a few depressions no globe shot resolves.

## Tests

`TerrainFrameReadbackSuite` (both Apple rasterisers on the JVM and macosArm64, registered wherever the suite
is) gains two cases and extends one. A globe whose eastern half is a 1,000 m basin dents its eastern limb
inward with no floor (95 to 119 cleared pixels on `Apple M2 Pro`) and leaves its western limb alone; with a
floor of 0 both limbs land exactly where the sea-level sphere's do (95 and 95). Over a uniform basin a `GROUND_RELATIVE` zero sticker reads back as an absolute 0 with
a floor of 0, and as the absolute exaggerated basin depth without one. ADR 0100's no-re-prepare case adds a
frame that changes only its floor. `GroundShadingReadback` shows a ramp sunk wholly below a floor of 0
shading byte for byte as level ground while the same ramp unfloored shades as a slope. `GroundSurfaceTest`
pins the clamp's order, and `FramePlanTest` and `FramePlanSerializationTest` cover the value, its equality,
the round trip and the refusal.
