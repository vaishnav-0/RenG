# A globe's polar cap smooths its edge toward the pole

**A globe's polar cap is its 85.0511° edge low-passed in longitude, more as it closes on the pole, until it
is one colour there; its terrain tapers to sea level; its rows are spaced in colatitude.** Every ordinary
tile draws exactly as before. Mercator's caps (ADR 0094) are unchanged.

## Why

Web Mercator has no imagery past ±85.0511°, so the globe closes each pole with a wedge hung off every top-
or bottom-row tile (`globeGroundPolarCapEdges`) whose texture `v` is collapsed onto the tile's edge row:
every longitude carries its own edge texel at full contrast all the way to the pole. From within Mercator's
limit only the cap's rim was ever in view. Once ADR 0103 let a globe camera look straight down at a pole,
the cap became the frame, and it drew as hard radial streaks and wedges converging on the pole -- with
hillshaded imagery and a lit, displaced ground, the worst picture RenG draws.

The displacement had the same shape. A cap carries its tile's DEM collapsed onto the edge row, so each
wedge reached the pole at its own edge height: a fan of radii with no single pole, and a shaded normal that
divides the edge row's east slope by `cos(latitude)` and so grows without bound at the pole.

ADR 0094's Mercator caps already smudge from the LOD-zero tile's edge rows; the globe's never did.

## The decision

The cap wedges draw through **polar cap twins** of the globe ground programs, compiled on the first globe
frame with a top- or bottom-row tile (`ensureGlobeGroundCapTwin`) and derived by text rewrites applied before
ADR 0097's and 0098's (`polarCapGlobeGroundShaderPair`), so a cap is lit, watered, shaded and blended
exactly as a tile is. A globe frame draws its tiles through the ordinary programs, then its caps through the
twin; caps and tiles share only the edge, so the order changes no pixel a tile owns. The twins differ in
three places.

**Colour.** Each cap fragment takes its colour from ADR 0094's LOD-zero edge strip for its pole: a five-tap
tent in longitude at the mip level whose texel is the blur width, sampled on the strip's own edge row (`v =
0` north, `1` south), so level `k` reads the mean of the `2^k` outermost LOD-zero rows, and from level 3 the
whole eight-row band. The width, as a fraction of the world, is

```
width = min(1, arc / (2 pi sin(colatitude)))
```

where `arc` is the colatitude travelled from the edge: the kernel's footprint on the ground equals the
distance from the edge, and in longitude it grows as `1 / cos(latitude)`. It reaches the whole strip before
the pole (at 86% of the way), where the top mip level is one texel, the band's mean. Within the first four of
its own tile's texels from the edge (`GLOBE_POLAR_CAP_SHARP_FADE_TEXELS`, along the edge parallel, wider for
a provisional tile by its window) the cap hands the tile's sharp edge texel over to the smoothed colour by a
`smoothstep`, so at 85.0511° the cap is exactly the imagery it continues. Under ADR 0086 each style is
smoothed from its own strip, then mixed; a target style whose strip did not resolve keeps its sharp edge, as
under ADR 0094.

The smoothed colour depends on nothing but the fixed LOD-zero tile and the fragment's position, so it does
not change as the frame's LOD or its tiles do. Only the four-texel hand-off follows the drawn tile.

**Rows.** A cap's grid runs from `psi = pi` to `psi = 20` (`POLAR_CAP_ISOMETRIC_LATITUDE`), so linear rows
put nearly all of them within a third of a degree of the pole and left the first cell one flat chord from
85.05° to 88.3° -- 1.5 logical pixels below the sphere at zoom 3 and about 90 at zoom 9. The twin re-evaluates
every row but the edge one at a colatitude linear in the grid. The edge row is the one whose fraction is
exactly `1.0` (`grid.y` is exactly 0 or 1 there), and keeps the tile's own evaluation from the same `psi`, so
it lands on the tile's last-row vertices.

**Terrain: tapered to sea level.** The twin multiplies the cap's displacement by
`(colatitude / edge colatitude)^2`: exactly 1 on the edge row, so the cap meets its tile, and 0 at the pole,
so every wedge meets at one point. The shaded normal is the tapered surface's: the east slope times the taper,
which over `cos(latitude)` falls to zero at the pole, plus the taper's own north slope `2 f E / (edge arc x
R)`. Flattening the cap outright would leave a step at the edge; smoothing the elevation in longitude as the
colour is would need a DEM strip RenG does not have and would still have to choose a pole height. Sea level
is the honest pole for the north, where the pole is the Arctic Ocean's surface (a consumer that shows
bathymetry floors it, ADR 0101); in the south it understates the 2.8 km ice plateau by a slope of under one
degree spread over 550 km. `globePolarCapElevationTaper` is the CPU half: a `GROUND_RELATIVE` sticker, model
or `Line3D` point past the limit reads the ground at the limit times the same taper, so it stands on the cap
that is drawn.

**Selection.** A globe selection asks for ADR 0094's LOD-zero world tile, first and as a resource only, when
a cap is in view (`GlobeGroundFootprint.admitsPolarCap`, the exact test). It is ADR 0094's optional
auxiliary tile in every other respect -- kept out of labels and terrain, and a failure to render it is
presentable. A frame whose strips did not resolve draws its caps with smoothing off: the collapsed edge it
drew before, on the tapered geometry, so the ground is one shape either way.

## What is not smoothed

ADR 0098's water mask is sampled on the cap's collapsed edge row as before. Its edge rows are uniform on
Earth -- no land north of 83.66° N, none but Antarctica south of 78° S -- so a mask streak needs a synthetic
mask to show. A style colour for the cap was considered and not added: no style defines one, and each style's
cap is already its own edge's mean.

## Consequences

- A frame whose caps draw no pixel is byte-identical: its tiles draw through the same programs, its
  selection asks for the same tiles, and its caps -- now drawn second, through the twin -- draw nothing.
  Measured below.
- Frames that show a cap change there. ADR 0103's own polar readback looked for the meridian seam through the
  pole, which was the defect: it now expects the LOD-zero band's colour 86% of the way in.
- A globe frame with a row tile compiles up to four more programs per treatment, once. A frame with a cap in
  view renders the LOD-zero tile once and keeps it resident, as a Mercator frame with a cap does; a cap
  fragment costs five strip taps and one tile tap.
- Tested: the rewrites, the taper and the hand-off width (`GlobeGroundPolarCapTest`); the selection asking
  for the world tile exactly when a cap is in view (`GlobeTileSelectorTest`); and in pixels,
  `runGlobePolarCapReadbackCase` inside `GlobeFrameReadbackSuite`: a camera over the north pole of a basemap
  of eight 45° red and blue stripes drawn alike at every LOD.

## Measured

`GlobeFrameReadbackSuite` on `Apple M2 Pro` and `Apple Software Renderer`, cap pixels binned by their distance
from the pole as a fraction of the cap: red range 255 at 0.88-0.94 of the way out, 175 (173) at 0.50-0.58, 0
at 0.22-0.30 and 0 within 0.08 of the pole, whose mean is (128, 0, 128) ((127, 0, 127)) against a predicted
(127.5, 0, 127.5). The cap 0.03° inside the edge and the map 0.1° outside it agree to 0 levels at 56
longitudes. The same equatorial frame drawn before and after the polar frames is byte-identical. With
smoothing forced off -- the collapsed edge this replaces -- every bin's range is 255 and both polar cases
fail.
