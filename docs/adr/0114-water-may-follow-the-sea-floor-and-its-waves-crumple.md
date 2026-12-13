# Water may follow the sea floor, and its waves crumple

ADR 0113's rippled sea was fitted to the mult.dev reference by its band energies, and up close it read as a
uniform, rounded, "hammered metal" ripple over the whole sea. Measured again against the reference's 1080p frames
(the app's ADR 0128 has the full tables), three things differ, and none of them is the ripple's strength:

- **The large-scale pattern is the sea floor.** The reference's bright, light-cyan patches and its darker,
  purple-blue water between them follow the depth of the sea floor, not a noise and not the light. Rendering our
  own camera with the DEM's depth as the colour and correlating it with the reference's green channel gives
  r = -0.52 to -0.63 at five of six times (4, 12, 24, 36, 39.5 s; -0.31 at 34 s). Binned by depth, the reference
  runs from about (70, 175, 235) over plateaus and seamounts less than 1 km deep, through (60, 145, 205) at 2 to
  2.5 km, to (45, 102, 163) at 4 to 4.5 km. Across consecutive frames the patches move with the islands and the
  coast, so they are fixed to the map. ADR 0107's shallows colour only the first few hundred metres, and the
  imagery's own baked relief, which `detail` keeps, is too faint for this.
- **The ripple is crumpled, not rounded.** Up close, the reference's surface is faceted, with fine dark creases
  between facets, like crumpled foil. ADR 0113's band-limited Gaussian field has no creases: in a glint it draws
  soft, rounded highlights of one size. The reference's ripples are still white (their red, green and blue
  high-pass slopes against blue are 1.00, 1.03 and 1.02 in the sheen), so they are a glint effect, as ADR 0113
  decided, not diffuse shading.
- **Its texture energy is not patchy.** Inside a pitched close-up, the reference's ripple energy in the darkest
  and brightest thirds of the water is within 1.2x (36 s) to 2x (39.5 s) of each other, as ours is. The large-scale
  modulation is colour, which the first point covers.

## Decision

### A depth colour ramp

`WaterTreatment.bathymetry: WaterBathymetry? = null`, where `WaterBathymetry(stops)` holds 2 to 4
`WaterDepthStop(depthMetres >= 0, red, green, blue)` in strictly increasing depth.

At depth `d`, read per fragment exactly as ADR 0112 reads it (before the floor and the exaggeration), the ramp is
piecewise linear between the stops, clamped to the first and last. It replaces the tint:

```
deep  = bathymetry == null || no DEM ? tint : ramp(d)
tint' = shallows == null || no DEM ? deep : mix(shallows, deep, smoothstep(0, shallows.depthMetres, d))
water = min(tint' * mix(a, 2Y, detail), a)
```

So `detail`, `strength` and the shallows apply to it as they do to the tint. A flat tile, or a tile without a
DEM, draws the plain tint, as the shallows do.

In the shader, the stops are one `vec4[4]` uniform `(r, g, b, depth)`, plus a `float` count. A shorter ramp is
padded with its last stop, one metre deeper each time, so a padded segment blends a colour into itself. The ramp
runs only where the count is above 0, a uniform branch. Without a ramp, the shallows run ADR 0107's branch
unchanged, so a plan without a ramp draws as before. The uniforms are declared only in a displacing watered twin,
next to the shallows uniform.

### Crumpled waves

The wave texture's surface is replaced. It is still one 256 x 256 `RGBA8` texture of slopes and squared slopes,
mipmapped and repeating, generated once from the same fixed-seed LCG, and sampled exactly as ADR 0113 samples it:
two layers, the variance widening the lobe. Only the surface differs:

```
h = sum over octaves o = 0..4 of 0.6^o * (F2 - F1)(cells = 4 * 2^o)
```

`F1` and `F2` are the distances to the nearest and second-nearest jittered cell point (one per cell, wrapped), in
cell units. Each octave is a facet rising toward each point, with a sharp crease along every cell boundary. The
cell counts are whole numbers, so the surface tiles exactly. The coarsest octave has 4 cells a tile, so
`wavelengthMetres` still names the longest feature (a quarter of a repeat). The finest has 64, 4 texels a cell.
The slopes are central differences over the periodic grid, so they have no mean, and are normalised to unit RMS,
so `strength` is still the RMS slope.

In a glint, a crease is where the reflected light jumps from one facet's level to its neighbour's. That is the
reference's fine dark line between bright facets. Each octave's slope is 1.2 times the one before (`2 * 0.6`), so
the creases stay crisp down to the finest octave, and the mip chain averages them into ADR 0113's variance at
sub-pixel scales.

### The vertex stage is ADR 0112's again

ADR 0113 added a varying, the plain tile coordinate, to the lit watered vertex stage. The fragment stage now
recovers that coordinate from the mask's, `(rengGroundWaterUv - window.yz) / window.x`, with the window uniform
redeclared `highp` in the fragment stage. So the lit watered vertex source is byte for byte ADR 0112's. ADR 0113
traced a 559-pixel difference in displaced mountains (24 s of the app's project, waves unset) to that vertex
source compiling differently. Without the varying, five stills of the app's project (4, 12, 24, 34, 36 s), with
neither waves nor a ramp, match the `0.6.1-local-look8` harness byte for byte. `0.6.1-local-look11` still had the
varying, and its 24 s still differed in 558 pixels. That confirms the cause.

## Cost

- **Ramp:** three iterations of a subtract, a divide, a clamp and a `mix` (about 15 ALU) per watered fragment on
  a displaced tile, only while the count is above 0. It needs the depth, so a frame with a ramp and no shallows
  pays ADR 0112's four `texelFetch` reads too. The uniforms cost four `vec4` and one `float` per program switch.
- **Crumple:** no change at draw time: same texture, size, unit and two trilinear fetches. One subtract and one
  divide replace a varying. Generating the texture costs about 3 million distance evaluations once per renderer
  (5 octaves x 65,536 texels x 9 neighbours), replacing two 256-point 2D FFTs. On the JVM this is about 15 ms warm and 40 ms cold, once per renderer.
- **The mult.dev export** (app ADR 0128, 1,242 frames at 1080p) took 468.7 s, against 466.7 s before (+0.4%).

## Compatibility

A plan with `bathymetry == null` draws as before up to the shader compiler. The ramp branch is skipped on a
uniform, and the shallows branch is ADR 0107's own code. `WaterReadbackSuite`'s identity cases pin this within a
build. The wave surface changes the picture of every plan that sets `waves`. ADR 0113 was published only as
machine-local `0.6.1-local-look10`, and no project outside the app's mult.dev recreation sets waves. ADR 0113's
remaining sections (anchoring, motion, variance widening, the glint's light) stand.

## Tests

- `WaterReadbackSuite` gains a case, run on the JVM, on both Apple rasterisers and on every conformance target
  that registers the suite. Over style 5's linear depth ramp, four stops of very different colours must be read
  at every interior water pixel's own depth, within 5 levels, with and without shallows on top. On the flat
  style, a ramp draws the plain tint byte for byte. With the count uniform forced to 0 (the shader's branch
  skipped), the case fails: shelf water reads the tint.
- `GroundWaterTest` pins the padding and the uniform branch. `WaterTest` and `FramePlanSerializationTest` cover
  validation, equality and the round trip.
- `GroundWavesTest` still pins determinism, unit RMS slope with no mean, a seamless wrap and the squared-slope
  channel, now of the crumpled surface. It also pins that the lit watered vertex stage gains nothing from the waves.
