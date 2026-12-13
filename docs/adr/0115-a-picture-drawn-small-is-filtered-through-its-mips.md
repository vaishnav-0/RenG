# A picture drawn small is filtered through its mips

The app's leaned map labels (its ADR 0123: a two-row plate, city name and flag, leaning back about 30 degrees)
read with stair-stepped diagonals in the mult.dev recreation. A still at 1080p, zoomed 2x nearest, shows every
diagonal stroke of "MEXICO CITY" broken into one-pixel steps. The plate is a Geometry whose texture is the app's
baked raster of the label, drawn by the app's own quad program, and two things in RenG made it alias:

- **A Geometry's texture was data.** Every name in `Geometry.textures` uploaded as `TextureContent.DATA`: bit-exact
  and `GL_NEAREST`. That is right for what the field was made for (a region mask, a distance field, values packed
  across channels), and it is wrong for a picture: nearest sampling draws any scale but exactly 1 with jagged
  edges, and minification skips texels outright.
- **No image had a mip chain.** A sticker's decoded image uploaded `GL_LINEAR` with no levels. Bilinear filtering
  reads a 2x2 footprint, so below about 0.75 scale it also skips texels. The label is drawn at about 0.62 of its
  bake vertically (the app's lens scale 0.72 times the lean's cos 29.7 = 0.87).

## Decision

**`Geometry.imageTextures: Set<String>`** names the entries in `textures` that are pictures. It's appended last
for the data-class ABI and serialized as `imageTextures`, omitted when empty. Each name must be a key of
`textures`, which is checked at construction. A named texture uploads as `TextureContent.IMAGE`, premultiplied as a
sticker's image is, so the shader reads premultiplied colour. It uses `MIPMAPPED_IMAGE_SAMPLER`. Every other name
keeps the data upload, so no existing Geometry changes.

**`MIPMAPPED_IMAGE_SAMPLER`** is `GL_LINEAR_MIPMAP_LINEAR` for minification, `GL_LINEAR` for magnification, and
clamps both axes. `applySampler` already generates the chain whenever the min filter needs one. It does so after
level zero is uploaded, and level zero is already premultiplied. So each level is a box average of premultiplied
texels, and a transparent texel's arbitrary RGB never reaches the result.

**A sticker's decoded image takes the same sampler.** The one-level paths keep the old sampler:

| Texture | Sampler | Why |
|---|---|---|
| Sticker image decoded from PNG | mipmapped (new) | its own texture, often drawn smaller than made |
| Geometry texture named in `imageTextures` | mipmapped, premultiplied (new) | a picture by the consumer's word |
| Any other Geometry, sticker-shader, line or backdrop-shader texture | `DATA`, nearest (unchanged) | masks, fields, packed values |
| Raw RGBA sticker (ADR 0092, a video frame) | linear, one level (unchanged) | uploaded per output frame; a chain per frame costs GPU time for a picture near its own size |
| ETC2 sticker (ADR 0084) | the container's own chain (unchanged) | |
| Basemap tiles, the icon and glyph atlases, DEM | unchanged | tiles draw near their size and are many; a level of an atlas averages neighbouring sprites; a DEM is packed data |

### Constraints checked

- **GLES 3.0** allows `glGenerateMipmap` on any size, so non-power-of-two images are fine. RGBA8 is
  colour-renderable and filterable, which generation needs.
- **Magnification is unchanged.** GL uses the magnification filter whenever the level of detail is at or below
  zero. So a picture drawn at its own size or larger samples exactly as before: the sticker suites' 1:1 and
  magnified cases are byte-identical.
- **Memory.** A full chain adds a third to the texture: `textureAllocationBytes` already counts every level that
  the sampler requests, so the residency budget sees the true cost. A cached texture's identity includes the
  sampler (`GpuUploadVariant`), so a locator that one frame draws as data and another as a picture is uploaded
  once per kind, never shared wrongly.
- **Upload time.** `glGenerateMipmap` runs on the GPU once per upload. Stickers and Geometry textures are uploaded
  once per content identity and cached.

## Considered

- **Filter by content type, with no field.** For example, treat a Geometry texture as a picture when it's a PNG
  with alpha. Rejected: the same PNG container carries the app's masks and distance fields, and the contract that
  a consumer texture is bit-exact is documented on `Geometry.textures`. The consumer has to say so.
- **Linear without mips for Geometry pictures.** Rejected: this fixes magnification but still aliases below
  about 0.75 scale. The readback suite measures 402 of 1,600 pixels far from the reference at 0.37 scale.
- **Anisotropic filtering.** A leaned plate is minified more vertically than horizontally, and GL's isotropic
  level of detail takes the larger axis, so it's slightly softer than it needs to be.
  `EXT_texture_filter_anisotropic` isn't core GLES 3.0. It's left for when a device shows the softness.

## Tested

`ImageTextureReadbackSuite` runs on Apple's default and software rasterisers, through `MacosGlConformanceTest`,
on the JVM and macOS native. Its fixture is a 120-texel one-texel checkerboard drawn about 44 px across, about 2.7
texels to a pixel. Its box average, the reference downsample, is flat grey:

| Case | Worst deviation from reference | Pixels at 48 or more away (of 1,600) |
|---|---|---|
| Geometry `imageTextures` | 0 to 1 | 0 |
| same Geometry as data (control) | 128 | 1,600 |
| sticker | 0 to 1 | 0 |
| one-texel columns, opaque blue and transparent red, as a picture | 0 to 1, no red | 0 |

With the sampler's min filter set back to `GL_LINEAR`, the old behaviour, the picture, sticker and premultiplied
cases fail: the worst deviation is 109, 57 and 112, with 402, 729 and 800 far pixels. `GeometryValidationTest`
checks that an image texture must name a texture. `FramePlanSerializationTest` round-trips the field.
