# A frame may name a water mask; specular and water tint read it

ADR 0097 lit the ground with one formula and left water out of it. Water is what the next look needs: a
glint on the ocean that the land does not get, and an ocean recoloured -- a dark-teal satellite sea drawn
vivid blue -- with its bathymetry still visible. Both need to know, per fragment, where the water is, and the
coastline they draw has to sit exactly where the basemap draws it, at every zoom, under a raster basemap as
well as a vector one.

`BasemapSelection` gains a trailing `waterMask: WaterMask? = null`, where `WaterMask(style, resolution = 128)`
names one configured style of the Style Set. `Lighting` gains a trailing `specular: Specular? = null`, a
Phong term `Specular(strength >= 0, shininess > 0 = 32)`. `FramePlan` gains a trailing
`water: WaterTreatment? = null`, a tint `WaterTreatment(red, green, blue, strength = 1)` with every value in
`0..1`. The mask is read only by a frame that draws its basemap and carries a treatment or a specular term; a
frame that names a mask and neither, or carries either without a mask, draws exactly what it drew before.

## The mask is a style, rasterised per tile

For every ground tile a frame draws, RenG rasterises the mask style over the same canonical tile, at 256
pixels -- the smallest tile Rentile draws -- reduces it on the CPU to one channel at the mask's resolution,
and uploads it as a `GL_R8` texture. A texel's value is the brightest of the rendered pixels' premultiplied
red, green and blue, box-averaged over the block it covers, so white water on a black or transparent
background reads `1`, land `0`, and the coastline's antialiased coverage survives the reduction as an
intermediate value. The texture is filtered linearly and bound to unit 7 in every treated ground program,
globe and flat, blended and terrain-displaced: past every unit either ground already uses (the Mercator
ground ends at 6 with its world strips, the globe at 2) and inside the sixteen fragment units GLES 3.0 and GL
3.3 guarantee, so a mask, an ADR 0086 blend, a DEM and the world strips all fit in one draw.

**The rejected alternative: a baked global mask.** One world texture, sampled by Mercator coordinate, would
cost one upload and no rasterisation. It cannot meet the requirement. A mask that matches a 512-pixel
basemap tile texel for texel at zoom `z` must be `512 * 2^z` texels wide: at zoom 5 that is 16,384 squared,
the largest texture many phones allow, and 256 MiB of `R8` -- half of the default 512 MiB
`maximumResidentGpuTextureBytes` -- and at zoom 10 it would be 256 GiB. Any affordable bake is therefore a
zoom-3-or-4 mask (8,192 squared is already 64 MiB), whose coastline at zoom 10 is off by tens of basemap
pixels; it also has to be produced and shipped by the consumer, and it agrees with the basemap's coastline
only if both were drawn from the same data at the same generalisation. Rasterising the consumer's own water
style per tile reuses the tiling, the residency and the rasteriser the basemap already has, so the coast
lands where a vector basemap of the same source draws it at every zoom, and a raster basemap gets the same
mask a vector one would.

**Memory.** At the default resolution a mask tile is 128 squared bytes, 16 KiB, a sixty-fourth of a
512-pixel RGBA colour tile. Measured on the JVM at 1080 x 1920 (M2 Pro), a full-globe frame (zoom 2.9) draws
33 to 34 canonical tiles, so its masks hold about 534 KiB; a zoom-5 globe frame pitched 50 degrees draws 32
to 33, about 515 KiB. The worst case one frame can hold is `maximumBasemapTileInstances` (512 by default)
masks: 8 MiB at 128, 32 MiB at 256. Mask textures are registered in the same GPU registry as colour tiles,
under their own keys, charged their exact byte size against `maximumResidentGpuTextureBytes`, leased by the
frames that draw them and evicted least-recently-used with everything else; paired one to one with 1 MiB
colour tiles they are 1/65 of the ground's residency, under 8 MiB even when ground fills the whole default
budget. The supported resolutions are 32, 64, 128 and 256: powers of two dividing the 256 render, so the box
filter is exact.

**CPU.** Rasterising and reducing one fresh mask tile costs about 0.6 ms on the JVM with the readback
suite's raster mask. A frame whose every tile is new -- prepared without any being resident -- spends 22.5 ms
more for the full globe (54.5 ms without a mask) and 18.6 ms more for the zoom-5 pitched frame (48.5 ms); a
frame whose masks are resident spends nothing on them, as a frame with resident colour tiles spends nothing
on those. A vector water style costs what its layers cost Rentile, which a one-layer style keeps small.

## The formula

For a premultiplied basemap texel `c` with alpha `a` and mask value `m`, before ADR 0097's light:

