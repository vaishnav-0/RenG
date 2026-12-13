# Water may ripple, and a glint may name its own light

ADR 0098's glint mirrors the frame's light about the ground's geometric normal: a sphere's normal on a globe, the
map's up on a flat frame. The sea it draws is a mirror, so the glint is one smooth Phong lobe. The reference look
(mult.dev's globe) draws its sea as a rippled surface. Measured on its 1080p frames, the water carries a fine,
isotropic wave texture. Its features run from about 3 to 30 px at zoom 4.5 to 5, and its radial power falls as
`k^-2.75`. The texture is strong only inside a broad sheen: the pixel-to-pixel deviation is 6 to 9 levels there
and about 1 level elsewhere, the same as a smooth sea. So the ripples change the reflection and not the water's
colour. The sheen also sits low and toward the centre of a pitched close-up, at about NDC `(0.4, -0.45)` at
pitch 34 degrees. The studio key light that shades the globe would mirror at the upper right, about NDC
`(0.75, 0.28)`, so the two lights are not the same.

## Decision

Two additive, defaulted fields. A plan that uses neither draws exactly as before.

- `WaterTreatment.waves: WaterWaves? = null`, where
  `WaterWaves(strength >= 0, wavelengthMetres > 0, speedMetresPerSecond >= 0 = 0, timeSeconds = 0)`.
- `Specular.direction: Vector3? = null`: a camera-anchored direction toward the glint's own light (view space,
  as `LightAnchor.Camera`), or `null` for the frame's light.

### The surface

> **Superseded in part by ADR 0114:** the surface is now crumpled -- cellular facets with sharp creases -- rather
> than the Gaussian field below, and the waves no longer add a varying to the vertex stage. Sampling, anchoring,
> motion and the variance widening below are unchanged.

The surface is one 256 x 256 `RGBA8` slope texture. RenG generates it on the first frame that needs it, with no
asset and no licence. The texture is a band-limited Gaussian random surface. It is built by inverse FFT from a
fixed-seed 64-bit LCG with Box-Muller draws, over integer wavenumbers 4 to 64 per tile with height amplitude
`k^-2.2`, so it tiles exactly. It is normalised to unit RMS slope. Red and green store the slope
`(dh/du, dh/dv) / 3`, mapped to `0..1`. Blue stores `|s|^2 / 9`. The texture is mipmapped, repeats, and is sampled
trilinearly.

Each water fragment samples it twice:

- Layer A, at `tile.xy + uv * span`.
- Layer B, at `tile.zw + M (uv * span)` with `M = [[2, -1], [1, 2]]`. That is `sqrt(5)` times finer and turned
  `atan(1/2)`, so neither the tile nor the second layer's repeat lines up. B's slope returns to A's axes through
  `M^T / sqrt(5)` and is weighted 0.7.

`slope = strength * 3 / sqrt(1 + 0.7^2) * (a + 0.7 B)`, so `strength` is the surface's RMS slope. The normal is
tilted in the tangent frame `east = normalize(cross(pole, N))`, `north = cross(N, east)`. The `pole` is a
per-frame view-space vector: the globe's axis on a globe, the map's north on a flat frame. Then
`N' = normalize(N - water * (s.x east - s.y north))`. Tile `v` points south.

**Sub-pixel waves become a sheen.** The mip chain averages slopes, so a mirror sampled from a far mip level would
lose its waves and read as a smooth sea. The blue channel's mip average is `E|s|^2`, so `b - |rg|^2` is the slope
variance that the level averaged away. That variance widens the glint's Phong lobe instead. `R` deviates twice
as far as `N`, so:

```
roughness  = 2 / (shininess + 2) + 4 k^2 variance
shininess' = 2 / roughness - 2
peak'      = strength * (shininess' + 2) / (shininess + 2)
```

A wider lobe spreads the same light rather than adding light. Close up, the waves are resolved and the glint
breaks into glitter. Far out, they widen it into a dimmer, broader sheen.

**Only the glint.** Water's diffuse colour is light scattered beneath the surface, and the reference's off-sheen
water is as smooth as a flat sea. So the tint, the shallows, the diffuse light, limb darkening and the rim all
use the untilted normal. The waves draw only in a `LIT_WATER` program, and only on a frame whose `Lighting`
carries a `Specular`. An unlit frame, or a lit frame without a glint, ignores them.