```
Y      = 0.2126 c.r + 0.7152 c.g + 0.0722 c.b
water  = min(tint * 2Y, a)
c'     = mix(c.rgb, water, strength * m)
```

`2Y` maps a mid-grey ocean onto the tint itself and keeps darker and lighter water darker and lighter, so the
bathymetry the imagery shows survives the recolouring; `min(.., a)` keeps the result premultiplied. With a
`Lighting`, `c'` is then lit by ADR 0097's formula with one more additive term beside the rim:

```
R     = reflect(-L, N)
glint = N.L > 0 ? strength * pow(max(R.V, 0), shininess) : 0
lit   = min(c'.rgb * shade + rim + glint * m * a, a)
drawn = mix(c'.rgb, lit, weight)
```

`N` is the geometric normal -- the sphere's on a globe, the map's up on a flat frame -- even when
`terrainShading` hands ADR 0097's diffuse term the terrain's: a sea surface is flat, and relief under it is
not a reason for it to glint. `V` and `L` are ADR 0097's. Because the tint is applied before the light and
`weight` multiplies only the light, **the fade removes the glint and keeps the tint**: a tint is a colour
decision, not lighting, and a consumer who fades the studio light out on the way to the street does not want
the ocean to change colour on the way. A frame past `fadeZooms.end` with a tint is the unlit tinted frame,
byte for byte.

## Programs

ADR 0097's lit twins become one of four treatments per ground program: plain, lit, watered, and lit and
watered, each derived from the plain source by a fixed rewrite and compiled on the first frame that needs it.
The plain program is the pinned source itself and the lit twin is ADR 0097's unchanged, so a frame without a
mask in use runs exactly the programs it ran before. A watered twin adds one vertex varying (the mask's
coordinate, `rengGroundTileUv` through a per-tile window) and wraps the fragment stage's `main`: the unlit
colour, then the treatment, then -- when lit -- the light with the glint. An unlit watered twin wraps the
plain fragment stage, so `terrainShading`'s relief still shades the water; a lit one wraps the unshaded stage,
as ADR 0097's twins do. A frame that reads a mask with no treatment (a specular term only) hands the treatment
a strength of zero, at which `mix` returns its input.

## Residency, and what happens when a mask tile is missing

A mask tile is resolved for each ground tile the way its colour is: its own texture if it is resident or
this frame rasterised it; otherwise the nearest resident ancestor's mask, through the window the tile
occupies in it (ADR 0057's mechanism, sampled independently of where the colour came from); otherwise none.
Rasterisation obeys `maximumTilesRasterisedPerFrame` the same way (a tile left out with a resident ancestor
mask is drawn through that ancestor and rasterised later), a `prepareBatch` memoises masks as it does colour
tiles (ADR 0052), and masks already resident are not rasterised again (ADR 0046). A mask needs no raw-tile
reservation (ADR 0044): each 256 render is reduced to its few kilobytes before the next is kept, and the
reduced bytes are charged to the frame's CPU reservation.

**A tile with no mask is dry land, never a failed frame.** If its mask could not be rasterised -- a source
tile failed to download, or the engine refused the batch -- the tile draws with the treatment and the glint
switched off (a per-tile `present` of zero) and the frame reports `WATER_MASK_INCOMPLETE`, a draw-stage
warning carrying how many tiles were drawn dry. The mask style's document and the resources it names up
front are acquired with the frame's other styles and fail the frame on the terms an ADR 0086 blend target
does: a style document that cannot be fetched is a configuration fault, not a transient tile.

**Not done here.** Read-ahead (ADR 0077) does not warm mask tiles: a frame drawn from read-ahead colour tiles
rasterises its masks during its own `prepare()`, which the numbers above bound at about 0.6 ms a fresh tile.
Warming them is the obvious next step if a consumer's scrubbing shows the cost.

## Tests

`WaterReadbackSuite` runs on both Apple rasterisers on the JVM and on macosArm64, and is registered for Linux
EGL, EAGL and Android devices. Its basemap is one flat grey; its mask is a raster style whose tiles the
fixture draws per request, white over the longitudes -170 to 10 with the coast column's exact fractional
coverage (Rentile's GeoJSON profile admits line strings only, so a polygon fixture is not available). It
asserts that null water and specular leave the lit and the unlit frames byte for byte; that the tint
recolours water only, matches the formula, and is the identity at strength zero; that the coastline is a
monotonic antialiased ramp; that the glint peaks at the pixel a `Double` ray cast predicts and is zero on
land; that a faded frame keeps its tint and loses its glint; that a tile whose mask is missing draws dry and
is reported; and that a mask and a blend draw in one frame. It does not cover terrain-displaced ground, whose
treated programs are compiled by the same rewrite but drawn by no case here.