### Anchoring

The waves are anchored to the map in Web Mercator. A per-tile `vec4` gives both layers' origins at the tile's
north-west corner, and a per-tile `float` gives A's repeats across the tile. Both are computed on the CPU in
`Double` from the tile's `(lod, canonicalX, tileY)` and taken modulo one, so the fragment's coordinates stay
small at every zoom. The texture repeats `round(40075016.69 / (4 * wavelengthMetres))` times across the world.
That is a whole number, and `M` is an integer matrix, so both layers are continuous across tile edges and the
antimeridian. `wavelengthMetres` is the longest wave at the equator. Like the map itself, the waves draw
`cos(latitude)` shorter on the ground away from the equator. A scale that followed the camera's latitude was
rejected: a 1% change in scale moves a tile's origin by most of a repeat, so the sea would swim during every
flight.

A polar cap (ADR 0104), or a flat frame's cap instance, has no Mercator address. It binds a span of 0, which
skips the waves through a uniform branch. Both `texture` calls sit inside that uniform branch, so their implicit
derivatives are defined on GLES 3.0.

### Motion

With `speedMetresPerSecond > 0`, the two layers drift by `speed * timeSeconds`: A at 20 degrees north of east,
and B at 0.8 times the speed, 120 degrees from A. RenG keeps no clock. The consumer supplies the time, so a frame
stays a pure function of its plan.

### The glint's light

`Specular.direction` replaces the light in the glint's `N.L` and `reflect(-L, N)` only. A plan that names no
direction binds the frame's own light direction to the same uniform, value for value, so its pixels do not
change.

## Cost

Only a lit, watered program with waves pays. The cost is two trilinear fetches from one 341 KiB texture,
allocated once per renderer, plus about 40 ALU operations per ground fragment. The fragment stage is otherwise
unchanged. The texture uses unit 8, inside the 16 fragment units that GLES 3.0 guarantees. ADR 0055 captures and
restores it like any other unit. Generating it (two 256-point 2D inverse FFTs) is a one-off CPU cost of a few
milliseconds. The new uniforms are one `vec4` and two `float`s per tile, and one `vec3` and one `float` per
program switch.

## Compatibility

A plan with `waves == null` (or strength 0) and `direction == null` draws byte for byte as before. The lit
watered program's source changes, but the wave branch is skipped on a uniform, and the glint uniform carries the
frame light's exact floats. Unit 8 is bound only in a frame that draws waves, so a frame without them leaves
every texture unit as it was. (A first build bound a fallback texture there in every lit watered frame; that
was dropped, though it turned out not to be what moved the pixels below.) `WaterReadbackSuite` pins the
identity within one build. Five stills of the app's mult.dev project rendered with waves and the glint direction
unset were compared with `cmp` against the `0.6.1-local-look8` harness: four are identical; the fifth (24 s)
differs in 559 pixels (0.03 per cent), all in the displaced Norwegian mountains and fjords, none in open water.
The lit watered vertex program's source gains the wave varying, and the driver may compile the unchanged
displacement arithmetic around it differently; we read that as the cause, but have not proved it. The unlit and
plain programs do not change.

The app's fit to the mult.dev reference (its ADR 0127) is strength 0.1, wavelength 100 km, still, under a glint
of 0.35 / shininess 10 from (0.37, 0.75, 0.56).

## Tests

`WaterReadbackSuite` gains five cases, run on the JVM, on both Apple rasterisers, and on the Linux and Android ES
contexts:

- Calm waves and an equal glint direction are the identity. An unlit frame ignores waves.
- A glint direction moves the peak to where the override predicts, more than 20 px from the light's mirror point.
- Waves about 20 px long multiply the second-difference roughness around the glint by more than 4 and leave land
  within one level.
- Sub-pixel waves lower the peak and widen the lit area by more than 1.5 times without aliasing.
- Moving waves change thousands of pixels between two times. Still waves ignore the time.

`GroundWavesTest` pins the texture: it is deterministic, has unit RMS slope and no mean, has no seam, and its
blue channel is `|s|^2`. It also pins the tile origins' continuity across tiles and the antimeridian, and checks
that only a lit, watered twin samples waves.
